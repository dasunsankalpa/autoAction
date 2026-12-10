package expo.modules.actionrecorder

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import java.security.MessageDigest

private val automationId = Regex("[A-Za-z][A-Za-z0-9_.]*:id/[A-Za-z0-9_]+")
private val widgetClass = Regex("[A-Za-z0-9_.$]+")
private const val MAX_NODES = 600

internal data class Target(val id: String, val widget: String)

internal fun structuralTarget(node: AccessibilityNodeInfo): Target? {
    val id = node.viewIdResourceName ?: return null
    val widget = node.className?.toString() ?: return null
    if (id.length > 180 || widget.length > 180) return null
    if (!automationId.matches(id) || !widgetClass.matches(widget)) return null
    return Target(id, widget)
}

internal class SafeScreen(
    val fingerprint: String, val windowId: Int, private val nodes: List<AccessibilityNodeInfo>,
) : AutoCloseable {
    fun unique(target: Target): AccessibilityNodeInfo? = nodes.filter {
        it.isVisibleToUser && it.isEnabled && structuralTarget(it) == target
    }.singleOrNull()

    override fun close() = nodes.forEach { it.recycle() }
}

internal fun inspectScreen(service: AccessibilityService, target: String): SafeScreen {
    val keyguard = service.getSystemService(KeyguardManager::class.java)
    check(keyguard?.isDeviceLocked != true) { "The phone is locked." }

    val root = service.rootInActiveWindow ?: error("Screen not accessible.")
    val nodes = mutableListOf(root)
    return try {
        val ids = sortedSetOf<String>()
        val bounds = Rect().also(root::getBoundsInScreen)
        var index = 0
        // Traverse nodes up to MAX_NODES — never throw on large screens
        while (index < nodes.size && nodes.size < MAX_NODES) {
            val node = nodes[index++]
            structuralTarget(node)?.let { ids.add("${it.id}|${it.widget}") }
            repeat(node.childCount) { child ->
                if (nodes.size < MAX_NODES) node.getChild(child)?.let(nodes::add)
            }
        }
        val pkg = root.packageName?.toString() ?: target
        val structure = "$pkg:${root.className}:${bounds.width()}x${bounds.height()}\n" + ids.joinToString("\n")
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(structure.toByteArray())
            .joinToString("") { "%02x".format(it) }
        SafeScreen(fingerprint, root.windowId, nodes)
    } catch (error: Exception) {
        nodes.forEach { it.recycle() }
        throw error
    }
}
