package com.omnipixel.hypercapsule

import android.graphics.Typeface
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import android.content.Context

/**
 * Material 3 Expressive look for the island: dynamic (wallpaper) colours from the dark
 * scheme, rounded Google Sans type, and the expressive spring motion tokens.
 */
object Expressive {
    // M3 Expressive motion scheme (spatial = size/position, effects = alpha/colour).
    fun <T> spatialFast(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.6f, stiffness = 800f)
    fun <T> spatial(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.72f, stiffness = 380f)
    fun <T> spatialSlow(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.8f, stiffness = 200f)
    fun <T> effects(): FiniteAnimationSpec<T> = spring(dampingRatio = 1f, stiffness = 1600f)

    // Island morph: visibly springy (overshoots a little and settles), like Hyper Island.
    fun <T> bouncy(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.58f, stiffness = 420f)
    fun <T> bouncyFast(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.52f, stiffness = 650f)
    /** Content blur while it enters/leaves, in dp. */
    const val MORPH_BLUR_DP = 14f
    fun <T> effectsSlow(): FiniteAnimationSpec<T> = spring(dampingRatio = 1f, stiffness = 800f)

    val Positive = Color(0xFF7CDB8A)
    val PositiveContainer = Color(0xFF1F5130)
    val Negative = Color(0xFFFFB4AB)
    val NegativeContainer = Color(0xFFD93B30)
    val Island = Color.Black

    private val base: Typeface by lazy {
        listOf("google-sans-flex", "google-sans-text", "google-sans")
            .map { Typeface.create(it, Typeface.NORMAL) }
            .firstOrNull { it != Typeface.DEFAULT } ?: Typeface.DEFAULT
    }
    /** One family per weight: a single-typeface FontFamily ignores fontWeight (SemiBold came out regular). */
    private val families = java.util.concurrent.ConcurrentHashMap<Int, FontFamily>()
    private fun family(weight: FontWeight): FontFamily = families.getOrPut(weight.weight) {
        FontFamily(Typeface.create(base, weight.weight, false))
    }

    fun text(size: TextUnit, weight: FontWeight = FontWeight.Medium, color: Color = Color.White, tabular: Boolean = false) =
        TextStyle(
            fontFamily = family(weight),
            fontSize = size,
            fontWeight = weight,
            color = color,
            letterSpacing = 0.sp,
            fontFeatureSettings = if (tabular) "tnum" else null,
        )

    fun scheme(ctx: Context): ColorScheme =
        runCatching { dynamicDarkColorScheme(ctx) }.getOrElse { darkColorScheme() }
}

val LocalScheme = staticCompositionLocalOf { darkColorScheme() }

@Composable
@ReadOnlyComposable
fun Tone.color(): Color {
    val s = LocalScheme.current
    return when (this) {
        Tone.Primary -> s.primary
        Tone.Secondary -> s.secondary
        Tone.Tertiary -> s.tertiary
        Tone.Positive -> Expressive.Positive
        Tone.Negative -> Expressive.Negative
        Tone.Muted -> s.onSurfaceVariant
        Tone.OnSurface -> s.onSurface
        Tone.ClockBlue -> androidx.compose.ui.graphics.Color(0xFF4A86FF)
        Tone.NavGreen -> androidx.compose.ui.graphics.Color(0xFF4ADE80)
    }
}

/** Container/content pair for filled buttons in the expanded card. */
@Composable
@ReadOnlyComposable
fun Tone.buttonColors(): Pair<Color, Color> {
    val s = LocalScheme.current
    return when (this) {
        Tone.Positive -> Expressive.Positive to Color(0xFF00391A)
        Tone.Negative -> Expressive.NegativeContainer to Color.White
        Tone.Primary -> s.primary to s.onPrimary
        Tone.Tertiary -> s.tertiaryContainer to s.onTertiaryContainer
        else -> s.secondaryContainer to s.onSecondaryContainer
    }
}
