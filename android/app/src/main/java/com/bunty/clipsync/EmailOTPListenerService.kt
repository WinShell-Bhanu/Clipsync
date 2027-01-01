package com.bunty.clipsync

import android.app.Notification
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.widget.Toast

/** Monitors email and messaging notifications for OTP codes and forwards them to the paired Mac. */
class EmailOTPListenerService : NotificationListenerService() {

    // Toast must run on the main thread; onNotificationPosted arrives on a binder thread.
    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        private const val TAG = "EmailOTPListener"

        private val stateLock = Any()
        @Volatile private var lastProcessedTime = 0L
        @Volatile private var lastProcessedOTP = ""

        // Absorbs rapid badge-update notifications for the same message.
        private const val MIN_PROCESSING_INTERVAL = 2000L

        private val EMAIL_APP_PACKAGES = setOf(
            // Email apps
            "com.google.android.gm",
            "com.microsoft.office.outlook",
            "com.yahoo.mobile.client.android.mail",
            "com.samsung.android.email.provider",
            "ch.protonmail.android",
            "me.bluemail.mail",
            "com.android.email",
            "com.fsck.k9",
            "com.apple.android.mail",
            // SMS / Messaging apps
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.android.mms",
            "com.android.messaging",
            "org.thoughtcrime.securesms",
            "com.whatsapp",
            "com.whatsapp.w4b",
            "org.telegram.messenger",
            "com.bbm",
            "com.viber.voip",
            "com.snapchat.android",
            "com.instagram.android",
            "com.facebook.orca",
            "com.truecaller"
        )

        private val OTP_KEYWORDS = listOf(
            // English
            "otp",
            "verification code",
            "one time password",
            "one time verification",
            "one-time password",
            "one-time verification",
            "security code",
            "code",
            "two factor authentication",
            "2fa",
            "passcode",
            "pin",
            // Hindi
            "ओटीपी",
            "सत्यापन कोड",
            "एकबारगी पासवर्ड",
            "सुरक्षा कोड",
            // Bengali
            "যাচাইকরণ কোড",
            "ওটিপি",
            // Telugu
            "ధృవీకరణ కోడ్",
            "ఓటీపీ",
            // Tamil
            "சரிபார்ப்பு குறியீடு",
            // Gujarati
            "ઓટીપી", "ચકાસણી કોડ",
            // Kannada
            "ಒಟಿಪಿ", "ಪರಿಶೀಲನಾ ಕೋಡ್",
            // Malayalam
            "ഒടിപി", "സ്ഥിരീകരണ കോഡ്",
            // Marathi
            "सत्यापन कोड",
            // Punjabi
            "ਓਟੀਪੀ", "ਤਸਦੀਕ ਕੋਡ",
            // French
            "code de vérification",
            "mot de passe à usage unique",
            // German
            "verifizierungscode",
            // Spanish
            "código de verificación",
            // Arabic
            "رمز التحقق",
            // Turkish
            "doğrulama kodu",
            // Russian
            "код подтверждения",
            // Indonesian
            "kode verifikasi"
        )
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn == null) return

        if (!EMAIL_APP_PACKAGES.contains(sbn.packageName)) return
        if (!DeviceManager.isAutoSyncOTPsEnabled(applicationContext)) return

        val currentTime = System.currentTimeMillis()
        if (currentTime - lastProcessedTime < MIN_PROCESSING_INTERVAL) return

        try {
            val extras = sbn.notification?.extras ?: return

            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
            val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString() ?: ""
            val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString() ?: ""

            val fullContent = "$title $text $bigText $subText"
            if (fullContent.isBlank()) return

            if (containsOTPKeyword(fullContent)) {
                val otpCode = extractOTP(fullContent)

                val shouldProcess = otpCode != null && synchronized(stateLock) {
                    val now = System.currentTimeMillis()
                    if (otpCode != lastProcessedOTP && now - lastProcessedTime >= MIN_PROCESSING_INTERVAL) {
                        lastProcessedTime = now
                        lastProcessedOTP = otpCode
                        true
                    } else {
                        false
                    }
                }

                if (shouldProcess && otpCode != null) {
                    ClipboardGhostActivity.copyToClipboard(this, otpCode)
                    // Push directly over local sync so deduplication in the ghost-activity
                    // read-back cannot drop the OTP.
                    LocalSyncManager.onClipboardContent(this, otpCode)
                    OTPNotificationService.notifyOTPDetected(this, otpCode)

                    mainHandler.post {
                        Toast.makeText(
                            this@EmailOTPListenerService,
                            "Email OTP copied",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error processing email notification", e)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        synchronized(stateLock) {
            lastProcessedTime = 0L
            lastProcessedOTP = ""
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        mainHandler.removeCallbacksAndMessages(null)
    }

    private fun getAppName(packageName: String): String {
        return when (packageName) {
            "com.google.android.gm" -> "Gmail"
            "com.microsoft.office.outlook" -> "Outlook"
            "com.yahoo.mobile.client.android.mail" -> "Yahoo Mail"
            "com.samsung.android.email.provider" -> "Samsung Email"
            "ch.protonmail.android" -> "ProtonMail"
            "me.bluemail.mail" -> "BlueMail"
            "com.android.email" -> "Email"
            "com.fsck.k9" -> "K-9 Mail"
            else -> packageName
        }
    }

    private fun containsOTPKeyword(content: String): Boolean {
        return OTPListeningService.containsOtpKeyword(content, OTP_KEYWORDS)
    }

    private fun extractOTP(content: String): String? {
        val pattern1 = Regex("""\b(\d{4,8})\b""")
        val pattern2 = Regex("""(\d{3,4})[\s\-](\d{3,4})""")

        for (match in pattern1.findAll(content)) {
            val code = match.groupValues[1]
            if (isValidOTP(code, content, match.range)) return code
        }

        val match2 = pattern2.find(content)
        if (match2 != null) {
            val combined = match2.groupValues[1] + match2.groupValues[2]
            if (combined.length in 4..8) return combined
        }

        return null
    }

    private fun isValidOTP(code: String, fullContent: String, range: IntRange): Boolean {
        if (code.length !in 4..8) return false

        val before = if (range.first > 0) fullContent[range.first - 1] else ' '
        val after = if (range.last < fullContent.length - 1) fullContent[range.last + 1] else ' '

        // Reject digits embedded inside longer sequences (e.g. phone numbers).
        if (before.isDigit() || after.isDigit()) return false

        val allowed = setOf(' ', '\n', '\r', '\t', '.', ':', '-', ',', '(', ')', '[', ']', '<', '>')
        if (!allowed.contains(before) && !before.isLetter()) return false
        if (!allowed.contains(after) && !after.isLetter()) return false

        return true
    }
}
