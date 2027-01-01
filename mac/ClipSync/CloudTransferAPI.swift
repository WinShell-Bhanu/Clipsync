import Foundation
import os

// MARK: - Control Plane DTOs

nonisolated struct CloudEncryptionPayloadDTO: Codable, Sendable {
    let formatVersion: Int
    let chunkSize: Int
    let saltBase64: String
    let encryptedMetaBlob: String
}

nonisolated struct CloudRegisterDeviceResponse: Codable, Sendable {
    let registered: Bool
    let pairingId: String
    let deviceId: String
    let role: String
}

nonisolated struct CloudContinueResponse: Codable, Sendable {
    let transferId: String
    let state: String
    let acknowledgedOffset: Int64?
    let remainingBytes: Int64?
    let offsetConfirmedByReceiver: Bool?
}

nonisolated struct CloudPartURLDTO: Codable, Sendable {
    let partNumber: Int
    let url: String
    let expiresInSeconds: Int
}

nonisolated struct CloudCreateTransferResponse: Codable, Sendable {
    let transferId: String
    let uploadMode: String
    let acknowledgedOffset: Int64
    let remainingBytes: Int64
    let expectedEncryptedSize: Int64
    let totalParts: Int
    let totalSegments: Int?
    let chunksPerSegment: Int?
    let partSizeBytes: Int
    let uploadUrl: String?
    let expiresInSeconds: Int?
    let partUrls: [CloudPartURLDTO]?
}

nonisolated struct CloudMarkSegmentResponse: Codable, Sendable {
    let transferId: String
    let state: String
    let uploadedSegments: Int
    let totalSegments: Int
}

nonisolated struct CloudSegmentDownloadURLDTO: Codable, Sendable {
    let segmentNumber: Int
    let url: String
    let expiresInSeconds: Int
    let expectedSize: Int64
}

nonisolated struct CloudSegmentDownloadResponse: Codable, Sendable {
    let transferId: String
    let state: String
    let totalSegments: Int
    let uploadedSegments: Int
    let chunksPerSegment: Int
    let totalFileSize: Int64
    let acknowledgedOffset: Int64
    let remainingBytes: Int64
    let expectedEncryptedSize: Int64
    let encryption: CloudDownloadEncryptionDTO
    let segmentUrls: [CloudSegmentDownloadURLDTO]
}

nonisolated struct CloudSingleUploadURLResponse: Codable, Sendable {
    let transferId: String
    let uploadUrl: String
    let expiresInSeconds: Int
    let expectedEncryptedSize: Int64
}

nonisolated struct CloudPartURLsResponse: Codable, Sendable {
    let transferId: String
    let partUrls: [CloudPartURLDTO]
}

nonisolated struct CloudCompletedPartDTO: Codable, Sendable {
    let partNumber: Int
    let eTag: String
}

nonisolated struct CloudCompleteUploadResponse: Codable, Sendable {
    let transferId: String
    let state: String
    let expectedEncryptedSize: Int64
}

nonisolated struct CloudDownloadEncryptionDTO: Codable, Sendable {
    let formatVersion: Int
    let kdf: String?
    let cipher: String?
    let saltBase64: String
    let chunkSize: Int
    let baseOffset: Int64
    let remainingBytes: Int64
    let totalChunks: Int
    let encryptedMetaBlob: String
}

nonisolated struct CloudDownloadURLResponse: Codable, Sendable {
    let transferId: String
    let downloadUrl: String
    let expiresInSeconds: Int
    let totalFileSize: Int64
    let acknowledgedOffset: Int64
    let remainingBytes: Int64
    let expectedEncryptedSize: Int64
    let encryption: CloudDownloadEncryptionDTO
}

nonisolated struct CloudAckReceiptResponse: Codable, Sendable {
    let transferId: String
    let state: String
    let objectDeleted: Bool
}

nonisolated struct CloudCancelResponse: Codable, Sendable {
    let transferId: String
    let state: String
    let objectDeleted: Bool
}

nonisolated struct CloudQuotaStatusResponse: Codable, Sendable {
    let date: String
    let dailyLimit: Int64
    let bytesUsed: Int64
    let bytesReserved: Int64
    let remainingAllowance: Int64
    let resetAtUtc: String
}

nonisolated struct CloudAPIErrorEnvelope: Codable, Sendable {
    struct ErrorDetail: Codable, Sendable {
        let code: String
        let message: String
        let details: CloudQuotaErrorDetails?
    }
    let error: ErrorDetail
}

nonisolated struct CloudQuotaErrorDetails: Codable, Sendable {
    let dailyLimit: Int64?
    let bytesUsed: Int64?
    let bytesReserved: Int64?
    let remainingAllowance: Int64?
    let requiredBytes: Int64?
    let resetAtUtc: String?
    let authoritativeOffset: Int64?
}

nonisolated enum CloudAPIError: LocalizedError {
    case missingCredentials(String)
    case httpError(status: Int, code: String, message: String, details: CloudQuotaErrorDetails?)
    case invalidResponse
    case uploadFailed(status: Int)
    case downloadFailed(status: Int)
    case missingETag

    var code: String {
        switch self {
        case .httpError(_, let code, _, _): return code
        case .missingCredentials: return "MISSING_CREDENTIALS"
        case .invalidResponse: return "INVALID_RESPONSE"
        case .uploadFailed: return "R2_UPLOAD_FAILED"
        case .downloadFailed: return "R2_DOWNLOAD_FAILED"
        case .missingETag: return "MISSING_ETAG"
        }
    }

    var errorDescription: String? {
        switch self {
        case .missingCredentials(let detail):
            return detail
        case .httpError(_, let code, let message, let details):
            if code == "QUOTA_EXCEEDED" {
                let remainingMB = Double(details?.remainingAllowance ?? 0) / 1_048_576.0
                return String(format: "Daily 1 GiB cloud allowance reached (%.1f MB left today). Choose Later on WiFi.", remainingMB)
            }
            return message
        case .invalidResponse:
            return "Invalid response from ClipSync cloud service."
        case .uploadFailed(let status):
            return "Cloud storage upload failed (HTTP \(status))."
        case .downloadFailed(let status):
            return "Cloud storage download failed (HTTP \(status))."
        case .missingETag:
            return "Cloud storage did not return a part ETag."
        }
    }
}

// MARK: - Progress Delegate for File-Backed URLSession Upload & Range-Resumable Download

nonisolated private final class UploadProgressDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private var onProgress: ((Int64, Int64) -> Void)?
    private var lastReportTime: TimeInterval = 0

    init(onProgress: ((Int64, Int64) -> Void)?) {
        self.onProgress = onProgress
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didSendBodyData bytesSent: Int64,
        totalBytesSent: Int64,
        totalBytesExpectedToSend: Int64
    ) {
        let now = Date().timeIntervalSince1970
        lock.lock()
        let shouldReport = (now - lastReportTime >= 0.25) || (totalBytesSent >= totalBytesExpectedToSend)
        if shouldReport { lastReportTime = now }
        let cb = onProgress
        lock.unlock()
        if shouldReport {
            cb?(totalBytesSent, totalBytesExpectedToSend)
        }
    }
}

/// High-throughput chunked `URLSessionDataDelegate` that streams raw OS network `Data` chunks
/// directly to disk with HTTP `Range` resumption (100x faster than byte-by-byte `URLSession.bytes`).
nonisolated private final class RangeDownloadDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let destinationURL: URL
    private let expectedSize: Int64
    private let initialExistingBytes: Int64
    private let includeFsync: Bool
    private let onBytesWritten: ((Int64) -> Void)?

    private let lock = NSLock()
    private var fileHandle: FileHandle?
    private var totalWritten: Int64 = 0
    private var lastReportTime: TimeInterval = 0
    private var httpStatusCode: Int = 0
    private var writeError: Error?
    private var continuation: CheckedContinuation<Void, Error>?
    private var didResume = false

    init(
        destinationURL: URL,
        expectedSize: Int64,
        existingBytes: Int64,
        includeFsync: Bool = false,
        onBytesWritten: ((Int64) -> Void)?
    ) {
        self.destinationURL = destinationURL
        self.expectedSize = expectedSize
        self.initialExistingBytes = existingBytes
        self.includeFsync = includeFsync
        self.totalWritten = existingBytes
        self.onBytesWritten = onBytesWritten
    }

    func setContinuation(_ cont: CheckedContinuation<Void, Error>) {
        lock.lock()
        self.continuation = cont
        lock.unlock()
    }

    private func finish(with result: Result<Void, Error>) {
        lock.lock()
        if didResume {
            lock.unlock()
            return
        }
        didResume = true
        let handle = fileHandle
        fileHandle = nil
        let cont = continuation
        continuation = nil
        lock.unlock()

        if includeFsync {
            try? handle?.synchronize()
        }
        try? handle?.close()
        cont?.resume(with: result)
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard let http = response as? HTTPURLResponse else {
            lock.lock()
            writeError = CloudAPIError.invalidResponse
            lock.unlock()
            completionHandler(.cancel)
            return
        }

        let status = http.statusCode
        let isPartial = (status == 206)
        guard status == 200 || isPartial else {
            lock.lock()
            httpStatusCode = status
            writeError = CloudAPIError.downloadFailed(status: status)
            lock.unlock()
            completionHandler(.cancel)
            return
        }

        // Verify Content-Range matches the requested byte offset on 206 responses
        // so a misaligned proxy/edge response never appends at the wrong offset.
        var verifiedPartial = isPartial && initialExistingBytes > 0
        if verifiedPartial {
            let contentRange = http.value(forHTTPHeaderField: "Content-Range") ?? ""
            if !contentRange.hasPrefix("bytes \(initialExistingBytes)-") {
                verifiedPartial = false
            }
        }

        do {
            let startOffset = verifiedPartial ? initialExistingBytes : 0
            if startOffset == 0 || !FileManager.default.fileExists(atPath: destinationURL.path) {
                FileManager.default.createFile(atPath: destinationURL.path, contents: nil, attributes: nil)
            }
            let handle = try FileHandle(forWritingTo: destinationURL)
            if startOffset > 0 {
                try handle.seek(toOffset: UInt64(startOffset))
            } else {
                try handle.truncate(atOffset: 0)
            }
            lock.lock()
            httpStatusCode = status
            fileHandle = handle
            totalWritten = startOffset
            lastReportTime = 0
            lock.unlock()
            completionHandler(.allow)
        } catch {
            lock.lock()
            writeError = error
            lock.unlock()
            completionHandler(.cancel)
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        lock.lock()
        guard writeError == nil, let handle = fileHandle else {
            lock.unlock()
            return
        }
        do {
            try handle.write(contentsOf: data)
            totalWritten += Int64(data.count)
            let now = Date().timeIntervalSince1970
            let shouldReport = (now - lastReportTime >= 0.25) || (totalWritten >= expectedSize)
            let reported = totalWritten
            if shouldReport {
                lastReportTime = now
            }
            lock.unlock()
            if shouldReport {
                onBytesWritten?(reported)
            }
        } catch {
            writeError = error
            lock.unlock()
            dataTask.cancel()
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock()
        let recordedErr = writeError
        let written = totalWritten
        let status = httpStatusCode
        lock.unlock()

        if let recordedErr {
            finish(with: .failure(recordedErr))
            return
        }
        if let error {
            finish(with: .failure(error))
            return
        }
        if written != expectedSize {
            finish(with: .failure(CloudAPIError.downloadFailed(status: status)))
            return
        }
        onBytesWritten?(written)
        finish(with: .success(()))
    }
}

/// Multiplexes concurrent downloads over one persistent URLSession to reuse TCP/TLS connections.
nonisolated private final class DownloadSessionRouter: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private var delegates: [Int: RangeDownloadDelegate] = [:]

    func register(_ delegate: RangeDownloadDelegate, for task: URLSessionTask) {
        lock.lock()
        delegates[task.taskIdentifier] = delegate
        lock.unlock()
    }

    private func delegate(for task: URLSessionTask) -> RangeDownloadDelegate? {
        lock.lock()
        defer { lock.unlock() }
        return delegates[task.taskIdentifier]
    }

    private func removeDelegate(for task: URLSessionTask) -> RangeDownloadDelegate? {
        lock.lock()
        defer { lock.unlock() }
        return delegates.removeValue(forKey: task.taskIdentifier)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse, completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard let d = delegate(for: dataTask) else {
            completionHandler(.cancel)
            return
        }
        d.urlSession(session, dataTask: dataTask, didReceive: response, completionHandler: completionHandler)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        delegate(for: dataTask)?.urlSession(session, dataTask: dataTask, didReceive: data)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        removeDelegate(for: task)?.urlSession(session, task: task, didCompleteWithError: error)
    }
}

// MARK: - Cloud Transfer HTTPS Client (Control Plane + Direct R2 Data Plane)

nonisolated final class CloudTransferAPI: Sendable {
    static let shared = CloudTransferAPI()

    private let logger = Logger(subsystem: "com.OP.ClipSync", category: "CloudTransferAPI")
    private let controlSession: URLSession
    private let dataSession: URLSession
    private let downloadRouter: DownloadSessionRouter
    private let downloadSession: URLSession

    private init() {
        let controlConfig = URLSessionConfiguration.ephemeral
        controlConfig.timeoutIntervalForRequest = 30
        controlConfig.timeoutIntervalForResource = 60
        controlConfig.waitsForConnectivity = false
        controlConfig.httpMaximumConnectionsPerHost = 4
        self.controlSession = URLSession(configuration: controlConfig)

        let dataConfig = URLSessionConfiguration.default
        dataConfig.timeoutIntervalForRequest = 60
        dataConfig.timeoutIntervalForResource = 600
        dataConfig.waitsForConnectivity = false
        dataConfig.httpMaximumConnectionsPerHost = 6
        dataConfig.requestCachePolicy = .reloadIgnoringLocalCacheData
        dataConfig.urlCache = nil
        self.dataSession = URLSession(configuration: dataConfig)

        let router = DownloadSessionRouter()
        self.downloadRouter = router
        let dlConfig = URLSessionConfiguration.default
        dlConfig.timeoutIntervalForRequest = 60
        dlConfig.timeoutIntervalForResource = 600
        dlConfig.waitsForConnectivity = false
        dlConfig.httpMaximumConnectionsPerHost = 6
        dlConfig.requestCachePolicy = .reloadIgnoringLocalCacheData
        dlConfig.urlCache = nil
        self.downloadSession = URLSession(configuration: dlConfig, delegate: router, delegateQueue: nil)
    }

    private func resolveBaseURL() -> URL {
        let region = UserDefaults.standard.string(forKey: "server_region") ?? RegionConfig.REGION_INDIA
        return RegionConfig.cloudTransferBaseURL(for: region)
    }

    // MARK: - Signed Control-Plane Requests

    func registerDevice(pairingId: String, deviceId: String, pairingSecretHex: String) async throws -> CloudRegisterDeviceResponse {
        let publicKeySpki = try CloudDeviceIdentity.publicKeySpkiBase64()
        let pairingProofHex = try CloudTransferCrypto.derivePairingProofHex(
            pairingSecretHex: pairingSecretHex,
            pairingId: pairingId
        )
        struct Body: Encodable {
            let publicKeySpkiBase64: String
            let pairingProofHex: String
            let role: String
        }
        return try await postSigned(
            path: "/v1/registerDevice",
            pairingId: pairingId,
            deviceId: deviceId,
            pairingSecretHex: pairingSecretHex,
            body: Body(publicKeySpkiBase64: publicKeySpki, pairingProofHex: pairingProofHex, role: "mac"),
            allowAutoRegister: false
        )
    }

    func requestCloudContinue(
        pairingId: String,
        deviceId: String,
        pairingSecretHex: String,
        transferId: String,
        callerRole: String,
        totalFileSize: Int64,
        acknowledgedOffset: Int64? = nil,
        encryptedReceiverMeta: String? = nil,
        freshOfflineTransfer: Bool = false
    ) async throws -> CloudContinueResponse {
        struct Body: Encodable {
            let transferId: String
            let callerRole: String
            let totalFileSize: Int64
            let acknowledgedOffset: Int64?
            let encryptedReceiverMeta: String?
            let freshOfflineTransfer: Bool
        }
        return try await postSigned(
            path: "/v1/requestCloudContinue",
            pairingId: pairingId,
            deviceId: deviceId,
            pairingSecretHex: pairingSecretHex,
            body: Body(
                transferId: transferId,
                callerRole: callerRole,
                totalFileSize: totalFileSize,
                acknowledgedOffset: acknowledgedOffset,
                encryptedReceiverMeta: encryptedReceiverMeta,
                freshOfflineTransfer: freshOfflineTransfer
            ),
            allowAutoRegister: true
        )
    }

    func confirmReceiverOffset(
        pairingId: String,
        deviceId: String,
        pairingSecretHex: String,
        transferId: String,
        totalFileSize: Int64,
        acknowledgedOffset: Int64,
        encryptedReceiverMeta: String?
    ) async throws -> CloudContinueResponse {
        struct Body: Encodable {
            let transferId: String
            let totalFileSize: Int64
            let acknowledgedOffset: Int64
            let encryptedReceiverMeta: String?
        }
        return try await postSigned(
            path: "/v1/confirmReceiverOffset",
            pairingId: pairingId,
            deviceId: deviceId,
            pairingSecretHex: pairingSecretHex,
            body: Body(
                transferId: transferId,
                totalFileSize: totalFileSize,
                acknowledgedOffset: acknowledgedOffset,
                encryptedReceiverMeta: encryptedReceiverMeta
            ),
            allowAutoRegister: true
        )
    }

    func createCloudTransfer(
        pairingId: String,
        deviceId: String,
        pairingSecretHex: String,
        transferId: String,
        totalFileSize: Int64,
        acknowledgedOffset: Int64,
        freshOfflineTransfer: Bool,
        encryption: CloudEncryptionPayloadDTO
    ) async throws -> CloudCreateTransferResponse {
        struct Body: Encodable {
            let transferId: String
            let totalFileSize: Int64
            let acknowledgedOffset: Int64
            let freshOfflineTransfer: Bool
            let encryption: CloudEncryptionPayloadDTO
        }
        return try await postSigned(
            path: "/v1/createCloudTransfer",
            pairingId: pairingId,
            deviceId: deviceId,
            pairingSecretHex: pairingSecretHex,
            body: Body(
                transferId: transferId,
                totalFileSize: totalFileSize,
                acknowledgedOffset: acknowledgedOffset,
                freshOfflineTransfer: freshOfflineTransfer,
                encryption: encryption
            ),
            allowAutoRegister: true
        )
    }

    func getUploadUrl(
        pairingId: String,
        deviceId: String,
        pairingSecretHex: String,
        transferId: String
    ) async throws -> CloudSingleUploadURLResponse {
        struct Body: Encodable { let transferId: String }
        return try await postSigned(
            path: "/v1/getUploadUrl",
            pairingId: pairingId,
            deviceId: deviceId,
            pairingSecretHex: pairingSecretHex,
            body: Body(transferId: transferId),
            allowAutoRegister: true
        )
    }

    func getUploadPartUrls(
        pairingId: String,
        deviceId: String,
        pairingSecretHex: String,
        transferId: String,
        partNumbers: [Int]
    ) async throws -> CloudPartURLsResponse {
        struct Body: Encodable {
            let transferId: String
            let partNumbers: [Int]
        }
        return try await postSigned(
            path: "/v1/getUploadPartUrls",
            pairingId: pairingId,
            deviceId: deviceId,
            pairingSecretHex: pairingSecretHex,
            body: Body(transferId: transferId, partNumbers: partNumbers),
            allowAutoRegister: true
        )
    }

    func getSegmentUploadUrls(
        pairingId: String,
        deviceId: String,
        pairingSecretHex: String,
        transferId: String,
        segmentNumbers: [Int]
    ) async throws -> CloudPartURLsResponse {
        struct Body: Encodable {
            let transferId: String
            let segmentNumbers: [Int]
        }
        return try await postSigned(
            path: "/v1/getSegmentUploadUrls",
            pairingId: pairingId,
            deviceId: deviceId,
            pairingSecretHex: pairingSecretHex,
            body: Body(transferId: transferId, segmentNumbers: segmentNumbers),
            allowAutoRegister: true
        )
    }

    func markSegmentUploaded(
        pairingId: String,
        deviceId: String,
        pairingSecretHex: String,
        transferId: String,
        segmentNumber: Int
    ) async throws -> CloudMarkSegmentResponse {
        struct Body: Encodable {
            let transferId: String
            let segmentNumber: Int
        }
        return try await postSigned(
            path: "/v1/markSegmentUploaded",
            pairingId: pairingId,
            deviceId: deviceId,
            pairingSecretHex: pairingSecretHex,
            body: Body(transferId: transferId, segmentNumber: segmentNumber),
            allowAutoRegister: true
        )
    }

    func getSegmentDownloadUrls(
        pairingId: String,
        deviceId: String,
        pairingSecretHex: String,
        transferId: String,
        segmentNumbers: [Int]
    ) async throws -> CloudSegmentDownloadResponse {
        struct Body: Encodable {
            let transferId: String
            let segmentNumbers: [Int]
        }
        return try await postSigned(
            path: "/v1/getSegmentDownloadUrls",
            pairingId: pairingId,
            deviceId: deviceId,
            pairingSecretHex: pairingSecretHex,
            body: Body(transferId: transferId, segmentNumbers: segmentNumbers),
            allowAutoRegister: true
        )
    }

    func completeCloudUpload(
        pairingId: String,
        deviceId: String,
        pairingSecretHex: String,
        transferId: String,
        parts: [CloudCompletedPartDTO]?
    ) async throws -> CloudCompleteUploadResponse {
        struct Body: Encodable {
            let transferId: String
            let parts: [CloudCompletedPartDTO]?
        }
        return try await postSigned(
            path: "/v1/completeCloudUpload",
            pairingId: pairingId,
            deviceId: deviceId,
            pairingSecretHex: pairingSecretHex,
            body: Body(transferId: transferId, parts: parts),
            allowAutoRegister: true
        )
    }

    func getDownloadUrl(
        pairingId: String,
        deviceId: String,
        pairingSecretHex: String,
        transferId: String
    ) async throws -> CloudDownloadURLResponse {
        struct Body: Encodable { let transferId: String }
        return try await postSigned(
            path: "/v1/getDownloadUrl",
            pairingId: pairingId,
            deviceId: deviceId,
            pairingSecretHex: pairingSecretHex,
            body: Body(transferId: transferId),
            allowAutoRegister: true
        )
    }

    func acknowledgeCloudReceipt(
        pairingId: String,
        deviceId: String,
        pairingSecretHex: String,
        transferId: String
    ) async throws -> CloudAckReceiptResponse {
        struct Body: Encodable { let transferId: String }
        return try await postSigned(
            path: "/v1/acknowledgeCloudReceipt",
            pairingId: pairingId,
            deviceId: deviceId,
            pairingSecretHex: pairingSecretHex,
            body: Body(transferId: transferId),
            allowAutoRegister: true
        )
    }

    func cancelCloudTransfer(
        pairingId: String,
        deviceId: String,
        pairingSecretHex: String,
        transferId: String,
        reason: String
    ) async throws -> CloudCancelResponse {
        struct Body: Encodable {
            let transferId: String
            let reason: String
        }
        return try await postSigned(
            path: "/v1/cancelCloudTransfer",
            pairingId: pairingId,
            deviceId: deviceId,
            pairingSecretHex: pairingSecretHex,
            body: Body(transferId: transferId, reason: reason),
            allowAutoRegister: true
        )
    }

    func getQuotaStatus(
        pairingId: String,
        deviceId: String,
        pairingSecretHex: String
    ) async throws -> CloudQuotaStatusResponse {
        struct Body: Encodable {}
        return try await postSigned(
            path: "/v1/getQuotaStatus",
            pairingId: pairingId,
            deviceId: deviceId,
            pairingSecretHex: pairingSecretHex,
            body: Body(),
            allowAutoRegister: true
        )
    }

    private func postSigned<Req: Encodable, Res: Decodable>(
        path: String,
        pairingId: String,
        deviceId: String,
        pairingSecretHex: String,
        body: Req,
        allowAutoRegister: Bool
    ) async throws -> Res {
        do {
            return try await executeSignedPost(
                path: path,
                pairingId: pairingId,
                deviceId: deviceId,
                body: body
            )
        } catch let err as CloudAPIError {
            if allowAutoRegister, err.code == "DEVICE_NOT_REGISTERED" {
                logger.info("Auto-registering macOS cloud device key for pairing")
                _ = try await registerDevice(
                    pairingId: pairingId,
                    deviceId: deviceId,
                    pairingSecretHex: pairingSecretHex
                )
                return try await executeSignedPost(
                    path: path,
                    pairingId: pairingId,
                    deviceId: deviceId,
                    body: body
                )
            }
            throw err
        }
    }

    private func executeSignedPost<Req: Encodable, Res: Decodable>(
        path: String,
        pairingId: String,
        deviceId: String,
        body: Req
    ) async throws -> Res {
        let baseURL = resolveBaseURL()
        let trimmedPath = path.hasPrefix("/") ? String(path.dropFirst()) : path
        let url = baseURL.appendingPathComponent(trimmedPath)
        let bodyData = try JSONEncoder().encode(body)

        let timestampMs = String(Int64(Date().timeIntervalSince1970 * 1000))
        let nonce = UUID().uuidString
        let signature = try CloudDeviceIdentity.signRequest(
            method: "POST",
            path: path,
            timestampMs: timestampMs,
            nonce: nonce,
            pairingId: pairingId,
            deviceId: deviceId,
            bodyData: bodyData
        )

        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.httpBody = bodyData
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue(pairingId, forHTTPHeaderField: "X-ClipSync-Pairing-Id")
        request.setValue(deviceId, forHTTPHeaderField: "X-ClipSync-Device-Id")
        request.setValue(timestampMs, forHTTPHeaderField: "X-ClipSync-Timestamp")
        request.setValue(nonce, forHTTPHeaderField: "X-ClipSync-Nonce")
        request.setValue(signature, forHTTPHeaderField: "X-ClipSync-Signature")

        let (data, response) = try await controlSession.data(for: request)
        guard let http = response as? HTTPURLResponse else {
            throw CloudAPIError.invalidResponse
        }

        guard (200...299).contains(http.statusCode) else {
            if let envelope = try? JSONDecoder().decode(CloudAPIErrorEnvelope.self, from: data) {
                throw CloudAPIError.httpError(
                    status: http.statusCode,
                    code: envelope.error.code,
                    message: envelope.error.message,
                    details: envelope.error.details
                )
            }
            throw CloudAPIError.httpError(
                status: http.statusCode,
                code: "HTTP_\(http.statusCode)",
                message: "Cloud transfer request failed (HTTP \(http.statusCode)).",
                details: nil
            )
        }

        return try JSONDecoder().decode(Res.self, from: data)
    }

    // MARK: - Direct R2 Data Plane (File-Backed PUT + Range-Resumable Streaming GET)

    /// Uploads a staged encrypted file directly to an R2 presigned PUT URL (never logs URL).
    func uploadStagedFileToR2(
        fileURL: URL,
        presignedURLString: String,
        contentType: String? = "application/octet-stream",
        onProgress: ((Int64, Int64) -> Void)? = nil
    ) async throws -> String {
        guard let url = URL(string: presignedURLString) else {
            throw CloudAPIError.invalidResponse
        }
        var request = URLRequest(url: url)
        request.httpMethod = "PUT"
        if let contentType {
            request.setValue(contentType, forHTTPHeaderField: "Content-Type")
        }

        let delegate = UploadProgressDelegate(onProgress: onProgress)
        let (responseData, response) = try await dataSession.upload(for: request, fromFile: fileURL, delegate: delegate)
        guard let http = response as? HTTPURLResponse else {
            throw CloudAPIError.invalidResponse
        }
        guard (200...299).contains(http.statusCode) else {
            let errBody = String(data: responseData.prefix(400), encoding: .utf8) ?? ""
            logger.error("R2 upload failed HTTP \(http.statusCode): \(errBody, privacy: .public)")
            throw CloudAPIError.uploadFailed(status: http.statusCode)
        }
        let eTag = http.value(forHTTPHeaderField: "ETag") ?? http.value(forHTTPHeaderField: "Etag") ?? ""
        return eTag
    }

    /// Streams an encrypted object from an R2 presigned GET URL directly to disk with
    /// HTTP Range resumption so downloads survive mid-stream disconnects without restarting.
    func downloadFromR2WithRangeResume(
        presignedURLString: String,
        destinationURL: URL,
        expectedSize: Int64,
        onBytesWritten: ((Int64) -> Void)? = nil
    ) async throws {
        guard let url = URL(string: presignedURLString) else {
            throw CloudAPIError.invalidResponse
        }

        var existingBytes: Int64 = 0
        if FileManager.default.fileExists(atPath: destinationURL.path),
           let attrs = try? FileManager.default.attributesOfItem(atPath: destinationURL.path),
           let size = (attrs[.size] as? NSNumber)?.int64Value {
            if size == expectedSize {
                onBytesWritten?(expectedSize)
                return
            } else if size > expectedSize {
                try? FileManager.default.removeItem(at: destinationURL)
                existingBytes = 0
            } else {
                existingBytes = size
            }
        }

        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        if existingBytes > 0 {
            request.setValue("bytes=\(existingBytes)-", forHTTPHeaderField: "Range")
        }

        let delegate = RangeDownloadDelegate(
            destinationURL: destinationURL,
            expectedSize: expectedSize,
            existingBytes: existingBytes,
            includeFsync: false,
            onBytesWritten: onBytesWritten
        )
        let task = downloadSession.dataTask(with: request)
        downloadRouter.register(delegate, for: task)

        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                delegate.setContinuation(continuation)
                task.resume()
            }
        } onCancel: {
            task.cancel()
        }
    }
}
