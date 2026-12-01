package com.limelight.local.wall

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.limelight.R
import com.limelight.local.library.FixMatchUndoToken
import com.limelight.local.library.LibraryFilterSpec
import com.limelight.local.library.LibraryTab
import com.limelight.local.media.FilterSelection
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.MediaSource
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.ReachabilityProbe
import com.limelight.local.media.SmbSource
import com.limelight.local.media.SourceKind
import com.limelight.local.media.SourceUnavailableException
import com.limelight.local.media.StereoHint
import com.limelight.local.media.UnsupportedFormatException
import com.limelight.local.media.WebDavSource
import com.limelight.local.plugin.PluginHostGuards
import com.limelight.local.plugin.PluginMediaSource
import com.limelight.local.privacy.LaunchVerdict
import com.limelight.local.privacy.PrivacyLaunchGate
import com.limelight.local.privacy.PrivacySnapshot
import com.limelight.local.privacy.SourcePrivacy
import com.limelight.local.stream.AndroidStringLookup
import com.limelight.local.stream.RetryAction
import com.limelight.local.remote.RemoteConsoleDiscovery
import com.limelight.local.remote.RemoteOpenTarget
import com.limelight.local.stream.StreamFlowState
import com.limelight.local.stream.StreamingComputer
import com.limelight.local.stream.StringLookup
import com.limelight.nvstream.http.NvApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private val EMPTY_REMOTE_TARGET_FLOW: StateFlow<RemoteOpenTarget?> = MutableStateFlow(null)

/** What the wall needs from the Activity: everything that leaves Compose. */
interface WallActions {
    val hostActivity: Activity
    fun launchPlayer(
        info: PlaybackInfo,
        sourceId: String,
        itemId: String,
        parentId: String? = null,
        queueItems: List<Pair<String, PlaybackInfo>> = emptyList(),
        queueIndex: Int = 0,
    )
    fun launchPluginPlayer(
        instanceId: String,
        sourceId: String,
        itemId: String,
        title: String?,
        startMs: Long,
        durationMs: Long?,
        parentId: String? = null,
        stereoHint: StereoHint = StereoHint.MONO,
    )
    fun launchPluginPlayer(
        instanceId: String,
        sourceId: String,
        itemId: String,
        title: String?,
        startMs: Long,
        durationMs: Long?,
        parentId: String?,
        siblingQueue: List<Pair<String, String>>,
        stereoHint: StereoHint = StereoHint.MONO,
    ) {
        launchPluginPlayer(instanceId, sourceId, itemId, title, startMs, durationMs, parentId, stereoHint)
    }
    fun requestStorage()
    fun toast(text: String)
    fun consumePendingTab()

    /** Starts a player intent that waited for the 隐私密码, as the app's own. */
    fun startPendingPlayback(pending: android.os.Bundle) {}
    fun consumePendingPlayback() {}
    val pendingRemoteTarget: StateFlow<RemoteOpenTarget?>
        get() = EMPTY_REMOTE_TARGET_FLOW
    fun consumePendingRemoteTarget() {}
    fun remoteConsoleDiscovery(): RemoteConsoleDiscovery = RemoteConsoleDiscovery(running = false)
}

/** Pending structured search launch payload (detail chip jump or source quick search). */
data class PendingSearchLaunch(
    val query: String,
    val targetSourceId: String? = null,
    val sort: String? = null,
    val filters: Map<String, FilterSelection> = emptyMap(),
)

sealed interface Page {
    data class Tabs(val tab: Tab) : Page
    data class Grid(
        val sourceId: String,
        val categoryId: String,
        val title: String,
        val count: Int?,
        val initialQuery: String = "",
        val initialSort: String? = null,
        val initialSelections: Map<String, FilterSelection> = emptyMap(),
    ) : Page
    data class Detail(
        val sourceId: String,
        val item: Item,
        val focusSeasonId: String? = null,
        val focusEpisodeId: String? = null,
        val resolveEpisodeParent: Boolean = false,
    ) : Page
    data class LibraryTitle(val titleKey: String) : Page
    data object Search : Page
    data class PcApps(val computer: StreamingComputer) : Page
    data object Settings : Page
    data class Sources(val initialTab: SourcesTab = SourcesTab.SOURCES) : Page
    data object AddSource : Page
    data class PluginForm(
        val pluginId: String,
        val instanceId: String? = null,
        val prefillServerUrl: String? = null,
        val suggestedName: String? = null,
        val reloginOnly: Boolean = false,
        val returnAfterSuccess: Boolean = false,
    ) : Page
    data class SourceEdit(val instanceId: String) : Page
    /** 本机 or WebDAV in 播放源与插件: its privacy switches and where to go next. */
    data class SourceManage(val sourceId: String) : Page
    /** Add (no [sourceId]) or edit an SMB share; [prefillHost] comes from LAN discovery. */
    data class SmbForm(
        val sourceId: String? = null,
        val prefillHost: String? = null,
        val suggestedName: String? = null,
    ) : Page
    data class SmbEdit(val sourceId: String) : Page
    data class PluginDetail(val pluginId: String) : Page
    data class RepoBrowse(val repoUrl: String) : Page
    data object PluginDeveloper : Page
    data object PluginFileInstall : Page
}

/** The pages and the moves between them, shared by every screen. */
class WallNav(
    private val model: WallModel,
    private val actions: WallActions,
    private val scope: CoroutineScope,
    private val starter: (MediaSource, Item, Long, ((Throwable) -> Unit)?, List<Pair<String, String>>) -> Unit,
) {
    constructor(
        model: WallModel,
        actions: WallActions,
        scope: CoroutineScope,
        starter: (MediaSource, Item, Long, ((Throwable) -> Unit)?) -> Unit,
    ) : this(model, actions, scope, { src, item, startMs, onErr, _ -> starter(src, item, startMs, onErr) })

    val stack = mutableStateListOf<Page>(Page.Tabs(Tab.Home))
    var webDavSheet by mutableStateOf<String?>(null)
        private set
    var pluginLogsSheet by mutableStateOf<Pair<String, String>?>(null)
        private set
    var remoteConsoleSheetOpen by mutableStateOf(false)
        private set
    var refreshSignal by mutableIntStateOf(0)
        private set
    var pendingLibrarySourceId by mutableStateOf<String?>(null)
        private set
    var pendingLibraryTab by mutableStateOf<LibraryTab?>(null)
        private set
    var pendingLibraryFilter by mutableStateOf<Pair<LibraryTab, LibraryFilterSpec>?>(null)
        private set
    var pendingSearchLaunch by mutableStateOf<PendingSearchLaunch?>(null)
        private set
    var pendingSettingsCategory by mutableStateOf<String?>(null)
        private set
    private var fixMatchToastSeq = 0
    var fixMatchUndoToast by mutableStateOf<FixMatchUndoToastState?>(null)
        private set
    private var authReturnSeq = 0
    var lastAuthenticatedSource by mutableStateOf<Pair<String, Int>?>(null)
        private set

    /** The 隐私密码 sheet over every page, when something waits for the PIN. */
    var privacyPrompt by mutableStateOf<PrivacyPrompt?>(null)
        private set

    val top: Page get() = stack.last()

    private val kept = HashMap<Pair<Page, String>, Any>()

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> keep(page: Page, name: String, make: () -> T): T = kept.getOrPut(page to name, make) as T

    private fun closeAndClearKept() {
        val values = kept.values.toList()
        kept.clear()
        values.forEach { (it as? java.io.Closeable)?.close() }
    }

    private fun closeAndEvictKept(page: Page) {
        val iter = kept.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key.first == page) {
                iter.remove()
                (entry.value as? java.io.Closeable)?.close()
            }
        }
    }

    /**
     * Retires and closes any cached `filtered-grid:` or `listing:` holders bound to an older version
     * of [sourceId] so edited/re-authenticated/deleted sources never serve stale paginator rows.
     */
    fun evictStaleSourceHolders(sourceId: String, currentVersion: Long, sourceIdentityHash: Int? = null) {
        val gridPrefix = "filtered-grid:$sourceId:"
        val listPrefix = "listing:$sourceId:"
        val keepSuffix = if (sourceIdentityHash != null) {
            ":$currentVersion:$sourceIdentityHash"
        } else {
            ":$currentVersion:"
        }
        val legacyExactSuffix = ":$currentVersion"
        val iter = kept.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val key = entry.key.second
            val matchesSource = key.startsWith(gridPrefix) || key.startsWith(listPrefix)
            val isCurrent = if (sourceIdentityHash != null) {
                key.endsWith(keepSuffix)
            } else {
                key.contains(keepSuffix) || key.endsWith(legacyExactSuffix)
            }
            if (matchesSource && !isCurrent) {
                iter.remove()
                (entry.value as? java.io.Closeable)?.close()
            }
        }
    }

    fun tab(t: Tab) {
        if (Page.Search in stack) {
            model.searchAggregator.resetToIdle()
        }
        stack.clear()
        closeAndClearKept()
        stack += Page.Tabs(t)
    }

    fun notifyPluginAuthenticated(sourceId: String) {
        model.searchAggregator.invalidateSourceCache(sourceId)
        lastAuthenticatedSource = sourceId to (++authReturnSeq)
    }

    fun consumeAuthenticatedSource(): String? {
        val current = lastAuthenticatedSource ?: return null
        lastAuthenticatedSource = null
        return current.first
    }

    fun openLibrarySelecting(sourceId: String) {
        requireUnlock(listOf(sourceId)) {
            pendingLibrarySourceId = sourceId
            tab(Tab.Library)
        }
    }

    fun consumePendingLibrarySourceId(): String? {
        val v = pendingLibrarySourceId
        pendingLibrarySourceId = null
        return v
    }

    fun openLibraryTab(targetTab: LibraryTab) {
        pendingLibraryTab = targetTab
        tab(Tab.Library)
    }

    fun consumePendingLibraryTab(): LibraryTab? {
        val v = pendingLibraryTab
        pendingLibraryTab = null
        return v
    }

    fun openLibraryWithFilter(targetTab: LibraryTab, spec: LibraryFilterSpec) {
        pendingLibraryFilter = targetTab to spec
        tab(Tab.Library)
    }

    fun consumePendingLibraryFilter(): Pair<LibraryTab, LibraryFilterSpec>? {
        val v = pendingLibraryFilter
        pendingLibraryFilter = null
        return v
    }

    fun openSearchWith(
        query: String,
        targetSourceId: String? = null,
        sort: String? = null,
        filters: Map<String, FilterSelection> = emptyMap(),
    ) {
        pendingSearchLaunch = PendingSearchLaunch(
            query = query,
            targetSourceId = targetSourceId,
            sort = sort,
            filters = filters,
        )
        open(Page.Search)
    }

    fun consumePendingSearchLaunch(): PendingSearchLaunch? {
        val v = pendingSearchLaunch
        pendingSearchLaunch = null
        return v
    }

    fun remoteConsoleDiscovery(): RemoteConsoleDiscovery = actions.remoteConsoleDiscovery()

    fun openRemoteConsole() {
        remoteConsoleSheetOpen = true
    }

    fun closeRemoteConsole() {
        remoteConsoleSheetOpen = false
    }

    fun openSettingsMetadata() {
        pendingSettingsCategory = SETTINGS_CATEGORY_METADATA
        open(Page.Settings)
    }

    fun openSettingsHome() {
        pendingSettingsCategory = SETTINGS_CATEGORY_HOME
        open(Page.Settings)
    }

    fun consumePendingSettingsCategory(): String? {
        val v = pendingSettingsCategory
        pendingSettingsCategory = null
        return v
    }

    fun openLibraryTitle(titleKey: String) = open(Page.LibraryTitle(titleKey))

    /** Replaces the active detail page's `titleKey` in place when Fix Match changes a title's key. */
    fun replaceTopLibraryTitle(newTitleKey: String) {
        val lastIdx = stack.lastIndex
        if (lastIdx >= 0 && stack[lastIdx] is Page.LibraryTitle) {
            val prev = stack[lastIdx]
            val next = Page.LibraryTitle(newTitleKey)
            if (prev != next) {
                stack[lastIdx] = next
                if (prev !in stack) {
                    closeAndEvictKept(prev)
                }
            }
        }
    }

    /** Shows the 5-second floating Fix Match Undo toast (`fixmatch.html#done`) above any screen. */
    fun showFixMatchUndoToast(
        message: String,
        undoToken: FixMatchUndoToken,
        switchedToTitleKey: String? = null,
        backedOutFromDetail: Boolean = false,
    ) {
        fixMatchUndoToast = FixMatchUndoToastState(
            id = ++fixMatchToastSeq,
            message = message,
            undoToken = undoToken,
            switchedToTitleKey = switchedToTitleKey,
            backedOutFromDetail = backedOutFromDetail,
        )
    }

    fun dismissFixMatchUndoToast(toastId: Int) {
        if (fixMatchUndoToast?.id == toastId) {
            fixMatchUndoToast = null
        }
    }

    fun performFixMatchUndo(toast: FixMatchUndoToastState) {
        if (fixMatchUndoToast?.id != toast.id) return
        fixMatchUndoToast = null
        scope.launch {
            model.fixMatchUndo(toast.undoToken)
            val prevKey = toast.undoToken.previousTitleKey
            if (prevKey != null) {
                val curTop = top
                if (curTop is Page.LibraryTitle && toast.switchedToTitleKey != null && curTop.titleKey == toast.switchedToTitleKey) {
                    replaceTopLibraryTitle(prevKey)
                } else if (toast.backedOutFromDetail && curTop !is Page.LibraryTitle) {
                    openLibraryTitle(prevKey)
                }
            }
            actions.toast(actions.hostActivity.getString(R.string.fix_match_undone))
        }
    }

    /**
     * Plays a file from the merged library (Movies, Series, Other Videos).
     * When [onError] is supplied (e.g. inside `LibraryDetailScreen`), connection/source errors
     * are delivered inline instead of popping a toast or leaving the detail page (§3.3).
     */
    fun playLibraryFile(
        sourceId: String,
        itemId: String,
        fallbackTitle: String?,
        startMs: Long,
        parentId: String? = null,
        forceProbe: Boolean = false,
        siblingQueue: List<Pair<String, String>> = emptyList(),
        onError: ((Throwable) -> Unit)? = null,
        onComplete: (() -> Unit)? = null,
    ) {
        val privacy = model.privacy.value
        val verdict = if (privacy.loaded) privacy.launchVerdict(listOf(sourceId)) else LaunchVerdict.NEEDS_PIN
        if (verdict != LaunchVerdict.PLAY) {
            onComplete?.invoke()
            // Hidden, or being deleted: plays from nowhere. Locked (or not read yet): waits
            if (verdict == LaunchVerdict.BLOCKED) return
            requireUnlock(listOf(sourceId)) {
                playLibraryFile(sourceId, itemId, fallbackTitle, startMs, parentId, forceProbe, siblingQueue, onError, onComplete)
            }
            return
        }
        val src = model.source(sourceId)
        if (src == null) {
            val err = SourceUnavailableException("Source $sourceId unavailable")
            if (onError != null) onError(err) else actions.toast(actions.hostActivity.getString(R.string.wall_play_failed))
            onComplete?.invoke()
            return
        }
        fun failed(e: Throwable) {
            if (onError != null) onError(e) else actions.toast(playFailureText(e, src, AndroidStringLookup(actions.hostActivity)))
        }
        if (PluginHostGuards.isPluginSource(src.source.kind)) {
            val instanceId = (src as? PluginMediaSource)?.instanceId
                ?: src.source.id.removePrefix(PluginHost.PLUGIN_SOURCE_PREFIX)
            actions.launchPluginPlayer(
                instanceId = instanceId,
                sourceId = src.source.id,
                itemId = itemId,
                title = fallbackTitle,
                startMs = startMs,
                durationMs = null,
                parentId = parentId,
                siblingQueue = siblingQueue,
            )
            onComplete?.invoke()
            return
        }
        scope.launch {
            try {
                val info = resolveLibraryPlaybackInfo(
                    src = src,
                    itemId = itemId,
                    fallbackTitle = fallbackTitle,
                    startMs = startMs,
                    shouldProbeWebDav = src is ReachabilityProbe && (forceProbe || model.isSourceUnavailable(sourceId)),
                    onWebDavProbeSuccess = { model.refresh(sourceId) },
                )
                val (resolvedQueue, resolvedQueueIndex) = buildResolvedSiblingQueue(
                    itemId = itemId,
                    primaryInfo = info,
                    siblingQueue = siblingQueue,
                    resolveSibling = { sibId, sibTitle ->
                        withContext(Dispatchers.IO) {
                            runCatching {
                                val base = src.playback(sibId)
                                if (sibTitle.isNotBlank()) base.copy(title = sibTitle) else base
                            }.getOrNull()
                        }
                    },
                )
                actions.launchPlayer(info, src.source.id, itemId, parentId, resolvedQueue, resolvedQueueIndex)
            } catch (te: TimeoutCancellationException) {
                failed(SourceUnavailableException("WebDAV probe timed out", te))
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                failed(e)
            } finally {
                onComplete?.invoke()
            }
        }
    }

    fun open(p: Page) {
        if (top == p) return
        val ids = privacySourceIdsOf(p)
        if (ids.isNotEmpty()) {
            val privacy = model.privacy.value
            // Before the first read nothing is known: every source page counts as locked until then
            if (!privacy.loaded) {
                afterPrivacyLoaded { open(p) }
                return
            }
            if (ids.any(privacy::isResetPending)) {
                actions.toast(actions.hostActivity.getString(R.string.privacy_source_deleting_toast))
                return
            }
            // Content of a hidden source is not opened from anywhere; its config pages still are
            if (p.isContentPage() && ids.any(privacy::isHidden)) return
            if (ids.any(privacy::isLockedNow)) {
                requireUnlock(ids) { if (top != p) stack += p }
                return
            }
        }
        stack += p
    }

    /** Runs [then] once the stored privacy state has been read (straight away when it has). */
    private fun afterPrivacyLoaded(then: () -> Unit) {
        if (model.privacy.value.loaded) {
            then()
            return
        }
        scope.launch {
            model.privacy.first { it.loaded }
            then()
        }
    }

    /** The configured sources a page shows or edits, for the privacy gate in [open]. */
    private fun privacySourceIdsOf(p: Page): Set<String> = when (p) {
        is Page.Grid -> setOf(p.sourceId)
        is Page.Detail -> setOf(p.sourceId)
        is Page.SourceEdit -> setOf(PluginMediaSource.sourceIdFor(p.instanceId))
        is Page.SmbEdit -> setOf(p.sourceId)
        is Page.SmbForm -> setOfNotNull(p.sourceId)
        is Page.SourceManage -> setOf(p.sourceId)
        is Page.PluginForm -> setOfNotNull(p.instanceId?.let(PluginMediaSource::sourceIdFor))
        else -> emptySet()
    }

    private fun Page.isContentPage(): Boolean = this is Page.Grid || this is Page.Detail

    /**
     * Runs [then] once none of [sourceIds] is locked: straight away when the session is open
     * (or none of them is protected), otherwise after the 隐私密码 opens it.
     */
    fun requireUnlock(sourceIds: Collection<String>, reason: PinReason? = null, then: () -> Unit) {
        val privacy = model.privacy.value
        if (!privacy.loaded) {
            afterPrivacyLoaded { requireUnlock(sourceIds, reason, then) }
            return
        }
        if (sourceIds.any(privacy::isResetPending)) {
            actions.toast(actions.hostActivity.getString(R.string.privacy_source_deleting_toast))
            return
        }
        val locked = sourceIds.filter(privacy::isLockedNow)
        if (locked.isEmpty() && reason == null) {
            then()
            return
        }
        if (reason != null && privacy.unlocked) {
            then()
            return
        }
        privacyPrompt = PrivacyPrompt.Unlock(locked.toSet(), reason, then)
    }

    /** Runs [then] after the PIN is entered again, for the actions that always ask for it. */
    fun requirePin(reason: PinReason, then: () -> Unit) {
        if (!model.privacy.value.pinSet) {
            then()
            return
        }
        privacyPrompt = PrivacyPrompt.Verify(reason, then)
    }

    fun createPrivacyPin(then: () -> Unit = {}) {
        // A new PIN must not come before 忘记密码 has deleted what the old one guarded
        if (model.privacy.value.resetPending || SourcePrivacy.isResetRunning) {
            actions.toast(actions.hostActivity.getString(R.string.privacy_reset_running_toast))
            return
        }
        privacyPrompt = PrivacyPrompt.Create(then)
    }

    fun changePrivacyPin() {
        privacyPrompt = PrivacyPrompt.Change
    }

    fun forgotPrivacyPin() {
        privacyPrompt = PrivacyPrompt.Forgot
    }

    fun closePrivacyPrompt() {
        if (forgotResetRunning) return
        privacyPrompt = null
    }

    /** 忘记密码 is deleting: its sheet stays up, busy, until it is done. */
    var forgotResetRunning by mutableStateOf(false)
        private set

    /**
     * 忘记密码 runs on [SourcePrivacy]'s process-wide scope; this only waits for it. Leaving the
     * wall (which cancels the wait) does not stop it, and one cut short carries on at next start.
     */
    fun resetForgottenPin() {
        if (forgotResetRunning) return
        forgotResetRunning = true
        val reset = SourcePrivacy.resetForgottenPin()
        scope.launch {
            try {
                val removed = reset.await()
                onSourcesRemoved(removed)
                actions.toast(actions.hostActivity.getString(R.string.privacy_forgot_done_toast))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                actions.toast(actions.hostActivity.getString(R.string.privacy_forgot_failed_toast))
            } finally {
                forgotResetRunning = false
                privacyPrompt = null
            }
        }
    }

    /** 隐藏 on a source's page; showing a protected source again asks for the PIN. */
    fun setSourceHidden(sourceId: String, hidden: Boolean) {
        val run = {
            scope.launch {
                model.setSourceHidden(sourceId, hidden)
                if (hidden) {
                    actions.toast(actions.hostActivity.getString(R.string.privacy_hidden_on_toast, model.privacySourceName(sourceId)))
                }
            }
            Unit
        }
        if (!hidden && model.privacy.value.isProtected(sourceId)) requirePin(PinReason.UNHIDE, run) else run()
    }

    /**
     * 需要密码 on a source's page. Turning it on sets the 隐私密码 up the first time, and asks
     * for it while the session is closed (so the source does not vanish from the page that
     * just protected it); turning it off always asks for it.
     */
    fun setSourceProtected(sourceId: String, protected: Boolean) {
        val privacy = model.privacy.value
        val run = {
            scope.launch {
                if (model.setSourceProtected(sourceId, protected) && protected) {
                    actions.toast(actions.hostActivity.getString(R.string.privacy_protect_on_toast, model.privacySourceName(sourceId)))
                }
            }
            Unit
        }
        when {
            !protected -> requirePin(PinReason.DISABLE_LOCK, run)
            !privacy.pinSet -> createPrivacyPin(run)
            else -> requireUnlock(listOf(sourceId), PinReason.PROTECT, run)
        }
    }

    /**
     * The privacy state changed. When sources dropped out of the wall ([dropped]: hidden, or
     * being deleted) every page that could show something of theirs goes: their folders and
     * details, merged title pages left with nothing of a source still shown, search. When
     * sources closed ([closed]: see [PrivacySnapshot.closedSourceIds], hidden ones too) their
     * config pages and sheets go.
     */
    fun onPrivacyChanged(privacy: PrivacySnapshot, dropped: Set<String>, closed: Set<String>) {
        if (dropped.isEmpty() && closed.isEmpty()) return
        val anyWebDavClosed = closed.any { it == WebDavSource.ID || it.startsWith("webdav") }
        if (anyWebDavClosed) webDavSheet = null
        // The logs sheet is per plugin and can name what an instance of it holds
        if (closed.any { it.startsWith(PluginHost.PLUGIN_SOURCE_PREFIX) }) pluginLogsSheet = null
        privacyPrompt?.let { prompt ->
            // A sheet that would act on a source that just went away is dropped with it
            if (prompt is PrivacyPrompt.Verify) privacyPrompt = null
        }
        dropPages { page ->
            when (page) {
                is Page.Grid, is Page.Detail -> privacySourceIdsOf(page).any(privacy::isExcluded)
                Page.Search -> true
                is Page.SourceEdit, is Page.SmbEdit, is Page.SmbForm, is Page.SourceManage, is Page.PluginForm ->
                    privacySourceIdsOf(page).any { privacy.isLockedNow(it) || privacy.isResetPending(it) }
                else -> false
            }
        }
        // Folder listings kept for the 媒体库 › 按播放源 pane
        var evicted = false
        val iter = kept.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (dropped.any {
                    entry.key.second.startsWith("listing:$it:") || entry.key.second.startsWith("filtered-grid:$it:")
                }
            ) {
                iter.remove()
                (entry.value as? java.io.Closeable)?.close()
                evicted = true
            }
        }
        if (evicted) refreshSignal++
        // Merged title pages: kept only while something of theirs is still shown
        val titleKeys = stack.filterIsInstance<Page.LibraryTitle>().map { it.titleKey }.distinct()
        if (titleKeys.isNotEmpty()) {
            scope.launch {
                val visible = model.visibleLibraryTitleKeys(titleKeys)
                dropPages { page -> page is Page.LibraryTitle && page.titleKey !in visible }
            }
        }
    }

    /**
     * The session locked again while something is protected: every sheet and page goes, and
     * the wall is back on Home. Plugin logs, merged title pages, search, settings lists could
     * all name or show what a protected source holds. (忘记密码 locks too, but is not this.)
     */
    fun onRelocked() {
        webDavSheet = null
        pluginLogsSheet = null
        remoteConsoleSheetOpen = false
        fixMatchUndoToast = null
        privacyPrompt = null
        model.searchAggregator.resetToIdle()
        tab(Tab.Home)
    }

    /** After 忘记密码: the pages of the sources it removed go. */
    fun onSourcesRemoved(sourceIds: Set<String>) {
        if (sourceIds.isEmpty()) return
        if (sourceIds.any { it == WebDavSource.ID || it.startsWith("webdav") }) webDavSheet = null
        dropPages { page -> page == Page.Search || privacySourceIdsOf(page).any { it in sourceIds } }
    }

    private fun dropPages(gone: (Page) -> Boolean) {
        val removed = stack.filter(gone)
        if (removed.isEmpty()) return
        stack.removeAll(removed)
        for (page in removed.distinct()) {
            if (page !in stack) {
                closeAndEvictKept(page)
                if (page == Page.Search) model.searchAggregator.resetToIdle()
            }
        }
        if (stack.isEmpty()) {
            closeAndClearKept()
            stack += Page.Tabs(Tab.Home)
        }
    }

    fun openSourceManage(sourceId: String) = open(Page.SourceManage(sourceId))

    fun back(): Boolean {
        if (privacyPrompt != null) {
            closePrivacyPrompt()
            return true
        }
        if (remoteConsoleSheetOpen) {
            remoteConsoleSheetOpen = false
            return true
        }
        if (pluginLogsSheet != null) {
            pluginLogsSheet = null
            return true
        }
        if (webDavSheet != null) {
            webDavSheet = null
            return true
        }
        if (model.streaming.flow.value !is StreamFlowState.Idle) {
            model.streaming.cancelActiveOperation()
            return true
        }
        if (stack.size > 1) {
            val gone = stack.removeAt(stack.size - 1)
            if (gone !in stack) {
                closeAndEvictKept(gone)
                if (gone == Page.Search) {
                    model.searchAggregator.resetToIdle()
                }
            }
            return true
        }
        if (top != Page.Tabs(Tab.Home)) {
            tab(Tab.Home)
            return true
        }
        return false
    }

    fun backAndRefresh(sourceId: String) {
        back()
        val iter = kept.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val key = entry.key.second
            if (key.startsWith("listing:$sourceId:") || key.startsWith("filtered-grid:$sourceId:")) {
                iter.remove()
                (entry.value as? java.io.Closeable)?.close()
            }
        }
        refreshSignal++
        model.refresh(sourceId)
    }

    fun detail(source: MediaSource, item: Item, focusSeasonId: String? = null, focusEpisodeId: String? = null) =
        open(Page.Detail(source.source.id, item, focusSeasonId, focusEpisodeId))

    fun openSearchEpisode(source: MediaSource, item: Item) =
        open(Page.Detail(source.source.id, item, resolveEpisodeParent = true))

    fun category(
        source: MediaSource,
        categoryId: String,
        title: String,
        count: Int? = null,
        initialQuery: String = "",
        initialSort: String? = null,
        initialSelections: Map<String, FilterSelection> = emptyMap(),
    ) = open(Page.Grid(source.source.id, categoryId, title, count, initialQuery, initialSort, initialSelections))

    fun item(source: MediaSource, item: Item) =
        if (item.isFolder) category(source, item.id, item.title, item.childCount) else detail(source, item)

    /**
     * Plays a browsed item. When [onError] is supplied (DetailScreen), a play that cannot start
     * is shown there with the source's 重试 / 检查设置; otherwise a toast says it
     * ([playFailureText]).
     */
    fun play(
        source: MediaSource,
        item: Item,
        startMs: Long,
        onError: ((Throwable) -> Unit)? = null,
        siblingQueue: List<Pair<String, String>> = emptyList(),
    ) {
        val id = source.source.id
        val privacy = model.privacy.value
        if (privacy.isHidden(id) || privacy.isResetPending(id)) return
        requireUnlock(listOf(id)) { starter(source, item, startMs, onError, siblingQueue) }
    }

    fun openSearch() = open(Page.Search)

    fun openSettings() = open(Page.Settings)

    fun openSources(initialTab: SourcesTab = SourcesTab.SOURCES) = open(Page.Sources(initialTab))

    fun openAddSource() = open(Page.AddSource)

    fun openPluginForm(
        pluginId: String,
        instanceId: String? = null,
        prefillServerUrl: String? = null,
        suggestedName: String? = null,
        reloginOnly: Boolean = false,
        returnAfterSuccess: Boolean = false,
    ) = open(Page.PluginForm(pluginId, instanceId, prefillServerUrl, suggestedName, reloginOnly, returnAfterSuccess))

    fun openSourceEdit(instanceId: String) = open(Page.SourceEdit(instanceId))

    fun openSmbForm(sourceId: String? = null, prefillHost: String? = null, suggestedName: String? = null) =
        open(Page.SmbForm(sourceId, prefillHost, suggestedName))

    fun openSmbEdit(sourceId: String) = open(Page.SmbEdit(sourceId))

    fun openPluginDetail(pluginId: String) = open(Page.PluginDetail(pluginId))

    fun openRepoBrowse(repoUrl: String) = open(Page.RepoBrowse(repoUrl))

    fun openPluginDeveloper() = open(Page.PluginDeveloper)

    fun openPluginFileInstall() = open(Page.PluginFileInstall)

    fun openPcApps(computer: StreamingComputer) = open(Page.PcApps(computer))

    fun pluginLogin(source: MediaSource, returnAfterSuccess: Boolean = false) {
        val pluginId = model.pluginIdForSource(source)
        val instanceId = (source as? PluginMediaSource)?.instanceId
            ?: source.source.id.removePrefix(PluginHost.PLUGIN_SOURCE_PREFIX).takeIf { it != source.source.id }
        if (pluginId != null && instanceId != null) {
            openPluginForm(
                pluginId = pluginId,
                instanceId = instanceId,
                reloginOnly = true,
                returnAfterSuccess = returnAfterSuccess,
            )
        } else {
            openSources()
        }
    }

    fun pluginSettings(source: MediaSource) {
        val pluginId = model.pluginIdForSource(source)
        val pkg = pluginId?.let { id -> model.installedPlugins.value.firstOrNull { it.pluginId == id } }
        if (pkg != null && pkg.needsPermissionReconfirm) {
            openPluginDetail(pkg.pluginId)
            return
        }
        val instanceId = (source as? PluginMediaSource)?.instanceId
            ?: source.source.id.removePrefix(PluginHost.PLUGIN_SOURCE_PREFIX).takeIf { it != source.source.id }
        if (instanceId != null) {
            openSourceEdit(instanceId)
        } else {
            openSources()
        }
    }

    fun pluginLogs(source: MediaSource) {
        val pluginId = model.pluginIdForSource(source) ?: return
        openPluginLogs(pluginId)
    }

    fun openPluginLogs(pluginId: String) {
        pluginLogsSheet = pluginId to model.pluginDisplayName(pluginId)
    }

    fun closePluginLogs() {
        pluginLogsSheet = null
    }

    fun toast(text: String) = actions.toast(text)

    fun disablePlugin(source: MediaSource) {
        scope.launch {
            val name = model.disablePluginForSource(source)
            if (name != null) {
                actions.toast(actions.hostActivity.getString(R.string.plugin_disabled_toast, name))
            }
        }
    }

    fun connectComputer(computer: StreamingComputer, app: NvApp? = null) {
        model.streaming.connect(
            activity = actions.hostActivity,
            computer = computer,
            appOverride = app,
            onOpenAppGrid = { openPcApps(it) },
        )
    }

    fun retryStream(action: RetryAction) {
        model.streaming.retry(actions.hostActivity, action, onOpenAppGrid = { openPcApps(it) })
    }

    fun confirmChangedCert(state: StreamFlowState.CertConfirm) {
        model.streaming.confirmChangedCertificate(actions.hostActivity, state, onOpenAppGrid = { openPcApps(it) })
    }

    fun editWebDav(suggested: String? = null) {
        // The saved server, account and password are the protected source's own
        val savedIds = model.savedWebDavConfigs().map { it.id }
        val gate = if (savedIds.isNotEmpty()) savedIds else if (model.savedWebDav() != null) listOf(WebDavSource.ID) else emptyList()
        requireUnlock(gate) {
            webDavSheet = suggested ?: model.savedWebDav()?.base ?: "http://"
        }
    }

    fun closeWebDav() {
        webDavSheet = null
    }

    val settings: () -> Unit = ::openSettings
    val storage: () -> Unit = actions::requestStorage
}

private val EMPTY_PENDING_PLAYBACK_FLOW: StateFlow<android.os.Bundle?> = MutableStateFlow(null)

@Composable
fun WallApp(
    model: WallModel,
    actions: WallActions,
    pendingTab: StateFlow<Tab?>,
    pendingPlayback: StateFlow<android.os.Bundle?> = EMPTY_PENDING_PLAYBACK_FLOW,
) {
    val scope = rememberCoroutineScope()
    val nav = remember {
        WallNav(model, actions, scope) { source, item, startMs, onError, siblingQueue ->
            if (PluginHostGuards.isPluginSource(source.source.kind)) {
                val instanceId = (source as? PluginMediaSource)?.instanceId
                    ?: source.source.id.removePrefix(PluginHost.PLUGIN_SOURCE_PREFIX)
                actions.launchPluginPlayer(
                    instanceId = instanceId,
                    sourceId = source.source.id,
                    itemId = item.id,
                    title = item.title,
                    startMs = startMs,
                    durationMs = item.durationMs,
                    parentId = item.parentId,
                    siblingQueue = siblingQueue,
                    stereoHint = item.stereoHint,
                )
            } else {
                // Started as a library file is: the same resolve, the same failures
                scope.launch {
                    try {
                        val info = resolveLibraryPlaybackInfo(
                            src = source,
                            itemId = item.id,
                            fallbackTitle = null,
                            startMs = startMs,
                            shouldProbeWebDav = false,
                        )
                        // The item's 3D tag (the detail page's 180° / 360° badge) when the
                        // source's playback says none of its own
                        val tagged = if (info.stereoHint == StereoHint.MONO) info.copy(stereoHint = item.stereoHint) else info
                        actions.launchPlayer(tagged, source.source.id, item.id, item.parentId)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        if (onError != null) {
                            onError(e)
                        } else {
                            actions.toast(playFailureText(e, source, AndroidStringLookup(actions.hostActivity)))
                        }
                    }
                }
            }
        }
    }
    val requestedTab by pendingTab.collectAsState()
    LaunchedEffect(requestedTab) {
        requestedTab?.let { target ->
            nav.tab(target)
            actions.consumePendingTab()
        }
    }

    val remoteTarget by actions.pendingRemoteTarget.collectAsState()
    LaunchedEffect(remoteTarget) {
        val target = remoteTarget ?: return@LaunchedEffect
        actions.consumePendingRemoteTarget()
        when (target) {
            is RemoteOpenTarget.LibraryTitle -> nav.openLibraryTitle(target.titleKey)
            is RemoteOpenTarget.SourceItemDetail -> {
                val src = model.source(target.sourceId)
                if (src != null) {
                    nav.detail(
                        src,
                        Item(
                            id = target.itemId,
                            kind = ItemKind.MOVIE,
                            title = target.title.orEmpty(),
                        ),
                    )
                }
            }
            is RemoteOpenTarget.SourceBrowse -> {
                nav.open(
                    Page.Grid(
                        sourceId = target.sourceId,
                        categoryId = target.categoryId,
                        title = target.title?.takeIf { it.isNotBlank() }
                            ?: model.sourceDisplayName(target.sourceId),
                        count = null,
                        initialQuery = target.query,
                        initialSort = target.sort,
                        initialSelections = target.filters,
                    ),
                )
            }
            is RemoteOpenTarget.GlobalSearch -> {
                nav.openSearchWith(
                    query = target.query,
                    targetSourceId = target.targetSourceId,
                    sort = target.sort,
                    filters = target.filters,
                )
            }
            is RemoteOpenTarget.PlaySourceItem -> {
                nav.playLibraryFile(
                    sourceId = target.sourceId,
                    itemId = target.itemId,
                    fallbackTitle = target.title,
                    startMs = target.startMs,
                    parentId = target.parentId,
                    siblingQueue = target.siblingQueue,
                )
            }
        }
    }

    LaunchedEffect(model) {
        var previousVersions: Map<String, Long> = emptyMap()
        model.sourceConfigVersions.collect { versions ->
            for ((sourceId, ver) in versions) {
                if (previousVersions[sourceId] != ver) {
                    val activeIdentity = model.source(sourceId)?.let { System.identityHashCode(it) }
                    nav.evictStaleSourceHolders(sourceId, ver, activeIdentity)
                }
            }
            previousVersions = versions
        }
    }

    // Sources that drop out (hidden, or locked again) take their pages with them
    LaunchedEffect(model) {
        var previous: PrivacySnapshot? = null
        model.privacy.collect { privacy ->
            if (!privacy.loaded) return@collect
            val before = previous
            previous = privacy
            if (before == null) return@collect
            // A hidden protected source drops out of nothing when it locks (it was never shown),
            // so the relock is told by what is protected, not by what dropped out
            if (privacy.relockedSince(before)) {
                nav.onRelocked()
            } else {
                // 忘记密码 locks too; it drops just the pages of what it deletes
                nav.onPrivacyChanged(
                    privacy,
                    dropped = privacy.excludedSourceIds - before.excludedSourceIds,
                    closed = privacy.closedSourceIds - before.closedSourceIds,
                )
            }
        }
    }

    // A player intent from outside that named a locked source waits here for the PIN
    val heldPlayback by pendingPlayback.collectAsState()
    LaunchedEffect(heldPlayback) {
        val pending = heldPlayback ?: return@LaunchedEffect
        actions.consumePendingPlayback()
        val privacy = model.privacy.first { it.loaded }
        val ids = withContext(Dispatchers.IO) {
            PrivacyLaunchGate.pendingSourceIds(actions.hostActivity.applicationContext, pending)
        }
        // A hidden source plays from nowhere, as on the wall; anything else starts once the session is open
        if (privacy.launchVerdict(ids) == LaunchVerdict.BLOCKED) {
            val notice = if (ids.any(privacy::isResetPending)) R.string.privacy_source_deleting_toast else R.string.privacy_launch_hidden_toast
            actions.toast(actions.hostActivity.getString(notice))
            return@LaunchedEffect
        }
        nav.requireUnlock(ids) { actions.startPendingPlayback(pending) }
    }

    val flowState by model.streaming.flow.collectAsState()
    BackHandler(
        enabled = nav.stack.size > 1 || nav.top != Page.Tabs(Tab.Home) || nav.privacyPrompt != null ||
            nav.webDavSheet != null || nav.pluginLogsSheet != null ||
            nav.remoteConsoleSheetOpen || flowState !is StreamFlowState.Idle,
    ) {
        nav.back()
    }
    DesignCanvas {
        Box(Modifier.fillMaxSize()) {
            AnimatedContent(
                nav.top,
                transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
                label = "page",
            ) { page ->
                when (page) {
                    is Page.Tabs -> when (page.tab) {
                        Tab.Home -> HomeScreen(model, nav)
                        Tab.Library -> LibraryScreen(model, nav)
                        Tab.Cast -> CastScreen(model, nav)
                    }
                    is Page.Grid -> GridScreen(model, nav, page)
                    is Page.Detail -> DetailScreen(model, nav, page)
                    is Page.LibraryTitle -> LibraryDetailScreen(model, nav, page)
                    Page.Search -> SearchScreen(model, nav)
                    is Page.PcApps -> PcAppsScreen(model, nav, page)
                    Page.Settings -> SettingsScreen(model, nav)
                    is Page.Sources -> SourcesScreen(model, nav, page.initialTab)
                    Page.AddSource -> AddSourceScreen(model, nav)
                    is Page.PluginForm -> PluginFormScreen(model, nav, page)
                    is Page.SourceEdit -> SourceEditScreen(model, nav, page)
                    is Page.SourceManage -> SourceManageScreen(model, nav, page)
                    is Page.SmbForm -> SmbFormScreen(model, nav, page)
                    is Page.SmbEdit -> SmbEditScreen(model, nav, page)
                    is Page.PluginDetail -> PluginDetailScreen(model, nav, page)
                    is Page.RepoBrowse -> RepoBrowseScreen(model, nav, page)
                    Page.PluginDeveloper -> PluginDeveloperScreen(model, nav)
                    Page.PluginFileInstall -> PluginFileInstallScreen(model, nav)
                }
            }
            nav.webDavSheet?.let { WebDavSheet(model, nav, it) }
            nav.pluginLogsSheet?.let { (pluginId, pluginName) ->
                PluginLogsSheet(
                    pluginId = pluginId,
                    pluginName = pluginName,
                    model = model,
                    onDismiss = { nav.closePluginLogs() },
                    onCleared = { actions.toast(actions.hostActivity.getString(R.string.plugin_logs_cleared)) },
                )
            }
            nav.privacyPrompt?.let { PrivacyPromptHost(model, nav, it) }
            if (nav.remoteConsoleSheetOpen) {
                RemoteConsoleQrDialog(
                    discovery = nav.remoteConsoleDiscovery(),
                    onDismiss = { nav.closeRemoteConsole() },
                )
            }
            nav.fixMatchUndoToast?.let { toast ->
                FixMatchUndoBanner(
                    toast = toast,
                    onUndo = { nav.performFixMatchUndo(toast) },
                    onTimeout = { nav.dismissFixMatchUndoToast(toast.id) },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 36.dp),
                )
            }
        }
    }
}

/**
 * Resolves a non-plugin sibling queue (`Local` / `WebDAV` / `SMB`) while deduplicating entries,
 * skipping empty/unresolvable URIs, and accurately recomputing the index of [itemId].
 * If [itemId] is not present in the filtered queue (or only one playable item survives), degrades
 * cleanly to a single-item queue so playback never binds index `0` to the wrong episode.
 */
internal suspend fun buildResolvedSiblingQueue(
    itemId: String,
    primaryInfo: PlaybackInfo,
    siblingQueue: List<Pair<String, String>>,
    resolveSibling: suspend (sibId: String, sibTitle: String) -> PlaybackInfo?,
): Pair<List<Pair<String, PlaybackInfo>>, Int> {
    if (siblingQueue.size <= 1 || siblingQueue.size > 64) {
        return emptyList<Pair<String, PlaybackInfo>>() to 0
    }
    val resolvedQueue = ArrayList<Pair<String, PlaybackInfo>>(siblingQueue.size)
    val seenIds = HashSet<String>(siblingQueue.size)
    var resolvedIndex = -1
    for ((sibId, sibTitle) in siblingQueue) {
        if (sibId.isBlank() || !seenIds.add(sibId)) continue
        val sibInfo = if (sibId == itemId) {
            primaryInfo
        } else {
            resolveSibling(sibId, sibTitle)
        }
        if (sibInfo != null && sibInfo.hasPlayableUrl) {
            if (sibId == itemId) {
                resolvedIndex = resolvedQueue.size
            }
            resolvedQueue.add(sibId to sibInfo)
        }
    }
    if (resolvedIndex !in resolvedQueue.indices || resolvedQueue.size <= 1) {
        return listOf(itemId to primaryInfo) to 0
    }
    return resolvedQueue to resolvedIndex
}

/**
 * Resolves [PlaybackInfo] for a play the user starts: a merged-library file, or an item browsed
 * in a source's folders (no probe), running a short cancellable reachability probe
 * (WebDAV, SMB: any [ReachabilityProbe]) when [shouldProbeWebDav] is true so offline shares fail fast
 * instead of waiting 60 s.
 * Throws [SourceUnavailableException] on probe timeout so callers treat timeouts as recoverable errors
 * rather than silent coroutine cancellation.
 */
internal suspend fun resolveLibraryPlaybackInfo(
    src: MediaSource,
    itemId: String,
    fallbackTitle: String?,
    startMs: Long,
    shouldProbeWebDav: Boolean,
    probeTimeoutMs: Long = ReachabilityProbe.DEFAULT_PROBE_TIMEOUT_MS,
    onWebDavProbeSuccess: () -> Unit = {},
): PlaybackInfo {
    // Every play the user starts, from the library or a browsed folder, comes through here. An
    // SMB login refused a moment ago is answered from memory so the probe, the format check and
    // the player's own retries that follow do not log in again; the user starting a play is
    // what asks the server once more (the password may have been fixed on the server since)
    (src as? SmbSource)?.forgetRefusedLogin()
    if (shouldProbeWebDav && src is ReachabilityProbe) {
        try {
            withTimeout(probeTimeoutMs + 500L) {
                src.probeReachable(probeTimeoutMs)
            }
        } catch (te: TimeoutCancellationException) {
            throw SourceUnavailableException("${src.source.kind} probe timed out", te)
        }
        onWebDavProbeSuccess()
    }
    return withContext(Dispatchers.IO) {
        val base = src.playback(itemId)
        base.copy(
            title = fallbackTitle?.takeIf { it.isNotBlank() } ?: base.title,
            startPositionMs = startMs,
        )
    }
}

/**
 * What a toast says about a play that could not start when no page shows it inline: a format
 * the player cannot open in its own words, and an SMB or WebDAV failure as
 * [SourceErrorDispatcher] puts it on the library and source pages (the host that cannot be
 * reached, the login the share refused), not a generic 「无法播放」.
 */
internal fun playFailureText(e: Throwable, source: MediaSource, strings: StringLookup): String {
    val kind = source.source.kind
    if (e !is UnsupportedFormatException && kind != SourceKind.SMB && kind != SourceKind.WEBDAV) {
        return strings.get(R.string.wall_play_failed)
    }
    return SourceErrorDispatcher.dispatch(e, kind, source.source.name, strings).message
}

/** "剩 65 分钟": the time left, in whole minutes, rounded up so it never says 0. */
fun minutesLeft(ms: Long): Int = ((ms + 59_999) / 60_000).toInt().coerceAtLeast(1)

/** Resource-backed formatted duration for Compose screens. */
@Composable
fun formatDuration(ms: Long): String {
    val m = (ms / 60_000).toInt()
    return if (m >= 60) {
        stringResource(R.string.duration_hours_minutes, m / 60, m % 60)
    } else {
        stringResource(R.string.duration_minutes, m.coerceAtLeast(1))
    }
}
