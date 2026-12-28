package com.itachi.android.system

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Android Accessibility Service ("ITACHI Screen Hands"):
 * Lets ITACHI read visible buttons/text, tap (with gesture fallback for stubborn apps),
 * scroll, type, and run global navigation actions (Home, Back, Recents, Notifications, Screenshot, Lock).
 */
class ItachiAccessibilityService : AccessibilityService() {

    data class ScreenNode(
        val index: Int,
        val label: String,
        val clickable: Boolean,
        val editable: Boolean,
        val bounds: Rect,
        val ref: AccessibilityNodeInfo
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Passive by design: ITACHI only inspects the screen when explicitly asked.
    }

    override fun onInterrupt() {
        // No continuous actions to interrupt.
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
    }

    fun inspectScreen(maxItems: Int = 50): Pair<String, List<ScreenNode>> {
        val root = rootInActiveWindow ?: return "No active window" to emptyList()
        val pkg = root.packageName?.toString() ?: "app"
        val items = mutableListOf<ScreenNode>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || items.size >= maxItems) return
            val label = (node.text?.toString()?.takeIf { it.isNotBlank() }
                ?: node.contentDescription?.toString()?.takeIf { it.isNotBlank() })
            if (label != null && (node.isClickable || node.isEditable || label.length in 2..80)) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                items.add(ScreenNode(items.size + 1, label.take(80), node.isClickable, node.isEditable, rect, node))
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i))
            }
        }
        walk(root)
        return pkg to items
    }

    private fun tapNodeOrBounds(node: ScreenNode): Boolean {
        var cur: AccessibilityNodeInfo? = node.ref
        while (cur != null) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            cur = cur.parent
        }
        // Fallback: dispatch a real screen tap at the center of the node bounds
        if (node.bounds.width() > 0 && node.bounds.height() > 0) {
            return tapAt(node.bounds.exactCenterX(), node.bounds.exactCenterY())
        }
        return false
    }

    fun tapAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun pressLabel(query: String): Boolean {
        val (_, nodes) = inspectScreen(80)
        val q = query.trim().lowercase()
        val target = nodes.firstOrNull { it.label.lowercase() == q && it.clickable }
            ?: nodes.firstOrNull { it.label.lowercase().contains(q) && it.clickable }
            ?: nodes.firstOrNull { it.label.lowercase().contains(q) }
            ?: return false
        return tapNodeOrBounds(target)
    }

    fun pressByIndex(index: Int): Boolean {
        val (_, nodes) = inspectScreen(80)
        val target = nodes.firstOrNull { it.index == index } ?: return false
        return tapNodeOrBounds(target)
    }

    fun scroll(forward: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        fun tryScroll(node: AccessibilityNodeInfo?): Boolean {
            if (node == null) return false
            if (node.isScrollable && node.performAction(action)) return true
            for (i in 0 until node.childCount) {
                if (tryScroll(node.getChild(i))) return true
            }
            return false
        }
        return tryScroll(root)
    }

    fun typeText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun openRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun openNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun openQuickSettings(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)

    fun takeScreenshot(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        } else false
    }

    fun lockScreen(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else false
    }

    companion object {
        @Volatile
        var instance: ItachiAccessibilityService? = null
            private set

        val isEnabled: Boolean get() = instance != null
    }
}
