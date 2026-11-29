package com.limelight.local.library

import android.app.Application
import androidx.room.Room
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.SourceKind
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WatchProgress
import com.limelight.local.media.WebDavSource
import com.limelight.local.plugin.SoftwareAesSecretBox
import com.limelight.local.stream.PhoneInputCopy
import com.limelight.local.stream.PhoneInputServer
import com.limelight.local.stream.PhoneSubmitResult
import com.limelight.local.stream.XmlStringLookup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryFixMatchTest {

    private lateinit var app: Application
    private lateinit var db: WallDatabase
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient

    @Before
    fun setUp() {
        LibraryScanner.clearPlaybackHoldsForTest()
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        server = MockWebServer().apply { start() }
        http = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    @After
    fun tearDown() {
        LibraryScanner.clearPlaybackHoldsForTest()
        runCatching { server.shutdown() }
        runCatching { db.close() }
    }

    private fun newProvider(
        apiKey: String = FAKE_KEY,
        locale: Locale = Locale.SIMPLIFIED_CHINESE,
        clockMs: () -> Long = { 5_000_000L },
    ): TmdbProvider {
        val cfg = TmdbConfigStore(
            kv = InMemoryTmdbKeyValueStore(),
            secretBox = SoftwareAesSecretBox(ByteArray(32) { (it + 3).toByte() }),
            builtInApiKey = apiKey,
            localeProvider = { locale },
        )
        val base = server.url("").toString().trimEnd('/')
        val client = TmdbClient(
            config = cfg,
            httpClient = http,
            officialApiBases = listOf(base),
            ioDispatcher = Dispatchers.IO,
            clock = clockMs,
            sleeper = {},
        )
        return TmdbProvider(client)
    }

    private fun newManager(
        provider: TmdbProvider = newProvider(),
        clockMs: () -> Long = { 5_000_000L },
    ): LibraryFixMatchManager = LibraryFixMatchManager(
        database = db,
        tmdbProvider = provider,
        ioDispatcher = Dispatchers.IO,
        clock = clockMs,
    )

    private fun configJson(): MockResponse = MockResponse()
        .setResponseCode(200)
        .setBody("""{"images":{"base_url":"http://image.tmdb.org/t/p/","secure_base_url":"https://image.tmdb.org/t/p/"}}""")

    private fun movieDetailJson(
        id: String,
        title: String,
        year: Int = 1998,
        overview: String = "老码头一夜大雾，两艘渔船互换了货物。",
    ): String = """
        {
          "id": $id,
          "imdb_id": "tt0123456",
          "title": "$title",
          "original_title": "$title Original",
          "release_date": "$year-05-12",
          "overview": "$overview",
          "vote_average": 8.4,
          "vote_count": 1200,
          "runtime": 118,
          "genres": [{"id": 18, "name": "剧情"}, {"id": 9648, "name": "悬疑"}],
          "poster_path": "/poster_$id.jpg",
          "backdrop_path": "/backdrop_$id.jpg",
          "status": "Released",
          "credits": {
            "crew": [{"id": 10, "name": "陈导", "job": "Director"}],
            "cast": [{"id": 20, "name": "林演", "character": "船长", "order": 0}]
          }
        }
    """.trimIndent()

    private fun tvDetailJson(id: String, name: String, year: Int = 2022): String = """
        {
          "id": $id,
          "name": "$name",
          "original_name": "$name Orig",
          "first_air_date": "$year-03-01",
          "overview": "海岸小镇的悬疑剧。",
          "vote_average": 8.6,
          "vote_count": 900,
          "episode_run_time": [48],
          "number_of_seasons": 2,
          "genres": [{"id": 18, "name": "剧情"}],
          "poster_path": "/tv_poster_$id.jpg",
          "backdrop_path": "/tv_bg_$id.jpg",
          "status": "Ended",
          "seasons": [
            {"season_number": 1, "name": "第 1 季", "episode_count": 8},
            {"season_number": 2, "name": "第 2 季", "episode_count": 8}
          ],
          "credits": {"cast": [{"id": 30, "name": "周演", "character": "探长", "order": 0}]}
        }
    """.trimIndent()

    private fun tvSeasonJson(season: Int, ep5Name: String = "沉船"): String = """
        {
          "season_number": $season,
          "name": "第 $season 季",
          "episodes": [
            {"season_number": $season, "episode_number": 1, "name": "起雾", "overview": "第1集简介", "runtime": 45},
            {"season_number": $season, "episode_number": 5, "name": "$ep5Name", "overview": "第5集简介", "runtime": 50},
            {"season_number": $season, "episode_number": 8, "name": "潮落", "overview": "第8集简介", "runtime": 52}
          ]
        }
    """.trimIndent()

    private fun sampleFile(
        sourceId: String = LocalVideoSource.ID,
        itemId: String = "v:1",
        folderPath: String = "/Movies",
        fileName: String = "Fog.Harbor.1998.1080p.mkv",
        parsedTitle: String = "雾港",
        parsedYear: Int? = 1998,
        guessKind: GuessKind = GuessKind.MOVIE,
        titleKey: String? = "file:$sourceId:$itemId",
        season: Int? = null,
        episode: Int? = null,
        matchState: MatchState = MatchState.UNMATCHED,
        matchSource: MatchSource = MatchSource.NONE,
        confidence: Float = 0.5f,
        locked: Boolean = false,
        firstSeenAt: Long = 1000L,
    ) = LibraryFileEntity(
        sourceId = sourceId,
        itemId = itemId,
        folderPath = folderPath,
        fileName = fileName,
        sizeBytes = 2_000_000_000L,
        modifiedAt = 1000L,
        parsedTitle = parsedTitle,
        parsedYear = parsedYear,
        guessKind = guessKind.name,
        titleKey = titleKey,
        season = season,
        episode = episode,
        matchState = matchState.name,
        matchSource = matchSource.name,
        confidence = confidence,
        locked = locked,
        firstSeenAt = firstSeenAt,
        lastSeenAt = firstSeenAt,
    )

    @Test
    fun queryHelper_splitsTrailingYear_andPreservesPureNumericTitles() {
        assertEquals("雾港" to 1998, FixMatchQueryHelper.splitQueryAndYear("雾港 1998"))
        assertEquals("雾港" to 1998, FixMatchQueryHelper.splitQueryAndYear("雾港 (1998)"))
        assertEquals("雾港" to 1998, FixMatchQueryHelper.splitQueryAndYear("雾港（1998）"))
        assertEquals("Dune" to 2021, FixMatchQueryHelper.splitQueryAndYear("Dune 2021"))
        // Pure-year movie titles must NOT have their title stripped into a year filter
        assertEquals("1917" to null, FixMatchQueryHelper.splitQueryAndYear("1917"))
        assertEquals("2046" to null, FixMatchQueryHelper.splitQueryAndYear("2046"))

        val f = sampleFile(parsedTitle = "雾港", parsedYear = 1998)
        assertEquals("雾港 1998", FixMatchQueryHelper.initialSearchQuery(f))
    }

    @Test
    fun searchCandidates_capsAt5WithLocalizedGenres_andFallsBackWhenYearReturnsEmpty() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/3/configuration") -> configJson()
                    path.startsWith("/3/search/movie") && path.contains("year=1998") ->
                        MockResponse().setResponseCode(200).setBody("""{"results":[]}""")
                    path.startsWith("/3/search/movie") -> {
                        val items = (1..7).joinToString(",") { i ->
                            """{"id":${100 + i},"title":"雾港 $i","release_date":"1998-01-0$i","overview":"简介 $i","genre_ids":[18,9648],"poster_path":"/p$i.jpg"}"""
                        }
                        MockResponse().setResponseCode(200).setBody("""{"results":[$items]}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val res = newManager().searchCandidates("雾港 1998", TitleKind.MOVIE)
        assertTrue(res is FixMatchSearchResult.Success)
        val cands = (res as FixMatchSearchResult.Success).candidates
        assertEquals(5, cands.size)
        assertEquals("雾港 1", cands.first().title)
        assertEquals(listOf("剧情", "悬疑"), cands.first().genres)
        assertEquals("tmdb:movie:101", cands.first().titleKey)

        // Missing key returns KeyMissing with zero HTTP calls
        val keyMissingRes = newManager(newProvider(apiKey = "")).searchCandidates("雾港", TitleKind.MOVIE)
        assertEquals(FixMatchSearchResult.KeyMissing, keyMissingRes)
    }

    @Test
    fun lookupByTmdbId_findsMovieAndTv_andHandles404() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/3/configuration") -> configJson()
                    path.startsWith("/3/movie/12345") -> MockResponse().setResponseCode(200).setBody(movieDetailJson("12345", "雾港"))
                    path.startsWith("/3/tv/67890") -> MockResponse().setResponseCode(200).setBody(tvDetailJson("67890", "潮汐"))
                    else -> MockResponse().setResponseCode(404).setBody("""{"status_code":34}""")
                }
            }
        }

        val mgr = newManager()
        val foundMovie = mgr.lookupByTmdbId("12345", TitleKind.MOVIE)
        assertTrue(foundMovie is FixMatchIdLookupResult.Found)
        val mCand = (foundMovie as FixMatchIdLookupResult.Found).candidate
        assertEquals("雾港", mCand.title)
        assertEquals(listOf("剧情", "悬疑"), mCand.genres)
        assertNotNull(mCand.detail)

        val foundTv = mgr.lookupByTmdbId("67890", TitleKind.SERIES)
        assertTrue(foundTv is FixMatchIdLookupResult.Found)
        assertEquals("tmdb:tv:67890", (foundTv as FixMatchIdLookupResult.Found).candidate.titleKey)

        val missing = mgr.lookupByTmdbId("999999", TitleKind.MOVIE)
        assertEquals(FixMatchIdLookupResult.NotFound, missing)
    }

    @Test
    fun applyMatchSingle_mergesTitlePrefs_cleansOldFromActiveGrid_andNeverTouchesWatchProgress() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/3/configuration") -> configJson()
                    path.startsWith("/3/movie/999") -> MockResponse().setResponseCode(200).setBody(movieDetailJson("999", "雾港", 1998))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val oldKey = "file:local:v:1"
        val newKey = "tmdb:movie:999"
        val file = sampleFile(sourceId = LocalVideoSource.ID, itemId = "v:1", titleKey = oldKey, matchState = MatchState.UNMATCHED)
        db.libraryFiles().upsert(file)
        db.titles().upsert(
            TitleEntity(
                titleKey = oldKey,
                kind = TitleKind.MOVIE.name,
                title = "Wrong Auto",
                language = "zh-CN",
                provider = NfoProvider.PROVIDER_FILENAME,
                fetchedAt = 1000L,
                addedAt = 1000L,
                lastAddedAt = 1000L,
            ),
        )
        // Old key was favorited; target key already had a preferredFile chosen
        db.titlePrefs().upsert(
            TitlePrefsEntity(titleKey = oldKey, favoriteAt = 2000L, preferredFile = FileKeyCodec.encode("local", "v:1")),
        )
        db.titlePrefs().upsert(
            TitlePrefsEntity(titleKey = newKey, favoriteAt = null, preferredFile = FileKeyCodec.encode("webdav", "w:4k")),
        )
        val initialProgress = WatchProgress(
            sourceId = LocalVideoSource.ID,
            itemId = "v:1",
            title = "Wrong Auto",
            positionMs = 1_234_500L,
            durationMs = 5_400_000L,
            updatedAt = 3000L,
        )
        db.progress().upsert(initialProgress)

        val cand = FixMatchCandidate("999", TitleKind.MOVIE, "雾港", null, 1998, listOf("剧情"), "简介", "/p.jpg")
        val applied = newManager().applyMatch(file, cand, applyToSiblings = false)
        assertTrue(applied is FixMatchApplyResult.Applied)
        val ok = applied as FixMatchApplyResult.Applied
        assertEquals(newKey, ok.newTitleKey)
        assertEquals(1, ok.affectedCount)

        // File row updated & locked
        val updatedFile = db.libraryFiles().get(LocalVideoSource.ID, "v:1")!!
        assertEquals(newKey, updatedFile.titleKey)
        assertTrue(updatedFile.locked)
        assertEquals(MatchSource.USER.name, updatedFile.matchSource)
        assertEquals(MatchState.MATCHED.name, updatedFile.matchState)
        assertEquals(1.0f, updatedFile.confidence)

        // Old titleKey immediately disappears from active grids (0 files); new titleKey appears with TMDB data
        val activeMovies = db.titles().observeActiveByKind(TitleKind.MOVIE.name).first()
        assertEquals(listOf(newKey), activeMovies.map { it.titleKey })
        assertEquals("雾港", activeMovies.single().title)
        assertEquals(2, db.titles().listPeople(newKey).size)

        // title_prefs merged: favorite carried over, target key's existing preferredFile preserved, oldKey deleted
        val mergedPrefs = db.titlePrefs().get(newKey)!!
        assertEquals(2000L, mergedPrefs.favoriteAt)
        assertEquals(FileKeyCodec.encode("webdav", "w:4k"), mergedPrefs.preferredFile)
        assertNull(db.titlePrefs().get(oldKey))

        // WatchProgress untouched!
        assertEquals(initialProgress, db.progress().get(LocalVideoSource.ID, "v:1"))
    }

    @Test
    fun batchScopeAndApply_neverTouchesLockedOrOtherSource_andUndoRestoresAllRowsAndPrefs() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/3/configuration") -> configJson()
                    path.startsWith("/3/tv/200") && path.contains("/season/") ->
                        MockResponse().setResponseCode(200).setBody(tvSeasonJson(2))
                    path.startsWith("/3/tv/200") ->
                        MockResponse().setResponseCode(200).setBody(tvDetailJson("200", "潮汐"))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val oldKey = "tmdb:tv:100"
        val newKey = "tmdb:tv:200"
        val target = sampleFile(
            sourceId = LocalVideoSource.ID, itemId = "ep1", folderPath = "/剧集/潮汐 S02",
            fileName = "Tide.S02E01.mkv", guessKind = GuessKind.EPISODE, titleKey = oldKey,
            season = 2, episode = 1, matchState = MatchState.MATCHED, matchSource = MatchSource.TMDB,
            confidence = 0.72f, locked = false,
        )
        val siblingUnlocked = sampleFile(
            sourceId = LocalVideoSource.ID, itemId = "ep2", folderPath = "/剧集/潮汐 S02",
            fileName = "Tide.S02E05.mkv", guessKind = GuessKind.EPISODE, titleKey = oldKey,
            season = 2, episode = 5, matchState = MatchState.MATCHED, matchSource = MatchSource.TMDB,
            confidence = 0.72f, locked = false,
        )
        val siblingLocked = sampleFile(
            sourceId = LocalVideoSource.ID, itemId = "ep3", folderPath = "/剧集/潮汐 S02",
            fileName = "Tide.S02E08.mkv", guessKind = GuessKind.EPISODE, titleKey = oldKey,
            season = 2, episode = 8, matchState = MatchState.MATCHED, matchSource = MatchSource.USER,
            confidence = 1.0f, locked = true,
        )
        val otherSourceUnlocked = sampleFile(
            sourceId = WebDavSource.ID, itemId = "w1", folderPath = "/剧集/潮汐 S02",
            fileName = "Tide.S02E01.mkv", guessKind = GuessKind.EPISODE, titleKey = oldKey,
            season = 2, episode = 1, matchState = MatchState.MATCHED, matchSource = MatchSource.TMDB,
            confidence = 0.72f, locked = false,
        )
        db.libraryFiles().upsertAll(listOf(target, siblingUnlocked, siblingLocked, otherSourceUnlocked))
        db.titlePrefs().upsert(TitlePrefsEntity(titleKey = oldKey, favoriteAt = 4000L, preferredSourceId = LocalVideoSource.ID))
        val progEp2 = WatchProgress(LocalVideoSource.ID, "ep2", "Tide E05", 600_000L, 2_800_000L, 5000L)
        db.progress().upsert(progEp2)

        val mgr = newManager()
        val scope = mgr.findBatchScope(target)
        assertEquals(2, scope.totalCount)
        assertEquals(listOf("ep2"), scope.siblingFiles.map { it.itemId })
        assertEquals("剧集/潮汐 S02", scope.commonFolderPath)

        val cand = FixMatchCandidate("200", TitleKind.SERIES, "潮汐", null, 2022, listOf("剧情"), null, null)
        val applied = mgr.applyMatch(target, cand, applyToSiblings = true) as FixMatchApplyResult.Applied
        assertEquals(2, applied.affectedCount)

        // target & siblingUnlocked moved and locked; siblingLocked & otherSource untouched!
        assertEquals(newKey, db.libraryFiles().get(LocalVideoSource.ID, "ep1")!!.titleKey)
        assertTrue(db.libraryFiles().get(LocalVideoSource.ID, "ep1")!!.locked)
        assertEquals(newKey, db.libraryFiles().get(LocalVideoSource.ID, "ep2")!!.titleKey)
        assertTrue(db.libraryFiles().get(LocalVideoSource.ID, "ep2")!!.locked)
        assertEquals(oldKey, db.libraryFiles().get(LocalVideoSource.ID, "ep3")!!.titleKey)
        assertTrue(db.libraryFiles().get(LocalVideoSource.ID, "ep3")!!.locked)
        assertEquals(oldKey, db.libraryFiles().get(WebDavSource.ID, "w1")!!.titleKey)
        assertFalse(db.libraryFiles().get(WebDavSource.ID, "w1")!!.locked)

        // Partial split kept oldKey prefs AND carried favorite union to newKey
        assertEquals(4000L, db.titlePrefs().get(oldKey)?.favoriteAt)
        assertEquals(4000L, db.titlePrefs().get(newKey)?.favoriteAt)
        // Seasons & episodes fetched for newKey
        assertTrue(db.titles().listEpisodes(newKey).any { it.season == 2 && it.episode == 5 && it.name == "沉船" })
        // Progress untouched
        assertEquals(progEp2, db.progress().get(LocalVideoSource.ID, "ep2"))

        // Atomic Undo restores ALL batch-modified rows and exact prefs state!
        mgr.undo(applied.undoToken)
        assertEquals(target, db.libraryFiles().get(LocalVideoSource.ID, "ep1"))
        assertEquals(siblingUnlocked, db.libraryFiles().get(LocalVideoSource.ID, "ep2"))
        assertEquals(siblingLocked, db.libraryFiles().get(LocalVideoSource.ID, "ep3"))
        assertEquals(otherSourceUnlocked, db.libraryFiles().get(WebDavSource.ID, "w1"))
        assertEquals(4000L, db.titlePrefs().get(oldKey)?.favoriteAt)
        assertNull(db.titlePrefs().get(newKey))
        assertEquals(progEp2, db.progress().get(LocalVideoSource.ID, "ep2"))
    }

    @Test
    fun markAsOther_excludesFromSettingsUnmatched_movesToOtherVideos_andIsUndoable() = runBlocking {
        val unmatched = sampleFile(
            itemId = "clip:1",
            fileName = "home_trip_2024.mp4",
            parsedTitle = "home trip",
            titleKey = null,
            matchState = MatchState.UNMATCHED,
            matchSource = MatchSource.NONE,
            locked = false,
        )
        db.libraryFiles().upsert(unmatched)
        val prog = WatchProgress(LocalVideoSource.ID, "clip:1", "home trip", 45_000L, 300_000L, 1234L)
        db.progress().upsert(prog)

        assertEquals(1, db.libraryFiles().observeUnmatchedForSettings().first().size)

        val mgr = newManager()
        val res = mgr.markAsOther(unmatched, applyToSiblings = false) as FixMatchApplyResult.Applied
        assertTrue(res.undoToken.isMarkedOther)

        val updated = db.libraryFiles().get(LocalVideoSource.ID, "clip:1")!!
        assertNull(updated.titleKey)
        assertEquals(MatchState.OTHER.name, updated.matchState)
        assertEquals(MatchSource.USER.name, updated.matchSource)
        assertTrue(updated.locked)
        // Excluded from Settings "没认出的", visible in "其他视频"
        assertTrue(db.libraryFiles().observeUnmatchedForSettings().first().isEmpty())
        assertEquals(1, db.libraryFiles().observeOtherVideos().first().size)
        assertEquals(prog, db.progress().get(LocalVideoSource.ID, "clip:1"))

        // Undo restores back into Settings "没认出的"
        mgr.undo(res.undoToken)
        assertEquals(unmatched, db.libraryFiles().get(LocalVideoSource.ID, "clip:1"))
        assertEquals(1, db.libraryFiles().observeUnmatchedForSettings().first().size)
    }

    @Test
    fun adjustEpisodeNumber_ontoExistingEpisode_mergesAsAnotherVersion_andPreservesProgress() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/3/configuration") -> configJson()
                    path.startsWith("/3/tv/300/season/2") -> MockResponse().setResponseCode(200).setBody(tvSeasonJson(2, "沉船"))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val showKey = "tmdb:tv:300"
        db.titles().upsert(
            TitleEntity(
                titleKey = showKey, kind = TitleKind.SERIES.name, tmdbId = "300", title = "潮汐",
                language = "zh-CN", provider = TmdbProvider.PROVIDER_TMDB, fetchedAt = 1000L, addedAt = 1000L, lastAddedAt = 1000L,
            ),
        )
        val fileA = sampleFile(
            sourceId = LocalVideoSource.ID, itemId = "epA", fileName = "Tide.S02E05.4K.mkv",
            guessKind = GuessKind.EPISODE, titleKey = showKey, season = 2, episode = 5,
            matchState = MatchState.MATCHED, matchSource = MatchSource.TMDB, locked = false,
        )
        val fileB = sampleFile(
            sourceId = WebDavSource.ID, itemId = "epB", fileName = "Tide.S02E08.1080p.mkv",
            guessKind = GuessKind.EPISODE, titleKey = showKey, season = 2, episode = 8,
            matchState = MatchState.MATCHED, matchSource = MatchSource.TMDB, locked = false,
        )
        db.libraryFiles().upsertAll(listOf(fileA, fileB))
        val progA = WatchProgress(LocalVideoSource.ID, "epA", "S2E5", 500_000L, 2_800_000L, 1000L)
        val progB = WatchProgress(WebDavSource.ID, "epB", "S2E8", 900_000L, 2_800_000L, 2000L)
        db.progress().upsert(progA)
        db.progress().upsert(progB)

        val mgr = newManager()
        val cache = HashMap<Int, TmdbSeasonDetail?>()
        val preview = mgr.previewEpisodeAdjustment(fileB, season = 2, episode = 5, seasonCache = cache)
        assertEquals("沉船", preview.episodeName)
        assertEquals(listOf("epA"), preview.existingFiles.map { it.itemId })

        val applied = mgr.adjustEpisodeNumber(fileB, newSeason = 2, newEpisode = 5, seasonCache = cache) as FixMatchApplyResult.Applied
        assertEquals(2, applied.adjustedSeason)
        assertEquals(5, applied.adjustedEpisode)

        val updatedB = db.libraryFiles().get(WebDavSource.ID, "epB")!!
        assertEquals(2, updatedB.season)
        assertEquals(5, updatedB.episode)
        assertTrue(updatedB.locked)
        assertEquals(MatchSource.USER.name, updatedB.matchSource)

        // Both files now resolve as two versions of the same S2E5 episode!
        val activeFiles = db.libraryFiles().listActiveByTitleKey(showKey)
        val resolved = LibrarySeriesResolver.resolve(
            files = activeFiles,
            seasonsMeta = db.titles().listSeasons(showKey),
            episodesMeta = db.titles().listEpisodes(showKey),
            prefs = null,
            progressByFile = mapOf((LocalVideoSource.ID to "epA") to progA, (WebDavSource.ID to "epB") to progB),
            sourceOrder = listOf(LocalVideoSource.ID, WebDavSource.ID),
            unavailableSourceIds = emptySet(),
        )
        val s2 = resolved.season(2)!!
        assertEquals(1, s2.episodes.size)
        val ep5 = s2.episodes.single()
        assertEquals(5, ep5.episodeNumber)
        assertEquals("沉船", ep5.meta?.name)
        assertEquals(setOf("epA", "epB"), setOf(ep5.file.itemId) + ep5.alternateFiles.map { it.itemId })

        // Progress stayed attached to each original (sourceId, itemId)
        assertEquals(progA, db.progress().get(LocalVideoSource.ID, "epA"))
        assertEquals(progB, db.progress().get(WebDavSource.ID, "epB"))

        // Undo puts fileB back on S2E8
        mgr.undo(applied.undoToken)
        assertEquals(8, db.libraryFiles().get(WebDavSource.ID, "epB")!!.episode)
        assertFalse(db.libraryFiles().get(WebDavSource.ID, "epB")!!.locked)
    }

    @Test
    fun lockedRows_neverOverwrittenByIncrementalFullRescanOrPendingBackfill_andFullRescanRefreshesTmdbMetadataOnly() = runBlocking {
        val overviewVersion = AtomicInteger(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/3/configuration") -> configJson()
                    path.startsWith("/3/movie/777") -> MockResponse().setResponseCode(200)
                        .setBody(movieDetailJson("777", "雾港", 1998, "TMDB 简介 v${overviewVersion.get()}"))
                    path.startsWith("/3/movie/111") -> MockResponse().setResponseCode(200)
                        .setBody(movieDetailJson("111", "错误电影", 2020, "错误的简介"))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val wrongNfo = """<movie><title>错误电影</title><tmdbid>111</tmdbid><plot>本地错认NFO</plot></movie>"""
            .toByteArray(Charsets.UTF_8)
        val fakeDriver = object : LibrarySourceDriver {
            override val sourceId = LocalVideoSource.ID
            override val sourceKind = SourceKind.LOCAL
            override fun rootFolder() = DiscoveredFolder(folderPath = "/", transportPath = "/", name = "", depth = 0)
            override suspend fun listFolder(folder: DiscoveredFolder): FolderListing = FolderListing(
                folderPath = folder.folderPath,
                subfolders = emptyList(),
                videos = listOf(
                    DiscoveredVideo(
                        itemId = "m1",
                        fileName = "Fog.Harbor.1998.1080p.mkv",
                        sizeBytes = 1_500_000_000L,
                        modifiedAt = 2_000L,
                    ),
                ),
                sidecars = listOf(SidecarEntry("movie.nfo", "/movie.nfo", wrongNfo.size.toLong(), 2_000L)),
            )
            override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray = wrongNfo
            override fun cancelInFlight() {}
        }

        val clockMs = AtomicLong(10_000L)
        val provider = newProvider(clockMs = { clockMs.get() })
        val scanner = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(sidecarEnabled = true),
            ioDispatcher = Dispatchers.IO,
            computeDispatcher = Dispatchers.Default,
            clock = { clockMs.get() },
            tmdbProvider = provider,
        )

        // Initial scan reads wrong movie.nfo -> maps to tmdb:movie:111
        scanner.scanSourceAndAwait(fakeDriver, fullRescan = false)
        assertEquals("tmdb:movie:111", db.libraryFiles().get(LocalVideoSource.ID, "m1")!!.titleKey)

        // User fixes match to tmdb:movie:777 ("雾港")
        val mgr = newManager(provider, clockMs = { clockMs.get() })
        val currentRow = db.libraryFiles().get(LocalVideoSource.ID, "m1")!!
        val cand777 = FixMatchCandidate("777", TitleKind.MOVIE, "雾港", null, 1998, listOf("剧情"), null, null)
        val applied = mgr.applyMatch(currentRow, cand777, applyToSiblings = false)
        assertTrue(applied is FixMatchApplyResult.Applied)
        assertEquals("TMDB 简介 v1", db.titles().get("tmdb:movie:777")!!.overview)

        // Advance time & update TMDB overview; run incremental scan AND fullRescan ("重新整理")
        overviewVersion.set(2)
        clockMs.addAndGet(60_000L)
        scanner.scanSourceAndAwait(fakeDriver, fullRescan = false)
        assertEquals("tmdb:movie:777", db.libraryFiles().get(LocalVideoSource.ID, "m1")!!.titleKey)
        assertTrue(db.libraryFiles().get(LocalVideoSource.ID, "m1")!!.locked)

        scanner.scanSourceAndAwait(fakeDriver, fullRescan = true)
        val afterFull = db.libraryFiles().get(LocalVideoSource.ID, "m1")!!
        // Locked mapping NEVER overwritten by wrong movie.nfo
        assertEquals("tmdb:movie:777", afterFull.titleKey)
        assertTrue(afterFull.locked)
        assertEquals(MatchSource.USER.name, afterFull.matchSource)
        // Metadata itself refreshed from TMDB on fullRescan, NOT clobbered by wrong movie.nfo
        val refreshedTitle = db.titles().get("tmdb:movie:777")!!
        assertEquals("雾港", refreshedTitle.title)
        assertEquals("TMDB 简介 v2", refreshedTitle.overview)

        // Also ensure PENDING backfill skips locked rows
        val lockedPending = sampleFile(
            itemId = "locked_p",
            titleKey = null,
            matchState = MatchState.PENDING,
            matchSource = MatchSource.USER,
            locked = true,
        )
        db.libraryFiles().upsert(lockedPending)
        val committed = scanner.processPendingWithTmdbAndAwait()
        assertEquals(0, committed)
        assertEquals(MatchState.PENDING.name, db.libraryFiles().get(LocalVideoSource.ID, "locked_p")!!.matchState)
        assertTrue(db.libraryFiles().get(LocalVideoSource.ID, "locked_p")!!.locked)

        // User marks m1 as "不是影视，只用文件名" -> stays OTHER & locked across fullRescan
        mgr.markAsOther(db.libraryFiles().get(LocalVideoSource.ID, "m1")!!, applyToSiblings = false)
        scanner.scanSourceAndAwait(fakeDriver, fullRescan = true)
        val afterOtherRescan = db.libraryFiles().get(LocalVideoSource.ID, "m1")!!
        assertNull(afterOtherRescan.titleKey)
        assertEquals(MatchState.OTHER.name, afterOtherRescan.matchState)
        assertEquals(MatchSource.USER.name, afterOtherRescan.matchSource)
        assertTrue(afterOtherRescan.locked)
        scanner.close()
    }

    @Test
    fun fixMatchMergeAndKeySwap_refreshesPaginatedPosterWallViaAuthoritativeKeyCheck() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/3/configuration") -> configJson()
                    path.startsWith("/3/movie/500") -> MockResponse().setResponseCode(200).setBody(movieDetailJson("500", "沙丘", 2021))
                    path.startsWith("/3/movie/600") -> MockResponse().setResponseCode(200).setBody(movieDetailJson("600", "银翼杀手", 2017))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val f1 = sampleFile(itemId = "m1", titleKey = "file:local:m1", matchState = MatchState.UNMATCHED, firstSeenAt = 2000L)
        val f2 = sampleFile(itemId = "m2", titleKey = "tmdb:movie:500", matchState = MatchState.MATCHED, matchSource = MatchSource.TMDB, firstSeenAt = 1000L)
        db.libraryFiles().upsertAll(listOf(f1, f2))
        db.titles().upsertAll(
            listOf(
                TitleEntity("file:local:m1", TitleKind.MOVIE.name, null, null, "Wrong 1", null, 2021, language = "zh-CN", provider = NfoProvider.PROVIDER_FILENAME, fetchedAt = 1000L, addedAt = 2000L, lastAddedAt = 2000L),
                TitleEntity("tmdb:movie:500", TitleKind.MOVIE.name, "500", null, "沙丘", null, 2021, language = "zh-CN", provider = TmdbProvider.PROVIDER_TMDB, fetchedAt = 1000L, addedAt = 1000L, lastAddedAt = 1000L),
            ),
        )

        val feed = LibraryPaginatedFeed<LibraryTitleCardRow>(
            pageSize = 60,
            includeHeadOnRefresh = true,
            keyOf = { it.titleKey },
            loadPage = { limit, offset -> db.titles().queryActiveTitlePageByRecent(TitleKind.MOVIE.name, null, limit, offset) },
            findExistingKeys = { keys ->
                db.titles().listExistingActiveTitleKeys(TitleKind.MOVIE.name, null, keys.toList()).toSet()
            },
            throttleMs = 0L,
        )
        val runner = async(Dispatchers.Default) {
            feed.run(db.titles().observeActiveTitleCount(TitleKind.MOVIE.name, null))
        }
        try {
            // Wait for initial load (2 movies: file:local:m1 + tmdb:movie:500)
            var waited = 0
            while ((!feed.state.value.loadedOnce || feed.state.value.items.size != 2) && waited < 40) {
                delay(25)
                waited++
            }
            assertEquals(setOf("file:local:m1", "tmdb:movie:500"), feed.state.value.items.map { it.titleKey }.toSet())

            val mgr = newManager()
            // 1. Key swap (count stays 2 -> 2): file:local:m1 -> tmdb:movie:600
            val cand600 = FixMatchCandidate("600", TitleKind.MOVIE, "银翼杀手", null, 2017, listOf("科幻"), null, null)
            mgr.applyMatch(f1, cand600, applyToSiblings = false)
            waited = 0
            while (feed.state.value.items.map { it.titleKey }.toSet() != setOf("tmdb:movie:600", "tmdb:movie:500") && waited < 60) {
                delay(25)
                waited++
            }
            assertEquals(setOf("tmdb:movie:600", "tmdb:movie:500"), feed.state.value.items.map { it.titleKey }.toSet())

            // 2. Merge (count drops 2 -> 1): m1 merged onto existing tmdb:movie:500
            val cand500 = FixMatchCandidate("500", TitleKind.MOVIE, "沙丘", null, 2021, listOf("科幻"), null, null)
            mgr.applyMatch(db.libraryFiles().get(LocalVideoSource.ID, "m1")!!, cand500, applyToSiblings = false)
            waited = 0
            while (feed.state.value.items.map { it.titleKey } != listOf("tmdb:movie:500") && waited < 60) {
                delay(25)
                waited++
            }
            assertEquals(listOf("tmdb:movie:500"), feed.state.value.items.map { it.titleKey })
        } finally {
            runner.cancel()
        }
    }

    /** Probe 1 + Should-Fix #3: merging into an NFO work preserves NFO/sidecar fields, and Undo restores target metadata & people. */
    @Test
    fun undoAfterMergeIntoExistingNfoWork_preservesNfoOnApply_andRestoresExactTargetOnUndo() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/3/configuration") -> configJson()
                    p.startsWith("/3/movie/500") -> MockResponse().setResponseCode(200).setBody(movieDetailJson("500", "沙丘TMDB"))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val key = "tmdb:movie:500"
        db.libraryFiles().upsertAll(
            listOf(
                sampleFile(itemId = "m1", titleKey = "file:local:m1", matchState = MatchState.UNMATCHED, matchSource = MatchSource.NONE),
                sampleFile(itemId = "m2", titleKey = key, matchState = MatchState.MATCHED, matchSource = MatchSource.NFO),
            ),
        )
        val nfoTitle = TitleEntity(
            titleKey = key,
            kind = TitleKind.MOVIE.name,
            tmdbId = "500",
            title = "沙丘（NFO）",
            overview = "NFO 简介",
            rating = null,
            posterUrl = "sidecar://local/poster.jpg@1",
            backdropUrl = null,
            language = "zh-CN",
            provider = NfoProvider.PROVIDER_NFO,
            fetchedAt = 49_000_000L,
            addedAt = 1_000L,
            lastAddedAt = 1_000L,
        )
        db.titles().upsert(nfoTitle)
        val nfoPeople = listOf(TitlePersonEntity(key, 0, "NFO 演员"))
        db.titles().replacePeople(key, nfoPeople)

        val mgr = newManager(clockMs = { 50_000_000L })
        val cand = FixMatchCandidate("500", TitleKind.MOVIE, "沙丘TMDB", null, 1998, emptyList(), null, null)
        val applied = mgr.applyMatch(db.libraryFiles().get(LocalVideoSource.ID, "m1")!!, cand, false) as FixMatchApplyResult.Applied

        // After apply: NFO fields & sidecar art & NFO people preserved; missing fields backfilled from TMDB
        val afterApply = db.titles().get(key)!!
        assertEquals("沙丘（NFO）", afterApply.title)
        assertEquals("NFO 简介", afterApply.overview)
        assertEquals("sidecar://local/poster.jpg@1", afterApply.posterUrl)
        assertEquals(NfoProvider.PROVIDER_NFO, afterApply.provider)
        assertEquals(8.4f, afterApply.rating)
        assertEquals("/backdrop_500.jpg", afterApply.backdropUrl)
        assertEquals(listOf("NFO 演员"), db.titles().listPeople(key).map { it.name })

        // After undo: exact pre-apply target title (including null rating/backdrop & timestamps) and people restored
        mgr.undo(applied.undoToken)
        val afterUndo = db.titles().get(key)!!
        assertEquals(nfoTitle, afterUndo)
        assertEquals(nfoPeople, db.titles().listPeople(key))
    }

    /** Must-Fix #2: undoing a match to a brand-new target work deletes the newly inserted title/seasons/episodes/people. */
    @Test
    fun undoAfterApplyToBrandNewWork_deletesNewlyCreatedTitleAndChildren() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/3/configuration") -> configJson()
                    p.startsWith("/3/tv/901/season/") -> MockResponse().setResponseCode(200).setBody(tvSeasonJson(1))
                    p.startsWith("/3/tv/901") -> MockResponse().setResponseCode(200).setBody(tvDetailJson("901", "新剧"))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val f = sampleFile(itemId = "ep1", guessKind = GuessKind.EPISODE, titleKey = null, season = 1, episode = 1, matchState = MatchState.UNMATCHED)
        db.libraryFiles().upsert(f)

        val mgr = newManager()
        val cand = FixMatchCandidate("901", TitleKind.SERIES, "新剧", null, 2022, emptyList(), null, null)
        val applied = mgr.applyMatch(f, cand, false) as FixMatchApplyResult.Applied

        val newKey = "tmdb:tv:901"
        assertNotNull(db.titles().get(newKey))
        assertTrue(db.titles().listSeasons(newKey).isNotEmpty())
        assertTrue(db.titles().listEpisodes(newKey).isNotEmpty())
        assertTrue(db.titles().listPeople(newKey).isNotEmpty())

        mgr.undo(applied.undoToken)
        assertNull(db.titles().get(newKey))
        assertTrue(db.titles().listSeasons(newKey).isEmpty())
        assertTrue(db.titles().listEpisodes(newKey).isEmpty())
        assertTrue(db.titles().listPeople(newKey).isEmpty())
    }

    /** Probe 2a: in-flight fullRescan that snapshotted a LOCKED row must NOT revert user Undo. */
    @Test
    fun inFlightFullRescanWithLockedSnapshot_doesNotRevertUserUndo() = runBlocking {
        val blockRefresh = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/3/configuration") -> configJson()
                    p.startsWith("/3/movie/777") -> {
                        if (blockRefresh.get()) {
                            entered.countDown()
                            release.await(15, TimeUnit.SECONDS)
                        }
                        MockResponse().setResponseCode(200).setBody(movieDetailJson("777", "雾港"))
                    }
                    p.startsWith("/3/movie/111") -> MockResponse().setResponseCode(200).setBody(movieDetailJson("111", "错误电影"))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val prov = newProvider(clockMs = { 50_000_000L })
        val autoRow = sampleFile(itemId = "m1", folderPath = "/", fileName = "m1.mkv", titleKey = "tmdb:movie:111", matchState = MatchState.MATCHED, matchSource = MatchSource.TMDB)
        db.libraryFiles().upsert(autoRow)
        db.titles().upsert(
            TitleEntity(
                titleKey = "tmdb:movie:111", kind = TitleKind.MOVIE.name, tmdbId = "111", title = "错误电影",
                language = "zh-CN", provider = TmdbProvider.PROVIDER_TMDB, fetchedAt = 50_000_000L,
                addedAt = 1_000L, lastAddedAt = 1_000L,
            ),
        )
        val mgr = newManager(prov, clockMs = { 50_000_000L })
        val cand = FixMatchCandidate("777", TitleKind.MOVIE, "雾港", null, 1998, emptyList(), null, null)
        val applied = mgr.applyMatch(autoRow, cand, false) as FixMatchApplyResult.Applied
        assertTrue(db.libraryFiles().get(LocalVideoSource.ID, "m1")!!.locked)

        val driver = object : LibrarySourceDriver {
            override val sourceId = LocalVideoSource.ID
            override val sourceKind = SourceKind.LOCAL
            override fun rootFolder() = DiscoveredFolder(folderPath = "/", transportPath = "/", name = "", depth = 0)
            override suspend fun listFolder(folder: DiscoveredFolder) = FolderListing(
                folderPath = folder.folderPath, subfolders = emptyList(),
                videos = listOf(DiscoveredVideo(itemId = "m1", fileName = "m1.mkv", sizeBytes = 1_000L, modifiedAt = 2_000L)),
                sidecars = emptyList(),
            )
            override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray = ByteArray(0)
            override fun cancelInFlight() {}
        }
        val scanner = LibraryScanner(
            database = db, prefs = InMemoryLibraryScanPrefs(sidecarEnabled = false),
            ioDispatcher = Dispatchers.IO, computeDispatcher = Dispatchers.Default,
            clock = { 50_000_000L }, tmdbProvider = prov,
        )
        blockRefresh.set(true)
        val scan = async(Dispatchers.IO) { scanner.scanSourceAndAwait(driver, fullRescan = true) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        // User taps Undo while scan is in flight
        mgr.undo(applied.undoToken)
        release.countDown()
        withTimeout(30_000) { scan.await() }

        val finalRow = db.libraryFiles().get(LocalVideoSource.ID, "m1")!!
        scanner.close()
        assertEquals("tmdb:movie:111", finalRow.titleKey)
        assertFalse(finalRow.locked)
        assertEquals(MatchSource.TMDB.name, finalRow.matchSource)
        // Newly created & undone title 777 must not have been resurrected by the in-flight refresh
        assertNull(db.titles().get("tmdb:movie:777"))
    }

    /** Probe 2b: in-flight fullRescan on a locked row must NOT revert a SECOND user Fix Match. */
    @Test
    fun inFlightFullRescanWithLockedSnapshot_doesNotRevertSecondFixMatch() = runBlocking {
        val blockRefresh = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/3/configuration") -> configJson()
                    p.startsWith("/3/movie/777") -> {
                        if (blockRefresh.get()) {
                            entered.countDown()
                            release.await(15, TimeUnit.SECONDS)
                        }
                        MockResponse().setResponseCode(200).setBody(movieDetailJson("777", "第一次改"))
                    }
                    p.startsWith("/3/movie/888") -> MockResponse().setResponseCode(200).setBody(movieDetailJson("888", "第二次改"))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val prov = newProvider(clockMs = { 50_000_000L })
        val row = sampleFile(itemId = "m1", folderPath = "/", fileName = "m1.mkv", titleKey = "file:local:m1", matchState = MatchState.UNMATCHED)
        db.libraryFiles().upsert(row)
        val mgr = newManager(prov, clockMs = { 50_000_000L })
        mgr.applyMatch(row, FixMatchCandidate("777", TitleKind.MOVIE, "第一次改", null, 1998, emptyList(), null, null), false)

        val driver = object : LibrarySourceDriver {
            override val sourceId = LocalVideoSource.ID
            override val sourceKind = SourceKind.LOCAL
            override fun rootFolder() = DiscoveredFolder(folderPath = "/", transportPath = "/", name = "", depth = 0)
            override suspend fun listFolder(folder: DiscoveredFolder) = FolderListing(
                folderPath = folder.folderPath, subfolders = emptyList(),
                videos = listOf(DiscoveredVideo(itemId = "m1", fileName = "m1.mkv", sizeBytes = 3_000L, modifiedAt = 4_000L)),
                sidecars = emptyList(),
            )
            override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray = ByteArray(0)
            override fun cancelInFlight() {}
        }
        val scanner = LibraryScanner(
            database = db, prefs = InMemoryLibraryScanPrefs(sidecarEnabled = false),
            ioDispatcher = Dispatchers.IO, computeDispatcher = Dispatchers.Default,
            clock = { 50_000_000L }, tmdbProvider = prov,
        )
        blockRefresh.set(true)
        val scan = async(Dispatchers.IO) { scanner.scanSourceAndAwait(driver, fullRescan = true) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        // User fixes match a second time to 888 while scan is still blocked on 777
        mgr.applyMatch(
            db.libraryFiles().get(LocalVideoSource.ID, "m1")!!,
            FixMatchCandidate("888", TitleKind.MOVIE, "第二次改", null, 2020, emptyList(), null, null),
            false,
        )
        release.countDown()
        withTimeout(30_000) { scan.await() }

        val finalRow = db.libraryFiles().get(LocalVideoSource.ID, "m1")!!
        scanner.close()
        assertEquals("tmdb:movie:888", finalRow.titleKey)
        assertTrue(finalRow.locked)
        assertEquals(3_000L, finalRow.sizeBytes)
    }

    /** Should-Fix #4: Undo restores only mapping fields without reverting concurrent file-fact updates. */
    @Test
    fun undo_preservesConcurrentFileFactsLikeLastSeenAtSizeAndDuration() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/3/configuration") -> configJson()
                    p.startsWith("/3/movie/42") -> MockResponse().setResponseCode(200).setBody(movieDetailJson("42", "银河"))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val orig = sampleFile(itemId = "m1", titleKey = "file:local:m1", matchState = MatchState.UNMATCHED, firstSeenAt = 1000L)
        db.libraryFiles().upsert(orig)
        val mgr = newManager()
        val applied = mgr.applyMatch(orig, FixMatchCandidate("42", TitleKind.MOVIE, "银河", null, 2005, emptyList(), null, null), false)
            as FixMatchApplyResult.Applied

        // Simulate concurrent scan/playback updating file facts while Undo toast is visible
        val midRow = db.libraryFiles().get(LocalVideoSource.ID, "m1")!!
        db.libraryFiles().upsert(
            midRow.copy(
                lastSeenAt = 9_999_999L,
                sizeBytes = 4_500_000_000L,
                durationMs = 7_200_000L,
                height = 2160,
            ),
        )

        mgr.undo(applied.undoToken)
        val restored = db.libraryFiles().get(LocalVideoSource.ID, "m1")!!
        assertEquals("file:local:m1", restored.titleKey)
        assertFalse(restored.locked)
        assertEquals(MatchState.UNMATCHED.name, restored.matchState)
        // Concurrent file facts preserved!
        assertEquals(9_999_999L, restored.lastSeenAt)
        assertEquals(4_500_000_000L, restored.sizeBytes)
        assertEquals(7_200_000L, restored.durationMs)
        assertEquals(2160, restored.height)
    }

    @Test
    fun searchAndLookupById_returnKeyRejectedOn401() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(401).setBody("""{"status_code":7,"status_message":"Invalid API key"}""")
        }
        val mgr = newManager()
        assertEquals(FixMatchSearchResult.KeyRejected, mgr.searchCandidates("雾港", TitleKind.MOVIE))
        assertEquals(FixMatchIdLookupResult.KeyRejected, mgr.lookupByTmdbId("12345", TitleKind.MOVIE))
    }

    @Test
    fun keyRejected_retryNowForcesFreshProbeAndRecoversInSearchAndById() = runBlocking {
        val reject = AtomicBoolean(true)
        val configHits = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                if (reject.get()) {
                    if (p.startsWith("/3/configuration")) configHits.incrementAndGet()
                    return MockResponse().setResponseCode(401).setBody("""{"status_code":7,"status_message":"Invalid API key"}""")
                }
                return when {
                    p.startsWith("/3/configuration") -> {
                        configHits.incrementAndGet()
                        configJson()
                    }
                    p.startsWith("/3/search/movie") -> MockResponse().setResponseCode(200)
                        .setBody("""{"results":[{"id":101,"title":"雾港","release_date":"1998-05-12","overview":"老码头","genre_ids":[18],"poster_path":"/p.jpg"}]}""")
                    p.startsWith("/3/movie/101") -> MockResponse().setResponseCode(200)
                        .setBody(movieDetailJson("101", "雾港", 1998))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val provider = newProvider()
        val mgr = newManager(provider)

        // First search hits 401 -> latches KeyRejected
        assertEquals(FixMatchSearchResult.KeyRejected, mgr.searchCandidates("雾港", TitleKind.MOVIE))
        assertTrue(provider.client.status.value is TmdbStatus.KeyRejected)
        val hitsAfterReject = configHits.get()

        // Without retryNow(), cached KeyRejected short-circuits without hitting network again
        reject.set(false)
        assertEquals(FixMatchSearchResult.KeyRejected, mgr.searchCandidates("雾港", TitleKind.MOVIE))
        assertEquals(hitsAfterReject, configHits.get())

        // Calling retryNow() (wired to FixMatchSheet's 「重试」) forces fresh /3/configuration probe and recovers!
        provider.client.retryNow()
        assertTrue(configHits.get() > hitsAfterReject)
        assertTrue(provider.client.status.value is TmdbStatus.Ok)

        val recoveredSearch = mgr.searchCandidates("雾港", TitleKind.MOVIE)
        assertTrue(recoveredSearch is FixMatchSearchResult.Success)
        assertEquals("雾港", (recoveredSearch as FixMatchSearchResult.Success).candidates.single().title)

        val recoveredById = mgr.lookupByTmdbId("101", TitleKind.MOVIE)
        assertTrue(recoveredById is FixMatchIdLookupResult.Found)
        assertEquals("雾港", (recoveredById as FixMatchIdLookupResult.Found).candidate.title)
    }

    @Test
    fun phoneInputServer_prefillsInitialQueryForNonSecret_andNeverPrefillsSecret() {
        val copy = PhoneInputCopy.from(XmlStringLookup, PhoneInputServer.Mode.FIX_MATCH_QUERY)
        PhoneInputServer(
            copy = copy,
            displayHost = "127.0.0.1",
            bindAddress = InetAddress.getLoopbackAddress(),
            initialValue = "雾港 1998",
            isSecret = false,
            onSubmitted = { PhoneSubmitResult.Accepted },
        ).start().use { srv ->
            val html = (URL(srv.qrUrl).openConnection() as HttpURLConnection).inputStream.bufferedReader().readText()
            assertTrue("Expected prefilled search value in HTML", html.contains("""value="雾港 1998""""))
        }

        val secretCopy = PhoneInputCopy.from(XmlStringLookup, PhoneInputServer.Mode.TMDB_API_KEY)
        PhoneInputServer(
            copy = secretCopy,
            displayHost = "127.0.0.1",
            bindAddress = InetAddress.getLoopbackAddress(),
            initialValue = "fake_secret_never_echo",
            isSecret = true,
            onSubmitted = { PhoneSubmitResult.Accepted },
        ).start().use { srv ->
            val html = (URL(srv.qrUrl).openConnection() as HttpURLConnection).inputStream.bufferedReader().readText()
            assertFalse("Secret mode must never prefill HTML input", html.contains("fake_secret_never_echo"))
        }
    }

    companion object {
        private const val FAKE_KEY = "test_fake_tmdb_key_p5_only"
    }
}
