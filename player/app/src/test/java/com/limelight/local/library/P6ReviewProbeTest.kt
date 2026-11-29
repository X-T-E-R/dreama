package com.limelight.local.library

import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.WatchProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression suite incorporating all P6 round-1 review probes (`P6ReviewProbeTest.kt.txt`)
 * plus Up Next hero-stability and hovered pendingTarget deletion checks.
 */
class P6ReviewProbeTest {
    private val nowMs = 1_800_000_000_000L
    private val day = 86_400_000L

    private fun title(key: String, kind: TitleKind) = TitleEntity(
        titleKey = key, kind = kind.name, title = key, year = 2024, language = "zh-CN",
        provider = TmdbProvider.PROVIDER_TMDB, fetchedAt = 1, addedAt = 1, lastAddedAt = 1,
    )

    private fun file(itemId: String, key: String, kind: GuessKind, s: Int? = null, e: Int? = null) = LibraryFileEntity(
        sourceId = LocalVideoSource.ID, itemId = itemId, folderPath = "/x", fileName = "$itemId.mkv",
        sizeBytes = 1000, modifiedAt = 1, parsedTitle = key, guessKind = kind.name, titleKey = key,
        season = s, episode = e, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name,
        confidence = 1f, locked = false, firstSeenAt = 1, lastSeenAt = 1,
    )

    /** (a) Cold start before plugin sources finish loading must NEVER drop stored src: rows or lose order/disabled flag. */
    @Test
    fun probeA_coldStartPreservesStoredSrcRowOrderAndDisabledFlag() {
        val srcRow = HomeRowIds.sourceShelf("plugin:jf", "latest")
        val stored = listOf(HomeRowEntity(srcRow, 0, enabled = false)) +
            HomeRowIds.defaultBuiltInRows().map { it.copy(position = it.position + 1) }

        // Cold start: knownSourceIds == null (plugins not yet loaded from Room)
        val cold = HomeRowConfigMerger.reconcile(
            stored = stored,
            discoveredPluginRowIds = emptyList(),
            knownSourceIds = null,
        )
        val coldRow = cold.single { it.rowId == srcRow }
        assertEquals(0, coldRow.position)
        assertFalse(coldRow.enabled)

        // Warm reconcile once plugin loads -> still at position 0 and disabled!
        val warm = HomeRowConfigMerger.reconcile(
            stored = cold,
            discoveredPluginRowIds = listOf(srcRow),
            knownSourceIds = setOf("plugin:jf"),
        )
        val warmRow = warm.single { it.rowId == srcRow }
        assertEquals(0, warmRow.position)
        assertFalse(warmRow.enabled)
    }

    /** (b) Multi-version movie: newer watched version supersedes older resumable version (and vice versa). */
    @Test
    fun probeB_newerWatchedVersionSupersedesStaleResumableVersion() {
        val k = "tmdb:movie:1"
        val watchedNewer = UpNextResolver.resolve(
            progressRows = listOf(
                WatchProgress(LocalVideoSource.ID, "a", "A", 6_000_000L, 6_000_000L, nowMs - day),
                WatchProgress(LocalVideoSource.ID, "b", "B", 1_200_000L, 6_000_000L, nowMs - 10 * day),
            ),
            activeFiles = listOf(file("a", k, GuessKind.MOVIE), file("b", k, GuessKind.MOVIE)),
            titlesByKey = mapOf(k to title(k, TitleKind.MOVIE)),
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        assertTrue("Newer watched version must supersede stale resumable version", watchedNewer.isEmpty())

        // Reverse: watched 10 days ago, started rewatching other version yesterday -> IS resumable!
        val resumableNewer = UpNextResolver.resolve(
            progressRows = listOf(
                WatchProgress(LocalVideoSource.ID, "a", "A", 6_000_000L, 6_000_000L, nowMs - 10 * day),
                WatchProgress(LocalVideoSource.ID, "b", "B", 1_200_000L, 6_000_000L, nowMs - day),
            ),
            activeFiles = listOf(file("a", k, GuessKind.MOVIE), file("b", k, GuessKind.MOVIE)),
            titlesByKey = mapOf(k to title(k, TitleKind.MOVIE)),
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        assertEquals(1, resumableNewer.size)
        val card = resumableNewer.single() as UpNextEntry.LibraryWork
        assertEquals(UpNextCardKind.RESUMABLE, card.kind)
        assertEquals("b", card.file.itemId)

        // Multi-version episode slot: S1E1 version A watched yesterday supersedes version B resumable 10d ago -> advances to S1E2!
        val tvKey = "tmdb:tv:9"
        val multiEp = UpNextResolver.resolve(
            progressRows = listOf(
                WatchProgress(LocalVideoSource.ID, "e1_a", "E1A", 3_000_000L, 3_000_000L, nowMs - day),
                WatchProgress(LocalVideoSource.ID, "e1_b", "E1B", 900_000L, 3_000_000L, nowMs - 10 * day),
            ),
            activeFiles = listOf(
                file("e1_a", tvKey, GuessKind.EPISODE, 1, 1),
                file("e1_b", tvKey, GuessKind.EPISODE, 1, 1),
                file("e2", tvKey, GuessKind.EPISODE, 1, 2),
            ),
            titlesByKey = mapOf(tvKey to title(tvKey, TitleKind.SERIES)),
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        val epCard = multiEp.single() as UpNextEntry.LibraryWork
        assertEquals(UpNextCardKind.NEXT_EPISODE, epCard.kind)
        assertEquals(2, epCard.episodeNumber)
    }

    /** (c) Rewatching S1E2 after finishing S1E3 skips already-watched S1E3 and surfaces unwatched S1E4; cross-season picks smallest unwatched ep without requiring E1. */
    @Test
    fun probeC_skipsWatchedNextEpisodesAndCrossSeasonWithoutEp1() {
        val k = "tmdb:tv:1"
        val out = UpNextResolver.resolve(
            progressRows = listOf(
                WatchProgress(LocalVideoSource.ID, "e1", "E1", 3_000_000L, 3_000_000L, nowMs - 5 * day),
                WatchProgress(LocalVideoSource.ID, "e3", "E3", 3_000_000L, 3_000_000L, nowMs - 3 * day),
                WatchProgress(LocalVideoSource.ID, "e2", "E2", 3_000_000L, 3_000_000L, nowMs - day),
            ),
            activeFiles = (1..4).map { file("e$it", k, GuessKind.EPISODE, 1, it) },
            titlesByKey = mapOf(k to title(k, TitleKind.SERIES)),
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        assertEquals(1, out.size)
        val card = out.single() as UpNextEntry.LibraryWork
        assertEquals(UpNextCardKind.NEXT_EPISODE, card.kind)
        assertEquals(1, card.seasonNumber)
        assertEquals(4, card.episodeNumber)
        assertFalse(card.isCrossSeason)

        // Cross-season when next season starts at Episode 2 (no Episode 1 owned) -> picks S2E2!
        val k2 = "tmdb:tv:2"
        val crossNoEp1 = UpNextResolver.resolve(
            progressRows = listOf(
                WatchProgress(LocalVideoSource.ID, "s1e10", "S1E10", 3_000_000L, 3_000_000L, nowMs - day),
            ),
            activeFiles = listOf(
                file("s1e10", k2, GuessKind.EPISODE, 1, 10),
                file("s2e2", k2, GuessKind.EPISODE, 2, 2),
                file("s2e3", k2, GuessKind.EPISODE, 2, 3),
            ),
            titlesByKey = mapOf(k2 to title(k2, TitleKind.SERIES)),
            episodesByTitleKey = emptyMap(),
            prefsByTitleKey = emptyMap(),
            nowMs = nowMs,
        )
        val crossCard = crossNoEp1.single() as UpNextEntry.LibraryWork
        assertEquals(UpNextCardKind.NEXT_EPISODE, crossCard.kind)
        assertEquals(2, crossCard.seasonNumber)
        assertEquals(2, crossCard.episodeNumber)
        assertTrue(crossCard.isCrossSeason)
    }

    /** (d) Leaving Home (clearAllHovers) or exiting playback clears stale hover so fresh reset commits immediately. */
    @Test
    fun probeD_playbackExitAndClearHoverCommitResetImmediately() = runBlocking {
        // Low-level controller: forceCommit = true commits even if previously marked hovered
        val c = RayBufferedHomeRowController<String>({ it }, 20, HomeRowRefreshMode.STABLE_IN_PLACE)
        c.resetToFresh(listOf("a", "b", "c"))
        c.onHoverChanged(true)
        c.resetToFresh(listOf("c", "a", "b"))
        assertEquals(listOf("a", "b", "c"), c.displayed)
        assertTrue(c.hasPendingBuffer())
        // Leaving Home clears hover & flushes immediately
        c.onHoverChanged(false)
        assertEquals(listOf("c", "a", "b"), c.flushPending())
        assertFalse(c.hasPendingBuffer())

        // Feed-level: user hovers UpNext -> clicks play (playbackActive = true) -> finishes playback -> UpNext commits immediately!
        val eA = UpNextEntry.LibraryWork("mA", title("mA", TitleKind.MOVIE), file("a", "mA", GuessKind.MOVIE), null, UpNextCardKind.RESUMABLE, null, null, false, WatchProgress(LocalVideoSource.ID, "a", "A", 600_000L, 6_000_000L, 100L), 100L)
        val eB = UpNextEntry.LibraryWork("mB", title("mB", TitleKind.MOVIE), file("b", "mB", GuessKind.MOVIE), null, UpNextCardKind.RESUMABLE, null, null, false, WatchProgress(LocalVideoSource.ID, "b", "B", 600_000L, 6_000_000L, 200L), 200L)
        var upNextBacking = listOf(eB, eA)
        val ds = object : HomeLibraryDataSource {
            override suspend fun loadUpNext(limit: Int) = upNextBacking.take(limit)
            override suspend fun loadRecent(limit: Int) = emptyList<LibraryTitleCardRow>()
            override suspend fun loadMovies(limit: Int) = emptyList<LibraryTitleCardRow>()
            override suspend fun loadSeries(limit: Int) = emptyList<LibraryTitleCardRow>()
            override suspend fun loadFavorites(limit: Int) = emptyList<HomeFavoriteRow>()
            override suspend fun loadOtherVideos(limit: Int) = emptyList<LibraryFileEntity>()
            override suspend fun findExistingRecentKeys(keys: Collection<String>) = emptySet<String>()
            override suspend fun findExistingMovieKeys(keys: Collection<String>) = emptySet<String>()
            override suspend fun findExistingSeriesKeys(keys: Collection<String>) = emptySet<String>()
            override suspend fun findExistingFavoriteKeys(keys: Collection<String>) = emptySet<String>()
            override suspend fun findExistingOtherKeys(keys: Collection<String>) = emptySet<String>()
        }
        val feed = HomeLibraryFeed(ds, { setOf(HomeRowIds.UP_NEXT) }, throttleMs = 0L)
        val inv = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val playing = MutableStateFlow(false)
        val job = async(Dispatchers.Default) { feed.run(inv, playing) }
        try {
            var waited = 0
            while (!feed.state.value.loadedOnce && waited < 40) { delay(20); waited++ }
            assertEquals(listOf("work:mB", "work:mA"), feed.state.value.upNext.map { it.stableKey })

            // Simulate throttled background refresh with reversed order -> STABLE_IN_PLACE keeps Hero (mB) steady!
            upNextBacking = listOf(eA.copy(updatedAt = 300L), eB)
            feed.refreshNow(fullReset = false)
            assertEquals("Throttled refresh must NOT reorder UpNext or swap Hero", listOf("work:mB", "work:mA"), feed.state.value.upNext.map { it.stableKey })

            // Even if UpNext was still marked hovered before playback started, exiting playback clears hover and commits fresh order!
            feed.setRowHovered(HomeRowIds.UP_NEXT, true)
            playing.value = true
            delay(40)
            playing.value = false
            waited = 0
            while (feed.state.value.upNext.firstOrNull()?.stableKey != "work:mA" && waited < 50) { delay(20); waited++ }
            assertEquals(listOf("work:mA", "work:mB"), feed.state.value.upNext.map { it.stableKey })
        } finally {
            job.cancel()
        }
    }

    /** Item added to pendingTarget while hovered, then deleted from DB before hover leaves, must NOT leak as ghost card on flush. */
    @Test
    fun hoveredPendingTarget_itemAddedThenDeletedIsConfirmedRemovedBeforeFlush() = runBlocking {
        var recentBacking = listOf(
            LibraryTitleCardRow("m1", TitleKind.MOVIE.name, "电影1", 2021, 8.0f, 1000, null, 100L),
        )
        val ds = object : HomeLibraryDataSource {
            override suspend fun loadUpNext(limit: Int) = emptyList<UpNextEntry>()
            override suspend fun loadRecent(limit: Int) = recentBacking.take(limit)
            override suspend fun loadMovies(limit: Int) = emptyList<LibraryTitleCardRow>()
            override suspend fun loadSeries(limit: Int) = emptyList<LibraryTitleCardRow>()
            override suspend fun loadFavorites(limit: Int) = emptyList<HomeFavoriteRow>()
            override suspend fun loadOtherVideos(limit: Int) = emptyList<LibraryFileEntity>()
            override suspend fun findExistingRecentKeys(keys: Collection<String>) =
                recentBacking.map { it.titleKey }.toSet()
            override suspend fun findExistingMovieKeys(keys: Collection<String>) = emptySet<String>()
            override suspend fun findExistingSeriesKeys(keys: Collection<String>) = emptySet<String>()
            override suspend fun findExistingFavoriteKeys(keys: Collection<String>) = emptySet<String>()
            override suspend fun findExistingOtherKeys(keys: Collection<String>) = emptySet<String>()
        }
        val feed = HomeLibraryFeed(ds, { setOf(HomeRowIds.RECENT) }, throttleMs = 0L)
        feed.refreshNow(fullReset = true)
        assertEquals(listOf("m1"), feed.state.value.recent.map { it.titleKey })

        // Hover row, add transient m2 into pendingTarget
        feed.setRowHovered(HomeRowIds.RECENT, true)
        recentBacking = listOf(
            LibraryTitleCardRow("m2", TitleKind.MOVIE.name, "瞬时电影", 2025, 8.0f, 1000, null, 200L),
            LibraryTitleCardRow("m1", TitleKind.MOVIE.name, "电影1", 2021, 8.0f, 1000, null, 100L),
        )
        feed.refreshNow(fullReset = false)
        assertEquals(listOf("m1"), feed.state.value.recent.map { it.titleKey })
        assertTrue(feed.hasPendingForRow(HomeRowIds.RECENT))

        // Delete m2 from DB BEFORE leaving hover, refresh again
        recentBacking = listOf(
            LibraryTitleCardRow("m1", TitleKind.MOVIE.name, "电影1", 2021, 8.0f, 1000, null, 100L),
        )
        feed.refreshNow(fullReset = false)

        // Leave hover & flush -> m2 must NOT appear as a ghost card!
        feed.setRowHovered(HomeRowIds.RECENT, false)
        feed.flushRowIfEligible(HomeRowIds.RECENT)
        assertEquals(listOf("m1"), feed.state.value.recent.map { it.titleKey })
    }
}
