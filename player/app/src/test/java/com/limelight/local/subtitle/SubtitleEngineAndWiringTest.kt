package com.limelight.local.subtitle

import com.limelight.binding.video.XrShared
import com.limelight.local.BuiltTrackSnapshot
import com.limelight.local.GlobalPaletteSettings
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
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.SubtitleFormat
import com.limelight.local.media.SubtitleTrack
import com.limelight.local.plugin.NetworkPolicy
import com.limelight.local.plugin.PlaybackMediaSourceFactory
import com.limelight.local.plugin.PluginPermissions
import com.limelight.local.stream.MapPrefsStore
import androidx.media3.exoplayer.source.MergingMediaSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.nio.charset.Charset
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
            Dialogue: 0,0:00:01.00,0:00:04.50,Default,,0,0,0,,{\pos(320,240)\fad(100,100)\b1\c&H00D0FF&}重要台词{\b0}\N{\i1}English Line{\i0}
            Dialogue: 0,0:00:05.00,0:00:08.00,Signs,,0,0,0,,{\p1}m 0 0 l 100 0 100 100 0 100{\p0}
            Dialogue: 0,0:00:09.00,0:00:12.00,Default,,0,0,0,,{\move(10,10,50,50)\t(0,500,\fscx120)\clip(0,0,100,100)}保留正文{\unclosed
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
}
