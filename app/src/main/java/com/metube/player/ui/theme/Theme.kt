package com.metube.player.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import android.os.Build
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

enum class ThemeMode(val key: String) {
    SYSTEM("SYSTEM"),
    LIGHT("LIGHT"),
    DARK("DARK");

    companion object {
        fun fromKey(raw: String?): ThemeMode =
            entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: SYSTEM
    }
}

private val DarkColorScheme = darkColorScheme(
    primary = YtPrimaryRed,
    secondary = YtTextSecondary,
    background = YtBackground,
    surface = YtSurface,
    surfaceVariant = YtSurfaceVariant,
    onPrimary = Color.White,
    onSecondary = YtTextPrimary,
    onBackground = YtTextPrimary,
    onSurface = YtTextPrimary,
    onSurfaceVariant = YtTextSecondary,
    outline = YtDivider,
    outlineVariant = YtOutlineVariant
)

private val LightColorScheme = lightColorScheme(
    primary = YtPrimaryRed,
    secondary = YtLightTextSecondary,
    background = YtLightBackground,
    surface = YtLightSurface,
    surfaceVariant = YtLightSurfaceVariant,
    onPrimary = Color.White,
    onSecondary = YtLightTextPrimary,
    onBackground = YtLightTextPrimary,
    onSurface = YtLightTextPrimary,
    onSurfaceVariant = YtLightTextSecondary,
    outline = YtLightDivider,
    outlineVariant = YtLightDivider
)

@Composable
fun MeTubeTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val useDark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val context = LocalContext.current
    val scheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (useDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        useDark -> DarkColorScheme
        else -> LightColorScheme
    }
    MaterialTheme(
        colorScheme = scheme,
        typography = Typography,
        content = content
    )
}
