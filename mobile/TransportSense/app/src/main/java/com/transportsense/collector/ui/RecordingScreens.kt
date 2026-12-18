package com.transportsense.collector.ui

import android.os.SystemClock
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.transportsense.collector.core.Collector
import com.transportsense.collector.core.CollectorState
import com.transportsense.collector.core.PeerUi
import com.transportsense.collector.core.Readiness
import com.transportsense.collector.model.Position

/** Hand phone while a session is running. */
@Composable
fun HandRecordingScreen(st: CollectorState) {
    val session = st.session ?: return
    var confirmStop by remember { mutableStateOf(false) }
    val now = SystemClock.elapsedRealtime()

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RecordingHeader(session.label, session.rateHz, st.local)

        val recordingRemotes = Position.REMOTE.count { pos ->
            st.peers.values.any { it.position == pos && it.connected && it.status?.let { ps -> ps.recording && ps.sessionId == session.sessionId } == true }
        }
        val allOk = recordingRemotes == Position.REMOTE.size
        Banner(
            if (allOk) "All 4 phones are recording." else "${recordingRemotes + 1} of 4 phones are recording.",
            if (allOk) Health.OK else Health.WARN,
        )

        SectionCard("Phones") {
            DeviceLiveRow(Position.HAND, st.local.deviceName, st.local, true, 0, session.sessionId, isSelf = true)
            Position.REMOTE.forEach { pos ->
                val peer = st.peers.values
                    .filter { it.position == pos }
                    .sortedWith(compareByDescending<PeerUi> { it.connected }.thenByDescending { it.lastSeenElapsed })
                    .firstOrNull()
                DeviceLiveRow(
                    position = pos,
                    name = peer?.name,
                    status = peer?.status,
                    linkOk = peer?.connected == true,
                    lastSeenSec = if (peer == null || peer.lastSeenElapsed == 0L) 0 else ((now - peer.lastSeenElapsed) / 1000).toInt(),
                    currentSessionId = session.sessionId,
                    isSelf = false,
                )
            }
        }

        Text(
            "Session ${session.sessionId}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Button(
            onClick = { confirmStop = true },
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp),
        ) {
            Icon(Icons.Filled.Stop, null)
            Spacer(Modifier.width(8.dp))
            Text("Stop recording on all phones")
        }
    }

    if (confirmStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("Stop recording?") },
            text = {
                Text(
                    "The session (${session.label.displayName}, ${Fmt.clock(st.local.elapsedMs)}) will be stopped on " +
                        "this phone and on all connected phones. Phones that are currently disconnected stop as soon as they reconnect."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmStop = false
                    Collector.stopSession()
                }) { Text("Stop") }
            },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("Continue recording") } },
        )
    }
}

/** Chest / Backpack / Back Pocket phones. */
@Composable
fun FollowerScreen(st: CollectorState, onRequestPermissions: () -> Unit) {
    val session = st.session
    var confirmStop by remember { mutableStateOf(false) }
    val hand = st.handLink
    val handConnected = hand?.connected == true

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CommonBanners(st, onRequestPermissions)

        SectionCard("Connection to hand phone") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                when {
                    handConnected -> StatusDot(Health.OK)
                    st.serverListening -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    else -> StatusDot(Health.BAD)
                }
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        when {
                            handConnected -> "Connected to ${hand?.name}"
                            st.serverListening && hand != null -> "Connection lost – waiting for the hand phone to reconnect…"
                            st.serverListening -> "Waiting for the hand phone to connect…"
                            else -> "Bluetooth is not ready"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val offset = st.clockOffsetMs
                    if (handConnected && offset != null) {
                        Text(
                            "Clock offset ${Fmt.signedMs(offset)} (round trip ${st.clockRttMs ?: "?"} ms)",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            if (!handConnected) {
                Text(
                    "This phone must be paired with the hand phone. On the hand phone use “Select phones” to add it.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (session != null) {
            RecordingHeader(session.label, session.rateHz, st.local)
            if (!handConnected) {
                Banner("Connection to the hand phone is lost. Recording continues on this phone.", Health.WARN)
            }
            if (st.group.isNotEmpty()) {
                SectionCard("All phones") {
                    st.group.sortedBy { it.position?.ordinal ?: 99 }.forEach { s ->
                        val self = s.position == st.position
                        DeviceLiveRow(
                            position = s.position ?: Position.HAND,
                            name = s.deviceName,
                            status = if (self) st.local else s,
                            linkOk = self || s.linkOk,
                            lastSeenSec = s.lastSeenSec,
                            currentSessionId = session.sessionId,
                            isSelf = self,
                        )
                    }
                    if (!handConnected) {
                        Text("Status of other phones is not updated while disconnected.", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            OutlinedButton(onClick = { confirmStop = true }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.Stop, null)
                Spacer(Modifier.width(8.dp))
                Text("Stop on this phone only")
            }
        } else {
            SectionCard("Ready") {
                Text(
                    "Recording starts automatically when the hand phone starts a session. " +
                        "You can put this phone in its ${st.position?.displayName?.lowercase() ?: ""} position now; the screen may be turned off.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                val problems = Readiness.statusProblems(st.local)
                if (problems.isEmpty()) {
                    Text("✓ All checks passed", color = Health.OK.color())
                } else {
                    problems.forEach { Text("⚠ $it", color = Health.WARN.color()) }
                }
            }
        }
    }

    if (confirmStop && session != null) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("Stop on this phone?") },
            text = { Text("Only this phone stops recording. The other phones continue.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmStop = false
                    Collector.stopSession()
                }) { Text("Stop") }
            },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("Cancel") } },
        )
    }
}
