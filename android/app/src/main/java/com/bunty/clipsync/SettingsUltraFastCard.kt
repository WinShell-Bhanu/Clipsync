package com.bunty.clipsync

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

@Composable
fun SettingsUltraFastCard(
    selectedPolicy: UltraFastModePolicy,
    onSelect: (UltraFastModePolicy) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val options = UltraFastModePolicy.entries // OFF, ONCE, ALWAYS_ON
    val view = LocalView.current
    val reduceMotion = rememberReducedMotion()
    val cardAlpha by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (enabled) 1f else 0.52f,
        animationSpec = androidx.compose.animation.core.tween(200),
        label = "ultrafast_card_alpha"
    )

    SettingsGlassCard(modifier = modifier.alpha(cardAlpha)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SettingsIconTile(
                    rawResId = R.raw.settings_speed,
                    contentDescription = null,
                    tileSize = 54.dp,
                    iconSize = 30.dp
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = "UltraFast LAN Transfer",
                    fontFamily = SettingsRobotoFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 18.sp,
                    letterSpacing = (-0.03).em,
                    color = SettingsColors.BodyBlack
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            // In Figma all 3 pills are drawn simultaneously to show landing spots.
            // Here only ONE animated pill slides across Off / Once / Always On.
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .clip(RoundedCornerShape(50))
                    .background(SettingsColors.CardGlass80)
                    .padding(5.dp)
            ) {
                val weights = listOf(0.85f, 0.85f, 1.3f)
                val totalWeight = weights.sum()
                val segWidths = weights.map { maxWidth * (it / totalWeight) }
                val selectedIndex = options.indexOf(selectedPolicy).coerceAtLeast(0)
                val targetWidth = segWidths[selectedIndex]
                val targetOffset = segWidths.take(selectedIndex).fold(0.dp) { acc, w -> acc + w }

                val pillSpring = if (reduceMotion) {
                    spring<androidx.compose.ui.unit.Dp>(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessHigh
                    )
                } else {
                    spring<androidx.compose.ui.unit.Dp>(
                        dampingRatio = 0.60f,
                        stiffness = 420f
                    )
                }
                val animatedOffset by animateDpAsState(
                    targetValue = targetOffset,
                    animationSpec = pillSpring,
                    label = "ultrafast_pill_offset"
                )
                val animatedWidth by animateDpAsState(
                    targetValue = targetWidth,
                    animationSpec = pillSpring,
                    label = "ultrafast_pill_width"
                )

                Box(
                    modifier = Modifier
                        .offset(x = animatedOffset)
                        .width(animatedWidth)
                        .fillMaxHeight()
                        .shadow(4.dp, RoundedCornerShape(50), spotColor = Color.Black.copy(alpha = 0.25f))
                        .clip(RoundedCornerShape(50))
                        .background(SettingsColors.IconTileTint)
                )

                Row(modifier = Modifier.fillMaxSize()) {
                    options.forEachIndexed { index, policy ->
                        val isSelected = policy == selectedPolicy
                        val segTextColor by androidx.compose.animation.animateColorAsState(
                            targetValue = if (isSelected) SettingsColors.BodyBlack else SettingsColors.SegmentedText.copy(alpha = 0.72f),
                            animationSpec = androidx.compose.animation.core.tween(180),
                            label = "uf_seg_text_color"
                        )
                        val segInteraction = remember { MutableInteractionSource() }
                        Box(
                            modifier = Modifier
                                .weight(weights[index])
                                .fillMaxHeight()
                                .tactilePressScale(
                                    interactionSource = segInteraction,
                                    enabled = enabled,
                                    pressedScale = 0.95f
                                )
                                .clip(RoundedCornerShape(50))
                                .semantics {
                                    role = Role.RadioButton
                                    selected = isSelected
                                }
                                .clickable(
                                    enabled = enabled,
                                    interactionSource = segInteraction,
                                    indication = null
                                ) {
                                    HapticUtil.performUIHaptic(view)
                                    onSelect(policy)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = policy.label,
                                fontFamily = SettingsRobotoFontFamily,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                fontSize = 17.sp,
                                letterSpacing = (-0.03).em,
                                color = segTextColor,
                                textAlign = TextAlign.Center,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}
