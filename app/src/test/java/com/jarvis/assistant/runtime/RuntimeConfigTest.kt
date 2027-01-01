package com.jarvis.assistant.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeConfigTest {
    @Test fun commandLineUsesPrivateSocketAndApiKey() {
        val a = RuntimeConfig.args("/m.gguf", "/private/model.sock", "k3y", 4)
        assertEquals("/private/model.sock", a[a.indexOf("--host") + 1])
        assertEquals("k3y", a[a.indexOf("--api-key") + 1])
        assertEquals("1", a[a.indexOf("-np") + 1])
        assertEquals("4096", a[a.indexOf("-c") + 1])
        assertTrue("--no-webui" in a)
        assertFalse("0.0.0.0" in a)
    }

    @Test fun threadsFollowTheCoreCount() {
        assertEquals(4, RuntimeConfig.threadsFor(8))
        assertEquals(3, RuntimeConfig.threadsFor(6))
        assertEquals(2, RuntimeConfig.threadsFor(2))
        assertEquals(4, RuntimeConfig.threadsFor(16))
    }

    @Test fun apiKeysAreLongAndDifferent() {
        val a = RuntimeConfig.newApiKey(); val b = RuntimeConfig.newApiKey()
        assertEquals(48, a.length)
        assertTrue(a != b)
    }

    @Test fun supervisorDecisions() {
        val min = 60_000L
        assertEquals(RuntimePolicy.Action.NONE, RuntimePolicy.next(true, 0, 1000, 20 * min))
        assertEquals(RuntimePolicy.Action.NONE, RuntimePolicy.next(true, 2, 1000, 20 * min))
        assertEquals(RuntimePolicy.Action.KILL_HUNG, RuntimePolicy.next(true, 3, 1000, 20 * min))
        assertEquals(RuntimePolicy.Action.RESTART, RuntimePolicy.next(false, 0, 1000, 20 * min))
        assertEquals(RuntimePolicy.Action.STOP_IDLE, RuntimePolicy.next(true, 0, 21 * min, 20 * min))
        assertEquals(RuntimePolicy.Action.STOP_IDLE, RuntimePolicy.next(false, 0, 21 * min, 20 * min)) // crashed while nobody was using it: stay down
        assertEquals(RuntimePolicy.Action.NONE, RuntimePolicy.next(true, 0, 999 * min, 0)) // keep-warm 0 = never stop for idleness
    }

    @Test fun modelOptionsCoverSmallMediumAndLarge() {
        val ids = RuntimeConfig.MODELS.map { it.id }
        assertEquals(listOf("1.5b", "3b", "7b"), ids)
        assertEquals("1.5b", RuntimeConfig.byId(null).id)
        assertEquals("1.5b", RuntimeConfig.byId("unknown").id)
        val small = RuntimeConfig.byId("1.5b")
        val medium = RuntimeConfig.byId("3b")
        val large = RuntimeConfig.byId("7b")
        assertEquals(RuntimeConfig.MODEL_FILE, small.fileName)
        assertEquals(RuntimeConfig.MODEL_NAME, small.modelName)
        assertEquals("qwen2.5-3b-instruct-q4_k_m.gguf", medium.fileName)
        assertEquals("qwen2.5-7b-instruct-q4_k_m.gguf", large.fileName)
        assertTrue(small.approxBytes < medium.approxBytes && medium.approxBytes < large.approxBytes)
        assertTrue(large.approxBytes in 3_000_000_000L..8_500_000_000L)
        RuntimeConfig.MODELS.forEach { option ->
            assertTrue(option.urls.isNotEmpty())
            assertTrue(option.urls.all { it.startsWith("https://") && it.lowercase().contains(option.fileName.lowercase()) })
        }
    }

    @Test fun restartBackoffGrowsAndGivesUp() {
        assertEquals(2000L, RuntimePolicy.restartDelayMs(1))
        assertEquals(4000L, RuntimePolicy.restartDelayMs(2))
        assertEquals(60_000L, RuntimePolicy.restartDelayMs(9))
        assertFalse(RuntimePolicy.giveUp(4))
        assertTrue(RuntimePolicy.giveUp(5))
    }
}
