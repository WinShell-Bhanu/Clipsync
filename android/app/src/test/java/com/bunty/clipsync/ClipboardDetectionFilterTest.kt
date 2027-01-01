package com.bunty.clipsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardDetectionFilterTest {

    private val copyWords = setOf(
        "copy", "कॉपी", "コピー", "复制", "복사"
    )

    private val copiedWords = setOf(
        "copied", "कॉपी किया", "已复制", "コピーしました"
    )

    @Test
    fun matchesWordSet_positiveAsciiCases() {
        assertTrue(ClipboardAccessibilityService.matchesWordSet("Copy", copyWords))
        assertTrue(ClipboardAccessibilityService.matchesWordSet("Copy link", copyWords))
        assertTrue(ClipboardAccessibilityService.matchesWordSet("CopyLink", copyWords))
        assertTrue(ClipboardAccessibilityService.matchesWordSet("copy_url", copyWords))
        assertTrue(ClipboardAccessibilityService.matchesWordSet("Copied", copiedWords))
        assertTrue(ClipboardAccessibilityService.matchesWordSet("Copied to clipboard", copiedWords))
        assertTrue(ClipboardAccessibilityService.matchesWordSet("Copied!", copiedWords))
    }

    @Test
    fun matchesWordSet_positiveNonLatinCases() {
        assertTrue(ClipboardAccessibilityService.matchesWordSet("कॉपी", copyWords))
        assertTrue(ClipboardAccessibilityService.matchesWordSet("コピー", copyWords))
        assertTrue(ClipboardAccessibilityService.matchesWordSet("复制", copyWords))
        assertTrue(ClipboardAccessibilityService.matchesWordSet("복사", copyWords))
        assertTrue(ClipboardAccessibilityService.matchesWordSet("कॉपी किया गया", copiedWords))
        assertTrue(ClipboardAccessibilityService.matchesWordSet("已复制", copiedWords))
        assertTrue(ClipboardAccessibilityService.matchesWordSet("コピーしました", copiedWords))
    }

    @Test
    fun matchesWordSet_negativeCases() {
        assertFalse(ClipboardAccessibilityService.matchesWordSet("", copyWords))
        assertFalse(ClipboardAccessibilityService.matchesWordSet("   ", copyWords))
        assertFalse(ClipboardAccessibilityService.matchesWordSet("Photocopy", copyWords))
        assertFalse(ClipboardAccessibilityService.matchesWordSet("Copyright 2026", copyWords))
        assertFalse(ClipboardAccessibilityService.matchesWordSet("copying", copyWords))
        assertFalse(ClipboardAccessibilityService.matchesWordSet("copywriting", copyWords))
        assertFalse(ClipboardAccessibilityService.matchesWordSet("hardcopy", copyWords))
        assertFalse(ClipboardAccessibilityService.matchesWordSet("copycat", copyWords))
    }

    @Test
    fun isTransientConfirmationWindow_classifiesCorrectly() {
        assertTrue(ClipboardAccessibilityService.isTransientConfirmationWindow("com.android.systemui", "android.widget.FrameLayout"))
        assertTrue(ClipboardAccessibilityService.isTransientConfirmationWindow("com.example.app", "android.widget.Toast"))
        assertTrue(ClipboardAccessibilityService.isTransientConfirmationWindow("com.example.app", "com.google.android.material.snackbar.Snackbar"))
        assertTrue(ClipboardAccessibilityService.isTransientConfirmationWindow("com.example.app", "android.widget.PopupWindow"))

        assertFalse(ClipboardAccessibilityService.isTransientConfirmationWindow("com.android.chrome", "org.chromium.chrome.browser.ChromeTabbedActivity"))
        assertFalse(ClipboardAccessibilityService.isTransientConfirmationWindow("com.android.chrome", "org.chromium.chrome.browser.omnibox.OmniboxDropdown"))
        assertFalse(ClipboardAccessibilityService.isTransientConfirmationWindow("com.android.chrome", "androidx.appcompat.widget.AutoCompletePopup"))
    }

    @Test
    fun isEditableClassName_detectsEditTextWidgets() {
        assertTrue(ClipboardAccessibilityService.isEditableClassName("android.widget.EditText"))
        assertTrue(ClipboardAccessibilityService.isEditableClassName("androidx.appcompat.widget.AppCompatEditText"))

        assertFalse(ClipboardAccessibilityService.isEditableClassName("android.widget.Button"))
        assertFalse(ClipboardAccessibilityService.isEditableClassName("android.widget.TextView"))
        assertFalse(ClipboardAccessibilityService.isEditableClassName(null))
    }

    @Test
    fun matchesAnyCopyItem_handlesContextMenuAndLongBanners() {
        val contextMenuItems = listOf(
            "+91 95497 97655",
            "Copy to clipboard",
            "Edit number before call",
            "Block number"
        )
        assertEquals(
            "Click (Copy Button)",
            ClipboardAccessibilityService.matchesAnyCopyItem(
                items = contextMenuItems,
                contentDesc = "",
                copyWords = copyWords,
                copiedWords = copiedWords,
                isClick = true
            )
        )

        val longBanner = listOf("Copied +91 95497 97655 to clipboard")
        assertEquals(
            "Passive (Copied)",
            ClipboardAccessibilityService.matchesAnyCopyItem(
                items = longBanner,
                contentDesc = "",
                copyWords = copyWords,
                copiedWords = copiedWords,
                isClick = false
            )
        )

        val longParagraph = listOf("a ".repeat(65) + "copy this text")
        assertNull(
            ClipboardAccessibilityService.matchesAnyCopyItem(
                items = longParagraph,
                contentDesc = "",
                copyWords = copyWords,
                copiedWords = copiedWords,
                isClick = true
            )
        )

        assertNull(
            ClipboardAccessibilityService.matchesAnyCopyItem(
                items = listOf("© 2026 Copy Corp"),
                contentDesc = "",
                copyWords = copyWords,
                copiedWords = copiedWords,
                isClick = true
            )
        )
    }

    @Test
    fun systemUiClipboardOverlayViewId_matchesAospAndNothingOsOnly() {
        assertTrue(ClipboardAccessibilityService.isSystemUiClipboardOverlayViewId("com.android.systemui:id/clipboard_ui"))
        assertTrue(ClipboardAccessibilityService.isSystemUiClipboardOverlayViewId("com.android.systemui:id/clipboard_preview"))
        assertTrue(ClipboardAccessibilityService.isSystemUiClipboardOverlayViewId("com.android.systemui:id/nt_clipboard_overlay"))
        assertTrue(ClipboardAccessibilityService.isSystemUiClipboardOverlayViewId("com.android.systemui:id/nt_overlay_clipboard_preview_long_side"))
        assertTrue(ClipboardAccessibilityService.isSystemUiClipboardOverlayViewId("com.android.systemui:id/clipboard_content_top"))
        assertTrue(ClipboardAccessibilityService.isSystemUiClipboardOverlayViewId("com.android.systemui:id/remote_copy_chip"))

        assertFalse(ClipboardAccessibilityService.isSystemUiClipboardOverlayViewId("com.android.systemui:id/scene_window_root"))
        assertFalse(ClipboardAccessibilityService.isSystemUiClipboardOverlayViewId("com.android.systemui:id/udfps_view"))
        assertFalse(ClipboardAccessibilityService.isSystemUiClipboardOverlayViewId("com.android.chrome:id/clipboard_preview"))
        assertFalse(ClipboardAccessibilityService.isSystemUiClipboardOverlayViewId(null))

        assertTrue(ClipboardAccessibilityService.isSystemUiIgnoredContainerViewId("com.android.systemui:id/scene_window_root"))
        assertTrue(ClipboardAccessibilityService.isSystemUiIgnoredContainerViewId("com.android.systemui:id/udfps_view"))
        assertTrue(ClipboardAccessibilityService.isSystemUiIgnoredContainerViewId("com.android.systemui:id/status_bar_container"))
        assertFalse(ClipboardAccessibilityService.isSystemUiIgnoredContainerViewId("com.android.systemui:id/clipboard_ui"))
    }

    @Test
    fun dedupCache_recordRestoreAndClearAllowRetry() {
        val original = "initial-clip"
        val failed = "failed-upload-clip"
        val originalHash = ClipboardAccessibilityService.hashSHA256(original)
        val failedHash = ClipboardAccessibilityService.hashSHA256(failed)

        ClipboardAccessibilityService.recordSyncedClipboard(original, originalHash)
        val prev = ClipboardAccessibilityService.recordSyncedClipboard(failed, failedHash)
        assertEquals(failed, ClipboardAccessibilityService.lastSyncedContent)
        assertEquals(failedHash, ClipboardAccessibilityService.lastReadClipboardHash)

        // Simulating setPrimaryClip failure restores both content and hash.
        ClipboardAccessibilityService.restoreSyncedClipboard(failed, prev)
        assertEquals(original, ClipboardAccessibilityService.lastSyncedContent)
        assertEquals(originalHash, ClipboardAccessibilityService.lastReadClipboardHash)

        // Simulating Firestore upload failure clears both content and hash so retries succeed.
        ClipboardAccessibilityService.clearDedupIfMatches(original, originalHash)
        assertEquals("", ClipboardAccessibilityService.lastSyncedContent)
        assertEquals("", ClipboardAccessibilityService.lastReadClipboardHash)
    }

    @Test
    fun containsOtpKeyword_enforcesAsciiWordBoundariesAndSupportsNonLatin() {
        val keywords = listOf("otp", "pin", "code", "2fa", "verification code", "ओटीपी", "رمز التحقق")

        assertTrue(OTPListeningService.containsOtpKeyword("Your OTP is 482910", keywords))
        assertTrue(OTPListeningService.containsOtpKeyword("Use PIN: 1234 to login", keywords))
        assertTrue(OTPListeningService.containsOtpKeyword("Security code is 998877.", keywords))
        assertTrue(OTPListeningService.containsOtpKeyword("Your 2FA is 654321", keywords))
        assertTrue(OTPListeningService.containsOtpKeyword("Verification code: 112233", keywords))
        assertTrue(OTPListeningService.containsOtpKeyword("आपका ओटीपी 482910 है", keywords))
        assertTrue(OTPListeningService.containsOtpKeyword("رمز التحقق الخاص بك 123456", keywords))

        assertFalse(OTPListeningService.containsOtpKeyword("", keywords))
        assertFalse(OTPListeningService.containsOtpKeyword("Your shopping order 12345 shipped", keywords))
        assertFalse(OTPListeningService.containsOtpKeyword("Share your opinion for 1000 points", keywords))
        assertFalse(OTPListeningService.containsOtpKeyword("Scan barcode 123456 at checkout", keywords))
        assertFalse(OTPListeningService.containsOtpKeyword("Delivery zipcode 94107 updated", keywords))
        assertFalse(OTPListeningService.containsOtpKeyword("Meet near the footpath 4455", keywords))
        assertFalse(OTPListeningService.containsOtpKeyword("Unicode value 1234", keywords))
    }

    @Test
    fun isSensitiveClip_handlesNullDescription() {
        assertFalse(ClipboardGhostActivity.isSensitiveClip(null))
    }
}
