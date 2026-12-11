package com.dlegion.tandem

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private val TandemDark = darkColorScheme(
    primary = Color(0xFF5EE0B0),
    onPrimary = Color(0xFF003828),
    primaryContainer = Color(0xFF0B5A43),
    onPrimaryContainer = Color(0xFFB6F5DA),
    secondary = Color(0xFF9DB8FF),
    secondaryContainer = Color(0xFF233A73),
    onSecondaryContainer = Color(0xFFDCE4FF),
    background = Color(0xFF0E1214),
    surface = Color(0xFF0E1214),
    surfaceContainerLowest = Color(0xFF090C0E),
    surfaceContainerLow = Color(0xFF151A1D),
    surfaceContainer = Color(0xFF192024),
    surfaceContainerHigh = Color(0xFF20282C),
    surfaceContainerHighest = Color(0xFF2A3338),
)

private val TandemLight = lightColorScheme(
    primary = Color(0xFF0B7A57),
    primaryContainer = Color(0xFFB6F5DA),
    onPrimaryContainer = Color(0xFF002116),
    secondary = Color(0xFF3557B7),
    secondaryContainer = Color(0xFFDCE4FF),
    onSecondaryContainer = Color(0xFF001A43),
)

/** Material You colours on Android 12+ (they follow your wallpaper), light or dark with the system. */
@Composable
fun TandemTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 && Prefs.dynamicColour(ctx) -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> TandemDark
        else -> TandemLight
    }
    val base = Typography()
    MaterialTheme(
        colorScheme = scheme,
        typography = base.copy(
            headlineMedium = base.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
            titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
            labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium),
        ),
        content = content,
    )
}

private val ColorScheme.isDark get() = background.luminance() < 0.5f

/** Status colours that read well in both light and dark. */
val ColorScheme.good: Color get() = if (isDark) Color(0xFF5EE0B0) else Color(0xFF0B7A57)
val ColorScheme.warn: Color get() = if (isDark) Color(0xFFFFC857) else Color(0xFF9A6700)
val ColorScheme.bad: Color get() = if (isDark) Color(0xFFFF8A80) else Color(0xFFBA1A1A)
