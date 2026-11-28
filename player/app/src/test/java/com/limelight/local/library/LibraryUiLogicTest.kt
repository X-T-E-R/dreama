package com.limelight.local.library

import android.app.Application
import androidx.room.Room
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WatchProgress
import com.limelight.local.media.WebDavSource
import kotlinx.coroutines.flow.first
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryUiLogicTest {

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
        db.close()
    }

    // ---- GeneratedPosterSpec ----

    @Test
    fun generatedPosterSpec_hasExactEightTintsAndDeterministicSelection() {
        assertEquals(8, GeneratedPosterSpec.TINT_HEXES.size)
        val first = GeneratedPosterSpec.tintColorHex("tmdb:movie:438631")
        val second = GeneratedPosterSpec.tintColorHex("tmdb:movie:438631")
        assertEquals(first, second)
        assertTrue(first in GeneratedPosterSpec.TINT_HEXES)
        // Edge hash: String with Int.MIN_VALUE hashCode ("polygenelubricants") must not throw
        val minHashTint = GeneratedPosterSpec.tintColorHex("polygenelubricants")
        assertTrue(minHashTint in GeneratedPosterSpec.TINT_HEXES)
    }

    @Test
    fun generatedPosterSpec_monogramHandlesCjkLatinPunctuationAndBlank() {
        assertEquals("沙", GeneratedPosterSpec.monogram("沙丘"))
        assertEquals("D", GeneratedPosterSpec.monogram("dune"))
        assertEquals("2", GeneratedPosterSpec.monogram("  [2001] Space Odyssey"))
        assertEquals("", GeneratedPosterSpec.monogram("   "))
    }

    // ---- FileKeyCodec ----

    @Test
    fun fileKeyCodec_losslessRoundTripWithSlashesAndColons_andLegacyFallback() {
        val pairs = listOf(
            LocalVideoSource.ID to "v:42",
            WebDavSource.ID to "/Movies/Dune (2021)/Dune.2021.2160p.mkv",
            "plugin:jellyfin:1" to "item:abc/def:99",
        )
        for ((src, item) in pairs) {
            val encoded = FileKeyCodec.encode(src, item)
            assertEquals(src to item, FileKeyCodec.decode(encoded))
        }
        // Legacy format "<sourceId>/<itemId>" still decodes cleanly
        assertEquals("webdav" to "/Movies/a.mkv", FileKeyCodec.decode("webdav//Movies/a.mkv"))
        assertEquals("local" to "v:9", FileKeyCodec.decode("local/v:9"))
        assertNull(FileKeyCodec.decode(null))
        assertNull(FileKeyCodec.decode(""))
    }

    // ---- LibraryWatchState ----

    @Test
    fun watchState_distinguishesResumableWatchedAndUnstarted() {
        val unstarted = WatchProgress("local", "v:1", "Film", positionMs = 15_000L, durationMs = 7_200_000L, updatedAt = 1L)
        assertFalse(LibraryWatchState.isResumable(unstarted))
        assertFalse(LibraryWatchState.isWatched(unstarted))

        val mid = WatchProgress("local", "v:1", "Film", positionMs = 1_800_000L, durationMs = 7_200_000L, updatedAt = 2L)
        assertTrue(LibraryWatchState.isResumable(mid))
        assertFalse(LibraryWatchState.isWatched(mid))

        val nearEnd = WatchProgress("local", "v:1", "Film", positionMs = 7_000_000L, durationMs = 7_200_000L, updatedAt = 3L)
        assertFalse(LibraryWatchState.isResumable(nearEnd))
        assertTrue(LibraryWatchState.isWatched(nearEnd))

        // Short clip (< 60s): 95% is watched, 10% is not watched
        val shortDone = WatchProgress("local", "v:2", "Clip", positionMs = 19_000L, durationMs = 20_000L, updatedAt = 4L)
        val shortEarly = WatchProgress("local", "v:2", "Clip", positionMs = 2_000L, durationMs = 20_000L, updatedAt = 5L)
        assertTrue(LibraryWatchState.isWatched(shortDone))
        assertFalse(LibraryWatchState.isWatched(shortEarly))
    }

    // ---- LibraryVersionSelector ----

    @Test
    fun movieVersionSelector_respectsStrictPriorityOrder() {
        val local1080 = sampleMovieFile(LocalVideoSource.ID, "v:1", height = 1080, sizeBytes = 4_000_000_000L)
        val webdav4k = sampleMovieFile(WebDavSource.ID, "/Dune.4K.mkv", height = 2160, sizeBytes = 20_000_000_000L)
        val webdav720 = sampleMovieFile(WebDavSource.ID, "/Dune.720p.mkv", height = 720, sizeBytes = 2_000_000_000L)
        val files = listOf(webdav720, webdav4k, local1080)
        val sourceOrder = listOf(LocalVideoSource.ID, WebDavSource.ID)

        // 4. Resolution within same source when only WebDAV files present
        assertEquals(
            webdav4k,
            LibraryVersionSelector.pickDefaultVersion(listOf(webdav720, webdav4k), null, emptyMap(), sourceOrder),
        )

        // 3. Source order beats resolution when neither has progress or explicit pref
        assertEquals(
            local1080,
            LibraryVersionSelector.pickDefaultVersion(files, null, emptyMap(), sourceOrder),
        )

        // 2. Most recently played beats source order
        val progressMap = mapOf(
            (WebDavSource.ID to webdav4k.itemId) to WatchProgress(
                WebDavSource.ID, webdav4k.itemId, "Dune", 1_200_000L, 9_000_000L, updatedAt = 500L,
            ),
        )
        assertEquals(
            webdav4k,
            LibraryVersionSelector.pickDefaultVersion(files, null, progressMap, sourceOrder),
        )

        // 1. User's explicit preferredFile beats everything else
        val prefs = TitlePrefsEntity(
            titleKey = "tmdb:movie:438631",
            preferredFile = FileKeyCodec.encode(WebDavSource.ID, webdav720.itemId),
        )
        assertEquals(
            webdav720,
            LibraryVersionSelector.pickDefaultVersion(files, prefs, progressMap, sourceOrder),
        )
    }

    @Test
    fun movieVersionSelector_twoPercentDurationCarryOverBoundary() {
        val fromFile = sampleMovieFile(WebDavSource.ID, "/Dune.4K.mkv", height = 2160, durationMs = 10_000_000L)
        val fromProgress = WatchProgress(
            WebDavSource.ID, fromFile.itemId, "Dune", positionMs = 4_000_000L, durationMs = 10_000_000L, updatedAt = 100L,
        )

        // 1.9% diff -> carries over 4_000_000L
        val closeFile = sampleMovieFile(LocalVideoSource.ID, "v:1", height = 1080, durationMs = 10_190_000L)
        assertTrue(LibraryVersionSelector.areDurationsWithinTwoPercent(fromFile, fromProgress, closeFile, null))
        assertEquals(
            4_000_000L,
            LibraryVersionSelector.computeSwitchResumePositionMs(fromFile, fromProgress, closeFile, null),
        )

        // Exact 2.0% diff (200_000 / 10_000_000 == 0.02, NOT strictly < 0.02) -> does NOT carry over
        val exactTwoPct = sampleMovieFile(LocalVideoSource.ID, "v:2", height = 1080, durationMs = 9_800_000L)
        assertFalse(LibraryVersionSelector.areDurationsWithinTwoPercent(fromFile, fromProgress, exactTwoPct, null))
        assertEquals(
            0L,
            LibraryVersionSelector.computeSwitchResumePositionMs(fromFile, fromProgress, exactTwoPct, null),
        )

        // 5% diff (director's cut) with its own resumable progress -> uses target's own progress
        val dirCut = sampleMovieFile(LocalVideoSource.ID, "v:3", height = 1080, durationMs = 10_500_000L)
        val dirCutProg = WatchProgress(
            LocalVideoSource.ID, dirCut.itemId, "Dune", positionMs = 1_500_000L, durationMs = 10_500_000L, updatedAt = 50L,
        )
        assertEquals(
            1_500_000L,
            LibraryVersionSelector.computeSwitchResumePositionMs(fromFile, fromProgress, dirCut, dirCutProg),
        )

        // Unknown target duration -> does NOT carry over
        val unknownDur = sampleMovieFile(LocalVideoSource.ID, "v:4", height = 1080, durationMs = null)
        assertFalse(LibraryVersionSelector.areDurationsWithinTwoPercent(fromFile, fromProgress, unknownDur, null))
        assertEquals(
            0L,
            LibraryVersionSelector.computeSwitchResumePositionMs(fromFile, fromProgress, unknownDur, null),
        )

        // Fallback version skips unavailable sources
        val fallback = LibraryVersionSelector.pickFallbackVersion(
            current = fromFile,
            files = listOf(fromFile, closeFile),
            sourceOrder = listOf(WebDavSource.ID, LocalVideoSource.ID),
            unavailableSourceIds = setOf(WebDavSource.ID),
        )
        assertEquals(closeFile, fallback)
        assertNull(
            LibraryVersionSelector.pickFallbackVersion(
                current = fromFile,
                files = listOf(fromFile, closeFile),
                sourceOrder = listOf(WebDavSource.ID, LocalVideoSource.ID),
                unavailableSourceIds = setOf(WebDavSource.ID, LocalVideoSource.ID),
            ),
        )
    }

    // ---- LibrarySeriesResolver ----

    @Test
    fun seriesResolver_mergesSourcesFillsGapsOrdersSpecialsLastAndPicksNextTarget() {
        val files = listOf(
            // Preferred source "webdav" has S01E01 (1080p & 2160p) and S01E03; missing S01E02!
            sampleEpFile(WebDavSource.ID, "/Show/S01E01.1080p.mkv", season = 1, episode = 1, height = 1080),
            sampleEpFile(WebDavSource.ID, "/Show/S01E01.2160p.mkv", season = 1, episode = 1, height = 2160),
            sampleEpFile(WebDavSource.ID, "/Show/S01E03.mkv", season = 1, episode = 3, height = 2160),
            // Local source has S01E02 (gap filler!) and S02E01 + Specials S00E01
            sampleEpFile(LocalVideoSource.ID, "v:102", season = 1, episode = 2, height = 1080),
            sampleEpFile(LocalVideoSource.ID, "v:201", season = 2, episode = 1, height = 1080),
            sampleEpFile(LocalVideoSource.ID, "v:001", season = 0, episode = 1, height = 1080),
        )
        val seasonsMeta = listOf(
            TitleSeasonEntity("tmdb:tv:100", season = 0, name = "Specials", episodeCount = 2),
            TitleSeasonEntity("tmdb:tv:100", season = 1, name = "Season 1", episodeCount = 12),
            TitleSeasonEntity("tmdb:tv:100", season = 2, name = "Season 2", episodeCount = 10),
        )
        val prefs = TitlePrefsEntity(titleKey = "tmdb:tv:100", preferredSourceId = WebDavSource.ID)

        // User finished S01E01 on WebDAV -> primary target should advance to S01E02 (gap-filled from Local!)
        val progress = mapOf(
            (WebDavSource.ID to "/Show/S01E01.2160p.mkv") to WatchProgress(
                WebDavSource.ID, "/Show/S01E01.2160p.mkv", "Show", 2_700_000L, 2_700_000L, updatedAt = 1000L,
            ),
        )

        val resolved = LibrarySeriesResolver.resolve(
            files = files,
            seasonsMeta = seasonsMeta,
            episodesMeta = emptyList(),
            prefs = prefs,
            progressByFile = progress,
            sourceOrder = listOf(LocalVideoSource.ID, WebDavSource.ID),
        )

        assertTrue(resolved.hasMultipleSources)
        assertEquals(WebDavSource.ID, resolved.effectivePreferredSourceId)
        // Regular seasons ascending, Specials (0) last
        assertEquals(listOf(1, 2, 0), resolved.seasons.map { it.seasonNumber })

        val s1 = resolved.season(1)!!
        assertEquals(3, s1.ownedCount)
        assertEquals(12, s1.tmdbEpisodeCount)
        // S01E01 picks 2160p within preferred source
        assertEquals("/Show/S01E01.2160p.mkv", s1.episodes[0].file.itemId)
        // S01E02 auto-filled from Local
        assertEquals(LocalVideoSource.ID, s1.episodes[1].file.sourceId)
        assertEquals("v:102", s1.episodes[1].file.itemId)
        // Primary target advances to S01E02
        val target = resolved.primaryTarget!!
        assertEquals(SeriesTargetAction.PLAY_NEXT, target.action)
        assertEquals(1, target.seasonNumber)
        assertEquals(2, target.episode.episodeNumber)
        // Scroll index leaves 1 watched episode (S01E01) peeking on the left -> index 0
        assertEquals(0, resolved.initialScrollIndexFor(1))

        // Finishing last regular episode (S02E01) must NOT auto-roll into Specials (season 0)
        val finishedAllRegular = mapOf(
            (LocalVideoSource.ID to "v:201") to WatchProgress(
                LocalVideoSource.ID, "v:201", "Show", 2_700_000L, 2_700_000L, updatedAt = 5000L,
            ),
        )
        val afterFinal = LibrarySeriesResolver.resolve(
            files = files,
            seasonsMeta = seasonsMeta,
            episodesMeta = emptyList(),
            prefs = prefs,
            progressByFile = finishedAllRegular,
            sourceOrder = listOf(LocalVideoSource.ID, WebDavSource.ID),
        )
        val afterTarget = afterFinal.primaryTarget
        assertNotNull(afterTarget)
        assertEquals(1, afterTarget!!.seasonNumber)
        assertEquals(1, afterTarget.episode.episodeNumber)
    }

    // ---- Confidence & Rating & Deduplication ----

    @Test
    fun confidenceAndRatingThresholds_matchSpecBoundaries() {
        val low59 = sampleMovieFile("local", "v:1", confidence = 0.59f)
        val low60 = sampleMovieFile("local", "v:2", confidence = 0.60f)
        val low84 = sampleMovieFile("local", "v:3", confidence = 0.84f)
        val high85 = sampleMovieFile("local", "v:4", confidence = 0.85f)
        val locked70 = sampleMovieFile("local", "v:5", confidence = 0.70f, locked = true)
        val user70 = sampleMovieFile("local", "v:6", confidence = 0.70f, matchSource = MatchSource.USER.name)

        assertFalse(LibraryConfidence.isLowConfidence(low59))
        assertTrue(LibraryConfidence.isLowConfidence(low60))
        assertTrue(LibraryConfidence.isLowConfidence(low84))
        assertFalse(LibraryConfidence.isLowConfidence(high85))
        assertFalse(LibraryConfidence.isLowConfidence(locked70))
        assertFalse(LibraryConfidence.isLowConfidence(user70))

        assertNull(LibraryRating.displayRating(8.5f, voteCount = 19, provider = "tmdb"))
        assertEquals(8.5f, LibraryRating.displayRating(8.5f, voteCount = 20, provider = "tmdb"))
        assertNull(LibraryRating.displayRating(8.5f, voteCount = null, provider = "tmdb"))
        assertEquals(7.8f, LibraryRating.displayRating(7.8f, voteCount = null, provider = "nfo"))
    }

    // ---- Room DAO Pagination, Multi-Source Filter, Sorting, Playback Facts & Scale ----

    @Test
    fun roomPagination_multiSourceFilteringSortingAndPlaybackFacts() = runBlocking {
        val titleDao = db.titles()
        val fileDao = db.libraryFiles()
        val progressDao = db.progress()

        // Movie A exists on BOTH local and webdav; Movie B only on webdav (low votes); Movie C only on local
        titleDao.upsertAll(
            listOf(
                TitleEntity(
                    titleKey = "tmdb:movie:1",
                    kind = TitleKind.MOVIE.name,
                    title = "B Film",
                    year = 2021,
                    rating = 8.4f,
                    voteCount = 2500,
                    language = "zh-CN",
                    provider = "tmdb",
                    fetchedAt = 100L,
                    addedAt = 100L,
                    lastAddedAt = 300L,
                ),
                TitleEntity(
                    titleKey = "tmdb:movie:2",
                    kind = TitleKind.MOVIE.name,
                    title = "A Film",
                    year = 2024,
                    rating = 9.5f,
                    voteCount = 12, // < 20 votes -> must sort AFTER rated movies!
                    language = "zh-CN",
                    provider = "tmdb",
                    fetchedAt = 100L,
                    addedAt = 100L,
                    lastAddedAt = 100L,
                ),
                TitleEntity(
                    titleKey = "tmdb:movie:3",
                    kind = TitleKind.MOVIE.name,
                    title = "C Film",
                    year = 2019,
                    rating = 7.9f,
                    voteCount = 500,
                    language = "zh-CN",
                    provider = "tmdb",
                    fetchedAt = 100L,
                    addedAt = 100L,
                    lastAddedAt = 200L,
                ),
            ),
        )
        fileDao.upsertAll(
            listOf(
                sampleMovieFile(LocalVideoSource.ID, "v:1", titleKey = "tmdb:movie:1", height = 1080, durationMs = null),
                sampleMovieFile(WebDavSource.ID, "/B.mkv", titleKey = "tmdb:movie:1", height = 2160),
                sampleMovieFile(WebDavSource.ID, "/A.mkv", titleKey = "tmdb:movie:2", height = 1080),
                sampleMovieFile(LocalVideoSource.ID, "v:3", titleKey = "tmdb:movie:3", height = 1080),
                // One Other video (`titleKey == null`)
                LibraryFileEntity(
                    sourceId = LocalVideoSource.ID,
                    itemId = "v:99",
                    folderPath = "/DCIM",
                    fileName = "Trip_2025.mp4",
                    sizeBytes = 500_000_000L,
                    modifiedAt = 500L,
                    parsedTitle = "Trip 2025",
                    parsedYear = 2025,
                    guessKind = GuessKind.OTHER.name,
                    titleKey = null,
                    matchState = MatchState.OTHER.name,
                    matchSource = MatchSource.NONE.name,
                    confidence = 0f,
                    locked = false,
                    firstSeenAt = 500L,
                    lastSeenAt = 500L,
                ),
            ),
        )

        // All sources -> 3 unique movies (Movie 1 is deduplicated!)
        assertEquals(3, titleDao.observeActiveTitleCount(TitleKind.MOVIE.name, null).first())
        // Filter by local -> Movie 1 + Movie 3 (2); filter by webdav -> Movie 1 + Movie 2 (2)
        assertEquals(2, titleDao.observeActiveTitleCount(TitleKind.MOVIE.name, LocalVideoSource.ID).first())
        assertEquals(2, titleDao.observeActiveTitleCount(TitleKind.MOVIE.name, WebDavSource.ID).first())

        val countsBySrc = titleDao.observeActiveTitleCountsBySource(TitleKind.MOVIE.name).first()
            .associate { it.sourceId to it.itemCount }
        assertEquals(mapOf(LocalVideoSource.ID to 2, WebDavSource.ID to 2), countsBySrc)

        // Sort orders
        assertEquals(
            listOf("tmdb:movie:1", "tmdb:movie:3", "tmdb:movie:2"),
            titleDao.queryActiveTitlePageByRecent(TitleKind.MOVIE.name, null, 10, 0).map { it.titleKey },
        )
        assertEquals(
            listOf("tmdb:movie:2", "tmdb:movie:1", "tmdb:movie:3"),
            titleDao.queryActiveTitlePageByName(TitleKind.MOVIE.name, null, 10, 0).map { it.titleKey },
        )
        assertEquals(
            listOf("tmdb:movie:2", "tmdb:movie:1", "tmdb:movie:3"),
            titleDao.queryActiveTitlePageByYear(TitleKind.MOVIE.name, null, 10, 0).map { it.titleKey },
        )
        // Rating sort pushes voteCount < 20 ("tmdb:movie:2") to the end even though rating=9.5
        assertEquals(
            listOf("tmdb:movie:1", "tmdb:movie:3", "tmdb:movie:2"),
            titleDao.queryActiveTitlePageByRating(TitleKind.MOVIE.name, null, 10, 0).map { it.titleKey },
        )

        // Other videos count & query
        assertEquals(1, fileDao.observeOtherVideoCount(null).first())
        assertEquals(1, fileDao.observeOtherVideoCount(LocalVideoSource.ID).first())
        assertEquals(0, fileDao.observeOtherVideoCount(WebDavSource.ID).first())
        assertEquals("v:99", fileDao.queryOtherVideosPageByRecent(null, 10, 0).single().itemId)

        // updatePlaybackFacts writes real duration & height over filename guesses
        fileDao.updatePlaybackFacts(LocalVideoSource.ID, "v:1", durationMs = 9_312_000L, height = 2160)
        val updated = fileDao.get(LocalVideoSource.ID, "v:1")!!
        assertEquals(9_312_000L, updated.durationMs)
        assertEquals(2160, updated.height)
        assertEquals("tmdb:movie:1", fileDao.getTitleKey(LocalVideoSource.ID, "v:1"))

        // observeForTitle returns only progress for files belonging to that titleKey
        progressDao.upsert(WatchProgress(LocalVideoSource.ID, "v:1", "B Film", 120_000L, 9_312_000L, 1000L))
        progressDao.upsert(WatchProgress(LocalVideoSource.ID, "v:3", "C Film", 120_000L, 6_000_000L, 2000L))
        val title1Progress = progressDao.observeForTitle("tmdb:movie:1").first()
        assertEquals(1, title1Progress.size)
        assertEquals("v:1", title1Progress.single().itemId)
    }

    @Test
    fun roomPagination_largeLibrary2500Titles_pagesCleanlyWithoutDuplicates() = runBlocking {
        val total = 2_500
        val titles = ArrayList<TitleEntity>(total)
        val files = ArrayList<LibraryFileEntity>(total)
        for (i in 1..total) {
            val key = "tmdb:movie:$i"
            titles += TitleEntity(
                titleKey = key,
                kind = TitleKind.MOVIE.name,
                title = "Movie $i",
                year = 2000 + (i % 26),
                rating = 7.0f + (i % 30) / 10f,
                voteCount = 100 + i,
                language = "zh-CN",
                provider = "tmdb",
                fetchedAt = i.toLong(),
                addedAt = i.toLong(),
                lastAddedAt = i.toLong(),
            )
            files += sampleMovieFile(WebDavSource.ID, "/Movies/m_$i.mkv", titleKey = key)
        }
        db.titles().upsertAll(titles)
        db.libraryFiles().upsertAll(files)

        assertEquals(total, db.titles().observeActiveTitleCount(TitleKind.MOVIE.name, null).first())

        val seen = LinkedHashSet<String>()
        var offset = 0
        val pageSize = 120
        while (true) {
            val page = db.titles().queryActiveTitlePageByRecent(TitleKind.MOVIE.name, null, pageSize, offset)
            if (page.isEmpty()) break
            for (row in page) {
                assertTrue("Duplicate titleKey ${row.titleKey} across pages", seen.add(row.titleKey))
            }
            offset += page.size
            if (page.size < pageSize) break
        }
        assertEquals(total, seen.size)
    }

    private fun sampleMovieFile(
        sourceId: String,
        itemId: String,
        titleKey: String = "tmdb:movie:438631",
        height: Int? = 1080,
        sizeBytes: Long = 5_000_000_000L,
        durationMs: Long? = 9_000_000L,
        confidence: Float = 0.95f,
        locked: Boolean = false,
        matchSource: String = MatchSource.TMDB.name,
    ): LibraryFileEntity = LibraryFileEntity(
        sourceId = sourceId,
        itemId = itemId,
        folderPath = "/Movies",
        fileName = itemId.substringAfterLast('/'),
        sizeBytes = sizeBytes,
        modifiedAt = 1_000L,
        durationMs = durationMs,
        height = height,
        parsedTitle = "Dune",
        parsedYear = 2021,
        guessKind = GuessKind.MOVIE.name,
        titleKey = titleKey,
        matchState = MatchState.MATCHED.name,
        matchSource = matchSource,
        confidence = confidence,
        locked = locked,
        firstSeenAt = 1_000L,
        lastSeenAt = 1_000L,
    )

    private fun sampleEpFile(
        sourceId: String,
        itemId: String,
        season: Int,
        episode: Int,
        height: Int? = 1080,
    ): LibraryFileEntity = LibraryFileEntity(
        sourceId = sourceId,
        itemId = itemId,
        folderPath = "/Show/Season $season",
        fileName = "Show.S${season.toString().padStart(2, '0')}E${episode.toString().padStart(2, '0')}.mkv",
        sizeBytes = 2_000_000_000L,
        modifiedAt = 1_000L,
        durationMs = 2_700_000L,
        height = height,
        parsedTitle = "Show",
        guessKind = GuessKind.EPISODE.name,
        titleKey = "tmdb:tv:100",
        season = season,
        episode = episode,
        matchState = MatchState.MATCHED.name,
        matchSource = MatchSource.TMDB.name,
        confidence = 0.96f,
        locked = false,
        firstSeenAt = 1_000L,
        lastSeenAt = 1_000L,
    )
}
