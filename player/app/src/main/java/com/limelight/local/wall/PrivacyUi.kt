package com.limelight.local.wall

import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.limelight.R
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.SourceKind
import com.limelight.local.privacy.PinCheckResult
import com.limelight.local.privacy.PinPolicy
import com.limelight.local.privacy.SourcePrivacy
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A protected source that is listed but closed: what its locked tile may show. */
data class LockedSourceTile(val sourceId: String, val name: String, val kind: SourceKind)

/** Why the 隐私密码 is asked for although the session may be open: the sheet's line. */
enum class PinReason(@StringRes val body: Int) {
    DISABLE_LOCK(R.string.privacy_pin_reason_disable_lock),
    UNHIDE(R.string.privacy_pin_reason_unhide),
    DELETE(R.string.privacy_pin_reason_delete),
    UNINSTALL(R.string.privacy_pin_reason_uninstall),
    PROTECT(R.string.privacy_pin_reason_protect),
}

/** What the 隐私密码 sheet is open for. */
sealed interface PrivacyPrompt {
    /** Opens the session for [sourceIds] (or for [reason]); [onDone] runs once it is open. */
    class Unlock(val sourceIds: Set<String>, val reason: PinReason?, val onDone: () -> Unit) : PrivacyPrompt

    /** Checks the PIN without opening the session: the actions that always ask for it. */
    class Verify(val reason: PinReason, val onDone: () -> Unit) : PrivacyPrompt

    /** The first 需要密码: choose the PIN, twice. */
    class Create(val onDone: () -> Unit) : PrivacyPrompt

    /** 设置 › 隐私 › 修改密码. */
    data object Change : PrivacyPrompt

    /** 忘记密码: the destructive reset, behind its own confirmation. */
    data object Forgot : PrivacyPrompt
}

internal fun sourceKindIcon(kind: SourceKind): ImageVector = when (kind) {
    SourceKind.LOCAL -> WallIcons.Headset
    SourceKind.WEBDAV -> WallIcons.Cloud
    SourceKind.PLUGIN -> WallIcons.Server
    SourceKind.SMB -> WallIcons.Folder
}

@Composable
fun PrivacyPromptHost(model: WallModel, nav: WallNav, prompt: PrivacyPrompt) {
    when (prompt) {
        PrivacyPrompt.Forgot -> ForgotPinSheet(model, nav)
        // A new prompt starts over: no digits or step carried across
        else -> androidx.compose.runtime.key(prompt) { PinSheet(model, nav, prompt) }
    }
}

private enum class PinStep { ENTER, CONFIRM, CURRENT, NEW, CONFIRM_NEW }

@Composable
private fun PinSheet(model: WallModel, nav: WallNav, prompt: PrivacyPrompt) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val privacy by model.privacy.collectAsState()

    var step by remember { mutableStateOf(if (prompt is PrivacyPrompt.Change) PinStep.CURRENT else PinStep.ENTER) }
    // Digits live only here, in memory, for as long as the sheet is up
    var digits by remember { mutableStateOf("") }
    var firstPin by remember { mutableStateOf("") }
    var currentPin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var cooldownUntil by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }

    val checksStoredPin = prompt is PrivacyPrompt.Unlock || prompt is PrivacyPrompt.Verify ||
        (prompt is PrivacyPrompt.Change && step == PinStep.CURRENT)
    LaunchedEffect(Unit) {
        if (!checksStoredPin) return@LaunchedEffect
        val remaining = model.privacyCooldownRemainingMs()
        if (remaining > 0L) cooldownUntil = SystemClock.elapsedRealtime() + remaining
    }
    LaunchedEffect(cooldownUntil) {
        now = SystemClock.elapsedRealtime()
        while (now < cooldownUntil) {
            delay(250L)
            now = SystemClock.elapsedRealtime()
        }
    }
    val cooldownLeft = (cooldownUntil - now).coerceAtLeast(0L)
    val coolingDown = checksStoredPin && cooldownLeft > 0L

    fun startCooldown(ms: Long) {
        cooldownUntil = SystemClock.elapsedRealtime() + ms
        now = SystemClock.elapsedRealtime()
        error = null
    }

    /** True when the result lets the flow go on; otherwise the sheet says why. */
    fun accept(result: PinCheckResult): Boolean {
        digits = ""
        when (result) {
            PinCheckResult.Ok -> return true
            is PinCheckResult.Wrong -> if (result.cooldownMs > 0L) {
                startCooldown(result.cooldownMs)
            } else {
                error = if (result.attemptsLeft in 1..3) {
                    context.getString(R.string.privacy_pin_wrong_left, result.attemptsLeft)
                } else {
                    context.getString(R.string.privacy_pin_wrong)
                }
            }
            is PinCheckResult.CoolingDown -> startCooldown(result.remainingMs)
            PinCheckResult.NoPin -> error = context.getString(R.string.privacy_pin_no_pin)
            // Right PIN, but the session locked while it was checked: it stays locked, try again
            PinCheckResult.Interrupted -> error = context.getString(R.string.privacy_pin_interrupted)
        }
        return false
    }

    fun finish(then: () -> Unit) {
        nav.closePrivacyPrompt()
        then()
    }

    fun submit() {
        if (busy || digits.length < PinPolicy.MIN_LENGTH || coolingDown) return
        val entered = digits
        when (prompt) {
            is PrivacyPrompt.Create -> when (step) {
                PinStep.ENTER -> {
                    firstPin = entered
                    digits = ""
                    error = null
                    step = PinStep.CONFIRM
                }
                else -> if (entered != firstPin) {
                    firstPin = ""
                    digits = ""
                    error = context.getString(R.string.privacy_pin_mismatch)
                    step = PinStep.ENTER
                } else {
                    busy = true
                    scope.launch {
                        val ok = try {
                            model.createPrivacyPin(entered)
                        } finally {
                            busy = false
                        }
                        digits = ""
                        firstPin = ""
                        if (ok) {
                            nav.toast(context.getString(R.string.privacy_pin_created_toast))
                            finish(prompt.onDone)
                        } else {
                            error = context.getString(
                                if (model.privacy.value.resetPending) R.string.privacy_reset_running_toast else R.string.privacy_pin_failed,
                            )
                            step = PinStep.ENTER
                        }
                    }
                }
            }
            is PrivacyPrompt.Unlock, is PrivacyPrompt.Verify -> {
                busy = true
                error = null
                scope.launch {
                    val result = try {
                        model.checkPrivacyPin(entered, unlock = prompt is PrivacyPrompt.Unlock)
                    } finally {
                        busy = false
                    }
                    if (accept(result)) {
                        finish(if (prompt is PrivacyPrompt.Unlock) prompt.onDone else (prompt as PrivacyPrompt.Verify).onDone)
                    }
                }
            }
            PrivacyPrompt.Change -> when (step) {
                PinStep.CURRENT -> {
                    busy = true
                    error = null
                    scope.launch {
                        val result = try {
                            model.checkPrivacyPin(entered, unlock = false)
                        } finally {
                            busy = false
                        }
                        if (accept(result)) {
                            currentPin = entered
                            step = PinStep.NEW
                        }
                    }
                }
                PinStep.NEW -> {
                    firstPin = entered
                    digits = ""
                    error = null
                    step = PinStep.CONFIRM_NEW
                }
                else -> if (entered != firstPin) {
                    firstPin = ""
                    digits = ""
                    error = context.getString(R.string.privacy_pin_mismatch)
                    step = PinStep.NEW
                } else {
                    busy = true
                    scope.launch {
                        val result = try {
                            model.changePrivacyPin(currentPin, entered)
                        } finally {
                            busy = false
                        }
                        firstPin = ""
                        if (accept(result)) {
                            currentPin = ""
                            nav.toast(context.getString(R.string.privacy_pin_changed_toast))
                            nav.closePrivacyPrompt()
                        } else {
                            currentPin = ""
                            step = PinStep.CURRENT
                        }
                    }
                }
            }
            PrivacyPrompt.Forgot -> Unit
        }
    }

    val title: String
    val body: String
    var note: String? = null
    var submitLabel = stringResource(R.string.privacy_pin_key_ok)
    when (prompt) {
        is PrivacyPrompt.Create -> if (step == PinStep.ENTER) {
            title = stringResource(R.string.privacy_pin_create_title)
            body = stringResource(R.string.privacy_pin_create_body)
            submitLabel = stringResource(R.string.privacy_pin_key_next)
        } else {
            title = stringResource(R.string.privacy_pin_confirm_title)
            body = stringResource(R.string.privacy_pin_confirm_body)
        }
        is PrivacyPrompt.Unlock -> {
            title = stringResource(R.string.privacy_pin_unlock_title)
            val names = remember(prompt) { prompt.sourceIds.map(model::privacySourceName) }
            body = when {
                prompt.reason != null -> stringResource(prompt.reason.body)
                names.size == 1 -> stringResource(R.string.privacy_pin_unlock_body_one, names.first())
                names.size > 1 -> stringResource(R.string.privacy_pin_unlock_body_many, names.first(), names.size)
                else -> stringResource(R.string.privacy_pin_unlock_note)
            }
            if (prompt.reason == null && names.isNotEmpty()) note = stringResource(R.string.privacy_pin_unlock_note)
        }
        is PrivacyPrompt.Verify -> {
            title = stringResource(R.string.privacy_pin_verify_title)
            body = stringResource(prompt.reason.body)
        }
        PrivacyPrompt.Change -> when (step) {
            PinStep.CURRENT -> {
                title = stringResource(R.string.privacy_pin_change_current_title)
                body = stringResource(R.string.privacy_pin_change_current_body)
                submitLabel = stringResource(R.string.privacy_pin_key_next)
            }
            PinStep.NEW -> {
                title = stringResource(R.string.privacy_pin_change_new_title)
                body = stringResource(R.string.privacy_pin_change_new_body)
                submitLabel = stringResource(R.string.privacy_pin_key_next)
            }
            else -> {
                title = stringResource(R.string.privacy_pin_change_confirm_title)
                body = stringResource(R.string.privacy_pin_confirm_body)
            }
        }
        PrivacyPrompt.Forgot -> return
    }
    val canForget = privacy.pinSet && checksStoredPin

    Box(
        Modifier
            .fillMaxSize()
            .background(Wall.Scrim)
            .clickable(remember { MutableInteractionSource() }, indication = null) { if (!busy) nav.closePrivacyPrompt() },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .width(920.dp)
                .shadow(40.dp, RoundedCornerShape(Wall.RadiusXl))
                .clip(RoundedCornerShape(Wall.RadiusXl))
                .background(Wall.Sheet)
                .clickable(remember { MutableInteractionSource() }, indication = null) {}
                .padding(horizontal = 44.dp, vertical = 36.dp),
            horizontalArrangement = Arrangement.spacedBy(40.dp),
        ) {
            Column(Modifier.weight(1f).heightIn(min = 336.dp)) {
                Icon(WallIcons.Lock, null, Modifier.size(40.dp), tint = Wall.Text2)
                Text(title, style = WallType.Head, modifier = Modifier.padding(top = 16.dp))
                Text(body, style = WallType.Body, color = Wall.Text2, modifier = Modifier.padding(top = 10.dp))
                note?.let {
                    Text(it, style = WallType.Caption, color = Wall.Text2, modifier = Modifier.padding(top = 10.dp))
                }
                Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
                when {
                    coolingDown -> Notice(
                        stringResource(R.string.privacy_pin_cooldown, formatCooldown(cooldownLeft)),
                        icon = WallIcons.Clock,
                    )
                    busy -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        WallSpinner(size = 26.dp, tint = Wall.Text2)
                        Text(stringResource(R.string.privacy_pin_checking), style = WallType.Caption, color = Wall.Text2)
                    }
                    error != null -> Notice(error!!)
                    else -> Text(
                        stringResource(R.string.privacy_pin_digits_hint),
                        style = WallType.Caption,
                        color = Wall.Text3,
                    )
                }
                Row(
                    Modifier.padding(top = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    WallButton(
                        stringResource(R.string.action_cancel),
                        { nav.closePrivacyPrompt() },
                        small = true,
                        enabled = !busy,
                    )
                    if (canForget) {
                        WallButton(
                            stringResource(R.string.privacy_pin_forgot),
                            { nav.forgotPrivacyPin() },
                            kind = ButtonKind.Ghost,
                            small = true,
                            enabled = !busy,
                        )
                    }
                }
            }
            PinPad(
                length = digits.length,
                maxLength = PinPolicy.MAX_LENGTH,
                minLength = PinPolicy.MIN_LENGTH,
                submitLabel = submitLabel,
                enabled = !busy && !coolingDown,
                onDigit = { d ->
                    if (digits.length < PinPolicy.MAX_LENGTH) {
                        digits += d
                        error = null
                    }
                },
                onBackspace = { digits = digits.dropLast(1) },
                onSubmit = ::submit,
            )
        }
    }
}

@Composable
private fun formatCooldown(ms: Long): String {
    val total = ((ms + 999L) / 1000L).toInt().coerceAtLeast(1)
    return if (total < 60) {
        stringResource(R.string.privacy_duration_seconds, total)
    } else {
        stringResource(R.string.privacy_duration_minutes_seconds, total / 60, total % 60)
    }
}

@Composable
private fun ForgotPinSheet(model: WallModel, nav: WallNav) {
    val names = remember { model.protectedSourceNames() }
    val running by SourcePrivacy.resetRunning.collectAsState()
    // Also busy for a reset carried on at start. One that failed is not: confirming runs it again
    val busy = nav.forgotResetRunning || running
    TwoStepConfirmSheet(
        title = stringResource(R.string.privacy_forgot_title),
        body = if (names.isEmpty()) {
            stringResource(R.string.privacy_forgot_body_none)
        } else {
            stringResource(R.string.privacy_forgot_body, names.joinToString("、"))
        },
        confirmLabel = stringResource(
            if (busy) R.string.privacy_forgot_busy else R.string.privacy_forgot_confirm,
        ),
        busy = busy,
        onConfirm = { nav.resetForgottenPin() },
        onDismiss = { nav.closePrivacyPrompt() },
    )
}

/** 隐私: 隐藏 and 需要密码 for one source, on its page in 播放源与插件. */
@Composable
internal fun SourcePrivacyRows(model: WallModel, nav: WallNav, sourceId: String) {
    val privacy by model.privacy.collectAsState()
    val flags = privacy.flagsFor(sourceId)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.privacy_section_title),
            style = WallType.Caption,
            color = Wall.Text2,
            modifier = Modifier.padding(start = 24.dp, top = 8.dp, bottom = 4.dp),
        )
        PrivacySwitchRow(
            icon = WallIcons.EyeOff,
            title = stringResource(R.string.privacy_row_hidden_title),
            sub = stringResource(R.string.privacy_row_hidden_sub),
            checked = flags.hidden,
            enabled = privacy.loaded,
        ) { nav.setSourceHidden(sourceId, it) }
        PrivacySwitchRow(
            icon = WallIcons.Lock,
            title = stringResource(R.string.privacy_row_locked_title),
            sub = stringResource(
                if (flags.hidden && flags.locked) R.string.privacy_row_locked_sub_hidden else R.string.privacy_row_locked_sub,
            ),
            checked = flags.locked,
            enabled = privacy.loaded,
        ) { nav.setSourceProtected(sourceId, it) }
    }
}

@Composable
private fun PrivacySwitchRow(
    icon: ImageVector,
    title: String,
    sub: String,
    checked: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(interaction)
    val bg by animateColorAsState(if (hovered && enabled) Wall.SurfaceHi else Color.Transparent, tween(120), label = "privacy-row")
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 88.dp)
            .clip(RoundedCornerShape(Wall.Radius))
            .background(bg)
            .then(if (enabled) Modifier.ray(interaction) { onToggle(!checked) } else Modifier)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Icon(icon, null, Modifier.size(36.dp), tint = if (hovered) Wall.Text else Wall.Text2)
        Column(Modifier.weight(1f)) {
            Text(title, style = WallType.Label, maxLines = 1)
            Text(
                sub,
                style = WallType.Caption,
                color = Wall.Text2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        WallSwitch(checked, Modifier.then(if (enabled) Modifier else Modifier)) { if (enabled) onToggle(it) }
    }
}

/**
 * 本机 or WebDAV in 播放源与插件: the way into the source and its 隐私 switches. Plugins and
 * SMB shares have the same switches on their own edit pages.
 */
@Composable
fun SourceManageScreen(model: WallModel, nav: WallNav, page: Page.SourceManage) {
    val configured by model.configuredSources.collectAsState()
    val privacy by model.privacy.collectAsState()
    val src = configured.firstOrNull { it.source.id == page.sourceId }

    Box(Modifier.fillMaxSize()) {
        Box(Modifier.offset(64.dp, 32.dp)) {
            RoundButton(WallIcons.ChevL, { nav.back() }, filled = true)
        }
        Text(
            src?.source?.name ?: stringResource(R.string.sources_edit_title),
            style = WallType.Title,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.offset(152.dp, 38.dp).widthIn(max = 1000.dp),
        )
        if (src == null) {
            Box(Modifier.offset(64.dp, 160.dp)) { Notice(stringResource(R.string.library_source_missing)) }
            return@Box
        }
        val id = src.source.id
        Column(
            Modifier
                .offset(64.dp, 136.dp)
                .width(920.dp)
                .height(584.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (src.source.description.isNotBlank()) {
                Text(src.source.description, style = WallType.Caption, color = Wall.Text2)
            }
            if (!privacy.isHidden(id)) {
                ManagementRow(
                    icon = WallIcons.Grid,
                    title = stringResource(R.string.privacy_manage_local_open),
                    sub = if (id == LocalVideoSource.ID) {
                        stringResource(R.string.privacy_manage_local_open_sub)
                    } else {
                        src.source.description
                    },
                    onClick = { nav.openLibrarySelecting(id) },
                )
            }
            if (src.source.kind == SourceKind.WEBDAV) {
                ManagementRow(
                    icon = WallIcons.Cloud,
                    title = stringResource(R.string.privacy_manage_webdav_edit),
                    sub = stringResource(R.string.privacy_manage_webdav_edit_sub),
                    onClick = { nav.editWebDav() },
                )
            }
            SourcePrivacyRows(model, nav, id)
        }
    }
}

/**
 * Home: the protected sources that are closed right now, by name only, so it is plain why their
 * films are missing. Any tile asks for the PIN, which opens all of them.
 */
@Composable
internal fun HomeLockedSourcesRow(tiles: List<LockedSourceTile>, onUnlock: () -> Unit) {
    Column(Modifier.padding(top = 44.dp)) {
        SectionTitle(stringResource(R.string.privacy_locked_section), Modifier.padding(start = Wall.Margin))
        Spacer(Modifier.height(14.dp))
        LazyRow(
            contentPadding = PaddingValues(horizontal = Wall.Margin),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            items(tiles, key = { it.sourceId }) { tile ->
                LockedSourceChip(tile, onUnlock)
            }
        }
        Text(
            stringResource(R.string.privacy_locked_home_hint),
            style = WallType.Caption,
            color = Wall.Text2,
            modifier = Modifier.padding(start = Wall.Margin, top = 12.dp),
        )
    }
}

@Composable
private fun LockedSourceChip(tile: LockedSourceTile, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(interaction)
    val bg by animateColorAsState(if (hovered) Wall.SurfaceHi else Wall.Surface, tween(120), label = "locked-chip")
    Row(
        Modifier
            .height(88.dp)
            .widthIn(min = 280.dp, max = 420.dp)
            .clip(RoundedCornerShape(Wall.Radius))
            .background(bg)
            .ray(interaction, onClick)
            .padding(horizontal = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Icon(sourceKindIcon(tile.kind), null, Modifier.size(32.dp), tint = if (hovered) Wall.Text else Wall.Text2)
        Column(Modifier.weight(1f, fill = false)) {
            Text(tile.name, style = WallType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 2.dp),
            ) {
                Icon(WallIcons.Lock, null, Modifier.size(24.dp), tint = Wall.Text2)
                Text(stringResource(R.string.privacy_badge_locked), style = WallType.Caption, color = Wall.Text2)
            }
        }
    }
}
