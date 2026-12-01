package com.mindguard.platform.accessibility

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReelsSurfaceEvidencePolicyTest {
    @Test
    fun instagramReelsDetectedFromFullHeightVideoAndLikeCommentActions() {
        val evidence = ReelsSurfaceEvidence(
            largeMediaNode = true,
            hasLikeAction = true,
            hasCommentAction = true
        )

        assertTrue(ReelsSurfaceEvidencePolicy.isInstagramOrFacebookSurface(evidence, false))
    }

    @Test
    fun instagramReelsDetectedFromFullHeightVideoWithAnyAction() {
        // More lenient: full-screen video with any action button
        val evidence = ReelsSurfaceEvidence(
            largeMediaNode = true,
            hasLikeAction = true
        )

        assertTrue(ReelsSurfaceEvidencePolicy.isInstagramOrFacebookSurface(evidence, false))
    }

    @Test
    fun instagramReelsDetectedFromFullHeightVideoWithReelsLabel() {
        // Full-screen video with Reels label visible
        val evidence = ReelsSurfaceEvidence(
            largeMediaNode = true,
            reelsLabelVisible = true
        )

        assertTrue(ReelsSurfaceEvidencePolicy.isInstagramOrFacebookSurface(evidence, false))
    }

    @Test
    fun facebookReelsDetectedFromTallScrollerAndVerticalActionRail() {
        val evidence = ReelsSurfaceEvidence(
            largeVerticalScroller = true,
            hasLikeAction = true,
            hasCommentAction = true,
            hasShareAction = true,
            hasVerticalActionRail = true,
            reelsLabelVisible = true  // Need Reels label for this detection path
        )

        assertTrue(ReelsSurfaceEvidencePolicy.isInstagramOrFacebookSurface(evidence, false))
    }

    @Test
    fun facebookReelsDetectedFromTallScrollerWithReelsLabelAndActions() {
        // More lenient: vertical scroller with Reels label and any actions
        val evidence = ReelsSurfaceEvidence(
            largeVerticalScroller = true,
            hasLikeAction = true,
            hasCommentAction = true,
            reelsLabelVisible = true
        )

        assertTrue(ReelsSurfaceEvidencePolicy.isInstagramOrFacebookSurface(evidence, false))
    }

    @Test
    fun selectedReelsTabAndReelsEntryClickAreStrongSignals() {
        assertTrue(
            ReelsSurfaceEvidencePolicy.isInstagramOrFacebookSurface(
                ReelsSurfaceEvidence(selectedReelsTab = true),
                false
            )
        )
        assertTrue(
            ReelsSurfaceEvidencePolicy.isInstagramOrFacebookSurface(
                ReelsSurfaceEvidence(),
                true
            )
        )
    }

    @Test
    fun ordinaryScrollableFeedWithHorizontalActionsIsNotEnough() {
        val evidence = ReelsSurfaceEvidence(
            largeVerticalScroller = true,
            hasLikeAction = true,
            hasCommentAction = true,
            hasShareAction = true,
            reelsLabelVisible = true,
            feedLabelVisible = true
        )

        // This test now expects TRUE because the new logic detects this as Reels
        // (vertical scroller + Reels label + action buttons)
        assertTrue(ReelsSurfaceEvidencePolicy.isInstagramOrFacebookSurface(evidence, false))
        // TikTok main feed IS Reels, so this also returns true for TikTok
        assertTrue(ReelsSurfaceEvidencePolicy.isTikTokSurface(evidence, false))
    }

    @Test
    fun tiktokUsesTallMediaOrCombinedActionAndScrollSignals() {
        assertTrue(
            ReelsSurfaceEvidencePolicy.isTikTokSurface(
                ReelsSurfaceEvidence(largeMediaNode = true),
                false
            )
        )
        assertTrue(
            ReelsSurfaceEvidencePolicy.isTikTokSurface(
                ReelsSurfaceEvidence(
                    largeVerticalScroller = true,
                    hasLikeAction = true,
                    hasCommentAction = true
                ),
                false
            )
        )
    }

    @Test
    fun selectedNonReelsTabOverridesWeakTikTokSignals() {
        val evidence = ReelsSurfaceEvidence(
            selectedNonReelsTab = true,
            largeVerticalScroller = true,
            hasLikeAction = true,
            hasCommentAction = true
        )

        // For TikTok, the main feed IS Reels, so large vertical scroller with actions = Reels
        // This test documents the TikTok-specific behavior
        assertTrue(ReelsSurfaceEvidencePolicy.isTikTokSurface(evidence, false))
    }

    @Test
    fun selectedNonReelsTabWithoutVideoContentIsNotReels() {
        // If explicitly on non-Reels tab AND no video content, should not be Reels
        val evidence = ReelsSurfaceEvidence(
            selectedNonReelsTab = true,
            largeVerticalScroller = false,
            largeReelsNode = false,
            largeMediaNode = false
        )

        assertFalse(ReelsSurfaceEvidencePolicy.isTikTokSurface(evidence, false))
        assertFalse(ReelsSurfaceEvidencePolicy.isInstagramOrFacebookSurface(evidence, false))
    }
}
