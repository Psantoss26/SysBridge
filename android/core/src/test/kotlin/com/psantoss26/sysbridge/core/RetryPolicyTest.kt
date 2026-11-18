package com.psantoss26.sysbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RetryPolicyTest {
    private val giveUp = 5 * 60_000L
    private val idleWait = 15 * 60_000L
    private fun policy() = RetryPolicy(giveUp, idleWait)

    @Test
    fun backoffGrowsUpToOneMinute() {
        val p = policy()
        val waits = (0 until 8).map { p.failed(it * 1_000L) }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L), waits)
        assertFalse(p.idle)
    }

    @Test
    fun givesUpAfterAWhileWithoutThePc() {
        val p = policy()
        p.failed(0)
        p.failed(giveUp - 1)
        assertFalse(p.idle)
        assertEquals(idleWait, p.failed(giveUp))
        assertTrue(p.idle)
        assertFalse(p.shutdown)
        assertEquals(idleWait, p.failed(giveUp + idleWait))
    }

    @Test
    fun poweroffGoesStraightToIdle() {
        val p = policy()
        p.connected()
        assertEquals(idleWait, p.failed(10, bye = "poweroff"))
        assertTrue(p.idle)
        assertTrue(p.shutdown)
        // Los intentos siguientes (sin despedida) siguen en reposo.
        assertEquals(idleWait, p.failed(20))
        assertTrue(p.shutdown)
    }

    @Test
    fun rebootOpensAFreshSearchWindow() {
        val p = policy()
        p.failed(0)
        p.failed(giveUp - 10_000)
        assertEquals(1_000L, p.failed(giveUp - 5_000, bye = "reboot"))
        assertFalse(p.idle)
        // La ventana cuenta desde el reinicio, no desde el primer fallo.
        p.failed(giveUp + 60_000)
        assertFalse(p.idle)
        p.failed(giveUp - 5_000 + giveUp)
        assertTrue(p.idle)
        assertFalse(p.shutdown)
    }

    @Test
    fun connectingResetsEverything() {
        val p = policy()
        p.failed(0, bye = "poweroff")
        p.connected()
        assertFalse(p.idle)
        assertFalse(p.shutdown)
        assertEquals(1_000L, p.failed(1_000_000))
    }

    @Test
    fun wakeLeavesIdle() {
        val p = policy()
        p.failed(0, bye = "poweroff")
        p.wake(100)
        assertFalse(p.idle)
        assertFalse(p.shutdown)
        assertEquals(1_000L, p.failed(200))
        assertEquals(idleWait, p.failed(100 + giveUp))
    }
}
