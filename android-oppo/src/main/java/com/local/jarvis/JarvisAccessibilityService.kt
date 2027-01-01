package com.local.jarvis

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

data class TapResult(val ok: Boolean, val needsConfirm: Boolean, val message: String)

/**
 * Minimal accessibility service for the OPPO shell.
 * Finds a node by text or content description, checks the shared L3 policy and
 * clicks it with ACTION_CLICK. Dangerous labels stop before the click.
 */
class JarvisAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** First visible node whose text or content description equals [label], ignoring case. */
    fun findByText(label: String): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val wanted = label.trim()
        if (wanted.isEmpty()) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = node.text?.toString()?.trim().orEmpty()
            val description = node.contentDescription?.toString()?.trim().orEmpty()
            if (text.equals(wanted, ignoreCase = true) || description.equals(wanted, ignoreCase = true)) return node
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    /**
     * Taps the control labelled [label]. If the label hits the L3 danger list, nothing is
     * clicked: [onNeedsConfirm] is called and the result has needsConfirm = true.
     */
    fun tapByText(label: String, onNeedsConfirm: (String) -> Unit = {}): TapResult {
        val node = findByText(label) ?: return TapResult(false, false, "未找到按钮：$label")
        if (!JarvisPolicy.decide("tap_ui", label).autoRun) {
            onNeedsConfirm(label)
            return TapResult(false, true, "即将点击「$label」，确认执行吗？")
        }
        var target: AccessibilityNodeInfo = node
        while (!target.isClickable) target = target.parent ?: break
        val clicked = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return if (clicked) TapResult(true, false, "已点击「$label」")
        else TapResult(false, false, "点击「$label」失败")
    }

    companion object {
        @Volatile
        var instance: JarvisAccessibilityService? = null

        fun isAlive(): Boolean = instance != null
    }
}
