package com.bunty.clipsync

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks rolling throughput (10-second window) separately from retries/packet-loss signals
 * for active LAN and Cloud transfers. Pure JVM so unit tests run without Robolectric.
 */
object TransferHealthMonitor {

    enum class HealthState {
        HEALTHY,
        WARMING_UP,
        SLOW_LINK,
        UNSTABLE_RETRIES,
        STALLED
    }

    data class LowSpeedAlert(
        val transferId: String,
        val fileName: String,
        val direction: String,
        val rollingBytesPerSec: Long,
        val estimatedRemainingSec: Long,
        val hasRetries: Boolean,
        val retryCountInWindow: Int
    )

    data class HealthSnapshot(
        val transferId: String,
        val rollingBytesPerSec: Long,
        val estimatedRemainingSec: Long,
        val secondsSinceLastByte: Double,
        val retryCountInWindow: Int,
        val state: HealthState
    )

    const val WINDOW_SECONDS = 10
    const val WARMUP_GRACE_MS = 8_000L
    const val MIN_REMAINING_BYTES_FOR_PROMPT = 5L * 1024L * 1024L // 5 MiB
    const val LOW_SPEED_THRESHOLD_BPS = 150L * 1024L // 150 KiB/s
    const val LOW_SPEED_MIN_ETA_SEC = 90L
    const val LOW_SPEED_SUSTAINED_MS = 12_000L
    const val STALL_NO_BYTES_MS = 20_000L
    const val RESUME_PROGRESS_THRESHOLD_BYTES = 128L * 1024L // 128 KiB

    private class Tracker(
        val transferId: String,
        @Volatile var fileName: String,
        @Volatile var direction: String,
        @Volatile var totalBytes: Long,
        @Volatile var startOffset: Long,
        nowMs: Long
    ) {
        val buckets = LongArray(WINDOW_SECONDS)
        var currentBucketSec: Long = nowMs / 1000L
        val startedAtMs: Long = nowMs
        val lastByteAtMs = AtomicLong(nowMs)
        val totalSessionBytes = AtomicLong(0L)
        val lowSpeedSinceMs = AtomicLong(0L)
        val retryTimestampsMs = ArrayDeque<Long>()
        @Volatile var lastCommittedBytes: Long = startOffset
        @Volatile var lowSpeedPromptShown: Boolean = false
        val activeRetries = AtomicInteger(0)

        @Synchronized
        fun advanceBuckets(nowSec: Long) {
            val delta = nowSec - currentBucketSec
            if (delta <= 0) return
            if (delta >= WINDOW_SECONDS) {
                buckets.fill(0L)
            } else {
                var s = currentBucketSec + 1
                while (s <= nowSec) {
                    val idx = ((s % WINDOW_SECONDS) + WINDOW_SECONDS).toInt() % WINDOW_SECONDS
                    buckets[idx] = 0L
                    s++
                }
            }
            currentBucketSec = nowSec
        }

        @Synchronized
        fun addBytes(deltaBytes: Long, nowMs: Long) {
            if (deltaBytes <= 0L) return
            val nowSec = nowMs / 1000L
            advanceBuckets(nowSec)
            val idx = ((nowSec % WINDOW_SECONDS) + WINDOW_SECONDS).toInt() % WINDOW_SECONDS
            buckets[idx] += deltaBytes
            lastByteAtMs.set(nowMs)
            totalSessionBytes.addAndGet(deltaBytes)
            lastCommittedBytes += deltaBytes
        }

        @Synchronized
        fun recordRetry(nowMs: Long) {
            retryTimestampsMs.addLast(nowMs)
            activeRetries.incrementAndGet()
            pruneRetries(nowMs)
        }

        @Synchronized
        fun pruneRetries(nowMs: Long) {
            val cutoff = nowMs - 30_000L
            while (retryTimestampsMs.isNotEmpty() && retryTimestampsMs.first() < cutoff) {
                retryTimestampsMs.removeFirst()
            }
        }

        @Synchronized
        fun computeRollingBps(nowMs: Long): Long {
            val nowSec = nowMs / 1000L
            advanceBuckets(nowSec)
            var sum = 0L
            for (b in buckets) sum += b
            val elapsedWindowSec = ((nowMs - startedAtMs) / 1000.0)
                .coerceIn(0.5, WINDOW_SECONDS.toDouble())
            return (sum / elapsedWindowSec).toLong().coerceAtLeast(0L)
        }
    }

    private val trackers = ConcurrentHashMap<String, Tracker>()
    private val continueAnywayIds = ConcurrentHashMap.newKeySet<String>()

    var onLowSpeedAlert: ((LowSpeedAlert) -> Unit)? = null
    var onGenuineResumedProgress: ((String) -> Unit)? = null
    private val genuineProgressFired = ConcurrentHashMap.newKeySet<String>()

    /** Injectable clock for deterministic unit testing. */
    @Volatile var clockMs: () -> Long = { System.currentTimeMillis() }

    fun startSession(
        transferId: String,
        fileName: String,
        direction: String,
        totalBytes: Long,
        resumeOffset: Long = 0L
    ) {
        val now = clockMs()
        genuineProgressFired.remove(transferId)
        trackers[transferId] = Tracker(
            transferId = transferId,
            fileName = fileName,
            direction = direction,
            totalBytes = totalBytes.coerceAtLeast(0L),
            startOffset = resumeOffset.coerceAtLeast(0L),
            nowMs = now
        )
    }

    fun recordBytesDelta(transferId: String, deltaBytes: Long) {
        if (deltaBytes <= 0L) return
        val t = trackers[transferId] ?: return
        val now = clockMs()
        t.addBytes(deltaBytes, now)
        checkGenuineProgress(t)
    }

    fun recordAbsoluteBytes(transferId: String, currentTotalBytesSentOrRecv: Long) {
        val t = trackers[transferId] ?: return
        val delta = currentTotalBytesSentOrRecv - t.lastCommittedBytes
        if (delta > 0L) {
            recordBytesDelta(transferId, delta)
        }
    }

    private fun checkGenuineProgress(t: Tracker) {
        if (t.totalSessionBytes.get() >= RESUME_PROGRESS_THRESHOLD_BYTES &&
            genuineProgressFired.add(t.transferId)
        ) {
            onGenuineResumedProgress?.invoke(t.transferId)
        }
    }

    fun recordRetry(transferId: String) {
        val t = trackers[transferId] ?: return
        t.recordRetry(clockMs())
    }

    fun markContinueAnyway(transferId: String) {
        continueAnywayIds.add(transferId)
        trackers[transferId]?.lowSpeedSinceMs?.set(0L)
    }

    fun hasContinueAnywayOverride(transferId: String): Boolean =
        continueAnywayIds.contains(transferId)

    fun clearSession(transferId: String, clearOverride: Boolean = false) {
        trackers.remove(transferId)
        genuineProgressFired.remove(transferId)
        if (clearOverride) {
            continueAnywayIds.remove(transferId)
        }
    }

    fun clearAll() {
        trackers.clear()
        genuineProgressFired.clear()
        continueAnywayIds.clear()
    }

    fun formatSpeedString(bps: Long, suffix: String = ""): String {
        val base = when {
            bps >= 1_048_576L -> String.format(java.util.Locale.US, "%.1f MB/s", bps / 1_048_576.0)
            bps >= 1024L -> String.format(java.util.Locale.US, "%.0f KB/s", bps / 1024.0)
            else -> "${bps.coerceAtLeast(0L)} B/s"
        }
        return if (suffix.isEmpty()) base else "$base · $suffix"
    }

    fun evaluate(transferId: String): HealthSnapshot? {
        val t = trackers[transferId] ?: return null
        val now = clockMs()
        t.pruneRetries(now)
        val rollingBps = t.computeRollingBps(now)
        val elapsedMs = now - t.startedAtMs
        val noByteMs = (now - t.lastByteAtMs.get()).coerceAtLeast(0L)
        val remainingBytes = (t.totalBytes - t.lastCommittedBytes).coerceAtLeast(0L)
        val etaSec = if (rollingBps > 0L) remainingBytes / rollingBps else Long.MAX_VALUE
        val retryCount = t.retryTimestampsMs.size

        val state = when {
            elapsedMs < WARMUP_GRACE_MS -> HealthState.WARMING_UP
            noByteMs >= STALL_NO_BYTES_MS -> HealthState.STALLED
            retryCount >= 3 -> HealthState.UNSTABLE_RETRIES
            rollingBps in 1 until LOW_SPEED_THRESHOLD_BPS && remainingBytes >= MIN_REMAINING_BYTES_FOR_PROMPT ->
                HealthState.SLOW_LINK
            else -> HealthState.HEALTHY
        }

        // Low-speed upload prompt trigger (only for uploads, never dead stalls, respects override).
        if (t.direction == "send" &&
            !t.lowSpeedPromptShown &&
            !continueAnywayIds.contains(transferId) &&
            elapsedMs >= WARMUP_GRACE_MS &&
            remainingBytes >= MIN_REMAINING_BYTES_FOR_PROMPT &&
            rollingBps in 1 until LOW_SPEED_THRESHOLD_BPS
        ) {
            val since = t.lowSpeedSinceMs.compareAndSet(0L, now).let { t.lowSpeedSinceMs.get() }
            if (since > 0L && now - since >= LOW_SPEED_SUSTAINED_MS) {
                t.lowSpeedPromptShown = true
                onLowSpeedAlert?.invoke(
                    LowSpeedAlert(
                        transferId = transferId,
                        fileName = t.fileName,
                        direction = t.direction,
                        rollingBytesPerSec = rollingBps,
                        estimatedRemainingSec = etaSec,
                        hasRetries = retryCount >= 2,
                        retryCountInWindow = retryCount
                    )
                )
            }
        } else {
            t.lowSpeedSinceMs.set(0L)
        }

        return HealthSnapshot(
            transferId = transferId,
            rollingBytesPerSec = rollingBps,
            estimatedRemainingSec = if (etaSec == Long.MAX_VALUE) -1L else etaSec,
            secondsSinceLastByte = noByteMs / 1000.0,
            retryCountInWindow = retryCount,
            state = state
        )
    }

    fun getLastByteActivityMs(transferId: String): Long =
        trackers[transferId]?.lastByteAtMs?.get() ?: 0L

    fun activeTransferIds(): Set<String> = trackers.keys.toSet()
}
