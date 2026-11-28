package com.limelight.local.library

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale
import kotlin.math.roundToInt

data class TmdbSearchCandidate(
    val id: String,
    val kind: TitleKind,
    val title: String,
    val originalTitle: String?,
    val year: Int?,
    val overview: String?,
    val posterPath: String?,
    val genreIds: List<Int> = emptyList(),
) {
    fun toMatchCandidate(): MatchCandidate = MatchCandidate(
        id = id,
        title = title,
        originalTitle = originalTitle,
        year = year,
    )
}

data class TmdbPerson(
    val personId: String?,
    val name: String,
    val role: String?,
    val job: String?,
    val profilePath: String?,
)

data class TmdbSeasonSummary(
    val seasonNumber: Int,
    val name: String?,
    val posterPath: String?,
    val episodeCount: Int?,
)

data class TmdbEpisodeDetail(
    val season: Int,
    val episode: Int,
    val name: String?,
    val overview: String?,
    val stillPath: String?,
    val airDate: String?,
    val runtimeMin: Int?,
)

data class TmdbSeasonDetail(
    val seasonNumber: Int,
    val name: String?,
    val posterPath: String?,
    val episodes: List<TmdbEpisodeDetail>,
)

data class TmdbWorkDetail(
    val id: String,
    val kind: TitleKind,
    val imdbId: String?,
    val title: String,
    val originalTitle: String?,
    val year: Int?,
    val overview: String?,
    val rating: Float?,
    val voteCount: Int?,
    val runtimeMin: Int?,
    val genres: List<String>,
    val posterPath: String?,
    val backdropPath: String?,
    val status: String?,
    val seasonCount: Int?,
    val language: String,
    val people: List<TmdbPerson>,
    val seasons: List<TmdbSeasonSummary>,
)

sealed interface TmdbLookupOutcome<out T> {
    data class Found<T>(val value: T) : TmdbLookupOutcome<T>
    data object NotFound : TmdbLookupOutcome<Nothing>
    data object Unavailable : TmdbLookupOutcome<Nothing>
}

data class TmdbAutoMatchResult(
    val tmdbId: String,
    val kind: TitleKind,
    val confidence: Float,
    val level: MatchLevel,
)

/**
 * TMDB metadata provider implementing all 7 API endpoints, `zh-CN` -> `en-US` empty/placeholder
 * field fallback, dual-title search, [MatchScorer] scoring, Room entity conversion/merging,
 * and refresh TTL rules (`docs/specs/09-infuse-home.md` P3).
 */
class TmdbProvider(
    val client: TmdbClient,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun currentLanguage(): TmdbLanguage = client.config.getLanguage()

    suspend fun searchMovies(
        query: String,
        year: Int? = null,
        language: TmdbLanguage = currentLanguage(),
        beforeRequest: (suspend () -> Unit)? = null,
    ): TmdbLookupOutcome<List<TmdbSearchCandidate>> {
        val clean = query.trim()
        if (clean.isEmpty()) return TmdbLookupOutcome.Found(emptyList())
        beforeRequest?.invoke()
        val params = LinkedHashMap<String, String>().apply {
            put("query", clean)
            if (year != null) put("year", year.toString())
            put("language", language.code)
            put("include_adult", "false")
        }
        return when (val res = client.getJson("/3/search/movie", params)) {
            is TmdbHttpResult.Success -> TmdbLookupOutcome.Found(parseSearchResults(res.body, TitleKind.MOVIE))
            TmdbHttpResult.NotFound -> TmdbLookupOutcome.Found(emptyList())
            else -> TmdbLookupOutcome.Unavailable
        }
    }

    suspend fun searchTv(
        query: String,
        year: Int? = null,
        language: TmdbLanguage = currentLanguage(),
        beforeRequest: (suspend () -> Unit)? = null,
    ): TmdbLookupOutcome<List<TmdbSearchCandidate>> {
        val clean = query.trim()
        if (clean.isEmpty()) return TmdbLookupOutcome.Found(emptyList())
        beforeRequest?.invoke()
        val params = LinkedHashMap<String, String>().apply {
            put("query", clean)
            if (year != null) put("first_air_date_year", year.toString())
            put("language", language.code)
            put("include_adult", "false")
        }
        return when (val res = client.getJson("/3/search/tv", params)) {
            is TmdbHttpResult.Success -> TmdbLookupOutcome.Found(parseSearchResults(res.body, TitleKind.SERIES))
            TmdbHttpResult.NotFound -> TmdbLookupOutcome.Found(emptyList())
            else -> TmdbLookupOutcome.Unavailable
        }
    }

    /**
     * Searches TMDB (using both `query.title` and `query.altTitle` when needed, plus year-less
     * fallback if year-filtered search returned 0 results) and scores candidates via [MatchScorer].
     */
    suspend fun matchWork(
        query: MatchQuery,
        kind: TitleKind,
        minMatchThreshold: Float = MatchScorer.THRESHOLD_MATCH,
        language: TmdbLanguage = currentLanguage(),
        beforeRequest: (suspend () -> Unit)? = null,
    ): TmdbLookupOutcome<TmdbAutoMatchResult> {
        val merged = LinkedHashMap<String, TmdbSearchCandidate>()

        suspend fun searchOnce(term: String, y: Int?): Boolean {
            val out = if (kind == TitleKind.MOVIE) {
                searchMovies(term, y, language, beforeRequest)
            } else {
                searchTv(term, y, language, beforeRequest)
            }
            return when (out) {
                is TmdbLookupOutcome.Found -> {
                    for (c in out.value) {
                        merged.putIfAbsent(c.id, c)
                    }
                    true
                }
                TmdbLookupOutcome.NotFound -> true
                TmdbLookupOutcome.Unavailable -> false
            }
        }

        if (query.title.isNotBlank()) {
            if (!searchOnce(query.title, query.year)) return TmdbLookupOutcome.Unavailable
            if (merged.isEmpty() && query.year != null) {
                if (!searchOnce(query.title, null)) return TmdbLookupOutcome.Unavailable
            }
        }

        val topSoFar = MatchScorer.pickBest(query, merged.values.map { it.toMatchCandidate() }, minMatchThreshold)
        val alt = query.altTitle?.trim().orEmpty()
        if (alt.isNotEmpty() && (topSoFar == null || topSoFar.score < MatchScorer.THRESHOLD_CONFIDENT)) {
            val before = merged.size
            if (!searchOnce(alt, query.year) && merged.isEmpty()) return TmdbLookupOutcome.Unavailable
            if (merged.size == before && query.year != null) {
                if (!searchOnce(alt, null) && merged.isEmpty()) return TmdbLookupOutcome.Unavailable
            }
        }

        if (merged.isEmpty()) return TmdbLookupOutcome.NotFound
        val best = MatchScorer.pickBest(query, merged.values.map { it.toMatchCandidate() }, minMatchThreshold)
            ?: return TmdbLookupOutcome.NotFound
        return TmdbLookupOutcome.Found(
            TmdbAutoMatchResult(
                tmdbId = best.candidate.id,
                kind = kind,
                confidence = best.score,
                level = best.level,
            ),
        )
    }

    /** Resolves an IMDb ID (`tt...`) to a TMDB ID via `/3/find/{imdb}?external_source=imdb_id`. */
    suspend fun findByImdbId(
        imdbId: String,
        preferredKind: TitleKind,
        language: TmdbLanguage = currentLanguage(),
        beforeRequest: (suspend () -> Unit)? = null,
    ): TmdbLookupOutcome<Pair<TitleKind, String>> {
        val clean = imdbId.trim()
        if (clean.isEmpty()) return TmdbLookupOutcome.NotFound
        beforeRequest?.invoke()
        val params = mapOf(
            "external_source" to "imdb_id",
            "language" to language.code,
        )
        return when (val res = client.getJson("/3/find/$clean", params)) {
            is TmdbHttpResult.Success -> {
                val root = runCatching { json.parseToJsonElement(res.body).jsonObject }.getOrNull()
                    ?: return TmdbLookupOutcome.NotFound
                val movieId = root["movie_results"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("id")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                val tvId = root["tv_results"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("id")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                val resolved = when (preferredKind) {
                    TitleKind.MOVIE -> movieId?.let { TitleKind.MOVIE to it } ?: tvId?.let { TitleKind.SERIES to it }
                    TitleKind.SERIES -> tvId?.let { TitleKind.SERIES to it } ?: movieId?.let { TitleKind.MOVIE to it }
                }
                if (resolved != null) TmdbLookupOutcome.Found(resolved) else TmdbLookupOutcome.NotFound
            }
            TmdbHttpResult.NotFound -> TmdbLookupOutcome.NotFound
            else -> TmdbLookupOutcome.Unavailable
        }
    }

    suspend fun getMovieDetail(
        tmdbId: String,
        language: TmdbLanguage = currentLanguage(),
        beforeRequest: (suspend () -> Unit)? = null,
    ): TmdbLookupOutcome<TmdbWorkDetail> {
        val primary = fetchMovieDetailOnce(tmdbId, language, beforeRequest)
        if (primary !is TmdbLookupOutcome.Found) return primary
        var detail = primary.value
        if (language == TmdbLanguage.ZH_CN && needsDetailFallback(detail)) {
            val en = fetchMovieDetailOnce(tmdbId, TmdbLanguage.EN_US, beforeRequest)
            if (en is TmdbLookupOutcome.Found) {
                detail = mergeDetailFallback(detail, en.value)
            }
        }
        return TmdbLookupOutcome.Found(detail)
    }

    suspend fun getTvDetail(
        tmdbId: String,
        language: TmdbLanguage = currentLanguage(),
        beforeRequest: (suspend () -> Unit)? = null,
    ): TmdbLookupOutcome<TmdbWorkDetail> {
        val primary = fetchTvDetailOnce(tmdbId, language, beforeRequest)
        if (primary !is TmdbLookupOutcome.Found) return primary
        var detail = primary.value
        if (language == TmdbLanguage.ZH_CN && needsDetailFallback(detail)) {
            val en = fetchTvDetailOnce(tmdbId, TmdbLanguage.EN_US, beforeRequest)
            if (en is TmdbLookupOutcome.Found) {
                detail = mergeDetailFallback(detail, en.value)
            }
        }
        return TmdbLookupOutcome.Found(detail)
    }

    suspend fun getTvSeason(
        tvId: String,
        seasonNumber: Int,
        language: TmdbLanguage = currentLanguage(),
        beforeRequest: (suspend () -> Unit)? = null,
    ): TmdbLookupOutcome<TmdbSeasonDetail> {
        val primary = fetchTvSeasonOnce(tvId, seasonNumber, language, beforeRequest)
        if (primary !is TmdbLookupOutcome.Found) return primary
        var season = primary.value
        if (language == TmdbLanguage.ZH_CN && needsSeasonFallback(season)) {
            val en = fetchTvSeasonOnce(tvId, seasonNumber, TmdbLanguage.EN_US, beforeRequest)
            if (en is TmdbLookupOutcome.Found) {
                season = mergeSeasonFallback(season, en.value)
            }
        }
        return TmdbLookupOutcome.Found(season)
    }

    private suspend fun fetchMovieDetailOnce(
        tmdbId: String,
        language: TmdbLanguage,
        beforeRequest: (suspend () -> Unit)? = null,
    ): TmdbLookupOutcome<TmdbWorkDetail> {
        beforeRequest?.invoke()
        val params = mapOf(
            "append_to_response" to "credits,images",
            "include_image_language" to "zh,en,null",
            "language" to language.code,
        )
        return when (val res = client.getJson("/3/movie/$tmdbId", params)) {
            is TmdbHttpResult.Success -> {
                val parsed = parseMovieDetail(res.body, tmdbId, language.code)
                if (parsed != null) TmdbLookupOutcome.Found(parsed) else TmdbLookupOutcome.NotFound
            }
            TmdbHttpResult.NotFound -> TmdbLookupOutcome.NotFound
            else -> TmdbLookupOutcome.Unavailable
        }
    }

    private suspend fun fetchTvDetailOnce(
        tmdbId: String,
        language: TmdbLanguage,
        beforeRequest: (suspend () -> Unit)? = null,
    ): TmdbLookupOutcome<TmdbWorkDetail> {
        beforeRequest?.invoke()
        val params = mapOf(
            "append_to_response" to "credits,images,external_ids",
            "include_image_language" to "zh,en,null",
            "language" to language.code,
        )
        return when (val res = client.getJson("/3/tv/$tmdbId", params)) {
            is TmdbHttpResult.Success -> {
                val parsed = parseTvDetail(res.body, tmdbId, language.code)
                if (parsed != null) TmdbLookupOutcome.Found(parsed) else TmdbLookupOutcome.NotFound
            }
            TmdbHttpResult.NotFound -> TmdbLookupOutcome.NotFound
            else -> TmdbLookupOutcome.Unavailable
        }
    }

    private suspend fun fetchTvSeasonOnce(
        tvId: String,
        seasonNumber: Int,
        language: TmdbLanguage,
        beforeRequest: (suspend () -> Unit)? = null,
    ): TmdbLookupOutcome<TmdbSeasonDetail> {
        beforeRequest?.invoke()
        val params = mapOf("language" to language.code)
        return when (val res = client.getJson("/3/tv/$tvId/season/$seasonNumber", params)) {
            is TmdbHttpResult.Success -> {
                val parsed = parseSeasonDetail(res.body, seasonNumber)
                if (parsed != null) TmdbLookupOutcome.Found(parsed) else TmdbLookupOutcome.NotFound
            }
            TmdbHttpResult.NotFound -> TmdbLookupOutcome.NotFound
            else -> TmdbLookupOutcome.Unavailable
        }
    }

    private fun parseSearchResults(body: String, kind: TitleKind): List<TmdbSearchCandidate> {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val arr = root["results"] as? JsonArray ?: return emptyList()
        val out = ArrayList<TmdbSearchCandidate>(arr.size)
        for (el in arr) {
            val o = el as? JsonObject ?: continue
            val id = o.str("id") ?: continue
            val title = if (kind == TitleKind.MOVIE) o.str("title") else o.str("name")
            if (title.isNullOrBlank()) continue
            val orig = if (kind == TitleKind.MOVIE) o.str("original_title") else o.str("original_name")
            val dateStr = if (kind == TitleKind.MOVIE) o.str("release_date") else o.str("first_air_date")
            val genreIds = (o["genre_ids"] as? JsonArray)
                ?.mapNotNull { runCatching { it.jsonPrimitive.intOrNull }.getOrNull() }
                .orEmpty()
            out += TmdbSearchCandidate(
                id = id,
                kind = kind,
                title = title,
                originalTitle = orig,
                year = extractYear(dateStr),
                overview = o.str("overview"),
                posterPath = o.str("poster_path"),
                genreIds = genreIds,
            )
        }
        return out
    }

    private fun parseMovieDetail(body: String, fallbackId: String, langCode: String): TmdbWorkDetail? {
        val o = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val id = o.str("id") ?: fallbackId
        val title = o.str("title").orEmpty()
        val imagesObj = o["images"] as? JsonObject
        val posterPath = o.str("poster_path") ?: pickBestImagePath(imagesObj?.get("posters") as? JsonArray, langCode)
        val backdropPath = o.str("backdrop_path") ?: pickBestImagePath(imagesObj?.get("backdrops") as? JsonArray, langCode)
        return TmdbWorkDetail(
            id = id,
            kind = TitleKind.MOVIE,
            imdbId = o.str("imdb_id"),
            title = title,
            originalTitle = o.str("original_title"),
            year = extractYear(o.str("release_date")),
            overview = o.str("overview"),
            rating = roundOneDecimal(o.floatVal("vote_average")),
            voteCount = o.intVal("vote_count"),
            runtimeMin = o.intVal("runtime")?.takeIf { it > 0 },
            genres = parseGenres(o["genres"] as? JsonArray),
            posterPath = posterPath,
            backdropPath = backdropPath,
            status = o.str("status"),
            seasonCount = null,
            language = langCode,
            people = parseCredits(o["credits"] as? JsonObject, createdBy = null),
            seasons = emptyList(),
        )
    }

    private fun parseTvDetail(body: String, fallbackId: String, langCode: String): TmdbWorkDetail? {
        val o = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val id = o.str("id") ?: fallbackId
        val title = o.str("name").orEmpty()
        val externalIds = o["external_ids"] as? JsonObject
        val imagesObj = o["images"] as? JsonObject
        val posterPath = o.str("poster_path") ?: pickBestImagePath(imagesObj?.get("posters") as? JsonArray, langCode)
        val backdropPath = o.str("backdrop_path") ?: pickBestImagePath(imagesObj?.get("backdrops") as? JsonArray, langCode)
        val runtime = (o["episode_run_time"] as? JsonArray)
            ?.firstOrNull()?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
        val seasonsArr = o["seasons"] as? JsonArray
        val seasons = seasonsArr?.mapNotNull { el ->
            val so = el as? JsonObject ?: return@mapNotNull null
            val num = so.intVal("season_number") ?: return@mapNotNull null
            TmdbSeasonSummary(
                seasonNumber = num,
                name = so.str("name"),
                posterPath = so.str("poster_path"),
                episodeCount = so.intVal("episode_count")?.takeIf { it > 0 },
            )
        }.orEmpty()
        return TmdbWorkDetail(
            id = id,
            kind = TitleKind.SERIES,
            imdbId = externalIds?.str("imdb_id"),
            title = title,
            originalTitle = o.str("original_name"),
            year = extractYear(o.str("first_air_date")),
            overview = o.str("overview"),
            rating = roundOneDecimal(o.floatVal("vote_average")),
            voteCount = o.intVal("vote_count"),
            runtimeMin = runtime,
            genres = parseGenres(o["genres"] as? JsonArray),
            posterPath = posterPath,
            backdropPath = backdropPath,
            status = o.str("status"),
            seasonCount = o.intVal("number_of_seasons")?.takeIf { it > 0 },
            language = langCode,
            people = parseCredits(o["credits"] as? JsonObject, o["created_by"] as? JsonArray),
            seasons = seasons,
        )
    }

    private fun parseSeasonDetail(body: String, fallbackSeasonNum: Int): TmdbSeasonDetail? {
        val o = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val seasonNum = o.intVal("season_number") ?: fallbackSeasonNum
        val epsArr = o["episodes"] as? JsonArray
        val episodes = epsArr?.mapNotNull { el ->
            val eo = el as? JsonObject ?: return@mapNotNull null
            val epNum = eo.intVal("episode_number") ?: return@mapNotNull null
            TmdbEpisodeDetail(
                season = eo.intVal("season_number") ?: seasonNum,
                episode = epNum,
                name = eo.str("name"),
                overview = eo.str("overview"),
                stillPath = eo.str("still_path"),
                airDate = eo.str("air_date"),
                runtimeMin = eo.intVal("runtime")?.takeIf { it > 0 },
            )
        }.orEmpty()
        return TmdbSeasonDetail(
            seasonNumber = seasonNum,
            name = o.str("name"),
            posterPath = o.str("poster_path"),
            episodes = episodes,
        )
    }

    private fun parseGenres(arr: JsonArray?): List<String> =
        arr?.mapNotNull { (it as? JsonObject)?.str("name") }.orEmpty()

    private fun parseCredits(credits: JsonObject?, createdBy: JsonArray?): List<TmdbPerson> {
        val out = ArrayList<TmdbPerson>()
        val seenCrewKeys = HashSet<String>()

        // Directors & key crew first (stored with standard English `job` keys per P1 decision #6)
        val crew = credits?.get("crew") as? JsonArray
        if (crew != null) {
            for (jobKey in listOf("Director", "Writer", "Screenplay")) {
                var addedForJob = 0
                for (el in crew) {
                    val co = el as? JsonObject ?: continue
                    if (!co.str("job").equals(jobKey, ignoreCase = true)) continue
                    val name = co.str("name") ?: continue
                    val pid = co.str("id")
                    val dedup = "${pid ?: name}:$jobKey"
                    if (!seenCrewKeys.add(dedup)) continue
                    out += TmdbPerson(
                        personId = pid,
                        name = name,
                        role = null,
                        job = jobKey,
                        profilePath = co.str("profile_path"),
                    )
                    addedForJob++
                    if (addedForJob >= 3) break
                }
            }
        }
        if (createdBy != null && out.none { it.job == "Director" }) {
            for (el in createdBy) {
                val co = el as? JsonObject ?: continue
                val name = co.str("name") ?: continue
                val pid = co.str("id")
                val dedup = "${pid ?: name}:Creator"
                if (!seenCrewKeys.add(dedup)) continue
                out += TmdbPerson(
                    personId = pid,
                    name = name,
                    role = null,
                    job = "Creator",
                    profilePath = co.str("profile_path"),
                )
                if (out.size >= 3) break
            }
        }

        // Top cast ordered by TMDB billing `order`
        val cast = credits?.get("cast") as? JsonArray
        if (cast != null) {
            val sortedCast = cast.mapNotNull { el ->
                val co = el as? JsonObject ?: return@mapNotNull null
                val name = co.str("name") ?: return@mapNotNull null
                val order = co.intVal("order") ?: Int.MAX_VALUE
                order to TmdbPerson(
                    personId = co.str("id"),
                    name = name,
                    role = co.str("character"),
                    job = null,
                    profilePath = co.str("profile_path"),
                )
            }.sortedBy { it.first }
            for ((_, person) in sortedCast.take(MAX_CAST_COUNT)) {
                out += person
            }
        }
        return out
    }

    private fun pickBestImagePath(arr: JsonArray?, langCode: String): String? {
        if (arr == null || arr.isEmpty()) return null
        val prefLang = langCode.substringBefore('-').lowercase(Locale.ROOT)
        fun langRank(iso: String?): Int = when (iso?.lowercase(Locale.ROOT)) {
            prefLang -> 0
            "en" -> 1
            null, "" -> 2
            else -> 3
        }
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val path = o.str("file_path") ?: return@mapNotNull null
            val rank = langRank(o.str("iso_639_1"))
            val votes = o.intVal("vote_count") ?: 0
            val avg = o.doubleVal("vote_average") ?: 0.0
            Triple(rank, votes, avg) to path
        }.sortedWith(
            compareBy<Pair<Triple<Int, Int, Double>, String>> { it.first.first }
                .thenByDescending { it.first.second }
                .thenByDescending { it.first.third },
        ).firstOrNull()?.second
    }

    private fun needsDetailFallback(detail: TmdbWorkDetail): Boolean {
        if (detail.overview.isNullOrBlank()) return true
        if (detail.title.isBlank() || isPlaceholderName(detail.title)) return true
        return false
    }

    private fun mergeDetailFallback(primary: TmdbWorkDetail, en: TmdbWorkDetail): TmdbWorkDetail {
        val mergedTitle = when {
            primary.title.isBlank() || isPlaceholderName(primary.title) ->
                en.title.takeIf { it.isNotBlank() && !isPlaceholderName(it) } ?: primary.title
            else -> primary.title
        }
        val enSeasonsByNum = en.seasons.associateBy { it.seasonNumber }
        val mergedSeasons = primary.seasons.map { s ->
            val es = enSeasonsByNum[s.seasonNumber]
            if (es == null) {
                s
            } else {
                s.copy(
                    name = s.name?.takeIf { it.isNotBlank() } ?: es.name,
                    posterPath = s.posterPath ?: es.posterPath,
                    episodeCount = s.episodeCount ?: es.episodeCount,
                )
            }
        }
        return primary.copy(
            title = mergedTitle,
            overview = primary.overview?.takeIf { it.isNotBlank() } ?: en.overview,
            genres = if (primary.genres.isNotEmpty()) primary.genres else en.genres,
            posterPath = primary.posterPath ?: en.posterPath,
            backdropPath = primary.backdropPath ?: en.backdropPath,
            people = if (primary.people.isNotEmpty()) primary.people else en.people,
            seasons = if (mergedSeasons.isNotEmpty()) mergedSeasons else en.seasons,
        )
    }

    private fun needsSeasonFallback(season: TmdbSeasonDetail): Boolean {
        if (season.name.isNullOrBlank()) return true
        return season.episodes.any { ep ->
            ep.overview.isNullOrBlank() || ep.name.isNullOrBlank() || isPlaceholderName(ep.name)
        }
    }

    private fun mergeSeasonFallback(primary: TmdbSeasonDetail, en: TmdbSeasonDetail): TmdbSeasonDetail {
        val enByEp = en.episodes.associateBy { it.episode }
        val mergedEps = primary.episodes.map { ep ->
            val e = enByEp[ep.episode] ?: return@map ep
            val resolvedName = if (ep.name.isNullOrBlank() || isPlaceholderName(ep.name)) {
                e.name?.takeIf { it.isNotBlank() && !isPlaceholderName(it) } ?: ep.name
            } else {
                ep.name
            }
            ep.copy(
                name = resolvedName,
                overview = ep.overview?.takeIf { it.isNotBlank() } ?: e.overview,
                stillPath = ep.stillPath ?: e.stillPath,
                airDate = ep.airDate ?: e.airDate,
                runtimeMin = ep.runtimeMin ?: e.runtimeMin,
            )
        }
        return primary.copy(
            name = primary.name?.takeIf { it.isNotBlank() } ?: en.name,
            posterPath = primary.posterPath ?: en.posterPath,
            episodes = mergedEps,
        )
    }

    private fun JsonObject.str(key: String): String? {
        val el = this[key] ?: return null
        val p = runCatching { el.jsonPrimitive }.getOrNull() ?: return null
        if (p.isString) return p.content.trim().takeIf { it.isNotEmpty() }
        val raw = p.content
        return if (raw == "null") null else raw.trim().takeIf { it.isNotEmpty() }
    }

    private fun JsonObject.intVal(key: String): Int? =
        runCatching { this[key]?.jsonPrimitive?.intOrNull }.getOrNull()

    private fun JsonObject.floatVal(key: String): Float? =
        runCatching { this[key]?.jsonPrimitive?.floatOrNull }.getOrNull()

    private fun JsonObject.doubleVal(key: String): Double? =
        runCatching { this[key]?.jsonPrimitive?.doubleOrNull }.getOrNull()

    companion object {
        const val PROVIDER_TMDB = "TMDB"
        const val MAX_CAST_COUNT = 16
        const val REFRESH_MOVIE_MS = 30L * 24 * 60 * 60 * 1000 // 30 days
        const val REFRESH_RETURNING_TV_MS = 7L * 24 * 60 * 60 * 1000 // 7 days
        const val REFRESH_ENDED_TV_MS = 30L * 24 * 60 * 60 * 1000 // 30 days

        private val PLACEHOLDER_EP_NAME_RE = Regex(
            """^(?:第\s*\d+\s*[集话話回期]|Episode\s*\d+)$""",
            RegexOption.IGNORE_CASE,
        )

        internal fun isPlaceholderName(name: String?): Boolean {
            val t = name?.trim().orEmpty()
            return t.isNotEmpty() && PLACEHOLDER_EP_NAME_RE.matches(t)
        }

        internal fun extractYear(dateStr: String?): Int? {
            if (dateStr.isNullOrBlank() || dateStr.length < 4) return null
            return dateStr.substring(0, 4).toIntOrNull()?.takeIf { it in 1850..2150 }
        }

        internal fun roundOneDecimal(value: Float?): Float? {
            if (value == null || !value.isFinite() || value <= 0f) return null
            return (value * 10f).roundToInt() / 10f
        }

        /**
         * Returns the refresh TTL for an existing TMDB title (`09-infuse-home.md`):
         * 30 days for movies and ended series, 7 days for Returning Series / In Production.
         */
        fun refreshTtlMs(title: TitleEntity): Long {
            if (title.kind != TitleKind.SERIES.name) return REFRESH_MOVIE_MS
            val st = title.status?.trim().orEmpty()
            return if (st.equals("Returning Series", ignoreCase = true) ||
                st.equals("In Production", ignoreCase = true)
            ) {
                REFRESH_RETURNING_TV_MS
            } else {
                REFRESH_ENDED_TV_MS
            }
        }

        fun needsRefresh(existing: TitleEntity, nowMs: Long, desiredLanguage: TmdbLanguage): Boolean {
            if (existing.tmdbId.isNullOrBlank()) return false
            if (existing.provider == PROVIDER_TMDB && existing.language.isNotBlank() &&
                !existing.language.equals(desiredLanguage.code, ignoreCase = true)
            ) {
                return true
            }
            return nowMs - existing.fetchedAt >= refreshTtlMs(existing)
        }

        /**
         * Builds a Room [TitleEntity] combining optional `.nfo` + sidecar art with TMDB detail.
         * Priority rule (`09-infuse-home.md` line 193): non-empty `.nfo` fields and sidecar art
         * always win; TMDB backfills every missing field.
         */
        fun buildMergedTitleEntity(
            titleKey: String,
            detail: TmdbWorkDetail,
            nfo: NfoData?,
            sidecarPosterUrl: String?,
            sidecarBackdropUrl: String?,
            fileAddedAt: Long,
            nowMs: Long,
            existing: TitleEntity?,
        ): TitleEntity {
            val hasNfo = nfo?.hasAnyData() == true
            val genresJson = when {
                nfo != null && nfo.genres.isNotEmpty() -> NfoProvider.encodeGenresJson(nfo.genres)
                detail.genres.isNotEmpty() -> NfoProvider.encodeGenresJson(detail.genres)
                else -> existing?.genres ?: "[]"
            }
            val addedAt = if (existing != null) minOf(existing.addedAt, fileAddedAt) else fileAddedAt
            val lastAddedAt = if (existing != null) maxOf(existing.lastAddedAt, fileAddedAt) else fileAddedAt
            return TitleEntity(
                titleKey = titleKey,
                kind = detail.kind.name,
                tmdbId = detail.id,
                imdbId = nfo?.imdbId ?: detail.imdbId ?: existing?.imdbId,
                title = nfo?.title?.takeIf { it.isNotBlank() }
                    ?: detail.title.takeIf { it.isNotBlank() }
                    ?: existing?.title.orEmpty(),
                originalTitle = nfo?.originalTitle ?: detail.originalTitle ?: existing?.originalTitle,
                year = nfo?.year ?: detail.year ?: existing?.year,
                overview = nfo?.plot?.takeIf { it.isNotBlank() }
                    ?: detail.overview?.takeIf { it.isNotBlank() }
                    ?: existing?.overview,
                rating = nfo?.rating ?: detail.rating ?: existing?.rating,
                voteCount = nfo?.voteCount ?: detail.voteCount ?: existing?.voteCount,
                runtimeMin = nfo?.runtimeMin ?: detail.runtimeMin ?: existing?.runtimeMin,
                genres = genresJson,
                posterUrl = sidecarPosterUrl ?: detail.posterPath ?: existing?.posterUrl,
                backdropUrl = sidecarBackdropUrl ?: detail.backdropPath ?: existing?.backdropUrl,
                status = detail.status ?: existing?.status,
                seasonCount = detail.seasonCount ?: existing?.seasonCount,
                language = detail.language,
                provider = if (hasNfo) NfoProvider.PROVIDER_NFO else PROVIDER_TMDB,
                fetchedAt = nowMs,
                addedAt = addedAt,
                lastAddedAt = lastAddedAt,
            )
        }

        fun buildPeopleEntities(titleKey: String, detail: TmdbWorkDetail, nfo: NfoData?): List<TitlePersonEntity> {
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
                    profileUrl = p.profilePath,
                    personId = p.personId,
                )
            }
        }

        fun buildSeasonEntities(
            titleKey: String,
            detail: TmdbWorkDetail,
            sidecarSeasonPosters: Map<Int, String> = emptyMap(),
        ): List<TitleSeasonEntity> = detail.seasons.map { s ->
            TitleSeasonEntity(
                titleKey = titleKey,
                season = s.seasonNumber,
                name = s.name,
                posterUrl = sidecarSeasonPosters[s.seasonNumber] ?: s.posterPath,
                episodeCount = s.episodeCount,
            )
        }

        fun buildEpisodeEntity(
            titleKey: String,
            season: Int,
            episode: Int,
            tmdbEpisode: TmdbEpisodeDetail?,
            epNfo: NfoData?,
            sidecarStillUrl: String?,
        ): TitleEpisodeEntity? {
            val nfo = epNfo?.takeIf { it.kind == NfoKind.EPISODE || it.hasAnyData() }
            val name = nfo?.title?.takeIf { it.isNotBlank() } ?: tmdbEpisode?.name
            val overview = nfo?.plot?.takeIf { it.isNotBlank() } ?: tmdbEpisode?.overview
            val still = sidecarStillUrl ?: tmdbEpisode?.stillPath
            val airDate = nfo?.premiered ?: tmdbEpisode?.airDate
            val runtimeMin = nfo?.runtimeMin ?: tmdbEpisode?.runtimeMin
            if (name == null && overview == null && still == null && airDate == null && runtimeMin == null) {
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
                runtimeMin = runtimeMin,
            )
        }
    }
}
