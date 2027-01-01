package com.bunty.clipsync

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@Composable
fun SettingsResetPairingSlider(
    isResetting: Boolean,
    enabled: Boolean,
    onResetConfirmed: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val view = LocalView.current
    val reduceMotion = rememberReducedMotion()

    val offsetX = remember { Animatable(0f) }
    var isHolding by remember { mutableStateOf(false) }
    var dragVelocityPx by remember { mutableFloatStateOf(0f) }
    var didFire by remember(isResetting) { mutableStateOf(false) }
    var crossedThreshold by remember { mutableStateOf(false) }

    // If resetting finishes or is cancelled externally, smoothly spring back to resting position.
    LaunchedEffect(isResetting) {
        if (!isResetting && offsetX.value > 0f) {
            offsetX.animateTo(
                targetValue = 0f,
                animationSpec = if (reduceMotion) {
                    spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessHigh)
                } else {
                    spring(dampingRatio = 0.56f, stiffness = 360f)
                }
            )
        }
    }

    // Immediate tactile scale-up on press/hold, bouncy spring settle on release.
    val thumbScale by animateFloatAsState(
        targetValue = when {
            reduceMotion -> 1f
            isHolding -> 1.09f
            else -> 1f
        },
        animationSpec = spring(
            dampingRatio = 0.48f,
            stiffness = 520f
        ),
        label = "reset_thumb_scale"
    )

    // Subtle velocity-reactive tilt & horizontal stretch while sliding.
    val targetTilt = if (reduceMotion || !isHolding) 0f else (dragVelocityPx * 0.22f).coerceIn(-6.5f, 6.5f)
    val thumbTilt by animateFloatAsState(
        targetValue = targetTilt,
        animationSpec = spring(dampingRatio = 0.58f, stiffness = 480f),
        label = "reset_thumb_tilt"
    )
    val targetStretchX = if (reduceMotion || !isHolding) 1f else 1f + (kotlin.math.abs(dragVelocityPx) * 0.0022f).coerceAtMost(0.045f)
    val thumbStretchX by animateFloatAsState(
        targetValue = targetStretchX,
        animationSpec = spring(dampingRatio = 0.6f, stiffness = 480f),
        label = "reset_thumb_stretch"
    )

    val cardAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.6f,
        animationSpec = tween(200),
        label = "reset_slider_alpha"
    )
    SettingsGlassCard(
        modifier = modifier
            .alpha(cardAlpha)
            .semantics {
                contentDescription =
                    "Slide to Reset Pairing. Unpairs this device from your Mac. Does not delete local clipboard history."
                customActions = if (enabled && !isResetting) {
                    listOf(
                        CustomAccessibilityAction(label = "Reset pairing") {
                            onResetConfirmed()
                            true
                        }
                    )
                } else emptyList()
            },
        shape = RoundedCornerShape(percent = 50)
    ) {
        // Outer capsule padding matches Figma (height ~82dp, track 58dp, thumb 63dp x 61dp).
        // Keeping track and thumb as siblings lets the thumb grow & protrude cleanly without clipping.
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(82.dp)
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            val thumbWidth = 63.dp
            val thumbHeight = 61.dp
            val trackHeight = 58.dp
            val maxDragPx = with(density) { (maxWidth - thumbWidth).toPx() }.coerceAtLeast(1f)
            val progress = (offsetX.value / maxDragPx).coerceIn(0f, 1f)

            // Recessed inner pill track (#D4D9FC) with soft inner glow & progress-reactive blush.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp)
                    .height(trackHeight)
                    .shadow(
                        elevation = 8.dp,
                        shape = RoundedCornerShape(percent = 50),
                        ambientColor = Color.White,
                        spotColor = Color.White
                    )
                    .clip(RoundedCornerShape(percent = 50))
                    .background(SettingsColors.ResetTrackBg)
                    .drawWithContent {
                        drawContent()
                        // Subtle progress fill trailing behind the sliding thumb
                        if (progress > 0.01f) {
                            drawRoundRect(
                                color = SettingsColors.DestructiveRed.copy(alpha = 0.14f * progress),
                                cornerRadius = CornerRadius(size.height / 2f, size.height / 2f)
                            )
                        }
                        // Subtle inset inner shadow along top/bottom matching Figma inset 0 0 25px #BAC3FD
                        drawRoundRect(
                            brush = Brush.verticalGradient(
                                0.0f to SettingsColors.ResetTrackInnerGlow.copy(alpha = 0.55f),
                                0.20f to Color.Transparent,
                                0.80f to Color.Transparent,
                                1.0f to SettingsColors.ResetTrackInnerGlow.copy(alpha = 0.55f)
                            ),
                            cornerRadius = CornerRadius(size.height / 2f, size.height / 2f)
                        )
                    }
            ) {
                Text(
                    text = if (isResetting) "Resetting Pairing…" else "Slide to Reset Pairing",
                    fontFamily = SettingsRobotoFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 18.sp,
                    letterSpacing = (-0.03).em,
                    color = SettingsColors.DestructiveText,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(start = 24.dp, end = 36.dp)
                        .graphicsLayer {
                            alpha = (1f - (progress * 1.15f)).coerceIn(0f, 1f)
                            translationX = if (reduceMotion) 0f else progress * 24f
                        }
                )

                SliderChevronGroup(
                    color = SettingsColors.ResetChevron,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 18.dp)
                        .graphicsLayer {
                            alpha = (1f - (progress * 1.3f)).coerceIn(0f, 1f)
                            translationX = if (reduceMotion) 0f else progress * 14f
                        }
                )
            }

            // Draggable red rounded-square thumb matching Figma node 469:525.
            // Uses raw pointerInput so the thumb grows the instant a finger touches down,
            // tracks horizontal movement 1:1, and hands release velocity into a bouncy spring.
            val thumbShape = RoundedCornerShape(21.dp)
            Box(
                modifier = Modifier
                    .graphicsLayer {
                        translationX = offsetX.value
                        scaleX = thumbScale * thumbStretchX
                        scaleY = thumbScale / (1f + (thumbStretchX - 1f) * 0.45f)
                        rotationZ = thumbTilt
                    }
                    .width(thumbWidth)
                    .height(thumbHeight)
                    .shadow(
                        elevation = if (isHolding) 14.dp else 10.dp,
                        shape = thumbShape,
                        ambientColor = Color.Black.copy(alpha = 0.30f),
                        spotColor = Color.Black.copy(alpha = 0.30f)
                    )
                    .clip(thumbShape)
                    .background(SettingsColors.DestructiveRed)
                    .drawWithContent {
                        drawContent()
                        // Subtle dark inner vignette matching Figma inset 0 0 24.4px #000000CC
                        val borderPx = 4.5.dp.toPx()
                        val innerRadius = (21.dp.toPx() - borderPx).coerceAtLeast(0f)
                        drawRoundRect(
                            brush = Brush.radialGradient(
                                0.55f to Color.Transparent,
                                1.0f to Color.Black.copy(alpha = 0.22f),
                                center = Offset(size.width / 2f, size.height / 2f),
                                radius = size.maxDimension * 0.65f
                            ),
                            topLeft = Offset(borderPx, borderPx),
                            size = Size(size.width - borderPx * 2f, size.height - borderPx * 2f),
                            cornerRadius = CornerRadius(innerRadius, innerRadius)
                        )
                    }
                    .border(4.5.dp, Color.White, thumbShape)
                    .pointerInput(enabled, isResetting, maxDragPx, reduceMotion) {
                        if (!enabled || isResetting) return@pointerInput
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (didFire) return@awaitEachGesture
                            isHolding = true
                            crossedThreshold = false
                            dragVelocityPx = 0f
                            HapticUtil.performUIHaptic(view)

                            val velocityTracker = VelocityTracker()
                            velocityTracker.addPosition(down.uptimeMillis, down.position)

                            horizontalDrag(down.id) { change ->
                                val delta = change.positionChange().x
                                change.consume()
                                velocityTracker.addPosition(change.uptimeMillis, change.position)
                                dragVelocityPx = delta
                                val next = (offsetX.value + delta).coerceIn(0f, maxDragPx)
                                val nowCrossed = next >= maxDragPx * 0.85f
                                if (nowCrossed && !crossedThreshold) {
                                    crossedThreshold = true
                                    HapticUtil.performVirtualKeyHaptic(view)
                                } else if (!nowCrossed && crossedThreshold) {
                                    crossedThreshold = false
                                }
                                scope.launch { offsetX.snapTo(next) }
                            }

                            isHolding = false
                            dragVelocityPx = 0f
                            val releaseVelocity = velocityTracker.calculateVelocity().x

                            scope.launch {
                                if (offsetX.value >= maxDragPx * 0.85f && !didFire) {
                                    didFire = true
                                    HapticUtil.performVirtualKeyHaptic(view)
                                    offsetX.animateTo(
                                        targetValue = maxDragPx,
                                        initialVelocity = releaseVelocity.coerceAtLeast(0f),
                                        animationSpec = if (reduceMotion) {
                                            spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessHigh)
                                        } else {
                                            spring(dampingRatio = 0.62f, stiffness = 420f)
                                        }
                                    )
                                    onResetConfirmed()
                                } else {
                                    offsetX.animateTo(
                                        targetValue = 0f,
                                        initialVelocity = releaseVelocity,
                                        animationSpec = if (reduceMotion) {
                                            spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessHigh)
                                        } else {
                                            spring(dampingRatio = 0.52f, stiffness = 360f)
                                        }
                                    )
                                }
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                if (isResetting) {
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(24.dp)
                    )
                } else {
                    // Exact Figma diagonal broken-link icon with subtle drag-reactive parallax & rotation.
                    BrokenLinkThumbIcon(
                        modifier = Modifier
                            .size(28.dp)
                            .graphicsLayer {
                                if (!reduceMotion) {
                                    translationX = (dragVelocityPx * 0.12f).coerceIn(-4f, 4f)
                                    rotationZ = progress * 14f
                                }
                            }
                    )
                }
            }
        }
    }
}

// Reusable 3-chevron indicator matching Figma Group 12..17 SVGs (crisp in Preview & runtime).
@Composable
fun SliderChevronGroup(
    color: Color,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        repeat(3) {
            Canvas(modifier = Modifier.size(width = 9.dp, height = 16.dp)) {
                val stroke = Stroke(
                    width = 2.2.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round
                )
                val path = Path().apply {
                    moveTo(size.width * 0.15f, size.height * 0.08f)
                    lineTo(size.width * 0.88f, size.height * 0.50f)
                    lineTo(size.width * 0.15f, size.height * 0.92f)
                }
                drawPath(path = path, color = color, style = stroke)
            }
        }
    }
}

@Composable
private fun BrokenLinkThumbIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val strokePx = 2.8.dp.toPx()
        val stroke = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
        rotate(degrees = -45f) {
            val linkH = size.height * 0.42f
            val linkW = size.width * 0.46f
            val cy = size.height / 2f
            val gap = size.width * 0.08f
            // Left broken loop
            drawRoundRect(
                color = Color.White,
                topLeft = Offset(size.width * 0.06f, cy - linkH / 2f),
                size = Size(linkW, linkH),
                cornerRadius = CornerRadius(linkH / 2f, linkH / 2f),
                style = stroke
            )
            // Right broken loop
            drawRoundRect(
                color = Color.White,
                topLeft = Offset(size.width - size.width * 0.06f - linkW, cy - linkH / 2f),
                size = Size(linkW, linkH),
                cornerRadius = CornerRadius(linkH / 2f, linkH / 2f),
                style = stroke
            )
            // Center break notch (matches the clean separated chain look in Figma)
            drawLine(
                color = SettingsColors.DestructiveRed,
                start = Offset(size.width / 2f - gap, cy - linkH),
                end = Offset(size.width / 2f + gap, cy + linkH),
                strokeWidth = strokePx * 1.15f
            )
        }
    }
}

@Preview(showBackground = true, widthDp = 412, heightDp = 360)
@Composable
fun SettingsSlidersComparisonPreview() {
    ClipSyncTheme {
        MeshBackground(isPaused = true) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                SettingsResetPairingSlider(
                    isResetting = false,
                    enabled = true,
                    onResetConfirmed = {}
                )
                Spacer(modifier = Modifier.height(14.dp))
                SettingsClearHistoryCard(
                    historyCount = 12,
                    isClearing = false,
                    onConfirmClear = {}
                )
                SettingsSectionHeader(text = "Support and Info")
                SettingsSupportCard(onSupportClick = {})
            }
        }
    }
}
