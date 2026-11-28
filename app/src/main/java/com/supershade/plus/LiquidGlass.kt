package com.supershade.plus

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Whether the window blur behind the shade works right now. Android 12+ blurs what is behind a
 * window, but a device can switch that off (battery saver, some power modes). Without it the glass
 * has nothing to frost, so it goes denser to keep the text readable. The shade's window sets this.
 */
object BlurSupport {
    val enabled = MutableStateFlow(true)
}

/**
 * The Liquid Glass look (Appearance → Backdrop → Liquid Glass): every card and tile surface turns
 * to frosted glass over the blurred backdrop, their borders catching the light as a specular rim.
 * [on] false leaves the theme as it is.
 *
 * The surface colours here are real, opaque-looking tints (the theme's own surface, lifted toward
 * white in the dark theme) that carry a modest alpha. Many cards re-set that alpha themselves
 * (`surfaceContainer.copy(alpha = 0.55f)`), and that has to give translucent dark glass, not white:
 * the first version made the colours white, so every such card came out as a flat white sheet.
 */
@Composable
fun LiquidGlass(on: Boolean, content: @Composable () -> Unit) {
    if (!on) {
        content()
        return
    }
    val cs = MaterialTheme.colorScheme
    val blurOn by BlurSupport.enabled.collectAsState()
    val scheme = remember(cs, blurOn) { glassScheme(cs, blurOn) }
    MaterialTheme(colorScheme = scheme, typography = MaterialTheme.typography, shapes = MaterialTheme.shapes, content = content)
}

/** The theme's colours with the surfaces turned to glass. */
internal fun glassScheme(cs: ColorScheme, blurOn: Boolean): ColorScheme {
    val dark = cs.surface.luminance() < 0.5f
    val base = cs.surface.copy(alpha = 1f)
    // Without a blur behind, the glass thickens so a busy wallpaper doesn't show through the text.
    val thicken = if (blurOn) 0f else 0.85f

    fun glass(lift: Float, alpha: Float): Color {
        val body = if (dark) lerp(base, Color.White, lift) else lerp(Color.White, base, lift)
        return body.copy(alpha = (alpha + (0.94f - alpha) * thicken).coerceIn(0f, 1f))
    }

    return if (dark) {
        cs.copy(
            surfaceContainerLowest = glass(0.03f, 0.30f),
            surfaceContainerLow = glass(0.05f, 0.36f),
            surfaceContainer = glass(0.08f, 0.44f),
            surfaceContainerHigh = glass(0.12f, 0.52f),
            surfaceContainerHighest = glass(0.16f, 0.60f),
            surfaceVariant = glass(0.12f, 0.50f),
            // Hairlines that stay a soft light grey whatever alpha a card gives them.
            outlineVariant = lerp(cs.outlineVariant.copy(alpha = 1f), Color.White, 0.45f),
        )
    } else {
        cs.copy(
            surfaceContainerLowest = glass(0.00f, 0.45f),
            surfaceContainerLow = glass(0.02f, 0.52f),
            surfaceContainer = glass(0.04f, 0.60f),
            surfaceContainerHigh = glass(0.07f, 0.68f),
            surfaceContainerHighest = glass(0.10f, 0.76f),
            surfaceVariant = glass(0.06f, 0.62f),
        )
    }
}

/**
 * The shade panel's own glass: the theme's surface, thin enough for the blur to show through,
 * a little denser at the top (where the status bar sits) and lighter toward the bottom. [opacity]
 * is the user's backdrop opacity; without a window blur ([blurOn] false) the panel goes dense.
 */
fun glassPanelBrush(surface: Color, opacity: Float, blurOn: Boolean): Brush {
    val base = if (blurOn) (opacity * 0.55f).coerceIn(0.18f, 0.60f) else 0.90f
    val top = surface.copy(alpha = (base + 0.07f).coerceAtMost(1f))
    val bottom = surface.copy(alpha = (base - 0.05f).coerceAtLeast(0.10f))
    return Brush.verticalGradient(listOf(top, bottom))
}
