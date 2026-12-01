package com.limelight.local.wall

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.limelight.LimeLog
import com.limelight.R
import com.limelight.local.smb.SmbServerConfig
import com.limelight.local.smb.SmbShareEnum
import com.limelight.local.smb.SmbStore
import com.limelight.local.stream.AndroidStringLookup
import com.limelight.local.stream.PhoneFormCopy
import com.limelight.local.stream.PhoneFormProgress
import com.limelight.local.stream.PhoneFormServer
import com.limelight.local.stream.PhoneInputServer
import com.limelight.local.stream.PhoneSubmitResult
import com.limelight.local.stream.QrCodeMatrix
import com.limelight.local.stream.UserFacingError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

private sealed interface SmbSubmitOutcome {
    data class Accepted(val onAfterFlushed: () -> Unit) : SmbSubmitOutcome
    data class Rejected(val message: String) : SmbSubmitOutcome
}

/** The server listed several shares; the user picks one on the headset. */
private data class SmbSharePick(val draft: SmbServerConfig, val shares: List<SmbShareEnum.ShareInfo>)

/**
 * Add or edit an SMB share, laid out exactly like [PluginFormScreen]: the phone QR form first
 * (typing a password on a phone beats the headset keyboard), the headset keyboard as fallback.
 * Nothing is saved until the share answers; the error says which part was wrong. When the share
 * name is left empty the server's shares are listed to pick from.
 */
@Composable
fun SmbFormScreen(model: WallModel, nav: WallNav, page: Page.SmbForm) {
    val context = LocalContext.current
    val strings = remember(context) { AndroidStringLookup(context) }
    val scope = rememberCoroutineScope()

    val existing = remember(page) { page.sourceId?.let { model.smbConfig(it) } }
    val isEditing = page.sourceId != null
    if (isEditing && existing == null) {
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.offset(64.dp, 32.dp)) { RoundButton(WallIcons.ChevL, { nav.back() }, filled = true) }
            Box(Modifier.offset(64.dp, 160.dp)) { Notice(stringResource(R.string.library_source_missing)) }
        }
        return
    }

    val lanIp = remember { model.streaming.localLanIp() }
    val fieldValues = remember(page) {
        mutableStateMapOf<String, String>().apply {
            putAll(SmbFormLogic.initialValues(existing, page.prefillHost, page.suggestedName))
        }
    }
    var useHeadsetKeyboard by remember(page) { mutableStateOf(lanIp.isNullOrBlank()) }
    var phoneProgress by remember(page) { mutableStateOf<PhoneFormProgress?>(null) }
    var phoneLockedOut by remember(page) { mutableStateOf(false) }
    var serverGen by remember(page) { mutableIntStateOf(0) }
    var busy by remember(page) { mutableStateOf(false) }
    var errorText by remember(page) { mutableStateOf<String?>(null) }
    var sharePick by remember(page) { mutableStateOf<SmbSharePick?>(null) }
    var activeJob by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(Unit) {
        onDispose { activeJob?.cancel() }
    }

    fun finish(saved: SmbServerConfig) {
        nav.toast(
            context.getString(
                if (isEditing) R.string.sources_updated_toast else R.string.sources_saved_toast,
                saved.name,
            ),
        )
        if (isEditing) nav.back() else nav.openLibrarySelecting(saved.id)
    }

    suspend fun save(cfg: SmbServerConfig): SmbSubmitOutcome = try {
        model.saveSmb(cfg)
        SmbSubmitOutcome.Accepted { finish(cfg) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        LimeLog.warning("depth3d: smb save failed (${SmbFormLogic.failureOf(e, cfg.guest)})")
        SmbSubmitOutcome.Rejected(SmbFormLogic.failureMessage(e, cfg, strings))
    }

    suspend fun submitValues(values: Map<String, String>): SmbSubmitOutcome {
        val draft = when (val d = SmbFormLogic.buildDraft(values, existing, SmbStore::newId, strings)) {
            is SmbFormLogic.Draft.Invalid -> return SmbSubmitOutcome.Rejected(d.message)
            is SmbFormLogic.Draft.Ready -> d.config
        }
        if (draft.share.isNotBlank()) return save(SmbFormLogic.withShare(draft, draft.share))
        val shares = try {
            model.listSmbShares(draft)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return SmbSubmitOutcome.Rejected(SmbFormLogic.failureMessage(e, draft, strings))
        }
        val disk = shares.orEmpty().filter(SmbShareEnum::isBrowsableDisk)
        return when (disk.size) {
            0 -> SmbSubmitOutcome.Rejected(strings.get(R.string.smb_share_none))
            1 -> save(SmbFormLogic.withShare(draft, disk.single().name))
            else -> SmbSubmitOutcome.Accepted { sharePick = SmbSharePick(draft, disk) }
        }
    }

    fun submitOnHeadset(values: Map<String, String>) {
        if (busy) return
        busy = true
        errorText = null
        activeJob = scope.launch {
            try {
                when (val outcome = submitValues(values)) {
                    is SmbSubmitOutcome.Accepted -> outcome.onAfterFlushed()
                    is SmbSubmitOutcome.Rejected -> errorText = outcome.message
                }
            } finally {
                busy = false
            }
        }
    }

    // Phone form server: only while the phone card is showing
    var serverInfo by remember { mutableStateOf<Triple<String, String, QrCodeMatrix>?>(null) }
    DisposableEffect(useHeadsetKeyboard, lanIp, serverGen, sharePick == null) {
        if (useHeadsetKeyboard || lanIp.isNullOrBlank() || sharePick != null) {
            serverInfo = null
            onDispose { }
        } else {
            val pendingPostFlush = AtomicReference<(() -> Unit)?>(null)
            val server = try {
                PhoneFormServer(
                    copy = PhoneFormCopy.from(context, context.getString(R.string.smb_form_phone_name)),
                    fields = SmbFormLogic.phoneFields(fieldValues.toMap(), isEditing, strings),
                    displayHost = lanIp,
                    onProgress = { prog -> scope.launch(Dispatchers.Main.immediate) { phoneProgress = prog } },
                    onLockedOut = {
                        scope.launch(Dispatchers.Main.immediate) {
                            phoneLockedOut = true
                            serverInfo = null
                        }
                    },
                    onAcceptedFlushed = {
                        val action = pendingPostFlush.getAndSet(null)
                        if (action != null) scope.launch(Dispatchers.Main.immediate) { action() }
                    },
                    onSubmitted = { fromPhone ->
                        try {
                            runBlocking {
                                val alreadyBusy = withContext(Dispatchers.Main.immediate) {
                                    if (busy) {
                                        true
                                    } else {
                                        busy = true
                                        errorText = null
                                        // Keep what the phone sent so 手动填写 / the keyboard starts from it
                                        fieldValues.putAll(fromPhone)
                                        false
                                    }
                                }
                                if (alreadyBusy) {
                                    return@runBlocking PhoneSubmitResult.Rejected(context.getString(R.string.smb_form_connecting))
                                }
                                var errMsg: String? = null
                                try {
                                    when (val outcome = withTimeoutOrNull(SUBMIT_TIMEOUT_MS) { submitValues(fromPhone) }) {
                                        is SmbSubmitOutcome.Accepted -> pendingPostFlush.set(outcome.onAfterFlushed)
                                        is SmbSubmitOutcome.Rejected -> errMsg = outcome.message
                                        null -> errMsg = context.getString(R.string.smb_err_timeout)
                                    }
                                } finally {
                                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                                        busy = false
                                        errorText = errMsg
                                    }
                                }
                                errMsg?.let { PhoneSubmitResult.Rejected(it) } ?: PhoneSubmitResult.Accepted
                            }
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            scope.launch(Dispatchers.Main.immediate) { busy = false }
                            PhoneSubmitResult.Rejected(context.getString(R.string.action_cancel))
                        }
                    },
                ).start()
            } catch (e: Exception) {
                LimeLog.warning("depth3d: smb phone form server start failed: ${e.javaClass.simpleName}")
                null
            }
            if (server != null) {
                phoneLockedOut = false
                phoneProgress = null
                serverInfo = Triple(server.shortUrl, server.verificationCode, QrCodeMatrix.encode(server.qrUrl))
            } else {
                serverInfo = null
            }
            onDispose { server?.close() }
        }
    }

    val title = if (existing != null) {
        stringResource(R.string.smb_form_title_edit, existing.name)
    } else {
        stringResource(R.string.smb_form_title_add)
    }

    Box(Modifier.fillMaxSize()) {
        Box(Modifier.offset(64.dp, 32.dp)) {
            RoundButton(WallIcons.ChevL, {
                activeJob?.cancel()
                if (sharePick != null && !busy) sharePick = null else nav.back()
            }, filled = true)
        }
        Text(title, style = WallType.Title, modifier = Modifier.offset(152.dp, 38.dp))

        val pick = sharePick
        when {
            pick != null -> SmbSharePicker(
                pick = pick,
                busy = busy,
                errorText = errorText,
                onPick = { share ->
                    if (busy) return@SmbSharePicker
                    busy = true
                    errorText = null
                    activeJob = scope.launch {
                        try {
                            when (val outcome = save(SmbFormLogic.withShare(pick.draft, share.name))) {
                                is SmbSubmitOutcome.Accepted -> outcome.onAfterFlushed()
                                is SmbSubmitOutcome.Rejected -> errorText = outcome.message
                            }
                        } finally {
                            busy = false
                        }
                    }
                },
                onManual = {
                    if (!busy) {
                        errorText = null
                        sharePick = null
                        useHeadsetKeyboard = true
                    }
                },
            )

            !useHeadsetKeyboard -> {
                // Same card as the plugin form's phone mode (design-opus/mockups/sources.html#phone)
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Row(
                        Modifier
                            .width(960.dp)
                            .shadow(32.dp, RoundedCornerShape(Wall.RadiusXl))
                            .clip(RoundedCornerShape(Wall.RadiusXl))
                            .background(Wall.Sheet)
                            .padding(horizontal = 48.dp, vertical = 40.dp),
                        horizontalArrangement = Arrangement.spacedBy(48.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        val info = serverInfo
                        if (info != null && !phoneLockedOut) {
                            QrCodeView(info.third, size = 232.dp)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.plugin_form_phone_title, stringResource(R.string.smb_form_phone_name)),
                                style = WallType.Head,
                            )
                            Text(
                                stringResource(R.string.plugin_form_phone_sub),
                                style = WallType.Body,
                                color = Wall.Text2,
                                modifier = Modifier.padding(top = 8.dp),
                            )
                            when {
                                phoneLockedOut -> Column(
                                    Modifier.padding(top = 20.dp),
                                    verticalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    Notice(stringResource(R.string.phone_input_locked), danger = true)
                                    WallButton(
                                        text = stringResource(R.string.phone_input_reopen_qr),
                                        onClick = {
                                            phoneLockedOut = false
                                            errorText = null
                                            serverGen++
                                        },
                                        icon = WallIcons.Refresh,
                                        kind = ButtonKind.Primary,
                                        small = true,
                                    )
                                }
                                busy -> Row(
                                    Modifier.padding(top = 24.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    WallSpinner(size = 26.dp)
                                    Text(stringResource(R.string.smb_form_connecting), style = WallType.Caption, color = Wall.Text2)
                                }
                                info != null -> {
                                    val prog = phoneProgress
                                    Row(
                                        Modifier.padding(top = 24.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        BreathingDot()
                                        Text(
                                            if (prog != null) {
                                                stringResource(R.string.plugin_form_phone_progress, prog.filledCount, prog.totalCount)
                                            } else {
                                                stringResource(R.string.plugin_form_waiting_phone)
                                            },
                                            style = WallType.Caption,
                                            color = Wall.Text2,
                                        )
                                    }
                                    Text(
                                        stringResource(R.string.plugin_form_qr_fallback_hint),
                                        style = WallType.Caption,
                                        color = Wall.Text2,
                                        modifier = Modifier.padding(top = 22.dp),
                                    )
                                    Text(
                                        stringResource(R.string.plugin_form_url_and_code, info.first.removePrefix("http://"), info.second),
                                        style = WallType.Body.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                                        color = Wall.Text,
                                        modifier = Modifier.padding(top = 4.dp),
                                    )
                                }
                                else -> Box(Modifier.padding(top = 24.dp)) {
                                    Notice(stringResource(R.string.phone_input_no_wifi), WallIcons.Wifi, danger = false)
                                }
                            }

                            errorText?.let { err ->
                                Box(Modifier.padding(top = 18.dp)) { Notice(err, danger = true) }
                            }

                            Row(Modifier.padding(top = 28.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                WallButton(
                                    text = stringResource(R.string.phone_input_use_headset_kb),
                                    onClick = {
                                        if (!busy) {
                                            errorText = null
                                            useHeadsetKeyboard = true
                                        }
                                    },
                                    icon = WallIcons.Keyboard,
                                    enabled = !busy,
                                )
                                WallButton(
                                    text = stringResource(R.string.action_cancel),
                                    onClick = {
                                        activeJob?.cancel()
                                        nav.back()
                                    },
                                    kind = ButtonKind.Ghost,
                                )
                            }
                        }
                    }
                }
            }

            else -> {
                val guest = fieldValues[SmbFormLogic.KEY_GUEST].equals("true", ignoreCase = true)
                LazyColumn(
                    Modifier
                        .fillMaxHeight()
                        .padding(start = 64.dp, top = 120.dp, bottom = 24.dp)
                        .width(920.dp),
                    contentPadding = PaddingValues(bottom = 48.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    item("name") {
                        HeadsetTextFieldRow(
                            label = stringResource(R.string.smb_field_name),
                            value = fieldValues[SmbFormLogic.KEY_NAME].orEmpty(),
                            placeholder = stringResource(R.string.smb_field_name_placeholder),
                            keyboardType = KeyboardType.Text,
                            isPassword = false,
                            onChange = { fieldValues[SmbFormLogic.KEY_NAME] = it },
                        )
                    }
                    item("host") {
                        HeadsetTextFieldRow(
                            label = stringResource(R.string.smb_field_host),
                            value = fieldValues[SmbFormLogic.KEY_HOST].orEmpty(),
                            placeholder = stringResource(R.string.smb_field_host_placeholder),
                            keyboardType = KeyboardType.Uri,
                            isPassword = false,
                            onChange = { fieldValues[SmbFormLogic.KEY_HOST] = it },
                        )
                    }
                    item("share") {
                        HeadsetTextFieldRow(
                            label = stringResource(R.string.smb_field_share),
                            value = fieldValues[SmbFormLogic.KEY_SHARE].orEmpty(),
                            placeholder = stringResource(R.string.smb_field_share_placeholder),
                            keyboardType = KeyboardType.Text,
                            isPassword = false,
                            onChange = { fieldValues[SmbFormLogic.KEY_SHARE] = it },
                        )
                    }
                    item("subfolder") {
                        HeadsetTextFieldRow(
                            label = stringResource(R.string.smb_field_subfolder),
                            value = fieldValues[SmbFormLogic.KEY_SUBFOLDER].orEmpty(),
                            placeholder = stringResource(R.string.smb_field_subfolder_placeholder),
                            keyboardType = KeyboardType.Text,
                            isPassword = false,
                            onChange = { fieldValues[SmbFormLogic.KEY_SUBFOLDER] = it },
                        )
                    }
                    item("guest") {
                        HeadsetToggleRow(
                            label = stringResource(R.string.smb_field_guest),
                            checked = guest,
                            onChange = { fieldValues[SmbFormLogic.KEY_GUEST] = it.toString() },
                        )
                    }
                    if (!guest) {
                        item("user") {
                            HeadsetTextFieldRow(
                                label = stringResource(R.string.smb_field_user),
                                value = fieldValues[SmbFormLogic.KEY_USER].orEmpty(),
                                placeholder = "",
                                keyboardType = KeyboardType.Text,
                                isPassword = false,
                                onChange = { fieldValues[SmbFormLogic.KEY_USER] = it },
                            )
                        }
                        item("password") {
                            HeadsetTextFieldRow(
                                label = stringResource(R.string.smb_field_pass),
                                value = fieldValues[SmbFormLogic.KEY_PASSWORD].orEmpty(),
                                placeholder = stringResource(
                                    if (isEditing) R.string.phone_form_password_keep_hint else R.string.phone_form_password_placeholder,
                                ),
                                keyboardType = KeyboardType.Password,
                                isPassword = true,
                                onChange = { fieldValues[SmbFormLogic.KEY_PASSWORD] = it },
                            )
                        }
                        item("domain") {
                            HeadsetTextFieldRow(
                                label = stringResource(R.string.smb_field_domain),
                                value = fieldValues[SmbFormLogic.KEY_DOMAIN].orEmpty(),
                                placeholder = "",
                                keyboardType = KeyboardType.Text,
                                isPassword = false,
                                onChange = { fieldValues[SmbFormLogic.KEY_DOMAIN] = it },
                            )
                        }
                    }

                    errorText?.let { err -> item("err") { Notice(err, danger = true) } }

                    item("submit-row") {
                        Row(
                            Modifier.padding(top = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            WallButton(
                                text = stringResource(if (busy) R.string.smb_form_connecting else R.string.smb_form_connect),
                                onClick = { submitOnHeadset(fieldValues.toMap()) },
                                kind = ButtonKind.Primary,
                                enabled = !busy,
                            )
                            if (!lanIp.isNullOrBlank()) {
                                WallButton(
                                    text = stringResource(R.string.phone_input_back_to_qr),
                                    onClick = {
                                        if (!busy) {
                                            errorText = null
                                            useHeadsetKeyboard = false
                                        }
                                    },
                                    enabled = !busy,
                                )
                            }
                            WallButton(
                                text = stringResource(R.string.action_cancel),
                                onClick = {
                                    activeJob?.cancel()
                                    busy = false
                                    nav.back()
                                },
                                kind = ButtonKind.Ghost,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SmbSharePicker(
    pick: SmbSharePick,
    busy: Boolean,
    errorText: String?,
    onPick: (SmbShareEnum.ShareInfo) -> Unit,
    onManual: () -> Unit,
) {
    Column(Modifier.offset(64.dp, 120.dp).width(1152.dp)) {
        Text(
            stringResource(R.string.smb_share_pick_sub, SmbFormLogic.hostField(pick.draft.host, pick.draft.port)),
            style = WallType.Body,
            color = Wall.Text2,
        )
        if (busy) {
            Row(
                Modifier.padding(top = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                WallSpinner(size = 26.dp)
                Text(stringResource(R.string.smb_form_connecting), style = WallType.Caption, color = Wall.Text2)
            }
        }
        errorText?.let { err -> Box(Modifier.padding(top = 16.dp)) { Notice(err, danger = true) } }
    }
    LazyColumn(
        Modifier
            .fillMaxSize()
            .padding(start = 40.dp, end = 40.dp, top = 220.dp),
        contentPadding = PaddingValues(bottom = 48.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(pick.shares, key = { "share:${it.name}" }) { share ->
            ManagementRow(
                icon = WallIcons.Folder,
                title = share.name,
                sub = share.remark.ifBlank { SmbFormLogic.hostField(pick.draft.host, pick.draft.port) + "/" + share.name },
                onClick = { if (!busy) onPick(share) },
            )
        }
        item("manual") {
            ManagementRow(
                icon = WallIcons.Keyboard,
                title = stringResource(R.string.smb_share_manual),
                sub = stringResource(R.string.smb_share_manual_sub),
                onClick = onManual,
            )
        }
    }
}

/** Edit / rename / two-step delete for one SMB share, the same rows as [SourceEditScreen]. */
@Composable
fun SmbEditScreen(model: WallModel, nav: WallNav, page: Page.SmbEdit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Hidden shares are edited here too, so the full list, not the shown one
    val sources by model.configuredSources.collectAsState()
    val cfg = remember(sources, page.sourceId) { model.smbConfig(page.sourceId) }

    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showRenameSheet by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        Box(Modifier.offset(64.dp, 32.dp)) {
            RoundButton(WallIcons.ChevL, { nav.back() }, filled = true)
        }
        Text(
            cfg?.name ?: stringResource(R.string.sources_edit_title),
            style = WallType.Title,
            modifier = Modifier.offset(152.dp, 38.dp),
        )

        if (cfg == null) {
            Box(Modifier.offset(64.dp, 160.dp)) { Notice(stringResource(R.string.library_source_missing)) }
        } else {
            Column(
                Modifier
                    .offset(64.dp, 136.dp)
                    .width(920.dp)
                    .height(584.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 48.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    stringResource(R.string.add_source_smb_lan_sub, cfg.displayAddress),
                    style = WallType.Caption,
                    color = Wall.Text2,
                )
                ManagementRow(
                    icon = WallIcons.Folder,
                    title = stringResource(R.string.sources_edit_config_btn),
                    sub = stringResource(R.string.smb_setup_hint),
                    onClick = { nav.openSmbForm(sourceId = cfg.id) },
                )
                ManagementRow(
                    icon = WallIcons.Keyboard,
                    title = stringResource(R.string.sources_rename_btn),
                    sub = cfg.name,
                    onClick = { showRenameSheet = true },
                )
                ManagementRow(
                    icon = WallIcons.Trash,
                    title = stringResource(R.string.sources_delete_btn),
                    sub = stringResource(R.string.sources_delete_confirm_body),
                    onClick = {
                        if (model.privacy.value.isProtected(cfg.id)) {
                            nav.requirePin(PinReason.DELETE) { showDeleteConfirm = true }
                        } else {
                            showDeleteConfirm = true
                        }
                    },
                )
                SourcePrivacyRows(model, nav, cfg.id)
            }
        }

        if (showRenameSheet && cfg != null) {
            PhoneInputSheet(
                mode = PhoneInputServer.Mode.DEVICE_NAME,
                lanIp = model.streaming.localLanIp(),
                initialValue = cfg.name,
                onSubmit = { entered ->
                    val trimmed = entered.trim()
                    if (trimmed.isEmpty()) {
                        UserFacingError(
                            context.getString(R.string.err_device_name_empty_title),
                            context.getString(R.string.err_device_name_empty_detail),
                        )
                    } else {
                        withContext(Dispatchers.IO) { model.renameSmb(cfg.id, trimmed) }
                        nav.toast(context.getString(R.string.sources_renamed_toast, trimmed))
                        null
                    }
                },
                onDismiss = { showRenameSheet = false },
            )
        }

        if (showDeleteConfirm && cfg != null) {
            TwoStepConfirmSheet(
                title = stringResource(R.string.sources_delete_confirm_title, cfg.name),
                body = stringResource(R.string.sources_delete_confirm_body),
                confirmLabel = stringResource(R.string.sources_delete_confirm_btn),
                busy = busy,
                onConfirm = {
                    if (busy) return@TwoStepConfirmSheet
                    busy = true
                    scope.launch {
                        try {
                            model.removeSmb(cfg.id)
                            showDeleteConfirm = false
                            nav.toast(context.getString(R.string.sources_deleted_toast, cfg.name))
                            nav.back()
                        } finally {
                            busy = false
                        }
                    }
                },
                onDismiss = { if (!busy) showDeleteConfirm = false },
            )
        }
    }
}

private const val SUBMIT_TIMEOUT_MS = 45_000L
