package com.limelight.local.smb

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.source.BundledExtractorsAdapter
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.test.core.app.ApplicationProvider
import com.limelight.local.audio.LocalExtractorsFactory
import com.limelight.local.extractor.HdmvPayloadReaderFactory
import com.limelight.local.extractor.HdmvTsExtractor
import com.limelight.local.extractor.M2tsExtractor
import com.limelight.local.extractor.Recorder
import com.limelight.local.extractor.extract
import com.limelight.local.extractor.fixture
import com.limelight.local.extractor.stripM2tsHeaders
import com.limelight.local.media.ContainerSniffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.InterruptedIOException
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Blu-ray streams from a share. Nothing in the SMB path knows the container: the player's
 * extractors pick by sniffing the bytes, as for a local file or WebDAV, so an .m2ts (192-byte
 * packets) and a Blu-ray stream saved as .ts (the HDMV registration looked for in its first
 * [HdmvTsExtractor.SCAN_BYTES]) read over [SmbDataSource] exactly as from memory.
 *
 * Both fixtures are put behind null packets, as a disc's stream can start: the sniff and the
 * program-table look then have to peek far into the file (about 96 and 112 KB), and the files
 * are past the TS search window, so their duration is read at the end, which is two seeks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SmbBlurayStreamTest {

    private val servers = ArrayList<FakeSmb2Server>()
    private val pools = ArrayList<SmbClientPool>()

    @After
    fun tearDown() {
        pools.forEach { it.closeAll() }
        servers.forEach { it.close() }
    }

    /** Null packets (PID 0x1FFF), 188 bytes each, or 192 with the zero header an .m2ts gives them. */
    private fun nullPackets(count: Int, m2ts: Boolean): ByteArray {
        val size = if (m2ts) 192 else 188
        val head = if (m2ts) 4 else 0
        return ByteArray(count * size) { i ->
            when (i % size - head) {
                in Int.MIN_VALUE..-1 -> 0x00
                0 -> 0x47
                1 -> 0x1F
                2 -> 0xFF
                3 -> 0x10
                else -> 0xFF
            }.toByte()
        }
    }

    private val m2tsPath = "/BDMV/STREAM/00001.m2ts"
    private val m2ts = nullPackets(500, m2ts = true) + fixture("avc_ac3_pgs.m2ts")
    private val tsPath = "/Concert/Concert.ts"
    // The program tables come right after 597 packets, the furthest the look reaches (HdmvTsExtractorTest)
    private val ts = nullPackets(597, m2ts = false) + stripM2tsHeaders(fixture("hdmv_audio.m2ts"))

    private fun uriOf(path: String): Uri = Uri.parse(TEST_CFG.urlFor(path))

    /** What one open of the data source asked the share for. */
    private class Open(val position: Long, val reads: List<Pair<Long, Int>>)

    /**
     * Loads [path] the way the player's ProgressiveMediaPeriod does: open at a position, sniff
     * on the first open only, read, and open again wherever the extractor asks to go. Stops at
     * the end of the file, or when [until] holds; returns the seeks the extractor asked for.
     */
    private fun load(
        ds: DataSource, opener: FakeOpener, adapter: BundledExtractorsAdapter, out: Recorder,
        path: String, size: Long, from: Long, opens: MutableList<Open>, until: () -> Boolean = { false },
    ): Int {
        var position = from
        var seeks = 0
        val holder = PositionHolder()
        while (true) {
            val before = opener.opened.size
            val length = ds.open(DataSpec.Builder().setUri(uriOf(path)).setPosition(position).build())
            assertEquals("the length left at $position", size - position, length)
            var result: Int
            try {
                adapter.init(ds, uriOf(path), emptyMap(), position, position + length, out)
                do {
                    result = adapter.read(holder)
                } while (result == Extractor.RESULT_CONTINUE && !until())
            } finally {
                ds.close()
            }
            assertEquals("one open of the share per open of the data source", before + 1, opener.opened.size)
            opens += Open(position, opener.opened.last().requests.toList())
            if (result != Extractor.RESULT_SEEK) return seeks
            seeks++
            position = holder.position
        }
    }

    /** Each open asked for its bytes once, in order from where it opened: nothing fetched twice. */
    private fun assertSequential(opens: List<Open>) {
        for (o in opens) {
            var next = o.position
            for ((offset, length) in o.reads) {
                assertEquals("open at ${o.position}", next, offset)
                next = offset + length
            }
        }
    }

    private fun assertSameSamples(expected: Recorder, actual: Recorder) {
        assertEquals(expected.tracks.keys, actual.tracks.keys)
        for ((id, track) in expected.tracks) {
            assertEquals("track $id", track.formats, actual.tracks[id]!!.formats)
            assertEquals("track $id", track.samples, actual.tracks[id]!!.samples)
        }
    }

    private fun shareWith(vararg files: Pair<String, ByteArray>): Pair<FakeOpener, DataSource> {
        val opener = FakeOpener(mapOf(*files))
        // The tuning the player uses
        return opener to SmbDataSource.Factory({ TEST_CFG }, opener).createDataSource()
    }

    @Test
    fun anM2tsFromAShareReadsAsFromMemory() {
        assertEquals("M2TS", ContainerSniffer.playable(m2ts.copyOf(ContainerSniffer.HEAD_BYTES)))
        val (opener, ds) = shareWith(m2tsPath to m2ts)
        val out = Recorder()
        val opens = ArrayList<Open>()
        val seeks = load(ds, opener, BundledExtractorsAdapter(LocalExtractorsFactory.create()), out, m2tsPath,
            m2ts.size.toLong(), 0, opens)

        assertSameSamples(extract(M2tsExtractor(DefaultSubtitleParserFactory(), true), m2ts), out)
        assertNotNull(out.withMime(MimeTypes.VIDEO_H264).samples.firstOrNull())
        assertTrue(out.withMime(MimeTypes.AUDIO_AC3).samples.isNotEmpty())
        // The duration, from the end: there and back, one open each; the sniff took none of its own
        assertEquals(2, seeks)
        assertEquals(3, opens.size)
        // TsDurationReader reads the last 600 packets (as 188-byte ones, mapped to 192)
        assertEquals(m2ts.size - 192L * 600, opens[1].position)
        assertEquals(0L, opens[2].position)
        assertSequential(opens)
        assertTrue(opener.opened.all { it.closed.get() })
        // The first open held the sniff and the look into the stream, and fetched no more than the
        // file: read-ahead is bounded by what is there
        assertTrue(opens[0].reads.sumOf { it.second.toLong() } <= m2ts.size)
    }

    @Test
    fun aBlurayStreamSavedAsTsKeepsItsBlurayTypesFromAShare() {
        val (opener, ds) = shareWith(tsPath to ts)
        val out = Recorder()
        val opens = ArrayList<Open>()
        val seeks = load(ds, opener, BundledExtractorsAdapter(LocalExtractorsFactory.create()), out, tsPath,
            ts.size.toLong(), 0, opens)

        val local = LocalExtractorsFactory.create().createExtractors().single { it is HdmvTsExtractor }
        assertSameSamples(extract(local, ts), out)
        // LPCM is only taken for what it is when the program says it is a Blu-ray's
        assertEquals(
            listOf(MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_E_AC3, HdmvPayloadReaderFactory.MIME_LPCM),
            out.ofType(C.TRACK_TYPE_AUDIO).map { it.format!!.sampleMimeType })
        // The look reached 112 KB in on the first open, through the read-ahead, without a second one
        assertEquals(2, seeks)
        assertEquals(3, opens.size)
        assertTrue(opens[0].reads.sumOf { it.second.toLong() } >= 597L * 188)
        assertSequential(opens)
    }

    @Test
    fun aSeekInAnM2tsOpensOnceWhereTheMapSays() {
        val full = extract(M2tsExtractor(DefaultSubtitleParserFactory(), true), m2ts)
        val keyframe = full.withMime(MimeTypes.VIDEO_H264).samples.filter { it.isKey }[1]
        val (opener, ds) = shareWith(m2tsPath to m2ts)
        val adapter = BundledExtractorsAdapter(LocalExtractorsFactory.create())
        val out = Recorder()
        val opens = ArrayList<Open>()
        // Prepared: the seek map and every format have come
        load(ds, opener, adapter, out, m2tsPath, m2ts.size.toLong(), 0, opens) {
            out.seekMap != null && out.tracksEnded && out.tracks.values.all { it.format != null }
        }
        val point = out.seekMap!!.getSeekPoints(keyframe.timeUs).first
        // A place in the file, on a 192-byte packet
        assertEquals(0L, point.position % 192)
        assertTrue(point.position in 1 until m2ts.size)
        val before = out.tracks.mapValues { it.value.samples.size }
        val opensBefore = opens.size

        adapter.seek(point.position, keyframe.timeUs)
        val seeks = load(ds, opener, adapter, out, m2tsPath, m2ts.size.toLong(), point.position, opens)
        assertEquals(0, seeks)
        assertEquals(opensBefore + 1, opens.size)
        assertEquals(point.position, opens.last().reads.first().first)
        assertSequential(opens)

        for ((id, track) in out.tracks) {
            // Nothing read after the seek that the file does not hold
            assertTrue("track $id", full.tracks[id]!!.samples.containsAll(track.samples.drop(before[id] ?: 0)))
        }
        val videoId = out.tracks.entries.single { it.value.format?.sampleMimeType == MimeTypes.VIDEO_H264 }.key
        val after = out.tracks.getValue(videoId).samples.drop(before[videoId] ?: 0)
        assertTrue("the key frame at 1 s", keyframe in after)
        assertTrue("and what came before it skipped", after.first().timeUs > full.withMime(MimeTypes.VIDEO_H264).samples[2].timeUs)
    }

    @Test
    fun aLoadCancelledInAReadLeavesNoHandleOpenOnTheServer() {
        val server = FakeSmb2Server(files = mapOf(m2tsPath to m2ts)).also { servers += it }
        val pool = SmbClientPool(connectTimeoutMs = 2_000, requestTimeoutMs = 4_000).also { pools += it }
        val cfg = TEST_CFG.copy(host = "127.0.0.1", port = server.port)
        val ds = SmbDataSource.Factory({ cfg }, SmbjFileOpener(pool)).createDataSource()
        repeat(3) { round ->
            // As the Loader cancels a load for a seek: the loading thread is interrupted in a
            // read, and closes the data source with the flag still set
            val failure = AtomicReference<Throwable?>()
            val interruptedAtClose = AtomicBoolean()
            val t = Thread {
                failure.set(runCatching {
                    ds.open(DataSpec.Builder().setUri(cfg.urlFor(m2tsPath)).setPosition(round * 192L * 100).build())
                    try {
                        val buf = ByteArray(8_192)
                        assertTrue(ds.read(buf, 0, buf.size) > 0)
                        Thread.currentThread().interrupt()
                        while (ds.read(buf, 0, buf.size) >= 0) Unit
                    } finally {
                        interruptedAtClose.set(Thread.currentThread().isInterrupted)
                        ds.close()
                    }
                }.exceptionOrNull())
            }
            t.start()
            t.join(5_000)
            // The read ends as cancelled, or at the end when every answer had come already
            assertTrue("${failure.get()}", failure.get() == null || failure.get() is InterruptedIOException)
            assertTrue("closed on an interrupted thread", interruptedAtClose.get())
            val t0 = System.nanoTime()
            while (server.openFiles > 0 && System.nanoTime() - t0 < 3_000_000_000L) Thread.sleep(10)
            assertEquals("handles left open on the share after ${round + 1} cancels", 0, server.openFiles)
        }
        assertEquals(3, server.creates.get())
        // One login (NTLM: negotiate, then authenticate) on one connection for all of it
        assertEquals(2, server.sessionSetups.get())
        assertEquals(1, server.connections.get())
    }

    // The player, as LocalPlayerXR builds it, over smbj and a fake server

    /** Consumes what it is given; [failOnce] makes the next render fail, as a headset decoder does. */
    private class Sink(type: Int, private val mimes: Set<String>?) : BaseRenderer(type) {
        private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        private val holder = FormatHolder()
        private var ended = false
        @Volatile var failOnce = false
        override fun getName() = "Sink-$trackType"
        override fun supportsFormat(format: Format): Int = RendererCapabilities.create(when {
            MimeTypes.getTrackType(format.sampleMimeType) != trackType -> C.FORMAT_UNSUPPORTED_TYPE
            mimes == null || format.sampleMimeType in mimes -> C.FORMAT_HANDLED
            else -> C.FORMAT_UNSUPPORTED_SUBTYPE
        })
        override fun isReady() = true
        override fun isEnded() = ended
        override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
            ended = false
        }
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            if (failOnce) {
                failOnce = false
                throw createRendererException(IllegalStateException("decoder died"), null,
                    PlaybackException.ERROR_CODE_DECODING_FAILED)
            }
            while (!ended) {
                buffer.clear()
                when (readSource(holder, buffer, 0)) {
                    C.RESULT_BUFFER_READ -> if (buffer.isEndOfStream) ended = true
                    C.RESULT_FORMAT_READ -> continue
                    else -> return
                }
            }
        }
    }

    private fun idle(until: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline && !until()) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            Thread.sleep(5)
        }
    }

    @Test
    fun thePlayerPlaysAnM2tsFromAShareAndPreparesAgainOnTheSameSession() {
        val server = FakeSmb2Server(files = mapOf(m2tsPath to m2ts)).also { servers += it }
        val pool = SmbClientPool(connectTimeoutMs = 2_000, requestTimeoutMs = 4_000).also { pools += it }
        val cfg = TEST_CFG.copy(host = "127.0.0.1", port = server.port)
        val app = ApplicationProvider.getApplicationContext<Application>()
        val audio = Sink(C.TRACK_TYPE_AUDIO, setOf(MimeTypes.AUDIO_AC3))
        val renderers = RenderersFactory { _, _, _, _, _ ->
            arrayOf(Sink(C.TRACK_TYPE_VIDEO, null), audio, Sink(C.TRACK_TYPE_TEXT, null))
        }
        // LocalPlayerXR's wiring: smb:// to the share's data source, the rest to the default one,
        // and the local extractors whichever it came from
        val player = ExoPlayer.Builder(app, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(
                SmbRoutingDataSource.Factory(DefaultDataSource.Factory(app), SmbDataSource.Factory({ cfg }, SmbjFileOpener(pool))),
                LocalExtractorsFactory.create()))
            .build()
        var error: PlaybackException? = null
        player.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                error = e
            }
        })
        try {
            player.setMediaItem(MediaItem.fromUri(cfg.urlFor(m2tsPath)))
            player.prepare()
            idle { error != null || player.playbackState == Player.STATE_READY }
            assertNull(error)
            assertEquals(Player.STATE_READY, player.playbackState)
            assertTrue("${player.duration}", player.duration in 1_900L..2_100L)
            assertTrue(player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO))
            assertTrue(player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO))
            val logins = server.sessionSetups.get()
            assertEquals(1, server.connections.get())

            // The headset's audio decoder gives out; the player prepares the item again at the
            // same place for FFmpeg (LocalPlayerXR.retryAudioWithFfmpeg)
            audio.failOnce = true
            player.seekTo(500)
            player.playWhenReady = true
            idle { error != null }
            assertEquals(PlaybackException.ERROR_CODE_DECODING_FAILED, error?.errorCode)
            error = null
            player.seekTo(player.currentPosition)
            player.prepare()
            idle { error != null || player.playbackState == Player.STATE_ENDED }
            assertNull(error)
            assertEquals("played to the end", Player.STATE_ENDED, player.playbackState)

            // All of it on the session the first open logged in: no second login, no second connection
            assertEquals(logins, server.sessionSetups.get())
            assertEquals(1, server.connections.get())
            assertTrue("${server.creates.get()} opens", server.creates.get() in 3..12)
        } finally {
            player.release()
        }
        idle { server.openFiles == 0 }
        assertEquals("every handle closed", 0, server.openFiles)
    }
}
