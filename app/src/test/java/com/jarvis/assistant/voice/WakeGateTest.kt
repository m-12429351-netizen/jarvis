package com.jarvis.assistant.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 24/7 wake guard: one wake per detection and a short cooldown against repeat triggers. */
class WakeGateTest {
    @Test fun acceptsFirstWakeThenIgnoresRepeatsInsideCooldown() {
        var now = 10_000L
        val gate = WakeGate(1500L) { now }
        assertTrue(gate.accept())
        now += 300
        assertFalse("a double detection of the same word must not fire twice", gate.accept())
        now += 1100
        assertFalse("still inside the 1.5 s cooldown", gate.accept())
        now += 200
        assertTrue("after the cooldown a new wake is accepted", gate.accept())
    }

    @Test fun resetAllowsImmediateWake() {
        var now = 5_000L
        val gate = WakeGate(1500L) { now }
        assertTrue(gate.accept())
        gate.reset()
        assertTrue(gate.accept())
    }

    @Test fun handlesClockGoingBackwards() {
        var now = 5_000L
        val gate = WakeGate(1500L) { now }
        assertTrue(gate.accept())
        now = 1_000L
        assertTrue("a clock reset must not lock out wake detection", gate.accept())
    }
}
