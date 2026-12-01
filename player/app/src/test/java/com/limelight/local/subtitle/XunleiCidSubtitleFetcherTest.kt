package com.limelight.local.subtitle

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.Random

class XunleiCidSubtitleFetcherTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun smallFileBelow60KiBHashesEntireContent() {
        val data = ByteArray(12_345) { ((it * 31) and 0xFF).toByte() }
        val expected = sha1Upper(data)
        assertEquals(expected, XunleiCidSubtitleFetcher.computeCidFromBytes(data))

        val file = tmp.newFile("small.mkv").apply { writeBytes(data) }
        assertEquals(expected, XunleiCidSubtitleFetcher.computeCidFromFile(file))
    }

    @Test
    fun largeFileHashesExactThree20KiBSlices() {
        val size = 300_000 // > 61,440 bytes
        val data = ByteArray(size)
        Random(42L).nextBytes(data)

        val md = MessageDigest.getInstance("SHA-1")
        md.update(data, 0, 20_480)
        md.update(data, size / 3, 20_480)
        md.update(data, size - 20_480, 20_480)
        val expected = md.digest().joinToString("") { "%02X".format(it) }

        assertEquals(expected, XunleiCidSubtitleFetcher.computeCidFromBytes(data))

        val file = tmp.newFile("movie.mkv").apply { writeBytes(data) }
        assertEquals(expected, XunleiCidSubtitleFetcher.computeCidFromFile(file))
    }

    @Test
    fun exactThreshold61440UsesThreeSliceMode() {
        val size = 61_440
        val data = ByteArray(size) { (it % 251).toByte() }
        val cid = XunleiCidSubtitleFetcher.computeCidFromBytes(data)
        assertNotNull(cid)
        assertEquals(40, cid!!.length)
        assertTrue(cid.all { it in '0'..'9' || it in 'A'..'F' })
        // At exact 61,440, slices [0..20480), [20480..40960), [40960..61440) cover full file
        assertEquals(sha1Upper(data), cid)
    }

    @Test
    fun emptyFileReturnsNullCid() {
        assertNull(XunleiCidSubtitleFetcher.computeCidFromBytes(ByteArray(0)))
        val emptyFile = tmp.newFile("empty.mp4")
        assertNull(XunleiCidSubtitleFetcher.computeCidFromFile(emptyFile))
    }

    @Test
    fun httpRangeCidMatchesLocalCidWithAtMostThreeRangeGets() {
        val size = 250_000
        val data = ByteArray(size)
        Random(99L).nextBytes(data)
        val expectedCid = XunleiCidSubtitleFetcher.computeCidFromBytes(data)!!

        val server = MockWebServer()
        var rangeRequests = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                rangeRequests++
                val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(400)
                val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)
                    ?: return MockResponse().setResponseCode(400)
                val start = match.groupValues[1].toInt()
                val end = match.groupValues[2].toInt().coerceAtMost(size - 1)
                val slice = data.copyOfRange(start, end + 1)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$end/$size")
                    .setBody(okio.Buffer().write(slice))
            }
        }
        server.start()
        try {
            val fetcher = XunleiCidSubtitleFetcher()
            val cid = fetcher.computeCidFromHttp(server.url("/video.mkv").toString())
            assertEquals(expectedCid, cid)
            assertEquals(3, rangeRequests)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun parsesTrailingEmptyObjectAndLoneSurrogatesAndRanksChineseBilingualFirst() {
        // Real-world Xunlei quirks: trailing empty {}, lone UTF-16 surrogate \uD83D, mixed formats
        val rawJson = """
            {
              "sublist": [
                {
                  "scid": "eng1",
                  "sname": "Movie.2026.English.srt",
                  "surl": "http://subtitle.v.geilijiasu.com/eng1.srt",
                  "language": "en",
                  "rate": "4.8",
                  "svote": 40
                },
                {
                  "scid": "cht1",
                  "sname": "Movie.2026.繁体.srt",
                  "surl": "http://subtitle.v.geilijiasu.com/cht1.srt",
                  "language": "cht",
                  "rate": "4.5",
                  "svote": 20
                },
                {
                  "scid": "chs_srt",
                  "sname": "Movie.2026.简体中文\uD83D.srt",
                  "surl": "http://subtitle.v.geilijiasu.com/chs.srt",
                  "language": "chs",
                  "rate": "4.2",
                  "svote": 10
                },
                {
                  "scid": "bilingual_ass",
                  "sname": "Movie.2026.简英双语特效.ass",
                  "surl": "http://subtitle.v.geilijiasu.com/bi.ass",
                  "language": "chs&eng",
                  "rate": "4.6",
                  "svote": 30
                },
                {
                  "scid": "sup_ignored",
                  "sname": "Movie.2026.chs.sup",
                  "surl": "http://subtitle.v.geilijiasu.com/bad.sup",
                  "language": "chs"
                },
                {}
              ]
            }
        """.trimIndent()

        val ranked = XunleiCidSubtitleFetcher.parseAndRankResponse(rawJson)
        assertEquals(4, ranked.size)
        assertEquals("bilingual_ass", ranked[0].id)
        assertEquals("ass", ranked[0].format)
        assertEquals("chs_srt", ranked[1].id)
        assertEquals("cht1", ranked[2].id)
        assertEquals("eng1", ranked[3].id)
    }

    @Test
    fun fetchCandidatesByCidQueriesExpectedEndpoint() {
        val cid = "FB4E2AFF106112136DFC5ACC7339EB29D1EC0CF8"
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"sublist":[{"scid":"s1","sname":"demo.chs.ass","surl":"http://example.com/1.ass","language":"chs","rate":"5","svote":12},{}]}"""),
        )
        server.start()
        try {
            val fetcher = XunleiCidSubtitleFetcher(baseUrl = server.url("/").toString())
            val res = fetcher.fetchCandidatesByCid(cid)
            assertEquals(1, res.size)
            assertEquals("s1", res[0].id)
            val req = server.takeRequest()
            assertEquals("/subxl/$cid.json", req.path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun rejectsHttp200OnLargeFileAndHttp206WithoutContentRange() {
        val largeData = ByteArray(100_000) { (it % 199).toByte() }

        val server200 = MockWebServer()
        server200.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(largeData)))
        server200.start()
        try {
            assertNull(XunleiCidSubtitleFetcher().computeCidFromHttp(server200.url("/no-range.mkv").toString()))
        } finally {
            server200.shutdown()
        }

        val serverBad206 = MockWebServer()
        serverBad206.enqueue(
            MockResponse().setResponseCode(206).setBody(okio.Buffer().write(largeData.copyOfRange(0, 20_480))),
        )
        serverBad206.start()
        try {
            assertNull(XunleiCidSubtitleFetcher().computeCidFromHttp(serverBad206.url("/bad-206.mkv").toString()))
        } finally {
            serverBad206.shutdown()
        }
    }

    private fun sha1Upper(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02X".format(it) }
}
