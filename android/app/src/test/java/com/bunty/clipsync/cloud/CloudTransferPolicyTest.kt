package com.bunty.clipsync.cloud

import com.bunty.clipsync.cloud.CloudTransferPolicy.TriggerReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudTransferPolicyTest {

    private fun allowed(
        reason: TriggerReason,
        send: Boolean = false,
        disconnect: Boolean = false,
        stall: Boolean = false,
        sameLan: Boolean = true
    ) = CloudTransferPolicy.isToggleEnabledFor(reason, send, disconnect, stall, sameLan)

    @Test
    fun everyReasonAsksWhenAllTogglesAreOff() {
        for (reason in TriggerReason.values()) {
            assertFalse(allowed(reason, sameLan = true))
            assertFalse(allowed(reason, sameLan = false))
        }
    }

    @Test
    fun autoSendCoversDifferentNetworksEvenAfterTransferStarted() {
        assertTrue(allowed(TriggerReason.DIFFERENT_NETWORK, send = true))
        assertTrue(allowed(TriggerReason.LOCAL_UNREACHABLE, send = true))
        assertTrue(allowed(TriggerReason.WIFI_DISCONNECT, send = true, sameLan = false))
        assertTrue(allowed(TriggerReason.WIFI_STALL, send = true, sameLan = false))
    }

    @Test
    fun autoSendDoesNotReplaceSameNetworkToggles() {
        assertFalse(allowed(TriggerReason.WIFI_DISCONNECT, send = true, sameLan = true))
        assertFalse(allowed(TriggerReason.WIFI_STALL, send = true, sameLan = true))
    }

    @Test
    fun disconnectAndStallTogglesOnlyCoverTheirOwnCase() {
        val disconnectOnly = TriggerReason.values().filter { allowed(it, disconnect = true) }
        val stallOnly = TriggerReason.values().filter { allowed(it, stall = true) }
        assertEquals(listOf(TriggerReason.WIFI_DISCONNECT), disconnectOnly)
        assertEquals(listOf(TriggerReason.LOCAL_UNREACHABLE, TriggerReason.WIFI_STALL), stallOnly)
    }
}
