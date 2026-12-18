package com.transportsense.collector.ui

import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Fmt {
    fun clock(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
    }

    fun duration(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return when {
            h > 0 -> "${h}h ${m}m"
            m > 0 -> "${m}m ${sec}s"
            else -> "${sec}s"
        }
    }

    fun bytes(b: Long): String = when {
        b >= 1L shl 30 -> String.format(Locale.US, "%.2f GB", b / (1L shl 30).toDouble())
        b >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", b / (1L shl 20).toDouble())
        b >= 1L shl 10 -> String.format(Locale.US, "%.0f KB", b / (1L shl 10).toDouble())
        else -> "$b B"
    }

    fun megabytes(mb: Long): String = if (mb < 0) "?" else if (mb >= 1024) String.format(Locale.US, "%.1f GB", mb / 1024.0) else "$mb MB"

    fun count(n: Long): String = NumberFormat.getIntegerInstance(Locale.US).format(n)

    fun hz(v: Float): String = String.format(Locale.US, "%.1f Hz", v)

    fun time(wallMs: Long): String = SimpleDateFormat("HH:mm", Locale.US).format(Date(wallMs))

    fun day(day: String): String = runCatching {
        val d = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(day)!!
        SimpleDateFormat("EEE, d MMM yyyy", Locale.US).format(d)
    }.getOrDefault(day)

    fun signedMs(v: Long): String = if (v >= 0) "+$v ms" else "$v ms"
}
