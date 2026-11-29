package com.limelight.local.library

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.SourceKind
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WatchProgress
import com.limelight.local.media.WebDavSource
import com.limelight.local.plugin.InMemoryPluginStore
import com.limelight.local.plugin.PackageManagerAndMigrationTest
import com.limelight.local.plugin.PluginMetaCandidate
import com.limelight.local.plugin.PluginMetaDetail
import com.limelight.local.plugin.PluginMetaEpisode
import com.limelight.local.plugin.PluginMetaIds
import com.limelight.local.plugin.PluginMetaPerson
import com.limelight.local.plugin.PluginMetaRating
import com.limelight.local.plugin.PluginMetaSeason
import com.limelight.local.plugin.PluginPackageManager
import com.limelight.local.plugin.PluginProtocolMapper
import com.limelight.local.plugin.SoftwareAesSecretBox
import com.limelight.local.wall.PluginHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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

    @Test
    fun scannerMerge_pluginWithIdsTmdb_onlyBackfillsMissingFields_neverOverwritesTmdbOrPeople(): Unit = runBlocking {
        // TMDB populates Interstellar (157336) with TMDB overview, rating, runtime, genres, people (imdbId intentionally null to verify backfill!)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/3/configuration") -> MockResponse().setResponseCode(200)
                        .setBody("""{"images":{"secure_base_url":"https://image.tmdb.org/t/p/"}}""")
                    path.startsWith("/3/search/movie") -> MockResponse().setResponseCode(200)
                        .setBody("""{"results":[{"id":157336,"title":"星际穿越","original_title":"Interstellar","release_date":"2014-11-05","overview":"TMDB官方简介","vote_average":8.4,"vote_count":35000}]}""")
                    path.startsWith("/3/movie/157336") -> MockResponse().setResponseCode(200)
                        .setBody(
                            """
                            {
                              "id": 157336,
                              "title": "星际穿越",
                              "original_title": "Interstellar",
                              "release_date": "2014-11-05",
                              "overview": "TMDB官方简介",
                              "vote_average": 8.4,
                              "vote_count": 35000,
                              "runtime": 169,
                              "genres": [{"id": 878, "name": "科幻"}],
                              "poster_path": "/tmdb_poster.jpg",
                              "backdrop_path": "/tmdb_bg.jpg",
                              "credits": {
                                "crew": [{"id": 1, "name": "克里斯托弗·诺兰", "job": "Director"}],
                                "cast": [{"id": 2, "name": "马修·麦康纳", "character": "库珀", "order": 0}]
                              }
                            }
                            """.trimIndent(),
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val bridge = object : MetadataPluginBridge {
            override suspend fun listActivePlugins() = listOf(ActiveMetadataPlugin("com.example.plug", "插件A"))
            override suspend fun matchMetadata(
                pluginId: String,
                query: String,
                year: Int?,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ) = listOf(
                PluginMetaCandidate(
                    id = "plug-157336",
                    kind = "movie",
                    title = "插件标题",
                    originalTitle = "Interstellar",
                    year = 2014,
                    ids = PluginMetaIds(tmdb = "157336", imdb = "tt0816692"),
                ),
            )

            override suspend fun metadataDetail(
                pluginId: String,
                id: String,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ) = PluginMetaDetail(
                id = id,
                kind = "movie",
                title = "插件篡改标题",
                originalTitle = "Interstellar",
                year = 2014,
                overview = "插件篡改简介",
                rating = PluginMetaRating(9.9f, "插件A"),
                genres = listOf("喜剧", "动画"),
                runtimeMin = 999,
                people = listOf(PluginMetaPerson(name = "冒名演员", role = "反派")),
                ids = PluginMetaIds(tmdb = "157336", imdb = "tt0816692"),
            )
        }

        // Step 1: Online TMDB scan creates authoritative TMDB row + people
        val scannerOnline = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(sidecarEnabled = false),
            tmdbProvider = newTmdbProvider(apiKey = FAKE_TMDB_KEY),
            metadataPluginProvider = MetadataPluginProvider(bridge = bridge, backgroundMinSpacingMs = 0L),
            clock = { 5_000_000L },
        )
        scannerOnline.scanSourceAndAwait(
            fakeDriver(
                LocalVideoSource.ID,
                SourceKind.LOCAL,
                listOf(DiscoveredVideo("v1", "Interstellar.2014.1080p.mkv", 2_000_000L, 1_000L)),
            ),
            fullRescan = true,
        )

        // Step 2: Offline TMDB scan on WebDAV matches same movie via plugin ids.tmdb=157336
        val scannerOffline = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(sidecarEnabled = false),
            tmdbProvider = newTmdbProvider(apiKey = ""),
            metadataPluginProvider = MetadataPluginProvider(bridge = bridge, backgroundMinSpacingMs = 0L),
            clock = { 5_500_000L },
        )
        scannerOffline.scanSourceAndAwait(
            fakeDriver(
                WebDavSource.ID,
                SourceKind.WEBDAV,
                listOf(DiscoveredVideo("w1", "Interstellar.2014.2160p.mkv", 8_000_000L, 2_000L)),
            ),
            fullRescan = true,
        )

        // Assert merged into ONE work, TMDB fields & people untouched, missing imdbId backfilled!
        assertEquals(2, db.libraryFiles().listActiveByTitleKey("tmdb:movie:157336").size)
        val title = db.titles().get("tmdb:movie:157336")!!
        assertEquals(TmdbProvider.PROVIDER_TMDB, title.provider)
        assertEquals("星际穿越", title.title)
        assertEquals("TMDB官方简介", title.overview)
        assertEquals(8.4f, title.rating ?: 0f, 0.01f)
        assertEquals(169, title.runtimeMin)
        assertEquals("""["科幻"]""", title.genres)
        assertEquals("tt0816692", title.imdbId)

        val people = db.titles().listPeople("tmdb:movie:157336")
        assertEquals(
            "Existing TMDB people must NOT be overwritten by plugin merge",
            listOf("克里斯托弗·诺兰", "马修·麦康纳"),
            people.map { it.name },
        )

        // Step 3: Verify oversized payload written defensively through buildMergedTitleEntity + Room stays queryable
        val hugeDetail = PluginMetaDetail(
            id = "huge-1",
            kind = "movie",
            title = "X".repeat(1_000),
            overview = "Z".repeat(2_500_000),
            genres = (1..50).map { "G$it" },
            people = (1..3_000).map { PluginMetaPerson(name = "P$it", role = "R".repeat(900)) },
        )
        val safeTitle = MetadataPluginProvider.buildMergedTitleEntity(
            titleKey = "meta:p:movie:huge-1",
            kind = TitleKind.MOVIE,
            pluginId = "p",
            pluginName = "P",
            detail = hugeDetail,
            language = "zh-CN",
            nfo = null,
            sidecarPosterUrl = null,
            sidecarBackdropUrl = null,
            fileAddedAt = 1_000L,
            nowMs = 1_000L,
            existing = null,
        )
        val safePeople = MetadataPluginProvider.buildPeopleEntities("meta:p:movie:huge-1", "p", hugeDetail, null)
        db.titles().upsertAll(listOf(safeTitle))
        db.titles().replacePeople("meta:p:movie:huge-1", safePeople)
        val queried = db.titles().get("meta:p:movie:huge-1")!!
        assertEquals(PluginProtocolMapper.MAX_META_TITLE_LEN, queried.title.length)
        assertEquals(PluginProtocolMapper.MAX_META_OVERVIEW_LEN, queried.overview!!.length)
        assertEquals(PluginProtocolMapper.MAX_META_PEOPLE, db.titles().listPeople("meta:p:movie:huge-1").size)
    }

    @Test
    fun scannerCircuitBreaker_andMissFailureCache_skipBrokenOrMissedPluginsOnIncrementalScans(): Unit = runBlocking {
        val nowMs = AtomicLong(10_000_000L)
        val brokenCalls = AtomicInteger(0)
        val goodCalls = AtomicInteger(0)
        val missCalls = AtomicInteger(0)
        val lookupCache = InMemoryMetadataPluginLookupCache()

        // Part A: Circuit breaker trips broken.plugin after 3 consecutive failures in one scan
        val breakerBridge = object : MetadataPluginBridge {
            override suspend fun listActivePlugins() = listOf(
                ActiveMetadataPlugin("broken.plugin", "Broken"),
                ActiveMetadataPlugin("good.plugin", "Good"),
            )

            override suspend fun matchMetadata(
                pluginId: String,
                query: String,
                year: Int?,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ): List<PluginMetaCandidate> {
                if (pluginId == "broken.plugin") {
                    brokenCalls.incrementAndGet()
                    throw RuntimeException("timeout/500")
                }
                goodCalls.incrementAndGet()
                return listOf(PluginMetaCandidate(id = "ok-${query.hashCode()}", kind = "movie", title = query, year = year))
            }

            override suspend fun metadataDetail(
                pluginId: String,
                id: String,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ) = PluginMetaDetail(id = id, kind = "movie", title = "Matched $id", year = 2025)
        }

        val scannerA = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(sidecarEnabled = false),
            tmdbProvider = newTmdbProvider(apiKey = ""),
            metadataPluginProvider = MetadataPluginProvider(
                bridge = breakerBridge,
                backgroundMinSpacingMs = 0L,
                clock = { nowMs.get() },
                lookupCache = lookupCache,
                circuitBreakerThreshold = 3,
            ),
            clock = { nowMs.get() },
        )
        val fiveMovies = (1..5).map { i ->
            DiscoveredVideo("cb-$i", "BreakerFilm$i.2025.1080p.mkv", 1_000_000L, 1_000L)
        }
        scannerA.scanSourceAndAwait(fakeDriver(LocalVideoSource.ID, SourceKind.LOCAL, fiveMovies), fullRescan = true)
        assertEquals("Broken plugin must trip circuit breaker after 3 consecutive failures", 3, brokenCalls.get())
        assertEquals("Healthy fallback plugin must still match all 5 movies", 5, goodCalls.get())

        // Part B: 24h miss cache skips unchanged PENDING file on subsequent incremental scans until TTL expires or file changes
        val missBridge = object : MetadataPluginBridge {
            override suspend fun listActivePlugins() = listOf(ActiveMetadataPlugin("miss.plugin", "Miss"))
            override suspend fun matchMetadata(
                pluginId: String,
                query: String,
                year: Int?,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ): List<PluginMetaCandidate> {
                missCalls.incrementAndGet()
                return emptyList()
            }

            override suspend fun metadataDetail(
                pluginId: String,
                id: String,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ) = throw UnsupportedOperationException()
        }
        val scannerB = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(sidecarEnabled = false),
            tmdbProvider = newTmdbProvider(apiKey = ""),
            metadataPluginProvider = MetadataPluginProvider(
                bridge = missBridge,
                backgroundMinSpacingMs = 0L,
                clock = { nowMs.get() },
                lookupCache = lookupCache,
            ),
            clock = { nowMs.get() },
        )
        val missVideo = listOf(DiscoveredVideo("m1", "UnknownIndieFilm.2025.1080p.mkv", 500_000L, 1_000L, etag = "e1"))
        scannerB.scanSourceAndAwait(fakeDriver(WebDavSource.ID, SourceKind.WEBDAV, missVideo), fullRescan = false)
        assertEquals(1, missCalls.get())

        // 1 hour later, unchanged file -> incremental scan MUST NOT call plugin again
        nowMs.addAndGet(60L * 60L * 1000L)
        scannerB.scanSourceAndAwait(fakeDriver(WebDavSource.ID, SourceKind.WEBDAV, missVideo), fullRescan = false)
        assertEquals("24h miss cache must prevent duplicate incremental plugin call", 1, missCalls.get())

        // 24 hours later -> TTL expired -> incremental scan retries plugin
        nowMs.addAndGet(24L * 60L * 60L * 1000L)
        scannerB.scanSourceAndAwait(fakeDriver(WebDavSource.ID, SourceKind.WEBDAV, missVideo), fullRescan = false)
        assertEquals("Expired 24h miss cache must allow retry", 2, missCalls.get())
    }

    @Test
    fun metadataPluginProvider_discardsDetailWithMismatchedIdOrKind(): Unit = runBlocking {
        var returnWrongKind = false
        val bridge = object : MetadataPluginBridge {
            override suspend fun listActivePlugins() = listOf(ActiveMetadataPlugin("com.bad.mismatch", "Mismatch"))
            override suspend fun matchMetadata(
                pluginId: String,
                query: String,
                year: Int?,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ) = listOf(PluginMetaCandidate(id = "expected-id", kind = "movie", title = "雾港", year = 2025))

            override suspend fun metadataDetail(
                pluginId: String,
                id: String,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ) = if (returnWrongKind) {
                PluginMetaDetail(id = "expected-id", kind = "series", title = "雾港", year = 2025)
            } else {
                PluginMetaDetail(id = "other-id", kind = "movie", title = "雾港", year = 2025)
            }
        }
        val provider = MetadataPluginProvider(bridge = bridge, backgroundMinSpacingMs = 0L)

        // Wrong ID discarded in both matchWork and fetchDetailForFixMatch
        assertNull(provider.matchWork(MatchQuery("雾港", null, 2025), TitleKind.MOVIE, bypassLookupCache = true))
        assertNull(provider.fetchDetailForFixMatch("com.bad.mismatch", "expected-id", TitleKind.MOVIE))

        // Wrong kind discarded in both matchWork and fetchDetailForFixMatch
        returnWrongKind = true
        assertNull(provider.matchWork(MatchQuery("雾港", null, 2025), TitleKind.MOVIE, bypassLookupCache = true))
        assertNull(provider.fetchDetailForFixMatch("com.bad.mismatch", "expected-id", TitleKind.MOVIE))
    }

    @Test
    fun fixMatchSearchFlow_emitsTmdbImmediately_andAppendsParallelPluginsWithinBudget(): Unit = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/3/configuration") -> MockResponse().setResponseCode(200)
                        .setBody("""{"images":{"secure_base_url":"https://image.tmdb.org/t/p/"}}""")
                    path.startsWith("/3/search/movie") -> MockResponse().setResponseCode(200)
                        .setBody("""{"results":[{"id":157336,"title":"星际穿越","original_title":"Interstellar","release_date":"2014-11-05"}]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val bridge = object : MetadataPluginBridge {
            override suspend fun listActivePlugins() = listOf(
                ActiveMetadataPlugin("p.slow", "Slow Plugin"),
                ActiveMetadataPlugin("p.fast", "Fast Plugin"),
            )

            override suspend fun matchMetadata(
                pluginId: String,
                query: String,
                year: Int?,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ): List<PluginMetaCandidate> = if (pluginId == "p.slow") {
                delay(5_000L) // Exceeds 300ms total budget
                listOf(PluginMetaCandidate(id = "slow-1", kind = "movie", title = "Too Late", year = 2025))
            } else {
                delay(80L) // Arrives AFTER TMDB, well within 300ms budget
                listOf(PluginMetaCandidate(id = "fast-1", kind = "movie", title = "Fast Plugin Result", year = 2025))
            }

            override suspend fun metadataDetail(
                pluginId: String,
                id: String,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ) = PluginMetaDetail(id = id, kind = "movie", title = "Detail", year = 2025)
        }

        val manager = LibraryFixMatchManager(
            database = db,
            tmdbProvider = newTmdbProvider(apiKey = FAKE_TMDB_KEY),
            metadataPluginProvider = MetadataPluginProvider(bridge = bridge, backgroundMinSpacingMs = 0L),
            ioDispatcher = Dispatchers.IO,
            clock = { 6_000_000L },
        )

        val t0 = System.nanoTime()
        val emissionTimesMs = ArrayList<Long>()
        val emissions = ArrayList<FixMatchSearchResult>()
        manager.searchCandidatesFlow("星际穿越", TitleKind.MOVIE, totalPluginBudgetMs = 300L).collect { res ->
            emissionTimesMs += (System.nanoTime() - t0) / 1_000_000L
            emissions += res
        }
        val totalMs = (System.nanoTime() - t0) / 1_000_000L

        assertTrue("Should emit TMDB immediately, append fast plugin, then clear pluginsPending", emissions.size >= 2)
        val firstRes = emissions[0] as FixMatchSearchResult.Success
        val finalRes = emissions.last() as FixMatchSearchResult.Success
        assertTrue("First emission should mark pluginsPending=true while plugins are still in flight", firstRes.pluginsPending)
        assertFalse("Final emission must clear pluginsPending=false", finalRes.pluginsPending)
        assertEquals(listOf("tmdb:movie:157336"), firstRes.candidates.map { it.titleKey })
        assertEquals(listOf("tmdb:movie:157336", "meta:p.fast:movie:fast-1"), finalRes.candidates.map { it.titleKey })
        assertTrue(
            "First emission (TMDB) must arrive before slow plugin timeout (t0=${emissionTimesMs[0]}ms)",
            emissionTimesMs[0] < 200L,
        )
        assertTrue(
            "Total search must respect 300ms plugin budget instead of waiting 5s for slow plugin (total=${totalMs}ms)",
            totalMs < 1_500L,
        )
    }

    @Test
    fun roomLookupCache_singletonDeletesLegacySharedPrefsCache() {
        val legacy = app.getSharedPreferences(RoomMetadataPluginLookupCache.LEGACY_PREFS_NAME, android.content.Context.MODE_PRIVATE)
        legacy.edit().putString("entries", "x".repeat(1024)).commit()
        val prefsFile = java.io.File(app.applicationInfo.dataDir, "shared_prefs/${RoomMetadataPluginLookupCache.LEGACY_PREFS_NAME}.xml")
        assertTrue("legacy prefs file must exist before cleanup", prefsFile.exists())
        RoomMetadataPluginLookupCache.resetSingletonForTest()
        try {
            RoomMetadataPluginLookupCache.get(app)
            val deadline = System.currentTimeMillis() + 5_000L
            while (prefsFile.exists() && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertFalse("legacy SharedPreferences cache must be deleted", prefsFile.exists())
        } finally {
            RoomMetadataPluginLookupCache.resetSingletonForTest()
        }
    }

    @Test
    fun roomLookupCache_persistsAcrossInstances_andHandlesSingleSharedSingleton() {
        val now = 10_000_000L

        RoomMetadataPluginLookupCache(db, clock = { now }).use { writer ->
            writer.recordMiss("com.plug.a", "fp-miss-1", now)
            writer.recordFailure("com.plug.a", "fp-fail-1", now)
            assertFalse(writer.recordPluginFailure("com.plug.b", now, tripThreshold = 2))
            assertTrue(writer.recordPluginFailure("com.plug.b", now, tripThreshold = 2))
            writer.flush()
        }

        // Reload in a brand-new RoomMetadataPluginLookupCache simulating full process restart
        RoomMetadataPluginLookupCache(db, clock = { now + 1_000L }).use { reloaded ->
            assertTrue("Persisted miss must survive restart", reloaded.shouldSkip("com.plug.a", "fp-miss-1", now + 1_000L))
            assertTrue("Persisted failure must survive restart", reloaded.shouldSkip("com.plug.a", "fp-fail-1", now + 1_000L))
            assertTrue("Persisted cross-scan plugin backoff must survive restart", reloaded.isPluginBackedOff("com.plug.b", now + 1_000L))
            assertFalse("Backoff must expire after 10 min", reloaded.isPluginBackedOff("com.plug.b", now + 10L * 60_000L + 1L))
        }

        // Single shared repository singleton across PluginHost / LibraryScanner / WallModel (`P7 R3 #4`)
        RoomMetadataPluginLookupCache.resetSingletonForTest()
        try {
            val s1 = RoomMetadataPluginLookupCache.get(app)
            val s2 = RoomMetadataPluginLookupCache.get(app)
            assertTrue("RoomMetadataPluginLookupCache.get(app) must return the exact same singleton", s1 === s2)
            s1.recordFailure("com.plug.shared", "fp-shared", now)
            s1.recordPluginFailure("com.plug.shared", now, tripThreshold = 1)
            s1.flush()
            assertTrue(s2.shouldSkip("com.plug.shared", "fp-shared", now))
            assertTrue(s2.isPluginBackedOff("com.plug.shared", now))

            // Invalidation via shared singleton clears both in-memory & Room without racing separate instances
            s2.invalidatePlugin("com.plug.shared")
            s2.flush()
            assertFalse(s1.shouldSkip("com.plug.shared", "fp-shared", now))
            assertFalse(s1.isPluginBackedOff("com.plug.shared", now))
        } finally {
            RoomMetadataPluginLookupCache.resetSingletonForTest()
        }
    }

    @Test
    fun scannerCrossScanBackoff_skipsBrokenPluginWithZeroCallsOnScans2And3_escalates10m1h6h_andRecoversOnSuccess(): Unit = runBlocking {
        val nowMs = AtomicLong(20_000_000L)
        val broken = AtomicBoolean(true)
        val calls = AtomicInteger(0)

        val bridge = object : MetadataPluginBridge {
            override suspend fun listActivePlugins() = listOf(ActiveMetadataPlugin("com.plug.flaky", "不稳定插件"))
            override suspend fun matchMetadata(
                pluginId: String,
                query: String,
                year: Int?,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ): List<PluginMetaCandidate> {
                calls.incrementAndGet()
                if (broken.get()) throw RuntimeException("simulated persistent outage")
                return listOf(PluginMetaCandidate(id = "ok-$query", kind = "movie", title = query, year = year))
            }

            override suspend fun metadataDetail(
                pluginId: String,
                id: String,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ) = PluginMetaDetail(id = id, kind = "movie", title = id.removePrefix("ok-"), year = 2025)
        }

        val videos = (1..5).map { i ->
            DiscoveredVideo("v$i", "OutageMovie$i.2025.mkv", 1_000_000L + i, 1_000L)
        }

        suspend fun runScanWithFreshCache() {
            // Recreate RoomMetadataPluginLookupCache each scan to prove cross-process Room persistence too!
            RoomMetadataPluginLookupCache(db, clock = { nowMs.get() }).use { cache ->
                val scanner = LibraryScanner(
                    database = db,
                    prefs = InMemoryLibraryScanPrefs(sidecarEnabled = false),
                    tmdbProvider = newTmdbProvider(apiKey = ""),
                    metadataPluginProvider = MetadataPluginProvider(
                        bridge = bridge,
                        backgroundMinSpacingMs = 0L,
                        clock = { nowMs.get() },
                        lookupCache = cache,
                        circuitBreakerThreshold = 3,
                    ),
                    clock = { nowMs.get() },
                )
                scanner.scanSourceAndAwait(fakeDriver(LocalVideoSource.ID, SourceKind.LOCAL, videos), fullRescan = false)
            }
        }

        // Scan 1: hits threshold (3 failures), trips 10-min cross-scan backoff, skips files 4 & 5
        runScanWithFreshCache()
        assertEquals("Scan 1 must trip after 3 consecutive failures", 3, calls.get())

        // Scan 2 (+2 min): 0 calls (even for skipped files 4 & 5 and after recreating cache!)
        nowMs.addAndGet(2L * 60_000L)
        calls.set(0)
        runScanWithFreshCache()
        assertEquals("Scan 2 inside 10m backoff must make 0 plugin calls", 0, calls.get())

        // Scan 3 (+5 min): still 0 calls
        nowMs.addAndGet(3L * 60_000L)
        calls.set(0)
        runScanWithFreshCache()
        assertEquals("Scan 3 inside 10m backoff must make 0 plugin calls", 0, calls.get())

        // Scan 4 (+10 min total + 1s): backoff expired, probes once, fails -> escalates to 1h backoff!
        nowMs.addAndGet(5L * 60_000L + 1_000L)
        calls.set(0)
        runScanWithFreshCache()
        assertEquals("Scan 4 after 10m expiry probes once then escalates to 1h", 1, calls.get())

        // Scan 5 (+30 min): inside 1h backoff -> 0 calls
        nowMs.addAndGet(30L * 60_000L)
        calls.set(0)
        runScanWithFreshCache()
        assertEquals("Scan 5 inside 1h backoff must make 0 calls", 0, calls.get())

        // Scan 6 (+31 min -> > 1h): probes once, fails -> escalates to 6h backoff!
        nowMs.addAndGet(31L * 60_000L)
        calls.set(0)
        runScanWithFreshCache()
        assertEquals("Scan 6 after 1h expiry probes once then escalates to 6h", 1, calls.get())

        // Inside 6h backoff (+3h): 0 calls
        nowMs.addAndGet(3L * 60L * 60_000L)
        calls.set(0)
        runScanWithFreshCache()
        assertEquals("Scan inside 6h backoff must make 0 calls", 0, calls.get())

        // Backoff expires (+3h + 1m -> > 6h) and plugin recovers -> all 5 files match and backoff resets!
        broken.set(false)
        nowMs.addAndGet(3L * 60L * 60_000L + 60_000L)
        calls.set(0)
        runScanWithFreshCache()
        assertTrue("Recovered plugin should be called after 6h backoff expires", calls.get() >= 5)
        for (i in 1..5) {
            val row = db.libraryFiles().get(LocalVideoSource.ID, "v$i")!!
            assertEquals(MatchState.MATCHED.name, row.matchState)
            assertEquals(MatchSource.PLUGIN.name, row.matchSource)
        }
        RoomMetadataPluginLookupCache(db, clock = { nowMs.get() }).use { verifyCache ->
            assertFalse("Successful call must clear cross-scan backoff", verifyCache.isPluginBackedOff("com.plug.flaky", nowMs.get()))
        }
    }

    @Test
    fun pluginLifecycleEvents_upgradeConfigEditReenableAndReorder_clearFailureCacheAndBackoff(): Unit = runBlocking {
        val now = 30_000_000L
        val cache = RoomMetadataPluginLookupCache(db, clock = { now })

        val rootDir = Files.createTempDirectory("d3-p7-r2-invalidate").toFile()
        val store = InMemoryPluginStore()
        val mgr = PluginPackageManager(
            rootDir = rootDir,
            store = store,
            secretBox = SoftwareAesSecretBox(),
            onPluginStateInvalidated = { pid -> cache.invalidatePlugin(pid) },
        )

        fun seedFailureAndBackoff(pid: String) {
            cache.recordFailure(pid, "fp-1", now)
            cache.recordPluginFailure(pid, now, tripThreshold = 1)
            cache.flush()
            assertTrue(cache.shouldSkip(pid, "fp-1", now))
            assertTrue(cache.isPluginBackedOff(pid, now))
        }

        fun buildZip(version: String): ByteArray {
            val manifest = """
                {
                  "api": 1,
                  "id": "com.example.inval",
                  "name": "Inval Meta",
                  "version": "$version",
                  "author": "Test",
                  "description": "Tests invalidation",
                  "license": "MIT",
                  "minApp": "1.0.0",
                  "capabilities": ["metadata"],
                  "config": [{"key": "apiKey", "type": "text", "label": "API Key"}],
                  "permissions": {"hosts": ["api.inval.example"], "lan": false, "userHosts": false}
                }
            """.trimIndent()
            val js = """
                export default {
                  async matchMetadata() { return []; },
                  async metadataDetail() { throw new Error('NotFound'); }
                };
            """.trimIndent()
            return PackageManagerAndMigrationTest.buildPluginZip(manifestJson = manifest, mainJs = js)
        }

        try {
            val pid = "com.example.inval"
            mgr.installFromBytes(buildZip("1.0.0"), repoUrl = "https://repo.example/index.json")

            // 1. Plugin upgrade clears failure cache & backoff
            seedFailureAndBackoff(pid)
            mgr.installFromBytes(buildZip("1.0.1"), repoUrl = "https://repo.example/index.json")
            assertFalse("Upgrade must clear file failure cache", cache.shouldSkip(pid, "fp-1", now))
            assertFalse("Upgrade must clear plugin backoff", cache.isPluginBackedOff(pid, now))

            // 2. Instance config edit (e.g. adding API key) clears failure cache & backoff
            val inst = mgr.createInstance(pid, "Inval", mapOf("apiKey" to JsonPrimitive("")))
            seedFailureAndBackoff(pid)
            mgr.updateInstanceConfig(inst.instanceId, config = mapOf("apiKey" to JsonPrimitive("real-key")))
            assertFalse("Config edit must clear file failure cache", cache.shouldSkip(pid, "fp-1", now))
            assertFalse("Config edit must clear plugin backoff", cache.isPluginBackedOff(pid, now))

            // 3. Re-enabling package clears failure cache & backoff
            mgr.setPluginEnabled(pid, false)
            seedFailureAndBackoff(pid)
            mgr.setPluginEnabled(pid, true)
            assertFalse("Re-enable must clear file failure cache", cache.shouldSkip(pid, "fp-1", now))
            assertFalse("Re-enable must clear plugin backoff", cache.isPluginBackedOff(pid, now))

            // 4. Reorder / metadata toggle invalidation via LibraryScanner clears memory & persisted Room cache
            RoomMetadataPluginLookupCache(db, clock = { now }).use { scannerCache ->
                val scanner = LibraryScanner(
                    database = db,
                    prefs = InMemoryLibraryScanPrefs(sidecarEnabled = false),
                    tmdbProvider = newTmdbProvider(apiKey = ""),
                    metadataPluginProvider = MetadataPluginProvider(
                        bridge = object : MetadataPluginBridge {
                            override suspend fun listActivePlugins() = emptyList<ActiveMetadataPlugin>()
                            override suspend fun matchMetadata(pluginId: String, query: String, year: Int?, kind: TitleKind, language: String, timeoutMs: Long) = emptyList<PluginMetaCandidate>()
                            override suspend fun metadataDetail(pluginId: String, id: String, kind: TitleKind, language: String, timeoutMs: Long) = throw UnsupportedOperationException()
                        },
                        lookupCache = scannerCache,
                        clock = { now },
                    ),
                    clock = { now },
                )
                scannerCache.recordFailure(pid, "fp-reorder", now)
                scannerCache.recordPluginFailure(pid, now, tripThreshold = 1)
                scannerCache.flush()
                scanner.invalidateMetadataPluginCache(pid)
                scannerCache.flush()
            }
            RoomMetadataPluginLookupCache(db, clock = { now }).use { reloadedAfterReorder ->
                assertFalse(reloadedAfterReorder.shouldSkip(pid, "fp-reorder", now))
                assertFalse(reloadedAfterReorder.isPluginBackedOff(pid, now))
            }
        } finally {
            cache.close()
            mgr.shutdownAll()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun roomLookupCache_batchesIncrementalRoomTransactions_enforcesPerPluginCap_andEvictsByExpiry() {
        assertTrue(
            "Production per-plugin cache capacity must be >= 20,000",
            MetadataPluginLookupCache.MAX_ENTRIES_PER_PLUGIN >= 20_000,
        )

        val nowMs = AtomicLong(40_000_000L)

        // 1. Batched incremental Room transactions: 80 rapid misses within < 2s -> only 1 initial tx until flush()
        RoomMetadataPluginLookupCache(
            database = db,
            clock = { nowMs.get() },
            flushIntervalMs = 2_000L,
            flushBatchSize = 100,
        ).use { cache ->
            nowMs.addAndGet(5L)
            cache.recordMiss("p.batch", "fp-1", nowMs.get())
            cache.awaitIoIdleForTest()
            assertEquals("First write flushes initial delta batch", 1, cache.dbTransactionCountForTest)

            for (i in 2..80) {
                nowMs.addAndGet(5L)
                cache.recordMiss("p.batch", "fp-$i", nowMs.get())
            }
            cache.awaitIoIdleForTest()
            assertEquals("Writes #2..#80 within 2s/<100 batch must be throttled", 1, cache.dbTransactionCountForTest)

            cache.flush()
            assertEquals("Explicit flush() at scan end must persist batched delta in 1 Room tx", 2, cache.dbTransactionCountForTest)

            // Advance >= 2s -> next write triggers timed incremental flush
            nowMs.addAndGet(2_500L)
            cache.recordMiss("p.batch", "fp-81", nowMs.get())
            cache.awaitIoIdleForTest()
            assertEquals("Interval >= 2s must flush automatically", 3, cache.dbTransactionCountForTest)
        }

        // Reload in fresh cache instance confirms all 81 rows persisted in Room
        RoomMetadataPluginLookupCache(db, clock = { nowMs.get() }).use { reloaded ->
            for (i in 1..81) {
                assertTrue("fp-$i should be persisted in Room after flush", reloaded.shouldSkip("p.batch", "fp-$i", nowMs.get()))
            }
        }

        // 2. Per-plugin independent cap (P7 R3 #2) & expiry-first eviction:
        //    Plugin A overflows maxEntriesPerPlugin=10 while Plugin B holds 10 entries ->
        //    Plugin A evicts its own earliest-expiring rows; Plugin B loses ZERO entries!
        val t0 = 50_000_000L
        RoomMetadataPluginLookupCache(
            database = db,
            clock = { t0 },
            maxEntriesPerPlugin = 10,
        ).use { capped ->
            for (i in 1..10) {
                capped.recordFailure("p.pluginB", "b-$i", t0 + i)
            }
            // Plugin A inserts 6 short-lived failures (1 min TTL) + 6 long-lived misses (24 h TTL) -> overflows cap 10
            for (i in 1..6) {
                capped.recordFailure("p.pluginA", "short-$i", t0 + i)
            }
            for (i in 1..6) {
                capped.recordMiss("p.pluginA", "long-$i", t0 + 100 + i)
            }
            capped.flush()
        }

        // Verify both in-memory & Room persistence after reload!
        RoomMetadataPluginLookupCache(db, clock = { t0 + 500 }).use { reloadedCapped ->
            for (i in 1..10) {
                assertTrue(
                    "Plugin B entry b-$i must NEVER be evicted when Plugin A overflows its per-plugin cap",
                    reloadedCapped.shouldSkip("p.pluginB", "b-$i", t0 + 500),
                )
            }
            for (i in 1..6) {
                assertTrue(
                    "Plugin A long-lived miss long-$i must survive expiry-first eviction",
                    reloadedCapped.shouldSkip("p.pluginA", "long-$i", t0 + 500),
                )
            }
            assertFalse(
                "Plugin A earliest-expiring short-1 must be evicted first",
                reloadedCapped.shouldSkip("p.pluginA", "short-1", t0 + 500),
            )
            assertEquals(10, db.metadataPluginCache().countEntriesForPlugin("p.pluginB"))
            assertTrue(db.metadataPluginCache().countEntriesForPlugin("p.pluginA") <= 10)
        }
    }

    @Test
    fun fixMatchSearchFlow_simultaneousPluginArrivalsPreserveConfiguredSettingsOrder_withoutJumpingDisplayedRows(): Unit = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/3/configuration") -> MockResponse().setResponseCode(200)
                        .setBody("""{"images":{"secure_base_url":"https://image.tmdb.org/t/p/"}}""")
                    path.startsWith("/3/search/movie") -> {
                        // Delay TMDB slightly so both p.first and p.second are ready simultaneously when TMDB finishes
                        Thread.sleep(120L)
                        MockResponse().setResponseCode(200)
                            .setBody("""{"results":[{"id":157336,"title":"星际穿越","original_title":"Interstellar","release_date":"2014-11-05"}]}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val bridge = object : MetadataPluginBridge {
            // Configured Settings order: p.first -> p.second -> p.third
            override suspend fun listActivePlugins() = listOf(
                ActiveMetadataPlugin("p.first", "豆瓣"),
                ActiveMetadataPlugin("p.second", "Bangumi"),
                ActiveMetadataPlugin("p.third", "慢插件"),
            )

            override suspend fun matchMetadata(
                pluginId: String,
                query: String,
                year: Int?,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ): List<PluginMetaCandidate> = when (pluginId) {
                // p.second finishes slightly faster than p.first, but both are ready before TMDB responds
                "p.second" -> {
                    delay(10L)
                    listOf(PluginMetaCandidate(id = "s2", kind = "movie", title = "Second", year = 2025))
                }
                "p.first" -> {
                    delay(35L)
                    listOf(PluginMetaCandidate(id = "s1", kind = "movie", title = "First", year = 2025))
                }
                else -> {
                    delay(260L)
                    listOf(PluginMetaCandidate(id = "s3", kind = "movie", title = "Third", year = 2025))
                }
            }

            override suspend fun metadataDetail(
                pluginId: String,
                id: String,
                kind: TitleKind,
                language: String,
                timeoutMs: Long,
            ) = PluginMetaDetail(id = id, kind = "movie", title = id, year = 2025)
        }

        val manager = LibraryFixMatchManager(
            database = db,
            tmdbProvider = newTmdbProvider(apiKey = FAKE_TMDB_KEY),
            metadataPluginProvider = MetadataPluginProvider(bridge = bridge, backgroundMinSpacingMs = 0L),
            ioDispatcher = Dispatchers.IO,
            clock = { 7_000_000L },
        )

        val emissions = manager.searchCandidatesFlow("星际穿越", TitleKind.MOVIE, totalPluginBudgetMs = 2_000L)
            .toList()
            .filterIsInstance<FixMatchSearchResult.Success>()

        assertTrue("Expected at least 2 emissions (initial TMDB+ready plugins, then late plugin)", emissions.size >= 2)
        // First emission: simultaneously ready p.first and p.second MUST appear in Settings order (p.first before p.second)
        assertEquals(
            listOf("tmdb:movie:157336", "meta:p.first:movie:s1", "meta:p.second:movie:s2"),
            emissions.first().candidates.map { it.titleKey },
        )
        assertTrue(emissions.first().pluginsPending)
        // Final emission: p.third appended at the bottom without moving earlier rows, and pluginsPending=false
        assertEquals(
            listOf("tmdb:movie:157336", "meta:p.first:movie:s1", "meta:p.second:movie:s2", "meta:p.third:movie:s3"),
            emissions.last().candidates.map { it.titleKey },
        )
        assertFalse(emissions.last().pluginsPending)
    }

    @Test
    fun pluginHostActiveMetadataCache_cachesUntilInvalidated(): Unit = runBlocking {
        val host = PluginHost.get(app)
        val prefs = InMemoryMetadataPluginPrefs()
        val bridge = host.createMetadataPluginBridge(prefs)

        host.invalidateMetadataPluginsCache()
        val baseMisses = host.activeMetaCacheMissCountForTest

        // First call computes once; repeated calls hit cache with zero DB/disk recomputation
        val first = bridge.listActivePlugins()
        assertEquals(baseMisses + 1, host.activeMetaCacheMissCountForTest)
        val second = bridge.listActivePlugins()
        assertEquals(first, second)
        assertEquals(baseMisses + 1, host.activeMetaCacheMissCountForTest)

        // Package change notification invalidates cache
        host.notifyChanged()
        bridge.listActivePlugins()
        assertEquals(baseMisses + 2, host.activeMetaCacheMissCountForTest)

        // Prefs reorder/toggle also invalidates cache automatically
        prefs.setOrder(listOf("com.example.a"))
        bridge.listActivePlugins()
        assertEquals(baseMisses + 3, host.activeMetaCacheMissCountForTest)
    }

    companion object {
        private const val FAKE_TMDB_KEY = "test-tmdb-key-not-real-p7"
    }
}
