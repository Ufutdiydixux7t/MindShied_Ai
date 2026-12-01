package com.mindguard.platform.accessibility

/** Accessibility facts collected from one pass over the foreground app's view tree. */
internal data class ReelsSurfaceEvidence(
    val selectedReelsTab: Boolean = false,
    val selectedNonReelsTab: Boolean = false,
    val reelsLabelVisible: Boolean = false,
    val feedLabelVisible: Boolean = false,
    val largeReelsNode: Boolean = false,
    val largeMediaNode: Boolean = false,
    val largeVerticalScroller: Boolean = false,
    val hasLikeAction: Boolean = false,
    val hasCommentAction: Boolean = false,
    val hasShareAction: Boolean = false,
    val hasVerticalActionRail: Boolean = false
) {
    val actionCount: Int
        get() = listOf(hasLikeAction, hasCommentAction, hasShareAction).count { it }
}

/** Multi-signal rules: generic scrolling, a video, or an action button alone is not Reels evidence. */
internal object ReelsSurfaceEvidencePolicy {
    fun isTikTokSurface(evidence: ReelsSurfaceEvidence, reelsEntryClicked: Boolean): Boolean {
        if (reelsEntryClicked) return true
        if (evidence.selectedNonReelsTab) return false
        if (evidence.largeReelsNode || evidence.largeMediaNode) return true
        return evidence.largeVerticalScroller &&
                (evidence.actionCount >= 1 || evidence.reelsLabelVisible || evidence.feedLabelVisible)
    }

    fun isYouTubeShortsSurface(visibleShortsMarker: Boolean, shortsEntryClicked: Boolean): Boolean =
        shortsEntryClicked || visibleShortsMarker

    /** Instagram's existing working path is preserved, but ordinary Home posts need stronger proof. */
    fun isInstagramSurface(evidence: ReelsSurfaceEvidence, reelsEntryClicked: Boolean): Boolean {
        if (reelsEntryClicked) return true
        if (evidence.selectedNonReelsTab) {
            return evidence.largeMediaNode && evidence.hasVerticalActionRail &&
                    evidence.actionCount >= 2 &&
                    (evidence.reelsLabelVisible || evidence.largeReelsNode)
        }
        if (evidence.selectedReelsTab || evidence.largeReelsNode) return true
        // A large post video with Like/Comment alone is common on Home; require Reels context or a vertical rail.
        if (evidence.largeMediaNode && evidence.actionCount >= 2 &&
            (evidence.reelsLabelVisible || evidence.hasVerticalActionRail)
        ) return true
        // Some builds expose the vertical rail and actions but omit the player's resource ID.
        if (evidence.largeVerticalScroller && evidence.hasVerticalActionRail && evidence.actionCount >= 2) return true
        return false
    }

    /**
     * Facebook-specific fallback supports Reels trees with no explicit Reels text or ID
     * when a tall player or vertical viewer scroller agrees with a vertical action rail.
     */
    fun isFacebookSurface(evidence: ReelsSurfaceEvidence, reelsEntryClicked: Boolean): Boolean {
        if (reelsEntryClicked) return true
        if (evidence.selectedNonReelsTab) {
            return evidence.largeMediaNode && evidence.hasVerticalActionRail &&
                    evidence.actionCount >= 2 &&
                    (evidence.reelsLabelVisible || evidence.largeReelsNode)
        }
        if (evidence.selectedReelsTab || evidence.largeReelsNode) return true
        if (evidence.largeMediaNode && evidence.hasVerticalActionRail && evidence.actionCount >= 2) {
            return true
        }
        // The vertical arrangement is strong evidence even when the app omits the Reels label.
        if (evidence.largeVerticalScroller && evidence.hasVerticalActionRail && evidence.actionCount >= 2) {
            return true
        }
        if (evidence.largeMediaNode && evidence.reelsLabelVisible && evidence.actionCount >= 3) return true
        return false
    }
}

/** Keeps a tracked session only through a brief evidence gap, never after a confirmed non-Reels tab. */
internal object ReelsSurfaceSessionPolicy {
    fun shouldKeepAfterMiss(
        activeSurfaceMatchesPackage: Boolean,
        nowMillis: Long,
        lastConfirmedAtMillis: Long,
        gracePeriodMillis: Long,
        confirmedNonReelsSurface: Boolean
    ): Boolean {
        if (!activeSurfaceMatchesPackage || confirmedNonReelsSurface || nowMillis < lastConfirmedAtMillis) {
            return false
        }
        return nowMillis - lastConfirmedAtMillis <= gracePeriodMillis
    }
}
