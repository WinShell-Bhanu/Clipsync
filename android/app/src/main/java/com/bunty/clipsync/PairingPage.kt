package com.bunty.clipsync

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.em
import coil.compose.AsyncImage
import coil.decode.SvgDecoder
import coil.request.ImageRequest
import com.airbnb.lottie.compose.*
import kotlin.math.min

private const val DesignWidth = 412f
private const val DesignHeight = 915f

@Composable
fun PairingPage(
    onConnected: () -> Unit = {},
    onCancel: () -> Unit = {}
) {
    ClipSyncTheme {
        Box(
            modifier = Modifier.fillMaxSize()
        ) {
            PairingPageContent(
                onConnected = onConnected,
                onCancel = onCancel,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Suppress("UnusedBoxWithConstraintsScope")
@Composable
private fun PairingPageContent(
    onConnected: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    // Collect scanning state
    val scanState by BLEScanner.state.collectAsState()
    
    // Start scanning immediately when this page opens, clearing any stale session state.
    LaunchedEffect(Unit) {
        BLEConnector.reset()
        BLEScanner.reset()
        BLEScanner.startScan(context.applicationContext)
    }

    // Ensure BLE scanning stops when leaving PairingPage via system Back or navigation.
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            BLEScanner.stopScan()
        }
    }

    // Collect GATT connection state
    val connectionState by BLEConnector.state.collectAsState()
    var hasNavigated by rememberSaveable { mutableStateOf(false) }

    // Navigate to local network verification once ECDH + SAS + persistence finishes
    LaunchedEffect(connectionState) {
        if (connectionState is BLEConnector.ConnectionState.Paired && !hasNavigated) {
            hasNavigated = true
            val paired = connectionState as BLEConnector.ConnectionState.Paired
            android.util.Log.i(
                "PairingPage",
                BlePairingLog.format(
                    event = "PAIRING_NAVIGATION_TRIGGERED",
                    sid = paired.pairingId,
                    state = "Paired(${paired.syncMode})",
                    ok = true,
                    error = "destination=connection"
                )
            )
            onConnected()
        }
    }

    val isConnecting = connectionState is BLEConnector.ConnectionState.Connecting
    val awaitingConfirmation = connectionState as? BLEConnector.ConnectionState.AwaitingConfirmation
    val isFinalizing = connectionState is BLEConnector.ConnectionState.Finalizing
    val errorMessage = (connectionState as? BLEConnector.ConnectionState.Failed)?.reason
    BoxWithConstraints(modifier = modifier) {
        val scale = min(
            maxWidth.value / DesignWidth,
            maxHeight.value / DesignHeight
        )

        fun dp(value: Float): Dp = (value * scale).dp
        fun sp(value: Float) = (value * scale).sp

        Box(
            modifier = Modifier
                .width(dp(DesignWidth))
                .height(dp(DesignHeight))
                .align(Alignment.TopCenter)
        ) {
            // Top Focal Point
            val hsLottieComposition by rememberLottieComposition(LottieCompositionSpec.Asset("hotspot.lottie"))
            val hsLottieProgress by animateLottieCompositionAsState(
                composition = hsLottieComposition,
                iterations = LottieConstants.IterateForever // Loop infinitely
            )

            Box(
                modifier = Modifier
                    .offset(x = dp((DesignWidth - 130f) / 2f), y = dp(168.5f))
                    .size(dp(130f))
                    .shadow(
                        elevation = dp(2f),
                        shape = CircleShape,
                        ambientColor = Color.Black.copy(alpha = 0.05f),
                        spotColor = Color.Black.copy(alpha = 0.05f)
                    )
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.4f))
                    .border(dp(1f), Color.White.copy(alpha = 0.2f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                LottieAnimation(
                    composition = hsLottieComposition,
                    progress = { hsLottieProgress },
                    modifier = Modifier.size(dp(96f))
                )
            }

            // Middle Title
            Text(
                text = "Finding your Mac...",
                fontSize = sp(42f),
                fontFamily = RobotoFontFamily,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                letterSpacing = sp(-1.26f),
                style = androidx.compose.ui.text.TextStyle(
                    shadow = androidx.compose.ui.graphics.Shadow(
                        color = Color.Black.copy(alpha = 0.27f),
                        offset = Offset(0f, 4f),
                        blurRadius = 42.3f
                    )
                ),
                modifier = Modifier.offset(x = dp(52f), y = dp(310f))
            )

            // Middle Subtitle
            Text(
                text = "Almost there. Keep your devices close.",
                fontSize = sp(16f),
                fontFamily = RobotoFontFamily,
                fontWeight = FontWeight.Medium,
                color = Color(0xFF37373B),
                letterSpacing = sp(-0.48f),
                modifier = Modifier.offset(x = dp(74f), y = dp(369f))
            )

            // Cancel Button
            Box(
                modifier = Modifier
                    .offset(x = dp((DesignWidth - 88f) / 2f), y = dp(408f))
                    .size(width = dp(88f), height = dp(32f))
                    .shadow(
                        elevation = dp(10f),
                        shape = RoundedCornerShape(dp(24f)),
                        ambientColor = Color.Black.copy(alpha = 0.06f),
                        spotColor = Color.Black.copy(alpha = 0.06f)
                    )
                    .clip(RoundedCornerShape(dp(24f)))
                    .background(Color.White.copy(alpha = 0.45f))
                    .border(dp(1f), Color.White.copy(alpha = 0.37f), RoundedCornerShape(dp(24f)))
                    .tactileClickable(
                        pressedScale = 0.93f,
                        haptic = HapticKind.UI,
                        onClick = {
                            BLEConnector.cancelPairing()
                            BLEScanner.reset()
                            onCancel()
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "CANCEL",
                    fontSize = sp(16f),
                    fontFamily = RobotoFontFamily,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFB91010),
                    letterSpacing = sp(0.6f),
                    textAlign = TextAlign.Center
                )
            }

            // Bottom Device Card
            if (scanState !is BLEScanner.ScanState.Found) {
                Box(
                    modifier = Modifier
                        .offset(x = dp(52f), y = dp(561f))
                        .size(width = dp(308f), height = dp(216f))
                        .shadow(
                            elevation = dp(25f),
                            shape = RoundedCornerShape(dp(32f)),
                            ambientColor = Color.Black.copy(alpha = 0.13f),
                            spotColor = Color.Black.copy(alpha = 0.13f)
                        )
                        .clip(RoundedCornerShape(dp(32f)))
                        .background(
                            brush = Brush.linearGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = 0.8f),
                                    Color.White.copy(alpha = 0.6f)
                                )
                            )
                        )
                        .border(
                            width = dp(2f),
                            color = Color(0x776978FF),
                            shape = RoundedCornerShape(dp(32f))
                        )
                ) {
                    // Scanning state inside the card
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(dp(36f)),
                            color = Color(0xFF546CD9),
                            strokeWidth = dp(3f),
                            strokeCap = androidx.compose.ui.graphics.StrokeCap.Round
                        )
                        Spacer(modifier = Modifier.height(dp(16f)))
                        Text(
                            text = if (scanState is BLEScanner.ScanState.Failed) {
                                (scanState as BLEScanner.ScanState.Failed).reason
                            } else "Looking for Mac...",
                            fontSize = sp(15f),
                            fontFamily = RobotoFontFamily,
                            fontWeight = FontWeight.Medium,
                            color = if (scanState is BLEScanner.ScanState.Failed) Color(0xFFB91010) else Color(0xFF546CD9)
                        )
                    }
                }
            } else {
                val foundDevices = (scanState as BLEScanner.ScanState.Found).devices
                
                androidx.compose.foundation.lazy.LazyRow(
                    modifier = Modifier
                        .offset(y = dp(561f))
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = dp(52f)),
                    horizontalArrangement = Arrangement.spacedBy(dp(16f))
                ) {
                    items(foundDevices.size) { index ->
                        val foundDevice = foundDevices[index]
                        Box(
                            modifier = Modifier
                                .size(width = dp(308f), height = dp(216f))
                                .shadow(
                                    elevation = dp(25f),
                                    shape = RoundedCornerShape(dp(32f)),
                                    ambientColor = Color.Black.copy(alpha = 0.13f),
                                    spotColor = Color.Black.copy(alpha = 0.13f)
                                )
                                .clip(RoundedCornerShape(dp(32f)))
                                .background(
                                    brush = Brush.linearGradient(
                                        colors = listOf(
                                            Color.White.copy(alpha = 0.8f),
                                            Color.White.copy(alpha = 0.6f)
                                        )
                                    )
                                )
                                .border(
                                    width = dp(2f),
                                    color = Color(0x776978FF),
                                    shape = RoundedCornerShape(dp(32f))
                                )
                        ) {
                            // Mac Icon Container
                            Box(
                                modifier = Modifier
                                    .offset(x = dp(24f), y = dp(16f))
                                    .size(dp(56f))
                                    .background(Color(0xFFCFD5F8), RoundedCornerShape(dp(12f))),
                                contentAlignment = Alignment.Center
                            ) {
                                PairingSvgAsset(
                                    rawResId = R.raw.macicon,
                                    contentDescription = "Mac Icon",
                                    modifier = Modifier.size(dp(40f))
                                )
                            }
        
                            // Device Info
                            Text(
                                text = foundDevice.name,
                                fontSize = sp(18f),
                                fontFamily = RobotoFontFamily,
                                fontWeight = FontWeight.Medium,
                                color = Color.Black,
                                letterSpacing = sp(-0.54f),
                                modifier = Modifier.offset(x = dp(24f), y = dp(81f))
                            )
                            Text(
                                text = "Nearby",
                                fontSize = sp(16f),
                                fontFamily = RobotoFontFamily,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xFF889AE6),
                                letterSpacing = sp(-0.48f),
                                modifier = Modifier.offset(x = dp(24f), y = dp(102f))
                            )
        
                            // Signal Indicator Bars
                            Box(modifier = Modifier.offset(x = dp(244f), y = dp(16f))) {
                                // Left (Shortest)
                                Box(
                                    modifier = Modifier
                                        .offset(x = dp(0f), y = dp(24f))
                                        .size(width = dp(12f), height = dp(20f))
                                        .background(Color(0xFF2F4FCF), RoundedCornerShape(dp(32f)))
                                )
                                // Middle
                                Box(
                                    modifier = Modifier
                                        .offset(x = dp(16f), y = dp(12f))
                                        .size(width = dp(12f), height = dp(32f))
                                        .background(Color(0xFF2F4FCF), RoundedCornerShape(dp(32f)))
                                )
                                // Right (Tallest)
                                Box(
                                    modifier = Modifier
                                        .offset(x = dp(32f), y = dp(0f))
                                        .size(width = dp(12f), height = dp(44f))
                                        .background(Color(0xFF2F4FCF), RoundedCornerShape(dp(32f)))
                                )
                            }
        
                            // Connect Button
                            val connectBtnColor by androidx.compose.animation.animateColorAsState(
                                targetValue = if (isConnecting) Color(0xFF8A9BE8) else Color(0xFF546CD9),
                                animationSpec = androidx.compose.animation.core.tween(180),
                                label = "connect_btn_color"
                            )
                            Box(
                                modifier = Modifier
                                    .offset(x = dp(40f), y = dp(143f))
                                    .size(width = dp(226f), height = dp(46f))
                                    .tactileClickable(
                                        enabled = !isConnecting,
                                        pressedScale = 0.96f,
                                        haptic = HapticKind.VIRTUAL_KEY,
                                        onClick = {
                                            BLEConnector.reset()
                                            BLEScanner.stopScan()
                                            BLEConnector.connect(context, foundDevice.address)
                                        }
                                    )
                                    .background(
                                        color = connectBtnColor,
                                        shape = RoundedCornerShape(dp(14f))
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                            if (isConnecting) {
                                // Spinner while connecting / reading GATT
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(dp(10f))
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(dp(20f)),
                                        color = Color.White,
                                        strokeWidth = dp(2f),
                                        strokeCap = StrokeCap.Round
                                    )
                                    Text(
                                        text = "Connecting...",
                                        fontSize = sp(15f),
                                        fontFamily = RobotoFontFamily,
                                        fontWeight = FontWeight.Medium,
                                        color = Color.White,
                                        letterSpacing = sp(-0.45f)
                                    )
                                }
                            } else {
                                Text(
                                    text = "CONNECT",
                                    fontSize = sp(16f),
                                    fontFamily = RobotoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    letterSpacing = sp(-0.48f)
                                )
                            }
                        }
                        }
                    }
                }
            }
        }

        // ── 6-Digit SAS Confirmation / Finalizing / Error Overlay ───────────────
        if (awaitingConfirmation != null || isFinalizing || errorMessage != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.28f))
                    .clickable(enabled = false) {},
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier
                        .padding(horizontal = dp(24f))
                        .fillMaxWidth()
                        .shadow(
                            elevation = dp(24f),
                            shape = RoundedCornerShape(dp(28f)),
                            ambientColor = Color.Black.copy(alpha = 0.2f),
                            spotColor = Color.Black.copy(alpha = 0.2f)
                        )
                        .clip(RoundedCornerShape(dp(28f)))
                        .background(Color.White.copy(alpha = 0.92f))
                        .border(dp(1.5f), Color.White, RoundedCornerShape(dp(28f)))
                        .padding(horizontal = dp(24f), vertical = dp(28f)),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (isFinalizing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(dp(36f)),
                            color = Color(0xFF546CD9),
                            strokeWidth = dp(3f),
                            strokeCap = StrokeCap.Round
                        )
                        Spacer(modifier = Modifier.height(dp(16f)))
                        Text(
                            text = "Finishing pairing…",
                            fontSize = sp(18f),
                            fontFamily = RobotoFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF1A2540)
                        )
                    } else if (errorMessage != null) {
                        Text(
                            text = "Pairing Failed",
                            fontSize = sp(24f),
                            fontFamily = RobotoFontFamily,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFB91010)
                        )
                        Spacer(modifier = Modifier.height(dp(10f)))
                        Text(
                            text = errorMessage,
                            fontSize = sp(14f),
                            fontFamily = RobotoFontFamily,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xFF374151),
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(dp(22f)))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(dp(12f))
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(dp(46f))
                                    .tactileClickable(
                                        pressedScale = 0.95f,
                                        haptic = HapticKind.UI,
                                        onClick = {
                                            BLEConnector.reset()
                                            BLEScanner.reset()
                                            onCancel()
                                        }
                                    )
                                    .clip(RoundedCornerShape(dp(14f)))
                                    .background(Color(0xFFF3F4F6)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "CANCEL",
                                    fontSize = sp(14f),
                                    fontFamily = RobotoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFFB91010)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1.3f)
                                    .height(dp(46f))
                                    .tactileClickable(
                                        pressedScale = 0.95f,
                                        haptic = HapticKind.VIRTUAL_KEY,
                                        onClick = {
                                            BLEConnector.reset()
                                            BLEScanner.reset()
                                            BLEScanner.startScan(context)
                                        }
                                    )
                                    .clip(RoundedCornerShape(dp(14f)))
                                    .background(Color(0xFF546CD9)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "TRY AGAIN",
                                    fontSize = sp(14f),
                                    fontFamily = RobotoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White
                                )
                            }
                        }
                    } else if (awaitingConfirmation != null) {
                        Text(
                            text = "Confirm Pairing Code",
                            fontSize = sp(24f),
                            fontFamily = RobotoFontFamily,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF1A2540),
                            letterSpacing = sp(-0.5f)
                        )
                        Spacer(modifier = Modifier.height(dp(6f)))
                        Text(
                            text = "Check that this code matches ${awaitingConfirmation.macName}",
                            fontSize = sp(14f),
                            fontFamily = RobotoFontFamily,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xFF4A5568),
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(dp(20f)))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(dp(20f)))
                                .background(Color(0xFFE8EDFF))
                                .border(dp(1f), Color(0xFFC7D2FE), RoundedCornerShape(dp(20f)))
                                .padding(horizontal = dp(28f), vertical = dp(16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = awaitingConfirmation.sasCode,
                                fontSize = sp(34f),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF1F3899),
                                letterSpacing = sp(4f)
                            )
                        }

                        if (awaitingConfirmation.modeMismatch) {
                            Spacer(modifier = Modifier.height(dp(14f)))
                            Text(
                                text = "Confirming will switch to ${awaitingConfirmation.macSyncMode} mode to match your Mac.",
                                fontSize = sp(12f),
                                fontFamily = RobotoFontFamily,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xFF8A5300),
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(dp(12f)))
                                    .background(Color(0xFFFFF4D6))
                                    .padding(horizontal = dp(12f), vertical = dp(8f))
                            )
                        }

                        if (awaitingConfirmation.localConfirmed && !awaitingConfirmation.remoteConfirmed) {
                            Spacer(modifier = Modifier.height(dp(14f)))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(dp(8f))
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(dp(16f)),
                                    color = Color(0xFF546CD9),
                                    strokeWidth = dp(2f),
                                    strokeCap = StrokeCap.Round
                                )
                                Text(
                                    text = "Waiting for Mac to confirm…",
                                    fontSize = sp(13f),
                                    fontFamily = RobotoFontFamily,
                                    fontWeight = FontWeight.Medium,
                                    color = Color(0xFF546CD9)
                                )
                            }
                        } else if (awaitingConfirmation.remoteConfirmed && !awaitingConfirmation.localConfirmed) {
                            Spacer(modifier = Modifier.height(dp(14f)))
                            Text(
                                text = "Mac confirmed — tap Confirm & Pair to finish.",
                                fontSize = sp(13f),
                                fontFamily = RobotoFontFamily,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF166534)
                            )
                        }

                        Spacer(modifier = Modifier.height(dp(22f)))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(dp(12f))
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(dp(46f))
                                    .tactileClickable(
                                        pressedScale = 0.95f,
                                        haptic = HapticKind.UI,
                                        onClick = { BLEConnector.cancelPairing() }
                                    )
                                    .clip(RoundedCornerShape(dp(14f)))
                                    .background(Color(0xFFF3F4F6)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "CANCEL",
                                    fontSize = sp(14f),
                                    fontFamily = RobotoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFFB91010)
                                )
                            }
                            val confirmColor by androidx.compose.animation.animateColorAsState(
                                targetValue = if (awaitingConfirmation.localConfirmed) Color(0xFF8A9BE8) else Color(0xFF546CD9),
                                animationSpec = androidx.compose.animation.core.tween(180),
                                label = "confirm_pair_color"
                            )
                            Box(
                                modifier = Modifier
                                    .weight(1.3f)
                                    .height(dp(46f))
                                    .tactileClickable(
                                        enabled = !awaitingConfirmation.localConfirmed,
                                        pressedScale = 0.95f,
                                        haptic = HapticKind.CONFIRM,
                                        onClick = { BLEConnector.confirmPairing() }
                                    )
                                    .clip(RoundedCornerShape(dp(14f)))
                                    .background(confirmColor),
                                contentAlignment = Alignment.Center
                            ) {
                                ClipSyncCrossfadeText(
                                    text = if (awaitingConfirmation.localConfirmed) "CONFIRMED" else "CONFIRM & PAIR",
                                    fontSize = sp(14f),
                                    fontFamily = RobotoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    verticalOffsetDp = 2f
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PairingSvgAsset(
    rawResId: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
    colorFilter: ColorFilter? = null
) {
    val context = LocalContext.current
    val model = remember(rawResId, context) {
        ImageRequest.Builder(context)
            .data("android.resource://${context.packageName}/$rawResId")
            .decoderFactory(SvgDecoder.Factory())
            .crossfade(false)
            .build()
    }

    AsyncImage(
        model = model,
        contentDescription = contentDescription,
        contentScale = contentScale,
        colorFilter = colorFilter,
        modifier = modifier
    )
} 

@Preview(showBackground = true, widthDp = 412, heightDp = 915)
@Composable
private fun PairingPagePreview() {
    ClipSyncTheme {
        PairingPage()
    }
}
