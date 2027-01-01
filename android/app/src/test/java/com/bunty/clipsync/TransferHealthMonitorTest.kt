package com.bunty.clipsync

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferHealthMonitorTest {

    @After
    fun tearDown() {
        TransferHealthMonitor.clearAll()
        TransferHealthMonitor.onLowSpeedAlert = null
        TransferHealthMonitor.onGenuineResumedProgress = null
        TransferHealthMonitor.clockMs = { System.currentTimeMillis() }
    }

    @Test
    fun firesGenuineResumedProgressAt128KiB() {
        var firedId: String? = null
        TransferHealthMonitor.onGenuineResumedProgress = { firedId = it }
        TransferHealthMonitor.clockMs = { 10_000L }

        TransferHealthMonitor.startSession("tx-prog", "a.bin", "send", 10_000_000L, resumeOffset = 1_000_000L)
        TransferHealthMonitor.recordBytesDelta("tx-prog", 64L * 1024L)
        assertNull(firedId)
        TransferHealthMonitor.recordBytesDelta("tx-prog", 64L * 1024L)
        assertEquals("tx-prog", firedId)
    }

    @Test
    fun lowSpeedAlertRespectsGracePeriodRetriesAndContinueOverride() {
        var now = 1_000_000L
        var alert: TransferHealthMonitor.LowSpeedAlert? = null
        TransferHealthMonitor.clockMs = { now }
        TransferHealthMonitor.onLowSpeedAlert = { alert = it }

        val twentyMiB = 20L * 1024L * 1024L
        TransferHealthMonitor.startSession("tx-slow", "video.mp4", "send", twentyMiB)

        // Warm-up grace period (< 8s) must not trigger alert.
        TransferHealthMonitor.recordBytesDelta("tx-slow", 50L * 1024L)
        now += 4_000L
        var snap = TransferHealthMonitor.evaluate("tx-slow")!!
        assertEquals(TransferHealthMonitor.HealthState.WARMING_UP, snap.state)
        assertNull(alert)

        // Past warm-up, sustained trickle (40 KB/s) starts timer at t=10s.
        now += 6_000L
        TransferHealthMonitor.recordBytesDelta("tx-slow", 40L * 1024L)
        TransferHealthMonitor.recordRetry("tx-slow")
        TransferHealthMonitor.recordRetry("tx-slow")
        snap = TransferHealthMonitor.evaluate("tx-slow")!!
        assertEquals(TransferHealthMonitor.HealthState.SLOW_LINK, snap.state)
        assertNull(alert)

        // Still under 12s sustained duration.
        now += 6_000L
        TransferHealthMonitor.recordBytesDelta("tx-slow", 200L * 1024L)
        TransferHealthMonitor.evaluate("tx-slow")
        assertNull(alert)

        // Crosses 12s sustained low-speed window -> alert fires with retries flagged separately.
        now += 7_000L
        TransferHealthMonitor.recordBytesDelta("tx-slow", 200L * 1024L)
        TransferHealthMonitor.evaluate("tx-slow")
        assertNotNull(alert)
        assertTrue(alert!!.hasRetries)
        assertEquals(2, alert!!.retryCountInWindow)

        // Mark continue anyway -> override sticks.
        TransferHealthMonitor.markContinueAnyway("tx-slow")
        assertTrue(TransferHealthMonitor.hasContinueAnywayOverride("tx-slow"))
        TransferHealthMonitor.clearSession("tx-slow", clearOverride = true)
        assertFalse(TransferHealthMonitor.hasContinueAnywayOverride("tx-slow"))
    }
}
