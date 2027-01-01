import Foundation
import CryptoKit

// MARK: - CLSC1 Shared Encryption Specification Constants

nonisolated enum CloudCryptoConstants {
    static let formatVersion = 1
    static let kdfName = "HKDF-SHA256"
    static let cipherName = "AES-256-GCM"
    static let chunkSizeBytes = 1_048_576 // 1 MiB plaintext per chunk
    static let nonceSizeBytes = 12
    static let tagSizeBytes = 16
    static let lengthPrefixBytes = 4
    static let chunkOverheadBytes = lengthPrefixBytes + tagSizeBytes // 20 bytes
    static let encryptedChunkFrameBytes = chunkSizeBytes + chunkOverheadBytes // 1,048,596 bytes
    static let chunksPerSegment = 4
    static let segmentSizeBytes = chunksPerSegment * encryptedChunkFrameBytes // 4,194,384 bytes (~4 MiB)
    static let chunksPerMultipartPart = 8
    static let multipartPartSizeBytes = chunksPerMultipartPart * encryptedChunkFrameBytes // 8,388,768 bytes (~8 MiB)
    static let saltSizeBytes = 16
    static let aadPrefix = Data("CLSC1".utf8)
    static let pairingBindSalt = Data("ClipSync-CloudBind-v1".utf8)
    static let receiverMetaSalt = Data("ClipSync-RxMeta1".utf8) // 16 bytes
}

nonisolated struct CloudEncryptedMetadata: Codable, Sendable {
    let fileName: String
    let fullFileSha256: String
    let tailSha256: String
    let prefixSha256: String?
    let isFolderArchive: Bool
}

nonisolated struct CloudReceiverCheckpointMeta: Codable, Sendable {
    let durableOffset: Int64
    let prefixSha256: String?
}

nonisolated struct CloudStagedPart: Codable, Sendable {
    let partNumber: Int
    let filePath: String
    let byteSize: Int64
}

nonisolated struct CloudUploadDigests: Sendable {
    let prefixSha256: String?
    let tailSha256: String
    let fullFileSha256: String
}

nonisolated struct CloudStagedEncryptionPlan: Sendable {
    let transferId: String
    let baseOffset: Int64
    let totalFileSize: Int64
    let remainingBytes: Int64
    let totalChunks: Int
    let expectedEncryptedSize: Int64
    let saltBase64: String
    let encryptedMetaBlob: String
    let prefixSha256: String?
    let tailSha256: String
    let fullFileSha256: String
    let stagedParts: [CloudStagedPart]
}

nonisolated enum CloudCryptoError: LocalizedError {
    case invalidHexKey
    case invalidSaltLength
    case invalidOffset(String)
    case fileOpenFailed(String)
    case prefixHashMismatch(expected: String, actual: String)
    case malformedChunkFrame(String)
    case chunkDecryptionFailed(chunkIndex: Int)
    case truncatedStream(expectedChunks: Int, actualChunks: Int)
    case tailHashMismatch
    case fullFileHashMismatch
    case keyGenerationFailed
    case signingFailed

    var errorDescription: String? {
        switch self {
        case .invalidHexKey:
            return "Invalid pairing encryption key."
        case .invalidSaltLength:
            return "Cloud encryption salt must be 16 bytes."
        case .invalidOffset(let detail):
            return "Invalid cloud resume offset: \(detail)"
        case .fileOpenFailed(let path):
            return "Could not open file at path: \(path)"
        case .prefixHashMismatch:
            return "Local file prefix does not match receiver checkpoint."
        case .malformedChunkFrame(let detail):
            return "Malformed encrypted chunk frame: \(detail)"
        case .chunkDecryptionFailed(let idx):
            return "Authenticated decryption failed at chunk \(idx)."
        case .truncatedStream(let expected, let actual):
            return "Encrypted stream truncated (expected \(expected) chunks, got \(actual))."
        case .tailHashMismatch:
            return "Decrypted cloud tail integrity hash mismatch."
        case .fullFileHashMismatch:
            return "Reconstructed file integrity hash mismatch."
        case .keyGenerationFailed:
            return "Could not create or load device cloud signing key."
        case .signingFailed:
            return "Failed to sign cloud transfer request."
        }
    }
}

// MARK: - CLSC1 Streaming Encryption / Decryption Engine

nonisolated enum CloudTransferCrypto {

    static func hexToData(_ hex: String) -> Data? {
        let clean = hex.trimmingCharacters(in: .whitespacesAndNewlines)
        guard clean.count % 2 == 0, !clean.isEmpty else { return nil }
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

    static func dataToHex(_ data: Data) -> String {
        var out = String()
        out.reserveCapacity(data.count * 2)
        for byte in data {
            out.append(String(format: "%02x", byte))
        }
        return out
    }

    static func randomBytes(count: Int) -> Data {
        var bytes = [UInt8](repeating: 0, count: count)
        let status = SecRandomCopyBytes(kSecRandomDefault, count, &bytes)
        precondition(status == errSecSuccess, "SecRandomCopyBytes failed with OSStatus \(status)")
        return Data(bytes)
    }

    static func expectedSizes(remainingBytes: Int64, chunkSize: Int = CloudCryptoConstants.chunkSizeBytes) -> (totalChunks: Int, expectedEncryptedSize: Int64) {
        guard remainingBytes > 0 else { return (0, 0) }
        let cs = Int64(chunkSize)
        let totalChunks = Int((remainingBytes + cs - 1) / cs)
        let encryptedSize = remainingBytes + Int64(totalChunks) * Int64(CloudCryptoConstants.chunkOverheadBytes)
        return (totalChunks, encryptedSize)
    }

    /// Derives the 32-byte HKDF-SHA256 pairing binding proof (NEVER the raw pairing secret).
    static func derivePairingProofHex(pairingSecretHex: String, pairingId: String) throws -> String {
        guard let secretData = hexToData(pairingSecretHex), secretData.count == 32 else {
            throw CloudCryptoError.invalidHexKey
        }
        let ikm = SymmetricKey(data: secretData)
        let derived = HKDF<SHA256>.deriveKey(
            inputKeyMaterial: ikm,
            salt: CloudCryptoConstants.pairingBindSalt,
            info: Data(pairingId.utf8),
            outputByteCount: 32
        )
        let bytes = derived.withUnsafeBytes { Data($0) }
        return dataToHex(bytes)
    }

    /// Derives per-transfer AES-256 chunk key and 12-byte base nonce via HKDF-SHA256.
    static func deriveStreamKeys(
        pairingSecretHex: String,
        salt: Data,
        transferId: String,
        baseOffset: Int64
    ) throws -> (chunkKey: SymmetricKey, baseNonce: Data) {
        guard let secretData = hexToData(pairingSecretHex), secretData.count == 32 else {
            throw CloudCryptoError.invalidHexKey
        }
        guard salt.count == CloudCryptoConstants.saltSizeBytes else {
            throw CloudCryptoError.invalidSaltLength
        }
        let ikm = SymmetricKey(data: secretData)
        let info = Data("ClipSync-Cloud-v1|\(transferId)|\(baseOffset)".utf8)
        let okm = HKDF<SHA256>.deriveKey(
            inputKeyMaterial: ikm,
            salt: salt,
            info: info,
            outputByteCount: 44
        )
        let okmData = okm.withUnsafeBytes { Data($0) }
        let chunkKey = SymmetricKey(data: okmData.prefix(32))
        let baseNonce = Data(okmData.suffix(12))
        return (chunkKey, baseNonce)
    }

    /// Derives per-transfer metadata key + nonce via HKDF-SHA256.
    static func deriveMetadataKeys(
        pairingSecretHex: String,
        salt: Data,
        transferId: String
    ) throws -> (metaKey: SymmetricKey, metaNonce: Data) {
        guard let secretData = hexToData(pairingSecretHex), secretData.count == 32 else {
            throw CloudCryptoError.invalidHexKey
        }
        guard salt.count == CloudCryptoConstants.saltSizeBytes else {
            throw CloudCryptoError.invalidSaltLength
        }
        let ikm = SymmetricKey(data: secretData)
        let info = Data("ClipSync-Cloud-Meta-v1|\(transferId)".utf8)
        let okm = HKDF<SHA256>.deriveKey(
            inputKeyMaterial: ikm,
            salt: salt,
            info: info,
            outputByteCount: 44
        )
        let okmData = okm.withUnsafeBytes { Data($0) }
        return (SymmetricKey(data: okmData.prefix(32)), Data(okmData.suffix(12)))
    }

    /// Derives deterministic unique 12-byte nonce for chunkIndex by XORing chunkIndex BE into bytes 4..11.
    static func deriveChunkNonce(baseNonce: Data, chunkIndex: UInt32) -> Data {
        var nonce = baseNonce
        var idxBE = UInt64(chunkIndex).bigEndian
        let idxBytes = withUnsafeBytes(of: &idxBE) { Data($0) }
        for i in 0..<8 {
            nonce[4 + i] ^= idxBytes[i]
        }
        return nonce
    }

    /// Builds exact CLSC1 AAD binding transferId, baseOffset, remainingBytes, chunkIndex, and isFinal.
    static func buildChunkAAD(
        transferId: String,
        baseOffset: Int64,
        remainingBytes: Int64,
        chunkIndex: UInt32,
        isFinal: Bool
    ) -> Data {
        let idBytes = Data(transferId.utf8)
        var aad = Data(capacity: 5 + 4 + idBytes.count + 8 + 8 + 4 + 1)
        aad.append(CloudCryptoConstants.aadPrefix)
        var idLenBE = UInt32(idBytes.count).bigEndian
        aad.append(withUnsafeBytes(of: &idLenBE) { Data($0) })
        aad.append(idBytes)
        var baseOffsetBE = UInt64(baseOffset).bigEndian
        aad.append(withUnsafeBytes(of: &baseOffsetBE) { Data($0) })
        var remainingBE = UInt64(remainingBytes).bigEndian
        aad.append(withUnsafeBytes(of: &remainingBE) { Data($0) })
        var chunkIdxBE = chunkIndex.bigEndian
        aad.append(withUnsafeBytes(of: &chunkIdxBE) { Data($0) })
        aad.append(isFinal ? 1 : 0)
        return aad
    }

    static func encryptMetadata(
        _ metadata: CloudEncryptedMetadata,
        pairingSecretHex: String,
        salt: Data,
        transferId: String
    ) throws -> String {
        let (metaKey, metaNonce) = try deriveMetadataKeys(
            pairingSecretHex: pairingSecretHex,
            salt: salt,
            transferId: transferId
        )
        let jsonData = try JSONEncoder().encode(metadata)
        let aad = Data("CLSC1-META|\(transferId)".utf8)
        let sealed = try AES.GCM.seal(
            jsonData,
            using: metaKey,
            nonce: try AES.GCM.Nonce(data: metaNonce),
            authenticating: aad
        )
        return (sealed.ciphertext + sealed.tag).base64EncodedString()
    }

    static func decryptMetadata(
        _ blobBase64: String,
        pairingSecretHex: String,
        salt: Data,
        transferId: String
    ) throws -> CloudEncryptedMetadata {
        guard let blob = Data(base64Encoded: blobBase64), blob.count > CloudCryptoConstants.tagSizeBytes else {
            throw CloudCryptoError.malformedChunkFrame("Invalid metadata blob.")
        }
        let (metaKey, metaNonce) = try deriveMetadataKeys(
            pairingSecretHex: pairingSecretHex,
            salt: salt,
            transferId: transferId
        )
        let ct = blob.prefix(blob.count - CloudCryptoConstants.tagSizeBytes)
        let tag = blob.suffix(CloudCryptoConstants.tagSizeBytes)
        let sealed = try AES.GCM.SealedBox(
            nonce: try AES.GCM.Nonce(data: metaNonce),
            ciphertext: ct,
            tag: tag
        )
        let aad = Data("CLSC1-META|\(transferId)".utf8)
        let plaintext = try AES.GCM.open(sealed, using: metaKey, authenticating: aad)
        return try JSONDecoder().decode(CloudEncryptedMetadata.self, from: plaintext)
    }

    static func encryptReceiverCheckpointMeta(
        _ meta: CloudReceiverCheckpointMeta,
        pairingSecretHex: String,
        transferId: String
    ) throws -> String {
        let (key, _) = try deriveMetadataKeys(
            pairingSecretHex: pairingSecretHex,
            salt: CloudCryptoConstants.receiverMetaSalt,
            transferId: transferId
        )
        let jsonData = try JSONEncoder().encode(meta)
        let nonce = AES.GCM.Nonce()
        let aad = Data("CLSC1-RXMETA|\(transferId)".utf8)
        let sealed = try AES.GCM.seal(jsonData, using: key, nonce: nonce, authenticating: aad)
        guard let combined = sealed.combined else {
            throw CloudCryptoError.malformedChunkFrame("Failed to encode receiver metadata.")
        }
        return combined.base64EncodedString()
    }

    static func decryptReceiverCheckpointMeta(
        _ blobBase64: String,
        pairingSecretHex: String,
        transferId: String
    ) throws -> CloudReceiverCheckpointMeta {
        guard let combined = Data(base64Encoded: blobBase64) else {
            throw CloudCryptoError.malformedChunkFrame("Invalid receiver metadata base64.")
        }
        let (key, _) = try deriveMetadataKeys(
            pairingSecretHex: pairingSecretHex,
            salt: CloudCryptoConstants.receiverMetaSalt,
            transferId: transferId
        )
        let sealed = try AES.GCM.SealedBox(combined: combined)
        let aad = Data("CLSC1-RXMETA|\(transferId)".utf8)
        let plaintext = try AES.GCM.open(sealed, using: key, authenticating: aad)
        return try JSONDecoder().decode(CloudReceiverCheckpointMeta.self, from: plaintext)
    }

    /// Streams SHA-256 of a file slice `[offset ..< offset + length]` with bounded 1 MiB RAM.
    static func computeFileSHA256(url: URL, offset: Int64 = 0, length: Int64? = nil) throws -> String {
        guard let handle = try? FileHandle(forReadingFrom: url) else {
            throw CloudCryptoError.fileOpenFailed(url.path)
        }
        defer { try? handle.close() }

        let fileSize = (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.int64Value ?? 0
        guard offset >= 0, offset <= fileSize else {
            throw CloudCryptoError.invalidOffset("offset \(offset) exceeds file size \(fileSize)")
        }
        let bytesToRead = length ?? (fileSize - offset)
        guard bytesToRead >= 0, offset + bytesToRead <= fileSize else {
            throw CloudCryptoError.invalidOffset("slice exceeds file size")
        }

        if offset > 0 {
            try handle.seek(toOffset: UInt64(offset))
        }

        var hasher = SHA256()
        var remaining = bytesToRead
        while remaining > 0 {
            let batch = Int(min(Int64(CloudCryptoConstants.chunkSizeBytes), remaining))
            let data = autoreleasepool { () -> Data in
                (try? handle.read(upToCount: batch)) ?? Data()
            }
            if data.isEmpty {
                throw CloudCryptoError.invalidOffset("Unexpected EOF while hashing file.")
            }
            hasher.update(data: data)
            remaining -= Int64(data.count)
        }
        return dataToHex(Data(hasher.finalize()))
    }

    /// Sequential-read I/O size. Larger than a CLSC1 chunk to cut syscalls on big files.
    static let ioBufferBytes = 2 * 1024 * 1024

    /// Computes prefix / tail / full-file SHA-256 in ONE sequential read pass.
    /// - baseOffset == 0: prefix is nil and tail == full, so a single digest is maintained.
    /// - baseOffset  > 0: prefix `[0, base)` is verified against `expectedPrefixSha256` as soon as the
    ///   cursor crosses `base` (fail fast); tail `[base, total)` and full `[0, total)` advance together.
    static func computeUploadDigests(
        sourceURL: URL,
        baseOffset: Int64,
        totalFileSize: Int64,
        expectedPrefixSha256: String?,
        isCancelled: (() -> Bool)? = nil,
        onProgress: ((Int64, Int64) -> Void)? = nil
    ) throws -> CloudUploadDigests {
        guard baseOffset >= 0, baseOffset < totalFileSize else {
            throw CloudCryptoError.invalidOffset("baseOffset=\(baseOffset), totalFileSize=\(totalFileSize)")
        }
        guard let handle = try? FileHandle(forReadingFrom: sourceURL) else {
            throw CloudCryptoError.fileOpenFailed(sourceURL.path)
        }
        defer { try? handle.close() }

        var full = SHA256()
        var prefix: SHA256? = baseOffset > 0 ? SHA256() : nil
        var tail: SHA256? = baseOffset > 0 ? SHA256() : nil
        var prefixHex: String? = nil
        var pos: Int64 = 0
        var lastReportedPos: Int64 = 0
        let reportStride: Int64 = 16 * 1024 * 1024
        onProgress?(0, totalFileSize)

        while pos < totalFileSize {
            if isCancelled?() == true || Task.isCancelled {
                throw CancellationError()
            }
            let want = Int(min(Int64(ioBufferBytes), totalFileSize - pos))
            let data: Data = try autoreleasepool {
                guard let d = try handle.read(upToCount: want), !d.isEmpty else {
                    throw CloudCryptoError.invalidOffset("Unexpected EOF while hashing source at \(pos).")
                }
                return d
            }
            full.update(data: data)
            if prefix != nil {
                let prefixPart = pos < baseOffset ? Int(min(Int64(data.count), baseOffset - pos)) : 0
                if prefixPart > 0 {
                    prefix?.update(data: data.prefix(prefixPart))
                }
                if prefixPart < data.count {
                    tail?.update(data: data.suffix(data.count - prefixPart))
                }
                if prefixHex == nil, pos + Int64(data.count) >= baseOffset, let p = prefix {
                    let computed = dataToHex(Data(p.finalize()))
                    if let expected = expectedPrefixSha256, !expected.isEmpty,
                       expected.lowercased() != computed.lowercased() {
                        throw CloudCryptoError.prefixHashMismatch(expected: expected, actual: computed)
                    }
                    prefixHex = computed
                }
            }
            pos += Int64(data.count)
            if pos - lastReportedPos >= reportStride || pos >= totalFileSize {
                lastReportedPos = pos
                onProgress?(pos, totalFileSize)
            }
        }

        let fullHex = dataToHex(Data(full.finalize()))
        let tailHex = tail.map { dataToHex(Data($0.finalize())) } ?? fullHex
        return CloudUploadDigests(prefixSha256: prefixHex, tailSha256: tailHex, fullFileSha256: fullHex)
    }

    /// Hashes the source once and builds everything `/v1/createCloudTransfer` needs (sizes + encrypted
    /// metadata blob) WITHOUT encrypting or writing any payload. `stagedParts` is empty; call
    /// `encryptTailSegments` afterwards to stream the payload while uploading.
    static func prepareUploadPlan(
        sourceURL: URL,
        fileName: String,
        isFolderArchive: Bool,
        transferId: String,
        pairingSecretHex: String,
        baseOffset: Int64,
        totalFileSize: Int64,
        expectedPrefixSha256: String?,
        salt: Data,
        isCancelled: (() -> Bool)? = nil,
        onProgress: ((Int64, Int64) -> Void)? = nil
    ) throws -> CloudStagedEncryptionPlan {
        let digests = try computeUploadDigests(
            sourceURL: sourceURL,
            baseOffset: baseOffset,
            totalFileSize: totalFileSize,
            expectedPrefixSha256: expectedPrefixSha256,
            isCancelled: isCancelled,
            onProgress: onProgress
        )
        let remainingBytes = totalFileSize - baseOffset
        let (totalChunks, expectedEncryptedSize) = expectedSizes(remainingBytes: remainingBytes)
        let meta = CloudEncryptedMetadata(
            fileName: fileName,
            fullFileSha256: digests.fullFileSha256,
            tailSha256: digests.tailSha256,
            prefixSha256: digests.prefixSha256,
            isFolderArchive: isFolderArchive
        )
        let encryptedMetaBlob = try encryptMetadata(
            meta,
            pairingSecretHex: pairingSecretHex,
            salt: salt,
            transferId: transferId
        )
        return CloudStagedEncryptionPlan(
            transferId: transferId,
            baseOffset: baseOffset,
            totalFileSize: totalFileSize,
            remainingBytes: remainingBytes,
            totalChunks: totalChunks,
            expectedEncryptedSize: expectedEncryptedSize,
            saltBase64: salt.base64EncodedString(),
            encryptedMetaBlob: encryptedMetaBlob,
            prefixSha256: digests.prefixSha256,
            tailSha256: digests.tailSha256,
            fullFileSha256: digests.fullFileSha256,
            stagedParts: []
        )
    }

    /// Exact encrypted byte length of 1-based segment `segmentNumber` (mirrors the backend formula).
    static func expectedSegmentEncryptedSize(
        remainingBytes: Int64,
        segmentNumber: Int,
        totalSegments: Int,
        chunksPerSegment: Int
    ) -> Int64 {
        let chunk = Int64(CloudCryptoConstants.chunkSizeBytes)
        let cap = Int64(chunksPerSegment) * chunk
        let start = Int64(segmentNumber - 1) * cap
        let end = segmentNumber == totalSegments ? remainingBytes : min(remainingBytes, start + cap)
        let plain = max(0, end - start)
        let chunks = (plain + chunk - 1) / chunk
        return plain + chunks * Int64(CloudCryptoConstants.chunkOverheadBytes)
    }

    /// Streams `[baseOffset, totalFileSize)` through AES-256-GCM into CLSC1 part files, invoking
    /// `onPartStaged` as soon as each part is complete so callers can upload while later parts are
    /// still being encrypted. No SHA work happens here (see `computeUploadDigests`) and staged parts
    /// are NOT fsynced: they are disposable, and the receiver re-verifies every GCM tag + final SHA-256.
    /// Parts in `skipPartNumbers` are skipped without being encrypted or written.
    static func encryptTailSegments(
        sourceURL: URL,
        transferId: String,
        pairingSecretHex: String,
        baseOffset: Int64,
        totalFileSize: Int64,
        salt: Data,
        outputDirectory: URL,
        chunksPerSegment: Int,
        segmented: Bool,
        skipPartNumbers: Set<Int> = [],
        checkCancelled: () throws -> Void = {},
        onPartStaged: (CloudStagedPart) throws -> Void
    ) throws {
        guard baseOffset >= 0, baseOffset < totalFileSize else {
            throw CloudCryptoError.invalidOffset("baseOffset=\(baseOffset), totalFileSize=\(totalFileSize)")
        }
        let remainingBytes = totalFileSize - baseOffset
        let (totalChunks, _) = expectedSizes(remainingBytes: remainingBytes)
        let chunksPerPart = segmented ? max(1, chunksPerSegment) : totalChunks
        let chunkBytes = Int64(CloudCryptoConstants.chunkSizeBytes)
        let (chunkKey, baseNonce) = try deriveStreamKeys(
            pairingSecretHex: pairingSecretHex,
            salt: salt,
            transferId: transferId,
            baseOffset: baseOffset
        )

        try FileManager.default.createDirectory(at: outputDirectory, withIntermediateDirectories: true)
        guard let readHandle = try? FileHandle(forReadingFrom: sourceURL) else {
            throw CloudCryptoError.fileOpenFailed(sourceURL.path)
        }
        defer { try? readHandle.close() }
        try readHandle.seek(toOffset: UInt64(baseOffset))

        var remaining = remainingBytes
        var chunkIndex = 0
        var partNumber = 1
        var chunksInPart = 0
        var partBytes: Int64 = 0
        var partURL: URL? = nil
        var partHandle: FileHandle? = nil

        func finishPart() throws {
            guard let url = partURL else { return }
            try partHandle?.close()
            partHandle = nil
            partURL = nil
            try onPartStaged(CloudStagedPart(partNumber: partNumber, filePath: url.path, byteSize: partBytes))
            partNumber += 1
            chunksInPart = 0
            partBytes = 0
        }
        defer { try? partHandle?.close() }

        while remaining > 0 {
            try checkCancelled()

            if segmented, chunksInPart == 0, skipPartNumbers.contains(partNumber) {
                let skipChunks = min(chunksPerPart, totalChunks - chunkIndex)
                let skipBytes = min(Int64(skipChunks) * chunkBytes, remaining)
                remaining -= skipBytes
                chunkIndex += skipChunks
                partNumber += 1
                try readHandle.seek(toOffset: UInt64(baseOffset + Int64(chunkIndex) * chunkBytes))
                continue
            }

            let toRead = Int(min(chunkBytes, remaining))
            let plaintext: Data = try autoreleasepool {
                guard let data = try readHandle.read(upToCount: toRead), data.count == toRead else {
                    throw CloudCryptoError.invalidOffset("Unexpected EOF reading tail at chunk \(chunkIndex).")
                }
                return data
            }
            remaining -= Int64(plaintext.count)

            let isFinal = (remaining == 0)
            let nonceData = deriveChunkNonce(baseNonce: baseNonce, chunkIndex: UInt32(chunkIndex))
            let aad = buildChunkAAD(
                transferId: transferId,
                baseOffset: baseOffset,
                remainingBytes: remainingBytes,
                chunkIndex: UInt32(chunkIndex),
                isFinal: isFinal
            )

            let frame: Data = try autoreleasepool {
                let sealed = try AES.GCM.seal(
                    plaintext,
                    using: chunkKey,
                    nonce: try AES.GCM.Nonce(data: nonceData),
                    authenticating: aad
                )
                var lenBE = UInt32(plaintext.count).bigEndian
                var out = Data(capacity: 4 + sealed.ciphertext.count + sealed.tag.count)
                withUnsafeBytes(of: &lenBE) { out.append(contentsOf: $0) }
                out.append(sealed.ciphertext)
                out.append(sealed.tag)
                return out
            }

            if partHandle == nil {
                let name = segmented ? "seg_\(partNumber).clsc1" : "payload.clsc1"
                let url = outputDirectory.appendingPathComponent(name)
                FileManager.default.createFile(atPath: url.path, contents: nil, attributes: nil)
                guard let h = try? FileHandle(forWritingTo: url) else {
                    throw CloudCryptoError.fileOpenFailed(url.path)
                }
                partURL = url
                partHandle = h
            }
            try partHandle?.write(contentsOf: frame)
            partBytes += Int64(frame.count)
            chunksInPart += 1
            chunkIndex += 1

            if chunksInPart >= chunksPerPart && !isFinal {
                try finishPart()
            }
        }
        try finishPart()
    }

    /// Convenience (non-pipelined) path: hash once, encrypt everything, return all staged parts.
    /// Used by tests and by the legacy multipart upload mode.
    static func stageEncryptedTailForUpload(
        sourceURL: URL,
        fileName: String,
        isFolderArchive: Bool,
        transferId: String,
        pairingSecretHex: String,
        baseOffset: Int64,
        totalFileSize: Int64,
        expectedPrefixSha256: String?,
        salt: Data,
        outputDirectory: URL,
        chunksPerSegment: Int = CloudCryptoConstants.chunksPerSegment
    ) throws -> CloudStagedEncryptionPlan {
        let plan = try prepareUploadPlan(
            sourceURL: sourceURL,
            fileName: fileName,
            isFolderArchive: isFolderArchive,
            transferId: transferId,
            pairingSecretHex: pairingSecretHex,
            baseOffset: baseOffset,
            totalFileSize: totalFileSize,
            expectedPrefixSha256: expectedPrefixSha256,
            salt: salt
        )
        var parts: [CloudStagedPart] = []
        try encryptTailSegments(
            sourceURL: sourceURL,
            transferId: transferId,
            pairingSecretHex: pairingSecretHex,
            baseOffset: baseOffset,
            totalFileSize: totalFileSize,
            salt: salt,
            outputDirectory: outputDirectory,
            chunksPerSegment: chunksPerSegment,
            segmented: plan.totalChunks > chunksPerSegment,
            onPartStaged: { parts.append($0) }
        )
        return CloudStagedEncryptionPlan(
            transferId: plan.transferId,
            baseOffset: plan.baseOffset,
            totalFileSize: plan.totalFileSize,
            remainingBytes: plan.remainingBytes,
            totalChunks: plan.totalChunks,
            expectedEncryptedSize: plan.expectedEncryptedSize,
            saltBase64: plan.saltBase64,
            encryptedMetaBlob: plan.encryptedMetaBlob,
            prefixSha256: plan.prefixSha256,
            tailSha256: plan.tailSha256,
            fullFileSha256: plan.fullFileSha256,
            stagedParts: parts
        )
    }

    /// Reconciles client-staged CLSC1 files (4 MiB segments by default) with the upload mode
    /// returned by `/v1/createCloudTransfer` (`"single"`, `"segmented"`, or legacy `"multipart"`).
    static func reconcileStagedPartsForUploadMode(
        stagedParts: [CloudStagedPart],
        uploadMode: String,
        expectedEncryptedSize: Int64,
        expectedTotalParts: Int,
        partSizeBytes: Int64,
        outputDirectory: URL
    ) throws -> [CloudStagedPart] {
        guard !stagedParts.isEmpty else {
            throw CloudCryptoError.malformedChunkFrame("No staged encrypted parts to upload.")
        }
        let fm = FileManager.default
        let sorted = stagedParts.sorted { $0.partNumber < $1.partNumber }
        let actualTotal = sorted.reduce(Int64(0)) { acc, part in
            let sz = (try? fm.attributesOfItem(atPath: part.filePath)[.size] as? NSNumber)?.int64Value ?? part.byteSize
            return acc + sz
        }
        guard actualTotal == expectedEncryptedSize else {
            throw CloudCryptoError.malformedChunkFrame("Staged encrypted size mismatch: \(actualTotal) != \(expectedEncryptedSize)")
        }

        try fm.createDirectory(at: outputDirectory, withIntermediateDirectories: true)

        if uploadMode == "single" {
            if sorted.count == 1,
               ((try? fm.attributesOfItem(atPath: sorted[0].filePath)[.size] as? NSNumber)?.int64Value ?? -1) == expectedEncryptedSize {
                return sorted
            }
            let outURL = outputDirectory.appendingPathComponent("payload_single.clsc1")
            if fm.fileExists(atPath: outURL.path) {
                try? fm.removeItem(at: outURL)
            }
            fm.createFile(atPath: outURL.path, contents: nil)
            let outHandle = try FileHandle(forWritingTo: outURL)
            defer { try? outHandle.close() }
            var written: Int64 = 0
            for part in sorted {
                let inHandle = try FileHandle(forReadingFrom: URL(fileURLWithPath: part.filePath))
                defer { try? inHandle.close() }
                while true {
                    let chunk = try inHandle.read(upToCount: 256 * 1024) ?? Data()
                    if chunk.isEmpty { break }
                    try outHandle.write(contentsOf: chunk)
                    written += Int64(chunk.count)
                }
            }
            try outHandle.synchronize()
            guard written == expectedEncryptedSize else {
                throw CloudCryptoError.malformedChunkFrame("Coalesced single CLSC1 size mismatch: \(written) != \(expectedEncryptedSize)")
            }
            return [CloudStagedPart(partNumber: 1, filePath: outURL.path, byteSize: written)]
        }

        if uploadMode == "segmented" || uploadMode == "multipart" {
            let safeTotal = max(1, expectedTotalParts)
            let targetBytes = max(1, partSizeBytes)

            var alreadyMatches = (sorted.count == safeTotal)
            if alreadyMatches {
                var rem = expectedEncryptedSize
                for i in 0..<sorted.count {
                    let expHere = (i < sorted.count - 1) ? min(targetBytes, rem) : rem
                    let actHere = (try? fm.attributesOfItem(atPath: sorted[i].filePath)[.size] as? NSNumber)?.int64Value ?? -1
                    if actHere != expHere {
                        alreadyMatches = false
                        break
                    }
                    rem -= actHere
                }
                if rem != 0 { alreadyMatches = false }
            }
            if alreadyMatches {
                return sorted
            }

            let prefix = (uploadMode == "segmented") ? "re_seg_" : "re_part_"
            var resliced: [CloudStagedPart] = []
            var partNumber = 1
            var bytesInPart: Int64 = 0
            var currentURL: URL?
            var currentHandle: FileHandle?

            func closeCurrent() throws {
                if let handle = currentHandle {
                    try handle.synchronize()
                    try handle.close()
                }
                if let url = currentURL {
                    resliced.append(CloudStagedPart(partNumber: partNumber, filePath: url.path, byteSize: bytesInPart))
                    partNumber += 1
                    bytesInPart = 0
                    currentURL = nil
                    currentHandle = nil
                }
            }

            for srcPart in sorted {
                let inHandle = try FileHandle(forReadingFrom: URL(fileURLWithPath: srcPart.filePath))
                defer { try? inHandle.close() }
                while true {
                    let cap = (partNumber < safeTotal) ? (targetBytes - bytesInPart) : Int64(Int.max)
                    if cap <= 0 {
                        try closeCurrent()
                        continue
                    }
                    let readLen = Int(min(Int64(256 * 1024), cap))
                    let chunk = try inHandle.read(upToCount: readLen) ?? Data()
                    if chunk.isEmpty { break }
                    if currentHandle == nil {
                        let url = outputDirectory.appendingPathComponent("\(prefix)\(partNumber).clsc1")
                        if fm.fileExists(atPath: url.path) { try? fm.removeItem(at: url) }
                        fm.createFile(atPath: url.path, contents: nil)
                        currentURL = url
                        currentHandle = try FileHandle(forWritingTo: url)
                    }
                    try currentHandle?.write(contentsOf: chunk)
                    bytesInPart += Int64(chunk.count)
                    if partNumber < safeTotal && bytesInPart >= targetBytes {
                        try closeCurrent()
                    }
                }
            }
            try closeCurrent()

            let reslicedTotal = resliced.reduce(Int64(0)) { $0 + $1.byteSize }
            guard resliced.count == safeTotal && reslicedTotal == expectedEncryptedSize else {
                throw CloudCryptoError.malformedChunkFrame("Re-sliced \(uploadMode) mismatch: parts=\(resliced.count)/\(safeTotal) bytes=\(reslicedTotal)/\(expectedEncryptedSize)")
            }
            return resliced
        }

        return sorted
    }

    /// Decrypts a downloaded CLSC1 encrypted tail file, appends plaintext at exact `baseOffset`
    /// of `destinationPartURL` with fsync, and verifies both `tailSha256` and `fullFileSha256`.
    static func decryptAndAppendTail(
        encryptedFileURL: URL,
        destinationPartURL: URL,
        transferId: String,
        pairingSecretHex: String,
        salt: Data,
        baseOffset: Int64,
        remainingBytes: Int64,
        totalFileSize: Int64,
        metadata: CloudEncryptedMetadata,
        onPlaintextChunkAppended: ((Int64) -> Void)? = nil
    ) throws {
        guard baseOffset + remainingBytes == totalFileSize else {
            throw CloudCryptoError.invalidOffset("baseOffset + remainingBytes != totalFileSize")
        }

        let (expectedChunks, _) = expectedSizes(remainingBytes: remainingBytes)
        let (chunkKey, baseNonce) = try deriveStreamKeys(
            pairingSecretHex: pairingSecretHex,
            salt: salt,
            transferId: transferId,
            baseOffset: baseOffset
        )

        // Ensure destination partial file exists and has exact length == baseOffset.
        if !FileManager.default.fileExists(atPath: destinationPartURL.path) {
            guard baseOffset == 0 else {
                throw CloudCryptoError.invalidOffset("Partial file missing for baseOffset \(baseOffset)")
            }
            FileManager.default.createFile(atPath: destinationPartURL.path, contents: nil, attributes: nil)
        }

        let existingSize = (try? FileManager.default.attributesOfItem(atPath: destinationPartURL.path)[.size] as? NSNumber)?.int64Value ?? -1
        guard existingSize >= baseOffset else {
            throw CloudCryptoError.invalidOffset("Partial file size \(existingSize) is smaller than baseOffset \(baseOffset)")
        }

        // Verify prefix hash BEFORE mutating partial file if sender supplied one.
        if baseOffset > 0, let expectedPrefix = metadata.prefixSha256, !expectedPrefix.isEmpty {
            let actualPrefix = try computeFileSHA256(url: destinationPartURL, offset: 0, length: baseOffset)
            guard actualPrefix.lowercased() == expectedPrefix.lowercased() else {
                throw CloudCryptoError.prefixHashMismatch(expected: expectedPrefix, actual: actualPrefix)
            }
        }

        guard let encHandle = try? FileHandle(forReadingFrom: encryptedFileURL) else {
            throw CloudCryptoError.fileOpenFailed(encryptedFileURL.path)
        }
        defer { try? encHandle.close() }

        guard let destHandle = try? FileHandle(forWritingTo: destinationPartURL) else {
            throw CloudCryptoError.fileOpenFailed(destinationPartURL.path)
        }
        defer { try? destHandle.close() }

        // Reconcile any uncommitted trailing bytes beyond durable `baseOffset`.
        if existingSize > baseOffset {
            try destHandle.truncate(atOffset: UInt64(baseOffset))
        }
        try destHandle.seek(toOffset: UInt64(baseOffset))

        var tailHasher = SHA256()
        var totalDecrypted: Int64 = 0
        var chunkIndex: UInt32 = 0

        while chunkIndex < UInt32(expectedChunks) {
            let isFinal = (Int(chunkIndex) == expectedChunks - 1)
            let lenBytes = try encHandle.read(upToCount: 4) ?? Data()
            guard lenBytes.count == 4 else {
                throw CloudCryptoError.truncatedStream(expectedChunks: expectedChunks, actualChunks: Int(chunkIndex))
            }
            let plaintextLen = Int(lenBytes.withUnsafeBytes { $0.load(as: UInt32.self).bigEndian })
            guard plaintextLen > 0, plaintextLen <= CloudCryptoConstants.chunkSizeBytes else {
                throw CloudCryptoError.malformedChunkFrame("Invalid chunk plaintext length \(plaintextLen)")
            }

            let bodyLen = plaintextLen + CloudCryptoConstants.tagSizeBytes
            let encryptedBody = try encHandle.read(upToCount: bodyLen) ?? Data()
            guard encryptedBody.count == bodyLen else {
                throw CloudCryptoError.truncatedStream(expectedChunks: expectedChunks, actualChunks: Int(chunkIndex))
            }

            let plaintext: Data = try autoreleasepool {
                let ct = encryptedBody.prefix(plaintextLen)
                let tag = encryptedBody.suffix(CloudCryptoConstants.tagSizeBytes)
                let nonceData = deriveChunkNonce(baseNonce: baseNonce, chunkIndex: chunkIndex)
                let aad = buildChunkAAD(
                    transferId: transferId,
                    baseOffset: baseOffset,
                    remainingBytes: remainingBytes,
                    chunkIndex: chunkIndex,
                    isFinal: isFinal
                )
                do {
                    let sealed = try AES.GCM.SealedBox(
                        nonce: try AES.GCM.Nonce(data: nonceData),
                        ciphertext: ct,
                        tag: tag
                    )
                    return try AES.GCM.open(sealed, using: chunkKey, authenticating: aad)
                } catch {
                    throw CloudCryptoError.chunkDecryptionFailed(chunkIndex: Int(chunkIndex))
                }
            }

            try destHandle.write(contentsOf: plaintext)
            tailHasher.update(data: plaintext)
            totalDecrypted += Int64(plaintext.count)
            chunkIndex += 1
            onPlaintextChunkAppended?(baseOffset + totalDecrypted)
        }

        try destHandle.synchronize()

        guard totalDecrypted == remainingBytes else {
            throw CloudCryptoError.invalidOffset("Decrypted \(totalDecrypted) bytes, expected \(remainingBytes)")
        }

        let computedTailSha = dataToHex(Data(tailHasher.finalize()))
        guard computedTailSha.lowercased() == metadata.tailSha256.lowercased() else {
            throw CloudCryptoError.tailHashMismatch
        }

        // baseOffset == 0 means tail == full file, which was just verified: skip a second full read.
        let computedFullSha = baseOffset == 0
            ? computedTailSha
            : try computeFileSHA256(url: destinationPartURL, offset: 0, length: totalFileSize)
        guard computedFullSha.lowercased() == metadata.fullFileSha256.lowercased() else {
            throw CloudCryptoError.fullFileHashMismatch
        }
    }

    /// Decrypts a single 1-based pipelined CLSC1 segment file (`chunksPerSegment` chunks, default 4 MiB)
    /// and writes plaintext directly into `destinationPartURL` at its exact byte offset, fsyncing to disk.
    static func decryptAndAppendSegment(
        encryptedSegmentURL: URL,
        destinationPartURL: URL,
        transferId: String,
        pairingSecretHex: String,
        salt: Data,
        baseOffset: Int64,
        remainingBytes: Int64,
        totalFileSize: Int64,
        segmentNumber: Int,
        chunksPerSegment: Int = CloudCryptoConstants.chunksPerSegment,
        syncToDisk: Bool = true,
        onPlaintextChunkAppended: ((Int64) -> Void)? = nil
    ) throws -> Int64 {
        guard baseOffset + remainingBytes == totalFileSize else {
            throw CloudCryptoError.invalidOffset("baseOffset + remainingBytes != totalFileSize")
        }
        let (totalChunks, _) = expectedSizes(remainingBytes: remainingBytes)
        let startChunk = (segmentNumber - 1) * chunksPerSegment
        let endChunk = min(totalChunks, startChunk + chunksPerSegment)
        guard startChunk >= 0, startChunk < endChunk else {
            throw CloudCryptoError.invalidOffset("Invalid segmentNumber \(segmentNumber)")
        }

        let (chunkKey, baseNonce) = try deriveStreamKeys(
            pairingSecretHex: pairingSecretHex,
            salt: salt,
            transferId: transferId,
            baseOffset: baseOffset
        )

        let writeOffset = baseOffset + Int64(startChunk) * Int64(CloudCryptoConstants.chunkSizeBytes)
        if !FileManager.default.fileExists(atPath: destinationPartURL.path) {
            guard writeOffset == 0 else {
                throw CloudCryptoError.invalidOffset("Partial file missing at writeOffset \(writeOffset)")
            }
            FileManager.default.createFile(atPath: destinationPartURL.path, contents: nil, attributes: nil)
        }

        guard let encHandle = try? FileHandle(forReadingFrom: encryptedSegmentURL) else {
            throw CloudCryptoError.fileOpenFailed(encryptedSegmentURL.path)
        }
        defer { try? encHandle.close() }

        guard let destHandle = try? FileHandle(forWritingTo: destinationPartURL) else {
            throw CloudCryptoError.fileOpenFailed(destinationPartURL.path)
        }
        defer { try? destHandle.close() }

        try destHandle.seek(toOffset: UInt64(writeOffset))

        var segPlaintextWritten: Int64 = 0
        for idx in startChunk..<endChunk {
            let chunkIndex = UInt32(idx)
            let isFinal = (idx == totalChunks - 1)
            let lenBytes = try encHandle.read(upToCount: 4) ?? Data()
            guard lenBytes.count == 4 else {
                throw CloudCryptoError.truncatedStream(expectedChunks: endChunk - startChunk, actualChunks: idx - startChunk)
            }
            let plaintextLen = Int(lenBytes.withUnsafeBytes { $0.load(as: UInt32.self).bigEndian })
            guard plaintextLen > 0, plaintextLen <= CloudCryptoConstants.chunkSizeBytes else {
                throw CloudCryptoError.malformedChunkFrame("Invalid chunk plaintext length \(plaintextLen)")
            }

            let bodyLen = plaintextLen + CloudCryptoConstants.tagSizeBytes
            let encryptedBody = try encHandle.read(upToCount: bodyLen) ?? Data()
            guard encryptedBody.count == bodyLen else {
                throw CloudCryptoError.truncatedStream(expectedChunks: endChunk - startChunk, actualChunks: idx - startChunk)
            }

            let plaintext: Data = try autoreleasepool {
                let ct = encryptedBody.prefix(plaintextLen)
                let tag = encryptedBody.suffix(CloudCryptoConstants.tagSizeBytes)
                let nonceData = deriveChunkNonce(baseNonce: baseNonce, chunkIndex: chunkIndex)
                let aad = buildChunkAAD(
                    transferId: transferId,
                    baseOffset: baseOffset,
                    remainingBytes: remainingBytes,
                    chunkIndex: chunkIndex,
                    isFinal: isFinal
                )
                do {
                    let sealed = try AES.GCM.SealedBox(
                        nonce: try AES.GCM.Nonce(data: nonceData),
                        ciphertext: ct,
                        tag: tag
                    )
                    return try AES.GCM.open(sealed, using: chunkKey, authenticating: aad)
                } catch {
                    throw CloudCryptoError.chunkDecryptionFailed(chunkIndex: idx)
                }
            }

            try destHandle.write(contentsOf: plaintext)
            segPlaintextWritten += Int64(plaintext.count)
            onPlaintextChunkAppended?(writeOffset + segPlaintextWritten)
        }

        // fsync is optional per segment: GCM tags + the final SHA-256 protect integrity and the caller
        // only advances its durable resume marker after a sync.
        if syncToDisk {
            try destHandle.synchronize()
        }
        return writeOffset + segPlaintextWritten
    }

    /// Verifies both `tailSha256` (`[baseOffset ..< totalFileSize]`) and `fullFileSha256`
    /// (`[0 ..< totalFileSize]`) on a completed segmented download before committing to Downloads.
    static func verifyReconstructedFileIntegrity(
        partURL: URL,
        baseOffset: Int64,
        remainingBytes: Int64,
        totalFileSize: Int64,
        metadata: CloudEncryptedMetadata
    ) throws {
        // Single sequential pass: full digest over all bytes, tail digest only when baseOffset > 0
        // (when baseOffset == 0 tail == full, so no second read of the file is needed).
        guard let handle = try? FileHandle(forReadingFrom: partURL) else {
            throw CloudCryptoError.fileOpenFailed(partURL.path)
        }
        defer { try? handle.close() }

        var full = SHA256()
        var tail: SHA256? = baseOffset > 0 ? SHA256() : nil
        var pos: Int64 = 0
        while pos < totalFileSize {
            let want = Int(min(Int64(ioBufferBytes), totalFileSize - pos))
            let data: Data = try autoreleasepool {
                guard let d = try handle.read(upToCount: want), !d.isEmpty else {
                    throw CloudCryptoError.invalidOffset("Unexpected EOF while verifying file at \(pos).")
                }
                return d
            }
            full.update(data: data)
            if tail != nil, pos + Int64(data.count) > baseOffset {
                let from = pos >= baseOffset ? 0 : Int(baseOffset - pos)
                tail?.update(data: data.suffix(data.count - from))
            }
            pos += Int64(data.count)
        }
        let actualFullSha = dataToHex(Data(full.finalize()))
        let actualTailSha = tail.map { dataToHex(Data($0.finalize())) } ?? actualFullSha
        guard actualTailSha.lowercased() == metadata.tailSha256.lowercased() else {
            throw CloudCryptoError.tailHashMismatch
        }
        guard actualFullSha.lowercased() == metadata.fullFileSha256.lowercased() else {
            throw CloudCryptoError.fullFileHashMismatch
        }
    }
}

// MARK: - Device ECDSA P-256 Identity for Backend Request Signing

nonisolated enum CloudDeviceIdentity {
    private static let keychainAccount = "cloud_device_p256_private_key_v1"

    static func loadOrCreatePrivateKey() throws -> P256.Signing.PrivateKey {
        if let storedB64 = KeychainHelper.load(for: keychainAccount),
           let raw = Data(base64Encoded: storedB64),
           let key = try? P256.Signing.PrivateKey(rawRepresentation: raw) {
            return key
        }
        let fresh = P256.Signing.PrivateKey()
        let saved = KeychainHelper.save(fresh.rawRepresentation.base64EncodedString(), for: keychainAccount)
        guard saved else {
            throw CloudCryptoError.keyGenerationFailed
        }
        return fresh
    }

    static func publicKeySpkiBase64() throws -> String {
        let key = try loadOrCreatePrivateKey()
        return key.publicKey.derRepresentation.base64EncodedString()
    }

    /// Signs canonical request metadata:
    /// METHOD\nPATH\nTIMESTAMP\nNONCE\nPAIRING_ID\nDEVICE_ID\nSHA256_HEX(BODY)
    static func signRequest(
        method: String,
        path: String,
        timestampMs: String,
        nonce: String,
        pairingId: String,
        deviceId: String,
        bodyData: Data
    ) throws -> String {
        let key = try loadOrCreatePrivateKey()
        let bodyShaHex = CloudTransferCrypto.dataToHex(Data(SHA256.hash(data: bodyData)))
        let canonical = [
            method.uppercased(),
            path,
            timestampMs,
            nonce,
            pairingId,
            deviceId,
            bodyShaHex
        ].joined(separator: "\n")
        do {
            let signature = try key.signature(for: Data(canonical.utf8))
            return signature.derRepresentation.base64EncodedString()
        } catch {
            throw CloudCryptoError.signingFailed
        }
    }
}
