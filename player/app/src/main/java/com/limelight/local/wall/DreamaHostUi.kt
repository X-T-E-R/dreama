package com.limelight.local.wall

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.limelight.R
import com.limelight.local.dreamahost.DreamaProtocol
import com.limelight.local.dreamahost.app.DreamaHostDirectory
import com.limelight.local.dreamahost.app.DreamaPairState
import com.limelight.local.dreamahost.app.messageRes
import com.limelight.local.stream.DreamaHostCard
import com.limelight.local.stream.PhoneInputServer
import com.limelight.local.stream.UserFacingError

/**
 * The Dreama Host (Mac) section of the cast page: a header, one card per Mac, and an "add by address" card.
 * Kept out of CastScreen so the PC streaming section there stays as it is.
 */
fun LazyListScope.dreamaHostSection(
    cards: List<DreamaHostCard>,
    onOpen: (DreamaHostCard) -> Unit,
    onMore: (DreamaHostCard) -> Unit,
    onAdd: () -> Unit,
) {
    item("dreama-header") {
        Row(
            Modifier.padding(start = Wall.Margin, end = Wall.Margin, top = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(stringResource(R.string.dreama_section_title), style = WallType.Head)
            Text(stringResource(R.string.dreama_section_subtitle), style = WallType.Caption, color = Wall.Text2)
        }
    }
    item("dreama-cards") {
        LazyRow(
            Modifier.padding(top = 20.dp).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = Wall.Margin),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            items(cards, key = { "dreama:" + it.key }) { card ->
                DreamaHostCardView(card, onClick = { onOpen(card) }, onMore = { onMore(card) })
            }
            item("dreama-add") {
                OptionTile(
                    title = stringResource(R.string.dreama_add_mac),
                    sub = stringResource(R.string.dreama_add_mac_sub),
                    icon = WallIcons.Plus,
                    onClick = onAdd,
                    modifier = Modifier.size(368.dp, 96.dp),
                    iconSize = 32.dp,
                    horizontal = true,
                )
            }
        }
    }
}

@Composable
private fun DreamaHostCardView(card: DreamaHostCard, onClick: () -> Unit, onMore: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(source)
    val scale by animateFloatAsState(if (hovered) 1.03f else 1f, tween(140, easing = Wall.Ease), label = "mac-s")
    val bg by animateColorAsState(if (hovered) Wall.SurfaceHi else Wall.Surface, tween(140), label = "mac-bg")
    val dimmed = card.address == null
    val status = when {
        card.versionMismatch -> stringResource(R.string.dreama_card_version)
        card.address == null -> stringResource(R.string.dreama_card_offline)
        card.needsRepair -> stringResource(R.string.dreama_card_needs_repair)
        card.paired && card.online -> stringResource(R.string.dreama_card_paired)
        card.paired -> stringResource(R.string.dreama_card_paired_manual)
        card.online -> stringResource(R.string.dreama_card_unpaired)
        else -> stringResource(R.string.dreama_card_manual)
    }
    Row(
        Modifier
            .width(384.dp)
            .height(96.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (dimmed) 0.72f else 1f
            }
            .clip(RoundedCornerShape(Wall.Radius))
            .background(bg)
            .ray(source, onClick)
            .padding(start = 24.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Icon(WallIcons.Computer, null, Modifier.size(36.dp), tint = if (card.online) Wall.Text else Wall.Text3)
        Column(Modifier.weight(1f)) {
            Text(card.name, style = WallType.Label, color = if (dimmed) Wall.Text2 else Wall.Text,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(status, style = WallType.Caption.copy(fontSize = 20.sp, lineHeight = 26.sp),
                color = if (card.versionMismatch) Wall.Danger else if (hovered) Wall.Text else Wall.Text2,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val moreSource = remember { MutableInteractionSource() }
        val moreHover by rememberRayHover(moreSource)
        Box(
            Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(if (moreHover) Wall.FillHi else Wall.Surface.copy(alpha = 0f))
                .ray(moreSource, onMore),
            contentAlignment = Alignment.Center,
        ) {
            Icon(WallIcons.More, stringResource(R.string.stream_more_actions), Modifier.size(26.dp), tint = Wall.Text2)
        }
    }
}

/** The overlays the section needs: adding by address, the card menu, and pairing (PIN, progress, failure). */
@Composable
fun DreamaHostOverlays(
    pair: DreamaPairState,
    showAdd: Boolean,
    onAddDismiss: () -> Unit,
    lanIp: String?,
    menuFor: DreamaHostCard?,
    onMenuDismiss: () -> Unit,
) {
    val context = LocalContext.current
    if (showAdd) {
        val invalid = stringResource(R.string.dreama_manual_invalid)
        val invalidBody = stringResource(R.string.dreama_manual_hint)
        PhoneInputSheet(
            mode = PhoneInputServer.Mode.ADD_COMPUTER,
            lanIp = lanIp,
            onSubmit = { text ->
                if (DreamaHostDirectory.addManual(context, text)) null
                else UserFacingError(invalid, invalidBody, retryable = true)
            },
            onDismiss = onAddDismiss,
        )
    }
    menuFor?.let { card ->
        DreamaSheet(onDismiss = onMenuDismiss) {
            Text(card.name, style = WallType.Head)
            card.address?.let { Text("$it:${card.port}", style = WallType.Caption, color = Wall.Text3) }
            Spacer(Modifier.height(10.dp))
            if (card.address != null) {
                ListRow(
                    stringResource(if (card.paired && !card.needsRepair) R.string.dreama_action_connect
                    else R.string.dreama_action_pair),
                    lead = WallIcons.Play,
                ) {
                    onMenuDismiss()
                    DreamaHostDirectory.open(context, card)
                }
            }
            if (card.paired || card.manualKey != null) {
                ListRow(stringResource(R.string.dreama_action_forget), lead = WallIcons.Trash) {
                    onMenuDismiss()
                    DreamaHostDirectory.forget(context, card)
                }
            }
            ListRow(stringResource(R.string.action_cancel), onClick = onMenuDismiss)
        }
    }
    when (pair) {
        DreamaPairState.Idle -> Unit
        is DreamaPairState.Connecting -> DreamaSheet(onDismiss = {}) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                WallSpinner()
                Text(stringResource(R.string.dreama_pin_connecting, pair.name), style = WallType.Head)
            }
            Spacer(Modifier.height(16.dp))
            WallButton(stringResource(R.string.action_cancel), { DreamaHostDirectory.cancelPairing() })
        }
        is DreamaPairState.NeedPin -> PinKeypadSheet(pair)
        is DreamaPairState.Failed -> DreamaSheet(onDismiss = { DreamaHostDirectory.dismissFailure() }) {
            Notice(stringResource(pair.kind.messageRes()), WallIcons.Alert, danger = true)
            Spacer(Modifier.height(16.dp))
            WallButton(stringResource(R.string.action_close), { DreamaHostDirectory.dismissFailure() },
                kind = ButtonKind.Primary)
        }
    }
}

@Composable
private fun DreamaSheet(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Wall.Scrim)
            .clickable(remember { MutableInteractionSource() }, indication = null) { onDismiss() },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .width(640.dp)
                .shadow(40.dp, RoundedCornerShape(Wall.RadiusXl))
                .clip(RoundedCornerShape(Wall.RadiusXl))
                .background(Wall.Sheet)
                .clickable(remember { MutableInteractionSource() }, indication = null) {}
                .padding(horizontal = 44.dp, vertical = 36.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            content()
        }
    }
}

/** Six digits typed with the controller: the Mac shows the PIN in its menu bar. */
@Composable
private fun PinKeypadSheet(state: DreamaPairState.NeedPin) {
    var digits by remember(state) { mutableStateOf("") }
    // Always six digits (the session refuses any other PAIR_READY.digits), from the one shared constant.
    val length = DreamaProtocol.PIN_DIGITS
    DreamaSheet(onDismiss = {}) {
        Text(stringResource(R.string.dreama_pin_title), style = WallType.Head)
        Text(stringResource(R.string.dreama_pin_sub, state.name), style = WallType.Body, color = Wall.Text2)
        if (state.wrongBefore) {
            Notice(stringResource(R.string.dreama_pin_wrong), WallIcons.Alert, danger = true)
        }
        Text(
            (0 until length).joinToString(" ") { i -> if (i < digits.length) digits[i].toString() else "_" },
            style = WallType.Display.copy(fontSize = 64.sp, lineHeight = 72.sp, fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum"),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
        )
        val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("⌫", "0", "OK"))
        for (row in rows) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (key in row) {
                    val enabled = when (key) {
                        "⌫" -> digits.isNotEmpty()
                        "OK" -> digits.length == length
                        else -> digits.length < length
                    }
                    WallButton(
                        text = if (key == "OK") stringResource(R.string.action_confirm) else key,
                        onClick = {
                            when (key) {
                                "⌫" -> digits = digits.dropLast(1)
                                "OK" -> DreamaHostDirectory.submitPin(digits)
                                else -> digits += key
                            }
                        },
                        modifier = Modifier.weight(1f),
                        kind = if (key == "OK") ButtonKind.Primary else ButtonKind.Plain,
                        enabled = enabled,
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        WallButton(stringResource(R.string.action_cancel), { DreamaHostDirectory.cancelPairing() },
            kind = ButtonKind.Ghost)
    }
}
