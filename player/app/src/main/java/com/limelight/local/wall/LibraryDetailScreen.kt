package com.limelight.local.wall

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.limelight.R
import com.limelight.headset.Headsets
import com.limelight.local.PaletteStore
import com.limelight.local.StereoSourceFormat
import com.limelight.local.VideoPaletteOverrides
import com.limelight.local.library.LibraryConfidence
import com.limelight.local.library.LibraryFileEntity
import com.limelight.local.library.LibraryFilterSpec
import com.limelight.local.library.LibraryFormatting
import com.limelight.local.library.LibraryRating
import com.limelight.local.library.LibrarySeriesResolver
import com.limelight.local.library.LibraryTab
import com.limelight.local.library.LibraryVersionSelector
import com.limelight.local.library.LibraryWatchState
import com.limelight.local.library.MatchSource
import com.limelight.local.library.MetaArtKind
import com.limelight.local.library.MetadataPluginProvider
import com.limelight.local.library.ResolvedEpisode
import com.limelight.local.library.ResolvedSeason
import com.limelight.local.library.ResolvedSeriesState
import com.limelight.local.library.SeriesSourceSummary
import com.limelight.local.library.SeriesTargetAction
import com.limelight.local.library.TitleEntity
import com.limelight.local.library.TitleKind
import com.limelight.local.library.TitlePersonEntity
import com.limelight.local.library.TmdbClient
import com.limelight.local.library.UpNextResolver
import com.limelight.local.media.ContainerSupport
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.UnsupportedFormatException
import com.limelight.local.media.WatchProgress
import com.limelight.local.media.WebDavSource
import com.limelight.local.smb.SmbStore
import com.limelight.local.stream.DepthStrength
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Inline playback error shown directly beneath the primary action button (`09-infuse-home.md` §3.3). */
internal data class LibraryPlayError(
    val failedFile: LibraryFileEntity,
    val failedSourceName: String,
    val fallbackFile: LibraryFileEntity?,
    val fallbackSourceName: String?,
    val resumeMs: Long,
    /** Set when the file's container cannot be played: said instead, and not retried. */
    val unsupportedMessage: String? = null,
)

/**
 * Merged-library Movie & Series Detail screens (`movie.html`, `series.html`, `09-infuse-home.md` P4).
 *
 * Reads ONLY from Room Flows (`WallModel.observeLibraryTitleBundle`) so the page opens instantly
 * without issuing live network/source calls, even when remote sources are offline.
 */
@Composable
fun LibraryDetailScreen(model: WallModel, nav: WallNav, page: Page.LibraryTitle) {
    val bundle by remember(model, page.titleKey) {
        model.observeLibraryTitleBundle(page.titleKey)
    }.collectAsState(initial = null)
    val sources by model.sources.collectAsState()
    val librarySourcesMeta by model.librarySourcesMeta.collectAsState()
    val tmdbClient by model.tmdbClient.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val sourceOrder = remember(sources) { sources.map { it.source.id } }
    // derivedStateOf tracks live SnapshotStateMap transitions (e.g. Ready -> Failed on model.shelves)
    val unavailableSourceIds by remember(sources, librarySourcesMeta, bundle?.files) {
        derivedStateOf {
            val allIds = LinkedHashSet<String>()
            sources.forEach { allIds.add(it.source.id) }
            bundle?.files?.forEach { allIds.add(it.sourceId) }
            allIds.filter { model.isSourceUnavailable(it) }.toSet()
        }
    }

    val currentBundle = bundle
    var modalSheetOpen by remember(page.titleKey) { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        when {
            currentBundle == null -> {
                LibraryDetailLoadingSkeleton()
            }
            currentBundle.title == null || currentBundle.files.isEmpty() -> {
                Column(
                    modifier = Modifier.offset(64.dp, 148.dp).width(680.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    Notice(stringResource(R.string.lib_detail_not_found))
                    WallButton(stringResource(R.string.action_back), { nav.back() }, kind = ButtonKind.Plain, small = true)
                }
            }
            currentBundle.title.kind == TitleKind.SERIES.name -> {
                LibrarySeriesDetailHost(
                    bundle = currentBundle,
                    title = currentBundle.title,
                    sourceOrder = sourceOrder,
                    unavailableSourceIds = unavailableSourceIds,
                    sourceNameFor = { model.sourceDisplayName(it) },
                    tmdbClient = tmdbClient,
                    model = model,
                    nav = nav,
                    onModalOpenChanged = { modalSheetOpen = it },
                )
            }
            else -> {
                LibraryMovieDetailHost(
                    bundle = currentBundle,
                    title = currentBundle.title,
                    sourceOrder = sourceOrder,
                    unavailableSourceIds = unavailableSourceIds,
                    sourceNameFor = { model.sourceDisplayName(it) },
                    tmdbClient = tmdbClient,
                    context = context,
                    model = model,
                    nav = nav,
                    onSaveFavorite = { fav -> scope.launch { model.setTitleFavorite(page.titleKey, fav) } },
                    onModalOpenChanged = { modalSheetOpen = it },
                )
            }
        }

        Box(
            Modifier
                .offset(64.dp, 32.dp)
                .focusProperties {
                    canFocus = !modalSheetOpen
                    if (modalSheetOpen) {
                        onEnter = { cancelFocusChange() }
                    }
                }
                .focusGroup(),
        ) {
            RoundButton(WallIcons.ChevL, { nav.back() }, filled = true)
        }
    }
}

/** Skeleton matching `movie.html#loading` while initial Room bundle emission completes. */
@Composable
internal fun LibraryDetailLoadingSkeleton() {
    Box(Modifier.fillMaxSize().background(Wall.Bg)) {
        Column(
            modifier = Modifier.offset(64.dp, 140.dp).width(680.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Skeleton(Modifier.width(360.dp).height(64.dp), Wall.Radius)
            Skeleton(Modifier.width(460.dp).height(28.dp), 10.dp)
            Skeleton(Modifier.width(620.dp).height(34.dp), 10.dp)
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Skeleton(Modifier.width(200.dp).height(64.dp), Wall.Radius)
                Skeleton(Modifier.width(160.dp).height(64.dp), Wall.Radius)
                Skeleton(Modifier.size(64.dp), 32.dp)
            }
        }
        Row(
            modifier = Modifier.offset(64.dp, 584.dp).width(1152.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            repeat(4) {
                Skeleton(Modifier.weight(1f).height(96.dp), Wall.Radius)
            }
        }
    }
}

@Composable
private fun LibraryMovieDetailHost(
    bundle: LibraryTitleBundle,
    title: TitleEntity,
    sourceOrder: List<String>,
    unavailableSourceIds: Set<String>,
    sourceNameFor: (String) -> String,
    tmdbClient: TmdbClient?,
    context: android.content.Context,
    model: WallModel,
    nav: WallNav,
    onSaveFavorite: (Boolean) -> Unit,
    onModalOpenChanged: (Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val progressByFile = remember(bundle.progressList) {
        bundle.progressList.associateBy { it.sourceId to it.itemId }
    }
    val sortedVersions = remember(bundle.files, sourceOrder, unavailableSourceIds) {
        LibraryVersionSelector.sortVersions(bundle.files, sourceOrder, unavailableSourceIds)
    }
    val selectedFile = remember(sortedVersions, bundle.prefs, progressByFile, sourceOrder, unavailableSourceIds) {
        LibraryVersionSelector.pickDefaultVersion(
            files = sortedVersions,
            prefs = bundle.prefs,
            progressByFile = progressByFile,
            sourceOrder = sourceOrder,
            unavailableSourceIds = unavailableSourceIds,
        ) ?: sortedVersions.first()
    }
    val selectedProgress = progressByFile[selectedFile.sourceId to selectedFile.itemId]

    // When the user switches versions inside `MovieVersionsSheet` and durations match within 2%,
    // carry over the resume position until playback updates Room or the user switches again.
    var carriedResume by remember(title.titleKey) { mutableStateOf<Pair<Pair<String, String>, Long>?>(null) }
    val activeCarriedMs = carriedResume?.takeIf { it.first == (selectedFile.sourceId to selectedFile.itemId) }?.second
    val effectiveResumeMs = activeCarriedMs
        ?: if (LibraryWatchState.isResumable(selectedProgress)) selectedProgress!!.positionMs else 0L

    var startingPlay by remember(title.titleKey) { mutableStateOf(false) }
    var playError by remember(title.titleKey) { mutableStateOf<LibraryPlayError?>(null) }
    var actionNotice by remember(title.titleKey) { mutableStateOf<String?>(null) }
    var showVersionsSheet by remember { mutableStateOf(false) }
    var show3dSheet by remember { mutableStateOf(false) }
    var showMoreSheet by remember { mutableStateOf(false) }
    var showFixMatchSheet by remember(title.titleKey) { mutableStateOf(false) }
    val hasOpenSheet = showVersionsSheet || show3dSheet || showMoreSheet || showFixMatchSheet
    LaunchedEffect(hasOpenSheet) { onModalOpenChanged(hasOpenSheet) }

    val videoKey = remember(selectedFile.sourceId, selectedFile.itemId) {
        PaletteStore.videoKey(selectedFile.sourceId, selectedFile.itemId, null)
    }
    var videoOverrides by remember(videoKey) { mutableStateOf(VideoPaletteOverrides()) }
    var globalDefaultStrength by remember { mutableStateOf(DepthStrength.STANDARD) }
    LaunchedEffect(videoKey) {
        val (loadedOverrides, globalStrength) = withContext(Dispatchers.IO) {
            val ov = PaletteStore.readVideoOverrides(PaletteStore.defaultVideoStore(context), videoKey)
            val gl = PaletteStore.readGlobal(PaletteStore.defaultGlobalStore(context), Headsets.profile())
            ov to gl.defaultStrength
        }
        videoOverrides = loadedOverrides
        globalDefaultStrength = globalStrength
    }

    fun launchFile(file: LibraryFileEntity, startMs: Long, forceProbe: Boolean = false) {
        if (startingPlay) return
        startingPlay = true
        playError = null
        actionNotice = null
        nav.playLibraryFile(
            sourceId = file.sourceId,
            itemId = file.itemId,
            fallbackTitle = title.title,
            startMs = startMs,
            parentId = null,
            forceProbe = forceProbe,
            onError = { e ->
                // A format the player cannot open says so; another version on the same
                // source is then as good a fallback as one elsewhere
                val unsupported = (e as? UnsupportedFormatException)?.message
                val fallback = LibraryVersionSelector.pickFallbackVersion(
                    current = file,
                    files = sortedVersions,
                    sourceOrder = sourceOrder,
                    unavailableSourceIds = if (unsupported != null) unavailableSourceIds
                    else unavailableSourceIds + file.sourceId,
                )
                playError = LibraryPlayError(
                    failedFile = file,
                    failedSourceName = sourceNameFor(file.sourceId),
                    fallbackFile = fallback,
                    fallbackSourceName = fallback?.let { sourceNameFor(it.sourceId) },
                    resumeMs = startMs,
                    unsupportedMessage = unsupported,
                )
            },
            onComplete = { startingPlay = false },
        )
    }

    LibraryModalFocusHost(
        hasOpenSheet = hasOpenSheet,
        modifier = Modifier.fillMaxSize(),
        content = {
            LibraryMovieDetailBody(
            title = title,
            files = sortedVersions,
            selectedFile = selectedFile,
            selectedProgress = selectedProgress,
            effectiveResumeMs = effectiveResumeMs,
            people = bundle.people,
            isFavorited = bundle.prefs?.favoriteAt != null,
            startingPlay = startingPlay,
            playError = playError,
            actionNotice = actionNotice,
            videoOverrides = videoOverrides,
            globalDefaultStrength = globalDefaultStrength,
            sourceNameFor = sourceNameFor,
            tmdbClient = tmdbClient,
            onPlayPrimary = { launchFile(selectedFile, effectiveResumeMs) },
            onPlayRestart = {
                carriedResume = null
                launchFile(selectedFile, 0L)
            },
            onToggleFavorite = {
                val next = bundle.prefs?.favoriteAt == null
                onSaveFavorite(next)
                actionNotice = context.getString(if (next) R.string.lib_detail_fav_added else R.string.lib_detail_fav_removed)
            },
            onOpenMore = { showMoreSheet = true },
            onOpenFixMatch = { showFixMatchSheet = true },
            onOpen3d = { show3dSheet = true },
            onOpenVersions = { if (sortedVersions.size > 1) showVersionsSheet = true },
            onRetryPlayError = { err -> launchFile(err.failedFile, err.resumeMs, forceProbe = true) },
            onSwitchFallbackVersion = { err ->
                val alt = err.fallbackFile ?: return@LibraryMovieDetailBody
                val altProg = progressByFile[alt.sourceId to alt.itemId]
                val switchPos = LibraryVersionSelector.computeSwitchResumePositionMs(
                    fromFile = err.failedFile,
                    fromProgress = progressByFile[err.failedFile.sourceId to err.failedFile.itemId],
                    toFile = alt,
                    toProgress = altProg,
                )
                scope.launch {
                    model.setPreferredMovieFile(title.titleKey, alt.sourceId, alt.itemId)
                }
                carriedResume = if (switchPos > 0L) (alt.sourceId to alt.itemId) to switchPos else null
                launchFile(alt, switchPos)
            },
            onGenreClick = { genre ->
                nav.openLibraryWithFilter(LibraryTab.MOVIES, LibraryFilterSpec(genres = setOf(genre)))
            },
            onPersonClick = { personName ->
                nav.openLibraryWithFilter(LibraryTab.MOVIES, LibraryFilterSpec(personName = personName))
            },
        )
        },
        modal = {
            if (showVersionsSheet) {
                MovieVersionsSheet(
                    movieTitle = title.title,
                    versions = sortedVersions,
                    currentFile = selectedFile,
                    progressByFile = progressByFile,
                    unavailableSourceIds = unavailableSourceIds,
                    sourceNameFor = sourceNameFor,
                    onSelect = { chosen ->
                        val chosenProg = progressByFile[chosen.sourceId to chosen.itemId]
                        val switchPos = LibraryVersionSelector.computeSwitchResumePositionMs(
                            fromFile = selectedFile,
                            fromProgress = selectedProgress,
                            toFile = chosen,
                            toProgress = chosenProg,
                        )
                        carriedResume = if (switchPos > 0L && switchPos != (chosenProg?.positionMs ?: 0L)) {
                            (chosen.sourceId to chosen.itemId) to switchPos
                        } else {
                            null
                        }
                        playError = null
                        showVersionsSheet = false
                        scope.launch {
                            model.setPreferredMovieFile(title.titleKey, chosen.sourceId, chosen.itemId)
                        }
                    },
                    onDismiss = { showVersionsSheet = false },
                )
            }

            if (show3dSheet) {
                PerVideo3dSheet(
                    movieTitle = title.title,
                    overrides = videoOverrides,
                    globalDefaultStrength = globalDefaultStrength,
                    onSave = { updated ->
                        videoOverrides = updated
                        scope.launch(Dispatchers.IO) {
                            PaletteStore.saveVideoOverrides(PaletteStore.defaultVideoStore(context), videoKey, updated)
                        }
                    },
                    onDismiss = { show3dSheet = false },
                )
            }

            if (showMoreSheet) {
                val isWatched = LibraryWatchState.isWatched(selectedProgress)
                val canDismissUpNext = UpNextResolver.isTitleEligibleForUpNext(
                    titleKey = title.titleKey,
                    title = title,
                    files = sortedVersions,
                    episodesMeta = bundle.episodes,
                    prefs = bundle.prefs,
                    progressList = bundle.progressList,
                    sourceOrder = sourceOrder,
                    unavailableSourceIds = unavailableSourceIds,
                    nowMs = System.currentTimeMillis(),
                )
                TitleMoreSheet(
                    isWatched = isWatched,
                    canDismissUpNext = canDismissUpNext,
                    onToggleWatched = { markWatched ->
                        showMoreSheet = false
                        carriedResume = null
                        scope.launch {
                            if (markWatched) {
                                model.markLibraryFileWatched(selectedFile, title.title, title.runtimeMin)
                                actionNotice = context.getString(R.string.detail_played_marked)
                            } else {
                                model.markLibraryFileUnwatched(selectedFile.sourceId, selectedFile.itemId)
                                actionNotice = context.getString(R.string.detail_played_unmarked)
                            }
                        }
                    },
                    onDismissUpNext = {
                        showMoreSheet = false
                        carriedResume = null
                        scope.launch {
                            model.dismissTitleFromUpNext(title.titleKey)
                            actionNotice = context.getString(R.string.lib_detail_removed_upnext)
                        }
                    },
                    onFixMatch = {
                        showMoreSheet = false
                        showFixMatchSheet = true
                    },
                    onDismiss = { showMoreSheet = false },
                )
            }

            if (showFixMatchSheet) {
                FixMatchSheetHost(
                    model = model,
                    targetFile = selectedFile,
                    currentTitle = title,
                    initialMode = FixMatchInitialMode.SEARCH,
                    onOpenTmdbSettings = {
                        showFixMatchSheet = false
                        nav.openSettingsMetadata()
                    },
                    onApplied = { applied ->
                        showFixMatchSheet = false
                        val msg = formatFixMatchDoneMessage(context, applied)
                        when {
                            applied.undoToken.isMarkedOther -> {
                                val backedOut = bundle.files.size <= applied.affectedCount
                                if (backedOut) nav.back()
                                nav.showFixMatchUndoToast(
                                    message = msg,
                                    undoToken = applied.undoToken,
                                    backedOutFromDetail = backedOut,
                                )
                            }
                            applied.newTitleKey != null && applied.newTitleKey != title.titleKey -> {
                                nav.replaceTopLibraryTitle(applied.newTitleKey)
                                nav.showFixMatchUndoToast(
                                    message = msg,
                                    undoToken = applied.undoToken,
                                    switchedToTitleKey = applied.newTitleKey,
                                )
                            }
                            else -> {
                                nav.showFixMatchUndoToast(
                                    message = msg,
                                    undoToken = applied.undoToken,
                                )
                            }
                        }
                    },
                    onDismiss = { showFixMatchSheet = false },
                )
            }
        },
    )
}

@Composable
internal fun LibraryMovieDetailBody(
    title: TitleEntity,
    files: List<LibraryFileEntity>,
    selectedFile: LibraryFileEntity,
    selectedProgress: WatchProgress?,
    effectiveResumeMs: Long,
    people: List<TitlePersonEntity>,
    isFavorited: Boolean,
    startingPlay: Boolean,
    playError: LibraryPlayError?,
    actionNotice: String?,
    videoOverrides: VideoPaletteOverrides,
    globalDefaultStrength: DepthStrength = DepthStrength.STANDARD,
    sourceNameFor: (String) -> String,
    tmdbClient: TmdbClient?,
    onPlayPrimary: () -> Unit,
    onPlayRestart: () -> Unit,
    onToggleFavorite: () -> Unit,
    onOpenMore: () -> Unit,
    onOpenFixMatch: () -> Unit = {},
    onOpen3d: () -> Unit,
    onOpenVersions: () -> Unit,
    onRetryPlayError: (LibraryPlayError) -> Unit,
    onSwitchFallbackVersion: (LibraryPlayError) -> Unit,
    onGenreClick: ((String) -> Unit)? = null,
    onPersonClick: ((String) -> Unit)? = null,
) {
    val genres = remember(title.genres) { LibraryFormatting.parseGenres(title.genres) }
    val displayRating = remember(title) { LibraryRating.displayRating(title) }
    val lowConfidence = remember(files) { LibraryConfidence.anyLowConfidence(files) }
    val durationMs = selectedFile.durationMs?.takeIf { it > 0L }
        ?: title.runtimeMin?.takeIf { it > 0 }?.let { it * 60_000L }
    val durationText = durationMs?.let { formatDuration(it) }
    val ratingText = displayRating?.let { formatLibraryRating(it, title.provider) }
    val metaLine = listOfNotNull(
        title.year?.toString(),
        genres.take(2).takeIf { it.isNotEmpty() }?.joinToString(" / "),
        durationText,
        ratingText,
    ).joinToString(" · ")
    val isResumable = effectiveResumeMs > 0L
    val selectedSourceName = sourceNameFor(selectedFile.sourceId)
    val selectedTech = formatFileTechCompact(selectedFile)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 72.dp),
    ) {
        // First screen viewport: full-bleed backdrop + title/CTAs + clean 3-block setting row (fixes & )
        item("movie-hero") {
            Box(Modifier.fillMaxWidth().heightIn(min = 660.dp)) {
                MetaArtBox(
                    locator = title.backdropUrl ?: title.posterUrl,
                    kind = MetaArtKind.BACKDROP,
                    title = title.title,
                    year = title.year,
                    seedKey = title.titleKey,
                    tmdbClient = tmdbClient,
                    isLandscape = true,
                    showGeneratedText = false,
                    modifier = Modifier.matchParentSize(),
                ) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(
                                Brush.horizontalGradient(
                                    0f to Wall.Bg.copy(alpha = 0.90f),
                                    0.38f to Wall.Bg.copy(alpha = 0.64f),
                                    0.72f to Color.Transparent,
                                ),
                            ),
                    )
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .fillMaxHeight(0.48f)
                            .background(Brush.verticalGradient(listOf(Color.Transparent, Wall.Bg))),
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = Wall.Margin, end = Wall.Margin, top = 128.dp, bottom = 28.dp),
                ) {
                    Column(Modifier.width(780.dp)) {
                        Text(
                            text = title.title,
                            style = WallType.Display,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (metaLine.isNotEmpty()) {
                            Text(
                                text = metaLine,
                                style = WallType.Caption,
                                color = Wall.Text2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 12.dp),
                            )
                        }
                        title.overview?.takeIf { it.isNotBlank() }?.let { overview ->
                            Text(
                                text = overview,
                                style = WallType.Body,
                                color = Color(0xFFC4C6CB),
                                maxLines = if (playError != null || lowConfidence) 1 else 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 14.dp),
                            )
                        }

                        Row(
                            modifier = Modifier.padding(top = 28.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val primaryLabel = when {
                                startingPlay -> stringResource(R.string.detail_preparing)
                                isResumable -> stringResource(R.string.home_action_resume)
                                else -> stringResource(R.string.home_action_play)
                            }
                            WallButton(
                                text = primaryLabel,
                                onClick = onPlayPrimary,
                                icon = WallIcons.Play,
                                kind = ButtonKind.Primary,
                                enabled = !startingPlay,
                            )
                            if (isResumable) {
                                WallButton(
                                    text = stringResource(R.string.detail_restart),
                                    onClick = onPlayRestart,
                                    icon = WallIcons.Restart,
                                    kind = ButtonKind.Plain,
                                    enabled = !startingPlay,
                                )
                            }
                            LibraryFavoriteButton(
                                favorited = isFavorited,
                                onClick = onToggleFavorite,
                            )
                            RoundButton(
                                icon = WallIcons.More,
                                onClick = onOpenMore,
                                filled = true,
                            )
                        }

                        val progressDurMs = selectedProgress?.durationMs?.takeIf { it > 0L } ?: durationMs
                        if (isResumable && progressDurMs != null && progressDurMs > 0L) {
                            val remainingMs = (progressDurMs - effectiveResumeMs).coerceAtLeast(0L)
                            Row(
                                modifier = Modifier.padding(top = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                val frac = (effectiveResumeMs.toFloat() / progressDurMs.toFloat()).coerceIn(0.02f, 1f)
                                Box(
                                    Modifier
                                        .width(200.dp)
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(Wall.Fill),
                                ) {
                                    Box(
                                        Modifier
                                            .fillMaxHeight()
                                            .fillMaxWidth(frac)
                                            .clip(RoundedCornerShape(3.dp))
                                            .background(Wall.Accent),
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.lib_detail_remaining_min, minutesLeft(remainingMs)),
                                    style = WallType.Caption,
                                    color = Wall.Text2,
                                )
                            }
                        }

                        when {
                            playError != null -> {
                                PlayErrorInlineBar(
                                    error = playError,
                                    isSeries = false,
                                    onRetry = { onRetryPlayError(playError) },
                                    onSwitch = { onSwitchFallbackVersion(playError) },
                                    modifier = Modifier.padding(top = 16.dp),
                                )
                            }
                            lowConfidence -> {
                                Row(
                                    modifier = Modifier.padding(top = 16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    Notice(
                                        text = stringResource(R.string.lib_detail_low_confidence),
                                        icon = WallIcons.Alert,
                                        danger = false,
                                    )
                                    WallButton(
                                        text = stringResource(R.string.fix_match_action_short),
                                        onClick = onOpenFixMatch,
                                        kind = ButtonKind.Plain,
                                        small = true,
                                    )
                                }
                            }
                            actionNotice != null -> {
                                Box(Modifier.padding(top = 16.dp)) {
                                    Notice(actionNotice, icon = WallIcons.Check, danger = false)
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(48.dp))

                    // Clean 3-block setting row: removes dead non-clickable "开播后在调色板选" blocks
                    val specSummary = listOfNotNull(
                        selectedTech.takeIf { it.isNotBlank() },
                        selectedFile.codec?.takeIf { it.isNotBlank() },
                        LibraryFormatting.fileSizeLabel(selectedFile.sizeBytes),
                        if (videoOverrides.subtitleId != null || videoOverrides.audioId != null) {
                            stringResource(R.string.lib_detail_track_saved)
                        } else {
                            null
                        },
                    ).joinToString(" · ").ifBlank { stringResource(R.string.detail_spec_auto) }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        MovieSettingBlock(
                            label = stringResource(R.string.lib_detail_block_3d),
                            value = format3dSummary(videoOverrides, globalDefaultStrength),
                            onClick = onOpen3d,
                            modifier = Modifier.weight(1f),
                        )
                        MovieSettingBlock(
                            label = stringResource(R.string.detail_spec_label),
                            value = specSummary,
                            onClick = null,
                            modifier = Modifier.weight(1.3f),
                        )
                        val versionLabel = if (files.size > 1) {
                            stringResource(R.string.lib_detail_block_versions_fmt, files.size)
                        } else {
                            stringResource(R.string.lib_detail_block_source)
                        }
                        val versionValue = listOfNotNull(
                            selectedSourceName,
                            selectedTech.takeIf { it.isNotBlank() },
                        ).joinToString(" · ")
                        MovieSettingBlock(
                            label = versionLabel,
                            value = versionValue,
                            onClick = if (files.size > 1) onOpenVersions else null,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        if (people.isNotEmpty()) {
            item("movie-cast") {
                CastAndCrewSection(
                    people = people,
                    tmdbClient = tmdbClient,
                    onPersonClick = onPersonClick,
                    modifier = Modifier.padding(top = 28.dp),
                )
            }
        }

        item("movie-info") {
            MovieInfoSection(
                title = title,
                selectedFile = selectedFile,
                people = people,
                genres = genres,
                sourceName = selectedSourceName,
                onOpenFixMatch = onOpenFixMatch,
                onGenreClick = onGenreClick,
                modifier = Modifier.padding(top = 40.dp),
            )
        }
    }
}

@Composable
private fun LibrarySeriesDetailHost(
    bundle: LibraryTitleBundle,
    title: TitleEntity,
    sourceOrder: List<String>,
    unavailableSourceIds: Set<String>,
    sourceNameFor: (String) -> String,
    tmdbClient: TmdbClient?,
    model: WallModel,
    nav: WallNav,
    onModalOpenChanged: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val progressByFile = remember(bundle.progressList) {
        bundle.progressList.associateBy { it.sourceId to it.itemId }
    }
    val resolved = remember(
        bundle.files,
        bundle.seasons,
        bundle.episodes,
        bundle.prefs,
        progressByFile,
        sourceOrder,
        unavailableSourceIds,
    ) {
        LibrarySeriesResolver.resolve(
            files = bundle.files,
            seasonsMeta = bundle.seasons,
            episodesMeta = bundle.episodes,
            prefs = bundle.prefs,
            progressByFile = progressByFile,
            sourceOrder = sourceOrder,
            unavailableSourceIds = unavailableSourceIds,
        )
    }

    var selectedSeasonNumber by remember(title.titleKey) {
        mutableStateOf(resolved.initialSeasonNumber ?: 1)
    }
    var userPickedSeason by remember(title.titleKey) { mutableStateOf(false) }
    LaunchedEffect(resolved.initialSeasonNumber, resolved.seasons) {
        if (!userPickedSeason && resolved.initialSeasonNumber != null) {
            selectedSeasonNumber = resolved.initialSeasonNumber
        } else if (resolved.seasons.none { it.seasonNumber == selectedSeasonNumber }) {
            resolved.seasons.firstOrNull()?.let { selectedSeasonNumber = it.seasonNumber }
        }
    }

    var startingPlay by remember(title.titleKey) { mutableStateOf(false) }
    var playError by remember(title.titleKey) { mutableStateOf<LibraryPlayError?>(null) }
    var actionNotice by remember(title.titleKey) { mutableStateOf<String?>(null) }
    var showSourceSheet by remember { mutableStateOf(false) }
    var showMoreSheet by remember { mutableStateOf(false) }
    var showAllEpisodesSheet by remember { mutableStateOf(false) }
    var activeEpisodeMenu by remember(title.titleKey) { mutableStateOf<ResolvedEpisode?>(null) }
    var fixMatchRequest by remember(title.titleKey) { mutableStateOf<Pair<LibraryFileEntity, FixMatchInitialMode>?>(null) }
    val hasOpenSheet = showSourceSheet || showMoreSheet || showAllEpisodesSheet || activeEpisodeMenu != null || fixMatchRequest != null
    LaunchedEffect(hasOpenSheet) { onModalOpenChanged(hasOpenSheet) }

    val representativeFile = remember(resolved, selectedSeasonNumber, bundle.files) {
        resolved.primaryTarget?.episode?.file
            ?: resolved.season(selectedSeasonNumber)?.episodes?.firstOrNull()?.file
            ?: bundle.files.first()
    }

    fun episodeDisplayTitle(ep: ResolvedEpisode): String =
        ep.meta?.name?.takeIf { it.isNotBlank() }?.let { "${title.title} · $it" }
            ?: if (ep.episodeNumber > 0) "${title.title} S${ep.seasonNumber}E${ep.episodeNumber}"
            else "${title.title} · ${cleanedOtherTitle(ep.file)}"

    fun launchSeriesFile(
        file: LibraryFileEntity,
        displayTitle: String,
        alternates: List<LibraryFileEntity>,
        startMs: Long,
        forceProbe: Boolean = false,
        siblingQueue: List<Pair<String, String>> = emptyList(),
    ) {
        if (startingPlay) return
        startingPlay = true
        playError = null
        actionNotice = null
        nav.playLibraryFile(
            sourceId = file.sourceId,
            itemId = file.itemId,
            fallbackTitle = displayTitle,
            startMs = startMs,
            // Leave WatchProgress.parentId null for merged-library items so WatchProgress.parentId
            // stays strictly for plugin series/season IDs; P6 UpNextResolver joins via library_files.
            parentId = null,
            forceProbe = forceProbe,
            siblingQueue = siblingQueue,
            onError = { e ->
                val unsupported = (e as? UnsupportedFormatException)?.message
                val alt = alternates.firstOrNull {
                    it.sourceId !in unavailableSourceIds &&
                        (it.sourceId != file.sourceId || (unsupported != null && it.itemId != file.itemId)) &&
                        ContainerSupport.unsupportedFormat(it.fileName) == null
                }
                playError = LibraryPlayError(
                    failedFile = file,
                    failedSourceName = sourceNameFor(file.sourceId),
                    fallbackFile = alt,
                    fallbackSourceName = alt?.let { sourceNameFor(it.sourceId) },
                    resumeMs = startMs,
                    unsupportedMessage = unsupported,
                )
            },
            onComplete = { startingPlay = false },
        )
    }

    fun playEpisode(ep: ResolvedEpisode, startMs: Long, forceProbe: Boolean = false) {
        val seasonSiblings = resolved.season(ep.seasonNumber)?.episodes
            .orEmpty()
            .filter { it.file.sourceId == ep.file.sourceId }
            .map { it.file.itemId to episodeDisplayTitle(it) }
        launchSeriesFile(
            file = ep.file,
            displayTitle = episodeDisplayTitle(ep),
            alternates = ep.alternateFiles,
            startMs = startMs,
            forceProbe = forceProbe,
            siblingQueue = seasonSiblings,
        )
    }

    LibraryModalFocusHost(
        hasOpenSheet = hasOpenSheet,
        modifier = Modifier.fillMaxSize(),
        content = {
            LibrarySeriesDetailBody(
            title = title,
            files = bundle.files,
            resolved = resolved,
            selectedSeasonNumber = selectedSeasonNumber,
            people = bundle.people,
            isFavorited = bundle.prefs?.favoriteAt != null,
            startingPlay = startingPlay,
            playError = playError,
            actionNotice = actionNotice,
            sourceNameFor = sourceNameFor,
            tmdbClient = tmdbClient,
            onSelectSeason = { sn ->
                userPickedSeason = true
                selectedSeasonNumber = sn
            },
            onPlayPrimary = {
                val target = resolved.primaryTarget ?: return@LibrarySeriesDetailBody
                playEpisode(target.episode, target.resumePositionMs)
            },
            onPlayEpisode = { ep ->
                val startMs = if (ep.isResumable) ep.progress!!.positionMs else 0L
                playEpisode(ep, startMs)
            },
            onOpenEpisodeMenu = { ep -> activeEpisodeMenu = ep },
            onOpenSourceSheet = { if (resolved.hasMultipleSources) showSourceSheet = true },
            onToggleFavorite = {
                val next = bundle.prefs?.favoriteAt == null
                scope.launch { model.setTitleFavorite(title.titleKey, next) }
                actionNotice = context.getString(if (next) R.string.lib_detail_fav_added else R.string.lib_detail_fav_removed)
            },
            onOpenMore = { showMoreSheet = true },
            onOpenFixMatch = { fixMatchRequest = representativeFile to FixMatchInitialMode.SEARCH },
            onRetryPlayError = { err ->
                val targetEp = resolved.seasons
                    .flatMap { it.episodes }
                    .firstOrNull { it.file.sourceId == err.failedFile.sourceId && it.file.itemId == err.failedFile.itemId }
                if (targetEp != null) {
                    playEpisode(targetEp, err.resumeMs, forceProbe = true)
                }
            },
            onSwitchFallbackSource = { err ->
                val alt = err.fallbackFile ?: return@LibrarySeriesDetailBody
                val owningEp = resolved.seasons
                    .flatMap { it.episodes }
                    .firstOrNull { ep ->
                        (ep.file.sourceId == err.failedFile.sourceId && ep.file.itemId == err.failedFile.itemId) ||
                            ep.alternateFiles.any { it.sourceId == alt.sourceId && it.itemId == alt.itemId }
                    }
                val epTitle = owningEp?.let(::episodeDisplayTitle) ?: title.title
                val remainingAlternates = owningEp?.alternateFiles?.filter {
                    it.sourceId != alt.sourceId && it.sourceId != err.failedFile.sourceId
                }.orEmpty()
                scope.launch {
                    model.setPreferredSeriesSource(title.titleKey, alt.sourceId)
                }
                val startMs = LibraryVersionSelector.computeSwitchResumePositionMs(
                    fromFile = err.failedFile,
                    fromProgress = progressByFile[err.failedFile.sourceId to err.failedFile.itemId],
                    toFile = alt,
                    toProgress = progressByFile[alt.sourceId to alt.itemId],
                )
                launchSeriesFile(
                    file = alt,
                    displayTitle = epTitle,
                    alternates = remainingAlternates,
                    startMs = startMs,
                    forceProbe = false,
                )
            },
            onOpenAllEpisodes = { showAllEpisodesSheet = true },
            onGenreClick = { genre ->
                nav.openLibraryWithFilter(LibraryTab.SERIES, LibraryFilterSpec(genres = setOf(genre)))
            },
            onPersonClick = { personName ->
                nav.openLibraryWithFilter(LibraryTab.SERIES, LibraryFilterSpec(personName = personName))
            },
        )
        },
        modal = {
            if (showAllEpisodesSheet) {
                val activeSeason = resolved.season(selectedSeasonNumber) ?: resolved.seasons.firstOrNull()
                if (activeSeason != null) {
                    val entries = activeSeason.episodes.map { ep ->
                        val epTitle = ep.meta?.name?.takeIf { it.isNotBlank() }
                            ?: if (ep.episodeNumber > 0) "第 ${ep.episodeNumber} 集" else cleanedOtherTitle(ep.file)
                        val durMs = ep.file.durationMs?.takeIf { it > 0L }
                            ?: ep.meta?.runtimeMin?.takeIf { it > 0 }?.let { it * 60_000L }
                        val durLabel = durMs?.let { formatDuration(it) }.orEmpty()
                        EpisodeGridEntry(
                            id = ep.stableKey,
                            badge = formatEpisodeBadge(ep.episodeNumber, ep.seasonNumber),
                            title = epTitle,
                            subText = when {
                                ep.isResumable && ep.progress != null ->
                                    context.getString(R.string.home_continue_left_min, minutesLeft(ep.progress.remainingMs))
                                ep.isWatched -> context.getString(R.string.lib_detail_version_watched_done)
                                else -> durLabel
                            },
                            watched = ep.isWatched,
                            progressFraction = if (ep.isResumable && ep.progress != null) {
                                LibraryWatchState.progressFraction(ep.progress)
                            } else {
                                null
                            },
                            onSelect = {
                                showAllEpisodesSheet = false
                                val startMs = if (ep.isResumable) ep.progress!!.positionMs else 0L
                                playEpisode(ep, startMs)
                            },
                        )
                    }
                    val seasonTitle = if (activeSeason.seasonNumber == 0) {
                        stringResource(R.string.lib_detail_season_specials)
                    } else {
                        stringResource(R.string.lib_detail_season_tab, activeSeason.seasonNumber)
                    }
                    AllEpisodesGridSheet(
                        title = "${title.title} · $seasonTitle",
                        entries = entries,
                        onDismiss = { showAllEpisodesSheet = false },
                    )
                }
            }
            if (showSourceSheet) {
                SeriesSourceSheet(
                    sources = resolved.availableSources,
                    preferredSourceId = resolved.effectivePreferredSourceId,
                    sourceNameFor = sourceNameFor,
                    onSelect = { sourceId ->
                        showSourceSheet = false
                        playError = null
                        scope.launch {
                            model.setPreferredSeriesSource(title.titleKey, sourceId)
                        }
                    },
                    onDismiss = { showSourceSheet = false },
                )
            }

            if (showMoreSheet) {
                val targetEp = resolved.primaryTarget?.episode
                val isWatched = targetEp?.isWatched == true
                val canDismissUpNext = UpNextResolver.isTitleEligibleForUpNext(
                    titleKey = title.titleKey,
                    title = title,
                    files = bundle.files,
                    episodesMeta = bundle.episodes,
                    prefs = bundle.prefs,
                    progressList = bundle.progressList,
                    sourceOrder = sourceOrder,
                    unavailableSourceIds = unavailableSourceIds,
                    nowMs = System.currentTimeMillis(),
                )
                TitleMoreSheet(
                    isWatched = isWatched,
                    canDismissUpNext = canDismissUpNext,
                    onToggleWatched = { markWatched ->
                        showMoreSheet = false
                        val ep = targetEp ?: return@TitleMoreSheet
                        scope.launch {
                            if (markWatched) {
                                model.markLibraryFileWatched(ep.file, episodeDisplayTitle(ep), ep.meta?.runtimeMin, parentId = null)
                                actionNotice = context.getString(R.string.detail_played_marked)
                            } else {
                                model.markLibraryFileUnwatched(ep.file.sourceId, ep.file.itemId)
                                actionNotice = context.getString(R.string.detail_played_unmarked)
                            }
                        }
                    },
                    onDismissUpNext = {
                        showMoreSheet = false
                        scope.launch {
                            model.dismissTitleFromUpNext(title.titleKey)
                            actionNotice = context.getString(R.string.lib_detail_removed_upnext)
                        }
                    },
                    onFixMatch = {
                        showMoreSheet = false
                        fixMatchRequest = representativeFile to FixMatchInitialMode.SEARCH
                    },
                    onAdjustEpisode = {
                        showMoreSheet = false
                        fixMatchRequest = representativeFile to FixMatchInitialMode.EPISODE_NUMBER
                    },
                    onDismiss = { showMoreSheet = false },
                )
            }

            activeEpisodeMenu?.let { ep ->
                EpisodeMoreSheet(
                    episode = ep,
                    onPlay = {
                        activeEpisodeMenu = null
                        val startMs = if (ep.isResumable) ep.progress!!.positionMs else 0L
                        playEpisode(ep, startMs)
                    },
                    onToggleWatched = { markWatched ->
                        activeEpisodeMenu = null
                        scope.launch {
                            if (markWatched) {
                                model.markLibraryFileWatched(ep.file, episodeDisplayTitle(ep), ep.meta?.runtimeMin, parentId = null)
                                actionNotice = context.getString(R.string.detail_played_marked)
                            } else {
                                model.markLibraryFileUnwatched(ep.file.sourceId, ep.file.itemId)
                                actionNotice = context.getString(R.string.detail_played_unmarked)
                            }
                        }
                    },
                    onAdjustEpisode = {
                        activeEpisodeMenu = null
                        fixMatchRequest = ep.file to FixMatchInitialMode.EPISODE_NUMBER
                    },
                    onFixMatch = {
                        activeEpisodeMenu = null
                        fixMatchRequest = ep.file to FixMatchInitialMode.SEARCH
                    },
                    onDismiss = { activeEpisodeMenu = null },
                )
            }

            fixMatchRequest?.let { (targetFile, initMode) ->
                FixMatchSheetHost(
                    model = model,
                    targetFile = targetFile,
                    currentTitle = title,
                    initialMode = initMode,
                    onOpenTmdbSettings = {
                        fixMatchRequest = null
                        nav.openSettingsMetadata()
                    },
                    onApplied = { applied ->
                        fixMatchRequest = null
                        val msg = formatFixMatchDoneMessage(context, applied)
                        when {
                            applied.undoToken.isMarkedOther -> {
                                val backedOut = bundle.files.size <= applied.affectedCount
                                if (backedOut) nav.back()
                                nav.showFixMatchUndoToast(
                                    message = msg,
                                    undoToken = applied.undoToken,
                                    backedOutFromDetail = backedOut,
                                )
                            }
                            applied.newTitleKey != null && applied.newTitleKey != title.titleKey -> {
                                nav.replaceTopLibraryTitle(applied.newTitleKey)
                                nav.showFixMatchUndoToast(
                                    message = msg,
                                    undoToken = applied.undoToken,
                                    switchedToTitleKey = applied.newTitleKey,
                                )
                            }
                            else -> {
                                applied.adjustedSeason?.let { sn ->
                                    userPickedSeason = true
                                    selectedSeasonNumber = sn
                                }
                                nav.showFixMatchUndoToast(
                                    message = msg,
                                    undoToken = applied.undoToken,
                                )
                            }
                        }
                    },
                    onDismiss = { fixMatchRequest = null },
                )
            }
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LibrarySeriesDetailBody(
    title: TitleEntity,
    files: List<LibraryFileEntity>,
    resolved: ResolvedSeriesState,
    selectedSeasonNumber: Int,
    people: List<TitlePersonEntity>,
    isFavorited: Boolean,
    startingPlay: Boolean,
    playError: LibraryPlayError?,
    actionNotice: String?,
    sourceNameFor: (String) -> String,
    tmdbClient: TmdbClient?,
    onSelectSeason: (Int) -> Unit,
    onPlayPrimary: () -> Unit,
    onPlayEpisode: (ResolvedEpisode) -> Unit,
    onOpenEpisodeMenu: ((ResolvedEpisode) -> Unit)? = null,
    onOpenSourceSheet: () -> Unit,
    onToggleFavorite: () -> Unit,
    onOpenMore: () -> Unit,
    onOpenFixMatch: () -> Unit = {},
    onRetryPlayError: (LibraryPlayError) -> Unit,
    onSwitchFallbackSource: (LibraryPlayError) -> Unit,
    onOpenAllEpisodes: (() -> Unit)? = null,
    onGenreClick: ((String) -> Unit)? = null,
    onPersonClick: ((String) -> Unit)? = null,
) {
    val genres = remember(title.genres) { LibraryFormatting.parseGenres(title.genres) }
    val displayRating = remember(title) { LibraryRating.displayRating(title) }
    val lowConfidence = remember(files) { LibraryConfidence.anyLowConfidence(files) }
    val activeSeason: ResolvedSeason? = resolved.season(selectedSeasonNumber) ?: resolved.seasons.firstOrNull()
    val regularSeasonCount = title.seasonCount?.takeIf { it > 0 }
        ?: resolved.seasons.count { it.seasonNumber > 0 }.takeIf { it > 0 }
        ?: resolved.seasons.size

    val metaLine = listOfNotNull(
        stringResource(R.string.lib_detail_series_kind),
        if (regularSeasonCount > 0) stringResource(R.string.lib_detail_seasons_count, regularSeasonCount) else null,
        title.year?.toString(),
        displayRating?.let { formatLibraryRating(it, title.provider) },
    ).joinToString(" · ")

    val listState = rememberLazyListState()
    val isSeasonHeaderPinned by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex >= 1 }
    }
    val episodeRowState = rememberLazyListState()
    val uiScope = rememberCoroutineScope()
    var reverseOrder by remember(title.titleKey, activeSeason?.seasonNumber) { mutableStateOf(false) }
    val displayedEpisodes = remember(activeSeason?.episodes, reverseOrder) {
        val base = activeSeason?.episodes.orEmpty()
        if (reverseOrder) base.reversed() else base
    }
    val scrolledSeasons = remember(title.titleKey) { HashSet<Int>() }
    LaunchedEffect(activeSeason?.seasonNumber, activeSeason?.episodes?.size) {
        val season = activeSeason ?: return@LaunchedEffect
        if (season.episodes.isNotEmpty() && scrolledSeasons.add(season.seasonNumber)) {
            episodeRowState.scrollToItem(resolved.initialScrollIndexFor(season.seasonNumber))
        }
    }
    val activeRangeIdx by remember(episodeRowState, displayedEpisodes.size) {
        derivedStateOf {
            (episodeRowState.firstVisibleItemIndex / EPISODE_RANGE_CHUNK_SIZE)
                .coerceAtLeast(0)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(bottom = 72.dp),
    ) {
        item("series-hero") {
            Box(Modifier.fillMaxWidth().heightIn(min = 396.dp)) {
                // Backdrop matching series.html
                MetaArtBox(
                    locator = title.backdropUrl ?: title.posterUrl,
                    kind = MetaArtKind.BACKDROP,
                    title = title.title,
                    year = title.year,
                    seedKey = title.titleKey,
                    tmdbClient = tmdbClient,
                    isLandscape = true,
                    showGeneratedText = false,
                    modifier = Modifier.fillMaxWidth().height(420.dp),
                ) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(
                                Brush.horizontalGradient(
                                    0f to Wall.Bg.copy(alpha = 0.90f),
                                    0.38f to Wall.Bg.copy(alpha = 0.64f),
                                    0.72f to Color.Transparent,
                                ),
                            ),
                    )
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .fillMaxHeight(0.62f)
                            .background(Brush.verticalGradient(listOf(Color.Transparent, Wall.Bg))),
                    )
                }

                Column(Modifier.padding(start = 64.dp, end = 64.dp, top = 112.dp, bottom = 12.dp).width(920.dp)) {
                    Text(
                        text = title.title,
                        style = WallType.Display,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (metaLine.isNotEmpty()) {
                        Text(
                            text = metaLine,
                            style = WallType.Caption,
                            color = Wall.Text2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                    title.overview?.takeIf { it.isNotBlank() }?.let { overview ->
                        Text(
                            text = overview,
                            style = WallType.Body,
                            color = Color(0xFFC4C6CB),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }

                    Row(
                        modifier = Modifier.padding(top = 26.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val target = resolved.primaryTarget
                        val primaryLabel = when {
                            startingPlay -> stringResource(R.string.detail_preparing)
                            target == null -> stringResource(R.string.home_action_play)
                            target.episode.episodeNumber <= 0 -> stringResource(
                                if (target.action == SeriesTargetAction.RESUME) R.string.home_action_resume
                                else R.string.home_action_play,
                            )
                            target.seasonNumber == 0 && target.action == SeriesTargetAction.RESUME ->
                                stringResource(R.string.lib_detail_play_special_resume, target.episode.episodeNumber)
                            target.seasonNumber == 0 ->
                                stringResource(R.string.lib_detail_play_special_start, target.episode.episodeNumber)
                            target.action == SeriesTargetAction.RESUME ->
                                stringResource(
                                    R.string.lib_detail_play_ep_resume,
                                    target.seasonNumber,
                                    target.episode.episodeNumber,
                                )
                            else ->
                                stringResource(
                                    R.string.lib_detail_play_ep_start,
                                    target.seasonNumber,
                                    target.episode.episodeNumber,
                                )
                        }
                        WallButton(
                            text = primaryLabel,
                            onClick = onPlayPrimary,
                            icon = WallIcons.Play,
                            kind = ButtonKind.Primary,
                            enabled = target != null && !startingPlay,
                        )

                        // Multi-source series button ONLY when series spans > 1 source (`series.html`)
                        if (resolved.hasMultipleSources && resolved.effectivePreferredSourceId != null) {
                            WallButton(
                                text = stringResource(
                                    R.string.lib_detail_series_source_btn,
                                    sourceNameFor(resolved.effectivePreferredSourceId),
                                ),
                                onClick = onOpenSourceSheet,
                                trailing = WallIcons.ChevD,
                                kind = ButtonKind.Plain,
                            )
                        }

                        LibraryFavoriteButton(
                            favorited = isFavorited,
                            onClick = onToggleFavorite,
                        )
                        RoundButton(
                            icon = WallIcons.More,
                            onClick = onOpenMore,
                            filled = true,
                        )
                    }

                    when {
                        playError != null -> {
                            PlayErrorInlineBar(
                                error = playError,
                                isSeries = true,
                                onRetry = { onRetryPlayError(playError) },
                                onSwitch = { onSwitchFallbackSource(playError) },
                                modifier = Modifier.padding(top = 16.dp),
                            )
                        }
                        lowConfidence -> {
                            Row(
                                modifier = Modifier.padding(top = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                Notice(
                                    text = stringResource(R.string.lib_detail_low_confidence),
                                    icon = WallIcons.Alert,
                                    danger = false,
                                )
                                WallButton(
                                    text = stringResource(R.string.fix_match_action_short),
                                    onClick = onOpenFixMatch,
                                    kind = ButtonKind.Plain,
                                    small = true,
                                )
                            }
                        }
                        actionNotice != null -> {
                            Box(Modifier.padding(top = 16.dp)) {
                                Notice(actionNotice, icon = WallIcons.Check, danger = false)
                            }
                        }
                    }
                }
            }
        }

        // Sticky season tabs bar matching `series.html#info` (clears back button when pinned at top)
        if (resolved.seasons.isNotEmpty()) {
            stickyHeader("series-season-tabs") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (isSeasonHeaderPinned) Wall.Bg else Color.Transparent)
                        .padding(
                            start = if (isSeasonHeaderPinned) 152.dp else Wall.Margin,
                            end = Wall.Margin,
                            top = if (isSeasonHeaderPinned) 32.dp else 8.dp,
                            bottom = 12.dp,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LazyRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(resolved.seasons, key = { it.seasonNumber }) { season ->
                            val label = if (season.seasonNumber == 0) {
                                stringResource(R.string.lib_detail_season_specials)
                            } else {
                                stringResource(R.string.lib_detail_season_tab, season.seasonNumber)
                            }
                            TabChip(
                                label = label,
                                selected = season.seasonNumber == activeSeason?.seasonNumber,
                            ) { onSelectSeason(season.seasonNumber) }
                        }
                    }
                    activeSeason?.let { s ->
                        val countLabel = if (s.tmdbEpisodeCount != null) {
                            stringResource(R.string.lib_detail_season_owned_total, s.ownedCount, s.tmdbEpisodeCount)
                        } else {
                            stringResource(R.string.lib_detail_season_owned_only, s.ownedCount)
                        }
                        Text(
                            text = countLabel,
                            style = WallType.Caption,
                            color = Wall.Text2,
                            modifier = Modifier.padding(start = 16.dp),
                        )
                    }
                }
            }
        }

        // Episode range quick-jump pills (`1–12`, `13–24`), order toggle & All Episodes grid
        if (activeSeason != null && displayedEpisodes.size > 6) {
            item("series-episode-controls") {
                EpisodeRangeAndOrderBar(
                    totalEpisodes = displayedEpisodes.size,
                    activeRangeIndex = activeRangeIdx,
                    reversed = reverseOrder,
                    onJumpToRange = { chunkIdx ->
                        uiScope.launch {
                            episodeRowState.animateScrollToItem(
                                (chunkIdx * EPISODE_RANGE_CHUNK_SIZE).coerceIn(0, (displayedEpisodes.size - 1).coerceAtLeast(0)),
                            )
                        }
                    },
                    onToggleOrder = {
                        reverseOrder = !reverseOrder
                        uiScope.launch { episodeRowState.scrollToItem(0) }
                    },
                    onOpenAllEpisodes = onOpenAllEpisodes,
                    modifier = Modifier.padding(horizontal = Wall.Margin, vertical = 4.dp),
                )
            }
        }

        // Owned-only horizontal episode strip (`series.html`)
        if (activeSeason != null && displayedEpisodes.isNotEmpty()) {
            item("series-episodes") {
                LazyRow(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    state = episodeRowState,
                    flingBehavior = rememberSnapFlingBehavior(episodeRowState),
                    contentPadding = PaddingValues(horizontal = Wall.Margin),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    items(displayedEpisodes, key = { it.stableKey }) { ep ->
                        LibraryEpisodeCard(
                            episode = ep,
                            tmdbClient = tmdbClient,
                            onClick = { onPlayEpisode(ep) },
                            onOpenMenu = onOpenEpisodeMenu?.let { cb -> { cb(ep) } },
                        )
                    }
                }
            }
        }

        if (people.isNotEmpty()) {
            item("series-cast") {
                CastAndCrewSection(
                    people = people,
                    tmdbClient = tmdbClient,
                    onPersonClick = onPersonClick,
                    modifier = Modifier.padding(top = 44.dp),
                )
            }
        }

        item("series-info") {
            SeriesInfoSection(
                title = title,
                files = files,
                people = people,
                genres = genres,
                sourceNameFor = sourceNameFor,
                onOpenFixMatch = onOpenFixMatch,
                onGenreClick = onGenreClick,
                modifier = Modifier.padding(top = 44.dp),
            )
        }
    }
}

@Composable
private fun LibraryEpisodeCard(
    episode: ResolvedEpisode,
    tmdbClient: TmdbClient?,
    onClick: () -> Unit,
    onOpenMenu: (() -> Unit)? = null,
) {
    val source = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(source)
    val menuSource = remember { MutableInteractionSource() }
    val menuHovered by rememberRayHover(menuSource)
    val active = hovered || menuHovered
    val scale by animateFloatAsState(if (hovered) 1.05f else 1f, tween(140, easing = Wall.Ease), label = "ep-scale")
    val epName = episode.meta?.name?.takeIf { it.isNotBlank() }
    val headline = if (episode.episodeNumber <= 0) {
        epName ?: cleanedOtherTitle(episode.file)
    } else {
        val epCode = if (episode.episodeEnd != null && episode.episodeEnd > episode.episodeNumber) {
            stringResource(R.string.lib_detail_ep_code_range, episode.episodeNumber, episode.episodeEnd)
        } else {
            stringResource(R.string.lib_detail_ep_code, episode.episodeNumber)
        }
        if (epName != null) "$epCode · $epName" else epCode
    }
    val durMs = episode.file.durationMs?.takeIf { it > 0L }
        ?: episode.meta?.runtimeMin?.takeIf { it > 0 }?.let { it * 60_000L }
    val subLine = when {
        episode.isResumable && episode.progress != null ->
            stringResource(R.string.home_continue_left_min, minutesLeft(episode.progress.remainingMs))
        episode.isWatched -> listOfNotNull(
            durMs?.let { formatDuration(it) },
            stringResource(R.string.lib_detail_version_watched_done),
        ).joinToString(" · ")
        durMs != null -> formatDuration(durMs)
        else -> formatFileTechCompact(episode.file)
    }
    val localArt = remember(episode.file.sourceId, episode.file.itemId, episode.file.modifiedAt) {
        localVideoFrameArtwork(episode.file)
    }
    val epMenuDesc = stringResource(R.string.lib_ep_menu_title)
    val epBadge = remember(episode.episodeNumber, episode.seasonNumber) {
        formatEpisodeBadge(episode.episodeNumber, episode.seasonNumber)
    }

    Column(modifier = Modifier.width(264.dp)) {
        Box(
            modifier = Modifier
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
                locator = episode.meta?.stillUrl,
                kind = MetaArtKind.STILL,
                title = headline,
                year = null,
                seedKey = "${episode.file.titleKey ?: ""}:${episode.stableKey}",
                tmdbClient = tmdbClient,
                isLandscape = true,
                showGeneratedText = false,
                fallbackArtwork = localArt,
                monogramOverride = "",
                modifier = Modifier
                    .fillMaxSize()
                    .semantics { contentDescription = headline }
                    .ray(source, onClick),
            ) {
                // Crisp geometric episode number badge (Fix replaces repetitive giant "第")
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xC20E0F12))
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = epBadge,
                        style = WallType.Caption.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp),
                        color = Wall.Text,
                        maxLines = 1,
                    )
                }
                if (episode.isResumable && episode.progress != null) {
                    val frac = LibraryWatchState.progressFraction(episode.progress).coerceIn(0.02f, 1f)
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
                } else if (episode.isWatched) {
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
                    visible = hovered,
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

            if (onOpenMenu != null) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(44.dp)
                        .graphicsLayer { alpha = if (active) 1f else 0.45f }
                        .clip(CircleShape)
                        .background(if (menuHovered) Wall.FillHi else Color(0xA80E0F12))
                        .semantics { contentDescription = epMenuDesc }
                        .ray(menuSource, onOpenMenu),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(WallIcons.More, null, Modifier.size(22.dp), tint = Wall.Text)
                }
            }
        }

        Text(
            text = headline,
            style = WallType.Caption.copy(fontWeight = FontWeight.SemiBold),
            color = Wall.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 12.dp),
        )
        if (subLine.isNotBlank()) {
            Text(
                text = subLine,
                style = WallType.Caption,
                color = Wall.Text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

@Composable
private fun LibraryFavoriteButton(
    favorited: Boolean,
    onClick: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(source)
    val scale by animateFloatAsState(if (hovered) 1.06f else 1f, tween(120, easing = Wall.Ease), label = "fav")
    val bg by animateColorAsState(
        when {
            hovered -> Wall.FillHi
            favorited -> Wall.Sel
            else -> Wall.Fill
        },
        tween(120),
        label = "fav-bg",
    )
    val desc = stringResource(if (favorited) R.string.lib_detail_fav_added else R.string.lib_detail_fav_add)
    Box(
        Modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .size(64.dp)
            .clip(CircleShape)
            .background(bg)
            .semantics { contentDescription = desc }
            .ray(source, onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (favorited) WallIcons.HeartFilled else WallIcons.Heart,
            contentDescription = null,
            modifier = Modifier.size(30.dp),
            tint = if (favorited) Wall.Accent else Wall.Text,
        )
    }
}

@Composable
private fun PlayErrorInlineBar(
    error: LibraryPlayError,
    isSeries: Boolean,
    onRetry: () -> Unit,
    onSwitch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Notice(
            text = error.unsupportedMessage
                ?: stringResource(R.string.lib_detail_play_error_title, error.failedSourceName),
            danger = true,
        )
        if (error.fallbackFile != null && error.fallbackSourceName != null) {
            val switchText = if (isSeries) {
                stringResource(R.string.lib_detail_switch_source_btn, error.fallbackSourceName)
            } else {
                stringResource(R.string.lib_detail_switch_version_btn, error.fallbackSourceName)
            }
            WallButton(
                text = switchText,
                onClick = onSwitch,
                kind = ButtonKind.Primary,
                small = true,
            )
        }
        // Retrying cannot open a format the player has no extractor for
        if (error.unsupportedMessage == null) {
            WallButton(
                text = stringResource(R.string.action_retry),
                onClick = onRetry,
                kind = ButtonKind.Plain,
                small = true,
            )
        }
    }
}

@Composable
private fun MovieSettingBlock(
    label: String,
    value: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val source = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(source)
    val interactive = onClick != null
    val bg by animateColorAsState(
        when {
            interactive && hovered -> Wall.FillHi
            interactive -> Color.White.copy(alpha = 0.08f)
            else -> Wall.Surface.copy(alpha = 0.72f)
        },
        tween(120),
        label = "vbtn",
    )
    Column(
        modifier
            .height(96.dp)
            .clip(RoundedCornerShape(Wall.Radius))
            .background(bg)
            .then(
                if (onClick != null) Modifier.ray(source, onClick)
                else Modifier.focusProperties { canFocus = false },
            )
            .padding(horizontal = 22.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = WallType.Caption,
                color = Wall.Text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (interactive) {
                Icon(WallIcons.ChevR, null, Modifier.size(20.dp), tint = Wall.Text2)
            }
        }
        Text(
            text = value,
            style = WallType.Label,
            color = if (interactive) Wall.Text else Wall.Text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun CastAndCrewSection(
    people: List<TitlePersonEntity>,
    tmdbClient: TmdbClient?,
    onPersonClick: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        SectionTitle(
            text = stringResource(R.string.lib_detail_cast_title),
            modifier = Modifier.padding(start = Wall.Margin),
        )
        Spacer(Modifier.height(20.dp))
        val row = rememberLazyListState()
        LazyRow(
            state = row,
            flingBehavior = rememberSnapFlingBehavior(row),
            contentPadding = PaddingValues(horizontal = Wall.Margin),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            items(people, key = { "${it.ord}:${it.name}" }) { person ->
                val roleLabel = person.role?.takeIf { it.isNotBlank() }
                    ?: localizePersonJob(person.job)
                PersonAvatar(
                    name = person.name,
                    roleText = roleLabel,
                    profileUrl = person.profileUrl,
                    seedKey = person.personId ?: person.name,
                    tmdbClient = tmdbClient,
                    onClick = onPersonClick?.let { cb -> { cb(person.name) } },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MovieInfoSection(
    title: TitleEntity,
    selectedFile: LibraryFileEntity,
    people: List<TitlePersonEntity>,
    genres: List<String>,
    sourceName: String,
    onOpenFixMatch: () -> Unit,
    onGenreClick: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val directors = remember(people) {
        people.filter { it.job.equals("Director", ignoreCase = true) }.map { it.name }.distinct()
    }
    val fileLine = listOfNotNull(
        selectedFile.fileName,
        formatFileTechCompact(selectedFile).takeIf { it.isNotBlank() },
        LibraryFormatting.fileSizeLabel(selectedFile.sizeBytes),
    ).joinToString(" · ")
    val locationLine = listOfNotNull(
        sourceName,
        selectedFile.folderPath.takeIf { it.isNotBlank() && it != "/" },
    ).joinToString(" · ")
    val metaSourceLabel = localizeMetaSource(selectedFile.matchSource, title.provider)

    Column(modifier.fillMaxWidth().padding(horizontal = Wall.Margin)) {
        SectionTitle(stringResource(R.string.lib_detail_info_title))
        Spacer(Modifier.height(20.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(48.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (directors.isNotEmpty()) {
                    InfoKeyValueRow(stringResource(R.string.lib_detail_info_director), directors.joinToString("、"))
                }
                if (genres.isNotEmpty()) {
                    if (onGenreClick != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.lib_detail_info_genres),
                                style = WallType.Caption,
                                color = Wall.Text2,
                                modifier = Modifier.width(104.dp),
                            )
                            FlowRow(
                                modifier = Modifier.weight(1f),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                for (g in genres) {
                                    CompactFilterPill(text = g, onClick = { onGenreClick(g) })
                                }
                            }
                        }
                    } else {
                        InfoKeyValueRow(stringResource(R.string.lib_detail_info_genres), genres.joinToString(" / "))
                    }
                }
                title.year?.let { y ->
                    InfoKeyValueRow(stringResource(R.string.lib_detail_info_year), y.toString())
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                InfoKeyValueRow(stringResource(R.string.lib_detail_info_file), fileLine)
                InfoKeyValueRow(stringResource(R.string.lib_detail_info_location), locationLine)
                InfoMetaSourceRow(
                    key = stringResource(R.string.lib_detail_info_meta_source),
                    value = metaSourceLabel,
                    onFixMatch = onOpenFixMatch,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SeriesInfoSection(
    title: TitleEntity,
    files: List<LibraryFileEntity>,
    people: List<TitlePersonEntity>,
    genres: List<String>,
    sourceNameFor: (String) -> String,
    onOpenFixMatch: () -> Unit,
    onGenreClick: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val creators = remember(people) {
        people.filter {
            it.job.equals("Creator", ignoreCase = true) || it.job.equals("Director", ignoreCase = true)
        }.map { it.name }.distinct().take(4)
    }
    val foldersSummary = remember(files) {
        files.groupBy { it.sourceId }.entries.map { (sid, srcFiles) ->
            val topFolder = srcFiles.firstNotNullOfOrNull { it.folderPath.takeIf { p -> p.isNotBlank() && p != "/" } }
            val name = sourceNameFor(sid)
            if (topFolder != null) "$name · $topFolder" else name
        }.joinToString("\n")
    }
    val metaSourceLabel = localizeMetaSource(files.firstOrNull()?.matchSource, title.provider)

    Column(modifier.fillMaxWidth().padding(horizontal = Wall.Margin)) {
        SectionTitle(stringResource(R.string.lib_detail_info_title))
        Spacer(Modifier.height(20.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(48.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (creators.isNotEmpty()) {
                    InfoKeyValueRow(stringResource(R.string.lib_detail_info_director), creators.joinToString("、"))
                }
                if (genres.isNotEmpty()) {
                    if (onGenreClick != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.lib_detail_info_genres),
                                style = WallType.Caption,
                                color = Wall.Text2,
                                modifier = Modifier.width(104.dp),
                            )
                            FlowRow(
                                modifier = Modifier.weight(1f),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                for (g in genres) {
                                    CompactFilterPill(text = g, onClick = { onGenreClick(g) })
                                }
                            }
                        }
                    } else {
                        InfoKeyValueRow(stringResource(R.string.lib_detail_info_genres), genres.joinToString(" / "))
                    }
                }
                title.year?.let { y ->
                    InfoKeyValueRow(stringResource(R.string.lib_detail_info_year), y.toString())
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                InfoKeyValueRow(stringResource(R.string.lib_detail_info_folder), foldersSummary)
                InfoMetaSourceRow(
                    key = stringResource(R.string.lib_detail_info_meta_source),
                    value = metaSourceLabel,
                    onFixMatch = onOpenFixMatch,
                )
            }
        }
    }
}

internal const val EPISODE_RANGE_CHUNK_SIZE = 12

internal data class EpisodeGridEntry(
    val id: String,
    val badge: String,
    val title: String,
    val subText: String,
    val watched: Boolean,
    val progressFraction: Float?,
    val onSelect: () -> Unit,
)

/**
 * Shared quick-jump bar for long series (>12 episodes: `1–12`, `13–24`...), order toggle (`正序`/`倒序`),
 * and optional `[全部选集]` grid sheet trigger. Reused by both `LibraryDetailScreen` and `DetailScreen` (``).
 */
@Composable
internal fun EpisodeRangeAndOrderBar(
    totalEpisodes: Int,
    activeRangeIndex: Int,
    reversed: Boolean,
    onJumpToRange: (Int) -> Unit,
    onToggleOrder: () -> Unit,
    onOpenAllEpisodes: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val chunkCount = remember(totalEpisodes) {
        if (totalEpisodes > EPISODE_RANGE_CHUNK_SIZE) {
            (totalEpisodes + EPISODE_RANGE_CHUNK_SIZE - 1) / EPISODE_RANGE_CHUNK_SIZE
        } else {
            0
        }
    }
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (chunkCount > 1) {
            LazyRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(chunkCount, key = { "ep-chunk:$it" }) { idx ->
                    val startNum = idx * EPISODE_RANGE_CHUNK_SIZE + 1
                    val endNum = ((idx + 1) * EPISODE_RANGE_CHUNK_SIZE).coerceAtMost(totalEpisodes)
                    val label = if (!reversed) {
                        stringResource(R.string.ep_range_fmt, startNum, endNum)
                    } else {
                        val revStart = (totalEpisodes - idx * EPISODE_RANGE_CHUNK_SIZE).coerceAtLeast(1)
                        val revEnd = (revStart - EPISODE_RANGE_CHUNK_SIZE + 1).coerceAtLeast(1)
                        stringResource(R.string.ep_range_fmt, revStart, revEnd)
                    }
                    CompactFilterPill(
                        text = label,
                        selected = activeRangeIndex == idx,
                        onClick = { onJumpToRange(idx) },
                    )
                }
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
        CompactFilterPill(
            text = stringResource(if (reversed) R.string.ep_order_desc else R.string.ep_order_asc),
            icon = if (reversed) WallIcons.ChevD else WallIcons.ChevU,
            selected = reversed,
            onClick = onToggleOrder,
        )
        if (onOpenAllEpisodes != null) {
            CompactFilterPill(
                text = stringResource(R.string.ep_all_btn),
                icon = WallIcons.Grid,
                onClick = onOpenAllEpisodes,
            )
        }
    }
}

/** 960dp 4-column modal episode grid for rapid jumping on 24–100+ episode seasons (``). */
@Composable
internal fun AllEpisodesGridSheet(
    title: String,
    entries: List<EpisodeGridEntry>,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    LibraryModalSheet(
        title = title,
        subtitle = stringResource(R.string.ep_all_sheet_title, entries.size),
        width = 960.dp,
        onDismiss = onDismiss,
    ) { firstItemFocus ->
        LazyVerticalGrid(
            columns = GridCells.Fixed(4),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 240.dp, max = 460.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            gridItemsIndexed(entries, key = { _, e -> e.id }) { idx, entry ->
                val interaction = remember { MutableInteractionSource() }
                val hovered by rememberRayHover(interaction)
                val bg = when {
                    hovered -> Wall.FillHi
                    entry.progressFraction != null -> Wall.Accent.copy(alpha = 0.14f)
                    else -> Wall.SurfaceHi
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 96.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(bg)
                        .then(if (idx == 0) Modifier.focusRequester(firstItemFocus) else Modifier)
                        .ray(interaction, entry.onSelect)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = entry.badge,
                            style = WallType.Caption.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
                            color = if (entry.progressFraction != null) Wall.Accent else Wall.Text,
                        )
                        Spacer(Modifier.weight(1f))
                        if (entry.watched) {
                            Icon(WallIcons.Check, null, Modifier.size(18.dp), tint = Wall.Accent)
                        }
                    }
                    Text(
                        text = entry.title,
                        style = WallType.Caption.copy(fontSize = 18.sp, lineHeight = 23.sp),
                        color = Wall.Text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (entry.subText.isNotBlank()) {
                        Text(
                            text = entry.subText,
                            style = WallType.Caption.copy(fontSize = 16.sp, lineHeight = 20.sp),
                            color = Wall.Text2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (entry.progressFraction != null) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(Wall.Fill),
                        ) {
                            Box(
                                Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(entry.progressFraction.coerceIn(0.04f, 1f))
                                    .background(Wall.Accent),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoMetaSourceRow(
    key: String,
    value: String,
    onFixMatch: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = key,
            style = WallType.Caption,
            color = Wall.Text2,
            modifier = Modifier.width(104.dp),
        )
        Text(
            text = value,
            style = WallType.Caption,
            color = Wall.Text,
            modifier = Modifier.weight(1f, fill = false),
        )
        WallButton(
            text = stringResource(R.string.fix_match_action),
            onClick = onFixMatch,
            kind = ButtonKind.Plain,
            small = true,
        )
    }
}

@Composable
private fun InfoKeyValueRow(key: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = key,
            style = WallType.Caption,
            color = Wall.Text2,
            modifier = Modifier.width(104.dp),
        )
        Text(
            text = value,
            style = WallType.Caption,
            color = Wall.Text,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
internal fun MovieVersionsSheet(
    movieTitle: String,
    versions: List<LibraryFileEntity>,
    currentFile: LibraryFileEntity,
    progressByFile: Map<Pair<String, String>, WatchProgress>,
    unavailableSourceIds: Set<String>,
    sourceNameFor: (String) -> String,
    onSelect: (LibraryFileEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val distinctSourceCount = remember(versions) { versions.map { it.sourceId }.distinct().size }
    val subtitleText = if (distinctSourceCount > 1) {
        stringResource(R.string.lib_detail_versions_sub_multi_source, movieTitle, distinctSourceCount)
    } else {
        stringResource(R.string.lib_detail_versions_sub_same_source, movieTitle, versions.size)
    }
    val currentProg = progressByFile[currentFile.sourceId to currentFile.itemId]
    val footerNote = when {
        LibraryWatchState.isResumable(currentProg) && versions.size > 2 -> stringResource(
            R.string.detail_versions_resume_multi_at,
            LibraryFormatting.formatTimestampHms(currentProg!!.positionMs),
        )
        LibraryWatchState.isResumable(currentProg) -> stringResource(
            R.string.lib_detail_version_carry_footer_at,
            LibraryFormatting.formatTimestampHms(currentProg!!.positionMs),
        )
        versions.size > 2 -> stringResource(R.string.detail_versions_resume_multi)
        else -> stringResource(R.string.lib_detail_version_carry_footer_generic)
    }
    val firstReachableIdx = remember(versions, unavailableSourceIds) {
        versions.indexOfFirst { it.sourceId !in unavailableSourceIds }
    }

    LibraryModalSheet(
        title = stringResource(R.string.lib_detail_versions_title),
        subtitle = subtitleText,
        width = 800.dp,
        onDismiss = onDismiss,
    ) { firstItemFocus ->
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            LazyColumn(
                modifier = Modifier.heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(versions, key = { _, f -> "${f.sourceId}\u0000${f.itemId}" }) { idx, file ->
                    val isSelected = file.sourceId == currentFile.sourceId && file.itemId == currentFile.itemId
                    val unreachable = file.sourceId in unavailableSourceIds
                    val prog = progressByFile[file.sourceId to file.itemId]
                    val labelParts = listOfNotNull(
                        sourceNameFor(file.sourceId),
                        file.edition?.takeIf { it.isNotBlank() },
                        file.part?.takeIf { it > 0 }?.let { stringResource(R.string.lib_detail_version_part, it) },
                    )
                    val progressText = when {
                        unreachable -> null
                        LibraryWatchState.isResumable(prog) ->
                            stringResource(
                                R.string.lib_detail_version_watched_at,
                                LibraryFormatting.formatTimestampHms(prog!!.positionMs),
                            )
                        LibraryWatchState.isWatched(prog) -> stringResource(R.string.lib_detail_version_watched_done)
                        else -> null
                    }
                    val subParts = listOfNotNull(
                        if (unreachable) stringResource(R.string.lib_detail_version_unavailable) else null,
                        formatFileTechCompact(file).takeIf { it.isNotBlank() },
                        file.codec?.takeIf { it.isNotBlank() },
                        LibraryFormatting.fileSizeLabel(file.sizeBytes),
                        progressText,
                    )
                    LibrarySheetCheckRow(
                        label = labelParts.joinToString(" · "),
                        sub = subParts.joinToString(" · ").ifEmpty { file.fileName },
                        lead = when (file.sourceId) {
                            LocalVideoSource.ID -> WallIcons.Headset
                            WebDavSource.ID -> WallIcons.Cloud
                            else -> if (SmbStore.isSmbSourceId(file.sourceId)) WallIcons.Folder else WallIcons.Server
                        },
                        selected = isSelected,
                        subDanger = unreachable,
                        enabled = !unreachable,
                        modifier = if (idx == firstReachableIdx) Modifier.focusRequester(firstItemFocus) else Modifier,
                        onClick = { onSelect(file) },
                    )
                }
            }
            Text(
                text = footerNote,
                style = WallType.Caption,
                color = Wall.Text2,
            )
        }
    }
}

@Composable
internal fun SeriesSourceSheet(
    sources: List<SeriesSourceSummary>,
    preferredSourceId: String?,
    sourceNameFor: (String) -> String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val firstReachableIdx = remember(sources) { sources.indexOfFirst { it.isReachable } }
    LibraryModalSheet(
        title = stringResource(R.string.lib_detail_series_source_title),
        subtitle = stringResource(R.string.lib_detail_series_source_sub),
        width = 760.dp,
        onDismiss = onDismiss,
    ) { firstItemFocus ->
        LazyColumn(
            modifier = Modifier.heightIn(max = 420.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(sources, key = { _, item -> item.sourceId }) { idx, item ->
                val range = LibraryFormatting.seasonRangeCompact(item.seasonNumbers)?.let { (minS, maxS) ->
                    if (minS == maxS) stringResource(R.string.lib_detail_series_source_range_one, minS)
                    else stringResource(R.string.lib_detail_series_source_range, minS, maxS)
                }
                val subParts = listOfNotNull(
                    range,
                    stringResource(R.string.lib_detail_series_source_eps, item.uniqueEpisodeCount),
                    LibraryFormatting.resolutionLabel(item.maxHeight),
                    if (!item.isReachable) stringResource(R.string.lib_detail_version_unavailable) else null,
                )
                LibrarySheetCheckRow(
                    label = sourceNameFor(item.sourceId),
                    sub = subParts.joinToString(" · "),
                    lead = when (item.sourceId) {
                        LocalVideoSource.ID -> WallIcons.Headset
                        WebDavSource.ID -> WallIcons.Cloud
                        else -> if (SmbStore.isSmbSourceId(item.sourceId)) WallIcons.Folder else WallIcons.Server
                    },
                    selected = item.sourceId == preferredSourceId,
                    subDanger = !item.isReachable,
                    enabled = item.isReachable,
                    modifier = if (idx == firstReachableIdx) Modifier.focusRequester(firstItemFocus) else Modifier,
                    onClick = { onSelect(item.sourceId) },
                )
            }
        }
    }
}

/** 3D picker sheet matching `movie.html#picker` word-for-word. */
@Composable
internal fun PerVideo3dSheet(
    movieTitle: String,
    overrides: VideoPaletteOverrides,
    globalDefaultStrength: DepthStrength,
    onSave: (VideoPaletteOverrides) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val selectedFormat = overrides.sourceFormat ?: StereoSourceFormat.AUTO
    val selectedStrength = overrides.strength ?: globalDefaultStrength
    val strengthOptions = listOf(
        DepthStrength.OFF to stringResource(R.string.lib_detail_3d_off),
        DepthStrength.SOFT to stringResource(R.string.settings_depth_soft),
        DepthStrength.STANDARD to stringResource(R.string.settings_depth_standard),
        DepthStrength.STRONG to stringResource(R.string.settings_depth_strong),
    )

    LibraryModalSheet(
        title = stringResource(R.string.lib_detail_3d_sheet_title),
        subtitle = stringResource(R.string.lib_detail_3d_sheet_sub, movieTitle),
        width = 680.dp,
        onDismiss = onDismiss,
    ) { firstItemFocus ->
        Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LibrarySheetCheckRow(
                    label = stringResource(R.string.lib_detail_3d_auto_recommended),
                    sub = null,
                    lead = null,
                    selected = selectedFormat == StereoSourceFormat.AUTO,
                    subDanger = false,
                    modifier = Modifier.focusRequester(firstItemFocus),
                    onClick = { onSave(overrides.copy(sourceFormat = null)) },
                )
                LibrarySheetCheckRow(
                    label = stringResource(R.string.lib_detail_3d_sbs_option),
                    sub = null,
                    lead = null,
                    selected = selectedFormat == StereoSourceFormat.SBS,
                    subDanger = false,
                    onClick = { onSave(overrides.copy(sourceFormat = StereoSourceFormat.SBS)) },
                )
                LibrarySheetCheckRow(
                    label = stringResource(R.string.lib_detail_3d_ou_option),
                    sub = null,
                    lead = null,
                    selected = selectedFormat == StereoSourceFormat.OU,
                    subDanger = false,
                    onClick = { onSave(overrides.copy(sourceFormat = StereoSourceFormat.OU)) },
                )
                LibrarySheetCheckRow(
                    label = stringResource(R.string.imm_lib_detail_180_option),
                    sub = null,
                    lead = null,
                    selected = selectedFormat == StereoSourceFormat.VR180,
                    subDanger = false,
                    onClick = { onSave(overrides.copy(sourceFormat = StereoSourceFormat.VR180)) },
                )
                LibrarySheetCheckRow(
                    label = stringResource(R.string.imm_lib_detail_360_option),
                    sub = null,
                    lead = null,
                    selected = selectedFormat == StereoSourceFormat.VR360,
                    subDanger = false,
                    onClick = { onSave(overrides.copy(sourceFormat = StereoSourceFormat.VR360)) },
                )
            }
            if (!selectedFormat.isImmersive) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.lib_detail_3d_strength_short),
                        style = WallType.Body.copy(fontWeight = FontWeight.Medium),
                        color = Wall.Text,
                    )
                    SegmentedControl(
                        options = strengthOptions,
                        selected = selectedStrength,
                        onSelect = { str ->
                            val nextStrength = if (str == globalDefaultStrength && overrides.strength != null) null else str
                            onSave(overrides.copy(strength = nextStrength))
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun TitleMoreSheet(
    isWatched: Boolean,
    canDismissUpNext: Boolean,
    onToggleWatched: (Boolean) -> Unit,
    onDismissUpNext: () -> Unit,
    onFixMatch: () -> Unit,
    onAdjustEpisode: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    LibraryModalSheet(
        title = stringResource(R.string.lib_detail_more_title),
        onDismiss = onDismiss,
    ) { firstItemFocus ->
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LibrarySheetCheckRow(
                label = stringResource(if (isWatched) R.string.lib_detail_mark_unwatched else R.string.lib_detail_mark_watched),
                sub = null,
                lead = WallIcons.Check,
                selected = false,
                subDanger = false,
                modifier = Modifier.focusRequester(firstItemFocus),
                onClick = { onToggleWatched(!isWatched) },
            )
            if (canDismissUpNext) {
                LibrarySheetCheckRow(
                    label = stringResource(R.string.lib_detail_remove_upnext),
                    sub = null,
                    lead = WallIcons.Close,
                    selected = false,
                    subDanger = false,
                    onClick = onDismissUpNext,
                )
            }
            LibrarySheetCheckRow(
                label = stringResource(R.string.fix_match_action),
                sub = null,
                lead = WallIcons.Search,
                selected = false,
                subDanger = false,
                onClick = onFixMatch,
            )
            if (onAdjustEpisode != null) {
                LibrarySheetCheckRow(
                    label = stringResource(R.string.fix_match_ep_action),
                    sub = null,
                    lead = WallIcons.Metadata,
                    selected = false,
                    subDanger = false,
                    onClick = onAdjustEpisode,
                )
            }
        }
    }
}

@Composable
private fun EpisodeMoreSheet(
    episode: ResolvedEpisode,
    onPlay: () -> Unit,
    onToggleWatched: (Boolean) -> Unit,
    onAdjustEpisode: () -> Unit,
    onFixMatch: () -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val sheetTitle = if (episode.episodeNumber > 0) {
        val code = if (episode.seasonNumber == 0) {
            stringResource(R.string.fix_match_ep_preview_special, episode.episodeNumber)
        } else {
            stringResource(R.string.fix_match_ep_preview, episode.seasonNumber, episode.episodeNumber)
        }
        episode.meta?.name?.takeIf { it.isNotBlank() }?.let { "$code · $it" } ?: code
    } else {
        cleanedOtherTitle(episode.file)
    }
    LibraryModalSheet(
        title = sheetTitle,
        subtitle = episode.file.fileName,
        onDismiss = onDismiss,
    ) { firstItemFocus ->
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LibrarySheetCheckRow(
                label = stringResource(if (episode.isResumable) R.string.lib_other_resume_now else R.string.lib_other_play_now),
                sub = null,
                lead = WallIcons.Play,
                selected = false,
                subDanger = false,
                modifier = Modifier.focusRequester(firstItemFocus),
                onClick = onPlay,
            )
            LibrarySheetCheckRow(
                label = stringResource(if (episode.isWatched) R.string.lib_detail_mark_unwatched else R.string.lib_detail_mark_watched),
                sub = null,
                lead = WallIcons.Check,
                selected = false,
                subDanger = false,
                onClick = { onToggleWatched(!episode.isWatched) },
            )
            LibrarySheetCheckRow(
                label = stringResource(R.string.fix_match_ep_action),
                sub = null,
                lead = WallIcons.Metadata,
                selected = false,
                subDanger = false,
                onClick = onAdjustEpisode,
            )
            LibrarySheetCheckRow(
                label = stringResource(R.string.fix_match_action),
                sub = null,
                lead = WallIcons.Search,
                selected = false,
                subDanger = false,
                onClick = onFixMatch,
            )
        }
    }
}

@Composable
private fun formatFileTechCompact(file: LibraryFileEntity): String {
    val hdr = when (file.hdr?.uppercase()) {
        "DV" -> stringResource(R.string.lib_detail_hdr_dv)
        null, "" -> null
        else -> file.hdr
    }
    return listOfNotNull(
        LibraryFormatting.resolutionLabel(file.height),
        hdr,
    ).joinToString(" ")
}

@Composable
private fun format3dSummary(overrides: VideoPaletteOverrides, globalDefaultStrength: DepthStrength): String {
    val fmt = overrides.sourceFormat
    if (fmt == StereoSourceFormat.VR180) return stringResource(R.string.imm_palette_source_180)
    if (fmt == StereoSourceFormat.VR360) return stringResource(R.string.imm_palette_source_360)
    val modeLabel = when (fmt) {
        StereoSourceFormat.SBS -> stringResource(R.string.lib_detail_3d_sbs)
        StereoSourceFormat.OU -> stringResource(R.string.lib_detail_3d_ou)
        StereoSourceFormat.AUTO, null -> stringResource(R.string.lib_detail_3d_mode_auto_short)
        else -> stringResource(R.string.lib_detail_3d_mode_auto_short)
    }
    val effectiveStrength = overrides.strength ?: globalDefaultStrength
    val strengthLabel = when (effectiveStrength) {
        DepthStrength.OFF -> stringResource(R.string.lib_detail_3d_off)
        DepthStrength.SOFT -> stringResource(R.string.settings_depth_soft)
        DepthStrength.STANDARD -> stringResource(R.string.settings_depth_standard)
        DepthStrength.STRONG -> stringResource(R.string.settings_depth_strong)
    }
    return "$modeLabel · $strengthLabel"
}

@Composable
private fun localizePersonJob(job: String?): String? = when (job?.trim()) {
    "Director" -> stringResource(R.string.lib_job_director)
    "Writer", "Screenplay" -> stringResource(R.string.lib_job_writer)
    "Creator" -> stringResource(R.string.lib_job_creator)
    "Producer" -> stringResource(R.string.lib_job_producer)
    "Executive Producer" -> stringResource(R.string.lib_job_exec_producer)
    "Director of Photography", "Cinematography" -> stringResource(R.string.lib_job_cinematography)
    "Original Music Composer", "Music" -> stringResource(R.string.lib_job_music)
    null, "" -> null
    else -> job
}

@Composable
private fun formatLibraryRating(rating: Float, provider: String?): String {
    val pluginName = MetadataPluginProvider.decodeProviderDisplayName(provider)
    return if (pluginName != null) {
        stringResource(R.string.lib_detail_plugin_rating, pluginName, rating)
    } else {
        stringResource(R.string.lib_detail_tmdb_rating, rating)
    }
}

@Composable
private fun localizeMetaSource(matchSource: String?, provider: String?): String {
    val pluginName = MetadataPluginProvider.decodeProviderDisplayName(provider)
    return when {
        matchSource == MatchSource.USER.name && pluginName != null ->
            stringResource(R.string.lib_detail_meta_user_plugin, pluginName)
        matchSource == MatchSource.USER.name -> stringResource(R.string.lib_detail_meta_user)
        matchSource == MatchSource.NFO.name || provider.equals("nfo", ignoreCase = true) ->
            stringResource(R.string.lib_detail_meta_nfo)
        matchSource == MatchSource.PLUGIN.name && pluginName != null -> pluginName
        matchSource == MatchSource.TMDB.name || provider.equals("tmdb", ignoreCase = true) ->
            stringResource(R.string.lib_detail_meta_tmdb)
        pluginName != null -> pluginName
        else -> stringResource(R.string.lib_detail_meta_filename)
    }
}
