package com.mindguard.platform.accessibility

/** Only an explicit short-video tab/entry click may start detection before the destination renders. */
internal object ReelsEntryClickPolicy {
    private val instagramPackages = setOf("com.instagram.android", "com.instagram.lite")
    private val facebookPackages = setOf("com.facebook.katana", "com.facebook.lite")
    private val tiktokPackages = setOf(
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.zhiliaoapp.musically.go"
    )

    fun isEntryClick(packageName: String, rawText: String, rawViewId: String): Boolean {
        val text = rawText.trim().lowercase()
        val viewId = rawViewId.lowercase()
        fun exactLabel(labels: List<String>): Boolean = labels.any { label ->
            text == label || text == "$label tab" || text == "$label button"
        }
        fun explicitTabDescription(labels: List<String>): Boolean =
            exactLabel(labels) ||
                    (labels.any(text::contains) &&
                            listOf("tab", "button", "selected", "navigation", "تبويب", "محدد", "مختار")
                                .any(text::contains))
        fun dedicatedTabId(vararg tokens: String): Boolean = tokens.any { token ->
            viewId.endsWith("/$token") || viewId.contains("/${token}_")
        }

        return when (packageName) {
            in instagramPackages ->
                explicitTabDescription(listOf("reels", "clips", "ريلز", "الريلز", "مقاطع ريلز")) ||
                        dedicatedTabId("reels_tab", "clips_tab")
            in facebookPackages ->
                explicitTabDescription(listOf("reels", "shorts", "ريلز", "الريلز", "مقاطع ريلز")) ||
                        dedicatedTabId("reels_tab", "shorts_tab")
            in tiktokPackages ->
                explicitTabDescription(listOf("for you", "following", "home", "لك", "متابعة", "الرئيسية")) ||
                        dedicatedTabId("home_tab", "foryou_tab", "following_tab")
            "com.google.android.youtube" ->
                explicitTabDescription(listOf("shorts", "الشورتس")) ||
                        listOf(
                            "shorts_tab", "shorts_player", "reel_recycler",
                            "reel_watch_fragment_root", "reel_progress_bar"
                        )
                            .any(viewId::contains)
            else -> text in setOf("reels", "shorts", "ريلز", "الريلز") ||
                    dedicatedTabId("reels_tab", "shorts_tab")
        }
    }
}
