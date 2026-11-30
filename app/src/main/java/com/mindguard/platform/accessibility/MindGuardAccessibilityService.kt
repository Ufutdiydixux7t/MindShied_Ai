package com.mindguard.platform.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.app.usage.UsageStatsManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.time.LocalDate

class MindGuardAccessibilityService : AccessibilityService() {
    private var trackedPackage: String? = null
    private var lastReelsSignalAt = 0L
    private var lastFrozenActionAt = 0L
    private var activeShortVideoPackage: String? = null
    private var overlayTargetPackage: String? = null
    private var suppressReelsUntil = 0L
    private var reelsOverlay: View? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val usageStatsManager by lazy {
        getSystemService(USAGE_STATS_SERVICE) as UsageStatsManager
    }
    private val reelsMonitor = object : Runnable {
        override fun run() {
            val packageName = activeShortVideoPackage ?: return
            val now = System.currentTimeMillis()
            if (!isPackageInForeground(packageName, now)) {
                flushTrackedReelsSeconds()
                activeShortVideoPackage = null
                resetTrackedReelsSession()
                return
            }

            recordReelsSeconds(now)
            lastReelsSignalAt = now
            if (ProtectionPreferences.isReelsEnabled(this@MindGuardAccessibilityService, packageName) &&
                hasExceededReelsLimit(packageName)
            ) {
                showReelsOverlay(packageName)
                return
            }
            mainHandler.postDelayed(this, REELS_MONITOR_INTERVAL_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Keep the event configuration active after Android rebinds the service.
        setServiceInfo(AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_CLICKED or
                    AccessibilityEvent.TYPE_VIEW_SELECTED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_SCROLLED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            notificationTimeout = 200
        })
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val packageName = event?.packageName?.toString() ?: return
        if (packageName == applicationContext.packageName) return
        if (System.currentTimeMillis() < suppressReelsUntil) return

        if (trackedPackage != null && trackedPackage != packageName) {
            flushTrackedReelsSeconds()
            resetTrackedReelsSession()
        }
        val reelsSurface = isShortVideoSurface(event, packageName)
        updateUsage(packageName, reelsSurface)

        if (ProtectionPreferences.isFrozen(this, packageName)) {
            removeReelsOverlay()
            mainHandler.removeCallbacks(reelsMonitor)
            if (activeShortVideoPackage == packageName) {
                flushTrackedReelsSeconds()
                activeShortVideoPackage = null
                resetTrackedReelsSession()
            }
            val now = System.currentTimeMillis()
            if (now - lastFrozenActionAt > 200L) {
                lastFrozenActionAt = now
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
            return
        }

        // PREVENTIVE BLOCK: Detect attempt to ENTER Reels (click on Reels tab/icon)
        // If limit exceeded, block navigation immediately with BACK — no overlay on home screen.
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED &&
            ProtectionPreferences.isReelsEnabled(this, packageName) &&
            hasExceededReelsLimit(packageName) &&
            isReelsEntryClick(event, packageName)
        ) {
            // User tried to open Reels but limit exceeded — block entry silently
            performGlobalAction(GLOBAL_ACTION_BACK)
            suppressReelsUntil = System.currentTimeMillis() + 100L // Reduced debounce for faster response
            return
        }

        if (!reelsSurface || !ProtectionPreferences.isReelsEnabled(this, packageName)) {
            if (activeShortVideoPackage == packageName) mainHandler.removeCallbacks(reelsMonitor)
            return
        }

        // Immediate check: if limit already exceeded
        if (hasExceededReelsLimit(packageName)) {
            // Facebook: no overlay — just exit the Reels screen with BACK
            if (isFacebookPackage(packageName)) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                suppressReelsUntil = System.currentTimeMillis() + 100L
                return
            }
            showReelsOverlay(packageName)
        }

        mainHandler.removeCallbacks(reelsMonitor)
        mainHandler.postDelayed(reelsMonitor, REELS_MONITOR_INTERVAL_MS)
    }

    /**
     * Checks if the click event is on a Reels entry point (tab, icon, button).
     * Returns true when the user is trying to navigate INTO the Reels surface.
     */
    /**
     * Checks if the click event is on a Reels entry point (tab, icon, button).
     * Returns true when the user is trying to navigate INTO the Reels surface.
     */
    private fun isReelsEntryClick(event: AccessibilityEvent, packageName: String): Boolean {
        val source = event.source
        val text = "${event.text.joinToString(" ")} ${event.contentDescription ?: ""} ${source?.text ?: ""} ${source?.contentDescription ?: ""}".toString().lowercase()
        val viewId = (source?.viewIdResourceName ?: "").toString().lowercase()
        val className = (source?.className ?: "").toString().lowercase()

        return when (packageName) {
            TIKTOK_PACKAGE, TIKTOK_PACKAGE_ALT, TIKTOK_LITE_PACKAGE -> {
                // TikTok: main feed IS reels. "Entry" means clicking Reels tab/icon
                // from non-feed screens (Profile, Inbox, Search, Settings).
                // Do NOT block video clicks from the main feed itself.
                TIKTOK_REELS_LABELS.any(text::contains) ||
                TIKTOK_REELS_LABELS.any(viewId::contains)
            }
            INSTAGRAM_PACKAGE, INSTAGRAM_LITE_PACKAGE -> {
                // Instagram: Reels tab icon, "Reels" label, clips tab
                INSTAGRAM_REELS_LABELS.any(text::contains) ||
                INSTAGRAM_REELS_LABELS.any(viewId::contains) ||
                viewId.contains("reels_tab") ||
                viewId.contains("clips_tab")
            }
            FACEBOOK_PACKAGE, FACEBOOK_LITE_PACKAGE -> {
                // Facebook: Reels tab, "Reels" button, video tab
                FACEBOOK_REELS_LABELS.any(text::contains) ||
                FACEBOOK_REELS_LABELS.any(viewId::contains) ||
                viewId.contains("reels_tab") ||
                viewId.contains("video_tab")
            }
            YOUTUBE_PACKAGE -> {
                // YouTube: Shorts shelf, Shorts tab, "Shorts" button
                YOUTUBE_SHORTS_VIEW_IDS.any(viewId::contains) ||
                text.contains("shorts") ||
                text.contains("الشورتس") ||
                viewId.contains("shorts_tab")
            }
            else -> {
                // Generic: any short video keyword in clicked element
                listOf("reels", "shorts", "ريلز", "الريلز", "short_video", "reel", "clips")
                    .any { text.contains(it) || viewId.contains(it) }
            }
        }
    }

    private fun hasExceededReelsLimit(packageName: String): Boolean {
        // A manually entered zero always means: show the overlay immediately.
        if (ProtectionPreferences.getReelsLimitMinutes(this, packageName) <= 0) return true
        val period = if (ProtectionPreferences.arePeriodsEnabled(this, packageName)) {
            ProtectionPreferences.currentPeriod(this, packageName) ?: return false
        } else null
        val limit = period?.minutes ?: ProtectionPreferences.getReelsLimitMinutes(this, packageName)
        if (limit <= 0) return true
        val usagePeriodId = period?.id ?: "global"
        val usedSeconds = ProtectionPreferences.getTotalUsedSeconds(
            this,
            packageName,
            LocalDate.now().toString(),
            usagePeriodId
        )
        return usedSeconds >= limit * 60
    }

    private fun updateUsage(packageName: String, reelsSurface: Boolean) {
        // Ignore events outside the confirmed Reels surface. Accessibility can
        // emit short-lived non-Reels events while the Reels screen is still visible.
        if (!reelsSurface) return

        val nowMillis = System.currentTimeMillis()
        val isNewReelsSession = trackedPackage != packageName ||
                nowMillis - lastReelsSignalAt > REELS_SESSION_GAP_MS
        if (isNewReelsSession) {
            if (trackedPackage != null) flushTrackedReelsSeconds()
            trackedPackage = packageName
            lastReelsSignalAt = nowMillis

            // Immediate check when entering reels: if limit already exceeded, block immediately
            if (ProtectionPreferences.isReelsEnabled(this, packageName) && hasExceededReelsLimit(packageName)) {
                if (isFacebookPackage(packageName)) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    suppressReelsUntil = System.currentTimeMillis() + 100L
                    return
                }
                showReelsOverlay(packageName)
            }
            return
        }

        recordReelsSeconds(nowMillis)
        lastReelsSignalAt = nowMillis

        if (!ProtectionPreferences.isReelsEnabled(this, packageName)) {
            resetTrackedReelsSession()
            return
        }
    }

    private fun recordReelsSeconds(nowMillis: Long) {
        val packageName = trackedPackage ?: return
        val elapsedSeconds = ((nowMillis - lastReelsSignalAt) / 1000L)
            .coerceAtLeast(0L)
            .coerceAtMost(REELS_SESSION_GAP_MS / 1000L)
            .toInt()
        if (elapsedSeconds <= 0 || !ProtectionPreferences.isReelsEnabled(this, packageName)) return
        val period = if (ProtectionPreferences.arePeriodsEnabled(this, packageName)) {
            ProtectionPreferences.currentPeriod(this, packageName) ?: return
        } else null
        ProtectionPreferences.addUsedSeconds(
            this,
            packageName,
            LocalDate.now().toString(),
            period?.id ?: "global",
            elapsedSeconds
        )
    }

    private fun flushTrackedReelsSeconds() {
        if (trackedPackage == null || lastReelsSignalAt == 0L) return
        recordReelsSeconds(System.currentTimeMillis())
    }

    private fun resetTrackedReelsSession() {
        trackedPackage = null
        lastReelsSignalAt = 0L
    }

    /**
     * UsageStatsManager is more reliable than rootInActiveWindow while a video
     * is playing because some Android builds temporarily expose a null or
     * service-owned accessibility root.
     */
    private fun isPackageInForeground(packageName: String, now: Long): Boolean {
        // Query daily usage stats to find the most recently used package.
        // This is the modern replacement for the deprecated MOVE_TO_FOREGROUND /
        // MOVE_TO_BACKGROUND usage events.
        val recentStats = runCatching {
            usageStatsManager.queryUsageStats(
                UsageStatsManager.INTERVAL_DAILY,
                now - USAGE_STATS_LOOKBACK_MS,
                now
            )
        }.getOrNull().orEmpty()

        val latestUsedPackage = recentStats
            .filter { it.lastTimeUsed > 0L }
            .maxByOrNull { it.lastTimeUsed }
            ?.packageName

        if (latestUsedPackage != null && recentStats.isNotEmpty()) {
            return latestUsedPackage == packageName
        }

        // Fall back to the accessibility root when usage stats are unavailable.
        return rootInActiveWindow?.packageName?.toString() == packageName
    }

    private fun isShortVideoSurface(event: AccessibilityEvent, packageName: String): Boolean {
        val source = event.source
        val clickedText = if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            buildString {
                append(event.text.joinToString(" "))
                append(' ')
                append(event.contentDescription ?: "")
                append(' ')
                append(source?.contentDescription ?: "")
                append(' ')
                append(source?.text ?: "")
            }.toString().lowercase()
        } else ""

        // Leaving the Reels surface: the user tapped Inbox / Profile / Search, etc.
        if (clickedText.isNotEmpty() && isNonReelsTabLabel(clickedText, packageName)) {
            if (activeShortVideoPackage == packageName) {
                endReelsSession()
            }
            return false
        }

        // Stay on the Reels surface briefly to avoid flicker during transitions.
        // Re-run detection after the grace period expires so the user can leave Reels
        // (e.g. navigate to Profile) without being stuck in Reels mode.
        val now = System.currentTimeMillis()
        if (activeShortVideoPackage == packageName && now - lastReelsSignalAt < REELS_SESSION_GAP_MS) {
            return true
        }

        val root = rootInActiveWindow
        val detected = when (packageName) {
            YOUTUBE_PACKAGE -> isYoutubeShortsSurface(source, root)
            TIKTOK_PACKAGE, TIKTOK_PACKAGE_ALT, TIKTOK_LITE_PACKAGE ->
                isTikTokReelsSurface(event, source, root, clickedText)
            INSTAGRAM_PACKAGE, INSTAGRAM_LITE_PACKAGE ->
                isInstagramReelsSurface(event, source, root, clickedText)
            FACEBOOK_PACKAGE, FACEBOOK_LITE_PACKAGE ->
                isFacebookReelsSurface(event, source, root, clickedText)
            else -> isGenericShortVideoSurface(event, source, packageName)
        }

        if (detected) {
            activeShortVideoPackage = packageName
        } else if (activeShortVideoPackage == packageName) {
            // We were tracking this app but detection no longer confirms Reels.
            endReelsSession()
        }
        return detected
    }

    /** Labels of bottom-navigation tabs / screens that are not the Reels surface. */
    private fun isNonReelsTabLabel(text: String, packageName: String): Boolean {
        val labels = when (packageName) {
            TIKTOK_PACKAGE, TIKTOK_PACKAGE_ALT, TIKTOK_LITE_PACKAGE -> TIKTOK_NON_REELS_LABELS
            INSTAGRAM_PACKAGE, INSTAGRAM_LITE_PACKAGE -> INSTAGRAM_NON_REELS_LABELS
            FACEBOOK_PACKAGE, FACEBOOK_LITE_PACKAGE -> FACEBOOK_NON_REELS_LABELS
            YOUTUBE_PACKAGE -> listOf("home", "الرئيسية", "الصفحة الرئيسية", "search", "البحث")
            else -> emptyList()
        }
        return labels.any { label -> text.split(' ').any { it == label } || text.contains(label) }
    }

    private fun isYoutubeShortsSurface(source: AccessibilityNodeInfo?, root: AccessibilityNodeInfo?): Boolean {
        if (YOUTUBE_SHORTS_VIEW_IDS.any { source?.viewIdResourceName?.toString()?.lowercase()?.contains(it) == true }) {
            return true
        }
        return root != null && containsYoutubeShortsContainer(root, 0)
    }

    /**
     * TikTok's main feed ("For You" / "Following") is itself a vertical Reels feed.
     * Every other screen (Inbox, Profile, Settings, Search) is treated as non-Reels.
     */
    private fun isTikTokReelsSurface(
        event: AccessibilityEvent,
        source: AccessibilityNodeInfo?,
        root: AccessibilityNodeInfo?,
        clickedText: String
    ): Boolean {
        if (TIKTOK_VIEW_IDS.any { source?.viewIdResourceName?.toString()?.lowercase()?.contains(it) == true }) {
            return true
        }
        // A strong, package-specific reel label click always means Reels.
        if (clickedText.isNotEmpty() && TIKTOK_REELS_LABELS.any(clickedText::contains)) return true

        val contentRoot = root ?: source
        if (contentRoot != null) {
            if (containsAnyLabel(contentRoot, TIKTOK_NON_REELS_SCREEN_LABELS, 0)) return false
            if (containsAnyLabel(contentRoot, TIKTOK_REELS_LABELS, 0)) return true
            if (containsTikTokVideoContainer(contentRoot, 0)) return true
        }
        // No specific Reels indicator found — this is not a Reels surface (e.g., Profile, Inbox, Search).
        return false
    }

    private fun isInstagramReelsSurface(
        event: AccessibilityEvent,
        source: AccessibilityNodeInfo?,
        root: AccessibilityNodeInfo?,
        clickedText: String
    ): Boolean {
        // Only strict Reels tab indicators — never match the main feed/home screen.
        if (INSTAGRAM_REELS_VIEW_IDS.any { source?.viewIdResourceName?.toString()?.lowercase()?.contains(it) == true }) {
            return true
        }
        if (clickedText.isNotEmpty() && INSTAGRAM_REELS_LABELS.any(clickedText::contains)) return true
        val contentRoot = root ?: source ?: return false
        // Require the Reels tab to be SELECTED (active bottom-nav tab), not just present on screen.
        if (containsAnySelectedLabel(contentRoot, INSTAGRAM_REELS_LABELS, 0)) return true
        if (containsInstagramReelsContainer(contentRoot, 0)) return true
        // Also check for Reels player/fragment directly in the tree (like Facebook)
        if (containsAnyLabel(contentRoot, INSTAGRAM_REELS_HEADER_LABELS, 0) &&
            containsAnyLabel(contentRoot, reelActionLabels, 0)) return true
        return false
    }

    private fun isFacebookReelsSurface(
        event: AccessibilityEvent,
        source: AccessibilityNodeInfo?,
        root: AccessibilityNodeInfo?,
        clickedText: String
    ): Boolean {
        if (FACEBOOK_REELS_VIEW_IDS.any { source?.viewIdResourceName?.toString()?.lowercase()?.contains(it) == true }) {
            return true
        }
        if (clickedText.isNotEmpty() && FACEBOOK_REELS_LABELS.any(clickedText::contains)) return true
        val contentRoot = root ?: source ?: return false
        if (containsAnySelectedLabel(contentRoot, FACEBOOK_REELS_LABELS, 0)) return true
        if (containsFacebookReelsContainer(contentRoot, 0)) return true
        // The Reels viewer always shows the vertical action bar plus a Reels title.
        return containsAnyLabel(contentRoot, FACEBOOK_REELS_HEADER_LABELS, 0) &&
                containsAnyLabel(contentRoot, reelActionLabels, 0)
    }

    /** True when any node in the tree carries one of the given labels. */
    private fun containsAnyLabel(node: AccessibilityNodeInfo, labels: List<String>, depth: Int): Boolean {
        if (depth > 20) return false
        val value = "${node.text ?: ""} ${node.contentDescription ?: ""}".toString().lowercase()
        if (value.isNotBlank() && labels.any(value::contains)) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsAnyLabel(child, labels, depth + 1)) return true
        }
        return false
    }

    /** True when a node carrying one of the labels is selected (an active bottom-nav tab). */
    private fun containsAnySelectedLabel(node: AccessibilityNodeInfo, labels: List<String>, depth: Int): Boolean {
        if (depth > 20) return false
        val value = "${node.text ?: ""} ${node.contentDescription ?: ""}".toString().lowercase()
        if (value.isNotBlank() && labels.any(value::contains) && node.isSelected) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsAnySelectedLabel(child, labels, depth + 1)) return true
        }
        return false
    }

    private fun endReelsSession() {
        flushTrackedReelsSeconds()
        if (activeShortVideoPackage != null) {
            mainHandler.removeCallbacks(reelsMonitor)
        }
        activeShortVideoPackage = null
        resetTrackedReelsSession()
    }

    private fun containsYoutubeShortsContainer(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 20) return false
        val viewId = node.viewIdResourceName?.lowercase().orEmpty()
        if (YOUTUBE_SHORTS_VIEW_IDS.any(viewId::contains)) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsYoutubeShortsContainer(child, depth + 1)) return true
        }
        return false
    }

    private fun containsTikTokVideoContainer(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 20) return false
        val viewId = (node.viewIdResourceName ?: "").toString().lowercase()
        if (TIKTOK_VIEW_IDS.any(viewId::contains)) return true
        // Also check for class names common in TikTok
        val className = (node.className ?: "").toString().lowercase()
        if (className.contains("videoview", ignoreCase = true) || className.contains("player", ignoreCase = true)) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsTikTokVideoContainer(child, depth + 1)) return true
        }
        return false
    }

    private fun containsInstagramReelsContainer(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 20) return false
        val viewId = (node.viewIdResourceName ?: "").toString().lowercase()
        // Only consider explicitly Reels view IDs; ignore generic video classes.
        if (INSTAGRAM_REELS_VIEW_IDS.any(viewId::contains)) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsInstagramReelsContainer(child, depth + 1)) return true
        }
        return false
    }

    private fun containsFacebookReelsContainer(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 20) return false
        val viewId = (node.viewIdResourceName ?: "").toString().lowercase()
        // Only match Facebook Reels-specific IDs, not general video IDs that appear on main feed
        if (FACEBOOK_REELS_VIEW_IDS.any(viewId::contains)) return true
        // Also check for class names common in Facebook Reels (but NOT "video" alone to avoid main feed)
        val className = (node.className ?: "").toString().lowercase()
        if (className.contains("reels") && (className.contains("video") || className.contains("clip"))) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsFacebookReelsContainer(child, depth + 1)) return true
        }
        return false
    }

    /**
     * Generic detection for short video surfaces (Reels, Shorts, etc.) in ANY app.
     * This uses text labels, view IDs, and class names that are common across
     * short video platforms, allowing detection of unknown/new apps.
     */
    private fun isGenericShortVideoSurface(
        event: AccessibilityEvent,
        source: AccessibilityNodeInfo?,
        packageName: String
    ): Boolean {
        // Skip our own app
        if (packageName == applicationContext.packageName) return false

        // Skip known apps that have their own specific detection (already handled above)
        if (KNOWN_SHORT_VIDEO_PACKAGES.contains(packageName)) return false

        val sourceText = "${source?.text ?: ""} ${source?.contentDescription ?: ""} ${source?.viewIdResourceName ?: ""}"
        val eventText = "${event.text.joinToString(" ")} ${event.contentDescription ?: ""} $sourceText".toString().lowercase()
        val viewId = (source?.viewIdResourceName ?: "").toString().lowercase()
        val className = (source?.className ?: "").toString().lowercase()

        // 1. Check for common short video text labels
        val shortVideoKeywords = listOf(
            "reels", "shorts", "short video", "reel", "الريلز", "ريلز", "مقاطع قصيرة",
            "short_video", "reel_video", "tiktok", "reel_player", "clips"
        )
        val hasShortVideoLabel = shortVideoKeywords.any { eventText.contains(it) }

        // 2. Check for common view ID patterns across platforms
        val commonViewIdPatterns = listOf(
            "reel", "short", "shorts", "reels", "video_feed", "feed_video",
            "video_player", "player_view", "video_view", "media_view",
            "aweme", "clip", "clips", "vertical_video"
        )
        val hasMatchingViewId = commonViewIdPatterns.any { viewId.contains(it) }

        // 3. Check for common class name patterns
        val commonClassPatterns = listOf(
            "reel", "short", "shorts", "videoview", "videoplayer", "mediaplayer",
            "exoplayer", "videocontroller", "feed", "aweme", "clip"
        )
        val hasMatchingClassName = commonClassPatterns.any { className.contains(it) }

        // 4. Check for video-related accessibility events (scrolling in video feed)
        val isVideoFeedEvent = event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED &&
            (hasMatchingViewId || hasMatchingClassName || hasShortVideoLabel)

        // 5. Check for click on reel/shorts tab/button
        val isReelsTabClick = event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && hasShortVideoLabel

        // 6. Check accessibility node tree for video-like structure
        val root = rootInActiveWindow
        val hasVideoStructure = root != null && hasVideoFeedStructure(root, 0)

        // Combined decision: Strong signal if multiple indicators present
        val signalCount = listOf(
            hasShortVideoLabel,
            hasMatchingViewId,
            hasMatchingClassName,
            isVideoFeedEvent,
            isReelsTabClick,
            hasVideoStructure
        ).count { it }

        // Require at least 2 signals for unknown apps to avoid false positives
        return signalCount >= 2
    }

    /**
     * Recursively checks if the accessibility tree has a video feed structure
     * (e.g., RecyclerView/ListView with video items)
     */
    private fun hasVideoFeedStructure(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 15) return false

        val className = (node.className ?: "").toString().lowercase()
        val viewId = (node.viewIdResourceName ?: "").toString().lowercase()

        // Look for feed containers (RecyclerView, ListView, ViewPager, etc.)
        val isFeedContainer = className.contains("recyclerview") ||
            className.contains("listview") ||
            className.contains("viewpager") ||
            className.contains("gridview") ||
            viewId.contains("feed") ||
            viewId.contains("list") ||
            viewId.contains("recycler") ||
            viewId.contains("pager")

        // Look for video player elements
        val isVideoElement = className.contains("videoview") ||
            className.contains("videoplayer") ||
            className.contains("mediaplayer") ||
            className.contains("exoplayer") ||
            className.contains("surfaceview") ||
            className.contains("textureview") ||
            viewId.contains("video") ||
            viewId.contains("player")

        // If we have both a feed container and video elements, it's likely a short video feed
        if (isFeedContainer) {
            // Check children for video elements
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                val childClassName = (child.className ?: "").toString().lowercase()
                val childViewId = (child.viewIdResourceName ?: "").toString().lowercase()
                if (childClassName.contains("videoview") ||
                    childClassName.contains("videoplayer") ||
                    childClassName.contains("mediaplayer") ||
                    childClassName.contains("exoplayer") ||
                    childClassName.contains("surfaceview") ||
                    childClassName.contains("textureview") ||
                    childViewId.contains("video") ||
                    childViewId.contains("player")) {
                    return true
                }
            }
        }

        // If we found a video element, check if parent is a feed container
        if (isVideoElement) {
            var parent = node.parent
            var parentDepth = 0
            while (parent != null && parentDepth < 5) {
                val parentClassName = (parent.className ?: "").toString().lowercase()
                val parentViewId = (parent.viewIdResourceName ?: "").toString().lowercase()
                if (parentClassName.contains("recyclerview") ||
                    parentClassName.contains("listview") ||
                    parentClassName.contains("viewpager") ||
                    parentClassName.contains("gridview") ||
                    parentViewId.contains("feed") ||
                    parentViewId.contains("list") ||
                    parentViewId.contains("recycler") ||
                    parentViewId.contains("pager")) {
                    return true
                }
                parent = parent.parent
                parentDepth++
            }
        }

        // Recurse into children
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (hasVideoFeedStructure(child, depth + 1)) return true
        }

        return false
    }

    private fun containsSelectedShortVideoControl(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 14) return false
        val value = "${node.text ?: ""} ${node.contentDescription ?: ""} ${node.viewIdResourceName ?: ""}".lowercase()
        val isShortVideoLabel = listOf("reels", "shorts", "ريلز", "الريلز", "short_video")
            .any { value.contains(it) }
        if (isShortVideoLabel && node.isSelected) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsSelectedShortVideoControl(child, depth + 1)) return true
        }
        return false
    }

    private fun showReelsOverlay(packageName: String) {
        if (reelsOverlay != null) return
        overlayTargetPackage = packageName
        val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
        }
        root.addView(
            OverlayWaveView(this, top = true),
            FrameLayout.LayoutParams(-1, 270).apply { gravity = Gravity.TOP }
        )
        root.addView(
            OverlayWaveView(this, top = false),
            FrameLayout.LayoutParams(-1, 300).apply { gravity = Gravity.BOTTOM }
        )
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(56, 48, 56, 48)
        }

        val title = TextView(this).apply {
            text = "لقد انتهى وقت المشاهدة اليوم"
            textSize = 25f
            setTextColor(Color.rgb(23, 74, 156))
            gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val subtitle = TextView(this).apply {
            text = "الاستخدام المفرط للمقاطع القصيرة\nقد يشتت الانتباه ويؤثر في النوم والتركيز.\nخذ استراحة قصيرة وامنح عقلك وقتًا للراحة."
            textSize = 15f
            setTextColor(Color.rgb(82, 106, 146))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
        }
        val buttonWidth = (236 * resources.displayMetrics.density).toInt()
        val buttonHeight = (52 * resources.displayMetrics.density).toInt()
        val button = Button(this).apply {
            text = "العودة إلى الرئيسية"
            textSize = 17f
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = 0
            minWidth = 0
            setPadding(28, 0, 28, 0)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(Color.rgb(0, 18, 66))
                cornerRadius = 24 * resources.displayMetrics.density
                setStroke((1 * resources.displayMetrics.density).toInt(), Color.rgb(32, 62, 112))
            }
            elevation = 6 * resources.displayMetrics.density
            setOnClickListener {
                val targetPackage = overlayTargetPackage
                removeReelsOverlay()
                resetTrackedReelsSession()
                activeShortVideoPackage = null
                suppressReelsUntil = System.currentTimeMillis() + 1500L
                overlayTargetPackage = null

                mainHandler.postDelayed({
                    if (isTikTok(targetPackage)) {
                        performGlobalAction(GLOBAL_ACTION_HOME)
                    } else {
                        val returnedToHome = clickHomeInCurrentWindow()
                        if (!returnedToHome) {
                            val launchIntent = targetPackage?.let {
                                packageManager.getLaunchIntentForPackage(it)
                            }
                            val started = launchIntent?.let {
                                it.addFlags(
                                    android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                            android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                            android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                                )
                                runCatching {
                                    startActivity(it)
                                    true
                                }.getOrDefault(false)
                            } ?: false
                            if (!started) performGlobalAction(GLOBAL_ACTION_BACK)
                        }
                    }
                }, 10L)
            }
        }

        content.addView(title, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = 30
        })
        content.addView(subtitle, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = 72
        })
        content.addView(button, LinearLayout.LayoutParams(buttonWidth, buttonHeight).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        root.addView(
            content,
            FrameLayout.LayoutParams(-1, -1).apply { gravity = Gravity.CENTER }
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(root, params)
        reelsOverlay = root
    }

    private fun isTikTok(packageName: String?): Boolean {
        return packageName?.let {
            it == TIKTOK_PACKAGE || it == TIKTOK_PACKAGE_ALT || it == TIKTOK_LITE_PACKAGE
        } == true
    }

    private fun removeReelsOverlay() {
        val overlay = reelsOverlay ?: return
        val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        runCatching { windowManager.removeView(overlay) }
        reelsOverlay = null
    }

    private fun clickHomeInCurrentWindow(): Boolean {
        val root = rootInActiveWindow ?: return false
        return clickHomeNode(root, 0)
    }

    private fun clickHomeNode(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 20) return false
        val label = "${node.text ?: ""} ${node.contentDescription ?: ""}".lowercase()
        val isHome = listOf("home", "الرئيسية", "الصفحة الرئيسية").any(label::contains)
        if (isHome && node.isVisibleToUser) {
            if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            val parent = node.parent
            if (parent != null && parent.isVisibleToUser && parent.isClickable) {
                return parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (clickHomeNode(child, depth + 1)) return true
        }
        return false
    }

    override fun onInterrupt() {
        mainHandler.removeCallbacksAndMessages(null)
        removeReelsOverlay()
        resetTrackedReelsSession()
        activeShortVideoPackage = null
        overlayTargetPackage = null
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        removeReelsOverlay()
        activeShortVideoPackage = null
        overlayTargetPackage = null
        super.onDestroy()
    }

    /** True when the package is Facebook (main or Lite) — Facebook never shows overlay, only BACK exit. */
    private fun isFacebookPackage(packageName: String): Boolean {
        return packageName == FACEBOOK_PACKAGE || packageName == FACEBOOK_LITE_PACKAGE
    }

    private class OverlayWaveView(
        context: android.content.Context,
        private val top: Boolean
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val width = width.toFloat()
            val height = height.toFloat()
            val path = Path()
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(201, 219, 247)
            if (top) {
                path.moveTo(0f, 0f)
                path.lineTo(width * .42f, 0f)
                path.cubicTo(width * .34f, height * .40f, width * .18f, height * .52f, 0f, height * .76f)
                path.close()
            } else {
                path.moveTo(0f, height)
                path.lineTo(width, height)
                path.cubicTo(width * .78f, height * .60f, width * .56f, height * .54f, width * .38f, height)
                path.close()
            }
            canvas.drawPath(path, paint)

            path.reset()
            paint.color = Color.rgb(175, 201, 241)
            if (top) {
                path.moveTo(0f, height * .34f)
                path.cubicTo(width * .25f, height * .08f, width * .48f, height * .20f, width * .66f, 0f)
                path.lineTo(width, 0f)
                path.lineTo(width, height * .14f)
                path.cubicTo(width * .55f, height * .48f, width * .30f, height * .40f, 0f, height * .82f)
            } else {
                path.moveTo(0f, height)
                path.cubicTo(width * .32f, height * .55f, width * .62f, height * .78f, width, height * .20f)
                path.lineTo(width, height)
            }
            path.close()
            canvas.drawPath(path, paint)
        }
    }

    companion object {
        // Package names
        private const val YOUTUBE_PACKAGE = "com.google.android.youtube"
        private const val TIKTOK_PACKAGE = "com.zhiliaoapp.musically"
        private const val TIKTOK_PACKAGE_ALT = "com.ss.android.ugc.trill"
        private const val TIKTOK_LITE_PACKAGE = "com.zhiliaoapp.musically.go"  // TikTok Lite
        private const val INSTAGRAM_PACKAGE = "com.instagram.android"
        private const val INSTAGRAM_LITE_PACKAGE = "com.instagram.lite"
        private const val FACEBOOK_PACKAGE = "com.facebook.katana"
        private const val FACEBOOK_LITE_PACKAGE = "com.facebook.lite"

        // All known short video packages (for priority detection)
        private val KNOWN_SHORT_VIDEO_PACKAGES = setOf(
            YOUTUBE_PACKAGE,
            TIKTOK_PACKAGE,
            TIKTOK_PACKAGE_ALT,
            TIKTOK_LITE_PACKAGE,
            INSTAGRAM_PACKAGE,
            INSTAGRAM_LITE_PACKAGE,
            FACEBOOK_PACKAGE,
            FACEBOOK_LITE_PACKAGE
        )

        // Common short-video keywords for label detection
        private val TIKTOK_REELS_LABELS = listOf("reels", "reels_video", "for_you", "following", "foryou")
        private val TIKTOK_NON_REELS_SCREEN_LABELS = listOf("inbox", "profile", "settings", "search", "messages")
        private val TIKTOK_NON_REELS_LABELS = listOf("inbox", "profile", "messages", "search", "settings", "home", "الرئيسية", "الصفحة الرئيسية", "explore", "اكتشف")

        private val INSTAGRAM_REELS_LABELS = listOf("reels", "reels_tab", "reel_video", "clips")
        private val INSTAGRAM_NON_REELS_LABELS = listOf("home", "الرئيسية", "الصفحة الرئيسية", "profile", "profile_tab", "dm", "messages", "search", "explore", "discover")

        private val FACEBOOK_REELS_LABELS = listOf("reels", "reels_video", "reels_tab", "reel_video_view")
        private val FACEBOOK_NON_REELS_LABELS = listOf("home", "الرئيسية", "الصفحة الرئيسية", "profile", "messages", "search", "messenger", "marketplace")

        private val INSTAGRAM_REELS_HEADER_LABELS = listOf("reels", "reels_video")
        private val FACEBOOK_REELS_HEADER_LABELS = listOf("reels", "reels_video")

        private val reelActionLabels = listOf("watch", "شاهد", "تفضل", "play", "عب")

        private const val REELS_SESSION_GAP_MS = 500L
        private const val REELS_MONITOR_INTERVAL_MS = 50L
        private const val USAGE_STATS_LOOKBACK_MS = 24 * 60 * 60 * 1000L

        // YouTube Shorts view IDs
        private val YOUTUBE_SHORTS_VIEW_IDS = listOf(
            "reel_watch_fragment_root",
            "reel_recycler",
            "reel_progress_bar",
            "shorts_player"
        )

        // TikTok view IDs (com.zhiliaoapp.musically, com.ss.android.ugc.trill, com.zhiliaoapp.musically.go)
        private val TIKTOK_VIEW_IDS = listOf(
            "video_view",
            "video_container",
            "player_container",
            "recommend_list_view",
            "feed_view",
            "aweme_detail",
            "video_root",
            "detail_video_view",
            "player_view"
        )

        // Instagram Reels view IDs (com.instagram.android & com.instagram.lite)
        private val INSTAGRAM_REELS_VIEW_IDS = listOf(
            "reels_container",
            "reel_video_view",
            "reels_video_view",
            "clips_video_view",
            "reels_media_view",
            "reels_fragment_container",
            "reels_tray_container",
            "reels_root_view",
            "reels_player_view"
        )

        // Facebook Reels view IDs (com.facebook.katana & com.facebook.lite)
        private val FACEBOOK_REELS_VIEW_IDS = listOf(
            "reels_video_view",
            "reels_container",
            "video_player",
            "reels_fragment_root",
            "reels_player",
            "reels_root",
            "video_container",
            "reels_surface_view"
        )
    }
}
