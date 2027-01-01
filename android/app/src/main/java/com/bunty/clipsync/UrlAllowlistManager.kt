package com.bunty.clipsync

import android.content.Context
import android.net.Uri

/**
 * Validates URLs delivered via FCM push messages (`downloadUrl`, `actionUrl`)
 * against trusted domains before opening them in the browser.
 */
object UrlAllowlistManager {

    private const val PREFS_NAME = "url_allowlist_prefs"
    private const val KEY_USER_DOMAINS = "user_domains"

    val DEFAULT_DOMAINS: Set<String> = setOf(
        "github.com",
        "forms.gle",
        "docs.google.com"
    )

    fun getAllowedDomains(context: Context): Set<String> {
        return DEFAULT_DOMAINS + getUserDomains(context)
    }

    fun getUserDomains(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_USER_DOMAINS, "") ?: ""
        if (raw.isBlank()) return emptySet()
        return raw.split(",")
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    fun addUserDomain(context: Context, domain: String) {
        val normalised = domain.trim().lowercase()
        if (normalised.isEmpty()) return
        val current = getUserDomains(context).toMutableSet()
        current.add(normalised)
        saveUserDomains(context, current)
    }

    fun removeUserDomain(context: Context, domain: String) {
        val normalised = domain.trim().lowercase()
        val current = getUserDomains(context).toMutableSet()
        current.remove(normalised)
        saveUserDomains(context, current)
    }

    fun isUrlTrusted(context: Context, url: String): Boolean {
        if (url.isBlank()) return true

        val parsed = try {
            Uri.parse(url.trim())
        } catch (_: Exception) {
            return false
        }
        val scheme = parsed.scheme?.lowercase() ?: return false
        if (scheme != "https" && scheme != "http") return false
        if (!parsed.userInfo.isNullOrEmpty()) return false
        val host = parsed.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return false

        val allowedDomains = getAllowedDomains(context)
        return allowedDomains.any { domain ->
            host == domain || host.endsWith(".$domain")
        }
    }

    fun extractHost(url: String): String {
        return try {
            Uri.parse(url).host ?: url
        } catch (_: Exception) {
            url
        }
    }

    private fun saveUserDomains(context: Context, domains: Set<String>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_USER_DOMAINS, domains.joinToString(",")).apply()
    }
}
