package com.bunty.clipsync

import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.decode.SvgDecoder
import coil.request.ImageRequest

// Scoped to Settings only so Home and History keep Theme.kt's original RobotoFontFamily untouched.
@OptIn(ExperimentalTextApi::class)
val SettingsRobotoFontFamily = FontFamily(
    Font(R.font.roboto_regular, FontWeight.Normal),
    Font(R.font.roboto_medium, FontWeight.Medium),
    Font(
        resId = R.font.roboto_variable,
        weight = FontWeight.SemiBold,
        variationSettings = FontVariation.Settings(FontVariation.weight(600))
    ),
    Font(
        resId = R.font.roboto_bold,
        weight = FontWeight.Bold,
        variationSettings = FontVariation.Settings(FontVariation.weight(700))
    ),
    Font(R.font.roboto_black, FontWeight.Black)
)

// Central design tokens extracted from Figma node 379:7 (1084x6276, scaled ~2.63x -> dp/sp).
// Keeping them here avoids repeating magic hex numbers across individual cards.
object SettingsColors {
    val TitleWhite = Color(0xFFFFFFFF)
    val SectionHeader = Color(0xFF4D5269)

    val CardGlass80 = Color(0xCCFFFFFF) // 80% white: quota card & inner tracks
    val CardGlass60 = Color(0x99FFFFFF) // 60% white: standard setting cards
    val PermissionRowBg = Color(0xB3FFFFFF) // 70% white: rows inside Fix Permissions

    val IconTileTint = Color(0xFFD1D9F8) // Standard icon tiles, active segment pill, DEFAULT badge
    val PermissionIconTileBg = Color(0xFFDCE3FC)
    val IconBlue = Color(0xFF2E4FCF)

    val PrimaryBlue = Color(0xFF007AFF) // Fix, Change Folder, Check for Updates buttons
    val ToggleBlue = Color(0xFF0A84FF) // Checked switch track (matches ActionBlue in Theme.kt)

    val BodyBlack = Color(0xFF000000)
    val SubtitleDark = Color(0xA8000000) // ~66% black
    val MutedText = Color(0xFF626263) // Quota countdown text
    val SegmentedText = Color(0xFF4C4F7B)
    val DividerGray = Color(0xFF7F8389)

    val ErrorRed = Color(0xFFCF4040)
    val ErrorRedBorder = Color(0x80CF4040)
    val DestructiveRed = Color(0xE6DF282A) // 90% red for Reset thumb & Clear History button
    val DestructiveText = Color(0xFFD32728)

    val ResetTrackBg = Color(0xFFD4D9FC)
    val ResetTrackInnerGlow = Color(0xFFBAC3FD)
    val ResetChevron = Color(0xFFA5A6EB)

    val QuotaFill = Color(0xFFF4CBB0)
    val QuotaTrack = Color(0xFFB7BADF)
    val QuotaPillBg = Color(0x5791ACFD)
    val QuotaPillText = Color(0xFF575757)

    val SupportTrackBg = Color(0x66F2DC4F)
    val SupportGlow = Color(0x80FFDD00)
    val SupportText = Color(0xFF46422A)
    val SupportChevron = Color(0xFFA79F35)

    val VersionLabel = Color(0xFF434657)
    val WhiteBorderSoft = Color(0x66FFFFFF) // 40% white subtle border
}

object SettingsDimens {
    val ScreenHorizontalPadding = 16.dp
    val CardSpacing = 12.dp
    val SectionTopSpacing = 24.dp
    val SectionHeaderBottomSpacing = 10.dp

    val QuotaCardRadius = 22.dp
    val PermissionCardRadius = 22.dp
    val SettingCardRadius = 30.dp
    val PermissionRowRadius = 17.dp
    val IconTileRadius = 18.dp
    val PermissionIconTileRadius = 11.dp
}

// Screen title matching Home / History typography and soft shadow in NewHomeScreen.kt.
@Composable
fun SettingsScreenTitle(
    text: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = text,
        textAlign = TextAlign.Start,
        fontSize = 48.sp,
        fontFamily = SettingsRobotoFontFamily,
        fontWeight = FontWeight.Bold,
        color = SettingsColors.TitleWhite,
        letterSpacing = (-0.03).em,
        style = TextStyle(
            shadow = Shadow(
                color = Color.Black.copy(alpha = 0.27f),
                offset = Offset(0f, 4f),
                blurRadius = 42.3f
            )
        ),
        modifier = modifier
    )
}

@Composable
fun SettingsSectionHeader(
    text: String,
    isBold: Boolean = true,
    modifier: Modifier = Modifier
) {
    Text(
        text = text,
        fontFamily = SettingsRobotoFontFamily,
        fontWeight = if (isBold) FontWeight.Bold else FontWeight.Medium,
        fontSize = 15.sp,
        color = SettingsColors.SectionHeader,
        letterSpacing = (-0.03).em,
        modifier = modifier.padding(
            start = 6.dp,
            top = SettingsDimens.SectionTopSpacing,
            bottom = SettingsDimens.SectionHeaderBottomSpacing
        )
    )
}

// Frosted white card container reused by every section on the Settings page.
@Composable
fun SettingsGlassCard(
    modifier: Modifier = Modifier,
    backgroundColor: Color = SettingsColors.CardGlass60,
    shape: Shape = RoundedCornerShape(SettingsDimens.SettingCardRadius),
    borderColor: Color = SettingsColors.WhiteBorderSoft,
    elevation: Dp = 6.dp,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .shadow(
                elevation = elevation,
                shape = shape,
                ambientColor = Color.Black.copy(alpha = 0.04f),
                spotColor = Color.Black.copy(alpha = 0.04f)
            )
            .clip(shape)
            .background(backgroundColor)
            .border(width = 1.dp, color = borderColor, shape = shape),
        content = content
    )
}

// Rounded square or circular tinted box that holds each card's Material Symbol SVG.
@Composable
fun SettingsIconTile(
    rawResId: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tileSize: Dp = 54.dp,
    iconSize: Dp = 30.dp,
    tileColor: Color = SettingsColors.IconTileTint,
    cornerRadius: Dp = SettingsDimens.IconTileRadius
) {
    Box(
        modifier = modifier
            .size(tileSize)
            .clip(RoundedCornerShape(cornerRadius))
            .background(tileColor),
        contentAlignment = Alignment.Center
    ) {
        SettingsSvgIcon(
            rawResId = rawResId,
            contentDescription = contentDescription,
            modifier = Modifier.size(iconSize)
        )
    }
}

// Respects Android's system "Remove animations" accessibility toggle (ANIMATOR_DURATION_SCALE == 0).
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) == 0f
        } catch (_: Throwable) {
            false
        }
    }
}

// Reuses the project's existing Coil + SvgDecoder setup (see HistoryScreen.kt / Permissionpage.kt).
// Remember the ImageRequest so recompositions do not rebuild the Coil request every frame.
@Composable
fun SettingsSvgIcon(
    rawResId: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit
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
        modifier = modifier
    )
}
