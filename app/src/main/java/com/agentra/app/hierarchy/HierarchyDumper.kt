package com.agentra.app.hierarchy

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

/**
 * Walks the AccessibilityNodeInfo tree and produces a structured text dump
 * of the UI hierarchy with normalized center coordinates for accurate tapping.
 */
object HierarchyDumper {

    private const val MAX_DEPTH = 12
    private const val MAX_SIBLINGS = 40
    private const val MAX_TOTAL_NODES = 160

    fun dump(root: AccessibilityNodeInfo?, screenWidth: Int = 1080, screenHeight: Int = 1920): String {
        if (root == null) return "[No accessibility root available]"

        val sb = StringBuilder()
        var nodeCount = 0

        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (nodeCount >= MAX_TOTAL_NODES || depth > MAX_DEPTH) return

            val indent = "  ".repeat(depth)
            val prefix = if (depth == 0) "├─ " else "│ ".repeat(depth - 1) + "├─ "
            sb.append(indent)
            if (depth > 0) sb.append(prefix)
            sb.appendLine(buildNodeLabel(node, screenWidth, screenHeight))
            nodeCount++

            val childCount = minOf(node.childCount, MAX_SIBLINGS)
            for (i in 0 until childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
            }
        }

        try {
            walk(root, 0)
        } catch (e: Exception) {
            sb.appendLine("[Error during hierarchy walk: ${e.message}]")
        }

        return sb.toString().trimEnd().ifEmpty { "[Empty hierarchy]" }
    }

    /**
     * Dumps interactive & visible text elements with normalized `center=(x,y)` coordinates
     * so the AI agent can tap accurately across any screen resolution (e.g. POCO C65 720x1600).
     */
    fun dumpInteractive(
        root: AccessibilityNodeInfo?,
        screenWidth: Int = 1080,
        screenHeight: Int = 1920
    ): String {
        if (root == null) return "[No accessibility root available]"

        val sb = StringBuilder()
        var nodeCount = 0
        val w = screenWidth.coerceAtLeast(1)
        val h = screenHeight.coerceAtLeast(1)

        val pkgName = root.packageName?.toString()
        if (!pkgName.isNullOrBlank()) {
            sb.appendLine("ActiveApp: $pkgName | Screen: ${w}x${h}")
        }

        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (nodeCount >= MAX_TOTAL_NODES || depth > MAX_DEPTH) return

            val isInteractive = node.isClickable || node.isFocusable || node.isEditable ||
                node.isCheckable || node.isScrollable || node.isChecked ||
                !node.text.isNullOrBlank() ||
                !node.contentDescription.isNullOrBlank()

            if (isInteractive) {
                val indent = "  ".repeat(depth.coerceAtMost(6))
                sb.append(indent)
                sb.appendLine(buildNodeLabel(node, w, h))
                nodeCount++
            }

            val childCount = minOf(node.childCount, MAX_SIBLINGS)
            for (i in 0 until childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, if (isInteractive) depth + 1 else depth)
            }
        }

        try {
            walk(root, 0)
        } catch (e: Exception) {
            sb.appendLine("[Error: ${e.message}]")
        }

        return sb.toString().trimEnd().ifEmpty { "[No interactive elements found]" }
    }

    /**
     * Finds the deepest UI node containing screen pixel coordinate (xPx, yPx) and returns
     * its human-readable text/contentDescription for safety inspection.
     */
    fun describeElementAt(root: AccessibilityNodeInfo?, xPx: Int, yPx: Int): String {
        if (root == null) return ""
        var bestLabel = ""
        var bestArea = Int.MAX_VALUE
        val rect = Rect()

        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > MAX_DEPTH) return
            node.getBoundsInScreen(rect)
            if (rect.contains(xPx, yPx)) {
                val label = listOfNotNull(
                    node.text?.toString()?.takeIf { it.isNotBlank() },
                    node.contentDescription?.toString()?.takeIf { it.isNotBlank() },
                    node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ).joinToString(" ")
                val area = rect.width() * rect.height()
                if (label.isNotBlank() && area <= bestArea) {
                    bestArea = area
                    bestLabel = label
                }
                val childCount = minOf(node.childCount, MAX_SIBLINGS)
                for (i in 0 until childCount) {
                    val child = node.getChild(i) ?: continue
                    walk(child, depth + 1)
                }
            }
        }

        try {
            walk(root, 0)
        } catch (_: Exception) {
        }
        return bestLabel
    }

    fun findNodeByText(root: AccessibilityNodeInfo?, query: String): AccessibilityNodeInfo? {
        if (root == null) return null
        return try {
            val lowerQuery = query.lowercase(Locale.ROOT)
            var found: AccessibilityNodeInfo? = null

            fun search(node: AccessibilityNodeInfo) {
                if (found != null) return
                val text = node.text?.toString()?.lowercase(Locale.ROOT) ?: ""
                val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT) ?: ""
                if (text.contains(lowerQuery) || desc.contains(lowerQuery)) {
                    found = node
                    return
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    search(child)
                    if (found != null) return
                }
            }

            search(root)
            found
        } catch (_: Exception) {
            null
        }
    }

    private fun buildNodeLabel(node: AccessibilityNodeInfo, screenWidth: Int, screenHeight: Int): String {
        val parts = mutableListOf<String>()

        val className = node.className?.toString()?.substringAfterLast('.') ?: "View"
        parts.add(className)

        val text = node.text?.toString()?.replace('\n', ' ')?.take(80)
        if (!text.isNullOrBlank()) parts.add("text=\"$text\"")

        val desc = node.contentDescription?.toString()?.replace('\n', ' ')?.take(80)
        if (!desc.isNullOrBlank()) parts.add("desc=\"$desc\"")

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.isEmpty && screenWidth > 0 && screenHeight > 0) {
            val cx = (bounds.exactCenterX() / screenWidth).coerceIn(0f, 1f)
            val cy = (bounds.exactCenterY() / screenHeight).coerceIn(0f, 1f)
            parts.add(String.format(Locale.US, "center=(%.2f,%.2f)", cx, cy))
        }

        if (node.isClickable) parts.add("clickable")
        if (node.isEditable) parts.add("editable")
        if (node.isScrollable) parts.add("scrollable")
        if (node.isChecked) parts.add("checked")
        if (node.isLongClickable) parts.add("longClickable")

        return parts.joinToString(" | ")
    }
}
