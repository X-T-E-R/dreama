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
import com.limelight.local.LoadedPluginMedia
import com.limelight.local.LocalPlayerXR
import com.limelight.local.LocalSidecarResolver
import com.limelight.local.PaletteController
import com.limelight.local.PaletteHover
import com.limelight.local.PaletteStore
import com.limelight.local.PaletteSubtitleTrack
import com.limelight.local.PaletteTrackManager
import com.limelight.local.PluginPlayerSession
import com.limelight.local.PluginRefreshCoordinator
import com.limelight.local.RawTrackInfo
import com.limelight.local.SidecarCancelToken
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
import com.limelight.local.media.StereoHint
import com.limelight.local.media.SubtitleFormat
import com.limelight.local.media.SubtitleTrack
import com.limelight.local.plugin.DanmakuItem
import com.limelight.local.plugin.DanmakuMode
import com.limelight.local.plugin.NetworkPolicy
import com.limelight.local.plugin.PlaybackMediaSourceFactory
import com.limelight.local.plugin.PluginPermissions
import com.limelight.local.stream.MapPrefsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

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

        // Page 1 Row 2: §6.13 Subtitle depth is decoupled from danmaku float (read-only: always +0.10 deg)
        assertFalse("Subtitle depth row is decoupled read-only under §6.13", palA.isRowAdjustable(XrShared.PALETTE_TAB_SUBTITLE, 1, 2))
        assertFalse(palA.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 1, 2))
        val depthRes = palA.stepRow(2, 2)
        assertFalse(depthRes.changed)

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

        val readVideoA = PaletteStore.readVideoOverrides(videoStore, "src:videoA")
        val readVideoB = PaletteStore.readVideoOverrides(videoStore, "src:videoB")
        assertEquals(1_500L, readVideoA.subtitleOffsetMs)
        assertEquals(0L, readVideoB.subtitleOffsetMs)

        // Leaving Tab 3 resets subtitlePage back to 0; changing Tab 0 float does NOT flag subtitleStyleChanged!
        palA.selectTab(XrShared.PALETTE_TAB_3D)
        assertEquals(0, palA.subtitlePage)
        val floatRes = palA.stepRow(2, 1)
        assertTrue(floatRes.danmakuChanged)
        assertFalse("Danmaku float must stay decoupled from subtitles (§6.13)", floatRes.subtitleStyleChanged)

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
        val snap = SubtitleTextLayout.fromMedia3Cues(listOf(cueA, cueB), copyBitmaps = false)
        assertEquals(2, snap.bitmaps.size)
        assertEquals(0.20f, snap.bitmaps[0].widthFraction, 1e-4f)
        assertEquals(0.25f, snap.bitmaps[1].widthFraction, 1e-4f)
        assertEquals(0.15f, snap.bitmaps[0].positionFraction, 1e-4f)
        assertEquals(0.55f, snap.bitmaps[1].positionFraction, 1e-4f)
        // T5: main-thread extraction does NOT copy bitmaps; worker thread converts safely
        assertSame("Main-thread cue extraction must not copy bitmap", bmpA, snap.bitmaps[0].bitmap)
        val workerSnap = snap.ensureWorkerSafeBitmaps()
        assertEquals(2, workerSnap.bitmaps.size)
        assertFalse("Worker snapshot bitmap must be immutable", workerSnap.bitmaps[0].bitmap.isMutable)
        bmpA.recycle()
        bmpB.recycle()
    }

    @Test
    fun bitmapSubtitleDropsTopSignsWhenDialoguePresentAndCropsFullFrameBitmapsT5() {
        val sheetW = XrShared.SUBTITLE_TEX_W // 1440
        val sheetH = XrShared.SUBTITLE_TEX_H // 400
        val aspect16x9 = 16.0f / 9.0f

        // 1. Top sign (y=0.08) + bottom dialogue (y=0.86): MUST drop top sign so dialogue stays at 1.0x (~49 px),
        // NOT shrunk to ~0.55x (~27 px)!
        val mixed = SubtitleBitmapLayout.computePlacement(
            objects = listOf(
                BitmapCueGeometryInput(360, 65, 0.25f, 0.06f, 0.375f, 0.08f),
                BitmapCueGeometryInput(720, 65, 0.50f, 0.06f, 0.25f, 0.86f),
            ),
            sheetWidth = sheetW,
            sheetHeight = sheetH,
            bitmapScalePct = 100,
            videoAspectRatio = aspect16x9,
        )
        assertEquals("Top sign must be dropped when bottom dialogue exists", 1, mixed.size)
        assertEquals(1, mixed[0].inputIndex)
        assertTrue("Bottom dialogue must keep full native height (~49px, got ${mixed[0].height})", mixed[0].height in 47..51)

        // 2. Top-only cue (no bottom dialogue): renders at full native scale (~49 px) in subtitle band
        val topOnly = SubtitleBitmapLayout.computePlacement(
            objects = listOf(
                BitmapCueGeometryInput(360, 65, 0.25f, 0.06f, 0.375f, 0.08f),
            ),
            sheetWidth = sheetW,
            sheetHeight = sheetH,
            bitmapScalePct = 100,
            videoAspectRatio = aspect16x9,
        )
        assertEquals(1, topOnly.size)
        assertTrue("Top-only cue must render at native height (~49px, got ${topOnly[0].height})", topOnly[0].height in 47..51)

        // 3. Full-frame 16:9 bitmap with opaque dialogue pixels ONLY in bottom band (700/1920 x 70/1080):
        // cropping first keeps full ~53 px height instead of shrinking whole frame to ~0.47x!
        val fw = 960
        val fh = 540
        val fullPixels = IntArray(fw * fh)
        for (y in 465 until 500) {
            for (x in 305 until 655) {
                fullPixels[y * fw + x] = 0xFFFFFFFF.toInt()
            }
        }
        val bounds = SubtitleBitmapLayout.findOpaqueBounds(fullPixels, fw, fh)
        assertNotNull(bounds)
        assertEquals(305, bounds!![0])
        assertEquals(465, bounds[1])
        assertEquals(655, bounds[2])
        assertEquals(500, bounds[3])

        // F5: row-by-row scan uses only a single-row buffer (width ints) and yields identical bounds
        val oneRowBuf = IntArray(fw)
        val rowBounds = SubtitleBitmapLayout.findOpaqueBoundsRowByRow(width = fw, height = fh, rowBuf = oneRowBuf) { y, buf ->
            System.arraycopy(fullPixels, y * fw, buf, 0, fw)
        }
        assertNotNull(rowBounds)
        assertEquals(bounds[0], rowBounds!![0])
        assertEquals(bounds[1], rowBounds[1])
        assertEquals(bounds[2], rowBounds[2])
        assertEquals(bounds[3], rowBounds[3])

        val fullInput = BitmapCueGeometryInput(
            pixelWidth = fw,
            pixelHeight = fh,
            widthFraction = 1.0f,
            heightFraction = 1.0f,
            positionFraction = 0.0f,
            lineFraction = 0.0f,
        )
        assertTrue(SubtitleBitmapLayout.shouldCropTransparentPadding(fullInput))
        val cropped = SubtitleBitmapLayout.adjustGeometryForCrop(fullInput, bounds[0], bounds[1], bounds[2], bounds[3])
        assertEquals(350f / 960f, cropped.widthFraction, 1e-4f)
        assertEquals(35f / 540f, cropped.heightFraction, 1e-4f)
        assertEquals(465f / 540f, cropped.lineFraction, 1e-4f)

        val placedFull = SubtitleBitmapLayout.computePlacement(
            listOf(cropped), sheetW, sheetH, 100, aspect16x9,
        )
        assertEquals(1, placedFull.size)
        // 35/540 * 810 = 52.5 px (exact 1.5x of 35px native, NOT ~24 px 0.47x!)
        assertTrue("Cropped full-frame bitmap must render at native height (~52px, got ${placedFull[0].height})", placedFull[0].height in 50..56)

        // End-to-end rasterizer check on an Android full-frame ARGB_8888 Bitmap
        val fullBmp = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        fullBmp.setPixels(fullPixels, 0, fw, 0, 0, fw, fh)
        val rasterizer = SubtitleRasterizer()
        try {
            val outBuf = rasterizer.rasterizeBitmaps(
                cueBitmaps = listOf(
                    BitmapCueObject(
                        bitmap = fullBmp,
                        widthFraction = 1.0f,
                        heightFraction = 1.0f,
                        positionFraction = 0.0f,
                        lineFraction = 0.0f,
                    ),
                ),
                settings = SubtitleSettings(bitmapScalePct = 100),
                videoAspectRatio = aspect16x9,
            )
            assertEquals(sheetW * sheetH * 4, outBuf.remaining())
        } finally {
            rasterizer.release()
            fullBmp.recycle()
        }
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
    fun pluginRefreshCoordinatorPreservesLivePositionBacksOffOnProactiveFailAndOrdersBridgesS1T3T4T9() {
        // Real PluginRefreshCoordinator wired directly to real LocalDanmakuPlaybackBridge & LocalSubtitlePlaybackBridge (T9)
        val dmTicks = AtomicInteger(0)
        val subTicks = AtomicInteger(0)
        val orderLog = ArrayList<String>()
        val dmBridge = LocalDanmakuPlaybackBridge(
            object : DanmakuPlaybackSink {
                override fun setFetchPaused(paused: Boolean) {}
                override fun setPausedWithoutPosition() {}
                override fun updatePlaybackPosition(mediaTimeMs: Long, playing: Boolean, playbackSpeed: Float) {
                    if (playing) dmTicks.incrementAndGet()
                }
                override fun onSeek(targetMs: Long) {}
                override fun setScrubbing(scrubbing: Boolean) {}
            },
        )
        val subBridge = LocalSubtitlePlaybackBridge(
            object : SubtitlePlaybackSink {
                override fun onNewItemLoading() {}
                override fun onPluginRefreshStarted() {}
                override fun onPlayerReady(resolvedStartMs: Long, actuallyPlaying: Boolean, playbackSpeed: Float) {}
                override fun onPlaybackUpdate(mediaTimeMs: Long, actuallyPlaying: Boolean, buffering: Boolean, playbackSpeed: Float) {
                    if (actuallyPlaying) subTicks.incrementAndGet()
                }
                override fun onUserSeek(targetMs: Long) {}
                override fun onScrubbing(scrubbing: Boolean) {}
            },
        )
        dmBridge.onPlayerReady(100_000L, true, 1.0f)
        subBridge.onPlayerReady(100_000L, true, 1.0f)

        val nowMs = AtomicLong(1_000_000L)
        val livePosMs = AtomicLong(100_000L)
        val proactiveShouldRun = AtomicBoolean(true)
        var pendingCallback: PluginPlayerSession.RefreshCallback? = null
        var pendingResumeArg = -1L
        var appliedStartMs = -1L
        val reactiveFailures = ArrayList<Throwable>()

        val dummyPolicy = NetworkPolicy(
            permissions = PluginPermissions(hosts = listOf("cdn.example.com"), lan = false),
            dnsResolver = { listOf(InetAddress.getByName("93.184.216.34")) },
        )
        val dummyFactory = PlaybackMediaSourceFactory(networkPolicy = dummyPolicy)
        val dummyExoSrc = dummyFactory.createMediaSource(PlaybackInfo(url = "https://cdn.example.com/v.mp4"))

        val coordinator = PluginRefreshCoordinator(
            host = object : PluginRefreshCoordinator.Host {
                override fun isDestroyedOrFinishing(): Boolean = false
                override fun isReady(): Boolean = true
                override fun isErrored(): Boolean = false
                override fun currentPositionMs(): Long = livePosMs.get()
                override fun computeResumePositionMs(): Long = livePosMs.get()
                override fun shouldProactiveRefresh(): Boolean = proactiveShouldRun.get()
                override fun canAttemptReactiveRefresh(httpCode: Int?): Boolean = httpCode == 403
                override fun requestRefreshAsync(
                    resumePosMs: Long,
                    httpCode: Int?,
                    callback: PluginPlayerSession.RefreshCallback,
                ) {
                    pendingResumeArg = resumePosMs
                    pendingCallback = callback
                    orderLog.add("request(http=$httpCode,arg=$resumePosMs)")
                }
                override fun onBridgesRefreshStarted() {
                    orderLog.add("bridges.refreshStarted")
                    dmBridge.onPluginRefreshStarted()
                    subBridge.onPluginRefreshStarted()
                }
                override fun showRefreshingNotice() {
                    orderLog.add("notice.refreshing")
                }
                override fun onRefreshedMediaReady(media: LoadedPluginMedia, effectiveStartMs: Long) {
                    appliedStartMs = effectiveStartMs
                    orderLog.add("media.apply(start=$effectiveStartMs)")
                }
                override fun onReactiveFailure(error: Throwable) {
                    reactiveFailures.add(error)
                    orderLog.add("reactive.failure")
                }
            },
            clockMs = { nowMs.get() },
            proactiveBackoffMs = longArrayOf(5_000L, 15_000L, 30_000L),
        )

        // 1. Proactive refresh starts at 100s -> bridges MUST stay live while fetching!
        assertTrue(coordinator.maybeTriggerProactiveRefresh())
        assertTrue(coordinator.isRefreshInFlight)
        assertEquals(100_000L, pendingResumeArg)
        assertFalse("Danmaku bridge must NOT park before proactive onRefreshed", dmBridge.isRefreshing)
        assertFalse("Subtitle bridge must NOT park before proactive onRefreshed", subBridge.isRefreshing)

        // Stream advances 100s -> 104.5s while refresh is in flight; both bridges keep ticking!
        val dmBefore = dmTicks.get()
        val subBefore = subTicks.get()
        livePosMs.set(104_500L)
        dmBridge.onPlaybackUpdate(104_500L, LocalDanmakuPlaybackBridge.PLAYBACK_STATE_READY, true, false, 1.0f)
        subBridge.onPlaybackUpdate(104_500L, LocalSubtitlePlaybackBridge.PLAYBACK_STATE_READY, true, false, 1.0f)
        assertTrue(dmTicks.get() > dmBefore)
        assertTrue(subTicks.get() > subBefore)

        // 2. T3 + T9: proactive onRefreshed arrives with STALE resumePositionMs=100_000L ->
        // coordinator MUST use LIVE 104_500L (no 4.5s rewind!) AND park bridges strictly BEFORE media.apply!
        pendingCallback!!.onRefreshed(
            LoadedPluginMedia(
                mediaSource = dummyExoSrc,
                resumePositionMs = 100_000L, // stale refresh-start position
                durationMs = 600_000L,
                isLive = false,
                subtitleCount = 0,
                stereoHint = StereoHint.MONO,
                selectedQualityId = null,
                sessionId = "s2",
                sourceName = "TestPlugin",
            ),
        )
        assertFalse(coordinator.isRefreshInFlight)
        assertEquals("Proactive refresh MUST resume at LIVE position, not stale start", 104_500L, appliedStartMs)
        assertTrue("Danmaku bridge must be parked right before setMediaSource", dmBridge.isRefreshing)
        assertTrue("Subtitle bridge must be parked right before setMediaSource", subBridge.isRefreshing)
        assertEquals(
            listOf("request(http=null,arg=100000)", "bridges.refreshStarted", "notice.refreshing", "media.apply(start=104500)"),
            orderLog,
        )

        // Player finishes preparing refreshed source -> re-arms both bridges
        dmBridge.onPlayerReady(104_500L, true, 1.0f)
        subBridge.onPlayerReady(104_500L, true, 1.0f)
        assertFalse(dmBridge.isRefreshing)
        assertFalse(subBridge.isRefreshing)

        // 3. T4: Proactive refresh FAILURE must NEVER kill the healthy playing stream;
        // it logs, backs off (5s, then 15s), and retries after backoff!
        orderLog.clear()
        livePosMs.set(200_000L)
        assertTrue(coordinator.maybeTriggerProactiveRefresh())
        pendingCallback!!.onFailed(IOException("transient 502"))
        assertFalse(coordinator.isRefreshInFlight)
        assertTrue("Proactive failure must NOT trigger handlePlaybackFailure", reactiveFailures.isEmpty())
        assertFalse("Bridges remain live after proactive failure", dmBridge.isRefreshing)
        assertFalse("Bridges remain live after proactive failure", subBridge.isRefreshing)
        assertEquals(1, coordinator.proactiveFailureCount)

        // Inside 5s backoff window -> does NOT spin-retry
        nowMs.addAndGet(4_000L)
        assertFalse(coordinator.maybeTriggerProactiveRefresh())
        // Past 5s backoff -> retries and handles 2nd failure with 15s backoff
        nowMs.addAndGet(1_500L)
        assertTrue(coordinator.maybeTriggerProactiveRefresh())
        pendingCallback!!.onFailed(IOException("transient 503"))
        assertEquals(2, coordinator.proactiveFailureCount)
        assertTrue(reactiveFailures.isEmpty())
        nowMs.addAndGet(14_000L)
        assertFalse(coordinator.maybeTriggerProactiveRefresh())
        nowMs.addAndGet(1_500L)
        assertTrue(coordinator.maybeTriggerProactiveRefresh())
        // Proactive onNoRefreshNeeded leaves bridges live & clears in-flight
        pendingCallback!!.onNoRefreshNeeded()
        assertFalse(coordinator.isRefreshInFlight)
        assertFalse(dmBridge.isRefreshing)
        assertTrue(reactiveFailures.isEmpty())

        // 4. Reactive refresh (HTTP 403): parks bridges IMMEDIATELY and routes failure to onReactiveFailure!
        orderLog.clear()
        val fatalErr = IOException("HTTP 403")
        assertTrue(coordinator.tryTriggerReactiveRefresh(403, fatalErr))
        assertTrue("Reactive refresh parks danmaku bridge immediately", dmBridge.isRefreshing)
        assertTrue("Reactive refresh parks subtitle bridge immediately", subBridge.isRefreshing)
        assertEquals(listOf("bridges.refreshStarted", "notice.refreshing", "request(http=403,arg=200000)"), orderLog)
        pendingCallback!!.onFailed(IOException("refresh 403 failed"))
        assertEquals(1, reactiveFailures.size)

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
                loader = { throw IOException("HTTP 403 expired") },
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
    fun subtitleSessionManagerInterruptsRealBlockedSocketsEnforcesSlowDripDeadlineAndKeepsPartialProbeT1() {
        val server = MockWebServer()
        val srtBody = "1\n00:00:01,000 --> 00:00:04,000\n部分探测保留\n"
        val vttBody = "WEBVTT\n\n00:00:01.000 --> 00:00:04.000\nSecond partial track\n"
        val slowBody = buildString {
            append("1\n00:00:01,000 --> 00:00:05,000\n")
            repeat(600) { append("A") }
            append("\n")
        }
        val requestStalledSeen = CountDownLatch(1)
        val srtGetCount = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/movies/ep01.srt" -> {
                    srtGetCount.incrementAndGet()
                    MockResponse().setResponseCode(200).setBody(srtBody)
                }
                "/movies/ep01.ass" -> MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                "/movies/ep01.ssa" -> MockResponse()
                    .setResponseCode(200)
                    .setBody(slowBody)
                    .throttleBody(4, 150, TimeUnit.MILLISECONDS)
                "/movies/ep01.vtt" -> MockResponse().setResponseCode(200).setBody(vttBody)
                "/slow-drip.srt" -> MockResponse()
                    .setResponseCode(200)
                    .setBody(slowBody)
                    .throttleBody(4, 150, TimeUnit.MILLISECONDS)
                "/stalled-track.srt" -> {
                    requestStalledSeen.countDown()
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                }
                "/fast-track.srt" -> MockResponse().setResponseCode(200).setBody("1\n00:00:01,000 --> 00:00:02,000\nFast B\n")
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val realCancelableOpener = CancelableSidecarSubtitleStreamOpener { _, url, hdrs, token ->
                LocalPlayerXR.openSidecarHttpStream(url, hdrs, 5_000, 5_000, token)
            }

            // Part A: Probe where .srt succeeds, .ass stalls (NO_RESPONSE -> hits 350ms connect deadline),
            // .ssa is 404, .vtt succeeds -> MUST keep partial results [.srt, .vtt] AND reuse .srt bytes on 1st load!
            val discoveredRef = CopyOnWriteArrayList<ExternalSubtitleDescriptor>()
            val discoveredLatch = CountDownLatch(1)
            val loadedSrtLatch = CountDownLatch(1)
            val retriedSrtLatch = CountDownLatch(1)
            val probeMgr = SubtitleSessionManager(
                sidecarOpener = realCancelableOpener,
                onExternalTracksDiscovered = { list ->
                    if (list.isNotEmpty()) {
                        discoveredRef.clear()
                        discoveredRef.addAll(list)
                        discoveredLatch.countDown()
                    }
                },
                onExternalLoadFailedChanged = { trackId, failed ->
                    if (trackId == "sidecar|webdav=srt" && !failed) {
                        if (loadedSrtLatch.count > 0) loadedSrtLatch.countDown()
                        else retriedSrtLatch.countDown()
                    }
                },
                ioDispatcher = Dispatchers.IO,
                probeConnectDeadlineMs = 350L,
                bodyReadDeadlineMs = 450L,
            )
            try {
                val probeT0 = System.nanoTime()
                probeMgr.probeNonPluginSidecars(Uri.parse(server.url("/movies/ep01.mkv").toString()), emptyMap())
                // F4: generous 10s latch for CI scheduler jitter; assert actual deadline timing separately
                assertTrue("Probe with one stalled candidate must still publish partial results", discoveredLatch.await(10, TimeUnit.SECONDS))
                val probeElapsedMs = (System.nanoTime() - probeT0) / 1_000_000L
                assertTrue("Stalled probe candidates must finish well below 5s socket timeout (got ${probeElapsedMs}ms)", probeElapsedMs < 4_500L)
                val ids = discoveredRef.map { it.id }
                assertEquals(listOf("sidecar|webdav=srt", "sidecar|webdav=vtt"), ids)
                assertEquals("Probe should GET .srt once", 1, srtGetCount.get())

                probeMgr.selectTrack("sidecar|webdav=srt", isExternal = true, isUnsupported = false)
                assertTrue(loadedSrtLatch.await(10, TimeUnit.SECONDS))
                Thread.sleep(100)
                assertEquals("First load must reuse prefetched probe bytes (1 GET)", 1, srtGetCount.get())

                probeMgr.retryActiveExternalTrack()
                assertTrue(retriedSrtLatch.await(10, TimeUnit.SECONDS))
                Thread.sleep(100)
                assertEquals("Explicit Retry must perform a fresh GET", 2, srtGetCount.get())
            } finally {
                probeMgr.close()
            }

            // Part B: Real slow-drip HTTP server (2 bytes / 200ms) hits total bodyReadDeadlineMs (450ms) cleanly!
            val slowFailedLatch = CountDownLatch(1)
            val slowMgr = SubtitleSessionManager(
                sidecarOpener = realCancelableOpener,
                onExternalTracksDiscovered = {},
                onExternalLoadFailedChanged = { trackId, failed ->
                    if (trackId == "slow_sub" && failed) slowFailedLatch.countDown()
                },
                ioDispatcher = Dispatchers.IO,
                probeConnectDeadlineMs = 1_000L,
                bodyReadDeadlineMs = 450L,
            )
            try {
                val slowUrl = server.url("/slow-drip.srt").toString()
                val slowSpec = ExternalSubtitleSpec(
                    id = "slow_sub", label = "Slow Drip", language = "en", formatHint = "srt", fileNameHint = "slow.srt",
                    isDefault = true, origin = SubtitleTrackOrigin.EXTERNAL_SIDECAR,
                    loader = {
                        val token = kotlinx.coroutines.currentCoroutineContext()[SidecarCancelElement]?.token
                            ?: SidecarCancelToken()
                        val stream = LocalPlayerXR.openSidecarHttpStream(slowUrl, emptyMap(), 5_000, 5_000, token)
                            ?: throw IOException("null stream")
                        stream.use { it.readBytes() }
                    },
                )
                slowMgr.bindPluginExternalSubtitles(listOf(slowSpec), preserveCache = false)
                val t0 = System.nanoTime()
                slowMgr.selectTrack("slow_sub", isExternal = true, isUnsupported = false)
                assertTrue("Slow-drip real socket must fail at bodyReadDeadlineMs", slowFailedLatch.await(10, TimeUnit.SECONDS))
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                assertTrue("Slow-drip must abort promptly (< 4000ms, got ${elapsedMs}ms)", elapsedMs < 4_000L)
            } finally {
                slowMgr.close()
            }

            // Part C: Real blocked socket read (NO_RESPONSE) unblocks IMMEDIATELY when switching tracks!
            val loadedFastLatch = CountDownLatch(1)
            val stalledUnblockedLatch = CountDownLatch(1)
            val cancelMgr = SubtitleSessionManager(
                sidecarOpener = realCancelableOpener,
                onExternalTracksDiscovered = {},
                onExternalLoadFailedChanged = { trackId, failed ->
                    if (trackId == "fast_b" && !failed) loadedFastLatch.countDown()
                },
                ioDispatcher = Dispatchers.IO,
                probeConnectDeadlineMs = 10_000L,
                bodyReadDeadlineMs = 10_000L,
            )
            try {
                val stalledUrl = server.url("/stalled-track.srt").toString()
                val fastUrl = server.url("/fast-track.srt").toString()
                val specA = ExternalSubtitleSpec(
                    id = "stalled_a", label = "Stalled A", language = "zh", formatHint = "srt", fileNameHint = "a.srt",
                    isDefault = true, origin = SubtitleTrackOrigin.EXTERNAL_SIDECAR,
                    loader = {
                        val token = kotlinx.coroutines.currentCoroutineContext()[SidecarCancelElement]?.token
                            ?: SidecarCancelToken()
                        try {
                            val s = LocalPlayerXR.openSidecarHttpStream(stalledUrl, emptyMap(), 10_000, 10_000, token)
                                ?: throw IOException("null")
                            s.use { it.readBytes() }
                        } finally {
                            stalledUnblockedLatch.countDown()
                        }
                    },
                )
                val specB = ExternalSubtitleSpec(
                    id = "fast_b", label = "Fast B", language = "en", formatHint = "srt", fileNameHint = "b.srt",
                    isDefault = false, origin = SubtitleTrackOrigin.EXTERNAL_SIDECAR,
                    loader = {
                        val token = kotlinx.coroutines.currentCoroutineContext()[SidecarCancelElement]?.token
                            ?: SidecarCancelToken()
                        val s = LocalPlayerXR.openSidecarHttpStream(fastUrl, emptyMap(), 5_000, 5_000, token)
                            ?: throw IOException("null")
                        s.use { it.readBytes() }
                    },
                )
                cancelMgr.bindPluginExternalSubtitles(listOf(specA, specB), preserveCache = false)
                cancelMgr.selectTrack("stalled_a", isExternal = true, isUnsupported = false)
                assertTrue("Real TCP request must reach stalled server", requestStalledSeen.await(10, TimeUnit.SECONDS))

                val swT0 = System.nanoTime()
                cancelMgr.selectTrack("fast_b", isExternal = true, isUnsupported = false)
                assertTrue("Blocked socket on track A must disconnect immediately on cancel", stalledUnblockedLatch.await(10, TimeUnit.SECONDS))
                assertTrue("Track B must load cleanly right after cancelling stalled socket", loadedFastLatch.await(10, TimeUnit.SECONDS))
                val swElapsedMs = (System.nanoTime() - swT0) / 1_000_000L
                assertTrue("Switch + socket disconnect must finish well below 10s readTimeout (got ${swElapsedMs}ms)", swElapsedMs < 4_500L)
            } finally {
                cancelMgr.close()
            }

            // Part D (F6): If loader completes normally right as deadline fires, it must NOT be treated as timed out!
            val normalReturnLatch = CountDownLatch(1)
            val normalReturnFailed = AtomicBoolean(false)
            val f6Mgr = SubtitleSessionManager(
                sidecarOpener = realCancelableOpener,
                onExternalTracksDiscovered = {},
                onExternalLoadFailedChanged = { trackId, failed ->
                    if (trackId == "race_ok") {
                        normalReturnFailed.set(failed)
                        normalReturnLatch.countDown()
                    }
                },
                ioDispatcher = Dispatchers.IO,
                probeConnectDeadlineMs = 1_000L,
                bodyReadDeadlineMs = 60L,
            )
            try {
                val raceSpec = ExternalSubtitleSpec(
                    id = "race_ok", label = "Race OK", language = "en", formatHint = "srt", fileNameHint = "ok.srt",
                    isDefault = true, origin = SubtitleTrackOrigin.EXTERNAL_SIDECAR,
                    loader = {
                        // Sleep past the 60ms timer WITHOUT throwing, then return valid bytes
                        try { Thread.sleep(110L) } catch (_: InterruptedException) {}
                        "1\n00:00:01,000 --> 00:00:03,000\nCompleted normally\n".toByteArray(StandardCharsets.UTF_8)
                    },
                )
                f6Mgr.bindPluginExternalSubtitles(listOf(raceSpec), preserveCache = false)
                f6Mgr.selectTrack("race_ok", isExternal = true, isUnsupported = false)
                assertTrue("F6 loader must finish", normalReturnLatch.await(10, TimeUnit.SECONDS))
                assertFalse("F6: normal return must NOT be converted to SidecarDeadlineException", normalReturnFailed.get())
            } finally {
                f6Mgr.close()
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun charsetDetectionMultiParagraphGbkBig5AndUtf8WithStrayInvalidByteT7() {
        // 1. Multi-paragraph Big5 heavily loaded with shared Simp/Trad characters (里/后/器/得/相/信/希/望/感/化/理/解/助/保)
        val big5MultiPara = """
            1
            00:00:01,000 --> 00:00:04,000
            在這個城市里，我們相信希望的力量，也理解彼此的感受與保護。

            2
            00:00:05,000 --> 00:00:09,000
            這台機器后來變得很穩定，大家都很感謝幫忙協助的朋友們。

            3
            00:00:10,000 --> 00:00:14,000
            無論時間怎麼變化，請記得回來這里看看我們，這對每個人都很重要。

            4
            00:00:15,000 --> 00:00:19,000
            這是繁體中文字幕測試，確保不會被誤判成簡體編碼！
        """.trimIndent()
        val big5Charset = Charset.forName("Big5")
        val big5Bytes = big5MultiPara.toByteArray(big5Charset)
        assertEquals("Multi-paragraph Big5 with shared chars must detect Big5", big5Charset, SubtitleParsers.detectCharset(big5Bytes))
        val big5Cues = SubtitleParsers.parse(big5Bytes, "srt", "tw.srt")
        assertEquals(4, big5Cues.size)
        assertTrue(big5Cues[0].plainText.contains("相信希望的力量"))
        assertTrue(big5Cues[3].plainText.contains("繁體中文字幕測試"))

        // 2. Multi-paragraph GBK / GB18030
        val gbkMultiPara = """
            1
            00:00:01,000 --> 00:00:04,000
            在这个城市里，我们相信希望的力量，也理解彼此的感受和保护。

            2
            00:00:05,000 --> 00:00:09,000
            这台机器后来变得很稳定，大家都很感谢帮忙协助的朋友们。

            3
            00:00:10,000 --> 00:00:14,000
            无论时间怎么变化，请记得回来这里看看我们，这对每个人都很重要。

            4
            00:00:15,000 --> 00:00:19,000
            这是简体中文字幕测试，确保 legacy GBK 文件正常解码！
        """.trimIndent()
        val gbCharset = Charset.forName("GB18030")
        val gbkBytes = gbkMultiPara.toByteArray(Charset.forName("GBK"))
        assertEquals(gbCharset, SubtitleParsers.detectCharset(gbkBytes))
        val gbCues = SubtitleParsers.parse(gbkBytes, "srt", "cn.srt")
        assertEquals(4, gbCues.size)
        assertTrue(gbCues[0].plainText.contains("我们相信希望的力量"))
        assertTrue(gbCues[3].plainText.contains("这是简体中文字幕测试"))

        // 3. T7: Multi-paragraph UTF-8 with ONE stray invalid byte (0xFF) MUST still decode as UTF-8
        // (with U+FFFD replacement on the stray byte), NEVER falling back to GB18030 mojibake!
        val utf8Part1 = "1\n00:00:01,000 --> 00:00:04,000\n第一段正常中文对话，绝对不能变成乱码。\n\n2\n00:00:05,000 --> 00:00:08,000\n第二段包含一个坏字节"
            .toByteArray(StandardCharsets.UTF_8)
        val utf8Part2 = "继续正常显示。\n\n3\n00:00:09,000 --> 00:00:12,000\n第三段完整保留所有汉字与标点符号。\n"
            .toByteArray(StandardCharsets.UTF_8)
        val utf8WithBadByte = utf8Part1 + byteArrayOf(0xFF.toByte()) + utf8Part2
        assertEquals("UTF-8 with 1 stray invalid byte must stay UTF-8", StandardCharsets.UTF_8, SubtitleParsers.detectCharset(utf8WithBadByte))
        val utf8Cues = SubtitleParsers.parse(utf8WithBadByte, "srt", "corrupt_one_byte.srt")
        assertEquals(3, utf8Cues.size)
        assertEquals("第一段正常中文对话，绝对不能变成乱码。", utf8Cues[0].plainText.replace("\n", ""))
        assertTrue(utf8Cues[1].plainText.replace("\n", "").contains("第二段包含一个坏字节"))
        assertTrue(utf8Cues[1].plainText.replace("\n", "").contains("继续正常显示。"))
        assertEquals("第三段完整保留所有汉字与标点符号。", utf8Cues[2].plainText.replace("\n", ""))

        // 4. BOM-less UTF-16LE & UTF-16BE
        val u16Sample = "1\n00:00:02,000 --> 00:00:05,000\n无 BOM UTF-16 字幕测试\n"
        assertEquals(StandardCharsets.UTF_16LE, SubtitleParsers.detectCharset(u16Sample.toByteArray(StandardCharsets.UTF_16LE)))
        assertEquals("无 BOM UTF-16 字幕测试", SubtitleParsers.parse(u16Sample.toByteArray(StandardCharsets.UTF_16LE), "srt")[0].plainText)
        assertEquals(StandardCharsets.UTF_16BE, SubtitleParsers.detectCharset(u16Sample.toByteArray(StandardCharsets.UTF_16BE)))
        assertEquals("无 BOM UTF-16 字幕测试", SubtitleParsers.parse(u16Sample.toByteArray(StandardCharsets.UTF_16BE), "srt")[0].plainText)
    }

    @Test
    fun assKeepsTopAndPlainPositionedDialogueDropsTypesetSignsAndKeepsLateDialogueAfterKaraokeN2() {
        val ass = buildString {
            append("[Script Info]\nScriptType: v4.00+\n")
            append("[V4+ Styles]\n")
            append("Format: Name, Fontname, Fontsize, PrimaryColour, Bold, Italic, Alignment\n")
            append("Style: Default,Arial,48,&H00FFFFFF,0,0,2\n")
            append("Style: TopDialog,Arial,42,&H00FFFFFF,0,0,8\n")
            append("Style: Notes,Arial,36,&H00DDDDDD,0,0,2\n")
            append("Style: TopCredits,Arial,32,&H00CCCCCC,0,0,8\n")
            append("Style: Signs,Impact,60,&H0000FFFF,1,0,2\n")
            append("[Events]\n")
            append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            append("Comment: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,Ignored comment\n")
            // Dominant dialogue lines (4 plain events)
            append("Dialogue: 0,0:00:02.00,0:00:05.00,Default,,0,0,0,,第一句标准对白\n")
            append("Dialogue: 0,0:00:06.00,0:00:09.00,Default,,0,0,0,,第二句标准对白\n")
            append("Dialogue: 0,0:00:10.00,0:00:13.00,Default,,0,0,0,,第三句标准对白\n")
            append("Dialogue: 0,0:00:22.00,0:00:25.00,Default,,0,0,0,,第四句标准对白\n")
            // N2 + F1: {\an8} on dominant style (5 plain events) & near-peer bilingual top track
            // (>= 50% of dominant -> 3 of 5 = 60%) MUST BE KEPT as TOP
            append("Dialogue: 0,0:00:02.00,0:00:05.00,Default,,0,0,0,,{\\an8}顶部双语对白\n")
            append("Dialogue: 0,0:00:14.00,0:00:17.00,TopDialog,,0,0,0,,顶部样式正常对白1\n")
            append("Dialogue: 0,0:00:26.00,0:00:29.00,TopDialog,,0,0,0,,顶部样式正常对白2\n")
            append("Dialogue: 0,0:00:30.00,0:00:33.00,TopDialog,,0,0,0,,顶部样式正常对白3\n")
            // F1: Non-dominant top-aligned plain lines (< 50% of dominant: 2/5 = 40% & 1/5 = 20%) MUST be SIGN & dropped!
            append("Dialogue: 0,0:00:02.00,0:00:05.00,Notes,,0,0,0,,{\\an8}译注：东京铁塔\n")
            append("Dialogue: 0,0:00:06.00,0:00:09.00,Notes,,0,0,0,,{\\an8}译注：浅草寺\n")
            append("Dialogue: 0,0:00:02.00,0:00:05.00,TopCredits,,0,0,0,,翻译：字幕组\n")
            append("Dialogue: 0,0:00:02.00,0:00:05.00,Signs,,0,0,0,,{\\an8}纯文字顶牌\n")
            // N2: plain \pos speaker placement in dominant style (no typesetting markers) MUST BE KEPT (POSITIONED)
            append("Dialogue: 0,0:00:18.00,0:00:21.00,Default,,0,0,0,,{\\pos(640,920)}角色定位台词\n")
            // N2: Typeset signs MUST BE DROPPED
            append("Dialogue: 0,0:00:02.00,0:00:05.00,Default,,0,0,0,,{\\pos(320,120)\\fs72\\frz12}霓虹招牌\n")
            append("Dialogue: 0,0:00:02.00,0:00:05.00,Default,,0,0,0,,{\\pos(320,120)\\blur3}柔边路标\n")
            append("Dialogue: 0,0:00:02.00,0:00:05.00,Signs,,0,0,0,,{\\pos(200,100)}非主样式牌匾\n")
            append("Dialogue: 0,0:00:02.00,0:00:05.00,Default,,0,0,0,,{\\move(0,0,100,100)}移动片头\n")
            append("Dialogue: 0,0:00:02.00,0:00:05.00,Default,,0,0,0,Banner;10,滚动制作名单\n")
            append("Dialogue: 0,0:00:02.00,0:00:05.00,Default,,0,0,0,,{\\p1}m 0 0 l 100 0 100 100{\\p0}\n")
            append("Dialogue: 0,0:00:02.00,0:00:20.00,Default,,0,0,0,,{\\fad(600,600)}长淡入淡出标题\n")
        }
        val parsed = SubtitleParsers.parseAss(ass)
        val byText = parsed.associateBy { it.plainText }
        assertTrue("{\\an8} dialogue on dominant style MUST be kept", byText.containsKey("顶部双语对白"))
        assertEquals(SubtitleCueCategory.TOP, byText["顶部双语对白"]!!.category)
        assertTrue("Near-peer bilingual top track MUST be kept", byText.containsKey("顶部样式正常对白1"))
        assertEquals(SubtitleCueCategory.TOP, byText["顶部样式正常对白1"]!!.category)
        assertTrue("Near-peer bilingual top track 2 MUST be kept", byText.containsKey("顶部样式正常对白2"))
        assertEquals(SubtitleCueCategory.TOP, byText["顶部样式正常对白2"]!!.category)
        assertTrue("Near-peer bilingual top track 3 MUST be kept", byText.containsKey("顶部样式正常对白3"))
        assertEquals(SubtitleCueCategory.TOP, byText["顶部样式正常对白3"]!!.category)
        assertTrue("Dominant-style plain \\pos dialogue MUST be kept", byText.containsKey("角色定位台词"))
        assertEquals(SubtitleCueCategory.POSITIONED, byText["角色定位台词"]!!.category)
        assertEquals(SubtitleCueCategory.DIALOGUE, byText["第一句标准对白"]!!.category)

        // Plain non-dominant top-aligned Notes / Credits / Signs are tagged TOP_NOTE:
        // omitted in INSIDE mode (combinedLinesAt), included & normalized in BELOW mode!
        assertEquals(SubtitleCueCategory.TOP_NOTE, byText["译注：东京铁塔"]?.category)
        assertEquals(SubtitleCueCategory.TOP_NOTE, byText["译注：浅草寺"]?.category)
        assertEquals(SubtitleCueCategory.TOP_NOTE, byText["翻译：字幕组"]?.category)
        assertEquals(SubtitleCueCategory.TOP_NOTE, byText["纯文字顶牌"]?.category)
        val parsedIdx = SubtitleTimelineIndex(parsed)
        val insideAt3s = parsedIdx.combinedLinesAt(3_000L).map { it.plainText }
        assertFalse("INSIDE mode omits TOP_NOTE", insideAt3s.contains("译注：东京铁塔"))
        assertFalse("INSIDE mode omits TOP_NOTE credits", insideAt3s.contains("翻译：字幕组"))
        val belowAt3s = parsedIdx.combinedCueBlockAt(3_000L, includeTopNotes = true).first.map { it.plainText }
        assertTrue("BELOW mode stacks dialogue + TOP_NOTE up to 3 lines", belowAt3s.size <= 3 && belowAt3s.isNotEmpty())

        // All typeset signs must be dropped!
        assertFalse(byText.containsKey("霓虹招牌"))
        assertFalse(byText.containsKey("柔边路标"))
        assertFalse(byText.containsKey("非主样式牌匾"))
        assertFalse(byText.containsKey("移动片头"))
        assertFalse(byText.containsKey("滚动制作名单"))
        assertFalse(byText.containsKey("长淡入淡出标题"))
        assertEquals(13, parsed.size)

        // N2: Karaoke-heavy file (26,000 karaoke FX lines) MUST keep late dialogue!
        val karaokeAss = buildString(capacity = 2_000_000) {
            append("[Events]\n")
            append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            for (i in 0 until 26_000) {
                append("Dialogue: 0,0:00:01.00,0:00:02.00,OP_Karaoke,,0,0,0,karaoke,{\\k20}La{\\k20}La$i\n")
            }
            append("Dialogue: 0,0:10:00.00,0:10:04.00,Default,,0,0,0,,Late Dialogue After 26k Karaoke\n")
        }
        val afterKaraoke = SubtitleParsers.parseAss(karaokeAss)
        assertEquals(1, afterKaraoke.size)
        assertEquals("Late Dialogue After 26k Karaoke", afterKaraoke[0].plainText)

        // N2: combinedLinesAt ranks DIALOGUE ahead of TOP/POSITIONED, and whole-episode credit never steals a slot!
        val idx = SubtitleTimelineIndex(
            listOf(
                SubtitleCue(0L, 1_440_000L, listOf(StyledSubtitleLine(listOf(StyledTextSpan("字幕组全集水印")))), SubtitleCueCategory.TOP),
                SubtitleCue(
                    300_000L, 305_000L,
                    listOf(
                        StyledSubtitleLine(listOf(StyledTextSpan("第一句中文"))),
                        StyledSubtitleLine(listOf(StyledTextSpan("First line English"))),
                    ),
                    SubtitleCueCategory.DIALOGUE,
                ),
                SubtitleCue(301_000L, 304_000L, listOf(StyledSubtitleLine(listOf(StyledTextSpan("第二位角色发言")))), SubtitleCueCategory.DIALOGUE),
                SubtitleCue(301_500L, 304_000L, listOf(StyledSubtitleLine(listOf(StyledTextSpan("定位补充台词")))), SubtitleCueCategory.POSITIONED),
            ),
        )
        val combined = idx.combinedLinesAt(302_000L).map { it.plainText }
        assertEquals(listOf("第一句中文", "First line English", "第二位角色发言"), combined)
    }

    private fun buildSelfSignedTlsContext(): SSLContext {
        val provider = BouncyCastleProvider()
        val kpg = KeyPairGenerator.getInstance("RSA", provider)
        kpg.initialize(2048, SecureRandom())
        val kp = kpg.generateKeyPair()
        val now = System.currentTimeMillis()
        val builder = X509v3CertificateBuilder(
            X500Name("CN=localhost"),
            BigInteger(64, SecureRandom()).abs(),
            Date(now - 60_000L),
            Date(now + 86_400_000L),
            X500Name("CN=localhost"),
            SubjectPublicKeyInfo.getInstance(kp.public.encoded),
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").setProvider(provider).build(kp.private)
        val cert = JcaX509CertificateConverter().setProvider(provider).getCertificate(builder.build(signer))

        val ks = KeyStore.getInstance(KeyStore.getDefaultType())
        ks.load(null, null)
        ks.setKeyEntry("server", kp.private, CharArray(0), arrayOf(cert))
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, CharArray(0))

        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(cert)
        }
        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, arrayOf<TrustManager>(trustAll), SecureRandom())
        }
    }

    @Test
    fun sidecarHttpFetcherFollowsSameOriginCrossOriginStrippedAndHttpToHttpsUpgradeT2() {
        val server1 = MockWebServer()
        val server2 = MockWebServer()
        val httpsServer = MockWebServer()
        val tlsCtx = buildSelfSignedTlsContext()
        httpsServer.useHttps(tlsCtx.socketFactory, false)
        server1.start()
        server2.start()
        httpsServer.start()
        try {
            val authHeaders = mapOf(
                "Authorization" to "Basic secret123",
                "X-WebDAV-Token" to "tok_abc",
            )

            // 1. Same-origin 302 succeeds and KEEPS original headers
            server1.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/subs/actual.srt"))
            server1.enqueue(MockResponse().setResponseCode(200).setBody("1\n00:00:01,000 --> 00:00:02,000\nSameOrigin\n"))
            val stream1 = LocalPlayerXR.openSidecarHttpStream(
                server1.url("/movie.srt").toString(), authHeaders, 3000, 5000, null,
            )
            assertNotNull("Same-origin 302 must succeed", stream1)
            assertTrue(stream1!!.bufferedReader().use { it.readText() }.contains("SameOrigin"))
            val s1Req1 = server1.takeRequest(1, TimeUnit.SECONDS)!!
            val s1Req2 = server1.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("Basic secret123", s1Req1.getHeader("Authorization"))
            assertEquals("Basic secret123", s1Req2.getHeader("Authorization"))
            assertEquals("tok_abc", s1Req2.getHeader("X-WebDAV-Token"))

            // 2. Cross-origin 302 (Alist WebDAV -> cloud direct link on server2) SUCCEEDS
            //    with a fresh request carrying NONE of the original headers!
            val crossTarget = server2.url("/cloud-direct/ep01.srt?sig=public").toString()
            server1.enqueue(MockResponse().setResponseCode(302).setHeader("Location", crossTarget))
            server2.enqueue(MockResponse().setResponseCode(200).setBody("1\n00:00:01,000 --> 00:00:02,000\nCloudDirectOK\n"))
            val stream2 = LocalPlayerXR.openSidecarHttpStream(
                server1.url("/alist/ep01.srt").toString(), authHeaders, 3000, 5000, null,
            )
            assertNotNull("Cross-origin 302 (Alist -> cloud) must succeed", stream2)
            assertTrue(stream2!!.bufferedReader().use { it.readText() }.contains("CloudDirectOK"))
            server1.takeRequest(1, TimeUnit.SECONDS) // consume hop 1
            val cloudReq = server2.takeRequest(1, TimeUnit.SECONDS)!!
            assertNull("Cross-origin hop MUST strip Authorization", cloudReq.getHeader("Authorization"))
            assertNull("Cross-origin hop MUST strip custom headers", cloudReq.getHeader("X-WebDAV-Token"))

            // 3. Same-host HTTP -> HTTPS upgrade 302 SUCCEEDS and KEEPS original headers!
            val httpsTarget = httpsServer.url("/secure/ep01.srt").toString()
            server1.enqueue(MockResponse().setResponseCode(302).setHeader("Location", httpsTarget))
            httpsServer.enqueue(MockResponse().setResponseCode(200).setBody("1\n00:00:01,000 --> 00:00:02,000\nHttpsUpgradeOK\n"))
            val stream3 = LocalPlayerXR.openSidecarHttpStream(
                server1.url("/upgrade/ep01.srt").toString(),
                authHeaders,
                3000,
                5000,
                null,
                tlsCtx.socketFactory,
                HostnameVerifier { _, _ -> true },
            )
            assertNotNull("Same-host HTTP -> HTTPS 302 must succeed", stream3)
            assertTrue(stream3!!.bufferedReader().use { it.readText() }.contains("HttpsUpgradeOK"))
            server1.takeRequest(1, TimeUnit.SECONDS)
            val httpsReq = httpsServer.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("HTTP -> HTTPS same-host upgrade must keep Authorization", "Basic secret123", httpsReq.getHeader("Authorization"))
            assertEquals("HTTP -> HTTPS same-host upgrade must keep custom headers", "tok_abc", httpsReq.getHeader("X-WebDAV-Token"))

            // 4. Non-HTTP scheme redirect (file://) MUST still be blocked!
            server1.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "file:///etc/passwd"))
            val stream4 = LocalPlayerXR.openSidecarHttpStream(
                server1.url("/evil.srt").toString(), authHeaders, 3000, 5000, null,
            )
            assertNull("Non-http(s) redirect must be blocked", stream4)
        } finally {
            server1.shutdown()
            server2.shutdown()
            httpsServer.shutdown()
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

        // N1: Log sanitizer must redact ALL verified secret leaks (Bearer JWT, scheme-less URLs,
        // Cookie multi-field lines, Set-Cookie, underscore query params, and plugin track IDs)!
        val leakBearer = DiagnosticLogSanitizer.sanitizeMessageHead("Authorization: Bearer eyJheader.payload.sig")
        assertFalse("eyJ must be absent (got: $leakBearer)", leakBearer.contains("eyJ"))
        assertFalse("payload must be absent (got: $leakBearer)", leakBearer.contains("payload"))

        val leakSchemeless = DiagnosticLogSanitizer.sanitizeMessageHead(
            "GET api.bilibili.com/x/v2/dm?access_key=AK123&sign=S1 failed",
        )
        assertFalse("AK123 must be absent (got: $leakSchemeless)", leakSchemeless.contains("AK123"))
        assertFalse("S1 must be absent (got: $leakSchemeless)", leakSchemeless.contains("S1"))
        assertFalse("api.bilibili.com must be absent (got: $leakSchemeless)", leakSchemeless.contains("api.bilibili.com"))

        val leakCookie = DiagnosticLogSanitizer.sanitizeMessageHead(
            "Cookie: SESSDATA=x; bili_jct=CSRF9",
        )
        assertFalse("SESSDATA must be absent (got: $leakCookie)", leakCookie.contains("SESSDATA"))
        assertFalse("CSRF9 must be absent (got: $leakCookie)", leakCookie.contains("CSRF9"))
        assertFalse("bili_jct must be absent (got: $leakCookie)", leakCookie.contains("bili_jct"))

        val leakCombined = DiagnosticLogSanitizer.sanitizeMessageHead(
            "HTTP 403 at https://api.example.com/dm?token=secret123 Cookie: SESSDATA=xyz Authorization: Bearer tok",
        )
        assertFalse(leakCombined.contains("secret123"))
        assertFalse(leakCombined.contains("xyz"))
        assertFalse("tok must be absent (got: $leakCombined)", leakCombined.contains("tok"))
        assertFalse(leakCombined.contains("api.example.com"))

        val rawPluginTrackId = "https://priv.example/sub.srt?access_key=SECRET_TRK"
        val safeTag = DiagnosticLogSanitizer.trackLogTag(rawPluginTrackId)
        assertTrue(safeTag.startsWith("#") && safeTag.length == 9)
        assertFalse(safeTag.contains("SECRET_TRK"))
        assertFalse(safeTag.contains("priv.example"))

        // F2: residual sanitizer leak vectors
        val leakSingleQuote = DiagnosticLogSanitizer.sanitizeMessageHead("payload {'refresh_token': 'rt4'}")
        assertFalse("F2 single-quoted refresh_token must be redacted (got: $leakSingleQuote)", leakSingleQuote.contains("rt4"))

        val leakPct1 = DiagnosticLogSanitizer.sanitizeMessageHead("redirect %3Faccess_key%3DENC5%26foo%3Dbar")
        assertFalse("F2 percent-encoded access_key must be redacted (got: $leakPct1)", leakPct1.contains("ENC5"))

        val leakPct2 = DiagnosticLogSanitizer.sanitizeMessageHead("param token%3Dpct12 failed")
        assertFalse("F2 percent-encoded token must be redacted (got: $leakPct2)", leakPct2.contains("pct12"))

        val leakWrid = DiagnosticLogSanitizer.sanitizeMessageHead("query ?oid=123&w_rid=WRID999&wts=1700")
        assertFalse("F2 w_rid must be redacted (got: $leakWrid)", leakWrid.contains("WRID999"))

        val leakBili = DiagnosticLogSanitizer.sanitizeMessageHead("DedeUserID=99887766 buvid3=BUVID_SECRET_3")
        assertFalse("F2 DedeUserID must be redacted (got: $leakBili)", leakBili.contains("99887766"))
        assertFalse("F2 buvid3 must be redacted (got: $leakBili)", leakBili.contains("BUVID_SECRET_3"))

        val leakBareBearer = DiagnosticLogSanitizer.sanitizeMessageHead("auth failed: Bearer xyzSecret9")
        assertFalse("F2 bare Bearer token must be redacted (got: $leakBareBearer)", leakBareBearer.contains("xyzSecret9"))

        val leakUserInfo = DiagnosticLogSanitizer.sanitizeMessageHead("connect alice:s3cr3tPass@dav.example.com/a.srt")
        assertFalse("F2 scheme-less userinfo user must be redacted (got: $leakUserInfo)", leakUserInfo.contains("alice"))
        assertFalse("F2 scheme-less userinfo pass must be redacted (got: $leakUserInfo)", leakUserInfo.contains("s3cr3tPass"))
    }

    @Test
    fun paletteLocalSidecarPermissionHintOnBothTabsAndManifestActionGatingT6() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        // F3 decision: MANAGE_EXTERNAL_STORAGE is declared in AndroidManifest.xml (sideloaded app)
        assertTrue(
            "F3: MANAGE_EXTERNAL_STORAGE must be declared in manifest",
            LocalSidecarResolver.isManageExternalStorageDeclared(ctx),
        )

        // F3: storage permission hint applies ONLY to local file:// or MediaStore content://media/... URIs,
        // NEVER to SAF document URIs, third-party content providers, or HTTP(S) URLs!
        assertTrue(LocalSidecarResolver.isLocalFileOrMediaStoreUri(Uri.parse("file:///sdcard/Movies/ep01.mkv")))
        assertTrue(LocalSidecarResolver.isLocalFileOrMediaStoreUri(Uri.parse("content://media/external/video/media/42")))
        assertFalse(
            "F3: SAF document URI must NOT trigger All Files Access hint",
            LocalSidecarResolver.isLocalFileOrMediaStoreUri(
                Uri.parse("content://com.android.externalstorage.documents/document/primary%3AMovies%2Fep01.mkv"),
            ),
        )
        assertFalse(
            "F3: third-party content:// URI must NOT trigger All Files Access hint",
            LocalSidecarResolver.isLocalFileOrMediaStoreUri(Uri.parse("content://com.other.provider/video/1")),
        )
        assertFalse(LocalSidecarResolver.isLocalFileOrMediaStoreUri(Uri.parse("https://nas.local/ep01.mkv")))
        assertFalse(
            "F3: needsAllFilesAccessForLocalSidecars must be false for SAF URI",
            LocalSidecarResolver.needsAllFilesAccessForLocalSidecars(
                ctx,
                Uri.parse("content://com.android.externalstorage.documents/document/primary%3AMovies%2Fep01.mkv"),
            ),
        )

        val pal = PaletteController(danmakuSupported = false)
        val hashBefore = pal.renderHash()
        pal.localSidecarPermissionNeeded = true
        pal.canOpenAllFilesSettings = false
        assertNotEquals("Permission hint must invalidate palette render hash", hashBefore, pal.renderHash())

        // Tab 2 (弹幕): hint visible, button NOT clickable when manifest lacks MANAGE_EXTERNAL_STORAGE
        pal.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        assertTrue(pal.showDanmakuStoragePermHint)
        assertTrue(pal.activeStoragePermHintVisible)
        assertFalse(pal.canClickStoragePermAction)
        val noActDm = pal.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = 890f, hoverY = 740f, clickState = 1, rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertFalse(noActDm.openAllFilesSettingsRequested)

        // Tab 3 (字幕音轨): hint visible when no external sidecars discovered
        pal.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        assertTrue(pal.showSubtitleStoragePermHint)
        assertTrue(pal.activeStoragePermHintVisible)
        assertFalse(pal.canClickStoragePermAction)

        // When MANAGE_EXTERNAL_STORAGE IS declared (canOpenAllFilesSettings = true), button hits & requests settings
        pal.canOpenAllFilesSettings = true
        assertTrue(pal.canClickStoragePermAction)
        assertEquals(PaletteHover.StoragePermAction, pal.hitTest(890f, 740f))
        val actSub = pal.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = 890f, hoverY = 740f, clickState = 1, rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertTrue(actSub.openAllFilesSettingsRequested)

        pal.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        val actDm = pal.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = 890f, hoverY = 740f, clickState = 1, rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertTrue(actDm.openAllFilesSettingsRequested)

        // Once external sidecar or danmaku is found, hints disappear
        pal.danmakuSupported = true
        assertFalse(pal.showDanmakuStoragePermHint)
        pal.setTracks(
            listOf(PaletteSubtitleTrack("sidecar|file=a.srt", "SRT", isExternal = true)),
            emptyList(),
        )
        assertFalse(pal.showSubtitleStoragePermHint)
    }

    @Test
    fun b10AssKeepsDominantAndTopPeerAn8DialogueWithInlineFsFnBordAndB9cDragReadoutFormats() {
        // B10: Dominant and top-peer {\an8} bilingual dialogue lines with inline \fs/\fn/\bord MUST be kept as TOP!
        val ass = buildString {
            append("[Script Info]\nScriptType: v4.00+\n")
            append("[V4+ Styles]\n")
            append("Format: Name, Fontname, Fontsize, PrimaryColour, Bold, Italic, Alignment\n")
            append("Style: Default,Arial,48,&H00FFFFFF,0,0,2\n")
            append("Style: TopDialog,Arial,42,&H00FFFFFF,0,0,8\n")
            append("Style: Signs,Impact,60,&H0000FFFF,1,0,8\n")
            append("[Events]\n")
            append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            // Dominant plain lines (4)
            append("Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,第一句对白\n")
            append("Dialogue: 0,0:00:04.00,0:00:06.00,Default,,0,0,0,,第二句对白\n")
            append("Dialogue: 0,0:00:07.00,0:00:09.00,Default,,0,0,0,,第三句对白\n")
            append("Dialogue: 0,0:00:10.00,0:00:12.00,Default,,0,0,0,,第四句对白\n")
            // Top-peer plain lines (2 -> 50% of dominant)
            append("Dialogue: 0,0:00:01.00,0:00:03.00,TopDialog,,0,0,0,,顶部常规1\n")
            append("Dialogue: 0,0:00:04.00,0:00:06.00,TopDialog,,0,0,0,,顶部常规2\n")
            // B10 target cases: dominant & top-peer {\an8} dialogue with inline \fs / \fn / \bord -> MUST BE KEPT as TOP!
            append("Dialogue: 0,0:00:13.00,0:00:16.00,Default,,0,0,0,,{\\an8}中文\\N{\\fs14}English\n")
            append("Dialogue: 0,0:00:17.00,0:00:20.00,Default,,0,0,0,,{\\an8\\fnSimHei\\bord2}双语注释台词\n")
            append("Dialogue: 0,0:00:21.00,0:00:24.00,TopDialog,,0,0,0,,{\\an8}顶部中文\\N{\\fs14\\fnArial}Top English\n")
            // Still MUST be dropped as SIGN: \pos+markers, \move, \org, long \fad, and minor Signs style!
            append("Dialogue: 0,0:00:13.00,0:00:16.00,Default,,0,0,0,,{\\an8\\pos(320,80)\\fs36}定位牌匾\n")
            append("Dialogue: 0,0:00:13.00,0:00:16.00,Default,,0,0,0,,{\\an8\\move(0,0,100,100)}移动标语\n")
            append("Dialogue: 0,0:00:13.00,0:00:16.00,Default,,0,0,0,,{\\an8\\org(640,360)}旋转中心牌\n")
            append("Dialogue: 0,0:00:13.00,0:00:30.00,Default,,0,0,0,,{\\an8\\fad(600,600)}长淡入片名\n")
            append("Dialogue: 0,0:00:13.00,0:00:16.00,Signs,,0,0,0,,{\\an8\\fs30}非主样式顶牌\n")
        }
        val parsed = SubtitleParsers.parseAss(ass)
        val byText = parsed.associateBy { it.plainText }
        assertTrue("Dominant {\\an8} with \\fs14 must be kept", byText.containsKey("中文\nEnglish"))
        assertEquals(SubtitleCueCategory.TOP, byText["中文\nEnglish"]!!.category)
        assertTrue("Dominant {\\an8} with \\fn\\bord must be kept", byText.containsKey("双语注释台词"))
        assertEquals(SubtitleCueCategory.TOP, byText["双语注释台词"]!!.category)
        assertTrue("Top-peer {\\an8} with \\fs\\fn must be kept", byText.containsKey("顶部中文\nTop English"))
        assertEquals(SubtitleCueCategory.TOP, byText["顶部中文\nTop English"]!!.category)

        assertFalse("\\pos with markers must still be dropped", byText.containsKey("定位牌匾"))
        assertFalse("\\move must still be dropped", byText.containsKey("移动标语"))
        assertFalse("\\org must still be dropped", byText.containsKey("旋转中心牌"))
        assertFalse("long \\fad must still be dropped", byText.containsKey("长淡入片名"))
        assertFalse("minor Signs style must still be dropped", byText.containsKey("非主样式顶牌"))

        // B9c: Drag readout formats match ux-spec.md §6.13 L1505-1508
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        assertEquals(
            "↔ 宽 70° · 跨屏 · 半屏",
            com.limelight.binding.video.ScreenReadout.formatDanmakuZoneReadout(
                ctx, XrShared.DMZONE_AXIS_WIDTH, 70, 0, 7, XrShared.DANMAKU_POS_CROSS, 1, 0,
            ),
        )
        assertEquals(
            "↔ 宽 90° · 上方 · 3 行",
            com.limelight.binding.video.ScreenReadout.formatDanmakuZoneReadout(
                ctx, XrShared.DMZONE_AXIS_WIDTH, 90, 10, 3, XrShared.DANMAKU_POS_ABOVE, 1, 0,
            ),
        )
        assertEquals(
            "↕ 离画面 1.5° · 宽 58° · 3 行",
            com.limelight.binding.video.ScreenReadout.formatDanmakuZoneReadout(
                ctx, XrShared.DMZONE_AXIS_GAP, 58, 15, 3, XrShared.DANMAKU_POS_ABOVE, 1, 0,
            ),
        )
        assertEquals(
            "☰ 4 行 · 宽 58° · 离画面 1.0°",
            com.limelight.binding.video.ScreenReadout.formatDanmakuZoneReadout(
                ctx, XrShared.DMZONE_AXIS_ROWS, 58, 10, 4, XrShared.DANMAKU_POS_ABOVE, 1, 0,
            ),
        )
    }

    @Test
    fun belowScreenPositionNormalizationBitmapCropR9LegibilityAndMigration() {
        // 1. Authored-position normalization across ASS (\an8 / \pos / TOP_NOTE), WebVTT (line:10%),
        //    embedded Media3 top-line cue, and Bilibili JSON.
        val ass = """
            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, Alignment
            Style: Default,Noto Sans,48,&H00FFFFFF,2
            Style: Notes,Noto Sans,36,&H00FFFF00,8
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,普通对话第一行
            Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,{\an8}顶部对白第二行
            Dialogue: 0,0:00:01.00,0:00:05.00,Notes,,0,0,0,,{\an8}译注：顶牌说明
            Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,{\pos(640,900)}第四行应被截断
            Dialogue: 0,0:00:06.00,0:00:09.00,Default,,0,0,0,,{\an8}纯顶部台词
        """.trimIndent()
        val assCues = SubtitleParsers.parseAss(ass)

        var clockMs = 0L
        val ctrl = SubtitleTimelineController { clockMs }
        val loadGen = ctrl.beginExternalLoad("ext:ass")
        assertTrue(ctrl.onExternalLoadSucceeded(loadGen, "ext:ass", assCues))
        ctrl.onPlayerReady(0L, actuallyPlaying = true, speed = 1.0f)

        // Default position is BELOW: dialogue + top notes all normalize to below panel, max 3 lines visible,
        // authoredTopAligned == false even for pure {\an8} cues!
        assertEquals(SubtitlePosition.BELOW, ctrl.settings.position)
        ctrl.onPlaybackUpdate(2_000L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        val cmdBelowStack = ctrl.evaluate()
        assertTrue(cmdBelowStack.visible)
        assertTrue(cmdBelowStack.trackActive)
        assertFalse("BELOW mode normalizes authored top alignment", cmdBelowStack.authoredTopAligned)
        assertEquals(3, cmdBelowStack.lines.size) // strictly capped at max 3 lines visible
        assertTrue(cmdBelowStack.lines.any { it.plainText.contains("普通对话第一行") })
        assertTrue(cmdBelowStack.lines.any { it.plainText.contains("译注：顶牌说明") || it.plainText.contains("顶部对白第二行") })

        ctrl.onPlaybackUpdate(7_000L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        val cmdBelowTopOnly = ctrl.evaluate()
        assertTrue(cmdBelowTopOnly.visible)
        assertFalse("BELOW mode normalizes standalone {\\an8} cue to below panel", cmdBelowTopOnly.authoredTopAligned)

        // T4: Switching to INSIDE matches main: ASS top-aligned dialogue renders in normal bottom
        // subtitle band (authoredTopAligned == false, bottom-aligned) and excludes TOP_NOTE!
        ctrl.updateSettings(ctrl.settings.copy(position = SubtitlePosition.INSIDE))
        val cmdInsideTopOnly = ctrl.evaluate()
        assertTrue(cmdInsideTopOnly.visible)
        assertFalse("T4: INSIDE puts ASS top-aligned dialogue in main's bottom band", cmdInsideTopOnly.authoredTopAligned)
        assertEquals("纯顶部台词", cmdInsideTopOnly.lines[0].plainText)
        ctrl.onPlaybackUpdate(2_000L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        val cmdInsideStack = ctrl.evaluate()
        assertFalse("T4: INSIDE omits TOP_NOTE matching main", cmdInsideStack.lines.any { it.plainText.contains("译注：顶牌说明") })

        // WebVTT top line cue (line:10% position:20%) normalized in BELOW, bottom-band in INSIDE (T4)
        val vtt = """
            WEBVTT

            00:00:01.000 --> 00:00:04.000 line:10% position:20% align:start
            Top VTT Sign
        """.trimIndent()
        val vttCues = SubtitleParsers.parseVtt(vtt)
        assertEquals(1, vttCues.size)
        assertTrue("WebVTT line:10% records authoredTopAligned", vttCues[0].authoredTopAligned)
        val vttGen = ctrl.beginExternalLoad("ext:vtt")
        ctrl.onExternalLoadSucceeded(vttGen, "ext:vtt", vttCues)
        ctrl.onPlaybackUpdate(2_000L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        assertFalse("T4: INSIDE puts VTT cue in main's bottom band", ctrl.evaluate().authoredTopAligned)
        ctrl.updateSettings(ctrl.settings.copy(position = SubtitlePosition.BELOW))
        assertFalse("BELOW mode normalizes VTT line:10%", ctrl.evaluate().authoredTopAligned)

        // Embedded Media3 top cue normalized in BELOW, bottom-band in INSIDE (T4)
        val topMedia3Cue = androidx.media3.common.text.Cue.Builder()
            .setText("Embedded Top Cue")
            .setLine(0.10f, androidx.media3.common.text.Cue.LINE_TYPE_FRACTION)
            .build()
        val snap = SubtitleTextLayout.fromMedia3Cues(listOf(topMedia3Cue), copyBitmaps = false)
        assertTrue(snap.authoredTopAligned)
        ctrl.selectEmbedded("emb:0")
        ctrl.onEmbeddedCues(snap)
        assertFalse("BELOW normalizes embedded top cue", ctrl.evaluate().authoredTopAligned)
        ctrl.updateSettings(ctrl.settings.copy(position = SubtitlePosition.INSIDE))
        assertFalse("T4: INSIDE puts embedded top cue in main's bottom band", ctrl.evaluate().authoredTopAligned)

        // 2. Top-aligned text layout, T6 background=NONE respected in BELOW, and R9 >= 0.6x angular floor
        val belowSettings = SubtitleSettings(
            sizeTier = TextSizeTier.MEDIUM,
            position = SubtitlePosition.BELOW,
            background = SubtitleBackgroundMode.NONE,
        )
        val m1 = SubtitleTextPanelLayout.computeMetrics(1, belowSettings, refScreenFovDeg = 50f, actualScreenFovDeg = 50f)
        val m3 = SubtitleTextPanelLayout.computeMetrics(3, belowSettings, refScreenFovDeg = 50f, actualScreenFovDeg = 50f)
        val mSemi = SubtitleTextPanelLayout.computeMetrics(
            1,
            belowSettings.copy(background = SubtitleBackgroundMode.SEMI_TRANSPARENT),
            refScreenFovDeg = 50f,
            actualScreenFovDeg = 50f,
        )
        assertTrue("BELOW is top-aligned", m1.alignTop && m3.alignTop)
        assertFalse("T6: BELOW with background=NONE draws NO backing pill", m1.drawBacking)
        assertTrue("T6: BELOW with background=SEMI_TRANSPARENT draws backing pill", mSemi.drawBacking)
        assertEquals("Line 1 baseline stays anchored at top as extra lines grow downward", m1.baselineYs[0], m3.baselineYs[0], 0.5f)
        assertTrue("Extra lines grow strictly downward", m3.baselineYs[1] > m3.baselineYs[0] && m3.baselineYs[2] > m3.baselineYs[1])
        assertTrue("3-line contentHeightFrac > 1-line contentHeightFrac", m3.contentHeightFrac > m1.contentHeightFrac)

        // R9 legibility on distance push: 3 m (50 deg) -> 4.5 m (34.5 deg) keeps constant fontPx;
        // at 9 m (17.7 deg), fontPx grows physically to keep angular height >= chosen * 0.6!
        val mMidDist = SubtitleTextPanelLayout.computeMetrics(2, belowSettings, refScreenFovDeg = 50f, actualScreenFovDeg = 34.5f)
        assertEquals("Normal distance push preserves physical fontPx", m1.fontPx, mMidDist.fontPx, 0.5f)
        val mFarDist = SubtitleTextPanelLayout.computeMetrics(2, belowSettings, refScreenFovDeg = 50f, actualScreenFovDeg = 17.7f)
        assertTrue("Beyond ~6 m, fontPx grows physically for R9 legibility", mFarDist.fontPx > m1.fontPx * 1.4f)
        assertTrue(
            "R9 minimum angular height >= chosen * 0.6",
            mFarDist.effectiveFontDeg >= belowSettings.fontAngularDeg() * 0.6f - 0.05f,
        )

        // 3. Bitmap subtitles: crop opaque bounds + top-aligned centered scaling inside below panel
        val paddedW = 400
        val paddedH = 200
        val pixels = IntArray(paddedW * paddedH)
        for (y in 120 until 160) {
            for (x in 100 until 300) {
                pixels[y * paddedW + x] = 0xFFFFFFFF.toInt()
            }
        }
        val opaque = SubtitleBitmapLayout.findOpaqueBounds(pixels, paddedW, paddedH)!!
        org.junit.Assert.assertArrayEquals(intArrayOf(100, 120, 300, 160), opaque)
        val rawInput = BitmapCueGeometryInput(
            pixelWidth = paddedW,
            pixelHeight = paddedH,
            widthFraction = 0.8f,
            heightFraction = 0.2f,
            positionFraction = 0.1f,
            lineFraction = 0.08f, // authored at TOP of picture!
        )
        val cropped = SubtitleBitmapLayout.adjustGeometryForCrop(rawInput, opaque[0], opaque[1], opaque[2], opaque[3])
        assertEquals(200, cropped.pixelWidth)
        assertEquals(40, cropped.pixelHeight)
        val belowRects = SubtitleBitmapLayout.computePlacement(
            objects = listOf(cropped),
            sheetWidth = XrShared.SUBTITLE_TEX_W,
            sheetHeight = XrShared.SUBTITLE_TEX_H,
            bitmapScalePct = 100,
            alignTop = true,
            includeAllRegions = true,
        )
        assertEquals(1, belowRects.size)
        assertEquals("BELOW bitmap is top-aligned nearest picture bottom", 8, belowRects[0].top)
        assertTrue("BELOW bitmap stays within screen-width sheet", belowRects[0].left >= 0 && belowRects[0].right <= XrShared.SUBTITLE_TEX_W)
        val centerErr = kotlin.math.abs((belowRects[0].left + belowRects[0].right) * 0.5f - XrShared.SUBTITLE_TEX_W * 0.5f)
        assertTrue("BELOW bitmap is horizontally centered", centerErr <= 2.0f)

        // 4. BELOW danmaku strip shifts below subtitle reservation cleanly
        val vFov = com.limelight.local.danmaku.DanmakuDepthMath.verticalFovDeg(50f, 16f / 9f)
        val dmBase = com.limelight.local.danmaku.DanmakuDepthMath.resolveZoneLayout(
            requestedPos = com.limelight.local.danmaku.DanmakuPosition.BELOW,
            screenFovDeg = 50f,
            screenVFovDeg = vFov,
            belowTopOffsetDeg = 0.0f,
        )
        val dmWithSub = com.limelight.local.danmaku.DanmakuDepthMath.resolveZoneLayout(
            requestedPos = com.limelight.local.danmaku.DanmakuPosition.BELOW,
            screenFovDeg = 50f,
            screenVFovDeg = vFov,
            belowTopOffsetDeg = 6.0f,
        )
        assertEquals(com.limelight.local.danmaku.DanmakuPosition.BELOW, dmWithSub.effectivePos)
        assertTrue(
            "BELOW danmaku stacks strictly below subtitle reserve",
            dmWithSub.topElevDeg <= dmBase.topElevDeg - 5.9f,
        )

        // 5. Palette 「字幕位置」 setting + one-time migration to 屏幕下方 (BELOW)
        val store = MapPrefsStore()
        // Simulate legacy install before migration (even if old pref or INSIDE existed)
        store.putInt(PaletteStore.KEY_SUB_POS_TENTHS, 45)
        store.putInt(PaletteStore.KEY_SUB_POSITION, SubtitlePosition.INSIDE.ordinal)
        val migrated = PaletteStore.readGlobal(store)
        assertEquals("One-time migration defaults legacy install to 屏幕下方", SubtitlePosition.BELOW, migrated.subtitlePosition)
        assertTrue(store.getBoolean(PaletteStore.KEY_SUB_POS_MIGRATED_V1, false))

        // User explicitly switches to 画面内 (INSIDE) in Palette Row 3 -> persists without re-migrating!
        val pal = PaletteController(initialGlobal = migrated)
        pal.setTracks(
            subtitles = listOf(PaletteSubtitleTrack("sub:0", "中文")),
            audios = emptyList(),
            defaultSubId = "sub:0",
        )
        pal.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        assertEquals("字幕位置", pal.strings.rowSubPos)
        assertEquals("屏幕下方", pal.strings.subPosBelow)
        assertEquals("画面内", pal.strings.subPosInside)
        assertFalse("No reset button on default 屏幕下方", pal.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 0, 3))
        val chipRes = pal.selectChip(3, 1) // 画面内
        assertTrue(chipRes.changed && chipRes.subtitleStyleChanged && chipRes.saveGlobalSettings)
        assertEquals(SubtitlePosition.INSIDE, pal.global.subtitlePosition)
        assertTrue("Reset button appears on 画面内", pal.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 0, 3))

        PaletteStore.saveGlobal(store, pal.global)
        val reloaded = PaletteStore.readGlobal(store)
        assertEquals("User choice 画面内 persists across reloads after one-time migration", SubtitlePosition.INSIDE, reloaded.subtitlePosition)

        val resetRes = pal.resetRow(3)
        assertTrue(resetRes.changed && resetRes.subtitleStyleChanged)
        assertEquals(SubtitlePosition.BELOW, pal.global.subtitlePosition)
    }

    @Test
    fun reviewRound3T1T4T5T6StableSlotInsideSliderBitmapUpscaleCapAndBelowNoBacking() {
        // --- T1: Sticky 2-line -> 3-line stable below-screen slot reservation & resets ---
        val srt = """
            1
            00:00:01,000 --> 00:00:03,000
            第一句单行

            2
            00:00:04,000 --> 00:00:06,000
            第二句第一行
            第二句第二行

            3
            00:00:07,000 --> 00:00:09,000
            第三句单行

            4
            00:00:12,000 --> 00:00:14,000
            三行字幕一
            三行字幕二
            三行字幕三

            5
            00:00:15,000 --> 00:00:17,000
            回到单行但槽位保持三行
        """.trimIndent()
        val cues = SubtitleParsers.parse(srt.toByteArray(StandardCharsets.UTF_8), "srt", "t1.srt")
        var now = 0L
        val ctrl = SubtitleTimelineController { now }

        // Subtitles OFF -> 0 lines, 0 reserve
        val cmdOff = ctrl.evaluate()
        assertFalse(cmdOff.trackActive)
        assertEquals(0, cmdOff.reservedSlotLines)
        assertEquals(0.0f, cmdOff.reserveHeightFrac, 1e-5f)

        // Active track before first cue -> reserves 2 lines immediately!
        val gen1 = ctrl.beginExternalLoad("ext:t1")
        assertTrue(ctrl.onExternalLoadSucceeded(gen1, "ext:t1", cues))
        ctrl.onPlayerReady(0L, actuallyPlaying = true, speed = 1.0f)
        val cmdPreCue = ctrl.evaluate()
        assertTrue(cmdPreCue.trackActive)
        assertFalse(cmdPreCue.visible)
        assertEquals(2, cmdPreCue.reservedSlotLines)
        val twoLineReserve = cmdPreCue.reserveHeightFrac
        assertTrue(twoLineReserve > 0.25f)

        // 1-line -> 2-line -> 1-line -> silent gap: reserveHeightFrac is BIT-IDENTICAL!
        ctrl.onPlaybackUpdate(2_000L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        val cmd1 = ctrl.evaluate()
        assertEquals(1, cmd1.lines.size)
        assertEquals(2, cmd1.reservedSlotLines)
        assertEquals(twoLineReserve, cmd1.reserveHeightFrac, 1e-6f)

        ctrl.onPlaybackUpdate(5_000L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        val cmd2 = ctrl.evaluate()
        assertEquals(2, cmd2.lines.size)
        assertEquals(2, cmd2.reservedSlotLines)
        assertEquals(twoLineReserve, cmd2.reserveHeightFrac, 1e-6f)

        ctrl.onPlaybackUpdate(8_000L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        val cmd1Again = ctrl.evaluate()
        assertEquals(1, cmd1Again.lines.size)
        assertEquals(2, cmd1Again.reservedSlotLines)
        assertEquals(twoLineReserve, cmd1Again.reserveHeightFrac, 1e-6f)

        ctrl.onPlaybackUpdate(10_000L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        val cmdGap = ctrl.evaluate()
        assertFalse(cmdGap.visible)
        assertEquals(2, cmdGap.reservedSlotLines)
        assertEquals(twoLineReserve, cmdGap.reserveHeightFrac, 1e-6f)

        // 3-line cue promotes to 3 lines and STAYS 3 lines on subsequent 1-line cue!
        ctrl.onPlaybackUpdate(13_000L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        val cmd3 = ctrl.evaluate()
        assertEquals(3, cmd3.lines.size)
        assertEquals(3, cmd3.reservedSlotLines)
        val threeLineReserve = cmd3.reserveHeightFrac
        assertTrue("3-line slot must exceed 2-line slot", threeLineReserve > twoLineReserve + 0.08f)

        ctrl.onPlaybackUpdate(16_000L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        val cmdAfter3 = ctrl.evaluate()
        assertEquals(1, cmdAfter3.lines.size)
        assertEquals(3, cmdAfter3.reservedSlotLines)
        assertEquals(threeLineReserve, cmdAfter3.reserveHeightFrac, 1e-6f)

        // Size change resets sticky slot back to 2 lines at the new font size
        ctrl.updateSettings(ctrl.settings.copy(sizeTier = TextSizeTier.LARGE))
        val cmdLarge = ctrl.evaluate()
        assertEquals(2, cmdLarge.reservedSlotLines)
        assertTrue("Large 2-line reserve > Medium 2-line reserve", cmdLarge.reserveHeightFrac > twoLineReserve)

        // Re-promote to 3 lines, then verify track change resets back to 2 lines
        ctrl.onPlaybackUpdate(13_000L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        assertEquals(3, ctrl.evaluate().reservedSlotLines)
        ctrl.selectEmbedded("emb:next")
        assertEquals(2, ctrl.evaluate().reservedSlotLines)

        // Re-promote to 3 lines via helper, then verify new video resets to OFF (0 reserve)
        ctrl.promoteSlotToThreeLines()
        assertEquals(3, ctrl.evaluate().reservedSlotLines)
        ctrl.onNewItemLoading()
        val cmdNewVideo = ctrl.evaluate()
        assertEquals(0, cmdNewVideo.reservedSlotLines)
        assertEquals(0.0f, cmdNewVideo.reserveHeightFrac, 1e-5f)

        // --- T4: Restored in-picture subtitle height slider in Palette Subtitle tab ONLY when 字幕位置=画面内 ---
        val pal = PaletteController(initialGlobal = GlobalPaletteSettings(subtitlePosition = SubtitlePosition.BELOW))
        pal.setTracks(
            subtitles = listOf(PaletteSubtitleTrack("sub:0", "中文")),
            audios = emptyList(),
            defaultSubId = "sub:0",
        )
        pal.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        // Navigate to Page 1 while BELOW (stick-Y down = -1): Row 2 is NOT adjustable and NOT a slider!
        assertTrue(pal.canShowSubtitleMoreFooter)
        pal.stepPage(-1)
        assertEquals(1, pal.activePage)
        assertFalse("Height slider hidden/disabled when BELOW", pal.isRowAdjustable(XrShared.PALETTE_TAB_SUBTITLE, 1, 2))
        assertEquals(PaletteController.RowControlKind.NONE, pal.rowKind(XrShared.PALETTE_TAB_SUBTITLE, 1, 2))
        assertFalse(pal.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 1, 2))

        // Switch to 画面内 (INSIDE): Row 2 on Page 1 becomes the restored height slider (1.0°..12.0°)!
        pal.stepPage(+1)
        assertEquals(0, pal.activePage)
        pal.selectChip(3, 1) // 画面内
        assertEquals(SubtitlePosition.INSIDE, pal.global.subtitlePosition)
        pal.stepPage(-1)
        assertEquals(1, pal.activePage)
        assertTrue("Height slider adjustable when INSIDE", pal.isRowAdjustable(XrShared.PALETTE_TAB_SUBTITLE, 1, 2))
        assertEquals(PaletteController.RowControlKind.SLIDER, pal.rowKind(XrShared.PALETTE_TAB_SUBTITLE, 1, 2))
        assertEquals(2.0f, pal.global.subtitlePosDeg, 1e-4f)
        assertFalse("No reset button at default 2.0°", pal.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 1, 2))

        val stepRes = pal.stepRow(2, 4) // +2.0° -> 4.0°
        assertTrue(stepRes.changed && stepRes.subtitleStyleChanged && stepRes.saveGlobalSettings)
        assertEquals(4.0f, pal.global.subtitlePosDeg, 1e-4f)
        assertTrue("Reset button visible at 4.0°", pal.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 1, 2))

        val dragX = XrShared.PALETTE_ROW_X + XrShared.PALETTE_SLIDER_OFFSET_X + XrShared.PALETTE_SLIDER_W * 0.5f
        val dragRes = pal.handleSliderDrag(2, dragX)
        assertTrue(dragRes.changed && dragRes.subtitleStyleChanged)
        assertEquals(6.5f, pal.global.subtitlePosDeg, 0.05f)

        val resetHeight = pal.resetRow(2)
        assertTrue(resetHeight.changed && resetHeight.subtitleStyleChanged)
        assertEquals(2.0f, pal.global.subtitlePosDeg, 1e-4f)

        // INSIDE text metrics ignore authoredTopAligned (always bottom-aligned as in main)
        val insideM = SubtitleTextPanelLayout.computeMetrics(
            lineCount = 1,
            settings = SubtitleSettings(position = SubtitlePosition.INSIDE),
            refScreenFovDeg = 50f,
            actualScreenFovDeg = 50f,
            authoredTopAligned = true,
        )
        assertFalse("T4: INSIDE text stays bottom-aligned even for ASS top cues", insideM.alignTop)

        // --- T5: Bitmap subtitles total upscale strictly capped at 1.5x of native pixels ---
        val sheetW = XrShared.SUBTITLE_TEX_W // 1440
        val sheetH = XrShared.SUBTITLE_TEX_H // 400

        // (a) 1080p PGS bitmap (400x60) with user 150% AND legibility 3.0x (would be 4.5x uncapped!)
        val pgs1080 = BitmapCueGeometryInput(
            pixelWidth = 400,
            pixelHeight = 60,
            widthFraction = 400f / 1920f,
            heightFraction = 60f / 1080f,
            positionFraction = 0.4f,
            lineFraction = 0.85f,
        )
        val placedPgs = SubtitleBitmapLayout.computePlacement(
            objects = listOf(pgs1080),
            sheetWidth = sheetW,
            sheetHeight = sheetH,
            bitmapScalePct = 150,
            videoAspectRatio = 16f / 9f,
            alignTop = true,
            includeAllRegions = true,
            distLegibilityScale = 3.0f,
        )
        assertEquals(1, placedPgs.size)
        // Base on 1440x810 sheet is 300x45; combined scale capped at 1.5x -> <= 450x68 (NEVER 1350x203!)
        assertTrue("1080p bitmap width <= 450 (got ${placedPgs[0].width})", placedPgs[0].width <= 452)
        assertTrue("1080p bitmap height <= 68 (got ${placedPgs[0].height})", placedPgs[0].height <= 69)
        assertTrue("1080p bitmap never exceeds 1.5x native pixels", placedPgs[0].width <= 600 && placedPgs[0].height <= 90)

        // (b) 720p bitmap (500x50 on 1280x720) at 150% user scale: sheet base is 1.125x, total capped at 1.5x native (750x75)!
        val bmp720 = BitmapCueGeometryInput(
            pixelWidth = 500,
            pixelHeight = 50,
            widthFraction = 500f / 1280f,
            heightFraction = 50f / 720f,
            positionFraction = 0.3f,
            lineFraction = 0.85f,
        )
        val placed720 = SubtitleBitmapLayout.computePlacement(
            objects = listOf(bmp720),
            sheetWidth = sheetW,
            sheetHeight = sheetH,
            bitmapScalePct = 150,
            videoAspectRatio = 16f / 9f,
            alignTop = true,
            includeAllRegions = true,
            distLegibilityScale = 2.0f,
        )
        assertEquals(1, placed720.size)
        assertTrue("720p bitmap width <= 1.5x native (750, got ${placed720[0].width})", placed720[0].width <= 750)
        assertTrue("720p bitmap height <= 1.5x native (75, got ${placed720[0].height})", placed720[0].height <= 75)

        // (c) 480p DVD VobSub bitmap (300x48 on 720x480): base sheet ratio is 2.0x -> capped at 1.5x native (450x72)!
        val dvd480 = BitmapCueGeometryInput(
            pixelWidth = 300,
            pixelHeight = 48,
            widthFraction = 300f / 720f,
            heightFraction = 48f / 480f,
            positionFraction = 0.3f,
            lineFraction = 0.85f,
        )
        val placed480 = SubtitleBitmapLayout.computePlacement(
            objects = listOf(dvd480),
            sheetWidth = sheetW,
            sheetHeight = sheetH,
            bitmapScalePct = 150,
            videoAspectRatio = 3f / 2f,
            alignTop = true,
            includeAllRegions = true,
            distLegibilityScale = 2.5f,
        )
        assertEquals(1, placed480.size)
        assertTrue("480p DVD bitmap width <= 1.5x native (450, got ${placed480[0].width})", placed480[0].width <= 450)
        assertTrue("480p DVD bitmap height <= 1.5x native (72, got ${placed480[0].height})", placed480[0].height <= 72)

        // --- T6: BELOW mode respects 字幕背景=无 (no backing pill for text or bitmap; keeps outline/shadow) ---
        val testBmp = Bitmap.createBitmap(200, 40, Bitmap.Config.ARGB_8888)
        testBmp.eraseColor(0xFFFFFFFF.toInt())
        val rast = SubtitleRasterizer()
        try {
            val sampleText = listOf(StyledSubtitleLine(listOf(StyledTextSpan("无底描边测试"))))
            rast.rasterizeText(
                sampleText,
                SubtitleSettings(position = SubtitlePosition.BELOW, background = SubtitleBackgroundMode.NONE),
                50f,
            )
            assertFalse("T6: BELOW text with background=NONE draws no backing", rast.lastDrewBacking)
            rast.rasterizeText(
                sampleText,
                SubtitleSettings(position = SubtitlePosition.BELOW, background = SubtitleBackgroundMode.SEMI_TRANSPARENT),
                50f,
            )
            assertTrue("T6: BELOW text with background=SEMI_TRANSPARENT draws backing", rast.lastDrewBacking)

            val cueObj = BitmapCueObject(
                bitmap = testBmp,
                widthFraction = 200f / 1920f,
                heightFraction = 40f / 1080f,
                positionFraction = 0.45f,
                lineFraction = 0.85f,
            )
            rast.rasterizeBitmaps(
                listOf(cueObj),
                SubtitleSettings(position = SubtitlePosition.BELOW, background = SubtitleBackgroundMode.NONE),
            )
            assertFalse("T6: BELOW bitmap with background=NONE draws no backing", rast.lastDrewBacking)
            rast.rasterizeBitmaps(
                listOf(cueObj),
                SubtitleSettings(position = SubtitlePosition.BELOW, background = SubtitleBackgroundMode.SEMI_TRANSPARENT),
            )
            assertTrue("T6: BELOW bitmap with background=SEMI_TRANSPARENT draws backing", rast.lastDrewBacking)
        } finally {
            rast.release()
            testBmp.recycle()
        }
    }

    @Test
    fun reviewRound4U4TallBitmapAndFourLineTextReserveStickyForTrack() {
        var now = 0L
        val ctrl = SubtitleTimelineController { now }
        ctrl.onPlayerReady(0L, actuallyPlaying = true, speed = 1.0f)

        val twoLineSlot = SubtitleTextPanelLayout.computeStableReserveHeightFrac(
            slotLines = 2,
            settings = ctrl.settings,
            refScreenFovDeg = 50f,
            actualScreenFovDeg = 50f,
        )
        val threeLineSlot = SubtitleTextPanelLayout.computeStableReserveHeightFrac(
            slotLines = 3,
            settings = ctrl.settings,
            refScreenFovDeg = 50f,
            actualScreenFovDeg = 50f,
        )
        assertTrue("3-line slot > 2-line slot", threeLineSlot > twoLineSlot + 0.08f)

        // --- Part 1: Tall bitmap cue taller than the 3-line slot ---
        ctrl.selectEmbedded("emb:pgs_tall")
        assertEquals(twoLineSlot, ctrl.evaluate().reserveHeightFrac, 1e-5f)

        // Small bitmap cue within 2-line slot leaves reserve unchanged
        assertEquals(twoLineSlot, ctrl.recordMeasuredCueHeight(0.26f), 1e-5f)
        assertEquals(2, ctrl.evaluate().reservedSlotLines)
        assertEquals(twoLineSlot, ctrl.evaluate().reserveHeightFrac, 1e-5f)

        // Tall bitmap cue taller than 3-line slot (0.78f > threeLineSlot):
        // reserve becomes max(3-line slot, 0.78f) == 0.78f and STAYS sticky on subsequent small cues!
        val grown = ctrl.recordMeasuredCueHeight(0.78f)
        assertEquals(0.78f, grown, 1e-5f)
        val cmdAfterTall = ctrl.evaluate()
        assertEquals(3, cmdAfterTall.reservedSlotLines)
        assertEquals(0.78f, cmdAfterTall.reserveHeightFrac, 1e-5f)

        // Subsequent smaller bitmap cue does NOT shrink the sticky reserve
        assertEquals(0.78f, ctrl.recordMeasuredCueHeight(0.24f), 1e-5f)
        assertEquals(0.78f, ctrl.evaluate().reserveHeightFrac, 1e-5f)

        // Even taller bitmap cue (0.89f) raises the sticky reserve monotonically
        assertEquals(0.89f, ctrl.recordMeasuredCueHeight(0.89f), 1e-5f)
        assertEquals(0.89f, ctrl.evaluate().reserveHeightFrac, 1e-5f)

        // Changing bitmapScalePct resets sticky reserve back to 2-line slot
        ctrl.updateSettings(ctrl.settings.copy(bitmapScalePct = 120))
        assertEquals(2, ctrl.evaluate().reservedSlotLines)
        assertEquals(twoLineSlot, ctrl.evaluate().reserveHeightFrac, 1e-5f)

        // Re-grow then verify track switch resets back to 2-line slot
        assertEquals(0.82f, ctrl.recordMeasuredCueHeight(0.82f), 1e-5f)
        assertEquals(0.82f, ctrl.evaluate().reserveHeightFrac, 1e-5f)
        ctrl.selectEmbedded("emb:text_4line")
        assertEquals(2, ctrl.evaluate().reservedSlotLines)
        assertEquals(twoLineSlot, ctrl.evaluate().reserveHeightFrac, 1e-5f)

        // --- Part 2: 4-line text cue taller than the 3-line slot ---
        val fourLineMetrics = SubtitleTextPanelLayout.computeMetrics(
            lineCount = 4,
            settings = ctrl.settings,
            refScreenFovDeg = 50f,
            actualScreenFovDeg = 50f,
        )
        assertTrue(
            "4-line text cue height (${fourLineMetrics.contentHeightFrac}) must exceed 3-line slot ($threeLineSlot)",
            fourLineMetrics.contentHeightFrac > threeLineSlot + 0.08f,
        )

        val fourLines = listOf("第一行", "第二行", "第三行", "第四行")
            .map { StyledSubtitleLine(listOf(StyledTextSpan(it))) }
        ctrl.onEmbeddedCues(EmbeddedCueSnapshot(lines = fourLines))
        val cmd4 = ctrl.evaluate()
        assertEquals(3, cmd4.reservedSlotLines)
        assertEquals(fourLineMetrics.contentHeightFrac, cmd4.reserveHeightFrac, 1e-5f)

        // Subsequent 1-line cue keeps the sticky 4-line reserve for the rest of the track!
        val oneLine = listOf(StyledSubtitleLine(listOf(StyledTextSpan("回到单行"))))
        ctrl.onEmbeddedCues(EmbeddedCueSnapshot(lines = oneLine))
        val cmdAfter4 = ctrl.evaluate()
        assertEquals(3, cmdAfter4.reservedSlotLines)
        assertEquals(fourLineMetrics.contentHeightFrac, cmdAfter4.reserveHeightFrac, 1e-5f)

        // Changing font size resets sticky reserve back to 2-line slot at the new size
        ctrl.updateSettings(ctrl.settings.copy(sizeTier = TextSizeTier.SMALL))
        val smallTwoLine = SubtitleTextPanelLayout.computeStableReserveHeightFrac(
            slotLines = 2,
            settings = ctrl.settings,
            refScreenFovDeg = 50f,
            actualScreenFovDeg = 50f,
        )
        val cmdSmall = ctrl.evaluate()
        assertEquals(2, cmdSmall.reservedSlotLines)
        assertEquals(smallTwoLine, cmdSmall.reserveHeightFrac, 1e-5f)

        // Turning subtitles OFF clears reserve to 0
        ctrl.selectOff()
        assertEquals(0.0f, ctrl.evaluate().reserveHeightFrac, 1e-5f)
    }

    @Test
    fun bluetoothAudioLagDelaysExternalAndEmbeddedSubtitlesWithoutMutatingUserOffset() {
        var now = 1_000L
        val ctrl = SubtitleTimelineController { now }
        ctrl.onPlayerReady(0L, actuallyPlaying = true, speed = 1.0f)
        val gen = ctrl.beginExternalLoad("sidecar|bt.srt")
        ctrl.onExternalLoadSucceeded(
            gen = gen,
            trackId = "sidecar|bt.srt",
            cues = listOf(
                SubtitleCue(
                    startMs = 1_000L,
                    endMs = 2_000L,
                    lines = listOf(StyledSubtitleLine(listOf(StyledTextSpan("蓝牙同步测试")))),
                ),
            ),
        )
        ctrl.setBluetoothAudioLagMs(200L)
        // Must NOT overwrite user's manual subtitle offset
        assertEquals(0L, ctrl.settings.offsetMs)

        // At 1.0x speed, raw media 1100ms - 200ms BT lag = 900ms -> cue (1000..2000ms) not yet visible
        ctrl.onPlaybackUpdate(1_100L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        assertTrue(ctrl.evaluate().lines.isEmpty())

        // At raw media 1250ms - 200ms BT lag = 1050ms -> cue visible
        ctrl.onPlaybackUpdate(1_250L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        assertEquals(1, ctrl.evaluate().lines.size)

        // At 2.0x speed, 200ms wall-clock BT lag = 400ms media-time -> raw 1350ms - 400ms = 950ms (hidden)
        ctrl.onPlaybackUpdate(1_350L, actuallyPlaying = true, buffering = false, speed = 2.0f)
        assertTrue(ctrl.evaluate().lines.isEmpty())
        ctrl.onPlaybackUpdate(1_450L, actuallyPlaying = true, buffering = false, speed = 2.0f)
        assertEquals(1, ctrl.evaluate().lines.size)

        // Embedded subtitle cue is held for 200ms wall-clock when BT lag = +200ms
        ctrl.selectEmbedded("emb:bt")
        ctrl.onPlaybackUpdate(5_000L, actuallyPlaying = true, buffering = false, speed = 1.0f)
        ctrl.onEmbeddedCues(EmbeddedCueSnapshot(lines = listOf(StyledSubtitleLine(listOf(StyledTextSpan("内嵌字幕"))))))
        assertTrue("Embedded cue should wait 200ms for BT audio", ctrl.evaluate().lines.isEmpty())
        now += 200L
        val afterWait = ctrl.evaluate()
        assertEquals("内嵌字幕", afterWait.lines.first().spans.first().text)
    }
}
