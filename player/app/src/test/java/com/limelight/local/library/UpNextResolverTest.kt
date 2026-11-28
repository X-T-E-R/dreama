package com.limelight.local.library

import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.WatchProgress
import com.limelight.local.media.WebDavSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpNextResolverTest {

    private val nowMs = 1_800_000_000_000L

    private fun movieTitle(key: String, name: String) = TitleEntity(
        titleKey = key,
        kind = TitleKind.MOVIE.name,
        title = name,
        year = 2024,
        language = "zh-CN",
        provider = TmdbProvider.PROVIDER_TMDB,
        fetchedAt = 1000L,
        addedAt = 1000L,
        lastAddedAt = 1000L,
    )

    private fun seriesTitle(key: String, name: String) = TitleEntity(
        titleKey = key,
        kind = TitleKind.SERIES.name,
        title = name,
        year = 2023,
        language = "zh-CN",
        provider = TmdbProvider.PROVIDER_TMDB,
        fetchedAt = 1000L,
        addedAt = 1000L,
        lastAddedAt = 1000L,
    )

    private fun movieFile(
        sourceId: String = LocalVideoSource.ID,
        itemId: String = "m1",
        titleKey: String? = "tmdb:movie:1",
        fileName: String = "Movie.2024.mkv",
        height: Int? = 1080,
        sizeBytes: Long = 2_000_000_000L,
        missingSince: Long? = null,
    ) = LibraryFileEntity(
        sourceId = sourceId,
        itemId = itemId,
        folderPath = "/Movies",
        fileName = fileName,
        sizeBytes = sizeBytes,
        modifiedAt = 1000L,
        height = height,
        parsedTitle = fileName.substringBefore('.'),
        guessKind = if (titleKey != null) GuessKind.MOVIE.name else GuessKind.UNKNOWN.name,
        titleKey = titleKey,
        matchState = if (titleKey != null) MatchState.MATCHED.name else MatchState.UNMATCHED.name,
        matchSource = MatchSource.TMDB.name,
        confidence = 1.0f,
        locked = false,
        firstSeenAt = 1000L,
        lastSeenAt = 1000L,
        missingSince = missingSince,
    )

    private fun epFile(
        sourceId: String = LocalVideoSource.ID,
        itemId: String,
        titleKey: String = "tmdb:tv:10",
        season: Int,
        episode: Int,
        episodeEnd: Int? = null,
        height: Int? = 1080,
        sizeBytes: Long = 1_000_000_000L,
        missingSince: Long? = null,
    ) = LibraryFileEntity(
        sourceId = sourceId,
        itemId = itemId,
        folderPath = "/TV/Show",
        fileName = "Show.S%02dE%02d.mkv".format(season, episode),
        sizeBytes = sizeBytes,
        modifiedAt = 1000L,
        height = height,
        parsedTitle = "Show",
        guessKind = GuessKind.EPISODE.name,
        titleKey = titleKey,
        season = season,
        episode = episode,
        episodeEnd = episodeEnd,
        matchState = MatchState.MATCHED.name,
        matchSource = MatchSource.TMDB.name,
        confidence = 1.0f,
        locked = false,
        firstSeenAt = 1000L,
        lastSeenAt = 1000L,
        missingSince = missingSince,
    )

    @Test
    fun resumableBoundaries_respect30sStartAndMax60sOr5PercentTail() {
        val mKey = "tmdb:movie:1"
        val file = movieFile(itemId = "m1", titleKey = mKey)
        val titles = mapOf(mKey to movieTitle(mKey, "沙丘"))

        fun resolveOne(pos: Long, dur: Long): List<UpNextEntry> = UpNextResolver.resolve(
            progressRows = listOf(WatchProgress(LocalVideoSource.ID, "m1", "沙丘", pos, dur, nowMs - 1000L)),
            activeFiles = listOf(file),
            titlesByKey = titles,
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )

        // Start boundary: 29,999ms NOT resumable; 30,000ms IS resumable
        assertTrue(resolveOne(29_999L, 3_600_000L).isEmpty())
        assertEquals(1, resolveOne(30_000L, 3_600_000L).size)

        // Short video (10 min = 600,000ms; 5% = 30s < 60s -> tail cutoff is 60,000ms)
        assertEquals(1, resolveOne(540_000L, 600_000L).size) // remaining 60,000ms -> resumable
        assertTrue(resolveOne(540_001L, 600_000L).isEmpty()) // remaining 59,999ms -> watched

        // Long movie (200 min = 12,000,000ms; 5% = 600,000ms > 60s -> tail cutoff is 600,000ms)
        assertEquals(1, resolveOne(11_400_000L, 12_000_000L).size) // remaining 600,000ms -> resumable
        assertTrue(resolveOne(11_400_001L, 12_000_000L).isEmpty()) // remaining 599,999ms -> watched

        // 100% marked watched -> NOT in UpNext
        assertTrue(resolveOne(3_600_000L, 3_600_000L).isEmpty())
    }

    @Test
    fun activeSeriesNextEpisode_sameSeasonCrossSeasonAndMultiEpisodeSpan() {
        val key = "tmdb:tv:10"
        val titles = mapOf(key to seriesTitle(key, "权力的游戏"))
        val epMeta = mapOf(
            key to listOf(
                TitleEpisodeEntity(key, 1, 5, "第5集标题", null, null, null, 50),
                TitleEpisodeEntity(key, 2, 1, "北境", null, null, null, 52),
            ),
        )
        val files = listOf(
            epFile(itemId = "s1e4", season = 1, episode = 4),
            epFile(itemId = "s1e5", season = 1, episode = 5),
            epFile(itemId = "s1e10", season = 1, episode = 10),
            epFile(itemId = "s2e1", season = 2, episode = 1),
        )

        // 1. Finished S01E04 -> next is S01E05 (same season, isCrossSeason = false)
        val sameSeason = UpNextResolver.resolve(
            progressRows = listOf(WatchProgress(LocalVideoSource.ID, "s1e4", "S1E4", 2_950_000L, 3_000_000L, nowMs - 5_000L)),
            activeFiles = files,
            titlesByKey = titles,
            episodesByTitleKey = epMeta,
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        val e1 = sameSeason.single() as UpNextEntry.LibraryWork
        assertEquals(UpNextCardKind.NEXT_EPISODE, e1.kind)
        assertEquals(1, e1.seasonNumber)
        assertEquals(5, e1.episodeNumber)
        assertFalse(e1.isCrossSeason)
        assertEquals("s1e5", e1.file.itemId)
        assertEquals("第5集标题", e1.episodeMeta?.name)
        assertNull(e1.progress)

        // 2. Finished S01E10 -> advances across season to S02E01 (isCrossSeason = true)
        val crossSeason = UpNextResolver.resolve(
            progressRows = listOf(WatchProgress(LocalVideoSource.ID, "s1e10", "S1E10", 3_000_000L, 3_000_000L, nowMs - 2_000L)),
            activeFiles = files,
            titlesByKey = titles,
            episodesByTitleKey = epMeta,
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        val e2 = crossSeason.single() as UpNextEntry.LibraryWork
        assertEquals(UpNextCardKind.NEXT_EPISODE, e2.kind)
        assertEquals(2, e2.seasonNumber)
        assertEquals(1, e2.episodeNumber)
        assertTrue(e2.isCrossSeason)
        assertEquals("s2e1", e2.file.itemId)

        // 3. Multi-episode file S01E01-E02 watched -> skips E02 and jumps straight to E03
        val multiFiles = listOf(
            epFile(itemId = "s1e12", season = 1, episode = 1, episodeEnd = 2),
            epFile(itemId = "s1e3", season = 1, episode = 3),
        )
        val multiRes = UpNextResolver.resolve(
            progressRows = listOf(WatchProgress(LocalVideoSource.ID, "s1e12", "E1-2", 5_000_000L, 5_000_000L, nowMs - 1_000L)),
            activeFiles = multiFiles,
            titlesByKey = titles,
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        val e3 = multiRes.single() as UpNextEntry.LibraryWork
        assertEquals(3, e3.episodeNumber)

        // 4. If immediate next episode is ALREADY watched -> skips ahead to first unwatched (S1E10),
        //    and returns empty once ALL remaining subsequent episodes are watched!
        val skippedWatchedNext = UpNextResolver.resolve(
            progressRows = listOf(
                WatchProgress(LocalVideoSource.ID, "s1e4", "S1E4", 3_000_000L, 3_000_000L, nowMs - 1_000L),
                WatchProgress(LocalVideoSource.ID, "s1e5", "S1E5", 3_000_000L, 3_000_000L, nowMs - 10_000L),
            ),
            activeFiles = files,
            titlesByKey = titles,
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        assertEquals(10, (skippedWatchedNext.single() as UpNextEntry.LibraryWork).episodeNumber)

        val allSubsequentWatched = UpNextResolver.resolve(
            progressRows = listOf(
                WatchProgress(LocalVideoSource.ID, "s1e4", "S1E4", 3_000_000L, 3_000_000L, nowMs - 1_000L),
                WatchProgress(LocalVideoSource.ID, "s1e5", "S1E5", 3_000_000L, 3_000_000L, nowMs - 10_000L),
                WatchProgress(LocalVideoSource.ID, "s1e10", "S1E10", 3_000_000L, 3_000_000L, nowMs - 20_000L),
                WatchProgress(LocalVideoSource.ID, "s2e1", "S2E1", 3_000_000L, 3_000_000L, nowMs - 30_000L),
            ),
            activeFiles = files,
            titlesByKey = titles,
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        assertTrue(allSubsequentWatched.isEmpty())
    }

    @Test
    fun specialsSeason0_excludedFromNextEpisode_butResumableWhenMidPlay() {
        val key = "tmdb:tv:20"
        val titles = mapOf(key to seriesTitle(key, "特别篇剧"))
        val files = listOf(
            epFile(itemId = "s0e1", titleKey = key, season = 0, episode = 1),
            epFile(itemId = "s0e2", titleKey = key, season = 0, episode = 2),
            epFile(itemId = "s1e1", titleKey = key, season = 1, episode = 1),
        )

        // Finished Special S00E01 -> must NOT produce S00E02 or S01E01 as next episode
        val finishedSpecial = UpNextResolver.resolve(
            progressRows = listOf(WatchProgress(LocalVideoSource.ID, "s0e1", "SP1", 2_000_000L, 2_000_000L, nowMs - 1_000L)),
            activeFiles = files,
            titlesByKey = titles,
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        assertTrue(finishedSpecial.isEmpty())

        // Mid-play Special S00E01 -> IS resumable (still in progress)
        val midPlaySpecial = UpNextResolver.resolve(
            progressRows = listOf(WatchProgress(LocalVideoSource.ID, "s0e1", "SP1", 600_000L, 2_000_000L, nowMs - 1_000L)),
            activeFiles = files,
            titlesByKey = titles,
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        val entry = midPlaySpecial.single() as UpNextEntry.LibraryWork
        assertEquals(UpNextCardKind.RESUMABLE, entry.kind)
        assertEquals(0, entry.seasonNumber)
        assertEquals(1, entry.episodeNumber)

        // Finished last regular episode S01E01 -> must NOT jump to Season 0
        val onlySpecialsLeft = UpNextResolver.resolve(
            progressRows = listOf(WatchProgress(LocalVideoSource.ID, "s1e1", "S1E1", 2_000_000L, 2_000_000L, nowMs - 1_000L)),
            activeFiles = files,
            titlesByKey = titles,
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        assertTrue(onlySpecialsLeft.isEmpty())
    }

    @Test
    fun sixtyDayWindow_andUpNextDismissalLifecycle() {
        val key = "tmdb:tv:30"
        val titles = mapOf(key to seriesTitle(key, "追剧测试"))
        val files = listOf(
            epFile(itemId = "e1", titleKey = key, season = 1, episode = 1),
            epFile(itemId = "e2", titleKey = key, season = 1, episode = 2),
        )
        val exact60d = nowMs - UpNextResolver.NEXT_EPISODE_WINDOW_MS
        val over60d = exact60d - 1L

        // Exact 60-day boundary is INCLUDED
        val atBoundary = UpNextResolver.resolve(
            progressRows = listOf(WatchProgress(LocalVideoSource.ID, "e1", "E1", 3_000_000L, 3_000_000L, exact60d)),
            activeFiles = files,
            titlesByKey = titles,
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        assertEquals(1, atBoundary.size)

        // 60 days + 1ms is EXCLUDED
        val expired = UpNextResolver.resolve(
            progressRows = listOf(WatchProgress(LocalVideoSource.ID, "e1", "E1", 3_000_000L, 3_000_000L, over60d)),
            activeFiles = files,
            titlesByKey = titles,
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        assertTrue(expired.isEmpty())

        // Dismissed at tDismiss hides progress with updatedAt <= tDismiss
        val tWatched = nowMs - 10_000L
        val dismissed = UpNextResolver.resolve(
            progressRows = listOf(WatchProgress(LocalVideoSource.ID, "e1", "E1", 3_000_000L, 3_000_000L, tWatched)),
            activeFiles = files,
            titlesByKey = titles,
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = mapOf(key to TitlePrefsEntity(titleKey = key, upNextDismissedAt = tWatched)),
            nowMs = nowMs,
        )
        assertTrue(dismissed.isEmpty())

        // Newer progress (updatedAt > dismissedAt) brings work back into Up Next!
        val returned = UpNextResolver.resolve(
            progressRows = listOf(WatchProgress(LocalVideoSource.ID, "e2", "E2", 500_000L, 3_000_000L, tWatched + 1L)),
            activeFiles = files,
            titlesByKey = titles,
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = mapOf(key to TitlePrefsEntity(titleKey = key, upNextDismissedAt = tWatched)),
            nowMs = nowMs,
        )
        assertEquals(1, returned.size)
        assertEquals(UpNextCardKind.RESUMABLE, returned.single().kind)
    }

    @Test
    fun oneCardPerWork_resumableBeatsNextEp_multiSourceMergesCleanly_andRespectsPreferredSource() {
        val showKey = "tmdb:tv:40"
        val titles = mapOf(showKey to seriesTitle(showKey, "双源剧"))
        val files = listOf(
            epFile(sourceId = LocalVideoSource.ID, itemId = "l1", titleKey = showKey, season = 1, episode = 1),
            epFile(sourceId = LocalVideoSource.ID, itemId = "l2", titleKey = showKey, season = 1, episode = 2, height = 1080),
            epFile(sourceId = WebDavSource.ID, itemId = "w2", titleKey = showKey, season = 1, episode = 2, height = 2160),
        )

        // Watched E1 AND started E2 -> strictly ONE card, and resumable E2 wins over next-ep
        val both = UpNextResolver.resolve(
            progressRows = listOf(
                WatchProgress(LocalVideoSource.ID, "l1", "E1", 3_000_000L, 3_000_000L, nowMs - 1_000L),
                WatchProgress(WebDavSource.ID, "w2", "E2", 600_000L, 3_000_000L, nowMs - 5_000L),
            ),
            activeFiles = files,
            titlesByKey = titles,
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        assertEquals(1, both.size)
        val card = both.single() as UpNextEntry.LibraryWork
        assertEquals(UpNextCardKind.RESUMABLE, card.kind)
        assertEquals("w2", card.file.itemId)

        // Watched E1 only, preferredSource = Local -> next episode picks local l2 over higher-res WebDAV w2
        val nextWithPref = UpNextResolver.resolve(
            progressRows = listOf(WatchProgress(LocalVideoSource.ID, "l1", "E1", 3_000_000L, 3_000_000L, nowMs - 1_000L)),
            activeFiles = files,
            titlesByKey = titles,
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = mapOf(showKey to TitlePrefsEntity(titleKey = showKey, preferredSourceId = LocalVideoSource.ID)),
            sourceOrder = listOf(WebDavSource.ID, LocalVideoSource.ID),
            nowMs = nowMs,
        )
        assertEquals("l2", (nextWithPref.single() as UpNextEntry.LibraryWork).file.itemId)
    }

    @Test
    fun mergesLibraryOtherVideosAndPluginItems_dedupesAndCapsAt20() {
        val titles = HashMap<String, TitleEntity>()
        val files = ArrayList<LibraryFileEntity>()
        val progress = ArrayList<WatchProgress>()

        // 22 resumable movies
        for (i in 1..22) {
            val key = "tmdb:movie:$i"
            titles[key] = movieTitle(key, "电影 $i")
            files += movieFile(itemId = "m$i", titleKey = key)
            progress += WatchProgress(LocalVideoSource.ID, "m$i", "电影 $i", 600_000L, 5_000_000L, nowMs - i * 10_000L)
        }
        // 1 resumable "other video" (newest)
        val otherFile = movieFile(itemId = "o1", titleKey = null, fileName = "vlog_trip.mp4")
        files += otherFile
        progress += WatchProgress(LocalVideoSource.ID, "o1", "vlog_trip", 120_000L, 1_200_000L, nowMs - 100L)

        // 1 plugin resume (2nd newest) + 1 duplicate referencing an already-indexed library file
        val pluginResumes = listOf(
            UpNextPluginEntry(
                sourceId = "plugin:jf1",
                sourceName = "Jellyfin",
                item = Item(id = "jf_item_1", kind = ItemKind.MOVIE, title = "插件电影"),
                progress = WatchProgress("plugin:jf1", "jf_item_1", "插件电影", 900_000L, 6_000_000L, nowMs - 500L),
            ),
            UpNextPluginEntry(
                sourceId = LocalVideoSource.ID,
                sourceName = "本机",
                item = Item(id = "m1", kind = ItemKind.MOVIE, title = "重复电影"),
                progress = WatchProgress(LocalVideoSource.ID, "m1", "重复电影", 600_000L, 5_000_000L, nowMs - 200L),
            ),
        )

        val resolved = UpNextResolver.resolve(
            progressRows = progress,
            activeFiles = files,
            titlesByKey = titles,
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            pluginResumes = pluginResumes,
            nowMs = nowMs,
        )

        assertEquals(UpNextResolver.MAX_ITEMS, resolved.size)
        assertEquals(resolved.size, resolved.map { it.stableKey }.toSet().size)
        assertTrue(resolved[0] is UpNextEntry.OtherVideo)
        assertTrue(resolved[1] is UpNextEntry.PluginItem)
        assertTrue(resolved[2] is UpNextEntry.LibraryWork)
        assertEquals("tmdb:movie:1", (resolved[2] as UpNextEntry.LibraryWork).titleKey)
        // Verify strictly descending updatedAt
        for (i in 0 until resolved.lastIndex) {
            assertTrue(resolved[i].updatedAt >= resolved[i + 1].updatedAt)
        }
    }
}
