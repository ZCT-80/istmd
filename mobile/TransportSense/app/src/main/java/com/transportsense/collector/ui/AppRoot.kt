package com.transportsense.collector.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.transportsense.collector.core.Collector
import com.transportsense.collector.model.Position

@SuppressLint("BatteryLife")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoot(onRequestPermissions: () -> Unit) {
    val st by Collector.state.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val position = st.position

    if (position == null) {
        PositionScreen(st.lastPosition) { Collector.selectPosition(it) }
        return
    }

    var tab by rememberSaveable { mutableIntStateOf(0) }
    var menuOpen by remember { mutableStateOf(false) }
    var confirmExit by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val recording = st.session != null

    LaunchedEffect(st.message) {
        val m = st.message
        if (m != null) {
            Collector.clearMessage()
            snackbar.showSnackbar(m)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("TransportSense") },
                actions = {
                    AssistChip(
                        onClick = { if (!recording) Collector.openPositionPicker() },
                        label = { Text(position.displayName) },
                        leadingIcon = { Icon(position.icon(), null, Modifier.size(18.dp)) },
                    )
                    IconButton(onClick = { menuOpen = true }) { Icon(Icons.Filled.MoreVert, "Menu") }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Change position") },
                            enabled = !recording,
                            onClick = { menuOpen = false; Collector.openPositionPicker() },
                        )
                        DropdownMenuItem(
                            text = { Text("Grant permissions") },
                            onClick = { menuOpen = false; onRequestPermissions() },
                        )
                        val pm = ctx.getSystemService(PowerManager::class.java)
                        if (pm != null && !pm.isIgnoringBatteryOptimizations(ctx.packageName)) {
                            DropdownMenuItem(
                                text = { Text("Disable battery optimisation") },
                                onClick = {
                                    menuOpen = false
                                    runCatching {
                                        ctx.startActivity(
                                            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                                        )
                                    }
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Exit (stop background service)") },
                            onClick = { menuOpen = false; confirmExit = true },
                        )
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(Icons.Filled.RadioButtonChecked, null) },
                    label = { Text(if (recording) "Recording" else "Collect") },
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(Icons.Filled.BarChart, null) },
                    label = { Text("Data") },
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(Icons.Filled.CloudUpload, null) },
                    label = { Text("Sync") },
                )
            }
        },
    ) { padding ->
        Box(
            Modifier
                .padding(padding)
                .fillMaxSize()
        ) {
            when (tab) {
                0 -> when {
                    position == Position.HAND && recording -> HandRecordingScreen(st)
                    position == Position.HAND -> HandSetupScreen(st, onRequestPermissions)
                    else -> FollowerScreen(st, onRequestPermissions)
                }
                1 -> DataScreen(st.session?.sessionId)
                else -> SyncScreen(isHand = position == Position.HAND, activeSessionId = st.session?.sessionId)
            }
        }
    }

    if (confirmExit) {
        AlertDialog(
            onDismissRequest = { confirmExit = false },
            title = { Text("Exit?") },
            text = {
                Text(
                    if (recording) "A session is running. Exiting stops the recording on this phone" +
                        (if (position == Position.HAND) " and on all connected phones." else ".")
                    else "Bluetooth connections are closed and the background service stops."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmExit = false
                    Collector.shutdown()
                    (ctx as? android.app.Activity)?.finish()
                }) { Text("Exit") }
            },
            dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("Cancel") } },
        )
    }
}
