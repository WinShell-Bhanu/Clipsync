package com.bunty.clipsync

import androidx.lifecycle.repeatOnLifecycle
import android.widget.Toast
import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.res.painterResource
import kotlinx.coroutines.launch
import android.net.Uri
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Spring
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.window.Dialog
import com.bunty.clipsync.UrlAllowlistManager
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bunty.clipsync.db.HistoryRepository
import android.text.format.DateUtils
import android.content.Intent
import coil.compose.AsyncImage
import coil.decode.SvgDecoder
import coil.request.ImageRequest
import androidx.compose.runtime.saveable.rememberSaveable

// ============================================================================
// DATA MODELS
// ============================================================================

data class SyncSettingItem(
    val title: String,
    val subtitle: String,
    val iconResId: Int,
    val isEnabled: Boolean
)

data class QuickActionItem(
    val label: String,
    val iconResId: Int
)

data class RecentSyncItem(
    val content: String,
    val direction: String, // "From Mac" or "Sent to Mac"
    val timeAgo: String,
    val iconResId: Int,
    val isSuccess: Boolean = true,
    val type: String = "All", // For filtering (e.g. "Text", "OTP", "Links", "Screenshots")
    val id: String = ""
)

// ============================================================================
// MAIN SCREEN
// ============================================================================

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun NewHomeScreen(
    modifier: Modifier = Modifier,
    onRepairClick: () -> Unit = {},
    onPairingReset: () -> Unit = {},
    onTabChanged: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var updateInfo by rememberSaveable { mutableStateOf<UpdateNotificationManager.UpdateInfo?>(null) }
    var showUpdateDialog by rememberSaveable { mutableStateOf(false) }
    // Floating banner: true if an APK is already downloaded and waiting to be installed
    var showInstallBanner by rememberSaveable { mutableStateOf(false) }
    var installBannerVersion by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(Unit) {
        // Check if a previously downloaded APK is waiting to be installed
        if (AppUpdateInstaller.hasReadyApk(context)) {
            installBannerVersion = AppUpdateInstaller.getReadyApkVersion(context) ?: ""
            showInstallBanner = true
        }

        val release = GithubUpdateChecker.checkForUpdate(context)
        if (release != null) {
            UpdateNotificationManager.savePendingUpdate(context, release.version, release.downloadUrl, release.releaseNotes)
        }
        val pending = UpdateNotificationManager.getPendingUpdate(context)
        if (pending != null) {
            val currentVersion = try { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0" } catch (e: Exception) { "0.0.0" }
            if (GithubUpdateChecker.isVersionNewer(currentVersion, pending.version) &&
                UrlAllowlistManager.isUrlTrusted(context, pending.downloadUrl)
            ) {
                updateInfo = pending
                showUpdateDialog = true
            } else {
                UpdateNotificationManager.clearPendingUpdate(context)
            }
        }
    }

    val tabs = remember { NavigationTab.entries }
    // FIX: Track both current and previous page so we can determine slide direction.
    var currentPage by rememberSaveable { mutableIntStateOf(0) }
    var previousPage by rememberSaveable { mutableIntStateOf(0) }
    val view = LocalView.current

    LaunchedEffect(currentPage) {
        onTabChanged(tabs[currentPage].name.lowercase())
    }

    Box(modifier = modifier.fillMaxSize()) {
        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            containerColor = Color.Transparent
        ) { innerPadding ->

            Box(modifier = Modifier.fillMaxSize()) {
                // ── THE FLOATING TOOLBAR ──
                LiquidGlassNavBar(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .zIndex(1f),
                    items = tabs.mapIndexed { index, tab ->
                        ToolbarItem(
                            lottieResId = tab.lottieResId,
                            iconVector = tab.iconVector, // [SETTINGS INTEGRATION] Renders Settings icon vector
                            label = tab.title,
                            onClick = {
                                HapticUtil.performUIHaptic(view)
                                previousPage = currentPage
                                currentPage = index
                            },
                            hasBadge = false
                        )
                    },
                    selectedIndex = currentPage,
                    onItemSelected = { index ->
                        previousPage = currentPage
                        currentPage = index
                    }
                )

                // ── PAGE CONTENT WITH FIXED ANIMATED TRANSITIONS ──
                // FIX 1: Use horizontal slide for tab navigation (natural left/right feel).
                // FIX 2: Direction is determined by tab index — going right slides left-to-right,
                //        going left slides right-to-left. This eliminates the jitter caused by
                //        both screens sliding in the same vertical direction simultaneously.
                // FIX 3: Add Modifier.clip(true) via clipToBounds on the AnimatedContent
                //        container so content does not overflow its bounds during the transition.
                AnimatedContent(
                    targetState = currentPage,
                    transitionSpec = {
                        val goingForward = targetState > initialState
                        val slideDistance = 300
                        if (goingForward) {
                            (fadeIn(tween(350)) + slideInHorizontally(tween(350)) { slideDistance })
                                .togetherWith(
                                    fadeOut(tween(350)) + slideOutHorizontally(tween(350)) { -slideDistance }
                                )
                        } else {
                            (fadeIn(tween(350)) + slideInHorizontally(tween(350)) { -slideDistance })
                                .togetherWith(
                                    fadeOut(tween(350)) + slideOutHorizontally(tween(350)) { slideDistance }
                                )
                        }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        // FIX 4: Clip the container so neither the entering nor the exiting
                        //        screen overflows the bounds of this Box during the transition.
                        .then(Modifier.wrapContentSize(unbounded = false)),
                    label = "Tab Transition"
                ) { targetPage ->
                    val statusBarHeight = WindowInsets.statusBars
                        .asPaddingValues()
                        .calculateTopPadding()

                    val contentPadding = PaddingValues(
                        top = statusBarHeight,
                        bottom = 150.dp,
                        start = 16.dp,
                        end = 16.dp
                    )

                    when (tabs[targetPage]) {
                        NavigationTab.HOME -> {
                            HomeContent(
                                contentPadding = contentPadding,
                                onRepairClick = onRepairClick
                            )
                        }
                        NavigationTab.HISTORY -> {
                            HistoryScreen(contentPadding = contentPadding)
                        }
                        // [SETTINGS INTEGRATION] Mounts SettingsScreen transparently on root MeshBackground.
                        NavigationTab.SETTINGS -> {
                            SettingsScreen(
                                contentPadding = contentPadding,
                                onPairingReset = onPairingReset,
                                onShowUpdateDialog = { info ->
                                    updateInfo = info
                                    showUpdateDialog = true
                                }
                            )
                        }
                    }
                }

                // Top Action Buttons (Figma design) - Only visible on the Home screen
                androidx.compose.animation.AnimatedVisibility(
                    visible = tabs[currentPage] == NavigationTab.HOME,
                    enter = fadeIn(tween(200)),
                    exit = fadeOut(tween(150)),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 64.dp, end = 16.dp)
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        // Check for Updates Button
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .tactileClickable(
                                    pressedScale = 0.93f,
                                    haptic = HapticKind.VIRTUAL_KEY,
                                    onClick = {
                                        scope.launch {
                                            val release = GithubUpdateChecker.checkForUpdate(context)
                                            if (release != null) {
                                                UpdateNotificationManager.savePendingUpdate(context, release.version, release.downloadUrl, release.releaseNotes)
                                                val pending = UpdateNotificationManager.getPendingUpdate(context)
                                                if (pending != null) {
                                                    updateInfo = pending
                                                    showUpdateDialog = true
                                                }
                                            } else {
                                                Toast.makeText(context, "App is up to date!", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                )
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color.White.copy(alpha = 0.6f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_update),
                                contentDescription = "Check for Updates",
                                tint = Color(0xFF1A1A2E),
                                modifier = Modifier.size(24.dp)
                            )
                        }

                        // Buy me a coffee Button
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .tactileClickable(
                                    pressedScale = 0.93f,
                                    haptic = HapticKind.VIRTUAL_KEY,
                                    onClick = {
                                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://buymeacoffee.com/clipsync")).apply {
                                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                        }
                                        context.startActivity(intent)
                                    }
                                )
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color.White.copy(alpha = 0.6f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Image(
                                painter = painterResource(id = R.drawable.bmc_logo),
                                contentDescription = "Buy me a coffee",
                                modifier = Modifier.size(27.dp, 39.dp)
                            )
                        }
                    }
                }
            } // End of inner Box
        } // End of Scaffold
    } // End of outer Box

    // ─────────────────────────────────────────────────────────────────────────
    // Floating "Install ready" banner — appears when an APK is already downloaded
    // ─────────────────────────────────────────────────────────────────────────
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.BottomCenter
    ) {
        androidx.compose.animation.AnimatedVisibility(
            visible = showInstallBanner,
            enter = fadeIn(tween(220)) + androidx.compose.animation.slideInVertically(ClipSyncMotion.smoothSpring()) { it / 2 },
            exit  = fadeOut(tween(160)) + androidx.compose.animation.slideOutVertically(tween(160)) { it / 2 }
        ) {
            androidx.compose.material3.Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 110.dp),
                shape = RoundedCornerShape(20.dp),
                colors = androidx.compose.material3.CardDefaults.cardColors(
                    containerColor = Color(0xFF1A1A2E)
                ),
                elevation = androidx.compose.material3.CardDefaults.cardElevation(defaultElevation = 8.dp)
            ) {
                Row(
                    modifier = Modifier.padding(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF4ADE80).copy(alpha = 0.15f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_update),
                            contentDescription = null,
                            tint = Color(0xFF4ADE80),
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Update ready to install",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                        if (installBannerVersion.isNotBlank()) {
                            Text(
                                text = "ClipSync $installBannerVersion downloaded",
                                color = Color.White.copy(alpha = 0.6f),
                                fontSize = 12.sp
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // Dismiss
                        Box(
                            modifier = Modifier
                                .tactileClickable(
                                    pressedScale = 0.94f,
                                    haptic = HapticKind.UI,
                                    onClick = { showInstallBanner = false }
                                )
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color.White.copy(alpha = 0.1f))
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Text("Later", color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp)
                        }
                        // Install
                        Box(
                            modifier = Modifier
                                .tactileClickable(
                                    pressedScale = 0.94f,
                                    haptic = HapticKind.CONFIRM,
                                    onClick = {
                                        AppUpdateInstaller.installReadyApk(context)
                                        AppUpdateInstaller.clearReadyApk(context)
                                        showInstallBanner = false
                                    }
                                )
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF4ADE80))
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Text("Install", color = Color(0xFF0A0A1A), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Update available dialog — M3 Expressive style with scrollable release notes
    // ─────────────────────────────────────────────────────────────────────────
    if (showUpdateDialog && updateInfo != null) {
        val scope = rememberCoroutineScope()
        UpdateAvailableDialog(
            updateInfo = updateInfo!!,
            currentVersion = try { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0" } catch (e: Exception) { "1.0.0" },
            onDismiss = { showUpdateDialog = false },
            onDontRemind = {
                showUpdateDialog = false
                UpdateNotificationManager.clearPendingUpdate(context)
            },
            onInstall = {
                val url = updateInfo!!.downloadUrl
                if (UrlAllowlistManager.isUrlTrusted(context, url)) {
                    AppUpdateInstaller.downloadAndInstall(context, url, updateInfo!!.version, scope)
                } else {
                    Toast.makeText(context, "Blocked untrusted update URL", Toast.LENGTH_SHORT).show()
                    UpdateNotificationManager.clearPendingUpdate(context)
                    showUpdateDialog = false
                }
            },
            onCancelDownload = { AppUpdateInstaller.cancelDownload() }
        )
    }
}

// M3 Expressive — Update Dialog matching ClipSync's blue theme
private val ClipSyncAccent = Color(0xFF0A84FF)
private val ClipSyncAccentContainer = Color(0xFF0A84FF).copy(alpha = 0.16f)
private val ClipSyncSurface = Color(0xFF1A1B23)          // dialog background
private val ClipSyncSurfaceElevated = Color(0xFF25262F)  // nested cards
private val ClipSyncOnSurface = Color.White
private val ClipSyncOnSurfaceMuted = Color.White.copy(alpha = 0.6f)

@Composable
fun UpdateAvailableDialog(
    updateInfo: UpdateNotificationManager.UpdateInfo,
    currentVersion: String,
    onDismiss: () -> Unit,
    onDontRemind: () -> Unit,
    onInstall: () -> Unit,
    onCancelDownload: () -> Unit
) {
    val downloadState by AppUpdateInstaller.downloadState.collectAsStateWithLifecycle()
    val isDownloading = downloadState is AppUpdateInstaller.DownloadState.Downloading
    val progress = (downloadState as? AppUpdateInstaller.DownloadState.Downloading)?.progress ?: 0f
    val downloadedMb = (downloadState as? AppUpdateInstaller.DownloadState.Downloading)?.downloadedMb ?: 0f
    val totalMb = (downloadState as? AppUpdateInstaller.DownloadState.Downloading)?.totalMb ?: 0f
    val context = LocalContext.current
    
    LaunchedEffect(downloadState) {
        if (downloadState is AppUpdateInstaller.DownloadState.ReadyToInstall) {
            AppUpdateInstaller.installReadyApk(context)
            onDismiss()
            AppUpdateInstaller.resetState()
        }
        if (downloadState is AppUpdateInstaller.DownloadState.Failed) {
            android.widget.Toast.makeText(context, (downloadState as AppUpdateInstaller.DownloadState.Failed).message, android.widget.Toast.LENGTH_SHORT).show()
            AppUpdateInstaller.resetState()
        }
    }

    val reduceMotion = rememberReducedMotion()
    var animate by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { animate = true }
    val scale by animateFloatAsState(
        targetValue = if (animate || reduceMotion) 1f else 0.94f,
        animationSpec = ClipSyncMotion.smoothSpring(),
        label = "scale"
    )
    val dialogAlpha by animateFloatAsState(
        targetValue = if (animate) 1f else 0f,
        animationSpec = tween(180),
        label = "dialog_alpha"
    )
    val animatedDownloadProgress by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(220),
        label = "update_download_progress"
    )

    Dialog(onDismissRequest = { if (!isDownloading) onDismiss() }) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    alpha = dialogAlpha
                },
            shape = RoundedCornerShape(32.dp),
            color = ClipSyncSurface,
            tonalElevation = 4.dp,
            shadowElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .padding(24.dp)
                    .animateContentSize(ClipSyncMotion.smoothSpring())
            ) {

                ClipSyncCrossfadeText(
                    text = if (isDownloading) "DOWNLOADING" else "UPDATE",
                    fontFamily = RobotoFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                    letterSpacing = 0.08.em,
                    color = ClipSyncOnSurfaceMuted,
                    modifier = Modifier.padding(bottom = 16.dp)
                )

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(ClipSyncAccentContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_update),
                            contentDescription = null,
                            tint = ClipSyncAccent,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                    Column {
                        Text("Update Available", fontFamily = RobotoFontFamily, fontWeight = FontWeight.Bold, fontSize = 24.sp, color = ClipSyncOnSurface)
                        Text("A new version is ready", fontFamily = RobotoFontFamily, fontSize = 15.sp, color = ClipSyncOnSurfaceMuted)
                    }
                }

                Spacer(Modifier.height(20.dp))

                Surface(shape = RoundedCornerShape(20.dp), color = ClipSyncSurfaceElevated) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        VersionBadgeColumn(label = "Current", version = currentVersion, filled = false)
                        Icon(Icons.Default.ArrowForward, contentDescription = null, tint = ClipSyncAccent, modifier = Modifier.size(20.dp))
                        VersionBadgeColumn(label = "New", version = updateInfo.version, filled = true)
                    }
                }

                Spacer(Modifier.height(20.dp))

                AnimatedContent(
                    targetState = isDownloading,
                    transitionSpec = {
                        fadeIn(tween(180)).togetherWith(fadeOut(tween(140)))
                    },
                    label = "update_dialog_body"
                ) { downloading ->
                    Column {
                        if (downloading) {
                            Surface(shape = RoundedCornerShape(20.dp), color = ClipSyncSurfaceElevated) {
                                Column(modifier = Modifier.padding(18.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(22.dp),
                                            color = ClipSyncAccent,
                                            strokeWidth = 2.5.dp
                                        )
                                        Text("Downloading...", fontFamily = RobotoFontFamily, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = ClipSyncOnSurface)
                                    }
                                    Spacer(Modifier.height(14.dp))
                                    LinearProgressIndicator(
                                        progress = { animatedDownloadProgress },
                                        modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                                        color = ClipSyncAccent,
                                        trackColor = Color.White.copy(alpha = 0.1f)
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("${downloadedMb.format(1)} / ${totalMb.format(1)} MB", fontFamily = RobotoFontFamily, fontSize = 13.sp, color = ClipSyncOnSurfaceMuted)
                                        ClipSyncCrossfadeText(
                                            text = "${(progress * 100).toInt()}%",
                                            fontFamily = RobotoFontFamily,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 14.sp,
                                            color = ClipSyncAccent,
                                            verticalOffsetDp = 2f
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.height(20.dp))
                            OutlinedButton(
                                onClick = onCancelDownload,
                                modifier = Modifier.fillMaxWidth().height(52.dp),
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.15f)),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = ClipSyncOnSurface)
                            ) { Text("Cancel", fontWeight = FontWeight.Bold) }
                        } else {
                            Text("What's New", fontFamily = RobotoFontFamily, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = ClipSyncOnSurface, modifier = Modifier.padding(bottom = 10.dp))
                            Surface(shape = RoundedCornerShape(20.dp), color = ClipSyncSurfaceElevated) {
                                Column(modifier = Modifier.padding(18.dp).heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
                                    Text("Highlights", fontFamily = RobotoFontFamily, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = ClipSyncOnSurface)
                                    Spacer(Modifier.height(8.dp))
                                    updateInfo.releaseNotes.lines().filter { it.isNotBlank() }.forEach { line ->
                                        Row(modifier = Modifier.padding(vertical = 3.dp)) {
                                            Text("•  ", color = ClipSyncOnSurfaceMuted, fontSize = 14.sp)
                                            Text(line.trim().removePrefix("-").removePrefix("*").trim(), fontFamily = RobotoFontFamily, fontSize = 14.sp, color = ClipSyncOnSurfaceMuted, lineHeight = 20.sp)
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(20.dp))
                            Button(
                                onClick = onInstall,
                                modifier = Modifier.fillMaxWidth().height(54.dp),
                                shape = RoundedCornerShape(18.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = ClipSyncAccent, contentColor = Color.White)
                            ) {
                                Icon(painterResource(R.drawable.ic_update), contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Download & Install", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            }
                            Spacer(Modifier.height(14.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = onDontRemind) {
                                    Text("Don't remind me", color = ClipSyncOnSurfaceMuted, fontSize = 14.sp)
                                }
                                OutlinedButton(
                                    onClick = onDismiss,
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.15f)),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = ClipSyncOnSurface)
                                ) { Text("Later", fontWeight = FontWeight.Bold) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VersionBadgeColumn(label: String, version: String, filled: Boolean) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, fontFamily = RobotoFontFamily, fontSize = 13.sp, color = ClipSyncOnSurfaceMuted)
        Surface(
            shape = RoundedCornerShape(50),
            color = if (filled) ClipSyncAccent else Color.White.copy(alpha = 0.08f)
        ) {
            Text(
                text = version,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                fontFamily = RobotoFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                color = if (filled) Color.White else ClipSyncOnSurface
            )
        }
    }
}

private fun Float.format(digits: Int) = "%.${digits}f".format(this)

@Composable
private fun HomeContent(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    onRepairClick: () -> Unit = {}
) {
    val context = LocalContext.current
    val macDeviceName = remember { DeviceManager.getPairedMacDeviceName(context) }
    
    val localSyncState by LocalSyncManager.state.collectAsStateWithLifecycle()
    val pendingTransferTray by LocalSyncManager.pendingTransferTray.collectAsStateWithLifecycle()
    val isCloudTransferActive by LocalSyncManager.isCloudTransferActive.collectAsStateWithLifecycle()
    val cloudStatusNotice by LocalSyncManager.cloudStatusNotice.collectAsStateWithLifecycle()
    val lowSpeedAlert by LocalSyncManager.lowSpeedAlert.collectAsStateWithLifecycle()
    val internalStallAlert by LocalSyncManager.internalStallAlert.collectAsStateWithLifecycle()
    val isRecoveringSession by LocalSyncManager.isRecoveringSession.collectAsStateWithLifecycle()
    val isReceiving by AndroidTcpReceiver.isReceiving.collectAsStateWithLifecycle()
    val receiveProgress by AndroidTcpReceiver.receiveProgress.collectAsStateWithLifecycle()
    val receiveSpeedString by AndroidTcpReceiver.receiveSpeedString.collectAsStateWithLifecycle()
    val networkSnapshot by NetworkStatusMonitor.snapshot.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        NetworkStatusMonitor.ensureStarted(context)
        TransferStallDetector.ensureStarted(context)
        NetworkStatusMonitor.requestRefresh()
    }
    val activeNetworkName = networkSnapshot.displayNetworkLabel

    val filePickerLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            Toast.makeText(context, "Sending file to Mac...", Toast.LENGTH_SHORT).show()
            LocalSyncManager.onClipboardContent(context, "", "file", uri = uri)
        }
    }

    var showContent by rememberSaveable { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        AndroidSharedSettingsCoordinator.ensureInitialized(context)
    }
    val sharedSettings by AndroidSharedSettingsCoordinator.sharedSnapshot.collectAsStateWithLifecycle()
    val syncToMac = sharedSettings.a2m
    val syncFromMac = sharedSettings.m2a
    val otpSync = sharedSettings.otp
    var screenshotSync by rememberSaveable { mutableStateOf(DeviceManager.isAutoSyncScreenshotsEnabled(context)) }

    // Map history to UI items
    val historyRepo = remember { HistoryRepository.getInstance(context) }
    val allHistory by historyRepo.allHistory.collectAsStateWithLifecycle()

    val recentSyncs = remember(allHistory) {
        allHistory.take(2).map { entity ->
            val iconResId = when (entity.type) {
                "OTP" -> R.raw.home_icon_otp
                "Links" -> R.raw.history_link
                "Screenshots" -> R.raw.home_icon_clipboard
                else -> R.raw.history_document
            }
            val timeAgo = DateUtils.getRelativeTimeSpanString(entity.timestamp).toString()
            RecentSyncItem(
                content = entity.content,
                direction = entity.direction,
                timeAgo = timeAgo,
                iconResId = iconResId,
                isSuccess = entity.isSuccess,
                type = entity.type
            )
        }
    }

    Box(
        modifier = modifier
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            contentPadding = PaddingValues(
                top = 72.dp + contentPadding.calculateTopPadding(),
                bottom = 150.dp
            )
        ) {
            // ── Title ──
            item {
                Text(
                    text = "Home",
                    textAlign = TextAlign.Start,
                    fontSize = 48.sp,
                    fontFamily = RobotoFontFamily,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    letterSpacing = (-0.03).em,
                    style = TextStyle(
                        shadow = Shadow(
                            color = Color.Black.copy(alpha = 0.27f),
                            offset = Offset(0f, 4f),
                            blurRadius = 42.3f
                        )
                    ),
                    modifier = Modifier
                        .alpha(1f)
                        .padding(start = 4.dp, bottom = 16.dp)
                )
            }

            // ── Devices Section ──
            item {
                AnimatedVisibility(
                    visible = showContent,
                    enter = fadeIn(tween(400)) + slideInHorizontally(
                        initialOffsetX = { 40 },
                        animationSpec = tween(400)
                    )
                ) {
                    Column {
                        HomeSectionHeader(text = "Devices")

                        GlassCard {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(20.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Computer,
                                        contentDescription = "Laptop",
                                        tint = Color(0xFF007AFF),
                                        modifier = Modifier.size(36.dp)
                                    )
                                    Spacer(modifier = Modifier.width(16.dp))
                                    Column {
                                        Text(
                                            text = "Connected to",
                                            fontFamily = RobotoFontFamily,
                                            fontSize = 13.sp,
                                            color = Color(0xFF3C3C43).copy(alpha = 0.6f)
                                        )
                                        Text(
                                            text = macDeviceName,
                                            fontFamily = RobotoFontFamily,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 17.sp,
                                            color = Color.Black,
                                            maxLines = 1
                                        )
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .tactileClickable(
                                            pressedScale = 0.94f,
                                            haptic = HapticKind.VIRTUAL_KEY,
                                            onClick = onRepairClick
                                        )
                                        .clip(RoundedCornerShape(20.dp))
                                        .background(Color(0xFF007AFF))
                                        .padding(horizontal = 18.dp, vertical = 10.dp)
                                ) {
                                    Text(
                                        text = "Re-pair",
                                        fontFamily = RobotoFontFamily,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 14.sp,
                                        color = Color.White
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // ── Status Section ──
            item {
                AnimatedVisibility(
                    visible = showContent,
                    enter = fadeIn(tween(500)) + slideInHorizontally(
                        initialOffsetX = { 50 },
                        animationSpec = tween(500)
                    )
                ) {
                    Column(modifier = Modifier.padding(top = 24.dp)) {
                        HomeSectionHeader(text = "Status")
                        val pausedTransferState =
                            localSyncState as? LocalSyncManager.SyncState.PausedAwaitingChoice
                        val statusCardShape = RoundedCornerShape(24.dp)
                        val blurRadius by animateDpAsState(
                            targetValue = if (pausedTransferState != null) 16.dp else 0.dp,
                            animationSpec = tween(220),
                            label = "status_card_blur"
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(statusCardShape)
                        ) {
                            ConnectionRouteCard(
                                syncState = localSyncState,
                                activeNetworkName = activeNetworkName,
                                transportBadge = networkSnapshot.transportBadge,
                                healthPercent = networkSnapshot.healthPercent,
                                isReceiving = isReceiving,
                                receiveProgress = receiveProgress,
                                receiveSpeedString = receiveSpeedString,
                                isCloudTransferActive = isCloudTransferActive,
                                showShadow = pausedTransferState == null,
                                modifier = if (blurRadius > 0.5.dp) {
                                    Modifier.blur(
                                        radius = blurRadius,
                                        edgeTreatment = BlurredEdgeTreatment(statusCardShape)
                                    )
                                } else {
                                    Modifier
                                }
                            )
                            androidx.compose.animation.AnimatedVisibility(
                                visible = pausedTransferState != null,
                                enter = fadeIn(tween(200)) + androidx.compose.animation.scaleIn(
                                    initialScale = 0.95f,
                                    animationSpec = ClipSyncMotion.smoothSpring()
                                ),
                                exit = fadeOut(tween(150)) + androidx.compose.animation.scaleOut(
                                    targetScale = 0.96f,
                                    animationSpec = tween(150)
                                ),
                                modifier = Modifier.matchParentSize()
                            ) {
                                if (pausedTransferState != null) {
                                    PausedTransferChoiceCard(
                                        fileName = pausedTransferState.fileName,
                                        progress = pausedTransferState.progress,
                                        noticeText = cloudStatusNotice,
                                        onLaterOnWifi = {
                                            LocalSyncManager.selectPausedTransferOption(
                                                context,
                                                "later_on_wifi",
                                                pausedTransferState.transferId,
                                                pausedTransferState.direction
                                            )
                                        },
                                        onContinue = {
                                            LocalSyncManager.selectPausedTransferOption(
                                                context,
                                                "continue_cloud",
                                                pausedTransferState.transferId,
                                                pausedTransferState.direction
                                            )
                                        },
                                        onCancel = {
                                            LocalSyncManager.selectPausedTransferOption(
                                                context,
                                                "cancel",
                                                pausedTransferState.transferId,
                                                pausedTransferState.direction
                                            )
                                        },
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                            }
                        }
                        androidx.compose.animation.AnimatedVisibility(
                            visible = lowSpeedAlert != null,
                            enter = fadeIn(tween(200)) + androidx.compose.animation.expandVertically(ClipSyncMotion.smoothSpring()),
                            exit = fadeOut(tween(150)) + androidx.compose.animation.shrinkVertically(tween(150))
                        ) {
                            lowSpeedAlert?.let { alert ->
                                LowSpeedUploadCard(
                                    alert = alert,
                                    onContinueAnyway = {
                                        LocalSyncManager.dismissLowSpeedAlert(alert.transferId, continueAnyway = true)
                                    },
                                    onLaterOnWifi = {
                                        LocalSyncManager.dismissLowSpeedAlert(alert.transferId, continueAnyway = false, context = context)
                                    },
                                    modifier = Modifier.padding(top = 12.dp)
                                )
                            }
                        }
                        androidx.compose.animation.AnimatedVisibility(
                            visible = pendingTransferTray.isNotEmpty(),
                            enter = fadeIn(tween(200)) + androidx.compose.animation.expandVertically(ClipSyncMotion.smoothSpring()),
                            exit = fadeOut(tween(150)) + androidx.compose.animation.shrinkVertically(tween(150))
                        ) {
                            PendingTransferTray(
                                items = pendingTransferTray,
                                onResume = { item ->
                                    LocalSyncManager.resumeUserPausedTransfer(context, item.transferId)
                                },
                                onCancel = { item ->
                                    LocalSyncManager.cancelTransfer(
                                        context, item.transferId, direction = item.direction
                                    )
                                },
                                modifier = Modifier.padding(top = 16.dp)
                            )
                        }
                    }
                }
            }

            // ── Sync Settings Section ──
            item {
                AnimatedVisibility(
                    visible = showContent,
                    enter = fadeIn(tween(600)) + slideInHorizontally(
                        initialOffsetX = { 60 },
                        animationSpec = tween(600)
                    )
                ) {
                    Column(modifier = Modifier.padding(top = 24.dp)) {
                        HomeSectionHeader(text = "Sync Settings")

                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                SyncToggleCard(
                                    title = "Sync to Mac",
                                    subtitle = "Send copied items",
                                    iconResId = R.raw.synctomac,
                                    isChecked = syncToMac,
                                    onCheckedChange = {
                                        AndroidSharedSettingsCoordinator.updateLocalHomeToggle(context) { snap ->
                                            snap.copy(a2m = it)
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                                SyncToggleCard(
                                    title = "Sync from Mac",
                                    subtitle = "Receive copied items",
                                    iconResId = R.raw.syncfrommac,
                                    isChecked = syncFromMac,
                                    onCheckedChange = {
                                        AndroidSharedSettingsCoordinator.updateLocalHomeToggle(context) { snap ->
                                            snap.copy(m2a = it)
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                SyncToggleCard(
                                    title = "OTP Sync",
                                    subtitle = "Auto-forward codes",
                                    iconResId = R.raw.home_icon_otp,
                                    isChecked = otpSync,
                                    onCheckedChange = {
                                        AndroidSharedSettingsCoordinator.updateLocalHomeToggle(context) { snap ->
                                            snap.copy(otp = it)
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                                SyncToggleCard(
                                    title = "Captures",
                                    subtitle = "Sync copied images to the Mac",
                                    iconResId = R.raw.sendscreenshot,
                                    isChecked = screenshotSync,
                                    onCheckedChange = { 
                                        screenshotSync = it 
                                        DeviceManager.setAutoSyncScreenshotsEnabled(context, it)
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }

            // ── Quick Actions Section ──
            item {
                AnimatedVisibility(
                    visible = showContent,
                    enter = fadeIn(tween(700)) + slideInHorizontally(
                        initialOffsetX = { 70 },
                        animationSpec = tween(700)
                    )
                ) {
                    Column(modifier = Modifier.padding(top = 24.dp)) {
                        QuickActionsCard(
                            onSendTest = {
                                LocalSyncManager.onClipboardContent(context, "Hello from ClipSync!", "text")
                                Toast.makeText(context, "Sent to Mac via Local Network!", Toast.LENGTH_SHORT).show()
                            },
                            onSendFile = {
                                filePickerLauncher.launch("*/*")
                            },
                            onHotspot = {
                                Toast.makeText(context, "coming soon", Toast.LENGTH_SHORT).show()
                            },
                            onRepair = { onRepairClick() }
                        )
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(32.dp)) }
        }

        // Internal stall recovery popup (only shown when connectivity is present but transfer session is stuck).
        internalStallAlert?.let { alert ->
            InternalStallRecoveryDialog(
                alert = alert,
                isRecovering = isRecoveringSession,
                onResetSession = {
                    LocalSyncManager.performInternalSessionRecovery(context) { ok ->
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            val msg = if (ok) "Session reset — ready to share" else "Session recovery already running"
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onDismiss = {
                    TransferStallDetector.snooze()
                    LocalSyncManager.dismissInternalStallAlert()
                }
            )
        }
    }
}

// ============================================================================
// SECTION HEADER
// ============================================================================

@Composable
private fun HomeSectionHeader(text: String) {
    Text(
        text = text,
        fontFamily = RobotoFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        color = Color(0xFF4D5269),
        letterSpacing = (-0.03).em,
        modifier = Modifier.padding(start = 6.dp, bottom = 10.dp)
    )
}

// ============================================================================
// GLASS CARD (frosted white container)
// ============================================================================

@Composable
private fun GlassCard(
    modifier: Modifier = Modifier,
    showShadow: Boolean = true,
    content: @Composable () -> Unit
) {
    val cardModifier = if (showShadow) {
        modifier
            .fillMaxWidth()
            .shadow(
                elevation = 8.dp,
                shape = RoundedCornerShape(24.dp),
                ambientColor = Color.Black.copy(alpha = 0.05f),
                spotColor = Color.Black.copy(alpha = 0.03f)
            )
    } else {
        modifier.fillMaxWidth()
    }
    Box(
        modifier = cardModifier
            .clip(RoundedCornerShape(24.dp))
            .background(Color.White.copy(alpha = 0.8f))
            .border(
                width = 1.dp,
                color = Color.White.copy(alpha = 0.4f),
                shape = RoundedCornerShape(24.dp)
            )
    ) {
        content()
    }
}

@Composable
fun PausedTransferChoiceCard(
    fileName: String,
    progress: Float,
    noticeText: String? = null,
    onLaterOnWifi: () -> Unit,
    onContinue: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(24.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color(0x408AACE6))
            .border(1.dp, Color.White.copy(alpha = 0.5f), shape)
    ) {
        // Subtle top-right cancel control so interrupted transfers can be cancelled directly
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 10.dp, end = 10.dp)
                .size(26.dp)
                .tactileClickable(
                    pressedScale = 0.88f,
                    haptic = HapticKind.UI,
                    onClick = onCancel
                )
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.07f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = "Cancel transfer of $fileName",
                tint = Color.Black.copy(alpha = 0.65f),
                modifier = Modifier.size(14.dp)
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 18.dp, end = 18.dp, top = 26.dp, bottom = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "Would you like to continue the file transfer using Mobile Data?",
                fontFamily = RobotoFontFamily,
                fontSize = 19.sp,
                fontWeight = FontWeight.Medium,
                color = Color.Black,
                textAlign = TextAlign.Center,
                lineHeight = 25.sp
            )

            Spacer(modifier = Modifier.height(18.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 148.dp, height = 43.dp)
                        .tactileClickable(
                            pressedScale = 0.95f,
                            haptic = HapticKind.VIRTUAL_KEY,
                            onClick = onLaterOnWifi
                        )
                        .clip(CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    HomeSvgIcon(
                        rawResId = R.raw.paused_later_button,
                        modifier = Modifier.size(width = 148.dp, height = 43.dp)
                    )
                    Text(
                        text = "Later on WiFi",
                        fontFamily = RobotoFontFamily,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.Black,
                        textAlign = TextAlign.Center,
                        maxLines = 1
                    )
                }

                    Box(
                        modifier = Modifier
                            .size(width = 132.dp, height = 43.dp)
                            .tactileClickable(
                                pressedScale = 0.95f,
                                haptic = HapticKind.CONFIRM,
                                onClick = onContinue
                            )
                            .clip(CircleShape)
                            .background(Color(0xFF007AFF)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Continue",
                            fontFamily = RobotoFontFamily,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color.White,
                            textAlign = TextAlign.Center,
                            maxLines = 1
                        )
                    }
                }

            if (!noticeText.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = noticeText,
                    fontFamily = RobotoFontFamily,
                    fontSize = 11.sp,
                    color = Color.Black.copy(alpha = 0.72f),
                    textAlign = TextAlign.Center,
                    maxLines = 2
                )
            }
        }
    }
}

@Composable
private fun PendingTransferTray(
    items: List<LocalSyncManager.PendingTransferTrayItem>,
    onResume: (LocalSyncManager.PendingTransferTrayItem) -> Unit,
    onCancel: (LocalSyncManager.PendingTransferTrayItem) -> Unit,
    modifier: Modifier = Modifier
) {
    val now = remember(items) { System.currentTimeMillis() }
    GlassCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "Queued Files",
                fontFamily = RobotoFontFamily,
                fontSize = 24.sp,
                fontWeight = FontWeight.Medium,
                color = Color.Black,
                lineHeight = 30.sp
            )

            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                items.forEach { item ->
                    val directionLabel = if (item.direction == "receive") "From Mac" else "To Mac"
                    val relativeTime = remember(item.queuedAtMs, now) {
                        val deltaMs = (now - item.queuedAtMs).coerceAtLeast(0L)
                        if (deltaMs < DateUtils.MINUTE_IN_MILLIS) {
                            "Just now"
                        } else {
                            DateUtils.getRelativeTimeSpanString(
                                item.queuedAtMs,
                                now,
                                DateUtils.MINUTE_IN_MILLIS,
                                DateUtils.FORMAT_ABBREV_RELATIVE
                            ).toString()
                        }
                    }
                    val percent = (item.progress.coerceIn(0f, 1f) * 100).toInt()
                    val statusText = when {
                        item.isQueued -> "Queued"
                        item.isRecovering -> if (item.direction == "receive") "Receiving" else "Sending"
                        else -> "Paused"
                    }
                    val statusColor = when {
                        item.isQueued -> Color(0xFF596579)
                        item.isRecovering -> Color(0xFF007AFF)
                        else -> Color(0xFFF1B677)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        HomeSvgIcon(
                            rawResId = R.raw.queued_file_icon,
                            contentDescription = null,
                            modifier = Modifier.size(width = 43.dp, height = 45.dp)
                        )

                        Spacer(modifier = Modifier.width(12.dp))

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = item.fileName,
                                fontFamily = RobotoFontFamily,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Normal,
                                color = Color.Black,
                                lineHeight = 20.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = directionLabel,
                                    fontFamily = RobotoFontFamily,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Normal,
                                    color = Color(0xFF444654),
                                    lineHeight = 18.sp
                                )
                                Text(
                                    text = " · ",
                                    fontFamily = RobotoFontFamily,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFF444654),
                                    lineHeight = 18.sp
                                )
                                Text(
                                    text = relativeTime,
                                    fontFamily = RobotoFontFamily,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Normal,
                                    color = Color(0xFF444654),
                                    lineHeight = 18.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        Spacer(modifier = Modifier.width(8.dp))

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (!item.isQueued) {
                                Box(
                                    modifier = Modifier
                                        .height(26.dp)
                                        .clip(CircleShape)
                                        .background(Color.White)
                                        .padding(horizontal = 10.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    ClipSyncCrossfadeText(
                                        text = "$percent%",
                                        fontFamily = RobotoFontFamily,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = Color(0xFF05A10D),
                                        verticalOffsetDp = 2f
                                    )
                                }
                            }

                            val animatedStatusColor by androidx.compose.animation.animateColorAsState(
                                targetValue = statusColor,
                                animationSpec = tween(180),
                                label = "tray_status_color"
                            )
                            val isPausedRow = !item.isQueued && !item.isRecovering
                            Box(
                                modifier = Modifier
                                    .height(26.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color.White)
                                    .then(
                                        if (isPausedRow) {
                                            Modifier.tactileClickable(
                                                pressedScale = 0.92f,
                                                haptic = HapticKind.UI,
                                                onClick = { onResume(item) }
                                            )
                                        } else Modifier
                                    )
                                    .padding(horizontal = 11.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = if (isPausedRow) "Resume" else statusText,
                                    fontFamily = RobotoFontFamily,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (isPausedRow) Color(0xFF007AFF) else animatedStatusColor
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .tactileClickable(
                                        pressedScale = 0.86f,
                                        haptic = HapticKind.UI,
                                        onClick = { onCancel(item) }
                                    )
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.06f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Cancel ${item.fileName}",
                                    tint = Color(0xFF444654),
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

// ============================================================================
// CONNECTION ROUTE CARD (Status section)
// ============================================================================

@Composable
private fun LowSpeedUploadCard(
    alert: TransferHealthMonitor.LowSpeedAlert,
    onContinueAnyway: () -> Unit,
    onLaterOnWifi: () -> Unit,
    modifier: Modifier = Modifier
) {
    val speedLabel = TransferHealthMonitor.formatSpeedString(alert.rollingBytesPerSec)
    val subtitle = buildString {
        append("Upload is very slow ($speedLabel)")
        if (alert.hasRetries) append(" · Retries detected")
    }
    GlassCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = subtitle,
                fontFamily = RobotoFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 13.sp,
                color = Color(0xFF1A1B23)
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                        .tactileClickable(pressedScale = 0.96f, haptic = HapticKind.UI, onClick = onLaterOnWifi)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.06f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Later on Wi-Fi",
                        fontFamily = RobotoFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp,
                        color = Color(0xFF1A1B23)
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                        .tactileClickable(pressedScale = 0.96f, haptic = HapticKind.CONFIRM, onClick = onContinueAnyway)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF007AFF)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Continue anyway",
                        fontFamily = RobotoFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp,
                        color = Color.White
                    )
                }
            }
        }
    }
}

@Composable
private fun InternalStallRecoveryDialog(
    alert: LocalSyncManager.InternalStallAlert,
    isRecovering: Boolean,
    onResetSession: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = { if (!isRecovering) onDismiss() }) {
        val cardShape = RoundedCornerShape(24.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .shadow(
                    elevation = 10.dp,
                    shape = cardShape,
                    ambientColor = Color.Black.copy(alpha = 0.08f),
                    spotColor = Color.Black.copy(alpha = 0.08f)
                )
                .clip(cardShape)
                .background(
                    brush = Brush.linearGradient(
                        colors = listOf(
                            Color(0xFF7A94FA),
                            Color(0xFF9EB8FA),
                            Color(0xFFD9FAFC)
                        ),
                        start = Offset(0f, 0f),
                        end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)
                    )
                )
                .background(Color.White.copy(alpha = 0.73f))
                .border(1.dp, Color(0xCCFFFFFF), cardShape)
                .padding(18.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFFAAB8F3)),
                            contentAlignment = Alignment.Center
                        ) {
                            HomeSvgIcon(
                                rawResId = R.raw.settings_wifi_bad,
                                modifier = Modifier.size(18.dp),
                                colorFilter = ColorFilter.tint(Color(0xFF3352D6))
                            )
                        }
                        Text(
                            text = "Transfer session stopped responding",
                            fontFamily = RobotoFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 17.sp,
                            lineHeight = 20.sp,
                            letterSpacing = (-0.02).em,
                            color = Color(0xFF151830),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = alert.diagnosticSummary,
                            fontFamily = RobotoFontFamily,
                            fontWeight = FontWeight.Normal,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            color = Color(0xFF323952)
                        )
                        Text(
                            text = "Resetting the session safely clears stuck connections without unpairing your devices.",
                            fontFamily = RobotoFontFamily,
                            fontWeight = FontWeight.Normal,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            color = Color(0xFF323952)
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp)
                            .clip(CircleShape)
                            .background(Color(0xC7FFFFFF))
                            .border(1.dp, Color(0xE6FFFFFF), CircleShape)
                            .then(
                                if (!isRecovering) {
                                    Modifier.tactileClickable(
                                        pressedScale = 0.96f,
                                        haptic = HapticKind.UI,
                                        onClick = onDismiss
                                    )
                                } else {
                                    Modifier
                                }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Dismiss",
                            fontFamily = RobotoFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            color = Color(0xFF25294C),
                            maxLines = 1
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF4648D4))
                            .then(
                                if (!isRecovering) {
                                    Modifier.tactileClickable(
                                        pressedScale = 0.96f,
                                        haptic = HapticKind.CONFIRM,
                                        onClick = onResetSession
                                    )
                                } else {
                                    Modifier
                                }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isRecovering) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                color = Color.White,
                                strokeWidth = 2.dp
                            )
                        } else {
                            Text(
                                text = "Reset",
                                fontFamily = RobotoFontFamily,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                color = Color.White,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionRouteCard(
    syncState: LocalSyncManager.SyncState,
    activeNetworkName: String,
    transportBadge: String = "Wi-Fi",
    healthPercent: Int = 100,
    isReceiving: Boolean = false,
    receiveProgress: Float = 0f,
    receiveSpeedString: String = "",
    isCloudTransferActive: Boolean = false,
    showShadow: Boolean = true,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val pausedChoice = syncState as? LocalSyncManager.SyncState.PausedAwaitingChoice
    val userPaused = syncState as? LocalSyncManager.SyncState.UserPaused
    val processingState = syncState as? LocalSyncManager.SyncState.Processing
    val streamingState = syncState as? LocalSyncManager.SyncState.Streaming
    val isProcessing = processingState != null
    val isUserPaused = userPaused != null
    val isSending = streamingState != null && streamingState.direction != "receive"
    val isCloudReceiving = streamingState != null && streamingState.direction == "receive"
    val isStreaming = isProcessing || isSending || isCloudReceiving || isReceiving || pausedChoice != null || isUserPaused
    val progress = when {
        pausedChoice != null -> pausedChoice.progress
        userPaused != null -> userPaused.progress
        isProcessing -> processingState.progress
        streamingState != null -> streamingState.progress
        isReceiving -> receiveProgress
        else -> 0f
    }
    val speedStr = when {
        isUserPaused -> "Paused"
        isProcessing -> "Processing..."
        streamingState != null -> streamingState.speedString
        isReceiving -> if (receiveSpeedString.isNotEmpty()) receiveSpeedString else "Calculating..."
        else -> "0 MB/s"
    }
    val activeTransferId = userPaused?.transferId ?: streamingState?.transferId ?: pausedChoice?.transferId
    val activeDirection = userPaused?.direction ?: streamingState?.direction ?: pausedChoice?.direction ?: if (isReceiving) "receive" else "send"
    val showCancelAction = isProcessing || isSending || isCloudReceiving || isReceiving || isUserPaused

    GlassCard(modifier = modifier, showShadow = showShadow) {
        Column(modifier = Modifier.padding(top = 24.dp, bottom = 16.dp, start = 16.dp, end = 16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "ACTIVE NETWORK",
                        fontFamily = RobotoFontFamily,
                        fontSize = 10.sp,
                        color = Color(0xFF444654).copy(alpha = 0.7f),
                        lineHeight = 15.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        HomeSvgIcon(
                            rawResId = R.raw.wifi,
                            modifier = Modifier.size(width = 18.dp, height = 10.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        ClipSyncCrossfadeText(
                            text = activeNetworkName,
                            fontFamily = RobotoFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            color = Color(0xFF1A1B23),
                            maxLines = 1,
                            verticalOffsetDp = 2f
                        )
                    }
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = "STATUS",
                        fontFamily = RobotoFontFamily,
                        fontSize = 10.sp,
                        color = Color(0xFF444654).copy(alpha = 0.7f),
                        lineHeight = 15.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    ClipSyncCrossfadeText(
                        text = when {
                            isProcessing -> "PROCESSING"
                            isUserPaused -> "PAUSED"
                            isStreaming -> "SYNCING"
                            else -> "READY"
                        },
                        fontFamily = RobotoFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        color = when {
                            isProcessing -> Color(0xFF0A84FF)
                            isUserPaused -> Color(0xFFD9822B)
                            else -> Color(0xFF1A1B23)
                        },
                        verticalOffsetDp = 2f
                    )
                }
            }
            
            Spacer(modifier = Modifier.height(24.dp))
            
            AnimatedVisibility(
                visible = isStreaming,
                enter = fadeIn(tween(180)) + androidx.compose.animation.expandVertically(ClipSyncMotion.smoothSpring()),
                exit = fadeOut(tween(140)) + androidx.compose.animation.shrinkVertically(tween(140))
            ) {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = when {
                                isProcessing -> "PROCESSING • ${processingState.fileName}"
                                isUserPaused -> "PAUSED • ${userPaused.fileName}"
                                isSending -> "SENDING..."
                                else -> "RECEIVING..."
                            },
                            fontFamily = RobotoFontFamily,
                            fontSize = 11.sp,
                            color = when {
                                isProcessing -> Color(0xFF0A84FF)
                                isUserPaused -> Color(0xFFD9822B)
                                else -> Color(0xFF1A1B23)
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                            lineHeight = 15.sp
                        )
                        val pct = (progress.coerceIn(0f, 1f) * 100).toInt()
                        val progressLabel = when {
                            isProcessing && processingState.indeterminate ->
                                if (processingState.bytesProcessed > 0L) LocalSyncManager.formatByteSize(processingState.bytesProcessed) else "PREPARING"
                            isProcessing && processingState.totalBytes > 0L && processingState.bytesProcessed > 0L ->
                                "$pct% • ${LocalSyncManager.formatByteProgress(processingState.bytesProcessed, processingState.totalBytes)}"
                            isProcessing -> "$pct%"
                            isUserPaused -> "$pct% PAUSED"
                            else -> "$pct% COMPLETE"
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ClipSyncCrossfadeText(
                                text = progressLabel,
                                fontFamily = RobotoFontFamily,
                                fontSize = 12.sp,
                                color = Color(0xFF1A1B23),
                                verticalOffsetDp = 2f
                            )
                            if (isUserPaused && !userPaused.transferId.isNullOrBlank()) {
                                Text(
                                    text = "Resume",
                                    fontFamily = RobotoFontFamily,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 11.sp,
                                    color = Color(0xFF007AFF),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color(0xFF007AFF).copy(alpha = 0.12f))
                                        .clickable {
                                            LocalSyncManager.resumeUserPausedTransfer(context, userPaused.transferId)
                                        }
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                            if (showCancelAction) {
                                Text(
                                    text = "Cancel",
                                    fontFamily = RobotoFontFamily,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 11.sp,
                                    color = Color(0xFFD93025),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color(0xFFD93025).copy(alpha = 0.12f))
                                        .clickable {
                                            if (isProcessing) {
                                                LocalSyncManager.cancelProcessing(context)
                                            } else {
                                                LocalSyncManager.cancelTransfer(
                                                    context = context,
                                                    transferId = activeTransferId,
                                                    notifyPeer = true,
                                                    direction = activeDirection
                                                )
                                            }
                                        }
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }

            if (isProcessing) {
                if (processingState.indeterminate) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp)
                            .height(10.dp)
                            .clip(RoundedCornerShape(5.dp)),
                        color = Color(0xFF0A84FF),
                        trackColor = Color(0xFF0A84FF).copy(alpha = 0.18f)
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { progress.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp)
                            .height(10.dp)
                            .clip(RoundedCornerShape(5.dp)),
                        color = Color(0xFF0A84FF),
                        trackColor = Color(0xFF0A84FF).copy(alpha = 0.18f)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "File sharing will start once processing is done",
                    fontFamily = RobotoFontFamily,
                    fontSize = 11.sp,
                    color = Color(0xFF444654).copy(alpha = 0.85f),
                    modifier = Modifier.padding(horizontal = 4.dp),
                    lineHeight = 15.sp
                )
            } else {
                SegmentedProgressBar(
                    progress = if (isStreaming) progress else 1f,
                    segments = 13,
                    isTransferring = isStreaming && !isProcessing && !isUserPaused,
                    isCloud = isCloudTransferActive,
                    modifier = Modifier.padding(start = 4.dp, end = 4.dp)
                )
            }
            
            Spacer(modifier = Modifier.height(24.dp))
            
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black.copy(alpha = 0.05f))
                    .padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "SPEED",
                        fontFamily = RobotoFontFamily,
                        fontSize = 9.sp,
                        color = Color(0xFF444654).copy(alpha = 0.6f),
                        lineHeight = 13.5.sp
                    )
                    Text(
                        text = speedStr,
                        fontFamily = RobotoFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = Color(0xFF1A1B23),
                        lineHeight = 16.sp
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "STATUS",
                        fontFamily = RobotoFontFamily,
                        fontSize = 9.sp,
                        color = Color(0xFF444654).copy(alpha = 0.6f),
                        lineHeight = 13.5.sp
                    )
                    ClipSyncCrossfadeText(
                        text = if (isCloudTransferActive) "Internet (R2)" else transportBadge,
                        fontFamily = RobotoFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = Color(0xFF1A1B23),
                        verticalOffsetDp = 2f
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = "HEALTH",
                        fontFamily = RobotoFontFamily,
                        fontSize = 9.sp,
                        color = Color(0xFF444654).copy(alpha = 0.6f),
                        lineHeight = 13.5.sp
                    )
                    Text(
                        text = "$healthPercent%",
                        fontFamily = RobotoFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = Color(0xFF1A1B23),
                        lineHeight = 16.sp
                    )
                }
            }
        }
    }
}

// ============================================================================
// SEGMENTED PROGRESS BAR
// ============================================================================

@Composable
private fun SegmentedProgressBar(
    progress: Float,
    segments: Int,
    isTransferring: Boolean = false,
    isCloud: Boolean = false,
    modifier: Modifier = Modifier
) {
    val filledSegments = (progress * segments).toInt()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        for (i in 0 until segments) {
            val baseColor = when {
                isCloud -> {
                    // Smooth gradient from Cloudflare signature orange (#F38020) to (#FAAD3F)
                    val t = if (segments > 1) i.toFloat() / (segments - 1).toFloat() else 0f
                    Color(
                        red = 0.953f + (0.980f - 0.953f) * t,
                        green = 0.502f + (0.678f - 0.502f) * t,
                        blue = 0.125f + (0.247f - 0.125f) * t
                    )
                }
                isTransferring -> Color(0xFF34C759) // Green meter for local Wi-Fi transfer
                else -> Color(0xFF0A84FF)
            }
            val segColor by androidx.compose.animation.animateColorAsState(
                targetValue = if (i < filledSegments) baseColor.copy(alpha = 0.9f) else baseColor.copy(alpha = 0.2f),
                animationSpec = tween(durationMillis = if (isCloud) 650 else 220),
                label = "seg_color_$i"
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(4.dp))
                    .background(segColor)
            )
        }
    }
}

// ============================================================================
// SYNC TOGGLE CARD (2x2 grid item)
// ============================================================================

@Composable
private fun SyncToggleCard(
    title: String,
    subtitle: String,
    iconResId: Int,
    isChecked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    GlassCard(modifier = modifier) {
        Column(
            modifier = Modifier.padding(17.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                val view = LocalView.current
                val iconAlpha by animateFloatAsState(
                    targetValue = if (isChecked) 1f else 0.55f,
                    animationSpec = tween(180),
                    label = "sync_icon_alpha"
                )
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .graphicsLayer { alpha = iconAlpha }
                        .shadow(
                            elevation = 1.dp,
                            shape = RoundedCornerShape(12.dp),
                            spotColor = Color.Black.copy(alpha = 0.05f),
                            ambientColor = Color.Transparent
                        )
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.9f))
                        .border(
                            width = 1.dp,
                            color = Color.White.copy(alpha = 0.5f),
                            shape = RoundedCornerShape(12.dp)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    HomeSvgIcon(
                        rawResId = iconResId,
                        modifier = Modifier.size(16.dp),
                        colorFilter = ColorFilter.tint(Color(0xFF2E4FCF))
                    )
                }
                Switch(
                    checked = isChecked,
                    onCheckedChange = {
                        HapticUtil.performToggleHaptic(view)
                        onCheckedChange(it)
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = Color(0xFF0A84FF),
                        checkedBorderColor = Color.Transparent,
                        uncheckedThumbColor = Color.White,
                        uncheckedTrackColor = Color(0xFFDAD9E4),
                        uncheckedBorderColor = Color.Transparent
                    )
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    fontFamily = RobotoFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    color = Color(0xFF1A1B23),
                    lineHeight = 24.sp
                )
                Text(
                    text = subtitle,
                    fontFamily = RobotoFontFamily,
                    fontSize = 12.sp,
                    color = Color(0xFF444654),
                    lineHeight = 16.sp
                )
            }
        }
    }
}

// ============================================================================
// QUICK ACTIONS CARD (bento row of 4 icons)
// ============================================================================

@Composable
private fun QuickActionsCard(
    onSendTest: () -> Unit,
    onSendFile: () -> Unit,
    onHotspot: () -> Unit,
    onRepair: () -> Unit
) {
    GlassCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(21.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            QuickActionButton(label = "Send Test", iconResId = R.raw.sendtest, onClick = onSendTest)
            QuickActionButton(label = "Send File", iconResId = R.raw.sendfile, onClick = onSendFile)
            QuickActionButton(label = "Hotspot", iconResId = R.raw.hotspot, onClick = onHotspot)
            QuickActionButton(label = "Repair", iconResId = R.raw.repair, onClick = onRepair)
        }
    }
}

@Composable
private fun QuickActionButton(
    label: String,
    iconResId: Int,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.tactileClickable(
            pressedScale = 0.93f,
            haptic = HapticKind.VIRTUAL_KEY,
            onClick = onClick
        )
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .shadow(
                    elevation = 1.dp,
                    shape = RoundedCornerShape(16.dp),
                    spotColor = Color.Black.copy(alpha = 0.05f),
                    ambientColor = Color.Transparent
                )
                .clip(RoundedCornerShape(16.dp))
                .background(Color.White.copy(alpha = 0.9f))
                .border(
                    width = 1.dp,
                    color = Color.White.copy(alpha = 0.4f),
                    shape = RoundedCornerShape(16.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            HomeSvgIcon(rawResId = iconResId, modifier = Modifier.size(20.dp))
        }
        Text(
            text = label,
            fontFamily = RobotoFontFamily,
            fontSize = 11.sp,
            color = Color(0xFF444654),
            textAlign = TextAlign.Center,
            lineHeight = 13.75.sp
        )
    }
}

// ============================================================================
// RECENT SYNCS CARD
// ============================================================================

@Composable
fun RecentSyncsCard(recentSyncs: List<RecentSyncItem>) {
    GlassCard {
        Column(
            modifier = Modifier.padding(21.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Recent Syncs",
                    fontFamily = RobotoFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 24.sp,
                    color = Color(0xFF204399),
                    lineHeight = 32.sp
                )
                Text(text = "→", fontSize = 18.sp, color = Color(0xFF204399))
            }
            Column {
                recentSyncs.forEachIndexed { index, item ->
                    RecentSyncRow(item = item)
                    if (index < recentSyncs.size - 1) {
                        HorizontalDivider(
                            color = Color.White.copy(alpha = 0.4f),
                            modifier = Modifier.padding(vertical = 1.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RecentSyncRow(item: RecentSyncItem) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .shadow(
                    elevation = 1.dp,
                    shape = RoundedCornerShape(16.dp),
                    spotColor = Color.Black.copy(alpha = 0.03f),
                    ambientColor = Color.Transparent
                )
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFFF2F1F8)),
            contentAlignment = Alignment.Center
        ) {
            HomeSvgIcon(rawResId = item.iconResId, modifier = Modifier.size(18.dp))
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = item.content,
                fontFamily = RobotoFontFamily,
                fontSize = 16.sp,
                color = Color(0xFF1A1B23),
                lineHeight = 24.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row {
                Text(text = item.direction, fontFamily = RobotoFontFamily, fontSize = 14.sp, color = Color(0xFF444654), lineHeight = 20.sp)
                Text(text = " · ", fontFamily = RobotoFontFamily, fontSize = 14.sp, color = Color(0xFF444654), lineHeight = 20.sp)
                Text(text = item.timeAgo, fontFamily = RobotoFontFamily, fontSize = 14.sp, color = Color(0xFF444654), lineHeight = 20.sp)
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Box(
            modifier = Modifier
                .size(12.dp)
                .clip(CircleShape)
                .background(if (item.isSuccess) Color(0xFF34C759) else Color(0xFFFF3B30))
        )
    }
}

// ============================================================================
// SVG ICON HELPER
// ============================================================================

@Composable
private fun HomeSvgIcon(
    rawResId: Int,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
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
        contentScale = ContentScale.Fit,
        colorFilter = colorFilter,
        modifier = modifier
    )
}

// ============================================================================
// PREVIEW
// ============================================================================

@Preview(showBackground = true)
@Composable
private fun NewHomeScreenPreview() {
    ClipSyncTheme {
        NewHomeScreen()
    }
}
