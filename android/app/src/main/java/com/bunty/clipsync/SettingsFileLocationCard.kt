package com.bunty.clipsync

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.outlined.DriveFileMove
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

@Composable
fun SettingsFileLocationCard(
    folderName: String,
    isDefault: Boolean,
    folderWarning: String? = null,
    onChangeFolderClick: () -> Unit,
    onResetToDefaultClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    SettingsGlassCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp)
        ) {
            Text(
                text = "Received File Location",
                fontFamily = SettingsRobotoFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 20.sp,
                letterSpacing = (-0.03).em,
                color = SettingsColors.BodyBlack
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Choose where incoming files are saved",
                fontFamily = SettingsRobotoFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 15.sp,
                color = SettingsColors.SubtitleDark
            )

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .clip(RoundedCornerShape(50))
                    .background(SettingsColors.CardGlass80)
                    .padding(start = 6.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SettingsIconTile(
                    rawResId = R.raw.settings_folder_check,
                    contentDescription = null,
                    tileSize = 44.dp,
                    iconSize = 26.dp,
                    cornerRadius = 22.dp
                )

                Spacer(modifier = Modifier.width(8.dp))

                // Vertical divider matching Figma node 464:499.
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(30.dp)
                        .background(SettingsColors.DividerGray.copy(alpha = 0.6f))
                )

                Spacer(modifier = Modifier.width(10.dp))

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .then(
                            if (!isDefault) Modifier.tactileClickable(
                                pressedScale = 0.96f,
                                haptic = HapticKind.UI,
                                onClick = onResetToDefaultClick
                            )
                            else Modifier
                        )
                ) {
                    ClipSyncCrossfadeText(
                        text = folderName,
                        fontFamily = SettingsRobotoFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 17.sp,
                        color = SettingsColors.BodyBlack,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        verticalOffsetDp = 2f
                    )
                    AnimatedContent(
                        targetState = isDefault,
                        transitionSpec = { fadeIn(tween(150)).togetherWith(fadeOut(tween(120))) },
                        label = "folder_default_badge"
                    ) { defaultFolder ->
                        if (defaultFolder) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(SettingsColors.IconTileTint)
                                    .padding(horizontal = 8.dp, vertical = 1.dp)
                            ) {
                                Text(
                                    text = "DEFAULT",
                                    fontFamily = SettingsRobotoFontFamily,
                                    fontWeight = FontWeight.Normal,
                                    fontSize = 10.sp,
                                    color = SettingsColors.IconBlue
                                )
                            }
                        } else {
                            Text(
                                text = "Tap to reset to Downloads",
                                fontFamily = SettingsRobotoFontFamily,
                                fontSize = 10.sp,
                                color = SettingsColors.MutedText,
                                maxLines = 1
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                Row(
                    modifier = Modifier
                        .height(42.dp)
                        .tactileClickable(
                            pressedScale = 0.95f,
                            haptic = HapticKind.VIRTUAL_KEY,
                            onClick = onChangeFolderClick
                        )
                        .clip(CircleShape)
                        .background(SettingsColors.PrimaryBlue)
                        .semantics {
                            role = Role.Button
                            contentDescription = "Change received file folder"
                        }
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Missing SVG export (Figma 464:504) -> Material equivalent.
                    Icon(
                        imageVector = Icons.Outlined.DriveFileMove,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Change Folder",
                        fontFamily = SettingsRobotoFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp,
                        color = Color.White,
                        maxLines = 1
                    )
                }
            }
            AnimatedVisibility(
                visible = !folderWarning.isNullOrBlank(),
                enter = fadeIn(tween(180)) + expandVertically(ClipSyncMotion.smoothSpring()),
                exit = fadeOut(tween(140)) + shrinkVertically(tween(140))
            ) {
                Column {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = folderWarning.orEmpty(),
                        fontFamily = SettingsRobotoFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 11.sp,
                        color = SettingsColors.ErrorRed,
                        modifier = Modifier.padding(horizontal = 6.dp)
                    )
                }
            }
        }
    }
}
