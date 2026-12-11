package dev.arohi.agent.ui.theme

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.arohi.agent.data.Appearance

/** A full palette: orb colours plus the UI accents derived from them. */
@Immutable
data class ArohiPalette(
    val id: String,
    val label: String,
    /** Brightest orb colour, also the main UI accent. */
    val primary: Color,
    /** Second orb colour, used for rings, gradients and highlights. */
    val secondary: Color,
    /** Deep colour the orb fades into. */
    val deep: Color,
    val background: Color,
    val surface: Color,
    val onSurface: Color = Color(0xFFE6F1FF),
    val muted: Color = Color(0xFF8A9BB8),
    val danger: Color = Color(0xFFFF5C7A),
)

val ArohiPalettes = listOf(
    ArohiPalette(
        id = "cyan_neon", label = "Cyan Neon",
        primary = Color(0xFF35E0FF), secondary = Color(0xFF6A7DFF), deep = Color(0xFF0B2A5C),
        background = Color(0xFF05070D), surface = Color(0xFF0C1322),
    ),
    ArohiPalette(
        id = "violet_nebula", label = "Violet Nebula",
        primary = Color(0xFFB98CFF), secondary = Color(0xFFFF6FD8), deep = Color(0xFF2A0F5C),
        background = Color(0xFF07050F), surface = Color(0xFF120D22),
    ),
    ArohiPalette(
        id = "solar_gold", label = "Solar Gold",
        primary = Color(0xFFFFC857), secondary = Color(0xFFFF7A3D), deep = Color(0xFF4A1E05),
        background = Color(0xFF0B0704), surface = Color(0xFF1A120A),
    ),
    ArohiPalette(
        id = "emerald_matrix", label = "Emerald Matrix",
        primary = Color(0xFF3DFFA8), secondary = Color(0xFF2ED3C6), deep = Color(0xFF053A2A),
        background = Color(0xFF040A08), surface = Color(0xFF0A1814),
    ),
    ArohiPalette(
        id = "crimson_pulse", label = "Crimson Pulse",
        primary = Color(0xFFFF4D6D), secondary = Color(0xFFFF9E5E), deep = Color(0xFF4A0618),
        background = Color(0xFF0C0406), surface = Color(0xFF1C0B10),
    ),
    ArohiPalette(
        id = "aurora", label = "Aurora",
        primary = Color(0xFF5CF2C8), secondary = Color(0xFF9C7BFF), deep = Color(0xFF0B2C4A),
        background = Color(0xFF04080D), surface = Color(0xFF0B1620),
    ),
)

val LocalPalette = staticCompositionLocalOf { ArohiPalettes.first() }

/** Milliseconds for one full trip around the colour wheel in the RGB theme. */
private const val RGB_CYCLE_MS = 12_000

private fun paletteById(id: String): ArohiPalette =
    ArohiPalettes.firstOrNull { it.id == id } ?: ArohiPalettes.first()

/** Rotates [color] to [hue] degrees while keeping the palette's saturation and brightness feel. */
private fun hueColor(hue: Float, saturation: Float, value: Float): Color =
    Color.hsv(((hue % 360f) + 360f) % 360f, saturation, value)

/**
 * Resolves the palette for the current [appearance]: the chosen theme, an optional custom orb
 * colour on top of it, or a continuously cycling spectrum when the RGB theme is on.
 */
@Composable
fun rememberPalette(appearance: Appearance): ArohiPalette {
    val base = paletteById(appearance.themeId)
    if (appearance.rgbCycle) {
        val transition = rememberInfiniteTransition(label = "rgb")
        val hue by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(RGB_CYCLE_MS, easing = LinearEasing), RepeatMode.Restart),
            label = "hue",
        )
        return base.copy(
            id = "rgb",
            label = "RGB",
            primary = hueColor(hue, 0.78f, 1f),
            secondary = hueColor(hue + 70f, 0.70f, 1f),
            deep = hueColor(hue + 20f, 0.85f, 0.32f),
        )
    }
    val custom = appearance.customOrbColor ?: return base
    val color = Color(custom.toInt())
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(custom.toInt(), hsv)
    return base.copy(
        primary = color,
        secondary = hueColor(hsv[0] + 45f, (hsv[1] * 0.9f).coerceIn(0.35f, 1f), 1f),
        deep = hueColor(hsv[0] + 10f, 0.85f, 0.30f),
    )
}

private val ArohiTypography = Typography().run {
    val display = FontFamily.SansSerif
    copy(
        titleLarge = titleLarge.copy(fontFamily = display, fontWeight = FontWeight.Medium, letterSpacing = 1.5.sp),
        titleMedium = titleMedium.copy(fontFamily = display, fontWeight = FontWeight.Medium, letterSpacing = 1.sp),
        labelSmall = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            fontSize = 10.sp,
            letterSpacing = 2.sp,
        ),
        labelMedium = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            fontSize = 12.sp,
            letterSpacing = 1.5.sp,
        ),
    )
}

@Composable
fun ArohiTheme(appearance: Appearance, content: @Composable () -> Unit) {
    val palette = rememberPalette(appearance)
    val scheme = darkColorScheme(
        primary = palette.primary,
        onPrimary = palette.background,
        secondary = palette.secondary,
        onSecondary = palette.background,
        background = palette.background,
        onBackground = palette.onSurface,
        surface = palette.surface,
        onSurface = palette.onSurface,
        surfaceVariant = palette.surface,
        onSurfaceVariant = palette.muted,
        outline = palette.primary.copy(alpha = 0.35f),
        error = palette.danger,
    )
    CompositionLocalProvider(LocalPalette provides palette) {
        MaterialTheme(colorScheme = scheme, typography = ArohiTypography, content = content)
    }
}
