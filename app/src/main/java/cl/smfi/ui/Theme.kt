package cl.smfi.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val Ink = Color(0xFF121417)
internal val Paper = Color(0xFFF4F1E9)
internal val Sheet = Color(0xFFFCFBF7)
internal val Signal = Color(0xFFFFD400)
internal val Chart = Color(0xFF0B2F50)

internal val Condensed = FontFamily(
    Font(DeviceFontFamilyName("sans-serif-condensed"), FontWeight.Normal),
    Font(DeviceFontFamilyName("sans-serif-condensed"), FontWeight.Bold),
)

private val SmfiColors = lightColorScheme(
    primary = Chart,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE5EE),
    onPrimaryContainer = Chart,
    secondary = Ink,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE6E1D4),
    onSecondaryContainer = Ink,
    tertiary = Signal,
    onTertiary = Ink,
    background = Paper,
    onBackground = Ink,
    surface = Sheet,
    surfaceTint = Color.Transparent,
    onSurface = Ink,
    surfaceVariant = Color(0xFFE9E4D8),
    onSurfaceVariant = Color(0xFF3B4046),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Sheet,
    surfaceContainer = Color(0xFFF1EDE3),
    surfaceContainerHigh = Color(0xFFEBE6DA),
    surfaceContainerHighest = Color(0xFFE4DECF),
    outline = Color(0xFF4B5158),
    outlineVariant = Color(0xFFC4BCAA),
    error = Color(0xFFB3261E),
    onError = Color.White,
    errorContainer = Color(0xFFFBE3E0),
    onErrorContainer = Color(0xFF6E140F),
)

private val DefaultText = Typography()
private val SmfiTypography = Typography(
    displaySmall = DefaultText.displaySmall.copy(fontFamily = Condensed, fontWeight = FontWeight.Bold, fontSize = 40.sp, lineHeight = 44.sp),
    headlineMedium = DefaultText.headlineMedium.copy(fontFamily = Condensed, fontWeight = FontWeight.Bold, fontSize = 30.sp, lineHeight = 34.sp),
    headlineSmall = DefaultText.headlineSmall.copy(fontFamily = Condensed, fontWeight = FontWeight.Bold, fontSize = 26.sp, lineHeight = 30.sp),
    titleLarge = DefaultText.titleLarge.copy(fontFamily = Condensed, fontWeight = FontWeight.Bold, fontSize = 23.sp, lineHeight = 28.sp),
    titleMedium = DefaultText.titleMedium.copy(fontFamily = Condensed, fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 25.sp),
    titleSmall = DefaultText.titleSmall.copy(fontWeight = FontWeight.Bold, fontSize = 16.sp, lineHeight = 22.sp),
    bodyLarge = DefaultText.bodyLarge.copy(fontSize = 17.sp, lineHeight = 25.sp),
    bodyMedium = DefaultText.bodyMedium.copy(fontSize = 16.sp, lineHeight = 23.sp),
    bodySmall = DefaultText.bodySmall.copy(fontSize = 14.sp, lineHeight = 20.sp),
    labelLarge = DefaultText.labelLarge.copy(fontFamily = Condensed, fontWeight = FontWeight.Bold, fontSize = 18.sp, lineHeight = 22.sp, letterSpacing = 0.2.sp),
    labelMedium = DefaultText.labelMedium.copy(fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium),
    labelSmall = DefaultText.labelSmall.copy(fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium),
)

private val SmfiShapes = Shapes(
    extraSmall = RoundedCornerShape(3.dp),
    small = RoundedCornerShape(4.dp),
    medium = RoundedCornerShape(6.dp),
    large = RoundedCornerShape(8.dp),
    extraLarge = RoundedCornerShape(12.dp),
)

@Composable
fun SmfiTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = SmfiColors, typography = SmfiTypography, shapes = SmfiShapes, content = content)
}

internal data class StatusTone(val container: Color, val content: Color, val border: Color? = null)

internal object SmfiStatus {
    val neutral = StatusTone(Sheet, Ink, Ink)
    val info = StatusTone(Chart, Color.White)
    val success = StatusTone(Color(0xFF1E5B34), Color.White)
    val warning = StatusTone(Signal, Ink, Ink)
    val error = StatusTone(Color(0xFFB3261E), Color.White)
    val closed = StatusTone(Color(0xFF5B6066), Color.White)
}
