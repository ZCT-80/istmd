package com.transportsense.collector.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

val OkGreen = Color(0xFF2E7D32)
val WarnAmber = Color(0xFFE09B00)
val BadRed = Color(0xFFC62828)
val IdleGrey = Color(0xFF8A8A8A)

/** One distinct colour per transport mode (used in bars and the distribution strip). */
val ModeColors = listOf(
    Color(0xFF7E8C99), // Still
    Color(0xFF2E9D5B), // Walking
    Color(0xFFE5533D), // Running
    Color(0xFF8BC34A), // Bicycle
    Color(0xFF3F6FD8), // Car
    Color(0xFFF2A516), // Bus
    Color(0xFF8E44AD), // Train
    Color(0xFFD6337F), // Metro
    Color(0xFF00A3A3), // Minibus
    Color(0xFF1E88E5), // Ferry
    Color(0xFF6D4C41), // Scooter
)

@Composable
fun TransportSenseTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
