package com.limelight.local.wall

import android.content.Context
import android.os.Build
import android.os.Environment
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.limelight.BuildConfig
import com.limelight.R
import com.limelight.local.dreamahost.DreamaDepthAlign
import com.limelight.local.dreamahost.DreamaDepthSource
import com.limelight.local.dreamahost.DreamaHostSettings
import com.limelight.local.dreamahost.DreamaResolution
import com.limelight.binding.video.ScreenReadout
import com.limelight.headset.Headsets
import com.limelight.local.DanmakuArea
import com.limelight.local.DanmakuSpeed
import com.limelight.local.DepthLayerLevel
import com.limelight.local.GlobalPaletteSettings
import com.limelight.local.LocalSidecarResolver
import com.limelight.local.PaletteStore
import com.limelight.local.TextSizeTier
import com.limelight.local.danmaku.DanmakuBackingMode
import com.limelight.local.danmaku.DanmakuCurvatureMode
import com.limelight.local.danmaku.DanmakuDensity
import com.limelight.local.danmaku.DanmakuDepthMath
import com.limelight.local.danmaku.DanmakuPosition
import com.limelight.local.dlna.CastReceiver
import com.limelight.local.library.HomeRowConfigMerger
import com.limelight.local.library.HomeRowEntity
import com.limelight.local.library.HomeRowIds
import com.limelight.local.library.LibraryFileEntity
import com.limelight.local.library.LibraryScanner
import com.limelight.local.library.MetadataPluginEntry
import com.limelight.local.library.PluginShelfDescriptor
import com.limelight.local.library.TmdbClient
import com.limelight.local.library.TmdbConfigStore
import com.limelight.local.library.TmdbLanguage
import com.limelight.local.library.TmdbSaveBaseResult
import com.limelight.local.library.TmdbStatus
import com.limelight.local.library.TmdbUrlValidator
import com.limelight.local.remote.RemoteHostDiscoverySnapshot
import com.limelight.local.remote.RemoteStereoDiscovery
import com.limelight.local.stream.AndroidPrefsStore
import com.limelight.preferences.PreferenceConfiguration
import com.limelight.local.stream.BitratePreset
import com.limelight.local.stream.ControllerLook
import com.limelight.local.stream.CurvatureDisabledReason
import com.limelight.local.stream.DepthBackendMode
import com.limelight.local.stream.DepthQualityMode
import com.limelight.local.stream.DepthStrength
import com.limelight.local.stream.FileLogMode
import com.limelight.local.stream.GamepadToggleShortcut
import com.limelight.local.stream.MouseMode
import com.limelight.local.stream.PaletteHand
import com.limelight.local.stream.PhoneInputServer
import com.limelight.local.stream.ScreenDistancePreset
import com.limelight.local.stream.ScreenSizePreset
import com.limelight.local.stream.StreamCodec
import com.limelight.local.stream.StreamFps
import com.limelight.local.stream.StreamResolution
import com.limelight.local.stream.StreamSettingsMapper
import com.limelight.local.stream.UserFacingError
import com.limelight.local.stream.VrEnvironmentPreset
import com.limelight.local.subtitle.SubtitleBackgroundMode
import com.limelight.local.subtitle.SubtitleDefaultLang
import com.limelight.local.subtitle.SubtitlePosition
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private const val METADATA_SUBPAGE_TMDB = "tmdb"
private const val METADATA_SUBPAGE_PLUGINS = "plugins"
private const val METADATA_SUBPAGE_UNMATCHED = "unmatched"
internal const val SETTINGS_CATEGORY_METADATA = "metadata"
internal const val SETTINGS_CATEGORY_HOME = "home"
internal const val SETTINGS_CATEGORY_PLAYBACK_3D = "playback_3d"

private enum class SettingsCategory(
    val titleRes: Int,
    val subRes: Int,
    val icon: ImageVector,
) {
    SOURCES(R.string.settings_cat_sources, R.string.settings_cat_sources_sub, WallIcons.Server),
    METADATA(R.string.settings_cat_metadata, R.string.settings_cat_metadata_sub, WallIcons.Metadata),
    HOME(R.string.settings_cat_home, R.string.settings_cat_home_sub, WallIcons.Sliders),
    STREAM(R.string.settings_cat_stream, R.string.settings_cat_stream_sub, WallIcons.Computer),
    PLAYBACK_3D(R.string.settings_cat_3d, R.string.settings_cat_3d_sub, WallIcons.Eye),
    SCREEN_ENV(R.string.settings_cat_screen, R.string.settings_cat_screen_sub, WallIcons.Headset),
    DANMAKU_SUBTITLE(R.string.settings_cat_danmaku, R.string.settings_cat_danmaku_sub, WallIcons.Danmaku),
    CAST(R.string.settings_cat_cast, R.string.settings_cat_cast_sub, WallIcons.Cast),
    INPUT(R.string.settings_cat_input, R.string.settings_cat_input_sub, WallIcons.Gamepad),
    PRIVACY(R.string.settings_cat_privacy, R.string.settings_cat_privacy_sub, WallIcons.Shield),
    ABOUT(R.string.settings_cat_about, R.string.settings_cat_about_sub, WallIcons.Info),
}

/**
 * Full Compose Settings page matching design-opus/mockups/settings.html:
 * left category rail + right 88dp option rows, segmented pills, amber toggle switches,
 * zero dropdowns, writing directly to PreferenceConfiguration's SharedPreferences keys.
 */
@Composable
fun SettingsScreen(model: WallModel, nav: WallNav) {
    val context = LocalContext.current
    val store = remember(context) { AndroidPrefsStore.defaultPrefs(context) }
    val headset = remember { Headsets.profile() }
    val privacy by model.privacy.collectAsState()

    var selectedCategory by rememberSaveable { mutableStateOf(SettingsCategory.SOURCES) }
    var metadataSubpage by rememberSaveable { mutableStateOf<String?>(null) }
    val pendingCategory = nav.pendingSettingsCategory
    LaunchedEffect(pendingCategory) {
        if (pendingCategory != null) {
            when (nav.consumePendingSettingsCategory()) {
                SETTINGS_CATEGORY_METADATA -> {
                    selectedCategory = SettingsCategory.METADATA
                    metadataSubpage = null
                }
                SETTINGS_CATEGORY_HOME -> {
                    selectedCategory = SettingsCategory.HOME
                    metadataSubpage = null
                }
                SETTINGS_CATEGORY_PLAYBACK_3D -> {
                    selectedCategory = SettingsCategory.PLAYBACK_3D
                    metadataSubpage = null
                }
            }
        }
    }
    var snapshot by remember { mutableStateOf(StreamSettingsMapper.read(store, headset)) }
    var dreama by remember { mutableStateOf(DreamaHostSettings.read(store)) }
    fun updateDreama(transform: (DreamaHostSettings) -> DreamaHostSettings) {
        dreama = DreamaHostSettings.update(store, transform)
    }
    var paletteGlobal by remember { mutableStateOf(PaletteStore.readGlobal(store, headset)) }
    val sourcesList by model.sources.collectAsState()
    val installedPlugins by model.installedPlugins.collectAsState()
    val metadataPlugins by model.metadataPlugins.collectAsState()
    val libraryStats by model.libraryStats.collectAsState()
    val homeRows by model.homeRows.collectAsState()
    val homeLibraryState by model.homeLibraryState.collectAsState()
    val pluginShelves by remember(sourcesList) {
        derivedStateOf { model.buildPluginShelfDescriptors() }
    }
    var emptyBuiltInHomeRowIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(selectedCategory, homeLibraryState) {
        if (selectedCategory == SettingsCategory.HOME) {
            emptyBuiltInHomeRowIds = model.loadEmptyBuiltInHomeRowIds()
        }
    }
    val tmdbClient by model.tmdbClient.collectAsState()
    val fallbackTmdbStatus = remember { MutableStateFlow<TmdbStatus>(TmdbStatus.Idle) }
    val tmdbStatus by (tmdbClient?.status ?: fallbackTmdbStatus).collectAsState()
    val dlna by CastReceiver.status.collectAsState()
    var showRenameSheet by remember { mutableStateOf(false) }
    var showLicenseSheet by remember { mutableStateOf(false) }
    var showTmdbAttributionSheet by remember { mutableStateOf(false) }
    var tmdbPhoneSheetMode by remember { mutableStateOf<PhoneInputServer.Mode?>(null) }
    var fixMatchFile by remember { mutableStateOf<LibraryFileEntity?>(null) }
    val unmatchedFiles by remember(model, selectedCategory, metadataSubpage) {
        if (selectedCategory == SettingsCategory.METADATA && metadataSubpage == METADATA_SUBPAGE_UNMATCHED) {
            model.observeUnmatchedFilesForSettings()
        } else {
            emptyFlow()
        }
    }.collectAsState(emptyList())
    var resetPoseConfirmed by remember { mutableStateOf(false) }
    var resetDmZoneConfirmed by remember { mutableStateOf(false) }
    var showResetPairingConfirm by remember { mutableStateOf(false) }
    var resettingPairing by remember { mutableStateOf(false) }
    var resetPairingResult by remember { mutableStateOf<Boolean?>(null) }
    var sidecarEnabled by remember { mutableStateOf(true) }
    var tmdbLang by remember { mutableStateOf(TmdbLanguage.defaultForLocale()) }
    var customApiBase by remember { mutableStateOf<String?>(null) }
    var customImageBase by remember { mutableStateOf<String?>(null) }
    var hasUserApiKey by remember { mutableStateOf(false) }
    var userKeyTail4 by remember { mutableStateOf<String?>(null) }
    var builtInKeyPresent by remember { mutableStateOf(BuildConfig.TMDB_API_KEY.isNotBlank()) }
    var retryingTmdb by remember { mutableStateOf(false) }
    var probingRemoteGpu by remember { mutableStateOf(false) }
    var remoteGpuProbe by remember { mutableStateOf<RemoteHostDiscoverySnapshot?>(null) }
    var tmdbClockMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val coroutineScope = rememberCoroutineScope()

    val needsAllFilesCheck = remember(context) {
        Build.VERSION.SDK_INT >= 30 && LocalSidecarResolver.isManageExternalStorageDeclared(context)
    }
    var hasAllFilesAccess by remember {
        mutableStateOf(!needsAllFilesCheck || runCatching { Environment.isExternalStorageManager() }.getOrDefault(true))
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    // Back from VR, the settings read again what the player wrote meanwhile (the palette's
    // 「手模式」 switches 手柄外观, its pages save the screen and the danmaku)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                snapshot = StreamSettingsMapper.read(store, headset)
                paletteGlobal = PaletteStore.readGlobal(store, headset)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(lifecycleOwner, needsAllFilesCheck) {
        if (!needsAllFilesCheck) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    hasAllFilesAccess = runCatching { Environment.isExternalStorageManager() }.getOrDefault(true)
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
    }

    suspend fun refreshMetadataConfig(client: TmdbClient?) {
        withContext(Dispatchers.IO) {
            val sidecar = LibraryScanner.get(context).sidecarEnabled
            val resolvedClient = client ?: TmdbClient.get(context)
            val cfg = resolvedClient.config
            val lang = cfg.getLanguage()
            val apiBase = cfg.getCustomApiBaseUrl()
            val imgBase = cfg.getCustomImageBaseUrl()
            val hasUserKey = cfg.hasUserApiKey()
            val tail4 = cfg.userApiKeyTail4()
            val hasBuiltIn = cfg.builtInKeyPresent()
            withContext(Dispatchers.Main.immediate) {
                sidecarEnabled = sidecar
                tmdbLang = lang
                customApiBase = apiBase
                customImageBase = imgBase
                hasUserApiKey = hasUserKey
                userKeyTail4 = tail4
                builtInKeyPresent = hasBuiltIn
            }
        }
    }

    LaunchedEffect(nav.remoteConsoleSheetOpen) {
        if (!nav.remoteConsoleSheetOpen) {
            val fresh = PaletteStore.readGlobal(store, headset)
            if (fresh.offloadHost != paletteGlobal.offloadHost || fresh.offloadToken != paletteGlobal.offloadToken) {
                remoteGpuProbe = null
            }
            paletteGlobal = fresh
            snapshot = StreamSettingsMapper.read(store, headset)
        }
    }

    LaunchedEffect(tmdbClient) {
        refreshMetadataConfig(tmdbClient)
    }

    LaunchedEffect(selectedCategory, metadataSubpage, tmdbClient) {
        if (selectedCategory == SettingsCategory.METADATA && metadataSubpage == METADATA_SUBPAGE_TMDB) {
            val client = tmdbClient
            if (client != null && client.status.value is TmdbStatus.Idle) {
                runTmdbProbeAction({ retryingTmdb = it }) {
                    client.ensureReady(forceProbe = false)
                }
            }
            while (true) {
                tmdbClockMs = System.currentTimeMillis()
                delay(30_000L)
            }
        }
    }

    BackHandler(enabled = selectedCategory == SettingsCategory.METADATA && metadataSubpage != null && fixMatchFile == null) {
        metadataSubpage = null
    }

    fun update(block: () -> Unit) {
        block()
        snapshot = StreamSettingsMapper.read(store, headset)
        paletteGlobal = PaletteStore.readGlobal(store, headset)
    }

    fun updatePalette(transform: (GlobalPaletteSettings) -> GlobalPaletteSettings) {
        val fresh = PaletteStore.readGlobal(store, headset)
        val next = transform(fresh)
        PaletteStore.saveGlobal(store, next)
        paletteGlobal = PaletteStore.readGlobal(store, headset)
        snapshot = StreamSettingsMapper.read(store, headset)
    }

    LibraryModalFocusHost(
        hasOpenSheet = fixMatchFile != null,
        modifier = Modifier.fillMaxSize(),
        content = {
        Box(Modifier.fillMaxSize()) {
        // Left category list (matching design-opus/mockups/settings.html)
        LazyColumn(
            Modifier
                .fillMaxHeight()
                .padding(start = 40.dp, top = 112.dp, bottom = 24.dp)
                .width(344.dp),
            contentPadding = PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(SettingsCategory.entries.size) { index ->
                val cat = SettingsCategory.entries[index]
                ListRow(
                    label = stringResource(cat.titleRes),
                    sub = stringResource(cat.subRes),
                    lead = cat.icon,
                    selected = selectedCategory == cat,
                ) {
                    selectedCategory = cat
                    metadataSubpage = null
                    resetPoseConfirmed = false
                    resetDmZoneConfirmed = false
                    resetPairingResult = null
                }
            }
        }

        val shelfDescriptorsByRowId = remember(pluginShelves) { pluginShelves.associateBy { it.rowId } }

        // Right options pane: Settings › 首页 and Settings › 资料来源 › 资料插件 use shared stateful
        // pick-up + stationary bottom move bar panes.
        if (selectedCategory == SettingsCategory.HOME) {
            SettingsHomeEditorPane(
                rows = homeRows,
                pluginDescriptors = shelfDescriptorsByRowId,
                emptyRowIds = emptyBuiltInHomeRowIds,
                onToggleEnabled = { rowId, next ->
                    coroutineScope.launch { model.setHomeRowEnabled(rowId, next) }
                },
                onMoveUp = { rowId, visibleIds ->
                    coroutineScope.launch { model.moveHomeRowUp(rowId, visibleIds) }
                },
                onMoveDown = { rowId, visibleIds ->
                    coroutineScope.launch { model.moveHomeRowDown(rowId, visibleIds) }
                },
                onResetDefault = {
                    coroutineScope.launch { model.resetHomeRowsToDefault() }
                },
            )
        } else if (selectedCategory == SettingsCategory.METADATA && metadataSubpage == METADATA_SUBPAGE_PLUGINS) {
            SettingsMetadataPluginsPane(
                plugins = metadataPlugins,
                onToggleEnabled = { pluginId, next ->
                    coroutineScope.launch { model.setMetadataPluginEnabled(pluginId, next) }
                },
                onMoveUp = { pluginId ->
                    coroutineScope.launch { model.moveMetadataPluginUp(pluginId) }
                },
                onMoveDown = { pluginId ->
                    coroutineScope.launch { model.moveMetadataPluginDown(pluginId) }
                },
                onBack = { metadataSubpage = null },
            )
        } else {
        LazyColumn(
            Modifier
                .fillMaxHeight()
                .padding(start = 416.dp, top = 112.dp, end = 64.dp)
                .widthIn(max = 800.dp)
                .fillMaxWidth(),
            contentPadding = PaddingValues(top = 8.dp, bottom = 72.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item("cat-heading") {
                if (selectedCategory == SettingsCategory.METADATA && metadataSubpage == METADATA_SUBPAGE_TMDB) {
                    Row(
                        modifier = Modifier.padding(bottom = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        RoundButton(
                            icon = WallIcons.ChevL,
                            onClick = { metadataSubpage = null },
                            filled = true,
                        )
                        Text(
                            stringResource(R.string.settings_meta_tmdb_title),
                            style = WallType.Title,
                        )
                    }
                } else if (selectedCategory == SettingsCategory.METADATA && metadataSubpage == METADATA_SUBPAGE_UNMATCHED) {
                    val headingText = if (unmatchedFiles.isNotEmpty()) {
                        stringResource(
                            R.string.settings_meta_unmatched_title,
                            formatLibraryCount(unmatchedFiles.size),
                        )
                    } else {
                        stringResource(R.string.settings_meta_unmatched_title_empty)
                    }
                    Row(
                        modifier = Modifier.padding(bottom = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        RoundButton(
                            icon = WallIcons.ChevL,
                            onClick = { metadataSubpage = null },
                            filled = true,
                        )
                        Text(
                            headingText,
                            style = WallType.Title,
                        )
                    }
                } else {
                    Text(
                        stringResource(selectedCategory.titleRes),
                        style = WallType.Title,
                        modifier = Modifier.padding(bottom = 16.dp),
                    )
                }
            }

            when (selectedCategory) {
                SettingsCategory.SOURCES -> {
                    item("sources-remote-console") {
                        RemoteConsoleDiscoveryCard(
                            discovery = nav.remoteConsoleDiscovery(),
                            onOpenQrDialog = { nav.openRemoteConsole() },
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                    item("sources-manage") {
                        SettingRow(
                            title = stringResource(R.string.sources_tab_sources),
                            sub = stringResource(R.string.settings_sources_summary_sources, sourcesList.size),
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                WallButton(
                                    text = stringResource(R.string.sources_add_source_btn),
                                    onClick = { nav.openAddSource() },
                                    icon = WallIcons.Plus,
                                    kind = ButtonKind.Primary,
                                    small = true,
                                )
                                WallButton(
                                    text = stringResource(R.string.settings_sources_open_btn),
                                    onClick = { nav.openSources(SourcesTab.SOURCES) },
                                    small = true,
                                )
                            }
                        }
                    }
                    item("plugins-manage") {
                        SettingRow(
                            title = stringResource(R.string.sources_tab_plugins),
                            sub = stringResource(R.string.settings_sources_summary_plugins, installedPlugins.size),
                        ) {
                            WallButton(
                                text = stringResource(R.string.sources_tab_plugins),
                                onClick = { nav.openSources(SourcesTab.PLUGINS) },
                                icon = WallIcons.Cube,
                                small = true,
                            )
                        }
                    }
                }

                SettingsCategory.METADATA -> {
                    val (tmdbStatusText, tmdbStatusDanger) = formatTmdbStatusCopy(
                        context = context,
                        status = tmdbStatus,
                        probing = retryingTmdb,
                        nowMs = tmdbClockMs,
                    )
                    if (metadataSubpage == METADATA_SUBPAGE_TMDB) {
                        item("tmdb-connection") {
                            SettingRow(
                                title = stringResource(R.string.settings_tmdb_conn_title),
                                sub = tmdbStatusText,
                                subDanger = tmdbStatusDanger,
                            ) {
                                WallButton(
                                    text = stringResource(R.string.action_retry),
                                    onClick = {
                                        if (retryingTmdb) return@WallButton
                                        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                            runTmdbProbeAction({ retryingTmdb = it }) {
                                                val client = tmdbClient ?: withContext(Dispatchers.IO) { TmdbClient.get(context) }
                                                client.retryNow()
                                                tmdbClockMs = System.currentTimeMillis()
                                            }
                                        }
                                    },
                                    small = true,
                                    enabled = !retryingTmdb,
                                )
                            }
                        }
                        item("tmdb-api-base") {
                            val displayApi = customApiBase?.let { TmdbUrlValidator.displayHost(it) }
                                ?: stringResource(R.string.settings_tmdb_auto)
                            SettingRow(
                                title = stringResource(R.string.settings_tmdb_api_base_title),
                                sub = stringResource(R.string.settings_tmdb_api_base_sub),
                                onClick = { tmdbPhoneSheetMode = PhoneInputServer.Mode.TMDB_API_BASE },
                            ) {
                                SettingRowValueChevron(displayApi)
                            }
                        }
                        item("tmdb-image-base") {
                            val displayImg = customImageBase?.let { TmdbUrlValidator.displayHost(it) }
                                ?: stringResource(R.string.settings_tmdb_auto)
                            SettingRow(
                                title = stringResource(R.string.settings_tmdb_image_base_title),
                                sub = stringResource(R.string.settings_tmdb_image_base_sub),
                                onClick = { tmdbPhoneSheetMode = PhoneInputServer.Mode.TMDB_IMAGE_BASE },
                            ) {
                                SettingRowValueChevron(displayImg)
                            }
                        }
                        item("tmdb-api-key") {
                            val tail = userKeyTail4
                            val keyValue = when {
                                tail != null -> stringResource(R.string.settings_tmdb_key_filled_tail, tail)
                                hasUserApiKey -> stringResource(R.string.settings_tmdb_key_filled_masked)
                                builtInKeyPresent -> stringResource(R.string.settings_tmdb_key_builtin)
                                else -> stringResource(R.string.settings_tmdb_key_unset)
                            }
                            val keySub = if (builtInKeyPresent || hasUserApiKey) {
                                stringResource(R.string.settings_tmdb_key_sub)
                            } else {
                                stringResource(R.string.settings_tmdb_key_sub_no_builtin)
                            }
                            SettingRow(
                                title = stringResource(R.string.settings_tmdb_key_title),
                                sub = keySub,
                                onClick = { tmdbPhoneSheetMode = PhoneInputServer.Mode.TMDB_API_KEY },
                            ) {
                                SettingRowValueChevron(keyValue)
                            }
                        }
                        item("tmdb-attribution") {
                            TmdbAttributionFooter(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 24.dp, start = 8.dp, end = 8.dp),
                            )
                        }
                    } else if (metadataSubpage == METADATA_SUBPAGE_UNMATCHED) {
                        item("unmatched-sub") {
                            Text(
                                text = stringResource(R.string.settings_meta_unmatched_sub),
                                style = WallType.Caption,
                                color = Wall.Text2,
                                modifier = Modifier.padding(bottom = 8.dp),
                            )
                        }
                        if (unmatchedFiles.isEmpty()) {
                            item("unmatched-empty") {
                                Box(Modifier.padding(top = 12.dp)) {
                                    Notice(
                                        text = stringResource(R.string.settings_meta_unmatched_empty),
                                        icon = WallIcons.Check,
                                        danger = false,
                                    )
                                }
                            }
                        } else {
                            items(unmatchedFiles, key = { "${it.sourceId}\u0000${it.itemId}" }) { file ->
                                SettingsUnmatchedFileRow(
                                    file = file,
                                    sourceName = model.sourceDisplayName(file.sourceId),
                                    onFixMatch = { fixMatchFile = file },
                                )
                            }
                        }
                    } else {
                        item("meta-sidecar") {
                            val missingPerm = needsAllFilesCheck && !hasAllFilesAccess
                            SettingRow(
                                title = stringResource(R.string.settings_meta_sidecar_title),
                                sub = if (missingPerm) {
                                    stringResource(R.string.settings_meta_sidecar_need_perm)
                                } else {
                                    stringResource(R.string.settings_meta_sidecar_sub)
                                },
                                subDanger = missingPerm,
                                onClick = if (missingPerm) {
                                    {
                                        runCatching {
                                            context.startActivity(LocalSidecarResolver.createAllFilesAccessIntent(context))
                                        }
                                    }
                                } else {
                                    null
                                },
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    if (missingPerm) {
                                        WallButton(
                                            text = stringResource(R.string.settings_meta_sidecar_grant_btn),
                                            onClick = {
                                                runCatching {
                                                    context.startActivity(LocalSidecarResolver.createAllFilesAccessIntent(context))
                                                }
                                            },
                                            small = true,
                                        )
                                    }
                                    WallSwitch(sidecarEnabled) { enabled ->
                                        sidecarEnabled = enabled
                                        coroutineScope.launch(Dispatchers.IO) {
                                            LibraryScanner.get(context).sidecarEnabled = enabled
                                        }
                                    }
                                }
                            }
                        }
                        item("meta-tmdb") {
                            SettingRow(
                                title = stringResource(R.string.settings_meta_tmdb_title),
                                sub = tmdbStatusText,
                                subDanger = tmdbStatusDanger,
                                onClick = { metadataSubpage = METADATA_SUBPAGE_TMDB },
                            ) {
                                Icon(WallIcons.ChevR, null, Modifier.size(28.dp), tint = Wall.Text2)
                            }
                        }
                        item("meta-lang") {
                            SettingRow(
                                title = stringResource(R.string.settings_meta_lang_title),
                                sub = stringResource(R.string.settings_meta_lang_sub),
                            ) {
                                SegmentedControl(
                                    options = listOf(
                                        TmdbLanguage.ZH_CN to stringResource(R.string.settings_meta_lang_zh),
                                        TmdbLanguage.EN_US to stringResource(R.string.settings_meta_lang_en),
                                    ),
                                    selected = tmdbLang,
                                    onSelect = { lang ->
                                        tmdbLang = lang
                                        coroutineScope.launch(Dispatchers.IO) {
                                            val client = tmdbClient ?: TmdbClient.get(context)
                                            client.config.setLanguage(lang)
                                        }
                                    },
                                )
                            }
                        }
                        item("meta-plugins") {
                            SettingsMetadataPluginsSummaryRow(
                                plugins = metadataPlugins,
                                onOpenSubpage = { metadataSubpage = METADATA_SUBPAGE_PLUGINS },
                            )
                        }
                        item("meta-progress") {
                            val fmt = remember { NumberFormat.getIntegerInstance(Locale.US) }
                            val progressSub = when {
                                libraryStats.total == 0 -> stringResource(R.string.settings_meta_progress_empty)
                                libraryStats.pending > 0 -> stringResource(
                                    R.string.settings_meta_progress_summary_pending,
                                    fmt.format(libraryStats.total),
                                    fmt.format(libraryStats.matched),
                                    fmt.format(libraryStats.pending),
                                    fmt.format(libraryStats.unmatched),
                                )
                                else -> stringResource(
                                    R.string.settings_meta_progress_summary,
                                    fmt.format(libraryStats.total),
                                    fmt.format(libraryStats.matched),
                                    fmt.format(libraryStats.unmatched),
                                )
                            }
                            SettingRow(
                                title = stringResource(R.string.settings_meta_progress_title),
                                sub = progressSub,
                                onClick = { metadataSubpage = METADATA_SUBPAGE_UNMATCHED },
                            ) {
                                Icon(WallIcons.ChevR, null, Modifier.size(28.dp), tint = Wall.Text2)
                            }
                        }
                    }
                }

                SettingsCategory.HOME -> Unit

                SettingsCategory.STREAM -> {
                    item("res") {
                        SettingRow(
                            title = stringResource(R.string.settings_resolution_title),
                            sub = snapshot.customResolutionLabel?.let {
                                stringResource(R.string.settings_resolution_custom_sub, it)
                            } ?: stringResource(R.string.settings_resolution_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    StreamResolution.R720P to stringResource(R.string.settings_res_720p),
                                    StreamResolution.R1080P to stringResource(R.string.settings_res_1080p),
                                    StreamResolution.R1440P to stringResource(R.string.settings_res_1440p),
                                    StreamResolution.R4K to stringResource(R.string.settings_res_4k),
                                ),
                                selected = snapshot.resolution,
                                onSelect = { update { StreamSettingsMapper.setResolution(store, it, headset) } },
                            )
                        }
                    }
                    item("fps") {
                        SettingRow(
                            title = stringResource(R.string.settings_fps_title),
                            sub = snapshot.customFpsLabel?.let {
                                stringResource(R.string.settings_fps_custom_sub, it)
                            } ?: stringResource(R.string.settings_fps_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    StreamFps.FPS_60 to stringResource(R.string.settings_fps_60),
                                    StreamFps.FPS_72 to stringResource(R.string.settings_fps_72),
                                    StreamFps.FPS_90 to stringResource(R.string.settings_fps_90),
                                ),
                                selected = snapshot.fps,
                                onSelect = { update { StreamSettingsMapper.setFps(store, it, headset) } },
                            )
                        }
                    }
                    if (snapshot.warn3dLag) {
                        item("3d-lag-warn") {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(Wall.Radius))
                                    .background(Wall.Surface)
                                    .padding(horizontal = 24.dp, vertical = 16.dp),
                            ) {
                                Notice(stringResource(R.string.settings_3d_lag_warning), WallIcons.Alert, danger = true)
                            }
                        }
                    }
                    item("bitrate") {
                        SettingRow(
                            title = stringResource(R.string.settings_bitrate_title),
                            sub = stringResource(R.string.settings_bitrate_sub, snapshot.bitrateMbps),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    BitratePreset.AUTO to stringResource(R.string.settings_bitrate_auto),
                                    BitratePreset.SMOOTH to stringResource(R.string.settings_bitrate_smooth),
                                    BitratePreset.SHARP to stringResource(R.string.settings_bitrate_sharp),
                                    BitratePreset.CUSTOM to stringResource(R.string.settings_bitrate_custom),
                                ),
                                selected = snapshot.bitratePreset,
                                onSelect = { update { StreamSettingsMapper.setBitratePreset(store, it, headset) } },
                            )
                        }
                    }
                    if (snapshot.bitratePreset == BitratePreset.CUSTOM) {
                        item("bitrate-custom") {
                            SettingRow(
                                title = stringResource(R.string.settings_bitrate_custom_title),
                                sub = stringResource(R.string.settings_bitrate_custom_sub),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    RoundButton(
                                        WallIcons.Minus,
                                        onClick = {
                                            update {
                                                StreamSettingsMapper.setCustomBitrateMbps(store, snapshot.bitrateMbps - 5)
                                            }
                                        },
                                        filled = true,
                                    )
                                    Text(
                                        stringResource(R.string.settings_bitrate_mbps, snapshot.bitrateMbps),
                                        style = WallType.Label.copy(fontFeatureSettings = "tnum"),
                                        modifier = Modifier.width(120.dp),
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    )
                                    RoundButton(
                                        WallIcons.Plus,
                                        onClick = {
                                            update {
                                                StreamSettingsMapper.setCustomBitrateMbps(store, snapshot.bitrateMbps + 5)
                                            }
                                        },
                                        filled = true,
                                    )
                                }
                            }
                        }
                    }
                    item("codec") {
                        SettingRow(
                            title = stringResource(R.string.settings_codec_title),
                            sub = snapshot.customCodecLabel?.let {
                                stringResource(R.string.settings_codec_custom_sub, it)
                            } ?: stringResource(R.string.settings_codec_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    StreamCodec.AUTO to stringResource(R.string.settings_codec_auto),
                                    StreamCodec.H264 to stringResource(R.string.settings_codec_h264),
                                    StreamCodec.HEVC to stringResource(R.string.settings_codec_hevc),
                                ),
                                selected = snapshot.codec,
                                onSelect = { update { StreamSettingsMapper.setCodec(store, it) } },
                            )
                        }
                    }
                    item("mouse") {
                        SettingRow(
                            title = stringResource(R.string.settings_mouse_title),
                            sub = stringResource(R.string.settings_mouse_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    MouseMode.RELATIVE to stringResource(R.string.settings_mouse_relative),
                                    MouseMode.ABSOLUTE to stringResource(R.string.settings_mouse_absolute),
                                ),
                                selected = snapshot.mouseMode,
                                onSelect = { update { StreamSettingsMapper.setMouseMode(store, it) } },
                            )
                        }
                    }
                    item("gamepad-shortcut") {
                        SettingRow(
                            title = stringResource(R.string.settings_gamepad_shortcut_title),
                            sub = stringResource(R.string.settings_gamepad_shortcut_sub),
                            vertical = true,
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    GamepadToggleShortcut.MENU_GRIP to stringResource(R.string.settings_shortcut_menu_grip),
                                    GamepadToggleShortcut.STICKS to stringResource(R.string.settings_shortcut_sticks),
                                    GamepadToggleShortcut.TRIGGERS_GRIPS to stringResource(R.string.settings_shortcut_triggers),
                                ),
                                selected = snapshot.gamepadShortcut,
                                onSelect = { update { StreamSettingsMapper.setGamepadShortcut(store, it) } },
                            )
                        }
                    }
                    item("multi-controller") {
                        SettingRow(
                            title = stringResource(R.string.settings_multi_controller_title),
                            sub = stringResource(R.string.settings_multi_controller_sub),
                        ) {
                            WallSwitch(snapshot.multiController) {
                                update { StreamSettingsMapper.setMultiController(store, it) }
                            }
                        }
                    }
                    item("flip-buttons") {
                        SettingRow(
                            title = stringResource(R.string.settings_flip_buttons_title),
                            sub = stringResource(R.string.settings_flip_buttons_sub),
                        ) {
                            WallSwitch(snapshot.flipFaceButtons) {
                                update { StreamSettingsMapper.setFlipFaceButtons(store, it) }
                            }
                        }
                    }
                    // Dreama Host (Mac): its own session settings, read when a Mac stream starts
                    item("dreama-heading") {
                        Column(Modifier.padding(top = 28.dp)) {
                            Text(stringResource(R.string.dreama_settings_title), style = WallType.Head)
                            Text(
                                stringResource(R.string.dreama_settings_sub),
                                style = WallType.Caption,
                                color = Wall.Text2,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                    item("dreama-res") {
                        SettingRow(
                            title = stringResource(R.string.dreama_settings_resolution),
                            sub = stringResource(R.string.dreama_settings_resolution_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    DreamaResolution.P1080 to stringResource(R.string.settings_res_1080p),
                                    DreamaResolution.P1440 to stringResource(R.string.settings_res_1440p),
                                    DreamaResolution.MATCH_MAC to stringResource(R.string.dreama_settings_res_match),
                                ),
                                selected = dreama.resolution,
                                onSelect = { v -> updateDreama { it.copy(resolution = v) } },
                            )
                        }
                    }
                    item("dreama-fps") {
                        SettingRow(
                            title = stringResource(R.string.dreama_settings_fps),
                            sub = stringResource(R.string.dreama_settings_fps_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(60 to "60", 30 to "30"),
                                selected = dreama.fps,
                                onSelect = { v -> updateDreama { it.copy(fps = v) } },
                            )
                        }
                    }
                    item("dreama-bitrate") {
                        SettingRow(
                            title = stringResource(R.string.dreama_settings_bitrate),
                            sub = stringResource(R.string.dreama_settings_bitrate_sub),
                        ) {
                            SegmentedControl(
                                options = DreamaHostSettings.BITRATE_CHOICES_MBPS.map {
                                    it to stringResource(R.string.dreama_settings_mbps, it)
                                },
                                selected = dreama.bitrateCapMbps,
                                onSelect = { v -> updateDreama { it.copy(bitrateCapMbps = v) } },
                            )
                        }
                    }
                    item("dreama-depth") {
                        SettingRow(
                            title = stringResource(R.string.dreama_settings_depth),
                            sub = stringResource(R.string.dreama_settings_depth_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    DreamaDepthSource.MAC to stringResource(R.string.dreama_depth_src_mac),
                                    DreamaDepthSource.DEVICE to stringResource(R.string.dreama_depth_src_device),
                                ),
                                selected = dreama.depthSource,
                                onSelect = { v -> updateDreama { it.copy(depthSource = v) } },
                            )
                        }
                    }
                    item("dreama-depth-align") {
                        SettingRow(
                            title = stringResource(R.string.dreama_settings_depth_align),
                            sub = stringResource(R.string.dreama_settings_depth_align_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    DreamaDepthAlign.EXACT to stringResource(R.string.dreama_depth_align_exact),
                                    DreamaDepthAlign.LOW_LATENCY to stringResource(R.string.dreama_depth_align_low),
                                ),
                                selected = dreama.depthAlign,
                                onSelect = { v -> updateDreama { it.copy(depthAlign = v) } },
                            )
                        }
                    }
                    item("dreama-mute") {
                        SettingRow(
                            title = stringResource(R.string.dreama_settings_mute),
                            sub = stringResource(R.string.dreama_settings_mute_sub),
                        ) {
                            WallSwitch(dreama.muteMac) { v -> updateDreama { it.copy(muteMac = v) } }
                        }
                    }
                    item("dreama-stats") {
                        SettingRow(
                            title = stringResource(R.string.dreama_settings_stats),
                            sub = stringResource(R.string.dreama_settings_stats_sub),
                        ) {
                            WallSwitch(dreama.statsOverlay) { v -> updateDreama { it.copy(statsOverlay = v) } }
                        }
                    }
                }

                SettingsCategory.PLAYBACK_3D -> {
                    item("remote-render-engine") {
                        val hostText = paletteGlobal.offloadHost.trim()
                        val probe = remoteGpuProbe
                        val probeSummary = when {
                            probe == null -> if (hostText.isNotEmpty()) {
                                stringResource(R.string.settings_remote_host_configured, hostText)
                            } else {
                                stringResource(R.string.settings_remote_host_unconfigured)
                            }
                            probe.reachable -> {
                                val caps = buildList {
                                    if (probe.vsrReady) add("超分就绪")
                                    if (probe.vfiReady) add("RIFE 2× 就绪")
                                }.ifEmpty { listOf("3D 立体就绪") }.joinToString(" · ")
                                stringResource(
                                    R.string.settings_remote_probe_ok,
                                    probe.gpuName ?: "远程 GPU",
                                    caps,
                                )
                            }
                            else -> stringResource(
                                R.string.settings_remote_probe_err,
                                probe.error ?: "不可达",
                            )
                        }
                        val selectedEngine = when {
                            paletteGlobal.renderEngine == PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_PRO2 ->
                                PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_PRO2
                            PreferenceConfiguration.isRemoteRenderEngine(paletteGlobal.renderEngine) ->
                                PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2
                            else -> PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL
                        }
                        SettingRow(
                            title = stringResource(R.string.settings_render_engine_title),
                            sub = probeSummary,
                            subDanger = probe != null && !probe.reachable,
                            vertical = true,
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                SegmentedControl(
                                    options = listOf(
                                        PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL to stringResource(R.string.settings_render_engine_local),
                                        PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2 to stringResource(R.string.settings_render_engine_remote_dav2),
                                        PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_PRO2 to stringResource(R.string.settings_render_engine_remote_pro2),
                                    ),
                                    selected = selectedEngine,
                                    onSelect = { eng -> updatePalette { it.copy(renderEngine = eng) } },
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    if (hostText.isNotEmpty()) {
                                        WallButton(
                                            text = if (probingRemoteGpu) {
                                                stringResource(R.string.settings_remote_probing_btn)
                                            } else {
                                                stringResource(R.string.settings_remote_probe_btn)
                                            },
                                            onClick = {
                                                if (probingRemoteGpu) return@WallButton
                                                probingRemoteGpu = true
                                                coroutineScope.launch {
                                                    try {
                                                        val res = withContext(Dispatchers.IO) {
                                                            RemoteStereoDiscovery.probeNow(
                                                                paletteGlobal.offloadHost,
                                                                paletteGlobal.offloadToken,
                                                            )
                                                        }
                                                        remoteGpuProbe = res
                                                    } finally {
                                                        probingRemoteGpu = false
                                                    }
                                                }
                                            },
                                            small = true,
                                            enabled = !probingRemoteGpu,
                                        )
                                    }
                                    WallButton(
                                        text = stringResource(R.string.settings_remote_open_console_btn),
                                        onClick = { nav.openRemoteConsole() },
                                        small = true,
                                    )
                                }
                            }
                        }
                    }
                    item("headset-sgsr") {
                        SettingRow(
                            title = stringResource(R.string.settings_headset_sgsr_title),
                            sub = stringResource(R.string.settings_headset_sgsr_sub),
                        ) {
                            WallSwitch(paletteGlobal.proxy4kFusion) { enabled ->
                                updatePalette { it.copy(proxy4kFusion = enabled) }
                            }
                        }
                    }
                    item("remote-vsr") {
                        val curVsr = PreferenceConfiguration.normalizeVsrMode(paletteGlobal.offloadVsrMode)
                        val vsrSub = when (curVsr) {
                            "auto" -> stringResource(R.string.settings_remote_vsr_sub_auto)
                            "fast" -> stringResource(R.string.settings_remote_vsr_sub_fast)
                            "live_action" -> stringResource(R.string.settings_remote_vsr_sub_live_action)
                            "anime" -> stringResource(R.string.settings_remote_vsr_sub_anime)
                            "cg" -> stringResource(R.string.settings_remote_vsr_sub_cg)
                            else -> stringResource(R.string.settings_remote_vsr_sub_off)
                        }
                        SettingRow(
                            title = stringResource(R.string.settings_remote_vsr_title),
                            sub = vsrSub,
                            vertical = true,
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    "off" to stringResource(R.string.settings_remote_vsr_off),
                                    "auto" to stringResource(R.string.settings_remote_vsr_auto),
                                    "fast" to stringResource(R.string.settings_remote_vsr_fast),
                                    "live_action" to stringResource(R.string.settings_remote_vsr_live_action),
                                    "anime" to stringResource(R.string.settings_remote_vsr_anime),
                                    "cg" to stringResource(R.string.settings_remote_vsr_cg),
                                ),
                                selected = curVsr,
                                onSelect = { mode -> updatePalette { it.copy(offloadVsrMode = mode) } },
                            )
                        }
                    }
                    item("remote-vfi") {
                        val curVfi = PreferenceConfiguration.normalizeVfiMode(paletteGlobal.offloadVfiMode)
                        SettingRow(
                            title = stringResource(R.string.settings_remote_vfi_title),
                            sub = stringResource(R.string.settings_remote_vfi_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    "off" to stringResource(R.string.settings_remote_vfi_off),
                                    "rife_2x" to stringResource(R.string.settings_remote_vfi_rife2x),
                                ),
                                selected = curVfi,
                                onSelect = { mode -> updatePalette { it.copy(offloadVfiMode = mode) } },
                            )
                        }
                    }
                    item("remote-inpaint") {
                        SettingRow(
                            title = stringResource(R.string.settings_remote_inpaint_title),
                            sub = stringResource(R.string.settings_remote_inpaint_sub),
                        ) {
                            WallSwitch(paletteGlobal.offloadInpaint) { enabled ->
                                updatePalette { it.copy(offloadInpaint = enabled) }
                            }
                        }
                    }
                    item("depth-strength") {
                        SettingRow(
                            title = stringResource(R.string.settings_depth_strength_title),
                            sub = stringResource(R.string.settings_depth_strength_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    DepthStrength.OFF to stringResource(R.string.settings_depth_off),
                                    DepthStrength.SOFT to stringResource(R.string.settings_depth_soft),
                                    DepthStrength.STANDARD to stringResource(R.string.settings_depth_standard),
                                    DepthStrength.STRONG to stringResource(R.string.settings_depth_strong),
                                ),
                                selected = snapshot.depthStrength,
                                onSelect = { update { StreamSettingsMapper.setDepthStrength(store, it) } },
                            )
                        }
                    }
                    item("depth-quality") {
                        SettingRow(
                            title = stringResource(R.string.settings_depth_quality_title),
                            sub = stringResource(R.string.settings_depth_quality_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    DepthQualityMode.SMOOTH to stringResource(R.string.settings_depth_smooth),
                                    DepthQualityMode.QUALITY to stringResource(R.string.settings_depth_quality),
                                ),
                                selected = snapshot.depthQuality,
                                onSelect = { update { StreamSettingsMapper.setDepthQuality(store, it) } },
                            )
                        }
                    }
                    item("depth-backend") {
                        SettingRow(
                            title = stringResource(R.string.settings_depth_backend_title),
                            sub = stringResource(R.string.settings_depth_backend_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    DepthBackendMode.AUTO to stringResource(R.string.settings_depth_backend_auto),
                                    DepthBackendMode.CPU to stringResource(R.string.settings_depth_backend_cpu),
                                    DepthBackendMode.GPU to stringResource(R.string.settings_depth_backend_gpu),
                                ),
                                selected = snapshot.depthBackend,
                                onSelect = { update { StreamSettingsMapper.setDepthBackend(store, it) } },
                            )
                        }
                    }
                    item("depth-aligned") {
                        SettingRow(
                            title = stringResource(R.string.settings_depth_aligned_title),
                            sub = stringResource(R.string.settings_depth_aligned_sub),
                        ) {
                            WallSwitch(snapshot.depthAligned) {
                                update { StreamSettingsMapper.setDepthAligned(store, it) }
                            }
                        }
                    }
                    item("dm-float") {
                        val floatLabel = if (paletteGlobal.floatPct <= 0) {
                            stringResource(R.string.vr_palette_float_flat)
                        } else {
                            "${paletteGlobal.floatPct}%"
                        }
                        SettingRow(
                            title = stringResource(R.string.settings_float_title),
                            sub = stringResource(R.string.settings_float_sub),
                            vertical = true,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                Text(
                                    stringResource(R.string.settings_float_auto_label),
                                    style = WallType.Caption,
                                    color = Wall.Text2,
                                )
                                WallSwitch(paletteGlobal.floatAuto) { auto ->
                                    updatePalette { it.copy(floatAuto = auto) }
                                }
                                Spacer(Modifier.width(12.dp))
                                RoundButton(
                                    WallIcons.Minus,
                                    onClick = {
                                        updatePalette {
                                            it.copy(floatPct = (it.floatPct - 5).coerceIn(0, 50))
                                        }
                                    },
                                    filled = true,
                                    enabled = paletteGlobal.floatPct > 0,
                                )
                                Text(
                                    floatLabel,
                                    style = WallType.Label.copy(fontFeatureSettings = "tnum"),
                                    modifier = Modifier.width(88.dp),
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                                RoundButton(
                                    WallIcons.Plus,
                                    onClick = {
                                        updatePalette {
                                            it.copy(floatPct = (it.floatPct + 5).coerceIn(0, 50))
                                        }
                                    },
                                    filled = true,
                                    enabled = paletteGlobal.floatPct < 50,
                                )
                            }
                        }
                    }
                    item("dm-layer") {
                        SettingRow(
                            title = stringResource(R.string.settings_depth_layer_title),
                            sub = stringResource(R.string.settings_depth_layer_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    DepthLayerLevel.OFF to stringResource(R.string.vr_palette_layer_off),
                                    DepthLayerLevel.SHALLOW to stringResource(R.string.vr_palette_layer_shallow),
                                    DepthLayerLevel.MEDIUM to stringResource(R.string.vr_palette_layer_medium),
                                    DepthLayerLevel.DEEP to stringResource(R.string.vr_palette_layer_deep),
                                ),
                                selected = paletteGlobal.depthLayer,
                                onSelect = { lv -> updatePalette { it.copy(depthLayer = lv) } },
                            )
                        }
                    }
                    item("sharpening") {
                        SettingRow(
                            title = stringResource(R.string.settings_sharpening_title),
                            sub = stringResource(R.string.settings_sharpening_sub),
                        ) {
                            WallSwitch(snapshot.sharpening) {
                                update { StreamSettingsMapper.setSharpening(store, it) }
                            }
                        }
                    }
                    item("supersampling") {
                        SettingRow(
                            title = stringResource(R.string.settings_supersampling_title),
                            sub = stringResource(R.string.settings_supersampling_sub),
                        ) {
                            WallSwitch(snapshot.supersampling) {
                                update { StreamSettingsMapper.setSupersampling(store, it) }
                            }
                        }
                    }
                }

                SettingsCategory.SCREEN_ENV -> {
                    item("screen-size") {
                        SettingRow(
                            title = stringResource(R.string.settings_screen_size_title),
                            sub = stringResource(
                                R.string.settings_screen_size_current_sub,
                                Math.round(snapshot.screenFovDeg),
                                snapshot.screenDiagonalInches,
                            ),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    ScreenSizePreset.SMALL to stringResource(R.string.settings_size_small),
                                    ScreenSizePreset.MEDIUM to stringResource(R.string.settings_size_medium),
                                    ScreenSizePreset.LARGE to stringResource(R.string.settings_size_large),
                                    ScreenSizePreset.GIANT to stringResource(R.string.settings_size_giant),
                                ),
                                selected = ScreenSizePreset.fromFovDegOrNull(snapshot.screenFovDeg),
                                onSelect = { update { StreamSettingsMapper.setScreenFovDeg(store, it.fovDeg) } },
                            )
                        }
                    }
                    item("screen-dist") {
                        SettingRow(
                            title = stringResource(R.string.settings_screen_dist_title),
                            sub = stringResource(
                                R.string.settings_screen_dist_current_sub,
                                String.format(java.util.Locale.US, "%.1f m", snapshot.actualScreenDistanceDm / 10f),
                            ),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    ScreenDistancePreset.NEAR to stringResource(R.string.settings_dist_near),
                                    ScreenDistancePreset.MEDIUM to stringResource(R.string.settings_dist_medium),
                                    ScreenDistancePreset.FAR to stringResource(R.string.settings_dist_far),
                                ),
                                selected = ScreenDistancePreset.fromDistanceDmOrNull(snapshot.actualScreenDistanceDm),
                                onSelect = { update { StreamSettingsMapper.setScreenDistanceMeters(store, it.meters) } },
                            )
                        }
                    }
                    item("curved") {
                        val disabledReason = snapshot.curvatureDisabledReason
                        val curveEnabled = disabledReason == null
                        val curveSub = when (disabledReason) {
                            CurvatureDisabledReason.IN_ROOM -> stringResource(R.string.vr_curve_disabled_in_room)
                            CurvatureDisabledReason.UNSUPPORTED_HEADSET -> stringResource(R.string.vr_curve_unsupported_headset)
                            null -> stringResource(R.string.settings_curved_sub)
                        }
                        val curveLabel = if (snapshot.actualCurvature <= 0) {
                            stringResource(R.string.settings_curved_flat_label)
                        } else {
                            stringResource(R.string.settings_curved_percent, snapshot.actualCurvature)
                        }
                        SettingRow(
                            title = stringResource(R.string.settings_curved_title),
                            sub = curveSub,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                RoundButton(
                                    WallIcons.Minus,
                                    onClick = {
                                        update {
                                            StreamSettingsMapper.setCurvaturePercent(
                                                store,
                                                snapshot.actualCurvature - com.limelight.binding.video.ScreenReadout.CURVATURE_STEP,
                                            )
                                        }
                                    },
                                    filled = true,
                                    enabled = curveEnabled && snapshot.actualCurvature > 0,
                                )
                                Text(
                                    curveLabel,
                                    style = WallType.Label.copy(fontFeatureSettings = "tnum"),
                                    color = if (curveEnabled) Wall.Text else Wall.Text3,
                                    modifier = Modifier.width(104.dp),
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                                RoundButton(
                                    WallIcons.Plus,
                                    onClick = {
                                        update {
                                            StreamSettingsMapper.setCurvaturePercent(
                                                store,
                                                snapshot.actualCurvature + com.limelight.binding.video.ScreenReadout.CURVATURE_STEP,
                                            )
                                        }
                                    },
                                    filled = true,
                                    enabled = curveEnabled && snapshot.actualCurvature < 100,
                                )
                            }
                        }
                    }
                    item("screen-face-viewer") {
                        SettingRow(
                            title = stringResource(R.string.settings_screen_face_viewer_title),
                            sub = stringResource(R.string.settings_screen_face_viewer_sub),
                        ) {
                            WallSwitch(snapshot.screenFaceViewer) {
                                update { StreamSettingsMapper.setScreenFaceViewer(store, it) }
                            }
                        }
                    }
                    item("env") {
                        SettingRow(
                            title = stringResource(R.string.settings_env_title),
                            sub = stringResource(R.string.settings_env_sub),
                            vertical = true,
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    VrEnvironmentPreset.PASSTHROUGH to stringResource(R.string.settings_env_passthrough),
                                    VrEnvironmentPreset.VOID to stringResource(R.string.settings_env_void),
                                    VrEnvironmentPreset.HOME_THEATER to stringResource(R.string.settings_env_theater),
                                    VrEnvironmentPreset.GRAND_CINEMA to stringResource(R.string.settings_env_cinema),
                                    VrEnvironmentPreset.MOONLIT_LAKE to "星夜镜湖",
                                    VrEnvironmentPreset.SYNTHWAVE to stringResource(R.string.settings_env_synthwave),
                                ),
                                selected = snapshot.environment,
                                onSelect = { update { StreamSettingsMapper.setEnvironment(store, it) } },
                            )
                        }
                    }
                    item("ambilight") {
                        SettingRow(
                            title = stringResource(R.string.settings_ambilight_title),
                            sub = stringResource(R.string.settings_ambilight_sub),
                        ) {
                            WallSwitch(snapshot.ambilight) {
                                update { StreamSettingsMapper.setAmbilight(store, it) }
                            }
                        }
                    }
                    item("doff") {
                        SettingRow(
                            title = stringResource(R.string.settings_doff_title),
                            sub = stringResource(R.string.settings_doff_sub),
                        ) {
                            WallSwitch(snapshot.doffGrace) {
                                update { StreamSettingsMapper.setDoffGrace(store, it) }
                            }
                        }
                    }
                    item("reset-pose") {
                        SettingRow(
                            title = stringResource(R.string.settings_reset_pose_title),
                            sub = if (resetPoseConfirmed) stringResource(R.string.settings_reset_pose_done)
                            else stringResource(R.string.settings_reset_pose_sub),
                        ) {
                            WallButton(
                                stringResource(R.string.settings_reset_pose_btn),
                                {
                                    update { StreamSettingsMapper.resetScreenPose(store) }
                                    resetPoseConfirmed = true
                                },
                                small = true,
                            )
                        }
                    }
                }

                SettingsCategory.DANMAKU_SUBTITLE -> {
                    item("dm-on") {
                        SettingRow(
                            title = stringResource(R.string.settings_danmaku_on_title),
                            sub = stringResource(R.string.settings_danmaku_on_sub),
                        ) {
                            WallSwitch(paletteGlobal.danmakuOn) { on ->
                                updatePalette { it.copy(danmakuOn = on) }
                            }
                        }
                    }
                    item("dm-pos") {
                        SettingRow(
                            title = stringResource(R.string.settings_danmaku_pos_title),
                            sub = stringResource(R.string.settings_danmaku_pos_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    DanmakuPosition.ABOVE to stringResource(R.string.vr_palette_dm_pos_above),
                                    DanmakuPosition.BELOW to stringResource(R.string.vr_palette_dm_pos_below),
                                    DanmakuPosition.SURROUND to stringResource(R.string.vr_palette_dm_pos_surround),
                                    DanmakuPosition.CROSS to stringResource(R.string.vr_palette_dm_pos_cross),
                                    DanmakuPosition.INSIDE to stringResource(R.string.vr_palette_dm_pos_inside),
                                ),
                                selected = paletteGlobal.danmakuPosition,
                                onSelect = { pos -> updatePalette { it.copy(danmakuPosition = pos) } },
                            )
                        }
                    }
                    item("dm-width") {
                        val isInside = paletteGlobal.danmakuPosition == DanmakuPosition.INSIDE
                        val isSurround = paletteGlobal.danmakuPosition == DanmakuPosition.SURROUND
                        val widthFixed = isInside || isSurround
                        // B7: ABOVE/BELOW minimum overhang is 4 deg (S+8 deg), matching CROSS.
                        val minE = DanmakuDepthMath.STRIP_MIN_OVERHANG_DEG
                        val maxE = ((100f - snapshot.screenFovDeg) * 0.5f).coerceIn(minE, 25f)
                        val savedE = paletteGlobal.activeDanmakuOverhangDeg()
                        val displayE = savedE.coerceIn(minE, maxE)
                        val totalW = when {
                            isInside -> snapshot.screenFovDeg.roundToInt()
                            isSurround -> DanmakuDepthMath.SURROUND_SPAN_DEG.roundToInt()
                            else -> (snapshot.screenFovDeg + 2f * displayE).roundToInt()
                        }
                        SettingRow(
                            title = stringResource(R.string.settings_danmaku_width_title),
                            sub = when {
                                isInside -> stringResource(R.string.vr_palette_dm_width_inside_disabled)
                                isSurround -> stringResource(R.string.vr_palette_dm_width_surround_disabled)
                                else -> stringResource(R.string.settings_danmaku_width_sub)
                            },
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                RoundButton(
                                    WallIcons.Minus,
                                    onClick = {
                                        updatePalette {
                                            val nextE = (displayE - 1f).coerceIn(minE, maxE)
                                            if (savedE > maxE + 0.05f && nextE >= maxE - 0.05f) it
                                            else it.withActiveDanmakuOverhang(nextE)
                                        }
                                    },
                                    filled = true,
                                    enabled = !widthFixed && displayE > minE + 0.1f,
                                )
                                Text(
                                    "${totalW}°",
                                    style = WallType.Label.copy(fontFeatureSettings = "tnum"),
                                    color = if (widthFixed) Wall.Text3 else Wall.Text,
                                    modifier = Modifier.width(88.dp),
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                                RoundButton(
                                    WallIcons.Plus,
                                    onClick = {
                                        updatePalette {
                                            if (savedE > maxE + 0.05f) it
                                            else it.withActiveDanmakuOverhang((savedE + 1f).coerceIn(minE, maxE))
                                        }
                                    },
                                    filled = true,
                                    enabled = !widthFixed && savedE < maxE - 0.1f,
                                )
                            }
                        }
                    }
                    if (paletteGlobal.danmakuPosition == DanmakuPosition.ABOVE
                        || paletteGlobal.danmakuPosition == DanmakuPosition.BELOW
                    ) {
                        item("dm-gap") {
                            val minG = if (paletteGlobal.danmakuPosition == DanmakuPosition.ABOVE) {
                                DanmakuDepthMath.ABOVE_MIN_GAP_DEG
                            } else {
                                DanmakuDepthMath.BELOW_MIN_GAP_DEG
                            }
                            val curG = paletteGlobal.activeDanmakuGapDeg()
                            val gapLabel = if (curG < -0.05f) {
                                stringResource(
                                    R.string.vr_palette_dm_gap_overlap_fmt,
                                    String.format(java.util.Locale.US, "%.1f", abs(curG)),
                                )
                            } else if (abs(curG) < 0.05f) {
                                "0.0°"
                            } else {
                                String.format(java.util.Locale.US, "+%.1f°", curG)
                            }
                            SettingRow(
                                title = stringResource(R.string.settings_danmaku_gap_title),
                                sub = stringResource(R.string.settings_danmaku_gap_sub),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    RoundButton(
                                        WallIcons.Minus,
                                        onClick = {
                                            updatePalette {
                                                it.withActiveDanmakuGap((curG - 0.5f).coerceIn(minG, 6.0f))
                                            }
                                        },
                                        filled = true,
                                        enabled = curG > minG + 0.05f,
                                    )
                                    Text(
                                        gapLabel,
                                        style = WallType.Label.copy(fontFeatureSettings = "tnum"),
                                        modifier = Modifier.width(116.dp),
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    )
                                    RoundButton(
                                        WallIcons.Plus,
                                        onClick = {
                                            updatePalette {
                                                it.withActiveDanmakuGap((curG + 0.5f).coerceIn(minG, 6.0f))
                                            }
                                        },
                                        filled = true,
                                        enabled = curG < 5.95f,
                                    )
                                }
                            }
                        }
                    }
                    if (paletteGlobal.danmakuPosition == DanmakuPosition.ABOVE
                        || paletteGlobal.danmakuPosition == DanmakuPosition.BELOW
                        || paletteGlobal.danmakuPosition == DanmakuPosition.SURROUND
                    ) {
                        item("dm-rows") {
                            val curR = paletteGlobal.activeDanmakuRows()
                            SettingRow(
                                title = stringResource(R.string.settings_danmaku_rows_title),
                                sub = stringResource(R.string.settings_danmaku_rows_sub),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    RoundButton(
                                        WallIcons.Minus,
                                        onClick = {
                                            updatePalette { it.withActiveDanmakuRows((curR - 1).coerceIn(1, 5)) }
                                        },
                                        filled = true,
                                        enabled = curR > 1,
                                    )
                                    Text(
                                        stringResource(R.string.vr_palette_dm_rows_fmt, curR),
                                        style = WallType.Label.copy(fontFeatureSettings = "tnum"),
                                        modifier = Modifier.width(88.dp),
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    )
                                    RoundButton(
                                        WallIcons.Plus,
                                        onClick = {
                                            updatePalette { it.withActiveDanmakuRows((curR + 1).coerceIn(1, 5)) }
                                        },
                                        filled = true,
                                        enabled = curR < 5,
                                    )
                                }
                            }
                        }
                    }
                    item("dm-backing") {
                        SettingRow(
                            title = stringResource(R.string.settings_danmaku_backing_title),
                            sub = stringResource(R.string.settings_danmaku_backing_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    DanmakuBackingMode.AUTO to stringResource(R.string.settings_danmaku_backing_auto),
                                    DanmakuBackingMode.OFF to stringResource(R.string.settings_danmaku_backing_off),
                                    DanmakuBackingMode.ON to stringResource(R.string.settings_danmaku_backing_on),
                                ),
                                selected = paletteGlobal.danmakuBackingMode,
                                onSelect = { m -> updatePalette { it.copy(danmakuBackingMode = m) } },
                            )
                        }
                    }
                    item("dm-shadow") {
                        SettingRow(
                            title = stringResource(R.string.settings_danmaku_shadow_title),
                            sub = stringResource(R.string.settings_danmaku_shadow_sub),
                        ) {
                            WallSwitch(paletteGlobal.danmakuShadowOn) { on ->
                                updatePalette { it.copy(danmakuShadowOn = on) }
                            }
                        }
                    }
                    item("dm-reset-zone") {
                        SettingRow(
                            title = stringResource(R.string.settings_danmaku_reset_zone_title),
                            sub = if (resetDmZoneConfirmed) {
                                stringResource(R.string.settings_danmaku_reset_zone_done)
                            } else {
                                stringResource(R.string.settings_danmaku_reset_zone_sub)
                            },
                        ) {
                            WallButton(
                                text = stringResource(R.string.settings_danmaku_reset_zone_btn),
                                onClick = {
                                    updatePalette { PaletteStore.resetDanmakuZoneDefaults(it) }
                                    resetDmZoneConfirmed = true
                                },
                                small = true,
                            )
                        }
                    }
                    if (BuildConfig.DEBUG) {
                        item("dm-debug-lift-inside") {
                            SettingRow(
                                title = stringResource(R.string.settings_debug_lift_inside_title),
                                sub = stringResource(R.string.settings_debug_lift_inside_sub),
                            ) {
                                WallSwitch(paletteGlobal.debugLiftInsideCap) { on ->
                                    updatePalette { it.copy(debugLiftInsideCap = on) }
                                }
                            }
                        }
                    }
                    if (paletteGlobal.danmakuPosition == DanmakuPosition.CROSS
                        || paletteGlobal.danmakuPosition == DanmakuPosition.INSIDE
                    ) {
                        item("dm-area") {
                            SettingRow(
                                title = stringResource(R.string.settings_danmaku_area_title),
                                sub = stringResource(R.string.settings_danmaku_area_sub),
                            ) {
                                SegmentedControl(
                                    options = listOf(
                                        DanmakuArea.FULL to stringResource(R.string.vr_palette_area_full),
                                        DanmakuArea.HALF to stringResource(R.string.vr_palette_area_half),
                                        DanmakuArea.QUARTER to stringResource(R.string.vr_palette_area_quarter),
                                    ),
                                    selected = paletteGlobal.danmakuArea,
                                    onSelect = { area -> updatePalette { it.copy(danmakuArea = area) } },
                                )
                            }
                        }
                    }
                    item("dm-opacity") {
                        SettingRow(
                            title = stringResource(R.string.settings_danmaku_opacity_title),
                            sub = stringResource(R.string.settings_danmaku_opacity_sub),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                RoundButton(
                                    WallIcons.Minus,
                                    onClick = {
                                        updatePalette {
                                            it.copy(danmakuOpacityPct = (it.danmakuOpacityPct - 5).coerceIn(20, 100))
                                        }
                                    },
                                    filled = true,
                                    enabled = paletteGlobal.danmakuOpacityPct > 20,
                                )
                                Text(
                                    stringResource(R.string.settings_danmaku_opacity_pct, paletteGlobal.danmakuOpacityPct),
                                    style = WallType.Label.copy(fontFeatureSettings = "tnum"),
                                    modifier = Modifier.width(88.dp),
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                                RoundButton(
                                    WallIcons.Plus,
                                    onClick = {
                                        updatePalette {
                                            it.copy(danmakuOpacityPct = (it.danmakuOpacityPct + 5).coerceIn(20, 100))
                                        }
                                    },
                                    filled = true,
                                    enabled = paletteGlobal.danmakuOpacityPct < 100,
                                )
                            }
                        }
                    }
                    item("dm-size") {
                        SettingRow(
                            title = stringResource(R.string.settings_danmaku_size_title),
                            sub = stringResource(R.string.settings_danmaku_size_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    TextSizeTier.SMALL to stringResource(R.string.settings_size_small),
                                    TextSizeTier.MEDIUM to stringResource(R.string.settings_size_medium),
                                    TextSizeTier.LARGE to stringResource(R.string.settings_size_large),
                                ),
                                selected = paletteGlobal.danmakuSize,
                                onSelect = { sz -> updatePalette { it.copy(danmakuSize = sz) } },
                            )
                        }
                    }
                    item("dm-speed") {
                        SettingRow(
                            title = stringResource(R.string.settings_danmaku_speed_title),
                            sub = stringResource(R.string.settings_danmaku_speed_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    DanmakuSpeed.SLOW to stringResource(R.string.vr_palette_speed_slow),
                                    DanmakuSpeed.NORMAL to stringResource(R.string.vr_palette_speed_normal),
                                    DanmakuSpeed.FAST to stringResource(R.string.vr_palette_speed_fast),
                                ),
                                selected = paletteGlobal.danmakuSpeed,
                                onSelect = { sp -> updatePalette { it.copy(danmakuSpeed = sp) } },
                            )
                        }
                    }
                    item("dm-density") {
                        SettingRow(
                            title = stringResource(R.string.settings_danmaku_density_title),
                            sub = stringResource(R.string.settings_danmaku_density_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    DanmakuDensity.SPARSE to stringResource(R.string.settings_danmaku_density_sparse),
                                    DanmakuDensity.MEDIUM to stringResource(R.string.settings_danmaku_density_medium),
                                    DanmakuDensity.DENSE to stringResource(R.string.settings_danmaku_density_dense),
                                ),
                                selected = paletteGlobal.danmakuDensity,
                                onSelect = { d -> updatePalette { it.copy(danmakuDensity = d) } },
                            )
                        }
                    }
                    item("dm-merge") {
                        SettingRow(
                            title = stringResource(R.string.settings_danmaku_merge_title),
                            sub = stringResource(R.string.settings_danmaku_merge_sub),
                        ) {
                            WallSwitch(paletteGlobal.danmakuMergeDuplicates) { m ->
                                updatePalette { it.copy(danmakuMergeDuplicates = m) }
                            }
                        }
                    }
                    item("dm-curve") {
                        SettingRow(
                            title = stringResource(R.string.settings_danmaku_curve_title),
                            sub = stringResource(R.string.settings_danmaku_curve_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    DanmakuCurvatureMode.FOLLOW_SCREEN to stringResource(R.string.settings_danmaku_curve_follow),
                                    DanmakuCurvatureMode.FLAT to stringResource(R.string.settings_danmaku_curve_flat),
                                    DanmakuCurvatureMode.CUSTOM to stringResource(R.string.settings_danmaku_curve_custom),
                                ),
                                selected = paletteGlobal.danmakuCurvatureMode,
                                onSelect = { mode -> updatePalette { it.copy(danmakuCurvatureMode = mode) } },
                            )
                        }
                    }
                    if (paletteGlobal.danmakuCurvatureMode == DanmakuCurvatureMode.CUSTOM) {
                        item("dm-curve-custom") {
                            val customCurve = paletteGlobal.danmakuCustomCurvaturePct
                            val customLabel = if (customCurve <= 0) {
                                stringResource(R.string.settings_curved_flat_label)
                            } else {
                                stringResource(R.string.settings_curved_percent, customCurve)
                            }
                            SettingRow(
                                title = stringResource(R.string.settings_danmaku_curve_custom_title),
                                sub = stringResource(R.string.settings_danmaku_curve_custom_sub),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    RoundButton(
                                        WallIcons.Minus,
                                        onClick = {
                                            updatePalette {
                                                it.copy(
                                                    danmakuCustomCurvaturePct = ScreenReadout.quantizeCurvature(
                                                        it.danmakuCustomCurvaturePct - ScreenReadout.CURVATURE_STEP,
                                                    ),
                                                )
                                            }
                                        },
                                        filled = true,
                                        enabled = customCurve > 0,
                                    )
                                    Text(
                                        customLabel,
                                        style = WallType.Label.copy(fontFeatureSettings = "tnum"),
                                        modifier = Modifier.width(104.dp),
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    )
                                    RoundButton(
                                        WallIcons.Plus,
                                        onClick = {
                                            updatePalette {
                                                it.copy(
                                                    danmakuCustomCurvaturePct = ScreenReadout.quantizeCurvature(
                                                        it.danmakuCustomCurvaturePct + ScreenReadout.CURVATURE_STEP,
                                                    ),
                                                )
                                            }
                                        },
                                        filled = true,
                                        enabled = customCurve < 100,
                                    )
                                }
                            }
                        }
                    }
                    item("sub-lang") {
                        SettingRow(
                            title = stringResource(R.string.settings_sub_lang_title),
                            sub = stringResource(R.string.settings_sub_lang_sub),
                            vertical = true,
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    SubtitleDefaultLang.SYSTEM to stringResource(R.string.settings_sub_lang_system),
                                    SubtitleDefaultLang.ZH_HANS to stringResource(R.string.settings_sub_lang_zh_hans),
                                    SubtitleDefaultLang.ZH_HANT to stringResource(R.string.settings_sub_lang_zh_hant),
                                    SubtitleDefaultLang.EN to stringResource(R.string.settings_sub_lang_en),
                                    SubtitleDefaultLang.JA to stringResource(R.string.settings_sub_lang_ja),
                                    SubtitleDefaultLang.OFF to stringResource(R.string.settings_sub_lang_off),
                                ),
                                selected = paletteGlobal.subtitleDefaultLang,
                                onSelect = { lang -> updatePalette { it.copy(subtitleDefaultLang = lang) } },
                            )
                        }
                    }
                    item("sub-size") {
                        SettingRow(
                            title = stringResource(R.string.settings_sub_size_title),
                            sub = stringResource(R.string.settings_sub_size_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    TextSizeTier.SMALL to stringResource(R.string.settings_size_small),
                                    TextSizeTier.MEDIUM to stringResource(R.string.settings_size_medium),
                                    TextSizeTier.LARGE to stringResource(R.string.settings_size_large),
                                ),
                                selected = paletteGlobal.subtitleTextSize,
                                onSelect = { sz -> updatePalette { it.copy(subtitleTextSize = sz) } },
                            )
                        }
                    }
                    item("sub-pos-mode") {
                        SettingRow(
                            title = stringResource(R.string.settings_sub_pos_mode_title),
                            sub = stringResource(R.string.settings_sub_pos_mode_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    SubtitlePosition.BELOW to stringResource(R.string.vr_palette_sub_pos_below),
                                    SubtitlePosition.INSIDE to stringResource(R.string.vr_palette_sub_pos_inside),
                                ),
                                selected = paletteGlobal.subtitlePosition,
                                onSelect = { pos -> updatePalette { it.copy(subtitlePosition = pos) } },
                            )
                        }
                    }
                    if (paletteGlobal.subtitlePosition == SubtitlePosition.INSIDE) {
                        item("sub-pos") {
                            val posTenths = Math.round(paletteGlobal.subtitlePosDeg * 10f)
                            val posLabel = if (posTenths % 10 == 0) {
                                "${posTenths / 10}°"
                            } else {
                                String.format(java.util.Locale.US, "%.1f°", posTenths / 10f)
                            }
                            SettingRow(
                                title = stringResource(R.string.settings_sub_pos_title),
                                sub = stringResource(R.string.settings_sub_pos_sub),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    RoundButton(
                                        WallIcons.Minus,
                                        onClick = {
                                            updatePalette {
                                                it.copy(subtitlePosDeg = (it.subtitlePosDeg - 0.5f).coerceIn(1.0f, 12.0f))
                                            }
                                        },
                                        filled = true,
                                        enabled = paletteGlobal.subtitlePosDeg > 1.05f,
                                    )
                                    Text(
                                        posLabel,
                                        style = WallType.Label.copy(fontFeatureSettings = "tnum"),
                                        modifier = Modifier.width(88.dp),
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    )
                                    RoundButton(
                                        WallIcons.Plus,
                                        onClick = {
                                            updatePalette {
                                                it.copy(subtitlePosDeg = (it.subtitlePosDeg + 0.5f).coerceIn(1.0f, 12.0f))
                                            }
                                        },
                                        filled = true,
                                        enabled = paletteGlobal.subtitlePosDeg < 11.95f,
                                    )
                                }
                            }
                        }
                    }
                    item("sub-bg") {
                        SettingRow(
                            title = stringResource(R.string.settings_sub_bg_title),
                            sub = stringResource(R.string.settings_sub_bg_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    SubtitleBackgroundMode.NONE to stringResource(R.string.vr_palette_sub_bg_none),
                                    SubtitleBackgroundMode.SEMI_TRANSPARENT to stringResource(R.string.vr_palette_sub_bg_semi),
                                ),
                                selected = paletteGlobal.subtitleBackground,
                                onSelect = { bg -> updatePalette { it.copy(subtitleBackground = bg) } },
                            )
                        }
                    }
                    item("sub-curve") {
                        SettingRow(
                            title = stringResource(R.string.settings_sub_curve_title),
                            sub = stringResource(R.string.settings_sub_curve_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    DanmakuCurvatureMode.FOLLOW_SCREEN to stringResource(R.string.settings_danmaku_curve_follow),
                                    DanmakuCurvatureMode.FLAT to stringResource(R.string.settings_danmaku_curve_flat),
                                    DanmakuCurvatureMode.CUSTOM to stringResource(R.string.settings_danmaku_curve_custom),
                                ),
                                selected = paletteGlobal.subtitleCurvatureMode,
                                onSelect = { mode -> updatePalette { it.copy(subtitleCurvatureMode = mode) } },
                            )
                        }
                    }
                    if (paletteGlobal.subtitleCurvatureMode == DanmakuCurvatureMode.CUSTOM) {
                        item("sub-curve-custom") {
                            val customCurve = paletteGlobal.subtitleCustomCurvaturePct
                            val customLabel = if (customCurve <= 0) {
                                stringResource(R.string.settings_curved_flat_label)
                            } else {
                                stringResource(R.string.settings_curved_percent, customCurve)
                            }
                            SettingRow(
                                title = stringResource(R.string.settings_sub_curve_custom_title),
                                sub = stringResource(R.string.settings_sub_curve_custom_sub),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    RoundButton(
                                        WallIcons.Minus,
                                        onClick = {
                                            updatePalette {
                                                it.copy(
                                                    subtitleCustomCurvaturePct = ScreenReadout.quantizeCurvature(
                                                        it.subtitleCustomCurvaturePct - ScreenReadout.CURVATURE_STEP,
                                                    ),
                                                )
                                            }
                                        },
                                        filled = true,
                                        enabled = customCurve > 0,
                                    )
                                    Text(
                                        customLabel,
                                        style = WallType.Label.copy(fontFeatureSettings = "tnum"),
                                        modifier = Modifier.width(104.dp),
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    )
                                    RoundButton(
                                        WallIcons.Plus,
                                        onClick = {
                                            updatePalette {
                                                it.copy(
                                                    subtitleCustomCurvaturePct = ScreenReadout.quantizeCurvature(
                                                        it.subtitleCustomCurvaturePct + ScreenReadout.CURVATURE_STEP,
                                                    ),
                                                )
                                            }
                                        },
                                        filled = true,
                                        enabled = customCurve < 100,
                                    )
                                }
                            }
                        }
                    }
                }

                SettingsCategory.CAST -> {
                    item("device-name") {
                        SettingRow(
                            title = stringResource(R.string.settings_device_name_title),
                            sub = stringResource(R.string.settings_device_name_sub),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(20.dp),
                            ) {
                                Text(dlna.name, style = WallType.Label, color = Wall.Accent)
                                WallButton(
                                    stringResource(R.string.settings_device_name_edit),
                                    { showRenameSheet = true },
                                    small = true,
                                )
                            }
                        }
                    }
                }

                SettingsCategory.INPUT -> {
                    item("trigger-screen-adjust") {
                        SettingRow(
                            title = stringResource(R.string.settings_trigger_screen_adjust_title),
                            sub = stringResource(R.string.settings_trigger_screen_adjust_sub),
                        ) {
                            WallSwitch(snapshot.triggerScreenAdjust) {
                                update { StreamSettingsMapper.setTriggerScreenAdjust(store, it) }
                            }
                        }
                    }
                    item("palette-hand") {
                        SettingRow(
                            title = stringResource(R.string.settings_palette_hand_title),
                            sub = stringResource(R.string.settings_palette_hand_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    PaletteHand.LEFT to stringResource(R.string.settings_palette_hand_left),
                                    PaletteHand.RIGHT to stringResource(R.string.settings_palette_hand_right),
                                ),
                                selected = snapshot.paletteHand,
                                onSelect = { update { StreamSettingsMapper.setPaletteHand(store, it) } },
                            )
                        }
                    }
                    if (BuildConfig.DEBUG) {
                        item("palette-debug-poke") {
                            SettingRow(
                                title = stringResource(R.string.settings_palette_debug_poke_title),
                                sub = stringResource(R.string.settings_palette_debug_poke_sub),
                            ) {
                                WallSwitch(snapshot.debugPalettePoke) {
                                    update { StreamSettingsMapper.setDebugPalettePoke(store, it) }
                                }
                            }
                        }
                        item("palette-debug-hand-raise") {
                            SettingRow(
                                title = stringResource(R.string.settings_palette_debug_hand_raise_title),
                                sub = stringResource(R.string.settings_palette_debug_hand_raise_sub),
                            ) {
                                WallSwitch(snapshot.debugPaletteHandRaise) {
                                    update { StreamSettingsMapper.setDebugPaletteHandRaise(store, it) }
                                }
                            }
                        }
                        item("palette-debug-hand-poke") {
                            SettingRow(
                                title = stringResource(R.string.settings_palette_debug_hand_poke_title),
                                sub = stringResource(R.string.settings_palette_debug_hand_poke_sub),
                            ) {
                                WallSwitch(snapshot.debugPaletteHandPoke) {
                                    update { StreamSettingsMapper.setDebugPaletteHandPoke(store, it) }
                                }
                            }
                        }
                    }
                    item("hand-tracking") {
                        SettingRow(
                            title = stringResource(R.string.settings_hand_tracking_title),
                            sub = stringResource(R.string.settings_hand_tracking_sub),
                        ) {
                            WallSwitch(snapshot.handTracking) {
                                update { StreamSettingsMapper.setHandTracking(store, it) }
                            }
                        }
                    }
                    item("show-ray") {
                        SettingRow(
                            title = stringResource(R.string.settings_show_ray_title),
                            sub = stringResource(R.string.settings_show_ray_sub),
                        ) {
                            WallSwitch(snapshot.showRay) {
                                update { StreamSettingsMapper.setShowRay(store, it) }
                            }
                        }
                    }
                    item("controller-look") {
                        SettingRow(
                            title = stringResource(R.string.settings_controller_look_title),
                            sub = stringResource(R.string.settings_controller_look_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    ControllerLook.HAND to stringResource(R.string.settings_controller_look_hand),
                                    ControllerLook.CONTROLLER to stringResource(R.string.settings_controller_look_controller),
                                ),
                                selected = snapshot.controllerLook,
                                onSelect = { update { StreamSettingsMapper.setControllerLook(store, it) } },
                            )
                        }
                    }
                    item("pointer-sleep") {
                        SettingRow(
                            title = stringResource(R.string.settings_pointer_sleep_title),
                            sub = stringResource(R.string.settings_pointer_sleep_sub),
                        ) {
                            WallSwitch(snapshot.pointerSleep) {
                                update { StreamSettingsMapper.setPointerSleep(store, it) }
                            }
                        }
                    }
                    item("head-aim") {
                        SettingRow(
                            title = stringResource(R.string.settings_head_aim_title),
                            sub = stringResource(R.string.settings_head_aim_sub),
                        ) {
                            WallSwitch(snapshot.headAim) {
                                update { StreamSettingsMapper.setHeadAim(store, it) }
                            }
                        }
                    }
                    item("click-sound") {
                        SettingRow(
                            title = stringResource(R.string.settings_click_sound_title),
                            sub = stringResource(R.string.settings_click_sound_sub),
                        ) {
                            WallSwitch(snapshot.clickSound) {
                                update { StreamSettingsMapper.setClickSound(store, it) }
                            }
                        }
                    }
                }

                SettingsCategory.PRIVACY -> {
                    item("privacy-pin") {
                        SettingRow(
                            title = stringResource(R.string.privacy_settings_pin_title),
                            sub = stringResource(
                                when {
                                    privacy.resetPending -> R.string.privacy_settings_pin_sub_resetting
                                    privacy.pinSet -> R.string.privacy_settings_pin_sub_set
                                    else -> R.string.privacy_settings_pin_sub_unset
                                },
                            ),
                        ) {
                            WallButton(
                                text = stringResource(
                                    if (privacy.pinSet) R.string.privacy_settings_pin_change_btn else R.string.privacy_settings_pin_create_btn,
                                ),
                                onClick = { if (privacy.pinSet) nav.changePrivacyPin() else nav.createPrivacyPin() },
                                small = true,
                                // No new PIN before 忘记密码 has deleted what the old one guarded
                                enabled = privacy.loaded && !privacy.resetPending,
                            )
                        }
                    }
                    item("privacy-sources") {
                        SettingRow(
                            title = stringResource(R.string.privacy_settings_sources_title),
                            sub = stringResource(
                                R.string.privacy_settings_sources_sub,
                                privacy.hiddenIds.size,
                                privacy.lockedIds.size,
                            ),
                            onClick = { nav.openSources(SourcesTab.SOURCES) },
                        ) {
                            SettingRowValueChevron(stringResource(R.string.privacy_settings_sources_btn))
                        }
                    }
                    item("privacy-lock-now") {
                        val open = privacy.unlocked && privacy.lockedIds.isNotEmpty()
                        SettingRow(
                            title = stringResource(R.string.privacy_settings_lock_title),
                            sub = stringResource(
                                if (open) R.string.privacy_settings_lock_sub_open else R.string.privacy_settings_lock_sub_closed,
                            ),
                        ) {
                            WallButton(
                                text = stringResource(R.string.privacy_settings_lock_btn),
                                onClick = {
                                    model.lockPrivacyNow()
                                    nav.toast(context.getString(R.string.privacy_locked_toast))
                                },
                                small = true,
                                enabled = privacy.unlocked,
                            )
                        }
                    }
                    // Also while a 忘记密码 is left unfinished, so it can be run again
                    if (privacy.pinSet || privacy.resetPending) {
                        item("privacy-forgot") {
                            SettingRow(
                                title = stringResource(R.string.privacy_settings_forgot_title),
                                sub = stringResource(R.string.privacy_settings_forgot_sub),
                            ) {
                                WallButton(
                                    text = stringResource(R.string.privacy_settings_forgot_btn),
                                    onClick = { nav.forgotPrivacyPin() },
                                    kind = ButtonKind.Ghost,
                                    small = true,
                                )
                            }
                        }
                    }
                    item("remember-search-history") {
                        SettingRow(
                            title = stringResource(R.string.settings_remember_search_title),
                            sub = stringResource(R.string.settings_remember_search_sub),
                        ) {
                            WallSwitch(snapshot.rememberSearchHistory) { enabled ->
                                update {
                                    StreamSettingsMapper.setRememberSearchHistory(store, enabled)
                                    model.setRememberSearchHistory(enabled)
                                }
                            }
                        }
                    }
                    item("file-log") {
                        SettingRow(
                            title = stringResource(R.string.settings_log_title),
                            sub = stringResource(R.string.settings_log_sub),
                        ) {
                            SegmentedControl(
                                options = listOf(
                                    FileLogMode.OFF to stringResource(R.string.settings_log_off),
                                    FileLogMode.BASIC to stringResource(R.string.settings_log_basic),
                                    FileLogMode.VERBOSE to stringResource(R.string.settings_log_verbose),
                                ),
                                selected = snapshot.fileLog,
                                onSelect = { update { StreamSettingsMapper.setFileLog(store, it) } },
                            )
                        }
                    }
                    item("reset-pairing") {
                        SettingRow(
                            title = stringResource(R.string.settings_reset_pairing_title),
                            sub = when (resetPairingResult) {
                                true -> stringResource(R.string.settings_reset_pairing_done)
                                false -> stringResource(R.string.settings_reset_pairing_failed)
                                null -> stringResource(R.string.settings_reset_pairing_sub)
                            },
                        ) {
                            WallButton(
                                text = stringResource(R.string.settings_reset_pairing_btn),
                                onClick = { showResetPairingConfirm = true },
                                small = true,
                                enabled = !resettingPairing,
                            )
                        }
                    }
                }

                SettingsCategory.ABOUT -> {
                    item("about-brand") {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Wall.Radius))
                                .background(Wall.Surface)
                                .padding(28.dp),
                        ) {
                            Text(stringResource(R.string.settings_about_product), style = WallType.Title)
                            Text(
                                stringResource(R.string.settings_about_tagline),
                                style = WallType.Body,
                                color = Wall.Text2,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                            val ver = if (BuildConfig.GIT_HASH.isNotEmpty()) {
                                "${BuildConfig.VERSION_NAME} (${BuildConfig.GIT_HASH})"
                            } else {
                                BuildConfig.VERSION_NAME
                            }
                            Text(
                                stringResource(
                                    R.string.err_join_colon,
                                    stringResource(R.string.settings_about_version_title),
                                    ver,
                                ),
                                style = WallType.Caption.copy(fontFeatureSettings = "tnum"),
                                color = Wall.Text3,
                                modifier = Modifier.padding(top = 12.dp),
                            )
                        }
                    }
                    item("about-license") {
                        SettingRow(
                            title = stringResource(R.string.settings_about_license_title),
                            sub = stringResource(R.string.settings_about_license_sub),
                        ) {
                            WallButton(
                                stringResource(R.string.settings_about_license_view),
                                { showLicenseSheet = true },
                                small = true,
                            )
                        }
                    }
                    item("about-metadata") {
                        SettingRow(
                            title = stringResource(R.string.settings_about_metadata_title),
                            sub = stringResource(R.string.settings_about_metadata_sub),
                            onClick = { showTmdbAttributionSheet = true },
                        ) {
                            Icon(WallIcons.ChevR, null, Modifier.size(28.dp), tint = Wall.Text2)
                        }
                    }
                    item("about-third-party") {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp)
                                .clip(RoundedCornerShape(Wall.Radius))
                                .background(Wall.Surface)
                                .padding(28.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(stringResource(R.string.settings_about_third_party_title), style = WallType.Head)
                            Text(
                                stringResource(R.string.settings_about_third_party_sub),
                                style = WallType.Caption,
                                color = Wall.Text2,
                            )
                            Spacer(Modifier.height(4.dp))
                            for ((proj, lic, roleRes) in THIRD_PARTY_COMPONENTS) {
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(proj, style = WallType.Label.copy(fontSize = 22.sp, fontWeight = FontWeight.SemiBold))
                                        Text(stringResource(roleRes), style = WallType.Caption.copy(fontSize = 19.sp), color = Wall.Text2)
                                    }
                                    Text(lic, style = WallType.Caption.copy(fontSize = 19.sp), color = Wall.Text3)
                                }
                            }
                        }
                    }
                }
            }
        }
        }

        NavBar(
            selected = null,
            onTab = nav::tab,
            onSettings = { nav.back() },
            solid = true,
            settingsSelected = true,
            onSearch = nav::openSearch,
        )

        if (showRenameSheet) {
            PhoneInputSheet(
                mode = PhoneInputServer.Mode.DEVICE_NAME,
                lanIp = model.streaming.localLanIp(),
                initialValue = dlna.name,
                onSubmit = { entered ->
                    val trimmed = entered.trim()
                    if (trimmed.isEmpty()) {
                        UserFacingError(
                            context.getString(R.string.err_device_name_empty_title),
                            context.getString(R.string.err_device_name_empty_detail),
                        )
                    } else {
                        CastReceiver.setName(context, trimmed)
                        null
                    }
                },
                onDismiss = { showRenameSheet = false },
            )
        }

        if (showLicenseSheet) {
            GplLicenseSheet { showLicenseSheet = false }
        }

        if (showTmdbAttributionSheet) {
            TmdbAttributionSheet { showTmdbAttributionSheet = false }
        }

        tmdbPhoneSheetMode?.let { mode ->
            val initialVal = when (mode) {
                PhoneInputServer.Mode.TMDB_API_BASE -> customApiBase.orEmpty()
                PhoneInputServer.Mode.TMDB_IMAGE_BASE -> customImageBase.orEmpty()
                else -> ""
            }
            val clearLabel = when (mode) {
                PhoneInputServer.Mode.TMDB_API_BASE ->
                    if (customApiBase != null) stringResource(R.string.phone_input_tmdb_clear_auto) else null
                PhoneInputServer.Mode.TMDB_IMAGE_BASE ->
                    if (customImageBase != null) stringResource(R.string.phone_input_tmdb_clear_auto) else null
                PhoneInputServer.Mode.TMDB_API_KEY ->
                    if (hasUserApiKey) stringResource(R.string.phone_input_tmdb_clear_key) else null
                else -> null
            }
            PhoneInputSheet(
                mode = mode,
                lanIp = model.streaming.localLanIp(),
                initialValue = initialVal,
                clearActionLabel = clearLabel,
                onSubmit = { entered ->
                    val client = tmdbClient ?: withContext(Dispatchers.IO) { TmdbClient.get(context) }
                    when (mode) {
                        PhoneInputServer.Mode.TMDB_API_BASE -> {
                            when (val res = client.validateAndSaveCustomApiBase(entered)) {
                                TmdbSaveBaseResult.Saved -> {
                                    refreshMetadataConfig(client)
                                    tmdbClockMs = System.currentTimeMillis()
                                    null
                                }
                                is TmdbSaveBaseResult.Rejected -> mapTmdbSaveError(context, res.reason, isImage = false)
                            }
                        }
                        PhoneInputServer.Mode.TMDB_IMAGE_BASE -> {
                            when (val res = client.validateAndSaveCustomImageBase(entered)) {
                                TmdbSaveBaseResult.Saved -> {
                                    refreshMetadataConfig(client)
                                    null
                                }
                                is TmdbSaveBaseResult.Rejected -> mapTmdbSaveError(context, res.reason, isImage = true)
                            }
                        }
                        PhoneInputServer.Mode.TMDB_API_KEY -> {
                            client.saveUserApiKey(entered)
                            refreshMetadataConfig(client)
                            tmdbClockMs = System.currentTimeMillis()
                            null
                        }
                        else -> null
                    }
                },
                onDismiss = { tmdbPhoneSheetMode = null },
            )
        }

        if (showResetPairingConfirm) {
            ResetPairingConfirmSheet(
                onConfirm = {
                    showResetPairingConfirm = false
                    resettingPairing = true
                    coroutineScope.launch {
                        resetPairingResult = model.streaming.resetPairingIdentity()
                        resettingPairing = false
                    }
                },
                onDismiss = { showResetPairingConfirm = false },
            )
        }
        }
        },
        modal = {
            fixMatchFile?.let { target ->
                FixMatchSheetHost(
                    model = model,
                    targetFile = target,
                    currentTitle = null,
                    initialMode = FixMatchInitialMode.SEARCH,
                    onOpenTmdbSettings = {
                        fixMatchFile = null
                        selectedCategory = SettingsCategory.METADATA
                        metadataSubpage = METADATA_SUBPAGE_TMDB
                    },
                    onApplied = { applied ->
                        fixMatchFile = null
                        nav.showFixMatchUndoToast(
                            message = formatFixMatchDoneMessage(context, applied),
                            undoToken = applied.undoToken,
                        )
                    },
                    onDismiss = { fixMatchFile = null },
                )
            }
        },
    )
}

internal fun homeRowDisplayTitle(
    context: Context,
    rowId: String,
    descriptor: PluginShelfDescriptor?,
): String = when (rowId) {
    HomeRowIds.UP_NEXT -> context.getString(R.string.home_section_upnext)
    HomeRowIds.RECENT -> context.getString(R.string.home_section_recent)
    HomeRowIds.MOVIES -> context.getString(R.string.home_section_movies)
    HomeRowIds.SERIES -> context.getString(R.string.home_section_series)
    HomeRowIds.FAVORITES -> context.getString(R.string.home_section_favorites)
    HomeRowIds.OTHER -> context.getString(R.string.home_section_other)
    else -> descriptor?.displayTitle ?: rowId
}

internal fun homeRowSettingsSubtitle(
    context: Context,
    rowId: String,
    descriptor: PluginShelfDescriptor?,
    isEmpty: Boolean,
): String? {
    val base = when (rowId) {
        HomeRowIds.UP_NEXT -> context.getString(R.string.settings_home_row_upnext_sub)
        HomeRowIds.RECENT -> context.getString(R.string.settings_home_row_recent_sub)
        HomeRowIds.MOVIES -> context.getString(R.string.settings_home_row_movies_sub)
        HomeRowIds.SERIES -> context.getString(R.string.settings_home_row_series_sub)
        HomeRowIds.FAVORITES -> null
        HomeRowIds.OTHER -> context.getString(R.string.settings_home_row_other_sub)
        else -> descriptor?.let { context.getString(R.string.settings_home_row_source_sub, it.sourceName) }
    }
    return when {
        isEmpty && base != null -> context.getString(R.string.settings_home_row_sub_with_empty, base)
        isEmpty -> context.getString(R.string.settings_home_row_empty)
        else -> base
    }
}

/**
 * Single row inside Settings › 首页 (`settings.html#home` / `#homemove`):
 * - Row title + description (with `现在是空的` suffix when empty)
 * - Trailing pick-up move button (`UpDown`, 64dp) and amber `WallSwitch`
 * - Elevated `.row.pick` surface + shadow when currently picked up for moving.
 */
@Composable
internal fun SettingsHomeRowItem(
    title: String,
    sub: String?,
    enabled: Boolean,
    isMoving: Boolean,
    onTogglePick: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg by animateColorAsState(
        if (isMoving) Wall.Sel else Wall.Surface.copy(alpha = 0.55f),
        tween(120),
        label = "home-row-bg",
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 88.dp)
            .then(
                if (isMoving) Modifier.shadow(20.dp, RoundedCornerShape(Wall.Radius))
                else Modifier,
            )
            .clip(RoundedCornerShape(Wall.Radius))
            .background(bg)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = WallType.Label,
                color = Wall.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!sub.isNullOrBlank()) {
                Text(
                    text = sub,
                    style = WallType.Caption,
                    color = Wall.Text2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        RoundButton(
            icon = WallIcons.UpDown,
            onClick = onTogglePick,
            selected = isMoving,
            contentDescription = stringResource(R.string.settings_home_move_desc, title),
        )
        WallSwitch(
            checked = enabled,
            onToggle = onToggleEnabled,
        )
    }
}

/**
 * Fixed bottom move bar for Settings › 首页 (`settings.html#homemove`, `.bar-fixed`):
 * stationary buttons (`上移`, `下移`, white `完成`) while the picked row animates above.
 */
@Composable
internal fun SettingsHomeMoveBar(
    rowTitle: String,
    positionOneBased: Int,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .width(800.dp)
            .height(88.dp)
            .shadow(28.dp, RoundedCornerShape(20.dp))
            .clip(RoundedCornerShape(20.dp))
            .background(Wall.Sheet)
            .padding(start = 28.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = stringResource(R.string.settings_home_moving_bar, rowTitle, positionOneBased),
            style = WallType.Label,
            color = Wall.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        WallButton(
            text = stringResource(R.string.settings_home_move_up),
            onClick = onMoveUp,
            icon = WallIcons.ChevU,
            small = true,
            enabled = canMoveUp,
        )
        WallButton(
            text = stringResource(R.string.settings_home_move_down),
            onClick = onMoveDown,
            icon = WallIcons.ChevD,
            small = true,
            enabled = canMoveDown,
        )
        WallButton(
            text = stringResource(R.string.settings_home_move_done),
            onClick = onDone,
            kind = ButtonKind.Primary,
            small = true,
        )
    }
}

/**
 * Stateful Settings › 首页 right pane + stationary bottom move bar (`settings.html#home` / `#homemove`),
 * mounted directly by [SettingsScreen] and driven directly in Compose tests.
 */
@Composable
internal fun SettingsHomeEditorPane(
    rows: List<HomeRowEntity>,
    pluginDescriptors: Map<String, PluginShelfDescriptor>,
    emptyRowIds: Set<String>,
    onToggleEnabled: (String, Boolean) -> Unit,
    onMoveUp: (rowId: String, visibleRowIds: Set<String>) -> Unit,
    onMoveDown: (rowId: String, visibleRowIds: Set<String>) -> Unit,
    onResetDefault: () -> Unit,
) {
    val context = LocalContext.current
    var movingRowId by rememberSaveable { mutableStateOf<String?>(null) }
    val visibleRows = remember(rows, pluginDescriptors) {
        rows.sortedBy { it.position }.filter { HomeRowConfigMerger.isBuiltIn(it.rowId) || it.rowId in pluginDescriptors }
    }
    val visibleRowIdSet = remember(visibleRows) {
        visibleRows.mapTo(HashSet()) { it.rowId }
    }
    val activeMoving = remember(movingRowId, visibleRows) {
        movingRowId?.let { id ->
            val idx = visibleRows.indexOfFirst { it.rowId == id }
            if (idx >= 0) idx to visibleRows[idx] else null
        }
    }
    BackHandler(enabled = activeMoving != null) { movingRowId = null }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier
                .fillMaxHeight()
                .padding(start = 416.dp, top = 112.dp, end = 64.dp)
                .widthIn(max = 800.dp)
                .fillMaxWidth(),
            contentPadding = PaddingValues(top = 8.dp, bottom = if (activeMoving != null) 128.dp else 72.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item("heading") {
                Column(Modifier.padding(bottom = 16.dp)) {
                    Text(stringResource(R.string.settings_cat_home), style = WallType.Title)
                    Text(
                        stringResource(R.string.settings_home_sub),
                        style = WallType.Caption,
                        color = Wall.Text2,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            items(visibleRows, key = { "home-row:${it.rowId}" }) { row ->
                val desc = pluginDescriptors[row.rowId]
                val isEmpty = if (HomeRowConfigMerger.isBuiltIn(row.rowId)) {
                    row.rowId in emptyRowIds
                } else {
                    desc?.shelf?.items?.isEmpty() != false
                }
                val isMoving = movingRowId == row.rowId
                SettingsHomeRowItem(
                    title = homeRowDisplayTitle(context, row.rowId, desc),
                    sub = homeRowSettingsSubtitle(context, row.rowId, desc, isEmpty),
                    enabled = row.enabled,
                    isMoving = isMoving,
                    onTogglePick = { movingRowId = if (isMoving) null else row.rowId },
                    onToggleEnabled = { next -> onToggleEnabled(row.rowId, next) },
                    modifier = Modifier.animateItem(placementSpec = tween(120, easing = Wall.Ease)),
                )
            }
            item("home-reset-default") {
                Box(Modifier.padding(top = 12.dp)) {
                    WallButton(
                        text = stringResource(R.string.settings_home_reset_default),
                        onClick = {
                            movingRowId = null
                            onResetDefault()
                        },
                        kind = ButtonKind.Ghost,
                        small = true,
                    )
                }
            }
        }
        if (activeMoving != null) {
            val (idx, entity) = activeMoving
            SettingsHomeMoveBar(
                rowTitle = homeRowDisplayTitle(context, entity.rowId, pluginDescriptors[entity.rowId]),
                positionOneBased = idx + 1,
                canMoveUp = idx > 0,
                canMoveDown = idx in 0 until visibleRows.lastIndex,
                onMoveUp = { onMoveUp(entity.rowId, visibleRowIdSet) },
                onMoveDown = { onMoveDown(entity.rowId, visibleRowIdSet) },
                onDone = { movingRowId = null },
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .offset(x = 416.dp, y = (-16).dp),
            )
        }
    }
}

/**
 * Row in Settings › 资料来源 for `资料插件` (`ux-spec.md` §3.8.1):
 * - When no metadata-capable plugins are installed: displays exact empty copy and is non-interactive.
 * - When installed: summarizes active plugins and opens [SettingsMetadataPluginsPane].
 */
@Composable
internal fun SettingsMetadataPluginsSummaryRow(
    plugins: List<MetadataPluginEntry>,
    onOpenSubpage: () -> Unit,
) {
    if (plugins.isEmpty()) {
        SettingRow(
            title = stringResource(R.string.settings_meta_plugins_title),
            sub = stringResource(R.string.settings_meta_plugins_empty),
        ) {}
    } else {
        val active = plugins.filter { it.isActive }
        val summary = when {
            active.isEmpty() -> stringResource(R.string.settings_meta_plugins_summary_all_off, plugins.size)
            active.size == 1 -> stringResource(R.string.settings_meta_plugins_summary_one, active.first().displayName)
            else -> stringResource(
                R.string.settings_meta_plugins_summary_many,
                active.first().displayName,
                active.size,
            )
        }
        SettingRow(
            title = stringResource(R.string.settings_meta_plugins_title),
            sub = summary,
            onClick = onOpenSubpage,
        ) {
            Icon(WallIcons.ChevR, null, Modifier.size(28.dp), tint = Wall.Text2)
        }
    }
}

/**
 * Settings › 资料来源 › 资料插件 subpage (`ux-spec.md` §3.8.1):
 * - Fixed TMDB priority anchor at top so users see metadata plugins run strictly after TMDB.
 * - Installed `metadata`-capable plugins below with pick-up + stationary bottom Move Up / Move Down
 *   / Done bar (matching Settings › 首页) and per-plugin enable toggle.
 */
@Composable
internal fun SettingsMetadataPluginsPane(
    plugins: List<MetadataPluginEntry>,
    onToggleEnabled: (String, Boolean) -> Unit,
    onMoveUp: (String) -> Unit,
    onMoveDown: (String) -> Unit,
    onBack: () -> Unit,
) {
    var movingPluginId by rememberSaveable { mutableStateOf<String?>(null) }
    val activeMoving = remember(movingPluginId, plugins) {
        movingPluginId?.let { id ->
            val idx = plugins.indexOfFirst { it.pluginId == id }
            if (idx >= 0) idx to plugins[idx] else null
        }
    }
    BackHandler(enabled = activeMoving != null) { movingPluginId = null }
    val activeRankById = remember(plugins) {
        var rank = 0
        buildMap(plugins.size) {
            for (p in plugins) {
                if (p.isActive) {
                    rank += 1
                    put(p.pluginId, rank)
                }
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier
                .fillMaxHeight()
                .padding(start = 416.dp, top = 112.dp, end = 64.dp)
                .widthIn(max = 800.dp)
                .fillMaxWidth(),
            contentPadding = PaddingValues(top = 8.dp, bottom = if (activeMoving != null) 128.dp else 72.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item("meta-plugins-heading") {
                Column(Modifier.padding(bottom = 16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        RoundButton(
                            icon = WallIcons.ChevL,
                            onClick = {
                                movingPluginId = null
                                onBack()
                            },
                            filled = true,
                        )
                        Text(
                            text = stringResource(R.string.settings_meta_plugins_title),
                            style = WallType.Title,
                        )
                    }
                    Text(
                        text = stringResource(R.string.settings_meta_plugins_sub),
                        style = WallType.Caption,
                        color = Wall.Text2,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
            item("meta-plugins-tmdb-anchor") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 88.dp)
                        .clip(RoundedCornerShape(Wall.Radius))
                        .background(Wall.Surface.copy(alpha = 0.35f))
                        .padding(horizontal = 24.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_meta_tmdb_title),
                            style = WallType.Label,
                            color = Wall.Text2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(R.string.settings_meta_plugins_tmdb_fixed_sub),
                            style = WallType.Caption,
                            color = Wall.Text3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    Text(
                        text = stringResource(R.string.settings_meta_plugins_tmdb_fixed_badge),
                        style = WallType.Caption,
                        color = Wall.Text3,
                    )
                }
            }
            if (plugins.isEmpty()) {
                item("meta-plugins-empty") {
                    Box(Modifier.padding(top = 12.dp)) {
                        Notice(
                            text = stringResource(R.string.settings_meta_plugins_empty),
                            icon = WallIcons.Info,
                            danger = false,
                        )
                    }
                }
            } else {
                items(plugins, key = { "meta-plugin:${it.pluginId}" }) { entry ->
                    val isMoving = movingPluginId == entry.pluginId
                    val sub = when {
                        !entry.packageEnabled -> stringResource(R.string.settings_meta_plugins_row_pkg_disabled)
                        entry.needsPermissionReconfirm -> stringResource(R.string.settings_meta_plugins_row_need_confirm)
                        entry.enabledInMetadata -> {
                            val activeRank = activeRankById[entry.pluginId] ?: 1
                            stringResource(R.string.settings_meta_plugins_row_on, activeRank)
                        }
                        else -> stringResource(R.string.settings_meta_plugins_row_off)
                    }
                    SettingsHomeRowItem(
                        title = entry.displayName,
                        sub = sub,
                        enabled = entry.enabledInMetadata,
                        isMoving = isMoving,
                        onTogglePick = { movingPluginId = if (isMoving) null else entry.pluginId },
                        onToggleEnabled = { next -> onToggleEnabled(entry.pluginId, next) },
                        modifier = Modifier.animateItem(placementSpec = tween(120, easing = Wall.Ease)),
                    )
                }
            }
        }
        if (activeMoving != null) {
            val (idx, entry) = activeMoving
            SettingsHomeMoveBar(
                rowTitle = entry.displayName,
                positionOneBased = idx + 1,
                canMoveUp = idx > 0,
                canMoveDown = idx in 0 until plugins.lastIndex,
                onMoveUp = { onMoveUp(entry.pluginId) },
                onMoveDown = { onMoveDown(entry.pluginId) },
                onDone = { movingPluginId = null },
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .offset(x = 416.dp, y = (-16).dp),
            )
        }
    }
}

@Composable
internal fun SettingsUnmatchedFileRow(
    file: LibraryFileEntity,
    sourceName: String,
    onFixMatch: () -> Unit,
) {
    val subLine = listOfNotNull(
        sourceName,
        file.folderPath.takeIf { it.isNotBlank() && it != "/" },
    ).joinToString(" · ")
    val interaction = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(interaction)
    val bg by animateColorAsState(
        if (hovered) Wall.SurfaceHi else Wall.Surface.copy(alpha = 0.55f),
        tween(120),
        label = "unmatched-row",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 88.dp)
            .clip(RoundedCornerShape(Wall.Radius))
            .background(bg)
            .ray(interaction, onFixMatch)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = file.fileName,
                style = WallType.Label,
                color = Wall.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subLine.isNotEmpty()) {
                Text(
                    text = subLine,
                    style = WallType.Caption,
                    color = Wall.Text2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        Box(
            modifier = Modifier
                .height(60.dp)
                .clip(RoundedCornerShape(Wall.Radius))
                .background(if (hovered) Wall.FillHi else Wall.Fill)
                .padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.fix_match_identify),
                style = WallType.ButtonSmall,
                color = Wall.Text,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun ResetPairingConfirmSheet(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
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
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.settings_reset_pairing_confirm_title), style = WallType.Head)
            Text(
                stringResource(R.string.settings_reset_pairing_confirm_body),
                style = WallType.Body,
                color = Wall.Text2,
                modifier = Modifier.padding(top = 4.dp, bottom = 16.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                WallButton(stringResource(R.string.settings_reset_pairing_confirm_btn), onConfirm, kind = ButtonKind.Primary)
                WallButton(stringResource(R.string.action_cancel), onDismiss)
            }
        }
    }
}

@Composable
private fun SettingRowValueChevron(value: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(value, style = WallType.Caption, color = Wall.Text2, maxLines = 1)
        Icon(WallIcons.ChevR, null, Modifier.size(26.dp), tint = Wall.Text2)
    }
}

internal suspend fun runTmdbProbeAction(
    setProbing: (Boolean) -> Unit,
    action: suspend () -> Unit,
) {
    setProbing(true)
    try {
        action()
    } finally {
        setProbing(false)
    }
}

private fun formatTmdbStatusCopy(
    context: Context,
    status: TmdbStatus,
    probing: Boolean,
    nowMs: Long,
): Pair<String, Boolean> {
    if (probing) {
        return context.getString(R.string.settings_meta_tmdb_probing) to false
    }
    return when (status) {
        is TmdbStatus.Ok ->
            context.getString(R.string.settings_meta_tmdb_ok, TmdbUrlValidator.displayHost(status.baseUrl)) to false
        TmdbStatus.Idle ->
            context.getString(R.string.settings_meta_tmdb_idle) to false
        TmdbStatus.KeyMissing ->
            context.getString(R.string.settings_meta_tmdb_key_missing) to true
        is TmdbStatus.KeyRejected -> if (status.usingUserKey) {
            context.getString(R.string.settings_meta_tmdb_key_rejected_user) to true
        } else {
            context.getString(R.string.settings_meta_tmdb_key_rejected_builtin) to true
        }
        is TmdbStatus.Unreachable -> {
            val remMin = (((status.nextRetryAtMs - nowMs).coerceAtLeast(60_000L) + 59_999L) / 60_000L).toInt()
            val waitText = if (remMin >= 60) {
                context.getString(R.string.settings_meta_retry_hours, (remMin + 30) / 60)
            } else {
                context.getString(R.string.settings_meta_retry_minutes, remMin)
            }
            val officialOnly = status.triedBases.size == 2 &&
                status.triedBases.contains(TmdbConfigStore.DEFAULT_API_BASE_PRIMARY) &&
                status.triedBases.contains(TmdbConfigStore.DEFAULT_API_BASE_FALLBACK)
            val text = when {
                officialOnly -> context.getString(R.string.settings_meta_tmdb_unreachable_official, waitText)
                status.triedBases.isNotEmpty() ->
                    context.getString(R.string.settings_meta_tmdb_unreachable_many, status.triedBases.size, waitText)
                else -> context.getString(R.string.settings_meta_tmdb_unreachable_short, waitText)
            }
            text to true
        }
    }
}

private fun mapTmdbSaveError(
    context: Context,
    reason: TmdbSaveBaseResult.RejectReason,
    isImage: Boolean,
): UserFacingError = when (reason) {
    TmdbSaveBaseResult.RejectReason.HTTPS_REQUIRED -> UserFacingError(
        title = context.getString(R.string.err_tmdb_https_required_title),
        detail = context.getString(R.string.err_tmdb_https_required_detail),
    )
    TmdbSaveBaseResult.RejectReason.INVALID_URL -> UserFacingError(
        title = context.getString(R.string.err_tmdb_invalid_url_title),
        detail = context.getString(R.string.err_tmdb_invalid_url_detail),
    )
    TmdbSaveBaseResult.RejectReason.UNREACHABLE -> UserFacingError(
        title = context.getString(
            if (isImage) R.string.err_tmdb_image_unreachable_title else R.string.err_tmdb_not_endpoint_title,
        ),
        detail = context.getString(
            if (isImage) R.string.err_tmdb_image_unreachable_detail else R.string.err_tmdb_not_endpoint_detail,
        ),
    )
    TmdbSaveBaseResult.RejectReason.NOT_TMDB_ENDPOINT -> UserFacingError(
        title = context.getString(R.string.err_tmdb_not_endpoint_title),
        detail = context.getString(R.string.err_tmdb_not_endpoint_detail),
    )
}

@Composable
private fun SettingRow(
    title: String,
    sub: String,
    vertical: Boolean = false,
    subDanger: Boolean = false,
    onClick: (() -> Unit)? = null,
    control: @Composable () -> Unit,
) {
    val subColor = if (subDanger) Wall.Danger else Wall.Text2
    val interaction = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(interaction)
    val bg by animateColorAsState(
        if (onClick != null && hovered) Wall.SurfaceHi else Wall.Surface.copy(alpha = 0.55f),
        tween(120),
        label = "setting-row",
    )
    val clickMod = if (onClick != null) Modifier.ray(interaction, onClick) else Modifier
    if (vertical) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Wall.Radius))
                .background(bg)
                .then(clickMod)
                .padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column {
                Text(title, style = WallType.Label)
                Text(
                    sub,
                    style = WallType.Caption.copy(fontSize = 20.sp, lineHeight = 26.sp),
                    color = subColor,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            control()
        }
    } else {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 88.dp)
                .clip(RoundedCornerShape(Wall.Radius))
                .background(bg)
                .then(clickMod)
                .padding(horizontal = 24.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = WallType.Label)
                Text(
                    sub,
                    style = WallType.Caption.copy(fontSize = 20.sp, lineHeight = 26.sp),
                    color = subColor,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            control()
        }
    }
}

@Composable
private fun TmdbAttributionSheet(onDismiss: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Wall.Scrim)
            .clickable(remember { MutableInteractionSource() }, indication = null) { onDismiss() },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .width(720.dp)
                .shadow(40.dp, RoundedCornerShape(Wall.RadiusXl))
                .clip(RoundedCornerShape(Wall.RadiusXl))
                .background(Wall.Sheet)
                .clickable(remember { MutableInteractionSource() }, indication = null) {}
                .padding(horizontal = 44.dp, vertical = 36.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.settings_about_metadata_title),
                    style = WallType.Head,
                    modifier = Modifier.weight(1f),
                )
                WallButton(stringResource(R.string.action_close), onDismiss, kind = ButtonKind.Plain, small = true)
            }
            // TMDB brand guidelines require official logo smaller than the app's own logo/wordmark.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Wall.Radius))
                    .background(Wall.Surface)
                    .padding(horizontal = 24.dp, vertical = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                TmdbOfficialLogoMark(logoHeightDp = 18)
                Text(
                    stringResource(R.string.settings_about_tmdb_sheet_desc),
                    style = WallType.Body,
                    color = Wall.Text,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                stringResource(R.string.settings_about_tmdb_sheet_notice_zh),
                style = WallType.Body,
                color = Wall.Text2,
            )
            Text(
                stringResource(R.string.settings_about_tmdb_sheet_notice_en),
                style = WallType.Caption,
                color = Wall.Text2,
            )
        }
    }
}

/**
 * Footer attribution row shown on Settings › 资料来源 › TMDB. Uses >= 24sp caption text
 * (ux-spec §1.3 "Nothing under 24") and >= 18dp official TMDB mark (smaller than Dreama's 44sp title).
 */
@Composable
internal fun TmdbAttributionFooter(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        TmdbOfficialLogoMark(logoHeightDp = 18)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_tmdb_attribution_footer),
                style = WallType.Caption,
                color = Wall.Text2,
            )
            Text(
                text = stringResource(R.string.settings_about_tmdb_sheet_notice_en),
                style = WallType.Caption,
                color = Wall.Text2,
            )
        }
    }
}

/**
 * Official TMDB `blue_short` logo (`res/drawable/ic_tmdb_logo_short.xml`) placed on TMDB's
 * recommended dark-blue backdrop (`#0D253F`) and sized smaller than Dreama's own brand mark
 * per https://www.themoviedb.org/about/logos-attribution.
 */
@Composable
private fun TmdbOfficialLogoMark(logoHeightDp: Int = 18) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF0D253F))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(R.drawable.ic_tmdb_logo_short),
            contentDescription = "TMDB",
            contentScale = ContentScale.Fit,
            modifier = Modifier.height(logoHeightDp.dp),
        )
    }
}

@Composable
private fun GplLicenseSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val licenseText = remember(context) {
        runCatching {
            context.assets.open("LICENSE.txt").bufferedReader().use { it.readText() }
        }.getOrNull()
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(Wall.Scrim)
            .clickable(remember { MutableInteractionSource() }, indication = null) { onDismiss() },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .width(960.dp)
                .height(620.dp)
                .shadow(40.dp, RoundedCornerShape(Wall.RadiusXl))
                .clip(RoundedCornerShape(Wall.RadiusXl))
                .background(Wall.Sheet)
                .clickable(remember { MutableInteractionSource() }, indication = null) {}
                .padding(horizontal = 44.dp, vertical = 36.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.settings_about_license_title), style = WallType.Head, modifier = Modifier.weight(1f))
                WallButton(stringResource(R.string.action_close), onDismiss, kind = ButtonKind.Plain, small = true)
            }
            Text(
                stringResource(R.string.settings_about_license_summary),
                style = WallType.Caption,
                color = Wall.Text2,
                modifier = Modifier.padding(top = 8.dp),
            )
            Spacer(Modifier.height(14.dp))
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Wall.Radius))
                    .background(Wall.Bg)
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
            ) {
                Text(
                    licenseText ?: stringResource(R.string.settings_about_license_missing),
                    style = WallType.Caption.copy(
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        fontSize = 16.sp,
                        lineHeight = 24.sp,
                    ),
                    color = Wall.Text2,
                )
            }
        }
    }
}

// Upstream & third-party credits bundled in this headset app (sole location where upstream project names appear).
private val THIRD_PARTY_COMPONENTS = listOf(
    Triple("Moonlight Android / MoonlightXR", "GPLv3", R.string.settings_tp_moonlight_role),
    Triple("UxPlay", "GPLv3", R.string.settings_tp_uxplay_role),
    Triple("ZipDepth / MiDaS", "MIT", R.string.settings_tp_depth_role),
    Triple("AndroidX Media3 (ExoPlayer)", "Apache 2.0", R.string.settings_tp_media3_role),
    Triple("Khronos OpenXR Loader & LiteRT", "Apache 2.0", R.string.settings_tp_openxr_role),
    Triple("OkHttp / BouncyCastle / JmDNS", "Apache 2.0 / MIT", R.string.settings_tp_net_role),
)
