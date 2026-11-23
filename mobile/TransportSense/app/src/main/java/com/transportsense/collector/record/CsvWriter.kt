package com.transportsense.collector.record

import android.util.Log
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter

/** Thread-safe buffered CSV writer. Write errors (e.g. disk full) are logged, never thrown. */
class CsvWriter(val file: File, header: String) : Closeable {
    private val writer = BufferedWriter(OutputStreamWriter(FileOutputStream(file), Charsets.UTF_8), 1 shl 16)
    private var closed = false

    @Volatile
    var rows: Long = 0
        private set

    @Volatile
    var failed: Boolean = false
        private set

    init {
        writer.write(header)
        writer.write("\n")
    }

    @Synchronized
    fun line(row: CharSequence) {
        if (closed || failed) return
        try {
            writer.append(row)
            writer.write("\n")
            rows++
        } catch (e: Exception) {
            failed = true
            Log.e("CsvWriter", "write failed: ${file.name}", e)
        }
    }

    @Synchronized
    fun flush() {
        if (!closed) runCatching { writer.flush() }
    }

    @Synchronized
    override fun close() {
        if (!closed) {
            closed = true
            runCatching { writer.flush() }
            runCatching { writer.close() }
        }
    }
}
