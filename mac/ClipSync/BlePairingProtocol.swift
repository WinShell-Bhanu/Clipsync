// BlePairingProtocol.swift
// Ephemeral NIST P-256 ECDH + HKDF-SHA256 + 6-digit SAS verification + HMAC mutual confirmation
// carried over the existing ClipSync BLE GATT service (type = "bp").

import CryptoKit
import Foundation

// MARK: - Constants

enum BlePairingProtocolConstants {
    static let packetType = "bp"
    static let transcriptPrefix = "ClipSync-BLE-Pair-v2"
    static let aesKeyInfo = "clipsync-aes256-key-v1"
    static let sasInfo = "clipsync-sas-6digit-v1"
    static let confirmKeyInfo = "clipsync-confirm-v1"
    static let maxChunks = 64
    static let chunkExpirySeconds: TimeInterval = 15.0
    static let confirmationTimeoutSeconds: TimeInterval = 60.0
    static let minPayloadBytes = 20
}

// MARK: - Derived Session Keys

struct BlePairingDerivedKeys: Equatable {
    let aesKeyHex: String       // 64-char UPPERCASE hex (32 bytes)
    let sasCode: String         // 6 digits, e.g. "482910"
    let confirmKey: Data        // 32 bytes

    var formattedSasCode: String {
        guard sasCode.count == 6 else { return sasCode }
        let idx = sasCode.index(sasCode.startIndex, offsetBy: 3)
        return "\(sasCode[..<idx]) \(sasCode[idx...])"
    }
}

// MARK: - Diagnostic Logging

enum BlePairingLog {
    static func abbreviateSid(_ sid: String?) -> String {
        guard let sid, !sid.isEmpty else { return "none" }
        if sid.count <= 6 { return sid }
        return "\(sid.prefix(4))…\(sid.suffix(2))"
    }

    static func event(
        _ name: String,
        sid: String? = nil,
        state: String,
        ok: Bool = true,
        error: String? = nil
    ) {
        let ts = ISO8601DateFormatter().string(from: Date())
        let sidPart = abbreviateSid(sid)
        var line = "[BlePairing] platform=macOS ts=\(ts) event=\(name) sid=\(sidPart) state=\(state) ok=\(ok)"
        if let error, !error.isEmpty {
            line += " error=\"\(error)\""
        }
        print(line)
    }
}

// MARK: - Protocol Crypto

enum BlePairingProtocol {

    static func generateKeyPair() -> P256.KeyAgreement.PrivateKey {
        P256.KeyAgreement.PrivateKey()
    }

    static func exportPublicKeyBase64(_ privateKey: P256.KeyAgreement.PrivateKey) -> String {
        privateKey.publicKey.x963Representation.base64EncodedString()
    }

    static func importPublicKey(base64: String) -> P256.KeyAgreement.PublicKey? {
        guard let bytes = Data(base64Encoded: base64),
              bytes.count == 65,
              bytes.first == 0x04 else {
            return nil
        }
        return try? P256.KeyAgreement.PublicKey(x963Representation: bytes)
    }

    static func generateNonceBase64(byteCount: Int = 16) -> String {
        var bytes = [UInt8](repeating: 0, count: byteCount)
        let status = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        if status == errSecSuccess {
            return Data(bytes).base64EncodedString()
        }
        var rng = SystemRandomNumberGenerator()
        for i in bytes.indices {
            bytes[i] = UInt8.random(in: 0...255, using: &rng)
        }
        return Data(bytes).base64EncodedString()
    }

    static func computeSharedSecret(
        privateKey: P256.KeyAgreement.PrivateKey,
        peerPublicKey: P256.KeyAgreement.PublicKey
    ) -> Data? {
        guard let secret = try? privateKey.sharedSecretFromKeyAgreement(with: peerPublicKey) else {
            return nil
        }
        return secret.withUnsafeBytes { Data($0) }
    }

    /// Derives AES-256 master key (hex), 6-digit SAS code, and HMAC confirm key.
    /// Canonically binds session id and pairing metadata (`pid`, `mid`, `reg`, `mode`)
    /// so an active BLE MITM cannot silently flip local-only <-> hybrid mode or alter ids.
    /// Byte-for-byte identical to Android `BlePairingProtocol.deriveSessionKeys`.
    static func deriveSessionKeys(
        sharedSecret: Data,
        macPubB64: String,
        androidPubB64: String,
        nonceB64: String,
        sid: String,
        pairingId: String,
        macDeviceId: String,
        region: String,
        syncMode: String
    ) -> BlePairingDerivedKeys {
        let transcript = "\(BlePairingProtocolConstants.transcriptPrefix)|\(macPubB64)|\(androidPubB64)|\(nonceB64)|\(sid)|\(pairingId)|\(macDeviceId)|\(region)|\(syncMode)"
        let salt = Data(SHA256.hash(data: Data(transcript.utf8)))
        let prk = hmacSha256(key: salt, data: sharedSecret)

        let aesKey = hkdfExpandSingleBlock(prk: prk, info: BlePairingProtocolConstants.aesKeyInfo, length: 32)
        let sasBytes = hkdfExpandSingleBlock(prk: prk, info: BlePairingProtocolConstants.sasInfo, length: 4)
        let confirmKey = hkdfExpandSingleBlock(prk: prk, info: BlePairingProtocolConstants.confirmKeyInfo, length: 32)

        let aesKeyHex = aesKey.map { String(format: "%02X", $0) }.joined()

        let b0 = UInt32(sasBytes[0])
        let b1 = UInt32(sasBytes[1])
        let b2 = UInt32(sasBytes[2])
        let b3 = UInt32(sasBytes[3])
        let value = (b0 << 24) | (b1 << 16) | (b2 << 8) | b3
        let sasCode = String(format: "%06u", value % 1_000_000)

        return BlePairingDerivedKeys(
            aesKeyHex: aesKeyHex,
            sasCode: sasCode,
            confirmKey: confirmKey
        )
    }

    static func computeMacConfirmTag(confirmKey: Data, sid: String) -> String {
        let msg = Data("mac-confirm|\(sid)".utf8)
        return hmacSha256(key: confirmKey, data: msg).base64EncodedString()
    }

    static func computeAndroidConfirmTag(confirmKey: Data, sid: String) -> String {
        let msg = Data("android-confirm|\(sid)".utf8)
        return hmacSha256(key: confirmKey, data: msg).base64EncodedString()
    }

    static func constantTimeEquals(base64A: String, base64B: String) -> Bool {
        guard let a = Data(base64Encoded: base64A),
              let b = Data(base64Encoded: base64B),
              a.count == b.count else {
            return false
        }
        var diff: UInt8 = 0
        for (x, y) in zip(a, b) {
            diff |= (x ^ y)
        }
        return diff == 0
    }

    static func hmacSha256(key: Data, data: Data) -> Data {
        let symKey = SymmetricKey(data: key)
        let mac = HMAC<SHA256>.authenticationCode(for: data, using: symKey)
        return Data(mac)
    }

    private static func hkdfExpandSingleBlock(prk: Data, info: String, length: Int) -> Data {
        precondition(length > 0 && length <= 32)
        var input = Data(info.utf8)
        input.append(0x01)
        let full = hmacSha256(key: prk, data: input)
        return full.prefix(length)
    }

    // MARK: - Chunking

    /// Splits a serialized JSON payload into BLE-safe frames.
    /// If `rawPayload.count <= maxPayloadBytes`, returns `[rawPayload]`.
    static func chunkPayload(_ rawPayload: Data, maxPayloadBytes: Int) -> [Data] {
        let effectiveMax = max(BlePairingProtocolConstants.minPayloadBytes, maxPayloadBytes)
        if rawPayload.count <= effectiveMax {
            return [rawPayload]
        }

        let id = randomChunkId()
        // Overhead for {"t":"bp","c":1,"id":"abcd","i":99,"n":99,"d":"..."} ≈ 51 bytes.
        // Each 3 raw bytes encode to 4 base64 characters.
        let envelopeBudget = max(12, effectiveMax - 52)
        let rawChunkSize = max(9, (envelopeBudget / 4) * 3)

        var slices: [Data] = []
        var offset = 0
        while offset < rawPayload.count {
            let end = min(rawPayload.count, offset + rawChunkSize)
            slices.append(rawPayload.subdata(in: offset..<end))
            offset = end
        }

        let total = slices.count
        var frames: [Data] = []
        frames.reserveCapacity(total)

        for (index, slice) in slices.enumerated() {
            let envelope: [String: Any] = [
                "t": BlePairingProtocolConstants.packetType,
                "c": 1,
                "id": id,
                "i": index,
                "n": total,
                "d": slice.base64EncodedString()
            ]
            if let encoded = try? JSONSerialization.data(withJSONObject: envelope, options: []) {
                frames.append(encoded)
            }
        }
        return frames
    }

    private static func randomChunkId() -> String {
        let chars = Array("0123456789abcdef")
        var rng = SystemRandomNumberGenerator()
        return String((0..<4).map { _ in chars[Int.random(in: 0..<chars.count, using: &rng)] })
    }
}

// MARK: - Chunk Reassembler

final class BlePairingChunkReassembler {
    private struct Buffer {
        let total: Int
        let createdAt: Date
        var parts: [Int: Data]
    }

    private var buffers: [String: Buffer] = [:]

    func reset() {
        buffers.removeAll()
    }

    /// Feeds a raw BLE packet. Returns complete UTF-8 JSON data once all chunks arrive
    /// (or immediately if the packet is unchunked), or `nil` if waiting for more chunks / invalid.
    func ingest(_ data: Data, now: Date = Date()) -> Data? {
        pruneExpired(now: now)

        guard let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              (json["t"] as? String) == BlePairingProtocolConstants.packetType else {
            return nil
        }

        guard let isChunk = json["c"] as? Int, isChunk == 1 else {
            return data
        }

        guard let id = json["id"] as? String, !id.isEmpty,
              let index = json["i"] as? Int,
              let total = json["n"] as? Int,
              let b64 = json["d"] as? String,
              total >= 1, total <= BlePairingProtocolConstants.maxChunks,
              index >= 0, index < total,
              let chunkBytes = Data(base64Encoded: b64) else {
            return nil
        }

        var buffer = buffers[id] ?? Buffer(total: total, createdAt: now, parts: [:])
        guard buffer.total == total else {
            buffers.removeValue(forKey: id)
            return nil
        }

        buffer.parts[index] = chunkBytes
        buffers[id] = buffer

        guard buffer.parts.count == total else {
            return nil
        }

        buffers.removeValue(forKey: id)
        var combined = Data()
        for i in 0..<total {
            guard let part = buffer.parts[i] else { return nil }
            combined.append(part)
        }
        return combined
    }

    private func pruneExpired(now: Date) {
        buffers = buffers.filter { _, value in
            now.timeIntervalSince(value.createdAt) < BlePairingProtocolConstants.chunkExpirySeconds
        }
    }
}
