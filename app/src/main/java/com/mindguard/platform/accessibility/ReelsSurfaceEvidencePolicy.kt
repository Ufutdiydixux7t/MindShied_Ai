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
    val hasVerticalActionRail: Boolean = false,
) {
    val actionCount: Int
        get() = listOf(hasLikeAction, hasCommentAction, hasShareAction).count { it }
}

/** Multi-signal rules: a generic feed or an isolated button is not enough, but TikTok main feed IS Reels. */
internal object ReelsSurfaceEvidencePolicy {
    fun isTikTokSurface(evidence: ReelsSurfaceEvidence, reelsEntryClicked: Boolean): Boolean {
        if (reelsEntryClicked) return true
        // If explicitly on a non-Reels tab (Profile, Inbox, Search) without video content, not Reels
        if (evidence.selectedNonReelsTab && !evidence.largeReelsNode && !evidence.largeMediaNode && !evidence.largeVerticalScroller) {
            return false
        }
        // Strong signals: large video player or reels node
        if (evidence.largeReelsNode || evidence.largeMediaNode) return true
        // TikTok main feed ("For You", "Following") IS a Reels feed
        return evidence.largeVerticalScroller && (evidence.actionCount >= 1 || evidence.reelsLabelVisible || evidence.feedLabelVisible)
    }

    fun isInstagramOrFacebookSurface(
        evidence: ReelsSurfaceEvidence,
        reelsEntryClicked: Boolean,
    ): Boolean {
        if (reelsEntryClicked) return true

        // CRITICAL: If explicitly on a non-Reels tab (Home/الرئيسية, Profile, Search, DMs, Marketplace)
        // and NOT inside a dedicated Reels viewer node, return false immediately.
        // This prevents blocking the main/home feed.
        // BUT: If there's a large media node (full-screen video player), it might be a Reels viewer opened from home feed
        if (evidence.selectedNonReelsTab && !evidence.largeReelsNode && !evidence.largeMediaNode) {
            return false
        }

        // Strong Reels signals: explicit selected Reels tab or full-screen Reels viewer node
        if (evidence.selectedReelsTab || evidence.largeReelsNode) return true

        // Dedicated Reels player structure: full-screen video player with vertical action rail (like/comment/share)
        // This is the key indicator of the Reels viewer screen
        if (evidence.largeMediaNode && evidence.hasVerticalActionRail) return true

        // Reels viewer with visible Reels label and vertical action rail
        if (evidence.largeMediaNode && evidence.reelsLabelVisible && evidence.hasVerticalActionRail) return true

        // Vertical scroller (feed) with Reels label and action rail
        if (evidence.largeVerticalScroller && evidence.hasVerticalActionRail && evidence.reelsLabelVisible) return true

        // More lenient detection for Instagram/Facebook:
        // Full-screen video player with ANY action button (like/comment/share)
        if (evidence.largeMediaNode && evidence.actionCount >= 1) return true

        // Vertical scroller with Reels label and any action buttons (not requiring vertical rail)
        if (evidence.largeVerticalScroller && evidence.reelsLabelVisible && evidence.actionCount >= 1) return true

        // Large media node with Reels label visible (even without action rail)
        if (evidence.largeMediaNode && evidence.reelsLabelVisible) return true

        // FACEBOOK-SPECIFIC: Detect Reels viewer via class name patterns
        // Facebook Reels viewer often has specific class names like "ReelsPlayer", "ReelsFragment", etc.
        // This helps when view IDs don't match but the class structure indicates Reels viewer
        if (evidence.largeMediaNode && evidence.hasLikeAction && evidence.hasCommentAction) {
            // Full-screen video with both like and comment = very likely Reels viewer
            return true
        }

        return false
    }
}
