import Foundation

/// Tracks rolling throughput (10-second window) separately from retries/packet-loss signals
/// for active LAN and Cloud transfers on macOS. Symmetric with Android TransferHealthMonitor.kt.
final class TransferHealthMonitor: @unchecked Sendable {
    static let shared = TransferHealthMonitor()

    enum HealthState: String, Sendable {
        case healthy
        case warmingUp
        case slowLink
        case unstableRetries
        case stalled
    }

    struct LowSpeedAlert: Identifiable, Sendable, Equatable {
        let id: String
        let transferId: String
        let fileName: String
        let direction: String
        let rollingBytesPerSec: Int64
        let estimatedRemainingSec: Int64
        let hasRetries: Bool
        let retryCountInWindow: Int

        init(
            transferId: String,
            fileName: String,
            direction: String,
            rollingBytesPerSec: Int64,
            estimatedRemainingSec: Int64,
            hasRetries: Bool,
            retryCountInWindow: Int
        ) {
            self.id = transferId
            self.transferId = transferId
            self.fileName = fileName
            self.direction = direction
            self.rollingBytesPerSec = rollingBytesPerSec
            self.estimatedRemainingSec = estimatedRemainingSec
            self.hasRetries = hasRetries
            self.retryCountInWindow = retryCountInWindow
        }
    }

    struct HealthSnapshot: Sendable {
        let transferId: String
        let rollingBytesPerSec: Int64
        let estimatedRemainingSec: Int64
        let secondsSinceLastByte: Double
        let retryCountInWindow: Int
        let state: HealthState
    }

    static let windowSeconds = 10
    static let warmupGraceSeconds: TimeInterval = 8.0
    static let minRemainingBytesForPrompt: Int64 = 5 * 1024 * 1024
    static let lowSpeedThresholdBps: Int64 = 150 * 1024
    static let lowSpeedMinEtaSec: Int64 = 90
    static let lowSpeedSustainedSeconds: TimeInterval = 12.0
    static let stallNoBytesSeconds: TimeInterval = 20.0
    static let resumeProgressThresholdBytes: Int64 = 128 * 1024

    private final class Tracker {
        let transferId: String
        var fileName: String
        var direction: String
        var totalBytes: Int64
        var lastCommittedBytes: Int64
        var buckets: [Int64]
        var currentBucketSec: Int64
        let startedAtSec: TimeInterval
        var lastByteAtSec: TimeInterval
        var totalSessionBytes: Int64 = 0
        var lowSpeedSinceSec: TimeInterval = 0
        var lowSpeedPromptShown = false
        var retryTimestampsSec: [TimeInterval] = []
        var genuineProgressFired = false

        init(transferId: String, fileName: String, direction: String, totalBytes: Int64, resumeOffset: Int64, nowSec: TimeInterval) {
            self.transferId = transferId
            self.fileName = fileName
            self.direction = direction
            self.totalBytes = max(0, totalBytes)
            self.lastCommittedBytes = max(0, resumeOffset)
            self.buckets = Array(repeating: 0, count: TransferHealthMonitor.windowSeconds)
            self.currentBucketSec = Int64(nowSec)
            self.startedAtSec = nowSec
            self.lastByteAtSec = nowSec
        }

        func advanceBuckets(nowSec: Int64) {
            let delta = nowSec - currentBucketSec
            if delta <= 0 { return }
            let win = Int64(TransferHealthMonitor.windowSeconds)
            if delta >= win {
                buckets = Array(repeating: 0, count: TransferHealthMonitor.windowSeconds)
            } else {
                var s = currentBucketSec + 1
                while s <= nowSec {
                    let idx = Int(((s % win) + win) % win)
                    buckets[idx] = 0
                    s += 1
                }
            }
            currentBucketSec = nowSec
        }

        func addBytes(_ deltaBytes: Int64, nowSec: TimeInterval) {
            guard deltaBytes > 0 else { return }
            let secInt = Int64(nowSec)
            advanceBuckets(nowSec: secInt)
            let win = Int64(TransferHealthMonitor.windowSeconds)
            let idx = Int(((secInt % win) + win) % win)
            buckets[idx] += deltaBytes
            lastByteAtSec = nowSec
            totalSessionBytes += deltaBytes
            lastCommittedBytes += deltaBytes
        }

        func rollingBps(nowSec: TimeInterval) -> Int64 {
            advanceBuckets(nowSec: Int64(nowSec))
            let sum = buckets.reduce(0, +)
            let elapsed = min(Double(TransferHealthMonitor.windowSeconds), max(0.5, nowSec - startedAtSec))
            return max(0, Int64(Double(sum) / elapsed))
        }
    }

    private let lock = NSLock()
    private var trackers: [String: Tracker] = [:]
    private var continueAnywayIds: Set<String> = []

    var onLowSpeedAlert: ((LowSpeedAlert) -> Void)?
    var onGenuineResumedProgress: ((String) -> Void)?
    var clockSeconds: () -> TimeInterval = { Date().timeIntervalSince1970 }

    init() {}

    func startSession(transferId: String, fileName: String, direction: String, totalBytes: Int64, resumeOffset: Int64 = 0) {
        let now = clockSeconds()
        lock.lock()
        trackers[transferId] = Tracker(
            transferId: transferId,
            fileName: fileName,
            direction: direction,
            totalBytes: totalBytes,
            resumeOffset: resumeOffset,
            nowSec: now
        )
        lock.unlock()
    }

    func recordBytesDelta(transferId: String, deltaBytes: Int64) {
        guard deltaBytes > 0 else { return }
        let now = clockSeconds()
        var fireProgress = false
        lock.lock()
        if let t = trackers[transferId] {
            t.addBytes(deltaBytes, nowSec: now)
            if !t.genuineProgressFired && t.totalSessionBytes >= Self.resumeProgressThresholdBytes {
                t.genuineProgressFired = true
                fireProgress = true
            }
        }
        let cb = fireProgress ? onGenuineResumedProgress : nil
        lock.unlock()
        cb?(transferId)
    }

    func recordAbsoluteBytes(transferId: String, currentTotal: Int64) {
        lock.lock()
        guard let t = trackers[transferId] else {
            lock.unlock()
            return
        }
        let delta = currentTotal - t.lastCommittedBytes
        lock.unlock()
        if delta > 0 {
            recordBytesDelta(transferId: transferId, deltaBytes: delta)
        }
    }

    func recordRetry(transferId: String) {
        let now = clockSeconds()
        lock.lock()
        if let t = trackers[transferId] {
            t.retryTimestampsSec.append(now)
            let cutoff = now - 30.0
            t.retryTimestampsSec.removeAll { $0 < cutoff }
        }
        lock.unlock()
    }

    func markContinueAnyway(transferId: String) {
        lock.lock()
        continueAnywayIds.insert(transferId)
        trackers[transferId]?.lowSpeedSinceSec = 0
        lock.unlock()
    }

    func hasContinueAnywayOverride(transferId: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return continueAnywayIds.contains(transferId)
    }

    func clearSession(transferId: String, clearOverride: Bool = false) {
        lock.lock()
        trackers.removeValue(forKey: transferId)
        if clearOverride {
            continueAnywayIds.remove(transferId)
        }
        lock.unlock()
    }

    func clearAll() {
        lock.lock()
        trackers.removeAll()
        continueAnywayIds.removeAll()
        lock.unlock()
    }

    func lastByteActivity(transferId: String) -> TimeInterval {
        lock.lock()
        defer { lock.unlock() }
        return trackers[transferId]?.lastByteAtSec ?? 0
    }

    func evaluate(transferId: String) -> HealthSnapshot? {
        let now = clockSeconds()
        var pendingAlert: LowSpeedAlert?
        var alertCb: ((LowSpeedAlert) -> Void)?

        lock.lock()
        guard let t = trackers[transferId] else {
            lock.unlock()
            return nil
        }
        let cutoff = now - 30.0
        t.retryTimestampsSec.removeAll { $0 < cutoff }
        let rollingBps = t.rollingBps(nowSec: now)
        let elapsed = now - t.startedAtSec
        let noByte = max(0, now - t.lastByteAtSec)
        let remaining = max(0, t.totalBytes - t.lastCommittedBytes)
        let etaSec: Int64 = rollingBps > 0 ? remaining / rollingBps : -1
        let retryCount = t.retryTimestampsSec.count

        let state: HealthState
        if elapsed < Self.warmupGraceSeconds {
            state = .warmingUp
        } else if noByte >= Self.stallNoBytesSeconds {
            state = .stalled
        } else if retryCount >= 3 {
            state = .unstableRetries
        } else if rollingBps > 0 && rollingBps < Self.lowSpeedThresholdBps && remaining >= Self.minRemainingBytesForPrompt {
            state = .slowLink
        } else {
            state = .healthy
        }

        if t.direction == "send",
           !t.lowSpeedPromptShown,
           !continueAnywayIds.contains(transferId),
           elapsed >= Self.warmupGraceSeconds,
           remaining >= Self.minRemainingBytesForPrompt,
           rollingBps > 0,
           rollingBps < Self.lowSpeedThresholdBps {
            if t.lowSpeedSinceSec == 0 {
                t.lowSpeedSinceSec = now
            } else if now - t.lowSpeedSinceSec >= Self.lowSpeedSustainedSeconds {
                t.lowSpeedPromptShown = true
                pendingAlert = LowSpeedAlert(
                    transferId: transferId,
                    fileName: t.fileName,
                    direction: t.direction,
                    rollingBytesPerSec: rollingBps,
                    estimatedRemainingSec: etaSec,
                    hasRetries: retryCount >= 2,
                    retryCountInWindow: retryCount
                )
                alertCb = onLowSpeedAlert
            }
        } else {
            t.lowSpeedSinceSec = 0
        }
        lock.unlock()

        if let pendingAlert, let alertCb {
            alertCb(pendingAlert)
        }

        return HealthSnapshot(
            transferId: transferId,
            rollingBytesPerSec: rollingBps,
            estimatedRemainingSec: etaSec,
            secondsSinceLastByte: noByte,
            retryCountInWindow: retryCount,
            state: state
        )
    }

    static func formatSpeed(_ bps: Int64, suffix: String = "") -> String {
        let base: String
        if bps >= 1_048_576 {
            base = String(format: "%.1f MB/s", Double(bps) / 1_048_576.0)
        } else if bps >= 1024 {
            base = String(format: "%.0f KB/s", Double(bps) / 1024.0)
        } else {
            base = "\(max(0, bps)) B/s"
        }
        return suffix.isEmpty ? base : "\(base) · \(suffix)"
    }
}
