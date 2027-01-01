// ClipSyncServer.swift
// Always-on TCP server that listens on port 8765 for encrypted clipboard payloads
// from the paired Android device.  Also advertises itself via Bonjour/mDNS so
// Android's NSD layer can discover the Mac's IP without manual configuration.
//
// Wire protocol (matches ClipSyncSender.kt exactly):
//   Header (24 bytes):
//     [4]  magic  0x43_4C_53_59 ("CLSY")
//     [1]  version 0x01
//     [1]  type    0x01=text 0x02=image 0x03=file
//     [2]  reserved
//     [8]  total payload size (Int64, big-endian)
//     [8]  chunk size         (Int64, big-endian)
//   Payload:
//     Repeated: [4-byte Int32 chunk-length][encrypted chunk bytes]
//
// Each chunk is decrypted independently with AES-256-GCM.

import Foundation
import Network
import CryptoKit
import AppKit
import Combine
import UserNotifications
import FirebaseCrashlytics

struct QueuedFileEntry: Identifiable {
    enum Status: Equatable {
        case queued
        case sending
        case paused
    }

    let id: String
    let name: String
    let createdAt: Date
    let status: Status
    let progress: Double?
    let directionLabel: String
    let allowsStatusToggle: Bool

    var timeAgo: String {
        let formatter = RelativeDateTimeFormatter()
        formatter.unitsStyle = .abbreviated
        return formatter.localizedString(for: createdAt, relativeTo: Date())
    }
}

private struct AndroidQueuedFile: Identifiable {
    let id: String
    var name: String
    let createdAt: Date
}

class ClipSyncServer: ObservableObject {

    // MARK: - Constants
    static let shared   = ClipSyncServer()
    @Published private(set) var dynamicPort: Int = 8765

    private let magic: UInt32 = 0x434C5359   // "CLSY"
    private let commitAckMagic: UInt32 = 0x434C5341 // "CLSA"
    private let queue = DispatchQueue(label: "com.clipsync.tcpserver", qos: .userInitiated)
    private let diskWriteQueue = DispatchQueue(label: "com.clipsync.diskwrite", qos: .userInitiated)
    private let diskWriteSemaphore = DispatchSemaphore(value: 8)
    private let handshakeQueue = DispatchQueue(label: "com.clipsync.sendhandshake", qos: .userInitiated)
    private var activeTextConnection: NWConnection?
    private var pendingSendPauseReason: String?
    private var localSendRetryCounts: [String: Int] = [:]
    private var lastSuccessfulSendAt: TimeInterval = 0
    private var lastReceiveActivityAt: TimeInterval = 0
    // Only accessed on diskWriteQueue.
    private var activeReceiveDiskWriteFailed = false

    // MARK: - State (observed by UI)
    @Published var isListening       = false
    @Published var hasActiveClient   = false
    @Published private(set) var didAcceptClientConnection = false
    @Published var lastError: String?      = nil
    @Published var bytesReceived: Int64    = 0
    @Published var transferProgress: Double = 0.0

    // Send-side state
    @Published var isSendingFile: Bool     = false
    @Published var sendFileProgress: Double = 0.0
    @Published var transferSpeedString: String = ""
    @Published var transferTotalBytes: Int64 = 0
    @Published var currentTransferFileName: String? = nil

    // Pre-transfer file processing state (archiving, staging, hashing, local handshake)
    @Published var isProcessingFile: Bool = false
    @Published var processingFileProgress: Double = 0.0
    @Published var processingBytesDone: Int64 = 0
    @Published var processingTotalBytes: Int64 = 0
    @Published var processingFileName: String? = nil
    @Published var processingIsIndeterminate: Bool = false
    private var lastProcessingUiUpdate: TimeInterval = 0
    private let processingCancelledLock = NSLock()
    private var _processingCancelled: Bool = false

    func isProcessingCancelled() -> Bool {
        processingCancelledLock.lock()
        defer { processingCancelledLock.unlock() }
        return _processingCancelled
    }

    func cancelProcessing() {
        processingCancelledLock.lock()
        _processingCancelled = true
        processingCancelledLock.unlock()

        DispatchQueue.main.async {
            let hadActiveTransfer = self.isSendingFile || self.hasActiveClient || self.isCloudTransferActive
            self.endFileProcessing()
            if !hadActiveTransfer {
                self.currentTransferFileName = nil
                self.transferTotalBytes = 0
                self.transferSpeedString = ""
            }
        }
    }

    func beginFileProcessing(fileName: String, totalBytes: Int64 = 0, indeterminate: Bool = false) {
        processingCancelledLock.lock()
        _processingCancelled = false
        processingCancelledLock.unlock()
        DispatchQueue.main.async {
            self.lastProcessingUiUpdate = Date().timeIntervalSince1970
            self.isProcessingFile = true
            self.processingFileName = fileName
            self.processingBytesDone = 0
            self.processingTotalBytes = max(0, totalBytes)
            self.processingFileProgress = indeterminate ? 0.0 : 0.0
            self.processingIsIndeterminate = indeterminate
            if self.currentTransferFileName == nil {
                self.currentTransferFileName = fileName
            }
            if totalBytes > 0, self.transferTotalBytes == 0 {
                self.transferTotalBytes = totalBytes
            }
        }
    }

    func updateFileProcessing(
        bytesDone: Int64? = nil,
        totalBytes: Int64? = nil,
        progress: Double? = nil,
        indeterminate: Bool? = nil
    ) {
        let now = Date().timeIntervalSince1970
        let isTerminal = (progress ?? 0.0) >= 1.0 ||
            (bytesDone != nil && totalBytes != nil && (totalBytes ?? 0) > 0 && (bytesDone ?? 0) >= (totalBytes ?? 0))
        if !isTerminal && (now - lastProcessingUiUpdate) < 0.08 && progress == nil {
            return
        }
        lastProcessingUiUpdate = now
        DispatchQueue.main.async {
            guard self.isProcessingFile else { return }
            if let totalBytes {
                self.processingTotalBytes = max(0, totalBytes)
            }
            if let bytesDone {
                self.processingBytesDone = max(0, bytesDone)
            }
            if let indeterminate {
                self.processingIsIndeterminate = indeterminate
            }
            if let progress {
                self.processingFileProgress = min(max(progress, 0.0), 1.0)
            } else if self.processingTotalBytes > 0 {
                self.processingFileProgress = min(max(Double(self.processingBytesDone) / Double(self.processingTotalBytes), 0.0), 1.0)
            }
        }
    }

    func endFileProcessing() {
        DispatchQueue.main.async {
            self.isProcessingFile = false
            self.processingFileProgress = 0.0
            self.processingBytesDone = 0
            self.processingTotalBytes = 0
            self.processingFileName = nil
            self.processingIsIndeterminate = false
        }
    }

    // Paused / network-interruption state (Stage 2+ UI & BLE choice sync)
    @Published var isTransferPaused: Bool = false
    @Published var pausedTransferDirection: String = "receive" // "receive" or "send"
    @Published var transferChoiceNotice: String? = nil
    @Published var queueActionError: String? = nil
    @Published var isCloudTransferActive: Bool = false
    @Published var activeCloudTransferId: String? = nil
    @Published var lowSpeedAlert: TransferHealthMonitor.LowSpeedAlert? = nil
    @Published var internalStallAlert: TransferStallDetector.InternalStallAlert? = nil
    @Published var isRecoveringSession: Bool = false
    @Published private(set) var pendingTransferNames: [String] = []
    @Published private(set) var isOutboundQueuePaused = false
    @Published private(set) var userPausedOutboundTransferIDs: Set<String> = []
    @Published private(set) var userPausedInboundTransferIDs: Set<String> = []
    @Published private(set) var transferProgressByID: [String: Double] = [:]
    @Published private var androidQueuedFiles: [AndroidQueuedFile] = []
    private var batchNotificationTransferIds: Set<String> = []
    private var sendProgressStallWorkItem: DispatchWorkItem?

    private struct OutboundTransfer {
        let transferId: String = UUID().uuidString
        let url: URL
        let displayName: String?
        let isFolderArchive: Bool
        let cleanupPromisedFile: Bool
        let cleanupFolderArchive: Bool
        let createdAt = Date()
    }

    func isOutboundTransferUserPaused(_ transferId: String) -> Bool {
        isOutboundQueuePaused || userPausedOutboundTransferIDs.contains(transferId)
    }

    func isInboundTransferUserPaused(_ transferId: String) -> Bool {
        isOutboundQueuePaused || userPausedInboundTransferIDs.contains(transferId)
    }

    func activeTransferIdForMonitoring() -> String? {
        activeCloudTransferId ?? activeSendTransfer?.transferId ?? activeReceiveTransferId ?? pausedTransferId
    }

    func hasMonitorableTransfer() -> Bool {
        guard !isTransferPaused else { return false }
        return (isSendingFile && !isProcessingFile) ||
            isCloudTransferActive ||
            (hasActiveClient && activeReceiveTransferId != nil)
    }

    func recentCancelledIdsList() -> [String] {
        Array(cancelledTransferIds.prefix(32))
    }

    func dismissLowSpeedAlert(transferId: String, continueAnyway: Bool) {
        if lowSpeedAlert?.transferId == transferId {
            lowSpeedAlert = nil
        }
        if continueAnyway {
            TransferHealthMonitor.shared.markContinueAnyway(transferId: transferId)
        } else {
            CloudTransferCoordinator.shared.pauseTransferByUser(transferId: transferId)
            pauseOutboundTransferByUser(transferId)
        }
    }

    func reportInternalStall(transferId: String, fileName: String, summary: String) {
        internalStallAlert = TransferStallDetector.InternalStallAlert(
            id: transferId,
            transferId: transferId,
            fileName: fileName,
            diagnosticSummary: summary
        )
    }

    func dismissInternalStallAlert() {
        internalStallAlert = nil
    }

    /// Safely resets stuck internal transfer/BLE/socket session state WITHOUT wiping
    /// Keychain pairing keys, encryption keys, settings, or clipboard history.
    func performInternalSessionRecovery() {
        guard !isRecoveringSession else { return }
        isRecoveringSession = true
        sendSessionGeneration += 1
        localSendRetryCounts.removeAll()
        incomingLocalRetryCounts.removeAll()
        let interruptedSend = activeSendTransfer
        let interruptedCloudSend = activeCloudTransferId.flatMap { cloudActiveOutboundTransfers[$0] }
        let stalledId = internalStallAlert?.transferId ?? activeTransferIdForMonitoring()
        TransferReconciliationManager.shared.rotateSessionId()
        if let stalledId {
            CloudTransferCoordinator.shared.pauseTransferByUser(transferId: stalledId)
            TransferHealthMonitor.shared.clearSession(transferId: stalledId, clearOverride: false)
        }
        queue.async { [weak self] in
            guard let self else { return }
            self.sendProgressStallWorkItem?.cancel()
            self.sendProgressStallWorkItem = nil
            self.cancelReceiveStallTimer()
            self.activeSendConnection?.cancel()
            self.activeSendConnection = nil
            self.activeReceiveConnection?.cancel()
            self.activeReceiveConnection = nil
            let handle = self.activeReceiveFileHandle
            self.activeReceiveFileHandle = nil
            self.diskWriteQueue.sync {
                handle?.synchronizeFile()
                handle?.closeFile()
            }
            self.activeReceiveTransferId = nil
            self.activeSendTransfer = nil
            self.incompatibleRouteSignature = nil
            DispatchQueue.main.async {
                if let transfer = interruptedCloudSend ?? interruptedSend,
                   !self.isTransferCancelled(transfer.transferId) {
                    self.queuedAndroidTransfers.removeAll { $0.transferId == transfer.transferId }
                    self.queuedAndroidTransfers.insert(transfer, at: 0)
                    if interruptedCloudSend != nil {
                        self.cloudActiveOutboundTransfers.removeValue(forKey: transfer.transferId)
                        self.markCloudBatchApproved([transfer.transferId])
                    }
                }
                self.isSendingFile = false
                self.isProcessingFile = false
                self.isCloudTransferActive = false
                self.activeCloudTransferId = nil
                self.isTransferPaused = false
                self.hasActiveClient = false
                self.transferSpeedString = ""
                self.sendFileProgress = 0
                self.transferProgress = 0
                self.bytesReceived = 0
                self.transferTotalBytes = 0
                self.currentTransferFileName = nil
                self.lowSpeedAlert = nil
                self.internalStallAlert = nil
                self.stopSpeedTimer()
                self.stop()
                self.start()
                WakeupReceiver.shared.start()
                self.isRecoveringSession = false
                self.refreshPendingTransferNames()
                self.sendNextQueuedFileIfNeeded()
            }
        }
    }

    func configureHealthMonitorHooks() {
        TransferHealthMonitor.shared.onGenuineResumedProgress = { [weak self] transferId in
            DispatchQueue.main.async {
                self?.clearTransferAccepted(transferId)
            }
        }
        TransferHealthMonitor.shared.onLowSpeedAlert = { [weak self] alert in
            DispatchQueue.main.async {
                self?.lowSpeedAlert = alert
            }
        }
        TransferStallDetector.shared.ensureStarted()
    }

    private var hasAutoResumableQueuedTransfers: Bool {
        queuedAndroidTransfers.contains {
            !isOutboundTransferUserPaused($0.transferId) && !isTransferCancelled($0.transferId)
        }
    }

    private var lastBytesSnapshot: Int64 = 0
    private var speedTimer: Timer?
    private var queuedAndroidTransfers: [OutboundTransfer] = []
    private var pausedAwaitingChoiceSendTransfer: OutboundTransfer? = nil
    private var cloudActiveOutboundTransfers: [String: OutboundTransfer] = [:]
    private var pausedTransferId: String? = nil
    private var acceptedRecoveryTransferIds: Set<String> = []
    private var cloudApprovedBatchTransferIds: Set<String> = []
    private var sendSessionGeneration = 0
    private var incomingLocalRetryCounts: [String: Int] = [:]
    private var cancelledTransferIds: Set<String> = []
    private var locallyTransmittedTransferIds: Set<String> = []
    private let lifecycleLock = NSLock()
    private var resumeQueuedTransferWhenRouteReturns = false
    private var isLocalRouteAvailable = false
    private var isNetworkPathSatisfied = false
    private var lastObservedLocalEndpoint: String?
    private var routeProbeTimer: DispatchSourceTimer?
    private var routeSettleWorkItem: DispatchWorkItem?
    private var queuedTransferRetryWorkItem: DispatchWorkItem?
    private var queuedTransferRetryAttempt = 0
    private var incompatibleRouteSignature: String? = nil
    private var lastCheckedAndroidIp: String? = nil

    private func currentRouteSignature(macIp: String?, androidIp: String?) -> String? {
        guard let macIp, !macIp.isEmpty, let androidIp, !androidIp.isEmpty else { return nil }
        return "\(macIp)->\(androidIp)"
    }

    private func canAttemptRecoveryOnCurrentRoute() -> Bool {
        guard let macIp = WakeupReceiver.shared.localIPv4Address else { return false }
        if let blocked = incompatibleRouteSignature,
           let knownAndroid = lastCheckedAndroidIp ?? WakeupReceiver.shared.getFreshAndroidIp(),
           blocked == currentRouteSignature(macIp: macIp, androidIp: knownAndroid) {
            return false
        }
        return true
    }

    private func markCurrentRouteIncompatible(macIp: String?, androidIp: String?) {
        let signature = currentRouteSignature(macIp: macIp, androidIp: androidIp)
        incompatibleRouteSignature = signature
        lastCheckedAndroidIp = androidIp
        resumeQueuedTransferWhenRouteReturns = false
        queuedTransferRetryAttempt = 0
        queuedTransferRetryWorkItem?.cancel()
        queuedTransferRetryWorkItem = nil
        routeSettleWorkItem?.cancel()
        routeSettleWorkItem = nil
        print("[ClipSyncRecovery] Stopping auto-sync on mismatched Wi-Fi route \(signature ?? "unknown") until network changes")
    }

    func noteAndroidIpUpdated(_ androidIp: String) {
        DispatchQueue.main.async {
            self.lastCheckedAndroidIp = androidIp
            if let macIp = WakeupReceiver.shared.localIPv4Address,
               let blocked = self.incompatibleRouteSignature,
               blocked != self.currentRouteSignature(macIp: macIp, androidIp: androidIp) {
                self.incompatibleRouteSignature = nil
                if self.hasAutoResumableQueuedTransfers {
                    self.queuedTransferRetryAttempt = 0
                    self.resumeQueuedTransferWhenRouteReturns = true
                    self.scheduleRouteSettledRecovery(delay: 1.0)
                }
            }
        }
    }

    func isTransferCancelled(_ transferId: String?) -> Bool {
        guard let transferId, !transferId.isEmpty else { return false }
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }
        return cancelledTransferIds.contains(transferId)
    }

    private func markLocallyTransmitted(_ transferId: String?) {
        guard let transferId, !transferId.isEmpty else { return }
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }
        locallyTransmittedTransferIds.insert(transferId)
    }

    private func hadLocalTransmission(_ transferId: String?) -> Bool {
        guard let transferId, !transferId.isEmpty else { return false }
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }
        return locallyTransmittedTransferIds.contains(transferId)
    }

    private func clearLocalTransmissionFlag(_ transferId: String?) {
        guard let transferId, !transferId.isEmpty else { return }
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }
        locallyTransmittedTransferIds.remove(transferId)
    }

    func isTransferAccepted(_ transferId: String?) -> Bool {
        guard let transferId, !transferId.isEmpty else { return false }
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }
        return acceptedRecoveryTransferIds.contains(transferId) && !cancelledTransferIds.contains(transferId)
    }

    private func markTransferAccepted(_ transferId: String) {
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }
        guard !cancelledTransferIds.contains(transferId) else { return }
        acceptedRecoveryTransferIds.insert(transferId)
    }

    private func markTransferCancelled(_ transferId: String) {
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }
        cancelledTransferIds.insert(transferId)
        acceptedRecoveryTransferIds.remove(transferId)
    }

    private func clearTransferAccepted(_ transferId: String?) {
        guard let transferId else { return }
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }
        acceptedRecoveryTransferIds.remove(transferId)
    }

    private func markCloudBatchApproved(_ transferIds: [String]) {
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }
        for id in transferIds where !id.isEmpty && !cancelledTransferIds.contains(id) {
            cloudApprovedBatchTransferIds.insert(id)
        }
    }

    private func consumeCloudBatchApproval(_ transferId: String?) -> Bool {
        guard let transferId, !transferId.isEmpty else { return false }
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }
        if cancelledTransferIds.contains(transferId) {
            cloudApprovedBatchTransferIds.remove(transferId)
            return false
        }
        return cloudApprovedBatchTransferIds.remove(transferId) != nil
    }

    private func clearCloudBatchApproval(_ transferId: String?) {
        guard let transferId, !transferId.isEmpty else { return }
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }
        cloudApprovedBatchTransferIds.remove(transferId)
    }

    private func clearAllCloudBatchApprovals() {
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }
        cloudApprovedBatchTransferIds.removeAll()
    }

    private func deleteStagedReceiveArtifacts(for transferId: String) {
        let safeId = transferId.replacingOccurrences(of: "/", with: "_")
        let partUrl = stagingDirectory().appendingPathComponent("\(safeId).part")
        let receiptUrl = completedReceiptURL(for: transferId)
        let checkpointUrl = checkpointURL(for: transferId)
        try? FileManager.default.removeItem(at: partUrl)
        try? FileManager.default.removeItem(at: receiptUrl)
        try? FileManager.default.removeItem(at: checkpointUrl)
    }

    private func refreshPendingTransferNames() {
        pendingTransferNames = queuedAndroidTransfers
            .filter { !isTransferCancelled($0.transferId) }
            .map { $0.displayName ?? $0.url.lastPathComponent }
    }

    var queuedFileEntries: [QueuedFileEntry] {
        var entries: [QueuedFileEntry] = []
        var includedTransferIDs: Set<String> = []

        if let active = activeSendTransfer, !isTransferCancelled(active.transferId) {
            let isPaused = pausedAwaitingChoiceSendTransfer?.transferId == active.transferId ||
                (isTransferPaused && pausedTransferDirection == "send" && pausedTransferId == active.transferId) ||
                isOutboundTransferUserPaused(active.transferId)
            entries.append(QueuedFileEntry(
                id: active.transferId,
                name: active.displayName ?? active.url.lastPathComponent,
                createdAt: active.createdAt,
                status: isPaused ? .paused : (isSendingFile ? .sending : .queued),
                progress: transferProgressByID[active.transferId] ?? ((isPaused || isSendingFile) ? sendFileProgress : nil),
                directionLabel: "To Phone",
                allowsStatusToggle: true
            ))
            includedTransferIDs.insert(active.transferId)
        }

        if let paused = pausedAwaitingChoiceSendTransfer,
           !includedTransferIDs.contains(paused.transferId),
           !isTransferCancelled(paused.transferId) {
            entries.append(QueuedFileEntry(
                id: paused.transferId,
                name: paused.displayName ?? paused.url.lastPathComponent,
                createdAt: paused.createdAt,
                status: .paused,
                progress: transferProgressByID[paused.transferId] ?? sendFileProgress,
                directionLabel: "To Phone",
                allowsStatusToggle: true
            ))
            includedTransferIDs.insert(paused.transferId)
        }

        entries.append(contentsOf: queuedAndroidTransfers.compactMap { transfer in
            guard !includedTransferIDs.contains(transfer.transferId),
                  !isTransferCancelled(transfer.transferId) else { return nil }
            let isPaused = isOutboundTransferUserPaused(transfer.transferId)
            return QueuedFileEntry(
                id: transfer.transferId,
                name: transfer.displayName ?? transfer.url.lastPathComponent,
                createdAt: transfer.createdAt,
                status: isPaused ? .paused : .queued,
                progress: isPaused ? (transferProgressByID[transfer.transferId] ?? 0) : transferProgressByID[transfer.transferId],
                directionLabel: "To Phone",
                allowsStatusToggle: true
            )
        })

        entries.append(contentsOf: androidQueuedFiles.compactMap { transfer in
            guard !includedTransferIDs.contains(transfer.id),
                  !isTransferCancelled(transfer.id) else { return nil }
            includedTransferIDs.insert(transfer.id)
            let isActive = activeReceiveTransferId == transfer.id
            let isPaused = isInboundTransferUserPaused(transfer.id) || (
                isTransferPaused &&
                pausedTransferDirection == "receive" &&
                pausedTransferId == transfer.id
            )
            let savedProgress = transferProgressByID[transfer.id]
            return QueuedFileEntry(
                id: transfer.id,
                name: transfer.name,
                createdAt: transfer.createdAt,
                status: isPaused ? .paused : (isActive ? .sending : .queued),
                progress: isActive ? (savedProgress ?? transferProgress) : (isPaused ? (savedProgress ?? 0.0) : savedProgress),
                directionLabel: "From Phone",
                allowsStatusToggle: isActive || isPaused
            )
        })

        // Fallback if an incoming Android transfer started before its BLE queue-item arrived.
        let orphanIncomingId: String? = {
            if let active = activeReceiveTransferId,
               !includedTransferIDs.contains(active),
               !isTransferCancelled(active) {
                return active
            }
            if isTransferPaused,
               pausedTransferDirection == "receive",
               let pausedId = pausedTransferId,
               !includedTransferIDs.contains(pausedId),
               !isTransferCancelled(pausedId) {
                return pausedId
            }
            return nil
        }()
        if let orphanIncomingId {
            let isActive = activeReceiveTransferId == orphanIncomingId
            let isPaused = isInboundTransferUserPaused(orphanIncomingId) || (
                isTransferPaused &&
                pausedTransferDirection == "receive" &&
                pausedTransferId == orphanIncomingId
            )
            entries.append(QueuedFileEntry(
                id: orphanIncomingId,
                name: currentTransferFileName ?? "Incoming file",
                createdAt: Date(),
                status: isPaused ? .paused : (isActive ? .sending : .queued),
                progress: transferProgressByID[orphanIncomingId] ?? transferProgress,
                directionLabel: "From Phone",
                allowsStatusToggle: isActive || isPaused
            ))
        }
        return entries
    }

    private func handleAndroidQueueBatch(_ data: Data) {
        guard let items = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]],
              !items.isEmpty, items.count <= 2000 else { return }
        let pendingItems = items.filter { item in
            guard let id = item["transfer_id"] as? String else { return false }
            let size = (item["size"] as? NSNumber)?.int64Value ?? 0
            return size <= 0 || completedReceipt(for: id, totalSize: size) == nil
        }
        DispatchQueue.main.async {
            var added = 0
            for item in pendingItems {
                guard let id = item["transfer_id"] as? String, !id.isEmpty,
                      let name = item["filename"] as? String, !name.isEmpty,
                      !self.isTransferCancelled(id) else { continue }
                let time = (item["queued_at_ms"] as? NSNumber)?.doubleValue ?? Date().timeIntervalSince1970 * 1000
                let entry = AndroidQueuedFile(id: id, name: self.safeFileName(name), createdAt: Date(timeIntervalSince1970: time / 1000))
                if let index = self.androidQueuedFiles.firstIndex(where: { $0.id == id }) {
                    self.androidQueuedFiles[index] = entry
                } else {
                    self.androidQueuedFiles.append(entry)
                    added += 1
                }
                if items.count > 1 { self.batchNotificationTransferIds.insert(id) }
            }
            self.androidQueuedFiles.sort { $0.createdAt < $1.createdAt }
            if added > 1 {
                let content = UNMutableNotificationContent()
                content.title = "Receiving files"
                content.body = "\(added) files queued from Android"
                let request = UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil)
                UNUserNotificationCenter.current().add(request)
            }
        }
    }

    func handleAndroidQueuedTransfer(_ payload: String) {
        guard let data = payload.data(using: .utf8),
              let record = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let action = record["action"] as? String,
              let transferID = record["transfer_id"] as? String,
              !transferID.isEmpty else {
            print("[ClipSyncQueue] Ignored malformed Android queue update")
            return
        }

        DispatchQueue.main.async {
            switch action {
            case "queued":
                guard !self.isTransferCancelled(transferID) else { return }
                guard let name = record["filename"] as? String, !name.isEmpty else { return }
                let queuedAtMs = (record["queued_at_ms"] as? NSNumber)?.doubleValue
                    ?? Date().timeIntervalSince1970 * 1_000
                let queuedFile = AndroidQueuedFile(
                    id: transferID,
                    name: name,
                    createdAt: Date(timeIntervalSince1970: queuedAtMs / 1_000)
                )
                if let index = self.androidQueuedFiles.firstIndex(where: { $0.id == transferID }) {
                    self.androidQueuedFiles[index] = queuedFile
                } else {
                    self.androidQueuedFiles.append(queuedFile)
                }
                self.androidQueuedFiles.sort { $0.createdAt < $1.createdAt }
            case "completed", "cancelled":
                self.removeAndroidQueuedTransfer(transferID)
            default:
                print("[ClipSyncQueue] Ignored unknown Android queue action: \(action)")
            }
        }
    }

    private func updateAndroidQueuedFileName(_ fileName: String, transferID: String?) {
        guard let transferID else { return }
        DispatchQueue.main.async {
            guard let index = self.androidQueuedFiles.firstIndex(where: { $0.id == transferID }) else { return }
            self.androidQueuedFiles[index].name = fileName
        }
    }

    private func removeAndroidQueuedTransfer(_ transferID: String) {
        DispatchQueue.main.async {
            self.androidQueuedFiles.removeAll { $0.id == transferID }
            self.transferProgressByID.removeValue(forKey: transferID)
        }
    }

    private func pauseOutboundTransferByUser(_ transferID: String) {
        userPausedOutboundTransferIDs.insert(transferID)
        resumeQueuedTransferWhenRouteReturns = false
        routeSettleWorkItem?.cancel()
        routeSettleWorkItem = nil
        queuedTransferRetryWorkItem?.cancel()
        queuedTransferRetryWorkItem = nil

        var pausedFileName: String? = currentTransferFileName
        var pausedProgress: Double = transferProgressByID[transferID] ?? sendFileProgress

        if let active = activeSendTransfer, active.transferId == transferID {
            pausedFileName = active.displayName ?? active.url.lastPathComponent
            if !isTransferCancelled(transferID),
               !queuedAndroidTransfers.contains(where: { $0.transferId == transferID }) {
                queuedAndroidTransfers.insert(active, at: 0)
            }
            activeSendTransfer = nil
            isSendingFile = false
            transferSpeedString = ""
            currentTransferFileName = nil
            lastError = nil
        } else if let awaiting = pausedAwaitingChoiceSendTransfer, awaiting.transferId == transferID {
            pausedFileName = awaiting.displayName ?? awaiting.url.lastPathComponent
            if !isTransferCancelled(transferID),
               !queuedAndroidTransfers.contains(where: { $0.transferId == transferID }) {
                queuedAndroidTransfers.insert(awaiting, at: 0)
            }
            pausedAwaitingChoiceSendTransfer = nil
        } else if let queued = queuedAndroidTransfers.first(where: { $0.transferId == transferID }) {
            pausedFileName = queued.displayName ?? queued.url.lastPathComponent
        }

        if pausedTransferDirection == "send",
           pausedTransferId == transferID || pausedAwaitingChoiceSendTransfer == nil {
            pausedTransferId = nil
            isTransferPaused = false
            transferChoiceNotice = nil
        }
        pausedProgress = max(0, min(1, pausedProgress))
        transferProgressByID[transferID] = pausedProgress
        refreshPendingTransferNames()

        CloudTransferCoordinator.shared.pauseTransferByUser(transferId: transferID)

        WakeupReceiver.shared.pushToAndroid(json: [
            "type": "transfer_user_paused",
            "transfer_id": transferID,
            "direction": "send",
            "filename": pausedFileName ?? "File",
            "progress": pausedProgress
        ])
        TransferReconciliationManager.shared.sendTransferEvent(
            event: TransferReconciliationConstants.eventPauseUser,
            transfer: TransferReconciliationAuthState(
                transferId: transferID,
                direction: "send",
                state: TransferReconciliationConstants.statePausedUser,
                progress: pausedProgress,
                fileName: pausedFileName ?? "File"
            )
        )

        // Delay TCP cancel by 150ms so Android receives the BLE user-pause signal before TCP EOF.
        queue.asyncAfter(deadline: .now() + 0.15) { [weak self] in
            guard let self,
                  let conn = self.activeSendConnection else { return }
            let activeMatches = self.activeSendTransfer?.transferId == transferID || self.activeSendTransfer == nil
            guard activeMatches else { return }
            self.sendPauseRequested = true
            self.activeSendConnection = nil
            self.activeSendAwaitingCommitAck = false
            conn.cancel()
        }
    }

    private func pauseReceiveByUser(transferID: String?) {
        if let transferID {
            userPausedInboundTransferIDs.insert(transferID)
        }
        if pausedTransferDirection == "receive",
           transferID == nil || pausedTransferId == transferID {
            pausedTransferId = nil
            isTransferPaused = false
            transferChoiceNotice = nil
        }
        currentTransferFileName = nil
        hasActiveClient = false
        stopSpeedTimer()
        lastError = nil

        queue.async { [weak self] in
            guard let self,
                  let conn = self.activeReceiveConnection else { return }
            let matches = transferID == nil || self.activeReceiveTransferId == transferID || self.activeReceiveTransferId == nil
            guard matches else { return }
            self.cancelReceiveStallTimer()
            let currentActiveId = self.activeReceiveTransferId
            let handle = self.activeReceiveFileHandle
            self.activeReceiveConnection = nil
            self.activeReceiveFileHandle = nil
            self.activeReceiveFileURL = nil
            self.activeReceiveTransferId = nil
            self.diskWriteQueue.sync {
                handle?.synchronizeFile()
                handle?.closeFile()
            }
            if let pausedId = transferID ?? currentActiveId ?? self.pausedTransferId {
                self.persistCurrentDurableCheckpoint(for: pausedId)
            }
            conn.cancel()
        }
    }

    func toggleQueuedTransfer(_ transferID: String) {
        let isIncoming = androidQueuedFiles.contains(where: { $0.id == transferID }) ||
            activeReceiveTransferId == transferID ||
            (pausedTransferDirection == "receive" && pausedTransferId == transferID)
        if isIncoming {
            if isTransferPaused,
               pausedTransferDirection == "receive",
               pausedTransferId == transferID {
                userPausedInboundTransferIDs.remove(transferID)
                isOutboundQueuePaused = false
                selectPausedTransferOption("later_on_wifi")
                return
            }
            if isInboundTransferUserPaused(transferID) {
                userPausedInboundTransferIDs.remove(transferID)
                isOutboundQueuePaused = false
                let delivered = WakeupReceiver.shared.pushToAndroid(json: [
                    "type": "transfer_queue_control",
                    "action": "resume_one",
                    "transfer_id": transferID
                ])
                queueActionError = delivered ? nil : "Could not resume incoming file. Keep Android connected over Bluetooth."
            } else {
                let delivered = WakeupReceiver.shared.pushToAndroid(json: [
                    "type": "transfer_queue_control",
                    "action": "pause_one",
                    "transfer_id": transferID
                ])
                if delivered {
                    queueActionError = nil
                    pauseReceiveByUser(transferID: transferID)
                } else {
                    queueActionError = "Could not pause incoming file. Keep Android connected over Bluetooth."
                }
            }
            return
        }
        if pausedAwaitingChoiceSendTransfer?.transferId == transferID ||
            (isTransferPaused && pausedTransferDirection == "send" && pausedTransferId == transferID) {
            userPausedOutboundTransferIDs.remove(transferID)
            isOutboundQueuePaused = false
            selectPausedTransferOption("later_on_wifi")
            return
        }
        if activeSendTransfer?.transferId == transferID {
            pauseOutboundTransferByUser(transferID)
            return
        }
        if userPausedOutboundTransferIDs.contains(transferID) {
            userPausedOutboundTransferIDs.remove(transferID)
            isOutboundQueuePaused = false
            markTransferAccepted(transferID)
            if !isSendingFile,
               let index = queuedAndroidTransfers.firstIndex(where: { $0.transferId == transferID }),
               index > 0 {
                let resumed = queuedAndroidTransfers.remove(at: index)
                queuedAndroidTransfers.insert(resumed, at: 0)
                refreshPendingTransferNames()
            }
            sendNextQueuedFileIfNeeded()
            return
        }
        if isOutboundQueuePaused,
           queuedAndroidTransfers.contains(where: { $0.transferId == transferID }) {
            isOutboundQueuePaused = false
            markTransferAccepted(transferID)
            sendNextQueuedFileIfNeeded()
            return
        }
        if queuedAndroidTransfers.contains(where: { $0.transferId == transferID }) {
            pauseOutboundTransferByUser(transferID)
        }
    }

    func toggleOutboundQueuePause() {
        let hasIncoming = !androidQueuedFiles.isEmpty ||
            activeReceiveTransferId != nil ||
            (isTransferPaused && pausedTransferDirection == "receive")

        isOutboundQueuePaused.toggle()
        if isOutboundQueuePaused {
            resumeQueuedTransferWhenRouteReturns = false
            routeSettleWorkItem?.cancel()
            routeSettleWorkItem = nil
            queuedTransferRetryWorkItem?.cancel()
            queuedTransferRetryWorkItem = nil

            if let activeID = activeSendTransfer?.transferId {
                pauseOutboundTransferByUser(activeID)
            }
            if let awaiting = pausedAwaitingChoiceSendTransfer {
                pauseOutboundTransferByUser(awaiting.transferId)
            }
            if hasIncoming {
                for incoming in androidQueuedFiles {
                    userPausedInboundTransferIDs.insert(incoming.id)
                }
                if let activeReceiveTransferId {
                    userPausedInboundTransferIDs.insert(activeReceiveTransferId)
                }
                if pausedTransferDirection == "receive", let pausedTransferId {
                    userPausedInboundTransferIDs.insert(pausedTransferId)
                }
                var payload: [String: Any] = [
                    "type": "transfer_queue_control",
                    "action": "pause_all"
                ]
                if let activeReceiveId = activeReceiveTransferId ?? pausedTransferId,
                   let p = transferProgressByID[activeReceiveId] {
                    payload["transfer_id"] = activeReceiveId
                    payload["progress"] = max(0, min(1, p))
                }
                let delivered = WakeupReceiver.shared.pushToAndroid(json: payload)
                if delivered {
                    queueActionError = nil
                    pauseReceiveByUser(transferID: nil)
                } else {
                    queueActionError = "Could not pause incoming files on Android. Keep Bluetooth connected."
                }
            }
            refreshPendingTransferNames()
        } else {
            userPausedOutboundTransferIDs.removeAll()
            userPausedInboundTransferIDs.removeAll()
            if pausedAwaitingChoiceSendTransfer != nil ||
                (isTransferPaused && pausedTransferDirection == "send") {
                selectPausedTransferOption("later_on_wifi")
            } else {
                sendNextQueuedFileIfNeeded()
            }
            if hasIncoming {
                if isTransferPaused && pausedTransferDirection == "receive" {
                    selectPausedTransferOption("later_on_wifi")
                }
                let delivered = WakeupReceiver.shared.pushToAndroid(json: [
                    "type": "transfer_queue_control",
                    "action": "resume_all"
                ])
                queueActionError = delivered ? nil : "Could not resume incoming files on Android. Keep Bluetooth connected."
            }
        }
    }

    func clearQueuedFiles() {
        let transferIDs = Set(
            queuedAndroidTransfers.map(\.transferId) +
            [activeSendTransfer?.transferId, pausedAwaitingChoiceSendTransfer?.transferId].compactMap { $0 }
        )
        for transferID in transferIDs {
            WakeupReceiver.shared.pushToAndroid(json: [
                "type": "transfer_cancel",
                "transfer_id": transferID
            ])
        }

        let incomingTransferIDs = Set(
            androidQueuedFiles.map(\.id) +
            [activeReceiveTransferId].compactMap { $0 } +
            [(isTransferPaused && pausedTransferDirection == "receive") ? pausedTransferId : nil].compactMap { $0 }
        )
        var failedIncomingClear = false
        if !incomingTransferIDs.isEmpty {
            let delivered = WakeupReceiver.shared.pushToAndroid(json: [
                "type": "transfer_queue_control",
                "action": "clear_all"
            ])
            if delivered {
                for transferID in incomingTransferIDs {
                    handleRemoteTransferCancellation(transferID)
                }
                androidQueuedFiles.removeAll()
                cancelReceive()
            } else {
                failedIncomingClear = true
            }
        }

        isOutboundQueuePaused = false
        userPausedOutboundTransferIDs.removeAll()
        userPausedInboundTransferIDs.removeAll()
        cancelSend()

        queueActionError = failedIncomingClear
            ? "Could not send Clear Queue command to Android. Keep Android connected over Bluetooth and try again."
            : nil
    }

    private var activeReceiveConnection: NWConnection?
    private var activeSendConnection: NWConnection?
    private var activeReceiveFileHandle: FileHandle?
    private var activeReceiveFileURL: URL?
    private var activeReceiveTransferId: String?
    private var activeSendTransfer: OutboundTransfer?
    private var sendPauseRequested = false
    private var activeSendAwaitingCommitAck = false

    private var listener: NWListener?
    private var receiveStallTimer: DispatchWorkItem?
    private let receiveStallTimeout: TimeInterval = 30.0
    private var networkMonitor: NWPathMonitor?
    private var lastSatisfiedInterfaceKey: String?
    private var lastSatisfiedIPv4Address: String?

    private func stagingDirectory() -> URL {
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        let dir = support
            .appendingPathComponent("ClipSync", isDirectory: true)
            .appendingPathComponent("Staging", isDirectory: true)
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        } catch {
            print("[ClipSyncResume] Could not create staging directory: \(error.localizedDescription)")
        }
        return dir
    }

    private func completedReceiptURL(for transferId: String) -> URL {
        stagingDirectory()
            .appendingPathComponent("\(transferId.replacingOccurrences(of: "/", with: "_")).complete.json")
    }

    private func completedReceipt(for transferId: String, totalSize: Int64) -> URL? {
        let receiptURL = completedReceiptURL(for: transferId)
        guard let data = try? Data(contentsOf: receiptURL),
              let record = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              (record["totalSize"] as? NSNumber)?.int64Value == totalSize,
              let path = record["destinationPath"] as? String,
              FileManager.default.fileExists(atPath: path) else {
            return nil
        }
        return URL(fileURLWithPath: path)
    }

    private func saveCompletedReceipt(
        transferId: String,
        totalSize: Int64,
        fileName: String,
        destinationURL: URL
    ) throws {
        let record: [String: Any] = [
            "transferId": transferId,
            "totalSize": totalSize,
            "fileName": fileName,
            "destinationPath": destinationURL.path,
            "completedAt": Date().timeIntervalSince1970
        ]
        let data = try JSONSerialization.data(withJSONObject: record)
        try data.write(to: completedReceiptURL(for: transferId), options: .atomic)
        DispatchQueue.main.async { self.incomingLocalRetryCounts.removeValue(forKey: transferId) }
        clearTransferAccepted(transferId)
    }

    private func cleanupExpiredStaging() {
        let cutoff = Date().addingTimeInterval(-24 * 60 * 60)
        guard let files = try? FileManager.default.contentsOfDirectory(
            at: stagingDirectory(),
            includingPropertiesForKeys: [.contentModificationDateKey]
        ) else { return }
        for file in files {
            let modified = (try? file.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
            if modified < cutoff {
                try? FileManager.default.removeItem(at: file)
            }
        }
    }

    private func safeFileName(_ rawName: String) -> String {
        let base = URL(fileURLWithPath: rawName).lastPathComponent
        return base.isEmpty ? "ClipSync_\(Int(Date().timeIntervalSince1970))" : base
    }

    private func openStagingFile(
        for fileName: String,
        transferId: String? = nil,
        resumeOffset: Int64 = 0
    ) -> (FileHandle?, URL?) {
        let key = transferId?.replacingOccurrences(of: "/", with: "_") ?? safeFileName(fileName)
        let partUrl = stagingDirectory().appendingPathComponent("\(key).part")
        if !FileManager.default.fileExists(atPath: partUrl.path) {
            FileManager.default.createFile(atPath: partUrl.path, contents: nil, attributes: nil)
        }
        let handle = try? FileHandle(forWritingTo: partUrl)
        if resumeOffset > 0 {
            let savedSize = (try? FileManager.default.attributesOfItem(atPath: partUrl.path)[.size] as? NSNumber)?.int64Value ?? -1
            guard savedSize == resumeOffset else {
                handle?.closeFile()
                return (nil, nil)
            }
        } else {
            guard handle != nil else { return (nil, nil) }
        }
        do {
            if resumeOffset > 0 {
                try handle?.seekToEnd()
            } else {
                try handle?.truncate(atOffset: 0)
            }
        } catch {
            handle?.closeFile()
            print("[ClipSyncResume] Could not position staging file: \(error.localizedDescription)")
            return (nil, nil)
        }
        return (handle, partUrl)
    }

    func stagedOffset(for transferId: String, includeCompleted: Bool = true) -> Int64 {
        if includeCompleted,
           let data = try? Data(contentsOf: completedReceiptURL(for: transferId)),
           let record = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
           let size = (record["totalSize"] as? NSNumber)?.int64Value,
           let path = record["destinationPath"] as? String,
           FileManager.default.fileExists(atPath: path) {
            return size
        }
        let partUrl = stagingDirectory().appendingPathComponent("\(transferId.replacingOccurrences(of: "/", with: "_")).part")
        return (try? FileManager.default.attributesOfItem(atPath: partUrl.path)[.size] as? NSNumber)?.int64Value ?? 0
    }

    private func commitStagedFileToDownloads(partUrl: URL, fileName: String) throws -> URL {
        let safe = safeFileName(fileName)
        return try MacSettingsStore.withResolvedDownloadDirectory { downloads in
            var dest = downloads.appendingPathComponent(safe)
            if FileManager.default.fileExists(atPath: dest.path) {
                let ext = dest.pathExtension
                let stem = dest.deletingPathExtension().lastPathComponent
                var counter = 1
                repeat {
                    let candidate = ext.isEmpty ? "\(stem) (\(counter))" : "\(stem) (\(counter)).\(ext)"
                    dest = downloads.appendingPathComponent(candidate)
                    counter += 1
                } while FileManager.default.fileExists(atPath: dest.path)
            }

            do {
                try FileManager.default.moveItem(at: partUrl, to: dest)
            } catch {
                try FileManager.default.copyItem(at: partUrl, to: dest)
                try? FileManager.default.removeItem(at: partUrl)
            }
            return dest
        }
    }

    private func sendCommitAck(connection: NWConnection) {
        var value = commitAckMagic.bigEndian
        let data = withUnsafeBytes(of: &value) { Data($0) }
        connection.send(content: data, completion: .contentProcessed { _ in
            connection.cancel()
        })
    }

    private func retryIncomingOnLocalRoute(_ transferId: String?, fileName: String?, totalSize: Int64) -> Bool {
        guard let transferId, !transferId.isEmpty,
              !isTransferCancelled(transferId),
              !isInboundTransferUserPaused(transferId),
              activeReceiveTransferId == nil || activeReceiveTransferId == transferId,
              activeCloudTransferId == nil,
              isLocalRouteAvailable, WakeupReceiver.shared.hasAndroidSubscriber,
              let local = WakeupReceiver.shared.localInterfaceInfo,
              let remote = WakeupReceiver.shared.getFreshAndroidIp(),
              WakeupReceiver.isSameLocalSubnet(local.ip, remote, netmask: local.netmask) else { return false }
        let attempts = incomingLocalRetryCounts[transferId, default: 0]
        guard attempts < 2 else { return false }
        incomingLocalRetryCounts[transferId] = attempts + 1
        print("[ClipSyncRecovery] incoming transfer=\(transferId) retry=\(attempts + 1) on local route")
        markTransferAccepted(transferId)
        isTransferPaused = false
        pausedTransferId = nil
        transferChoiceNotice = nil
        DispatchQueue.main.asyncAfter(deadline: .now() + (attempts == 0 ? 0.8 : 2.0)) {
            guard self.incomingLocalRetryCounts[transferId] == attempts + 1,
                  self.isTransferAccepted(transferId), !self.isTransferCancelled(transferId),
                  !self.isInboundTransferUserPaused(transferId) else { return }
            WakeupReceiver.shared.pushToAndroid(json: [
                "type": "transfer_choice",
                "choice": "later_on_wifi",
                "transfer_id": transferId
            ])
            DispatchQueue.main.asyncAfter(deadline: .now() + 20) {
                guard self.incomingLocalRetryCounts[transferId] == attempts + 1,
                      self.isTransferAccepted(transferId),
                      self.activeReceiveTransferId != transferId,
                      !self.isTransferCancelled(transferId),
                      !self.isInboundTransferUserPaused(transferId) else { return }
                if case .ready? = self.activeReceiveConnection?.state { return }
                self.clearTransferAccepted(transferId)
                if !self.retryIncomingOnLocalRoute(transferId, fileName: fileName, totalSize: totalSize) {
                    let payload: [String: Any] = [
                        "transfer_id": transferId,
                        "direction": "receive",
                        "filename": fileName ?? "File",
                        "size": totalSize,
                        "progress": 0
                    ]
                    if let data = try? JSONSerialization.data(withJSONObject: payload),
                       let json = String(data: data, encoding: .utf8) {
                        self.handleRemoteTransferPaused(json)
                    }
                }
            }
        }
        return true
    }

    private func resetReceiveStallTimer(connection: NWConnection, fileHandle: FileHandle?) {
        receiveStallTimer?.cancel()
        lastReceiveActivityAt = ProcessInfo.processInfo.systemUptime
        let work = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.pauseReceive(connection: connection, fileHandle: fileHandle, reason: "Transfer paused (connection stalled)")
        }
        receiveStallTimer = work
        queue.asyncAfter(deadline: .now() + receiveStallTimeout, execute: work)
    }

    private func cancelReceiveStallTimer() {
        receiveStallTimer?.cancel()
        receiveStallTimer = nil
    }

    private func pauseReceive(connection: NWConnection, fileHandle: FileHandle?, reason: String) {
        guard activeReceiveConnection === connection else {
            connection.cancel()
            return
        }
        cancelReceiveStallTimer()
        connection.cancel()
        diskWriteQueue.sync {
            fileHandle?.synchronizeFile()
            fileHandle?.closeFile()
        }
        let transferId = activeReceiveTransferId
        let partURL = activeReceiveFileURL
        if let transferId {
            persistCurrentDurableCheckpoint(for: transferId)
        }
        activeReceiveConnection = nil
        activeReceiveFileHandle = nil
        activeReceiveFileURL = nil
        activeReceiveTransferId = nil

        if isTransferCancelled(transferId) || (transferId.map { isInboundTransferUserPaused($0) } ?? false) {
            if isTransferCancelled(transferId) {
                if let partURL { try? FileManager.default.removeItem(at: partURL) }
                if let transferId { deleteStagedReceiveArtifacts(for: transferId) }
            }
            DispatchQueue.main.async {
                self.hasActiveClient = false
                self.stopSpeedTimer()
                self.transferSpeedString = ""
            }
            return
        }

        print("[ClipSyncRecovery] incoming transfer=\(transferId ?? "unknown") reason=\(reason)")
        let isStall = reason.localizedCaseInsensitiveContains("stalled")
        let networkInterruption = isStall ||
            reason.localizedCaseInsensitiveContains("connection dropped") ||
            reason.localizedCaseInsensitiveContains("network changed") ||
            reason.localizedCaseInsensitiveContains("endpoint changed")
        DispatchQueue.main.async {
            if networkInterruption,
               self.retryIncomingOnLocalRoute(transferId, fileName: self.currentTransferFileName, totalSize: self.transferTotalBytes) {
                self.hasActiveClient = false
                self.stopSpeedTimer()
                return
            }
            if networkInterruption, let transferId, self.incomingLocalRetryCounts[transferId] != nil {
                self.clearTransferAccepted(transferId)
            }
            let alreadyAccepted = self.isTransferAccepted(transferId)
            let shouldAutoContinue = networkInterruption && self.shouldAutoContinueViaCloud(for: isStall ? .wifiStall : .wifiDisconnect)
            if alreadyAccepted || !shouldAutoContinue {
                self.notifyAndroidTransferPaused(direction: "receive", transferId: transferId)
            }
            self.hasActiveClient = false
            self.stopSpeedTimer()
            self.transferSpeedString = ""
            self.lastError = reason
            if alreadyAccepted {
                self.isTransferPaused = false
            } else if shouldAutoContinue {
                self.pausedTransferId = transferId
                self.isTransferPaused = false
                self.pausedTransferDirection = "receive"
                var payload: [String: Any] = [
                    "type": "transfer_choice",
                    "choice": "continue_cloud"
                ]
                if let transferId, !transferId.isEmpty {
                    payload["transfer_id"] = transferId
                }
                WakeupReceiver.shared.pushToAndroid(json: payload)
                self.initiateCloudContinuation(transferId: transferId)
            } else {
                self.pausedTransferId = transferId
                self.isTransferPaused = true
                self.pausedTransferDirection = "receive"
            }
        }
    }

    private enum AutoCloudTrigger {
        case differentNetwork
        case localUnreachable
        case wifiDisconnect
        case wifiStall
    }

    private func shouldAutoContinueViaCloud(for trigger: AutoCloudTrigger) -> Bool {
        if MacSettingsStore.isFullOfflineModeEnabled { return false }
        if MacSettingsStore.avoidExpensiveCloudNetworkEnabled &&
            CloudTransferCoordinator.shared.isCurrentPathExpensiveOrConstrained {
            return false
        }
        let autoSend = MacSettingsStore.autoSendCloudDiffNetEnabled
        switch trigger {
        case .differentNetwork:
            return autoSend
        case .localUnreachable:
            return autoSend || MacSettingsStore.fallbackCloudStallEnabled
        case .wifiDisconnect:
            return MacSettingsStore.autoContinueCloudDisconnectEnabled ||
                (autoSend && !isOnSameLocalNetworkAsAndroid())
        case .wifiStall:
            return MacSettingsStore.fallbackCloudStallEnabled ||
                (autoSend && !isOnSameLocalNetworkAsAndroid())
        }
    }

    private func isOnSameLocalNetworkAsAndroid() -> Bool {
        guard let local = WakeupReceiver.shared.localInterfaceInfo else { return false }
        guard let remote = WakeupReceiver.shared.lastAndroidIp, !remote.isEmpty else { return true }
        return WakeupReceiver.isSameLocalSubnet(local.ip, remote, netmask: local.netmask)
    }

    private func pauseSend(connection: NWConnection?, reason: String) {
        guard let connection,
              activeSendConnection === connection,
              !sendPauseRequested else { return }
        sendPauseRequested = true
        pendingSendPauseReason = reason
        connection.cancel()
    }

    /// The Android hotspot remains available when the Mac leaves it, so Android
    /// cannot infer this loss from its own network state. Notify it over the
    /// already-subscribed BLE control channel as soon as macOS detects the path
    /// change; TCP timeout remains only as a fallback if BLE is unavailable.
    private func notifyAndroidTransferPaused(
        direction: String,
        transferId: String? = nil,
        fileName: String? = nil
    ) {
        if isTransferCancelled(transferId) { return }
        let progress = direction == "send" ? sendFileProgress : transferProgress
        var payload: [String: Any] = [
            "type": "transfer_paused",
            "direction": direction,
            "filename": fileName ?? currentTransferFileName ?? "File",
            "progress": progress
        ]
        if let transferId {
            payload["transfer_id"] = transferId
        }
        WakeupReceiver.shared.pushToAndroid(json: payload)
    }

    func respondToResumeOffsetQuery(_ request: String) {
        let parts = request.split(separator: ":", omittingEmptySubsequences: false)
        guard let rawId = parts.first, !rawId.isEmpty else { return }
        let transferId = String(rawId)
        if isTransferCancelled(transferId) {
            WakeupReceiver.shared.pushToAndroid(json: [
                "type": "transfer_cancel",
                "transfer_id": transferId
            ])
            return
        }
        let supportsCommitAck = parts.dropFirst().contains("ack1")
        var response: [String: Any] = [
            "type": "resume_offset",
            "transfer_id": transferId,
            "offset": stagedOffset(for: transferId, includeCompleted: supportsCommitAck)
        ]
        if supportsCommitAck {
            response["commit_ack"] = true
        }
        WakeupReceiver.shared.pushToAndroid(json: response)
    }

    private func resolveCurrentPausedOrActiveTransferId() -> String? {
        if isTransferPaused, let pausedTransferId, !pausedTransferId.isEmpty {
            return pausedTransferId
        }
        if pausedTransferDirection == "send" || isSendingFile {
            return pausedAwaitingChoiceSendTransfer?.transferId
                ?? activeSendTransfer?.transferId
                ?? queuedAndroidTransfers.first?.transferId
        }
        return activeReceiveTransferId ?? pausedTransferId
    }

    /// Called when the user selects "Later on WiFi", "Continue", or "Cancel" on the Mac.
    /// Sends a BLE ping so Android immediately updates its dialog / queue / cancellation state too.
    func selectPausedTransferOption(_ choice: String) {
        let transferId = resolveCurrentPausedOrActiveTransferId()
        if choice == "continue_cloud" {
            if pausedTransferDirection == "send" || pausedAwaitingChoiceSendTransfer != nil {
                let batchIds = queuedAndroidTransfers
                    .filter { !isTransferCancelled($0.transferId) && !isOutboundTransferUserPaused($0.transferId) }
                    .map(\.transferId)
                markCloudBatchApproved(batchIds)
            }
            var payload: [String: Any] = [
                "type": "transfer_choice",
                "choice": choice
            ]
            if let transferId, !transferId.isEmpty {
                payload["transfer_id"] = transferId
            }
            WakeupReceiver.shared.pushToAndroid(json: payload)
            applyTransferChoice(choice, transferId: transferId)
            return
        }
        if choice == "cancel" {
            if let transferId, !transferId.isEmpty {
                WakeupReceiver.shared.pushToAndroid(json: [
                    "type": "transfer_cancel",
                    "transfer_id": transferId
                ])
                TransferReconciliationManager.shared.sendTransferEvent(
                    event: TransferReconciliationConstants.eventCancel,
                    transfer: TransferReconciliationAuthState(
                        transferId: transferId,
                        direction: pausedTransferDirection,
                        state: TransferReconciliationConstants.stateCancelled
                    )
                )
                handleRemoteTransferCancellation(transferId)
            } else {
                // Fallback when an older v1 peer paused without a transfer ID
                if pausedTransferDirection == "send" {
                    cancelSend()
                } else {
                    cancelReceive()
                }
            }
            return
        }
        var payload: [String: Any] = [
            "type": "transfer_choice",
            "choice": choice,
            "scope": "batch"
        ]
        if let transferId, !transferId.isEmpty {
            payload["transfer_id"] = transferId
        }
        WakeupReceiver.shared.pushToAndroid(json: payload)
        applyTransferChoice(choice, transferId: transferId)
    }

    func cancelCurrentTransfer() {
        if isProcessingFile {
            cancelProcessing()
            if activeCloudTransferId == nil && activeSendTransfer == nil && activeReceiveTransferId == nil && pausedTransferId == nil {
                return
            }
        }
        let isSending = isSendingFile || (isTransferPaused && pausedTransferDirection == "send")
        let transferId = activeCloudTransferId
            ?? (isSending
                ? (activeSendTransfer?.transferId
                    ?? pausedAwaitingChoiceSendTransfer?.transferId
                    ?? pausedTransferId
                    ?? queuedAndroidTransfers.first?.transferId)
                : (activeReceiveTransferId ?? pausedTransferId))
        guard let transferId, !transferId.isEmpty else {
            if isSending { cancelSend() } else { cancelReceive() }
            return
        }
        WakeupReceiver.shared.pushToAndroid(json: [
            "type": "transfer_cancel",
            "transfer_id": transferId
        ])
        TransferReconciliationManager.shared.sendTransferEvent(
            event: TransferReconciliationConstants.eventCancel,
            transfer: TransferReconciliationAuthState(
                transferId: transferId,
                direction: isSending ? "send" : "receive",
                state: TransferReconciliationConstants.stateCancelled
            )
        )
        handleRemoteTransferCancellation(transferId)
    }

    /// Called by WakeupReceiver when Android sends a BLE "transfer_paused" ping
    /// (e.g. Android tried sharing while phone Wi-Fi is off, or Wi-Fi dropped mid-send).
    func handleRemoteTransferPaused(_ payload: String) {
        guard let data = payload.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return
        }
        let transferId = json["transfer_id"] as? String
        if isTransferCancelled(transferId) ||
            isTransferAccepted(transferId) ||
            isOutboundQueuePaused ||
            (transferId.map { isInboundTransferUserPaused($0) } ?? false) {
            return
        }
        let fileName = (json["filename"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let direction = (json["direction"] as? String) ?? "receive"
        let progress = (json["progress"] as? NSNumber)?.doubleValue ?? 0.0
        let totalSize = (json["size"] as? NSNumber)?.int64Value ?? 0
        let trigger: AutoCloudTrigger
        switch json["reason"] as? String {
        case "different_network": trigger = .differentNetwork
        case "wifi_stall": trigger = .wifiStall
        case "wifi_disconnect": trigger = .wifiDisconnect
        default: trigger = progress > 0 ? .wifiDisconnect : .differentNetwork
        }
        let allowsAutoCloud = (json["reason"] as? String) != "choice_required"

        DispatchQueue.main.async {
            if let transferId, !transferId.isEmpty {
                if self.activeCloudTransferId == transferId,
                   !CloudTransferCoordinator.shared.isTrackingTransfer(transferId) {
                    self.isCloudTransferActive = false
                    self.activeCloudTransferId = nil
                    self.hasActiveClient = false
                }
                if (totalSize > 0 && self.completedReceipt(for: transferId, totalSize: totalSize) != nil) ||
                    self.activeCloudTransferId == transferId ||
                    (direction == "receive" && self.activeReceiveConnection != nil && self.activeReceiveFileHandle != nil) ||
                    self.isTransferAccepted(transferId) || self.isTransferCancelled(transferId) {
                    return
                }
                if direction == "receive",
                   self.retryIncomingOnLocalRoute(transferId, fileName: fileName, totalSize: totalSize) {
                    return
                }
            }
            if let transferId, !transferId.isEmpty {
                self.pausedTransferId = transferId
            }
            self.pausedTransferDirection = direction
            if let fileName, !fileName.isEmpty {
                self.currentTransferFileName = fileName
            }
            if totalSize > 0 {
                self.transferTotalBytes = totalSize
            }
            if direction == "send" {
                self.sendFileProgress = min(max(progress, 0.0), 1.0)
            } else {
                self.transferProgress = min(max(progress, 0.0), 1.0)
            }
            self.transferChoiceNotice = nil
            self.hasActiveClient = false
            self.stopSpeedTimer()
            self.isTransferPaused = true
            if direction == "receive",
               self.pausedAwaitingChoiceSendTransfer == nil,
               allowsAutoCloud,
               let transferId, !transferId.isEmpty,
               self.shouldAutoContinueViaCloud(for: trigger) {
                self.selectPausedTransferOption("continue_cloud")
            }
        }
    }

    /// Called by WakeupReceiver when Android sends a BLE "transfer_choice" ping.
    func handleRemoteTransferChoice(_ choice: String) {
        let parts = choice.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false)
        let action = String(parts.first ?? "")
        let transferId = parts.count > 1 ? String(parts[1]) : nil
        if action == "cancel" {
            if let transferId, !transferId.isEmpty {
                handleRemoteTransferCancellation(transferId)
            } else if let currentPaused = pausedTransferId {
                handleRemoteTransferCancellation(currentPaused)
            }
            return
        }
        if action == "continue_cloud" {
            let effectiveId = (transferId?.isEmpty == false ? transferId : nil) ?? pausedTransferId
            DispatchQueue.main.async {
                guard let effectiveId, !self.isTransferCancelled(effectiveId) else { return }
                self.adoptRemoteCloudContinuation(transferId: effectiveId)
                CloudTransferCoordinator.shared.handlePushWakeup(transferId: effectiveId, action: "continue_cloud")
            }
            return
        }
        applyTransferChoice(action, transferId: transferId)
    }

    private func adoptRemoteCloudContinuation(transferId: String) {
        let outbound = [pausedAwaitingChoiceSendTransfer, activeSendTransfer, cloudActiveOutboundTransfers[transferId]]
            .compactMap { $0 }
            .first(where: { $0.transferId == transferId })
            ?? queuedAndroidTransfers.first(where: { $0.transferId == transferId })
        if let outbound {
            cloudActiveOutboundTransfers[transferId] = outbound
            if pausedAwaitingChoiceSendTransfer?.transferId == transferId {
                pausedAwaitingChoiceSendTransfer = nil
            }
            queuedAndroidTransfers.removeAll { $0.transferId == transferId }
            markCloudBatchApproved(
                queuedAndroidTransfers
                    .filter { !isTransferCancelled($0.transferId) && !isOutboundTransferUserPaused($0.transferId) }
                    .map(\.transferId)
            )
            refreshPendingTransferNames()
        }
        let direction = outbound == nil ? "receive" : "send"
        let fileName = outbound.map { $0.displayName ?? $0.url.lastPathComponent }
            ?? androidQueuedFiles.first(where: { $0.id == transferId })?.name
            ?? currentTransferFileName
            ?? "File"
        beginCloudTransferUI(
            transferId: transferId,
            fileName: fileName,
            direction: direction,
            totalBytes: transferTotalBytes,
            statusNotice: "Continuing over Internet…"
        )
        guard direction == "send" else { return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 60) {
            guard self.activeCloudTransferId == transferId,
                  !self.isTransferCancelled(transferId),
                  !CloudTransferCoordinator.shared.isTrackingTransfer(transferId) else { return }
            self.failCloudTransferUI(
                transferId: transferId,
                direction: direction,
                message: "Android did not start the Internet transfer."
            )
        }
    }

    private func resetIdleTransferDisplay() {
        guard !isSendingFile, !isCloudTransferActive, !isTransferPaused, !isProcessingFile,
              activeSendTransfer == nil, activeReceiveTransferId == nil else { return }
        hasActiveClient = false
        sendFileProgress = 0
        transferProgress = 0
        bytesReceived = 0
        transferTotalBytes = 0
        currentTransferFileName = nil
        transferChoiceNotice = nil
        stopSpeedTimer()
    }

    private func scheduleIdleTransferDisplayReset() {
        DispatchQueue.main.async { self.resetIdleTransferDisplay() }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { self.resetIdleTransferDisplay() }
    }

    func handleRemoteTransferCancellation(_ transferId: String) {
        guard !transferId.isEmpty else { return }
        markTransferCancelled(transferId)
        clearCloudBatchApproval(transferId)
        DispatchQueue.main.async { self.incomingLocalRetryCounts.removeValue(forKey: transferId) }
        clearLocalTransmissionFlag(transferId)
        deleteStagedReceiveArtifacts(for: transferId)
        DispatchQueue.main.async {
            let wasActiveCloud = (self.activeCloudTransferId == transferId)
            if wasActiveCloud {
                self.isCloudTransferActive = false
                self.activeCloudTransferId = nil
                self.isSendingFile = false
                self.hasActiveClient = false
                self.isTransferPaused = false
                self.pausedTransferId = nil
                self.transferProgress = 0
                self.sendFileProgress = 0
                self.bytesReceived = 0
                self.transferTotalBytes = 0
                self.currentTransferFileName = nil
                self.transferSpeedString = ""
                self.transferChoiceNotice = nil
                self.transferProgressByID.removeValue(forKey: transferId)
                self.stopSpeedTimer()
            }
            let cancelledCloudOutbound = self.cloudActiveOutboundTransfers.removeValue(forKey: transferId)
            if let cloudOutbound = cancelledCloudOutbound {
                self.cleanupTemporaryArtifact(for: cloudOutbound)
            }
            CloudTransferCoordinator.shared.cancelTransfer(transferId: transferId)
            self.removeAndroidQueuedTransfer(transferId)
            if self.pausedAwaitingChoiceSendTransfer?.transferId == transferId ||
                self.activeSendTransfer?.transferId == transferId ||
                self.queuedAndroidTransfers.contains(where: { $0.transferId == transferId }) {
                self.cancelSend(transferId: transferId)
            }
            if self.activeReceiveTransferId == transferId ||
                (self.isTransferPaused && self.pausedTransferDirection == "receive" &&
                    (self.pausedTransferId == transferId || self.pausedTransferId == nil)) {
                self.cancelReceive(transferId: transferId)
            }
            if self.pausedTransferId == transferId {
                self.pausedTransferId = nil
                self.isTransferPaused = false
                self.currentTransferFileName = nil
                self.transferChoiceNotice = nil
                self.transferSpeedString = ""
                self.transferProgress = 0
                self.sendFileProgress = 0
                self.bytesReceived = 0
                self.transferTotalBytes = 0
                self.stopSpeedTimer()
            }
            if cancelledCloudOutbound != nil || wasActiveCloud {
                self.sendNextQueuedFileIfNeeded()
            }
            self.scheduleIdleTransferDisplayReset()
        }
    }

    private func applyTransferChoice(_ choice: String, transferId: String? = nil) {
        DispatchQueue.main.async {
            if choice == "continue_cloud" {
                let effectiveId = transferId ?? self.resolveCurrentPausedOrActiveTransferId()
                self.initiateCloudContinuation(transferId: effectiveId)
                return
            }
            let effectiveId = transferId ?? self.pausedTransferId
            if let effectiveId, self.isTransferCancelled(effectiveId) {
                return
            }
            if let effectiveId, !effectiveId.isEmpty {
                self.markTransferAccepted(effectiveId)
            }
            if self.pausedTransferDirection == "send" || self.pausedAwaitingChoiceSendTransfer != nil {
                for item in self.queuedAndroidTransfers where !self.isTransferCancelled(item.transferId) {
                    self.markTransferAccepted(item.transferId)
                }
            }

            if let awaiting = self.pausedAwaitingChoiceSendTransfer,
               (effectiveId == nil || awaiting.transferId == effectiveId) {
                self.pausedAwaitingChoiceSendTransfer = nil
                if !self.isTransferCancelled(awaiting.transferId),
                   !self.queuedAndroidTransfers.contains(where: { $0.transferId == awaiting.transferId }) {
                    self.queuedAndroidTransfers.insert(awaiting, at: 0)
                }
                self.refreshPendingTransferNames()
            } else if let effectiveId,
                      let index = self.queuedAndroidTransfers.firstIndex(where: { $0.transferId == effectiveId }),
                      index > 0 {
                let accepted = self.queuedAndroidTransfers.remove(at: index)
                self.queuedAndroidTransfers.insert(accepted, at: 0)
                self.refreshPendingTransferNames()
            }

            if effectiveId == nil || self.pausedTransferId == effectiveId {
                self.pausedTransferId = nil
                self.isTransferPaused = false
                self.transferProgress = 0
                self.sendFileProgress = 0
                self.bytesReceived = 0
                self.transferTotalBytes = 0
                self.currentTransferFileName = nil
                self.transferSpeedString = ""
            }
            self.transferChoiceNotice = nil
            self.lastError = nil

            // Keep staged partial and let the route monitor automatically retry accepted outbound items.
            if self.hasAutoResumableQueuedTransfers {
                self.queuedTransferRetryAttempt = 0
                if self.canAttemptRecoveryOnCurrentRoute() {
                    self.resumeQueuedTransferWhenRouteReturns = true
                    self.scheduleRouteSettledRecovery(delay: 0.25)
                } else {
                    self.resumeQueuedTransferWhenRouteReturns = false
                }
            }
        }
    }

    private func scheduleRouteSettledRecovery(delay: TimeInterval) {
        routeSettleWorkItem?.cancel()
        guard resumeQueuedTransferWhenRouteReturns,
              hasAutoResumableQueuedTransfers,
              canAttemptRecoveryOnCurrentRoute() else {
            routeSettleWorkItem = nil
            return
        }
        let work = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.routeSettleWorkItem = nil
            self.resumeQueuedTransferIfPossible()
        }
        routeSettleWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: work)
    }

    private func resumeQueuedTransferIfPossible() {
        guard resumeQueuedTransferWhenRouteReturns,
              isLocalRouteAvailable,
              WakeupReceiver.shared.hasAndroidSubscriber,
              hasAutoResumableQueuedTransfers,
              canAttemptRecoveryOnCurrentRoute() else { return }
        resumeQueuedTransferWhenRouteReturns = false
        routeSettleWorkItem?.cancel()
        routeSettleWorkItem = nil
        queuedTransferRetryWorkItem?.cancel()
        queuedTransferRetryWorkItem = nil
        isTransferPaused = false
        transferChoiceNotice = nil
        sendNextQueuedFileIfNeeded()
    }

    private func requestQueuedTransferRecovery() {
        guard hasAutoResumableQueuedTransfers,
              canAttemptRecoveryOnCurrentRoute() else {
            resumeQueuedTransferWhenRouteReturns = false
            return
        }
        resumeQueuedTransferWhenRouteReturns = true
        scheduleQueuedTransferRetry()
    }

    private func scheduleQueuedTransferRetry() {
        guard resumeQueuedTransferWhenRouteReturns,
              hasAutoResumableQueuedTransfers,
              queuedTransferRetryWorkItem == nil,
              canAttemptRecoveryOnCurrentRoute() else { return }

        let delay = max(2.0, min(pow(2.0, Double(queuedTransferRetryAttempt)), 30.0))
        queuedTransferRetryAttempt = min(queuedTransferRetryAttempt + 1, 5)
        let workItem = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.queuedTransferRetryWorkItem = nil
            self.refreshLocalRouteState(reason: "queued transfer retry")
            self.resumeQueuedTransferIfPossible()
            self.scheduleQueuedTransferRetry()
        }
        queuedTransferRetryWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: workItem)
    }

    private func startRouteProbeTimerIfNeeded() {
        guard routeProbeTimer == nil else { return }
        let timer = DispatchSource.makeTimerSource(queue: .main)
        timer.schedule(deadline: .now() + 3, repeating: 3)
        timer.setEventHandler { [weak self] in
            self?.refreshLocalRouteState(reason: "endpoint poll")
        }
        routeProbeTimer = timer
        timer.resume()
    }

    private func refreshLocalRouteState(
        reason: String,
        pathSatisfied: Bool? = nil,
        forceAnnounce: Bool = false
    ) {
        dispatchPrecondition(condition: .onQueue(.main))
        if let pathSatisfied {
            isNetworkPathSatisfied = pathSatisfied
        }

        let ip = WakeupReceiver.shared.localIPv4Address
        let port = dynamicPort
        let endpointReady = isNetworkPathSatisfied && isListening &&
            port > 0 && ip?.isEmpty == false
        let endpointKey = endpointReady ? "\(ip!):\(port)" : nil
        let endpointChanged = endpointKey != lastObservedLocalEndpoint
        let hadEndpoint = lastObservedLocalEndpoint != nil
        lastObservedLocalEndpoint = endpointKey
        isLocalRouteAvailable = endpointReady

        if endpointChanged {
            incompatibleRouteSignature = nil
            queuedTransferRetryAttempt = 0
            queuedTransferRetryWorkItem?.cancel()
            queuedTransferRetryWorkItem = nil
        }

        if hadEndpoint && endpointChanged {
            print("[ClipSyncRecovery] local endpoint changed to \(endpointKey ?? "unavailable"); interrupting stale TCP")
            queue.async { [weak self] in
                guard let self else { return }
                if let connection = self.activeReceiveConnection,
                   self.activeReceiveFileHandle != nil {
                    self.pauseReceive(
                        connection: connection,
                        fileHandle: self.activeReceiveFileHandle,
                        reason: "Transfer paused — local endpoint changed"
                    )
                } else if let connection = self.activeSendConnection {
                    self.pauseSend(connection: connection, reason: "Transfer paused — local endpoint changed")
                }
            }
        }

        if endpointReady, endpointChanged || forceAnnounce {
            publishLocalRouteReady(ip: ip!, port: port, reason: reason)
        }
        if endpointReady {
            if endpointChanged {
                // Allow 1.5s for macOS Wi-Fi DHCP/NECP routing table to settle before opening TCP.
                if hasAutoResumableQueuedTransfers && !isTransferPaused {
                    resumeQueuedTransferWhenRouteReturns = true
                    scheduleRouteSettledRecovery(delay: 1.5)
                }
            } else if reason != "endpoint poll" &&
                        queuedTransferRetryWorkItem == nil &&
                        routeSettleWorkItem == nil {
                resumeQueuedTransferIfPossible()
            }
        } else if resumeQueuedTransferWhenRouteReturns {
            routeSettleWorkItem?.cancel()
            routeSettleWorkItem = nil
            scheduleQueuedTransferRetry()
        }
    }

    private func publishLocalRouteReady(ip: String, port: Int, reason: String) {
        let delivered = WakeupReceiver.shared.pushToAndroid(json: [
            "type": "local_route_ready",
            "mac_ip": ip,
            "tcp_port": port
        ])
        print("[ClipSyncRecovery] local route ready \(ip):\(port) reason=\(reason) bleQueued=\(delivered)")
    }

    func androidBLESubscriptionDidRestore() {
        DispatchQueue.main.async {
            self.refreshLocalRouteState(reason: "Android BLE subscribed", forceAnnounce: true)
        }
    }

    func announceLocalRouteAfterAndroidProbe() {
        DispatchQueue.main.async {
            self.refreshLocalRouteState(reason: "Android endpoint probe", forceAnnounce: true)
        }
    }

    private func startNetworkMonitorIfNeeded() {
        guard networkMonitor == nil else { return }
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let localInfo = WakeupReceiver.shared.localInterfaceInfo
            let currentIface = localInfo?.interfaceName
            let currentIp = localInfo?.ip
            let satisfiedWithLan = path.status == .satisfied && currentIp != nil
            let wasSatisfied = self.lastSatisfiedIPv4Address != nil
            let networkRestored = !wasSatisfied && satisfiedWithLan
            let interfaceChanged = wasSatisfied && (
                !satisfiedWithLan ||
                currentIface != self.lastSatisfiedInterfaceKey ||
                currentIp != self.lastSatisfiedIPv4Address
            )

            if satisfiedWithLan {
                self.lastSatisfiedInterfaceKey = currentIface
                self.lastSatisfiedIPv4Address = currentIp
            } else {
                self.lastSatisfiedInterfaceKey = nil
                self.lastSatisfiedIPv4Address = nil
            }

            DispatchQueue.main.async {
                self.refreshLocalRouteState(
                    reason: "NWPathMonitor",
                    pathSatisfied: satisfiedWithLan,
                    forceAnnounce: satisfiedWithLan &&
                        (networkRestored || interfaceChanged)
                )
            }

            let routeChanged = networkRestored || interfaceChanged
            if (!satisfiedWithLan || routeChanged),
               let rxConn = self.activeReceiveConnection,
               self.activeReceiveFileHandle != nil {
                self.pauseReceive(connection: rxConn, fileHandle: self.activeReceiveFileHandle, reason: "Transfer paused — network changed")
            } else if (!satisfiedWithLan || routeChanged),
                      let txConn = self.activeSendConnection {
                self.pauseSend(connection: txConn, reason: "Transfer paused — network changed")
            }
        }
        monitor.start(queue: queue)
        networkMonitor = monitor
        DispatchQueue.main.async { self.startRouteProbeTimerIfNeeded() }
    }
    // MARK: - Start / Stop

    func start() {
        guard listener == nil else {
            return
        }
        cleanupExpiredStaging()


        let tcpOptions = NWProtocolTCP.Options()
        tcpOptions.noDelay = true
        let params = NWParameters(tls: nil, tcp: tcpOptions)
        params.allowLocalEndpointReuse = true
        // Explicitly force IPv4 so Android (192.168.x.x) can reach us.
        // NWParameters.tcp defaults to dual-stack but macOS often binds
        // to IPv6 only in practice. Setting ip.version = .v4 on the
        // protocol stack is the reliable way to ensure IPv4 binding.
        if let ip = params.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options {
            ip.version = .v4
        }

        do {
            let tcpListener = try NWListener(using: params) // Binds to any available ephemeral port
            advertiseBonjour(on: tcpListener)
            listener = tcpListener
        } catch {
            Crashlytics.crashlytics().record(error: error)
            lastError = "Failed to create listener: \(error.localizedDescription)"
            return
        }

        listener?.stateUpdateHandler = { [weak self] state in
            DispatchQueue.main.async {
                switch state {
                case .ready:
                    self?.isListening = true
                    self?.lastError   = nil
                    if let p = self?.listener?.port?.rawValue {
                        self?.dynamicPort = Int(p)
                    }
                    self?.refreshLocalRouteState(
                        reason: "TCP listener ready",
                        forceAnnounce: true
                    )
                    if self?.listener?.service != nil {
                    }
                case .failed(let err):
                    self?.isListening = false
                    self?.lastError   = err.localizedDescription
                default:
                    break
                }
            }
        }

        listener?.newConnectionHandler = { [weak self] connection in
            DispatchQueue.main.async {
                self?.didAcceptClientConnection = true
            }
            self?.handleConnection(connection)
        }

        listener?.start(queue: queue)
        startNetworkMonitorIfNeeded()
    }

    func stop() {
        networkMonitor?.cancel()
        networkMonitor = nil
        lastSatisfiedInterfaceKey = nil
        lastSatisfiedIPv4Address = nil
        routeProbeTimer?.cancel()
        routeProbeTimer = nil
        routeSettleWorkItem?.cancel()
        routeSettleWorkItem = nil
        queuedTransferRetryWorkItem?.cancel()
        queuedTransferRetryWorkItem = nil
        incompatibleRouteSignature = nil
        isNetworkPathSatisfied = false
        lastObservedLocalEndpoint = nil
        isLocalRouteAvailable = false
        listener?.cancel()
        listener = nil
        DispatchQueue.main.async { 
            self.isListening = false 
            self.hasActiveClient = false
            self.didAcceptClientConnection = false
        }
    }

    /// Handles an incoming small payload transferred directly via BLE.
    func handleDirectBLEPayload(base64Encrypted: String, type: String) {
        if type != "file" && (!ClipboardManager.shared.syncToMac || ClipboardManager.shared.isSyncPaused) {
            return
        }
        guard let data = Data(base64Encoded: base64Encrypted),
              let decrypted = decryptChunk(data) else {
            return
        }
        
        let typeCode: UInt8
        switch type {
        case "text": typeCode = 0x01
        case "image": typeCode = 0x02
        case "file": typeCode = 0x03
        default: typeCode = 0x01
        }
        
        deliver(data: decrypted, typeCode: typeCode, fileName: nil, fileUrl: nil)
    }

    // MARK: - mDNS / Bonjour advertisement

    private let bonjourType = "_clipsync._tcp"

    /// Advertises "_clipsync._tcp." with a TXT record containing the pairingId.
    /// This allows Android to find exactly this Mac (not any other ClipSync Mac on
    /// the same network) by matching the pairingId from the QR code.
    private func advertiseBonjour(on listener: NWListener) {
        let macName = Host.current().localizedName ?? "ClipSync Mac"
        let pairingId = PairingManager.shared.pairingId ?? ""
        let pairingHash = pairingId.isEmpty ? "" : {
            let digest = SHA256.hash(data: Data(pairingId.utf8))
            return digest.prefix(8).map { String(format: "%02x", $0) }.joined()
        }()

        var txt = NWTXTRecord()
        txt["v"]         = "2"
        txt["pidHash"]   = pairingHash
        txt["device"]    = macName

        listener.service = NWListener.Service(
            name:      macName,
            type:      bonjourType,
            domain:    nil,
            txtRecord: txt
        )
    }

    // MARK: - Connection handling

    private func handleConnection(_ connection: NWConnection) {
        connection.start(queue: queue)

        // Do NOT assign activeReceiveConnection until header validation and auth succeed.
        // Read the 24-byte header first
        readExact(connection: connection, length: 24) { [weak self] headerData in
            guard let self, let headerData else {
                connection.cancel()
                return
            }
            self.processHeader(headerData, connection: connection)
        }
    }

    private func processHeader(_ data: Data, connection: NWConnection) {
        guard data.count == 24 else { connection.cancel(); return }

        var offset = 0

        let actualMagic = data.readUInt32BE(at: offset); offset += 4
        guard actualMagic == magic else {
            connection.cancel()
            return
        }

        let version = data[offset]; offset += 1
        let typeCode = data[offset]; offset += 1
        offset += 2  // reserved

        let totalSize = data.readInt64BE(at: offset); offset += 8
        let _ = data.readInt64BE(at: offset)   // offset += 8

        let maxAllowedSize: Int64 = (typeCode == 0x01 || typeCode == 0x02)
            ? (50 * 1024 * 1024)
            : (50 * 1024 * 1024 * 1024)
        guard totalSize >= 0, totalSize <= maxAllowedSize else {
            connection.cancel()
            return
        }


        if typeCode == 0x99 {
            connection.cancel()
            DispatchQueue.main.async {
                NotificationCenter.default.post(name: NSNotification.Name("DiagnosticTCPPingReceived"), object: nil)
            }
            return
        }

        if (typeCode == 0x01 || typeCode == 0x02) && (!ClipboardManager.shared.syncToMac || ClipboardManager.shared.isSyncPaused) {
            connection.cancel()
            return
        }

        // Read filename length (4 bytes) and then filename for ALL types (Android always sends it).
        // Do NOT reset UI state or start speedTimer until header validation & auth succeed.
        readExact(connection: connection, length: 4) { [weak self] lenData in
            guard let self, let lenData else { connection.cancel(); return }
            let nameLen = Int(lenData.readUInt32BE(at: 0))
            if nameLen > 0 && nameLen < 2048 {
                self.readExact(connection: connection, length: nameLen) { nameData in
                    let rawName = nameData.flatMap { String(data: $0, encoding: .utf8) } ?? "ClipSync_\(Int(Date().timeIntervalSince1970))"
                    let fileName = self.safeFileName(rawName)
                    self.readResumePreamble(connection: connection, version: version, totalSize: totalSize) { transferId, resumeOffset in
                        guard let resumeOffset else {
                            connection.cancel()
                            return
                        }
                        self.beginReceivePayload(
                            connection: connection, totalSize: totalSize, typeCode: typeCode,
                            fileName: fileName, transferId: transferId, resumeOffset: resumeOffset,
                            protocolVersion: version
                        )
                    }
                }
            } else {
                let fallbackName = "ClipSync_\(Int(Date().timeIntervalSince1970))"
                self.readResumePreamble(connection: connection, version: version, totalSize: totalSize) { transferId, resumeOffset in
                    guard let resumeOffset else {
                        connection.cancel()
                        return
                    }
                    self.beginReceivePayload(
                        connection: connection, totalSize: totalSize, typeCode: typeCode,
                        fileName: fallbackName, transferId: transferId, resumeOffset: resumeOffset,
                        protocolVersion: version
                    )
                }
            }
        }
    }

    /// Version 2 carries a transfer ID and the receiver-confirmed offset after
    /// the filename preamble. Version 1 uses the existing zero-offset path.
    private func readResumePreamble(
        connection: NWConnection,
        version: UInt8,
        totalSize: Int64,
        completion: @escaping (String?, Int64?) -> Void
    ) {
        guard version >= 2 else {
            completion(nil, 0)
            return
        }
        readExact(connection: connection, length: 2) { [weak self] lengthData in
            guard let self, let lengthData else { completion(nil, nil); return }
            let idLength = Int(lengthData.readUInt16BE(at: 0))
            guard (1...128).contains(idLength) else { completion(nil, nil); return }
            self.readExact(connection: connection, length: idLength) { idData in
                guard let idData, let transferId = String(data: idData, encoding: .utf8) else {
                    completion(nil, nil); return
                }
                self.readExact(connection: connection, length: 8) { offsetData in
                    guard let offsetData else { completion(nil, nil); return }
                    let offset = offsetData.readInt64BE(at: 0)
                    guard offset >= 0, offset <= totalSize else { completion(nil, nil); return }
                    completion(transferId, offset)
                }
            }
        }
    }

    private func beginReceivePayload(
        connection: NWConnection,
        totalSize: Int64,
        typeCode: UInt8,
        fileName: String,
        transferId: String?,
        resumeOffset: Int64,
        protocolVersion: UInt8
    ) {
        if typeCode == 0x07 {
            guard totalSize > 0, totalSize <= 4 * 1024 * 1024 else { connection.cancel(); return }
            readExact(connection: connection, length: 4) { [weak self] lengthData in
                guard let self, let lengthData, Int64(lengthData.readUInt32BE(at: 0)) == totalSize else {
                    connection.cancel()
                    return
                }
                self.readExact(connection: connection, length: Int(totalSize)) { [weak self] payload in
                    defer { connection.cancel() }
                    guard let self, let payload, let decoded = self.decryptChunk(payload) else { return }
                    self.handleAndroidQueueBatch(decoded)
                }
            }
            return
        }
        if isTransferCancelled(transferId) || (transferId.map { isInboundTransferUserPaused($0) } ?? false) {
            if isTransferCancelled(transferId), let transferId {
                deleteStagedReceiveArtifacts(for: transferId)
            }
            connection.cancel()
            DispatchQueue.main.async {
                self.hasActiveClient = false
                self.stopSpeedTimer()
            }
            return
        }
        if typeCode == 0x04 {
            // Gate plaintext UltraFast mode behind local toggle AND pairing-key HMAC trailer.
            guard MacSettingsStore.isUltraFastEnabled else {
                connection.cancel()
                return
            }
            readExact(connection: connection, length: 32) { [weak self] providedMac in
                guard let self,
                      let providedMac,
                      self.verifyUltraFastHeaderHmac(
                          providedMac: providedMac,
                          protocolVersion: Int(protocolVersion),
                          typeCode: Int(typeCode),
                          totalSize: totalSize,
                          fileName: fileName,
                          transferId: transferId,
                          resumeOffset: resumeOffset
                      ) else {
                    connection.cancel()
                    return
                }
                self.startValidatedReceivePayload(
                    connection: connection,
                    totalSize: totalSize,
                    typeCode: typeCode,
                    fileName: fileName,
                    transferId: transferId,
                    resumeOffset: resumeOffset,
                    protocolVersion: protocolVersion
                )
            }
            return
        }
        startValidatedReceivePayload(
            connection: connection,
            totalSize: totalSize,
            typeCode: typeCode,
            fileName: fileName,
            transferId: transferId,
            resumeOffset: resumeOffset,
            protocolVersion: protocolVersion
        )
    }

    private func computeUltraFastHeaderHmac(
        key: SymmetricKey,
        protocolVersion: Int,
        typeCode: Int,
        totalSize: Int64,
        fileName: String,
        transferId: String?,
        resumeOffset: Int64
    ) -> Data {
        let canonical = "CLSY-UF-AUTH-V1\n\(protocolVersion)\n\(typeCode)\n\(totalSize)\n\(fileName)\n\(transferId ?? "")\n\(resumeOffset)"
        let mac = HMAC<SHA256>.authenticationCode(for: Data(canonical.utf8), using: key)
        return Data(mac)
    }

    private func verifyUltraFastHeaderHmac(
        providedMac: Data,
        protocolVersion: Int,
        typeCode: Int,
        totalSize: Int64,
        fileName: String,
        transferId: String?,
        resumeOffset: Int64
    ) -> Bool {
        guard providedMac.count == 32,
              let hexKey = KeychainHelper.getEncryptionKey(),
              hexKey.count == 64,
              let keyData = hexKey.hexToData() else {
            return false
        }
        let key = SymmetricKey(data: keyData)
        let canonical = "CLSY-UF-AUTH-V1\n\(protocolVersion)\n\(typeCode)\n\(totalSize)\n\(fileName)\n\(transferId ?? "")\n\(resumeOffset)"
        return HMAC<SHA256>.isValidAuthenticationCode(providedMac, authenticating: Data(canonical.utf8), using: key)
    }

    private func startValidatedReceivePayload(
        connection: NWConnection,
        totalSize: Int64,
        typeCode: UInt8,
        fileName: String,
        transferId: String?,
        resumeOffset: Int64,
        protocolVersion: UInt8
    ) {
        // Do not let an unrelated/unauthenticated connection clobber an active file receive.
        let isFilePayload = typeCode == 0x03 || typeCode == 0x04
        if let existing = activeReceiveConnection, existing !== connection, activeReceiveFileHandle != nil {
            let isSameTransfer = transferId != nil && activeReceiveTransferId == transferId
            if isSameTransfer {
                let staleHandle = activeReceiveFileHandle
                activeReceiveConnection = nil
                activeReceiveFileHandle = nil
                activeReceiveFileURL = nil
                activeReceiveTransferId = nil
                cancelReceiveStallTimer()
                existing.cancel()
                diskWriteQueue.sync {
                    staleHandle?.synchronizeFile()
                    staleHandle?.closeFile()
                }
            } else if isFilePayload, transferId != nil,
                      ProcessInfo.processInfo.systemUptime - lastReceiveActivityAt > 5 {
                pauseReceive(
                    connection: existing,
                    fileHandle: activeReceiveFileHandle,
                    reason: "Transfer paused — connection dropped"
                )
            } else {
                connection.cancel()
                return
            }
        }
        if protocolVersion >= 3,
           let transferId,
           resumeOffset == totalSize {
            diskWriteQueue.sync {}
            if completedReceipt(for: transferId, totalSize: totalSize) != nil {
                sendCommitAck(connection: connection)
                removeAndroidQueuedTransfer(transferId)
                DispatchQueue.main.async {
                    self.finishReceiveDisplay(transferId: transferId)
                }
                return
            }
        }
        activeReceiveConnection = connection
        activeReceiveTransferId = transferId
        diskWriteQueue.async { self.activeReceiveDiskWriteFailed = false }
        DispatchQueue.main.async {
            if isFilePayload {
                if self.pausedTransferDirection == "receive" {
                    self.isTransferPaused = false
                    self.pausedTransferId = nil
                    self.transferChoiceNotice = nil
                }
            } else if self.isSendingFile || self.isTransferPaused {
                return
            }
            self.hasActiveClient = true
            self.bytesReceived = 0
            self.transferProgress = 0
            self.transferTotalBytes = totalSize
            self.transferSpeedString = ""
            self.currentTransferFileName = fileName
            self.lastBytesSnapshot = 0
            self.startSpeedTimer()
        }
        updateAndroidQueuedFileName(fileName, transferID: transferId)
        if (typeCode == 0x03 || typeCode == 0x04),
           resumeOffset == totalSize {
            let (handle, partURL) = openStagingFile(
                for: fileName, transferId: transferId, resumeOffset: resumeOffset
            )
            guard let handle, let partURL else {
                abandonReceiveStart(connection: connection)
                return
            }
            finalizeReceivedPayload(
                connection: connection, totalSize: totalSize, typeCode: typeCode,
                payload: Data(), fileName: fileName, fileHandle: handle, fileUrl: partURL,
                transferId: transferId, protocolVersion: protocolVersion
            )
            return
        }
        var handle: FileHandle? = nil
        var destUrl: URL? = nil
        if typeCode == 0x03 || typeCode == 0x04 {
            (handle, destUrl) = openStagingFile(
                for: fileName, transferId: transferId, resumeOffset: resumeOffset
            )
            guard handle != nil, destUrl != nil else {
                abandonReceiveStart(connection: connection)
                return
            }
            activeReceiveFileHandle = handle
            activeReceiveFileURL = destUrl
        } else if resumeOffset != 0 {
            abandonReceiveStart(connection: connection)
            return
        }

        resetReceiveStallTimer(connection: connection, fileHandle: handle)
        if typeCode == 0x04 {
            readZeroCopyStream(
                connection: connection, totalSize: totalSize, typeCode: typeCode,
                fileName: fileName, fileHandle: handle, fileUrl: destUrl,
                accumulatedReceived: resumeOffset, transferId: transferId,
                protocolVersion: protocolVersion
            )
        } else {
            readChunks(
                connection: connection, totalSize: totalSize, typeCode: typeCode,
                buffer: Data(), fileName: fileName, fileHandle: handle, fileUrl: destUrl,
                accumulatedReceived: resumeOffset, transferId: transferId,
                protocolVersion: protocolVersion
            )
        }
    }

    private func abandonReceiveStart(connection: NWConnection) {
        if activeReceiveConnection === connection {
            activeReceiveConnection = nil
            activeReceiveFileHandle = nil
            activeReceiveFileURL = nil
            activeReceiveTransferId = nil
        }
        connection.cancel()
        DispatchQueue.main.async {
            self.hasActiveClient = false
            self.stopSpeedTimer()
        }
    }

    private func finishReceiveDisplay(transferId: String?) {
        if let transferId {
            incomingLocalRetryCounts.removeValue(forKey: transferId)
            clearTransferAccepted(transferId)
            transferProgressByID.removeValue(forKey: transferId)
            if pausedTransferDirection == "receive", pausedTransferId == transferId {
                isTransferPaused = false
                pausedTransferId = nil
                transferChoiceNotice = nil
            }
        }
        if let active = activeReceiveTransferId, active != transferId { return }
        hasActiveClient = false
        transferProgress = 1.0
        if !isSendingFile {
            currentTransferFileName = nil
        }
        stopSpeedTimer()
    }

    private func finalizeReceivedPayload(
        connection: NWConnection,
        totalSize: Int64,
        typeCode: UInt8,
        payload: Data,
        fileName: String?,
        fileHandle: FileHandle?,
        fileUrl: URL?,
        transferId: String?,
        protocolVersion: UInt8
    ) {
        if activeReceiveConnection === connection {
            cancelReceiveStallTimer()
            activeReceiveConnection = nil
            activeReceiveFileHandle = nil
            activeReceiveFileURL = nil
            activeReceiveTransferId = nil
        }
        let isFile = typeCode == 0x03 || typeCode == 0x04
        diskWriteQueue.async {
            fileHandle?.closeFile()
            let wasCancelled = self.isTransferCancelled(transferId)
            guard !wasCancelled, !self.activeReceiveDiskWriteFailed else {
                if wasCancelled, let fileUrl {
                    try? FileManager.default.removeItem(at: fileUrl)
                }
                connection.cancel()
                DispatchQueue.main.async {
                    self.hasActiveClient = false
                    self.stopSpeedTimer()
                    if !wasCancelled {
                        self.lastError = "Could not save the received file to disk"
                    }
                }
                return
            }
            do {
                var finalUrl = fileUrl
                if isFile, let partUrl = fileUrl {
                    let diskSize = (try? FileManager.default.attributesOfItem(atPath: partUrl.path)[.size] as? NSNumber)?.int64Value ?? -1
                    guard diskSize == totalSize else {
                        throw NSError(
                            domain: "ClipSync",
                            code: 5,
                            userInfo: [NSLocalizedDescriptionKey: "Incomplete file written to disk (\(diskSize) / \(totalSize))"]
                        )
                    }
                    if let name = fileName {
                        let destinationURL = try self.commitStagedFileToDownloads(partUrl: partUrl, fileName: name)
                        finalUrl = destinationURL
                        if let transferId {
                            try self.saveCompletedReceipt(
                                transferId: transferId,
                                totalSize: totalSize,
                                fileName: name,
                                destinationURL: destinationURL
                            )
                            try? FileManager.default.removeItem(at: self.checkpointURL(for: transferId))
                        }
                    }
                }
                self.deliver(
                    data: payload, typeCode: typeCode, fileName: fileName,
                    fileUrl: finalUrl, transferId: transferId
                )
                if isFile, let transferId {
                    self.removeAndroidQueuedTransfer(transferId)
                }
                if protocolVersion >= 3, isFile, transferId != nil {
                    self.sendCommitAck(connection: connection)
                } else {
                    connection.cancel()
                }
            } catch {
                connection.cancel()
                DispatchQueue.main.async {
                    self.hasActiveClient = false
                    self.stopSpeedTimer()
                    self.lastError = "Could not commit received file: \(error.localizedDescription)"
                }
            }
        }
    }

    private func readChunks(
        connection:          NWConnection,
        totalSize:           Int64,
        typeCode:            UInt8,
        buffer:              Data,
        fileName:            String?,
        fileHandle:          FileHandle?,
        fileUrl:             URL?,
        accumulatedReceived: Int64,
        transferId: String?,
        protocolVersion: UInt8
    ) {
        // Read 4-byte chunk length prefix
        readExact(connection: connection, length: 4) { [weak self] lenData in
            guard let self = self, let lenData = lenData else {
                self?.pauseReceive(connection: connection, fileHandle: fileHandle, reason: "Transfer paused — connection dropped")
                return
            }
            guard !self.isTransferCancelled(transferId) else {
                connection.cancel()
                return
            }

            let chunkLen = Int(lenData.readUInt32BE(at: 0))
            guard chunkLen > 0, chunkLen <= 5 * 1024 * 1024 + 512 /* max chunk + tag */ else {
                self.pauseReceive(connection: connection, fileHandle: fileHandle, reason: "Transfer paused — invalid chunk")
                return
            }

            self.readExact(connection: connection, length: chunkLen) { [weak self] chunkData in
                guard let self = self else { return }
                guard !self.isTransferCancelled(transferId) else {
                    connection.cancel()
                    return
                }
                guard let chunkData else {
                    self.pauseReceive(connection: connection, fileHandle: fileHandle, reason: "Transfer paused — connection dropped")
                    return
                }

                self.resetReceiveStallTimer(connection: connection, fileHandle: fileHandle)

                var accumulated = buffer
                var bytesToCount = 0
                if let decrypted = self.decryptChunk(chunkData) {
                    if accumulatedReceived + Int64(decrypted.count) > totalSize {
                        self.pauseReceive(connection: connection, fileHandle: fileHandle, reason: "Transfer paused — invalid file size")
                        return
                    }
                    if let handle = fileHandle {
                        guard self.activeReceiveFileHandle === handle else { return }
                        
                        // Decouple disk write from network read
                        self.diskWriteSemaphore.wait()
                        self.diskWriteQueue.async {
                            defer { self.diskWriteSemaphore.signal() }
                            guard !self.activeReceiveDiskWriteFailed else { return }
                            do {
                                if #available(macOS 10.15.4, *) {
                                    try handle.write(contentsOf: decrypted)
                                } else {
                                    handle.write(decrypted)
                                }
                            } catch {
                                self.activeReceiveDiskWriteFailed = true
                                self.queue.async {
                                    self.pauseReceive(
                                        connection: connection,
                                        fileHandle: fileHandle,
                                        reason: "Transfer paused — disk write failed (\(error.localizedDescription))"
                                    )
                                }
                            }
                        }
                        bytesToCount = decrypted.count
                    } else {
                        accumulated.append(decrypted)
                    }
                } else {
                    self.cancelReceiveStallTimer()
                    self.activeReceiveFileHandle = nil
                    self.activeReceiveFileURL = nil
                    self.activeReceiveTransferId = nil
                    self.activeReceiveConnection = nil
                    self.diskWriteQueue.async {
                        fileHandle?.closeFile()
                        if let fileUrl { try? FileManager.default.removeItem(at: fileUrl) }
                    }
                    connection.cancel()
                    DispatchQueue.main.async {
                        self.hasActiveClient = false
                        self.stopSpeedTimer()
                        self.lastError = "Transfer failed — could not decrypt data"
                        self.currentTransferFileName = nil
                    }
                    return
                }

                let received = fileHandle != nil ? accumulatedReceived + Int64(bytesToCount) : Int64(accumulated.count)
                let progress = totalSize > 0 ? Double(received) / Double(totalSize) : 1.0
                DispatchQueue.main.async {
                    guard !self.isTransferCancelled(transferId),
                          self.activeReceiveTransferId == nil || self.activeReceiveTransferId == transferId else { return }
                    self.bytesReceived = received
                    self.transferProgress = progress
                    if let transferId {
                        self.transferProgressByID[transferId] = progress
                    }
                }

                guard !self.isTransferCancelled(transferId) else {
                    connection.cancel()
                    return
                }
                if received >= totalSize {
                    // All chunks received
                    self.finalizeReceivedPayload(
                        connection: connection, totalSize: totalSize, typeCode: typeCode,
                        payload: accumulated, fileName: fileName, fileHandle: fileHandle, fileUrl: fileUrl,
                        transferId: transferId, protocolVersion: protocolVersion
                    )
                } else {
                    // More chunks to read
                    self.readChunks(
                        connection:          connection,
                        totalSize:           totalSize,
                        typeCode:            typeCode,
                        buffer:              accumulated,
                        fileName:            fileName,
                        fileHandle:          fileHandle,
                        fileUrl:             fileUrl,
                        accumulatedReceived: received,
                        transferId: transferId,
                        protocolVersion: protocolVersion
                    )
                }
            }
        }
    }

    private func readZeroCopyStream(
        connection:          NWConnection,
        totalSize:           Int64,
        typeCode:            UInt8,
        fileName:            String?,
        fileHandle:          FileHandle?,
        fileUrl:             URL?,
        accumulatedReceived: Int64,
        transferId: String?,
        protocolVersion: UInt8
    ) {
        guard !isTransferCancelled(transferId), activeReceiveConnection === connection else {
            connection.cancel()
            return
        }
        if accumulatedReceived >= totalSize {
            finalizeReceivedPayload(
                connection: connection, totalSize: totalSize, typeCode: typeCode,
                payload: Data(), fileName: fileName, fileHandle: fileHandle, fileUrl: fileUrl,
                transferId: transferId, protocolVersion: protocolVersion
            )
            return
        }

        connection.receive(minimumIncompleteLength: 1, maximumLength: 4 * 1024 * 1024) { [weak self] content, context, isComplete, error in
            guard let self = self else { return }
            guard !self.isTransferCancelled(transferId),
                  self.activeReceiveConnection === connection else {
                connection.cancel()
                return
            }
            
            var newlyReceived = 0
            if let data = content, !data.isEmpty {
                self.resetReceiveStallTimer(connection: connection, fileHandle: fileHandle)
                if accumulatedReceived + Int64(data.count) > totalSize {
                    self.pauseReceive(connection: connection, fileHandle: fileHandle, reason: "Transfer paused — invalid file size")
                    return
                }
                newlyReceived = data.count
                if let handle = fileHandle {
                    guard self.activeReceiveFileHandle === handle else { return }
                    self.diskWriteSemaphore.wait()
                    self.diskWriteQueue.async {
                        defer { self.diskWriteSemaphore.signal() }
                        guard !self.activeReceiveDiskWriteFailed else { return }
                        do {
                            if #available(macOS 10.15.4, *) {
                                try handle.write(contentsOf: data)
                            } else {
                                handle.write(data)
                            }
                        } catch {
                            self.activeReceiveDiskWriteFailed = true
                            self.queue.async {
                                self.pauseReceive(
                                    connection: connection,
                                    fileHandle: fileHandle,
                                    reason: "Transfer paused — disk write failed (\(error.localizedDescription))"
                                )
                            }
                        }
                    }
                }
                
                DispatchQueue.main.async {
                    guard !self.isTransferCancelled(transferId),
                          self.activeReceiveConnection === connection else { return }
                    self.bytesReceived += Int64(newlyReceived)
                    if self.transferTotalBytes > 0 {
                        let progress = Double(self.bytesReceived) / Double(self.transferTotalBytes)
                        self.transferProgress = progress
                        if let transferId {
                            self.transferProgressByID[transferId] = progress
                        }
                    }
                }
            }
            
            if error != nil || (isComplete && accumulatedReceived + Int64(newlyReceived) < totalSize) {
                self.pauseReceive(connection: connection, fileHandle: fileHandle, reason: "Transfer paused — connection dropped")
                return
            }
            
            self.readZeroCopyStream(
                connection: connection,
                totalSize: totalSize,
                typeCode: typeCode,
                fileName: fileName,
                fileHandle: fileHandle,
                fileUrl: fileUrl,
                accumulatedReceived: accumulatedReceived + Int64(newlyReceived),
                transferId: transferId,
                protocolVersion: protocolVersion
            )
        }
    }

    // MARK: - Decryption

    private func decryptChunk(_ data: Data) -> Data? {
        guard let hexKey = KeychainHelper.getEncryptionKey(),
              hexKey.count == 64,
              let keyData = hexKey.hexToData() else {
            return nil
        }

        guard data.count > 12 else { return nil }

        let ivData         = data.prefix(12)
        let ciphertextData = data.dropFirst(12)

        do {
            let key       = SymmetricKey(data: keyData)
            let sealed    = try AES.GCM.SealedBox(combined: ivData + ciphertextData)
            let plaintext = try AES.GCM.open(sealed, using: key)
            return plaintext
        } catch _ {
            return nil
        }
    }

    // MARK: - Clipboard delivery

    private func deliver(data: Data, typeCode: UInt8, fileName: String?, fileUrl: URL?, transferId: String? = nil) {
        DispatchQueue.main.async {
            let pasteboard = NSPasteboard.general
            var historyContent: String? = nil
            var didWritePasteboard = false

            switch typeCode {
            case 0x01: // text
                if let text = String(data: data, encoding: .utf8) {
                    historyContent = text

                    // If the received text looks like a standalone OTP (4–8 digits),
                    // fire the OTP bubble — covers local-synced OTPs (BLE/TCP route)
                    // that never go through Firestore and thus bypass OTPNotificationManager.
                    // handleOTPDetected already writes to NSPasteboard and suppresses echo.
                    let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
                    if trimmed.range(of: #"^\d{4,8}$"#, options: .regularExpression) != nil {
                        OTPNotificationManager.shared.triggerBubble(otpCode: trimmed)
                    } else {
                        pasteboard.clearContents()
                        pasteboard.setString(text, forType: .string)
                        didWritePasteboard = true
                    }
                }
            case 0x02: // image
                if let image = NSImage(data: data) {
                    pasteboard.clearContents()
                    pasteboard.writeObjects([image])
                    didWritePasteboard = true
                    historyContent = "Image received"
                }
            case 0x03, 0x04: // file — saved to Downloads (0x04 = UltraFast unencrypted)
                if let url = fileUrl {
                    historyContent = url.lastPathComponent

                    if let transferId, self.batchNotificationTransferIds.remove(transferId) != nil { break }
                    let content = UNMutableNotificationContent()
                    content.title = "File Received"
                    content.body = "\(url.lastPathComponent) saved to Downloads"
                    content.userInfo = ["type": "file", "path": url.path]
                    content.sound = .default
                    let request = UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil)
                    UNUserNotificationCenter.current().add(request)
                }
            default:
                if let text = String(data: data, encoding: .utf8) {
                    pasteboard.clearContents()
                    pasteboard.setString(text, forType: .string)
                    didWritePasteboard = true
                    historyContent = text
                }
            }

            if let content = historyContent {
                let deviceName = PairingManager.shared.pairedDeviceName
                let isImage = (typeCode == 0x02)
                let isFile = (typeCode == 0x03 || typeCode == 0x04)
                let newItem = ClipboardItem(
                    content: content,
                    timestamp: Date(),
                    deviceName: deviceName,
                    direction: .received,
                    isImage: isImage,
                    isFile: isFile,
                    filePath: isFile ? fileUrl?.path : nil
                )
                ClipboardManager.shared.recordHistoryItem(newItem)
                if didWritePasteboard {
                    ClipboardManager.shared.markPasteboardWrite(content: typeCode == 0x02 ? "" : content)
                }
            }

            self.finishReceiveDisplay(transferId: transferId)
            if typeCode == 0x04 {
                Task { @MainActor in MacSettingsStore.shared.consumeUltraFastModeIfOnce() }
            }
            // Also reset send-side state if this was a receive-complete call
            // (send-side cleaned up in finishAndroidFileSend)
        }
    }

    // MARK: - Speed Timer

    private func startSpeedTimer() {
        stopSpeedTimer()
        lastBytesSnapshot = 0
        speedTimer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] _ in
            guard let self else { return }
            let current = self.bytesReceived
            let delta = current - self.lastBytesSnapshot
            self.lastBytesSnapshot = current
            let mbps = Double(delta) / 1_048_576.0
            DispatchQueue.main.async {
                guard self.hasActiveClient, self.speedTimer != nil else { return }
                if mbps > 0.01 {
                    self.transferSpeedString = String(format: "%.1f MB/s", mbps)
                } else {
                    self.transferSpeedString = ""
                }
            }
        }
    }

    private func stopSpeedTimer() {
        speedTimer?.invalidate()
        speedTimer = nil
        transferSpeedString = ""
    }

    // MARK: - Manual Cancellation

    func cancelReceive(transferId requestedId: String? = nil) {
        let transferId = requestedId?.isEmpty == false ? requestedId : activeReceiveTransferId
        if let transferId, !transferId.isEmpty {
            markTransferCancelled(transferId)
            userPausedInboundTransferIDs.remove(transferId)
            deleteStagedReceiveArtifacts(for: transferId)
            removeAndroidQueuedTransfer(transferId)
        } else {
            userPausedInboundTransferIDs.removeAll()
        }
        let matchesActive = transferId == nil || activeReceiveTransferId == transferId
        let matchesPaused = transferId == nil || (isTransferPaused && pausedTransferDirection == "receive" && (pausedTransferId == transferId || pausedTransferId == nil))
        guard matchesActive || matchesPaused else {
            scheduleIdleTransferDisplayReset()
            return
        }

        if matchesActive {
            cancelReceiveStallTimer()
            activeReceiveConnection?.cancel()
            activeReceiveConnection = nil
            activeReceiveTransferId = nil

            diskWriteQueue.sync {
                activeReceiveFileHandle?.synchronizeFile()
                activeReceiveFileHandle?.closeFile()
            }
            activeReceiveFileHandle = nil
            if let url = activeReceiveFileURL {
                try? FileManager.default.removeItem(at: url)
                activeReceiveFileURL = nil
            }
        }

        DispatchQueue.main.async {
            if matchesPaused {
                self.isTransferPaused = false
                self.pausedTransferId = nil
            }
            self.hasActiveClient = false
            self.stopSpeedTimer()
            self.transferSpeedString = ""
            self.transferProgress = 0
            self.bytesReceived = 0
            self.transferTotalBytes = 0
            self.currentTransferFileName = nil
            self.transferChoiceNotice = nil
        }
    }

    func cancelSend(transferId: String? = nil) {
        if let transferId, !transferId.isEmpty {
            markTransferCancelled(transferId)
            clearCloudBatchApproval(transferId)
            if let cloudTransfer = cloudActiveOutboundTransfers.removeValue(forKey: transferId) {
                CloudTransferCoordinator.shared.cancelTransfer(transferId: transferId)
                cleanupTemporaryArtifact(for: cloudTransfer)
                if activeCloudTransferId == transferId {
                    activeCloudTransferId = nil
                    isCloudTransferActive = false
                    isSendingFile = false
                    sendFileProgress = 0
                    transferTotalBytes = 0
                    currentTransferFileName = nil
                    transferChoiceNotice = nil
                    stopSpeedTimer()
                }
                refreshPendingTransferNames()
                sendNextQueuedFileIfNeeded()
                return
            }
            userPausedOutboundTransferIDs.remove(transferId)
            localSendRetryCounts.removeValue(forKey: transferId)
            transferProgressByID.removeValue(forKey: transferId)
            let wasPausedTransfer = isTransferPaused &&
                pausedTransferDirection == "send" &&
                (pausedTransferId == transferId ||
                    pausedAwaitingChoiceSendTransfer?.transferId == transferId ||
                    activeSendTransfer?.transferId == transferId ||
                    queuedAndroidTransfers.contains { $0.transferId == transferId })
            if let awaiting = pausedAwaitingChoiceSendTransfer, awaiting.transferId == transferId {
                cleanupTemporaryArtifact(for: awaiting)
                pausedAwaitingChoiceSendTransfer = nil
            }
            let queued = queuedAndroidTransfers.filter { $0.transferId == transferId }
            queuedAndroidTransfers.removeAll { $0.transferId == transferId }
            queued.forEach { cleanupTemporaryArtifact(for: $0) }
            if activeSendTransfer?.transferId == transferId {
                if let current = activeSendTransfer {
                    cleanupTemporaryArtifact(for: current)
                }
                activeSendTransfer = nil
                let hadLiveConnection = activeSendConnection != nil
                sendProgressStallWorkItem?.cancel()
                sendProgressStallWorkItem = nil
                let cancelledConnection = activeSendConnection
                activeSendConnection = nil
                cancelledConnection?.cancel()
                sendPauseRequested = false
                activeSendAwaitingCommitAck = false
                DispatchQueue.main.async {
                    self.isSendingFile = false
                    self.endFileProcessing()
                    self.sendFileProgress = 0
                    self.stopSpeedTimer()
                    self.transferSpeedString = ""
                    self.currentTransferFileName = nil
                    self.transferTotalBytes = 0
                    self.transferChoiceNotice = nil
                    if hadLiveConnection {
                        self.sendNextQueuedFileIfNeeded()
                    }
                }
            }
            if wasPausedTransfer {
                isTransferPaused = false
                pausedTransferId = nil
                sendFileProgress = 0
                transferSpeedString = ""
                transferTotalBytes = 0
                currentTransferFileName = nil
                transferChoiceNotice = nil
            }
            refreshPendingTransferNames()
            if queuedAndroidTransfers.isEmpty {
                resumeQueuedTransferWhenRouteReturns = false
                queuedTransferRetryAttempt = 0
                queuedTransferRetryWorkItem?.cancel()
                queuedTransferRetryWorkItem = nil
            } else if resumeQueuedTransferWhenRouteReturns {
                resumeQueuedTransferIfPossible()
                scheduleQueuedTransferRetry()
            } else if wasPausedTransfer {
                DispatchQueue.main.async { self.sendNextQueuedFileIfNeeded() }
            }
            scheduleIdleTransferDisplayReset()
            return
        }
        for (id, transfer) in cloudActiveOutboundTransfers {
            markTransferCancelled(id)
            CloudTransferCoordinator.shared.cancelTransfer(transferId: id)
            cleanupTemporaryArtifact(for: transfer)
        }
        cloudActiveOutboundTransfers.removeAll()
        activeCloudTransferId = nil
        isCloudTransferActive = false
        resumeQueuedTransferWhenRouteReturns = false
        queuedTransferRetryAttempt = 0
        queuedTransferRetryWorkItem?.cancel()
        queuedTransferRetryWorkItem = nil
        if let awaiting = pausedAwaitingChoiceSendTransfer {
            markTransferCancelled(awaiting.transferId)
            cleanupTemporaryArtifact(for: awaiting)
            pausedAwaitingChoiceSendTransfer = nil
        }
        for transfer in queuedAndroidTransfers {
            markTransferCancelled(transfer.transferId)
            cleanupTemporaryArtifact(for: transfer)
        }
        queuedAndroidTransfers.removeAll()
        clearAllCloudBatchApprovals()
        refreshPendingTransferNames()
        userPausedOutboundTransferIDs.removeAll()
        transferProgressByID.removeAll()

        if let current = activeSendTransfer {
            markTransferCancelled(current.transferId)
            cleanupTemporaryArtifact(for: current)
        }
        activeSendTransfer = nil
        localSendRetryCounts.removeAll()

        let cancelledConnection = activeSendConnection
        activeSendConnection = nil
        cancelledConnection?.cancel()
        sendPauseRequested = false
        activeSendAwaitingCommitAck = false
        DispatchQueue.main.async {
            self.isSendingFile = false
            self.endFileProcessing()
            self.isTransferPaused = false
            self.pausedTransferId = nil
            self.sendFileProgress = 0
            self.transferSpeedString = ""
            self.transferTotalBytes = 0
            self.currentTransferFileName = nil
            self.transferChoiceNotice = nil
        }
    }

    private func cleanupTemporaryArtifact(for transfer: OutboundTransfer) {
        if transfer.url.path.contains("PendingDrops") {
            try? FileManager.default.removeItem(at: transfer.url)
        }
        if transfer.cleanupFolderArchive {
            SharingShelfFolderArchiver.cleanupArchive(at: transfer.url)
        }
        if transfer.cleanupPromisedFile {
            SharingShelfPromiseReceiver.cleanupPromisedFile(at: transfer.url)
        }
    }

    // MARK: - Outbound Sending (Mac -> Android) (Local BLE + TCP path)

    /// Send plain text to Android.
    /// Payloads whose encrypted JSON fits in a single BLE notify (≤ 500 B) are sent inline.
    /// Larger payloads are streamed over TCP using the same encrypted-chunk protocol as file
    /// transfers, signalled with `text_incoming` so Android sets the clipboard instead of
    /// saving to Downloads.
    func sendTextToAndroid(_ text: String, completion: @escaping (Bool) -> Void = { _ in }) {
        guard ClipboardManager.shared.syncFromMac else {
            completion(false)
            return
        }
        guard let hexKey = KeychainHelper.getEncryptionKey(),
              let keyData = hexKey.hexToData() else {
            completion(false)
            return
        }

        handshakeQueue.async { [weak self] in
            guard let self else { completion(false); return }
            guard let plainData = text.data(using: .utf8) else { completion(false); return }

            // Encrypt the payload
            let key = SymmetricKey(data: keyData)
            let nonce = AES.GCM.Nonce()
            guard let sealed = try? AES.GCM.seal(plainData, using: key, nonce: nonce) else {
                completion(false)
                return
            }
            let encryptedData = sealed.combined! // nonce(12) + ciphertext + tag(16)
            let base64 = encryptedData.base64EncodedString()

            // Build the BLE JSON payload
            let payload: [String: Any] = [
                "type": "text",
                "content": base64
            ]

            // Fast path: wrap through pushToAndroid(json:) so it receives the F-05 "bc" AES-GCM envelope.
            // Keep plaintext JSON <= 280 B to leave headroom for ~115 B envelope + 33% Base64 expansion;
            // fall back to TCP whenever the notify doesn't fit or pushToAndroid returns false.
            if let jsonData = try? JSONSerialization.data(withJSONObject: payload),
               jsonData.count <= 280,
               WakeupReceiver.shared.pushToAndroid(json: payload) {
                completion(true)
            } else {
                // Payload too large for BLE (or notify exceeded MTU) — stream over TCP.
                // Android's `text_incoming` handler reads the bytes and sets the clipboard
                // instead of saving to Downloads (cf. file_incoming).
                self.sendLargeTextViaTCP(text: text, completion: completion)
            }
        }
    }

    /// Streams [text] to Android over TCP using the same encrypted-chunk protocol as file
    /// transfers. Sends a `text_incoming` BLE signal (instead of `file_incoming`) so Android
    /// knows to push the received bytes to the system clipboard rather than save to Downloads.
    private func sendLargeTextViaTCP(text: String, completion: @escaping (Bool) -> Void) {
        guard WakeupReceiver.shared.hasAndroidSubscriber,
              activeSendConnection == nil, activeTextConnection == nil else {
            completion(false)
            return
        }

        guard let textData = text.data(using: .utf8) else {
            completion(false)
            return
        }

        // Write to a temp file so we can hand a FileHandle to the existing streaming path.
        let tmpURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("clipsync_text_\(UUID().uuidString).tmp")
        do {
            try textData.write(to: tmpURL)
        } catch _ {
            completion(false)
            return
        }

        let fileSize = Int64(textData.count)
        let androidTcpPort = 8766

        // 1. Pre-ping Android to get a fresh IP and wake it from doze.
        //    Clear lastPing FIRST — otherwise the wait loop below can match
        //    a stale ping_ack from a previous transfer and exit immediately,
        //    causing Mac to dial Android before it's actually awake.
        DispatchQueue.main.sync { WakeupReceiver.shared.lastPing = nil }
        let prePing: [String: Any] = [
            "type": "ping",
            "peer_ip": WakeupReceiver.shared.localIPv4Address ?? ""
        ]
        WakeupReceiver.shared.pushToAndroid(json: prePing)

        let pingDeadline = Date().addingTimeInterval(5.0)
        while Date() < pingDeadline {
            if let p = WakeupReceiver.shared.lastPing, p.payloadType == "ping_ack" { break }
            usleep(50_000)
        }

        guard let androidIp = WakeupReceiver.shared.getFreshAndroidIp() else {
            try? FileManager.default.removeItem(at: tmpURL)
            completion(false)
            return
        }

        // 2. Signal Android: text is incoming (clipboard, not a file download)
        let signal: [String: Any] = [
            "type": "text_incoming",
            "size": fileSize,
            "port": androidTcpPort,
            "mac_ip": WakeupReceiver.shared.localIPv4Address ?? ""
        ]
        WakeupReceiver.shared.pushToAndroid(json: signal)

        // 3. Wait for tcp_ready ACK
        let tcpDeadline = Date().addingTimeInterval(3.0)
        while Date() < tcpDeadline {
            if let ping = WakeupReceiver.shared.lastPing, ping.payloadType == "tcp_ready" { break }
            usleep(50_000)
        }

        guard let fileHandle = try? FileHandle(forReadingFrom: tmpURL) else {
            try? FileManager.default.removeItem(at: tmpURL)
            completion(false)
            return
        }

        // Reuse the existing encrypted-chunk TCP streaming path.
        queue.async {
            self.streamFileToAndroid(
                fileHandle: fileHandle,
                fileSize:   fileSize,
                fileName:   "__clipsync_text__",  // sentinel; Android reads this, ignores name
                ip:         androidIp,
                port:       androidTcpPort
            ) {
                // Clean up temp file after send (success or failure)
                try? FileManager.default.removeItem(at: tmpURL)
                completion(true)
            }
        }
    }

    // MARK: - Share Extension Integration
    // The Darwin notification listener and pending file draining are handled in ClipSyncApp.swift (AppDelegate)
    // to allow it to simultaneously open the Menu Bar popover so the user sees the transfer progress.

    /// Send a file to the paired Android device via local Wi-Fi.
    /// Flow: BLE Notify {type:"file_incoming"} → Android starts TCP server →
    ///        Mac waits for BLE ACK → Mac streams file bytes over TCP.
    func sendFiles(urls: [URL]) {
        let files = urls.filter { !$0.hasDirectoryPath }
        guard !files.isEmpty else { return }

        let transfers = files.map {
            OutboundTransfer(
                url: $0,
                displayName: nil,
                isFolderArchive: false,
                cleanupPromisedFile: false,
                cleanupFolderArchive: false
            )
        }

        DispatchQueue.main.async {
            self.incompatibleRouteSignature = nil
            self.queuedAndroidTransfers.append(contentsOf: transfers)
            self.refreshPendingTransferNames()
            self.sendNextQueuedFileIfNeeded()
        }
    }

    /// Sends staged Sharing Shelf items (both files and folders) to the paired Android device.
    /// Folders are archived into temporary ZIPs via NSFileCoordinator(.forUploading) and transmitted
    /// using additive type codes 0x05 (AES-GCM) / 0x06 (UltraFast) so Android reconstructs the folder.
    func sendShelfItems(_ items: [SharingShelfItem]) {
        guard !items.isEmpty else { return }

        handshakeQueue.async { [weak self] in
            guard let self else { return }
            self.processingCancelledLock.lock()
            self._processingCancelled = false
            self.processingCancelledLock.unlock()
            var prepared: [OutboundTransfer] = []
            var failedNames: [String] = []

            var wasCancelled = false
            for item in items {
                if self.isProcessingCancelled() {
                    wasCancelled = true
                    break
                }
                if item.isDirectory {
                    self.beginFileProcessing(fileName: item.name, totalBytes: 0, indeterminate: false)
                    do {
                        let zipURL = try SharingShelfFolderArchiver.archiveFolder(
                            at: item.url,
                            isCancelled: { self.isProcessingCancelled() }
                        ) { copied, total, indeterminate in
                            self.updateFileProcessing(
                                bytesDone: copied,
                                totalBytes: total,
                                indeterminate: indeterminate
                            )
                        }
                        prepared.append(OutboundTransfer(
                            url: zipURL,
                            displayName: item.name,
                            isFolderArchive: true,
                            cleanupPromisedFile: false,
                            cleanupFolderArchive: true
                        ))
                    } catch is CancellationError {
                        wasCancelled = true
                        self.endFileProcessing()
                        break
                    } catch {
                        if self.isProcessingCancelled() {
                            wasCancelled = true
                            self.endFileProcessing()
                            break
                        }
                        failedNames.append(item.name)
                    }
                    self.endFileProcessing()
                } else {
                    prepared.append(OutboundTransfer(
                        url: item.url,
                        displayName: item.name,
                        isFolderArchive: false,
                        cleanupPromisedFile: item.isTemporaryPromise,
                        cleanupFolderArchive: false
                    ))
                }
            }

            if wasCancelled || self.isProcessingCancelled() {
                prepared.forEach { self.cleanupTemporaryArtifact(for: $0) }
                DispatchQueue.main.async {
                    self.endFileProcessing()
                    if !self.isSendingFile && !self.hasActiveClient && !self.isCloudTransferActive {
                        self.currentTransferFileName = nil
                        self.transferTotalBytes = 0
                        self.transferSpeedString = ""
                    }
                }
                return
            }

            DispatchQueue.main.async {
                if !failedNames.isEmpty {
                    self.lastError = "Could not package folder(s): \(failedNames.joined(separator: ", "))"
                }
                guard !prepared.isEmpty else { return }
                self.incompatibleRouteSignature = nil
                self.queuedAndroidTransfers.append(contentsOf: prepared)
                self.refreshPendingTransferNames()
                self.sendNextQueuedFileIfNeeded()
            }
        }
    }

    private func handleFailedSendAttempt(_ transfer: OutboundTransfer, fileName: String?, reason: String, notifyAndroid: Bool) {
        endFileProcessing()
        if isTransferCancelled(transfer.transferId) {
            cleanupTemporaryArtifact(for: transfer)
            isSendingFile = false
            activeSendTransfer = nil
            sendNextQueuedFileIfNeeded()
            return
        }
        isSendingFile = false
        activeSendTransfer = nil
        transferSpeedString = ""
        lastError = reason
        if !isTransferAccepted(transfer.transferId),
           !hadLocalTransmission(transfer.transferId),
           WakeupReceiver.shared.hasAndroidSubscriber,
           isOnSameLocalNetworkAsAndroid(),
           localSendRetryCounts[transfer.transferId, default: 0] < 1 {
            localSendRetryCounts[transfer.transferId, default: 0] += 1
            if !queuedAndroidTransfers.contains(where: { $0.transferId == transfer.transferId }) {
                queuedAndroidTransfers.insert(transfer, at: 0)
            }
            refreshPendingTransferNames()
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) {
                self.sendNextQueuedFileIfNeeded()
            }
            return
        }
        if isTransferAccepted(transfer.transferId) {
            // Already accepted via "Later on WiFi": keep in pending queue and schedule automatic retry.
            isTransferPaused = false
            currentTransferFileName = nil
            if !queuedAndroidTransfers.contains(where: { $0.transferId == transfer.transferId }) {
                queuedAndroidTransfers.insert(transfer, at: 0)
            }
            refreshPendingTransferNames()
            requestQueuedTransferRecovery()
        } else {
            let trigger: AutoCloudTrigger
            if !hadLocalTransmission(transfer.transferId) {
                trigger = isOnSameLocalNetworkAsAndroid() ? .localUnreachable : .differentNetwork
            } else if reason.localizedCaseInsensitiveContains("stalled") {
                trigger = .wifiStall
            } else {
                trigger = .wifiDisconnect
            }
            let shouldAutoContinue = shouldAutoContinueViaCloud(for: trigger)
            pausedAwaitingChoiceSendTransfer = transfer
            pausedTransferId = transfer.transferId
            pausedTransferDirection = "send"
            if let fileName {
                currentTransferFileName = fileName
            }
            refreshPendingTransferNames()
            if shouldAutoContinue {
                isTransferPaused = false
                let batchIds = queuedAndroidTransfers
                    .filter { !isTransferCancelled($0.transferId) && !isOutboundTransferUserPaused($0.transferId) }
                    .map(\.transferId)
                markCloudBatchApproved(batchIds)
                WakeupReceiver.shared.pushToAndroid(json: [
                    "type": "transfer_choice",
                    "choice": "continue_cloud",
                    "transfer_id": transfer.transferId
                ])
                initiateCloudContinuation(transferId: transfer.transferId)
            } else {
                isTransferPaused = true
                if notifyAndroid {
                    notifyAndroidTransferPaused(direction: "send", transferId: transfer.transferId, fileName: fileName)
                }
            }
        }
    }

    private func sendNextQueuedFileIfNeeded() {
        let isPausedMacSend = isTransferPaused && pausedTransferDirection == "send"
        queuedAndroidTransfers.removeAll { transfer in
            if isTransferCancelled(transfer.transferId) {
                cleanupTemporaryArtifact(for: transfer)
                return true
            }
            return false
        }
        refreshPendingTransferNames()
        guard !isRecoveringSession,
              !isOutboundQueuePaused,
              !isSendingFile,
              !isCloudTransferActive,
              cloudActiveOutboundTransfers.isEmpty,
              !isPausedMacSend,
              let nextIndex = queuedAndroidTransfers.firstIndex(where: { !isOutboundTransferUserPaused($0.transferId) }) else { return }

        let next = queuedAndroidTransfers.remove(at: nextIndex)
        print("[ClipSyncResume] transfer=\(next.transferId) queue dequeued for send")
        refreshPendingTransferNames()
        if consumeCloudBatchApproval(next.transferId), !MacSettingsStore.isFullOfflineModeEnabled {
            self.pausedAwaitingChoiceSendTransfer = next
            self.pausedTransferId = next.transferId
            self.pausedTransferDirection = "send"
            self.currentTransferFileName = next.displayName ?? next.url.lastPathComponent
            WakeupReceiver.shared.pushToAndroid(json: [
                "type": "transfer_choice",
                "choice": "continue_cloud",
                "transfer_id": next.transferId
            ])
            self.initiateCloudContinuation(transferId: next.transferId)
            return
        }
        self.isSendingFile = true
        let generation = sendSessionGeneration
        sendFileToAndroid(transfer: next) { [weak self] in
            DispatchQueue.main.async {
                guard let self, self.sendSessionGeneration == generation else { return }
                if self.isTransferCancelled(next.transferId) {
                    self.cleanupTemporaryArtifact(for: next)
                    self.sendNextQueuedFileIfNeeded()
                    return
                }
                if self.pausedAwaitingChoiceSendTransfer?.transferId == next.transferId ||
                    self.cloudActiveOutboundTransfers[next.transferId] != nil {
                    return
                }
                if self.queuedAndroidTransfers.contains(where: { $0.transferId == next.transferId }) {
                    return
                }
                self.cleanupTemporaryArtifact(for: next)
                self.sendNextQueuedFileIfNeeded()
            }
        }
    }

    func sendFileToAndroid(url: URL) {
        sendFiles(urls: [url])
    }

    private func sendFileToAndroid(transfer: OutboundTransfer, completion: @escaping () -> Void) {
        if isTransferCancelled(transfer.transferId) {
            DispatchQueue.main.async {
                self.isSendingFile = false
                completion()
            }
            return
        }
        let url = transfer.url
        guard WakeupReceiver.shared.hasAndroidSubscriber else {
            DispatchQueue.main.async {
                self.handleFailedSendAttempt(
                    transfer,
                    fileName: transfer.displayName ?? url.lastPathComponent,
                    reason: "Android is not reachable. Open the ClipSync app on your phone.",
                    notifyAndroid: false
                )
                completion()
            }
            return
        }

        DispatchQueue.main.async {
            if !self.isTransferPaused {
                self.transferChoiceNotice = nil
            }
            self.sendFileProgress = 0
            self.transferSpeedString = ""
            self.activeSendTransfer = transfer
        }

        let generation = sendSessionGeneration
        handshakeQueue.async { [weak self] in
            guard let self, self.sendSessionGeneration == generation else { return }
            if self.isTransferCancelled(transfer.transferId) {
                self.abandonSendHandshake(transfer, generation: generation, completion: completion)
                return
            }

            // Security-scoped URLs from fileImporter / drag-and-drop require this
            // before the sandbox will permit reading the file.
            let accessing = url.startAccessingSecurityScopedResource()

            var fileName = transfer.displayName ?? url.lastPathComponent
            
            // Share Extension prepends a UUID and an underscore to avoid collisions.
            // Strip it so the user and the Android device see the original file name.
            if transfer.displayName == nil {
                let components = fileName.components(separatedBy: "_")
                if components.count > 1, UUID(uuidString: components[0]) != nil {
                    // Re-join the rest in case originalName had underscores
                    fileName = components.dropFirst().joined(separator: "_")
                }
            }
            
            let fileSize  = (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? Int64) ?? 0
            DispatchQueue.main.async {
                self.currentTransferFileName = fileName
                self.transferTotalBytes = fileSize
            }
            self.beginFileProcessing(fileName: fileName, totalBytes: fileSize, indeterminate: false)
            self.updateFileProcessing(progress: 0.15, indeterminate: false)

            guard let fileHandle = try? FileHandle(forReadingFrom: url) else {
                if accessing { url.stopAccessingSecurityScopedResource() }
                DispatchQueue.main.async {
                    guard self.sendSessionGeneration == generation else { return }
                    self.endFileProcessing()
                    self.isSendingFile = false
                    self.activeSendTransfer = nil
                    self.currentTransferFileName = nil
                    self.transferTotalBytes = 0
                    self.lastError = "Could not read \(fileName). Try moving it to Downloads first."
                    completion()
                }
                return
            }

            // Stop the scope once the handle is open — the kernel file descriptor
            // keeps the file accessible for the lifetime of the handle.
            if accessing { url.stopAccessingSecurityScopedResource() }

            let androidTcpPort = 8766

            // 1. Pre-ping Android to get a fresh IP and wake it from doze.
            //    Android responds with a "ping_ack" wakeup ping containing its current IP.
            //    Clear lastPing FIRST — otherwise the wait loop below can match
            //    a stale ping_ack from a previous transfer and exit immediately,
            //    causing Mac to dial Android before it's actually awake.
            let androidRecentlyConfirmed = ProcessInfo.processInfo.systemUptime - self.lastSuccessfulSendAt < 5 &&
                WakeupReceiver.shared.getFreshAndroidIp() != nil
            if !androidRecentlyConfirmed {
                DispatchQueue.main.sync { WakeupReceiver.shared.lastPing = nil }
                let prePing: [String: Any] = ["type": "ping"]
                WakeupReceiver.shared.pushToAndroid(json: prePing)
            }

            // Wait up to 5s for ping_ack. 3s was too tight for dozing Android
            // whose BLE stack can take 2-4s to fully process the wakeup.
            let pingDeadline = Date().addingTimeInterval(5.0)
            while !androidRecentlyConfirmed, Date() < pingDeadline {
                if self.sendSessionGeneration != generation || self.isProcessingCancelled() ||
                    self.isTransferCancelled(transfer.transferId) || self.isOutboundTransferUserPaused(transfer.transferId) {
                    fileHandle.closeFile()
                    self.abandonSendHandshake(transfer, generation: generation, completion: completion)
                    return
                }
                if let p = WakeupReceiver.shared.lastPing, p.payloadType == "ping_ack" { break }
                usleep(50_000)
            }
            self.updateFileProcessing(progress: 0.45, indeterminate: false)

            guard let androidIp = WakeupReceiver.shared.getFreshAndroidIp() else {
                fileHandle.closeFile()
                DispatchQueue.main.async {
                    guard self.sendSessionGeneration == generation else { return }
                    self.handleFailedSendAttempt(
                        transfer,
                        fileName: fileName,
                        reason: "Could not reach Android. Make sure both devices are on the same Wi-Fi.",
                        notifyAndroid: true
                    )
                    completion()
                }
                return
            }

            // Check once if Mac's current Wi-Fi/LAN subnet matches Android's reported IP.
            // If connected to a different Wi-Fi network, stop retrying on this network until
            // Mac or Android changes network/IP instead of spamming retries.
            let localInfo = WakeupReceiver.shared.localInterfaceInfo
            let sameSubnet = localInfo.map {
                WakeupReceiver.isSameLocalSubnet($0.ip, androidIp, netmask: $0.netmask)
            } ?? false
            if !sameSubnet {
                fileHandle.closeFile()
                DispatchQueue.main.async {
                    guard self.sendSessionGeneration == generation else { return }
                    self.markCurrentRouteIncompatible(macIp: localInfo?.ip, androidIp: androidIp)
                    self.handleFailedSendAttempt(
                        transfer,
                        fileName: fileName,
                        reason: "Different Wi-Fi network from Android — paused until same Wi-Fi returns.",
                        notifyAndroid: !self.isTransferAccepted(transfer.transferId)
                    )
                    completion()
                }
                return
            }

            // 2. BLE Notify: tell Android a file/folder is incoming (now Android starts TCP server)
            // The acknowledgement is transfer-specific.  A tcp_ready from a previous
            // receive server must never authorise a fresh connection for this file.
            DispatchQueue.main.sync { WakeupReceiver.shared.lastPing = nil }
            let signal: [String: Any] = [
                "type": "file_incoming",
                "transfer_id": transfer.transferId,
                "filename": fileName,
                "size": fileSize,
                "port": androidTcpPort,
                "mac_ip": WakeupReceiver.shared.localIPv4Address ?? ""
            ]
            WakeupReceiver.shared.pushToAndroid(json: signal)

            // 3. Wait for tcp_ready ACK (Android confirms its TCP server is up)
            let tcpDeadline = Date().addingTimeInterval(3.0)
            var readyAck: WakeupPayload?
            while Date() < tcpDeadline {
                if self.sendSessionGeneration != generation || self.isProcessingCancelled() ||
                    self.isTransferCancelled(transfer.transferId) || self.isOutboundTransferUserPaused(transfer.transferId) {
                    fileHandle.closeFile()
                    self.abandonSendHandshake(transfer, generation: generation, completion: completion)
                    return
                }
                if let ping = WakeupReceiver.shared.lastPing,
                   ping.payloadType == "tcp_ready",
                   let payload = ping.directPayload,
                   payload.split(separator: ":", maxSplits: 1).first == Substring(transfer.transferId) {
                    readyAck = ping
                    break
                }
                usleep(50_000)
            }
            self.updateFileProcessing(progress: 0.75, indeterminate: false)

            guard let ack = readyAck?.directPayload else {
                fileHandle.closeFile()
                DispatchQueue.main.async {
                    guard self.sendSessionGeneration == generation else { return }
                    self.handleFailedSendAttempt(
                        transfer,
                        fileName: fileName,
                        reason: "Transfer paused — Android did not confirm it was ready",
                        notifyAndroid: true
                    )
                    completion()
                }
                return
            }

            let resumeOffset: Int64
            let supportsCommitAck: Bool
            do {
                let parts = ack.split(separator: ":", omittingEmptySubsequences: false).map(String.init)
                guard (2...3).contains(parts.count),
                      parts[0] == transfer.transferId,
                      let parsedOffset = Int64(parts[1]),
                      parsedOffset >= 0,
                      parsedOffset <= fileSize,
                      parts.count == 2 || parts[2] == "ack1" else {
                    throw NSError(domain: "ClipSync", code: 2, userInfo: [NSLocalizedDescriptionKey: "Invalid Android resume acknowledgement"])
                }
                resumeOffset = parsedOffset
                supportsCommitAck = parts.count == 3 && parts[2] == "ack1"
                print("[ClipSyncResume] transfer=\(transfer.transferId) tcp_ready offset=\(resumeOffset)")
            } catch {
                fileHandle.closeFile()
                DispatchQueue.main.async {
                    guard self.sendSessionGeneration == generation else { return }
                    self.handleFailedSendAttempt(
                        transfer,
                        fileName: fileName,
                        reason: "Transfer paused — Android resume acknowledgement was invalid",
                        notifyAndroid: true
                    )
                    completion()
                }
                return
            }

            // 4. Dial Android's TCP server and stream
            self.queue.async {
                guard self.sendSessionGeneration == generation,
                      !self.isTransferCancelled(transfer.transferId) else {
                    fileHandle.closeFile()
                    self.abandonSendHandshake(transfer, generation: generation, completion: completion)
                    return
                }
                self.streamFileToAndroid(
                    fileHandle: fileHandle,
                    fileSize:   fileSize,
                    fileName:   fileName,
                    ip:         androidIp,
                    port:       androidTcpPort,
                    isFolderArchive: transfer.isFolderArchive,
                    transferId: transfer.transferId,
                    resumeOffset: resumeOffset,
                    requireCommitAck: supportsCommitAck,
                    completion: completion
                )
            }
        }
    }

    private func abandonSendHandshake(
        _ transfer: OutboundTransfer,
        generation: Int,
        completion: @escaping () -> Void
    ) {
        DispatchQueue.main.async {
            guard self.sendSessionGeneration == generation else { return }
            let transferId = transfer.transferId
            if self.isOutboundTransferUserPaused(transferId),
               !self.isTransferCancelled(transferId),
               !self.queuedAndroidTransfers.contains(where: { $0.transferId == transferId }) {
                self.queuedAndroidTransfers.insert(transfer, at: 0)
            }
            let ownsSendSlot = self.activeSendTransfer?.transferId == transferId ||
                (self.activeSendTransfer == nil && !self.isSendingFile)
            if ownsSendSlot {
                self.isSendingFile = false
                self.endFileProcessing()
                self.activeSendTransfer = nil
            }
            self.refreshPendingTransferNames()
            completion()
            self.scheduleIdleTransferDisplayReset()
        }
    }

    /// Alias kept for backwards compatibility with MenuBarView and other callers.
    func sendFile(url: URL) {
        sendFiles(urls: [url])
    }

    // MARK: - TCP stream to Android (streaming — no full RAM load)

    private func streamFileToAndroid(
        fileHandle: FileHandle,
        fileSize:   Int64,
        fileName:   String,
        ip:         String,
        port:       Int,
        isFolderArchive: Bool = false,
        transferId: String? = nil,
        resumeOffset: Int64 = 0,
        requireCommitAck: Bool = false,
        completion: @escaping () -> Void
    ) {
        guard let hexKey = KeychainHelper.getEncryptionKey(),
              let keyData = hexKey.hexToData() else {
            fileHandle.closeFile()
            DispatchQueue.main.async {
                self.isSendingFile = false
                self.currentTransferFileName = nil
                self.transferSpeedString = ""
                completion()
            }
            return
        }

        let key = SymmetricKey(data: keyData)
        let chunkSize  = 1024 * 1024
        let magic: UInt32 = 0x434C5359
        let isUltraFast = MacSettingsStore.isUltraFastEnabled
        // 0x03/0x04 = single file (encrypted / UltraFast); 0x05/0x06 = folder archive (encrypted / UltraFast)
        let typeCode: UInt8
        if isFolderArchive {
            typeCode = isUltraFast ? 0x06 : 0x05
        } else {
            typeCode = isUltraFast ? 0x04 : 0x03
        }

        // Build 24-byte header
        var header = Data(capacity: 24)
        var magicBE  = magic.bigEndian;    header.append(contentsOf: withUnsafeBytes(of: &magicBE)  { Array($0) })
        header.append(
            transferId == nil ? 0x01 : (requireCommitAck ? 0x03 : 0x02)
        )
        header.append(typeCode)
        header.append(contentsOf: [0x00, 0x00]) // reserved
        var totalBE  = fileSize.bigEndian; header.append(contentsOf: withUnsafeBytes(of: &totalBE)  { Array($0) })
        var chunkBE  = Int64(chunkSize).bigEndian; header.append(contentsOf: withUnsafeBytes(of: &chunkBE)  { Array($0) })

        // Filename preamble
        let nameData = fileName.data(using: .utf8) ?? Data()
        var nameLenBE = UInt32(nameData.count).bigEndian
        var preamble = Data()
        preamble.append(contentsOf: withUnsafeBytes(of: &nameLenBE) { Array($0) })
        preamble.append(nameData)
        if let transferId, let idData = transferId.data(using: .utf8) {
            var idLength = UInt16(idData.count).bigEndian
            var offset = resumeOffset.bigEndian
            preamble.append(contentsOf: withUnsafeBytes(of: &idLength) { Array($0) })
            preamble.append(idData)
            preamble.append(contentsOf: withUnsafeBytes(of: &offset) { Array($0) })
        }

        let host       = NWEndpoint.Host(ip)
        let nwPort     = NWEndpoint.Port(rawValue: UInt16(port))!
        let tcpOptions = NWProtocolTCP.Options()
        tcpOptions.noDelay = true
        let outgoingParams = NWParameters(tls: nil, tcp: tcpOptions)
        if let ipOptions = outgoingParams.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options {
            ipOptions.version = .v4
        }
        let connection = NWConnection(host: host, port: nwPort, using: outgoingParams)
        if transferId == nil {
            activeTextConnection = connection
        } else {
            activeSendConnection = connection
            sendPauseRequested = false
            pendingSendPauseReason = nil
        }

        let startTime  = Date()

        connection.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                if let transferId,
                   self.isOutboundTransferUserPaused(transferId) {
                    self.sendPauseRequested = true
                    self.activeSendConnection = nil
                    self.activeSendAwaitingCommitAck = false
                    fileHandle.closeFile()
                    connection.cancel()
                    DispatchQueue.main.async {
                        if let current = self.activeSendTransfer,
                           current.transferId == transferId {
                            if !self.isTransferCancelled(transferId),
                               !self.queuedAndroidTransfers.contains(where: { $0.transferId == transferId }) {
                                self.queuedAndroidTransfers.insert(current, at: 0)
                            }
                            self.activeSendTransfer = nil
                        }
                        self.isSendingFile = false
                        self.isTransferPaused = false
                        self.transferSpeedString = ""
                        self.currentTransferFileName = nil
                        self.refreshPendingTransferNames()
                        completion()
                    }
                    return
                }
                if let transferId {
                    self.markLocallyTransmitted(transferId)
                    print("[ClipSyncResume] transfer=\(transferId) TCP ready; streaming from offset=\(resumeOffset)")
                }
                if transferId != nil {
                    self.updateFileProcessing(progress: 0.92, indeterminate: false)
                }
                if resumeOffset > 0 {
                    try? fileHandle.seek(toOffset: UInt64(resumeOffset))
                }

                // Send header + preamble first (plus HMAC trailer for UltraFast 0x04/0x06), then stream chunks
                var initialPayload = header + preamble
                if typeCode == 0x04 || typeCode == 0x06 {
                    let wireVersion = Int(transferId == nil ? 0x01 : (requireCommitAck ? 0x03 : 0x02))
                    initialPayload.append(self.computeUltraFastHeaderHmac(
                        key: key,
                        protocolVersion: wireVersion,
                        typeCode: Int(typeCode),
                        totalSize: fileSize,
                        fileName: fileName,
                        transferId: transferId,
                        resumeOffset: resumeOffset
                    ))
                }
                connection.send(content: initialPayload, completion: .contentProcessed { [weak self] error in
                    guard let self else { return }
                    if transferId != nil {
                        self.endFileProcessing()
                    }
                    if let error {
                        fileHandle.closeFile()
                        self.finishAndroidFileSend(connection: connection, fileName: fileName, error: error, completion: completion)
                        return
                    }
                    if typeCode == 0x04 || typeCode == 0x06 {
                        self.sendNextZeroCopyChunk(
                            connection: connection,
                            fileHandle: fileHandle,
                            fileSize: fileSize,
                            fileName: fileName,
                            totalSent: resumeOffset,
                            startTime: startTime,
                            requireCommitAck: requireCommitAck,
                            completion: completion
                        )
                    } else {
                        // Kick off recursive chunk streaming
                        self.sendNextChunk(
                            connection:  connection,
                            fileHandle:  fileHandle,
                            fileSize:    fileSize,
                            fileName:    fileName,
                            key:         key,
                            chunkSize:   chunkSize,
                            totalSent:   resumeOffset,
                            startTime:   startTime,
                            requireCommitAck: requireCommitAck,
                            completion:  completion
                        )
                    }
                })

            case .failed(let err):
                fileHandle.closeFile()
                connection.cancel()
                self.finishAndroidFileSend(connection: connection, fileName: fileName, error: err, completion: completion)
            case .waiting(let err):
                // Waiting for a route can otherwise pin the queue for five minutes.
                // Treat it as a paused attempt; the queued item owns the retry.
                fileHandle.closeFile()
                connection.cancel()
                self.finishAndroidFileSend(connection: connection, fileName: fileName, error: err, completion: completion)
            case .cancelled:
                if self.activeSendAwaitingCommitAck,
                   self.activeSendConnection === connection {
                    return
                }
                fileHandle.closeFile()
                let cancelled = NSError(
                    domain: "ClipSync",
                    code: NSUserCancelledError,
                    userInfo: [NSLocalizedDescriptionKey: "TCP connection cancelled"]
                )
                self.finishAndroidFileSend(connection: connection, fileName: fileName, error: cancelled, completion: completion)
            default: break
            }
        }
        connection.start(queue: queue)

        if transferId == nil {
            queue.asyncAfter(deadline: .now() + 30.0) { [weak self, weak connection] in
                guard let self, let connection, self.activeTextConnection === connection else { return }
                connection.cancel()
            }
            return
        }

        // Progress-based stall watchdog: abort only after 30s with no forward chunk progress.
        resetSendProgressStallWatchdog(for: connection)
    }

    private func resetSendProgressStallWatchdog(for connection: NWConnection) {
        guard activeSendConnection === connection else { return }
        sendProgressStallWorkItem?.cancel()
        let work = DispatchWorkItem { [weak self, weak connection] in
            guard let self, let connection, self.activeSendConnection === connection else { return }
            self.pauseSend(connection: connection, reason: "Transfer paused (connection stalled)")
        }
        sendProgressStallWorkItem = work
        queue.asyncAfter(deadline: .now() + 30.0, execute: work)
    }

    /// Reads one chunk from FileHandle, encrypts it, and sends it.
    /// Calls itself recursively until EOF, then calls finishAndroidFileSend.
    private func sendNextChunk(
        connection: NWConnection,
        fileHandle: FileHandle,
        fileSize:   Int64,
        fileName:   String,
        key:        SymmetricKey,
        chunkSize:  Int,
        totalSent:  Int64,
        startTime:  Date,
        requireCommitAck: Bool,
        completion: @escaping () -> Void
    ) {
        // Read next chunk from disk — only chunkSize bytes at a time
        let rawChunk: Data
        if #available(macOS 10.15.4, *) {
            rawChunk = (try? fileHandle.read(upToCount: chunkSize)) ?? Data()
        } else {
            rawChunk = fileHandle.readData(ofLength: chunkSize)
        }

        guard !rawChunk.isEmpty else {
            // EOF reached — we're done
            fileHandle.closeFile()
            guard totalSent == fileSize else {
                finishAndroidFileSend(
                    connection: connection,
                    fileName: fileName,
                    error: NSError(
                        domain: "ClipSync",
                        code: 4,
                        userInfo: [NSLocalizedDescriptionKey: "Source file changed during transfer"]
                    ),
                    completion: completion
                )
                return
            }
            if requireCommitAck {
                awaitAndroidCommitAck(connection: connection, fileName: fileName, completion: completion)
            } else {
                finishAndroidFileSend(connection: connection, fileName: fileName, error: nil, completion: completion)
            }
            return
        }

        let nonce = AES.GCM.Nonce()
        guard let sealed = try? AES.GCM.seal(rawChunk, using: key, nonce: nonce),
              let combined = sealed.combined else {
            fileHandle.closeFile()
            finishAndroidFileSend(connection: connection, fileName: fileName, error: ClipSyncServerError.encryptionFailed, completion: completion)
            return
        }

        var packet = Data(capacity: 4 + combined.count)
        var lenBE  = UInt32(combined.count).bigEndian
        packet.append(contentsOf: withUnsafeBytes(of: &lenBE) { Array($0) })
        packet.append(combined)

        let newTotalSent = totalSent + Int64(rawChunk.count)
        let elapsed = max(Date().timeIntervalSince(startTime), 0.001)
        let mbps = Double(newTotalSent) / elapsed / 1_048_576.0
        let progress = Double(newTotalSent) / Double(max(fileSize, 1))
        DispatchQueue.main.async {
            guard self.isSendingFile, self.activeSendConnection === connection,
                  let activeId = self.activeSendTransfer?.transferId,
                  !self.isTransferCancelled(activeId) else { return }
            self.sendFileProgress = progress
            self.transferProgressByID[activeId] = progress
            self.transferSpeedString = mbps > 0.01 ? String(format: "%.1f MB/s", mbps) : ""
        }

        connection.send(content: packet, completion: .contentProcessed { [weak self] error in
            guard let self else { return }
            if let error {
                fileHandle.closeFile()
                self.finishAndroidFileSend(connection: connection, fileName: fileName, error: error, completion: completion)
                return
            }
            self.resetSendProgressStallWatchdog(for: connection)
            if self.activeSendConnection === connection, let transferId = self.activeSendTransfer?.transferId {
                TransferHealthMonitor.shared.recordBytesDelta(transferId: transferId, deltaBytes: Int64(rawChunk.count))
                _ = TransferHealthMonitor.shared.evaluate(transferId: transferId)
            }
            // Send next chunk — recurse
            self.sendNextChunk(
                connection: connection,
                fileHandle: fileHandle,
                fileSize:   fileSize,
                fileName:   fileName,
                key:        key,
                chunkSize:  chunkSize,
                totalSent:  newTotalSent,
                startTime:  startTime,
                requireCommitAck: requireCommitAck,
                completion: completion
            )
        })
    }

    private func sendNextZeroCopyChunk(
        connection: NWConnection,
        fileHandle: FileHandle,
        fileSize:   Int64,
        fileName:   String,
        totalSent:  Int64,
        startTime:  Date,
        requireCommitAck: Bool,
        completion: @escaping () -> Void
    ) {
        if totalSent >= fileSize {
            fileHandle.closeFile()
            if requireCommitAck {
                awaitAndroidCommitAck(connection: connection, fileName: fileName, completion: completion)
            } else {
                finishAndroidFileSend(connection: connection, fileName: fileName, error: nil, completion: completion)
            }
            return
        }

        let chunkData: Data = autoreleasepool {
            if #available(macOS 10.15.4, *) {
                return (try? fileHandle.read(upToCount: 4 * 1024 * 1024)) ?? Data()
            } else {
                return fileHandle.readData(ofLength: 4 * 1024 * 1024)
            }
        }
        if chunkData.isEmpty {
            fileHandle.closeFile()
            let error = totalSent == fileSize ? nil : NSError(
                domain: "ClipSync",
                code: 4,
                userInfo: [NSLocalizedDescriptionKey: "Source file changed during transfer"]
            )
            if let error {
                finishAndroidFileSend(connection: connection, fileName: fileName, error: error, completion: completion)
            } else if requireCommitAck {
                awaitAndroidCommitAck(connection: connection, fileName: fileName, completion: completion)
            } else {
                finishAndroidFileSend(connection: connection, fileName: fileName, error: nil, completion: completion)
            }
            return
        }

        connection.send(content: chunkData, completion: .contentProcessed { [weak self] error in
            guard let self else { return }
            if let error {
                fileHandle.closeFile()
                self.finishAndroidFileSend(connection: connection, fileName: fileName, error: error, completion: completion)
                return
            }
            self.resetSendProgressStallWatchdog(for: connection)
            if self.activeSendConnection === connection, let transferId = self.activeSendTransfer?.transferId {
                TransferHealthMonitor.shared.recordBytesDelta(transferId: transferId, deltaBytes: Int64(chunkData.count))
                _ = TransferHealthMonitor.shared.evaluate(transferId: transferId)
            }

            let newTotalSent = totalSent + Int64(chunkData.count)
            let progress = fileSize > 0 ? Double(newTotalSent) / Double(fileSize) : 0
            DispatchQueue.main.async {
                guard self.isSendingFile, self.activeSendConnection === connection,
                      let activeId = self.activeSendTransfer?.transferId,
                      !self.isTransferCancelled(activeId) else { return }
                self.sendFileProgress = progress
                self.transferProgressByID[activeId] = progress
                let elapsed = max(0.001, Date().timeIntervalSince(startTime))
                self.transferSpeedString = String(format: "%.1f MB/s", Double(newTotalSent) / elapsed / 1_048_576.0)
            }

            self.sendNextZeroCopyChunk(
                connection: connection, fileHandle: fileHandle, fileSize: fileSize,
                fileName: fileName, totalSent: newTotalSent, startTime: startTime,
                requireCommitAck: requireCommitAck, completion: completion
            )
        })
    }

    private func awaitAndroidCommitAck(
        connection: NWConnection,
        fileName: String,
        completion: @escaping () -> Void
    ) {
        activeSendAwaitingCommitAck = true
        readExact(connection: connection, length: 4) { [weak self] data in
            guard let self else { return }
            guard let data, data.readUInt32BE(at: 0) == self.commitAckMagic else {
                self.finishAndroidFileSend(
                    connection: connection,
                    fileName: fileName,
                    error: NSError(
                        domain: "ClipSync",
                        code: 3,
                        userInfo: [NSLocalizedDescriptionKey: "Android did not confirm the committed file"]
                    ),
                    completion: completion
                )
                return
            }
            self.finishAndroidFileSend(connection: connection, fileName: fileName, error: nil, completion: completion)
        }
    }

    private func finishAndroidFileSend(connection: NWConnection, fileName: String, error: Error?, completion: @escaping () -> Void) {
        // NWConnection may report a content failure and then .cancelled.  Only the
        // connection that still owns the active send may finish the queue entry.
        if activeTextConnection === connection {
            activeTextConnection = nil
            connection.cancel()
            DispatchQueue.main.async(execute: completion)
            return
        }
        guard activeSendConnection === connection else { return }
        sendProgressStallWorkItem?.cancel()
        sendProgressStallWorkItem = nil
        activeSendConnection = nil
        sendPauseRequested = false
        let pauseReason = pendingSendPauseReason
        pendingSendPauseReason = nil
        if error == nil {
            lastSuccessfulSendAt = ProcessInfo.processInfo.systemUptime
        }
        activeSendAwaitingCommitAck = false
        let currentTransfer = activeSendTransfer
        let sentFileURL = currentTransfer?.url
        activeSendTransfer = nil

        DispatchQueue.main.async {
            self.endFileProcessing()
            if let error {
                if let currentTransfer {
                    if self.isTransferCancelled(currentTransfer.transferId) {
                        self.transferProgressByID.removeValue(forKey: currentTransfer.transferId)
                        self.cleanupTemporaryArtifact(for: currentTransfer)
                        self.isSendingFile = false
                        self.currentTransferFileName = nil
                        self.transferSpeedString = ""
                        Task { @MainActor in MacSettingsStore.shared.consumeUltraFastModeIfOnce() }
                        completion()
                        return
                    }
                    if self.isOutboundTransferUserPaused(currentTransfer.transferId) {
                        if !self.queuedAndroidTransfers.contains(where: { $0.transferId == currentTransfer.transferId }) {
                            self.queuedAndroidTransfers.insert(currentTransfer, at: 0)
                        }
                        self.isSendingFile = false
                        self.isTransferPaused = false
                        self.currentTransferFileName = nil
                        self.transferSpeedString = ""
                        self.refreshPendingTransferNames()
                        Task { @MainActor in MacSettingsStore.shared.consumeUltraFastModeIfOnce() }
                        completion()
                        return
                    }
                    print("[ClipSyncResume] transfer=\(currentTransfer.transferId) TCP ended paused: \(error.localizedDescription)")
                    self.handleFailedSendAttempt(
                        currentTransfer,
                        fileName: fileName,
                        reason: pauseReason ?? "Transfer paused — \(error.localizedDescription)",
                        notifyAndroid: true
                    )
                } else {
                    self.isSendingFile = false
                    self.transferSpeedString = ""
                    self.lastError = "Transfer paused — \(error.localizedDescription)"
                }
            } else {
                if let transferId = currentTransfer?.transferId {
                    print("[ClipSyncResume] transfer=\(transferId) sender completed")
                    self.clearTransferAccepted(transferId)
                    self.localSendRetryCounts.removeValue(forKey: transferId)
                    self.transferProgressByID.removeValue(forKey: transferId)
                }
                if let current = currentTransfer {
                    self.cleanupTemporaryArtifact(for: current)
                }
                if self.queuedAndroidTransfers.isEmpty {
                    self.resumeQueuedTransferWhenRouteReturns = false
                    self.queuedTransferRetryAttempt = 0
                    self.queuedTransferRetryWorkItem?.cancel()
                    self.queuedTransferRetryWorkItem = nil
                }
                let isImg = fileName.lowercased().hasSuffix(".png") || fileName.lowercased().hasSuffix(".jpg") || fileName.lowercased().hasSuffix(".jpeg")
                let deviceName = PairingManager.shared.pairedDeviceName
                let newItem = ClipboardItem(
                    content: fileName,
                    timestamp: Date(),
                    deviceName: deviceName,
                    direction: .sent,
                    isImage: isImg,
                    isFile: true,
                    filePath: sentFileURL?.path
                )
                ClipboardManager.shared.recordHistoryItem(newItem)
                self.isSendingFile = false
                self.sendFileProgress = 1.0
                self.currentTransferFileName = nil
                self.transferSpeedString = ""
            }
            Task { @MainActor in MacSettingsStore.shared.consumeUltraFastModeIfOnce() }
            completion()
        }
        connection.cancel()
    }

    // MARK: - File Receive (unchanged)

    private func saveFileToDisk(data: Data, fileName: String?) {
        // Intentionally left blank as file saving is now incremental in readChunks
    }

    // MARK: - Low-level read helpers

    /// Reads exactly [length] bytes, calling [completion] on success or nil on failure.
    private func readExact(
        connection: NWConnection,
        length:     Int,
        completion: @escaping (Data?) -> Void
    ) {
        connection.receive(
            minimumIncompleteLength: length,
            maximumLength:           length
        ) { data, _, isDone, error in
            if error != nil {
                completion(nil)
                return
            }
            guard let data, data.count == length else {
                completion(nil)
                return
            }
            completion(data)
        }
    }
}

private enum ClipSyncServerError: LocalizedError {
    case encryptionFailed

    var errorDescription: String? {
        switch self {
        case .encryptionFailed:
            return "Could not encrypt file chunk"
        }
    }
}

// MARK: - Data helpers

private extension Data {
    func readUInt16BE(at offset: Int) -> UInt16 {
        let slice = self[offset ..< offset + 2]
        return slice.reversed().enumerated().reduce(0) { acc, pair in
            acc | (UInt16(pair.element) << (pair.offset * 8))
        }
    }

    func readUInt32BE(at offset: Int) -> UInt32 {
        let slice = self[offset ..< offset + 4]
        return slice.reversed().enumerated().reduce(0) { acc, pair in
            acc | (UInt32(pair.element) << (pair.offset * 8))
        }
    }

    func readInt64BE(at offset: Int) -> Int64 {
        let slice = self[offset ..< offset + 8]
        return slice.reversed().enumerated().reduce(0) { acc, pair in
            acc | (Int64(pair.element) << (pair.offset * 8))
        }
    }
}

private extension String {
    func hexToData() -> Data? {
        let clean = self.lowercased()
        guard clean.count % 2 == 0 else { return nil }
        var data = Data(capacity: clean.count / 2)
        var idx = clean.startIndex
        while idx < clean.endIndex {
            let nextIdx = clean.index(idx, offsetBy: 2)
            guard let byte = UInt8(clean[idx ..< nextIdx], radix: 16) else { return nil }
            data.append(byte)
            idx = nextIdx
        }
        return data
    }
}

// MARK: - Cloud Fallback Bridge (Reuses Existing Local Transfer Sessions & Staging Files)

nonisolated struct DurableReceiveCheckpoint: Sendable {
    let durableOffset: Int64
    let prefixSha256: String?
    let alreadyCompleted: Bool
    let completedURL: URL?
}

nonisolated struct CloudOutboundLookup: Sendable {
    let transferId: String
    let url: URL
    let fileName: String
    let fileSize: Int64
    let isFolderArchive: Bool
}

nonisolated private struct StoredReceiveCheckpointRecord: Codable, Sendable {
    let transferId: String
    let durableOffset: Int64
    let prefixSha256: String?
    let updatedAt: TimeInterval
}

extension ClipSyncServer {

    private func partFileURL(for transferId: String) -> URL {
        let safeId = transferId.replacingOccurrences(of: "/", with: "_")
        return stagingDirectory().appendingPathComponent("\(safeId).part")
    }

    func checkpointURL(for transferId: String) -> URL {
        let safeId = transferId.replacingOccurrences(of: "/", with: "_")
        return stagingDirectory().appendingPathComponent("\(safeId).checkpoint.json")
    }

    /// Persists an atomic durable checkpoint record right after `synchronizeFile()` on local pause.
    func persistCurrentDurableCheckpoint(for transferId: String) {
        let partUrl = partFileURL(for: transferId)
        let size = (try? FileManager.default.attributesOfItem(atPath: partUrl.path)[.size] as? NSNumber)?.int64Value ?? 0
        let record = StoredReceiveCheckpointRecord(
            transferId: transferId,
            durableOffset: max(0, size),
            prefixSha256: nil,
            updatedAt: Date().timeIntervalSince1970
        )
        if let data = try? JSONEncoder().encode(record) {
            try? data.write(to: checkpointURL(for: transferId), options: .atomic)
        }
    }

    /// Captures the exact receiver-confirmed durable byte offset for a transfer:
    /// 1. Drains pending disk writes and fsyncs any active handle.
    /// 2. Reconciles `.part` length against `.checkpoint.json` (truncating uncommitted bytes).
    /// 3. Computes streaming SHA-256 of `[0 ..< durableOffset]` and saves `.checkpoint.json` atomically.
    func captureDurableReceiveCheckpoint(
        for transferId: String,
        expectedTotalSize: Int64
    ) async throws -> DurableReceiveCheckpoint {
        if let completedUrl = completedReceipt(for: transferId, totalSize: expectedTotalSize) {
            return DurableReceiveCheckpoint(
                durableOffset: expectedTotalSize,
                prefixSha256: nil,
                alreadyCompleted: true,
                completedURL: completedUrl
            )
        }

        let partUrl = partFileURL(for: transferId)
        let cpUrl = checkpointURL(for: transferId)

        // Drain any active local TCP receive writes and fsync before reading exact file length.
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            self.queue.async {
                if self.activeReceiveTransferId == transferId {
                    self.cancelReceiveStallTimer()
                    let conn = self.activeReceiveConnection
                    let handle = self.activeReceiveFileHandle
                    self.activeReceiveConnection = nil
                    self.activeReceiveFileHandle = nil
                    self.activeReceiveFileURL = nil
                    self.activeReceiveTransferId = nil
                    conn?.cancel()
                    self.diskWriteQueue.sync {
                        handle?.synchronizeFile()
                        handle?.closeFile()
                    }
                } else {
                    self.diskWriteQueue.sync {}
                }
                continuation.resume()
            }
        }

        if let completedUrl = completedReceipt(for: transferId, totalSize: expectedTotalSize) {
            return DurableReceiveCheckpoint(
                durableOffset: expectedTotalSize,
                prefixSha256: nil,
                alreadyCompleted: true,
                completedURL: completedUrl
            )
        }

        return try await withCheckedThrowingContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                do {
                    var diskSize: Int64 = 0
                    if FileManager.default.fileExists(atPath: partUrl.path) {
                        // Open & fsync existing partial file to guarantee durability.
                        if let h = try? FileHandle(forWritingTo: partUrl) {
                            try? h.synchronize()
                            try? h.close()
                        }
                        diskSize = (try? FileManager.default.attributesOfItem(atPath: partUrl.path)[.size] as? NSNumber)?.int64Value ?? 0
                    }

                    var durableOffset = min(max(0, diskSize), expectedTotalSize)

                    // If a durable checkpoint exists and disk has trailing uncommitted bytes beyond it,
                    // truncate back to the last durable checkpoint before reporting the offset.
                    if let cpData = try? Data(contentsOf: cpUrl),
                       let stored = try? JSONDecoder().decode(StoredReceiveCheckpointRecord.self, from: cpData),
                       stored.transferId == transferId,
                       stored.durableOffset >= 0,
                       stored.durableOffset < durableOffset {
                        if let h = try? FileHandle(forWritingTo: partUrl) {
                            try h.truncate(atOffset: UInt64(stored.durableOffset))
                            try h.synchronize()
                            try h.close()
                        }
                        durableOffset = stored.durableOffset
                    } else if diskSize > expectedTotalSize {
                        if let h = try? FileHandle(forWritingTo: partUrl) {
                            try h.truncate(atOffset: UInt64(expectedTotalSize))
                            try h.synchronize()
                            try h.close()
                        }
                        durableOffset = expectedTotalSize
                    }

                    var prefixSha: String? = nil
                    if durableOffset > 0 {
                        prefixSha = try CloudTransferCrypto.computeFileSHA256(
                            url: partUrl,
                            offset: 0,
                            length: durableOffset
                        )
                    }

                    let updated = StoredReceiveCheckpointRecord(
                        transferId: transferId,
                        durableOffset: durableOffset,
                        prefixSha256: prefixSha,
                        updatedAt: Date().timeIntervalSince1970
                    )
                    if let encoded = try? JSONEncoder().encode(updated) {
                        try encoded.write(to: cpUrl, options: .atomic)
                    }

                    continuation.resume(returning: DurableReceiveCheckpoint(
                        durableOffset: durableOffset,
                        prefixSha256: prefixSha,
                        alreadyCompleted: false,
                        completedURL: nil
                    ))
                } catch {
                    continuation.resume(throwing: error)
                }
            }
        }
    }

    /// Reconciles the local `.part` file to `expectedBaseOffset` before appending decrypted cloud bytes.
    func prepareLocalPartFileForCloudAppend(
        transferId: String,
        expectedBaseOffset: Int64
    ) async throws -> URL {
        let partUrl = partFileURL(for: transferId)

        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            self.queue.async {
                if self.activeReceiveTransferId == transferId {
                    self.cancelReceiveStallTimer()
                    let conn = self.activeReceiveConnection
                    let handle = self.activeReceiveFileHandle
                    self.activeReceiveConnection = nil
                    self.activeReceiveFileHandle = nil
                    self.activeReceiveFileURL = nil
                    self.activeReceiveTransferId = nil
                    conn?.cancel()
                    self.diskWriteQueue.sync {
                        handle?.synchronizeFile()
                        handle?.closeFile()
                    }
                } else {
                    self.diskWriteQueue.sync {}
                }
                continuation.resume()
            }
        }

        if !FileManager.default.fileExists(atPath: partUrl.path) {
            guard expectedBaseOffset == 0 else {
                throw CloudCryptoError.invalidOffset("Missing local partial file for offset \(expectedBaseOffset)")
            }
            FileManager.default.createFile(atPath: partUrl.path, contents: nil, attributes: nil)
        }

        let currentSize = (try? FileManager.default.attributesOfItem(atPath: partUrl.path)[.size] as? NSNumber)?.int64Value ?? -1
        guard currentSize >= expectedBaseOffset else {
            throw CloudCryptoError.invalidOffset("Local partial file (\(currentSize) B) is smaller than confirmed offset (\(expectedBaseOffset) B)")
        }

        if currentSize > expectedBaseOffset, let h = try? FileHandle(forWritingTo: partUrl) {
            try h.truncate(atOffset: UInt64(expectedBaseOffset))
            try h.synchronize()
            try h.close()
        }

        return partUrl
    }

    /// Commits a verified cloud-completed `.part` file using the exact same Downloads/receipt/history
    /// pipeline as local Wi-Fi transfers.
    func commitCloudReceivedFile(
        transferId: String,
        partURL: URL,
        fileName: String,
        totalFileSize: Int64
    ) throws -> URL {
        let dest = try commitStagedFileToDownloads(partUrl: partURL, fileName: fileName)
        try saveCompletedReceipt(
            transferId: transferId,
            totalSize: totalFileSize,
            fileName: fileName,
            destinationURL: dest
        )
        try? FileManager.default.removeItem(at: checkpointURL(for: transferId))
        deliver(data: Data(), typeCode: 0x03, fileName: fileName, fileUrl: dest, transferId: transferId)
        removeAndroidQueuedTransfer(transferId)
        return dest
    }

    /// Looks up a local paused or queued outbound transfer by transferId for receiver-initiated cloud continuation.
    func lookupOutboundTransferForCloud(transferId: String) -> CloudOutboundLookup? {
        let candidate: OutboundTransfer?
        if pausedAwaitingChoiceSendTransfer?.transferId == transferId {
            candidate = pausedAwaitingChoiceSendTransfer
        } else if let cloudActive = cloudActiveOutboundTransfers[transferId] {
            candidate = cloudActive
        } else if activeSendTransfer?.transferId == transferId {
            candidate = activeSendTransfer
        } else {
            candidate = queuedAndroidTransfers.first(where: { $0.transferId == transferId })
        }

        guard let transfer = candidate else { return nil }
        let fileName = transfer.displayName ?? transfer.url.lastPathComponent
        let fileSize = (try? FileManager.default.attributesOfItem(atPath: transfer.url.path)[.size] as? NSNumber)?.int64Value ?? 0
        return CloudOutboundLookup(
            transferId: transfer.transferId,
            url: transfer.url,
            fileName: fileName,
            fileSize: fileSize,
            isFolderArchive: transfer.isFolderArchive
        )
    }

    /// Bridges the user's "Continue" click on the paused prompt into `CloudTransferCoordinator`.
    func initiateCloudContinuation(transferId: String?) {
        guard let effectiveId = transferId, !effectiveId.isEmpty else {
            transferChoiceNotice = "Could not identify the paused transfer for Internet continuation."
            return
        }
        guard !isTransferCancelled(effectiveId) else { return }

        if pausedTransferDirection == "send" || pausedAwaitingChoiceSendTransfer?.transferId == effectiveId {
            let transfer = [pausedAwaitingChoiceSendTransfer, activeSendTransfer]
                .compactMap { $0 }
                .first(where: { $0.transferId == effectiveId })
                ?? queuedAndroidTransfers.first(where: { $0.transferId == effectiveId })
            guard let transfer else {
                transferChoiceNotice = "Transfer source is no longer queued. Re-share the file."
                return
            }
            let fileName = transfer.displayName ?? currentTransferFileName ?? transfer.url.lastPathComponent
            let fileSize = (try? FileManager.default.attributesOfItem(atPath: transfer.url.path)[.size] as? NSNumber)?.int64Value ?? transferTotalBytes
            let hadLocal = hadLocalTransmission(transfer.transferId)

            // Pause local Wi-Fi auto-retry for this transfer while cloud continuation owns it,
            // retaining a reference so fallback to "Later on WiFi" remains intact on error/quota.
            guard cloudActiveOutboundTransfers[transfer.transferId] == nil else { return }
            cloudActiveOutboundTransfers[transfer.transferId] = transfer
            isCloudTransferActive = true
            activeCloudTransferId = transfer.transferId
            if pausedAwaitingChoiceSendTransfer?.transferId == transfer.transferId {
                pausedAwaitingChoiceSendTransfer = nil
            }
            queuedAndroidTransfers.removeAll { $0.transferId == transfer.transferId }
            refreshPendingTransferNames()

            CloudTransferCoordinator.shared.continuePausedTransfer(
                transferId: transfer.transferId,
                direction: "send",
                fileName: fileName,
                sourceURL: transfer.url,
                isFolderArchive: transfer.isFolderArchive,
                totalFileSize: fileSize,
                hadLocalTransferActivity: hadLocal
            )
        } else {
            let fileName = currentTransferFileName ?? "File"
            let totalBytes = transferTotalBytes
            CloudTransferCoordinator.shared.continuePausedTransfer(
                transferId: effectiveId,
                direction: "receive",
                fileName: fileName,
                sourceURL: nil,
                isFolderArchive: false,
                totalFileSize: totalBytes,
                hadLocalTransferActivity: true
            )
        }
    }

    func showCloudChoiceNotice(_ message: String) {
        transferChoiceNotice = message
        lastError = message
    }

    func onCloudTransferCancelledByOfflineMode() {
        isCloudTransferActive = false
        activeCloudTransferId = nil
        isSendingFile = false
        hasActiveClient = false
        sendFileProgress = 0
        transferProgress = 0
        stopSpeedTimer()
        transferChoiceNotice = "Full Offline Mode enabled — cloud transfer stopped."
        lastError = nil
        cloudActiveOutboundTransfers.removeAll()
        clearAllCloudBatchApprovals()
    }

    func beginCloudTransferUI(
        transferId: String,
        fileName: String,
        direction: String,
        totalBytes: Int64,
        statusNotice: String?
    ) {
        guard !isTransferCancelled(transferId) else { return }
        isTransferPaused = false
        pausedTransferId = nil
        activeCloudTransferId = transferId
        isCloudTransferActive = true
        currentTransferFileName = fileName
        transferTotalBytes = totalBytes
        transferChoiceNotice = statusNotice
        lastError = nil
        if direction == "send" {
            isSendingFile = true
        } else {
            hasActiveClient = true
        }
    }

    func updateCloudTransferProgress(
        transferId: String,
        direction: String,
        bytesTransferred: Int64,
        totalBytes: Int64,
        progress: Double,
        speedString: String
    ) {
        guard !isTransferCancelled(transferId) else { return }
        let clamped = min(max(progress, 0.0), 1.0)
        activeCloudTransferId = transferId
        isCloudTransferActive = true
        transferTotalBytes = totalBytes
        transferSpeedString = speedString
        transferProgressByID[transferId] = clamped
        if direction == "send" {
            isSendingFile = true
            sendFileProgress = clamped
        } else {
            hasActiveClient = true
            bytesReceived = bytesTransferred
            transferProgress = clamped
        }
    }

    func finishCloudUploadDelivered(transferId: String, fileName: String) {
        guard !isTransferCancelled(transferId) else { return }
        clearLocalTransmissionFlag(transferId)
        clearTransferAccepted(transferId)
        clearCloudBatchApproval(transferId)
        transferProgressByID.removeValue(forKey: transferId)
        queuedAndroidTransfers.removeAll { $0.transferId == transferId }
        if let cloudOutbound = cloudActiveOutboundTransfers.removeValue(forKey: transferId) {
            cleanupTemporaryArtifact(for: cloudOutbound)
        }
        if pausedAwaitingChoiceSendTransfer?.transferId == transferId {
            pausedAwaitingChoiceSendTransfer = nil
        }
        if activeCloudTransferId == transferId {
            isCloudTransferActive = false
            activeCloudTransferId = nil
        }
        isSendingFile = false
        sendFileProgress = 1.0
        transferSpeedString = ""
        currentTransferFileName = nil
        transferChoiceNotice = nil
        lastError = nil
        refreshPendingTransferNames()

        let newItem = ClipboardItem(
            content: "\(fileName) (Internet)",
            timestamp: Date(),
            deviceName: PairingManager.shared.pairedDeviceName,
            direction: .sent,
            isImage: false,
            isFile: true,
            filePath: nil
        )
        ClipboardManager.shared.recordHistoryItem(newItem)
        sendNextQueuedFileIfNeeded()
    }

    func finishCloudReceiveCompleted(
        transferId: String,
        fileName: String,
        totalBytes: Int64,
        committedURL: URL?
    ) {
        clearTransferAccepted(transferId)
        transferProgressByID.removeValue(forKey: transferId)
        if activeCloudTransferId == transferId {
            isCloudTransferActive = false
            activeCloudTransferId = nil
        }
        hasActiveClient = false
        isTransferPaused = false
        pausedTransferId = nil
        bytesReceived = totalBytes
        transferTotalBytes = totalBytes
        transferProgress = 1.0
        transferSpeedString = ""
        currentTransferFileName = nil
        transferChoiceNotice = nil
        lastError = nil
    }

    func failCloudTransferUI(transferId: String, direction: String, message: String) {
        if activeCloudTransferId == transferId {
            isCloudTransferActive = false
            activeCloudTransferId = nil
        }
        if direction == "send" {
            isSendingFile = false
            if let restored = cloudActiveOutboundTransfers.removeValue(forKey: transferId) {
                pausedAwaitingChoiceSendTransfer = restored
            }
        } else {
            hasActiveClient = false
        }
        transferSpeedString = ""
        lastError = message
        transferChoiceNotice = message
        // Keep the paused overlay available so user can fall back to "Later on WiFi" or Cancel.
        pausedTransferId = transferId
        pausedTransferDirection = direction
        isTransferPaused = true
    }
}
