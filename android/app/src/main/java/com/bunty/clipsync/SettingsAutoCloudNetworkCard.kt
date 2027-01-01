package com.bunty.clipsync

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

@Composable
fun SettingsAutoCloudNetworkCard(
    selectedNetwork: AutoCloudNetwork,
    enabled: Boolean,
    onSelect: (AutoCloudNetwork) -> Unit,
    modifier: Modifier = Modifier
) {
    val view = LocalView.current
    val reduceMotion = rememberReducedMotion()
    val cardAlpha by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (enabled) 1f else 0.52f,
        animationSpec = androidx.compose.animation.core.tween(200),
        label = "auto_cloud_card_alpha"
    )
    SettingsGlassCard(
        modifier = modifier.alpha(cardAlpha)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SettingsIconTile(
                    rawResId = R.raw.settings_cloud_circle,
                    contentDescription = null,
                    tileSize = 54.dp,
                    iconSize = 34.dp
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "Auto-Cloud Network",
                        fontFamily = SettingsRobotoFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 20.sp,
                        letterSpacing = (-0.03).em,
                        color = SettingsColors.BodyBlack
                    )
                    Text(
                        // Matches Figma node 455:462 copy verbatim.
                        text = "Choose your Preferred transfer network.",
                        fontFamily = SettingsRobotoFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp,
                        color = SettingsColors.SubtitleDark
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Animated sliding pill track (only ONE pill renders at a time).
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .clip(RoundedCornerShape(50))
                    .background(SettingsColors.CardGlass80)
                    .padding(5.dp)
            ) {
                val segmentWidth = maxWidth / 2
                val targetOffset = if (selectedNetwork == AutoCloudNetwork.WIFI_ONLY) 0.dp else segmentWidth
                val animatedOffset by animateDpAsState(
                    targetValue = targetOffset,
                    animationSpec = if (reduceMotion) {
                        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessHigh)
                    } else {
                        spring(
                            dampingRatio = 0.60f,
                            stiffness = 420f
                        )
                    },
                    label = "auto_cloud_pill_offset"
                )

                Box(
                    modifier = Modifier
                        .offset(x = animatedOffset)
                        .width(segmentWidth)
                        .fillMaxHeight()
                        .shadow(4.dp, RoundedCornerShape(50), spotColor = Color.Black.copy(alpha = 0.25f))
                        .clip(RoundedCornerShape(50))
                        .background(SettingsColors.IconTileTint)
                )

                Row(modifier = Modifier.fillMaxSize()) {
                    NetworkSegmentItem(
                        label = AutoCloudNetwork.WIFI_ONLY.label,
                        iconRawResId = R.raw.settings_wifi,
                        isSelected = selectedNetwork == AutoCloudNetwork.WIFI_ONLY,
                        enabled = enabled,
                        onClick = {
                            HapticUtil.performUIHaptic(view)
                            onSelect(AutoCloudNetwork.WIFI_ONLY)
                        },
                        modifier = Modifier.weight(1f)
                    )
                    NetworkSegmentItem(
                        label = AutoCloudNetwork.WIFI_AND_MOBILE.label,
                        iconRawResId = R.raw.settings_cell_wifi,
                        isSelected = selectedNetwork == AutoCloudNetwork.WIFI_AND_MOBILE,
                        enabled = enabled,
                        onClick = {
                            HapticUtil.performUIHaptic(view)
                            onSelect(AutoCloudNetwork.WIFI_AND_MOBILE)
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun NetworkSegmentItem(
    label: String,
    iconRawResId: Int,
    isSelected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val textColor by animateColorAsState(
        targetValue = if (isSelected) SettingsColors.SegmentedText else SettingsColors.BodyBlack.copy(alpha = 0.72f),
        label = "network_seg_color"
    )
    Row(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(50))
            .semantics {
                role = Role.RadioButton
                selected = isSelected
            }
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        SettingsSvgIcon(
            rawResId = iconRawResId,
            contentDescription = null,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label,
            fontFamily = SettingsRobotoFontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 13.sp,
            letterSpacing = (-0.03).em,
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
