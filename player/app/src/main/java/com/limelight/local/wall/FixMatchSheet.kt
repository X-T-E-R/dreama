package com.limelight.local.wall

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.limelight.R
import com.limelight.local.library.FixMatchApplyResult
import com.limelight.local.library.FixMatchBatchScope
import com.limelight.local.library.FixMatchCandidate
import com.limelight.local.library.FixMatchEpisodePreview
import com.limelight.local.library.FixMatchIdLookupResult
import com.limelight.local.library.FixMatchQueryHelper
import com.limelight.local.library.FixMatchSearchResult
import com.limelight.local.library.FixMatchUndoToken
import com.limelight.local.library.LibraryFileEntity
import com.limelight.local.library.MetaArtKind
import com.limelight.local.library.TitleEntity
import com.limelight.local.library.TitleKind
import com.limelight.local.library.TmdbClient
import com.limelight.local.library.TmdbSeasonDetail
import com.limelight.local.stream.PhoneInputServer
import com.limelight.local.stream.UserFacingError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Initial step when opening [FixMatchSheetHost]. */
enum class FixMatchInitialMode {
    SEARCH,
    EPISODE_NUMBER,
}

/** Floating 5-second Undo toast state (`fixmatch.html#done`). */
data class FixMatchUndoToastState(
    val id: Int,
    val message: String,
    val undoToken: FixMatchUndoToken,
    val switchedToTitleKey: String? = null,
    val backedOutFromDetail: Boolean = false,
)

private enum class FixMatchStep {
    SEARCH,
    BY_ID,
    SCOPE,
    EPISODE_NUMBER,
}

private sealed interface PendingBatchAction {
    data class ApplyCandidate(val candidate: FixMatchCandidate) : PendingBatchAction
    data object MarkOther : PendingBatchAction
}

internal const val FIX_MATCH_ID_DEBOUNCE_MS = 1_000L
internal const val FIX_MATCH_UNDO_TOAST_MS = 5_000L

/** Formats the bottom floating Undo toast copy matching `fixmatch.html#done`. */
fun formatFixMatchDoneMessage(
    context: android.content.Context,
    applied: FixMatchApplyResult.Applied,
): String = when {
    applied.undoToken.isEpisodeAdjust -> {
        val s = applied.adjustedSeason ?: 1
        val e = applied.adjustedEpisode ?: 1
        if (s == 0) context.getString(R.string.fix_match_done_ep_special, e)
        else context.getString(R.string.fix_match_done_ep, s, e)
    }
    applied.undoToken.isMarkedOther -> {
        if (applied.affectedCount > 1) {
            context.getString(R.string.fix_match_done_other_batch, applied.affectedCount)
        } else {
            context.getString(R.string.fix_match_done_other)
        }
    }
    applied.affectedCount > 1 -> {
        context.getString(R.string.fix_match_done_batch, applied.affectedCount, applied.displayTitle)
    }
    applied.displayYear != null -> {
        context.getString(R.string.fix_match_done_title_year, applied.displayTitle, applied.displayYear)
    }
    else -> {
        context.getString(R.string.fix_match_done_title, applied.displayTitle)
    }
}

/**
 * Production host wiring [FixMatchSheet] to [WallModel], TMDB search / direct ID lookup,
 * phone QR input (`PhoneInputSheet`), sibling batch confirmation, episode number adjustment,
 * and atomic undo token emission (`docs/specs/09-infuse-home.md` P5, `fixmatch.html`).
 */
@Composable
fun FixMatchSheetHost(
    model: WallModel,
    targetFile: LibraryFileEntity,
    currentTitle: TitleEntity? = null,
    initialMode: FixMatchInitialMode = FixMatchInitialMode.SEARCH,
    onOpenTmdbSettings: (() -> Unit)? = null,
    onApplied: (FixMatchApplyResult.Applied) -> Unit,
    onDismiss: () -> Unit,
) {
    val tmdbClient by model.tmdbClient.collectAsState()
    val seasonCache = remember(targetFile.titleKey) { HashMap<Int, TmdbSeasonDetail?>() }
    FixMatchSheet(
        targetFile = targetFile,
        currentTitle = currentTitle,
        sourceName = model.sourceDisplayName(targetFile.sourceId),
        sourceNameFor = { model.sourceDisplayName(it) },
        lanIp = model.streaming.localLanIp(),
        tmdbClient = tmdbClient,
        initialMode = initialMode,
        onSearch = { q, kind -> model.fixMatchSearch(q, kind) },
        onSearchStream = { q, kind -> model.fixMatchSearchFlow(q, kind) },
        onLookupById = { digits, kind -> model.fixMatchLookupById(digits, kind) },
        onFindBatchScope = { file -> model.fixMatchFindBatchScope(file) },
        onApplyCandidate = { file, cand, all -> model.fixMatchApply(file, cand, all) },
        onMarkOther = { file, all -> model.fixMatchMarkOther(file, all) },
        onPreviewEpisode = { file, s, e -> model.fixMatchPreviewEpisode(file, s, e, seasonCache) },
        onAdjustEpisode = { file, s, e -> model.fixMatchAdjustEpisode(file, s, e, seasonCache) },
        onRetryProbe = { model.retryTmdbNow() },
        onOpenTmdbSettings = onOpenTmdbSettings,
        onApplied = onApplied,
        onDismiss = onDismiss,
    )
}

/**
 * Self-contained Fix Match modal supporting all 6 spec states (`#default`, `#searching`, `#byid`,
 * `#scope`, `#epnum`, `#done` via [onApplied] + [FixMatchUndoBanner]). Parameterized by suspend
 * callbacks so Compose tests can drive every state deterministically without network calls.
 */
@Composable
internal fun FixMatchSheet(
    targetFile: LibraryFileEntity,
    currentTitle: TitleEntity? = null,
    sourceName: String,
    sourceNameFor: (String) -> String,
    lanIp: String? = null,
    tmdbClient: TmdbClient? = null,
    initialMode: FixMatchInitialMode = FixMatchInitialMode.SEARCH,
    idLookupDebounceMs: Long = FIX_MATCH_ID_DEBOUNCE_MS,
    onSearch: suspend (String, TitleKind) -> FixMatchSearchResult,
    onSearchStream: ((String, TitleKind) -> kotlinx.coroutines.flow.Flow<FixMatchSearchResult>)? = null,
    onLookupById: suspend (String, TitleKind) -> FixMatchIdLookupResult,
    onFindBatchScope: suspend (LibraryFileEntity) -> FixMatchBatchScope,
    onApplyCandidate: suspend (LibraryFileEntity, FixMatchCandidate, Boolean) -> FixMatchApplyResult,
    onMarkOther: suspend (LibraryFileEntity, Boolean) -> FixMatchApplyResult,
    onPreviewEpisode: suspend (LibraryFileEntity, Int, Int) -> FixMatchEpisodePreview,
    onAdjustEpisode: suspend (LibraryFileEntity, Int, Int) -> FixMatchApplyResult,
    onRetryProbe: (suspend () -> Unit)? = null,
    onOpenTmdbSettings: (() -> Unit)? = null,
    onApplied: (FixMatchApplyResult.Applied) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val canAdjustEpisode = remember(targetFile, currentTitle) {
        targetFile.titleKey != null && (
            currentTitle?.kind == TitleKind.SERIES.name ||
                targetFile.titleKey.startsWith("tmdb:tv:") ||
                targetFile.titleKey.startsWith("local:tv:") ||
                targetFile.titleKey.contains(":tv:") ||
                targetFile.season != null ||
                targetFile.episode != null
            )
    }

    var step by remember(targetFile.sourceId, targetFile.itemId, initialMode) {
        mutableStateOf(
            if (initialMode == FixMatchInitialMode.EPISODE_NUMBER && canAdjustEpisode) {
                FixMatchStep.EPISODE_NUMBER
            } else {
                FixMatchStep.SEARCH
            },
        )
    }
    var previousStepBeforeScope by remember { mutableStateOf(FixMatchStep.SEARCH) }

    // #default / #searching state
    val initialQuery = remember(targetFile.sourceId, targetFile.itemId, currentTitle?.titleKey) {
        FixMatchQueryHelper.initialSearchQuery(targetFile, currentTitle)
    }
    val initialKind = remember(targetFile.sourceId, targetFile.itemId, currentTitle?.titleKey) {
        FixMatchQueryHelper.initialKindFor(targetFile, currentTitle)
    }
    val queryState = rememberTextFieldState(initialQuery)
    var submittedQuery by remember(initialQuery) { mutableStateOf(initialQuery) }
    var searchKind by remember(initialKind) { mutableStateOf(initialKind) }
    var searchAttempt by remember { mutableIntStateOf(0) }
    var pendingSearchRetryProbe by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var searchResult by remember { mutableStateOf<FixMatchSearchResult?>(null) }
    var lastSearchedKey by remember { mutableStateOf<Triple<String, TitleKind, Int>?>(null) }
    var showPhoneInput by remember { mutableStateOf(false) }

    // #byid state
    var idDigits by remember { mutableStateOf("") }
    var idKind by remember(initialKind) { mutableStateOf(initialKind) }
    var idRetryAttempt by remember { mutableIntStateOf(0) }
    var pendingIdRetryProbe by remember { mutableStateOf(false) }
    var idSearching by remember { mutableStateOf(false) }
    var idResult by remember { mutableStateOf<FixMatchIdLookupResult?>(null) }

    // #scope state
    var pendingBatchAction by remember { mutableStateOf<PendingBatchAction?>(null) }
    var batchScope by remember { mutableStateOf<FixMatchBatchScope?>(null) }

    // #epnum state
    var epSeason by remember(targetFile.sourceId, targetFile.itemId) {
        mutableIntStateOf((targetFile.season ?: 1).coerceAtLeast(0))
    }
    var epNumber by remember(targetFile.sourceId, targetFile.itemId) {
        mutableIntStateOf((targetFile.episode ?: 1).coerceAtLeast(1))
    }
    var epPreview by remember { mutableStateOf<FixMatchEpisodePreview?>(null) }
    var epPreviewLoading by remember { mutableStateOf(false) }

    // Shared apply / error state
    var applying by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }

    suspend fun forceTmdbReprobe() {
        if (onRetryProbe != null) {
            onRetryProbe()
        } else {
            tmdbClient?.retryNow()
        }
    }

    // Execute candidate search whenever query / kind / retry triggers while on SEARCH step;
    // reuse cached result when returning to SEARCH without changing query, kind, or retry attempt.
    LaunchedEffect(step, submittedQuery, searchKind, searchAttempt) {
        if (step != FixMatchStep.SEARCH) return@LaunchedEffect
        val q = submittedQuery.trim()
        val reqKey = Triple(q, searchKind, searchAttempt)
        if (reqKey == lastSearchedKey && searchResult != null) return@LaunchedEffect
        val shouldProbe = pendingSearchRetryProbe
        pendingSearchRetryProbe = false
        if (q.isEmpty()) {
            searching = false
            searchResult = FixMatchSearchResult.Success(emptyList())
            lastSearchedKey = reqKey
            return@LaunchedEffect
        }
        searching = true
        actionError = null
        try {
            if (shouldProbe) {
                forceTmdbReprobe()
            }
            if (onSearchStream != null) {
                var gotAny = false
                onSearchStream(q, searchKind).collect { emission ->
                    searchResult = emission
                    lastSearchedKey = reqKey
                    searching = false
                    gotAny = true
                }
                if (!gotAny) {
                    searchResult = FixMatchSearchResult.Success(emptyList())
                    lastSearchedKey = reqKey
                }
            } else {
                searchResult = onSearch(q, searchKind)
                lastSearchedKey = reqKey
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            searchResult = FixMatchSearchResult.OfflineOrError
            lastSearchedKey = reqKey
        } finally {
            searching = false
        }
    }

    // Auto-lookup 1s after user stops entering TMDB ID digits (#byid)
    LaunchedEffect(step, idDigits, idKind, idRetryAttempt) {
        if (step != FixMatchStep.BY_ID) return@LaunchedEffect
        if (idDigits.isEmpty()) {
            idSearching = false
            idResult = null
            return@LaunchedEffect
        }
        val shouldProbe = pendingIdRetryProbe
        pendingIdRetryProbe = false
        idSearching = false
        idResult = null
        if (!shouldProbe && idLookupDebounceMs > 0L) {
            delay(idLookupDebounceMs)
        }
        idSearching = true
        actionError = null
        try {
            if (shouldProbe) {
                forceTmdbReprobe()
            }
            idResult = onLookupById(idDigits, idKind)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            idResult = FixMatchIdLookupResult.OfflineOrError
        } finally {
            idSearching = false
        }
    }

    // Live preview for #epnum
    LaunchedEffect(step, epSeason, epNumber) {
        if (step != FixMatchStep.EPISODE_NUMBER) return@LaunchedEffect
        epPreviewLoading = true
        try {
            epPreview = onPreviewEpisode(targetFile, epSeason, epNumber)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            epPreview = FixMatchEpisodePreview(epSeason, epNumber, null, emptyList())
        } finally {
            epPreviewLoading = false
        }
    }

    fun executeAction(action: PendingBatchAction, applyToAll: Boolean) {
        if (applying) return
        applying = true
        actionError = null
        scope.launch {
            try {
                val res = when (action) {
                    is PendingBatchAction.ApplyCandidate ->
                        onApplyCandidate(targetFile, action.candidate, applyToAll)
                    PendingBatchAction.MarkOther ->
                        onMarkOther(targetFile, applyToAll)
                }
                when (res) {
                    is FixMatchApplyResult.Applied -> onApplied(res)
                    FixMatchApplyResult.Unavailable,
                    FixMatchApplyResult.NotFound -> {
                        actionError = context.getString(R.string.fix_match_apply_failed)
                        if (step == FixMatchStep.SCOPE) {
                            step = previousStepBeforeScope
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                actionError = context.getString(R.string.fix_match_apply_failed)
                if (step == FixMatchStep.SCOPE) {
                    step = previousStepBeforeScope
                }
            } finally {
                applying = false
            }
        }
    }

    fun requestActionWithScopeCheck(action: PendingBatchAction) {
        if (applying) return
        actionError = null
        scope.launch {
            applying = true
            val foundScope = try {
                onFindBatchScope(targetFile)
            } catch (ce: CancellationException) {
                applying = false
                throw ce
            } catch (_: Throwable) {
                FixMatchBatchScope(targetFile, emptyList(), null)
            }
            applying = false
            if (foundScope.hasSiblings) {
                batchScope = foundScope
                pendingBatchAction = action
                previousStepBeforeScope = step
                step = FixMatchStep.SCOPE
            } else {
                executeAction(action, applyToAll = false)
            }
        }
    }

    val fileSubtitle = "${targetFile.fileName} · $sourceName"

    BackHandler {
        if (applying) return@BackHandler
        if (showPhoneInput) {
            showPhoneInput = false
            return@BackHandler
        }
        when (step) {
            FixMatchStep.SCOPE -> step = previousStepBeforeScope
            FixMatchStep.BY_ID -> step = FixMatchStep.SEARCH
            FixMatchStep.EPISODE_NUMBER -> {
                if (initialMode == FixMatchInitialMode.EPISODE_NUMBER) onDismiss()
                else step = FixMatchStep.SEARCH
            }
            FixMatchStep.SEARCH -> onDismiss()
        }
    }

    when {
        showPhoneInput -> {
            Box(
                Modifier
                    .fillMaxSize()
                    .focusProperties { onExit = { cancelFocusChange() } }
                    .focusGroup(),
            ) {
                PhoneInputSheet(
                    mode = PhoneInputServer.Mode.FIX_MATCH_QUERY,
                    lanIp = lanIp,
                    initialValue = queryState.text.toString(),
                    onSubmit = { entered ->
                        val trimmed = entered.trim()
                        if (trimmed.isEmpty()) {
                            UserFacingError(
                                context.getString(R.string.phone_html_err_empty_or_long),
                                context.getString(R.string.fix_match_search_placeholder),
                            )
                        } else {
                            queryState.setTextAndPlaceCursorAtEnd(trimmed)
                            submittedQuery = trimmed
                            searchAttempt++
                            null
                        }
                    },
                    onDismiss = { showPhoneInput = false },
                )
            }
        }
        step == FixMatchStep.SCOPE && batchScope != null && pendingBatchAction != null -> {
            val activeScope = batchScope!!
            val activeAction = pendingBatchAction!!
            val scopeTitle = when (activeAction) {
                is PendingBatchAction.ApplyCandidate -> stringResource(
                    R.string.fix_match_scope_title,
                    activeScope.totalCount,
                    activeAction.candidate.title,
                )
                PendingBatchAction.MarkOther -> stringResource(
                    R.string.fix_match_scope_other_title,
                    activeScope.totalCount,
                )
            }
            val scopeSub = when {
                activeScope.commonFolderPath != null && activeScope.commonSeason != null -> stringResource(
                    R.string.fix_match_scope_sub_folder_season,
                    activeScope.commonFolderPath,
                    activeScope.commonSeason,
                )
                activeScope.commonFolderPath != null -> stringResource(
                    R.string.fix_match_scope_sub_folder,
                    activeScope.commonFolderPath,
                )
                else -> stringResource(R.string.fix_match_scope_sub_source, sourceName)
            }
            LibraryModalSheet(
                title = scopeTitle,
                subtitle = scopeSub,
                width = 740.dp,
                onDismiss = { if (!applying) step = previousStepBeforeScope },
            ) { firstItemFocus ->
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (applying) {
                        FixMatchBusyNotice(stringResource(R.string.fix_match_applying))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        WallButton(
                            text = stringResource(R.string.fix_match_scope_all),
                            onClick = { executeAction(activeAction, applyToAll = true) },
                            kind = ButtonKind.Primary,
                            enabled = !applying,
                            modifier = Modifier.focusRequester(firstItemFocus),
                        )
                        WallButton(
                            text = stringResource(R.string.fix_match_scope_one),
                            onClick = { executeAction(activeAction, applyToAll = false) },
                            kind = ButtonKind.Plain,
                            enabled = !applying,
                        )
                        Spacer(Modifier.weight(1f))
                        WallButton(
                            text = stringResource(R.string.action_cancel),
                            onClick = { if (!applying) step = previousStepBeforeScope },
                            kind = ButtonKind.Ghost,
                            enabled = !applying,
                        )
                    }
                }
            }
        }
        step == FixMatchStep.BY_ID -> {
            val byIdSub = stringResource(
                if (idKind == TitleKind.SERIES) R.string.fix_match_by_id_sub_series
                else R.string.fix_match_by_id_sub_movie,
            )
            LibraryModalSheet(
                title = stringResource(R.string.fix_match_by_id_title),
                subtitle = byIdSub,
                width = 860.dp,
                onDismiss = { if (!applying) onDismiss() },
            ) { firstItemFocus ->
                FixMatchByIdContent(
                    digits = idDigits,
                    kind = idKind,
                    searching = idSearching,
                    applying = applying,
                    result = idResult,
                    actionError = actionError,
                    currentTitleKey = targetFile.titleKey,
                    tmdbClient = tmdbClient,
                    firstItemFocus = firstItemFocus,
                    onKindChanged = { nextKind ->
                        idKind = nextKind
                    },
                    onAppendDigit = { d ->
                        if (idDigits.length < 10) {
                            idDigits += d
                        }
                    },
                    onBackspace = {
                        if (idDigits.isNotEmpty()) {
                            idDigits = idDigits.dropLast(1)
                        }
                    },
                    onClear = { idDigits = "" },
                    onRetry = {
                        pendingIdRetryProbe = true
                        idRetryAttempt++
                    },
                    onSelectCandidate = { cand ->
                        requestActionWithScopeCheck(PendingBatchAction.ApplyCandidate(cand))
                    },
                    onBackToSearch = { if (!applying) step = FixMatchStep.SEARCH },
                    onOpenTmdbSettings = onOpenTmdbSettings,
                )
            }
        }
        step == FixMatchStep.EPISODE_NUMBER -> {
            LibraryModalSheet(
                title = stringResource(R.string.fix_match_ep_title),
                subtitle = fileSubtitle,
                width = 740.dp,
                onDismiss = { if (!applying) onDismiss() },
            ) { firstItemFocus ->
                FixMatchEpisodeNumberContent(
                    season = epSeason,
                    episode = epNumber,
                    preview = epPreview,
                    previewLoading = epPreviewLoading,
                    applying = applying,
                    actionError = actionError,
                    sourceNameFor = sourceNameFor,
                    firstItemFocus = firstItemFocus,
                    onSeasonChange = { epSeason = it.coerceIn(0, 99) },
                    onEpisodeChange = { epNumber = it.coerceIn(1, 999) },
                    onConfirm = {
                        if (applying) return@FixMatchEpisodeNumberContent
                        applying = true
                        actionError = null
                        scope.launch {
                            try {
                                when (val res = onAdjustEpisode(targetFile, epSeason, epNumber)) {
                                    is FixMatchApplyResult.Applied -> onApplied(res)
                                    else -> actionError = context.getString(R.string.fix_match_apply_failed)
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                actionError = context.getString(R.string.fix_match_apply_failed)
                            } finally {
                                applying = false
                            }
                        }
                    },
                    onCancel = {
                        if (!applying) {
                            if (initialMode == FixMatchInitialMode.EPISODE_NUMBER) onDismiss()
                            else step = FixMatchStep.SEARCH
                        }
                    },
                )
            }
        }
        else -> {
            LibraryModalSheet(
                title = stringResource(R.string.fix_match_title),
                subtitle = fileSubtitle,
                width = 880.dp,
                onDismiss = { if (!applying) onDismiss() },
            ) { firstItemFocus ->
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    // Search bar + headset keyboard + phone input + movie/series toggle
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        val searchDecorator = TextFieldDecorator { inner ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(64.dp)
                                    .clip(RoundedCornerShape(Wall.Radius))
                                    .background(Wall.Surface)
                                    .padding(horizontal = 20.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Icon(WallIcons.Search, null, Modifier.size(26.dp), tint = Wall.Text2)
                                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                    if (queryState.text.isEmpty()) {
                                        Text(
                                            text = stringResource(R.string.fix_match_search_placeholder),
                                            style = WallType.Body,
                                            color = Wall.Text3,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    inner()
                                }
                            }
                        }
                        BasicTextField(
                            state = queryState,
                            modifier = Modifier.weight(1f),
                            textStyle = WallType.Body.copy(color = Wall.Text),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Text,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Search,
                            ),
                            onKeyboardAction = {
                                val next = queryState.text.toString().trim()
                                submittedQuery = next
                                searchAttempt++
                            },
                            lineLimits = TextFieldLineLimits.SingleLine,
                            cursorBrush = SolidColor(Wall.Accent),
                            decorator = searchDecorator,
                        )
                        WallButton(
                            text = stringResource(R.string.action_search),
                            onClick = {
                                submittedQuery = queryState.text.toString().trim()
                                searchAttempt++
                            },
                            kind = ButtonKind.Plain,
                            small = true,
                            enabled = !applying,
                            modifier = Modifier.focusRequester(firstItemFocus),
                        )
                        WallButton(
                            text = stringResource(R.string.fix_match_phone_btn),
                            onClick = { showPhoneInput = true },
                            icon = WallIcons.Phone,
                            kind = ButtonKind.Plain,
                            small = true,
                            enabled = !applying,
                        )
                    }

                    val pluginsSearching = !searching &&
                        (searchResult as? FixMatchSearchResult.Success)?.pluginsPending == true
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        SegmentedControl(
                            options = listOf(
                                TitleKind.MOVIE to stringResource(R.string.fix_match_kind_movie),
                                TitleKind.SERIES to stringResource(R.string.fix_match_kind_series),
                            ),
                            selected = searchKind,
                            onSelect = { next ->
                                if (searchKind != next) {
                                    searchKind = next
                                    submittedQuery = queryState.text.toString().trim()
                                }
                            },
                        )
                        if (applying) {
                            FixMatchBusyNotice(stringResource(R.string.fix_match_applying))
                        } else if (pluginsSearching) {
                            FixMatchBusyNotice(stringResource(R.string.fix_match_searching_plugins))
                        }
                    }

                    actionError?.let { err ->
                        Notice(err, WallIcons.Alert, danger = true)
                    }

                    // Candidate list / searching skeletons / offline / empty state
                    Box(Modifier.fillMaxWidth().heightIn(min = 240.dp, max = 356.dp)) {
                        when {
                            searching -> {
                                FixMatchSearchingState()
                            }
                            searchResult is FixMatchSearchResult.KeyMissing -> {
                                FixMatchErrorState(
                                    message = stringResource(R.string.fix_match_key_missing),
                                    onRetry = {
                                        pendingSearchRetryProbe = true
                                        searchAttempt++
                                    },
                                    onOpenSettings = onOpenTmdbSettings,
                                )
                            }
                            searchResult is FixMatchSearchResult.KeyRejected -> {
                                FixMatchErrorState(
                                    message = stringResource(R.string.fix_match_key_rejected),
                                    onRetry = {
                                        pendingSearchRetryProbe = true
                                        searchAttempt++
                                    },
                                    onOpenSettings = onOpenTmdbSettings,
                                )
                            }
                            searchResult is FixMatchSearchResult.OfflineOrError -> {
                                FixMatchErrorState(
                                    message = stringResource(R.string.fix_match_offline),
                                    onRetry = {
                                        pendingSearchRetryProbe = true
                                        searchAttempt++
                                    },
                                    onOpenSettings = onOpenTmdbSettings,
                                )
                            }
                            searchResult is FixMatchSearchResult.Success -> {
                                val res = searchResult as FixMatchSearchResult.Success
                                val list = res.candidates
                                if (list.isEmpty() && res.pluginsPending) {
                                    FixMatchSearchingState(showLabel = false)
                                } else if (list.isEmpty()) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Text(
                                            text = stringResource(
                                                if (searchKind == TitleKind.SERIES) R.string.fix_match_empty_series
                                                else R.string.fix_match_empty_movie,
                                            ),
                                            style = WallType.Label,
                                            color = Wall.Text,
                                        )
                                        Text(
                                            text = stringResource(R.string.fix_match_empty_hint),
                                            style = WallType.Caption,
                                            color = Wall.Text2,
                                        )
                                    }
                                } else {
                                    LazyColumn(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        itemsIndexed(list, key = { _, c -> c.titleKey }) { _, cand ->
                                            FixMatchCandidateRow(
                                                candidate = cand,
                                                isCurrent = cand.titleKey == targetFile.titleKey,
                                                tmdbClient = tmdbClient,
                                                enabled = !applying,
                                                onClick = {
                                                    requestActionWithScopeCheck(
                                                        PendingBatchAction.ApplyCandidate(cand),
                                                    )
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Bottom secondary action bar (`fixmatch.html#default`)
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        WallButton(
                            text = stringResource(R.string.fix_match_by_id_btn),
                            onClick = {
                                idKind = searchKind
                                actionError = null
                                step = FixMatchStep.BY_ID
                            },
                            kind = ButtonKind.Plain,
                            small = true,
                            enabled = !applying,
                        )
                        if (canAdjustEpisode) {
                            WallButton(
                                text = stringResource(R.string.fix_match_ep_action),
                                onClick = {
                                    actionError = null
                                    step = FixMatchStep.EPISODE_NUMBER
                                },
                                kind = ButtonKind.Plain,
                                small = true,
                                enabled = !applying,
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        WallButton(
                            text = stringResource(R.string.fix_match_not_media_btn),
                            onClick = { requestActionWithScopeCheck(PendingBatchAction.MarkOther) },
                            kind = ButtonKind.Ghost,
                            small = true,
                            enabled = !applying,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FixMatchSearchingState(showLabel: Boolean = true) {
    Column(
        modifier = Modifier.fillMaxWidth().focusProperties { canFocus = false },
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (showLabel) {
            FixMatchBusyNotice(stringResource(R.string.fix_match_searching))
        }
        repeat(3) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Wall.Radius))
                    .background(Wall.Surface.copy(alpha = 0.55f))
                    .padding(14.dp),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Skeleton(Modifier.size(64.dp, 96.dp), 8.dp)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Skeleton(Modifier.width(220.dp).height(26.dp), 8.dp)
                    Skeleton(Modifier.width(300.dp).height(22.dp), 8.dp)
                    Skeleton(Modifier.fillMaxWidth(0.85f).height(22.dp), 8.dp)
                }
            }
        }
    }
}

@Composable
private fun FixMatchBusyNotice(text: String) {
    Row(
        modifier = Modifier.focusProperties { canFocus = false },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BreathingDot(Wall.Text2)
        Text(text, style = WallType.Caption, color = Wall.Text2)
    }
}

@Composable
private fun FixMatchErrorState(
    message: String,
    onRetry: () -> Unit,
    onOpenSettings: (() -> Unit)?,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Notice(message, WallIcons.Alert, danger = true)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            WallButton(
                text = stringResource(R.string.action_retry),
                onClick = onRetry,
                icon = WallIcons.Refresh,
                kind = ButtonKind.Primary,
                small = true,
            )
            if (onOpenSettings != null) {
                WallButton(
                    text = stringResource(R.string.fix_match_open_settings),
                    onClick = onOpenSettings,
                    kind = ButtonKind.Plain,
                    small = true,
                )
            }
        }
    }
}

@Composable
internal fun FixMatchCandidateRow(
    candidate: FixMatchCandidate,
    isCurrent: Boolean,
    tmdbClient: TmdbClient?,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(source)
    val bg by animateColorAsState(
        when {
            hovered && enabled -> Wall.SurfaceHi
            isCurrent -> Wall.Sel
            else -> Wall.Surface
        },
        tween(120),
        label = "fix-cand-bg",
    )
    val kindLabel = stringResource(
        if (candidate.kind == TitleKind.SERIES) R.string.fix_match_kind_series
        else R.string.fix_match_kind_movie,
    )
    val metaLine = listOfNotNull(
        candidate.year?.toString(),
        kindLabel,
        candidate.genres.take(2).takeIf { it.isNotEmpty() }?.joinToString(" / "),
        candidate.pluginName,
    ).joinToString(" · ")

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Wall.Radius))
            .background(bg)
            .then(if (enabled) Modifier.ray(source, onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MetaArtBox(
            locator = candidate.posterPath,
            kind = MetaArtKind.POSTER,
            title = candidate.title,
            year = candidate.year,
            seedKey = candidate.titleKey,
            tmdbClient = tmdbClient,
            isLandscape = false,
            showGeneratedText = false,
            modifier = Modifier
                .size(64.dp, 96.dp)
                .clip(RoundedCornerShape(8.dp)),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = candidate.title,
                style = WallType.Label.copy(fontWeight = FontWeight.SemiBold),
                color = Wall.Text,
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
                )
            }
            candidate.overview?.takeIf { it.isNotBlank() }?.let { ov ->
                Text(
                    text = ov,
                    style = WallType.Caption,
                    color = Wall.Text2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (isCurrent) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Wall.FillHi)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(
                    text = stringResource(R.string.fix_match_current_badge),
                    style = WallType.Caption,
                    color = Wall.Text,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun FixMatchByIdContent(
    digits: String,
    kind: TitleKind,
    searching: Boolean,
    applying: Boolean,
    result: FixMatchIdLookupResult?,
    actionError: String?,
    currentTitleKey: String?,
    tmdbClient: TmdbClient?,
    firstItemFocus: FocusRequester,
    onKindChanged: (TitleKind) -> Unit,
    onAppendDigit: (String) -> Unit,
    onBackspace: () -> Unit,
    onClear: () -> Unit,
    onRetry: () -> Unit,
    onSelectCandidate: (FixMatchCandidate) -> Unit,
    onBackToSearch: () -> Unit,
    onOpenTmdbSettings: (() -> Unit)?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(28.dp),
            verticalAlignment = Alignment.Top,
        ) {
            // Left: movie/series toggle + numeric readout + 3x4 keypad (never opens system keyboard)
            Column(
                modifier = Modifier.width(340.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                SegmentedControl(
                    options = listOf(
                        TitleKind.MOVIE to stringResource(R.string.fix_match_kind_movie),
                        TitleKind.SERIES to stringResource(R.string.fix_match_kind_series),
                    ),
                    selected = kind,
                    onSelect = onKindChanged,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(74.dp)
                        .clip(RoundedCornerShape(Wall.Radius))
                        .background(Wall.Surface)
                        .padding(horizontal = 20.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (digits.isEmpty()) {
                        Text(
                            text = stringResource(R.string.fix_match_by_id_placeholder),
                            style = WallType.Caption,
                            color = Wall.Text3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else {
                        Text(
                            text = digits,
                            style = WallType.Title.copy(
                                fontSize = 44.sp,
                                lineHeight = 50.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFeatureSettings = "tnum",
                                letterSpacing = 2.sp,
                            ),
                            color = Wall.Text,
                            maxLines = 1,
                        )
                    }
                }
                // 3x4 numeric keypad
                val rows = listOf(
                    listOf("1", "2", "3"),
                    listOf("4", "5", "6"),
                    listOf("7", "8", "9"),
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    rows.forEachIndexed { rIdx, rowDigits ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowDigits.forEachIndexed { cIdx, d ->
                                KeypadButton(
                                    label = d,
                                    onClick = { onAppendDigit(d) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .then(
                                            if (rIdx == 0 && cIdx == 0) Modifier.focusRequester(firstItemFocus)
                                            else Modifier,
                                        ),
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        KeypadButton(
                            label = "⌫",
                            contentDesc = stringResource(R.string.fix_match_key_backspace),
                            onClick = onBackspace,
                            modifier = Modifier.weight(1f),
                        )
                        KeypadButton(
                            label = "0",
                            onClick = { onAppendDigit("0") },
                            modifier = Modifier.weight(1f),
                        )
                        KeypadButton(
                            label = stringResource(R.string.fix_match_key_clear),
                            onClick = onClear,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // Right: lookup status & candidate card
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                actionError?.let { Notice(it, WallIcons.Alert, danger = true) }
                if (applying) {
                    FixMatchBusyNotice(stringResource(R.string.fix_match_applying))
                }
                when {
                    digits.isEmpty() -> {
                        Text(
                            text = stringResource(R.string.fix_match_by_id_hint),
                            style = WallType.Body,
                            color = Wall.Text2,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                    searching -> {
                        FixMatchBusyNotice(stringResource(R.string.fix_match_by_id_searching, digits))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Wall.Radius))
                                .background(Wall.Surface.copy(alpha = 0.55f))
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.spacedBy(18.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Skeleton(Modifier.size(64.dp, 96.dp), 8.dp)
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Skeleton(Modifier.width(180.dp).height(26.dp), 8.dp)
                                Skeleton(Modifier.width(240.dp).height(22.dp), 8.dp)
                            }
                        }
                    }
                    result is FixMatchIdLookupResult.Found -> {
                        Text(
                            text = stringResource(R.string.fix_match_by_id_found_label),
                            style = WallType.Caption,
                            color = Wall.Text2,
                        )
                        FixMatchCandidateRow(
                            candidate = result.candidate,
                            isCurrent = result.candidate.titleKey == currentTitleKey,
                            tmdbClient = tmdbClient,
                            enabled = !applying,
                            onClick = { onSelectCandidate(result.candidate) },
                        )
                    }
                    result is FixMatchIdLookupResult.NotFound -> {
                        Notice(
                            text = stringResource(
                                if (kind == TitleKind.SERIES) R.string.fix_match_by_id_not_found_series
                                else R.string.fix_match_by_id_not_found_movie,
                            ),
                            icon = WallIcons.Alert,
                            danger = false,
                        )
                    }
                    result is FixMatchIdLookupResult.KeyMissing -> {
                        FixMatchErrorState(
                            message = stringResource(R.string.fix_match_key_missing),
                            onRetry = onRetry,
                            onOpenSettings = onOpenTmdbSettings,
                        )
                    }
                    result is FixMatchIdLookupResult.KeyRejected -> {
                        FixMatchErrorState(
                            message = stringResource(R.string.fix_match_key_rejected),
                            onRetry = onRetry,
                            onOpenSettings = onOpenTmdbSettings,
                        )
                    }
                    result is FixMatchIdLookupResult.OfflineOrError -> {
                        FixMatchErrorState(
                            message = stringResource(R.string.fix_match_offline),
                            onRetry = onRetry,
                            onOpenSettings = onOpenTmdbSettings,
                        )
                    }
                    else -> {
                        Text(
                            text = stringResource(R.string.fix_match_by_id_hint),
                            style = WallType.Caption,
                            color = Wall.Text2,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WallButton(
                text = stringResource(R.string.action_cancel),
                onClick = onBackToSearch,
                kind = ButtonKind.Ghost,
                small = true,
                enabled = !applying,
            )
        }
    }
}

@Composable
private fun KeypadButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentDesc: String? = null,
) {
    val source = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(source)
    val bg by animateColorAsState(
        if (hovered) Wall.SurfaceHi else Wall.Surface,
        tween(100),
        label = "kp-bg",
    )
    Box(
        modifier = modifier
            .height(62.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .then(
                if (contentDesc != null) Modifier.semantics { contentDescription = contentDesc }
                else Modifier,
            )
            .ray(source, onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = WallType.Label.copy(
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            color = Wall.Text,
            maxLines = 1,
        )
    }
}

@Composable
private fun FixMatchEpisodeNumberContent(
    season: Int,
    episode: Int,
    preview: FixMatchEpisodePreview?,
    previewLoading: Boolean,
    applying: Boolean,
    actionError: String?,
    sourceNameFor: (String) -> String,
    firstItemFocus: FocusRequester,
    onSeasonChange: (Int) -> Unit,
    onEpisodeChange: (Int) -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(32.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EpisodeNumberStepper(
                label = stringResource(R.string.fix_match_ep_season_label),
                valueText = if (season == 0) stringResource(R.string.fix_match_ep_specials) else season.toString(),
                canDecrement = season > 0,
                canIncrement = season < 99,
                onDecrement = { onSeasonChange(season - 1) },
                onIncrement = { onSeasonChange(season + 1) },
                decDesc = "${stringResource(R.string.fix_match_ep_season_label)}-",
                incDesc = "${stringResource(R.string.fix_match_ep_season_label)}+",
                modifier = Modifier.weight(1f),
                primaryFocus = firstItemFocus,
            )
            EpisodeNumberStepper(
                label = stringResource(R.string.fix_match_ep_episode_label),
                valueText = episode.toString(),
                canDecrement = episode > 1,
                canIncrement = episode < 999,
                onDecrement = { onEpisodeChange(episode - 1) },
                onIncrement = { onEpisodeChange(episode + 1) },
                decDesc = "${stringResource(R.string.fix_match_ep_episode_label)}-",
                incDesc = "${stringResource(R.string.fix_match_ep_episode_label)}+",
                modifier = Modifier.weight(1f),
            )
        }

        val epName = preview?.episodeName?.takeIf { it.isNotBlank() }
        val previewLine = when {
            season == 0 && epName != null -> stringResource(R.string.fix_match_ep_preview_special_named, episode, epName)
            season == 0 -> stringResource(R.string.fix_match_ep_preview_special, episode)
            epName != null -> stringResource(R.string.fix_match_ep_preview_named, season, episode, epName)
            else -> stringResource(R.string.fix_match_ep_preview, season, episode)
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Wall.Radius))
                .background(Wall.Surface)
                .padding(horizontal = 24.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = previewLine,
                    style = WallType.Label,
                    color = Wall.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (previewLoading) {
                    BreathingDot(Wall.Text2)
                }
            }
            val conflicts = preview?.existingFiles.orEmpty()
            if (conflicts.isNotEmpty()) {
                val sourcesDesc = conflicts.map { sourceNameFor(it.sourceId) }.distinct().joinToString("、")
                Notice(
                    text = stringResource(R.string.fix_match_ep_conflict, conflicts.size, sourcesDesc),
                    icon = WallIcons.Alert,
                    danger = false,
                )
            }
        }

        actionError?.let { Notice(it, WallIcons.Alert, danger = true) }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WallButton(
                text = if (applying) stringResource(R.string.fix_match_applying)
                else stringResource(R.string.fix_match_ep_confirm),
                onClick = onConfirm,
                kind = ButtonKind.Primary,
                enabled = !applying,
            )
            WallButton(
                text = stringResource(R.string.action_cancel),
                onClick = onCancel,
                kind = ButtonKind.Ghost,
                enabled = !applying,
            )
        }
    }
}

@Composable
private fun EpisodeNumberStepper(
    label: String,
    valueText: String,
    canDecrement: Boolean,
    canIncrement: Boolean,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    decDesc: String,
    incDesc: String,
    modifier: Modifier = Modifier,
    primaryFocus: FocusRequester? = null,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(Wall.Radius))
            .background(Wall.Surface)
            .padding(horizontal = 20.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, style = WallType.Caption, color = Wall.Text2)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            RoundButton(
                icon = WallIcons.Minus,
                onClick = onDecrement,
                filled = true,
                enabled = canDecrement,
                modifier = Modifier.semantics { contentDescription = decDesc },
            )
            Text(
                text = valueText,
                style = WallType.Title.copy(
                    fontSize = if (valueText.length > 2) 32.sp else 44.sp,
                    lineHeight = 48.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                ),
                color = Wall.Text,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(104.dp),
                maxLines = 1,
            )
            RoundButton(
                icon = WallIcons.Plus,
                onClick = onIncrement,
                filled = true,
                enabled = canIncrement,
                modifier = Modifier
                    .semantics { contentDescription = incDesc }
                    .then(if (primaryFocus != null) Modifier.focusRequester(primaryFocus) else Modifier),
            )
        }
    }
}

/**
 * Floating 5-second Undo toast rendered at the bottom center of [WallApp] (`fixmatch.html#done`).
 */
@Composable
fun FixMatchUndoBanner(
    toast: FixMatchUndoToastState,
    onUndo: () -> Unit,
    onTimeout: () -> Unit,
    modifier: Modifier = Modifier,
    timeoutMs: Long = FIX_MATCH_UNDO_TOAST_MS,
) {
    LaunchedEffect(toast.id) {
        delay(timeoutMs)
        onTimeout()
    }
    Row(
        modifier = modifier
            .shadow(28.dp, RoundedCornerShape(Wall.Radius))
            .clip(RoundedCornerShape(Wall.Radius))
            .background(Wall.Sheet)
            .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(Wall.Radius))
            .padding(start = 28.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Text(
            text = toast.message,
            style = WallType.Label,
            color = Wall.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        WallButton(
            text = stringResource(R.string.fix_match_undo),
            onClick = onUndo,
            kind = ButtonKind.Plain,
            small = true,
        )
    }
}
