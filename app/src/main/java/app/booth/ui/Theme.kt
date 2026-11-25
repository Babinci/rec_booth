package app.booth.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.booth.export.TRACK_COLORS_RGB

/** A studio at night: near-black surfaces, warm paper-white text, one red that only ever means "recording". */
object Ink {
    val Bg = Color(0xFF0D0E12)
    val Surface = Color(0xFF16181F)
    val Raised = Color(0xFF1E212A)
    val Line = Color(0xFF2B2F3A)
    val Text = Color(0xFFF4F1EA)
    val Dim = Color(0xFF9A9CA8)
    val Faint = Color(0xFF5E616E)
    val Rec = Color(0xFFFF4B4B)
    val RecDeep = Color(0xFF3A1416)
    val Accent = Color(0xFFFFC857)
    val Good = Color(0xFF3DD6B0)
    val Warn = Color(0xFFFFB020)

    fun track(index: Int): Color = Color(0xFF000000 or TRACK_COLORS_RGB[index.mod(TRACK_COLORS_RGB.size)].toLong())
}

private val scheme = darkColorScheme(
    primary = Ink.Accent,
    onPrimary = Color(0xFF231A00),
    secondary = Ink.Good,
    onSecondary = Color(0xFF00201A),
    tertiary = Ink.Rec,
    background = Ink.Bg,
    onBackground = Ink.Text,
    surface = Ink.Surface,
    onSurface = Ink.Text,
    surfaceVariant = Ink.Raised,
    onSurfaceVariant = Ink.Dim,
    surfaceContainer = Ink.Surface,
    surfaceContainerHigh = Ink.Raised,
    surfaceContainerHighest = Ink.Raised,
    surfaceContainerLow = Ink.Surface,
    surfaceContainerLowest = Ink.Bg,
    outline = Ink.Line,
    outlineVariant = Ink.Line,
    error = Ink.Rec,
    onError = Color.White,
)

val Mono = FontFamily.Monospace

private val type = Typography().let { t ->
    t.copy(
        titleLarge = t.titleLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
        titleMedium = t.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        labelSmall = t.labelSmall.copy(letterSpacing = 0.6.sp),
    )
}

val TimeStyle = TextStyle(fontFamily = FontFamily.Default, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum", letterSpacing = (-0.3).sp)

@Composable
fun BoothTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = scheme,
        typography = type,
        shapes = Shapes(
            extraSmall = RoundedCornerShape(6.dp), small = RoundedCornerShape(10.dp),
            medium = RoundedCornerShape(14.dp), large = RoundedCornerShape(20.dp), extraLarge = RoundedCornerShape(28.dp),
        ),
        content = content,
    )
}
