package com.jarvis.assistant.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Offline Chinese (zh) speech: routing rules and Chinese text handling. No Android needed. */
class ChineseSpeechTest {

    // ---- SpeechRouting: never pretend online is offline ----

    @Test fun chineseInstalledRoutesOffline() {
        assertEquals(SpeechRouting.Route.OFFLINE_ZH, SpeechRouting.route("zh", enInstalled = false, zhInstalled = true, offlineOnly = false))
        assertTrue(SpeechRouting.usesOffline(SpeechRouting.route("zh", false, true, false)))
    }

    @Test fun chineseMissingInOfflineModeErrors() {
        assertEquals(SpeechRouting.Route.OFFLINE_MISSING_ZH, SpeechRouting.route("zh", enInstalled = true, zhInstalled = false, offlineOnly = true))
        assertFalse(SpeechRouting.usesOffline(SpeechRouting.route("zh", true, false, true)))
    }

    @Test fun chineseMissingInAutoModeGoesOnlineClearly() {
        assertEquals(SpeechRouting.Route.ONLINE, SpeechRouting.route("zh", enInstalled = true, zhInstalled = false, offlineOnly = false))
    }

    @Test fun englishBehaviourUnchanged() {
        assertEquals(SpeechRouting.Route.OFFLINE_EN, SpeechRouting.route("en", enInstalled = true, zhInstalled = false, offlineOnly = false))
        assertEquals(SpeechRouting.Route.ONLINE, SpeechRouting.route("en", enInstalled = false, zhInstalled = true, offlineOnly = false))
        assertEquals(SpeechRouting.Route.ONLINE, SpeechRouting.route("hi", enInstalled = true, zhInstalled = true, offlineOnly = false))
    }

    // ---- Chinese stop commands ----

    @Test fun chineseStopCommands() {
        assertTrue(VoiceInput.isStopCommand("停止"))
        assertTrue(VoiceInput.isStopCommand("别说了"))
        assertTrue(VoiceInput.isStopCommand("取消。"))
        assertTrue(VoiceInput.isStopCommand("安静"))
        assertFalse(VoiceInput.isStopCommand("打开设置"))
        assertFalse(VoiceInput.isStopCommand("停止播放音乐然后打开微信"))
    }

    // ---- Chinese continuation ("not finished yet") ----

    @Test fun chineseContinuationEndings() {
        assertTrue(VoiceInput.endsMidSentence("打开YouTube然后"))
        assertTrue(VoiceInput.endsMidSentence("给妈妈打电话还有"))
        assertTrue(VoiceInput.endsMidSentence("播放音乐和"))
        assertFalse(VoiceInput.endsMidSentence("打开设置"))
        assertFalse(VoiceInput.endsMidSentence("播放音乐。"))
    }

    // ---- Wake-name cleanup for Chinese transcripts ----

    @Test fun stripsChineseWakeName() {
        assertEquals("打开设置", VoiceInput.clean("贾维斯打开设置"))
        assertEquals("播放音乐", VoiceInput.clean("嘿贾维斯，播放音乐"))
        assertEquals("打开微信", VoiceInput.clean("佳维斯打开微信"))
    }

    @Test fun leavesChineseCommandsAlone() {
        assertEquals("打开设置", VoiceInput.clean("打开设置"))
        assertEquals("给妈妈打电话", VoiceInput.clean("给妈妈打电话"))
    }

    @Test fun englishWakeCleanupUnchanged() {
        assertEquals("Open YouTube", VoiceInput.clean("Jarvis, open YouTube"))
        assertEquals("Turn on the flashlight", VoiceInput.clean("turn on the flashlight"))
    }

    // ---- Chinese barge-in ----

    @Test fun chineseBargeIn() {
        val spoken = VoiceInput.words("好的，已完成。").toSet()
        assertTrue(VoiceInput.isBargeIn("别说了", spoken))
        assertTrue(VoiceInput.isBargeIn("停止", spoken))
        assertTrue(VoiceInput.isBargeIn("取消这个任务", spoken))
    }
}
