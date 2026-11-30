package com.limelight.local.dreamahost

import com.limelight.local.stream.MapPrefsStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Trust store, manual hosts, settings → START_STREAM, end reasons and reconnect pacing. */
class DreamaHostAppStateTest {

    // ---- SharedPrefsTrustStore ----

    private fun record(id: String, name: String = "Mac $id", fp: Int = 1) =
        TrustRecord(id, name, ByteArray(32) { (it + fp).toByte() }, 1_700_000_000_000L)

    @Test
    fun trustStoreRoundTripsThroughPrefs() {
        val prefs = MapPrefsStore()
        val a = SharedPrefsTrustStore(prefs)
        a.put(record("h1"))
        a.put(record("h2", name = "书房的 Mac"))
        // A second instance over the same prefs (app restart) sees the same records.
        val b = SharedPrefsTrustStore(prefs)
        assertEquals(record("h1"), b.get("h1"))
        assertEquals(record("h2", name = "书房的 Mac"), b.get("h2"))
        assertEquals(listOf("h1", "h2"), b.all().map { it.hostId })
        assertNull(b.get("h3"))
    }

    @Test
    fun trustStoreReplacesAndRemoves() {
        val prefs = MapPrefsStore()
        val s = SharedPrefsTrustStore(prefs)
        s.put(record("h1", fp = 1))
        s.put(record("h1", fp = 9))
        assertArrayEquals(record("h1", fp = 9).hostFingerprint, s.get("h1")!!.hostFingerprint)
        assertEquals(1, s.all().size)
        s.remove("h1")
        s.remove("nope")
        assertNull(SharedPrefsTrustStore(prefs).get("h1"))
        assertTrue(s.all().isEmpty())
    }

    @Test
    fun trustStoreSurvivesGarbage() {
        val prefs = MapPrefsStore()
        prefs.putString(SharedPrefsTrustStore.KEY, "{not json")
        val s = SharedPrefsTrustStore(prefs)
        assertTrue(s.all().isEmpty())
        s.put(record("h1"))
        assertEquals(record("h1"), s.get("h1"))
        prefs.putString(SharedPrefsTrustStore.KEY, """[{"id":"x"}, 5]""")
        assertTrue(s.all().isEmpty())
    }

    // ---- ManualHost ----

    @Test
    fun manualHostParsesWhatPeopleType() {
        assertEquals(ManualHost("192.168.1.20", 48100), ManualHost.parse("192.168.1.20"))
        assertEquals(ManualHost("192.168.1.20", 48200), ManualHost.parse(" 192.168.1.20:48200 "))
        assertEquals(ManualHost("mac.local", 48100), ManualHost.parse("mac.local"))
        assertEquals(ManualHost("fe80::1%wlan0", 48100), ManualHost.parse("fe80::1%wlan0"))
        assertEquals(ManualHost("fe80::1", 48300), ManualHost.parse("[fe80::1]:48300"))
        assertEquals(ManualHost("fe80::1", 48100), ManualHost.parse("[fe80::1]"))
        assertEquals("10.0.0.2:48100", ManualHost.parse("10.0.0.2")!!.key)
    }

    @Test
    fun manualHostRejectsNonAddresses() {
        for (bad in listOf("", "  ", "a b", "host:0", "host:70000", "host:x", "[]", "[::1]x", "http://mac",
            "mac/path", "[::1]:")) {
            assertNull(bad, ManualHost.parse(bad))
        }
    }

    @Test
    fun manualHostStoreKeepsOneEntryPerAddress() {
        val prefs = MapPrefsStore()
        val s = ManualHostStore(prefs)
        s.put(ManualHost("10.0.0.2"))
        s.put(ManualHost("10.0.0.3", 48200))
        s.put(ManualHost("10.0.0.2", hostId = "h1", name = "客厅 Mac"))
        val all = ManualHostStore(prefs).all()
        assertEquals(listOf("10.0.0.3:48200", "10.0.0.2:48100"), all.map { it.key })
        assertEquals("h1", all.last().hostId)
        assertEquals("客厅 Mac", all.last().name)
        assertNull(all.first().hostId)
        s.removeHostId("h1")
        assertEquals(listOf("10.0.0.3:48200"), s.all().map { it.key })
        s.remove("10.0.0.3:48200")
        assertTrue(s.all().isEmpty())
    }

    // ---- DreamaHostSettings ----

    private val hostAll = listOf(DreamaCaps.HOST_HEVC, DreamaCaps.HOST_H264, DreamaCaps.HOST_OPUS,
        DreamaCaps.HOST_AAC_LC, DreamaCaps.HOST_DEPTH_KIND0, DreamaCaps.HOST_INPUT)
        .fold(0L) { c, b -> c or DreamaCaps.bit(b) }

    @Test
    fun defaultSettingsAskFor1080p60WithMacDepth() {
        val r = DreamaHostSettings().toStartStreamRequest(DecoderSupport.ALL, hostAll)
        assertEquals(ControlMessage.StartStream.VIDEO_HEVC or ControlMessage.StartStream.VIDEO_H264, r.videoCodecs)
        assertEquals(ControlMessage.StartStream.AUDIO_OPUS or ControlMessage.StartStream.AUDIO_AAC_LC, r.audioCodecs)
        assertEquals(1920, r.maxWidth)
        assertEquals(1080, r.maxHeight)
        assertEquals(60, r.fps)
        assertEquals(40_000L, r.maxBitrateKbps)
        assertTrue(r.wantDepth)
        assertTrue(r.wantInput)
        assertFalse(r.aligned)
        assertFalse(r.muteHost)
        assertEquals(512, r.depthWidth)
        assertEquals(288, r.depthHeight)
    }

    @Test
    fun everySettingReachesTheRequest() {
        val s = DreamaHostSettings(DreamaResolution.P1440, fps = 30, bitrateCapMbps = 80,
            depthAlign = DreamaDepthAlign.LOW_LATENCY, depthSource = DreamaDepthSource.MAC, muteMac = true)
        val r = s.toStartStreamRequest(DecoderSupport.ALL, hostAll)
        assertEquals(2560, r.maxWidth)
        assertEquals(1440, r.maxHeight)
        assertEquals(30, r.fps)
        assertEquals(80_000L, r.maxBitrateKbps)
        // 逐帧 or not, the Mac's own aligned mode (START_STREAM bit3) is not asked for: exact matching is the
        // headset's, from the Mac's default stream
        assertFalse(r.aligned)
        assertFalse(s.copy(depthAlign = DreamaDepthAlign.EXACT).toStartStreamRequest(DecoderSupport.ALL, hostAll).aligned)
        assertTrue(r.muteHost)
        val match = s.copy(resolution = DreamaResolution.MATCH_MAC).toStartStreamRequest(DecoderSupport.ALL, hostAll)
        assertEquals(3840, match.maxWidth)
        assertEquals(2160, match.maxHeight)
    }

    @Test
    fun deviceDepthAsksForNoDepthAndNoAlignment() {
        val r = DreamaHostSettings(depthAlign = DreamaDepthAlign.EXACT, depthSource = DreamaDepthSource.DEVICE)
            .toStartStreamRequest(DecoderSupport.ALL, hostAll)
        assertFalse(r.wantDepth)
        assertFalse(r.aligned)
        assertEquals(0, r.depthWidth)
        assertEquals(0, r.depthHeight)
    }

    @Test
    fun onlyWhatTheMacOffersIsAskedFor() {
        val hevcOnlyNoDepthNoInput = DreamaCaps.bit(DreamaCaps.HOST_HEVC) or DreamaCaps.bit(DreamaCaps.HOST_AAC_LC)
        val r = DreamaHostSettings().toStartStreamRequest(DecoderSupport.ALL, hevcOnlyNoDepthNoInput)
        assertEquals(ControlMessage.StartStream.VIDEO_HEVC, r.videoCodecs)
        assertEquals(ControlMessage.StartStream.AUDIO_AAC_LC, r.audioCodecs)
        assertFalse(r.wantDepth)
        assertFalse(r.wantInput)
        assertFalse(r.aligned)
    }

    @Test
    fun opusIsOnlyAskedForWhenTheHeadsetCanDecodeIt() {
        val noOpus = DecoderSupport(hevc = true, h264 = true, opus = false, aacLc = true, aacEld = false)
        val r = DreamaHostSettings().toStartStreamRequest(noOpus, hostAll)
        assertEquals(ControlMessage.StartStream.AUDIO_AAC_LC, r.audioCodecs)
        assertEquals(0L, noOpus.clientCaps() and DreamaCaps.bit(DreamaCaps.CLIENT_OPUS))
        assertTrue(DreamaCaps.has(DecoderSupport.ALL.clientCaps(), DreamaCaps.CLIENT_OPUS))
        // No shared video codec: ours, so the Mac answers with its own error.
        val h264Only = DecoderSupport(hevc = false, h264 = true, opus = true, aacLc = true, aacEld = false)
        val r2 = DreamaHostSettings().toStartStreamRequest(h264Only, DreamaCaps.bit(DreamaCaps.HOST_HEVC))
        assertEquals(ControlMessage.StartStream.VIDEO_H264, r2.videoCodecs)
        assertEquals(0, r2.audioCodecs)
    }

    @Test
    fun settingsPersistAndClampBadValues() {
        val prefs = MapPrefsStore()
        assertEquals(DreamaHostSettings(), DreamaHostSettings.read(prefs))
        val s = DreamaHostSettings(DreamaResolution.MATCH_MAC, 30, 60, DreamaDepthAlign.LOW_LATENCY,
            DreamaDepthSource.DEVICE, true, true)
        DreamaHostSettings.write(prefs, s)
        assertEquals(s, DreamaHostSettings.read(prefs))
        prefs.putInt(DreamaHostSettings.KEY_FPS, 45)
        prefs.putInt(DreamaHostSettings.KEY_BITRATE, 9_999)
        prefs.putString(DreamaHostSettings.KEY_RESOLUTION, "8k")
        prefs.putString(DreamaHostSettings.KEY_DEPTH_SOURCE, "cloud")
        prefs.putString(DreamaHostSettings.KEY_DEPTH_ALIGN, "fuzzy")
        val read = DreamaHostSettings.read(prefs)
        assertEquals(DreamaDepthAlign.EXACT, read.depthAlign)
        assertEquals(60, read.fps)
        assertEquals(DreamaHostSettings.MAX_BITRATE_MBPS, read.bitrateCapMbps)
        assertEquals(DreamaResolution.P1080, read.resolution)
        assertEquals(DreamaDepthSource.MAC, read.depthSource)
        val updated = DreamaHostSettings.update(prefs) { it.copy(depthAlign = DreamaDepthAlign.LOW_LATENCY) }
        assertEquals(DreamaDepthAlign.LOW_LATENCY, DreamaHostSettings.read(prefs).depthAlign)
        assertEquals("low", prefs.getString(DreamaHostSettings.KEY_DEPTH_ALIGN, null))
        assertEquals(updated, DreamaHostSettings.read(prefs))
    }

    // ---- End reasons and reconnect ----

    @Test
    fun endReasonsMapToWhatTheUserIsTold() {
        assertEquals(DreamaEndKind.NO_SCREEN_RECORDING, DreamaEndKind.of(EndReason.HostStopped(StopReason.CAPTURE_FAILED)))
        assertEquals(DreamaEndKind.REPLACED, DreamaEndKind.of(EndReason.HostStopped(StopReason.REPLACED)))
        assertEquals(DreamaEndKind.NORMAL, DreamaEndKind.of(EndReason.HostStopped(StopReason.NORMAL)))
        assertEquals(DreamaEndKind.NOT_PAIRED, DreamaEndKind.of(EndReason.HostBye(ByeReason.NOT_PAIRED, "")))
        assertEquals(DreamaEndKind.VERSION_MISMATCH, DreamaEndKind.of(EndReason.HostBye(ByeReason.VERSION_MISMATCH, "")))
        assertEquals(DreamaEndKind.VERSION_MISMATCH, DreamaEndKind.of(EndReason.VersionMismatch))
        assertEquals(DreamaEndKind.HOST_EXITING, DreamaEndKind.of(EndReason.HostBye(ByeReason.HOST_EXITING, "")))
        assertEquals(DreamaEndKind.TOO_MANY, DreamaEndKind.of(EndReason.HostBye(ByeReason.TOO_MANY_CONNECTIONS, "")))
        assertEquals(DreamaEndKind.IDENTITY_CHANGED, DreamaEndKind.of(EndReason.IdentityChanged))
        assertEquals(DreamaEndKind.PIN_WRONG, DreamaEndKind.of(EndReason.PairingFailed(PairingOutcome.WrongPinOrInsecure)))
        assertEquals(DreamaEndKind.PAIR_UNVERIFIED,
            DreamaEndKind.of(EndReason.PairingFailed(PairingOutcome.HostVerificationFailed)))
        assertFalse(DreamaEndKind.PAIR_UNVERIFIED.retriable)
        assertEquals(DreamaEndKind.PAIR_BUSY, DreamaEndKind.of(EndReason.PairingFailed(PairingOutcome.Busy(5))))
        assertEquals(DreamaEndKind.PAIR_CANCELLED, DreamaEndKind.of(EndReason.PairingFailed(PairingOutcome.Cancelled)))
        assertEquals(DreamaEndKind.PAIR_CLOSED, DreamaEndKind.of(EndReason.PairingFailed(PairingOutcome.PairingClosed)))
        assertEquals(DreamaEndKind.HOST_FORGOT_HEADSET, DreamaEndKind.of(EndReason.HostForgotHeadset))
        assertFalse(DreamaEndKind.PAIR_CLOSED.retriable)
        assertFalse(DreamaEndKind.HOST_FORGOT_HEADSET.retriable)
        assertEquals(DreamaEndKind.CONNECTION_FAILED, DreamaEndKind.of(EndReason.ConnectionFailed("refused")))
        assertEquals(DreamaEndKind.CONNECTION_LOST, DreamaEndKind.of(EndReason.ConnectionLost("reset")))
        assertEquals(DreamaEndKind.MEDIA_TIMEOUT, DreamaEndKind.of(EndReason.MediaTimeout))
        assertEquals(DreamaEndKind.TIMEOUT, DreamaEndKind.of(EndReason.Timeout("HELLO_ACK")))
        assertEquals(DreamaEndKind.NORMAL, DreamaEndKind.of(EndReason.Local))
    }

    @Test
    fun onlyNetworkAndTransientEndsReconnect() {
        val retried = DreamaEndKind.entries.filter { it.retriable }.toSet()
        assertEquals(setOf(DreamaEndKind.ENCODE_FAILED, DreamaEndKind.MEDIA_TIMEOUT, DreamaEndKind.CONNECTION_FAILED,
            DreamaEndKind.CONNECTION_LOST, DreamaEndKind.TIMEOUT), retried)
    }

    @Test
    fun reconnectBacksOffThenGivesUpAndALongRunResetsIt() {
        val p = ReconnectPolicy(longArrayOf(500, 1000, 2000), resetAfterMs = 30_000)
        assertNull(p.next(DreamaEndKind.REPLACED))
        assertEquals(500L, p.next(DreamaEndKind.CONNECTION_LOST))
        assertEquals(1000L, p.next(DreamaEndKind.CONNECTION_LOST))
        p.onStreamed(5_000)
        assertEquals(2000L, p.next(DreamaEndKind.MEDIA_TIMEOUT))
        assertNull(p.next(DreamaEndKind.CONNECTION_LOST))
        p.onStreamed(31_000)
        assertEquals(500L, p.next(DreamaEndKind.CONNECTION_LOST))
    }

    @Test
    fun statsTextNamesTheDepthSourceAndLag() {
        val labels = DreamaStatsFormatter.Labels("画面", "延迟", "深度", "网络") { it.name }
        val text = DreamaStatsFormatter.format(
            DreamaStatsFormatter.Input(StreamStats(videoFps = 59.9), 59.0, 1920, 1080, "HEVC",
                DepthSourceLabel.MAC, 1, 0, 0, 0),
            labels,
        )
        assertTrue(text, text.contains("1920×1080 HEVC"))
        assertTrue(text, text.contains("深度 MAC Δ1"))
        assertEquals(DepthSourceLabel.LOADING, DepthShown.DEVICE_LOADING.toLabel())
        assertFalse(text, text.contains("逐帧"))
    }

    @Test
    fun defaultDepthAlignIsExact() {
        assertEquals(DreamaDepthAlign.EXACT, DreamaHostSettings().depthAlign)
        assertEquals(DreamaDepthAlign.EXACT, DreamaHostSettings.read(MapPrefsStore()).depthAlign)
        assertEquals(DreamaDepthAlign.LOW_LATENCY, DreamaDepthAlign.of("low"))
        assertEquals(DreamaDepthAlign.EXACT, DreamaDepthAlign.of(null))
    }

    @Test
    fun statsTextShowsTheGatedRates() {
        val labels = DreamaStatsFormatter.Labels("画面", "延迟", "深度", "网络") { it.name }
        val gl = GatedDepthWindow.Labels("逐帧", "等过", "回退", "无深度", "等待")
        // 300 frames: 180 exact, 60 held, 6 fallback, 54 between; held p50 12 ms, p95 21 ms
        val w = GatedDepthWindow(300, 180, 60, 6, 54, 0, 12, 21, 13_000, 9_000, 33_000)
        val text = DreamaStatsFormatter.format(
            DreamaStatsFormatter.Input(StreamStats(videoFps = 60.0), 60.0, 1920, 1080, "HEVC",
                DepthSourceLabel.MAC, 0, 0, 0, 0, gated = w),
            labels, gl,
        )
        assertTrue(text, text.contains("深度 逐帧 60% · 等过 20% · 回退 2% · 无深度 18% · 等待 p50 12 p95 21 ms"))
        // Nothing held: no hold figures
        val none = w.copy(exact = 240, held = 0, holdP50Ms = -1, holdP95Ms = -1)
        assertEquals("逐帧 80% · 等过 0% · 回退 2% · 无深度 18%", none.overlayLine(gl))
        assertEquals(
            "depth gated: 300 frames, exact 60.0% held 20.0% fallback 2.0% between 18.0% (forced 0), " +
                "hold p50 12 ms p95 21 ms mean 13.0 ms, smoothed 9.0 ms, bound 33.0 ms",
            w.logLine())
        assertEquals(w, GatedDepthWindow.of(longArrayOf(300, 180, 60, 6, 54, 0, 12, 21, 13_000, 9_000, 33_000)))
        // An empty window is left off the overlay
        val empty = DreamaStatsFormatter.format(
            DreamaStatsFormatter.Input(StreamStats(), 0.0, 1920, 1080, "HEVC", DepthSourceLabel.MAC, 0, 0, 0, 0,
                gated = GatedDepthWindow(0, 0, 0, 0, 0, 0, -1, -1, 0, 0, 0)), labels, gl)
        assertFalse(empty, empty.contains("逐帧"))
    }

    @Test
    fun statsTextSaysWhenTheGatedRingIsNotInPlace() {
        val labels = DreamaStatsFormatter.Labels("画面", "延迟", "深度", "网络") { it.name }
        val gl = GatedDepthWindow.Labels("逐帧", "等过", "回退", "无深度", "等待", notInPlace = "逐帧没有生效")
        val w = GatedDepthWindow(300, 300, 0, 0, 0, 0, -1, -1, 0, 0, 33_000)
        val text = DreamaStatsFormatter.format(
            DreamaStatsFormatter.Input(StreamStats(videoFps = 60.0), 60.0, 1920, 1080, "HEVC",
                DepthSourceLabel.MAC, 0, 0, 0, 0, gated = w, gatedRing = GatedRingCheck.Verdict.NOT_IN_PLACE),
            labels, gl,
        )
        assertTrue(text, text.contains("深度 逐帧没有生效\n"))
        assertFalse(text, text.contains("逐帧 100%"))

        // Each reason its own line; a reason without its own text says the general one
        val gl2 = gl.copy(overCap = "超出显存上限", glFailed = "显存资源没有建好")
        fun withRing(v: GatedRingCheck.Verdict, l: GatedDepthWindow.Labels) = DreamaStatsFormatter.format(
            DreamaStatsFormatter.Input(StreamStats(videoFps = 60.0), 60.0, 1920, 1080, "HEVC",
                DepthSourceLabel.MAC, 0, 0, 0, 0, gated = w, gatedRing = v), labels, l)
        assertTrue(withRing(GatedRingCheck.Verdict.OVER_CAP, gl2).contains("深度 超出显存上限\n"))
        assertTrue(withRing(GatedRingCheck.Verdict.GL_FAILED, gl2).contains("深度 显存资源没有建好\n"))
        assertTrue(withRing(GatedRingCheck.Verdict.GL_FAILED, gl).contains("深度 逐帧没有生效\n"))
        // In place (or not known yet): the window's rates
        assertTrue(withRing(GatedRingCheck.Verdict.ACTIVE, gl2).contains("深度 逐帧 100%"))
        assertTrue(withRing(GatedRingCheck.Verdict.PENDING, gl2).contains("深度 逐帧 100%"))
    }

    @Test
    fun statsTextSaysWhenTheStreamIsNotTheOneTheRendererStartedFor() {
        val labels = DreamaStatsFormatter.Labels("画面", "延迟", "深度", "网络") { it.name }
        val text = DreamaStatsFormatter.format(
            DreamaStatsFormatter.Input(StreamStats(videoFps = 60.0), 60.0, 2560, 1440, "HEVC",
                DepthSourceLabel.MAC, 0, 0, 0, 0, planNote = "退出后重新连接"),
            labels,
        )
        assertTrue(text, text.contains("\n退出后重新连接\n"))
        val none = DreamaStatsFormatter.format(
            DreamaStatsFormatter.Input(StreamStats(videoFps = 60.0), 60.0, 2560, 1440, "HEVC",
                DepthSourceLabel.MAC, 0, 0, 0, 0), labels)
        assertEquals(4, none.lines().size)
    }
}
