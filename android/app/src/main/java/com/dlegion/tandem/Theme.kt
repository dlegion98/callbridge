package com.dlegion.tandem

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * iOS-style look: grouped lists on a plain background, system blue for actions, green switches,
 * iOS label greys and separators. Mapped onto Material roles so every screen picks it up:
 *   background/surface         -> iOS grouped background
 *   surfaceContainer           -> a cell in a grouped list
 *   surfaceContainerHigh(est)  -> fills (keys, chips, incoming bubbles)
 *   onSurfaceVariant           -> secondary label;  outlineVariant -> separator
 */
private val IosDark = darkColorScheme(
    primary = Color(0xFF0A84FF),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF0A3A73),
    onPrimaryContainer = Color(0xFFD6E8FF),
    secondary = Color(0xFF0A84FF),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF2C2C2E),
    onSecondaryContainer = Color.White,
    tertiary = Color(0xFF30D158),
    background = Color.Black,
    onBackground = Color.White,
    surface = Color.Black,
    onSurface = Color.White,
    onSurfaceVariant = Color(0xFF8E8E93),
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF121214),
    surfaceContainer = Color(0xFF1C1C1E),
    surfaceContainerHigh = Color(0xFF2C2C2E),
    surfaceContainerHighest = Color(0xFF3A3A3C),
    outline = Color(0xFF545458),
    outlineVariant = Color(0xFF38383A),
    error = Color(0xFFFF453A),
    errorContainer = Color(0xFF5C1A16),
    onErrorContainer = Color(0xFFFFDAD6),
)

private val IosLight = lightColorScheme(
    primary = Color(0xFF007AFF),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E8FF),
    onPrimaryContainer = Color(0xFF00214A),
    secondary = Color(0xFF007AFF),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE5E5EA),
    onSecondaryContainer = Color.Black,
    tertiary = Color(0xFF34C759),
    background = Color(0xFFF2F2F7),
    onBackground = Color.Black,
    surface = Color(0xFFF2F2F7),
    onSurface = Color.Black,
    onSurfaceVariant = Color(0xFF8A8A8E),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF9F9F9),
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color(0xFFE5E5EA),
    surfaceContainerHighest = Color(0xFFD1D1D6),
    outline = Color(0xFFC6C6C8),
    outlineVariant = Color(0xFFD8D8DC),
    error = Color(0xFFFF3B30),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

/** iOS look by default, light or dark with the system. Wallpaper colours (Material You) are an option in Settings. */
@Composable
fun TandemTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 && Prefs.dynamicColour(ctx) -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> IosDark
        else -> IosLight
    }
    // iOS text styles: Large Title 34, Title 2 22, Headline/Body 17, Subheadline 15, Footnote 13, Caption 12.
    val base = Typography()
    MaterialTheme(
        colorScheme = scheme,
        typography = base.copy(
            displaySmall = base.displaySmall.copy(fontSize = 34.sp, lineHeight = 41.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.sp),
            headlineMedium = base.headlineMedium.copy(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.sp),
            headlineSmall = base.headlineSmall.copy(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold),
            titleLarge = base.titleLarge.copy(fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold),
            titleMedium = base.titleMedium.copy(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
            bodyLarge = base.bodyLarge.copy(fontSize = 17.sp, lineHeight = 22.sp, letterSpacing = 0.sp),
            bodyMedium = base.bodyMedium.copy(fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
            bodySmall = base.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp),
            labelLarge = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
            labelMedium = base.labelMedium.copy(fontSize = 13.sp, letterSpacing = 0.sp),
            labelSmall = base.labelSmall.copy(fontSize = 12.sp, letterSpacing = 0.sp),
        ),
        shapes = Shapes(
            extraSmall = RoundedCornerShape(6.dp),
            small = RoundedCornerShape(8.dp),
            medium = RoundedCornerShape(12.dp),
            large = RoundedCornerShape(14.dp),
            extraLarge = RoundedCornerShape(20.dp),
        ),
        content = content,
    )
}

private val ColorScheme.isDark get() = background.luminance() < 0.5f

/** iOS system colours for status: green, orange, red. */
val ColorScheme.good: Color get() = if (isDark) Color(0xFF30D158) else Color(0xFF34C759)
val ColorScheme.warn: Color get() = if (isDark) Color(0xFFFF9F0A) else Color(0xFFFF9500)
val ColorScheme.bad: Color get() = if (isDark) Color(0xFFFF453A) else Color(0xFFFF3B30)
val ColorScheme.iosIndigo: Color get() = if (isDark) Color(0xFF5E5CE6) else Color(0xFF5856D6)
val ColorScheme.iosPink: Color get() = if (isDark) Color(0xFFFF375F) else Color(0xFFFF2D55)
val ColorScheme.iosTeal: Color get() = if (isDark) Color(0xFF40C8E0) else Color(0xFF30B0C7)
val ColorScheme.iosPurple: Color get() = if (isDark) Color(0xFFBF5AF2) else Color(0xFFAF52DE)
