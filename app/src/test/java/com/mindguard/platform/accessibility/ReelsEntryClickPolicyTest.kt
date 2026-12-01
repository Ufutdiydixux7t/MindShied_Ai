package com.mindguard.platform.accessibility

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReelsEntryClickPolicyTest {
    @Test
    fun youtubeShortsTabIsRecognizedButHomeIsNot() {
        assertTrue(
            ReelsEntryClickPolicy.isEntryClick(
                "com.google.android.youtube",
                "Shorts tab",
                ""
            )
        )
        assertFalse(
            ReelsEntryClickPolicy.isEntryClick(
                "com.google.android.youtube",
                "Home tab",
                ""
            )
        )
        assertFalse(
            ReelsEntryClickPolicy.isEntryClick(
                "com.google.android.youtube",
                "",
                "com.google.android.youtube:id/shorts_player"
            )
        )
    }

    @Test
    fun facebookReelsTabIsAnEntryButRegularPostTextAndPlayerIdAreNot() {
        assertTrue(
            ReelsEntryClickPolicy.isEntryClick(
                "com.facebook.katana",
                "Reels tab",
                "com.facebook.katana:id/reels_tab"
            )
        )
        assertTrue(
            ReelsEntryClickPolicy.isEntryClick(
                "com.facebook.katana",
                "Reels, tab 3 of 5",
                ""
            )
        )
        assertFalse(
            ReelsEntryClickPolicy.isEntryClick(
                "com.facebook.katana",
                "A video about reels and travel",
                "com.facebook.katana:id/reel_video_view"
            )
        )
    }

    @Test
    fun instagramClipsEntryIsRecognizedButVideoViewIdAloneIsNot() {
        assertTrue(
            ReelsEntryClickPolicy.isEntryClick(
                "com.instagram.android",
                "Clips",
                ""
            )
        )
        assertFalse(
            ReelsEntryClickPolicy.isEntryClick(
                "com.instagram.android",
                "",
                "com.instagram.android:id/reel_video_view"
            )
        )
    }

    @Test
    fun tiktokHomeFeedEntryRemainsRecognized() {
        assertTrue(
            ReelsEntryClickPolicy.isEntryClick(
                "com.zhiliaoapp.musically",
                "For You",
                ""
            )
        )
    }
}
