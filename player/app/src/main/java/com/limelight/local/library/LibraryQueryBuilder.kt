package com.limelight.local.library

import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import com.limelight.local.privacy.PRIVACY_EXCLUDED_SOURCES_SQL

/**
 * Parameterized SQLite query builder backing the merged library multi-dimensional filter, sort,
 * count, out-of-window membership verification, dynamic facet, and stateless quick-search APIs.
 *
 * Security & compatibility guarantees:
 * - Every user/filter value is bound via `?` placeholders; SQL text only interpolates fixed enum
 *   column names, sort directions, and compile-time predicate templates.
 * - Every `LIKE` branch escapes `\`, `%`, `_` with `ESCAPE '\'`.
 * - Enforces a conservative SQLite bind-parameter budget ([MAX_SQLITE_BIND_ARGS] = 900) across the
 *   entire statement (never exceeding SQLite's historical 999 limit on minSdk 23+ devices) and
 *   exposes [computeCandidateChunkSize] for dynamic chunking of membership queries.
 * - Co-locates `sourceIds` and file technical specs (`4K`/`1080p`/`HDR`/`3D`) inside a SINGLE
 *   active `library_files` `EXISTS` predicate so multi-version works never cross-match specs
 *   across distinct files or sources.
 */
object LibraryQueryBuilder {

    /** Conservative total bind-argument ceiling across an entire SQLite statement (< 999). */
    const val MAX_SQLITE_BIND_ARGS = 900

    private const val SQL_VALID_RATING =
        "(t.rating IS NOT NULL AND t.rating > 0 " +
            "AND (t.voteCount IS NULL OR t.voteCount >= ${LibraryRating.MIN_VOTE_COUNT}) " +
            "AND NOT (LOWER(t.provider) = 'tmdb' AND t.voteCount IS NULL))"

    private const val SQL_WP_IS_WATCHED =
        "(wp.durationMs > 0 AND wp.positionMs > 0 AND (" +
            "wp.positionMs >= wp.durationMs OR (" +
            "wp.positionMs >= 30000 AND (wp.durationMs - wp.positionMs) < MAX(60000, wp.durationMs / 20)" +
            ")))"

    private const val SQL_WP_IS_RESUMABLE =
        "(wp.durationMs > 0 AND wp.positionMs >= 30000 " +
            "AND (wp.durationMs - wp.positionMs) >= MAX(60000, wp.durationMs / 20))"

    private const val SQL_WP_STATE_CODE =
        "CASE WHEN $SQL_WP_IS_WATCHED THEN 2 WHEN $SQL_WP_IS_RESUMABLE THEN 1 ELSE 0 END"

    private const val SQL_VISIBLE_LAST_ADDED_AT =
        "CASE WHEN EXISTS (SELECT 1 FROM library_files ef " +
            "WHERE ef.titleKey = t.titleKey AND ef.missingSince IS NULL " +
            "AND ef.sourceId IN $PRIVACY_EXCLUDED_SOURCES_SQL) " +
            "THEN COALESCE((SELECT MAX(vf.firstSeenAt) FROM library_files vf " +
            "WHERE vf.titleKey = t.titleKey AND vf.missingSince IS NULL " +
            "AND vf.sourceId NOT IN $PRIVACY_EXCLUDED_SOURCES_SQL), 0) " +
            "ELSE t.lastAddedAt END"

    private val STEREO_3D_FAMILIES: List<Pair<String, List<String>>> = listOf(
        "3d" to listOf("3d", "3dsbs", "sbs3d", "3dou", "ou3d"),
        "sbs" to listOf("sbs", "hsbs", "fsbs", "halfsbs", "fullsbs"),
        "ou" to listOf("ou", "hou", "fou", "halfou", "fullou"),
        "tab" to listOf("tab", "htab", "ftab", "halftab", "fulltab"),
        "vr180" to listOf("vr180"),
        "vr360" to listOf("vr360"),
        "mvc" to listOf("mvc"),
        "htb" to listOf("htb"),
        "ftb" to listOf("ftb"),
    )

    /** Escapes SQLite `LIKE` wildcards (`\`, `%`, `_`) for use with `ESCAPE '\'`. */
    fun escapeLike(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '\\', '%', '_' -> {
                    append('\\')
                    append(ch)
                }

                else -> append(ch)
            }
        }
    }

    /**
     * Computes the maximum number of candidate keys that can be safely bound into one SQLite
     * membership query given [fixedBindingCount] already consumed by the filter predicates.
     */
    fun computeCandidateChunkSize(fixedBindingCount: Int, bindingsPerKey: Int = 1): Int {
        require(fixedBindingCount >= 0) { "fixedBindingCount must be non-negative: $fixedBindingCount" }
        require(bindingsPerKey > 0) { "bindingsPerKey must be positive: $bindingsPerKey" }
        val remaining = MAX_SQLITE_BIND_ARGS - fixedBindingCount
        require(remaining >= bindingsPerKey) {
            "Filter specification consumes $fixedBindingCount SQLite bind parameters, leaving no room " +
                "for candidate keys (budget=$MAX_SQLITE_BIND_ARGS, bindingsPerKey=$bindingsPerKey)"
        }
        return remaining / bindingsPerKey
    }

    /** Counts fixed bind parameters consumed by a title membership query for [kind] + [spec]. */
    fun countFixedBindingsForTitles(kind: TitleKind, spec: LibraryFilterSpec): Int =
        compileTitleBase(kind = kind, spec = spec, includeWatchForSort = false).args.size

    /** Counts fixed bind parameters consumed by an Other Videos membership query for [spec]. */
    fun countFixedBindingsForOther(spec: LibraryFilterSpec): Int =
        compileOtherBase(spec = spec, includeWatchForSort = false).args.size

    fun buildFilteredTitlesPageQuery(
        kind: TitleKind,
        spec: LibraryFilterSpec,
        limit: Int,
        offset: Int,
    ): SupportSQLiteQuery {
        require(limit >= 0) { "limit must be non-negative: $limit" }
        require(offset >= 0) { "offset must be non-negative: $offset" }
        val base = compileTitleBase(kind = kind, spec = spec, includeWatchForSort = true)
        val orderBy = buildTitleOrderBy(spec.sortField, spec.sortDescending)
        val sql = buildString {
            append(base.ctePrefix)
            append(
                "SELECT t.titleKey, t.kind, t.title, t.year, t.rating, t.voteCount, t.posterUrl, " +
                    "$SQL_VISIBLE_LAST_ADDED_AT AS lastAddedAt " +
                    "FROM titles t ",
            )
            append(base.joins)
            append("WHERE ")
            append(base.where)
            append(" ORDER BY ")
            append(orderBy)
            append(" LIMIT ? OFFSET ?")
        }
        val args = ArrayList<Any>(base.args.size + 2)
        args.addAll(base.args)
        args.add(limit)
        args.add(offset)
        return finalizeQuery(sql, args)
    }

    fun buildFilteredTitlesCountQuery(
        kind: TitleKind,
        spec: LibraryFilterSpec,
    ): SupportSQLiteQuery {
        val base = compileTitleBase(kind = kind, spec = spec, includeWatchForSort = false)
        val sql = buildString {
            append(base.ctePrefix)
            append("SELECT COUNT(*) FROM titles t ")
            append(base.joins)
            append("WHERE ")
            append(base.where)
        }
        return finalizeQuery(sql, base.args)
    }

    /**
     * Builds one chunked membership query verifying which [candidateKeysChunk] still satisfy the
     * exact same predicate as [buildFilteredTitlesPageQuery] / [buildFilteredTitlesCountQuery].
     * Binds [candidateKeysChunk] ONCE (`bindingsPerKey = 1`).
     */
    fun buildMatchingTitleKeysQuery(
        kind: TitleKind,
        spec: LibraryFilterSpec,
        candidateKeysChunk: List<String>,
    ): SupportSQLiteQuery {
        require(candidateKeysChunk.isNotEmpty()) { "candidateKeysChunk must not be empty" }
        val base = compileTitleBase(kind = kind, spec = spec, includeWatchForSort = false)
        val placeholders = placeholders(candidateKeysChunk.size)
        val sql = buildString {
            append(base.ctePrefix)
            append("SELECT t.titleKey FROM titles t ")
            append(base.joins)
            append("WHERE ")
            append(base.where)
            append(" AND t.titleKey IN (")
            append(placeholders)
            append(")")
        }
        val args = ArrayList<Any>(base.args.size + candidateKeysChunk.size)
        args.addAll(base.args)
        args.addAll(candidateKeysChunk)
        return finalizeQuery(sql, args)
    }

    /**
     * Builds the dynamic genre facet query for [kind] scoped by [spec].
     * Because all predicates in [spec] (including any already-selected genres in AND mode) apply to
     * `t`, every returned genre is guaranteed to have `>= 1` real active work if selected next.
     */
    fun buildAvailableGenresQuery(
        kind: TitleKind,
        spec: LibraryFilterSpec,
    ): SupportSQLiteQuery {
        val base = compileTitleBase(kind = kind, spec = spec, includeWatchForSort = false)
        val sql = buildString {
            append(base.ctePrefix)
            // Every join in `base.joins` is 1-to-1 per `t.titleKey`, and `title_genres` has
            // PRIMARY KEY (titleKey, genre), so COUNT(*) is exact without DISTINCT temp sets.
            // Driving from `title_genres` via `index_title_genres_genre_titleKey` streams GROUP BY
            // in genre order without a temp B-tree when no other genre filter is narrower.
            append("SELECT tg_facet.genre AS value, COUNT(*) AS itemCount ")
            append("FROM title_genres tg_facet ")
            if (spec.normalizedGenres.isEmpty() && spec.normalizedQuery.isEmpty() && spec.normalizedPersonName == null) {
                append("CROSS JOIN titles t ON t.titleKey = tg_facet.titleKey ")
            } else {
                append("INNER JOIN titles t ON t.titleKey = tg_facet.titleKey ")
            }
            append(base.joins)
            append("WHERE ")
            append(base.where)
            append(" GROUP BY tg_facet.genre ")
            append("ORDER BY itemCount DESC, tg_facet.genre COLLATE NOCASE ASC")
        }
        return finalizeQuery(sql, base.args)
    }

    /**
     * Builds the dynamic year-count query for [kind] scoped by [spec] with `yearMin`/`yearMax`
     * cleared so users can inspect and switch year buckets freely under their other active filters.
     */
    fun buildAvailableYearCountsQuery(
        kind: TitleKind,
        spec: LibraryFilterSpec,
    ): SupportSQLiteQuery {
        val withoutYears = spec.copy(yearMin = null, yearMax = null)
        val base = compileTitleBase(kind = kind, spec = withoutYears, includeWatchForSort = false)
        val sql = buildString {
            append(base.ctePrefix)
            append("SELECT t.year AS year, COUNT(*) AS itemCount FROM titles t ")
            append(base.joins)
            append("WHERE ")
            append(base.where)
            append(" AND t.year IS NOT NULL AND t.year > 0 ")
            append("GROUP BY t.year ")
            append("ORDER BY t.year DESC")
        }
        return finalizeQuery(sql, base.args)
    }

    fun buildFilteredOtherPageQuery(
        spec: LibraryFilterSpec,
        limit: Int,
        offset: Int,
    ): SupportSQLiteQuery {
        require(limit >= 0) { "limit must be non-negative: $limit" }
        require(offset >= 0) { "offset must be non-negative: $offset" }
        val base = compileOtherBase(spec = spec, includeWatchForSort = true)
        val orderBy = buildOtherOrderBy(spec.sortField, spec.sortDescending)
        val sql = buildString {
            append("SELECT f.* FROM library_files f ")
            append(base.joins)
            append("WHERE ")
            append(base.where)
            append(" ORDER BY ")
            append(orderBy)
            append(" LIMIT ? OFFSET ?")
        }
        val args = ArrayList<Any>(base.args.size + 2)
        args.addAll(base.args)
        args.add(limit)
        args.add(offset)
        return finalizeQuery(sql, args)
    }

    fun buildFilteredOtherCountQuery(
        spec: LibraryFilterSpec,
    ): SupportSQLiteQuery {
        val base = compileOtherBase(spec = spec, includeWatchForSort = false)
        val sql = buildString {
            append("SELECT COUNT(*) FROM library_files f ")
            append(base.joins)
            append("WHERE ")
            append(base.where)
        }
        return finalizeQuery(sql, base.args)
    }

    /**
     * Builds one chunked membership query for Other Videos by `f.itemId IN (...)` (`bindingsPerKey = 1`).
     * Callers must filter the returned `(sourceId, itemId)` pairs against the exact requested
     * compound key set so distinct sources sharing an `itemId` never collide.
     */
    fun buildMatchingOtherKeysQuery(
        spec: LibraryFilterSpec,
        candidateItemIdsChunk: List<String>,
    ): SupportSQLiteQuery {
        require(candidateItemIdsChunk.isNotEmpty()) { "candidateItemIdsChunk must not be empty" }
        val base = compileOtherBase(spec = spec, includeWatchForSort = false)
        val placeholders = placeholders(candidateItemIdsChunk.size)
        val sql = buildString {
            append("SELECT f.sourceId, f.itemId FROM library_files f ")
            append(base.joins)
            append("WHERE ")
            append(base.where)
            append(" AND f.itemId IN (")
            append(placeholders)
            append(")")
        }
        val args = ArrayList<Any>(base.args.size + candidateItemIdsChunk.size)
        args.addAll(base.args)
        args.addAll(candidateItemIdsChunk)
        return finalizeQuery(sql, args)
    }

    fun buildAvailableOtherYearCountsQuery(
        spec: LibraryFilterSpec,
    ): SupportSQLiteQuery {
        val withoutYears = spec.copy(yearMin = null, yearMax = null)
        val base = compileOtherBase(spec = withoutYears, includeWatchForSort = false)
        val sql = buildString {
            append("SELECT f.parsedYear AS year, COUNT(*) AS itemCount FROM library_files f ")
            append(base.joins)
            append("WHERE ")
            append(base.where)
            append(" AND f.parsedYear IS NOT NULL AND f.parsedYear > 0 ")
            append("GROUP BY f.parsedYear ")
            append("ORDER BY f.parsedYear DESC")
        }
        return finalizeQuery(sql, base.args)
    }

    /** Buckets raw `(year, itemCount)` rows into descending decades (`2020s`, `2010s`, ..., `< 1990`). */
    fun bucketYearCounts(rows: List<LibraryYearCountRow>): List<LibraryYearBucket> {
        if (rows.isEmpty()) return emptyList()
        val decadeTotals = LinkedHashMap<Int, Int>()
        var classicCount = 0
        for (row in rows) {
            if (row.year <= 0 || row.itemCount <= 0) continue
            if (row.year >= 1990) {
                val decade = (row.year / 10) * 10
                decadeTotals[decade] = (decadeTotals[decade] ?: 0) + row.itemCount
            } else {
                classicCount += row.itemCount
            }
        }
        val result = ArrayList<LibraryYearBucket>(decadeTotals.size + 1)
        for (decade in decadeTotals.keys.sortedDescending()) {
            val count = decadeTotals[decade] ?: 0
            if (count > 0) {
                result += LibraryYearBucket(
                    id = "${decade}s",
                    label = "${decade}s",
                    yearMin = decade,
                    yearMax = decade + 9,
                    itemCount = count,
                )
            }
        }
        if (classicCount > 0) {
            result += LibraryYearBucket(
                id = "before_1990",
                label = "< 1990",
                yearMin = null,
                yearMax = 1989,
                itemCount = classicCount,
            )
        }
        return result
    }

    private data class CompiledBase(
        val ctePrefix: String,
        val joins: String,
        val where: String,
        val args: List<Any>,
    )

    private fun compileTitleBase(
        kind: TitleKind,
        spec: LibraryFilterSpec,
        includeWatchForSort: Boolean,
    ): CompiledBase {
        val args = ArrayList<Any>(16)
        val joins = StringBuilder()
        val where = StringBuilder()

        val watchState = spec.effectiveWatchState
        val needsWatchStateCte = watchState != LibraryWatchFilter.ALL
        val needsWatchSortCte = includeWatchForSort && spec.sortField == LibrarySortField.RECENT_WATCHED

        val ctePrefix = when {
            needsWatchStateCte && kind == TitleKind.MOVIE -> {
                joins.append("LEFT JOIN movie_watch_agg wa ON wa.titleKey = t.titleKey ")
                buildMovieWatchCte()
            }

            needsWatchStateCte && kind == TitleKind.SERIES -> {
                joins.append("LEFT JOIN series_watch_agg wa ON wa.titleKey = t.titleKey ")
                buildSeriesWatchCte()
            }

            needsWatchSortCte -> {
                joins.append("LEFT JOIN title_last_watched wa ON wa.titleKey = t.titleKey ")
                buildLastWatchedCte()
            }

            else -> ""
        }

        if (spec.effectiveFavoriteOnly) {
            joins.append("INNER JOIN title_prefs tp_fav ON tp_fav.titleKey = t.titleKey ")
        }

        val genres = spec.normalizedGenres
        genres.forEachIndexed { idx, genre ->
            joins.append("INNER JOIN title_genres tg")
            joins.append(idx)
            joins.append(" ON tg")
            joins.append(idx)
            joins.append(".titleKey = t.titleKey AND tg")
            joins.append(idx)
            joins.append(".genre = ? ")
            args.add(genre)
        }

        where.append("t.kind = ?")
        args.add(kind.name)

        if (spec.effectiveFavoriteOnly) {
            where.append(" AND tp_fav.favoriteAt IS NOT NULL")
        }

        if (needsWatchStateCte) {
            when (kind) {
                TitleKind.MOVIE -> when (watchState) {
                    LibraryWatchFilter.WATCHED -> where.append(" AND wa.latestState = 2")
                    LibraryWatchFilter.IN_PROGRESS -> where.append(" AND wa.latestState = 1")
                    LibraryWatchFilter.UNWATCHED -> where.append(" AND COALESCE(wa.latestState, 0) = 0")
                    LibraryWatchFilter.ALL, LibraryWatchFilter.FAVORITE -> Unit
                }

                TitleKind.SERIES -> when (watchState) {
                    LibraryWatchFilter.WATCHED -> where.append(" AND wa.totalSlots > 0 AND wa.watchedSlots = wa.totalSlots")
                    LibraryWatchFilter.IN_PROGRESS -> where.append(
                        " AND wa.totalSlots > 0 AND wa.watchedSlots < wa.totalSlots " +
                            "AND (wa.watchedSlots > 0 OR wa.resumableSlots > 0)",
                    )

                    LibraryWatchFilter.UNWATCHED -> where.append(
                        " AND wa.totalSlots > 0 AND wa.watchedSlots = 0 AND wa.resumableSlots = 0",
                    )

                    LibraryWatchFilter.ALL, LibraryWatchFilter.FAVORITE -> Unit
                }
            }
        }

        val sourceIds = spec.normalizedSourceIds
        // Co-locate active-file existence, sourceIds, and file specs on ONE active visible file row!
        where.append(
            " AND EXISTS (SELECT 1 FROM library_files f WHERE f.titleKey = t.titleKey AND f.missingSince IS NULL " +
                "AND f.sourceId NOT IN $PRIVACY_EXCLUDED_SOURCES_SQL",
        )
        if (sourceIds.isNotEmpty()) {
            where.append(" AND f.sourceId IN (")
            where.append(placeholders(sourceIds.size))
            where.append(")")
            args.addAll(sourceIds)
        }
        appendFileSpecPredicates(where, "f", spec.specs)
        where.append(")")

        spec.yearMin?.let { yMin ->
            where.append(" AND t.year >= ?")
            args.add(yMin)
        }
        spec.yearMax?.let { yMax ->
            where.append(" AND t.year <= ?")
            args.add(yMax)
        }
        spec.minRating?.let { minR ->
            where.append(" AND ")
            where.append(SQL_VALID_RATING)
            where.append(" AND t.rating >= ?")
            args.add(minR.toDouble())
        }
        spec.normalizedPersonName?.let { person ->
            where.append(
                " AND EXISTS (SELECT 1 FROM title_people tp_p WHERE tp_p.titleKey = t.titleKey AND tp_p.name = ?)",
            )
            args.add(person)
        }

        val q = spec.normalizedQuery
        if (q.isNotEmpty()) {
            val pattern = "%${escapeLike(q)}%"
            where.append(" AND (")
            where.append("t.title LIKE ? ESCAPE '\\' ")
            args.add(pattern)
            where.append("OR t.originalTitle LIKE ? ESCAPE '\\' ")
            args.add(pattern)
            where.append("OR t.overview LIKE ? ESCAPE '\\' ")
            args.add(pattern)
            where.append(
                "OR EXISTS (SELECT 1 FROM title_people tp_q WHERE tp_q.titleKey = t.titleKey AND tp_q.name LIKE ? ESCAPE '\\') ",
            )
            args.add(pattern)
            where.append(
                "OR EXISTS (SELECT 1 FROM library_files lf_q WHERE lf_q.titleKey = t.titleKey AND lf_q.missingSince IS NULL " +
                    "AND lf_q.sourceId NOT IN $PRIVACY_EXCLUDED_SOURCES_SQL",
            )
            if (sourceIds.isNotEmpty()) {
                where.append(" AND lf_q.sourceId IN (")
                where.append(placeholders(sourceIds.size))
                where.append(")")
                args.addAll(sourceIds)
            }
            where.append(
                " AND (lf_q.fileName LIKE ? ESCAPE '\\' OR lf_q.parsedTitle LIKE ? ESCAPE '\\' OR lf_q.parsedAltTitle LIKE ? ESCAPE '\\'))",
            )
            args.add(pattern)
            args.add(pattern)
            args.add(pattern)
            where.append(")")
        }

        return CompiledBase(
            ctePrefix = ctePrefix,
            joins = joins.toString(),
            where = where.toString(),
            args = args,
        )
    }

    private fun compileOtherBase(
        spec: LibraryFilterSpec,
        includeWatchForSort: Boolean,
    ): CompiledBase {
        // Other videos have no title genres, ratings, cast/crew, or title favorites.
        if (spec.hasUnsupportedOtherFilters) {
            return CompiledBase(ctePrefix = "", joins = "", where = "1 = 0", args = emptyList())
        }

        val args = ArrayList<Any>(12)
        val joins = StringBuilder()
        val where = StringBuilder(
            "f.titleKey IS NULL AND f.missingSince IS NULL AND f.sourceId NOT IN $PRIVACY_EXCLUDED_SOURCES_SQL",
        )

        val watchState = spec.effectiveWatchState
        val needsWatchJoin = watchState != LibraryWatchFilter.ALL ||
            (includeWatchForSort && spec.sortField == LibrarySortField.RECENT_WATCHED)

        if (needsWatchJoin) {
            joins.append("LEFT JOIN watch_progress wp ON wp.sourceId = f.sourceId AND wp.itemId = f.itemId ")
        }

        when (watchState) {
            LibraryWatchFilter.WATCHED -> where.append(" AND ").append(SQL_WP_IS_WATCHED)
            LibraryWatchFilter.IN_PROGRESS -> where.append(" AND ").append(SQL_WP_IS_RESUMABLE)
            LibraryWatchFilter.UNWATCHED -> where.append(
                " AND (wp.sourceId IS NULL OR (NOT $SQL_WP_IS_WATCHED AND NOT $SQL_WP_IS_RESUMABLE))",
            )

            LibraryWatchFilter.ALL, LibraryWatchFilter.FAVORITE -> Unit
        }

        val sourceIds = spec.normalizedSourceIds
        if (sourceIds.isNotEmpty()) {
            where.append(" AND f.sourceId IN (")
            where.append(placeholders(sourceIds.size))
            where.append(")")
            args.addAll(sourceIds)
        }

        appendFileSpecPredicates(where, "f", spec.specs)

        spec.yearMin?.let { yMin ->
            where.append(" AND f.parsedYear >= ?")
            args.add(yMin)
        }
        spec.yearMax?.let { yMax ->
            where.append(" AND f.parsedYear <= ?")
            args.add(yMax)
        }

        val q = spec.normalizedQuery
        if (q.isNotEmpty()) {
            val pattern = "%${escapeLike(q)}%"
            where.append(
                " AND (f.parsedTitle LIKE ? ESCAPE '\\' OR f.parsedAltTitle LIKE ? ESCAPE '\\' OR f.fileName LIKE ? ESCAPE '\\')",
            )
            args.add(pattern)
            args.add(pattern)
            args.add(pattern)
        }

        return CompiledBase(
            ctePrefix = "",
            joins = joins.toString(),
            where = where.toString(),
            args = args,
        )
    }

    private fun appendFileSpecPredicates(
        where: StringBuilder,
        alias: String,
        specs: Set<LibrarySpecFilter>,
    ) {
        if (specs.isEmpty()) return

        val want4k = LibrarySpecFilter.UHD_4K in specs
        val want1080p = LibrarySpecFilter.FHD_1080P in specs
        if (want4k && want1080p) {
            where.append(
                " AND ($alias.height >= ${LibraryFormatting.UHD_4K_MIN_HEIGHT} " +
                    "OR ($alias.height >= ${LibraryFormatting.FHD_1080P_MIN_HEIGHT} " +
                    "AND $alias.height < ${LibraryFormatting.QHD_1440P_MIN_HEIGHT}))",
            )
        } else if (want4k) {
            where.append(" AND $alias.height >= ${LibraryFormatting.UHD_4K_MIN_HEIGHT}")
        } else if (want1080p) {
            where.append(
                " AND $alias.height >= ${LibraryFormatting.FHD_1080P_MIN_HEIGHT} " +
                    "AND $alias.height < ${LibraryFormatting.QHD_1440P_MIN_HEIGHT}",
            )
        }

        if (LibrarySpecFilter.HDR_DV in specs) {
            where.append(
                " AND $alias.hdr IS NOT NULL AND TRIM($alias.hdr) != '' AND UPPER(TRIM($alias.hdr)) != 'SDR'",
            )
        }

        if (LibrarySpecFilter.STEREO_3D in specs) {
            val norm = normalizedFilenameExpr(alias)
            where.append(" AND (")
            STEREO_3D_FAMILIES.forEachIndexed { famIdx, (needle, tokens) ->
                if (famIdx > 0) where.append(" OR ")
                // Fast case-insensitive ASCII substring pre-filter avoids running nested REPLACE()
                // on ~98% of non-3D filenames while still enforcing strict word boundaries on hits.
                where.append("(")
                where.append(alias)
                where.append(".fileName LIKE '%")
                where.append(needle)
                where.append("%' AND (")
                tokens.forEachIndexed { tokIdx, token ->
                    if (tokIdx > 0) where.append(" OR ")
                    where.append("INSTR(")
                    where.append(norm)
                    where.append(", ' ")
                    where.append(token)
                    where.append(" ') > 0")
                }
                where.append("))")
            }
            where.append(")")
        }
    }

    /**
     * Pure standard-SQLite delimiter-normalized filename expression (`' ' || ... || ' '`) so 3D
     * token matching enforces word boundaries without relying on non-standard `REGEXP` extensions.
     * Prevents false positives like `Spring.Tour.mp4` (`ou`), `Taboo.mkv` (`tab`), or `House.mkv` (`hou`).
     */
    private fun normalizedFilenameExpr(alias: String): String =
        "(' ' || REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(" +
            "LOWER($alias.fileName), " +
            "'.', ' '), '_', ' '), '-', ' '), '[', ' '), ']', ' '), '(', ' '), ')', ' '), '/', ' '), '\\', ' '), '+', ' '), ',', ' ') || ' ')"

    private fun buildTitleOrderBy(sortField: LibrarySortField, descending: Boolean): String {
        val dir = if (descending) "DESC" else "ASC"
        return when (sortField) {
            LibrarySortField.RECENT_ADDED ->
                "$SQL_VISIBLE_LAST_ADDED_AT $dir, t.title COLLATE NOCASE ASC, t.titleKey ASC"

            LibrarySortField.RECENT_WATCHED ->
                "CASE WHEN wa.lastWatchedAt IS NULL THEN 1 ELSE 0 END ASC, " +
                    "wa.lastWatchedAt $dir, $SQL_VISIBLE_LAST_ADDED_AT DESC, t.titleKey ASC"

            LibrarySortField.YEAR ->
                "CASE WHEN t.year IS NULL OR t.year <= 0 THEN 1 ELSE 0 END ASC, " +
                    "t.year $dir, $SQL_VISIBLE_LAST_ADDED_AT DESC, t.titleKey ASC"

            LibrarySortField.RATING ->
                "CASE WHEN $SQL_VALID_RATING THEN 0 ELSE 1 END ASC, " +
                    "t.rating $dir, COALESCE(t.voteCount, 0) $dir, $SQL_VISIBLE_LAST_ADDED_AT DESC, t.titleKey ASC"

            LibrarySortField.NAME ->
                "t.title COLLATE NOCASE $dir, t.year DESC, t.titleKey ASC"

            LibrarySortField.RUNTIME ->
                "CASE WHEN t.runtimeMin IS NULL OR t.runtimeMin <= 0 THEN 1 ELSE 0 END ASC, " +
                    "t.runtimeMin $dir, $SQL_VISIBLE_LAST_ADDED_AT DESC, t.titleKey ASC"
        }
    }

    private fun buildOtherOrderBy(sortField: LibrarySortField, descending: Boolean): String {
        val dir = if (descending) "DESC" else "ASC"
        return when (sortField) {
            LibrarySortField.RECENT_ADDED, LibrarySortField.RATING ->
                "f.firstSeenAt $dir, f.fileName COLLATE NOCASE ASC, f.sourceId ASC, f.itemId ASC"

            LibrarySortField.RECENT_WATCHED ->
                "CASE WHEN wp.updatedAt IS NULL THEN 1 ELSE 0 END ASC, " +
                    "wp.updatedAt $dir, f.firstSeenAt DESC, f.sourceId ASC, f.itemId ASC"

            LibrarySortField.YEAR ->
                "CASE WHEN f.parsedYear IS NULL OR f.parsedYear <= 0 THEN 1 ELSE 0 END ASC, " +
                    "f.parsedYear $dir, f.firstSeenAt DESC, f.sourceId ASC, f.itemId ASC"

            LibrarySortField.NAME ->
                "f.parsedTitle COLLATE NOCASE $dir, f.fileName COLLATE NOCASE $dir, f.sourceId ASC, f.itemId ASC"

            LibrarySortField.RUNTIME ->
                "CASE WHEN f.durationMs IS NULL OR f.durationMs <= 0 THEN 1 ELSE 0 END ASC, " +
                    "f.durationMs $dir, f.firstSeenAt DESC, f.sourceId ASC, f.itemId ASC"
        }
    }

    private fun buildMovieWatchCte(): String =
        "WITH movie_watch_agg AS (" +
            "SELECT f.titleKey, " +
            "(MAX(MAX(wp.updatedAt, 0) * 4 + ($SQL_WP_STATE_CODE)) % 4) AS latestState, " +
            "MAX(wp.updatedAt) AS lastWatchedAt " +
            "FROM library_files f " +
            "INNER JOIN watch_progress wp ON wp.sourceId = f.sourceId AND wp.itemId = f.itemId " +
            "WHERE f.titleKey IS NOT NULL AND f.missingSince IS NULL AND f.sourceId NOT IN $PRIVACY_EXCLUDED_SOURCES_SQL " +
            "GROUP BY f.titleKey" +
            ") "

    private fun buildSeriesWatchCte(): String =
        "WITH series_has_regular AS (" +
            "SELECT f.titleKey " +
            "FROM library_files f " +
            "INNER JOIN titles t ON t.titleKey = f.titleKey AND t.kind = 'SERIES' " +
            "WHERE f.missingSince IS NULL AND f.sourceId NOT IN $PRIVACY_EXCLUDED_SOURCES_SQL AND COALESCE(f.season, 1) > 0 " +
            "GROUP BY f.titleKey" +
            "), " +
            "slot_progress AS (" +
            "SELECT f.titleKey, " +
            "COALESCE(f.season, 1) AS effSeason, " +
            "CASE WHEN f.episode IS NOT NULL AND f.episode > 0 THEN f.episode ELSE -1 END AS effEpisode, " +
            "CASE WHEN f.episode IS NOT NULL AND f.episode > 0 THEN '' ELSE f.sourceId || char(0) || f.itemId END AS unnumberedKey, " +
            "(MAX(MAX(wp.updatedAt, 0) * 4 + ($SQL_WP_STATE_CODE)) % 4) AS latestState, " +
            "MAX(wp.updatedAt) AS lastWatchedAt " +
            "FROM library_files f " +
            "INNER JOIN watch_progress wp ON wp.sourceId = f.sourceId AND wp.itemId = f.itemId " +
            "WHERE f.titleKey IS NOT NULL AND f.missingSince IS NULL AND f.sourceId NOT IN $PRIVACY_EXCLUDED_SOURCES_SQL " +
            "GROUP BY f.titleKey, effSeason, effEpisode, unnumberedKey" +
            "), " +
            "eligible_slots AS (" +
            "SELECT f.titleKey, " +
            "COALESCE(f.season, 1) AS effSeason, " +
            "CASE WHEN f.episode IS NOT NULL AND f.episode > 0 THEN f.episode ELSE -1 END AS effEpisode, " +
            "CASE WHEN f.episode IS NOT NULL AND f.episode > 0 THEN '' ELSE f.sourceId || char(0) || f.itemId END AS unnumberedKey " +
            "FROM library_files f " +
            "INNER JOIN titles t ON t.titleKey = f.titleKey AND t.kind = 'SERIES' " +
            "LEFT JOIN series_has_regular r ON r.titleKey = f.titleKey " +
            "WHERE f.missingSince IS NULL AND f.sourceId NOT IN $PRIVACY_EXCLUDED_SOURCES_SQL " +
            "AND (COALESCE(f.season, 1) > 0 OR r.titleKey IS NULL) " +
            "GROUP BY f.titleKey, effSeason, effEpisode, unnumberedKey" +
            "), " +
            "series_watch_agg AS (" +
            "SELECT e.titleKey, " +
            "COUNT(*) AS totalSlots, " +
            "SUM(CASE WHEN COALESCE(sp.latestState, 0) = 2 THEN 1 ELSE 0 END) AS watchedSlots, " +
            "SUM(CASE WHEN COALESCE(sp.latestState, 0) = 1 THEN 1 ELSE 0 END) AS resumableSlots, " +
            "MAX(sp.lastWatchedAt) AS lastWatchedAt " +
            "FROM eligible_slots e " +
            "LEFT JOIN slot_progress sp ON sp.titleKey = e.titleKey " +
            "AND sp.effSeason = e.effSeason AND sp.effEpisode = e.effEpisode AND sp.unnumberedKey = e.unnumberedKey " +
            "GROUP BY e.titleKey" +
            ") "

    private fun buildLastWatchedCte(): String =
        "WITH title_last_watched AS (" +
            "SELECT f.titleKey, MAX(wp.updatedAt) AS lastWatchedAt " +
            "FROM library_files f " +
            "INNER JOIN watch_progress wp ON wp.sourceId = f.sourceId AND wp.itemId = f.itemId " +
            "WHERE f.titleKey IS NOT NULL AND f.missingSince IS NULL AND f.sourceId NOT IN $PRIVACY_EXCLUDED_SOURCES_SQL " +
            "GROUP BY f.titleKey" +
            ") "

    private fun placeholders(count: Int): String = buildString(count * 2 - 1) {
        for (i in 0 until count) {
            if (i > 0) append(',')
            append('?')
        }
    }

    private fun finalizeQuery(sql: String, args: List<Any>): SupportSQLiteQuery {
        require(args.size <= MAX_SQLITE_BIND_ARGS) {
            "SQLite query bind parameter count ${args.size} exceeds safe budget $MAX_SQLITE_BIND_ARGS"
        }
        return if (args.isEmpty()) {
            SimpleSQLiteQuery(sql)
        } else {
            SimpleSQLiteQuery(sql, args.toTypedArray())
        }
    }
}
