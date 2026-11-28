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
import kotlinx.coroutines.flow.first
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
            knownSourceIds = setOf(jfSource),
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
            knownSourceIds = setOf(jfSource, embySource),
        )
        assertEquals(embyRow, afterAdd.last().rowId)
        assertTrue(afterAdd.last().enabled)
        assertEquals(2, afterAdd.indexOfFirst { it.rowId == HomeRowIds.FAVORITES })

        // Deleting jfSource (no longer in knownSourceIds) prunes its rows cleanly while keeping embySource
        val afterRemove = HomeRowConfigMerger.reconcile(
            stored = afterAdd,
            discoveredPluginRowIds = listOf(embyRow),
            knownSourceIds = setOf(embySource),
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

    /** Review #2: disabling a plugin hides it without deleting home_rows order/toggle or plugin favorites; re-enabling restores all. */
    @Test
    fun disableThenReenablePlugin_preservesHomeRowOrderToggleAndFavorites() = runBlocking {
        val jfSource = "plugin:jf-disable-test"
        val latestRow = HomeRowIds.sourceShelf(jfSource, "latest")
        val animeRow = HomeRowIds.sourceShelf(jfSource, "anime")

        // 1. Plugin enabled: seed rows, move latestRow to top (pos 1) & disable animeRow, favorite a plugin item
        var rows = HomeRowConfigMerger.reconcile(
            stored = emptyList(),
            discoveredPluginRowIds = listOf(latestRow, animeRow),
            knownSourceIds = setOf(jfSource),
        )
        repeat(5) { rows = HomeRowConfigMerger.moveUp(rows, latestRow) }
        rows = HomeRowConfigMerger.setEnabled(rows, animeRow, false)
        db.homeRows().replaceAll(rows)

        val favKey = HomeFavoriteSync.setPluginItemFavorite(
            database = db,
            sourceId = jfSource,
            itemId = "jf-item-1",
            title = "插件收藏电影",
            year = 2024,
            isSeries = false,
            posterUrl = "https://jf.local/p.jpg",
            backdropUrl = null,
            favorite = true,
            nowMs = 5000L,
        )
        val savedLatestPos = db.homeRows().listAll().single { it.rowId == latestRow }.position

        // 2. Plugin disabled: no longer produces discoveredPluginRowIds, STILL present in knownSourceIds!
        val whileDisabled = HomeRowConfigMerger.reconcile(
            stored = db.homeRows().listAll(),
            discoveredPluginRowIds = emptyList(),
            knownSourceIds = setOf(jfSource),
        )
        db.homeRows().replaceAll(whileDisabled)
        // Orphan cleanup while disabled must still protect the favorited plugin cache row
        db.titles().deleteOrphanTitleRowsOlderThan(Long.MAX_VALUE)

        assertEquals(savedLatestPos, db.homeRows().listAll().single { it.rowId == latestRow }.position)
        assertFalse(db.homeRows().listAll().single { it.rowId == animeRow }.enabled)
        assertNotNull(db.titles().get(favKey))
        assertEquals(5000L, db.titlePrefs().get(favKey)?.favoriteAt)

        // 3. Plugin re-enabled: original order, toggle state, and favorites are ALL restored!
        val afterReenable = HomeRowConfigMerger.reconcile(
            stored = db.homeRows().listAll(),
            discoveredPluginRowIds = listOf(latestRow, animeRow),
            knownSourceIds = setOf(jfSource),
        )
        db.homeRows().replaceAll(afterReenable)
        val restoredRows = db.homeRows().listAll()
        assertEquals(savedLatestPos, restoredRows.single { it.rowId == latestRow }.position)
        assertTrue(restoredRows.single { it.rowId == latestRow }.enabled)
        assertFalse(restoredRows.single { it.rowId == animeRow }.enabled)
        assertTrue(db.titles().queryHomeFavorites(30).any { it.titleKey == favKey })
    }

    /** Review #3: multi-version movies & series SQL judge watched state by latest progress timestamp. */
    @Test
    fun multiVersionMovieAndSeriesSql_judgesByLatestProgressTimestamp() = runBlocking {
        val mWatchedNewer = "tmdb:movie:mv1"
        val mResumableNewer = "tmdb:movie:mv2"
        val sWatchedNewer = "tmdb:tv:sv1"
        db.titles().upsertAll(
            listOf(
                TitleEntity(mWatchedNewer, TitleKind.MOVIE.name, title = "新看完电影", language = "zh-CN", provider = "TMDB", fetchedAt = 1, addedAt = 1, lastAddedAt = 3000L),
                TitleEntity(mResumableNewer, TitleKind.MOVIE.name, title = "重看电影", language = "zh-CN", provider = "TMDB", fetchedAt = 1, addedAt = 1, lastAddedAt = 2000L),
                TitleEntity(sWatchedNewer, TitleKind.SERIES.name, title = "多版本已看剧", language = "zh-CN", provider = "TMDB", fetchedAt = 1, addedAt = 1, lastAddedAt = 1000L),
            ),
        )
        db.libraryFiles().upsertAll(
            listOf(
                LibraryFileEntity(LocalVideoSource.ID, "mv1_a", "/M", "a.mkv", 100, 1, parsedTitle = "mv1", guessKind = GuessKind.MOVIE.name, titleKey = mWatchedNewer, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1f, locked = false, firstSeenAt = 1, lastSeenAt = 1),
                LibraryFileEntity(WebDavSource.ID, "mv1_b", "/M", "b.mkv", 100, 1, parsedTitle = "mv1", guessKind = GuessKind.MOVIE.name, titleKey = mWatchedNewer, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1f, locked = false, firstSeenAt = 1, lastSeenAt = 1),
                LibraryFileEntity(LocalVideoSource.ID, "mv2_a", "/M", "a2.mkv", 100, 1, parsedTitle = "mv2", guessKind = GuessKind.MOVIE.name, titleKey = mResumableNewer, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1f, locked = false, firstSeenAt = 1, lastSeenAt = 1),
                LibraryFileEntity(WebDavSource.ID, "mv2_b", "/M", "b2.mkv", 100, 1, parsedTitle = "mv2", guessKind = GuessKind.MOVIE.name, titleKey = mResumableNewer, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1f, locked = false, firstSeenAt = 1, lastSeenAt = 1),
                LibraryFileEntity(LocalVideoSource.ID, "sv1_a", "/T", "s1e1a.mkv", 100, 1, parsedTitle = "sv1", guessKind = GuessKind.EPISODE.name, titleKey = sWatchedNewer, season = 1, episode = 1, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1f, locked = false, firstSeenAt = 1, lastSeenAt = 1),
                LibraryFileEntity(WebDavSource.ID, "sv1_b", "/T", "s1e1b.mkv", 100, 1, parsedTitle = "sv1", guessKind = GuessKind.EPISODE.name, titleKey = sWatchedNewer, season = 1, episode = 1, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1f, locked = false, firstSeenAt = 1, lastSeenAt = 1),
            ),
        )
        // mv1: version B resumable 10d ago, version A watched yesterday -> EXCLUDED from unwatched movies!
        db.progress().upsert(WatchProgress(WebDavSource.ID, "mv1_b", "mv1", 1_200_000L, 6_000_000L, 1_000L))
        db.progress().upsert(WatchProgress(LocalVideoSource.ID, "mv1_a", "mv1", 6_000_000L, 6_000_000L, 10_000L))
        // mv2: version A watched 10d ago, version B resumable yesterday -> INCLUDED in unwatched movies!
        db.progress().upsert(WatchProgress(LocalVideoSource.ID, "mv2_a", "mv2", 6_000_000L, 6_000_000L, 1_000L))
        db.progress().upsert(WatchProgress(WebDavSource.ID, "mv2_b", "mv2", 1_200_000L, 6_000_000L, 10_000L))
        // sv1: S1E1 version B resumable 10d ago, version A watched yesterday -> EXCLUDED from unwatched series!
        db.progress().upsert(WatchProgress(WebDavSource.ID, "sv1_b", "sv1", 600_000L, 3_000_000L, 1_000L))
        db.progress().upsert(WatchProgress(LocalVideoSource.ID, "sv1_a", "sv1", 3_000_000L, 3_000_000L, 10_000L))

        assertEquals(listOf(mResumableNewer), db.titles().queryHomeUnwatchedMovies(30).map { it.titleKey })
        assertEquals(listOf(mResumableNewer), db.titles().listExistingUnwatchedMovieKeys(listOf(mWatchedNewer, mResumableNewer)))
        assertTrue(db.titles().queryHomeUnwatchedSeries(30).isEmpty())
        assertTrue(db.titles().listExistingUnwatchedSeriesKeys(listOf(sWatchedNewer)).isEmpty())
    }

    /** Review #5: 20,000-file library + 1,000-episode series linear-time GROUP BY & PK lookup benchmark. */
    @Test
    fun largeLibrary20kFilesAnd1000EpisodeSeries_queriesCompleteFast() = runBlocking {
        val titles = ArrayList<TitleEntity>(500)
        val files = ArrayList<LibraryFileEntity>(20_000)
        val progress = ArrayList<WatchProgress>(2_500)

        // 1. 1,000-episode series with 2 versions per episode (2,000 files), 999 watched + ep 1000 unwatched -> UNWATCHED
        val megaUnwatched = "tmdb:tv:mega_unwatched"
        titles += TitleEntity(megaUnwatched, TitleKind.SERIES.name, title = "千集未看完", language = "zh-CN", provider = "TMDB", fetchedAt = 1, addedAt = 1, lastAddedAt = 999_999L)
        for (ep in 1..1000) {
            val s = ((ep - 1) / 100) + 1
            val e = ((ep - 1) % 100) + 1
            val lId = "mu_l_$ep"
            val wId = "mu_w_$ep"
            files += LibraryFileEntity(LocalVideoSource.ID, lId, "/TV/Mega1", "e$ep.mkv", 100, 1, parsedTitle = "Mega1", guessKind = GuessKind.EPISODE.name, titleKey = megaUnwatched, season = s, episode = e, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1f, locked = false, firstSeenAt = ep.toLong(), lastSeenAt = ep.toLong())
            files += LibraryFileEntity(WebDavSource.ID, wId, "/TV/Mega1", "e$ep.mkv", 100, 1, parsedTitle = "Mega1", guessKind = GuessKind.EPISODE.name, titleKey = megaUnwatched, season = s, episode = e, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1f, locked = false, firstSeenAt = ep.toLong(), lastSeenAt = ep.toLong())
            if (ep <= 999) {
                progress += WatchProgress(LocalVideoSource.ID, lId, "e$ep", 2_500_000L, 2_500_000L, 10_000L + ep)
            }
        }

        // 2. 1,000-episode series ALL watched (1,000 files) -> WATCHED (excluded!)
        val megaWatched = "tmdb:tv:mega_watched"
        titles += TitleEntity(megaWatched, TitleKind.SERIES.name, title = "千集已看完", language = "zh-CN", provider = "TMDB", fetchedAt = 1, addedAt = 1, lastAddedAt = 1_000_000L)
        for (ep in 1..1000) {
            val s = ((ep - 1) / 100) + 1
            val e = ((ep - 1) % 100) + 1
            val id = "mw_$ep"
            files += LibraryFileEntity(LocalVideoSource.ID, id, "/TV/Mega2", "e$ep.mkv", 100, 1, parsedTitle = "Mega2", guessKind = GuessKind.EPISODE.name, titleKey = megaWatched, season = s, episode = e, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1f, locked = false, firstSeenAt = ep.toLong(), lastSeenAt = ep.toLong())
            progress += WatchProgress(LocalVideoSource.ID, id, "e$ep", 2_500_000L, 2_500_000L, 20_000L + ep)
        }

        // 3. Fill remaining 17,000 files across 340 series (50 eps each) + movies to reach 20,000 files total
        for (showIdx in 1..300) {
            val tk = "tmdb:tv:s_$showIdx"
            titles += TitleEntity(tk, TitleKind.SERIES.name, title = "Series $showIdx", language = "zh-CN", provider = "TMDB", fetchedAt = 1, addedAt = 1, lastAddedAt = showIdx.toLong() * 100L)
            for (ep in 1..50) {
                files += LibraryFileEntity(LocalVideoSource.ID, "s${showIdx}_e$ep", "/TV/$showIdx", "e$ep.mkv", 100, 1, parsedTitle = "S$showIdx", guessKind = GuessKind.EPISODE.name, titleKey = tk, season = 1, episode = ep, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1f, locked = false, firstSeenAt = 1, lastSeenAt = 1)
            }
        }
        for (mIdx in 1..2000) {
            val tk = "tmdb:movie:m_$mIdx"
            titles += TitleEntity(tk, TitleKind.MOVIE.name, title = "Movie $mIdx", language = "zh-CN", provider = "TMDB", fetchedAt = 1, addedAt = 1, lastAddedAt = mIdx.toLong() * 10L)
            files += LibraryFileEntity(LocalVideoSource.ID, "m_$mIdx", "/Movies", "m$mIdx.mkv", 100, 1, parsedTitle = "M$mIdx", guessKind = GuessKind.MOVIE.name, titleKey = tk, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1f, locked = false, firstSeenAt = 1, lastSeenAt = 1)
        }
        assertEquals(20_000, files.size)

        db.titles().upsertAll(titles)
        for (chunk in files.chunked(2000)) db.libraryFiles().upsertAll(chunk)
        for (wp in progress) db.progress().upsert(wp)

        val t0 = System.nanoTime()
        val seriesRows = db.titles().queryHomeUnwatchedSeries(HomeRowLimits.SERIES)
        val seriesMs = (System.nanoTime() - t0) / 1_000_000L

        val t1 = System.nanoTime()
        val existingSeries = db.titles().listExistingUnwatchedSeriesKeys(listOf(megaUnwatched, megaWatched, "tmdb:tv:s_1"))
        val existingSeriesMs = (System.nanoTime() - t1) / 1_000_000L

        val t2 = System.nanoTime()
        val movieRows = db.titles().queryHomeUnwatchedMovies(HomeRowLimits.MOVIES)
        val moviesMs = (System.nanoTime() - t2) / 1_000_000L

        val t3 = System.nanoTime()
        val pkLookup = db.libraryFiles().listActiveBySourceAndItemIds(LocalVideoSource.ID, (1..200).map { "mu_l_$it" })
        val pkLookupMs = (System.nanoTime() - t3) / 1_000_000L

        println("P6_BENCHMARK_20K_SQL: seriesMs=$seriesMs existingSeriesMs=$existingSeriesMs moviesMs=$moviesMs pkLookupMs=$pkLookupMs")
        assertEquals(30, seriesRows.size)
        assertEquals(megaUnwatched, seriesRows.first().titleKey)
        assertTrue(seriesRows.none { it.titleKey == megaWatched })
        assertEquals(setOf(megaUnwatched, "tmdb:tv:s_1"), existingSeries.toSet())
        assertEquals(30, movieRows.size)
        assertEquals(200, pkLookup.size)

        // Generous ceiling proving linear GROUP BY & PK lookup (not O(E^2) or full table scan)
        assertTrue("queryHomeUnwatchedSeries took ${seriesMs}ms (> 3000ms)", seriesMs < 3000L)
        assertTrue("listExistingUnwatchedSeriesKeys took ${existingSeriesMs}ms (> 1500ms)", existingSeriesMs < 1500L)
        assertTrue("queryHomeUnwatchedMovies took ${moviesMs}ms (> 1500ms)", moviesMs < 1500L)
        assertTrue("listActiveBySourceAndItemIds took ${pkLookupMs}ms (> 500ms)", pkLookupMs < 500L)
    }

    /** Review minor #20: WatchProgress revision signal does not collide on equal MAX(updatedAt)+COUNT sums. */
    @Test
    fun watchProgressRevisionSignal_distinguishesEqualSumMutations() = runBlocking {
        db.progress().upsert(WatchProgress(LocalVideoSource.ID, "a", "A", 100_000L, 1_000_000L, 1000L))
        db.progress().upsert(WatchProgress(LocalVideoSource.ID, "b", "B", 100_000L, 1_000_000L, 900L))
        val sig1 = db.progress().observeRevisionSignal().first()

        // Delete "b" (COUNT 2->1) and bump "a" updatedAt by +1 (MAX 1000->1001): old MAX+COUNT would collide!
        db.progress().delete(LocalVideoSource.ID, "b")
        db.progress().upsert(WatchProgress(LocalVideoSource.ID, "a", "A", 100_000L, 1_000_000L, 1001L))
        val sig2 = db.progress().observeRevisionSignal().first()

        assertTrue("Revision signals must differ: sig1=$sig1 sig2=$sig2", sig1 != sig2)
    }

    /** P6 R2 residual #1: deleting a plugin instance/package deletes its title_prefs prefix cleanly without touching other keys. */
    @Test
    fun titlePrefsDeleteByPrefix_removesPluginPrefsOnly() = runBlocking {
        val jf1 = PluginFavoriteKey.encode("plugin:jf", "item1")
        val jf2 = PluginFavoriteKey.encode("plugin:jf", "item2")
        val otherPlugin = PluginFavoriteKey.encode("plugin:emby", "item1")
        val libMovie = "tmdb:movie:100"

        db.titlePrefs().setFavorite(jf1, 100L)
        db.titlePrefs().setFavorite(jf2, 200L)
        db.titlePrefs().setFavorite(otherPlugin, 300L)
        db.titlePrefs().setFavorite(libMovie, 400L)

        val deleted = db.titlePrefs().deleteByTitleKeyPrefix(PluginFavoriteKey.sourcePrefix("plugin:jf"))
        assertEquals(2, deleted)
        assertNull(db.titlePrefs().get(jf1))
        assertNull(db.titlePrefs().get(jf2))
        assertEquals(300L, db.titlePrefs().get(otherPlugin)?.favoriteAt)
        assertEquals(400L, db.titlePrefs().get(libMovie)?.favoriteAt)
    }

    /**
     * P6 R2 residual #4 (adopted from P6R2ReviewProbeTest): 16-case series SQL semantics edge cases
     * verifying specials-only, unnumbered per-file, multi-version latest progress, missing watched
     * version, zero-duration progress, season=null == 1, episode=0, span E1-E2, tie updatedAt, and
     * newer resumable overriding older watched.
     */
    @Test
    fun seriesSqlEdgeCases_16CasesMatchLatestProgressSemantics() = runBlocking {
        val localSrc = LocalVideoSource.ID
        val webdavSrc = WebDavSource.ID
        fun series(key: String, added: Long) = TitleEntity(
            titleKey = key,
            kind = TitleKind.SERIES.name,
            title = key,
            language = "zh-CN",
            provider = "TMDB",
            fetchedAt = 1,
            addedAt = 1,
            lastAddedAt = added,
        )
        fun f(src: String, id: String, key: String, s: Int?, e: Int?, end: Int? = null, missing: Long? = null) =
            LibraryFileEntity(
                sourceId = src,
                itemId = id,
                folderPath = "/TV",
                fileName = "$id.mkv",
                sizeBytes = 100,
                modifiedAt = 1,
                parsedTitle = key,
                guessKind = GuessKind.EPISODE.name,
                titleKey = key,
                season = s,
                episode = e,
                episodeEnd = end,
                matchState = MatchState.MATCHED.name,
                matchSource = MatchSource.TMDB.name,
                confidence = 1f,
                locked = false,
                firstSeenAt = 1,
                lastSeenAt = 1,
                missingSince = missing,
            )
        fun watched(src: String, id: String, at: Long) = WatchProgress(src, id, id, 3_000_000L, 3_000_000L, at)
        fun resumable(src: String, id: String, at: Long) = WatchProgress(src, id, id, 600_000L, 3_000_000L, at)

        val keys = (1..16).map { "tv:e$it" }
        db.titles().upsertAll(keys.mapIndexed { i, k -> series(k, 1000L - i) })
        val files = listOf(
            f(localSrc, "e1a", "tv:e1", 0, 1),                                        // only specials, unwatched -> include
            f(localSrc, "e2a", "tv:e2", 0, 1),                                        // only specials, watched -> exclude
            f(localSrc, "e3a", "tv:e3", 1, 1), f(localSrc, "e3b", "tv:e3", 0, 1),     // regular watched + special unwatched -> exclude
            f(localSrc, "e4a", "tv:e4", 1, null), f(localSrc, "e4b", "tv:e4", 1, null), // unnumbered, one watched -> include
            f(localSrc, "e5a", "tv:e5", 1, null), f(localSrc, "e5b", "tv:e5", 1, null), // unnumbered both watched -> exclude
            f(localSrc, "e6a", "tv:e6", 1, 1), f(webdavSrc, "e6b", "tv:e6", 1, 1),    // multi-version, one watched other untouched -> exclude
            f(localSrc, "e7a", "tv:e7", 1, 1, missing = 5), f(webdavSrc, "e7b", "tv:e7", 1, 1), // watched version missing -> include
            f(localSrc, "e8a", "tv:e8", 1, 1),                                        // zero-duration progress -> include
            f(localSrc, "e9a", "tv:e9", null, 1), f(webdavSrc, "e9b", "tv:e9", 1, 1), // season null == season 1 slot -> exclude
            f(localSrc, "e10a", "tv:e10", 1, 1, missing = 5),                         // all missing -> exclude
            f(localSrc, "e11a", "tv:e11", 1, 0), f(localSrc, "e11b", "tv:e11", 1, 0), // episode 0 treated per-file -> include
            f(localSrc, "e12a", "tv:e12", 1, 1, end = 2),                             // span E1-E2 watched -> exclude
            f(localSrc, "e13a", "tv:e13", 1, 1), f(webdavSrc, "e13b", "tv:e13", 1, 1), // older watched, newer resumable -> include
            f(localSrc, "e14a", "tv:e14", 1, 1), f(webdavSrc, "e14b", "tv:e14", 1, 1), // tie updatedAt watched vs resumable -> exclude
            f(localSrc, "e15a", "tv:e15", 1, 1, missing = 5), f(localSrc, "e15b", "tv:e15", 0, 1), // regular missing, special present -> include
            f(localSrc, "e16a", "tv:e16", 1, 1), f(webdavSrc, "e16b", "tv:e16", 1, 1), // newer watched, older resumable -> exclude
        )
        db.libraryFiles().upsertAll(files)
        listOf(
            watched(localSrc, "e2a", 10), watched(localSrc, "e3a", 10), watched(localSrc, "e4a", 10),
            watched(localSrc, "e5a", 10), watched(localSrc, "e5b", 10), watched(localSrc, "e6a", 10),
            watched(localSrc, "e7a", 10), WatchProgress(localSrc, "e8a", "x", 0, 0, 10),
            watched(localSrc, "e9a", 10), watched(localSrc, "e10a", 10), watched(localSrc, "e11a", 10),
            watched(localSrc, "e12a", 10), watched(localSrc, "e13a", 10), resumable(webdavSrc, "e13b", 20),
            watched(localSrc, "e14a", 10), resumable(webdavSrc, "e14b", 10),
            watched(localSrc, "e16a", 20), resumable(webdavSrc, "e16b", 10),
        ).forEach { db.progress().upsert(it) }

        val expected = setOf("tv:e1", "tv:e4", "tv:e7", "tv:e8", "tv:e11", "tv:e13", "tv:e15")
        assertEquals(expected, db.titles().queryHomeUnwatchedSeries(100).map { it.titleKey }.toSet())
        assertEquals(expected, db.titles().listExistingUnwatchedSeriesKeys(keys).toSet())
    }

    /** P6 R2 residual #4: 20,000-file timing upper-bound with 3x1000-ep fully watched multi-version series. */
    @Test
    fun seriesSqlTiming_20kFilesWith3FullyWatched1000EpSeries_staysFast() = runBlocking {
        val titles = ArrayList<TitleEntity>()
        val files = ArrayList<LibraryFileEntity>(20_000)
        val prog = ArrayList<WatchProgress>(3_000)
        for (m in 1..3) {
            val k = "tv:mega$m"
            titles += TitleEntity(k, TitleKind.SERIES.name, title = k, language = "zh-CN", provider = "TMDB", fetchedAt = 1, addedAt = 1, lastAddedAt = 1_000_000L + m)
            for (ep in 1..1000) {
                val s = (ep - 1) / 100 + 1
                val e = (ep - 1) % 100 + 1
                files += LibraryFileEntity(LocalVideoSource.ID, "${k}_l$ep", "/TV", "${k}_l$ep.mkv", 100, 1, parsedTitle = k, guessKind = GuessKind.EPISODE.name, titleKey = k, season = s, episode = e, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1f, locked = false, firstSeenAt = 1, lastSeenAt = 1)
                files += LibraryFileEntity(WebDavSource.ID, "${k}_w$ep", "/TV", "${k}_w$ep.mkv", 100, 1, parsedTitle = k, guessKind = GuessKind.EPISODE.name, titleKey = k, season = s, episode = e, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1f, locked = false, firstSeenAt = 1, lastSeenAt = 1)
                prog += WatchProgress(LocalVideoSource.ID, "${k}_l$ep", "${k}_l$ep", 3_000_000L, 3_000_000L, 10_000L + ep)
            }
        }
        for (i in 1..280) {
            val k = "tv:s$i"
            titles += TitleEntity(k, TitleKind.SERIES.name, title = k, language = "zh-CN", provider = "TMDB", fetchedAt = 1, addedAt = 1, lastAddedAt = i.toLong())
            for (ep in 1..50) {
                files += LibraryFileEntity(LocalVideoSource.ID, "${k}_$ep", "/TV", "${k}_$ep.mkv", 100, 1, parsedTitle = k, guessKind = GuessKind.EPISODE.name, titleKey = k, season = 1, episode = ep, matchState = MatchState.MATCHED.name, matchSource = MatchSource.TMDB.name, confidence = 1f, locked = false, firstSeenAt = 1, lastSeenAt = 1)
            }
        }
        assertEquals(20_000, files.size)
        db.titles().upsertAll(titles)
        for (c in files.chunked(2000)) db.libraryFiles().upsertAll(c)
        prog.forEach { db.progress().upsert(it) }

        repeat(2) { db.titles().queryHomeUnwatchedSeries(30) } // warm
        val t0 = System.nanoTime()
        val top30 = db.titles().queryHomeUnwatchedSeries(30).map { it.titleKey }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertEquals((280 downTo 251).map { "tv:s$it" }, top30)
        assertTrue("queryHomeUnwatchedSeries on 20k files took ${elapsedMs}ms (> 3000ms)", elapsedMs < 3000L)
    }
}
