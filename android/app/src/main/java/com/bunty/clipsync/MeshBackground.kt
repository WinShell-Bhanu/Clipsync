package com.bunty.clipsync

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Full-screen mesh gradient rendered behind the NavHost so it persists
 * across navigation transitions without recreating or jumping.
 *
 * Whenever [transitionKey] changes (setup screens or main tabs), the blobs
 * perform a subtle, deterministic drift over ~1200ms with [FastOutSlowInEasing]
 * and decelerate smoothly to a complete stop (zero idle CPU/GPU cost).
 * Uses radial gradients inside [drawWithCache] to avoid heavy full-screen
 * Gaussian blur RenderEffect passes during screen transitions.
 */
@Composable
fun MeshBackground(
    modifier: Modifier = Modifier,
    transitionKey: Any = "default",
    onPulse: Boolean = false,
    isPaused: Boolean = false,
    autoPauseDelayMillis: Long = -1L,
    content: @Composable () -> Unit
) {
    val baseColor = remember { Color(0xFFB1C2F6) }
    val color1 = remember { Color(0xFF91ACFD) }
    val color2 = remember { Color(0xFF607DFE) }
    val color3 = remember { Color(0xFFDAFFFD).copy(alpha = 0.65f) }

    // Deterministic gentle target phase offset per screen key.
    val targetPhase = remember(transitionKey) {
        val hash = abs(transitionKey.hashCode())
        when (transitionKey.toString()) {
            "landing", "landing2" -> 0.0f
            "syncmode" -> 0.55f
            "bluetooth" -> 1.05f
            "pairing" -> 1.55f
            "connection" -> 2.05f
            "permission" -> 2.55f
            "homescreen:home", "homescreen" -> 0.25f
            "homescreen:history" -> 0.90f
            "homescreen:settings" -> 1.50f
            "diagnostics" -> 2.20f
            else -> ((hash % 12) * 0.45f)
        }
    }

    val phase = remember { Animatable(targetPhase) }
    val pulseBoost = remember { Animatable(0f) }

    LaunchedEffect(targetPhase, isPaused) {
        if (isPaused) {
            phase.snapTo(targetPhase)
        } else if (phase.value != targetPhase) {
            phase.animateTo(
                targetValue = targetPhase,
                animationSpec = tween(
                    durationMillis = 1200,
                    easing = FastOutSlowInEasing
                )
            )
        }
    }

    LaunchedEffect(onPulse, isPaused) {
        if (onPulse && !isPaused) {
            pulseBoost.animateTo(
                targetValue = 0.10f,
                animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing)
            )
            pulseBoost.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = 700, easing = FastOutSlowInEasing)
            )
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(baseColor)
            .drawWithCache {
                val w = size.width
                val h = size.height
                val r1 = w * 0.88f
                val r2 = w * 0.96f
                val r3 = w * 0.60f

                onDrawBehind {
                    val t = phase.value
                    val boost = 1f + pulseBoost.value

                    // Subtle small-amplitude drift around each blob's anchor point.
                    val c1 = Offset(
                        x = w * 0.20f + cos(t) * w * 0.14f,
                        y = h * 0.26f + sin(t) * h * 0.09f
                    )
                    val c2 = Offset(
                        x = w * 0.82f + cos(t * -0.8f) * w * 0.14f,
                        y = h * 0.72f + sin(t * 0.6f) * h * 0.09f
                    )
                    val c3 = Offset(
                        x = w * 0.48f + sin(t * 1.15f) * w * 0.11f,
                        y = h * 0.48f + cos(t * 0.9f) * h * 0.08f
                    )

                    drawCircle(
                        brush = Brush.radialGradient(
                            0.0f to color1.copy(alpha = 0.98f),
                            0.52f to color1.copy(alpha = 0.86f),
                            0.82f to color1.copy(alpha = 0.28f),
                            1.0f to color1.copy(alpha = 0f),
                            center = c1,
                            radius = r1 * boost
                        ),
                        radius = r1 * boost,
                        center = c1
                    )
                    drawCircle(
                        brush = Brush.radialGradient(
                            0.0f to color2.copy(alpha = 0.96f),
                            0.50f to color2.copy(alpha = 0.82f),
                            0.80f to color2.copy(alpha = 0.26f),
                            1.0f to color2.copy(alpha = 0f),
                            center = c2,
                            radius = r2 * boost
                        ),
                        radius = r2 * boost,
                        center = c2
                    )
                    drawCircle(
                        brush = Brush.radialGradient(
                            0.0f to color3.copy(alpha = 0.80f),
                            0.45f to color3.copy(alpha = 0.56f),
                            0.78f to color3.copy(alpha = 0.16f),
                            1.0f to color3.copy(alpha = 0f),
                            center = c3,
                            radius = r3 * boost
                        ),
                        radius = r3 * boost,
                        center = c3
                    )
                }
            }
    ) {
        content()
    }
}
