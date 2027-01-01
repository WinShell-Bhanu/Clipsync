import Foundation
import UserNotifications
import os

/// Lightweight stall watchdog that runs ONLY while a transfer is active on macOS.
/// Probes Android over BLE reconciliation before ever surfacing an internal-stall alert.
final class TransferStallDetector: @unchecked Sendable {
    static let shared = TransferStallDetector()

    struct InternalStallAlert: Identifiable, Sendable, Equatable {
        let id: String
        let transferId: String
        let fileName: String
        let diagnosticSummary: String
    }

    private let logger = Logger(subsystem: "com.OP.ClipSync", category: "TransferStallDetector")
    private var monitorTask: Task<Void, Never>?
    private var snoozedUntil: TimeInterval = 0
    private var lastProbeAt: TimeInterval = 0
    private var lastReconcileAt: TimeInterval = 0
    private var probeFailures = 0
    private var observedKey: String?
    private var lastProgressValue: Double = -1
    private var lastProgressChangeAt: TimeInterval = 0
    private var lastByteActivity: TimeInterval = 0

    private init() {}

    func ensureStarted() {
        guard monitorTask == nil else { return }
        monitorTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 2_000_000_000)
                await self?.tick()
            }
        }
    }

    func snooze() {
        snoozedUntil = ProcessInfo.processInfo.systemUptime + 45.0
    }

    func reset() {
        observedKey = nil
        lastProgressValue = -1
        lastProgressChangeAt = 0
        probeFailures = 0
        lastProbeAt = 0
        lastByteActivity = 0
    }

    @MainActor
    private func tick() async {
        let server = ClipSyncServer.shared
        guard server.hasMonitorableTransfer() else {
            reset()
            if server.internalStallAlert != nil {
                server.dismissInternalStallAlert()
            }
            return
        }

        let now = ProcessInfo.processInfo.systemUptime
        let transferId = server.activeTransferIdForMonitoring()
        let fileName = server.currentTransferFileName ?? "File"

        if WakeupReceiver.shared.hasAndroidSubscriber && now - lastReconcileAt >= 8.0 {
            lastReconcileAt = now
            let ids = transferId.map { [$0] } ?? []
            _ = await TransferReconciliationManager.shared.requestReconciliation(transferIds: ids, reason: "active_heartbeat")
        }

        if now < snoozedUntil { return }

        guard let transferId else { return }
        let currentKey = "\(transferId):\(server.isSendingFile ? "s" : "r"):\(server.isCloudTransferActive ? "c" : "l")"
        let currentProgress = server.isSendingFile ? server.sendFileProgress : server.transferProgress

        let lastByte = TransferHealthMonitor.shared.lastByteActivity(transferId: transferId)
        if currentKey != observedKey || currentProgress > lastProgressValue || lastByte > lastByteActivity {
            observedKey = currentKey
            lastProgressValue = currentProgress
            lastByteActivity = lastByte
            lastProgressChangeAt = now
            probeFailures = 0
            if server.internalStallAlert?.transferId == transferId {
                server.dismissInternalStallAlert()
            }
            return
        }

        let stallDuration = max(0, now - lastProgressChangeAt)
        let threshold = server.isCloudTransferActive ? 120.0 : 60.0
        guard stallDuration >= threshold, WakeupReceiver.shared.hasAndroidSubscriber else {
            probeFailures = 0
            return
        }

        if now - lastProbeAt >= 10.0, !TransferReconciliationManager.shared.isReconciling {
            lastProbeAt = now
            let ok = await TransferReconciliationManager.shared.requestReconciliation(
                transferIds: [transferId],
                reason: "stall_probe"
            )
            if ok {
                probeFailures = 0
                if !server.isSendingFile && !server.isCloudTransferActive {
                    return
                }
            } else if WakeupReceiver.shared.hasAndroidSubscriber {
                probeFailures += 1
            } else {
                probeFailures = 0
            }
        }

        guard server.activeTransferIdForMonitoring() == transferId,
              TransferHealthMonitor.shared.lastByteActivity(transferId: transferId) <= lastByteActivity,
              server.hasMonitorableTransfer() else { return }

        if probeFailures >= 3 {
            let summary = "Network is connected, but the transfer session stopped responding."
            if server.internalStallAlert?.transferId != transferId {
                server.reportInternalStall(transferId: transferId, fileName: fileName, summary: summary)
                postNotification(fileName: fileName)
            }
        }
    }

    private func postNotification(fileName: String) {
        let content = UNMutableNotificationContent()
        content.title = "Transfer session stopped responding"
        content.body = "Open ClipSync to safely reset the session for \(fileName) (keeps pairing)."
        content.sound = .default
        let req = UNNotificationRequest(identifier: "clipsync.internal_stall", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req)
    }
}
