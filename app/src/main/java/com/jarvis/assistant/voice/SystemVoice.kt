package com.jarvis.assistant.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.jarvis.assistant.R
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Android's built-in text-to-speech. Completion callbacks run on the main thread. */
class SystemVoice(context: Context) : VoiceEngine {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val pending = ConcurrentHashMap<String, () -> Unit>()
    private var initDone = false
    private var ready = false
    private var generation = 0
    var playbackFailed = false
        private set
    /** Why the last speech failed, for an explicit message. Null when no failure is known. */
    @Volatile var lastError: String? = null
        private set
    private val queued = mutableListOf<Pair<String, () -> Unit>>()

    /** The language to speak in. Left unset, Android uses its default voice, which on a phone set to Hindi is a Hindi voice. */
    @Volatile var locale: Locale? = null
    private var appliedLocale: Locale? = null

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        main.post {
            initDone = true
            ready = status == TextToSpeech.SUCCESS
            queued.forEach { (t, cb) -> if (ready) speak(t, cb) else { playbackFailed = true; cb() } }
            queued.clear()
        }
    }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = finish(utteranceId)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finish(utteranceId, failed = true)
            override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId, failed = true)
        })
    }

    private fun finish(id: String?, failed: Boolean = false) {
        val cb = id?.let { pending.remove(it) } ?: return
        main.post { playbackFailed = failed; cb() }
    }

    override fun speak(text: String, onDone: () -> Unit) {
        val ticket = generation
        main.post {
            if (generation != ticket) return@post
            playbackFailed = false
            lastError = null
            if (!initDone) { queued += text to onDone; return@post }
            if (!ready) {
                playbackFailed = true
                lastError = null
                onDone(); return@post
            }
            val wanted = locale
            if (wanted != null) {
                if (wanted.language == "zh") {
                    // Chinese must never fall back to the phone's default voice: on an English phone that would read
                    // Chinese with an English voice. Fail with an explicit error when no Chinese voice is installed.
                    val available = tts.isLanguageAvailable(wanted)
                    if (available < TextToSpeech.LANG_AVAILABLE ||
                        (wanted != appliedLocale && tts.setLanguage(wanted) < TextToSpeech.LANG_AVAILABLE)
                    ) {
                        playbackFailed = true
                        lastError = appContext.getString(R.string.zh_voice_missing)
                        onDone(); return@post
                    }
                    appliedLocale = wanted
                } else if (wanted != appliedLocale) {
                    // English (and the existing Hindi mode) keep the previous behaviour: use the voice when it exists.
                    appliedLocale = wanted
                    if (tts.isLanguageAvailable(wanted) >= TextToSpeech.LANG_AVAILABLE) tts.language = wanted
                }
            }
            val id = UUID.randomUUID().toString()
            pending[id] = onDone
            if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.ERROR) finish(id, failed = true)
        }
    }

    /** Stops speaking. Callbacks for the interrupted speech are dropped. */
    fun stop() {
        generation++
        pending.clear()
        queued.clear()
        tts.stop()
    }

    /** True when this phone has a voice for [locale]. The engine must be initialised (after the first speak). */
    fun hasLanguage(locale: Locale): Boolean = initDone && ready && tts.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE

    override fun shutdown() {
        stop()
        tts.shutdown()
    }
}
