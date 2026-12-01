package com.mindguard.platform.accessibility

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReelsSurfaceEvidencePolicyTest {
    @Test
    fun youtubeShortsNeedsVisibleMarkerOrExplicitShortsEntryClick() {
        assertTrue(ReelsSurfaceEvidencePolicy.isYouTubeShortsSurface(true, false))
        assertTrue(ReelsSurfaceEvidencePolicy.isYouTubeShortsSurface(false, true))
        assertFalse(ReelsSurfaceEvidencePolicy.isYouTubeShortsSurface(false, false))
    }

    @Test
    fun facebookHomeWithVideosActionsAndReelsTabIsNotReels() {
        val evidence = ReelsSurfaceEvidence(
            selectedNonReelsTab = true,
            reelsLabelVisible = true,
            largeVerticalScroller = true,
            hasLikeAction = true,
            hasCommentAction = true,
            hasShareAction = true
        )

        assertFalse(ReelsSurfaceEvidencePolicy.isFacebookSurface(evidence, false))
    }

    @Test
    fun facebookProfileWithScrollableVideoContentIsNotReels() {
        val evidence = ReelsSurfaceEvidence(
            selectedNonReelsTab = true,
            largeVerticalScroller = true,
            hasLikeAction = true,
            hasCommentAction = true
        )

        assertFalse(ReelsSurfaceEvidencePolicy.isFacebookSurface(evidence, false))
    }

    @Test
    fun facebookReelsDetectedFromSelectedReelsTabOrDedicatedViewerNode() {
        assertTrue(
            ReelsSurfaceEvidencePolicy.isFacebookSurface(
                ReelsSurfaceEvidence(selectedReelsTab = true),
                false
            )
        )
        assertTrue(
            ReelsSurfaceEvidencePolicy.isFacebookSurface(
                ReelsSurfaceEvidence(largeReelsNode = true),
                false
            )
        )
    }

    @Test
    fun facebookReelsDetectedByTallPlayerAndVerticalLikeCommentRail() {
        val evidence = ReelsSurfaceEvidence(
            largeMediaNode = true,
            hasLikeAction = true,
            hasCommentAction = true,
            hasVerticalActionRail = true
        )

        assertTrue(ReelsSurfaceEvidencePolicy.isFacebookSurface(evidence, false))
    }

    @Test
    fun facebookReelsCanBeDetectedWithoutLabelWhenAllThreeRailActionsExist() {
        val evidence = ReelsSurfaceEvidence(
            largeVerticalScroller = true,
            hasLikeAction = true,
            hasCommentAction = true,
            hasShareAction = true,
            hasVerticalActionRail = true
        )

        assertTrue(ReelsSurfaceEvidencePolicy.isFacebookSurface(evidence, false))
    }

    @Test
    fun facebookReelsRailWithTwoAvailableActionsDoesNotNeedTheMissingLabelOrThirdAction() {
        val evidence = ReelsSurfaceEvidence(
            largeVerticalScroller = true,
            hasLikeAction = true,
            hasCommentAction = true,
            hasVerticalActionRail = true
        )

        assertTrue(ReelsSurfaceEvidencePolicy.isFacebookSurface(evidence, false))
    }

    @Test
    fun singleVideoActionOrHorizontalHomeActionsAreNotEnoughForFacebook() {
        assertFalse(
            ReelsSurfaceEvidencePolicy.isFacebookSurface(
                ReelsSurfaceEvidence(largeMediaNode = true, hasLikeAction = true),
                false
            )
        )
        assertFalse(
            ReelsSurfaceEvidencePolicy.isFacebookSurface(
                ReelsSurfaceEvidence(
                    largeMediaNode = true,
                    reelsLabelVisible = true,
                    hasLikeAction = true,
                    hasCommentAction = true
                ),
                false
            )
        )
        assertFalse(
            ReelsSurfaceEvidencePolicy.isFacebookSurface(
                ReelsSurfaceEvidence(
                    largeMediaNode = true,
                    hasLikeAction = true,
                    hasCommentAction = true,
                    hasShareAction = true
                ),
                false
            )
        )
        assertFalse(
            ReelsSurfaceEvidencePolicy.isFacebookSurface(
                ReelsSurfaceEvidence(
                    largeVerticalScroller = true,
                    reelsLabelVisible = true,
                    hasLikeAction = true,
                    hasCommentAction = true,
                    hasShareAction = true
                ),
                false
            )
        )
    }

    @Test
    fun instagramReelsSignalsRemainSupported() {
        assertTrue(
            ReelsSurfaceEvidencePolicy.isInstagramSurface(
                ReelsSurfaceEvidence(selectedReelsTab = true),
                false
            )
        )
        assertTrue(
            ReelsSurfaceEvidencePolicy.isInstagramSurface(
                ReelsSurfaceEvidence(
                    largeMediaNode = true,
                    hasLikeAction = true,
                    hasCommentAction = true,
                    hasVerticalActionRail = true
                ),
                false
            )
        )
        assertTrue(
            ReelsSurfaceEvidencePolicy.isInstagramSurface(
                ReelsSurfaceEvidence(),
                reelsEntryClicked = true
            )
        )
    }

    @Test
    fun instagramLargePlayerAndTwoActionsWorkEvenWhenActionBoundsAreMissing() {
        val evidence = ReelsSurfaceEvidence(
            largeMediaNode = true,
            reelsLabelVisible = true,
            hasLikeAction = true,
            hasCommentAction = true
        )

        assertTrue(ReelsSurfaceEvidencePolicy.isInstagramSurface(evidence, false))
    }

    @Test
    fun ordinaryInstagramVideoWithLikeAndCommentWithoutReelsContextIsNotReels() {
        val evidence = ReelsSurfaceEvidence(
            largeMediaNode = true,
            hasLikeAction = true,
            hasCommentAction = true
        )

        assertFalse(ReelsSurfaceEvidencePolicy.isInstagramSurface(evidence, false))
    }

    @Test
    fun instagramHomeIsNotDetectedFromOrdinaryFeedContent() {
        val evidence = ReelsSurfaceEvidence(
            selectedNonReelsTab = true,
            reelsLabelVisible = true,
            largeVerticalScroller = true,
            hasLikeAction = true,
            hasCommentAction = true,
            hasShareAction = true
        )

        assertFalse(ReelsSurfaceEvidencePolicy.isInstagramSurface(evidence, false))
    }

    @Test
    fun tiktokMainFeedRemainsReelsAndSelectedProfileWithoutVideoIsNot() {
        assertTrue(
            ReelsSurfaceEvidencePolicy.isTikTokSurface(
                ReelsSurfaceEvidence(largeVerticalScroller = true, hasLikeAction = true),
                false
            )
        )
        assertFalse(
            ReelsSurfaceEvidencePolicy.isTikTokSurface(
                ReelsSurfaceEvidence(
                    selectedNonReelsTab = true,
                    largeMediaNode = true,
                    largeVerticalScroller = true,
                    hasLikeAction = true
                ),
                false
            )
        )
    }

    @Test
    fun temporaryEvidenceMissKeepsSessionOnlyDuringGracePeriod() {
        assertTrue(
            ReelsSurfaceSessionPolicy.shouldKeepAfterMiss(
                activeSurfaceMatchesPackage = true,
                nowMillis = 1_500L,
                lastConfirmedAtMillis = 1_000L,
                gracePeriodMillis = 1_200L,
                confirmedNonReelsSurface = false
            )
        )
        assertFalse(
            ReelsSurfaceSessionPolicy.shouldKeepAfterMiss(
                activeSurfaceMatchesPackage = true,
                nowMillis = 2_201L,
                lastConfirmedAtMillis = 1_000L,
                gracePeriodMillis = 1_200L,
                confirmedNonReelsSurface = false
            )
        )
    }

    @Test
    fun confirmedHomeOrProfileEndsSessionImmediately() {
        assertFalse(
            ReelsSurfaceSessionPolicy.shouldKeepAfterMiss(
                activeSurfaceMatchesPackage = true,
                nowMillis = 1_100L,
                lastConfirmedAtMillis = 1_000L,
                gracePeriodMillis = 1_200L,
                confirmedNonReelsSurface = true
            )
        )
    }

    @Test
    fun selectedHomeOrProfileIsNotOverriddenByReelsNodeAlone() {
        val evidence = ReelsSurfaceEvidence(
            selectedNonReelsTab = true,
            largeReelsNode = true,
            reelsLabelVisible = true,
            largeVerticalScroller = true,
            hasLikeAction = true,
            hasCommentAction = true
        )

        assertFalse(ReelsSurfaceEvidencePolicy.isFacebookSurface(evidence, false))
        assertFalse(ReelsSurfaceEvidencePolicy.isInstagramSurface(evidence, false))
    }

    @Test
    fun selectedNonReelsTabNeedsCompleteFullscreenViewerEvidence() {
        val weakEvidence = ReelsSurfaceEvidence(
            selectedNonReelsTab = true,
            largeMediaNode = true,
            hasLikeAction = true,
            hasCommentAction = true,
            hasVerticalActionRail = true
        )
        val strongEvidence = weakEvidence.copy(reelsLabelVisible = true)

        assertFalse(ReelsSurfaceEvidencePolicy.isFacebookSurface(weakEvidence, false))
        assertTrue(ReelsSurfaceEvidencePolicy.isFacebookSurface(strongEvidence, false))
    }

    @Test
    fun selectedInstagramHomeWithLargeVideoAndHorizontalActionsIsNotReels() {
        val evidence = ReelsSurfaceEvidence(
            selectedNonReelsTab = true,
            largeMediaNode = true,
            reelsLabelVisible = true,
            hasLikeAction = true,
            hasCommentAction = true,
            hasShareAction = true
        )

        assertFalse(ReelsSurfaceEvidencePolicy.isInstagramSurface(evidence, false))
    }
}
