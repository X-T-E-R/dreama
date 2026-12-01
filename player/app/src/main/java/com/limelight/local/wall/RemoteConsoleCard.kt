package com.limelight.local.wall

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.limelight.R
import com.limelight.local.remote.RemoteConsoleDiscovery
import com.limelight.local.stream.QrCodeMatrix

/**
 * Persistent headset discovery card for the `:9978` smartphone web console.
 * Renders the LAN URL, 4-digit PIN, and scannable QR code when running, or a graceful Wi-Fi
 * guidance state when offline.
 */
@Composable
internal fun RemoteConsoleDiscoveryCard(
    discovery: RemoteConsoleDiscovery,
    onOpenQrDialog: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val activeUrl = discovery.url?.takeIf { discovery.running && it.isNotBlank() }
    val activePin = discovery.pin?.takeIf { discovery.running && it.isNotBlank() }
    val qrMatrix = remember(activeUrl) {
        activeUrl?.let { runCatching { QrCodeMatrix.encode(it) }.getOrNull() }
    }
    val interaction = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(interaction)
    val bg by animateColorAsState(
        if (hovered && activeUrl != null) Wall.SurfaceHi else Wall.Surface,
        tween(120),
        label = "remote-card-bg",
    )
    val borderColor = if (activeUrl != null) {
        Wall.Accent.copy(alpha = if (hovered) 0.55f else 0.28f)
    } else {
        Color.White.copy(alpha = 0.08f)
    }
    val shape = RoundedCornerShape(20.dp)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .border(1.5.dp, borderColor, shape)
            .then(
                if (activeUrl != null) Modifier.ray(interaction, onOpenQrDialog)
                else Modifier,
            )
            .padding(horizontal = 28.dp, vertical = if (compact) 20.dp else 24.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        if (!compact && qrMatrix != null) {
            QrCodeView(
                matrix = qrMatrix,
                size = 112.dp,
            )
        } else {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (activeUrl != null) Wall.Accent.copy(alpha = 0.16f) else Wall.Fill),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = WallIcons.Phone,
                    contentDescription = null,
                    modifier = Modifier.size(30.dp),
                    tint = if (activeUrl != null) Wall.Accent else Wall.Text2,
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.remote_card_title),
                    style = WallType.Label.copy(fontWeight = FontWeight.SemiBold),
                    color = Wall.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (activeUrl != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(Wall.Accent.copy(alpha = 0.18f))
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.remote_qr_badge, discovery.port),
                            style = WallType.Caption.copy(fontSize = 20.sp, lineHeight = 24.sp),
                            color = Wall.Accent,
                            maxLines = 1,
                        )
                    }
                }
            }

            if (activeUrl != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(
                        text = activeUrl,
                        style = WallType.Body.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight.Medium),
                        color = Wall.Text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (activePin != null) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(Wall.Bg)
                                .padding(horizontal = 14.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.remote_card_pin_fmt, activePin),
                                style = WallType.Caption.copy(
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 2.sp,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = Wall.Accent,
                                maxLines = 1,
                            )
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.remote_card_sub_ready),
                    style = WallType.Caption,
                    color = Wall.Text2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Text(
                    text = stringResource(R.string.remote_card_sub_offline),
                    style = WallType.Caption,
                    color = Wall.Text2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (activeUrl != null) {
            WallButton(
                text = stringResource(R.string.remote_card_open_qr),
                onClick = onOpenQrDialog,
                icon = WallIcons.Phone,
                kind = ButtonKind.Plain,
                small = true,
            )
        }
    }
}

/**
 * Full-size QR pairing dialog for the persistent `:9978` smartphone web console.
 */
@Composable
internal fun RemoteConsoleQrDialog(
    discovery: RemoteConsoleDiscovery,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val activeUrl = discovery.url?.takeIf { discovery.running && it.isNotBlank() }
    val activePin = discovery.pin?.takeIf { discovery.running && it.isNotBlank() }
    val qrMatrix = remember(activeUrl) {
        activeUrl?.let { runCatching { QrCodeMatrix.encode(it) }.getOrNull() }
    }

    LibraryModalSheet(
        title = stringResource(R.string.remote_qr_title),
        subtitle = stringResource(R.string.remote_qr_step),
        width = 840.dp,
        onDismiss = onDismiss,
    ) { firstItemFocus ->
        if (activeUrl != null && qrMatrix != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(36.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                QrCodeView(matrix = qrMatrix, size = 228.dp)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Wall.Radius))
                            .background(Wall.Surface)
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                    ) {
                        Text(
                            text = activeUrl,
                            style = WallType.Body.copy(fontFeatureSettings = "tnum"),
                            color = Wall.Text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (activePin != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.phone_input_code_label),
                                style = WallType.Caption,
                                color = Wall.Text2,
                            )
                            Text(
                                text = activePin,
                                style = WallType.Title.copy(
                                    fontSize = 40.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 6.sp,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = Wall.Accent,
                            )
                        }
                    }
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp)
                    .clip(RoundedCornerShape(Wall.Radius))
                    .background(Wall.Surface)
                    .padding(24.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Notice(
                    text = stringResource(R.string.remote_card_sub_offline),
                    icon = WallIcons.Wifi,
                    danger = false,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            WallButton(
                text = stringResource(R.string.action_close),
                onClick = onDismiss,
                kind = ButtonKind.Primary,
                small = true,
                modifier = Modifier,
            )
        }
    }
}
