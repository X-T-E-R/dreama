package com.limelight.local.library

import com.limelight.local.media.Artwork
import com.limelight.local.media.Item
import com.limelight.local.media.WatchProgress
import java.util.Locale

enum class UpNextCardKind {
    RESUMABLE,
    NEXT_EPISODE,
}

/** Plugin/unindexed resume item passed from `ContinueWatchingResolver` into [UpNextResolver]. */
data class UpNextPluginEntry(
    val sourceId: String,
    val sourceName: String,
    val item: Item,
    val progress: WatchProgress,
)

/** Unified card rendered in Home's 「接下来看」 row and Hero (`ux-spec.md` §3.1, §3.11.2). */
sealed interface UpNextEntry {
    val stableKey: String
    val sourceId: String
    val itemId: String
    val kind: UpNextCardKind
    val updatedAt: Long

    /** Merged-library movie or series episode (either resumable or next episode of an active series). */
    data class LibraryWork(
        val titleKey: String,
        val title: TitleEntity,
        val file: LibraryFileEntity,
        val episodeMeta: TitleEpisodeEntity?,
        override val kind: UpNextCardKind,
        val seasonNumber: Int?,
        val episodeNumber: Int?,
        val isCrossSeason: Boolean,
        val progress: WatchProgress?,
        override val updatedAt: Long,
    ) : UpNextEntry {
        override val stableKey: String get() = "work:$titleKey"
        override val sourceId: String get() = file.sourceId
        override val itemId: String get() = file.itemId
    }

    /** Merged-library "Other video" (`titleKey == null`) that is currently resumable. */
    data class OtherVideo(
        val file: LibraryFileEntity,
        val progress: WatchProgress,
        override val updatedAt: Long,
    ) : UpNextEntry {
        override val stableKey: String get() = "other:${FileKeyCodec.encode(file.sourceId, file.itemId)}"
        override val sourceId: String get() = file.sourceId
        override val itemId: String get() = file.itemId
        override val kind: UpNextCardKind get() = UpNextCardKind.RESUMABLE
    }

    /** Non-library / plugin continue-watching item (e.g. Jellyfin) merged by timestamp. */
    data class PluginItem(
        val entry: UpNextPluginEntry,
        override val updatedAt: Long,
    ) : UpNextEntry {
        override val stableKey: String get() = "plugin:${FileKeyCodec.encode(entry.sourceId, entry.item.id)}"
        override val sourceId: String get() = entry.sourceId
        override val itemId: String get() = entry.item.id
        override val kind: UpNextCardKind get() = UpNextCardKind.RESUMABLE
        val artwork: Artwork? get() = entry.item.backdrop ?: entry.item.thumb ?: entry.item.poster
    }
}

/**
 * Pure-Kotlin resolver for Home's 「接下来看」 row (`docs/specs/09-infuse-home.md` & `ux-spec.md` §3.11.2):
 * 1. Resumable items (`WatchProgress.resumable`: watched >= 30 s and remaining >= max(60 s, 5%)):
 *    movies, episodes, other videos, and plugin items.
 * 2. Active series next episode: a regular-season (`season > 0`) episode was watched
 *    (`positionMs >= durationMs`, or `positionMs >= 30 s` and remaining `< max(60 s, 5%)`) within
 *    the last 60 days, and the next owned regular episode in `(season, episode)` order exists in
 *    the library and is not yet watched. Cross-season advances to episode 1 of the next season;
 *    Season 0 (Specials) never participates in "next episode".
 * 3. Strictly one card per work (resumable episode takes priority over next episode).
 * 4. Works dismissed via `title_prefs.upNextDismissedAt` stay hidden until newer progress
 *    (`updatedAt > upNextDismissedAt`) arrives for that work.
 * 5. Library and plugin entries are merged by `updatedAt DESC` with strict file & work
 *    deduplication, capped at [MAX_ITEMS] (20).
 */
object UpNextResolver {
    const val MAX_ITEMS = 20
    const val NEXT_EPISODE_WINDOW_MS = 60L * 24L * 60L * 60L * 1_000L

    fun resolve(
        progressRows: List<WatchProgress>,
        activeFiles: List<LibraryFileEntity>,
        titlesByKey: Map<String, TitleEntity>,
        episodesByTitleKey: Map<String, List<TitleEpisodeEntity>>,
        prefsByTitleKey: Map<String, TitlePrefsEntity>,
        pluginResumes: List<UpNextPluginEntry> = emptyList(),
        sourceOrder: List<String> = emptyList(),
        unavailableSourceIds: Set<String> = emptySet(),
        nowMs: Long,
        limit: Int = MAX_ITEMS,
    ): List<UpNextEntry> {
        if (limit <= 0) return emptyList()

        val liveFiles = activeFiles.filter { it.missingSince == null }
        val fileByPair = HashMap<Pair<String, String>, LibraryFileEntity>(liveFiles.size * 2)
        val filesByTitleKey = LinkedHashMap<String, MutableList<LibraryFileEntity>>()
        for (f in liveFiles) {
            fileByPair[f.sourceId to f.itemId] = f
            val tk = f.titleKey
            if (tk != null) {
                filesByTitleKey.getOrPut(tk) { ArrayList() }.add(f)
            }
        }

        // Latest WatchProgress row per (sourceId, itemId)
        val progressByPair = HashMap<Pair<String, String>, WatchProgress>(progressRows.size * 2)
        for (wp in progressRows) {
            val pair = wp.sourceId to wp.itemId
            val existing = progressByPair[pair]
            if (existing == null || wp.updatedAt > existing.updatedAt) {
                progressByPair[pair] = wp
            }
        }

        val rankBySource = sourceOrder.withIndex().associate { it.value to it.index }
        val results = ArrayList<UpNextEntry>(limit + 8)
        val seenFilePairs = HashSet<Pair<String, String>>()

        // 1. Merged-library works (`titleKey != null`) with at least one progress row on an active file
        val candidateTitleKeys = LinkedHashSet<String>()
        for (wp in progressRows) {
            val file = fileByPair[wp.sourceId to wp.itemId] ?: continue
            val tk = file.titleKey ?: continue
            candidateTitleKeys.add(tk)
        }

        for (titleKey in candidateTitleKeys) {
            val title = titlesByKey[titleKey] ?: continue
            val workFiles = filesByTitleKey[titleKey].orEmpty()
            if (workFiles.isEmpty()) continue
            val prefs = prefsByTitleKey[titleKey]
            val dismissedAt = prefs?.upNextDismissedAt

            val allWorkProgress = ArrayList<Pair<LibraryFileEntity, WatchProgress>>()
            for (f in workFiles) {
                val wp = progressByPair[f.sourceId to f.itemId]
                if (wp != null) allWorkProgress += f to wp
            }
            if (allWorkProgress.isEmpty()) continue

            val progressOrder = compareBy<Pair<LibraryFileEntity, WatchProgress>>(
                { it.second.updatedAt },
                { if (it.first.sourceId in unavailableSourceIds) 0 else 1 },
                { -(rankBySource[it.first.sourceId] ?: Int.MAX_VALUE) },
                { it.first.height ?: 0 },
                { it.first.sizeBytes },
            )
            val epMetaList = episodesByTitleKey[titleKey].orEmpty()
            val epMetaByNum = epMetaList.associateBy { it.season to it.episode }

            // Movies: evaluate the single latest progress across all versions of this work
            // (a newer watched version supersedes an older resumable version, and vice versa).
            if (title.kind != TitleKind.SERIES.name) {
                val latest = allWorkProgress.maxWithOrNull(progressOrder) ?: continue
                val (file, wp) = latest
                if (dismissedAt != null && wp.updatedAt <= dismissedAt) continue
                if (!LibraryWatchState.isResumable(wp)) continue
                results += UpNextEntry.LibraryWork(
                    titleKey = titleKey,
                    title = title,
                    file = file,
                    episodeMeta = null,
                    kind = UpNextCardKind.RESUMABLE,
                    seasonNumber = null,
                    episodeNumber = null,
                    isCrossSeason = false,
                    progress = wp,
                    updatedAt = wp.updatedAt,
                )
                seenFilePairs += file.sourceId to file.itemId
                continue
            }

            // Series: evaluate each episode slot by its single latest progress across versions.
            val latestBySlot = LinkedHashMap<String, Pair<LibraryFileEntity, WatchProgress>>()
            for (pair in allWorkProgress) {
                val slotKey = episodeSlotKey(pair.first)
                val existing = latestBySlot[slotKey]
                if (existing == null || progressOrder.compare(pair, existing) > 0) {
                    latestBySlot[slotKey] = pair
                }
            }
            val eligibleSlots = if (dismissedAt != null) {
                latestBySlot.values.filter { (_, wp) -> wp.updatedAt > dismissedAt }
            } else {
                latestBySlot.values.toList()
            }
            if (eligibleSlots.isEmpty()) continue

            // Priority A: any episode slot whose latest progress is resumable (most recently updated wins)
            val resumable = eligibleSlots
                .filter { (_, wp) -> LibraryWatchState.isResumable(wp) }
                .maxWithOrNull(progressOrder)

            if (resumable != null) {
                val (file, wp) = resumable
                val sNum = file.season ?: 1
                val eNum = file.episode?.takeIf { it > 0 }
                val epMeta = if (eNum != null) epMetaByNum[sNum to eNum] else null
                results += UpNextEntry.LibraryWork(
                    titleKey = titleKey,
                    title = title,
                    file = file,
                    episodeMeta = epMeta,
                    kind = UpNextCardKind.RESUMABLE,
                    seasonNumber = sNum,
                    episodeNumber = eNum,
                    isCrossSeason = false,
                    progress = wp,
                    updatedAt = wp.updatedAt,
                )
                seenFilePairs += file.sourceId to file.itemId
                continue
            }

            // Priority B: active series next episode (regular seasons only, watched within 60 days)
            val latestWatchedRegular = eligibleSlots
                .filter { (f, wp) ->
                    val s = f.season ?: 1
                    val e = f.episode ?: 0
                    s > 0 && e > 0 && LibraryWatchState.isWatched(wp)
                }
                .maxWithOrNull(
                    compareBy<Pair<LibraryFileEntity, WatchProgress>>(
                        { it.second.updatedAt },
                        { it.first.season ?: 1 },
                        { it.first.episodeEnd ?: it.first.episode ?: 0 },
                    ),
                ) ?: continue

            val watchedAt = latestWatchedRegular.second.updatedAt
            if (nowMs - watchedAt > NEXT_EPISODE_WINDOW_MS) continue

            val resolvedSeries = LibrarySeriesResolver.resolve(
                files = workFiles,
                seasonsMeta = emptyList(),
                episodesMeta = epMetaList,
                prefs = prefs,
                progressByFile = progressByPair,
                sourceOrder = sourceOrder,
                unavailableSourceIds = unavailableSourceIds,
            )
            val regularEpisodes = resolvedSeries.seasons
                .asSequence()
                .filter { it.seasonNumber > 0 }
                .flatMap { season -> season.episodes.asSequence().filter { it.episodeNumber > 0 } }
                .toList()
            if (regularEpisodes.isEmpty()) continue

            fun isSlotWatched(ep: ResolvedEpisode): Boolean {
                val latestSlot = latestBySlot["ep:${ep.seasonNumber}:${ep.episodeNumber}"] ?: return false
                return LibraryWatchState.isWatched(latestSlot.second)
            }

            val watchedSeason = latestWatchedRegular.first.season ?: 1
            val watchedEndEp = maxOf(
                latestWatchedRegular.first.episode ?: 0,
                latestWatchedRegular.first.episodeEnd ?: 0,
            )

            // Same-season first unwatched episode strictly after watchedEndEp; otherwise cross-season
            // smallest unwatched episode in any later regular season (does not require episode 1).
            val nextSameSeason = regularEpisodes.firstOrNull { ep ->
                ep.seasonNumber == watchedSeason && ep.episodeNumber > watchedEndEp && !isSlotWatched(ep)
            }
            val nextEp = nextSameSeason ?: regularEpisodes.firstOrNull { ep ->
                ep.seasonNumber > watchedSeason && !isSlotWatched(ep)
            } ?: continue

            results += UpNextEntry.LibraryWork(
                titleKey = titleKey,
                title = title,
                file = nextEp.file,
                episodeMeta = nextEp.meta,
                kind = UpNextCardKind.NEXT_EPISODE,
                seasonNumber = nextEp.seasonNumber,
                episodeNumber = nextEp.episodeNumber,
                isCrossSeason = nextEp.seasonNumber != watchedSeason,
                progress = null,
                updatedAt = watchedAt,
            )
            seenFilePairs += nextEp.file.sourceId to nextEp.file.itemId
        }

        // 2. Resumable "Other videos" (`titleKey == null`) in the active library
        for (wp in progressRows) {
            if (!LibraryWatchState.isResumable(wp)) continue
            val pair = wp.sourceId to wp.itemId
            val file = fileByPair[pair] ?: continue
            if (file.titleKey != null) continue
            if (!seenFilePairs.add(pair)) continue
            results += UpNextEntry.OtherVideo(
                file = file,
                progress = wp,
                updatedAt = wp.updatedAt,
            )
        }

        // 3. Plugin / unindexed continue-watching entries (never duplicating any indexed library file)
        for (p in pluginResumes) {
            if (!LibraryWatchState.isResumable(p.progress)) continue
            val pair = p.sourceId to p.item.id
            if (pair in fileByPair) continue
            if (!seenFilePairs.add(pair)) continue
            results += UpNextEntry.PluginItem(
                entry = p,
                updatedAt = p.progress.updatedAt,
            )
        }

        return results
            .sortedWith(
                compareByDescending<UpNextEntry> { it.updatedAt }
                    .thenBy { it.stableKey.lowercase(Locale.ROOT) },
            )
            .distinctBy { it.stableKey }
            .take(limit)
    }

    private fun episodeSlotKey(file: LibraryFileEntity): String {
        val ep = file.episode
        return if (ep != null && ep > 0) {
            "ep:${file.season ?: 1}:$ep"
        } else {
            "file:${FileKeyCodec.encode(file.sourceId, file.itemId)}"
        }
    }

    /** Convenience predicate for Detail screen's 「从接下来看移除」 visibility (§3.3). */
    fun isTitleEligibleForUpNext(
        titleKey: String,
        title: TitleEntity,
        files: List<LibraryFileEntity>,
        episodesMeta: List<TitleEpisodeEntity>,
        prefs: TitlePrefsEntity?,
        progressList: List<WatchProgress>,
        sourceOrder: List<String>,
        unavailableSourceIds: Set<String> = emptySet(),
        nowMs: Long,
    ): Boolean = resolve(
        progressRows = progressList,
        activeFiles = files,
        titlesByKey = mapOf(titleKey to title),
        episodesByTitleKey = mapOf(titleKey to episodesMeta),
        prefsByTitleKey = if (prefs != null) mapOf(titleKey to prefs) else emptyMap(),
        sourceOrder = sourceOrder,
        unavailableSourceIds = unavailableSourceIds,
        nowMs = nowMs,
        limit = 1,
    ).any { (it as? UpNextEntry.LibraryWork)?.titleKey == titleKey }
}
