package com.bunty.clipsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TransferStorageCleanerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun coldStart_deletesOrphansAndCancelled_preservesActiveAndStateFile() {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val now = System.currentTimeMillis()

        // 1. transfer_sources
        val sourcesDir = File(filesDir, "transfer_sources").apply { mkdirs() }
        val activeSource = File(sourcesDir, "tx-active.source").apply { writeBytes(ByteArray(128)) }
        val cancelledSource = File(sourcesDir, "tx-cancelled.source").apply { writeBytes(ByteArray(256)) }
        val orphanSource = File(sourcesDir, "tx-orphan.source").apply { writeBytes(ByteArray(512)) }
        val abandonedTmp = File(sourcesDir, "tx-crashed.source.tmp").apply { writeBytes(ByteArray(64)) }

        // 2. cloud_staging
        val cloudDir = File(filesDir, "cloud_staging").apply { mkdirs() }
        val stateFile = File(cloudDir, "cloud_state.json").apply { writeText("{}") }
        val activeCloud = File(cloudDir, "tx-active").apply { mkdirs() }
        val activeCloudSeg = File(activeCloud, "seg_1.clsc1").apply { writeBytes(ByteArray(1024)) }
        val orphanCloud = File(cloudDir, "tx-orphan-cloud").apply { mkdirs() }
        File(orphanCloud, "seg_1.clsc1").writeBytes(ByteArray(2048))

        // 3. staged_transfers
        val stagedDir = File(filesDir, "staged_transfers").apply { mkdirs() }
        val activePart = File(stagedDir, "tx-active.part").apply { writeBytes(ByteArray(300)) }
        val orphanPart = File(stagedDir, "tx-orphan-rx.part").apply { writeBytes(ByteArray(400)) }
        val orphanMeta = File(stagedDir, "tx-orphan-rx.meta.json").apply { writeText("{}") }

        // 4. cacheDir clipboard staging
        val clipImgDir = File(cacheDir, "clipboard_images").apply { mkdirs() }
        val oldClipImg = File(clipImgDir, "clip_img_old.png").apply {
            writeBytes(ByteArray(100))
            setLastModified(now - 10 * 60 * 1000L) // 10 min old > 5 min cold-start TTL
        }
        val freshClipImg = File(clipImgDir, "clip_img_fresh.png").apply {
            writeBytes(ByteArray(100))
            setLastModified(now - 10_000L) // 10s old
        }
        val topLevelShare = File(cacheDir, "share_temp.bin").apply { writeBytes(ByteArray(50)) }

        val report = TransferStorageCleaner.cleanupDirectories(
            filesDir = filesDir,
            cacheDir = cacheDir,
            trackedIds = setOf("tx-active"),
            trackedSafeIds = setOf("tx-active"),
            inFlightStagingIds = emptySet(),
            cancelledIds = setOf("tx-cancelled"),
            cancelledSafeIds = setOf("tx-cancelled"),
            isColdStart = true,
            nowMs = now
        )

        // Preserved
        assertTrue("Active source must stay", activeSource.exists())
        assertTrue("cloud_state.json must stay", stateFile.exists())
        assertTrue("Active cloud segment must stay", activeCloudSeg.exists())
        assertTrue("Active incoming part must stay", activePart.exists())
        assertTrue("Fresh clipboard image must stay", freshClipImg.exists())

        // Deleted
        assertFalse("Cancelled source must be deleted", cancelledSource.exists())
        assertFalse("Orphan source must be deleted", orphanSource.exists())
        assertFalse("Abandoned tmp must be deleted", abandonedTmp.exists())
        assertFalse("Orphan cloud dir must be deleted", orphanCloud.exists())
        assertFalse("Orphan incoming part must be deleted", orphanPart.exists())
        assertFalse("Orphan incoming meta must be deleted", orphanMeta.exists())
        assertFalse("Old clipboard image must be deleted", oldClipImg.exists())
        assertFalse("Top-level share cache must be deleted", topLevelShare.exists())

        assertTrue("Should free bytes", report.bytesFreed >= (256 + 512 + 64 + 2048 + 400 + 100 + 50))

        // Idempotent second pass
        val second = TransferStorageCleaner.cleanupDirectories(
            filesDir = filesDir,
            cacheDir = cacheDir,
            trackedIds = setOf("tx-active"),
            trackedSafeIds = setOf("tx-active"),
            inFlightStagingIds = emptySet(),
            cancelledIds = setOf("tx-cancelled"),
            cancelledSafeIds = setOf("tx-cancelled"),
            isColdStart = true,
            nowMs = now
        )
        assertEquals(0, second.filesDeleted)
        assertEquals(0L, second.bytesFreed)
    }

    @Test
    fun runtimeSweep_respectsInFlightStagingAndGraceWindow() {
        val filesDir = tempFolder.newFolder("files_rt")
        val cacheDir = tempFolder.newFolder("cache_rt")
        val now = System.currentTimeMillis()

        val sourcesDir = File(filesDir, "transfer_sources").apply { mkdirs() }
        val inFlightTmp = File(sourcesDir, "tx-staging.source.tmp").apply {
            writeBytes(ByteArray(128))
            setLastModified(now - 120_000L)
        }
        val brandNewUntracked = File(sourcesDir, "tx-new.source").apply {
            writeBytes(ByteArray(128))
            setLastModified(now - 5_000L) // within 60s runtime grace
        }
        val staleUntracked = File(sourcesDir, "tx-stale.source").apply {
            writeBytes(ByteArray(128))
            setLastModified(now - 120_000L) // older than 60s grace
        }

        TransferStorageCleaner.cleanupDirectories(
            filesDir = filesDir,
            cacheDir = cacheDir,
            trackedIds = emptySet(),
            trackedSafeIds = emptySet(),
            inFlightStagingIds = setOf("tx-staging"),
            cancelledIds = emptySet(),
            cancelledSafeIds = emptySet(),
            isColdStart = false,
            nowMs = now
        )

        assertTrue("In-flight tmp must be preserved", inFlightTmp.exists())
        assertTrue("Fresh file within grace window must be preserved", brandNewUntracked.exists())
        assertFalse("Stale untracked file must be deleted", staleUntracked.exists())
    }
}
