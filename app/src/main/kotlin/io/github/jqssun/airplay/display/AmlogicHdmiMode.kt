package io.github.jqssun.airplay.display

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import kotlin.system.exitProcess

/**
 * HDMI output mode of Amlogic boxes (X96, H96, Tanix and the like).
 *
 * These boxes follow the TV's preferred mode, and a 4K TV whose port takes 4K only at 24-30 Hz gets
 * `2160p30hz`. Half of a 60 fps mirror stream is then never shown, and a drawn frame waits about
 * three 33 ms refresh periods before it is on screen (110 ms measured on an X96Air, 31 ms after the
 * change to `1080p60hz`). Android's display API does not show any of this: it reports one fixed mode.
 *
 * Reading goes through sysfs. Changing goes through Amlogic's systemcontrol service, reached with
 * the box's own `droidlogic.jar` in a short-lived `app_process`: the jar's JNI library sits in
 * /vendor/lib, which an app's class loader does not search on Android 9. Both need a box whose
 * SELinux is permissive, the usual state of these boxes. Anywhere else the reads return nothing and
 * the change returns false.
 */
object AmlogicHdmiMode {
    private const val TAG = "AmlogicHdmiMode"
    private const val MODE_NODE = "/sys/class/display/mode"
    private const val OFFERED_NODE = "/sys/class/amhdmitx/amhdmitx0/disp_cap"
    private const val DROIDLOGIC_JAR = "/vendor/framework/droidlogic.jar"
    private const val JNI_LIBRARY = "libsystemcontrol_jni.so"
    private const val SMOOTH_FROM_HZ = 50
    private const val HELPER_TIMEOUT_MS = 20_000L
    private const val RESYNC_WAIT_MS = 6_000L
    private val REFRESH = Regex("""(\d+)hz""")

    /** For example `2160p30hz`; null when this is not an Amlogic box or the node cannot be read. */
    fun currentMode(): String? = _read(MODE_NODE)?.trim()?.takeIf { it.isNotEmpty() }

    /** Modes the TV offers on this port. sysfs marks the TV's preferred one with a trailing `*`. */
    fun offeredModes(): List<String> =
        _read(OFFERED_NODE)?.lines()?.map { it.trim().removeSuffix("*") }?.filter { it.isNotEmpty() }
            ?: emptyList()

    /** True for the 24/25/30 Hz modes. A mode without a rate in its name (cvbs) counts as fine. */
    fun isSlow(mode: String): Boolean {
        val hz = REFRESH.find(mode)?.groupValues?.get(1)?.toIntOrNull() ?: return false
        return hz < SMOOTH_FROM_HZ
    }

    /**
     * The mode to use instead of a slow one, or null when the TV offers none: 60 Hz before 50 Hz, and
     * the current height before 1080p (which the app draws anyway) and 720p.
     */
    fun fasterMode(current: String, offered: List<String>): String? {
        if (!isSlow(current)) return null
        val height = current.substringBefore('p', "")
        val wanted = listOf("${height}p60hz", "1080p60hz", "${height}p50hz", "1080p50hz", "720p60hz", "720p50hz")
        return wanted.firstOrNull { it in offered && it != current }
    }

    /**
     * Ask systemcontrol for [mode] and wait until the output has it. The TV re-syncs for two or three
     * seconds, so call this off the main thread. The box keeps the mode over reboots and stops
     * following the TV's preferred mode.
     */
    fun switchTo(context: Context, mode: String): Boolean {
        val (runner, libraries) = _helperRuntime() ?: return false
        try {
            val helper = ProcessBuilder(runner, "/system/bin", AmlogicModeCli::class.java.name, mode)
                .redirectErrorStream(true)
            helper.environment()["CLASSPATH"] = "${context.applicationInfo.sourceDir}:$DROIDLOGIC_JAR"
            helper.environment()["LD_LIBRARY_PATH"] = libraries
            val process = helper.start()
            if (!_finished(process, HELPER_TIMEOUT_MS)) {
                process.destroy()
                Log.w(TAG, "mode helper did not finish")
                return false
            }
            if (process.exitValue() != 0) {
                val output = process.inputStream.bufferedReader().readText().trim()
                Log.w(TAG, "mode helper failed (${process.exitValue()}): $output")
                return false
            }
        } catch (e: Exception) {
            Log.w(TAG, "mode helper could not run: $e")
            return false
        }
        val deadline = System.currentTimeMillis() + RESYNC_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (currentMode() == mode) return true
            Thread.sleep(250)
        }
        return false
    }

    /** `Process.waitFor(timeout, unit)` only exists from Android 8.0, so poll the exit value. */
    private fun _finished(process: Process, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs   // not the wall clock: NTP moves it at boot
        while (true) {
            try {
                process.exitValue()
                return true
            } catch (_: IllegalThreadStateException) {
                if (SystemClock.elapsedRealtime() >= deadline) return false
                Thread.sleep(100)
            }
        }
    }

    /** `app_process` and the library folders of the userspace that has the JNI library. */
    private fun _helperRuntime(): Pair<String, String>? {
        if (!File(DROIDLOGIC_JAR).exists()) return null
        if (File("/vendor/lib64/$JNI_LIBRARY").exists() && File("/system/bin/app_process64").exists()) {
            return "/system/bin/app_process64" to "/vendor/lib64:/system/lib64"
        }
        if (File("/vendor/lib/$JNI_LIBRARY").exists()) {
            val runner = if (File("/system/bin/app_process32").exists()) "app_process32" else "app_process"
            return "/system/bin/$runner" to "/vendor/lib:/system/lib"
        }
        return null
    }

    private fun _read(path: String): String? = try {
        File(path).readText()
    } catch (_: Exception) {
        null   // not an Amlogic box, or SELinux keeps apps out of sysfs
    }
}

/**
 * Entry point of the helper process started by [AmlogicHdmiMode.switchTo]. It runs in `app_process`
 * with `droidlogic.jar` on the class path, not inside the app. Kept by name in proguard-rules.pro.
 */
object AmlogicModeCli {
    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args.firstOrNull() ?: exitProcess(2)
        try {
            val manager = Class.forName("com.droidlogic.app.SystemControlManager")
            val instance = manager.getMethod("getInstance").invoke(null)
            // With "best mode" on, the box returns to the TV's preferred mode at the next boot or hot-plug.
            manager.getMethod("setBootenv", String::class.java, String::class.java)
                .invoke(instance, "ubootenv.var.is.bestmode", "false")
            manager.getMethod("setMboxOutputMode", String::class.java).invoke(instance, mode)
        } catch (t: Throwable) {
            println(t.cause ?: t)
            exitProcess(1)
        }
        exitProcess(0)
    }
}
