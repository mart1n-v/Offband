package dev.offlineconnect.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

private val Day = lightColorScheme(
    primary = Color(0xFF2456BE),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE7FE),
    onPrimaryContainer = Color(0xFF17377B),
    secondary = Color(0xFF087566),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD3F0E7),
    onSecondaryContainer = Color(0xFF15584C),
    background = Color(0xFFF2F5FB),
    onBackground = Color(0xFF142238),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF142238),
    surfaceVariant = Color(0xFFE7EDF6),
    onSurfaceVariant = Color(0xFF4F6178),
    surfaceContainerLow = Color(0xFFF7F9FD),
    surfaceContainer = Color(0xFFEDF1F8),
    outline = Color(0xFF728197),
    outlineVariant = Color(0xFFD7DFEC),
    error = Color(0xFFB32C31),
)

private val Night = darkColorScheme(
    primary = Color(0xFFADC6FF),
    onPrimary = Color(0xFF102E66),
    primaryContainer = Color(0xFF233F75),
    onPrimaryContainer = Color(0xFFDFE8FF),
    secondary = Color(0xFF80D6C1),
    onSecondary = Color(0xFF073A30),
    secondaryContainer = Color(0xFF15473E),
    onSecondaryContainer = Color(0xFFBAEFDF),
    background = Color(0xFF111A2B),
    onBackground = Color(0xFFEDF2FC),
    surface = Color(0xFF182439),
    onSurface = Color(0xFFEDF2FC),
    surfaceVariant = Color(0xFF263750),
    onSurfaceVariant = Color(0xFFB8C6DA),
    surfaceContainerLow = Color(0xFF1B293F),
    surfaceContainer = Color(0xFF203047),
    outline = Color(0xFF8A9BB3),
    outlineVariant = Color(0xFF35465E),
    error = Color(0xFFFFB4AB),
)

private fun type(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
    fontFamily = FontFamily.SansSerif, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight,
)

private val AppTypography = Typography(
    headlineLarge = type(34, 39, FontWeight.Bold).copy(letterSpacing = (-1.0).sp),
    headlineSmall = type(24, 30, FontWeight.Bold).copy(letterSpacing = (-0.4).sp),
    titleLarge = type(20, 26, FontWeight.SemiBold),
    titleMedium = type(16, 22, FontWeight.SemiBold),
    titleSmall = type(14, 20, FontWeight.SemiBold),
    bodyLarge = type(16, 23),
    bodyMedium = type(14, 20),
    bodySmall = type(12, 17),
    labelLarge = type(14, 18, FontWeight.SemiBold),
    labelMedium = type(12, 16, FontWeight.Medium),
    labelSmall = type(11, 15, FontWeight.Medium),
)

@Composable
internal fun OfflineTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Night else Day,
        typography = AppTypography,
        content = content,
    )
}

// Outline icons use the same 24 dp grid and stroke across navigation and actions.
internal enum class Glyph(val path: String) {
    Chat("M21 11.5a8.5 8.5 0 0 1-8.5 8.5H5l1.4-3.1A8.5 8.5 0 1 1 21 11.5ZM9 10h7m-7 4h5"),
    Map("M3 5.5 9 3l6 2.5L21 3v15.5L15 21l-6-2.5L3 21V5.5ZM9 3v15.5m6-13V21"),
    Settings("M4 6h7m4 0h5M4 12h2m4 0h10M4 18h10m4 0h2M15 6a2 2 0 1 1-4 0 2 2 0 0 1 4 0Zm-5 6a2 2 0 1 1-4 0 2 2 0 0 1 4 0Zm8 6a2 2 0 1 1-4 0 2 2 0 0 1 4 0Z"),
    Signal("M5 8a10 10 0 0 1 14 0M8 11a5.8 5.8 0 0 1 8 0m-6 3a3 3 0 0 1 4 0m-2 2.5v4"),
    Public("M12 3a9 9 0 1 1 0 18 9 9 0 0 1 0-18ZM3 12h18M12 3c-4 4.5-4 13.5 0 18 4-4.5 4-13.5 0-18Z"),
    Pin("M19 10c0 5-7 11-7 11s-7-6-7-11a7 7 0 1 1 14 0ZM12 7.5a2.5 2.5 0 1 1 0 5 2.5 2.5 0 0 1 0-5Z"),
    Lock("M7 10V7a5 5 0 0 1 10 0v3M5 10h14v11H5zM12 14v3"),
    Back("M19 12H5m7-7-7 7 7 7"),
    Next("m9 6 6 6-6 6"),
    Down("m6 9 6 6 6-6"),
    Up("m6 15 6-6 6 6"),
    Add("M12 5v14M5 12h14"),
    Send("m3 4 18 8-18 8 3-8-3-8Zm3 8h15"),
    Person("M12 4a4 4 0 1 1 0 8 4 4 0 0 1 0-8ZM4 21a8 7 0 0 1 16 0"),
}

@Composable
internal fun LineIcon(glyph: Glyph, tint: Color, modifier: Modifier = Modifier, size: Dp = 22.dp) {
    val path = remember(glyph) { PathParser().parsePathString(glyph.path).toPath() }
    Canvas(modifier.size(size)) {
        scale(this.size.width / 24f, this.size.height / 24f, pivot = Offset.Zero) {
            drawPath(path, tint, style = Stroke(1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
internal fun Avatar(name: String, modifier: Modifier = Modifier, public: Boolean = false, size: Dp = 46.dp) {
    val colors = MaterialTheme.colorScheme
    val glyph = remember(name) {
        name.trim().split(Regex("\\s+")).take(2).mapNotNull { it.firstOrNull() }
            .joinToString("").uppercase(Locale.getDefault()).ifEmpty { "?" }
    }
    Box(
        modifier.size(size).background(
            if (public) colors.secondaryContainer else colors.primaryContainer, RoundedCornerShape(15.dp),
        ),
        contentAlignment = Alignment.Center,
    ) {
        if (public) LineIcon(Glyph.Public, colors.onSecondaryContainer)
        else Text(glyph, color = colors.onPrimaryContainer, style = MaterialTheme.typography.titleMedium, maxLines = 1)
    }
}
