package com.jarvis.assistant.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechLanguagesTest {

    @Test fun chineseIsFoundInEveryCommonSpelling() {
        assertTrue(SpeechLanguages.matches(listOf("en-US", "zh-CN", "hi-IN"), "zh-CN"))
        assertTrue(SpeechLanguages.matches(listOf("zh_CN"), "zh-CN"))
        assertTrue(SpeechLanguages.matches(listOf("zh"), "zh-CN"))
    }

    @Test fun missingChineseIsReported() {
        assertFalse(SpeechLanguages.matches(listOf("en-US", "hi-IN"), "zh-CN"))
        assertFalse(SpeechLanguages.matches(listOf("zh-TW"), "zh-CN"))
        assertTrue(SpeechLanguages.matches(listOf("en-IN"), "en-IN"))
    }
}
