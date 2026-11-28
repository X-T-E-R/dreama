package com.limelight.local.library

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class NfoParserTest {

    @Test
    fun parsesNormalMovieTvshowAndEpisodeNfosIgnoringRemoteThumbs() {
        val movieXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <movie>
              <title>流浪地球2</title>
              <originaltitle>The Wandering Earth II</originaltitle>
              <year>2023</year>
              <premiered>2023-01-22</premiered>
              <plot>太阳即将毁灭，人类在地球表面建造出巨大的推进器。</plot>
              <outline>简短梗概</outline>
              <runtime>173 min</runtime>
              <ratings>
                <rating name="imdb" max="10"><value>7.9</value><votes>28,000</votes></rating>
                <rating name="themoviedb" max="10" default="true"><value>8.1</value><votes>1,234</votes></rating>
              </ratings>
              <rating>6.5</rating>
              <uniqueid type="imdb">tt13539646</uniqueid>
              <uniqueid type="tmdb" default="true">842675</uniqueid>
              <uniqueid type="tvdb">999</uniqueid>
              <thumb aspect="poster">https://evil.example.com/poster.jpg</thumb>
              <genre>科幻</genre>
              <genre>冒险</genre>
              <genre>科幻</genre>
              <director>郭帆</director>
              <actor>
                <name>刘德华</name>
                <role>图恒宇</role>
                <order>1</order>
                <thumb>https://evil.example.com/actor2.jpg</thumb>
              </actor>
              <actor>
                <name>吴京</name>
                <role>刘培强</role>
                <order>0</order>
                <thumb>https://evil.example.com/actor1.jpg</thumb>
              </actor>
            </movie>
        """.trimIndent()

        val movie = NfoParser.parse(movieXml.toByteArray(StandardCharsets.UTF_8))!!
        assertEquals(NfoKind.MOVIE, movie.kind)
        assertEquals("流浪地球2", movie.title)
        assertEquals("The Wandering Earth II", movie.originalTitle)
        assertEquals(2023, movie.year)
        assertEquals("2023-01-22", movie.premiered)
        assertEquals("太阳即将毁灭，人类在地球表面建造出巨大的推进器。", movie.plot)
        assertEquals(173, movie.runtimeMin)
        assertEquals(8.1f, movie.rating!!, 0.001f)
        assertEquals(1234, movie.voteCount)
        assertEquals("842675", movie.tmdbId)
        assertEquals("tt13539646", movie.imdbId)
        assertEquals("999", movie.tvdbId)
        assertEquals(listOf("科幻", "冒险"), movie.genres)
        assertEquals(listOf("郭帆"), movie.directors)
        assertEquals(2, movie.actors.size)
        // Sorted by <order> ascending
        assertEquals("吴京", movie.actors[0].name)
        assertEquals("刘培强", movie.actors[0].role)
        assertEquals(0, movie.actors[0].order)
        assertEquals("刘德华", movie.actors[1].name)
        assertEquals("图恒宇", movie.actors[1].role)
        assertEquals(1, movie.actors[1].order)

        // Legacy IDs & outline fallback & episode details
        val epXml = """
            <episodedetails>
              <title>迷雾</title>
              <season>2</season>
              <episode>5</episode>
              <aired>2024-03-10</aired>
              <outline>潮汐退去后的真相。</outline>
              <runtime>48</runtime>
              <rating>8.4</rating>
              <tmdbid>555123</tmdbid>
              <imdbid>tt9876543</imdbid>
            </episodedetails>
        """.trimIndent()
        val ep = NfoParser.parseText(epXml)!!
        assertEquals(NfoKind.EPISODE, ep.kind)
        assertEquals("迷雾", ep.title)
        assertEquals(2, ep.season)
        assertEquals(5, ep.episode)
        assertEquals(2024, ep.year)
        assertEquals("2024-03-10", ep.premiered)
        assertEquals("潮汐退去后的真相。", ep.plot)
        assertEquals(48, ep.runtimeMin)
        assertEquals(8.4f, ep.rating!!, 0.001f)
        assertNull("Episode TMDB id must NOT populate show/movie tmdbId", ep.tmdbId)
        assertEquals("555123", ep.episodeTmdbId)
        assertEquals("tt9876543", ep.imdbId)

        // <episodedetails> with <uniqueid type="tmdb"> also maps to episodeTmdbId, never tmdbId
        val epUniqueId = NfoParser.parseText(
            """
            <episodedetails>
              <title>Pilot</title>
              <season>1</season>
              <episode>1</episode>
              <uniqueid type="tmdb">62085</uniqueid>
            </episodedetails>
            """.trimIndent(),
        )!!
        assertEquals(NfoKind.EPISODE, epUniqueId.kind)
        assertNull(epUniqueId.tmdbId)
        assertEquals("62085", epUniqueId.episodeTmdbId)

        // Legacy <id> with tt... vs digits: <tvshow><id>81189</id> is TVDB, NOT TMDB!
        val legacyImdb = NfoParser.parseText("<tvshow><title>潮汐表</title><id>tt1122334</id></tvshow>")!!
        assertEquals(NfoKind.SERIES, legacyImdb.kind)
        assertEquals("tt1122334", legacyImdb.imdbId)
        assertNull(legacyImdb.tmdbId)

        val legacyTvdb = NfoParser.parseText("<tvshow><title>Breaking Bad</title><year>2008</year><id>81189</id></tvshow>")!!
        assertEquals(NfoKind.SERIES, legacyTvdb.kind)
        assertEquals("Breaking Bad", legacyTvdb.title)
        assertEquals(2008, legacyTvdb.year)
        assertNull("Legacy numeric <tvshow><id> must NOT be treated as TMDB id", legacyTvdb.tmdbId)
        assertEquals("81189", legacyTvdb.tvdbId)

        val legacyTmdb = NfoParser.parseText("<movie><title>雾港</title><id>424242</id></movie>")!!
        assertEquals("424242", legacyTmdb.tmdbId)
    }

    @Test
    fun parsesUrlOnlyAndComboNfos() {
        val tmdbMovie = NfoParser.parseText("https://www.themoviedb.org/movie/12345")!!
        assertEquals(NfoKind.MOVIE, tmdbMovie.kind)
        assertEquals("12345", tmdbMovie.tmdbId)
        assertNull(tmdbMovie.imdbId)

        val tmdbTv = NfoParser.parseText("https://www.themoviedb.org/tv/67890-the-long-season")!!
        assertEquals(NfoKind.SERIES, tmdbTv.kind)
        assertEquals("67890", tmdbTv.tmdbId)

        val imdbBare = NfoParser.parseText("imdb.com/title/tt0133093/")!!
        assertEquals(NfoKind.UNKNOWN, imdbBare.kind)
        assertEquals("tt0133093", imdbBare.imdbId)
        assertNull(imdbBare.tmdbId)

        val combo = NfoParser.parseText(
            "<movie><title>雾港</title><year>2025</year></movie>\nhttps://www.themoviedb.org/movie/998877",
        )!!
        assertEquals(NfoKind.MOVIE, combo.kind)
        assertEquals("雾港", combo.title)
        assertEquals(2025, combo.year)
        assertEquals("998877", combo.tmdbId)
    }

    @Test
    fun decodesGb18030AndUtf8BomCorrectly() {
        val xml = """
            <?xml version="1.0" encoding="GB18030"?>
            <movie>
              <title>漫长的季节</title>
              <year>2023</year>
              <plot>东北小城桦林的往事。</plot>
              <uniqueid type="tmdb">222333</uniqueid>
            </movie>
        """.trimIndent()

        // GB18030 bytes (invalid UTF-8 -> must fall back to GB18030)
        val gbBytes = xml.toByteArray(Charset.forName("GB18030"))
        val fromGb = NfoParser.parse(gbBytes)!!
        assertEquals("漫长的季节", fromGb.title)
        assertEquals("东北小城桦林的往事。", fromGb.plot)
        assertEquals(2023, fromGb.year)
        assertEquals("222333", fromGb.tmdbId)

        // UTF-8 with BOM (EF BB BF)
        val utf8Body = xml.replace("GB18030", "UTF-8").toByteArray(StandardCharsets.UTF_8)
        val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + utf8Body
        val fromBom = NfoParser.parse(bomBytes)!!
        assertEquals("漫长的季节", fromBom.title)
        assertEquals("222333", fromBom.tmdbId)
    }

    @Test
    fun handlesMalformedAndGarbageInputsSafely() {
        assertNull(NfoParser.parse(ByteArray(0)))
        assertNull(NfoParser.parseText(""))
        assertNull(NfoParser.parseText("   \n\t  "))
        assertNull(NfoParser.parseText("not xml and no known url here"))
        assertNull(NfoParser.parseText("<movie><title>Truncated without closing tag"))
        // Inner self-closing tag must NOT fool the root closing-tag truncation check
        assertNull(NfoParser.parseText("<movie><title>Truncated</title><actor/>"))
        assertNull(NfoParser.parseText("<<<>>><<<"))
        assertNull(NfoParser.parseText("<unknownroot><title>Ignored</title></unknownroot>"))
        assertNull(NfoParser.parseText("<movie></movie>"))
        // Random binary garbage
        val binary = ByteArray(128) { i -> (0x80 + (i * 17) % 120).toByte() }
        assertNull(NfoParser.parse(binary))
    }

    @Test
    fun skipsOversizedNfoAbove1MbWithoutReadingEntireStream() {
        val header = "<movie><title>Big</title><plot>".toByteArray(StandardCharsets.UTF_8)
        val footer = "</plot></movie>".toByteArray(StandardCharsets.UTF_8)
        val padding = ByteArray(NfoParser.MAX_NFO_BYTES + 64) { 'a'.code.toByte() }
        val overByteArray = header + padding + footer
        assertTrue(overByteArray.size > NfoParser.MAX_NFO_BYTES)
        assertNull(NfoParser.parse(overByteArray))

        // Streaming check: 10 MB stream must abort right after crossing 1 MB + 1 byte
        val bytesRead = AtomicInteger(0)
        val hugeStream = object : InputStream() {
            private var remaining = 10 * 1024 * 1024
            override fun read(): Int {
                if (remaining <= 0) return -1
                remaining--
                bytesRead.incrementAndGet()
                return 'a'.code
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val n = minOf(len, remaining)
                b.fill('a'.code.toByte(), off, off + n)
                remaining -= n
                bytesRead.addAndGet(n)
                return n
            }
        }
        assertNull(NfoParser.parse(hugeStream))
        assertTrue(
            "Must stop reading right after 1 MiB cap (read=${bytesRead.get()})",
            bytesRead.get() <= NfoParser.MAX_NFO_BYTES + 8192,
        )

        // Exactly 1 MiB valid XML still parses
        val exactPadLen = NfoParser.MAX_NFO_BYTES - header.size - footer.size
        val exact1Mb = header + ByteArray(exactPadLen) { 'x'.code.toByte() } + footer
        assertEquals(NfoParser.MAX_NFO_BYTES, exact1Mb.size)
        val parsedExact = NfoParser.parse(ByteArrayInputStream(exact1Mb))
        assertEquals("Big", parsedExact?.title)
    }

    @Test
    fun blocksDtdExternalEntitiesAndBillionLaughsWithZeroFileOrNetworkAccess() {
        // 1. Local file XXE attempt
        val secretFile: File = Files.createTempFile("nfo-xxe-secret", ".txt").toFile()
        try {
            secretFile.writeText("TOP_SECRET_XXE_PAYLOAD_999")
            val xxeFileXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE movie [
                  <!ENTITY xxe SYSTEM "${secretFile.toURI()}">
                ]>
                <movie><title>&xxe;</title></movie>
            """.trimIndent()
            val res = NfoParser.parseText(xxeFileXml)
            assertNull("DTD/XXE NFO must be rejected", res)
        } finally {
            secretFile.delete()
        }

        // 2. External HTTP entity & external DTD against live MockWebServer -> 0 HTTP requests!
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("HTTP_SECRET_ENTITY"))
        server.enqueue(MockResponse().setBody("<!ENTITY x 'evil'>"))
        server.start()
        try {
            val baseUrl = server.url("/").toString()
            val xxeHttpXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE movie [
                  <!ENTITY xxe SYSTEM "${baseUrl}secret">
                ]>
                <movie><title>&xxe;</title></movie>
            """.trimIndent()
            assertNull(NfoParser.parseText(xxeHttpXml))

            val externalDtdXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE movie SYSTEM "${baseUrl}evil.dtd">
                <movie><title>Test</title></movie>
            """.trimIndent()
            assertNull(NfoParser.parseText(externalDtdXml))

            // Late DOCTYPE hidden after > 8 KB of leading whitespace/comments
            val paddedXxe = "<!-- " + "x".repeat(10_000) + " -->\n" + xxeHttpXml
            assertNull(NfoParser.parseText(paddedXxe))

            assertEquals("External entity / DTD must make ZERO HTTP requests", 0, server.requestCount)
        } finally {
            server.shutdown()
        }

        // 3. Billion laughs internal entity expansion DoS
        val billionLaughs = """
            <?xml version="1.0"?>
            <!DOCTYPE lolz [
              <!ENTITY lol "lol">
              <!ENTITY lol2 "&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;">
              <!ENTITY lol3 "&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;">
            ]>
            <movie><title>&lol3;</title></movie>
        """.trimIndent()
        assertNull(NfoParser.parseText(billionLaughs))
    }

    @Test
    fun allowsLiteralDoctypeInsidePlotAndJsoupNeverResolvesEntitiesEvenIfPreFilterBypassed() {
        // Literal `<!DOCTYPE` inside `<plot>` body (not in XML prolog) must NOT be rejected
        val bodyDoctypeXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <movie>
              <title>Web Documentary</title>
              <year>2024</year>
              <plot>Shows how &lt;!DOCTYPE html&gt; and <!DOCTYPE html> snippets appear in tutorials.</plot>
            </movie>
        """.trimIndent()
        val parsed = NfoParser.parseText(bodyDoctypeXml)
        assertEquals(NfoKind.MOVIE, parsed?.kind)
        assertEquals("Web Documentary", parsed?.title)
        assertEquals(2024, parsed?.year)

        // Directly invoke internal Jsoup XML parser (bypassing prolog regex) to prove Jsoup itself
        // makes ZERO file/network requests and does NOT expand custom entities.
        val secretFile: File = Files.createTempFile("nfo-jsoup-direct-xxe", ".txt").toFile()
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("HTTP_SECRET_SHOULD_NOT_LOAD"))
        server.start()
        try {
            secretFile.writeText("LOCAL_SECRET_SHOULD_NOT_LOAD")
            val baseUrl = server.url("/").toString()

            val fileXxe = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE movie [<!ENTITY xxe SYSTEM "${secretFile.toURI()}">]>
                <movie><title>&xxe;</title></movie>
            """.trimIndent()
            val directFileRes = NfoParser.parseXmlInternal(fileXxe)
            assertTrue(
                "Jsoup must NOT read local file entity",
                directFileRes?.title?.contains("LOCAL_SECRET_SHOULD_NOT_LOAD") != true,
            )

            val httpXxe = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE movie [<!ENTITY xxe SYSTEM "${baseUrl}leak">]>
                <movie><title>&xxe;</title></movie>
            """.trimIndent()
            val directHttpRes = NfoParser.parseXmlInternal(httpXxe)
            assertTrue(
                "Jsoup must NOT load HTTP entity",
                directHttpRes?.title?.contains("HTTP_SECRET_SHOULD_NOT_LOAD") != true,
            )
            assertEquals("Direct Jsoup parse must make ZERO HTTP requests", 0, server.requestCount)

            val billionLaughs = """
                <?xml version="1.0"?>
                <!DOCTYPE lolz [
                  <!ENTITY lol "EXPANDED_LAUGH">
                  <!ENTITY lol2 "&lol;&lol;&lol;&lol;&lol;">
                ]>
                <movie><title>&lol2;</title></movie>
            """.trimIndent()
            val directLaughRes = NfoParser.parseXmlInternal(billionLaughs)
            assertTrue(
                "Jsoup must NOT expand internal DTD entities",
                directLaughRes?.title?.contains("EXPANDED_LAUGH") != true,
            )
        } finally {
            server.shutdown()
            secretFile.delete()
        }
    }
}
