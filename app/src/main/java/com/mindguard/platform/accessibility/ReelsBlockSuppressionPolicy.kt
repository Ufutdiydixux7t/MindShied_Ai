package com.mindguard.platform.accessibility

/** Suppress stale events after dismissing the overlay, but never suppress fresh user navigation. */
internal object ReelsBlockSuppressionPolicy {
    fun shouldSuppress(nowMillis: Long, suppressUntilMillis: Long, freshUserInteraction: Boolean): Boolean =
        nowMillis < suppressUntilMillis && !freshUserInteraction

    fun shouldSuppressExitTransition(
        exitInProgress: Boolean,
        targetPackage: String?,
        currentPackage: String,
        explicitReelsEntryClick: Boolean
    ): Boolean = exitInProgress && targetPackage != null && currentPackage == targetPackage &&
            !explicitReelsEntryClick
}
