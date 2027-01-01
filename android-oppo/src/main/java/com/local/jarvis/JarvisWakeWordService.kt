package com.local.jarvis

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock

/** Pluggable local wake word engine, for example Sherpa-ONNX or Porcupine. */
interface WakeWordEngine {
    /** Starts listening for "Jarvis". [onWake] runs when the wake word is detected. */
    fun start(onWake: () -> Unit)
    fun stop()
    fun release() = Unit
}

/**
 * Default engine: it does not listen until a real engine is plugged in.
 * It never pretends to detect "Jarvis".
 */
class UnavailableWakeWordEngine : WakeWordEngine {
    override fun start(onWake: () -> Unit) = Unit
    override fun stop() = Unit
}

/**
 * Background "Jarvis" wake word foreground service (microphone type).
 * The notification channel is silent, hidden from the lock screen and shows no badge.
 * When the wake word fires it uses the same session scheduler as the power button.
 */
class JarvisWakeWordService : Service() {
    private lateinit var feedback: EdgeFeedback
    private var engine: WakeWordEngine? = null
    private var lastWakeAt = 0L

    override fun onCreate() {
        super.onCreate()
        feedback = EdgeFeedback(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        if (engine == null) {
            engine = engineFactory(this).also { it.start { onWakeWord() } }
        }
        return START_STICKY
    }

    private fun onWakeWord() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastWakeAt < COOLDOWN_MS) return
        lastWakeAt = now
        JarvisCommandFlow.listen(this, "wake_word", feedback)
    }

    private fun startInForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.wake_channel_name),
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                description = getString(R.string.wake_channel_description)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
                setSound(null, null)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.wake_channel_name))
            .setContentText(getString(R.string.wake_channel_description))
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) notification.flags = notification.flags or Notification.FLAG_NO_CLEAR
        return notification
    }

    override fun onDestroy() {
        engine?.stop()
        engine?.release()
        engine = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "jarvis_wake_word"
        const val NOTIFICATION_ID = 4211
        private const val COOLDOWN_MS = 2_500L

        /**
         * Supply a real local engine here, for example a Sherpa-ONNX keyword spotter
         * or Porcupine. The default does not listen.
         */
        @Volatile
        var engineFactory: (Context) -> WakeWordEngine = { UnavailableWakeWordEngine() }
    }
}
