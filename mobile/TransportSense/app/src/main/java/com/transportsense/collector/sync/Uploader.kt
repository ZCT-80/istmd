package com.transportsense.collector.sync

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

class PreparedFile(
    val name: String,
    val rawSize: Long,
    val rawSha256: String,
    val rows: Long,
    val gz: File,
    val gzSha256: String,
)

/** Uploads one finished session folder. Resumable at file level (the server reports what it already has). */
object Uploader {

    fun uploadId(meta: JSONObject, deviceId: String): String =
        "${meta.optString("session_id")}_${meta.optString("position")}_${deviceId.replace("-", "").take(12)}"

    fun upload(ctx: Context, dir: File, cfg: SyncConfig) {
        val metaFile = File(dir, "meta.json")
        if (!metaFile.isFile) throw UploadException("meta.json missing", retryable = false)
        val meta = JSONObject(metaFile.readText())
        val id = uploadId(meta, cfg.deviceId)
        val client = ApiClient(cfg.serverUrl, cfg.apiToken, cfg.deviceId)
        val csvFiles = SyncStore.dataFiles(dir).filter { it.name.endsWith(".csv") }

        val work = File(ctx.cacheDir, "upload/${dir.name}")
        work.deleteRecursively()
        work.mkdirs()
        try {
            val prepared = csvFiles.map { prepare(it, work) }

            val body = JSONObject().apply {
                put("upload_id", id)
                put("session_id", meta.optString("session_id"))
                put("position", meta.optString("position"))
                put("label", meta.optString("label"))
                put("rate_hz", meta.optInt("rate_hz"))
                put("status", meta.optString("status"))
                put("device_id", cfg.deviceId)
                put("device", JSONObject().apply {
                    put("manufacturer", Build.MANUFACTURER)
                    put("model", Build.MODEL)
                    put("android", Build.VERSION.RELEASE)
                    put("sdk", Build.VERSION.SDK_INT)
                })
                put("meta", meta)
                put("files", JSONArray().apply {
                    prepared.forEach { p ->
                        put(JSONObject().apply {
                            put("name", p.name)
                            put("size", p.rawSize)
                            put("sha256", p.rawSha256)
                            put("rows", p.rows)
                            put("compressed_size", p.gz.length())
                        })
                    }
                })
            }
            SyncStore.update(dir) { it.copy(uploadId = id) }

            val resp = client.createUpload(body)
            if (resp.optString("status") == "imported") return

            val received = mutableMapOf<String, String>()
            resp.optJSONArray("received_files")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    received[o.optString("name")] = o.optString("sha256")
                }
            }

            for (p in prepared) {
                if (received[p.name].equals(p.rawSha256, ignoreCase = true)) continue
                client.putFile(id, p)
                SyncStore.update(dir) { it.copy(uploadedFiles = it.uploadedFiles + (p.name to p.rawSha256)) }
            }

            val done = client.complete(id)
            val missing = done.optJSONArray("missing_files")
            if (missing != null && missing.length() > 0) {
                throw UploadException("Server reports missing files: $missing", retryable = true)
            }
        } finally {
            work.deleteRecursively()
        }
    }

    /** gzip + sha256 of the original and of the compressed file, in a single pass. */
    private fun prepare(src: File, workDir: File): PreparedFile {
        val rawDigest = MessageDigest.getInstance("SHA-256")
        val gzDigest = MessageDigest.getInstance("SHA-256")
        val gz = File(workDir, "${src.name}.gz")
        var rawSize = 0L
        var newlines = 0L
        GZIPOutputStream(DigestOutputStream(FileOutputStream(gz), gzDigest), 64 * 1024).use { out ->
            src.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    rawDigest.update(buf, 0, n)
                    for (i in 0 until n) if (buf[i] == '\n'.code.toByte()) newlines++
                    rawSize += n
                    out.write(buf, 0, n)
                }
            }
        }
        return PreparedFile(
            name = src.name,
            rawSize = rawSize,
            rawSha256 = rawDigest.digest().toHex(),
            rows = (newlines - 1).coerceAtLeast(0), // minus header line
            gz = gz,
            gzSha256 = gzDigest.digest().toHex(),
        )
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
