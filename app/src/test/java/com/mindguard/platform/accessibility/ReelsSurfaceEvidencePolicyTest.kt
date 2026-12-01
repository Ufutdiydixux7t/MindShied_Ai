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
    fun facebookReelsDetectedFromTallScrollerAndVerticalActionRail() {
        val evidence = ReelsSurfaceEvidence(
            largeVerticalScroller = true,
            hasLikeAction = true,
            hasCommentAction = true,
            hasShareAction = true,
            hasVerticalActionRail = true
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

        assertFalse(ReelsSurfaceEvidencePolicy.isInstagramOrFacebookSurface(evidence, false))
        assertFalse(ReelsSurfaceEvidencePolicy.isTikTokSurface(evidence, false))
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

        assertFalse(ReelsSurfaceEvidencePolicy.isTikTokSurface(evidence, false))
    }
}
