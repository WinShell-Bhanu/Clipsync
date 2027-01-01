package com.bunty.clipsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferReconciliationProtocolTest {
    private val keyHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    private val otherKeyHex = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
    private val pairingId = "pair_test_1234"

    @Test
    fun roundTripAtMultipleMtus() {
        val msg = TransferReconciliationMessage(
            op = TransferReconciliationProtocolConstants.OP_TRANSFER_EVENT,
            rid = "req-1",
            sessionId = "sess-1",
            event = TransferReconciliationProtocolConstants.EVENT_CANCEL,
            transfer = TransferReconciliationAuthState(
                transferId = "tx-1",
                direction = "send",
                state = TransferReconciliationProtocolConstants.STATE_CANCELLED,
                stateVersion = 7L,
                durableOffset = 1024L,
                totalSize = 4096L,
                progress = 0.25,
                fileName = "demo.mp4"
            ),
            transferId = "tx-1",
            stateVersion = 7L
        )

        for (mtu in listOf(80, 120, 512)) {
            val frames = TransferReconciliationCodec.encodeFrames(msg, keyHex, pairingId, mtu)
            assertNotNull("Expected frames for mtu=$mtu", frames)
            val reassembler = TransferReconciliationReassembler()
            var joined: String? = null
            // Deliver in reverse order to verify out-of-order reassembly.
            for (raw in frames!!.reversed()) {
                val parsed = TransferReconciliationCodec.parseOuterFrame(raw)
                assertNotNull(parsed)
                val out = reassembler.ingest(parsed!!)
                if (out != null) joined = out
            }
            assertNotNull("Expected reassembled payload for mtu=$mtu", joined)
            val decoded = TransferReconciliationCodec.decodeMessage(joined!!, keyHex, pairingId)
            assertNotNull(decoded)
            assertEquals("req-1", decoded!!.rid)
            assertEquals("tx-1", decoded.transfer?.transferId)
            assertEquals(7L, decoded.transfer?.stateVersion)
            assertEquals(TransferReconciliationProtocolConstants.STATE_CANCELLED, decoded.transfer?.state)
        }
    }

    @Test
    fun rejectsWrongKeyAndWrongPairingAad() {
        val msg = TransferReconciliationMessage(
            op = TransferReconciliationProtocolConstants.OP_STATE_SYNC_REQ,
            rid = "req-2",
            sessionId = "sess-1",
            reason = "test"
        )
        val frames = TransferReconciliationCodec.encodeFrames(msg, keyHex, pairingId, 512)!!
        val reassembler = TransferReconciliationReassembler()
        var joined: String? = null
        frames.forEach { raw ->
            joined = reassembler.ingest(TransferReconciliationCodec.parseOuterFrame(raw)!!) ?: joined
        }
        assertNotNull(joined)
        assertNull(TransferReconciliationCodec.decodeMessage(joined!!, otherKeyHex, pairingId))
        assertNull(TransferReconciliationCodec.decodeMessage(joined!!, keyHex, "other_pairing"))
    }

    @Test
    fun conflictResolutionAbsorbsTerminalAndRejectsStaleVersion() {
        val activeV5 = TransferReconciliationAuthState("tx-1", "send", TransferReconciliationProtocolConstants.STATE_ACTIVE, stateVersion = 5)
        val pausedV4 = TransferReconciliationAuthState("tx-1", "send", TransferReconciliationProtocolConstants.STATE_PAUSED_USER, stateVersion = 4)
        val pausedV6 = TransferReconciliationAuthState("tx-1", "send", TransferReconciliationProtocolConstants.STATE_PAUSED_USER, stateVersion = 6)
        val cancelledV1 = TransferReconciliationAuthState("tx-1", "send", TransferReconciliationProtocolConstants.STATE_CANCELLED, stateVersion = 1)
        val completedV99 = TransferReconciliationAuthState("tx-1", "send", TransferReconciliationProtocolConstants.STATE_COMPLETED, stateVersion = 99)

        // Older non-terminal must NOT overwrite newer non-terminal.
        assertEquals(ReconciliationDecision.KEEP_LOCAL, TransferReconciliationCodec.resolveConflict(activeV5, pausedV4))
        // Newer non-terminal wins.
        assertEquals(ReconciliationDecision.APPLY_INCOMING, TransferReconciliationCodec.resolveConflict(activeV5, pausedV6))
        // Terminal cancelled always overrides active regardless of version.
        assertEquals(ReconciliationDecision.APPLY_INCOMING, TransferReconciliationCodec.resolveConflict(activeV5, cancelledV1))
        // Cancelled cannot regress to active or completed.
        assertEquals(ReconciliationDecision.KEEP_LOCAL, TransferReconciliationCodec.resolveConflict(cancelledV1, activeV5))
        assertEquals(ReconciliationDecision.KEEP_LOCAL, TransferReconciliationCodec.resolveConflict(cancelledV1, completedV99))
        // Completed can still be superseded by cancelled, never by active.
        assertEquals(ReconciliationDecision.KEEP_LOCAL, TransferReconciliationCodec.resolveConflict(completedV99, activeV5))
        assertEquals(ReconciliationDecision.APPLY_INCOMING, TransferReconciliationCodec.resolveConflict(completedV99, cancelledV1))
        assertTrue(cancelledV1.isTerminal())
    }
}
