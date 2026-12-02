package dev.weft.demo.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// A quiet, paper-like board: warm neutral surfaces, one indigo accent, colour reserved for meaning.
private val Light = lightColorScheme(
    primary = Color(0xFF3F51B5),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE3E7FA),
    onPrimaryContainer = Color(0xFF1B2470),
    secondaryContainer = Color(0xFFE8EAF0),
    onSecondaryContainer = Color(0xFF2B2F3A),
    background = Color(0xFFF3F1EC),
    onBackground = Color(0xFF1F2128),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1F2128),
    surfaceVariant = Color(0xFFE9E6DF),
    onSurfaceVariant = Color(0xFF5A5E6B),
    outline = Color(0xFFB9B5AC),
    outlineVariant = Color(0xFFDAD6CE),
    error = Color(0xFFC53030),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFAAB4F5),
    onPrimary = Color(0xFF141A52),
    primaryContainer = Color(0xFF2C3682),
    onPrimaryContainer = Color(0xFFDDE1FF),
    secondaryContainer = Color(0xFF30343F),
    onSecondaryContainer = Color(0xFFDFE2EC),
    background = Color(0xFF16171B),
    onBackground = Color(0xFFE6E4DF),
    surface = Color(0xFF202228),
    onSurface = Color(0xFFE6E4DF),
    surfaceVariant = Color(0xFF2A2D35),
    onSurfaceVariant = Color(0xFFA9ADB9),
    outline = Color(0xFF545864),
    outlineVariant = Color(0xFF393C46),
    error = Color(0xFFFF8A80),
)

/** Colour for a label chip, stable per label so the same label looks the same on every device. */
internal fun labelColor(label: String): Color = when (label) {
    "bug" -> Color(0xFFC53030)
    "feature" -> Color(0xFF2E7D4F)
    "urgent" -> Color(0xFFB7791F)
    "design" -> Color(0xFF7B4FB8)
    else -> Color(0xFF2B6CB0)
}

@Composable
internal fun BoardTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val base = Typography()
    MaterialTheme(
        colorScheme = if (dark) Dark else Light,
        typography = base.copy(
            titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
            titleSmall = base.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        ),
        content = content,
    )
}
