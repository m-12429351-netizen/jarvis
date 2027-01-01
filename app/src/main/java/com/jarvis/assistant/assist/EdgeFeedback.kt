package com.jarvis.assistant.assist

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Haptic feedback and the 2 dp listening line, merged from the OPPO shell.
 * The line is an application overlay (needs the "display over other apps" permission),
 * is not focusable and not touchable, and is removed as soon as listening ends.
 * Without the permission it quietly does nothing.
 */
class EdgeFeedback(private val context: Context) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var lineView: View? = null

    fun vibrate(durationMs: Long) {
        runCatching {
            val effect = VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                manager.defaultVibrator.vibrate(effect)
            } else {
                @Suppress("DEPRECATION")
                val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect)
            }
        }
    }

    fun showListeningLine() {
        if (lineView != null) return
        if (!Settings.canDrawOverlays(context)) return
        val heightPx = (2f * context.resources.displayMetrics.density).toInt().coerceAtLeast(2)
        val view = View(context).apply {
            setBackgroundColor(Color.argb(185, 86, 198, 255))
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            heightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP
        }
        runCatching {
            wm.addView(view, params)
            lineView = view
        }
    }

    fun hideListeningLine() {
        lineView?.let {
            runCatching { wm.removeView(it) }
            lineView = null
        }
    }
}
