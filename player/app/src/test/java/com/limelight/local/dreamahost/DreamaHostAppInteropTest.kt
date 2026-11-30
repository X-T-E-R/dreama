package com.limelight.local.dreamahost

import com.limelight.local.stream.MapPrefsStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The headset app layer against a real Dreama Host (host/mac, synthetic capture), skipped unless
 * configured the same way as [DreamaHostInteropTest]:
 *
 *     DREAMA_INTEROP_HOST=127.0.0.1 DREAMA_INTEROP_PORT=48100 DREAMA_INTEROP_PIN_FILE=/path/to/pin \
 *       ./gradlew :app:testNonRootDebugUnitTest --tests '*DreamaHostAppInteropTest' --rerun
 *
 * Pairs into the SharedPreferences trust store, reconnects from it without a PIN, asks for the stream the
 * settings screen describes, and runs what arrives through the player's pure pieces: parameter sets for
 * the decoder, frameId → pts → frameId, Mac depth picked for each frame, Opus csd and the jitter buffer.
 * Input is not asked for, so the Mac's pointer is never moved.
 *
 * With DREAMA_INTEROP_TRACE_OUT=/path/to/trace the first stream's arrival times (video frames, which of them
 * announced a depth, and the depths) are written there for the renderer's own gated ring to replay
 * (app/src/test/cpp/gated_replay.c: make -C app/src/test/cpp replay TRACE=/path/to/trace).
 */
class DreamaHostAppInteropTest {
    @Test
    fun pairReconnectAndRunThePlayerPipeline() {
        val host = System.getenv("DREAMA_INTEROP_HOST")
        val port = System.getenv("DREAMA_INTEROP_PORT")?.toIntOrNull() ?: DreamaProtocol.DEFAULT_CONTROL_PORT
        val pinFile = System.getenv("DREAMA_INTEROP_PIN_FILE")
        assumeTrue("DREAMA_INTEROP_HOST not set", !host.isNullOrBlank())
        assumeTrue("DREAMA_INTEROP_PIN_FILE not set", !pinFile.isNullOrBlank())

        val prefs = MapPrefsStore()
        val trust = SharedPrefsTrustStore(prefs)
        val identity = DreamaTestSupport.identity("PICO 4 App Interop", bcKey = true)
        val decoders = DecoderSupport(hevc = true, h264 = true, opus = true, aacLc = true, aacEld = false)
        var pinAsked = 0

        // 1) Pair (PIN from the host's test file) and stream briefly.
        val first = run(host!!, port, identity, trust, decoders, prefs, streamMs = 6000, recordGated = true) { req ->
            pinAsked++
            val f = File(pinFile!!)
            val deadline = System.currentTimeMillis() + req.timeoutSec * 1000L
            var pin: String? = null
            while (pin == null && System.currentTimeMillis() < deadline) {
                pin = f.takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.length == req.digits }
                if (pin == null) delay(50)
            }
            pin
        }
        assertEquals(1, pinAsked)
        assertEquals("paired into the prefs trust store", 1, SharedPrefsTrustStore(prefs).all().size)
        assertEquals(first.hostId, SharedPrefsTrustStore(prefs).all().single().hostId)

        // 2) A later connect is trusted: no PIN.
        val second = run(host, port, identity, SharedPrefsTrustStore(prefs), decoders, prefs) { _ ->
            pinAsked++
            null
        }
        assertEquals(1, pinAsked)
        assertEquals(first.hostId, second.hostId)
    }

    private class Result(val hostId: String)

    private class VideoArrival(val frameId: Long, val hasDepth: Boolean, val arrivalNs: Long)

    /**
     * gated_replay.c's trace: times in µs from the first video frame; no addresses, ids or keys. The header's
     * depth rate is the one received (maps per second over the video span), then the Mac's cap (0 = none).
     */
    private fun writeTrace(out: File, st: StreamInfo, video: List<VideoArrival>, depth: Map<Long, Long>) {
        val t0 = video.minOf { it.arrivalNs }
        val spanNs = video.maxOf { it.arrivalNs } - t0
        val depthFps = if (spanNs > 0) Math.round(depth.size * 1e9 / spanNs) else 0L
        val sb = StringBuilder("# dreama-host gated trace v1\n")
        sb.append("stream ${st.width} ${st.height} ${st.fps} ${st.depthWidth} ${st.depthHeight} $depthFps " +
            "${st.depthFps}\n")
        for (v in video.sortedBy { it.arrivalNs }) {
            sb.append("v ${v.frameId} ${if (v.hasDepth) 1 else 0} ${(v.arrivalNs - t0) / 1000}\n")
        }
        for ((id, ns) in depth.entries.sortedBy { it.value }) {
            sb.append("d $id ${(ns - t0) / 1000}\n")
        }
        out.parentFile?.mkdirs()
        out.writeText(sb.toString())
    }

    private fun run(
        host: String, port: Int, identity: ClientIdentity, trust: TrustStore, decoders: DecoderSupport,
        prefs: MapPrefsStore, streamMs: Long = 3000, recordGated: Boolean = false, pin: PinProvider,
    ): Result {
        val video = CopyOnWriteArrayList<VideoAccessUnit>()
        val depth = CopyOnWriteArrayList<DepthFrame>()
        val audio = CopyOnWriteArrayList<AudioPacket>()
        // Local arrival times, for the gated ring's replay
        val videoArrival = CopyOnWriteArrayList<VideoArrival>()
        val depthArrival = java.util.concurrent.ConcurrentHashMap<Long, Long>()
        val session = DreamaHostSession(identity, trust, "PICO 4 app interop", decoders.clientCaps(input = false),
            object : DreamaHostListener {
                override fun onVideoFrame(unit: VideoAccessUnit) {
                    videoArrival.add(VideoArrival(unit.frameId, unit.hasDepth, System.nanoTime()))
                    video.add(unit)
                }
                override fun onDepthFrame(frame: DepthFrame) {
                    depthArrival.putIfAbsent(frame.frameId, System.nanoTime())
                    depth.add(frame)
                }
                override fun onAudioPacket(packet: AudioPacket) { audio.add(packet) }
            },
            log = object : DreamaLog {
                override fun info(msg: String) { println("app-interop: $msg") }
                override fun warn(msg: String) { println("app-interop WARN: $msg") }
            })
        try {
            val settings = DreamaHostSettings.read(prefs)
            lateinit var info: HostInfo
            lateinit var stream: StreamInfo
            lateinit var request: StartStreamRequest
            runBlocking {
                info = session.connect(DreamaHostEndpoint(host, port), pin)
                request = settings.toStartStreamRequest(decoders, info.hostCaps).copy(wantInput = false)
                stream = session.startStream(request)
                println("app-interop: ${stream.width}x${stream.height}@${stream.fps} video ${stream.videoCodec} " +
                    "audio ${stream.audioCodec} depth ${stream.depthWidth}x${stream.depthHeight}@${stream.depthFps}")
                delay(streamMs)
            }
            assertTrue(session.state.value is SessionState.Streaming)
            assertTrue(stream.width <= request.maxWidth && stream.height <= request.maxHeight)
            assertTrue("video frames: ${video.size}", video.size >= 20)

            // Decoder configuration from the first IDR.
            val hevc = stream.videoCodec == ControlMessage.StreamStarted.VIDEO_HEVC
            val idr = video.first { it.keyframe && it.hasParameterSets }
            val ps = AnnexB.parameterSets(idr.data, hevc)
            assertNotNull("parameter sets in the first IDR", ps)

            // frameId → pts → frameId for everything received, as the renderer hands it back.
            val ptsMap = FramePtsMap()
            val frames = VideoFrameLog()
            for (u in video) {
                val pts = ptsMap.ptsUs(u.frameId)
                frames.onQueued(u.frameId, u.hasDepth, 0)
                assertEquals(u.frameId, ptsMap.frameIdOf(pts * 1000 / 1000))
            }

            // Mac depth for each frame: exact when it announced one, never newer.
            if (request.wantDepth && stream.hasDepth) {
                assertTrue("depth frames: ${depth.size}", depth.isNotEmpty())
                val core = HostDepthCore(64, 36, ptsMap, frames, ring = DepthFrameRing(capacity = 1024),
                    waitNs = 0)
                for (d in depth) core.onDepthFrame(d)
                var exact = 0
                var announced = 0
                for (u in video) {
                    val picked = core.pickHost(ptsMap.ptsUs(u.frameId)) ?: continue
                    assertTrue(picked.frameId <= u.frameId)
                    if (u.hasDepth) {
                        announced++
                        if (picked.frameId == u.frameId) exact++
                    }
                }
                println("app-interop: depth exact for $exact of $announced announced frames")
                assertTrue(exact >= announced * 9 / 10)
                val out = FloatArray(64 * 36)
                core.fillFrom(depth.last(), out)
                assertTrue(out.all { it.isFinite() })

                if (recordGated) {
                    // 逐帧 on the Mac's default stream: this run's arrivals, for the renderer's ring to replay
                    assertTrue("the Mac's default stream, not its aligned mode", !request.aligned)
                    val span = (videoArrival.last().arrivalNs - videoArrival.first().arrivalNs) / 1_000_000
                    assertTrue("≥ 5 s of arrivals: $span ms", span >= 5000)
                    val announcedN = videoArrival.count { it.hasDepth }
                    val came = videoArrival.count { it.hasDepth && depthArrival.containsKey(it.frameId) }
                    println("app-interop: ${videoArrival.size} frames over $span ms, $announcedN announced a " +
                        "depth, $came of them came")
                    assertTrue("announced depths that came: $came of $announcedN", came >= announcedN * 9 / 10)
                    System.getenv("DREAMA_INTEROP_TRACE_OUT")?.takeIf { it.isNotBlank() }?.let { path ->
                        writeTrace(File(path), stream, videoArrival, depthArrival)
                        println("app-interop: gated trace written (${videoArrival.size} frames)")
                    }
                }
            }

            // Audio: decoder config and the jitter buffer.
            if (stream.audioCodec == ControlMessage.StreamStarted.AUDIO_OPUS) {
                val csd = OpusCsd.from(stream.audioConfig, stream.audioChannels)
                assertNotNull(csd)
                assertEquals(8, csd!!.csd1.size)
                assertEquals(8, csd.csd2.size)
            }
            if (audio.isNotEmpty()) {
                val frameNs = stream.audioFrameSamples * 1_000_000_000L / stream.audioSampleRate.coerceAtLeast(1)
                val jitter = AudioJitterBuffer(frameNs.coerceAtLeast(1_000_000))
                var played = 0
                for (p in audio) {
                    jitter.push(p)
                    if (jitter.pop() is AudioJitterBuffer.Pop.Packet) played++
                }
                println("app-interop: ${audio.size} audio packets, $played played, ${jitter.gaps} gaps")
                assertTrue(played > 0)
            }
            return Result(info.hostId)
        } finally {
            session.stop()
        }
    }
}
