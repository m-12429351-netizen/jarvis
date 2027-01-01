package com.jarvis.assistant.assist

/**
 * Shared action policy for the Android shell.
 * Keep BLOCKED_BUTTONS, SILENT_ACTIONS and the JSON field names in sync with
 * server/jarvis_hub.py. [com.jarvis.assistant.agent.SensitiveActions] is the richer
 * in-app confirmation list; this mirror is what the local hub parity test checks.
 */
object JarvisPolicy {
    /** L3 confirmation line: irreversible button labels (compared case-insensitively). */
    val BLOCKED_BUTTONS: Set<String> = setOf(
        "发送", "send", "支付", "pay", "付款", "转账",
        "删除", "delete", "移除", "清空", "注销", "提交订单",
    )

    /** L1 silent direct actions: success needs no spoken reply. */
    val SILENT_ACTIONS: Set<String> = setOf(
        "open_app", "media_next", "media_prev", "media_pause",
        "set_volume", "toggle_mute", "toggle_wifi", "toggle_bluetooth", "tap_ui",
    )

    data class Decision(val autoRun: Boolean, val silent: Boolean)

    /** Returns (autoRun, silent). Blocked labels never run automatically and are never silent. */
    fun decide(action: String, targetText: String = ""): Decision {
        val cleaned = targetText.trim().lowercase()
        if (BLOCKED_BUTTONS.any { cleaned.contains(it) }) return Decision(autoRun = false, silent = false)
        return if (action in SILENT_ACTIONS) Decision(autoRun = true, silent = true) else Decision(autoRun = true, silent = false)
    }
}
