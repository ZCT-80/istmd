package com.transportsense.collector.sync

import org.json.JSONObject
import java.io.File

object UploadState {
    const val PENDING = "pending"
    const val UPLOADING = "uploading"
    const val UPLOADED = "uploaded"
    const val FAILED = "failed"
}

/** Export / upload bookkeeping of one session, stored as sync.json inside the session folder. */
data class SyncStatus(
    val exported: Boolean = false,
    val exportPath: String? = null,
    val exportError: String? = null,
    val uploadState: String = UploadState.PENDING,
    /** file name -> sha256 of the original file, as confirmed by the server */
    val uploadedFiles: Map<String, String> = emptyMap(),
    val uploadId: String? = null,
    val lastError: String? = null,
    val authError: Boolean = false,
    val attempts: Int = 0,
    val uploadedAtMs: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("exported", exported)
        put("export_path", exportPath ?: "")
        put("export_error", exportError ?: "")
        put("upload_state", uploadState)
        put("uploaded_files", JSONObject().apply { uploadedFiles.forEach { (k, v) -> put(k, v) } })
        put("upload_id", uploadId ?: "")
        put("last_error", lastError ?: "")
        put("auth_error", authError)
        put("attempts", attempts)
        put("uploaded_at_ms", uploadedAtMs)
    }

    companion object {
        fun fromJson(o: JSONObject): SyncStatus {
            val files = o.optJSONObject("uploaded_files")
            val map = mutableMapOf<String, String>()
            files?.keys()?.forEach { k -> map[k] = files.optString(k) }
            return SyncStatus(
                exported = o.optBoolean("exported"),
                exportPath = o.optString("export_path").ifBlank { null },
                exportError = o.optString("export_error").ifBlank { null },
                uploadState = o.optString("upload_state", UploadState.PENDING),
                uploadedFiles = map,
                uploadId = o.optString("upload_id").ifBlank { null },
                lastError = o.optString("last_error").ifBlank { null },
                authError = o.optBoolean("auth_error"),
                attempts = o.optInt("attempts"),
                uploadedAtMs = o.optLong("uploaded_at_ms"),
            )
        }
    }
}

object SyncStore {
    const val FILE = "sync.json"

    fun read(dir: File): SyncStatus = synchronized(this) {
        val f = File(dir, FILE)
        if (!f.isFile) SyncStatus()
        else runCatching { SyncStatus.fromJson(JSONObject(f.readText())) }.getOrDefault(SyncStatus())
    }

    fun update(dir: File, change: (SyncStatus) -> SyncStatus): SyncStatus = synchronized(this) {
        val next = change(read(dir))
        val tmp = File(dir, "$FILE.tmp")
        tmp.writeText(next.toJson().toString(2))
        if (!tmp.renameTo(File(dir, FILE))) {
            File(dir, FILE).writeText(next.toJson().toString(2))
            tmp.delete()
        }
        next
    }

    /** Files that belong to the recorded data (no bookkeeping files). */
    fun dataFiles(dir: File): List<File> =
        dir.listFiles()
            ?.filter { it.isFile && it.name != FILE && !it.name.endsWith(".tmp") }
            ?.sortedBy { it.name }
            ?: emptyList()
}
