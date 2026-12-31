package com.picnick.app.ui.theme

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.ColorStateListDrawable
import android.os.Build
import android.view.ContextThemeWrapper
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import com.picnick.app.MainActivity
import com.picnick.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

/** 啟動視窗與 Android 12+ 啟動畫面的底色，必須等於 [PicnickTheme] 首次繪製的底色。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 31, 33, 34], application = Application::class)
class LaunchThemeTest {

    @Test
    @Config(qualifiers = "notnight")
    fun lightLaunchBackgroundMatchesApp() = assertLaunchMatchesApp(dark = false)

    @Test
    @Config(qualifiers = "night")
    fun darkLaunchBackgroundMatchesApp() = assertLaunchMatchesApp(dark = true)

    @Test
    @Config(qualifiers = "notnight")
    fun lightSchemeStaysCloseToOriginal() = assertCloseToOriginal(dark = false, sharedColorTolerance = 4)

    @Test
    @Config(qualifiers = "night")
    fun darkSchemeStaysCloseToOriginal() = assertCloseToOriginal(dark = true, sharedColorTolerance = 1)

    @Test
    @Config(qualifiers = "notnight")
    fun explicitDarkOnLightSystemKeepsOriginalScheme() = assertOriginalScheme(dark = true)

    @Test
    @Config(qualifiers = "night")
    fun explicitLightOnDarkSystemKeepsOriginalScheme() = assertOriginalScheme(dark = false)

    @Test
    @Config(qualifiers = "notnight")
    fun lightTaskBackgroundMatchesLaunch() = assertTaskBackgroundMatchesLaunch(lightTheme = true)

    @Test
    @Config(qualifiers = "night")
    fun darkTaskBackgroundMatchesLaunch() = assertTaskBackgroundMatchesLaunch(lightTheme = false)

    @Test
    @Config(sdk = [31, 33, 34], qualifiers = "notnight")
    fun lightSplashKeepsTheSystemDefaultIcon() =
        assertEquals(0, themeResource(launchContext(), android.R.attr.windowSplashScreenAnimatedIcon))

    @Test
    @Config(sdk = [31, 33, 34], qualifiers = "night")
    fun darkSplashOmitsTheBrightIconBackdrop() = assertEquals(
        R.drawable.ic_launcher_foreground,
        themeResource(launchContext(), android.R.attr.windowSplashScreenAnimatedIcon)
    )

    /** 系統與桌面的開啟動畫會用 colorBackground 當底色，不可沿用另一種深淺的預設值。 */
    private fun assertTaskBackgroundMatchesLaunch(lightTheme: Boolean) {
        val context = launchContext()

        assertColor("colorBackground", windowBackground(context), themeColor(context, android.R.attr.colorBackground))
        val attributes = context.obtainStyledAttributes(intArrayOf(android.R.attr.isLightTheme))
        try {
            assertEquals(lightTheme, attributes.getBoolean(0, !lightTheme))
        } finally {
            attributes.recycle()
        }
    }

    private fun assertLaunchMatchesApp(dark: Boolean) {
        val context = launchContext()
        val scheme = picnickColorScheme(context, dark)
        val launch = windowBackground(context)

        assertColor("background", launch, scheme.background.toArgb())
        assertColor("surface", launch, scheme.surface.toArgb())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            assertColor(
                "windowSplashScreenBackground",
                launch,
                themeColor(context, android.R.attr.windowSplashScreenBackground)
            )
        }
    }

    /** 只有 Android 12–13 可改動 background 與 surface，且只容許兩種明度換算之間的差距。 */
    private fun assertCloseToOriginal(dark: Boolean, sharedColorTolerance: Int) {
        if (Build.VERSION.SDK_INT !in Build.VERSION_CODES.S..Build.VERSION_CODES.TIRAMISU) {
            assertOriginalScheme(dark)
            return
        }
        val context = launchContext()
        val original = originalDynamicScheme(context, dark)
        val scheme = picnickColorScheme(context, dark)

        assertColor("background", original.background.toArgb(), scheme.background.toArgb(), sharedColorTolerance)
        assertColor("surface", original.surface.toArgb(), scheme.surface.toArgb(), sharedColorTolerance)
        // ColorScheme 沒有 equals，改以列出所有顏色的 toString 比對
        assertEquals(
            original.toString(),
            scheme.copy(background = original.background, surface = original.surface).toString()
        )
    }

    private fun assertOriginalScheme(dark: Boolean) {
        val context = launchContext()
        val scheme = picnickColorScheme(context, dark)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            assertEquals(originalDynamicScheme(context, dark).toString(), scheme.toString())
        } else {
            val expected = if (dark) 0xFF111318.toInt() else 0xFFFAFAFC.toInt()
            assertColor("background", expected, scheme.background.toArgb())
            assertColor("surface", expected, scheme.surface.toArgb())
        }
    }

    private fun originalDynamicScheme(context: Context, dark: Boolean): ColorScheme =
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)

    private fun launchContext(): Context {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val launchTheme = app.packageManager
            .getActivityInfo(ComponentName(app, MainActivity::class.java), 0)
            .themeResource
        return ContextThemeWrapper(app, launchTheme)
    }

    private fun windowBackground(context: Context): Int {
        val attributes = context.obtainStyledAttributes(intArrayOf(android.R.attr.windowBackground))
        try {
            return when (val drawable = attributes.getDrawable(0)) {
                is ColorDrawable -> drawable.color
                is ColorStateListDrawable -> drawable.colorStateList.defaultColor
                else -> throw AssertionError("Unexpected windowBackground: $drawable")
            }
        } finally {
            attributes.recycle()
        }
    }

    private fun themeColor(context: Context, attribute: Int): Int {
        val attributes = context.obtainStyledAttributes(intArrayOf(attribute))
        try {
            return attributes.getColor(0, Color.TRANSPARENT)
        } finally {
            attributes.recycle()
        }
    }

    private fun themeResource(context: Context, attribute: Int): Int {
        val attributes = context.obtainStyledAttributes(intArrayOf(attribute))
        try {
            return attributes.getResourceId(0, 0)
        } finally {
            attributes.recycle()
        }
    }

    private fun assertColor(name: String, expected: Int, actual: Int, tolerance: Int = 0) {
        val largestDifference = listOf(24, 16, 8, 0).maxOf { shift ->
            abs(((expected ushr shift) and 0xFF) - ((actual ushr shift) and 0xFF))
        }
        assertTrue(
            "$name on API ${Build.VERSION.SDK_INT}: expected #%08X but was #%08X".format(expected, actual),
            largestDifference <= tolerance
        )
    }
}
