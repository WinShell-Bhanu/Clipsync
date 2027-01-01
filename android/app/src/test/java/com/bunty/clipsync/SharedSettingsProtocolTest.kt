package com.bunty.clipsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedSettingsProtocolTest {
    private val testKeyHex = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
    private val otherKeyHex = "ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100"
    private val pairingId = "pair-test-123"

    @Test
    fun roundTripSingleFrameAndDecrypt() {
        val snap = SharedSettingsSnapshot(
            rev = 7L,
            off = false,
            asc = true,
            acd = true,
            fcs = false,
            uf = UltraFastModePolicy.ALWAYS_ON.storageKey,
            a2m = true,
            m2a = false,
            otp = true
        )
        val msg = SharedSettingsMessage(
            op = SharedSettingsOps.UPDATE_REQ,
            pid = pairingId,
            rid = "rid-1",
            role = SettingsPeerRole.ANDROID.wireValue,
            dev = "Pixel 9",
            lid = "lease-1",
            expRev = 6L,
            snap = snap
        )

        val frames = SharedSettingsCodec.encodeFrames(msg, testKeyHex, maxPacketBytes = 512)
        assertEquals(1, frames.size)

        val reassembler = SharedSettingsReassembler()
        val payload = reassembler.ingest(frames.first())
        assertNotNull(payload)

        val result = SharedSettingsCodec.decodeMessage(payload!!, testKeyHex, pairingId)
        assertTrue(result is SharedSettingsDecodeResult.Success)
        val decoded = (result as SharedSettingsDecodeResult.Success).message
        assertEquals(msg.op, decoded.op)
        assertEquals(msg.rid, decoded.rid)
        assertEquals(msg.lid, decoded.lid)
        assertEquals(snap, decoded.snap)
    }

    @Test
    fun chunkingAndOutOfOrderReassembly() {
        val msg = SharedSettingsMessage(
            op = SharedSettingsOps.SESSION_OPEN,
            pid = pairingId,
            rid = "rid-chunk",
            role = SettingsPeerRole.ANDROID.wireValue,
            dev = "Bhanu's Phone 2a",
            rev = 3L,
            snap = SharedSettingsSnapshot(rev = 3L, off = true, asc = true, uf = "once")
        )
        val frames = SharedSettingsCodec.encodeFrames(msg, testKeyHex, maxPacketBytes = 120, transferIdHex = "deadbeef")
        assertTrue("Expected multi-frame chunking, got ${frames.size}", frames.size >= 3)

        val reassembler = SharedSettingsReassembler()
        // Feed in reverse order to verify out-of-order reassembly.
        val reversed = frames.reversed()
        for (i in 0 until reversed.size - 1) {
            assertNull(reassembler.ingest(reversed[i], nowMs = 1_000L))
        }
        val combined = reassembler.ingest(reversed.last(), nowMs = 1_200L)
        assertNotNull(combined)

        val decoded = SharedSettingsCodec.decodeMessage(combined!!, testKeyHex, pairingId)
        assertTrue(decoded is SharedSettingsDecodeResult.Success)
        assertEquals("rid-chunk", (decoded as SharedSettingsDecodeResult.Success).message.rid)
    }

    @Test
    fun staleChunkBufferIsSwept() {
        val msg = SharedSettingsMessage(
            op = SharedSettingsOps.SESSION_OPEN,
            pid = pairingId,
            rid = "rid-stale",
            role = SettingsPeerRole.ANDROID.wireValue
        )
        val frames = SharedSettingsCodec.encodeFrames(msg, testKeyHex, maxPacketBytes = 120, transferIdHex = "cafebabe")
        assertTrue(frames.size >= 2)

        val reassembler = SharedSettingsReassembler()
        assertNull(reassembler.ingest(frames[0], nowMs = 1_000L))
        // After > 5000ms expiry, completing frame must not reassemble the stale buffer.
        assertNull(reassembler.ingest(frames.last(), nowMs = 10_000L))
    }

    @Test
    fun wrongKeyAndPairingIdRejected() {
        val msg = SharedSettingsMessage(
            op = SharedSettingsOps.UPDATE_REQ,
            pid = pairingId,
            rid = "rid-auth",
            role = SettingsPeerRole.ANDROID.wireValue
        )
        val frames = SharedSettingsCodec.encodeFrames(msg, testKeyHex, maxPacketBytes = 512)
        val payload = SharedSettingsReassembler().ingest(frames.first())!!

        assertEquals(
            SharedSettingsDecodeResult.DecryptionFailed,
            SharedSettingsCodec.decodeMessage(payload, otherKeyHex, pairingId)
        )
        assertEquals(
            SharedSettingsDecodeResult.PairingIdMismatch,
            SharedSettingsCodec.decodeMessage(payload, testKeyHex, "different-pair")
        )
    }

    @Test
    fun unknownFieldsIgnoredForForwardCompatibility() {
        val json = """{"sv":1,"op":"snapshot_changed","pid":"$pairingId","rid":"r9","role":"mac","ts":123,"futureField":"ok","snap":{"rev":4,"off":true,"futureToggle":123}}"""
        val b64 = SharedSettingsCodec.sealBase64(json.toByteArray(Charsets.UTF_8), testKeyHex)
        val decoded = SharedSettingsCodec.decodeMessage(b64, testKeyHex, pairingId)
        assertTrue(decoded is SharedSettingsDecodeResult.Success)
        val msg = (decoded as SharedSettingsDecodeResult.Success).message
        assertEquals(4L, msg.snap?.rev)
        assertTrue(msg.snap?.off == true)
    }
}
