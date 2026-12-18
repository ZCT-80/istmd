@file:Suppress("DEPRECATION")

package com.transportsense.collector.ui

import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BluetoothSearching
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.transportsense.collector.core.BondedDevice
import com.transportsense.collector.core.Collector
import com.transportsense.collector.core.CollectorState
import com.transportsense.collector.core.Issue
import com.transportsense.collector.core.PeerUi
import com.transportsense.collector.core.Readiness
import com.transportsense.collector.core.Severity
import com.transportsense.collector.model.PeerStatus
import com.transportsense.collector.model.Position
import com.transportsense.collector.model.SamplingRates
import com.transportsense.collector.model.TransportMode
import com.transportsense.collector.ui.theme.BadRed
import com.transportsense.collector.ui.theme.WarnAmber

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HandSetupScreen(st: CollectorState, onRequestPermissions: () -> Unit) {
    var label by rememberSaveable { mutableStateOf(st.lastLabel) }
    var rate by rememberSaveable { mutableIntStateOf(st.lastRate) }
    var showPicker by remember { mutableStateOf(false) }
    var pendingIssues by remember { mutableStateOf<List<Issue>?>(null) }
    val readiness = remember(st.peers, st.local, st.btEnabled) { Readiness.evaluate(st) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CommonBanners(st, onRequestPermissions)

        // ---- overall state
        val remoteCount = Position.REMOTE.size
        when {
            readiness.allReady -> Banner("All 4 phones are connected and ready.", Health.OK)
            readiness.hasErrors -> Banner(
                "${readiness.connectedRemotes} of $remoteCount phones connected. You can still start; see details below.",
                Health.BAD,
            )
            else -> Banner("All phones connected, with warnings (see below).", Health.WARN)
        }

        // ---- devices
        SectionCard("Phones") {
            LocalDeviceRow(st.local, readiness.localProblems)
            HorizontalDivider()
            Position.REMOTE.forEach { pos ->
                val slot = readiness.slots[pos]
                RemoteSlotRow(pos, slot?.peer, slot?.connected == true, slot?.problems ?: emptyList())
            }
            val others = readiness.unassigned.filter { !it.connected || it.position == null }
            if (others.isNotEmpty()) {
                HorizontalDivider()
                Text("Other selected phones", style = MaterialTheme.typography.labelLarge)
                others.forEach { p ->
                    Text(
                        "${p.name}: " + when {
                            p.connecting -> "connecting…"
                            p.connected -> "connected, waiting for position"
                            p.error != null -> p.error
                            else -> "not connected"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (st.savedPeerAddresses.isEmpty()) {
                Text(
                    "No phones selected yet. Pair the phones in Android Bluetooth settings, open this app on them, " +
                        "choose their position, then tap “Select phones”.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { showPicker = true }) {
                    Icon(Icons.Filled.BluetoothSearching, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Select phones")
                }
                OutlinedButton(onClick = { Collector.reconnectAll() }, enabled = st.savedPeerAddresses.isNotEmpty()) {
                    Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Reconnect")
                }
            }
        }

        // ---- label
        SectionCard("Transport mode (label)") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TransportMode.entries.forEach { m ->
                    FilterChip(
                        selected = label == m,
                        onClick = { label = m },
                        label = { Text(m.displayName) },
                        leadingIcon = { Icon(m.icon(), null, Modifier.size(18.dp)) },
                    )
                }
            }
        }

        // ---- rate
        SectionCard("Sampling rate") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SamplingRates.ALL.forEach { r ->
                    FilterChip(selected = rate == r, onClick = { rate = r }, label = { Text("$r Hz") })
                }
            }
            Text(
                "Applied to all phones. Approx. ${Fmt.bytes(rate * 230L * 3600)} per phone per hour.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Button(
            onClick = {
                val l = label ?: return@Button
                val issues = Readiness.evaluate(st).issues
                if (issues.isEmpty()) Collector.startSession(l, rate) else pendingIssues = issues
            },
            enabled = label != null,
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp),
        ) {
            Icon(Icons.Filled.PlayArrow, null)
            Spacer(Modifier.width(8.dp))
            Text(if (label == null) "Select a transport mode" else "Start recording · ${label?.displayName} · $rate Hz")
        }
        Spacer(Modifier.height(16.dp))
    }

    if (showPicker) {
        DevicePickerDialog(
            saved = st.savedPeerAddresses,
            onDismiss = { showPicker = false },
            onConfirm = {
                showPicker = false
                Collector.setSavedPeers(it)
            },
        )
    }

    pendingIssues?.let { issues ->
        val errors = issues.filter { it.severity == Severity.ERROR }
        val warnings = issues.filter { it.severity == Severity.WARNING }
        AlertDialog(
            onDismissRequest = { pendingIssues = null },
            title = { Text(if (errors.isNotEmpty()) "Not all phones are ready" else "Start with warnings?") },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 400.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    errors.forEach { Text("• ${it.text}", color = BadRed) }
                    warnings.forEach { Text("• ${it.text}", color = WarnAmber) }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Phones that are not connected will not record. If they connect later during the session, " +
                            "they join it automatically.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingIssues = null
                    label?.let { Collector.startSession(it, rate) }
                }) { Text("Start anyway") }
            },
            dismissButton = { TextButton(onClick = { pendingIssues = null }) { Text("Cancel") } },
        )
    }
}

@Composable
fun CommonBanners(st: CollectorState, onRequestPermissions: () -> Unit) {
    val ctx = LocalContext.current
    if (!st.local.permissionsOk) {
        Banner("Some permissions are missing (Bluetooth, location, phone or notifications).", Health.BAD, "Grant", onRequestPermissions)
    }
    if (!st.btAvailable) {
        Banner("This phone has no Bluetooth adapter.", Health.BAD)
    } else if (!st.btEnabled) {
        Banner("Bluetooth is off.", Health.BAD, "Settings") {
            runCatching { ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }
    }
    if (!st.local.gpsEnabled) {
        Banner("Location (GPS) is off – no GPS data will be recorded.", Health.WARN, "Settings") {
            runCatching { ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
        }
    }
}

@Composable
private fun LocalDeviceRow(local: PeerStatus, problems: List<String>) {
    SlotLayout(
        position = Position.HAND,
        title = "Hand (this phone)",
        subtitle = local.deviceName,
        health = if (problems.isEmpty()) Health.OK else Health.WARN,
        connecting = false,
        details = deviceDetails(local, null, null),
        problems = problems,
    )
}

@Composable
private fun RemoteSlotRow(pos: Position, peer: PeerUi?, connected: Boolean, problems: List<String>) {
    val health = when {
        !connected -> Health.BAD
        problems.isNotEmpty() -> Health.WARN
        else -> Health.OK
    }
    val status = peer?.status
    val subtitle = when {
        peer == null -> "No phone reported this position yet"
        connected -> "${peer.name} · connected"
        peer.connecting -> "${peer.name} · connecting…"
        else -> {
            val ago = if (peer.lastSeenElapsed > 0) " · last seen ${(SystemClock.elapsedRealtime() - peer.lastSeenElapsed) / 1000}s ago" else ""
            "${peer.name} · not connected$ago" + (peer.error?.let { " ($it)" } ?: "")
        }
    }
    SlotLayout(
        position = pos,
        title = pos.displayName,
        subtitle = subtitle,
        health = health,
        connecting = peer?.connecting == true && !connected,
        details = if (connected && peer != null && status != null) deviceDetails(status, peer.clockOffsetMs, peer.clockRttMs) else null,
        problems = if (connected) problems else emptyList(),
    )
}

private fun deviceDetails(s: PeerStatus, offset: Long?, rtt: Long?): String = buildList {
    add(if (s.battery >= 0) "battery ${s.battery}%" else "battery ?")
    if (s.batteryTempC.isFinite()) add("${"%.1f".format(s.batteryTempC)}°C")
    add("free ${Fmt.megabytes(s.freeMb)}")
    add(if (s.gpsEnabled) "GPS on" else "GPS off")
    if (offset != null) add("clock ${Fmt.signedMs(offset)} (rtt ${rtt ?: "?"} ms)")
}.joinToString(" · ")

@Composable
private fun SlotLayout(
    position: Position,
    title: String,
    subtitle: String,
    health: Health,
    connecting: Boolean,
    details: String?,
    problems: List<String>,
) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(position.icon(), null, Modifier.size(28.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall)
            if (details != null) {
                Text(details, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            problems.forEach { Text("⚠ $it", style = MaterialTheme.typography.labelSmall, color = WarnAmber) }
        }
        if (connecting) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        else StatusDot(health)
    }
}

@Composable
private fun DevicePickerDialog(saved: Set<String>, onDismiss: () -> Unit, onConfirm: (Set<String>) -> Unit) {
    val ctx = LocalContext.current
    val devices: List<BondedDevice> = remember { Collector.bondedDevices() }
    var selection by remember { mutableStateOf(saved) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Paired phones") },
        text = {
            Column {
                Text(
                    "Select the 3 phones that carry the Chest, Backpack and Back Pocket positions. " +
                        "Their positions are reported automatically once connected.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                if (devices.isEmpty()) {
                    Text("No paired devices found. Pair the phones in the Android Bluetooth settings first.")
                } else {
                    LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        items(devices, key = { it.address }) { d ->
                            val checked = d.address in selection
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { selection = if (checked) selection - d.address else selection + d.address }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = checked, onCheckedChange = null)
                                Spacer(Modifier.width(8.dp))
                                Column {
                                    Text(d.name)
                                    Text(d.address, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
                TextButton(onClick = { runCatching { ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } }) {
                    Text("Open Bluetooth settings")
                }
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(selection) }) { Text("Connect (${selection.size})") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
