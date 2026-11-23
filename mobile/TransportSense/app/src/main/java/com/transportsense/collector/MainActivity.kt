package com.transportsense.collector

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import com.transportsense.collector.core.Collector
import com.transportsense.collector.core.Permissions
import com.transportsense.collector.ui.AppRoot
import com.transportsense.collector.ui.theme.TransportSenseTheme

class MainActivity : ComponentActivity() {

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            Collector.onPermissionsChanged()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            TransportSenseTheme {
                AppRoot(onRequestPermissions = ::askPermissions)
            }
        }
        if (savedInstanceState == null && Permissions.missing(this).isNotEmpty()) askPermissions()
    }

    private fun askPermissions() {
        permissionLauncher.launch(Permissions.required())
    }
}
