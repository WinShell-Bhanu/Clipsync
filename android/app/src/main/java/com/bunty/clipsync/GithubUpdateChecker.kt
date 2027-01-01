package com.bunty.clipsync

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object GithubUpdateChecker {
    private const val TAG = "GithubUpdateChecker"
    private const val REPO_URL = "https://api.github.com/repos/WinShell-Bhanu/Clipsync/releases/latest"

    private const val PREFS_NAME = "github_update_prefs"
    private const val KEY_LAST_CHECK_TIME = "last_check_time"
    private const val KEY_CACHED_VERSION = "cached_version"
    private const val KEY_CACHED_URL = "cached_url"
    private const val KEY_CACHED_NOTES = "cached_notes"

    private const val CACHE_DURATION_MS = 6 * 60 * 60 * 1000L

    data class GithubRelease(
        val version: String,
        val downloadUrl: String,
        val releaseNotes: String
    )

    // Explicit result type so Settings can show UpToDate vs Error accurately.
    sealed interface UpdateCheckResult {
        data class UpdateAvailable(val release: GithubRelease) : UpdateCheckResult
        data object UpToDate : UpdateCheckResult
        data class Error(val message: String) : UpdateCheckResult
    }

    // Preserved legacy API used by NewHomeScreen startup check.
    suspend fun checkForUpdate(context: Context): GithubRelease? {
        return when (val result = checkForUpdateDetailed(context, forceRefresh = false)) {
            is UpdateCheckResult.UpdateAvailable -> result.release
            else -> null
        }
    }

    suspend fun checkForUpdateDetailed(
        context: Context,
        forceRefresh: Boolean
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastCheckTime = prefs.getLong(KEY_LAST_CHECK_TIME, 0L)

        if (!forceRefresh && System.currentTimeMillis() - lastCheckTime < CACHE_DURATION_MS) {
            val cachedVersion = prefs.getString(KEY_CACHED_VERSION, null)
            val cachedUrl = prefs.getString(KEY_CACHED_URL, null)
            if (cachedVersion != null && cachedUrl != null) {
                val cachedNotes = prefs.getString(KEY_CACHED_NOTES, "New update available!") ?: "New update available!"
                val currentVersion = getInstalledVersionName(context)
                return@withContext if (isVersionNewer(currentVersion, cachedVersion)) {
                    UpdateCheckResult.UpdateAvailable(GithubRelease(cachedVersion, cachedUrl, cachedNotes))
                } else {
                    UpdateCheckResult.UpToDate
                }
            }
        }

        var connection: HttpURLConnection? = null
        try {
            val url = URL(REPO_URL)
            connection = url.openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/vnd.github.v3+json")
            connection.setRequestProperty("User-Agent", "ClipSync-Android-App")
            connection.connectTimeout = 5000
            connection.readTimeout = 5000

            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                val response = connection.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(response)

                var tagName = json.optString("tag_name", "")
                if (tagName.startsWith("v", ignoreCase = true)) {
                    tagName = tagName.substring(1)
                }

                val releaseNotes = json.optString("body", "New update available from GitHub!")
                val assets = json.optJSONArray("assets")
                var downloadUrl = ""

                if (assets != null && assets.length() > 0) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        val assetName = asset.optString("name", "")
                        if (assetName.endsWith(".apk", ignoreCase = true)) {
                            downloadUrl = asset.optString("browser_download_url", "")
                            break
                        }
                    }
                }

                if (tagName.isNotEmpty() && downloadUrl.isNotEmpty()) {
                    prefs.edit().apply {
                        putLong(KEY_LAST_CHECK_TIME, System.currentTimeMillis())
                        putString(KEY_CACHED_VERSION, tagName)
                        putString(KEY_CACHED_URL, downloadUrl)
                        putString(KEY_CACHED_NOTES, releaseNotes)
                        apply()
                    }
                    val currentVersion = getInstalledVersionName(context)
                    return@withContext if (isVersionNewer(currentVersion, tagName)) {
                        UpdateCheckResult.UpdateAvailable(GithubRelease(tagName, downloadUrl, releaseNotes))
                    } else {
                        UpdateCheckResult.UpToDate
                    }
                }
                return@withContext UpdateCheckResult.Error("No downloadable APK found in latest release.")
            } else if (code == 403 || code == 429) {
                return@withContext UpdateCheckResult.Error("Rate-limited by GitHub. Try again shortly.")
            } else {
                Log.e(TAG, "GitHub API returned $code")
                return@withContext UpdateCheckResult.Error("Server error (HTTP $code).")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching GitHub release", e)
            return@withContext UpdateCheckResult.Error("Couldn't reach GitHub. Check your internet.")
        } finally {
            connection?.disconnect()
        }
    }

    fun getInstalledVersionName(context: Context): String {
        return try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get local version", e)
            "0.0.0"
        }
    }

    fun isVersionNewer(currentVersion: String, newVersion: String): Boolean {
        try {
            val curTrim = currentVersion.trim().removePrefix("v").removePrefix("V")
            val newTrim = newVersion.trim().removePrefix("v").removePrefix("V")
            val curSplit = curTrim.split("-", limit = 2)
            val newSplit = newTrim.split("-", limit = 2)
            val curParts = curSplit[0].replace(Regex("[^0-9.]"), "").split(".").map { it.toIntOrNull() ?: 0 }
            val newParts = newSplit[0].replace(Regex("[^0-9.]"), "").split(".").map { it.toIntOrNull() ?: 0 }
            val maxLength = maxOf(curParts.size, newParts.size)
            for (i in 0 until maxLength) {
                val curPart = if (i < curParts.size) curParts[i] else 0
                val newPart = if (i < newParts.size) newParts[i] else 0
                if (newPart > curPart) return true
                if (newPart < curPart) return false
            }
            val curPre = curSplit.getOrNull(1)
            val newPre = newSplit.getOrNull(1)
            return when {
                curPre != null && newPre == null -> true
                curPre == null && newPre != null -> false
                curPre != null && newPre != null -> newPre > curPre
                else -> false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error comparing versions", e)
        }
        return false
    }

    fun clearCache(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .remove(KEY_LAST_CHECK_TIME)
            .apply()
    }
}
