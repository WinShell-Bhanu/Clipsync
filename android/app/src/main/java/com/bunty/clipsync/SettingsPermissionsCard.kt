package com.bunty.clipsync

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

@Composable
fun SettingsPermissionsCard(
    permissions: List<PermissionStatusItem>,
    missingCount: Int,
    onFixClick: (SettingsPermissionType) -> Unit,
    modifier: Modifier = Modifier
) {
    SettingsGlassCard(
        modifier = modifier,
        backgroundColor = SettingsColors.CardGlass60,
        shape = RoundedCornerShape(SettingsDimens.PermissionCardRadius)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SettingsIconTile(
                    rawResId = R.raw.settings_shield_toggle,
                    contentDescription = null,
                    tileSize = 44.dp,
                    iconSize = 32.dp,
                    tileColor = Color(0xFFEDF2FF),
                    cornerRadius = 14.dp
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = "Fix Permissions",
                    fontFamily = SettingsRobotoFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 22.sp,
                    letterSpacing = (-0.03).em,
                    color = SettingsColors.BodyBlack,
                    modifier = Modifier.weight(1f)
                )

                // Badge always reflects actual OS state — never decrements optimistically.
                AnimatedContent(
                    targetState = missingCount,
                    transitionSpec = {
                        (fadeIn(tween(180)) + scaleIn(initialScale = 0.88f, animationSpec = ClipSyncMotion.expressiveSpring()))
                            .togetherWith(fadeOut(tween(120)))
                    },
                    label = "permissions_missing_badge"
                ) { count ->
                    if (count > 0) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(SettingsColors.CardGlass60)
                                .border(1.dp, SettingsColors.ErrorRedBorder, RoundedCornerShape(50))
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(SettingsColors.ErrorRed)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "$count left",
                                fontFamily = SettingsRobotoFontFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 13.sp,
                                color = SettingsColors.ErrorRed
                            )
                        }
                    } else {
                        Text(
                            text = "All set",
                            fontFamily = SettingsRobotoFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            color = StatusSuccess
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                permissions.forEach { item ->
                    PermissionRowCard(
                        item = item,
                        onFixClick = { onFixClick(item.type) }
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionRowCard(
    item: PermissionStatusItem,
    onFixClick: () -> Unit
) {
    val iconRes = when (item.type) {
        SettingsPermissionType.DISPLAY_OVER_APPS -> R.raw.settings_display_over_apps
        SettingsPermissionType.ACCESSIBILITY -> R.raw.settings_accessibility
        SettingsPermissionType.NOTIFICATIONS -> R.raw.settings_notifications
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(58.dp)
            .clip(RoundedCornerShape(SettingsDimens.PermissionRowRadius))
            .background(SettingsColors.PermissionRowBg)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SettingsIconTile(
            rawResId = iconRes,
            contentDescription = null,
            tileSize = 40.dp,
            iconSize = 22.dp,
            tileColor = SettingsColors.PermissionIconTileBg,
            cornerRadius = SettingsDimens.PermissionIconTileRadius
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = item.title,
            fontFamily = SettingsRobotoFontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 18.sp,
            letterSpacing = (-0.03).em,
            color = SettingsColors.BodyBlack,
            modifier = Modifier.weight(1f)
        )

        AnimatedContent(
            targetState = item.isGranted,
            transitionSpec = {
                (fadeIn(tween(180)) + scaleIn(initialScale = 0.80f, animationSpec = ClipSyncMotion.expressiveSpring()))
                    .togetherWith(fadeOut(tween(120)))
            },
            label = "permission_row_status"
        ) { granted ->
            if (granted) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = "${item.title} granted",
                    tint = StatusSuccess,
                    modifier = Modifier.size(26.dp)
                )
            } else {
                Box(
                    modifier = Modifier
                        .tactileClickable(
                            pressedScale = 0.93f,
                            haptic = HapticKind.VIRTUAL_KEY,
                            onClick = onFixClick
                        )
                        .clip(RoundedCornerShape(10.dp))
                        .background(SettingsColors.PrimaryBlue)
                        .semantics {
                            role = Role.Button
                            contentDescription = "Fix ${item.title} permission"
                        }
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Fix",
                        fontFamily = SettingsRobotoFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 16.sp,
                        color = Color.White
                    )
                }
            }
        }
    }
}
