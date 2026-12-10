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
import android.widget.Button
import android.widget.LinearLayout

internal const val BING_PACKAGE = "com.microsoft.bing"

private const val CHECK_MS = 180L
private const val SETTLE_MS = 300L
private const val REPLAY_TIMEOUT_MS = 8000L
private const val MAX_STEPS_PER_SECOND = 15
private const val POST_CLICK_WAIT_MS = 3000L

class RecorderService : AccessibilityService() {
    companion object {
        internal var current: RecorderService? = null
            private set
    }

    private data class PendingAction(val step: Step, val settleAt: Long)
    private data class PendingReplay(val step: Step, val settleAt: Long, val deadline: Long)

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
            "paused" -> { nextActionAt += now() - pauseAt; mode = "recording"; message = "Recording resumed." }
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
        pending = PendingAction(Step(action, selector?.id, selector?.widget, screen, screen, delay, x, y), time + SETTLE_MS)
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
                Log.d("Replay", "advance: bingVisible=$bingVisible replayIndex=$replayIndex nextActionAt=$nextActionAt time=$time")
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
        Log.d("Replay", "advanceReplay: index=$replayIndex/${run.steps.size} pendingReplay=${pendingReplay != null} nextActionAt=$nextActionAt time=$time")
        val inFlight = pendingReplay
        if (inFlight != null) {
            when {
                time >= inFlight.settleAt -> {
                    pendingReplay = null
                    replayIndex++
                    Log.d("Replay", "step settled, replayIndex now=$replayIndex")
                    if (replayIndex >= run.steps.size) {
                        finish("Replay finished. $replayIndex actions replayed.")
                    } else {
                        val next = run.steps[replayIndex]
                        val prevWasClick = inFlight.step.action == "click" || inFlight.step.action == "long_click"
                        val minDelay = if (prevWasClick) POST_CLICK_WAIT_MS else 100L
                        nextActionAt = time + next.delay.coerceIn(minDelay, 5000L)
                        Log.d("Replay", "nextActionAt set: delay=${next.delay} minDelay=$minDelay prevWasClick=$prevWasClick")
                        message = "Replaying ${replayIndex + 1} of ${run.steps.size}…"
                        if (pauseRequested) {
                            pauseAt = now(); pauseRequested = false
                            mode = "paused"; message = "Replay paused."
                        }
                    }
                }
                time >= inFlight.deadline -> {
                    Log.d("Replay", "step timed out, skipping")
                    pendingReplay = null
                    replayIndex++
                    if (replayIndex >= run.steps.size) finish("Replay finished.")
                    else message = "Skipped ${replayIndex}, continuing…"
                }
            }
            return
        }
        if (time < nextActionAt) return
        val step = run.steps[replayIndex]
        Log.d("Replay", "dispatching step $replayIndex: action=${step.action} x=${step.x} y=${step.y} id=${step.id}")
        val success = when (step.action) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "click", "long_click" -> replayGesture(step)
            "scroll_down", "scroll_up", "scroll_left", "scroll_right" -> replayScrollGesture(step)
            else -> { replayIndex++; return }
        }
        Log.d("Replay", "dispatch result: success=$success")
        if (success) {
            pendingReplay = PendingReplay(step, time + SETTLE_MS, time + REPLAY_TIMEOUT_MS)
        } else {
            // Failed to dispatch — skip and move on
            replayIndex++
            if (replayIndex >= run.steps.size) finish("Replay finished.")
            else nextActionAt = time + 200L
        }
    }

    private fun replayGesture(step: Step): Boolean {
        if (step.x >= 0 && step.y >= 0) {
            val duration = if (step.action == "long_click") 600L else 120L
            val path = Path().apply { moveTo(step.x.toFloat(), step.y.toFloat()) }
            val stroke = GestureDescription.StrokeDescription(path, 0, duration)
            return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }
        if (step.id != null) {
            val root = rootInActiveWindow ?: return false
            try {
                val node = findNode(root, step.id) ?: return false
                val actionId = if (step.action == "long_click")
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK
                else android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
                return node.performAction(actionId)
            } finally { root.recycle() }
        }
        return false
    }

    private fun findNode(root: android.view.accessibility.AccessibilityNodeInfo, viewId: String): android.view.accessibility.AccessibilityNodeInfo? {
        val results = root.findAccessibilityNodeInfosByViewId(viewId)
        return results?.firstOrNull { it.isVisibleToUser && it.isEnabled }
    }

    private fun replayScrollGesture(step: Step): Boolean {
        // First try: accessibility scroll action on the target node (works reliably in WebViews)
        val nodeId = step.id
        if (nodeId != null) {
            val root = rootInActiveWindow
            if (root != null) {
                try {
                    val node = findNode(root, nodeId)
                    if (node != null) {
                        val actionId = when (step.action) {
                            "scroll_down", "scroll_right" -> android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                            else -> android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                        }
                        if (node.performAction(actionId)) return true
                    }
                } finally { root.recycle() }
            }
        }
        // Fallback: find any scrollable node on screen and scroll it
        val root2 = rootInActiveWindow
        if (root2 != null) {
            try {
                val scrollable = findScrollableNode(root2)
                if (scrollable != null) {
                    val actionId = when (step.action) {
                        "scroll_down", "scroll_right" -> android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        else -> android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    }
                    if (scrollable.performAction(actionId)) return true
                }
            } finally { root2.recycle() }
        }
        // Last resort: coordinate-based swipe gesture
        if (step.x < 0 || step.y < 0) return false
        val metrics = resources.displayMetrics
        val screenH = metrics.heightPixels.toFloat()
        val screenW = metrics.widthPixels.toFloat()
        val cx = step.x.toFloat().coerceIn(50f, screenW - 50f)
        val cy = step.y.toFloat().coerceIn(50f, screenH - 50f)
        val dist = screenH * 0.4f
        val (x1, y1, x2, y2) = when (step.action) {
            "scroll_down"  -> arrayOf(cx, (cy + dist / 2).coerceAtMost(screenH - 50f), cx, (cy - dist / 2).coerceAtLeast(50f))
            "scroll_up"    -> arrayOf(cx, (cy - dist / 2).coerceAtLeast(50f), cx, (cy + dist / 2).coerceAtMost(screenH - 50f))
            "scroll_right" -> arrayOf((cx - dist / 2).coerceAtLeast(50f), cy, (cx + dist / 2).coerceAtMost(screenW - 50f), cy)
            else           -> arrayOf((cx + dist / 2).coerceAtMost(screenW - 50f), cy, (cx - dist / 2).coerceAtLeast(50f), cy)
        }
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 700)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun findScrollableNode(root: android.view.accessibility.AccessibilityNodeInfo): android.view.accessibility.AccessibilityNodeInfo? {
        val queue = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        queue.add(root)
        var checked = 0
        while (queue.isNotEmpty() && checked < 200) {
            val node = queue.removeFirst()
            checked++
            if (node.isScrollable && node.isVisibleToUser) return node
            repeat(node.childCount) { i -> node.getChild(i)?.let { queue.add(it) } }
        }
        return null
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
