package com.limelight.local.wall

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import com.limelight.local.media.Artwork
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.MediaSource
import com.limelight.local.media.Page as MediaPage
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.Shelf
import com.limelight.local.media.Source
import com.limelight.local.media.SourceKind
import com.limelight.local.media.StereoHint
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WatchProgress
import com.limelight.local.stream.XmlStringLookup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * Episode Focus, Cross-Season Pagination, SiblingQueue Index & @2x DetailScreen Visual Capture Suite.
 *
 * Strictly 100% SFW open-movie fixtures ("Sintel Anthology", "Tears of Steel", "Big Buck Bunny").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1280dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DetailEpisodeFocusTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var screenshotDir: File

    @Before
    fun setUp() {
        val rawDir = System.getProperty("dreama.detailCaptureDir")
        screenshotDir = if (!rawDir.isNullOrBlank()) {
            File(rawDir).apply { mkdirs() }
        } else {
            File(System.getProperty("java.io.tmpdir"), "dreama-detail-capture").apply { mkdirs() }
        }
        SfwWalkthroughFixtures.preloadSfwArtworkBitmaps(listOf("plugin:sfw-anthology"))
    }

    private fun makeAnthologyEpisodes(): List<Item> = listOf(
        Item(
            id = "ep-101",
            kind = ItemKind.EPISODE,
            title = "Sintel · 序章启程",
            subtitle = "Blender Studio · 14:48",
            index = 1,
            durationMs = 888_000L,
            played = true,
            progressMs = 420_000L,
            poster = Artwork(url = "https://sfw.local/sfw/ep_01.png", cacheKey = "sfw:/sfw/ep_01.png"),
            thumb = Artwork(url = "https://sfw.local/sfw/ep_01.png", cacheKey = "sfw:/sfw/ep_01.png"),
        ),
        Item(
            id = "ep-102",
            kind = ItemKind.EPISODE,
            title = "Sintel · 冰原寻龙",
            subtitle = "Blender Studio · 15:10",
            index = 2,
            durationMs = 910_000L,
            poster = Artwork(url = "https://sfw.local/sfw/ep_02.png", cacheKey = "sfw:/sfw/ep_02.png"),
            thumb = Artwork(url = "https://sfw.local/sfw/ep_02.png", cacheKey = "sfw:/sfw/ep_02.png"),
        ),
        Item(
            id = "ep-103",
            kind = ItemKind.EPISODE,
            title = "Sintel · 火山神殿",
            subtitle = "Blender Studio · 16:20",
            index = 3,
            durationMs = 980_000L,
            poster = Artwork(url = "https://sfw.local/sfw/ep_03.png", cacheKey = "sfw:/sfw/ep_03.png"),
            thumb = Artwork(url = "https://sfw.local/sfw/ep_03.png", cacheKey = "sfw:/sfw/ep_03.png"),
        ),
        Item(
            id = "ep-104",
            kind = ItemKind.EPISODE,
            title = "Sintel · 终章回响",
            subtitle = "Blender Studio · 18:05",
            index = 4,
            durationMs = 1_085_000L,
            poster = Artwork(url = "https://sfw.local/sfw/ep_04.png", cacheKey = "sfw:/sfw/ep_04.png"),
            thumb = Artwork(url = "https://sfw.local/sfw/ep_04.png", cacheKey = "sfw:/sfw/ep_04.png"),
        ),
    )

    @Test
    fun concreteEpisodeEntryOverridesEpisode1HistoryAndNeverFallsBackToFirst() {
        val eps = makeAnthologyEpisodes()
        val localHistory = mapOf(
            "ep-101" to WatchProgress("plugin:sfw", "ep-101", "Sintel · 序章启程", 420_000L, 888_000L, updatedAt = 10_000L),
        )

        // 1. Concrete episode 3 entry MUST lock onto ep-103 even when ep-101 has local/remote watch history
        val targetEp3 = DetailStateLogic.pickPlayTarget(
            seasonNumber = 1,
            episodes = eps,
            localProgress = localHistory,
            explicitFocusEpisodeId = "ep-103",
            allowFallbackWhenFocusMissing = false,
        )
        assertNotNull(targetEp3)
        assertEquals("ep-103", targetEp3!!.episode.id)
        assertEquals(0L, targetEp3.resumePositionMs)
        assertFalse(targetEp3.isResume)
        assertEquals(
            "播放 · 第 3 集",
            DetailStateLogic.formatPrimarySeriesButton(targetEp3, hasSeasons = false, strings = XmlStringLookup),
        )

        // 2. Concrete episode missing from episodes list MUST NOT silently fall back to ep-101
        val missingWithFallbackItem = Item(id = "ep-999", kind = ItemKind.VIDEO, title = "Sintel · 特别篇")
        val directTarget = DetailStateLogic.pickPlayTarget(
            seasonNumber = 1,
            episodes = eps,
            localProgress = localHistory,
            explicitFocusEpisodeId = "ep-999",
            allowFallbackWhenFocusMissing = false,
            concreteFallbackItem = missingWithFallbackItem,
        )
        assertNotNull(directTarget)
        assertEquals("ep-999", directTarget!!.episode.id)

        val missingNoFallback = DetailStateLogic.pickPlayTarget(
            seasonNumber = 1,
            episodes = eps,
            localProgress = localHistory,
            explicitFocusEpisodeId = "ep-999",
            allowFallbackWhenFocusMissing = false,
            concreteFallbackItem = null,
        )
        assertNull("Missing concrete episode without direct item must return null instead of ep-101", missingNoFallback)

        // 3. Container entry (explicitFocusEpisodeId = null, allowFallbackWhenFocusMissing = true) keeps continue-watching on ep-101
        val containerTarget = DetailStateLogic.pickPlayTarget(
            seasonNumber = 1,
            episodes = eps,
            localProgress = localHistory,
            explicitFocusEpisodeId = null,
            allowFallbackWhenFocusMissing = true,
        )
        assertNotNull(containerTarget)
        assertEquals("ep-101", containerTarget!!.episode.id)
        assertEquals(420_000L, containerTarget.resumePositionMs)
        assertTrue(containerTarget.isResume)
    }

    @Test
    fun crossSeasonMultiPageResolutionLocatesFocusedEpisodeAndFlagsTrulyMissing() = runBlocking {
        val season1 = Item(id = "season-1", kind = ItemKind.SEASON, title = "第 1 季", index = 1)
        val season2 = Item(id = "season-2", kind = ItemKind.SEASON, title = "第 2 季", index = 2)
        val seasons = listOf(season1, season2)

        val fakeSource = object : MediaSource {
            override val source = Source("plugin:multi-season", "MultiSeason", SourceKind.PLUGIN, "Plugin")
            override suspend fun home(): List<Shelf> = emptyList()
            override suspend fun browse(categoryId: String, page: Int): MediaPage<Item> = MediaPage(emptyList(), nextPage = null)
            override suspend fun detail(itemId: String): Item = Item(itemId, ItemKind.EPISODE, itemId)
            override suspend fun playback(itemId: String): PlaybackInfo = PlaybackInfo(url = "https://example.invalid/$itemId.mp4")
        }

        val seasonPages = mapOf(
            "season-1" to listOf(
                listOf(
                    Item("s1-e1", ItemKind.EPISODE, "第 1 集", index = 1),
                    Item("s1-e2", ItemKind.EPISODE, "第 2 集", index = 2),
                ),
            ),
            "season-2" to listOf(
                listOf(
                    Item("s2-e1", ItemKind.EPISODE, "第 1 集", index = 1),
                    Item("s2-e2", ItemKind.EPISODE, "第 2 集", index = 2),
                ),
                listOf(
                    Item("s2-e3", ItemKind.EPISODE, "第 3 集", index = 3),
                    Item("s2-e4", ItemKind.EPISODE, "第 4 集", index = 4),
                ),
            ),
        )
        val loadedBySeason = mutableMapOf<String, MutableList<Item>>()
        val pageIndexBySeason = mutableMapOf<String, Int>()
        suspend fun loadFirst(sid: String): List<Item> {
            val pages = seasonPages[sid].orEmpty()
            val first = pages.firstOrNull().orEmpty()
            loadedBySeason[sid] = first.toMutableList()
            pageIndexBySeason[sid] = 0
            return first
        }
        suspend fun loadMore(sid: String): List<Item> {
            val pages = seasonPages[sid].orEmpty()
            val nextIdx = (pageIndexBySeason[sid] ?: 0) + 1
            if (nextIdx >= pages.size) return loadedBySeason[sid].orEmpty()
            pageIndexBySeason[sid] = nextIdx
            val acc = loadedBySeason.getOrPut(sid) { mutableListOf() }
            acc.addAll(pages[nextIdx])
            return acc.toList()
        }

        // Focused episode sits on Season 2 Page 2 (even if entry didn't know which season)
        val resolved = DetailStateLogic.resolveInitialSeriesSeasonAndTarget(
            source = fakeSource,
            seasons = seasons,
            localProgress = emptyMap(),
            loadSeasonEpisodes = ::loadFirst,
            loadMoreInSeason = ::loadMore,
            focusEpisodeId = "s2-e3",
            strictFocus = true,
        )
        assertNotNull(resolved)
        assertEquals("season-2", resolved!!.seasonId)
        assertEquals(2, resolved.seasonNumber)
        assertEquals("s2-e3", resolved.target?.episode?.id)
        assertFalse(resolved.focusMissing)

        // Missing focused episode across ALL seasons & pages MUST report focusMissing=true and target=null (never s1-e1!)
        loadedBySeason.clear()
        pageIndexBySeason.clear()
        val missing = DetailStateLogic.resolveInitialSeriesSeasonAndTarget(
            source = fakeSource,
            seasons = seasons,
            localProgress = emptyMap(),
            loadSeasonEpisodes = ::loadFirst,
            loadMoreInSeason = ::loadMore,
            focusEpisodeId = "s9-e99",
            strictFocus = true,
        )
        assertNotNull(missing)
        assertTrue(missing!!.focusMissing)
        assertNull("Strict concrete missing episode must never fall back to Season 1 Episode 1", missing.target)
    }

    @Test
    fun buildResolvedSiblingQueueDeduplicatesFiltersEmptyAndRecomputesIndex() = runBlocking {
        val rawQueue = listOf(
            "a" to "Alpha",
            "b" to "Beta",
            "b" to "Beta Dup",
            "c" to "Gamma",
            "d" to "Delta",
        )
        val primaryC = PlaybackInfo(url = "https://cdn.example.invalid/c.mp4", title = "Gamma")
        val resolvedMap = mapOf(
            "a" to PlaybackInfo(url = "", title = "Alpha"),
            "b" to PlaybackInfo(url = "https://cdn.example.invalid/b.mp4", title = "Beta"),
            "c" to primaryC,
            "d" to PlaybackInfo(url = "https://cdn.example.invalid/d.mp4", title = "Delta"),
        )
        val (queue, idx) = buildResolvedSiblingQueue(
            itemId = "c",
            primaryInfo = primaryC,
            siblingQueue = rawQueue,
        ) { id, _ -> resolvedMap[id] }
        assertEquals(3, queue.size)
        assertEquals(listOf("b", "c", "d"), queue.map { it.first })
        assertEquals(1, idx)

        // Missing target item degrades to single-item queue containing only target at index 0 (never wrong item!)
        val (missingQueue, missingIdx) = buildResolvedSiblingQueue(
            itemId = "missing",
            primaryInfo = PlaybackInfo(url = "https://cdn.example.invalid/missing.mp4"),
            siblingQueue = rawQueue,
        ) { id, _ -> resolvedMap[id] }
        assertEquals(listOf("missing"), missingQueue.map { it.first })
        assertEquals(0, missingIdx)

        // <= 1 valid item degrades to single-item queue containing only target at index 0
        val (singleQueue, singleIdx) = buildResolvedSiblingQueue(
            itemId = "b",
            primaryInfo = PlaybackInfo(url = "https://cdn.example.invalid/b.mp4"),
            siblingQueue = listOf("a" to "Alpha", "b" to "Beta"),
        ) { id, _ -> resolvedMap[id] }
        assertEquals(listOf("b"), singleQueue.map { it.first })
        assertEquals(0, singleIdx)
    }

    @Test
    fun detailScreenOpeningEpisode3LocksPrimaryPlayToEpisode3AndCaptures2xScreenshot() {
        val app = RuntimeEnvironment.getApplication()
        val model = ViewModelProvider.AndroidViewModelFactory.getInstance(app).create(WallModel::class.java)
        val eps = makeAnthologyEpisodes()
        val sourceId = "plugin:sfw-anthology"
        val ep3Entry = Item(
            id = "ep-103",
            kind = ItemKind.VIDEO,
            title = "Sintel · 火山神殿",
            subtitle = "Blender Studio · 16:20",
            poster = Artwork(url = "https://sfw.local/sfw/sintel_03.png", cacheKey = "sfw:/sfw/sintel_03.png"),
            thumb = Artwork(url = "https://sfw.local/sfw/ep_03.png", cacheKey = "sfw:/sfw/ep_03.png"),
            backdrop = Artwork(url = "https://sfw.local/sfw/sintel_bg.png", cacheKey = "sfw:/sfw/sintel_bg.png"),
        )
        val ep3Detail = Item(
            id = "ep-103",
            kind = ItemKind.VIDEO,
            title = "Sintel · 火山神殿",
            subtitle = "Blender Studio · 2010 · 4K HDR",
            overview = "开源电影《Sintel》合集第 3 集：穿过冰原抵达火山神殿，即使此前已看过第 1 集，点第 3 集进入详情页仍精确锁定播放第 3 集。",
            year = 2010,
            rating = 8.9f,
            durationMs = 980_000L,
            poster = Artwork(url = "https://sfw.local/sfw/sintel_03.png", cacheKey = "sfw:/sfw/sintel_03.png"),
            thumb = Artwork(url = "https://sfw.local/sfw/ep_03.png", cacheKey = "sfw:/sfw/ep_03.png"),
            backdrop = Artwork(url = "https://sfw.local/sfw/sintel_bg.png", cacheKey = "sfw:/sfw/sintel_bg.png"),
            genres = listOf("开源动画", "奇幻", "4K"),
            episodes = eps,
        )

        val fakeSource = object : MediaSource {
            override val source = Source(sourceId, "开源动画馆", SourceKind.PLUGIN, "Plugin")
            override suspend fun home(): List<Shelf> = emptyList()
            override suspend fun browse(categoryId: String, page: Int): MediaPage<Item> = MediaPage(eps, nextPage = null)
            override suspend fun detail(itemId: String): Item = ep3Detail
            override suspend fun playback(itemId: String): PlaybackInfo = PlaybackInfo(url = "https://cdn.example.invalid/$itemId.mp4")
        }

        // Seed Ep 1 watch history in WallDatabase to prove Ep 3 click STILL wins over Ep 1 history!
        runBlocking {
            WallDatabase.get(app).progress().upsert(
                WatchProgress(
                    sourceId = sourceId,
                    itemId = "ep-101",
                    title = "Sintel · 序章启程",
                    positionMs = 420_000L,
                    durationMs = 888_000L,
                    updatedAt = 10_000L,
                ),
            )
        }

        // Inject plugin source into WallModel
        val field = WallModel::class.java.getDeclaredField("pluginSources").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(model) as MutableStateFlow<List<MediaSource>>).value = listOf(fakeSource)

        var launchedItemId: String? = null
        var launchedQueue: List<Pair<String, String>> = emptyList()
        val navScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val actions = object : WallActions {
            override val hostActivity: Activity = composeRule.activity
            override fun launchPlayer(info: PlaybackInfo, sourceId: String, itemId: String, parentId: String?) = Unit
            override fun launchPlayer(
                info: PlaybackInfo,
                sourceId: String,
                itemId: String,
                parentId: String?,
                queueItems: List<Pair<String, PlaybackInfo>>,
                queueIndex: Int,
            ) = Unit
            override fun launchPluginPlayer(
                instanceId: String,
                sourceId: String,
                itemId: String,
                title: String?,
                startMs: Long,
                durationMs: Long?,
                parentId: String?,
                stereoHint: StereoHint,
            ) {
                launchedItemId = itemId
                launchedQueue = emptyList()
            }
            override fun launchPluginPlayer(
                instanceId: String,
                sourceId: String,
                itemId: String,
                title: String?,
                startMs: Long,
                durationMs: Long?,
                parentId: String?,
                siblingQueue: List<Pair<String, String>>,
                stereoHint: StereoHint,
            ) {
                launchedItemId = itemId
                launchedQueue = siblingQueue
            }
            override fun requestStorage() = Unit
            override fun toast(text: String) = Unit
            override fun consumePendingTab() = Unit
        }
        val nav = WallNav(model, actions, navScope) { source, item, startMs, _, queue ->
            actions.launchPluginPlayer(
                instanceId = source.source.id,
                sourceId = source.source.id,
                itemId = item.id,
                title = item.title,
                startMs = startMs,
                durationMs = item.durationMs,
                parentId = item.parentId,
                siblingQueue = queue,
            )
        }

        try {
            composeRule.setContent {
                DesignCanvas {
                    DetailScreen(
                        model = model,
                        nav = nav,
                        page = Page.Detail(sourceId, ep3Entry),
                    )
                }
            }
            composeRule.waitUntil(5_000L) {
                @Suppress("UNCHECKED_CAST")
                (field.get(model) as MutableStateFlow<List<MediaSource>>).value = listOf(fakeSource)
                runCatching {
                    composeRule.onNode(hasText("播放 · 第 3 集", substring = true)).assertIsDisplayed()
                    composeRule.onAllNodesWithText("Sintel · 火山神殿").onFirst().assertIsDisplayed()
                    true
                }.getOrDefault(false)
            }

            // Capture @2x screenshot BEFORE clicking Play
            composeRule.waitForIdle()
            val bmp: Bitmap = try {
                composeRule.onRoot(useUnmergedTree = true).captureToImage().asAndroidBitmap()
            } catch (_: Throwable) {
                val v: View = composeRule.activity.window.decorView.rootView
                val b = Bitmap.createBitmap(v.width.coerceAtLeast(2560), v.height.coerceAtLeast(1600), Bitmap.Config.ARGB_8888)
                v.draw(Canvas(b))
                b
            }
            val outFile = File(screenshotDir, "04-detail-screen-ep3-focus.png")
            FileOutputStream(outFile).use { fos -> bmp.compress(Bitmap.CompressFormat.PNG, 100, fos) }
            assertTrue("04-detail-screen-ep3-focus.png must be non-empty", outFile.exists() && outFile.length() > 2048L)

            // Clicking the primary button MUST play ep-103 (NOT ep-101!) and pass all 4 sibling episodes
            composeRule.onNode(hasText("播放 · 第 3 集", substring = true)).performClick()
            composeRule.waitForIdle()
            assertEquals("Primary Play button MUST launch ep-103, never ep-101", "ep-103", launchedItemId)
            assertEquals(4, launchedQueue.size)
            assertEquals(listOf("ep-101", "ep-102", "ep-103", "ep-104"), launchedQueue.map { it.first })
        } finally {
            navScope.cancel()
        }
    }

    @Test
    fun missingConcreteEpisodeShowsReselectPromptAndNeverPlaysEpisode1() {
        val app = RuntimeEnvironment.getApplication()
        val model = ViewModelProvider.AndroidViewModelFactory.getInstance(app).create(WallModel::class.java)
        val sourceId = "plugin:sfw-missing-ep"
        val season1 = Item(id = "season-1", kind = ItemKind.SEASON, title = "第 1 季", index = 1)
        val seriesDetail = Item(
            id = "series-sintel",
            kind = ItemKind.SERIES,
            title = "Sintel 多季典藏",
            seasons = listOf(season1),
        )
        val season1Eps = listOf(
            Item("ep-1", ItemKind.EPISODE, "第 1 集", index = 1),
            Item("ep-2", ItemKind.EPISODE, "第 2 集", index = 2),
        )
        val fakeSource = object : MediaSource {
            override val source = Source(sourceId, "开源典藏", SourceKind.PLUGIN, "Plugin")
            override suspend fun home(): List<Shelf> = emptyList()
            override suspend fun browse(categoryId: String, page: Int): MediaPage<Item> =
                if (categoryId == "season-1" && page == 0) MediaPage(season1Eps, nextPage = null) else MediaPage(emptyList(), nextPage = null)
            override suspend fun detail(itemId: String): Item = seriesDetail
            override suspend fun playback(itemId: String): PlaybackInfo = PlaybackInfo(url = "https://cdn.example.invalid/$itemId.mp4")
        }
        val field = WallModel::class.java.getDeclaredField("pluginSources").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(model) as MutableStateFlow<List<MediaSource>>).value = listOf(fakeSource)

        var launchedItemId: String? = null
        val navScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val actions = object : WallActions {
            override val hostActivity: Activity = composeRule.activity
            override fun launchPlayer(info: PlaybackInfo, sourceId: String, itemId: String, parentId: String?) = Unit
            override fun launchPlayer(info: PlaybackInfo, sourceId: String, itemId: String, parentId: String?, queueItems: List<Pair<String, PlaybackInfo>>, queueIndex: Int) = Unit
            override fun launchPluginPlayer(instanceId: String, sourceId: String, itemId: String, title: String?, startMs: Long, durationMs: Long?, parentId: String?, stereoHint: StereoHint) { launchedItemId = itemId }
            override fun launchPluginPlayer(instanceId: String, sourceId: String, itemId: String, title: String?, startMs: Long, durationMs: Long?, parentId: String?, siblingQueue: List<Pair<String, String>>, stereoHint: StereoHint) { launchedItemId = itemId }
            override fun requestStorage() = Unit
            override fun toast(text: String) = Unit
            override fun consumePendingTab() = Unit
        }
        val nav = WallNav(model, actions, navScope) { source, item, startMs, _, queue ->
            actions.launchPluginPlayer(source.source.id, source.source.id, item.id, item.title, startMs, item.durationMs, item.parentId, queue)
        }
        try {
            composeRule.setContent {
                DesignCanvas {
                    DetailScreen(
                        model = model,
                        nav = nav,
                        page = Page.Detail(
                            sourceId = sourceId,
                            item = seriesDetail,
                            focusEpisodeId = "ep-999-missing",
                        ),
                    )
                }
            }
            composeRule.waitUntil(5_000L) {
                @Suppress("UNCHECKED_CAST")
                (field.get(model) as MutableStateFlow<List<MediaSource>>).value = listOf(fakeSource)
                runCatching {
                    composeRule.onNode(hasText("未找到对应分集", substring = true)).assertIsDisplayed()
                    true
                }.getOrDefault(false)
            }
            // Must NOT silently launch ep-1!
            assertNull("Missing focused episode must never auto-launch ep-1", launchedItemId)
        } finally {
            navScope.cancel()
        }
    }

    @Test
    fun userSeasonSwitchIsNotPulledBackByLateInitialResolution() {
        val app = RuntimeEnvironment.getApplication()
        val model = ViewModelProvider.AndroidViewModelFactory.getInstance(app).create(WallModel::class.java)
        val sourceId = "plugin:sfw-late-res"
        val s1 = Item(id = "s1", kind = ItemKind.SEASON, title = "第 1 季", index = 1)
        val s2 = Item(id = "s2", kind = ItemKind.SEASON, title = "第 2 季", index = 2)
        val seriesDetail = Item(id = "series-late", kind = ItemKind.SERIES, title = "Tears of Steel 剧集", seasons = listOf(s1, s2))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val fakeSource = object : MediaSource {
            override val source = Source(sourceId, "开源剧场", SourceKind.PLUGIN, "Plugin")
            override suspend fun home(): List<Shelf> = emptyList()
            override suspend fun browse(categoryId: String, page: Int): MediaPage<Item> {
                if (categoryId == "s1") {
                    gate.await()
                    return MediaPage(listOf(Item("s1-e1", ItemKind.EPISODE, "S1E1", index = 1)), nextPage = null)
                }
                return MediaPage(listOf(Item("s2-e1", ItemKind.EPISODE, "S2E1 钢铁黎明", index = 1)), nextPage = null)
            }
            override suspend fun detail(itemId: String): Item = seriesDetail
            override suspend fun playback(itemId: String): PlaybackInfo = PlaybackInfo(url = "https://cdn.example.invalid/$itemId.mp4")
        }
        val field = WallModel::class.java.getDeclaredField("pluginSources").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(model) as MutableStateFlow<List<MediaSource>>).value = listOf(fakeSource)

        val navScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val actions = object : WallActions {
            override val hostActivity: Activity = composeRule.activity
            override fun launchPlayer(info: PlaybackInfo, sourceId: String, itemId: String, parentId: String?) = Unit
            override fun launchPlayer(info: PlaybackInfo, sourceId: String, itemId: String, parentId: String?, queueItems: List<Pair<String, PlaybackInfo>>, queueIndex: Int) = Unit
            override fun launchPluginPlayer(instanceId: String, sourceId: String, itemId: String, title: String?, startMs: Long, durationMs: Long?, parentId: String?, stereoHint: StereoHint) = Unit
            override fun launchPluginPlayer(instanceId: String, sourceId: String, itemId: String, title: String?, startMs: Long, durationMs: Long?, parentId: String?, siblingQueue: List<Pair<String, String>>, stereoHint: StereoHint) = Unit
            override fun requestStorage() = Unit
            override fun toast(text: String) = Unit
            override fun consumePendingTab() = Unit
        }
        val nav = WallNav(model, actions, navScope) { _, _, _, _, _ -> }
        try {
            composeRule.setContent {
                DesignCanvas {
                    DetailScreen(
                        model = model,
                        nav = nav,
                        page = Page.Detail(sourceId = sourceId, item = seriesDetail),
                    )
                }
            }
            // Wait for Season 2 tab chip to appear, then user manually switches to Season 2 BEFORE s1 finishes
            composeRule.waitUntil(5_000L) {
                @Suppress("UNCHECKED_CAST")
                (field.get(model) as MutableStateFlow<List<MediaSource>>).value = listOf(fakeSource)
                runCatching {
                    composeRule.onNodeWithText("第 2 季").assertIsDisplayed()
                    true
                }.getOrDefault(false)
            }
            composeRule.onNodeWithText("第 2 季").performClick()
            composeRule.waitUntil(5_000L) {
                runCatching {
                    composeRule.onNodeWithText("S2E1 钢铁黎明").assertIsDisplayed()
                    true
                }.getOrDefault(false)
            }
            // Now release slow initialResolution (which resolved s1) -> user MUST stay on Season 2!
            gate.complete(Unit)
            composeRule.waitForIdle()
            composeRule.onNodeWithText("S2E1 钢铁黎明").assertIsDisplayed()
        } finally {
            gate.complete(Unit)
            navScope.cancel()
        }
    }
}
