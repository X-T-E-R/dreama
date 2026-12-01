package com.limelight.local.remote

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.limelight.local.library.LibraryQuickSearchResult
import com.limelight.local.library.LibraryTitleCardRow
import com.limelight.local.media.FilterGroup
import com.limelight.local.media.FilterGroupKind
import com.limelight.local.media.FilterOption
import com.limelight.local.media.FilterSelection
import com.limelight.local.media.FiltersSpec
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.MediaSource
import com.limelight.local.media.Page
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.QueryableMediaSource
import com.limelight.local.media.Shelf
import com.limelight.local.media.Source
import com.limelight.local.media.SourceBrowseSpec
import com.limelight.local.media.SourceKind
import com.limelight.local.plugin.PluginMediaSource
import com.limelight.local.privacy.PrivacySnapshot
import com.limelight.local.search.SearchAggregator
import com.limelight.local.search.SearchableSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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
import org.robolectric.annotation.Config
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneRemoteCatalogAndLifecycleTest {

    private val client = OkHttpClient()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        PhoneRemoteCatalogBridge.privacySnapshotOverride = {
            PrivacySnapshot(
                flags = emptyMap(),
                pinSet = false,
                unlocked = true,
                loaded = true,
            )
        }
    }

    @After
    fun tearDown() {
        PhoneRemoteCatalogBridge.privacySnapshotOverride = null
        PhoneRemoteBridge.resetForTest()
    }

    private class StubHandler(private val label: String) : PhoneRemoteHandler {
        val commands = CopyOnWriteArrayList<PhoneRemoteCommand>()
        override fun currentState(): RemotePlaybackState = RemotePlaybackState(title = label, playing = true)
        override fun onCommand(command: PhoneRemoteCommand): RemoteActionResult {
            commands.add(command)
            return RemoteActionResult(true, "ok:$label")
        }
        override fun onPush(payload: PhonePushPayload): RemoteActionResult = RemoteActionResult(true, "pushed")
        override fun onUploadSubtitle(filename: String, content: ByteArray): RemoteActionResult =
            RemoteActionResult(true, "sub")
    }

    private class FakeQueryableSfwSource(
        override val source: Source,
        override val supportsFilters: Boolean,
        override val supportsSearch: Boolean = true,
        private val spec: FiltersSpec = FiltersSpec.EMPTY,
        private val searchDelayMs: Long = 0L,
        private val filtersDelayMs: Long = 0L,
        private val items: List<Item>,
    ) : QueryableMediaSource, SearchableSource {
        override val sourceId: String get() = source.id
        override val displayName: String get() = source.name
        override val typeLabel: String get() = "开源影库"
        override val sourceKind: SourceKind get() = source.kind
        override val usesOpaqueCursor: Boolean get() = true
        override val mediaSource: MediaSource get() = this

        val lastBrowseSpec = java.util.concurrent.atomic.AtomicReference<SourceBrowseSpec?>()
        val searchCalls = AtomicInteger(0)

        override suspend fun home(): List<Shelf> = emptyList()
        override suspend fun browse(categoryId: String, page: Int): Page<Item> = Page(items, null)
        override suspend fun detail(itemId: String): Item = items.first { it.id == itemId }
        override suspend fun playback(itemId: String): PlaybackInfo =
            PlaybackInfo("https://example.invalid/stream/$itemId.m3u8", mapOf("Authorization" to "Bearer top-secret"))

        override suspend fun filtersForCategory(categoryId: String): FiltersSpec {
            if (filtersDelayMs > 0L) delay(filtersDelayMs)
            return spec
        }

        override suspend fun browseScoped(
            spec: SourceBrowseSpec,
            cursor: String?,
            filtersSpec: FiltersSpec?,
        ): Page<Item> {
            lastBrowseSpec.set(spec)
            return Page(items, null)
        }

        override suspend fun search(
            query: String,
            cursor: String?,
            kind: ItemKind?,
            sort: String?,
            filters: Map<String, FilterSelection>,
            filtersSpec: FiltersSpec?,
        ): Page<Item> {
            searchCalls.incrementAndGet()
            if (searchDelayMs > 0L) delay(searchDelayMs)
            val matched = items.filter { it.title.contains(query, ignoreCase = true) }
            return Page(matched, null)
        }

        override suspend fun filtersForSearch(): FiltersSpec? = if (supportsFilters) spec else null
    }

    @Test
    fun dualHostRefcountKeepsServerAliveWhenWallClosesWhilePlayerLivesAndStopsOnLastOwner() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val wall = StubHandler("Wall")
        val player = StubHandler("Player")

        PhoneRemoteBridge.attachWallFallback(wall)
        val server = PhoneRemoteBridge.ensureStartedForTest(ctx, pin = "2468", token = "tok_dual_host_0001")
        assertTrue(server.isRunning)
        assertTrue(PhoneRemoteBridge.boundPort() > 0)

        // Player attaches while Wall is alive
        PhoneRemoteBridge.attachPlayer(player)
        PhoneRemoteBridge.setPlayerForeground(player, true)

        // Closing Wall MUST NOT shut down :9978 while Player is still running (P0-5)
        PhoneRemoteBridge.releaseWallFallback(wall)
        assertTrue("Server must stay running while Player is attached", server.isRunning)
        assertTrue(PhoneRemoteBridge.hasActiveOwners())

        // Stale Wall release is a no-op
        PhoneRemoteBridge.releaseWallFallback(StubHandler("OtherWall"))
        assertTrue(server.isRunning)

        // Releasing the last owner (Player) cleanly closes the server
        PhoneRemoteBridge.releasePlayer(player)
        assertFalse("Server must close once last owner detaches", server.isRunning)
        assertFalse(PhoneRemoteBridge.hasActiveOwners())
        assertEquals(0, PhoneRemoteBridge.boundPort())
        assertFalse(PhoneRemoteBridge.consoleDiscovery(ctx).running)
    }

    @Test
    fun pickBestLanIpv4PrefersPrivateLanOverLoopbackAndLinkLocal() {
        val lo = InetAddress.getByName("127.0.0.1") as Inet4Address
        val linkLocal = InetAddress.getByName("169.254.12.34") as Inet4Address
        val ten = InetAddress.getByName("10.0.0.12") as Inet4Address
        val home = InetAddress.getByName("192.168.31.88") as Inet4Address
        val pub = InetAddress.getByName("203.0.113.5") as Inet4Address

        assertNull(PhoneRemoteBridge.pickBestLanIpv4(listOf(lo, linkLocal)))
        assertEquals("192.168.31.88", PhoneRemoteBridge.pickBestLanIpv4(listOf(lo, linkLocal, pub, ten, home)))
        assertEquals("10.0.0.12", PhoneRemoteBridge.pickBestLanIpv4(listOf(lo, pub, ten)))
    }

    @Test
    fun newEndpointsEnforceAuthAndSearchDoesNotCancelHeadsetSearchAggregator() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val spec = FiltersSpec(
            sorts = listOf(FilterOption("rating_desc", "评分最高"), FilterOption("year_desc", "最新上映")),
            filters = listOf(
                FilterGroup(
                    key = "tags",
                    label = "标签",
                    kind = FilterGroupKind.MULTI,
                    options = listOf(FilterOption("scifi", "科幻"), FilterOption("3d", "原生3D")),
                ),
            ),
            defaultSort = "rating_desc",
            supportsSearchWithFilters = true,
            supportsBrowseQuery = true,
        )
        val sfwSource = FakeQueryableSfwSource(
            source = Source("plugin:sfw-open", "开源动画馆", SourceKind.PLUGIN, "SFW Mock"),
            supportsFilters = true,
            spec = spec,
            items = listOf(
                Item(id = "sintel-4k", kind = ItemKind.MOVIE, title = "辛特尔 Sintel", year = 2010, rating = 8.9f),
                Item(id = "cosmos-s1", kind = ItemKind.SERIES, title = "宇宙洗衣店 Cosmos Laundromat", year = 2015, rating = 8.4f),
            ),
        )
        val noFilterSource = FakeQueryableSfwSource(
            source = Source("plugin:plain-doc", "纪录片频道", SourceKind.PLUGIN, "No filters"),
            supportsFilters = false,
            items = listOf(
                Item(id = "spring-short", kind = ItemKind.VIDEO, title = "春之短片 Spring", year = 2019),
            ),
        )
        val catalog = object : RemoteCatalogDataSource {
            override suspend fun listPluginSources(): List<PluginMediaSource> = emptyList()
            override suspend fun listSearchableSources(): List<SearchableSource> = listOf(sfwSource, noFilterSource)
            override suspend fun searchLibrary(query: String, limitPerSection: Int): LibraryQuickSearchResult {
                val matched = if ("辛特尔".contains(query) || "sintel".contains(query, true)) {
                    listOf(
                        LibraryTitleCardRow(
                            titleKey = "movie:sintel",
                            kind = "MOVIE",
                            title = "辛特尔 Sintel (本机 4K)",
                            year = 2010,
                            rating = 8.9f,
                            voteCount = 1200,
                            posterUrl = null,
                            lastAddedAt = 1000L,
                        ),
                    )
                } else {
                    emptyList()
                }
                return LibraryQuickSearchResult(
                    query = query,
                    movies = matched,
                    totalMovies = matched.size,
                    series = emptyList(),
                    totalSeries = 0,
                    otherVideos = emptyList(),
                    totalOtherVideos = 0,
                )
            }
        }

        val deliveredTargets = CopyOnWriteArrayList<RemoteOpenTarget>()
        val launchedPluginPlays = CopyOnWriteArrayList<RemoteOpenTarget.PlaySourceItem>()
        val broughtWallForward = CopyOnWriteArrayList<RemoteOpenTarget>()

        val wall = StubHandler("Wall")
        PhoneRemoteBridge.attachWallFallback(wall)
        PhoneRemoteBridge.setWallForeground(wall, true)
        PhoneRemoteBridge.registerWallOpenCallbacks(wall, onTarget = { deliveredTargets.add(it) })

        val server = PhoneRemoteBridge.ensureStartedForTest(
            context = ctx,
            pin = "5151",
            token = "tok_v4_catalog_987654",
            catalogDataSource = catalog,
            wallStarter = { _, t ->
                broughtWallForward.add(t)
                true
            },
            pluginPlayerStarter = { _, t ->
                launchedPluginPlays.add(t)
                true
            },
        )
        val base = "http://127.0.0.1:${server.boundPort}"
        val tokenHeader = "tok_v4_catalog_987654"

        // 1. All 3 new endpoints reject unauthenticated calls with 401
        client.newCall(Request.Builder().url("$base/api/sources").get().build()).execute().use {
            assertEquals(401, it.code)
        }
        client.newCall(
            Request.Builder().url("$base/api/search")
                .post("""{"query":"Sintel"}""".toRequestBody(jsonType))
                .build(),
        ).execute().use { assertEquals(401, it.code) }
        client.newCall(
            Request.Builder().url("$base/api/open")
                .post("""{"target":"library_title","titleKey":"movie:sintel"}""".toRequestBody(jsonType))
                .build(),
        ).execute().use { assertEquals(401, it.code) }

        // 2. GET /api/sources returns merged library + capability-resolved sources (P0-1)
        client.newCall(
            Request.Builder().url("$base/api/sources").header("X-Remote-Token", tokenHeader).get().build(),
        ).execute().use { r ->
            assertEquals(200, r.code)
            val root = json.parseToJsonElement(r.body.string()).jsonObject
            val arr = root["sources"]!!.jsonArray
            assertEquals(3, arr.size)
            assertEquals(PhoneRemoteCatalogBridge.LIBRARY_SOURCE_ID, arr[0].jsonObject["sourceId"]!!.jsonPrimitive.content)
            assertEquals("plugin:sfw-open", arr[1].jsonObject["sourceId"]!!.jsonPrimitive.content)
            assertTrue(arr[1].jsonObject["hasFilters"]!!.jsonPrimitive.content.toBoolean())
            assertNotNull(arr[1].jsonObject["filtersSpec"])
            assertEquals("plugin:plain-doc", arr[2].jsonObject["sourceId"]!!.jsonPrimitive.content)
            assertFalse(arr[2].jsonObject["hasFilters"]!!.jsonPrimitive.content.toBoolean())
        }

        // 3. Stateless /api/search works without touching or cancelling headset SearchAggregator (P1-5)
        val aggScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val headsetAgg = SearchAggregator(aggScope)
        headsetAgg.search(rawQuery = "Spring", sources = listOf(noFilterSource))
        val aggGenBefore = headsetAgg.state.value.generation
        val aggQueryBefore = headsetAgg.state.value.query

        client.newCall(
            Request.Builder().url("$base/api/search")
                .header("X-Remote-Token", tokenHeader)
                .post("""{"query":"Sintel"}""".toRequestBody(jsonType))
                .build(),
        ).execute().use { r ->
            assertEquals(200, r.code)
            val bodyStr = r.body.string()
            // Strict allowlist: never leak raw playback stream URLs or Authorization headers
            assertFalse("Must never leak stream URL", bodyStr.contains("example.invalid"))
            assertFalse("Must never leak auth secret", bodyStr.contains("top-secret"))
            val root = json.parseToJsonElement(bodyStr).jsonObject
            val items = root["items"]!!.jsonArray
            assertEquals(2, items.size) // 1 merged library title + 1 plugin item
        }
        assertEquals("Headset SearchAggregator generation must remain untouched", aggGenBefore, headsetAgg.state.value.generation)
        assertEquals("Headset SearchAggregator query must remain untouched", aggQueryBefore, headsetAgg.state.value.query)
        aggScope.cancel()

        // 4. Scoped browse via POST /api/search with empty query + filters
        client.newCall(
            Request.Builder().url("$base/api/search")
                .header("X-Remote-Token", tokenHeader)
                .post("""{"sourceId":"plugin:sfw-open","sort":"rating_desc","filters":{"tags":["scifi","3d"]}}""".toRequestBody(jsonType))
                .build(),
        ).execute().use { r ->
            assertEquals(200, r.code)
            val recorded = sfwSource.lastBrowseSpec.get()
            assertNotNull(recorded)
            assertEquals("rating_desc", recorded!!.sort)
            assertEquals(FilterSelection.Multi(listOf("scifi", "3d")), recorded.selections["tags"])
        }

        // 5. /api/open dispatches typed targets cleanly:
        //    a) PlaySourceItem -> launches plugin player directly
        client.newCall(
            Request.Builder().url("$base/api/open")
                .header("X-Remote-Token", tokenHeader)
                .post(
                    """{"target":"play_source_item","sourceId":"plugin:sfw-open","itemId":"sintel-4k","title":"辛特尔","siblingQueue":[{"itemId":"sintel-4k","title":"第1集"},{"itemId":"sintel-2","title":"第2集"}]}"""
                        .toRequestBody(jsonType),
                )
                .build(),
        ).execute().use { assertEquals(200, it.code) }
        assertEquals(1, launchedPluginPlays.size)
        assertEquals("sintel-4k", launchedPluginPlays[0].itemId)
        assertEquals(2, launchedPluginPlays[0].siblingQueue.size)

        //    b) Foreground Wall receives LibraryTitle directly without relaunching activity
        client.newCall(
            Request.Builder().url("$base/api/open")
                .header("X-Remote-Token", tokenHeader)
                .post("""{"target":"library_title","titleKey":"movie:sintel"}""".toRequestBody(jsonType))
                .build(),
        ).execute().use { assertEquals(200, it.code) }
        assertEquals(listOf(RemoteOpenTarget.LibraryTitle("movie:sintel")), deliveredTargets)
        assertTrue(broughtWallForward.isEmpty())

        //    c) When Player is foreground and Wall is background, /api/open brings Wall forward + queues once
        val player = StubHandler("Player")
        PhoneRemoteBridge.setWallForeground(wall, false)
        PhoneRemoteBridge.attachPlayer(player)
        PhoneRemoteBridge.setPlayerForeground(player, true)
        client.newCall(
            Request.Builder().url("$base/api/open")
                .header("X-Remote-Token", tokenHeader)
                .post("""{"target":"source_browse","sourceId":"plugin:sfw-open","sort":"rating_desc","filters":{"tags":["3d"]}}""".toRequestBody(jsonType))
                .build(),
        ).execute().use { assertEquals(200, it.code) }
        assertEquals(1, broughtWallForward.size)
        val pending = PhoneRemoteBridge.consumePendingWallTarget() as RemoteOpenTarget.SourceBrowse
        assertEquals("plugin:sfw-open", pending.sourceId)
        assertEquals("rating_desc", pending.sort)
        assertNull("Pending target must be consumed once", PhoneRemoteBridge.consumePendingWallTarget())

        // 6. Command aliases select_audio / select_subtitle / episode_select work cleanly
        for (body in listOf(
            """{"action":"select_audio","value":"aud:zh"}""",
            """{"action":"select_subtitle","value":"sub:zh"}""",
            """{"action":"select_subtitle","value":""}""",
            """{"action":"episode_select","value":"5"}""",
        )) {
            client.newCall(
                Request.Builder().url("$base/api/cmd")
                    .header("X-Remote-Token", tokenHeader)
                    .post(body.toRequestBody(jsonType))
                    .build(),
            ).execute().use { assertEquals(200, it.code) }
        }
        assertEquals(PhoneRemoteCommand.SelectAudioTrack("aud:zh"), player.commands[0])
        assertEquals(PhoneRemoteCommand.SelectSubtitleTrack("sub:zh"), player.commands[1])
        assertEquals(PhoneRemoteCommand.SelectSubtitleTrack(null), player.commands[2])
        assertEquals(PhoneRemoteCommand.EpisodeSelect(5), player.commands[3])
    }

    @Test
    fun slowSearchDoesNotStarveControlCommandsAndOpenReturns503WithNoOwners() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val slowSource = FakeQueryableSfwSource(
            source = Source("plugin:slow-sfw", "慢速片源", SourceKind.PLUGIN, "Slow"),
            supportsFilters = false,
            searchDelayMs = 450L,
            items = listOf(Item(id = "ep-1", kind = ItemKind.VIDEO, title = "Sintel Slow")),
        )
        val catalog = object : RemoteCatalogDataSource {
            override suspend fun listPluginSources(): List<PluginMediaSource> = emptyList()
            override suspend fun listSearchableSources(): List<SearchableSource> = listOf(slowSource)
            override suspend fun searchLibrary(query: String, limitPerSection: Int): LibraryQuickSearchResult? = null
        }

        val player = StubHandler("Player")
        PhoneRemoteBridge.attachPlayer(player)
        PhoneRemoteBridge.setPlayerForeground(player, true)
        val server = PhoneRemoteBridge.ensureStartedForTest(
            context = ctx,
            pin = "6789",
            token = "tok_slow_search_123",
            catalogDataSource = catalog,
        )
        val base = "http://127.0.0.1:${server.boundPort}"
        val token = "tok_slow_search_123"

        // Fire 2 slow searches in parallel, verify /api/cmd still completes immediately
        val cmdDone = CountDownLatch(1)
        val cmdOk = AtomicBoolean(false)
        val searchThreads = List(2) {
            Thread {
                client.newCall(
                    Request.Builder().url("$base/api/search")
                        .header("X-Remote-Token", token)
                        .post("""{"query":"Sintel"}""".toRequestBody(jsonType))
                        .build(),
                ).execute().close()
            }.apply { start() }
        }
        Thread.sleep(60L)
        Thread {
            client.newCall(
                Request.Builder().url("$base/api/cmd")
                    .header("X-Remote-Token", token)
                    .post("""{"action":"toggle_play","value":"1"}""".toRequestBody(jsonType))
                    .build(),
            ).execute().use { r ->
                cmdOk.set(r.code == 200)
                cmdDone.countDown()
            }
        }.start()

        assertTrue("/api/cmd must respond during slow searches", cmdDone.await(2, TimeUnit.SECONDS))
        assertTrue(cmdOk.get())
        searchThreads.forEach { it.join(3_000L) }

        // With zero attached hosts, dispatchOpenTarget explicitly returns 503
        PhoneRemoteBridge.releasePlayer(player)
        val noOwnerRes = PhoneRemoteBridge.dispatchOpenTarget(ctx, RemoteOpenTarget.LibraryTitle("movie:sintel"))
        assertEquals(503, noOwnerRes.status)
    }

    @Test
    fun webUiRendersEpisodesTracksDiscoverResponsiveDesktopAndGenericRemoteGpu() {
        val html = PhoneRemoteWebUi.renderIndexHtml("Dreama Quest 3S")
        // episodes, audioTracks, subtitleTracks panels
        assertTrue(html.contains("id=\"episodesCard\""))
        assertTrue(html.contains("id=\"tracksCard\""))
        assertTrue(html.contains("select_audio"))
        assertTrue(html.contains("select_subtitle"))
        assertTrue(html.contains("episode_select"))
        // discover / search / open-to-headset tab
        assertTrue(html.contains("id=\"pane-discover\""))
        assertTrue(html.contains("/api/sources"))
        assertTrue(html.contains("/api/search"))
        assertTrue(html.contains("/api/open"))
        // desktop responsive 2-col layout, symmetric -30s/+30s, 1.5x depth preset
        assertTrue(html.contains("@media (min-width:900px)"))
        assertTrue(html.contains("max-width:1120px"))
        assertTrue(html.contains("seek_delta','-30'"))
        assertTrue(html.contains("seek_delta','30'"))
        assertTrue(html.contains("setDepthPreset(1.5)"))
        // generic remote GPU probe & QR auth UI
        assertTrue(html.contains("/api/remote/probe"))
        assertTrue(html.contains("/api/plugins/auth/start"))
        assertTrue(html.contains("id=\"qrAuthOverlay\""))
        // Toggle / pairedToggle / yearRange filter UI handlers present
        assertTrue(html.contains("g.kind === 'toggle'"))
        assertTrue(html.contains("g.pairedToggle"))
        assertTrue(html.contains("g.yearRange"))
    }

    @Test
    fun backgroundedHostsRejectApiOpenWith503AndZeroSideEffects() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val wall = StubHandler("Wall")
        val player = StubHandler("Player")
        val wallStarters = AtomicInteger(0)
        val pluginStarters = AtomicInteger(0)
        val nonPluginCalls = AtomicInteger(0)
        val wallTargets = CopyOnWriteArrayList<RemoteOpenTarget>()

        PhoneRemoteBridge.attachWallFallback(wall)
        PhoneRemoteBridge.attachPlayer(player)
        PhoneRemoteBridge.registerWallOpenCallbacks(
            handler = wall,
            onTarget = { wallTargets.add(it) },
            onPlayNonPlugin = {
                nonPluginCalls.incrementAndGet()
                RemoteActionResult(true, "should-not-run")
            },
        )
        PhoneRemoteBridge.setWallForeground(wall, false)
        PhoneRemoteBridge.setPlayerForeground(player, false)

        val server = PhoneRemoteBridge.ensureStartedForTest(
            context = ctx,
            pin = "5151",
            token = "tok_bg_reject_503_1",
            wallStarter = { _, _ -> wallStarters.incrementAndGet(); true },
            pluginPlayerStarter = { _, _ -> pluginStarters.incrementAndGet(); true },
        )
        val base = "http://127.0.0.1:${server.boundPort}"
        val token = "tok_bg_reject_503_1"

        // All target types MUST return 503 when both hosts are attached but backgrounded (P0-5)
        for (payload in listOf(
            """{"target":"library_title","titleKey":"movie:sintel"}""",
            """{"target":"play_source_item","sourceId":"plugin:sfw-open","itemId":"sintel-4k"}""",
            """{"target":"play_source_item","sourceId":"webdav:home","itemId":"vid-1"}""",
        )) {
            client.newCall(
                Request.Builder().url("$base/api/open")
                    .header("X-Remote-Token", token)
                    .post(payload.toRequestBody(jsonType))
                    .build(),
            ).execute().use { resp ->
                assertEquals("Expected 503 for backgrounded hosts on $payload", 503, resp.code)
            }
        }
        assertNull(PhoneRemoteBridge.consumePendingWallTarget())
        assertEquals(0, wallStarters.get())
        assertEquals(0, pluginStarters.get())
        assertEquals(0, nonPluginCalls.get())
        assertTrue(wallTargets.isEmpty())

        // Non-plugin PlaySourceItem when Player is foreground & Wall is background queues to Wall with honest 202
        PhoneRemoteBridge.setPlayerForeground(player, true)
        client.newCall(
            Request.Builder().url("$base/api/open")
                .header("X-Remote-Token", token)
                .post("""{"target":"play_source_item","sourceId":"webdav:home","itemId":"vid-1"}""".toRequestBody(jsonType))
                .build(),
        ).execute().use { resp ->
            assertEquals(202, resp.code)
        }
        assertEquals(0, nonPluginCalls.get())
        assertEquals(1, wallStarters.get())
        val queuedPlay = PhoneRemoteBridge.consumePendingWallTarget() as RemoteOpenTarget.PlaySourceItem
        assertEquals("webdav:home", queuedPlay.sourceId)

        // When Wall is foreground and non-plugin playback fails, /api/open honestly returns non-200 (502)
        PhoneRemoteBridge.setPlayerForeground(player, false)
        PhoneRemoteBridge.setWallForeground(wall, true)
        PhoneRemoteBridge.registerWallOpenCallbacks(
            handler = wall,
            onTarget = { wallTargets.add(it) },
            onPlayNonPlugin = { RemoteActionResult(false, "解析播放地址超时") },
        )
        client.newCall(
            Request.Builder().url("$base/api/open")
                .header("X-Remote-Token", token)
                .post("""{"target":"play_source_item","sourceId":"webdav:home","itemId":"vid-bad"}""".toRequestBody(jsonType))
                .build(),
        ).execute().use { resp ->
            assertEquals(502, resp.code)
        }
    }

    @Test
    fun foregroundWallTakesPrecedenceOverBackgroundKeptAlivePlayer() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val wall = StubHandler("WallFG")
        val player = StubHandler("PlayerBG")

        PhoneRemoteBridge.attachWallFallback(wall)
        PhoneRemoteBridge.attachPlayer(player)
        PhoneRemoteBridge.setPlayerForeground(player, false)
        PhoneRemoteBridge.setWallForeground(wall, true)

        val server = PhoneRemoteBridge.ensureStartedForTest(
            context = ctx,
            pin = "6262",
            token = "tok_fg_precedence_1",
        )
        val base = "http://127.0.0.1:${server.boundPort}"
        val token = "tok_fg_precedence_1"

        // /api/state must read from foreground Wall, NOT stopped background Player (P0-5)
        client.newCall(
            Request.Builder().url("$base/api/state")
                .header("X-Remote-Token", token)
                .get()
                .build(),
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val title = json.parseToJsonElement(resp.body!!.string()).jsonObject["title"]!!.jsonPrimitive.content
            assertEquals("WallFG", title)
        }

        // /api/cmd must route to foreground Wall
        client.newCall(
            Request.Builder().url("$base/api/cmd")
                .header("X-Remote-Token", token)
                .post("""{"action":"toggle_play","value":"1"}""".toRequestBody(jsonType))
                .build(),
        ).execute().use { assertEquals(200, it.code) }
        assertEquals(1, wall.commands.size)
        assertEquals(0, player.commands.size)

        // Once Player returns to foreground, Player regains precedence
        PhoneRemoteBridge.setWallForeground(wall, false)
        PhoneRemoteBridge.setPlayerForeground(player, true)
        client.newCall(
            Request.Builder().url("$base/api/cmd")
                .header("X-Remote-Token", token)
                .post("""{"action":"toggle_play","value":"1"}""".toRequestBody(jsonType))
                .build(),
        ).execute().use { assertEquals(200, it.code) }
        assertEquals(1, player.commands.size)
    }

    @Test
    fun slowSourcesEndpointIsGatedParallelAndMissingBrowseSourceReturns404() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val slowSources = (1..4).map { idx ->
            FakeQueryableSfwSource(
                source = Source("plugin:slow-src-$idx", "慢源 $idx", SourceKind.PLUGIN, "Slow"),
                supportsFilters = true,
                filtersDelayMs = 240L,
                spec = FiltersSpec(
                    sorts = listOf(FilterOption("hot", "最热")),
                    defaultSort = "hot",
                    filters = emptyList(),
                    supportsBrowseQuery = true,
                ),
                items = listOf(Item(id = "v-$idx", kind = ItemKind.VIDEO, title = "Sample $idx")),
            )
        }
        val catalog = object : RemoteCatalogDataSource {
            override suspend fun listPluginSources(): List<PluginMediaSource> = emptyList()
            override suspend fun listSearchableSources(): List<SearchableSource> = slowSources
            override suspend fun searchLibrary(query: String, limitPerSection: Int): LibraryQuickSearchResult? = null
        }

        val player = StubHandler("Player")
        PhoneRemoteBridge.attachPlayer(player)
        PhoneRemoteBridge.setPlayerForeground(player, true)

        val server = PhoneRemoteBridge.ensureStartedForTest(
            context = ctx,
            pin = "7373",
            token = "tok_sources_gate_1",
            catalogDataSource = catalog,
        )
        val base = "http://127.0.0.1:${server.boundPort}"
        val token = "tok_sources_gate_1"

        // 1. Parallel capability resolution: 4 sources * 240ms finishes well under 960ms serial sum
        val t0 = System.nanoTime()
        client.newCall(
            Request.Builder().url("$base/api/sources")
                .header("X-Remote-Token", token)
                .get()
                .build(),
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val parsed = json.parseToJsonElement(resp.body!!.string()).jsonObject
            assertEquals(5, parsed["sources"]!!.jsonArray.size)
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("Expected parallel source resolution (<800ms), got ${elapsedMs}ms", elapsedMs < 800L)

        // 2. Concurrent /api/sources burst hits 429 gate while /api/cmd remains unblocked (P1-6)
        val codes = CopyOnWriteArrayList<Int>()
        val started = CountDownLatch(4)
        val threads = List(4) {
            Thread {
                started.countDown()
                client.newCall(
                    Request.Builder().url("$base/api/sources")
                        .header("X-Remote-Token", token)
                        .get()
                        .build(),
                ).execute().use { r -> codes.add(r.code) }
            }.apply { start() }
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        Thread.sleep(60L)
        client.newCall(
            Request.Builder().url("$base/api/cmd")
                .header("X-Remote-Token", token)
                .post("""{"action":"toggle_play","value":"1"}""".toRequestBody(jsonType))
                .build(),
        ).execute().use { resp ->
            assertEquals("/api/cmd must not be starved by /api/sources", 200, resp.code)
        }
        threads.forEach { it.join(3_000L) }
        assertTrue("Expected at least one 429 from /api/sources gate, got $codes", codes.any { it == 429 })
        assertTrue("Expected at least one 200 from /api/sources, got $codes", codes.any { it == 200 })

        // 3. Scoped browse on a non-existent sourceId must return HTTP 404 (not 200)
        client.newCall(
            Request.Builder().url("$base/api/search")
                .header("X-Remote-Token", token)
                .post("""{"query":"","sourceId":"plugin:does-not-exist"}""".toRequestBody(jsonType))
                .build(),
        ).execute().use { resp ->
            assertEquals(404, resp.code)
        }
    }
}
