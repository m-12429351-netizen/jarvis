package com.jarvis.assistant.persona

import com.jarvis.assistant.service.JarvisService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ReplyLanguageTest {

    @Test
    fun englishIsAskedForByNameWhateverThePhoneLanguage() {
        assertEquals("en-IN", ReplyLanguage.recognizerTag("en", Locale("hi", "IN")))
        assertEquals("en-GB", ReplyLanguage.recognizerTag("en", Locale.UK))
        assertEquals("en-US", ReplyLanguage.recognizerTag("en", Locale("de", "DE")))
        assertEquals("en-US", ReplyLanguage.recognizerTag("en", Locale("en")))
    }

    @Test
    fun hindiModeListensInHindi() {
        assertEquals("hi-IN", ReplyLanguage.recognizerTag("hi", Locale.US))
    }

    @Test
    fun chineseModeListensAndSpeaksMandarinChinese() {
        assertEquals("zh-CN", ReplyLanguage.recognizerTag("zh", Locale.US))
        assertEquals("zh-CN", ReplyLanguage.recognizerTag("zh", Locale("hi", "IN")))
        assertEquals(Locale.SIMPLIFIED_CHINESE, ReplyLanguage.speechLocale("zh"))
        assertTrue(ReplyLanguage.isChinese("zh"))
        assertFalse(ReplyLanguage.isChinese("en"))
        assertFalse(ReplyLanguage.isChinese("hi"))
    }

    @Test
    fun speechLocaleIsEnglishOutsideChineseMode() {
        assertEquals(Locale.forLanguageTag(ReplyLanguage.englishTag()), ReplyLanguage.speechLocale("en"))
        assertEquals(Locale.forLanguageTag(ReplyLanguage.englishTag()), ReplyLanguage.speechLocale("hi"))
    }

    @Test
    fun chatPromptAsksForEnglishInBothModes() {
        val en = JarvisService.chatPrompt("en")
        val hi = JarvisService.chatPrompt("hi")
        assertTrue(en.contains("Always answer in English"))
        assertTrue(hi.contains("always answer in English"))
        assertFalse(en.contains("Hindi or Hinglish."))
    }

    @Test
    fun chatPromptAsksForSimplifiedChineseInChineseMode() {
        val zh = JarvisService.chatPrompt("zh")
        assertTrue(zh.contains("Simplified Chinese"))
        assertFalse(zh.contains("Always answer in English"))
    }
}
