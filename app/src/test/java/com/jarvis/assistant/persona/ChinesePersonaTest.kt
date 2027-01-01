package com.jarvis.assistant.persona

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/** Greetings and acknowledgements use Simplified Chinese in Chinese mode. */
class ChinesePersonaTest {
    private class MemoryStore(override var lastDate: String? = null) : GreetingStore

    @Test fun greetingsAreChinese() {
        assertEquals("先生您好，早上好。今天有什么任务？", Persona.greeting(8, "zh"))
        assertEquals("先生您好，下午好。今天有什么任务？", Persona.greeting(13, "zh"))
        assertEquals("先生您好，晚上好。今天有什么任务？", Persona.greeting(19, "zh"))
        assertEquals("早上好，先生。", Persona.greetingPrefix(9, "zh"))
        assertEquals("下午好，先生。", Persona.greetingPrefix(14, "zh"))
        assertEquals("晚上好，先生。", Persona.greetingPrefix(22, "zh"))
    }

    @Test fun dailyGreetingFollowsTheLanguage() {
        val g = DailyGreeting(MemoryStore(), { ZoneId.of("Asia/Kolkata") },
            { Instant.parse("2026-11-05T03:30:00Z") }, language = { "zh" })
        assertEquals("先生您好，早上好。今天有什么任务？", g.takeGreeting())
    }

    @Test fun acknowledgementsAreChinese() {
        val picker = Persona.AckPicker(java.util.Random(5), { "zh" })
        repeat(50) {
            assertTrue(picker.next() in Persona.ACKNOWLEDGEMENTS_ZH)
        }
    }
}
