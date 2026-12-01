package com.limelight.local.strm

import com.limelight.local.media.MediaSource
import com.limelight.local.usb.UsbVideoSource
import com.limelight.local.usb.UsbVolume
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StrmResolverTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun parsesPlainUrlWithBomAndComments() {
        val raw = "\uFEFF\n# OpenList 115 direct stream\nhttps://cdn.example.com/movie/4k.mkv?sign=abc\n"
        val target = StrmResolver.parse(raw)
        assertNotNull(target)
        assertEquals("https://cdn.example.com/movie/4k.mkv?sign=abc", target!!.streamUri)
        assertTrue(target.requestHeaders.isEmpty())
    }

    @Test
    fun parsesExtVlcOptHeadersAndExtInfTitle() {
        val raw = """
            #EXTM3U
            #EXTINF:-1,Frieren Episode 01
            #EXTVLCOPT:http-user-agent=DreamaPlayer/2.0
            #EXTVLCOPT:http-referrer=https://pan.quark.cn/
            #EXTVLCOPT:http-header=X-Custom-Token: tok_9988
            https://dl.quark.example/frieren_01.m3u8
        """.trimIndent()

        val target = StrmResolver.parse(raw)
        assertNotNull(target)
        assertEquals("https://dl.quark.example/frieren_01.m3u8", target!!.streamUri)
        assertEquals("Frieren Episode 01", target.title)
        assertEquals("application/x-mpegURL", target.mimeType)
        assertEquals("DreamaPlayer/2.0", target.requestHeaders["User-Agent"])
        assertEquals("https://pan.quark.cn/", target.requestHeaders["Referer"])
        assertEquals("tok_9988", target.requestHeaders["X-Custom-Token"])
    }

    @Test
    fun parsesKodiPipeHeaderSuffix() {
        val raw = "https://cdn.115.example/video.mp4|User-Agent=Mozilla%2F5.0&Referer=https%3A%2F%2F115.com%2F"
        val target = StrmResolver.parse(raw)
        assertNotNull(target)
        assertEquals("https://cdn.115.example/video.mp4", target!!.streamUri)
        assertEquals("Mozilla/5.0", target.requestHeaders["User-Agent"])
        assertEquals("https://115.com/", target.requestHeaders["Referer"])
    }

    @Test
    fun parsesMultiEntryM3uPlaylist() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1,EP01
            https://example.com/ep01.mp4
            #EXTINF:-1,EP02
            https://example.com/ep02.mp4
        """.trimIndent()
        val list = StrmResolver.parsePlaylist(m3u)
        assertEquals(2, list.size)
        assertEquals("EP01", list[0].title)
        assertEquals("https://example.com/ep02.mp4", list[1].streamUri)
    }

    @Test
    fun rejectsUnsafeSchemesAndResolvesRelativeUrls() {
        assertNull(StrmResolver.parse("javascript:alert(1)"))
        assertNull(StrmResolver.parse("data:text/plain;base64,SGVsbG8="))

        val rel = StrmResolver.parse("../media/ep02.mkv", baseUri = "http://nas.local:5244/dav/anime/ep02.strm")
        assertNotNull(rel)
        assertEquals("http://nas.local:5244/dav/media/ep02.mkv", rel!!.streamUri)
    }

    @Test
    fun strmExtensionIsRecognizedAndResolvedByUsbVideoSource() = runBlocking {
        assertTrue(StrmResolver.isStrmFile("Dune.Part.Two.strm"))
        assertTrue(StrmResolver.isStrmFile("/dav/film.STRMLNK"))
        assertFalse(StrmResolver.isStrmFile("film.mkv"))

        val usbRoot = tmp.newFolder("usb_ssd")
        val strmFile = java.io.File(usbRoot, "Anime_01.strm").apply {
            writeText("#EXTVLCOPT:http-user-agent=Quest3S\nhttps://cdn.example.com/ep01.mkv\n")
        }
        val source = UsbVideoSource(
            UsbVolume(id = "ssd1", label = "Samsung T7", rootPath = usbRoot.absolutePath),
        )
        val listing = source.browse(MediaSource.ROOT, 0).items
        assertEquals(1, listing.size)
        assertEquals("Anime_01", listing[0].title)
        assertTrue("STRM" in listing[0].badges)

        val info = source.playback(listing[0].id)
        assertEquals("https://cdn.example.com/ep01.mkv", info.url)
        assertEquals("Quest3S", info.headers["User-Agent"])
        assertTrue(strmFile.exists())
    }
}
