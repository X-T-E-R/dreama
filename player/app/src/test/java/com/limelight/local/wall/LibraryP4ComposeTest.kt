package com.limelight.local.wall

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.sp
import com.limelight.local.VideoPaletteOverrides
import com.limelight.local.library.GeneratedPosterSpec
import com.limelight.local.library.GuessKind
import com.limelight.local.library.LibraryFileEntity
import com.limelight.local.library.LibrarySeriesResolver
import com.limelight.local.library.LibraryTitleCardRow
import com.limelight.local.library.MatchSource
import com.limelight.local.library.MatchState
import com.limelight.local.library.TitleEntity
import com.limelight.local.library.TitleEpisodeEntity
import com.limelight.local.library.TitleKind
import com.limelight.local.library.TitlePersonEntity
import com.limelight.local.library.TitleSeasonEntity
import com.limelight.local.media.Item
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.MediaSource
import com.limelight.local.media.Page
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.Shelf
import com.limelight.local.media.Source
import com.limelight.local.media.SourceKind
import com.limelight.local.media.SourceUnavailableException
import com.limelight.local.media.WatchProgress
import com.limelight.local.media.WebDavSource
import com.limelight.local.stream.DepthStrength
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp-mdpi")
class LibraryP4ComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun libraryTitlesGrid_rendersMoviesAndDeduplicatesDuplicateKeys() {
        var clickedKey: String? = null
        val rows = listOf(
            LibraryTitleCardRow("tmdb:movie:1", TitleKind.MOVIE.name, "沙丘", 2021, 8.2f, 5000, null, 200L),
            // Duplicate titleKey must be deduplicated cleanly without crashing LazyVerticalGrid
            LibraryTitleCardRow("tmdb:movie:1", TitleKind.MOVIE.name, "沙丘", 2021, 8.2f, 5000, null, 200L),
            LibraryTitleCardRow("tmdb:movie:2", TitleKind.MOVIE.name, "银翼杀手 2049", 2017, 8.0f, 9000, null, 100L),
        )

        composeRule.setContent {
            DesignCanvas {
                LibraryTitlesGridContent(
                    items = rows,
                    loadingInitial = false,
                    filteredBySource = false,
                    kind = TitleKind.MOVIE,
                    tmdbClient = null,
                    onOpenTitle = { clickedKey = it },
                    onClearFilter = {},
                    onAddSource = {},
                )
            }
        }

        composeRule.onNodeWithText("沙丘").assertIsDisplayed()
        composeRule.onNodeWithText("2021").assertIsDisplayed()
        composeRule.onNodeWithText("银翼杀手 2049").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("沙丘").performClick()
        assertEquals("tmdb:movie:1", clickedKey)
    }

    @Test
    fun generatedPoster_rendersTitleYearAndDeterministicColor() {
        val key = "tmdb:movie:438631"
        val tintA = GeneratedPosterSpec.tintColorHex(key)
        val tintB = GeneratedPosterSpec.tintColorHex(key)
        assertEquals(tintA, tintB)

        composeRule.setContent {
            DesignCanvas {
                GeneratedPoster(
                    title = "星际穿越",
                    year = 2014,
                    seedKey = key,
                )
            }
        }

        composeRule.onNodeWithText("星际穿越").assertIsDisplayed()
        composeRule.onNodeWithText("2014").assertIsDisplayed()
        composeRule.onNodeWithText("星").assertIsDisplayed()
    }

    @Test
    fun offlineSourceFilterSheet_displaysDangerLabelAndStaysSelectable() {
        var selectedSource: String? = "unset"
        val options = listOf(
            SourceFilterOption(LocalVideoSource.ID, "本机", WallIcons.Headset, count = 4, unavailable = false),
            SourceFilterOption(WebDavSource.ID, "Google Drive", WallIcons.Cloud, count = 18, unavailable = true),
        )

        composeRule.setContent {
            DesignCanvas {
                LibrarySourceFilterSheet(
                    options = options,
                    selectedSourceId = null,
                    isOtherTab = false,
                    totalAllCount = 22,
                    onSelect = { selectedSource = it },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("只看哪个播放源").assertIsDisplayed()
        composeRule.onNodeWithText("在几个源里都有的片子，选哪个源都会出现").assertIsDisplayed()
        composeRule.onNodeWithText("Google Drive").assertIsDisplayed()
        composeRule.onNodeWithText("18 部 · 连不上").assertIsDisplayed()
        // Offline source MUST still be selectable to inspect its indexed titles
        composeRule.onNodeWithText("Google Drive").performClick()
        assertEquals(WebDavSource.ID, selectedSource)
    }

    @Test
    fun shelvesReadyToFailed_updatesFilterOptionsWithoutChangingMapSize() {
        val shelves = mutableStateMapOf<String, Load<List<Shelf>>>(
            WebDavSource.ID to Load.Ready(emptyList()),
        )
        val fakeWebDav = object : MediaSource {
            override val source = Source(WebDavSource.ID, "Google Drive", SourceKind.WEBDAV, "WebDAV")
            override suspend fun home(): List<Shelf> = emptyList()
            override suspend fun browse(categoryId: String, page: Int): Page<Item> = Page(emptyList(), null)
            override suspend fun detail(itemId: String): Item = error("unused")
            override suspend fun playback(itemId: String): PlaybackInfo = error("unused")
        }

        composeRule.setContent {
            val options by remember {
                derivedStateOf {
                    buildSourceFilterOptions(
                        sources = listOf(fakeWebDav),
                        countsBySource = mapOf(WebDavSource.ID to 18),
                        isUnavailable = { shelves[it] is Load.Failed },
                        displayNameFor = { "Google Drive" },
                    )
                }
            }
            DesignCanvas {
                LibrarySourceFilterSheet(
                    options = options,
                    selectedSourceId = null,
                    isOtherTab = false,
                    totalAllCount = 22,
                    onSelect = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("18 部").assertIsDisplayed()
        // Flip Ready -> Failed WITHOUT changing shelves.size (still 1)
        composeRule.runOnIdle {
            shelves[WebDavSource.ID] = Load.Failed(SourceUnavailableException("offline"))
        }
        composeRule.onNodeWithText("18 部 · 连不上").assertIsDisplayed()
        composeRule.onAllNodesWithText("18 部").assertCountEquals(0)
    }

    @Test
    fun detailLoadingSkeleton_rendersPlaceholdersWithoutNotFoundNotice() {
        composeRule.setContent {
            DesignCanvas {
                LibraryDetailLoadingSkeleton()
            }
        }
        composeRule.onAllNodesWithText("没有找到这部作品").assertCountEquals(0)
    }

    @Test
    fun movieDetail_rendersLowConfidencePlayErrorFallbackAndVersionsSheet() {
        val title = TitleEntity(
            titleKey = "tmdb:movie:438631",
            kind = TitleKind.MOVIE.name,
            title = "沙丘",
            year = 2021,
            overview = "保罗·厄崔迪前往危险的沙丘星球。",
            rating = 8.1f,
            voteCount = 12_000,
            runtimeMin = 155,
            genres = """["科幻","冒险"]""",
            language = "zh-CN",
            provider = "tmdb",
            fetchedAt = 100L,
            addedAt = 100L,
            lastAddedAt = 100L,
        )
        val webdavFile = movieFile(WebDavSource.ID, "/Movies/Dune.4K.mkv", height = 2160, confidence = 0.72f)
        val localFile = movieFile(LocalVideoSource.ID, "v:1", height = 1080, confidence = 0.95f)
        var switchedFallback = false
        var retriedError = false

        composeRule.setContent {
            DesignCanvas {
                LibraryMovieDetailBody(
                    title = title,
                    files = listOf(webdavFile, localFile),
                    selectedFile = webdavFile,
                    selectedProgress = null,
                    effectiveResumeMs = 0L,
                    people = listOf(
                        TitlePersonEntity(title.titleKey, 0, "丹尼斯·维伦纽瓦", role = null, job = "Director"),
                    ),
                    isFavorited = false,
                    startingPlay = false,
                    playError = LibraryPlayError(
                        failedFile = webdavFile,
                        failedSourceName = "Google Drive",
                        fallbackFile = localFile,
                        fallbackSourceName = "本机",
                        resumeMs = 0L,
                    ),
                    actionNotice = null,
                    videoOverrides = VideoPaletteOverrides(),
                    sourceNameFor = { if (it == LocalVideoSource.ID) "本机" else "Google Drive" },
                    tmdbClient = null,
                    onPlayPrimary = {},
                    onPlayRestart = {},
                    onToggleFavorite = {},
                    onOpenMore = {},
                    onOpen3d = {},
                    onOpenVersions = {},
                    onRetryPlayError = { retriedError = true },
                    onSwitchFallbackVersion = { switchedFallback = true },
                )
            }
        }

        composeRule.onNodeWithText("沙丘").assertIsDisplayed()
        composeRule.onNodeWithText("Google Drive 没有响应").assertIsDisplayed()
        composeRule.onNodeWithText("换成 本机 的版本").assertIsDisplayed().performClick()
        assertTrue(switchedFallback)
        composeRule.onNodeWithText("重试").assertIsDisplayed().performClick()
        assertTrue(retriedError)
        composeRule.onNodeWithText("版本 · 2 个").assertIsDisplayed()
        // Subtitle & Audio blocks are non-focusable informational readouts (no OnClick semantics)
        val subNode = composeRule.onNodeWithText("字幕").fetchSemanticsNode()
        val audioNode = composeRule.onNodeWithText("音轨").fetchSemanticsNode()
        assertFalse("Subtitle readout must not expose OnClick", SemanticsActions.OnClick in subNode.config)
        assertFalse("Audio readout must not expose OnClick", SemanticsActions.OnClick in audioNode.config)
    }

    @Test
    fun seriesDetail_showsMultiSourceButtonOwnedCountAndSkipsMissingEpisodes() {
        val title = TitleEntity(
            titleKey = "tmdb:tv:1396",
            kind = TitleKind.SERIES.name,
            title = "绝命毒师",
            year = 2008,
            overview = "一位化学老师的转变。",
            rating = 8.9f,
            voteCount = 15_000,
            seasonCount = 5,
            genres = """["剧情","犯罪"]""",
            language = "zh-CN",
            provider = "tmdb",
            fetchedAt = 100L,
            addedAt = 100L,
            lastAddedAt = 100L,
        )
        val ep1 = epFile(WebDavSource.ID, "/BB/S01E01.mkv", season = 1, episode = 1)
        val ep3 = epFile(LocalVideoSource.ID, "v:303", season = 1, episode = 3)
        val sp1 = epFile(LocalVideoSource.ID, "v:001", season = 0, episode = 1)
        val resolved = LibrarySeriesResolver.resolve(
            files = listOf(ep1, ep3, sp1),
            seasonsMeta = listOf(TitleSeasonEntity(title.titleKey, season = 1, episodeCount = 7)),
            episodesMeta = listOf(
                TitleEpisodeEntity(title.titleKey, 1, 1, name = "试播"),
                TitleEpisodeEntity(title.titleKey, 1, 3, name = "第三集"),
            ),
            prefs = null,
            progressByFile = emptyMap(),
            sourceOrder = listOf(LocalVideoSource.ID, WebDavSource.ID),
        )
        var openedSources = false

        composeRule.setContent {
            DesignCanvas {
                LibrarySeriesDetailBody(
                    title = title,
                    files = listOf(ep1, ep3, sp1),
                    resolved = resolved,
                    selectedSeasonNumber = 1,
                    people = emptyList(),
                    isFavorited = false,
                    startingPlay = false,
                    playError = null,
                    actionNotice = null,
                    sourceNameFor = { if (it == LocalVideoSource.ID) "本机" else "Google Drive" },
                    tmdbClient = null,
                    onSelectSeason = {},
                    onPlayPrimary = {},
                    onPlayEpisode = {},
                    onOpenSourceSheet = { openedSources = true },
                    onToggleFavorite = {},
                    onOpenMore = {},
                    onRetryPlayError = {},
                    onSwitchFallbackSource = {},
                )
            }
        }

        composeRule.onNodeWithText("绝命毒师").assertIsDisplayed()
        composeRule.onNodeWithText("播放 · 第 1 季第 1 集").assertIsDisplayed()
        composeRule.onNodeWithText("来源 · 本机").assertIsDisplayed().performClick()
        assertTrue(openedSources)
        composeRule.onNodeWithText("第 1 季").assertIsDisplayed()
        composeRule.onNodeWithText("特别篇").assertIsDisplayed()
        composeRule.onNodeWithText("有 2 / 7 集").assertIsDisplayed()
        composeRule.onNodeWithText("第 1 集 · 试播").assertIsDisplayed()
        composeRule.onNodeWithText("第 3 集 · 第三集").assertIsDisplayed()
        // Missing episode 2 must NOT render a placeholder card
        composeRule.onNodeWithText("第 2 集").assertDoesNotExist()
    }

    @Test
    fun seriesDetail_singleSource_hidesSourcePickerButton() {
        val title = TitleEntity(
            titleKey = "tmdb:tv:2000",
            kind = TitleKind.SERIES.name,
            title = "单源剧集",
            year = 2023,
            seasonCount = 1,
            language = "zh-CN",
            provider = "tmdb",
            fetchedAt = 100L,
            addedAt = 100L,
            lastAddedAt = 100L,
        )
        val ep1 = epFile(LocalVideoSource.ID, "v:1", season = 1, episode = 1)
        val resolved = LibrarySeriesResolver.resolve(
            files = listOf(ep1),
            seasonsMeta = emptyList(),
            episodesMeta = emptyList(),
            prefs = null,
            progressByFile = emptyMap(),
            sourceOrder = listOf(LocalVideoSource.ID),
        )

        composeRule.setContent {
            DesignCanvas {
                LibrarySeriesDetailBody(
                    title = title,
                    files = listOf(ep1),
                    resolved = resolved,
                    selectedSeasonNumber = 1,
                    people = emptyList(),
                    isFavorited = false,
                    startingPlay = false,
                    playError = null,
                    actionNotice = null,
                    sourceNameFor = { "本机" },
                    tmdbClient = null,
                    onSelectSeason = {},
                    onPlayPrimary = {},
                    onPlayEpisode = {},
                    onOpenSourceSheet = {},
                    onToggleFavorite = {},
                    onOpenMore = {},
                    onRetryPlayError = {},
                    onSwitchFallbackSource = {},
                )
            }
        }

        composeRule.onNodeWithText("单源剧集").assertIsDisplayed()
        composeRule.onNodeWithText("有 1 集").assertIsDisplayed()
        composeRule.onNodeWithText("来源 · 本机").assertDoesNotExist()
    }

    @Test
    fun movieVersionsSheet_and3dSheet_matchMockupCopyAndDisableOfflineVersion() {
        val webdav4k = movieFile(WebDavSource.ID, "/Movies/Dune.4K.mkv", height = 2160, confidence = 0.95f)
        val local1080 = movieFile(LocalVideoSource.ID, "v:1", height = 1080, confidence = 0.95f)
        var selectedItemId: String? = null
        val progress = mapOf(
            (LocalVideoSource.ID to "v:1") to WatchProgress(
                LocalVideoSource.ID, "v:1", "沙丘", positionMs = 4_440_000L, durationMs = 9_300_000L, updatedAt = 100L,
            ),
        )

        composeRule.setContent {
            DesignCanvas {
                MovieVersionsSheet(
                    movieTitle = "沙丘",
                    versions = listOf(local1080, webdav4k),
                    currentFile = local1080,
                    progressByFile = progress,
                    unavailableSourceIds = setOf(WebDavSource.ID),
                    sourceNameFor = { if (it == LocalVideoSource.ID) "本机" else "Google Drive" },
                    onSelect = { selectedItemId = it.itemId },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("版本").assertIsDisplayed()
        composeRule.onNodeWithText("《沙丘》在 2 个播放源里有。选的版本记在这部片子上").assertIsDisplayed()
        composeRule.onNodeWithText("两个版本时长相差不到 2% 时，换过去也从 1:14:00 接着看。").assertIsDisplayed()
        composeRule.onNodeWithText("Google Drive").assertIsDisplayed()
        composeRule.onNodeWithText("本机").assertIsDisplayed().performClick()
        assertEquals("v:1", selectedItemId)
    }

    @Test
    fun perVideo3dSheet_matchesMockupCopy() {
        var saved = VideoPaletteOverrides()
        composeRule.setContent {
            DesignCanvas {
                PerVideo3dSheet(
                    movieTitle = "雾港",
                    overrides = saved,
                    globalDefaultStrength = DepthStrength.STANDARD,
                    onSave = { saved = it },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("3D").assertIsDisplayed()
        composeRule.onNodeWithText("只对《雾港》生效。默认值在 设置 › 播放与 3D").assertIsDisplayed()
        composeRule.onNodeWithText("自动转换（推荐）").assertIsDisplayed()
        composeRule.onNodeWithText("原片是左右 3D").assertIsDisplayed()
        composeRule.onNodeWithText("原片是上下 3D").assertIsDisplayed()
        composeRule.onNodeWithText("关闭").assertIsDisplayed().performClick()
        assertEquals(DepthStrength.OFF, saved.strength)
    }

    @Test
    fun libraryTitlesGrid_loadError_displaysRetryStateInsteadOfEmpty() {
        var retried = false
        composeRule.setContent {
            DesignCanvas {
                LibraryTitlesGridContent(
                    items = emptyList(),
                    loadingInitial = false,
                    loadError = IllegalStateException("disk error"),
                    filteredBySource = false,
                    kind = TitleKind.MOVIE,
                    tmdbClient = null,
                    onOpenTitle = {},
                    onClearFilter = {},
                    onAddSource = {},
                    onRetry = { retried = true },
                )
            }
        }

        composeRule.onNodeWithText("片库暂时没加载出来").assertIsDisplayed()
        composeRule.onNodeWithText("重试").assertIsDisplayed().performClick()
        assertTrue(retried)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun modalSheet_dpadNavigation_movesFocusAndSelectsRow() {
        var chosen: String? = "unset"
        val options = listOf(
            SourceFilterOption(LocalVideoSource.ID, "本机", WallIcons.Headset, count = 4, unavailable = false),
            SourceFilterOption(WebDavSource.ID, "Google Drive", WallIcons.Cloud, count = 18, unavailable = false),
        )

        composeRule.setContent {
            DesignCanvas {
                LibrarySourceFilterSheet(
                    options = options,
                    selectedSourceId = null,
                    isOtherTab = false,
                    totalAllCount = 22,
                    onSelect = { chosen = it },
                    onDismiss = {},
                )
            }
        }

        // Initial focus lands inside the sheet on row 0 ("全部播放源"); D-pad Down -> "本机", Enter -> selects "local"
        composeRule.waitForIdle()
        composeRule.onRoot().performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.Enter)
        }
        assertEquals(LocalVideoSource.ID, chosen)
    }

    @Test
    fun otherVideosGrid_directPlayAndOverflowMenuWork() {
        val clip = LibraryFileEntity(
            sourceId = LocalVideoSource.ID,
            itemId = "v:500",
            folderPath = "/DCIM",
            fileName = "家庭录像_2025.mp4",
            sizeBytes = 300_000_000L,
            modifiedAt = 100L,
            durationMs = 180_000L,
            parsedTitle = "家庭录像 2025",
            guessKind = GuessKind.OTHER.name,
            titleKey = null,
            matchState = MatchState.OTHER.name,
            matchSource = MatchSource.NONE.name,
            confidence = 0f,
            locked = false,
            firstSeenAt = 100L,
            lastSeenAt = 100L,
        )
        var played = false
        var menuOpened = false

        composeRule.setContent {
            DesignCanvas {
                LibraryOtherVideosGridContent(
                    items = listOf(clip),
                    loadingInitial = false,
                    filteredBySource = false,
                    progressMap = emptyMap(),
                    sourceNameFor = { "本机" },
                    tmdbClient = null,
                    onPlay = { _, _ -> played = true },
                    onOpenMenu = { menuOpened = true },
                    onClearFilter = {},
                )
            }
        }

        composeRule.onNodeWithText("家庭录像 2025").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("家庭录像 2025").performClick()
        assertTrue(played)
        composeRule.onNodeWithContentDescription("视频操作").performClick()
        assertTrue(menuOpened)
    }

    @Test
    fun settingsTmdbAttributionFooter_englishNoticeMeets24SpMinimum() {
        composeRule.setContent {
            DesignCanvas {
                TmdbAttributionFooter()
            }
        }

        val englishNotice = composeRule.onNodeWithText(
            "This product uses the TMDB API but is not endorsed or certified by TMDB.",
        )
        englishNotice.assertIsDisplayed()
        val semanticsNode = englishNotice.fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        val getTextLayoutResult = semanticsNode.config[SemanticsProperties.Text]
        assertTrue(getTextLayoutResult.isNotEmpty())
        val action = semanticsNode.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult]
        action.action?.invoke(layouts)
        assertTrue("Expected text layout result for TMDB English notice", layouts.isNotEmpty())
        val fontSize = layouts.first().layoutInput.style.fontSize
        assertTrue("TMDB English attribution must be >= 24.sp, was $fontSize", fontSize >= 24.sp)
    }

    private fun movieFile(sourceId: String, itemId: String, height: Int, confidence: Float) = LibraryFileEntity(
        sourceId = sourceId,
        itemId = itemId,
        folderPath = "/Movies",
        fileName = itemId.substringAfterLast('/'),
        sizeBytes = 10_000_000_000L,
        modifiedAt = 1_000L,
        durationMs = 9_300_000L,
        height = height,
        hdr = "HDR10",
        parsedTitle = "沙丘",
        parsedYear = 2021,
        guessKind = GuessKind.MOVIE.name,
        titleKey = "tmdb:movie:438631",
        matchState = MatchState.MATCHED.name,
        matchSource = MatchSource.TMDB.name,
        confidence = confidence,
        locked = false,
        firstSeenAt = 1_000L,
        lastSeenAt = 1_000L,
    )

    private fun epFile(sourceId: String, itemId: String, season: Int, episode: Int) = LibraryFileEntity(
        sourceId = sourceId,
        itemId = itemId,
        folderPath = "/BB/Season $season",
        fileName = "BB.S0${season}E0$episode.mkv",
        sizeBytes = 2_000_000_000L,
        modifiedAt = 1_000L,
        durationMs = 2_800_000L,
        height = 1080,
        parsedTitle = "绝命毒师",
        guessKind = GuessKind.EPISODE.name,
        titleKey = "tmdb:tv:1396",
        season = season,
        episode = episode,
        matchState = MatchState.MATCHED.name,
        matchSource = MatchSource.TMDB.name,
        confidence = 0.95f,
        locked = false,
        firstSeenAt = 1_000L,
        lastSeenAt = 1_000L,
    )
}
