package com.limelight.local.media

import com.limelight.local.WebDav
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * A file named as a container the player cannot open is looked at when it is
 * opened, and plays when its first bytes say it is one it can.
 *
 * test-media/heads holds the first kilobyte of files ffmpeg 8 wrote from
 * testsrc2 (16x16, 0.2 s): MP4 and MOV, Matroska, AVI, FLV, MPEG-PS (vob),
 * MPEG-TS, M2TS (-mpegts_m2ts_mode 1), ASF (wmv2) and RealMedia (rv20).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContainerSnifferTest {

    private fun head(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("test-media/heads/$name.head")!!.use { it.readBytes() }

    @Test
    fun theFirstBytesNameTheContainer() {
        val expected = mapOf(
            "mp4" to "MP4", "mov" to "MP4", "mkv" to "Matroska", "avi" to "AVI", "flv" to "FLV",
            "vob" to "MPEG-PS", "ts" to "MPEG-TS", "m2ts" to "M2TS",
        )
        for ((file, container) in expected) {
            assertEquals(file, container, ContainerSniffer.playable(head(file)))
        }
        // The containers the player has no extractor for
        assertNull(ContainerSniffer.playable(head("wmv")))
        assertNull(ContainerSniffer.playable(head("rm")))
    }

    @Test
    fun aTransportStreamIsKnownByItsPacketCadence() {
        val ts = head("ts")
        val m2ts = head("m2ts")
        // Cut mid-packet, as a stream captured part-way starts
        assertEquals("MPEG-TS", ContainerSniffer.playable(ts.copyOfRange(100, ts.size)))
        assertEquals("M2TS", ContainerSniffer.playable(m2ts.copyOfRange(150, m2ts.size)))
        // Fewer than five packets tell nothing
        assertNull(ContainerSniffer.playable(ts.copyOf(188 * 4)))
        // One sync byte is not a cadence
        assertNull(ContainerSniffer.playable(ByteArray(4096).also { it[0] = 0x47 }))
    }

    @Test
    fun nothingOrTooLittleIsNoContainer() {
        assertNull(ContainerSniffer.playable(null))
        assertNull(ContainerSniffer.playable(ByteArray(0)))
        assertNull(ContainerSniffer.playable(head("mkv").copyOf(3)))
        assertNull(ContainerSniffer.playable(ByteArray(4096)))
    }

    @Test
    fun aMisnamedFilePlaysAndARealOneIsStillRefused() {
        // An MP4 saved as .rmvb opens
        ContainerSupport.requirePlayable("/dav/Old.rmvb") { head("mp4") }
        ContainerSupport.requirePlayable("Clip.wmv") { head("ts") }
        // A real RealMedia file, an empty one, one the source cannot look into: refused, named by the extension
        for (read in listOf<() -> ByteArray?>({ head("rm") }, { ByteArray(0) }, { null })) {
            try {
                ContainerSupport.requirePlayable("/dav/Old.rmvb", read)
                fail("played it")
            } catch (e: UnsupportedFormatException) {
                assertEquals("RMVB", e.formatName)
                assertEquals(ContainerSupport.message("RMVB"), e.message)
            }
        }
        // One that could not be read says nothing about its format: the failure goes on as it came
        val gone = IOException("gone")
        try {
            ContainerSupport.requirePlayable("/dav/Old.rmvb") { throw gone }
            fail("played it")
        } catch (e: IOException) {
            assertSame(gone, e)
        }
        // A name the player opens is never read
        ContainerSupport.requirePlayable("Film.mkv") { fail("read a playable name"); null }
    }

    @Test
    fun webDavLooksOnlyWhenAFileIsPlayedAndKeepsTheBadge() = runBlocking {
        val read = ArrayList<String>()
        val heads = mapOf("/dav/Disguised.rmvb" to head("mkv"), "/dav/Real.rmvb" to head("rm"))
        val src = WebDavSource(WebDav.Server("http://nas:5005", "u", "p", "NAS")) { id ->
            read += id
            heads[id]
        }
        // Listing and details go by the name alone
        assertEquals(listOf("暂不支持 RMVB"), src.detail("/dav/Disguised.rmvb").badges)
        assertTrue(read.isEmpty())
        assertEquals("http://nas:5005/dav/Disguised.rmvb", src.playback("/dav/Disguised.rmvb").url)
        try {
            src.playback("/dav/Real.rmvb")
            fail("played a RealMedia file")
        } catch (e: UnsupportedFormatException) {
            assertEquals("RMVB", e.formatName)
        }
        src.playback("/dav/New.mkv")
        assertEquals(listOf("/dav/Disguised.rmvb", "/dav/Real.rmvb"), read)
    }

    @Test
    fun webDavReadsTheHeadInOneRangedRequest() {
        val body = ByteArray(10_000) { it.toByte() }
        MockWebServer().use { server ->
            // One that honours the range, one that sends the whole file, a missing one, a locked one
            server.enqueue(MockResponse().setResponseCode(206).setBody(Buffer().write(body.copyOf(4096))))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(body)))
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(401))
            server.start()
            val dav = WebDav.Server(server.url("/").toString(), "u", "p")
            val http = OkHttpClient()

            assertArrayEquals(body.copyOf(4096), WebDav.readHead(dav, "/dav/a.rmvb", 4096, http))
            val sent = server.takeRequest()
            assertEquals("/dav/a.rmvb", sent.path)
            assertEquals("bytes=0-4095", sent.getHeader("Range"))
            assertEquals(dav.auth(), sent.getHeader("Authorization"))

            assertArrayEquals(body.copyOf(4096), WebDav.readHead(dav, "/dav/a.rmvb", 4096, http))
            for ((name, code) in listOf("b" to 404, "c" to 401)) {
                try {
                    WebDav.readHead(dav, "/dav/$name.rmvb", 4096, http)
                    fail("no error for $code")
                } catch (e: WebDav.WebDavException) {
                    assertEquals(code, e.statusCode)
                }
            }
        }
    }

    // An exception and what caused it; coroutines may put a copy of it in front
    private fun causes(e: Throwable) = generateSequence(e) { it.cause }

    // A WebDAV source over [server], reading heads with a client that gives up after [timeoutMs]
    private fun shareOn(server: MockWebServer, timeoutMs: Long = 10_000): WebDavSource {
        val dav = WebDav.Server(server.url("/").toString(), "u", "p", "NAS")
        val http = OkHttpClient.Builder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
        return WebDavSource(dav) { WebDav.readHead(dav, it, ContainerSniffer.HEAD_BYTES, http) }
    }

    @Test
    fun aShareThatTimesOutIsUnreachableNotTheFormat() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.start()
            try {
                shareOn(server, timeoutMs = 300).playback("/dav/Old.rmvb")
                fail("played it")
            } catch (e: SourceUnavailableException) {
                // The wall marks the share unreachable and offers to retry, not 「暂不支持 RMVB」
                assertTrue(e.toString(), causes(e).any { it is java.io.InterruptedIOException })
            }
            assertEquals("bytes=0-${ContainerSniffer.HEAD_BYTES - 1}", server.takeRequest().getHeader("Range"))
        }
    }

    @Test
    fun aShareThatWantsSigningInSaysSo() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(206).setBody(Buffer().write(head("rm"))))
            server.start()
            val share = shareOn(server)
            try {
                share.playback("/dav/Old.rmvb")
                fail("played it")
            } catch (e: SourceNeedsAuthException) {
                assertEquals("HTTP 401", e.message)
            }
            try {
                share.playback("/dav/Old.rmvb")
                fail("played it")
            } catch (e: SourceUnavailableException) {
                assertEquals(503, causes(e).filterIsInstance<WebDav.WebDavException>().first().statusCode)
            }
            try {
                share.playback("/dav/Gone.rmvb")
                fail("played it")
            } catch (e: ItemNotFoundException) {
                assertEquals("/dav/Gone.rmvb", e.itemId)
            }
            // Only a head that was read and is not one the player opens is the format's fault
            try {
                share.playback("/dav/Old.rmvb")
                fail("played it")
            } catch (e: UnsupportedFormatException) {
                assertEquals("RMVB", e.formatName)
            }
        }
    }
}
