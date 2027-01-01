import Foundation
import os

/// Coordinates reliable BLE transfer-state reconciliation between macOS and Android.
final class TransferReconciliationManager: @unchecked Sendable {
    static let shared = TransferReconciliationManager()

    private let logger = Logger(subsystem: "com.OP.ClipSync", category: "TransferReconciliation")
    private let reassembler = TransferReconciliationReassembler()
    private let lock = NSLock()
    private var sessionId: String = UUID().uuidString
    private var stateVersions: [String: Int64] = [:]
    private var unackedTerminalEvents: [String: (msg: TransferReconciliationMessage, createdAt: TimeInterval)] = [:]
    private var pendingAckWaiters: [String: CheckedContinuation<Bool, Never>] = [:]
    private var pendingSyncWaiters: [String: CheckedContinuation<TransferReconciliationMessage?, Never>] = [:]
    private var inFlightReconcile = false
    private let eventTtlSeconds: TimeInterval = 300.0

    private init() {}

    @discardableResult
    func rotateSessionId() -> String {
        lock.lock()
        let next = UUID().uuidString
        sessionId = next
        let ackWaiters = pendingAckWaiters.values
        pendingAckWaiters.removeAll()
        let syncWaiters = pendingSyncWaiters.values
        pendingSyncWaiters.removeAll()
        lock.unlock()

        reassembler.reset()
        ackWaiters.forEach { $0.resume(returning: false) }
        syncWaiters.forEach { $0.resume(returning: nil) }
        logger.info("Rotated reconciliation sessionId=\(next, privacy: .public)")
        return next
    }

    func nextVersion(for transferId: String) -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        let next = (stateVersions[transferId] ?? 0) + 1
        stateVersions[transferId] = next
        return next
    }

    func currentVersion(for transferId: String) -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        return stateVersions[transferId] ?? 0
    }

    func onBleSubscribed() {
        Task {
            await replayUnackedEvents()
            _ = await requestReconciliation(reason: "ble_reconnected")
        }
    }

    func sendTransferEvent(event: String, transfer: TransferReconciliationAuthState) {
        let ver = max(transfer.stateVersion, nextVersion(for: transfer.transferId))
        let versioned = TransferReconciliationAuthState(
            transferId: transfer.transferId,
            direction: transfer.direction,
            state: transfer.state,
            stateVersion: ver,
            durableOffset: transfer.durableOffset,
            totalSize: transfer.totalSize,
            progress: transfer.progress,
            fileName: transfer.fileName
        )
        lock.lock()
        let sid = sessionId
        let rid = UUID().uuidString
        let msg = TransferReconciliationMessage(
            op: TransferReconciliationConstants.opTransferEvent,
            rid: rid,
            sessionId: sid,
            event: event,
            transfer: versioned,
            transferId: versioned.transferId,
            stateVersion: versioned.stateVersion
        )
        if event == TransferReconciliationConstants.eventCancel {
            unackedTerminalEvents[versioned.transferId] = (msg, Date().timeIntervalSince1970)
        }
        lock.unlock()

        Task {
            let delays: [UInt64] = [0, 1_500_000_000, 3_500_000_000]
            for d in delays {
                if d > 0 { try? await Task.sleep(nanoseconds: d) }
                guard WakeupReceiver.shared.hasAndroidSubscriber else { continue }
                if await sendWithAck(msg) {
                    withLock { _ = unackedTerminalEvents.removeValue(forKey: versioned.transferId) }
                    return
                }
            }
        }
    }

    var isReconciling: Bool { withLock { inFlightReconcile } }

    @discardableResult
    func requestReconciliation(transferIds: [String] = [], reason: String = "manual") async -> Bool {
        guard WakeupReceiver.shared.hasAndroidSubscriber else { return false }
        let acquired: (rid: String, sid: String)? = withLock {
            if inFlightReconcile { return nil }
            inFlightReconcile = true
            return (UUID().uuidString, sessionId)
        }
        guard let acquired else { return false }
        let rid = acquired.rid
        let sid = acquired.sid

        defer {
            withLock {
                inFlightReconcile = false
                pendingSyncWaiters.removeValue(forKey: rid)
            }
        }

        let req = TransferReconciliationMessage(
            op: TransferReconciliationConstants.opStateSyncReq,
            rid: rid,
            sessionId: sid,
            reason: reason,
            transferIds: transferIds
        )
        guard sendMessage(req) else { return false }

        let resp: TransferReconciliationMessage? = await withCheckedContinuation { cont in
            withLock { pendingSyncWaiters[rid] = cont }
            Task {
                try? await Task.sleep(nanoseconds: 2_500_000_000)
                let waiter = self.withLock { self.pendingSyncWaiters.removeValue(forKey: rid) }
                waiter?.resume(returning: nil)
            }
        }
        guard let resp else { return false }
        applySyncResponse(resp)
        return true
    }

    @discardableResult
    func handleIncomingFrame(_ rawData: Data) -> Bool {
        guard let frame = TransferReconciliationCodec.parseOuterFrame(rawData) else { return false }
        guard let completeB64 = reassembler.ingest(frame) else { return true }
        guard let pairingId = PairingManager.shared.pairingId,
              let keyHex = KeychainHelper.getEncryptionKey(),
              let msg = TransferReconciliationCodec.decodeMessage(sealedBase64: completeB64, keyHex: keyHex, pairingId: pairingId) else {
            return true
        }

        switch msg.op {
        case TransferReconciliationConstants.opStateSyncResp:
            lock.lock()
            let waiter = pendingSyncWaiters.removeValue(forKey: msg.rid)
            lock.unlock()
            waiter?.resume(returning: msg)

        case TransferReconciliationConstants.opTransferEventAck:
            lock.lock()
            let waiter = pendingAckWaiters.removeValue(forKey: msg.rid)
            if let tid = msg.transferId {
                unackedTerminalEvents.removeValue(forKey: tid)
            }
            lock.unlock()
            waiter?.resume(returning: true)

        case TransferReconciliationConstants.opStateSyncReq:
            Task { @MainActor in
                let resp = self.buildLocalSyncResponse(rid: msg.rid)
                _ = self.sendMessage(resp)
            }

        case TransferReconciliationConstants.opTransferEvent:
            if let t = msg.transfer, !t.transferId.isEmpty {
                Task { @MainActor in
                    self.applyIncomingTransferState(t)
                    self.lock.lock()
                    let sid = self.sessionId
                    self.lock.unlock()
                    let ack = TransferReconciliationMessage(
                        op: TransferReconciliationConstants.opTransferEventAck,
                        rid: msg.rid,
                        sessionId: sid,
                        transferId: t.transferId,
                        stateVersion: t.stateVersion
                    )
                    _ = self.sendMessage(ack)
                }
            }

        default:
            break
        }
        return true
    }

    private func withLock<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body()
    }

    private func replayUnackedEvents() async {
        let now = Date().timeIntervalSince1970
        let snapshot = withLock { Array(unackedTerminalEvents) }

        for (id, entry) in snapshot {
            if now - entry.createdAt > eventTtlSeconds {
                withLock { _ = unackedTerminalEvents.removeValue(forKey: id) }
                continue
            }
            if await sendWithAck(entry.msg) {
                withLock { _ = unackedTerminalEvents.removeValue(forKey: id) }
            }
        }
    }

    private func sendWithAck(_ msg: TransferReconciliationMessage) async -> Bool {
        guard sendMessage(msg) else { return false }
        return await withCheckedContinuation { cont in
            withLock { pendingAckWaiters[msg.rid] = cont }
            Task {
                try? await Task.sleep(nanoseconds: 2_500_000_000)
                let waiter = self.withLock { self.pendingAckWaiters.removeValue(forKey: msg.rid) }
                waiter?.resume(returning: false)
            }
        }
    }

    private func sendMessage(_ msg: TransferReconciliationMessage) -> Bool {
        guard let pairingId = PairingManager.shared.pairingId,
              let keyHex = KeychainHelper.getEncryptionKey() else { return false }
        let maxPacket = WakeupReceiver.shared.effectiveNotifyPayloadLimit
        guard let frames = TransferReconciliationCodec.encodeFrames(
            message: msg,
            keyHex: keyHex,
            pairingId: pairingId,
            maxPacketBytes: maxPacket
        ) else { return false }
        return WakeupReceiver.shared.pushRawReconciliationFrames(frames)
    }

    @MainActor
    private func buildLocalSyncResponse(rid: String) -> TransferReconciliationMessage {
        let server = ClipSyncServer.shared
        var transfers: [TransferReconciliationAuthState] = []
        for entry in server.queuedFileEntries {
            let st: String
            if server.isTransferCancelled(entry.id) {
                st = TransferReconciliationConstants.stateCancelled
            } else if entry.status == .paused {
                st = TransferReconciliationConstants.statePausedUser
            } else {
                st = TransferReconciliationConstants.stateActive
            }
            let dir = entry.directionLabel.lowercased().contains("from") ? "receive" : "send"
            transfers.append(TransferReconciliationAuthState(
                transferId: entry.id,
                direction: dir,
                state: st,
                stateVersion: currentVersion(for: entry.id),
                progress: entry.progress ?? 0.0,
                fileName: entry.name
            ))
        }
        lock.lock()
        let sid = sessionId
        lock.unlock()
        return TransferReconciliationMessage(
            op: TransferReconciliationConstants.opStateSyncResp,
            rid: rid,
            sessionId: sid,
            transfers: transfers,
            knownCancelledIds: server.recentCancelledIdsList()
        )
    }

    private func applySyncResponse(_ resp: TransferReconciliationMessage) {
        Task { @MainActor in
            if let cancelled = resp.knownCancelledIds {
                for id in cancelled where !id.isEmpty {
                    ClipSyncServer.shared.handleRemoteTransferCancellation(id)
                }
            }
            if let list = resp.transfers {
                for item in list {
                    self.applyIncomingTransferState(item)
                }
            }
        }
    }

    @MainActor
    private func applyIncomingTransferState(_ incoming: TransferReconciliationAuthState) {
        let server = ClipSyncServer.shared
        let localStateStr: String?
        if server.isTransferCancelled(incoming.transferId) {
            localStateStr = TransferReconciliationConstants.stateCancelled
        } else if server.isOutboundTransferUserPaused(incoming.transferId) || server.isInboundTransferUserPaused(incoming.transferId) {
            localStateStr = TransferReconciliationConstants.statePausedUser
        } else {
            localStateStr = nil
        }

        let local = localStateStr.map {
            TransferReconciliationAuthState(
                transferId: incoming.transferId,
                direction: incoming.direction,
                state: $0,
                stateVersion: currentVersion(for: incoming.transferId),
                progress: incoming.progress,
                fileName: incoming.fileName
            )
        }
        guard TransferReconciliationCodec.resolveConflict(local: local, incoming: incoming) == .applyIncoming else {
            return
        }

        lock.lock()
        let cur = stateVersions[incoming.transferId] ?? 0
        stateVersions[incoming.transferId] = max(cur, incoming.stateVersion)
        lock.unlock()

        switch incoming.state {
        case TransferReconciliationConstants.stateCancelled:
            server.handleRemoteTransferCancellation(incoming.transferId)
        case TransferReconciliationConstants.stateResumeUser:
            break
        default:
            break
        }
    }
}

private extension TransferReconciliationConstants {
    static let stateResumeUser = "resume_user"
}
