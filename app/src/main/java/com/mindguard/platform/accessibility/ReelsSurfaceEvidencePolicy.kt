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

/** Conservative multi-signal rules: a generic feed or an isolated button is not enough. */
internal object ReelsSurfaceEvidencePolicy {
    fun isTikTokSurface(evidence: ReelsSurfaceEvidence, reelsEntryClicked: Boolean): Boolean {
        if (reelsEntryClicked) return true
        if (evidence.selectedNonReelsTab && !evidence.largeReelsNode && !evidence.largeMediaNode) {
            return false
        }
        if (evidence.largeReelsNode || evidence.largeMediaNode) return true
        if (evidence.largeVerticalScroller && evidence.actionCount >= 2) return true
        return evidence.largeVerticalScroller && evidence.feedLabelVisible && evidence.actionCount >= 1
    }

    fun isInstagramOrFacebookSurface(
        evidence: ReelsSurfaceEvidence,
        reelsEntryClicked: Boolean
    ): Boolean {
        if (reelsEntryClicked || evidence.selectedReelsTab || evidence.largeReelsNode) return true
        if (evidence.largeMediaNode && evidence.actionCount >= 2) return true
        return evidence.largeVerticalScroller && evidence.hasVerticalActionRail && evidence.actionCount >= 2
    }
}
