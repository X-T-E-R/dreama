package com.limelight.local.plugin

import android.content.Context
import com.limelight.local.media.Category
import com.limelight.local.media.FilterSelection
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.MediaSource
import com.limelight.local.media.Page
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.QueryableMediaSource
import com.limelight.local.media.Shelf
import com.limelight.local.media.Source
import com.limelight.local.media.SourceBrowseSpec
import com.limelight.local.media.SourceFilterWireCodec
import com.limelight.local.media.SourceKind
import com.limelight.local.media.SourceNeedsAuthException
import com.limelight.local.media.SourceUnsupportedException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.io.Closeable
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

interface PluginSearchCapability {
    suspend fun search(
        query: String,
        cursor: String? = null,
        kind: ItemKind? = null,
        sort: String? = null,
        filters: Map<String, FilterSelection> = emptyMap(),
        filtersSpec: FiltersSpec? = null,
    ): Page<Item>
    suspend fun suggest(query: String): List<String>
}

interface PluginProgressCapability {
    suspend fun reportProgress(
        itemId: String,
        positionMs: Long,
        durationMs: Long,
        event: ProgressEvent,
        session: String? = null,
    )
}

interface PluginFavoritesCapability {
    suspend fun setFavorite(itemId: String, favorite: Boolean)
}

interface PluginPlayedCapability {
    suspend fun setPlayed(itemId: String, played: Boolean)
}

interface PluginFiltersCapability {
    suspend fun filters(categoryId: String): FiltersSpec
}

interface PluginDanmakuCapability {
    suspend fun danmaku(itemId: String, fromMs: Long, toMs: Long): List<DanmakuItem>
}

interface PluginCategoriesCapability {
    suspend fun categories(): List<Category>
}

interface PluginMetadataCapability {
    suspend fun matchMetadata(
        query: String,
        year: Int? = null,
        kind: String,
        language: String,
        timeoutMs: Long = PluginMediaSource.METADATA_CALL_TIMEOUT_MS,
    ): List<PluginMetaCandidate>

    suspend fun metadataDetail(
        id: String,
        kind: String,
        language: String,
        timeoutMs: Long = PluginMediaSource.METADATA_CALL_TIMEOUT_MS,
    ): PluginMetaDetail
}

interface PluginAuthCapability {
    val authMode: PluginAuthMode
    suspend fun loginForm(): FormLoginResult
    suspend fun loginQrStart(): QrLoginStart
    suspend fun loginDeviceStart(): DeviceLoginStart
    suspend fun loginPoll(state: String): LoginPollResult
    suspend fun logout()
}

/**
 * Adapts one installed plugin instance to depth3d's standard [MediaSource]
 * interface and exposes all protocol v1 optional capabilities, auth flows,
 * [PlaybackMediaSourceFactory], and [PluginImageFetcher] wired with this
 * instance's real [NetworkPolicy] (§11.3, B1).
 */
class PluginMediaSource(
    val instanceId: String,
    displayName: String,
    val manifest: PluginManifest,
    private val runtime: PluginRuntime,
    private val mapper: PluginProtocolMapper,
    private val okHttpClient: OkHttpClient = OkHttpClient(),
    private val stateGuard: suspend () -> Unit = {},
    private val onNeedsAuth: (suspend () -> Unit)? = null,
    private val onAuthSuccess: (suspend (UserProfile?) -> Unit)? = null,
    private val onLoggedOut: (suspend () -> Unit)? = null,
    private val androidContext: Context? = null,
) : QueryableMediaSource,
    PluginSearchCapability,
    PluginProgressCapability,
    PluginFavoritesCapability,
    PluginPlayedCapability,
    PluginFiltersCapability,
    PluginDanmakuCapability,
    PluginCategoriesCapability,
    PluginMetadataCapability,
    PluginAuthCapability,
    Closeable {

    override val source: Source = Source(
        id = sourceIdFor(instanceId),
        name = displayName,
        kind = SourceKind.PLUGIN,
        description = manifest.description.ifBlank { manifest.name },
    )

    override val authMode: PluginAuthMode = manifest.auth
    val capabilities: Set<PluginCapability> = manifest.capabilities
    override val supportsFilters: Boolean get() = manifest.hasCapability(PluginCapability.FILTERS)
    override val supportsSearch: Boolean get() = manifest.hasCapability(PluginCapability.SEARCH)
    override val usesOpaqueCursor: Boolean get() = true
    internal val networkPolicy: NetworkPolicy get() = mapper.networkPolicy

    /**
     * True when this plugin declares `metadata` AND its loaded `main.js` does not export any
     * playback/browse entry points (`home`, `browse`, `detail`, `playback`).
     */
    fun isMetadataOnly(): Boolean = manifest.isMetadataOnly(runtime.currentExportedMethods())

    // Bounded LRU caches scoped to this plugin instance session (cleared on auth/logout/reload/close)
    private val pageCursors = ConcurrentHashMap<String, ConcurrentHashMap<Int, String>>()
    private val filtersSpecCache: MutableMap<String, FiltersSpec> = Collections.synchronizedMap(
        object : LinkedHashMap<String, FiltersSpec>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FiltersSpec>?): Boolean =
                size > MAX_CACHED_FILTER_SCOPES
        },
    )
    private val knownTitles: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
                size > MAX_KNOWN_TITLES
        },
    )

    /** Clears instance-scoped cached [FiltersSpec] entries. */
    fun clearFilterCache() {
        filtersSpecCache.clear()
    }

    /** Internal factory; external callers MUST use [PluginPlayback.createMediaSource]. */
    internal fun createPlaybackFactory(client: OkHttpClient = okHttpClient): PlaybackMediaSourceFactory =
        PlaybackMediaSourceFactory(
            networkPolicy = mapper.networkPolicy,
            deviceCodecs = runtime.deviceInfo.codecs,
            okHttpClient = client,
        )

    /** Internal session controller helper; external callers MUST use [PluginPlayback.createSessionController]. */
    internal fun createPlaybackSessionController(
        client: OkHttpClient = okHttpClient,
        clockMs: () -> Long = System::currentTimeMillis,
    ): PlaybackSessionController = PlaybackSessionController(
        source = this,
        factory = createPlaybackFactory(client),
        clockMs = clockMs,
    )

    /** Internal image fetcher; external callers MUST use [PluginImages.loadBitmap]. */
    internal fun createImageFetcher(client: OkHttpClient = okHttpClient): PluginImageFetcher =
        PluginImageFetcher(mapper.networkPolicy, client)

    /** Internal strict host-whitelist image fetcher for `metadata` capability images. */
    internal fun createMetadataImageFetcher(
        maxBytes: Int = 10 * 1024 * 1024,
        client: OkHttpClient = okHttpClient,
    ): PluginImageFetcher = PluginImageFetcher(
        networkPolicy = mapper.networkPolicy,
        baseClient = client,
        maxImageBytes = maxBytes,
        strictHostWhitelist = true,
    )

    override suspend fun home(): List<Shelf> = guarded {
        val raw = runtime.invoke("home")
        mapper.mapHome(raw).also { shelves ->
            for (shelf in shelves) {
                for (item in shelf.items) rememberTitle(item.id, item.title)
            }
        }
    }

    override suspend fun browse(categoryId: String, page: Int): Page<Item> {
        val cursorMap = pageCursors.computeIfAbsent(categoryId) { ConcurrentHashMap() }
        val cursor = if (page <= 0) {
            cursorMap.clear()
            null
        } else {
            cursorMap[page] ?: return Page(emptyList(), nextPage = null, nextCursor = null)
        }
        val result = browseCursor(categoryId = categoryId, cursor = cursor)
        val nextCursor = result.nextCursor
        if (nextCursor != null) {
            cursorMap[page + 1] = nextCursor
            return result.copy(nextPage = page + 1)
        }
        return result.copy(nextPage = null)
    }

    override suspend fun filtersForCategory(categoryId: String): FiltersSpec = filters(categoryId)

    override suspend fun browseScoped(
        spec: SourceBrowseSpec,
        cursor: String?,
        filtersSpec: FiltersSpec?,
    ): Page<Item> {
        if (!supportsFilters) {
            return browseCursor(categoryId = spec.categoryId, cursor = cursor)
        }
        val effectiveQuery = spec.query.takeIf { it.isNotBlank() }?.takeIf {
            filtersSpec == null || filtersSpec.supportsBrowseQuery
        }
        return browseCursor(
            categoryId = spec.categoryId,
            cursor = cursor,
            sort = spec.sort,
            filters = spec.selections,
            query = effectiveQuery,
            filtersSpec = filtersSpec,
        )
    }

    suspend fun browseCursor(
        categoryId: String,
        cursor: String? = null,
        sort: String? = null,
        filters: Map<String, FilterSelection> = emptyMap(),
        query: String? = null,
        filtersSpec: FiltersSpec? = null,
    ): Page<Item> {
        val effectiveSpec = filtersSpec ?: resolveFiltersSpecForWire(categoryId, filters)
        val encodedFilters = SourceFilterWireCodec.encodeFiltersToJsonObject(filters, effectiveSpec)
        val cleanQuery = query?.trim()?.takeIf { it.isNotEmpty() }
        return guarded {
            val arg = buildJsonObject {
                put("categoryId", categoryId)
                if (cursor != null) put("cursor", cursor)
                if (!sort.isNullOrBlank()) put("sort", sort)
                if (encodedFilters != null) put("filters", encodedFilters)
                if (cleanQuery != null) put("query", cleanQuery)
            }
            val raw = runtime.invoke("browse", arg)
            mapper.mapItemPage(raw).also { page ->
                page.items.forEach { rememberTitle(it.id, it.title) }
            }
        }
    }

    override suspend fun detail(itemId: String): Item = guarded {
        val arg = buildJsonObject { put("itemId", itemId) }
        val raw = runtime.invoke("detail", arg, itemIdForErrors = itemId)
        mapper.mapItem(raw).also { item ->
            rememberTitle(item.id, item.title)
            item.seasons.forEach { rememberTitle(it.id, it.title) }
            item.episodes.forEach { rememberTitle(it.id, it.title) }
        }
    }

    override suspend fun playback(itemId: String): PlaybackInfo =
        playback(itemId = itemId, quality = null, audio = null)

    suspend fun playback(
        itemId: String,
        quality: String? = null,
        audio: String? = null,
    ): PlaybackInfo = playbackDetailed(itemId = itemId, quality = quality, audio = audio).info

    suspend fun playbackDetailed(
        itemId: String,
        quality: String? = null,
        audio: String? = null,
    ): MappedPlaybackResult = guarded {
        val arg = buildJsonObject {
            put("itemId", itemId)
            if (quality != null) put("quality", quality)
            if (audio != null) put("audio", audio)
        }
        val raw = runtime.invoke("playback", arg, itemIdForErrors = itemId)
        // §11.2: PlaybackInfo.title is optional; fallback to cached item title if known, else null (never raw itemId)
        mapper.mapPlaybackDetailed(raw, fallbackTitle = knownTitles[itemId])
    }

    override suspend fun search(
        query: String,
        cursor: String?,
        kind: ItemKind?,
        sort: String?,
        filters: Map<String, FilterSelection>,
        filtersSpec: FiltersSpec?,
    ): Page<Item> {
        val effectiveSpec = if (sort != null || filters.isNotEmpty()) {
            filtersSpec ?: resolveFiltersSpecForWire(MediaSource.ROOT, filters)
        } else {
            filtersSpec
        }
        val allowSortAndFilters = effectiveSpec == null || effectiveSpec.supportsSearchWithFilters
        val encodedFilters = if (allowSortAndFilters) {
            SourceFilterWireCodec.encodeFiltersToJsonObject(filters, effectiveSpec)
        } else {
            null
        }
        val effectiveSort = if (allowSortAndFilters) sort?.trim()?.takeIf { it.isNotEmpty() } else null
        return guarded {
            requireCapability(PluginCapability.SEARCH)
            val arg = buildJsonObject {
                put("query", query)
                if (cursor != null) put("cursor", cursor)
                if (kind != null) put("kind", kind.name.lowercase(Locale.ROOT))
                if (effectiveSort != null) put("sort", effectiveSort)
                if (encodedFilters != null) put("filters", encodedFilters)
            }
            val raw = runtime.invoke("search", arg)
            mapper.mapItemPage(raw).also { page ->
                page.items.forEach { rememberTitle(it.id, it.title) }
            }
        }
    }

    override suspend fun suggest(query: String): List<String> = guarded {
        requireCapability(PluginCapability.SEARCH)
        if (!runtime.isInitialized || runtime.isMethodKnownMissing("suggest")) return@guarded emptyList()
        val arg = buildJsonObject { put("query", query) }
        val raw = runtime.invokeOptionalIfReadyAndIdle("suggest", arg) ?: return@guarded emptyList()
        mapper.mapSuggest(raw)
    }

    /** True once the runtime has loaded and confirmed `suggest` is not exported. */
    val isSuggestKnownUnsupported: Boolean
        get() = runtime.isMethodKnownMissing("suggest")

    /** True when the underlying QuickJS VM is already warm and initialized. */
    val isRuntimeInitialized: Boolean
        get() = runtime.isInitialized

    /** True once this plugin source's underlying runtime has been closed/shut down. */
    val isClosed: Boolean
        get() = runtime.isClosed

    /**
     * Best-effort background warm-up (e.g. on entering Search) so optional `suggest()` can
     * respond on a warm VM without cold-starting during typing. Uses a bounded ~5 s timeout,
     * backs off briefly after initialization failure, never queues behind active calls, and
     * silently ignores any initialization/auth/network errors.
     */
    suspend fun warmUpIfNeeded(
        timeoutMsOverride: Long? = null,
        backoffMs: Long = PluginRuntime.DEFAULT_WARM_UP_FAILURE_BACKOFF_MS,
    ): Boolean {
        if (runtime.isInitialized || runtime.isClosed) return runtime.isInitialized
        return try {
            stateGuard()
            runtime.warmUpIfIdle(timeoutMsOverride = timeoutMsOverride, backoffMs = backoffMs)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    override suspend fun reportProgress(
        itemId: String,
        positionMs: Long,
        durationMs: Long,
        event: ProgressEvent,
        session: String?,
    ) = guarded {
        requireCapability(PluginCapability.PROGRESS)
        val arg = buildJsonObject {
            put("itemId", itemId)
            put("positionMs", positionMs.coerceAtLeast(0L))
            put("durationMs", durationMs.coerceAtLeast(0L))
            put("event", event.wireName)
            if (session != null) put("session", session)
        }
        // §11.1: periodic progress reports may be dropped if this instance is busy
        if (event == ProgressEvent.PROGRESS) {
            runtime.invokeIfNotBusy("reportProgress", arg, itemIdForErrors = itemId)
        } else {
            runtime.invoke("reportProgress", arg, itemIdForErrors = itemId)
        }
        Unit
    }

    override suspend fun setFavorite(itemId: String, favorite: Boolean) = guarded {
        requireCapability(PluginCapability.FAVORITES)
        val arg = buildJsonObject {
            put("itemId", itemId)
            put("favorite", favorite)
        }
        runtime.invoke("setFavorite", arg, itemIdForErrors = itemId)
        Unit
    }

    override suspend fun setPlayed(itemId: String, played: Boolean) = guarded {
        requireCapability(PluginCapability.PLAYED)
        val arg = buildJsonObject {
            put("itemId", itemId)
            put("played", played)
        }
        runtime.invoke("setPlayed", arg, itemIdForErrors = itemId)
        Unit
    }

    override suspend fun filters(categoryId: String): FiltersSpec = guarded {
        requireCapability(PluginCapability.FILTERS)
        filtersSpecCache[categoryId]?.let { return@guarded it }
        val arg = buildJsonObject { put("categoryId", categoryId) }
        val raw = runtime.invoke("filters", arg)
        mapper.mapFilters(raw).also { spec ->
            filtersSpecCache[categoryId] = spec
        }
    }

    override suspend fun danmaku(itemId: String, fromMs: Long, toMs: Long): List<DanmakuItem> = guarded {
        requireCapability(PluginCapability.DANMAKU)
        val arg = buildJsonObject {
            put("itemId", itemId)
            put("fromMs", fromMs.coerceAtLeast(0L))
            put("toMs", toMs.coerceAtLeast(0L))
        }
        val raw = runtime.invoke(
            "danmaku",
            arg,
            itemIdForErrors = itemId,
            timeoutMsOverride = DANMAKU_CALL_TIMEOUT_MS,
        )
        mapper.mapDanmaku(raw)
    }

    /**
     * Non-blocking idle-only danmaku fetch for playback windows: returns `null` immediately
     * when the plugin instance mutex is held by `playback`/refresh/progress instead of queuing
     * behind or starving high-priority calls, and enforces a bounded ~5 s call timeout.
     */
    suspend fun danmakuIfIdle(
        itemId: String,
        fromMs: Long,
        toMs: Long,
        timeoutMs: Long = DANMAKU_CALL_TIMEOUT_MS,
    ): List<DanmakuItem>? = guarded {
        requireCapability(PluginCapability.DANMAKU)
        val arg = buildJsonObject {
            put("itemId", itemId)
            put("fromMs", fromMs.coerceAtLeast(0L))
            put("toMs", toMs.coerceAtLeast(0L))
        }
        when (val res = runtime.invokeIfIdle("danmaku", arg, itemIdForErrors = itemId, timeoutMsOverride = timeoutMs)) {
            is PluginRuntime.IdleInvokeResult.Busy -> null
            is PluginRuntime.IdleInvokeResult.Done -> mapper.mapDanmaku(res.value)
        }
    }

    override suspend fun categories(): List<Category> = guarded {
        if (manifest.hasCapability(PluginCapability.CATEGORIES)) {
            val raw = runtime.invoke("categories")
            mapper.mapCategories(raw)
        } else {
            browseCursor(MediaSource.ROOT).items.map { item ->
                Category(id = item.id, title = item.title, count = item.childCount)
            }
        }
    }

    override suspend fun matchMetadata(
        query: String,
        year: Int?,
        kind: String,
        language: String,
        timeoutMs: Long,
    ): List<PluginMetaCandidate> = guarded {
        requireCapability(PluginCapability.METADATA)
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@guarded emptyList()
        val arg = buildJsonObject {
            put("query", trimmed)
            if (year != null) put("year", year)
            put("kind", kind)
            put("language", language)
        }
        val raw = runtime.invoke(
            method = "matchMetadata",
            arg = arg,
            timeoutMsOverride = timeoutMs.coerceAtLeast(1L),
        )
        mapper.mapMetaCandidates(raw)
    }

    override suspend fun metadataDetail(
        id: String,
        kind: String,
        language: String,
        timeoutMs: Long,
    ): PluginMetaDetail = guarded {
        requireCapability(PluginCapability.METADATA)
        val arg = buildJsonObject {
            put("id", id)
            put("kind", kind)
            put("language", language)
        }
        val raw = runtime.invoke(
            method = "metadataDetail",
            arg = arg,
            itemIdForErrors = id,
            timeoutMsOverride = timeoutMs.coerceAtLeast(1L),
        )
        mapper.mapMetaDetail(raw)
    }

    override suspend fun loginForm(): FormLoginResult = guarded {
        if (manifest.auth != PluginAuthMode.FORM) {
            throw SourceUnsupportedException(
                PluginErrorMapper.defaultMessage(PluginErrorCode.UNSUPPORTED, context = androidContext),
            )
        }
        val raw = runtime.invoke("login")
        mapper.mapFormLogin(raw).also { res ->
            if (res.ok) {
                clearFilterCache()
                onAuthSuccess?.invoke(res.user)
            }
        }
    }

    override suspend fun loginQrStart(): QrLoginStart = guarded {
        if (manifest.auth != PluginAuthMode.QR) {
            throw SourceUnsupportedException(
                PluginErrorMapper.defaultMessage(PluginErrorCode.UNSUPPORTED, context = androidContext),
            )
        }
        val raw = runtime.invoke("loginStart")
        mapper.mapQrLoginStart(raw)
    }

    override suspend fun loginDeviceStart(): DeviceLoginStart = guarded {
        if (manifest.auth != PluginAuthMode.DEVICE) {
            throw SourceUnsupportedException(
                PluginErrorMapper.defaultMessage(PluginErrorCode.UNSUPPORTED, context = androidContext),
            )
        }
        val raw = runtime.invoke("loginStart")
        mapper.mapDeviceLoginStart(raw)
    }

    override suspend fun loginPoll(state: String): LoginPollResult = guarded {
        if (manifest.auth != PluginAuthMode.QR && manifest.auth != PluginAuthMode.DEVICE) {
            throw SourceUnsupportedException(
                PluginErrorMapper.defaultMessage(PluginErrorCode.UNSUPPORTED, context = androidContext),
            )
        }
        val arg = buildJsonObject { put("state", state) }
        val raw = runtime.invoke("loginPoll", arg)
        mapper.mapLoginPoll(raw).also { res ->
            if (res.status == LoginPollStatus.DONE) {
                clearFilterCache()
                onAuthSuccess?.invoke(res.user)
            }
        }
    }

    override suspend fun logout() = guarded {
        clearFilterCache()
        try {
            runtime.invoke("logout")
        } catch (_: Exception) {
            // logout(ctx) is optional per protocol §4.3
        }
        onLoggedOut?.invoke() ?: Unit
    }

    suspend fun verifyInitialized() = guarded {
        runtime.verifyInitialized()
    }

    internal fun collectLiveSecretValues(): List<String> = runtime.collectLiveSecretValues()

    suspend fun shutdown() {
        clearFilterCache()
        runtime.shutdown()
    }

    override fun close() {
        clearFilterCache()
        runtime.close()
    }

    private suspend fun resolveFiltersSpecForWire(
        categoryId: String,
        filters: Map<String, FilterSelection>,
    ): FiltersSpec? {
        if (filters.isEmpty()) return null
        filtersSpecCache[categoryId]?.let { return it }
        if (!supportsFilters) return null
        if (filters.values.none { it is FilterSelection.Multi }) return null
        return try {
            filters(categoryId)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private fun rememberTitle(itemId: String, title: String) {
        if (title.isNotBlank()) knownTitles[itemId] = title
    }

    private fun requireCapability(cap: PluginCapability) {
        if (!manifest.hasCapability(cap)) {
            throw SourceUnsupportedException(
                PluginErrorMapper.defaultMessage(PluginErrorCode.UNSUPPORTED, context = androidContext),
            )
        }
    }

    private suspend fun <T> guarded(block: suspend () -> T): T {
        stateGuard()
        return try {
            block()
        } catch (e: SourceNeedsAuthException) {
            onNeedsAuth?.invoke()
            throw e
        }
    }

    companion object {
        const val MAX_KNOWN_TITLES = 512
        const val MAX_CACHED_FILTER_SCOPES = 64
        const val DANMAKU_CALL_TIMEOUT_MS = 5_000L
        const val METADATA_CALL_TIMEOUT_MS = 10_000L
        fun sourceIdFor(instanceId: String): String = "plugin:$instanceId"
    }
}
