package com.mindguard.platform.accessibility

import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayExitPolicyTest {
    @Test
    fun allTikTokVariantsExitToDeviceHome() {
        listOf(
            "com.zhiliaoapp.musically",
            "com.ss.android.ugc.trill",
            "com.zhiliaoapp.musically.go"
        ).forEach { packageName ->
            assertEquals(
                OverlayExitDestination.DEVICE_HOME,
                OverlayExitPolicy.destinationFor(packageName)
            )
        }
    }

    @Test
    fun otherSupportedAppsGoToTheirOwnHomeFirst() {
        listOf(
            "com.instagram.android",
            "com.facebook.katana",
            "com.google.android.youtube"
        ).forEach { packageName ->
            assertEquals(
                OverlayExitDestination.APP_HOME,
                OverlayExitPolicy.destinationFor(packageName)
            )
        }
    }

    @Test
    fun unknownTargetFallsBackToDeviceHome() {
        assertEquals(OverlayExitDestination.DEVICE_HOME, OverlayExitPolicy.destinationFor(null))
    }
}
