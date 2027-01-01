package com.bunty.clipsync

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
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
fun SettingsClearHistoryCard(
    historyCount: Int,
    isClearing: Boolean,
    onConfirmClear: () -> Unit,
    modifier: Modifier = Modifier
) {
    var showConfirmDialog by rememberSaveable { mutableStateOf(false) }
    val canClear = historyCount > 0 && !isClearing
    val buttonAlpha by animateFloatAsState(
        targetValue = if (canClear) 1f else 0.45f,
        animationSpec = tween(180),
        label = "clear_history_alpha"
    )

    if (showConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmDialog = false },
            title = { Text("Clear Clipboard History?") },
            text = {
                Text(
                    "This removes all $historyCount saved ClipSync history items from this device. " +
                        "Your current Android system clipboard and Mac history are NOT affected."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showConfirmDialog = false
                        onConfirmClear()
                    }
                ) {
                    Text("Clear", color = SettingsColors.DestructiveText, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    SettingsGlassCard(
        modifier = modifier,
        shape = RoundedCornerShape(percent = 50)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 82.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SettingsIconTile(
                rawResId = R.raw.settings_assignment,
                contentDescription = null,
                tileSize = 60.dp,
                iconSize = 32.dp,
                cornerRadius = 30.dp
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Clear Clipboard History",
                    fontFamily = SettingsRobotoFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 18.sp,
                    color = SettingsColors.BodyBlack
                )
                ClipSyncCrossfadeText(
                    text = if (historyCount == 0) {
                        "No saved clipboard history on this device"
                    } else {
                        "Remove all the saved Clipboard History from this device"
                    },
                    fontFamily = SettingsRobotoFontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp,
                    letterSpacing = (-0.03).em,
                    color = SettingsColors.SubtitleDark,
                    maxLines = 2,
                    verticalOffsetDp = 2f
                )
            }
            Spacer(modifier = Modifier.width(10.dp))

            Box(
                modifier = Modifier
                    .size(60.dp)
                    .alpha(buttonAlpha)
                    .tactileClickable(
                        enabled = canClear,
                        pressedScale = 0.91f,
                        haptic = HapticKind.REJECT,
                        onClick = { showConfirmDialog = true }
                    )
                    .shadow(10.dp, CircleShape, spotColor = Color.Black.copy(alpha = 0.28f))
                    .clip(CircleShape)
                    .background(SettingsColors.DestructiveRed)
                    .drawWithContent {
                        drawContent()
                        // Subtle inner depth matching Figma inset 0 0 11.9px #00000069
                        drawCircle(
                            brush = Brush.radialGradient(
                                0.62f to Color.Transparent,
                                1.0f to Color.Black.copy(alpha = 0.20f),
                                center = Offset(size.width / 2f, size.height / 2f),
                                radius = size.minDimension / 2f
                            )
                        )
                    }
                    .semantics {
                        role = Role.Button
                        contentDescription = if (historyCount == 0) {
                            "Clipboard history is empty"
                        } else {
                            "Clear $historyCount clipboard history items"
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                AnimatedContent(
                    targetState = isClearing,
                    transitionSpec = { fadeIn(tween(150)).togetherWith(fadeOut(tween(120))) },
                    label = "clear_history_icon"
                ) { clearing ->
                    if (clearing) {
                        CircularProgressIndicator(
                            color = Color.White,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(24.dp)
                        )
                    } else {
                        // Missing SVG export (Figma 475:553) -> Material equivalent.
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
            }
        }
    }
}
