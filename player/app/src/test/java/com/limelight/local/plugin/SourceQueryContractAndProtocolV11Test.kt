package com.limelight.local.plugin

import com.limelight.local.media.FilterGroup
import com.limelight.local.media.FilterGroupKind
import com.limelight.local.media.FilterOption
import com.limelight.local.media.FilterSection
import com.limelight.local.media.FilterSelection
import com.limelight.local.media.FiltersSpec
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.MediaSource
import com.limelight.local.media.Page
import com.limelight.local.media.PageContinuation
import com.limelight.local.media.PairedToggle
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.ScopedActionKind
import com.limelight.local.media.Shelf
import com.limelight.local.media.Source
import com.limelight.local.media.SourceBrowsePaginator
import com.limelight.local.media.SourceBrowseSpec
import com.limelight.local.media.SourceCapabilityResolver
import com.limelight.local.media.SourceFilterContract
import com.limelight.local.media.SourceFilterWireCodec
import com.limelight.local.media.SourceKind
import com.limelight.local.media.SourceUnsupportedException
import com.limelight.local.media.YearRange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class SourceQueryContractAndProtocolV11Test {

    private val repoRoot = ManifestAndPermissionTest.locateRepoRoot()
    private val json = Json { ignoreUnknownKeys = true }

    private fun publicPolicy(): NetworkPolicy = NetworkPolicy(
        permissions = PluginPermissions(hosts = listOf("api.example.invalid", "*.cdn.example.invalid"), lan = false),
        dnsResolver = { listOf(InetAddress.getByName("93.184.216.34")) },
    )

    @Test
    fun schemaAndMapperSupportAllV11FilterKindsAndRejectUnknownKind() {
        val mapper = PluginProtocolMapper(publicPolicy())
        val raw = json.parseToJsonElement(
            """
            {
              "sorts": [
                { "value": "default", "label": "默认", "count": 42 },
                { "value": "rating_desc", "label": "评分最高" }
              ],
              "defaultSort": "default",
              "supportsSearchWithFilters": true,
              "supportsBrowseQuery": true,
              "supportsHideWatched": false,
              "presetFilters": {
                "stereo": "sbs",
                "tags": ["4k", "scifi"],
                "broad": "on"
              },
              "filters": [
                {
                  "key": "stereo",
                  "label": "立体格式",
                  "options": [{ "value": "sbs", "label": "左右 3D" }]
                },
                {
                  "key": "tags",
                  "label": "标签",
                  "kind": "multi",
                  "searchable": true,
                  "options": [{ "value": "4k", "label": "4K" }],
                  "sections": [
                    {
                      "id": "spec",
                      "label": "画面规格",
                      "options": [
                        { "value": "4k", "label": "4K", "count": 5 },
                        { "value": "hdr", "label": "HDR", "count": 3 }
                      ]
                    }
                  ],
                  "pairedToggle": {
                    "key": "broad",
                    "label": "广泛配对",
                    "hint": "满足任一标签",
                    "onValue": "on",
                    "defaultOn": false
                  },
                  "defaultValue": ["4k"]
                },
                {
                  "key": "release",
                  "label": "发布时间",
                  "kind": "year_month",
                  "yearRange": { "min": 1995, "max": 2026 },
                  "allowMonth": true,
                  "options": [{ "value": "recent_year", "label": "近一年" }]
                },
                {
                  "key": "playableOnly",
                  "label": "仅可播",
                  "kind": "toggle",
                  "onValue": "1",
                  "options": []
                }
              ]
            }
            """.trimIndent(),
        )

        val spec = mapper.mapFilters(raw)
        assertEquals("default", spec.defaultSort)
        assertEquals(42, spec.sorts[0].count)
        assertTrue(spec.supportsSearchWithFilters)
        assertTrue(spec.supportsBrowseQuery)
        assertFalse(spec.supportsHideWatched)
        assertEquals(FilterSelection.Single("sbs"), spec.presetFilters["stereo"])
        assertEquals(FilterSelection.Multi(listOf("4k", "scifi")), spec.presetFilters["tags"])
        assertEquals(FilterSelection.Single("on"), spec.presetFilters["broad"])

        assertEquals(FilterGroupKind.SELECT, spec.groupByKey("stereo")?.kind)
        val tagsGroup = spec.groupByKey("tags")!!
        assertEquals(FilterGroupKind.MULTI, tagsGroup.kind)
        assertTrue(tagsGroup.isMulti)
        assertTrue(tagsGroup.searchable)
        assertEquals(1, tagsGroup.sections.size)
        assertEquals("broad", tagsGroup.pairedToggle?.key)
        assertEquals("on", tagsGroup.pairedToggle?.onValue)
        assertEquals(FilterSelection.Multi(listOf("4k")), tagsGroup.defaultValue)

        val relGroup = spec.groupByKey("release")!!
        assertEquals(FilterGroupKind.YEAR_MONTH, relGroup.kind)
        assertEquals(YearRange(1995, 2026), relGroup.yearRange)
        assertTrue(relGroup.allowMonth)

        val toggleGroup = spec.groupByKey("playableOnly")!!
        assertEquals(FilterGroupKind.TOGGLE, toggleGroup.kind)
        assertEquals("1", toggleGroup.onValue)

        // Unknown kind MUST be rejected directly by JsonSchemaValidator (P2-1)
        val badKind = json.parseToJsonElement(
            """{"sorts":[],"filters":[{"key":"x","label":"X","kind":"range_slider","options":[]}]}""",
        )
        assertFalse(JsonSchemaValidator.validateProtocolType("FiltersResult", badKind).valid)
    }

    @Test
    fun itemV11MapsTagsActionsSizeBytesAndModifiedAtMs() {
        val mapper = PluginProtocolMapper(publicPolicy())
        val raw = json.parseToJsonElement(
            """
            {
              "id": "sintel-4k",
              "kind": "movie",
              "title": "Sintel",
              "sizeBytes": 4294967296,
              "modifiedAtMs": 1735689600000,
              "tags": [
                {
                  "label": "4K 超清",
                  "value": "4k",
                  "action": {
                    "kind": "browse",
                    "categoryId": "cat-library",
                    "title": "4K 超清",
                    "sort": "rating_desc",
                    "filters": { "tags": ["4k"], "broad": "on" }
                  }
                }
              ],
              "people": [
                {
                  "name": "Colin Levy",
                  "role": "Director",
                  "action": { "kind": "search", "query": "Colin Levy", "title": "Colin Levy" }
                }
              ],
              "extra": [
                {
                  "label": "制作",
                  "value": "Blender Institute",
                  "action": { "kind": "browse", "categoryId": "cat-library", "filters": { "studio": "blender" } }
                }
              ]
            }
            """.trimIndent(),
        )
        val item = mapper.mapItem(raw)
        assertEquals(4_294_967_296L, item.sizeBytes)
        assertEquals(1_735_689_600_000L, item.modifiedAtMs)
        assertEquals(1, item.tags.size)
        assertEquals("4K 超清", item.tags[0].label)
        assertEquals("4k", item.tags[0].value)
        assertEquals(ScopedActionKind.BROWSE, item.tags[0].action?.kind)
        assertEquals(FilterSelection.Multi(listOf("4k")), item.tags[0].action?.filters?.get("tags"))
        assertEquals(FilterSelection.Single("on"), item.tags[0].action?.filters?.get("broad"))
        assertEquals(ScopedActionKind.SEARCH, item.people[0].action?.kind)
        assertEquals("Colin Levy", item.people[0].action?.query)
        assertEquals(ScopedActionKind.BROWSE, item.extra[0].action?.kind)
        assertEquals(FilterSelection.Single("blender"), item.extra[0].action?.filters?.get("studio"))
    }

    @Test
    fun wireCodecOnlyEmitsJsonArrayForDeclaredMultiKeysAndNeverCorruptsSelectOrUnknownKeys() {
        val spec = FiltersSpec(
            sorts = listOf(FilterOption("default", "默认")),
            filters = listOf(
                FilterGroup(
                    key = "stereo",
                    label = "立体",
                    options = listOf(FilterOption("sbs", "SBS")),
                    kind = FilterGroupKind.SELECT,
                ),
                FilterGroup(
                    key = "tags",
                    label = "标签",
                    options = listOf(FilterOption("4k", "4K"), FilterOption("vr", "VR")),
                    kind = FilterGroupKind.MULTI,
                    pairedToggle = PairedToggle(key = "broad", label = "广泛配对", onValue = "on"),
                ),
                FilterGroup(
                    key = "release",
                    label = "时间",
                    options = emptyList(),
                    kind = FilterGroupKind.YEAR_MONTH,
                    yearRange = YearRange(2010, 2026),
                ),
                FilterGroup(
                    key = "playableOnly",
                    label = "仅可播",
                    options = emptyList(),
                    kind = FilterGroupKind.TOGGLE,
                    onValue = "true",
                ),
            ),
        )

        val encoded = SourceFilterWireCodec.encodeFiltersToJsonObject(
            selections = mapOf(
                "stereo" to FilterSelection.Single("sbs"),
                "tags" to FilterSelection.Multi(listOf("4k", "vr", "4k")),
                "broad" to FilterSelection.Single("on"),
                "release" to FilterSelection.Single("2025-11"),
                "playableOnly" to FilterSelection.Single("true"),
                "unknownScalar" to FilterSelection.Single("val"),
                "unknownMulti" to FilterSelection.Multi(listOf("x", "y")),
                "emptySingle" to FilterSelection.Single(""),
                "emptyMulti" to FilterSelection.Multi(emptyList()),
            ),
            filtersSpec = spec,
        )!!

        // Declared MULTI -> JsonArray (deduplicated)
        assertTrue(encoded["tags"] is JsonArray)
        assertEquals(listOf("4k", "vr"), encoded["tags"]!!.jsonArray.map { it.jsonPrimitive.content })

        // SELECT / pairedToggle / YEAR_MONTH / TOGGLE / unknownScalar -> JsonPrimitive(String)
        assertTrue(encoded["stereo"] is JsonPrimitive)
        assertEquals("sbs", encoded["stereo"]!!.jsonPrimitive.content)
        assertEquals("on", encoded["broad"]!!.jsonPrimitive.content)
        assertEquals("2025-11", encoded["release"]!!.jsonPrimitive.content)
        assertEquals("true", encoded["playableOnly"]!!.jsonPrimitive.content)
        assertEquals("val", encoded["unknownScalar"]!!.jsonPrimitive.content)

        // Mismatched Multi on unknown or SELECT key -> OMITTED (never array, never first-element, never CSV)
        assertNull(encoded["unknownMulti"])
        assertNull(encoded["emptySingle"])
        assertNull(encoded["emptyMulti"])

        val wrongMultiForSelect = SourceFilterWireCodec.encodeFiltersToJsonObject(
            selections = mapOf("stereo" to FilterSelection.Multi(listOf("sbs", "ou"))),
            filtersSpec = spec,
        )
        assertNull("Multi selection on SELECT key must be omitted rather than sent as array or CSV", wrongMultiForSelect)
    }

    @Test
    fun reconcileExplicitlyReportsExpiredSortRemovedKeysAndInvalidYearMonth() {
        val spec = FiltersSpec(
            sorts = listOf(FilterOption("rating_desc", "评分")),
            filters = listOf(
                FilterGroup(
                    key = "tags",
                    label = "标签",
                    kind = FilterGroupKind.MULTI,
                    options = emptyList(),
                    sections = listOf(
                        FilterSection("s1", "S1", listOf(FilterOption("4k", "4K"), FilterOption("hdr", "HDR"))),
                    ),
                ),
                FilterGroup(
                    key = "release",
                    label = "时间",
                    kind = FilterGroupKind.YEAR_MONTH,
                    yearRange = YearRange(2020, 2026),
                    allowMonth = false,
                    options = listOf(FilterOption("recent", "近期")),
                ),
            ),
        )

        val rec = SourceFilterContract.reconcile(
            spec = spec,
            rawSort = "deleted_sort",
            rawSelections = mapOf(
                "tags" to FilterSelection.Multi(listOf("4k", "retired_tag")),
                "release" to FilterSelection.Single("2025-11"), // allowMonth=false -> rejected
                "removed_group" to FilterSelection.Single("foo"),
            ),
        )
        assertTrue(rec.hasDroppedOrExpired)
        assertNull(rec.effectiveSort)
        assertEquals("deleted_sort", rec.droppedSort)
        assertEquals(FilterSelection.Multi(listOf("4k")), rec.effectiveSelections["tags"])
        assertEquals(listOf("retired_tag"), rec.expiredValuesByKey["tags"])
        assertTrue("removed_group" in rec.droppedKeys)
        assertTrue("release" in rec.droppedKeys)
    }

    @Test
    fun referencePluginQuickJsEndToEndProvesP01CapabilityGateP02WireSerializationAndPage2NextCursor(): Unit = runBlocking {
        val rootDir = Files.createTempDirectory("d3-v4a-e2e").toFile()
        val store = InMemoryPluginStore()
        val mgr = PluginPackageManager(
            rootDir = rootDir,
            store = store,
            secretBox = SoftwareAesSecretBox(),
        )
        try {
            val refDir = File(repoRoot, "plugins/reference")
            val refManifest = File(refDir, "manifest.json").readText()
            val refMainJs = File(refDir, "main.js").readText()
            val refLocale = File(refDir, "locales/zh-CN.json").readText()

            // 1. Install reference plugin WITH `filters`
            val zipWithFilters = PackageManagerAndMigrationTest.buildPluginZip(
                manifestJson = refManifest,
                mainJs = refMainJs,
                locales = mapOf("zh-CN" to refLocale),
            )
            mgr.installFromBytes(zipWithFilters)
            val inst = mgr.createInstance("dev.dreama.reference", "参考源")
            val source = mgr.openSource(inst.instanceId)

            assertTrue(source.supportsFilters)
            val resolved = SourceCapabilityResolver.resolve(source, "cat-library")
            assertTrue(resolved.hasFiltersCapability)
            assertTrue(resolved.hasAnyControls)
            assertTrue(resolved.supportsSearchWithFilters)
            assertTrue(resolved.supportsBrowseQuery)
            assertTrue(resolved.usesOpaqueCursor)

            // End-to-end QuickJS: multi-select tags Array + broad='on' -> Page 1 -> Page 2 via opaque nextCursor
            val p1 = source.browseCursor(
                categoryId = "cat-library",
                sort = "rating_desc",
                filters = mapOf(
                    "tags" to FilterSelection.Multi(listOf("4k", "vr")),
                    "broad" to FilterSelection.Single("on"),
                ),
            )
            assertEquals(2, p1.items.size)
            assertEquals("offset:2", p1.nextCursor)

            val p2 = source.browseCursor(
                categoryId = "cat-library",
                cursor = p1.nextCursor,
                sort = "rating_desc",
                filters = mapOf(
                    "tags" to FilterSelection.Multi(listOf("4k", "vr")),
                    "broad" to FilterSelection.Single("on"),
                ),
            )
            assertEquals(2, p2.items.size)
            assertNull(p2.nextCursor)
            assertEquals(
                setOf("movie-full", "multipart-video", "vr-180", "vr-360"),
                (p1.items + p2.items).map { it.id }.toSet(),
            )

            // Legacy scalar filter works, and mismatched Multi on SELECT key is never sent as Array
            val legacyOk = source.browseCursor(
                categoryId = "cat-library",
                filters = mapOf("stereo" to FilterSelection.Single("sbs")),
            )
            assertEquals(listOf("movie-full"), legacyOk.items.map { it.id })

            val mismatchedSelectMulti = source.browseCursor(
                categoryId = "cat-library",
                filters = mapOf("stereo" to FilterSelection.Multi(listOf("sbs", "ou"))),
            )
            // Because mismatched Multi on SELECT is omitted rather than sent as Array, plugin returns unfiltered page 1 (2 items), NOT empty error!
            assertEquals(2, mismatchedSelectMulti.items.size)

            // In-category browse query + filtered search
            val browseQueryRes = source.browseCursor(categoryId = "cat-library", query = "极光")
            assertEquals(listOf("vr-180"), browseQueryRes.items.map { it.id })

            val filteredSearch = source.search(
                query = "科幻",
                sort = "rating_desc",
                filters = mapOf("tags" to FilterSelection.Multi(listOf("4k", "scifi"))),
            )
            assertEquals(listOf("movie-full"), filteredSearch.items.map { it.id })

            // detail() returns v1.1 tags/actions/sizeBytes/modifiedAtMs through real QuickJS
            val movie = source.detail("movie-full")
            assertEquals(2, movie.tags.size)
            assertEquals(ScopedActionKind.BROWSE, movie.tags[0].action?.kind)
            assertEquals(ScopedActionKind.SEARCH, movie.people[0].action?.kind)
            assertEquals(18_432_000_000L, movie.sizeBytes)
            assertEquals(1_735_689_600_000L, movie.modifiedAtMs)

            // 2. P0-1: Install a plugin WITHOUT `filters` capability in manifest
            val noFiltersManifest = refManifest
                .replace("\"id\": \"dev.dreama.reference\"", "\"id\": \"dev.dreama.nofilters\"")
                .replace("\"filters\",", "")
            val zipNoFilters = PackageManagerAndMigrationTest.buildPluginZip(
                manifestJson = noFiltersManifest,
                mainJs = refMainJs,
                locales = mapOf("zh-CN" to refLocale),
            )
            mgr.installFromBytes(zipNoFilters)
            val noFilterInst = mgr.createInstance("dev.dreama.nofilters", "无筛选源")
            val noFilterSource = mgr.openSource(noFilterInst.instanceId)

            // P0-1 proof: even though `noFilterSource is PluginFiltersCapability` is true at JVM type level,
            // `supportsFilters` is FALSE and SourceCapabilityResolver does NOT throw SourceUnsupportedException!
            val noFilterAsBase: MediaSource = noFilterSource
            assertTrue(noFilterAsBase is PluginFiltersCapability)
            assertFalse(noFilterSource.supportsFilters)
            val noFilterScope = SourceCapabilityResolver.resolve(noFilterSource, "cat-library")
            assertFalse(noFilterScope.hasFiltersCapability)
            assertFalse(noFilterScope.hasAnyControls)
            assertNull(noFilterScope.filterSpecError)

            // Direct filters() call still throws SourceUnsupportedException as expected
            var threwUnsupported = false
            try {
                noFilterSource.filters("cat-library")
            } catch (_: SourceUnsupportedException) {
                threwUnsupported = true
            }
            assertTrue(threwUnsupported)

            // browseScoped on filterless plugin still paginates via opaque nextCursor cleanly
            val nfPage1 = noFilterSource.browseScoped(SourceBrowseSpec(noFilterSource.source.id, "cat-library"))
            assertEquals(2, nfPage1.items.size)
            assertEquals("offset:2", nfPage1.nextCursor)
        } finally {
            mgr.shutdownAll()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun browsePaginatorHandlesGenerationCancellationNativePagesAndP17EmptyVisiblePageWithMore() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val slowGate = CompletableDeferred<Unit>()
        var pageCalls = 0

        // 1. Native integer-paged MediaSource with 5 pages where pages 0..2 are all "watched"
        //    and pages 3..4 have unwatched items.
        val nativeSource = object : MediaSource {
            override val source = Source("local:videos", "本机视频", SourceKind.LOCAL, "Local")
            override suspend fun home(): List<Shelf> = emptyList()
            override suspend fun detail(itemId: String): Item = Item(itemId, ItemKind.VIDEO, itemId)
            override suspend fun playback(itemId: String): PlaybackInfo = PlaybackInfo("content://video/$itemId")
            override suspend fun browse(categoryId: String, page: Int): Page<Item> {
                pageCalls++
                if (categoryId == "slow") {
                    slowGate.await()
                }
                return when (page) {
                    0 -> Page(listOf(Item("w1", ItemKind.VIDEO, "已看1", played = true)), nextPage = 1)
                    1 -> Page(listOf(Item("w2", ItemKind.VIDEO, "已看2", played = true)), nextPage = 2)
                    2 -> Page(listOf(Item("w3", ItemKind.VIDEO, "已看3", played = true)), nextPage = 3)
                    3 -> Page(listOf(Item("u1", ItemKind.VIDEO, "未看1", played = false)), nextPage = 4)
                    4 -> Page(listOf(Item("u2", ItemKind.VIDEO, "未看2", played = false)), nextPage = null)
                    else -> Page(emptyList(), nextPage = null)
                }
            }
        }

        val paginator = SourceBrowsePaginator(
            scope = backgroundScope,
            source = nativeSource,
            initialSpec = SourceBrowseSpec(sourceId = "local:videos", categoryId = "slow"),
            ioDispatcher = dispatcher,
            maxAutoAdvanceEmptyPages = 2,
            initialVisiblePredicate = { it.played != true }, // hideWatched = true
        )

        // Start a slow generation, then immediately switch criteria -> old generation must cancel cleanly
        val gen1 = paginator.load(SourceBrowseSpec(sourceId = "local:videos", categoryId = "slow"))
        runCurrent()
        assertEquals(gen1, paginator.state.value.generation)
        assertTrue(paginator.state.value.loading)

        val gen2 = paginator.load(SourceBrowseSpec(sourceId = "local:videos", categoryId = "movies"))
        runCurrent()

        // Pages 0, 1, 2 were all hidden (1 initial + 2 bounded auto-advances = 3 pages loaded),
        // stopping BEFORE page 3 with nextContinuation = PageIndex(3).
        val s1 = paginator.state.value
        assertEquals(gen2, s1.generation)
        assertFalse(s1.loading)
        assertEquals(3, s1.loadedPages)
        assertEquals(3, s1.rawItems.size)
        assertEquals(0, s1.items.size)
        assertEquals(3, s1.hiddenCount)
        assertEquals(PageContinuation.PageIndex(3), s1.nextContinuation)
        // P1-7 proof: empty visible page with non-null next is NOT reachedEnd / NOT isTrulyEmpty!
        assertTrue(s1.hasMore)
        assertTrue(s1.isEmptyWithMoreAvailable)
        assertFalse(s1.reachedEnd)
        assertFalse(s1.isTrulyEmpty)

        // User taps "继续加载下一页" -> loads page 3 and reveals unwatched u1
        paginator.loadNextPage()
        runCurrent()
        val s2 = paginator.state.value
        assertEquals(listOf("u1"), s2.items.map { it.id })
        assertEquals(PageContinuation.PageIndex(4), s2.nextContinuation)
        assertFalse(s2.isEmptyWithMoreAvailable)

        // Load final page 4 -> reaches true end
        paginator.loadNextPage()
        runCurrent()
        val s3 = paginator.state.value
        assertEquals(listOf("u1", "u2"), s3.items.map { it.id })
        assertNull(s3.nextContinuation)
        assertTrue(s3.reachedEnd)

        // Turning hideWatched OFF restores all 5 rawItems immediately with ZERO extra fetches!
        val callsBeforeToggle = pageCalls
        paginator.setVisiblePredicate { true }
        val s4 = paginator.state.value
        assertEquals(callsBeforeToggle, pageCalls)
        assertEquals(listOf("w1", "w2", "w3", "u1", "u2"), s4.items.map { it.id })
        assertEquals(0, s4.hiddenCount)

        // Releasing slowGate from cancelled gen1 must NOT overwrite gen2 state
        slowGate.complete(Unit)
        runCurrent()
        assertEquals(gen2, paginator.state.value.generation)
        assertEquals(5, paginator.state.value.items.size)
    }
}
