package com.limelight.local.subtitle

import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.common.text.Cue
import androidx.media3.exoplayer.source.MergingMediaSource
import com.limelight.binding.video.TransportBufferQueue
import com.limelight.binding.video.XrShared
import com.limelight.local.BuiltTrackSnapshot
import com.limelight.local.DiagnosticLogSanitizer
import com.limelight.local.GlobalPaletteSettings
import com.limelight.local.LocalPlayerXR
import com.limelight.local.LocalSidecarResolver
import com.limelight.local.PaletteController
import com.limelight.local.PaletteHover
import com.limelight.local.PaletteStore
import com.limelight.local.PaletteSubtitleTrack
import com.limelight.local.PaletteTrackManager
import com.limelight.local.RawTrackInfo
import com.limelight.local.TextSizeTier
import com.limelight.local.TrackLabelStrings
import com.limelight.local.VideoPaletteOverrides
import com.limelight.local.danmaku.DanmakuCurvatureMode
import com.limelight.local.danmaku.DanmakuDataSource
import com.limelight.local.danmaku.DanmakuFetchResult
import com.limelight.local.danmaku.DanmakuPlaybackSink
import com.limelight.local.danmaku.DanmakuWindowFetcher
import com.limelight.local.danmaku.LocalDanmakuPlaybackBridge
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.SubtitleFormat
import com.limelight.local.media.SubtitleTrack
import com.limelight.local.plugin.DanmakuItem
import com.limelight.local.plugin.DanmakuMode
import com.limelight.local.plugin.NetworkPolicy
import com.limelight.local.plugin.PlaybackMediaSourceFactory
import com.limelight.local.plugin.PluginPermissions
import com.limelight.local.stream.MapPrefsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Comprehensive G3 VR subtitle regression suite covering:
 * - SRT (UTF-8/UTF-16 BOM, GB18030, HTML tags, malformed blocks, 10 MB cap), WebVTT, ASS/SSA
 *   graceful downgrade (basic styling + vector-drawing skip + unclosed tags), plugin JSON, sidecars
 * - §6.11 balanced line-breaking, 3-line cap & ZWNJ preservation
 * - O(log N) overlapping/bilingual cue index
 * - External subtitle failure isolation (never wraps video in failing MergingMediaSource) + Palette
 *   failure UI & clickable Retry recovery
 * - Wiring layer ([LocalSubtitlePlaybackBridge] + [SubtitleTimelineController]): resume at 40:30
 *   without 0:00 flash, buffering freeze, pause, 0.5x/2.0x speed, seek, scrub, episode switch
 *   stale-load cancellation, stream URL refresh cue preservation, per-video time offset
 * - Unsupported graphic track marking, default language selection, Palette Tab 3 Page 1 & Store
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SubtitleEngineAndWiringTest {

    // ---- 1. Parsers: SRT, WebVTT, ASS/SSA downgrade, Plugin JSON, Sidecar URLs ----

    @Test
    fun srtParserHandlesBomGb18030BasicTagsMalformedBlocksAndSizeCap() {
        val utf8BomSrt = "\uFEFF1\n00:00:01,000 --> 00:00:04,500\n<b>你好</b>，<font color=\"#FFD040\">世界</font>\n第二行\n\n" +
            "bad-block-without-arrow\nignored text\n\n" +
            "2\n00:00:06,200 --> 00:00:08,000\n<i>Italic line</i>\n"
        val cues = SubtitleParsers.parse(utf8BomSrt.toByteArray(Charsets.UTF_8), "srt", "movie.srt")
        assertEquals(2, cues.size)
        assertEquals(1000L, cues[0].startMs)
        assertEquals(4500L, cues[0].endMs)
        assertEquals(2, cues[0].lines.size)
        assertTrue(cues[0].lines[0].spans[0].bold)
        assertEquals("你好", cues[0].lines[0].spans[0].text)
        assertEquals(0xFFD040, cues[0].lines[0].spans.last().colorRgb)
        assertEquals("世界", cues[0].lines[0].spans.last().text)
        assertEquals("第二行", cues[0].lines[1].plainText)
        assertTrue(cues[1].lines[0].spans[0].italic)

        // GB18030 legacy Chinese encoding fallback (no BOM, invalid UTF-8 sequences)
        val gbText = "1\n00:00:02,000 --> 00:00:05,000\n简体中文老字幕\n"
        val gbBytes = gbText.toByteArray(Charset.forName("GB18030"))
        val gbCues = SubtitleParsers.parse(gbBytes, "srt", "legacy.srt")
        assertEquals(1, gbCues.size)
        assertEquals("简体中文老字幕", gbCues[0].plainText)

        // UTF-16 LE BOM
        val u16Bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            "1\n00:00:01,000 --> 00:00:02,000\nUnicode 字幕\n".toByteArray(Charsets.UTF_16LE)
        val u16Cues = SubtitleParsers.parse(u16Bytes, "srt", "u16.srt")
        assertEquals(1, u16Cues.size)
        assertEquals("Unicode 字幕", u16Cues[0].plainText)

        // Exceeding 10 MB hard cap throws cleanly
        val huge = ByteArray(SubtitleParsers.MAX_SUBTITLE_BYTES + 1)
        var threw = false
        try {
            SubtitleParsers.parse(huge, "srt", "huge.srt")
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Oversized subtitle file must be rejected cleanly", threw)
    }

    @Test
    fun webVttParserHandlesShortTimestampsNotesStylesAndEntities() {
        val vtt = """
            WEBVTT

            NOTE This is a comment block
            and should never appear

            STYLE
            ::cue { color: lime; }

            00:01.500 --> 00:04.250 align:middle line:90%
            Tom &amp; Jerry &lt;3&gt;

            01:02:03.400 --> 01:02:06.900
            <b>Bold</b> &amp; <i>Italic</i>
        """.trimIndent()
        val cues = SubtitleParsers.parse(vtt.toByteArray(Charsets.UTF_8), "vtt", "sub.vtt")
        assertEquals(2, cues.size)
        assertEquals(1500L, cues[0].startMs)
        assertEquals(4250L, cues[0].endMs)
        assertEquals("Tom & Jerry <3>", cues[0].plainText)
        assertEquals(3_723_400L, cues[1].startMs)
        assertTrue(cues[1].lines[0].spans.any { it.bold && it.text == "Bold" })
        assertTrue(cues[1].lines[0].spans.any { it.italic && it.text == "Italic" })
    }

    @Test
    fun assParserDowngradesGracefullyPreservesBasicStyleAndSkipsVectorDrawings() {
        val ass = """
            [Script Info]
            Title: Test ASS

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:04.50,Default,,0,0,0,,{\fad(100,100)\b1\c&H00D0FF&}重要台词{\b0}\N{\i1}English Line{\i0}
            Dialogue: 0,0:00:05.00,0:00:08.00,Signs,,0,0,0,,{\p1}m 0 0 l 100 0 100 100 0 100{\p0}
            Dialogue: 0,0:00:09.00,0:00:12.00,Default,,0,0,0,,{\t(0,500,\fscx120)\clip(0,0,100,100)}保留正文{\unclosed
        """.trimIndent()
        val cues = SubtitleParsers.parse(ass.toByteArray(Charsets.UTF_8), "ass", "anime.ass")
        // Vector drawing Dialogue (\p1) MUST be completely skipped -> only 2 dialogue cues remain
        assertEquals(2, cues.size)
        assertEquals(1000L, cues[0].startMs)
        assertEquals(4500L, cues[0].endMs)
        assertEquals(2, cues[0].lines.size)
        val firstSpan = cues[0].lines[0].spans[0]
        assertEquals("重要台词", firstSpan.text)
        assertTrue(firstSpan.bold)
        // ASS BGR 00 D0 FF -> RGB FF D0 00
        assertEquals(0xFFD000, firstSpan.colorRgb)
        assertEquals("English Line", cues[0].lines[1].plainText)
        assertTrue(cues[0].lines[1].spans[0].italic)

        // Complex positioning/animation stripped cleanly; unclosed brace does not crash or leak tags
        assertEquals("保留正文", cues[1].plainText)
        assertFalse(cues[1].plainText.contains("move"))
        assertFalse(cues[1].plainText.contains("unclosed"))

        // Content sniffing WITHOUT format/filename hints must still classify "[Script Info]" as ASS, never JSON!
        val sniffed = SubtitleParsers.parse(ass.toByteArray(Charsets.UTF_8), null, null)
        assertEquals(2, sniffed.size)
        assertEquals("保留正文", sniffed[1].plainText)
    }

    @Test
    fun pluginJsonParserAndSidecarCandidateUrlsWorkCorrectly() {
        val jsonPayload = """
            {
              "body": [
                { "from": 1.25, "to": 3.75, "content": "第一句\n第二行" },
                { "startMs": 5000, "endMs": 8500, "text": "Second cue" }
              ]
            }
        """.trimIndent()
        val cues = SubtitleParsers.parse(jsonPayload.toByteArray(Charsets.UTF_8), "json", "sub.json")
        assertEquals(2, cues.size)
        assertEquals(1250L, cues[0].startMs)
        assertEquals(3750L, cues[0].endMs)
        assertEquals(2, cues[0].lines.size)
        assertEquals(5000L, cues[1].startMs)
        assertEquals(8500L, cues[1].endMs)
        assertEquals("Second cue", cues[1].plainText)

        val candidates = SubtitleParsers.sidecarCandidateUrlsFor("https://nas.local/movies/Interstellar.mkv?token=abc")
        assertEquals(4, candidates.size)
        assertEquals("srt" to "https://nas.local/movies/Interstellar.srt?token=abc", candidates[0])
        assertEquals("ass" to "https://nas.local/movies/Interstellar.ass?token=abc", candidates[1])
        assertEquals("ssa" to "https://nas.local/movies/Interstellar.ssa?token=abc", candidates[2])
        assertEquals("vtt" to "https://nas.local/movies/Interstellar.vtt?token=abc", candidates[3])
    }

    // ---- 2. §6.11 Balanced Line Breaking, ZWNJ Preservation & Overlapping Timeline Index ----

    @Test
    fun layoutLinesBalancesLongLineAtPunctuationCapsAt3AndPreservesZwnj() {
        val longCjk = StyledSubtitleLine(
            listOf(StyledTextSpan("今天天气真的非常不错，我们一起去看场电影吧！")),
        )
        val broken = SubtitleTextLayout.layoutLines(listOf(longCjk))
        assertEquals(2, broken.size)
        assertEquals("今天天气真的非常不错，", broken[0].plainText)
        assertEquals("我们一起去看场电影吧！", broken[1].plainText)

        // Preserves U+200C (ZWNJ) while stripping BiDi override U+202E & U+FFFC
        val sanitized = SubtitleTextLayout.sanitizeInline("A\u200CB\u202EC\uFFFCD")
        assertEquals("A\u200CBCD", sanitized)

        // Explicit 4 lines capped to 3 display lines
        val four = listOf("L1", "L2", "L3", "L4").map { StyledSubtitleLine(listOf(StyledTextSpan(it))) }
        val capped = SubtitleTextLayout.layoutLines(four)
        assertEquals(3, capped.size)
        assertEquals("L3", capped[2].plainText)
    }

    @Test
    fun timelineIndexReturnsOverlappingBilingualCuesInLogTime() {
        val longCue = SubtitleCue(1_000L, 12_000L, listOf(StyledSubtitleLine(listOf(StyledTextSpan("持续中文注释")))))
        val short1 = SubtitleCue(2_000L, 4_000L, listOf(StyledSubtitleLine(listOf(StyledTextSpan("Short 1")))))
        val short2 = SubtitleCue(8_000L, 10_000L, listOf(StyledSubtitleLine(listOf(StyledTextSpan("Short 2")))))
        val idx = SubtitleTimelineIndex(listOf(short2, longCue, short1))

        val at9s = idx.combinedLinesAt(9_000L)
        assertEquals(2, at9s.size)
        assertEquals("持续中文注释", at9s[0].plainText)
        assertEquals("Short 2", at9s[1].plainText)
        assertTrue(idx.combinedLinesAt(13_000L).isEmpty())
    }

    // ---- 3. External Subtitle Failure Isolation & Palette Retry Recovery ----

    @Test
    fun externalSubtitleFailureNeverWrapsVideoMediaSourceAndSupportsPaletteRetry() = runBlocking {
        // Part A: PlaybackMediaSourceFactory with includeSidecarSubtitles = false returns primary
        // video source directly (NEVER MergingMediaSource) even when PlaybackInfo declares a
        // broken/404 external subtitle URL -> subtitle failure CANNOT kill video playback!
        val policy = NetworkPolicy(
            permissions = PluginPermissions(
                hosts = listOf("cdn.example.com"),
                lan = false,
            ),
            dnsResolver = { listOf(InetAddress.getByName("93.184.216.34")) },
        )
        val factory = PlaybackMediaSourceFactory(networkPolicy = policy)
        val info = PlaybackInfo(
            url = "https://cdn.example.com/video.mp4",
            subtitles = listOf(
                SubtitleTrack(
                    id = "ext_zh",
                    label = "简体中文",
                    lang = "zh-CN",
                    url = "https://cdn.example.com/missing_404.srt",
                    format = SubtitleFormat.SRT,
                    isDefault = true,
                ),
            ),
        )
        val plan = factory.plan(info)
        val decoupledSource = factory.createMediaSource(plan, includeSidecarSubtitles = false)
        assertFalse(
            "Decoupled video MediaSource must not wrap external subtitles in MergingMediaSource",
            decoupledSource is MergingMediaSource,
        )
        val specs = factory.buildExternalSubtitleSpecs(plan)
        assertEquals(1, specs.size)
        assertEquals("srt", specs[0].formatHint)

        // Part B: SubtitleTimelineController + PaletteController failure -> Retry -> Recovery
        val clock = AtomicLong(10_000L)
        val ctrl = SubtitleTimelineController { clock.get() }
        ctrl.onPlayerReady(resolvedStartMs = 5_000L, actuallyPlaying = true, speed = 1.0f)

        val gen1 = ctrl.beginExternalLoad(specs[0].id)
        assertTrue(ctrl.onExternalLoadFailed(gen1, specs[0].id))
        assertEquals(SubtitleActiveMode.EXTERNAL_FAILED, ctrl.mode)
        val failedCmd = ctrl.evaluate(forceUpload = false)
        assertFalse("Failed subtitle must hide overlay rather than show stale text", failedCmd.visible)

        // Palette reflects failure cleanly: Row 0/1 track switches stay usable, Row 2 has clickable Retry!
        val pal = PaletteController()
        val extTrack = PaletteSubtitleTrack(specs[0].id, "简体中文", isExternal = true)
        val embTrack = PaletteSubtitleTrack("emb:en", "English", groupIndex = 0, trackIndex = 0)
        pal.setTracks(listOf(extTrack, embTrack), emptyList(), defaultSubId = extTrack.id)
        pal.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        pal.subtitleLoadFailed = true

        assertTrue("Row 0 track switcher must stay interactive on failure", pal.isRowAdjustable(XrShared.PALETTE_TAB_SUBTITLE, 0, 0))
        assertFalse("Row 2 style row disabled while showing failure+Retry", pal.isRowAdjustable(XrShared.PALETTE_TAB_SUBTITLE, 0, 2))
        assertFalse("More footer hidden while failed", pal.canShowSubtitleMoreFooter)

        val retryX = XrShared.PALETTE_ROW_X + PaletteController.RETRY_BTN_LOCAL_X + 40f
        val retryY = XrShared.PALETTE_ROW_Y0 + 2 * XrShared.PALETTE_ROW_H + 50f
        val retryHover = pal.hitTest(retryX, retryY)
        assertTrue(retryHover is PaletteHover.Row && retryHover.index == 2 && retryHover.onRetry)

        val retryRes = pal.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = retryX, hoverY = retryY, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertTrue(retryRes.subtitleRetryRequested)
        assertFalse("Clicking Retry clears failure state pending reload", pal.subtitleLoadFailed)

        // Retry succeeds -> active subtitle immediately appears at 5.0 s!
        val gen2 = ctrl.beginExternalLoad(specs[0].id)
        val cues = listOf(SubtitleCue(4_000L, 8_000L, listOf(StyledSubtitleLine(listOf(StyledTextSpan("重试成功字幕"))))))
        assertTrue(ctrl.onExternalLoadSucceeded(gen2, specs[0].id, cues))
        val okCmd = ctrl.evaluate(forceUpload = false)
        assertTrue(okCmd.visible)
        assertTrue(okCmd.needsTextureUpload)
        assertEquals("重试成功字幕", okCmd.lines.single().plainText)

        // Switching track clears failure flag if another track had failed
        pal.subtitleLoadFailed = true
        val switchRes = pal.stepRow(0, 1)
        assertTrue(switchRes.subtitleTrackChanged)
        assertFalse(pal.subtitleLoadFailed)
    }

    // ---- 4. Wiring Layer: Resume, Buffering, Pause, Speed, Seek, Episode Switch, Refresh, Offset ----

    @Test
    fun wiringBridgeSuppressesZeroFlashOnResumeAndFreezesDuringBuffering() {
        val clock = AtomicLong(100_000L)
        val ctrl = SubtitleTimelineController { clock.get() }
        val sinkAdapter = object : SubtitlePlaybackSink {
            override fun onNewItemLoading() = ctrl.onNewItemLoading()
            override fun onPluginRefreshStarted() = ctrl.onPluginRefreshStarted()
            override fun onPlayerReady(resolvedStartMs: Long, actuallyPlaying: Boolean, playbackSpeed: Float) =
                ctrl.onPlayerReady(resolvedStartMs, actuallyPlaying, playbackSpeed)
            override fun onPlaybackUpdate(mediaTimeMs: Long, actuallyPlaying: Boolean, buffering: Boolean, playbackSpeed: Float) =
                ctrl.onPlaybackUpdate(mediaTimeMs, actuallyPlaying, buffering, playbackSpeed)
            override fun onUserSeek(targetMs: Long) = ctrl.onUserSeek(targetMs)
            override fun onScrubbing(scrubbing: Boolean) = ctrl.onScrubbing(scrubbing)
        }
        val bridge = LocalSubtitlePlaybackBridge(sinkAdapter)

        val cues = listOf(
            SubtitleCue(0L, 5_000L, listOf(StyledSubtitleLine(listOf(StyledTextSpan("片头 0:00 字幕"))))),
            SubtitleCue(2_429_000L, 2_435_000L, listOf(StyledSubtitleLine(listOf(StyledTextSpan("40:30 恢复字幕"))))),
            SubtitleCue(2_436_000L, 2_442_000L, listOf(StyledSubtitleLine(listOf(StyledTextSpan("40:36 下一句"))))),
        )
        bridge.onNewItemLoading()
        val gen = ctrl.beginExternalLoad("ext:zh")
        ctrl.onExternalLoadSucceeded(gen, "ext:zh", cues)

        // Before STATE_READY: ExoPlayer reports pos = 0 -> bridge MUST suppress it (zero 0:00 flash!)
        bridge.onPlaybackUpdate(0L, LocalSubtitlePlaybackBridge.PLAYBACK_STATE_BUFFERING, true, false, 1.0f)
        assertFalse("0:00 subtitle must NEVER flash before STATE_READY", ctrl.evaluate().visible)

        // STATE_READY at 40:30 (2,430,000 ms) -> immediately shows 40:30 subtitle!
        bridge.onPlayerReady(2_430_000L, true, 1.0f)
        val atResume = ctrl.evaluate()
        assertTrue(atResume.visible)
        assertEquals("40:30 恢复字幕", atResume.lines.single().plainText)

        // Enter STATE_BUFFERING (even with playWhenReady = true) -> clock freezes for 8 seconds!
        bridge.onPlaybackUpdate(2_431_000L, LocalSubtitlePlaybackBridge.PLAYBACK_STATE_BUFFERING, true, false, 1.0f)
        clock.addAndGet(8_000L)
        val whileBuffering = ctrl.evaluate()
        assertTrue("Active subtitle stays visible during buffering", whileBuffering.visible)
        assertEquals("Must not drift forward to 40:36 cue while buffering", "40:30 恢复字幕", whileBuffering.lines.single().plainText)
        assertFalse("No periodic tick needed while buffering", ctrl.needsPeriodicTick)

        // Resume playing at 2.0x speed: 1.0 s wall clock extrapolates +2.0 s media time (within 1.5 s
        // runaway extrapolation safety cap), and periodic ticks carry smoothly into the 40:36 cue!
        bridge.onPlaybackUpdate(2_431_000L, LocalSubtitlePlaybackBridge.PLAYBACK_STATE_READY, true, false, 2.0f)
        assertTrue(ctrl.needsPeriodicTick)
        clock.addAndGet(1_000L) // +2000 ms at 2.0x -> 2,433,000 ms
        assertEquals(2_433_000L, ctrl.currentMediaTimeMs())
        // Advance via 200 ms player tick anchors at 2.0x (+400 ms per tick) across the 40:36 boundary
        bridge.onPlaybackUpdate(2_435_000L, LocalSubtitlePlaybackBridge.PLAYBACK_STATE_READY, true, false, 2.0f)
        clock.addAndGet(600L) // +1200 ms at 2.0x -> 2,436,200 ms
        val at2x = ctrl.evaluate()
        assertTrue(at2x.visible)
        assertEquals("40:36 下一句", at2x.lines.single().plainText)

        // 0.5x slow playback: 1.0 s wall clock advances only +500 ms media time
        bridge.onPlaybackUpdate(2_436_200L, LocalSubtitlePlaybackBridge.PLAYBACK_STATE_READY, true, false, 0.5f)
        clock.addAndGet(1_000L)
        assertEquals(2_436_700L, ctrl.currentMediaTimeMs())

        // Pause -> clock freezes cleanly
        bridge.onPlaybackUpdate(2_437_000L, LocalSubtitlePlaybackBridge.PLAYBACK_STATE_READY, false, false, 2.0f)
        clock.addAndGet(20_000L)
        assertEquals("40:36 下一句", ctrl.evaluate().lines.single().plainText)

        // Scrub + seek backward to 0:02 -> snaps to 0:00 cue; seek to gap 20:00 -> hides cleanly
        bridge.onScrubStart()
        bridge.onScrubEnd(2_000L)
        assertEquals("片头 0:00 字幕", ctrl.evaluate().lines.single().plainText)
        bridge.onUserSeek(1_200_000L)
        assertFalse(ctrl.evaluate().visible)

        // Plugin URL refresh: suppresses intermediate pos=0 AND keeps loaded cues intact!
        bridge.onPluginRefreshStarted()
        bridge.onPlaybackUpdate(0L, LocalSubtitlePlaybackBridge.PLAYBACK_STATE_BUFFERING, true, false, 1.0f)
        assertFalse("0:00 subtitle must NEVER flash during stream URL refresh", ctrl.evaluate().visible)
        bridge.onPlayerReady(2_437_500L, true, 1.0f)
        val afterRefresh = ctrl.evaluate()
        assertTrue(afterRefresh.visible)
        assertEquals("40:36 下一句", afterRefresh.lines.single().plainText)

        // Episode switch cancels in-flight stale load via monotonic loadGeneration
        val staleGen = ctrl.beginExternalLoad("ep1:sub")
        bridge.onNewItemLoading()
        assertFalse(
            "Stale external load from previous episode must be rejected",
            ctrl.onExternalLoadSucceeded(staleGen, "ep1:sub", cues),
        )
    }

    @Test
    fun timeOffsetAppliesToExternalAndDelaysEmbeddedCues() {
        val clock = AtomicLong(50_000L)
        val ctrl = SubtitleTimelineController { clock.get() }
        ctrl.onPlayerReady(10_000L, true, 1.0f)

        // External track cue at [10.0 s, 12.0 s]
        val cues = listOf(SubtitleCue(10_000L, 12_000L, listOf(StyledSubtitleLine(listOf(StyledTextSpan("偏移测试"))))))
        val g = ctrl.beginExternalLoad("ext:1")
        ctrl.onExternalLoadSucceeded(g, "ext:1", cues)
        assertTrue(ctrl.evaluate().visible)

        // Delay by +2.0 s -> at media=10.0 s, query=8.0 s -> hidden; at media=12.5 s, query=10.5 s -> visible!
        ctrl.updateSettings(SubtitleSettings(offsetMs = +2_000L))
        assertFalse(ctrl.evaluate().visible)
        ctrl.onUserSeek(12_500L)
        assertTrue(ctrl.evaluate().visible)

        // Advance by -2.0 s -> at media=8.5 s, query=10.5 s -> visible!
        ctrl.updateSettings(SubtitleSettings(offsetMs = -2_000L))
        ctrl.onUserSeek(8_500L)
        assertTrue(ctrl.evaluate().visible)

        // Embedded subtitle positive delay (+1.5 s) queues cue until media time reaches arrival + 1.5 s
        ctrl.selectEmbedded("emb:1")
        ctrl.updateSettings(SubtitleSettings(offsetMs = +1_500L))
        ctrl.onPlaybackUpdate(20_000L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        ctrl.onEmbeddedCues(EmbeddedCueSnapshot(lines = listOf(StyledSubtitleLine(listOf(StyledTextSpan("内嵌延迟"))))))
        assertFalse("Delayed embedded cue must wait 1.5 s", ctrl.evaluate().visible)
        clock.addAndGet(1_600L)
        val delayedCmd = ctrl.evaluate()
        assertTrue(delayedCmd.visible)
        assertEquals("内嵌延迟", delayedCmd.lines.single().plainText)
    }

    // ---- 5. Unsupported Tracks, Default Language, Palette Tab 3 Page 1 & Store Persistence ----

    @Test
    fun unsupportedGraphicTrackMarkedExplicitlyAndNeverSelectedAsDefault() {
        val rawSubs = listOf(
            RawTrackInfo(0, 0, "g1", "zh", "VobSub", "application/vobsub", isSelected = false, isDefaultFlag = true, isSupported = false),
            RawTrackInfo(1, 0, "t1", "en", "English", "application/x-subrip", isSelected = false, isDefaultFlag = false, isSupported = true),
        )
        val snap = PaletteTrackManager.buildTracks(rawSubs, emptyList(), TrackLabelStrings())
        assertEquals(2, snap.subtitles.size)
        assertTrue(snap.subtitles[0].isUnsupported)
        assertTrue(snap.subtitles[0].label.contains("不支持"))
        assertFalse(snap.subtitles[1].isUnsupported)
        assertEquals(
            "Unsupported graphic track must never be chosen as natural default",
            PaletteController.SUBTITLE_OFF_ID,
            snap.naturalDefaultSubId,
        )

        // Selecting an unsupported track disables ExoPlayer text decoding cleanly
        val planUnsup = PaletteTrackManager.planSelection(true, snap.subtitles[0], null)
        assertTrue(planUnsup.disableText)
        assertEquals(-1, planUnsup.textOverrideGroup)

        // External track merging honors SubtitleDefaultLang
        val externals = listOf(
            ExternalSubtitleDescriptor("ext:ja", "日本語", "ja", isDefault = false, origin = SubtitleTrackOrigin.EXTERNAL_PLUGIN),
        )
        val mergedJa = PaletteTrackManager.mergeWithExternalSubtitles(snap, externals, SubtitleDefaultLang.JA)
        assertEquals("ext:ja", mergedJa.naturalDefaultSubId)
        val mergedOff = PaletteTrackManager.mergeWithExternalSubtitles(snap, externals, SubtitleDefaultLang.OFF)
        assertEquals(PaletteController.SUBTITLE_OFF_ID, mergedOff.naturalDefaultSubId)
        val planExt = PaletteTrackManager.planSelection(true, mergedJa.subtitles.last(), null)
        assertTrue("External track must disable ExoPlayer internal text decoding", planExt.disableText)
    }

    @Test
    fun paletteSubtitlePage2ControlsAndPerVideoOffsetPersistAndIsolate() {
        val globalStore = MapPrefsStore()
        val videoStore = MapPrefsStore()

        val palA = PaletteController()
        val textTrack = PaletteSubtitleTrack("sub:zh", "简体中文", isBitmap = false, isExternal = true)
        val bmpTrack = PaletteSubtitleTrack("sub:pgs", "蓝光 PGS", isBitmap = true, groupIndex = 0, trackIndex = 0)
        palA.setTracks(listOf(textTrack, bmpTrack), emptyList(), defaultSubId = textTrack.id)
        palA.selectTab(XrShared.PALETTE_TAB_SUBTITLE)

        // Click "更多：背景 · 偏移 · 深度 ›" footer -> enters Page 1
        assertTrue(palA.canShowSubtitleMoreFooter)
        val footerHover = palA.hitTest(512f, (PaletteController.SUB_MORE_FOOTER_Y0 + PaletteController.SUB_MORE_FOOTER_Y1) * 0.5f)
        assertEquals(PaletteHover.SubtitleMoreFooter, footerHover)
        val openMore = palA.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = 512f, hoverY = 740f, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertTrue(openMore.changed)
        assertEquals(1, palA.subtitlePage)

        // Page 1 Row 0: Background -> SEMI_TRANSPARENT (global)
        val bgRes = palA.selectChip(0, SubtitleBackgroundMode.SEMI_TRANSPARENT.ordinal)
        assertTrue(bgRes.subtitleStyleChanged)
        assertTrue(bgRes.saveGlobalSettings)
        assertEquals(SubtitleBackgroundMode.SEMI_TRANSPARENT, palA.global.subtitleBackground)

        // Page 1 Row 1: Offset -> +1.5 s (3 steps of 0.5 s, per-video!)
        val offRes = palA.stepRow(1, 3)
        assertTrue(offRes.subtitleStyleChanged)
        assertTrue(offRes.saveVideoOverrides)
        assertEquals(1_500L, palA.video.subtitleOffsetMs)
        assertEquals("+1.5 s", palA.formatSubOffsetValue())

        // Page 1 Row 2: Shared Depth / Float slider syncs with Tab 0 Row 2!
        val depthRes = palA.stepRow(2, 2)
        assertTrue(depthRes.stereoChanged)
        assertTrue(depthRes.subtitleStyleChanged)
        assertEquals(2, palA.global.floatAutoOffsetSteps)

        // Persist global + Video A overrides; verify Video B stays at 0.0 s while sharing global background
        val updatedGlobal = palA.global.copy(
            subtitleCurvatureMode = DanmakuCurvatureMode.CUSTOM,
            subtitleCustomCurvaturePct = 35,
            subtitleDefaultLang = SubtitleDefaultLang.JA,
        )
        PaletteStore.saveGlobal(globalStore, updatedGlobal)
        PaletteStore.saveVideoOverrides(videoStore, "src:videoA", palA.video)

        val readGlobal = PaletteStore.readGlobal(globalStore)
        assertEquals(SubtitleBackgroundMode.SEMI_TRANSPARENT, readGlobal.subtitleBackground)
        assertEquals(DanmakuCurvatureMode.CUSTOM, readGlobal.subtitleCurvatureMode)
        assertEquals(35, readGlobal.subtitleCustomCurvaturePct)
        assertEquals(SubtitleDefaultLang.JA, readGlobal.subtitleDefaultLang)
        assertEquals(2, readGlobal.floatAutoOffsetSteps)

        val readVideoA = PaletteStore.readVideoOverrides(videoStore, "src:videoA")
        val readVideoB = PaletteStore.readVideoOverrides(videoStore, "src:videoB")
        assertEquals(1_500L, readVideoA.subtitleOffsetMs)
        assertEquals(0L, readVideoB.subtitleOffsetMs)

        // Leaving Tab 3 resets subtitlePage back to 0
        palA.selectTab(XrShared.PALETTE_TAB_3D)
        assertEquals(0, palA.subtitlePage)
        assertEquals(2, palA.global.floatAutoOffsetSteps) // shared depth intact on Tab 0!

        // Switching to bitmap subtitle disables Page 1 Row 0 (Background)
        palA.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        palA.stepRow(0, 1) // now on bmpTrack
        assertTrue(palA.selectedSubtitleIsBitmap)
        palA.stepPage(-1)
        assertEquals(1, palA.subtitlePage)
        assertFalse("Bitmap subtitles must disable Background row", palA.isRowAdjustable(XrShared.PALETTE_TAB_SUBTITLE, 1, 0))
        assertTrue("Offset row remains usable on bitmap subtitles", palA.isRowAdjustable(XrShared.PALETTE_TAB_SUBTITLE, 1, 1))
    }

    // ---- 7. G3 Review Round 1 Regression Tests (M1-M2, S1-S10, D1-D2) ----

    @Test
    fun bitmapSubtitleGeometryPreservesConsistentHeightAndMultiObjectLayoutM1() {
        val sheetW = XrShared.SUBTITLE_TEX_W // 1440
        val sheetH = XrShared.SUBTITLE_TEX_H // 400
        val aspect16x9 = 16.0f / 9.0f

        // Short cue (4 chars) vs long cue (20 chars) with same vertical heightFraction=0.06
        val shortRects = SubtitleBitmapLayout.computePlacement(
            objects = listOf(
                BitmapCueGeometryInput(
                    pixelWidth = 288,
                    pixelHeight = 65,
                    widthFraction = 0.15f,
                    heightFraction = 0.06f,
                    positionFraction = 0.425f,
                    lineFraction = 0.86f,
                ),
            ),
            sheetWidth = sheetW,
            sheetHeight = sheetH,
            bitmapScalePct = 100,
            videoAspectRatio = aspect16x9,
        )
        val longRects = SubtitleBitmapLayout.computePlacement(
            objects = listOf(
                BitmapCueGeometryInput(
                    pixelWidth = 1248,
                    pixelHeight = 65,
                    widthFraction = 0.65f,
                    heightFraction = 0.06f,
                    positionFraction = 0.175f,
                    lineFraction = 0.86f,
                ),
            ),
            sheetWidth = sheetW,
            sheetHeight = sheetH,
            bitmapScalePct = 100,
            videoAspectRatio = aspect16x9,
        )
        assertEquals(1, shortRects.size)
        assertEquals(1, longRects.size)
        // Both cues MUST keep identical font height (~49 px = 0.06 * 810 px), NOT blow short cue to 288 px!
        assertEquals(shortRects[0].height, longRects[0].height)
        assertTrue("Expected ~49px height, got ${shortRects[0].height}", shortRects[0].height in 47..51)
        assertTrue("Short cue width should be ~216px, got ${shortRects[0].width}", shortRects[0].width in 214..218)
        assertTrue("Long cue width should be ~936px, got ${longRects[0].width}", longRects[0].width in 934..938)

        // User 70% and 150% scale apply uniformly
        val scaled70 = SubtitleBitmapLayout.computePlacement(
            listOf(BitmapCueGeometryInput(288, 65, 0.15f, 0.06f, 0.425f, 0.86f)),
            sheetW, sheetH, 70, aspect16x9,
        )[0]
        val scaled150 = SubtitleBitmapLayout.computePlacement(
            listOf(BitmapCueGeometryInput(288, 65, 0.15f, 0.06f, 0.425f, 0.86f)),
            sheetW, sheetH, 150, aspect16x9,
        )[0]
        assertTrue("70% height ~34px (got ${scaled70.height})", scaled70.height in 32..36)
        assertTrue("150% height ~73px (got ${scaled150.height})", scaled150.height in 71..75)

        // Oversized cue at 150% uniformly clamps inside sheet box without clipping
        val clamped = SubtitleBitmapLayout.computePlacement(
            listOf(BitmapCueGeometryInput(1800, 500, 0.95f, 0.45f, 0.025f, 0.50f)),
            sheetW, sheetH, 150, aspect16x9,
        )[0]
        assertTrue(clamped.left >= 0 && clamped.right <= sheetW)
        assertTrue(clamped.top >= 0 && clamped.bottom <= sheetH)
        assertTrue(clamped.height <= sheetH - 20)

        // Multi-object PGS cue: 2 objects keep relative (x, y) positions and sizes
        val multi = SubtitleBitmapLayout.computePlacement(
            objects = listOf(
                BitmapCueGeometryInput(360, 65, 0.25f, 0.06f, 0.15f, 0.76f),
                BitmapCueGeometryInput(432, 65, 0.30f, 0.06f, 0.55f, 0.84f),
            ),
            sheetWidth = sheetW,
            sheetHeight = sheetH,
            bitmapScalePct = 100,
            videoAspectRatio = aspect16x9,
        )
        assertEquals(2, multi.size)
        assertEquals(multi[0].height, multi[1].height)
        assertTrue("Second object must stay to the right of first", multi[1].left > multi[0].right)
        assertTrue("Second object must stay below first", multi[1].top > multi[0].bottom)

        // fromMedia3Cues collects ALL bitmap objects in a cue, not only the first!
        val bmpA = Bitmap.createBitmap(120, 40, Bitmap.Config.ARGB_8888)
        val bmpB = Bitmap.createBitmap(160, 40, Bitmap.Config.ARGB_8888)
        val cueA = Cue.Builder()
            .setBitmap(bmpA)
            .setSize(0.20f)
            .setBitmapHeight(0.05f)
            .setPosition(0.15f)
            .setPositionAnchor(Cue.ANCHOR_TYPE_START)
            .setLine(0.78f, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_START)
            .build()
        val cueB = Cue.Builder()
            .setBitmap(bmpB)
            .setSize(0.25f)
            .setBitmapHeight(0.05f)
            .setPosition(0.55f)
            .setPositionAnchor(Cue.ANCHOR_TYPE_START)
            .setLine(0.86f, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_START)
            .build()
        val snap = SubtitleTextLayout.fromMedia3Cues(listOf(cueA, cueB))
        assertEquals(2, snap.bitmaps.size)
        assertEquals(0.20f, snap.bitmaps[0].widthFraction, 1e-4f)
        assertEquals(0.25f, snap.bitmaps[1].widthFraction, 1e-4f)
        assertEquals(0.15f, snap.bitmaps[0].positionFraction, 1e-4f)
        assertEquals(0.55f, snap.bitmaps[1].positionFraction, 1e-4f)
        bmpA.recycle()
        bmpB.recycle()
    }

    @Test
    fun badPluginSubtitleUrlDroppedWithoutFailingPlanAndDefaultExcludesSidecarsM2() {
        val policy = NetworkPolicy(
            permissions = PluginPermissions(hosts = listOf("cdn.example.com"), lan = false),
            dnsResolver = { listOf(InetAddress.getByName("93.184.216.34")) },
        )
        val factory = PlaybackMediaSourceFactory(networkPolicy = policy)
        val info = PlaybackInfo(
            url = "https://cdn.example.com/movie.mp4",
            subtitles = listOf(
                SubtitleTrack("bad_file", "Bad File", "zh", "file:///etc/passwd", SubtitleFormat.SRT),
                SubtitleTrack("bad_lan", "Blocked LAN", "en", "http://192.168.1.50/sub.srt", SubtitleFormat.SRT),
                SubtitleTrack("bad_loopback", "Loopback", "ja", "http://127.0.0.1/sub.srt", SubtitleFormat.SRT),
                SubtitleTrack("good_zh", "简体中文", "zh", "https://cdn.example.com/good.srt", SubtitleFormat.SRT, isDefault = true),
            ),
        )
        // Must NOT throw despite two invalid/forbidden subtitle URLs!
        val plan = factory.plan(info)
        assertEquals(1, plan.subtitles.size)
        assertEquals("good_zh", plan.subtitles[0].track.id)

        // Default createMediaSource(plan) MUST NOT merge sidecar subtitles into ExoPlayer
        val defaultSrc = factory.createMediaSource(plan)
        assertFalse("Default createMediaSource must exclude sidecar subtitles", defaultSrc is MergingMediaSource)

        // Explicit opt-in still builds MergingMediaSource if requested
        val optInSrc = factory.createMediaSource(plan, includeSidecarSubtitles = true)
        assertTrue("Explicit includeSidecarSubtitles=true still wraps MergingMediaSource", optInSrc is MergingMediaSource)
    }

    @Test
    fun proactiveRefreshBridgesStayLiveAndNoRefreshRearmsAndFailedExternalRefetchesS1() {
        // Part A: Bridge-level test for BOTH LocalDanmakuPlaybackBridge and LocalSubtitlePlaybackBridge
        val dmTicks = AtomicInteger(0)
        val dmSeeks = CopyOnWriteArrayList<Long>()
        val dmFetchPaused = CopyOnWriteArrayList<Boolean>()
        val dmBridge = LocalDanmakuPlaybackBridge(
            object : DanmakuPlaybackSink {
                override fun setFetchPaused(paused: Boolean) { dmFetchPaused.add(paused) }
                override fun setPausedWithoutPosition() {}
                override fun updatePlaybackPosition(mediaTimeMs: Long, playing: Boolean, playbackSpeed: Float) {
                    if (playing) dmTicks.incrementAndGet()
                }
                override fun onSeek(targetMs: Long) { dmSeeks.add(targetMs) }
                override fun setScrubbing(scrubbing: Boolean) {}
            },
        )
        val subTicks = AtomicInteger(0)
        val subReadyPos = CopyOnWriteArrayList<Long>()
        val subBridge = LocalSubtitlePlaybackBridge(
            object : SubtitlePlaybackSink {
                override fun onNewItemLoading() {}
                override fun onPluginRefreshStarted() {}
                override fun onPlayerReady(resolvedStartMs: Long, actuallyPlaying: Boolean, playbackSpeed: Float) {
                    subReadyPos.add(resolvedStartMs)
                }
                override fun onPlaybackUpdate(mediaTimeMs: Long, actuallyPlaying: Boolean, buffering: Boolean, playbackSpeed: Float) {
                    if (actuallyPlaying) subTicks.incrementAndGet()
                }
                override fun onUserSeek(targetMs: Long) {}
                override fun onScrubbing(scrubbing: Boolean) {}
            },
        )

        dmBridge.onPlayerReady(30_000L, true, 1.0f)
        subBridge.onPlayerReady(30_000L, true, 1.0f)

        // During proactive refresh before onRefreshed: bridges stay un-parked so old stream keeps ticking!
        dmBridge.onPlaybackUpdate(31_000L, LocalDanmakuPlaybackBridge.PLAYBACK_STATE_READY, true, false, 1.0f)
        subBridge.onPlaybackUpdate(31_000L, LocalSubtitlePlaybackBridge.PLAYBACK_STATE_READY, true, false, 1.0f)
        assertTrue(dmTicks.get() >= 2)
        assertEquals(1, subTicks.get())
        assertFalse(dmBridge.isRefreshing)
        assertFalse(subBridge.isRefreshing)

        // If parked via onPluginRefreshStarted() and then onNoRefreshNeeded re-arms via onPlayerReady():
        dmBridge.onPluginRefreshStarted()
        subBridge.onPluginRefreshStarted()
        assertTrue(dmBridge.isRefreshing)
        assertTrue(subBridge.isRefreshing)
        val dmBefore = dmTicks.get()
        val subBefore = subTicks.get()
        dmBridge.onPlaybackUpdate(32_000L, LocalDanmakuPlaybackBridge.PLAYBACK_STATE_READY, true, false, 1.0f)
        subBridge.onPlaybackUpdate(32_000L, LocalSubtitlePlaybackBridge.PLAYBACK_STATE_READY, true, false, 1.0f)
        assertEquals(dmBefore, dmTicks.get())
        assertEquals(subBefore, subTicks.get())

        // Re-arm on onNoRefreshNeeded: both bridges leave refreshInFlight and accept subsequent ticks!
        dmBridge.onPlayerReady(32_500L, true, 1.0f)
        subBridge.onPlayerReady(32_500L, true, 1.0f)
        assertFalse(dmBridge.isRefreshing)
        assertFalse(subBridge.isRefreshing)
        dmBridge.onPlaybackUpdate(33_000L, LocalDanmakuPlaybackBridge.PLAYBACK_STATE_READY, true, false, 1.0f)
        subBridge.onPlaybackUpdate(33_000L, LocalSubtitlePlaybackBridge.PLAYBACK_STATE_READY, true, false, 1.0f)
        assertTrue(dmTicks.get() > dmBefore)
        assertTrue(subTicks.get() > subBefore)
        assertEquals(32_500L, subReadyPos.last())

        // Part B: Active EXTERNAL_FAILED track auto-refetches when bindPluginExternalSubtitles(..., preserveCache=true) runs!
        val failedLatch = CountDownLatch(1)
        val recoveredLatch = CountDownLatch(1)
        val failedSeen = AtomicBoolean(false)
        val mgr = SubtitleSessionManager(
            sidecarOpener = { _, _, _ -> null },
            onExternalTracksDiscovered = {},
            onExternalLoadFailedChanged = { trackId, failed ->
                if (trackId == "ext_zh" && failed) {
                    failedSeen.set(true)
                    failedLatch.countDown()
                } else if (trackId == "ext_zh" && !failed && failedSeen.get()) {
                    recoveredLatch.countDown()
                }
            },
            ioDispatcher = Dispatchers.IO,
        )
        try {
            val expiredSpec = ExternalSubtitleSpec(
                id = "ext_zh",
                label = "简体中文",
                language = "zh",
                formatHint = "srt",
                fileNameHint = "zh.srt",
                isDefault = true,
                origin = SubtitleTrackOrigin.EXTERNAL_PLUGIN,
                loader = { throw java.io.IOException("HTTP 403 expired") },
            )
            mgr.bindPluginExternalSubtitles(listOf(expiredSpec), preserveCache = false)
            mgr.selectTrack("ext_zh", isExternal = true, isUnsupported = false)
            assertTrue("Initial expired fetch must report EXTERNAL_FAILED", failedLatch.await(3, TimeUnit.SECONDS))

            val freshAttempts = AtomicInteger(0)
            val freshLoadedLatch = CountDownLatch(1)
            val freshSpec = expiredSpec.copy(
                loader = {
                    freshAttempts.incrementAndGet()
                    freshLoadedLatch.countDown()
                    "1\n00:00:01,000 --> 00:00:05,000\n刷新成功\n".toByteArray(StandardCharsets.UTF_8)
                },
            )
            mgr.bindPluginExternalSubtitles(listOf(freshSpec), preserveCache = true)
            assertTrue("preserveCache bind must auto-refetch active EXTERNAL_FAILED track", freshLoadedLatch.await(3, TimeUnit.SECONDS))
            assertTrue("preserveCache bind must clear failed state", recoveredLatch.await(3, TimeUnit.SECONDS))
            assertEquals(1, freshAttempts.get())
        } finally {
            mgr.close()
        }
    }

    @Test
    fun transportBufferQueuePairsCueIdAtomicallyWithPixelsS2() {
        val cap = 64
        val queue = TransportBufferQueue(cap)
        val buf1 = ByteBuffer.allocateDirect(cap)
        val buf2 = ByteBuffer.allocateDirect(cap)
        for (i in 0 until cap) {
            buf1.put(0x11.toByte())
            buf2.put(0x22.toByte())
        }
        buf1.flip()
        buf2.flip()

        assertTrue(queue.post(buf1, 101))
        assertTrue(queue.post(buf2, 102))
        val tagOut = IntArray(1)
        val polled = queue.pollForUpload(tagOut)
        assertNotNull(polled)
        assertEquals(102, tagOut[0])
        assertEquals(0x22.toByte(), polled!!.get(0))

        // Concurrent producer/consumer stress: zero pixel/tag mismatches
        val stop = AtomicBoolean(false)
        val mismatch = AtomicInteger(0)
        val polledCount = AtomicInteger(0)
        val writer = Thread {
            val src = ByteBuffer.allocateDirect(cap)
            for (tag in 1..400) {
                src.clear()
                val fill = (tag and 0x7F).toByte()
                for (k in 0 until cap) src.put(fill)
                src.flip()
                queue.post(src, tag)
            }
            stop.set(true)
        }
        writer.start()
        val rxTag = IntArray(1)
        while (!stop.get()) {
            val b = queue.pollForUpload(rxTag)
            if (b != null) {
                polledCount.incrementAndGet()
                val expectedByte = (rxTag[0] and 0x7F).toByte()
                if (b.get(0) != expectedByte || b.get(cap - 1) != expectedByte) {
                    mismatch.incrementAndGet()
                }
            }
        }
        writer.join(3000)
        val finalBuf = queue.pollForUpload(rxTag)
        if (finalBuf != null) {
            polledCount.incrementAndGet()
            val expectedByte = (rxTag[0] and 0x7F).toByte()
            if (finalBuf.get(0) != expectedByte) mismatch.incrementAndGet()
        }
        assertEquals("Zero tag/pixel mismatches allowed across concurrent posts", 0, mismatch.get())
        assertTrue(polledCount.get() > 0)
    }

    @Test
    fun subtitleSessionManagerCancelsBlockingLoaderAndReusesWebDavProbeBytesS5() {
        // Part A: Cancellation of a fake blocking suspend loader on track switch & item switch
        val startedA = CountDownLatch(1)
        val cancelledA = CountDownLatch(1)
        val loadedB = CountDownLatch(1)
        val mgr = SubtitleSessionManager(
            sidecarOpener = { _, _, _ -> null },
            onExternalTracksDiscovered = {},
            onExternalLoadFailedChanged = { trackId, failed ->
                if (trackId == "subB" && !failed) loadedB.countDown()
            },
            ioDispatcher = Dispatchers.IO,
            probeDeadlineMs = 5_000L,
            fetchDeadlineMs = 5_000L,
        )
        try {
            val specA = ExternalSubtitleSpec(
                id = "subA", label = "Slow A", language = "zh", formatHint = "srt", fileNameHint = "a.srt",
                isDefault = true, origin = SubtitleTrackOrigin.EXTERNAL_PLUGIN,
                loader = {
                    startedA.countDown()
                    try {
                        awaitCancellation()
                    } catch (ce: CancellationException) {
                        cancelledA.countDown()
                        throw ce
                    }
                },
            )
            val specB = ExternalSubtitleSpec(
                id = "subB", label = "Fast B", language = "en", formatHint = "srt", fileNameHint = "b.srt",
                isDefault = false, origin = SubtitleTrackOrigin.EXTERNAL_PLUGIN,
                loader = { "1\n00:00:01,000 --> 00:00:03,000\nFast B\n".toByteArray(StandardCharsets.UTF_8) },
            )
            mgr.bindPluginExternalSubtitles(listOf(specA, specB), preserveCache = false)
            mgr.selectTrack("subA", isExternal = true, isUnsupported = false)
            assertTrue("Blocking loader A must start", startedA.await(3, TimeUnit.SECONDS))

            // Switch to track B: must cancel blocking loader A immediately!
            mgr.selectTrack("subB", isExternal = true, isUnsupported = false)
            assertTrue("Switching track must cancel in-flight loader A", cancelledA.await(3, TimeUnit.SECONDS))
            assertTrue("Track B must load cleanly after cancelling A", loadedB.await(3, TimeUnit.SECONDS))

            // Part B: WebDAV probe reuses initialBytes on first load (1 open, NOT 2) and re-fetches on Retry!
            val openCount = AtomicInteger(0)
            val discoveredLatch = CountDownLatch(1)
            val loadedWebDavLatch = CountDownLatch(1)
            val retriedWebDavLatch = CountDownLatch(1)
            val srtBytes = "1\n00:00:01,000 --> 00:00:04,000\nWebDAV 复用测试\n".toByteArray(StandardCharsets.UTF_8)

            val webdavMgr = SubtitleSessionManager(
                sidecarOpener = { _, url, _ ->
                    if (url.endsWith(".srt")) {
                        openCount.incrementAndGet()
                        ByteArrayInputStream(srtBytes)
                    } else {
                        null
                    }
                },
                onExternalTracksDiscovered = { list ->
                    if (list.isNotEmpty()) discoveredLatch.countDown()
                },
                onExternalLoadFailedChanged = { trackId, failed ->
                    if (trackId == "sidecar|webdav=srt" && !failed) {
                        if (loadedWebDavLatch.count > 0) loadedWebDavLatch.countDown()
                        else retriedWebDavLatch.countDown()
                    }
                },
                ioDispatcher = Dispatchers.IO,
            )
            try {
                webdavMgr.probeNonPluginSidecars(Uri.parse("https://dav.example.com/movies/ep01.mkv"), emptyMap())
                assertTrue(discoveredLatch.await(3, TimeUnit.SECONDS))
                assertEquals("Probe should open .srt exactly once", 1, openCount.get())

                webdavMgr.selectTrack("sidecar|webdav=srt", isExternal = true, isUnsupported = false)
                assertTrue(loadedWebDavLatch.await(3, TimeUnit.SECONDS))
                // Small settle wait to ensure no extra async open fires
                Thread.sleep(100)
                assertEquals("First load MUST reuse probe bytes without a 2nd HTTP GET", 1, openCount.get())

                webdavMgr.retryActiveExternalTrack()
                assertTrue(retriedWebDavLatch.await(3, TimeUnit.SECONDS))
                Thread.sleep(100)
                assertEquals("Explicit Retry MUST perform a fresh HTTP GET", 2, openCount.get())
            } finally {
                webdavMgr.close()
            }
        } finally {
            mgr.close()
        }
    }

    @Test
    fun charsetDetectionHandlesBig5Gb18030AndBomlessUtf16SamplesS6() {
        val sampleBig5Text = "1\n00:00:01,000 --> 00:00:04,000\n這是繁體中文字幕，測試編碼偵測！我們現在開始吧。\n"
        val big5Charset = Charset.forName("Big5")
        val big5Bytes = sampleBig5Text.toByteArray(big5Charset)
        assertEquals("Big5 must be detected instead of GB18030", big5Charset, SubtitleParsers.detectCharset(big5Bytes))
        val big5Cues = SubtitleParsers.parse(big5Bytes, "srt", "tw.srt")
        assertEquals(1, big5Cues.size)
        assertTrue(big5Cues[0].plainText.contains("這是繁體中文字幕"))
        assertTrue(big5Cues[0].plainText.contains("測試編碼偵測"))

        val sampleGbText = "1\n00:00:01,000 --> 00:00:04,000\n这是简体中文字幕，测试编码检测！我们现在开始吧。\n"
        val gbCharset = Charset.forName("GB18030")
        val gbBytes = sampleGbText.toByteArray(gbCharset)
        assertEquals(gbCharset, SubtitleParsers.detectCharset(gbBytes))
        val gbCues = SubtitleParsers.parse(gbBytes, "srt", "cn.srt")
        assertEquals(1, gbCues.size)
        assertTrue(gbCues[0].plainText.contains("这是简体中文字幕"))

        // BOM-less UTF-16LE
        val u16Sample = "1\n00:00:02,000 --> 00:00:05,000\n无 BOM UTF-16 字幕测试\n"
        val u16LeBytes = u16Sample.toByteArray(StandardCharsets.UTF_16LE)
        assertEquals(StandardCharsets.UTF_16LE, SubtitleParsers.detectCharset(u16LeBytes))
        assertEquals("无 BOM UTF-16 字幕测试", SubtitleParsers.parse(u16LeBytes, "srt")[0].plainText)

        // BOM-less UTF-16BE
        val u16BeBytes = u16Sample.toByteArray(StandardCharsets.UTF_16BE)
        assertEquals(StandardCharsets.UTF_16BE, SubtitleParsers.detectCharset(u16BeBytes))
        assertEquals("无 BOM UTF-16 字幕测试", SubtitleParsers.parse(u16BeBytes, "srt")[0].plainText)

        // Standard UTF-8 (no BOM)
        val utf8Bytes = sampleGbText.toByteArray(StandardCharsets.UTF_8)
        assertEquals(StandardCharsets.UTF_8, SubtitleParsers.detectCharset(utf8Bytes))
    }

    @Test
    fun assDropsPositionedTopAndDrawingBeforeCapAndCombinedLinesPrefersRecentS7() {
        val ass = buildString {
            append("[Script Info]\nScriptType: v4.00+\n")
            append("[V4+ Styles]\n")
            append("Format: Name, Fontname, Fontsize, PrimaryColour, Bold, Italic, Alignment\n")
            append("Style: Default,Arial,48,&H00FFFFFF,0,0,2\n")
            append("Style: TopNote,Arial,36,&H00FFFFFF,0,0,8\n")
            append("[Events]\n")
            append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            append("Comment: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,Ignored comment\n")
            append("Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,{\\pos(320,120)}Shop Sign\n")
            append("Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,{\\move(0,0,100,100)}Moving Title\n")
            append("Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,{\\an8}Top Translator Note\n")
            append("Dialogue: 0,0:00:01.00,0:00:05.00,TopNote,,0,0,0,,Top Style Credits\n")
            append("Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,Banner;10,Scrolling Credit\n")
            append("Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,{\\p1}m 0 0 l 100 0 100 100{\\p0}\n")
            append("Dialogue: 0,0:00:02.00,0:00:05.00,Default,,0,0,0,,Real Dialogue Line\n")
        }
        val parsed = SubtitleParsers.parseAss(ass)
        assertEquals("Only real bottom dialogue must survive filtering", 1, parsed.size)
        assertEquals("Real Dialogue Line", parsed[0].plainText)

        // Cap-after-filter: 26,000 positioned sign events BEFORE real dialogue must NOT truncate dialogue!
        val heavyAss = buildString(capacity = 1_500_000) {
            append("[Events]\n")
            append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            for (i in 0 until 26_000) {
                append("Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,{\\pos(100,50)}Sign$i\n")
            }
            append("Dialogue: 0,0:10:00.00,0:10:04.00,Default,,0,0,0,,Dialogue After 26k Signs\n")
        }
        val afterHeavy = SubtitleParsers.parseAss(heavyAss)
        assertEquals(1, afterHeavy.size)
        assertEquals("Dialogue After 26k Signs", afterHeavy[0].plainText)

        // combinedLinesAt prefers most recently started lines so whole-episode credit never steals a slot!
        val idx = SubtitleTimelineIndex(
            listOf(
                SubtitleCue(0L, 1_440_000L, listOf(StyledSubtitleLine(listOf(StyledTextSpan("字幕组长期水印"))))),
                SubtitleCue(
                    300_000L, 305_000L,
                    listOf(
                        StyledSubtitleLine(listOf(StyledTextSpan("第一句中文"))),
                        StyledSubtitleLine(listOf(StyledTextSpan("First line English"))),
                    ),
                ),
                SubtitleCue(301_000L, 304_000L, listOf(StyledSubtitleLine(listOf(StyledTextSpan("第二位角色发言"))))),
            ),
        )
        val combined = idx.combinedLinesAt(302_000L).map { it.plainText }
        assertEquals(listOf("第一句中文", "First line English", "第二位角色发言"), combined)
    }

    @Test
    fun sidecarHttpFetcherAllowsSameOriginRedirectAndBlocksCrossOriginS9() {
        val server1 = MockWebServer()
        val server2 = MockWebServer()
        server1.start()
        server2.start()
        try {
            // 1. Same-origin 302 succeeds and forwards Authorization header
            server1.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/subs/actual.srt"))
            server1.enqueue(MockResponse().setResponseCode(200).setBody("1\n00:00:01,000 --> 00:00:02,000\nOK\n"))
            val stream1 = LocalPlayerXR.openSameOriginSidecarStream(
                server1.url("/movie.srt").toString(),
                mapOf("Authorization" to "Basic secret123"),
                3000,
                5000,
            )
            assertNotNull("Same-origin 302 must succeed", stream1)
            val body = stream1!!.bufferedReader().use { it.readText() }
            assertTrue(body.contains("OK"))
            val req1 = server1.takeRequest(1, TimeUnit.SECONDS)
            val req2 = server1.takeRequest(1, TimeUnit.SECONDS)
            assertEquals("Basic secret123", req1?.getHeader("Authorization"))
            assertEquals("Basic secret123", req2?.getHeader("Authorization"))
            assertEquals("/subs/actual.srt", req2?.path)

            // 2. Cross-origin 302 (different port = different origin) MUST be rejected with ZERO requests to server2!
            val crossTarget = server2.url("/steal.srt").toString()
            server1.enqueue(MockResponse().setResponseCode(302).setHeader("Location", crossTarget))
            val stream2 = LocalPlayerXR.openSameOriginSidecarStream(
                server1.url("/evil.srt").toString(),
                mapOf("Authorization" to "Basic secret123"),
                3000,
                5000,
            )
            assertNull("Cross-origin 302 must be blocked", stream2)
            assertEquals("Cross-origin target must NEVER be contacted", 0, server2.requestCount)
        } finally {
            server1.shutdown()
            server2.shutdown()
        }
    }

    @Test
    fun paletteGlUnavailableUnsupportedWordingAndLocalSidecarResolutionS8S10() {
        val pal = PaletteController()
        val bitmapUnsup = PaletteSubtitleTrack("sub:dvd", "DVD (不支持)", isBitmap = true, isUnsupported = true)
        val genericUnsup = PaletteSubtitleTrack("sub:weird", "未知 (不支持)", isBitmap = false, isUnsupported = true)
        pal.setTracks(listOf(bitmapUnsup, genericUnsup), emptyList(), defaultSubId = bitmapUnsup.id)
        pal.selectTab(XrShared.PALETTE_TAB_SUBTITLE)

        assertEquals(pal.strings.subUnsupportedReason, pal.subtitleUnsupportedMessage)
        assertTrue(pal.subtitleUnsupportedMessage!!.contains("图形字幕"))

        pal.stepRow(0, 1) // switch to non-graphic unsupported track
        assertEquals(pal.strings.subUnsupportedGenericReason, pal.subtitleUnsupportedMessage)
        assertFalse("Non-graphic unsupported track must NOT say 图形字幕", pal.subtitleUnsupportedMessage!!.contains("图形"))

        val hashBefore = pal.renderHash()
        pal.subtitleGlUnavailable = true
        assertNotEquals(hashBefore, pal.renderHash())
        assertEquals(pal.strings.subGlUnavailableReason, pal.subtitleUnsupportedMessage)
        assertFalse(pal.isRowAdjustable(XrShared.PALETTE_TAB_SUBTITLE, 0, 0))
        assertFalse(pal.isRowAdjustable(XrShared.PALETTE_TAB_SUBTITLE, 0, 2))
        assertFalse(pal.isRowAdjustable(XrShared.PALETTE_TAB_SUBTITLE, 0, 3))
        assertFalse(pal.canShowSubtitleMoreFooter)

        // S10: LocalSidecarResolver discovers same-name subtitle & danmaku XML siblings in directory
        val tmpDir = java.nio.file.Files.createTempDirectory("depth3d_sidecar_").toFile()
        try {
            val videoFile = File(tmpDir, "ep01.mkv").apply { writeBytes(byteArrayOf(0)) }
            File(tmpDir, "ep01.srt").writeText("1\n00:00:01,000 --> 00:00:02,000\nHi\n")
            File(tmpDir, "ep01.zh.ass").writeText("[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,你好\n")
            File(tmpDir, "ep01.xml").writeText("<i><d p=\"1.0,1,25,16777215,0,0,0,0\">弹幕</d></i>")
            File(tmpDir, "other.srt").writeText("ignored")

            val subs = LocalSidecarResolver.discoverSubtitlesInDirectory(videoFile)
            assertEquals(2, subs.size)
            assertEquals("ep01.srt", subs[0].displayName)
            assertNull(subs[0].languageSuffix)
            assertEquals("ep01.zh.ass", subs[1].displayName)
            assertEquals("zh", subs[1].languageSuffix)

            val ctx = org.robolectric.RuntimeEnvironment.getApplication()
            val xmlUri = LocalSidecarResolver.findSiblingDanmakuXmlUri(ctx, Uri.fromFile(videoFile))
            assertNotNull(xmlUri)
            assertTrue(xmlUri!!.endsWith("ep01.xml"))

            // Also test MediaStore content:// URI resolution for both subtitles and danmaku XML (S10)
            val testAuthority = "com.limelight.test.mediastore"
            val fakeProvider = object : android.content.ContentProvider() {
                override fun onCreate(): Boolean = true
                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): android.database.Cursor {
                    val cursor = android.database.MatrixCursor(
                        arrayOf(
                            android.provider.MediaStore.MediaColumns.DATA,
                            android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                        ),
                    )
                    cursor.addRow(arrayOf(videoFile.absolutePath, videoFile.name))
                    return cursor
                }
                override fun getType(uri: Uri): String? = "video/x-matroska"
                override fun insert(uri: Uri, values: android.content.ContentValues?): Uri? = null
                override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
                override fun update(uri: Uri, values: android.content.ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
            }
            org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(testAuthority, fakeProvider)
            val contentVideoUri = Uri.parse("content://$testAuthority/external/video/media/42")
            val contentSubs = LocalSidecarResolver.discoverSiblingSubtitles(ctx, contentVideoUri)
            assertEquals("content:// MediaStore video must discover both sibling subtitles", 2, contentSubs.size)
            assertEquals("ep01.srt", contentSubs[0].displayName)
            val contentXml = LocalSidecarResolver.findSiblingDanmakuXmlUri(ctx, contentVideoUri)
            assertNotNull("content:// MediaStore video must discover sibling danmaku XML", contentXml)
            assertTrue(contentXml!!.endsWith("ep01.xml"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun danmakuEmptyWindowStatusAndLogSanitizerD1D2() = runBlocking {
        val emptyEvents = CopyOnWriteArrayList<Boolean>()
        val failEvents = CopyOnWriteArrayList<Boolean>()
        val doneWin0 = CountDownLatch(1)
        val doneWin1 = CountDownLatch(1)
        val failWin2 = CountDownLatch(1)

        val fetcher = DanmakuWindowFetcher(
            ioDispatcher = Dispatchers.IO,
            backoffScheduleMs = longArrayOf(), // fail fast on window 2
            onWindowReady = { w, _ ->
                if (w == 0) doneWin0.countDown()
                if (w == 1) doneWin1.countDown()
            },
            onLoadStateChanged = { failed ->
                failEvents.add(failed)
                if (failed) failWin2.countDown()
            },
            onWindowEmptyChanged = { empty ->
                emptyEvents.add(empty)
            },
        )
        try {
            val src = DanmakuDataSource { fromMs, _ ->
                when ((fromMs / DanmakuWindowFetcher.WINDOW_MS).toInt()) {
                    0 -> DanmakuFetchResult.Loaded(emptyList())
                    1 -> DanmakuFetchResult.Loaded(listOf(DanmakuItem(65_000L, "有弹幕", "#FFFFFF", DanmakuMode.SCROLL)))
                    else -> throw java.io.IOException("Simulated 502 with https://secret.example/api?token=abc")
                }
            }
            fetcher.setDataSource(src, mergeDuplicates = true, maxConcurrency = 1)
            fetcher.ensureWindowsFor(10_000L)
            assertTrue(doneWin0.await(3, TimeUnit.SECONDS))
            assertTrue("Empty window must flag isCurrentWindowEmpty", fetcher.isCurrentWindowEmpty)
            assertFalse(fetcher.isLoadFailed)

            // Seek to window 1 (non-empty) clears empty flag
            fetcher.onSeek(65_000L)
            assertTrue(doneWin1.await(3, TimeUnit.SECONDS))
            assertFalse(fetcher.isCurrentWindowEmpty)

            // Seek to window 2 (fails) flags loadFailed and clears empty flag
            fetcher.onSeek(130_000L)
            assertTrue(failWin2.await(3, TimeUnit.SECONDS))
            assertTrue(fetcher.isLoadFailed)
            assertFalse(fetcher.isCurrentWindowEmpty)
        } finally {
            fetcher.close()
        }

        // PaletteController D2 empty-window state + hash change
        val pal = PaletteController(danmakuSupported = true)
        pal.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        assertFalse(pal.showDanmakuEmptyNotice)
        val hashNormal = pal.renderHash()
        pal.danmakuWindowEmpty = true
        assertTrue(pal.showDanmakuEmptyNotice)
        assertNotEquals(hashNormal, pal.renderHash())
        pal.danmakuLoadFailed = true
        assertFalse("Failure notice takes precedence over empty notice", pal.showDanmakuEmptyNotice)

        // D1 log sanitizer strips URLs, cookies, and auth tokens
        val sanitized = DiagnosticLogSanitizer.sanitizeMessageHead(
            "HTTP 403 at https://api.example.com/dm?token=secret123 Cookie: SESSDATA=xyz Authorization: Bearer tok",
        )
        assertFalse(sanitized.contains("secret123"))
        assertFalse(sanitized.contains("SESSDATA=xyz"))
        assertFalse(sanitized.contains("Bearer tok"))
        assertFalse(sanitized.contains("api.example.com"))
    }
}
