package com.limelight.local.library

import android.app.Application
import androidx.room.Room
import com.limelight.local.media.Category
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.Shelf
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WatchProgress
import com.limelight.local.media.WebDavSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HomeRowsLogicAndRoomTest {

    private lateinit var app: Application
    private lateinit var db: WallDatabase

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
    }

    @Test
    fun homeRowConfigMerger_reconcileReorderResetAndColonSourceIds() = runBlocking {
        val jfSource = "plugin:jf-home-1"
        val shelves = listOf(
            Shelf(Category("latest", "最近添加"), listOf(Item("i1", ItemKind.MOVIE, "A"))),
            Shelf(Category("latest", "最近添加2"), listOf(Item("i2", ItemKind.MOVIE, "B"))),
            Shelf(Category("anime", "动画"), listOf(Item("i3", ItemKind.SERIES, "C"))),
        )
        val assigned = HomeRowConfigMerger.assignShelfRowIds(jfSource, shelves)
        assertEquals(
            listOf(
                "src:plugin:jf-home-1:latest",
                "src:plugin:jf-home-1:latest#1",
                "src:plugin:jf-home-1:anime",
            ),
            assigned.map { it.first },
        )
        // Colon-containing sourceId matches unambiguously
        assertEquals(
            jfSource,
            HomeRowConfigMerger.matchSourceId(
                "src:plugin:jf-home-1:anime",
                setOf("plugin:jf", jfSource),
            ),
        )

        // Initial seed: 6 built-ins (other OFF) + new plugin rows appended at end (ON)
        val seeded = HomeRowConfigMerger.reconcile(
            stored = emptyList(),
            discoveredPluginRowIds = assigned.map { it.first },
            activeSourceIds = setOf(jfSource),
        )
        assertEquals(9, seeded.size)
        assertEquals(
            listOf("upnext", "recent", "movies", "series", "favorites", "other"),
            seeded.take(6).map { it.rowId },
        )
        assertFalse(seeded.first { it.rowId == HomeRowIds.OTHER }.enabled)
        assertTrue(seeded.filter { it.rowId != HomeRowIds.OTHER }.all { it.enabled })

        // Persist, move "favorites" up twice, toggle "movies" off -> persists in Room!
        db.homeRows().replaceAll(seeded)
        var updated = HomeRowConfigMerger.moveUp(db.homeRows().listAll(), HomeRowIds.FAVORITES)
        updated = HomeRowConfigMerger.moveUp(updated, HomeRowIds.FAVORITES)
        updated = HomeRowConfigMerger.setEnabled(updated, HomeRowIds.MOVIES, false)
        db.homeRows().replaceAll(updated)

        val reloaded = db.homeRows().listAll()
        assertEquals(2, reloaded.indexOfFirst { it.rowId == HomeRowIds.FAVORITES })
        assertFalse(reloaded.first { it.rowId == HomeRowIds.MOVIES }.enabled)

        // Adding a new shelf from another plugin appends to end without disturbing user order
        val embySource = "plugin:emby-2"
        val embyRow = HomeRowIds.sourceShelf(embySource, "movies")
        val afterAdd = HomeRowConfigMerger.reconcile(
            stored = reloaded,
            discoveredPluginRowIds = assigned.map { it.first } + embyRow,
            activeSourceIds = setOf(jfSource, embySource),
        )
        assertEquals(embyRow, afterAdd.last().rowId)
        assertTrue(afterAdd.last().enabled)
        assertEquals(2, afterAdd.indexOfFirst { it.rowId == HomeRowIds.FAVORITES })

        // Removing jfSource prunes its rows cleanly while keeping embySource
        val afterRemove = HomeRowConfigMerger.reconcile(
            stored = afterAdd,
            discoveredPluginRowIds = listOf(embyRow),
            activeSourceIds = setOf(embySource),
        )
        assertTrue(afterRemove.none { it.rowId.startsWith(HomeRowIds.sourcePrefix(jfSource)) })
        assertTrue(afterRemove.any { it.rowId == embyRow })

        // Reset defaults restores exact §3.8.2 order + active plugin rows at bottom
        val reset = HomeRowConfigMerger.resetDefaults(listOf(embyRow))
        assertEquals(
            listOf("upnext", "recent", "movies", "series", "favorites", "other", embyRow),
            reset.map { it.rowId },
        )
        assertFalse(reset.first { it.rowId == HomeRowIds.OTHER }.enabled)
        assertTrue(reset.first { it.rowId == HomeRowIds.MOVIES }.enabled)
    }

    @Test
    fun homeSqlQueries_respectUnwatchedFilterCapsFavoriteOrderAndOrphanProtection() = runBlocking {
        // Insert 35 movies: m1..m35; mark m35 as watched, m34 as resumable (still unwatched!)
        val movieTitles = ArrayList<TitleEntity>()
        val movieFiles = ArrayList<LibraryFileEntity>()
        for (i in 1..35) {
            val key = "tmdb:movie:$i"
            movieTitles += TitleEntity(
                titleKey = key,
                kind = TitleKind.MOVIE.name,
                title = "Movie $i",
                year = 2000 + (i % 25),
                language = "zh-CN",
                provider = TmdbProvider.PROVIDER_TMDB,
                fetchedAt = i * 100L,
                addedAt = i * 100L,
                lastAddedAt = i * 1000L,
            )
            movieFiles += LibraryFileEntity(
                sourceId = LocalVideoSource.ID,
                itemId = "m$i",
                folderPath = "/Movies",
                fileName = "Movie.$i.mkv",
                sizeBytes = 1000L,
                modifiedAt = 1000L,
                parsedTitle = "Movie $i",
                guessKind = GuessKind.MOVIE.name,
                titleKey = key,
                matchState = MatchState.MATCHED.name,
                matchSource = MatchSource.TMDB.name,
                confidence = 1.0f,
                locked = false,
                firstSeenAt = i * 1000L,
                lastSeenAt = i * 1000L,
            )
        }
        db.titles().upsertAll(movieTitles)
        db.libraryFiles().upsertAll(movieFiles)
        // m35 watched (remaining < 5%) -> excluded from Home 「电影」
        db.progress().upsert(WatchProgress(LocalVideoSource.ID, "m35", "Movie 35", 5_950_000L, 6_000_000L, 50_000L))
        // m34 mid-play (resumable, NOT watched) -> INCLUDED in Home 「电影」
        db.progress().upsert(WatchProgress(LocalVideoSource.ID, "m34", "Movie 34", 1_200_000L, 6_000_000L, 40_000L))

        val unwatchedMovies = db.titles().queryHomeUnwatchedMovies(HomeRowLimits.MOVIES)
        assertEquals(30, unwatchedMovies.size)
        assertEquals("tmdb:movie:34", unwatchedMovies.first().titleKey)
        assertTrue(unwatchedMovies.none { it.titleKey == "tmdb:movie:35" })

        // Series unwatched SQL:
        // s1: 2 regular eps, BOTH watched + 1 unwatched special (season=0) -> EXCLUDED from Home 「剧集」!
        // s2: 2 regular eps (E1 watched across two versions, E2 unwatched) -> INCLUDED!
        db.titles().upsertAll(
            listOf(
                TitleEntity("tmdb:tv:1", TitleKind.SERIES.name, title = "看完的剧", language = "zh-CN", provider = "TMDB", fetchedAt = 1, addedAt = 1, lastAddedAt = 90_000L),
                TitleEntity("tmdb:tv:2", TitleKind.SERIES.name, title = "在追的剧", language = "zh-CN", provider = "TMDB", fetchedAt = 1, addedAt = 1, lastAddedAt = 80_000L),
            ),
        )
        db.libraryFiles().upsertAll(
            listOf(
                LibraryFileEntity(LocalVideoSource.ID, "s1e1", "/TV", "s1e1.mkv", 100, 1, parsedTitle = "s1", guessKind = GuessKind.EPISODE.name, titleKey = "tmdb:tv:1", season = 1, episode = 1, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1.0f, locked = false, firstSeenAt = 1, lastSeenAt = 1),
                LibraryFileEntity(LocalVideoSource.ID, "s1e2", "/TV", "s1e2.mkv", 100, 1, parsedTitle = "s1", guessKind = GuessKind.EPISODE.name, titleKey = "tmdb:tv:1", season = 1, episode = 2, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1.0f, locked = false, firstSeenAt = 1, lastSeenAt = 1),
                LibraryFileEntity(LocalVideoSource.ID, "s1sp", "/TV", "s1sp.mkv", 100, 1, parsedTitle = "s1", guessKind = GuessKind.EPISODE.name, titleKey = "tmdb:tv:1", season = 0, episode = 1, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1.0f, locked = false, firstSeenAt = 1, lastSeenAt = 1),
                LibraryFileEntity(LocalVideoSource.ID, "s2e1_l", "/TV", "s2e1.mkv", 100, 1, parsedTitle = "s2", guessKind = GuessKind.EPISODE.name, titleKey = "tmdb:tv:2", season = 1, episode = 1, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1.0f, locked = false, firstSeenAt = 1, lastSeenAt = 1),
                LibraryFileEntity(WebDavSource.ID, "s2e1_w", "/TV", "s2e1.mkv", 100, 1, parsedTitle = "s2", guessKind = GuessKind.EPISODE.name, titleKey = "tmdb:tv:2", season = 1, episode = 1, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1.0f, locked = false, firstSeenAt = 1, lastSeenAt = 1),
                LibraryFileEntity(LocalVideoSource.ID, "s2e2", "/TV", "s2e2.mkv", 100, 1, parsedTitle = "s2", guessKind = GuessKind.EPISODE.name, titleKey = "tmdb:tv:2", season = 1, episode = 2, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1.0f, locked = false, firstSeenAt = 1, lastSeenAt = 1),
            ),
        )
        db.progress().upsert(WatchProgress(LocalVideoSource.ID, "s1e1", "s1e1", 3_000_000L, 3_000_000L, 10_000L))
        db.progress().upsert(WatchProgress(LocalVideoSource.ID, "s1e2", "s1e2", 3_000_000L, 3_000_000L, 20_000L))
        db.progress().upsert(WatchProgress(LocalVideoSource.ID, "s2e1_l", "s2e1", 3_000_000L, 3_000_000L, 30_000L))

        val unwatchedSeries = db.titles().queryHomeUnwatchedSeries(HomeRowLimits.SERIES)
        assertEquals(listOf("tmdb:tv:2"), unwatchedSeries.map { it.titleKey })

        // Recent mixed movies + series, capped at 30, newest first
        val recent = db.titles().queryHomeRecentTitles(HomeRowLimits.RECENT)
        assertEquals(30, recent.size)
        assertEquals("tmdb:tv:1", recent[0].titleKey)
        assertEquals("tmdb:tv:2", recent[1].titleKey)
        assertEquals("tmdb:movie:35", recent[2].titleKey)

        // Favorites: local library work + plugin favorite, ordered by favoriteAt DESC;
        // orphan cleanup MUST protect favorited plugin cache row in `titles`!
        HomeFavoriteSync.setLibraryWorkFavorite(db, "tmdb:movie:1", favorite = true, nowMs = 1000L)
        val pluginFavKey = HomeFavoriteSync.setPluginItemFavorite(
            database = db,
            sourceId = "plugin:jf1",
            itemId = "jf-42",
            title = "插件收藏片",
            year = 2022,
            isSeries = false,
            posterUrl = "https://jf.local/img.jpg",
            backdropUrl = null,
            favorite = true,
            nowMs = 2000L,
            syncRemote = { throw IOException("Jellyfin unreachable") },
        )
        val favs = db.titles().queryHomeFavorites(HomeRowLimits.FAVORITES)
        assertEquals(listOf(pluginFavKey, "tmdb:movie:1"), favs.map { it.titleKey })

        // Run orphan cleanup with far-future cutoff -> favorited plugin title MUST survive!
        db.titles().deleteOrphanTitleRowsOlderThan(Long.MAX_VALUE)
        assertNotNull(db.titles().get(pluginFavKey))

        // Unfavorite plugin item -> disappears from queryHomeFavorites immediately, and orphan cleanup can later prune
        HomeFavoriteSync.setPluginItemFavorite(
            database = db,
            sourceId = "plugin:jf1",
            itemId = "jf-42",
            title = "插件收藏片",
            year = 2022,
            isSeries = false,
            posterUrl = null,
            backdropUrl = null,
            favorite = false,
            nowMs = 3000L,
            syncRemote = { throw IOException("still offline") },
        )
        assertEquals(listOf("tmdb:movie:1"), db.titles().queryHomeFavorites(HomeRowLimits.FAVORITES).map { it.titleKey })
        db.titles().deleteOrphanTitleRowsOlderThan(Long.MAX_VALUE)
        assertNull(db.titles().get(pluginFavKey))
    }

    @Test
    fun homeFavoriteSync_writesLocalFirstAndNeverRollsBackWhenRemoteFails() = runBlocking {
        val key = "tmdb:movie:99"
        db.libraryFiles().upsert(
            LibraryFileEntity(
                sourceId = "plugin:jf",
                itemId = "item-99",
                folderPath = "/",
                fileName = "Film.mkv",
                sizeBytes = 100L,
                modifiedAt = 1L,
                parsedTitle = "Film",
                guessKind = GuessKind.MOVIE.name,
                titleKey = key,
                matchState = MatchState.MATCHED.name,
                matchSource = MatchSource.TMDB.name,
                confidence = 1.0f,
                locked = false,
                firstSeenAt = 1L,
                lastSeenAt = 1L,
            ),
        )
        val remoteCalls = AtomicInteger(0)
        HomeFavoriteSync.setLibraryWorkFavorite(
            database = db,
            titleKey = key,
            favorite = true,
            nowMs = 12_345L,
            syncRemote = { _, _, _ ->
                remoteCalls.incrementAndGet()
                throw IOException("network timeout")
            },
        )
        assertEquals(1, remoteCalls.get())
        assertEquals(12_345L, db.titlePrefs().get(key)?.favoriteAt)
    }

    @Test
    fun rayBufferedHomeRowController_perRowFreezeSameKeyPosterUpdateHeadPrependAndConfirmedRemoval() {
        data class Card(val key: String, val poster: String?)

        val ctrl = RayBufferedHomeRowController<Card>(keyOf = { it.key }, maxItems = 4, headPrependOnly = true)
        ctrl.resetToFresh(listOf(Card("a", null), Card("b", null), Card("c", null)))
        assertEquals(listOf("a", "b", "c"), ctrl.displayed.map { it.key })

        // Hover row -> same-key poster update applies IMMEDIATELY while structural prepend buffers!
        ctrl.onHoverChanged(true)
        val whileHovered = ctrl.applyRefresh(
            incoming = listOf(Card("new1", "p-new1"), Card("a", "p-a"), Card("b", "p-b"), Card("c", "p-c")),
            confirmedRemovedKeys = emptySet(),
        )
        assertEquals(listOf("a", "b", "c"), whileHovered.map { it.key })
        assertEquals("p-a", whileHovered.first { it.key == "a" }.poster)
        assertTrue(ctrl.hasPendingBuffer())

        // Leave hover & flush -> single atomic swap prepends new1 at head while preserving a, b, c order!
        ctrl.onHoverChanged(false)
        val flushed = ctrl.flushPending()
        assertEquals(listOf("new1", "a", "b", "c"), flushed.map { it.key })
        assertFalse(ctrl.hasPendingBuffer())

        // Window-pushed item ("c" missing from incoming slice, but NOT in confirmedRemovedKeys) MUST NOT be deleted
        val notDeleted = ctrl.applyRefresh(
            incoming = listOf(Card("new1", "p-new1"), Card("a", "p-a"), Card("b", "p-b")),
            confirmedRemovedKeys = emptySet(),
        )
        assertEquals(listOf("new1", "a", "b", "c"), notDeleted.map { it.key })

        // Authoritative removal ("b" in confirmedRemovedKeys) removes "b" cleanly
        val afterConfirmedRemoval = ctrl.applyRefresh(
            incoming = listOf(Card("new1", "p-new1"), Card("a", "p-a"), Card("c", "p-c")),
            confirmedRemovedKeys = setOf("b"),
        )
        assertEquals(listOf("new1", "a", "c"), afterConfirmedRemoval.map { it.key })
    }

    @Test
    fun homeLibraryFeed_pausesDuringPlaybackRecomputesOnExitAndFreezesOnlyHoveredRow() = runBlocking {
        var recentBacking = listOf(
            LibraryTitleCardRow("m1", TitleKind.MOVIE.name, "电影1", 2021, 8.0f, 1000, null, 100L),
        )
        var moviesBacking = listOf(
            LibraryTitleCardRow("m1", TitleKind.MOVIE.name, "电影1", 2021, 8.0f, 1000, null, 100L),
        )
        val loadCount = AtomicInteger(0)

        val ds = object : HomeLibraryDataSource {
            override suspend fun loadUpNext(limit: Int): List<UpNextEntry> = emptyList()
            override suspend fun loadRecent(limit: Int): List<LibraryTitleCardRow> {
                loadCount.incrementAndGet()
                return recentBacking
            }
            override suspend fun loadMovies(limit: Int): List<LibraryTitleCardRow> = moviesBacking
            override suspend fun loadSeries(limit: Int): List<LibraryTitleCardRow> = emptyList()
            override suspend fun loadFavorites(limit: Int): List<HomeFavoriteRow> = emptyList()
            override suspend fun loadOtherVideos(limit: Int): List<LibraryFileEntity> = emptyList()
            override suspend fun findExistingRecentKeys(keys: Collection<String>): Set<String> =
                recentBacking.map { it.titleKey }.toSet()
            override suspend fun findExistingMovieKeys(keys: Collection<String>): Set<String> =
                moviesBacking.map { it.titleKey }.toSet()
            override suspend fun findExistingSeriesKeys(keys: Collection<String>): Set<String> = emptySet()
            override suspend fun findExistingFavoriteKeys(keys: Collection<String>): Set<String> = emptySet()
            override suspend fun findExistingOtherKeys(keys: Collection<String>): Set<String> = emptySet()
        }

        val enabledRows = setOf(HomeRowIds.RECENT, HomeRowIds.MOVIES)
        val feed = HomeLibraryFeed(
            dataSource = ds,
            enabledRowIdsProvider = { enabledRows },
            throttleMs = 0L,
        )
        val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val playbackActive = MutableStateFlow(false)

        val job = async(Dispatchers.Default) {
            feed.run(invalidations, playbackActive)
        }
        try {
            var waited = 0
            while (!feed.state.value.loadedOnce && waited < 40) {
                delay(20); waited++
            }
            assertEquals(listOf("m1"), feed.state.value.recent.map { it.titleKey })
            assertEquals(listOf("m1"), feed.state.value.movies.map { it.titleKey })

            // Hover ONLY "recent", leave "movies" unhovered -> add m2
            feed.setRowHovered(HomeRowIds.RECENT, true)
            recentBacking = listOf(
                LibraryTitleCardRow("m2", TitleKind.MOVIE.name, "电影2", 2024, 8.5f, 1000, null, 200L),
                LibraryTitleCardRow("m1", TitleKind.MOVIE.name, "电影1", 2021, 8.0f, 1000, "/p1.jpg", 100L),
            )
            moviesBacking = recentBacking
            feed.refreshNow(fullReset = false)

            // "movies" updated immediately, while hovered "recent" kept only m1 (with updated posterUrl!)
            assertEquals(listOf("m2", "m1"), feed.state.value.movies.map { it.titleKey })
            assertEquals(listOf("m1"), feed.state.value.recent.map { it.titleKey })
            assertEquals("/p1.jpg", feed.state.value.recent.single().posterUrl)
            assertTrue(feed.hasPendingForRow(HomeRowIds.RECENT))

            // Leave "recent" hover & flush -> m2 prepends cleanly
            assertTrue(feed.setRowHovered(HomeRowIds.RECENT, false))
            feed.flushRowIfEligible(HomeRowIds.RECENT)
            assertEquals(listOf("m2", "m1"), feed.state.value.recent.map { it.titleKey })

            // Playback active -> background invalidations must NOT trigger queries until playback ends
            playbackActive.value = true
            delay(50)
            val loadsWhilePlayingStart = loadCount.get()
            recentBacking = listOf(
                LibraryTitleCardRow("m3", TitleKind.MOVIE.name, "电影3", 2025, 9.0f, 1000, null, 300L),
            ) + recentBacking
            invalidations.tryEmit(Unit)
            invalidations.tryEmit(Unit)
            delay(120)
            assertEquals(loadsWhilePlayingStart, loadCount.get())

            // Exit playback -> triggers immediate fresh recompute with m3 at head!
            playbackActive.value = false
            waited = 0
            while (feed.state.value.recent.firstOrNull()?.titleKey != "m3" && waited < 50) {
                delay(20); waited++
            }
            assertEquals(listOf("m3", "m2", "m1"), feed.state.value.recent.map { it.titleKey })
        } finally {
            job.cancel()
        }
    }
}
