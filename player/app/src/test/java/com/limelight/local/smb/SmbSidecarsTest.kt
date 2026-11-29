package com.limelight.local.smb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InterruptedIOException

class SmbSidecarsTest {

    private val folder = "/电影/Spirited Away (2001)"
    private val video = "$folder/千と千尋の神隠し 2001.mkv"
    private val listings = mutableListOf<Pair<String, String>>()

    private fun entry(name: String, dir: Boolean = false) = SmbEntry(name, "$folder/$name", dir, 10, 0)

    private val siblings = listOf(
        entry("千と千尋の神隠し 2001.mkv"),
        entry("千と千尋の神隠し 2001.srt"),
        entry("千と千尋の神隠し 2001.zh-CN.ASS"),
        entry("千と千尋の神隠し 2001.en.vtt"),
        entry("千と千尋の神隠し 2001.ssa"),
        entry("千と千尋の神隠し 2001.nfo"),
        entry("千と千尋の神隠し 2001.srt.bak"),
        entry("other film.srt"),
        entry("千と千尋の神隠し 2001.srt", dir = true).copy(path = "$folder/subs"),
    )

    private fun discover(url: String?, resolve: (SmbPaths.Parsed) -> SmbServerConfig? = { TEST_CFG }) =
        SmbSidecars.discoverSubtitles(url, resolve) { cfg, dir ->
            listings += cfg.id to dir
            siblings
        }

    @Test
    fun findsSameStemSubtitlesWithLanguageSuffixesInOneListing() {
        val found = discover(TEST_CFG.urlFor(video))
        assertEquals(listOf("smb-test" to folder), listings)
        assertEquals(
            listOf(
                "千と千尋の神隠し 2001.en.vtt",
                "千と千尋の神隠し 2001.srt",
                "千と千尋の神隠し 2001.ssa",
                "千と千尋の神隠し 2001.zh-CN.ASS",
            ),
            found.map { it.displayName },
        )
        val zh = found.single { it.languageSuffix == "zh-CN" }
        assertEquals("ass", zh.extension)
        assertEquals(null, found.single { it.extension == "srt" }.languageSuffix)
        // Each entry opens through the same source, never with credentials in the URL
        for (e in found) {
            val p = SmbPaths.parse(e.uriString)!!
            assertEquals("smb-test", p.sourceId)
            assertEquals("影视", p.share)
            assertEquals("$folder/${e.displayName}", p.path)
            assertTrue(!e.uriString.contains("alice"))
        }
    }

    @Test
    fun nothingToFindIsQuietAndNeverThrows() {
        assertEquals(emptyList<Any>(), discover(null))
        assertEquals(emptyList<Any>(), discover("https://example.invalid/a.mkv"))
        assertEquals(emptyList<Any>(), discover(TEST_CFG.urlFor(video)) { null })
        assertEquals(emptyList<Any>(), discover(TEST_CFG.urlFor("$folder/noext")))
        assertTrue("no listing without a stem or a source", listings.isEmpty())
        val failing = SmbSidecars.discoverSubtitles(TEST_CFG.urlFor(video), { TEST_CFG }) { _, _ ->
            throw SmbException(SmbFailure.ACCESS_DENIED, "x")
        }
        assertEquals(emptyList<Any>(), failing)
    }

    @Test
    fun aCancelledListingStaysCancelled() {
        try {
            SmbSidecars.discoverSubtitles(TEST_CFG.urlFor(video), { TEST_CFG }) { _, _ -> throw InterruptedIOException() }
            fail()
        } catch (e: InterruptedIOException) {
            // expected
        }
    }
}
