package com.limelight.local.wall

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.limelight.R
import com.limelight.local.media.ActionChip
import com.limelight.local.media.Artworks
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.MediaSource
import com.limelight.local.media.ScopedActionKind
import com.limelight.local.media.ScopedBrowseOrSearchAction
import com.limelight.local.media.SourceKind
import com.limelight.local.media.WatchProgress
import com.limelight.local.plugin.PluginMediaSource
import com.limelight.local.stream.AndroidStringLookup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

/**
 * Movie & Series Detail screens strictly aligned with `design-opus/mockups/movie.html` and
 * `design-opus/mockups/series.html`:
 * - Movies / standalone videos: full-bleed backdrop, title, metadata, overview, Play/Resume/Restart,
 *   optional Favorite & Played toggles (gated by plugin manifest capabilities), progress strip, and
 *   bottom metadata cards.
 * - Series / multi-part items: 480dp backdrop, smart primary CTA ("继续播放 · 第 X 季第 Y 集"),
 *   season tabs with immediate visual switch + episode skeleton, lazily paginated horizontal episode
 *   cards with watched/in-progress/unwatched states.
 * - Folders continue routing to `GridScreen` via `WallNav.item(...)`.
 */
@Composable
fun DetailScreen(model: WallModel, nav: WallNav, page: Page.Detail) {
    val allSources by model.sources.collectAsState()
    val sourceVersions by model.sourceConfigVersions.collectAsState()
    val sourceVersion = sourceVersions[page.sourceId] ?: 0L
    val src = remember(allSources, page.sourceId, sourceVersion) {
        allSources.firstOrNull { it.source.id == page.sourceId }
            ?.takeIf { (it as? PluginMediaSource)?.isClosed != true }
    }
    val context = LocalContext.current
    val strings = remember(context) { AndroidStringLookup(context) }
    val scope = rememberCoroutineScope()

    var detailed by remember(page.sourceId, page.item.id) { mutableStateOf(page.item) }
    var resolvedFocusSeasonId by remember(page.sourceId, page.item.id, page.focusSeasonId) {
        mutableStateOf(page.focusSeasonId)
    }
    var resolvedFocusEpisodeId by remember(page.sourceId, page.item.id, page.focusEpisodeId) {
        mutableStateOf(page.focusEpisodeId)
    }
    var resolvedStrictFocus by remember(page.sourceId, page.item.id, page.focusEpisodeId) {
        mutableStateOf(!page.focusEpisodeId.isNullOrBlank())
    }
    var resolvedConcreteFallback by remember(page.sourceId, page.item.id) {
        mutableStateOf<Item?>(page.item.takeIf { !DetailStateLogic.isContainerEntry(it) })
    }
    var resolvedFallbackParentId by remember(page.sourceId, page.item.id) {
        mutableStateOf<String?>(null)
    }
    var resolvedFallbackSeasonId by remember(page.sourceId, page.item.id) {
        mutableStateOf<String?>(null)
    }
    var loadingDetail by remember(page.sourceId, page.item.id, src, sourceVersion) { mutableStateOf(src != null) }
    var detailError by remember(page.sourceId, page.item.id, src, sourceVersion) { mutableStateOf<Throwable?>(null) }
    var retryToken by remember(page.sourceId, page.item.id) { mutableIntStateOf(0) }
    var actionNotice by remember(page.sourceId, page.item.id) { mutableStateOf<String?>(null) }
    // A play on an SMB or WebDAV share that could not start is shown where the detail's own
    // errors are, with the source's 重试 / 检查设置 (as the library's detail does); 重试 plays it again
    var playAgain by remember(page.sourceId, page.item.id) { mutableStateOf<(() -> Unit)?>(null) }

    fun play(
        target: Item,
        startMs: Long,
        siblingQueue: List<Pair<String, String>> = emptyList(),
    ) {
        val s = src ?: return
        val inline = s.source.kind == SourceKind.SMB || s.source.kind == SourceKind.WEBDAV
        detailError = null
        playAgain = null
        nav.play(
            source = s,
            item = target,
            startMs = startMs,
            siblingQueue = siblingQueue,
            onError = if (!inline) null else { e ->
                detailError = e
                playAgain = { play(target, startMs, siblingQueue) }
            },
        )
    }

    fun retry() {
        val again = playAgain
        playAgain = null
        if (again != null) again() else retryToken++
    }

    LaunchedEffect(
        src,
        sourceVersion,
        page.item.id,
        page.focusSeasonId,
        page.focusEpisodeId,
        page.resolveEpisodeParent,
        retryToken,
    ) {
        if (src == null) {
            loadingDetail = false
            return@LaunchedEffect
        }
        loadingDetail = true
        detailError = null
        try {
            val resolved = DetailStateLogic.resolveDetailTarget(
                source = src,
                initialItem = page.item,
                requestedFocusSeasonId = page.focusSeasonId,
                requestedFocusEpisodeId = page.focusEpisodeId,
                resolveEpisodeParent = page.resolveEpisodeParent,
            )
            detailed = resolved.displayItem
            resolvedFocusSeasonId = resolved.focusSeasonId
            resolvedFocusEpisodeId = resolved.focusEpisodeId
            resolvedStrictFocus = resolved.strictConcreteFocus
            resolvedConcreteFallback = resolved.concreteFallbackItem
            resolvedFallbackParentId = resolved.fallbackParentId
            resolvedFallbackSeasonId = resolved.fallbackSeasonId
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            detailError = e
        } finally {
            loadingDetail = false
        }
    }

    val localFavoritePref by remember(model, page.sourceId, detailed.id) {
        model.observePluginItemFavorite(page.sourceId, detailed.id)
    }.collectAsState(initial = null)
    val effectiveFavorite = if (localFavoritePref != null) {
        localFavoritePref?.favoriteAt != null
    } else {
        detailed.favorite == true
    }
    val item = detailed.copy(favorite = effectiveFavorite)
    val canFavorite = remember(src) { src is PluginMediaSource }
    val canPlayed = remember(src) { DetailStateLogic.supportsPlayed(src) }
    var favoriteBusy by remember(page.sourceId, page.item.id) { mutableStateOf(false) }
    var playedBusy by remember(page.sourceId, page.item.id) { mutableStateOf(false) }

    fun toggleFavorite() {
        val activeSrc = src ?: return
        if (favoriteBusy) return
        val next = !effectiveFavorite
        favoriteBusy = true
        actionNotice = null
        detailed = detailed.copy(favorite = next)
        scope.launch {
            try {
                // Local-first persistence + best-effort plugin `setFavorite` sync (remote failure
                // never rolls back local favorite, per `docs/specs/09-infuse-home.md` P6).
                model.setPluginItemFavorite(activeSrc, item, next)
                actionNotice = context.getString(
                    if (next) R.string.detail_favorite_added else R.string.detail_favorite_removed,
                )
            } catch (e: CancellationException) {
                throw e
            } finally {
                favoriteBusy = false
            }
        }
    }

    fun togglePlayed() {
        val pluginSrc = src as? PluginMediaSource ?: return
        if (playedBusy) return
        val prev = item.played == true
        val prevProgressMs = item.progressMs
        val next = !prev
        playedBusy = true
        actionNotice = null
        detailed = item.copy(played = next, progressMs = if (next) null else prevProgressMs)
        scope.launch {
            try {
                detailed = DetailStateLogic.applyPlayedToggle(
                    item = item,
                    nextPlayed = next,
                    setRemotePlayed = { played -> pluginSrc.setPlayed(item.id, played) },
                    clearLocalProgress = { model.clearProgress(pluginSrc.source.id, item.id) },
                )
                actionNotice = context.getString(
                    if (next) R.string.detail_played_marked else R.string.detail_played_unmarked,
                )
            } catch (e: CancellationException) {
                detailed = item.copy(played = prev, progressMs = prevProgressMs)
                throw e
            } catch (e: Exception) {
                detailed = item.copy(played = prev, progressMs = prevProgressMs)
                actionNotice = SourceErrorDispatcher.dispatch(
                    error = e,
                    sourceKind = pluginSrc.source.kind,
                    sourceName = pluginSrc.source.name,
                    strings = strings,
                    needsPermissionReconfirm = model.needsPermissionReconfirm(pluginSrc),
                ).message
            } finally {
                playedBusy = false
            }
        }
    }

    CompositionLocalProvider(LocalMediaSource provides src) {
        if (DetailStateLogic.isSeriesLayout(item)) {
            SeriesDetailContent(
                item = item,
                source = src,
                model = model,
                nav = nav,
                loadingDetail = loadingDetail,
                detailError = detailError,
                actionNotice = actionNotice,
                canFavorite = canFavorite,
                canPlayed = canPlayed,
                favoriteBusy = favoriteBusy,
                playedBusy = playedBusy,
                onToggleFavorite = ::toggleFavorite,
                onTogglePlayed = ::togglePlayed,
                onRetryDetail = ::retry,
                onDismissError = {
                    detailError = null
                    playAgain = null
                },
                onPlay = ::play,
                strings = strings,
                sourceVersion = sourceVersion,
                focusSeasonId = resolvedFocusSeasonId,
                focusEpisodeId = resolvedFocusEpisodeId,
                strictFocus = resolvedStrictFocus,
                concreteFallbackItem = resolvedConcreteFallback,
            )
        } else {
            MovieDetailContent(
                item = item,
                source = src,
                model = model,
                nav = nav,
                loadingDetail = loadingDetail,
                detailError = detailError,
                actionNotice = actionNotice,
                canFavorite = canFavorite,
                canPlayed = canPlayed,
                favoriteBusy = favoriteBusy,
                playedBusy = playedBusy,
                onToggleFavorite = ::toggleFavorite,
                onTogglePlayed = ::togglePlayed,
                onRetryDetail = ::retry,
                onDismissError = {
                    detailError = null
                    playAgain = null
                },
                onPlay = { target, startMs -> play(target, startMs) },
                strings = strings,
                onOpenSeries = resolvedFallbackParentId?.let { parentId ->
                    {
                        if (src != null) {
                            nav.open(
                                Page.Detail(
                                    sourceId = src.source.id,
                                    item = Item(
                                        id = parentId,
                                        kind = ItemKind.SEASON,
                                        title = item.title,
                                    ),
                                    focusSeasonId = resolvedFallbackSeasonId,
                                    focusEpisodeId = item.id,
                                    resolveEpisodeParent = true,
                                ),
                            )
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun MovieDetailContent(
    item: Item,
    source: MediaSource?,
    model: WallModel,
    nav: WallNav,
    loadingDetail: Boolean,
    detailError: Throwable?,
    actionNotice: String?,
    canFavorite: Boolean,
    canPlayed: Boolean,
    favoriteBusy: Boolean,
    playedBusy: Boolean,
    onToggleFavorite: () -> Unit,
    onTogglePlayed: () -> Unit,
    onRetryDetail: () -> Unit,
    onDismissError: () -> Unit,
    onPlay: (Item, Long) -> Unit,
    strings: AndroidStringLookup,
    onOpenSeries: (() -> Unit)? = null,
) {
    val localProgress by remember(source?.source?.id, item.id) {
        model.progress(source?.source?.id.orEmpty(), item.id)
    }.collectAsState(null)
    val watchState = remember(item, localProgress) {
        DetailStateLogic.computeWatchState(item, localProgress)
    }
    val inProgress = watchState as? WatchState.InProgress
    val metaText = remember(item, source?.source?.name) {
        DetailStateLogic.formatMovieMeta(item, source?.source?.name, strings)
    }
    val infoCards = remember(item, source?.source?.name) {
        DetailStateLogic.buildMovieInfoCards(item, source?.source?.name, strings)
    }

    Box(Modifier.fillMaxSize().background(Wall.Bg)) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 72.dp),
        ) {
            item("plugin-movie-hero") {
                Box(Modifier.fillMaxWidth().heightIn(min = 660.dp)) {
                    ArtBox(
                        art = item.backdrop ?: item.poster ?: item.thumb,
                        seed = item.title,
                        size = Artworks.Size.BACKDROP,
                        modifier = Modifier.matchParentSize(),
                    ) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.horizontalGradient(
                                        0f to Wall.Bg.copy(alpha = 0.88f),
                                        0.34f to Wall.Bg.copy(alpha = 0.62f),
                                        0.66f to Color.Transparent,
                                    ),
                                ),
                        )
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .fillMaxHeight(0.5f)
                                .background(Brush.verticalGradient(listOf(Color.Transparent, Wall.Bg))),
                        )
                    }

                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = Wall.Margin, end = Wall.Margin, top = 132.dp, bottom = 28.dp),
                    ) {
                        Column(Modifier.width(740.dp)) {
                            Text(
                                item.title,
                                style = WallType.Display,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (metaText.isNotEmpty()) {
                                Text(
                                    metaText,
                                    style = WallType.Caption,
                                    color = Wall.Text2,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 14.dp),
                                )
                            }
                            item.overview?.takeIf { it.isNotBlank() }?.let { overview ->
                                Text(
                                    overview,
                                    style = WallType.Body,
                                    color = Color(0xFFC4C6CB),
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 14.dp),
                                )
                            }

                            if (source == null) {
                                Box(Modifier.padding(top = 32.dp)) {
                                    Notice(stringResource(R.string.library_source_missing))
                                }
                            } else {
                                Row(
                                    Modifier.padding(top = 32.dp),
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (loadingDetail && detailError == null) {
                                        WallButton(
                                            text = stringResource(R.string.detail_preparing),
                                            onClick = {},
                                            kind = ButtonKind.Primary,
                                            enabled = false,
                                        )
                                    } else if (inProgress != null) {
                                        WallButton(
                                            text = stringResource(R.string.home_action_resume),
                                            onClick = { onPlay(item, inProgress.positionMs) },
                                            icon = WallIcons.Play,
                                            kind = ButtonKind.Primary,
                                        )
                                        WallButton(
                                            text = stringResource(R.string.detail_restart),
                                            onClick = { onPlay(item, 0L) },
                                            icon = WallIcons.Restart,
                                        )
                                    } else {
                                        WallButton(
                                            text = stringResource(R.string.home_action_play),
                                            onClick = { onPlay(item, 0L) },
                                            icon = WallIcons.Play,
                                            kind = ButtonKind.Primary,
                                        )
                                    }

                                    if (onOpenSeries != null && !loadingDetail) {
                                        WallButton(
                                            text = stringResource(R.string.detail_open_series),
                                            onClick = onOpenSeries,
                                            kind = ButtonKind.Plain,
                                        )
                                    }

                                    if (canFavorite) {
                                        FavoriteButton(
                                            favorited = item.favorite == true,
                                            enabled = !favoriteBusy,
                                            onClick = onToggleFavorite,
                                        )
                                    }
                                    if (canPlayed) {
                                        val isPlayed = item.played == true || watchState is WatchState.Watched
                                        WallButton(
                                            text = stringResource(if (isPlayed) R.string.detail_marked_played else R.string.detail_mark_played),
                                            onClick = onTogglePlayed,
                                            icon = WallIcons.Check,
                                            kind = if (isPlayed) ButtonKind.Plain else ButtonKind.Ghost,
                                            small = true,
                                            enabled = !playedBusy,
                                        )
                                    }
                                }
                            }

                            if (inProgress != null) {
                                Row(
                                    Modifier.padding(top = 22.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    Box(
                                        Modifier
                                            .width(200.dp)
                                            .height(6.dp)
                                            .clip(RoundedCornerShape(3.dp))
                                            .background(Color.White.copy(alpha = 0.22f)),
                                    ) {
                                        Box(
                                            Modifier
                                                .fillMaxHeight()
                                                .fillMaxWidth(inProgress.fraction)
                                                .clip(RoundedCornerShape(3.dp))
                                                .background(Wall.Accent),
                                        )
                                    }
                                    Text(
                                        stringResource(R.string.home_hero_remaining_min, minutesLeft(inProgress.remainingMs)),
                                        style = WallType.Caption,
                                        color = Wall.Text2,
                                    )
                                }
                            }

                            if (detailError != null && source != null) {
                                val presentation = rememberErrorPresentation(
                                    error = detailError,
                                    source = source,
                                    needsPermissionReconfirm = model.needsPermissionReconfirm(source),
                                )
                                Row(
                                    Modifier.padding(top = 20.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    Notice(presentation.message, danger = presentation.danger)
                                    SourceErrorActionButtons(
                                        presentation = presentation,
                                        source = source,
                                        nav = nav,
                                        onRetry = onRetryDetail,
                                        onDismiss = onDismissError,
                                        small = true,
                                        primaryAsWhite = false,
                                    )
                                }
                            } else if (actionNotice != null) {
                                Box(Modifier.padding(top = 18.dp)) {
                                    Notice(actionNotice, icon = WallIcons.Check, danger = false)
                                }
                            }
                        }

                        Spacer(Modifier.height(48.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            if (loadingDetail && infoCards.size <= 1) {
                                repeat(4) {
                                    Skeleton(Modifier.weight(1f).height(96.dp), Wall.Radius)
                                }
                            } else {
                                for ((label, value) in infoCards) {
                                    Column(
                                        Modifier
                                            .weight(1f)
                                            .height(96.dp)
                                            .clip(RoundedCornerShape(Wall.Radius))
                                            .background(Color.White.copy(alpha = 0.08f))
                                            .padding(horizontal = 22.dp),
                                        verticalArrangement = Arrangement.Center,
                                    ) {
                                        Text(label, style = WallType.Caption, color = Wall.Text2, maxLines = 1)
                                        Text(
                                            value,
                                            style = WallType.Label,
                                            color = Wall.Text,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(top = 2.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (source != null) {
                item("plugin-movie-discovery") {
                    DetailDiscoverySections(
                        item = item,
                        source = source,
                        nav = nav,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            }
        }

        Box(Modifier.offset(64.dp, 32.dp)) {
            RoundButton(WallIcons.ChevL, { nav.back() }, filled = true)
        }
    }
}

@Composable
private fun SeriesDetailContent(
    item: Item,
    source: MediaSource?,
    model: WallModel,
    nav: WallNav,
    loadingDetail: Boolean,
    detailError: Throwable?,
    actionNotice: String?,
    canFavorite: Boolean,
    canPlayed: Boolean,
    favoriteBusy: Boolean,
    playedBusy: Boolean,
    onToggleFavorite: () -> Unit,
    onTogglePlayed: () -> Unit,
    onRetryDetail: () -> Unit,
    onDismissError: () -> Unit,
    onPlay: (Item, Long, List<Pair<String, String>>) -> Unit,
    strings: AndroidStringLookup,
    sourceVersion: Long = 0L,
    focusSeasonId: String? = null,
    focusEpisodeId: String? = null,
    strictFocus: Boolean = false,
    concreteFallbackItem: Item? = null,
) {
    val seasons = remember(item.seasons) { DetailStateLogic.orderSeasons(item.seasons) }
    val hasSeasons = seasons.isNotEmpty()
    val scope = rememberCoroutineScope()
    val localProgressNullable by remember(source?.source?.id) {
        model.progressMapForSource(source?.source?.id.orEmpty())
    }.collectAsState(null)
    val localProgress = localProgressNullable.orEmpty()

    var selectedSeasonId by remember(item.id, source, sourceVersion) {
        mutableStateOf(DetailStateLogic.defaultSeason(seasons)?.id ?: SERIES_DIRECT_SEASON_ID)
    }
    var userSelectedSeason by remember(item.id, source, sourceVersion) { mutableStateOf(false) }
    var userSelectedEpisodeId by remember(item.id, source, sourceVersion) { mutableStateOf<String?>(null) }
    var userInteracted by remember(item.id, source, sourceVersion) { mutableStateOf(false) }
    var initialResolution by remember(item.id, source, sourceVersion) { mutableStateOf<SeriesInitialResolution?>(null) }

    // Cache one SeasonEpisodeLoader per season via SeriesLoaderCoordinator (#8):
    // keyed on source identity + sourceVersion so source edits immediately retire old loaders.
    val coordinator = remember(source, sourceVersion, item.id) {
        source?.let { SeriesLoaderCoordinator(it) }
    }
    val pageStates = remember(source, sourceVersion, item.id) { mutableStateMapOf<String, SeasonEpisodePageState>() }
    var episodeRetryToken by remember(item.id, source, sourceVersion) { mutableIntStateOf(0) }

    suspend fun ensureSeasonEpisodesLoaded(seasonId: String): List<Item> {
        val coord = coordinator ?: return emptyList()
        val loader = coord.loaderFor(
            seasonId = seasonId,
            hasSeasons = true,
            loadingDetail = false,
            preloadedEpisodes = emptyList(),
        ) ?: return emptyList()
        pageStates[seasonId] = loader.state
        if (!loader.state.loadedOnce && loader.state.nextPage != null) {
            pageStates[seasonId] = loader.state.copy(loading = true, error = null)
            try {
                loader.ensureLoaded()
            } finally {
                // Always write back loader.state even on cancellation so loading never sticks at true (#3)
                pageStates[seasonId] = loader.state
            }
        }
        return loader.state.items
    }

    suspend fun loadMoreSeasonEpisodes(seasonId: String): List<Item> {
        val loader = coordinator?.existingLoader(seasonId) ?: return emptyList()
        if (loader.state.nextPage == null) return loader.state.items
        pageStates[seasonId] = loader.state.copy(loading = true, error = null)
        try {
            loader.loadNextPage()
        } finally {
            pageStates[seasonId] = loader.state
        }
        return loader.state.items
    }

    // Cross-season initial default season & play target (#3, #5, #10):
    // matches only parentId hitting this series within a 2s overall timeout, skips Specials by default,
    // and shares mutex-serialized loader.ensureLoaded() so concurrent effects never observe empty items.
    LaunchedEffect(source, sourceVersion, item.id, seasons, loadingDetail, localProgressNullable, focusSeasonId, focusEpisodeId, strictFocus) {
        if (source == null || loadingDetail) return@LaunchedEffect
        if (!hasSeasons) {
            selectedSeasonId = SERIES_DIRECT_SEASON_ID
            initialResolution = null
            return@LaunchedEffect
        }
        val progressMap = localProgressNullable ?: return@LaunchedEffect
        val fallbackSeasonId = DetailStateLogic.defaultSeason(seasons)?.id ?: seasons.first().id
        if (seasons.none { it.id == selectedSeasonId }) {
            selectedSeasonId = fallbackSeasonId
        }
        val resolved = DetailStateLogic.resolveInitialSeriesSeasonAndTarget(
            source = source,
            seasons = seasons,
            localProgress = progressMap,
            loadSeasonEpisodes = { sid -> ensureSeasonEpisodesLoaded(sid) },
            loadMoreInSeason = { sid -> loadMoreSeasonEpisodes(sid) },
            knownParentIds = model.knownParentIdsForSource(source.source.id),
            focusSeasonId = focusSeasonId,
            focusEpisodeId = focusEpisodeId,
            strictFocus = strictFocus,
            concreteFallbackItem = concreteFallbackItem,
        )
        initialResolution = resolved
        if (resolved != null && !userSelectedSeason && !userInteracted) {
            selectedSeasonId = resolved.seasonId
        }
    }

    val activeSeasonIndex = remember(seasons, selectedSeasonId) {
        seasons.indexOfFirst { it.id == selectedSeasonId }.takeIf { it >= 0 }
    }
    val activeSeasonNumber = remember(seasons, activeSeasonIndex) {
        activeSeasonIndex?.let { idx -> DetailStateLogic.seasonNumberFor(seasons, idx) }
    }

    val directEpisodeIds = remember(item.episodes) { item.episodes.map { it.id } }
    LaunchedEffect(source, sourceVersion, selectedSeasonId, hasSeasons, loadingDetail, directEpisodeIds, episodeRetryToken) {
        val coord = coordinator ?: return@LaunchedEffect
        if (loadingDetail) return@LaunchedEffect
        val key = if (hasSeasons) selectedSeasonId else SERIES_DIRECT_SEASON_ID
        val loader = coord.loaderFor(
            seasonId = key,
            hasSeasons = hasSeasons,
            loadingDetail = false,
            preloadedEpisodes = if (!hasSeasons) item.episodes else emptyList(),
        ) ?: return@LaunchedEffect
        pageStates[key] = loader.state
        if (!loader.state.loadedOnce && loader.state.nextPage != null) {
            pageStates[key] = loader.state.copy(loading = true, error = null)
            try {
                loader.ensureLoaded()
            } finally {
                pageStates[key] = loader.state
            }
        }
    }

    val activeKey = if (hasSeasons) selectedSeasonId else SERIES_DIRECT_SEASON_ID
    val activeState = pageStates[activeKey] ?: SeasonEpisodePageState(loading = source != null)
    val episodes = activeState.items

    val activeExplicitFocusId = remember(
        userSelectedEpisodeId,
        userInteracted,
        hasSeasons,
        userSelectedSeason,
        focusSeasonId,
        focusEpisodeId,
        activeKey,
    ) {
        when {
            !userSelectedEpisodeId.isNullOrBlank() -> userSelectedEpisodeId
            userSelectedSeason || userInteracted || focusEpisodeId.isNullOrBlank() -> null
            !hasSeasons || focusSeasonId == null || focusSeasonId == activeKey -> focusEpisodeId
            else -> null
        }
    }

    val strictEntryActive = remember(userInteracted, userSelectedSeason, userSelectedEpisodeId, strictFocus, focusEpisodeId) {
        !userInteracted && !userSelectedSeason && userSelectedEpisodeId == null && strictFocus && !focusEpisodeId.isNullOrBlank()
    }

    val playTarget = remember(
        activeKey,
        activeSeasonNumber,
        episodes,
        localProgress,
        initialResolution,
        activeExplicitFocusId,
        strictEntryActive,
        concreteFallbackItem,
        userInteracted,
        userSelectedEpisodeId,
    ) {
        if (!userSelectedEpisodeId.isNullOrBlank()) {
            DetailStateLogic.pickPlayTarget(
                seasonNumber = activeSeasonNumber,
                episodes = episodes,
                localProgress = localProgress,
                explicitFocusEpisodeId = userSelectedEpisodeId,
                allowFallbackWhenFocusMissing = true,
            )
        } else {
            val res = initialResolution
            if (!userInteracted && hasSeasons && res != null && res.seasonId == activeKey) {
                if (res.target != null || res.focusMissing) {
                    res.target
                } else {
                    DetailStateLogic.pickPlayTarget(
                        seasonNumber = activeSeasonNumber,
                        episodes = episodes,
                        localProgress = localProgress,
                        explicitFocusEpisodeId = activeExplicitFocusId,
                        allowFallbackWhenFocusMissing = !strictEntryActive,
                        concreteFallbackItem = concreteFallbackItem,
                    )
                }
            } else {
                DetailStateLogic.pickPlayTarget(
                    seasonNumber = activeSeasonNumber,
                    episodes = episodes,
                    localProgress = localProgress,
                    explicitFocusEpisodeId = activeExplicitFocusId,
                    allowFallbackWhenFocusMissing = !strictEntryActive,
                    concreteFallbackItem = concreteFallbackItem,
                )
            }
        }
    }
    val missingFocusedEpisode = strictEntryActive && !loadingDetail && !activeState.loading && playTarget == null
    val episodeRowState = rememberLazyListState()

    // One-shot auto-scroll per season (or explicit Search episode focus): never re-scrolls
    // when watch progress updates change `playTarget` on the same season (series.html).
    // Waits for local Room watch progress even on seasonless series so initial scroll uses real progress.
    val autoScrollController = remember(item.id) { SeriesAutoScrollController() }
    val readyForInitialScroll = DetailStateLogic.isReadyForInitialSeriesScroll(
        loadingDetail = loadingDetail,
        hasSeasons = hasSeasons,
        hasInitialResolution = initialResolution != null,
        localProgressLoaded = localProgressNullable != null,
    )
    LaunchedEffect(activeKey, episodes.size, readyForInitialScroll, activeExplicitFocusId) {
        val targetIdx = autoScrollController.consumeScrollTargetIndex(
            seasonKey = activeKey,
            episodes = episodes,
            targetEpisodeId = playTarget?.episode?.id,
            explicitFocusEpisodeId = activeExplicitFocusId,
            readyForInitialScroll = readyForInitialScroll,
        )
        if (targetIdx != null) {
            episodeRowState.scrollToItem(targetIdx)
        }
    }

    // Lazy pagination trigger as user scrolls near the right end of the episode strip
    val nearEnd by remember(episodeRowState) {
        derivedStateOf {
            val last = episodeRowState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            val total = episodeRowState.layoutInfo.totalItemsCount
            total > 0 && last >= total - 3
        }
    }
    LaunchedEffect(activeKey, source, sourceVersion, coordinator) {
        snapshotFlow {
            val st = pageStates[activeKey]
            if (nearEnd && st != null && st.nextPage != null && !st.loading && st.error == null && st.items.isNotEmpty()) {
                st.items.size
            } else {
                -1
            }
        }.filter { it >= 0 }.collect {
            val loader = coordinator?.existingLoader(activeKey) ?: return@collect
            pageStates[activeKey] = loader.state.copy(loading = true, error = null)
            try {
                loader.loadNextPage()
            } finally {
                pageStates[activeKey] = loader.state
            }
        }
    }

    val metaText = remember(item, seasons, source?.source?.name) {
        DetailStateLogic.formatSeriesMeta(item, DetailStateLogic.regularSeasonCount(seasons), source?.source?.name, strings)
    }

    var reverseOrder by remember(item.id, activeKey) { mutableStateOf(false) }
    var showAllEpisodesSheet by remember { mutableStateOf(false) }
    val uniqueEpisodes = remember(episodes) { episodes.distinctBy { it.id } }
    val displayedEpisodes = remember(uniqueEpisodes, reverseOrder) {
        if (reverseOrder) uniqueEpisodes.reversed() else uniqueEpisodes
    }
    val activeRangeIdx by remember(episodeRowState, displayedEpisodes.size) {
        derivedStateOf {
            (episodeRowState.firstVisibleItemIndex / EPISODE_RANGE_CHUNK_SIZE).coerceAtLeast(0)
        }
    }
    val siblingQueue = remember(uniqueEpisodes) {
        uniqueEpisodes.map { it.id to it.title }
    }
    val context = LocalContext.current

    LibraryModalFocusHost(
        hasOpenSheet = showAllEpisodesSheet,
        modifier = Modifier.fillMaxSize().background(Wall.Bg),
        content = {
            Box(Modifier.fillMaxSize()) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 72.dp),
                ) {
                    item("plugin-series-hero") {
                        Box(Modifier.fillMaxWidth().heightIn(min = 396.dp)) {
                            ArtBox(
                                art = item.backdrop ?: item.poster ?: item.thumb,
                                seed = item.title,
                                size = Artworks.Size.BACKDROP,
                                modifier = Modifier.fillMaxWidth().height(440.dp),
                            ) {
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .background(
                                            Brush.horizontalGradient(
                                                0f to Wall.Bg.copy(alpha = 0.88f),
                                                0.34f to Wall.Bg.copy(alpha = 0.62f),
                                                0.66f to Color.Transparent,
                                            ),
                                        ),
                                )
                                Box(
                                    Modifier
                                        .align(Alignment.BottomCenter)
                                        .fillMaxWidth()
                                        .fillMaxHeight(0.6f)
                                        .background(Brush.verticalGradient(listOf(Color.Transparent, Wall.Bg))),
                                )
                            }

                            val headerHasNotice = (detailError != null && source != null) || actionNotice != null
                            Column(
                                Modifier
                                    .padding(start = Wall.Margin, end = Wall.Margin, top = 112.dp, bottom = 12.dp)
                                    .width(860.dp),
                            ) {
                                Text(
                                    item.title,
                                    style = WallType.Display,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (metaText.isNotEmpty()) {
                                    Text(
                                        metaText,
                                        style = WallType.Caption,
                                        color = Wall.Text2,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 12.dp),
                                    )
                                }
                                item.overview?.takeIf { it.isNotBlank() }?.let { overview ->
                                    Text(
                                        overview,
                                        style = WallType.Body,
                                        color = Color(0xFFC4C6CB),
                                        maxLines = if (headerHasNotice) 1 else 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 12.dp),
                                    )
                                }

                                if (source == null) {
                                    Box(Modifier.padding(top = 26.dp)) {
                                        Notice(stringResource(R.string.library_source_missing))
                                    }
                                } else {
                                    Row(
                                        Modifier.padding(top = 26.dp),
                                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        val primaryText = playTarget?.let {
                                            DetailStateLogic.formatPrimarySeriesButton(it, hasSeasons, strings)
                                        } ?: stringResource(if (loadingDetail) R.string.detail_preparing else R.string.home_action_play)

                                        WallButton(
                                            text = primaryText,
                                            onClick = {
                                                val target = playTarget ?: return@WallButton
                                                val epWithParent = if (hasSeasons && target.episode.parentId.isNullOrBlank()) {
                                                    target.episode.copy(parentId = selectedSeasonId)
                                                } else {
                                                    target.episode
                                                }
                                                onPlay(epWithParent, target.resumePositionMs, siblingQueue)
                                            },
                                            icon = WallIcons.Play,
                                            kind = ButtonKind.Primary,
                                            enabled = playTarget != null,
                                        )

                                        if (canFavorite) {
                                            FavoriteButton(
                                                favorited = item.favorite == true,
                                                enabled = !favoriteBusy,
                                                onClick = onToggleFavorite,
                                            )
                                        }
                                        if (canPlayed) {
                                            val isPlayed = item.played == true
                                            WallButton(
                                                text = stringResource(if (isPlayed) R.string.detail_marked_played else R.string.detail_mark_played),
                                                onClick = onTogglePlayed,
                                                icon = WallIcons.Check,
                                                kind = if (isPlayed) ButtonKind.Plain else ButtonKind.Ghost,
                                                small = true,
                                                enabled = !playedBusy,
                                            )
                                        }
                                    }
                                }

                                if (detailError != null && source != null) {
                                    val presentation = rememberErrorPresentation(
                                        error = detailError,
                                        source = source,
                                        needsPermissionReconfirm = model.needsPermissionReconfirm(source),
                                    )
                                    Row(
                                        Modifier.padding(top = 16.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    ) {
                                        Notice(presentation.message, danger = presentation.danger)
                                        SourceErrorActionButtons(
                                            presentation = presentation,
                                            source = source,
                                            nav = nav,
                                            onRetry = onRetryDetail,
                                            onDismiss = onDismissError,
                                            small = true,
                                            primaryAsWhite = false,
                                        )
                                    }
                                } else if (missingFocusedEpisode) {
                                    Box(Modifier.padding(top = 14.dp)) {
                                        Notice(stringResource(R.string.detail_episode_not_found_reselect), danger = false)
                                    }
                                } else if (actionNotice != null) {
                                    Box(Modifier.padding(top = 14.dp)) {
                                        Notice(actionNotice, icon = WallIcons.Check, danger = false)
                                    }
                                }
                            }
                        }
                    }

                    item("plugin-series-seasons") {
                        LazyRow(
                            Modifier.fillMaxWidth().padding(top = 8.dp),
                            contentPadding = PaddingValues(horizontal = 38.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (hasSeasons) {
                                itemsIndexed(seasons.distinctBy { it.id }, key = { _, s -> s.id }) { idx, season ->
                                    val label = DetailStateLogic.formatSeasonTabLabel(seasons, idx, strings)
                                    SeasonTabChip(
                                        label = label,
                                        selected = season.id == selectedSeasonId,
                                        onClick = {
                                            if (selectedSeasonId != season.id) {
                                                userSelectedSeason = true
                                                userInteracted = true
                                                userSelectedEpisodeId = null
                                                selectedSeasonId = season.id
                                            }
                                        },
                                    )
                                }
                            } else {
                                item("parts") {
                                    SeasonTabChip(
                                        label = stringResource(R.string.series_parts_tab),
                                        selected = true,
                                        onClick = {},
                                    )
                                }
                            }
                        }
                    }

                    if (displayedEpisodes.size > 6) {
                        item("plugin-series-ep-range") {
                            EpisodeRangeAndOrderBar(
                                totalEpisodes = displayedEpisodes.size,
                                activeRangeIndex = activeRangeIdx,
                                reversed = reverseOrder,
                                onJumpToRange = { chunkIdx ->
                                    scope.launch {
                                        episodeRowState.animateScrollToItem(
                                            (chunkIdx * EPISODE_RANGE_CHUNK_SIZE).coerceIn(0, (displayedEpisodes.size - 1).coerceAtLeast(0)),
                                        )
                                    }
                                },
                                onToggleOrder = {
                                    reverseOrder = !reverseOrder
                                    scope.launch { episodeRowState.scrollToItem(0) }
                                },
                                onOpenAllEpisodes = { showAllEpisodesSheet = true },
                                modifier = Modifier.padding(start = Wall.Margin, end = Wall.Margin, top = 10.dp),
                            )
                        }
                    }

                    item("plugin-series-episodes") {
                        Box(Modifier.fillMaxWidth().padding(top = 14.dp).heightIn(min = 240.dp)) {
                            val epErr = activeState.error
                            when {
                                source == null -> Unit
                                epErr != null && episodes.isEmpty() -> {
                                    val presentation = rememberErrorPresentation(
                                        error = epErr,
                                        source = source,
                                        needsPermissionReconfirm = model.needsPermissionReconfirm(source),
                                    )
                                    Row(
                                        Modifier.padding(horizontal = Wall.Margin, vertical = 28.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                                    ) {
                                        Notice(presentation.message, danger = presentation.danger)
                                        SourceErrorActionButtons(
                                            presentation = presentation,
                                            source = source,
                                            nav = nav,
                                            onRetry = {
                                                coordinator?.reset(activeKey)
                                                pageStates.remove(activeKey)
                                                episodeRetryToken++
                                            },
                                            small = true,
                                            primaryAsWhite = false,
                                        )
                                    }
                                }
                                episodes.isEmpty() && (activeState.loading || loadingDetail) -> {
                                    Row(
                                        Modifier.padding(horizontal = Wall.Margin),
                                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                                    ) {
                                        repeat(5) {
                                            Column(Modifier.width(264.dp)) {
                                                Skeleton(Modifier.fillMaxWidth().height(149.dp), Wall.RadiusPoster)
                                                Spacer(Modifier.height(16.dp))
                                                Skeleton(Modifier.size(160.dp, 26.dp), 12.dp)
                                            }
                                        }
                                    }
                                }
                                episodes.isEmpty() -> {
                                    Text(
                                        stringResource(R.string.series_episodes_empty),
                                        style = WallType.Body,
                                        color = Wall.Text2,
                                        modifier = Modifier.padding(horizontal = Wall.Margin, vertical = 28.dp),
                                    )
                                }
                                else -> {
                                    LazyRow(
                                        state = episodeRowState,
                                        flingBehavior = rememberSnapFlingBehavior(episodeRowState),
                                        contentPadding = PaddingValues(horizontal = Wall.Margin),
                                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                                    ) {
                                        itemsIndexed(displayedEpisodes, key = { _, ep -> ep.id }) { idx, ep ->
                                            val state = DetailStateLogic.computeWatchState(ep, localProgress[ep.id])
                                            val epNum = ep.index?.takeIf { it > 0 } ?: (idx + 1)
                                            val metaLabel = when (state) {
                                                WatchState.Watched -> stringResource(R.string.series_episode_watched)
                                                is WatchState.InProgress -> stringResource(
                                                    R.string.home_continue_left_min,
                                                    minutesLeft(state.remainingMs),
                                                )
                                                WatchState.Unwatched -> ep.durationMs?.takeIf { it > 0L }?.let { formatDuration(it) }.orEmpty()
                                            }
                                            EpisodeCard(
                                                indexNumber = epNum,
                                                title = ep.title,
                                                meta = metaLabel,
                                                art = ep.thumb ?: ep.backdrop ?: ep.poster ?: item.backdrop,
                                                progressFraction = (state as? WatchState.InProgress)?.fraction,
                                                watched = state == WatchState.Watched,
                                                selected = playTarget?.episode?.id == ep.id,
                                                onClick = {
                                                    userInteracted = true
                                                    userSelectedEpisodeId = ep.id
                                                    val startAt = (state as? WatchState.InProgress)?.positionMs ?: 0L
                                                    val epWithParent = if (hasSeasons && ep.parentId.isNullOrBlank()) {
                                                        ep.copy(parentId = selectedSeasonId)
                                                    } else {
                                                        ep
                                                    }
                                                    onPlay(epWithParent, startAt, siblingQueue)
                                                },
                                            )
                                        }
                                        if (activeState.loading && activeState.nextPage != null) {
                                            item("loading-more") {
                                                Column(Modifier.width(264.dp)) {
                                                    Skeleton(Modifier.fillMaxWidth().height(149.dp), Wall.RadiusPoster)
                                                    Spacer(Modifier.height(16.dp))
                                                    Skeleton(Modifier.size(140.dp, 26.dp), 12.dp)
                                                }
                                            }
                                        } else if (epErr != null && episodes.isNotEmpty()) {
                                            item("load-more-error") {
                                                EpisodePageRetryCard(
                                                    label = stringResource(R.string.series_episodes_page_error_retry),
                                                    onClick = {
                                                        val loader = coordinator?.existingLoader(activeKey) ?: return@EpisodePageRetryCard
                                                        scope.launch {
                                                            pageStates[activeKey] = loader.state.copy(loading = true, error = null)
                                                            try {
                                                                loader.loadNextPage()
                                                            } finally {
                                                                pageStates[activeKey] = loader.state
                                                            }
                                                        }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (source != null) {
                        item("plugin-series-discovery") {
                            DetailDiscoverySections(
                                item = item,
                                source = source,
                                nav = nav,
                                modifier = Modifier.padding(top = 24.dp),
                            )
                        }
                    }
                }

                Box(Modifier.offset(64.dp, 32.dp)) {
                    RoundButton(WallIcons.ChevL, { nav.back() }, filled = true)
                }
            }
        },
        modal = {
            if (showAllEpisodesSheet) {
                val entries = uniqueEpisodes.mapIndexed { idx, ep ->
                    val st = DetailStateLogic.computeWatchState(ep, localProgress[ep.id])
                    val epNum = ep.index?.takeIf { it > 0 } ?: (idx + 1)
                    val durText = ep.durationMs?.takeIf { it > 0L }?.let { formatDuration(it) }.orEmpty()
                    EpisodeGridEntry(
                        id = ep.id,
                        badge = formatEpisodeBadge(epNum, activeSeasonNumber),
                        title = ep.title,
                        subText = when (st) {
                            WatchState.Watched -> context.getString(R.string.series_episode_watched)
                            is WatchState.InProgress -> context.getString(
                                R.string.home_continue_left_min,
                                minutesLeft(st.remainingMs),
                            )
                            WatchState.Unwatched -> durText
                        },
                        watched = st == WatchState.Watched,
                        progressFraction = (st as? WatchState.InProgress)?.fraction,
                        onSelect = {
                            showAllEpisodesSheet = false
                            userInteracted = true
                            userSelectedEpisodeId = ep.id
                            val startAt = (st as? WatchState.InProgress)?.positionMs ?: 0L
                            val epWithParent = if (hasSeasons && ep.parentId.isNullOrBlank()) {
                                ep.copy(parentId = selectedSeasonId)
                            } else {
                                ep
                            }
                            onPlay(epWithParent, startAt, siblingQueue)
                        },
                    )
                }
                AllEpisodesGridSheet(
                    title = item.title,
                    entries = entries,
                    onDismiss = { showAllEpisodesSheet = false },
                )
            }
        },
    )
}

@Composable
private fun EpisodePageRetryCard(
    label: String,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(interaction)
    Column(Modifier.width(264.dp).ray(interaction, onClick)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(EpisodeCardShape)
                .background(if (hovered) Wall.FillHi else Wall.Surface),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(horizontal = 16.dp),
            ) {
                Icon(WallIcons.Refresh, null, Modifier.size(30.dp), tint = Wall.Danger)
                Text(label, style = WallType.Caption, color = Wall.Text, maxLines = 2)
            }
        }
    }
}

@Composable
private fun FavoriteButton(favorited: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(interaction)
    val scale by animateFloatAsState(
        if (hovered && enabled) 1.06f else 1f,
        tween(120, easing = Wall.Ease),
        label = "fav-btn",
    )
    Box(
        Modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else 0.45f
            }
            .size(64.dp)
            .clip(CircleShape)
            .background(if (hovered && enabled) Wall.FillHi else if (favorited) Wall.Sel else Wall.Fill)
            .then(if (enabled) Modifier.ray(interaction, onClick) else Modifier),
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
private fun SeasonTabChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(interaction)
    val bg = when {
        selected -> Wall.Sel
        hovered -> Wall.Fill
        else -> Color.Transparent
    }
    Box(
        Modifier
            .height(60.dp)
            .clip(RoundedCornerShape(30.dp))
            .background(bg)
            .ray(interaction, onClick)
            .padding(horizontal = 26.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = WallType.Label.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
            color = if (selected || hovered) Wall.Text else Wall.Text2,
            maxLines = 1,
        )
    }
}

private val EpisodeCardShape = RoundedCornerShape(Wall.RadiusPoster)

@Composable
private fun EpisodeCard(
    indexNumber: Int,
    title: String,
    meta: String,
    art: com.limelight.local.media.Artwork?,
    progressFraction: Float?,
    watched: Boolean = false,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(interaction)
    val scale by animateFloatAsState(
        if (hovered) 1.06f else 1f,
        tween(140, easing = Wall.Ease),
        label = "ep-card",
    )
    val badge = remember(indexNumber) { formatEpisodeBadge(indexNumber) }
    Column(Modifier.width(264.dp).ray(interaction, onClick)) {
        ArtBox(
            art = art,
            seed = "$indexNumber-$title",
            size = Artworks.Size.CARD,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .zIndex(if (scale > 1f) 1f else 0f)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    shadowElevation = (scale - 1f) / 0.06f * 24.dp.toPx()
                    shape = EpisodeCardShape
                    clip = true
                }
                .then(
                    if (selected) {
                        Modifier.border(3.dp, Wall.Accent, EpisodeCardShape)
                    } else {
                        Modifier
                    },
                ),
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (selected) Wall.Accent else Color(0xC20E0F12))
                    .padding(horizontal = 9.dp, vertical = 4.dp),
            ) {
                Text(
                    text = badge,
                    style = WallType.Caption.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp),
                    color = if (selected) Color(0xFF0E0F12) else Wall.Text,
                    maxLines = 1,
                )
            }
            if (progressFraction != null) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(start = 14.dp, end = 14.dp, bottom = 12.dp)
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(Color(0x990E0F12)),
                ) {
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(progressFraction.coerceIn(0.02f, 1f))
                            .clip(RoundedCornerShape(3.dp))
                            .background(Wall.Accent),
                    )
                }
            } else if (watched) {
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp)
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(Color(0xB80E0F12)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(WallIcons.Check, null, Modifier.size(16.dp), tint = Wall.Accent)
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
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(Color(0xEBECECEE)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(WallIcons.Play, null, Modifier.size(28.dp).offset(x = 2.dp), tint = Wall.Bg)
                }
            }
        }
        // Two-line stacked title + separate meta line (Fix prevents 4-char truncation)
        Text(
            text = title,
            style = WallType.Caption.copy(fontSize = 21.sp, fontWeight = FontWeight.SemiBold, lineHeight = 26.sp),
            color = Wall.Text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 12.dp),
        )
        if (meta.isNotEmpty()) {
            Text(
                text = meta,
                style = WallType.Caption.copy(fontSize = 19.sp, lineHeight = 24.sp),
                color = Wall.Text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
    }
}

private fun executeDetailScopedAction(
    action: ScopedBrowseOrSearchAction?,
    fallbackQuery: String,
    source: MediaSource,
    nav: WallNav,
) {
    if (action != null) {
        when (action.kind) {
            ScopedActionKind.BROWSE -> {
                nav.open(
                    Page.Grid(
                        sourceId = source.source.id,
                        categoryId = action.categoryId ?: MediaSource.ROOT,
                        title = action.title?.takeIf { it.isNotBlank() } ?: fallbackQuery,
                        count = null,
                        initialQuery = action.query.orEmpty(),
                        initialSort = action.sort,
                        initialSelections = action.filters,
                    ),
                )
            }
            ScopedActionKind.SEARCH -> {
                nav.openSearchWith(
                    query = action.query?.takeIf { it.isNotBlank() } ?: fallbackQuery,
                    targetSourceId = source.source.id,
                    sort = action.sort,
                    filters = action.filters,
                )
            }
        }
    } else if (fallbackQuery.isNotBlank()) {
        nav.openSearchWith(
            query = fallbackQuery,
            targetSourceId = source.source.id,
        )
    }
}

/**
 * AnimeCatalogViewer-inspired discovery rows below the fold on plugin Detail screens (``):
 * - Clickable tags / genres (`Item.tags` or fallback `Item.genres`)
 * - Clickable cast / creators (`Item.people`)
 * - Clickable `Item.extra` fields (brand / series / studio)
 * - Related items horizontal poster strip (`Item.related`)
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailDiscoverySections(
    item: Item,
    source: MediaSource,
    nav: WallNav,
    modifier: Modifier = Modifier,
) {
    val chips = remember(item.tags, item.genres) {
        if (item.tags.isNotEmpty()) {
            item.tags
        } else {
            item.genres.filter { it.isNotBlank() }.map { ActionChip(label = it) }
        }
    }
    if (chips.isEmpty() && item.people.isEmpty() && item.extra.isEmpty() && item.related.isEmpty()) {
        return
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        if (chips.isNotEmpty()) {
            Column(
                modifier = Modifier.padding(horizontal = Wall.Margin),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SectionTitle(stringResource(R.string.detail_tags_title))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    for (chip in chips) {
                        CompactFilterPill(
                            text = chip.label,
                            onClick = {
                                executeDetailScopedAction(
                                    action = chip.action,
                                    fallbackQuery = chip.value ?: chip.label,
                                    source = source,
                                    nav = nav,
                                )
                            },
                        )
                    }
                }
            }
        }

        if (item.extra.isNotEmpty()) {
            Column(
                modifier = Modifier.padding(horizontal = Wall.Margin),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    for (field in item.extra) {
                        val labelText = "${field.label}: ${field.value}"
                        CompactFilterPill(
                            text = labelText,
                            selected = field.action != null,
                            onClick = {
                                executeDetailScopedAction(
                                    action = field.action,
                                    fallbackQuery = field.value,
                                    source = source,
                                    nav = nav,
                                )
                            },
                        )
                    }
                }
            }
        }

        if (item.people.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                SectionTitle(
                    text = stringResource(R.string.lib_detail_cast_title),
                    modifier = Modifier.padding(horizontal = Wall.Margin),
                )
                LazyRow(
                    contentPadding = PaddingValues(horizontal = Wall.Margin),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(item.people, key = { "${it.id ?: it.name}:${it.role.orEmpty()}" }) { person ->
                        val label = listOfNotNull(person.name, person.role?.takeIf { it.isNotBlank() }).joinToString(" · ")
                        CompactFilterPill(
                            text = label,
                            onClick = {
                                executeDetailScopedAction(
                                    action = person.action,
                                    fallbackQuery = person.name,
                                    source = source,
                                    nav = nav,
                                )
                            },
                        )
                    }
                }
            }
        }

        if (item.related.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                SectionTitle(
                    text = stringResource(R.string.detail_related_title),
                    modifier = Modifier.padding(horizontal = Wall.Margin),
                )
                LazyRow(
                    contentPadding = PaddingValues(horizontal = Wall.Margin),
                    horizontalArrangement = Arrangement.spacedBy(22.dp),
                ) {
                    items(item.related.distinctBy { it.id }, key = { "rel:${it.id}" }) { rel ->
                        Poster(
                            title = rel.title,
                            art = rel.poster ?: rel.thumb ?: rel.backdrop,
                            onClick = { nav.item(source, rel) },
                            width = 164.dp,
                            height = 246.dp,
                            badgeText = rel.badges.firstOrNull(),
                            metaLine = rel.year?.toString(),
                        )
                    }
                }
            }
        }
    }
}

private const val SERIES_DIRECT_SEASON_ID = "__direct_episodes__"
