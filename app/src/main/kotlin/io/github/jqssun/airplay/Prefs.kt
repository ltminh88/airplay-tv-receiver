package io.github.jqssun.airplay

import android.media.MediaFormat

/** Centralized preference keys and defaults. */
object Prefs {
    const val NAME = "settings"

    // Empty or unset: the box's own name, see ServerName.
    const val SERVER_NAME = "server_name"
    const val SERVER_PORT = "server_port"; const val DEF_SERVER_PORT = 7000
    const val AUTO_START = "auto_start"; const val DEF_AUTO_START = true
    const val BOOT_AUTO_START = "boot_auto_start"; const val DEF_BOOT_AUTO_START = true
    const val H265_ENABLED = "h265_enabled"; const val DEF_H265_ENABLED = true
    // Default ON with FULL-range BT.709 (set in VideoRenderer): matches desktop mirror color so the
    // image isn't washed out (LIMITED) nor harsh/oversaturated (no tag, decoder over-expands).
    const val ENFORCE_SDR = "enforce_sdr"; const val DEF_ENFORCE_SDR = true
    val KEY_ALLOW_FRAME_DROP: String = MediaFormat.KEY_ALLOW_FRAME_DROP; const val DEF_KEY_ALLOW_FRAME_DROP = true
    val KEY_PRIORITY: String = MediaFormat.KEY_PRIORITY; const val DEF_KEY_PRIORITY = true
    val KEY_OPERATING_RATE: String = MediaFormat.KEY_OPERATING_RATE; const val DEF_KEY_OPERATING_RATE = false
    // Default OFF: NTP-scheduled releaseOutputBuffer timestamps are unreliable on low-end
    // Amlogic/MediaTek decoders (Android 9 / API<30) and cause visible frame flicker. Immediate
    // render (releaseOutputBuffer(idx, true)) is the robust default; scheduling stays available as
    // an advanced opt-in for SoCs that honor render-at-timestamp.
    const val SCHEDULED_OUTPUT_BUFFER_RELEASE = "scheduled_output_buffer_release"; const val DEF_SCHEDULED_OUTPUT_BUFFER_RELEASE = false
    const val AUDIO_BUFFER_MULTIPLIER = "audio_buffer_multiplier"; const val DEF_AUDIO_BUFFER_MULTIPLIER = 4
    const val ALAC_ENABLED = "alac_enabled"; const val DEF_ALAC_ENABLED = false
    const val SW_ALAC_ENABLED = "sw_alac_enabled"; const val DEF_SW_ALAC_ENABLED = true
    const val AAC_ENABLED = "aac_enabled"; const val DEF_AAC_ENABLED = true
    const val RESOLUTION = "resolution"; const val DEF_RESOLUTION = "auto"
    const val MAX_FPS = "max_fps"; const val DEF_MAX_FPS = 60
    const val OVERSCANNED = "overscanned"; const val DEF_OVERSCANNED = false
    const val REQUIRE_PIN = "require_pin"; const val DEF_REQUIRE_PIN = false
    const val ALLOW_NEW_CONN = "allow_new_conn"; const val DEF_ALLOW_NEW_CONN = false
    const val AUDIO_LATENCY_MS = "audio_latency_ms"; const val DEF_AUDIO_LATENCY_MS = -1
    const val DEBUG_ENABLED = "debug_enabled"; const val DEF_DEBUG_ENABLED = false
    const val DEVELOPER_OPTIONS = "developer_options"; const val DEF_DEVELOPER_OPTIONS = false
    const val BENCHMARK_LOG = "benchmark_log"; const val DEF_BENCHMARK_LOG = false
    const val IDLE_PREVIEW = "idle_preview"; const val DEF_IDLE_PREVIEW = false
    const val AUTO_FULLSCREEN = "auto_fullscreen"; const val DEF_AUTO_FULLSCREEN = true
    // Zoom a picture that does not have the screen's shape to fill it while the part that would be cut
    // off is black (a 16:9 film on a phone held sideways). Detection runs in the GL pass, so it needs
    // SHARPEN_ENABLED.
    const val AUTO_FILL = "auto_fill"; const val DEF_AUTO_FILL = true
    const val AUTO_AUDIO_MODE = "auto_audio_mode"; const val DEF_AUTO_AUDIO_MODE = true
    const val LAUNCH_ON_CONNECT = "launch_on_connect"; const val DEF_LAUNCH_ON_CONNECT = true
    // Amlogic boxes: leave a 24-30 Hz HDMI mode for a 60 Hz one the TV offers (see AmlogicHdmiMode).
    const val AUTO_HDMI_60HZ = "auto_hdmi_60hz"; const val DEF_AUTO_HDMI_60HZ = true
    // GL sharpening: applies an unsharp-mask GLES2 pass between decoder and display Surface.
    // Strength is stored as int 0-100 (maps to float 0..1 in VideoRenderer) so SharedPreferences
    // sliders / ADB commands use whole-number percentages.
    const val SHARPEN_ENABLED = "sharpen_enabled"; const val DEF_SHARPEN_ENABLED = true
    // Default 0 = the unsharp taps are skipped (see shader), so the GL pass is the cheap colour-only path
    // (contrast+saturation) that a weak box GPU can hold at 60fps. Raise only if the GPU can afford it.
    const val SHARPEN_STRENGTH = "sharpen_strength"; const val DEF_SHARPEN_STRENGTH = 0
    // Contrast & saturation applied in the same GL pass. Stored as int percent of the multiplier:
    // 100 = unchanged (x1.0), 115 = x1.15, etc. Defaults give a mild punch-up to counter the slightly
    // washed-out look of the low-bitrate mirror stream, without looking unnatural.
    const val SHARPEN_CONTRAST = "sharpen_contrast"; const val DEF_SHARPEN_CONTRAST = 101
    const val SHARPEN_SATURATION = "sharpen_saturation"; const val DEF_SHARPEN_SATURATION = 102
}
