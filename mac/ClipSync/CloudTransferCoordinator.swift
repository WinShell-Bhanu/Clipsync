import Foundation
import FirebaseCore
import FirebaseFirestore
import Network
import os

// MARK: - Persisted Cloud Transfer State (Survives macOS App Restarts)

nonisolated struct PersistedCloudTransfer: Codable, Sendable {
    var transferId: String
    var direction: String // "send" or "receive"
    var fileName: String
    var sourceFilePath: String?
    var isFolderArchive: Bool
    var totalFileSize: Int64
    var acknowledgedOffset: Int64?
    var freshOfflineTransfer: Bool
    var saltBase64: String?
    var completedPartETags: [Int: String]
    var expectedPrefixSha256: String?
    var state: String
    var updatedAt: TimeInterval
    var completedDownloadSegments: Int? = 0
    var waitingForReconnect: Bool? = false
}

// MARK: - Cloud Transfer Coordinator (Integrates directly with ClipSyncServer)

final class CloudTransferCoordinator {
    static let shared = CloudTransferCoordinator()

    private let logger = Logger(subsystem: "com.OP.ClipSync", category: "CloudTransferCoordinator")
    private var transfersListener: ListenerRegistration?
    private var listeningPairingId: String?

    private var persistedTransfers: [String: PersistedCloudTransfer] = [:]
    private var activeTasks: [String: Task<Void, Never>] = [:]
    private var processingDownloadIDs: Set<String> = []
    private var processingUploadIDs: Set<String> = []

    // Remote transfer states synced from the Firestore snapshot listener.
    private var remoteUploadedSegments: [String: Int] = [:]
    private var remoteTransferState: [String: String] = [:]
    private var segmentWaiters: [String: [CheckedContinuation<Void, Never>]] = [:]

    // Internet reconnect watcher for automatic mid-transfer resumption.
    private var internetMonitor: NWPathMonitor?
    private let internetMonitorQueue = DispatchQueue(label: "com.OP.ClipSync.CloudReconnectMonitor")
    private var isInternetAvailable: Bool = true
    private(set) var isCurrentPathExpensiveOrConstrained: Bool = false
    private var reconnectDebounceTask: Task<Void, Never>?

    private let maxRetryAttempts = 4

    private init() {
        loadPersistedState()
    }

    // MARK: - Storage Paths

    nonisolated private static func cloudStagingRoot() -> URL {
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        let dir = support
            .appendingPathComponent("ClipSync", isDirectory: true)
            .appendingPathComponent("CloudStaging", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    nonisolated private static func transferStagingDir(for transferId: String) -> URL {
        let safe = transferId.replacingOccurrences(of: "/", with: "_")
        return cloudStagingRoot().appendingPathComponent(safe, isDirectory: true)
    }

    nonisolated private static func stateFileURL() -> URL {
        cloudStagingRoot().appendingPathComponent("cloud_state_v1.json")
    }

    // MARK: - Lifecycle & Firestore Signaling Listener

    func startMonitoringIfPaired() {
        // Respect Full Offline Mode: zero Firebase/Firestore/R2 listeners when offline.
        guard !MacSettingsStore.isFullOfflineModeEnabled else {
            stopMonitoring()
            return
        }
        guard PairingManager.shared.isPaired,
              let pairingId = PairingManager.shared.pairingId,
              !pairingId.isEmpty else {
            stopMonitoring()
            return
        }
        _ = FirebaseManager.shared
        guard FirebaseApp.app() != nil else { return }

        if listeningPairingId == pairingId && transfersListener != nil {
            return
        }

        stopMonitoring()
        listeningPairingId = pairingId
        pruneExpiredLocalStaging()

        let db = FirebaseManager.shared.db
        // Single-field equality query requires zero composite indexes in Firestore.
        transfersListener = db.collection("cloudTransfers")
            .whereField("pairingId", isEqualTo: pairingId)
            .addSnapshotListener { [weak self] snapshot, error in
                guard let self else { return }
                if let error {
                    self.logger.error("cloudTransfers listener error: \(error.localizedDescription, privacy: .public)")
                    return
                }
                guard let docs = snapshot?.documents else { return }
                for doc in docs {
                    self.handleCloudTransferDocument(doc.documentID, data: doc.data())
                }
            }

        startInternetMonitorIfNeeded()
        recoverPersistedTransfersAfterLaunch()
    }

    func stopMonitoring() {
        transfersListener?.remove()
        transfersListener = nil
        listeningPairingId = nil
        internetMonitor?.cancel()
        internetMonitor = nil
        for (_, task) in activeTasks {
            task.cancel()
        }
        activeTasks.removeAll()
        processingDownloadIDs.removeAll()
        processingUploadIDs.removeAll()
        for (_, waiters) in segmentWaiters {
            for w in waiters { w.resume() }
        }
        segmentWaiters.removeAll()
        remoteUploadedSegments.removeAll()
        remoteTransferState.removeAll()
    }

    /// Cancels all active cloud tasks, clears waiting-for-reconnect records, and notifies ClipSyncServer
    /// when Full Offline Mode is turned ON or pairing is reset.
    func cancelAllForOfflineMode() {
        stopMonitoring()
        let ids = Array(persistedTransfers.keys)
        for id in ids {
            persistedTransfers.removeValue(forKey: id)
            cleanupLocalStaging(for: id)
        }
        savePersistedState()
        ClipSyncServer.shared.onCloudTransferCancelledByOfflineMode()
    }

    private func startInternetMonitorIfNeeded() {
        guard internetMonitor == nil else { return }
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] path in
            let nowAvailable = (path.status == .satisfied)
            let expensiveOrConstrained = path.isExpensive || path.isConstrained
            Task { @MainActor [weak self] in
                guard let self else { return }
                let wasAvailable = self.isInternetAvailable
                self.isInternetAvailable = nowAvailable
                self.isCurrentPathExpensiveOrConstrained = expensiveOrConstrained
                if MacSettingsStore.isFullOfflineModeEnabled { return }
                if MacSettingsStore.avoidExpensiveCloudNetworkEnabled && expensiveOrConstrained { return }
                if nowAvailable && (!wasAvailable || self.hasWaitingForReconnect()) {
                    self.reconnectDebounceTask?.cancel()
                    self.reconnectDebounceTask = Task { @MainActor [weak self] in
                        try? await Task.sleep(nanoseconds: 1_500_000_000)
                        guard let self, !Task.isCancelled else { return }
                        self.logger.info("Internet connectivity restored — resuming waiting cloud transfers")
                        self.resumeWaitingCloudTransfers()
                    }
                }
            }
        }
        monitor.start(queue: internetMonitorQueue)
        internetMonitor = monitor
    }

    private func hasWaitingForReconnect() -> Bool {
        persistedTransfers.values.contains { $0.waitingForReconnect == true }
    }

    private func resumeWaitingCloudTransfers() {
        guard let credentials = resolveCredentials() else { return }
        let waitingIds = persistedTransfers.values
            .filter { $0.waitingForReconnect == true }
            .map(\.transferId)
        guard !waitingIds.isEmpty else { return }

        let db = FirebaseManager.shared.db
        for transferId in waitingIds {
            guard var rec = persistedTransfers[transferId] else { continue }
            rec.waitingForReconnect = false
            rec.updatedAt = Date().timeIntervalSince1970
            persistedTransfers[transferId] = rec
            savePersistedState()

            db.collection("cloudTransfers").document(transferId).getDocument { [weak self] snap, _ in
                guard let self else { return }
                if let data = snap?.data() {
                    self.handleCloudTransferDocument(transferId, data: data)
                } else if rec.direction == "send", rec.freshOfflineTransfer, let path = rec.sourceFilePath {
                    self.initiateSenderCloudContinue(
                        transferId: transferId,
                        fileName: rec.fileName,
                        sourceURL: URL(fileURLWithPath: path),
                        isFolderArchive: rec.isFolderArchive,
                        totalFileSize: rec.totalFileSize,
                        hadLocalTransferActivity: false,
                        credentials: credentials
                    )
                }
            }
        }
    }

    /// Called when an FCM silent push arrives for a cloud transfer update.
    func handlePushWakeup(transferId: String?, action: String?) {
        guard let pairingId = PairingManager.shared.pairingId,
              !pairingId.isEmpty else { return }
        _ = FirebaseManager.shared
        guard FirebaseApp.app() != nil else { return }

        startMonitoringIfPaired()

        guard let transferId, !transferId.isEmpty else { return }
        let db = FirebaseManager.shared.db
        db.collection("cloudTransfers").document(transferId).getDocument { [weak self] snap, _ in
            guard let self, let data = snap?.data() else { return }
            self.handleCloudTransferDocument(transferId, data: data)
        }
    }

    // MARK: - User Action: "Continue" over Internet (R2)

    func isTrackingTransfer(_ transferId: String) -> Bool {
        persistedTransfers[transferId] != nil || activeTasks[transferId] != nil
    }

    /// Invoked from ClipSyncServer when the user taps "Continue" on a paused/offline transfer.
    func continuePausedTransfer(
        transferId: String,
        direction: String,
        fileName: String,
        sourceURL: URL?,
        isFolderArchive: Bool,
        totalFileSize: Int64,
        hadLocalTransferActivity: Bool
    ) {
        guard let credentials = resolveCredentials() else {
            ClipSyncServer.shared.failCloudTransferUI(
                transferId: transferId,
                direction: direction,
                message: "Pair your device first to continue over Internet."
            )
            return
        }

        startMonitoringIfPaired()

        if direction == "receive" {
            initiateReceiverCloudContinue(
                transferId: transferId,
                fileName: fileName,
                totalFileSize: totalFileSize,
                credentials: credentials
            )
        } else {
            guard let sourceURL else {
                ClipSyncServer.shared.failCloudTransferUI(
                    transferId: transferId,
                    direction: direction,
                    message: "Source file is no longer accessible. Re-share the file."
                )
                return
            }
            initiateSenderCloudContinue(
                transferId: transferId,
                fileName: fileName,
                sourceURL: sourceURL,
                isFolderArchive: isFolderArchive,
                totalFileSize: totalFileSize,
                hadLocalTransferActivity: hadLocalTransferActivity,
                credentials: credentials
            )
        }
    }

    /// Cancels an active or pending cloud transfer and triggers backend R2 cleanup + quota release.
    func cancelTransfer(transferId: String, reason: String = "cancelled_by_user") {
        activeTasks[transferId]?.cancel()
        activeTasks.removeValue(forKey: transferId)
        processingUploadIDs.remove(transferId)
        processingDownloadIDs.remove(transferId)
        remoteUploadedSegments.removeValue(forKey: transferId)
        remoteTransferState[transferId] = "cancelled"
        notifySegmentWaiters(for: transferId)
        persistedTransfers.removeValue(forKey: transferId)
        savePersistedState()
        cleanupLocalStaging(for: transferId)

        guard let credentials = resolveCredentials() else { return }
        Task {
            for attempt in 1...3 {
                do {
                    _ = try await CloudTransferAPI.shared.cancelCloudTransfer(
                        pairingId: credentials.pairingId,
                        deviceId: credentials.deviceId,
                        pairingSecretHex: credentials.secretHex,
                        transferId: transferId,
                        reason: reason
                    )
                    return
                } catch {
                    if attempt < 3 {
                        try? await Task.sleep(nanoseconds: UInt64(attempt) * 1_500_000_000)
                    }
                }
            }
        }
    }

    func pauseTransferByUser(transferId: String) {
        activeTasks[transferId]?.cancel()
        activeTasks.removeValue(forKey: transferId)
        processingUploadIDs.remove(transferId)
        processingDownloadIDs.remove(transferId)
        if var rec = persistedTransfers[transferId] {
            rec.state = "user_paused"
            rec.waitingForReconnect = false
            rec.updatedAt = Date().timeIntervalSince1970
            persistedTransfers[transferId] = rec
            savePersistedState()
        }
    }

    func resumeUserPausedTransfer(transferId: String) -> Bool {
        guard var rec = persistedTransfers[transferId] else { return false }
        let nextState: String
        if rec.direction == "receive" {
            nextState = "ready_for_download"
        } else {
            nextState = "uploading"
        }
        rec.state = nextState
        rec.waitingForReconnect = true
        rec.updatedAt = Date().timeIntervalSince1970
        persistedTransfers[transferId] = rec
        savePersistedState()
        resumeWaitingCloudTransfers()
        return true
    }

    // MARK: - Receiver-Initiated Continuation

    private func initiateReceiverCloudContinue(
        transferId: String,
        fileName: String,
        totalFileSize: Int64,
        credentials: (pairingId: String, deviceId: String, secretHex: String)
    ) {
        guard totalFileSize > 0 else {
            ClipSyncServer.shared.failCloudTransferUI(
                transferId: transferId,
                direction: "receive",
                message: "Missing file size for cloud continuation. Choose Later on WiFi."
            )
            return
        }

        ClipSyncServer.shared.beginCloudTransferUI(
            transferId: transferId,
            fileName: fileName,
            direction: "receive",
            totalBytes: totalFileSize,
            statusNotice: "Requesting Internet continuation from Android…"
        )

        activeTasks[transferId]?.cancel()
        activeTasks[transferId] = Task { [weak self] in
            guard let self else { return }
            do {
                let checkpoint = try await ClipSyncServer.shared.captureDurableReceiveCheckpoint(
                    for: transferId,
                    expectedTotalSize: totalFileSize
                )

                if checkpoint.alreadyCompleted || checkpoint.durableOffset >= totalFileSize {
                    _ = try? await CloudTransferAPI.shared.requestCloudContinue(
                        pairingId: credentials.pairingId,
                        deviceId: credentials.deviceId,
                        pairingSecretHex: credentials.secretHex,
                        transferId: transferId,
                        callerRole: "receiver",
                        totalFileSize: totalFileSize,
                        acknowledgedOffset: totalFileSize,
                        encryptedReceiverMeta: nil
                    )
                    ClipSyncServer.shared.finishCloudReceiveCompleted(
                        transferId: transferId,
                        fileName: fileName,
                        totalBytes: totalFileSize,
                        committedURL: checkpoint.completedURL
                    )
                    return
                }

                let rxMeta = CloudReceiverCheckpointMeta(
                    durableOffset: checkpoint.durableOffset,
                    prefixSha256: checkpoint.prefixSha256
                )
                let encryptedRxMeta = try CloudTransferCrypto.encryptReceiverCheckpointMeta(
                    rxMeta,
                    pairingSecretHex: credentials.secretHex,
                    transferId: transferId
                )

                var record = PersistedCloudTransfer(
                    transferId: transferId,
                    direction: "receive",
                    fileName: fileName,
                    sourceFilePath: nil,
                    isFolderArchive: false,
                    totalFileSize: totalFileSize,
                    acknowledgedOffset: checkpoint.durableOffset,
                    freshOfflineTransfer: false,
                    saltBase64: nil,
                    completedPartETags: [:],
                    expectedPrefixSha256: checkpoint.prefixSha256,
                    state: "requested_by_receiver",
                    updatedAt: Date().timeIntervalSince1970
                )

                let response = try await CloudTransferAPI.shared.requestCloudContinue(
                    pairingId: credentials.pairingId,
                    deviceId: credentials.deviceId,
                    pairingSecretHex: credentials.secretHex,
                    transferId: transferId,
                    callerRole: "receiver",
                    totalFileSize: totalFileSize,
                    acknowledgedOffset: checkpoint.durableOffset,
                    encryptedReceiverMeta: encryptedRxMeta
                )

                record.state = response.state
                self.persistedTransfers[transferId] = record
                self.savePersistedState()

                let baseProgress = Double(checkpoint.durableOffset) / Double(max(1, totalFileSize))
                ClipSyncServer.shared.updateCloudTransferProgress(
                    transferId: transferId,
                    direction: "receive",
                    bytesTransferred: checkpoint.durableOffset,
                    totalBytes: totalFileSize,
                    progress: baseProgress,
                    speedString: "Waiting for Android…"
                )
            } catch {
                guard !Task.isCancelled else { return }
                self.logger.error("Receiver cloud continue failed: \(error.localizedDescription, privacy: .public)")
                ClipSyncServer.shared.failCloudTransferUI(
                    transferId: transferId,
                    direction: "receive",
                    message: error.localizedDescription
                )
            }
        }
    }

    // MARK: - Sender-Initiated Continuation

    private func initiateSenderCloudContinue(
        transferId: String,
        fileName: String,
        sourceURL: URL,
        isFolderArchive: Bool,
        totalFileSize: Int64,
        hadLocalTransferActivity: Bool,
        credentials: (pairingId: String, deviceId: String, secretHex: String)
    ) {
        // Stage a durable copy of the source file inside CloudStaging so sandbox security-scoped
        // access and restarts never break upload recovery.
        let stagedSourcePath = stageReadableSourceCopyIfNeeded(transferId: transferId, originalURL: sourceURL)
        let effectiveSourcePath = stagedSourcePath ?? sourceURL.path
        let actualSize = (try? FileManager.default.attributesOfItem(atPath: effectiveSourcePath)[.size] as? NSNumber)?.int64Value ?? totalFileSize
        guard actualSize > 0 else {
            ClipSyncServer.shared.failCloudTransferUI(
                transferId: transferId,
                direction: "send",
                message: "Could not read file for cloud upload."
            )
            return
        }

        let isFreshOffline = !hadLocalTransferActivity
        let initialStatus = isFreshOffline
            ? "Preparing encrypted Internet upload…"
            : "Confirming Android's exact received offset…"

        ClipSyncServer.shared.beginCloudTransferUI(
            transferId: transferId,
            fileName: fileName,
            direction: "send",
            totalBytes: actualSize,
            statusNotice: initialStatus
        )

        var record = persistedTransfers[transferId] ?? PersistedCloudTransfer(
            transferId: transferId,
            direction: "send",
            fileName: fileName,
            sourceFilePath: effectiveSourcePath,
            isFolderArchive: isFolderArchive,
            totalFileSize: actualSize,
            acknowledgedOffset: isFreshOffline ? 0 : nil,
            freshOfflineTransfer: isFreshOffline,
            saltBase64: nil,
            completedPartETags: [:],
            expectedPrefixSha256: nil,
            state: isFreshOffline ? "requested_by_receiver" : "awaiting_offset",
            updatedAt: Date().timeIntervalSince1970
        )
        record.sourceFilePath = effectiveSourcePath
        record.totalFileSize = actualSize
        persistedTransfers[transferId] = record
        savePersistedState()

        activeTasks[transferId]?.cancel()
        activeTasks[transferId] = Task { [weak self] in
            guard let self else { return }
            do {
                let continueResp = try await CloudTransferAPI.shared.requestCloudContinue(
                    pairingId: credentials.pairingId,
                    deviceId: credentials.deviceId,
                    pairingSecretHex: credentials.secretHex,
                    transferId: transferId,
                    callerRole: "sender",
                    totalFileSize: actualSize,
                    acknowledgedOffset: isFreshOffline ? 0 : nil,
                    encryptedReceiverMeta: nil,
                    freshOfflineTransfer: isFreshOffline
                )

                if continueResp.state == "completed" {
                    self.completeSenderTransferLocally(transferId: transferId, fileName: fileName)
                    return
                }

                guard self.processingUploadIDs.insert(transferId).inserted else { return }
                defer { self.processingUploadIDs.remove(transferId) }

                if isFreshOffline {
                    try await self.performSenderUpload(
                        transferId: transferId,
                        acknowledgedOffset: 0,
                        expectedPrefixSha256: nil,
                        freshOfflineTransfer: true,
                        credentials: credentials
                    )
                } else if continueResp.offsetConfirmedByReceiver == true,
                          let confirmedOffset = continueResp.acknowledgedOffset {
                    try await self.performSenderUpload(
                        transferId: transferId,
                        acknowledgedOffset: confirmedOffset,
                        expectedPrefixSha256: self.persistedTransfers[transferId]?.expectedPrefixSha256,
                        freshOfflineTransfer: false,
                        credentials: credentials
                    )
                } else {
                    // Wait for receiver to confirm exact durable offset via Firestore snapshot listener.
                    self.persistedTransfers[transferId]?.state = "awaiting_offset"
                    self.savePersistedState()
                    ClipSyncServer.shared.updateCloudTransferProgress(
                        transferId: transferId,
                        direction: "send",
                        bytesTransferred: 0,
                        totalBytes: actualSize,
                        progress: ClipSyncServer.shared.sendFileProgress,
                        speedString: "Waiting for Android offset…"
                    )
                }
            } catch {
                guard !Task.isCancelled else { return }
                self.logger.error("Sender cloud continue failed: \(error.localizedDescription, privacy: .public)")
                if self.isRecoverableNetworkError(error) {
                    self.markTransferWaitingForReconnect(
                        transferId: transferId,
                        direction: "send",
                        totalFileSize: actualSize
                    )
                } else {
                    ClipSyncServer.shared.failCloudTransferUI(
                        transferId: transferId,
                        direction: "send",
                        message: error.localizedDescription
                    )
                }
            }
        }
    }

    // MARK: - Firestore Document State Machine Dispatcher

    private func handleCloudTransferDocument(_ transferId: String, data: [String: Any]) {
        guard let credentials = resolveCredentials() else { return }
        guard let state = data["state"] as? String else { return }
        let senderDeviceId = data["senderDeviceId"] as? String ?? ""
        let receiverDeviceId = data["receiverDeviceId"] as? String ?? ""
        let totalFileSize = (data["totalFileSize"] as? NSNumber)?.int64Value ?? 0
        let uploadMode = data["uploadMode"] as? String ?? "single"
        let uploadedSegments = (data["uploadedSegments"] as? NSNumber)?.intValue ?? 0
        let totalSegments = (data["totalSegments"] as? NSNumber)?.intValue ?? 1

        remoteTransferState[transferId] = state
        if uploadedSegments > (remoteUploadedSegments[transferId] ?? 0) {
            remoteUploadedSegments[transferId] = uploadedSegments
        }
        notifySegmentWaiters(for: transferId)

        if state == "cancelled" || state == "expired" || state == "failed" {
            if persistedTransfers[transferId] != nil || activeTasks[transferId] != nil {
                activeTasks[transferId]?.cancel()
                activeTasks.removeValue(forKey: transferId)
                processingUploadIDs.remove(transferId)
                processingDownloadIDs.remove(transferId)
                remoteUploadedSegments.removeValue(forKey: transferId)
                let dir = persistedTransfers[transferId]?.direction ?? (senderDeviceId == credentials.deviceId ? "send" : "receive")
                persistedTransfers.removeValue(forKey: transferId)
                savePersistedState()
                cleanupLocalStaging(for: transferId)
                if state == "cancelled" {
                    ClipSyncServer.shared.handleRemoteTransferCancellation(transferId)
                } else {
                    let msg = (data["errorMessage"] as? String) ?? "Cloud transfer \(state)."
                    ClipSyncServer.shared.failCloudTransferUI(transferId: transferId, direction: dir, message: msg)
                }
            }
            return
        }

        if state == "completed" {
            remoteUploadedSegments.removeValue(forKey: transferId)
            remoteTransferState.removeValue(forKey: transferId)
            if senderDeviceId == credentials.deviceId, persistedTransfers[transferId] != nil {
                let name = persistedTransfers[transferId]?.fileName ?? "File"
                completeSenderTransferLocally(transferId: transferId, fileName: name)
            }
            return
        }

        // Case 1: Mac is RECEIVER and sender requested our exact durable byte offset.
        let isMacReceiver = receiverDeviceId == credentials.deviceId ||
            (receiverDeviceId.isEmpty && !senderDeviceId.isEmpty && senderDeviceId != credentials.deviceId)
        if isMacReceiver && state == "awaiting_offset" {
            handleRemoteOffsetConfirmationRequest(
                transferId: transferId,
                totalFileSize: totalFileSize,
                credentials: credentials
            )
            return
        }

        // Respect local user pause — do not auto-resume until user clicks Resume.
        if persistedTransfers[transferId]?.state == "user_paused" ||
            ClipSyncServer.shared.isOutboundTransferUserPaused(transferId) ||
            ClipSyncServer.shared.isInboundTransferUserPaused(transferId) {
            return
        }

        // Case 2: Mac is SENDER and receiver requested continuation (or sender is resuming upload).
        if senderDeviceId == credentials.deviceId &&
            (state == "requested_by_receiver" || state == "uploading") &&
            (data["offsetConfirmedByReceiver"] as? Bool == true || data["freshOfflineTransfer"] as? Bool == true) {
            let confirmedOffset = (data["acknowledgedOffset"] as? NSNumber)?.int64Value ?? 0
            var prefixSha: String? = nil
            if let rxMap = data["receiverCheckpointMeta"] as? [String: Any],
               let encRx = rxMap["encryptedReceiverMeta"] as? String,
               let decodedRx = try? CloudTransferCrypto.decryptReceiverCheckpointMeta(
                   encRx,
                   pairingSecretHex: credentials.secretHex,
                   transferId: transferId
               ) {
                prefixSha = decodedRx.prefixSha256
            }
            let isFresh = (data["freshOfflineTransfer"] as? Bool) == true
            triggerSenderUploadIfLocalSourceExists(
                transferId: transferId,
                acknowledgedOffset: confirmedOffset,
                expectedPrefixSha256: prefixSha,
                freshOfflineTransfer: isFresh,
                credentials: credentials
            )
            return
        }

        // Case 3: Mac is RECEIVER — strictly sequential: download ONLY after sender upload
        // is verified and committed (`ready_for_download`).
        if isMacReceiver && state == "ready_for_download" {
            triggerReceiverDownload(
                transferId: transferId,
                totalFileSize: totalFileSize,
                uploadMode: uploadMode,
                totalSegments: totalSegments,
                credentials: credentials
            )
        }
    }

    private func handleRemoteOffsetConfirmationRequest(
        transferId: String,
        totalFileSize: Int64,
        credentials: (pairingId: String, deviceId: String, secretHex: String)
    ) {
        guard totalFileSize > 0, activeTasks[transferId] == nil else { return }

        activeTasks[transferId] = Task { [weak self] in
            guard let self else { return }
            defer { self.activeTasks.removeValue(forKey: transferId) }
            do {
                let checkpoint = try await ClipSyncServer.shared.captureDurableReceiveCheckpoint(
                    for: transferId,
                    expectedTotalSize: totalFileSize
                )
                let rxMeta = CloudReceiverCheckpointMeta(
                    durableOffset: checkpoint.durableOffset,
                    prefixSha256: checkpoint.prefixSha256
                )
                let encRx = try CloudTransferCrypto.encryptReceiverCheckpointMeta(
                    rxMeta,
                    pairingSecretHex: credentials.secretHex,
                    transferId: transferId
                )
                _ = try await CloudTransferAPI.shared.confirmReceiverOffset(
                    pairingId: credentials.pairingId,
                    deviceId: credentials.deviceId,
                    pairingSecretHex: credentials.secretHex,
                    transferId: transferId,
                    totalFileSize: totalFileSize,
                    acknowledgedOffset: checkpoint.durableOffset,
                    encryptedReceiverMeta: encRx
                )
                self.logger.info("Confirmed durable offset \(checkpoint.durableOffset) for transfer \(transferId, privacy: .public)")
            } catch {
                self.logger.error("Failed confirming receiver offset: \(error.localizedDescription, privacy: .public)")
            }
        }
    }

    // MARK: - Sender Upload Pipeline (Single PUT + Multipart with Retry & Restart Recovery)

    private func triggerSenderUploadIfLocalSourceExists(
        transferId: String,
        acknowledgedOffset: Int64,
        expectedPrefixSha256: String?,
        freshOfflineTransfer: Bool,
        credentials: (pairingId: String, deviceId: String, secretHex: String)
    ) {
        guard !processingUploadIDs.contains(transferId) else { return }

        // Hydrate from ClipSyncServer's paused/queued local transfer if receiver triggered Continue!
        if persistedTransfers[transferId] == nil,
           let local = ClipSyncServer.shared.lookupOutboundTransferForCloud(transferId: transferId) {
            let stagedPath = stageReadableSourceCopyIfNeeded(transferId: transferId, originalURL: local.url) ?? local.url.path
            persistedTransfers[transferId] = PersistedCloudTransfer(
                transferId: transferId,
                direction: "send",
                fileName: local.fileName,
                sourceFilePath: stagedPath,
                isFolderArchive: local.isFolderArchive,
                totalFileSize: local.fileSize,
                acknowledgedOffset: acknowledgedOffset,
                freshOfflineTransfer: freshOfflineTransfer,
                saltBase64: nil,
                completedPartETags: [:],
                expectedPrefixSha256: expectedPrefixSha256,
                state: "uploading",
                updatedAt: Date().timeIntervalSince1970
            )
            savePersistedState()
        }

        guard persistedTransfers[transferId]?.sourceFilePath != nil else {
            return
        }

        processingUploadIDs.insert(transferId)
        activeTasks[transferId]?.cancel()
        activeTasks[transferId] = Task { [weak self] in
            guard let self else { return }
            defer {
                self.processingUploadIDs.remove(transferId)
                self.activeTasks.removeValue(forKey: transferId)
            }
            do {
                try await self.performSenderUpload(
                    transferId: transferId,
                    acknowledgedOffset: acknowledgedOffset,
                    expectedPrefixSha256: expectedPrefixSha256,
                    freshOfflineTransfer: freshOfflineTransfer,
                    credentials: credentials
                )
            } catch {
                guard !Task.isCancelled else { return }
                self.logger.error("Sender cloud upload failed: \(error.localizedDescription, privacy: .public)")
                if self.isRecoverableNetworkError(error) {
                    let total = self.persistedTransfers[transferId]?.totalFileSize ?? 0
                    self.markTransferWaitingForReconnect(
                        transferId: transferId,
                        direction: "send",
                        totalFileSize: total
                    )
                } else {
                    ClipSyncServer.shared.failCloudTransferUI(
                        transferId: transferId,
                        direction: "send",
                        message: error.localizedDescription
                    )
                }
            }
        }
    }

    private func performSenderUpload(
        transferId: String,
        acknowledgedOffset: Int64,
        expectedPrefixSha256: String?,
        freshOfflineTransfer: Bool,
        credentials: (pairingId: String, deviceId: String, secretHex: String)
    ) async throws {
        guard var record = persistedTransfers[transferId],
              let sourcePath = record.sourceFilePath else {
            throw CloudCryptoError.fileOpenFailed("Missing local source file for transfer \(transferId)")
        }

        let sourceURL = URL(fileURLWithPath: sourcePath)
        let totalFileSize = record.totalFileSize
        if acknowledgedOffset >= totalFileSize {
            completeSenderTransferLocally(transferId: transferId, fileName: record.fileName)
            return
        }

        ClipSyncServer.shared.beginCloudTransferUI(
            transferId: transferId,
            fileName: record.fileName,
            direction: "send",
            totalBytes: totalFileSize,
            statusNotice: nil
        )

        // Reuse existing salt on retry/restart so multipart part uploads remain idempotent!
        let salt: Data
        if let existingSaltB64 = record.saltBase64,
           let existingSalt = Data(base64Encoded: existingSaltB64),
           existingSalt.count == CloudCryptoConstants.saltSizeBytes,
           record.acknowledgedOffset == acknowledgedOffset {
            salt = existingSalt
        } else {
            salt = CloudTransferCrypto.randomBytes(count: CloudCryptoConstants.saltSizeBytes)
            record.saltBase64 = salt.base64EncodedString()
            record.acknowledgedOffset = acknowledgedOffset
            record.completedPartETags = [:]
            record.expectedPrefixSha256 = expectedPrefixSha256
            persistedTransfers[transferId] = record
            savePersistedState()
        }

        let partsDir = Self.transferStagingDir(for: transferId).appendingPathComponent("parts", isDirectory: true)
        try? FileManager.default.removeItem(at: partsDir)
        try? FileManager.default.createDirectory(at: partsDir, withIntermediateDirectories: true)
        let secretHex = credentials.secretHex
        let fileName = record.fileName
        let isFolderArchive = record.isFolderArchive

        ClipSyncServer.shared.updateCloudTransferProgress(
            transferId: transferId,
            direction: "send",
            bytesTransferred: acknowledgedOffset,
            totalBytes: totalFileSize,
            progress: Double(acknowledgedOffset) / Double(max(1, totalFileSize)),
            speedString: "Preparing…"
        )

        ClipSyncServer.shared.beginFileProcessing(
            fileName: fileName,
            totalBytes: totalFileSize,
            indeterminate: totalFileSize <= 0
        )

        // Single sequential hash pass; segment encryption is pipelined with upload below,
        // and the receiver is notified only after upload completion is verified.
        let plan: CloudStagedEncryptionPlan
        do {
            plan = try await runOffMainActor {
                try CloudTransferCrypto.prepareUploadPlan(
                    sourceURL: sourceURL,
                    fileName: fileName,
                    isFolderArchive: isFolderArchive,
                    transferId: transferId,
                    pairingSecretHex: secretHex,
                    baseOffset: acknowledgedOffset,
                    totalFileSize: totalFileSize,
                    expectedPrefixSha256: expectedPrefixSha256,
                    salt: salt,
                    isCancelled: { ClipSyncServer.shared.isProcessingCancelled() },
                    onProgress: { processed, total in
                        ClipSyncServer.shared.updateFileProcessing(
                            bytesDone: processed,
                            totalBytes: total,
                            indeterminate: false
                        )
                    }
                )
            }
        } catch {
            ClipSyncServer.shared.endFileProcessing()
            throw error
        }
        ClipSyncServer.shared.endFileProcessing()

        try Task.checkCancellation()

        let createResp = try await CloudTransferAPI.shared.createCloudTransfer(
            pairingId: credentials.pairingId,
            deviceId: credentials.deviceId,
            pairingSecretHex: credentials.secretHex,
            transferId: transferId,
            totalFileSize: totalFileSize,
            acknowledgedOffset: acknowledgedOffset,
            freshOfflineTransfer: freshOfflineTransfer,
            encryption: CloudEncryptionPayloadDTO(
                formatVersion: CloudCryptoConstants.formatVersion,
                chunkSize: CloudCryptoConstants.chunkSizeBytes,
                saltBase64: plan.saltBase64,
                encryptedMetaBlob: plan.encryptedMetaBlob
            )
        )

        record.state = "uploading"
        record.waitingForReconnect = false
        persistedTransfers[transferId] = record
        savePersistedState()

        if plan.expectedEncryptedSize != createResp.expectedEncryptedSize {
            throw CloudAPIError.httpError(
                status: 400,
                code: "CLSC1_SIZE_MISMATCH",
                message: "Local CLSC1 size (\(plan.expectedEncryptedSize)) differs from server (\(createResp.expectedEncryptedSize)).",
                details: nil
            )
        }

        // Server picks a uniform segment size per transfer (see pickChunksPerSegment in the backend).
        let chunksPerSegment = max(1, createResp.chunksPerSegment ?? CloudCryptoConstants.chunksPerSegment)

        let uploadStartTime = Date()
        let remainingBytes = plan.remainingBytes
        let totalEncryptedBytes = plan.expectedEncryptedSize

        if createResp.uploadMode == "single" {
            let stagedSingle: CloudStagedPart = try await runOffMainActor {
                var parts: [CloudStagedPart] = []
                try CloudTransferCrypto.encryptTailSegments(
                    sourceURL: sourceURL,
                    transferId: transferId,
                    pairingSecretHex: secretHex,
                    baseOffset: acknowledgedOffset,
                    totalFileSize: totalFileSize,
                    salt: salt,
                    outputDirectory: partsDir,
                    chunksPerSegment: chunksPerSegment,
                    segmented: false,
                    onPartStaged: { parts.append($0) }
                )
                guard let first = parts.first else { throw CloudAPIError.invalidResponse }
                return first
            }
            var currentUrl = createResp.uploadUrl
            try await withRetries(maxAttempts: maxRetryAttempts) { attempt in
                let putUrl: String
                if attempt == 0, let existing = currentUrl {
                    putUrl = existing
                } else {
                    let refreshed = try await CloudTransferAPI.shared.getUploadUrl(
                        pairingId: credentials.pairingId,
                        deviceId: credentials.deviceId,
                        pairingSecretHex: credentials.secretHex,
                        transferId: transferId
                    )
                    putUrl = refreshed.uploadUrl
                    currentUrl = putUrl
                }

                _ = try await CloudTransferAPI.shared.uploadStagedFileToR2(
                    fileURL: URL(fileURLWithPath: stagedSingle.filePath),
                    presignedURLString: putUrl,
                    contentType: "application/octet-stream",
                    onProgress: { sent, _ in
                        let ratio = min(1.0, Double(sent) / Double(max(1, totalEncryptedBytes)))
                        let logicalBytes = acknowledgedOffset + Int64(Double(remainingBytes) * ratio)
                        let overallProgress = Double(logicalBytes) / Double(max(1, totalFileSize))
                        let elapsed = max(0.25, Date().timeIntervalSince(uploadStartTime))
                        let mbps = Double(sent) / elapsed / 1_048_576.0
                        Task { @MainActor in
                            ClipSyncServer.shared.updateCloudTransferProgress(
                                transferId: transferId,
                                direction: "send",
                                bytesTransferred: logicalBytes,
                                totalBytes: totalFileSize,
                                progress: overallProgress,
                                speedString: String(format: "%.1f MB/s · Internet", mbps)
                            )
                        }
                    }
                )
            }

            _ = try await CloudTransferAPI.shared.completeCloudUpload(
                pairingId: credentials.pairingId,
                deviceId: credentials.deviceId,
                pairingSecretHex: credentials.secretHex,
                transferId: transferId,
                parts: nil
            )
        } else if createResp.uploadMode == "segmented" {
            let totalSegs = createResp.totalSegments ?? createResp.totalParts
            let computedSegs = (plan.totalChunks + chunksPerSegment - 1) / chunksPerSegment
            guard computedSegs == totalSegs else {
                throw CloudAPIError.httpError(
                    status: 400,
                    code: "CLSC1_SEGMENT_MISMATCH",
                    message: "Local segment count (\(computedSegs)) differs from server (\(totalSegs)).",
                    details: nil
                )
            }

            var urlBySeg: [Int: String] = [:]
            for dto in (createResp.partUrls ?? []) {
                urlBySeg[dto.partNumber] = dto.url
            }

            let skipSegments = Set((persistedTransfers[transferId]?.completedPartETags ?? [:]).keys)
            var bytesUploadedPriorSegs: Int64 = 0
            for n in skipSegments {
                bytesUploadedPriorSegs += CloudTransferCrypto.expectedSegmentEncryptedSize(
                    remainingBytes: remainingBytes,
                    segmentNumber: n,
                    totalSegments: totalSegs,
                    chunksPerSegment: chunksPerSegment
                )
            }

            // Producer (background thread): encrypt segment N+1.. ahead.
            // Upload sequentially without per-segment /v1/markSegmentUploaded Cloud Run round-trips.
            let gate = SegmentStagingGate(slots: 4)
            let (stagedStream, stagedCont) = AsyncThrowingStream<CloudStagedPart, Error>.makeStream()
            let producer = Task {
                do {
                    try await self.runOffMainActor {
                        try CloudTransferCrypto.encryptTailSegments(
                            sourceURL: sourceURL,
                            transferId: transferId,
                            pairingSecretHex: secretHex,
                            baseOffset: acknowledgedOffset,
                            totalFileSize: totalFileSize,
                            salt: salt,
                            outputDirectory: partsDir,
                            chunksPerSegment: chunksPerSegment,
                            segmented: true,
                            skipPartNumbers: skipSegments,
                            checkCancelled: { try gate.throwIfCancelled() },
                            onPartStaged: { part in
                                stagedCont.yield(part)
                                try gate.acquire()
                            }
                        )
                    }
                    stagedCont.finish()
                } catch {
                    stagedCont.finish(throwing: error)
                }
            }

            do {
                try await withTaskCancellationHandler {
                    for try await seg in stagedStream {
                        try Task.checkCancellation()

                        let segStartPrior = bytesUploadedPriorSegs
                        try await withRetries(maxAttempts: maxRetryAttempts) { attempt in
                            let segUrl: String
                            if attempt == 0, let cached = urlBySeg[seg.partNumber] {
                                segUrl = cached
                            } else {
                                let done = self.persistedTransfers[transferId]?.completedPartETags ?? [:]
                                let batch = Array(
                                    (seg.partNumber...totalSegs).filter { done[$0] == nil }.prefix(25)
                                )
                                let refreshed = try await CloudTransferAPI.shared.getSegmentUploadUrls(
                                    pairingId: credentials.pairingId,
                                    deviceId: credentials.deviceId,
                                    pairingSecretHex: credentials.secretHex,
                                    transferId: transferId,
                                    segmentNumbers: batch
                                )
                                for dto in refreshed.partUrls {
                                    urlBySeg[dto.partNumber] = dto.url
                                }
                                guard let freshUrl = urlBySeg[seg.partNumber] else {
                                    throw CloudAPIError.invalidResponse
                                }
                                segUrl = freshUrl
                            }

                            _ = try await CloudTransferAPI.shared.uploadStagedFileToR2(
                                fileURL: URL(fileURLWithPath: seg.filePath),
                                presignedURLString: segUrl,
                                contentType: nil,
                                onProgress: { sent, _ in
                                    let uploadedNow = segStartPrior + sent
                                    let ratio = min(1.0, Double(uploadedNow) / Double(max(1, totalEncryptedBytes)))
                                    let logicalBytes = acknowledgedOffset + Int64(Double(remainingBytes) * ratio)
                                    let overallProgress = Double(logicalBytes) / Double(max(1, totalFileSize))
                                    let sessionSent = max(0, uploadedNow - skipSegments.reduce(Int64(0)) { acc, n in
                                        acc + CloudTransferCrypto.expectedSegmentEncryptedSize(
                                            remainingBytes: remainingBytes,
                                            segmentNumber: n,
                                            totalSegments: totalSegs,
                                            chunksPerSegment: chunksPerSegment
                                        )
                                    })
                                    let elapsed = max(0.5, Date().timeIntervalSince(uploadStartTime))
                                    let mbps = Double(sessionSent) / elapsed / 1_048_576.0
                                    Task { @MainActor in
                                        ClipSyncServer.shared.updateCloudTransferProgress(
                                            transferId: transferId,
                                            direction: "send",
                                            bytesTransferred: logicalBytes,
                                            totalBytes: totalFileSize,
                                            progress: overallProgress,
                                            speedString: String(format: "%.1f MB/s · Internet", mbps)
                                        )
                                    }
                                }
                            )
                        }

                        bytesUploadedPriorSegs += seg.byteSize
                        self.persistedTransfers[transferId]?.completedPartETags[seg.partNumber] = "ok"
                        self.persistedTransfers[transferId]?.state = "uploading"
                        self.persistedTransfers[transferId]?.updatedAt = Date().timeIntervalSince1970
                        self.savePersistedState()
                        try? FileManager.default.removeItem(atPath: seg.filePath)
                        gate.release()
                    }
                } onCancel: {
                    gate.cancel()
                }
            } catch {
                gate.cancel()
                producer.cancel()
                throw error
            }
            producer.cancel()
            await producer.value

            _ = try await withRetries(maxAttempts: maxRetryAttempts) { _ in
                try await CloudTransferAPI.shared.completeCloudUpload(
                    pairingId: credentials.pairingId,
                    deviceId: credentials.deviceId,
                    pairingSecretHex: credentials.secretHex,
                    transferId: transferId,
                    parts: nil
                )
            }
        } else {
            // Legacy multipart mode: stage everything, then reslice to the server's part size.
            let stagedAll: [CloudStagedPart] = try await runOffMainActor {
                var parts: [CloudStagedPart] = []
                try CloudTransferCrypto.encryptTailSegments(
                    sourceURL: sourceURL,
                    transferId: transferId,
                    pairingSecretHex: secretHex,
                    baseOffset: acknowledgedOffset,
                    totalFileSize: totalFileSize,
                    salt: salt,
                    outputDirectory: partsDir,
                    chunksPerSegment: CloudCryptoConstants.chunksPerSegment,
                    segmented: plan.totalChunks > CloudCryptoConstants.chunksPerSegment,
                    onPartStaged: { parts.append($0) }
                )
                return parts
            }
            let uploadParts = try CloudTransferCrypto.reconcileStagedPartsForUploadMode(
                stagedParts: stagedAll,
                uploadMode: createResp.uploadMode,
                expectedEncryptedSize: createResp.expectedEncryptedSize,
                expectedTotalParts: createResp.totalParts,
                partSizeBytes: Int64(createResp.partSizeBytes),
                outputDirectory: partsDir
            )

            // Multipart upload: independently retry each ~8 MiB part and persist ETags.
            var urlByPart: [Int: String] = [:]
            for dto in (createResp.partUrls ?? []) {
                urlByPart[dto.partNumber] = dto.url
            }

            var completedETags = persistedTransfers[transferId]?.completedPartETags ?? [:]
            var bytesUploadedPriorParts: Int64 = 0
            for part in uploadParts where completedETags[part.partNumber] != nil {
                bytesUploadedPriorParts += part.byteSize
            }

            for part in uploadParts {
                try Task.checkCancellation()
                if completedETags[part.partNumber] != nil {
                    continue
                }

                let partStartPrior = bytesUploadedPriorParts
                let eTag = try await withRetries(maxAttempts: maxRetryAttempts) { attempt -> String in
                    let partUrl: String
                    if attempt == 0, let cached = urlByPart[part.partNumber] {
                        partUrl = cached
                    } else {
                        let remainingNums = uploadParts
                            .map(\.partNumber)
                            .filter { $0 >= part.partNumber && completedETags[$0] == nil }
                        let batch = Array(remainingNums.prefix(25))
                        let refreshed = try await CloudTransferAPI.shared.getUploadPartUrls(
                            pairingId: credentials.pairingId,
                            deviceId: credentials.deviceId,
                            pairingSecretHex: credentials.secretHex,
                            transferId: transferId,
                            partNumbers: batch
                        )
                        for dto in refreshed.partUrls {
                            urlByPart[dto.partNumber] = dto.url
                        }
                        guard let freshUrl = urlByPart[part.partNumber] else {
                            throw CloudAPIError.invalidResponse
                        }
                        partUrl = freshUrl
                    }

                    let tag = try await CloudTransferAPI.shared.uploadStagedFileToR2(
                        fileURL: URL(fileURLWithPath: part.filePath),
                        presignedURLString: partUrl,
                        contentType: nil,
                        onProgress: { sent, _ in
                            let uploadedNow = partStartPrior + sent
                            let ratio = min(1.0, Double(uploadedNow) / Double(max(1, totalEncryptedBytes)))
                            let logicalBytes = acknowledgedOffset + Int64(Double(remainingBytes) * ratio)
                            let overallProgress = Double(logicalBytes) / Double(max(1, totalFileSize))
                            let elapsed = max(0.25, Date().timeIntervalSince(uploadStartTime))
                            let mbps = Double(uploadedNow) / elapsed / 1_048_576.0
                            Task { @MainActor in
                                ClipSyncServer.shared.updateCloudTransferProgress(
                                    transferId: transferId,
                                    direction: "send",
                                    bytesTransferred: logicalBytes,
                                    totalBytes: totalFileSize,
                                    progress: overallProgress,
                                    speedString: String(format: "%.1f MB/s · Internet", mbps)
                                )
                            }
                        }
                    )
                    guard !tag.isEmpty else {
                        throw CloudAPIError.missingETag
                    }
                    return tag
                }

                completedETags[part.partNumber] = eTag
                bytesUploadedPriorParts += part.byteSize
                persistedTransfers[transferId]?.completedPartETags = completedETags
                persistedTransfers[transferId]?.updatedAt = Date().timeIntervalSince1970
                savePersistedState()
            }

            let sortedParts = completedETags
                .map { CloudCompletedPartDTO(partNumber: $0.key, eTag: $0.value) }
                .sorted { $0.partNumber < $1.partNumber }

            _ = try await CloudTransferAPI.shared.completeCloudUpload(
                pairingId: credentials.pairingId,
                deviceId: credentials.deviceId,
                pairingSecretHex: credentials.secretHex,
                transferId: transferId,
                parts: sortedParts
            )
        }

        // Upload succeeded and receiver has been notified via Firestore + FCM.
        // Remove persisted sender record so a later "completed" snapshot doesn't fire a duplicate completion.
        persistedTransfers.removeValue(forKey: transferId)
        savePersistedState()
        cleanupLocalStaging(for: transferId)
        MacSettingsStore.shared.refreshQuota()
        ClipSyncServer.shared.finishCloudUploadDelivered(transferId: transferId, fileName: fileName)
    }

    private func completeSenderTransferLocally(transferId: String, fileName: String) {
        activeTasks[transferId]?.cancel()
        activeTasks.removeValue(forKey: transferId)
        processingUploadIDs.remove(transferId)
        persistedTransfers.removeValue(forKey: transferId)
        savePersistedState()
        cleanupLocalStaging(for: transferId)
        MacSettingsStore.shared.refreshQuota()
        ClipSyncServer.shared.finishCloudUploadDelivered(transferId: transferId, fileName: fileName)
    }

    // MARK: - Receiver Download, Decrypt, Append & Receipt ACK Pipeline

    private func triggerReceiverDownload(
        transferId: String,
        totalFileSize: Int64,
        uploadMode: String = "single",
        totalSegments: Int = 1,
        credentials: (pairingId: String, deviceId: String, secretHex: String)
    ) {
        guard !processingDownloadIDs.contains(transferId) else { return }
        if ClipSyncServer.shared.isTransferCancelled(transferId) { return }

        if persistedTransfers[transferId] == nil {
            persistedTransfers[transferId] = PersistedCloudTransfer(
                transferId: transferId,
                direction: "receive",
                fileName: "Incoming File",
                sourceFilePath: nil,
                isFolderArchive: false,
                totalFileSize: totalFileSize,
                acknowledgedOffset: nil,
                freshOfflineTransfer: false,
                saltBase64: nil,
                completedPartETags: [:],
                expectedPrefixSha256: nil,
                state: uploadMode == "segmented" ? "streaming" : "ready_for_download",
                updatedAt: Date().timeIntervalSince1970,
                completedDownloadSegments: 0,
                waitingForReconnect: false
            )
            savePersistedState()
        } else {
            persistedTransfers[transferId]?.waitingForReconnect = false
            savePersistedState()
        }

        processingDownloadIDs.insert(transferId)
        activeTasks[transferId]?.cancel()
        activeTasks[transferId] = Task { [weak self] in
            guard let self else { return }
            defer {
                self.processingDownloadIDs.remove(transferId)
                self.activeTasks.removeValue(forKey: transferId)
            }
            do {
                if uploadMode == "segmented" {
                    try await self.performSegmentedReceiverDownload(
                        transferId: transferId,
                        initialTotalSegments: max(1, totalSegments),
                        credentials: credentials
                    )
                    return
                }

                let grant = try await CloudTransferAPI.shared.getDownloadUrl(
                    pairingId: credentials.pairingId,
                    deviceId: credentials.deviceId,
                    pairingSecretHex: credentials.secretHex,
                    transferId: transferId
                )

                guard let salt = Data(base64Encoded: grant.encryption.saltBase64) else {
                    throw CloudCryptoError.invalidSaltLength
                }

                let metadata = try CloudTransferCrypto.decryptMetadata(
                    grant.encryption.encryptedMetaBlob,
                    pairingSecretHex: credentials.secretHex,
                    salt: salt,
                    transferId: transferId
                )

                self.persistedTransfers[transferId]?.fileName = metadata.fileName
                self.persistedTransfers[transferId]?.totalFileSize = grant.totalFileSize
                self.persistedTransfers[transferId]?.acknowledgedOffset = grant.acknowledgedOffset
                self.savePersistedState()

                ClipSyncServer.shared.beginCloudTransferUI(
                    transferId: transferId,
                    fileName: metadata.fileName,
                    direction: "receive",
                    totalBytes: grant.totalFileSize,
                    statusNotice: nil
                )

                let stagingDir = Self.transferStagingDir(for: transferId)
                try FileManager.default.createDirectory(at: stagingDir, withIntermediateDirectories: true)
                let encryptedTailURL = stagingDir.appendingPathComponent("download.clsc1")

                let downloadStart = Date()
                let baseOffset = grant.acknowledgedOffset
                let remainingBytes = grant.remainingBytes
                let expectedEncryptedSize = grant.expectedEncryptedSize
                var activeDownloadURL = grant.downloadUrl

                try await withRetries(maxAttempts: maxRetryAttempts) { attempt in
                    let urlToUse: String
                    if attempt == 0 {
                        urlToUse = activeDownloadURL
                    } else {
                        let refreshed = try await CloudTransferAPI.shared.getDownloadUrl(
                            pairingId: credentials.pairingId,
                            deviceId: credentials.deviceId,
                            pairingSecretHex: credentials.secretHex,
                            transferId: transferId
                        )
                        urlToUse = refreshed.downloadUrl
                        activeDownloadURL = urlToUse
                    }

                    try await CloudTransferAPI.shared.downloadFromR2WithRangeResume(
                        presignedURLString: urlToUse,
                        destinationURL: encryptedTailURL,
                        expectedSize: expectedEncryptedSize,
                        onBytesWritten: { written in
                            let ratio = min(1.0, Double(written) / Double(max(1, expectedEncryptedSize)))
                            let logicalBytes = baseOffset + Int64(Double(remainingBytes) * ratio)
                            let overall = Double(logicalBytes) / Double(max(1, grant.totalFileSize))
                            let elapsed = max(0.25, Date().timeIntervalSince(downloadStart))
                            let mbps = Double(written) / elapsed / 1_048_576.0
                            Task { @MainActor in
                                ClipSyncServer.shared.updateCloudTransferProgress(
                                    transferId: transferId,
                                    direction: "receive",
                                    bytesTransferred: logicalBytes,
                                    totalBytes: grant.totalFileSize,
                                    progress: overall,
                                    speedString: String(format: "%.1f MB/s · Internet", mbps)
                                )
                            }
                        }
                    )
                }

                try Task.checkCancellation()

                // Reconcile the existing local `.part` file to exact `baseOffset` before appending.
                let partURL = try await ClipSyncServer.shared.prepareLocalPartFileForCloudAppend(
                    transferId: transferId,
                    expectedBaseOffset: baseOffset
                )

                ClipSyncServer.shared.updateCloudTransferProgress(
                    transferId: transferId,
                    direction: "receive",
                    bytesTransferred: grant.totalFileSize,
                    totalBytes: grant.totalFileSize,
                    progress: 0.99,
                    speedString: "Verifying integrity…"
                )

                let secretHex = credentials.secretHex
                do {
                    try await runOffMainActor {
                        try CloudTransferCrypto.decryptAndAppendTail(
                            encryptedFileURL: encryptedTailURL,
                            destinationPartURL: partURL,
                            transferId: transferId,
                            pairingSecretHex: secretHex,
                            salt: salt,
                            baseOffset: baseOffset,
                            remainingBytes: remainingBytes,
                            totalFileSize: grant.totalFileSize,
                            metadata: metadata
                        )
                    }
                } catch {
                    // Delete corrupt staged download so retry re-downloads instead of hitting size==expectedSize.
                    try? FileManager.default.removeItem(at: encryptedTailURL)
                    throw error
                }

                // Commit the reconstructed file to Downloads & update ClipSync history/notifications.
                let committedURL = try ClipSyncServer.shared.commitCloudReceivedFile(
                    transferId: transferId,
                    partURL: partURL,
                    fileName: metadata.fileName,
                    totalFileSize: grant.totalFileSize
                )

                // Acknowledge receipt so backend deletes R2 object and marks transfer completed.
                _ = try await withRetries(maxAttempts: maxRetryAttempts) { _ in
                    try await CloudTransferAPI.shared.acknowledgeCloudReceipt(
                        pairingId: credentials.pairingId,
                        deviceId: credentials.deviceId,
                        pairingSecretHex: credentials.secretHex,
                        transferId: transferId
                    )
                }

                self.persistedTransfers.removeValue(forKey: transferId)
                self.savePersistedState()
                self.cleanupLocalStaging(for: transferId)
                ClipSyncServer.shared.finishCloudReceiveCompleted(
                    transferId: transferId,
                    fileName: metadata.fileName,
                    totalBytes: grant.totalFileSize,
                    committedURL: committedURL
                )
            } catch {
                guard !Task.isCancelled else { return }
                self.logger.error("Receiver cloud download failed: \(error.localizedDescription, privacy: .public)")
                if self.isRecoverableNetworkError(error) {
                    let knownTotal = self.persistedTransfers[transferId]?.totalFileSize ?? totalFileSize
                    self.markTransferWaitingForReconnect(
                        transferId: transferId,
                        direction: "receive",
                        totalFileSize: knownTotal
                    )
                } else {
                    ClipSyncServer.shared.failCloudTransferUI(
                        transferId: transferId,
                        direction: "receive",
                        message: error.localizedDescription
                    )
                }
            }
        }
    }

    private func performSegmentedReceiverDownload(
        transferId: String,
        initialTotalSegments: Int,
        credentials: (pairingId: String, deviceId: String, secretHex: String)
    ) async throws {
        var completedSegs = persistedTransfers[transferId]?.completedDownloadSegments ?? 0
        let firstNeeded = max(1, completedSegs + 1)

        let initialBatchEnd = initialTotalSegments > 0
            ? min(initialTotalSegments, firstNeeded + 24)
            : firstNeeded
        let initialGrant = try await withRetries(maxAttempts: maxRetryAttempts) { _ in
            try await CloudTransferAPI.shared.getSegmentDownloadUrls(
                pairingId: credentials.pairingId,
                deviceId: credentials.deviceId,
                pairingSecretHex: credentials.secretHex,
                transferId: transferId,
                segmentNumbers: Array(firstNeeded...initialBatchEnd)
            )
        }

        let totalSegments = max(initialGrant.totalSegments, initialTotalSegments)
        let chunksPerSegment = max(1, initialGrant.chunksPerSegment)
        let baseOffset = initialGrant.acknowledgedOffset
        let remainingBytes = initialGrant.remainingBytes
        let totalFileSize = initialGrant.totalFileSize

        guard let salt = Data(base64Encoded: initialGrant.encryption.saltBase64) else {
            throw CloudCryptoError.invalidSaltLength
        }
        let metadata = try CloudTransferCrypto.decryptMetadata(
            initialGrant.encryption.encryptedMetaBlob,
            pairingSecretHex: credentials.secretHex,
            salt: salt,
            transferId: transferId
        )

        persistedTransfers[transferId]?.fileName = metadata.fileName
        persistedTransfers[transferId]?.totalFileSize = totalFileSize
        persistedTransfers[transferId]?.acknowledgedOffset = baseOffset
        savePersistedState()

        ClipSyncServer.shared.beginCloudTransferUI(
            transferId: transferId,
            fileName: metadata.fileName,
            direction: "receive",
            totalBytes: totalFileSize,
            statusNotice: nil
        )

        // Prepare `.part` file without truncating already-decrypted segments on reconnect resume.
        let partURL: URL
        let resumedByteOffset = min(
            totalFileSize,
            baseOffset + Int64(completedSegs * chunksPerSegment) * Int64(CloudCryptoConstants.chunkSizeBytes)
        )
        if completedSegs > 0 {
            let candidate = try? await ClipSyncServer.shared.prepareLocalPartFileForCloudAppend(
                transferId: transferId,
                expectedBaseOffset: resumedByteOffset
            )
            if let candidate {
                partURL = candidate
            } else {
                completedSegs = 0
                persistedTransfers[transferId]?.completedDownloadSegments = 0
                savePersistedState()
                partURL = try await ClipSyncServer.shared.prepareLocalPartFileForCloudAppend(
                    transferId: transferId,
                    expectedBaseOffset: baseOffset
                )
            }
        } else {
            partURL = try await ClipSyncServer.shared.prepareLocalPartFileForCloudAppend(
                transferId: transferId,
                expectedBaseOffset: baseOffset
            )
        }

        let stagingDir = Self.transferStagingDir(for: transferId)
        try FileManager.default.createDirectory(at: stagingDir, withIntermediateDirectories: true)

        var urlCache: [Int: CloudSegmentDownloadURLDTO] = [:]
        for dto in initialGrant.segmentUrls {
            urlCache[dto.segmentNumber] = dto
        }
        if initialGrant.uploadedSegments > (remoteUploadedSegments[transferId] ?? 0) {
            remoteUploadedSegments[transferId] = initialGrant.uploadedSegments
        }

        let downloadStart = Date()
        var sessionBytesDownloaded: Int64 = 0
        var logicalCommittedBytes = min(
            totalFileSize,
            baseOffset + Int64(completedSegs * chunksPerSegment) * Int64(CloudCryptoConstants.chunkSizeBytes)
        )

        let secretHex = credentials.secretHex

        for segNum in (completedSegs + 1)...totalSegments {
            try Task.checkCancellation()

            let segFileURL = stagingDir.appendingPathComponent("dl_seg_\(segNum).clsc1")
            let segBaseLogical = logicalCommittedBytes
            let segStartSessionBytes = sessionBytesDownloaded
            let segMaxPlaintext = min(
                Int64(chunksPerSegment) * Int64(CloudCryptoConstants.chunkSizeBytes),
                totalFileSize - segBaseLogical
            )

            try await withRetries(maxAttempts: maxRetryAttempts) { attempt in
                let dto: CloudSegmentDownloadURLDTO
                if attempt == 0, let cached = urlCache[segNum] {
                    dto = cached
                } else {
                    let batchEnd = min(totalSegments, segNum + 24)
                    let requested = Array(segNum...batchEnd)
                    let refreshed = try await CloudTransferAPI.shared.getSegmentDownloadUrls(
                        pairingId: credentials.pairingId,
                        deviceId: credentials.deviceId,
                        pairingSecretHex: credentials.secretHex,
                        transferId: transferId,
                        segmentNumbers: requested
                    )
                    for item in refreshed.segmentUrls {
                        urlCache[item.segmentNumber] = item
                    }
                    if refreshed.uploadedSegments > (self.remoteUploadedSegments[transferId] ?? 0) {
                        self.remoteUploadedSegments[transferId] = refreshed.uploadedSegments
                    }
                    guard let fresh = urlCache[segNum] else {
                        throw CloudAPIError.invalidResponse
                    }
                    dto = fresh
                }

                try await CloudTransferAPI.shared.downloadFromR2WithRangeResume(
                    presignedURLString: dto.url,
                    destinationURL: segFileURL,
                    expectedSize: dto.expectedSize,
                    onBytesWritten: { written in
                        let ratio = min(1.0, Double(written) / Double(max(1, dto.expectedSize)))
                        let logicalNow = min(totalFileSize, segBaseLogical + Int64(Double(segMaxPlaintext) * ratio))
                        let overall = Double(logicalNow) / Double(max(1, totalFileSize))
                        let totalNetBytes = segStartSessionBytes + written
                        let elapsed = max(0.25, Date().timeIntervalSince(downloadStart))
                        let mbps = Double(totalNetBytes) / elapsed / 1_048_576.0
                        Task { @MainActor in
                            ClipSyncServer.shared.updateCloudTransferProgress(
                                transferId: transferId,
                                direction: "receive",
                                bytesTransferred: logicalNow,
                                totalBytes: totalFileSize,
                                progress: overall,
                                speedString: String(format: "%.1f MB/s · Internet", mbps)
                            )
                        }
                    }
                )

                sessionBytesDownloaded = segStartSessionBytes + dto.expectedSize
            }

            try Task.checkCancellation()

            // Decrypt this segment into the destination `.part` file. fsync only every ~32 MiB (and on
            // the last segment): GCM tags + the final SHA-256 protect integrity, and the durable resume
            // marker below only advances after a sync, so a crash re-downloads at most a few segments.
            let syncEverySegs = max(1, (32 * 1024 * 1024) / (chunksPerSegment * CloudCryptoConstants.chunkSizeBytes))
            let syncNow = (segNum == totalSegments) || (segNum % syncEverySegs == 0)
            let newEndOffset: Int64
            do {
                newEndOffset = try await runOffMainActor {
                    try CloudTransferCrypto.decryptAndAppendSegment(
                        encryptedSegmentURL: segFileURL,
                        destinationPartURL: partURL,
                        transferId: transferId,
                        pairingSecretHex: secretHex,
                        salt: salt,
                        baseOffset: baseOffset,
                        remainingBytes: remainingBytes,
                        totalFileSize: totalFileSize,
                        segmentNumber: segNum,
                        chunksPerSegment: chunksPerSegment,
                        syncToDisk: syncNow
                    )
                }
            } catch {
                // Delete corrupt staged segment so retry re-downloads instead of hitting size==expectedSize.
                try? FileManager.default.removeItem(at: segFileURL)
                throw error
            }

            try? FileManager.default.removeItem(at: segFileURL)
            logicalCommittedBytes = newEndOffset
            completedSegs = segNum
            if syncNow {
                persistedTransfers[transferId]?.completedDownloadSegments = completedSegs
                persistedTransfers[transferId]?.updatedAt = Date().timeIntervalSince1970
                savePersistedState()
            }
        }

        ClipSyncServer.shared.updateCloudTransferProgress(
            transferId: transferId,
            direction: "receive",
            bytesTransferred: totalFileSize,
            totalBytes: totalFileSize,
            progress: 0.99,
            speedString: "Verifying integrity…"
        )

        try await runOffMainActor {
            try CloudTransferCrypto.verifyReconstructedFileIntegrity(
                partURL: partURL,
                baseOffset: baseOffset,
                remainingBytes: remainingBytes,
                totalFileSize: totalFileSize,
                metadata: metadata
            )
        }

        let committedURL = try ClipSyncServer.shared.commitCloudReceivedFile(
            transferId: transferId,
            partURL: partURL,
            fileName: metadata.fileName,
            totalFileSize: totalFileSize
        )

        _ = try await withRetries(maxAttempts: maxRetryAttempts) { _ in
            try await CloudTransferAPI.shared.acknowledgeCloudReceipt(
                pairingId: credentials.pairingId,
                deviceId: credentials.deviceId,
                pairingSecretHex: credentials.secretHex,
                transferId: transferId
            )
        }

        remoteUploadedSegments.removeValue(forKey: transferId)
        remoteTransferState.removeValue(forKey: transferId)
        persistedTransfers.removeValue(forKey: transferId)
        savePersistedState()
        cleanupLocalStaging(for: transferId)
        ClipSyncServer.shared.finishCloudReceiveCompleted(
            transferId: transferId,
            fileName: metadata.fileName,
            totalBytes: totalFileSize,
            committedURL: committedURL
        )
    }

    private func notifySegmentWaiters(for transferId: String) {
        guard let waiters = segmentWaiters.removeValue(forKey: transferId) else { return }
        for waiter in waiters {
            waiter.resume()
        }
    }

    private func waitForSegmentAvailable(transferId: String, segmentNumber: Int) async throws {
        while true {
            try Task.checkCancellation()
            let state = remoteTransferState[transferId] ?? ""
            if state == "cancelled" || state == "expired" || state == "failed" {
                throw CloudAPIError.httpError(
                    status: 409,
                    code: "TRANSFER_\(state.uppercased())",
                    message: "Cloud transfer was \(state).",
                    details: nil
                )
            }
            if state == "ready_for_download" || (remoteUploadedSegments[transferId] ?? 0) >= segmentNumber {
                return
            }

            // Wait for Firestore snapshot signal OR a 4-second periodic fallback poll.
            await withTaskGroup(of: Void.self) { group in
                group.addTask { @MainActor [weak self] in
                    await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                        guard let self else {
                            cont.resume()
                            return
                        }
                        let st = self.remoteTransferState[transferId] ?? ""
                        if st == "ready_for_download" || st == "cancelled" || st == "expired" || st == "failed" ||
                            (self.remoteUploadedSegments[transferId] ?? 0) >= segmentNumber {
                            cont.resume()
                            return
                        }
                        self.segmentWaiters[transferId, default: []].append(cont)
                    }
                }
                group.addTask {
                    try? await Task.sleep(nanoseconds: 4_000_000_000)
                }
                _ = await group.next()
                group.cancelAll()
                self.notifySegmentWaiters(for: transferId)
            }

            // If still waiting after timeout, explicitly poll Firestore once in case a listener event lagged.
            if (remoteUploadedSegments[transferId] ?? 0) < segmentNumber &&
                remoteTransferState[transferId] != "ready_for_download" {
                if let snap = try? await FirebaseManager.shared.db
                    .collection("cloudTransfers")
                    .document(transferId)
                    .getDocument(),
                   let data = snap.data() {
                    if let remoteState = data["state"] as? String {
                        remoteTransferState[transferId] = remoteState
                    }
                    if let segs = (data["uploadedSegments"] as? NSNumber)?.intValue,
                       segs > (remoteUploadedSegments[transferId] ?? 0) {
                        remoteUploadedSegments[transferId] = segs
                    }
                }
            }
        }
    }

    private func markTransferWaitingForReconnect(
        transferId: String,
        direction: String,
        totalFileSize: Int64
    ) {
        startInternetMonitorIfNeeded()
        if var rec = persistedTransfers[transferId] {
            rec.waitingForReconnect = true
            rec.updatedAt = Date().timeIntervalSince1970
            persistedTransfers[transferId] = rec
            savePersistedState()
        }
        let progress = direction == "send"
            ? ClipSyncServer.shared.sendFileProgress
            : ClipSyncServer.shared.transferProgress
        DispatchQueue.main.asyncAfter(deadline: .now() + 15) { [weak self] in
            guard let self, self.isInternetAvailable,
                  self.persistedTransfers[transferId]?.waitingForReconnect == true else { return }
            self.resumeWaitingCloudTransfers()
        }
        if !MacSettingsStore.isAnyAutomaticCloudEnabled &&
            !ClipSyncServer.shared.isTransferAccepted(transferId) &&
            !ClipSyncServer.shared.isOutboundTransferUserPaused(transferId) &&
            !ClipSyncServer.shared.isInboundTransferUserPaused(transferId) {
            ClipSyncServer.shared.failCloudTransferUI(
                transferId: transferId,
                direction: direction,
                message: "Internet disconnected during cloud transfer."
            )
            return
        }
        let approxBytes = Int64(Double(max(0, totalFileSize)) * progress)
        ClipSyncServer.shared.updateCloudTransferProgress(
            transferId: transferId,
            direction: direction,
            bytesTransferred: approxBytes,
            totalBytes: totalFileSize,
            progress: progress,
            speedString: "Paused — waiting for Internet…"
        )
    }

    private func isRecoverableNetworkError(_ error: Error) -> Bool {
        if let urlError = error as? URLError {
            switch urlError.code {
            case .notConnectedToInternet,
                 .networkConnectionLost,
                 .timedOut,
                 .cannotFindHost,
                 .cannotConnectToHost,
                 .dnsLookupFailed,
                 .internationalRoamingOff,
                 .dataNotAllowed,
                 .callIsActive:
                return true
            default:
                return false
            }
        }
        let nsErr = error as NSError
        if nsErr.domain == NSURLErrorDomain {
            return true
        }
        if let apiErr = error as? CloudAPIError {
            switch apiErr {
            case .uploadFailed(let status), .downloadFailed(let status):
                return status == 0 || status == 408 || status == 429 || status >= 500
            case .httpError(let status, _, _, _):
                return status == 408 || status == 429 || status >= 500
            default:
                return false
            }
        }
        return false
    }

    // MARK: - Restart Recovery & Helpers

    private func recoverPersistedTransfersAfterLaunch() {
        guard let credentials = resolveCredentials() else { return }
        let cutoff = Date().timeIntervalSince1970 - 24 * 60 * 60
        var removedAny = false
        for (id, rec) in persistedTransfers where rec.updatedAt < cutoff {
            persistedTransfers.removeValue(forKey: id)
            cleanupLocalStaging(for: id)
            removedAny = true
        }
        if removedAny {
            savePersistedState()
        }

        // Re-check Firestore state for each persisted transfer to resume seamlessly.
        let db = FirebaseManager.shared.db
        for (transferId, rec) in persistedTransfers {
            if rec.direction == "send", let path = rec.sourceFilePath,
               !FileManager.default.fileExists(atPath: path) {
                persistedTransfers.removeValue(forKey: transferId)
                savePersistedState()
                continue
            }
            db.collection("cloudTransfers").document(transferId).getDocument { [weak self] snap, _ in
                guard let self else { return }
                if let data = snap?.data() {
                    self.handleCloudTransferDocument(transferId, data: data)
                } else if rec.direction == "send", rec.freshOfflineTransfer, let path = rec.sourceFilePath {
                    self.initiateSenderCloudContinue(
                        transferId: transferId,
                        fileName: rec.fileName,
                        sourceURL: URL(fileURLWithPath: path),
                        isFolderArchive: rec.isFolderArchive,
                        totalFileSize: rec.totalFileSize,
                        hadLocalTransferActivity: false,
                        credentials: credentials
                    )
                }
            }
        }
    }

    private func resolveCredentials() -> (pairingId: String, deviceId: String, secretHex: String)? {
        guard let pairingId = PairingManager.shared.pairingId, !pairingId.isEmpty,
              let secretHex = KeychainHelper.getEncryptionKey(), secretHex.count == 64 else {
            return nil
        }
        let deviceId = DeviceManager.shared.getDeviceId()
        guard !deviceId.isEmpty else { return nil }
        return (pairingId, deviceId, secretHex)
    }

    private func stageReadableSourceCopyIfNeeded(transferId: String, originalURL: URL) -> String? {
        let dir = Self.transferStagingDir(for: transferId)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let stagedURL = dir.appendingPathComponent("source.bin")
        if FileManager.default.fileExists(atPath: stagedURL.path) {
            return stagedURL.path
        }

        let accessing = originalURL.startAccessingSecurityScopedResource()
        defer {
            if accessing {
                originalURL.stopAccessingSecurityScopedResource()
            }
        }

        do {
            // APFS copy-on-write clone is near-instant and uses zero extra disk blocks until mutated.
            try FileManager.default.copyItem(at: originalURL, to: stagedURL)
            return stagedURL.path
        } catch {
            logger.warning("Could not stage source copy for cloud fallback: \(error.localizedDescription, privacy: .public)")
            return nil
        }
    }

    private func cleanupLocalStaging(for transferId: String) {
        let dir = Self.transferStagingDir(for: transferId)
        try? FileManager.default.removeItem(at: dir)
    }

    private func pruneExpiredLocalStaging() {
        let cutoff = Date().addingTimeInterval(-24 * 60 * 60)
        guard let items = try? FileManager.default.contentsOfDirectory(
            at: Self.cloudStagingRoot(),
            includingPropertiesForKeys: [.contentModificationDateKey]
        ) else { return }
        for item in items where item.lastPathComponent != "cloud_state_v1.json" {
            let mod = (try? item.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
            if mod < cutoff {
                try? FileManager.default.removeItem(at: item)
            }
        }
    }

    private func loadPersistedState() {
        let url = Self.stateFileURL()
        guard let data = try? Data(contentsOf: url),
              let decoded = try? JSONDecoder().decode([String: PersistedCloudTransfer].self, from: data) else {
            return
        }
        persistedTransfers = decoded
    }

    private func savePersistedState() {
        let url = Self.stateFileURL()
        if let data = try? JSONEncoder().encode(persistedTransfers) {
            try? data.write(to: url, options: .atomic)
        }
    }

    private func withRetries<T>(maxAttempts: Int, operation: (Int) async throws -> T) async throws -> T {
        var lastError: Error?
        for attempt in 0..<maxAttempts {
            try Task.checkCancellation()
            do {
                return try await operation(attempt)
            } catch let apiErr as CloudAPIError {
                // Do not retry non-transient client/quota/auth errors.
                if case .httpError(let status, _, _, _) = apiErr, (400...499).contains(status) && status != 408 && status != 429 {
                    throw apiErr
                }
                if apiErr.code == "QUOTA_EXCEEDED" || apiErr.code == "OFFSET_MISMATCH" || apiErr.code == "TRANSFER_CANCELLED" {
                    throw apiErr
                }
                lastError = apiErr
            } catch {
                lastError = error
            }
            if attempt + 1 < maxAttempts {
                let delayNs = UInt64(pow(2.0, Double(attempt))) * 1_500_000_000
                try await Task.sleep(nanoseconds: delayNs)
            }
        }
        throw lastError ?? CloudAPIError.invalidResponse
    }

    nonisolated private func runOffMainActor<T: Sendable>(_ work: @Sendable @escaping () throws -> T) async throws -> T {
        try await withCheckedThrowingContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                do {
                    continuation.resume(returning: try work())
                } catch {
                    continuation.resume(throwing: error)
                }
            }
        }
    }
}

/// Bounds how many encrypted-but-not-yet-uploaded segments may sit on disk, and lets the uploader
/// abort a producer thread that is parked waiting for a free slot.
nonisolated final class SegmentStagingGate: @unchecked Sendable {
    private let semaphore: DispatchSemaphore
    private let lock = NSLock()
    private var cancelled = false

    init(slots: Int) { semaphore = DispatchSemaphore(value: slots) }

    /// Producer: called after a segment is staged; blocks while too many are outstanding.
    func acquire() throws {
        semaphore.wait()
        try throwIfCancelled()
    }

    /// Consumer: a staged segment finished uploading (its file is deleted).
    func release() { semaphore.signal() }

    func cancel() {
        lock.lock(); cancelled = true; lock.unlock()
        semaphore.signal()
    }

    func throwIfCancelled() throws {
        lock.lock(); let c = cancelled; lock.unlock()
        if c { throw CancellationError() }
    }
}

nonisolated final class SegmentMarkFailure: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: Error?
    var error: Error? { lock.lock(); defer { lock.unlock() }; return stored }
    func set(_ e: Error) { lock.lock(); stored = e; lock.unlock() }
}
