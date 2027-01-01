package com.jarvis.assistant.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.jarvis.assistant.Settings

/**
 * Starts the 24/7 listening service after a reboot or an app update, when the user left Jarvis switched on.
 * Android 14+ may refuse a microphone foreground service from the background; granting "display over other apps"
 * (requested in onboarding) and the ColorOS self-start setting makes this reliable.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val settings = Settings(context)
        val action = intent.action
        val allowed = when (action) {
            Intent.ACTION_BOOT_COMPLETED, ACTION_QUICKBOOT_POWERON -> settings.startOnBoot && settings.switchedOn
            Intent.ACTION_MY_PACKAGE_REPLACED -> settings.switchedOn
            else -> false
        }
        if (!allowed) return
        // Newer Android versions may refuse to start a microphone service at boot; the
        // accessibility service retries once it connects.
        runCatching { JarvisService.startIfSwitchedOn(context) }.onFailure { Log.w("Jarvis", "boot start refused", it) }
    }

    companion object {
        const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
    }
}

/** Restarts the listening service after the task was swiped away or the service was torn down unexpectedly. */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!Settings(context).switchedOn) return
        runCatching { JarvisService.startIfSwitchedOn(context) }.onFailure { Log.w("Jarvis", "restart refused", it) }
    }
}

/** Schedules a restart broadcast (inexact alarm, so it needs no special alarm permission). */
object KeepAlive {
    private const val REQUEST_CODE = 4212

    fun scheduleRestart(context: Context, delayMs: Long = 2000L) {
        runCatching {
            val app = context.applicationContext
            val intent = Intent(app, RestartReceiver::class.java).setAction(ACTION_RESTART)
            val pending = PendingIntent.getBroadcast(
                app, REQUEST_CODE, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val alarm = app.getSystemService(AlarmManager::class.java)
            alarm.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMs, pending)
        }
    }

    const val ACTION_RESTART = "com.jarvis.assistant.RESTART"
}
