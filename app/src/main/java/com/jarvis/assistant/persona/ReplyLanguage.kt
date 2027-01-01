package com.jarvis.assistant.persona

import java.util.Locale

/**
 * The language Jarvis answers in. Its voices speak English, so answers are always English: in Hindi mode only the
 * listening changes (Google's Hindi recognizer), never the reply. In Chinese mode the model answers in Simplified
 * Chinese. Models are told so explicitly, because a request, a remembered note or the screen (Hindi video titles,
 * say) containing Hindi otherwise makes them switch.
 */
object ReplyLanguage {

    /** One line for the model, given with every request. [speechLanguage] is "en", "hi" or "zh" (see Settings). */
    fun instruction(speechLanguage: String): String =
        if (speechLanguage == "hi") {
            "The user may speak Hindi or Hinglish. Understand it, but always answer in English, in Latin letters, " +
                "because your voice speaks English only."
 } else if (speechLanguage == "zh") {
            "The user speaks Chinese. Always answer naturally and concisely in Simplified Chinese."
 } else {
            "Always answer in English, even when the request, the screen or earlier messages contain Hindi or another language."
        }

    /** True when Jarvis must understand and speak Simplified Chinese. */
    fun isChinese(speechLanguage: String): Boolean = speechLanguage == "zh"

    /**
     * The language Google's recognizer listens for. English is asked for by name: left unset, the recognizer uses the
     * phone's language, so a phone set to Hindi heard English commands as Hindi.
     */
    fun recognizerTag(speechLanguage: String, phone: Locale = Locale.getDefault()): String = when (speechLanguage) {
        "hi" -> "hi-IN"
        "zh" -> "zh-CN"
        else -> englishTag(phone)
    }

    /**
     * The locale the phone's text-to-speech voice must speak. Chinese replies must never fall back to the phone's
     * default voice (which on an English phone would read Chinese as English).
     */
    fun speechLocale(speechLanguage: String): Locale =
        if (isChinese(speechLanguage)) Locale.SIMPLIFIED_CHINESE else Locale.forLanguageTag(englishTag())

    /** English for the phone's region where that is a common variant (India, UK...), otherwise US English. */
    fun englishTag(phone: Locale = Locale.getDefault()): String = when {
        phone.language == "en" && phone.country.isNotEmpty() -> "en-${phone.country}"
        phone.country == "IN" -> "en-IN"
        else -> "en-US"
    }
}
