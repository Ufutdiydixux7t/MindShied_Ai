package com.mindguard.platform.accessibility

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReelsLimitPolicyTest {
    @Test
    fun inactivePeriodFallsBackToGlobalZeroLimitImmediately() {
        assertTrue(
            ReelsLimitPolicy.isExceeded(
                usedSeconds = 50_000L,
                globalLimitMinutes = 0,
                periodsEnabled = true,
                activePeriodLimitMinutes = null
            )
        )
    }

    @Test
    fun inactivePeriodFallsBackToPositiveGlobalLimit() {
        assertFalse(
            ReelsLimitPolicy.isExceeded(
                usedSeconds = 59L,
                globalLimitMinutes = 1,
                periodsEnabled = true,
                activePeriodLimitMinutes = null
            )
        )
        assertTrue(
            ReelsLimitPolicy.isExceeded(
                usedSeconds = 60L,
                globalLimitMinutes = 1,
                periodsEnabled = true,
                activePeriodLimitMinutes = null
            )
        )
    }

    @Test
    fun zeroMinuteActivePeriodBlocksImmediately() {
        assertTrue(
            ReelsLimitPolicy.isExceeded(
                usedSeconds = 0L,
                globalLimitMinutes = 30,
                periodsEnabled = true,
                activePeriodLimitMinutes = 0
            )
        )
    }

    @Test
    fun activePeriodLimitIsAppliedAtExactSecond() {
        assertFalse(
            ReelsLimitPolicy.isExceeded(
                usedSeconds = 119L,
                globalLimitMinutes = 30,
                periodsEnabled = true,
                activePeriodLimitMinutes = 2
            )
        )
        assertTrue(
            ReelsLimitPolicy.isExceeded(
                usedSeconds = 120L,
                globalLimitMinutes = 30,
                periodsEnabled = true,
                activePeriodLimitMinutes = 2
            )
        )
    }

    @Test
    fun globalLimitIsAppliedWhenPeriodsAreDisabled() {
        assertTrue(
            ReelsLimitPolicy.isExceeded(
                usedSeconds = 60L,
                globalLimitMinutes = 1,
                periodsEnabled = false,
                activePeriodLimitMinutes = null
            )
        )
    }
}
