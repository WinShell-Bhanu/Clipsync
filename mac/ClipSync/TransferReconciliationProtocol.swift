import CryptoKit
import Foundation

/// Byte-compatible BLE transfer-state reconciliation wire protocol ("tr" v1).
/// Symmetric with android/app/src/main/java/com/bunty/clipsync/TransferReconciliationProtocol.kt.
enum TransferReconciliationConstants {
    static let frameType = "tr"
    static let protocolVersion = 1
    static let maxChunks = 32
    static let reassemblyTtlSeconds: TimeInterval = 5.0
    static let outerOverheadBytes = 64
    static let minSliceBytes = 16
    static let aadPrefix = "clipsync-ble-recon-v1|"

    static let stateActive = "active"
    static let stateCloud = "cloud"
    static let statePausedNet = "paused_net"
    static let statePausedUser = "paused_user"
    static let stateCompleted = "completed"
    static let stateCancelled = "cancelled"

    static let opStateSyncReq = "state_sync_req"
    static let opStateSyncResp = "state_sync_resp"
    static let opTransferEvent = "transfer_event"
    static let opTransferEventAck = "transfer_event_ack"

    static let eventCancel = "cancel"
    static let eventPauseUser = "pause_user"
    static let eventResumeUser = "resume_user"
    static let eventComplete = "complete"
}

struct TransferReconciliationAuthState: Codable, Sendable, Equatable {
    let transferId: String
    let direction: String
    let state: String
    let stateVersion: Int64
    let durableOffset: Int64
    let totalSize: Int64
    let progress: Double
    let fileName: String

    init(
        transferId: String,
        direction: String = "send",
        state: String = TransferReconciliationConstants.stateActive,
        stateVersion: Int64 = 0,
        durableOffset: Int64 = 0,
        totalSize: Int64 = 0,
        progress: Double = 0,
        fileName: String = ""
    ) {
        self.transferId = transferId
        self.direction = direction
        self.state = state
        self.stateVersion = stateVersion
        self.durableOffset = durableOffset
        self.totalSize = totalSize
        self.progress = progress
        self.fileName = fileName
    }

    var isTerminal: Bool {
        state == TransferReconciliationConstants.stateCancelled ||
            state == TransferReconciliationConstants.stateCompleted
    }
}

struct TransferReconciliationMessage: Codable, Sendable {
    let op: String
    let rid: String
    let sessionId: String
    let event: String?
    let reason: String?
    let transferIds: [String]?
    let transfers: [TransferReconciliationAuthState]?
    let knownCancelledIds: [String]?
    let transfer: TransferReconciliationAuthState?
    let transferId: String?
    let stateVersion: Int64?
    let tsMs: Int64

    init(
        op: String,
        rid: String,
        sessionId: String,
        event: String? = nil,
        reason: String? = nil,
        transferIds: [String]? = nil,
        transfers: [TransferReconciliationAuthState]? = nil,
        knownCancelledIds: [String]? = nil,
        transfer: TransferReconciliationAuthState? = nil,
        transferId: String? = nil,
        stateVersion: Int64? = nil,
        tsMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)
    ) {
        self.op = op
        self.rid = rid
        self.sessionId = sessionId
        self.event = event
        self.reason = reason
        self.transferIds = transferIds
        self.transfers = transfers
        self.knownCancelledIds = knownCancelledIds
        self.transfer = transfer
        self.transferId = transferId
        self.stateVersion = stateVersion
        self.tsMs = tsMs
    }
}

struct TransferReconciliationOuterFrame: Codable, Sendable {
    let t: String
    let v: Int
    let id: String
    let i: Int
    let n: Int
    let p: String
}

enum ReconciliationDecision: Sendable, Equatable {
    case applyIncoming
    case keepLocal
}

enum TransferReconciliationCodec {
    static func hexToData(_ hex: String) -> Data? {
        let clean = hex.trimmingCharacters(in: .whitespacesAndNewlines)
        guard clean.count == 64 else { return nil }
        var bytes = Data(capacity: 32)
        var idx = clean.startIndex
        for _ in 0..<32 {
            let next = clean.index(idx, offsetBy: 2)
            guard let b = UInt8(clean[idx..<next], radix: 16) else { return nil }
            bytes.append(b)
            idx = next
        }
        return bytes
    }

    static func aad(for pairingId: String) -> Data {
        Data("\(TransferReconciliationConstants.aadPrefix)\(pairingId)".utf8)
    }

    static func encrypt(_ plaintext: Data, keyData: Data, pairingId: String) -> Data? {
        let symKey = SymmetricKey(data: keyData)
        guard let sealed = try? AES.GCM.seal(plaintext, using: symKey, authenticating: aad(for: pairingId)) else {
            return nil
        }
        return sealed.combined
    }

    static func decrypt(_ combined: Data, keyData: Data, pairingId: String) -> Data? {
        guard combined.count >= 12 + 16 else { return nil }
        let symKey = SymmetricKey(data: keyData)
        guard let box = try? AES.GCM.SealedBox(combined: combined) else { return nil }
        return try? AES.GCM.open(box, using: symKey, authenticating: aad(for: pairingId))
    }

    static func encodeFrames(
        message: TransferReconciliationMessage,
        keyHex: String,
        pairingId: String,
        maxPacketBytes: Int
    ) -> [Data]? {
        guard let keyData = hexToData(keyHex),
              let innerJson = try? JSONEncoder().encode(message),
              let sealed = encrypt(innerJson, keyData: keyData, pairingId: pairingId) else {
            return nil
        }
        let b64 = sealed.base64EncodedString()
        let msgId = String(format: "%08x", UInt32.random(in: 0...UInt32.max))
        let sliceSize = max(
            TransferReconciliationConstants.minSliceBytes,
            maxPacketBytes - TransferReconciliationConstants.outerOverheadBytes
        )
        let chars = Array(b64)
        let totalChunks = max(1, (chars.count + sliceSize - 1) / sliceSize)
        guard totalChunks <= TransferReconciliationConstants.maxChunks else { return nil }

        let encoder = JSONEncoder()
        var out: [Data] = []
        out.reserveCapacity(totalChunks)
        for idx in 0..<totalChunks {
            let start = idx * sliceSize
            let end = min(chars.count, start + sliceSize)
            let frame = TransferReconciliationOuterFrame(
                t: TransferReconciliationConstants.frameType,
                v: TransferReconciliationConstants.protocolVersion,
                id: msgId,
                i: idx,
                n: totalChunks,
                p: String(chars[start..<end])
            )
            guard let data = try? encoder.encode(frame) else { return nil }
            out.append(data)
        }
        return out
    }

    static func decodeMessage(sealedBase64: String, keyHex: String, pairingId: String) -> TransferReconciliationMessage? {
        guard let keyData = hexToData(keyHex),
              let combined = Data(base64Encoded: sealedBase64),
              let plaintext = decrypt(combined, keyData: keyData, pairingId: pairingId) else {
            return nil
        }
        return try? JSONDecoder().decode(TransferReconciliationMessage.self, from: plaintext)
    }

    static func parseOuterFrame(_ rawData: Data) -> TransferReconciliationOuterFrame? {
        guard let frame = try? JSONDecoder().decode(TransferReconciliationOuterFrame.self, from: rawData),
              frame.t == TransferReconciliationConstants.frameType,
              frame.v == TransferReconciliationConstants.protocolVersion,
              !frame.id.isEmpty,
              frame.n >= 1, frame.n <= TransferReconciliationConstants.maxChunks,
              frame.i >= 0, frame.i < frame.n else {
            return nil
        }
        return frame
    }

    static func statePrecedence(_ state: String) -> Int {
        switch state {
        case TransferReconciliationConstants.stateCancelled: return 6
        case TransferReconciliationConstants.stateCompleted: return 5
        case TransferReconciliationConstants.statePausedUser: return 4
        case TransferReconciliationConstants.statePausedNet: return 3
        case TransferReconciliationConstants.stateCloud: return 2
        case TransferReconciliationConstants.stateActive: return 1
        default: return 0
        }
    }

    static func resolveConflict(
        local: TransferReconciliationAuthState?,
        incoming: TransferReconciliationAuthState
    ) -> ReconciliationDecision {
        guard let local else { return .applyIncoming }
        guard incoming.transferId == local.transferId else { return .keepLocal }

        let localPrec = statePrecedence(local.state)
        let incomingPrec = statePrecedence(incoming.state)

        if local.isTerminal && !incoming.isTerminal {
            return .keepLocal
        }
        if incoming.isTerminal && !local.isTerminal {
            return .applyIncoming
        }
        if local.isTerminal && incoming.isTerminal {
            return incomingPrec > localPrec ? .applyIncoming : .keepLocal
        }

        if incoming.stateVersion > local.stateVersion { return .applyIncoming }
        if incoming.stateVersion < local.stateVersion { return .keepLocal }
        return incomingPrec > localPrec ? .applyIncoming : .keepLocal
    }
}

final class TransferReconciliationReassembler: @unchecked Sendable {
    private struct Buffer {
        let totalChunks: Int
        var chunks: [Int: String]
        let createdAt: TimeInterval
    }

    private let lock = NSLock()
    private var buffers: [String: Buffer] = [:]

    func ingest(_ frame: TransferReconciliationOuterFrame, now: TimeInterval = Date().timeIntervalSince1970) -> String? {
        lock.lock()
        defer { lock.unlock() }
        pruneLocked(now: now)

        var buf = buffers[frame.id] ?? Buffer(totalChunks: frame.n, chunks: [:], createdAt: now)
        guard buf.totalChunks == frame.n else {
            buffers.removeValue(forKey: frame.id)
            return nil
        }
        buf.chunks[frame.i] = frame.p
        if buf.chunks.count == buf.totalChunks {
            buffers.removeValue(forKey: frame.id)
            var result = ""
            for idx in 0..<buf.totalChunks {
                guard let part = buf.chunks[idx] else { return nil }
                result += part
            }
            return result
        }
        buffers[frame.id] = buf
        return nil
    }

    func reset() {
        lock.lock()
        buffers.removeAll()
        lock.unlock()
    }

    private func pruneLocked(now: TimeInterval) {
        buffers = buffers.filter { now - $0.value.createdAt <= TransferReconciliationConstants.reassemblyTtlSeconds }
    }
}
