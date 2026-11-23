package com.transportsense.collector.sync

import com.transportsense.collector.BuildConfig
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * @param retryable network problems / 5xx / 429 → try again later
 * @param auth      401 / 403 → wrong token, stop until the settings change
 */
class UploadException(message: String, val retryable: Boolean, val auth: Boolean = false) : Exception(message)

/**
 * Minimal client for the TransportSense ingest API (see docs/API.md).
 * Uses HttpURLConnection with fixed-length streaming, so large files are never held in memory.
 */
class ApiClient(baseUrl: String, private val token: String, private val deviceId: String) {
    private val base = baseUrl.trim().trimEnd('/')

    fun health(): JSONObject = request("GET", "/api/v1/health")

    fun createUpload(body: JSONObject): JSONObject = request("POST", "/api/v1/uploads", json = body)

    fun putFile(uploadId: String, f: PreparedFile): JSONObject = request(
        "PUT", "/api/v1/uploads/${enc(uploadId)}/files/${enc(f.name)}",
        file = f.gz,
        contentType = "application/gzip",
        extraHeaders = mapOf(
            "X-Content-SHA256" to f.gzSha256,
            "X-Original-SHA256" to f.rawSha256,
            "X-Original-Size" to f.rawSize.toString(),
        ),
    )

    fun complete(uploadId: String): JSONObject = request("POST", "/api/v1/uploads/${enc(uploadId)}/complete", json = JSONObject())

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun request(
        method: String,
        path: String,
        json: JSONObject? = null,
        file: File? = null,
        contentType: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): JSONObject {
        val conn = try {
            URL(base + path).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw UploadException("Invalid server URL: ${e.message}", retryable = false)
        }
        try {
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = 120_000
            conn.useCaches = false
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "TransportSense/${BuildConfig.VERSION_NAME}")
            conn.setRequestProperty("X-Device-Id", deviceId)
            if (token.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $token")
            extraHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }

            when {
                json != null -> {
                    val bytes = json.toString().toByteArray(Charsets.UTF_8)
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.setFixedLengthStreamingMode(bytes.size)
                    conn.outputStream.use { it.write(bytes) }
                }
                file != null -> {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", contentType ?: "application/octet-stream")
                    conn.setFixedLengthStreamingMode(file.length())
                    conn.outputStream.use { out -> file.inputStream().use { it.copyTo(out, 64 * 1024) } }
                }
            }

            val code = conn.responseCode
            val text = (if (code >= 400) conn.errorStream else conn.inputStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code in 200..299) {
                return if (text.isBlank()) JSONObject() else try {
                    JSONObject(text)
                } catch (e: JSONException) {
                    throw UploadException("Server returned invalid JSON (HTTP $code)", retryable = true)
                }
            }
            val detail = runCatching { JSONObject(text).optString("error") }.getOrNull()?.ifBlank { null } ?: text.take(200)
            val msg = "HTTP $code on $method $path${if (detail.isNotBlank()) ": $detail" else ""}"
            throw when (code) {
                401, 403 -> UploadException(msg, retryable = false, auth = true)
                408, 409, 425, 429 -> UploadException(msg, retryable = true)
                in 500..599 -> UploadException(msg, retryable = true)
                else -> UploadException(msg, retryable = false)
            }
        } catch (e: UploadException) {
            throw e
        } catch (e: IOException) {
            throw UploadException("Network error: ${e.message ?: e.javaClass.simpleName}", retryable = true)
        } finally {
            conn.disconnect()
        }
    }
}
