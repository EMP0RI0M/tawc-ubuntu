package me.phie.tawc.codync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Thin HTTP client for Codync's Rust host (`host/src/api/http.rs`).
 *
 * Communicates with either the local Ubuntu host or a configured remote host
 * over [CodyncHostConfig.baseUrl].
 */
object CodyncApiClient {

    suspend fun callApi(
        config: CodyncHostConfig,
        method: String,
        body: JSONObject = JSONObject(),
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${config.baseUrl}/api/$method"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4_000
                readTimeout = 10_000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            try {
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    throw IOException("HTTP $code from /api/$method${if (text.isNotBlank()) ": $text" else ""}")
                }
                if (text.isBlank()) JSONObject() else JSONObject(text)
            } finally {
                conn.disconnect()
            }
        }
    }
}
