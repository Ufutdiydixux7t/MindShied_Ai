package com.mindguard.platform.accessibility

import org.junit.Assert.assertEquals
import org.junit.Test

class ReelsUsageAccumulatorTest {
    @Test
    fun subSecondTicksAccumulateIntoWholeSeconds() {
        val accumulator = ReelsUsageAccumulator()
        accumulator.start(10_000L)

        assertEquals(0, accumulator.consumeWholeSeconds(10_250L))
        assertEquals(0, accumulator.consumeWholeSeconds(10_500L))
        assertEquals(0, accumulator.consumeWholeSeconds(10_750L))
        assertEquals(1, accumulator.consumeWholeSeconds(11_000L))
    }

    @Test
    fun fractionalRemainderCarriesAcrossTicks() {
        val accumulator = ReelsUsageAccumulator()
        accumulator.start(0L)

        assertEquals(1, accumulator.consumeWholeSeconds(1_400L))
        assertEquals(0, accumulator.consumeWholeSeconds(1_900L))
        assertEquals(1, accumulator.consumeWholeSeconds(2_500L))
    }

    @Test
    fun longMonitorPauseIsCappedToPreventCountingStaleTime() {
        val accumulator = ReelsUsageAccumulator(maxIntervalMillis = 2_000L)
        accumulator.start(1_000L)

        assertEquals(2, accumulator.consumeWholeSeconds(20_000L))
    }

    @Test
    fun resetClearsTheSessionAndFractionalRemainder() {
        val accumulator = ReelsUsageAccumulator()
        accumulator.start(1_000L)
        assertEquals(0, accumulator.consumeWholeSeconds(1_500L))

        accumulator.reset()
        assertEquals(0, accumulator.consumeWholeSeconds(10_000L))
        assertEquals(1, accumulator.consumeWholeSeconds(11_000L))
    }
}
