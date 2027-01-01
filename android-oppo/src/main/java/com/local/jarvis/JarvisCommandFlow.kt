package com.local.jarvis

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Shared listen-and-report flow for both triggers (power button and wake word).
 * It uses JarvisSessionScheduler for the re-entry lock, the accessibility self-check,
 * the 15 ms start buzz and the 2 dp listening line. The line is removed as soon as
 * listening or reporting ends. Successful L1 commands send no TTS reply.
 */
object JarvisCommandFlow {
    private const val LISTEN_TIMEOUT_MS = 8_000L

    fun listen(
        context: Context,
        trigger: String,
        feedback: EdgeFeedback,
        onDone: (JarvisCommandClient.HubResponse?) -> Unit = {},
    ) {
        val app = context.applicationContext
        val session = JarvisSessionScheduler.begin(context, trigger, feedback) ?: return
        val main = Handler(Looper.getMainLooper())
        if (!SpeechRecognizer.isRecognitionAvailable(app)) {
            JarvisSessionScheduler.finish(session)
            onDone(null)
            return
        }
        val recognizer = SpeechRecognizer.createSpeechRecognizer(app)
        var finished = false
        lateinit var timeout: Runnable

        fun finish(text: String?) {
            if (finished) return
            finished = true
            main.removeCallbacks(timeout)
            runCatching { recognizer.destroy() }
            val command = text?.trim().orEmpty()
            if (command.isEmpty()) {
                JarvisSessionScheduler.finish(session)
                onDone(null)
                return
            }
            Thread {
                val response = JarvisCommandClient.send(command, source = "phone", trigger = trigger)
                main.post {
                    JarvisSessionScheduler.finish(session)
                    if (response != null) {
                        if (response.hapticMs > 0) feedback.vibrate(response.hapticMs.toLong())
                        if (!response.silent && response.reply.isNotBlank()) speak(app, response.reply)
                    }
                    onDone(response)
                }
            }.start()
        }

        timeout = Runnable { finish(null) }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                finish(list?.firstOrNull())
            }

            override fun onError(error: Int) = finish(null)
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-CN")
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        recognizer.startListening(intent)
        main.postDelayed(timeout, LISTEN_TIMEOUT_MS)
    }

    /** Speaks a reply only when the hub did not mark the command silent. */
    private fun speak(context: Context, text: String) {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(context) { status ->
            val tts = engine
            if (status == TextToSpeech.SUCCESS && tts != null) {
                tts.language = Locale.SIMPLIFIED_CHINESE
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis-hub-reply")
            }
        }
    }
}
