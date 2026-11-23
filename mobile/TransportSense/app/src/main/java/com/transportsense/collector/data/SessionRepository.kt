package com.transportsense.collector.data

import android.content.Context
import com.transportsense.collector.model.Position
import com.transportsense.collector.model.TransportMode
import com.transportsense.collector.record.SessionRecorder
import com.transportsense.collector.sync.SyncStatus
import com.transportsense.collector.sync.SyncStore
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class SessionSummary(
    val dir: File,
    val sessionId: String,
    val position: Position?,
    val label: TransportMode?,
    val rateHz: Int,
    val startWallMs: Long,
    val durationMs: Long,
    val samples: Long,
    val sizeBytes: Long,
    val status: String,
    /** yyyy-MM-dd (local date the session started). */
    val day: String,
    val sync: SyncStatus = SyncStatus(),
)

data class ModeStat(
    val mode: TransportMode,
    val durationMs: Long,
    val sessions: Int,
    val samples: Long,
    val sizeBytes: Long,
    /** day -> duration, newest first */
    val byDay: List<Pair<String, Long>>,
    /** position -> duration */
    val byPosition: List<Pair<Position, Long>>,
)

data class DayStat(
    val day: String,
    val durationMs: Long,
    val sessions: Int,
    val sizeBytes: Long,
    /** mode -> duration, largest first */
    val byMode: List<Pair<TransportMode, Long>>,
    val sessionsList: List<SessionSummary>,
)

/** Reads the sessions stored on this phone (one folder with meta.json per session). */
object SessionRepository {

    fun root(ctx: Context): File = SessionRecorder.sessionsRoot(ctx)

    fun load(ctx: Context, activeSessionId: String?): List<SessionSummary> {
        val days = root(ctx).listFiles()?.filter { it.isDirectory } ?: return emptyList()
        return days.flatMap { dayDir ->
            (dayDir.listFiles()?.filter { it.isDirectory } ?: emptyList()).mapNotNull { parse(it, dayDir.name, activeSessionId) }
        }.sortedByDescending { it.startWallMs }
    }

    private fun parse(dir: File, day: String, activeSessionId: String?): SessionSummary? {
        val metaFile = File(dir, "meta.json")
        if (!metaFile.isFile) return null
        return runCatching {
            val o = JSONObject(metaFile.readText())
            val id = o.optString("session_id", dir.name)
            var status = o.optString("status", "unknown")
            if (status == "recording" && id != activeSessionId) status = "interrupted"
            SessionSummary(
                dir = dir,
                sessionId = id,
                position = Position.fromName(o.optString("position")),
                label = TransportMode.fromName(o.optString("label")),
                rateHz = o.optInt("rate_hz"),
                startWallMs = o.optLong("start_wall_ms"),
                durationMs = o.optLong("duration_ms").coerceAtLeast(0),
                samples = o.optLong("samples"),
                sizeBytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() },
                status = status,
                day = day,
                sync = SyncStore.read(dir),
            )
        }.getOrNull()
    }

    fun modeStats(list: List<SessionSummary>): List<ModeStat> = TransportMode.entries.map { mode ->
        val ss = list.filter { it.label == mode }
        ModeStat(
            mode = mode,
            durationMs = ss.sumOf { it.durationMs },
            sessions = ss.size,
            samples = ss.sumOf { it.samples },
            sizeBytes = ss.sumOf { it.sizeBytes },
            byDay = ss.groupBy { it.day }.map { (d, l) -> d to l.sumOf { it.durationMs } }.sortedByDescending { it.first },
            byPosition = ss.filter { it.position != null }.groupBy { it.position!! }
                .map { (p, l) -> p to l.sumOf { it.durationMs } }.sortedBy { it.first.ordinal },
        )
    }

    fun dayStats(list: List<SessionSummary>): List<DayStat> = list.groupBy { it.day }.map { (day, ss) ->
        DayStat(
            day = day,
            durationMs = ss.sumOf { it.durationMs },
            sessions = ss.size,
            sizeBytes = ss.sumOf { it.sizeBytes },
            byMode = ss.filter { it.label != null }.groupBy { it.label!! }
                .map { (m, l) -> m to l.sumOf { it.durationMs } }.sortedByDescending { it.second },
            sessionsList = ss.sortedBy { it.startWallMs },
        )
    }.sortedByDescending { it.day }

    fun delete(s: SessionSummary): Boolean {
        val ok = s.dir.deleteRecursively()
        s.dir.parentFile?.let { parent -> if (parent.listFiles()?.isEmpty() == true) parent.delete() }
        return ok
    }

    /** Zips the given session folders into the cache (shared through the FileProvider). */
    fun zip(ctx: Context, dirs: List<File>, name: String): File {
        val outDir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        outDir.listFiles()?.forEach { it.delete() } // keep only the latest export
        val zipFile = File(outDir, "$name.zip")
        ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
            dirs.forEach { d ->
                val prefix = "${d.parentFile?.name ?: "sessions"}/${d.name}"
                d.walkTopDown().filter { it.isFile && !it.name.endsWith(".tmp") && it.name != SyncStore.FILE }.forEach { f ->
                    zos.putNextEntry(ZipEntry("$prefix/${f.relativeTo(d).path}"))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }
        return zipFile
    }
}
