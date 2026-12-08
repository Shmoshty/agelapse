package com.agelapse.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.agelapse.app.model.ThemeMode

val EmeraldPrimaryLight = Color(0xFF0B9E70)
val EmeraldOnPrimaryLight = Color(0xFFFFFFFF)
val EmeraldContainerLight = Color(0xFFD6F7EA)
val EmeraldOnContainerLight = Color(0xFF043B29)

val EmeraldPrimaryDark = Color(0xFF34D8A3)
val EmeraldOnPrimaryDark = Color(0xFF032D20)
val EmeraldContainerDark = Color(0xFF0E3D2E)
val EmeraldOnContainerDark = Color(0xFFBDF7E2)

val CoralAlert = Color(0xFFEA5455)
val AmberNotice = Color(0xFFE59A1A)

private val LightColors = lightColorScheme(
    primary = EmeraldPrimaryLight,
    onPrimary = EmeraldOnPrimaryLight,
    primaryContainer = EmeraldContainerLight,
    onPrimaryContainer = EmeraldOnContainerLight,
    secondary = Color(0xFF476359),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE6EFEA),
    onSecondaryContainer = Color(0xFF142821),
    tertiary = Color(0xFF2E6B8A),
    background = Color(0xFFF6F8F7),
    onBackground = Color(0xFF101715),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF101715),
    surfaceVariant = Color(0xFFEBF0ED),
    onSurfaceVariant = Color(0xFF53615C),
    outline = Color(0xFFC9D4CF),
    outlineVariant = Color(0xFFE2E8E5),
    error = CoralAlert,
    onError = Color.White
)

private val DarkColors = darkColorScheme(
    primary = EmeraldPrimaryDark,
    onPrimary = EmeraldOnPrimaryDark,
    primaryContainer = EmeraldContainerDark,
    onPrimaryContainer = EmeraldOnContainerDark,
    secondary = Color(0xFF9FB8AE),
    onSecondary = Color(0xFF11231D),
    secondaryContainer = Color(0xFF1B2421),
    onSecondaryContainer = Color(0xFFD5E7DF),
    tertiary = Color(0xFF72BCE0),
    background = Color(0xFF0A0D0C),
    onBackground = Color(0xFFF2F6F4),
    surface = Color(0xFF121716),
    onSurface = Color(0xFFF2F6F4),
    surfaceVariant = Color(0xFF1B2321),
    onSurfaceVariant = Color(0xFF96A6A0),
    outline = Color(0xFF313E3A),
    outlineVariant = Color(0xFF202A27),
    error = Color(0xFFFF7575),
    onError = Color(0xFF3B0909)
)

private val AgelapseTypography = Typography(
    headlineLarge = TextStyle(
        fontSize = 30.sp,
        lineHeight = 36.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.6).sp
    ),
    headlineMedium = TextStyle(
        fontSize = 24.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.4).sp
    ),
    titleLarge = TextStyle(
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.2).sp
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold
    ),
    bodyLarge = TextStyle(
        fontSize = 15.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal
    ),
    bodyMedium = TextStyle(
        fontSize = 13.5.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.Normal
    ),
    labelLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.1.sp
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium
    )
)

@Composable
fun AgelapseTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit
) {
    val dark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    MaterialTheme(
        colorScheme = if (dark) DarkColors else LightColors,
        typography = AgelapseTypography,
        content = content
    )
}
