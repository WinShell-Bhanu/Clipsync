package com.bunty.clipsync

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Verified existing URL from NewHomeScreen.kt:291.
const val CLIPSYNC_SUPPORT_URL = "https://buymeacoffee.com/clipsync"

@Composable
fun SettingsSupportCard(
    onSupportClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val view = LocalView.current
    val reduceMotion = rememberReducedMotion()

    val offsetX = remember { Animatable(0f) }
    var isHolding by remember { mutableStateOf(false) }
    var dragVelocityPx by remember { mutableFloatStateOf(0f) }
    var crossedThreshold by remember { mutableStateOf(false) }

    // Immediate tactile grow on press/hold, bouncy spring settle on release.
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
        label = "support_thumb_scale"
    )

    // Velocity-reactive tilt & subtle horizontal stretch while sliding.
    val targetTilt = if (reduceMotion || !isHolding) 0f else (dragVelocityPx * 0.22f).coerceIn(-6.5f, 6.5f)
    val thumbTilt by animateFloatAsState(
        targetValue = targetTilt,
        animationSpec = spring(dampingRatio = 0.58f, stiffness = 480f),
        label = "support_thumb_tilt"
    )
    val targetStretchX = if (reduceMotion || !isHolding) 1f else 1f + (kotlin.math.abs(dragVelocityPx) * 0.0022f).coerceAtMost(0.045f)
    val thumbStretchX by animateFloatAsState(
        targetValue = targetStretchX,
        animationSpec = spring(dampingRatio = 0.6f, stiffness = 480f),
        label = "support_thumb_stretch"
    )

    SettingsGlassCard(
        modifier = modifier.semantics {
            contentDescription = "Slide to open Buy Me a Coffee and support ClipSync."
            customActions = listOf(
                CustomAccessibilityAction(label = "Open Buy Me a Coffee") {
                    onSupportClick()
                    true
                }
            )
        },
        shape = RoundedCornerShape(percent = 50)
    ) {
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

            // Recessed warm yellow inner track matching Figma node 482:574.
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
                    .background(SettingsColors.SupportTrackBg)
                    .drawWithContent {
                        drawContent()
                        // Warm golden fill intensifies as the user slides across
                        if (progress > 0.01f) {
                            drawRoundRect(
                                color = Color(0xFFFFDD00).copy(alpha = 0.20f * progress),
                                cornerRadius = CornerRadius(size.height / 2f, size.height / 2f)
                            )
                        }
                        // Soft creamy golden inner glow matching Figma node 482:574
                        drawRoundRect(
                            brush = Brush.verticalGradient(
                                0.0f to SettingsColors.SupportGlow.copy(alpha = 0.26f),
                                0.22f to Color.Transparent,
                                0.78f to Color.Transparent,
                                1.0f to SettingsColors.SupportGlow.copy(alpha = 0.26f)
                            ),
                            cornerRadius = CornerRadius(size.height / 2f, size.height / 2f)
                        )
                    }
            ) {
                Text(
                    text = "Need some Support <3",
                    fontFamily = SettingsRobotoFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 18.sp,
                    letterSpacing = (-0.03).em,
                    color = SettingsColors.SupportText,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(start = 24.dp, end = 36.dp)
                        .graphicsLayer {
                            alpha = (1f - (progress * 1.15f)).coerceIn(0f, 1f)
                            translationX = if (reduceMotion) 0f else progress * 24f
                        }
                )

                SliderChevronGroup(
                    color = SettingsColors.SupportChevron,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 18.dp)
                        .graphicsLayer {
                            alpha = (1f - (progress * 1.3f)).coerceIn(0f, 1f)
                            translationX = if (reduceMotion) 0f else progress * 14f
                        }
                )
            }

            // Protruding yellow rounded-square thumb matching Figma node 482:575.
            // Grows immediately on touch/hold, reacts to drag velocity, and springs with bounce.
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
                        ambientColor = Color.Black.copy(alpha = 0.28f),
                        spotColor = Color.Black.copy(alpha = 0.28f)
                    )
                    .clip(thumbShape)
                    .background(Color(0xFFFDE86B))
                    .drawWithContent {
                        drawContent()
                        val borderPx = 4.5.dp.toPx()
                        val innerRadius = (21.dp.toPx() - borderPx).coerceAtLeast(0f)
                        drawRoundRect(
                            brush = Brush.radialGradient(
                                0.55f to Color.Transparent,
                                1.0f to Color.Black.copy(alpha = 0.14f),
                                center = Offset(size.width / 2f, size.height / 2f),
                                radius = size.maxDimension * 0.65f
                            ),
                            topLeft = Offset(borderPx, borderPx),
                            size = Size(size.width - borderPx * 2f, size.height - borderPx * 2f),
                            cornerRadius = CornerRadius(innerRadius, innerRadius)
                        )
                    }
                    .border(4.5.dp, Color.White, thumbShape)
                    .pointerInput(maxDragPx, reduceMotion) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            isHolding = true
                            crossedThreshold = false
                            dragVelocityPx = 0f
                            HapticUtil.performUIHaptic(view)

                            val velocityTracker = VelocityTracker()
                            velocityTracker.addPosition(down.uptimeMillis, down.position)
                            var totalMoved = 0f

                            horizontalDrag(down.id) { change ->
                                val delta = change.positionChange().x
                                change.consume()
                                totalMoved += kotlin.math.abs(delta)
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
                                if (offsetX.value >= maxDragPx * 0.85f) {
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
                                    onSupportClick()
                                    // Reset thumb smoothly so it is ready again when returning from browser.
                                    delay(350)
                                    offsetX.animateTo(
                                        targetValue = 0f,
                                        animationSpec = if (reduceMotion) {
                                            spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessHigh)
                                        } else {
                                            spring(dampingRatio = 0.56f, stiffness = 360f)
                                        }
                                    )
                                } else if (totalMoved < 6f && !reduceMotion) {
                                    // Gentle playful nudge on tap to hint "slide me!"
                                    offsetX.animateTo(
                                        targetValue = maxDragPx * 0.12f,
                                        animationSpec = spring(dampingRatio = 0.55f, stiffness = 500f)
                                    )
                                    offsetX.animateTo(
                                        targetValue = 0f,
                                        animationSpec = spring(dampingRatio = 0.48f, stiffness = 360f)
                                    )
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
                Box(
                    modifier = Modifier.graphicsLayer {
                        if (!reduceMotion) {
                            translationX = (dragVelocityPx * 0.14f).coerceIn(-4.5f, 4.5f)
                            rotationZ = (progress * 10f) + (dragVelocityPx * 0.15f).coerceIn(-5f, 5f)
                        }
                    },
                    contentAlignment = Alignment.Center
                ) {
                    SettingsSvgIcon(
                        rawResId = R.raw.settings_bmc_fill,
                        contentDescription = null,
                        modifier = Modifier.size(width = 16.dp, height = 24.dp)
                    )
                    SettingsSvgIcon(
                        rawResId = R.raw.settings_bmc_outline,
                        contentDescription = null,
                        modifier = Modifier.size(width = 26.dp, height = 36.dp)
                    )
                }
            }
        }
    }
}
