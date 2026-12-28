package io.github.jqssun.airplay

import android.content.Context
import android.os.Build
import android.provider.Settings

/** The name this receiver shows in a sender's AirPlay list. */
object ServerName {
    const val FALLBACK = "Android AirPlay"

    // The RAOP service is announced as "<12 hex digits>@<name>", and one DNS label holds 63 bytes.
    private const val MAX_BYTES = 50
    private val GAPS = Regex("[\\s\\p{Cntrl}]+")

    /**
     * The name typed in Settings, else the box's own name, so two boxes on one network can be told
     * apart. The box's name is the one from Android's settings (Device name), else its model.
     */
    fun resolve(context: Context, typed: String?): String =
        choose(typed, deviceName(context), Build.MODEL.takeUnless { it == Build.UNKNOWN })

    internal fun choose(vararg candidates: String?): String =
        candidates.firstNotNullOfOrNull(::clean) ?: FALLBACK

    private fun clean(raw: String?): String? {
        val tidy = raw?.replace(GAPS, " ")?.trim().orEmpty()
        return cutToBytes(tidy, MAX_BYTES).trim().ifEmpty { null }
    }

    private fun cutToBytes(text: String, maxBytes: Int): String {
        var bytes = 0
        var end = 0
        while (end < text.length) {
            val codePoint = text.codePointAt(end)
            val size = when {
                codePoint < 0x80 -> 1
                codePoint < 0x800 -> 2
                codePoint < 0x10000 -> 3
                else -> 4
            }
            if (bytes + size > maxBytes) break
            bytes += size
            end += Character.charCount(codePoint)
        }
        return text.substring(0, end)
    }

    private fun deviceName(context: Context): String? = try {
        // Settings.Global.DEVICE_NAME; the constant is API 25, the key is older.
        Settings.Global.getString(context.contentResolver, "device_name")
    } catch (e: RuntimeException) {
        null
    }
}
