package com.limelight.local.library

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import com.limelight.LimeLog
import com.limelight.local.DiagnosticLogSanitizer
import com.limelight.local.media.Artwork
import com.limelight.local.media.WallDatabase
import com.limelight.local.plugin.PluginMetaCandidate
import com.limelight.local.plugin.PluginMetaDetail
import com.limelight.local.plugin.PluginMetaEpisode
import com.limelight.local.plugin.PluginProtocolMapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.Closeable
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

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
    private const val MAX_HEADER_VALUE_LEN = 512
    private val json = Json { ignoreUnknownKeys = true }
    private val SAFE_PERSISTED_HEADERS = mapOf(
        "referer" to "Referer",
        "user-agent" to "User-Agent",
        "accept" to "Accept",
        "accept-language" to "Accept-Language",
    )

    /**
     * Strictly whitelists ONLY non-credential presentation/anti-hotlink headers (`Referer`,
     * `User-Agent`, `Accept`, `Accept-Language`) and strips `Cookie`, `Authorization`, `Host`,
     * and any credential/control-character values before persisting to Room or replaying on fetch.
     */
    fun sanitizeSafeHeaders(headers: Map<String, String>): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((k, v) in headers) {
            val canonical = SAFE_PERSISTED_HEADERS[k.trim().lowercase(Locale.ROOT)] ?: continue
            val cleanVal = v.trim()
            if (cleanVal.isEmpty() || cleanVal.length > MAX_HEADER_VALUE_LEN) continue
            if (cleanVal.any { ch -> ch == '\r' || ch == '\n' || ch == '\u0000' || (ch.code < 0x20 && ch != '\t') || ch.code == 0x7F }) {
                continue
            }
            if (canonical == "Referer" && hasUrlUserInfo(cleanVal)) continue
            out[canonical] = cleanVal
        }
        return out
    }

    private fun hasUrlUserInfo(raw: String): Boolean {
        val schemeIdx = raw.indexOf("://")
        if (schemeIdx < 0) return raw.contains('@')
        val start = schemeIdx + 3
        val end = raw.indexOfAny(charArrayOf('/', '?', '#'), start).let { if (it < 0) raw.length else it }
        return raw.substring(start, end).contains('@')
    }

    fun encode(pluginId: String, artwork: Artwork?): String? {
        val url = artwork?.url?.trim()?.takeIf { it.isNotEmpty() && it.length <= PluginProtocolMapper.MAX_META_URL_LEN }
            ?: return null
        return encode(pluginId, url, artwork.headers)
    }

    fun encode(pluginId: String, url: String, headers: Map<String, String> = emptyMap()): String {
        val encPlugin = URLEncoder.encode(pluginId.trim(), StandardCharsets.UTF_8.name())
        val safeHeaders = sanitizeSafeHeaders(headers)
        val hdrToken = if (safeHeaders.isEmpty()) {
            "_"
        } else {
            val rawJson = buildJsonObject {
                safeHeaders.forEach { (k, v) -> put(k, v) }
            }.toString()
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
            sanitizeSafeHeaders(decoded)
        }
        val url = rest.substring(secondSlash + 1).trim()
        if (url.isEmpty() || url.length > PluginProtocolMapper.MAX_META_URL_LEN) return null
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

    private fun decodeStringList(raw: String): List<String> =
        (json.parseToJsonElement(raw) as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            ?: emptyList()

    private fun encodeStringList(values: List<String>): String =
        buildJsonArray { values.forEach { add(JsonPrimitive(it)) } }.toString()

    override fun getOrder(): List<String> {
        val raw = prefs.getString(KEY_ORDER, null)?.takeIf { it.isNotBlank() } ?: return emptyList()
        return runCatching { decodeStringList(raw) }.getOrDefault(emptyList())
    }

    override fun setOrder(pluginIds: List<String>) {
        prefs.edit().putString(KEY_ORDER, encodeStringList(pluginIds.distinct())).apply()
    }

    override fun getDisabledIds(): Set<String> {
        val raw = prefs.getString(KEY_DISABLED, null)?.takeIf { it.isNotBlank() } ?: return emptySet()
        return runCatching { decodeStringList(raw).toSet() }.getOrDefault(emptySet())
    }

    override fun setDisabledIds(pluginIds: Set<String>) {
        prefs.edit().putString(KEY_DISABLED, encodeStringList(pluginIds.toList().sorted())).apply()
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
 * Per-scan circuit breaker (`P7 R1 #3`): if a metadata plugin suffers [failureThreshold]
 * consecutive timeouts or exceptions during a scan, it is tripped and skipped for the remainder
 * of that scan so a broken plugin never stalls large libraries.
 */
class MetadataPluginScanCircuitBreaker(
    private val failureThreshold: Int = MetadataPluginProvider.DEFAULT_CIRCUIT_BREAKER_THRESHOLD,
) {
    private val lock = Any()
    private val consecutiveFailures = HashMap<String, Int>()
    private val tripped = HashSet<String>()

    fun isTripped(pluginId: String): Boolean = synchronized(lock) {
        pluginId in tripped
    }

    fun trip(pluginId: String) = synchronized(lock) {
        tripped += pluginId
    }

    fun recordSuccess(pluginId: String) = synchronized(lock) {
        consecutiveFailures.remove(pluginId)
    }

    fun recordFailure(pluginId: String): Boolean = synchronized(lock) {
        if (pluginId in tripped) return true
        val count = (consecutiveFailures[pluginId] ?: 0) + 1
        consecutiveFailures[pluginId] = count
        if (count >= failureThreshold.coerceAtLeast(1)) {
            tripped += pluginId
            LimeLog.warning(
                "depth3d: metadata plugin '$pluginId' tripped circuit breaker after $count consecutive failures; skipping for rest of scan",
            )
            return true
        }
        false
    }
}

/**
 * Persistent/in-memory cache of:
 * 1. Per-file metadata-plugin misses (24h TTL) and failures (exponential backoff) keyed by
 *    `(pluginId, fileFingerprint)` so incremental scans never re-query unchanged files (`P7 R1 #3`).
 * 2. Cross-scan plugin-level circuit-breaker backoff (`10m -> 1h -> 6h`, reset on success) so a
 *    persistently failing plugin makes 0 calls across subsequent incremental scans until backoff
 *    expires (`P7 R2 #2`).
 */
interface MetadataPluginLookupCache {
    fun shouldSkip(pluginId: String, fileFingerprint: String, nowMs: Long): Boolean
    fun recordMiss(pluginId: String, fileFingerprint: String, nowMs: Long)
    fun recordFailure(pluginId: String, fileFingerprint: String, nowMs: Long)
    fun isPluginBackedOff(pluginId: String, nowMs: Long): Boolean
    fun recordPluginFailure(
        pluginId: String,
        nowMs: Long,
        tripThreshold: Int = MetadataPluginProvider.DEFAULT_CIRCUIT_BREAKER_THRESHOLD,
    ): Boolean
    fun recordPluginSuccess(pluginId: String)
    fun clear(pluginId: String, fileFingerprint: String)
    fun invalidatePlugin(pluginId: String)
    fun clearAll()
    fun flush() {}

    companion object {
        const val MISS_TTL_MS = 24L * 60L * 60L * 1000L
        val FAILURE_BACKOFF_SCHEDULE_MS: LongArray = longArrayOf(
            60_000L, // 1 min
            5L * 60_000L, // 5 min
            30L * 60_000L, // 30 min
            2L * 60L * 60_000L, // 2 h
            6L * 60L * 60_000L, // 6 h
        )
        val PLUGIN_BACKOFF_SCHEDULE_MS: LongArray = longArrayOf(
            10L * 60_000L, // 10 min
            60L * 60_000L, // 1 h
            6L * 60L * 60_000L, // 6 h
        )
        const val MAX_ENTRIES_PER_PLUGIN = 24_000
        const val MAX_ENTRIES = MAX_ENTRIES_PER_PLUGIN
        const val DEFAULT_FLUSH_INTERVAL_MS = 2_000L
        const val DEFAULT_FLUSH_BATCH_SIZE = 100

        fun backoffForFailureCount(failureCount: Int): Long {
            val idx = (failureCount - 1).coerceIn(0, FAILURE_BACKOFF_SCHEDULE_MS.lastIndex)
            return FAILURE_BACKOFF_SCHEDULE_MS[idx]
        }

        fun pluginBackoffForLevel(level: Int): Long {
            val idx = (level - 1).coerceIn(0, PLUGIN_BACKOFF_SCHEDULE_MS.lastIndex)
            return PLUGIN_BACKOFF_SCHEDULE_MS[idx]
        }
    }
}

private data class CachedMetaLookupEntry(
    val expiresAtMs: Long,
    val failureCount: Int = 0,
)

private data class CachedPluginBackoff(
    val consecutiveFailures: Int = 0,
    val backoffLevel: Int = 0,
    val backoffUntilMs: Long = 0L,
)

class InMemoryMetadataPluginLookupCache(
    private val maxEntriesPerPlugin: Int = MetadataPluginLookupCache.MAX_ENTRIES_PER_PLUGIN,
) : MetadataPluginLookupCache {
    private val lock = Any()
    private val entriesByPlugin = HashMap<String, LinkedHashMap<String, CachedMetaLookupEntry>>()
    private val pluginBackoffs = HashMap<String, CachedPluginBackoff>()

    override fun shouldSkip(pluginId: String, fileFingerprint: String, nowMs: Long): Boolean = synchronized(lock) {
        val map = entriesByPlugin[pluginId] ?: return false
        val entry = map[fileFingerprint] ?: return false
        if (nowMs >= entry.expiresAtMs) {
            map.remove(fileFingerprint)
            if (map.isEmpty()) entriesByPlugin.remove(pluginId)
            return false
        }
        true
    }

    override fun recordMiss(pluginId: String, fileFingerprint: String, nowMs: Long) = synchronized(lock) {
        val map = entriesByPlugin.getOrPut(pluginId) { LinkedHashMap() }
        map[fileFingerprint] = CachedMetaLookupEntry(
            expiresAtMs = nowMs + MetadataPluginLookupCache.MISS_TTL_MS,
            failureCount = 0,
        )
        trimPluginLocked(pluginId, map, nowMs)
    }

    override fun recordFailure(pluginId: String, fileFingerprint: String, nowMs: Long) = synchronized(lock) {
        val map = entriesByPlugin.getOrPut(pluginId) { LinkedHashMap() }
        val prevCount = map[fileFingerprint]?.failureCount ?: 0
        val nextCount = prevCount + 1
        val backoff = MetadataPluginLookupCache.backoffForFailureCount(nextCount)
        map[fileFingerprint] = CachedMetaLookupEntry(
            expiresAtMs = nowMs + backoff,
            failureCount = nextCount,
        )
        trimPluginLocked(pluginId, map, nowMs)
    }

    override fun isPluginBackedOff(pluginId: String, nowMs: Long): Boolean = synchronized(lock) {
        val state = pluginBackoffs[pluginId] ?: return false
        nowMs < state.backoffUntilMs
    }

    override fun recordPluginFailure(pluginId: String, nowMs: Long, tripThreshold: Int): Boolean =
        synchronized(lock) {
            val prev = pluginBackoffs[pluginId]
            val threshold = tripThreshold.coerceAtLeast(1)
            val nextConsecutive = (prev?.consecutiveFailures ?: 0) + 1
            val prevLevel = prev?.backoffLevel ?: 0
            val shouldTrip = prevLevel > 0 || nextConsecutive >= threshold
            if (shouldTrip) {
                val nextLevel = (prevLevel + 1).coerceAtMost(MetadataPluginLookupCache.PLUGIN_BACKOFF_SCHEDULE_MS.size)
                val durationMs = MetadataPluginLookupCache.pluginBackoffForLevel(nextLevel)
                pluginBackoffs[pluginId] = CachedPluginBackoff(
                    consecutiveFailures = 0,
                    backoffLevel = nextLevel,
                    backoffUntilMs = nowMs + durationMs,
                )
                LimeLog.warning(
                    "depth3d: metadata plugin '$pluginId' entered cross-scan backoff level $nextLevel (${durationMs / 60_000L}m)",
                )
                true
            } else {
                pluginBackoffs[pluginId] = CachedPluginBackoff(
                    consecutiveFailures = nextConsecutive,
                    backoffLevel = 0,
                    backoffUntilMs = 0L,
                )
                false
            }
        }

    override fun recordPluginSuccess(pluginId: String) = synchronized(lock) {
        pluginBackoffs.remove(pluginId)
        Unit
    }

    override fun clear(pluginId: String, fileFingerprint: String) {
        synchronized(lock) {
            val map = entriesByPlugin[pluginId] ?: return
            map.remove(fileFingerprint)
            if (map.isEmpty()) entriesByPlugin.remove(pluginId)
        }
    }

    override fun invalidatePlugin(pluginId: String) = synchronized(lock) {
        entriesByPlugin.remove(pluginId)
        pluginBackoffs.remove(pluginId)
        Unit
    }

    override fun clearAll() = synchronized(lock) {
        entriesByPlugin.clear()
        pluginBackoffs.clear()
    }

    private fun trimPluginLocked(
        pluginId: String,
        map: LinkedHashMap<String, CachedMetaLookupEntry>,
        nowMs: Long,
    ) {
        val cap = maxEntriesPerPlugin.coerceAtLeast(1)
        if (map.size <= cap) return
        map.entries.removeIf { nowMs >= it.value.expiresAtMs }
        if (map.size > cap) {
            val targetSize = (cap * 3 / 4).coerceAtLeast(1).coerceAtMost(cap)
            val toDrop = map.entries
                .sortedBy { it.value.expiresAtMs }
                .take(map.size - targetSize)
            for (e in toDrop) map.remove(e.key)
        }
        if (map.isEmpty()) entriesByPlugin.remove(pluginId)
    }
}

/**
 * Room-backed persistent metadata lookup cache & cross-scan plugin backoff repository (`P7 R3`):
 * - Persists ONLY incremental row upserts/deletes into Room (`metadata_plugin_lookup_cache` +
 *   `metadata_plugin_backoff`) on a dedicated single-thread background IO executor — NEVER holds
 *   locks during DB IO, NEVER encodes whole-cache JSON, and NEVER calls `SharedPreferences.apply()`.
 * - Enforces an independent per-plugin capacity ([maxEntriesPerPlugin], default 24,000) with
 *   expiry-first eviction so multiple plugins never evict each other.
 * - Exposes a single process-wide repository singleton via [get] shared across [LibraryScanner],
 *   [com.limelight.local.wall.PluginHost], and [com.limelight.local.wall.WallModel] to eliminate
 *   multi-instance invalidation races.
 */
class RoomMetadataPluginLookupCache(
    private val database: WallDatabase,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val flushIntervalMs: Long = MetadataPluginLookupCache.DEFAULT_FLUSH_INTERVAL_MS,
    private val flushBatchSize: Int = MetadataPluginLookupCache.DEFAULT_FLUSH_BATCH_SIZE,
    private val maxEntriesPerPlugin: Int = MetadataPluginLookupCache.MAX_ENTRIES_PER_PLUGIN,
) : MetadataPluginLookupCache, Closeable {

    private data class DeltaBatch(
        val clearAll: Boolean,
        val invalidatedPlugins: Set<String>,
        val deletedEntries: List<Pair<String, String>>,
        val upsertedEntries: List<MetadataPluginLookupCacheEntity>,
        val deletedBackoffs: Set<String>,
        val upsertedBackoffs: List<MetadataPluginBackoffEntity>,
        val pluginsToPrune: Set<String>,
        val nowMs: Long,
    ) {
        val isEmpty: Boolean
            get() = !clearAll &&
                invalidatedPlugins.isEmpty() &&
                deletedEntries.isEmpty() &&
                upsertedEntries.isEmpty() &&
                deletedBackoffs.isEmpty() &&
                upsertedBackoffs.isEmpty() &&
                pluginsToPrune.isEmpty()
    }

    private val dao: MetadataPluginCacheDao = database.metadataPluginCache()
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "depth3d-meta-cache-io").apply { isDaemon = true }
    }
    private val lock = Any()
    private val loadedPlugins = HashSet<String>()
    private var backoffsLoaded = false
    private val entriesByPlugin = HashMap<String, LinkedHashMap<String, CachedMetaLookupEntry>>()
    private val pluginBackoffs = HashMap<String, CachedPluginBackoff>()

    // Incremental pending delta queues (snapshotted & cleared under `lock` before IO commit)
    private var pendingClearAll = false
    private val pendingInvalidatedPlugins = LinkedHashSet<String>()
    private val pendingUpserts = LinkedHashMap<Pair<String, String>, CachedMetaLookupEntry>()
    private val pendingDeletes = LinkedHashSet<Pair<String, String>>()
    private val pendingBackoffUpserts = LinkedHashMap<String, CachedPluginBackoff>()
    private val pendingBackoffDeletes = LinkedHashSet<String>()
    private val pendingPrunePlugins = LinkedHashSet<String>()
    private var dirtyCount = 0
    private var lastFlushAtMs = 0L
    private var flushScheduled = false
    private var persistWarnLogged = false
    @Volatile
    private var closed = false

    @Volatile
    internal var dbTransactionCountForTest: Int = 0
        private set

    override fun shouldSkip(pluginId: String, fileFingerprint: String, nowMs: Long): Boolean {
        ensurePluginLoaded(pluginId, nowMs)
        var scheduleAsync = false
        val skip = synchronized(lock) {
            val map = entriesByPlugin[pluginId] ?: return false
            val entry = map[fileFingerprint] ?: return false
            if (nowMs >= entry.expiresAtMs) {
                map.remove(fileFingerprint)
                if (map.isEmpty()) entriesByPlugin.remove(pluginId)
                val k = pluginId to fileFingerprint
                pendingUpserts.remove(k)
                pendingDeletes.add(k)
                scheduleAsync = markDirtyAndCheckFlushLocked(nowMs)
                false
            } else {
                true
            }
        }
        if (scheduleAsync) scheduleAsyncDrain()
        return skip
    }

    override fun recordMiss(pluginId: String, fileFingerprint: String, nowMs: Long) {
        ensurePluginLoaded(pluginId, nowMs)
        val scheduleAsync = synchronized(lock) {
            val map = entriesByPlugin.getOrPut(pluginId) { LinkedHashMap() }
            val entry = CachedMetaLookupEntry(
                expiresAtMs = nowMs + MetadataPluginLookupCache.MISS_TTL_MS,
                failureCount = 0,
            )
            map[fileFingerprint] = entry
            val k = pluginId to fileFingerprint
            pendingDeletes.remove(k)
            pendingUpserts[k] = entry
            prunePluginInMemoryLocked(pluginId, map, nowMs)
            markDirtyAndCheckFlushLocked(nowMs)
        }
        if (scheduleAsync) scheduleAsyncDrain()
    }

    override fun recordFailure(pluginId: String, fileFingerprint: String, nowMs: Long) {
        ensurePluginLoaded(pluginId, nowMs)
        val scheduleAsync = synchronized(lock) {
            val map = entriesByPlugin.getOrPut(pluginId) { LinkedHashMap() }
            val nextCount = (map[fileFingerprint]?.failureCount ?: 0) + 1
            val entry = CachedMetaLookupEntry(
                expiresAtMs = nowMs + MetadataPluginLookupCache.backoffForFailureCount(nextCount),
                failureCount = nextCount,
            )
            map[fileFingerprint] = entry
            val k = pluginId to fileFingerprint
            pendingDeletes.remove(k)
            pendingUpserts[k] = entry
            prunePluginInMemoryLocked(pluginId, map, nowMs)
            markDirtyAndCheckFlushLocked(nowMs)
        }
        if (scheduleAsync) scheduleAsyncDrain()
    }

    override fun isPluginBackedOff(pluginId: String, nowMs: Long): Boolean {
        ensureBackoffsLoaded()
        return synchronized(lock) {
            val state = pluginBackoffs[pluginId] ?: return false
            nowMs < state.backoffUntilMs
        }
    }

    override fun recordPluginFailure(pluginId: String, nowMs: Long, tripThreshold: Int): Boolean {
        ensureBackoffsLoaded()
        var tripped = false
        var scheduleAsync = false
        synchronized(lock) {
            val prev = pluginBackoffs[pluginId]
            val threshold = tripThreshold.coerceAtLeast(1)
            val nextConsecutive = (prev?.consecutiveFailures ?: 0) + 1
            val prevLevel = prev?.backoffLevel ?: 0
            val shouldTrip = prevLevel > 0 || nextConsecutive >= threshold
            val nextState = if (shouldTrip) {
                tripped = true
                val nextLevel = (prevLevel + 1).coerceAtMost(MetadataPluginLookupCache.PLUGIN_BACKOFF_SCHEDULE_MS.size)
                val durationMs = MetadataPluginLookupCache.pluginBackoffForLevel(nextLevel)
                LimeLog.warning(
                    "depth3d: metadata plugin '$pluginId' entered cross-scan backoff level $nextLevel (${durationMs / 60_000L}m)",
                )
                CachedPluginBackoff(
                    consecutiveFailures = 0,
                    backoffLevel = nextLevel,
                    backoffUntilMs = nowMs + durationMs,
                )
            } else {
                CachedPluginBackoff(
                    consecutiveFailures = nextConsecutive,
                    backoffLevel = 0,
                    backoffUntilMs = 0L,
                )
            }
            pluginBackoffs[pluginId] = nextState
            pendingBackoffDeletes.remove(pluginId)
            pendingBackoffUpserts[pluginId] = nextState
            if (!tripped) {
                scheduleAsync = markDirtyAndCheckFlushLocked(nowMs)
            } else {
                dirtyCount += 1
            }
        }
        if (tripped) {
            // Persist tripped cross-scan backoff immediately (off main thread, deterministic on IO)
            flushOffMainThread(waitIfOffMain = true)
        } else if (scheduleAsync) {
            scheduleAsyncDrain()
        }
        return tripped
    }

    override fun recordPluginSuccess(pluginId: String) {
        ensureBackoffsLoaded()
        val hadBackoff = synchronized(lock) {
            val removed = pluginBackoffs.remove(pluginId) != null
            if (removed) {
                pendingBackoffUpserts.remove(pluginId)
                pendingBackoffDeletes.add(pluginId)
                dirtyCount += 1
            }
            removed
        }
        if (hadBackoff) {
            flushOffMainThread(waitIfOffMain = true)
        }
    }

    override fun clear(pluginId: String, fileFingerprint: String) {
        ensurePluginLoaded(pluginId, clock())
        val scheduleAsync = synchronized(lock) {
            val map = entriesByPlugin[pluginId]
            val removed = map?.remove(fileFingerprint) != null
            if (map != null && map.isEmpty()) entriesByPlugin.remove(pluginId)
            if (removed) {
                val k = pluginId to fileFingerprint
                pendingUpserts.remove(k)
                pendingDeletes.add(k)
                markDirtyAndCheckFlushLocked(clock())
            } else {
                false
            }
        }
        if (scheduleAsync) scheduleAsyncDrain()
    }

    override fun invalidatePlugin(pluginId: String) {
        synchronized(lock) {
            // Mark plugin loaded (as empty) so no stale disk rows can later hydrate over this invalidation
            loadedPlugins.add(pluginId)
            entriesByPlugin.remove(pluginId)
            pluginBackoffs.remove(pluginId)
            pendingInvalidatedPlugins.add(pluginId)
            pendingUpserts.keys.removeIf { it.first == pluginId }
            pendingDeletes.removeIf { it.first == pluginId }
            pendingBackoffUpserts.remove(pluginId)
            pendingBackoffDeletes.remove(pluginId)
            pendingPrunePlugins.remove(pluginId)
            dirtyCount += 1
        }
        flushOffMainThread(waitIfOffMain = true)
    }

    override fun clearAll() {
        synchronized(lock) {
            loadedPlugins.clear()
            backoffsLoaded = true
            entriesByPlugin.clear()
            pluginBackoffs.clear()
            pendingClearAll = true
            pendingInvalidatedPlugins.clear()
            pendingUpserts.clear()
            pendingDeletes.clear()
            pendingBackoffUpserts.clear()
            pendingBackoffDeletes.clear()
            pendingPrunePlugins.clear()
            dirtyCount += 1
        }
        flushOffMainThread(waitIfOffMain = true)
    }

    override fun flush() {
        flushOffMainThread(waitAlways = true)
    }

    internal fun awaitIoIdleForTest() {
        if (closed) return
        ioExecutor.submit {}.get()
    }

    override fun close() {
        if (closed) return
        flushOffMainThread(waitAlways = true)
        closed = true
        ioExecutor.shutdown()
    }

    // Blocks on ioExecutor via Future.get(); callers must be off the main thread
    // (scanner, Fix Match flowOn(IO), settings withContext(IO)).
    private fun ensurePluginLoaded(pluginId: String, nowMs: Long) {
        synchronized(lock) {
            if (pluginId in loadedPlugins) return
        }
        if (closed) return
        val rows = try {
            // Submit on FIFO ioExecutor so any previously queued clearAll/invalidatePlugin finishes first
            ioExecutor.submit<List<MetadataPluginLookupCacheEntity>> {
                dao.listActiveEntriesForPlugin(pluginId, nowMs)
            }.get()
        } catch (t: Throwable) {
            logErrorOnce("load entries for $pluginId", t)
            emptyList()
        }
        synchronized(lock) {
            if (pluginId in loadedPlugins) return
            val map = entriesByPlugin.getOrPut(pluginId) { LinkedHashMap(rows.size) }
            for (row in rows) {
                val k = pluginId to row.fileFingerprint
                if (k !in pendingDeletes && k !in pendingUpserts && row.fileFingerprint !in map) {
                    map[row.fileFingerprint] = CachedMetaLookupEntry(
                        expiresAtMs = row.expiresAtMs,
                        failureCount = row.failureCount,
                    )
                }
            }
            if (map.isEmpty()) entriesByPlugin.remove(pluginId)
            loadedPlugins.add(pluginId)
        }
    }

    // Blocks on ioExecutor via Future.get(); callers must be off the main thread
    // (scanner, Fix Match flowOn(IO), settings withContext(IO)).
    private fun ensureBackoffsLoaded() {
        synchronized(lock) {
            if (backoffsLoaded) return
        }
        if (closed) return
        val rows = try {
            ioExecutor.submit<List<MetadataPluginBackoffEntity>> {
                dao.listAllBackoffs()
            }.get()
        } catch (t: Throwable) {
            logErrorOnce("load backoffs", t)
            emptyList()
        }
        synchronized(lock) {
            if (backoffsLoaded) return
            for (row in rows) {
                if (row.pluginId !in pendingInvalidatedPlugins &&
                    row.pluginId !in pendingBackoffDeletes &&
                    row.pluginId !in pendingBackoffUpserts &&
                    row.pluginId !in pluginBackoffs
                ) {
                    pluginBackoffs[row.pluginId] = CachedPluginBackoff(
                        consecutiveFailures = row.consecutiveFailures,
                        backoffLevel = row.backoffLevel,
                        backoffUntilMs = row.backoffUntilMs,
                    )
                }
            }
            backoffsLoaded = true
        }
    }

    private fun prunePluginInMemoryLocked(
        pluginId: String,
        map: LinkedHashMap<String, CachedMetaLookupEntry>,
        nowMs: Long,
    ) {
        val cap = maxEntriesPerPlugin.coerceAtLeast(1)
        if (map.size <= cap) return
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (nowMs >= e.value.expiresAtMs) {
                iter.remove()
                val k = pluginId to e.key
                pendingUpserts.remove(k)
                pendingDeletes.add(k)
            }
        }
        if (map.size > cap) {
            val targetSize = (cap * 3 / 4).coerceAtLeast(1).coerceAtMost(cap)
            val drop = map.entries
                .sortedBy { it.value.expiresAtMs }
                .take(map.size - targetSize)
            for (d in drop) {
                map.remove(d.key)
                val k = pluginId to d.key
                pendingUpserts.remove(k)
                pendingDeletes.add(k)
            }
        }
        pendingPrunePlugins.add(pluginId)
        if (map.isEmpty()) entriesByPlugin.remove(pluginId)
    }

    private fun markDirtyAndCheckFlushLocked(nowMs: Long): Boolean {
        dirtyCount += 1
        if (flushScheduled) return false
        val intervalElapsed = lastFlushAtMs == 0L || (nowMs - lastFlushAtMs) >= flushIntervalMs.coerceAtLeast(0L)
        if (dirtyCount >= flushBatchSize.coerceAtLeast(1) || intervalElapsed) {
            flushScheduled = true
            return true
        }
        return false
    }

    private fun snapshotDeltaLocked(nowMs: Long): DeltaBatch {
        val batch = DeltaBatch(
            clearAll = pendingClearAll,
            invalidatedPlugins = pendingInvalidatedPlugins.toSet(),
            deletedEntries = pendingDeletes.toList(),
            upsertedEntries = pendingUpserts.entries.map { (k, v) ->
                MetadataPluginLookupCacheEntity(
                    pluginId = k.first,
                    fileFingerprint = k.second,
                    expiresAtMs = v.expiresAtMs,
                    failureCount = v.failureCount,
                )
            },
            deletedBackoffs = pendingBackoffDeletes.toSet(),
            upsertedBackoffs = pendingBackoffUpserts.entries.map { (pid, b) ->
                MetadataPluginBackoffEntity(
                    pluginId = pid,
                    consecutiveFailures = b.consecutiveFailures,
                    backoffLevel = b.backoffLevel,
                    backoffUntilMs = b.backoffUntilMs,
                )
            },
            pluginsToPrune = pendingPrunePlugins.toSet(),
            nowMs = nowMs,
        )
        pendingClearAll = false
        pendingInvalidatedPlugins.clear()
        pendingDeletes.clear()
        pendingUpserts.clear()
        pendingBackoffDeletes.clear()
        pendingBackoffUpserts.clear()
        pendingPrunePlugins.clear()
        dirtyCount = 0
        flushScheduled = false
        if (!batch.isEmpty) {
            lastFlushAtMs = nowMs
        }
        return batch
    }

    private fun scheduleAsyncDrain() {
        if (closed) return
        try {
            ioExecutor.submit { drainPendingToRoom() }
        } catch (t: Throwable) {
            logErrorOnce("schedule flush", t)
        }
    }

    private fun flushOffMainThread(waitIfOffMain: Boolean = false, waitAlways: Boolean = false) {
        if (closed) return
        try {
            val future = ioExecutor.submit { drainPendingToRoom() }
            if (waitAlways || (waitIfOffMain && !isMainThread())) {
                future.get()
            }
        } catch (t: Throwable) {
            logErrorOnce("flush", t)
        }
    }

    private fun drainPendingToRoom() {
        val batch = synchronized(lock) {
            snapshotDeltaLocked(clock())
        }
        if (batch.isEmpty) return
        // Execute Room transaction strictly outside `lock` on the background IO thread
        try {
            dao.applyBatch(
                clearAll = batch.clearAll,
                invalidatedPlugins = batch.invalidatedPlugins,
                deletedEntries = batch.deletedEntries,
                upsertedEntries = batch.upsertedEntries,
                deletedBackoffs = batch.deletedBackoffs,
                upsertedBackoffs = batch.upsertedBackoffs,
                pluginsToPrune = batch.pluginsToPrune,
                nowMs = batch.nowMs,
                maxEntriesPerPlugin = maxEntriesPerPlugin,
            )
            dbTransactionCountForTest += 1
        } catch (t: Throwable) {
            logErrorOnce("apply batch", t)
        }
    }

    private fun logErrorOnce(action: String, t: Throwable) {
        if (!persistWarnLogged) {
            persistWarnLogged = true
            LimeLog.warning(
                "depth3d: Room metadata plugin lookup cache failed to $action (${t.javaClass.simpleName}): " +
                    DiagnosticLogSanitizer.sanitizeMessageHead(t.message),
            )
        }
    }

    private fun isMainThread(): Boolean = try {
        val main = Looper.getMainLooper()
        main != null && Looper.myLooper() === main
    } catch (_: Throwable) {
        false
    }

    companion object {
        @Volatile
        private var singletonInstance: RoomMetadataPluginLookupCache? = null

        @Volatile
        private var singletonDatabase: WallDatabase? = null

        /**
         * Process-wide shared [RoomMetadataPluginLookupCache] singleton backed by [WallDatabase]
         * (`P7 R3 #4`). Shared by [LibraryScanner], [com.limelight.local.wall.PluginHost], and
         * [com.limelight.local.wall.WallModel] so scans and lifecycle invalidations never race
         * across separate cache instances.
         */
        fun get(context: Context): RoomMetadataPluginLookupCache {
            val db = WallDatabase.get(context.applicationContext)
            val existing = singletonInstance
            if (existing != null && singletonDatabase === db) return existing
            return synchronized(this) {
                val cur = singletonInstance
                if (cur != null && singletonDatabase === db) {
                    cur
                } else {
                    RoomMetadataPluginLookupCache(db).also {
                        singletonDatabase = db
                        singletonInstance = it
                        deleteLegacyPrefsCache(context.applicationContext)
                    }
                }
            }
        }

        /** Pre-Room (P7 r2) SharedPreferences cache, up to ~5 MB; no longer read. */
        internal const val LEGACY_PREFS_NAME = "depth3d_metadata_plugin_cache"

        private fun deleteLegacyPrefsCache(appContext: Context) {
            Thread({
                runCatching { appContext.deleteSharedPreferences(LEGACY_PREFS_NAME) }
            }, "meta-cache-legacy-cleanup").apply { isDaemon = true }.start()
        }

        internal fun resetSingletonForTest() = synchronized(this) {
            singletonInstance?.close()
            singletonInstance = null
            singletonDatabase = null
        }
    }
}

/**
 * Host-side coordinator for `metadata`-capable plugins (`docs/specs/09-infuse-home.md` P7):
 * - Calls enabled metadata plugins strictly in the Settings › 资料来源 › 资料插件 order.
 * - Enforces a 10-second per-call timeout, per-plugin pacing during background scans, per-scan
 *   circuit breaking after consecutive failures, and miss/failure caching across incremental scans.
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
    val lookupCache: MetadataPluginLookupCache = InMemoryMetadataPluginLookupCache(),
    val circuitBreakerThreshold: Int = DEFAULT_CIRCUIT_BREAKER_THRESHOLD,
) {
    private sealed interface CallOutcome<out T> {
        data class Success<T>(val value: T) : CallOutcome<T>
        data object Failed : CallOutcome<Nothing>
    }

    private val pluginMutexes = ConcurrentHashMap<String, Mutex>()
    private val lastCallEndByPlugin = ConcurrentHashMap<String, Long>()

    private fun mutexFor(pluginId: String): Mutex =
        pluginMutexes.computeIfAbsent(pluginId) { Mutex() }

    fun currentLanguageTag(): String = languageProvider().code

    fun newScanCircuitBreaker(): MetadataPluginScanCircuitBreaker =
        MetadataPluginScanCircuitBreaker(circuitBreakerThreshold)

    suspend fun hasActivePlugins(): Boolean = try {
        bridge.listActivePlugins().isNotEmpty()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        false
    }

    /**
     * Returns true when at least one active metadata plugin does NOT currently have a valid
     * miss/failure cache entry for [fileFingerprint]. Used by incremental scans to avoid
     * re-querying unchanged `PENDING` files that already missed/failed.
     */
    suspend fun hasUncachedActivePlugin(fileFingerprint: String): Boolean {
        val plugins = safeListActivePlugins()
        if (plugins.isEmpty()) return false
        val now = clock()
        return plugins.any {
            !lookupCache.isPluginBackedOff(it.pluginId, now) &&
                !lookupCache.shouldSkip(it.pluginId, fileFingerprint, now)
        }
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
        circuitBreaker: MetadataPluginScanCircuitBreaker? = null,
        fileFingerprint: String? = null,
        bypassLookupCache: Boolean = false,
    ): MetadataPluginMatchResult? {
        val cleanTitle = query.title.trim()
        if (cleanTitle.isEmpty()) return null
        val plugins = safeListActivePlugins()
        if (plugins.isEmpty()) return null
        val reqKindWire = kindToWire(kind)

        for (plugin in plugins) {
            if (circuitBreaker?.isTripped(plugin.pluginId) == true) continue
            val now = clock()
            if (!bypassLookupCache && lookupCache.isPluginBackedOff(plugin.pluginId, now)) continue
            if (!bypassLookupCache && fileFingerprint != null &&
                lookupCache.shouldSkip(plugin.pluginId, fileFingerprint, now)
            ) {
                continue
            }

            beforeRequest()
            val matchOutcome = safeMatchMetadataOutcome(
                pluginId = plugin.pluginId,
                query = cleanTitle,
                year = query.year,
                kind = kind,
                language = language,
                applyBackgroundPacing = true,
            )
            if (matchOutcome !is CallOutcome.Success) {
                val failNow = clock()
                val trippedLocal = circuitBreaker?.recordFailure(plugin.pluginId) == true
                val trippedPersistent = lookupCache.recordPluginFailure(plugin.pluginId, failNow, circuitBreakerThreshold)
                if (trippedLocal || trippedPersistent) {
                    circuitBreaker?.trip(plugin.pluginId)
                }
                if (fileFingerprint != null) {
                    lookupCache.recordFailure(plugin.pluginId, fileFingerprint, failNow)
                }
                continue
            }

            val sameKind = matchOutcome.value
                .asSequence()
                .mapNotNull(::sanitizeCandidate)
                .filter { it.kind == reqKindWire }
                .take(MAX_CANDIDATES_PER_PLUGIN)
                .toList()
            if (sameKind.isEmpty()) {
                circuitBreaker?.recordSuccess(plugin.pluginId)
                lookupCache.recordPluginSuccess(plugin.pluginId)
                if (fileFingerprint != null) {
                    lookupCache.recordMiss(plugin.pluginId, fileFingerprint, clock())
                }
                continue
            }

            val scorerCandidates = sameKind.map { c ->
                MatchCandidate(
                    id = c.id,
                    title = c.title,
                    originalTitle = c.originalTitle,
                    year = c.year,
                )
            }
            val best = MatchScorer.pickBest(query, scorerCandidates, minMatchThreshold = minMatchThreshold)
            if (best == null || best.level == MatchLevel.UNMATCHED || best.score <= minConfidenceToBeat) {
                circuitBreaker?.recordSuccess(plugin.pluginId)
                lookupCache.recordPluginSuccess(plugin.pluginId)
                if (fileFingerprint != null) {
                    lookupCache.recordMiss(plugin.pluginId, fileFingerprint, clock())
                }
                continue
            }

            val matchedCandidate = sameKind.firstOrNull { it.id == best.candidate.id } ?: continue
            beforeRequest()
            val detailOutcome = safeMetadataDetailOutcome(
                pluginId = plugin.pluginId,
                id = matchedCandidate.id,
                kind = kind,
                language = language,
                applyBackgroundPacing = true,
            )
            if (detailOutcome !is CallOutcome.Success) {
                val failNow = clock()
                val trippedLocal = circuitBreaker?.recordFailure(plugin.pluginId) == true
                val trippedPersistent = lookupCache.recordPluginFailure(plugin.pluginId, failNow, circuitBreakerThreshold)
                if (trippedLocal || trippedPersistent) {
                    circuitBreaker?.trip(plugin.pluginId)
                }
                if (fileFingerprint != null) {
                    lookupCache.recordFailure(plugin.pluginId, fileFingerprint, failNow)
                }
                continue
            }
            circuitBreaker?.recordSuccess(plugin.pluginId)
            lookupCache.recordPluginSuccess(plugin.pluginId)

            val rawDetail = detailOutcome.value
            // P7 R1 #7: reject detail whose id or kind disagrees with the requested candidate
            if (rawDetail.id != matchedCandidate.id || rawDetail.kind != reqKindWire) {
                LimeLog.warning(
                    "depth3d: metadata plugin '${plugin.pluginId}' returned mismatched detail " +
                        "(expected id='${matchedCandidate.id}' kind='$reqKindWire', " +
                        "got id='${rawDetail.id}' kind='${rawDetail.kind}'); discarding",
                )
                if (fileFingerprint != null) {
                    lookupCache.recordMiss(plugin.pluginId, fileFingerprint, clock())
                }
                continue
            }

            val detail = sanitizeDetail(rawDetail) ?: continue
            if (fileFingerprint != null) {
                lookupCache.clear(plugin.pluginId, fileFingerprint)
            }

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
     * Queries all enabled metadata plugins **in parallel** for Fix Match UI within [totalBudgetMs]
     * (default 10 s total budget across all plugins), emitting each plugin's candidates paired with
     * its configured priority index so simultaneously arriving batches preserve Settings order while
     * already-displayed rows never jump (`P7 R1 #4`, `P7 R2`).
     */
    internal fun searchForFixMatchIndexedFlow(
        query: String,
        year: Int?,
        kind: TitleKind,
        language: String = currentLanguageTag(),
        maxPerPlugin: Int = MAX_CANDIDATES_PER_PLUGIN,
        totalBudgetMs: Long = FIX_MATCH_TOTAL_BUDGET_MS,
    ): Flow<IndexedValue<List<FixMatchCandidate>>> = channelFlow {
        val clean = query.trim()
        if (clean.isEmpty()) return@channelFlow
        val plugins = safeListActivePlugins()
        if (plugins.isEmpty()) return@channelFlow
        val reqKindWire = kindToWire(kind)
        val perCallBudget = minOf(callTimeoutMs, totalBudgetMs.coerceAtLeast(1L))

        withTimeoutOrNull(totalBudgetMs.coerceAtLeast(1L)) {
            val jobs = plugins.mapIndexed { idx, plugin ->
                launch {
                    val outcome = safeMatchMetadataOutcome(
                        pluginId = plugin.pluginId,
                        query = clean,
                        year = year,
                        kind = kind,
                        language = language,
                        applyBackgroundPacing = false,
                        timeoutOverrideMs = perCallBudget,
                    )
                    if (outcome is CallOutcome.Success) {
                        lookupCache.recordPluginSuccess(plugin.pluginId)
                        val mapped = outcome.value
                            .asSequence()
                            .mapNotNull(::sanitizeCandidate)
                            .filter { it.kind == reqKindWire }
                            .take(maxPerPlugin)
                            .map { cand -> toFixMatchCandidate(plugin.pluginId, plugin.displayName, kind, cand) }
                            .toList()
                        if (mapped.isNotEmpty()) {
                            send(IndexedValue(idx, mapped))
                        }
                    }
                }
            }
            for (j in jobs) j.join()
        }
    }

    /**
     * Queries all enabled metadata plugins **in parallel** for Fix Match UI within [totalBudgetMs]
     * (default 10 s total budget across all plugins), emitting each plugin's candidates as soon as
     * it finishes so the UI can append plugin results progressively without blocking TMDB (`P7 R1 #4`).
     */
    fun searchForFixMatchFlow(
        query: String,
        year: Int?,
        kind: TitleKind,
        language: String = currentLanguageTag(),
        maxPerPlugin: Int = MAX_CANDIDATES_PER_PLUGIN,
        totalBudgetMs: Long = FIX_MATCH_TOTAL_BUDGET_MS,
    ): Flow<List<FixMatchCandidate>> = searchForFixMatchIndexedFlow(
        query = query,
        year = year,
        kind = kind,
        language = language,
        maxPerPlugin = maxPerPlugin,
        totalBudgetMs = totalBudgetMs,
    ).map { it.value }

    /**
     * Queries all enabled metadata plugins in parallel (bounded by [totalBudgetMs]) and returns
     * their merged candidates preserving configured plugin order.
     */
    suspend fun searchForFixMatch(
        query: String,
        year: Int?,
        kind: TitleKind,
        language: String = currentLanguageTag(),
        maxPerPlugin: Int = MAX_CANDIDATES_PER_PLUGIN,
        totalBudgetMs: Long = FIX_MATCH_TOTAL_BUDGET_MS,
    ): List<FixMatchCandidate> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()
        val plugins = safeListActivePlugins()
        if (plugins.isEmpty()) return emptyList()
        val reqKindWire = kindToWire(kind)
        val perCallBudget = minOf(callTimeoutMs, totalBudgetMs.coerceAtLeast(1L))
        val resultsByIndex = Array<List<FixMatchCandidate>>(plugins.size) { emptyList() }

        withTimeoutOrNull(totalBudgetMs.coerceAtLeast(1L)) {
            kotlinx.coroutines.coroutineScope {
                plugins.mapIndexed { idx, plugin ->
                    async {
                        val outcome = safeMatchMetadataOutcome(
                            pluginId = plugin.pluginId,
                            query = clean,
                            year = year,
                            kind = kind,
                            language = language,
                            applyBackgroundPacing = false,
                            timeoutOverrideMs = perCallBudget,
                        )
                        if (outcome is CallOutcome.Success) {
                            resultsByIndex[idx] = outcome.value
                                .asSequence()
                                .mapNotNull(::sanitizeCandidate)
                                .filter { it.kind == reqKindWire }
                                .take(maxPerPlugin)
                                .map { cand -> toFixMatchCandidate(plugin.pluginId, plugin.displayName, kind, cand) }
                                .toList()
                        }
                    }
                }.awaitAll()
            }
        }
        return resultsByIndex.flatMap { it }
    }

    /** Fetches full [PluginMetaDetail] for a Fix Match plugin candidate with strict 10s timeout & id/kind check. */
    suspend fun fetchDetailForFixMatch(
        pluginId: String,
        candidateId: String,
        kind: TitleKind,
        language: String = currentLanguageTag(),
    ): PluginMetaDetail? {
        val outcome = safeMetadataDetailOutcome(
            pluginId = pluginId,
            id = candidateId,
            kind = kind,
            language = language,
            applyBackgroundPacing = false,
        )
        val raw = (outcome as? CallOutcome.Success)?.value ?: return null
        val reqKindWire = kindToWire(kind)
        if (raw.id != candidateId || raw.kind != reqKindWire) {
            LimeLog.warning(
                "depth3d: metadata plugin '$pluginId' returned mismatched Fix Match detail " +
                    "(expected id='$candidateId' kind='$reqKindWire', got id='${raw.id}' kind='${raw.kind}'); discarding",
            )
            return null
        }
        return sanitizeDetail(raw)
    }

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

    private suspend fun safeMatchMetadataOutcome(
        pluginId: String,
        query: String,
        year: Int?,
        kind: TitleKind,
        language: String,
        applyBackgroundPacing: Boolean,
        timeoutOverrideMs: Long = callTimeoutMs,
    ): CallOutcome<List<PluginMetaCandidate>> = mutexFor(pluginId).withLock {
        if (applyBackgroundPacing) {
            pacePlugin(pluginId)
        }
        try {
            val list = withTimeout(timeoutOverrideMs) {
                bridge.matchMetadata(
                    pluginId = pluginId,
                    query = query,
                    year = year,
                    kind = kind,
                    language = language,
                    timeoutMs = timeoutOverrideMs,
                )
            }.take(MAX_CANDIDATES_PER_PLUGIN)
            CallOutcome.Success(list)
        } catch (_: TimeoutCancellationException) {
            LimeLog.warning("depth3d: metadata plugin '$pluginId' matchMetadata timed out after ${timeoutOverrideMs}ms")
            CallOutcome.Failed
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            LimeLog.warning(
                "depth3d: metadata plugin '$pluginId' matchMetadata failed: ${t.javaClass.simpleName}: " +
                    DiagnosticLogSanitizer.sanitizeMessageHead(t.message),
            )
            CallOutcome.Failed
        } finally {
            if (applyBackgroundPacing) {
                lastCallEndByPlugin[pluginId] = clock()
            }
        }
    }

    private suspend fun safeMetadataDetailOutcome(
        pluginId: String,
        id: String,
        kind: TitleKind,
        language: String,
        applyBackgroundPacing: Boolean,
        timeoutOverrideMs: Long = callTimeoutMs,
    ): CallOutcome<PluginMetaDetail> = mutexFor(pluginId).withLock {
        if (applyBackgroundPacing) {
            pacePlugin(pluginId)
        }
        try {
            val detail = withTimeout(timeoutOverrideMs) {
                bridge.metadataDetail(
                    pluginId = pluginId,
                    id = id,
                    kind = kind,
                    language = language,
                    timeoutMs = timeoutOverrideMs,
                )
            }
            CallOutcome.Success(detail)
        } catch (_: TimeoutCancellationException) {
            LimeLog.warning("depth3d: metadata plugin '$pluginId' metadataDetail timed out after ${timeoutOverrideMs}ms")
            CallOutcome.Failed
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            LimeLog.warning(
                "depth3d: metadata plugin '$pluginId' metadataDetail failed: ${t.javaClass.simpleName}: " +
                    DiagnosticLogSanitizer.sanitizeMessageHead(t.message),
            )
            CallOutcome.Failed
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
        const val FIX_MATCH_TOTAL_BUDGET_MS = 10_000L
        const val DEFAULT_BACKGROUND_SPACING_MS = 250L
        const val DEFAULT_CIRCUIT_BREAKER_THRESHOLD = 3
        const val MAX_CANDIDATES_PER_PLUGIN = 10
        private const val PROVIDER_PREFIX = "meta-plugin:"

        fun kindToWire(kind: TitleKind): String =
            if (kind == TitleKind.SERIES) "series" else "movie"

        fun fileFingerprint(
            sourceId: String,
            itemId: String,
            sizeBytes: Long,
            modifiedAt: Long,
            etag: String?,
            kind: String,
            normalizedTitle: String,
            year: Int?,
        ): String = "$sourceId|$itemId|$sizeBytes|$modifiedAt|${etag.orEmpty()}|$kind|$normalizedTitle|${year ?: ""}"

        fun sanitizeId(raw: String?): String? =
            raw?.trim()?.takeIf { PluginProtocolMapper.META_ID_REGEX.matches(it) }

        fun sanitizeTmdbId(raw: String?): String? =
            raw?.trim()?.takeIf { PluginProtocolMapper.TMDB_ID_REGEX.matches(it) }

        fun sanitizeImdbId(raw: String?): String? =
            raw?.trim()?.takeIf { PluginProtocolMapper.IMDB_ID_REGEX.matches(it) }

        fun sanitizeDoubanId(raw: String?): String? =
            raw?.trim()?.takeIf { PluginProtocolMapper.DOUBAN_ID_REGEX.matches(it) }

        private fun sanitizeShort(raw: String?, maxLen: Int): String? =
            raw?.replace('\r', ' ')
                ?.replace('\n', ' ')
                ?.replace('\u0000', ' ')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { if (it.length > maxLen) it.take(maxLen).trimEnd() else it }

        private fun sanitizeOverview(raw: String?): String? =
            raw?.replace('\u0000', ' ')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let {
                    if (it.length > PluginProtocolMapper.MAX_META_OVERVIEW_LEN) {
                        it.take(PluginProtocolMapper.MAX_META_OVERVIEW_LEN).trimEnd()
                    } else {
                        it
                    }
                }

        fun sanitizeCandidate(cand: PluginMetaCandidate): PluginMetaCandidate? {
            val cleanId = sanitizeId(cand.id) ?: return null
            val cleanKind = cand.kind.trim().lowercase(Locale.ROOT)
            if (cleanKind != "movie" && cleanKind != "series") return null
            val cleanTitle = sanitizeShort(cand.title, PluginProtocolMapper.MAX_META_TITLE_LEN) ?: return null
            return cand.copy(
                id = cleanId,
                kind = cleanKind,
                title = cleanTitle,
                originalTitle = sanitizeShort(cand.originalTitle, PluginProtocolMapper.MAX_META_TITLE_LEN),
                year = cand.year?.takeIf { it in 1800..3000 },
                overview = sanitizeOverview(cand.overview),
                ids = cand.ids.copy(
                    tmdb = sanitizeTmdbId(cand.ids.tmdb),
                    imdb = sanitizeImdbId(cand.ids.imdb),
                    douban = sanitizeDoubanId(cand.ids.douban),
                ),
            )
        }

        fun sanitizeDetail(detail: PluginMetaDetail): PluginMetaDetail? {
            val cleanId = sanitizeId(detail.id) ?: return null
            val cleanKind = detail.kind.trim().lowercase(Locale.ROOT)
            if (cleanKind != "movie" && cleanKind != "series") return null
            val cleanTitle = sanitizeShort(detail.title, PluginProtocolMapper.MAX_META_TITLE_LEN) ?: return null
            val cleanGenres = detail.genres
                .asSequence()
                .mapNotNull { sanitizeShort(it, PluginProtocolMapper.MAX_META_SHORT_LEN) }
                .distinct()
                .take(PluginProtocolMapper.MAX_META_GENRES)
                .toList()
            val cleanPeople = detail.people
                .asSequence()
                .mapNotNull { p ->
                    val name = sanitizeShort(p.name, PluginProtocolMapper.MAX_META_SHORT_LEN) ?: return@mapNotNull null
                    p.copy(
                        name = name,
                        role = sanitizeShort(p.role, PluginProtocolMapper.MAX_META_SHORT_LEN),
                        job = sanitizeShort(p.job, PluginProtocolMapper.MAX_META_SHORT_LEN),
                    )
                }
                .take(PluginProtocolMapper.MAX_META_PEOPLE)
                .toList()
            val cleanSeasons = detail.seasons
                .asSequence()
                .filter { it.season in 0..9999 }
                .take(PluginProtocolMapper.MAX_META_SEASONS)
                .map { s ->
                    s.copy(
                        name = sanitizeShort(s.name, PluginProtocolMapper.MAX_META_SHORT_LEN),
                        episodes = s.episodes
                            .asSequence()
                            .filter { it.episode in 0..99999 }
                            .take(PluginProtocolMapper.MAX_META_EPISODES_PER_SEASON)
                            .map { e ->
                                e.copy(
                                    name = sanitizeShort(e.name, PluginProtocolMapper.MAX_META_SHORT_LEN),
                                    overview = sanitizeOverview(e.overview),
                                    airDate = sanitizeShort(e.airDate, PluginProtocolMapper.MAX_META_SHORT_LEN),
                                )
                            }
                            .toList(),
                    )
                }
                .toList()
            val cleanRating = detail.rating?.let { r ->
                val src = sanitizeShort(r.source, PluginProtocolMapper.MAX_META_SHORT_LEN)
                if (src != null && r.value.isFinite() && r.value in 0f..10f) r.copy(source = src) else null
            }
            return detail.copy(
                id = cleanId,
                kind = cleanKind,
                title = cleanTitle,
                originalTitle = sanitizeShort(detail.originalTitle, PluginProtocolMapper.MAX_META_TITLE_LEN),
                year = detail.year?.takeIf { it in 1800..3000 },
                overview = sanitizeOverview(detail.overview),
                ids = detail.ids.copy(
                    tmdb = sanitizeTmdbId(detail.ids.tmdb),
                    imdb = sanitizeImdbId(detail.ids.imdb),
                    douban = sanitizeDoubanId(detail.ids.douban),
                ),
                rating = cleanRating,
                genres = cleanGenres,
                runtimeMin = detail.runtimeMin?.takeIf { it in 1..2000 },
                people = cleanPeople,
                seasons = cleanSeasons,
            )
        }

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
         * Builds a [TitleEntity] merging NFO fields (when present) > sidecar artwork > metadata plugin detail,
         * while defensively enforcing all field length/count caps (`P7 R1 #2`).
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
            val safe = sanitizeDetail(detail) ?: detail
            val hasNfo = nfo != null && nfo.hasAnyData()
            val pluginPoster = PluginMetaArtLocator.encode(pluginId, safe.poster)
            val pluginBackdrop = PluginMetaArtLocator.encode(pluginId, safe.backdrop)
            val resolvedGenres = when {
                hasNfo && nfo.genres.isNotEmpty() -> NfoProvider.encodeGenresJson(nfo.genres)
                safe.genres.isNotEmpty() -> NfoProvider.encodeGenresJson(safe.genres.take(PluginProtocolMapper.MAX_META_GENRES))
                else -> existing?.genres ?: "[]"
            }
            val cleanTmdb = sanitizeTmdbId(safe.ids.tmdb) ?: nfo?.tmdbId ?: existing?.tmdbId
            val cleanImdb = nfo?.imdbId ?: sanitizeImdbId(safe.ids.imdb) ?: existing?.imdbId
            val seasonCount = if (kind == TitleKind.SERIES) {
                safe.seasons.count { it.season > 0 }.takeIf { it > 0 } ?: existing?.seasonCount
            } else {
                existing?.seasonCount
            }
            return TitleEntity(
                titleKey = titleKey,
                kind = kind.name,
                tmdbId = cleanTmdb,
                imdbId = cleanImdb,
                title = nfo?.title?.takeIf { it.isNotBlank() }
                    ?: sanitizeShort(safe.title, PluginProtocolMapper.MAX_META_TITLE_LEN)
                    ?: existing?.title.orEmpty(),
                originalTitle = nfo?.originalTitle
                    ?: sanitizeShort(safe.originalTitle, PluginProtocolMapper.MAX_META_TITLE_LEN)
                    ?: existing?.originalTitle,
                year = nfo?.year ?: safe.year ?: existing?.year,
                overview = nfo?.plot?.takeIf { it.isNotBlank() }
                    ?: sanitizeOverview(safe.overview)
                    ?: existing?.overview,
                rating = nfo?.rating ?: safe.rating?.value ?: existing?.rating,
                voteCount = nfo?.voteCount ?: existing?.voteCount,
                runtimeMin = nfo?.runtimeMin ?: safe.runtimeMin ?: existing?.runtimeMin,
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
            val safePeople = (sanitizeDetail(detail) ?: detail).people.take(PluginProtocolMapper.MAX_META_PEOPLE)
            return safePeople.mapIndexedNotNull { idx, p ->
                val name = sanitizeShort(p.name, PluginProtocolMapper.MAX_META_SHORT_LEN) ?: return@mapIndexedNotNull null
                TitlePersonEntity(
                    titleKey = titleKey,
                    ord = idx,
                    name = name,
                    role = sanitizeShort(p.role, PluginProtocolMapper.MAX_META_SHORT_LEN),
                    job = sanitizeShort(p.job, PluginProtocolMapper.MAX_META_SHORT_LEN),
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
        ): List<TitleSeasonEntity> = (sanitizeDetail(detail) ?: detail).seasons
            .take(PluginProtocolMapper.MAX_META_SEASONS)
            .map { s ->
                TitleSeasonEntity(
                    titleKey = titleKey,
                    season = s.season,
                    name = sanitizeShort(s.name, PluginProtocolMapper.MAX_META_SHORT_LEN),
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
            val name = nfo?.title?.takeIf { it.isNotBlank() }
                ?: sanitizeShort(pluginEpisode?.name, PluginProtocolMapper.MAX_META_SHORT_LEN)
            val overview = nfo?.plot?.takeIf { it.isNotBlank() }
                ?: sanitizeOverview(pluginEpisode?.overview)
            val still = sidecarStillUrl ?: PluginMetaArtLocator.encode(pluginId, pluginEpisode?.still)
            val airDate = nfo?.premiered?.takeIf { it.isNotBlank() }
                ?: sanitizeShort(pluginEpisode?.airDate, PluginProtocolMapper.MAX_META_SHORT_LEN)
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
