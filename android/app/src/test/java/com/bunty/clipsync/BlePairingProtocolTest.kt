package com.bunty.clipsync

import com.google.gson.Gson
import com.google.gson.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BlePairingProtocolTest {

    @Test
    fun ecdhKeyAgreementRoundtripMatches() {
        val macKp = BlePairingProtocol.generateKeyPair()
        val androidKp = BlePairingProtocol.generateKeyPair()

        val macPubB64 = BlePairingProtocol.exportPublicKeyBase64(macKp.public)
        val androidPubB64 = BlePairingProtocol.exportPublicKeyBase64(androidKp.public)

        val importedMacPub = BlePairingProtocol.importPublicKey(macPubB64)
        val importedAndroidPub = BlePairingProtocol.importPublicKey(androidPubB64)
        assertNotNull(importedMacPub)
        assertNotNull(importedAndroidPub)

        val macSecret = BlePairingProtocol.computeSharedSecret(macKp.private, importedAndroidPub!!)
        val androidSecret = BlePairingProtocol.computeSharedSecret(androidKp.private, importedMacPub!!)
        assertNotNull(macSecret)
        assertNotNull(androidSecret)
        assertArrayEquals(macSecret, androidSecret)
    }

    @Test
    fun derivesExactCrossPlatformSwiftVector() {
        val fixedSecret = ByteArray(32) { (it + 1).toByte() }
        val fixedMacPub = "TEST_MAC_PUB_BASE64"
        val fixedAndroidPub = "TEST_ANDROID_PUB_BASE64"
        val fixedNonce = "AAECAwQFBgcICQoLDA0ODw=="
        val fixedSid = "a1b2c3d4"
        val fixedPid = "550e8400-e29b-41d4-a716-446655440000"
        val fixedMid = "mac-uuid-1234"
        val fixedReg = "IN"
        val fixedMode = "hybrid"

        val derived = BlePairingProtocol.deriveSessionKeys(
            sharedSecret = fixedSecret,
            macPubB64 = fixedMacPub,
            androidPubB64 = fixedAndroidPub,
            nonceB64 = fixedNonce,
            sid = fixedSid,
            pairingId = fixedPid,
            macDeviceId = fixedMid,
            region = fixedReg,
            syncMode = fixedMode
        )
        val macTag = BlePairingProtocol.computeMacConfirmTag(derived.confirmKey, fixedSid)
        val androidTag = BlePairingProtocol.computeAndroidConfirmTag(derived.confirmKey, fixedSid)

        assertEquals(
            "8C4701DBE3FC3E98B53A65D817373E4E08FC0C9B1B2EB0021FB4D317391389E5",
            derived.aesKeyHex
        )
        assertEquals("560546", derived.sasCode)
        assertEquals("560 546", derived.formattedSasCode)
        assertEquals("fBpNsKd9Um2fs2XSOBHfJXAEK1A1yhIt9SAQ+N3WnUY=", macTag)
        assertEquals("kXSLJlvhy/xDMJHOAPBiKnzg8dstohC9WEFM0OCC4OU=", androidTag)
        assertTrue(BlePairingProtocol.constantTimeEquals(macTag, macTag))
        assertFalse(BlePairingProtocol.constantTimeEquals(macTag, androidTag))
    }

    @Test
    fun tamperingWithModeOrMetadataBreaksKeysAndConfirmHmac() {
        val secret = ByteArray(32) { (it + 3).toByte() }
        val base = BlePairingProtocol.deriveSessionKeys(
            sharedSecret = secret,
            macPubB64 = "MAC_PUB",
            androidPubB64 = "AND_PUB",
            nonceB64 = "NONCE",
            sid = "sid12345",
            pairingId = "pid-1",
            macDeviceId = "mid-1",
            region = "IN",
            syncMode = "local"
        )
        val baseMacTag = BlePairingProtocol.computeMacConfirmTag(base.confirmKey, "sid12345")

        val tamperedMode = BlePairingProtocol.deriveSessionKeys(
            sharedSecret = secret,
            macPubB64 = "MAC_PUB",
            androidPubB64 = "AND_PUB",
            nonceB64 = "NONCE",
            sid = "sid12345",
            pairingId = "pid-1",
            macDeviceId = "mid-1",
            region = "IN",
            syncMode = "hybrid"
        )
        val tamperedPid = BlePairingProtocol.deriveSessionKeys(
            sharedSecret = secret,
            macPubB64 = "MAC_PUB",
            androidPubB64 = "AND_PUB",
            nonceB64 = "NONCE",
            sid = "sid12345",
            pairingId = "pid-2",
            macDeviceId = "mid-1",
            region = "IN",
            syncMode = "local"
        )
        val tamperedMid = BlePairingProtocol.deriveSessionKeys(
            sharedSecret = secret,
            macPubB64 = "MAC_PUB",
            androidPubB64 = "AND_PUB",
            nonceB64 = "NONCE",
            sid = "sid12345",
            pairingId = "pid-1",
            macDeviceId = "mid-evil",
            region = "IN",
            syncMode = "local"
        )
        val tamperedReg = BlePairingProtocol.deriveSessionKeys(
            sharedSecret = secret,
            macPubB64 = "MAC_PUB",
            androidPubB64 = "AND_PUB",
            nonceB64 = "NONCE",
            sid = "sid12345",
            pairingId = "pid-1",
            macDeviceId = "mid-1",
            region = "US",
            syncMode = "local"
        )

        listOf(tamperedMode, tamperedPid, tamperedMid, tamperedReg).forEach { tampered ->
            assertFalse(tampered.aesKeyHex == base.aesKeyHex)
            assertFalse(
                BlePairingProtocol.constantTimeEquals(
                    baseMacTag,
                    BlePairingProtocol.computeMacConfirmTag(tampered.confirmKey, "sid12345")
                )
            )
        }
    }

    @Test
    fun chunksAndReassemblesOutOfOrder() {
        val obj = JsonObject().apply {
            addProperty("t", "bp")
            addProperty("op", "offer")
            addProperty("sid", "a1b2c3d4")
            addProperty("mpub", "B".repeat(88))
            addProperty("nonce", "AAECAwQFBgcICQoLDA0ODw==")
            addProperty("mid", "mac-uuid-1234")
            addProperty("mname", "Bhanu's MacBook Pro")
            addProperty("pid", "550e8400-e29b-41d4-a716-446655440000")
            addProperty("reg", "IN")
            addProperty("mode", "hybrid")
        }
        val payload = Gson().toJson(obj).toByteArray(Charsets.UTF_8)

        val chunks = BlePairingProtocol.chunkPayload(payload, maxPayloadBytes = 64)
        assertTrue("Expected multiple chunks at 64B limit", chunks.size > 1)

        val reassembler = BlePairingChunkReassembler()
        var reconstructed: ByteArray? = null
        for (chunk in chunks.reversed()) {
            val result = reassembler.ingest(chunk)
            if (result != null) reconstructed = result
        }
        assertArrayEquals(payload, reconstructed)
    }

    @Test
    fun rejectsMalformedPublicKey() {
        assertNull(BlePairingProtocol.importPublicKey("AAAA"))
    }

    @Test
    fun duplicateChunksAreIdempotentAndReassembleCleanly() {
        val obj = JsonObject().apply {
            addProperty("t", "bp")
            addProperty("op", "hello")
            addProperty("sid", "deadbeef")
            addProperty("apub", "A".repeat(88))
        }
        val payload = Gson().toJson(obj).toByteArray(Charsets.UTF_8)
        val chunks = BlePairingProtocol.chunkPayload(payload, maxPayloadBytes = 64)
        assertTrue(chunks.size >= 2)

        val reassembler = BlePairingChunkReassembler()
        assertNull(reassembler.ingest(chunks[0], nowMs = 1_000L))
        // Duplicate chunk 0 must not falsely satisfy total count
        assertNull(reassembler.ingest(chunks[0], nowMs = 1_050L))
        for (i in 1 until chunks.size - 1) {
            assertNull(reassembler.ingest(chunks[i], nowMs = 1_100L))
        }
        val reconstructed = reassembler.ingest(chunks.last(), nowMs = 1_150L)
        assertArrayEquals(payload, reconstructed)
    }

    @Test
    fun expiredChunkBufferIsPruned() {
        val obj = JsonObject().apply {
            addProperty("t", "bp")
            addProperty("op", "offer")
            addProperty("sid", "cafebabe")
            addProperty("mpub", "M".repeat(88))
        }
        val payload = Gson().toJson(obj).toByteArray(Charsets.UTF_8)
        val chunks = BlePairingProtocol.chunkPayload(payload, maxPayloadBytes = 64)
        assertTrue(chunks.size >= 2)

        val reassembler = BlePairingChunkReassembler()
        assertNull(reassembler.ingest(chunks[0], nowMs = 1_000L))
        // After CHUNK_EXPIRY_MS (15_000ms), remaining chunks must not complete stale buffer
        assertNull(reassembler.ingest(chunks.last(), nowMs = 20_000L))
    }

    @Test
    fun unchunkedPacketAndInvalidTypesHandledCleanly() {
        val reassembler = BlePairingChunkReassembler()
        val confirm = """{"t":"bp","op":"confirm","sid":"a1b2c3d4","mac":"abc="}""".toByteArray(Charsets.UTF_8)
        assertArrayEquals(confirm, reassembler.ingest(confirm))

        val settingsFrame = """{"type":"ss","v":1,"p":"xyz"}""".toByteArray(Charsets.UTF_8)
        assertNull(reassembler.ingest(settingsFrame))
        assertNull(reassembler.ingest("not json".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun hmacRejectsSwappedRolesAndWrongSession() {
        val secret = ByteArray(32) { (it + 7).toByte() }
        val derived = BlePairingProtocol.deriveSessionKeys(
            sharedSecret = secret,
            macPubB64 = "MAC_PUB",
            androidPubB64 = "AND_PUB",
            nonceB64 = "NONCE",
            sid = "sid12345",
            pairingId = "pid-1",
            macDeviceId = "mid-1",
            region = "IN",
            syncMode = "hybrid"
        )
        val macTag = BlePairingProtocol.computeMacConfirmTag(derived.confirmKey, "sid12345")
        val androidTag = BlePairingProtocol.computeAndroidConfirmTag(derived.confirmKey, "sid12345")
        val wrongSidTag = BlePairingProtocol.computeMacConfirmTag(derived.confirmKey, "othersid")

        assertFalse(BlePairingProtocol.constantTimeEquals(macTag, androidTag))
        assertFalse(BlePairingProtocol.constantTimeEquals(macTag, wrongSidTag))
        assertTrue(BlePairingProtocol.constantTimeEquals(macTag, macTag))
    }
}
