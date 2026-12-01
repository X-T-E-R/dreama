package com.limelight.local.danmaku

import com.limelight.binding.video.XrShared
import com.limelight.local.DanmakuArea
import com.limelight.local.DanmakuBlockFlags
import com.limelight.local.DanmakuSpeed
import com.limelight.local.DepthLayerLevel
import com.limelight.local.GlobalPaletteSettings
import com.limelight.local.PaletteController
import com.limelight.local.PaletteStore
import com.limelight.local.StereoSourceFormat
import com.limelight.local.TextSizeTier
import com.limelight.local.plugin.DanmakuItem
import com.limelight.local.plugin.DanmakuMode
import com.limelight.local.stream.MapPrefsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
class DanmakuEngineAndFetcherTest {

    private companion object {
        // Subtitles under a 90 deg curved screen at 3 m reaching as low as 5.2 deg under its bottom
        // did by the flat formula's height (58.7 deg): the picture as drawn is 50.1 deg tall, its
        // bottom 4.3 deg higher, so the same stack reaches 9.5 deg under it. Native leaves 1 row
        // (88 px) under that, the single-row case these fixtures are about.
        const val SUB_LOW_RESERVE_DEG = 9.5f
    }

    private class VirtualClock(var nowMs: Long = 0L) : DanmakuClock {
        override fun nowRealMs(): Long = nowMs
        fun advance(deltaMs: Long) {
            nowMs += deltaMs
        }
    }

    // ---- 1. XML Sidecar Parser (local / WebDAV Bilibili format + XXE hardening) ----

    @Test
    fun xmlParserParsesValidBilibiliXmlSanitizesSortsAndSkipsMalformed() {
        val longText = "A".repeat(48)
        val xml = """
            |<?xml version="1.0" encoding="UTF-8"?>
            |<i>
            |  <d p="12.500,5,25,16737945,0,0,0,0">Top   Alert</d>
            |  <d p="1.250,1,25,16777215,0,0,0,0">First
            |Line	Here</d>
            |  <d p="8.000,4,25,65535,0,0,0,0">$longText</d>
            |  <d p="5.000,7,25,16777215,0,0,0,0">SpecialModeSkipped</d>
            |  <d p="bad,1,25,16777215">MalformedTime</d>
            |  <d p="2.000,1">TooFewFields</d>
            |  <d p="3.000,1,25,16777215">   </d>
            |</i>
        """.trimMargin()

        val items = DanmakuXmlParser.parse(ByteArrayInputStream(xml.toByteArray(StandardCharsets.UTF_8)))
        assertEquals(3, items.size)

        assertEquals(1_250L, items[0].timeMs)
        assertEquals("First Line Here", items[0].text)
        assertEquals("#FFFFFF", items[0].color)
        assertEquals(DanmakuMode.SCROLL, items[0].mode)

        assertEquals(8_000L, items[1].timeMs)
        assertEquals("A".repeat(40) + "…", items[1].text)
        assertEquals("#00FFFF", items[1].color)
        assertEquals(DanmakuMode.BOTTOM, items[1].mode)

        assertEquals(12_500L, items[2].timeMs)
        assertEquals("Top Alert", items[2].text)
        assertEquals("#FF6699", items[2].color)
        assertEquals(DanmakuMode.TOP, items[2].mode)
    }

    @Test
    fun xmlParserRejectsXxeEnforcesCapsHandlesTruncationAndDerivesSidecarUrl() {
        val xxe = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
            <i><d p="1.0,1,25,16777215">&xxe;</d></i>
        """.trimIndent()
        assertTrue(DanmakuXmlParser.parse(ByteArrayInputStream(xxe.toByteArray())).isEmpty())

        val truncated = """
            <i>
              <d p="1.0,1,25,16777215">Valid1</d>
              <d p="2.0,1,25,16777215">Valid2</d>
              <d p="3.0,1,25,16777215">Unterminated
        """.trimIndent()
        val recovered = DanmakuXmlParser.parse(ByteArrayInputStream(truncated.toByteArray()))
        assertEquals(2, recovered.size)
        assertEquals("Valid1", recovered[0].text)
        assertEquals("Valid2", recovered[1].text)

        val many = buildString {
            append("<i>")
            for (i in 0 until 30) {
                append("<d p=\"${i}.0,1,25,16777215\">M$i</d>")
            }
            append("</i>")
        }
        assertEquals(7, DanmakuXmlParser.parse(ByteArrayInputStream(many.toByteArray()), maxItems = 7).size)
        assertTrue(DanmakuXmlParser.parse(ByteArrayInputStream(many.toByteArray()), maxBytes = 64).size < 3)

        assertEquals("file:///sdcard/Movies/demo.xml", DanmakuXmlParser.sidecarXmlUrlFor("file:///sdcard/Movies/demo.mkv"))
        assertEquals(
            "https://nas.local/webdav/ep01.xml?token=abc",
            DanmakuXmlParser.sidecarXmlUrlFor("https://nas.local/webdav/ep01.mp4?token=abc"),
        )
        assertNull(DanmakuXmlParser.sidecarXmlUrlFor("https://nas.local/webdav/ep01.xml"))
        assertNull(DanmakuXmlParser.sidecarXmlUrlFor("https://nas.local/webdav/noext"))
    }

    // ---- 2. Text Sanitization (C0/C1/BiDi/ZWSP/FFFC) & Grapheme-Safe ZWJ Emoji Truncation ----

    @Test
    fun sanitizeTextStripsControlBidiZeroWidthAndTruncatesSafelyOnGraphemeClusters() {
        // Strips C0 (\u0000, \u0007), DEL (\u007F), C1 (\u0085), BiDi RLO/LRI (\u202E, \u2066), ZWSP (\u200B), BOM (\uFEFF), U+FFFC
        val dirty = "\uFEFF\u0000Hello\u202E\u2066\u200B\u0007\u007F\u0085\uFFFC World\u200D"
        assertEquals("Hello World", DanmakuDepthMath.sanitizeText(dirty))

        // 45 ZWJ family emojis: truncating at 40 graphemes MUST NOT split any surrogate pair or ZWJ cluster!
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66"
        val manyEmojis = family.repeat(45)
        val sanitized = DanmakuDepthMath.sanitizeText(manyEmojis, maxGraphemes = 40)
        assertTrue(sanitized.endsWith("…"))
        val body = sanitized.dropLast(1)
        // Verify ZERO unpaired surrogates anywhere in truncated string
        var i = 0
        while (i < body.length) {
            val ch = body[i]
            if (Character.isHighSurrogate(ch)) {
                assertTrue("Unpaired high surrogate at $i", i + 1 < body.length && Character.isLowSurrogate(body[i + 1]))
                i += 2
            } else {
                assertFalse("Unpaired low surrogate at $i", Character.isLowSurrogate(ch))
                i++
            }
        }
        // Width truncation via fitToMaxWidthDeg must also stay on grapheme boundaries
        val skinThumbs = "\uD83D\uDC4D\uD83C\uDFFD".repeat(25)
        val (fit, _) = DanmakuDepthMath.fitToMaxWidthDeg(skinThumbs, 1.4f, 15.0f, HeuristicDanmakuMeasurer)
        assertTrue(fit.endsWith("…"))
        val fitBody = fit.dropLast(1)
        assertFalse("Last char before ellipsis must not be unpaired high surrogate", Character.isHighSurrogate(fitBody.last()))
    }

    // ---- 3. Atlas Shelf Allocator (slotIndex + generation + half-texel UV inset + coalescing) ----

    @Test
    fun atlasAllocatorCoalescesSpansIncrementsGenerationsAndInsetsUvsByHalfTexel() {
        val atlas = DanmakuAtlasAllocator(atlasWidth = 512, atlasHeight = 256, gutterPx = 2, maxSlots = 4)
        val s1 = atlas.allocate(200, 50)
        val s2 = atlas.allocate(200, 50)
        assertNotNull(s1)
        assertNotNull(s2)
        assertEquals(s1!!.shelfIndex, s2!!.shelfIndex)
        assertEquals(202, s2.x)
        assertTrue(s1.slotIndex in 0 until 4)
        assertTrue(s2.slotIndex in 0 until 4)
        assertTrue(s2.generation > s1.generation)

        // Verify half-texel UV inset prevents bilinear neighbor bleed
        val invW = 1.0f / XrShared.DANMAKU_ATLAS_W.toFloat()
        val invH = 1.0f / XrShared.DANMAKU_ATLAS_H.toFloat()
        assertEquals((s1.x + 0.5f) * invW, s1.u0, 1e-7f)
        assertEquals((s1.width - 1.0f) * invW, s1.du, 1e-7f)
        assertEquals((s1.y + 0.5f) * invH, s1.v0, 1e-7f)
        assertEquals((s1.height - 1.0f) * invH, s1.dv, 1e-7f)

        // Release both and verify coalescing + strictly higher generation on slot reuse
        atlas.release(s1)
        atlas.release(s2)
        assertEquals(0, atlas.activeSlotCount)

        val merged = atlas.allocate(450, 50)
        assertNotNull(merged)
        assertEquals(s1.shelfIndex, merged!!.shelfIndex)
        assertEquals(0, merged.x)
        assertTrue("Reused slot must carry strictly newer generation", merged.generation > s2.generation)

        // Exhaust shelves cleanly -> returns null without crashing
        val smallAtlas = DanmakuAtlasAllocator(atlasWidth = 256, atlasHeight = 76, gutterPx = 2)
        assertNotNull(smallAtlas.allocate(250, 70))
        assertNull(smallAtlas.allocate(250, 70))
        smallAtlas.clear()
        assertEquals(0, smallAtlas.activeSlotCount)
        val afterClear = smallAtlas.allocate(250, 70)
        assertNotNull(afterClear)
        assertTrue("Generation keeps advancing monotonically across clear()", afterClear!!.generation > 1)
    }

    // ---- 4. Must-Fix #1 Regression: Un-uploaded / Rejected Patch Gating & Per-Tick Spawn Throttling ----

    @Test
    fun packInstancesExcludesUnrasterizedItemsAndStepThrottlesBurstSpawnsToQueueCapacity() {
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.updateSettings(
            DanmakuSettings(
                position = DanmakuPosition.INSIDE,
                area = DanmakuArea.FULL,
                density = DanmakuDensity.DENSE,
            ),
        )

        // Inject a 40-item burst at t=100ms, throttle per-tick spawns to 6 (matching native upload ring)
        val burst = (1..40).map { i ->
            DanmakuRawItem(id = i.toLong(), timeMs = 100L, text = "突发弹幕#$i", mode = DanmakuMode.SCROLL)
        }
        engine.ingestWindowItems(burst, windowIndex = 0)
        engine.step(0L)

        clock.advance(100L)
        val step1 = engine.step(100L, maxNewSpawns = 6)
        assertEquals("Per-tick spawn cap must throttle burst to 6", 6, step1.newlySpawned.size)
        assertEquals(6, engine.activeItems.size)

        // Before worker uploads any patches (rasterized == false), packInstances MUST emit 0 items!
        val buf = FloatArray(XrShared.DANMAKU_MAX_ITEMS * XrShared.DANMAKU_INSTANCE_FLOATS)
        assertEquals(0, engine.packInstances(buf))

        // Simulate native upload queue accepting only first 4 patches and rejecting #5 & #6:
        for (i in 0 until 4) {
            engine.activeItems[i].rasterized = true
        }
        assertEquals("Only accepted/uploaded items may enter GPU snapshot", 4, engine.packInstances(buf))
        // Verify slotIndex & slotGen are packed at indices [18] and [19]
        val slot0 = engine.activeItems[0].atlasSlot!!
        assertEquals(slot0.slotIndex.toFloat(), buf[18], 0.0f)
        assertEquals(slot0.generation.toFloat(), buf[19], 0.0f)

        // Next tick retries rejected #5 & #6 and spawns next throttled batch
        for (item in engine.activeItems) {
            if (!item.rasterized) item.rasterized = true
        }
        clock.advance(50L)
        val step2 = engine.step(150L, maxNewSpawns = 5)
        assertEquals(5, step2.newlySpawned.size)
        assertEquals(6, engine.packInstances(buf)) // newly spawned 5 are still unrasterized until uploaded
    }

    // ---- 5. Window Fetcher: 60 s Windows, 10 s Prefetch, LRU, Seek Cancel, Busy, Pause, Cooldown Auto-Retry ----

    @Test
    fun windowFetcherHandlesPrefetchLruSeekCancelBusyPauseCooldownAutoRetryAndMerge() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeClockMs = AtomicLong(1_000L)
        val calls = ArrayList<Pair<Long, Long>>()
        val failEvents = ArrayList<Boolean>()

        val fetcher = DanmakuWindowFetcher(
            ioDispatcher = dispatcher,
            clockMs = { fakeClockMs.get() },
            windowMs = 60_000L,
            prefetchLeadMs = 10_000L,
            maxCachedWindows = 2,
            defaultMaxConcurrentFetches = 1,
            backoffScheduleMs = longArrayOf(50L, 100L),
            busyRetryDelayMs = 25L,
            failedCooldownMs = 30_000L,
            onLoadStateChanged = { f -> failEvents.add(f) },
        )

        val busyOnce = AtomicInteger(0)
        val failWindow2Count = AtomicInteger(0)
        val gateWindow5 = CompletableDeferred<Unit>()
        fetcher.setDataSource(
            source = DanmakuDataSource { fromMs, toMs ->
                calls.add(fromMs to toMs)
                val w = (fromMs / 60_000L).toInt()
                if (w == 0 && busyOnce.getAndIncrement() == 0) {
                    return@DanmakuDataSource DanmakuFetchResult.Busy
                }
                if (w == 2 && failWindow2Count.getAndIncrement() < 3) {
                    throw RuntimeException("simulated network error")
                }
                if (w == 5) {
                    gateWindow5.await()
                }
                DanmakuFetchResult.Loaded(
                    listOf(
                        DanmakuItem(fromMs + 1_000L, "哈哈哈", "#FFFFFF", DanmakuMode.SCROLL),
                        DanmakuItem(fromMs + 2_000L, "哈哈哈", "#FFFFFF", DanmakuMode.SCROLL),
                        DanmakuItem(fromMs + 4_500L, "哈哈哈", "#FFFFFF", DanmakuMode.SCROLL),
                        DanmakuItem(fromMs + 5_500L, "哈哈哈", "#FFFFFF", DanmakuMode.SCROLL),
                        DanmakuItem(fromMs + 12_000L, "哈哈哈", "#FFFFFF", DanmakuMode.SCROLL),
                        DanmakuItem(fromMs + 13_000L, "哈哈哈", "#FFFFFF", DanmakuMode.SCROLL),
                    ),
                )
            },
            mergeDuplicates = true,
            maxConcurrency = 1,
        )

        // Fetch paused during !ready / refreshInFlight -> MUST NOT launch any fetch!
        fetcher.setFetchPaused(true)
        fetcher.ensureWindowsFor(10_000L)
        advanceUntilIdle()
        assertTrue("No fetch allowed while fetchPaused", calls.isEmpty())

        // Unpause -> window 0 gets Busy once (must NOT mark failed!), reschedules, and loads cleanly
        fetcher.setFetchPaused(false)
        advanceUntilIdle()
        assertFalse("Busy must never mark load failed", fetcher.isLoadFailed)
        val win0 = fetcher.getCachedWindow(0)!!
        assertEquals(3, win0.size)
        assertEquals("哈哈哈 ×4", win0[0].displayText)

        // At t=49s no prefetch; at t=50s prefetches window 1
        val callsBeforePrefetch = calls.size
        fetcher.ensureWindowsFor(49_000L)
        advanceUntilIdle()
        assertEquals(callsBeforePrefetch, calls.size)

        fetcher.ensureWindowsFor(50_000L)
        advanceUntilIdle()
        assertNotNull(fetcher.getCachedWindow(1))

        // Window 2 fails 3 attempts -> isLoadFailed = true
        fetcher.ensureWindowsFor(125_000L)
        advanceUntilIdle()
        assertTrue(fetcher.isLoadFailed)
        assertTrue(failEvents.last())

        // Before 30 s cooldown elapses: stays failed without hammering plugin
        fakeClockMs.addAndGet(15_000L)
        val callsWhileCooling = calls.size
        fetcher.ensureWindowsFor(126_000L)
        advanceUntilIdle()
        assertEquals(callsWhileCooling, calls.size)
        assertTrue(fetcher.isLoadFailed)

        // After 30 s cooldown elapses: AUTOMATICALLY retries & recovers + LRU evicts window 0!
        fakeClockMs.addAndGet(20_000L)
        fetcher.ensureWindowsFor(127_000L)
        advanceUntilIdle()
        assertFalse("Must auto-recover after cooldown", fetcher.isLoadFailed)
        assertNotNull(fetcher.getCachedWindow(2))
        assertNull(fetcher.getCachedWindow(0))

        // Seek cancels in-flight window 5 and discards late result
        fetcher.onSeek(305_000L)
        testScheduler.runCurrent()
        fetcher.onSeek(185_000L)
        gateWindow5.complete(Unit)
        advanceUntilIdle()
        assertNull(fetcher.getCachedWindow(5))
        assertNotNull(fetcher.getCachedWindow(3))

        fetcher.close()
    }

    // ---- 6. Must-Fix #2 & #3 Regression: Forward Jump Zero Backfill + LocalDanmakuPlaybackBridge ----

    @Test
    fun engineUnannouncedForwardJumpTreatsAsSeekWithZeroBackfill() {
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.ingestWindowItems(
            listOf(
                DanmakuRawItem(1L, 1_000L, "正常第1秒", mode = DanmakuMode.SCROLL),
                DanmakuRawItem(2L, 10_000L, "跳过第10秒", mode = DanmakuMode.SCROLL),
                DanmakuRawItem(3L, 25_000L, "跳过第25秒", mode = DanmakuMode.SCROLL),
                DanmakuRawItem(4L, 40_000L, "跳过第40秒", mode = DanmakuMode.SCROLL),
                DanmakuRawItem(5L, 46_000L, "跳转后正常出现", mode = DanmakuMode.SCROLL),
            ),
            windowIndex = 0,
        )
        engine.step(0L)
        for (i in 1..10) {
            clock.advance(200L)
            engine.step(i * 200L)
        }
        assertEquals(1, engine.activeItems.size)

        // Sudden unannounced forward jump from 2,000 ms to 45,000 ms (WITHOUT calling onSeek!)
        clock.advance(200L)
        val jumpStep = engine.step(45_000L)
        assertTrue("Forward jump must reset native clock anchor", jumpStep.clockReset)
        // 10s / 25s / 40s MUST NEVER backfill! (Note: under G5a CROSS, 46s is inside [45s, 45s + e/v] so it
        // enters from the right edge of the overhang; nothing < 45s may appear!)
        assertTrue(
            "Forward jump must drop old active items and NEVER backfill 10s/25s/40s!",
            engine.activeItems.none { it.displayText.startsWith("跳过") || it.displayText == "正常第1秒" },
        )

        // Normal playback after 45,000 ms has the 46,000 ms item cleanly active
        for (i in 1..6) {
            clock.advance(200L)
            engine.step(45_000L + i * 200L)
        }
        assertEquals(1, engine.activeItems.size)
        assertEquals("跳转后正常出现", engine.activeItems[0].displayText)
    }

    @Test
    fun playbackBridgeHandlesResume40m30sBufferingPauseInPlaceRefreshZeroJumpAndScrubbing() {
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        var fetchPaused = false
        val seekLog = ArrayList<Long>()

        val sink = object : DanmakuPlaybackSink {
            override fun setFetchPaused(paused: Boolean) {
                fetchPaused = paused
            }
            override fun setPausedWithoutPosition() {
                engine.setPaused(true)
            }
            override fun updatePlaybackPosition(mediaTimeMs: Long, playing: Boolean, playbackSpeed: Float) {
                engine.setPlaybackSpeed(playbackSpeed)
                engine.setPaused(!playing)
                engine.step(mediaTimeMs)
            }
            override fun onSeek(targetMs: Long) {
                seekLog.add(targetMs)
                engine.onSeek(targetMs)
            }
            override fun setScrubbing(scrubbing: Boolean) {
                engine.setScrubbing(scrubbing)
            }
        }
        val bridge = LocalDanmakuPlaybackBridge(sink)

        // Pre-populate window 0 (0:00-1:00) AND window 40 (40:00-41:00, 2_400_000..2_460_000)
        val win0Items = listOf(
            DanmakuRawItem(1L, 1_000L, "片头0:01不该补发", windowIndex = 0),
            DanmakuRawItem(2L, 5_000L, "片头0:05不该补发", windowIndex = 0),
        )
        val win40Items = listOf(
            DanmakuRawItem(10L, 2_405_000L, "40:05不该补发", windowIndex = 40),
            DanmakuRawItem(11L, 2_420_000L, "40:20不该补发", windowIndex = 40),
            DanmakuRawItem(12L, 2_431_000L, "40:31续播后第一条", windowIndex = 40),
            DanmakuRawItem(13L, 2_436_000L, "40:36刷新后第一条", windowIndex = 40),
        )
        engine.ingestWindowItems(win0Items, windowIndex = 0)
        engine.ingestWindowItems(win40Items, windowIndex = 40)

        // 1. Loading resume at 40:30 (2,430,000 ms): before STATE_READY, tickBar fires with position=0!
        bridge.onNewItemLoading()
        assertTrue("Fetcher must pause while !ready", fetchPaused)
        assertTrue(engine.isPaused)
        repeat(5) {
            clock.advance(200L)
            bridge.onPlaybackUpdate(
                positionMs = 0L,
                playbackState = LocalDanmakuPlaybackBridge.PLAYBACK_STATE_BUFFERING,
                playWhenReady = true,
                errored = false,
                playbackSpeed = 1.0f,
            )
        }
        assertTrue("Must NEVER spawn window 0 items while !ready!", engine.activeItems.isEmpty())

        // 2. ExoPlayer reaches STATE_READY & seeks to resume point 40:30 (2,430,000 ms)
        bridge.onPlayerReady(2_430_000L, actuallyPlaying = true, playbackSpeed = 1.0f)
        assertFalse("Fetcher unpauses on READY", fetchPaused)
        assertEquals(listOf(2_430_000L), seekLog)
        assertTrue(
            "Must NEVER backfill 40:05 or 40:20 on resume!",
            engine.activeItems.none { it.displayText.contains("不该补发") },
        )

        // Advance to 40:31.200 -> 40:31 item spawns normally
        for (i in 1..6) {
            clock.advance(200L)
            bridge.onPlaybackUpdate(
                positionMs = 2_430_000L + i * 200L,
                playbackState = LocalDanmakuPlaybackBridge.PLAYBACK_STATE_READY,
                playWhenReady = true,
                errored = false,
                playbackSpeed = 1.0f,
            )
        }
        assertEquals(1, engine.activeItems.size)
        assertEquals("40:31续播后第一条", engine.activeItems[0].displayText)

        // 3. Mid-playback BUFFERING with playWhenReady=true (§6.5): danmaku MUST freeze in place & NOT disappear!
        bridge.onPlaybackUpdate(
            positionMs = 2_431_200L,
            playbackState = LocalDanmakuPlaybackBridge.PLAYBACK_STATE_BUFFERING,
            playWhenReady = true, // ExoPlayer keeps playWhenReady=true during buffering!
            errored = false,
            playbackSpeed = 1.0f,
        )
        assertTrue("Danmaku engine MUST pause during buffering even when playWhenReady=true", engine.isPaused)
        val xBeforeBuffer = engine.activeItems[0].xNormAt(engine.currentTimelineRealMs)
        repeat(10) {
            clock.advance(200L)
            bridge.onPlaybackUpdate(
                positionMs = 2_431_200L,
                playbackState = LocalDanmakuPlaybackBridge.PLAYBACK_STATE_BUFFERING,
                playWhenReady = true,
                errored = false,
                playbackSpeed = 1.0f,
            )
        }
        assertTrue("Danmaku engine MUST remain paused during buffering", engine.isPaused)
        assertEquals("Buffering must keep active danmaku on screen (§6.5)", 1, engine.activeItems.size)
        assertEquals(xBeforeBuffer, engine.activeItems[0].xNormAt(engine.currentTimelineRealMs), 1e-6f)

        // Resume READY after buffering -> stays at exact frozen X on resume boundary, then moves smoothly leftward
        bridge.onPlaybackUpdate(2_431_200L, LocalDanmakuPlaybackBridge.PLAYBACK_STATE_READY, true, false, 1.0f)
        assertFalse(engine.isPaused)
        assertEquals(xBeforeBuffer, engine.activeItems[0].xNormAt(engine.currentTimelineRealMs), 1e-6f)
        clock.advance(200L)
        bridge.onPlaybackUpdate(2_431_400L, LocalDanmakuPlaybackBridge.PLAYBACK_STATE_READY, true, false, 1.0f)
        assertTrue(engine.activeItems[0].xNormAt(engine.currentTimelineRealMs) < xBeforeBuffer)

        // 4. Real plugin URL/quality refresh simulation: setMediaSource + prepare() drops pos to 0, then seeks back to 40:35!
        bridge.onPluginRefreshStarted()
        assertTrue("Fetcher must pause during refreshInFlight", fetchPaused)
        repeat(4) {
            clock.advance(200L)
            bridge.onPlaybackUpdate(0L, LocalDanmakuPlaybackBridge.PLAYBACK_STATE_BUFFERING, true, false, 1.0f)
        }
        // Re-prepare finishes and seeks back to 40:35 (2,435,000 ms)
        bridge.onPlayerReady(2_435_000L, actuallyPlaying = true, playbackSpeed = 1.0f)
        assertFalse(fetchPaused)
        assertTrue(
            "Refresh 0->40:35 must NEVER backfill 0:00 or 40:05..40:31!",
            engine.activeItems.none { it.displayText.contains("不该补发") || it.displayText == "40:31续播后第一条" },
        )
        for (i in 1..6) {
            clock.advance(200L)
            bridge.onPlaybackUpdate(2_435_000L + i * 200L, LocalDanmakuPlaybackBridge.PLAYBACK_STATE_READY, true, false, 1.0f)
        }
        assertEquals(1, engine.activeItems.size)
        assertEquals("40:36刷新后第一条", engine.activeItems[0].displayText)

        // 5. Progress bar drag scrubbing hides active danmaku immediately, then commits clean seek on release
        bridge.onScrubStart()
        assertTrue("Scrubbing must hide active danmaku immediately", engine.activeItems.isEmpty())
        bridge.onScrubEnd(commitTargetMs = 2_435_500L)
        assertEquals(2_435_500L, seekLog.last())
    }

    // ---- 7. Bounded Engine Memory & Per-Window Cap (Dense Video O(1) Memory) ----

    @Test
    fun enginePrunesOutOfRangeWindowsAndCapsItemsPerWindow() {
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.step(0L)

        // Window 0 with 2,500 items -> capped strictly at MAX_ITEMS_PER_WINDOW (2,000)
        val denseWin0 = (0 until 2_500).map { i ->
            DanmakuRawItem(id = i.toLong() + 1L, timeMs = (i * 20L), text = "w0-$i", windowIndex = 0)
        }
        engine.ingestWindowItems(denseWin0, windowIndex = 0)
        assertEquals(DanmakuEngine.MAX_ITEMS_PER_WINDOW, engine.scheduledItemCount)

        // Advance through windows 1, 2, 3, 4; engine must NEVER retain more than [cur-1 .. cur+1]
        for (w in 1..4) {
            val baseMs = w * 60_000L
            engine.onSeek(baseMs)
            val winItems = (0 until 500).map { i ->
                DanmakuRawItem(id = w * 10_000L + i, timeMs = baseMs + i * 100L, text = "w$w-$i", windowIndex = w)
            }
            engine.ingestWindowItems(winItems, windowIndex = w)
            assertTrue(
                "Scheduled count ${engine.scheduledItemCount} exceeded 3-window bound at window $w",
                engine.scheduledItemCount <= 3 * DanmakuEngine.MAX_ITEMS_PER_WINDOW,
            )
        }
        // At window 4, windows 0, 1, 2 MUST be pruned (only window 3 and 4 = 1,000 items remain!)
        assertEquals(1_000, engine.scheduledItemCount)
    }

    // ---- 8. Track Geometry, Collision, Top/Bottom, Pause/2x, Block Mask, Depth Bands, Store, Determinism ----

    @Test
    fun engineTrackCountsCeilingSubtitleZoneAndSpeedCapMatchSpec610() {
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.updateScreenContext(50.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)

        engine.updateSettings(DanmakuSettings(position = DanmakuPosition.CROSS, area = DanmakuArea.FULL, sizeTier = TextSizeTier.MEDIUM))
        val full = engine.computeLayoutMetrics()
        // B6a: 50 deg 16:9 exact vertical FOV = 2*atan(tan(25 deg)*9/16) = 29.393 deg -> 12 FULL tracks
        assertEquals(29.393f, full.screenVFovDeg, 0.02f)
        assertEquals(12, full.scrollTrackCount)
        assertEquals(3, full.bottomTrackCount)
        assertEquals(0.0f, full.topSkipDeg, 1e-4f)
        assertEquals(full.screenVFovDeg - 6.5f, full.areaBottomDeg, 1e-3f)

        engine.updateSettings(DanmakuSettings(position = DanmakuPosition.CROSS, area = DanmakuArea.HALF, sizeTier = TextSizeTier.MEDIUM))
        val half = engine.computeLayoutMetrics()
        assertEquals(7, half.scrollTrackCount)
        assertEquals(0.50f, half.areaBotFrac, 1e-3f)

        engine.updateSettings(DanmakuSettings(position = DanmakuPosition.CROSS, area = DanmakuArea.QUARTER, sizeTier = TextSizeTier.MEDIUM))
        val quarter = engine.computeLayoutMetrics()
        assertEquals(3, quarter.scrollTrackCount)
        assertEquals(0.25f, quarter.areaBotFrac, 1e-3f)

        engine.updateScreenContext(80.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
        engine.updateSettings(DanmakuSettings(position = DanmakuPosition.CROSS, area = DanmakuArea.FULL, speed = DanmakuSpeed.FAST))
        val giant = engine.computeLayoutMetrics()
        // B6a: 80 deg 16:9 exact V = 50.534 deg -> topSkipDeg = 50.534/2 - 18 = 7.267 deg
        assertEquals(50.534f, giant.screenVFovDeg, 0.02f)
        assertEquals(7.267f, giant.topSkipDeg, 0.02f)
        assertEquals(12.0f, engine.bandSpeedDegPerSec(giant, DanmakuLayerBand.NEAR, layered = true), 1e-3f)
        assertTrue(giant.speedDegPerSec < 12.0f)
    }

    @Test
    fun engineEnforcesZeroSameTrackCollisionDensityCapWaitQueueAndFullAtlas() {
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.updateScreenContext(50.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
        engine.updateSettings(
            DanmakuSettings(
                position = DanmakuPosition.INSIDE,
                area = DanmakuArea.FULL,
                density = DanmakuDensity.SPARSE,
                speed = DanmakuSpeed.NORMAL,
            ),
        )
        val burst = (1..35).map { i ->
            DanmakuRawItem(id = i.toLong(), timeMs = 100L, text = "测试弹幕$i", mode = DanmakuMode.SCROLL)
        }
        engine.ingestWindowItems(burst, windowIndex = 0)
        engine.step(0L)

        val metrics = engine.computeLayoutMetrics()
        val gapNorm = metrics.gapDeg / metrics.zoneWidthDeg
        for (stepIdx in 1..30) {
            clock.advance(100L)
            engine.step(stepIdx * 100L)
            assertTrue(engine.activeItems.size <= 20)
            val byTrack = engine.activeItems.filter { it.mode == DanmakuMode.SCROLL }.groupBy { it.trackIndex }
            for ((track, itemsOnTrack) in byTrack) {
                val sorted = itemsOnTrack.sortedBy { it.xNormAt(clock.nowMs) }
                for (k in 0 until sorted.size - 1) {
                    assertTrue(
                        "Collision on track $track",
                        sorted[k].tailNormAt(clock.nowMs) + gapNorm - 1e-3f <= sorted[k + 1].xNormAt(clock.nowMs),
                    )
                }
            }
        }
        assertTrue(engine.totalDroppedCount > 0)

        // Full atlas degradation: tiny 1-shelf 76 px SMALL atlas holds 1 slot, 2nd waits then drops cleanly
        val tinyClock = VirtualClock(0L)
        val tinyEngine = DanmakuEngine(tinyClock, atlas = DanmakuAtlasAllocator(atlasWidth = 650, atlasHeight = 76))
        tinyEngine.updateSettings(
            DanmakuSettings(
                position = DanmakuPosition.INSIDE,
                sizeTier = TextSizeTier.SMALL,
                depthLayer = DepthLayerLevel.OFF,
            ),
        )
        tinyEngine.ingestWindowItems(
            listOf(
                DanmakuRawItem(1L, 100L, "第一条很长的弹幕文本", mode = DanmakuMode.SCROLL),
                DanmakuRawItem(2L, 100L, "第二条很长的弹幕文本", mode = DanmakuMode.SCROLL),
            ),
            windowIndex = 0,
        )
        tinyEngine.step(0L)
        tinyClock.advance(100L)
        tinyEngine.step(100L)
        assertEquals(1, tinyEngine.activeItems.size)
        repeat(6) { idx ->
            tinyClock.advance(200L)
            tinyEngine.step(100L + (idx + 1) * 200L)
        }
        assertEquals(1, tinyEngine.totalDroppedCount)
    }

    @Test
    fun engineTopBottomFixedStayFade2xSpeedBlockMaskDepthBandsAndPreview() {
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock, previewStrings = DanmakuPreviewStrings("远", "中", "近", topLabel = "顶"))
        engine.updateScreenContext(50.0f, 16.0f / 9.0f, 3.0f, stereoActive = true, StereoSourceFormat.AUTO, 0.70f)
        engine.updateSettings(
            DanmakuSettings(
                position = DanmakuPosition.CROSS,
                area = DanmakuArea.FULL,
                floatAuto = true,
                floatPct = 35,
                depthLayer = DepthLayerLevel.MEDIUM,
            ),
        )

        // §6.13 depth bands: content=0.70° -> far >= 0.85°, near <= 1.50° & nearDist >= 1.50 m
        val bandsAi = engine.computeCurrentDepthBands()
        assertTrue(bandsAi.farPhiDeg >= 0.85f - 1e-3f)
        assertTrue(bandsAi.nearPhiDeg <= 1.50f + 1e-3f)
        assertTrue(bandsAi.nearDistM >= 1.499f)

        engine.ingestWindowItems(
            listOf(
                DanmakuRawItem(1L, 100L, "顶部置顶", colorRgb = 0xFF6699, mode = DanmakuMode.TOP),
                DanmakuRawItem(2L, 100L, "底部1", mode = DanmakuMode.BOTTOM),
                DanmakuRawItem(3L, 100L, "底部2", mode = DanmakuMode.BOTTOM),
                DanmakuRawItem(4L, 100L, "底部3", mode = DanmakuMode.BOTTOM),
                DanmakuRawItem(5L, 100L, "底部4溢出", mode = DanmakuMode.BOTTOM),
                DanmakuRawItem(6L, 2_000L, "2倍速触发", mode = DanmakuMode.SCROLL),
            ),
            windowIndex = 0,
        )
        engine.step(0L)
        clock.advance(100L)
        engine.step(100L)
        assertEquals(3, engine.activeItems.count { it.mode == DanmakuMode.BOTTOM })
        assertEquals(1, engine.activeItems.count { it.mode == DanmakuMode.TOP })

        // Block COLOR removes colored top immediately
        engine.updateSettings(engine.currentSettings.copy(blockMask = DanmakuBlockFlags.COLOR))
        assertEquals(0, engine.activeItems.count { it.mode == DanmakuMode.TOP })

        // 2x playback speed advances media 2x faster while NOT tripping forward-jump guard
        engine.setPlaybackSpeed(2.0f)
        for (i in 1..5) {
            clock.advance(200L)
            engine.step(100L + i * 400L)
        }
        assertTrue(engine.activeItems.any { it.displayText == "2倍速触发" })

        // §6.13 Moving preview when paused/empty spawns 3 moving FAR/MID/NEAR lines + top golden line
        engine.onSeek(10_000L)
        engine.setPaused(true)
        engine.setPreviewRequested(true)
        val prev = engine.step(10_000L)
        assertEquals(4, prev.activeCount)
        val scrollPreviews = engine.activeItems.filter { it.mode == DanmakuMode.SCROLL }
        assertEquals(
            listOf(DanmakuLayerBand.FAR, DanmakuLayerBand.MID, DanmakuLayerBand.NEAR),
            scrollPreviews.map { it.layerBand },
        )
        assertTrue("Moving preview scrolls even while paused", scrollPreviews.all { it.velNormPerSec < 0f })
        assertFalse("Effective render pause must be false during moving preview", engine.effectivePausedForRender)
        val x0 = scrollPreviews[0].xNormAt(engine.activeAnchorTimelineMs)
        clock.advance(500L)
        engine.step(10_000L)
        val x1 = engine.activeItems.first { it.mode == DanmakuMode.SCROLL }.xNormAt(engine.activeAnchorTimelineMs)
        assertTrue("Preview must advance leftward while video stays paused", x1 < x0)

        engine.setPreviewRequested(false)
        assertTrue(engine.activeItems.isEmpty())
    }

    @Test
    fun paletteStoreRoundTripsG4DanmakuPrefsAndEngineIsDeterministic() {
        val store = MapPrefsStore()
        val saved = GlobalPaletteSettings(
            danmakuOn = true,
            danmakuArea = DanmakuArea.FULL,
            danmakuOpacityPct = 65,
            danmakuSize = TextSizeTier.LARGE,
            danmakuSpeed = DanmakuSpeed.FAST,
            danmakuBlockMask = DanmakuBlockFlags.TOP or DanmakuBlockFlags.COLOR,
            danmakuDensity = DanmakuDensity.DENSE,
            danmakuMergeDuplicates = false,
            danmakuCurvatureMode = DanmakuCurvatureMode.CUSTOM,
            danmakuCustomCurvaturePct = 37,
        )
        PaletteStore.saveGlobal(store, saved)
        val loaded = PaletteStore.readGlobal(store)
        assertEquals(DanmakuDensity.DENSE, loaded.danmakuDensity)
        assertFalse(loaded.danmakuMergeDuplicates)
        assertEquals(DanmakuCurvatureMode.CUSTOM, loaded.danmakuCurvatureMode)
        assertEquals(35, loaded.danmakuCustomCurvaturePct)

        fun runSim(): Pair<Int, FloatArray> {
            val clock = VirtualClock(0L)
            val engine = DanmakuEngine(clock)
            engine.updateScreenContext(55.0f, 16.0f / 9.0f, 3.0f, stereoActive = true, StereoSourceFormat.AUTO, 0.35f)
            engine.updateSettings(DanmakuSettings(position = DanmakuPosition.CROSS, area = DanmakuArea.FULL, density = DanmakuDensity.DENSE))
            val items = (1..30).map { i ->
                DanmakuRawItem(id = i.toLong(), timeMs = i * 80L, text = "弹幕#$i", mode = DanmakuMode.SCROLL)
            }
            engine.ingestWindowItems(items, windowIndex = 0)
            engine.step(0L)
            for (t in 1..25) {
                clock.advance(100L)
                engine.step(t * 100L)
                engine.activeItems.forEach { it.rasterized = true }
            }
            val buf = FloatArray(XrShared.DANMAKU_MAX_ITEMS * XrShared.DANMAKU_INSTANCE_FLOATS)
            return engine.packInstances(buf) to buf
        }

        val (cA, bA) = runSim()
        val (cB, bB) = runSim()
        assertTrue(cA > 10)
        assertEquals(cA, cB)
        for (i in 0 until cA * XrShared.DANMAKU_INSTANCE_FLOATS) {
            assertEquals(bA[i], bB[i], 0.0f)
        }
    }

    // ---- 9. Round-2 Regression N1: Backward Seek > 1 Window & Forward Play Into Cached Windows ----

    @Test
    fun cachedWindowsHydrateOnBackwardSeekForwardCrossingAndUnannouncedClockReset() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        val fetchCounts = HashMap<Int, Int>()

        val fetcher = DanmakuWindowFetcher(
            ioDispatcher = dispatcher,
            windowMs = 60_000L,
            prefetchLeadMs = 10_000L,
            maxCachedWindows = 20,
            defaultMaxConcurrentFetches = 1,
            onWindowReady = { windowIndex, items ->
                engine.ingestWindowItems(items, windowIndex)
            },
        )
        fetcher.setDataSource(
            source = DanmakuDataSource { fromMs, _ ->
                val w = (fromMs / 60_000L).toInt()
                fetchCounts[w] = (fetchCounts[w] ?: 0) + 1
                DanmakuFetchResult.Loaded(
                    listOf(
                        DanmakuItem(fromMs + 2_000L, "W$w-2s", "#FFFFFF", DanmakuMode.SCROLL),
                        DanmakuItem(fromMs + 30_000L, "W$w-30s", "#FFFFFF", DanmakuMode.SCROLL),
                    ),
                )
            },
            mergeDuplicates = true,
            maxConcurrency = 1,
        )

        // Exact production tick sequence used by DanmakuSessionManager:
        fun stepLikeSessionManager(mediaPosMs: Long, dtRealMs: Long = 200L) {
            clock.advance(dtRealMs)
            fetcher.ensureWindowsFor(mediaPosMs)
            advanceUntilIdle()
            fetcher.hydrateEngineAround(mediaPosMs, engine)
            val res = engine.step(mediaPosMs)
            if (res.clockReset) {
                fetcher.ensureWindowsFor(mediaPosMs)
                advanceUntilIdle()
                fetcher.hydrateEngineAround(mediaPosMs, engine)
            }
        }

        fun seekLikeSessionManager(targetMs: Long) {
            engine.onSeek(targetMs)
            fetcher.onSeek(targetMs)
            advanceUntilIdle()
            fetcher.hydrateEngineAround(targetMs, engine)
            engine.step(targetMs)
        }

        // 1. Play through 0:00 -> 10:00 (windows 0..9 fetched and cached in fetcher; engine prunes 0..7)
        for (w in 0..9) {
            val baseMs = w * 60_000L
            seekLikeSessionManager(baseMs)
            // Step forward smoothly at 1.0x (12 * 250 ms = 3.0 s) so forward-jump guard does not trigger
            for (step in 1..12) {
                stepLikeSessionManager(baseMs + step * 250L, dtRealMs = 250L)
            }
            assertTrue("Window $w must spawn on initial pass", engine.activeItems.any { it.displayText == "W$w-2s" })
        }
        // At window 9, window 2 is cached in fetcher (20-window LRU) but pruned from engine!
        assertNotNull(fetcher.getCachedWindow(2))
        assertFalse("Engine must have pruned window 2 while at window 9", engine.hasWindowLoaded(2))
        val win2FetchesBeforeSeek = fetchCounts[2] ?: 0
        assertEquals(1, win2FetchesBeforeSeek)

        // 2. N1 core scenario: seek back from 10:00 to 2:00 (window 2, > 1 window back!)
        seekLikeSessionManager(120_000L)
        assertEquals("Cache hit must NOT re-fetch window 2", win2FetchesBeforeSeek, fetchCounts[2] ?: 0)
        assertTrue("Window 2 must be hydrated back into engine after seek", engine.hasWindowLoaded(2))

        for (i in 1..15) {
            stepLikeSessionManager(120_000L + i * 200L)
        }
        assertTrue(
            "N1 regression: window 2 danmaku MUST spawn after seeking back from 10:00 to 2:00",
            engine.activeItems.any { it.displayText == "W2-2s" },
        )

        // 3. N1 forward crossing into an already-cached window:
        //    Currently at window 2 (engine holds windows 1..3, NOT window 4; window 4 is cached in fetcher!).
        //    Play forward monotonically from 2:59 -> 4:03 without calling onSeek.
        assertFalse("Engine does not hold window 4 while at window 2", engine.hasWindowLoaded(4))
        assertNotNull("Fetcher already caches window 4", fetcher.getCachedWindow(4))
        val win4FetchesBefore = fetchCounts[4] ?: 0

        var posMs = 179_000L
        seekLikeSessionManager(posMs)
        // Walk forward 64 s in 500 ms real/media steps across window 3 (3:00) into cached window 4 (4:00)
        repeat(128) {
            posMs += 500L
            stepLikeSessionManager(posMs, dtRealMs = 500L)
        }
        assertEquals("Forward crossing into cached window 4 must NOT re-fetch", win4FetchesBefore, fetchCounts[4] ?: 0)
        assertTrue(
            "Forward playback crossing into already-cached window 4 MUST spawn W4-2s",
            engine.activeItems.any { it.displayText == "W4-2s" },
        )

        // 4. Unannounced jump (clockReset inside step(), WITHOUT calling onSeek!) back to cached window 1
        assertFalse(engine.hasWindowLoaded(1))
        stepLikeSessionManager(60_000L, dtRealMs = 200L)
        assertTrue("Unannounced jump clockReset must re-hydrate cached window 1", engine.hasWindowLoaded(1))
        for (i in 1..15) {
            stepLikeSessionManager(60_000L + i * 200L)
        }
        assertTrue(
            "Window 1 danmaku must spawn after unannounced clockReset jump into cached window",
            engine.activeItems.any { it.displayText == "W1-2s" },
        )

        fetcher.close()
    }

    // ---- 10. Round-2 Regressions: S1 Anchor Clock, MF1 Deferred Slot Release, ZWNJ, R3 Palette Unavailable ----

    @Test
    fun stepSamplesAnchorMonoNsBeforeRasterizationAndDefersSlotReleaseUntilCommit() {
        val clock = VirtualClock(1_000L)
        var fakeMonoNs = 10_000_000_000L
        val tinyAtlas = DanmakuAtlasAllocator(atlasWidth = 1024, atlasHeight = 2048, gutterPx = 2, maxSlots = 2)
        val engine = DanmakuEngine(
            clock = clock,
            atlas = tinyAtlas,
            monoClockNs = { fakeMonoNs },
            deferSlotRelease = true,
        )
        engine.updateSettings(DanmakuSettings(position = DanmakuPosition.INSIDE))
        engine.ingestWindowItems(
            listOf(
                DanmakuRawItem(1L, 1_100L, "彩色弹幕A", colorRgb = 0xFF6699, mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(2L, 1_200L, "白色弹幕B", colorRgb = 0xFFFFFF, mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(3L, 1_300L, "白色弹幕C", colorRgb = 0xFFFFFF, mode = DanmakuMode.SCROLL, windowIndex = 0),
            ),
            windowIndex = 0,
        )
        engine.step(1_000L)

        // S1: step() must capture anchorMonoNs atomically BEFORE subsequent 35 ms rasterization delay
        clock.advance(100L)
        fakeMonoNs += 100_000_000L
        val stepMonoAtCall = fakeMonoNs
        val res1 = engine.step(1_100L)
        fakeMonoNs += 35_000_000L // simulate slow worker rasterization AFTER step()
        assertEquals(stepMonoAtCall, res1.anchorMonoNs)
        assertEquals(1, engine.activeItems.size)
        val slotA = engine.activeItems[0].atlasSlot!!
        engine.commitPublishedSnapshot()

        // MF1 residual: block COLOR removes item A, but its slot MUST remain held until
        // commitPublishedSnapshot() so a same-tick spawn (item B) NEVER reuses slotA's slot or pixels!
        engine.updateSettings(engine.currentSettings.copy(blockMask = DanmakuBlockFlags.COLOR))
        assertTrue("Item A immediately removed from active list", engine.activeItems.isEmpty())
        assertEquals("Slot A stays reserved until new snapshot publishes", 1, tinyAtlas.activeSlotCount)

        clock.advance(100L)
        fakeMonoNs += 100_000_000L
        engine.step(1_200L)
        assertEquals(1, engine.activeItems.size)
        val slotB = engine.activeItems[0].atlasSlot!!
        assertTrue(
            "Same-tick spawn B must NOT reuse deferred slot A before snapshot publish",
            slotB.slotIndex != slotA.slotIndex,
        )
        val rectsOverlap = slotB.x < slotA.x + slotA.width && slotA.x < slotB.x + slotB.width
            && slotB.y < slotA.y + slotA.height && slotA.y < slotB.y + slotB.height
        assertFalse("Same-tick spawn B must NOT overlap deferred slot A atlas pixels", rectsOverlap)
        assertEquals("Both slot A (deferred) and slot B (live) occupied pre-commit", 2, tinyAtlas.activeSlotCount)

        // Once snapshot #2 publishes -> commitPublishedSnapshot() releases slot A cleanly
        engine.commitPublishedSnapshot()
        assertEquals("Only slot B remains active after snapshot publish commit", 1, tinyAtlas.activeSlotCount)

        // Next tick recycles the freed region cleanly for item C
        clock.advance(100L)
        fakeMonoNs += 100_000_000L
        engine.step(1_300L)
        assertEquals(2, engine.activeItems.size)
        assertEquals(2, tinyAtlas.activeSlotCount)
    }

    @Test
    fun sanitizeTextPreservesZwnjForPersianAndIndicScriptsWhileStrippingBidiAndControls() {
        val persian = "می\u200Cخواهم"
        assertEquals(persian, DanmakuDepthMath.sanitizeText(persian))

        val mixed = "\uFEFFمی\u200Cخواهم\u200B\u202E\uFFFC"
        assertEquals(persian, DanmakuDepthMath.sanitizeText(mixed))
    }

    @Test
    fun paletteDanmakuGlUnavailableDisablesControlsHidesRetryAndBlocksQuickToggle() {
        val ctrl = PaletteController(
            danmakuSupported = true,
            danmakuLoadFailed = true,
            danmakuGlUnavailable = false,
        )
        ctrl.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        val hashBefore = ctrl.renderHash()

        ctrl.danmakuGlUnavailable = true
        assertTrue("renderHash must reflect danmakuGlUnavailable change", ctrl.renderHash() != hashBefore)
        for (row in 0 until XrShared.PALETTE_MAX_ROWS) {
            assertFalse("Row $row must not be adjustable when GL unavailable", ctrl.isRowAdjustable(XrShared.PALETTE_TAB_DANMAKU, 0, row))
            assertFalse("Row $row must not show reset when GL unavailable", ctrl.isRowResetVisible(XrShared.PALETTE_TAB_DANMAKU, 0, row))
        }

        // Clicking where the network-failure Retry button sits must NOT trigger retry when GL failed
        val retryClickX = XrShared.PALETTE_ROW_X + 660f
        val retryClickY = XrShared.PALETTE_ROW_Y0 + 30f
        val clickRes = ctrl.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = retryClickX, hoverY = retryClickY, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertFalse("GL unavailable state must never emit danmakuRetryRequested", clickRes.danmakuRetryRequested)
        assertTrue(ctrl.danmakuLoadFailed)

        // Quick toggle via Y / TransportBar must refuse cleanly with toast & limit haptic
        val wasOn = ctrl.global.danmakuOn
        val quick = ctrl.toggleDanmakuQuick()
        assertFalse(quick.changed)
        assertFalse(quick.danmakuChanged)
        assertEquals(wasOn, ctrl.global.danmakuOn)
        assertEquals(ctrl.strings.toastDanmakuUnavailable, quick.toastMessage)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, quick.hapticKind)
    }

    // ---- 11. G4 Follow-ups: Minute-Boundary Prune Zero-Drop & Exact-Timestamp Re-Ingest Dedup ----

    @Test
    fun minuteBoundaryPruneNeverDropsOrDuplicatesItemsBetweenTicks() {
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.updateSettings(DanmakuSettings(position = DanmakuPosition.INSIDE))
        // Load windows 0, 1, and 2 around window 1 so crossing into window 2 triggers pruning of window 0
        engine.onSeek(119_500L)
        engine.ingestWindowItems(
            listOf(DanmakuRawItem(1L, 10_000L, "W0-old", windowIndex = 0)),
            windowIndex = 0,
        )
        engine.ingestWindowItems(
            listOf(
                DanmakuRawItem(10L, 119_850L, "W1-before-boundary", windowIndex = 1),
                DanmakuRawItem(11L, 119_920L, "W1-in-tick-gap", windowIndex = 1),
            ),
            windowIndex = 1,
        )
        engine.ingestWindowItems(
            listOf(
                DanmakuRawItem(20L, 120_000L, "W2-exact-boundary", windowIndex = 2),
                DanmakuRawItem(21L, 120_080L, "W2-after-boundary", windowIndex = 2),
            ),
            windowIndex = 2,
        )

        // Tick 1 advances to 119_850 ms: spawns W1-before-boundary
        clock.advance(350L)
        val r1 = engine.step(119_850L)
        assertEquals(listOf("W1-before-boundary"), r1.newlySpawned.map { it.displayText })

        // Tick 2 crosses minute boundary 119_850 -> 120_100 ms (window 1 -> window 2), which prunes
        // window 0 BEFORE the spawn loop. MUST spawn all 3 items in (119_850, 120_100] with ZERO drops
        // and MUST NOT duplicate W1-before-boundary at 119_850!
        clock.advance(250L)
        val r2 = engine.step(120_100L)
        assertEquals(
            listOf("W1-in-tick-gap", "W2-exact-boundary", "W2-after-boundary"),
            r2.newlySpawned.map { it.displayText },
        )
        assertEquals(1, engine.activeItems.count { it.displayText == "W1-before-boundary" })
    }

    @Test
    fun reingestAtExactLastMediaMsDoesNotDuplicateSameOrFreshIds() {
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.updateSettings(DanmakuSettings(position = DanmakuPosition.INSIDE))
        val win0Initial = listOf(
            DanmakuRawItem(100L, 1_000L, "AtExact1s", windowIndex = 0),
            DanmakuRawItem(101L, 1_200L, "At1200ms", windowIndex = 0),
        )
        engine.onSeek(900L)
        engine.ingestWindowItems(win0Initial, windowIndex = 0)

        clock.advance(100L)
        val t1 = engine.step(1_000L)
        assertEquals(listOf("AtExact1s"), t1.newlySpawned.map { it.displayText })

        // Case A: Re-ingest same window with SAME IDs at exact lastMediaMs = 1_000 ms
        engine.ingestWindowItems(win0Initial, windowIndex = 0)
        clock.advance(100L)
        val t2 = engine.step(1_100L)
        assertTrue("Same-ID item at timeMs == lastMediaMs must NOT spawn twice", t2.newlySpawned.isEmpty())

        // Case B: Re-ingest same window with FRESH IDs (e.g. mergeDuplicates toggle) at exact lastMediaMs = 1_100 ms
        val win0Replaced = listOf(
            DanmakuRawItem(200L, 1_000L, "AtExact1s", windowIndex = 0),
            DanmakuRawItem(201L, 1_100L, "AtExact1100ms", windowIndex = 0),
            DanmakuRawItem(202L, 1_200L, "At1200ms", windowIndex = 0),
        )
        engine.ingestWindowItems(win0Replaced, windowIndex = 0)
        clock.advance(150L)
        val t3 = engine.step(1_250L)
        assertEquals(
            "Replaced window must only spawn strictly future items > lastMediaMs",
            listOf("At1200ms"),
            t3.newlySpawned.map { it.displayText },
        )
    }

    // ---- 12. G5a Cross-Screen Stereoscopic Danmaku Zone (§6.13) ----

    @Test
    fun g5aCrossScreenEarlyDepartureSeekRightEdgeEntryDensityScalingAndBandSpeeds() {
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        // 50 deg screen at 3 m, CROSS overhang = 10 deg -> W = 70 deg (1.4x screen width), lead = 10 / 6.25 = 1600 ms
        engine.updateScreenContext(50.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
        engine.updateSettings(
            DanmakuSettings(
                position = DanmakuPosition.CROSS,
                overhangDeg = 10.0f,
                area = DanmakuArea.HALF,
                density = DanmakuDensity.MEDIUM,
                speed = DanmakuSpeed.NORMAL,
                depthLayer = DepthLayerLevel.MEDIUM,
            ),
        )
        val m = engine.computeLayoutMetrics()
        assertEquals(70.0f, m.zoneWidthDeg, 1e-2f)
        assertEquals(10.0f, m.overhangDeg, 1e-2f)
        assertEquals(56, m.maxOnScreen) // 40 * (70/50) = 56
        assertEquals(1_600L, engine.scrollLeadMs(m))

        // Per-band speeds preserve 0.9 : 1.0 : 1.1 ratio and cap near <= 12 deg/s
        val vFar = engine.bandSpeedDegPerSec(m, DanmakuLayerBand.FAR, layered = true)
        val vMid = engine.bandSpeedDegPerSec(m, DanmakuLayerBand.MID, layered = true)
        val vNear = engine.bandSpeedDegPerSec(m, DanmakuLayerBand.NEAR, layered = true)
        assertEquals(vMid * 0.9f, vFar, 1e-3f)
        assertEquals(vMid * 1.1f, vNear, 1e-3f)
        assertTrue(vNear <= 12.0f + 1e-4f)

        // Item at t = 10,000 ms (track 0 = FAR when layered: vFar = 0.9 * 6.25 = 5.625 deg/s -> lead = 1,778 ms)
        // departs early at 10,000 - 1,778 = 8,222 ms; TOP fixed item waits until exact t = 10,000 ms!
        engine.ingestWindowItems(
            listOf(
                DanmakuRawItem(1L, 5_000L, "跳过前段", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(2L, 10_000L, "跨屏提前出发", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(3L, 10_000L, "顶部准点出现", mode = DanmakuMode.TOP, windowIndex = 0),
            ),
            windowIndex = 0,
        )
        engine.onSeek(7_000L)
        assertTrue("Seek to 7s must NOT backfill 5s item", engine.activeItems.isEmpty())

        clock.advance(1_200L)
        engine.step(8_200L) // 8.2s < 8.222s -> FAR track not yet due
        assertTrue(engine.activeItems.isEmpty())

        clock.advance(50L)
        engine.step(8_250L) // >= 8.222s -> scroll item departs from right overhang on FAR track!
        assertEquals(listOf("跨屏提前出发"), engine.activeItems.map { it.displayText })
        assertEquals(1.0f, engine.activeItems[0].xStartNorm, 1e-4f)

        // Fixed TOP item appears at exact t = 10,000 ms
        for (step in 1..9) {
            clock.advance(200L)
            engine.step(8_250L + step * 200L)
        }
        assertTrue(engine.activeItems.any { it.displayText == "顶部准点出现" })

        // B1 (§6.13 L1389): Seek to 9,000 ms: item at 10,000 ms is in [9,000, 9,000 + lead] ->
        // delayed to depart at raw.timeMs (10,000 ms) from x = 1.0 (NO burst on seek tick!).
        engine.onSeek(9_000L)
        clock.advance(50L)
        engine.step(9_050L)
        assertTrue("Post-seek item in [pos, pos+lead] must NOT burst on seek tick", engine.activeItems.isEmpty())
        clock.advance(950L)
        engine.step(10_000L)
        assertTrue(engine.activeItems.any { it.displayText == "跨屏提前出发" && abs(it.xStartNorm - 1.0f) < 1e-4f })
    }

    @Test
    fun g5aDepthPercentageModelThreeStepClampAtlas108ShelfAndAboveRowSplit() {
        // 1. 3 m screen, default 35% / 10%: far=2.25 m, mid=1.95 m, near=1.65 m
        val d3 = DanmakuDepthMath.computeDepthBandsPct(0f, true, 35f, 10f, 3.0f, DanmakuPosition.CROSS)
        assertEquals(2.25f, d3.farDistM, 0.01f)
        assertEquals(1.95f, d3.midDistM, 0.01f)
        assertEquals(1.65f, d3.nearDistM, 0.01f)
        assertFalse(d3.clampedByDist)
        assertFalse(d3.clampedByInside)

        // 2. 2 m screen: step 1 halves s->5%, step 2 pushes back -> near=1.50 m (25%), mid=1.60 m (20%), far=1.70 m (15%)
        val d2 = DanmakuDepthMath.computeDepthBandsPct(0f, true, 35f, 10f, 2.0f, DanmakuPosition.CROSS)
        assertTrue(d2.clampedByDist)
        assertEquals(5.0f, d2.appliedSpreadPct, 1e-2f)
        assertEquals(20.0f, d2.midPct, 1e-2f)
        assertEquals(1.50f, d2.nearDistM, 0.01f)

        // 3. Step 3 extreme clamp at 1.56 m: stacks all 3 at ceiling (s = 0)
        val dClose = DanmakuDepthMath.computeDepthBandsPct(0f, true, 35f, 10f, 1.56f, DanmakuPosition.CROSS)
        assertTrue(dClose.clampedByDist)
        assertEquals(0.0f, dClose.appliedSpreadPct, 1e-3f)
        assertEquals(dClose.farPct, dClose.nearPct, 1e-3f)

        // 4. INSIDE cap (10% / 5%) vs debug lift
        val dIn = DanmakuDepthMath.computeDepthBandsPct(0f, true, 35f, 10f, 3.0f, DanmakuPosition.INSIDE, false)
        assertTrue(dIn.clampedByInside)
        assertEquals(10.0f, dIn.midPct, 1e-2f)
        assertEquals(5.0f, dIn.appliedSpreadPct, 1e-2f)
        val dInLift = DanmakuDepthMath.computeDepthBandsPct(0f, true, 35f, 10f, 3.0f, DanmakuPosition.INSIDE, true)
        assertFalse(dInLift.clampedByInside)
        assertEquals(35.0f, dInLift.midPct, 1e-2f)

        // 5. Atlas 60/80/108 px shelves hold 104 px near-layer large glyph patches without downscaling
        val atlas = DanmakuAtlasAllocator()
        val bigNearSlot = atlas.allocate(640, 104)
        assertNotNull("108 px shelf must accommodate 104 px near-layer large text patch", bigNearSlot)
        assertEquals(104, bigNearSlot!!.height)

        // 6. ABOVE 3-row strip splits fixed items into ceil(3/2)=2 top rows + 1 bottom row
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.updateSettings(DanmakuSettings(position = DanmakuPosition.ABOVE, rows = 3, gapDeg = 1.0f, overhangDeg = 4.0f))
        val aboveM = engine.computeLayoutMetrics()
        assertEquals(DanmakuPosition.ABOVE, aboveM.effectivePos)
        assertEquals(3, aboveM.scrollTrackCount)
        assertEquals(1, aboveM.bottomTrackCount)
        assertEquals(58.0f, aboveM.zoneWidthDeg, 1e-2f)
    }

    @Test
    fun a1PreviewDoesNotFlapOrSpamClockResetDuringPlaybackWithFutureScheduledItems() {
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.updateScreenContext(50.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
        engine.updateSettings(DanmakuSettings(on = true, position = DanmakuPosition.CROSS))
        engine.setPaused(false)
        engine.setPreviewRequested(true)

        // Future scheduled items at t = 30 s, so scheduled is non-empty but nothing is on screen at t = 1 s
        engine.ingestWindowItems(
            listOf(
                DanmakuRawItem(101L, 30_000L, "未来弹幕1", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(102L, 30_100L, "未来弹幕2", mode = DanmakuMode.SCROLL, windowIndex = 0),
            ),
            windowIndex = 0,
        )

        // S3: Enter hysteresis during playback requires < 2 real items continuously for >= 1 s
        engine.step(1_000L)
        clock.advance(DanmakuEngine.PREVIEW_HYSTERESIS_MS)
        val first = engine.step(2_000L)
        assertTrue("Preview must spawn once < 2 live real items lasts >= 1 s", engine.isPreviewActive)
        assertTrue(first.newlySpawned.isNotEmpty())
        first.newlySpawned.forEach { it.rasterized = true }

        // Subsequent playback ticks while scheduled is non-empty and nothing real has spawned yet:
        // MUST NOT clear+respawn preview and MUST NOT set clockReset!
        for (i in 1..10) {
            clock.advance(100L)
            val res = engine.step(2_000L + i * 100L)
            assertTrue("Preview must stay active without flapping on tick $i", engine.isPreviewActive)
            assertTrue("Preview must not respawn every tick (tick $i)", res.newlySpawned.isEmpty())
            assertFalse("clockReset must NOT fire every tick (tick $i)", res.clockReset)
        }
    }

    @Test
    fun a2ZoneElevationLimitsAtHorizonAndF3BidirectionalFallbackMatchC() {
        // S10 A2 + F3: Load the exact same shared golden table verified by C (test_overlay.c)
        val stream = javaClass.classLoader!!.getResourceAsStream("a2_zone_expected.csv")
        assertNotNull("Shared a2_zone_expected.csv fixture must exist on test classpath", stream)
        val lines = stream!!.bufferedReader().use { it.readLines() }
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        assertEquals(4, lines.size)

        fun posFromCode(code: Int): DanmakuPosition = when (code) {
            1 -> DanmakuPosition.ABOVE
            2 -> DanmakuPosition.BELOW
            3 -> DanmakuPosition.INSIDE
            else -> DanmakuPosition.CROSS
        }
        fun areaFromCode(code: Int): DanmakuArea = when (code) {
            0 -> DanmakuArea.FULL
            2 -> DanmakuArea.QUARTER
            else -> DanmakuArea.HALF
        }

        for (line in lines) {
            val cols = line.split(",")
            assertEquals(14, cols.size)
            val pos = posFromCode(cols[0].toInt())
            val s = cols[1].toFloat()
            val v = cols[2].toFloat()
            val area = areaFromCode(cols[3].toInt())
            val font = cols[4].toFloat()
            val reqOvh = cols[5].toFloat()
            val reqGap = cols[6].toFloat()
            val reqRows = cols[7].toInt()
            val expEffPos = posFromCode(cols[8].toInt())
            val expTop = cols[9].toFloat()
            val expBot = cols[10].toFloat()
            val expTracks = cols[11].toInt()
            val expWidth = cols[12].toFloat()
            val expClamp = cols[13].toInt()

            val lay = DanmakuDepthMath.resolveZoneLayout(
                requestedPos = pos,
                screenFovDeg = s,
                screenVFovDeg = v,
                screenCenterElevDeg = 0.0f,
                cylinderSupported = true,
                roomOn = false,
                roomMaxWidthDeg = 0.0f,
                area = area,
                fontDeg = font,
                requestedOverhangDeg = reqOvh,
                requestedGapDeg = reqGap,
                requestedRows = reqRows,
            )
            assertEquals("pos=$pos effectivePos", expEffPos, lay.effectivePos)
            assertEquals("pos=$pos topElevDeg", expTop, lay.topElevDeg, 1e-3f)
            assertEquals("pos=$pos botElevDeg", expBot, lay.botElevDeg, 1e-3f)
            assertEquals("pos=$pos trackCount", expTracks, lay.trackCount)
            assertEquals("pos=$pos widthDeg", expWidth, lay.widthDeg, 1e-3f)
            assertEquals("pos=$pos clampMask", expClamp, lay.clampMask)
        }

        // F3 defaults: ABOVE, 3 rows, width S+20 deg (overhang=10 deg), gap +1.0 deg
        val defSettings = DanmakuSettings()
        assertEquals(DanmakuPosition.ABOVE, defSettings.position)
        assertEquals(10.0f, defSettings.overhangDeg, 1e-4f)
        assertEquals(1.0f, defSettings.gapDeg, 1e-4f)
        assertEquals(3, defSettings.rows)

        // F3 + A5/A6 high screen (+38 deg) -> ABOVE automatically falls back to BELOW (matches C test_overlay.c!)
        val highFallback = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.ABOVE,
            screenFovDeg = 50.0f,
            screenVFovDeg = 28.125f,
            screenCenterElevDeg = 38.0f,
            cylinderSupported = true,
            roomOn = false,
            roomMaxWidthDeg = 0.0f,
            area = DanmakuArea.HALF,
            fontDeg = 1.4f,
            requestedOverhangDeg = 10.0f,
            requestedGapDeg = 1.0f,
            requestedRows = 3,
        )
        assertEquals(DanmakuPosition.BELOW, highFallback.effectivePos)
        assertTrue((highFallback.clampMask and XrShared.DANMAKU_CLAMP_FALLBACK_BELOW) != 0)
        assertTrue((highFallback.clampMask and XrShared.DANMAKU_CLAMP_TOP_LIMIT) != 0)
        assertEquals(-15.0625f, highFallback.topElevDeg, 1e-3f)
        assertEquals(-21.0225f, highFallback.botElevDeg, 1e-3f)

        // F3 + A5/A6 low screen (-34 deg) -> BELOW automatically falls back to ABOVE (matches C test_overlay.c!)
        val lowFallback = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.BELOW,
            screenFovDeg = 50.0f,
            screenVFovDeg = 28.125f,
            screenCenterElevDeg = -34.0f,
            cylinderSupported = true,
            roomOn = false,
            roomMaxWidthDeg = 0.0f,
            area = DanmakuArea.HALF,
            fontDeg = 1.4f,
            requestedOverhangDeg = 10.0f,
            requestedGapDeg = 1.0f,
            requestedRows = 3,
        )
        assertEquals(DanmakuPosition.ABOVE, lowFallback.effectivePos)
        assertTrue((lowFallback.clampMask and XrShared.DANMAKU_CLAMP_FALLBACK_ABOVE) != 0)
        assertTrue((lowFallback.clampMask and XrShared.DANMAKU_CLAMP_BOT_LIMIT) != 0)
        assertEquals(21.0225f, lowFallback.topElevDeg, 1e-3f)
        assertEquals(15.0625f, lowFallback.botElevDeg, 1e-3f)
    }

    @Test
    fun a5AndA6NonOverlapOrderAndTiltedScreenPlaneLimitsMatchC() {
        // A5: Negative gap clamped to >= 1.0 deg (never overlaps picture)
        val negGap = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.ABOVE,
            screenFovDeg = 50.0f,
            screenVFovDeg = 28.125f,
            screenCenterElevDeg = 0.0f,
            cylinderSupported = true,
            roomOn = false,
            roomMaxWidthDeg = 0.0f,
            area = DanmakuArea.HALF,
            fontDeg = 1.4f,
            requestedOverhangDeg = 10.0f,
            requestedGapDeg = -3.0f,
            requestedRows = 3,
        )
        assertEquals(DanmakuPosition.ABOVE, negGap.effectivePos)
        assertEquals(1.0f, negGap.gapDeg, 1e-4f)
        assertEquals(0.0f, negGap.picOverlapBotFrac, 1e-4f)

        // A5 step 1: reduce rows first (3 -> 2 -> 1) keeping >= 1 deg gap
        val twoRows = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.ABOVE,
            screenFovDeg = 50.0f,
            screenVFovDeg = 28.125f,
            screenCenterElevDeg = 35.0f,
            cylinderSupported = true,
            roomOn = false,
            roomMaxWidthDeg = 0.0f,
            area = DanmakuArea.HALF,
            fontDeg = 1.4f,
            requestedOverhangDeg = 10.0f,
            requestedGapDeg = 1.0f,
            requestedRows = 3,
        )
        assertEquals(DanmakuPosition.ABOVE, twoRows.effectivePos)
        assertEquals(2, twoRows.rows)
        assertEquals(1.0f, twoRows.gapDeg, 1e-4f)
        assertEquals(0.0f, twoRows.picOverlapBotFrac, 1e-4f)

        // A5 step 3: neither side fits -> 1 row on default/requested side with 1 deg gap
        val neitherFits = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.ABOVE,
            screenFovDeg = 90.0f,
            screenVFovDeg = 103.0f,
            screenCenterElevDeg = 2.5f,
            cylinderSupported = true,
            roomOn = false,
            roomMaxWidthDeg = 0.0f,
            area = DanmakuArea.HALF,
            fontDeg = 1.4f,
            requestedOverhangDeg = 10.0f,
            requestedGapDeg = 1.0f,
            requestedRows = 3,
        )
        assertEquals(DanmakuPosition.ABOVE, neitherFits.effectivePos)
        assertEquals(1, neitherFits.rows)
        assertEquals(1.0f, neitherFits.gapDeg, 1e-4f)
        assertEquals(0.0f, neitherFits.picOverlapBotFrac, 1e-4f)

        // A6: Tilted vs vertical screen plane limits at +35 deg elevation
        val vertical35 = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.ABOVE,
            screenFovDeg = 50.0f,
            screenVFovDeg = 28.125f,
            screenCenterElevDeg = 35.0f,
            cylinderSupported = true,
            roomOn = false,
            roomMaxWidthDeg = 0.0f,
            area = DanmakuArea.HALF,
            fontDeg = 1.4f,
            requestedOverhangDeg = 10.0f,
            requestedGapDeg = 1.0f,
            requestedRows = 3,
            screenPitchDeg = 0.0f,
        )
        assertEquals(DanmakuPosition.ABOVE, vertical35.effectivePos)
        assertEquals(3, vertical35.rows)
    }

    @Test
    fun b1PerLayerEarlyDepartureAcrossPlaybackSpeedsAndNoPostSeekBurst() {
        // 1. Verify FAR / MID / NEAR arrival at picture right edge matches exact timestamp at 0.5x, 1.0x, 2.0x!
        for (speed in floatArrayOf(0.5f, 1.0f, 2.0f)) {
            val clock = VirtualClock(0L)
            val engine = DanmakuEngine(clock)
            engine.updateScreenContext(60.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
            engine.updateSettings(
                DanmakuSettings(
                    position = DanmakuPosition.CROSS,
                    overhangDeg = 10.0f,
                    speed = DanmakuSpeed.NORMAL,
                    depthLayer = DepthLayerLevel.MEDIUM, // layered 0.9 / 1.0 / 1.1
                ),
            )
            engine.setPlaybackSpeed(speed)
            val m = engine.computeLayoutMetrics()
            // Spec §6.13 L1384: at 60 deg (7.5 deg/s mid) & 10 deg overhang: 1.481 / 1.333 / 1.212 s scaled by speed!
            val leadFar = engine.scrollLeadMs(m, DanmakuLayerBand.FAR, layered = true)
            val leadMid = engine.scrollLeadMs(m, DanmakuLayerBand.MID, layered = true)
            val leadNear = engine.scrollLeadMs(m, DanmakuLayerBand.NEAR, layered = true)
            assertEquals(1481.0 * speed, leadFar.toDouble(), 5.0)
            assertEquals(1333.0 * speed, leadMid.toDouble(), 5.0)
            assertEquals(1212.0 * speed, leadNear.toDouble(), 5.0)

            // 3 items sharing target timestamp 20,000 ms; tracks 0=FAR, 1=MID, 2=NEAR
            // Pre-occupy track 0 with an item at 19,500 ms if needed? No: feed 3 items all at 20,000 ms,
            // and verify each band departs at its own lead so all 3 reach picture right edge (1 - 10/80 = 0.875)
            // at mediaPos == 20,000 ms!
            val targetMs = 20_000L
            val items = listOf(
                // Block FAR tracks (0, 4) with items at 19,950 & 19,960 so 20,000 ms items land on FAR, MID, NEAR
                DanmakuRawItem(1L, targetMs, "远层弹幕", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(2L, targetMs, "中层弹幕", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(3L, targetMs, "近层弹幕", mode = DanmakuMode.SCROLL, windowIndex = 0),
            )
            // Use ABOVE 3 rows (gapDeg = 1.0f; all 3 rows fit below +55 deg world ceiling on a 60 deg screen)
            // -> tracks are strictly 0=FAR, 1=MID, 2=NEAR!
            engine.updateSettings(
                DanmakuSettings(
                    position = DanmakuPosition.ABOVE,
                    rows = 3,
                    gapDeg = 1.0f,
                    overhangDeg = 10.0f,
                    speed = DanmakuSpeed.NORMAL,
                    depthLayer = DepthLayerLevel.MEDIUM,
                ),
            )
            engine.ingestWindowItems(items, windowIndex = 0)
            engine.onSeek(10_000L)

            var curMedia = 10_000L
            val stepWallMs = 10L
            val stepMediaMs = (stepWallMs * speed).toLong()
            while (curMedia < targetMs) {
                clock.advance(stepWallMs)
                curMedia += stepMediaMs
                engine.step(curMedia)
            }
            // At exact targetMs, all 3 bands (FAR, MID, NEAR) must be right at picRightNorm = 1 - 10/80 = 0.875!
            val picRightNorm = 1.0f - (10.0f / 80.0f)
            assertEquals("All 3 bands must be active at targetMs (speed=$speed)", 3, engine.activeItems.size)
            val bandsSeen = engine.activeItems.map { it.layerBand }.toSet()
            assertEquals(setOf(DanmakuLayerBand.FAR, DanmakuLayerBand.MID, DanmakuLayerBand.NEAR), bandsSeen)
            for (it in engine.activeItems) {
                val xAtTarget = it.xNormAt(engine.currentTimelineRealMs)
                // S10 B1: Tight <= 0.005f tolerance so 1.0x speed discriminates per-band lead times cleanly
                assertEquals(
                    "Band ${it.layerBand} at speed $speed must hit picture right edge at targetMs",
                    picRightNorm,
                    xAtTarget,
                    0.004f,
                )
            }
        }

        // 2. Post-seek burst check (§6.13 L1389): 5 items inside [10,000, 10,000 + leadNear (11,212)]
        //    after seeking to 10,000 ms must NOT burst on the seek tick; each departs at raw.timeMs from x = 1.0!
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.updateScreenContext(60.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
        engine.updateSettings(DanmakuSettings(position = DanmakuPosition.CROSS, overhangDeg = 10.0f))
        engine.ingestWindowItems(
            listOf(
                DanmakuRawItem(10L, 10_200L, "p1", windowIndex = 0),
                DanmakuRawItem(11L, 10_450L, "p2", windowIndex = 0),
                DanmakuRawItem(12L, 10_700L, "p3", windowIndex = 0),
                DanmakuRawItem(13L, 10_950L, "p4", windowIndex = 0),
                DanmakuRawItem(14L, 11_150L, "p5", windowIndex = 0),
            ),
            windowIndex = 0,
        )
        engine.onSeek(10_000L)
        clock.advance(50L)
        engine.step(10_050L)
        assertEquals("Zero items should burst on the seek tick", 0, engine.activeItems.size)

        clock.advance(200L)
        engine.step(10_250L)
        assertEquals(listOf("p1"), engine.activeItems.map { it.displayText })
        assertEquals(1.0f, engine.activeItems[0].xStartNorm, 1e-4f)

        clock.advance(250L)
        engine.step(10_500L)
        assertEquals(listOf("p1", "p2"), engine.activeItems.map { it.displayText })
    }

    @Test
    fun b3AutoPushAnchorsFarLayerSpecExampleAndB8PreviewRulesAndB12MergeToggle() {
        // B3: Exact ux-spec.md L1347 example (3.0 m, content 0.50 deg, f=35%, s=10%, auto ON) -> 1.95/1.80/1.65 m
        val b3 = DanmakuDepthMath.computeDepthBandsPct(0.50f, true, 35.0f, 10.0f, 3.0f, DanmakuPosition.CROSS)
        assertEquals(1.95f, b3.farDistM, 0.01f)
        assertEquals(1.80f, b3.midDistM, 0.01f)
        assertEquals(1.65f, b3.nearDistM, 0.01f)

        // B8: No preview when danmaku is OFF (even if allowWhenDanmakuOff=true is passed),
        //     and preview stays active when < 2 live real items (exits once 2nd real item places)!
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.updateScreenContext(50.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
        engine.updateSettings(DanmakuSettings(on = false, position = DanmakuPosition.CROSS))
        engine.setPreviewRequested(requested = true, allowWhenDanmakuOff = true)
        engine.step(1_000L)
        assertFalse("Preview MUST NOT appear when danmaku is OFF", engine.isPreviewActive)
        assertTrue(engine.activeItems.isEmpty())

        // Turn danmaku ON with 1 live real item -> after 1 s hysteresis preview shows alongside it (< 2 live)!
        engine.updateSettings(DanmakuSettings(on = true, position = DanmakuPosition.INSIDE))
        engine.ingestWindowItems(
            listOf(
                DanmakuRawItem(1L, 1_100L, "真实1", windowIndex = 0),
                DanmakuRawItem(2L, 2_500L, "真实2", windowIndex = 0),
            ),
            windowIndex = 0,
        )
        clock.advance(100L)
        engine.step(1_100L) // 1 real item live -> timer starts
        assertEquals(1, engine.activeItems.count { !it.isPreview })
        clock.advance(DanmakuEngine.PREVIEW_HYSTERESIS_MS)
        engine.step(2_100L) // < 2 for >= 1 s -> preview active AND real item preserved!
        assertEquals(1, engine.activeItems.count { !it.isPreview })
        assertTrue("Preview must show when fewer than 2 live real items for >= 1 s", engine.isPreviewActive)

        clock.advance(400L)
        engine.step(2_500L) // 2nd real item spawns -> liveRealCount == 2 -> high timer starts
        assertEquals(2, engine.activeItems.count { !it.isPreview })
        clock.advance(DanmakuEngine.PREVIEW_HYSTERESIS_MS)
        engine.step(3_500L) // >= 2 for >= 1 s -> preview exits cleanly!
        assertEquals(2, engine.activeItems.count { !it.isPreview })
        assertFalse("Preview must exit once >= 2 live real items holds for >= 1 s", engine.isPreviewActive)

        // Pausing with >= 2 live real items brings preview back immediately while preserving frozen real items!
        engine.setPaused(true)
        clock.advance(100L)
        engine.step(3_500L)
        assertTrue("Preview must show when paused", engine.isPreviewActive)
        assertEquals("Paused real items must remain intact", 2, engine.activeItems.count { !it.isPreview })

        // B12: Toggling mergeDuplicates inside the early-departure window must NOT re-emit on-screen comments!
        val c12 = VirtualClock(0L)
        val e12 = DanmakuEngine(c12)
        e12.updateScreenContext(50.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
        e12.updateSettings(DanmakuSettings(on = true, position = DanmakuPosition.CROSS, overhangDeg = 10.0f))
        // Initial merged window 0: merged comment at 10,000 ms (ID 100) + future comment at 15,000 ms (ID 101)
        e12.ingestWindowItems(
            listOf(
                DanmakuRawItem(100L, 10_000L, "哈哈哈", repeatCount = 3, windowIndex = 0),
                DanmakuRawItem(101L, 15_000L, "后面弹幕", repeatCount = 1, windowIndex = 0),
            ),
            windowIndex = 0,
        )
        e12.onSeek(7_000L)
        // Advance to mediaPos = 9,000 ms: the 10,000 ms merged comment departed early (~8,222 ms) and is on screen!
        var t = 7_000L
        while (t < 9_000L) {
            c12.advance(100L)
            t += 100L
            e12.step(t)
        }
        assertEquals(listOf("哈哈哈 ×3"), e12.activeItems.map { it.displayText })

        // User toggles mergeDuplicates OFF -> fetcher re-fetches window 0 with fresh IDs (200..203)!
        e12.ingestWindowItems(
            listOf(
                DanmakuRawItem(200L, 10_000L, "哈哈哈", repeatCount = 1, windowIndex = 0),
                DanmakuRawItem(201L, 10_200L, "哈哈哈", repeatCount = 1, windowIndex = 0),
                DanmakuRawItem(202L, 10_400L, "哈哈哈", repeatCount = 1, windowIndex = 0),
                DanmakuRawItem(203L, 15_000L, "后面弹幕", repeatCount = 1, windowIndex = 0),
            ),
            windowIndex = 0,
        )
        c12.advance(100L)
        val afterToggle = e12.step(9_100L)
        assertTrue(
            "Toggling mergeDuplicates inside early-departure window must NOT re-emit already-scanned comments",
            afterToggle.newlySpawned.isEmpty(),
        )
        assertEquals(1, e12.activeItems.size)
        // Future comment at 15,000 ms still arrives normally later!
        while (t < 14_000L) {
            c12.advance(100L)
            t += 100L
            e12.step(t)
        }
        assertTrue(e12.activeItems.any { it.displayText == "后面弹幕" })
    }

    @Test
    fun s1KotlinNativeDanmakuGlGateAgreement() {
        // S1: Kotlin policy gate agrees with native overlayShouldInitDanmakuGl:
        // OFF or glUnavailable -> ALWAYS false (even with preview or outline active!)
        assertFalse(
            DanmakuSessionManager.shouldEnableNativeDanmaku(
                glUnavailable = false, danmakuOn = false, hasActiveSource = true,
                previewActive = true, outlineMode = XrShared.DANMAKU_OUTLINE_GRAB,
            ),
        )
        assertFalse(
            DanmakuSessionManager.shouldEnableNativeDanmaku(
                glUnavailable = true, danmakuOn = true, hasActiveSource = true,
                previewActive = true, outlineMode = XrShared.DANMAKU_OUTLINE_GRAB,
            ),
        )
        // ON with no source, no preview, no outline -> false (zero GL allocation!)
        assertFalse(
            DanmakuSessionManager.shouldEnableNativeDanmaku(
                glUnavailable = false, danmakuOn = true, hasActiveSource = false,
                previewActive = false, outlineMode = XrShared.DANMAKU_OUTLINE_NONE,
            ),
        )
        // ON with source OR preview OR outline -> true!
        assertTrue(
            DanmakuSessionManager.shouldEnableNativeDanmaku(
                glUnavailable = false, danmakuOn = true, hasActiveSource = true,
                previewActive = false, outlineMode = XrShared.DANMAKU_OUTLINE_NONE,
            ),
        )
        assertTrue(
            DanmakuSessionManager.shouldEnableNativeDanmaku(
                glUnavailable = false, danmakuOn = true, hasActiveSource = false,
                previewActive = true, outlineMode = XrShared.DANMAKU_OUTLINE_NONE,
            ),
        )
        assertTrue(
            DanmakuSessionManager.shouldEnableNativeDanmaku(
                glUnavailable = false, danmakuOn = true, hasActiveSource = false,
                previewActive = false, outlineMode = XrShared.DANMAKU_OUTLINE_IDLE,
            ),
        )
    }

    @Test
    fun s2PreviewAndRealCommentsNeverShareLanes() {
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.updateScreenContext(50.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
        engine.updateSettings(DanmakuSettings(on = true, position = DanmakuPosition.INSIDE))
        engine.setPaused(false)
        engine.setPreviewRequested(true)

        // Enter preview after 1 s with no live comments: 3 SCROLL (tracks 0,1,2) + 1 gold TOP (track 0)
        engine.step(1_000L)
        clock.advance(DanmakuEngine.PREVIEW_HYSTERESIS_MS)
        val entered = engine.step(2_000L)
        entered.newlySpawned.forEach { it.rasterized = true }
        assertTrue(engine.isPreviewActive)
        assertEquals(3, engine.activeItems.count { it.isPreview && it.mode == DanmakuMode.SCROLL })
        assertEquals(1, engine.activeItems.count { it.isPreview && it.mode == DanmakuMode.TOP && it.trackIndex == 0 })

        // Ingest 1 real SCROLL (will claim track 0) and 1 real TOP (will claim TOP track 0)
        engine.ingestWindowItems(
            listOf(
                DanmakuRawItem(10L, 2_200L, "real-scroll-0", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(11L, 2_200L, "real-top-0", mode = DanmakuMode.TOP, windowIndex = 0),
            ),
            windowIndex = 0,
        )
        clock.advance(200L)
        val afterReal = engine.step(2_200L)
        afterReal.newlySpawned.forEach { it.rasterized = true }

        // Real SCROLL on track 0 evicted preview SCROLL on track 0; real TOP evicted gold TOP preview!
        assertTrue(engine.activeItems.any { !it.isPreview && it.mode == DanmakuMode.SCROLL && it.trackIndex == 0 })
        assertFalse(
            "Preview SCROLL on track 0 must be evicted when real comment claims track 0",
            engine.activeItems.any { it.isPreview && it.mode == DanmakuMode.SCROLL && it.trackIndex == 0 },
        )
        assertTrue(engine.activeItems.any { !it.isPreview && it.mode == DanmakuMode.TOP && it.trackIndex == 0 })
        assertFalse(
            "Gold TOP preview on track 0 must be evicted when first real TOP comment spawns",
            engine.activeItems.any { it.isPreview && it.mode == DanmakuMode.TOP && it.trackIndex == 0 },
        )
        // Unoccupied preview lanes (SCROLL tracks 1 & 2) remain alive undisturbed!
        assertEquals(2, engine.activeItems.count { it.isPreview && it.mode == DanmakuMode.SCROLL })

        // Pausing & requesting preview must NOT spawn preview into lanes already occupied by real items!
        engine.setPaused(true)
        clock.advance(100L)
        engine.step(2_200L)
        assertFalse(engine.activeItems.any { it.isPreview && it.mode == DanmakuMode.SCROLL && it.trackIndex == 0 })
        assertFalse(engine.activeItems.any { it.isPreview && it.mode == DanmakuMode.TOP && it.trackIndex == 0 })
    }

    @Test
    fun s3PreviewHysteresisAroundTwoLiveItemsAndNoRespawnAlive() {
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.updateScreenContext(50.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
        engine.updateSettings(DanmakuSettings(on = true, position = DanmakuPosition.INSIDE))
        engine.setPaused(false)
        engine.setPreviewRequested(true)

        // 1. Must NOT enter preview before < 2 holds for >= 1 s
        engine.step(1_000L)
        assertFalse("Must not enter preview at t=0", engine.isPreviewActive)
        clock.advance(500L)
        engine.step(1_500L)
        assertFalse("Must not enter preview at t=500ms", engine.isPreviewActive)
        clock.advance(450L)
        engine.step(1_950L)
        assertFalse("Must not enter preview at t=950ms", engine.isPreviewActive)
        clock.advance(50L)
        val enterRes = engine.step(2_000L)
        assertTrue("Must enter preview at t=1000ms", engine.isPreviewActive)
        enterRes.newlySpawned.forEach { it.rasterized = true }
        val alivePreviewIdsByLane = engine.activeItems
            .filter { it.isPreview }
            .associate { Pair(it.mode, it.trackIndex) to it.runtimeId }
        assertEquals(4, alivePreviewIdsByLane.size)

        // 2. Spawn 2 real comments (tracks 0 & 1 -> S2 evicts previews on tracks 0 & 1; track 2 & TOP stay alive)
        engine.ingestWindowItems(
            listOf(
                DanmakuRawItem(1L, 2_100L, "r1", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(2L, 2_100L, "r2", mode = DanmakuMode.SCROLL, windowIndex = 0),
            ),
            windowIndex = 0,
        )
        clock.advance(100L)
        engine.step(2_100L).newlySpawned.forEach { it.rasterized = true }
        assertEquals(2, engine.activeItems.count { !it.isPreview })
        assertTrue("Remaining preview lanes stay active during < 1 s leave hysteresis", engine.isPreviewActive)

        // 3. At +900 ms with >= 2 real items -> still inside leave hysteresis; alive previews untouched!
        clock.advance(900L)
        val midRes = engine.step(3_000L)
        assertTrue("Must not leave preview at 900 ms (< 1 s)", engine.isPreviewActive)
        assertTrue("Alive previews must not respawn or re-rasterize", midRes.newlySpawned.none { it.isPreview })
        val track2Item = engine.activeItems.first { it.isPreview && it.mode == DanmakuMode.SCROLL && it.trackIndex == 2 }
        assertEquals(alivePreviewIdsByLane[Pair(DanmakuMode.SCROLL, 2)], track2Item.runtimeId)
        assertTrue(track2Item.rasterized)

        // 4. At +1000 ms continuously >= 2 real items -> remaining previews leave cleanly!
        clock.advance(100L)
        engine.step(3_100L)
        assertFalse("Preview must leave once >= 2 holds for >= 1 s", engine.isPreviewActive)
        assertTrue(engine.activeItems.none { it.isPreview })
    }

    @Test
    fun t2PausedPreviewInBusySceneUsesFreeBandLanesAndRespawnsFromRightEdge() {
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.updateScreenContext(50.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
        // CROSS HALF on 50 deg screen has >= 7 tracks: 0=FAR, 1=MID, 2=NEAR, 3=MID, 4=FAR, 5=MID, 6=NEAR
        engine.updateSettings(
            DanmakuSettings(
                on = true,
                position = DanmakuPosition.CROSS,
                area = DanmakuArea.HALF,
                overhangDeg = 0.0f, // zero lead so scheduled items at 1000ms land cleanly on lanes 0..2
            ),
        )
        engine.setPaused(false)
        engine.setPreviewRequested(true)

        // 1. Busy scene: 3 real scrolling comments occupy lanes 0 (FAR), 1 (MID), 2 (NEAR)
        engine.ingestWindowItems(
            listOf(
                DanmakuRawItem(1L, 1_000L, "busy-0-far", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(2L, 1_000L, "busy-1-mid", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(3L, 1_000L, "busy-2-near", mode = DanmakuMode.SCROLL, windowIndex = 0),
            ),
            windowIndex = 0,
        )
        clock.advance(100L)
        engine.step(1_000L).newlySpawned.forEach { it.rasterized = true }
        val realTracks = engine.activeItems.filter { !it.isPreview && it.mode == DanmakuMode.SCROLL }
            .map { it.trackIndex }.toSet()
        assertEquals(setOf(0, 1, 2), realTracks)

        // 2. Pause with Danmaku tab open: MUST spawn previews on free lanes of each depth band (FAR=4, MID=3, NEAR=6)!
        engine.setPaused(true)
        clock.advance(100L)
        val pausedStep = engine.step(1_000L)
        pausedStep.newlySpawned.forEach { it.rasterized = true }
        assertTrue("Paused busy scene must show previews on free band lanes", engine.isPreviewActive)
        val scrollPreviews = engine.activeItems.filter { it.isPreview && it.mode == DanmakuMode.SCROLL }
        assertEquals(
            setOf(DanmakuLayerBand.FAR, DanmakuLayerBand.MID, DanmakuLayerBand.NEAR),
            scrollPreviews.map { it.layerBand }.toSet(),
        )
        for (p in scrollPreviews) {
            assertFalse("Preview lane ${p.trackIndex} must not overlap real lane", p.trackIndex in realTracks)
        }
        assertEquals(4, scrollPreviews.first { it.layerBand == DanmakuLayerBand.FAR }.trackIndex)
        assertEquals(3, scrollPreviews.first { it.layerBand == DanmakuLayerBand.MID }.trackIndex)
        assertEquals(6, scrollPreviews.first { it.layerBand == DanmakuLayerBand.NEAR }.trackIndex)

        // 3. A preview that (re)spawns into a freed lane while preview session is active MUST fly in
        //    from the right edge (xStartNorm == 1.0f), NOT pop mid-zone!
        val clock2 = VirtualClock(0L)
        val engine2 = DanmakuEngine(clock2)
        engine2.updateScreenContext(50.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
        engine2.updateSettings(DanmakuSettings(on = true, position = DanmakuPosition.INSIDE))
        engine2.setPaused(false)
        engine2.setPreviewRequested(true)

        // Enter initial preview on lanes 0, 1, 2
        engine2.step(1_000L)
        clock2.advance(DanmakuEngine.PREVIEW_HYSTERESIS_MS)
        engine2.step(2_000L).newlySpawned.forEach { it.rasterized = true }
        assertEquals(3, engine2.activeItems.count { it.isPreview && it.mode == DanmakuMode.SCROLL })

        // Real comment claims lane 0 -> evicts FAR preview on lane 0 (liveRealCount == 1 < 2, preview stays active)
        engine2.ingestWindowItems(
            listOf(DanmakuRawItem(20L, 2_200L, "real-on-0", mode = DanmakuMode.SCROLL, windowIndex = 0)),
            windowIndex = 0,
        )
        clock2.advance(200L)
        val respawnRes = engine2.step(2_200L)
        respawnRes.newlySpawned.forEach { it.rasterized = true }
        // FAR preview must have respawned into free FAR lane 4 flying in from the right edge (xStartNorm == 1.0f)!
        val respawnedFar = engine2.activeItems.firstOrNull {
            it.isPreview && it.mode == DanmakuMode.SCROLL && it.layerBand == DanmakuLayerBand.FAR
        }
        assertNotNull("FAR preview should respawn into a free FAR lane", respawnedFar)
        assertEquals(4, respawnedFar!!.trackIndex)
        assertEquals(
            "Respawned preview in freed lane must fly in from right edge (xStartNorm = 1.0f), not mid-zone",
            1.0f,
            respawnedFar.xStartNorm,
            1e-4f,
        )
    }

    @Test
    fun item3NearScreenFloatsNothingInsideTheComfortFloor() {
        // At or inside the 1.5 m comfort floor (local playback now reaches 0.5 m) danmaku and
        // subtitles sit on the screen plane: no float, never negative, never NaN
        for (d in floatArrayOf(0.5f, 0.8f, 1.0f, 1.2f, 1.5f)) {
            assertEquals(0.0f, DanmakuDepthMath.maxPhiAtDistDeg(d), 0.0f)
            assertEquals(0.0f, DanmakuDepthMath.maxFloatPctAtDist(d), 0.0f)
        }
        assertEquals(0.0f, DanmakuDepthMath.maxPhiAtDistDeg(Float.NaN), 0.0f)
        assertEquals(0.0f, DanmakuDepthMath.maxFloatPctAtDist(Float.NaN), 0.0f)
        assertTrue(DanmakuDepthMath.maxPhiAtDistDeg(2.0f) > 0.0f)
        assertTrue(DanmakuDepthMath.maxFloatPctAtDist(2.0f) > 0.0f)
        // Strips keep the angular layout they had at 1.2 m (3 / 1.2 = 2.5 was already the cap)
        assertEquals(2.5f, DanmakuDepthMath.stripDistanceScale(0.5f), 1e-5f)
        assertEquals(2.5f, DanmakuDepthMath.stripDistanceScale(1.2f), 1e-5f)
    }

    @Test
    fun nearScreenFallbackIsNativesLatchAndCarriesCommentsOverTheSwap() {
        // Second review M2/S3: native chose band or strip from the held head distance, Kotlin from
        // the palette's distance, so on the 1.2 m detent 1 mm of lean gave native the strip and
        // Kotlin the band; and every swap native published wiped the comments on screen. Now
        // native latches where the screen was put (in below 1.10 m, out at 1.2 m), publishes it
        // (slot 30) and Kotlin takes it from there; a swap native makes carries comments over.
        val vFov = DanmakuDepthMath.verticalFovDeg(50.0f, 16.0f / 9.0f)
        val s = DanmakuSettings(position = DanmakuPosition.SURROUND, rows = 2, sizeTier = TextSizeTier.MEDIUM)
        fun resolve(d: Float, near: Boolean?) = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.SURROUND,
            screenFovDeg = 50.0f,
            screenVFovDeg = vFov,
            area = s.area,
            fontDeg = s.fontAngularDeg(),
            requestedOverhangDeg = s.overhangDeg,
            requestedGapDeg = s.gapDeg,
            requestedRows = s.rows,
            screenDistM = d,
            screenNear = near,
        )
        // The published state wins over Kotlin's distance either way; without one, the old reading
        for (d in floatArrayOf(0.9f, 1.0999f, 1.15f, 1.1998f, 1.1999f, 1.2f, 1.3f, 3.0f)) {
            val band = resolve(d, false)
            assertEquals("d=$d", DanmakuPosition.SURROUND, band.effectivePos)
            assertEquals("d=$d", 0, band.clampMask and XrShared.DANMAKU_CLAMP_SURROUND_NEAR)
            val strip = resolve(d, true)
            assertEquals("d=$d", DanmakuPosition.ABOVE, strip.effectivePos)
            assertTrue("d=$d", (strip.clampMask and XrShared.DANMAKU_CLAMP_SURROUND_NEAR) != 0)
            assertEquals("d=$d", DanmakuDepthMath.surroundAutoTooNear(d), resolve(d, null).effectivePos != DanmakuPosition.SURROUND)
            assertEquals(
                "d=$d",
                DanmakuDepthMath.computeDepthBands(0.0f, s.copy(position = DanmakuPosition.ABOVE), d),
                DanmakuDepthMath.computeDepthBands(0.0f, s, d, screenNear = true),
            )
            assertEquals(
                "d=$d",
                DanmakuDepthMath.surroundNearFallbackPos(DanmakuPosition.SURROUND, false, d, false),
                DanmakuPosition.SURROUND,
            )
        }
        // A band the user placed is never swapped
        assertEquals(
            DanmakuPosition.SURROUND,
            DanmakuDepthMath.surroundNearFallbackPos(DanmakuPosition.SURROUND, true, 0.9f, true),
        )
        assertEquals(
            DanmakuPosition.ABOVE,
            DanmakuDepthMath.surroundNearFallbackPos(DanmakuPosition.ABOVE, false, 3.0f, false),
        )

        fun nativeOf(near: Boolean, settings: DanmakuSettings = s): NativeDanmakuResolvedLayout {
            val lay = resolve(1.2f, near)
            return NativeDanmakuResolvedLayout(
                layout = lay,
                liveDrag = false,
                reqPos = DanmakuPosition.SURROUND,
                reqArea = settings.area,
                reqRows = settings.rows,
                reqFontDeg = settings.fontAngularDeg(),
                reqOverhangDeg = settings.overhangDeg,
                reqGapDeg = settings.gapDeg,
                reqSurroundManual = false,
                screenNear = near,
            )
        }

        // The JNI contract carries it in slot 30; an array of the old 30 floats is refused
        assertEquals(31, NativeDanmakuResolvedLayout.NATIVE_FLOAT_COUNT)
        for (near in listOf(false, true)) {
            val n = nativeOf(near)
            val buf = FloatArray(NativeDanmakuResolvedLayout.NATIVE_FLOAT_COUNT)
            val l = n.layout
            buf[0] = l.effectivePos.nativeCode.toFloat(); buf[1] = l.rows.toFloat(); buf[2] = l.trackCount.toFloat()
            buf[3] = l.widthDeg; buf[4] = l.overhangDeg; buf[5] = l.minWidthDeg; buf[6] = l.maxWidthDeg
            buf[7] = l.topElevDeg; buf[8] = l.botElevDeg; buf[9] = l.heightDeg; buf[10] = l.gapDeg
            buf[11] = l.featherDeg; buf[12] = if (l.isViewerCylinder) 1.0f else 0.0f
            buf[13] = l.clampMask.toFloat(); buf[14] = l.picOverlapTopFrac; buf[15] = l.picOverlapBotFrac
            buf[16] = l.texW.toFloat(); buf[17] = l.texH.toFloat(); buf[18] = l.texMarginV
            buf[19] = if (l.surroundManual) 1.0f else 0.0f; buf[20] = l.surroundAzOffsetDeg
            buf[21] = l.surroundRadiusM; buf[22] = 0.0f
            buf[23] = DanmakuPosition.SURROUND.nativeCode.toFloat(); buf[24] = s.area.ordinal.toFloat()
            buf[25] = s.rows.toFloat(); buf[26] = s.fontAngularDeg(); buf[27] = s.overhangDeg
            buf[28] = s.gapDeg; buf[29] = 0.0f
            buf[30] = if (near) 1.0f else 0.0f
            val decoded = NativeDanmakuResolvedLayout.fromNativeArray(buf)
            assertNotNull(decoded)
            assertEquals(near, decoded!!.screenNear)
            assertTrue(decoded.matches(s))
            assertNull(NativeDanmakuResolvedLayout.fromNativeArray(buf.copyOf(30)))
        }

        // The engine at Kotlin's own 1.2 m (where it read the band) while native has the strip
        val clock = VirtualClock(0L)
        val eng = DanmakuEngine(clock, deferSlotRelease = true)
        eng.updateScreenContext(50.0f, 16.0f / 9.0f, 1.2f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
        eng.updateSettings(s)
        assertEquals(DanmakuPosition.SURROUND, eng.computeZoneLayout().effectivePos)
        eng.applyNativeResolvedLayout(nativeOf(false))
        eng.ingestWindowItems(
            listOf(
                DanmakuRawItem(1L, 100L, "lane-0", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(2L, 100L, "lane-1", mode = DanmakuMode.SCROLL, windowIndex = 0),
            ),
            windowIndex = 0,
        )
        eng.step(0L)
        clock.advance(100L)
        eng.step(100L).newlySpawned.forEach { it.rasterized = true }
        val before = eng.activeItems.map { it.runtimeId }.toSet()
        assertEquals(2, before.size)

        // Native swaps to the strip: the comments are carried over (before: all wiped)
        assertTrue(eng.applyNativeResolvedLayout(nativeOf(true)))
        val strip = eng.computeLayoutMetrics()
        assertEquals(DanmakuPosition.ABOVE, strip.effectivePos)
        val carried = eng.activeItems.filter { it.trackIndex < strip.scrollTrackCount }.map { it.runtimeId }.toSet()
        assertEquals(eng.activeItems.map { it.runtimeId }.toSet(), carried)
        assertEquals(before.filter { id -> eng.activeItems.any { it.runtimeId == id } }.toSet(), carried)
        assertTrue("carried over, not wiped", carried.isNotEmpty())
        val stripBands = eng.computeCurrentDepthBands()
        assertEquals(DanmakuDepthMath.computeDepthBands(0.0f, s.copy(position = DanmakuPosition.ABOVE), 1.2f), stripBands)
        for (it in eng.activeItems) {
            assertEquals(stripBands.phiFor(it.layerBand), it.fixedPhiDeg, 1e-6f)
            val pad = strip.zoneHeightDeg + DanmakuDepthMath.ZONE_TEX_MARGIN_DEG * strip.stripScale
            val fs = if (stripBands.appliedSpreadPct > 0.1f) it.layerBand.fontScale() else 1.0f
            assertEquals(strip.pitchDeg * fs, it.hNormInArea * pad, 1e-3f)
        }

        // A request native has not resolved yet (rows 3) is resolved with native's state, not
        // Kotlin's 1.2 m: still the strip
        val s3 = s.copy(rows = 3)
        eng.updateSettings(s3)
        val pending = eng.computeZoneLayout()
        assertEquals(DanmakuPosition.ABOVE, pending.effectivePos)
        assertTrue((pending.clampMask and XrShared.DANMAKU_CLAMP_SURROUND_NEAR) != 0)
        eng.updateSettings(s)
        assertEquals(DanmakuPosition.ABOVE, eng.computeZoneLayout().effectivePos)
        assertTrue(eng.applyNativeResolvedLayout(nativeOf(false)))

        // And back to the band, still carried
        val band = eng.computeLayoutMetrics()
        assertEquals(DanmakuPosition.SURROUND, band.effectivePos)
        assertTrue(eng.activeItems.isNotEmpty())
        assertTrue(eng.activeItems.all { it.runtimeId in carried && it.trackIndex < band.scrollTrackCount })
        val bandBands = eng.computeCurrentDepthBands()
        for (it in eng.activeItems) {
            assertEquals(bandBands.phiFor(it.layerBand), it.fixedPhiDeg, 1e-6f)
        }

        // The user choosing another position still starts a fresh zone
        eng.updateSettings(s.copy(position = DanmakuPosition.BELOW))
        assertTrue(eng.activeItems.none { !it.isPreview })
    }

    @Test
    fun nearScreenStartsInTheStateSavedWithThePlacement() {
        // Third review NIT: native's latch began every session unseeded (the band at 1.15 m) while
        // Kotlin read its 1.15 m against 1.2 m (the strip), so a saved 1.15 m screen came up as
        // the strip here and swapped at native's first layout, and one left as the strip came back
        // as the band. Now the state is saved with the placement, native restores it (native
        // testSurroundNearLatchSurvivesARestart) and Kotlin's first layout starts from it.
        assertEquals(1.10f, DanmakuDepthMath.SURROUND_NEAR_ENTER_M, 0f)
        for (d in floatArrayOf(0.9f, 1.05f, 1.0999f, 1.10f, 1.15f, 1.1999f, 1.3f, 3.0f)) {
            assertTrue("d=$d", DanmakuDepthMath.surroundNearStart(true, d))
            assertFalse("d=$d", DanmakuDepthMath.surroundNearStart(false, d))
            // Nothing saved: where native's unseeded latch starts
            assertEquals("d=$d", d < 1.10f, DanmakuDepthMath.surroundNearStart(null, d))
        }
        assertFalse(DanmakuDepthMath.surroundNearStart(null, 0.0f))
        assertFalse(DanmakuDepthMath.surroundNearStart(null, Float.NaN))

        var beforeSwaps = 0
        var afterSwaps = 0
        for (saved in listOf<Boolean?>(true, false, null)) {
            for (d in floatArrayOf(1.05f, 1.15f, 1.3f)) {
                // What native starts in: the saved state, else its unseeded start
                val nativeNear = saved ?: (d < 1.10f)
                val wantPos = if (nativeNear) DanmakuPosition.ABOVE else DanmakuPosition.SURROUND
                val palette = PaletteController(
                    initialGlobal = GlobalPaletteSettings(
                        danmakuPosition = DanmakuPosition.SURROUND,
                        dmAboveRows = 2,
                        screenDistM = d,
                        screenNearSaved = saved,
                    ),
                )
                val eng = DanmakuEngine(VirtualClock(0L), deferSlotRelease = true)
                DanmakuContextSync.syncFromPalette(palette, eng, 1920, 1080, 0.0f, 0.0f, null, 0.0f, null)
                val palLay = palette.computeCurrentZoneLayout()
                val engLay = eng.computeZoneLayout()
                assertEquals("saved=$saved d=$d", wantPos, palLay.effectivePos)
                assertEquals("saved=$saved d=$d", wantPos, engLay.effectivePos)
                assertEquals(nativeNear, (engLay.clampMask and XrShared.DANMAKU_CLAMP_SURROUND_NEAR) != 0)
                val bandsBefore = eng.computeCurrentDepthBands()
                // Before, Kotlin started from its distance against 1.2 m
                if (DanmakuDepthMath.surroundAutoTooNear(d) != nativeNear) beforeSwaps++

                // Native's first layout, in the same state: nothing changes position
                val req = DanmakuSettings.fromGlobalPalette(palette.global)
                fun nativeOf(near: Boolean) = NativeDanmakuResolvedLayout(
                    layout = DanmakuDepthMath.resolveZoneLayout(
                        requestedPos = DanmakuPosition.SURROUND,
                        screenFovDeg = palette.global.screenFovDeg,
                        screenVFovDeg = DanmakuDepthMath.verticalFovDeg(palette.global.screenFovDeg, 16.0f / 9.0f),
                        area = req.area,
                        fontDeg = req.fontAngularDeg(),
                        requestedOverhangDeg = req.overhangDeg,
                        requestedGapDeg = req.gapDeg,
                        requestedRows = req.rows,
                        screenDistM = d,
                        screenNear = near,
                    ),
                    liveDrag = false,
                    reqPos = DanmakuPosition.SURROUND,
                    reqArea = req.area,
                    reqRows = req.rows,
                    reqFontDeg = req.fontAngularDeg(),
                    reqOverhangDeg = req.overhangDeg,
                    reqGapDeg = req.gapDeg,
                    reqSurroundManual = false,
                    screenNear = near,
                )
                eng.applyNativeResolvedLayout(nativeOf(nativeNear))
                if (eng.computeZoneLayout().effectivePos != engLay.effectivePos) afterSwaps++
                assertEquals(bandsBefore, eng.computeCurrentDepthBands())
                palette.nativeDanmakuLayout = nativeOf(nativeNear)
                if (palette.computeCurrentZoneLayout().effectivePos != palLay.effectivePos) afterSwaps++
                // Once native has published, its state wins over the saved one
                eng.applyNativeResolvedLayout(nativeOf(!nativeNear))
                assertEquals(!nativeNear, eng.computeZoneLayout().effectivePos == DanmakuPosition.ABOVE)
                palette.nativeDanmakuLayout = nativeOf(!nativeNear)
                assertEquals(!nativeNear, palette.computeCurrentZoneLayout().effectivePos == DanmakuPosition.ABOVE)
            }
        }
        println("near-screen start against native's first layout: swaps before $beforeSwaps after $afterSwaps")
        assertTrue(beforeSwaps > 0)
        assertEquals(0, afterSwaps)

        // What is saved reaches the palette's settings from the prefs (PaletteStore.readGlobal)
        val pose = "0.0,1.2,-1.15,0.0,0.0,0.0,1.0,1.0,0.0,0.0,1,0.0,1.2,0.0"
        for ((suffix, want) in listOf(",1,1.15" to true, ",0,1.15" to false, "" to null)) {
            val store = MapPrefsStore()
            store.asSharedPreferences().edit()
                .putString(com.limelight.preferences.PreferenceConfiguration.VR_LOCAL_SCREEN_POSE_PREF_STRING, pose + suffix)
                .apply()
            assertEquals("suffix=$suffix", want, PaletteStore.readGlobal(store).screenNearSaved)
        }
        assertNull(PaletteStore.readGlobal(MapPrefsStore()).screenNearSaved)
    }

    @Test
    fun automaticSurroundBandInFrontOfNearScreenFallsBackToAboveStripLikeNative() {
        // The automatic band keeps its 0.8 m minimum radius, so in front of a screen nearer than
        // 1.2 m it would sit less than the 0.4 m margin in front of the picture (behind it below
        // 0.8 m). There it resolves as the ABOVE strip flagged DANMAKU_CLAMP_SURROUND_NEAR, as in
        // native testSurroundBandDroppedInFrontOfNearScreen.
        assertEquals(1.2f, DanmakuDepthMath.SURROUND_NEAR_SCREEN_M, 1e-6f)
        var strips = 0
        var bands = 0
        for (i in 0..250) {
            val d = 0.5f + 0.01f * i
            val lay = DanmakuDepthMath.resolveZoneLayout(
                requestedPos = DanmakuPosition.SURROUND,
                screenFovDeg = 50.0f,
                screenVFovDeg = 28.125f,
                requestedRows = 2,
                screenDistM = d,
            )
            val near = d < 1.2f - 1e-4f
            assertEquals("d=$d", near, DanmakuDepthMath.surroundAutoTooNear(d))
            if (lay.effectivePos == DanmakuPosition.SURROUND) {
                bands++
                assertFalse("d=$d", near)
                assertTrue("d=$d", d - lay.surroundRadiusM >= DanmakuDepthMath.SURROUND_SCREEN_MARGIN_M - 1e-5f)
                assertEquals(0, lay.clampMask and XrShared.DANMAKU_CLAMP_SURROUND_NEAR)
            } else {
                strips++
                assertTrue("d=$d", near)
                val above = DanmakuDepthMath.resolveZoneLayout(
                    requestedPos = DanmakuPosition.ABOVE,
                    screenFovDeg = 50.0f,
                    screenVFovDeg = 28.125f,
                    requestedRows = 2,
                    screenDistM = d,
                )
                assertEquals("d=$d", above.copy(clampMask = above.clampMask or XrShared.DANMAKU_CLAMP_SURROUND_NEAR), lay)
            }
        }
        assertEquals(70, strips)
        assertEquals(181, bands)

        // Unset distance reads as 3 m; a band the user placed keeps its radius
        assertFalse(DanmakuDepthMath.surroundAutoTooNear(0.0f))
        assertFalse(DanmakuDepthMath.surroundAutoTooNear(Float.NaN))
        val manual = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.SURROUND,
            screenFovDeg = 50.0f,
            screenVFovDeg = 28.125f,
            screenDistM = 0.6f,
            surroundManual = true,
            surroundElevDeg = -30.0f,
            surroundRadiusM = 2.5f,
        )
        assertEquals(DanmakuPosition.SURROUND, manual.effectivePos)
        assertEquals(2.5f, manual.surroundRadiusM, 1e-6f)

        // A high near screen takes the usual ABOVE -> BELOW fallback, still flagged
        val high = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.SURROUND,
            screenFovDeg = 50.0f,
            screenVFovDeg = 28.125f,
            screenCenterElevDeg = 40.0f,
            requestedRows = 2,
            screenDistM = 0.9f,
        )
        assertEquals(DanmakuPosition.BELOW, high.effectivePos)
        assertTrue((high.clampMask and XrShared.DANMAKU_CLAMP_FALLBACK_BELOW) != 0)
        assertTrue((high.clampMask and XrShared.DANMAKU_CLAMP_SURROUND_NEAR) != 0)

        // Depth bands follow the resolved strip, not the 0.8 m band radius
        val auto = DanmakuSettings(position = DanmakuPosition.SURROUND)
        val nearBands = DanmakuDepthMath.computeDepthBands(0.0f, auto, 0.9f)
        assertEquals(DanmakuDepthMath.computeDepthBands(0.0f, auto.copy(position = DanmakuPosition.ABOVE), 0.9f), nearBands)
        assertTrue(nearBands.farDistM > 0.85f && nearBands.farDistM <= 0.9f + 1e-4f)
        assertEquals(1.1f, DanmakuDepthMath.computeDepthBands(0.0f, auto, 1.5f).farDistM, 1e-5f)
        val placed = auto.copy(surroundManual = true, surroundRadiusM = 2.5f)
        assertEquals(2.5f, DanmakuDepthMath.computeDepthBands(0.0f, placed, 0.9f).farDistM, 1e-6f)
    }

    @Test
    fun partBSurroundDanmakuRadiusVerticalTravelTimeEndFadesAndFixedPlacement() {
        // 1. Band radius rule (R6): R = clamp(screenDist - 0.4, 0.8, 1.8)
        assertEquals(1.6f, DanmakuDepthMath.surroundRadiusM(2.0f), 1e-4f)
        assertEquals(1.8f, DanmakuDepthMath.surroundRadiusM(2.2f), 1e-4f)
        assertEquals(1.8f, DanmakuDepthMath.surroundRadiusM(4.0f), 1e-4f)
        assertEquals(1.8f, DanmakuDepthMath.surroundRadiusM(8.0f), 1e-4f)
        assertEquals(1.1f, DanmakuDepthMath.surroundRadiusM(1.5f), 1e-4f)
        assertEquals(0.8f, DanmakuDepthMath.surroundRadiusM(1.2f), 1e-4f)
        assertEquals(0.8f, DanmakuDepthMath.surroundRadiusM(1.0f), 1e-4f)
        assertEquals(0.8f, DanmakuDepthMath.surroundRadiusM(0.8f), 1e-4f)
        // Item 3: a local screen pulled in to 0.5 m keeps the band at its 0.8 m minimum
        assertEquals(0.8f, DanmakuDepthMath.surroundRadiusM(0.5f), 1e-4f)

        // 2. Vertical placement vs screen bottom (centred, raised, lowered, extreme low clamped -50 deg)
        val centred = DanmakuDepthMath.computeSurroundVerticalBounds(-14.0625f, rows = 3, fontDeg = 1.4f)
        assertEquals(-28.0f, centred[0], 1e-3f)
        assertTrue(centred[1] <= -14.0625f - DanmakuDepthMath.SURROUND_SCREEN_CLEARANCE_DEG + 1e-3f)

        val raised = DanmakuDepthMath.computeSurroundVerticalBounds(+6.0f, rows = 3, fontDeg = 1.4f)
        assertEquals(-28.0f, raised[0], 1e-3f)

        val lowered = DanmakuDepthMath.computeSurroundVerticalBounds(-28.0f, rows = 3, fontDeg = 1.4f)
        // The top stays >= 4 deg below the screen bottom for the band levelled at any head yaw within
        // the 10 deg gaze margin: exactly -32.0 deg 10 deg off its level azimuth (-32.43 at the gaze),
        // the same numbers as native.
        assertEquals(-32.43f, lowered[1], 1e-2f)
        assertEquals(-35.41f, lowered[0], 1e-2f)
        assertEquals(
            -32.0f,
            DanmakuDepthMath.surroundWorldElevAtAzimuth(
                lowered[0], 0.5f * (lowered[1] - lowered[2]), DanmakuDepthMath.SURROUND_AUTO_GAZE_MARGIN_DEG,
            ),
            1e-2f,
        )
        assertTrue(lowered[0] < -28.0f && lowered[0] > -50.0f)

        val extremeLow = DanmakuDepthMath.computeSurroundVerticalBounds(-48.0f, rows = 3, fontDeg = 1.4f)
        assertEquals(-50.0f, extremeLow[0], 1e-3f) // clamped at -50 deg

        // T3: Surround clears under-screen stack (subtitles + bar) by >= 2 deg, dropping rows down to 1 at -50 deg
        val withSubLay = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.SURROUND,
            screenFovDeg = 50.0f,
            screenVFovDeg = DanmakuDepthMath.verticalFovDeg(50.0f, 16.0f / 9.0f),
            screenCenterElevDeg = 0.0f,
            requestedRows = 3,
            fontDeg = 1.4f,
            belowTopOffsetDeg = 5.4f,
        )
        assertEquals(DanmakuPosition.SURROUND, withSubLay.effectivePos)
        assertEquals(3, withSubLay.rows)
        assertTrue("T3: Surround shifts below subtitle+bar stack", withSubLay.topElevDeg < -26.0f)

        val dropTo2 = DanmakuDepthMath.computeSurroundVerticalBoundsWithStack(-30.0f, true, -45.5f, 3, 1.4f)
        assertEquals(2.0f, dropTo2[3], 1e-4f)
        assertEquals(-50.0f, dropTo2[0], 1e-3f)
        assertTrue(dropTo2[1] <= -45.5f - DanmakuDepthMath.SURROUND_STACK_CLEARANCE_DEG + 1e-3f)

        val dropTo1 = DanmakuDepthMath.computeSurroundVerticalBoundsWithStack(-30.0f, true, -46.5f, 3, 1.4f)
        assertEquals(1.0f, dropTo1[3], 1e-4f)
        assertEquals(-50.0f, dropTo1[0], 1e-3f)
        assertTrue(dropTo1[1] <= -46.5f - DanmakuDepthMath.SURROUND_STACK_CLEARANCE_DEG + 1e-3f)

        // 3. Zone layout: 150 deg span, 12 deg end fades, real geometry depth (zero extra pop-out)
        val lay = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.SURROUND,
            screenFovDeg = 50.0f,
            screenVFovDeg = DanmakuDepthMath.verticalFovDeg(50.0f, 16.0f / 9.0f),
            cylinderSupported = true,
            roomOn = false,
            roomMaxWidthDeg = 60.0f,
            area = DanmakuArea.HALF,
            fontDeg = 1.4f,
            requestedOverhangDeg = 0.0f,
            requestedGapDeg = 0.0f,
            requestedRows = 3,
        )
        assertEquals(DanmakuPosition.SURROUND, lay.effectivePos)
        assertEquals(150.0f, lay.widthDeg, 1e-3f)
        assertEquals(12.0f, lay.featherDeg, 1e-3f)
        assertEquals(12.0f / 150.0f, lay.featherDeg / lay.widthDeg, 1e-5f)
        assertEquals(3, lay.rows)

        val depthBands = DanmakuDepthMath.computeDepthBandsPct(
            contentPhiDeg = 0.60f,
            floatAuto = true,
            floatPct = 35.0f,
            spreadPct = 10.0f,
            screenDistM = 2.0f,
            position = DanmakuPosition.SURROUND,
        )
        assertEquals(1.6f, depthBands.midDistM, 1e-4f)
        assertEquals(0.0f, depthBands.farPhiDeg, 1e-5f)
        assertEquals(0.0f, depthBands.midPhiDeg, 1e-5f)
        assertEquals(0.0f, depthBands.nearPhiDeg, 1e-5f)

        // 4. R5: Surround angular speed (deg/s) equals ABOVE strip angular speed across SLOW / NORMAL / FAST
        //    (so text moves across view at the same deg/s and stays longer on the 150 deg arc).
        //    R7: Surround pre-compensates horizontal scale by 1 / cos(centerElev) (~1.133x at -28 deg).
        for (speed in DanmakuSpeed.values()) {
            val clock = VirtualClock(0L)
            val aboveEngine = DanmakuEngine(clock)
            aboveEngine.updateScreenContext(50.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
            aboveEngine.updateSettings(
                DanmakuSettings(
                    position = DanmakuPosition.ABOVE,
                    overhangDeg = DanmakuSettings.DEFAULT_STRIP_OVERHANG_DEG,
                    rows = 3,
                    speed = speed,
                    sizeTier = TextSizeTier.MEDIUM,
                ),
            )
            val aboveMetrics = aboveEngine.computeLayoutMetrics()
            val aboveBandSpeed = aboveEngine.bandSpeedDegPerSec(aboveMetrics, DanmakuLayerBand.MID, layered = false)
            val aboveTravelSec = aboveMetrics.zoneWidthDeg / aboveBandSpeed

            val surroundEngine = DanmakuEngine(clock)
            surroundEngine.updateScreenContext(50.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
            surroundEngine.updateSettings(
                DanmakuSettings(
                    position = DanmakuPosition.SURROUND,
                    rows = 3,
                    speed = speed,
                    sizeTier = TextSizeTier.MEDIUM,
                ),
            )
            val surroundMetrics = surroundEngine.computeLayoutMetrics()
            val surroundBandSpeed = surroundEngine.bandSpeedDegPerSec(surroundMetrics, DanmakuLayerBand.MID, layered = false)
            val surroundTravelSec = surroundMetrics.zoneWidthDeg / surroundBandSpeed

            assertEquals("Surround angular speed for $speed must equal ABOVE strip deg/s", aboveBandSpeed, surroundBandSpeed, 1e-4f)
            assertEquals("Surround speedDegPerSec must equal ABOVE speedDegPerSec", aboveMetrics.speedDegPerSec, surroundMetrics.speedDegPerSec, 1e-4f)
            assertTrue("150 deg surround arc must stay longer than narrower ABOVE strip", surroundTravelSec > aboveTravelSec * 1.5f)
            assertEquals("Angular text size must equal ABOVE strip", aboveMetrics.fontDeg, surroundMetrics.fontDeg, 1e-4f)
            assertEquals("Great-circle surround gap matches ABOVE strip without 1/cos(e) scaling", aboveMetrics.gapDeg, surroundMetrics.gapDeg, 1e-4f)
            assertEquals(3, surroundMetrics.scrollTrackCount)
            assertEquals(1, surroundMetrics.bottomTrackCount)
        }

        // 5. Fixed danmaku placement: TOP centred on screen azimuth in top row (0),
        //    BOTTOM centred on screen azimuth in bottom row (rows - 1 = 2), SCROLL travels right->left
        val clock = VirtualClock(0L)
        val engine = DanmakuEngine(clock)
        engine.updateScreenContext(50.0f, 16.0f / 9.0f, 3.0f, stereoActive = true, StereoSourceFormat.AUTO, 0.0f)
        engine.updateSettings(
            DanmakuSettings(
                position = DanmakuPosition.SURROUND,
                rows = 3,
                opacityPct = 70,
                speed = DanmakuSpeed.NORMAL,
                density = DanmakuDensity.MEDIUM,
            ),
        )
        engine.ingestWindowItems(
            listOf(
                DanmakuRawItem(1L, 100L, "环绕顶部固定", mode = DanmakuMode.TOP),
                DanmakuRawItem(2L, 100L, "环绕底部固定", mode = DanmakuMode.BOTTOM),
                DanmakuRawItem(3L, 100L, "环绕右进左出滚动", mode = DanmakuMode.SCROLL),
            ),
            windowIndex = 0,
        )
        engine.step(0L)
        clock.advance(100L)
        engine.step(100L)

        val topItem = engine.activeItems.firstOrNull { it.mode == DanmakuMode.TOP }
        val botItem = engine.activeItems.firstOrNull { it.mode == DanmakuMode.BOTTOM }
        val scrollItem = engine.activeItems.firstOrNull { it.mode == DanmakuMode.SCROLL }
        assertNotNull(topItem)
        assertNotNull(botItem)
        assertNotNull(scrollItem)

        // TOP in top row (track 0), centred on screen azimuth (u = 0.5)
        assertEquals(0, topItem!!.trackIndex)
        assertEquals(0.5f, topItem.xStartNorm + topItem.wNorm * 0.5f, 1e-4f)
        assertEquals(0.0f, topItem.velNormPerSec, 1e-6f)
        assertEquals(0.0f, topItem.fixedPhiDeg, 1e-6f)

        // BOTTOM in bottom row (bottom track 0 -> visually at bottom row, below TOP), centred on u = 0.5
        assertEquals(0, botItem!!.trackIndex)
        assertEquals(0.5f, botItem.xStartNorm + botItem.wNorm * 0.5f, 1e-4f)
        assertEquals(0.0f, botItem.velNormPerSec, 1e-6f)
        assertTrue("BOTTOM fixed row must sit below TOP fixed row in the band", botItem.yNormInArea > topItem.yNormInArea)

        // SCROLL enters just beyond the right end (1.0 plus half its width times 1/k - 1, so its band-angle
        // left edge starts outside the window at every head yaw) and travels right->left (vel < 0)
        // with zero pop-out
        val sm = engine.computeLayoutMetrics()
        assertTrue(sm.laneCompression > 0.8f && sm.laneCompression < 1.0f)
        assertEquals(
            1.0f + 0.5f * scrollItem!!.wNorm * (1.0f / sm.laneCompression - 1.0f),
            scrollItem.xStartNorm,
            1e-5f,
        )
        assertTrue(scrollItem.xStartNorm > 1.0f && scrollItem.xStartNorm < 1.02f)
        assertTrue(scrollItem.velNormPerSec < 0.0f)
        assertEquals(0.0f, scrollItem.fixedPhiDeg, 1e-6f)

        // Great-circle surround band keeps constant radius r along the midline at any elevation,
        // so glyphs keep exact 1:1 visual aspect ratio directly (wNorm == widthDeg / 150) with no 1/cos(e) scale.
        assertEquals(scrollItem.widthDeg, scrollItem.wNorm * 150.0f, 1e-3f)
        assertEquals(topItem.widthDeg, topItem.wNorm * 150.0f, 1e-3f)
        assertEquals(botItem.widthDeg, botItem.wNorm * 150.0f, 1e-3f)

        // Lowered screen pushes great-circle surround band down below -28 deg; glyph aspect & speed stay invariant
        val lowClock = VirtualClock(0L)
        val lowEngine = DanmakuEngine(lowClock)
        lowEngine.updateScreenContext(
            fovDeg = 50.0f, aspect = 16.0f / 9.0f, distM = 3.0f,
            stereoActive = false, sourceFormat = StereoSourceFormat.AUTO, contentPhiDeg = 0.0f,
            screenCenterElevDeg = -18.0f, // screen bottom at -32.06 -> band pushed below -36 deg
        )
        lowEngine.updateSettings(DanmakuSettings(position = DanmakuPosition.SURROUND, rows = 3))
        val lowMetrics = lowEngine.computeLayoutMetrics()
        val lowCenter = (lowMetrics.zoneLayout!!.topElevDeg + lowMetrics.zoneLayout!!.botElevDeg) * 0.5f
        assertTrue("Lowered screen must lower surround band center below -28 deg", lowCenter < -34.0f)
        assertEquals(engine.computeLayoutMetrics().gapDeg, lowMetrics.gapDeg, 1e-4f)
        assertEquals(engine.computeLayoutMetrics().speedDegPerSec, lowMetrics.speedDegPerSec, 1e-4f)
    }

    @Test
    fun reviewRound2R9AboveAndBelowDanmakuStripsKeepPhysicalSizeOnDistancePush() {
        // Verify BOTH ABOVE and BELOW strips keep invariant normalized item height/row position and
        // constant physical font/strip size across 3 m -> 6 m -> 10 m -> 12 m distance pushes.
        val wPhys = com.limelight.binding.video.ScreenReadout.flatWidthMeters(50.0f, 3.0f)
        for (pos in listOf(DanmakuPosition.ABOVE, DanmakuPosition.BELOW)) {
            var refHNorm = -1.0f
            var refYNorm = -1.0f
            var refPhysFont = -1.0f
            var refPhysStripH = -1.0f
            for (d in floatArrayOf(3.0f, 6.0f, 10.0f, 12.0f)) {
                val clock = VirtualClock(0L)
                val eng = DanmakuEngine(clock)
                val sFov = com.limelight.binding.video.ScreenReadout.fovDegFromFlatWidth(wPhys, d)
                eng.updateScreenContext(sFov, 16.0f / 9.0f, d, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
                eng.updateSettings(
                    DanmakuSettings(
                        position = pos,
                        overhangDeg = 10.0f,
                        gapDeg = 1.5f,
                        rows = 3,
                        sizeTier = TextSizeTier.MEDIUM,
                    ),
                )
                val m = eng.computeLayoutMetrics()
                assertEquals(pos, m.effectivePos)
                assertEquals(3, m.scrollTrackCount)
                val physFont = d * Math.toRadians(m.fontDeg.toDouble()).toFloat()
                val physStripH = d * Math.toRadians(m.zoneHeightDeg.toDouble()).toFloat()

                eng.ingestWindowItems(listOf(DanmakuRawItem(1L, 100L, "物理大小测试弹幕", mode = DanmakuMode.SCROLL)), 0)
                eng.step(0L)
                clock.advance(100L)
                eng.step(100L)
                val item = eng.activeItems.firstOrNull { !it.isPreview }
                assertNotNull("Expected spawned item for $pos at ${d}m", item)

                if (refHNorm < 0.0f) {
                    refHNorm = item!!.hNormInArea
                    refYNorm = item.yNormInArea
                    refPhysFont = physFont
                    refPhysStripH = physStripH
                } else {
                    assertEquals("hNormInArea must stay invariant for $pos at ${d}m", refHNorm, item!!.hNormInArea, 1e-4f)
                    assertEquals("yNormInArea must stay invariant for $pos at ${d}m", refYNorm, item.yNormInArea, 1e-4f)
                    assertEquals("Physical font height must stay constant for $pos at ${d}m", refPhysFont, physFont, 1e-4f)
                    assertEquals("Physical strip height must stay constant for $pos at ${d}m", refPhysStripH, physStripH, 1e-4f)
                }
            }
        }
    }

    @Test
    fun manualSurroundSphereRadiusKeepsAngularGlyphSizeConstantAcross08To60Meters() {
        // On the viewer-centred surround sphere, changing radius r in [0.8..6.0] m changes ONLY
        // real stereo depth (vergence) while glyph angular size, track height, widthDeg (150°),
        // texW/texH, and angular scroll speed stay bit-for-bit constant.
        var refFontDeg = -1.0f
        var refZoneH = -1.0f
        var refItemWNorm = -1.0f
        var refItemHNorm = -1.0f
        for (r in floatArrayOf(0.8f, 1.8f, 3.5f, 6.0f)) {
            val clock = VirtualClock(0L)
            val eng = DanmakuEngine(clock)
            eng.updateScreenContext(
                fovDeg = 50.0f, aspect = 16.0f / 9.0f, distM = 3.0f,
                stereoActive = true, sourceFormat = StereoSourceFormat.AUTO, contentPhiDeg = 0.0f,
            )
            val s = DanmakuSettings(
                position = DanmakuPosition.SURROUND,
                rows = 3,
                sizeTier = TextSizeTier.MEDIUM,
                surroundManual = true,
                surroundAzOffsetDeg = 45.0f,
                surroundElevDeg = 35.0f, // above eye level!
                surroundRadiusM = r,
            )
            eng.updateSettings(s)
            val m = eng.computeLayoutMetrics()
            assertEquals(DanmakuPosition.SURROUND, m.effectivePos)
            assertEquals(150.0f, m.zoneWidthDeg, 1e-4f)
            val z = m.zoneLayout!!
            assertEquals(35.0f, 0.5f * (z.topElevDeg + z.botElevDeg), 1e-3f)
            assertEquals(r, z.surroundRadiusM, 1e-4f)

            val bands = DanmakuDepthMath.computeDepthBands(0.0f, s, 3.0f)
            assertEquals(r, bands.midDistM, 1e-4f)
            assertEquals(0.0f, bands.midPhiDeg, 1e-4f)

            eng.ingestWindowItems(listOf(DanmakuRawItem(1L, 100L, "球面环绕弹幕测试", mode = DanmakuMode.SCROLL)), 0)
            eng.step(0L)
            clock.advance(100L)
            eng.step(100L)
            val item = eng.activeItems.firstOrNull { !it.isPreview }
            assertNotNull(item)
            assertEquals(item!!.widthDeg / 150.0f, item.wNorm, 1e-5f)
            if (refFontDeg < 0.0f) {
                refFontDeg = m.fontDeg
                refZoneH = m.zoneHeightDeg
                refItemWNorm = item.wNorm
                refItemHNorm = item.hNormInArea
            } else {
                assertEquals(refFontDeg, m.fontDeg, 1e-5f)
                assertEquals(refZoneH, m.zoneHeightDeg, 1e-5f)
                assertEquals(refItemWNorm, item.wNorm, 1e-5f)
                assertEquals(refItemHNorm, item.hNormInArea, 1e-5f)
            }
        }
    }

    @Test
    fun surroundGreatCircleBandKeepsAspectAndSpeedInvariantAcrossElevationsAndClearsWideScreens() {
        // 1. On the great-circle band, wNorm, gapDeg, fontDeg, and angular scroll speed do NOT vary with elevation (-70..+70 deg).
        var refWNorm = -1.0f
        var refVelNorm = -1.0f
        var refGapDeg = -1.0f
        for (elev in floatArrayOf(-70.0f, -28.0f, 0.0f, 40.0f, 70.0f)) {
            val clock = VirtualClock(0L)
            val eng = DanmakuEngine(clock)
            eng.updateScreenContext(
                fovDeg = 50.0f, aspect = 16.0f / 9.0f, distM = 3.0f,
                stereoActive = false, sourceFormat = StereoSourceFormat.AUTO, contentPhiDeg = 0.0f,
            )
            eng.updateSettings(
                DanmakuSettings(
                    position = DanmakuPosition.SURROUND,
                    rows = 3,
                    sizeTier = TextSizeTier.MEDIUM,
                    surroundManual = true,
                    surroundAzOffsetDeg = 0.0f,
                    surroundElevDeg = elev,
                    surroundRadiusM = 1.8f,
                ),
            )
            val m = eng.computeLayoutMetrics()
            eng.ingestWindowItems(listOf(DanmakuRawItem(1L, 100L, "大圆环绕字形不变形", mode = DanmakuMode.SCROLL)), 0)
            eng.step(0L)
            clock.advance(100L)
            eng.step(100L)
            val item = eng.activeItems.firstOrNull { !it.isPreview }
            assertNotNull(item)
            assertEquals("1:1 aspect ratio at elev=$elev", item!!.widthDeg / 150.0f, item.wNorm, 1e-5f)
            if (refWNorm < 0.0f) {
                refWNorm = item.wNorm
                refVelNorm = item.velNormPerSec
                refGapDeg = m.gapDeg
            } else {
                assertEquals("wNorm must not depend on elev=$elev", refWNorm, item.wNorm, 1e-5f)
                assertEquals("velNormPerSec must not depend on elev=$elev", refVelNorm, item.velNormPerSec, 1e-5f)
                assertEquals("gapDeg must not depend on elev=$elev", refGapDeg, m.gapDeg, 1e-5f)
            }
        }

        // 2. Full-width great-circle automatic placement clears wide screen bottom by >= 4 deg across [-S/2, +S/2]
        for (fov in floatArrayOf(50.0f, 70.0f, 90.0f)) {
            val vFov = DanmakuDepthMath.verticalFovDeg(fov, 16.0f / 9.0f)
            val lay = DanmakuDepthMath.resolveZoneLayout(
                requestedPos = DanmakuPosition.SURROUND,
                screenFovDeg = fov,
                screenVFovDeg = vFov,
                screenCenterElevDeg = 0.0f,
                screenPitchDeg = 0.0f,
                requestedRows = 3,
                fontDeg = 1.4f,
            )
            val center = 0.5f * (lay.topElevDeg + lay.botElevDeg)
            val halfH = 0.5f * (lay.topElevDeg - lay.botElevDeg)
            val tanHalfV = kotlin.math.tan(Math.toRadians(vFov * 0.5)).toFloat()
            val halfS = fov * 0.5f
            for (step in 0..8) {
                val az = -halfS + fov * (step / 8.0f)
                val bandTopAtAz = DanmakuDepthMath.surroundWorldElevAtAzimuth(center, halfH, az)
                val x = kotlin.math.tan(Math.toRadians(az.toDouble())).toFloat()
                val scrBotAtAz = Math.toDegrees(kotlin.math.atan2(-tanHalfV.toDouble(), kotlin.math.sqrt((x * x + 1.0f).toDouble()))).toFloat()
                assertTrue(
                    "Great-circle band top ($bandTopAtAz) must clear wide ${fov}deg screen bottom ($scrBotAtAz) by 4 deg at az=$az",
                    bandTopAtAz <= scrBotAtAz - DanmakuDepthMath.SURROUND_SCREEN_CLEARANCE_DEG + 0.1f,
                )
            }
        }
    }

    @Test
    fun must1ProbeConfigsMatchNativeRowsTexHAndKeepGlyphAspect1To1() {
        // Exact reviewer probe configs (requestedRows = 5, fontDeg = 1.4, 16:9) + flat 16:9 with/without subtitles.
        // Verifies BOTH offline Kotlin resolution (curved + pitched + stack profiles) AND native JNI layout hand-off
        // produce the exact same (rows, texH) as native xr_overlay.c, with 1:1 rendered glyph cell aspect.
        data class Probe(
            val label: String,
            val fovDeg: Float,
            val distM: Float,
            val curved: Boolean,
            val curve: Float,
            val elevDeg: Float,
            val pitchDeg: Float,
            val subReserveDeg: Float,
            val expRows: Int,
            val expTexH: Int,
        )
        // The curved ones at the vertical angle native's frame hands the danmaku (the picture as
        // drawn, pictureVFovDeg): 90 deg at 3 m is 50.1 deg tall, not the flat formula's 58.7, so
        // 4 rows fit under it, not 1 (test_overlay.c's probes, the same)
        val probes = listOf(
            Probe("90deg curved 3m sub", 90.0f, 3.0f, true, 0.6f, 0.0f, 0.0f, 5.2f, 4, 200),
            Probe("70deg curved 4.5m pitch10 sub", 70.0f, 4.5f, true, 0.6f, -10.0f, 10.0f, 4.5f, 4, 200),
            Probe("110deg curved 2m no-sub", 110.0f, 2.0f, true, 0.6f, 0.0f, 0.0f, 0.0f, 3, 164),
            Probe("110deg curved 1.5m sub", 110.0f, 1.5f, true, 0.6f, 0.0f, 0.0f, 6.2f, 1, 88),
            Probe("flat 16:9 50deg 3m no-sub", 50.0f, 3.0f, false, 0.0f, 0.0f, 0.0f, 0.0f, 5, 240),
            Probe("flat 16:9 50deg 3m sub", 50.0f, 3.0f, false, 0.0f, 0.0f, 0.0f, 5.2f, 5, 240),
        )
        for (p in probes) {
            val radiusM = if (p.curved) DanmakuDepthMath.screenCurvatureRadius(p.distM, p.curve) else 0.0f
            val vFov = DanmakuDepthMath.pictureVFovDeg(p.fovDeg, 16.0f / 9.0f, p.curved, radiusM, p.distM)
            val lay = DanmakuDepthMath.resolveZoneLayout(
                requestedPos = DanmakuPosition.SURROUND,
                screenFovDeg = p.fovDeg,
                screenVFovDeg = vFov,
                screenCenterElevDeg = p.elevDeg,
                cylinderSupported = true,
                fontDeg = 1.4f,
                requestedRows = 5,
                screenPitchDeg = p.pitchDeg,
                screenDistM = p.distM,
                belowTopOffsetDeg = p.subReserveDeg,
                screenCurved = p.curved,
                screenRadiusM = radiusM,
            )
            assertEquals("${p.label}: rows must match native", p.expRows, lay.rows)
            assertEquals("${p.label}: texH must match native", p.expTexH, lay.texH)

            // Drive full DanmakuEngine on the same config and verify rendered glyph cell keeps exact 1:1 aspect
            val clock = VirtualClock(0L)
            val eng = DanmakuEngine(clock)
            eng.updateScreenContext(
                fovDeg = p.fovDeg,
                aspect = 16.0f / 9.0f,
                distM = p.distM,
                stereoActive = false,
                sourceFormat = StereoSourceFormat.AUTO,
                contentPhiDeg = 0.0f,
                cylinderSupported = true,
                screenCenterElevDeg = p.elevDeg,
                screenCurved = p.curved,
                screenRadiusM = radiusM,
                screenPitchDeg = p.pitchDeg,
                belowTopOffsetDeg = p.subReserveDeg,
            )
            eng.updateSettings(DanmakuSettings(position = DanmakuPosition.SURROUND, rows = 5, sizeTier = TextSizeTier.MEDIUM))
            val m = eng.computeLayoutMetrics()
            assertEquals("${p.label}: engine scrollTrackCount", p.expRows, m.scrollTrackCount)
            assertEquals("${p.label}: engine texH", p.expTexH, m.texH)

            eng.ingestWindowItems(listOf(DanmakuRawItem(1L, 100L, "测试弹幕一比一", mode = DanmakuMode.SCROLL)), 0)
            eng.step(0L)
            clock.advance(100L)
            eng.step(100L)
            val item = eng.activeItems.firstOrNull { !it.isPreview }
            assertNotNull("${p.label}: expected spawned item", item)
            val paddedH = lay.heightDeg + DanmakuDepthMath.ZONE_TEX_MARGIN_DEG
            val renderedW = item!!.wNorm * lay.widthDeg
            val renderedH = item.hNormInArea * paddedH
            assertEquals("${p.label}: horizontal angular width 1:1", item.widthDeg, renderedW, 1e-4f)
            assertEquals("${p.label}: vertical angular row height 1:1", m.pitchDeg, renderedH, 1e-4f)
            // Pixel aspect inside the texture matches 1:1 within 4-px texH alignment
            val pxPerDegX = lay.texW.toFloat() / lay.widthDeg
            val pxPerDegY = lay.texH.toFloat() / paddedH
            assertEquals("${p.label}: texture px/deg X == Y", pxPerDegX, pxPerDegY, 4.0f / paddedH + 0.05f)
        }
    }

    @Test
    fun must1NativeResolvedLayoutHandOffAndZeroSquashTransitionsAcrossZones() {
        val clock = VirtualClock(0L)
        val eng = DanmakuEngine(clock, deferSlotRelease = true)
        eng.updateScreenContext(90.0f, 16.0f / 9.0f, 3.0f, stereoActive = false, StereoSourceFormat.AUTO, 0.0f)
        val s5 = DanmakuSettings(position = DanmakuPosition.SURROUND, rows = 5, sizeTier = TextSizeTier.MEDIUM)
        eng.updateSettings(s5)

        // Start with 5 active scrolling comments filling all 5 lanes (0..4) + 1 BOTTOM fixed comment
        eng.ingestWindowItems(
            listOf(
                DanmakuRawItem(1L, 100L, "lane-0", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(2L, 100L, "lane-1", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(3L, 100L, "lane-2", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(4L, 100L, "lane-3", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(5L, 100L, "lane-4", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(6L, 100L, "bot-0", mode = DanmakuMode.BOTTOM, windowIndex = 0),
            ),
            windowIndex = 0,
        )
        eng.step(0L)
        clock.advance(100L)
        val initialStep = eng.step(100L)
        initialStep.newlySpawned.forEach { it.rasterized = true }
        assertEquals(5, eng.activeItems.count { it.mode == DanmakuMode.SCROLL })
        assertEquals(1, eng.activeItems.count { it.mode == DanmakuMode.BOTTOM })

        // Verify packInstances packs trackIndex into bits 16..23 of slot 16 cleanly
        val packed = FloatArray(16 * XrShared.DANMAKU_INSTANCE_FLOATS)
        val nPacked = eng.packInstances(packed)
        assertEquals(6, nPacked)
        for (idx in 0 until nPacked) {
            val rawPacked = packed[idx * XrShared.DANMAKU_INSTANCE_FLOATS + 16].toInt()
            val unpackedTrack = (rawPacked ushr 16) and 0xFF
            assertEquals(eng.activeItems[idx].trackIndex, unpackedTrack)
        }

        // Simulate native publishing a 1-row / 88px layout (e.g. subtitles appeared on 90 deg curved 3 m
        // screen, reaching SUB_LOW_RESERVE_DEG under the picture as drawn)
        val vFov90 = DanmakuDepthMath.verticalFovDeg(90.0f, 16.0f / 9.0f)
        val r90c = DanmakuDepthMath.screenCurvatureRadius(3.0f, 0.6f)
        val nativeLay1 = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.SURROUND,
            screenFovDeg = 90.0f,
            screenVFovDeg = DanmakuDepthMath.pictureVFovDeg(90.0f, 16.0f / 9.0f, true, r90c, 3.0f),
            requestedRows = 5,
            fontDeg = 1.4f,
            screenDistM = 3.0f,
            belowTopOffsetDeg = SUB_LOW_RESERVE_DEG,
            screenCurved = true,
            screenRadiusM = DanmakuDepthMath.screenCurvatureRadius(3.0f, 0.6f),
        )
        assertEquals(1, nativeLay1.rows)
        assertEquals(88, nativeLay1.texH)

        // Round-trip through NativeDanmakuResolvedLayout.fromNativeArray (exact 30-float JNI contract!)
        val jniBuf = FloatArray(NativeDanmakuResolvedLayout.NATIVE_FLOAT_COUNT)
        jniBuf[0] = nativeLay1.effectivePos.nativeCode.toFloat()
        jniBuf[1] = nativeLay1.rows.toFloat()
        jniBuf[2] = nativeLay1.trackCount.toFloat()
        jniBuf[3] = nativeLay1.widthDeg
        jniBuf[4] = nativeLay1.overhangDeg
        jniBuf[5] = nativeLay1.minWidthDeg
        jniBuf[6] = nativeLay1.maxWidthDeg
        jniBuf[7] = nativeLay1.topElevDeg
        jniBuf[8] = nativeLay1.botElevDeg
        jniBuf[9] = nativeLay1.heightDeg
        jniBuf[10] = nativeLay1.gapDeg
        jniBuf[11] = nativeLay1.featherDeg
        jniBuf[12] = if (nativeLay1.isViewerCylinder) 1.0f else 0.0f
        jniBuf[13] = nativeLay1.clampMask.toFloat()
        jniBuf[14] = nativeLay1.picOverlapTopFrac
        jniBuf[15] = nativeLay1.picOverlapBotFrac
        jniBuf[16] = nativeLay1.texW.toFloat()
        jniBuf[17] = nativeLay1.texH.toFloat()
        jniBuf[18] = nativeLay1.texMarginV
        jniBuf[19] = if (nativeLay1.surroundManual) 1.0f else 0.0f
        jniBuf[20] = nativeLay1.surroundAzOffsetDeg
        jniBuf[21] = nativeLay1.surroundRadiusM
        jniBuf[22] = 0.0f // liveDrag
        jniBuf[23] = DanmakuPosition.SURROUND.nativeCode.toFloat()
        jniBuf[24] = s5.area.ordinal.toFloat()
        jniBuf[25] = s5.rows.toFloat()
        jniBuf[26] = s5.fontAngularDeg()
        jniBuf[27] = s5.overhangDeg
        jniBuf[28] = s5.gapDeg
        jniBuf[29] = 0.0f // reqSurroundManual

        val decoded = NativeDanmakuResolvedLayout.fromNativeArray(jniBuf)
        assertNotNull(decoded)
        assertTrue(decoded!!.matches(s5))

        // Hand off to engine while 5 comments are live -> disappeared lanes 1..4 AND fixed BOTTOM
        // are dropped cleanly at 1 SURROUND row (scrolling row 0 never runs over a fixed comment),
        // and surviving lane 0 re-projects to 1-row paddedH with exact 1:1 glyph height!
        assertTrue(eng.applyNativeResolvedLayout(decoded))
        val mAfter1 = eng.computeLayoutMetrics()
        assertEquals(1, mAfter1.scrollTrackCount)
        assertEquals(0, mAfter1.bottomTrackCount)
        assertEquals(88, mAfter1.texH)
        val survivingScroll = eng.activeItems.filter { it.mode == DanmakuMode.SCROLL }
        assertEquals(listOf(0), survivingScroll.map { it.trackIndex })
        assertEquals("lane-0", survivingScroll[0].displayText)
        val paddedH1 = nativeLay1.heightDeg + DanmakuDepthMath.ZONE_TEX_MARGIN_DEG
        assertEquals(mAfter1.pitchDeg, survivingScroll[0].hNormInArea * paddedH1, 1e-4f)
        assertEquals((1.0f + 0.25f) / paddedH1, survivingScroll[0].yNormInArea, 1e-5f)
        assertTrue("Fixed BOTTOM comment must be dropped at 1 SURROUND row", eng.activeItems.none { it.mode == DanmakuMode.BOTTOM })
        eng.commitPublishedSnapshot()

        // Stale request-tag guard: if user switches to ABOVE (3 rows) before native ticks,
        // engine does NOT stay stuck on stale SURROUND native layout!
        val sAbove = DanmakuSettings(position = DanmakuPosition.ABOVE, rows = 3, overhangDeg = 10.0f, gapDeg = 1.0f)
        assertFalse(decoded.matches(sAbove))
        eng.updateSettings(sAbove)
        val mAbove = eng.computeLayoutMetrics()
        assertEquals(DanmakuPosition.ABOVE, mAbove.effectivePos)
        assertEquals(3, mAbove.scrollTrackCount)

        // Native layout hand-off ALSO works for non-SURROUND zones (e.g. ABOVE strip clamped 3 -> 1 row near +55 deg)!
        eng.ingestWindowItems(
            listOf(
                DanmakuRawItem(10L, 200L, "above-0", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(11L, 200L, "above-1", mode = DanmakuMode.SCROLL, windowIndex = 0),
                DanmakuRawItem(12L, 200L, "above-2", mode = DanmakuMode.SCROLL, windowIndex = 0),
            ),
            windowIndex = 0,
        )
        clock.advance(100L)
        eng.step(200L).newlySpawned.forEach { it.rasterized = true }
        assertEquals(3, eng.activeItems.size)

        val clampedAbove = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.ABOVE,
            screenFovDeg = 90.0f,
            screenVFovDeg = vFov90,
            screenCenterElevDeg = 22.0f,
            screenPitchDeg = -22.0f,
            requestedOverhangDeg = 10.0f,
            requestedGapDeg = 1.0f,
            requestedRows = 3,
            fontDeg = 1.4f,
        )
        assertTrue("High screen should clamp ABOVE strip below 3 rows", clampedAbove.rows < 3)
        val aboveNative = NativeDanmakuResolvedLayout(
            layout = clampedAbove,
            liveDrag = false,
            reqPos = DanmakuPosition.ABOVE,
            reqArea = sAbove.area,
            reqRows = sAbove.rows,
            reqFontDeg = sAbove.fontAngularDeg(),
            reqOverhangDeg = sAbove.overhangDeg,
            reqGapDeg = sAbove.gapDeg,
            reqSurroundManual = false,
        )
        assertTrue(eng.applyNativeResolvedLayout(aboveNative))
        assertEquals(clampedAbove.rows, eng.computeLayoutMetrics().scrollTrackCount)
        assertEquals(clampedAbove.texH, eng.computeLayoutMetrics().texH)
        assertTrue(eng.activeItems.all { it.trackIndex < clampedAbove.rows })
        val paddedAbove = clampedAbove.heightDeg + DanmakuDepthMath.ZONE_TEX_MARGIN_DEG
        for (it in eng.activeItems) {
            assertEquals(eng.computeLayoutMetrics().pitchDeg, it.hNormInArea * paddedAbove, 1e-4f)
        }

        // PaletteController also honors nativeDanmakuLayout (displaying exact native row count in UI)
        val palette = com.limelight.local.PaletteController(
            initialGlobal = com.limelight.local.GlobalPaletteSettings(
                danmakuPosition = DanmakuPosition.SURROUND,
                dmAboveRows = 5,
                screenFovDeg = 90.0f,
                screenDistM = 3.0f,
                screenCurvaturePct = 60,
            ),
        )
        palette.nativeDanmakuLayout = decoded
        val palLay = palette.computeCurrentZoneLayout()
        assertEquals(1, palLay.rows)
        assertEquals(88, palLay.texH)
    }

    @Test
    fun round2ProductionContextSyncFallbackRowCapAndSingleRowSurroundRule() {
        // 1. Production entry point (DanmakuContextSync.syncFromPalette — called by LocalPlayerXR):
        //    real screen curvature, elevation, pitch, and belowSubtitleReserveDeg flow into BOTH
        //    PaletteController AND DanmakuEngine without injecting values directly into the engine!
        run {
            val clock = VirtualClock(0L)
            val eng = DanmakuEngine(clock)
            val palette90 = com.limelight.local.PaletteController(
                initialGlobal = com.limelight.local.GlobalPaletteSettings(
                    danmakuPosition = DanmakuPosition.SURROUND,
                    dmAboveRows = 5,
                    danmakuSize = TextSizeTier.MEDIUM,
                    screenFovDeg = 90.0f,
                    screenDistM = 3.0f,
                    screenCurvaturePct = 60,
                ),
                cylinderSupported = true,
            )
            // Offline/fallback sync (nativeLayout = null) through the production call path:
            DanmakuContextSync.syncFromPalette(
                palette = palette90,
                sink = eng,
                videoWidth = 1920,
                videoHeight = 1080,
                contentPhiDeg = 0.0f,
                screenCenterElevDeg = 0.0f,
                screenPitchDeg = 0.0f,
                belowSubtitleReserveDeg = 5.2f,
                nativeLayout = null,
            )
            val pLay90 = palette90.computeCurrentZoneLayout()
            val eLay90 = eng.computeZoneLayout()
            // Native's values for these (must1ProbeConfigs, test_overlay.c's probes)
            assertEquals("Production sync: 90 deg curved 3 m sub palette rows", 4, pLay90.rows)
            assertEquals("Production sync: 90 deg curved 3 m sub palette texH", 200, pLay90.texH)
            assertEquals("Production sync: 90 deg curved 3 m sub engine rows", 4, eLay90.rows)
            assertEquals("Production sync: 90 deg curved 3 m sub engine texH", 200, eLay90.texH)

            // Pitched 70 deg curved 4.5 m with pitch 10 deg and subtitles through production sync:
            val palette70 = com.limelight.local.PaletteController(
                initialGlobal = com.limelight.local.GlobalPaletteSettings(
                    danmakuPosition = DanmakuPosition.SURROUND,
                    dmAboveRows = 5,
                    danmakuSize = TextSizeTier.MEDIUM,
                    screenFovDeg = 70.0f,
                    screenDistM = 4.5f,
                    screenCurvaturePct = 60,
                ),
                cylinderSupported = true,
            )
            DanmakuContextSync.syncFromPalette(
                palette = palette70,
                sink = eng,
                videoWidth = 1920,
                videoHeight = 1080,
                contentPhiDeg = 0.0f,
                screenCenterElevDeg = -10.0f,
                screenPitchDeg = 10.0f,
                belowSubtitleReserveDeg = 4.5f,
                nativeLayout = null,
            )
            val pLay70 = palette70.computeCurrentZoneLayout()
            val eLay70 = eng.computeZoneLayout()
            assertEquals("Production sync: 70 deg curved 4.5 m pitch 10 sub palette rows", 4, pLay70.rows)
            assertEquals("Production sync: 70 deg curved 4.5 m pitch 10 sub palette texH", 200, pLay70.texH)
            assertEquals("Production sync: 70 deg curved 4.5 m pitch 10 sub engine rows", 4, eLay70.rows)
            assertEquals("Production sync: 70 deg curved 4.5 m pitch 10 sub engine texH", 200, eLay70.texH)
        }

        // 2. Drag-release transition window: 5-row SURROUND, 90 deg curved 3 m with subtitles.
        //    Even when fallback alone would compute 5 rows (e.g. rolled screen or pre-reserve frame),
        //    after drag release while native still echoes reqSurroundManual=true (request mismatch),
        //    engine caps fallback at the last adopted native row count (1 row) -> ZERO comments
        //    assigned to lanes 1..4 that native would drop, and ZERO comments lost on re-adoption!
        run {
            val clock = VirtualClock(0L)
            val eng = DanmakuEngine(clock, deferSlotRelease = true)
            val palette = com.limelight.local.PaletteController(
                initialGlobal = com.limelight.local.GlobalPaletteSettings(
                    danmakuPosition = DanmakuPosition.SURROUND,
                    dmAboveRows = 5,
                    danmakuSize = TextSizeTier.MEDIUM,
                    screenFovDeg = 90.0f,
                    screenDistM = 3.0f,
                    screenCurvaturePct = 60,
                    dmSurroundManual = false,
                ),
                cylinderSupported = true,
            )
            // Deliberately omit subtitle reserve in fallback (simulating a rolled-screen reduction
            // that only native's real 3D edge profile knows about: fallback alone wants 5 rows!).
            DanmakuContextSync.syncFromPalette(
                palette = palette,
                sink = eng,
                videoWidth = 1920,
                videoHeight = 1080,
                contentPhiDeg = 0.0f,
                screenCenterElevDeg = 0.0f,
                screenPitchDeg = 0.0f,
                belowSubtitleReserveDeg = 0.0f,
                nativeLayout = null,
            )
            assertEquals("Baseline fallback without subtitle/roll info wants 5 rows", 5, eng.computeZoneLayout().rows)

            // Native adopts 1 row / 88 px (auto SURROUND)
            val r90c = DanmakuDepthMath.screenCurvatureRadius(3.0f, 0.6f)
            val vFov90 = DanmakuDepthMath.pictureVFovDeg(90.0f, 16.0f / 9.0f, true, r90c, 3.0f)
            val lay1 = DanmakuDepthMath.resolveZoneLayout(
                requestedPos = DanmakuPosition.SURROUND,
                screenFovDeg = 90.0f,
                screenVFovDeg = vFov90,
                requestedRows = 5,
                fontDeg = 1.4f,
                screenDistM = 3.0f,
                belowTopOffsetDeg = SUB_LOW_RESERVE_DEG,
                screenCurved = true,
                screenRadiusM = DanmakuDepthMath.screenCurvatureRadius(3.0f, 0.6f),
            )
            assertEquals(1, lay1.rows)
            val nativeAuto1 = NativeDanmakuResolvedLayout(
                layout = lay1,
                liveDrag = false,
                reqPos = DanmakuPosition.SURROUND,
                reqArea = DanmakuArea.HALF,
                reqRows = 5,
                reqFontDeg = 1.4f,
                reqOverhangDeg = 0.0f,
                reqGapDeg = 0.0f,
                reqSurroundManual = false,
            )
            assertTrue(eng.applyNativeResolvedLayout(nativeAuto1))
            assertEquals(1, eng.computeZoneLayout().rows)
            // Identical layout on subsequent worker tick returns false (zero redundant work)
            assertFalse(eng.applyNativeResolvedLayout(nativeAuto1.copy()))

            // Now simulate drag-release window: native echoes reqSurroundManual=true (liveDrag=false)
            // while Kotlin has settings.surroundManual=false -> request tag does NOT match!
            val nativeEchoManual = nativeAuto1.copy(reqSurroundManual = true)
            assertFalse(nativeEchoManual.matches(eng.currentSettings))
            assertFalse(eng.applyNativeResolvedLayout(nativeEchoManual))
            val duringMismatch = eng.computeZoneLayout()
            assertEquals("Mismatch window must cap fallback at last adopted native rows (1)", 1, duringMismatch.rows)
            assertEquals("Mismatch window texH must stay 88", 88, duringMismatch.texH)

            // Ingest 5 simultaneous comments during the mismatch window: ONLY lane 0 may spawn!
            eng.ingestWindowItems(
                listOf(
                    DanmakuRawItem(101L, 100L, "c0", mode = DanmakuMode.SCROLL, windowIndex = 0),
                    DanmakuRawItem(102L, 100L, "c1", mode = DanmakuMode.SCROLL, windowIndex = 0),
                    DanmakuRawItem(103L, 100L, "c2", mode = DanmakuMode.SCROLL, windowIndex = 0),
                    DanmakuRawItem(104L, 100L, "c3", mode = DanmakuMode.SCROLL, windowIndex = 0),
                    DanmakuRawItem(105L, 100L, "c4", mode = DanmakuMode.SCROLL, windowIndex = 0),
                ),
                windowIndex = 0,
            )
            eng.step(0L)
            clock.advance(100L)
            val stepRes = eng.step(100L)
            stepRes.newlySpawned.forEach { it.rasterized = true }
            assertEquals("Only row 0 may be assigned during mismatch window", 1, eng.activeItems.size)
            assertTrue("Zero comments assigned to rows >= 1", eng.activeItems.all { it.trackIndex == 0 })

            // Native catches up and echoes matching reqSurroundManual=false, rows=1 -> ZERO comments deleted!
            val survivingId = eng.activeItems[0].runtimeId
            assertFalse(eng.applyNativeResolvedLayout(nativeAuto1))
            assertEquals(1, eng.activeItems.size)
            assertEquals(survivingId, eng.activeItems[0].runtimeId)
        }

        // 3. Single-row SURROUND collision rule: at 1 effective row, fixed TOP & BOTTOM comments are
        //    skipped cleanly so scrolling row 0 never runs over a centered fixed comment; once rows >= 2,
        //    fixed TOP & BOTTOM resume normally.
        run {
            val clock = VirtualClock(0L)
            val eng = DanmakuEngine(clock)
            eng.updateScreenContext(
                fovDeg = 90.0f, aspect = 16.0f / 9.0f, distM = 3.0f,
                stereoActive = false, sourceFormat = StereoSourceFormat.AUTO, contentPhiDeg = 0.0f,
                screenCurved = true, screenRadiusM = DanmakuDepthMath.screenCurvatureRadius(3.0f, 0.6f),
                belowTopOffsetDeg = SUB_LOW_RESERVE_DEG,
            )
            eng.updateSettings(DanmakuSettings(position = DanmakuPosition.SURROUND, rows = 5))
            val m1 = eng.computeLayoutMetrics()
            assertEquals(1, m1.scrollTrackCount)
            assertEquals(0, m1.bottomTrackCount)

            eng.ingestWindowItems(
                listOf(
                    DanmakuRawItem(201L, 100L, "scroll-row0", mode = DanmakuMode.SCROLL, windowIndex = 0),
                    DanmakuRawItem(202L, 100L, "top-skipped", mode = DanmakuMode.TOP, windowIndex = 0),
                    DanmakuRawItem(203L, 100L, "bot-skipped", mode = DanmakuMode.BOTTOM, windowIndex = 0),
                ),
                windowIndex = 0,
            )
            eng.step(0L)
            clock.advance(100L)
            eng.step(100L)
            assertEquals(listOf(DanmakuMode.SCROLL), eng.activeItems.map { it.mode })
            assertEquals(0, eng.totalDroppedCount)

            // Expand back to 3 rows (subtitles off) -> fixed TOP & BOTTOM resume cleanly!
            eng.updateScreenContext(
                fovDeg = 50.0f, aspect = 16.0f / 9.0f, distM = 3.0f,
                stereoActive = false, sourceFormat = StereoSourceFormat.AUTO, contentPhiDeg = 0.0f,
                screenCurved = false, screenRadiusM = 0.0f, belowTopOffsetDeg = 0.0f,
            )
            eng.updateSettings(DanmakuSettings(position = DanmakuPosition.SURROUND, rows = 3))
            val m3 = eng.computeLayoutMetrics()
            assertEquals(3, m3.scrollTrackCount)
            assertEquals(1, m3.bottomTrackCount)
            eng.ingestWindowItems(
                listOf(
                    DanmakuRawItem(204L, 300L, "top-ok", mode = DanmakuMode.TOP, windowIndex = 0),
                    DanmakuRawItem(205L, 300L, "bot-ok", mode = DanmakuMode.BOTTOM, windowIndex = 0),
                ),
                windowIndex = 0,
            )
            clock.advance(200L)
            eng.step(300L)
            assertTrue(eng.activeItems.any { it.mode == DanmakuMode.TOP && it.displayText == "top-ok" })
            assertTrue(eng.activeItems.any { it.mode == DanmakuMode.BOTTOM && it.displayText == "bot-ok" })
        }
    }

    @Test
    fun round3PublishedRowCapRealDragSequenceGrowthRecoveryAndProductionHop() {
        val r90 = DanmakuDepthMath.screenCurvatureRadius(3.0f, 0.6f)
        val vFov90 = DanmakuDepthMath.pictureVFovDeg(90.0f, 16.0f / 9.0f, true, r90, 3.0f)
        val auto1Lay = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.SURROUND,
            screenFovDeg = 90.0f,
            screenVFovDeg = vFov90,
            requestedRows = 5,
            fontDeg = 1.4f,
            screenDistM = 3.0f,
            belowTopOffsetDeg = SUB_LOW_RESERVE_DEG,
            screenCurved = true,
            screenRadiusM = r90,
        )
        assertEquals(1, auto1Lay.rows)
        assertEquals(88, auto1Lay.texH)

        fun manual5Lay(elevDeg: Float) = DanmakuDepthMath.resolveZoneLayout(
            requestedPos = DanmakuPosition.SURROUND,
            screenFovDeg = 90.0f,
            screenVFovDeg = vFov90,
            requestedRows = 5,
            fontDeg = 1.4f,
            screenDistM = 3.0f,
            belowTopOffsetDeg = SUB_LOW_RESERVE_DEG,
            surroundManual = true,
            surroundElevDeg = elevDeg,
            screenCurved = true,
            screenRadiusM = r90,
        )

        fun nat(
            lay: DanmakuZoneLayout,
            reqManual: Boolean,
            liveDrag: Boolean = false,
            reqRows: Int = 5,
        ) = NativeDanmakuResolvedLayout(
            layout = lay,
            liveDrag = liveDrag,
            reqPos = DanmakuPosition.SURROUND,
            reqArea = DanmakuArea.HALF,
            reqRows = reqRows,
            reqFontDeg = 1.4f,
            reqOverhangDeg = 0.0f,
            reqGapDeg = 0.0f,
            reqSurroundManual = reqManual,
        )

        // 1. MUST 1 (reviewer's exact reset-to-auto probe):
        //    Manual 5 rows adopted at +25 deg; native resets to automatic 1 row first while
        //    Kotlin settings still say surroundManual = true -> Kotlin caps fallback at the
        //    currently published native row count (1), zero comments enter rows >= 1, and once
        //    surroundManual = false arrives zero comments are lost!
        run {
            val clock = VirtualClock(0L)
            val eng = DanmakuEngine(clock, deferSlotRelease = true)
            eng.updateScreenContext(
                fovDeg = 90.0f, aspect = 16.0f / 9.0f, distM = 3.0f,
                stereoActive = false, sourceFormat = StereoSourceFormat.AUTO, contentPhiDeg = 0.0f,
                screenCurved = true, screenRadiusM = r90, screenPitchDeg = 0.0f, belowTopOffsetDeg = SUB_LOW_RESERVE_DEG,
            )
            val manual = DanmakuSettings(
                position = DanmakuPosition.SURROUND, rows = 5,
                surroundManual = true, surroundElevDeg = 25.0f,
            )
            eng.updateSettings(manual)
            val man5 = manual5Lay(25.0f)
            assertEquals(5, man5.rows)
            eng.applyNativeResolvedLayout(nat(man5, reqManual = true))
            assertEquals(5, eng.computeZoneLayout().rows)

            // Native resets to auto immediately (reqSurroundManual = false, rows = 1) while
            // Kotlin still holds surroundManual = true
            assertTrue(eng.applyNativeResolvedLayout(nat(auto1Lay, reqManual = false)))
            val duringReset = eng.computeZoneLayout()
            assertEquals("During reset window, fallback must be capped by currently published native rows (1)", 1, duringReset.rows)
            assertEquals(88, duringReset.texH)

            eng.ingestWindowItems(
                (0 until 5).map { DanmakuRawItem(300L + it, 100L, "c$it", mode = DanmakuMode.SCROLL, windowIndex = 0) },
                windowIndex = 0,
            )
            eng.step(0L)
            clock.advance(100L)
            eng.step(100L).newlySpawned.forEach { it.rasterized = true }
            assertEquals("Only row 0 may spawn while native renders 1 row", 1, eng.activeItems.size)
            assertEquals(0, eng.activeItems.count { it.trackIndex >= auto1Lay.rows })
            val survivorId = eng.activeItems[0].runtimeId

            // Kotlin setting finally arrives (surroundManual = false) -> zero comments lost!
            eng.updateSettings(manual.copy(surroundManual = false))
            assertEquals(1, eng.computeZoneLayout().rows)
            assertEquals(1, eng.activeItems.size)
            assertEquals(survivorId, eng.activeItems[0].runtimeId)
        }

        // 2. MUST 1 (real drag sequence + legitimate growth recovery):
        //    automatic 1 row -> liveDrag=true manual 5 rows -> release (liveDrag=false, reqManual=true)
        //    -> setting surroundManual=true arrives -> reset-to-auto -> subtitles turn OFF (growth 1 -> 5).
        //    Zero comments ever assigned to a row native drops, and rows always recover when native expands!
        run {
            val clock = VirtualClock(0L)
            val eng = DanmakuEngine(clock, deferSlotRelease = true)
            eng.updateScreenContext(
                fovDeg = 90.0f, aspect = 16.0f / 9.0f, distM = 3.0f,
                stereoActive = false, sourceFormat = StereoSourceFormat.AUTO, contentPhiDeg = 0.0f,
                screenCurved = true, screenRadiusM = r90, screenPitchDeg = 0.0f, belowTopOffsetDeg = SUB_LOW_RESERVE_DEG,
            )
            val autoSettings = DanmakuSettings(position = DanmakuPosition.SURROUND, rows = 5, surroundManual = false)
            eng.updateSettings(autoSettings)
            eng.applyNativeResolvedLayout(nat(auto1Lay, reqManual = false))
            assertEquals(1, eng.computeZoneLayout().rows)

            // Grab & drag (liveDrag = true, native sets surroundManual = 1 and expands to 5 manual rows
            // while Kotlin settings still say auto)
            val dragLayA = manual5Lay(15.0f)
            assertTrue(eng.applyNativeResolvedLayout(nat(dragLayA, reqManual = true, liveDrag = true)))
            assertEquals("liveDrag=true must immediately adopt 5 manual rows", 5, eng.computeZoneLayout().rows)
            eng.ingestWindowItems(
                (0 until 5).map { DanmakuRawItem(400L + it, 100L, "d$it", mode = DanmakuMode.SCROLL, windowIndex = 0) },
                windowIndex = 0,
            )
            eng.step(0L)
            clock.advance(100L)
            eng.step(100L).newlySpawned.forEach { it.rasterized = true }
            assertEquals(5, eng.activeItems.size)
            assertEquals(0, eng.activeItems.count { it.trackIndex >= dragLayA.rows })

            // Drag continues to +35 deg
            val dragLayB = manual5Lay(35.0f)
            eng.applyNativeResolvedLayout(nat(dragLayB, reqManual = true, liveDrag = true))
            assertEquals(5, eng.computeZoneLayout().rows)

            // Release drag: liveDrag flips false, native publishes saved manual 5 rows (reqManual = true)
            // before Kotlin's saved setting surroundManual = true arrives
            eng.applyNativeResolvedLayout(nat(dragLayB, reqManual = true, liveDrag = false))
            assertTrue("During release window, Kotlin rows must never exceed native rows (5)", eng.computeZoneLayout().rows <= dragLayB.rows)
            eng.ingestWindowItems(
                (0 until 5).map { DanmakuRawItem(410L + it, 200L, "rel$it", mode = DanmakuMode.SCROLL, windowIndex = 0) },
                windowIndex = 0,
            )
            clock.advance(100L)
            eng.step(200L).newlySpawned.forEach { it.rasterized = true }
            assertEquals(0, eng.activeItems.count { it.trackIndex >= dragLayB.rows })

            // Saved setting surroundManual = true arrives -> immediately matches native's 5 rows!
            eng.updateSettings(autoSettings.copy(surroundManual = true, surroundElevDeg = 35.0f))
            assertEquals(5, eng.computeZoneLayout().rows)

            // Now test legitimate row growth recovery: return to auto 1 row, then subtitles turn OFF
            // so native expands back 1 -> 5 rows -> engine MUST NOT stay stuck at 1 row!
            eng.applyNativeResolvedLayout(nat(auto1Lay, reqManual = false))
            eng.updateSettings(autoSettings)
            assertEquals(1, eng.computeZoneLayout().rows)

            val auto5NoSub = DanmakuDepthMath.resolveZoneLayout(
                requestedPos = DanmakuPosition.SURROUND,
                screenFovDeg = 90.0f,
                screenVFovDeg = vFov90,
                requestedRows = 5,
                fontDeg = 1.4f,
                screenDistM = 3.0f,
                belowTopOffsetDeg = 0.0f,
                screenCurved = true,
                screenRadiusM = r90,
            )
            assertEquals(5, auto5NoSub.rows)
            assertTrue(eng.applyNativeResolvedLayout(nat(auto5NoSub, reqManual = false)))
            assertEquals("Engine must recover immediately to 5 rows when native publishes 5 rows", 5, eng.computeZoneLayout().rows)
            assertEquals(240, eng.computeZoneLayout().texH)
            eng.ingestWindowItems(
                (0 until 5).map { DanmakuRawItem(420L + it, 400L, "grow$it", mode = DanmakuMode.SCROLL, windowIndex = 0) },
                windowIndex = 0,
            )
            clock.advance(200L)
            eng.step(400L)
            assertEquals("All 5 lanes must allocate after growth recovery", setOf(0, 1, 2, 3, 4), eng.activeItems.map { it.trackIndex }.toSet())

            // Also test user raising settings.rows (1 -> 5) while native still publishes 1 row,
            // then native catches up and publishes matching 5 rows -> no dropped rows in transit & full recovery!
            val manual1Lay = DanmakuDepthMath.resolveZoneLayout(
                requestedPos = DanmakuPosition.SURROUND,
                screenFovDeg = 90.0f, screenVFovDeg = vFov90,
                requestedRows = 1, fontDeg = 1.4f, screenDistM = 3.0f,
                surroundManual = true, surroundElevDeg = 25.0f,
                screenCurved = true, screenRadiusM = r90,
            )
            eng.updateSettings(autoSettings.copy(rows = 1, surroundManual = true, surroundElevDeg = 25.0f))
            eng.applyNativeResolvedLayout(
                NativeDanmakuResolvedLayout(
                    layout = manual1Lay, liveDrag = false,
                    reqPos = DanmakuPosition.SURROUND, reqArea = DanmakuArea.HALF,
                    reqRows = 1, reqFontDeg = 1.4f,
                    reqOverhangDeg = 0.0f, reqGapDeg = 0.0f, reqSurroundManual = true,
                ),
            )
            assertEquals(1, eng.computeZoneLayout().rows)
            // User requests 5 rows before native updates -> stays capped at native's published 1 row
            eng.updateSettings(autoSettings.copy(rows = 5, surroundManual = true, surroundElevDeg = 25.0f))
            assertEquals("Must stay capped at native's published 1 row until native catches up", 1, eng.computeZoneLayout().rows)
            // Native catches up and publishes 5 rows (reqRows = 5) -> recovers immediately to 5!
            eng.applyNativeResolvedLayout(nat(manual5Lay(25.0f), reqManual = true))
            assertEquals("Must grow immediately to 5 rows once native confirms reqRows=5", 5, eng.computeZoneLayout().rows)
        }

        // 3. SHOULD 1: Test the exact production telemetry hop
        //    inputState[IN_SCREEN_CENTER_ELEV_TENTHS / IN_SCREEN_PITCH_TENTHS / IN_SUBTITLE_BELOW_RESERVE_TENTHS]
        //    -> DanmakuLiveScreenGeometry.dispatchInputState (called from XrRenderer frame loop)
        //    -> DanmakuLiveScreenGeometry (LocalPlayerXR's holder)
        //    -> DanmakuContextSync.syncFromPalette -> PaletteController & DanmakuEngine!
        //    Reverting pitch to null or reserve to 0.0f in the hop immediately fails these assertions.
        run {
            val clock = VirtualClock(0L)
            val eng = DanmakuEngine(clock)
            val liveGeom = DanmakuLiveScreenGeometry()
            val lastReported = floatArrayOf(Float.NaN, Float.NaN, Float.NaN)
            val inputState = FloatArray(XrShared.IN_SLOTS)

            // Case A: 90 deg curved 3 m, elev 0, pitch 0, subtitle reserve SUB_LOW_RESERVE_DEG -> MUST resolve 1 / 88
            var palette = com.limelight.local.PaletteController(
                initialGlobal = com.limelight.local.GlobalPaletteSettings(
                    danmakuPosition = DanmakuPosition.SURROUND,
                    dmAboveRows = 5,
                    danmakuSize = TextSizeTier.MEDIUM,
                    screenFovDeg = 90.0f,
                    screenDistM = 3.0f,
                    screenCurvaturePct = 60,
                ),
                cylinderSupported = true,
            )
            val listener = object : com.limelight.binding.video.XrRenderer.InputListener {
                override fun onVrPointerMove(u: Float, v: Float) {}
                override fun onVrMouseMove(dx: Int, dy: Int) {}
                override fun onVrButton(button: Int, down: Boolean) {}
                override fun onVrScroll(clicks: Int) {}
                override fun onVrGamepadPlugged(plugged: Boolean) {}
                override fun onVrGamepadState(
                    buttons: Int, leftTrigger: Int, rightTrigger: Int,
                    leftX: Int, leftY: Int, rightX: Int, rightY: Int,
                ) {}
                override fun onVrKey(code: Int, modifiers: Int) {}
                override fun onVrModifiers(modifiers: Int) {}
                override fun onVrExit() {}
                override fun onVrScreenGeometryChanged(elevDeg: Float, pitchDeg: Float, belowSubtitleReserveDeg: Float) {
                    liveGeom.updateFromRenderer(elevDeg, pitchDeg, belowSubtitleReserveDeg)
                    liveGeom.applyToPalette(palette)
                    liveGeom.syncDanmakuContext(palette, eng, 1920, 1080, 0.0f, null)
                }
            }

            inputState[XrShared.IN_SCREEN_CENTER_ELEV_TENTHS] = 0.0f
            inputState[XrShared.IN_SCREEN_PITCH_TENTHS] = 0.0f
            inputState[XrShared.IN_SUBTITLE_BELOW_RESERVE_TENTHS] = SUB_LOW_RESERVE_DEG * 10.0f
            assertTrue(DanmakuLiveScreenGeometry.dispatchInputState(inputState, lastReported, listener))
            assertEquals(SUB_LOW_RESERVE_DEG, palette.belowSubtitleReserveDeg, 1e-4f)
            assertEquals(1, palette.computeCurrentZoneLayout().rows)
            assertEquals(88, palette.computeCurrentZoneLayout().texH)
            assertEquals(1, eng.computeZoneLayout().rows)
            assertEquals(88, eng.computeZoneLayout().texH)

            // Unchanged frame does not re-dispatch
            assertFalse(DanmakuLiveScreenGeometry.dispatchInputState(inputState, lastReported, listener))

            // Case B: Pitched screen where pitchDeg != -elevDeg (elev = 0, pitch = +25 deg, reserve = 4.5 deg)
            //         Reverting pitch to null (-elev = 0 deg) or reserve to 0 would produce a DIFFERENT layout!
            palette = com.limelight.local.PaletteController(
                initialGlobal = com.limelight.local.GlobalPaletteSettings(
                    danmakuPosition = DanmakuPosition.SURROUND,
                    dmAboveRows = 5,
                    danmakuSize = TextSizeTier.MEDIUM,
                    screenFovDeg = 70.0f,
                    screenDistM = 4.5f,
                    screenCurvaturePct = 60,
                ),
                cylinderSupported = true,
            )
            inputState[XrShared.IN_SCREEN_CENTER_ELEV_TENTHS] = 0.0f
            inputState[XrShared.IN_SCREEN_PITCH_TENTHS] = 250.0f // +25.0 deg (distinct from -elev = 0!)
            inputState[XrShared.IN_SUBTITLE_BELOW_RESERVE_TENTHS] = 45.0f // 4.5 deg
            assertTrue(DanmakuLiveScreenGeometry.dispatchInputState(inputState, lastReported, listener))
            assertEquals(25.0f, palette.screenPitchDeg!!, 1e-4f)
            assertEquals(4.5f, palette.belowSubtitleReserveDeg, 1e-4f)

            val r70 = DanmakuDepthMath.screenCurvatureRadius(4.5f, 0.6f)
            val vFov70 = DanmakuDepthMath.pictureVFovDeg(70.0f, 16.0f / 9.0f, true, r70, 4.5f)
            val expWithPitchAndSub = DanmakuDepthMath.resolveZoneLayout(
                requestedPos = DanmakuPosition.SURROUND,
                screenFovDeg = 70.0f, screenVFovDeg = vFov70,
                screenCenterElevDeg = 0.0f, screenPitchDeg = 25.0f,
                screenDistM = 4.5f, belowTopOffsetDeg = 4.5f,
                requestedRows = 5, fontDeg = 1.4f,
                screenCurved = true, screenRadiusM = r70,
            )
            val wrongNoPitch = DanmakuDepthMath.resolveZoneLayout(
                requestedPos = DanmakuPosition.SURROUND,
                screenFovDeg = 70.0f, screenVFovDeg = vFov70,
                screenCenterElevDeg = 0.0f, screenPitchDeg = null,
                screenDistM = 4.5f, belowTopOffsetDeg = 4.5f,
                requestedRows = 5, fontDeg = 1.4f,
                screenCurved = true, screenRadiusM = r70,
            )
            assertTrue(
                "Test must distinguish pitch=+25 deg from pitch=null",
                kotlin.math.abs(expWithPitchAndSub.topElevDeg - wrongNoPitch.topElevDeg) > 0.5f
                    || expWithPitchAndSub.rows != wrongNoPitch.rows,
            )
            assertEquals(expWithPitchAndSub.rows, palette.computeCurrentZoneLayout().rows)
            assertEquals(expWithPitchAndSub.texH, palette.computeCurrentZoneLayout().texH)
            assertEquals(expWithPitchAndSub.topElevDeg, palette.computeCurrentZoneLayout().topElevDeg, 1e-3f)
            assertEquals(expWithPitchAndSub.rows, eng.computeZoneLayout().rows)
            assertEquals(expWithPitchAndSub.texH, eng.computeZoneLayout().texH)
            assertEquals(expWithPitchAndSub.topElevDeg, eng.computeZoneLayout().topElevDeg, 1e-3f)
        }
    }

    // ---- Surround band levelled at the head yaw: lane spacing in band angle at every head yaw ----

    /** Band angle (deg, + = left) on band row latitude [phiDeg] of a band at centre elevation [eDeg] at world azimuth [azDeg] from the head yaw. */
    private fun bandAngleForAzimuth(eDeg: Float, phiDeg: Float, azDeg: Double): Double {
        val e = Math.toRadians(eDeg.toDouble())
        val p = Math.toRadians(phiDeg.toDouble())
        var target = azDeg
        while (target > 180.0) target -= 360.0
        while (target <= -180.0) target += 360.0
        fun az(thDeg: Double): Double {
            val t = Math.toRadians(thDeg)
            val x = -Math.sin(t) * Math.cos(p)
            val z = Math.sin(p) * Math.sin(e) - Math.cos(t) * Math.cos(p) * Math.cos(e)
            return Math.toDegrees(Math.atan2(-x, -z))
        }
        var lo = -179.999
        var hi = 179.999
        repeat(60) {
            val mid = 0.5 * (lo + hi)
            if (az(mid) < target) lo = mid else hi = mid
        }
        return 0.5 * (lo + hi)
    }

    @Test
    fun surroundScrollLanesKeepTheirGapInBandAngleAtEveryHeadYaw() {
        for (elev in floatArrayOf(-50.0f, -28.0f, 0.0f, 40.0f)) {
            val clock = VirtualClock(0L)
            val eng = DanmakuEngine(clock)
            eng.updateScreenContext(
                fovDeg = 50.0f, aspect = 16.0f / 9.0f, distM = 3.0f,
                stereoActive = false, sourceFormat = StereoSourceFormat.AUTO, contentPhiDeg = 0.0f,
            )
            eng.updateSettings(
                DanmakuSettings(
                    position = DanmakuPosition.SURROUND,
                    rows = 1,
                    sizeTier = TextSizeTier.MEDIUM,
                    density = DanmakuDensity.DENSE,
                    surroundManual = true,
                    surroundAzOffsetDeg = 0.0f,
                    surroundElevDeg = elev,
                    surroundRadiusM = 1.8f,
                ),
            )
            val m = eng.computeLayoutMetrics()
            val z = m.zoneLayout!!
            assertEquals(DanmakuPosition.SURROUND, m.effectivePos)
            assertEquals(1, m.scrollTrackCount)
            // Same formula as native overlaySurroundLaneCompression
            val halfH = 0.5f * (z.topElevDeg - z.botElevDeg)
            val outer = maxOf(abs(z.topElevDeg), abs(z.botElevDeg))
            val expectK = (Math.cos(Math.toRadians(outer.toDouble())) / Math.cos(Math.toRadians(halfH.toDouble())))
                .toFloat().coerceIn(0.05f, 1.0f)
            assertEquals(expectK, m.laneCompression, 1e-5f)
            if (elev == -28.0f) assertTrue(m.laneCompression > 0.84f && m.laneCompression < 0.9f)
            if (elev == 0.0f) assertEquals(1.0f, m.laneCompression, 1e-5f)
            // Elsewhere the lane rule is the old one (k = 1)
            assertEquals(1.0f, eng.scrollEntryXNorm(m.copy(laneCompression = 1.0f), 0.2f), 0.0f)

            val texts = listOf("环绕弹幕间距", "短", "这是一条比较长的环绕弹幕评论", "第四条", "间距保持")
            eng.ingestWindowItems(
                (0 until 120).map { i ->
                    DanmakuRawItem(i.toLong() + 1L, 100L + 100L * i, texts[i % texts.size], mode = DanmakuMode.SCROLL)
                },
                0,
            )
            val spawned = ArrayList<ActiveDanmakuItem>()
            var media = 0L
            while (media < 14_000L) {
                eng.step(media)
                for (it in eng.activeItems) {
                    if (!it.isPreview && it.mode == DanmakuMode.SCROLL && spawned.none { s -> s.runtimeId == it.runtimeId }) {
                        spawned.add(it)
                    }
                }
                clock.advance(50L)
                media += 50L
            }
            assertTrue("several comments share the lane at elev=$elev", spawned.size >= 3)
            val headYaws = doubleArrayOf(0.0, 30.0, -30.0, 90.0, -90.0, 180.0, 15.0, -60.0, 75.0)
            val phis = floatArrayOf(halfH, 0.0f, -halfH)
            for (i in 1 until spawned.size) {
                val a = spawned[i - 1]
                val b = spawned[i]
                assertEquals(eng.scrollEntryXNorm(m, b.wNorm), b.xStartNorm, 1e-6f)
                val t0 = b.spawnRealMs
                for (dtMs in 0L..12_000L step 250L) {
                    val xa = a.xNormAt(t0 + dtMs) + 0.5f * a.wNorm
                    val xb = b.xNormAt(t0 + dtMs) + 0.5f * b.wNorm
                    for (psi in headYaws) {
                        for (phi in phis) {
                            // Content x -> world azimuth from the head yaw (150 deg window centred ahead)
                            val thA = bandAngleForAzimuth(elev, phi, (0.5 - xa) * 150.0 - psi)
                            val thB = bandAngleForAzimuth(elev, phi, (0.5 - xb) * 150.0 - psi)
                            var gapDeg = (thA - 75.0 * a.wNorm) - (thB + 75.0 * b.wNorm)
                            while (gapDeg > 180.0) gapDeg -= 360.0
                            while (gapDeg < -180.0) gapDeg += 360.0
                            assertTrue(
                                "band gap $gapDeg < ${m.gapDeg} at elev=$elev psi=$psi phi=$phi t=$dtMs",
                                gapDeg >= m.gapDeg - 0.02,
                            )
                            if (dtMs == 0L) {
                                // B enters fully outside the window's right edge (content x = 1)
                                val edge = bandAngleForAzimuth(elev, phi, -75.0 - psi)
                                var d = edge - (thB + 75.0 * b.wNorm)
                                while (d > 180.0) d -= 360.0
                                while (d < -180.0) d += 360.0
                                assertTrue("entry inside the window at elev=$elev psi=$psi", d >= -0.02)
                            }
                        }
                    }
                }
            }
        }
    }

    // NIT 2: the picture's vertical angle the engine lays the band out against is the one native
    // draws (overlayPictureVFovDeg): on a curved screen its drawn height, not the flat formula off
    // its horizontal angle (3..17% more). Native values from test_overlay.c's
    // testPictureVFovTableAndInsideBox: the local screen at size S and curve c placed at 3 m,
    // seen from d (radius, the angle it subtends there, the vertical angle as drawn)
    @Test
    fun pictureVFovMatchesNativeOnCurvedScreens() {
        data class Row(val d: Float, val r: Float, val fov: Float, val vfov: Float)
        val rows = listOf(
            Row(3.0f, 10.0f, 50.000004f, 28.612137f), // S 50, c 0.3
            Row(3.0f, 3.0f, 70.0f, 37.926643f), // S 70, c 1.0
            Row(6.0f, 5.0f, 36.324440f, 20.167101f), // S 70, c 0.6, pushed to 6 m
            Row(3.0f, 5.0f, 89.999992f, 50.109962f), // S 90, c 0.6
            Row(6.0f, 3.0f, 44.999996f, 24.912447f), // S 90, c 1.0, pushed past its radius
            Row(1.5f, 3.0f, 92.254486f, 52.290428f), // S 50, c 1.0, pulled in to 1.5 m
            Row(3.0f, 10.0f, 89.999992f, 53.289112f), // S 90, c 0.3
        )
        for (row in rows) {
            val v = DanmakuDepthMath.pictureVFovDeg(row.fov, 16.0f / 9.0f, true, row.r, row.d)
            assertEquals("curved r=${row.r} d=${row.d} fov=${row.fov}", row.vfov, v, 2e-3f)
            val flat = DanmakuDepthMath.verticalFovDeg(row.fov, 16.0f / 9.0f)
            assertTrue("flat formula $flat vs $v", flat > v * 1.02f && flat < v * 1.18f)
        }
        // Flat, or nothing to curve it by: the flat formula
        for (fov in listOf(30.0f, 50.0f, 70.0f, 90.0f, 120.0f)) {
            val flat = DanmakuDepthMath.verticalFovDeg(fov, 16.0f / 9.0f)
            assertEquals(flat, DanmakuDepthMath.pictureVFovDeg(fov, 16.0f / 9.0f, false, 5.0f, 3.0f), 0.0f)
            assertEquals(flat, DanmakuDepthMath.pictureVFovDeg(fov, 16.0f / 9.0f, true, 0.0f, 3.0f), 0.0f)
            assertEquals(flat, DanmakuDepthMath.pictureVFovDeg(fov, 16.0f / 9.0f, true, 5.0f, 0.0f), 0.0f)
        }
    }

    @Test
    fun bluetoothAudioLagCompensatesDanmakuMediaTimestampWithPlaybackSpeed() {
        // Positive BT lag delays danmaku spawn by lagMs * speed (clamped >= 0)
        assertEquals(820L, DanmakuSessionManager.compensatedMediaTimeMs(1_000L, 180L, 1.0f))
        assertEquals(640L, DanmakuSessionManager.compensatedMediaTimeMs(1_000L, 180L, 2.0f))
        assertEquals(0L, DanmakuSessionManager.compensatedMediaTimeMs(100L, 250L, 1.0f))
        // Negative offset advances danmaku spawn
        assertEquals(1_150L, DanmakuSessionManager.compensatedMediaTimeMs(1_000L, -150L, 1.0f))
        assertEquals(1_000L, DanmakuSessionManager.compensatedMediaTimeMs(1_000L, 0L, 1.5f))
    }
}
