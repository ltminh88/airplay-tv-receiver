package io.github.jqssun.airplay.renderer

/**
 * Lets a small thing that stands still in the bars around a picture count as black.
 *
 * A channel's logo in the corner of a film player sits in the side bar of a phone held sideways for
 * the whole film, and would keep the picture from ever being zoomed to fill the screen. Each bar is
 * cut into [CELLS] cells. A cell that has been lit without a break for [STILL_MS] is taken for such a
 * mark and left out, as long as its bar has at most [MAX_CELLS] of them lit. Player controls go away
 * again before that or cover more, so they still count. Not thread-safe: one caller thread.
 */
internal class StillMarkFilter {
    // Per cell of both bars: since when it has been lit without a break (0 = dark), and when last.
    private val litSinceMs = LongArray(2 * CELLS)
    private val litLastMs = LongArray(2 * CELLS)
    private val marksPerBar = IntArray(2)

    /** Cells taken for a mark at the last [filter] call of each bar, both bars together. */
    val marks: Int get() = marksPerBar[0] + marksPerBar[1]

    fun reset() {
        litSinceMs.fill(0L)
        marksPerBar.fill(0)
    }

    /**
     * Call once per check for each bar (0 or 1) with its lit cells, one bit per cell.
     * Returns the lit cells that still count; 0 means the bar is black.
     */
    fun filter(bar: Int, lit: Long, nowMs: Long): Long {
        var still = 0L
        val base = bar * CELLS
        for (cell in 0 until CELLS) {
            val i = base + cell
            val bit = 1L shl cell
            if (lit and bit != 0L) {
                if (litSinceMs[i] == 0L) litSinceMs[i] = nowMs
                litLastMs[i] = nowMs
            } else if (litSinceMs[i] != 0L && nowMs - litLastMs[i] > GAP_MS) {
                litSinceMs[i] = 0L
            }
            if (litSinceMs[i] != 0L && nowMs - litSinceMs[i] >= STILL_MS) still = still or bit
        }
        // Only what is lit now is weighed: a cell that has just gone dark keeps its time for GAP_MS.
        if (java.lang.Long.bitCount(still and lit) > MAX_CELLS) {
            marksPerBar[bar] = 0
            return lit
        }
        marksPerBar[bar] = java.lang.Long.bitCount(still)
        return lit and still.inv()
    }

    companion object {
        const val CELLS = 64                  // per bar, one bit each
        private const val STILL_MS = 3_000L   // player controls hide themselves sooner than this
        private const val GAP_MS = 500L       // a lit cell may go dark this long and still be the same mark
        // A YouTube channel logo lit 3 cells of a phone's side bar (MXQ Pro, 2026-12-28). Twice that is
        // still a mark; controls and captions that stay on screen cover more and must not be cut off.
        private const val MAX_CELLS = 6
    }
}
