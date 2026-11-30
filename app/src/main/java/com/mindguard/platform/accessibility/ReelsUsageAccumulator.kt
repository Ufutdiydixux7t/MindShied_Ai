package com.mindguard.platform.accessibility

/** Accumulates monotonic elapsed time without losing sub-second monitor intervals. */
internal class ReelsUsageAccumulator(
    private val maxIntervalMillis: Long = DEFAULT_MAX_INTERVAL_MILLIS
) {
    private var lastAccountedAtMillis: Long? = null
    private var remainderMillis: Long = 0L

    fun start(nowMillis: Long) {
        lastAccountedAtMillis = nowMillis
        remainderMillis = 0L
    }

    /** Returns newly completed whole seconds, retaining the fractional remainder. */
    fun consumeWholeSeconds(nowMillis: Long): Int {
        val previous = lastAccountedAtMillis
        if (previous == null) {
            start(nowMillis)
            return 0
        }

        val elapsedMillis = (nowMillis - previous).coerceIn(0L, maxIntervalMillis)
        lastAccountedAtMillis = nowMillis
        val accumulatedMillis = remainderMillis + elapsedMillis
        val wholeSeconds = (accumulatedMillis / MILLIS_PER_SECOND).toInt()
        remainderMillis = accumulatedMillis % MILLIS_PER_SECOND
        return wholeSeconds
    }

    fun reset() {
        lastAccountedAtMillis = null
        remainderMillis = 0L
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
        const val DEFAULT_MAX_INTERVAL_MILLIS = 2_000L
    }
}
