package com.bunty.clipsync

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity

enum class HapticKind {
    NONE,
    UI,
    VIRTUAL_KEY,
    CONFIRM,
    REJECT,
    TOGGLE
}

object ClipSyncMotion {
    const val fastDurationMs = 160
    const val standardDurationMs = 220
    const val exitDurationMs = 150

    fun <T> snappySpring() = spring<T>(
        dampingRatio = 0.85f,
        stiffness = Spring.StiffnessMedium
    )

    fun <T> smoothSpring() = spring<T>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow
    )

    fun <T> expressiveSpring() = spring<T>(
        dampingRatio = 0.72f,
        stiffness = Spring.StiffnessMediumLow
    )
}

@Composable
fun Modifier.tactilePressScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = 0.96f,
    pressedAlpha: Float = 0.90f
): Modifier {
    val reduceMotion = rememberReducedMotion()
    val isPressed by interactionSource.collectIsPressedAsState()
    val targetScale = if (enabled && isPressed && !reduceMotion) pressedScale else 1f
    val targetAlpha = if (enabled && isPressed) pressedAlpha else 1f

    val scale by animateFloatAsState(
        targetValue = targetScale,
        animationSpec = if (reduceMotion) tween(0) else ClipSyncMotion.snappySpring(),
        label = "tactile_scale"
    )
    val alpha by animateFloatAsState(
        targetValue = targetAlpha,
        animationSpec = tween(durationMillis = if (isPressed) 90 else 150),
        label = "tactile_alpha"
    )

    return this.graphicsLayer {
        scaleX = scale
        scaleY = scale
        this.alpha = alpha
    }
}

@Composable
fun Modifier.tactileClickable(
    enabled: Boolean = true,
    pressedScale: Float = 0.96f,
    pressedAlpha: Float = 0.90f,
    haptic: HapticKind = HapticKind.UI,
    onClick: () -> Unit
): Modifier {
    val view = LocalView.current
    val interactionSource = remember { MutableInteractionSource() }
    return this
        .tactilePressScale(
            interactionSource = interactionSource,
            enabled = enabled,
            pressedScale = pressedScale,
            pressedAlpha = pressedAlpha
        )
        .clickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            onClick = {
                when (haptic) {
                    HapticKind.NONE -> Unit
                    HapticKind.UI -> HapticUtil.performUIHaptic(view)
                    HapticKind.VIRTUAL_KEY -> HapticUtil.performVirtualKeyHaptic(view)
                    HapticKind.CONFIRM -> HapticUtil.performConfirmHaptic(view)
                    HapticKind.REJECT -> HapticUtil.performRejectHaptic(view)
                    HapticKind.TOGGLE -> HapticUtil.performToggleHaptic(view)
                }
                onClick()
            }
        )
}

@Composable
fun ClipSyncCrossfadeText(
    text: String,
    color: Color,
    fontSize: TextUnit,
    fontWeight: FontWeight = FontWeight.Normal,
    fontFamily: FontFamily? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    maxLines: Int = 1,
    overflow: TextOverflow = TextOverflow.Ellipsis,
    verticalOffsetDp: Float = 4f,
    modifier: Modifier = Modifier
) {
    val reduceMotion = rememberReducedMotion()
    val offsetPx = with(LocalDensity.current) { verticalOffsetDp.dp.roundToPx() }

    AnimatedContent(
        targetState = text,
        transitionSpec = {
            if (reduceMotion) {
                fadeIn(tween(120)).togetherWith(fadeOut(tween(100)))
            } else {
                (fadeIn(tween(180)) + slideInVertically(tween(180)) { offsetPx })
                    .togetherWith(fadeOut(tween(120)) + slideOutVertically(tween(120)) { -offsetPx })
                    .using(SizeTransform(clip = false))
            }
        },
        modifier = modifier,
        label = "crossfade_text"
    ) { value ->
        Text(
            text = value,
            color = color,
            fontSize = fontSize,
            fontWeight = fontWeight,
            fontFamily = fontFamily,
            letterSpacing = letterSpacing,
            maxLines = maxLines,
            overflow = overflow
        )
    }
}
