package com.limelight.local.wall

import android.app.Application
import androidx.compose.runtime.mutableStateMapOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.limelight.LimeLog
import com.limelight.R
import com.limelight.local.WebDav
import com.limelight.local.library.FileKeyCodec
import com.limelight.local.library.FixMatchApplyResult
import com.limelight.local.library.FixMatchBatchScope
import com.limelight.local.library.FixMatchCandidate
import com.limelight.local.library.FixMatchEpisodePreview
import com.limelight.local.library.FixMatchIdLookupResult
import com.limelight.local.library.FixMatchSearchResult
import com.limelight.local.library.FixMatchUndoToken
import com.limelight.local.library.LibraryFileEntity
import com.limelight.local.library.LibraryFileStats
import com.limelight.local.library.LibraryFixMatchManager
import com.limelight.local.library.LibraryScanner
import com.limelight.local.library.LibrarySortOrder
import com.limelight.local.library.LibrarySourceEntity
import com.limelight.local.library.LibraryTab
import com.limelight.local.library.LibraryTitleCardRow
import com.limelight.local.library.LibraryWatchState
import com.limelight.local.library.MediaStoreLocalLibraryDriver
import com.limelight.local.library.MetaArtCache
import com.limelight.local.library.ScanProgress
import com.limelight.local.library.TitleEntity
import com.limelight.local.library.TitleEpisodeEntity
import com.limelight.local.library.TitleKind
import com.limelight.local.library.TitlePersonEntity
import com.limelight.local.library.TitlePrefsEntity
import com.limelight.local.library.TitleSeasonEntity
import com.limelight.local.library.TmdbClient
import com.limelight.local.library.TmdbProvider
import com.limelight.local.library.TmdbSeasonDetail
import com.limelight.local.library.TmdbStatus
import com.limelight.local.library.WebDavLibraryDriver
import com.limelight.local.media.Artworks
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.ItemNotFoundException
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.MediaSource
import com.limelight.local.media.Shelf
import com.limelight.local.media.SourceKind
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WatchProgress
import com.limelight.local.media.WebDavSource
import com.limelight.local.plugin.InstalledPluginEntity
import com.limelight.local.plugin.PluginCapability
import com.limelight.local.plugin.PluginInstanceEntity
import com.limelight.local.plugin.PluginLogEntry
import com.limelight.local.plugin.PluginManifest
import com.limelight.local.plugin.PluginMediaSource
import com.limelight.local.plugin.PluginRepoEntity
import com.limelight.local.plugin.PluginRepoIndex
import com.limelight.local.search.PluginSearchableSource
import com.limelight.local.search.SearchAggregator
import com.limelight.local.search.SearchConfig
import com.limelight.local.search.SearchHistoryStore
import com.limelight.local.search.SearchSourceClassifier
import com.limelight.local.search.SearchableSource
import com.limelight.local.stream.AndroidPrefsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    data class Ready<T>(val value: T) : Load<T>
    data class Failed(val error: Throwable) : Load<Nothing>
}

/** One 继续观看 card: what it is, where it came from, and where it was left. */
data class Resume(val source: MediaSource, val item: Item, val progress: WatchProgress)

/** Combined Room-only snapshot powering the merged Movie / Series detail screen (zero live I/O). */
data class LibraryTitleBundle(
    val title: TitleEntity?,
    val files: List<LibraryFileEntity>,
    val seasons: List<TitleSeasonEntity>,
    val episodes: List<TitleEpisodeEntity>,
    val people: List<TitlePersonEntity>,
    val prefs: TitlePrefsEntity?,
    val progressList: List<WatchProgress>,
)

/**
 * The wall's state across pages: the sources (local, WebDAV, and enabled plugin
 * instances), each one's home shelves, and 继续观看 from Room. Sources are asked
 * once and kept until the user asks again (重试) or comes back from the player,
 * since remote listings are network round trips.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WallModel(app: Application) : AndroidViewModel(app) {
    private val local = LocalVideoSource(app)
    private val webdav = MutableStateFlow(WebDav.load(app)?.let(::WebDavSource))
    val pluginHost: PluginHost = PluginHost.get(app)
    private val pluginSources = MutableStateFlow<List<MediaSource>>(emptyList())

    private val pluginManager = WallPluginSourceManager(
        scope = viewModelScope,
        openSource = { instanceId -> pluginHost.openSource(instanceId) },
    )

    val sources: StateFlow<List<MediaSource>> = combine(webdav, pluginSources) { wd, plugins ->
        buildList {
            add(local)
            if (wd != null) add(wd)
            addAll(plugins)
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, listOfNotNull(local, webdav.value))

    val installedPlugins: StateFlow<List<InstalledPluginEntity>> =
        pluginHost.database.pluginPackages().observeAll()
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val pluginInstances: StateFlow<List<PluginInstanceEntity>> =
        pluginHost.database.pluginInstances().observeAll()
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _pluginRepos = MutableStateFlow<List<PluginRepoEntity>>(emptyList())
    val pluginRepos: StateFlow<List<PluginRepoEntity>> get() = _pluginRepos

    val shelves = mutableStateMapOf<String, Load<List<Shelf>>>()

    fun knownParentIdsForSource(sourceId: String): Map<String, String?> {
        val out = HashMap<String, String?>()
        val load = shelves[sourceId] as? Load.Ready
        load?.value?.forEach { shelf ->
            shelf.items.forEach { item ->
                if (!item.parentId.isNullOrBlank()) {
                    out[item.id] = item.parentId
                }
            }
        }
        return out
    }

    /** A WebDAV server found on the network while none is set up yet. */
    val discovered = MutableStateFlow<String?>(null)

    val continueWatching: StateFlow<Load<List<Resume>>> = combine(
        WallDatabase.get(app).progress().recent(40), sources,
    ) { rows, srcs -> rows to srcs }
        .flatMapLatest { (rows, srcs) ->
            val progressDao = WallDatabase.get(app).progress()
            ContinueWatchingResolver.resolveFlow(
                rows = rows,
                sources = srcs,
                cachedItems = snapshotCachedShelfItems(),
                runForSource = { kind, block -> pluginManager.runWithConcurrencyLimit(kind, block) },
                onItemNotFound = { p ->
                    withContext(Dispatchers.IO) { progressDao.delete(p.sourceId, p.itemId) }
                },
            ).map { Load.Ready(it) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), Load.Loading)

    val streaming = com.limelight.local.stream.StreamingController(app) {
        reloadSavedWebDav()
    }

    val searchHistory = SearchHistoryStore(
        historyStore = AndroidPrefsStore.namedPrefs(app, SearchHistoryStore.PREFS_NAME),
        settingsStore = AndroidPrefsStore.defaultPrefs(app),
    )

    val searchAggregator = SearchAggregator(scope = viewModelScope)

    /** Serial FIFO queue for LibraryScanner scan/remove mutations so save -> remove never races. */
    private val libraryMutationQueue = LibrarySourceMutationQueue(viewModelScope, Dispatchers.IO)

    private val _tmdbClient = MutableStateFlow<TmdbClient?>(null)
    val tmdbClient: StateFlow<TmdbClient?> get() = _tmdbClient

    private val _libraryScanProgress = MutableStateFlow<Map<String, ScanProgress>>(emptyMap())
    val libraryScanProgress: StateFlow<Map<String, ScanProgress>> get() = _libraryScanProgress

    private val _lastLibraryTab = MutableStateFlow<LibraryTab?>(cachedLastLibraryTab)
    val lastLibraryTab: StateFlow<LibraryTab?> get() = _lastLibraryTab

    @Volatile
    private var lastKnownWebDavName: String? = webdav.value?.source?.name

    /** Live per-source scan metadata from Room (`library_sources`). */
    val librarySourcesMeta: StateFlow<Map<String, LibrarySourceEntity>> =
        WallDatabase.get(app).librarySources().observeAll()
            .map { rows -> rows.associateBy { it.sourceId } }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** Watch progress rows for "Other videos" (`titleKey IS NULL`). */
    val otherVideosProgressMap: StateFlow<Map<Pair<String, String>, WatchProgress>> =
        WallDatabase.get(app).progress().observeForOtherVideos(500)
            .map { rows -> rows.associateBy { it.sourceId to it.itemId } }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** Live library scan counts for Settings › 资料来源. */
    val libraryStats: StateFlow<LibraryFileStats> =
        WallDatabase.get(app).libraryFiles().observeStats()
            .distinctUntilChanged()
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5000),
                LibraryFileStats(total = 0, matched = 0, unmatched = 0, pending = 0),
            )

    /** Live list of unmatched files for Settings › 资料来源 › 没认出的 (collected lazily only when opened). */
    fun observeUnmatchedFilesForSettings(): Flow<List<LibraryFileEntity>> =
        WallDatabase.get(getApplication()).libraryFiles().observeUnmatchedForSettings()
            .distinctUntilChanged()

    @Volatile
    private var fixMatchManagerCache: LibraryFixMatchManager? = null

    private suspend fun getOrCreateFixMatchManager(): LibraryFixMatchManager {
        fixMatchManagerCache?.let { return it }
        return withContext(Dispatchers.IO) {
            fixMatchManagerCache ?: synchronized(this@WallModel) {
                fixMatchManagerCache ?: run {
                    val app = getApplication<Application>()
                    val client = _tmdbClient.value ?: TmdbClient.get(app).also { _tmdbClient.value = it }
                    LibraryFixMatchManager(
                        database = WallDatabase.get(app),
                        tmdbProvider = TmdbProvider(client),
                        onPrefetchPoster = { posterUrl ->
                            Artworks.prefetchMetaPoster(app, posterUrl)
                        },
                    ).also { fixMatchManagerCache = it }
                }
            }
        }
    }

    suspend fun fixMatchSearch(query: String, kind: TitleKind): FixMatchSearchResult =
        getOrCreateFixMatchManager().searchCandidates(query, kind)

    suspend fun fixMatchLookupById(digits: String, kind: TitleKind): FixMatchIdLookupResult =
        getOrCreateFixMatchManager().lookupByTmdbId(digits, kind)

    suspend fun fixMatchFindBatchScope(targetFile: LibraryFileEntity): FixMatchBatchScope =
        getOrCreateFixMatchManager().findBatchScope(targetFile)

    suspend fun fixMatchApply(
        targetFile: LibraryFileEntity,
        candidate: FixMatchCandidate,
        applyToSiblings: Boolean,
    ): FixMatchApplyResult =
        getOrCreateFixMatchManager().applyMatch(targetFile, candidate, applyToSiblings)

    suspend fun fixMatchMarkOther(
        targetFile: LibraryFileEntity,
        applyToSiblings: Boolean,
    ): FixMatchApplyResult =
        getOrCreateFixMatchManager().markAsOther(targetFile, applyToSiblings)

    suspend fun fixMatchPreviewEpisode(
        file: LibraryFileEntity,
        season: Int,
        episode: Int,
        seasonCache: MutableMap<Int, TmdbSeasonDetail?>? = null,
    ): FixMatchEpisodePreview =
        getOrCreateFixMatchManager().previewEpisodeAdjustment(file, season, episode, seasonCache)

    suspend fun fixMatchAdjustEpisode(
        file: LibraryFileEntity,
        season: Int,
        episode: Int,
        seasonCache: MutableMap<Int, TmdbSeasonDetail?>? = null,
    ): FixMatchApplyResult =
        getOrCreateFixMatchManager().adjustEpisodeNumber(file, season, episode, seasonCache)

    suspend fun fixMatchUndo(token: FixMatchUndoToken) {
        getOrCreateFixMatchManager().undo(token)
    }

    /** Local-only recent watch history (both in-progress and finished) for Search idle screen. */
    val recentWatchProgress: StateFlow<List<WatchProgress>> =
        WallDatabase.get(app).progress().recent(SearchConfig.MAX_IDLE_RECENT_WATCHED * 2)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Lookup map of local watch progress keyed by `(sourceId, itemId)` for Search direct-play & progress bars. */
    val recentWatchProgressMap: StateFlow<Map<Pair<String, String>, WatchProgress>> =
        WallDatabase.get(app).progress().recent(200)
            .map { rows -> rows.associateBy { it.sourceId to it.itemId } }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    fun setRememberSearchHistory(enabled: Boolean) {
        searchHistory.setRememberEnabled(enabled)
    }

    /**
     * Resolves the currently live [PluginMediaSource] directly from [pluginHost] (bypassing any
     * stale [sources] snapshot while async post-login reconciliation is still running) so Search
     * retry and post-login refresh never execute against a shut-down runtime.
     */
    suspend fun resolveFreshSearchableSource(
        sourceId: String,
        genericPluginLabel: String,
    ): SearchableSource? {
        val plugin = try {
            pluginHost.openSourceBySourceId(sourceId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } ?: return null
        if (plugin.isClosed || !plugin.capabilities.contains(PluginCapability.SEARCH)) return null
        val inst = runCatching {
            withContext(Dispatchers.IO) { pluginHost.store.getInstance(plugin.instanceId) }
        }.getOrNull()
        return PluginSearchableSource(
            plugin = plugin,
            typeLabel = SearchSourceClassifier.typeLabelFor(plugin, genericPluginLabel),
            knownNeedsAuth = inst?.authState == "NEEDS_AUTH",
        )
    }

    init {
        refreshAll()
        viewModelScope.launch {
            pluginHost.awaitBuiltInReady()
            refreshPluginRepos()
            combine(
                pluginHost.database.pluginPackages().observeAll(),
                pluginHost.database.pluginInstances().observeAll(),
                pluginHost.pendingInstanceIds,
                pluginHost.changes,
            ) { pkgs, insts, pendingIds, _ -> Triple(pkgs, insts, pendingIds) }
                .collect { (pkgs, insts, pendingIds) ->
                    refreshPluginRepos()
                    val reconciled = pluginManager.reconcile(pkgs, insts, pendingIds)
                    reconciled.removedSourceIds.forEach {
                        shelves.remove(it)
                        searchAggregator.invalidateSourceCache(it)
                    }
                    reconciled.changedSourceIds.forEach { searchAggregator.invalidateSourceCache(it) }
                    pluginSources.value = reconciled.sources
                    reconciled.sources.forEach { src ->
                        if (src.source.id in reconciled.changedSourceIds || shelves[src.source.id] == null) {
                            pluginManager.refreshSource(src, shelves)
                        }
                    }
                }
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { MetaArtCache.trimDefault(app) }
            val uiPrefs = AndroidPrefsStore.namedPrefs(app, LIBRARY_UI_PREFS)
            val restoredTab = LibraryTab.fromPref(uiPrefs.getString(KEY_LAST_LIBRARY_TAB, null))
            cachedLastLibraryTab = restoredTab
            if (_lastLibraryTab.value == null) {
                _lastLibraryTab.value = restoredTab
            }
            _tmdbClient.value = TmdbClient.get(app)
            val scanner = LibraryScanner.get(app)
            scanner.progress.collect { _libraryScanProgress.value = it }
        }
        if (webdav.value == null) {
            viewModelScope.launch(Dispatchers.IO) {
                discovered.value = WebDav.discover(app, 4000)
                LimeLog.info("depth3d: webdav discovery -> ${discovered.value}")
            }
        }
    }

    override fun onCleared() {
        libraryMutationQueue.close()
        searchAggregator.cancelActive()
        pluginManager.cancelAll()
        streaming.onDestroy()
        super.onCleared()
    }

    fun reloadSavedWebDav() {
        val loaded = WebDav.load(getApplication())
        val nextSource = loaded?.let(::WebDavSource)
        if (nextSource != null) {
            lastKnownWebDavName = nextSource.source.name
        }
        webdav.value = nextSource
        if (loaded != null) {
            discovered.value = null
            refresh(WebDavSource.ID)
            libraryMutationQueue.enqueue {
                LibraryScanner.get(getApplication()).scanSource(WebDavLibraryDriver(loaded))
            }
        } else {
            pluginManager.cancelSource(WebDavSource.ID)
            shelves.remove(WebDavSource.ID)
            libraryMutationQueue.enqueue {
                LibraryScanner.get(getApplication()).removeSource(WebDavSource.ID)
            }
        }
    }

    /**
     * Triggers background incremental scans when the wall comes to foreground for sources whose
     * last successful scan is older than 6 hours. Serialized through [libraryMutationQueue] so
     * concurrent WebDAV save/remove mutations execute in strict FIFO order.
     */
    fun triggerStaleLibraryScans() {
        libraryMutationQueue.enqueue {
            val app = getApplication<Application>()
            val scanner = LibraryScanner.get(app)
            if (LocalVideoSource.hasPermission(app)) {
                scanner.scanIfStale(LocalVideoSource.ID) { MediaStoreLocalLibraryDriver(app) }
            }
            WebDav.load(app)?.let { server ->
                scanner.scanIfStale(WebDavSource.ID) { WebDavLibraryDriver(server) }
            }
        }
    }

    fun source(id: String): MediaSource? = sources.value.firstOrNull { it.source.id == id }

    fun refreshAll() {
        sources.value.forEach { refresh(it.source.id) }
    }

    fun refresh(sourceId: String) {
        val src = source(sourceId) ?: return
        pluginManager.refreshSource(src, shelves)
    }

    fun pluginIdForSource(source: MediaSource): String? = pluginManager.pluginIdForSource(source)

    fun needsPermissionReconfirm(source: MediaSource): Boolean {
        val pluginId = pluginIdForSource(source) ?: return false
        return installedPlugins.value.firstOrNull { it.pluginId == pluginId }?.needsPermissionReconfirm == true
    }

    fun pluginDisplayName(pluginId: String): String {
        val entity = installedPlugins.value.firstOrNull { it.pluginId == pluginId } ?: return pluginId
        return runCatching { pluginHost.localizeManifest(entity).name }.getOrDefault(entity.name)
    }

    suspend fun disablePluginForSource(source: MediaSource): String? {
        val pluginId = pluginIdForSource(source) ?: return null
        val name = pluginDisplayName(pluginId)
        withContext(Dispatchers.IO) {
            pluginHost.packageManager().setPluginEnabled(pluginId, false)
        }
        pluginHost.notifyChanged()
        return name
    }

    fun recentLogsForPlugin(pluginId: String): List<PluginLogEntry> = pluginHost.recentLogs(pluginId)

    fun clearLogsForPlugin(pluginId: String) = pluginHost.clearLogs(pluginId)

    fun localizedManifestFor(entity: InstalledPluginEntity): PluginManifest =
        runCatching { pluginHost.localizeManifest(entity) }
            .getOrElse { com.limelight.local.plugin.ManifestParser.parseAndValidate(entity.manifestJson) }

    suspend fun refreshPluginRepos() {
        _pluginRepos.value = withContext(Dispatchers.IO) {
            pluginHost.database.pluginRepos().listAll()
        }
    }

    suspend fun syncPluginRepo(url: String): PluginRepoIndex {
        val index = withContext(Dispatchers.IO) {
            pluginHost.packageManager().syncRepository(url.trim())
        }
        refreshPluginRepos()
        pluginHost.notifyChanged()
        return index
    }

    suspend fun removePluginRepo(url: String) {
        withContext(Dispatchers.IO) {
            pluginHost.database.pluginRepos().delete(url)
        }
        refreshPluginRepos()
        pluginHost.notifyChanged()
    }

    suspend fun setPluginEnabled(pluginId: String, enabled: Boolean) {
        withContext(Dispatchers.IO) {
            pluginHost.packageManager().setPluginEnabled(pluginId, enabled)
        }
        pluginHost.notifyChanged()
    }

    suspend fun confirmPluginPermissions(pluginId: String, expectedSha256: String? = null) {
        withContext(Dispatchers.IO) {
            pluginHost.packageManager().confirmPermissions(pluginId, expectedSha256 = expectedSha256)
        }
        pluginHost.notifyChanged()
    }

    suspend fun uninstallPlugin(entity: InstalledPluginEntity) {
        val strings = com.limelight.local.stream.AndroidStringLookup(getApplication())
        withContext(Dispatchers.IO) {
            PluginInstallGuard.uninstallIfAllowed(pluginHost.packageManager(), entity, strings)
        }
        pluginHost.notifyChanged()
    }

    suspend fun deletePluginInstance(instanceId: String) {
        withContext(Dispatchers.IO) {
            pluginHost.packageManager().deleteInstance(instanceId)
        }
        shelves.remove(PluginMediaSource.sourceIdFor(instanceId))
        pluginHost.notifyChanged()
    }

    suspend fun renamePluginInstance(instanceId: String, newName: String) {
        withContext(Dispatchers.IO) {
            val pm = pluginHost.packageManager()
            val cfg = pm.getInstanceConfig(instanceId)
            pm.updateInstanceConfig(
                instanceId = instanceId,
                displayName = newName.trim(),
                config = cfg,
            )
        }
        pluginHost.notifyChanged()
    }

    fun progress(sourceId: String, itemId: String): Flow<WatchProgress?> =
        WallDatabase.get(getApplication()).progress().observe(sourceId, itemId)

    fun progressMapForSource(sourceId: String): Flow<Map<String, WatchProgress>> =
        WallDatabase.get(getApplication()).progress().recent(200).mapLatest { rows ->
            rows.asSequence().filter { it.sourceId == sourceId }.associateBy { it.itemId }
        }.distinctUntilChanged()

    suspend fun clearProgress(sourceId: String, itemId: String) {
        withContext(Dispatchers.IO) {
            WallDatabase.get(getApplication()).progress().delete(sourceId, itemId)
        }
    }

    fun setLastLibraryTab(tab: LibraryTab) {
        cachedLastLibraryTab = tab
        _lastLibraryTab.value = tab
        viewModelScope.launch(Dispatchers.IO) {
            AndroidPrefsStore.namedPrefs(getApplication(), LIBRARY_UI_PREFS)
                .putString(KEY_LAST_LIBRARY_TAB, tab.prefValue)
        }
    }

    /** Raw Room count Flow (re-emits on any titles/library_files change to trigger paged reloads). */
    fun observeLibraryTitleCount(kind: TitleKind, sourceId: String?): Flow<Int> =
        WallDatabase.get(getApplication()).titles().observeActiveTitleCount(kind.name, sourceId)

    /** Raw Room count Flow for 其他视频. */
    fun observeLibraryOtherCount(sourceId: String?): Flow<Int> =
        WallDatabase.get(getApplication()).libraryFiles().observeOtherVideoCount(sourceId)

    fun observeTitleCountsBySource(kind: TitleKind): Flow<Map<String, Int>> =
        WallDatabase.get(getApplication()).titles().observeActiveTitleCountsBySource(kind.name)
            .map { rows -> rows.associate { it.sourceId to it.itemCount } }
            .distinctUntilChanged()

    fun observeOtherCountsBySource(): Flow<Map<String, Int>> =
        WallDatabase.get(getApplication()).libraryFiles().observeOtherVideoCountsBySource()
            .map { rows -> rows.associate { it.sourceId to it.itemCount } }
            .distinctUntilChanged()

    fun observeActiveWorkCountBySource(sourceId: String): Flow<Int> =
        WallDatabase.get(getApplication()).titles().observeActiveWorkCountBySource(sourceId)
            .distinctUntilChanged()

    suspend fun loadLibraryTitlePage(
        kind: TitleKind,
        sourceId: String?,
        sort: LibrarySortOrder,
        limit: Int,
        offset: Int,
    ): List<LibraryTitleCardRow> = withContext(Dispatchers.IO) {
        val dao = WallDatabase.get(getApplication()).titles()
        when (sort) {
            LibrarySortOrder.RECENT_ADDED -> dao.queryActiveTitlePageByRecent(kind.name, sourceId, limit, offset)
            LibrarySortOrder.NAME -> dao.queryActiveTitlePageByName(kind.name, sourceId, limit, offset)
            LibrarySortOrder.YEAR -> dao.queryActiveTitlePageByYear(kind.name, sourceId, limit, offset)
            LibrarySortOrder.RATING -> dao.queryActiveTitlePageByRating(kind.name, sourceId, limit, offset)
        }
    }

    suspend fun loadLibraryOtherPage(
        sourceId: String?,
        sort: LibrarySortOrder,
        limit: Int,
        offset: Int,
    ): List<LibraryFileEntity> = withContext(Dispatchers.IO) {
        val dao = WallDatabase.get(getApplication()).libraryFiles()
        when (sort) {
            LibrarySortOrder.NAME -> dao.queryOtherVideosPageByName(sourceId, limit, offset)
            LibrarySortOrder.YEAR -> dao.queryOtherVideosPageByYear(sourceId, limit, offset)
            LibrarySortOrder.RECENT_ADDED, LibrarySortOrder.RATING ->
                dao.queryOtherVideosPageByRecent(sourceId, limit, offset)
        }
    }

    /** Authoritative DB existence check for loaded title keys (chunks at 500 to stay below SQLite bind limits). */
    suspend fun findExistingLibraryTitleKeys(
        kind: TitleKind,
        sourceId: String?,
        keys: Collection<String>,
    ): Set<String> = withContext(Dispatchers.IO) {
        if (keys.isEmpty()) return@withContext emptySet()
        val dao = WallDatabase.get(getApplication()).titles()
        val existing = HashSet<String>(keys.size)
        for (chunk in keys.distinct().chunked(500)) {
            existing.addAll(dao.listExistingActiveTitleKeys(kind.name, sourceId, chunk))
        }
        existing
    }

    /** Authoritative DB existence check for loaded other-video composite keys (`"$sourceId\u0000$itemId"`). */
    suspend fun findExistingLibraryOtherKeys(
        sourceId: String?,
        keys: Collection<String>,
    ): Set<String> = withContext(Dispatchers.IO) {
        if (keys.isEmpty()) return@withContext emptySet()
        val requested = keys.toHashSet()
        val itemIds = keys.mapNotNull { k ->
            val sep = k.indexOf('\u0000')
            if (sep >= 0 && sep + 1 < k.length) k.substring(sep + 1) else null
        }.distinct()
        if (itemIds.isEmpty()) return@withContext emptySet()
        val dao = WallDatabase.get(getApplication()).libraryFiles()
        val existing = HashSet<String>(keys.size)
        for (chunk in itemIds.chunked(500)) {
            for (row in dao.listExistingOtherVideoKeys(sourceId, chunk)) {
                val encoded = "${row.sourceId}\u0000${row.itemId}"
                if (encoded in requested) existing.add(encoded)
            }
        }
        existing
    }

    fun observeLibraryTitleBundle(titleKey: String): Flow<LibraryTitleBundle> {
        val db = WallDatabase.get(getApplication())
        val workFlow = combine(
            db.titles().observe(titleKey),
            db.libraryFiles().observeActiveByTitleKey(titleKey),
            db.titles().observeSeasons(titleKey),
            db.titles().observeEpisodes(titleKey),
        ) { title, files, seasons, episodes ->
            WorkPart(title, files, seasons, episodes)
        }
        val extraFlow = combine(
            db.titles().observePeople(titleKey),
            db.titlePrefs().observe(titleKey),
            db.progress().observeForTitle(titleKey),
        ) { people, prefs, progress ->
            ExtraPart(people, prefs, progress)
        }
        return combine(workFlow, extraFlow) { work, extra ->
            LibraryTitleBundle(
                title = work.title,
                files = work.files,
                seasons = work.seasons,
                episodes = work.episodes,
                people = extra.people,
                prefs = extra.prefs,
                progressList = extra.progress,
            )
        }.distinctUntilChanged()
    }

    private data class WorkPart(
        val title: TitleEntity?,
        val files: List<LibraryFileEntity>,
        val seasons: List<TitleSeasonEntity>,
        val episodes: List<TitleEpisodeEntity>,
    )

    private data class ExtraPart(
        val people: List<TitlePersonEntity>,
        val prefs: TitlePrefsEntity?,
        val progress: List<WatchProgress>,
    )

    suspend fun lookupTitleKeyForFile(sourceId: String, itemId: String): String? =
        withContext(Dispatchers.IO) {
            WallDatabase.get(getApplication()).libraryFiles().getTitleKey(sourceId, itemId)
        }

    suspend fun setTitleFavorite(titleKey: String, favorite: Boolean) {
        withContext(Dispatchers.IO) {
            WallDatabase.get(getApplication()).titlePrefs()
                .setFavorite(titleKey, if (favorite) System.currentTimeMillis() else null)
        }
    }

    suspend fun setPreferredMovieFile(titleKey: String, sourceId: String, itemId: String) {
        withContext(Dispatchers.IO) {
            WallDatabase.get(getApplication()).titlePrefs()
                .setPreferredFile(titleKey, FileKeyCodec.encode(sourceId, itemId))
        }
    }

    suspend fun setPreferredSeriesSource(titleKey: String, sourceId: String) {
        withContext(Dispatchers.IO) {
            WallDatabase.get(getApplication()).titlePrefs()
                .setPreferredSourceId(titleKey, sourceId)
        }
    }

    suspend fun dismissTitleFromUpNext(titleKey: String) {
        withContext(Dispatchers.IO) {
            WallDatabase.get(getApplication()).titlePrefs()
                .setUpNextDismissedAt(titleKey, System.currentTimeMillis())
        }
    }

    suspend fun markLibraryFileWatched(
        file: LibraryFileEntity,
        displayTitle: String,
        fallbackRuntimeMin: Int? = null,
        parentId: String? = null,
    ) {
        withContext(Dispatchers.IO) {
            val dur = LibraryWatchState.fallbackDurationMsForMarkWatched(file, fallbackRuntimeMin)
            WallDatabase.get(getApplication()).progress().upsert(
                WatchProgress(
                    sourceId = file.sourceId,
                    itemId = file.itemId,
                    title = displayTitle.ifBlank { file.fileName },
                    positionMs = dur,
                    durationMs = dur,
                    updatedAt = System.currentTimeMillis(),
                    parentId = parentId,
                ),
            )
        }
    }

    suspend fun markLibraryFileUnwatched(sourceId: String, itemId: String) {
        clearProgress(sourceId, itemId)
    }

    suspend fun retryTmdbNow(): TmdbStatus = withContext(Dispatchers.IO) {
        val app = getApplication<Application>()
        val client = _tmdbClient.value ?: TmdbClient.get(app).also { _tmdbClient.value = it }
        val status = client.retryNow()
        if (status is TmdbStatus.Ok) {
            LibraryScanner.get(app).processPendingWithTmdb()
        }
        status
    }

    fun isSourceUnavailable(sourceId: String): Boolean {
        val src = source(sourceId) ?: return true
        val shelfLoad = shelves[src.source.id]
        if (shelfLoad is Load.Failed) return true
        if (shelfLoad is Load.Ready) return false
        if (sourceId != LocalVideoSource.ID && librarySourcesMeta.value[sourceId]?.lastError != null) {
            return true
        }
        return false
    }

    fun sourceDisplayName(sourceId: String): String {
        source(sourceId)?.source?.name?.let { return it }
        val app = getApplication<Application>()
        return when (sourceId) {
            LocalVideoSource.ID -> app.getString(R.string.source_local_name)
            WebDavSource.ID -> lastKnownWebDavName ?: app.getString(R.string.source_webdav_fallback_name)
            else -> sourceId
        }
    }

    companion object {
        private const val LIBRARY_UI_PREFS = "depth3d_library_ui"
        private const val KEY_LAST_LIBRARY_TAB = "last_library_tab"

        @Volatile
        private var cachedLastLibraryTab: LibraryTab? = null
    }

    /**
     * Saves a WebDAV server after checking that it answers, so a wrong
     * password shows up here and not as a broken row on the wall.
     */
    suspend fun connectWebDav(base: String, user: String, pass: String) {
        val server = WebDav.Server(base, user, pass)
        withContext(Dispatchers.IO) {
            WebDav.list(server, "/")
            WebDav.save(getApplication(), server)
        }
        val ws = WebDavSource(server)
        lastKnownWebDavName = ws.source.name
        webdav.value = ws
        discovered.value = null
        refresh(WebDavSource.ID)
        libraryMutationQueue.enqueue {
            LibraryScanner.get(getApplication()).scanSource(WebDavLibraryDriver(server))
        }
    }

    fun savedWebDav(): WebDav.Server? = WebDav.load(getApplication())

    private fun snapshotCachedShelfItems(): Map<Pair<String, String>, Item> {
        val out = HashMap<Pair<String, String>, Item>()
        for ((sourceId, load) in shelves) {
            val list = (load as? Load.Ready)?.value ?: continue
            for (shelf in list) {
                for (item in shelf.items) {
                    out[sourceId to item.id] = item
                }
            }
        }
        return out
    }
}

/**
 * Strictly FIFO serial queue for [LibraryScanner] source mutations (`scanSource`, `scanIfStale`,
 * `removeSource`). Prevents rapid WebDAV save -> remove or remove -> save sequences dispatched
 * from different coroutines from reordering and resurrecting deleted source rows.
 */
internal class LibrarySourceMutationQueue(
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val channel = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val worker: Job = scope.launch(dispatcher) {
        for (action in channel) {
            try {
                action()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                LimeLog.warning("depth3d: library source mutation failed: ${t.javaClass.simpleName}")
            }
        }
    }

    fun enqueue(action: suspend () -> Unit) {
        channel.trySend(action)
    }

    /** Suspends until all actions enqueued before this call have completed. */
    suspend fun drain() {
        val marker = CompletableDeferred<Unit>()
        channel.send { marker.complete(Unit) }
        marker.await()
    }

    fun close() {
        channel.close()
        worker.cancel()
    }
}

/**
 * Two-phase parallel resolver for 继续观看 (#4):
 * 1. Emits immediate cards from [WatchProgress] (reusing any already-loaded shelf item metadata
 *    when cached, or title/duration from Room) so Home never spins waiting on offline/slow plugins.
 * 2. Resolves `src.detail(itemId)` concurrently per source with a per-item timeout
 *    ([perItemTimeoutMs]), bounded for plugins via [runForSource], deleting stale rows on
 *    [ItemNotFoundException], and stopping as soon as the top [limit] non-dropped items settle.
 *
 * Note: `WatchProgress` (WallDatabase v2) stores `title` and `durationMs` without an artwork
 * column; cover art is reused from in-memory shelf cache when present and otherwise enriched
 * asynchronously from `detail()`.
 */
object ContinueWatchingResolver {
    const val DEFAULT_LIMIT = 12
    const val DEFAULT_PER_ITEM_TIMEOUT_MS = 3_500L

    private sealed interface EntryState {
        data class Pending(val resume: Resume) : EntryState
        data class Resolved(val resume: Resume) : EntryState
        data class Fallback(val resume: Resume) : EntryState
        data object Dropped : EntryState
    }

    fun resolveFlow(
        rows: List<WatchProgress>,
        sources: List<MediaSource>,
        cachedItems: Map<Pair<String, String>, Item> = emptyMap(),
        runForSource: suspend (SourceKind, suspend () -> Item) -> Item = { _, block -> block() },
        onItemNotFound: suspend (WatchProgress) -> Unit = {},
        perItemTimeoutMs: Long = DEFAULT_PER_ITEM_TIMEOUT_MS,
        limit: Int = DEFAULT_LIMIT,
    ): Flow<List<Resume>> = channelFlow {
        val srcById = sources.associateBy { it.source.id }
        val candidates = rows.mapNotNull { p ->
            if (!p.resumable) return@mapNotNull null
            val src = srcById[p.sourceId] ?: return@mapNotNull null
            src to p
        }
        if (candidates.isEmpty()) {
            send(emptyList())
            return@channelFlow
        }

        val stateMutex = Mutex()
        val states = Array<EntryState>(candidates.size) { idx ->
            val (src, p) = candidates[idx]
            val cached = cachedItems[p.sourceId to p.itemId]
            val initialItem = when {
                cached != null && cached.parentId.isNullOrBlank() && !p.parentId.isNullOrBlank() ->
                    cached.copy(parentId = p.parentId)
                cached != null -> cached
                else -> Item(
                    id = p.itemId,
                    kind = ItemKind.VIDEO,
                    title = p.title.ifBlank { p.itemId },
                    durationMs = p.durationMs.takeIf { it > 0L },
                    parentId = p.parentId,
                )
            }
            EntryState.Pending(Resume(src, initialItem, p))
        }

        fun visibleLocked(): List<Resume> {
            val out = ArrayList<Resume>(limit)
            for (st in states) {
                if (out.size >= limit) break
                when (st) {
                    is EntryState.Pending -> out += st.resume
                    is EntryState.Resolved -> out += st.resume
                    is EntryState.Fallback -> out += st.resume
                    EntryState.Dropped -> Unit
                }
            }
            return out
        }

        fun settledBeforeLocked(index: Int): Int {
            var count = 0
            for (i in 0 until index) {
                when (states[i]) {
                    is EntryState.Resolved, is EntryState.Fallback -> count++
                    is EntryState.Pending, EntryState.Dropped -> Unit
                }
            }
            return count
        }

        fun topSettledLocked(): Boolean {
            var kept = 0
            for (st in states) {
                when (st) {
                    is EntryState.Pending -> return false
                    is EntryState.Resolved, is EntryState.Fallback -> {
                        kept++
                        if (kept >= limit) return true
                    }
                    EntryState.Dropped -> Unit
                }
            }
            return true
        }

        // Phase 1: emit immediate cards from WatchProgress + shelf cache with zero network wait
        var lastSent = stateMutex.withLock { visibleLocked() }
        send(lastSent)

        // Phase 2: resolve details concurrently per source with per-item timeout; stop once top [limit] settle
        val indicesBySource = LinkedHashMap<String, MutableList<Int>>()
        candidates.forEachIndexed { idx, (src, _) ->
            indicesBySource.getOrPut(src.source.id) { ArrayList() }.add(idx)
        }

        val workersJob = Job(coroutineContext[Job])
        val workers = indicesBySource.values.map { indices ->
            launch(workersJob) {
                for (idx in indices) {
                    val skip = stateMutex.withLock {
                        topSettledLocked() || settledBeforeLocked(idx) >= limit
                    }
                    if (skip) break
                    val (src, p) = candidates[idx]
                    val outcome: EntryState = try {
                        val detailed = withTimeoutOrNull(perItemTimeoutMs) {
                            runForSource(src.source.kind) { src.detail(p.itemId) }
                        }
                        if (detailed != null) {
                            val mergedDetail = if (detailed.parentId.isNullOrBlank() && !p.parentId.isNullOrBlank()) {
                                detailed.copy(parentId = p.parentId)
                            } else {
                                detailed
                            }
                            EntryState.Resolved(Resume(src, mergedDetail, p))
                        } else {
                            val prev = (states[idx] as? EntryState.Pending)?.resume
                                ?: Resume(
                                    src,
                                    Item(p.itemId, ItemKind.VIDEO, p.title.ifBlank { p.itemId }, parentId = p.parentId),
                                    p,
                                )
                            EntryState.Fallback(prev)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: ItemNotFoundException) {
                        runCatching { onItemNotFound(p) }
                        EntryState.Dropped
                    } catch (_: Exception) {
                        val prev = (states[idx] as? EntryState.Pending)?.resume
                            ?: Resume(
                                src,
                                Item(p.itemId, ItemKind.VIDEO, p.title.ifBlank { p.itemId }, parentId = p.parentId),
                                p,
                            )
                        EntryState.Fallback(prev)
                    }

                    var toEmit: List<Resume>? = null
                    var allTopDone = false
                    stateMutex.withLock {
                        states[idx] = outcome
                        val nowVisible = visibleLocked()
                        if (nowVisible != lastSent) {
                            lastSent = nowVisible
                            toEmit = nowVisible
                        }
                        allTopDone = topSettledLocked()
                    }
                    if (toEmit != null) {
                        send(toEmit!!)
                    }
                    if (allTopDone) {
                        workersJob.cancel()
                        break
                    }
                }
            }
        }
        workers.forEach { it.join() }
    }
}
