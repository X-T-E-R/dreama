package com.limelight.local.wall

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

private const val TITLE_PAGE_SIZE = 120
private const val OTHER_PAGE_SIZE = 80

private fun MediaSource.icon() = when (source.kind) {
    SourceKind.LOCAL -> WallIcons.Headset
    SourceKind.WEBDAV -> WallIcons.Cloud
    SourceKind.PLUGIN -> WallIcons.Server
}

private fun sourceIconForId(sourceId: String, source: MediaSource?): ImageVector = when {
    source != null -> source.icon()
    sourceId == LocalVideoSource.ID -> WallIcons.Headset
    sourceId == WebDavSource.ID -> WallIcons.Cloud
    else -> WallIcons.Server
}

/** One row inside the "只看哪个播放源" source filter sheet (`library.html`). */
internal data class SourceFilterOption(
    val sourceId: String,
    val displayName: String,
    val icon: ImageVector,
    val count: Int,
    val unavailable: Boolean,
)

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
 * - 4 tabs: 电影 / 剧集 / 其他视频 / 按播放源 (remembers last tab off main thread).
 * - Source filter (`全部播放源 ▾`) & Sort (`最近添加 ▾`) sheets.
 * - TMDB unavailable banner, live scan progress, SQL-paginated 6-col Movies/Series grids,
 *   4-col Other Videos grid (direct play + `…` watched toggle), and 2-pane 按播放源 browser.
 */
@Composable
fun LibraryScreen(model: WallModel, nav: WallNav) {
    val sources by model.sources.collectAsState()
    val found by model.discovered.collectAsState()
    val activeTab by model.lastLibraryTab.collectAsState()
    val scanProgress by model.libraryScanProgress.collectAsState()
    val libraryStats by model.libraryStats.collectAsState()
    val librarySourcesMeta by model.librarySourcesMeta.collectAsState()
    val tmdbClient by model.tmdbClient.collectAsState()
    val fallbackTmdbStatus = remember { MutableStateFlow<TmdbStatus>(TmdbStatus.Idle) }
    val tmdbStatus by (tmdbClient?.status ?: fallbackTmdbStatus).collectAsState()
    val otherProgressMap by model.otherVideosProgressMap.collectAsState()
    val scope = rememberCoroutineScope()

    var sourceFilterId by rememberSaveable { mutableStateOf<String?>(null) }
    var sortOrderName by rememberSaveable { mutableStateOf(LibrarySortOrder.RECENT_ADDED.name) }
    val rawSortOrder = remember(sortOrderName) {
        LibrarySortOrder.entries.firstOrNull { it.name == sortOrderName } ?: LibrarySortOrder.RECENT_ADDED
    }
    val effectiveSortOrder = remember(activeTab, rawSortOrder) {
        if (rawSortOrder in LibrarySortOrder.supportedFor(activeTab)) rawSortOrder
        else LibrarySortOrder.RECENT_ADDED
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

    var showSourceFilterSheet by remember { mutableStateOf(false) }
    var showSortSheet by remember { mutableStateOf(false) }
    var activeOtherMenuFile by remember { mutableStateOf<LibraryFileEntity?>(null) }
    var retryingTmdb by remember { mutableStateOf(false) }

    // Counts per source for the active merged tab
    val movieCountsBySource by remember(model) {
        model.observeTitleCountsBySource(TitleKind.MOVIE)
    }.collectAsState(emptyMap())
    val seriesCountsBySource by remember(model) {
        model.observeTitleCountsBySource(TitleKind.SERIES)
    }.collectAsState(emptyMap())
    val otherCountsBySource by remember(model) {
        model.observeOtherCountsBySource()
    }.collectAsState(emptyMap())

    val activeCountsBySource = when (activeTab) {
        LibraryTab.MOVIES -> movieCountsBySource
        LibraryTab.SERIES -> seriesCountsBySource
        LibraryTab.OTHER -> otherCountsBySource
        LibraryTab.SOURCES -> emptyMap()
    }

    // Build source filter options (connected sources + any offline/disconnected sources with indexed rows)
    val filterOptions = remember(sources, activeCountsBySource, librarySourcesMeta, model.shelves.size) {
        val seen = LinkedHashSet<String>()
        val out = ArrayList<SourceFilterOption>()
        for (src in sources) {
            val sid = src.source.id
            seen.add(sid)
            out += SourceFilterOption(
                sourceId = sid,
                displayName = src.source.name,
                icon = src.icon(),
                count = activeCountsBySource[sid] ?: 0,
                unavailable = model.isSourceUnavailable(sid),
            )
        }
        for ((sid, count) in activeCountsBySource) {
            if (sid !in seen && count > 0) {
                out += SourceFilterOption(
                    sourceId = sid,
                    displayName = model.sourceDisplayName(sid),
                    icon = sourceIconForId(sid, null),
                    count = count,
                    unavailable = true,
                )
            }
        }
        out
    }

    // Reset filter if chosen source no longer exists in either connected sources or Room
    LaunchedEffect(filterOptions, sourceFilterId) {
        val cur = sourceFilterId ?: return@LaunchedEffect
        if (filterOptions.none { it.sourceId == cur }) {
            sourceFilterId = null
        }
    }

    val activeScanEntry = remember(scanProgress) {
        scanProgress.entries.firstOrNull { it.value.running }
    }

    // Total counts for merged tabs (non-distinct so Room table writes also drive paged refreshes)
    val allMoviesTotalCount by remember(model) {
        model.observeLibraryTitleCount(TitleKind.MOVIE, null)
    }.collectAsState(0)
    val allSeriesTotalCount by remember(model) {
        model.observeLibraryTitleCount(TitleKind.SERIES, null)
    }.collectAsState(0)
    val allOtherTotalCount by remember(model) {
        model.observeLibraryOtherCount(null)
    }.collectAsState(0)

    val moviesTotalCount by remember(model, sourceFilterId) {
        model.observeLibraryTitleCount(TitleKind.MOVIE, sourceFilterId)
    }.collectAsState(0)
    val seriesTotalCount by remember(model, sourceFilterId) {
        model.observeLibraryTitleCount(TitleKind.SERIES, sourceFilterId)
    }.collectAsState(0)
    val otherTotalCount by remember(model, sourceFilterId) {
        model.observeLibraryOtherCount(sourceFilterId)
    }.collectAsState(0)

    val activeTotalCount = when (activeTab) {
        LibraryTab.MOVIES -> moviesTotalCount
        LibraryTab.SERIES -> seriesTotalCount
        LibraryTab.OTHER -> otherTotalCount
        LibraryTab.SOURCES -> 0
    }

    val filterButtonLabel = sourceFilterId?.let { id ->
        filterOptions.firstOrNull { it.sourceId == id }?.displayName ?: model.sourceDisplayName(id)
    } ?: stringResource(R.string.lib_filter_all_sources)

    val sortButtonLabel = sortOrderLabel(effectiveSortOrder)

    val showTmdbBanner = activeTab != LibraryTab.SOURCES && (
        tmdbStatus is TmdbStatus.Unreachable ||
            tmdbStatus is TmdbStatus.KeyMissing ||
            tmdbStatus is TmdbStatus.KeyRejected
        )

    Box(Modifier.fillMaxSize()) {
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
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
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
                ) {
                    val countText = when (activeTab) {
                        LibraryTab.MOVIES -> stringResource(R.string.lib_count_movies, activeTotalCount)
                        LibraryTab.SERIES -> stringResource(R.string.lib_count_series, activeTotalCount)
                        LibraryTab.OTHER -> stringResource(R.string.lib_count_other, activeTotalCount)
                        LibraryTab.SOURCES -> ""
                    }
                    Text(countText, style = WallType.Caption, color = Wall.Text2)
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
                        totalCount = moviesTotalCount,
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
                        totalCount = seriesTotalCount,
                        scanning = activeScanEntry != null,
                        tmdbClient = tmdbClient,
                        model = model,
                        nav = nav,
                        onClearFilter = { sourceFilterId = null },
                    )
                    LibraryTab.OTHER -> PaginatedOtherVideosTab(
                        sourceFilterId = sourceFilterId,
                        sortOrder = effectiveSortOrder,
                        totalCount = otherTotalCount,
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

        if (showSourceFilterSheet) {
            LibrarySourceFilterSheet(
                options = filterOptions,
                selectedSourceId = sourceFilterId,
                isOtherTab = activeTab == LibraryTab.OTHER,
                totalAllCount = when (activeTab) {
                    LibraryTab.MOVIES -> allMoviesTotalCount
                    LibraryTab.SERIES -> allSeriesTotalCount
                    LibraryTab.OTHER -> allOtherTotalCount
                    LibraryTab.SOURCES -> 0
                },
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
                onDismiss = { activeOtherMenuFile = null },
            )
        }
    }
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
            stringResource(R.string.lib_scanning_progress, sourceName, progress.done, progress.total)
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
    totalCount: Int,
    scanning: Boolean,
    tmdbClient: TmdbClient?,
    model: WallModel,
    nav: WallNav,
    onClearFilter: () -> Unit,
) {
    val pageKey = "lib-grid:${kind.name}:${sourceFilterId.orEmpty()}:${sortOrder.name}"
    val gridState = nav.keep(Page.Tabs(Tab.Library), pageKey) { LazyGridState() }
    var items by remember(kind, sourceFilterId, sortOrder) { mutableStateOf<List<LibraryTitleCardRow>>(emptyList()) }
    var loadedOnce by remember(kind, sourceFilterId, sortOrder) { mutableStateOf(false) }
    var loadingMore by remember(kind, sourceFilterId, sortOrder) { mutableStateOf(false) }
    var hasMore by remember(kind, sourceFilterId, sortOrder) { mutableStateOf(true) }

    // Initial load + live Room refresh (debounced so live scanning refreshes visible pages smoothly)
    LaunchedEffect(kind, sourceFilterId, sortOrder) {
        var firstLoad = true
        model.observeLibraryTitleCount(kind, sourceFilterId).collectLatest {
            if (!firstLoad) delay(150)
            firstLoad = false
            val targetWindow = maxOf(TITLE_PAGE_SIZE, items.size)
            val page = try {
                model.loadLibraryTitlePage(kind, sourceFilterId, sortOrder, limit = targetWindow, offset = 0)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                emptyList()
            }
            val dedup = LibraryGridDeduplicator.deduplicateTitles(page)
            items = dedup
            hasMore = page.size >= targetWindow
            loadedOnce = true
        }
    }

    val currentTotalCount by rememberUpdatedState(totalCount)
    // Incremental SQL pagination as user approaches end of loaded window
    val nearEnd by remember(gridState) {
        derivedStateOf {
            val totalLoaded = gridState.layoutInfo.totalItemsCount
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            totalLoaded > 0 && lastVisible >= totalLoaded - 24
        }
    }
    LaunchedEffect(kind, sourceFilterId, sortOrder) {
        snapshotFlow {
            if (nearEnd && hasMore && !loadingMore && items.isNotEmpty() && items.size < currentTotalCount) {
                items.size
            } else {
                -1
            }
        }.filter { it >= 0 }.collect { offset ->
            loadingMore = true
            try {
                val next = model.loadLibraryTitlePage(kind, sourceFilterId, sortOrder, limit = TITLE_PAGE_SIZE, offset = offset)
                if (next.isEmpty()) {
                    hasMore = false
                } else {
                    items = LibraryGridDeduplicator.deduplicateTitles(items + next)
                    hasMore = next.size >= TITLE_PAGE_SIZE
                }
            } finally {
                loadingMore = false
            }
        }
    }

    LibraryTitlesGridContent(
        items = items,
        loadingInitial = !loadedOnce || (items.isEmpty() && scanning && totalCount > 0),
        filteredBySource = sourceFilterId != null,
        kind = kind,
        tmdbClient = tmdbClient,
        gridState = gridState,
        onOpenTitle = { nav.openLibraryTitle(it) },
        onClearFilter = onClearFilter,
        onAddSource = { nav.openAddSource() },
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
    onOpenTitle: (String) -> Unit,
    onClearFilter: () -> Unit,
    onAddSource: () -> Unit,
) {
    val deduped = remember(items) { LibraryGridDeduplicator.deduplicateTitles(items) }
    when {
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
                modifier = Modifier.fillMaxSize(),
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
                    )
                }
            }
        }
    }
}

@Composable
private fun PaginatedOtherVideosTab(
    sourceFilterId: String?,
    sortOrder: LibrarySortOrder,
    totalCount: Int,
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
    var items by remember(sourceFilterId, sortOrder) { mutableStateOf<List<LibraryFileEntity>>(emptyList()) }
    var loadedOnce by remember(sourceFilterId, sortOrder) { mutableStateOf(false) }
    var loadingMore by remember(sourceFilterId, sortOrder) { mutableStateOf(false) }
    var hasMore by remember(sourceFilterId, sortOrder) { mutableStateOf(true) }

    LaunchedEffect(sourceFilterId, sortOrder) {
        var firstLoad = true
        model.observeLibraryOtherCount(sourceFilterId).collectLatest {
            if (!firstLoad) delay(150)
            firstLoad = false
            val targetWindow = maxOf(OTHER_PAGE_SIZE, items.size)
            val page = try {
                model.loadLibraryOtherPage(sourceFilterId, sortOrder, limit = targetWindow, offset = 0)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                emptyList()
            }
            val dedup = LibraryGridDeduplicator.deduplicateOtherVideos(page)
            items = dedup
            hasMore = page.size >= targetWindow
            loadedOnce = true
        }
    }

    val currentTotalCount by rememberUpdatedState(totalCount)
    val nearEnd by remember(gridState) {
        derivedStateOf {
            val totalLoaded = gridState.layoutInfo.totalItemsCount
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            totalLoaded > 0 && lastVisible >= totalLoaded - 16
        }
    }
    LaunchedEffect(sourceFilterId, sortOrder) {
        snapshotFlow {
            if (nearEnd && hasMore && !loadingMore && items.isNotEmpty() && items.size < currentTotalCount) {
                items.size
            } else {
                -1
            }
        }.filter { it >= 0 }.collect { offset ->
            loadingMore = true
            try {
                val next = model.loadLibraryOtherPage(sourceFilterId, sortOrder, limit = OTHER_PAGE_SIZE, offset = offset)
                if (next.isEmpty()) {
                    hasMore = false
                } else {
                    items = LibraryGridDeduplicator.deduplicateOtherVideos(items + next)
                    hasMore = next.size >= OTHER_PAGE_SIZE
                }
            } finally {
                loadingMore = false
            }
        }
    }

    LibraryOtherVideosGridContent(
        items = items,
        loadingInitial = !loadedOnce || (items.isEmpty() && scanning && totalCount > 0),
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
    onPlay: (LibraryFileEntity, WatchProgress?) -> Unit,
    onOpenMenu: (LibraryFileEntity) -> Unit,
    onClearFilter: () -> Unit,
) {
    val deduped = remember(items) { LibraryGridDeduplicator.deduplicateOtherVideos(items) }
    when {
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
                modifier = Modifier.fillMaxSize(),
                state = gridState,
                contentPadding = PaddingValues(start = Wall.Margin, end = Wall.Margin, top = 8.dp, bottom = 64.dp),
                horizontalArrangement = Arrangement.spacedBy(32.dp),
                verticalArrangement = Arrangement.spacedBy(28.dp),
            ) {
                items(deduped, key = { "${it.sourceId}\u0000${it.itemId}" }) { file ->
                    val progress = progressMap[file.sourceId to file.itemId]
                    OtherVideoCard(
                        file = file,
                        sourceName = sourceNameFor(file.sourceId),
                        progress = progress,
                        tmdbClient = tmdbClient,
                        onPlay = { onPlay(file, progress) },
                        onOpenMenu = { onOpenMenu(file) },
                    )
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
) {
    val cardSource = remember { MutableInteractionSource() }
    val cardHovered by rememberRayHover(cardSource)
    val menuSource = remember { MutableInteractionSource() }
    val menuHovered by rememberRayHover(menuSource)
    val active = cardHovered || menuHovered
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
    foundWebDav: String?,
    selectedId: String,
    onSelectSource: (String) -> Unit,
    model: WallModel,
    nav: WallNav,
) {
    val selected = sources.firstOrNull { it.source.id == selectedId } ?: sources.firstOrNull()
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
                if (sources.none { it.source.kind == SourceKind.WEBDAV }) {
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

        if (selected != null) {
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
                stringResource(R.string.lib_offline_indexed_hint, indexedWorksCount),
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
        onDismiss = onDismiss,
    ) {
        LazyColumn(
            modifier = Modifier.heightIn(max = 420.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item("all") {
                val allSub = if (isOtherTab) {
                    stringResource(R.string.lib_filter_all_other_count, totalAllCount)
                } else {
                    stringResource(R.string.lib_filter_all_count, totalAllCount)
                }
                LibrarySheetCheckRow(
                    label = stringResource(R.string.lib_filter_all_sources),
                    sub = allSub,
                    lead = WallIcons.Grid,
                    selected = selectedSourceId == null,
                    subDanger = false,
                    onClick = { onSelect(null) },
                )
            }
            items(options, key = { it.sourceId }) { opt ->
                val sub = when {
                    opt.unavailable && isOtherTab ->
                        stringResource(R.string.lib_filter_source_offline_other_count, opt.count)
                    opt.unavailable ->
                        stringResource(R.string.lib_filter_source_offline_count, opt.count)
                    isOtherTab ->
                        stringResource(R.string.lib_filter_source_other_count, opt.count)
                    else ->
                        stringResource(R.string.lib_filter_source_count, opt.count)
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
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (opt in options) {
                LibrarySheetCheckRow(
                    label = sortOrderLabel(opt),
                    sub = null,
                    lead = null,
                    selected = opt == selected,
                    subDanger = false,
                    onClick = { onSelect(opt) },
                )
            }
        }
    }
}

@Composable
private fun OtherVideoMenuSheet(
    file: LibraryFileEntity,
    progress: WatchProgress?,
    onPlay: () -> Unit,
    onToggleWatched: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val isWatched = LibraryWatchState.isWatched(progress)
    val isResumable = LibraryWatchState.isResumable(progress)
    LibraryModalSheet(
        title = cleanedOtherTitle(file),
        onDismiss = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LibrarySheetCheckRow(
                label = stringResource(if (isResumable) R.string.lib_other_resume_now else R.string.lib_other_play_now),
                sub = null,
                lead = WallIcons.Play,
                selected = false,
                subDanger = false,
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
        }
    }
}

/** Shared modal container matching Dreama's dark sheet style (`Wall.Sheet`, `Wall.RadiusXl`, >= 24sp). */
@Composable
internal fun LibraryModalSheet(
    title: String,
    subtitle: String? = null,
    width: Dp = 640.dp,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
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
                .width(width)
                .shadow(40.dp, RoundedCornerShape(Wall.RadiusXl))
                .clip(RoundedCornerShape(Wall.RadiusXl))
                .background(Wall.Sheet)
                .clickable(remember { MutableInteractionSource() }, indication = null) {}
                .padding(horizontal = 40.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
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
                WallButton(stringResource(R.string.action_close), onDismiss, kind = ButtonKind.Plain, small = true)
            }
            content()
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
        Modifier
            .fillMaxWidth()
            .heightIn(min = 88.dp)
            .graphicsLayer { alpha = if (enabled) 1f else 0.55f }
            .clip(RoundedCornerShape(Wall.Radius))
            .background(bg)
            .then(if (enabled) Modifier.ray(source, onClick) else Modifier)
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
