package com.limelight.local.library

import android.app.Application
import androidx.room.Room
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.SourceKind
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WatchProgress
import com.limelight.local.media.WebDavSource
import com.limelight.local.plugin.PluginMetaCandidate
import com.limelight.local.plugin.PluginMetaDetail
import com.limelight.local.plugin.PluginMetaEpisode
import com.limelight.local.plugin.PluginMetaIds
import com.limelight.local.plugin.PluginMetaPerson
import com.limelight.local.plugin.PluginMetaRating
import com.limelight.local.plugin.PluginMetaSeason
import com.limelight.local.plugin.SoftwareAesSecretBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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
import java.net.Proxy
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Host-side P7 unit & integration tests covering:
 * - [MetadataPluginOrderMerger] ordering/toggle persistence
 * - [MetadataPluginProvider] timeout/error isolation and pacing
 * - [LibraryScanner] NFO -> TMDB (>= 0.85 skips plugins) -> Metadata Plugins (Settings order) -> Filename
 * - Hard merge rule: `ids.tmdb` merges into `tmdb:`; non-TMDB uses `meta:<pluginId>:` and NEVER merges by title+year
 * - Playback pause gate blocking metadata plugin calls while playing
 * - [LibraryFixMatchManager] combined search (TMDB first, dedup, offline fallback) + atomic apply/undo.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MetadataPluginP7Test {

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

    private fun newTmdbProvider(apiKey: String = FAKE_TMDB_KEY): TmdbProvider {
        val fakeClock = java.util.concurrent.atomic.AtomicLong(5_000_000L)
        val cfg = TmdbConfigStore(
            kv = InMemoryTmdbKeyValueStore(),
            secretBox = SoftwareAesSecretBox(ByteArray(32) { (it + 7).toByte() }),
            builtInApiKey = apiKey,
            localeProvider = { Locale.SIMPLIFIED_CHINESE },
        )
        val base = server.url("").toString().trimEnd('/')
        val client = TmdbClient(
            config = cfg,
            httpClient = http,
            officialApiBases = listOf(base),
            ioDispatcher = Dispatchers.IO,
            clock = { fakeClock.get() },
            sleeper = { ms -> fakeClock.addAndGet(ms.coerceAtLeast(1L)) },
        )
        return TmdbProvider(client)
    }

    private fun fakeDriver(
        sourceId: String,
        sourceKind: SourceKind,
        videos: List<DiscoveredVideo>,
        sidecars: List<SidecarEntry> = emptyList(),
        nfoContents: Map<String, String> = emptyMap(),
    ): LibrarySourceDriver = object : LibrarySourceDriver {
        override val sourceId: String = sourceId
        override val sourceKind: SourceKind = sourceKind
        override fun rootFolder() = DiscoveredFolder("/", "/", "", 0)
        override suspend fun listFolder(folder: DiscoveredFolder): FolderListing =
            FolderListing("/", emptyList(), videos, sidecars)

        override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray? =
            nfoContents[path]?.toByteArray(Charsets.UTF_8)
    }

    @Test
    fun metadataPluginOrderMerger_reconcileMoveToggleAndRemove_worksDeterministically() {
        val prefs = InMemoryMetadataPluginPrefs()
        val installed = listOf(
            InstalledMetadataPluginInfo("plugin.a", "豆瓣资料", packageEnabled = true, needsPermissionReconfirm = false, installedAt = 100L),
            InstalledMetadataPluginInfo("plugin.b", "Bangumi", packageEnabled = true, needsPermissionReconfirm = false, installedAt = 200L),
            InstalledMetadataPluginInfo("plugin.c", "停用插件", packageEnabled = false, needsPermissionReconfirm = false, installedAt = 300L),
        )

        val initial = MetadataPluginOrderMerger.reconcile(installed, prefs.getOrder(), prefs.getDisabledIds())
        assertEquals(listOf("plugin.a", "plugin.b", "plugin.c"), initial.map { it.pluginId })
        assertTrue(initial[0].isActive)
        assertTrue(initial[1].isActive)
        assertFalse(initial[2].isActive)

        val moved = MetadataPluginOrderMerger.moveUp(initial, "plugin.b")
        prefs.setOrder(moved.map { it.pluginId })
        assertEquals(listOf("plugin.b", "plugin.a", "plugin.c"), prefs.getOrder())

        prefs.setDisabledIds(setOf("plugin.a"))
        val afterToggle = MetadataPluginOrderMerger.reconcile(installed, prefs.getOrder(), prefs.getDisabledIds())
        assertEquals(listOf("plugin.b", "plugin.a", "plugin.c"), afterToggle.map { it.pluginId })
        assertTrue(afterToggle[0].isActive)
        assertFalse(afterToggle[1].enabledInMetadata)
        assertFalse(afterToggle[1].isActive)

        prefs.removePlugin("plugin.a")
        assertFalse("plugin.a" in prefs.getOrder())
        assertFalse("plugin.a" in prefs.getDisabledIds())
    }

    @Test
    fun metadataPluginProvider_timeoutAndCrashIsolation_fallsThroughToNextPlugin(): Unit = runBlocking {
        val callOrder = CopyOnWriteArrayList<String>()
        val bridge = object : MetadataPluginBridge {
            override suspend fun listActivePlugins() = listOf(
                ActiveMetadataPlugin("broken.timeout", "Timeout Plugin"),
                ActiveMetadataPlugin("broken.crash", "Crash Plugin"),
                ActiveMetadataPlugin("good.meta", "Good Plugin"),
            )

            override suspend fun matchMetadata(
                pluginId: String,
                query: String,
                year: Int?,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ): List<PluginMetaCandidate> {
                callOrder += pluginId
                return when (pluginId) {
                    "broken.timeout" -> {
                        delay(5_000L) // Exceeds 120ms test timeout
                        emptyList()
                    }
                    "broken.crash" -> throw IllegalStateException("Simulated plugin crash")
                    "good.meta" -> listOf(
                        PluginMetaCandidate(
                            id = "gm-1",
                            kind = "movie",
                            title = "雾港",
                            originalTitle = "Fog Harbor",
                            year = 2025,
                            ids = PluginMetaIds(douban = "999"),
                        ),
                    )
                    else -> emptyList()
                }
            }

            override suspend fun metadataDetail(
                pluginId: String,
                id: String,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ): PluginMetaDetail = PluginMetaDetail(
                id = id,
                kind = "movie",
                title = "雾港",
                originalTitle = "Fog Harbor",
                year = 2025,
                overview = "孤立的插件详情",
                rating = PluginMetaRating(8.7f, "GoodPlugin"),
                genres = listOf("悬疑"),
                runtimeMin = 110,
                ids = PluginMetaIds(douban = "999"),
            )
        }

        val provider = MetadataPluginProvider(
            bridge = bridge,
            callTimeoutMs = 120L,
            backgroundMinSpacingMs = 0L,
        )
        val match = provider.matchWork(MatchQuery("雾港", "Fog Harbor", 2025), TitleKind.MOVIE)
        assertNotNull("Good plugin must succeed even after earlier plugin timeout and crash", match)
        assertEquals("good.meta", match!!.pluginId)
        assertEquals("meta:good.meta:movie:gm-1", match.titleKey)
        assertEquals(listOf("broken.timeout", "broken.crash", "good.meta"), callOrder)
    }

    @Test
    fun libraryScanner_priorityOrder_nfoAndHighConfTmdbSkipPlugins_elseRespectsOrderAndMergeRule(): Unit = runBlocking {
        // TMDB returns exact match for Interstellar (157336), 404/empty for Fog Harbor & Deep Space
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/3/configuration") -> MockResponse().setResponseCode(200)
                        .setBody("""{"images":{"secure_base_url":"https://image.tmdb.org/t/p/"}}""")
                    path.startsWith("/3/search/movie") && path.contains("Interstellar") -> MockResponse().setResponseCode(200)
                        .setBody("""{"results":[{"id":157336,"title":"星际穿越","original_title":"Interstellar","release_date":"2014-11-05","overview":"TMDB简介","vote_average":8.4,"vote_count":35000}]}""")
                    path.startsWith("/3/movie/157336") -> MockResponse().setResponseCode(200)
                        .setBody("""{"id":157336,"imdb_id":"tt0816692","title":"星际穿越","original_title":"Interstellar","release_date":"2014-11-05","overview":"TMDB简介","vote_average":8.4,"vote_count":35000,"runtime":169,"genres":[{"id":878,"name":"科幻"}],"poster_path":"/tmdb_interstellar.jpg","backdrop_path":"/tmdb_bg.jpg"}""")
                    path.startsWith("/3/search/movie") || path.startsWith("/3/search/tv") -> MockResponse().setResponseCode(200)
                        .setBody("""{"results":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val pluginCalls = CopyOnWriteArrayList<Pair<String, String>>()
        val prefs = InMemoryMetadataPluginPrefs(
            initialOrder = listOf("plugin.second", "plugin.first"),
            initialDisabled = setOf("plugin.disabled"),
        )
        val installedMeta = listOf(
            InstalledMetadataPluginInfo("plugin.disabled", "Disabled", true, false, 1L),
            InstalledMetadataPluginInfo("plugin.first", "First Plugin", true, false, 2L),
            InstalledMetadataPluginInfo("plugin.second", "Second Plugin", true, false, 3L),
        )

        val bridge = object : MetadataPluginBridge {
            override suspend fun listActivePlugins(): List<ActiveMetadataPlugin> =
                MetadataPluginOrderMerger.reconcile(installedMeta, prefs.getOrder(), prefs.getDisabledIds())
                    .filter { it.isActive }
                    .map { ActiveMetadataPlugin(it.pluginId, it.displayName) }

            override suspend fun matchMetadata(
                pluginId: String,
                query: String,
                year: Int?,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ): List<PluginMetaCandidate> {
                pluginCalls += pluginId to query
                return when {
                    pluginId == "plugin.second" && kind == TitleKind.MOVIE && query.contains("Interstellar") -> listOf(
                        PluginMetaCandidate(
                            id = "p2-interstellar",
                            kind = "movie",
                            title = "星际穿越",
                            originalTitle = "Interstellar",
                            year = 2014,
                            ids = PluginMetaIds(tmdb = "157336"),
                        ),
                    )
                    pluginId == "plugin.second" && kind == TitleKind.MOVIE && query.contains("Fog Harbor") -> listOf(
                        PluginMetaCandidate(
                            id = "p2-fog",
                            kind = "movie",
                            title = "雾港",
                            originalTitle = "Fog Harbor",
                            year = 2025,
                            ids = PluginMetaIds(douban = "555"),
                        ),
                    )
                    pluginId == "plugin.first" && kind == TitleKind.MOVIE && query.contains("Fog Harbor") -> listOf(
                        PluginMetaCandidate(
                            id = "p1-fog",
                            kind = "movie",
                            title = "雾港",
                            originalTitle = "Fog Harbor",
                            year = 2025,
                            ids = PluginMetaIds(douban = "555"),
                        ),
                    )
                    pluginId == "plugin.second" && kind == TitleKind.SERIES && query.contains("深空信号") -> listOf(
                        PluginMetaCandidate(
                            id = "p2-deepspace",
                            kind = "series",
                            title = "深空信号",
                            originalTitle = "Deep Space Signal",
                            year = 2024,
                            ids = PluginMetaIds(douban = "777"),
                        ),
                    )
                    else -> emptyList()
                }
            }

            override suspend fun metadataDetail(
                pluginId: String,
                id: String,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ): PluginMetaDetail = when (id) {
                "p2-interstellar" -> PluginMetaDetail(
                    id = id,
                    kind = "movie",
                    title = "星际穿越",
                    originalTitle = "Interstellar",
                    year = 2014,
                    overview = "插件补齐的简介",
                    rating = PluginMetaRating(9.4f, "Second"),
                    ids = PluginMetaIds(tmdb = "157336"),
                )
                "p2-deepspace" -> PluginMetaDetail(
                    id = id,
                    kind = "series",
                    title = "深空信号",
                    originalTitle = "Deep Space Signal",
                    year = 2024,
                    overview = "深空监听站剧集",
                    rating = PluginMetaRating(8.9f, "Second"),
                    people = listOf(PluginMetaPerson(name = "苏牧", role = "林舟")),
                    seasons = listOf(
                        PluginMetaSeason(
                            season = 1,
                            name = "第 1 季",
                            episodes = listOf(
                                PluginMetaEpisode(episode = 2, name = "静默轨道", overview = "第二集简介", airDate = "2024-05-19"),
                            ),
                        ),
                    ),
                )
                else -> PluginMetaDetail(
                    id = id,
                    kind = "movie",
                    title = "雾港",
                    originalTitle = "Fog Harbor",
                    year = 2025,
                    overview = "插件详情 ($pluginId)",
                    rating = PluginMetaRating(8.2f, pluginId),
                    ids = PluginMetaIds(douban = "555"),
                )
            }
        }

        val metaProvider = MetadataPluginProvider(bridge = bridge, backgroundMinSpacingMs = 0L)
        val scannerOnline = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(sidecarEnabled = true),
            tmdbProvider = newTmdbProvider(apiKey = FAKE_TMDB_KEY),
            metadataPluginProvider = metaProvider,
            clock = { 5_000_000L },
        )

        // Step 1: Online scan on local source:
        // - Interstellar (2014) -> TMDB >= 0.85 MUST skip metadata plugins!
        // - Fog Harbor (2025) -> TMDB misses -> falls back to plugin.second (ordered first) -> meta:plugin.second:movie:p2-fog
        // - 深空信号 S01E02 -> TMDB misses -> plugin.second matches series & writes seasons/episodes!
        val localDriver = fakeDriver(
            sourceId = LocalVideoSource.ID,
            sourceKind = SourceKind.LOCAL,
            videos = listOf(
                DiscoveredVideo("v1", "Interstellar.2014.1080p.mkv", 2_000_000L, 1_000L),
                DiscoveredVideo("v2", "Fog.Harbor.2025.1080p.mkv", 2_000_000L, 1_000L),
                DiscoveredVideo("v3", "深空信号.S01E02.1080p.mkv", 1_000_000L, 1_000L),
            ),
        )
        scannerOnline.scanSourceAndAwait(localDriver, fullRescan = true)

        // Assert TMDB >= 0.85 NEVER queried plugins for Interstellar!
        assertFalse(
            "TMDB high-confidence match (>= 0.85) must skip metadata plugins",
            pluginCalls.any { it.second.contains("Interstellar") },
        )
        // Assert disabled plugin was NEVER queried!
        assertFalse("Disabled plugin must never be called", pluginCalls.any { it.first == "plugin.disabled" })
        // Assert Settings priority order: plugin.second won Fog Harbor so plugin.first was NOT even called for it
        assertEquals(
            listOf("plugin.second" to "Fog Harbor", "plugin.second" to "深空信号"),
            pluginCalls,
        )

        val localInterstellar = db.libraryFiles().get(LocalVideoSource.ID, "v1")!!
        assertEquals("tmdb:movie:157336", localInterstellar.titleKey)
        assertEquals(MatchSource.TMDB.name, localInterstellar.matchSource)

        val localFog = db.libraryFiles().get(LocalVideoSource.ID, "v2")!!
        assertEquals("meta:plugin.second:movie:p2-fog", localFog.titleKey)
        assertEquals(MatchSource.PLUGIN.name, localFog.matchSource)

        val localEp = db.libraryFiles().get(LocalVideoSource.ID, "v3")!!
        assertEquals("meta:plugin.second:tv:p2-deepspace", localEp.titleKey)
        assertEquals(MatchSource.PLUGIN.name, localEp.matchSource)
        assertEquals(1, db.titles().listSeasons("meta:plugin.second:tv:p2-deepspace").size)
        val epMeta = db.titles().listEpisodes("meta:plugin.second:tv:p2-deepspace").single()
        assertEquals("静默轨道", epMeta.name)

        // Step 2: Offline TMDB (empty key) on WebDAV source:
        // - Interstellar (2014) matched by plugin.second WITH ids.tmdb = "157336" -> MUST merge into "tmdb:movie:157336"!
        // - Disable plugin.second so plugin.first matches Fog Harbor (2025) WITHOUT ids.tmdb ->
        //   MUST get "meta:plugin.first:movie:p1-fog" and MUST NOT merge with "meta:plugin.second:movie:p2-fog"!
        val scannerOffline = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(sidecarEnabled = true),
            tmdbProvider = newTmdbProvider(apiKey = ""),
            metadataPluginProvider = metaProvider,
            clock = { 5_100_000L },
        )
        val webdavInterstellarDriver = fakeDriver(
            sourceId = WebDavSource.ID,
            sourceKind = SourceKind.WEBDAV,
            videos = listOf(
                DiscoveredVideo("w1", "Interstellar.2014.2160p.mkv", 8_000_000L, 2_000L),
            ),
        )
        scannerOffline.scanSourceAndAwait(webdavInterstellarDriver, fullRescan = true)
        val webdavInterstellar = db.libraryFiles().get(WebDavSource.ID, "w1")!!
        assertEquals(
            "Plugin match with ids.tmdb MUST merge into tmdb:movie:157336",
            "tmdb:movie:157336",
            webdavInterstellar.titleKey,
        )
        assertEquals(MatchSource.PLUGIN.name, webdavInterstellar.matchSource)
        assertEquals(
            "Both local (TMDB) and WebDAV (plugin with ids.tmdb) files must share ONE merged work",
            2,
            db.libraryFiles().listActiveByTitleKey("tmdb:movie:157336").size,
        )

        // Now disable plugin.second so plugin.first handles Fog Harbor on WebDAV without ids.tmdb
        prefs.setDisabledIds(setOf("plugin.disabled", "plugin.second"))
        val webdavFogDriver = fakeDriver(
            sourceId = "webdav:other",
            sourceKind = SourceKind.WEBDAV,
            videos = listOf(
                DiscoveredVideo("w2", "Fog.Harbor.2025.2160p.mkv", 8_000_000L, 2_000L),
            ),
        )
        scannerOffline.scanSourceAndAwait(webdavFogDriver, fullRescan = true)
        val webdavFog = db.libraryFiles().get("webdav:other", "w2")!!
        assertEquals("meta:plugin.first:movie:p1-fog", webdavFog.titleKey)
        assertTrue(
            "Non-TMDB plugin matches with identical title+year MUST NOT merge across plugins",
            webdavFog.titleKey != localFog.titleKey,
        )
    }

    @Test
    fun libraryScanner_playbackPauseGate_blocksMetadataPluginCallsUntilResumed(): Unit = runBlocking {
        val pluginInvocations = AtomicInteger(0)
        val resumedLatch = CountDownLatch(1)
        val bridge = object : MetadataPluginBridge {
            override suspend fun listActivePlugins() = listOf(ActiveMetadataPlugin("p.gate", "Gate Plugin"))
            override suspend fun matchMetadata(
                pluginId: String,
                query: String,
                year: Int?,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ): List<PluginMetaCandidate> {
                pluginInvocations.incrementAndGet()
                resumedLatch.countDown()
                return listOf(
                    PluginMetaCandidate(id = "g1", kind = "movie", title = "雾港", year = 2025),
                )
            }

            override suspend fun metadataDetail(
                pluginId: String,
                id: String,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ): PluginMetaDetail = PluginMetaDetail(id = id, kind = "movie", title = "雾港", year = 2025)
        }

        val scanner = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(sidecarEnabled = false),
            tmdbProvider = newTmdbProvider(apiKey = ""),
            metadataPluginProvider = MetadataPluginProvider(bridge = bridge, backgroundMinSpacingMs = 0L),
            clock = { 5_000_000L },
        )

        LibraryScanner.setPlaybackActive(true)
        val driver = fakeDriver(
            sourceId = LocalVideoSource.ID,
            sourceKind = SourceKind.LOCAL,
            videos = listOf(DiscoveredVideo("v-gate", "雾港.2025.1080p.mkv", 1_000_000L, 1_000L)),
        )
        val job = async(Dispatchers.IO) { scanner.scanSourceAndAwait(driver, fullRescan = true) }

        delay(200L)
        assertEquals("No metadata plugin call may start while playback is active", 0, pluginInvocations.get())

        LibraryScanner.setPlaybackActive(false)
        assertTrue("Metadata plugin call must resume after playback ends", resumedLatch.await(5, TimeUnit.SECONDS))
        val res = job.await()
        assertTrue(res.completed)
        assertEquals(1, pluginInvocations.get())
        assertEquals("meta:p.gate:movie:g1", db.libraryFiles().get(LocalVideoSource.ID, "v-gate")?.titleKey)
    }

    @Test
    fun fixMatch_combinedSearch_tmdbFirst_dedupsTmdbKey_offlineFallback_andAtomicApplyUndo(): Unit = runBlocking {
        // TMDB returns 157336 (Interstellar)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/3/configuration") -> MockResponse().setResponseCode(200)
                        .setBody("""{"images":{"secure_base_url":"https://image.tmdb.org/t/p/"}}""")
                    path.startsWith("/3/search/movie") -> MockResponse().setResponseCode(200)
                        .setBody("""{"results":[{"id":157336,"title":"星际穿越","original_title":"Interstellar","release_date":"2014-11-05","overview":"TMDB版","vote_average":8.4,"vote_count":35000}]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val bridge = object : MetadataPluginBridge {
            override suspend fun listActivePlugins() = listOf(
                ActiveMetadataPlugin("com.example.douban", "豆瓣资料"),
            )

            override suspend fun matchMetadata(
                pluginId: String,
                query: String,
                year: Int?,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ): List<PluginMetaCandidate> = listOf(
                // Duplicate TMDB ID -> MUST be deduplicated against TMDB's result!
                PluginMetaCandidate(
                    id = "db-157336",
                    kind = "movie",
                    title = "星际穿越（豆瓣）",
                    year = 2014,
                    ids = PluginMetaIds(tmdb = "157336", douban = "1889243"),
                ),
                // Unique non-TMDB candidate -> MUST appear AFTER TMDB candidate!
                PluginMetaCandidate(
                    id = "db-fog",
                    kind = "movie",
                    title = "雾港",
                    originalTitle = "Fog Harbor",
                    year = 2025,
                    overview = "豆瓣独有条目",
                    ids = PluginMetaIds(douban = "9900001"),
                ),
            )

            override suspend fun metadataDetail(
                pluginId: String,
                id: String,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ): PluginMetaDetail = PluginMetaDetail(
                id = id,
                kind = "movie",
                title = "雾港",
                originalTitle = "Fog Harbor",
                year = 2025,
                overview = "豆瓣完整简介",
                rating = PluginMetaRating(8.8f, "豆瓣"),
                genres = listOf("剧情", "悬疑"),
                runtimeMin = 114,
                people = listOf(PluginMetaPerson(name = "陈默", job = "Director")),
                ids = PluginMetaIds(douban = "9900001"),
            )
        }

        val metaProvider = MetadataPluginProvider(bridge = bridge, backgroundMinSpacingMs = 0L)

        // 1. Online TMDB + metadata plugin: TMDB first, overlapping tmdb:157336 deduplicated, plugin candidate appended
        val managerOnline = LibraryFixMatchManager(
            database = db,
            tmdbProvider = newTmdbProvider(apiKey = FAKE_TMDB_KEY),
            metadataPluginProvider = metaProvider,
            ioDispatcher = Dispatchers.IO,
            clock = { 6_000_000L },
        )
        val onlineSearch = managerOnline.searchCandidates("雾港", TitleKind.MOVIE) as FixMatchSearchResult.Success
        assertEquals(2, onlineSearch.candidates.size)
        assertEquals("tmdb:movie:157336", onlineSearch.candidates[0].titleKey)
        assertFalse(onlineSearch.candidates[0].isFromPlugin)
        assertEquals("meta:com.example.douban:movie:db-fog", onlineSearch.candidates[1].titleKey)
        assertTrue(onlineSearch.candidates[1].isFromPlugin)
        assertEquals("豆瓣资料", onlineSearch.candidates[1].pluginName)

        // 2. TMDB offline / key-missing: metadata plugin candidates STILL returned as Success!
        val managerOffline = LibraryFixMatchManager(
            database = db,
            tmdbProvider = newTmdbProvider(apiKey = ""),
            metadataPluginProvider = metaProvider,
            ioDispatcher = Dispatchers.IO,
            clock = { 6_000_000L },
        )
        val offlineSearch = managerOffline.searchCandidates("雾港", TitleKind.MOVIE) as FixMatchSearchResult.Success
        assertEquals(2, offlineSearch.candidates.size)
        assertEquals("tmdb:movie:157336", offlineSearch.candidates[0].titleKey)
        assertEquals("meta:com.example.douban:movie:db-fog", offlineSearch.candidates[1].titleKey)

        // 3. Apply plugin candidate + preserve WatchProgress + Undo atomically
        val originalFile = LibraryFileEntity(
            sourceId = LocalVideoSource.ID,
            itemId = "v-fix",
            folderPath = "/Movies",
            fileName = "Unknown.2025.mkv",
            sizeBytes = 1_500_000L,
            modifiedAt = 1_000L,
            parsedTitle = "Unknown",
            parsedYear = 2025,
            guessKind = GuessKind.MOVIE.name,
            titleKey = "file:local:v-fix",
            matchState = MatchState.UNMATCHED.name,
            matchSource = MatchSource.NONE.name,
            confidence = 0f,
            locked = false,
            firstSeenAt = 1_000L,
            lastSeenAt = 1_000L,
        )
        db.libraryFiles().upsertAll(listOf(originalFile))
        db.progress().upsert(
            WatchProgress(
                sourceId = LocalVideoSource.ID,
                itemId = "v-fix",
                positionMs = 420_000L,
                durationMs = 3_600_000L,
                title = "Unknown",
                updatedAt = 2_000L,
            ),
        )
        db.titlePrefs().upsert(TitlePrefsEntity(titleKey = "file:local:v-fix", favoriteAt = 3_000L))

        val pluginCandidate = onlineSearch.candidates[1]
        val applied = managerOffline.applyMatch(originalFile, pluginCandidate, applyToSiblings = false)
            as FixMatchApplyResult.Applied
        assertEquals("meta:com.example.douban:movie:db-fog", applied.newTitleKey)

        val updatedFile = db.libraryFiles().get(LocalVideoSource.ID, "v-fix")!!
        assertEquals("meta:com.example.douban:movie:db-fog", updatedFile.titleKey)
        assertTrue(updatedFile.locked)
        assertEquals(MatchSource.USER.name, updatedFile.matchSource)

        val newTitle = db.titles().get("meta:com.example.douban:movie:db-fog")!!
        assertEquals("雾港", newTitle.title)
        assertEquals("豆瓣资料", MetadataPluginProvider.decodeProviderDisplayName(newTitle.provider))
        assertEquals(1, db.titles().listPeople("meta:com.example.douban:movie:db-fog").size)
        // Favorite preference migrated and watch progress untouched
        assertEquals(3_000L, db.titlePrefs().get("meta:com.example.douban:movie:db-fog")?.favoriteAt)
        assertEquals(420_000L, db.progress().get(LocalVideoSource.ID, "v-fix")?.positionMs)

        // Undo restores original file & title_prefs cleanly
        managerOffline.undo(applied.undoToken)
        val restoredFile = db.libraryFiles().get(LocalVideoSource.ID, "v-fix")!!
        assertEquals("file:local:v-fix", restoredFile.titleKey)
        assertFalse(restoredFile.locked)
        assertEquals(MatchState.UNMATCHED.name, restoredFile.matchState)
        assertNull(db.titles().get("meta:com.example.douban:movie:db-fog"))
        assertEquals(3_000L, db.titlePrefs().get("file:local:v-fix")?.favoriteAt)
        assertEquals(420_000L, db.progress().get(LocalVideoSource.ID, "v-fix")?.positionMs)
    }

    companion object {
        private const val FAKE_TMDB_KEY = "test-tmdb-key-not-real-p7"
    }
}
