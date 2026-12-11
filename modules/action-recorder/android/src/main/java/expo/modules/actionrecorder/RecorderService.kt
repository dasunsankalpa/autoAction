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
private const val WEB_VIEW_CLASS = "android.webkit.WebView"
private const val BING_HOME_ACTIVITY = "com.microsoft.sapphire.app.main.MainSapphireActivity"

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

    private val handler = Handler(Looper.getMainLooper())
    private val store by lazy { RecordingStore(this) }
    private var overlay: LinearLayout? = null
    private var overlayMode: String? = null
    private var manualRecording = false
    private var touchOverlay: ManualGestureView? = null
    private var manualInFlight: RecordedTouch? = null
    private var stopAfterManual = false
    private val touchTimeout = Runnable { cancelManualTouch("Selection timed out. Tap Click or Scroll to try again.") }
    private var mode = "idle"
    private var message = "Choose Automatic or Manual recording, then open Bing."
    private var recordingStartedAt = 0L
    private var lastCapture = 0L
    private var scrollBurstUntil = 0L
    private var lastOverlayBackAt = -1L
    private var lastExplicitBackAt = -1L
    private var lastClickAt = -1L
    private val bingWindows = mutableListOf<BingWindow>()
    private val scrollPositions = linkedMapOf<ScrollSource, Pair<Int, Int>>()
    private val captured = mutableListOf<Step>()
    private var replay: Recording? = null
    private var replayIndex = 0
    private var nextActionAt = 0L
    private var pendingReplay: PendingReplay? = null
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

    internal fun isBingForeground(): Boolean =
        rootInActiveWindow?.let { root ->
            try { root.packageName?.toString() == BING_PACKAGE } finally { root.recycle() }
        } ?: false

    internal fun startRecording(manual: Boolean = false) {
        check(mode == "idle") { "Finish the current session first." }
        manualRecording = manual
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
        pauseRequested = false
        nextActionAt = now() + 3000L
        mode = "replaying"
        message = "Opening Bing… replay starts automatically."
        showOverlay()
        // Launch Bing automatically
        val intent = packageManager.getLaunchIntentForPackage(BING_PACKAGE)
        if (intent != null) {
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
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
                val action = when (event.eventType) {
                    AccessibilityEvent.TYPE_VIEW_CLICKED -> "click"
                    AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> "long_click"
                    else -> scrollAction(event, source) ?: return
                }
                val bounds = Rect()
                source?.getBoundsInScreen(bounds)
                val cx = if (!bounds.isEmpty) bounds.centerX() else -1
                val cy = if (!bounds.isEmpty) bounds.centerY() else -1
                val selector = if (source != null) structuralTarget(source) else null
                val screenInfo = rootInActiveWindow?.let { root ->
                    try { root.packageName?.toString() ?: BING_PACKAGE } finally { root.recycle() }
                } ?: BING_PACKAGE
                enqueue(action, selector, screenInfo, event.eventTime, cx, cy)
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

    private fun bingTouchBounds(): Rect? {
        val focusedApp = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }
        val root = if (focusedApp != null) focusedApp.root else rootInActiveWindow
        root ?: return null
        return try {
            if (root.packageName?.toString() != BING_PACKAGE) null
            else Rect().also(root::getBoundsInScreen).takeUnless { it.isEmpty }
        } finally {
            root.recycle()
        }
    }

    private fun armManualTouch(action: String) {
        if (mode != "recording" || !manualRecording || touchOverlay != null || manualInFlight != null) return
        val bounds = bingTouchBounds()
        if (bounds == null) {
            showManualMessage("Open Bing to record this action.")
            return
        }
        val scroll = action == "manual_scroll"
        val captureView = ManualGestureView(this, scroll, { bingTouchBounds() != null }) { touch, time ->
            if (touchOverlay != null) {
                removeTouchOverlay()
                if (mode == "recording") completeManualTouch(action, touch, time)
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
            showManualMessage(if (scroll) "Swipe in Bing to record the scroll." else "Tap your target in Bing.")
        } catch (error: RuntimeException) {
            Log.w("RecorderService", "Could not arm manual recording.", error)
            cancelManualTouch("Could not start touch capture. Try again.")
        }
    }

    private fun completeManualTouch(action: String, touch: RecordedTouch?, time: Long) {
        if (touch == null || !canPlayTouch(touch)) {
            cancelManualTouch(if (action == "click") "Click needs one tap in Bing." else "Scroll needs one swipe in Bing.")
            return
        }
        manualInFlight = touch
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                if (manualInFlight !== touch) return
                if (enqueue(action, null, BING_PACKAGE, time, touch = touch)) {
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

    private fun scrollAction(event: AccessibilityEvent, source: AccessibilityNodeInfo?): String? {
        if (event.className?.toString() == WEB_VIEW_CLASS &&
            event.scrollX == 0 && event.scrollY == 0 &&
            event.maxScrollX == 0 && event.maxScrollY == 0 &&
            event.scrollDeltaX in -2..0 && event.scrollDeltaY in -2..0
        ) {
            return "scroll_forward"
        }
        val key = ScrollSource(event.windowId, source?.hashCode() ?: event.className.hashCode())
        val previous = scrollPositions.put(key, event.scrollX to event.scrollY)
        if (scrollPositions.size > 64) scrollPositions.remove(scrollPositions.keys.first())
        val x = scrollDelta(event.scrollDeltaX, event.scrollX, previous?.first)
        val y = scrollDelta(event.scrollDeltaY, event.scrollY, previous?.second)
        return when {
            kotlin.math.abs(y.toLong()) >= kotlin.math.abs(x.toLong()) && y > 0 -> "scroll_down"
            kotlin.math.abs(y.toLong()) >= kotlin.math.abs(x.toLong()) && y < 0 -> "scroll_up"
            x > 0 -> "scroll_right"
            x < 0 -> "scroll_left"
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
            return false
        }
        val delay = orderedTime - lastCapture
        val directionKnown = if (isScroll) action != "scroll_forward" else null
        captured.add(Step(action, selector?.id, selector?.widget, screen, screen, delay, x, y, directionKnown, touch))
        scrollBurstUntil = if (isScroll) orderedTime + SCROLL_BURST_GAP_MS else 0L
        lastCapture = orderedTime
        if (action == "click" || action == "long_click") lastClickAt = actionTime
        message = "Recorded ${captured.size} actions."
        return true
    }

    private fun advance() {
        val time = now()
        if (pendingReplay == null && !isBingForeground()) {
            if (time >= nextActionAt + 20_000L) {
                finish("Replay stopped because Bing was no longer in front.")
            } else {
                message = "Waiting for Bing."
            }
            return
        }
        advanceReplay(time)
        if (pendingReplay?.let { it.step.touch != null && it.settleAt == null } != true) showOverlay()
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
            hideOverlay()
            canPlayTouch(touch) && dispatchReplayGesture(attempt, touch.path(), touch.duration)
        } else when (step.action) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK).also {
                if (it) attempt.settleAt = now() + SETTLE_MS
            }
            "click", "long_click" -> replayGesture(attempt)
            "scroll_down", "scroll_up", "scroll_left", "scroll_right", "scroll_forward" ->
                replayScrollGesture(attempt)
            else -> false
        }
        if (!accepted) failReplayStep("No usable Bing target or Android rejected the action.")
    }

    private fun failReplayStep(reason: String) {
        val detail = "Replay stopped at step ${replayIndex + 1}. $reason"
        Log.w("Replay", detail)
        finish(detail)
    }

    private fun replayGesture(attempt: PendingReplay): Boolean {
        val step = attempt.step
        if (step.x >= 0 && step.y >= 0) {
            val duration = if (step.action == "long_click") 600L else 120L
            val path = Path().apply { moveTo(step.x.toFloat(), step.y.toFloat()) }
            return dispatchReplayGesture(attempt, path, duration)
        }
        if (step.id != null) {
            val root = rootInActiveWindow ?: return false
            try {
                val node = findNode(root, step.id) ?: return false
                val actionId = if (step.action == "long_click")
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK
                else android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
                return node.performAction(actionId).also {
                    if (it) attempt.settleAt = now() + SETTLE_MS
                }
            } finally { root.recycle() }
        }
        return false
    }

    private fun findNode(root: android.view.accessibility.AccessibilityNodeInfo, viewId: String): android.view.accessibility.AccessibilityNodeInfo? {
        val results = root.findAccessibilityNodeInfosByViewId(viewId)
        return results?.firstOrNull { it.isVisibleToUser && it.isEnabled }
    }

    private fun replayScrollGesture(attempt: PendingReplay): Boolean {
        val step = attempt.step
        val root = rootInActiveWindow ?: return false
        val rootBounds = Rect()
        val webTarget = step.widget == WEB_VIEW_CLASS || step.id == "$BING_PACKAGE:id/edge_web_view"
        var webBounds: Rect? = null
        val bounds = try {
            if (root.packageName?.toString() != BING_PACKAGE) return false
            root.getBoundsInScreen(rootBounds)
            if (webTarget || step.id == null || step.action == "scroll_forward") {
                webBounds = findWebViewBounds(root, rootBounds, step)
            }
            val matching = step.id?.let { root.findAccessibilityNodeInfosByViewId(it) }.orEmpty()
            val targetBounds = try {
                matching.asSequence().filter { it.isVisibleToUser }.map { node ->
                    Rect().also(node::getBoundsInScreen)
                }.firstOrNull { it.intersect(rootBounds) }
            } finally {
                matching.forEach(AccessibilityNodeInfo::recycle)
            }
            targetBounds ?: webBounds ?: rootBounds
        } finally {
            root.recycle()
        }
        if (bounds.width() < 2 || bounds.height() < 2) return false

        // Older recordings saved the WebView's placeholder delta as scroll_up.
        val legacyWebScroll = step.scrollDirectionKnown == null && step.action == "scroll_up" &&
            (webTarget || (step.id == null && webBounds != null))
        val horizontal = step.action == "scroll_left" || step.action == "scroll_right"
        val forward = legacyWebScroll || step.action == "scroll_forward" ||
            step.action == "scroll_down" || step.action == "scroll_right"
        val min = (if (horizontal) bounds.left else bounds.top).toFloat()
        val max = (if (horizontal) bounds.right else bounds.bottom).toFloat() - 1f
        val halfDistance = (max - min) * 0.23f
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
        return dispatchReplayGesture(attempt, path, 450L)
    }

    private fun findWebViewBounds(root: AccessibilityNodeInfo, window: Rect, step: Step): Rect? {
        val nodes = mutableListOf(root)
        var largest: Rect? = null
        try {
            var index = 0
            while (index < nodes.size) {
                val node = nodes[index++]
                if (node.className?.toString() == WEB_VIEW_CLASS && node.isVisibleToUser) {
                    val bounds = Rect().also(node::getBoundsInScreen)
                    if (bounds.intersect(window)) {
                        if (bounds.contains(step.x, step.y)) return bounds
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
        return dispatchTouch(path, duration, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                if (pendingReplay !== attempt) return
                Log.d("Replay", "Android completed gesture for step ${replayIndex + 1}")
                attempt.settleAt = now() + SETTLE_MS
            }

            override fun onCancelled(gestureDescription: GestureDescription) {
                if (pendingReplay === attempt) failReplayStep("Android cancelled the gesture.")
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
                    chip("Click", 0xFF_195847.toInt()) { armManualTouch("click") }
                }
                chip("Back", 0xFF_195847.toInt()) { recordBack(now(), fromOverlay = true) }
                if (manualControls) {
                    chip("Scroll", 0xFF_195847.toInt()) { armManualTouch("manual_scroll") }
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
