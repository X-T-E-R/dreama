package com.limelight.local.media

import com.limelight.local.WebDav
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class UnsupportedFormatSourcesTest {

    @Test
    fun webDavListsEveryKnownContainer() {
        for (ext in ContainerSupport.playableExtensions + ContainerSupport.unsupportedExtensions) {
            assertTrue(ext, WebDav.isVideo("Film.$ext"))
            assertTrue(ext, WebDav.isVideo("FILM.${ext.uppercase()}"))
        }
        for (name in listOf("Film.srt", "Film.nfo", "poster.jpg", "Film.strm", "Film")) {
            assertFalse(name, WebDav.isVideo(name))
        }
    }

    @Test
    fun webDavMarksUnsupportedFilesAndRefusesToPlayThem() = runBlocking {
        // No server: a file whose first bytes cannot be read stays refused (ContainerSnifferTest reads them)
        val src = WebDavSource(WebDav.Server("http://nas:5005", "u", "p", "NAS")) { null }
        val rm = src.detail("/dav/%E7%94%B5%E5%BD%B1/Old.rmvb")
        assertEquals("Old", rm.title)
        assertEquals(listOf("暂不支持 RMVB"), rm.badges)
        assertEquals("暂不支持 RMVB · 电影", rm.subtitle)
        try {
            src.playback("/dav/%E7%94%B5%E5%BD%B1/Old.rmvb")
            fail("played an RMVB")
        } catch (e: UnsupportedFormatException) {
            assertEquals("RMVB", e.formatName)
            assertEquals(ContainerSupport.message("RMVB"), e.message)
        }
        val mkv = src.detail("/dav/New.mkv")
        assertTrue(mkv.badges.isEmpty())
        assertFalse(mkv.subtitle.orEmpty().contains("暂不支持"))
        assertEquals("http://nas:5005/dav/New.mkv", src.playback("/dav/New.mkv").url)
    }
}
