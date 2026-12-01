package com.limelight.local.library

/**
 * Bidirectional sort fields supported by the merged library query engine.
 *
 * Every field supports both ascending and descending directions; missing/invalid sort keys
 * (null/zero year, null/invalid rating, null/zero runtime, never-watched timestamps) always sort
 * `NULLS LAST` regardless of direction, and every query terminates with a deterministic unique
 * tie-breaker (`titles.titleKey ASC` or `library_files.sourceId ASC, library_files.itemId ASC`).
 */
enum class LibrarySortField(val prefValue: String) {
    RECENT_ADDED("recent"),
    RECENT_WATCHED("watched"),
    YEAR("year"),
    RATING("rating"),
    NAME("name"),
    RUNTIME("runtime");

    fun defaultDescending(): Boolean = this != NAME

    companion object {
        fun fromPref(raw: String?): LibrarySortField =
            entries.firstOrNull { it.prefValue == raw } ?: RECENT_ADDED

        fun supportedFor(tab: LibraryTab): List<LibrarySortField> = when (tab) {
            LibraryTab.OTHER -> listOf(RECENT_ADDED, RECENT_WATCHED, YEAR, NAME, RUNTIME)
            LibraryTab.MOVIES, LibraryTab.SERIES, LibraryTab.SOURCES -> entries
        }
    }
}

/**
 * Watch-state filter for merged library works and other videos.
 *
 * Distinct from Home's "尚有未看集" (`queryHomeUnwatchedSeries` = at least one unwatched slot),
 * the three progress states form a mutually exclusive, exhaustive partition of active works:
 * - [UNWATCHED]: untouched — no watched or resumable progress (for movies: latest progress is
 *   neither watched nor resumable; for series: zero watched and zero resumable eligible slots).
 * - [IN_PROGRESS]: started but not finished (for movies: latest progress is resumable; for series:
 *   at least one eligible slot is watched or resumable, while at least one eligible slot remains
 *   unwatched).
 * - [WATCHED]: completely finished (for movies: latest progress satisfies [LibraryWatchState.isWatched];
 *   for series: every eligible slot is watched).
 * - [FAVORITE]: convenience preset matching favorited titles regardless of watch state. To combine
 *   favorites with a specific watch state (e.g. `UNWATCHED` + favorites), set [LibraryFilterSpec.favoriteOnly]
 *   to `true` alongside [watchFilter].
 */
enum class LibraryWatchFilter(val prefValue: String) {
    ALL("all"),
    UNWATCHED("unwatched"),
    IN_PROGRESS("in_progress"),
    WATCHED("watched"),
    FAVORITE("favorite");

    companion object {
        fun fromPref(raw: String?): LibraryWatchFilter =
            entries.firstOrNull { it.prefValue == raw } ?: ALL

        fun supportedFor(tab: LibraryTab): List<LibraryWatchFilter> = when (tab) {
            LibraryTab.OTHER -> listOf(ALL, UNWATCHED, IN_PROGRESS, WATCHED)
            LibraryTab.MOVIES, LibraryTab.SERIES, LibraryTab.SOURCES -> entries
        }
    }
}

/**
 * Technical file specification filters evaluated on the SAME active `library_files` row as any
 * active [LibraryFilterSpec.sourceIds] filter so multi-version works never cross-match specs across
 * different sources or copies.
 *
 * Resolution specs ([UHD_4K], [FHD_1080P]) combine with OR inside the resolution dimension and
 * combine with AND against [HDR_DV] and [STEREO_3D].
 */
enum class LibrarySpecFilter(val prefValue: String) {
    UHD_4K("4k"),
    FHD_1080P("1080p"),
    HDR_DV("hdr"),
    STEREO_3D("3d");

    companion object {
        fun fromPref(raw: String?): LibrarySpecFilter? =
            entries.firstOrNull { it.prefValue == raw }
    }
}

/**
 * Declares which filter and sort capabilities are meaningful for a given [LibraryTab].
 * Notably, [LibraryTab.OTHER] files have no merged title genres, ratings, cast/crew, or title
 * favorites, so UI callers can hide those controls while the query engine honestly returns 0 rows
 * if any unsupported positive filter is explicitly passed.
 */
data class LibraryFilterCapabilities(
    val supportsGenres: Boolean,
    val supportsMinRating: Boolean,
    val supportsPersonFilter: Boolean,
    val supportsFavorite: Boolean,
    val supportedWatchFilters: List<LibraryWatchFilter>,
    val supportedSortFields: List<LibrarySortField>,
) {
    companion object {
        fun forTab(tab: LibraryTab): LibraryFilterCapabilities = when (tab) {
            LibraryTab.OTHER -> LibraryFilterCapabilities(
                supportsGenres = false,
                supportsMinRating = false,
                supportsPersonFilter = false,
                supportsFavorite = false,
                supportedWatchFilters = LibraryWatchFilter.supportedFor(LibraryTab.OTHER),
                supportedSortFields = LibrarySortField.supportedFor(LibraryTab.OTHER),
            )

            LibraryTab.MOVIES, LibraryTab.SERIES, LibraryTab.SOURCES -> LibraryFilterCapabilities(
                supportsGenres = true,
                supportsMinRating = true,
                supportsPersonFilter = true,
                supportsFavorite = true,
                supportedWatchFilters = LibraryWatchFilter.supportedFor(tab),
                supportedSortFields = LibrarySortField.supportedFor(tab),
            )
        }
    }
}

/**
 * Immutable multi-dimensional filter, search, and bidirectional sort specification shared by
 * paginated list loading, reactive count observation, out-of-window membership verification,
 * dynamic facets, and stateless quick search.
 */
data class LibraryFilterSpec(
    val query: String = "",
    val sourceIds: Set<String> = emptySet(),
    val genres: Set<String> = emptySet(),
    val watchFilter: LibraryWatchFilter = LibraryWatchFilter.ALL,
    val favoriteOnly: Boolean = false,
    val yearMin: Int? = null,
    val yearMax: Int? = null,
    val minRating: Float? = null,
    val specs: Set<LibrarySpecFilter> = emptySet(),
    val personName: String? = null,
    val sortField: LibrarySortField = LibrarySortField.RECENT_ADDED,
    val sortDescending: Boolean = sortField.defaultDescending(),
) {
    val normalizedQuery: String
        get() = query.trim()

    val normalizedPersonName: String?
        get() = personName?.trim()?.takeIf { it.isNotEmpty() }

    val normalizedSourceIds: Set<String>
        get() = if (sourceIds.isEmpty()) emptySet() else sourceIds.mapNotNullTo(LinkedHashSet(sourceIds.size)) {
            it.trim().takeIf(String::isNotEmpty)
        }

    val normalizedGenres: Set<String>
        get() = if (genres.isEmpty()) emptySet() else genres.mapNotNullTo(LinkedHashSet(genres.size)) {
            it.trim().takeIf(String::isNotEmpty)
        }

    /** True when either [favoriteOnly] is set or [watchFilter] is [LibraryWatchFilter.FAVORITE]. */
    val effectiveFavoriteOnly: Boolean
        get() = favoriteOnly || watchFilter == LibraryWatchFilter.FAVORITE

    /** Watch-progress dimension separated from [effectiveFavoriteOnly] so both can compose via AND. */
    val effectiveWatchState: LibraryWatchFilter
        get() = if (watchFilter == LibraryWatchFilter.FAVORITE) LibraryWatchFilter.ALL else watchFilter

    val activeFilterCount: Int
        get() =
            (if (normalizedSourceIds.isNotEmpty()) 1 else 0) +
                (if (normalizedGenres.isNotEmpty()) 1 else 0) +
                (if (effectiveWatchState != LibraryWatchFilter.ALL) 1 else 0) +
                (if (effectiveFavoriteOnly) 1 else 0) +
                (if (yearMin != null || yearMax != null) 1 else 0) +
                (if (minRating != null) 1 else 0) +
                (if (specs.isNotEmpty()) 1 else 0) +
                (if (normalizedPersonName != null) 1 else 0)

    val isDefault: Boolean
        get() = activeFilterCount == 0 && normalizedQuery.isEmpty()

    /** True if any title-only positive filter is set that cannot match [LibraryTab.OTHER] files. */
    val hasUnsupportedOtherFilters: Boolean
        get() = normalizedGenres.isNotEmpty() ||
            minRating != null ||
            normalizedPersonName != null ||
            effectiveFavoriteOnly

    /** Returns a copy with all whitespace-padded inputs normalized for stable caching/equality. */
    fun normalized(): LibraryFilterSpec = copy(
        query = normalizedQuery,
        sourceIds = normalizedSourceIds,
        genres = normalizedGenres,
        personName = normalizedPersonName,
    )
}

/** Dynamic decade/era bucket with real active item counts returned by facet queries. */
data class LibraryYearBucket(
    val id: String,
    val label: String,
    val yearMin: Int?,
    val yearMax: Int?,
    val itemCount: Int,
)

/** Stateless full-library quick search response shared by Global Search and `:9978` Phone Remote. */
data class LibraryQuickSearchResult(
    val query: String,
    val movies: List<LibraryTitleCardRow>,
    val totalMovies: Int,
    val series: List<LibraryTitleCardRow>,
    val totalSeries: Int,
    val otherVideos: List<LibraryFileEntity>,
    val totalOtherVideos: Int,
) {
    val totalCount: Int
        get() = totalMovies + totalSeries + totalOtherVideos

    val isEmpty: Boolean
        get() = movies.isEmpty() && series.isEmpty() && otherVideos.isEmpty()
}
