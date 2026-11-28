package com.limelight.local.library

import android.app.Application
import androidx.room.Room
import com.limelight.LimeLog
import com.limelight.local.media.SourceKind
import com.limelight.local.media.WallDatabase
import com.limelight.local.plugin.SoftwareAesSecretBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.Proxy
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TmdbProviderTest {

    private lateinit var app: Application
    private lateinit var db: WallDatabase
    private lateinit var primaryServer: MockWebServer
    private lateinit var fallbackServer: MockWebServer
    private lateinit var testHttp: OkHttpClient
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        LibraryScanner.clearPlaybackHoldsForTest()
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        primaryServer = MockWebServer().apply { start() }
        fallbackServer = MockWebServer().apply { start() }
        testHttp = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        tempDir = Files.createTempDirectory("d3-tmdb-test").toFile()
    }

    @After
    fun tearDown() {
        LibraryScanner.clearPlaybackHoldsForTest()
        runCatching { primaryServer.shutdown() }
        runCatching { fallbackServer.shutdown() }
        runCatching { db.close() }
        tempDir.deleteRecursively()
    }

    private fun newConfig(
        builtInKey: String = FAKE_V3_KEY,
        kv: InMemoryTmdbKeyValueStore = InMemoryTmdbKeyValueStore(),
        locale: Locale = Locale.SIMPLIFIED_CHINESE,
    ): TmdbConfigStore = TmdbConfigStore(
        kv = kv,
        secretBox = SoftwareAesSecretBox(ByteArray(32) { (it + 7).toByte() }),
        builtInApiKey = builtInKey,
        localeProvider = { locale },
    )

    private fun primaryBase(): String = primaryServer.url("").toString().trimEnd('/')
    private fun fallbackBase(): String = fallbackServer.url("").toString().trimEnd('/')

    private fun validConfigResponse(): MockResponse = MockResponse()
        .setResponseCode(200)
        .setBody("""{"images":{"base_url":"http://image.tmdb.org/t/p/","secure_base_url":"https://image.tmdb.org/t/p/"}}""")

    @Test
    fun probeFailover_primaryUnreachableFallsBackToSecondary_andCaches24Hours() = runBlocking {
        primaryServer.enqueue(MockResponse().setResponseCode(503).setBody("down"))
        fallbackServer.enqueue(validConfigResponse())
        fallbackServer.enqueue(validConfigResponse())

        val clockMs = AtomicLong(1_000_000L)
        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase(), fallbackBase()),
            ioDispatcher = Dispatchers.IO,
            clock = { clockMs.get() },
            sleeper = {},
        )

        val resolved = client.ensureReady()
        assertEquals(fallbackBase(), resolved)
        assertEquals(TmdbStatus.Ok(fallbackBase()), client.status.value)
        assertEquals(1, primaryServer.requestCount)
        assertEquals(1, fallbackServer.requestCount)

        // Within 24h cache window -> zero additional probe requests
        clockMs.addAndGet(12L * 60 * 60 * 1000)
        assertEquals(fallbackBase(), client.ensureReady())
        assertEquals(1, primaryServer.requestCount)
        assertEquals(1, fallbackServer.requestCount)

        // Past 24h TTL -> probes again
        primaryServer.enqueue(MockResponse().setResponseCode(500).setBody("still down"))
        clockMs.addAndGet(13L * 60 * 60 * 1000)
        assertEquals(fallbackBase(), client.ensureReady())
        assertEquals(2, primaryServer.requestCount)
        assertEquals(2, fallbackServer.requestCount)
    }

    @Test
    fun probeBothUnreachable_appliesExactBackoffSchedule_andResetsOnNetworkChangeOrRetry() = runBlocking {
        primaryServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(502).setBody("err")
        }
        fallbackServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(503).setBody("err")
        }

        val clockMs = AtomicLong(10_000_000L)
        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase(), fallbackBase()),
            ioDispatcher = Dispatchers.IO,
            clock = { clockMs.get() },
            sleeper = {},
        )

        val expectedDelays = listOf(
            1L * 60 * 1000,
            5L * 60 * 1000,
            30L * 60 * 1000,
            2L * 60 * 60 * 1000,
            6L * 60 * 60 * 1000,
            6L * 60 * 60 * 1000,
        )

        for (expectedDelay in expectedDelays) {
            val start = clockMs.get()
            assertNull(client.ensureReady())
            val st = client.status.value as TmdbStatus.Unreachable
            assertEquals(start + expectedDelay, st.nextRetryAtMs)
            assertEquals(listOf(primaryBase(), fallbackBase()), st.triedBases)

            // Calling ensureReady before backoff expires issues zero requests
            val reqsBefore = primaryServer.requestCount + fallbackServer.requestCount
            clockMs.addAndGet(expectedDelay - 1L)
            assertNull(client.ensureReady())
            assertEquals(reqsBefore, primaryServer.requestCount + fallbackServer.requestCount)

            clockMs.addAndGet(1L)
        }

        // retryNow resets backoff back to 1 min on failure
        val beforeRetry = clockMs.get()
        val afterRetry = client.retryNow() as TmdbStatus.Unreachable
        assertEquals(beforeRetry + 1L * 60 * 1000, afterRetry.nextRetryAtMs)

        // Network recovery resets backoff and transitions to Ok when server recovers
        primaryServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = validConfigResponse()
        }
        val recovered = client.retryNow()
        assertEquals(TmdbStatus.Ok(primaryBase()), recovered)
    }

    @Test
    fun probe401_setsKeyRejected_withoutProbingSecondaryBase() = runBlocking {
        primaryServer.enqueue(
            MockResponse().setResponseCode(401).setBody("""{"status_code":7,"status_message":"Invalid API key"}"""),
        )
        fallbackServer.enqueue(validConfigResponse())

        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase(), fallbackBase()),
            ioDispatcher = Dispatchers.IO,
            sleeper = {},
        )

        assertNull(client.ensureReady())
        assertEquals(TmdbStatus.KeyRejected(usingUserKey = false), client.status.value)
        assertEquals(1, primaryServer.requestCount)
        assertEquals(0, fallbackServer.requestCount)

        // Subsequent API calls immediately return KeyRejected without network traffic
        val res = client.getJson("/3/search/movie", mapOf("query" to "test"))
        assertEquals(TmdbHttpResult.KeyRejected(usingUserKey = false), res)
        assertEquals(1, primaryServer.requestCount)
        assertEquals(0, fallbackServer.requestCount)
    }

    @Test
    fun rateLimit429_respectsRetryAfterCappedAt60s_halvesRateFor10Min_andRetriesOnce() = runBlocking {
        primaryServer.enqueue(validConfigResponse())
        primaryServer.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("Retry-After", "120")
                .setBody("""{"status_code":25,"status_message":"Rate limit exceeded"}"""),
        )
        primaryServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"results":[]}"""))

        val clockMs = AtomicLong(1_000_000L)
        val sleeps = ArrayList<Long>()
        val limiter = TmdbRateLimiter(
            clock = { clockMs.get() },
            sleeper = { ms ->
                sleeps += ms
                clockMs.addAndGet(ms)
            },
        )
        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            clock = { clockMs.get() },
            sleeper = { ms ->
                sleeps += ms
                clockMs.addAndGet(ms)
            },
            rateLimiter = limiter,
        )

        assertEquals(4.0, limiter.currentRatePerSec(clockMs.get()), 0.001)
        val res = client.getJson("/3/search/movie", mapOf("query" to "test"))
        assertTrue(res is TmdbHttpResult.Success)
        // Retry-After: 120 must be clamped to 60s
        assertTrue("Expected 60s clamped Retry-After sleep in $sleeps", sleeps.contains(60_000L))
        // Rate must be halved to 2 req/s during the 10-minute window after 429
        assertEquals(2.0, limiter.currentRatePerSec(clockMs.get()), 0.001)
        // After 10 minutes have passed, rate restores to 4 req/s
        clockMs.addAndGet(10L * 60 * 1000)
        assertEquals(4.0, limiter.currentRatePerSec(clockMs.get()), 0.001)
    }

    @Test
    fun server5xx_waits2SecondsAndRetriesOnce() = runBlocking {
        primaryServer.enqueue(validConfigResponse())
        primaryServer.enqueue(MockResponse().setResponseCode(503).setBody("temporary"))
        primaryServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"results":[]}"""))
        // Second call: two consecutive 500s -> retries once then returns Unavailable
        primaryServer.enqueue(MockResponse().setResponseCode(500).setBody("boom-1"))
        primaryServer.enqueue(MockResponse().setResponseCode(500).setBody("boom-2"))

        val clockMs = AtomicLong(1_000_000L)
        val sleeps = ArrayList<Long>()
        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            clock = { clockMs.get() },
            sleeper = { ms ->
                sleeps += ms
                clockMs.addAndGet(ms)
            },
        )

        val ok = client.getJson("/3/search/movie", mapOf("query" to "a"))
        assertTrue(ok is TmdbHttpResult.Success)
        assertTrue("Expected 2s retry sleep in $sleeps", sleeps.contains(2_000L))

        sleeps.clear()
        val failed = client.getJson("/3/search/movie", mapOf("query" to "b"))
        assertTrue(failed is TmdbHttpResult.Unavailable)
        assertTrue("Expected single 2s retry sleep in $sleeps", sleeps.count { it == 2_000L } == 1)
    }

    @Test
    fun authModes_v3QueryParam_and_v4BearerHeader() = runBlocking {
        primaryServer.enqueue(validConfigResponse())
        primaryServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"results":[]}"""))

        val v3Client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            sleeper = {},
        )
        assertTrue(v3Client.getJson("/3/search/movie", mapOf("query" to "halo")) is TmdbHttpResult.Success)
        val probeReqV3 = primaryServer.takeRequest(2, TimeUnit.SECONDS)!!
        val searchReqV3 = primaryServer.takeRequest(2, TimeUnit.SECONDS)!!
        assertNull(probeReqV3.getHeader("Authorization"))
        assertEquals(FAKE_V3_KEY, probeReqV3.requestUrl?.queryParameter("api_key"))
        assertNull(searchReqV3.getHeader("Authorization"))
        assertEquals(FAKE_V3_KEY, searchReqV3.requestUrl?.queryParameter("api_key"))

        primaryServer.enqueue(validConfigResponse())
        primaryServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"results":[]}"""))
        val v4Client = TmdbClient(
            config = newConfig(FAKE_V4_TOKEN),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            sleeper = {},
        )
        assertTrue(v4Client.getJson("/3/search/movie", mapOf("query" to "halo")) is TmdbHttpResult.Success)
        val probeReqV4 = primaryServer.takeRequest(2, TimeUnit.SECONDS)!!
        val searchReqV4 = primaryServer.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("Bearer $FAKE_V4_TOKEN", probeReqV4.getHeader("Authorization"))
        assertNull(probeReqV4.requestUrl?.queryParameter("api_key"))
        assertEquals("Bearer $FAKE_V4_TOKEN", searchReqV4.getHeader("Authorization"))
        assertNull(searchReqV4.requestUrl?.queryParameter("api_key"))
    }

    @Test
    fun emptyApiKey_issuesZeroRequests_andNfoStillWorks() = runBlocking {
        primaryServer.enqueue(validConfigResponse())

        val client = TmdbClient(
            config = newConfig(builtInKey = ""),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            sleeper = {},
        )
        val provider = TmdbProvider(client)

        assertEquals(TmdbStatus.KeyMissing, client.status.value)
        assertNull(client.ensureReady())
        assertEquals(TmdbLookupOutcome.Unavailable, provider.searchMovies("流浪地球2", 2023))
        assertEquals(TmdbLookupOutcome.Unavailable, provider.getMovieDetail("842675"))

        val fakeDriver = FakeDriver(
            sourceId = "webdav",
            listings = mapOf(
                "/" to FolderListing(
                    folderPath = "/",
                    subfolders = emptyList(),
                    videos = listOf(
                        DiscoveredVideo("v1", "雾港.2025.2160p.mkv", 1_000_000L, 10_000L),
                    ),
                    sidecars = listOf(
                        SidecarEntry(
                            name = "雾港.2025.2160p.nfo",
                            path = "/雾港.2025.2160p.nfo",
                            sizeBytes = 200L,
                            modifiedAt = 10_000L,
                            etag = null,
                        ),
                    ),
                ),
            ),
            sidecarBodies = mapOf(
                "/雾港.2025.2160p.nfo" to """<movie><title>雾港 NFO</title><year>2025</year><tmdbid>55555</tmdbid></movie>""".toByteArray(),
            ),
        )
        val scanner = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(true),
            ioDispatcher = Dispatchers.IO,
            computeDispatcher = Dispatchers.Default,
            tmdbProvider = provider,
        )
        val result = scanner.scanSourceAndAwait(fakeDriver)
        assertTrue(result.completed)
        assertEquals(0, primaryServer.requestCount)
        assertEquals(0, fallbackServer.requestCount)

        val title = db.titles().get("tmdb:movie:55555")
        assertNotNull(title)
        assertEquals("雾港 NFO", title?.title)
        assertEquals(NfoProvider.PROVIDER_NFO, title?.provider)
    }

    @Test
    fun fakeKeysNeverAppearInAnyLimeLogOrBugReport_onFailureTimeout401AndException() = runBlocking {
        val capturedLogs = CopyOnWriteArrayList<String>()
        val logger = Logger.getLogger(LimeLog::class.java.name)
        val handler = object : Handler() {
            override fun publish(record: LogRecord?) {
                record?.message?.let { capturedLogs += it }
            }
            override fun flush() {}
            override fun close() {}
        }
        logger.addHandler(handler)
        try {
            val shortTimeoutHttp = OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .connectTimeout(250, TimeUnit.MILLISECONDS)
                .readTimeout(250, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build()

            // 1) v3 key: 401 echoing key, 500 echoing key, timeout, and connection refused
            primaryServer.enqueue(
                MockResponse().setResponseCode(401)
                    .setBody("""{"status_code":7,"echo":"api_key=$FAKE_V3_KEY"}"""),
            )
            val v3Cfg = newConfig(FAKE_V3_KEY)
            val v3Client = TmdbClient(
                config = v3Cfg,
                httpClient = shortTimeoutHttp,
                officialApiBases = listOf(primaryBase()),
                ioDispatcher = Dispatchers.IO,
                sleeper = {},
            )
            v3Client.ensureReady()

            primaryServer.enqueue(validConfigResponse())
            primaryServer.enqueue(MockResponse().setResponseCode(500).setBody("failed with $FAKE_V3_KEY"))
            primaryServer.enqueue(MockResponse().setResponseCode(500).setBody("retry failed $FAKE_V3_KEY"))
            v3Client.retryNow()
            v3Client.getJson("/3/search/movie", mapOf("query" to "test"))

            // Timeout
            primaryServer.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            primaryServer.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            v3Client.getJson("/3/search/movie", mapOf("query" to "timeout"))

            // 2) v4 bearer token + user key: unreachable closed server (IOException)
            val closedServer = MockWebServer().apply { start() }
            val closedUrl = closedServer.url("").toString().trimEnd('/')
            closedServer.shutdown()
            val v4Cfg = newConfig(FAKE_V4_TOKEN).apply { setUserApiKey(FAKE_USER_KEY) }
            val v4Client = TmdbClient(
                config = v4Cfg,
                httpClient = shortTimeoutHttp,
                officialApiBases = listOf(closedUrl),
                ioDispatcher = Dispatchers.IO,
                sleeper = {},
            )
            v4Client.ensureReady()

            assertTrue("Expected at least some TMDB logs to be emitted", capturedLogs.isNotEmpty())
            for (line in capturedLogs) {
                assertFalse("v3 key leaked in log: $line", line.contains(FAKE_V3_KEY))
                assertFalse("v4 token leaked in log: $line", line.contains(FAKE_V4_TOKEN))
                assertFalse("user key leaked in log: $line", line.contains(FAKE_USER_KEY))
            }

            // 3) Shared diagnostic log redactor (used by BugReport) MUST strip every fake key
            val rawReportInput =
                "info: normal line\n" +
                    "warn: https://api.tmdb.org/3/movie/1?api_key=$FAKE_V3_KEY\n" +
                    "warn: Authorization: Bearer $FAKE_V4_TOKEN\n" +
                    "warn: leaked user $FAKE_USER_KEY\n"
            val redactedReport = TmdbLogSanitizer.redactLogText(rawReportInput)
            assertFalse("v3 key leaked in redactLogText", redactedReport.contains(FAKE_V3_KEY))
            assertFalse("v4 token leaked in redactLogText", redactedReport.contains(FAKE_V4_TOKEN))
            assertFalse("user key leaked in redactLogText", redactedReport.contains(FAKE_USER_KEY))
            assertTrue(redactedReport.contains("normal line"))
        } finally {
            logger.removeHandler(handler)
        }
    }

    @Test
    fun languageFallback_zhCnToEnUs_fillsEmptyOverviewAndReplacesPlaceholderEpisodeNames() = runBlocking {
        primaryServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                val lang = request.requestUrl?.queryParameter("language").orEmpty()
                return when {
                    path == "/3/configuration" -> validConfigResponse()
                    path == "/3/movie/101" && lang == "zh-CN" -> MockResponse().setResponseCode(200).setBody(
                        """{
                          "id": 101,
                          "title": "雾港",
                          "original_title": "Fog Harbor",
                          "release_date": "2025-05-01",
                          "overview": "",
                          "vote_average": 7.84,
                          "vote_count": 120,
                          "runtime": 118,
                          "poster_path": "/zh_poster.jpg",
                          "backdrop_path": "/zh_backdrop.jpg",
                          "genres": [{"id": 18, "name": "剧情"}],
                          "credits": {
                            "crew": [{"id": 1, "name": "林导", "job": "Director"}],
                            "cast": [{"id": 2, "name": "张演员", "character": "船长", "order": 0}]
                          }
                        }""",
                    )
                    path == "/3/movie/101" && lang == "en-US" -> MockResponse().setResponseCode(200).setBody(
                        """{
                          "id": 101,
                          "title": "Fog Harbor",
                          "original_title": "Fog Harbor",
                          "release_date": "2025-05-01",
                          "overview": "A quiet maritime mystery.",
                          "vote_average": 7.84,
                          "vote_count": 120,
                          "runtime": 118,
                          "poster_path": "/en_poster.jpg",
                          "backdrop_path": "/en_backdrop.jpg",
                          "genres": [{"id": 18, "name": "Drama"}]
                        }""",
                    )
                    path == "/3/tv/202/season/1" && lang == "zh-CN" -> MockResponse().setResponseCode(200).setBody(
                        """{
                          "season_number": 1,
                          "name": "第 1 季",
                          "poster_path": "/s1.jpg",
                          "episodes": [
                            {"season_number": 1, "episode_number": 1, "name": "第 1 集", "overview": "", "still_path": "/e1.jpg"},
                            {"season_number": 1, "episode_number": 2, "name": "真中文标题", "overview": "中文简介", "still_path": "/e2.jpg"},
                            {"season_number": 1, "episode_number": 3, "name": "Episode 3", "overview": "", "still_path": "/e3.jpg"}
                          ]
                        }""",
                    )
                    path == "/3/tv/202/season/1" && lang == "en-US" -> MockResponse().setResponseCode(200).setBody(
                        """{
                          "season_number": 1,
                          "name": "Season 1",
                          "poster_path": "/s1_en.jpg",
                          "episodes": [
                            {"season_number": 1, "episode_number": 1, "name": "Pilot", "overview": "Ep 1 English plot", "still_path": "/e1.jpg"},
                            {"season_number": 1, "episode_number": 2, "name": "English E2", "overview": "Ep 2 English plot", "still_path": "/e2.jpg"},
                            {"season_number": 1, "episode_number": 3, "name": "The Turn", "overview": "Ep 3 English plot", "still_path": "/e3.jpg"}
                          ]
                        }""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val clockMs = AtomicLong(1_000_000L)
        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY, locale = Locale.SIMPLIFIED_CHINESE),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            clock = { clockMs.get() },
            sleeper = { ms -> clockMs.addAndGet(ms) },
        )
        val provider = TmdbProvider(client)

        val movie = (provider.getMovieDetail("101") as TmdbLookupOutcome.Found).value
        assertEquals("雾港", movie.title)
        assertEquals("A quiet maritime mystery.", movie.overview)
        assertEquals(7.8f, movie.rating)
        assertEquals("/zh_poster.jpg", movie.posterPath)
        assertEquals("Director", movie.people.first().job)

        val season = (provider.getTvSeason("202", 1) as TmdbLookupOutcome.Found).value
        val byEp = season.episodes.associateBy { it.episode }
        assertEquals("Pilot", byEp[1]?.name)
        assertEquals("Ep 1 English plot", byEp[1]?.overview)
        assertEquals("真中文标题", byEp[2]?.name)
        assertEquals("中文简介", byEp[2]?.overview)
        assertEquals("The Turn", byEp[3]?.name)
        assertEquals("Ep 3 English plot", byEp[3]?.overview)
    }

    @Test
    fun customUrlValidation_httpsOnlyWithLanHttpException_andPreSaveProbeRejectsNonTmdb() = runBlocking {
        // Accepted URLs
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("https://tmdb.example.com") is TmdbUrlValidator.ValidationResult.Valid)
        val trimmed = TmdbUrlValidator.validateCustomBaseUrl("https://proxy.example.com/tmdb/") as TmdbUrlValidator.ValidationResult.Valid
        assertEquals("https://proxy.example.com/tmdb", trimmed.normalizedBaseUrl)
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("http://10.0.0.5:8080") is TmdbUrlValidator.ValidationResult.Valid)
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("http://172.16.0.1") is TmdbUrlValidator.ValidationResult.Valid)
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("http://172.31.255.254:9000") is TmdbUrlValidator.ValidationResult.Valid)
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("http://192.168.1.50:8080") is TmdbUrlValidator.ValidationResult.Valid)
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("http://nas.local:8888") is TmdbUrlValidator.ValidationResult.Valid)

        // Rejected URLs
        val publicHttp = TmdbUrlValidator.validateCustomBaseUrl("http://api.tmdb.org") as TmdbUrlValidator.ValidationResult.Invalid
        assertEquals(TmdbUrlValidator.Reason.SCHEME_HTTPS_REQUIRED, publicHttp.reason)
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("http://8.8.8.8") is TmdbUrlValidator.ValidationResult.Invalid)
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("http://172.15.0.1") is TmdbUrlValidator.ValidationResult.Invalid)
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("http://172.32.0.1") is TmdbUrlValidator.ValidationResult.Invalid)
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("http://192.169.1.1") is TmdbUrlValidator.ValidationResult.Invalid)
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("http://127.0.0.1:8080") is TmdbUrlValidator.ValidationResult.Invalid)
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("https://user:pass@example.com") is TmdbUrlValidator.ValidationResult.Invalid)
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("https://example.com?api_key=1") is TmdbUrlValidator.ValidationResult.Invalid)
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("https://example.com#frag") is TmdbUrlValidator.ValidationResult.Invalid)
        assertTrue(TmdbUrlValidator.validateCustomBaseUrl("ftp://example.com") is TmdbUrlValidator.ValidationResult.Invalid)

        // Pre-save probe rejects non-TMDB 200 HTML page without saving
        primaryServer.enqueue(MockResponse().setResponseCode(200).setBody("<html><body>Hello Nginx</body></html>"))
        val cfg = newConfig(FAKE_V3_KEY)
        val client = TmdbClient(
            config = cfg,
            httpClient = testHttp,
            officialApiBases = listOf(fallbackBase()),
            ioDispatcher = Dispatchers.IO,
            sleeper = {},
            allowLoopbackCustomUrlsForTest = true,
        )
        val rejected = client.validateAndSaveCustomApiBase(primaryBase())
        assertEquals(
            TmdbSaveBaseResult.Rejected(TmdbSaveBaseResult.RejectReason.NOT_TMDB_ENDPOINT),
            rejected,
        )
        assertNull(cfg.getCustomApiBaseUrl())

        // Valid TMDB /3/configuration succeeds and saves
        primaryServer.enqueue(validConfigResponse())
        assertEquals(TmdbSaveBaseResult.Saved, client.validateAndSaveCustomApiBase(primaryBase()))
        assertEquals(primaryBase(), cfg.getCustomApiBaseUrl())

        // Blank clears back to auto
        fallbackServer.enqueue(validConfigResponse())
        assertEquals(TmdbSaveBaseResult.Saved, client.validateAndSaveCustomApiBase("   "))
        assertNull(cfg.getCustomApiBaseUrl())
    }

    @Test
    fun userApiKey_secretBoxRoundtrip_ciphertextDiffersFromPlaintext_tail4AndClear() {
        val kv = InMemoryTmdbKeyValueStore()
        val cfg = newConfig(builtInKey = FAKE_V3_KEY, kv = kv)
        assertFalse(cfg.hasUserApiKey())
        assertNull(cfg.userApiKeyTail4())
        assertEquals(FAKE_V3_KEY, cfg.effectiveApiKey())

        cfg.setUserApiKey(FAKE_USER_KEY)
        assertTrue(cfg.hasUserApiKey())
        assertEquals("4321", cfg.userApiKeyTail4())
        assertEquals(FAKE_USER_KEY, cfg.effectiveApiKey())

        // Stored value in KV must be encrypted, not plaintext
        val storedCiphertext = kv.getString("user_api_key_enc")
        assertNotNull(storedCiphertext)
        assertNotEquals(FAKE_USER_KEY, storedCiphertext)
        assertFalse(storedCiphertext!!.contains(FAKE_USER_KEY))

        // Reading back via fresh config instance using same KV + key decrypts identically
        val cfg2 = newConfig(builtInKey = FAKE_V3_KEY, kv = kv)
        assertEquals(FAKE_USER_KEY, cfg2.getUserApiKey())
        assertEquals("4321", cfg2.userApiKeyTail4())

        // Clearing reverts to built-in key
        cfg2.setUserApiKey(null)
        assertFalse(cfg2.hasUserApiKey())
        assertNull(cfg2.userApiKeyTail4())
        assertEquals(FAKE_V3_KEY, cfg2.effectiveApiKey())
    }

    @Test
    fun metaArtCache_keysAndLruTrim_evictsOldestDownToTarget() {
        // TMDB key is independent of image base URL
        val k1 = MetaArtCache.cacheKey("/poster123.jpg", MetaArtKind.POSTER)
        val k2 = MetaArtCache.cacheKey("/poster123.jpg", MetaArtKind.POSTER)
        val k3 = MetaArtCache.cacheKey("/poster123.jpg", MetaArtKind.BACKDROP)
        assertEquals(k1, k2)
        assertNotEquals(k1, k3)
        assertEquals("https://img.example.com/t/p/w342/poster123.jpg", MetaArtCache.buildTmdbImageUrl("https://img.example.com", "/poster123.jpg", MetaArtKind.POSTER))
        assertEquals("https://image.tmdb.org/t/p/w1280/bg.jpg", MetaArtCache.buildTmdbImageUrl("https://image.tmdb.org", "/bg.jpg", MetaArtKind.BACKDROP))
        assertEquals("https://image.tmdb.org/t/p/w185/p.jpg", MetaArtCache.buildTmdbImageUrl("https://image.tmdb.org", "/p.jpg", MetaArtKind.PROFILE))
        assertEquals("https://image.tmdb.org/t/p/w300/s.jpg", MetaArtCache.buildTmdbImageUrl("https://image.tmdb.org", "/s.jpg", MetaArtKind.STILL))

        // Sidecar cache key changes when etag/mtime changes
        val loc1 = SidecarArtLocator.encode("webdav", "/a/poster.jpg", "e1")
        val loc2 = SidecarArtLocator.encode("webdav", "/a/poster.jpg", "e2")
        val s1 = MetaArtCache.cacheKey(loc1, MetaArtKind.POSTER)
        val s2 = MetaArtCache.cacheKey(loc2, MetaArtKind.POSTER)
        assertNotEquals(s1, s2)

        // LRU eviction: max 500 KB -> target 300 KB
        val cacheDir = File(tempDir, "meta-art")
        val payload = ByteArray(100_000) { 0x5A }
        val baseTime = 1_700_000_000_000L
        for (i in 1..6) {
            val f = MetaArtCache.putBytes(cacheDir, "key-$i", payload, nowMs = baseTime + i * 10_000L)
            assertNotNull(f)
        }
        // Access key-1 at a newer timestamp so it becomes the MOST recently used
        val touched = MetaArtCache.getFileIfPresent(cacheDir, "key-1", nowMs = baseTime + 999_000L)
        assertNotNull(touched)

        MetaArtCache.trimToBudget(cacheDir, maxBytes = 500_000L, targetBytes = 300_000L)
        assertTrue(
            "Expected cache <= 300KB, got ${MetaArtCache.totalSizeBytes(cacheDir)}",
            MetaArtCache.totalSizeBytes(cacheDir) <= 300_000L,
        )
        assertNotNull("Recently accessed key-1 must survive LRU trim", MetaArtCache.getFileIfPresent(cacheDir, "key-1", nowMs = baseTime + 1_000_000L))
        assertNotNull("Newest key-6 must survive LRU trim", MetaArtCache.getFileIfPresent(cacheDir, "key-6", nowMs = baseTime + 1_000_000L))
        assertNull("Oldest unused key-2 must be evicted", MetaArtCache.getFileIfPresent(cacheDir, "key-2", nowMs = baseTime + 1_000_000L))
        assertNull("Old unused key-3 must be evicted", MetaArtCache.getFileIfPresent(cacheDir, "key-3", nowMs = baseTime + 1_000_000L))
    }

    @Test
    fun scannerWithTmdb_dedupNfoBackfillImdbFindUnknownThresholdPendingRecoveryBatteryAndTtlRefresh() = runBlocking {
        val searchTvCount = AtomicInteger(0)
        val detailTvCount = AtomicInteger(0)
        val seasonTvCount = AtomicInteger(0)
        val detailMovieCount = AtomicInteger(0)
        val serverOnline = AtomicBoolean(true)
        val movieRefreshTitle = java.util.concurrent.atomic.AtomicReference("流浪地球2")

        primaryServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!serverOnline.get()) {
                    return MockResponse().setResponseCode(503).setBody("offline")
                }
                val path = request.requestUrl?.encodedPath.orEmpty()
                val query = request.requestUrl?.queryParameter("query").orEmpty()
                return when {
                    path == "/3/configuration" -> validConfigResponse()
                    path == "/3/search/tv" && query == "三体" -> {
                        searchTvCount.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{"results":[{"id":3001,"name":"三体","original_name":"Three-Body","first_air_date":"2023-01-15"}]}""",
                        )
                    }
                    path == "/3/tv/3001" -> {
                        detailTvCount.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{
                              "id":3001,"name":"三体","original_name":"Three-Body","first_air_date":"2023-01-15",
                              "overview":"纳米物理学家汪淼","vote_average":8.2,"vote_count":500,"status":"Returning Series",
                              "number_of_seasons":1,"poster_path":"/santi_poster.jpg","backdrop_path":"/santi_bg.jpg",
                              "seasons":[{"season_number":1,"name":"第 1 季","poster_path":"/santi_s1.jpg","episode_count":30}],
                              "credits":{"cast":[{"id":10,"name":"张鲁一","character":"汪淼","order":0}]}
                            }""",
                        )
                    }
                    path == "/3/tv/3001/season/1" -> {
                        seasonTvCount.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{
                              "season_number":1,"name":"第 1 季","poster_path":"/santi_s1.jpg",
                              "episodes":[
                                {"season_number":1,"episode_number":1,"name":"宇宙闪烁","overview":"第一集","still_path":"/e1.jpg"},
                                {"season_number":1,"episode_number":2,"name":"台球","overview":"第二集","still_path":"/e2.jpg"},
                                {"season_number":1,"episode_number":3,"name":"倒计时","overview":"第三集","still_path":"/e3.jpg"}
                              ]
                            }""",
                        )
                    }
                    path == "/3/find/tt9999999" -> MockResponse().setResponseCode(200).setBody(
                        """{"movie_results":[{"id":842675,"title":"流浪地球2"}],"tv_results":[]}""",
                    )
                    path == "/3/movie/842675" -> {
                        detailMovieCount.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{
                              "id":842675,"imdb_id":"tt9999999","title":"${movieRefreshTitle.get()}","original_title":"The Wandering Earth II",
                              "release_date":"2023-01-22","overview":"太阳即将毁灭","vote_average":7.6,"vote_count":800,
                              "runtime":173,"poster_path":"/earth2.jpg","backdrop_path":"/earth2_bg.jpg",
                              "genres":[{"id":878,"name":"科幻"}],
                              "credits":{"crew":[{"id":20,"name":"郭帆","job":"Director"}],"cast":[{"id":21,"name":"吴京","character":"刘培强","order":0}]}
                            }""",
                        )
                    }
                    path == "/3/search/movie" && query == "雾港" -> MockResponse().setResponseCode(200).setBody(
                        // Two identical-title movies -> ambiguous (score capped at 0.75 < 0.85 for UNKNOWN!)
                        """{"results":[
                          {"id":9001,"title":"雾港","release_date":"1998-01-01"},
                          {"id":9002,"title":"雾港","release_date":"2025-01-01"}
                        ]}""",
                    )
                    path == "/3/search/movie" && query == "让子弹飞" -> MockResponse().setResponseCode(200).setBody(
                        """{"results":[{"id":4001,"title":"让子弹飞","release_date":"2010-12-16"}]}""",
                    )
                    path == "/3/movie/4001" -> MockResponse().setResponseCode(200).setBody(
                        """{
                          "id":4001,"title":"让子弹飞","original_title":"Let the Bullets Fly","release_date":"2010-12-16",
                          "overview":"民国年间","vote_average":8.1,"vote_count":600,"poster_path":"/bullets.jpg"
                        }""",
                    )
                    else -> MockResponse().setResponseCode(200).setBody("""{"results":[]}""")
                }
            }
        }

        val clockMs = AtomicLong(1_700_000_000_000L)
        val batteryAllowsPrefetch = AtomicBoolean(false)
        val prefetchedPosters = CopyOnWriteArrayList<String>()
        val trimmedCount = AtomicInteger(0)

        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            clock = { clockMs.get() },
            sleeper = { ms -> clockMs.addAndGet(ms) },
        )
        val provider = TmdbProvider(client)
        val scanner = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(true),
            ioDispatcher = Dispatchers.IO,
            computeDispatcher = Dispatchers.Default,
            imagePrefetchAllowedProvider = { batteryAllowsPrefetch.get() },
            clock = { clockMs.get() },
            tmdbProvider = provider,
            onPrefetchPoster = { prefetchedPosters += it },
            onTrimMetaArtCache = { trimmedCount.incrementAndGet() },
        )

        val driver = FakeDriver(
            sourceId = "webdav",
            listings = mapOf(
                "/" to FolderListing(
                    folderPath = "/",
                    subfolders = listOf(
                        DiscoveredFolder("/三体", "/三体", "三体", depth = 1),
                        DiscoveredFolder("/movies", "/movies", "movies", depth = 1),
                    ),
                    videos = emptyList(),
                    sidecars = emptyList(),
                ),
                "/三体" to FolderListing(
                    folderPath = "/三体",
                    subfolders = emptyList(),
                    videos = listOf(
                        DiscoveredVideo("ep1", "三体.S01E01.1080p.mkv", 500, 1000),
                        DiscoveredVideo("ep2", "三体.S01E02.1080p.mkv", 500, 1000),
                        DiscoveredVideo("ep3", "三体.S01E03.1080p.mkv", 500, 1000),
                    ),
                    sidecars = emptyList(),
                ),
                "/movies" to FolderListing(
                    folderPath = "/movies",
                    subfolders = emptyList(),
                    videos = listOf(
                        // Movie with IMDb-only NFO (custom title must win; TMDB backfills poster/overview/cast)
                        DiscoveredVideo("m1", "earth2.2023.2160p.mkv", 900, 1000),
                        // UNKNOWN without year & ambiguous (2 works named 雾港 -> 0.75 < 0.85 -> UNMATCHED)
                        DiscoveredVideo("m2", "雾港.mkv", 900, 1000),
                        // UNKNOWN without year & unique exact match (>= 0.85 -> MATCHED)
                        DiscoveredVideo("m3", "让子弹飞.mkv", 900, 1000),
                    ),
                    sidecars = listOf(
                        SidecarEntry(
                            name = "earth2.2023.2160p.nfo",
                            path = "/movies/earth2.2023.2160p.nfo",
                            sizeBytes = 120,
                            modifiedAt = 1000,
                            etag = null,
                        ),
                    ),
                ),
            ),
            sidecarBodies = mapOf(
                "/movies/earth2.2023.2160p.nfo" to """<movie><title>自定流浪地球2</title><uniqueid type="imdb">tt9999999</uniqueid></movie>""".toByteArray(),
            ),
        )

        // 1) Scan with battery low -> zero poster prefetches, full dedup & matching
        val res1 = scanner.scanSourceAndAwait(driver)
        assertTrue(res1.completed)
        assertEquals(1, searchTvCount.get())
        assertEquals(1, detailTvCount.get())
        assertEquals(1, seasonTvCount.get())
        assertEquals(0, prefetchedPosters.size)
        assertEquals(1, trimmedCount.get())

        // Verify NFO title wins while TMDB backfills overview, poster, cast
        val m1File = db.libraryFiles().get("webdav", "m1")!!
        assertEquals("tmdb:movie:842675", m1File.titleKey)
        assertEquals(MatchState.MATCHED.name, m1File.matchState)
        assertEquals(MatchScorer.CONFIDENCE_EXACT_ID, m1File.confidence, 0.001f)
        val m1Title = db.titles().get("tmdb:movie:842675")!!
        assertEquals("自定流浪地球2", m1Title.title)
        assertEquals("太阳即将毁灭", m1Title.overview)
        assertEquals("/earth2.jpg", m1Title.posterUrl)
        assertEquals(NfoProvider.PROVIDER_NFO, m1Title.provider)
        assertTrue(db.titles().listPeople("tmdb:movie:842675").any { it.name == "郭帆" && it.job == "Director" })

        // Verify UNKNOWN threshold: ambiguous 雾港 stays UNMATCHED; unique 让子弹飞 matches
        val m2File = db.libraryFiles().get("webdav", "m2")!!
        assertEquals(MatchState.UNMATCHED.name, m2File.matchState)
        assertNull(m2File.titleKey)
        val m3File = db.libraryFiles().get("webdav", "m3")!!
        assertEquals(MatchState.MATCHED.name, m3File.matchState)
        assertEquals("tmdb:movie:4001", m3File.titleKey)

        // Verify episode metadata populated from single season call
        val s1Eps = db.titles().listEpisodes("tmdb:tv:3001")
        assertEquals(3, s1Eps.size)
        assertEquals("宇宙闪烁", s1Eps.first { it.episode == 1 }.name)

        // 2) TTL refresh check: advance 8 days -> Returning Series refreshes (7d TTL), Movie does NOT (30d TTL)
        clockMs.addAndGet(8L * 24 * 60 * 60 * 1000)
        batteryAllowsPrefetch.set(true)
        val movieDetailsBefore = detailMovieCount.get()
        val tvDetailsBefore = detailTvCount.get()
        val res2 = scanner.scanSourceAndAwait(driver)
        assertTrue(res2.completed)
        assertEquals(tvDetailsBefore + 1, detailTvCount.get())
        assertEquals(movieDetailsBefore, detailMovieCount.get())
        assertTrue("Expected poster prefetch when battery OK", prefetchedPosters.contains("/santi_poster.jpg"))

        // Advance another 25 days (total 33d) -> Movie now refreshes (30d TTL)
        clockMs.addAndGet(25L * 24 * 60 * 60 * 1000)
        val res3 = scanner.scanSourceAndAwait(driver)
        assertTrue(res3.completed)
        assertEquals(movieDetailsBefore + 1, detailMovieCount.get())

        // 3) Offline scan leaves PENDING -> online recovery resolves PENDING with ZERO listFolder calls
        serverOnline.set(false)
        client.config.clearCachedGoodApiBase()
        val offlineDriver = FakeDriver(
            sourceId = "local",
            listings = mapOf(
                "/" to FolderListing(
                    folderPath = "/",
                    subfolders = emptyList(),
                    videos = listOf(DiscoveredVideo("p1", "让子弹飞.2010.1080p.mkv", 777, 2000)),
                    sidecars = emptyList(),
                ),
            ),
            sidecarBodies = emptyMap(),
        )
        assertTrue(scanner.scanSourceAndAwait(offlineDriver).completed)
        assertEquals(1, offlineDriver.listFolderCalls.get())
        val pendingRow = db.libraryFiles().get("local", "p1")!!
        assertEquals(MatchState.PENDING.name, pendingRow.matchState)

        // Bring server back online, reset backoff, and process PENDING without touching offlineDriver
        serverOnline.set(true)
        assertTrue(client.retryNow() is TmdbStatus.Ok)
        val resolvedCount = scanner.processPendingWithTmdbAndAwait()
        assertEquals(1, resolvedCount)
        assertEquals("PENDING recovery must NOT re-list folders", 1, offlineDriver.listFolderCalls.get())
        val matchedAfterRecovery = db.libraryFiles().get("local", "p1")!!
        assertEquals(MatchState.MATCHED.name, matchedAfterRecovery.matchState)
        assertEquals("tmdb:movie:4001", matchedAfterRecovery.titleKey)
    }

    private class FakeDriver(
        override val sourceId: String,
        private val listings: Map<String, FolderListing>,
        private val sidecarBodies: Map<String, ByteArray>,
    ) : LibrarySourceDriver {
        override val sourceKind: SourceKind = SourceKind.WEBDAV
        val listFolderCalls = AtomicInteger(0)

        override fun rootFolder(): DiscoveredFolder = DiscoveredFolder("/", "/", "", 0)

        override suspend fun listFolder(folder: DiscoveredFolder): FolderListing {
            listFolderCalls.incrementAndGet()
            return listings[folder.folderPath] ?: FolderListing(folder.folderPath, emptyList(), emptyList(), emptyList())
        }

        override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray? =
            sidecarBodies[path]?.takeIf { it.size <= maxBytes }
    }

    companion object {
        private const val FAKE_V3_KEY = "test-tmdb-v3-key-not-real-9876"
        private const val FAKE_V4_TOKEN = "eyJhbGciOiJIUzI1NiJ9.test-tmdb-v4-token-not-real.fakesig1234"
        private const val FAKE_USER_KEY = "test-user-tmdb-key-not-real-4321"
    }
}
