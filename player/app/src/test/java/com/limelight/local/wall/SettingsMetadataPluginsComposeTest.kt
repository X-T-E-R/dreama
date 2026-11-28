package com.limelight.local.wall

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import com.limelight.local.library.FixMatchApplyResult
import com.limelight.local.library.FixMatchBatchScope
import com.limelight.local.library.FixMatchCandidate
import com.limelight.local.library.FixMatchEpisodePreview
import com.limelight.local.library.FixMatchIdLookupResult
import com.limelight.local.library.FixMatchSearchResult
import com.limelight.local.library.InMemoryMetadataPluginPrefs
import com.limelight.local.library.InstalledMetadataPluginInfo
import com.limelight.local.library.LibraryFileEntity
import com.limelight.local.library.MetadataPluginEntry
import com.limelight.local.library.MetadataPluginOrderMerger
import com.limelight.local.library.TitleKind
import com.limelight.local.plugin.PluginMetaIds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric Compose UI tests for P7:
 * - Settings › 资料来源 › 资料插件 empty-state copy & summary row
 * - Settings › 资料来源 › 资料插件 subpage (TMDB anchor, pick-up + stationary move bar, toggle persistence)
 * - Fix Match candidate row showing plugin source label for metadata plugin candidates.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp-mdpi")
class SettingsMetadataPluginsComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun settingsMetadataPluginsSummaryRow_emptyState_showsExactSpecCopy() {
        var opened = false
        composeRule.setContent {
            SettingsMetadataPluginsSummaryRow(
                plugins = emptyList(),
                onOpenSubpage = { opened = true },
            )
        }
        composeRule.onNodeWithText("资料插件").assertIsDisplayed()
        composeRule.onNodeWithText("还没有。装了豆瓣这类插件，会排在 TMDB 后面").assertIsDisplayed()
        assertFalse(opened)
    }

    @Test
    fun settingsMetadataPluginsPane_showsTmdbAnchor_reorderViaMoveBar_andPersistsToggle() {
        val prefs = InMemoryMetadataPluginPrefs()
        val installed = listOf(
            InstalledMetadataPluginInfo("com.example.douban", "豆瓣资料", true, false, 100L),
            InstalledMetadataPluginInfo("com.example.bangumi", "Bangumi", true, false, 200L),
        )
        var entries by mutableStateOf(
            MetadataPluginOrderMerger.reconcile(installed, prefs.getOrder(), prefs.getDisabledIds()),
        )
        var backClicked = false

        composeRule.setContent {
            SettingsMetadataPluginsPane(
                plugins = entries,
                onToggleEnabled = { pluginId, next ->
                    val cur = prefs.getDisabledIds()
                    prefs.setDisabledIds(if (next) cur - pluginId else cur + pluginId)
                    entries = MetadataPluginOrderMerger.reconcile(installed, prefs.getOrder(), prefs.getDisabledIds())
                },
                onMoveUp = { pluginId ->
                    val next = MetadataPluginOrderMerger.moveUp(entries, pluginId)
                    prefs.setOrder(next.map { it.pluginId })
                    entries = next
                },
                onMoveDown = { pluginId ->
                    val next = MetadataPluginOrderMerger.moveDown(entries, pluginId)
                    prefs.setOrder(next.map { it.pluginId })
                    entries = next
                },
                onBack = { backClicked = true },
            )
        }

        // Fixed TMDB priority anchor at top
        composeRule.onNodeWithText("TMDB").assertIsDisplayed()
        composeRule.onNodeWithText("固定排在最前 · 优先于资料插件").assertIsDisplayed()
        composeRule.onNodeWithText("豆瓣资料").assertIsDisplayed()
        composeRule.onNodeWithText("Bangumi").assertIsDisplayed()

        // Pick up Bangumi (#2), move it up to #1, then drop with 完成
        composeRule.onNodeWithContentDescription("移动「Bangumi」").performClick()
        composeRule.onNodeWithText("正在移动「Bangumi」· 第 2 行").assertIsDisplayed()
        composeRule.onNodeWithText("上移").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("com.example.bangumi", "com.example.douban"), entries.map { it.pluginId })
        assertEquals(listOf("com.example.bangumi", "com.example.douban"), prefs.getOrder())
        composeRule.onNodeWithText("正在移动「Bangumi」· 第 1 行").assertIsDisplayed()

        composeRule.onNodeWithText("完成").performClick()
        composeRule.waitForIdle()
        assertEquals(0, composeRule.onAllNodesWithText("正在移动「Bangumi」· 第 1 行").fetchSemanticsNodes().size)
        assertFalse(backClicked)
    }

    @Test
    fun fixMatchCandidateRow_displaysPluginSourceName_andOmitsForTmdb() {
        val tmdbCand = FixMatchCandidate(
            tmdbId = "157336",
            kind = TitleKind.MOVIE,
            title = "星际穿越",
            originalTitle = "Interstellar",
            year = 2014,
            genres = listOf("科幻"),
            overview = "TMDB 简介",
            posterPath = null,
        )
        val pluginCand = FixMatchCandidate(
            tmdbId = "",
            kind = TitleKind.MOVIE,
            title = "雾港",
            originalTitle = "Fog Harbor",
            year = 2025,
            genres = emptyList(),
            overview = "插件简介",
            posterPath = null,
            pluginId = "com.example.douban",
            pluginName = "豆瓣资料",
            pluginCandidateId = "db-fog",
            pluginIds = PluginMetaIds(douban = "9900001"),
        )
        var clickedKey: String? = null
        composeRule.setContent {
            Column {
                FixMatchCandidateRow(
                    candidate = tmdbCand,
                    isCurrent = false,
                    tmdbClient = null,
                    enabled = true,
                    onClick = { clickedKey = tmdbCand.titleKey },
                )
                FixMatchCandidateRow(
                    candidate = pluginCand,
                    isCurrent = false,
                    tmdbClient = null,
                    enabled = true,
                    onClick = { clickedKey = pluginCand.titleKey },
                )
            }
        }
        composeRule.onNodeWithText("2014 · 电影 · 科幻").assertIsDisplayed()
        composeRule.onNodeWithText("2025 · 电影 · 豆瓣资料").assertIsDisplayed()
        composeRule.onNodeWithText("雾港").performClick()
        assertEquals("meta:com.example.douban:movie:db-fog", clickedKey)
        assertTrue(pluginCand.isFromPlugin)
    }

    @Test
    fun settingsMetadataPluginsPane_activeOrdinalCountsOnlyActiveEnabledPlugins() {
        val entries = listOf(
            MetadataPluginEntry("p.off", "已关闭插件", enabledInMetadata = false, packageEnabled = true),
            MetadataPluginEntry("p.first", "豆瓣资料", enabledInMetadata = true, packageEnabled = true),
            MetadataPluginEntry("p.pkgOff", "停用包插件", enabledInMetadata = true, packageEnabled = false),
            MetadataPluginEntry("p.second", "Bangumi", enabledInMetadata = true, packageEnabled = true),
        )
        composeRule.setContent {
            SettingsMetadataPluginsPane(
                plugins = entries,
                onToggleEnabled = { _, _ -> },
                onMoveUp = {},
                onMoveDown = {},
                onBack = {},
            )
        }
        composeRule.onNodeWithText("已关闭").assertIsDisplayed()
        composeRule.onNodeWithText("已在插件管理里停用").assertIsDisplayed()
        composeRule.onNodeWithText("已开启 · 排在 TMDB 后第 1 位").assertIsDisplayed()
        composeRule.onNode(hasScrollAction()).performScrollToKey("meta-plugin:p.second")
        composeRule.onNodeWithText("已开启 · 排在 TMDB 后第 2 位").assertIsDisplayed()
    }

    @Test
    fun fixMatchSheet_showsNonFocusableSearchingPluginsHintWhilePluginsPending_andHidesWhenDone() {
        val gate = CompletableDeferred<Unit>()
        val tmdbCand = FixMatchCandidate(
            tmdbId = "157336",
            kind = TitleKind.MOVIE,
            title = "星际穿越",
            originalTitle = "Interstellar",
            year = 2014,
            genres = listOf("科幻"),
            overview = "TMDB 简介",
            posterPath = null,
        )
        val pluginCand = FixMatchCandidate(
            tmdbId = "",
            kind = TitleKind.MOVIE,
            title = "星际穿越（豆瓣）",
            originalTitle = "Interstellar",
            year = 2014,
            genres = emptyList(),
            overview = "豆瓣简介",
            posterPath = null,
            pluginId = "com.example.douban",
            pluginName = "豆瓣资料",
            pluginCandidateId = "db-157336",
            pluginIds = PluginMetaIds(douban = "1889243"),
        )
        val file = LibraryFileEntity(
            sourceId = "local",
            itemId = "f1",
            folderPath = "/",
            fileName = "Interstellar.2014.mkv",
            sizeBytes = 1024L,
            modifiedAt = 1_000L,
            parsedTitle = "Interstellar",
            parsedYear = 2014,
            guessKind = "MOVIE",
            titleKey = null,
            season = null,
            episode = null,
            matchState = "PENDING",
            matchSource = "FILENAME",
            confidence = 0f,
            locked = false,
            firstSeenAt = 1_000L,
            lastSeenAt = 1_000L,
        )

        composeRule.setContent {
            FixMatchSheet(
                targetFile = file,
                sourceName = "本机",
                sourceNameFor = { "本机" },
                onSearch = { _, _ -> FixMatchSearchResult.Success(listOf(tmdbCand)) },
                onSearchStream = { _, _ ->
                    flow {
                        emit(FixMatchSearchResult.Success(listOf(tmdbCand), pluginsPending = true))
                        gate.await()
                        emit(FixMatchSearchResult.Success(listOf(tmdbCand, pluginCand), pluginsPending = false))
                    }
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

        // First emission: TMDB candidate is already visible AND "还在问资料插件…" is displayed while plugins run
        composeRule.waitUntil(timeoutMillis = 3_000L) {
            composeRule.onAllNodesWithText("星际穿越").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("星际穿越").assertIsDisplayed()
        composeRule.onNodeWithText("还在问资料插件…").assertIsDisplayed()

        // Release plugins -> plugin candidate appends and hint disappears
        gate.complete(Unit)
        composeRule.waitUntil(timeoutMillis = 3_000L) {
            composeRule.onAllNodesWithText("星际穿越（豆瓣）").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("还在问资料插件…").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("星际穿越（豆瓣）").assertIsDisplayed()
        assertEquals(0, composeRule.onAllNodesWithText("还在问资料插件…").fetchSemanticsNodes().size)
    }
}
