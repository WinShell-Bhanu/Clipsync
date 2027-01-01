package com.bunty.clipsync

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Invisible proxy [Activity] for clipboard reads/writes on Android 10+, where only a
 * focused foreground window can access the system clipboard.
 */
class ClipboardGhostActivity : Activity() {

    private var hasReadClipboard = false
    private var hasFinished = false
    private val safetyHandler = Handler(Looper.getMainLooper())
    private val scope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main
    )

    // Dead-man's-switch so the invisible activity never lingers if focus callbacks stall.
    private val safetyTimeout = Runnable {
        if (!hasFinished) {
            Log.w(TAG, "Safety timeout triggered - force finishing activity")
            finishSafely()
        }
    }

    companion object {
        private const val TAG = "ClipboardGhost"

        private const val SAFETY_TIMEOUT_MS = 2000L
        // Extended timeout while streaming a large clipboard image to cacheDir on Dispatchers.IO.
        private const val IMAGE_COPY_SAFETY_TIMEOUT_MS = 8000L
        private const val IMAGE_COPY_BUFFER_BYTES = 64 * 1024
        private val stagingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        const val EXTRA_CLIP_TEXT = "extra_clip_text"
        // Used instead of inline Base64 extras to stay under Android's ~1MB Binder limit.
        const val EXTRA_IMAGE_FILE_PATH = "extra_image_file_path"
        // Used when incoming plain text exceeds safe inline Intent extra size.
        const val EXTRA_TEXT_FILE_PATH = "extra_text_file_path"
        internal const val MAX_INLINE_CLIP_TEXT_BYTES = 128 * 1024
        private const val SENSITIVE_EXTRA_KEY = "android.content.extra.IS_SENSITIVE"

        const val ACTION_READ  = "action_read"
        const val ACTION_WRITE = "action_write"

        internal fun isSensitiveClip(description: ClipDescription?): Boolean {
            val extras = description?.extras ?: return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)
            } else {
                extras.getBoolean(SENSITIVE_EXTRA_KEY, false)
            }
        }

        fun copyToClipboard(context: Context, text: String) {
            ClipboardAccessibilityService.suppressOutboundDetection()
            val appCtx = context.applicationContext
            if (text.startsWith("[IMAGE_PAYLOAD]:")) {
                // Decode Base64 and stage bytes to disk on Dispatchers.IO so large images
                // never block the caller/main thread or exceed Android's ~1MB Binder limit.
                stagingScope.launch {
                    runCatching {
                        cleanupOldStagedImages(appCtx)
                        val base64 = text.removePrefix("[IMAGE_PAYLOAD]:")
                        val imageBytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                        val stageDir = java.io.File(appCtx.cacheDir, "clipboard_images")
                        if (!stageDir.exists()) stageDir.mkdirs()
                        val stageFile = java.io.File(stageDir, "staged_image_${System.currentTimeMillis()}.jpg")
                        stageFile.writeBytes(imageBytes)
                        ClipboardAccessibilityService.suppressOutboundDetection()
                        val intent = Intent(appCtx, ClipboardGhostActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                            action = ACTION_WRITE
                            putExtra(EXTRA_IMAGE_FILE_PATH, stageFile.absolutePath)
                        }
                        appCtx.startActivity(intent)
                    }.onFailure { error ->
                        Log.e(TAG, "Unable to stage/launch ghost activity for image write", error)
                    }
                }
                return
            }

            if (text.length > MAX_INLINE_CLIP_TEXT_BYTES / 3 &&
                text.toByteArray(Charsets.UTF_8).size > MAX_INLINE_CLIP_TEXT_BYTES
            ) {
                stagingScope.launch {
                    runCatching {
                        cleanupOldStagedImages(appCtx)
                        val stageDir = java.io.File(appCtx.cacheDir, "clipboard_text")
                        if (!stageDir.exists()) stageDir.mkdirs()
                        val stageFile = java.io.File(stageDir, "staged_text_${System.currentTimeMillis()}.txt")
                        stageFile.writeText(text, Charsets.UTF_8)
                        ClipboardAccessibilityService.suppressOutboundDetection()
                        val intent = Intent(appCtx, ClipboardGhostActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                            action = ACTION_WRITE
                            putExtra(EXTRA_TEXT_FILE_PATH, stageFile.absolutePath)
                        }
                        appCtx.startActivity(intent)
                    }.onFailure { error ->
                        Log.e(TAG, "Unable to stage/launch ghost activity for large text write", error)
                    }
                }
                return
            }

            runCatching {
                val intent = Intent(appCtx, ClipboardGhostActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    action = ACTION_WRITE
                    putExtra(EXTRA_CLIP_TEXT, text)
                }
                appCtx.startActivity(intent)
            }.onFailure { error ->
                Log.e(TAG, "Unable to launch ghost activity for clipboard write", error)
            }
        }

        fun readFromClipboard(context: Context) {
            runCatching {
                val intent = Intent(context, ClipboardGhostActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    action = ACTION_READ
                }
                context.startActivity(intent)
            }.onFailure { error ->
                Log.e(TAG, "Unable to launch ghost activity for clipboard read", error)
            }
        }

        fun copyImageFileToClipboard(context: Context, filePath: String) {
            ClipboardAccessibilityService.suppressOutboundDetection()
            runCatching {
                val intent = Intent(context, ClipboardGhostActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    action = ACTION_WRITE
                    putExtra(EXTRA_IMAGE_FILE_PATH, filePath)
                }
                context.startActivity(intent)
            }.onFailure { error ->
                Log.e(TAG, "Unable to launch ghost activity for image write", error)
            }
        }

        fun cleanupOldStagedImages(context: Context, maxAgeMs: Long = 60 * 60 * 1000L) {
            val cutoff = System.currentTimeMillis() - maxAgeMs
            java.io.File(context.cacheDir, "clipboard_images").listFiles()?.forEach { file ->
                if (file.lastModified() < cutoff) file.delete()
            }
            java.io.File(context.cacheDir, "clipboard_text").listFiles()?.forEach { file ->
                if (file.lastModified() < cutoff) file.delete()
            }
            context.cacheDir.listFiles { file -> file.name.startsWith("clip_img_") }?.forEach { file ->
                if (file.lastModified() < cutoff) file.delete()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Prevent the IME from hiding/re-showing while this non-input window briefly gains focus.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED)

        super.onCreate(savedInstanceState)
        disableOpenAnimation()

        safetyHandler.postDelayed(safetyTimeout, SAFETY_TIMEOUT_MS)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Clipboard access runs in onWindowFocusChanged once focus is guaranteed.
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !hasFinished) {
            when (intent.action) {
                ACTION_READ -> {
                    if (!hasReadClipboard) {
                        hasReadClipboard = true
                        // Delay 200ms to allow the source app (e.g. Gallery) to finish
                        // committing image data to the clipboard before we read it.
                        scope.launch {
                            delay(200)
                            readClipboardAndFinish()
                        }
                    }
                }
                ACTION_WRITE -> {
                    executeWriteIntentAndFinish(intent)
                }
            }
        }
    }

    private fun executeWriteIntentAndFinish(writeIntent: Intent) {
        val imageFilePath = writeIntent.getStringExtra(EXTRA_IMAGE_FILE_PATH)
        val textFilePath = writeIntent.getStringExtra(EXTRA_TEXT_FILE_PATH)
        val text = writeIntent.getStringExtra(EXTRA_CLIP_TEXT)
        when {
            imageFilePath != null -> {
                writeImageFileToClipboard(imageFilePath)
                finishSafely()
            }
            textFilePath != null -> {
                safetyHandler.removeCallbacks(safetyTimeout)
                safetyHandler.postDelayed(safetyTimeout, IMAGE_COPY_SAFETY_TIMEOUT_MS)
                scope.launch {
                    val file = java.io.File(textFilePath)
                    try {
                        val loaded = withContext(Dispatchers.IO) {
                            if (file.exists() && file.length() > 0L) file.readText(Charsets.UTF_8) else ""
                        }
                        if (loaded.isNotEmpty()) {
                            copyTextToClipboard(loaded)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to read staged clipboard text file", e)
                    } finally {
                        withContext(Dispatchers.IO) { runCatching { file.delete() } }
                        finishSafely()
                    }
                }
            }
            !text.isNullOrEmpty() -> {
                copyTextToClipboard(text)
                finishSafely()
            }
            else -> finishSafely()
        }
    }

    private fun handleIntent(incomingIntent: Intent?) {
        when (incomingIntent?.action) {
            ACTION_WRITE -> {
                // If already focused (e.g. via onNewIntent), onWindowFocusChanged will not fire again.
                if (hasWindowFocus() && !hasFinished) {
                    executeWriteIntentAndFinish(incomingIntent)
                }
            }

            ACTION_READ -> {
                hasReadClipboard = false
            }

            else -> {
                finishSafely()
            }
        }
    }

    private suspend fun readClipboardAndFinish() {
        try {
            if (!DeviceManager.isSyncToMacEnabled(this) ||
                ClipboardAccessibilityService.isOutboundSuppressed()
            ) {
                return
            }

            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

            if (!clipboard.hasPrimaryClip()) {
                return
            }

            val clipData = clipboard.primaryClip
            if (clipData == null || clipData.itemCount == 0) {
                return
            }

            // Never read or sync sensitive content (passwords/secrets marked by password managers).
            if (isSensitiveClip(clipData.description)) {
                return
            }

            val item = clipData.getItemAt(0)
            val text = item.text?.toString() ?: ""
            val uri = item.uri
            val isImage = clipData.description.hasMimeType("image/*")

            // Ignore files (e.g. copied from a file manager) that are not images
            if (uri != null && !isImage) {
                return
            }

            if (isImage && uri != null) {
                if (!DeviceManager.isAutoSyncScreenshotsEnabled(this)) {
                    return
                }
                // Stream image bytes on Dispatchers.IO while this activity still holds a valid
                // clipboard URI grant. Extend the safety timeout so large photos finish cleanly.
                safetyHandler.removeCallbacks(safetyTimeout)
                safetyHandler.postDelayed(safetyTimeout, IMAGE_COPY_SAFETY_TIMEOUT_MS)
                var tmpFile: java.io.File? = null
                try {
                    val createdFile = withContext(Dispatchers.IO) {
                        val stageDir = java.io.File(cacheDir, "clipboard_images")
                        if (!stageDir.exists()) stageDir.mkdirs()
                        val extension = contentResolver.getType(uri)
                            ?.substringAfterLast('/')?.substringBefore(';') ?: "png"
                        val outFile = java.io.File(
                            stageDir,
                            "clip_img_${System.currentTimeMillis()}.$extension"
                        )
                        try {
                            contentResolver.openInputStream(uri)?.use { input ->
                                outFile.outputStream().use { output ->
                                    input.copyTo(output, bufferSize = IMAGE_COPY_BUFFER_BYTES)
                                }
                            }
                        } catch (e: Exception) {
                            outFile.delete()
                            throw e
                        }
                        outFile
                    }
                    tmpFile = createdFile
                    if (createdFile.length() > 0 &&
                        DeviceManager.isSyncToMacEnabled(this) &&
                        !ClipboardAccessibilityService.isOutboundSuppressed()
                    ) {
                        LocalSyncManager.onClipboardContent(
                            context = this,
                            content = "",
                            contentType = "image",
                            file = createdFile
                        )
                    } else {
                        createdFile.delete()
                    }
                } catch (e: Exception) {
                    tmpFile?.delete()
                    Log.e(TAG, "Failed to read image from clipboard URI", e)
                }
            } else if (text.isNotBlank()) {
                ClipboardAccessibilityService.onClipboardRead(this, text)
            }

        } catch (e: Exception) {
            Log.e(TAG, "Failed to read clipboard", e)
        } finally {
            finishSafely()
        }
    }

    private fun copyTextToClipboard(text: String) {
        val previous = ClipboardAccessibilityService.recordSyncedClipboard(text)
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Copied Text", text))
            com.bunty.clipsync.db.HistoryRepository.getInstance(this).addReceived(text, "Text")
        } catch (e: Exception) {
            ClipboardAccessibilityService.restoreSyncedClipboard(text, previous)
            Log.e(TAG, "Failed to set clipboard", e)
        }
    }

    private fun writeImageFileToClipboard(filePath: String) {
        val imageFile = java.io.File(filePath)
        var previous: Pair<String, String>? = null
        try {
            if (!imageFile.exists() || imageFile.length() == 0L) {
                Log.e(TAG, "Staged image file missing or empty: $filePath")
                return
            }
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this,
                "$packageName.fileprovider",
                imageFile
            )
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            previous = ClipboardAccessibilityService.recordSyncedClipboard(filePath)
            clipboard.setPrimaryClip(ClipData.newUri(contentResolver, "Copied Image", uri))
            com.bunty.clipsync.db.HistoryRepository.getInstance(this).addReceived("[Image]", "Image")
        } catch (e: Exception) {
            previous?.let { ClipboardAccessibilityService.restoreSyncedClipboard(filePath, it) }
            Log.e(TAG, "Failed to write image to clipboard", e)
        }
        // Cleaned up lazily because the clipboard holds a URI reference until replaced.
    }

    private fun finishSafely() {
        if (!hasFinished) {
            hasFinished = true
            safetyHandler.removeCallbacks(safetyTimeout)
            finish()
        }
    }

    override fun finish() {
        super.finish()
        disableCloseAnimation()
    }

    override fun onDestroy() {
        super.onDestroy()
        safetyHandler.removeCallbacks(safetyTimeout)
        scope.cancel()
    }

    private fun disableOpenAnimation() {
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(android.app.Activity.OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun disableCloseAnimation() {
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(android.app.Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
