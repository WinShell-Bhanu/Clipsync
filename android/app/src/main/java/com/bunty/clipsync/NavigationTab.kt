package com.bunty.clipsync

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.ui.graphics.vector.ImageVector

enum class NavigationTab(
    val title: String,
    val lottieResId: Int? = null,
    val iconVector: ImageVector? = null
) {
    HOME("Home", lottieResId = R.raw.nav_dashboard),
    HISTORY("History", lottieResId = R.raw.nav_history),
    SETTINGS("Settings", lottieResId = R.raw.nav_settings, iconVector = Icons.Rounded.Settings)
}
