package com.bunty.clipsync

import com.bunty.clipsync.cloud.CloudStagedPart
import com.bunty.clipsync.cloud.CloudTransferCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SettingsLogicTest {

    @Test
    fun regionConfigValidatesApiKeyFormat() {
        assertFalse("38-char truncated key must be rejected", RegionConfig.hasValidUsApiKey())
        assertFalse(RegionConfig.isValidApiKey(""))
        assertFalse(RegionConfig.isValidApiKey("AIza" + "x".repeat(34)))
        assertFalse(RegionConfig.isValidApiKey("XXXX" + "x".repeat(35)))
        assertTrue(RegionConfig.isValidApiKey("AIza" + "x".repeat(35)))
    }

    @Test
    fun corruptedEnumStorageKeysFallbackSafely() {
        assertEquals(AutoCloudNetwork.WIFI_ONLY, AutoCloudNetwork.fromStorageKey(null))
        assertEquals(AutoCloudNetwork.WIFI_ONLY, AutoCloudNetwork.fromStorageKey(""))
        assertEquals(AutoCloudNetwork.WIFI_ONLY, AutoCloudNetwork.fromStorageKey("corrupted_value"))
        assertEquals(AutoCloudNetwork.WIFI_AND_MOBILE, AutoCloudNetwork.fromStorageKey("wifi_and_mobile"))

        assertEquals(UltraFastModePolicy.OFF, UltraFastModePolicy.fromStorageKey(null))
        assertEquals(UltraFastModePolicy.OFF, UltraFastModePolicy.fromStorageKey("invalid"))
        assertEquals(UltraFastModePolicy.ONCE, UltraFastModePolicy.fromStorageKey("once"))
        assertEquals(UltraFastModePolicy.ALWAYS_ON, UltraFastModePolicy.fromStorageKey("always_on"))
    }

    @Test
    fun githubUpdateVersionComparisonHandlesPrerelease() {
        assertTrue(GithubUpdateChecker.isVersionNewer("3.0.0", "3.0.1"))
        assertTrue(GithubUpdateChecker.isVersionNewer("v3.0.0", "v3.1.0"))
        assertTrue(GithubUpdateChecker.isVersionNewer("3.0.0-beta", "3.0.0"))
        assertTrue(GithubUpdateChecker.isVersionNewer("3.0.0-alpha", "3.0.0-beta"))
        assertFalse(GithubUpdateChecker.isVersionNewer("3.0.0", "3.0.0-beta"))
        assertFalse(GithubUpdateChecker.isVersionNewer("3.0.1", "3.0.0"))
        assertFalse(GithubUpdateChecker.isVersionNewer("3.0.0", "3.0.0"))
    }

    @Test
    fun reconcileStagedPartsCoalescesSegmentedToSingle() {
        val dir = Files.createTempDirectory("clsc1_reconcile_single").toFile()
        try {
            val seg1 = File(dir, "seg_1.clsc1").apply { writeBytes(ByteArray(400) { 1 }) }
            val seg2 = File(dir, "seg_2.clsc1").apply { writeBytes(ByteArray(250) { 2 }) }
            val staged = listOf(
                CloudStagedPart(2, seg2.absolutePath, 250L),
                CloudStagedPart(1, seg1.absolutePath, 400L)
            )
            val reconciled = CloudTransferCrypto.reconcileStagedPartsForUploadMode(
                stagedParts = staged,
                uploadMode = "single",
                expectedEncryptedSize = 650L,
                expectedTotalParts = 1,
                partSizeBytes = 650L,
                outputDir = dir
            )
            assertEquals(1, reconciled.size)
            assertEquals(650L, reconciled.first().byteSize)
            val merged = File(reconciled.first().filePath).readBytes()
            assertEquals(650, merged.size)
            assertEquals(1.toByte(), merged[0])
            assertEquals(1.toByte(), merged[399])
            assertEquals(2.toByte(), merged[400])
            assertEquals(2.toByte(), merged[649])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun reconcileStagedPartsReslicesSegmentsToMultipart() {
        val dir = Files.createTempDirectory("clsc1_reconcile_multi").toFile()
        try {
            val s1 = File(dir, "seg_1.clsc1").apply { writeBytes(ByteArray(400) { 10 }) }
            val s2 = File(dir, "seg_2.clsc1").apply { writeBytes(ByteArray(400) { 20 }) }
            val s3 = File(dir, "seg_3.clsc1").apply { writeBytes(ByteArray(200) { 30 }) }
            val staged = listOf(
                CloudStagedPart(1, s1.absolutePath, 400L),
                CloudStagedPart(2, s2.absolutePath, 400L),
                CloudStagedPart(3, s3.absolutePath, 200L)
            )
            val reconciled = CloudTransferCrypto.reconcileStagedPartsForUploadMode(
                stagedParts = staged,
                uploadMode = "multipart",
                expectedEncryptedSize = 1000L,
                expectedTotalParts = 2,
                partSizeBytes = 800L,
                outputDir = dir
            )
            assertEquals(2, reconciled.size)
            assertEquals(800L, reconciled[0].byteSize)
            assertEquals(200L, reconciled[1].byteSize)
            assertEquals(1000L, reconciled.sumOf { File(it.filePath).length() })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun reconcileStagedPartsRejectsSizeMismatch() {
        val dir = Files.createTempDirectory("clsc1_reconcile_bad").toFile()
        try {
            val seg1 = File(dir, "seg_1.clsc1").apply { writeBytes(ByteArray(100) { 1 }) }
            CloudTransferCrypto.reconcileStagedPartsForUploadMode(
                stagedParts = listOf(CloudStagedPart(1, seg1.absolutePath, 100L)),
                uploadMode = "single",
                expectedEncryptedSize = 200L,
                expectedTotalParts = 1,
                partSizeBytes = 200L,
                outputDir = dir
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
