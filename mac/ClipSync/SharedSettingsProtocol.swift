// SharedSettingsProtocol.swift
// Pure Foundation + CryptoKit module defining the versioned, AES-256-GCM authenticated
// BLE shared-settings protocol between ClipSync Mac (single serialized arbiter) and Android.
// Zero SwiftUI/AppKit imports so it can be unit-tested standalone via `swiftc`.

import CryptoKit
import Foundation

// MARK: - Protocol Constants

enum SharedSettingsProtocolConstants {
    static let outerType = "ss"
    static let outerVersion = 1
    static let schemaVersion = 1
    static let leaseTTLMs: Int64 = 45_000
    static let heartbeatIntervalSeconds: TimeInterval = 15.0
    static let requestTimeoutSeconds: TimeInterval = 4.0
    static let chunkExpirySeconds: TimeInterval = 5.0
    static let simultaneousOpenWindowMs: Int64 = 1_500
    static let maxIdempotencyEntries = 32
    static let minEffectiveChunkPayloadBytes = 120
    static let defaultNotifyPayloadLimit = 180
}

// MARK: - Shared Types

enum UltraFastModePolicy: String, Codable, CaseIterable, Equatable, Sendable {
    case off = "off"
    case once = "once"
    case alwaysOn = "always_on"

    var label: String {
        switch self {
        case .off: return "Off"
        case .once: return "Once"
        case .alwaysOn: return "Always On"
        }
    }

    static func fromStorageKey(_ value: String?) -> UltraFastModePolicy {
        guard let value else { return .off }
        return UltraFastModePolicy(rawValue: value) ?? .off
    }
}

enum SettingsPeerRole: String, Codable, Equatable, Sendable {
    case mac
    case android
}

/// Compact wire snapshot of all pair-shared settings (sv = 1).
/// Unknown JSON keys are safely ignored during decoding for forward compatibility.
struct SharedSettingsSnapshot: Codable, Equatable, Sendable {
    var rev: Int64
    var off: Bool   // fullOfflineMode
    var asc: Bool   // autoSendViaCloudDifferentNetworks
    var acd: Bool   // autoContinueViaCloudOnWifiDisconnect
    var fcs: Bool   // fallbackToCloudOnWifiStall
    var uf: UltraFastModePolicy // ultraFastModePolicy
    var a2m: Bool   // syncAndroidToMac (Android KEY_SYNC_TO_MAC / Mac syncToMac)
    var m2a: Bool   // syncMacToAndroid (Android KEY_SYNC_FROM_MAC / Mac syncFromMac)
    var otp: Bool   // syncOTPs

    init(
        rev: Int64 = 0,
        off: Bool = false,
        asc: Bool = false,
        acd: Bool = false,
        fcs: Bool = false,
        uf: UltraFastModePolicy = .off,
        a2m: Bool = true,
        m2a: Bool = true,
        otp: Bool = true
    ) {
        self.rev = rev
        self.off = off
        self.asc = asc
        self.acd = acd
        self.fcs = fcs
        self.uf = uf
        self.a2m = a2m
        self.m2a = m2a
        self.otp = otp
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        rev = max(0, try c.decodeIfPresent(Int64.self, forKey: .rev) ?? 0)
        off = try c.decodeIfPresent(Bool.self, forKey: .off) ?? false
        asc = try c.decodeIfPresent(Bool.self, forKey: .asc) ?? false
        acd = try c.decodeIfPresent(Bool.self, forKey: .acd) ?? false
        fcs = try c.decodeIfPresent(Bool.self, forKey: .fcs) ?? false
        let rawUF = try c.decodeIfPresent(String.self, forKey: .uf)
        uf = UltraFastModePolicy.fromStorageKey(rawUF)
        a2m = try c.decodeIfPresent(Bool.self, forKey: .a2m) ?? true
        m2a = try c.decodeIfPresent(Bool.self, forKey: .m2a) ?? true
        otp = try c.decodeIfPresent(Bool.self, forKey: .otp) ?? true
    }

    enum CodingKeys: String, CodingKey {
        case rev, off, asc, acd, fcs, uf, a2m, m2a, otp
    }
}

/// Explicit state machine for the pair-shared Settings session.
enum SettingsSessionState: Equatable, Sendable {
    case unpaired
    case disconnected(reason: String)
    case connecting
    case syncingSnapshot
    case readyToEdit(revision: Int64, lastSyncedAt: Date?)
    case updating(reqId: String, revision: Int64)
    case readOnlyPeerEditing(peerName: String, revision: Int64)
    case readOnlySchemaMismatch(peerVersion: Int)
    case reconnecting
    case error(message: String, canRetry: Bool)

    var canEditSharedSettings: Bool {
        switch self {
        case .readyToEdit, .updating:
            return true
        default:
            return false
        }
    }

    var isBusyUpdating: Bool {
        if case .updating = self { return true }
        return false
    }
}

// MARK: - Protocol Envelope & Operations

enum SharedSettingsOp: String, Codable, Sendable {
    case sessionOpen = "session_open"
    case sessionGranted = "session_granted"
    case sessionBusy = "session_busy"
    case sessionHeartbeat = "session_heartbeat"
    case sessionRelease = "session_release"
    case peerSyncReq = "peer_sync_req"
    case peerSyncResp = "peer_sync_resp"
    case updateReq = "update_req"
    case updateAck = "update_ack"
    case updateConflict = "update_conflict"
    case commitPush = "commit_push"
    case commitAck = "commit_ack"
    case commitNack = "commit_nack"
    case snapshotChanged = "snapshot_changed"
    case schemaMismatch = "schema_mismatch"
    case resyncReq = "resync_req"
}

/// Inner decrypted JSON message authenticated by AES-256-GCM + `pid` check.
struct SharedSettingsMessage: Codable, Equatable, Sendable {
    let sv: Int
    let op: String
    let pid: String
    let rid: String
    let role: String
    let dev: String?
    let ts: Int64
    let lid: String?
    let ttlMs: Int64?
    let expRev: Int64?
    let newRev: Int64?
    let rev: Int64?
    let snap: SharedSettingsSnapshot?
    let editing: Bool?
    let ownerRole: String?
    let ownerName: String?
    let reason: String?

    init(
        sv: Int = SharedSettingsProtocolConstants.schemaVersion,
        op: SharedSettingsOp,
        pid: String,
        rid: String = UUID().uuidString,
        role: SettingsPeerRole,
        dev: String? = nil,
        ts: Int64 = Int64(Date().timeIntervalSince1970 * 1000),
        lid: String? = nil,
        ttlMs: Int64? = nil,
        expRev: Int64? = nil,
        newRev: Int64? = nil,
        rev: Int64? = nil,
        snap: SharedSettingsSnapshot? = nil,
        editing: Bool? = nil,
        ownerRole: String? = nil,
        ownerName: String? = nil,
        reason: String? = nil
    ) {
        self.sv = sv
        self.op = op.rawValue
        self.pid = pid
        self.rid = rid
        self.role = role.rawValue
        self.dev = dev
        self.ts = ts
        self.lid = lid
        self.ttlMs = ttlMs
        self.expRev = expRev
        self.newRev = newRev
        self.rev = rev
        self.snap = snap
        self.editing = editing
        self.ownerRole = ownerRole
        self.ownerName = ownerName
        self.reason = reason
    }

    var typedOp: SharedSettingsOp? {
        SharedSettingsOp(rawValue: op)
    }
}

// MARK: - Outer Frame & Chunker / Reassembler

struct SharedSettingsOuterFrame: Codable, Equatable, Sendable {
    let type: String
    let v: Int
    let id: String?
    let i: Int?
    let n: Int?
    let p: String
}

enum SharedSettingsCodecError: Error, Equatable {
    case invalidHexKey
    case encryptionFailed
    case decryptionFailed
    case pairingIdMismatch
    case invalidJSON
    case invalidOuterFrame
}

struct SharedSettingsCodec {
    private static let encoder: JSONEncoder = {
        let e = JSONEncoder()
        e.outputFormatting = [.withoutEscapingSlashes]
        return e
    }()
    private static let decoder = JSONDecoder()

    static func hexToData(_ hex: String) -> Data? {
        let clean = hex.trimmingCharacters(in: .whitespacesAndNewlines)
        guard clean.count == 64, clean.count % 2 == 0 else { return nil }
        var data = Data(capacity: clean.count / 2)
        var idx = clean.startIndex
        while idx < clean.endIndex {
            let next = clean.index(idx, offsetBy: 2)
            guard let byte = UInt8(clean[idx..<next], radix: 16) else { return nil }
            data.append(byte)
            idx = next
        }
        return data
    }

    static func sealBase64(_ plaintext: Data, hexKey: String) throws -> String {
        guard let keyData = hexToData(hexKey) else { throw SharedSettingsCodecError.invalidHexKey }
        let key = SymmetricKey(data: keyData)
        guard let box = try? AES.GCM.seal(plaintext, using: key),
              let combined = box.combined else {
            throw SharedSettingsCodecError.encryptionFailed
        }
        return combined.base64EncodedString()
    }

    static func openBase64(_ base64: String, hexKey: String) throws -> Data {
        guard let keyData = hexToData(hexKey) else { throw SharedSettingsCodecError.invalidHexKey }
        guard let combined = Data(base64Encoded: base64), combined.count > 28 else {
            throw SharedSettingsCodecError.decryptionFailed
        }
        let key = SymmetricKey(data: keyData)
        do {
            let box = try AES.GCM.SealedBox(combined: combined)
            return try AES.GCM.open(box, using: key)
        } catch {
            throw SharedSettingsCodecError.decryptionFailed
        }
    }

    static func encodeFrames(
        message: SharedSettingsMessage,
        hexKey: String,
        maxPacketBytes: Int = SharedSettingsProtocolConstants.defaultNotifyPayloadLimit,
        transferIdHex: String? = nil
    ) throws -> [Data] {
        let inner = try encoder.encode(message)
        let b64 = try sealBase64(inner, hexKey: hexKey)

        // Attempt single-frame encoding first.
        let single = SharedSettingsOuterFrame(
            type: SharedSettingsProtocolConstants.outerType,
            v: SharedSettingsProtocolConstants.outerVersion,
            id: nil,
            i: nil,
            n: nil,
            p: b64
        )
        let singleData = try encoder.encode(single)
        if singleData.count <= maxPacketBytes {
            return [singleData]
        }

        // Chunked encoding: reserve conservative overhead for {"type":"ss","v":1,"id":"XXXXXXXX","i":99,"n":99,"p":""}
        let id = transferIdHex ?? String(format: "%08x", UInt32.random(in: 0...UInt32.max))
        let overhead = 62
        let sliceSize = max(24, maxPacketBytes - overhead)
        var slices: [String] = []
        var offset = b64.startIndex
        while offset < b64.endIndex {
            let end = b64.index(offset, offsetBy: sliceSize, limitedBy: b64.endIndex) ?? b64.endIndex
            slices.append(String(b64[offset..<end]))
            offset = end
        }
        let total = slices.count
        return try slices.enumerated().map { idx, slice in
            let frame = SharedSettingsOuterFrame(
                type: SharedSettingsProtocolConstants.outerType,
                v: SharedSettingsProtocolConstants.outerVersion,
                id: id,
                i: idx,
                n: total,
                p: slice
            )
            return try encoder.encode(frame)
        }
    }

    static func decodeMessage(
        fromBase64 b64: String,
        hexKey: String,
        expectedPairingId: String
    ) throws -> SharedSettingsMessage {
        let plaintext = try openBase64(b64, hexKey: hexKey)
        let message: SharedSettingsMessage
        do {
            message = try decoder.decode(SharedSettingsMessage.self, from: plaintext)
        } catch {
            throw SharedSettingsCodecError.invalidJSON
        }
        guard message.pid == expectedPairingId else {
            throw SharedSettingsCodecError.pairingIdMismatch
        }
        return message
    }
}

/// Reassembles single or multi-chunk outer BLE frames while sweeping stale partial buffers.
final class SharedSettingsReassembler {
    private struct Buffer {
        let total: Int
        var parts: [Int: String]
        let createdAt: Date
    }

    private var buffers: [String: Buffer] = [:]
    private let decoder = JSONDecoder()

    func ingest(frameData: Data, now: Date = Date()) -> String? {
        sweepExpired(now: now)
        guard let frame = try? decoder.decode(SharedSettingsOuterFrame.self, from: frameData),
              frame.type == SharedSettingsProtocolConstants.outerType,
              frame.v == SharedSettingsProtocolConstants.outerVersion else {
            return nil
        }

        // Single-frame fast path
        guard let id = frame.id, let idx = frame.i, let total = frame.n else {
            return frame.p
        }
        guard total > 0, total <= 64, idx >= 0, idx < total else {
            return nil
        }

        var buffer = buffers[id] ?? Buffer(total: total, parts: [:], createdAt: now)
        guard buffer.total == total else {
            buffers.removeValue(forKey: id)
            return nil
        }
        buffer.parts[idx] = frame.p
        if buffer.parts.count == total {
            buffers.removeValue(forKey: id)
            var combined = ""
            for i in 0..<total {
                guard let slice = buffer.parts[i] else { return nil }
                combined.append(slice)
            }
            return combined
        }
        buffers[id] = buffer
        return nil
    }

    func sweepExpired(now: Date = Date()) {
        let expiry = SharedSettingsProtocolConstants.chunkExpirySeconds
        buffers = buffers.filter { now.timeIntervalSince($0.value.createdAt) <= expiry }
    }

    func reset() {
        buffers.removeAll()
    }
}

// MARK: - Single Serialized Authority (Mac Arbiter)

/// Pure state machine for the Mac's single-editor lease, compare-and-set revision checks,
/// idempotent request cache, and deterministic simultaneous-open tie-breaking.
final class SharedSettingsArbiter {
    struct Lease: Equatable {
        let owner: SettingsPeerRole
        let ownerName: String
        let leaseId: String
        let acquiredAtMs: Int64
        let expiresAtMs: Int64
    }

    private(set) var currentSnapshot: SharedSettingsSnapshot
    private(set) var activeLease: Lease?
    private var idempotencyOrder: [String] = []
    private var idempotencyCache: [String: SharedSettingsMessage] = [:]

    init(initialSnapshot: SharedSettingsSnapshot) {
        self.currentSnapshot = initialSnapshot
    }

    func setSnapshot(_ snapshot: SharedSettingsSnapshot) {
        self.currentSnapshot = snapshot
    }

    func expireLeaseIfNeeded(nowMs: Int64) {
        if let lease = activeLease, nowMs >= lease.expiresAtMs {
            activeLease = nil
        }
    }

    func releaseLease(for role: SettingsPeerRole, leaseId: String? = nil) {
        guard let lease = activeLease, lease.owner == role else { return }
        if let leaseId, lease.leaseId != leaseId { return }
        activeLease = nil
    }

    func forceClearLease() {
        activeLease = nil
    }

    func refreshLease(for role: SettingsPeerRole, leaseId: String?, nowMs: Int64) -> Bool {
        expireLeaseIfNeeded(nowMs: nowMs)
        guard let lease = activeLease, lease.owner == role else { return false }
        if let leaseId, lease.leaseId != leaseId { return false }
        activeLease = Lease(
            owner: lease.owner,
            ownerName: lease.ownerName,
            leaseId: lease.leaseId,
            acquiredAtMs: lease.acquiredAtMs,
            expiresAtMs: nowMs + SharedSettingsProtocolConstants.leaseTTLMs
        )
        return true
    }

    /// Attempts to acquire the edit lease locally for Mac Settings.
    /// Returns true if Mac owns the lease, false if Android currently holds an active lease.
    func tryAcquireMacLease(macName: String, requestTsMs: Int64, nowMs: Int64) -> Bool {
        expireLeaseIfNeeded(nowMs: nowMs)
        if let lease = activeLease {
            if lease.owner == .mac {
                return refreshLease(for: .mac, leaseId: lease.leaseId, nowMs: nowMs)
            }
            // Deterministic tie-break for simultaneous opens: earlier ts wins, then "mac" < "android".
            let delta = abs(requestTsMs - lease.acquiredAtMs)
            if delta <= SharedSettingsProtocolConstants.simultaneousOpenWindowMs {
                if requestTsMs <= lease.acquiredAtMs {
                    activeLease = Lease(
                        owner: .mac,
                        ownerName: macName,
                        leaseId: UUID().uuidString,
                        acquiredAtMs: requestTsMs,
                        expiresAtMs: nowMs + SharedSettingsProtocolConstants.leaseTTLMs
                    )
                    return true
                }
            }
            return false
        }
        activeLease = Lease(
            owner: .mac,
            ownerName: macName,
            leaseId: UUID().uuidString,
            acquiredAtMs: requestTsMs,
            expiresAtMs: nowMs + SharedSettingsProtocolConstants.leaseTTLMs
        )
        return true
    }

    /// Handles an incoming `session_open` from Android and produces the reply message.
    func handleAndroidSessionOpen(
        message: SharedSettingsMessage,
        pairingId: String,
        macName: String,
        nowMs: Int64
    ) -> SharedSettingsMessage {
        expireLeaseIfNeeded(nowMs: nowMs)

        if message.sv != SharedSettingsProtocolConstants.schemaVersion {
            return SharedSettingsMessage(
                op: .schemaMismatch,
                pid: pairingId,
                rid: message.rid,
                role: .mac,
                dev: macName,
                ts: nowMs,
                reason: "Incompatible settings schema version \(message.sv)."
            )
        }

        // Reconcile if Android carries a strictly higher persisted revision and no Mac lease edit is active.
        if let incomingSnap = message.snap, max(0, incomingSnap.rev) > currentSnapshot.rev {
            var normalized = incomingSnap
            normalized.rev = max(0, normalized.rev)
            currentSnapshot = normalized
        }

        let peerName = (message.dev?.isEmpty == false) ? message.dev! : "Android"

        if let lease = activeLease, lease.owner == .mac {
            let delta = abs(message.ts - lease.acquiredAtMs)
            let androidWinsTie = delta <= SharedSettingsProtocolConstants.simultaneousOpenWindowMs
                && message.ts < lease.acquiredAtMs
            if !androidWinsTie {
                return SharedSettingsMessage(
                    op: .sessionBusy,
                    pid: pairingId,
                    rid: message.rid,
                    role: .mac,
                    dev: macName,
                    ts: nowMs,
                    rev: currentSnapshot.rev,
                    snap: currentSnapshot,
                    ownerRole: SettingsPeerRole.mac.rawValue,
                    ownerName: lease.ownerName,
                    reason: "Settings currently being edited on \(lease.ownerName)"
                )
            }
        }

        let lid = (activeLease?.owner == .android) ? (activeLease?.leaseId ?? UUID().uuidString) : UUID().uuidString
        activeLease = Lease(
            owner: .android,
            ownerName: peerName,
            leaseId: lid,
            acquiredAtMs: message.ts,
            expiresAtMs: nowMs + SharedSettingsProtocolConstants.leaseTTLMs
        )
        return SharedSettingsMessage(
            op: .sessionGranted,
            pid: pairingId,
            rid: message.rid,
            role: .mac,
            dev: macName,
            ts: nowMs,
            lid: lid,
            ttlMs: SharedSettingsProtocolConstants.leaseTTLMs,
            rev: currentSnapshot.rev,
            snap: currentSnapshot
        )
    }

    /// Handles an incoming `update_req` from Android with idempotency, lease check, and CAS revision check.
    /// Returns `(reply, didCommitNewSnapshot)`.
    func handleAndroidUpdateRequest(
        message: SharedSettingsMessage,
        pairingId: String,
        macName: String,
        nowMs: Int64
    ) -> (reply: SharedSettingsMessage, didCommit: Bool) {
        if let cached = idempotencyCache[message.rid] {
            return (cached, false)
        }

        expireLeaseIfNeeded(nowMs: nowMs)

        guard message.sv == SharedSettingsProtocolConstants.schemaVersion else {
            return (
                SharedSettingsMessage(
                    op: .schemaMismatch,
                    pid: pairingId,
                    rid: message.rid,
                    role: .mac,
                    dev: macName,
                    ts: nowMs,
                    reason: "Incompatible schema version."
                ),
                false
            )
        }

        guard let lease = activeLease,
              lease.owner == .android,
              message.lid == lease.leaseId else {
            let reply = SharedSettingsMessage(
                op: .updateConflict,
                pid: pairingId,
                rid: message.rid,
                role: .mac,
                dev: macName,
                ts: nowMs,
                rev: currentSnapshot.rev,
                snap: currentSnapshot,
                ownerRole: activeLease?.owner.rawValue,
                ownerName: activeLease?.ownerName,
                reason: "Edit session expired or owned by another device."
            )
            return (reply, false)
        }

        guard let expRev = message.expRev, expRev == currentSnapshot.rev,
              var desired = message.snap else {
            let reply = SharedSettingsMessage(
                op: .updateConflict,
                pid: pairingId,
                rid: message.rid,
                role: .mac,
                dev: macName,
                ts: nowMs,
                rev: currentSnapshot.rev,
                snap: currentSnapshot,
                reason: "Stale revision. Refreshed latest settings."
            )
            return (reply, false)
        }

        let nextRev = currentSnapshot.rev + 1
        desired.rev = nextRev
        currentSnapshot = desired
        _ = refreshLease(for: .android, leaseId: lease.leaseId, nowMs: nowMs)

        let ack = SharedSettingsMessage(
            op: .updateAck,
            pid: pairingId,
            rid: message.rid,
            role: .mac,
            dev: macName,
            ts: nowMs,
            lid: lease.leaseId,
            newRev: nextRev,
            rev: nextRev,
            snap: desired
        )
        cacheReply(rid: message.rid, reply: ack)
        return (ack, true)
    }

    private func cacheReply(rid: String, reply: SharedSettingsMessage) {
        idempotencyCache[rid] = reply
        idempotencyOrder.append(rid)
        if idempotencyOrder.count > SharedSettingsProtocolConstants.maxIdempotencyEntries {
            let removed = idempotencyOrder.removeFirst()
            idempotencyCache.removeValue(forKey: removed)
        }
    }
}
