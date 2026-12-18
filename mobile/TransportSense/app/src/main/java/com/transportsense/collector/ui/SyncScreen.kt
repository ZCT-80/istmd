package com.transportsense.collector.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.transportsense.collector.core.Collector
import com.transportsense.collector.data.SessionRepository
import com.transportsense.collector.data.SessionSummary
import com.transportsense.collector.sync.ApiClient
import com.transportsense.collector.sync.PublicExporter
import com.transportsense.collector.sync.SyncConfig
import com.transportsense.collector.sync.SyncScheduler
import com.transportsense.collector.sync.SyncSettings
import com.transportsense.collector.sync.UploadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SyncScreen(isHand: Boolean, activeSessionId: String?) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cfg by SyncSettings.config.collectAsStateWithLifecycle()

    var url by rememberSaveable(cfg.serverUrl) { mutableStateOf(cfg.serverUrl) }
    var token by rememberSaveable(cfg.apiToken) { mutableStateOf(cfg.apiToken) }
    var showToken by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var savedNote by remember { mutableStateOf<String?>(null) }
    var sessions by remember { mutableStateOf<List<SessionSummary>?>(null) }
    var refresh by remember { mutableIntStateOf(0) }

    LaunchedEffect(refresh, activeSessionId) {
        while (isActive) {
            sessions = withContext(Dispatchers.IO) { SessionRepository.load(ctx, activeSessionId) }
            delay(5_000)
        }
    }

    fun apply(next: SyncConfig, note: String? = null) {
        SyncSettings.update(ctx, next)
        Collector.broadcastSyncConfig()
        scope.launch(Dispatchers.IO) { runCatching { SyncScheduler.onSettingsChanged(ctx) } }
        savedNote = note
        refresh++
    }

    val finished = sessions?.filter { it.sessionId != activeSessionId && it.status != "recording" } ?: emptyList()
    val exported = finished.count { it.sync.exported }
    val exportFailed = finished.filter { !it.sync.exported && it.sync.exportError != null }
    val uploaded = finished.count { it.sync.uploadState == UploadState.UPLOADED }
    val failed = finished.filter { it.sync.uploadState == UploadState.FAILED }
    val pending = finished.size - uploaded - failed.size
    val dirty = url.trim().trimEnd('/') != cfg.serverUrl || token.trim() != cfg.apiToken

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ------------------------------------------------ public folder
        SectionCard("Phone storage") {
            SwitchRow("Copy finished sessions to Documents", cfg.copyToDocuments) {
                apply(cfg.copy(copyToDocuments = it))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Folder, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    "Internal storage/${PublicExporter.displayPath}/<day>/<session>/",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
            Text(
                "Visible in the Files app, over USB and to backup/sync apps (e.g. Google Drive, Syncthing). " +
                    "Deleting a session in this app does not delete this copy.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text("$exported of ${finished.size} finished sessions copied", style = MaterialTheme.typography.bodyMedium)
            exportFailed.take(3).forEach {
                Text("⚠ ${it.dir.name}: ${it.sync.exportError}", style = MaterialTheme.typography.labelSmall, color = Health.WARN.color())
            }
            OutlinedButton(
                onClick = {
                    SyncScheduler.enqueueExport(ctx)
                    refresh++
                },
                enabled = cfg.copyToDocuments && exported < finished.size,
            ) { Text("Copy now") }
        }

        // ------------------------------------------------ server settings
        SectionCard("Server upload") {
            if (!isHand && cfg.receivedFromHandAt > 0) {
                Text(
                    "Settings received from the hand phone at ${Fmt.time(cfg.receivedFromHandAt)}.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Health.OK.color(),
                )
            }
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("Server URL") },
                placeholder = { Text("https://data.example.org") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                label = { Text("API token") },
                singleLine = true,
                visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showToken = !showToken }) {
                        Icon(if (showToken) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, "Show token")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            if (url.trim().startsWith("http://")) {
                Text(
                    "⚠ Unencrypted connection (http). Use https outside a trusted network.",
                    style = MaterialTheme.typography.labelSmall,
                    color = Health.WARN.color(),
                )
            }
            SwitchRow("Upload automatically after each session", cfg.autoUpload) { apply(cfg.copy(autoUpload = it)) }
            SwitchRow("Only on Wi‑Fi (unmetered network)", cfg.wifiOnly) { apply(cfg.copy(wifiOnly = it)) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = {
                    apply(
                        cfg.copy(serverUrl = url, apiToken = token),
                        if (isHand) "Saved and sent to connected phones." else "Saved.",
                    )
                }, enabled = dirty) { Text("Save") }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            testing = true
                            testResult = null
                            val r = withContext(Dispatchers.IO) {
                                runCatching { ApiClient(url, token, cfg.deviceId).health() }
                            }
                            testResult = r.fold(
                                { true to "Connection OK (${it.optString("status", "ok")})" },
                                { false to (it.message ?: it.javaClass.simpleName) },
                            )
                            testing = false
                        }
                    },
                    enabled = !testing && (url.startsWith("http://") || url.startsWith("https://")),
                ) { Text("Test connection") }
                if (testing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            }
            savedNote?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = Health.OK.color()) }
            testResult?.let { (ok, msg) ->
                Text(msg, style = MaterialTheme.typography.bodySmall, color = if (ok) Health.OK.color() else Health.BAD.color())
            }
            if (isHand) {
                Text(
                    "The hand phone sends these settings to the other phones whenever they connect, " +
                        "so they only need to be entered here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // ------------------------------------------------ status
        SectionCard("Upload status (this phone)") {
            if (!cfg.isServerConfigured) {
                Text("No server configured – data stays on the phone.", style = MaterialTheme.typography.bodyMedium)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                StatTile("Uploaded", uploaded.toString())
                StatTile("Waiting", pending.toString())
                StatTile("Failed", failed.size.toString())
            }
            failed.take(5).forEach {
                Text(
                    "⚠ ${it.label?.displayName ?: "?"} ${Fmt.day(it.day)} ${Fmt.time(it.startWallMs)}: ${it.sync.lastError ?: "error"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = Health.BAD.color(),
                )
            }
            if (pending > 0 && cfg.wifiOnly && cfg.autoUpload && cfg.isServerConfigured) {
                Text(
                    "Waiting sessions are uploaded when the phone is on Wi‑Fi.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(
                onClick = {
                    scope.launch(Dispatchers.IO) {
                        runCatching { SyncScheduler.resetFailures(ctx) }
                        SyncScheduler.enqueueUpload(ctx, manual = true)
                    }
                    refresh++
                },
                enabled = cfg.isServerConfigured && !dirty && (pending + failed.size) > 0,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.CloudUpload, null)
                Spacer(Modifier.width(8.dp))
                Text("Upload now (any network)")
            }
            Text(
                "Device ID: ${cfg.deviceId}",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun SwitchRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
