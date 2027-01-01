package com.bunty.clipsync

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

@Composable
fun SettingsToggleCard(
    title: String,
    subtitle: String? = null,
    iconRawResId: Int,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val view = LocalView.current
    val cardAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.52f,
        animationSpec = tween(200),
        label = "toggle_card_alpha"
    )
    // Dim dependent cloud toggles when Full Offline Mode overrides them,
    // while preserving their stored boolean values for when Offline Mode is turned back off.
    SettingsGlassCard(
        modifier = modifier
            .alpha(cardAlpha)
            .semantics(mergeDescendants = true) {
                contentDescription = buildString {
                    append(title)
                    if (!subtitle.isNullOrBlank()) append(". $subtitle")
                    if (!enabled) append(". Disabled while Full Offline Mode is active.")
                }
            }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 82.dp)
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SettingsIconTile(
                rawResId = iconRawResId,
                contentDescription = null,
                tileSize = 54.dp,
                iconSize = 30.dp
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontFamily = SettingsRobotoFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 18.sp,
                    lineHeight = 22.sp,
                    letterSpacing = (-0.03).em,
                    color = SettingsColors.BodyBlack
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        fontFamily = SettingsRobotoFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp,
                        lineHeight = 17.sp,
                        color = SettingsColors.SubtitleDark
                    )
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            Switch(
                checked = checked,
                onCheckedChange = {
                    HapticUtil.performToggleHaptic(view)
                    onCheckedChange(it)
                },
                enabled = enabled,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = SettingsColors.ToggleBlue,
                    checkedBorderColor = Color.Transparent,
                    uncheckedThumbColor = Color.White,
                    uncheckedTrackColor = Color(0xFFD0D5E6),
                    uncheckedBorderColor = Color.Transparent,
                    disabledCheckedThumbColor = Color.White.copy(alpha = 0.8f),
                    disabledCheckedTrackColor = SettingsColors.ToggleBlue.copy(alpha = 0.4f),
                    disabledUncheckedThumbColor = Color.White.copy(alpha = 0.8f),
                    disabledUncheckedTrackColor = Color(0xFFD0D5E6).copy(alpha = 0.5f)
                )
            )
        }
    }
}
