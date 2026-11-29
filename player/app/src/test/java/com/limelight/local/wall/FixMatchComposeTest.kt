package com.limelight.local.wall

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import com.limelight.local.VideoPaletteOverrides
import com.limelight.local.library.FixMatchApplyResult
import com.limelight.local.library.FixMatchBatchScope
import com.limelight.local.library.FixMatchCandidate
import com.limelight.local.library.FixMatchEpisodePreview
import com.limelight.local.library.FixMatchIdLookupResult
import com.limelight.local.library.FixMatchSearchResult
import com.limelight.local.library.FixMatchUndoToken
import com.limelight.local.library.GuessKind
import com.limelight.local.library.LibraryFileEntity
import com.limelight.local.library.LibraryTitleCardRow
import com.limelight.local.library.MatchSource
import com.limelight.local.library.MatchState
import com.limelight.local.library.TitleEntity
import com.limelight.local.library.TitleKind
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.WebDavSource
import com.limelight.local.stream.PhoneInputCopy
import com.limelight.local.stream.PhoneInputErrorHelper
import com.limelight.local.stream.PhoneInputServer
import com.limelight.local.stream.XmlStringLookup
import kotlinx.coroutines.CompletableDeferred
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
class FixMatchComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun sampleFile(
        sourceId: String = LocalVideoSource.ID,
        itemId: String = "v:1",
        folderPath: String = "/电影",
        fileName: String = "Fog.Harbor.1998.1080p.mkv",
        parsedTitle: String = "雾港",
        parsedYear: Int? = 1998,
        titleKey: String? = "tmdb:movie:100",
        season: Int? = null,
        episode: Int? = null,
        confidence: Float = 0.68f,
    ) = LibraryFileEntity(
        sourceId = sourceId,
        itemId = itemId,
        folderPath = folderPath,
        fileName = fileName,
        sizeBytes = 2_400_000_000L,
        modifiedAt = 1000L,
        parsedTitle = parsedTitle,
        parsedYear = parsedYear,
        guessKind = if (season != null) GuessKind.EPISODE.name else GuessKind.MOVIE.name,
        titleKey = titleKey,
        season = season,
        episode = episode,
        matchState = if (titleKey != null) MatchState.MATCHED.name else MatchState.UNMATCHED.name,
        matchSource = MatchSource.TMDB.name,
        confidence = confidence,
        locked = false,
        firstSeenAt = 1000L,
        lastSeenAt = 1000L,
    )

    private fun dummyUndoToken() = FixMatchUndoToken(
        previousFiles = emptyList(),
        previousPrefs = emptyMap(),
        previousTitleKey = "tmdb:movie:100",
        newTitleKey = "tmdb:movie:200",
        isMarkedOther = false,
    )

    @Test
    fun fixMatchSheet_showsSearchingThenCandidatesWithCurrentBadge_andSwitchesKind() {
        val searchGate = CompletableDeferred<FixMatchSearchResult>()
        val queries = mutableListOf<Pair<String, TitleKind>>()
        val file = sampleFile(titleKey = "tmdb:movie:100")

        composeRule.setContent {
            DesignCanvas {
                FixMatchSheet(
                    targetFile = file,
                    sourceName = "本机",
                    sourceNameFor = { "本机" },
                    onSearch = { q, kind ->
                        queries += q to kind
                        if (kind == TitleKind.MOVIE) {
                            searchGate.await()
                        } else {
                            FixMatchSearchResult.Success(
                                listOf(
                                    FixMatchCandidate("501", TitleKind.SERIES, "雾港剧版", null, 2021, listOf("悬疑"), "海岸悬疑剧", null),
                                ),
                            )
                        }
                    },
                    onLookupById = { _, _ -> FixMatchIdLookupResult.NotFound },
                    onFindBatchScope = { FixMatchBatchScope(it, emptyList(), null) },
                    onApplyCandidate = { _, c, _ ->
                        FixMatchApplyResult.Applied(c.titleKey, c.title, c.year, 1, c.kind, undoToken = dummyUndoToken())
                    },
                    onMarkOther = { _, _ -> FixMatchApplyResult.NotFound },
                    onPreviewEpisode = { _, s, e -> FixMatchEpisodePreview(s, e, null, emptyList()) },
                    onAdjustEpisode = { _, _, _ -> FixMatchApplyResult.NotFound },
                    onApplied = {},
                    onDismiss = {},
                )
            }
        }

        // #searching state visible while request is in flight
        composeRule.onNodeWithText("正在问 TMDB…").assertIsDisplayed()

        // Complete search -> #default candidate list renders with "现在是这个" badge
        searchGate.complete(
            FixMatchSearchResult.Success(
                listOf(
                    FixMatchCandidate("100", TitleKind.MOVIE, "雾港", null, 1998, listOf("剧情", "悬疑"), "老码头一夜大雾", null),
                    FixMatchCandidate("200", TitleKind.MOVIE, "雾港归途", null, 2025, listOf("剧情"), "二十年后重返码头", null),
                ),
            ),
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("雾港").assertIsDisplayed()
        composeRule.onNodeWithText("1998 · 电影 · 剧情 / 悬疑").assertIsDisplayed()
        composeRule.onNodeWithText("现在是这个").assertIsDisplayed()
        composeRule.onNodeWithText("雾港归途").assertIsDisplayed()

        // Switching to "剧集" triggers series search
        composeRule.onNodeWithText("剧集").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("雾港剧版").assertIsDisplayed()
        assertEquals(TitleKind.SERIES, queries.last().second)
    }

    @Test
    fun fixMatchSheet_byIdKeypad_entersDigits_autoLookupsAndHandles404() {
        val lookedUp = mutableListOf<Pair<String, TitleKind>>()
        val file = sampleFile()

        composeRule.setContent {
            DesignCanvas {
                FixMatchSheet(
                    targetFile = file,
                    sourceName = "本机",
                    sourceNameFor = { "本机" },
                    idLookupDebounceMs = 0L,
                    onSearch = { _, _ -> FixMatchSearchResult.Success(emptyList()) },
                    onLookupById = { digits, kind ->
                        lookedUp += digits to kind
                        if (digits == "123") {
                            FixMatchIdLookupResult.Found(
                                FixMatchCandidate("123", kind, "深海雾港", null, 2001, listOf("剧情"), "编号匹配成功", null),
                            )
                        } else {
                            FixMatchIdLookupResult.NotFound
                        }
                    },
                    onFindBatchScope = { FixMatchBatchScope(it, emptyList(), null) },
                    onApplyCandidate = { _, c, _ ->
                        FixMatchApplyResult.Applied(c.titleKey, c.title, c.year, 1, c.kind, undoToken = dummyUndoToken())
                    },
                    onMarkOther = { _, _ -> FixMatchApplyResult.NotFound },
                    onPreviewEpisode = { _, s, e -> FixMatchEpisodePreview(s, e, null, emptyList()) },
                    onAdjustEpisode = { _, _, _ -> FixMatchApplyResult.NotFound },
                    onApplied = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("按 TMDB 编号找").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("在 TMDB 网页地址里：themoviedb.org/movie/1234567").assertIsDisplayed()

        composeRule.onNodeWithText("1").performClick()
        composeRule.onNodeWithText("2").performClick()
        composeRule.onNodeWithText("3").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("123").assertIsDisplayed()
        composeRule.onNodeWithText("找到了，点它就改：").assertIsDisplayed()
        composeRule.onNodeWithText("深海雾港").assertIsDisplayed()

        // Tap another digit -> 1234 -> 404 message
        composeRule.onNodeWithText("4").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("TMDB 上没有这个编号的电影").assertIsDisplayed()

        // Clear resets readout
        composeRule.onNodeWithText("清空").performClick()
        composeRule.waitForIdle()
        assertTrue(lookedUp.any { it.first == "123" })
    }

    @Test
    fun fixMatchSheet_scopePrompt_showsAllAndOnlyOne_andDispatchesSelection() {
        var appliedAllFlag: Boolean? = null
        val target = sampleFile(itemId = "e1", folderPath = "/剧集/潮汐 S02", season = 2, episode = 1)
        val siblings = (2..6).map { i ->
            sampleFile(itemId = "e$i", folderPath = "/剧集/潮汐 S02", season = 2, episode = i)
        }

        composeRule.setContent {
            DesignCanvas {
                FixMatchSheet(
                    targetFile = target,
                    sourceName = "NAS",
                    sourceNameFor = { "NAS" },
                    onSearch = { _, _ ->
                        FixMatchSearchResult.Success(
                            listOf(FixMatchCandidate("888", TitleKind.SERIES, "潮汐", null, 2022, listOf("悬疑"), "海岸悬疑", null)),
                        )
                    },
                    onLookupById = { _, _ -> FixMatchIdLookupResult.NotFound },
                    onFindBatchScope = { FixMatchBatchScope(target, siblings, "剧集/潮汐 S02", commonSeason = 2) },
                    onApplyCandidate = { _, c, all ->
                        appliedAllFlag = all
                        FixMatchApplyResult.Applied(c.titleKey, c.title, c.year, if (all) 6 else 1, c.kind, undoToken = dummyUndoToken())
                    },
                    onMarkOther = { _, _ -> FixMatchApplyResult.NotFound },
                    onPreviewEpisode = { _, s, e -> FixMatchEpisodePreview(s, e, null, emptyList()) },
                    onAdjustEpisode = { _, _, _ -> FixMatchApplyResult.NotFound },
                    onApplied = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("潮汐").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("把这 6 个文件都认成《潮汐》？").assertIsDisplayed()
        composeRule.onNodeWithText("它们在同一个文件夹「剧集/潮汐 S02」里，文件名都按第 2 季编号。").assertIsDisplayed()
        composeRule.onNodeWithText("都改").assertIsDisplayed()
        composeRule.onNodeWithText("只改这一个").assertIsDisplayed()
        composeRule.onNodeWithText("都改").performClick()
        composeRule.waitForIdle()

        assertEquals(true, appliedAllFlag)
    }

    @Test
    fun fixMatchSheet_episodeStepper_updatesPreviewAndShowsConflictNotice() {
        var confirmedPair: Pair<Int, Int>? = null
        val target = sampleFile(
            sourceId = LocalVideoSource.ID,
            itemId = "ep_local",
            fileName = "Tide.S02E04.mkv",
            titleKey = "tmdb:tv:300",
            season = 2,
            episode = 4,
        )
        val existingOnNas = sampleFile(
            sourceId = WebDavSource.ID,
            itemId = "ep_nas",
            fileName = "Tide.S02E05.mkv",
            titleKey = "tmdb:tv:300",
            season = 2,
            episode = 5,
        )

        composeRule.setContent {
            DesignCanvas {
                FixMatchSheet(
                    targetFile = target,
                    sourceName = "本机",
                    sourceNameFor = { if (it == WebDavSource.ID) "NAS" else "本机" },
                    initialMode = FixMatchInitialMode.EPISODE_NUMBER,
                    onSearch = { _, _ -> FixMatchSearchResult.Success(emptyList()) },
                    onLookupById = { _, _ -> FixMatchIdLookupResult.NotFound },
                    onFindBatchScope = { FixMatchBatchScope(it, emptyList(), null) },
                    onApplyCandidate = { _, _, _ -> FixMatchApplyResult.NotFound },
                    onMarkOther = { _, _ -> FixMatchApplyResult.NotFound },
                    onPreviewEpisode = { _, s, e ->
                        if (s == 2 && e == 5) {
                            FixMatchEpisodePreview(2, 5, "沉船", listOf(existingOnNas))
                        } else {
                            FixMatchEpisodePreview(s, e, "起雾", emptyList())
                        }
                    },
                    onAdjustEpisode = { _, s, e ->
                        confirmedPair = s to e
                        FixMatchApplyResult.Applied("tmdb:tv:300", "潮汐", null, 1, TitleKind.SERIES, s, e, dummyUndoToken())
                    },
                    onApplied = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("这是第几季第几集").assertIsDisplayed()
        composeRule.onNodeWithText("第 2 季第 4 集 · 起雾").assertIsDisplayed()

        // Step episode 4 -> 5
        composeRule.onNodeWithContentDescription("集+").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("第 2 季第 5 集 · 沉船").assertIsDisplayed()
        composeRule.onNodeWithText("这一集已经有 1 个文件（NAS），改完会变成它的另一个版本。").assertIsDisplayed()

        composeRule.onNodeWithText("就是这一集").performClick()
        composeRule.waitForIdle()
        assertEquals(2 to 5, confirmedPair)
    }

    @Test
    fun fixMatchUndoBanner_handlesUndoClick() {
        var undone = false
        val toast = FixMatchUndoToastState(
            id = 1,
            message = "已改成《雾港》（1998）",
            undoToken = dummyUndoToken(),
        )
        composeRule.setContent {
            DesignCanvas {
                FixMatchUndoBanner(
                    toast = toast,
                    onUndo = { undone = true },
                    onTimeout = {},
                )
            }
        }
        composeRule.onNodeWithText("已改成《雾港》（1998）").assertIsDisplayed()
        composeRule.onNodeWithText("撤销").performClick()
        assertTrue(undone)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun fixMatchSheet_insideModalFocusHost_trapsFocusAndRestoresOnClose() {
        var open by mutableStateOf(false)
        val cards = listOf(
            LibraryTitleCardRow("tmdb:movie:1", TitleKind.MOVIE.name, "沙丘", 2021, 8.2f, 5000, null, 200L),
            LibraryTitleCardRow("tmdb:movie:2", TitleKind.MOVIE.name, "银翼杀手", 2017, 8.0f, 5000, null, 100L),
        )
        val file = sampleFile()

        composeRule.setContent {
            DesignCanvas {
                LibraryModalFocusHost(
                    hasOpenSheet = open,
                    modifier = Modifier.fillMaxSize(),
                    content = {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(2),
                            modifier = Modifier.fillMaxSize().focusRestorer(),
                        ) {
                            items(cards, key = { it.titleKey }) { row ->
                                LibraryPosterCard(
                                    title = row.title,
                                    year = row.year,
                                    titleKey = row.titleKey,
                                    posterUrl = null,
                                    tmdbClient = null,
                                    onClick = {},
                                    width = 172.dp,
                                    height = 258.dp,
                                )
                            }
                        }
                    },
                    modal = {
                        FixMatchSheet(
                            targetFile = file,
                            sourceName = "本机",
                            sourceNameFor = { "本机" },
                            onSearch = { _, _ ->
                                FixMatchSearchResult.Success(
                                    listOf(FixMatchCandidate("100", TitleKind.MOVIE, "雾港", null, 1998, emptyList(), null, null)),
                                )
                            },
                            onLookupById = { _, _ -> FixMatchIdLookupResult.NotFound },
                            onFindBatchScope = { FixMatchBatchScope(it, emptyList(), null) },
                            onApplyCandidate = { _, _, _ -> FixMatchApplyResult.NotFound },
                            onMarkOther = { _, _ -> FixMatchApplyResult.NotFound },
                            onPreviewEpisode = { _, s, e -> FixMatchEpisodePreview(s, e, null, emptyList()) },
                            onAdjustEpisode = { _, _, _ -> FixMatchApplyResult.NotFound },
                            onApplied = {},
                            onDismiss = { open = false },
                        )
                    },
                )
            }
        }

        // Focus background card before opening modal
        composeRule.onNodeWithContentDescription("沙丘").requestFocus()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("沙丘").assertIsFocused()

        // Open FixMatchSheet -> background loses focus and D-pad cannot escape back to grid
        open = true
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("沙丘").assertIsNotFocused()
        repeat(8) {
            composeRule.onRoot().performKeyInput { pressKey(Key.DirectionDown) }
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithContentDescription("沙丘").assertIsNotFocused()
        composeRule.onNodeWithContentDescription("银翼杀手").assertIsNotFocused()

        // Close modal -> focus restores cleanly to background card
        open = false
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("沙丘").assertIsFocused()
    }

    @Test
    fun entryPoints_movieDetailLowConfidenceAndInfoRow_invokeFixMatch() {
        var movieFixClicks = 0
        val file = sampleFile(confidence = 0.65f)
        val movieTitle = TitleEntity(
            titleKey = "tmdb:movie:100",
            kind = TitleKind.MOVIE.name,
            tmdbId = "100",
            title = "雾港",
            year = 1998,
            language = "zh-CN",
            provider = "TMDB",
            fetchedAt = 1000L,
            addedAt = 1000L,
            lastAddedAt = 1000L,
        )

        composeRule.setContent {
            DesignCanvas {
                LibraryMovieDetailBody(
                    title = movieTitle,
                    files = listOf(file),
                    selectedFile = file,
                    selectedProgress = null,
                    effectiveResumeMs = 0L,
                    people = emptyList(),
                    isFavorited = false,
                    startingPlay = false,
                    playError = null,
                    actionNotice = null,
                    videoOverrides = VideoPaletteOverrides(),
                    sourceNameFor = { "本机" },
                    tmdbClient = null,
                    onPlayPrimary = {},
                    onPlayRestart = {},
                    onToggleFavorite = {},
                    onOpenMore = {},
                    onOpenFixMatch = { movieFixClicks++ },
                    onOpen3d = {},
                    onOpenVersions = {},
                    onRetryPlayError = {},
                    onSwitchFallbackVersion = {},
                )
            }
        }
        composeRule.onNodeWithText("自动认的，不太有把握").assertIsDisplayed()
        composeRule.onNodeWithText("改一下").performClick()
        assertEquals(1, movieFixClicks)

        // Info section "资料" row (below fold in LazyColumn) also exposes "认错了，改一下"
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("认错了，改一下"))
        composeRule.onNodeWithText("认错了，改一下").performClick()
        assertEquals(2, movieFixClicks)
    }

    @Test
    fun entryPoints_settingsUnmatchedFileRow_displaysSourceFolderAndInvokesFixMatch() {
        var settingsFixClicks = 0
        val otherFile = sampleFile(titleKey = null, fileName = "Mystery.Clip.mkv", folderPath = "/下载")
        composeRule.setContent {
            DesignCanvas {
                Column {
                    SettingsUnmatchedFileRow(
                        file = otherFile,
                        sourceName = "NAS",
                        onFixMatch = { settingsFixClicks++ },
                    )
                }
            }
        }
        composeRule.onNodeWithText("Mystery.Clip.mkv").assertIsDisplayed()
        composeRule.onNodeWithText("NAS · /下载").assertIsDisplayed()
        // Row + trailing pill must expose a SINGLE clickable target (no nested clickable button)
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(1)
        composeRule.onNodeWithText("认一下").performClick()
        assertEquals(1, settingsFixClicks)
    }

    @Test
    fun fixMatchSheet_returningFromByIdToSearch_reusesCachedResultsWithoutRequerying() {
        var searchCalls = 0
        val file = sampleFile()

        composeRule.setContent {
            DesignCanvas {
                FixMatchSheet(
                    targetFile = file,
                    sourceName = "本机",
                    sourceNameFor = { "本机" },
                    onSearch = { _, _ ->
                        searchCalls++
                        FixMatchSearchResult.Success(
                            listOf(FixMatchCandidate("100", TitleKind.MOVIE, "雾港", null, 1998, listOf("剧情"), "老码头", null)),
                        )
                    },
                    onLookupById = { _, _ -> FixMatchIdLookupResult.NotFound },
                    onFindBatchScope = { FixMatchBatchScope(it, emptyList(), null) },
                    onApplyCandidate = { _, _, _ -> FixMatchApplyResult.NotFound },
                    onMarkOther = { _, _ -> FixMatchApplyResult.NotFound },
                    onPreviewEpisode = { _, s, e -> FixMatchEpisodePreview(s, e, null, emptyList()) },
                    onAdjustEpisode = { _, _, _ -> FixMatchApplyResult.NotFound },
                    onApplied = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()
        assertEquals(1, searchCalls)
        composeRule.onNodeWithText("雾港").assertIsDisplayed()

        // Navigate to #byid and click "取消" to return to SEARCH -> must NOT re-query TMDB
        composeRule.onNodeWithText("按 TMDB 编号找").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("取消").performClick()
        composeRule.waitForIdle()

        assertEquals(1, searchCalls)
        composeRule.onNodeWithText("雾港").assertIsDisplayed()
    }

    @Test
    fun fixMatchSheet_rendersDedicatedKeyRejectedAndKeyMissingCopy() {
        var returnRejected by mutableStateOf(true)
        val events = mutableListOf<String>()
        val file = sampleFile()

        composeRule.setContent {
            DesignCanvas {
                FixMatchSheet(
                    targetFile = file,
                    sourceName = "本机",
                    sourceNameFor = { "本机" },
                    idLookupDebounceMs = 0L,
                    onRetryProbe = { events += "probe" },
                    onSearch = { _, _ ->
                        events += "search"
                        if (returnRejected) FixMatchSearchResult.KeyRejected
                        else FixMatchSearchResult.KeyMissing
                    },
                    onLookupById = { _, _ ->
                        events += "byid"
                        if (returnRejected) FixMatchIdLookupResult.KeyRejected
                        else FixMatchIdLookupResult.Found(
                            FixMatchCandidate("101", TitleKind.MOVIE, "雾港", null, 1998, listOf("剧情"), "老码头", null),
                        )
                    },
                    onFindBatchScope = { FixMatchBatchScope(it, emptyList(), null) },
                    onApplyCandidate = { _, _, _ -> FixMatchApplyResult.NotFound },
                    onMarkOther = { _, _ -> FixMatchApplyResult.NotFound },
                    onPreviewEpisode = { _, s, e -> FixMatchEpisodePreview(s, e, null, emptyList()) },
                    onAdjustEpisode = { _, _, _ -> FixMatchApplyResult.NotFound },
                    onApplied = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("TMDB 密钥无效，请去设置检查或更换").assertIsDisplayed()
        assertEquals(listOf("search"), events)

        // Clicking 「重试」 on KeyRejected in #default forces onRetryProbe BEFORE re-searching
        returnRejected = false
        composeRule.onNodeWithText("重试").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("这个版本没有内置密钥，可以填自己的").assertIsDisplayed()
        assertEquals(listOf("search", "probe", "search"), events)

        // Same forced probe on KeyRejected in #byid mode
        returnRejected = true
        events.clear()
        composeRule.onNodeWithText("按 TMDB 编号找").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1").performClick()
        composeRule.onNodeWithText("0").performClick()
        composeRule.onNodeWithText("1").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("TMDB 密钥无效，请去设置检查或更换").assertIsDisplayed()
        assertTrue(events.isNotEmpty() && events.all { it == "byid" })

        events.clear()
        returnRejected = false
        composeRule.onNodeWithText("重试").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("雾港").assertIsDisplayed()
        assertEquals(listOf("probe", "byid"), events)
    }

    @Test
    fun entryPoints_otherVideoMenuSheet_exposesIdentifyAction() {
        var otherFixClicks = 0
        val otherFile = sampleFile(titleKey = null, fileName = "Mystery.Clip.mkv", folderPath = "/下载")
        composeRule.setContent {
            DesignCanvas {
                OtherVideoMenuSheet(
                    file = otherFile,
                    progress = null,
                    onPlay = {},
                    onToggleWatched = {},
                    onFixMatch = { otherFixClicks++ },
                    onDismiss = {},
                )
            }
        }
        composeRule.onAllNodesWithText("认一下")[0].performClick()
        assertEquals(1, otherFixClicks)
    }

    @Test
    fun phoneInputCopy_fixMatchMode_hasLocalizedStringsAndNoTechnicalJargon() {
        val copy = PhoneInputCopy.from(XmlStringLookup, PhoneInputServer.Mode.FIX_MATCH_QUERY)
        assertTrue(copy.heading.isNotBlank())
        assertTrue(copy.submitLabel.isNotBlank())
        assertFalse(copy.heading.contains("刮削"))
        assertFalse(copy.hint.contains("刮削"))
        val actionLabel = PhoneInputErrorHelper.actionLabel(XmlStringLookup, PhoneInputServer.Mode.FIX_MATCH_QUERY)
        assertTrue(actionLabel.isNotBlank())
    }
}
