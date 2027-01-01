package com.bunty.clipsync

import android.content.Context
import android.util.Log
import com.bunty.clipsync.cloud.CloudTransferCoordinator
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ownership-aware storage cleaner for ClipSync's internal transfer and clipboard staging directories.
 *
 * Guarantees:
 * - Only operates on ClipSync-owned subdirectories inside `context.filesDir` and `context.cacheDir`.
 * - Never touches user-selected original files or any artifact owned by an active, queued, paused,
 *   or currently staging transfer.
 * - Safe to invoke repeatedly (idempotent, guarded against concurrent sweeps, non-blocking).
 */
object TransferStorageCleaner {

    private const val TAG = "TransferStorageCleaner"
    private const val RUNTIME_GRACE_MS = 60_000L
    private const val STAGED_TTL_MS = 24L * 60 * 60 * 1000L
    private const val CLIPBOARD_RUNTIME_TTL_MS = 60L * 60 * 1000L
    private const val CLIPBOARD_COLD_START_TTL_MS = 5L * 60 * 1000L
    private const val CLOUD_STATE_FILE_NAME = "cloud_state.json"

    private val sweepInProgress = AtomicBoolean(false)

    data class CleanupReport(
        val filesDeleted: Int = 0,
        val bytesFreed: Long = 0L
    )

    fun cleanupOrphanedStorageAsync(context: Context, isColdStart: Boolean = false) {
        val appCtx = context.applicationContext ?: context
        if (!sweepInProgress.compareAndSet(false, true)) return
        Thread {
            try {
                cleanupOrphanedStorage(appCtx, isColdStart = isColdStart)
            } catch (e: Exception) {
                Log.w(TAG, "Storage cleanup sweep failed: ${e.message}", e)
            } finally {
                sweepInProgress.set(false)
            }
        }.apply {
            name = "clipsync-storage-cleanup"
            isDaemon = true
            start()
        }
    }

    internal fun cleanupOrphanedStorage(
        context: Context,
        isColdStart: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): CleanupReport {
        val trackedIds = buildTrackedTransferIds(context)
        val trackedSafeIds = trackedIds.map { safeKey(it) }.toSet()
        val inFlightStagingIds = LocalSyncManager.getInFlightStagingIds()
        val cancelledIds = LocalSyncManager.getCancelledTransferIdsSnapshot()
        val cancelledSafeIds = cancelledIds.map { safeKey(it) }.toSet()

        return cleanupDirectories(
            filesDir = context.filesDir,
            cacheDir = context.cacheDir,
            trackedIds = trackedIds,
            trackedSafeIds = trackedSafeIds,
            inFlightStagingIds = inFlightStagingIds,
            cancelledIds = cancelledIds,
            cancelledSafeIds = cancelledSafeIds,
            isColdStart = isColdStart,
            nowMs = nowMs
        )
    }

    /**
     * Pure directory-level sweep entry point (also directly unit-testable with temp directories).
     */
    internal fun cleanupDirectories(
        filesDir: File,
        cacheDir: File,
        trackedIds: Set<String>,
        trackedSafeIds: Set<String>,
        inFlightStagingIds: Set<String>,
        cancelledIds: Set<String>,
        cancelledSafeIds: Set<String>,
        isColdStart: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): CleanupReport {
        val canonicalFilesDir = runCatching { filesDir.canonicalFile }.getOrElse { filesDir }
        val canonicalCacheDir = runCatching { cacheDir.canonicalFile }.getOrElse { cacheDir }
        val graceMs = if (isColdStart) 0L else RUNTIME_GRACE_MS

        var filesDeleted = 0
        var bytesFreed = 0L

        fun deleteGuarded(target: File, allowedRoot: File) {
            runCatching {
                val canonicalTarget = target.canonicalFile
                if (!canonicalTarget.toPath().startsWith(allowedRoot.toPath()) || canonicalTarget == allowedRoot) {
                    Log.w(TAG, "Refusing to delete path outside allowed root: ${target.path}")
                    return
                }
                val (count, size) = measureFileTree(canonicalTarget)
                val deleted = if (canonicalTarget.isDirectory) {
                    canonicalTarget.deleteRecursively()
                } else {
                    canonicalTarget.delete()
                }
                if (deleted) {
                    filesDeleted += count
                    bytesFreed += size
                } else if (canonicalTarget.exists()) {
                    Log.w(TAG, "Failed to delete orphaned artifact: ${canonicalTarget.path}")
                }
            }.onFailure { err ->
                Log.w(TAG, "Error deleting ${target.path}: ${err.message}")
            }
        }

        // 1. Outgoing staged sources: filesDir/transfer_sources/
        val transferSourcesDir = File(canonicalFilesDir, "transfer_sources")
        if (transferSourcesDir.isDirectory) {
            transferSourcesDir.listFiles()?.forEach { file ->
                val name = file.name
                val ageMs = (nowMs - file.lastModified()).coerceAtLeast(0L)
                when {
                    name.endsWith(".source.tmp") -> {
                        val id = name.removeSuffix(".source.tmp")
                        val isActiveStaging = id in inFlightStagingIds
                        if (!isActiveStaging && (isColdStart || id in cancelledIds || ageMs >= graceMs)) {
                            deleteGuarded(file, canonicalFilesDir)
                        }
                    }
                    name.endsWith(".source") -> {
                        val id = name.removeSuffix(".source")
                        val isCancelled = id in cancelledIds
                        val isOrphan = id !in trackedIds && id !in inFlightStagingIds
                        if (isCancelled || (isOrphan && ageMs >= graceMs) || (isOrphan && ageMs >= STAGED_TTL_MS)) {
                            deleteGuarded(file, canonicalFilesDir)
                        }
                    }
                    else -> {
                        if (ageMs >= STAGED_TTL_MS) {
                            deleteGuarded(file, canonicalFilesDir)
                        }
                    }
                }
            }
        }

        // 2. Cloud upload/download segment staging: filesDir/cloud_staging/
        val cloudStagingDir = File(canonicalFilesDir, "cloud_staging")
        if (cloudStagingDir.isDirectory) {
            cloudStagingDir.listFiles()?.forEach { entry ->
                val name = entry.name
                val ageMs = (nowMs - entry.lastModified()).coerceAtLeast(0L)
                if (name == CLOUD_STATE_FILE_NAME) return@forEach
                if (name == "$CLOUD_STATE_FILE_NAME.tmp") {
                    if (isColdStart || ageMs >= graceMs) {
                        deleteGuarded(entry, canonicalFilesDir)
                    }
                    return@forEach
                }
                val isCancelled = name in cancelledIds || name in cancelledSafeIds
                val isTracked = name in trackedIds || name in trackedSafeIds
                if (isCancelled || (!isTracked && ageMs >= graceMs) || ageMs >= STAGED_TTL_MS) {
                    deleteGuarded(entry, canonicalFilesDir)
                }
            }
        }

        // 3. Incoming LAN/Cloud partial receive staging: filesDir/staged_transfers/ & filesDir/incoming_folders/
        listOf("staged_transfers", "incoming_folders").forEach { dirName ->
            val dir = File(canonicalFilesDir, dirName)
            if (!dir.isDirectory) return@forEach
            dir.listFiles()?.forEach { entry ->
                val name = entry.name
                val ageMs = (nowMs - entry.lastModified()).coerceAtLeast(0L)
                val baseKey = when {
                    name.endsWith(".meta.json.tmp") -> name.removeSuffix(".meta.json.tmp")
                    name.endsWith(".meta.json") -> name.removeSuffix(".meta.json")
                    name.endsWith(".part") -> name.removeSuffix(".part")
                    else -> name
                }
                val isTempMeta = name.endsWith(".meta.json.tmp")
                val isCancelled = baseKey in cancelledIds || baseKey in cancelledSafeIds
                val isTracked = baseKey in trackedIds || baseKey in trackedSafeIds
                if (isTempMeta && (isColdStart || ageMs >= graceMs)) {
                    deleteGuarded(entry, canonicalFilesDir)
                } else if (isCancelled || (!isTracked && ageMs >= graceMs) || ageMs >= STAGED_TTL_MS) {
                    deleteGuarded(entry, canonicalFilesDir)
                }
            }
        }

        // 4. Transient cache files: cacheDir/clip_img_*, cacheDir/share_*, cacheDir/clipboard_images/, cacheDir/clipboard_text/
        if (canonicalCacheDir.isDirectory) {
            canonicalCacheDir.listFiles { file ->
                val n = file.name
                file.isFile && (n.startsWith("clip_img_") || n.startsWith("share_"))
            }?.forEach { file ->
                val ageMs = (nowMs - file.lastModified()).coerceAtLeast(0L)
                if (isColdStart || ageMs >= CLIPBOARD_RUNTIME_TTL_MS) {
                    deleteGuarded(file, canonicalCacheDir)
                }
            }

            val clipboardTtl = if (isColdStart) CLIPBOARD_COLD_START_TTL_MS else CLIPBOARD_RUNTIME_TTL_MS
            listOf("clipboard_images", "clipboard_text").forEach { subDirName ->
                val subDir = File(canonicalCacheDir, subDirName)
                if (!subDir.isDirectory) return@forEach
                subDir.listFiles()?.forEach { file ->
                    val ageMs = (nowMs - file.lastModified()).coerceAtLeast(0L)
                    if (ageMs >= clipboardTtl) {
                        deleteGuarded(file, canonicalCacheDir)
                    }
                }
            }
        }

        if (filesDeleted > 0) {
            Log.i(
                TAG,
                "Cleaned $filesDeleted orphaned artifact(s), freed ${LocalSyncManager.formatByteSize(bytesFreed)} (coldStart=$isColdStart)"
            )
        }
        return CleanupReport(filesDeleted = filesDeleted, bytesFreed = bytesFreed)
    }

    private fun buildTrackedTransferIds(context: Context): Set<String> {
        val ids = LinkedHashSet<String>()
        ids += LocalSyncManager.getTrackedTransferIds()
        ids += CloudTransferCoordinator.getActiveCloudTransferIds(context)
        AndroidTcpReceiver.getActiveTransferId()?.let { ids += it }
        return ids
    }

    private fun safeKey(transferId: String): String =
        transferId.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun measureFileTree(file: File): Pair<Int, Long> {
        if (!file.exists()) return 0 to 0L
        if (file.isFile) return 1 to file.length().coerceAtLeast(0L)
        var count = 0
        var totalBytes = 0L
        file.walkTopDown().forEach { node ->
            if (node.isFile) {
                count++
                totalBytes += node.length().coerceAtLeast(0L)
            }
        }
        return count.coerceAtLeast(1) to totalBytes
    }
}
