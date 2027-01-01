package com.jarvis.assistant.assist

import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import com.jarvis.assistant.service.JarvisService
import com.jarvis.assistant.ui.MainActivity

/**
 * Default digital assistant on ColorOS (long-press power button), merged from the
 * android-oppo shell into the main app. The system binds this service; its session
 * starts the same long-running [JarvisService] that "Jarvis" wake word uses, so both
 * triggers share the real local wake engine, permissions and conversation state.
 */
class JarvisVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        const val TRIGGER = "power_button"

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
        val started = runCatching { JarvisService.start(host, JarvisService.ACTION_LISTEN) }.getOrDefault(false)
        if (started) {
            EdgeFeedback(host).vibrate(15)
        } else {
            // No microphone permission yet: open Jarvis so the onboarding can ask for it.
            runCatching {
                host.startActivity(
                    Intent(host, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
        hide()
    }
}

/**
 * Placeholder recognition service referenced by res/xml/voice_interaction_service.xml.
 * The app recognises commands with its own local sherpa-onnx models and the system
 * SpeechRecognizer; this reports "not available" instead of pretending to recognise audio.
 */
class JarvisRecognitionService : RecognitionService() {
    override fun onStartListening(intent: Intent, callback: Callback) {
        callback.error(SpeechRecognizer.ERROR_CLIENT)
    }

    override fun onStopListening(callback: Callback) = Unit

    override fun onCancel(callback: Callback) = Unit
}
