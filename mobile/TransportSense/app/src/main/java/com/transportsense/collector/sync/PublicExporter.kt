package com.transportsense.collector.sync

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException

/**
 * Copies finished sessions to the public folder Documents/TransportSense/<day>/<session>/,
 * where they are visible in the Files app, over USB (MTP) and to backup / sync apps.
 * The app-private copy stays the source of truth for statistics and upload.
 */
object PublicExporter {
    const val ROOT = "TransportSense"
    val displayPath: String get() = "${Environment.DIRECTORY_DOCUMENTS}/$ROOT"

    /** Returns the relative path of the exported folder. */
    fun export(ctx: Context, sessionDir: File): String {
        val day = sessionDir.parentFile?.name ?: "unknown"
        val rel = "${Environment.DIRECTORY_DOCUMENTS}/$ROOT/$day/${sessionDir.name}"
        val files = SyncStore.dataFiles(sessionDir)
        if (files.isEmpty()) throw IOException("No files in ${sessionDir.name}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) exportMediaStore(ctx, rel, files) else exportLegacy(rel, files)
        return rel
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun exportMediaStore(ctx: Context, rel: String, files: List<File>) {
        val resolver = ctx.contentResolver
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relDir = "$rel/"
        for (f in files) {
            // Remove an earlier (possibly partial) copy made by this app, so no "name (1).csv" duplicates appear.
            runCatching {
                resolver.delete(
                    collection,
                    "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                    arrayOf(relDir, f.name),
                )
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(f))
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore insert failed for ${f.name}")
            try {
                val out = resolver.openOutputStream(uri) ?: throw IOException("Cannot open ${f.name}")
                out.use { o -> f.inputStream().use { it.copyTo(o, 64 * 1024) } }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun exportLegacy(rel: String, files: List<File>) {
        // Android 8/9: needs WRITE_EXTERNAL_STORAGE
        val target = File(Environment.getExternalStorageDirectory(), rel)
        if (!target.isDirectory && !target.mkdirs()) throw IOException("Cannot create ${target.absolutePath}")
        files.forEach { it.copyTo(File(target, it.name), overwrite = true) }
    }

    private fun mimeOf(f: File): String = when (f.extension.lowercase()) {
        "csv" -> "text/csv"
        "json" -> "application/json"
        else -> "application/octet-stream"
    }
}
