package com.limelight.local.library

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Sidecar file entry (`.nfo` or image) discovered alongside videos in a folder.
 */
data class SidecarEntry(
    val name: String,
    /** Transport path: WebDAV percent-encoded `href` or local absolute filesystem path. */
    val path: String,
    val sizeBytes: Long = 0L,
    val modifiedAt: Long = 0L,
    val etag: String? = null,
) {
    /** Stable cache version discriminator: `etag` if available, else `modifiedAt`. */
    fun versionTag(): String = etag?.takeIf { it.isNotBlank() } ?: modifiedAt.toString()
}

/**
 * Decoded reference to a sidecar artwork image stored in `titles.posterUrl` /
 * `titles.backdropUrl` / `title_seasons.posterUrl` / `title_episodes.stillUrl`.
 */
data class SidecarArtRef(
    val sourceId: String,
    val path: String,
    val version: String,
) {
    /** Spec cache key: `sourceId + path + etag/modifiedAt`. */
    fun cacheKey(): String = "$sourceId:$path:$version"
}

/**
 * Encodes and decodes sidecar artwork locator strings (`sidecar://<sourceId>/<version>/<path>`),
 * keeping them unambiguously distinct from TMDB relative paths (`/abc.jpg`) and `https://` URLs.
 */
object SidecarArtLocator {
    const val SCHEME_PREFIX = "sidecar://"

    fun encode(sourceId: String, entry: SidecarEntry): String =
        encode(sourceId, entry.path, entry.versionTag())

    fun encode(sourceId: String, path: String, version: String): String {
        val encSrc = URLEncoder.encode(sourceId, StandardCharsets.UTF_8.name())
        val encVer = URLEncoder.encode(version, StandardCharsets.UTF_8.name())
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        return "$SCHEME_PREFIX$encSrc/$encVer$cleanPath"
    }

    fun isSidecarUrl(url: String?): Boolean = url != null && url.startsWith(SCHEME_PREFIX)

    fun decode(locator: String?): SidecarArtRef? {
        if (locator == null || !locator.startsWith(SCHEME_PREFIX)) return null
        val rest = locator.substring(SCHEME_PREFIX.length)
        val firstSlash = rest.indexOf('/')
        if (firstSlash <= 0) return null
        val secondSlash = rest.indexOf('/', firstSlash + 1)
        if (secondSlash <= firstSlash + 1) return null
        val src = runCatching {
            URLDecoder.decode(rest.substring(0, firstSlash), StandardCharsets.UTF_8.name())
        }.getOrNull() ?: return null
        val ver = runCatching {
            URLDecoder.decode(rest.substring(firstSlash + 1, secondSlash), StandardCharsets.UTF_8.name())
        }.getOrNull() ?: return null
        val path = rest.substring(secondSlash)
        if (src.isEmpty() || path.isEmpty()) return null
        return SidecarArtRef(sourceId = src, path = path, version = ver)
    }
}

data class MovieSidecars(
    val nfo: SidecarEntry? = null,
    val poster: SidecarEntry? = null,
    val backdrop: SidecarEntry? = null,
)

data class ShowSidecars(
    val tvshowNfo: SidecarEntry? = null,
    val poster: SidecarEntry? = null,
    val backdrop: SidecarEntry? = null,
    /** Season number -> season poster sidecar in the show folder (`season01-poster`, `season-specials-poster`). */
    val seasonPosters: Map<Int, SidecarEntry> = emptyMap(),
)

data class EpisodeSidecars(
    val nfo: SidecarEntry? = null,
    val thumb: SidecarEntry? = null,
)

/**
 * Pure-Kotlin Kodi / tinyMediaManager sidecar file matcher (`docs/specs/09-infuse-home.md`):
 * case-insensitive matching for `.nfo` and `.jpg` / `.jpeg` / `.png` / `.webp` files in
 * the same folder (or parent show folder for episodes inside a season folder).
 */
object SidecarMatcher {

    private val IMAGE_EXT_PRIORITY = listOf("jpg", "jpeg", "png", "webp")
    private val SEASON_POSTER_NUM_RE = Regex("""^season(\d{1,3})-poster$""", RegexOption.IGNORE_CASE)

    fun isImageFile(name: String): Boolean {
        val ext = extensionLower(name) ?: return false
        return ext in IMAGE_EXT_PRIORITY
    }

    fun isNfoFile(name: String): Boolean = extensionLower(name) == "nfo"

    /**
     * Locates movie sidecars in a folder:
     * - `.nfo`: `<stem>.nfo`; falls back to `movie.nfo` when [allowFolderArt] is true (single video
     *   in folder, or multiple versions / CD1+CD2 of the same movie).
     * - poster: `<stem>-poster`, (folder-level `poster`, `folder`, `cover` when [allowFolderArt]), `<stem>`.
     * - backdrop: `<stem>-fanart`, (folder-level `fanart`, `backdrop` when [allowFolderArt]).
     */
    fun findMovieSidecars(
        videoFileName: String,
        siblings: List<SidecarEntry>,
        videoCountInFolder: Int,
        allowFolderArt: Boolean = videoCountInFolder == 1,
    ): MovieSidecars {
        if (siblings.isEmpty()) return MovieSidecars()
        val stem = stemOf(videoFileName)
        val nfo = findExact(siblings, "$stem.nfo")
            ?: if (allowFolderArt) findExact(siblings, "movie.nfo") else null

        val posterCandidates = buildList {
            if (stem.isNotEmpty()) add("$stem-poster")
            if (allowFolderArt) {
                add("poster")
                add("folder")
                add("cover")
            }
            if (stem.isNotEmpty()) add(stem)
        }
        val backdropCandidates = buildList {
            if (stem.isNotEmpty()) add("$stem-fanart")
            if (allowFolderArt) {
                add("fanart")
                add("backdrop")
            }
        }
        return MovieSidecars(
            nfo = nfo,
            poster = findFirstImage(siblings, posterCandidates),
            backdrop = findFirstImage(siblings, backdropCandidates),
        )
    }

    /**
     * Locates show-level sidecars in the show folder (`tvshow.nfo`, `poster`/`folder`/`cover`,
     * `fanart`/`backdrop`, `season01-poster`, `season-specials-poster`).
     */
    fun findShowSidecars(showFolderSiblings: List<SidecarEntry>): ShowSidecars {
        if (showFolderSiblings.isEmpty()) return ShowSidecars()
        val tvshowNfo = findExact(showFolderSiblings, "tvshow.nfo")
        val poster = findFirstImage(showFolderSiblings, listOf("poster", "folder", "cover"))
        val backdrop = findFirstImage(showFolderSiblings, listOf("fanart", "backdrop"))

        val seasonPosters = LinkedHashMap<Int, SidecarEntry>()
        // Group image entries by season number, preferring IMAGE_EXT_PRIORITY order
        val candidatesBySeason = LinkedHashMap<Int, MutableList<SidecarEntry>>()
        for (entry in showFolderSiblings) {
            val ext = extensionLower(entry.name) ?: continue
            if (ext !in IMAGE_EXT_PRIORITY) continue
            val base = stemOf(entry.name).lowercase(Locale.ROOT)
            val seasonNum = when {
                base == "season-specials-poster" -> 0
                else -> SEASON_POSTER_NUM_RE.matchEntire(base)?.groupValues?.get(1)?.toIntOrNull()
            } ?: continue
            candidatesBySeason.getOrPut(seasonNum) { ArrayList() }.add(entry)
        }
        for ((seasonNum, entries) in candidatesBySeason) {
            val best = entries.minByOrNull { e ->
                val idx = IMAGE_EXT_PRIORITY.indexOf(extensionLower(e.name))
                if (idx >= 0) idx else Int.MAX_VALUE
            }
            if (best != null) {
                seasonPosters[seasonNum] = best
            }
        }

        return ShowSidecars(
            tvshowNfo = tvshowNfo,
            poster = poster,
            backdrop = backdrop,
            seasonPosters = seasonPosters,
        )
    }

    /**
     * Locates season poster inside a dedicated season subfolder (`poster` / `folder`).
     */
    fun findSeasonFolderPoster(seasonFolderSiblings: List<SidecarEntry>): SidecarEntry? {
        if (seasonFolderSiblings.isEmpty()) return null
        return findFirstImage(seasonFolderSiblings, listOf("poster", "folder"))
    }

    /**
     * Locates per-episode sidecars (`<videoStem>.nfo`, `<videoStem>-thumb.{ext}`).
     */
    fun findEpisodeSidecars(
        videoFileName: String,
        episodeFolderSiblings: List<SidecarEntry>,
    ): EpisodeSidecars {
        if (episodeFolderSiblings.isEmpty()) return EpisodeSidecars()
        val stem = stemOf(videoFileName)
        if (stem.isEmpty()) return EpisodeSidecars()
        return EpisodeSidecars(
            nfo = findExact(episodeFolderSiblings, "$stem.nfo"),
            thumb = findFirstImage(episodeFolderSiblings, listOf("$stem-thumb")),
        )
    }

    fun stemOf(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) fileName.substring(0, dot) else fileName
    }

    private fun extensionLower(fileName: String): String? {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot >= fileName.length - 1) return null
        return fileName.substring(dot + 1).lowercase(Locale.ROOT)
    }

    private fun findExact(entries: List<SidecarEntry>, targetName: String): SidecarEntry? =
        entries.firstOrNull { it.name.equals(targetName, ignoreCase = true) }

    private fun findFirstImage(entries: List<SidecarEntry>, stemPriority: List<String>): SidecarEntry? {
        for (stem in stemPriority) {
            for (ext in IMAGE_EXT_PRIORITY) {
                val found = findExact(entries, "$stem.$ext")
                if (found != null) return found
            }
        }
        return null
    }
}

/**
 * Converts parsed [NfoData] + discovered sidecar artwork into Room entities for [LibraryScanner].
 *
 * Crew `job` values use standard English keys (`"Director"`, `"Writer"`, ...) for UI localization.
 */
object NfoProvider {

    const val JOB_DIRECTOR = "Director"
    const val PROVIDER_NFO = "NFO"
    const val PROVIDER_FILENAME = "FILENAME"

    private val json = Json

    fun encodeGenresJson(genres: List<String>): String =
        if (genres.isEmpty()) "[]" else json.encodeToString(genres)

    /**
     * Builds a [TitleEntity] from `.nfo` data and/or filename fallback + sidecar artwork,
     * preserving timestamps and non-empty fields from [existing] when updating.
     */
    fun buildTitleEntity(
        titleKey: String,
        kind: TitleKind,
        nfo: NfoData?,
        fallbackTitle: String,
        fallbackYear: Int?,
        posterUrl: String?,
        backdropUrl: String?,
        fileAddedAt: Long,
        nowMs: Long,
        existing: TitleEntity?,
    ): TitleEntity {
        val hasNfoContent = nfo != null && nfo.hasAnyData()
        val resolvedTitle = nfo?.title?.takeIf { it.isNotBlank() }
            ?: existing?.title?.takeIf { it.isNotBlank() && existing.provider != PROVIDER_FILENAME }
            ?: fallbackTitle.ifBlank { existing?.title ?: "" }
        val resolvedGenres = if (nfo != null && nfo.genres.isNotEmpty()) {
            encodeGenresJson(nfo.genres)
        } else {
            existing?.genres ?: "[]"
        }
        val resolvedProvider = when {
            hasNfoContent -> PROVIDER_NFO
            existing != null && existing.provider != PROVIDER_FILENAME -> existing.provider
            else -> PROVIDER_FILENAME
        }
        val addedAt = if (existing != null) minOf(existing.addedAt, fileAddedAt) else fileAddedAt
        val lastAddedAt = if (existing != null) maxOf(existing.lastAddedAt, fileAddedAt) else fileAddedAt

        return TitleEntity(
            titleKey = titleKey,
            kind = kind.name,
            tmdbId = nfo?.tmdbId ?: existing?.tmdbId,
            imdbId = nfo?.imdbId ?: existing?.imdbId,
            title = resolvedTitle,
            originalTitle = nfo?.originalTitle ?: existing?.originalTitle,
            year = nfo?.year ?: existing?.year ?: fallbackYear,
            overview = nfo?.plot ?: existing?.overview,
            rating = nfo?.rating ?: existing?.rating,
            voteCount = nfo?.voteCount ?: existing?.voteCount,
            runtimeMin = nfo?.runtimeMin ?: existing?.runtimeMin,
            genres = resolvedGenres,
            posterUrl = posterUrl ?: existing?.posterUrl,
            backdropUrl = backdropUrl ?: existing?.backdropUrl,
            status = existing?.status,
            seasonCount = existing?.seasonCount,
            language = existing?.language ?: "",
            provider = resolvedProvider,
            fetchedAt = if (hasNfoContent) nowMs else (existing?.fetchedAt ?: nowMs),
            addedAt = addedAt,
            lastAddedAt = lastAddedAt,
        )
    }

    /**
     * Builds ordered [TitlePersonEntity] rows from `.nfo` actors and directors.
     * Directors receive standard English key `job = "Director"`.
     */
    fun buildPeopleEntities(titleKey: String, nfo: NfoData): List<TitlePersonEntity> {
        val out = ArrayList<TitlePersonEntity>(nfo.directors.size + nfo.actors.size)
        var ord = 0
        for (director in nfo.directors) {
            out += TitlePersonEntity(
                titleKey = titleKey,
                ord = ord++,
                name = director,
                role = null,
                job = JOB_DIRECTOR,
                profileUrl = null,
                personId = null,
            )
        }
        for (actor in nfo.actors) {
            out += TitlePersonEntity(
                titleKey = titleKey,
                ord = ord++,
                name = actor.name,
                role = actor.role,
                job = null,
                profileUrl = null,
                personId = null,
            )
        }
        return out
    }

    /**
     * Builds a [TitleEpisodeEntity] from an episode `.nfo` (`<episodedetails>`) and/or sidecar thumb.
     */
    fun buildEpisodeEntity(
        titleKey: String,
        season: Int,
        episode: Int,
        nfo: NfoData?,
        stillUrl: String?,
        existing: TitleEpisodeEntity?,
    ): TitleEpisodeEntity? {
        val epNfo = nfo?.takeIf { it.kind == NfoKind.EPISODE || it.hasAnyData() }
        val name = epNfo?.title ?: existing?.name
        val overview = epNfo?.plot ?: existing?.overview
        val still = stillUrl ?: existing?.stillUrl
        val airDate = epNfo?.premiered ?: existing?.airDate
        val runtimeMin = epNfo?.runtimeMin ?: existing?.runtimeMin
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
