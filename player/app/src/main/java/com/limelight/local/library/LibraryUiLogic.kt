package com.limelight.local.library

import com.limelight.local.media.WatchProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import java.util.Locale
import kotlin.math.abs

/**
 * Pure-Kotlin presentation & selection rules for the merged P4 Library and Movie/Series Detail
 * screens (`docs/specs/09-infuse-home.md` P4, `design-opus/ux-spec.md` §3.2–§3.4, §5.1).
 *
 * Kept completely free of Compose/Android UI dependencies so every priority rule, boundary case,
 * and deduplication contract is verified directly on JVM.
 */

enum class LibraryTab(val prefValue: String) {
    MOVIES("movies"),
    SERIES("series"),
    OTHER("other"),
    SOURCES("sources");

    companion object {
        fun fromPref(raw: String?): LibraryTab =
            entries.firstOrNull { it.prefValue == raw } ?: MOVIES
    }
}

enum class LibrarySortOrder(val prefValue: String) {
    RECENT_ADDED("recent"),
    NAME("name"),
    YEAR("year"),
    RATING("rating");

    companion object {
        fun fromPref(raw: String?): LibrarySortOrder =
            entries.firstOrNull { it.prefValue == raw } ?: RECENT_ADDED

        fun supportedFor(tab: LibraryTab): List<LibrarySortOrder> = when (tab) {
            LibraryTab.OTHER -> listOf(RECENT_ADDED, NAME, YEAR)
            LibraryTab.MOVIES, LibraryTab.SERIES, LibraryTab.SOURCES -> entries
        }
    }
}

/**
 * Deterministic generated-poster palette (`09-infuse-home.md` §5.1, `ux-spec.md` §3.10.4):
 * 8 dark tints picked from `titleKey` (or file key for other videos) hash so the same item always
 * keeps the same calm dark color across sessions and never flashes between colors.
 */
object GeneratedPosterSpec {
    val TINT_HEXES: List<Long> = listOf(
        0xFF2A3038L,
        0xFF33292FL,
        0xFF2A332EL,
        0xFF363028L,
        0xFF2B2F3BL,
        0xFF352A2AL,
        0xFF2E3328L,
        0xFF28323AL,
    )

    fun tintColorHex(seedKey: String): Long =
        TINT_HEXES[Math.floorMod(seedKey.hashCode(), TINT_HEXES.size)]

    /** Extracts the single background watermark glyph (first letter/digit/CJK code point). */
    fun monogram(title: String): String {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return ""
        var i = 0
        while (i < trimmed.length) {
            val cp = trimmed.codePointAt(i)
            if (Character.isLetterOrDigit(cp)) {
                val s = String(Character.toChars(cp))
                return if (cp in 'a'.code..'z'.code) s.uppercase(Locale.ROOT) else s
            }
            i += Character.charCount(cp)
        }
        val firstCp = trimmed.codePointAt(0)
        return String(Character.toChars(firstCp))
    }
}

/**
 * Lossless serialization of `(sourceId, itemId)` for `title_prefs.preferredFile`.
 * Uses length-prefixed `"<len>:<sourceId>:<itemId>"` so WebDAV paths starting with `/` and
 * plugin IDs containing `:` never collide; also reads legacy `"<sourceId>/<itemId>"`.
 */
object FileKeyCodec {
    fun encode(sourceId: String, itemId: String): String =
        "${sourceId.length}:$sourceId:$itemId"

    fun decode(raw: String?): Pair<String, String>? {
        if (raw.isNullOrEmpty()) return null
        val firstColon = raw.indexOf(':')
        if (firstColon > 0) {
            val len = raw.substring(0, firstColon).toIntOrNull()
            if (len != null && len > 0) {
                val sepIdx = firstColon + 1 + len
                if (sepIdx < raw.length && raw[sepIdx] == ':') {
                    val src = raw.substring(firstColon + 1, sepIdx)
                    val item = raw.substring(sepIdx + 1)
                    if (src.isNotEmpty() && item.isNotEmpty()) {
                        return src to item
                    }
                }
            }
        }
        val slash = raw.indexOf('/')
        if (slash > 0 && slash < raw.length - 1) {
            return raw.substring(0, slash) to raw.substring(slash + 1)
        }
        return null
    }
}

/** Shared watched / resumable rules matching `WatchProgress` (30s start, max(60s, 5%) tail). */
object LibraryWatchState {
    const val SWITCH_DURATION_TOLERANCE = 0.02

    fun isResumable(progress: WatchProgress?): Boolean = progress != null && progress.resumable

    /**
     * Exact spec watched rule (`docs/specs/09-infuse-home.md` §3.11.2 & line 80):
     * watched iff `positionMs >= durationMs` (100% / marked watched), OR
     * `positionMs >= 30 s` AND `remaining < max(60 s, 5%)` (strictly `<`, mutually exclusive with `resumable`).
     */
    fun isWatched(progress: WatchProgress?): Boolean {
        if (progress == null || progress.durationMs <= 0L || progress.positionMs <= 0L) return false
        if (progress.positionMs >= progress.durationMs) return true
        if (progress.positionMs < WatchProgress.MIN_RESUME_MS) return false
        val remaining = (progress.durationMs - progress.positionMs).coerceAtLeast(0L)
        val tailThreshold = maxOf(WatchProgress.MIN_LEFT_MS, progress.durationMs / 20L)
        return remaining < tailThreshold
    }

    fun progressFraction(progress: WatchProgress?): Float {
        if (progress == null || progress.durationMs <= 0L) return 0f
        return (progress.positionMs.toFloat() / progress.durationMs.toFloat()).coerceIn(0f, 1f)
    }

    fun fallbackDurationMsForMarkWatched(file: LibraryFileEntity, titleRuntimeMin: Int? = null): Long =
        file.durationMs?.takeIf { it > 0L }
            ?: titleRuntimeMin?.takeIf { it > 0 }?.let { it * 60_000L }
            ?: DEFAULT_MARK_WATCHED_DURATION_MS

    private const val DEFAULT_MARK_WATCHED_DURATION_MS = 3_600_000L
}

/**
 * Movie multi-version ordering, default version selection, offline fallback selection, and the
 * `< 2%` duration carry-over rule when switching versions (`09-infuse-home.md` §3.3).
 */
object LibraryVersionSelector {

    fun sortVersions(
        files: List<LibraryFileEntity>,
        sourceOrder: List<String>,
        unavailableSourceIds: Set<String> = emptySet(),
    ): List<LibraryFileEntity> {
        val rankBySource = sourceOrder.withIndex().associate { it.value to it.index }
        return files.sortedWith(
            compareBy<LibraryFileEntity>(
                { if (it.sourceId in unavailableSourceIds) 1 else 0 },
                { rankBySource[it.sourceId] ?: Int.MAX_VALUE },
                { it.part ?: Int.MAX_VALUE },
                { -(it.height ?: 0) },
                { -it.sizeBytes },
                { it.fileName.lowercase(Locale.ROOT) },
                { it.itemId },
            ),
        )
    }

    /**
     * Picks the default movie version in strict spec priority, excluding offline sources whenever
     * at least one reachable version exists (falling back to all versions only when every source
     * is offline so the user still sees the preferred version and gets an inline error on play):
     * 1. User's last explicitly chosen version (`prefs.preferredFile`) if active (and reachable when online copies exist).
     * 2. Most recently watched file (`WatchProgress.updatedAt DESC`).
     * 3. Source order (`sourceOrder`).
     * 4. Highest resolution (`height DESC`, then `sizeBytes DESC`, `part ASC`).
     */
    fun pickDefaultVersion(
        files: List<LibraryFileEntity>,
        prefs: TitlePrefsEntity?,
        progressByFile: Map<Pair<String, String>, WatchProgress>,
        sourceOrder: List<String>,
        unavailableSourceIds: Set<String> = emptySet(),
    ): LibraryFileEntity? {
        if (files.isEmpty()) return null
        val reachable = files.filter { it.sourceId !in unavailableSourceIds }
        val pool = reachable.ifEmpty { files }
        val preferredPair = FileKeyCodec.decode(prefs?.preferredFile)
        if (preferredPair != null) {
            pool.firstOrNull { it.sourceId == preferredPair.first && it.itemId == preferredPair.second }
                ?.let { return it }
        }
        val mostRecentPlayed = pool
            .mapNotNull { f -> progressByFile[f.sourceId to f.itemId]?.let { f to it } }
            .maxWithOrNull(
                compareBy<Pair<LibraryFileEntity, WatchProgress>>(
                    { it.second.updatedAt },
                    { it.first.height ?: 0 },
                    { it.first.sizeBytes },
                ),
            )
            ?.first
        if (mostRecentPlayed != null) return mostRecentPlayed
        return sortVersions(pool, sourceOrder, unavailableSourceIds).first()
    }

    /**
     * Finds the best reachable alternate version when [current] fails to play (§3.3 "这个版本不能播").
     */
    fun pickFallbackVersion(
        current: LibraryFileEntity,
        files: List<LibraryFileEntity>,
        sourceOrder: List<String>,
        unavailableSourceIds: Set<String>,
    ): LibraryFileEntity? = sortVersions(files, sourceOrder)
        .firstOrNull { f ->
            (f.sourceId != current.sourceId || f.itemId != current.itemId) &&
                f.sourceId !in unavailableSourceIds
        }

    /**
     * True iff both versions have known positive durations and their relative duration difference
     * is strictly less than 2% (`abs(d1 - d2) / max(d1, d2) < 0.02`).
     */
    fun areDurationsWithinTwoPercent(
        fromFile: LibraryFileEntity,
        fromProgress: WatchProgress?,
        toFile: LibraryFileEntity,
        toProgress: WatchProgress?,
    ): Boolean {
        val d1 = effectiveDurationMs(fromFile, fromProgress) ?: return false
        val d2 = effectiveDurationMs(toFile, toProgress) ?: return false
        val maxDur = maxOf(d1, d2)
        if (maxDur <= 0L) return false
        return abs(d1 - d2).toDouble() / maxDur.toDouble() < LibraryWatchState.SWITCH_DURATION_TOLERANCE
    }

    /**
     * Computes the playback start position when switching from [fromFile] to [toFile]:
     * - If [fromProgress] is resumable AND durations differ by strictly `< 2%`, carries over
     *   `fromProgress.positionMs` (clamped inside `[0, toDuration - 1s]`).
     * - Otherwise uses [toProgress]'s own resumable position, or `0L` to start from the beginning.
     */
    fun computeSwitchResumePositionMs(
        fromFile: LibraryFileEntity,
        fromProgress: WatchProgress?,
        toFile: LibraryFileEntity,
        toProgress: WatchProgress?,
    ): Long {
        if (fromProgress != null && fromProgress.resumable &&
            areDurationsWithinTwoPercent(fromFile, fromProgress, toFile, toProgress)
        ) {
            val targetDur = effectiveDurationMs(toFile, toProgress)
            if (targetDur != null && targetDur > 0L) {
                return fromProgress.positionMs.coerceIn(0L, (targetDur - 1_000L).coerceAtLeast(0L))
            }
            return fromProgress.positionMs.coerceAtLeast(0L)
        }
        return if (toProgress != null && toProgress.resumable) toProgress.positionMs else 0L
    }

    private fun effectiveDurationMs(file: LibraryFileEntity, progress: WatchProgress?): Long? =
        file.durationMs?.takeIf { it > 0L } ?: progress?.durationMs?.takeIf { it > 0L }
}

/** One source participating in a merged series (`series.html#source`). */
data class SeriesSourceSummary(
    val sourceId: String,
    val seasonNumbers: List<Int>,
    val uniqueEpisodeCount: Int,
    val maxHeight: Int?,
    val isReachable: Boolean,
)

/** One owned episode inside a merged series season. */
data class ResolvedEpisode(
    val seasonNumber: Int,
    val episodeNumber: Int,
    val episodeEnd: Int?,
    val file: LibraryFileEntity,
    val meta: TitleEpisodeEntity?,
    val progress: WatchProgress?,
    val isWatched: Boolean,
    val isResumable: Boolean,
    val alternateFiles: List<LibraryFileEntity>,
    val unnumberedIndex: Int? = null,
) {
    val stableKey: String
        get() = if (unnumberedIndex != null) {
            "s${seasonNumber}u$unnumberedIndex:${file.sourceId}:${file.itemId}"
        } else {
            "s${seasonNumber}e$episodeNumber:${file.sourceId}:${file.itemId}"
        }
}

/** One season that has at least one owned episode. */
data class ResolvedSeason(
    val seasonNumber: Int,
    val name: String?,
    val episodes: List<ResolvedEpisode>,
    val tmdbEpisodeCount: Int?,
) {
    val ownedCount: Int get() = episodes.size
}

enum class SeriesTargetAction { RESUME, PLAY_NEXT, PLAY_FIRST }

data class ResolvedSeriesTarget(
    val action: SeriesTargetAction,
    val seasonNumber: Int,
    val episode: ResolvedEpisode,
    val resumePositionMs: Long,
)

data class ResolvedSeriesState(
    val availableSources: List<SeriesSourceSummary>,
    val effectivePreferredSourceId: String?,
    val seasons: List<ResolvedSeason>,
    val initialSeasonNumber: Int?,
    val primaryTarget: ResolvedSeriesTarget?,
) {
    val hasMultipleSources: Boolean get() = availableSources.size > 1

    fun season(seasonNumber: Int): ResolvedSeason? =
        seasons.firstOrNull { it.seasonNumber == seasonNumber }

    /**
     * One-shot horizontal auto-scroll index for [seasonNumber]: positions the next/resumable
     * episode at index 1 so 1 watched episode peeks in from the left (`series.html`).
     */
    fun initialScrollIndexFor(seasonNumber: Int): Int {
        val s = season(seasonNumber) ?: return 0
        if (s.episodes.isEmpty()) return 0
        val targetIdx = if (primaryTarget != null && primaryTarget.seasonNumber == seasonNumber) {
            s.episodes.indexOfFirst { it.stableKey == primaryTarget.episode.stableKey }
        } else {
            val resumableIdx = s.episodes.indexOfFirst { it.isResumable }
            if (resumableIdx >= 0) {
                resumableIdx
            } else {
                val lastWatchedIdx = s.episodes.indexOfLast { it.isWatched }
                when {
                    lastWatchedIdx in 0 until s.episodes.lastIndex -> lastWatchedIdx + 1
                    else -> 0
                }
            }
        }
        return if (targetIdx > 0) targetIdx - 1 else 0
    }
}

/**
 * Resolves a multi-source series from Room rows ONLY (`09-infuse-home.md` §3.4 & `series.html`):
 * - Regular seasons ascending (`1, 2, ...`), Specials (`season == 0`) last.
 * - Only owned episodes appear; missing episodes are filled from other sources automatically.
 * - Preferred source wins when it owns the episode; within one source, highest resolution wins.
 * - Primary CTA resumes the latest in-progress episode, or advances to the next owned regular
 *   episode after the latest watched regular episode (never rolling automatically into Specials).
 */
object LibrarySeriesResolver {

    fun resolve(
        files: List<LibraryFileEntity>,
        seasonsMeta: List<TitleSeasonEntity>,
        episodesMeta: List<TitleEpisodeEntity>,
        prefs: TitlePrefsEntity?,
        progressByFile: Map<Pair<String, String>, WatchProgress>,
        sourceOrder: List<String>,
        unavailableSourceIds: Set<String> = emptySet(),
    ): ResolvedSeriesState {
        if (files.isEmpty()) {
            return ResolvedSeriesState(
                availableSources = emptyList(),
                effectivePreferredSourceId = null,
                seasons = emptyList(),
                initialSeasonNumber = null,
                primaryTarget = null,
            )
        }

        val rankBySource = sourceOrder.withIndex().associate { it.value to it.index }
        val seasonComparator = Comparator<Int> { a, b ->
            when {
                a == b -> 0
                a == 0 -> 1
                b == 0 -> -1
                else -> a.compareTo(b)
            }
        }

        val bySource = files.groupBy { it.sourceId }
        val sortedSourceIds = bySource.keys.sortedWith(
            compareBy<String>({ rankBySource[it] ?: Int.MAX_VALUE }, { it }),
        )
        val availableSources = sortedSourceIds.map { sid ->
            val srcFiles = bySource[sid].orEmpty()
            val seasonNums = srcFiles.map { it.season ?: 1 }.distinct().sortedWith(seasonComparator)
            val numberedSlots = srcFiles.filter { (it.episode ?: 0) > 0 }
                .map { (it.season ?: 1) to it.episode!! }
                .distinct()
                .size
            val unnumberedCount = srcFiles.count { (it.episode ?: 0) <= 0 }
            val maxHeight = srcFiles.mapNotNull { it.height?.takeIf { h -> h > 0 } }.maxOrNull()
            SeriesSourceSummary(
                sourceId = sid,
                seasonNumbers = seasonNums,
                uniqueEpisodeCount = numberedSlots + unnumberedCount,
                maxHeight = maxHeight,
                isReachable = sid !in unavailableSourceIds,
            )
        }

        // Prefer reachable preferred source -> any reachable source -> preferred offline -> first offline
        val prefSourceId = prefs?.preferredSourceId
        val effectivePreferredSourceId = availableSources
            .firstOrNull { it.sourceId == prefSourceId && it.isReachable }?.sourceId
            ?: availableSources.firstOrNull { it.isReachable }?.sourceId
            ?: availableSources.firstOrNull { it.sourceId == prefSourceId }?.sourceId
            ?: availableSources.firstOrNull()?.sourceId

        val seasonMetaByNum = seasonsMeta.associateBy { it.season }
        val epMetaByKey = episodesMeta.associateBy { it.season to it.episode }

        val groupedBySeason = files.groupBy { it.season ?: 1 }
        val sortedSeasonNumbers = groupedBySeason.keys.sortedWith(seasonComparator)

        val resolvedSeasons = sortedSeasonNumbers.map { seasonNum ->
            val seasonFiles = groupedBySeason[seasonNum].orEmpty()
            val numberedFiles = seasonFiles.filter { (it.episode ?: 0) > 0 }
            val unnumberedFiles = seasonFiles.filter { (it.episode ?: 0) <= 0 }
                .sortedWith(
                    compareBy<LibraryFileEntity>(
                        { if (it.sourceId in unavailableSourceIds) 1 else 0 },
                        { it.fileName.lowercase(Locale.ROOT) },
                        { it.itemId },
                    ),
                )

            val byEp = numberedFiles.groupBy { it.episode!! }
            val sortedEpNums = byEp.keys.sorted()
            val episodes = ArrayList<ResolvedEpisode>(sortedEpNums.size + unnumberedFiles.size)
            for (epNum in sortedEpNums) {
                val candidates = byEp[epNum].orEmpty()
                val chosen = chooseEpisodeFile(candidates, effectivePreferredSourceId, rankBySource, unavailableSourceIds)
                val alternates = candidates.filter { it !== chosen }
                val ownProgress = progressByFile[chosen.sourceId to chosen.itemId]
                val effectiveProgress = ownProgress ?: candidates
                    .mapNotNull { f -> progressByFile[f.sourceId to f.itemId]?.let { f to it } }
                    .maxByOrNull { it.second.updatedAt }
                    ?.let { (altFile, altProg) ->
                        if (LibraryWatchState.isWatched(altProg)) {
                            altProg
                        } else if (altProg.resumable &&
                            LibraryVersionSelector.areDurationsWithinTwoPercent(altFile, altProg, chosen, null)
                        ) {
                            altProg
                        } else {
                            null
                        }
                    }
                episodes += ResolvedEpisode(
                    seasonNumber = seasonNum,
                    episodeNumber = epNum,
                    episodeEnd = chosen.episodeEnd,
                    file = chosen,
                    meta = epMetaByKey[seasonNum to epNum],
                    progress = effectiveProgress,
                    isWatched = LibraryWatchState.isWatched(effectiveProgress),
                    isResumable = LibraryWatchState.isResumable(effectiveProgress),
                    alternateFiles = alternates,
                    unnumberedIndex = null,
                )
            }
            // Keep unnumbered files as distinct cards sorted by filename instead of collapsing them into ep 0.
            unnumberedFiles.forEachIndexed { idx, file ->
                val prog = progressByFile[file.sourceId to file.itemId]
                episodes += ResolvedEpisode(
                    seasonNumber = seasonNum,
                    episodeNumber = 0,
                    episodeEnd = null,
                    file = file,
                    meta = null,
                    progress = prog,
                    isWatched = LibraryWatchState.isWatched(prog),
                    isResumable = LibraryWatchState.isResumable(prog),
                    alternateFiles = emptyList(),
                    unnumberedIndex = idx,
                )
            }
            val meta = seasonMetaByNum[seasonNum]
            val tmdbTotal = meta?.episodeCount?.takeIf { it > 0 && it >= episodes.size }
            ResolvedSeason(
                seasonNumber = seasonNum,
                name = meta?.name?.takeIf { it.isNotBlank() },
                episodes = episodes,
                tmdbEpisodeCount = tmdbTotal,
            )
        }

        val regularSeasons = resolvedSeasons.filter { it.seasonNumber > 0 }
        val targetPool = regularSeasons.ifEmpty { resolvedSeasons }
        val primaryTarget = pickPrimaryTarget(targetPool)
        val initialSeason = primaryTarget?.seasonNumber
            ?: targetPool.firstOrNull()?.seasonNumber

        return ResolvedSeriesState(
            availableSources = availableSources,
            effectivePreferredSourceId = effectivePreferredSourceId,
            seasons = resolvedSeasons,
            initialSeasonNumber = initialSeason,
            primaryTarget = primaryTarget,
        )
    }

    private fun chooseEpisodeFile(
        candidates: List<LibraryFileEntity>,
        preferredSourceId: String?,
        rankBySource: Map<String, Int>,
        unavailableSourceIds: Set<String>,
    ): LibraryFileEntity {
        return candidates.sortedWith(
            compareBy<LibraryFileEntity>(
                { if (it.sourceId in unavailableSourceIds) 1 else 0 },
                { if (it.sourceId == preferredSourceId) 0 else 1 },
                { rankBySource[it.sourceId] ?: Int.MAX_VALUE },
                { -(it.height ?: 0) },
                { -it.sizeBytes },
                { it.fileName.lowercase(Locale.ROOT) },
                { it.itemId },
            ),
        ).first()
    }

    private fun pickPrimaryTarget(seasons: List<ResolvedSeason>): ResolvedSeriesTarget? {
        val flat = seasons.flatMap { s -> s.episodes.map { s.seasonNumber to it } }
        if (flat.isEmpty()) return null

        // Most recently interacted episode across regular seasons (resume or advance to next)
        val latestWithProgress = flat
            .filter { (_, ep) -> ep.progress != null }
            .maxByOrNull { (_, ep) -> ep.progress!!.updatedAt }

        if (latestWithProgress != null) {
            val (sNum, ep) = latestWithProgress
            val prog = ep.progress!!
            if (ep.isResumable) {
                return ResolvedSeriesTarget(
                    action = SeriesTargetAction.RESUME,
                    seasonNumber = sNum,
                    episode = ep,
                    resumePositionMs = prog.positionMs,
                )
            }
            if (ep.isWatched) {
                val idx = flat.indexOfFirst { (sn, e) ->
                    sn == sNum && e.stableKey == ep.stableKey
                }
                if (idx >= 0 && idx < flat.lastIndex) {
                    val (nextSeason, nextEp) = flat[idx + 1]
                    return ResolvedSeriesTarget(
                        action = if (nextEp.isResumable) SeriesTargetAction.RESUME else SeriesTargetAction.PLAY_NEXT,
                        seasonNumber = nextSeason,
                        episode = nextEp,
                        resumePositionMs = if (nextEp.isResumable) nextEp.progress!!.positionMs else 0L,
                    )
                }
            }
        }

        // Fall back to first resumable episode if any, else first episode of first season
        flat.firstOrNull { (_, ep) -> ep.isResumable }?.let { (sNum, ep) ->
            return ResolvedSeriesTarget(
                action = SeriesTargetAction.RESUME,
                seasonNumber = sNum,
                episode = ep,
                resumePositionMs = ep.progress!!.positionMs,
            )
        }
        val (firstSeason, firstEp) = flat.first()
        return ResolvedSeriesTarget(
            action = SeriesTargetAction.PLAY_FIRST,
            seasonNumber = firstSeason,
            episode = firstEp,
            resumePositionMs = 0L,
        )
    }
}

/** Confidence badge threshold (`09-infuse-home.md` §3.10.2: `0.60 <= confidence < 0.85` & unlocked & not USER). */
object LibraryConfidence {
    const val MIN_MATCH_CONFIDENCE = 0.60f
    const val HIGH_CONFIDENCE = 0.85f

    fun isLowConfidence(file: LibraryFileEntity): Boolean =
        !file.locked &&
            file.matchSource != MatchSource.USER.name &&
            file.matchState == MatchState.MATCHED.name &&
            file.confidence >= MIN_MATCH_CONFIDENCE &&
            file.confidence < HIGH_CONFIDENCE

    fun anyLowConfidence(files: List<LibraryFileEntity>): Boolean =
        files.any(::isLowConfidence)
}

/** Rating visibility rule (`09-infuse-home.md`: hide rating when `< 20` votes). */
object LibraryRating {
    const val MIN_VOTE_COUNT = 20

    fun displayRating(title: TitleEntity): Float? =
        displayRating(title.rating, title.voteCount, title.provider)

    fun displayRating(rating: Float?, voteCount: Int?, provider: String? = null): Float? {
        val r = rating?.takeIf { it > 0f } ?: return null
        if (voteCount != null && voteCount < MIN_VOTE_COUNT) return null
        if (provider == "tmdb" && voteCount == null) return null
        return r
    }
}

/** Deduplication helpers guaranteeing unique LazyGrid/LazyRow keys. */
object LibraryGridDeduplicator {
    fun deduplicateTitles(rows: List<LibraryTitleCardRow>): List<LibraryTitleCardRow> =
        rows.distinctBy { it.titleKey }

    fun deduplicateOtherVideos(rows: List<LibraryFileEntity>): List<LibraryFileEntity> =
        rows.distinctBy { "${it.sourceId}\u0000${it.itemId}" }
}

/** Formatting helpers shared across LibraryScreen and LibraryDetailScreen. */
object LibraryFormatting {

    fun parseGenres(genresJson: String?): List<String> {
        if (genresJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(genresJson)
            buildList {
                for (i in 0 until arr.length()) {
                    val g = arr.optString(i).trim()
                    if (g.isNotEmpty()) add(g)
                }
            }
        }.getOrDefault(emptyList())
    }

    fun resolutionLabel(height: Int?): String? = when {
        height == null || height <= 0 -> null
        height >= 2000 -> "4K"
        height >= 1400 -> "1440p"
        height >= 1000 -> "1080p"
        height >= 700 -> "720p"
        height >= 450 -> "480p"
        else -> "${height}p"
    }

    fun fileSizeLabel(sizeBytes: Long): String? {
        if (sizeBytes <= 0L) return null
        val gb = sizeBytes / 1_000_000_000.0
        if (gb >= 1.0) {
            return String.format(Locale.ROOT, "%.1f GB", gb)
        }
        val mb = sizeBytes / 1_000_000.0
        if (mb >= 1.0) {
            return String.format(Locale.ROOT, "%.0f MB", mb)
        }
        val kb = sizeBytes / 1_000.0
        return String.format(Locale.ROOT, "%.0f KB", kb.coerceAtLeast(1.0))
    }

    fun formatTimestampHms(positionMs: Long): String {
        val totalSec = (positionMs / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.ROOT, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.ROOT, "%d:%02d", mins, secs)
        }
    }

    /** Formats a human-readable season range like `"第 1–3 季"` / `"第 1 季"`. */
    fun seasonRangeCompact(seasonNumbers: List<Int>): Pair<Int, Int>? {
        val regular = seasonNumbers.filter { it > 0 }.sorted()
        if (regular.isEmpty()) return null
        return regular.first() to regular.last()
    }
}

/**
 * Bounded live-refresh windowing & non-shuffling merge (`ux-spec.md` §3.11.4):
 * - Limits live scan refreshes to at most `HEAD_REFRESH_LIMIT + VISIBLE_WINDOW_SIZE` (<= 120) rows
 *   even when a 20,000-row library is scrolled deep into the grid.
 * - Updates existing keys IN PLACE (poster/metadata changes never move cards).
 * - Prepends newly discovered keys strictly at index 0 (never inserts mid-row or shuffles).
 */
data class LiveMergeResult<T>(
    val inPlaceUpdated: List<T>,
    val withHeadPrepended: List<T>,
    val removedKeys: Set<String> = emptySet(),
    val newHeadItems: List<T> = emptyList(),
    val slotReplacements: Map<String, T> = emptyMap(),
    val hasStructuralChange: Boolean,
)

object LibraryGridWindowMerger {
    const val PAGE_SIZE = 120
    const val OTHER_PAGE_SIZE = 80
    const val HEAD_REFRESH_LIMIT = 60
    const val VISIBLE_WINDOW_SIZE = 60
    const val VISIBLE_BUFFER = 12
    const val LIVE_REFRESH_THROTTLE_MS = 1_000L
    const val RAY_LEAVE_COMMIT_DELAY_MS = 300L
    const val MAX_DUPLICATE_SKIP_PAGES = 5

    fun computeRefreshWindows(
        firstVisibleIndex: Int,
        loadedCount: Int,
        includeHead: Boolean,
    ): List<IntRange> {
        if (loadedCount <= 0) {
            return listOf(0 until HEAD_REFRESH_LIMIT)
        }
        val visStart = (firstVisibleIndex - VISIBLE_BUFFER).coerceAtLeast(0)
        val visEnd = visStart + VISIBLE_WINDOW_SIZE
        if (!includeHead || visStart < HEAD_REFRESH_LIMIT) {
            val start = if (includeHead) 0 else visStart
            val end = maxOf(if (includeHead) HEAD_REFRESH_LIMIT else 0, visEnd)
                .coerceAtMost(start + HEAD_REFRESH_LIMIT + VISIBLE_WINDOW_SIZE)
            return listOf(start until end)
        }
        return listOf(0 until HEAD_REFRESH_LIMIT, visStart until visEnd)
    }

    fun <T> mergeLiveRefresh(
        current: List<T>,
        headRows: List<T>,
        visibleRows: List<T>,
        keyOf: (T) -> String,
        windowSlices: List<Pair<IntRange, List<T>>> = emptyList(),
    ): LiveMergeResult<T> {
        if (current.isEmpty()) {
            val initial = (headRows + visibleRows).distinctBy(keyOf)
            return LiveMergeResult(
                inPlaceUpdated = initial,
                withHeadPrepended = initial,
                newHeadItems = initial,
                hasStructuralChange = initial.isNotEmpty(),
            )
        }
        val updatesByKey = HashMap<String, T>(headRows.size + visibleRows.size)
        for (row in visibleRows) updatesByKey[keyOf(row)] = row
        for (row in headRows) updatesByKey[keyOf(row)] = row
        for ((_, slice) in windowSlices) {
            for (row in slice) updatesByKey.putIfAbsent(keyOf(row), row)
        }

        val existingKeys = HashSet<String>(current.size * 2)
        val inPlace = ArrayList<T>(current.size)
        for (item in current) {
            val k = keyOf(item)
            existingKeys.add(k)
            inPlace.add(updatesByKey[k] ?: item)
        }

        val newFromHead = ArrayList<T>()
        val seenNew = HashSet<String>()
        for (row in headRows) {
            val k = keyOf(row)
            if (k !in existingKeys && seenNew.add(k)) {
                newFromHead.add(row)
            }
        }
        val newFromVisible = ArrayList<T>()
        for (row in visibleRows) {
            val k = keyOf(row)
            if (k !in existingKeys && seenNew.add(k)) {
                newFromVisible.add(row)
            }
        }

        // Detect keys that genuinely disappeared / migrated (e.g. `file:...` -> `tmdb:movie:N`) inside
        // queried windows, leaving a shift margin so existing rows pushed past a window boundary are kept.
        val removedKeys = LinkedHashSet<String>()
        val slotReplacements = LinkedHashMap<String, T>()
        val claimedReplacementKeys = HashSet<String>()
        for ((win, slice) in windowSlices) {
            val winCapacity = win.last - win.first + 1
            val sliceReachedEnd = slice.size < winCapacity
            val newInSlice = slice.count { keyOf(it) !in existingKeys }
            val shiftMargin = maxOf(newFromHead.size, newInSlice)
            val endIdx = minOf(win.last, current.lastIndex)
            for (idx in win.first..endIdx) {
                val oldKey = keyOf(current[idx])
                if (oldKey !in updatesByKey && (sliceReachedEnd || idx + shiftMargin <= win.last)) {
                    removedKeys.add(oldKey)
                    val rel = idx - win.first
                    if (rel in slice.indices) {
                        val candidate = slice[rel]
                        val ck = keyOf(candidate)
                        if (ck !in existingKeys && claimedReplacementKeys.add(ck)) {
                            slotReplacements[oldKey] = candidate
                        }
                    }
                }
            }
        }

        val placedKeys = HashSet<String>(inPlace.size * 2)
        val body = ArrayList<T>(inPlace.size)
        for (item in inPlace) {
            val k = keyOf(item)
            val repl = slotReplacements[k]
            if (repl != null) {
                val rk = keyOf(repl)
                if (placedKeys.add(rk)) body.add(repl)
            } else if (k !in removedKeys) {
                if (placedKeys.add(k)) body.add(item)
            }
        }

        val prepended = ArrayList<T>()
        for (row in newFromHead) {
            if (placedKeys.add(keyOf(row))) prepended.add(row)
        }
        if (removedKeys.isNotEmpty() || newFromHead.isEmpty()) {
            for (row in newFromVisible) {
                if (placedKeys.add(keyOf(row))) prepended.add(row)
            }
        }

        val combined = if (prepended.isEmpty()) body else prepended + body
        val hasStructuralChange = prepended.isNotEmpty() || removedKeys.isNotEmpty() || slotReplacements.isNotEmpty()
        return LiveMergeResult(
            inPlaceUpdated = inPlace,
            withHeadPrepended = combined,
            removedKeys = removedKeys,
            newHeadItems = prepended,
            slotReplacements = slotReplacements,
            hasStructuralChange = hasStructuralChange,
        )
    }
}

/**
 * Ray-hover and scroll-position stability controller for merged library grids (`ux-spec.md` §3.11.4):
 * - While the controller ray hovers over the grid OR the user has scrolled away from the top
 *   (`isAtTop == false`), in-place poster/title refreshes apply immediately at the same index,
 *   while structural changes (new head items, removed/migrated keys) are buffered so cards never
 *   shift or vanish under the user's pointer.
 * - Once the ray leaves (after [LibraryGridWindowMerger.RAY_LEAVE_COMMIT_DELAY_MS]) AND the user
 *   is back at the top (`isAtTop == true`), calling [flushPending] commits all buffered structural
 *   updates atomically.
 */
class RayBufferedGridController<T>(
    private val keyOf: (T) -> String,
) {
    var displayed: List<T> = emptyList()
        private set
    private var bufferedHeadItems: List<T> = emptyList()
    private val pendingRemovedKeys = LinkedHashSet<String>()
    private val pendingSlotReplacements = LinkedHashMap<String, T>()
    var isHovered: Boolean = false
        private set
    var isAtTop: Boolean = true
        private set

    val bufferedCount: Int
        get() = bufferedHeadItems.size

    private fun canCommitHeadPrepends(): Boolean = !isHovered && isAtTop

    fun reset(items: List<T>): List<T> {
        displayed = items.distinctBy(keyOf)
        bufferedHeadItems = emptyList()
        pendingRemovedKeys.clear()
        pendingSlotReplacements.clear()
        return displayed
    }

    fun appendPage(nextPage: List<T>): List<T> {
        val existing = displayed.mapTo(HashSet(displayed.size * 2), keyOf)
        val extra = nextPage.filter { existing.add(keyOf(it)) }
        if (extra.isNotEmpty()) {
            displayed = displayed + extra
        }
        return displayed
    }

    fun onHoverChanged(hovered: Boolean) {
        isHovered = hovered
    }

    fun onScrollTopChanged(atTop: Boolean) {
        isAtTop = atTop
    }

    fun applyLiveRefresh(
        headRows: List<T>,
        visibleRows: List<T>,
        windowSlices: List<Pair<IntRange, List<T>>> = emptyList(),
    ): List<T> {
        val merged = LibraryGridWindowMerger.mergeLiveRefresh(
            current = displayed,
            headRows = headRows,
            visibleRows = visibleRows,
            keyOf = keyOf,
            windowSlices = windowSlices,
        )
        if (!canCommitHeadPrepends() && displayed.isNotEmpty()) {
            displayed = merged.inPlaceUpdated
            if (merged.hasStructuralChange) {
                val presentNow = HashSet<String>(headRows.size + visibleRows.size)
                for (r in headRows) presentNow.add(keyOf(r))
                for (r in visibleRows) presentNow.add(keyOf(r))
                pendingRemovedKeys.removeAll(presentNow)
                pendingRemovedKeys.addAll(merged.removedKeys)
                for ((oldKey, repl) in merged.slotReplacements) {
                    pendingSlotReplacements[oldKey] = repl
                }
                val existingKeys = displayed.mapTo(HashSet(displayed.size * 2), keyOf)
                val replacementKeys = pendingSlotReplacements.values.mapTo(HashSet(), keyOf)
                val nextBuffered = ArrayList<T>()
                val seen = HashSet<String>()
                for (r in merged.newHeadItems) {
                    val k = keyOf(r)
                    if (k !in existingKeys && k !in replacementKeys && seen.add(k)) nextBuffered.add(r)
                }
                for (r in bufferedHeadItems) {
                    val k = keyOf(r)
                    if (k !in existingKeys && k !in replacementKeys && k !in pendingRemovedKeys && seen.add(k)) {
                        nextBuffered.add(r)
                    }
                }
                bufferedHeadItems = nextBuffered
            }
        } else {
            val existingKeys = merged.withHeadPrepended.mapTo(HashSet(merged.withHeadPrepended.size * 2), keyOf)
            val carryBuffered = bufferedHeadItems.filter {
                val k = keyOf(it)
                k !in existingKeys && k !in merged.removedKeys
            }
            displayed = if (carryBuffered.isEmpty()) {
                merged.withHeadPrepended
            } else {
                val bodyKeys = merged.inPlaceUpdated.mapTo(HashSet(merged.inPlaceUpdated.size * 2), keyOf)
                val freshHead = merged.withHeadPrepended.filter { keyOf(it) !in bodyKeys }
                val body = merged.withHeadPrepended.filter { keyOf(it) in bodyKeys }
                freshHead + carryBuffered + body
            }
            bufferedHeadItems = emptyList()
            pendingRemovedKeys.clear()
            pendingSlotReplacements.clear()
        }
        return displayed
    }

    fun hasPendingBuffer(): Boolean =
        bufferedHeadItems.isNotEmpty() || pendingRemovedKeys.isNotEmpty() || pendingSlotReplacements.isNotEmpty()

    fun flushPending(): List<T> {
        if (!hasPendingBuffer() || !canCommitHeadPrepends()) return displayed
        val placedKeys = HashSet<String>(displayed.size * 2)
        val body = ArrayList<T>(displayed.size)
        for (item in displayed) {
            val k = keyOf(item)
            val repl = pendingSlotReplacements[k]
            if (repl != null) {
                val rk = keyOf(repl)
                if (placedKeys.add(rk)) body.add(repl)
            } else if (k !in pendingRemovedKeys) {
                if (placedKeys.add(k)) body.add(item)
            }
        }
        val toPrepend = ArrayList<T>()
        for (r in bufferedHeadItems) {
            if (placedKeys.add(keyOf(r))) toPrepend.add(r)
        }
        bufferedHeadItems = emptyList()
        pendingRemovedKeys.clear()
        pendingSlotReplacements.clear()
        displayed = if (toPrepend.isEmpty()) body else toPrepend + body
        return displayed
    }
}

/** Immutable UI snapshot produced by [LibraryPaginatedFeed]. */
data class PaginatedFeedSnapshot<T>(
    val items: List<T> = emptyList(),
    val loadedOnce: Boolean = false,
    val loadError: Throwable? = null,
    val loadMoreError: Throwable? = null,
    val loadingMore: Boolean = false,
    val hasMore: Boolean = true,
    val latestTotalCount: Int? = null,
)

/**
 * State machine backing `PaginatedTitlesTab` and `PaginatedOtherVideosTab`:
 * - Initial page load runs to completion and is NEVER cancelled by incoming Room count emissions
 *   (preventing stuck skeletons); failures transition `loadedOnce = true` with retryable `loadError`.
 * - Marks a throttled refresh dirty on EVERY Room invalidation (including same-count key migrations
 *   like `file:...` -> `tmdb:movie:N` and poster/title updates), while deduplicating count changes
 *   strictly for `hasMore` recalculation.
 * - Throttles live scan writes with a true leading+trailing interval (`>= throttleMs`) coalescing
 *   bursts via a `CONFLATED` channel (never debounce-starved during continuous writes).
 * - Reloads ONLY bounded windows (`<= 120` rows), coordinates hover / scroll-top structural buffering,
 *   and advances past duplicate-only pages on non-recent sorts with a hard cap to avoid spin loops.
 */
class LibraryPaginatedFeed<T>(
    private val pageSize: Int,
    private val includeHeadOnRefresh: Boolean,
    private val keyOf: (T) -> String,
    private val loadPage: suspend (limit: Int, offset: Int) -> List<T>,
    private val firstVisibleIndexProvider: () -> Int = { 0 },
    private val throttleMs: Long = LibraryGridWindowMerger.LIVE_REFRESH_THROTTLE_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxDuplicateSkipPages: Int = LibraryGridWindowMerger.MAX_DUPLICATE_SKIP_PAGES,
) {
    private val controller = RayBufferedGridController(keyOf)
    private val loadMutex = Mutex()
    private val _state = MutableStateFlow(PaginatedFeedSnapshot<T>())
    val state: StateFlow<PaginatedFeedSnapshot<T>> = _state.asStateFlow()

    private var lastRefreshAtMs: Long = Long.MIN_VALUE / 4
    private var nextQueryOffset: Int = 0

    /**
     * Runs the initial page load and the throttled live-refresh loop for the lifetime of the
     * caller's coroutine scope (e.g., `LaunchedEffect(kind, sourceFilterId, sortOrder, retryToken)`).
     */
    suspend fun run(countFlow: Flow<Int>) = coroutineScope {
        val dirtyChannel = Channel<Unit>(Channel.CONFLATED)

        val countObserver = launch {
            var seenFirst = false
            countFlow.collect { newCount ->
                val prevCount = _state.value.latestTotalCount
                if (prevCount != newCount) {
                    _state.update { s ->
                        val more = if (!s.loadedOnce) {
                            s.hasMore
                        } else {
                            (s.items.size + controller.bufferedCount) < newCount
                        }
                        s.copy(latestTotalCount = newCount, hasMore = more)
                    }
                }
                if (!seenFirst) {
                    seenFirst = true
                    val snap = _state.value
                    if (snap.loadedOnce && snap.loadError == null &&
                        (snap.items.size + controller.bufferedCount) < minOf(pageSize, newCount)
                    ) {
                        dirtyChannel.trySend(Unit)
                    }
                } else {
                    // Every subsequent Room invalidation triggers a throttled refresh, even when totalCount
                    // is unchanged (e.g. TMDB backfill migrated `file:...` -> `tmdb:movie:N` or updated art).
                    dirtyChannel.trySend(Unit)
                }
            }
        }

        try {
            performInitialLoad()
            val afterInit = _state.value
            val latestCount = afterInit.latestTotalCount
            if (afterInit.loadError == null && latestCount != null &&
                (afterInit.items.size + controller.bufferedCount) < minOf(pageSize, latestCount)
            ) {
                dirtyChannel.trySend(Unit)
            }

            for (ignored in dirtyChannel) {
                val elapsed = clockMs() - lastRefreshAtMs
                if (elapsed < throttleMs) {
                    delay(throttleMs - elapsed)
                }
                // Coalesce any invalidations that arrived during the throttle sleep into this refresh
                dirtyChannel.tryReceive()
                performBoundedLiveRefresh()
            }
        } finally {
            countObserver.cancel()
            dirtyChannel.close()
        }
    }

    private suspend fun performInitialLoad() {
        loadMutex.withLock {
            _state.update { it.copy(loadError = null, loadMoreError = null) }
            try {
                val page = loadPage(pageSize, 0)
                val displayed = controller.reset(page)
                nextQueryOffset = page.size
                lastRefreshAtMs = clockMs()
                _state.update { s ->
                    val total = s.latestTotalCount
                    val more = if (total != null) {
                        displayed.size < total
                    } else {
                        page.size >= pageSize
                    }
                    s.copy(
                        items = displayed,
                        loadedOnce = true,
                        loadError = null,
                        loadMoreError = null,
                        hasMore = more,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _state.update { it.copy(loadError = e, loadedOnce = true) }
            }
        }
    }

    private suspend fun performBoundedLiveRefresh() {
        loadMutex.withLock {
            val windows = LibraryGridWindowMerger.computeRefreshWindows(
                firstVisibleIndex = firstVisibleIndexProvider(),
                loadedCount = controller.displayed.size,
                includeHead = includeHeadOnRefresh,
            )
            try {
                var headRows: List<T> = emptyList()
                val visibleRows = ArrayList<T>()
                val windowSlices = ArrayList<Pair<IntRange, List<T>>>(windows.size)
                for (win in windows) {
                    val slice = loadPage(win.last - win.first + 1, win.first)
                    windowSlices += win to slice
                    if (win.first == 0 && includeHeadOnRefresh) {
                        headRows = slice
                    } else {
                        visibleRows += slice
                    }
                }
                val displayed = controller.applyLiveRefresh(headRows, visibleRows, windowSlices)
                nextQueryOffset = maxOf(nextQueryOffset, displayed.size + controller.bufferedCount)
                lastRefreshAtMs = clockMs()
                _state.update { s ->
                    val total = s.latestTotalCount
                    val effectiveLoaded = displayed.size + controller.bufferedCount
                    val more = if (total != null) {
                        effectiveLoaded < total
                    } else {
                        s.hasMore
                    }
                    s.copy(
                        items = displayed,
                        loadedOnce = true,
                        loadError = if (displayed.isNotEmpty()) null else s.loadError,
                        hasMore = more,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                lastRefreshAtMs = clockMs()
                _state.update { s ->
                    if (s.items.isEmpty()) s.copy(loadError = e, loadedOnce = true) else s
                }
            }
        }
    }

    suspend fun loadMore() {
        loadMutex.withLock {
            val s = _state.value
            if (!s.hasMore || s.loadingMore || s.loadMoreError != null || s.items.isEmpty()) return
            val effectiveLoaded = s.items.size + controller.bufferedCount
            val total = s.latestTotalCount
            if (total != null && effectiveLoaded >= total && nextQueryOffset >= total) {
                _state.update { it.copy(hasMore = false) }
                return
            }
            _state.update { it.copy(loadingMore = true) }
            try {
                var offset = maxOf(nextQueryOffset, effectiveLoaded)
                var attempts = 0
                var addedNew = false
                var reachedEnd = false
                var updated = controller.displayed
                val maxAttempts = maxDuplicateSkipPages.coerceAtLeast(1)
                while (attempts < maxAttempts) {
                    attempts++
                    val next = loadPage(pageSize, offset)
                    offset += next.size
                    if (next.isEmpty()) {
                        reachedEnd = true
                        break
                    }
                    val beforeSize = controller.displayed.size
                    updated = controller.appendPage(next)
                    if (updated.size > beforeSize) {
                        addedNew = true
                        if (next.size < pageSize) reachedEnd = true
                        break
                    }
                    if (next.size < pageSize) {
                        reachedEnd = true
                        break
                    }
                }
                nextQueryOffset = offset
                _state.update { cur ->
                    val latestTotal = cur.latestTotalCount
                    val loadedNow = updated.size + controller.bufferedCount
                    val more = when {
                        reachedEnd -> false
                        !addedNew -> false // Hit maxDuplicateSkipPages without finding unseen rows: stop spinning
                        latestTotal != null -> loadedNow < latestTotal && nextQueryOffset < latestTotal
                        else -> true
                    }
                    cur.copy(
                        items = updated,
                        loadingMore = false,
                        loadMoreError = null,
                        hasMore = more,
                    )
                }
            } catch (ce: CancellationException) {
                _state.update { it.copy(loadingMore = false) }
                throw ce
            } catch (e: Exception) {
                _state.update { it.copy(loadingMore = false, loadMoreError = e) }
            }
        }
    }

    fun clearLoadMoreError() {
        _state.update { it.copy(loadMoreError = null) }
    }

    suspend fun updateHoverAndScroll(hovered: Boolean, atTop: Boolean) {
        loadMutex.withLock {
            controller.onHoverChanged(hovered)
            controller.onScrollTopChanged(atTop)
        }
    }

    suspend fun hasPendingBuffer(): Boolean = loadMutex.withLock { controller.hasPendingBuffer() }

    suspend fun flushPendingIfEligible() {
        loadMutex.withLock {
            if (!controller.hasPendingBuffer()) return
            val flushed = controller.flushPending()
            nextQueryOffset = maxOf(nextQueryOffset, flushed.size + controller.bufferedCount)
            _state.update { s ->
                val total = s.latestTotalCount
                val more = if (total != null) {
                    (flushed.size + controller.bufferedCount) < total
                } else {
                    s.hasMore
                }
                s.copy(items = flushed, hasMore = more)
            }
        }
    }
}
