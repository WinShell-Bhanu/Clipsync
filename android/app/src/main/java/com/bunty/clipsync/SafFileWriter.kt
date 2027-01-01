package com.bunty.clipsync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.zip.ZipInputStream

// Pure Android SDK helper for Storage Access Framework (SAF) document trees.
// Does NOT require androidx.documentfile:documentfile.
object SafFileWriter {
    private const val TAG = "SafFileWriter"
    private const val MAX_ZIP_ENTRIES = 10_000
    private const val MAX_ZIP_TOTAL_BYTES = 10L * 1024 * 1024 * 1024 // 10 GiB

    // Takes a long-lived read+write grant so the folder stays writable after app restart.
    fun persistTreePermission(context: Context, treeUri: Uri): Boolean {
        return try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(treeUri, flags)
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "Failed persisting SAF URI permission: ${e.message}")
            false
        }
    }

    // Verifies that our persisted grant is still present (user didn't revoke it in OS settings).
    fun hasPersistedWritePermission(context: Context, treeUri: Uri): Boolean {
        return context.contentResolver.persistedUriPermissions.any { perm ->
            perm.uri == treeUri && perm.isWritePermission && perm.isReadPermission
        }
    }

    // Verifies both persisted read+write grant AND that the target folder still exists/is reachable.
    fun isTreeAccessible(context: Context, treeUri: Uri): Boolean {
        if (!hasPersistedWritePermission(context, treeUri)) return false
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            context.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null
            )?.use { cursor -> cursor.moveToFirst() } == true
        }.getOrDefault(false)
    }

    // Extracts a human-readable folder name from a SAF tree URI without querying raw filesystem paths.
    fun resolveDisplayName(context: Context, treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        val queried = runCatching {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            context.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        if (!queried.isNullOrBlank()) return queried
        return docId?.substringAfterLast(':')?.substringAfterLast('/')?.ifBlank { null } ?: "Selected Folder"
    }

    // Writes a completed staged file into the user's chosen SAF tree URI.
    // Throws IOException / SecurityException so callers can safely fall back to Downloads or keep staging intact.
    fun writeFileToTree(context: Context, treeUri: Uri, sourceFile: File, fileName: String): Uri {
        val resolver = context.contentResolver
        if (!hasPersistedWritePermission(context, treeUri)) {
            throw SecurityException("Persisted SAF write permission is missing or revoked.")
        }
        val parentDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val mimeType = guessMimeType(fileName)

        val createdUri = DocumentsContract.createDocument(resolver, parentDocUri, mimeType, fileName)
            ?: throw IOException("Could not create document '$fileName' in selected folder.")

        try {
            val output = resolver.openOutputStream(createdUri, "w")
                ?: throw IOException("Could not open output stream for '$fileName'.")
            output.use { out ->
                FileInputStream(sourceFile).use { inp ->
                    inp.copyTo(out, bufferSize = 256 * 1024)
                }
            }
            return createdUri
        } catch (e: Exception) {
            // Delete the partial document so failed writes do not leave corrupt files behind.
            runCatching { DocumentsContract.deleteDocument(resolver, createdUri) }
            throw e
        }
    }

    /**
     * Extracts a received folder ZIP archive into the user's custom SAF tree URI with Zip-Slip protection.
     * Returns `(rootFolderName, extractedFileCount)`.
     */
    fun extractZipToTree(
        context: Context,
        treeUri: Uri,
        zipFile: File,
        originalFolderName: String
    ): Pair<String, Int> {
        val resolver = context.contentResolver
        if (!isTreeAccessible(context, treeUri)) {
            throw SecurityException("Persisted SAF write permission is missing or folder is unavailable.")
        }
        val safeRoot = originalFolderName
            .substringBeforeLast(".zip", originalFolderName)
            .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
            .replace("..", "_")
            .trim()
            .trimEnd('.')
            .ifBlank { "ClipSync Folder" }
        val treeRootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val treeRootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeRootDocId)
        val rootFolderUri = DocumentsContract.createDocument(
            resolver,
            treeRootDocUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            safeRoot
        ) ?: throw IOException("Could not create folder '$safeRoot' in selected location.")

        fun sanitizeSegment(raw: String, fallback: String): String =
            raw.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
                .replace("..", "_")
                .trim()
                .trimEnd('.')
                .ifBlank { fallback }

        val dirCache = mutableMapOf<String, Uri>("" to rootFolderUri)
        fun ensureSubDir(relDir: String): Uri {
            dirCache[relDir]?.let { return it }
            val parts = relDir.split('/')
                .filter { it.isNotBlank() && it != "." && it != ".." }
                .map { sanitizeSegment(it, "dir") }
            var currentKey = ""
            var currentUri = rootFolderUri
            for (part in parts) {
                currentKey = if (currentKey.isEmpty()) part else "$currentKey/$part"
                val existing = dirCache[currentKey]
                if (existing != null) {
                    currentUri = existing
                } else {
                    val created = DocumentsContract.createDocument(
                        resolver,
                        currentUri,
                        DocumentsContract.Document.MIME_TYPE_DIR,
                        part
                    ) ?: throw IOException("Could not create subfolder '$part'.")
                    dirCache[currentKey] = created
                    currentUri = created
                }
            }
            return currentUri
        }

        var count = 0
        var totalExtractedBytes = 0L
        val buf = ByteArray(256 * 1024)
        ZipInputStream(FileInputStream(zipFile)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val normalized = entry.name.replace('\\', '/').trimStart('/')
                val rawSegments = normalized.split('/').filter { it.isNotEmpty() }
                val isMetadata = rawSegments.any { it == "__MACOSX" || it == ".DS_Store" || it.startsWith("._") }
                if (normalized.isEmpty() || isMetadata || rawSegments.any { it == ".." || it == "." }) {
                    zis.closeEntry()
                    continue
                }
                val relativeSegments = if (rawSegments.size > 1 && rawSegments.first() == safeRoot) {
                    rawSegments.drop(1)
                } else {
                    rawSegments
                }
                if (relativeSegments.isEmpty()) {
                    zis.closeEntry()
                    continue
                }
                if (entry.isDirectory) {
                    ensureSubDir(relativeSegments.joinToString("/"))
                    zis.closeEntry()
                    continue
                }
                if (count >= MAX_ZIP_ENTRIES) {
                    throw IOException("Folder archive exceeds maximum allowed entry count ($MAX_ZIP_ENTRIES).")
                }
                val fileName = sanitizeSegment(relativeSegments.last(), "file")
                val subDirs = relativeSegments.dropLast(1)
                val parentUri = if (subDirs.isEmpty()) rootFolderUri else ensureSubDir(subDirs.joinToString("/"))
                val outDocUri = DocumentsContract.createDocument(
                    resolver,
                    parentUri,
                    guessMimeType(fileName),
                    fileName
                ) ?: throw IOException("Could not create '$fileName' in '$safeRoot'.")
                try {
                    resolver.openOutputStream(outDocUri, "w")?.use { out ->
                        while (true) {
                            val n = zis.read(buf)
                            if (n <= 0) break
                            totalExtractedBytes += n
                            if (totalExtractedBytes > MAX_ZIP_TOTAL_BYTES) {
                                throw IOException("Folder archive exceeds maximum allowed extracted size (10 GiB).")
                            }
                            out.write(buf, 0, n)
                        }
                    } ?: throw IOException("Could not open stream for '$fileName'.")
                } catch (e: Exception) {
                    runCatching { DocumentsContract.deleteDocument(resolver, outDocUri) }
                    throw e
                }
                count++
                zis.closeEntry()
            }
        }
        return safeRoot to count
    }

    private fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        } else {
            "application/octet-stream"
        }
    }
}
