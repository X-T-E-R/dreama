package com.limelight.local.wall

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.limelight.R
import com.limelight.local.library.LibraryFileEntity
import com.limelight.local.library.LibraryGridDeduplicator
import com.limelight.local.library.LibraryGridWindowMerger
import com.limelight.local.library.LibraryPaginatedFeed
import com.limelight.local.library.LibrarySortOrder
import com.limelight.local.library.LibraryTab
import com.limelight.local.library.LibraryTitleCardRow
import com.limelight.local.library.LibraryWatchState
import com.limelight.local.library.MetaArtKind
import com.limelight.local.library.ScanProgress
import com.limelight.local.library.TitleKind
import com.limelight.local.library.TmdbClient
import com.limelight.local.library.TmdbStatus
import com.limelight.local.media.Item
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.MediaSource
import com.limelight.local.media.SourceKind
import com.limelight.local.media.SourceNeedsAuthException
import com.limelight.local.media.SourceNeedsSetupException
import com.limelight.local.media.WatchProgress
import com.limelight.local.media.WebDavSource
import com.limelight.local.smb.SmbStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import java.text.NumberFormat

private fun MediaSource.icon() = when (source.kind) {
    SourceKind.LOCAL -> WallIcons.Headset
    SourceKind.WEBDAV -> WallIcons.Cloud
    SourceKind.PLUGIN -> WallIcons.Server
    SourceKind.SMB -> WallIcons.Folder
}

private fun sourceIconForId(sourceId: String, source: MediaSource?): ImageVector = when {
    source != null -> source.icon()
    sourceId == LocalVideoSource.ID -> WallIcons.Headset
    sourceId == WebDavSource.ID -> WallIcons.Cloud
    SmbStore.isSmbSourceId(sourceId) -> WallIcons.Folder
    else -> WallIcons.Server
}

internal fun formatLibraryCount(count: Int): String =
    NumberFormat.getIntegerInstance().format(count.coerceAtLeast(0))

/** One row inside the "只看哪个播放源" source filter sheet (`library.html`). */
internal data class SourceFilterOption(
    val sourceId: String,
    val displayName: String,
    val icon: ImageVector,
    val count: Int,
    val unavailable: Boolean,
)

/** Reactive builder for source filter options tracking live [shelves] snapshot state changes. */
internal fun buildSourceFilterOptions(
    sources: List<MediaSource>,
    countsBySource: Map<String, Int>,
    isUnavailable: (String) -> Boolean,
    displayNameFor: (String) -> String,
): List<SourceFilterOption> {
    val seen = LinkedHashSet<String>()
    val out = ArrayList<SourceFilterOption>()
    for (src in sources) {
        val sid = src.source.id
        seen.add(sid)
        out += SourceFilterOption(
            sourceId = sid,
            displayName = src.source.name,
            icon = src.icon(),
            count = countsBySource[sid] ?: 0,
            unavailable = isUnavailable(sid),
        )
    }
    for ((sid, count) in countsBySource) {
        if (sid !in seen && count > 0) {
            out += SourceFilterOption(
                sourceId = sid,
                displayName = displayNameFor(sid),
                icon = sourceIconForId(sid, null),
                count = count,
                unavailable = true,
            )
        }
    }
    return out
}

/** One page of a source's listing as it grows: items so far, what to ask for next. */
private class Listing {
    var items by mutableStateOf<List<Item>>(emptyList())
    var next by mutableStateOf<Int?>(0)
    var error by mutableStateOf<Throwable?>(null)
    var loading by mutableStateOf(false)
    var attempt by mutableIntStateOf(0)

    suspend fun more(src: MediaSource, categoryId: String) {
        val page = next ?: return
        if (loading) {
            return
        }
        loading = true
        try {
            val got = src.browse(categoryId, page)
            items = items + got.items
            next = got.nextPage
            error = null
        } catch (e: Exception) {
            error = e
        } finally {
            loading = false
        }
    }
}

@Composable
private fun rememberListing(nav: WallNav, page: Page, src: MediaSource?, categoryId: String): Listing {
    val listing = nav.keep(page, "listing:${src?.source?.id}:$categoryId") { Listing() }
    LaunchedEffect(listing, listing.attempt, nav.refreshSignal) {
        // A kept listing already has its pages; only a new or retried one loads
        if (src != null && listing.items.isEmpty()) {
            listing.more(src, categoryId)
        }
    }
    return listing
}

private fun retry(l: Listing) {
    l.items = emptyList()
    l.next = 0
    l.error = null
    l.attempt++
}

/**
 * Merged 媒体库 (`design-opus/mockups/library.html`, `docs/specs/09-infuse-home.md` P4):
 * - 4 tabs: 电影 / 剧集 / 其他视频 / 按播放源 (waits for persisted tab to avoid first-frame flash).
 * - Collects ONLY the Room Flow(s) needed by the active tab (filter counts collected only while
 *   the source filter sheet is open).
 * - Live scan refreshes are throttled (`>= 1 s`), bounded to `<= 120` rows (head + visible window),
 *   and respect `ux-spec §3.11.4` ray-hover freeze (300 ms commit on ray exit, head-only prepends).
 */
@Composable
fun LibraryScreen(model: WallModel, nav: WallNav) {
    val sources by model.sources.collectAsState()
    val configuredSources by model.configuredSources.collectAsState()
    val lockedSources by model.lockedSources.collectAsState()
    val privacy by model.privacy.collectAsState()
    val found by model.discovered.collectAsState()
    val loadedTab by model.lastLibraryTab.collectAsState()
    val scanProgress by model.libraryScanProgress.collectAsState()
    val libraryStats by model.libraryStats.collectAsState()
    val tmdbClient by model.tmdbClient.collectAsState()
    val fallbackTmdbStatus = remember { MutableStateFlow<TmdbStatus>(TmdbStatus.Idle) }
    val tmdbStatus by (tmdbClient?.status ?: fallbackTmdbStatus).collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var sourceFilterId by rememberSaveable { mutableStateOf<String?>(null) }
    // A filter on a source that was just hidden or locked again would show an empty, telling grid
    LaunchedEffect(privacy, sourceFilterId) {
        val id = sourceFilterId
        if (id != null && privacy.loaded && privacy.isExcluded(id)) sourceFilterId = null
    }
    var sortOrderName by rememberSaveable { mutableStateOf(LibrarySortOrder.RECENT_ADDED.name) }
    val rawSortOrder = remember(sortOrderName) {
        LibrarySortOrder.entries.firstOrNull { it.name == sortOrderName } ?: LibrarySortOrder.RECENT_ADDED
    }

    var selectedSourcePaneId by rememberSaveable { mutableStateOf(LocalVideoSource.ID) }
    val pendingSelected = nav.pendingLibrarySourceId
    LaunchedEffect(pendingSelected) {
        if (pendingSelected != null) {
            val targetId = nav.consumePendingLibrarySourceId()
            if (targetId != null) {
                selectedSourcePaneId = targetId
                model.setLastLibraryTab(LibraryTab.SOURCES)
            }
        }
    }
    val pendingTab = nav.pendingLibraryTab
    LaunchedEffect(pendingTab) {
        if (pendingTab != null) {
            val targetTab = nav.consumePendingLibraryTab()
            if (targetTab != null) {
                sourceFilterId = null
                model.setLastLibraryTab(targetTab)
            }
        }
    }

    // Wait for async prefs restore before rendering tab body to avoid flashing "电影" on frame 0
    val activeTab = loadedTab
    if (activeTab == null) {
        Box(Modifier.fillMaxSize().background(Wall.Bg)) {
            NavBar(Tab.Library, nav::tab, nav.settings, solid = true, onSearch = nav::openSearch)
        }
        return
    }

    val effectiveSortOrder = remember(activeTab, rawSortOrder) {
        if (rawSortOrder in LibrarySortOrder.supportedFor(activeTab)) rawSortOrder
        else LibrarySortOrder.RECENT_ADDED
    }

    var showSourceFilterSheet by remember { mutableStateOf(false) }
    var showSortSheet by remember { mutableStateOf(false) }
    var activeOtherMenuFile by remember { mutableStateOf<LibraryFileEntity?>(null) }
    var fixMatchOtherFile by remember { mutableStateOf<LibraryFileEntity?>(null) }
    var retryingTmdb by remember { mutableStateOf(false) }
    val hasOpenSheet = showSourceFilterSheet || showSortSheet || activeOtherMenuFile != null || fixMatchOtherFile != null

    val activeScanEntry = remember(scanProgress) {
        scanProgress.entries.firstOrNull { it.value.running }
    }

    // Collect ONLY the single count Flow needed for the currently active tab
    val activeTotalCount by remember(model, activeTab, sourceFilterId) {
        when (activeTab) {
            LibraryTab.MOVIES -> model.observeLibraryTitleCount(TitleKind.MOVIE, sourceFilterId)
            LibraryTab.SERIES -> model.observeLibraryTitleCount(TitleKind.SERIES, sourceFilterId)
            LibraryTab.OTHER -> model.observeLibraryOtherCount(sourceFilterId)
            LibraryTab.SOURCES -> emptyFlow()
        }
    }.collectAsState(0)

    // Collect Other-video progress map ONLY when on the 其他视频 tab
    val otherProgressMap by remember(model, activeTab) {
        if (activeTab == LibraryTab.OTHER) model.otherVideosProgressMap else emptyFlow()
    }.collectAsState(emptyMap())

    val filterButtonLabel = sourceFilterId?.let { id ->
        model.sourceDisplayName(id)
    } ?: stringResource(R.string.lib_filter_all_sources)

    val sortButtonLabel = sortOrderLabel(effectiveSortOrder)

    val showTmdbBanner = activeTab != LibraryTab.SOURCES && (
        tmdbStatus is TmdbStatus.Unreachable ||
            tmdbStatus is TmdbStatus.KeyMissing ||
            tmdbStatus is TmdbStatus.KeyRejected
        )

    LibraryModalFocusHost(
        hasOpenSheet = hasOpenSheet,
        modifier = Modifier.fillMaxSize(),
        content = {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = 96.dp),
            ) {
            // Sub-tab bar + right-aligned filter & sort pills (`library.html`)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Wall.Margin, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TabChip(
                        label = stringResource(R.string.lib_tab_movies),
                        selected = activeTab == LibraryTab.MOVIES,
                    ) { model.setLastLibraryTab(LibraryTab.MOVIES) }
                    TabChip(
                        label = stringResource(R.string.lib_tab_series),
                        selected = activeTab == LibraryTab.SERIES,
                    ) { model.setLastLibraryTab(LibraryTab.SERIES) }
                    TabChip(
                        label = stringResource(R.string.lib_tab_other),
                        selected = activeTab == LibraryTab.OTHER,
                    ) { model.setLastLibraryTab(LibraryTab.OTHER) }
                    TabChip(
                        label = stringResource(R.string.lib_tab_sources),
                        selected = activeTab == LibraryTab.SOURCES,
                    ) { model.setLastLibraryTab(LibraryTab.SOURCES) }
                }

                Spacer(Modifier.weight(1f))

                if (activeTab != LibraryTab.SOURCES) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        WallButton(
                            text = filterButtonLabel,
                            onClick = { showSourceFilterSheet = true },
                            trailing = WallIcons.ChevD,
                            kind = if (sourceFilterId != null) ButtonKind.Plain else ButtonKind.Ghost,
                            small = true,
                        )
                        WallButton(
                            text = sortButtonLabel,
                            onClick = { showSortSheet = true },
                            trailing = WallIcons.ChevD,
                            kind = ButtonKind.Ghost,
                            small = true,
                        )
                    }
                }
            }

            if (showTmdbBanner) {
                TmdbUnavailableBanner(
                    status = tmdbStatus,
                    pendingCount = libraryStats.pending,
                    retrying = retryingTmdb,
                    onRetry = {
                        if (retryingTmdb) return@TmdbUnavailableBanner
                        retryingTmdb = true
                        scope.launch {
                            try {
                                model.retryTmdbNow()
                            } finally {
                                retryingTmdb = false
                            }
                        }
                    },
                    onOpenSettings = { nav.openSettingsMetadata() },
                    modifier = Modifier.padding(start = Wall.Margin, end = Wall.Margin, bottom = 12.dp),
                )
            }

            if (activeTab != LibraryTab.SOURCES) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = Wall.Margin, end = Wall.Margin, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    val formattedCount = remember(activeTotalCount) { formatLibraryCount(activeTotalCount) }
                    val countText = when (activeTab) {
                        LibraryTab.MOVIES, LibraryTab.SERIES -> stringResource(R.string.lib_count_works, formattedCount)
                        LibraryTab.OTHER -> stringResource(R.string.lib_count_other_hint, formattedCount)
                        LibraryTab.SOURCES -> ""
                    }
                    Text(
                        text = countText,
                        style = WallType.Caption,
                        color = Wall.Text2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.weight(1f))
                    if (activeScanEntry != null) {
                        ScanProgressPill(
                            sourceName = model.sourceDisplayName(activeScanEntry.key),
                            progress = activeScanEntry.value,
                        )
                    }
                }
            }

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (activeTab) {
                    LibraryTab.MOVIES -> PaginatedTitlesTab(
                        kind = TitleKind.MOVIE,
                        sourceFilterId = sourceFilterId,
                        sortOrder = effectiveSortOrder,
                        scanning = activeScanEntry != null,
                        tmdbClient = tmdbClient,
                        model = model,
                        nav = nav,
                        onClearFilter = { sourceFilterId = null },
                    )
                    LibraryTab.SERIES -> PaginatedTitlesTab(
                        kind = TitleKind.SERIES,
                        sourceFilterId = sourceFilterId,
                        sortOrder = effectiveSortOrder,
                        scanning = activeScanEntry != null,
                        tmdbClient = tmdbClient,
                        model = model,
                        nav = nav,
                        onClearFilter = { sourceFilterId = null },
                    )
                    LibraryTab.OTHER -> PaginatedOtherVideosTab(
                        sourceFilterId = sourceFilterId,
                        sortOrder = effectiveSortOrder,
                        scanning = activeScanEntry != null,
                        tmdbClient = tmdbClient,
                        progressMap = otherProgressMap,
                        model = model,
                        nav = nav,
                        onOpenMenu = { activeOtherMenuFile = it },
                        onClearFilter = { sourceFilterId = null },
                    )
                    LibraryTab.SOURCES -> BySourceBrowserPane(
                        sources = sources,
                        lockedSources = lockedSources,
                        webDavConfigured = configuredSources.any { it.source.kind == SourceKind.WEBDAV },
                        foundWebDav = found,
                        selectedId = selectedSourcePaneId,
                        onSelectSource = { selectedSourcePaneId = it },
                        model = model,
                        nav = nav,
                    )
                }
            }
        }

            NavBar(Tab.Library, nav::tab, nav.settings, solid = true, onSearch = nav::openSearch)
        },
        modal = {
            if (showSourceFilterSheet) {
                SourceFilterSheetHost(
                    activeTab = activeTab,
                    sources = sources,
                    selectedSourceId = sourceFilterId,
                    model = model,
                    onSelect = { chosen ->
                        sourceFilterId = chosen
                        showSourceFilterSheet = false
                    },
                    onDismiss = { showSourceFilterSheet = false },
                )
            }

            if (showSortSheet) {
                LibrarySortSheet(
                    options = LibrarySortOrder.supportedFor(activeTab),
                    selected = effectiveSortOrder,
                    onSelect = { chosen ->
                        sortOrderName = chosen.name
                        showSortSheet = false
                    },
                    onDismiss = { showSortSheet = false },
                )
            }

            activeOtherMenuFile?.let { file ->
                val progress = otherProgressMap[file.sourceId to file.itemId]
                OtherVideoMenuSheet(
                    file = file,
                    progress = progress,
                    onPlay = {
                        activeOtherMenuFile = null
                        val startMs = if (LibraryWatchState.isResumable(progress)) progress!!.positionMs else 0L
                        nav.playLibraryFile(
                            sourceId = file.sourceId,
                            itemId = file.itemId,
                            fallbackTitle = cleanedOtherTitle(file),
                            startMs = startMs,
                        )
                    },
                    onToggleWatched = { markWatched ->
                        activeOtherMenuFile = null
                        scope.launch {
                            if (markWatched) {
                                model.markLibraryFileWatched(file, cleanedOtherTitle(file))
                            } else {
                                model.markLibraryFileUnwatched(file.sourceId, file.itemId)
                            }
                        }
                    },
                    onFixMatch = {
                        activeOtherMenuFile = null
                        fixMatchOtherFile = file
                    },
                    onDismiss = { activeOtherMenuFile = null },
                )
            }

            fixMatchOtherFile?.let { file ->
                FixMatchSheetHost(
                    model = model,
                    targetFile = file,
                    currentTitle = null,
                    initialMode = FixMatchInitialMode.SEARCH,
                    onOpenTmdbSettings = {
                        fixMatchOtherFile = null
                        nav.openSettingsMetadata()
                    },
                    onApplied = { applied ->
                        fixMatchOtherFile = null
                        nav.showFixMatchUndoToast(
                            message = formatFixMatchDoneMessage(context, applied),
                            undoToken = applied.undoToken,
                        )
                    },
                    onDismiss = { fixMatchOtherFile = null },
                )
            }
        },
    )
}

/** Collects per-source counts & unfiltered total ONLY while the source filter sheet is open. */
@Composable
private fun SourceFilterSheetHost(
    activeTab: LibraryTab,
    sources: List<MediaSource>,
    selectedSourceId: String?,
    model: WallModel,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val librarySourcesMeta by model.librarySourcesMeta.collectAsState()
    val countsBySource by remember(model, activeTab) {
        when (activeTab) {
            LibraryTab.MOVIES -> model.observeTitleCountsBySource(TitleKind.MOVIE)
            LibraryTab.SERIES -> model.observeTitleCountsBySource(TitleKind.SERIES)
            LibraryTab.OTHER -> model.observeOtherCountsBySource()
            LibraryTab.SOURCES -> emptyFlow()
        }
    }.collectAsState(emptyMap())
    val totalAllCount by remember(model, activeTab) {
        when (activeTab) {
            LibraryTab.MOVIES -> model.observeLibraryTitleCount(TitleKind.MOVIE, null)
            LibraryTab.SERIES -> model.observeLibraryTitleCount(TitleKind.SERIES, null)
            LibraryTab.OTHER -> model.observeLibraryOtherCount(null)
            LibraryTab.SOURCES -> emptyFlow()
        }
    }.collectAsState(0)

    // derivedStateOf tracks model.shelves[sid] SnapshotStateMap transitions (Ready -> Failed) reactively
    val filterOptions by remember(sources, countsBySource, librarySourcesMeta) {
        derivedStateOf {
            buildSourceFilterOptions(
                sources = sources,
                countsBySource = countsBySource,
                isUnavailable = { model.isSourceUnavailable(it) },
                displayNameFor = { model.sourceDisplayName(it) },
            )
        }
    }

    LibrarySourceFilterSheet(
        options = filterOptions,
        selectedSourceId = selectedSourceId,
        isOtherTab = activeTab == LibraryTab.OTHER,
        totalAllCount = totalAllCount,
        onSelect = onSelect,
        onDismiss = onDismiss,
    )
}

@Composable
private fun sortOrderLabel(order: LibrarySortOrder): String = when (order) {
    LibrarySortOrder.RECENT_ADDED -> stringResource(R.string.lib_sort_recent)
    LibrarySortOrder.NAME -> stringResource(R.string.lib_sort_name)
    LibrarySortOrder.YEAR -> stringResource(R.string.lib_sort_year)
    LibrarySortOrder.RATING -> stringResource(R.string.lib_sort_rating)
}

@Composable
private fun ScanProgressPill(sourceName: String, progress: ScanProgress) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BreathingDot(Wall.Text2)
        val text = if (progress.total > 0) {
            stringResource(
                R.string.lib_scanning_progress,
                sourceName,
                formatLibraryCount(progress.done),
                formatLibraryCount(progress.total),
            )
        } else {
            stringResource(R.string.lib_scanning_starting, sourceName)
        }
        Text(text, style = WallType.Caption, color = Wall.Text2, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun TmdbUnavailableBanner(
    status: TmdbStatus,
    pendingCount: Int,
    retrying: Boolean,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val message = when (status) {
        is TmdbStatus.KeyMissing -> stringResource(R.string.lib_tmdb_key_missing_banner)
        is TmdbStatus.KeyRejected -> stringResource(R.string.lib_tmdb_key_rejected_banner)
        is TmdbStatus.Unreachable -> if (pendingCount > 0) {
            stringResource(R.string.lib_tmdb_unavailable_banner, pendingCount)
        } else {
            stringResource(R.string.lib_tmdb_unavailable_banner_generic)
        }
        else -> return
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Wall.Radius))
            .background(Wall.Surface)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(WallIcons.Alert, null, Modifier.size(28.dp), tint = Wall.Danger)
        Text(
            text = message,
            style = WallType.Caption,
            color = Wall.Text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        WallButton(
            text = stringResource(R.string.action_retry),
            onClick = onRetry,
            small = true,
            enabled = !retrying,
        )
        WallButton(
            text = stringResource(R.string.lib_tmdb_open_settings),
            onClick = onOpenSettings,
            kind = ButtonKind.Plain,
            small = true,
        )
    }
}

@Composable
private fun PaginatedTitlesTab(
    kind: TitleKind,
    sourceFilterId: String?,
    sortOrder: LibrarySortOrder,
    scanning: Boolean,
    tmdbClient: TmdbClient?,
    model: WallModel,
    nav: WallNav,
    onClearFilter: () -> Unit,
) {
    val pageKey = "lib-grid:${kind.name}:${sourceFilterId.orEmpty()}:${sortOrder.name}"
    val gridState = nav.keep(Page.Tabs(Tab.Library), pageKey) { LazyGridState() }
    val countFlow = remember(model, kind, sourceFilterId) {
        model.observeLibraryTitleCount(kind, sourceFilterId)
    }
    // Hidden or locked sources leave (and opened ones join) from a fresh first page
    val privacyEpoch by model.privacyEpoch.collectAsState()
    PaginatedTitlesTabCore(
        kind = kind,
        sourceFilterId = sourceFilterId,
        sortOrder = sortOrder,
        scanning = scanning,
        tmdbClient = tmdbClient,
        gridState = gridState,
        countFlow = countFlow,
        loadPage = { limit, offset ->
            model.loadLibraryTitlePage(
                kind = kind,
                sourceId = sourceFilterId,
                sort = sortOrder,
                limit = limit,
                offset = offset,
            )
        },
        findExistingKeys = { keys ->
            model.findExistingLibraryTitleKeys(
                kind = kind,
                sourceId = sourceFilterId,
                keys = keys,
            )
        },
        onOpenTitle = { nav.openLibraryTitle(it) },
        onClearFilter = onClearFilter,
        onAddSource = { nav.openAddSource() },
        resetKey = privacyEpoch,
    )
}

@Composable
internal fun PaginatedTitlesTabCore(
    kind: TitleKind,
    sourceFilterId: String?,
    sortOrder: LibrarySortOrder,
    scanning: Boolean,
    tmdbClient: TmdbClient?,
    gridState: LazyGridState,
    countFlow: Flow<Int>,
    loadPage: suspend (limit: Int, offset: Int) -> List<LibraryTitleCardRow>,
    onOpenTitle: (String) -> Unit,
    onClearFilter: () -> Unit,
    onAddSource: () -> Unit,
    findExistingKeys: (suspend (Collection<String>) -> Set<String>)? = null,
    /** A new value starts the grid over from its first page. */
    resetKey: Int = 0,
    throttleMs: Long = LibraryGridWindowMerger.LIVE_REFRESH_THROTTLE_MS,
    rayLeaveCommitDelayMs: Long = LibraryGridWindowMerger.RAY_LEAVE_COMMIT_DELAY_MS,
    clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    var retryToken by remember(kind, sourceFilterId, sortOrder) { mutableIntStateOf(0) }
    val currentLoadPage by rememberUpdatedState(loadPage)
    val currentFindExistingKeys by rememberUpdatedState(findExistingKeys)
    val feed = remember(kind, sourceFilterId, sortOrder, retryToken, resetKey) {
        LibraryPaginatedFeed(
            pageSize = LibraryGridWindowMerger.PAGE_SIZE,
            includeHeadOnRefresh = sortOrder == LibrarySortOrder.RECENT_ADDED,
            keyOf = { it.titleKey },
            loadPage = { limit, offset -> currentLoadPage(limit, offset) },
            findExistingKeys = currentFindExistingKeys?.let { fn -> { keys -> fn(keys) } },
            firstVisibleIndexProvider = { gridState.firstVisibleItemIndex },
            throttleMs = throttleMs,
            clockMs = clockMs,
        )
    }
    val snap by feed.state.collectAsState()
    val currentSnap by rememberUpdatedState(snap)

    // Hover & scroll-top tracking for ux-spec §3.11.4:
    // - Hover freezes all key changes/removals/prepends; ray-exit flushes eligible updates after delay.
    // - Mid-scroll (not hovering) applies non-shifting key migrations immediately while buffering shifts.
    val hoveredKeys = remember(kind, sourceFilterId, sortOrder) { mutableStateMapOf<String, Boolean>() }
    val isGridHovered by remember(hoveredKeys) { derivedStateOf { hoveredKeys.values.any { it } } }
    val isAtTop by remember(gridState) {
        derivedStateOf { gridState.firstVisibleItemIndex == 0 && gridState.firstVisibleItemScrollOffset == 0 }
    }
    LaunchedEffect(isGridHovered, isAtTop, feed) {
        feed.updateHoverAndScroll(hovered = isGridHovered, atTop = isAtTop)
        if (feed.hasFlushablePending()) {
            delay(rayLeaveCommitDelayMs)
            feed.flushPendingIfEligible()
        }
    }

    // Initial page load (uncancellable by count emissions) + true-throttled bounded live refresh
    LaunchedEffect(feed, countFlow) {
        feed.run(countFlow)
    }

    val nearEnd by remember(gridState) {
        derivedStateOf {
            val totalLoaded = gridState.layoutInfo.totalItemsCount
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            totalLoaded > 0 && lastVisible >= totalLoaded - 24
        }
    }
    LaunchedEffect(feed) {
        snapshotFlow {
            val s = currentSnap
            if (nearEnd && s.hasMore && !s.loadingMore && s.loadMoreError == null && s.items.isNotEmpty()) {
                s.items.size
            } else {
                -1
            }
        }.distinctUntilChanged().filter { it >= 0 }.collect {
            feed.loadMore()
        }
    }

    val latestTotal = snap.latestTotalCount ?: 0
    LibraryTitlesGridContent(
        items = snap.items,
        loadingInitial = !snap.loadedOnce || (snap.items.isEmpty() && scanning && latestTotal > 0 && snap.loadError == null),
        loadError = snap.loadError,
        loadMoreError = snap.loadMoreError,
        filteredBySource = sourceFilterId != null,
        kind = kind,
        tmdbClient = tmdbClient,
        gridState = gridState,
        onOpenTitle = onOpenTitle,
        onClearFilter = onClearFilter,
        onAddSource = onAddSource,
        onRetry = {
            if (snap.items.isNotEmpty() && snap.loadMoreError != null) {
                feed.clearLoadMoreError()
            } else {
                retryToken++
            }
        },
        onCardHoverChanged = { key, hovered ->
            if (hovered) hoveredKeys[key] = true else hoveredKeys.remove(key)
        },
    )
}

@Composable
internal fun LibraryTitlesGridContent(
    items: List<LibraryTitleCardRow>,
    loadingInitial: Boolean,
    filteredBySource: Boolean,
    kind: TitleKind,
    tmdbClient: TmdbClient?,
    gridState: LazyGridState = remember { LazyGridState() },
    loadError: Throwable? = null,
    loadMoreError: Throwable? = null,
    onOpenTitle: (String) -> Unit,
    onClearFilter: () -> Unit,
    onAddSource: () -> Unit,
    onRetry: () -> Unit = {},
    onCardHoverChanged: ((String, Boolean) -> Unit)? = null,
) {
    val deduped = remember(items) { LibraryGridDeduplicator.deduplicateTitles(items) }
    when {
        loadError != null && deduped.isEmpty() -> {
            Column(
                modifier = Modifier.padding(horizontal = Wall.Margin, vertical = 32.dp).width(680.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Notice(stringResource(R.string.lib_load_error), danger = true)
                WallButton(
                    text = stringResource(R.string.action_retry),
                    onClick = onRetry,
                    icon = WallIcons.Refresh,
                    kind = ButtonKind.Primary,
                    small = true,
                )
            }
        }
        loadingInitial && deduped.isEmpty() -> {
            Row(
                modifier = Modifier.padding(horizontal = Wall.Margin, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                repeat(6) { Skeleton(Modifier.size(172.dp, 258.dp), Wall.RadiusPoster) }
            }
        }
        deduped.isEmpty() -> {
            Column(
                modifier = Modifier.padding(horizontal = Wall.Margin, vertical = 32.dp).width(680.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Text(
                    text = if (filteredBySource) {
                        stringResource(R.string.lib_empty_filtered)
                    } else if (kind == TitleKind.MOVIE) {
                        stringResource(R.string.lib_empty_movies)
                    } else {
                        stringResource(R.string.lib_empty_series)
                    },
                    style = WallType.Body,
                    color = Wall.Text2,
                )
                if (filteredBySource) {
                    WallButton(
                        text = stringResource(R.string.lib_clear_source_filter),
                        onClick = onClearFilter,
                        kind = ButtonKind.Plain,
                        small = true,
                    )
                } else {
                    WallButton(
                        text = stringResource(R.string.library_add_source),
                        onClick = onAddSource,
                        icon = WallIcons.Plus,
                        kind = ButtonKind.Plain,
                        small = true,
                    )
                }
            }
        }
        else -> {
            LazyVerticalGrid(
                columns = GridCells.Fixed(6),
                modifier = Modifier.fillMaxSize().focusRestorer(),
                state = gridState,
                contentPadding = PaddingValues(start = Wall.Margin, end = Wall.Margin, top = 8.dp, bottom = 64.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalArrangement = Arrangement.spacedBy(26.dp),
            ) {
                items(deduped, key = { it.titleKey }) { row ->
                    LibraryPosterCard(
                        title = row.title,
                        year = row.year,
                        titleKey = row.titleKey,
                        posterUrl = row.posterUrl,
                        tmdbClient = tmdbClient,
                        onClick = { onOpenTitle(row.titleKey) },
                        width = 172.dp,
                        height = 258.dp,
                        onHoverChanged = onCardHoverChanged?.let { cb -> { h -> cb(row.titleKey, h) } },
                    )
                }
                if (loadMoreError != null) {
                    item(key = "load-more-err", span = { GridItemSpan(maxLineSpan) }) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Notice(stringResource(R.string.lib_load_more_error), danger = true)
                            WallButton(stringResource(R.string.action_retry), onRetry, small = true)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PaginatedOtherVideosTab(
    sourceFilterId: String?,
    sortOrder: LibrarySortOrder,
    scanning: Boolean,
    tmdbClient: TmdbClient?,
    progressMap: Map<Pair<String, String>, WatchProgress>,
    model: WallModel,
    nav: WallNav,
    onOpenMenu: (LibraryFileEntity) -> Unit,
    onClearFilter: () -> Unit,
) {
    val pageKey = "lib-other:${sourceFilterId.orEmpty()}:${sortOrder.name}"
    val gridState = nav.keep(Page.Tabs(Tab.Library), pageKey) { LazyGridState() }
    val countFlow = remember(model, sourceFilterId) {
        model.observeLibraryOtherCount(sourceFilterId)
    }
    var retryToken by remember(sourceFilterId, sortOrder) { mutableIntStateOf(0) }
    // Hidden or locked sources leave (and opened ones join) from a fresh first page
    val privacyEpoch by model.privacyEpoch.collectAsState()
    val feed = remember(sourceFilterId, sortOrder, retryToken, privacyEpoch) {
        LibraryPaginatedFeed(
            pageSize = LibraryGridWindowMerger.OTHER_PAGE_SIZE,
            includeHeadOnRefresh = sortOrder == LibrarySortOrder.RECENT_ADDED,
            keyOf = { "${it.sourceId}\u0000${it.itemId}" },
            loadPage = { limit, offset ->
                model.loadLibraryOtherPage(
                    sourceId = sourceFilterId,
                    sort = sortOrder,
                    limit = limit,
                    offset = offset,
                )
            },
            findExistingKeys = { keys ->
                model.findExistingLibraryOtherKeys(
                    sourceId = sourceFilterId,
                    keys = keys,
                )
            },
            firstVisibleIndexProvider = { gridState.firstVisibleItemIndex },
        )
    }
    val snap by feed.state.collectAsState()
    val currentSnap by rememberUpdatedState(snap)

    val hoveredKeys = remember(sourceFilterId, sortOrder) { mutableStateMapOf<String, Boolean>() }
    val isGridHovered by remember(hoveredKeys) { derivedStateOf { hoveredKeys.values.any { it } } }
    val isAtTop by remember(gridState) {
        derivedStateOf { gridState.firstVisibleItemIndex == 0 && gridState.firstVisibleItemScrollOffset == 0 }
    }
    LaunchedEffect(isGridHovered, isAtTop, feed) {
        feed.updateHoverAndScroll(hovered = isGridHovered, atTop = isAtTop)
        if (feed.hasFlushablePending()) {
            delay(LibraryGridWindowMerger.RAY_LEAVE_COMMIT_DELAY_MS)
            feed.flushPendingIfEligible()
        }
    }

    LaunchedEffect(feed, countFlow) {
        feed.run(countFlow)
    }

    val nearEnd by remember(gridState) {
        derivedStateOf {
            val totalLoaded = gridState.layoutInfo.totalItemsCount
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            totalLoaded > 0 && lastVisible >= totalLoaded - 16
        }
    }
    LaunchedEffect(feed) {
        snapshotFlow {
            val s = currentSnap
            if (nearEnd && s.hasMore && !s.loadingMore && s.loadMoreError == null && s.items.isNotEmpty()) {
                s.items.size
            } else {
                -1
            }
        }.distinctUntilChanged().filter { it >= 0 }.collect {
            feed.loadMore()
        }
    }

    val latestTotal = snap.latestTotalCount ?: 0
    LibraryOtherVideosGridContent(
        items = snap.items,
        loadingInitial = !snap.loadedOnce || (snap.items.isEmpty() && scanning && latestTotal > 0 && snap.loadError == null),
        loadError = snap.loadError,
        loadMoreError = snap.loadMoreError,
        filteredBySource = sourceFilterId != null,
        progressMap = progressMap,
        sourceNameFor = { model.sourceDisplayName(it) },
        tmdbClient = tmdbClient,
        gridState = gridState,
        onPlay = { file, progress ->
            val startMs = if (LibraryWatchState.isResumable(progress)) progress!!.positionMs else 0L
            nav.playLibraryFile(
                sourceId = file.sourceId,
                itemId = file.itemId,
                fallbackTitle = cleanedOtherTitle(file),
                startMs = startMs,
            )
        },
        onOpenMenu = onOpenMenu,
        onClearFilter = onClearFilter,
        onRetry = {
            if (snap.items.isNotEmpty() && snap.loadMoreError != null) {
                feed.clearLoadMoreError()
            } else {
                retryToken++
            }
        },
        onCardHoverChanged = { key, hovered ->
            if (hovered) hoveredKeys[key] = true else hoveredKeys.remove(key)
        },
    )
}

internal fun cleanedOtherTitle(file: LibraryFileEntity): String =
    file.parsedTitle.takeIf { it.isNotBlank() } ?: file.fileName.substringBeforeLast('.', file.fileName)

@Composable
internal fun LibraryOtherVideosGridContent(
    items: List<LibraryFileEntity>,
    loadingInitial: Boolean,
    filteredBySource: Boolean,
    progressMap: Map<Pair<String, String>, WatchProgress>,
    sourceNameFor: (String) -> String,
    tmdbClient: TmdbClient?,
    gridState: LazyGridState = remember { LazyGridState() },
    loadError: Throwable? = null,
    loadMoreError: Throwable? = null,
    onPlay: (LibraryFileEntity, WatchProgress?) -> Unit,
    onOpenMenu: (LibraryFileEntity) -> Unit,
    onClearFilter: () -> Unit,
    onRetry: () -> Unit = {},
    onCardHoverChanged: ((String, Boolean) -> Unit)? = null,
) {
    val deduped = remember(items) { LibraryGridDeduplicator.deduplicateOtherVideos(items) }
    when {
        loadError != null && deduped.isEmpty() -> {
            Column(
                modifier = Modifier.padding(horizontal = Wall.Margin, vertical = 32.dp).width(680.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Notice(stringResource(R.string.lib_load_error), danger = true)
                WallButton(
                    text = stringResource(R.string.action_retry),
                    onClick = onRetry,
                    icon = WallIcons.Refresh,
                    kind = ButtonKind.Primary,
                    small = true,
                )
            }
        }
        loadingInitial && deduped.isEmpty() -> {
            Row(
                modifier = Modifier.padding(horizontal = Wall.Margin, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(32.dp),
            ) {
                repeat(4) { Skeleton(Modifier.size(264.dp, 148.dp), Wall.RadiusPoster) }
            }
        }
        deduped.isEmpty() -> {
            Column(
                modifier = Modifier.padding(horizontal = Wall.Margin, vertical = 32.dp).width(680.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Text(
                    text = if (filteredBySource) {
                        stringResource(R.string.lib_empty_filtered)
                    } else {
                        stringResource(R.string.lib_empty_other)
                    },
                    style = WallType.Body,
                    color = Wall.Text2,
                )
                if (filteredBySource) {
                    WallButton(
                        text = stringResource(R.string.lib_clear_source_filter),
                        onClick = onClearFilter,
                        kind = ButtonKind.Plain,
                        small = true,
                    )
                }
            }
        }
        else -> {
            LazyVerticalGrid(
                columns = GridCells.Fixed(4),
                modifier = Modifier.fillMaxSize().focusRestorer(),
                state = gridState,
                contentPadding = PaddingValues(start = Wall.Margin, end = Wall.Margin, top = 8.dp, bottom = 64.dp),
                horizontalArrangement = Arrangement.spacedBy(32.dp),
                verticalArrangement = Arrangement.spacedBy(28.dp),
            ) {
                items(deduped, key = { "${it.sourceId}\u0000${it.itemId}" }) { file ->
                    val fileKey = "${file.sourceId}\u0000${file.itemId}"
                    val progress = progressMap[file.sourceId to file.itemId]
                    OtherVideoCard(
                        file = file,
                        sourceName = sourceNameFor(file.sourceId),
                        progress = progress,
                        tmdbClient = tmdbClient,
                        onPlay = { onPlay(file, progress) },
                        onOpenMenu = { onOpenMenu(file) },
                        onHoverChanged = onCardHoverChanged?.let { cb -> { h -> cb(fileKey, h) } },
                    )
                }
                if (loadMoreError != null) {
                    item(key = "other-load-more-err", span = { GridItemSpan(maxLineSpan) }) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Notice(stringResource(R.string.lib_load_more_error), danger = true)
                            WallButton(stringResource(R.string.action_retry), onRetry, small = true)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OtherVideoCard(
    file: LibraryFileEntity,
    sourceName: String,
    progress: WatchProgress?,
    tmdbClient: TmdbClient?,
    onPlay: () -> Unit,
    onOpenMenu: () -> Unit,
    onHoverChanged: ((Boolean) -> Unit)? = null,
) {
    val cardSource = remember { MutableInteractionSource() }
    val cardHovered by rememberRayHover(cardSource)
    val menuSource = remember { MutableInteractionSource() }
    val menuHovered by rememberRayHover(menuSource)
    val active = cardHovered || menuHovered
    if (onHoverChanged != null) {
        val currentOnHoverChanged by rememberUpdatedState(onHoverChanged)
        LaunchedEffect(active) { currentOnHoverChanged(active) }
        DisposableEffect(file.sourceId, file.itemId) {
            onDispose { currentOnHoverChanged(false) }
        }
    }
    val scale by animateFloatAsState(if (cardHovered) 1.05f else 1f, tween(140, easing = Wall.Ease), label = "ov-scale")
    val title = remember(file.parsedTitle, file.fileName) { cleanedOtherTitle(file) }
    val localArt = remember(file.sourceId, file.itemId, file.modifiedAt) { localVideoFrameArtwork(file) }
    val isResumable = LibraryWatchState.isResumable(progress)
    val isWatched = LibraryWatchState.isWatched(progress)
    val durationLabel = file.durationMs?.takeIf { it > 0L }?.let { formatDuration(it) }
    val metaLine = listOfNotNull(
        sourceName,
        durationLabel,
        if (isWatched) stringResource(R.string.lib_detail_version_watched_done) else null,
    ).joinToString(" · ")
    val moreDesc = stringResource(R.string.lib_other_menu_title)

    Column(Modifier.width(264.dp)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .zIndex(if (scale > 1f) 1f else 0f)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    shadowElevation = (scale - 1f) / 0.05f * 20.dp.toPx()
                    shape = RoundedCornerShape(Wall.RadiusPoster)
                    clip = true
                },
        ) {
            MetaArtBox(
                locator = null,
                kind = MetaArtKind.STILL,
                title = title,
                year = file.parsedYear,
                seedKey = "${file.sourceId}:${file.itemId}",
                tmdbClient = tmdbClient,
                isLandscape = true,
                showGeneratedText = false,
                fallbackArtwork = localArt,
                modifier = Modifier
                    .fillMaxSize()
                    .semantics { contentDescription = title }
                    .ray(cardSource, onPlay),
            ) {
                if (isResumable) {
                    val frac = LibraryWatchState.progressFraction(progress).coerceIn(0.02f, 1f)
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(Color(0x990E0F12)),
                    ) {
                        Box(
                            Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(frac)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Wall.Accent),
                        )
                    }
                } else if (isWatched) {
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(10.dp)
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(Color(0xB80E0F12)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(WallIcons.Check, null, Modifier.size(18.dp), tint = Wall.Accent)
                    }
                }

                androidx.compose.animation.AnimatedVisibility(
                    visible = cardHovered,
                    modifier = Modifier.align(Alignment.Center),
                    enter = fadeIn(tween(140)),
                    exit = fadeOut(tween(140)),
                ) {
                    Box(
                        Modifier
                            .size(60.dp)
                            .clip(CircleShape)
                            .background(Color(0xEBECECEE)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(WallIcons.Play, null, Modifier.size(26.dp).offset(x = 2.dp), tint = Wall.Bg)
                    }
                }
            }

            // Always mounted & focusable so keyboard/D-pad/remote users can always reach `…`
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .size(48.dp)
                    .graphicsLayer { alpha = if (active) 1f else 0.45f }
                    .clip(CircleShape)
                    .background(if (menuHovered) Wall.FillHi else Color(0xA80E0F12))
                    .semantics { contentDescription = moreDesc }
                    .ray(menuSource, onOpenMenu),
                contentAlignment = Alignment.Center,
            ) {
                Icon(WallIcons.More, null, Modifier.size(24.dp), tint = Wall.Text)
            }
        }

        Text(
            text = title,
            style = WallType.Caption.copy(fontWeight = FontWeight.SemiBold),
            color = Wall.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 12.dp),
        )
        Text(
            text = metaLine,
            style = WallType.Caption,
            color = Wall.Text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

/** Existing 2-pane source browser preserved cleanly under the `按播放源` tab (`library.html`). */
@Composable
private fun BySourceBrowserPane(
    sources: List<MediaSource>,
    lockedSources: List<LockedSourceTile>,
    webDavConfigured: Boolean,
    foundWebDav: String?,
    selectedId: String,
    onSelectSource: (String) -> Unit,
    model: WallModel,
    nav: WallNav,
) {
    val lockedSelected = lockedSources.firstOrNull { it.sourceId == selectedId }
    val selected = if (lockedSelected != null) {
        null
    } else {
        sources.firstOrNull { it.source.id == selectedId } ?: sources.firstOrNull()
    }
    val listing = rememberListing(nav, Page.Tabs(Tab.Library), selected, MediaSource.ROOT)
    val selectedIndexedWorks by remember(model, selected?.source?.id) {
        selected?.let { model.observeActiveWorkCountBySource(it.source.id) } ?: MutableStateFlow(0)
    }.collectAsState(0)

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 40.dp, end = Wall.Margin, top = 8.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(56.dp),
    ) {
        Column(Modifier.width(392.dp).fillMaxHeight()) {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(sources, key = { it.source.id }) { s ->
                    val shelfState = model.shelves[s.source.id]
                    val failedErr = (shelfState as? Load.Failed)?.error
                    val count = (shelfState as? Load.Ready)?.value?.firstOrNull()?.category?.count
                    val sub = when {
                        failedErr is SourceNeedsAuthException -> stringResource(R.string.plugin_status_needs_auth)
                        failedErr is SourceNeedsSetupException -> stringResource(R.string.plugin_status_needs_setup)
                        failedErr != null -> stringResource(R.string.plugin_status_unreachable)
                        count != null -> stringResource(R.string.library_label_with_count, s.source.description, count)
                        else -> s.source.description
                    }
                    ListRow(
                        label = s.source.name,
                        sub = sub,
                        subDanger = failedErr != null,
                        lead = s.icon(),
                        selected = s == selected,
                    ) { onSelectSource(s.source.id) }
                }
                // Protected sources while locked: a name and a lock, nothing of what is inside
                items(lockedSources, key = { "locked:" + it.sourceId }) { tile ->
                    ListRow(
                        label = tile.name,
                        sub = stringResource(R.string.privacy_badge_locked),
                        lead = WallIcons.Lock,
                        selected = tile == lockedSelected,
                    ) {
                        onSelectSource(tile.sourceId)
                        nav.requireUnlock(listOf(tile.sourceId)) { onSelectSource(tile.sourceId) }
                    }
                }
                if (!webDavConfigured) {
                    item("add-webdav") {
                        val webDavSub = foundWebDav?.let {
                            stringResource(R.string.library_found_webdav, it.substringAfter("://"))
                        } ?: stringResource(R.string.library_webdav_desc)
                        ListRow(
                            label = stringResource(R.string.library_add_webdav),
                            sub = webDavSub,
                            lead = WallIcons.Plus,
                        ) { nav.editWebDav(foundWebDav) }
                    }
                }
            }
            Row(
                Modifier.padding(start = 24.dp, top = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                WallButton(
                    stringResource(R.string.library_add_source),
                    { nav.openAddSource() },
                    icon = WallIcons.Plus,
                    kind = ButtonKind.Plain,
                    small = true,
                )
                RoundButton(WallIcons.Gear, { nav.openSources() }, filled = true)
            }
        }

        if (lockedSelected != null) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Text(lockedSelected.name, style = WallType.Title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    stringResource(R.string.privacy_badge_locked),
                    style = WallType.Caption,
                    color = Wall.Text2,
                    modifier = Modifier.padding(top = 4.dp, bottom = 20.dp),
                )
                Icon(WallIcons.Lock, null, Modifier.size(48.dp), tint = Wall.Text2)
                Text(
                    stringResource(R.string.privacy_locked_pane_body, lockedSelected.name),
                    style = WallType.Body,
                    color = Wall.Text2,
                    modifier = Modifier.padding(top = 16.dp, bottom = 24.dp).widthIn(max = 640.dp),
                )
                WallButton(
                    stringResource(R.string.privacy_unlock_btn),
                    { nav.requireUnlock(listOf(lockedSelected.sourceId)) { onSelectSource(lockedSelected.sourceId) } },
                    icon = WallIcons.Lock,
                    kind = ButtonKind.Primary,
                )
            }
        } else if (selected != null) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Text(selected.source.name, style = WallType.Title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    selected.source.description,
                    style = WallType.Caption,
                    color = Wall.Text2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp, bottom = 20.dp),
                )
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    CompositionLocalProvider(LocalMediaSource provides selected) {
                        FolderPane(
                            src = selected,
                            listing = listing,
                            indexedWorksCount = selectedIndexedWorks,
                            model = model,
                            nav = nav,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FolderPane(
    src: MediaSource,
    listing: Listing,
    indexedWorksCount: Int,
    model: WallModel,
    nav: WallNav,
) {
    val error = listing.error
    when {
        error != null && listing.items.isEmpty() -> SourceProblem(
            src = src,
            error = error,
            indexedWorksCount = indexedWorksCount,
            model = model,
            nav = nav,
        ) { retry(listing) }
        listing.items.isEmpty() && listing.next != null -> LazyVerticalGrid(
            GridCells.Fixed(3),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
            userScrollEnabled = false,
        ) {
            items(6) { Skeleton(Modifier.height(148.dp), Wall.Radius) }
        }
        listing.items.isEmpty() -> Text(
            stringResource(R.string.library_empty_videos),
            style = WallType.Body,
            color = Wall.Text2,
        )
        else -> LazyVerticalGrid(
            GridCells.Fixed(3),
            Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
            contentPadding = PaddingValues(top = 8.dp, bottom = 48.dp),
        ) {
            items(listing.items.distinctBy { it.id }, key = { it.id }) { item ->
                val countLabel = item.childCount?.let { stringResource(R.string.home_folder_count, it) }
                    ?: item.subtitle?.takeIf { it.isNotEmpty() }
                FolderTile(
                    item.title,
                    countLabel,
                    item.previews.ifEmpty { listOfNotNull(item.poster, item.backdrop, item.thumb) },
                    { nav.item(src, item) },
                    Modifier.height(148.dp),
                )
            }
        }
    }
}

/** Says what happened and gives one thing to do about it; no error codes (library.html, offline, §3.2). */
@Composable
private fun SourceProblem(
    src: MediaSource,
    error: Throwable,
    indexedWorksCount: Int,
    model: WallModel,
    nav: WallNav,
    retry: () -> Unit,
) {
    val presentation = rememberErrorPresentation(
        error = error,
        source = src,
        needsPermissionReconfirm = model.needsPermissionReconfirm(src),
    )
    Column(Modifier.width(660.dp)) {
        Icon(WallIcons.Alert, null, Modifier.size(48.dp), tint = if (presentation.danger) Wall.Danger else Wall.Text2)
        Text(
            presentation.message,
            style = WallType.Head,
            modifier = Modifier.padding(top = 20.dp),
        )
        presentation.hint?.let { hintText ->
            Text(
                hintText,
                style = WallType.Body,
                color = Wall.Text2,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        if (indexedWorksCount > 0) {
            Text(
                stringResource(R.string.lib_offline_indexed_hint, formatLibraryCount(indexedWorksCount)),
                style = WallType.Body,
                color = Wall.Text2,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        SourceErrorActionButtons(
            presentation = presentation,
            source = src,
            nav = nav,
            onRetry = retry,
            onDismiss = { nav.back() },
            primaryAsWhite = true,
            modifier = Modifier.padding(top = 32.dp),
        )
    }
}

@Composable
internal fun LibrarySourceFilterSheet(
    options: List<SourceFilterOption>,
    selectedSourceId: String?,
    isOtherTab: Boolean,
    totalAllCount: Int,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    LibraryModalSheet(
        title = stringResource(R.string.lib_filter_sheet_title),
        subtitle = stringResource(R.string.lib_filter_sheet_sub),
        width = 620.dp,
        onDismiss = onDismiss,
    ) { firstItemFocus ->
        LazyColumn(
            modifier = Modifier.heightIn(max = 420.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item("all") {
                val formattedAll = formatLibraryCount(totalAllCount)
                val allSub = if (isOtherTab) {
                    stringResource(R.string.lib_filter_all_other_count, formattedAll)
                } else {
                    stringResource(R.string.lib_filter_all_count, formattedAll)
                }
                LibrarySheetCheckRow(
                    label = stringResource(R.string.lib_filter_all_sources),
                    sub = allSub,
                    lead = null,
                    selected = selectedSourceId == null,
                    subDanger = false,
                    modifier = Modifier.focusRequester(firstItemFocus),
                    onClick = { onSelect(null) },
                )
            }
            items(options, key = { it.sourceId }) { opt ->
                val formatted = formatLibraryCount(opt.count)
                val sub = when {
                    opt.unavailable && isOtherTab ->
                        stringResource(R.string.lib_filter_source_offline_other_count, formatted)
                    opt.unavailable ->
                        stringResource(R.string.lib_filter_source_offline_count, formatted)
                    isOtherTab ->
                        stringResource(R.string.lib_filter_source_other_count, formatted)
                    else ->
                        stringResource(R.string.lib_filter_source_count, formatted)
                }
                LibrarySheetCheckRow(
                    label = opt.displayName,
                    sub = sub,
                    lead = opt.icon,
                    selected = selectedSourceId == opt.sourceId,
                    subDanger = opt.unavailable,
                    onClick = { onSelect(opt.sourceId) },
                )
            }
        }
    }
}

@Composable
private fun LibrarySortSheet(
    options: List<LibrarySortOrder>,
    selected: LibrarySortOrder,
    onSelect: (LibrarySortOrder) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    LibraryModalSheet(
        title = stringResource(R.string.lib_sort_sheet_title),
        onDismiss = onDismiss,
    ) { firstItemFocus ->
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEachIndexed { idx, opt ->
                LibrarySheetCheckRow(
                    label = sortOrderLabel(opt),
                    sub = null,
                    lead = null,
                    selected = opt == selected,
                    subDanger = false,
                    modifier = if (idx == 0) Modifier.focusRequester(firstItemFocus) else Modifier,
                    onClick = { onSelect(opt) },
                )
            }
        }
    }
}

@Composable
internal fun OtherVideoMenuSheet(
    file: LibraryFileEntity,
    progress: WatchProgress?,
    onPlay: () -> Unit,
    onToggleWatched: (Boolean) -> Unit,
    onFixMatch: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val isWatched = LibraryWatchState.isWatched(progress)
    val isResumable = LibraryWatchState.isResumable(progress)
    LibraryModalSheet(
        title = cleanedOtherTitle(file),
        onDismiss = onDismiss,
    ) { firstItemFocus ->
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LibrarySheetCheckRow(
                label = stringResource(if (isResumable) R.string.lib_other_resume_now else R.string.lib_other_play_now),
                sub = null,
                lead = WallIcons.Play,
                selected = false,
                subDanger = false,
                modifier = Modifier.focusRequester(firstItemFocus),
                onClick = onPlay,
            )
            LibrarySheetCheckRow(
                label = stringResource(if (isWatched) R.string.lib_detail_mark_unwatched else R.string.lib_detail_mark_watched),
                sub = null,
                lead = WallIcons.Check,
                selected = false,
                subDanger = false,
                onClick = { onToggleWatched(!isWatched) },
            )
            LibrarySheetCheckRow(
                label = stringResource(R.string.fix_match_identify),
                sub = null,
                lead = WallIcons.Search,
                selected = false,
                subDanger = false,
                onClick = onFixMatch,
            )
        }
    }
}

/**
 * Focus-trapping & focus-restoring host for screens presenting [LibraryModalSheet].
 * Blocks focus from entering background children (including `LazyVerticalGrid` cards) while
 * [hasOpenSheet] is true, and restores focus to the previously focused background element once
 * the sheet closes.
 */
@Composable
internal fun LibraryModalFocusHost(
    hasOpenSheet: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
    modal: @Composable BoxScope.() -> Unit,
) {
    val backgroundFocus = remember { FocusRequester() }
    var wasOpen by remember { mutableStateOf(false) }

    // Capture the active descendant focus target synchronously during the open frame,
    // before LibraryModalSheet steals focus after layout.
    if (hasOpenSheet && !wasOpen) {
        SideEffect {
            runCatching { backgroundFocus.saveFocusedChild() }
        }
    }

    LaunchedEffect(hasOpenSheet) {
        if (wasOpen && !hasOpenSheet) {
            withFrameNanos { }
            val restored = runCatching { backgroundFocus.restoreFocusedChild() }.getOrDefault(false)
            if (!restored) {
                runCatching { backgroundFocus.requestFocus() }
            }
        }
        wasOpen = hasOpenSheet
    }

    Box(modifier) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(backgroundFocus)
                .focusProperties {
                    if (hasOpenSheet) {
                        onEnter = { cancelFocusChange() }
                    }
                }
                .focusGroup(),
            content = content,
        )
        if (hasOpenSheet) {
            modal()
        }
    }
}

/**
 * Shared modal container matching Dreama's dark sheet style (`Wall.Sheet`, `Wall.RadiusXl`, >= 24sp).
 * Waits for first-frame layout before requesting focus into [firstItemFocus], traps D-pad/gamepad
 * exit via `focusProperties { onExit = { cancelFocusChange() } }`, and avoids placing focusable
 * click handlers on the scrim/card containers.
 */
@Composable
internal fun LibraryModalSheet(
    title: String,
    subtitle: String? = null,
    width: Dp = 640.dp,
    restoreFocusOnDismiss: FocusRequester? = null,
    onDismiss: () -> Unit,
    content: @Composable (firstItemFocus: FocusRequester) -> Unit,
) {
    val firstItemFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }
    var hasSheetFocus by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        // Wait for first-frame layout so lazy rows inside the sheet are placed and focusable
        withFrameNanos { }
        runCatching { firstItemFocus.requestFocus() }
        if (!hasSheetFocus) {
            withFrameNanos { }
            runCatching { firstItemFocus.requestFocus() }
        }
        if (!hasSheetFocus) {
            runCatching { closeFocus.requestFocus() }
        }
    }

    if (restoreFocusOnDismiss != null) {
        DisposableEffect(restoreFocusOnDismiss) {
            onDispose {
                runCatching { restoreFocusOnDismiss.requestFocus() }
            }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Wall.Scrim)
            .pointerInput(onDismiss) {
                detectTapGestures { onDismiss() }
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .width(width)
                .shadow(40.dp, RoundedCornerShape(Wall.RadiusXl))
                .clip(RoundedCornerShape(Wall.RadiusXl))
                .background(Wall.Sheet)
                .pointerInput(Unit) {
                    detectTapGestures {}
                }
                .onFocusChanged { hasSheetFocus = it.hasFocus }
                .focusProperties {
                    onExit = { cancelFocusChange() }
                }
                .focusRestorer(firstItemFocus)
                .focusGroup()
                .padding(horizontal = 40.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = WallType.Head, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            subtitle,
                            style = WallType.Caption,
                            color = Wall.Text2,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
                Spacer(Modifier.width(16.dp))
                RoundButton(
                    icon = WallIcons.Close,
                    onClick = onDismiss,
                    modifier = Modifier.focusRequester(closeFocus),
                    filled = true,
                )
            }
            content(firstItemFocus)
        }
    }
}

@Composable
internal fun LibrarySheetCheckRow(
    label: String,
    sub: String?,
    lead: ImageVector?,
    selected: Boolean,
    subDanger: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(source)
    val activeHover = hovered && enabled
    val bg by animateColorAsState(
        when {
            !enabled -> Wall.Surface.copy(alpha = 0.55f)
            selected -> Wall.Sel
            activeHover -> Wall.SurfaceHi
            else -> Wall.Surface
        },
        tween(120),
        label = "sheet-row",
    )
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 88.dp)
            .graphicsLayer { alpha = if (enabled) 1f else 0.55f }
            .clip(RoundedCornerShape(Wall.Radius))
            .background(bg)
            .then(if (enabled) Modifier.ray(source, onClick) else Modifier.focusProperties { canFocus = false })
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        if (lead != null) {
            Icon(lead, null, Modifier.size(32.dp), tint = if (selected) Wall.Text else Wall.Text2)
        }
        Column(Modifier.weight(1f)) {
            Text(label, style = WallType.Label, color = Wall.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!sub.isNullOrBlank()) {
                Text(
                    sub,
                    style = WallType.Caption,
                    color = if (subDanger) Wall.Danger else Wall.Text2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        if (selected) {
            Icon(WallIcons.Check, null, Modifier.size(28.dp), tint = Wall.Accent)
        }
    }
}

/**
 * One category or folder as a 6 column grid of posters (library.html, grid).
 * The poster carries the title, so nothing is repeated under it.
 */
@Composable
fun GridScreen(model: WallModel, nav: WallNav, page: Page.Grid) {
    val src = model.source(page.sourceId)
    val listing = rememberListing(nav, page, src, page.categoryId)
    val grid = nav.keep(page, "grid") { LazyGridState() }
    val nearEnd by remember {
        derivedStateOf {
            val last = grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= grid.layoutInfo.totalItemsCount - 12
        }
    }
    LaunchedEffect(listing) {
        // Keyed by the item count so a page that still leaves the end in view asks for the next one
        snapshotFlow { if (nearEnd && listing.next != null && listing.items.isNotEmpty()) listing.items.size else -1 }
            .filter { it >= 0 }.collect {
            if (src != null) {
                listing.more(src, page.categoryId)
            }
        }
    }
    val cellW: Dp = 172.dp
    val cellH: Dp = 258.dp
    CompositionLocalProvider(LocalMediaSource provides src) {
        Box(Modifier.fillMaxSize()) {
            val error = listing.error
            when {
                src == null -> Box(Modifier.offset(64.dp, 160.dp)) { Notice(stringResource(R.string.library_source_missing)) }
                error != null && listing.items.isEmpty() -> Box(Modifier.offset(64.dp, 160.dp)) {
                    SourceProblem(src, error, indexedWorksCount = 0, model = model, nav = nav) { retry(listing) }
                }
                listing.items.isEmpty() && listing.next != null -> Row(
                    Modifier.offset(64.dp, 128.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    repeat(6) { Skeleton(Modifier.size(cellW, cellH), 14.dp) }
                }
                listing.items.isEmpty() -> Text(
                    stringResource(R.string.library_empty_videos),
                    style = WallType.Body,
                    color = Wall.Text2,
                    modifier = Modifier.offset(64.dp, 160.dp),
                )
                else -> LazyVerticalGrid(
                    GridCells.Fixed(6),
                    Modifier.fillMaxSize(),
                    state = grid,
                    contentPadding = PaddingValues(start = Wall.Margin, end = Wall.Margin, top = 128.dp, bottom = 64.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalArrangement = Arrangement.spacedBy(26.dp),
                ) {
                    items(listing.items.distinctBy { it.id }, key = { it.id }) { item ->
                        if (item.isFolder) {
                            val countLabel = item.childCount?.let { stringResource(R.string.home_folder_count, it) }
                            FolderTile(
                                item.title,
                                countLabel,
                                item.previews.ifEmpty { listOfNotNull(item.poster, item.thumb) },
                                { nav.item(src, item) },
                                Modifier.size(cellW, cellH),
                            )
                        } else {
                            Poster(
                                item.title,
                                item.poster ?: item.thumb ?: item.backdrop,
                                { nav.item(src, item) },
                                width = cellW,
                                height = cellH,
                            )
                        }
                    }
                }
            }
            // The header sits over the grid's top padding so scrolled rows pass under it
            Box(Modifier.fillMaxWidth().height(112.dp).background(Wall.Bg))
            Box(Modifier.offset(64.dp, 32.dp)) { RoundButton(WallIcons.ChevL, { nav.back() }, filled = true) }
            Row(
                Modifier.offset(152.dp, 32.dp).height(64.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Text(
                    page.title,
                    style = WallType.Title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                val n = page.count ?: listing.items.size.takeIf { listing.next == null && it > 0 }
                src?.let {
                    val label = n?.let { c -> stringResource(R.string.library_label_with_count, it.source.name, c) }
                        ?: it.source.name
                    Text(label, style = WallType.Caption, color = Wall.Text2)
                }
            }
        }
    }
}
