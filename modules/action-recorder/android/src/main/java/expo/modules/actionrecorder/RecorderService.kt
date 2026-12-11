package expo.modules.actionrecorder

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast

internal const val BING_PACKAGE = "com.microsoft.bing"

private const val CHECK_MS = 180L
private const val SETTLE_MS = 800L
private const val REPLAY_TIMEOUT_MS = 8000L
private const val SCROLL_BURST_GAP_MS = 140L
private const val POST_CLICK_WAIT_MS = 3000L
private const val CLICK_TARGET_WAIT_MS = 2500L
private const val WEB_VIEW_CLASS = "android.webkit.WebView"
private const val BING_HOME_ACTIVITY = "com.microsoft.sapphire.app.main.MainSapphireActivity"
private const val BING_HOME_SCROLL_VIEW = "$BING_PACKAGE:id/sa_home_scroll_view"
private const val BING_RECOVERY_TIMEOUT_MS = 10_000L

class RecorderService : AccessibilityService() {
    companion object {
        internal var current: RecorderService? = null
            private set
    }

    private class PendingReplay(val step: Step, val deadline: Long) {
        var settleAt: Long? = null
    }
    private data class BingWindow(val id: Int, val activity: String, val openedAt: Long)
    private data class ScrollSource(val window: Int, val node: Int)
    private data class CapturedScroll(val action: String, val distance: Long)
    private enum class ScrollSize(val label: String, val fraction: Float) {
        SHORT("Short", 0.22f), MEDIUM("Medium", 0.42f), LONG("Long", 0.62f),
    }

    private val handler = Handler(Looper.getMainLooper())
    private val store by lazy { RecordingStore(this) }
    private var overlay: LinearLayout? = null
    private var overlayMode: String? = null
    private var manualRecording = false
    private var manualScrollSize = ScrollSize.MEDIUM
    private var manualScrollDown = true
    private var manualScrollCount = 0
    private var touchOverlay: ManualGestureView? = null
    private var manualInFlight: RecordedTouch? = null
    private var stopAfterManual = false
    private val touchTimeout = Runnable { cancelManualTouch("Selection timed out. Tap Click to try again.") }
    private var mode = "idle"
    private var message = "Choose Automatic or Manual recording, then open Bing."
    private var recordingStartedAt = 0L
    private var lastCapture = 0L
    private var scrollBurstUntil = 0L
    private var lastOverlayBackAt = -1L
    private var lastExplicitBackAt = -1L
    private var lastClickAt = -1L
    private var currentBingWindow: BingWindow? = null
    private val bingWindows = mutableListOf<BingWindow>()
    private val scrollPositions = linkedMapOf<ScrollSource, Pair<Int, Int>>()
    private val captured = mutableListOf<Step>()
    private var replay: Recording? = null
    private var replayIndex = 0
    private var nextActionAt = 0L
    private var pendingReplay: PendingReplay? = null
    private var bingRecoveryDeadline: Long? = null
    private var triedBingRecovery = false
    private var clickRetryUntil = 0L
    private var pauseAt = 0L
    private var pauseRequested = false

    private val ticker = object : Runnable {
        override fun run() {
            if (mode == "replaying") guarded { advance() }
            if (current === this@RecorderService) handler.postDelayed(this, CHECK_MS)
        }
    }

    override fun onServiceConnected() {
        if (Build.VERSION.SDK_INT < 31) { disableSelf(); return }
        current = this
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    internal fun state(): Map<String, Any> {
        val elapsed = when {
            mode == "recording" -> now() - recordingStartedAt
            mode == "paused" && replay == null -> pauseAt - recordingStartedAt
            else -> 0L
        }
        return mapOf(
            "connected" to true, "mode" to mode, "message" to message,
            "count" to if (replay != null) replayIndex else captured.size,
            "elapsedMs" to elapsed.toDouble(),
        )
    }

    private fun foregroundPackage(): String? =
        rootInActiveWindow?.let { root ->
            try { root.packageName?.toString() } finally { root.recycle() }
        }

    internal fun isBingForeground(): Boolean = foregroundPackage() == BING_PACKAGE

    internal fun startRecording(manual: Boolean = false) {
        check(mode == "idle") { "Finish the current session first." }
        manualRecording = manual
        manualScrollCount = 0
        recordingStartedAt = now()
        lastCapture = recordingStartedAt
        scrollBurstUntil = 0L
        lastOverlayBackAt = -1L
        lastExplicitBackAt = -1L
        lastClickAt = -1L
        bingWindows.clear()
        scrollPositions.clear()
        mode = "recording"
        message = if (manual) "Open Bing, then use Click, Back, or Scroll." else "Recording Bing gestures. Open Bing to start capturing."
        setBackCapture(!manual)
        showOverlay()
    }

    internal fun startReplay(recording: Recording) {
        check(mode == "idle") { "Finish the current session first." }
        replay = recording
        replayIndex = 0
        clickRetryUntil = 0L
        bingRecoveryDeadline = null
        triedBingRecovery = false
        pauseRequested = false
        nextActionAt = now() + 3000L
        mode = "replaying"
        message = "Opening Bing… replay starts automatically."
        showOverlay()
        if (!openBing()) finish("Bing could not be opened. Check that it is installed.")
    }

    private fun openBing(): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(BING_PACKAGE) ?: return false
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            startActivity(intent)
            true
        } catch (error: RuntimeException) {
            Log.w("Replay", "Could not bring Bing to the foreground.", error)
            false
        }
    }

    internal fun stop() {
        if (manualInFlight != null) {
            stopAfterManual = true
            return
        }
        when (mode) {
            "recording", "unsaved" -> finishRecording("Recording stopped.")
            "paused" -> if (replay == null) finishRecording("Recording stopped.") else finish("Session stopped.")
            "idle" -> Unit
            else -> finish("Session stopped.")
        }
    }

    internal fun cancel() {
        if (mode != "idle") {
            captured.clear()
            finish("Recording cancelled.")
        }
    }

    internal fun pauseToggle() {
        when (mode) {
            "recording" -> {
                if (manualInFlight != null) return
                removeTouchOverlay()
                mode = "paused"
                pauseAt = now()
                message = "Recording paused."
                setBackCapture(false)
            }
            "paused" -> {
                val pausedFor = now() - pauseAt
                if (replay == null) {
                    recordingStartedAt += pausedFor
                    lastCapture += pausedFor
                    scrollBurstUntil = 0L
                    scrollPositions.clear()
                    mode = "recording"
                    message = "Recording resumed."
                    setBackCapture(!manualRecording)
                } else {
                    nextActionAt += pausedFor
                    if (clickRetryUntil > 0) clickRetryUntil += pausedFor
                    mode = "replaying"
                    message = "Replay resumed."
                }
            }
            "replaying" -> {
                if (pendingReplay != null) { pauseRequested = true; message = "Pausing…" }
                else { pauseAt = now(); pauseRequested = false; mode = "paused"; message = "Replay paused." }
            }
        }
        showOverlay()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val activity = event.className?.toString()
            if (activity?.endsWith("Activity") == true) {
                currentBingWindow = if (event.packageName?.toString() == BING_PACKAGE)
                    BingWindow(event.windowId, activity, event.eventTime)
                else null
            }
        }
        if (manualRecording && (mode == "recording" || (mode == "paused" && replay == null))) {
            if (touchOverlay != null && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                event.className?.toString()?.endsWith("Activity") == true &&
                event.packageName?.toString() != BING_PACKAGE
            ) cancelManualTouch("Open Bing to continue recording.")
            return
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            (mode == "recording" || (mode == "paused" && replay == null))
        ) {
            trackBingWindow(event)
            return
        }
        if (event.packageName?.toString() != BING_PACKAGE) return
        if (mode != "recording") return

        try {
            if (event.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED &&
                event.eventType != AccessibilityEvent.TYPE_VIEW_LONG_CLICKED &&
                event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED
            ) return
            val source = event.source
            try {
                val scroll = if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED)
                    scrollAction(event, source) ?: return
                else null
                val action = when (event.eventType) {
                    AccessibilityEvent.TYPE_VIEW_CLICKED -> "click"
                    AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> "long_click"
                    else -> checkNotNull(scroll).action
                }
                val bounds = Rect()
                source?.getBoundsInScreen(bounds)
                val cx = if (!bounds.isEmpty) bounds.centerX() else -1
                val cy = if (!bounds.isEmpty) bounds.centerY() else -1
                val selector = if (source != null) structuralTarget(source) else null
                val label = if (scroll == null && !event.isPassword) {
                    clickLabelFingerprint(source, event.text.firstOrNull().takeIf { selector == null })
                } else null
                enqueue(
                    action, selector, BING_PACKAGE, event.eventTime, cx, cy,
                    clickLabel = label, scrollDistance = scroll?.distance ?: 0L,
                )
            } finally {
                source?.recycle()
            }
        } catch (error: RuntimeException) {
            Log.w("RecorderService", "Could not read a Bing accessibility event.", error)
        }
    }

    private fun trackBingWindow(event: AccessibilityEvent) {
        val activity = event.className?.toString() ?: return
        if (!activity.endsWith("Activity")) return
        if (event.packageName?.toString() != BING_PACKAGE) {
            bingWindows.clear()
            return
        }
        val time = event.eventTime
        val window = BingWindow(event.windowId, activity, time)
        val current = bingWindows.lastOrNull()
        if (current != null && current.id == window.id && current.activity == activity) return

        val earlier = bingWindows.indexOfLast { it.id == window.id && it.activity == activity }
        val returningHome = current != null && current.activity != BING_HOME_ACTIVITY &&
            activity == BING_HOME_ACTIVITY
        if (earlier >= 0 || returningHome) {
            val alreadyRecordedBack = current != null && lastExplicitBackAt >= current.openedAt &&
                time - lastExplicitBackAt in 0L..1500L
            val clickedInCurrentWindow = current != null && lastClickAt >= current.openedAt &&
                time - lastClickAt in 0L..800L
            if (mode == "recording" && !alreadyRecordedBack && !clickedInCurrentWindow &&
                enqueue("back", null, BING_PACKAGE, maxOf(time, lastCapture))
            ) {
                Log.d("RecorderService", "Recorded Back from Bing window return")
            }
            if (earlier >= 0) bingWindows.subList(earlier, bingWindows.size).clear()
            else bingWindows.clear()
        }
        if (bingWindows.size == 16) bingWindows.removeAt(0)
        bingWindows.add(window)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (mode == "recording" && !manualRecording && event.keyCode == KeyEvent.KEYCODE_BACK &&
            event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            (lastOverlayBackAt < 0 || event.eventTime - lastOverlayBackAt !in 0L..250L)
        ) {
            runCatching { recordBack(event.eventTime, fromOverlay = false) }
                .onFailure { Log.w("RecorderService", "Could not record the Android Back event.", it) }
        }
        return false
    }

    private fun setBackCapture(enabled: Boolean) {
        try {
            val info = serviceInfo ?: return
            val flag = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            val flags = if (enabled) info.flags or flag else info.flags and flag.inv()
            if (info.flags == flags) return
            info.flags = flags
            serviceInfo = info
        } catch (error: RuntimeException) {
            Log.w("RecorderService", "Could not update Android Back capture.", error)
        }
    }

    private fun recordBack(time: Long, fromOverlay: Boolean) {
        if (mode != "recording") return
        if (!isBingForeground()) {
            if (fromOverlay) showManualMessage("Open Bing to record Back.")
            return
        }
        if (fromOverlay) {
            if (!performGlobalAction(GLOBAL_ACTION_BACK)) {
                showManualMessage("Android could not perform Back. Try again.")
                return
            }
            lastOverlayBackAt = time
        }
        if (enqueue("back", null, BING_PACKAGE, time)) {
            lastExplicitBackAt = time
            Log.d("RecorderService", "Recorded Back from ${if (fromOverlay) "overlay" else "Android"}")
        }
    }

    private fun bingTouchBounds(useScrollArea: Boolean = false): Rect? {
        val focusedApp = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }
        val root = if (focusedApp != null) focusedApp.root else rootInActiveWindow
        root ?: return null
        return try {
            if (root.packageName?.toString() != BING_PACKAGE) return null
            val bounds = Rect().also(root::getBoundsInScreen).takeUnless { it.isEmpty } ?: return null
            if (!useScrollArea) return bounds
            val web = findWebViewBounds(root, bounds, bounds.centerX(), bounds.centerY())
            swipeBounds(web?.takeIf { it.height() >= bounds.height() / 2 } ?: bounds, bounds)
        } finally {
            root.recycle()
        }
    }

    private fun swipeBounds(scrollArea: Rect, window: Rect): Rect? {
        val metrics = runCatching {
            getSystemService(WindowManager::class.java)?.maximumWindowMetrics
        }.getOrNull()
        val edge = (8 * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val bottomClearance = (32 * resources.displayMetrics.density).toInt()
        val mask = WindowInsets.Type.systemBars() or WindowInsets.Type.systemGestures() or
            WindowInsets.Type.mandatorySystemGestures()
        val insets = metrics?.windowInsets?.getInsetsIgnoringVisibility(mask)
        val usable = Rect(metrics?.bounds ?: window).apply {
            left += (insets?.left ?: 0) + edge
            top += (insets?.top ?: 0) + edge
            right -= (insets?.right ?: 0) + edge
            bottom -= maxOf(insets?.bottom ?: 0, bottomClearance) + edge
        }
        if (usable.isEmpty || !usable.intersect(window)) return null
        return if (usable.intersect(scrollArea)) usable else null
    }

    private fun armManualClick() {
        if (mode != "recording" || !manualRecording || touchOverlay != null || manualInFlight != null) return
        val bounds = bingTouchBounds()
        if (bounds == null) {
            showManualMessage("Open Bing to record this action.")
            return
        }
        val captureView = ManualGestureView(this, { bingTouchBounds() != null }) { touch, time ->
            if (touchOverlay != null) {
                removeTouchOverlay()
                if (mode == "recording") completeManualTouch("click", touch, time)
            }
        }
        val params = WindowManager.LayoutParams(
            bounds.width(), bounds.height(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = bounds.left
            y = bounds.top
            setFitInsetsTypes(0)
        }
        try {
            hideOverlay()
            checkNotNull(getSystemService(WindowManager::class.java)).addView(captureView, params)
            touchOverlay = captureView
            handler.postDelayed(touchTimeout, 15_000L)
            showManualMessage("Tap your target in Bing.")
        } catch (error: RuntimeException) {
            Log.w("RecorderService", "Could not arm manual recording.", error)
            cancelManualTouch("Could not start touch capture. Try again.")
        }
    }

    private fun recordManualScroll() {
        if (mode != "recording" || !manualRecording || touchOverlay != null || manualInFlight != null) return
        val bounds = bingTouchBounds(useScrollArea = true)
        if (bounds == null || bounds.height() < 2) {
            showManualMessage("Open a scrollable page in Bing.")
            return
        }
        val distance = (bounds.height() - 1) * manualScrollSize.fraction
        val half = if (manualScrollDown) distance / 2 else -distance / 2
        val centerX = bounds.exactCenterX()
        val centerY = bounds.exactCenterY()
        val points = listOf(TouchPoint(centerX, centerY + half), TouchPoint(centerX, centerY - half))
        hideOverlay()
        completeManualTouch("manual_scroll", RecordedTouch(points, swipeDuration(distance)), now())
    }

    private fun completeManualTouch(action: String, touch: RecordedTouch?, time: Long) {
        if (touch == null || !canPlayTouch(touch)) {
            cancelManualTouch(if (action == "click") "Click needs one tap in Bing." else "The swipe area is no longer in Bing.")
            return
        }
        manualInFlight = touch
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                if (manualInFlight !== touch) return
                if (enqueue(action, null, BING_PACKAGE, time, touch = touch)) {
                    if (action == "manual_scroll") {
                        manualScrollCount++
                        val pixels = kotlin.math.abs(touch.points.first().y - touch.points.last().y).toInt()
                        showManualMessage("Scroll $manualScrollCount recorded ($pixels px swipe).")
                    }
                    Log.d("RecorderService", "Recorded manual $action with ${touch.points.size} points")
                }
                finishManualTouch()
            }

            override fun onCancelled(gestureDescription: GestureDescription) {
                if (manualInFlight !== touch) return
                showManualMessage("Android cancelled the gesture. Try again.")
                finishManualTouch()
            }
        }
        val accepted = runCatching { dispatchTouch(touch.path(), touch.duration, callback) }
            .onFailure { Log.w("RecorderService", "Manual gesture dispatch failed.", it) }
            .getOrDefault(false)
        if (!accepted) {
            showManualMessage("Android could not execute the gesture. Try again.")
            finishManualTouch()
        }
    }

    private fun finishManualTouch() {
        manualInFlight = null
        if (stopAfterManual) {
            stopAfterManual = false
            stop()
        } else showOverlay()
    }

    private fun cancelManualTouch(reason: String) {
        removeTouchOverlay()
        showManualMessage(reason)
        showOverlay()
    }

    private fun removeTouchOverlay() {
        handler.removeCallbacks(touchTimeout)
        val view = touchOverlay ?: return
        touchOverlay = null
        runCatching { getSystemService(WindowManager::class.java)?.removeViewImmediate(view) }
    }

    private fun showManualMessage(text: String) {
        message = text
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun canPlayTouch(touch: RecordedTouch): Boolean {
        val bounds = bingTouchBounds() ?: return false
        return touch.points.isNotEmpty() && touch.points.all { point ->
            point.x >= bounds.left && point.x < bounds.right && point.y >= bounds.top && point.y < bounds.bottom
        }
    }

    private fun RecordedTouch.path() = Path().apply {
        val first = points.first()
        moveTo(first.x, first.y)
        for (index in 1 until points.size) lineTo(points[index].x, points[index].y)
    }

    private fun scrollAction(event: AccessibilityEvent, source: AccessibilityNodeInfo?): CapturedScroll? {
        if (event.className?.toString() == WEB_VIEW_CLASS &&
            event.scrollX == 0 && event.scrollY == 0 &&
            event.maxScrollX == 0 && event.maxScrollY == 0 &&
            event.scrollDeltaX in -2..0 && event.scrollDeltaY in -2..0
        ) {
            return CapturedScroll("scroll_forward", 0L)
        }
        val key = ScrollSource(event.windowId, source?.hashCode() ?: event.className?.hashCode() ?: 0)
        val previous = scrollPositions.put(key, event.scrollX to event.scrollY)
        if (scrollPositions.size > 64) scrollPositions.remove(scrollPositions.keys.first())
        val x = scrollDelta(event.scrollDeltaX, event.scrollX, previous?.first)
        val y = scrollDelta(event.scrollDeltaY, event.scrollY, previous?.second)
        return when {
            kotlin.math.abs(y.toLong()) >= kotlin.math.abs(x.toLong()) && y > 0 -> CapturedScroll("scroll_down", y.toLong())
            kotlin.math.abs(y.toLong()) >= kotlin.math.abs(x.toLong()) && y < 0 -> CapturedScroll("scroll_up", -y.toLong())
            x > 0 -> CapturedScroll("scroll_right", x.toLong())
            x < 0 -> CapturedScroll("scroll_left", -x.toLong())
            else -> null
        }
    }

    private fun scrollDelta(reported: Int, position: Int, previous: Int?): Int = when {
        reported != -1 && reported != 0 -> reported
        position >= 0 && previous != null && previous >= 0 -> position - previous
        else -> 0
    }

    private fun enqueue(
        action: String, selector: Target?, screen: String, actionTime: Long = now(),
        x: Int = -1, y: Int = -1, touch: RecordedTouch? = null,
        clickLabel: String? = null, scrollDistance: Long = 0L,
    ): Boolean {
        val time = now()
        if (actionTime < recordingStartedAt || actionTime > time) return false
        val orderedTime = maxOf(actionTime, lastCapture)
        val previous = captured.lastOrNull()
        val isScroll = action.startsWith("scroll_")
        if (isScroll && previous != null && action == previous.action &&
            selector?.id == previous.id && orderedTime < scrollBurstUntil
        ) {
            scrollBurstUntil = orderedTime + SCROLL_BURST_GAP_MS
            captured[captured.lastIndex] = previous.copy(scrollDistance = previous.scrollDistance + scrollDistance)
            return false
        }
        val delay = orderedTime - lastCapture
        val directionKnown = if (isScroll) action != "scroll_forward" else null
        captured.add(Step(action, selector?.id, selector?.widget, screen, screen, delay, x, y, directionKnown, touch, clickLabel, scrollDistance))
        scrollBurstUntil = if (isScroll) orderedTime + SCROLL_BURST_GAP_MS else 0L
        lastCapture = orderedTime
        if (action == "click" || action == "long_click") lastClickAt = actionTime
        message = "Recorded ${captured.size} actions."
        return true
    }

    private fun advance() {
        val time = now()
        val foreground = foregroundPackage()
        val attempt = pendingReplay
        val recoveryDeadline = bingRecoveryDeadline
        if (recoveryDeadline != null) {
            when {
                foreground == BING_PACKAGE -> {
                    bingRecoveryDeadline = null
                    attempt?.settleAt = time + SETTLE_MS
                    Log.d("Replay", "Bing returned to the foreground after Back.")
                }
                time >= recoveryDeadline -> failReplayStep("Bing did not reopen after Back.")
            }
            return
        }
        val completedBack = attempt?.takeIf { it.step.action == "back" && it.settleAt != null }
        if (foreground == packageName && completedBack != null) {
            if (triedBingRecovery) {
                failReplayStep("Back left Bing again during this replay.")
                return
            }
            triedBingRecovery = true
            bingRecoveryDeadline = time + BING_RECOVERY_TIMEOUT_MS
            message = "Bringing Bing back to continue replay."
            Log.d("Replay", "Back returned to Recorder. Reopening Bing once.")
            if (!openBing()) failReplayStep("Bing could not be reopened after Back.")
            return
        }
        if (foreground == null && completedBack != null && time < completedBack.deadline) return
        if (attempt == null && foreground != BING_PACKAGE) {
            if (time >= nextActionAt + 20_000L) {
                finish("Replay stopped because Bing was no longer in front.")
            } else {
                message = "Waiting for Bing."
            }
            return
        }
        advanceReplay(time)
        if (pendingReplay?.let { it.settleAt == null } != true) showOverlay()
    }

    private fun advanceReplay(time: Long) {
        val run = checkNotNull(replay)
        val inFlight = pendingReplay
        if (inFlight != null) {
            val settleAt = inFlight.settleAt
            if (settleAt == null) {
                if (time >= inFlight.deadline) failReplayStep("Android did not report a gesture result.")
                return
            }
            if (time < settleAt) return

            pendingReplay = null
            replayIndex++
            if (replayIndex >= run.steps.size) {
                finish("Replay finished. $replayIndex actions replayed.")
                return
            }
            val previousAction = inFlight.step.action
            val minDelay = if (previousAction == "click" || previousAction == "long_click")
                POST_CLICK_WAIT_MS else 100L
            nextActionAt = time + run.steps[replayIndex].delay.coerceIn(minDelay, 5000L)
            message = "Replaying ${replayIndex + 1} of ${run.steps.size}."
            if (pauseRequested) {
                pauseAt = now()
                pauseRequested = false
                mode = "paused"
                message = "Replay paused."
            }
            return
        }
        if (time < nextActionAt) return
        val step = run.steps[replayIndex]
        val attempt = PendingReplay(step, time + maxOf(REPLAY_TIMEOUT_MS, (step.touch?.duration ?: 0L) + 1000L))
        pendingReplay = attempt
        Log.d("Replay", "Step ${replayIndex + 1}: ${step.action}, view=${step.id}")
        val touch = step.touch
        val accepted = if (touch != null) {
            canPlayTouch(touch) && dispatchReplayGesture(attempt, touch.path(), touch.duration)
        } else when (step.action) {
            "back" -> {
                if (isBingHomeForBack()) {
                    Log.d("Replay", "Stayed on Bing home for a Back step.")
                    attempt.settleAt = now() + SETTLE_MS
                    true
                } else performGlobalAction(GLOBAL_ACTION_BACK).also {
                    if (it) attempt.settleAt = now() + SETTLE_MS
                }
            }
            "click", "long_click" -> replayGesture(attempt)
            "scroll_down", "scroll_up", "scroll_left", "scroll_right", "scroll_forward" ->
                replayScrollGesture(attempt)
            else -> false
        }
        if (!accepted) {
            if (step.isAutomaticClick()) retryAutomaticClick(time)
            else failReplayStep("No usable Bing target or Android rejected the action.")
        }
    }

    private fun isBingHomeForBack(): Boolean {
        val currentWindows = windows
        try {
            if (currentWindows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) return false
        } finally {
            currentWindows.forEach(AccessibilityWindowInfo::recycle)
        }
        val root = rootInActiveWindow ?: return false
        return try {
            if (root.packageName?.toString() != BING_PACKAGE) return false
            val observed = currentBingWindow
            if (observed != null && observed.id == root.windowId && observed.activity != BING_HOME_ACTIVITY) {
                return false
            }
            val homeViews = root.findAccessibilityNodeInfosByViewId(BING_HOME_SCROLL_VIEW)
            try {
                homeViews.any { it.isVisibleToUser }
            } finally {
                homeViews.forEach(AccessibilityNodeInfo::recycle)
            }
        } finally {
            root.recycle()
        }
    }

    private fun Step.isAutomaticClick() = touch == null && (action == "click" || action == "long_click")

    private fun retryAutomaticClick(time: Long) {
        pendingReplay = null
        if (clickRetryUntil == 0L) clickRetryUntil = time + CLICK_TARGET_WAIT_MS
        if (time < clickRetryUntil) {
            nextActionAt = time + 250L
            message = "Waiting for the Bing item at step ${replayIndex + 1}."
        } else {
            failReplayStep("The recorded Bing item could not be clicked on the current screen.")
        }
    }

    private fun failReplayStep(reason: String) {
        val detail = "Replay stopped at step ${replayIndex + 1}. $reason"
        Log.w("Replay", detail)
        finish(detail)
    }

    private fun replayGesture(attempt: PendingReplay): Boolean {
        val step = attempt.step
        val window = bingTouchBounds() ?: return false
        var x = step.x
        var y = step.y
        if (step.id != null || step.clickLabel != null) {
            inspectScreen(this, BING_PACKAGE).use { screen ->
                val node = screen.clickTarget(step) ?: return false
                val actionId = if (step.action == "long_click")
                    AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
                if (node.performAction(actionId)) {
                    clickRetryUntil = 0L
                    attempt.settleAt = now() + SETTLE_MS
                    Log.d("Replay", "Bing accepted click on the current node for step ${replayIndex + 1}")
                    return true
                }
                val bounds = Rect().also(node::getBoundsInScreen)
                if (bounds.isEmpty || !bounds.intersect(window)) return false
                x = bounds.centerX()
                y = bounds.centerY()
            }
        }
        if (!window.contains(x, y)) return false
        val duration = if (step.action == "long_click") 600L else 120L
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatchReplayGesture(attempt, path, duration)
    }

    private fun replayScrollGesture(attempt: PendingReplay): Boolean {
        val step = attempt.step
        val root = rootInActiveWindow ?: return false
        val rootBounds = Rect()
        val webTarget = step.widget == WEB_VIEW_CLASS || step.id == "$BING_PACKAGE:id/edge_web_view"
        var webBounds: Rect? = null
        val scrollArea = try {
            if (root.packageName?.toString() != BING_PACKAGE) return false
            root.getBoundsInScreen(rootBounds)
            if (webTarget || step.id == null || step.action == "scroll_forward") {
                webBounds = findWebViewBounds(root, rootBounds, step.x, step.y)
            }
            val matching = step.id?.let { root.findAccessibilityNodeInfosByViewId(it) }.orEmpty()
            val targetBounds = try {
                matching.asSequence().filter { it.isVisibleToUser }.map { node ->
                    Rect().also(node::getBoundsInScreen)
                }.firstOrNull { !it.isEmpty && it.intersect(rootBounds) }
            } finally {
                matching.forEach(AccessibilityNodeInfo::recycle)
            }
            targetBounds ?: webBounds ?: rootBounds
        } finally {
            root.recycle()
        }
        val bounds = swipeBounds(scrollArea, rootBounds) ?: return false
        if (bounds.width() < 2 || bounds.height() < 2) return false

        // Older recordings saved the WebView's placeholder delta as scroll_up.
        val legacyWebScroll = step.scrollDirectionKnown == null && step.action == "scroll_up" &&
            (webTarget || (step.id == null && webBounds != null))
        val horizontal = step.action == "scroll_left" || step.action == "scroll_right"
        val forward = legacyWebScroll || step.action == "scroll_forward" ||
            step.action == "scroll_down" || step.action == "scroll_right"
        val min = (if (horizontal) bounds.left else bounds.top).toFloat()
        val max = (if (horizontal) bounds.right else bounds.bottom).toFloat() - 1f
        val measured = step.scrollDistance > 0L
        val distance = if (measured) step.scrollDistance.toFloat().coerceAtMost((max - min) * 0.75f)
            else (max - min) * 0.46f
        val halfDistance = distance / 2f
        val savedAnchor = (if (horizontal) step.x else step.y).toFloat()
        val anchor = (savedAnchor.takeIf { it in min..max } ?: (min + max) / 2f)
            .coerceIn(min + halfDistance, max - halfDistance)
        val start = anchor + if (forward) halfDistance else -halfDistance
        val end = anchor + if (forward) -halfDistance else halfDistance
        val crossAxis = if (horizontal) {
            step.y.takeIf { it in bounds.top until bounds.bottom } ?: bounds.centerY()
        } else {
            step.x.takeIf { it in bounds.left until bounds.right } ?: bounds.centerX()
        }.toFloat()
        val path = Path().apply {
            if (horizontal) {
                moveTo(start, crossAxis)
                lineTo(end, crossAxis)
            } else {
                moveTo(crossAxis, start)
                lineTo(crossAxis, end)
            }
        }
        Log.d("Replay", "Swipe ${step.action} from $start to $end at $crossAxis in $bounds (axis=${if (horizontal) "x" else "y"})")
        return dispatchReplayGesture(attempt, path, if (measured) swipeDuration(distance) else 450L)
    }

    private fun swipeDuration(distance: Float): Long =
        (distance * 1.4f).toLong().coerceIn(360L, 1400L)

    private fun findWebViewBounds(root: AccessibilityNodeInfo, window: Rect, x: Int, y: Int): Rect? {
        val nodes = mutableListOf(root)
        var largest: Rect? = null
        try {
            var index = 0
            while (index < nodes.size) {
                val node = nodes[index++]
                if (node.className?.toString() == WEB_VIEW_CLASS && node.isVisibleToUser) {
                    val bounds = Rect().also(node::getBoundsInScreen)
                    if (!bounds.isEmpty && bounds.intersect(window)) {
                        if (bounds.contains(x, y)) return bounds
                        val previous = largest
                        if (previous == null || bounds.width() * bounds.height() > previous.width() * previous.height()) {
                            largest = bounds
                        }
                    }
                }
                val remaining = (128 - nodes.size).coerceAtLeast(0)
                repeat(minOf(node.childCount, remaining)) { child -> node.getChild(child)?.let(nodes::add) }
            }
            return largest
        } finally {
            for (index in 1 until nodes.size) nodes[index].recycle()
        }
    }

    private fun dispatchReplayGesture(attempt: PendingReplay, path: Path, duration: Long): Boolean {
        hideOverlay()
        return dispatchTouch(path, duration, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                if (pendingReplay !== attempt) return
                clickRetryUntil = 0L
                Log.d("Replay", "Android completed gesture for step ${replayIndex + 1}")
                attempt.settleAt = now() + SETTLE_MS
            }

            override fun onCancelled(gestureDescription: GestureDescription) {
                if (pendingReplay !== attempt) return
                if (attempt.step.isAutomaticClick()) retryAutomaticClick(now())
                else failReplayStep("Android cancelled the gesture.")
            }
        })
    }

    private fun dispatchTouch(path: Path, duration: Long, callback: GestureResultCallback): Boolean {
        val length = duration.coerceIn(1L, GestureDescription.getMaxGestureDuration())
        val stroke = GestureDescription.StrokeDescription(path, 0, length)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, callback, handler)
    }

    private fun finishRecording(reason: String) {
        removeTouchOverlay()
        setBackCapture(false)
        if (captured.isEmpty()) { finish("$reason No actions captured."); return }
        try {
            store.save(BING_PACKAGE, captured.toList())
            val count = captured.size
            captured.clear()
            finish("$reason Saved $count actions.")
        } catch (_: Exception) {
            mode = "unsaved"
            hideOverlay()
            message = "$reason Could not save. Free storage and retry."
        }
    }

    private fun finish(reason: String) {
        removeTouchOverlay()
        manualInFlight = null
        stopAfterManual = false
        setBackCapture(false)
        mode = "idle"; pendingReplay = null; replay = null
        bingRecoveryDeadline = null
        captured.clear(); message = reason; hideOverlay()
    }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            val reason = if (error is IllegalStateException || error is IllegalArgumentException)
                error.message ?: "An error occurred."
            else "An unexpected error occurred."
            if (mode == "recording") finishRecording("Recording stopped. $reason")
            else finish("Session stopped. $reason")
        }
    }

    private fun showOverlay() {
        if (overlayMode == mode) return
        hideOverlay()
        val ctx = this
        val manualControls = mode == "recording" && manualRecording
        val pill = LinearLayout(ctx).apply {
            orientation = if (manualControls) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(24, 12, 24, 12)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xF0_0F2820.toInt()); cornerRadius = 80f
            }
        }
        var row = pill
        fun addRow() {
            row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            pill.addView(row)
        }
        fun chip(label: String, color: Int, action: () -> Unit) {
            val btn = Button(ctx).apply {
                text = label; isAllCaps = false; textSize = 12f
                setTextColor(0xFF_FFFFFF.toInt())
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(color); cornerRadius = 40f
                }
                setPadding(18, 8, 18, 8); minimumWidth = 0; minimumHeight = 0
                setOnClickListener { action() }
            }
            row.addView(btn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(4, 0, 4, 0) })
        }
        when (mode) {
            "recording" -> {
                if (manualControls) {
                    addRow()
                    chip("Click", 0xFF_195847.toInt(), ::armManualClick)
                }
                chip("Back", 0xFF_195847.toInt()) { recordBack(now(), fromOverlay = true) }
                if (manualControls) {
                    chip(if (manualScrollCount == 0) "Scroll" else "Scroll ($manualScrollCount)",
                        0xFF_195847.toInt(), ::recordManualScroll)
                    addRow()
                    chip("Distance: ${manualScrollSize.label}", 0xFF_195847.toInt()) {
                        val sizes = ScrollSize.entries
                        manualScrollSize = sizes[(manualScrollSize.ordinal + 1) % sizes.size]
                        overlayMode = null
                        showOverlay()
                    }
                    chip(if (manualScrollDown) "Down" else "Up", 0xFF_195847.toInt()) {
                        manualScrollDown = !manualScrollDown
                        overlayMode = null
                        showOverlay()
                    }
                    addRow()
                }
                chip("⏸ Pause", 0xFF_195847.toInt(), ::pauseToggle)
                chip("⏹ Stop", 0xFF_7a3010.toInt(), ::stop)
                chip("✕", 0xFF_5a1a1a.toInt(), ::cancel)
            }
            "paused" -> {
                chip("▶ Resume", 0xFF_195847.toInt(), ::pauseToggle)
                chip("⏹ Stop", 0xFF_7a3010.toInt(), ::stop)
                chip("✕", 0xFF_5a1a1a.toInt(), ::cancel)
            }
            "replaying" -> {
                chip("⏸", 0xFF_195847.toInt(), ::pauseToggle)
                chip("⏹", 0xFF_7a3010.toInt(), ::stop)
            }
            // idle/unsaved — no overlay
            else -> return
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = 120 }
        try {
            checkNotNull(getSystemService(WindowManager::class.java)).addView(pill, params)
            overlay = pill
            overlayMode = mode
        } catch (error: RuntimeException) {
            Log.w("RecorderService", "Could not show the session controls.", error)
        }
    }

    private fun hideOverlay() {
        overlay?.let { runCatching { getSystemService(WindowManager::class.java)?.removeViewImmediate(it) } }
        overlay = null; overlayMode = null
    }

    override fun onInterrupt() { Log.d("RecorderService", "onInterrupt: mode=$mode") }

    override fun onDestroy() {
        Log.d("RecorderService", "onDestroy: mode=$mode captured=${captured.size}")
        if (mode == "recording" || (mode == "paused" && replay == null)) finishRecording("Service disconnected.")
        else if (mode != "idle" && mode != "unsaved") finish("Service disconnected.")
        handler.removeCallbacks(ticker)
        hideOverlay()
        if (current === this) current = null
        super.onDestroy()
    }

    private fun now() = SystemClock.uptimeMillis()
}
