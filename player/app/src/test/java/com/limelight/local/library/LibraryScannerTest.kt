package com.limelight.local.library

import android.app.Application
import androidx.room.Room
import com.limelight.local.WebDav
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.SourceKind
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WatchProgress
import com.limelight.local.media.WebDavSource
import com.limelight.local.plugin.SoftwareAesSecretBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import java.io.File
import java.net.Proxy
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryScannerTest {

    private lateinit var app: Application
    private lateinit var db: WallDatabase
    private lateinit var server: MockWebServer
    private lateinit var testHttp: OkHttpClient
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        LibraryScanner.clearPlaybackHoldsForTest()
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        server = MockWebServer()
        server.start()
        testHttp = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
        tempDir = Files.createTempDirectory("d3-libscan-test").toFile()
    }

    @After
    fun tearDown() {
        LibraryScanner.clearPlaybackHoldsForTest()
        runCatching { server.shutdown() }
        runCatching { db.close() }
        tempDir.deleteRecursively()
    }

    private data class DavNode(
        val name: String,
        val isDir: Boolean,
        val size: Long = 0L,
        val lastModified: String = "Mon, 20 Jan 2025 12:00:00 GMT",
        val etag: String = "\"etag-1\"",
        val body: ByteArray? = null,
    )

    private fun davXml(folderHref: String, children: List<DavNode>): String {
        val base = if (folderHref.endsWith("/")) folderHref else "$folderHref/"
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">""")
        sb.append("<D:response><D:href>").append(base).append("</D:href>")
        sb.append("<D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop>")
        sb.append("<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
        for (c in children) {
            val encName = encodePathSegment(c.name)
            val href = if (c.isDir) "$base$encName/" else "$base$encName"
            sb.append("<D:response><D:href>").append(href).append("</D:href><D:propstat><D:prop>")
            sb.append("<D:displayname>").append(escapeXml(c.name)).append("</D:displayname>")
            if (c.isDir) {
                sb.append("<D:resourcetype><D:collection/></D:resourcetype>")
            } else {
                sb.append("<D:resourcetype/>")
                sb.append("<D:getcontentlength>").append(c.size).append("</D:getcontentlength>")
                sb.append("<D:getlastmodified>").append(c.lastModified).append("</D:getlastmodified>")
                sb.append("<D:getetag>").append(escapeXml(c.etag)).append("</D:getetag>")
            }
            sb.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
        }
        sb.append("</D:multistatus>")
        return sb.toString()
    }

    private fun encodePathSegment(name: String): String =
        URLEncoder.encode(name, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private fun escapeXml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun mockServer(): WebDav.Server =
        WebDav.Server(server.url("").toString().trimEnd('/'), "user", "pass", "NAS")

    private fun testDriver(
        davServer: WebDav.Server = mockServer(),
        folderTimeoutMs: Long = WebDavLibraryDriver.DEFAULT_FOLDER_TIMEOUT_MS,
        fileTimeoutMs: Long = WebDavLibraryDriver.DEFAULT_FILE_TIMEOUT_MS,
    ): WebDavLibraryDriver = WebDavLibraryDriver(
        server = davServer,
        session = WebDav.LibrarySession(testHttp, folderTimeoutMs, fileTimeoutMs),
    )

    private fun createScanner(
        prefs: LibraryScanPrefs = InMemoryLibraryScanPrefs(),
        thermalFlow: MutableStateFlow<Boolean> = MutableStateFlow(false),
        clock: () -> Long = { System.currentTimeMillis() },
        folderTimeoutMs: Long = 15_000L,
        maxVideosPerSource: Int = LibraryScanner.MAX_VIDEOS_PER_SOURCE,
        maxPlaybackPauseMs: Long = LibraryScanner.DEFAULT_MAX_PLAYBACK_PAUSE_MS,
        suspiciousEmptyFolderThreshold: Int = LibraryScanner.SUSPICIOUS_EMPTY_FOLDER_THRESHOLD,
    ): LibraryScanner = LibraryScanner(
        database = db,
        prefs = prefs,
        ioDispatcher = Dispatchers.IO.limitedParallelism(2),
        computeDispatcher = Dispatchers.Default.limitedParallelism(1),
        thermalPausedFlow = thermalFlow,
        clock = clock,
        folderTimeoutMs = folderTimeoutMs,
        maxVideosPerSource = maxVideosPerSource,
        maxPlaybackPauseMs = maxPlaybackPauseMs,
        suspiciousEmptyFolderThreshold = suspiciousEmptyFolderThreshold,
    )

    @Test
    fun webDavMultiLevelSeasonFoldersSidecarNfoImagesAndBrowseListIsolation() = runBlocking {
        val movieNfo = """
            <movie>
              <title>雾港</title>
              <originaltitle>Fog Harbor</originaltitle>
              <year>2025</year>
              <plot>港口大雾中的往事。</plot>
              <rating>8.3</rating>
              <uniqueid type="tmdb">842675</uniqueid>
              <genre>悬疑</genre>
              <director>陈导</director>
              <actor><name>林一</name><role>船长</role><order>0</order></actor>
            </movie>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val tvShowNfo = """
            <tvshow>
              <title>潮汐表</title>
              <year>2024</year>
              <plot>海岛群像剧。</plot>
              <uniqueid type="tmdb">200100</uniqueid>
              <director>张导</director>
              <actor><name>周二</name><role>灯塔守望者</role><order>0</order></actor>
            </tvshow>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val ep1Nfo = """
            <episodedetails>
              <title>起风</title>
              <season>1</season>
              <episode>1</episode>
              <plot>第一集简介</plot>
              <aired>2024-05-01</aired>
              <runtime>46</runtime>
            </episodedetails>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val tree = mapOf(
            "/" to listOf(
                DavNode("Movies", true),
                DavNode("Series", true),
                DavNode("Clips", true),
                DavNode("Misc", true),
                DavNode("Extras", true),
            ),
            "/Extras/" to listOf(
                DavNode("Behind.mkv", false, size = 100L),
            ),
            "/Movies/" to listOf(
                DavNode("雾港 (2025)", true),
                DavNode("FlatDir", true),
                DavNode("sample.mkv", false, size = 100L),
            ),
            "/Movies/雾港 (2025)/" to listOf(
                DavNode("雾港.2025.2160p.mkv", false, size = 8_000_000_000L, lastModified = "Mon, 20 Jan 2025 12:00:00 GMT", etag = "\"m1\""),
                DavNode("movie.nfo", false, size = movieNfo.size.toLong(), etag = "\"n1\"", body = movieNfo),
                DavNode("poster.jpg", false, size = 12_000L, etag = "\"p1\""),
                DavNode("fanart.jpg", false, size = 40_000L, etag = "\"f1\""),
            ),
            "/Movies/FlatDir/" to listOf(
                DavNode("FilmA.2020.1080p.mkv", false, size = 1_000_000L, etag = "\"fa\""),
                DavNode("FilmB.2021.1080p.mkv", false, size = 2_000_000L, etag = "\"fb\""),
                DavNode("movie.nfo", false, size = movieNfo.size.toLong(), etag = "\"shared-nfo\"", body = movieNfo),
            ),
            "/Series/" to listOf(
                DavNode("潮汐表", true),
            ),
            "/Series/潮汐表/" to listOf(
                DavNode("Season 1", true),
                DavNode("Specials", true),
                DavNode("tvshow.nfo", false, size = tvShowNfo.size.toLong(), etag = "\"tv1\"", body = tvShowNfo),
                DavNode("poster.jpg", false, size = 10_000L, etag = "\"tvp\""),
                DavNode("fanart.jpg", false, size = 30_000L, etag = "\"tvf\""),
                DavNode("season01-poster.jpg", false, size = 9_000L, etag = "\"s1p\""),
                DavNode("season-specials-poster.png", false, size = 8_000L, etag = "\"s0p\""),
            ),
            "/Series/潮汐表/Season 1/" to listOf(
                DavNode("01.mkv", false, size = 500_000_000L, etag = "\"e1\""),
                DavNode("01.nfo", false, size = ep1Nfo.size.toLong(), etag = "\"e1n\"", body = ep1Nfo),
                DavNode("01-thumb.jpg", false, size = 5_000L, etag = "\"e1t\""),
                DavNode("02.mkv", false, size = 520_000_000L, etag = "\"e2\""),
            ),
            "/Series/潮汐表/Specials/" to listOf(
                DavNode("01.mkv", false, size = 300_000_000L, etag = "\"s0e1\""),
            ),
            "/Clips/" to listOf(
                DavNode("VID_20250812_1930.mp4", false, size = 50_000_000L, etag = "\"v1\""),
            ),
            "/Misc/" to listOf(
                DavNode("让子弹飞.mkv", false, size = 1_500_000_000L, etag = "\"u1\""),
                DavNode("CD2.avi", false, size = 700_000_000L, etag = "\"u2\""),
            ),
        )

        val nfoGets = ConcurrentHashMap<String, AtomicInteger>()
        val rangeHeaders = ConcurrentHashMap<String, String?>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val decodedPath = WebDav.decode(request.path.orEmpty())
                if (request.method == "PROPFIND") {
                    val key = if (decodedPath.endsWith("/")) decodedPath else "$decodedPath/"
                    val children = tree[key] ?: return MockResponse().setResponseCode(404)
                    return MockResponse().setResponseCode(207).setBody(davXml(request.path.orEmpty(), children))
                }
                if (request.method == "GET") {
                    nfoGets.computeIfAbsent(decodedPath) { AtomicInteger(0) }.incrementAndGet()
                    rangeHeaders[decodedPath] = request.getHeader("Range")
                    val parent = decodedPath.substringBeforeLast('/') + "/"
                    val name = decodedPath.substringAfterLast('/')
                    val node = tree[parent]?.firstOrNull { it.name == name }
                    val body = node?.body ?: return MockResponse().setResponseCode(404)
                    return MockResponse().setResponseCode(206).setBody(String(body, StandardCharsets.UTF_8))
                }
                return MockResponse().setResponseCode(405)
            }
        }

        val davServer = mockServer()

        // 1. Existing WebDav.list() for UI browsing MUST NOT leak .nfo or .jpg files!
        val movieDirHref = "/Movies/${encodePathSegment("雾港 (2025)")}/"
        val browseItems = WebDav.list(davServer, movieDirHref)
        assertEquals(listOf("雾港.2025.2160p.mkv"), browseItems.map { it.name })
        assertTrue(browseItems[0].modifiedAt > 0L)
        assertEquals("\"m1\"", browseItems[0].etag)

        // 2. Run LibraryScanner with fixed clock = 2026-01-01
        val nowMs = 1_767_225_600_000L
        val scanner = createScanner(clock = { nowMs })
        val driver = testDriver(davServer)
        val result = scanner.scanSourceAndAwait(driver)

        assertTrue(result.completed)
        assertEquals(0, result.failedFolders)
        assertEquals(9, result.discoveredVideos)
        assertEquals(9, result.processedVideos)

        // Verify Range: bytes=0-1048575 header on every .nfo GET
        assertEquals("bytes=0-1048575", rangeHeaders["/Movies/雾港 (2025)/movie.nfo"])
        assertEquals("bytes=0-1048575", rangeHeaders["/Series/潮汐表/tvshow.nfo"])
        assertEquals("bytes=0-1048575", rangeHeaders["/Series/潮汐表/Season 1/01.nfo"])
        // tvshow.nfo fetched ONCE across 3 episodes (Season 1 + Specials)!
        assertEquals(1, nfoGets["/Series/潮汐表/tvshow.nfo"]?.get())
        // FlatDir has 2 videos -> shared movie.nfo MUST NOT be fetched!
        assertNull(nfoGets["/Movies/FlatDir/movie.nfo"])
        // Extras folder was never listed/indexed
        assertTrue(db.libraryFiles().listByFolder(WebDavSource.ID, "/Extras").isEmpty())

        // Verify movie matched via .nfo
        val movieKey = TitleKeys.tmdbMovie("842675")
        val movieTitle = db.titles().get(movieKey)!!
        assertEquals("雾港", movieTitle.title)
        assertEquals("Fog Harbor", movieTitle.originalTitle)
        assertEquals(2025, movieTitle.year)
        assertEquals("NFO", movieTitle.provider)
        assertTrue(SidecarArtLocator.isSidecarUrl(movieTitle.posterUrl))
        assertTrue(SidecarArtLocator.isSidecarUrl(movieTitle.backdropUrl))
        // Initial scan used file's modifiedAt (2025-01-20), NOT nowMs (2026-01-01)!
        assertEquals(WebDav.parseHttpDate("Mon, 20 Jan 2025 12:00:00 GMT"), movieTitle.addedAt)

        val moviePeople = db.titles().listPeople(movieKey)
        assertEquals(2, moviePeople.size)
        assertEquals("Director", moviePeople[0].job)
        assertEquals("陈导", moviePeople[0].name)
        assertEquals("林一", moviePeople[1].name)
        assertEquals("船长", moviePeople[1].role)

        // Verify series matched via tvshow.nfo + season posters + episode .nfo & thumb
        val tvKey = TitleKeys.tmdbTv("200100")
        val tvTitle = db.titles().get(tvKey)!!
        assertEquals("潮汐表", tvTitle.title)
        assertEquals("NFO", tvTitle.provider)
        assertEquals(3, db.libraryFiles().listActiveByTitleKey(tvKey).size)
        val seasons = db.titles().listSeasons(tvKey).associateBy { it.season }
        assertTrue(SidecarArtLocator.isSidecarUrl(seasons[0]?.posterUrl))
        assertTrue(SidecarArtLocator.isSidecarUrl(seasons[1]?.posterUrl))
        val eps = db.titles().listEpisodes(tvKey)
        assertEquals(1, eps.size)
        assertEquals("起风", eps[0].name)
        assertEquals("第一集简介", eps[0].overview)
        assertTrue(SidecarArtLocator.isSidecarUrl(eps[0].stillUrl))

        // Verify FlatDir movies stayed PENDING with file: keys
        val flatFiles = db.libraryFiles().listByFolder(WebDavSource.ID, "/Movies/FlatDir")
        assertEquals(2, flatFiles.size)
        assertTrue(flatFiles.all { it.matchState == MatchState.PENDING.name && it.titleKey!!.startsWith("file:") })

        // Verify OTHER, UNKNOWN title-like (PENDING), and UNKNOWN non-title-like (UNMATCHED)
        val clip = db.libraryFiles().listByFolder(WebDavSource.ID, "/Clips").single()
        assertEquals(MatchState.OTHER.name, clip.matchState)
        assertNull(clip.titleKey)

        val miscByName = db.libraryFiles().listByFolder(WebDavSource.ID, "/Misc").associateBy { it.fileName }
        assertEquals(MatchState.PENDING.name, miscByName["让子弹飞.mkv"]!!.matchState)
        assertNull(miscByName["让子弹飞.mkv"]!!.titleKey)
        assertEquals(MatchState.UNMATCHED.name, miscByName["CD2.avi"]!!.matchState)
        assertNull(miscByName["CD2.avi"]!!.titleKey)
    }

    @Test
    fun incrementalScanProcessesOnlyChangedFilesAndFullRescanPreservesLockedMapping() = runBlocking {
        val nfo = "<movie><title>测试片</title><uniqueid type=\"tmdb\">1001</uniqueid></movie>".toByteArray()
        val etagA = java.util.concurrent.atomic.AtomicReference("\"etag-a1\"")
        val includeNewFile = AtomicBoolean(false)
        val nfoGetCount = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = WebDav.decode(request.path.orEmpty())
                if (request.method == "PROPFIND") {
                    return when (p) {
                        "/" -> MockResponse().setResponseCode(207).setBody(
                            davXml("/", listOf(DavNode("A", true), DavNode("B", true))),
                        )
                        "/A/" -> MockResponse().setResponseCode(207).setBody(
                            davXml(
                                "/A/",
                                buildList {
                                    add(DavNode("FilmA.2023.1080p.mkv", false, size = 1_000L, etag = etagA.get()))
                                    add(DavNode("FilmA.2023.1080p.nfo", false, size = nfo.size.toLong(), etag = "\"n-a\"", body = nfo))
                                    if (includeNewFile.get()) {
                                        add(DavNode("FilmNew.2024.1080p.mkv", false, size = 2_000L, etag = "\"etag-new\""))
                                    }
                                },
                            ),
                        )
                        "/B/" -> MockResponse().setResponseCode(207).setBody(
                            davXml(
                                "/B/",
                                listOf(
                                    DavNode("FilmB.2023.1080p.mkv", false, size = 3_000L, etag = "\"etag-b1\""),
                                    DavNode("FilmB.2023.1080p.nfo", false, size = nfo.size.toLong(), etag = "\"n-b\"", body = nfo),
                                ),
                            ),
                        )
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                if (request.method == "GET") {
                    nfoGetCount.incrementAndGet()
                    return MockResponse().setResponseCode(200).setBody(String(nfo, StandardCharsets.UTF_8))
                }
                return MockResponse().setResponseCode(405)
            }
        }

        val clockMs = AtomicLong(1_770_000_000_000L)
        val scanner = createScanner(clock = { clockMs.get() })
        val driver = testDriver()

        // Scan 1: initial
        val r1 = scanner.scanSourceAndAwait(driver)
        assertEquals(2, r1.processedVideos)
        assertEquals(2, nfoGetCount.get())

        // Scan 2: nothing changed -> 0 processed, 0 .nfo GETs!
        clockMs.addAndGet(10_000L)
        val r2 = scanner.scanSourceAndAwait(driver)
        assertEquals(0, r2.processedVideos)
        assertEquals(2, r2.skippedUnchanged)
        assertEquals("Unchanged files must trigger ZERO .nfo GETs", 2, nfoGetCount.get())

        // Scan 3: ETag changed on FilmA + new FilmNew added -> ONLY 2 processed, FilmB untouched (1 .nfo GET)
        etagA.set("\"etag-a2\"")
        includeNewFile.set(true)
        clockMs.addAndGet(60_000L)
        val r3 = scanner.scanSourceAndAwait(driver)
        assertEquals(2, r3.processedVideos)
        assertEquals(1, r3.skippedUnchanged)
        assertEquals("Only changed FilmA fetches its .nfo", 3, nfoGetCount.get())
        // Newly added file after initial scan uses discovery time (clockMs), not old modifiedAt
        val newRow = db.libraryFiles().get(WebDavSource.ID, "/A/FilmNew.2024.1080p.mkv")!!
        assertEquals(clockMs.get(), newRow.firstSeenAt)

        // Lock FilmB to user-chosen titleKey and run fullRescan -> mapping MUST NOT change!
        val filmB = db.libraryFiles().get(WebDavSource.ID, "/B/FilmB.2023.1080p.mkv")!!
        db.libraryFiles().upsert(
            filmB.copy(
                titleKey = TitleKeys.tmdbMovie("999999"),
                matchSource = MatchSource.USER.name,
                matchState = MatchState.MATCHED.name,
                confidence = 1.0f,
                locked = true,
            ),
        )
        val r4 = scanner.scanSourceAndAwait(driver, fullRescan = true)
        assertTrue(r4.completed)
        val filmBAfter = db.libraryFiles().get(WebDavSource.ID, "/B/FilmB.2023.1080p.mkv")!!
        assertTrue(filmBAfter.locked)
        assertEquals("tmdb:movie:999999", filmBAfter.titleKey)
        assertEquals(MatchSource.USER.name, filmBAfter.matchSource)
    }

    @Test
    fun folder500TimeoutAndRootFailureNeverDeleteOrMarkExistingRowsMissing() = runBlocking {
        val failFlaky = AtomicBoolean(false)
        val stallSlow = AtomicBoolean(false)
        val failRoot = AtomicBoolean(false)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = WebDav.decode(request.path.orEmpty())
                if (p == "/" && failRoot.get()) return MockResponse().setResponseCode(500)
                if (p == "/Flaky/" && failFlaky.get()) return MockResponse().setResponseCode(500)
                if (p == "/Slow/" && stallSlow.get()) {
                    return MockResponse().setResponseCode(207)
                        .setHeadersDelay(2, TimeUnit.SECONDS)
                        .setBody(davXml("/Slow/", listOf(DavNode("SlowFilm.2023.mkv", false, size = 100L))))
                }
                return when (p) {
                    "/" -> MockResponse().setResponseCode(207).setBody(
                        davXml("/", listOf(DavNode("Good", true), DavNode("Flaky", true), DavNode("Slow", true))),
                    )
                    "/Good/" -> MockResponse().setResponseCode(207).setBody(
                        davXml("/Good/", listOf(DavNode("GoodFilm.2023.mkv", false, size = 100L))),
                    )
                    "/Flaky/" -> MockResponse().setResponseCode(207).setBody(
                        davXml("/Flaky/", listOf(DavNode("FlakyFilm.2023.mkv", false, size = 100L))),
                    )
                    "/Slow/" -> MockResponse().setResponseCode(207).setBody(
                        davXml("/Slow/", listOf(DavNode("SlowFilm.2023.mkv", false, size = 100L))),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val scanner = createScanner(folderTimeoutMs = 350L)
        val driver = testDriver(folderTimeoutMs = 350L)

        // Scan 1: all 3 folders succeed
        val r1 = scanner.scanSourceAndAwait(driver)
        assertTrue(r1.completed)
        assertEquals(3, db.libraryFiles().listBySource(WebDavSource.ID).size)

        // Scan 2: /Flaky/ 500 + /Slow/ timeout -> both skipped, ZERO rows marked missing!
        failFlaky.set(true)
        stallSlow.set(true)
        val r2 = scanner.scanSourceAndAwait(driver)
        assertTrue(r2.completed)
        assertEquals(2, r2.failedFolders)
        assertEquals(0, r2.markedMissing)
        val afterPartialFail = db.libraryFiles().listBySource(WebDavSource.ID)
        assertEquals(3, afterPartialFail.size)
        assertTrue("Failed/timed-out folder rows must keep missingSince=null", afterPartialFail.all { it.missingSince == null })

        // Scan 3: Root 500 -> returns completed=false, ALL existing rows stay intact!
        failRoot.set(true)
        val r3 = scanner.scanSourceAndAwait(driver)
        assertFalse(r3.completed)
        assertEquals(3, db.libraryFiles().listBySource(WebDavSource.ID).size)
        assertTrue(db.libraryFiles().listBySource(WebDavSource.ID).all { it.missingSince == null })
    }

    @Test
    fun fileDeletionFolderDeletionReturn90DayPurgeAndRemoveSourceFollowSpecRules() = runBlocking {
        val hasFileA = AtomicBoolean(true)
        val hasFolderB = AtomicBoolean(true)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = WebDav.decode(request.path.orEmpty())
                return when (p) {
                    "/" -> MockResponse().setResponseCode(207).setBody(
                        davXml(
                            "/",
                            buildList {
                                add(DavNode("A", true))
                                if (hasFolderB.get()) add(DavNode("B", true))
                            },
                        ),
                    )
                    "/A/" -> MockResponse().setResponseCode(207).setBody(
                        davXml(
                            "/A/",
                            buildList {
                                if (hasFileA.get()) add(DavNode("KeepOrReturn.2023.mkv", false, size = 100L, etag = "\"a1\""))
                                add(DavNode("AlwaysHere.2023.mkv", false, size = 200L, etag = "\"a2\""))
                            },
                        ),
                    )
                    "/B/" -> MockResponse().setResponseCode(207).setBody(
                        davXml("/B/", listOf(DavNode("DeletedFolderFilm.2022.mkv", false, size = 300L, etag = "\"b1\""))),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val clockMs = AtomicLong(1_770_000_000_000L)
        val scanner = createScanner(clock = { clockMs.get() })
        val driver = testDriver()

        // Scan 1: index all 3 files
        assertTrue(scanner.scanSourceAndAwait(driver).completed)
        val bKey = db.libraryFiles().get(WebDavSource.ID, "/B/DeletedFolderFilm.2022.mkv")!!.titleKey!!
        db.progress().upsert(WatchProgress(WebDavSource.ID, "/B/DeletedFolderFilm.2022.mkv", "DeletedFolderFilm", 120_000L, 6_000_000L, clockMs.get()))
        db.titlePrefs().upsert(TitlePrefsEntity(titleKey = bKey, favoriteAt = clockMs.get()))
        db.homeRows().upsert(HomeRowEntity(HomeRowIds.sourceShelf(WebDavSource.ID, "recent"), 6, true))

        // Scan 2: file in /A/ vanishes AND entire folder /B/ is deleted
        hasFileA.set(false)
        hasFolderB.set(false)
        clockMs.addAndGet(1_000L)
        val tMissing = clockMs.get()
        val r2 = scanner.scanSourceAndAwait(driver)
        assertEquals(2, r2.markedMissing)
        assertEquals(tMissing, db.libraryFiles().get(WebDavSource.ID, "/A/KeepOrReturn.2023.mkv")!!.missingSince)
        assertEquals(tMissing, db.libraryFiles().get(WebDavSource.ID, "/B/DeletedFolderFilm.2022.mkv")!!.missingSince)

        // Scan 3: file in /A/ returns -> missingSince cleared!
        hasFileA.set(true)
        clockMs.addAndGet(1_000L)
        scanner.scanSourceAndAwait(driver)
        assertNull(db.libraryFiles().get(WebDavSource.ID, "/A/KeepOrReturn.2023.mkv")!!.missingSince)

        // Scan 4: advance 91 days -> /B/ missing row & orphan title purged, watch_progress & title_prefs preserved!
        clockMs.addAndGet(91L * 24 * 60 * 60 * 1000)
        scanner.scanSourceAndAwait(driver)
        assertNull(db.libraryFiles().get(WebDavSource.ID, "/B/DeletedFolderFilm.2022.mkv"))
        assertNull(db.titles().get(bKey))
        assertNotNull("watch_progress must survive 90-day purge", db.progress().get(WebDavSource.ID, "/B/DeletedFolderFilm.2022.mkv"))
        assertNotNull("title_prefs must survive 90-day purge", db.titlePrefs().get(bKey))

        // removeSource deletes library_files, library_sources, and src:webdav:* home rows while keeping watch_progress & title_prefs
        scanner.removeSource(WebDavSource.ID)
        assertTrue(db.libraryFiles().listBySource(WebDavSource.ID).isEmpty())
        assertNull(db.librarySources().get(WebDavSource.ID))
        assertTrue(db.homeRows().listAll().none { it.rowId.startsWith("src:${WebDavSource.ID}:") })
        assertNotNull(db.progress().get(WebDavSource.ID, "/B/DeletedFolderFilm.2022.mkv"))
        assertNotNull(db.titlePrefs().get(bKey))
    }

    @Test
    fun siblingEpisodeCandidatePromotionLibrarySourcesAndLegacyTvdbNfoWorkTogether() = runBlocking {
        val hasMoreZhenHuan = AtomicBoolean(false)
        val failRoot = AtomicBoolean(false)
        val propfindCalls = AtomicInteger(0)

        val legacyTvShowNfo = """
            <tvshow>
              <title>Breaking Bad</title>
              <year>2008</year>
              <id>81189</id>
            </tvshow>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val epWithEpTmdbNfo = """
            <episodedetails>
              <title>Pilot</title>
              <season>1</season>
              <episode>1</episode>
              <uniqueid type="tmdb">555123</uniqueid>
            </episodedetails>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = WebDav.decode(request.path.orEmpty())
                if (request.method == "PROPFIND") {
                    propfindCalls.incrementAndGet()
                    if (p == "/" && failRoot.get()) {
                        return MockResponse().setResponseCode(500)
                    }
                    return when (p) {
                        "/" -> MockResponse().setResponseCode(207).setBody(
                            davXml(
                                "/",
                                listOf(
                                    DavNode("甄嬛传", true),
                                    DavNode("Sequel", true),
                                    DavNode("BreakingBad", true),
                                    DavNode("OversizeNfo", true),
                                ),
                            ),
                        )
                        "/甄嬛传/" -> MockResponse().setResponseCode(207).setBody(
                            davXml(
                                "/甄嬛传/",
                                buildList {
                                    add(DavNode("甄嬛传 01.mp4", false, size = 1000L, etag = "\"z1\""))
                                    if (hasMoreZhenHuan.get()) {
                                        add(DavNode("甄嬛传 02.mp4", false, size = 1000L, etag = "\"z2\""))
                                        add(DavNode("甄嬛传.03.mp4", false, size = 1000L, etag = "\"z3\""))
                                    }
                                },
                            ),
                        )
                        "/Sequel/" -> MockResponse().setResponseCode(207).setBody(
                            davXml(
                                "/Sequel/",
                                listOf(
                                    // Same candidate number `2` in two resolutions -> must NOT promote to EPISODE!
                                    DavNode("流浪地球 2.1080p.mkv", false, size = 2000L, etag = "\"s1\""),
                                    DavNode("流浪地球 2.2160p.mkv", false, size = 4000L, etag = "\"s2\""),
                                ),
                            ),
                        )
                        "/BreakingBad/" -> MockResponse().setResponseCode(207).setBody(
                            davXml(
                                "/BreakingBad/",
                                listOf(
                                    DavNode("tvshow.nfo", false, size = legacyTvShowNfo.size.toLong(), etag = "\"bb-nfo\"", body = legacyTvShowNfo),
                                    DavNode("S01E01.mkv", false, size = 3000L, etag = "\"bb-e1\""),
                                    DavNode("S01E01.nfo", false, size = epWithEpTmdbNfo.size.toLong(), etag = "\"bb-e1n\"", body = epWithEpTmdbNfo),
                                ),
                            ),
                        )
                        "/OversizeNfo/" -> MockResponse().setResponseCode(207).setBody(
                            davXml(
                                "/OversizeNfo/",
                                listOf(
                                    DavNode("Big.2024.1080p.mkv", false, size = 1000L, etag = "\"big1\""),
                                    DavNode("movie.nfo", false, size = 5_000_000L, etag = "\"bignfo\""),
                                ),
                            ),
                        )
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                if (request.method == "GET") {
                    return when (p) {
                        "/BreakingBad/tvshow.nfo" -> MockResponse().setResponseCode(206)
                            .setBody(String(legacyTvShowNfo, StandardCharsets.UTF_8))
                        "/BreakingBad/S01E01.nfo" -> MockResponse().setResponseCode(206)
                            .setBody(String(epWithEpTmdbNfo, StandardCharsets.UTF_8))
                        "/OversizeNfo/movie.nfo" -> MockResponse().setResponseCode(206)
                            .addHeader("Content-Range", "bytes 0-1048575/5000000")
                            .setBody("<movie><title>ShouldBeSkipped</title></movie>")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                return MockResponse().setResponseCode(405)
            }
        }

        val clockMs = AtomicLong(1_770_000_000_000L)
        val scanner = createScanner(clock = { clockMs.get() })
        val driver = testDriver()

        // Scan 1: lone `甄嬛传 01.mp4` stays UNKNOWN / PENDING (NOT EPISODE!)
        val r1 = scanner.scanSourceAndAwait(driver)
        assertTrue(r1.completed)
        val solo = db.libraryFiles().listByFolder(WebDavSource.ID, "/甄嬛传").single()
        assertEquals(GuessKind.UNKNOWN.name, solo.guessKind)
        assertNull(solo.episode)
        assertNull(solo.titleKey)
        assertEquals(MatchState.PENDING.name, solo.matchState)

        // Two resolutions of `流浪地球 2` stay MOVIE (NOT falsely promoted to EPISODE!)
        val sequels = db.libraryFiles().listByFolder(WebDavSource.ID, "/Sequel")
        assertEquals(2, sequels.size)
        assertTrue(sequels.all { it.guessKind == GuessKind.MOVIE.name && it.episode == null })

        // Legacy `<tvshow><id>81189</id>` + `<episodedetails><uniqueid type="tmdb">555123</uniqueid>`:
        // show stays PENDING with `local:tv:` key (NOT `tmdb:tv:81189` or `tmdb:tv:555123`!)
        val bbFile = db.libraryFiles().listByFolder(WebDavSource.ID, "/BreakingBad").single()
        val bbKey = bbFile.titleKey!!
        assertTrue("Legacy TVDB id must stay local:tv:", bbKey.startsWith("local:tv:"))
        assertEquals(MatchState.PENDING.name, bbFile.matchState)
        val bbTitle = db.titles().get(bbKey)!!
        assertEquals("Breaking Bad", bbTitle.title)
        assertEquals(2008, bbTitle.year)
        assertNull(bbTitle.tmdbId)
        assertEquals("Pilot", db.titles().listEpisodes(bbKey).single().name)

        // Oversized ranged NFO (> 1 MiB via Content-Range) was ignored
        val bigFile = db.libraryFiles().listByFolder(WebDavSource.ID, "/OversizeNfo").single()
        assertEquals(MatchState.PENDING.name, bigFile.matchState)
        assertEquals(MatchSource.NONE.name, bigFile.matchSource)

        // library_sources recorded initial scan completion
        val srcAfter1 = db.librarySources().get(WebDavSource.ID)!!
        assertNotNull(srcAfter1.firstScanDoneAt)
        assertEquals(srcAfter1.firstScanDoneAt, srcAfter1.lastSuccessAt)
        assertNull(srcAfter1.lastError)

        // Scan 2: add `甄嬛传 02.mp4` and `甄嬛传.03.mp4` -> ALL THREE (including previously-scanned 01!) promote to EPISODE!
        hasMoreZhenHuan.set(true)
        clockMs.addAndGet(5_000L)
        val r2 = scanner.scanSourceAndAwait(driver)
        assertTrue(r2.completed)
        val promoted = db.libraryFiles().listByFolder(WebDavSource.ID, "/甄嬛传").sortedBy { it.episode }
        assertEquals(3, promoted.size)
        assertTrue(promoted.all { it.guessKind == GuessKind.EPISODE.name && it.season == 1 })
        assertEquals(listOf(1, 2, 3), promoted.map { it.episode })
        assertEquals(1, promoted.map { it.titleKey }.toSet().size)
        assertTrue(promoted[0].titleKey!!.startsWith("local:tv:"))
        assertEquals("甄嬛传", db.titles().get(promoted[0].titleKey!!)!!.title)

        // library_sources preserves firstScanDoneAt and updates lastSuccessAt; root failure records lastError without losing timestamps
        val srcAfter2 = db.librarySources().get(WebDavSource.ID)!!
        assertEquals(srcAfter1.firstScanDoneAt, srcAfter2.firstScanDoneAt)
        assertTrue(srcAfter2.lastSuccessAt!! > srcAfter1.lastSuccessAt!!)
        assertNull(srcAfter2.lastError)

        failRoot.set(true)
        clockMs.addAndGet(5_000L)
        val rFail = scanner.scanSourceAndAwait(driver)
        assertFalse(rFail.completed)
        val srcAfterFail = db.librarySources().get(WebDavSource.ID)!!
        assertEquals(srcAfter1.firstScanDoneAt, srcAfterFail.firstScanDoneAt)
        assertEquals(srcAfter2.lastSuccessAt, srcAfterFail.lastSuccessAt)
        assertEquals(clockMs.get(), srcAfterFail.lastAttemptAt)
        assertNotNull("Root failure must persist sanitized lastError", srcAfterFail.lastError)

        // Fresh scanner with empty prefs still honors 6-hour cooldown using Room `library_sources.lastSuccessAt`!
        failRoot.set(false)
        val propfindsBeforeFreshStale = propfindCalls.get()
        val freshScanner = createScanner(prefs = InMemoryLibraryScanPrefs(), clock = { clockMs.get() })
        val freshJob = freshScanner.scanIfStale(driver)
        freshJob?.join()
        assertEquals(
            "Fresh scanner must skip network PROPFIND when library_sources.lastSuccessAt is within 6 hours",
            propfindsBeforeFreshStale,
            propfindCalls.get(),
        )
    }

    @Test
    fun playbackActivePausesAllNewNetworkRequestsAndDbWritesThenResumesCleanly() = runBlocking {
        val folderCount = 10
        val filesPerFolder = 4
        val firstSubfolderEntered = CountDownLatch(1)
        val totalRequests = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = WebDav.decode(request.path.orEmpty())
                totalRequests.incrementAndGet()
                if (p == "/") {
                    val subs = (1..folderCount).map { DavNode("Dir$it", true) }
                    return MockResponse().setResponseCode(207).setBody(davXml("/", subs))
                }
                if (p.startsWith("/Dir")) {
                    firstSubfolderEntered.countDown()
                    Thread.sleep(25)
                    val idx = p.removePrefix("/Dir").trimEnd('/').toInt()
                    val files = (1..filesPerFolder).map { f ->
                        DavNode("Show$idx.S01E%02d.1080p.mkv".format(f), false, size = 1000L, etag = "\"$idx-$f\"")
                    }
                    return MockResponse().setResponseCode(207).setBody(davXml(p, files))
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val scanner = createScanner()
        val driver = testDriver()
        val job = scanner.scanSource(driver)

        assertTrue("Expected scan to start listing first subfolder", firstSubfolderEntered.await(5, TimeUnit.SECONDS))
        // Enter playback (simulating LocalPlayerXR / Game / AirPlayPlayerXR onResume)
        LibraryScanner.setPlaybackActive(true)
        // Wait for the single in-flight request to settle
        delay(80)
        val reqsWhilePausedStart = totalRequests.get()
        val dbRowsWhilePausedStart = db.libraryFiles().countBySource(WebDavSource.ID)

        // Verify ZERO new HTTP requests and ZERO new DB writes while playback is active!
        delay(300)
        assertEquals(
            "Playback pause MUST issue zero new network requests",
            reqsWhilePausedStart,
            totalRequests.get(),
        )
        assertEquals(
            "Playback pause MUST perform zero new DB batch writes",
            dbRowsWhilePausedStart,
            db.libraryFiles().countBySource(WebDavSource.ID),
        )
        assertTrue("Scan must remain active (paused, not dropped)", job.isActive)

        // Exit playback -> scan resumes and finishes all 40 files!
        LibraryScanner.setPlaybackActive(false)
        job.join()

        assertEquals(folderCount * filesPerFolder, db.libraryFiles().countBySource(WebDavSource.ID))
        assertFalse(scanner.progress.value[WebDavSource.ID]!!.running)
    }

    @Test
    fun thermalPauseStaleCooldownSidecarToggleAndCancellationWorkCorrectly() = runBlocking {
        val thermalFlow = MutableStateFlow(true) // start thermally throttled
        val listCalls = AtomicInteger(0)
        val nfoCalls = AtomicInteger(0)
        val thirdFolderHit = CountDownLatch(1)
        val nfo = "<movie><title>NFO片</title><uniqueid type=\"tmdb\">777</uniqueid></movie>".toByteArray()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = WebDav.decode(request.path.orEmpty())
                if (request.method == "GET") {
                    nfoCalls.incrementAndGet()
                    return MockResponse().setResponseCode(200).setBody(String(nfo, StandardCharsets.UTF_8))
                }
                val n = listCalls.incrementAndGet()
                if (n >= 3) thirdFolderHit.countDown()
                if (p == "/") {
                    return MockResponse().setResponseCode(207).setBody(
                        davXml("/", (1..12).map { DavNode("F$it", true) }),
                    )
                }
                Thread.sleep(45)
                val idx = p.removePrefix("/F").trimEnd('/')
                return MockResponse().setResponseCode(207).setBody(
                    davXml(
                        p,
                        listOf(
                            DavNode("Movie$idx.2023.1080p.mkv", false, size = 100L, etag = "\"e$idx\""),
                            DavNode("movie.nfo", false, size = nfo.size.toLong(), etag = "\"n$idx\"", body = nfo),
                        ),
                    ),
                )
            }
        }

        val clockMs = AtomicLong(1_770_000_000_000L)
        val scanner = createScanner(thermalFlow = thermalFlow, clock = { clockMs.get() })
        val driver = testDriver()

        // 1. Thermal pause prevents any listing until thermal drops below MODERATE
        val job = scanner.scanSource(driver)
        delay(120)
        assertEquals("Thermally paused scanner must not start requests", 0, listCalls.get())

        // Unpause thermal, wait until at least 2 folders have committed to Room, then cancel!
        thermalFlow.value = false
        assertTrue(thirdFolderHit.await(5, TimeUnit.SECONDS))
        val waitDeadline = System.currentTimeMillis() + 3_000L
        while (db.libraryFiles().countBySource(WebDavSource.ID) < 2 && System.currentTimeMillis() < waitDeadline) {
            delay(10)
        }
        scanner.cancelSource(WebDavSource.ID)
        job.join()

        val savedBeforeCancel = db.libraryFiles().countBySource(WebDavSource.ID)
        assertTrue("Already-committed folders must persist after cancel (saved=$savedBeforeCancel)", savedBeforeCancel in 2..11)
        assertFalse(scanner.progress.value[WebDavSource.ID]!!.running)

        // 2. Disable sidecars and finish remaining folders -> ZERO new .nfo GETs!
        val nfoBeforeDisable = nfoCalls.get()
        scanner.sidecarEnabled = false
        val finished = scanner.scanSourceAndAwait(driver)
        assertTrue(finished.completed)
        assertEquals(12, db.libraryFiles().countBySource(WebDavSource.ID))
        assertEquals("sidecarEnabled=false must skip all .nfo reads", nfoBeforeDisable, nfoCalls.get())

        // 3. scanIfStale respects 6-hour cooldown
        assertNull("Within 6 hours scanIfStale must return null", scanner.scanIfStale(driver))
        clockMs.addAndGet(LibraryScanner.STALE_RESCAN_INTERVAL_MS + 1_000L)
        val staleJob = scanner.scanIfStale(driver)
        assertNotNull("After 6 hours scanIfStale must launch incremental scan", staleJob)
        staleJob!!.join()
    }

    @Test
    fun localDirectoryTraversalRespectsAllFilesAccessDepth8AndVideoCap() = runBlocking {
        // Build real local directory tree:
        // - Movies/雾港 (2025)/雾港.2025.mkv + movie.nfo
        // - DCIM/Camera/clip.2024.mp4 (LOCAL DCIM -> OTHER)
        // - d1/d2/d3/d4/d5/d6/d7/d8/ok_depth8.2023.mkv (depth 8 -> scanned)
        // - d1/d2/d3/d4/d5/d6/d7/d8/d9/too_deep.2023.mkv (depth 9 -> skipped)
        val movieDir = File(tempDir, "Movies/雾港 (2025)").apply { mkdirs() }
        File(movieDir, "雾港.2025.1080p.mkv").writeBytes(ByteArray(64))
        File(movieDir, "movie.nfo").writeText("<movie><title>雾港</title><uniqueid type=\"tmdb\">55555</uniqueid></movie>")
        File(movieDir, "poster.jpg").writeBytes(ByteArray(16))

        val dcimDir = File(tempDir, "DCIM/Camera").apply { mkdirs() }
        File(dcimDir, "Holiday.2024.1080p.mp4").writeBytes(ByteArray(32))

        val depth8Dir = File(tempDir, "d1/d2/d3/d4/d5/d6/d7/d8").apply { mkdirs() }
        File(depth8Dir, "OkDepth8.2023.1080p.mkv").writeBytes(ByteArray(32))
        val depth9Dir = File(depth8Dir, "d9").apply { mkdirs() }
        File(depth9Dir, "TooDeep9.2023.1080p.mkv").writeBytes(ByteArray(32))

        val hasAllFiles = AtomicBoolean(false)
        val driver = LocalDirectoryLibraryDriver(
            rootDir = tempDir,
            sourceId = "local",
            hasAllFilesAccess = { hasAllFiles.get() },
        )
        val scanner = createScanner()

        // Run 1: without All Files Access -> videos indexed, .nfo NOT read, DCIM is OTHER, depth 9 ignored
        val r1 = scanner.scanSourceAndAwait(driver)
        assertTrue(r1.completed)
        assertEquals(3, r1.discoveredVideos) // movie + dcim + depth8 (NOT depth9!)
        val files1 = db.libraryFiles().listBySource("local").associateBy { it.fileName }
        assertEquals(MatchState.PENDING.name, files1["雾港.2025.1080p.mkv"]!!.matchState)
        assertEquals(MatchState.OTHER.name, files1["Holiday.2024.1080p.mp4"]!!.matchState)
        assertNotNull(files1["OkDepth8.2023.1080p.mkv"])
        assertNull("Depth 9 folder must NOT be indexed", files1["TooDeep9.2023.1080p.mkv"])

        // Run 2: grant All Files Access + fullRescan -> .nfo IS read and matches tmdb:movie:55555!
        hasAllFiles.set(true)
        scanner.scanSourceAndAwait(driver, fullRescan = true)
        val movieAfter = db.libraryFiles().listBySource("local").first { it.fileName == "雾港.2025.1080p.mkv" }
        assertEquals("tmdb:movie:55555", movieAfter.titleKey)
        assertEquals(MatchState.MATCHED.name, movieAfter.matchState)
        assertEquals(MatchSource.NFO.name, movieAfter.matchSource)
        assertTrue(SidecarArtLocator.isSidecarUrl(db.titles().get("tmdb:movie:55555")!!.posterUrl))

        // Video cap check: cap at 2 videos on 3-video tree
        val cappedDb = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java).allowMainThreadQueries().build()
        try {
            val cappedScanner = LibraryScanner(
                database = cappedDb,
                prefs = InMemoryLibraryScanPrefs(),
                maxVideosPerSource = 2,
            )
            val capRes = cappedScanner.scanSourceAndAwait(driver)
            assertEquals(2, capRes.discoveredVideos)
            assertEquals(2, cappedDb.libraryFiles().countBySource("local"))
        } finally {
            cappedDb.close()
        }
    }

    @Test
    fun benchmark2000FilesWebDavWith30msLatencyCompletesWithinBounds() = runBlocking {
        // 40 folders * 50 videos = 2,000 videos over MockWebServer with 30 ms simulated latency per PROPFIND
        val folders = 40
        val perFolder = 50
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = WebDav.decode(request.path.orEmpty())
                Thread.sleep(30)
                if (p == "/") {
                    return MockResponse().setResponseCode(207).setBody(
                        davXml("/", (1..folders).map { DavNode("Batch$it", true) }),
                    )
                }
                val idx = p.removePrefix("/Batch").trimEnd('/').toInt()
                val items = (1..perFolder).map { i ->
                    DavNode("Film_${idx}_$i.2023.1080p.WEB-DL.x265.mkv", false, size = 1_500_000_000L, etag = "\"$idx-$i\"")
                }
                return MockResponse().setResponseCode(207).setBody(davXml(p, items))
            }
        }

        val scanner = createScanner()
        val driver = testDriver()

        val rt = Runtime.getRuntime()
        val memBefore = rt.totalMemory() - rt.freeMemory()
        val t0 = System.nanoTime()
        val res = scanner.scanSourceAndAwait(driver)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        val memAfter = rt.totalMemory() - rt.freeMemory()

        println(
            "P2_BENCHMARK_2000_WEBDAV: files=${res.discoveredVideos} elapsedMs=$elapsedMs " +
                "heapBeforeMB=${memBefore / (1024 * 1024)} heapAfterMB=${memAfter / (1024 * 1024)} " +
                "heapDeltaMB=${(memAfter - memBefore) / (1024 * 1024)}",
        )

        assertTrue(res.completed)
        assertEquals(2_000, res.discoveredVideos)
        assertEquals(2_000, res.processedVideos)
        assertEquals(2_000, db.libraryFiles().countBySource(WebDavSource.ID))
        val finalProgress = scanner.progress.first()[WebDavSource.ID]!!
        assertEquals(2_000, finalProgress.done)
        assertEquals(2_000, finalProgress.total)
        assertFalse(finalProgress.running)
    }

    @Test
    fun m1TokenPlaybackHoldCancelsInFlightPropfindAndRespectsPauseTimeout() = runBlocking {
        // 1. Token set semantics: A acquire, B acquire, B release -> STILL paused; A release -> unpaused
        val tokenA = Any()
        val tokenB = Any()
        assertFalse(LibraryScanner.isPlaybackActive())
        LibraryScanner.acquirePlaybackHold(tokenA)
        LibraryScanner.acquirePlaybackHold(tokenB)
        assertTrue(LibraryScanner.isPlaybackActive())
        assertEquals(2, LibraryScanner.activePlaybackHoldCount())
        LibraryScanner.releasePlaybackHold(tokenB)
        assertTrue("Releasing B while A holds MUST stay paused", LibraryScanner.isPlaybackActive())
        assertEquals(1, LibraryScanner.activePlaybackHoldCount())
        // Idempotent duplicate release
        LibraryScanner.releasePlaybackHold(tokenB)
        assertTrue(LibraryScanner.isPlaybackActive())
        LibraryScanner.releasePlaybackHold(tokenA)
        assertFalse(LibraryScanner.isPlaybackActive())
        assertEquals(0, LibraryScanner.activePlaybackHoldCount())

        // 2. Small #6: Starting playback cancels an in-flight slow PROPFIND immediately (<< 10s),
        //    then retries the folder cleanly without marking it failed once playback releases!
        val slowArrived = CountDownLatch(1)
        val slowAttempt = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = WebDav.decode(request.path.orEmpty())
                if (p == "/") {
                    return MockResponse().setResponseCode(207).setBody(
                        davXml("/", listOf(DavNode("A_SlowDir", true), DavNode("Z_FastDir", true))),
                    )
                }
                if (p == "/A_SlowDir/") {
                    val attempt = slowAttempt.incrementAndGet()
                    slowArrived.countDown()
                    if (attempt == 1) {
                        return MockResponse().setResponseCode(207)
                            .setHeadersDelay(10, TimeUnit.SECONDS)
                            .setBody(davXml("/A_SlowDir/", listOf(DavNode("SlowMovie.2024.1080p.mkv", false, size = 1000L))))
                    }
                    return MockResponse().setResponseCode(207)
                        .setBody(davXml("/A_SlowDir/", listOf(DavNode("SlowMovie.2024.1080p.mkv", false, size = 1000L))))
                }
                if (p == "/Z_FastDir/") {
                    return MockResponse().setResponseCode(207)
                        .setBody(davXml("/Z_FastDir/", listOf(DavNode("FastMovie.2024.1080p.mkv", false, size = 1000L))))
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val scanner = createScanner(folderTimeoutMs = 15_000L)
        val driver = testDriver(folderTimeoutMs = 15_000L)
        val deferred = async(Dispatchers.Default) { scanner.scanSourceAndAwait(driver) }

        assertTrue("Expected /SlowDir/ PROPFIND to start", slowArrived.await(5, TimeUnit.SECONDS))
        val cancelT0 = System.nanoTime()
        LibraryScanner.acquirePlaybackHold(tokenA)
        LibraryScanner.acquirePlaybackHold(tokenB)
        // Release B -> A still holds, so /FastDir/ must NOT run yet
        delay(120)
        LibraryScanner.releasePlaybackHold(tokenB)
        delay(120)
        assertEquals(0, db.libraryFiles().countBySource(WebDavSource.ID))

        // Now release A -> /SlowDir/ retries cleanly and finishes in well under 10 seconds!
        LibraryScanner.releasePlaybackHold(tokenA)
        val res = deferred.await()
        val totalMs = (System.nanoTime() - cancelT0) / 1_000_000L
        assertTrue("Scan must complete cleanly after playback resumes", res.completed)
        assertEquals("Playback-aborted PROPFIND must NOT count as failed folder", 0, res.failedFolders)
        assertEquals(2, db.libraryFiles().countBySource(WebDavSource.ID))
        assertTrue(
            "In-flight PROPFIND must cancel promptly on playback start instead of waiting 10s (total=${totalMs}ms)",
            totalMs < 4_000L,
        )

        // 3. S4: Prolonged playback pause beyond maxPlaybackPauseMs cancels scan while preserving committed rows
        val firstCommitted = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = WebDav.decode(request.path.orEmpty())
                return when (p) {
                    "/" -> MockResponse().setResponseCode(207).setBody(
                        davXml("/", (1..6).map { DavNode("P$it", true) }),
                    )
                    else -> {
                        if (p == "/P2/") firstCommitted.countDown()
                        Thread.sleep(30)
                        val idx = p.removePrefix("/P").trimEnd('/')
                        MockResponse().setResponseCode(207).setBody(
                            davXml(p, listOf(DavNode("Clip$idx.2024.1080p.mkv", false, size = 100L))),
                        )
                    }
                }
            }
        }
        val shortPauseDb = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java).allowMainThreadQueries().build()
        try {
            val shortPauseScanner = LibraryScanner(
                database = shortPauseDb,
                prefs = InMemoryLibraryScanPrefs(),
                maxPlaybackPauseMs = 250L,
            )
            val job = shortPauseScanner.scanSource(testDriver())
            assertTrue(firstCommitted.await(5, TimeUnit.SECONDS))
            LibraryScanner.acquirePlaybackHold(tokenA)
            job.join()
            assertFalse("Scanner must stop after exceeding maxPlaybackPauseMs", shortPauseScanner.progress.value[WebDavSource.ID]!!.running)
            assertTrue("Committed folders before pause must remain in DB", shortPauseDb.libraryFiles().countBySource(WebDavSource.ID) >= 1)
            LibraryScanner.releasePlaybackHold(tokenA)
        } finally {
            shortPauseDb.close()
        }
    }

    @Test
    fun s1AndS2EmptyRootZeroByteTruncated207AndEmptyLargeFolderNeverMarkRowsMissing() = runBlocking {
        // Modes: 0=normal, 1=empty root 207, 2=zero-byte 207, 3=truncated /Movies/ 60%, 4=truncated /Movies/ mid-tag, 5=empty /BigDir/
        val mode = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = WebDav.decode(request.path.orEmpty())
                val m = mode.get()
                if (m == 2 && p == "/") {
                    return MockResponse().setResponseCode(207).setBody("")
                }
                if (m == 1 && p == "/") {
                    return MockResponse().setResponseCode(207).setBody(davXml("/", emptyList()))
                }
                val full = when (p) {
                    "/" -> davXml("/", listOf(DavNode("Movies", true), DavNode("BigDir", true), DavNode("Root.2020.mkv", false, size = 100L)))
                    "/Movies/" -> davXml("/Movies/", (1..6).map { DavNode("M$it.Film.2021.mkv", false, size = 100L) })
                    "/BigDir/" -> if (m == 5) {
                        davXml("/BigDir/", emptyList())
                    } else {
                        davXml("/BigDir/", (1..10).map { DavNode("B$it.Film.2022.mkv", false, size = 100L) })
                    }
                    else -> return MockResponse().setResponseCode(404)
                }
                return when {
                    m == 3 && p == "/Movies/" -> MockResponse().setResponseCode(207).setBody(full.substring(0, full.length * 6 / 10))
                    m == 4 && p == "/Movies/" -> MockResponse().setResponseCode(207).setBody(full.substring(0, full.indexOf("M4.Film")))
                    else -> MockResponse().setResponseCode(207).setBody(full)
                }
            }
        }

        val scanner = createScanner()
        val driver = testDriver()
        val davServer = mockServer()

        // Initial scan: 1 root + 6 Movies + 10 BigDir = 17 active rows
        val r0 = scanner.scanSourceAndAwait(driver)
        assertTrue(r0.completed)
        assertEquals(17, db.libraryFiles().countActiveBySource(WebDavSource.ID))

        // S1: Empty root 207 -> suspicious, completed=false, lastError recorded, 0 rows marked missing!
        mode.set(1)
        val rEmptyRoot = scanner.scanSourceAndAwait(driver)
        assertFalse(rEmptyRoot.completed)
        assertEquals(0, rEmptyRoot.markedMissing)
        assertEquals(17, db.libraryFiles().countActiveBySource(WebDavSource.ID))
        assertNotNull(db.librarySources().get(WebDavSource.ID)?.lastError)

        // S1: Zero-byte 207 body -> PARSE_ERROR on both scanner and WebDav.list(), 0 rows marked missing!
        mode.set(2)
        val rZeroByte = scanner.scanSourceAndAwait(driver)
        assertFalse(rZeroByte.completed)
        assertEquals(0, rZeroByte.markedMissing)
        assertEquals(17, db.libraryFiles().countActiveBySource(WebDavSource.ID))
        val browseErr = runCatching { WebDav.list(davServer, "/") }.exceptionOrNull()
        assertTrue("Zero-byte 207 must throw WebDavException(PARSE_ERROR)", browseErr is WebDav.WebDavException)
        assertEquals(WebDav.WebDavException.Reason.PARSE_ERROR, (browseErr as WebDav.WebDavException).reason)

        // S2: Truncated 207 XML (60% cut & mid-item cut) -> missing </multistatus> throws PARSE_ERROR, 0 rows marked missing!
        for (truncMode in listOf(3, 4)) {
            mode.set(truncMode)
            val rTrunc = scanner.scanSourceAndAwait(driver)
            assertTrue(rTrunc.completed)
            assertEquals("Truncated /Movies/ must fail folder", 1, rTrunc.failedFolders)
            assertEquals("Truncated XML must mark ZERO rows missing", 0, rTrunc.markedMissing)
            assertEquals(17, db.libraryFiles().countActiveBySource(WebDavSource.ID))
        }

        // S1: Previously large folder (/BigDir/ with 10 active rows) suddenly returning 0 items -> suspicious, 0 rows marked missing!
        mode.set(5)
        val rEmptyBig = scanner.scanSourceAndAwait(driver)
        assertTrue(rEmptyBig.completed)
        assertEquals(1, rEmptyBig.failedFolders)
        assertEquals(0, rEmptyBig.markedMissing)
        assertEquals(17, db.libraryFiles().countActiveBySource(WebDavSource.ID))
        assertNotNull(db.librarySources().get(WebDavSource.ID)?.lastError)

        // S1: Non-WebDAV (e.g. MediaStore) root suddenly returning empty -> completed=false, 0 rows marked missing!
        val emptyCustomDriver = object : LibrarySourceDriver {
            override val sourceId = WebDavSource.ID
            override val sourceKind = com.limelight.local.media.SourceKind.LOCAL
            override fun rootFolder() = DiscoveredFolder("__root__", "__root__", "", 0)
            override suspend fun listFolder(folder: DiscoveredFolder) = FolderListing(folder.folderPath, emptyList(), emptyList(), emptyList())
            override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray? = null
        }
        val rEmptyLocal = scanner.scanSourceAndAwait(emptyCustomDriver)
        assertFalse(rEmptyLocal.completed)
        assertEquals(17, db.libraryFiles().countActiveBySource(WebDavSource.ID))
    }

    @Test
    fun s3DriverTruncatedByCapAndS5DeduplicationRemoveSourceAndLazyStaleDriver() = runBlocking {
        // S3: Driver reporting truncatedByCap=true skips missing detection for omitted folders/files
        val truncatedMode = AtomicBoolean(false)
        val cappedDriver = object : LibrarySourceDriver {
            override val sourceId = "local"
            override val sourceKind = com.limelight.local.media.SourceKind.LOCAL
            override fun rootFolder() = DiscoveredFolder("__ms_root__", "__ms_root__", "", 0)
            override suspend fun listFolder(folder: DiscoveredFolder): FolderListing {
                if (folder.folderPath == "__ms_root__") {
                    val subs = buildList {
                        add(DiscoveredFolder("/Movies/A", "/Movies/A", "A", 1))
                        if (!truncatedMode.get()) {
                            add(DiscoveredFolder("/Movies/B", "/Movies/B", "B", 1))
                        }
                    }
                    return FolderListing("__ms_root__", subs, emptyList(), emptyList(), truncatedByCap = truncatedMode.get())
                }
                return when (folder.folderPath) {
                    "/Movies/A" -> FolderListing(
                        "/Movies/A",
                        emptyList(),
                        buildList {
                            add(DiscoveredVideo("v:1", "Film1.2023.mkv", 100L, 1_000L))
                            if (!truncatedMode.get()) add(DiscoveredVideo("v:2", "Film2.2023.mkv", 100L, 1_000L))
                        },
                        emptyList(),
                    )
                    "/Movies/B" -> FolderListing(
                        "/Movies/B",
                        emptyList(),
                        listOf(DiscoveredVideo("v:3", "Film3.2023.mkv", 100L, 1_000L)),
                        emptyList(),
                    )
                    else -> FolderListing(folder.folderPath, emptyList(), emptyList(), emptyList())
                }
            }
            override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray? = null
        }

        val clockMs = AtomicLong(1_770_000_000_000L)
        val scanner = createScanner(clock = { clockMs.get() })
        assertTrue(scanner.scanSourceAndAwait(cappedDriver).completed)
        assertEquals(3, db.libraryFiles().countActiveBySource("local"))

        // Second scan truncated by MediaStore cap -> omits /Movies/B and v:2, MUST mark 0 missing!
        truncatedMode.set(true)
        val rTrunc = scanner.scanSourceAndAwait(cappedDriver)
        assertTrue(rTrunc.completed)
        assertEquals(0, rTrunc.markedMissing)
        assertEquals(3, db.libraryFiles().countActiveBySource("local"))

        // Small #4: Lazy scanIfStale must NOT invoke driverFactory within 6-hour cooldown
        val factoryCalls = AtomicInteger(0)
        assertNull(scanner.scanIfStale("local") { factoryCalls.incrementAndGet(); cappedDriver })
        assertEquals("Driver factory must NOT be called during 6h cooldown", 0, factoryCalls.get())

        // S5: Concurrent scanSourceAndAwait on same sourceId deduplicates to a single scan!
        val rootHits = AtomicInteger(0)
        val enteredSlow = CountDownLatch(1)
        val dedupDriver = object : LibrarySourceDriver {
            override val sourceId = "dedup-src"
            override val sourceKind = com.limelight.local.media.SourceKind.WEBDAV
            override fun rootFolder() = DiscoveredFolder("/", "/", "", 0)
            override suspend fun listFolder(folder: DiscoveredFolder): FolderListing {
                if (folder.depth == 0) {
                    rootHits.incrementAndGet()
                    enteredSlow.countDown()
                    delay(150)
                    return FolderListing("/", emptyList(), listOf(DiscoveredVideo("/a.mkv", "Alpha.2024.1080p.mkv", 100L, 1_000L)), emptyList())
                }
                return FolderListing(folder.folderPath, emptyList(), emptyList(), emptyList())
            }
            override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray? = null
        }
        val d1 = async(Dispatchers.Default) { scanner.scanSourceAndAwait(dedupDriver) }
        assertTrue(enteredSlow.await(5, TimeUnit.SECONDS))
        val d2 = async(Dispatchers.Default) { scanner.scanSourceAndAwait(dedupDriver) }
        val (res1, res2) = awaitAll(d1, d2)
        assertTrue(res1.completed && res2.completed)
        assertEquals("Concurrent scanSourceAndAwait must run only 1 scan", 1, rootHits.get())

        // Small #5: WebDavLibraryDriver runs on scanner's injected ioDispatcher (never hops to unbounded Dispatchers.IO)
        val customPool = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "scanner-io-confined")
        }
        try {
            val threadNames = java.util.Collections.synchronizedList(ArrayList<String>())
            val confinedScanner = LibraryScanner(
                database = db,
                prefs = InMemoryLibraryScanPrefs(),
                ioDispatcher = customPool.asCoroutineDispatcher(),
            )
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(207).setBody(davXml("/", emptyList()))
            }
            val confinedDriver = object : LibrarySourceDriver by testDriver() {
                override val sourceId: String = "confined-dav"
                override suspend fun listFolder(folder: DiscoveredFolder): FolderListing {
                    threadNames += Thread.currentThread().name
                    return testDriver().listFolder(folder)
                }
            }
            confinedScanner.scanSourceAndAwait(confinedDriver)
            assertTrue(
                "Driver listFolder must run on scanner ioDispatcher (threads=$threadNames)",
                threadNames.isNotEmpty() && threadNames.all { it.startsWith("scanner-io-confined") },
            )
        } finally {
            customPool.shutdownNow()
        }

        // S5: removeSource uses cancelAndJoin so no rows resurrect after deletion
        val midScan = CountDownLatch(1)
        val slowCancelDriver = object : LibrarySourceDriver {
            override val sourceId = "remove-race"
            override val sourceKind = com.limelight.local.media.SourceKind.WEBDAV
            override fun rootFolder() = DiscoveredFolder("/", "/", "", 0)
            override suspend fun listFolder(folder: DiscoveredFolder): FolderListing {
                if (folder.depth == 0) {
                    return FolderListing("/", (1..20).map { DiscoveredFolder("/D$it", "/D$it", "D$it", 1) }, emptyList(), emptyList())
                }
                midScan.countDown()
                delay(40)
                return FolderListing(folder.folderPath, emptyList(), listOf(DiscoveredVideo("${folder.folderPath}/m.mkv", "Film.2024.mkv", 100L, 1_000L)), emptyList())
            }
            override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray? = null
        }
        scanner.scanSource(slowCancelDriver)
        assertTrue(midScan.await(5, TimeUnit.SECONDS))
        scanner.removeSource("remove-race")
        delay(100)
        assertEquals("removeSource must leave 0 rows after cancelAndJoin", 0, db.libraryFiles().countBySource("remove-race"))
        assertNull(db.librarySources().get("remove-race"))
    }

    @Test
    fun s6SiblingPromotionMatrixSmall1MultiPartMovieNfoAndS7SidecarDigestInvalidation() = runBlocking {
        // S6 + Small #1 + Small #2 full local directory matrix
        fun mk(dir: String, vararg names: String): File {
            val f = File(tempDir, dir).apply { mkdirs() }
            names.forEach { File(f, it).writeBytes(ByteArray(16)) }
            return f
        }
        mk("A_zhenhuan", "甄嬛传 01.mp4", "甄嬛传.02.mp4", "甄嬛传 03.mp4")
        mk("B_single", "甄嬛传 01.mp4")
        mk("C_multires", "流浪地球 2.1080p.mkv", "流浪地球 2.2160p.mkv")
        mk("D_franchise", "碟中谍 4.mkv", "碟中谍 5.mkv", "碟中谍 6.mkv")
        mk("E_franchise2", "流浪地球 1.mkv", "流浪地球 2.mkv")
        mk("F_dupe", "甄嬛传 01.mp4", "甄嬛传 01.mkv")
        mk("G_yearfolder (2025)", "雾港 1.mkv", "雾港 2.mkv", "雾港 3.mkv", "雾港 4.mkv")
        mk("雾港双片 (2025)", "雾港双片 1.mkv", "雾港双片 2.mkv")
        mk("雾港 (2025)", "1.mkv", "2.mkv")
        mk("H_movie_cand", "甄嬛传 01 1080p.mp4", "甄嬛传 02 1080p.mp4")
        mk("I_year_post", "甄嬛传 2011 01.mp4", "甄嬛传 2011 02.mp4")
        mk("J_trilogy_wujian", "无间道 1.mkv", "无间道 2.mkv", "无间道 3.mkv")
        mk("K_three_unpadded", "甄嬛传 1.mp4", "甄嬛传 2.mp4", "甄嬛传 3.mp4")
        mk("L_four_unpadded", "甄嬛传 1.mp4", "甄嬛传 2.mp4", "甄嬛传 3.mp4", "甄嬛传 4.mp4")
        mk("M_dash_ep", "繁花-01.mp4", "繁花-02.mp4")
        mk("甄嬛传 (2011)", "甄嬛传 01.mp4", "甄嬛传 02.mp4", "甄嬛传 03.mp4")
        val bulletsDir = mk("让子弹飞 (2010)", "CD1.avi", "CD2.avi")
        File(bulletsDir, "movie.nfo").writeText("<movie><title>让子弹飞</title><year>2010</year><uniqueid type=\"tmdb\">48167</uniqueid></movie>")

        val scanner = createScanner()
        val driver = LocalDirectoryLibraryDriver(tempDir, sourceId = "local", hasAllFilesAccess = { true })
        assertTrue(scanner.scanSourceAndAwait(driver).completed)

        val byFolder = db.libraryFiles().listBySource("local").groupBy { it.folderPath.substringAfterLast('/') }
        assertTrue("A_zhenhuan -> EPISODE", byFolder["A_zhenhuan"]!!.all { it.guessKind == GuessKind.EPISODE.name })
        assertTrue("H_movie_cand (MOVIE + 01/02) -> EPISODE", byFolder["H_movie_cand"]!!.all { it.guessKind == GuessKind.EPISODE.name })
        assertTrue("I_year_post (2011 01/02) -> EPISODE with year 2011", byFolder["I_year_post"]!!.all { it.guessKind == GuessKind.EPISODE.name && it.parsedYear == 2011 })
        assertTrue(
            "L_four_unpadded (1/2/3/4) -> EPISODE",
            byFolder["L_four_unpadded"]!!.all { it.guessKind == GuessKind.EPISODE.name } &&
                byFolder["L_four_unpadded"]!!.map { it.episode }.sortedBy { it } == listOf(1, 2, 3, 4),
        )
        assertTrue("M_dash_ep (繁花-01/02) -> EPISODE", byFolder["M_dash_ep"]!!.all { it.guessKind == GuessKind.EPISODE.name })
        assertTrue(
            "甄嬛传 (2011)/甄嬛传 01..03 -> EPISODE with inherited year 2011",
            byFolder["甄嬛传 (2011)"]!!.all {
                it.guessKind == GuessKind.EPISODE.name && it.parsedTitle == "甄嬛传" && it.parsedYear == 2011
            } && byFolder["甄嬛传 (2011)"]!!.map { it.episode }.sortedBy { it } == listOf(1, 2, 3),
        )

        assertTrue("B_single -> UNKNOWN", byFolder["B_single"]!!.all { it.guessKind == GuessKind.UNKNOWN.name })
        assertTrue("C_multires -> MOVIE", byFolder["C_multires"]!!.all { it.guessKind == GuessKind.MOVIE.name })
        assertTrue("D_franchise (4/5/6) -> NOT EPISODE", byFolder["D_franchise"]!!.all { it.guessKind == GuessKind.UNKNOWN.name && it.episode == null })
        assertTrue("E_franchise2 (1/2) -> NOT EPISODE", byFolder["E_franchise2"]!!.all { it.guessKind == GuessKind.UNKNOWN.name && it.episode == null })
        assertTrue("J_trilogy_wujian (无间道 1/2/3) -> NOT EPISODE", byFolder["J_trilogy_wujian"]!!.all { it.guessKind == GuessKind.UNKNOWN.name && it.episode == null })
        assertTrue("K_three_unpadded (甄嬛传 1/2/3) -> NOT EPISODE", byFolder["K_three_unpadded"]!!.all { it.guessKind == GuessKind.UNKNOWN.name && it.episode == null })
        assertTrue("F_dupe -> NOT EPISODE", byFolder["F_dupe"]!!.all { it.guessKind == GuessKind.UNKNOWN.name })
        assertTrue("G_yearfolder (2025) unpadded 1..4 -> NOT EPISODE", byFolder["G_yearfolder (2025)"]!!.none { it.guessKind == GuessKind.EPISODE.name })
        assertTrue("雾港双片 (2025)/雾港双片 1/2 -> NOT EPISODE", byFolder["雾港双片 (2025)"]!!.all { it.guessKind != GuessKind.EPISODE.name && it.episode == null })
        assertTrue("雾港 (2025)/1.mkv,2.mkv -> MOVIE with folder title 雾港", byFolder["雾港 (2025)"]!!.all {
            it.guessKind == GuessKind.MOVIE.name && it.parsedTitle == "雾港" && it.parsedYear == 2025 && it.episode == null
        })
        assertTrue("Small #1: CD1+CD2 share movie.nfo", byFolder["让子弹飞 (2010)"]!!.all {
            it.titleKey == "tmdb:movie:48167" && it.matchState == MatchState.MATCHED.name
        })

        // S7 + R2 #2: Adding or modifying `.nfo` triggers incremental re-processing via Room `library_folders.sidecarDigest`!
        val nfoStage = AtomicInteger(0) // 0=no nfo, 1=nfo v1, 2=nfo v2
        val nfoGets = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = WebDav.decode(request.path.orEmpty())
                val st = nfoStage.get()
                if (request.method == "PROPFIND") {
                    return when (p) {
                        "/" -> MockResponse().setResponseCode(207).setBody(davXml("/", listOf(DavNode("M", true))))
                        "/M/" -> MockResponse().setResponseCode(207).setBody(
                            davXml(
                                "/M/",
                                buildList {
                                    add(DavNode("Film.2024.1080p.mkv", false, size = 1000L, etag = "\"vid-fixed\""))
                                    if (st == 1) add(DavNode("movie.nfo", false, size = 90L, etag = "\"nfo-v1\""))
                                    if (st == 2) add(DavNode("movie.nfo", false, size = 95L, etag = "\"nfo-v2\""))
                                },
                            ),
                        )
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                if (request.method == "GET" && p == "/M/movie.nfo") {
                    nfoGets.incrementAndGet()
                    val title = if (st == 1) "初版片名" else "新版片名"
                    return MockResponse().setResponseCode(206)
                        .setBody("<movie><title>$title</title><uniqueid type=\"tmdb\">778899</uniqueid></movie>")
                }
                return MockResponse().setResponseCode(404)
            }
        }
        val webDriver = testDriver()
        // Scan 1: no .nfo -> PENDING, Room library_folders records digest "empty"
        scanner.scanSourceAndAwait(webDriver)
        assertEquals(MatchState.PENDING.name, db.libraryFiles().get(WebDavSource.ID, "/M/Film.2024.1080p.mkv")!!.matchState)
        assertEquals("empty", db.libraryFolders().get(WebDavSource.ID, "/M")?.sidecarDigest)
        assertEquals(0, nfoGets.get())

        // Scan 2: add movie.nfo (video unchanged!) -> sidecar digest in Room changes -> upgrades to MATCHED!
        nfoStage.set(1)
        scanner.scanSourceAndAwait(webDriver)
        val afterAdd = db.libraryFiles().get(WebDavSource.ID, "/M/Film.2024.1080p.mkv")!!
        assertEquals("tmdb:movie:778899", afterAdd.titleKey)
        assertEquals(MatchState.MATCHED.name, afterAdd.matchState)
        assertEquals("初版片名", db.titles().get("tmdb:movie:778899")!!.title)
        val digestV1 = db.libraryFolders().get(WebDavSource.ID, "/M")?.sidecarDigest
        assertNotNull(digestV1)
        assertTrue(digestV1 != "empty")
        assertEquals(1, nfoGets.get())

        // Scan 3: nothing changed -> 0 new .nfo GETs!
        val rUnchanged = scanner.scanSourceAndAwait(webDriver)
        assertEquals(1, rUnchanged.skippedUnchanged)
        assertEquals(1, nfoGets.get())

        // Scan 4: movie.nfo etag changes -> re-reads .nfo and updates title & Room digest!
        nfoStage.set(2)
        scanner.scanSourceAndAwait(webDriver)
        assertEquals("新版片名", db.titles().get("tmdb:movie:778899")!!.title)
        val digestV2 = db.libraryFolders().get(WebDavSource.ID, "/M")?.sidecarDigest
        assertTrue(digestV2 != null && digestV2 != digestV1)
        assertEquals(2, nfoGets.get())
    }

    @Test
    fun r2SuspiciousEmpty24hConfirmFullRescanFolderCleanupAtomicHoldsAndEmptyParentSidecarCache() = runBlocking {
        // 1. Suspicious empty root:
        //    - 1st background empty -> NOT marked missing, records emptySince & updates cooldown
        //    - scanIfStale within 6h (same & fresh scanner) -> skipped, driverFactory NOT invoked!
        //    - 12h later -> STILL not marked missing, original emptySince kept
        //    - 25h later -> confirmed real deletion -> all rows marked missing, library_folders cleaned!
        //    - Recovery before 24h clears emptySince; fullRescan bypasses 24h guard immediately!
        val rootEmpty = AtomicBoolean(false)
        val hasVanishFolder = AtomicBoolean(true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = WebDav.decode(request.path.orEmpty())
                if (rootEmpty.get()) {
                    return MockResponse().setResponseCode(207).setBody(davXml("/", emptyList()))
                }
                return when (p) {
                    "/" -> MockResponse().setResponseCode(207).setBody(
                        davXml(
                            "/",
                            buildList {
                                add(DavNode("RootFilm.2020.mkv", false, size = 100L, etag = "\"r1\""))
                                add(DavNode("KeepDir", true))
                                if (hasVanishFolder.get()) add(DavNode("VanishDir", true))
                            },
                        ),
                    )
                    "/KeepDir/" -> MockResponse().setResponseCode(207).setBody(
                        davXml("/KeepDir/", listOf(DavNode("Keep.2021.mkv", false, size = 100L, etag = "\"k1\""))),
                    )
                    "/VanishDir/" -> MockResponse().setResponseCode(207).setBody(
                        davXml("/VanishDir/", listOf(DavNode("Gone.2022.mkv", false, size = 100L, etag = "\"g1\""))),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val clockMs = AtomicLong(1_800_000_000_000L)
        val scanner = createScanner(clock = { clockMs.get() })
        val driver = testDriver()

        assertTrue(scanner.scanSourceAndAwait(driver).completed)
        assertEquals(3, db.libraryFiles().countActiveBySource(WebDavSource.ID))
        assertNotNull(db.libraryFolders().get(WebDavSource.ID, "/VanishDir"))

        // Deleting a subfolder cleans up its library_folders row
        hasVanishFolder.set(false)
        clockMs.addAndGet(10_000L)
        assertTrue(scanner.scanSourceAndAwait(driver).completed)
        assertEquals(2, db.libraryFiles().countActiveBySource(WebDavSource.ID))
        assertNull("Vanished folder must be removed from library_folders", db.libraryFolders().get(WebDavSource.ID, "/VanishDir"))

        // Now root becomes empty at T1 (7h after last success)
        rootEmpty.set(true)
        clockMs.addAndGet(7L * 60 * 60 * 1000)
        val tFirstEmpty = clockMs.get()
        val rEmpty1 = scanner.scanSourceAndAwait(driver)
        assertFalse(rEmpty1.completed)
        assertEquals(0, rEmpty1.markedMissing)
        assertEquals(2, db.libraryFiles().countActiveBySource(WebDavSource.ID))
        assertEquals(tFirstEmpty, db.libraryFolders().get(WebDavSource.ID, "/")?.emptySince)
        val srcSuspicious = db.librarySources().get(WebDavSource.ID)!!
        assertEquals(tFirstEmpty, srcSuspicious.lastAttemptAt)
        assertTrue(srcSuspicious.lastError?.startsWith("Suspicious empty") == true)

        // Cooldown during suspicious period: 1h later both same scanner AND fresh scanner skip without calling factory!
        clockMs.addAndGet(1L * 60 * 60 * 1000)
        val factoryCallsSame = AtomicInteger(0)
        assertNull(scanner.scanIfStale(WebDavSource.ID) { factoryCallsSame.incrementAndGet(); driver })
        assertEquals(0, factoryCallsSame.get())

        val factoryCallsFresh = AtomicInteger(0)
        val freshScanner = createScanner(prefs = InMemoryLibraryScanPrefs(), clock = { clockMs.get() })
        freshScanner.scanIfStale(WebDavSource.ID) { factoryCallsFresh.incrementAndGet(); driver }?.join()
        assertEquals(
            "Cold-start scanIfStale must respect suspicious-empty cooldown from Room without constructing driver",
            0,
            factoryCallsFresh.get(),
        )

        // 12h after first empty (< 24h) -> still NOT marked missing, original emptySince preserved
        clockMs.set(tFirstEmpty + 12L * 60 * 60 * 1000)
        val rEmpty12h = scanner.scanSourceAndAwait(driver)
        assertFalse(rEmpty12h.completed)
        assertEquals(2, db.libraryFiles().countActiveBySource(WebDavSource.ID))
        assertEquals(tFirstEmpty, db.libraryFolders().get(WebDavSource.ID, "/")?.emptySince)

        // If root comes back non-empty before 24h, emptySince is cleared!
        rootEmpty.set(false)
        clockMs.set(tFirstEmpty + 14L * 60 * 60 * 1000)
        assertTrue(scanner.scanSourceAndAwait(driver).completed)
        assertNull(db.libraryFolders().get(WebDavSource.ID, "/")?.emptySince)
        assertNull(db.librarySources().get(WebDavSource.ID)?.lastError)

        // Root goes empty again -> 1st scan sets new emptySince -> 25h later confirms real deletion!
        rootEmpty.set(true)
        val tSecondEmpty = tFirstEmpty + 20L * 60 * 60 * 1000
        clockMs.set(tSecondEmpty)
        assertFalse(scanner.scanSourceAndAwait(driver).completed)
        assertEquals(2, db.libraryFiles().countActiveBySource(WebDavSource.ID))
        assertEquals(tSecondEmpty, db.libraryFolders().get(WebDavSource.ID, "/")?.emptySince)

        clockMs.set(tSecondEmpty + 25L * 60 * 60 * 1000)
        val rConfirmed = scanner.scanSourceAndAwait(driver)
        assertTrue("Empty root persisting >= 24h must confirm real deletion", rConfirmed.completed)
        assertEquals(2, rConfirmed.markedMissing)
        assertEquals(0, db.libraryFiles().countActiveBySource(WebDavSource.ID))
        assertTrue("Confirmed empty root must clean up all library_folders rows", db.libraryFolders().listBySource(WebDavSource.ID).isEmpty())
        assertNull(db.librarySources().get(WebDavSource.ID)?.lastError)

        // 2. fullRescan on empty root immediately marks missing (skips 24h guard)
        val dbFullRoot = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java).allowMainThreadQueries().build()
        try {
            rootEmpty.set(false)
            val sFull = LibraryScanner(dbFullRoot, InMemoryLibraryScanPrefs(), clock = { clockMs.get() })
            assertTrue(sFull.scanSourceAndAwait(driver).completed)
            assertEquals(2, dbFullRoot.libraryFiles().countActiveBySource(WebDavSource.ID))
            rootEmpty.set(true)
            val rFull = sFull.scanSourceAndAwait(driver, fullRescan = true)
            assertTrue("fullRescan must bypass suspicious empty root guard immediately", rFull.completed)
            assertEquals(2, rFull.markedMissing)
            assertEquals(0, dbFullRoot.libraryFiles().countActiveBySource(WebDavSource.ID))
            assertTrue(dbFullRoot.libraryFolders().listBySource(WebDavSource.ID).isEmpty())
        } finally {
            dbFullRoot.close()
        }

        // 3. Suspicious empty large subfolder (>= 10 files): 24h confirm AND fullRescan bypass + removeSource cleanup
        val bigEmpty = AtomicBoolean(false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = WebDav.decode(request.path.orEmpty())
                return when (p) {
                    "/" -> MockResponse().setResponseCode(207).setBody(
                        davXml("/", listOf(DavNode("Keep.2020.mkv", false, size = 100L), DavNode("BigShow", true))),
                    )
                    "/BigShow/" -> MockResponse().setResponseCode(207).setBody(
                        davXml(
                            "/BigShow/",
                            if (bigEmpty.get()) emptyList() else (1..12).map { DavNode("Show S01E%02d.mkv".format(it), false, size = 100L) },
                        ),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val dbSub = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java).allowMainThreadQueries().build()
        val dbSubFull = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java).allowMainThreadQueries().build()
        try {
            val subClock = AtomicLong(1_900_000_000_000L)
            val sSub = LibraryScanner(dbSub, InMemoryLibraryScanPrefs(), clock = { subClock.get() })
            val sSubFull = LibraryScanner(dbSubFull, InMemoryLibraryScanPrefs(), clock = { subClock.get() })
            assertTrue(sSub.scanSourceAndAwait(driver).completed)
            assertTrue(sSubFull.scanSourceAndAwait(driver).completed)
            assertEquals(12, dbSub.libraryFiles().countActiveByFolder(WebDavSource.ID, "/BigShow"))

            bigEmpty.set(true)
            subClock.addAndGet(1_000L)
            val tSubEmpty = subClock.get()
            // Background scan #1: guarded, 0 marked missing, emptySince persisted
            val rSub1 = sSub.scanSourceAndAwait(driver)
            assertTrue(rSub1.completed)
            assertEquals(1, rSub1.failedFolders)
            assertEquals(0, rSub1.markedMissing)
            assertEquals(12, dbSub.libraryFiles().countActiveByFolder(WebDavSource.ID, "/BigShow"))
            assertEquals(tSubEmpty, dbSub.libraryFolders().get(WebDavSource.ID, "/BigShow")?.emptySince)

            // 25h later: background scan confirms deletion & cleans up /BigShow row in library_folders
            subClock.set(tSubEmpty + 25L * 60 * 60 * 1000)
            val rSub25h = sSub.scanSourceAndAwait(driver)
            assertTrue(rSub25h.completed)
            assertEquals(0, rSub25h.failedFolders)
            assertEquals(12, rSub25h.markedMissing)
            assertEquals(0, dbSub.libraryFiles().countActiveByFolder(WebDavSource.ID, "/BigShow"))
            assertNull(dbSub.libraryFolders().get(WebDavSource.ID, "/BigShow"))
            assertNull(dbSub.librarySources().get(WebDavSource.ID)?.lastError)

            // removeSource deletes remaining library_folders rows too
            assertTrue(dbSub.libraryFolders().listBySource(WebDavSource.ID).isNotEmpty())
            sSub.removeSource(WebDavSource.ID)
            assertTrue(dbSub.libraryFolders().listBySource(WebDavSource.ID).isEmpty())

            // fullRescan on large empty subfolder bypasses 24h guard immediately
            val rSubFull = sSubFull.scanSourceAndAwait(driver, fullRescan = true)
            assertTrue(rSubFull.completed)
            assertEquals(12, rSubFull.markedMissing)
            assertEquals(0, dbSubFull.libraryFiles().countActiveByFolder(WebDavSource.ID, "/BigShow"))
            assertNull(dbSubFull.libraryFolders().get(WebDavSource.ID, "/BigShow"))
        } finally {
            dbSub.close()
            dbSubFull.close()
        }

        // 4. Item #4: Atomic acquirePlaybackHold / releasePlaybackHold under concurrent threads
        LibraryScanner.clearPlaybackHoldsForTest()
        val anchorToken = Any()
        LibraryScanner.acquirePlaybackHold(anchorToken)
        val sawFalseWhileAnchored = AtomicBoolean(false)
        val startGate = CountDownLatch(1)
        val threads = (1..8).map {
            Thread {
                startGate.await()
                repeat(500) {
                    val tok = Any()
                    LibraryScanner.acquirePlaybackHold(tok)
                    if (!LibraryScanner.isPlaybackActive()) sawFalseWhileAnchored.set(true)
                    LibraryScanner.releasePlaybackHold(tok)
                    if (!LibraryScanner.isPlaybackActive()) sawFalseWhileAnchored.set(true)
                }
            }.also { it.start() }
        }
        startGate.countDown()
        threads.forEach { it.join() }
        assertFalse("isPlaybackActive must never flicker false while anchor hold exists", sawFalseWhileAnchored.get())
        assertEquals(1, LibraryScanner.activePlaybackHoldCount())
        LibraryScanner.releasePlaybackHold(anchorToken)
        assertEquals(0, LibraryScanner.activePlaybackHoldCount())
        assertFalse(LibraryScanner.isPlaybackActive())

        // 5. Item #5: Show folder without sidecars must NOT trigger redundant parent PROPFIND per season
        val propfindCounts = ConcurrentHashMap<String, AtomicInteger>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = WebDav.decode(request.path.orEmpty())
                if (request.method == "PROPFIND") {
                    propfindCounts.computeIfAbsent(p) { AtomicInteger(0) }.incrementAndGet()
                    return when (p) {
                        "/" -> MockResponse().setResponseCode(207).setBody(
                            davXml("/", listOf(DavNode("NoSidecarShow", true))),
                        )
                        "/NoSidecarShow/" -> MockResponse().setResponseCode(207).setBody(
                            davXml("/NoSidecarShow/", listOf(DavNode("Season 1", true), DavNode("Season 2", true))),
                        )
                        "/NoSidecarShow/Season 1/" -> MockResponse().setResponseCode(207).setBody(
                            davXml(
                                "/NoSidecarShow/Season 1/",
                                listOf(DavNode("01.mkv", false, size = 100L), DavNode("02.mkv", false, size = 100L)),
                            ),
                        )
                        "/NoSidecarShow/Season 2/" -> MockResponse().setResponseCode(207).setBody(
                            davXml("/NoSidecarShow/Season 2/", listOf(DavNode("01.mkv", false, size = 100L))),
                        )
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                return MockResponse().setResponseCode(404)
            }
        }
        val listSidecarCalls = AtomicInteger(0)
        val baseDriver = testDriver()
        val spyDriver = object : LibrarySourceDriver by baseDriver {
            override suspend fun listSidecarsInFolder(folderPath: String): List<SidecarEntry>? {
                listSidecarCalls.incrementAndGet()
                return baseDriver.listSidecarsInFolder(folderPath)
            }
        }
        val dbParentCache = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java).allowMainThreadQueries().build()
        try {
            val sCache = LibraryScanner(dbParentCache, InMemoryLibraryScanPrefs())
            val rCache = sCache.scanSourceAndAwait(spyDriver)
            assertTrue(rCache.completed)
            assertEquals(3, rCache.discoveredVideos)
            assertEquals(
                "Parent show folder without sidecars must be PROPFINDed only ONCE (initial traversal)",
                1,
                propfindCounts["/NoSidecarShow/"]?.get(),
            )
            assertEquals("Season folders must hit cached empty parent sidecars with 0 fallback calls", 0, listSidecarCalls.get())
        } finally {
            dbParentCache.close()
        }
    }

    /**
     * P5 residual #2: when TMDB returns NotFound, initial online scan (`prepareFileWrite`) and
     * offline→online backfill (`resolvePendingRowWithTmdb`) must produce identical `titleKey` and
     * `matchState = UNMATCHED` across all 4 file categories:
     * - MOVIE -> `file:<sourceId>:<itemId>`
     * - EPISODE -> `local:tv:...`
     * - UNKNOWN without `.nfo` -> `titleKey = null`
     * - UNKNOWN with `movie.nfo` (no TMDB id) -> `file:<sourceId>:<itemId>`
     */
    @Test
    fun tmdbNotFound_unmatchedTitleKeyMatchesAcrossOnlineScanAndOfflineBackfill() = runBlocking {
        val tmdbServer = MockWebServer().apply { start() }
        val dbOnline = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java).allowMainThreadQueries().build()
        val dbBackfill = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java).allowMainThreadQueries().build()
        try {
            val tmdbReachable = AtomicBoolean(true)
            tmdbServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (!tmdbReachable.get()) return MockResponse().setResponseCode(503)
                    val p = request.path.orEmpty()
                    return when {
                        p.startsWith("/3/configuration") -> MockResponse().setResponseCode(200)
                            .setBody("""{"images":{"base_url":"http://image.tmdb.org/t/p/","secure_base_url":"https://image.tmdb.org/t/p/"}}""")
                        p.startsWith("/3/search/") -> MockResponse().setResponseCode(200)
                            .setBody("""{"results":[]}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            fun newTmdbProvider(clockRef: AtomicLong): TmdbProvider {
                val cfg = TmdbConfigStore(
                    kv = InMemoryTmdbKeyValueStore(),
                    secretBox = SoftwareAesSecretBox(ByteArray(32) { (it + 7).toByte() }),
                    builtInApiKey = "test_fake_tmdb_key_notfound",
                )
                val base = tmdbServer.url("").toString().trimEnd('/')
                val client = TmdbClient(
                    config = cfg,
                    httpClient = testHttp,
                    officialApiBases = listOf(base),
                    ioDispatcher = Dispatchers.IO,
                    clock = { clockRef.get() },
                    sleeper = { ms -> clockRef.addAndGet(ms) },
                )
                return TmdbProvider(client)
            }

            val nfoXml = """<movie><title>独立短片</title><plot>没有 TMDB ID 的本地电影 NFO。</plot></movie>"""
                .toByteArray(StandardCharsets.UTF_8)
            val driver = object : LibrarySourceDriver {
                override val sourceId = LocalVideoSource.ID
                override val sourceKind = SourceKind.LOCAL
                override fun rootFolder() = DiscoveredFolder("/", "/", "", 0)
                override suspend fun listFolder(folder: DiscoveredFolder): FolderListing = when (folder.folderPath) {
                    "/" -> FolderListing(
                        folderPath = "/",
                        subfolders = listOf(
                            DiscoveredFolder("/Movies", "/Movies", "Movies", 1),
                            DiscoveredFolder("/TV", "/TV", "TV", 1),
                            DiscoveredFolder("/Clips", "/Clips", "Clips", 1),
                            DiscoveredFolder("/NfoOnly", "/NfoOnly", "NfoOnly", 1),
                        ),
                        videos = emptyList(),
                        sidecars = emptyList(),
                    )
                    "/Movies" -> FolderListing(
                        "/Movies",
                        emptyList(),
                        listOf(DiscoveredVideo("m1", "NoSuchMovie.2024.1080p.mkv", 2_000_000L, 1000L)),
                        emptyList(),
                    )
                    "/TV" -> FolderListing(
                        "/TV",
                        emptyList(),
                        listOf(DiscoveredVideo("e1", "NoSuchShow.S01E01.1080p.mkv", 1_000_000L, 1000L)),
                        emptyList(),
                    )
                    "/Clips" -> FolderListing(
                        "/Clips",
                        emptyList(),
                        listOf(DiscoveredVideo("u_plain", "vacation_clip.mp4", 500_000L, 1000L)),
                        emptyList(),
                    )
                    "/NfoOnly" -> FolderListing(
                        "/NfoOnly",
                        emptyList(),
                        listOf(DiscoveredVideo("u_nfo", "indie_film.mp4", 900_000L, 1000L)),
                        listOf(SidecarEntry("movie.nfo", "/NfoOnly/movie.nfo", nfoXml.size.toLong(), 1000L)),
                    )
                    else -> FolderListing(folder.folderPath, emptyList(), emptyList(), emptyList())
                }
                override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray = nfoXml
                override fun cancelInFlight() {}
            }

            // Path A: Online initial scan (TMDB returns NotFound immediately)
            val clockA = AtomicLong(100_000L)
            val scannerOnline = LibraryScanner(
                database = dbOnline,
                prefs = InMemoryLibraryScanPrefs(sidecarEnabled = true),
                ioDispatcher = Dispatchers.IO,
                computeDispatcher = Dispatchers.Default,
                clock = { clockA.get() },
                tmdbProvider = newTmdbProvider(clockA),
            )
            assertTrue(scannerOnline.scanSourceAndAwait(driver).completed)
            scannerOnline.close()

            // Path B: Offline initial scan -> TMDB comes online -> processPendingWithTmdbAndAwait()
            val clockB = AtomicLong(100_000L)
            tmdbReachable.set(false)
            val backfillProvider = newTmdbProvider(clockB)
            val scannerBackfill = LibraryScanner(
                database = dbBackfill,
                prefs = InMemoryLibraryScanPrefs(sidecarEnabled = true),
                ioDispatcher = Dispatchers.IO,
                computeDispatcher = Dispatchers.Default,
                clock = { clockB.get() },
                tmdbProvider = backfillProvider,
            )
            assertTrue(scannerBackfill.scanSourceAndAwait(driver).completed)
            assertTrue(dbBackfill.libraryFiles().listBySource(LocalVideoSource.ID).all { it.matchState == MatchState.PENDING.name })

            tmdbReachable.set(true)
            clockB.addAndGet(10_000L)
            backfillProvider.client.retryNow()
            val committed = scannerBackfill.processPendingWithTmdbAndAwait()
            assertEquals(4, committed)
            scannerBackfill.close()

            // Verify EXACT parity between online scan and offline→online backfill across all 4 files!
            for (itemId in listOf("m1", "e1", "u_plain", "u_nfo")) {
                val rOnline = dbOnline.libraryFiles().get(LocalVideoSource.ID, itemId)!!
                val rBackfill = dbBackfill.libraryFiles().get(LocalVideoSource.ID, itemId)!!
                assertEquals("matchState mismatch for $itemId", MatchState.UNMATCHED.name, rOnline.matchState)
                assertEquals("matchState parity failed for $itemId", rOnline.matchState, rBackfill.matchState)
                assertEquals("titleKey parity failed for $itemId", rOnline.titleKey, rBackfill.titleKey)
            }

            // Verify exact expected titleKey contract per spec
            assertEquals("file:local:m1", dbOnline.libraryFiles().get(LocalVideoSource.ID, "m1")!!.titleKey)
            assertNotNull(dbOnline.titles().get("file:local:m1"))
            assertNotNull(dbBackfill.titles().get("file:local:m1"))

            val epKey = dbOnline.libraryFiles().get(LocalVideoSource.ID, "e1")!!.titleKey!!
            assertTrue(epKey.startsWith("local:tv:"))
            assertNotNull(dbOnline.titles().get(epKey))
            assertNotNull(dbBackfill.titles().get(epKey))

            assertNull(dbOnline.libraryFiles().get(LocalVideoSource.ID, "u_plain")!!.titleKey)
            assertNull(dbBackfill.libraryFiles().get(LocalVideoSource.ID, "u_plain")!!.titleKey)

            assertEquals("file:local:u_nfo", dbOnline.libraryFiles().get(LocalVideoSource.ID, "u_nfo")!!.titleKey)
            assertEquals("独立短片", dbOnline.titles().get("file:local:u_nfo")!!.title)
            assertEquals("独立短片", dbBackfill.titles().get("file:local:u_nfo")!!.title)
        } finally {
            runCatching { tmdbServer.shutdown() }
            runCatching { dbOnline.close() }
            runCatching { dbBackfill.close() }
        }
    }
}
