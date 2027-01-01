package com.local.jarvis

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One session entry for both triggers (voice wake word and long-press power button).
 * The atomic lock stops a second trigger from starting while a session is active.
 */
object JarvisSessionScheduler {
    private val busy = AtomicBoolean(false)

    data class Session(val trigger: String, val feedback: EdgeFeedback)

    /** Returns null if another session is active, or if accessibility is down (double buzz + open settings). */
    fun begin(context: Context, trigger: String, feedback: EdgeFeedback): Session? {
        if (!busy.compareAndSet(false, true)) return null
        if (!JarvisAccessibilityService.isAlive()) {
            // Accessibility service is gone: two short vibrations and open the system settings page.
            feedback.vibrate(30)
            Handler(Looper.getMainLooper()).postDelayed({ feedback.vibrate(30) }, 120)
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            busy.set(false)
            return null
        }
        feedback.vibrate(15)
        feedback.showListeningLine()
        return Session(trigger, feedback)
    }

    /** Hides the 2 dp line at once and releases the lock. */
    fun finish(session: Session) {
        runCatching { session.feedback.hideListeningLine() }
        busy.set(false)
    }

    fun isBusy(): Boolean = busy.get()
}
