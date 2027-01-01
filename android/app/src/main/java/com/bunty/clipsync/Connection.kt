package com.bunty.clipsync

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.airbnb.lottie.compose.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Confirmation screen shown after successful pairing with a Mac. */
@Composable
fun ConnectionPage(
    onContinue: () -> Unit = {},
    onUnpair: () -> Unit = {}
) {
    val context = LocalContext.current
    val pairedDeviceName = DeviceManager.getPairedMacDeviceName(context)

    val backgroundColor = Color(0xFFB1C2F6)
    val robotoFontFamily = FontFamily(
        Font(R.font.roboto_regular, FontWeight.Normal),
        Font(R.font.roboto_medium, FontWeight.Medium),
        Font(R.font.roboto_bold, FontWeight.Bold),
        Font(R.font.roboto_black, FontWeight.Black)
    )

    val fullText = "You're Connected"
    var displayedText by rememberSaveable { mutableStateOf("") }
    var isExiting by rememberSaveable { mutableStateOf(false) }
    val buttonScale = remember { Animatable(1f) }
    val scope = rememberCoroutineScope()

    var showSubtitle by rememberSaveable { mutableStateOf(false) }
    var isPlayingLottie by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        delay(100)
        fullText.forEachIndexed { index, _ ->
            displayedText = fullText.substring(0, index + 1)
            delay(15)
        }
        delay(40)
        showSubtitle = true
        delay(40)
        isPlayingLottie = true

        // Start BLE push monitoring and LAN discovery right after pairing succeeds.
        MacPushForegroundService.startIfNeeded(context)
        LocalSyncManager.startDiscovery(context)

        // Tied to composition scope so work is cancelled if the user leaves before completion.
        if (DeviceManager.getSyncMode(context) == "hybrid") {
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                FCMTokenManager.registerFCMToken(context)
                FirestoreManager.updateStatusToActive(context)
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = !isExiting,
            exit = fadeOut(animationSpec = tween(150)) +
                scaleOut(
                    targetScale = 0.95f,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    )
                )
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .width(370.dp)
                        .height(440.dp)
                        .align(Alignment.Center)
                        .offset(y = (-20).dp)
                        .background(
                            color = Color.White.copy(alpha = 0.2f),
                            shape = RoundedCornerShape(32.dp)
                        )
                ) {
                    Text(
                        text = displayedText,
                        fontFamily = robotoFontFamily,
                        fontWeight = FontWeight.Black,
                        fontSize = 32.sp,
                        letterSpacing = (-0.03).em,
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .offset(y = 60.dp)
                    )

                    androidx.compose.animation.AnimatedVisibility(
                        visible = showSubtitle,
                        enter = androidx.compose.animation.fadeIn(tween(200)) +
                            androidx.compose.animation.scaleIn(
                                initialScale = 0.95f,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioLowBouncy,
                                    stiffness = Spring.StiffnessMediumLow
                                )
                            ),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .offset(y = 110.dp)
                    ) {
                        Text(
                            text = "You are now paired with $pairedDeviceName",
                            fontFamily = robotoFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 22.sp,
                            letterSpacing = (-0.03).em,
                            lineHeight = 26.sp,
                            textAlign = TextAlign.Center,
                            style = TextStyle(
                                brush = Brush.linearGradient(
                                    colors = listOf(
                                        Color(0xFF3F96E2),
                                        Color(0xFF6C45BA)
                                    )
                                )
                            ),
                            modifier = Modifier.width(331.dp)
                        )
                    }

                    androidx.compose.animation.AnimatedVisibility(
                        visible = isPlayingLottie,
                        enter = androidx.compose.animation.fadeIn(tween(300)),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .offset(y = 80.dp)
                    ) {
                        val composition by rememberLottieComposition(LottieCompositionSpec.Asset("Sync Data.lottie"))
                        val progress by animateLottieCompositionAsState(
                            composition = composition,
                            iterations = LottieConstants.IterateForever,
                            isPlaying = true
                        )

                        LottieAnimation(
                            composition = composition,
                            progress = { progress },
                            modifier = Modifier.size(250.dp)
                        )
                    }
                }

                val view = androidx.compose.ui.platform.LocalView.current
                Button(
                    onClick = {
                        HapticUtil.performVirtualKeyHaptic(view)
                        scope.launch {
                            buttonScale.animateTo(
                                0.97f,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = Spring.StiffnessHigh
                                )
                            )
                            buttonScale.animateTo(
                                1f,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioLowBouncy,
                                    stiffness = Spring.StiffnessMedium
                                )
                            )
                            delay(50)
                            isExiting = true
                            delay(150)
                            onContinue()
                        }
                    },
                    modifier = Modifier
                        .size(70.dp)
                        .align(Alignment.BottomCenter)
                        .offset(y = (-40).dp)
                        .graphicsLayer {
                            scaleX = buttonScale.value
                            scaleY = buttonScale.value
                        }
                        .border(
                            width = 1.dp,
                            color = Color.White,
                            shape = CircleShape
                        ),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.White.copy(alpha = 0.2f)
                    ),
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.resume),
                        contentDescription = "Resume/Continue",
                        modifier = Modifier.size(30.dp),
                        tint = Color.Black
                    )
                }
            }
        }
    }
}
