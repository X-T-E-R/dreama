package com.limelight.local.dreamahost

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Optional interop run against a real Dreama Host (the Swift reference in host/mac), skipped unless
 * configured:
 *
 *     DREAMA_INTEROP_HOST=127.0.0.1 DREAMA_INTEROP_PORT=48100 DREAMA_INTEROP_PIN_FILE=/path/to/pin \
 *       ./gradlew :app:testNonRootDebugUnitTest --tests '*DreamaHostInteropTest' --rerun
 *
 * The host must write the PIN it displays to DREAMA_INTEROP_PIN_FILE (test builds only). Gradle does not
 * track these environment variables as inputs, hence `--rerun`.
 */
class DreamaHostInteropTest {
    @Test
    fun pairAndStreamFiveSeconds() {
        val host = System.getenv("DREAMA_INTEROP_HOST")
        val port = System.getenv("DREAMA_INTEROP_PORT")?.toIntOrNull() ?: DreamaProtocol.DEFAULT_CONTROL_PORT
        val pinFile = System.getenv("DREAMA_INTEROP_PIN_FILE")
        assumeTrue("DREAMA_INTEROP_HOST not set", !host.isNullOrBlank())
        assumeTrue("DREAMA_INTEROP_PIN_FILE not set", !pinFile.isNullOrBlank())

        val video = CopyOnWriteArrayList<VideoAccessUnit>()
        val depth = CopyOnWriteArrayList<DepthFrame>()
        val audio = CopyOnWriteArrayList<AudioPacket>()
        val log = CopyOnWriteArrayList<String>()
        val identity = DreamaTestSupport.identity("PICO 4 Interop", bcKey = true)
        val session = DreamaHostSession(identity, InMemoryTrustStore(), "PICO 4 interop", 0x07,
            object : DreamaHostListener {
                override fun onVideoFrame(unit: VideoAccessUnit) { video.add(unit) }
                override fun onDepthFrame(frame: DepthFrame) { depth.add(frame) }
                override fun onAudioPacket(packet: AudioPacket) { audio.add(packet) }
            },
            log = object : DreamaLog {
                override fun info(msg: String) { log.add(msg); println("interop: $msg") }
                override fun warn(msg: String) { log.add(msg); println("interop WARN: $msg") }
            })
        try {
            runBlocking {
                val info = session.connect(DreamaHostEndpoint(host!!, port)) { req ->
                    // The host writes the PIN once PAIR_START arrived; poll for a fresh one.
                    val f = File(pinFile!!)
                    val deadline = System.currentTimeMillis() + req.timeoutSec * 1000L
                    var pin: String? = null
                    while (pin == null && System.currentTimeMillis() < deadline) {
                        pin = f.takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.length == req.digits }
                        if (pin == null) delay(50)
                    }
                    pin
                }
                println("interop: connected to ${info.hostName} ${info.hostVersion}")
                val stream = session.startStream(StartStreamRequest())
                println("interop: ${stream.width}x${stream.height}@${stream.fps} codec ${stream.videoCodec}, " +
                    "depth ${stream.depthWidth}x${stream.depthHeight}")
                delay(5000)
            }
            val stats = session.stats.value
            println("interop: ${video.size} video, ${depth.size} depth, ${audio.size} audio; $stats")
            assertTrue("state ${session.state.value}", session.state.value is SessionState.Streaming)
            assertTrue("video frames: ${video.size}", video.size >= 30)
            assertTrue(video.first().keyframe)
            assertTrue(video.zipWithNext().all { (a, b) -> b.frameId > a.frameId })
            assertTrue(session.clockSync.isSynced)
            if (video.any { it.hasDepth }) {
                assertTrue("depth frames: ${depth.size}", depth.isNotEmpty())
                val announced = video.filter { it.hasDepth }.map { it.frameId }.toSet()
                val matched = depth.count { it.frameId in announced }
                assertTrue("depth frameIds match announced video frames ($matched of ${depth.size})",
                    matched >= depth.size * 9 / 10)
                for (d in depth) assertEquals(d.width * d.height, d.q.size)
            }
        } finally {
            session.stop()
        }
    }
}
