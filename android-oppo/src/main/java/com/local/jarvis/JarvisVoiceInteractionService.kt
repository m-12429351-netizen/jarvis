package com.local.jarvis

import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/**
 * Default digital assistant on ColorOS (long-press power button).
 * The system binds this service; the session calls [startPowerButtonFlow].
 */
class JarvisVoiceInteractionService : VoiceInteractionService() {
    private lateinit var feedback: EdgeFeedback

    override fun onCreate() {
        super.onCreate()
        feedback = EdgeFeedback(this)
        instance = this
    }

    override fun onReady() {
        super.onReady()
        if (!::feedback.isInitialized) feedback = EdgeFeedback(this)
    }

    /** Starts one listening session with trigger = "power_button". */
    fun startPowerButtonFlow() {
        if (!::feedback.isInitialized) feedback = EdgeFeedback(this)
        JarvisCommandFlow.listen(this, "power_button", feedback)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: JarvisVoiceInteractionService? = null
    }
}

class JarvisVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = JarvisVoiceInteractionSession(this)
}

class JarvisVoiceInteractionSession(private val host: VoiceInteractionSessionService) :
    VoiceInteractionSession(host) {

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val service = JarvisVoiceInteractionService.instance
        if (service != null) {
            service.startPowerButtonFlow()
        } else {
            JarvisCommandFlow.listen(host, "power_button", EdgeFeedback(host))
        }
    }
}

/**
 * Placeholder recognition service referenced by res/xml/voice_interaction_service.xml.
 * The shell uses Android's SpeechRecognizer directly; this reports "not available"
 * instead of pretending to recognise audio.
 */
class JarvisRecognitionService : RecognitionService() {
    override fun onStartListening(intent: Intent, callback: Callback) {
        callback.error(SpeechRecognizer.ERROR_CLIENT)
    }

    override fun onStopListening(callback: Callback) = Unit

    override fun onCancel(callback: Callback) = Unit
}
