package com.bunty.clipsync.cloud

import android.content.Context
import com.bunty.clipsync.DeviceManager
import com.bunty.clipsync.RegionConfig
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object CloudTransferApi {
    private val gson = Gson()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val octetMediaType = "application/octet-stream".toMediaType()

    private val controlClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()

    private val dataClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
        .retryOnConnectionFailure(true)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    private suspend fun Call.awaitResponse(): Response =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        response.close()
                    }
                }
            })
        }

    private suspend fun optionalFirebaseIdToken(context: Context): String? {
        return try {
            val region = DeviceManager.getTargetRegion(context)
            val auth = if (region == RegionConfig.REGION_US) {
                FirebaseAuth.getInstance(FirebaseApp.getInstance("ClipSyncUS"))
            } else {
                FirebaseAuth.getInstance()
            }
            auth.currentUser?.getIdToken(false)?.await()?.token
        } catch (_: Exception) {
            null
        }
    }

    // Fetches server-authoritative daily R2 cloud usage for this pairing.
    // Reuses postSigned(...) so HMAC/ECDSA signature headers and auto-registration work identically.
    suspend fun getQuotaStatus(context: Context): CloudQuotaStatusResponse {
        return postSigned(
            context = context,
            path = "/v1/getQuotaStatus",
            payload = emptyMap<String, Any>(),
            responseClass = CloudQuotaStatusResponse::class.java
        )
    }

    suspend fun <T> postSigned(
        context: Context,
        path: String,
        payload: Any,
        responseClass: Class<T>,
        allowAutoRegister: Boolean = true
    ): T {
        return try {
            executeSignedPost(context, path, payload, responseClass)
        } catch (e: CloudApiException) {
            if (allowAutoRegister && e.code == "DEVICE_NOT_REGISTERED") {
                registerDevice(context)
                executeSignedPost(context, path, payload, responseClass)
            } else {
                throw e
            }
        }
    }

    suspend fun registerDevice(context: Context) {
        val pairingId = DeviceManager.getPairingId(context)
            ?: throw CloudApiException(400, "NOT_PAIRED", "Device is not paired.")
        val secretHex = DeviceManager.getEncryptionKey(context)
            ?: throw CloudApiException(400, "MISSING_KEY", "Missing pairing encryption key.")
        val body = mapOf(
            "publicKeySpkiBase64" to CloudDeviceIdentity.getPublicKeySpkiBase64(),
            "pairingProofHex" to CloudTransferCrypto.derivePairingProofHex(secretHex, pairingId),
            "role" to "android",
            "peerDeviceId" to (DeviceManager.getPairedMacDeviceId(context) ?: "")
        )
        executeSignedPost(context, "/v1/registerDevice", body, JsonObject::class.java)
    }

    private suspend fun <T> executeSignedPost(
        context: Context,
        path: String,
        payload: Any,
        responseClass: Class<T>
    ): T = withContext(Dispatchers.IO) {
        val pairingId = DeviceManager.getPairingId(context)
            ?: throw CloudApiException(400, "NOT_PAIRED", "Device is not paired.")
        val deviceId = DeviceManager.getDeviceId(context)
        val region = DeviceManager.getTargetRegion(context)
        val baseUrl = RegionConfig.getCloudTransferBaseUrl(region).trimEnd('/')
        val bodyJson = gson.toJson(payload)
        val bodyBytes = bodyJson.toByteArray(Charsets.UTF_8)

        val timestampMs = System.currentTimeMillis().toString()
        val nonce = UUID.randomUUID().toString()
        val signature = CloudDeviceIdentity.signRequest(
            method = "POST",
            path = path,
            timestampMs = timestampMs,
            nonce = nonce,
            pairingId = pairingId,
            deviceId = deviceId,
            bodyBytes = bodyBytes
        )

        val reqBuilder = Request.Builder()
            .url("$baseUrl$path")
            .post(bodyBytes.toRequestBody(jsonMediaType))
            .header("Content-Type", "application/json")
            .header("X-ClipSync-Pairing-Id", pairingId)
            .header("X-ClipSync-Device-Id", deviceId)
            .header("X-ClipSync-Timestamp", timestampMs)
            .header("X-ClipSync-Nonce", nonce)
            .header("X-ClipSync-Signature", signature)

        optionalFirebaseIdToken(context)?.let { token ->
            reqBuilder.header("Authorization", "Bearer $token")
        }

        controlClient.newCall(reqBuilder.build()).awaitResponse().use { resp ->
            val respBody = resp.body.string()
            if (!resp.isSuccessful) {
                val parsed = runCatching { JSONObject(respBody).optJSONObject("error") }.getOrNull()
                val code = parsed?.optString("code")?.ifEmpty { null } ?: "HTTP_${resp.code}"
                val msg = parsed?.optString("message")?.ifEmpty { null }
                    ?: "Cloud transfer request failed (HTTP ${resp.code})"
                val details = parsed?.optJSONObject("details")?.let {
                    gson.fromJson(it.toString(), CloudQuotaErrorDetails::class.java)
                }
                throw CloudApiException(resp.code, code, msg, details)
            }
            gson.fromJson(respBody, responseClass)
        }
    }

    /** Direct file-backed PUT to R2 presigned URL (returns ETag). */
    suspend fun uploadStagedFileToR2(
        file: File,
        presignedUrl: String,
        includeContentType: Boolean,
        onBytesSent: (Long, Long) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val jobContext = currentCoroutineContext()
        val totalLength = file.length()
        val body = object : RequestBody() {
            override fun contentType(): MediaType? = if (includeContentType) octetMediaType else null
            override fun contentLength(): Long = totalLength
            override fun writeTo(sink: BufferedSink) {
                val buf = ByteArray(256 * 1024)
                var sent = 0L
                FileInputStream(file).use { fis ->
                    while (true) {
                        jobContext.ensureActive()
                        val read = fis.read(buf)
                        if (read <= 0) break
                        sink.write(buf, 0, read)
                        sent += read
                        onBytesSent(sent, totalLength)
                    }
                }
            }
        }
        val req = Request.Builder().url(presignedUrl).put(body).build()
        dataClient.newCall(req).awaitResponse().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = runCatching { resp.body.string().take(400) }.getOrDefault("")
                android.util.Log.e("CloudTransferApi", "R2 upload failed HTTP ${resp.code}: $errBody")
                throw CloudApiException(resp.code, "R2_UPLOAD_FAILED", "R2 upload failed (HTTP ${resp.code})")
            }
            resp.header("ETag") ?: resp.header("Etag") ?: ""
        }
    }

    /** Direct Range-resumable streaming GET from R2 presigned URL directly to disk. */
    suspend fun downloadFromR2WithRangeResume(
        presignedUrl: String,
        destinationFile: File,
        expectedSize: Long,
        includeFsync: Boolean = false,
        onBytesWritten: (Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val jobContext = currentCoroutineContext()
        var existing = if (destinationFile.exists()) destinationFile.length() else 0L
        if (existing == expectedSize) {
            onBytesWritten(expectedSize)
            return@withContext
        }
        if (existing > expectedSize) {
            destinationFile.delete()
            existing = 0L
        }

        val reqBuilder = Request.Builder().url(presignedUrl).get()
        if (existing > 0L) {
            reqBuilder.header("Range", "bytes=$existing-")
        }

        dataClient.newCall(reqBuilder.build()).awaitResponse().use { resp ->
            val isPartial = resp.code == 206
            if (resp.code != 200 && !isPartial) {
                throw CloudApiException(resp.code, "R2_DOWNLOAD_FAILED", "R2 download failed (HTTP ${resp.code})")
            }
            val verifiedPartial = if (isPartial && existing > 0L) {
                val contentRange = resp.header("Content-Range") ?: ""
                contentRange.startsWith("bytes $existing-")
            } else {
                false
            }
            val bodyStream = resp.body.byteStream()

            RandomAccessFile(destinationFile, "rw").use { raf ->
                if (verifiedPartial) {
                    raf.seek(existing)
                } else {
                    existing = 0L
                    raf.setLength(0L)
                    raf.seek(0L)
                }
                val buf = ByteArray(256 * 1024)
                var written = existing
                bodyStream.use { input ->
                    while (true) {
                        jobContext.ensureActive()
                        val read = input.read(buf)
                        if (read <= 0) break
                        raf.write(buf, 0, read)
                        written += read
                        onBytesWritten(written)
                    }
                }
                if (includeFsync) {
                    raf.fd.sync()
                }
                if (written != expectedSize) {
                    throw CloudApiException(502, "INCOMPLETE_DOWNLOAD", "Downloaded $written / $expectedSize bytes")
                }
            }
        }
    }
}
