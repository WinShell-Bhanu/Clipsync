package com.bunty.clipsync

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun SettingsUpdateCard(
    installedVersion: String,
    updateState: UpdateCheckUiState,
    onCheckUpdatesClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isChecking = updateState is UpdateCheckUiState.Checking
    val subtitleText = when (updateState) {
        is UpdateCheckUiState.Idle -> "Get the latest features, improvements and bug fixes."
        is UpdateCheckUiState.Checking -> "Checking GitHub releases…"
        is UpdateCheckUiState.UpToDate -> "You are on the latest version."
        is UpdateCheckUiState.Available -> "Version v${updateState.release.version} is available!"
        is UpdateCheckUiState.Error -> updateState.message
    }
    val buttonText = when (updateState) {
        is UpdateCheckUiState.Checking -> "Checking…"
        is UpdateCheckUiState.Available -> "View Update"
        is UpdateCheckUiState.Error -> "Retry Check"
        else -> "Check for Updates"
    }

    SettingsGlassCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp)
        ) {
            Row(verticalAlignment = Alignment.Top) {
                SettingsIconTile(
                    rawResId = R.raw.settings_update,
                    contentDescription = null,
                    tileSize = 60.dp,
                    iconSize = 34.dp
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Check for Updates",
                        fontFamily = SettingsRobotoFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 18.sp,
                        color = SettingsColors.BodyBlack
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    val subtitleColor by animateColorAsState(
                        targetValue = when (updateState) {
                            is UpdateCheckUiState.Error -> SettingsColors.ErrorRed
                            is UpdateCheckUiState.Available -> SettingsColors.PrimaryBlue
                            else -> SettingsColors.SubtitleDark
                        },
                        animationSpec = tween(180),
                        label = "update_subtitle_color"
                    )
                    ClipSyncCrossfadeText(
                        text = subtitleText,
                        fontFamily = SettingsRobotoFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp,
                        color = subtitleColor,
                        maxLines = 2,
                        verticalOffsetDp = 2f
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(SettingsColors.CardGlass60)
                        .border(1.dp, Color.White, RoundedCornerShape(50))
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(color = SettingsColors.VersionLabel)) { append("Current: ") }
                            withStyle(SpanStyle(color = SettingsColors.BodyBlack, fontWeight = FontWeight.SemiBold)) {
                                append("v${installedVersion.removePrefix("v")}")
                            }
                        },
                        fontFamily = SettingsRobotoFontFamily,
                        fontSize = 13.sp,
                        maxLines = 1
                    )
                }

                Spacer(modifier = Modifier.width(10.dp))

                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(26.dp)
                        .background(SettingsColors.DividerGray.copy(alpha = 0.6f))
                )

                Spacer(modifier = Modifier.width(10.dp))

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .tactileClickable(
                            enabled = !isChecking,
                            pressedScale = 0.95f,
                            haptic = HapticKind.VIRTUAL_KEY,
                            onClick = onCheckUpdatesClick
                        )
                        .clip(CircleShape)
                        .background(SettingsColors.PrimaryBlue)
                        .semantics {
                            role = Role.Button
                            contentDescription = buttonText
                        }
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AnimatedContent(
                        targetState = isChecking,
                        transitionSpec = { fadeIn(tween(150)).togetherWith(fadeOut(tween(120))) },
                        label = "update_btn_icon"
                    ) { checking ->
                        if (checking) {
                            CircularProgressIndicator(
                                color = Color.White,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(16.dp)
                            )
                        } else {
                            // Missing SVG export (Figma 495:601) -> Material equivalent.
                            Icon(
                                imageVector = Icons.Rounded.Sync,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    ClipSyncCrossfadeText(
                        text = buttonText,
                        fontFamily = SettingsRobotoFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp,
                        color = Color.White,
                        maxLines = 1,
                        verticalOffsetDp = 2f
                    )
                }
            }
        }
    }
}
