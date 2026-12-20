package com.thermiq.android.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object ThermIqColors {
    val Background = Color(0xFF121820)
    val Surface = Color(0xFF1B2530)
    val SurfaceElevated = Color(0xFF222F3D)
    val Border = Color(0xFF374655)
    val BorderSubtle = Color(0xFF2B3846)
    val TextPrimary = Color(0xFFF2F5F8)
    val TextSecondary = Color(0xFFB1BFCD)
    val TextMuted = Color(0xFF8EA2B5)

    val Teal = Color(0xFF66E0CA)
    val TealContainer = Color(0xFF294941)
    val TealText = Color(0xFF9FF4E3)
    val TealBorder = Color(0xFF3F786D)

    val CoreWarm = Color(0xFFFFBF85)
    val AmberBg = Color(0xFF312C1D)
    val AmberBorder = Color(0xFF8F7A3F)
    val AmberText = Color(0xFFFFF2CC)

    val ErrorBg = Color(0xFF36221E)
    val ErrorBorder = Color(0xFFA95D49)
    val ErrorText = Color(0xFFFFD9CE)

    val ExternalBlueBg = Color(0xFF1C2C3E)
    val ExternalBlueBorder = Color(0xFF476F99)
    val ExternalBlueText = Color(0xFFCCE4FF)

    val ProbePalette = listOf(
        Color(0xFF67DDC7),
        Color(0xFF8EB9FF),
        Color(0xFFE5A2F5),
        Color(0xFFFFBE76),
    )
}

private val ThermIqDarkColorScheme = darkColorScheme(
    primary = ThermIqColors.Teal,
    onPrimary = Color(0xFF0A1F1B),
    primaryContainer = ThermIqColors.TealContainer,
    onPrimaryContainer = ThermIqColors.TealText,
    secondary = ThermIqColors.CoreWarm,
    onSecondary = Color(0xFF2B1805),
    background = ThermIqColors.Background,
    onBackground = ThermIqColors.TextPrimary,
    surface = ThermIqColors.Surface,
    onSurface = ThermIqColors.TextPrimary,
    surfaceVariant = ThermIqColors.SurfaceElevated,
    onSurfaceVariant = ThermIqColors.TextSecondary,
    outline = ThermIqColors.Border,
    outlineVariant = ThermIqColors.BorderSubtle,
    error = Color(0xFFFF7A6B),
    onError = Color(0xFF2C0D0A),
    errorContainer = ThermIqColors.ErrorBg,
    onErrorContainer = ThermIqColors.ErrorText,
)

@Composable
fun ThermIqTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ThermIqDarkColorScheme,
        content = content,
    )
}
