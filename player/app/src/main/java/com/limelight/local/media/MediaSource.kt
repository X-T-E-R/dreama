package com.limelight.local.media

/**
 * What a source has to answer, and all the wall ever asks it. The QuickJS
 * plugin host will implement this same interface around a script's home(),
 * browse(), detail() and playback(), so it stays to plain data in and out,
 * every call suspends, and a call may be slow or fail.
 *
 * Failures: [SourceUnavailableException] when the source cannot be reached,
 * [SourceNeedsSetupException] when the user has to act first, and
 * [ItemNotFoundException] for an id that no longer exists.
 */
interface MediaSource {
    val source: Source

    /** The rows this source puts on the home wall, best first. */
    suspend fun home(): List<Shelf>

    /**
     * The items of a category, or of a folder item (a folder's id is also a
     * category id). [ROOT] is the source's top level, which the library shows
     * when the source is picked. Pages start at 0.
     */
    suspend fun browse(categoryId: String, page: Int = 0): Page<Item>

    suspend fun detail(itemId: String): Item

    /** Where to stream [itemId] from. Only video like kinds can be played. */
    suspend fun playback(itemId: String): PlaybackInfo

    companion object {
        const val ROOT = ""
    }
}

/**
 * Optional capability for a [MediaSource] that supports structured browse queries
 * (sorting, typed filtering, in-category query, and/or opaque cursor pagination).
 *
 * Callers MUST inspect [supportsFilters] / [supportsSearch] (or resolve via
 * [SourceCapabilityResolver]) rather than assuming every implementer supports
 * filters — e.g. `PluginMediaSource` implements this interface for all plugins
 * while gating `filters` on `PluginCapability.FILTERS` in its manifest.
 */
interface QueryableMediaSource : MediaSource {
    /** True ONLY when this source instance genuinely supports [filtersForCategory]. */
    val supportsFilters: Boolean

    /** True when this source supports `search(...)`. */
    val supportsSearch: Boolean

    /** True when pagination uses opaque cursor strings rather than 0-based page indices. */
    val usesOpaqueCursor: Boolean

    /**
     * Fetches the [FiltersSpec] for [categoryId]. Callers should check [supportsFilters]
     * first; implementations may throw [SourceUnsupportedException] when unsupported.
     */
    suspend fun filtersForCategory(categoryId: String): FiltersSpec

    /**
     * Fetches one page of [spec]. When [usesOpaqueCursor] is true, [cursor] is the opaque
     * token from the previous page (or `null` for page 1); otherwise [cursor] is `null`
     * for page 0 or the stringified 0-based page index.
     */
    suspend fun browseScoped(
        spec: SourceBrowseSpec,
        cursor: String? = null,
        filtersSpec: FiltersSpec? = null,
    ): Page<Item>
}

/**
 * A network source that can say quickly whether it is reachable, so the wall fails fast on an
 * offline share instead of letting the player wait out a long network timeout.
 * Throws [SourceUnavailableException] (or a setup/auth exception) when it is not.
 */
interface ReachabilityProbe {
    suspend fun probeReachable(timeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS)

    companion object {
        const val DEFAULT_PROBE_TIMEOUT_MS = 4_000L
    }
}
