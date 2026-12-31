package com.picnick.app.ui.theme

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.picnick.app.R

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
    MaterialTheme(
        colorScheme = picnickColorScheme(LocalContext.current, darkTheme),
        content = content
    )
}

internal fun picnickColorScheme(context: Context, darkTheme: Boolean): ColorScheme {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
        return if (darkTheme) DarkColors else LightColors
    }

    val dynamicColors = if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    val nightMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
    val systemDark = nightMode == Configuration.UI_MODE_NIGHT_YES
    // launch_background 依系統深淺選取，因此指定與系統相反的深淺時不能套用
    if (Build.VERSION.SDK_INT > Build.VERSION_CODES.TIRAMISU || darkTheme != systemDark) {
        return dynamicColors
    }

    // Android 12–13 的 Material3 與系統 lStar 換算結果差數階，共用同一資源才能與啟動畫面完全同色
    val launchBackground = Color(context.getColor(R.color.launch_background))
    return dynamicColors.copy(background = launchBackground, surface = launchBackground)
}
