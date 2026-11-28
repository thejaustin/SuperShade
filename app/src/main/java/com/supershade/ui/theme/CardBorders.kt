package com.supershade.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.supershade.settings.CardBorderWidth

/**
 * Ambient CompositionLocal providing the current [CardBorderWidth] configured by the user.
 */
val LocalCardBorderWidth = staticCompositionLocalOf { CardBorderWidth.THIN }

/**
 * Returns a standardized [BorderStroke] matching the user's preferred [CardBorderWidth].
 * If [borderWidth] is [CardBorderWidth.NONE], returns null.
 */
@Composable
fun getCardBorder(
    borderWidth: CardBorderWidth = LocalCardBorderWidth.current,
    borderColor: Color? = null,
    alpha: Float = 0.35f,
): BorderStroke? {
    if (borderWidth == CardBorderWidth.NONE || borderWidth.widthDp <= 0f) return null
    if (borderColor != null) {
        return BorderStroke(borderWidth.widthDp.dp, borderColor)
    }

    val shadeTheme = LocalShadeTheme.current
    if (shadeTheme is ShadeTheme.Cyberpunk) {
        val neonBrush = Brush.linearGradient(
            colors = listOf(
                MaterialTheme.colorScheme.primary.copy(alpha = (alpha * 1.8f).coerceIn(0.40f, 0.90f)),
                MaterialTheme.colorScheme.secondary.copy(alpha = (alpha * 1.5f).coerceIn(0.30f, 0.85f)),
            ),
            start = Offset.Zero,
            end = Offset(450f, 250f),
        )
        return BorderStroke(borderWidth.widthDp.dp, neonBrush)
    }

    val backdropTheme = LocalBackdropTheme.current
    if (backdropTheme == BackdropTheme.LIQUID_GLASS) {
        // Plus: a rim lit from the top left, fading through the middle, with a faint counter-glint
        // at the bottom right. The gradient spans the card (not a fixed pixel size), so a wide
        // container and a small tile catch the light alike.
        val specularBrush = Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = (alpha * 1.5f).coerceIn(0.22f, 0.60f)),
                Color.White.copy(alpha = (alpha * 0.25f).coerceIn(0.04f, 0.12f)),
                Color.White.copy(alpha = (alpha * 0.70f).coerceIn(0.10f, 0.32f)),
            ),
        )
        return BorderStroke(borderWidth.widthDp.dp, specularBrush)
    }

    val strokeColor = when (shadeTheme) {
        is ShadeTheme.Nothing -> MaterialTheme.colorScheme.outline.copy(alpha = (alpha * 1.2f).coerceIn(0.20f, 0.65f))
        is ShadeTheme.Pixel -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = (alpha * 0.85f).coerceIn(0.15f, 0.45f))
        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = alpha)
    }
    return BorderStroke(borderWidth.widthDp.dp, strokeColor)
}
