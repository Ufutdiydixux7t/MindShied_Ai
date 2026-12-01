package com.mindguard.platform.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.usage.UsageStatsManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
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
    private var lastReelsConfirmedAt = 0L
    private var lastFrozenActionAt = 0L
    private var lastUsageStatsCheckAt = 0L
    private var cachedForegroundPackage: String? = null
    private var activeShortVideoPackage: String? = null
    private var overlayTargetPackage: String? = null
    private var overlayExitTargetPackage: String? = null
    private var appHomeBackAttempted = false
    private var suppressReelsUntil = 0L
    private var isOverlayShowing = false
    private var isOverlayExitInProgress = false
    private val lastDetectionLogAt = mutableMapOf<String, Long>()
    private var lastContentChangeSignature = ""
    private var lastContentChangeAt = 0L
    private var remainingDetectionTreeNodes = MAX_DETECTION_TREE_NODES
    private val usageAccumulator = ReelsUsageAccumulator()
    private var reelsOverlay: View? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val overlayExitGuardReset = Runnable { finishOverlayExitNavigation("timeout") }
    private val usageStatsManager by lazy {
        getSystemService(USAGE_STATS_SERVICE) as UsageStatsManager
    }
    private val reelsMonitor = object : Runnable {
        override fun run() {
            val packageName = activeShortVideoPackage ?: return
            val now = SystemClock.elapsedRealtime()
            if (!isPackageInForeground(packageName, now)) {
                flushTrackedReelsSeconds(now)
                activeShortVideoPackage = null
                resetTrackedReelsSession()
                return
            }

            val probeEvent = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            probeEvent.packageName = packageName
            val reelsStillVisible = try {
                isShortVideoSurface(probeEvent, packageName)
            } catch (error: RuntimeException) {
                Log.w(TAG, "reels_monitor_surface_check_failed package=$packageName", error)
                false
            } finally {
                probeEvent.recycle()
            }
            if (!reelsStillVisible || activeShortVideoPackage != packageName) {
                if (activeShortVideoPackage == packageName || trackedPackage == packageName) {
                    endReelsSession()
                }
                return
            }

            recordReelsSeconds(now)
            if (ProtectionPreferences.isReelsEnabled(this@MindGuardAccessibilityService, packageName) &&
                hasExceededReelsLimit(packageName)
            ) {
                blockReelsSurface(packageName)
                return
            }
            mainHandler.postDelayed(this, REELS_MONITOR_INTERVAL_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Update the XML-provided service info in place so XML capabilities (including key filtering)
        // are not lost when Android reconnects the service.
        val info = serviceInfo ?: run {
            Log.e(TAG, "accessibility_service_info_missing")
            return
        }
        info.apply {
            eventTypes = eventTypes or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_CLICKED or
                    AccessibilityEvent.TYPE_VIEW_SELECTED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_SCROLLED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                    AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            notificationTimeout = ACCESSIBILITY_NOTIFICATION_TIMEOUT_MS
        }
        setServiceInfo(info)
        Log.i(TAG, "accessibility_service_ready keyFilter=" +
                ((info.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) != 0) +
                " capabilities=${info.capabilities}")
    }

    /** The overlay is owned by this service, so handle physical Back here rather than in Compose. */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!isOverlayShowing || event.keyCode != KeyEvent.KEYCODE_BACK) return false
        if (event.action == KeyEvent.ACTION_UP && event.repeatCount == 0) {
            requestOverlayExit("hardware_back")
        }
        // Consume both key-down and key-up while the blocking window is visible.
        return true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val packageName = event?.packageName?.toString() ?: return
        val now = SystemClock.elapsedRealtime()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            val source = event.source
            val signature = "${packageName}|${event.contentChangeTypes}|" +
                    "${source?.viewIdResourceName.orEmpty()}|${source?.className?.toString().orEmpty()}"
            if (signature == lastContentChangeSignature &&
                now - lastContentChangeAt < CONTENT_CHANGE_DEBOUNCE_MS
            ) return
            lastContentChangeSignature = signature
            lastContentChangeAt = now
        }
        if (packageName == applicationContext.packageName) {
            if (activeShortVideoPackage != null) endReelsSession()
            return
        }
        val exitTargetPackage = overlayExitTargetPackage
        val explicitReelsEntryClick = exitTargetPackage == packageName &&
                event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED &&
                isReelsEntryClick(event, packageName)
        if (ReelsBlockSuppressionPolicy.shouldSuppressExitTransition(
                exitInProgress = isOverlayExitInProgress,
                targetPackage = exitTargetPackage,
                currentPackage = packageName,
                explicitReelsEntryClick = explicitReelsEntryClick
            )
        ) {
            Log.d(TAG, "overlay_exit_transition_event_suppressed package=$packageName type=${event.eventType}")
            return
        }
        if (isOverlayExitInProgress && exitTargetPackage != null &&
            (packageName != exitTargetPackage || explicitReelsEntryClick)
        ) {
            if (explicitReelsEntryClick) {
                finishOverlayExitNavigation("explicit_reels_reentry")
            } else {
                val activeRootPackage = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
                if (activeRootPackage != null && activeRootPackage != exitTargetPackage) {
                    finishOverlayExitNavigation("package_changed")
                } else {
                    return
                }
            }
        }
        val freshUserInteraction = event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
        if (ReelsBlockSuppressionPolicy.shouldSuppress(now, suppressReelsUntil, freshUserInteraction)) return
        if (freshUserInteraction) suppressReelsUntil = 0L

        if (activeShortVideoPackage != null && activeShortVideoPackage != packageName) {
            endReelsSession()
        } else if (trackedPackage != null && trackedPackage != packageName) {
            flushTrackedReelsSeconds(now)
            resetTrackedReelsSession()
        }

        if (ProtectionPreferences.isFrozen(this, packageName)) {
            removeReelsOverlay()
            mainHandler.removeCallbacks(reelsMonitor)
            if (activeShortVideoPackage == packageName || trackedPackage == packageName) {
                endReelsSession()
            }
            if (lastFrozenActionAt == 0L || now - lastFrozenActionAt > FROZEN_HOME_ACTION_COOLDOWN_MS) {
                lastFrozenActionAt = now
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
            return
        }

        // PREVENTIVE BLOCK: cover an attempted Reels entry immediately when its limit is already spent.
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED &&
            ProtectionPreferences.isReelsEnabled(this, packageName) &&
            hasExceededReelsLimit(packageName) &&
            isReelsEntryClick(event, packageName)
        ) {
            // Cover the attempted navigation immediately with the same blocking screen used
            // when the time limit is reached while already watching.
            blockReelsSurface(packageName, "limit_exceeded_entry")
            return
        }

        val reelsSurface = isShortVideoSurface(event, packageName)
        if (reelsSurface && ProtectionPreferences.isReelsEnabled(this, packageName)) {
            updateUsage(packageName, now)
        } else if (activeShortVideoPackage == packageName) {
            endReelsSession()
        }

        if (!reelsSurface || !ProtectionPreferences.isReelsEnabled(this, packageName)) {
            return
        }

        if (hasExceededReelsLimit(packageName)) {
            blockReelsSurface(packageName)
            return
        }

        mainHandler.removeCallbacks(reelsMonitor)
        mainHandler.postDelayed(reelsMonitor, REELS_MONITOR_INTERVAL_MS)
    }

    /**
     * Checks if the click event is on a Reels entry point (tab, icon, button).
     * Returns true when the user is trying to navigate INTO the Reels surface.
     */
    private fun isReelsEntryClick(event: AccessibilityEvent, packageName: String): Boolean {
        val source = event.source
        val text = listOf(source?.contentDescription, source?.text, event.contentDescription)
            .firstOrNull { !it.isNullOrBlank() }
            ?.toString()?.trim()?.lowercase().orEmpty()
        val viewId = (source?.viewIdResourceName ?: "").lowercase()
        return ReelsEntryClickPolicy.isEntryClick(packageName, text, viewId)
    }

    private fun hasExceededReelsLimit(packageName: String): Boolean {
        val periodsEnabled = ProtectionPreferences.arePeriodsEnabled(this, packageName)
        val period = if (periodsEnabled) {
            ProtectionPreferences.currentPeriod(this, packageName)
        } else null

        // If periods are enabled but no active period, fall back to global limit
        val (usagePeriodId, activePeriodLimitMinutes) = if (period != null) {
            period.id to period.minutes
        } else {
            "global" to null
        }

        val usedSeconds = ProtectionPreferences.getTotalUsedSeconds(
            this,
            packageName,
            LocalDate.now().toString(),
            usagePeriodId
        )
        return ReelsLimitPolicy.isExceeded(
            usedSeconds = usedSeconds.toLong(),
            globalLimitMinutes = ProtectionPreferences.getReelsLimitMinutes(this, packageName),
            periodsEnabled = periodsEnabled,
            activePeriodLimitMinutes = activePeriodLimitMinutes
        )
    }

    private fun updateUsage(packageName: String, nowMillis: Long) {
        if (trackedPackage != packageName) {
            if (trackedPackage != null) flushTrackedReelsSeconds(nowMillis)
            resetTrackedReelsSession()
            trackedPackage = packageName
            usageAccumulator.start(nowMillis)
            Log.i(TAG, "session_start package=$packageName elapsedRealtimeMs=$nowMillis")
        } else {
            recordReelsSeconds(nowMillis)
        }
    }

    private fun recordReelsSeconds(nowMillis: Long) {
        val packageName = trackedPackage ?: return
        val elapsedSeconds = usageAccumulator.consumeWholeSeconds(nowMillis)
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
        Log.d(TAG, "usage_recorded package=$packageName seconds=$elapsedSeconds period=${period?.id ?: "global"}")
    }

    private fun flushTrackedReelsSeconds(nowMillis: Long = SystemClock.elapsedRealtime()) {
        if (trackedPackage == null) return
        recordReelsSeconds(nowMillis)
    }

    private fun resetTrackedReelsSession() {
        trackedPackage = null
        lastReelsConfirmedAt = 0L
        usageAccumulator.reset()
    }

    /**
     * UsageStatsManager is more reliable than rootInActiveWindow while a video
     * is playing because some Android builds temporarily expose a null or
     * service-owned accessibility root.
     */
    private fun isPackageInForeground(packageName: String, now: Long): Boolean {
        val rootPackage = runCatching {
            rootInActiveWindow?.packageName?.toString()
        }.getOrNull()
        if (!rootPackage.isNullOrBlank()) return rootPackage == packageName

        // UsageStats is a fallback only when Android exposes no accessibility root.
        if (lastUsageStatsCheckAt == 0L || now - lastUsageStatsCheckAt >= USAGE_STATS_CACHE_MS) {
            val wallNow = System.currentTimeMillis()
            val recentStats = runCatching {
                usageStatsManager.queryUsageStats(
                    UsageStatsManager.INTERVAL_DAILY,
                    wallNow - USAGE_STATS_LOOKBACK_MS,
                    wallNow
                )
            }.getOrNull().orEmpty()
            cachedForegroundPackage = recentStats
                .filter { it.lastTimeUsed > 0L }
                .maxByOrNull { it.lastTimeUsed }
                ?.packageName
            lastUsageStatsCheckAt = now
        }
        return cachedForegroundPackage?.let { it == packageName }
            ?: (now - lastReelsConfirmedAt <= FOREGROUND_UNKNOWN_GRACE_MS)
    }

    private fun isShortVideoSurface(event: AccessibilityEvent, packageName: String): Boolean {
        remainingDetectionTreeNodes = MAX_DETECTION_TREE_NODES
        val source = event.source
        val clickedControlText = if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            listOf(source?.contentDescription, source?.text, event.contentDescription)
                .firstOrNull { !it.isNullOrBlank() }
                ?.toString()?.trim()?.lowercase().orEmpty()
        } else ""
        val clickedControlViewId = if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            source?.viewIdResourceName?.lowercase().orEmpty()
        } else ""
        val clickedText = "$clickedControlText $clickedControlViewId".trim()

        // Leaving the Reels surface: the user tapped Inbox / Profile / Search, etc.
        if ((clickedControlText.isNotEmpty() && isNonReelsTabLabel(clickedControlText, packageName)) ||
            (clickedControlViewId.isNotEmpty() && isNonReelsTabLabel(clickedControlViewId, packageName))
        ) {
            if (activeShortVideoPackage == packageName) {
                endReelsSession()
            }
            logSurfaceDecision(packageName, event, detected = false, reason = "explicit_non_reels_tab")
            return false
        }

        val now = SystemClock.elapsedRealtime()
        val root = runCatching { rootInActiveWindow }.getOrNull()
            ?.takeIf { it.packageName?.toString() == packageName } ?: run {
                var p: AccessibilityNodeInfo? = source
                while (p?.parent != null) {
                    p = p.parent
                }
                p?.takeIf { it.packageName?.toString() == packageName } ?: source
            }
        val reelsEntryClicked = event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED &&
                isReelsEntryClick(event, packageName)
        val evidence = if (root != null && packageName in SHORT_VIDEO_EVIDENCE_PACKAGES) {
            collectReelsSurfaceEvidence(root, packageName)
        } else ReelsSurfaceEvidence()
        val youtubeNonReelsTabSelected = if (packageName == YOUTUBE_PACKAGE && root != null) {
            remainingDetectionTreeNodes = MAX_DETECTION_TREE_NODES
            containsAnySelectedLabel(root, YOUTUBE_NON_REELS_TAB_LABELS, depth = 0)
        } else false
        val youtubeShortsMarkerVisible = if (packageName == YOUTUBE_PACKAGE) {
            remainingDetectionTreeNodes = MAX_DETECTION_TREE_NODES
            isYoutubeShortsSurface(source, root)
        } else false
        val detected = when (packageName) {
            YOUTUBE_PACKAGE -> ReelsSurfaceEvidencePolicy.isYouTubeShortsSurface(
                visibleShortsMarker = youtubeShortsMarkerVisible,
                shortsEntryClicked = reelsEntryClicked
            )
            TIKTOK_PACKAGE, TIKTOK_PACKAGE_ALT, TIKTOK_LITE_PACKAGE -> {
                // Try new policy first, then fall back to permissive old logic
                ReelsSurfaceEvidencePolicy.isTikTokSurface(evidence, reelsEntryClicked) ||
                isTikTokReelsSurface(event, source, root, clickedText)
            }
            INSTAGRAM_PACKAGE, INSTAGRAM_LITE_PACKAGE ->
                ReelsSurfaceEvidencePolicy.isInstagramSurface(evidence, reelsEntryClicked)
            FACEBOOK_PACKAGE, FACEBOOK_LITE_PACKAGE ->
                ReelsSurfaceEvidencePolicy.isFacebookSurface(evidence, reelsEntryClicked)
            else -> isGenericShortVideoSurface(event, source, packageName)
        }

        if (detected) {
            activeShortVideoPackage = packageName
            lastReelsConfirmedAt = now
        } else if (activeShortVideoPackage == packageName) {
            if (ReelsSurfaceSessionPolicy.shouldKeepAfterMiss(
                    activeSurfaceMatchesPackage = true,
                    nowMillis = now,
                    lastConfirmedAtMillis = lastReelsConfirmedAt,
                    gracePeriodMillis = DETECTION_GRACE_MS,
                    confirmedNonReelsSurface = evidence.selectedNonReelsTab ||
                            (packageName == YOUTUBE_PACKAGE && youtubeNonReelsTabSelected && !detected)
                )
            ) {
                logSurfaceDecision(packageName, event, detected = true, reason = "temporary_evidence_gap")
                return true
            }
            endReelsSession()
        }
        logSurfaceDecision(
            packageName,
            event,
            detected,
            if (detected) "multi_signal_surface_evidence"
            else if (remainingDetectionTreeNodes <= 0) "tree_budget_exhausted"
            else "no_combined_surface_evidence",
            signals = "reelsTab=${evidence.selectedReelsTab},nonReelsTab=${evidence.selectedNonReelsTab}," +
                    "reelsNode=${evidence.largeReelsNode},media=${evidence.largeMediaNode}," +
                    "tallScroll=${evidence.largeVerticalScroller},actions=${evidence.actionCount}," +
                    "actionRail=${evidence.hasVerticalActionRail},entryClick=$reelsEntryClicked"
        )
        return detected
    }

    private fun logSurfaceDecision(
        packageName: String,
        event: AccessibilityEvent,
        detected: Boolean,
        reason: String,
        signals: String = ""
    ) {
        if (!detected && packageName !in KNOWN_SHORT_VIDEO_PACKAGES) return
        val now = SystemClock.elapsedRealtime()
        val lastLoggedAt = lastDetectionLogAt[packageName] ?: 0L
        val importantEvent = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
        val minimumInterval = if (importantEvent) IMPORTANT_DETECTION_LOG_INTERVAL_MS else DETECTION_LOG_INTERVAL_MS
        if (now - lastLoggedAt < minimumInterval) return
        lastDetectionLogAt[packageName] = now
        Log.d(
            TAG,
            "surface package=$packageName event=${event.eventType} " +
                    "screen=${if (detected) "short_video" else "other"} reason=$reason " +
                    "reelsEnabled=${ProtectionPreferences.isReelsEnabled(this, packageName)} " +
                    "treeNodesRemaining=$remainingDetectionTreeNodes signals=$signals"
        )
    }

    /** Collects semantic, geometry, scrolling and action evidence without exhausting the tree budget. */
    private fun collectReelsSurfaceEvidence(
        root: AccessibilityNodeInfo,
        packageName: String
    ): ReelsSurfaceEvidence {
        remainingDetectionTreeNodes = MAX_DETECTION_TREE_NODES
        val screenWidth = resources.displayMetrics.widthPixels.toFloat().coerceAtLeast(1f)
        val screenHeight = resources.displayMetrics.heightPixels.toFloat().coerceAtLeast(1f)
        val actionPositions = mutableMapOf<String, Pair<Float, Float>>()
        var selectedReelsTab = false
        var selectedNonReelsTab = false
        var reelsLabelVisible = false
        var feedLabelVisible = false
        var largeReelsNode = false
        var largeMediaNode = false
        var largeVerticalScroller = false
        var hasLikeAction = false
        var hasCommentAction = false
        var hasShareAction = false

        val reelsLabels = when (packageName) {
            TIKTOK_PACKAGE, TIKTOK_PACKAGE_ALT, TIKTOK_LITE_PACKAGE -> listOf(
                "reels", "reel", "for you", "for_you", "foryou", "following", "لك", "متابعة", "أتابعه"
            )
            INSTAGRAM_PACKAGE, INSTAGRAM_LITE_PACKAGE -> INSTAGRAM_REELS_LABELS
            else -> FACEBOOK_REELS_LABELS
        }
        val nonReelsLabels = when (packageName) {
            TIKTOK_PACKAGE, TIKTOK_PACKAGE_ALT, TIKTOK_LITE_PACKAGE -> TIKTOK_NON_REELS_SCREEN_LABELS
            INSTAGRAM_PACKAGE, INSTAGRAM_LITE_PACKAGE -> INSTAGRAM_NON_REELS_LABELS
            else -> FACEBOOK_NON_REELS_LABELS
        }
        val likeLabels = listOf(
            "like", "likes", "liked", "إعجاب", "أعجبني", "اعجبني", "تفاعلات", "زر الإعجاب",
            "heart", "favorite", "قلب", "لايك", "like_button", "reaction_like"
        )
        val commentLabels = listOf(
            "comment", "comments", "تعليق", "تعليقات", "إضافة تعليق", "كتابة تعليق",
            "comment_button", "chat", "chat_bubble", "speech_bubble", "تعليقات"
        )
        val shareLabels = listOf(
            "share", "send", "مشاركة", "أرسل", "ارسال", "إعادة نشر", "إعادة نكش", "repost",
            "share_button", "send_to", "forward", "إرسال", "نسخ الرابط", "copy_link"
        )
        val mediaTokens = listOf("video", "player", "surface", "texture", "media", "aweme", "exoplayer", "videoview", "videoplayer", "clips", "reel")
        val reelTokens = listOf("reel", "reels", "clips", "ريلز", "الريلز", "shorts", "fb_shorts")

        // Scrollers may be partial-height, but a generic feed video is not a full-screen player.
        val isInstaOrFb = packageName in setOf(INSTAGRAM_PACKAGE, INSTAGRAM_LITE_PACKAGE, FACEBOOK_PACKAGE, FACEBOOK_LITE_PACKAGE)
        val reelsViewerMarkers = listOf(
            "player", "viewer", "fragment", "pager", "root", "surface", "video",
            "scroll", "recycler", "content", "container", "feed"
        )

        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (!consumeDetectionTreeNode(depth, 28)) return
            if (!node.isVisibleToUser) return
            val text = "${node.text ?: ""} ${node.contentDescription ?: ""}".lowercase()
            val viewId = node.viewIdResourceName?.lowercase().orEmpty()
            val className = node.className?.toString()?.lowercase().orEmpty()
            val semanticText = "$text $viewId $className"
            val semanticIdentifier = "$viewId $className"
            val selected = node.isSelected || node.isChecked
            val hasReelsLabel = reelsLabels.any(semanticText::contains)
            if (hasReelsLabel) reelsLabelVisible = true
            if (selected && hasReelsLabel) selectedReelsTab = true
            if (selected && nonReelsLabels.any(semanticText::contains)) selectedNonReelsTab = true
            if (packageName in setOf(TIKTOK_PACKAGE, TIKTOK_PACKAGE_ALT, TIKTOK_LITE_PACKAGE) &&
                listOf("for you", "for_you", "foryou", "following", "لك", "متابعة", "أتابعه")
                    .any(semanticText::contains)
            ) feedLabelVisible = true

            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val isViewerSized = bounds.height() >= screenHeight * MIN_VIEWER_HEIGHT_FRACTION &&
                    bounds.width() >= screenWidth * MIN_VIEWER_WIDTH_FRACTION
            if (isInstaOrFb) {
                val hasDedicatedReelsIdentifier = !semanticIdentifier.contains("tab") &&
                        reelTokens.any(semanticIdentifier::contains) &&
                        reelsViewerMarkers.any(semanticIdentifier::contains)
                if (hasDedicatedReelsIdentifier && isViewerSized) largeReelsNode = true
                val isFullScreenMedia = bounds.height() >= screenHeight * FULL_SCREEN_MEDIA_HEIGHT_FRACTION &&
                        bounds.width() >= screenWidth * FULL_SCREEN_MEDIA_WIDTH_FRACTION
                if (isFullScreenMedia && mediaTokens.any(semanticIdentifier::contains)) largeMediaNode = true
            } else {
                if (isViewerSized && reelTokens.any(semanticText::contains)) largeReelsNode = true
                if (isViewerSized && mediaTokens.any(semanticText::contains)) largeMediaNode = true
            }

            // For Instagram/Facebook, also detect vertical scroller on RecyclerView/ViewPager
            // even if not the full screen size (the feed container)
            if (node.isScrollable) {
                val boundsHeight = bounds.height()
                val boundsWidth = bounds.width()
                val isSignificantScroll = if (isInstaOrFb) {
                    boundsHeight >= screenHeight * 0.2f && boundsWidth >= screenWidth * 0.3f
                } else {
                    isViewerSized
                }
                if (isSignificantScroll) largeVerticalScroller = true
            }

            fun recordAction(labels: List<String>, key: String): Boolean {
                if (labels.none(semanticText::contains)) return false
                if (key !in actionPositions && bounds.width() > 0 && bounds.height() > 0) {
                    actionPositions[key] = Pair(
                        (bounds.left + bounds.right) / 2f,
                        (bounds.top + bounds.bottom) / 2f
                    )
                }
                return true
            }
            hasLikeAction = recordAction(likeLabels, "like") || hasLikeAction
            hasCommentAction = recordAction(commentLabels, "comment") || hasCommentAction
            hasShareAction = recordAction(shareLabels, "share") || hasShareAction

            for (index in 0 until node.childCount) {
                val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
                visit(child, depth + 1)
                if (remainingDetectionTreeNodes <= 0) break
            }
        }
        visit(root, 0)

        val actionPoints = actionPositions.values.toList()
        val hasVerticalActionRail = actionPoints.size >= 2 && actionPoints.any { first ->
            actionPoints.any { second ->
                val verticalGap = kotlin.math.abs(first.second - second.second)
                val horizontalGap = kotlin.math.abs(first.first - second.first)
                val nearScreenEdge = first.first < screenWidth * .38f || first.first > screenWidth * .62f
                nearScreenEdge && verticalGap >= screenHeight * .16f && horizontalGap <= screenWidth * .25f
            }
        }
        return ReelsSurfaceEvidence(
            selectedReelsTab = selectedReelsTab,
            selectedNonReelsTab = selectedNonReelsTab,
            reelsLabelVisible = reelsLabelVisible,
            feedLabelVisible = feedLabelVisible,
            largeReelsNode = largeReelsNode,
            largeMediaNode = largeMediaNode,
            largeVerticalScroller = largeVerticalScroller,
            hasLikeAction = hasLikeAction,
            hasCommentAction = hasCommentAction,
            hasShareAction = hasShareAction,
            hasVerticalActionRail = hasVerticalActionRail
        )
    }

    /** Labels of bottom-navigation tabs / screens that are not the Reels surface. */
    private fun isNonReelsTabLabel(text: String, packageName: String): Boolean {
        val labels = when (packageName) {
            TIKTOK_PACKAGE, TIKTOK_PACKAGE_ALT, TIKTOK_LITE_PACKAGE -> TIKTOK_NON_REELS_LABELS
            INSTAGRAM_PACKAGE, INSTAGRAM_LITE_PACKAGE -> INSTAGRAM_NON_REELS_LABELS
            FACEBOOK_PACKAGE, FACEBOOK_LITE_PACKAGE -> FACEBOOK_NON_REELS_LABELS
            YOUTUBE_PACKAGE -> YOUTUBE_NON_REELS_TAB_LABELS
            else -> emptyList()
        }
        val normalized = text.trim().lowercase()
        return labels.any { label ->
            val viewIdLabel = label.replace(' ', '_')
            normalized == label || normalized == "$label tab" || normalized == "$label button" ||
                    normalized.endsWith("_${viewIdLabel}_tab") ||
                    normalized.endsWith("_${viewIdLabel}_button") ||
                    normalized.endsWith("_$viewIdLabel")
        }
    }

    private fun consumeDetectionTreeNode(depth: Int, maxDepth: Int): Boolean {
        if (depth > maxDepth || remainingDetectionTreeNodes <= 0) return false
        remainingDetectionTreeNodes--
        return true
    }

    private fun isYoutubeShortsSurface(source: AccessibilityNodeInfo?, root: AccessibilityNodeInfo?): Boolean {
        if (source?.isVisibleToUser == true &&
            YOUTUBE_SHORTS_VIEW_IDS.any { source.viewIdResourceName?.lowercase()?.contains(it) == true }
        ) {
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
        val contentRoot = root ?: source
        if (contentRoot != null) {
            // Text can remain in hidden tabs, so only a selected non-feed tab is decisive.
            if (containsAnySelectedLabel(contentRoot, TIKTOK_NON_REELS_SCREEN_LABELS, 0)) return false
            val sourceViewId = source?.viewIdResourceName?.lowercase().orEmpty()
            if ((TIKTOK_PLAYER_VIEW_IDS.any(sourceViewId::contains) && source != null && isLargeViewerNode(source)) ||
                containsTikTokVideoContainer(contentRoot, 0)
            ) return true
            val feedTabSelected = containsAnySelectedLabel(contentRoot, TIKTOK_REELS_LABELS, 0)
            val feedLabelVisible = containsAnyLabel(contentRoot, TIKTOK_REELS_LABELS, 0)
            val hasFeedContainer = containsTikTokFeedContainer(contentRoot, 0)
            val hasVideoActions = containsAnyLabel(contentRoot, TIKTOK_VIDEO_ACTION_LABELS, 0)
            val largeVerticalScroller = event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED &&
                    source != null && source.isScrollable && isLargeViewerNode(source)
            val feedScreenConfirmed = feedTabSelected || feedLabelVisible ||
                    (clickedText.isNotEmpty() && TIKTOK_REELS_LABELS.any(clickedText::contains))
            if (hasFeedContainer && feedScreenConfirmed &&
                (hasVideoActions || event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED)
            ) return true
            if (feedScreenConfirmed && hasVideoActions && largeVerticalScroller) return true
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
        val contentRoot = root ?: source ?: return false
        val isNonReelsTabSelected = containsAnySelectedLabel(contentRoot, INSTAGRAM_NON_REELS_LABELS, 0)
        val hasLargeViewer = (source != null && isLargeReelsView(source, INSTAGRAM_REELS_VIEW_IDS)) ||
                containsInstagramReelsContainer(contentRoot, 0)
        if (isNonReelsTabSelected && !hasLargeViewer) {
            return false
        }

        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED &&
            INSTAGRAM_REELS_LABELS.any(clickedText::contains)
        ) return true
        if (hasLargeViewer) return true
        if (containsAnySelectedLabel(contentRoot, INSTAGRAM_REELS_LABELS, 0)) return true
        return false
    }

    private fun isFacebookReelsSurface(
        event: AccessibilityEvent,
        source: AccessibilityNodeInfo?,
        root: AccessibilityNodeInfo?,
        clickedText: String
    ): Boolean {
        val contentRoot = root ?: source ?: return false
        val isNonReelsTabSelected = containsAnySelectedLabel(contentRoot, FACEBOOK_NON_REELS_LABELS, 0)
        val hasLargeViewer = (source != null && isLargeReelsView(source, FACEBOOK_REELS_VIEW_IDS)) ||
                containsFacebookReelsContainer(contentRoot, 0)
        if (isNonReelsTabSelected && !hasLargeViewer) {
            return false
        }

        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED &&
            FACEBOOK_REELS_LABELS.any(clickedText::contains)
        ) return true
        if (hasLargeViewer) return true
        if (containsAnySelectedLabel(contentRoot, FACEBOOK_REELS_LABELS, 0)) return true
        return false
    }

    /** True when any node in the tree carries one of the given labels. */
    private fun containsAnyLabel(node: AccessibilityNodeInfo, labels: List<String>, depth: Int): Boolean {
        if (!consumeDetectionTreeNode(depth, 20)) return false
        val value = "${node.text ?: ""} ${node.contentDescription ?: ""} ${node.viewIdResourceName ?: ""}".lowercase()
        if (value.isNotBlank() && labels.any(value::contains)) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsAnyLabel(child, labels, depth + 1)) return true
        }
        return false
    }

    /** True when a node carrying one of the labels is selected (an active bottom-nav tab). */
    private fun containsAnySelectedLabel(node: AccessibilityNodeInfo, labels: List<String>, depth: Int): Boolean {
        if (!consumeDetectionTreeNode(depth, 20)) return false
        val value = "${node.text ?: ""} ${node.contentDescription ?: ""} ${node.viewIdResourceName ?: ""}".lowercase()
        if (node.isVisibleToUser && value.isNotBlank() && labels.any(value::contains) &&
            (node.isSelected || node.isChecked)
        ) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsAnySelectedLabel(child, labels, depth + 1)) return true
        }
        return false
    }

    private fun containsMultipleLabels(
        node: AccessibilityNodeInfo,
        labels: List<String>,
        requiredMatches: Int,
        depth: Int = 0,
        matchedLabels: MutableSet<String> = mutableSetOf()
    ): Boolean {
        if (!consumeDetectionTreeNode(depth, 20)) return false
        val value = "${node.text ?: ""} ${node.contentDescription ?: ""}".lowercase()
        labels.filterTo(matchedLabels) { value.contains(it) }
        if (matchedLabels.size >= requiredMatches) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsMultipleLabels(child, labels, requiredMatches, depth + 1, matchedLabels)) return true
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
        if (!consumeDetectionTreeNode(depth, 20)) return false
        if (!node.isVisibleToUser) return false
        val viewId = node.viewIdResourceName?.lowercase().orEmpty()
        if (YOUTUBE_SHORTS_VIEW_IDS.any(viewId::contains)) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsYoutubeShortsContainer(child, depth + 1)) return true
        }
        return false
    }

    private fun containsTikTokVideoContainer(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (!consumeDetectionTreeNode(depth, 20)) return false
        val viewId = node.viewIdResourceName?.lowercase().orEmpty()
        if (TIKTOK_PLAYER_VIEW_IDS.any(viewId::contains) && isLargeViewerNode(node)) return true
        val className = node.className?.toString()?.lowercase().orEmpty()
        if ((className.contains("videoview", ignoreCase = true) || className.contains("player", ignoreCase = true)) &&
            isLargeViewerNode(node)
        ) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsTikTokVideoContainer(child, depth + 1)) return true
        }
        return false
    }

    private fun containsTikTokFeedContainer(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (!consumeDetectionTreeNode(depth, 16)) return false
        val viewId = node.viewIdResourceName?.lowercase().orEmpty()
        if (TIKTOK_FEED_CONTAINER_VIEW_IDS.any(viewId::contains)) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsTikTokFeedContainer(child, depth + 1)) return true
        }
        return false
    }

    private fun containsInstagramReelsContainer(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (!consumeDetectionTreeNode(depth, 20)) return false
        if (isLargeReelsView(node, INSTAGRAM_REELS_VIEW_IDS)) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsInstagramReelsContainer(child, depth + 1)) return true
        }
        return false
    }

    private fun containsFacebookReelsContainer(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (!consumeDetectionTreeNode(depth, 20)) return false
        if (isLargeReelsView(node, FACEBOOK_REELS_VIEW_IDS)) return true
        val className = node.className?.toString()?.lowercase().orEmpty()
        if (className.contains("reels") &&
            listOf("player", "viewer", "fragment", "surface").any(className::contains) &&
            isLargeViewerNode(node)
        ) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsFacebookReelsContainer(child, depth + 1)) return true
        }
        return false
    }

    private fun isLargeReelsView(node: AccessibilityNodeInfo, viewIdPatterns: List<String>): Boolean {
        val viewId = node.viewIdResourceName?.lowercase().orEmpty()
        val className = node.className?.toString()?.lowercase().orEmpty()
        val hasReelsSemantic = viewIdPatterns.any(viewId::contains) ||
                viewId.contains("reel") || viewId.contains("clips") ||
                className.contains("reel") || className.contains("clips")
        return hasReelsSemantic && isLargeViewerNode(node)
    }

    private fun isLargeViewerNode(node: AccessibilityNodeInfo): Boolean {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val metrics = resources.displayMetrics
        return bounds.height().toFloat() >= metrics.heightPixels * MIN_VIEWER_HEIGHT_FRACTION &&
                bounds.width().toFloat() >= metrics.widthPixels * MIN_VIEWER_WIDTH_FRACTION
    }

    /** Confirms a large player/viewer before using a Reels header as fallback evidence. */
    private fun containsVideoViewerStructure(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (!consumeDetectionTreeNode(depth, 16)) return false
        val viewId = node.viewIdResourceName?.lowercase().orEmpty()
        val className = node.className?.toString()?.lowercase().orEmpty()
        val hasReelsSpecificId = (viewId.contains("reels") || viewId.contains("reel") || viewId.contains("clips")) &&
                listOf("player", "viewer", "video", "fragment", "root", "surface", "container")
                    .any(viewId::contains)
        val isMediaPlayerClass = listOf(
            "videoview", "videoplayer", "exoplayer", "surfaceview", "textureview"
        ).any(className::contains)
        val looksLikePlayer = hasReelsSpecificId || isMediaPlayerClass
        if (looksLikePlayer && isLargeViewerNode(node)) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsVideoViewerStructure(child, depth + 1)) return true
        }
        return false
    }

    /**
     * Generic detection for short video surfaces (Reels, Shorts, etc.) in ANY app.
     */
    private fun isGenericShortVideoSurface(
        event: AccessibilityEvent,
        source: AccessibilityNodeInfo?,
        packageName: String
    ): Boolean {
        if (packageName == applicationContext.packageName) return false
        if (KNOWN_SHORT_VIDEO_PACKAGES.contains(packageName)) return false

        val sourceText = "${source?.text ?: ""} ${source?.contentDescription ?: ""} ${source?.viewIdResourceName ?: ""}"
        val eventText = "${event.text.joinToString(" ")} ${event.contentDescription ?: ""} $sourceText".lowercase()
        val viewId = source?.viewIdResourceName?.lowercase().orEmpty()
        val className = source?.className?.toString()?.lowercase().orEmpty()

        val shortVideoKeywords = listOf(
            "reels", "shorts", "short video", "reel", "الريلز", "ريلز", "مقاطع قصيرة",
            "short_video", "reel_video", "tiktok", "reel_player", "clips"
        )
        val hasShortVideoLabel = shortVideoKeywords.any { eventText.contains(it) }

        val specificShortVideoPatterns = listOf("reel", "short", "shorts", "aweme", "vertical_video", "clips")
        val hasSpecificViewId = specificShortVideoPatterns.any(viewId::contains)
        val hasSpecificClassName = specificShortVideoPatterns.any(className::contains)

        val root = rootInActiveWindow
        val hasVideoStructure = root != null && hasVideoFeedStructure(root, 0)
        // Generic feed/video IDs and scroll events are too common to be proof by themselves.
        return hasVideoStructure && (hasShortVideoLabel || hasSpecificViewId || hasSpecificClassName)
    }

    private fun hasVideoFeedStructure(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (!consumeDetectionTreeNode(depth, 15)) return false

        val className = node.className?.toString()?.lowercase().orEmpty()
        val viewId = node.viewIdResourceName?.lowercase().orEmpty()

        val isFeedContainer = className.contains("recyclerview") ||
            className.contains("listview") ||
            className.contains("viewpager") ||
            className.contains("gridview") ||
            viewId.contains("feed") ||
            viewId.contains("list") ||
            viewId.contains("recycler") ||
            viewId.contains("pager")

        val isVideoElement = className.contains("videoview") ||
            className.contains("videoplayer") ||
            className.contains("mediaplayer") ||
            className.contains("exoplayer") ||
            className.contains("surfaceview") ||
            className.contains("textureview") ||
            viewId.contains("video") ||
            viewId.contains("player")

        if (isFeedContainer) {
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                val childClassName = child.className?.toString()?.lowercase().orEmpty()
                val childViewId = child.viewIdResourceName?.lowercase().orEmpty()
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

        if (isVideoElement) {
            var parent = node.parent
            var parentDepth = 0
            while (parent != null && parentDepth < 5) {
                val parentClassName = parent.className?.toString()?.lowercase().orEmpty()
                val parentViewId = parent.viewIdResourceName?.lowercase().orEmpty()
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

        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (hasVideoFeedStructure(child, depth + 1)) return true
        }

        return false
    }

    private fun containsSelectedShortVideoControl(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (!consumeDetectionTreeNode(depth, 14)) return false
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
        if (isOverlayExitInProgress && packageName == overlayExitTargetPackage) {
            Log.d(TAG, "blocking_overlay_suppressed_during_navigation package=$packageName")
            return
        }
        // Check suppression - don't show overlay if recently suppressed
        val now = SystemClock.elapsedRealtime()
        if (now < suppressReelsUntil) {
            Log.d(TAG, "blocking_overlay_suppressed package=$packageName remainingMs=${suppressReelsUntil - now}")
            return
        }

        overlayTargetPackage = packageName
        val existingOverlay = reelsOverlay
        if (existingOverlay != null) {
            if (runCatching { existingOverlay.isAttachedToWindow }.getOrDefault(false)) {
                Log.d(TAG, "blocking_overlay_already_attached package=$packageName")
                return
            }
            // A detached stale View must not suppress all later attempts to block.
            reelsOverlay = null
            isOverlayShowing = false
            Log.w(TAG, "blocking_overlay_stale_reference_cleared package=$packageName")
        }
        if (reelsOverlay == null && isOverlayShowing) {
            isOverlayShowing = false
            Log.w(TAG, "blocking_overlay_state_resynchronized package=$packageName")
        }

        // Also check if overlay is already showing
        if (isOverlayShowing) {
            Log.d(TAG, "blocking_overlay_already_showing package=$packageName")
            return
        }

        val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            // Remove click listeners from root and content to avoid intercepting button clicks
            isClickable = false
            isFocusable = true
            isFocusableInTouchMode = true
            setOnKeyListener { _, keyCode, event ->
                if (keyCode != KeyEvent.KEYCODE_BACK) return@setOnKeyListener false
                if (event.action == KeyEvent.ACTION_UP && event.repeatCount == 0) {
                    requestOverlayExit("overlay_window_back")
                }
                true
            }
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
            isClickable = false
            isFocusable = false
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
            isClickable = true
            isFocusable = true
            setOnClickListener {
                Log.i(TAG, "blocking_overlay_button_clicked package=$overlayTargetPackage")
                requestOverlayExit("overlay_button")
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
        val added = runCatching { windowManager.addView(root, params) }
        if (added.isSuccess) {
            reelsOverlay = root
            isOverlayShowing = true
            root.requestFocus()
            Log.i(TAG, "blocking_overlay_shown package=$packageName reason=usage_limit_exceeded")
        } else {
            overlayTargetPackage = null
            isOverlayShowing = false
            Log.e(TAG, "blocking_overlay_failed package=$packageName", added.exceptionOrNull())
        }
    }

    /**
     * Exits to device home screen using multiple strategies.
     * Works from overlay context where performGlobalAction may not work.
     */
    private fun exitToDeviceHomeScreen(): Boolean {
        val homeActionResult = runCatching { performGlobalAction(GLOBAL_ACTION_HOME) }
            .getOrElse { error ->
                Log.w(TAG, "device_home_global_action_failed", error)
                false
            }
        if (homeActionResult) {
            Log.i(TAG, "device_home_exit GLOBAL_ACTION_HOME succeeded")
            return true
        }

        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        }
        val intentStarted = runCatching {
            startActivity(homeIntent)
            true
        }.getOrElse { error ->
            Log.w(TAG, "exitToDeviceHomeScreen intent failed", error)
            false
        }
        if (intentStarted) {
            Log.i(TAG, "device_home_exit intent succeeded")
            return true
        }
        Log.e(TAG, "device_home_exit_failed")
        return false
    }

    private fun requestOverlayExit(trigger: String) {
        if (!isOverlayShowing) {
            Log.w(TAG, "overlay_exit_ignored_not_showing trigger=$trigger")
            return
        }
        mainHandler.post { handleOverlayExit(trigger) }
    }

    private fun handleOverlayExit(trigger: String) {
        if (isOverlayExitInProgress) {
            Log.d(TAG, "overlay_exit_ignored_in_progress trigger=$trigger")
            if (isOverlayShowing) removeReelsOverlay()
            return
        }
        val targetPackage = overlayTargetPackage ?: activeShortVideoPackage ?: trackedPackage
        mainHandler.removeCallbacks(overlayExitGuardReset)
        isOverlayExitInProgress = true
        overlayExitTargetPackage = targetPackage
        appHomeBackAttempted = false
        suppressReelsUntil = SystemClock.elapsedRealtime() + BLOCK_SUPPRESSION_MS
        Log.i(TAG, "overlay_exit_requested trigger=$trigger targetPackage=${targetPackage ?: "unknown"}")

        try {
            removeReelsOverlay()
            mainHandler.removeCallbacks(reelsMonitor)
            runCatching { endReelsSession() }
                .onFailure { Log.e(TAG, "overlay_exit_session_flush_failed", it) }
            activeShortVideoPackage = null
            overlayTargetPackage = null

            when (OverlayExitPolicy.destinationFor(targetPackage)) {
                OverlayExitDestination.DEVICE_HOME -> {
                    val exited = exitToDeviceHomeScreen()
                    if (!exited) Log.e(TAG, "overlay_exit_destination_failed route=device_home")
                }
                OverlayExitDestination.APP_HOME -> {
                    val navigated = targetPackage?.let(::returnToAppHome) == true
                    if (navigated && targetPackage != null) {
                        mainHandler.postDelayed(
                            { recheckProtectedSurfaceAfterNavigation(targetPackage, retriesRemaining = 1) },
                            HOME_NAVIGATION_RECHECK_MS
                        )
                    } else {
                        Log.w(TAG, "app_home_navigation_failed_fallback_to_device_home package=$targetPackage")
                        if (!exitToDeviceHomeScreen()) {
                            Log.e(TAG, "overlay_exit_destination_failed route=app_and_device_home")
                        }
                    }
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "overlay_exit_unexpected_failure fallback=device_home", error)
            removeReelsOverlay()
            activeShortVideoPackage = null
            overlayTargetPackage = null
            resetTrackedReelsSession()
            if (targetPackage == YOUTUBE_PACKAGE) {
                targetPackage?.let(::launchAppHomeActivity)
            } else {
                exitToDeviceHomeScreen()
            }
        } finally {
            mainHandler.removeCallbacks(overlayExitGuardReset)
            mainHandler.postDelayed(overlayExitGuardReset, OVERLAY_EXIT_GUARD_MS)
        }
    }

    private fun returnToAppHome(packageName: String): Boolean {
        // Let WindowManager restore the target app's accessibility root after removing our overlay.
        mainHandler.postDelayed({
            if (clickAppHomeTab(packageName)) {
                Log.i(TAG, "app_home_navigation package=$packageName method=accessibility_tab")
                return@postDelayed
            }

            if (launchAppHomeActivity(packageName)) {
                Log.i(TAG, "app_home_navigation package=$packageName method=launch_activity")
                return@postDelayed
            }

            performSingleAppHomeBack(packageName)
        }, OVERLAY_REMOVAL_SETTLE_MS)
        return true
    }

    private fun launchAppHomeActivity(packageName: String): Boolean {
        val launchIntent = runCatching { packageManager.getLaunchIntentForPackage(packageName) }
            .onFailure { Log.w(TAG, "app_home_navigation_intent_lookup_failed package=$packageName", it) }
            .getOrNull() ?: return false
        return runCatching {
            launchIntent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            )
            startActivity(launchIntent)
            true
        }.getOrElse { error ->
            Log.w(TAG, "app_home_navigation_launch_failed package=$packageName", error)
            false
        }
    }

    private fun performSingleAppHomeBack(packageName: String): Boolean {
        if (appHomeBackAttempted) return false
        val backed = runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }
            .getOrElse { error ->
                Log.w(TAG, "app_home_global_back_failed package=$packageName", error)
                false
            }
        if (backed) {
            appHomeBackAttempted = true
            Log.i(TAG, "app_home_navigation package=$packageName method=single_global_back")
        }
        return backed
    }

    private fun clickAppHomeTab(packageName: String): Boolean {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return false
        if (root.packageName?.toString() != packageName) return false
        val labels = when (packageName) {
            TIKTOK_PACKAGE, TIKTOK_PACKAGE_ALT, TIKTOK_LITE_PACKAGE -> TIKTOK_HOME_TAB_LABELS
            INSTAGRAM_PACKAGE, INSTAGRAM_LITE_PACKAGE -> APP_HOME_TAB_LABELS
            FACEBOOK_PACKAGE, FACEBOOK_LITE_PACKAGE -> APP_HOME_TAB_LABELS
            YOUTUBE_PACKAGE -> APP_HOME_TAB_LABELS
            else -> APP_HOME_TAB_LABELS
        }
        return clickHomeTabNode(root, labels, depth = 0, remainingNodes = intArrayOf(MAX_HOME_TREE_NODES))
    }

    private fun clickHomeTabNode(
        node: AccessibilityNodeInfo,
        labels: List<String>,
        depth: Int,
        remainingNodes: IntArray
    ): Boolean {
        if (depth > MAX_HOME_TREE_DEPTH || remainingNodes[0] <= 0) return false
        remainingNodes[0]--
        if (!node.isVisibleToUser) return false
        val viewId = node.viewIdResourceName?.lowercase().orEmpty()
        val text = "${node.text ?: ""} ${node.contentDescription ?: ""}".trim().lowercase()
        val labelMatch = labels.any { label ->
            text == label || text.contains(label) ||
                    viewId.contains(label.replace(' ', '_'))
        }
        if (labelMatch) {
            var candidate: AccessibilityNodeInfo? = node
            repeat(MAX_HOME_PARENT_CLICKS) {
                val current = candidate ?: return@repeat
                if (current.isEnabled && current.isClickable &&
                    current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                ) return true
                candidate = current.parent
            }
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (clickHomeTabNode(child, labels, depth + 1, remainingNodes)) return true
        }
        return false
    }

    private fun recheckProtectedSurfaceAfterNavigation(packageName: String, retriesRemaining: Int = 1) {
        val root = runCatching { rootInActiveWindow }.getOrNull()
        if (root == null) {
            if (retriesRemaining > 0) {
                mainHandler.postDelayed(
                    { recheckProtectedSurfaceAfterNavigation(packageName, retriesRemaining - 1) },
                    HOME_NAVIGATION_RECHECK_MS
                )
            } else {
                Log.w(TAG, "app_home_navigation_root_unavailable_fallback package=$packageName")
                if (packageName == YOUTUBE_PACKAGE) {
                    if (!launchAppHomeActivity(packageName)) {
                        Log.e(TAG, "youtube_app_home_unavailable_overlay_remains_dismissed")
                        finishOverlayExitNavigation("youtube_root_unavailable")
                    }
                } else {
                    endReelsSession()
                    exitToDeviceHomeScreen()
                    finishOverlayExitNavigation("root_unavailable_fallback")
                }
            }
            return
        }
        val rootPackage = root.packageName?.toString()
        if (rootPackage != packageName) {
            if (retriesRemaining > 0) {
                Log.w(TAG, "app_home_navigation_root_package_mismatch target=$packageName actual=$rootPackage")
                mainHandler.postDelayed(
                    { recheckProtectedSurfaceAfterNavigation(packageName, retriesRemaining - 1) },
                    HOME_NAVIGATION_RECHECK_MS
                )
            } else {
                Log.e(TAG, "app_home_navigation_root_package_mismatch_fallback target=$packageName actual=$rootPackage")
                if (packageName == YOUTUBE_PACKAGE) {
                    if (!launchAppHomeActivity(packageName)) {
                        finishOverlayExitNavigation("youtube_root_package_mismatch")
                    }
                } else {
                    endReelsSession()
                    exitToDeviceHomeScreen()
                    finishOverlayExitNavigation("root_package_mismatch_fallback")
                }
            }
            return
        }
        val probeEvent = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        try {
            probeEvent.packageName = packageName
            val stillOnReels = isShortVideoSurface(probeEvent, packageName)
            val homeTabSelected = containsAnySelectedLabel(root, APP_HOME_TAB_LABELS, depth = 0)
            if (!stillOnReels && homeTabSelected) {
                Log.i(TAG, "app_home_navigation_verified package=$packageName selectedHome=true")
                finishOverlayExitNavigation("home_verified")
                return
            }
            if (!stillOnReels) {
                Log.i(TAG, "app_home_navigation_verified_surface_left package=$packageName selectedHome=$homeTabSelected")
                finishOverlayExitNavigation("protected_surface_left")
                return
            }

            if (retriesRemaining > 0) {
                val retried = clickAppHomeTab(packageName) ||
                        launchAppHomeActivity(packageName) ||
                        performSingleAppHomeBack(packageName)
                Log.w(
                    TAG,
                    "app_home_navigation_unconfirmed package=$packageName stillOnReels=$stillOnReels " +
                            "selectedHome=$homeTabSelected retryActionSucceeded=$retried " +
                            "backAttempted=$appHomeBackAttempted"
                )
                if (retried) {
                    mainHandler.postDelayed(
                        { recheckProtectedSurfaceAfterNavigation(packageName, retriesRemaining - 1) },
                        HOME_NAVIGATION_RECHECK_MS
                    )
                    return
                }
            }

            endReelsSession()
            if (packageName == YOUTUBE_PACKAGE) {
                Log.e(TAG, "youtube_app_home_navigation_unconfirmed_no_launcher_fallback")
                if (!launchAppHomeActivity(packageName)) {
                    finishOverlayExitNavigation("youtube_navigation_unconfirmed")
                }
            } else {
                Log.e(TAG, "app_home_navigation_unconfirmed_fallback_to_device_home package=$packageName")
                if (!exitToDeviceHomeScreen()) {
                    Log.e(TAG, "overlay_exit_failed_after_unconfirmed_app_home package=$packageName")
                }
                finishOverlayExitNavigation("app_home_navigation_fallback")
            }
        } catch (error: RuntimeException) {
            Log.w(TAG, "post_navigation_recheck_failed package=$packageName", error)
            endReelsSession()
            if (packageName == YOUTUBE_PACKAGE) {
                val launched = launchAppHomeActivity(packageName)
                if (!launched) {
                    Log.e(TAG, "youtube_home_fallback_failed_after_navigation_error")
                    finishOverlayExitNavigation("navigation_recheck_error")
                }
            } else {
                if (!exitToDeviceHomeScreen()) {
                    Log.e(TAG, "device_home_fallback_failed_after_navigation_error package=$packageName")
                }
                finishOverlayExitNavigation("navigation_recheck_error")
            }
        } finally {
            probeEvent.recycle()
        }
    }

    private fun removeReelsOverlay(): Boolean {
        val overlay = reelsOverlay
        if (overlay == null) {
            isOverlayShowing = false
            return true
        }
        val windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
        val removed = if (windowManager == null) {
            Result.failure(IllegalStateException("WindowManager unavailable"))
        } else {
            runCatching { windowManager.removeViewImmediate(overlay) }
                .recoverCatching { windowManager.removeView(overlay) }
        }
        if (removed.isSuccess || !runCatching { overlay.isAttachedToWindow }.getOrDefault(true)) {
            reelsOverlay = null
            isOverlayShowing = false
            return true
        } else {
            Log.w(TAG, "blocking_overlay_remove_failed package=${overlayTargetPackage ?: "unknown"}", removed.exceptionOrNull())
            return false
        }
    }

    private fun finishOverlayExitNavigation(reason: String) {
        if (!isOverlayExitInProgress && overlayExitTargetPackage == null) return
        val packageName = overlayExitTargetPackage
        mainHandler.removeCallbacks(overlayExitGuardReset)
        isOverlayExitInProgress = false
        overlayExitTargetPackage = null
        suppressReelsUntil = 0L
        appHomeBackAttempted = false
        Log.i(TAG, "overlay_exit_transition_finished reason=$reason package=$packageName")
    }

    override fun onInterrupt() {
        mainHandler.removeCallbacksAndMessages(null)
        flushTrackedReelsSeconds()
        removeReelsOverlay()
        resetTrackedReelsSession()
        activeShortVideoPackage = null
        overlayTargetPackage = null
        overlayExitTargetPackage = null
        suppressReelsUntil = 0L
        isOverlayShowing = false
        isOverlayExitInProgress = false
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        flushTrackedReelsSeconds()
        removeReelsOverlay()
        resetTrackedReelsSession()
        activeShortVideoPackage = null
        overlayTargetPackage = null
        overlayExitTargetPackage = null
        suppressReelsUntil = 0L
        isOverlayShowing = false
        isOverlayExitInProgress = false
        super.onDestroy()
    }

    private fun blockReelsSurface(packageName: String, reason: String = "usage_limit_exceeded") {
        mainHandler.removeCallbacks(reelsMonitor)
        // Use one consistent blocking surface for Facebook, Instagram, and TikTok.
        // showReelsOverlay checks suppression internally to prevent re-showing.
        Log.i(TAG, "block package=$packageName reason=$reason suppressUntil=$suppressReelsUntil")
        showReelsOverlay(packageName)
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
        private const val TAG = "MindGuardAccess"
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
        private val SHORT_VIDEO_EVIDENCE_PACKAGES = setOf(
            TIKTOK_PACKAGE,
            TIKTOK_PACKAGE_ALT,
            TIKTOK_LITE_PACKAGE,
            INSTAGRAM_PACKAGE,
            INSTAGRAM_LITE_PACKAGE,
            FACEBOOK_PACKAGE,
            FACEBOOK_LITE_PACKAGE
        )

        // Common short-video keywords for label detection
        private val TIKTOK_REELS_LABELS = listOf(
            "reels", "reels_video", "for_you", "for you", "foryou", "following", "لك", "متابعة", "أتابعه", "home", "الرئيسية"
        )
        private val TIKTOK_VIDEO_ACTION_LABELS = listOf("like", "comment", "share", "إعجاب", "أعجبني", "تعليق", "مشاركة")
        private val TIKTOK_NON_REELS_SCREEN_LABELS = listOf(
            "inbox", "profile", "settings", "search", "messages", "الرسائل", "الملف الشخصي", "الإعدادات", "البحث"
        )
        // TikTok's Home tab is its vertical video feed, so it must not be treated as non-Reels.
        private val TIKTOK_NON_REELS_LABELS = listOf(
            "inbox", "profile", "messages", "search", "settings", "explore", "discover", "اكتشف",
            "الرسائل", "الملف الشخصي", "الإعدادات", "البحث"
        )

        private val INSTAGRAM_REELS_LABELS = listOf(
            "reels", "reels_tab", "reel_video", "reel", "clips", "clips_tab", "ريلز", "الريلز", "مقاطع ريلز", "فيديو ريلز", "مقاطع ريلز قصيرة"
        )
        private val INSTAGRAM_NON_REELS_LABELS = listOf("home", "الرئيسية", "الصفحة الرئيسية", "profile", "profile_tab", "الملف الشخصي", "dm", "messages", "الرسائل", "search", "بحث", "explore", "استكشاف", "discover")

        private val FACEBOOK_REELS_LABELS = listOf(
            "reels", "reels_video", "reels_tab", "reel_video_view", "reel", "shorts", "fb_shorts", "short_video", "ريلز", "الريلز", "مقاطع ريلز", "فيديوهات ريلز", "فيديو ريلز", "مقاطع ريلز قصيرة"
        )
        private val FACEBOOK_NON_REELS_LABELS = listOf("home", "الرئيسية", "الصفحة الرئيسية", "profile", "الملف الشخصي", "messages", "الرسائل", "search", "بحث", "messenger", "marketplace", "السوق")
        private val APP_HOME_TAB_LABELS = listOf("home", "الرئيسية", "الصفحة الرئيسية")
        private val TIKTOK_HOME_TAB_LABELS = listOf("home", "الرئيسية", "الصفحة الرئيسية", "for you", "for_you", "لك")
        private val YOUTUBE_NON_REELS_TAB_LABELS = listOf(
            "home", "الرئيسية", "search", "البحث", "subscriptions", "الاشتراكات", "library", "المكتبة", "you"
        )

        private const val DETECTION_GRACE_MS = 1_200L
        private const val REELS_MONITOR_INTERVAL_MS = 250L
        private const val USAGE_STATS_CACHE_MS = 3_000L
        private const val USAGE_STATS_LOOKBACK_MS = 60 * 60 * 1000L
        private const val FOREGROUND_UNKNOWN_GRACE_MS = 3_000L
        private const val FROZEN_HOME_ACTION_COOLDOWN_MS = 300L
        private const val BLOCK_SUPPRESSION_MS = 3_500L
        private const val OVERLAY_EXIT_GUARD_MS = 3_500L
        private const val HOME_NAVIGATION_RECHECK_MS = 450L
        private const val OVERLAY_REMOVAL_SETTLE_MS = 40L
        private const val DETECTION_LOG_INTERVAL_MS = 1_000L
        private const val IMPORTANT_DETECTION_LOG_INTERVAL_MS = 350L
        private const val CONTENT_CHANGE_DEBOUNCE_MS = 20L
        private const val MAX_DETECTION_TREE_NODES = 6_000
        private const val MAX_HOME_TREE_DEPTH = 24
        private const val MAX_HOME_TREE_NODES = 600
        private const val MAX_HOME_PARENT_CLICKS = 4
        private const val ACCESSIBILITY_NOTIFICATION_TIMEOUT_MS = 0L
        private const val MIN_VIEWER_HEIGHT_FRACTION = 0.40f
        private const val MIN_VIEWER_WIDTH_FRACTION = 0.30f
        private const val FULL_SCREEN_MEDIA_HEIGHT_FRACTION = 0.65f
        private const val FULL_SCREEN_MEDIA_WIDTH_FRACTION = 0.45f

        // YouTube Shorts view IDs
        private val YOUTUBE_SHORTS_VIEW_IDS = listOf(
            "reel_watch_fragment_root",
            "reel_recycler",
            "reel_progress_bar",
            "shorts_player"
        )

        // TikTok view IDs (com.zhiliaoapp.musically, com.ss.android.ugc.trill, com.zhiliaoapp.musically.go)
        private val TIKTOK_PLAYER_VIEW_IDS = listOf(
            "video_view",
            "video_container",
            "player_container",
            "aweme_detail",
            "video_root",
            "detail_video_view",
            "player_view"
        )
        private val TIKTOK_FEED_CONTAINER_VIEW_IDS = listOf("recommend_list_view", "feed_view")

        // Instagram Reels view IDs (com.instagram.android & com.instagram.lite)
        private val INSTAGRAM_REELS_VIEW_IDS = listOf(
            "reel_video_view",
            "reels_video_view",
            "clips_video_view",
            "clips_video_container",
            "clips_view_pager",
            "clips_swipe_refresh_layout",
            "reels_fragment_container",
            "reels_root_view",
            "reels_player_view",
            "reels_viewer",
            "clips_viewer",
            "clips_item",
            "clips_action_bar",
            "clips_root_view",
            "clips_video_layout",
            "instagram_reels_tab",
            // New Instagram UI patterns (2024-2025)
            "reels_clips_fragment",
            "reels_container",
            "reels_view_pager",
            "clips_recycler_view",
            "reels_root",
            "reels_scroll_view",
            "reels_tab_layout",
            "reels_media_view",
            "reel_view",
            "clips_view",
            "igtv_video_view",
            "reels_fragment"
        )

        // Facebook Reels view IDs (com.facebook.katana & com.facebook.lite)
        private val FACEBOOK_REELS_VIEW_IDS = listOf(
            "reels_video_view",
            "reels_fragment_root",
            "reels_player",
            "reels_surface_view",
            "reels_viewer",
            "short_video",
            "fb_shorts",
            "reels_tab",
            "reels_unit",
            "reels_feed",
            "reels_viewer_page",
            "watch_reels_tab_container",
            "video_reels_player",
            // New Facebook UI patterns (2024-2025)
            "reels_container",
            "reels_root",
            "reels_pager",
            "reels_recycler_view",
            "reels_scroll_view",
            "reels_media_view",
            "reel_view",
            "reels_fragment",
            "video_player_reels",
            "reels_video_container",
            "fb_reels_root",
            "reels_tab_layout",
            "reels_content_view"
        )
    }
}
