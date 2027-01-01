package com.bunty.clipsync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SmsMessage
import android.util.Log
import android.widget.Toast

/** Intercepts raw `SMS_RECEIVED` broadcasts to extract and sync OTPs before apps redact notification text. */
class OTPListeningService : BroadcastReceiver() {

    companion object {
        private const val TAG = "OTPListeningService"

        @Volatile private var lastProcessedTime = 0L

        // Guards against duplicate triggers when a multipart SMS arrives as separate PDU broadcasts.
        private const val MIN_PROCESSING_INTERVAL = 1000L

        internal fun containsOtpKeyword(message: String, keywords: Collection<String>): Boolean {
            if (message.isBlank() || keywords.isEmpty()) return false
            val lower = message.lowercase(java.util.Locale.ROOT)
            for (keyword in keywords) {
                if (keyword.isEmpty()) continue
                val isAsciiWord = keyword.all { it in 'a'..'z' || it in '0'..'9' }
                if (!isAsciiWord) {
                    if (lower.contains(keyword)) return true
                } else {
                    var startIndex = 0
                    while (true) {
                        val idx = lower.indexOf(keyword, startIndex)
                        if (idx == -1) break
                        val end = idx + keyword.length
                        val leftOk = idx == 0 || !lower[idx - 1].isLetterOrDigit()
                        val rightOk = end == lower.length || !lower[end].isLetterOrDigit()
                        if (leftOk && rightOk) return true
                        startIndex = idx + 1
                    }
                }
            }
            return false
        }

        private val OTP_KEYWORDS = listOf(
            // English
            "otp",
            "verification",
            "verify",
            "code",
            "passcode",
            "one time",
            "one-time",
            "authentication",
            "confirm",
            "security code",
            "pin",
            "2fa",
            "two-factor",
            "two factor",
            // Hindi
            "ओटीपी",
            "सत्यापन कोड",
            "एकबारगी पासवर्ड",
            "सुरक्षा कोड",
            // Bengali
            "যাচাইকরণ কোড",
            "ওটিপি",
            "নিরাপত্তা কোড",
            // Telugu
            "ధృవీకరణ కోడ్",
            "ఓటీపీ",
            // Tamil
            "சரிபார்ப்பு குறியீடு",
            "ஒருமுறை கடவுச்சொல்",
            // Gujarati
            "ઓટીપી",
            "ચકાસણી કોડ",
            // Kannada
            "ಒಟಿಪಿ",
            "ಪರಿಶೀಲನಾ ಕೋಡ್",
            // Malayalam
            "ഒടിപി",
            "സ്ഥിരീകരണ കോഡ്",
            // Marathi
            "ओटीपी",
            "सत्यापन कोड",
            // Punjabi
            "ਓਟੀਪੀ",
            "ਤਸਦੀਕ ਕੋਡ",
            // French
            "code de vérification",
            "mot de passe à usage unique",
            // German
            "verifizierungscode",
            "einmalpasswort",
            // Spanish
            "código de verificación",
            // Arabic
            "رمز التحقق",
            "كلمة المرور لمرة واحدة",
            // Turkish
            "doğrulama kodu",
            // Russian
            "код подтверждения",
            // Indonesian
            "kode verifikasi"
        )
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (!DeviceManager.isAutoSyncOTPsEnabled(context)) return

        val appContext = context.applicationContext
        val currentTime = System.currentTimeMillis()

        if (currentTime - lastProcessedTime < MIN_PROCESSING_INTERVAL) return

        try {
            val messages = extractSmsMessages(intent)
            // Concatenate multipart SMS PDUs from the same sender so keywords in part 1
            // and OTP digits in part 2 are matched together.
            val combinedBodies = messages
                .groupBy { it.originatingAddress.orEmpty() }
                .values
                .map { parts -> parts.joinToString("") { it.messageBody.orEmpty() } }

            for (messageBody in combinedBodies) {
                if (messageBody.isBlank()) continue

                if (containsOTPKeyword(messageBody)) {
                    val otpCode = extractOTP(messageBody)

                    if (otpCode != null) {
                        lastProcessedTime = currentTime

                        ClipboardGhostActivity.copyToClipboard(appContext, otpCode)
                        // Push directly over local sync because the ghost-activity read-back
                        // can be suppressed by deduplication in ClipboardAccessibilityService.
                        LocalSyncManager.onClipboardContent(appContext, otpCode)
                        OTPNotificationService.notifyOTPDetected(appContext, otpCode)
                        Toast.makeText(appContext, "OTP copied", Toast.LENGTH_SHORT).show()
                        break
                    }
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error processing SMS", e)
        }
    }

    private fun extractSmsMessages(intent: Intent): List<SmsMessage> {
        return try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent).toList()
        } catch (e: Exception) {
            Log.e(TAG, "Error extracting SMS messages", e)
            emptyList()
        }
    }

    private fun containsOTPKeyword(message: String): Boolean {
        return containsOtpKeyword(message, OTP_KEYWORDS)
    }

    private fun extractOTP(message: String): String? {
        val pattern1 = Regex("""\b(\d{4,8})\b""")
        val pattern2 = Regex("""(\d{3,4})[\s\-](\d{3,4})""")

        for (match in pattern1.findAll(message)) {
            val code = match.groupValues[1]
            if (isValidOTP(code, message, match.range)) {
                return code
            }
        }

        val match2 = pattern2.find(message)
        if (match2 != null) {
            val combined = match2.groupValues[1] + match2.groupValues[2]
            if (combined.length in 4..8) return combined
        }

        return null
    }

    private fun isValidOTP(code: String, fullMessage: String, range: IntRange): Boolean {
        if (code.length !in 4..8) return false

        val before = if (range.first > 0) fullMessage[range.first - 1] else ' '
        val after = if (range.last < fullMessage.length - 1) fullMessage[range.last + 1] else ' '

        // Reject digits embedded inside longer sequences (e.g. phone numbers or order IDs).
        if (before.isDigit() || after.isDigit()) return false

        val allowedChars = setOf(' ', '\n', '\r', '\t', '.', ':', '-', ',', '(', ')', '[', ']')
        if (!allowedChars.contains(before) && !before.isLetter() && before != ' ') return false
        if (!allowedChars.contains(after) && !after.isLetter() && after != ' ') return false

        return true
    }
}
