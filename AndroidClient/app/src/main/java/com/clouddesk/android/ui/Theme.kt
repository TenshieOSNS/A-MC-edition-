package com.clouddesk.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** CloudDesk Midnight palette from Shared/design-tokens.json. */
object CdColors {
    val Background = Color(0xFF0B0D12)
    val Surface = Color(0xFF12151C)
    val Card = Color(0xFF171B24)
    val CardHover = Color(0xFF1D2230)
    val Border = Color(0xFF232836)
    val TextPrimary = Color(0xFFE6E9F2)
    val TextMuted = Color(0xFF8B93A7)
    val Accent = Color(0xFF4F8CFF)
    val AccentPressed = Color(0xFF3B74E0)
    val OnAccent = Color(0xFFFFFFFF)
    val Teal = Color(0xFF2DD4BF)
    val Success = Color(0xFF34D399)
    val Warning = Color(0xFFFBBF24)
    val Danger = Color(0xFFF87171)
    val Online = Color(0xFF34D399)
    val Offline = Color(0xFF5B6275)
}

object CdRadius {
    val Chip = 8.dp
    val Control = 12.dp
    val Card = 16.dp
    val Sheet = 24.dp
}

private val CloudDeskScheme = darkColorScheme(
    primary = CdColors.Accent,
    onPrimary = CdColors.OnAccent,
    primaryContainer = CdColors.CardHover,
    onPrimaryContainer = CdColors.TextPrimary,
    secondary = CdColors.Teal,
    onSecondary = CdColors.Background,
    background = CdColors.Background,
    onBackground = CdColors.TextPrimary,
    surface = CdColors.Surface,
    onSurface = CdColors.TextPrimary,
    surfaceVariant = CdColors.Card,
    onSurfaceVariant = CdColors.TextMuted,
    outline = CdColors.Border,
    outlineVariant = CdColors.Border,
    error = CdColors.Danger,
    onError = CdColors.Background,
)

private val CloudDeskTypography = Typography(
    titleLarge = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium),
)

@Composable
fun CloudDeskTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CloudDeskScheme,
        typography = CloudDeskTypography,
        content = content,
    )
}
