package com.bunty.clipsync

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
fun SettingsQuotaCard(
    quota: CloudQuotaUiState,
    fullOfflineMode: Boolean,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Re-compute remaining time every 30s against the server's UTC reset timestamp.
    // Using wall-clock subtraction prevents countdown drift if the app pauses/sleeps.
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var triggeredResetForEpoch by remember { mutableLongStateOf(-1L) }
    LaunchedEffect(quota.resetAtEpochMs, fullOfflineMode) {
        nowMs = System.currentTimeMillis()
        while (true) {
            val resetAt = quota.resetAtEpochMs
            if (!fullOfflineMode && resetAt != null && nowMs >= resetAt && triggeredResetForEpoch != resetAt) {
                triggeredResetForEpoch = resetAt
                onRetry()
            }
            delay(30_000L)
            nowMs = System.currentTimeMillis()
        }
    }

    // Smoothly animate bar width changes after a transfer finishes or quota refreshes.
    val animatedProgress by animateFloatAsState(
        targetValue = if (fullOfflineMode) 0f else quota.usedFraction,
        animationSpec = tween(durationMillis = 350),
        label = "quota_progress"
    )

    val usagePillText = remember(quota.totalCommittedBytes, quota.dailyLimitBytes, fullOfflineMode) {
        when {
            fullOfflineMode -> "Offline"
            quota.isLoading && quota.totalCommittedBytes == 0L -> "…"
            else -> "${formatGbShort(quota.totalCommittedBytes)}/${formatGbLimit(quota.dailyLimitBytes)}"
        }
    }

    val footerText = remember(quota, nowMs, fullOfflineMode) {
        when {
            fullOfflineMode -> "Local Wi-Fi transfers are unlimited"
            quota.errorMessage != null -> "${quota.errorMessage} · Tap to retry"
            quota.resetAtEpochMs != null -> formatResetCountdown(quota.resetAtEpochMs, nowMs)
            else -> "Resets daily at 00:00 UTC"
        }
    }

    val cardAlpha by animateFloatAsState(
        targetValue = if (fullOfflineMode) 0.72f else 1f,
        animationSpec = tween(220),
        label = "quota_card_alpha"
    )
    val footerColor by animateColorAsState(
        targetValue = if (quota.errorMessage != null && !fullOfflineMode) {
            SettingsColors.ErrorRed
        } else {
            SettingsColors.MutedText
        },
        animationSpec = tween(180),
        label = "quota_footer_color"
    )

    SettingsGlassCard(
        modifier = modifier
            .alpha(cardAlpha)
            .semantics {
                contentDescription = if (fullOfflineMode) {
                    "Cloud Daily Quota. Full Offline Mode active. Local transfers are unlimited."
                } else {
                    "Cloud Daily Quota. $usagePillText used. $footerText"
                }
            }
            .then(
                if (quota.errorMessage != null && !fullOfflineMode) {
                    Modifier.tactileClickable(
                        pressedScale = 0.98f,
                        haptic = HapticKind.UI,
                        onClick = onRetry
                    )
                } else {
                    Modifier
                }
            ),
        backgroundColor = SettingsColors.CardGlass80,
        shape = RoundedCornerShape(SettingsDimens.QuotaCardRadius)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Cloud Daily Quota",
                    fontFamily = SettingsRobotoFontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 20.sp,
                    letterSpacing = (-0.03).em,
                    color = SettingsColors.BodyBlack
                )

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(SettingsColors.QuotaPillBg)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    ClipSyncCrossfadeText(
                        text = usagePillText,
                        fontFamily = SettingsRobotoFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 14.sp,
                        letterSpacing = (-0.03).em,
                        color = SettingsColors.QuotaPillText,
                        verticalOffsetDp = 2f
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Strictly horizontal progress bar with full-track gradient masked to used fraction (matches macOS).
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(50))
                    .background(SettingsColors.QuotaTrack)
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val progress = animatedProgress.coerceIn(0f, 1f)
                    if (progress > 0.005f) {
                        val minPillPx = 12.dp.toPx()
                        val fillWidth = (size.width * progress)
                            .coerceAtLeast(minPillPx)
                            .coerceAtMost(size.width)
                        val radius = size.height / 2f
                        drawRoundRect(
                            brush = Brush.horizontalGradient(
                                0.0f to Color(0xFF34C759),
                                0.35f to Color(0xFF34C759),
                                0.55f to Color(0xFFFFCC00),
                                0.75f to Color(0xFFFF9500),
                                1.0f to Color(0xFFFF3B30),
                                startX = 0f,
                                endX = size.width
                            ),
                            size = Size(fillWidth, size.height),
                            cornerRadius = CornerRadius(radius, radius)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            ClipSyncCrossfadeText(
                text = footerText,
                fontFamily = SettingsRobotoFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 14.sp,
                letterSpacing = (-0.03).em,
                color = footerColor,
                maxLines = 2,
                verticalOffsetDp = 2f
            )
        }
    }
}

private fun formatGbShort(bytes: Long): String {
    val gib = bytes.toDouble() / 1_073_741_824.0
    return if (gib >= 0.1) String.format(Locale.US, "%.1f", gib)
    else {
        val mb = bytes.toDouble() / 1_048_576.0
        String.format(Locale.US, "%.0fMB", mb)
    }
}

private fun formatGbLimit(bytes: Long): String {
    val gib = bytes.toDouble() / 1_073_741_824.0
    return if (gib % 1.0 == 0.0) "${gib.toInt()}GB"
    else String.format(Locale.US, "%.1fGB", gib)
}

private fun formatResetCountdown(resetAtEpochMs: Long, nowMs: Long): String {
    val remainingMs = resetAtEpochMs - nowMs
    // Never show negative values if the clock just crossed UTC midnight before the next fetch.
    if (remainingMs <= 0L) return "Resetting now…"
    val totalMinutes = remainingMs / 60_000L
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return when {
        hours > 0L -> "Resets in ${hours}hr ${minutes}m"
        minutes > 0L -> "Resets in ${minutes}m"
        else -> "Resets in < 1m"
    }
}
