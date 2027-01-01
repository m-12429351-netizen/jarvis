package com.jarvis.assistant.voice

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import java.util.Locale

/**
 * Asks the phone's speech recognition service which languages it supports (RecognizerIntent.ACTION_GET_LANGUAGE_DETAILS).
 * The answer is a best-effort hint: a null result means the phone did not answer, so the caller should let the
 * recognizer try and report ERROR_LANGUAGE_NOT_SUPPORTED instead.
 */
object SpeechLanguages {

    fun supports(context: Context, tag: String, callback: (Boolean?) -> Unit) {
        val handler = Handler(Looper.getMainLooper())
        var done = false
        fun finish(result: Boolean?) {
            if (done) return
            done = true
            handler.removeCallbacksAndMessages(null)
            callback(result)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val list = intent?.getStringArrayListExtra(RecognizerIntent.EXTRA_SUPPORTED_LANGUAGES)
                finish(list?.let { matches(it, tag) })
            }
        }
        try {
            context.sendOrderedBroadcast(
                Intent(RecognizerIntent.ACTION_GET_LANGUAGE_DETAILS), null, receiver, handler,
                Activity.RESULT_OK, null, null,
            )
            handler.postDelayed({ finish(null) }, 1500)
        } catch (_: Exception) {
            finish(null)
        }
    }

    /** Matches a BCP-47 tag such as "zh-CN" against the service's list (which may use "_" or "zh"). */
    fun matches(languages: List<String>, tag: String): Boolean {
        val wanted = tag.lowercase(Locale.ROOT).replace('_', '-')
        val lang = wanted.substringBefore('-')
        return languages.any { raw ->
            val l = raw.lowercase(Locale.ROOT).replace('_', '-')
            l == wanted || l == lang || (lang == "zh" && (l == "zh-cn" || l.startsWith("zh-cn-")))
        }
    }
}
