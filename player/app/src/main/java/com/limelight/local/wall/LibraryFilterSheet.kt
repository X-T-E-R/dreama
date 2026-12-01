package com.limelight.local.wall

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.limelight.R
import com.limelight.local.library.LibraryFacetCount
import com.limelight.local.library.LibraryFilterCapabilities
import com.limelight.local.library.LibraryFilterSpec
import com.limelight.local.library.LibrarySortField
import com.limelight.local.library.LibrarySpecFilter
import com.limelight.local.library.LibraryTab
import com.limelight.local.library.LibraryWatchFilter
import com.limelight.local.library.LibraryYearBucket

@Composable
internal fun librarySortFieldLabel(field: LibrarySortField): String = when (field) {
    LibrarySortField.RECENT_ADDED -> stringResource(R.string.lib_sort_recent)
    LibrarySortField.RECENT_WATCHED -> stringResource(R.string.lib_sort_recent_watched)
    LibrarySortField.YEAR -> stringResource(R.string.lib_sort_year)
    LibrarySortField.RATING -> stringResource(R.string.lib_sort_rating)
    LibrarySortField.NAME -> stringResource(R.string.lib_sort_name)
    LibrarySortField.RUNTIME -> stringResource(R.string.lib_sort_runtime)
}

@Composable
internal fun libraryWatchFilterLabel(filter: LibraryWatchFilter): String = when (filter) {
    LibraryWatchFilter.ALL -> stringResource(R.string.lib_watch_all)
    LibraryWatchFilter.UNWATCHED -> stringResource(R.string.lib_watch_unwatched)
    LibraryWatchFilter.IN_PROGRESS -> stringResource(R.string.lib_watch_in_progress)
    LibraryWatchFilter.WATCHED -> stringResource(R.string.lib_watch_watched)
    LibraryWatchFilter.FAVORITE -> stringResource(R.string.lib_favorite_only)
}

@Composable
internal fun librarySpecFilterLabel(spec: LibrarySpecFilter): String = when (spec) {
    LibrarySpecFilter.UHD_4K -> stringResource(R.string.lib_spec_4k)
    LibrarySpecFilter.FHD_1080P -> stringResource(R.string.lib_spec_1080p)
    LibrarySpecFilter.HDR_DV -> stringResource(R.string.lib_spec_hdr)
    LibrarySpecFilter.STEREO_3D -> stringResource(R.string.lib_spec_3d)
}

/**
 * Right-aligned control group for merged Library tabs (`MOVIES` / `SERIES` / `OTHER`):
 * inline instant search + bidirectional sort pill + direction toggle + multi-filter sheet trigger.
 */
@Composable
internal fun LibraryControlBar(
    spec: LibraryFilterSpec,
    queryDraft: String,
    onQueryDraftChange: (String) -> Unit,
    onQuerySubmit: (String) -> Unit,
    onOpenSortSheet: () -> Unit,
    onToggleSortDirection: () -> Unit,
    onOpenFilterSheet: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeCount = spec.activeFilterCount
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        InlineCompactSearchBox(
            text = queryDraft,
            placeholder = stringResource(R.string.lib_search_hint),
            onTextChange = onQueryDraftChange,
            onSubmit = onQuerySubmit,
            modifier = Modifier.widthIn(min = 156.dp, max = 180.dp),
        )
        CompactFilterPill(
            text = librarySortFieldLabel(spec.sortField),
            trailing = WallIcons.ChevD,
            selected = spec.sortField != LibrarySortField.RECENT_ADDED,
            onClick = onOpenSortSheet,
        )
        CompactFilterPill(
            text = stringResource(if (spec.sortDescending) R.string.sort_desc else R.string.sort_asc),
            icon = if (spec.sortDescending) WallIcons.ChevD else WallIcons.ChevU,
            selected = spec.sortDescending != spec.sortField.defaultDescending(),
            onClick = onToggleSortDirection,
        )
        CompactFilterPill(
            text = if (activeCount > 0) {
                stringResource(R.string.filter_btn_count, activeCount)
            } else {
                stringResource(R.string.filter_btn)
            },
            icon = WallIcons.Sliders,
            selected = activeCount > 0,
            onClick = onOpenFilterSheet,
        )
    }
}

/**
 * Removable active filter pill strip for merged Library (``). Hidden completely when [spec.isDefault].
 */
@Composable
internal fun LibraryActiveFilterStrip(
    spec: LibraryFilterSpec,
    sourceNameFor: (String) -> String,
    onUpdateSpec: (LibraryFilterSpec) -> Unit,
    onResetAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (spec.isDefault) return

    LazyRow(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = Wall.Margin),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (spec.normalizedQuery.isNotEmpty()) {
            item("q") {
                RemovableCriteriaPill(
                    label = "「${spec.normalizedQuery}」",
                    onRemove = { onUpdateSpec(spec.copy(query = "")) },
                )
            }
        }
        items(spec.normalizedSourceIds.toList(), key = { "src:$it" }) { sid ->
            RemovableCriteriaPill(
                label = sourceNameFor(sid),
                onRemove = { onUpdateSpec(spec.copy(sourceIds = spec.normalizedSourceIds - sid)) },
            )
        }
        items(spec.normalizedGenres.toList(), key = { "genre:$it" }) { genre ->
            RemovableCriteriaPill(
                label = genre,
                onRemove = { onUpdateSpec(spec.copy(genres = spec.normalizedGenres - genre)) },
            )
        }
        if (spec.effectiveWatchState != LibraryWatchFilter.ALL) {
            item("watch") {
                RemovableCriteriaPill(
                    label = libraryWatchFilterLabel(spec.effectiveWatchState),
                    onRemove = { onUpdateSpec(spec.copy(watchFilter = LibraryWatchFilter.ALL)) },
                )
            }
        }
        if (spec.effectiveFavoriteOnly) {
            item("fav") {
                RemovableCriteriaPill(
                    label = stringResource(R.string.lib_favorite_only),
                    onRemove = {
                        onUpdateSpec(
                            spec.copy(
                                favoriteOnly = false,
                                watchFilter = if (spec.watchFilter == LibraryWatchFilter.FAVORITE) {
                                    LibraryWatchFilter.ALL
                                } else {
                                    spec.watchFilter
                                },
                            ),
                        )
                    },
                )
            }
        }
        if (spec.yearMin != null || spec.yearMax != null) {
            item("year") {
                val yLabel = formatYearRangeLabel(spec.yearMin, spec.yearMax)
                RemovableCriteriaPill(
                    label = yLabel,
                    onRemove = { onUpdateSpec(spec.copy(yearMin = null, yearMax = null)) },
                )
            }
        }
        if (spec.minRating != null) {
            item("rating") {
                RemovableCriteriaPill(
                    label = stringResource(R.string.lib_rating_fmt, formatRatingStep(spec.minRating)),
                    onRemove = { onUpdateSpec(spec.copy(minRating = null)) },
                )
            }
        }
        items(spec.specs.toList(), key = { "spec:${it.prefValue}" }) { sp ->
            RemovableCriteriaPill(
                label = librarySpecFilterLabel(sp),
                onRemove = { onUpdateSpec(spec.copy(specs = spec.specs - sp)) },
            )
        }
        if (!spec.normalizedPersonName.isNullOrBlank()) {
            item("person") {
                RemovableCriteriaPill(
                    label = stringResource(R.string.lib_filter_person, spec.normalizedPersonName!!),
                    onRemove = { onUpdateSpec(spec.copy(personName = null)) },
                )
            }
        }
        item("reset") {
            ActionStripPill(
                label = stringResource(R.string.filter_reset_all),
                icon = WallIcons.Restart,
                accent = false,
                onClick = onResetAll,
            )
        }
    }
}

private fun formatYearRangeLabel(minY: Int?, maxY: Int?): String = when {
    minY != null && maxY != null && minY == maxY -> "${minY}年"
    minY != null && maxY != null -> "${minY}–${maxY}"
    minY != null -> "${minY}+"
    maxY != null -> "≤${maxY}"
    else -> ""
}

private fun formatRatingStep(v: Float): String =
    if (v % 1f == 0f) "${v.toInt()}.0" else "%.1f".format(v)

/**
 * Bidirectional 6-field Sort Sheet for Merged Library (``).
 */
@Composable
internal fun LibraryBidirectionalSortSheet(
    supportedFields: List<LibrarySortField>,
    selectedField: LibrarySortField,
    descending: Boolean,
    onSelect: (LibrarySortField, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    LibraryModalSheet(
        title = stringResource(R.string.lib_sort_sheet_title),
        width = 640.dp,
        onDismiss = onDismiss,
    ) { firstItemFocus ->
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SegmentedControl(
                options = listOf(
                    true to stringResource(R.string.sort_desc),
                    false to stringResource(R.string.sort_asc),
                ),
                selected = descending,
                onSelect = { nextDesc -> onSelect(selectedField, nextDesc) },
                modifier = Modifier.fillMaxWidth(),
            )
            LazyColumn(
                modifier = Modifier.heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(supportedFields.size, key = { supportedFields[it].prefValue }) { idx ->
                    val field = supportedFields[idx]
                    LibrarySheetCheckRow(
                        label = librarySortFieldLabel(field),
                        sub = null,
                        lead = null,
                        selected = field == selectedField,
                        subDanger = false,
                        modifier = if (idx == 0) Modifier.focusRequester(firstItemFocus) else Modifier,
                        onClick = {
                            val nextDir = if (field == selectedField) descending else field.defaultDescending()
                            onSelect(field, nextDir)
                        },
                    )
                }
            }
        }
    }
}

private enum class LibraryFilterDimension {
    SOURCES, GENRES, WATCH, YEAR, RATING, SPEC
}

/**
 * 960dp wide VR Multi-Dimensional Filter Drawer for Merged Library (``).
 * Respects [LibraryFilterCapabilities.forTab] so `LibraryTab.OTHER` hides genres, min rating,
 * and favorites cleanly.
 */
@Composable
internal fun LibraryMultiFilterSheet(
    activeTab: LibraryTab,
    initialSpec: LibraryFilterSpec,
    sourceOptions: List<SourceFilterOption>,
    availableGenres: List<LibraryFacetCount>,
    availableYearBuckets: List<LibraryYearBucket>,
    previewCount: Int?,
    onDraftChanged: (LibraryFilterSpec) -> Unit,
    onApply: (LibraryFilterSpec) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val caps = remember(activeTab) { LibraryFilterCapabilities.forTab(activeTab) }
    val dimensions = remember(caps) {
        buildList {
            add(LibraryFilterDimension.SOURCES)
            if (caps.supportsGenres) add(LibraryFilterDimension.GENRES)
            add(LibraryFilterDimension.WATCH)
            add(LibraryFilterDimension.YEAR)
            if (caps.supportsMinRating) add(LibraryFilterDimension.RATING)
            add(LibraryFilterDimension.SPEC)
        }
    }
    var draft by remember(activeTab, initialSpec) { mutableStateOf(initialSpec) }
    var activeDim by remember(dimensions) { mutableStateOf(dimensions.first()) }

    fun updateDraft(next: LibraryFilterSpec) {
        draft = next
        onDraftChanged(next)
    }

    val firstFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }
    var hasSheetFocus by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        runCatching { firstFocus.requestFocus() }
        if (!hasSheetFocus) runCatching { closeFocus.requestFocus() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Wall.Scrim)
            .pointerInput(onDismiss) { detectTapGestures { onDismiss() } },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(960.dp)
                .heightIn(max = 720.dp)
                .shadow(40.dp, RoundedCornerShape(Wall.RadiusXl))
                .clip(RoundedCornerShape(Wall.RadiusXl))
                .background(Wall.Sheet)
                .pointerInput(Unit) { detectTapGestures {} }
                .onFocusChanged { hasSheetFocus = it.hasFocus }
                .focusProperties { onExit = { cancelFocusChange() } }
                .focusRestorer(firstFocus)
                .focusGroup()
                .padding(horizontal = 36.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.filter_sheet_title),
                    style = WallType.Head,
                    modifier = Modifier.weight(1f),
                )
                RoundButton(
                    icon = WallIcons.Close,
                    onClick = onDismiss,
                    modifier = Modifier.focusRequester(closeFocus),
                    filled = true,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                LazyColumn(
                    modifier = Modifier
                        .width(232.dp)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(dimensions.size, key = { dimensions[it].name }) { idx ->
                        val dim = dimensions[idx]
                        val label = when (dim) {
                            LibraryFilterDimension.SOURCES -> stringResource(R.string.lib_filter_sources)
                            LibraryFilterDimension.GENRES -> stringResource(R.string.lib_filter_genres)
                            LibraryFilterDimension.WATCH -> stringResource(R.string.lib_filter_watch)
                            LibraryFilterDimension.YEAR -> stringResource(R.string.lib_filter_year)
                            LibraryFilterDimension.RATING -> stringResource(R.string.lib_filter_rating)
                            LibraryFilterDimension.SPEC -> stringResource(R.string.lib_filter_spec)
                        }
                        val badge = when (dim) {
                            LibraryFilterDimension.SOURCES -> draft.normalizedSourceIds.size
                            LibraryFilterDimension.GENRES -> draft.normalizedGenres.size
                            LibraryFilterDimension.WATCH ->
                                (if (draft.effectiveWatchState != LibraryWatchFilter.ALL) 1 else 0) +
                                    (if (draft.effectiveFavoriteOnly) 1 else 0)
                            LibraryFilterDimension.YEAR -> if (draft.yearMin != null || draft.yearMax != null) 1 else 0
                            LibraryFilterDimension.RATING -> if (draft.minRating != null) 1 else 0
                            LibraryFilterDimension.SPEC -> draft.specs.size
                        }
                        FilterRailItem(
                            label = label,
                            badgeCount = badge,
                            selected = activeDim == dim,
                            modifier = if (idx == 0) Modifier.focusRequester(firstFocus) else Modifier,
                            onClick = { activeDim = dim },
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(Color.White.copy(alpha = 0.08f)),
                )

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                ) {
                    when (activeDim) {
                        LibraryFilterDimension.SOURCES -> {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                item("src-all") {
                                    LibrarySheetCheckRow(
                                        label = stringResource(R.string.lib_filter_all_sources),
                                        sub = null,
                                        lead = null,
                                        selected = draft.normalizedSourceIds.isEmpty(),
                                        subDanger = false,
                                        onClick = { updateDraft(draft.copy(sourceIds = emptySet())) },
                                    )
                                }
                                items(sourceOptions, key = { it.sourceId }) { opt ->
                                    val isSel = opt.sourceId in draft.normalizedSourceIds
                                    LibrarySheetCheckRow(
                                        label = opt.displayName,
                                        sub = formatLibraryCount(opt.count),
                                        lead = opt.icon,
                                        selected = isSel,
                                        subDanger = opt.unavailable,
                                        onClick = {
                                            val next = if (isSel) draft.normalizedSourceIds - opt.sourceId
                                            else draft.normalizedSourceIds + opt.sourceId
                                            updateDraft(draft.copy(sourceIds = next))
                                        },
                                    )
                                }
                            }
                        }

                        LibraryFilterDimension.GENRES -> {
                            if (availableGenres.isEmpty()) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Text(stringResource(R.string.lib_genres_empty), style = WallType.Body, color = Wall.Text2)
                                }
                            } else {
                                LazyVerticalGrid(
                                    columns = GridCells.Fixed(3),
                                    modifier = Modifier.fillMaxSize(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    items(availableGenres, key = { it.value }) { facet ->
                                        val isSel = facet.value in draft.normalizedGenres
                                        FilterChoiceChip(
                                            label = facet.value,
                                            count = facet.itemCount,
                                            selected = isSel,
                                            onClick = {
                                                val next = if (isSel) draft.normalizedGenres - facet.value
                                                else draft.normalizedGenres + facet.value
                                                updateDraft(draft.copy(genres = next))
                                            },
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }
                        }

                        LibraryFilterDimension.WATCH -> {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(18.dp),
                            ) {
                                val states = listOf(
                                    LibraryWatchFilter.ALL,
                                    LibraryWatchFilter.UNWATCHED,
                                    LibraryWatchFilter.IN_PROGRESS,
                                    LibraryWatchFilter.WATCHED,
                                )
                                LazyVerticalGrid(
                                    columns = GridCells.Fixed(2),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    items(states, key = { it.prefValue }) { st ->
                                        FilterChoiceChip(
                                            label = libraryWatchFilterLabel(st),
                                            selected = draft.effectiveWatchState == st,
                                            onClick = { updateDraft(draft.copy(watchFilter = st)) },
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                                if (caps.supportsFavorite) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(Wall.Radius))
                                            .background(Wall.Surface)
                                            .padding(horizontal = 22.dp, vertical = 18.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                text = stringResource(R.string.lib_favorite_only),
                                                style = WallType.Label,
                                                color = Wall.Text,
                                            )
                                            Text(
                                                text = stringResource(R.string.lib_favorite_only_hint),
                                                style = WallType.Caption.copy(fontSize = 20.sp, lineHeight = 24.sp),
                                                color = Wall.Text2,
                                            )
                                        }
                                        WallSwitch(
                                            checked = draft.effectiveFavoriteOnly,
                                            onToggle = { on ->
                                                updateDraft(
                                                    draft.copy(
                                                        favoriteOnly = on,
                                                        watchFilter = if (!on && draft.watchFilter == LibraryWatchFilter.FAVORITE) {
                                                            LibraryWatchFilter.ALL
                                                        } else {
                                                            draft.watchFilter
                                                        },
                                                    ),
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        LibraryFilterDimension.YEAR -> {
                            if (availableYearBuckets.isEmpty()) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Text(stringResource(R.string.lib_years_empty), style = WallType.Body, color = Wall.Text2)
                                }
                            } else {
                                LazyVerticalGrid(
                                    columns = GridCells.Fixed(2),
                                    modifier = Modifier.fillMaxSize(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    item("year-all") {
                                        FilterChoiceChip(
                                            label = stringResource(R.string.filter_all),
                                            selected = draft.yearMin == null && draft.yearMax == null,
                                            onClick = { updateDraft(draft.copy(yearMin = null, yearMax = null)) },
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                    items(availableYearBuckets, key = { it.id }) { bucket ->
                                        val isSel = draft.yearMin == bucket.yearMin && draft.yearMax == bucket.yearMax
                                        FilterChoiceChip(
                                            label = bucket.label,
                                            count = bucket.itemCount,
                                            selected = isSel,
                                            onClick = {
                                                updateDraft(draft.copy(yearMin = bucket.yearMin, yearMax = bucket.yearMax))
                                            },
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }
                        }

                        LibraryFilterDimension.RATING -> {
                            val steps = listOf<Float?>(null, 7.0f, 8.0f, 8.5f)
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(2),
                                modifier = Modifier.fillMaxSize(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                items(steps, key = { it?.toString() ?: "any" }) { step ->
                                    FilterChoiceChip(
                                        label = if (step == null) {
                                            stringResource(R.string.lib_rating_any)
                                        } else {
                                            stringResource(R.string.lib_rating_fmt, formatRatingStep(step))
                                        },
                                        selected = draft.minRating == step,
                                        onClick = { updateDraft(draft.copy(minRating = step)) },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }

                        LibraryFilterDimension.SPEC -> {
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(2),
                                modifier = Modifier.fillMaxSize(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                items(LibrarySpecFilter.entries, key = { it.prefValue }) { sp ->
                                    val isSel = sp in draft.specs
                                    FilterChoiceChip(
                                        label = librarySpecFilterLabel(sp),
                                        selected = isSel,
                                        onClick = {
                                            val next = if (isSel) draft.specs - sp else draft.specs + sp
                                            updateDraft(draft.copy(specs = next))
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Bottom action bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = if (draft.activeFilterCount > 0) {
                        stringResource(R.string.filter_selected_count, draft.activeFilterCount)
                    } else {
                        stringResource(R.string.filter_none_selected)
                    },
                    style = WallType.Caption,
                    color = if (draft.activeFilterCount > 0) Wall.Accent else Wall.Text2,
                )
                Spacer(Modifier.weight(1f))
                if (draft.activeFilterCount > 0) {
                    WallButton(
                        text = stringResource(R.string.filter_reset_all),
                        onClick = {
                            updateDraft(
                                LibraryFilterSpec(
                                    query = draft.query,
                                    sortField = draft.sortField,
                                    sortDescending = draft.sortDescending,
                                ),
                            )
                        },
                        kind = ButtonKind.Ghost,
                        small = true,
                    )
                }
                val applyText = previewCount?.let { c ->
                    stringResource(R.string.filter_apply_count, formatLibraryCount(c))
                } ?: stringResource(R.string.filter_apply)
                WallButton(
                    text = applyText,
                    onClick = {
                        onApply(draft)
                        onDismiss()
                    },
                    kind = ButtonKind.Primary,
                    small = true,
                )
            }
        }
    }
}
