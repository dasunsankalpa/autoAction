package expo.modules.actionrecorder

import android.accessibilityservice.AccessibilityService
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
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout

internal const val BING_PACKAGE = "com.microsoft.bing"

private const val CHECK_MS = 180L
private const val SETTLE_MS = 800L
private const val REPLAY_TIMEOUT_MS = 8000L
private const val MAX_STEPS_PER_SECOND = 15
private const val POST_CLICK_WAIT_MS = 3000L
private const val WEB_VIEW_CLASS = "android.webkit.WebView"

class RecorderService : AccessibilityService() {
    companion object {
        internal var current: RecorderService? = null
            private set
    }

    private data class PendingAction(val step: Step, val settleAt: Long)
    private class PendingReplay(val step: Step, val deadline: Long) {
        var settleAt: Long? = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private val store by lazy { RecordingStore(this) }
    private var overlay: LinearLayout? = null
    private var overlayMode: String? = null
    private var mode = "idle"
    private var message = "Tap Start Recording, then open Bing."
    private var begin = 0L
    private var lastCapture = 0L
    private var pending: PendingAction? = null
    private val captured = mutableListOf<Step>()
    private var replay: Recording? = null
    private var replayIndex = 0
    private var nextActionAt = 0L
    private var pendingReplay: PendingReplay? = null
    private var pauseAt = 0L
    private var pauseRequested = false

    private val ticker = object : Runnable {
        override fun run() {
            if (mode != "idle" && mode != "unsaved") guarded { advance() }
            if (current === this@RecorderService) handler.postDelayed(this, CHECK_MS)
        }
    }

    override fun onServiceConnected() {
        if (Build.VERSION.SDK_INT < 31) { disableSelf(); return }
        current = this
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    internal fun state() = mapOf(
        "connected" to true, "mode" to mode, "message" to message,
        "count" to if (mode.startsWith("replay") || mode == "paused") replayIndex else captured.size,
    )

    internal fun isBingForeground(): Boolean =
        rootInActiveWindow?.let { root ->
            try { root.packageName?.toString() == BING_PACKAGE } finally { root.recycle() }
        } ?: false

    internal fun startRecording() {
        check(mode == "idle") { "Finish the current session first." }
        begin = now()
        lastCapture = now()
        mode = "recording"
        message = "Recording Bing gestures. Open Bing to start capturing."
        showOverlay()
    }

    internal fun startReplay(recording: Recording) {
        check(mode == "idle") { "Finish the current session first." }
        replay = recording
        replayIndex = 0
        pauseRequested = false
        begin = now()
        nextActionAt = begin + 3000L  // 3s for Bing to open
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
        when (mode) {
            "recording", "unsaved" -> finishRecording("Recording stopped.")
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
            "recording" -> { mode = "paused"; message = "Recording paused."; pauseAt = now() }
            "paused" -> {
                nextActionAt += now() - pauseAt
                mode = if (replay == null) "recording" else "replaying"
                message = if (replay == null) "Recording resumed." else "Replay resumed."
            }
            "replaying" -> {
                if (pendingReplay != null) { pauseRequested = true; message = "Pausing…" }
                else { pauseAt = now(); pauseRequested = false; mode = "paused"; message = "Replay paused." }
            }
        }
        showOverlay()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.packageName?.toString() != BING_PACKAGE) return
        if (mode != "recording") return

        val action = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> "click"
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> "long_click"
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> scrollAction(event) ?: return
            else -> return
        }
        guarded {
            val source = event.source
            try {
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
        }
    }

    private fun scrollAction(event: AccessibilityEvent): String? {
        if (event.className?.toString() == WEB_VIEW_CLASS &&
            event.scrollX == 0 && event.scrollY == 0 &&
            event.maxScrollX == 0 && event.maxScrollY == 0 &&
            event.scrollDeltaX in -2..0 && event.scrollDeltaY in -2..0
        ) {
            return "scroll_forward"
        }
        val x = event.scrollDeltaX.takeUnless { it == -1 } ?: 0
        val y = event.scrollDeltaY.takeUnless { it == -1 } ?: 0
        return when {
            kotlin.math.abs(y.toLong()) >= kotlin.math.abs(x.toLong()) && y > 0 -> "scroll_down"
            kotlin.math.abs(y.toLong()) >= kotlin.math.abs(x.toLong()) && y < 0 -> "scroll_up"
            x > 0 -> "scroll_right"
            x < 0 -> "scroll_left"
            else -> null
        }
    }

    private fun enqueue(action: String, selector: Target?, screen: String, actionTime: Long = now(), x: Int = -1, y: Int = -1): Boolean {
        val time = now()
        if (actionTime < lastCapture || actionTime > time) return false
        val previous = pending
        if (previous != null) {
            if (action.startsWith("scroll_") && action == previous.step.action && selector?.id == previous.step.id) {
                pending = previous.copy(settleAt = time + SETTLE_MS)
                return false
            }
            return false
        }
        if (captured.size >= MAX_STEPS || time - begin > MAX_SESSION_MS) error("Recording limit reached.")
        if (captured.isNotEmpty() && actionTime - lastCapture < 1000 / MAX_STEPS_PER_SECOND) return false
        val delay = actionTime - lastCapture
        val directionKnown = if (action.startsWith("scroll_")) action != "scroll_forward" else null
        val step = Step(action, selector?.id, selector?.widget, screen, screen, delay, x, y, directionKnown)
        pending = PendingAction(step, time + SETTLE_MS)
        lastCapture = actionTime
        message = "Recorded ${captured.size + 1} actions…"
        return true
    }

    private fun advance() {
        val time = now()
        when (mode) {
            "recording" -> {
                if (time - begin > MAX_SESSION_MS) { finish("Session time limit reached."); return }
                val action = pending
                if (action != null && time >= action.settleAt) {
                    captured.add(action.step)
                    pending = null
                    message = "Recorded ${captured.size} actions."
                }
                showOverlay()
            }
            "replaying" -> {
                val bingVisible = isBingForeground()
                if (!bingVisible) {
                    val waited = time - begin
                    if (waited > 20_000L) {
                        finish("Bing did not open after 20s. Please open Bing manually and try again.")
                    } else {
                        message = "Waiting for Bing… (${(20 - waited / 1000)}s)"
                        showOverlay()
                    }
                    return
                }
                // Bing is visible — run replay
                advanceReplay(time)
                showOverlay()
            }
            "paused" -> showOverlay()
        }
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
        val attempt = PendingReplay(step, time + REPLAY_TIMEOUT_MS)
        pendingReplay = attempt
        Log.d("Replay", "Step ${replayIndex + 1}: ${step.action}, view=${step.id}")
        val accepted = when (step.action) {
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
        val stroke = GestureDescription.StrokeDescription(path, 0, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                if (pendingReplay !== attempt) return
                Log.d("Replay", "Android completed gesture for step ${replayIndex + 1}")
                attempt.settleAt = now() + SETTLE_MS
            }

            override fun onCancelled(gestureDescription: GestureDescription) {
                if (pendingReplay === attempt) failReplayStep("Android cancelled the gesture.")
            }
        }, handler)
    }

    private fun finishRecording(reason: String) {
        pending = null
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
        mode = "idle"; pending = null; pendingReplay = null; replay = null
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
        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(24, 12, 24, 12)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xF0_0F2820.toInt()); cornerRadius = 80f
            }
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
            pill.addView(btn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(4, 0, 4, 0) })
        }
        when (mode) {
            "recording" -> {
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
        checkNotNull(getSystemService(WindowManager::class.java)).addView(pill, params)
        overlay = pill
        overlayMode = mode
    }

    private fun hideOverlay() {
        overlay?.let { runCatching { getSystemService(WindowManager::class.java)?.removeViewImmediate(it) } }
        overlay = null; overlayMode = null
    }

    override fun onInterrupt() { Log.d("RecorderService", "onInterrupt: mode=$mode") }

    override fun onDestroy() {
        Log.d("RecorderService", "onDestroy: mode=$mode captured=${captured.size}")
        if (mode == "recording") finishRecording("Service disconnected.")
        else if (mode != "idle" && mode != "unsaved") finish("Service disconnected.")
        handler.removeCallbacks(ticker)
        hideOverlay()
        if (current === this) current = null
        super.onDestroy()
    }

    private fun now() = SystemClock.uptimeMillis()
}
