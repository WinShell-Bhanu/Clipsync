package com.bunty.clipsync.cloud

object Clsc1Constants {
    const val FORMAT_VERSION = 1
    const val CHUNK_SIZE_BYTES = 1_048_576 // 1 MiB plaintext
    const val NONCE_SIZE_BYTES = 12
    const val TAG_SIZE_BYTES = 16
    const val LENGTH_PREFIX_BYTES = 4
    const val CHUNK_OVERHEAD_BYTES = LENGTH_PREFIX_BYTES + TAG_SIZE_BYTES // 20
    const val ENCRYPTED_CHUNK_FRAME_BYTES = CHUNK_SIZE_BYTES + CHUNK_OVERHEAD_BYTES // 1,048,596
    const val CHUNKS_PER_SEGMENT = 4
    const val SEGMENT_SIZE_BYTES = CHUNKS_PER_SEGMENT * ENCRYPTED_CHUNK_FRAME_BYTES // 4,194,384
    const val CHUNKS_PER_MULTIPART_PART = 8
    const val MULTIPART_PART_SIZE_BYTES = CHUNKS_PER_MULTIPART_PART * ENCRYPTED_CHUNK_FRAME_BYTES // 8,388,768
    const val SALT_SIZE_BYTES = 16
    val AAD_PREFIX = "CLSC1".toByteArray(Charsets.UTF_8)
    val PAIRING_BIND_SALT = "ClipSync-CloudBind-v1".toByteArray(Charsets.UTF_8)
    val RECEIVER_META_SALT = "ClipSync-RxMeta1".toByteArray(Charsets.UTF_8)
}

data class CloudEncryptedMetadata(
    val fileName: String,
    val fullFileSha256: String,
    val tailSha256: String,
    val prefixSha256: String?,
    val isFolderArchive: Boolean
)

data class CloudReceiverCheckpointMeta(
    val durableOffset: Long,
    val prefixSha256: String?
)

data class CloudStagedPart(
    val partNumber: Int,
    val filePath: String,
    val byteSize: Long
)

data class CloudStagedEncryptionPlan(
    val transferId: String,
    val baseOffset: Long,
    val totalFileSize: Long,
    val remainingBytes: Long,
    val totalChunks: Int,
    val expectedEncryptedSize: Long,
    val saltBase64: String,
    val encryptedMetaBlob: String,
    val prefixSha256: String?,
    val tailSha256: String,
    val fullFileSha256: String,
    val stagedParts: List<CloudStagedPart>
)

data class DurableReceiveCheckpoint(
    val durableOffset: Long,
    val prefixSha256: String?,
    val alreadyCompleted: Boolean
)

data class PersistedCloudTransfer(
    val transferId: String,
    val direction: String, // "send" or "receive"
    val fileName: String,
    val sourceFilePath: String?,
    val isFolderArchive: Boolean = false,
    val totalFileSize: Long,
    val acknowledgedOffset: Long? = null,
    val freshOfflineTransfer: Boolean = false,
    val saltBase64: String? = null,
    val completedPartETags: MutableMap<Int, String> = mutableMapOf(),
    val expectedPrefixSha256: String? = null,
    val state: String,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val uploadMode: String? = null,
    val totalSegments: Int = 1,
    val completedDownloadSegments: Int = 0,
    val waitingForReconnect: Boolean = false,
    val isAutoTriggered: Boolean = false
)

// Control-plane DTOs (exact match to functions/cloudFallback.js)
data class CloudEncryptionPayloadDto(
    val formatVersion: Int,
    val chunkSize: Int,
    val saltBase64: String,
    val encryptedMetaBlob: String
)

data class CloudContinueResponse(
    val transferId: String,
    val state: String,
    val acknowledgedOffset: Long?,
    val remainingBytes: Long?,
    val offsetConfirmedByReceiver: Boolean?
)

data class CloudPartUrlDto(
    val partNumber: Int,
    val url: String,
    val expiresInSeconds: Int
)

data class CloudCreateTransferResponse(
    val transferId: String,
    val uploadMode: String,
    val acknowledgedOffset: Long,
    val remainingBytes: Long,
    val expectedEncryptedSize: Long,
    val totalParts: Int,
    val totalSegments: Int? = null,
    val chunksPerSegment: Int? = null,
    val partSizeBytes: Int,
    val uploadUrl: String?,
    val expiresInSeconds: Int?,
    val partUrls: List<CloudPartUrlDto>?
)

data class CloudMarkSegmentResponse(
    val transferId: String,
    val state: String,
    val uploadedSegments: Int,
    val totalSegments: Int
)

data class CloudSegmentDownloadUrlDto(
    val segmentNumber: Int,
    val url: String,
    val expiresInSeconds: Int,
    val expectedSize: Long
)

data class CloudSegmentDownloadResponse(
    val transferId: String,
    val state: String,
    val totalSegments: Int,
    val uploadedSegments: Int,
    val chunksPerSegment: Int,
    val totalFileSize: Long,
    val acknowledgedOffset: Long,
    val remainingBytes: Long,
    val expectedEncryptedSize: Long,
    val encryption: CloudDownloadEncryptionDto,
    val segmentUrls: List<CloudSegmentDownloadUrlDto>
)

data class CloudCompletedPartDto(val partNumber: Int, val eTag: String)

data class CloudDownloadEncryptionDto(
    val formatVersion: Int,
    val saltBase64: String,
    val chunkSize: Int,
    val baseOffset: Long,
    val remainingBytes: Long,
    val totalChunks: Int,
    val encryptedMetaBlob: String
)

data class CloudDownloadUrlResponse(
    val transferId: String,
    val downloadUrl: String,
    val expiresInSeconds: Int,
    val totalFileSize: Long,
    val acknowledgedOffset: Long,
    val remainingBytes: Long,
    val expectedEncryptedSize: Long,
    val encryption: CloudDownloadEncryptionDto
)

// Matches POST /v1/getQuotaStatus in functions/cloudFallback.js.
// Fields are nullable/defaulted safely so Gson never crashes if the server omits a field.
data class CloudQuotaStatusResponse(
    val date: String = "",
    val dailyLimit: Long = 1_073_741_824L,
    val bytesUsed: Long = 0L,
    val bytesReserved: Long = 0L,
    val remainingAllowance: Long = 1_073_741_824L,
    val resetAtUtc: String = ""
)

data class CloudQuotaErrorDetails(
    val dailyLimit: Long?,
    val bytesUsed: Long?,
    val bytesReserved: Long?,
    val remainingAllowance: Long?,
    val requiredBytes: Long?,
    val resetAtUtc: String?,
    val authoritativeOffset: Long?
)

class CloudApiException(
    val status: Int,
    val code: String,
    override val message: String,
    val details: CloudQuotaErrorDetails? = null
) : Exception(message)
