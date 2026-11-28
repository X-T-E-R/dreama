package com.limelight.local.library

import android.content.Context
import android.content.SharedPreferences
import com.limelight.LimeLog
import com.limelight.local.DiagnosticLogSanitizer
import com.limelight.local.media.Artwork
import com.limelight.local.plugin.PluginMetaCandidate
import com.limelight.local.plugin.PluginMetaDetail
import com.limelight.local.plugin.PluginMetaEpisode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Decoded reference to a metadata-plugin artwork URL stored in Room metadata tables
 * (`titles.posterUrl`, `titles.backdropUrl`, `title_seasons.posterUrl`,
 * `title_episodes.stillUrl`, `title_people.profileUrl`).
 */
data class PluginMetaArtRef(
    val pluginId: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Lossless locator codec for metadata-plugin artwork (`plugin-meta://<pluginId>/<hdrs>/<url>`),
 * keeping plugin-supplied URLs cleanly distinct from TMDB relative paths (`/abc.jpg`) and
 * sidecar locators (`sidecar://...`) so [com.limelight.local.media.Artworks] always routes
 * them through the originating plugin's [com.limelight.local.plugin.NetworkPolicy].
 */
object PluginMetaArtLocator {
    const val SCHEME_PREFIX = "plugin-meta://"
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(pluginId: String, artwork: Artwork?): String? {
        val url = artwork?.url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return encode(pluginId, url, artwork.headers)
    }

    fun encode(pluginId: String, url: String, headers: Map<String, String> = emptyMap()): String {
        val encPlugin = URLEncoder.encode(pluginId.trim(), StandardCharsets.UTF_8.name())
        val hdrToken = if (headers.isEmpty()) {
            "_"
        } else {
            val rawJson = json.encodeToString(headers)
            Base64.getUrlEncoder().withoutPadding().encodeToString(rawJson.toByteArray(StandardCharsets.UTF_8))
        }
        return "$SCHEME_PREFIX$encPlugin/$hdrToken/$url"
    }

    fun isPluginMetaArtUrl(locator: String?): Boolean =
        locator != null && locator.startsWith(SCHEME_PREFIX)

    fun decode(locator: String?): PluginMetaArtRef? {
        if (locator == null || !locator.startsWith(SCHEME_PREFIX)) return null
        val rest = locator.substring(SCHEME_PREFIX.length)
        val firstSlash = rest.indexOf('/')
        if (firstSlash <= 0) return null
        val secondSlash = rest.indexOf('/', firstSlash + 1)
        if (secondSlash <= firstSlash + 1 || secondSlash + 1 >= rest.length) return null
        val pluginId = runCatching {
            URLDecoder.decode(rest.substring(0, firstSlash), StandardCharsets.UTF_8.name())
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val hdrToken = rest.substring(firstSlash + 1, secondSlash)
        val headers: Map<String, String> = if (hdrToken == "_") {
            emptyMap()
        } else {
            val decoded = runCatching {
                val bytes = Base64.getUrlDecoder().decode(hdrToken)
                val obj = json.parseToJsonElement(String(bytes, StandardCharsets.UTF_8)) as? JsonObject
                obj?.mapNotNull { (k, v) ->
                    val prim = (v as? JsonPrimitive)?.takeIf { it.isString } ?: return@mapNotNull null
                    k to prim.content
                }?.toMap().orEmpty()
            }.getOrNull() ?: return null
            decoded
        }
        val url = rest.substring(secondSlash + 1).trim()
        if (url.isEmpty()) return null
        return PluginMetaArtRef(pluginId = pluginId, url = url, headers = headers)
    }
}

/** Descriptor for one installed `metadata`-capable plugin shown in Settings › 资料来源 › 资料插件. */
data class InstalledMetadataPluginInfo(
    val pluginId: String,
    val displayName: String,
    val packageEnabled: Boolean,
    val needsPermissionReconfirm: Boolean,
    val installedAt: Long = 0L,
)

/** Reconciled row state for Settings › 资料来源 › 资料插件 and active scanner resolution. */
data class MetadataPluginEntry(
    val pluginId: String,
    val displayName: String,
    val enabledInMetadata: Boolean,
    val packageEnabled: Boolean = true,
    val needsPermissionReconfirm: Boolean = false,
) {
    /** True when this plugin will actually be queried during scanning and Fix Match. */
    val isActive: Boolean get() = enabledInMetadata && packageEnabled && !needsPermissionReconfirm
}

/** SharedPreferences-backed storage for metadata plugin ordering & per-plugin metadata enable toggles. */
interface MetadataPluginPrefs {
    fun getOrder(): List<String>
    fun setOrder(pluginIds: List<String>)
    fun getDisabledIds(): Set<String>
    fun setDisabledIds(pluginIds: Set<String>)

    fun removePlugin(pluginId: String) {
        val nextOrder = getOrder().filterNot { it == pluginId }
        val nextDisabled = getDisabledIds() - pluginId
        setOrder(nextOrder)
        setDisabledIds(nextDisabled)
    }
}

class SharedPrefsMetadataPluginPrefs(private val prefs: SharedPreferences) : MetadataPluginPrefs {
    private val json = Json { ignoreUnknownKeys = true }

    override fun getOrder(): List<String> {
        val raw = prefs.getString(KEY_ORDER, null)?.takeIf { it.isNotBlank() } ?: return emptyList()
        return runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
    }

    override fun setOrder(pluginIds: List<String>) {
        prefs.edit().putString(KEY_ORDER, json.encodeToString(pluginIds.distinct())).apply()
    }

    override fun getDisabledIds(): Set<String> {
        val raw = prefs.getString(KEY_DISABLED, null)?.takeIf { it.isNotBlank() } ?: return emptySet()
        return runCatching { json.decodeFromString<List<String>>(raw).toSet() }.getOrDefault(emptySet())
    }

    override fun setDisabledIds(pluginIds: Set<String>) {
        prefs.edit().putString(KEY_DISABLED, json.encodeToString(pluginIds.toList().sorted())).apply()
    }

    companion object {
        const val PREFS_NAME = "depth3d_metadata_plugins"
        private const val KEY_ORDER = "ordered_plugin_ids"
        private const val KEY_DISABLED = "disabled_plugin_ids"

        fun create(context: Context): SharedPrefsMetadataPluginPrefs =
            SharedPrefsMetadataPluginPrefs(
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
            )
    }
}

class InMemoryMetadataPluginPrefs(
    initialOrder: List<String> = emptyList(),
    initialDisabled: Set<String> = emptySet(),
) : MetadataPluginPrefs {
    private var order: List<String> = initialOrder.distinct()
    private var disabled: Set<String> = initialDisabled.toSet()

    @Synchronized
    override fun getOrder(): List<String> = order

    @Synchronized
    override fun setOrder(pluginIds: List<String>) {
        order = pluginIds.distinct()
    }

    @Synchronized
    override fun getDisabledIds(): Set<String> = disabled

    @Synchronized
    override fun setDisabledIds(pluginIds: Set<String>) {
        disabled = pluginIds.toSet()
    }
}

/** Pure ordering & toggle logic for Settings › 资料来源 › 资料插件. */
object MetadataPluginOrderMerger {
    fun reconcile(
        installed: List<InstalledMetadataPluginInfo>,
        storedOrder: List<String>,
        disabledIds: Set<String>,
    ): List<MetadataPluginEntry> {
        if (installed.isEmpty()) return emptyList()
        val byId = installed.associateBy { it.pluginId }
        val result = ArrayList<MetadataPluginEntry>(installed.size)
        val seen = HashSet<String>(installed.size)

        for (id in storedOrder) {
            val info = byId[id] ?: continue
            if (seen.add(id)) {
                result += toEntry(info, disabledIds)
            }
        }
        val remaining = installed
            .filter { it.pluginId !in seen }
            .sortedWith(compareBy<InstalledMetadataPluginInfo>({ it.installedAt }, { it.pluginId }))
        for (info in remaining) {
            result += toEntry(info, disabledIds)
        }
        return result
    }

    fun moveUp(entries: List<MetadataPluginEntry>, pluginId: String): List<MetadataPluginEntry> {
        val idx = entries.indexOfFirst { it.pluginId == pluginId }
        if (idx <= 0) return entries
        val out = entries.toMutableList()
        val moved = out.removeAt(idx)
        out.add(idx - 1, moved)
        return out
    }

    fun moveDown(entries: List<MetadataPluginEntry>, pluginId: String): List<MetadataPluginEntry> {
        val idx = entries.indexOfFirst { it.pluginId == pluginId }
        if (idx < 0 || idx >= entries.lastIndex) return entries
        val out = entries.toMutableList()
        val moved = out.removeAt(idx)
        out.add(idx + 1, moved)
        return out
    }

    fun setEnabled(
        entries: List<MetadataPluginEntry>,
        pluginId: String,
        enabled: Boolean,
    ): List<MetadataPluginEntry> = entries.map { e ->
        if (e.pluginId == pluginId) e.copy(enabledInMetadata = enabled) else e
    }

    private fun toEntry(info: InstalledMetadataPluginInfo, disabledIds: Set<String>): MetadataPluginEntry =
        MetadataPluginEntry(
            pluginId = info.pluginId,
            displayName = info.displayName,
            enabledInMetadata = info.pluginId !in disabledIds,
            packageEnabled = info.packageEnabled,
            needsPermissionReconfirm = info.needsPermissionReconfirm,
        )
}

data class ActiveMetadataPlugin(
    val pluginId: String,
    val displayName: String,
)

/**
 * Abstraction bridging [MetadataPluginProvider] to live QuickJS metadata plugins
 * (production uses `PluginHost`; unit tests supply fake or real QuickJS plugins).
 */
interface MetadataPluginBridge {
    suspend fun listActivePlugins(): List<ActiveMetadataPlugin>

    suspend fun matchMetadata(
        pluginId: String,
        query: String,
        year: Int?,
        kind: TitleKind,
        language: String,
        timeoutMs: Long = MetadataPluginProvider.CALL_TIMEOUT_MS,
    ): List<PluginMetaCandidate>

    suspend fun metadataDetail(
        pluginId: String,
        id: String,
        kind: TitleKind,
        language: String,
        timeoutMs: Long = MetadataPluginProvider.CALL_TIMEOUT_MS,
    ): PluginMetaDetail
}

/** Winning automatic match produced by a metadata plugin. */
data class MetadataPluginMatchResult(
    val pluginId: String,
    val pluginName: String,
    val titleKey: String,
    val tmdbId: String?,
    val detail: PluginMetaDetail,
    val confidence: Float,
)

/**
 * Host-side coordinator for `metadata`-capable plugins (`docs/specs/09-infuse-home.md` P7):
 * - Calls enabled metadata plugins strictly in the Settings › 资料来源 › 资料插件 order.
 * - Enforces a 10-second per-call timeout and per-plugin pacing during background scans.
 * - Isolates failures, timeouts, and malformed payloads so one broken plugin never disrupts
 *   TMDB or subsequent plugins.
 * - Enforces the hard merge rule: ONLY a valid numeric `ids.tmdb` merges into `tmdb:movie:<id>`
 *   or `tmdb:tv:<id>`; otherwise uses `meta:<pluginId>:<movie|tv>:<id>` (NEVER merges by title+year).
 */
class MetadataPluginProvider(
    private val bridge: MetadataPluginBridge,
    private val languageProvider: () -> TmdbLanguage = { TmdbLanguage.ZH_CN },
    private val callTimeoutMs: Long = CALL_TIMEOUT_MS,
    private val backgroundMinSpacingMs: Long = DEFAULT_BACKGROUND_SPACING_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleeper: suspend (Long) -> Unit = { ms -> delay(ms) },
) {
    private val pluginMutexes = ConcurrentHashMap<String, Mutex>()
    private val lastCallEndByPlugin = ConcurrentHashMap<String, Long>()

    private fun mutexFor(pluginId: String): Mutex =
        pluginMutexes.computeIfAbsent(pluginId) { Mutex() }

    fun currentLanguageTag(): String = languageProvider().code

    suspend fun hasActivePlugins(): Boolean = try {
        bridge.listActivePlugins().isNotEmpty()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        false
    }

    /**
     * Queries enabled metadata plugins in configured order for automatic library matching.
     * Returns the first plugin match meeting [minMatchThreshold] (and strictly beating
     * [minConfidenceToBeat] when provided), or `null` if no plugin matched or all failed.
     */
    suspend fun matchWork(
        query: MatchQuery,
        kind: TitleKind,
        minMatchThreshold: Float = MatchScorer.THRESHOLD_MATCH,
        minConfidenceToBeat: Float = 0f,
        language: String = currentLanguageTag(),
        beforeRequest: suspend () -> Unit = {},
    ): MetadataPluginMatchResult? {
        val cleanTitle = query.title.trim()
        if (cleanTitle.isEmpty()) return null
        val plugins = safeListActivePlugins()
        if (plugins.isEmpty()) return null
        val reqKindWire = kindToWire(kind)

        for (plugin in plugins) {
            beforeRequest()
            val candidates = safeMatchMetadata(
                pluginId = plugin.pluginId,
                query = cleanTitle,
                year = query.year,
                kind = kind,
                language = language,
                applyBackgroundPacing = true,
            )
            if (candidates.isEmpty()) continue

            val sameKind = candidates.filter { it.kind == reqKindWire }
            if (sameKind.isEmpty()) continue

            val scorerCandidates = sameKind.map { c ->
                MatchCandidate(
                    id = c.id,
                    title = c.title,
                    originalTitle = c.originalTitle,
                    year = c.year,
                )
            }
            val best = MatchScorer.pickBest(query, scorerCandidates, minMatchThreshold = minMatchThreshold)
                ?: continue
            if (best.level == MatchLevel.UNMATCHED) continue
            if (best.score <= minConfidenceToBeat) continue

            val matchedCandidate = sameKind.firstOrNull { it.id == best.candidate.id } ?: continue
            beforeRequest()
            val detail = safeMetadataDetail(
                pluginId = plugin.pluginId,
                id = matchedCandidate.id,
                kind = kind,
                language = language,
                applyBackgroundPacing = true,
            ) ?: continue

            val effectiveTmdb = sanitizeTmdbId(detail.ids.tmdb) ?: sanitizeTmdbId(matchedCandidate.ids.tmdb)
            val (titleKey, resolvedTmdb) = resolveTitleKey(
                pluginId = plugin.pluginId,
                candidateId = detail.id,
                kind = kind,
                tmdbIdRaw = effectiveTmdb,
            )
            return MetadataPluginMatchResult(
                pluginId = plugin.pluginId,
                pluginName = plugin.displayName,
                titleKey = titleKey,
                tmdbId = resolvedTmdb,
                detail = detail,
                confidence = best.score,
            )
        }
        return null
    }

    /**
     * Queries all enabled metadata plugins in configured order for Fix Match search UI.
     * Failures/timeouts in individual plugins are swallowed cleanly so remaining plugins still appear.
     */
    suspend fun searchForFixMatch(
        query: String,
        year: Int?,
        kind: TitleKind,
        language: String = currentLanguageTag(),
        maxPerPlugin: Int = MAX_CANDIDATES_PER_PLUGIN,
    ): List<FixMatchCandidate> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()
        val plugins = safeListActivePlugins()
        if (plugins.isEmpty()) return emptyList()
        val reqKindWire = kindToWire(kind)
        val out = ArrayList<FixMatchCandidate>()

        for (plugin in plugins) {
            val candidates = safeMatchMetadata(
                pluginId = plugin.pluginId,
                query = clean,
                year = year,
                kind = kind,
                language = language,
                applyBackgroundPacing = false,
            )
            for (cand in candidates.asSequence().filter { it.kind == reqKindWire }.take(maxPerPlugin)) {
                out += toFixMatchCandidate(plugin.pluginId, plugin.displayName, kind, cand)
            }
        }
        return out
    }

    /** Fetches full [PluginMetaDetail] for a Fix Match plugin candidate with strict 10s timeout. */
    suspend fun fetchDetailForFixMatch(
        pluginId: String,
        candidateId: String,
        kind: TitleKind,
        language: String = currentLanguageTag(),
    ): PluginMetaDetail? = safeMetadataDetail(
        pluginId = pluginId,
        id = candidateId,
        kind = kind,
        language = language,
        applyBackgroundPacing = false,
    )

    private suspend fun safeListActivePlugins(): List<ActiveMetadataPlugin> = try {
        bridge.listActivePlugins()
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        LimeLog.warning(
            "depth3d: metadata plugin list failed: ${t.javaClass.simpleName}: " +
                DiagnosticLogSanitizer.sanitizeMessageHead(t.message),
        )
        emptyList()
    }

    private suspend fun safeMatchMetadata(
        pluginId: String,
        query: String,
        year: Int?,
        kind: TitleKind,
        language: String,
        applyBackgroundPacing: Boolean,
    ): List<PluginMetaCandidate> = mutexFor(pluginId).withLock {
        if (applyBackgroundPacing) {
            pacePlugin(pluginId)
        }
        try {
            withTimeout(callTimeoutMs) {
                bridge.matchMetadata(
                    pluginId = pluginId,
                    query = query,
                    year = year,
                    kind = kind,
                    language = language,
                    timeoutMs = callTimeoutMs,
                )
            }.take(MAX_CANDIDATES_PER_PLUGIN)
        } catch (te: TimeoutCancellationException) {
            LimeLog.warning("depth3d: metadata plugin '$pluginId' matchMetadata timed out after ${callTimeoutMs}ms")
            emptyList()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            LimeLog.warning(
                "depth3d: metadata plugin '$pluginId' matchMetadata failed: ${t.javaClass.simpleName}: " +
                    DiagnosticLogSanitizer.sanitizeMessageHead(t.message),
            )
            emptyList()
        } finally {
            if (applyBackgroundPacing) {
                lastCallEndByPlugin[pluginId] = clock()
            }
        }
    }

    private suspend fun safeMetadataDetail(
        pluginId: String,
        id: String,
        kind: TitleKind,
        language: String,
        applyBackgroundPacing: Boolean,
    ): PluginMetaDetail? = mutexFor(pluginId).withLock {
        if (applyBackgroundPacing) {
            pacePlugin(pluginId)
        }
        try {
            withTimeout(callTimeoutMs) {
                bridge.metadataDetail(
                    pluginId = pluginId,
                    id = id,
                    kind = kind,
                    language = language,
                    timeoutMs = callTimeoutMs,
                )
            }
        } catch (te: TimeoutCancellationException) {
            LimeLog.warning("depth3d: metadata plugin '$pluginId' metadataDetail timed out after ${callTimeoutMs}ms")
            null
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            LimeLog.warning(
                "depth3d: metadata plugin '$pluginId' metadataDetail failed: ${t.javaClass.simpleName}: " +
                    DiagnosticLogSanitizer.sanitizeMessageHead(t.message),
            )
            null
        } finally {
            if (applyBackgroundPacing) {
                lastCallEndByPlugin[pluginId] = clock()
            }
        }
    }

    private suspend fun pacePlugin(pluginId: String) {
        if (backgroundMinSpacingMs <= 0L) return
        val last = lastCallEndByPlugin[pluginId] ?: return
        val elapsed = clock() - last
        val wait = backgroundMinSpacingMs - elapsed
        if (wait > 0L) {
            sleeper(wait)
        }
    }

    companion object {
        const val CALL_TIMEOUT_MS = 10_000L
        const val DEFAULT_BACKGROUND_SPACING_MS = 250L
        const val MAX_CANDIDATES_PER_PLUGIN = 10
        private const val PROVIDER_PREFIX = "meta-plugin:"

        fun kindToWire(kind: TitleKind): String =
            if (kind == TitleKind.SERIES) "series" else "movie"

        fun sanitizeTmdbId(raw: String?): String? =
            raw?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }

        /**
         * Enforces the hard merge rule (`docs/specs/09-infuse-home.md` §资料插件):
         * - When plugin returns numeric `ids.tmdb`: `titleKey = tmdb:movie:<id>` or `tmdb:tv:<id>` (merges with TMDB).
         * - Otherwise: `titleKey = meta:<pluginId>:movie:<id>` or `meta:<pluginId>:tv:<id>` (never merges by title+year).
         */
        fun resolveTitleKey(
            pluginId: String,
            candidateId: String,
            kind: TitleKind,
            tmdbIdRaw: String?,
        ): Pair<String, String?> {
            val cleanTmdb = sanitizeTmdbId(tmdbIdRaw)
            return if (cleanTmdb != null) {
                val key = if (kind == TitleKind.MOVIE) TitleKeys.tmdbMovie(cleanTmdb) else TitleKeys.tmdbTv(cleanTmdb)
                key to cleanTmdb
            } else {
                val key = if (kind == TitleKind.MOVIE) {
                    TitleKeys.pluginMovie(pluginId, candidateId)
                } else {
                    TitleKeys.pluginTv(pluginId, candidateId)
                }
                key to null
            }
        }

        fun encodeProvider(pluginId: String, displayName: String): String {
            val cleanName = displayName.trim().ifBlank { pluginId }
            return "$PROVIDER_PREFIX${pluginId.trim()}|$cleanName"
        }

        fun isPluginProvider(provider: String?): Boolean =
            provider != null && provider.startsWith(PROVIDER_PREFIX)

        fun decodeProviderPluginId(provider: String?): String? {
            if (provider == null || !provider.startsWith(PROVIDER_PREFIX)) return null
            val body = provider.removePrefix(PROVIDER_PREFIX)
            val sep = body.indexOf('|')
            return (if (sep > 0) body.substring(0, sep) else body).takeIf { it.isNotBlank() }
        }

        fun decodeProviderDisplayName(provider: String?): String? {
            if (provider == null || !provider.startsWith(PROVIDER_PREFIX)) return null
            val body = provider.removePrefix(PROVIDER_PREFIX)
            val sep = body.indexOf('|')
            return if (sep >= 0 && sep + 1 < body.length) {
                body.substring(sep + 1).takeIf { it.isNotBlank() }
            } else {
                body.takeIf { it.isNotBlank() }
            }
        }

        fun toFixMatchCandidate(
            pluginId: String,
            pluginName: String,
            kind: TitleKind,
            cand: PluginMetaCandidate,
        ): FixMatchCandidate {
            val cleanTmdb = sanitizeTmdbId(cand.ids.tmdb).orEmpty()
            return FixMatchCandidate(
                tmdbId = cleanTmdb,
                kind = kind,
                title = cand.title,
                originalTitle = cand.originalTitle,
                year = cand.year,
                genres = emptyList(),
                overview = cand.overview,
                posterPath = PluginMetaArtLocator.encode(pluginId, cand.poster),
                detail = null,
                pluginId = pluginId,
                pluginName = pluginName,
                pluginCandidateId = cand.id,
                pluginIds = cand.ids,
                pluginDetail = null,
            )
        }

        /**
         * Builds a [TitleEntity] merging NFO fields (when present) > sidecar artwork > metadata plugin detail.
         */
        fun buildMergedTitleEntity(
            titleKey: String,
            kind: TitleKind,
            pluginId: String,
            pluginName: String,
            detail: PluginMetaDetail,
            language: String,
            nfo: NfoData?,
            sidecarPosterUrl: String?,
            sidecarBackdropUrl: String?,
            fileAddedAt: Long,
            nowMs: Long,
            existing: TitleEntity?,
        ): TitleEntity {
            val hasNfo = nfo != null && nfo.hasAnyData()
            val pluginPoster = PluginMetaArtLocator.encode(pluginId, detail.poster)
            val pluginBackdrop = PluginMetaArtLocator.encode(pluginId, detail.backdrop)
            val resolvedGenres = when {
                hasNfo && nfo.genres.isNotEmpty() -> NfoProvider.encodeGenresJson(nfo.genres)
                detail.genres.isNotEmpty() -> NfoProvider.encodeGenresJson(detail.genres)
                else -> existing?.genres ?: "[]"
            }
            val cleanTmdb = sanitizeTmdbId(detail.ids.tmdb) ?: nfo?.tmdbId ?: existing?.tmdbId
            val cleanImdb = nfo?.imdbId ?: detail.ids.imdb?.takeIf { it.isNotBlank() } ?: existing?.imdbId
            val seasonCount = if (kind == TitleKind.SERIES) {
                detail.seasons.count { it.season > 0 }.takeIf { it > 0 } ?: existing?.seasonCount
            } else {
                existing?.seasonCount
            }
            return TitleEntity(
                titleKey = titleKey,
                kind = kind.name,
                tmdbId = cleanTmdb,
                imdbId = cleanImdb,
                title = nfo?.title?.takeIf { it.isNotBlank() }
                    ?: detail.title.takeIf { it.isNotBlank() }
                    ?: existing?.title.orEmpty(),
                originalTitle = nfo?.originalTitle ?: detail.originalTitle ?: existing?.originalTitle,
                year = nfo?.year ?: detail.year ?: existing?.year,
                overview = nfo?.plot?.takeIf { it.isNotBlank() }
                    ?: detail.overview?.takeIf { it.isNotBlank() }
                    ?: existing?.overview,
                rating = nfo?.rating ?: detail.rating?.value ?: existing?.rating,
                voteCount = nfo?.voteCount ?: existing?.voteCount,
                runtimeMin = nfo?.runtimeMin ?: detail.runtimeMin ?: existing?.runtimeMin,
                genres = resolvedGenres,
                posterUrl = sidecarPosterUrl ?: pluginPoster ?: existing?.posterUrl,
                backdropUrl = sidecarBackdropUrl ?: pluginBackdrop ?: existing?.backdropUrl,
                status = existing?.status,
                seasonCount = seasonCount,
                language = language.ifBlank { existing?.language.orEmpty() },
                provider = if (hasNfo) NfoProvider.PROVIDER_NFO else encodeProvider(pluginId, pluginName),
                fetchedAt = nowMs,
                addedAt = existing?.let { minOf(it.addedAt, fileAddedAt) } ?: fileAddedAt,
                lastAddedAt = existing?.let { maxOf(it.lastAddedAt, fileAddedAt) } ?: fileAddedAt,
            )
        }

        fun buildPeopleEntities(
            titleKey: String,
            pluginId: String,
            detail: PluginMetaDetail,
            nfo: NfoData?,
        ): List<TitlePersonEntity> {
            if (nfo != null && (nfo.actors.isNotEmpty() || nfo.directors.isNotEmpty())) {
                return NfoProvider.buildPeopleEntities(titleKey, nfo)
            }
            return detail.people.mapIndexed { idx, p ->
                TitlePersonEntity(
                    titleKey = titleKey,
                    ord = idx,
                    name = p.name,
                    role = p.role,
                    job = p.job,
                    profileUrl = PluginMetaArtLocator.encode(pluginId, p.image),
                    personId = null,
                )
            }
        }

        fun buildSeasonEntities(
            titleKey: String,
            pluginId: String,
            detail: PluginMetaDetail,
            sidecarSeasonPosters: Map<Int, String> = emptyMap(),
        ): List<TitleSeasonEntity> = detail.seasons.map { s ->
            TitleSeasonEntity(
                titleKey = titleKey,
                season = s.season,
                name = s.name,
                posterUrl = sidecarSeasonPosters[s.season] ?: PluginMetaArtLocator.encode(pluginId, s.poster),
                episodeCount = s.episodes.size.takeIf { it > 0 },
            )
        }

        fun buildEpisodeEntity(
            titleKey: String,
            pluginId: String,
            season: Int,
            episode: Int,
            pluginEpisode: PluginMetaEpisode?,
            epNfo: NfoData?,
            sidecarStillUrl: String?,
        ): TitleEpisodeEntity? {
            val nfo = epNfo?.takeIf { it.kind == NfoKind.EPISODE || it.hasAnyData() }
            val name = nfo?.title?.takeIf { it.isNotBlank() } ?: pluginEpisode?.name?.takeIf { it.isNotBlank() }
            val overview = nfo?.plot?.takeIf { it.isNotBlank() } ?: pluginEpisode?.overview?.takeIf { it.isNotBlank() }
            val still = sidecarStillUrl ?: PluginMetaArtLocator.encode(pluginId, pluginEpisode?.still)
            val airDate = nfo?.premiered?.takeIf { it.isNotBlank() } ?: pluginEpisode?.airDate?.takeIf { it.isNotBlank() }
            val runtime = nfo?.runtimeMin
            if (name == null && overview == null && still == null && airDate == null && runtime == null) {
                return null
            }
            return TitleEpisodeEntity(
                titleKey = titleKey,
                season = season,
                episode = episode,
                name = name,
                overview = overview,
                stillUrl = still,
                airDate = airDate,
                runtimeMin = runtime,
            )
        }
    }
}
