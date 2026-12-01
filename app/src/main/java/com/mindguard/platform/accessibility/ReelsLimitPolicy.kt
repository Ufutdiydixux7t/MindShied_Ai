package com.mindguard.platform.accessibility

/** Pure limit decision shared by the accessibility service and local JVM tests. */
internal object ReelsLimitPolicy {
    fun isExceeded(
        usedSeconds: Long,
        globalLimitMinutes: Int,
        periodsEnabled: Boolean,
        activePeriodLimitMinutes: Int?
    ): Boolean {
        val limitMinutes = if (periodsEnabled && activePeriodLimitMinutes != null) {
            activePeriodLimitMinutes
        } else {
            globalLimitMinutes
        }
        if (limitMinutes <= 0) return true
        return usedSeconds.coerceAtLeast(0L) >= limitMinutes.toLong() * 60L
    }
}
