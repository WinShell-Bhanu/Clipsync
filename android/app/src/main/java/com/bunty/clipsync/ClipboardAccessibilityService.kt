package com.bunty.clipsync

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.LruCache
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.google.firebase.firestore.ListenerRegistration
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Detects copy actions across apps via Accessibility events and delegates clipboard
 * reads to [ClipboardGhostActivity]. Also hosts the optional Hybrid-mode Firestore
 * listener for inbound Mac→Android clipboard updates.
 *
 * Typing safety: IME windows, editable targets, and `ACTION_COPY` capability checks
 * are excluded so normal typing/selection never launches the ghost activity.
 */
class ClipboardAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val backgroundExecutor = Executors.newSingleThreadExecutor()

    // Suppresses echo loops while an inbound Mac→Android clipboard write settles.
    @Volatile private var ignoreNextChange = false

    private val gameAppCache = LruCache<String, Boolean>(128)
    private var lastClipboardContent: String = ""
    private var lastEventTime       = 0L
    private var lastGhostLaunchTime = 0L
    @Volatile private var lastOverlayWindowId          = -1
    @Volatile private var lastOverlayWindowFirstSeenMs = 0L
    @Volatile private var lastOverlayPreview           = ""
    private var firestoreListener: ListenerRegistration? = null
    private val clearIgnoreRunnable = Runnable { ignoreNextChange = false }

    companion object {
        private const val TAG = "ClipSync_Service"
        internal const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
        private val dedupLock = Any()

        @Volatile private var activeService: ClipboardAccessibilityService? = null
        @Volatile private var ignoreOutboundUntilElapsedMs: Long = 0L

        /**
         * Temporarily suppresses outbound clipboard detection across all inbound writers
         * (Firestore, BLE/TCP MacPushReceiver, FCM, SMS/Email OTP) to prevent echo loops
         * and unnecessary Ghost Activity launches.
         */
        fun suppressOutboundDetection(durationMs: Long = IGNORE_LOCAL_CHANGE_MS) {
            val until = SystemClock.elapsedRealtime() + durationMs
            synchronized(dedupLock) {
                if (until > ignoreOutboundUntilElapsedMs) {
                    ignoreOutboundUntilElapsedMs = until
                }
            }
        }

        internal fun isOutboundSuppressed(): Boolean =
            SystemClock.elapsedRealtime() < ignoreOutboundUntilElapsedMs

        /**
         * Re-evaluates whether the Firestore inbound clipboard listener should be attached
         * (only active in Hybrid mode when not offline and Mac→Android sync is enabled).
         */
        fun refreshFirestoreListener() {
            val svc = activeService ?: return
            svc.handler.post { svc.startFirestoreListener() }
        }

        private const val EVENT_DEBOUNCE_MS        = 1000L
        private const val GHOST_LAUNCH_DEBOUNCE_MS = 700L
        private const val IGNORE_LOCAL_CHANGE_MS   = 2000L
        internal const val MAX_COPY_LABEL_LENGTH    = 60
        internal const val MAX_COPIED_BANNER_LENGTH = 120
        // Safe UTF-8 ceiling below Firestore's 1 MiB document limit after AES-GCM + Base64 overhead.
        internal const val MAX_FIRESTORE_TEXT_BYTES = 700_000

        @Volatile var isRunning = false

        /**
         * Returns `true` if [text] matches any pre-lowercased entry in [words].
         *
         * Pure ASCII Latin entries enforce word-boundary checks (with camelCase boundary
         * support) so words like `"photocopy"`, `"copying"`, `"copywriting"`, `"hardcopy"`,
         * and `"copycat"` do not trigger false positives, while `"Copy"`, `"Copy link"`,
         * `"CopyLink"`, `"copy_url"`, and `"Copied!"` still match. Non-ASCII entries
         * (Indic, CJK, Arabic, Cyrillic, etc.) keep substring matching.
         */
        internal fun matchesWordSet(text: String, words: Set<String>): Boolean {
            if (text.isBlank() || words.isEmpty()) return false
            val lower = text.lowercase(Locale.ROOT)
            for (word in words) {
                if (word.isEmpty()) continue
                val isAsciiLetters = word.all { it in 'a'..'z' }
                if (!isAsciiLetters) {
                    if (lower.contains(word)) return true
                } else {
                    var startIndex = 0
                    while (true) {
                        val idx = lower.indexOf(word, startIndex)
                        if (idx == -1) break
                        val end = idx + word.length
                        val leftOk = idx == 0 ||
                            !lower[idx - 1].isLetter() ||
                            (text[idx].isUpperCase() && text[idx - 1].isLowerCase())
                        val rightOk = end == lower.length ||
                            !lower[end].isLetter() ||
                            (end < text.length && text[end].isUpperCase())
                        if (leftOk && rightOk) return true
                        startIndex = idx + 1
                    }
                }
            }
            return false
        }

        /**
         * Returns `true` when a `TYPE_WINDOW_STATE_CHANGED` event originates from a transient
         * confirmation surface (SystemUI clipboard overlay, Toast, Snackbar, Popup, Dialog)
         * rather than a full app window or browser omnibox/autocomplete dropdown.
         */
        internal fun isTransientConfirmationWindow(packageName: String?, className: String?): Boolean {
            if (packageName == "com.android.systemui") return true
            val cls = className?.lowercase(Locale.ROOT) ?: return false
            if (cls.contains("omnibox") || cls.contains("autocomplete") || cls.contains("dropdown")) {
                return false
            }
            return cls.contains("toast") ||
                cls.contains("snackbar") ||
                cls.contains("popup") ||
                cls.contains("clipboard") ||
                cls.contains("dialog")
        }

        /** Returns `true` when [className] represents an editable `EditText` widget. */
        internal fun isEditableClassName(className: String?): Boolean {
            return className != null && className.contains("EditText", ignoreCase = true)
        }

        /**
         * Returns `true` when [viewId] belongs to Android 13+ / OEM SystemUI's
         * `ClipboardOverlay` (verified against AOSP `clipboard_overlay.xml` and Nothing OS
         * `nt_clipboard_overlay.xml`).
         */
        internal fun isSystemUiClipboardOverlayViewId(viewId: String?): Boolean {
            if (viewId.isNullOrEmpty()) return false
            val lower = viewId.lowercase(Locale.ROOT)
            if (!lower.startsWith("com.android.systemui:id/")) return false
            return lower.contains("clipboard_ui") ||
                lower.contains("clipboard_preview") ||
                lower.contains("clipboard_overlay") ||
                lower.contains("clipboard_content") ||
                lower.contains("remote_copy")
        }

        /**
         * Returns `true` when [viewId] is a high-frequency non-clipboard SystemUI container
         * (status bar, notification shade, lockscreen, fingerprint overlay, navigation bar)
         * whose subtree should never be traversed for clipboard detection.
         */
        internal fun isSystemUiIgnoredContainerViewId(viewId: String?): Boolean {
            if (viewId.isNullOrEmpty()) return false
            val lower = viewId.lowercase(Locale.ROOT)
            if (!lower.startsWith("com.android.systemui:id/")) return false
            return lower.contains("status_bar") ||
                lower.contains("statusicons") ||
                lower.contains("clock") ||
                lower.contains("battery") ||
                lower.contains("notification_stack") ||
                lower.contains("scene_window_root") ||
                lower.contains("keyguard") ||
                lower.contains("udfps") ||
                lower.contains("navigation_bar") ||
                lower.contains("qs_") ||
                lower.contains("volume_dialog")
        }

        /**
         * Inspects [contentDesc] and each individual item in [items] (rather than only a
         * joined string, which can exceed length caps on ContextMenu/ListView events) for
         * copy-button labels (`copyWords`, click events only) or copied confirmation banners
         * (`copiedWords`).
         *
         * @return A trigger label (`"Click (Copy Button)"` or `"Passive (Copied)"`), or `null`.
         */
        internal fun matchesAnyCopyItem(
            items: List<CharSequence>,
            contentDesc: String,
            copyWords: Set<String>,
            copiedWords: Set<String>,
            isClick: Boolean
        ): String? {
            fun checkCandidate(candidate: String): String? {
                if (candidate.isBlank()) return null
                val lower = candidate.lowercase(Locale.ROOT)
                if (COPYRIGHT_WORDS.any { lower.contains(it.lowercase(Locale.ROOT)) }) return null
                if (isClick && candidate.length <= MAX_COPY_LABEL_LENGTH && matchesWordSet(candidate, copyWords)) {
                    return "Click (Copy Button)"
                }
                if (candidate.length <= MAX_COPIED_BANNER_LENGTH && matchesWordSet(candidate, copiedWords)) {
                    return "Passive (Copied)"
                }
                return null
            }

            checkCandidate(contentDesc)?.let { return it }
            for (item in items) {
                checkCandidate(item.toString())?.let { return it }
            }
            return null
        }

        // Excluded so labels like "© 2024 Acme Corp" do not trigger false-positive copy reads.
        private val COPYRIGHT_WORDS = setOf(
            "copyright", "©",
            "कॉपीराइट",
            "авторские права"
        )

        @Volatile var lastSyncedContent:     String = ""
        @Volatile var lastReadClipboardHash: String = ""

        internal fun recordSyncedClipboard(content: String, hash: String = hashSHA256(content)): Pair<String, String> {
            synchronized(dedupLock) {
                val previous = lastSyncedContent to lastReadClipboardHash
                lastSyncedContent = content
                lastReadClipboardHash = hash
                return previous
            }
        }

        internal fun restoreSyncedClipboard(expectedContent: String, previous: Pair<String, String>) {
            synchronized(dedupLock) {
                if (lastSyncedContent == expectedContent) {
                    lastSyncedContent = previous.first
                    lastReadClipboardHash = previous.second
                }
            }
        }

        internal fun clearDedupIfMatches(text: String, hash: String = hashSHA256(text)) {
            synchronized(dedupLock) {
                if (lastSyncedContent == text) lastSyncedContent = ""
                if (lastReadClipboardHash == hash) lastReadClipboardHash = ""
            }
        }

        fun onClipboardRead(context: Context, text: String) {
            if (!DeviceManager.isSyncToMacEnabled(context)) {
                return
            }
            if (text.isBlank()) return
            val currentHash = hashSHA256(text)
            synchronized(dedupLock) {
                if (currentHash == lastReadClipboardHash) return
                if (text == lastSyncedContent) {
                    lastReadClipboardHash = currentHash
                    return
                }
                lastSyncedContent     = text
                lastReadClipboardHash = currentHash
            }
            val syncMode = DeviceManager.getSyncMode(context)
            val isHybrid = syncMode == "hybrid" && !DeviceManager.isFullOfflineModeEnabled(context)
            val utf8Size = text.toByteArray(Charsets.UTF_8).size
            if (isHybrid && utf8Size <= MAX_FIRESTORE_TEXT_BYTES) {
                uploadToFirestoreStatic(context.applicationContext, text, currentHash)
            } else {
                if (isHybrid) {
                    Log.w(TAG, "Clipboard text ($utf8Size bytes) exceeds Firestore limit — routing to local sync")
                }
                LocalSyncManager.onClipboardContent(context, text)
            }
        }

        private fun uploadToFirestoreStatic(context: Context, text: String, textHash: String) {
            try {
                FirestoreManager.sendClipboard(
                    context   = context,
                    text      = text,
                    onSuccess = { },
                    onFailure = { e: Exception ->
                        Log.e(TAG, "Clipboard sync failed: ${e.message}")
                        // Clear both content and hash so the next identical copy retries instead of being dropped.
                        clearDedupIfMatches(text, textHash)
                    }
                )
            } catch (e: Exception) {
                Log.e(TAG, "Exception in uploadToFirestoreStatic", e)
                clearDedupIfMatches(text, textHash)
            }
        }

        fun hashSHA256(text: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val bytes  = digest.digest(text.toByteArray(Charsets.UTF_8))
            val out    = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2]     = HEX_CHARS[v ushr 4]
                out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(out)
        }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    override fun onServiceConnected() {
        super.onServiceConnected()
        isRunning = true
        activeService = this
        copyWordsCache = resources.getStringArray(R.array.copy_words)
            .map { it.lowercase(Locale.ROOT) }
            .toSet()
        copiedWordsCache = resources.getStringArray(R.array.copied_words)
            .map { it.lowercase(Locale.ROOT) }
            .toSet()
        try {
            ClipboardGhostActivity.cleanupOldStagedImages(this)
            startFirestoreListener()
        } catch (e: Exception) {
            Log.e(TAG, "Error in onServiceConnected", e)
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (activeService === this) activeService = null
        firestoreListener?.remove()
        firestoreListener = null
        isRunning = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (activeService === this) activeService = null
        firestoreListener?.remove()
        firestoreListener = null
        handler.removeCallbacksAndMessages(null)
        gameAppCache.evictAll()
        backgroundExecutor.shutdownNow()
        ignoreNextChange = false
        isRunning        = false
    }

    // ── Accessibility event handling ──────────────────────────────────────────

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || ignoreNextChange || isOutboundSuppressed()) return
        if (!DeviceManager.isSyncToMacEnabled(this)) return
        try {
            val eventType = event.eventType
            val pkg = event.packageName?.toString()

            // Fast O(1) event-type gate: TYPE_WINDOW_CONTENT_CHANGED is only inspected for
            // Android 13+ SystemUI's ClipboardOverlay (which catches Jetpack Compose and
            // ContextMenu copies in Contacts, Phone, Messages, Reddit, etc. that do not emit
            // TYPE_VIEW_CLICKED or a Toast). All other apps' content-change events exit immediately.
            if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                if (pkg != SYSTEM_UI_PACKAGE) return
                handleSystemUiClipboardOverlayEvent(event)
                return
            }
            if (eventType != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                eventType != AccessibilityEvent.TYPE_VIEW_CLICKED &&
                eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            ) {
                return
            }

            if (pkg == packageName) return
            if (pkg != null && pkg != SYSTEM_UI_PACKAGE && isGameApp(pkg)) return
            if (isFromIme(event, pkg)) return

            // For SystemUI window-state changes (e.g. ClipboardOverlay opening after a copy in
            // Reddit or Messages), inspect for ClipboardOverlay before the 1000ms debounce so
            // lastOverlayWindowId is always recorded even right after a direct "Copy" click.
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg == SYSTEM_UI_PACKAGE) {
                handleSystemUiClipboardOverlayEvent(event)
                return
            }

            val eventTime = event.eventTime
            if (eventTime - lastEventTime < EVENT_DEBOUNCE_MS) return

            when (eventType) {

                // Strategy 1 — "Copied" confirmation toast, Material Snackbar, or transient
                // accessibility announcement (excluding status-bar Notification objects).
                AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                    val isToast = event.className == "android.widget.Toast"
                    val isNonNotificationBanner = event.parcelableData !is android.app.Notification
                    if (isToast || isNonNotificationBanner) {
                        val match = matchesAnyCopyItem(
                            items = event.text,
                            contentDesc = event.contentDescription?.toString() ?: "",
                            copyWords = emptySet(),
                            copiedWords = copiedWordsCache,
                            isClick = false
                        )
                        if (match != null) {
                            lastEventTime = eventTime
                            handler.postDelayed({ handleClipboardChange(if (isToast) "Toast" else "Snackbar") }, 50)
                        }
                    }
                }

                // Strategy 2 & 3 — Click events and transient confirmation window changes.
                // Editable click targets and IME events are filtered out so normal typing,
                // cursor positioning, and keyboard suggestions never launch the ghost activity.
                // ACTION_COPY is intentionally excluded because editable fields advertise it
                // during ordinary selection and typing.
                AccessibilityEvent.TYPE_VIEW_CLICKED,
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    val contentDesc = event.contentDescription?.toString() ?: ""
                    val isClick     = eventType == AccessibilityEvent.TYPE_VIEW_CLICKED
                    val className   = event.className?.toString()

                    val source = event.source

                    // Reject clicks on editable input fields (focusing or moving the cursor).
                    if (isClick && (source?.isEditable == true || isEditableClassName(className))) {
                        if (Build.VERSION.SDK_INT < 34) {
                            @Suppress("DEPRECATION")
                            source?.recycle()
                        }
                        return
                    }

                    // Primary check: inspect contentDescription and each individual event.text item
                    // for copy/copied words, filtering out copyright notices.
                    val triggerType = matchesAnyCopyItem(
                        items = event.text,
                        contentDesc = contentDesc,
                        copyWords = copyWordsCache,
                        copiedWords = copiedWordsCache,
                        isClick = isClick
                    )

                    // Secondary check: walk the accessibility node tree only for clicks or
                    // transient confirmation windows (never arbitrary app/omnibox window changes).
                    val shouldRunDfs = triggerType == null &&
                        source != null &&
                        (isClick || isTransientConfirmationWindow(pkg, className))

                    if (shouldRunDfs) {
                        backgroundExecutor.execute {
                            try {
                                val found = dfsFindCopy(source, isClick = isClick)
                                if (found) {
                                    val finalType = if (isClick) "Deep Search (Click)" else "Deep Search (Window)"
                                    handler.post {
                                        lastEventTime = maxOf(lastEventTime, eventTime)
                                        handleClipboardChange(finalType)
                                    }
                                }
                            } finally {
                                if (Build.VERSION.SDK_INT < 34) {
                                    @Suppress("DEPRECATION")
                                    source.recycle()
                                }
                            }
                        }
                    } else {
                        if (Build.VERSION.SDK_INT < 34) {
                            @Suppress("DEPRECATION")
                            source?.recycle()
                        }

                        if (triggerType != null) {
                            lastEventTime = eventTime
                            handler.postDelayed({ handleClipboardChange(triggerType) }, 50)
                        }
                    }
                }

                else -> Unit
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in onAccessibilityEvent", e)
        }
    }

    // ── Android 13+ SystemUI ClipboardOverlay detection ──────────────────────

    private data class SystemUiOverlayResult(
        val found: Boolean,
        val previewText: String
    )

    /**
     * Inspects a `com.android.systemui` `TYPE_WINDOW_STATE_CHANGED` or
     * `TYPE_WINDOW_CONTENT_CHANGED` event for Android 13+ / OEM `ClipboardOverlay` views.
     *
     * Deduplicates per overlay `windowId` and preview text so an overlay staying visible for
     * ~6 seconds (expanding, minimizing, or dismissing) triggers at most one clipboard read,
     * while a second consecutive copy that updates the active overlay (`CLIPBOARD_OVERLAY_UPDATED`)
     * still triggers a fresh read.
     */
    private fun handleSystemUiClipboardOverlayEvent(event: AccessibilityEvent) {
        val source = event.source ?: return
        val winId = event.windowId
        val srcId = source.viewIdResourceName

        // Fast main-thread rejection for high-frequency SystemUI status bar / shade / lockscreen roots.
        if (isSystemUiIgnoredContainerViewId(srcId)) {
            if (Build.VERSION.SDK_INT < 34) {
                @Suppress("DEPRECATION")
                source.recycle()
            }
            return
        }

        backgroundExecutor.execute {
            try {
                val result = findSystemUiClipboardOverlay(source, depth = 0)
                if (!result.found) return@execute

                val shouldTrigger: Boolean
                synchronized(this@ClipboardAccessibilityService) {
                    val now = SystemClock.elapsedRealtime()
                    val preview = result.previewText
                    if (winId >= 0 && winId != lastOverlayWindowId) {
                        lastOverlayWindowId = winId
                        lastOverlayWindowFirstSeenMs = now
                        lastOverlayPreview = preview
                        shouldTrigger = true
                    } else if (winId < 0 && now - lastOverlayWindowFirstSeenMs > 1500L) {
                        lastOverlayWindowFirstSeenMs = now
                        lastOverlayPreview = preview
                        shouldTrigger = true
                    } else if (
                        now - lastOverlayWindowFirstSeenMs <= 500L &&
                        lastOverlayPreview.isBlank() &&
                        preview.isNotBlank()
                    ) {
                        // Initial preview text finished inflating right after window creation.
                        lastOverlayPreview = preview
                        shouldTrigger = false
                    } else if (
                        now - lastOverlayWindowFirstSeenMs > 500L &&
                        preview.isNotBlank() &&
                        preview != lastOverlayPreview
                    ) {
                        // User copied new content while the existing overlay was still visible.
                        lastOverlayWindowFirstSeenMs = now
                        lastOverlayPreview = preview
                        shouldTrigger = true
                    } else {
                        shouldTrigger = false
                    }
                }

                if (shouldTrigger) {
                    handler.postDelayed({ handleClipboardChange("SystemUI ClipboardOverlay") }, 50)
                }
            } finally {
                if (Build.VERSION.SDK_INT < 34) {
                    @Suppress("DEPRECATION")
                    source.recycle()
                }
            }
        }
    }

    /**
     * Bounded DFS (`depth <= 5`) over a `com.android.systemui` subtree looking for
     * `ClipboardOverlay` view IDs (`clipboard_ui`, `clipboard_preview`, `clipboard_overlay`,
     * `clipboard_content`, `remote_copy`) and capturing any preview text if present.
     */
    private fun findSystemUiClipboardOverlay(
        node: AccessibilityNodeInfo?,
        depth: Int
    ): SystemUiOverlayResult {
        if (node == null || depth > 5) return SystemUiOverlayResult(false, "")
        val viewId = node.viewIdResourceName ?: ""
        if (isSystemUiIgnoredContainerViewId(viewId)) return SystemUiOverlayResult(false, "")

        var matched = isSystemUiClipboardOverlayViewId(viewId)
        var preview = if (
            viewId.contains("clipboard_preview", ignoreCase = true) ||
            viewId.endsWith(":id/text_preview", ignoreCase = true)
        ) {
            node.text?.toString()?.trim().orEmpty()
        } else {
            ""
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val childRes = findSystemUiClipboardOverlay(child, depth + 1)
            if (Build.VERSION.SDK_INT < 34) {
                @Suppress("DEPRECATION")
                child.recycle()
            }
            if (childRes.found) matched = true
            if (preview.isEmpty() && childRes.previewText.isNotEmpty()) {
                preview = childRes.previewText
            }
            if (matched && preview.isNotEmpty()) {
                return SystemUiOverlayResult(true, preview)
            }
        }
        return SystemUiOverlayResult(matched, preview)
    }

    // ── DFS copy node search ──────────────────────────────────────────────────

    /**
     * Performs a depth-first search of the accessibility node tree rooted at [node],
     * looking for evidence that a "Copy" action was performed.
     *
     * Each non-editable node is inspected for combined text / contentDescription / viewId:
     * - For click events (`isClick == true`): matches `copyWordsCache`, `copiedWordsCache`,
     *   or `viewId.contains("copy", ignoreCase = true)`.
     * - For passive window events (`isClick == false`): matches ONLY `copiedWordsCache`.
     *
     * `ACTION_COPY` is intentionally excluded because editable fields advertise it during
     * normal text selection and typing. Nodes whose combined text matches [COPYRIGHT_WORDS]
     * are skipped immediately to prevent false positives from copyright notices. Invisible
     * nodes are also skipped. The search is bounded to a maximum depth of 5.
     *
     * @param node    The root node to search from (may be `null`).
     * @param depth   Current recursion depth; starts at 0.
     * @param isClick `true` when called from a [AccessibilityEvent.TYPE_VIEW_CLICKED]
     *                event, which enables more aggressive matching via [COPY_WORDS].
     * @return `true` if a copy-related node was found anywhere in the subtree.
     */
    private fun dfsFindCopy(
        node: AccessibilityNodeInfo?,
        depth: Int = 0,
        isClick: Boolean = true
    ): Boolean {
        if (node == null || depth > 5) return false
        // For click events a dismissing ContextMenu/PopupMenu item can flip to invisible
        // before the background DFS thread executes.
        if (!isClick && !node.isVisibleToUser) return false

        val text        = node.text?.toString() ?: ""
        val contentDesc = node.contentDescription?.toString() ?: ""
        val viewId      = node.viewIdResourceName ?: ""

        val maxLen = if (isClick) MAX_COPY_LABEL_LENGTH else MAX_COPIED_BANNER_LENGTH
        if (!node.isEditable && !((text.length > maxLen || contentDesc.length > maxLen) && viewId.isEmpty())) {
            val combined = "$text $contentDesc $viewId".trim()

            if (containsCopyrightWord(combined)) return false

            val hasCopy   = isClick && containsCopyWord(combined)
            val hasCopied = containsCopiedWord(combined)
            if (isClick && (hasCopy || hasCopied || viewId.contains("copy", ignoreCase = true))) return true
            if (!isClick && hasCopied) return true
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = dfsFindCopy(child, depth + 1, isClick)
            // Release the child node's native reference on API < 34 to prevent memory leaks.
            // Above API 33 the framework handles this automatically.
            if (Build.VERSION.SDK_INT < 34) {
                @Suppress("DEPRECATION")
                child.recycle()
            }
            if (found) return true
        }
        return false
    }

    private var copyWordsCache = emptySet<String>()
    private var copiedWordsCache = emptySet<String>()

    private fun containsCopyWord(text: String): Boolean = matchesWordSet(text, copyWordsCache)
    private fun containsCopiedWord(text: String): Boolean = matchesWordSet(text, copiedWordsCache)

    private fun containsCopyrightWord(text: String): Boolean {
        val lower = text.lowercase()
        return COPYRIGHT_WORDS.any { lower.contains(it.lowercase()) }
    }

    private fun handleClipboardChange(trigger: String = "Unknown") {
        if (ignoreNextChange || isOutboundSuppressed()) return
        if (!DeviceManager.isSyncToMacEnabled(this)) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastGhostLaunchTime < GHOST_LAUNCH_DEBOUNCE_MS) return
        lastGhostLaunchTime = now
        try {
            ClipboardGhostActivity.readFromClipboard(this)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch ghost activity", e)
        }
    }

    // ── Firestore inbound listener (Mac → Android) ────────────────────────────

    /**
     * Attaches a Firestore real-time listener (via [FirestoreManager.listenToClipboard])
     * ONLY when Hybrid mode is active, Full Offline Mode is off, and Mac→Android sync is
     * enabled. Detaches any existing listener when those conditions are not met so no
     * idle gRPC socket drains battery in local/offline mode.
     */
    private fun startFirestoreListener() {
        firestoreListener?.remove()
        firestoreListener = null

        val shouldListen = !DeviceManager.isFullOfflineModeEnabled(this) &&
            DeviceManager.getSyncMode(this) == "hybrid" &&
            DeviceManager.isSyncFromMacEnabled(this)
        if (!shouldListen) return

        firestoreListener = FirestoreManager.listenToClipboard(this) { content: String ->
            try {
                if (content.isBlank() ||
                    content == lastSyncedContent ||
                    content == lastClipboardContent) return@listenToClipboard

                ignoreNextChange = true
                suppressOutboundDetection(IGNORE_LOCAL_CHANGE_MS)
                handler.removeCallbacks(clearIgnoreRunnable)

                lastClipboardContent  = content
                recordSyncedClipboard(content, hashSHA256(content))

                ClipboardGhostActivity.copyToClipboard(this@ClipboardAccessibilityService, content)
                handler.postDelayed(clearIgnoreRunnable, IGNORE_LOCAL_CHANGE_MS)

            } catch (e: Exception) {
                Log.e(TAG, "Error in Firestore listener", e)
                ignoreNextChange = false
            }
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Returns `true` if [event] originates from the active Input Method (keyboard) window
     * or the current default IME package, so typing/autocomplete taps never trigger reads.
     */
    private fun isFromIme(event: AccessibilityEvent, pkg: String?): Boolean {
        val inImeWindow = runCatching {
            windows.firstOrNull { it.id == event.windowId }?.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
        }.getOrDefault(false)
        if (inImeWindow) return true
        if (pkg != null) {
            val defaultImePkg = runCatching {
                Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
                    ?.substringBefore('/')
            }.getOrNull()
            if (pkg == defaultImePkg) return true
        }
        return false
    }

    // Games emit high-volume accessibility events and rarely involve clipboard copy actions.
    private fun isGameApp(packageName: String): Boolean {
        gameAppCache.get(packageName)?.let { return it }
        val isGame = try {
            packageManager.getApplicationInfo(packageName, 0).category == ApplicationInfo.CATEGORY_GAME
        } catch (_: Exception) {
            false
        }
        gameAppCache.put(packageName, isGame)
        return isGame
    }
}
