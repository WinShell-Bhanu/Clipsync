package com.bunty.clipsync

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/** Resolves the device's country code via IP lookup to select the closest Firebase region. */
object LocationHelper {

    suspend fun detectCountryCode(): String? {
        return withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                val url = URL("https://freeipapi.com/api/json/")
                connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "GET"
                connection.connectTimeout = 5000
                connection.readTimeout = 5000

                if (connection.responseCode == 200) {
                    val body = BufferedReader(InputStreamReader(connection.inputStream)).use { reader ->
                        reader.readText()
                    }
                    val json = JSONObject(body)
                    json.optString("countryCode", "")
                } else {
                    null
                }
            } catch (e: Exception) {
                Log.e("LocationHelper", "Error detecting location", e)
                null
            } finally {
                connection?.disconnect()
            }
        }
    }
}
