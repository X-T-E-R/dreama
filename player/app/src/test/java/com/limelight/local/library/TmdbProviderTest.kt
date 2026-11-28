package com.limelight.local.library

import android.app.Application
import androidx.core.content.ContextCompat
import androidx.room.Room
import com.limelight.LimeLog
import com.limelight.R
import com.limelight.local.media.Artworks
import com.limelight.local.media.SourceKind
import com.limelight.local.media.WallDatabase
import com.limelight.local.plugin.SoftwareAesSecretBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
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
import java.util.concurrent.CountDownLatch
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

    // -------------------------------------------------------------------------
    // P3 R1 review regression tests
    // -------------------------------------------------------------------------

    @Test
    fun pendingBackfill_removeSourceDuringInFlightTmdb_neverResurrectsRows() = runBlocking {
        val searchEntered = CountDownLatch(1)
        val allowSearchFinish = CountDownLatch(1)
        val online = AtomicBoolean(false)

        primaryServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!online.get()) return MockResponse().setResponseCode(503)
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    "/3/configuration" -> validConfigResponse()
                    "/3/search/movie" -> {
                        searchEntered.countDown()
                        allowSearchFinish.await(5, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(200).setBody(
                            """{"results":[{"id":4001,"title":"让子弹飞","release_date":"2010-12-16"}]}""",
                        )
                    }
                    "/3/movie/4001" -> MockResponse().setResponseCode(200).setBody(
                        """{"id":4001,"title":"让子弹飞","release_date":"2010-12-16","overview":"民国年间","poster_path":"/b.jpg"}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val clockMs = AtomicLong(1_700_000_000_000L)
        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            clock = { clockMs.get() },
            sleeper = { ms -> clockMs.addAndGet(ms) },
        )
        val scanner = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(true),
            ioDispatcher = Dispatchers.IO,
            computeDispatcher = Dispatchers.Default,
            clock = { clockMs.get() },
            tmdbProvider = TmdbProvider(client),
        )
        try {
            val driver = FakeDriver(
                sourceId = "webdav",
                listings = mapOf(
                    "/" to FolderListing(
                        folderPath = "/",
                        subfolders = emptyList(),
                        videos = listOf(DiscoveredVideo("m1", "让子弹飞.2010.1080p.mkv", 500, 1000)),
                        sidecars = emptyList(),
                    ),
                ),
                sidecarBodies = emptyMap(),
            )
            assertTrue(scanner.scanSourceAndAwait(driver).completed)
            assertEquals(MatchState.PENDING.name, db.libraryFiles().get("webdav", "m1")?.matchState)

            online.set(true)
            assertTrue(client.retryNow() is TmdbStatus.Ok)

            val backfillJob = launch(Dispatchers.IO) {
                scanner.processPendingWithTmdbAndAwait()
            }
            assertTrue("Expected TMDB search to start", searchEntered.await(5, TimeUnit.SECONDS))

            // Start removeSource while TMDB request is in-flight; release HTTP shortly after so
            // cancellation + sourceMutex serialization + transactional re-read all guard writes.
            val removeJob = launch(Dispatchers.IO) {
                scanner.removeSource("webdav")
            }
            delay(50)
            allowSearchFinish.countDown()

            removeJob.join()
            backfillJob.join()

            assertTrue(
                "Deleted source rows must never be resurrected by in-flight PENDING backfill",
                db.libraryFiles().listBySource("webdav").isEmpty(),
            )
            assertNull(db.librarySources().get("webdav"))
        } finally {
            allowSearchFinish.countDown()
            scanner.close()
        }
    }

    @Test
    fun pendingBackfill_userLocksRowDuringInFlightTmdb_doesNotOverwriteLockedRow() = runBlocking {
        val searchEntered = CountDownLatch(1)
        val allowSearchFinish = CountDownLatch(1)
        val online = AtomicBoolean(false)

        primaryServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!online.get()) return MockResponse().setResponseCode(503)
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    "/3/configuration" -> validConfigResponse()
                    "/3/search/movie" -> {
                        searchEntered.countDown()
                        allowSearchFinish.await(5, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(200).setBody(
                            """{"results":[{"id":4001,"title":"让子弹飞","release_date":"2010-12-16"}]}""",
                        )
                    }
                    "/3/movie/4001" -> MockResponse().setResponseCode(200).setBody(
                        """{"id":4001,"title":"让子弹飞","release_date":"2010-12-16","overview":"民国年间","poster_path":"/b.jpg"}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val clockMs = AtomicLong(1_700_000_000_000L)
        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            clock = { clockMs.get() },
            sleeper = { ms -> clockMs.addAndGet(ms) },
        )
        val scanner = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(true),
            ioDispatcher = Dispatchers.IO,
            computeDispatcher = Dispatchers.Default,
            clock = { clockMs.get() },
            tmdbProvider = TmdbProvider(client),
        )
        try {
            val driver = FakeDriver(
                sourceId = "webdav",
                listings = mapOf(
                    "/" to FolderListing(
                        folderPath = "/",
                        subfolders = emptyList(),
                        videos = listOf(DiscoveredVideo("m1", "让子弹飞.2010.1080p.mkv", 500, 1000)),
                        sidecars = emptyList(),
                    ),
                ),
                sidecarBodies = emptyMap(),
            )
            assertTrue(scanner.scanSourceAndAwait(driver).completed)
            val initial = db.libraryFiles().get("webdav", "m1")!!
            assertEquals(MatchState.PENDING.name, initial.matchState)

            online.set(true)
            assertTrue(client.retryNow() is TmdbStatus.Ok)

            val backfillDeferred = async(Dispatchers.IO) {
                scanner.processPendingWithTmdbAndAwait()
            }
            assertTrue("Expected TMDB search to start", searchEntered.await(5, TimeUnit.SECONDS))

            // Simulate user manually identifying & locking the row while TMDB lookup is in-flight
            db.libraryFiles().upsert(
                initial.copy(
                    titleKey = "tmdb:movie:777777",
                    matchState = MatchState.MATCHED.name,
                    matchSource = MatchSource.USER.name,
                    confidence = 1.0f,
                    locked = true,
                ),
            )
            allowSearchFinish.countDown()

            val committed = backfillDeferred.await()
            assertEquals(0, committed)
            val after = db.libraryFiles().get("webdav", "m1")!!
            assertTrue(after.locked)
            assertEquals("tmdb:movie:777777", after.titleKey)
            assertEquals(MatchSource.USER.name, after.matchSource)
        } finally {
            allowSearchFinish.countDown()
            scanner.close()
        }
    }

    @Test
    fun pendingBackfill_concurrentWithIncrementalScan_requestsEachRowOnce() = runBlocking {
        val searchRequests = AtomicInteger(0)
        val detailRequests = AtomicInteger(0)
        val online = AtomicBoolean(false)

        primaryServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!online.get()) return MockResponse().setResponseCode(503)
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    "/3/configuration" -> validConfigResponse()
                    "/3/search/movie" -> {
                        searchRequests.incrementAndGet()
                        Thread.sleep(60)
                        MockResponse().setResponseCode(200).setBody(
                            """{"results":[{"id":4001,"title":"让子弹飞","release_date":"2010-12-16"}]}""",
                        )
                    }
                    "/3/movie/4001" -> {
                        detailRequests.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{"id":4001,"title":"让子弹飞","release_date":"2010-12-16","overview":"民国年间","poster_path":"/b.jpg"}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val clockMs = AtomicLong(1_700_000_000_000L)
        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            clock = { clockMs.get() },
            sleeper = { ms -> clockMs.addAndGet(ms) },
        )
        val scanner = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(true),
            ioDispatcher = Dispatchers.IO,
            computeDispatcher = Dispatchers.Default,
            clock = { clockMs.get() },
            tmdbProvider = TmdbProvider(client),
        )
        try {
            val driver = FakeDriver(
                sourceId = "webdav",
                listings = mapOf(
                    "/" to FolderListing(
                        folderPath = "/",
                        subfolders = emptyList(),
                        videos = listOf(DiscoveredVideo("m1", "让子弹飞.2010.1080p.mkv", 500, 1000)),
                        sidecars = emptyList(),
                    ),
                ),
                sidecarBodies = emptyMap(),
            )
            assertTrue(scanner.scanSourceAndAwait(driver).completed)
            assertEquals(MatchState.PENDING.name, db.libraryFiles().get("webdav", "m1")?.matchState)

            online.set(true)
            assertTrue(client.retryNow() is TmdbStatus.Ok)

            // Fire incremental scan AND PENDING backfill concurrently on the same source
            val scanDeferred = async(Dispatchers.IO) { scanner.scanSourceAndAwait(driver) }
            val backfillDeferred = async(Dispatchers.IO) { scanner.processPendingWithTmdbAndAwait() }
            assertTrue(scanDeferred.await().completed)
            backfillDeferred.await()

            assertEquals("Each PENDING row must be searched exactly once", 1, searchRequests.get())
            assertEquals("Each PENDING row detail must be fetched exactly once", 1, detailRequests.get())
            val row = db.libraryFiles().get("webdav", "m1")!!
            assertEquals(MatchState.MATCHED.name, row.matchState)
            assertEquals("tmdb:movie:4001", row.titleKey)
        } finally {
            scanner.close()
        }
    }

    @Test
    fun defaultHttpClient_disablesRedirects_andTreats3xxAsError() = runBlocking {
        val defaultClient = TmdbClient.defaultHttpClient()
        assertFalse("followRedirects must be false", defaultClient.followRedirects)
        assertFalse("followSslRedirects must be false", defaultClient.followSslRedirects)

        val noRedirectTestHttp = defaultClient.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build()

        // 1) Probe returns 302 redirecting to fallbackServer -> must NOT follow redirect!
        primaryServer.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "${fallbackBase()}/stolen"),
        )
        val probeClient = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = noRedirectTestHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            sleeper = {},
        )
        assertNull(probeClient.ensureReady())
        assertEquals("Redirect target must receive zero requests during probe", 0, fallbackServer.requestCount)

        // 2) getJson returns 302 redirecting to fallbackServer -> must treat as Unavailable & NOT forward api_key!
        primaryServer.enqueue(validConfigResponse())
        primaryServer.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "${fallbackBase()}/leak"),
        )
        val apiClient = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = noRedirectTestHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            sleeper = {},
        )
        val result = apiClient.getJson("/3/search/movie", mapOf("query" to "test"))
        assertTrue("Expected Unavailable on 302 redirect, got $result", result is TmdbHttpResult.Unavailable)
        assertEquals("Redirect target must receive zero requests during getJson", 0, fallbackServer.requestCount)
    }

    @Test
    fun ioExceptionFailover_doesNotResetBackoff_escalatesSchedule() = runBlocking {
        val clockMs = AtomicLong(1_000_000L)
        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            clock = { clockMs.get() },
            sleeper = { ms -> clockMs.addAndGet(ms) },
        )

        // Initial probe succeeds -> cached good base
        primaryServer.enqueue(validConfigResponse())
        assertEquals(primaryBase(), client.ensureReady())

        // Request hits IOException -> failover force-probes -> fails -> failure #1 (1 min)
        primaryServer.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        primaryServer.enqueue(MockResponse().setResponseCode(503))
        val res1 = client.getJson("/3/search/movie", mapOf("query" to "flaky"))
        assertTrue("Expected Unavailable after IO failover, got $res1", res1 is TmdbHttpResult.Unavailable)
        val s1 = client.status.value as TmdbStatus.Unreachable
        assertEquals(1L * 60 * 1000, s1.nextRetryAtMs - clockMs.get())

        // Another forceProbe (resetBackoff = false) while failing must escalate to 5 min (NOT reset to 1 min!)
        primaryServer.enqueue(MockResponse().setResponseCode(503))
        assertNull(client.ensureReady(forceProbe = true, resetBackoff = false))
        val s2 = client.status.value as TmdbStatus.Unreachable
        assertEquals(5L * 60 * 1000, s2.nextRetryAtMs - clockMs.get())

        // Next failure after 5 min cooldown escalates to 30 min
        clockMs.addAndGet(5L * 60 * 1000 + 1L)
        primaryServer.enqueue(MockResponse().setResponseCode(503))
        assertNull(client.ensureReady(forceProbe = false))
        val s3 = client.status.value as TmdbStatus.Unreachable
        assertEquals(30L * 60 * 1000, s3.nextRetryAtMs - clockMs.get())

        // Once a probe succeeds, backoff resets back to 1 min on subsequent failure
        clockMs.addAndGet(30L * 60 * 1000 + 1L)
        primaryServer.enqueue(validConfigResponse())
        assertEquals(primaryBase(), client.ensureReady(forceProbe = false))
        primaryServer.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        primaryServer.enqueue(MockResponse().setResponseCode(503))
        val res2 = client.getJson("/3/search/movie", mapOf("query" to "again"))
        assertTrue("Expected Unavailable after post-recovery IO failover, got $res2", res2 is TmdbHttpResult.Unavailable)
        val sReset = client.status.value as TmdbStatus.Unreachable
        assertEquals(1L * 60 * 1000, sReset.nextRetryAtMs - clockMs.get())
    }

    @Test
    fun pendingBackfill_preservesNfoPeopleSidecarSeasonPosterAndEpisodeNfoThumb() = runBlocking {
        val online = AtomicBoolean(false)
        primaryServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!online.get()) return MockResponse().setResponseCode(503)
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    "/3/configuration" -> validConfigResponse()
                    "/3/find/tt8888888" -> MockResponse().setResponseCode(200).setBody(
                        """{"movie_results":[],"tv_results":[{"id":5501,"name":"三体"}]}""",
                    )
                    "/3/tv/5501" -> MockResponse().setResponseCode(200).setBody(
                        """{
                          "id":5501,"name":"TMDB三体","original_name":"Three-Body","first_air_date":"2023-01-15",
                          "overview":"TMDB剧集简介","vote_average":8.4,"vote_count":700,"status":"Returning Series",
                          "number_of_seasons":1,"poster_path":"/tmdb_show.jpg","backdrop_path":"/tmdb_bg.jpg",
                          "seasons":[{"season_number":1,"name":"第 1 季","poster_path":"/tmdb_s1.jpg","episode_count":2}],
                          "credits":{
                            "crew":[{"id":90,"name":"TMDB导演","job":"Director"}],
                            "cast":[{"id":91,"name":"TMDB演员","character":"角色","order":0}]
                          }
                        }""",
                    )
                    "/3/tv/5501/season/1" -> MockResponse().setResponseCode(200).setBody(
                        """{
                          "season_number":1,"name":"第 1 季","poster_path":"/tmdb_s1.jpg",
                          "episodes":[
                            {"season_number":1,"episode_number":1,"name":"TMDB第1集","overview":"TMDB第1集简介","still_path":"/tmdb_e1.jpg"},
                            {"season_number":1,"episode_number":2,"name":"TMDB第2集","overview":"TMDB第2集简介","still_path":"/tmdb_e2.jpg"}
                          ]
                        }""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val clockMs = AtomicLong(1_700_000_000_000L)
        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            clock = { clockMs.get() },
            sleeper = { ms -> clockMs.addAndGet(ms) },
        )
        val scanner = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(true),
            ioDispatcher = Dispatchers.IO,
            computeDispatcher = Dispatchers.Default,
            clock = { clockMs.get() },
            tmdbProvider = TmdbProvider(client),
        )
        try {
            val driver = FakeDriver(
                sourceId = "webdav",
                listings = mapOf(
                    "/" to FolderListing(
                        folderPath = "/",
                        subfolders = listOf(DiscoveredFolder("/三体", "/三体", "三体", depth = 1)),
                        videos = emptyList(),
                        sidecars = emptyList(),
                    ),
                    "/三体" to FolderListing(
                        folderPath = "/三体",
                        subfolders = emptyList(),
                        videos = listOf(
                            DiscoveredVideo("ep1", "三体.S01E01.1080p.mkv", 500, 1000),
                            DiscoveredVideo("ep2", "三体.S01E02.1080p.mkv", 500, 1000),
                        ),
                        sidecars = listOf(
                            SidecarEntry("tvshow.nfo", "/三体/tvshow.nfo", 300, 1000, null),
                            SidecarEntry("poster.jpg", "/三体/poster.jpg", 100, 1000, null),
                            SidecarEntry("season01-poster.jpg", "/三体/season01-poster.jpg", 100, 1000, null),
                            SidecarEntry("三体.S01E01.1080p.nfo", "/三体/三体.S01E01.1080p.nfo", 200, 1000, null),
                            SidecarEntry("三体.S01E01.1080p-thumb.jpg", "/三体/三体.S01E01.1080p-thumb.jpg", 100, 1000, null),
                        ),
                    ),
                ),
                sidecarBodies = mapOf(
                    "/三体/tvshow.nfo" to """
                        <tvshow>
                          <title>本地自定义三体</title>
                          <uniqueid type="imdb">tt8888888</uniqueid>
                          <director>本地导演</director>
                          <actor><name>本地主演</name><role>汪淼</role></actor>
                        </tvshow>
                    """.trimIndent().toByteArray(),
                    "/三体/三体.S01E01.1080p.nfo" to """
                        <episodedetails>
                          <title>本地第1集标题</title>
                          <plot>本地第1集简介</plot>
                        </episodedetails>
                    """.trimIndent().toByteArray(),
                ),
            )

            // 1) Offline scan: NFO has IMDb id only (no TMDB id) -> rows land in PENDING with local NFO/sidecars
            assertTrue(scanner.scanSourceAndAwait(driver).completed)
            assertEquals(MatchState.PENDING.name, db.libraryFiles().get("webdav", "ep1")?.matchState)
            assertEquals(MatchState.PENDING.name, db.libraryFiles().get("webdav", "ep2")?.matchState)

            // 2) Online PENDING backfill migrates to tmdb:tv:5501 while preserving NFO + sidecars
            online.set(true)
            assertTrue(client.retryNow() is TmdbStatus.Ok)
            val resolved = scanner.processPendingWithTmdbAndAwait()
            assertEquals(2, resolved)

            val show = db.titles().get("tmdb:tv:5501")!!
            assertEquals("本地自定义三体", show.title)
            assertEquals("TMDB剧集简介", show.overview) // missing in NFO -> backfilled from TMDB
            assertTrue("Local show poster must win", show.posterUrl?.startsWith("sidecar://") == true)
            assertEquals("/tmdb_bg.jpg", show.backdropUrl) // missing locally -> backfilled from TMDB

            val people = db.titles().listPeople("tmdb:tv:5501")
            assertTrue("NFO director must be preserved: $people", people.any { it.name == "本地导演" && it.job == "Director" })
            assertTrue("NFO actor must be preserved: $people", people.any { it.name == "本地主演" && it.role == "汪淼" })
            assertFalse("TMDB people must not overwrite NFO people", people.any { it.name == "TMDB导演" })

            val season1 = db.titles().listSeasons("tmdb:tv:5501").single { it.season == 1 }
            assertTrue(
                "Local season01-poster.jpg sidecar must win over TMDB season poster: ${season1.posterUrl}",
                season1.posterUrl?.startsWith("sidecar://") == true &&
                    season1.posterUrl.contains("season01-poster.jpg"),
            )

            val eps = db.titles().listEpisodes("tmdb:tv:5501").associateBy { it.episode }
            val ep1 = eps[1]!!
            assertEquals("本地第1集标题", ep1.name)
            assertEquals("本地第1集简介", ep1.overview)
            assertTrue(
                "Local ep1 thumb sidecar must win over TMDB still: ${ep1.stillUrl}",
                ep1.stillUrl?.startsWith("sidecar://") == true &&
                    ep1.stillUrl.contains("thumb.jpg"),
            )
            // E02 had no NFO or sidecar -> TMDB fills everything cleanly
            val ep2 = eps[2]!!
            assertEquals("TMDB第2集", ep2.name)
            assertEquals("TMDB第2集简介", ep2.overview)
            assertEquals("/tmdb_e2.jpg", ep2.stillUrl)
        } finally {
            scanner.close()
        }
    }

    @Test
    fun pendingBackfill_checksPlaybackGateBeforeEachTmdbRequest() = runBlocking {
        val playbackActive = MutableStateFlow(false)
        val searchDone = CountDownLatch(1)
        val detailRequested = AtomicBoolean(false)
        val online = AtomicBoolean(false)

        primaryServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!online.get()) return MockResponse().setResponseCode(503)
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    "/3/configuration" -> validConfigResponse()
                    "/3/search/movie" -> {
                        // Flip playback active right as search returns so the detail request for the
                        // SAME row must pause on the playback gate before hitting the network!
                        playbackActive.value = true
                        searchDone.countDown()
                        MockResponse().setResponseCode(200).setBody(
                            """{"results":[{"id":4001,"title":"让子弹飞","release_date":"2010-12-16"}]}""",
                        )
                    }
                    "/3/movie/4001" -> {
                        detailRequested.set(true)
                        MockResponse().setResponseCode(200).setBody(
                            """{"id":4001,"title":"让子弹飞","release_date":"2010-12-16","overview":"民国年间","poster_path":"/b.jpg"}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val clockMs = AtomicLong(1_700_000_000_000L)
        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            clock = { clockMs.get() },
            sleeper = { ms -> clockMs.addAndGet(ms) },
        )
        val scanner = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(true),
            ioDispatcher = Dispatchers.IO,
            computeDispatcher = Dispatchers.Default,
            playbackActiveFlow = playbackActive,
            maxPlaybackPauseMs = 30_000L,
            clock = { clockMs.get() },
            tmdbProvider = TmdbProvider(client),
        )
        try {
            val driver = FakeDriver(
                sourceId = "webdav",
                listings = mapOf(
                    "/" to FolderListing(
                        folderPath = "/",
                        subfolders = emptyList(),
                        videos = listOf(DiscoveredVideo("m1", "让子弹飞.2010.1080p.mkv", 500, 1000)),
                        sidecars = emptyList(),
                    ),
                ),
                sidecarBodies = emptyMap(),
            )
            assertTrue(scanner.scanSourceAndAwait(driver).completed)

            online.set(true)
            assertTrue(client.retryNow() is TmdbStatus.Ok)

            val backfillDeferred = async(Dispatchers.IO) {
                scanner.processPendingWithTmdbAndAwait()
            }
            assertTrue("Expected search request to run", searchDone.await(5, TimeUnit.SECONDS))

            // While playback is active, the follow-up /3/movie/4001 call for the SAME row must stay gated
            delay(200)
            assertFalse("Detail request must NOT run while playback is active", detailRequested.get())

            // Stop playback -> gate opens -> detail request completes and row commits
            playbackActive.value = false
            assertEquals(1, backfillDeferred.await())
            assertTrue("Detail request must run once playback stops", detailRequested.get())
            assertEquals("tmdb:movie:4001", db.libraryFiles().get("webdav", "m1")?.titleKey)
        } finally {
            playbackActive.value = false
            scanner.close()
        }
    }

    @Test
    fun officialTmdbLogoDrawable_loadsCleanlyWithHorizontalAspect() {
        val drawable = ContextCompat.getDrawable(app, R.drawable.ic_tmdb_logo_short)
        assertNotNull("Official TMDB VectorDrawable must inflate cleanly", drawable)
        assertTrue(drawable!!.intrinsicWidth > 0)
        assertTrue(drawable.intrinsicHeight > 0)
        assertTrue(
            "Official blue_short logo must be wider than tall (${drawable.intrinsicWidth}x${drawable.intrinsicHeight})",
            drawable.intrinsicWidth > drawable.intrinsicHeight,
        )
        assertEquals(
            "This product uses the TMDB API but is not endorsed or certified by TMDB.",
            app.getString(R.string.settings_about_tmdb_sheet_notice_en),
        )
    }

    @Test
    fun artworks_tmdbImageDownload_enforces10MbCapAndDiscardsOversized() = runBlocking {
        val overCapBytes = ByteArray(10 * 1024 * 1024 + 1024) { 0x5A.toByte() }
        val okBytes = ByteArray(1024) { 0x42.toByte() }

        primaryServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    "/t/p/w342/huge_fixed.jpg" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(overCapBytes))
                    "/t/p/w342/huge_chunked.jpg" -> MockResponse()
                        .setResponseCode(200)
                        .setChunkedBody(Buffer().write(overCapBytes), 65536)
                    "/t/p/w342/ok.jpg" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(okBytes))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val cfg = newConfig(FAKE_V3_KEY).apply {
            setCustomImageBaseUrl(primaryBase())
        }
        val client = TmdbClient(
            config = cfg,
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            sleeper = {},
        )
        val cacheDir = MetaArtCache.cacheDir(app)
        cacheDir.deleteRecursively()

        assertFalse(
            "Oversized fixed-length TMDB image must be discarded",
            Artworks.prefetchMetaPoster(app, "/huge_fixed.jpg", client, testHttp),
        )
        assertNull(MetaArtCache.getFileIfPresent(cacheDir, MetaArtCache.cacheKey("/huge_fixed.jpg", MetaArtKind.POSTER)!!))

        assertFalse(
            "Oversized chunked TMDB image must be discarded",
            Artworks.prefetchMetaPoster(app, "/huge_chunked.jpg", client, testHttp),
        )
        assertNull(MetaArtCache.getFileIfPresent(cacheDir, MetaArtCache.cacheKey("/huge_chunked.jpg", MetaArtKind.POSTER)!!))

        assertTrue(
            "Normal TMDB poster under 10 MB must succeed",
            Artworks.prefetchMetaPoster(app, "/ok.jpg", client, testHttp),
        )
        val saved = MetaArtCache.getFileIfPresent(cacheDir, MetaArtCache.cacheKey("/ok.jpg", MetaArtKind.POSTER)!!)
        assertNotNull(saved)
        assertEquals(okBytes.size.toLong(), saved!!.length())
    }

    @Test
    fun imageBaseProbe_accepts2xxAnd304Only_rejects4xxAnd3xxRedirect() = runBlocking {
        val noRedirectHttp = TmdbClient.defaultHttpClient().newBuilder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build()
        val cfg = newConfig(FAKE_V3_KEY)
        val client = TmdbClient(
            config = cfg,
            httpClient = noRedirectHttp,
            officialApiBases = listOf(fallbackBase()),
            ioDispatcher = Dispatchers.IO,
            sleeper = {},
            allowLoopbackCustomUrlsForTest = true,
        )

        for (badCode in listOf(404, 403, 401, 301, 302, 500)) {
            val resp = MockResponse().setResponseCode(badCode)
            if (badCode in 300..399) {
                resp.setHeader("Location", "${fallbackBase()}/elsewhere")
            }
            primaryServer.enqueue(resp)
            val res = client.validateAndSaveCustomImageBase(primaryBase())
            assertEquals(
                "HTTP $badCode on image base probe must be rejected",
                TmdbSaveBaseResult.Rejected(TmdbSaveBaseResult.RejectReason.UNREACHABLE),
                res,
            )
            assertNull("HTTP $badCode must not persist custom image base", cfg.getCustomImageBaseUrl())
        }

        primaryServer.enqueue(MockResponse().setResponseCode(200))
        assertEquals(TmdbSaveBaseResult.Saved, client.validateAndSaveCustomImageBase(primaryBase()))
        assertEquals(primaryBase(), cfg.getCustomImageBaseUrl())

        cfg.setCustomImageBaseUrl(null)
        primaryServer.enqueue(MockResponse().setResponseCode(304))
        assertEquals(TmdbSaveBaseResult.Saved, client.validateAndSaveCustomImageBase(primaryBase()))
        assertEquals(primaryBase(), cfg.getCustomImageBaseUrl())
    }

    @Test
    fun detailFallback_missingPosterOnly_doesNotRequestEnUs() = runBlocking {
        val requestedLangs = CopyOnWriteArrayList<String>()
        primaryServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                val lang = request.requestUrl?.queryParameter("language").orEmpty()
                return when {
                    path == "/3/configuration" -> validConfigResponse()
                    path == "/3/movie/808" -> {
                        requestedLangs += lang
                        MockResponse().setResponseCode(200).setBody(
                            """{
                              "id": 808,
                              "title": "完整中文片名",
                              "original_title": "Complete Title",
                              "release_date": "2024-05-01",
                              "overview": "已有完整的中文简介，只是没有海报和背景图。",
                              "vote_average": 7.5,
                              "vote_count": 42,
                              "poster_path": null,
                              "backdrop_path": null
                            }""",
                        )
                    }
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

        val detail = (provider.getMovieDetail("808") as TmdbLookupOutcome.Found).value
        assertEquals("完整中文片名", detail.title)
        assertNull(detail.posterPath)
        assertNull(detail.backdropPath)
        assertEquals(
            "Missing poster/backdrop alone must NOT trigger an en-US fallback request",
            listOf("zh-CN"),
            requestedLangs.toList(),
        )
    }

    @Test
    fun userApiKeyTail4_shortKeyLengthLe8_returnsNull_longKeyReturnsLast4() {
        val cfg = newConfig(builtInKey = "")
        cfg.setUserApiKey("1234")
        assertTrue(cfg.hasUserApiKey())
        assertNull("Length 4 key must not expose tail4", cfg.userApiKeyTail4())

        cfg.setUserApiKey("12345678")
        assertTrue(cfg.hasUserApiKey())
        assertNull("Length 8 key must not expose tail4", cfg.userApiKeyTail4())

        cfg.setUserApiKey("123456789")
        assertTrue(cfg.hasUserApiKey())
        assertEquals("6789", cfg.userApiKeyTail4())
    }

    @Test
    fun processPendingWithTmdb_cancelledDuringDispatch_stopsLaunchingRemainingSources() = runBlocking {
        // Seed PENDING files across 6 distinct sources; TMDB rate limiter caps concurrent requests to 2,
        // so blocking the first search and cancelling must leave the remaining sources unlaunched & PENDING.
        val fileDao = db.libraryFiles()
        val totalSources = 6
        for (idx in 1..totalSources) {
            fileDao.upsert(
                LibraryFileEntity(
                    sourceId = "src-$idx",
                    itemId = "/Movies/Film_$idx.mkv",
                    folderPath = "/Movies",
                    fileName = "Film_$idx (2022).mkv",
                    sizeBytes = 1_000_000_000L,
                    modifiedAt = 1_000L,
                    parsedTitle = "Film $idx",
                    parsedYear = 2022,
                    guessKind = GuessKind.MOVIE.name,
                    matchState = MatchState.PENDING.name,
                    matchSource = MatchSource.NONE.name,
                    confidence = 0f,
                    locked = false,
                    firstSeenAt = 1_000L,
                    lastSeenAt = 1_000L,
                ),
            )
        }

        val hitLatch = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val cancelledFlag = AtomicBoolean(false)
        val searchQueries = CopyOnWriteArrayList<String>()
        val postCancelSearchCount = AtomicInteger(0)
        primaryServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: return MockResponse().setResponseCode(404)
                if (path.startsWith("/3/configuration")) return validConfigResponse()
                if (cancelledFlag.get()) {
                    postCancelSearchCount.incrementAndGet()
                }
                searchQueries.add(path)
                hitLatch.countDown()
                allowFinish.await(3, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200).setBody("""{"results":[]}""")
            }
        }

        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
        )
        val scanner = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(),
            ioDispatcher = Dispatchers.IO.limitedParallelism(2),
            computeDispatcher = Dispatchers.Default,
            tmdbProvider = TmdbProvider(client),
        )
        try {
            val coordinator = scanner.processPendingWithTmdb()
            assertNotNull(coordinator)
            assertTrue("Expected initial TMDB search request", hitLatch.await(3, TimeUnit.SECONDS))
            cancelledFlag.set(true)
            scanner.cancelAll()
            allowFinish.countDown()
            coordinator!!.join()
            delay(120)
            assertTrue("Coordinator should finish promptly after cancelAll()", !coordinator.isActive)
            assertEquals(
                "Only the first source should have been launched before cancelAll(); queries=$searchQueries",
                1,
                searchQueries.size,
            )
            assertEquals("No new search requests should start after cancelAll()", 0, postCancelSearchCount.get())
            val remainingPending = fileDao.listDistinctPendingSources()
            assertTrue(
                "All remaining unlaunched sources must stay PENDING in Room (remaining=$remainingPending)",
                remainingPending.size >= totalSources - 1,
            )
        } finally {
            allowFinish.countDown()
            scanner.cancelAll()
        }
    }

    @Test
    fun processPendingWithTmdb_exceptionInFirstSource_isCaughtAndContinuesToNextSource() = runBlocking {
        val fileDao = db.libraryFiles()
        fileDao.upsert(
            LibraryFileEntity(
                sourceId = "src-1-fault",
                itemId = "/Movies/FaultFilm.mkv",
                folderPath = "/Movies",
                fileName = "FaultFilm (2022).mkv",
                sizeBytes = 1_000_000_000L,
                modifiedAt = 1_000L,
                parsedTitle = "FaultFilm",
                parsedYear = 2022,
                guessKind = GuessKind.MOVIE.name,
                matchState = MatchState.PENDING.name,
                matchSource = MatchSource.NONE.name,
                confidence = 0f,
                locked = false,
                firstSeenAt = 1_000L,
                lastSeenAt = 1_000L,
            ),
        )
        fileDao.upsert(
            LibraryFileEntity(
                sourceId = "src-2-ok",
                itemId = "/Movies/GoodFilm.mkv",
                folderPath = "/Movies",
                fileName = "GoodFilm (2022).mkv",
                sizeBytes = 1_000_000_000L,
                modifiedAt = 1_000L,
                parsedTitle = "GoodFilm",
                parsedYear = 2022,
                guessKind = GuessKind.MOVIE.name,
                matchState = MatchState.PENDING.name,
                matchSource = MatchSource.NONE.name,
                confidence = 0f,
                locked = false,
                firstSeenAt = 1_000L,
                lastSeenAt = 1_000L,
            ),
        )

        primaryServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: return MockResponse().setResponseCode(404)
                return when {
                    path.startsWith("/3/configuration") -> validConfigResponse()
                    path.startsWith("/3/search/movie") && path.contains("FaultFilm") ->
                        MockResponse().setResponseCode(500).setBody("boom")
                    path.startsWith("/3/search/movie") && path.contains("GoodFilm") ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"results":[{"id":777,"title":"GoodFilm","release_date":"2022-01-01"}]}""",
                        )
                    path.startsWith("/3/movie/777") ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"id":777,"title":"GoodFilm","release_date":"2022-01-01","overview":"Recovered"}""",
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val failedOnce = AtomicBoolean(false)
        val client = TmdbClient(
            config = newConfig(FAKE_V3_KEY),
            httpClient = testHttp,
            officialApiBases = listOf(primaryBase()),
            ioDispatcher = Dispatchers.IO,
            sleeper = {
                // Simulate an unexpected non-cancellation runtime/SQLite exception inside source 1's backfill job
                if (failedOnce.compareAndSet(false, true)) {
                    throw IllegalStateException("simulated storage fault in src-1")
                }
            },
        )
        val scanner = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(),
            ioDispatcher = Dispatchers.IO,
            computeDispatcher = Dispatchers.Default,
            tmdbProvider = TmdbProvider(client),
        )
        try {
            val coordinator = scanner.processPendingWithTmdb()
            assertNotNull(coordinator)
            coordinator!!.join()
            // Coordinator must NOT crash and MUST continue processing src-2-ok
            val okRow = fileDao.get("src-2-ok", "/Movies/GoodFilm.mkv")
            assertEquals(MatchState.MATCHED.name, okRow?.matchState)
            assertEquals("tmdb:movie:777", okRow?.titleKey)
        } finally {
            scanner.close()
        }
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
