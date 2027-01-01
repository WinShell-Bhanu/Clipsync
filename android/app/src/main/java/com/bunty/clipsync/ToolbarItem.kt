package com.bunty.clipsync

import androidx.compose.ui.graphics.vector.ImageVector

data class ToolbarItem(
    val lottieResId: Int? = null,
    val label: String,
    val onClick: () -> Unit,
    val hasBadge: Boolean = false,
    val iconVector: ImageVector? = null
)
