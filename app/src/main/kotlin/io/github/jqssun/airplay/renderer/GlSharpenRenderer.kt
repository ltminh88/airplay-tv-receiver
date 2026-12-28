package io.github.jqssun.airplay.renderer

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLContext
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.egl.EGLSurface

/**
 * GLES2 unsharp-mask sharpening stage inserted between the MediaCodec decoder and the display
 * Surface. The decoder renders into an external-OES texture (via a SurfaceTexture/Surface pair),
 * and on each frame this class samples that texture through a 5-tap unsharp-mask kernel and
 * blits the result to the real output Surface.
 *
 * Why OES: MediaCodec always writes into a SurfaceTexture backed by GL_TEXTURE_EXTERNAL_OES;
 * we cannot change that. The #extension + samplerExternalOES handle the YUV→RGB conversion and
 * transform matrix that the platform inserts for color-space/crop correctness.
 *
 * Thread model: a single dedicated HandlerThread owns the EGL context for its entire lifetime.
 * All EGL/GL calls must be posted to [glHandler]. The public API is thread-safe (init/release
 * may be called from VideoRenderer's lock-protected code on arbitrary threads).
 *
 * Fallback contract: every public method wraps its work in try/catch. If any GL operation
 * throws, [isValid] returns false and VideoRenderer falls back to the direct-Surface path.
 */
class GlSharpenRenderer {

    // ---- public surface exposed to the codec ----------------------------------------------

    /** Surface the decoder should render into. Valid only after [init] succeeds. */
    var inputSurface: Surface? = null
        private set

    /** 0f = pass-through, ~1f = strong sharpening. May be set at any time from any thread. */
    @Volatile var strength: Float = 0.5f

    /** Contrast multiplier around mid-grey. 1.0 = unchanged, >1 = punchier. Set from any thread. */
    @Volatile var contrast: Float = 1.0f

    /** Saturation multiplier around luma. 1.0 = unchanged, >1 = richer color (fixes washed-out look). */
    @Volatile var saturation: Float = 1.0f

    /** True while the GL pipeline is operational. */
    @Volatile var isValid: Boolean = false
        private set

    /** Width / height of the stream's visible picture, before [quarterTurns]. Set before [init]. */
    @Volatile var videoAspect: Float = 0f

    /** Quarter turns counter-clockwise the picture is shown with, 0..3. Set from any thread. */
    @Volatile var quarterTurns: Int = 0

    /** Told the time stamp of every frame this stage has drawn, see [LatencyMeter]. */
    @Volatile internal var drawnLate: LatencyMeter? = null

    /**
     * Width / height of the screen the picture ends up on, 0 when unknown. Only used to work out which
     * part of the picture hangs off that screen once it is zoomed to fill it, see [canFillScreen].
     */
    @Volatile var screenAspect: Float = 0f

    /**
     * True while that part is black, so zooming the picture to fill the screen loses nothing: a 16:9
     * film on a 19.5:9 phone held sideways arrives with the phone's own black bars left and right.
     * Always false for a picture that already has the screen's shape.
     */
    @Volatile var canFillScreen: Boolean = false
        private set

    // ---- GL / EGL state (touched only on glThread) ----------------------------------------

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay? = null
    private var eglContext: EGLContext? = null
    private var eglSurface: EGLSurface? = null
    private val egl: EGL10 = EGLContext.getEGL() as EGL10

    private var surfaceTexture: SurfaceTexture? = null
    private var oesTexId: Int = 0
    private var shaderProgram: Int = 0

    // attribute / uniform locations cached after compile
    private var aPosition: Int = 0
    private var aTexCoord: Int = 0
    private var uTexMatrix: Int = 0
    private var uStrength: Int = 0
    private var uTexelSize: Int = 0
    private var uContrast: Int = 0
    private var uSaturation: Int = 0

    private var texWidth: Int = 0
    private var texHeight: Int = 0
    // Size of the output surface the viewport was last set to; re-read every frame, see _onFrame.
    private var viewportWidth: Int = 0
    private var viewportHeight: Int = 0
    private val surfaceSize = IntArray(1)
    private val texMatrix = FloatArray(16)
    private var swapFailures: Int = 0

    // Picture placement: quarter turns and cover-crop, applied to the texture coordinates per draw.
    private val pictureMatrix = FloatArray(16)
    private val uvMatrix = FloatArray(16)

    // Black overhang detection, see _checkOverhang.
    private var framesSinceFillCheck: Int = 0
    private var blackChecksInRow: Int = 0
    private var brightChecksInRow: Int = 0
    private var readBuf: java.nio.ByteBuffer? = null
    private var readBytes = ByteArray(0)
    private val cellBright = IntArray(StillMarkFilter.CELLS)
    private val stillMark = StillMarkFilter()
    private var stillMarkTurns = 0
    private var stillMarkCells = 0

    // Full-screen quad vertex buffer, allocated ONCE in _initGl and reused every frame. The previous
    // code allocated a fresh direct ByteBuffer per frame (60/s) — that GC churn periodically stalled
    // the GL thread, so it fell behind 60fps, backpressured the decoder, and caused the pending-queue
    // overflow that broke the reference chain. Allocate-once removes that stall source.
    private var vertexBuffer: java.nio.FloatBuffer? = null

    // ---- vertex data (full-screen quad, CCW) -----------------------------------------------

    private val QUAD_VERTS = floatArrayOf(
        -1f, -1f,   0f, 0f,
         1f, -1f,   1f, 0f,
        -1f,  1f,   0f, 1f,
         1f,  1f,   1f, 1f
    )

    // ---- shaders --------------------------------------------------------------------------

    private val VERTEX_SRC = """
        attribute vec4 aPosition;
        attribute vec2 aTexCoord;
        varying vec2 vTexCoord;
        uniform mat4 uTexMatrix;
        void main() {
            gl_Position = aPosition;
            // Apply SurfaceTexture transform: handles crop, flip, and color-space transform
            // injected by the platform when the OES texture is updated.
            vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
        }
    """.trimIndent()

    // #extension must appear before any other statement per the GLSL ES spec.
    private val FRAGMENT_SRC = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying vec2 vTexCoord;
        uniform samplerExternalOES uTex;
        uniform float uStrength;
        uniform vec2 uTexelSize;   // (1/width, 1/height) in texture space
        uniform float uContrast;   // 1.0 = unchanged, >1 = punchier
        uniform float uSaturation; // 1.0 = unchanged, >1 = richer color

        void main() {
            vec4 center = texture2D(uTex, vTexCoord);
            vec3 col = center.rgb;
            // 1) Unsharp mask (OPTIONAL — the 4 neighbour taps are the expensive part on a weak GPU).
            //    Guarded by a UNIFORM branch: when uStrength≈0 every pixel skips the 4 extra texture
            //    fetches (coherent branch, no divergence) → the pass costs ~1 sample and easily holds
            //    60fps. Set strength>0 only if the box's GPU can afford the sharpen.
            if (uStrength > 0.001) {
                vec2 off = uStrength * uTexelSize;
                vec3 up    = texture2D(uTex, vTexCoord + vec2(0.0,  off.y)).rgb;
                vec3 down  = texture2D(uTex, vTexCoord + vec2(0.0, -off.y)).rgb;
                vec3 left  = texture2D(uTex, vTexCoord + vec2(-off.x, 0.0)).rgb;
                vec3 right = texture2D(uTex, vTexCoord + vec2( off.x, 0.0)).rgb;
                float amount = 0.25 * uStrength;
                col = col + amount * (5.0 * col - up - down - left - right);
            }
            // 2) Saturation: pull toward / push away from luma (Rec.709 weights). Fixes washed color.
            float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
            col = mix(vec3(luma), col, uSaturation);
            // 3) Contrast: expand around mid-grey. Cheap ALU, applied last.
            col = (col - 0.5) * uContrast + 0.5;
            gl_FragColor = vec4(clamp(col, 0.0, 1.0), center.a);
        }
    """.trimIndent()

    // ---- public API -----------------------------------------------------------------------

    /**
     * Initialise EGL, compile shaders, create the OES texture and SurfaceTexture, and expose
     * [inputSurface]. Must NOT be called from the GL thread (it posts work and blocks briefly).
     *
     * @param outputSurface The display Surface (from SurfaceView / MirroringView).
     * @param width         Aligned video width (same value passed to MediaCodec configure).
     * @param height        Aligned video height.
     * @throws RuntimeException if any GL/EGL step fails (caller must catch and fall back).
     */
    fun init(outputSurface: Surface, width: Int, height: Int) {
        texWidth = width
        texHeight = height

        val thread = HandlerThread("GlSharpen").also { it.start() }
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler

        // Run init synchronously on the GL thread; any exception propagates to the caller.
        var initException: Throwable? = null
        val latch = java.util.concurrent.CountDownLatch(1)
        handler.post {
            try {
                _initGl(outputSurface, width, height)
            } catch (t: Throwable) {
                initException = t
            } finally {
                latch.countDown()
            }
        }
        latch.await()
        initException?.let { throw RuntimeException("GlSharpen init failed: ${it.message}", it) }
        isValid = true
    }

    /**
     * Release all GL/EGL resources and stop the GL thread. Safe to call multiple times and from
     * any thread. After return, [isValid] is false and [inputSurface] is null.
     */
    fun release() {
        isValid = false   // stop new frame callbacks from doing GL work
        val handler = glHandler
        glHandler = null
        if (handler != null) {
            // Post teardown to the GL thread so it runs after any in-flight frame.
            val latch = java.util.concurrent.CountDownLatch(1)
            handler.post {
                try { _releaseGl() } catch (_: Throwable) {}
                latch.countDown()
            }
            // Wait at most 500 ms; if the thread is wedged, proceed anyway.
            latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        glThread?.quitSafely()
        glThread = null
        inputSurface?.release()
        inputSurface = null
    }

    // ---- GL-thread internals --------------------------------------------------------------

    /** All EGL / GLES setup. Called on the GL thread from [init]. */
    private fun _initGl(outputSurface: Surface, width: Int, height: Int) {
        // --- EGL setup ---
        val display = egl.eglGetDisplay(EGL10.EGL_DEFAULT_DISPLAY)
            ?: throw RuntimeException("eglGetDisplay failed")
        eglDisplay = display

        val version = IntArray(2)
        check(egl.eglInitialize(display, version)) { "eglInitialize failed" }

        // Request GLES2 context. EGL_RENDERABLE_TYPE = EGL_OPENGL_ES2_BIT (4).
        val attribList = intArrayOf(
            EGL10.EGL_RED_SIZE,   8,
            EGL10.EGL_GREEN_SIZE, 8,
            EGL10.EGL_BLUE_SIZE,  8,
            EGL10.EGL_ALPHA_SIZE, 8,
            EGL10.EGL_RENDERABLE_TYPE, 4,   // EGL_OPENGL_ES2_BIT
            EGL10.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(egl.eglChooseConfig(display, attribList, configs, 1, numConfigs) && numConfigs[0] > 0) {
            "eglChooseConfig failed"
        }
        val config = configs[0]!!

        val ctxAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL10.EGL_NONE
        )
        val context = egl.eglCreateContext(display, config, EGL10.EGL_NO_CONTEXT, ctxAttribs)
        check(context != EGL10.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        eglContext = context

        val surface = egl.eglCreateWindowSurface(display, config, outputSurface, null)
        check(surface != EGL10.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        eglSurface = surface

        check(egl.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent failed" }
        // Swap without waiting for the display: with the default interval of 1, eglSwapBuffers blocks
        // until the screen has taken the previous picture, and frames queue up behind it (about 48 ms
        // from decoder output to the end of the swap at 60 fps, measured on the box, 2026-12-26). With 0
        // the newest picture replaces one that has not been shown yet, which is what the direct
        // decoder-to-surface path does too. EGL10 has no call for it; EGL14 sets it for the surface that
        // is current on this thread.
        if (!EGL14.eglSwapInterval(EGL14.eglGetCurrentDisplay(), 0)) {
            Log.w(TAG, "eglSwapInterval(0) refused: 0x${Integer.toHexString(egl.eglGetError())}")
        }

        // --- OES texture & SurfaceTexture ---
        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTexId = texIds[0]
        // GL_TEXTURE_EXTERNAL_OES = 0x8D65
        GLES20.glBindTexture(0x8D65, oesTexId)
        GLES20.glTexParameteri(0x8D65, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(0x8D65, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(0x8D65, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(0x8D65, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(oesTexId)
        st.setDefaultBufferSize(width, height)
        surfaceTexture = st

        // Wire frame-available callback -> post to GL thread for EGL-safe rendering.
        st.setOnFrameAvailableListener({ _onFrame() }, Handler(glThread!!.looper))

        inputSurface = Surface(st)

        // --- compile shaders ---
        shaderProgram = _buildProgram(VERTEX_SRC, FRAGMENT_SRC)
        aPosition  = GLES20.glGetAttribLocation(shaderProgram,  "aPosition")
        aTexCoord  = GLES20.glGetAttribLocation(shaderProgram,  "aTexCoord")
        uTexMatrix = GLES20.glGetUniformLocation(shaderProgram, "uTexMatrix")
        uStrength  = GLES20.glGetUniformLocation(shaderProgram, "uStrength")
        uTexelSize = GLES20.glGetUniformLocation(shaderProgram, "uTexelSize")
        uContrast  = GLES20.glGetUniformLocation(shaderProgram, "uContrast")
        uSaturation = GLES20.glGetUniformLocation(shaderProgram, "uSaturation")

        // Allocate the quad vertex buffer once here (reused every frame; see field doc).
        vertexBuffer = java.nio.ByteBuffer
            .allocateDirect(QUAD_VERTS.size * 4)
            .order(java.nio.ByteOrder.nativeOrder())
            .asFloatBuffer()
            .also { it.put(QUAD_VERTS); it.position(0) }

        viewportWidth = 0
        viewportHeight = 0
        _fitViewportToSurface(display, surface)
        Log.i(TAG, "GlSharpen init OK tex=${width}x${height} surface=${viewportWidth}x${viewportHeight}")
    }

    /**
     * The viewport must cover the OUTPUT surface, not the video. Their sizes only match by luck (a 16:9
     * stream on a 16:9 screen), and the UI resizes the surface AFTER this stage was created whenever the
     * stream's aspect changes (portrait iPhone, rotation). With the video size the picture was drawn
     * into a corner of the surface or cropped by it. Two EGL queries per frame are free next to a draw.
     */
    private fun _fitViewportToSurface(display: EGLDisplay, surface: EGLSurface) {
        if (!egl.eglQuerySurface(display, surface, EGL10.EGL_WIDTH, surfaceSize)) return
        val w = surfaceSize[0]
        if (!egl.eglQuerySurface(display, surface, EGL10.EGL_HEIGHT, surfaceSize)) return
        val h = surfaceSize[0]
        if (w <= 0 || h <= 0 || (w == viewportWidth && h == viewportHeight)) return
        if (viewportWidth != 0) Log.i(TAG, "output surface ${viewportWidth}x${viewportHeight} -> ${w}x${h}")
        viewportWidth = w
        viewportHeight = h
        GLES20.glViewport(0, 0, w, h)
    }

    /** Called on the GL thread by the SurfaceTexture frame-available listener. */
    private fun _onFrame() {
        if (!isValid) return
        val st = surfaceTexture ?: return
        val display = eglDisplay ?: return
        val surface = eglSurface ?: return
        val buf = vertexBuffer ?: return
        try {
            // Context was made current once in _initGl on this dedicated GL thread and stays current —
            // no per-frame eglMakeCurrent (that JNI call per frame added avoidable overhead).
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)

            _fitViewportToSurface(display, surface)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(shaderProgram)

            GLES20.glUniform1f(uStrength, strength.coerceIn(0f, 1f))
            GLES20.glUniform2f(uTexelSize, 1f / texWidth, 1f / texHeight)
            GLES20.glUniform1f(uContrast, contrast)
            GLES20.glUniform1f(uSaturation, saturation)

            // Bind OES texture to unit 0.
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(0x8D65, oesTexId)   // GL_TEXTURE_EXTERNAL_OES

            // Reused interleaved vertex buffer: [x, y, u, v] per vertex, 4 bytes each.
            val stride = 4 * 4   // 4 floats * 4 bytes
            buf.position(0)
            GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, stride, buf)
            GLES20.glEnableVertexAttribArray(aPosition)

            buf.position(2)   // skip past x,y to u,v
            GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, stride, buf)
            GLES20.glEnableVertexAttribArray(aTexCoord)

            val turns = quarterTurns and 3
            val shownAspect = if (turns % 2 == 0) videoAspect else if (videoAspect > 0f) 1f / videoAspect else 0f
            if (_fillCheckDue(shownAspect)) _checkOverhang(turns, shownAspect)

            // The picture covers the surface, whatever shape the UI gave it: exactly, when the surface
            // has the picture's shape (letterboxed view), centre-cropped when it is the whole screen.
            var shownX = 1f
            var shownY = 1f
            if (shownAspect > 0f && viewportHeight > 0) {
                val surfaceAspect = viewportWidth.toFloat() / viewportHeight
                if (surfaceAspect < shownAspect) shownX = surfaceAspect / shownAspect
                else shownY = shownAspect / surfaceAspect
            }
            _drawPicture(turns, shownX, shownY)

            if (egl.eglSwapBuffers(display, surface)) {
                swapFailures = 0
                // A frame the decoder renders carries its presentation time as the buffer's time stamp.
                drawnLate?.add(st.timestamp / 1_000_000)
            } else if (++swapFailures >= MAX_SWAP_FAILURES) {
                // The output surface is gone or broken: nothing reaches the screen any more. Say so and
                // stop, VideoRenderer rebuilds the path when it sees isValid == false. One failed swap
                // alone can be transient, so only a run of them counts.
                Log.e(TAG, "eglSwapBuffers failed $swapFailures times: 0x${Integer.toHexString(egl.eglGetError())}")
                isValid = false
            }
        } catch (t: Throwable) {
            // Do not crash the GL thread; mark invalid so VideoRenderer stops using the path.
            Log.e(TAG, "GL frame error: ${t.message}")
            isValid = false
        }
    }

    /**
     * Draws the picture over the whole viewport, turned by [turns] quarter turns counter-clockwise and showing
     * only the centred [shownX] x [shownY] fraction of it (1 = all). Turn and crop go into the texture
     * coordinates in front of the SurfaceTexture's own transform.
     */
    private fun _drawPicture(turns: Int, shownX: Float, shownY: Float) {
        Matrix.setIdentityM(pictureMatrix, 0)
        Matrix.translateM(pictureMatrix, 0, 0.5f, 0.5f, 0f)
        // Negative angle = counter-clockwise on screen, checked on the box with a screenshot.
        Matrix.rotateM(pictureMatrix, 0, -90f * turns, 0f, 0f, 1f)
        Matrix.scaleM(pictureMatrix, 0, shownX, shownY, 1f)
        Matrix.translateM(pictureMatrix, 0, -0.5f, -0.5f, 0f)
        Matrix.multiplyMM(uvMatrix, 0, texMatrix, 0, pictureMatrix, 0)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, uvMatrix, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** The share of the picture, per side, that hangs off the screen once it is zoomed to fill it. */
    private fun _overhang(shownAspect: Float): Float {
        if (shownAspect <= 0f || screenAspect <= 0f) return 0f
        val kept = if (shownAspect > screenAspect) screenAspect / shownAspect else shownAspect / screenAspect
        return (1f - kept) / 2f
    }

    /** True on the frames that should run [_checkOverhang]. Resets the verdict when there is no overhang. */
    private fun _fillCheckDue(shownAspect: Float): Boolean {
        if (_overhang(shownAspect) < MIN_OVERHANG) {
            blackChecksInRow = 0
            canFillScreen = false
            stillMark.reset()
            stillMarkCells = 0
            return false
        }
        if (++framesSinceFillCheck < FILL_CHECK_EVERY) return false
        framesSinceFillCheck = 0
        return true
    }

    /**
     * Updates [canFillScreen]. The overhang is a band along the left and right edges when the picture is
     * wider than the screen, along the top and bottom when it is narrower.
     *
     * The whole picture is drawn once more, small, into a corner of the back buffer and the two bands
     * are read back from there; the frame proper is drawn over it afterwards, so it is never seen. Small
     * keeps the read-back to a few kilobytes on a weak box GPU and still catches thin things such as a
     * player's time read-out, which a handful of sampled lines at full size did not. It has to be a
     * separate draw because a zoomed picture leaves the bands off the surface altogether.
     *
     * Going to "black" takes longer than leaving it, so a dark scene cut does not make the picture pump.
     */
    private fun _checkOverhang(turns: Int, shownAspect: Float) {
        val w = minOf(CHECK_WIDTH, viewportWidth)
        val h = minOf(CHECK_HEIGHT, viewportHeight)
        val sideBands = shownAspect > screenAspect
        // One pixel less than the band, to stay off the picture's own edge, which filtering smears.
        val band = ((if (sideBands) w else h) * _overhang(shownAspect)).toInt() - 1
        if (band < 1) return

        GLES20.glViewport(0, 0, w, h)
        _drawPicture(turns, 1f, 1f)
        val litA = if (sideBands) _brightCells(0, 0, band, h) else _brightCells(0, 0, w, band)
        val litB = if (sideBands) _brightCells(w - band, 0, band, h) else _brightCells(0, h - band, w, band)
        GLES20.glViewport(0, 0, viewportWidth, viewportHeight)

        // A logo that stands still in a band counts as black. A turn moves it, so start over.
        if (turns != stillMarkTurns) {
            stillMarkTurns = turns
            stillMark.reset()
        }
        val now = SystemClock.uptimeMillis()
        val inUseA = stillMark.filter(0, litA, now)
        val inUseB = stillMark.filter(1, litB, now)
        val black = inUseA == 0L && inUseB == 0L
        if ((stillMark.marks == 0) != (stillMarkCells == 0)) {
            Log.i(TAG, if (stillMark.marks > 0) "still mark in the bands (${stillMark.marks} cells) -> counts as black"
                else "still mark in the bands gone")
        }
        stillMarkCells = stillMark.marks

        if (black) {
            brightChecksInRow = 0
            if (++blackChecksInRow >= BLACK_CHECKS_TO_FILL && !canFillScreen) {
                canFillScreen = true
                Log.i(TAG, "${if (sideBands) "side" else "top and bottom"} bands black " +
                    "(${(_overhang(shownAspect) * 100).toInt()}% each) -> picture can fill the screen")
            }
        } else {
            blackChecksInRow = 0
            if (++brightChecksInRow >= BRIGHT_CHECKS_TO_FIT && canFillScreen) {
                canFillScreen = false
                Log.i(TAG, "bands in use -> whole picture")
            }
        }
    }

    /**
     * The parts of the given rectangle of the back buffer that are not black, 0 when it is all black.
     * The rectangle is cut into [StillMarkFilter.CELLS] cells, 4 across its short side, one bit each;
     * a cell is lit when it holds more than [BRIGHT_PIXELS_ALLOWED] bright pixels.
     */
    private fun _brightCells(x: Int, y: Int, w: Int, h: Int): Long {
        val bytes = w * h * 4
        val buf = readBuf?.takeIf { it.capacity() >= bytes }
            ?: java.nio.ByteBuffer.allocateDirect(bytes).also { readBuf = it; readBytes = ByteArray(bytes) }
        buf.clear()
        GLES20.glReadPixels(x, y, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        buf.get(readBytes, 0, bytes)
        val cols = if (w >= h) StillMarkFilter.CELLS / 4 else 4
        val rows = StillMarkFilter.CELLS / cols
        cellBright.fill(0)
        var lit = 0L
        var p = 0
        for (py in 0 until h) {
            val rowStart = py * rows / h * cols
            for (px in 0 until w) {
                val r = readBytes[p].toInt() and 0xFF
                val g = readBytes[p + 1].toInt() and 0xFF
                val b = readBytes[p + 2].toInt() and 0xFF
                if (r > BLACK_MAX || g > BLACK_MAX || b > BLACK_MAX) {
                    val cell = rowStart + px * cols / w
                    if (++cellBright[cell] > BRIGHT_PIXELS_ALLOWED) lit = lit or (1L shl cell)
                }
                p += 4
            }
        }
        return lit
    }

    /** Compile + link a GLES2 program; throws on any error. Called on GL thread. */
    private fun _buildProgram(vertSrc: String, fragSrc: String): Int {
        val vert = _compileShader(GLES20.GL_VERTEX_SHADER, vertSrc)
        val frag = _compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc)
        val prog = GLES20.glCreateProgram()
        check(prog != 0) { "glCreateProgram failed" }
        GLES20.glAttachShader(prog, vert)
        GLES20.glAttachShader(prog, frag)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw RuntimeException("Program link failed: $log")
        }
        GLES20.glDeleteShader(vert)
        GLES20.glDeleteShader(frag)
        return prog
    }

    private fun _compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        check(shader != 0) { "glCreateShader($type) failed" }
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw RuntimeException("Shader compile failed (type=$type): $log")
        }
        return shader
    }

    /** Tear down all GL resources. Called on the GL thread from [release]. */
    private fun _releaseGl() {
        vertexBuffer = null
        surfaceTexture?.release()
        surfaceTexture = null

        if (oesTexId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
            oesTexId = 0
        }
        if (shaderProgram != 0) {
            GLES20.glDeleteProgram(shaderProgram)
            shaderProgram = 0
        }

        val display = eglDisplay ?: return
        egl.eglMakeCurrent(display, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_CONTEXT)
        eglSurface?.let { egl.eglDestroySurface(display, it) }
        eglContext?.let { egl.eglDestroyContext(display, it) }
        egl.eglTerminate(display)
        eglDisplay = null
        eglContext = null
        eglSurface = null
        Log.i(TAG, "GlSharpen released")
    }

    companion object {
        private const val TAG = "GlSharpenRenderer"
        private const val MAX_SWAP_FAILURES = 3

        // Black overhang detection. A phone held sideways on a 16:9 screen has 9% of its picture hanging
        // off each side; much less than that is not worth a zoom.
        private const val MIN_OVERHANG = 0.02f
        private const val FILL_CHECK_EVERY = 6         // frames, ~5 checks a second at 30fps
        private const val BLACK_CHECKS_TO_FILL = 6     // ~1.2s of black bands before zooming in
        private const val BRIGHT_CHECKS_TO_FIT = 2     // ~0.4s of something in the bands before zooming out
        private const val CHECK_WIDTH = 480            // size of the small copy the bands are read from
        private const val CHECK_HEIGHT = 270
        private const val BLACK_MAX = 32               // 0..255, above encoder noise on a black bar
        private const val BRIGHT_PIXELS_ALLOWED = 3    // per cell of a band, in the small copy
    }
}
