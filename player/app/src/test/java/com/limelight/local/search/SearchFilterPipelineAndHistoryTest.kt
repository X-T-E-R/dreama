package com.limelight.local.search

import com.limelight.local.media.FilterGroup
import com.limelight.local.media.FilterGroupKind
import com.limelight.local.media.FilterOption
import com.limelight.local.media.FilterSelection
import com.limelight.local.media.FiltersSpec
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.Page
import com.limelight.local.media.SourceKind
import com.limelight.local.media.SourceUnavailableException
import com.limelight.local.stream.MapPrefsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
class SearchFilterPipelineAndHistoryTest {

    private data class RecordedSearchCall(
        val query: String,
        val cursor: String?,
        val kind: ItemKind?,
        val sort: String?,
        val filters: Map<String, FilterSelection>,
    )

    private class RecordingSearchSource(
        override val sourceId: String,
        override val displayName: String,
        val handler: suspend (RecordedSearchCall) -> Page<Item>,
    ) : SearchableSource {
        override val typeLabel: String = "插件"
        override val sourceKind: SourceKind = SourceKind.PLUGIN
        val calls = CopyOnWriteArrayList<RecordedSearchCall>()

        override suspend fun search(
            query: String,
            cursor: String?,
            kind: ItemKind?,
            sort: String?,
            filters: Map<String, FilterSelection>,
            filtersSpec: FiltersSpec?,
        ): Page<Item> {
            val call = RecordedSearchCall(query, cursor, kind, sort, filters)
            calls += call
            return handler(call)
        }
    }

    @Test
    fun searchAggregatorIsolatesPrivateFiltersToTargetSourceCachesByFiltersAndReplaysOnRetry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var failFirstB = true

        val sourceA = RecordingSearchSource("plugin:a", "源A") { call ->
            Page(listOf(Item("a-${call.sort ?: "def"}-${call.filters.size}", ItemKind.MOVIE, "A片")), null)
        }
        val sourceB = RecordingSearchSource("plugin:b", "源B") { call ->
            if (failFirstB) {
                failFirstB = false
                throw SourceUnavailableException("temp")
            }
            Page(listOf(Item("b-${call.sort ?: "def"}-${call.filters.size}", ItemKind.MOVIE, "B片")), null)
        }

        val specB = FiltersSpec(
            sorts = listOf(FilterOption("rating_desc", "评分")),
            filters = listOf(
                FilterGroup("tags", "标签", listOf(FilterOption("4k", "4K")), kind = FilterGroupKind.MULTI),
            ),
            supportsSearchWithFilters = true,
        )
        val agg = SearchAggregator(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            clockMs = { testScheduler.currentTime },
        )

        // Multi-source search targeting private filters strictly to plugin:b
        agg.search(
            rawQuery = "Sintel",
            kindFilter = SearchKindFilter.ALL,
            sources = listOf(sourceA, sourceB),
            sort = "rating_desc",
            filters = mapOf("tags" to FilterSelection.Multi(listOf("4k"))),
            filtersTargetSourceId = "plugin:b",
            filtersSpec = specB,
        )
        runCurrent()

        // Source A MUST NOT receive source B's private tags or sort (P1-5)
        assertEquals(1, sourceA.calls.size)
        assertNull(sourceA.calls[0].sort)
        assertTrue(sourceA.calls[0].filters.isEmpty())

        // Source B received sort + typed filters and failed once -> retrySource must replay exact sort + filters
        assertEquals(1, sourceB.calls.size)
        assertEquals("rating_desc", sourceB.calls[0].sort)
        assertEquals(FilterSelection.Multi(listOf("4k")), sourceB.calls[0].filters["tags"])

        agg.retrySource("plugin:b")
        runCurrent()
        assertEquals(2, sourceB.calls.size)
        assertEquals("rating_desc", sourceB.calls[1].sort)
        assertEquals(FilterSelection.Multi(listOf("4k")), sourceB.calls[1].filters["tags"])

        // Running same query with DIFFERENT filters MUST miss cache and hit source B again
        agg.search(
            rawQuery = "Sintel",
            kindFilter = SearchKindFilter.ALL,
            sources = listOf(sourceB),
            sort = "rating_desc",
            filters = mapOf("tags" to FilterSelection.Multi(listOf("hdr"))),
            filtersSpec = specB,
        )
        runCurrent()
        assertEquals(3, sourceB.calls.size)
        assertEquals(FilterSelection.Multi(listOf("hdr")), sourceB.calls[2].filters["tags"])
    }

    @Test
    fun statelessOneShotSearchRunsIndependentlyWithoutCancellingActiveHeadsetSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val headsetGate = CompletableDeferred<Unit>()

        val slowHeadsetSource = RecordingSearchSource("plugin:slow", "头显慢源") { call ->
            if (call.query == "HeadsetQuery") {
                headsetGate.await()
            }
            Page(listOf(Item("item-${call.query}", ItemKind.MOVIE, call.query)), null)
        }
        val otherSource = RecordingSearchSource("plugin:other", "其他源") { call ->
            Page(listOf(Item("other-${call.query}", ItemKind.MOVIE, call.query)), null)
        }

        val agg = SearchAggregator(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            clockMs = { testScheduler.currentTime },
        )

        val headsetGen = agg.search("HeadsetQuery", sources = listOf(slowHeadsetSource))
        runCurrent()
        assertFalse(agg.state.value.allSettled)

        // Remote `:9978` `/api/search` invokes StatelessSourceSearch concurrently -> MUST NOT cancel headset search!
        val remoteDeferred = async {
            StatelessSourceSearch.searchAll(
                rawQuery = "RemoteQuery",
                sources = listOf(slowHeadsetSource, otherSource),
                sort = "rating_desc",
                filters = mapOf("tags" to FilterSelection.Multi(listOf("4k"))),
                filtersTargetSourceId = "plugin:slow",
                ioDispatcher = dispatcher,
                clockMs = { testScheduler.currentTime },
            )
        }
        runCurrent()
        val remoteResult = remoteDeferred.await()
        assertEquals("RemoteQuery", remoteResult.query)
        assertEquals(2, remoteResult.rows.size)
        // Private filters only sent to targeted source
        val remoteSlowCall = slowHeadsetSource.calls.last { it.query == "RemoteQuery" }
        assertEquals("rating_desc", remoteSlowCall.sort)
        assertEquals(FilterSelection.Multi(listOf("4k")), remoteSlowCall.filters["tags"])
        assertTrue(otherSource.calls.single().filters.isEmpty())

        // Headset session is still alive on headsetGen and settles cleanly once unlocked
        assertEquals(headsetGen, agg.state.value.generation)
        assertEquals("HeadsetQuery", agg.state.value.query)
        assertFalse(agg.state.value.allSettled)

        headsetGate.complete(Unit)
        runCurrent()
        assertTrue(agg.state.value.allSettled)
        assertEquals(headsetGen, agg.state.value.generation)
        val headsetRow = agg.state.value.visibleRows.single().status as SearchRowStatus.Results
        assertEquals(listOf("item-HeadsetQuery"), headsetRow.items.map { it.id })
    }

    @Test
    fun expandedPaginatorForwardsSortAndFiltersAcrossPaginationAndUpdateCriteria() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val src = RecordingSearchSource("plugin:ref", "参考源") { call ->
            when (call.cursor) {
                null -> Page(listOf(Item("p1-${call.sort ?: "none"}", ItemKind.MOVIE, "P1")), null, nextCursor = "c2")
                "c2" -> Page(listOf(Item("p2-${call.sort ?: "none"}", ItemKind.MOVIE, "P2")), null, nextCursor = null)
                else -> Page(emptyList(), null)
            }
        }

        val initialFilters = mapOf("tags" to FilterSelection.Multi(listOf("4k")))
        val paginator = ExpandedSourcePaginator(
            scope = backgroundScope,
            source = src,
            query = "Sintel",
            initialKindFilter = SearchKindFilter.ALL,
            initialItems = listOf(Item("p1-rating_desc", ItemKind.MOVIE, "P1")),
            initialNextCursor = "c2",
            ioDispatcher = dispatcher,
            initialSort = "rating_desc",
            initialFilters = initialFilters,
        )

        // Page 2 inherits initialSort & initialFilters
        paginator.loadNextPage()
        runCurrent()
        assertEquals(1, src.calls.size)
        assertEquals("c2", src.calls[0].cursor)
        assertEquals("rating_desc", src.calls[0].sort)
        assertEquals(initialFilters, src.calls[0].filters)
        assertEquals(listOf("p1-rating_desc", "p2-rating_desc"), paginator.state.value.items.map { it.id })

        // Updating sort/filters resets to page 1 with new criteria
        val newFilters = mapOf("tags" to FilterSelection.Multi(listOf("hdr", "scifi")))
        paginator.updateCriteria(newSort = "title_asc", newFilters = newFilters)
        runCurrent()
        assertEquals(2, src.calls.size)
        assertNull(src.calls[1].cursor)
        assertEquals("title_asc", src.calls[1].sort)
        assertEquals(newFilters, src.calls[1].filters)
        assertEquals("title_asc", paginator.state.value.sort)
        assertEquals(newFilters, paginator.state.value.filters)
        assertEquals(listOf("p1-title_asc"), paginator.state.value.items.map { it.id })
    }

    @Test
    fun searchHistoryStoreStructuredPresetsAreIsolatedCappedPinnedScrubbedAndReconciled() {
        val histPrefs = MapPrefsStore()
        val settingsPrefs = MapPrefsStore()
        var now = 1_000L
        val store = SearchHistoryStore(
            historyStore = histPrefs,
            settingsStore = settingsPrefs,
            clockMs = { now += 10L; now },
        )

        // Plain-text history stays untouched under KEY_HISTORY_JSON
        store.record("Sintel")
        assertEquals(listOf("Sintel"), store.entries.value)

        // Record structured preset with sensitive keys/values -> credentials & URLs MUST be stripped (P2-3)
        val afterFirst = store.recordFilterPreset(
            sourceId = "plugin:ref",
            scope = "cat-library",
            query = "Sintel",
            sort = "rating_desc",
            selections = mapOf(
                "tags" to FilterSelection.Multi(listOf("4k", "https://cdn.example/poster.jpg")),
                "token" to FilterSelection.Single("secret-jwt"),
                "cookie" to FilterSelection.Single("SESSDATA=abc"),
                "cf_clearance" to FilterSelection.Single("cf-val"),
                "authHeader" to FilterSelection.Single("Bearer xyz"),
                "stereo" to FilterSelection.Single("sbs"),
            ),
            label = "4K SBS",
        )
        assertEquals(1, afterFirst.size)
        val first = afterFirst.single()
        assertEquals(FilterSelection.Multi(listOf("4k")), first.selections["tags"])
        assertEquals(FilterSelection.Single("sbs"), first.selections["stereo"])
        assertFalse(first.selections.containsKey("token"))
        assertFalse(first.selections.containsKey("cookie"))
        assertFalse(first.selections.containsKey("cf_clearance"))
        assertFalse(first.selections.containsKey("authHeader"))

        // Verify persisted raw prefs contain zero secret/URL strings and separate key from plain text
        val rawPresetsJson = histPrefs.getString(SearchHistoryStore.KEY_FILTER_PRESETS_JSON, null)
        assertNotNull(rawPresetsJson)
        assertFalse(rawPresetsJson!!.contains("secret-jwt"))
        assertFalse(rawPresetsJson.contains("SESSDATA"))
        assertFalse(rawPresetsJson.contains("poster.jpg"))
        assertEquals(listOf("Sintel"), store.entries.value)

        // Pin first preset, then add 12 more unique presets in same scope -> capped at 10, pinned survives at index 0!
        store.setFilterPresetPinned("plugin:ref", "cat-library", first.id, pinned = true)
        for (i in 1..12) {
            store.recordFilterPreset(
                sourceId = "plugin:ref",
                scope = "cat-library",
                sort = "sort_$i",
            )
        }
        val bucket = store.filterPresetsFor("plugin:ref", "cat-library")
        assertEquals(10, bucket.size)
        assertEquals(first.id, bucket[0].id)
        assertTrue(bucket[0].pinned)
        assertEquals("sort_12", bucket[1].sort)

        // Deduplicating existing pinned preset preserves pinned flag and does not create duplicates
        store.recordFilterPreset(
            sourceId = "plugin:ref",
            scope = "cat-library",
            query = "sintel", // case-insensitive dedup
            sort = "rating_desc",
            selections = mapOf(
                "tags" to FilterSelection.Multi(listOf("4k")),
                "stereo" to FilterSelection.Single("sbs"),
            ),
        )
        val afterDedup = store.filterPresetsFor("plugin:ref", "cat-library")
        assertEquals(10, afterDedup.size)
        assertEquals(1, afterDedup.count { it.id == first.id })
        assertTrue(afterDedup[0].pinned)

        // Restore preset against updated FiltersSpec reports expired sort/keys explicitly (P2-3)
        val liveSpec = FiltersSpec(
            sorts = listOf(FilterOption("title_asc", "片名")),
            filters = listOf(
                FilterGroup("tags", "标签", listOf(FilterOption("4k", "4K")), kind = FilterGroupKind.MULTI),
            ),
            supportsBrowseQuery = true,
        )
        val restored = store.restoreFilterPreset(afterDedup[0], liveSpec)
        assertTrue(restored.hasExpiredCriteria)
        assertEquals("rating_desc", restored.reconciliation.droppedSort)
        assertTrue("stereo" in restored.reconciliation.droppedKeys)
        assertEquals(FilterSelection.Multi(listOf("4k")), restored.effectiveSpec.selections["tags"])
        assertEquals("sintel", restored.effectiveSpec.query)

        // Reloading from prefs preserves both plain-text entries and structured presets
        val reloaded = SearchHistoryStore(histPrefs, settingsPrefs)
        assertEquals(listOf("Sintel"), reloaded.entries.value)
        assertEquals(10, reloaded.filterPresetsFor("plugin:ref", "cat-library").size)

        // Turning off remember history immediately wipes BOTH plain-text history and structured presets
        reloaded.setRememberEnabled(false)
        assertTrue(reloaded.entries.value.isEmpty())
        assertTrue(reloaded.filterPresets.value.isEmpty())
        assertNull(histPrefs.getString(SearchHistoryStore.KEY_HISTORY_JSON, null))
        assertNull(histPrefs.getString(SearchHistoryStore.KEY_FILTER_PRESETS_JSON, null))
        assertTrue(
            reloaded.recordFilterPreset(sourceId = "plugin:ref", scope = "cat-library", sort = "title_asc").isEmpty(),
        )
    }
}
