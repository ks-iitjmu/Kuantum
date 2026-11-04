package app.kuantum.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.kuantum.R
import app.kuantum.core.ThemeMode

// Palette taken from the sample UI: periwinkle accent, lavender outgoing bubbles, soft greys.
private val Light = lightColorScheme(
    primary = Color(0xFF5B7BF5),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6DDFA),
    onPrimaryContainer = Color(0xFF18245A),
    secondary = Color(0xFF5E6488),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFC9D2F2),
    onSecondaryContainer = Color(0xFF1B2347),
    tertiary = Color(0xFF7A5BD8),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFE6DCFF),
    onTertiaryContainer = Color(0xFF2B1666),
    error = Color(0xFFD93A4A),
    errorContainer = Color(0xFFFFDADB),
    onErrorContainer = Color(0xFF5C0010),
    background = Color(0xFFF4F4F8),
    onBackground = Color(0xFF1C1C1E),
    surface = Color(0xFFF4F4F8),
    onSurface = Color(0xFF1C1C1E),
    surfaceVariant = Color(0xFFE6E6EC),
    onSurfaceVariant = Color(0xFF8A8A93),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFAFAFC),
    surfaceContainer = Color(0xFFEFEFF3),
    surfaceContainerHigh = Color(0xFFE9E9EE),
    surfaceContainerHighest = Color(0xFFE2E2E8),
    outline = Color(0xFFB4B4BD),
    outlineVariant = Color(0xFFE3E3E9),
    inverseSurface = Color(0xFF2E2E33),
    inverseOnSurface = Color(0xFFF2F2F6),
    inversePrimary = Color(0xFFA9B9FF),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFA3B4FF),
    onPrimary = Color(0xFF13205C),
    primaryContainer = Color(0xFF3A4370),
    onPrimaryContainer = Color(0xFFE0E6FF),
    secondary = Color(0xFFC3C8EA),
    onSecondary = Color(0xFF2C3150),
    secondaryContainer = Color(0xFF7F89B3),
    onSecondaryContainer = Color(0xFF0E1330),
    tertiary = Color(0xFFCBB9FF),
    onTertiary = Color(0xFF341C7A),
    tertiaryContainer = Color(0xFF4B3593),
    onTertiaryContainer = Color(0xFFE9DDFF),
    error = Color(0xFFFF8A93),
    errorContainer = Color(0xFF7A1222),
    onErrorContainer = Color(0xFFFFDADB),
    background = Color(0xFF1C1C1E),
    onBackground = Color(0xFFF2F2F5),
    surface = Color(0xFF1C1C1E),
    onSurface = Color(0xFFF2F2F5),
    surfaceVariant = Color(0xFF3A3A3E),
    onSurfaceVariant = Color(0xFF9C9CA4),
    surfaceContainerLowest = Color(0xFF2A2A2D),
    surfaceContainerLow = Color(0xFF242427),
    surfaceContainer = Color(0xFF2E2E31),
    surfaceContainerHigh = Color(0xFF38383C),
    surfaceContainerHighest = Color(0xFF434347),
    outline = Color(0xFF6D6D75),
    outlineVariant = Color(0xFF38383C),
    inverseSurface = Color(0xFFF2F2F5),
    inverseOnSurface = Color(0xFF2E2E33),
    inversePrimary = Color(0xFF5B7BF5),
)

private fun outfit(weight: Int) =
    Font(R.font.outfit, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)))

val Outfit = FontFamily(outfit(300), outfit(400), outfit(500), outfit(600), outfit(700), outfit(800))

private val Base = Typography()

private val KuantumTypography = Typography(
    displayLarge = Base.displayLarge.copy(fontFamily = Outfit, fontWeight = FontWeight.SemiBold),
    displayMedium = Base.displayMedium.copy(fontFamily = Outfit, fontWeight = FontWeight.SemiBold),
    displaySmall = Base.displaySmall.copy(fontFamily = Outfit, fontWeight = FontWeight.SemiBold),
    headlineLarge = Base.headlineLarge.copy(fontFamily = Outfit, fontWeight = FontWeight.SemiBold),
    headlineMedium = Base.headlineMedium.copy(fontFamily = Outfit, fontWeight = FontWeight.SemiBold),
    headlineSmall = Base.headlineSmall.copy(fontFamily = Outfit, fontWeight = FontWeight.SemiBold),
    titleLarge = Base.titleLarge.copy(fontFamily = Outfit, fontWeight = FontWeight.SemiBold),
    titleMedium = Base.titleMedium.copy(fontFamily = Outfit, fontWeight = FontWeight.SemiBold),
    titleSmall = Base.titleSmall.copy(fontFamily = Outfit, fontWeight = FontWeight.Medium),
    bodyLarge = Base.bodyLarge.copy(fontFamily = Outfit),
    bodyMedium = Base.bodyMedium.copy(fontFamily = Outfit),
    bodySmall = Base.bodySmall.copy(fontFamily = Outfit),
    labelLarge = Base.labelLarge.copy(fontFamily = Outfit, fontWeight = FontWeight.SemiBold),
    labelMedium = Base.labelMedium.copy(fontFamily = Outfit, fontWeight = FontWeight.Medium),
    labelSmall = Base.labelSmall.copy(fontFamily = Outfit, fontWeight = FontWeight.Medium),
)

// Expressive: generously rounded containers.
private val KuantumShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(36.dp),
)

@Composable
fun KuantumTheme(mode: ThemeMode, dynamicColor: Boolean, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val context = LocalContext.current
    val colors = when {
        dynamicColor && Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> Dark
        else -> Light
    }
    MaterialExpressiveTheme(
        colorScheme = colors,
        motionScheme = MotionScheme.expressive(),
        shapes = KuantumShapes,
        typography = KuantumTypography,
        content = content,
    )
}

/** True when the active color scheme is a dark one. */
val ColorScheme.isDark: Boolean get() = background.luminance() < 0.5f

private fun Color.luminance(): Float = 0.2126f * red + 0.7152f * green + 0.0722f * blue

/** Brand colour for the "made with ♥" heart. */
val HeartRed = Color(0xFFE5395B)

object Bubble {
    val outgoing: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.primaryContainer
    val onOutgoing: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onPrimaryContainer
    val incoming: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.surfaceContainerHigh
    val onIncoming: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onSurface
}
