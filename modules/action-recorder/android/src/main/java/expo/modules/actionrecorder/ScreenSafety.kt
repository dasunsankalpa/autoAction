package expo.modules.actionrecorder

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.security.MessageDigest

private val automationId = Regex("[A-Za-z][A-Za-z0-9_.]*:id/[A-Za-z0-9_]+")
private val widgetClass = Regex("[A-Za-z0-9_.$]+")
private val credentialId = Regex("(?i)(password|passcode|credential|pin[_]?pad|otp[_]?input|verification[_]?code|sign[_]?in|log[_]?in)")
private const val MAX_NODES = 450

internal data class Target(val id: String, val widget: String)

internal fun structuralTarget(node: AccessibilityNodeInfo): Target? {
    val id = node.viewIdResourceName ?: return null
    val widget = node.className?.toString() ?: return null
    if (id.length > 180 || widget.length > 180 || !automationId.matches(id) || !widgetClass.matches(widget)) return null
    return Target(id, widget)
}

internal class SafeScreen(
    val fingerprint: String, val windowId: Int, private val nodes: List<AccessibilityNodeInfo>,
) : AutoCloseable {
    fun unique(target: Target): AccessibilityNodeInfo? = nodes.filter {
        it.isVisibleToUser && it.isEnabled && structuralTarget(it) == target
    }.singleOrNull()

    override fun close() {
        nodes.forEach { it.recycle() }
    }
}

internal fun inspectScreen(service: AccessibilityService, target: String): SafeScreen {
    val keyguard = checkNotNull(service.getSystemService(KeyguardManager::class.java))
    check(!keyguard.isDeviceLocked) { "The phone is locked." }
    val windows = service.windows
    val activeWindow: Int
    try {
        check(windows.none {
            it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && Rect().also(it::getBoundsInScreen).height() > 0
        }) { "The Android keyboard is visible." }
        val active = windows.filter { it.isActive || it.isFocused }
        check(active.size == 1 && active[0].type == AccessibilityWindowInfo.TYPE_APPLICATION) {
            "An Android overlay, system screen, or unverified window is active."
        }
        activeWindow = active.single().id
    } finally {
        windows.forEach { it.recycle() }
    }

    val root = service.rootInActiveWindow ?: error("The foreground app does not expose its screen.")
    val nodes = mutableListOf(root)
    try {
        check(root.packageName?.toString() == target && root.windowId == activeWindow) {
            "The approved target app is not in the foreground."
        }
        val ids = sortedSetOf<String>()
        val bounds = Rect().also(root::getBoundsInScreen)
        var index = 0
        while (index < nodes.size) {
            val node = nodes[index++]
            check(node.packageName?.toString() == target) { "The screen contains an embedded, unverified window." }
            check(!node.isPassword && !node.isEditable &&
                node.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }) {
                "A password or editable field is present. This screen is excluded."
            }
            structuralTarget(node)?.let {
                check(!credentialId.containsMatchIn(it.id.substringAfter('/'))) {
                    "A control identifier suggests a credential screen. This screen is excluded."
                }
                ids.add("${it.id}|${it.widget}")
            }
            check(node.childCount <= MAX_NODES - nodes.size) { "The screen is too large to verify safely." }
            repeat(node.childCount) { child ->
                node.getChild(child)?.let(nodes::add) ?: error("Part of the screen could not be verified.")
            }
        }
        check(ids.isNotEmpty()) { "The screen has no stable accessibility IDs." }
        val structure = "${root.className}:${bounds.width()}x${bounds.height()}\n" + ids.joinToString("\n")
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(structure.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return SafeScreen(fingerprint, root.windowId, nodes)
    } catch (error: Exception) {
        nodes.forEach { it.recycle() }
        throw error
    }
}
