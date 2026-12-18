package com.transportsense.collector.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.transportsense.collector.data.DayStat
import com.transportsense.collector.data.ModeStat
import com.transportsense.collector.data.SessionRepository
import com.transportsense.collector.data.SessionSummary
import com.transportsense.collector.model.Position
import com.transportsense.collector.model.TransportMode
import com.transportsense.collector.sync.SyncScheduler
import com.transportsense.collector.sync.UploadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun DataScreen(activeSessionId: String?) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var refreshKey by remember { mutableIntStateOf(0) }
    var sessions by remember { mutableStateOf<List<SessionSummary>?>(null) }
    var posFilter by rememberSaveable { mutableStateOf<Position?>(null) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var expanded by remember { mutableStateOf(setOf<TransportMode>()) }
    var selectedSession by remember { mutableStateOf<SessionSummary?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(refreshKey, activeSessionId) {
        sessions = withContext(Dispatchers.IO) { SessionRepository.load(ctx, activeSessionId) }
    }
    // refresh while a session is being recorded (meta.json is updated every 10 s)
    LaunchedEffect(activeSessionId) {
        while (activeSessionId != null) {
            delay(10_000)
            refreshKey++
        }
    }

    fun export(dirs: List<File>, name: String) {
        scope.launch {
            busy = "Preparing export…"
            val result = runCatching { withContext(Dispatchers.IO) { SessionRepository.zip(ctx, dirs, name) } }
            busy = null
            result.onSuccess { shareFile(ctx, it) }
        }
    }

    val all = sessions
    val filtered = all?.filter { posFilter == null || it.position == posFilter } ?: emptyList()
    val modeStats = remember(filtered) { SessionRepository.modeStats(filtered) }
    val dayStats = remember(filtered) { SessionRepository.dayStats(filtered) }
    val totalMs = filtered.sumOf { it.durationMs }
    val maxModeMs = modeStats.maxOfOrNull { it.durationMs }?.coerceAtLeast(1) ?: 1

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(selected = posFilter == null, onClick = { posFilter = null }, label = { Text("All positions") })
                Position.entries.forEach { p ->
                    FilterChip(
                        selected = posFilter == p,
                        onClick = { posFilter = p },
                        label = { Text(p.displayName) },
                        leadingIcon = { Icon(p.icon(), null, Modifier.size(16.dp)) },
                    )
                }
            }
        }

        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Data on this phone", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        IconButton(onClick = { refreshKey++ }) { Icon(Icons.Filled.Refresh, "Refresh") }
                    }
                    if (all == null) {
                        CircularProgressIndicator()
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            StatTile("Total", Fmt.duration(totalMs))
                            StatTile("Sessions", filtered.size.toString())
                            StatTile("Days", dayStats.size.toString())
                            StatTile("Size", Fmt.bytes(filtered.sumOf { it.sizeBytes }))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            StatTile("Classes with data", "${modeStats.count { it.durationMs > 0 }}/${TransportMode.entries.size}")
                            StatTile("Samples", Fmt.count(filtered.sumOf { it.samples }))
                        }
                        DistributionStrip(modeStats, totalMs)
                    }
                }
            }
        }

        item {
            TabRow(selectedTabIndex = tab) {
                listOf("By mode", "By day", "Sessions").forEachIndexed { i, t ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) })
                }
            }
        }

        when (tab) {
            0 -> items(modeStats, key = { it.mode.name }) { ms ->
                ModeStatCard(
                    ms = ms,
                    fraction = ms.durationMs.toFloat() / maxModeMs,
                    share = if (totalMs > 0) ms.durationMs * 100f / totalMs else 0f,
                    expanded = ms.mode in expanded,
                    onToggle = { expanded = if (ms.mode in expanded) expanded - ms.mode else expanded + ms.mode },
                )
            }
            1 -> {
                if (dayStats.isEmpty()) item { EmptyHint() }
                items(dayStats, key = { it.day }) { ds ->
                    DayStatCard(ds, onExport = { export(ds.sessionsList.map { it.dir }, "transportsense_${ds.day}") })
                }
            }
            else -> {
                if (filtered.isEmpty()) item { EmptyHint() }
                items(filtered, key = { it.dir.absolutePath }) { s ->
                    SessionCard(s, isActive = s.sessionId == activeSessionId, onClick = { selectedSession = s })
                }
            }
        }

        item {
            Text(
                "Files: ${SessionRepository.root(ctx).absolutePath}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }

    selectedSession?.let { s ->
        val isActive = s.sessionId == activeSessionId
        var confirmDelete by remember(s) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { selectedSession = null },
            title = { Text("${s.label?.displayName ?: "?"} · ${s.position?.displayName ?: "?"}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Session: ${s.sessionId}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    Text("Date: ${Fmt.day(s.day)} ${Fmt.time(s.startWallMs)}")
                    Text("Duration: ${Fmt.clock(s.durationMs)}")
                    Text("Rate: ${s.rateHz} Hz · ${Fmt.count(s.samples)} samples")
                    Text("Size: ${Fmt.bytes(s.sizeBytes)}")
                    Text("Status: ${s.status}")
                    Text("Upload: ${uploadText(s)}")
                    Text("Documents copy: ${s.sync.exportPath ?: if (s.sync.exportError != null) "failed (${s.sync.exportError})" else "not yet"}")
                    if (!isActive && s.sync.uploadState != UploadState.UPLOADED) {
                        TextButton(onClick = {
                            selectedSession = null
                            SyncScheduler.enqueueUpload(ctx, manual = true)
                        }) { Text("Upload now") }
                    }
                    if (confirmDelete) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Delete this session from the app permanently? Tap Delete again to confirm. " +
                                "A copy in Documents/TransportSense is not deleted.",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    selectedSession = null
                    export(listOf(s.dir), s.dir.name)
                }, enabled = !isActive) { Text("Share") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        if (!confirmDelete) {
                            confirmDelete = true
                        } else {
                            selectedSession = null
                            scope.launch {
                                withContext(Dispatchers.IO) { SessionRepository.delete(s) }
                                refreshKey++
                            }
                        }
                    }, enabled = !isActive) { Text("Delete", color = if (isActive) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error) }
                    TextButton(onClick = { selectedSession = null }) { Text("Close") }
                }
            },
        )
    }

    busy?.let { msg ->
        AlertDialog(
            onDismissRequest = {},
            confirmButton = {},
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                    Spacer(Modifier.width(16.dp))
                    Text(msg)
                }
            },
        )
    }
}

private fun shareFile(ctx: Context, file: File) {
    runCatching {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(send, "Share data").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

@Composable
private fun EmptyHint() {
    Text(
        "No data recorded yet.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(16.dp),
    )
}

@Composable
private fun DistributionStrip(stats: List<ModeStat>, totalMs: Long) {
    if (totalMs <= 0) return
    Row(
        Modifier
            .fillMaxWidth()
            .height(14.dp)
            .clip(RoundedCornerShape(7.dp)),
    ) {
        stats.filter { it.durationMs > 0 }.forEach { ms ->
            Box(
                Modifier
                    .weight(ms.durationMs.toFloat() / totalMs)
                    .fillMaxHeight()
                    .background(ms.mode.color())
            )
        }
    }
}

@Composable
private fun ModeStatCard(ms: ModeStat, fraction: Float, share: Float, expanded: Boolean, onToggle: () -> Unit) {
    val empty = ms.durationMs <= 0
    Card(onClick = onToggle, enabled = !empty, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(ms.mode.color())
                )
                Spacer(Modifier.width(8.dp))
                Icon(ms.mode.icon(), null, Modifier.size(22.dp))
                Spacer(Modifier.width(8.dp))
                Text(ms.mode.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text(
                    if (empty) "no data" else "${Fmt.duration(ms.durationMs)} · ${"%.1f".format(share)}%",
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                )
                if (!empty) Icon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null)
            }
            LinearProgressIndicator(
                progress = { fraction.coerceIn(0f, 1f) },
                color = ms.mode.color(),
                modifier = Modifier.fillMaxWidth(),
            )
            if (!empty) {
                Text(
                    "${ms.sessions} sessions · ${Fmt.count(ms.samples)} samples · ${Fmt.bytes(ms.sizeBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded && !empty) {
                Text("Per day", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 4.dp))
                ms.byDay.forEach { (day, d) -> KeyValueRow(Fmt.day(day), Fmt.duration(d)) }
                if (ms.byPosition.isNotEmpty()) {
                    Text("Per position", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 4.dp))
                    ms.byPosition.forEach { (p, d) -> KeyValueRow(p.displayName, Fmt.duration(d)) }
                }
            }
        }
    }
}

@Composable
private fun KeyValueRow(key: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(key, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun DayStatCard(ds: DayStat, onExport: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(Fmt.day(ds.day), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        "${Fmt.duration(ds.durationMs)} · ${ds.sessions} sessions · ${Fmt.bytes(ds.sizeBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onExport) { Icon(Icons.Filled.Share, "Export day") }
            }
            val max = ds.byMode.maxOfOrNull { it.second }?.coerceAtLeast(1) ?: 1
            ds.byMode.forEach { (mode, d) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(mode.icon(), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(mode.displayName, style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(80.dp))
                    LinearProgressIndicator(
                        progress = { d.toFloat() / max },
                        color = mode.color(),
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp),
                    )
                    Text(Fmt.duration(d), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

@Composable
private fun SessionCard(s: SessionSummary, isActive: Boolean, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(s.label?.icon() ?: Icons.Filled.Refresh, null, Modifier.size(28.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "${s.label?.displayName ?: "?"} · ${s.position?.displayName ?: "?"}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "${Fmt.day(s.day)} ${Fmt.time(s.startWallMs)} · ${s.rateHz} Hz · ${Fmt.bytes(s.sizeBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (isActive || s.status != "completed") {
                    Text(
                        if (isActive) "recording now" else s.status,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isActive) Health.OK.color() else Health.WARN.color(),
                    )
                }
                if (!isActive) {
                    val up = s.sync.uploadState
                    Text(
                        "☁ ${uploadText(s)}" + if (s.sync.exported) " · 📁 in Documents" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = when (up) {
                            UploadState.UPLOADED -> Health.OK.color()
                            UploadState.FAILED -> Health.BAD.color()
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
            Text(Fmt.clock(s.durationMs), fontFamily = FontFamily.Monospace)
        }
    }
}

private fun uploadText(s: SessionSummary): String = when (s.sync.uploadState) {
    UploadState.UPLOADED -> "uploaded" + if (s.sync.uploadedAtMs > 0) " ${Fmt.time(s.sync.uploadedAtMs)}" else ""
    UploadState.UPLOADING -> "uploading…"
    UploadState.FAILED -> "failed" + (s.sync.lastError?.let { " ($it)" } ?: "")
    else -> "waiting for upload"
}
