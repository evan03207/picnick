package com.picnick.app.ui.theme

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

private val LightColors = lightColorScheme(
    primary = Color(0xFF2B6CB0),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD9E9FF),
    onPrimaryContainer = Color(0xFF0A2E52),
    secondary = Color(0xFF3E7B67),
    onSecondary = Color.White,
    surface = Color(0xFFFAFAFC),
    background = Color(0xFFFAFAFC)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF90C2FF),
    onPrimary = Color(0xFF082745),
    primaryContainer = Color(0xFF194575),
    onPrimaryContainer = Color(0xFFD9E9FF),
    secondary = Color(0xFF8BD3BA),
    onSecondary = Color(0xFF0A3327),
    surface = Color(0xFF111318),
    background = Color(0xFF111318)
)

@Composable
fun PicnickTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColors
        else -> LightColors
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
