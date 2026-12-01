package com.mindguard.platform.accessibility

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReelsBlockSuppressionPolicyTest {
    @Test
    fun staleEventsAreSuppressedOnlyUntilDeadline() {
        assertTrue(ReelsBlockSuppressionPolicy.shouldSuppress(100L, 200L, freshUserInteraction = false))
        assertFalse(ReelsBlockSuppressionPolicy.shouldSuppress(200L, 200L, freshUserInteraction = false))
    }

    @Test
    fun freshClickOrScrollIsNeverSuppressed() {
        assertFalse(ReelsBlockSuppressionPolicy.shouldSuppress(100L, 200L, freshUserInteraction = true))
    }

    @Test
    fun currentBlockedAppEventsAreSuppressedDuringExitTransition() {
        assertTrue(
            ReelsBlockSuppressionPolicy.shouldSuppressExitTransition(
                exitInProgress = true,
                targetPackage = "com.google.android.youtube",
                currentPackage = "com.google.android.youtube",
                explicitReelsEntryClick = false
            )
        )
    }

    @Test
    fun explicitReentryOrDifferentPackageIsNotSuppressed() {
        assertFalse(
            ReelsBlockSuppressionPolicy.shouldSuppressExitTransition(
                exitInProgress = true,
                targetPackage = "com.google.android.youtube",
                currentPackage = "com.google.android.youtube",
                explicitReelsEntryClick = true
            )
        )
        assertFalse(
            ReelsBlockSuppressionPolicy.shouldSuppressExitTransition(
                exitInProgress = true,
                targetPackage = "com.google.android.youtube",
                currentPackage = "com.android.launcher",
                explicitReelsEntryClick = false
            )
        )
    }
}
