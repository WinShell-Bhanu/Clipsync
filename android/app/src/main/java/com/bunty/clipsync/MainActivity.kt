package com.bunty.clipsync


import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import java.io.File
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.saveable.rememberSaveable


import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.layout.Box

/** Sole Activity hosting the Compose NavHost and shared [MeshBackground]. */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val isPaired = DeviceManager.isPaired(this)
        val startDestination = if (isPaired) "homescreen" else "landing"

        // Refresh the FCM token on launch so the Mac can reach this device in hybrid mode.
        if (isPaired && DeviceManager.getSyncMode(this) == "hybrid") {
            lifecycleScope.launch(Dispatchers.IO) {
                FCMTokenManager.registerFCMToken(this@MainActivity)
            }
        }

        val showUpdateDialog = intent.getBooleanExtra("show_update_dialog", false)
        handleInstallIntent(intent)

        setContent {
            ClipSyncTheme {
                val scale = remember { Animatable(0.95f) }
                val alpha = remember { Animatable(0f) }

                LaunchedEffect(Unit) {
                    launch {
                        alpha.animateTo(1f, animationSpec = tween(500))
                    }
                    launch {
                        scale.animateTo(1f, animationSpec = tween(500))
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(alpha.value)
                        .scale(scale.value)
                ) {
                    ClipSyncNavigation(
                        startDestination = startDestination,
                        showUpdateDialogOnStart = showUpdateDialog
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleInstallIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        ensureMacPushReceiver()
        LocalSyncManager.reconcileAwaitingChoiceUi(this)
    }

    private fun handleInstallIntent(intent: Intent?) {
        val installReadyApk = intent?.getBooleanExtra("install_ready_apk", false) == true
        if (installReadyApk && AppUpdateInstaller.hasReadyApk(this)) {
            AppUpdateInstaller.installReadyApk(this)
            AppUpdateInstaller.clearReadyApk(this)
        }
    }

    private fun ensureMacPushReceiver() {
        MacPushForegroundService.startIfNeeded(this)
    }

}

@Composable
fun ClipSyncNavigation(startDestination: String, showUpdateDialogOnStart: Boolean = false) {
    val navController = rememberNavController()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var isPulsing by rememberSaveable { mutableStateOf(false) }
    var isAppVisible by rememberSaveable { mutableStateOf(true) }
    var homeTabKey by rememberSaveable { mutableStateOf("home") }

    val currentBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = currentBackStackEntry?.destination?.route ?: startDestination
    val bgTransitionKey = if (currentRoute == "homescreen") "homescreen:$homeTabKey" else currentRoute

    LaunchedEffect(isPulsing) {
        if (isPulsing) {
            delay(500)
            isPulsing = false
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START,
                Lifecycle.Event.ON_RESUME -> isAppVisible = true

                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP -> isAppVisible = false

                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    MeshBackground(
        modifier = Modifier.fillMaxSize(),
        transitionKey = bgTransitionKey,
        onPulse = isPulsing,
        isPaused = !isAppVisible
    ) {
        NavHost(
            navController = navController,
            startDestination = startDestination
        ) {
            composable("landing") {
                LandingScreen(
                    onGetStartedClick = {
                        isPulsing = true
                        navController.navigate("syncmode")
                    }
                )
            }

            composable("landing2") {
                LandingPage2(
                    onGetStartedClick = {
                        isPulsing = true
                        navController.navigate("syncmode")
                    }
                )
            }

            composable("syncmode") {
                val context = navController.context
                SyncModeScreen(
                    onModeSelected = { mode ->
                        DeviceManager.setSyncMode(context, mode)
                        navController.navigate("bluetooth") {
                            popUpTo("syncmode") { inclusive = false }
                        }
                    }
                )
            }

            composable("bluetooth") {
                BluetoothScreen(
                    onPermissionsGranted = {
                        navController.navigate("pairing") {
                            popUpTo("bluetooth") { inclusive = false }
                        }
                    }
                )
            }

            composable("pairing") {
                val context = navController.context
                PairingPage(
                    onConnected = {
                        val syncMode = DeviceManager.getSyncMode(context)
                        android.util.Log.i(
                            "MainActivity",
                            BlePairingLog.format(
                                event = "PAIRING_NAVIGATION_TRIGGERED",
                                sid = DeviceManager.getPairingId(context),
                                state = "Paired($syncMode)",
                                ok = true,
                                error = "destination=connection"
                            )
                        )
                        navController.navigate("connection") {
                            launchSingleTop = true
                            popUpTo(0) { inclusive = true }
                        }
                    },
                    onCancel = {
                        navController.popBackStack()
                    }
                )
            }

            composable("connection") {
                ConnectionPage(
                    onContinue = {
                        navController.navigate("permission") {
                            popUpTo("connection") { inclusive = true }
                        }
                    },
                    onUnpair = {
                        DeviceManager.clearPairing(navController.context)
                        navController.navigate("landing") {
                            popUpTo(0) { inclusive = true }
                        }
                    }
                )
            }

            composable("permission") {
                PermissionPageScreen(
                    onFinishSetup = {
                        navController.navigate("homescreen") {
                            popUpTo("permission") { inclusive = true }
                        }
                    }
                )
            }

            composable("homescreen") {
                NewHomeScreen(
                    onRepairClick = {
                        navController.navigate("diagnostics")
                    },
                    onPairingReset = {
                        navController.navigate("landing") {
                            popUpTo(0) { inclusive = true }
                        }
                    },
                    onTabChanged = { tabKey ->
                        homeTabKey = tabKey
                    }
                )
            }

            composable("diagnostics") {
                DiagnosticConsoleScreen(
                    onContinueToRepair = {
                        DeviceManager.clearPairing(navController.context)
                        navController.navigate("bluetooth") {
                            popUpTo(0) { inclusive = true }
                        }
                    },
                    onCancel = { navController.popBackStack() }
                )
            }
        }
    }
}
