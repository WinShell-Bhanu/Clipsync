package com.bunty.clipsync

import java.util.regex.Pattern

object HelperUtils {

    // Compiled once because clipboard listeners can invoke OTP checks frequently.
    private val OTP_PATTERN = Pattern.compile(
        "\\b(\\d{4,8})\\b|\\b(\\d{3}[-\\s]\\d{3})\\b|\\b([A-Za-z]{1,4}-?\\d{3,8})\\b"
    )

    fun isOTP(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        if (text.length > 100) return false
        return OTP_PATTERN.matcher(text).find()
    }

    fun extractOTP(text: String?): String? {
        if (text.isNullOrEmpty()) return null
        if (text.length > 300) return null

        val matcher = OTP_PATTERN.matcher(text)
        return if (matcher.find()) matcher.group(0) else null
    }
}
