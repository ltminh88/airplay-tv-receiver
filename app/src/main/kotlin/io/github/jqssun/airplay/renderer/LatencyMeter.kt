package io.github.jqssun.airplay.renderer

/**
 * How late frames are at one point of the pipeline, in ms after the time the sender stamped on them.
 * UxPlay converts that stamp to this device's wall clock (its NTP exchange with the sender), so the
 * number includes the sender's own capture and encode time and the network. Added to from one thread,
 * read and cleared once a second from another.
 */
internal class LatencyMeter {
    private var count = 0
    private var sumMs = 0L
    private var maxMs = Long.MIN_VALUE

    /** [frameTimeMs] is the frame's stamp on this device's wall clock. */
    @Synchronized fun add(frameTimeMs: Long) {
        val late = System.currentTimeMillis() - frameTimeMs
        if (late < -MAX_MS || late > MAX_MS) return   // a replayed old frame, or a stamp that is no time
        count++
        sumMs += late
        if (late > maxMs) maxMs = late
    }

    /** "average/worst" in ms since the last call, "-" when no frame came by. */
    @Synchronized fun drain(): String {
        val text = if (count == 0) "-" else "${sumMs / count}/$maxMs"
        count = 0
        sumMs = 0L
        maxMs = Long.MIN_VALUE
        return text
    }

    private companion object {
        const val MAX_MS = 10_000L
    }
}
