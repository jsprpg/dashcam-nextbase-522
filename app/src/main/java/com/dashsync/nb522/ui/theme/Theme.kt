package com.dashsync.nb522.ui.theme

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

val Signal = Color(0xFFE8553E)   // rouge « enregistrement »
val Sky = Color(0xFF5BC0EB)      // trace GPS / MEGA
val Ok = Color(0xFF3FB37F)

private val Dark = darkColorScheme(
    primary = Signal,
    onPrimary = Color.White,
    secondary = Sky,
    tertiary = Ok,
    background = Color(0xFF101418),
    surface = Color(0xFF101418),
    surfaceContainer = Color(0xFF182028),
    surfaceContainerHigh = Color(0xFF1F2933),
)

private val Light = lightColorScheme(
    primary = Color(0xFFC43D27),
    secondary = Color(0xFF1C7FAD),
    tertiary = Color(0xFF2B8A5F),
)

@Composable
fun DashSyncTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> if (dark) dynamicDarkColorScheme(ctx).copy(primary = Signal) else dynamicLightColorScheme(ctx)
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
