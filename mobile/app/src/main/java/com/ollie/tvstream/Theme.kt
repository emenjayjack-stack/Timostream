package com.ollie.tvstream

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val Bg = Color(0xFF0A0C12)
val RailBg = Color(0xFF0D1018)
val Surface = Color(0xFF121622)
val SurfaceHigh = Color(0xFF1B2233)
val Accent = Color(0xFF4F8EF7)
val Accent2 = Color(0xFF8B5CF6)
val FocusRing = Color(0xFFF3F6FC)
val FastGreen = Color(0xFF22C55E)
val WarnAmber = Color(0xFFF59E0B)
val TextPrimary = Color(0xFFF3F6FC)
val TextMuted = Color(0xFF94A0B8)
val Stroke = Color(0xFF232C42)

private val TvColors = darkColorScheme(
    primary = Accent,
    onPrimary = Color.White,
    secondary = Accent2,
    onSecondary = Color.White,
    background = Bg,
    onBackground = TextPrimary,
    surface = Surface,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceHigh,
    onSurfaceVariant = TextMuted,
    outline = Stroke
)

private val TvTypography = Typography(
    headlineLarge = TextStyle(fontSize = 30.sp, fontWeight = FontWeight.ExtraBold, color = TextPrimary),
    headlineMedium = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.Bold, color = TextPrimary),
    titleLarge = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.Bold, color = TextPrimary),
    titleMedium = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = TextPrimary),
    bodyLarge = TextStyle(fontSize = 15.sp, color = TextPrimary),
    bodyMedium = TextStyle(fontSize = 13.sp, color = TextMuted),
    labelLarge = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
)

@Composable
fun TvTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TvColors,
        typography = TvTypography,
        content = content
    )
}
