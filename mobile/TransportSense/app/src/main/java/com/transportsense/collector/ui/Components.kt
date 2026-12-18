@file:Suppress("DEPRECATION")

package com.transportsense.collector.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.AirportShuttle
import androidx.compose.material.icons.filled.Backpack
import androidx.compose.material.icons.filled.DirectionsBoat
import androidx.compose.material.icons.filled.DirectionsBus
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.DirectionsRun
import androidx.compose.material.icons.filled.DirectionsWalk
import androidx.compose.material.icons.filled.ElectricScooter
import androidx.compose.material.icons.filled.EventSeat
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.PedalBike
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Subway
import androidx.compose.material.icons.filled.Train
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.transportsense.collector.model.PeerStatus
import com.transportsense.collector.model.Position
import com.transportsense.collector.model.TransportMode
import com.transportsense.collector.ui.theme.BadRed
import com.transportsense.collector.ui.theme.IdleGrey
import com.transportsense.collector.ui.theme.ModeColors
import com.transportsense.collector.ui.theme.OkGreen
import com.transportsense.collector.ui.theme.WarnAmber

fun TransportMode.icon(): ImageVector = when (this) {
    TransportMode.STILL -> Icons.Filled.Accessibility
    TransportMode.WALKING -> Icons.Filled.DirectionsWalk
    TransportMode.RUNNING -> Icons.Filled.DirectionsRun
    TransportMode.BICYCLE -> Icons.Filled.PedalBike
    TransportMode.CAR -> Icons.Filled.DirectionsCar
    TransportMode.BUS -> Icons.Filled.DirectionsBus
    TransportMode.TRAIN -> Icons.Filled.Train
    TransportMode.METRO -> Icons.Filled.Subway
    TransportMode.MINIBUS -> Icons.Filled.AirportShuttle
    TransportMode.FERRY -> Icons.Filled.DirectionsBoat
    TransportMode.SCOOTER -> Icons.Filled.ElectricScooter
}

fun TransportMode.color(): Color = ModeColors[ordinal % ModeColors.size]

fun Position.icon(): ImageVector = when (this) {
    Position.HAND -> Icons.Filled.PanTool
    Position.CHEST -> Icons.Filled.Person
    Position.BACKPACK -> Icons.Filled.Backpack
    Position.BACK_POCKET -> Icons.Filled.EventSeat
}

enum class Health { OK, WARN, BAD, IDLE }

fun Health.color(): Color = when (this) {
    Health.OK -> OkGreen
    Health.WARN -> WarnAmber
    Health.BAD -> BadRed
    Health.IDLE -> IdleGrey
}

@Composable
fun StatusDot(health: Health, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(12.dp)
            .clip(CircleShape)
            .background(health.color())
    )
}

@Composable
fun SectionCard(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
fun Banner(text: String, health: Health, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
    val c = health.color()
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = c.copy(alpha = 0.14f)),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Warning, null, tint = c)
            Spacer(Modifier.width(12.dp))
            Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) { Text(actionLabel) }
            }
        }
    }
}

@Composable
fun StatTile(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Big card shown while recording: label, rate, elapsed time and live counters of this phone. */
@Composable
fun RecordingHeader(label: TransportMode, rateHz: Int, local: PeerStatus) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(BadRed)
                )
                Spacer(Modifier.width(8.dp))
                Text("RECORDING", style = MaterialTheme.typography.labelLarge, color = BadRed, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(label.icon(), null, Modifier.size(36.dp))
                Spacer(Modifier.width(10.dp))
                Text(label.displayName, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            }
            Text(
                Fmt.clock(local.elapsedMs),
                style = MaterialTheme.typography.displayMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                StatTile("Target", "$rateHz Hz")
                StatTile("Actual", Fmt.hz(local.actualHz))
                StatTile("Samples", Fmt.count(local.samples))
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                StatTile("GPS sats", "${local.satsUsed}/${local.satsInView}")
                StatTile("GPS fix", if (local.hasFix) "yes" else "no")
                StatTile("Battery", if (local.battery >= 0) "${local.battery}%" else "?")
            }
        }
    }
}

/** One line per phone on the live recording screens. */
@Composable
fun DeviceLiveRow(
    position: Position,
    name: String?,
    status: PeerStatus?,
    linkOk: Boolean,
    lastSeenSec: Int,
    currentSessionId: String?,
    isSelf: Boolean,
) {
    val (health, headline) = when {
        status == null -> Health.BAD to "Not connected"
        status.recording && status.sessionId == currentSessionId && linkOk -> Health.OK to "Recording"
        status.recording && status.sessionId == currentSessionId ->
            Health.WARN to "Connection lost ${lastSeenSec}s ago – still recording locally"
        status.recording -> Health.WARN to "Recording a different session"
        !linkOk -> Health.BAD to "Connection lost ${lastSeenSec}s ago – not recording"
        else -> Health.BAD to "Not recording"
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(position.icon(), null, Modifier.size(28.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    position.displayName + if (isSelf) " (this phone)" else "",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(8.dp))
                StatusDot(health)
            }
            Text(headline, style = MaterialTheme.typography.bodyMedium, color = health.color())
            if (status != null) {
                val details = buildList {
                    if (status.recording) {
                        add(Fmt.clock(status.elapsedMs))
                        add(Fmt.hz(status.actualHz))
                        add("${Fmt.count(status.samples)} samples")
                    }
                    if (status.battery >= 0) add("battery ${status.battery}%")
                    add("GPS ${status.satsUsed}/${status.satsInView}")
                }
                Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
            if (!name.isNullOrBlank()) {
                Text(name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
