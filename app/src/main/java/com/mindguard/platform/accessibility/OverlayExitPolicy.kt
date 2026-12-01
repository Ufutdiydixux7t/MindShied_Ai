package com.mindguard.platform.accessibility

internal enum class OverlayExitDestination {
    DEVICE_HOME,
    APP_HOME
}

/** TikTok is the only protected app whose exit action must leave the app entirely. */
internal object OverlayExitPolicy {
    private val tiktokPackages = setOf(
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.zhiliaoapp.musically.go"
    )

    fun destinationFor(packageName: String?): OverlayExitDestination =
        if (packageName == null || packageName in tiktokPackages) {
            OverlayExitDestination.DEVICE_HOME
        } else {
            OverlayExitDestination.APP_HOME
        }
}
