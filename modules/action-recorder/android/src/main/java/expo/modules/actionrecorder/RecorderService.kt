package expo.modules.actionrecorder

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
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
import android.widget.Toast

private const val CHECK_MS = 180L
private const val SETTLE_MS = 420L
private const val REPLAY_TIMEOUT_MS = 1800L
private const val ARM_MS = 45_000L
private const val MAX_STEPS_PER_SECOND = 15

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
    private var message = "Choose a test app and approve its screens."
    private var target = ""
    private var approvals = emptySet<String>()
    private var anchor = ""
    private var begin = 0L
    private var armUntil = 0L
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
        if (Build.VERSION.SDK_INT < 31) {
            disableSelf()
            return
        }
        current = this
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    internal fun state() = mapOf(
        "connected" to true, "mode" to mode, "message" to message,
        "count" to if (mode.startsWith("replay") || mode == "paused") replayIndex else captured.size,
    )

    internal fun foregroundPackage(): String? =
        rootInActiveWindow?.let { root -> try { root.packageName?.toString() } finally { root.recycle() } }

    internal fun startRecording(packageName: String) {
        check(mode == "idle") { "Finish the current session first." }
        target = packageName
        // Record all gestures — no screen approval required
        approvals = setOf("*")
        armUntil = now() + ARM_MS
        mode = "arming_record"
        message = "Switch to the app you want to record. Recording starts automatically."
    }

    internal fun cancel() {
        if (mode != "idle") finish("Recording cancelled.")
    }

    private fun pauseRecording() {
        if (mode == "recording") {
            mode = "paused"
            message = "Recording paused."
            pauseAt = now()
        } else if (mode == "paused") {
            nextActionAt += now() - pauseAt
            mode = "recording"
            message = "Recording resumed."
        }
    }

    internal fun startReplay(recording: Recording) {
        arm(recording.target, "arming_replay", "Open the recording’s original test screen to start replay.")
        replay = recording
        replayIndex = 0
        pauseRequested = false
    }

    private fun arm(packageName: String, nextMode: String, instruction: String) {
        check(mode == "idle") { "Finish the current session first." }
        target = packageName
        approvals = store.profiles(packageName)
        armUntil = now() + ARM_MS
        mode = nextMode
        message = instruction
    }

    internal fun stop() {
        when (mode) {
            "recording", "unsaved" ->
                finishRecording(if (pending != null) "Recording stopped before the last action was confirmed." else "Recording stopped.")
            "idle" -> Unit
            else -> finish("Session stopped.")
        }
    }

    internal fun pauseReplay() {
        when (mode) {
            "replaying" -> {
                if (pendingReplay != null) {
                    pauseRequested = true
                    message = "Pausing after the current action."
                } else enterPause()
            }
            "paused" -> {
                nextActionAt += now() - pauseAt
                mode = "replaying"
                message = "Replay resumed."
            }
        }
    }

    private fun enterPause() {
        pauseAt = now()
        pauseRequested = false
        mode = "paused"
        message = "Replay paused."
    }

    private fun approveVisibleScreen() {
        guarded(failSession = false) {
            inspectScreen(this, target).use { screen ->
                store.approve(target, screen.fingerprint)
                approvals = store.profiles(target)
                armUntil = now() + ARM_MS
                message = "Screen approved. Open the next test screen or tap Done."
            }
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            if (mode == "recording" || mode == "replaying" || mode == "paused") {
                guarded { inspectScreen(this, target).use(::verifyScreen) }
            }
            return
        }
        if (mode != "recording" || event.packageName?.toString() != target) return
        val initialAction = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> "click"
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> "long_click"
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> scrollAction(event) ?: return
            else -> return
        }
        guarded {
            inspectScreen(this, target).use { screen ->
                if (!approvals.contains("*")) check(screen.fingerprint in approvals) { "An unexpected screen appeared." }
                if (screen.windowId != event.windowId) return@use
                if (!approvals.contains("*") && screen.fingerprint != anchor) return@use
                val source = event.source ?: return@use
                try {
                    if (source.packageName?.toString() != target || source.windowId != screen.windowId) return@use
                    if (source.isEditable || source.isPassword) error("A sensitive input control was detected.")
                    val selector = structuralTarget(source) ?: return@use
                    val node = screen.unique(selector) ?: return@use
                    if (actionId(node, initialAction) == null) return@use
                    enqueue(initialAction, selector, screen.fingerprint, event.eventTime)
                } finally {
                    source.recycle()
                }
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

    private fun actionId(node: AccessibilityNodeInfo, action: String): Int? {
        val ids = when (action) {
            "click" -> listOf(AccessibilityNodeInfo.ACTION_CLICK)
            "long_click" -> listOf(AccessibilityNodeInfo.ACTION_LONG_CLICK)
            "scroll_up" -> listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id,
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            "scroll_down" -> listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id,
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            "scroll_left" -> listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id)
            "scroll_right" -> listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id)
            else -> emptyList()
        }
        return ids.firstOrNull { id -> node.actionList.any { it.id == id } }
    }

    private fun back() = guarded {
        if (mode != "recording") return@guarded
        inspectScreen(this, target).use { screen ->
            check(screen.fingerprint == anchor && screen.fingerprint in approvals) { "The test screen changed." }
            if (!enqueue("back", null, anchor)) return@use
            if (!performGlobalAction(GLOBAL_ACTION_BACK)) {
                pending = null
                error("Android could not perform Back.")
            }
        }
    }

    private fun enqueue(action: String, selector: Target?, screen: String, actionTime: Long = now()): Boolean {
        val time = now()
        if (actionTime < lastCapture || actionTime > time) return false
        val previous = pending
        if (previous != null) {
            if (action.startsWith("scroll_") && action == previous.step.action && selector?.id == previous.step.id) {
                // Native fling can produce a burst of reports for one scrolling action.
                pending = previous.copy(settleAt = time + SETTLE_MS)
                return false
            }
            error("Actions overlapped. Pause briefly between actions when recording.")
        }
        if (captured.size >= MAX_STEPS || time - begin > MAX_SESSION_MS) error("Recording limit reached.")
        if (captured.isNotEmpty() && actionTime - lastCapture < 1000 / MAX_STEPS_PER_SECOND) return false
        val delay = actionTime - lastCapture
        pending = PendingAction(Step(action, selector?.id, selector?.widget, screen, screen, delay), time + SETTLE_MS)
        lastCapture = actionTime
        message = "Confirming the action…"
        return true
    }

    private fun advance() {
        val time = now()
        if (mode == "arming_record") {
            if (time >= armUntil) {
                finish("Timed out. Open the app you want to record and try again.")
                return
            }
            val pkg = rootInActiveWindow?.let { root ->
                try { root.packageName?.toString() } finally { root.recycle() }
            }
            if (pkg != null && pkg != packageName && isRecordable(pkg)) {
                target = pkg
            }
            anchor = ""
            begin = time
            lastCapture = time
            mode = "recording"
            message = "Recording all gestures on $target."
            showOverlay()
            return
        }
        if (mode == "approving" || mode.startsWith("arming")) {
            if (time >= armUntil) {
                finish("Timed out waiting for the approved test app or screen.")
                return
            }
            val foreground = rootInActiveWindow?.let { root ->
                try { root.packageName?.toString() == target } finally { root.recycle() }
            } ?: false
            if (!foreground) {
                hideOverlay()
                return
            }
            showOverlay()
            if (mode == "approving") return
            val current = runCatching { inspectScreen(this, target).use { it.fingerprint } }.getOrNull() ?: return
            if (current !in approvals) {
                message = "Waiting for a screen you explicitly approved."
                return
            }
            if (mode == "arming_record") {
                anchor = current
                begin = time
                lastCapture = time
                mode = "recording"
                message = "Recording all gestures. Switch to any app."
            } else {
                val run = checkNotNull(replay)
                if (current != run.steps.first().before) {
                    message = "Waiting for the original screen from this recording."
                    return
                }
                begin = time
                nextActionAt = time + run.steps.first().delay
                mode = "replaying"
                message = "Replaying on the approved test screen."
            }
            showOverlay()
            return
        }
        check(time - begin <= MAX_SESSION_MS) { "Session time limit reached." }
        inspectScreen(this, target).use { screen ->
            verifyScreen(screen)
            when (mode) {
                "recording" -> {
                    val action = pending
                    if (action != null && time >= action.settleAt) {
                        captured.add(action.step.copy(after = screen.fingerprint))
                        anchor = screen.fingerprint
                        pending = null
                        message = "Recorded ${captured.size} supported actions."
                    }
                }
                "replaying" -> advanceReplay(screen, time)
            }
        }
        if (mode == "recording" || mode == "replaying" || mode == "paused") showOverlay()
    }

    private fun verifyScreen(screen: SafeScreen) {
        if (approvals.contains("*")) return  // recording all gestures, no screen restriction
        val signature = screen.fingerprint
        check(signature in approvals) { "An unapproved screen appeared." }
        if (mode == "recording") {
            check(pending != null || signature == anchor) { "Navigation occurred without a verifiable action." }
        } else {
            val step = checkNotNull(replay).steps[replayIndex]
            val allowed = signature == step.before ||
                (mode == "replaying" && pendingReplay != null && signature == step.after)
            check(allowed) { "The screen no longer matches the recording." }
        }
    }

    private fun advanceReplay(screen: SafeScreen, time: Long) {
        val run = checkNotNull(replay)
        val inFlight = pendingReplay
        if (inFlight != null) {
            val signature = screen.fingerprint
            if (signature == inFlight.step.after && time >= inFlight.settleAt) {
                pendingReplay = null
                replayIndex++
                if (replayIndex == run.steps.size) {
                    finish("Replay finished. $replayIndex actions verified.")
                } else {
                    val previous = run.steps[replayIndex - 1]
                    val next = run.steps[replayIndex]
                    check(next.before == signature) { "The next recorded screen does not match." }
                    nextActionAt = maxOf(time, inFlight.settleAt - SETTLE_MS + next.delay)
                    if (pauseRequested) enterPause()
                    else message = "Replaying $replayIndex of ${run.steps.size} actions."
                }
            } else {
                check(time < inFlight.deadline) { "The expected screen did not appear." }
            }
            return
        }
        val step = run.steps[replayIndex]
        if (time < nextActionAt) return
        val success = if (step.action == "back") {
            performGlobalAction(GLOBAL_ACTION_BACK)
        } else {
            val selector = Target(checkNotNull(step.id), checkNotNull(step.widget))
            val node = screen.unique(selector) ?: error("The recorded control is missing or ambiguous.")
            val action = actionId(node, step.action) ?: error("The recorded control no longer supports this action.")
            node.performAction(action)
        }
        check(success) { "Android rejected the recorded action." }
        pendingReplay = PendingReplay(step, time + SETTLE_MS, time + REPLAY_TIMEOUT_MS)
    }

    private fun finishRecording(reason: String) {
        pending = null
        if (captured.isEmpty()) {
            finish("$reason No verified actions to save.")
            return
        }
        try {
            store.save(target, captured.toList())
            val count = captured.size
            captured.clear()
            finish("$reason Saved $count actions.")
        } catch (_: Exception) {
            mode = "unsaved"
            hideOverlay()
            message = "$reason Could not save. Free storage or delete an old recording, then retry."
        }
    }

    private fun finish(reason: String) {
        mode = "idle"
        pending = null
        pendingReplay = null
        replay = null
        message = reason
        hideOverlay()
    }

    private inline fun guarded(failSession: Boolean = true, block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            val reason = if (error is IllegalStateException || error is IllegalArgumentException) {
                error.message ?: "Verification failed."
            } else "Android could not verify the test screen or access local storage."
            if (!failSession) message = reason
            else if (mode == "recording") finishRecording("Recording stopped. $reason")
            else finish("Session stopped. $reason")
        }
    }

    private fun showOverlay() {
        if (overlayMode == mode) return
        hideOverlay()
        val ctx = this
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
            setBackgroundColor(0xE6_0F2820.toInt())
        }
        fun btn(label: String, color: Int, action: () -> Unit) {
            card.addView(Button(ctx).apply {
                text = label
                isAllCaps = false
                setTextColor(0xFF_FFFFFF.toInt())
                setBackgroundColor(color)
                setPadding(24, 16, 24, 16)
                setOnClickListener { action() }
            })
        }
        when (mode) {
            "recording" -> {
                btn("Pause", 0xFF_195847.toInt(), ::pauseRecording)
                btn("Stop & Save", 0xFF_7a3010.toInt(), ::stop)
                btn("Cancel", 0xFF_5a1a1a.toInt(), ::cancel)
            }
            "paused" -> {
                btn("Resume", 0xFF_195847.toInt(), ::pauseRecording)
                btn("Stop & Save", 0xFF_7a3010.toInt(), ::stop)
                btn("Cancel", 0xFF_5a1a1a.toInt(), ::cancel)
            }
            "replaying" -> {
                btn("Pause", 0xFF_195847.toInt(), ::pauseReplay)
                btn("Stop", 0xFF_7a3010.toInt(), ::stop)
            }
            else -> btn("Cancel", 0xFF_5a1a1a.toInt(), ::cancel)
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM
            bottomMargin = 80
            horizontalMargin = 0.05f  // 5% each side
        }
        val manager = checkNotNull(getSystemService(WindowManager::class.java))
        manager.addView(card, params)
        overlay = card
        overlayMode = mode
    }

    private fun hideOverlay() {
        overlay?.let { runCatching { getSystemService(WindowManager::class.java)?.removeViewImmediate(it) } }
        overlay = null
        overlayMode = null
    }

    // onInterrupt() fires for transient accessibility-feedback interruptions (e.g. TalkBack
    // delivering audio feedback) as well as for real service disconnections.  Only onDestroy()
    // reliably signals an actual disconnection, so we must NOT destroy session state here.
    override fun onInterrupt() {
        Log.d("RecorderService", "onInterrupt: mode=$mode captured=${captured.size} pending=${pending != null}")
    }

    override fun onDestroy() {
        Log.d("RecorderService", "onDestroy: mode=$mode captured=${captured.size}")
        if (mode == "recording") finishRecording("Recording stopped: the accessibility service was disconnected.")
        else if (mode != "idle" && mode != "unsaved") finish("Session stopped: the accessibility service was disconnected.")
        handler.removeCallbacks(ticker)
        hideOverlay()
        if (current === this) current = null
        super.onDestroy()
    }

    private fun isRecordable(pkg: String) = pkg != packageName &&
        pkg !in setOf("com.android.settings", "com.android.systemui",
            "com.android.permissioncontroller", "com.google.android.permissioncontroller",
            "com.android.vending", "com.motorola.launcher3",
            "com.android.launcher3", "com.google.android.apps.nexuslauncher")

    private fun now() = SystemClock.uptimeMillis()
}
