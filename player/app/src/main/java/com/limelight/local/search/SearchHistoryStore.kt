package com.limelight.local.search

import com.limelight.local.media.FilterReconciliation
import com.limelight.local.media.FilterSelection
import com.limelight.local.media.FiltersSpec
import com.limelight.local.media.SourceBrowseSpec
import com.limelight.local.media.SourceFilterContract
import com.limelight.local.privacy.SourcePrivacy
import com.limelight.local.stream.PrefsStore
import com.limelight.local.stream.StreamSettingsMapper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * One persisted structured filter/sort/search preset scoped to `(sourceId, scope)`.
 * Stored under an independent Prefs key (`structured_filter_presets_v1`) so legacy
 * plain-text search history (`recent_queries_v1`) remains 100% untouched (P2-3).
 */
data class StructuredFilterPreset(
    val id: String,
    val sourceId: String,
    val scope: String,
    val label: String? = null,
    val query: String = "",
    val sort: String? = null,
    val sortDescending: Boolean? = null,
    val selections: Map<String, FilterSelection> = emptyMap(),
    val pinned: Boolean = false,
    val updatedAtMs: Long = 0L,
)

/** Result of restoring a [StructuredFilterPreset] against a scope's live [FiltersSpec]. */
data class RestoredFilterPreset(
    val preset: StructuredFilterPreset,
    val effectiveSpec: SourceBrowseSpec,
    val reconciliation: FilterReconciliation,
) {
    val hasExpiredCriteria: Boolean get() = reconciliation.hasDroppedOrExpired
}

/**
 * Local-only search history store (`ux-spec.md` §3.8, §3.9.5; `docs/specs/08-search.md`).
 *
 * Security & privacy guarantees:
 * - Persisted in a dedicated private [PrefsStore] (`depth3d_search_history`), excluded from
 *   Android cloud backup & device transfer by `res/xml/backup_rules.xml` & `backup_rules_s.xml`.
 * - Never writes raw query strings to logs or crash traces.
 * - Capped at [maxEntries] (default 20), normalized, deduplicated case-insensitively moving the
 *   most recent occurrence to the front.
 * - Respects 「设置 › 隐私 › 记住搜索记录」 (`StreamSettingsMapper.KEY_REMEMBER_SEARCH_HISTORY`,
 *   default `true`): turning it off immediately wipes stored history and blocks new writes.
 */
class SearchHistoryStore(
    private val historyStore: PrefsStore,
    private val settingsStore: PrefsStore,
    private val maxEntries: Int = SearchConfig.MAX_HISTORY_ENTRIES,
    private val maxPresetsPerScope: Int = MAX_FILTER_PRESETS_PER_SCOPE,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val isSourceExcluded: (String) -> Boolean = { sid ->
        SourcePrivacy.isInitialized && SourcePrivacy.state.value.isExcluded(sid)
    },
) {
    private val lock = Any()

    private val _rememberEnabled = MutableStateFlow(readRememberFlag())
    val rememberEnabled: StateFlow<Boolean> = _rememberEnabled.asStateFlow()

    private val _entries = MutableStateFlow(if (_rememberEnabled.value) readEntries() else emptyList())
    val entries: StateFlow<List<String>> = _entries.asStateFlow()

    private val _filterPresets = MutableStateFlow(if (_rememberEnabled.value) readFilterPresets() else emptyList())
    val filterPresets: StateFlow<List<StructuredFilterPreset>> = _filterPresets.asStateFlow()

    private val _wipes = MutableStateFlow(0)
    /** Incremented when 忘记密码 wipes history outside the wall, invalidating any pending undo snapshot. */
    val wipes: StateFlow<Int> = _wipes.asStateFlow()

    fun isRememberEnabled(): Boolean = synchronized(lock) {
        val enabled = readRememberFlag()
        if (_rememberEnabled.value != enabled) {
            _rememberEnabled.value = enabled
        }
        enabled
    }

    /**
     * Records a submitted search query when 「记住搜索记录」 is enabled.
     * Deduplicates case-insensitively (moving to front) and trims to [maxEntries].
     */
    fun record(rawQuery: String): List<String> = synchronized(lock) {
        val enabled = readRememberFlag()
        _rememberEnabled.value = enabled
        if (!enabled) {
            if (_entries.value.isNotEmpty()) {
                writeEntries(emptyList())
                _entries.value = emptyList()
            }
            return emptyList()
        }
        val normalized = SearchQueryNormalizer.normalize(rawQuery)
        if (normalized.isEmpty()) return _entries.value

        val updated = ArrayList<String>(maxEntries)
        updated += normalized
        for (existing in _entries.value) {
            if (updated.size >= maxEntries) break
            if (!existing.equals(normalized, ignoreCase = true)) {
                updated += existing
            }
        }
        writeEntries(updated)
        _entries.value = updated
        updated
    }

    /** Removes a single query entry (case-insensitive normalized match). */
    fun remove(rawQuery: String): List<String> = synchronized(lock) {
        val normalized = SearchQueryNormalizer.normalize(rawQuery)
        if (normalized.isEmpty()) return _entries.value
        val updated = _entries.value.filterNot { it.equals(normalized, ignoreCase = true) }
        if (updated.size != _entries.value.size) {
            writeEntries(updated)
            _entries.value = updated
        }
        updated
    }

    /** Clears all stored history and returns a snapshot suitable for immediate undo (`restore`). */
    fun clearWithUndoSnapshot(): List<String> = synchronized(lock) {
        val snapshot = _entries.value
        writeEntries(emptyList())
        _entries.value = emptyList()
        snapshot
    }

    /** Restores a previously captured undo snapshot when 「记住搜索记录」 is still enabled. */
    fun restore(snapshot: List<String>): List<String> = restore(snapshot, _wipes.value)

    /**
     * Restores a previously captured undo snapshot only if no external wipe (忘记密码) happened
     * since [wipesAtClear] and 「记住搜索记录」 is still enabled.
     */
    fun restore(snapshot: List<String>, wipesAtClear: Int): List<String> = synchronized(lock) {
        if (_wipes.value != wipesAtClear) return emptyList()
        if (!readRememberFlag()) {
            _rememberEnabled.value = false
            return emptyList()
        }
        val cleaned = sanitizeList(snapshot)
        writeEntries(cleaned)
        _entries.value = cleaned
        cleaned
    }

    /** Called after 忘记密码 wipes both history and structured presets from prefs. */
    fun onWipedElsewhere() = synchronized(lock) {
        _wipes.value = _wipes.value + 1
        _entries.value = emptyList()
        _filterPresets.value = emptyList()
    }

    /**
     * Updates 「记住搜索记录」 in settings. Turning it off immediately wipes stored history
     * and prevents further writes (`ux-spec.md` §3.8, §3.9.5).
     */
    fun setRememberEnabled(enabled: Boolean) = synchronized(lock) {
        StreamSettingsMapper.setRememberSearchHistory(settingsStore, enabled)
        _rememberEnabled.value = enabled
        if (!enabled) {
            writeEntries(emptyList())
            writeFilterPresets(emptyList())
            _entries.value = emptyList()
            _filterPresets.value = emptyList()
        }
    }

    /** Reloads flag, plain-text entries, and structured presets from backing stores. */
    fun reload() = synchronized(lock) {
        val enabled = readRememberFlag()
        _rememberEnabled.value = enabled
        if (!enabled) {
            writeEntries(emptyList())
            writeFilterPresets(emptyList())
            _entries.value = emptyList()
            _filterPresets.value = emptyList()
        } else {
            _entries.value = readEntries()
            _filterPresets.value = readFilterPresets()
        }
    }

    /** Returns persisted structured presets across all currently visible sources. */
    fun visibleFilterPresets(): List<StructuredFilterPreset> = synchronized(lock) {
        _filterPresets.value.filterNot { isSourceExcluded(it.sourceId) }
    }

    /** Returns persisted structured presets for `(sourceId, scope)`, pinned first then newest first. */
    fun filterPresetsFor(sourceId: String, scope: String): List<StructuredFilterPreset> = synchronized(lock) {
        val cleanSource = sourceId.trim()
        val cleanScope = scope.trim()
        if (cleanSource.isEmpty() || isSourceExcluded(cleanSource)) return emptyList()
        sortScopePresets(
            _filterPresets.value.filter { it.sourceId == cleanSource && it.scope == cleanScope },
        )
    }

    /**
     * Records a structured filter/sort/query preset for `(sourceId, scope)` when
     * 「记住搜索记录」 is enabled and the source is currently visible. Automatically strips
     * credentials/tokens/cookies/URLs, deduplicates normalized criteria (preserving `pinned`
     * state), and caps each `(sourceId, scope)` bucket at [maxPresetsPerScope] (default 10).
     */
    fun recordFilterPreset(
        sourceId: String,
        scope: String,
        query: String = "",
        sort: String? = null,
        sortDescending: Boolean? = null,
        selections: Map<String, FilterSelection> = emptyMap(),
        label: String? = null,
        pinned: Boolean = false,
    ): List<StructuredFilterPreset> = synchronized(lock) {
        val enabled = readRememberFlag()
        _rememberEnabled.value = enabled
        if (!enabled) {
            if (_filterPresets.value.isNotEmpty()) {
                writeFilterPresets(emptyList())
                _filterPresets.value = emptyList()
            }
            return emptyList()
        }
        if (isSourceExcluded(sourceId.trim())) {
            return emptyList()
        }

        val sanitized = sanitizePresetInput(
            sourceId = sourceId,
            scope = scope,
            query = query,
            sort = sort,
            sortDescending = sortDescending,
            selections = selections,
            label = label,
            pinned = pinned,
            updatedAtMs = clockMs(),
        ) ?: return filterPresetsFor(sourceId, scope)

        val current = _filterPresets.value
        val existingMatch = current.firstOrNull { it.id == sanitized.id }
        val merged = sanitized.copy(
            pinned = existingMatch?.pinned == true || sanitized.pinned,
            label = sanitized.label ?: existingMatch?.label,
        )

        val others = current.filterNot { it.sourceId == merged.sourceId && it.scope == merged.scope }
        val sameScope = current
            .filter { it.sourceId == merged.sourceId && it.scope == merged.scope && it.id != merged.id }
            .let { list -> trimScopePresets(listOf(merged) + list) }

        val updatedAll = trimTotalPresets(sameScope + others)
        writeFilterPresets(updatedAll)
        _filterPresets.value = updatedAll
        sameScope
    }

    /** Pins or unpins one preset in `(sourceId, scope)` and returns the updated bucket order. */
    fun setFilterPresetPinned(
        sourceId: String,
        scope: String,
        presetId: String,
        pinned: Boolean,
    ): List<StructuredFilterPreset> = synchronized(lock) {
        val cleanSource = sourceId.trim()
        val cleanScope = scope.trim()
        val current = _filterPresets.value
        var changed = false
        val mapped = current.map { p ->
            if (p.sourceId == cleanSource && p.scope == cleanScope && p.id == presetId && p.pinned != pinned) {
                changed = true
                p.copy(pinned = pinned, updatedAtMs = clockMs())
            } else {
                p
            }
        }
        if (changed) {
            val others = mapped.filterNot { it.sourceId == cleanSource && it.scope == cleanScope }
            val sameScope = trimScopePresets(mapped.filter { it.sourceId == cleanSource && it.scope == cleanScope })
            val updatedAll = trimTotalPresets(sameScope + others)
            writeFilterPresets(updatedAll)
            _filterPresets.value = updatedAll
            return sameScope
        }
        return filterPresetsFor(cleanSource, cleanScope)
    }

    /** Removes a single structured filter preset by [presetId] inside `(sourceId, scope)`. */
    fun removeFilterPreset(
        sourceId: String,
        scope: String,
        presetId: String,
    ): List<StructuredFilterPreset> = synchronized(lock) {
        val cleanSource = sourceId.trim()
        val cleanScope = scope.trim()
        val updated = _filterPresets.value.filterNot {
            it.sourceId == cleanSource && it.scope == cleanScope && it.id == presetId
        }
        if (updated.size != _filterPresets.value.size) {
            writeFilterPresets(updated)
            _filterPresets.value = updated
        }
        filterPresetsFor(cleanSource, cleanScope)
    }

    /**
     * Clears stored structured presets. Passing `sourceId = null` clears all structured presets;
     * passing `sourceId` with `scope = null` clears all scopes for that source; passing both
     * clears only that `(sourceId, scope)` bucket.
     */
    fun clearFilterPresets(sourceId: String? = null, scope: String? = null) = synchronized(lock) {
        val updated = when {
            sourceId == null -> emptyList()
            scope == null -> {
                val cleanSource = sourceId.trim()
                _filterPresets.value.filterNot { it.sourceId == cleanSource }
            }
            else -> {
                val cleanSource = sourceId.trim()
                val cleanScope = scope.trim()
                _filterPresets.value.filterNot { it.sourceId == cleanSource && it.scope == cleanScope }
            }
        }
        if (updated.size != _filterPresets.value.size) {
            writeFilterPresets(updated)
            _filterPresets.value = updated
        }
    }

    /**
     * Reconciles [preset] against the target scope's live [filtersSpec] so expired sort
     * keys, removed filter groups, or stale option values are explicitly reported instead of
     * silently sent or guessed (P2-3).
     */
    fun restoreFilterPreset(
        preset: StructuredFilterPreset,
        filtersSpec: FiltersSpec?,
    ): RestoredFilterPreset {
        val reconciliation = SourceFilterContract.reconcile(
            spec = filtersSpec,
            rawSort = preset.sort,
            rawSelections = preset.selections,
        )
        val effectiveQuery = if (filtersSpec == null || filtersSpec.supportsBrowseQuery) preset.query else ""
        val effectiveSpec = SourceBrowseSpec(
            sourceId = preset.sourceId,
            categoryId = preset.scope,
            query = effectiveQuery,
            sort = reconciliation.effectiveSort,
            sortDescending = if (reconciliation.effectiveSort != null) preset.sortDescending else null,
            selections = reconciliation.effectiveSelections,
        ).normalized()
        return RestoredFilterPreset(
            preset = preset,
            effectiveSpec = effectiveSpec,
            reconciliation = reconciliation,
        )
    }

    private fun readRememberFlag(): Boolean =
        settingsStore.getBoolean(StreamSettingsMapper.KEY_REMEMBER_SEARCH_HISTORY, true)

    private fun readEntries(): List<String> {
        val raw = historyStore.getString(KEY_HISTORY_JSON, null) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        val parsed = runCatching {
            json.decodeFromString(listSerializer, raw)
        }.getOrDefault(emptyList())
        return sanitizeList(parsed)
    }

    private fun writeEntries(list: List<String>) {
        if (list.isEmpty()) {
            historyStore.remove(KEY_HISTORY_JSON)
        } else {
            historyStore.putString(KEY_HISTORY_JSON, json.encodeToString(listSerializer, list))
        }
    }

    private fun sanitizeList(raw: List<String>): List<String> {
        val out = ArrayList<String>(minOf(raw.size, maxEntries))
        val seenLower = HashSet<String>()
        for (entry in raw) {
            if (out.size >= maxEntries) break
            val norm = SearchQueryNormalizer.normalize(entry)
            if (norm.isNotEmpty() && seenLower.add(norm.lowercase())) {
                out += norm
            }
        }
        return out
    }

    private fun readFilterPresets(): List<StructuredFilterPreset> {
        val raw = historyStore.getString(KEY_FILTER_PRESETS_JSON, null) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        val parsed = runCatching {
            json.parseToJsonElement(raw) as? JsonArray
        }.getOrNull() ?: return emptyList()

        val byScope = LinkedHashMap<Pair<String, String>, MutableList<StructuredFilterPreset>>()
        for (el in parsed) {
            val obj = el as? JsonObject ?: continue
            val preset = decodePresetOrNull(obj) ?: continue
            val bucket = byScope.getOrPut(preset.sourceId to preset.scope) { ArrayList() }
            if (bucket.none { it.id == preset.id }) {
                bucket += preset
            }
        }
        val flat = ArrayList<StructuredFilterPreset>()
        for (bucket in byScope.values) {
            flat.addAll(trimScopePresets(bucket))
        }
        return trimTotalPresets(flat)
    }

    private fun writeFilterPresets(list: List<StructuredFilterPreset>) {
        if (list.isEmpty()) {
            historyStore.remove(KEY_FILTER_PRESETS_JSON)
            return
        }
        val arr = JsonArray(list.map(::encodePreset))
        historyStore.putString(KEY_FILTER_PRESETS_JSON, json.encodeToString(JsonArray.serializer(), arr))
    }

    private fun encodePreset(preset: StructuredFilterPreset): JsonObject = buildJsonObject {
        put("id", preset.id)
        put("sourceId", preset.sourceId)
        put("scope", preset.scope)
        if (!preset.label.isNullOrBlank()) put("label", preset.label)
        if (preset.query.isNotEmpty()) put("query", preset.query)
        if (preset.sort != null) put("sort", preset.sort)
        if (preset.sortDescending != null) put("sortDescending", preset.sortDescending)
        if (preset.selections.isNotEmpty()) {
            put(
                "selections",
                buildJsonObject {
                    for ((k, sel) in preset.selections) {
                        when (sel) {
                            is FilterSelection.Single -> put(k, JsonPrimitive(sel.value))
                            is FilterSelection.Multi -> put(k, JsonArray(sel.values.map(::JsonPrimitive)))
                        }
                    }
                },
            )
        }
        put("pinned", preset.pinned)
        put("updatedAtMs", preset.updatedAtMs)
    }

    private fun decodePresetOrNull(obj: JsonObject): StructuredFilterPreset? {
        val sourceId = obj.optString("sourceId") ?: return null
        val scope = obj.optString("scope") ?: ""
        val label = obj.optString("label")
        val query = obj.optString("query") ?: ""
        val sort = obj.optString("sort")
        val sortDesc = obj.optBoolean("sortDescending")
        val pinned = obj.optBoolean("pinned") ?: false
        val updatedAtMs = obj.optLong("updatedAtMs") ?: 0L
        val rawSelections = LinkedHashMap<String, FilterSelection>()
        val selObj = obj["selections"] as? JsonObject
        if (selObj != null) {
            for ((k, el) in selObj) {
                when (el) {
                    is JsonPrimitive -> if (el.isString && el.content.isNotEmpty()) {
                        rawSelections[k] = FilterSelection.Single(el.content)
                    }
                    is JsonArray -> {
                        val vals = el.mapNotNull { item ->
                            (item as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.content
                        }
                        if (vals.isNotEmpty()) rawSelections[k] = FilterSelection.Multi(vals)
                    }
                    else -> Unit
                }
            }
        }
        return sanitizePresetInput(
            sourceId = sourceId,
            scope = scope,
            query = query,
            sort = sort,
            sortDescending = sortDesc,
            selections = rawSelections,
            label = label,
            pinned = pinned,
            updatedAtMs = updatedAtMs,
        )
    }

    private fun sanitizePresetInput(
        sourceId: String,
        scope: String,
        query: String,
        sort: String?,
        sortDescending: Boolean?,
        selections: Map<String, FilterSelection>,
        label: String?,
        pinned: Boolean,
        updatedAtMs: Long,
    ): StructuredFilterPreset? {
        val cleanSource = sourceId.trim()
        if (cleanSource.isEmpty() || containsSensitiveSecretOrUrl(cleanSource)) return null
        val cleanScope = scope.trim().takeUnless { containsSensitiveSecretOrUrl(it) } ?: ""
        val cleanQuery = SearchQueryNormalizer.normalize(query).takeUnless { containsSensitiveSecretOrUrl(it) } ?: ""
        val cleanSort = sort?.trim()?.takeIf { it.isNotEmpty() && !containsSensitiveSecretOrUrl(it) }
        val cleanLabel = label?.trim()?.takeIf { it.isNotEmpty() && !containsSensitiveSecretOrUrl(it) }?.take(MAX_PRESET_LABEL_LEN)

        val cleanSelections = LinkedHashMap<String, FilterSelection>()
        for ((rawKey, sel) in selections) {
            val key = rawKey.trim()
            if (key.isEmpty() || isSensitiveFilterKey(key)) continue
            when (sel) {
                is FilterSelection.Single -> {
                    val v = sel.value.trim()
                    if (v.isNotEmpty() && !containsSensitiveSecretOrUrl(v)) {
                        cleanSelections[key] = FilterSelection.Single(v)
                    }
                }
                is FilterSelection.Multi -> {
                    val vals = sel.values
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && !containsSensitiveSecretOrUrl(it) }
                        .distinct()
                    if (vals.isNotEmpty()) {
                        cleanSelections[key] = FilterSelection.Multi(vals)
                    }
                }
            }
        }

        if (cleanQuery.isEmpty() && cleanSort == null && cleanSelections.isEmpty()) {
            return null
        }

        val id = canonicalPresetId(
            sourceId = cleanSource,
            scope = cleanScope,
            queryLower = cleanQuery.lowercase(Locale.ROOT),
            sort = cleanSort,
            sortDescending = if (cleanSort != null) sortDescending else null,
            selections = cleanSelections,
        )
        return StructuredFilterPreset(
            id = id,
            sourceId = cleanSource,
            scope = cleanScope,
            label = cleanLabel,
            query = cleanQuery,
            sort = cleanSort,
            sortDescending = if (cleanSort != null) sortDescending else null,
            selections = cleanSelections,
            pinned = pinned,
            updatedAtMs = updatedAtMs,
        )
    }

    private fun sortScopePresets(list: List<StructuredFilterPreset>): List<StructuredFilterPreset> =
        list.sortedWith(
            compareByDescending<StructuredFilterPreset> { it.pinned }
                .thenByDescending { it.updatedAtMs }
                .thenBy { it.id },
        )

    private fun trimScopePresets(list: List<StructuredFilterPreset>): List<StructuredFilterPreset> {
        val sorted = sortScopePresets(list)
        return if (sorted.size <= maxPresetsPerScope) sorted else sorted.take(maxPresetsPerScope)
    }

    private fun trimTotalPresets(list: List<StructuredFilterPreset>): List<StructuredFilterPreset> {
        if (list.size <= MAX_TOTAL_FILTER_PRESETS) return list
        return list.sortedWith(
            compareByDescending<StructuredFilterPreset> { it.pinned }
                .thenByDescending { it.updatedAtMs },
        ).take(MAX_TOTAL_FILTER_PRESETS)
    }

    private fun JsonObject.optString(key: String): String? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    private fun JsonObject.optBoolean(key: String): Boolean? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.booleanOrNull
    }

    private fun JsonObject.optLong(key: String): Long? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.longOrNull
    }

    companion object {
        const val PREFS_NAME = "depth3d_search_history"
        const val KEY_HISTORY_JSON = "recent_queries_v1"
        const val KEY_FILTER_PRESETS_JSON = "structured_filter_presets_v1"
        const val MAX_FILTER_PRESETS_PER_SCOPE = 10
        const val MAX_TOTAL_FILTER_PRESETS = 200
        private const val MAX_PRESET_LABEL_LEN = 96

        private val json = Json { ignoreUnknownKeys = true }
        private val listSerializer = ListSerializer(String.serializer())

        private val SENSITIVE_KEY_TOKENS = listOf(
            "token",
            "cookie",
            "auth",
            "password",
            "passwd",
            "secret",
            "apikey",
            "api_key",
            "session",
            "jwt",
            "bearer",
            "credential",
            "header",
            "cf_clearance",
            "sessdata",
            "csrf",
        )

        private val URL_OR_SECRET_REGEX = Regex(
            """(?i)(?:https?://|data:|file://|content://|\bbearer\s+\S|\bcookie\s*[:=]|\bauthorization\s*[:=]|\bset-cookie\s*[:=]|\bcf_clearance\s*=|\bsessdata\s*=)""",
        )

        internal fun isSensitiveFilterKey(key: String): Boolean {
            val lower = key.lowercase(Locale.ROOT)
            return SENSITIVE_KEY_TOKENS.any { lower.contains(it) }
        }

        internal fun containsSensitiveSecretOrUrl(value: String): Boolean =
            URL_OR_SECRET_REGEX.containsMatchIn(value)

        internal fun canonicalPresetId(
            sourceId: String,
            scope: String,
            queryLower: String,
            sort: String?,
            sortDescending: Boolean?,
            selections: Map<String, FilterSelection>,
        ): String {
            val selPart = selections.entries.sortedBy { it.key }.joinToString("&") { (k, v) ->
                when (v) {
                    is FilterSelection.Single -> "$k=s:${v.value}"
                    is FilterSelection.Multi -> "$k=m:${v.values.sorted().joinToString(",")}"
                }
            }
            return "$sourceId|$scope|q=$queryLower|sort=${sort.orEmpty()}|desc=$sortDescending|f=$selPart"
        }
    }
}
