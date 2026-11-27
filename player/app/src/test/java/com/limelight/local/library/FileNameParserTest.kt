package com.limelight.local.library

import com.limelight.local.media.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class FileNameParserTest {

    private data class SpecCase(
        val id: Int,
        val path: String,
        val expectedKind: GuessKind,
        val expectedTitle: String? = null,
        val expectedAltTitle: String? = null,
        val expectedYear: Int? = null,
        val expectedSeason: Int? = null,
        val expectedEpisode: Int? = null,
        val expectedEpisodeEnd: Int? = null,
        val expectedEdition: String? = null,
        val expectedPart: Int? = null,
        val expectedHeight: Int? = null,
        val expectedLooksLikeTitle: Boolean? = null,
        val expectedSkipped: Boolean = false,
        val checkAltTitle: Boolean = false,
        val checkYear: Boolean = false,
    )

    @Test
    fun specTableAll30CasesPass() {
        val cases = listOf(
            SpecCase(
                id = 1,
                path = "流浪地球2.The.Wandering.Earth.II.2023.2160p.WEB-DL.H265.DDP5.1-GROUP.mkv",
                expectedKind = GuessKind.MOVIE,
                expectedTitle = "流浪地球2",
                expectedAltTitle = "The Wandering Earth II",
                checkAltTitle = true,
                expectedYear = 2023,
                checkYear = true,
                expectedHeight = 2160,
            ),
            SpecCase(
                id = 2,
                path = "【字幕组】[漫长的季节][第05集][1080P].mp4",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "漫长的季节",
                expectedSeason = 1,
                expectedEpisode = 5,
                expectedHeight = 1080,
            ),
            SpecCase(
                id = 3,
                path = "[FOG] 雾中 第03话 (1080p).mkv",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "雾中",
                expectedSeason = 1,
                expectedEpisode = 3,
                expectedHeight = 1080,
            ),
            SpecCase(
                id = 4,
                path = "[SomeSubs][远山][05][1080p][CHS].mp4",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "远山",
                expectedSeason = 1,
                expectedEpisode = 5,
                expectedHeight = 1080,
            ),
            SpecCase(
                id = 5,
                path = "[SomeSubs] 远山 - 05 [1080p].mkv",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "远山",
                expectedSeason = 1,
                expectedEpisode = 5,
                expectedHeight = 1080,
            ),
            SpecCase(
                id = 6,
                path = "Tide.Table.S02E05.1080p.WEB.mkv",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "Tide Table",
                expectedSeason = 2,
                expectedEpisode = 5,
                expectedHeight = 1080,
            ),
            SpecCase(
                id = 7,
                path = "The.Long.Season.S01E01-E02.2160p.mkv",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "The Long Season",
                expectedSeason = 1,
                expectedEpisode = 1,
                expectedEpisodeEnd = 2,
                expectedHeight = 2160,
            ),
            SpecCase(
                id = 8,
                path = "三体 第一季 第12集 4K.mp4",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "三体",
                expectedSeason = 1,
                expectedEpisode = 12,
                expectedHeight = 2160,
            ),
            SpecCase(
                id = 9,
                path = "狂飙.EP08.2023.4K.WEB-DL.mp4",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "狂飙",
                expectedSeason = 1,
                expectedEpisode = 8,
                expectedYear = 2023,
                checkYear = true,
                expectedHeight = 2160,
            ),
            SpecCase(
                id = 10,
                path = "长安十二时辰.Ep.24.mp4",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "长安十二时辰",
                expectedSeason = 1,
                expectedEpisode = 24,
            ),
            SpecCase(
                id = 11,
                path = "某剧 第05話.mkv",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "某剧",
                expectedSeason = 1,
                expectedEpisode = 5,
            ),
            SpecCase(
                id = 12,
                path = "My Show 1x05.mkv",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "My Show",
                expectedSeason = 1,
                expectedEpisode = 5,
            ),
            SpecCase(
                id = 13,
                path = "Movie.Name.1920x1080.mkv",
                expectedKind = GuessKind.MOVIE,
                expectedTitle = "Movie Name",
                expectedHeight = 1080,
            ),
            SpecCase(
                id = 14,
                path = "Some.Show.S00E03.mkv",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "Some Show",
                expectedSeason = 0,
                expectedEpisode = 3,
            ),
            SpecCase(
                id = 15,
                path = "剧集/潮汐表/第二季/EP05.mkv",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "潮汐表",
                expectedSeason = 2,
                expectedEpisode = 5,
            ),
            SpecCase(
                id = 16,
                path = "剧集/潮汐表/Season 1/05.mkv",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "潮汐表",
                expectedSeason = 1,
                expectedEpisode = 5,
            ),
            SpecCase(
                id = 17,
                path = "剧集/某剧/Specials/01.mkv",
                expectedKind = GuessKind.EPISODE,
                expectedTitle = "某剧",
                expectedSeason = 0,
                expectedEpisode = 1,
            ),
            SpecCase(
                id = 18,
                path = "电影/雾港 (2025)/雾港.mkv",
                expectedKind = GuessKind.MOVIE,
                expectedTitle = "雾港",
                expectedYear = 2025,
                checkYear = true,
            ),
            SpecCase(
                id = 19,
                path = "电影/雾港 (2025)/movie.mkv",
                expectedKind = GuessKind.MOVIE,
                expectedTitle = "雾港",
                expectedYear = 2025,
                checkYear = true,
            ),
            SpecCase(
                id = 20,
                path = "2001.A.Space.Odyssey.1968.1080p.BluRay.x264.mkv",
                expectedKind = GuessKind.MOVIE,
                expectedTitle = "2001 A Space Odyssey",
                expectedYear = 1968,
                checkYear = true,
                expectedHeight = 1080,
            ),
            SpecCase(
                id = 21,
                path = "1917.2019.2160p.UHD.BluRay.mkv",
                expectedKind = GuessKind.MOVIE,
                expectedTitle = "1917",
                expectedYear = 2019,
                checkYear = true,
                expectedHeight = 2160,
            ),
            SpecCase(
                id = 22,
                path = "Movie.Name.2019.Extended.Cut.1080p.mkv",
                expectedKind = GuessKind.MOVIE,
                expectedTitle = "Movie Name",
                expectedYear = 2019,
                checkYear = true,
                expectedEdition = "Extended",
                expectedHeight = 1080,
            ),
            SpecCase(
                id = 23,
                path = "流浪地球２（２０２３）.mkv",
                expectedKind = GuessKind.MOVIE,
                expectedTitle = "流浪地球2",
                expectedYear = 2023,
                checkYear = true,
            ),
            SpecCase(
                id = 24,
                path = "让子弹飞.mkv",
                expectedKind = GuessKind.UNKNOWN,
                expectedTitle = "让子弹飞",
                expectedLooksLikeTitle = true,
            ),
            SpecCase(
                id = 25,
                path = "雾港.Wu.Gang.2160p.UHD.BluRay.x265-FOG.mkv",
                expectedKind = GuessKind.MOVIE,
                expectedTitle = "雾港",
                expectedAltTitle = "Wu Gang",
                checkAltTitle = true,
                expectedYear = null,
                checkYear = true,
                expectedHeight = 2160,
            ),
            SpecCase(
                id = 26,
                path = "老电影/未命名/CD2.avi",
                expectedKind = GuessKind.UNKNOWN,
                expectedLooksLikeTitle = false,
                expectedPart = 2,
            ),
            SpecCase(
                id = 27,
                path = "VID_20250812_1930.mp4",
                expectedKind = GuessKind.OTHER,
            ),
            SpecCase(
                id = 28,
                path = "2019.12.31 跨年.mov",
                expectedKind = GuessKind.OTHER,
            ),
            SpecCase(
                id = 29,
                path = "Lecture 07 - Fourier.mp4",
                expectedKind = GuessKind.UNKNOWN,
                expectedTitle = "Lecture 07 - Fourier",
                expectedLooksLikeTitle = true,
            ),
            SpecCase(
                id = 30,
                path = "Extras/Behind the Scenes.mkv",
                expectedKind = GuessKind.OTHER,
                expectedSkipped = true,
            ),
            SpecCase(
                id = 30,
                path = "movie-trailer.mkv",
                expectedKind = GuessKind.OTHER,
                expectedSkipped = true,
            ),
            SpecCase(
                id = 30,
                path = "sample.mkv",
                expectedKind = GuessKind.OTHER,
                expectedSkipped = true,
            ),
        )

        for (c in cases) {
            val got = FileNameParser.parsePath(c.path, currentYear = 2026)
            val label = "Case #${c.id} (${c.path}) -> $got"
            assertEquals("$label skipped", c.expectedSkipped, got.skipped)
            if (c.expectedSkipped) continue
            assertEquals("$label kind", c.expectedKind, got.kind)
            if (c.expectedTitle != null) {
                assertEquals("$label title", c.expectedTitle, got.title)
            }
            if (c.checkAltTitle) {
                assertEquals("$label altTitle", c.expectedAltTitle, got.altTitle)
            }
            if (c.checkYear) {
                assertEquals("$label year", c.expectedYear, got.year)
            }
            if (c.expectedSeason != null) {
                assertEquals("$label season", c.expectedSeason, got.season)
            }
            if (c.expectedEpisode != null) {
                assertEquals("$label episode", c.expectedEpisode, got.episode)
            }
            if (c.expectedEpisodeEnd != null) {
                assertEquals("$label episodeEnd", c.expectedEpisodeEnd, got.episodeEnd)
            }
            if (c.expectedEdition != null) {
                assertEquals("$label edition", c.expectedEdition, got.edition)
            }
            if (c.expectedPart != null) {
                assertEquals("$label part", c.expectedPart, got.part)
            }
            if (c.expectedHeight != null) {
                assertEquals("$label height", c.expectedHeight, got.height)
            }
            if (c.expectedLooksLikeTitle != null) {
                assertEquals("$label looksLikeTitle", c.expectedLooksLikeTitle, got.looksLikeTitle)
            }
        }
    }

    @Test
    fun additionalEdgeCasesCoverAllSpecRules() {
        // S01E01E02 & S01.E02
        val doubleEp = FileNameParser.parse("Dark.S01E01E02.1080p.WEB-DL.mkv")
        assertEquals(GuessKind.EPISODE, doubleEp.kind)
        assertEquals("Dark", doubleEp.title)
        assertEquals(1, doubleEp.season)
        assertEquals(1, doubleEp.episode)
        assertEquals(2, doubleEp.episodeEnd)

        val dotEp = FileNameParser.parse("Dark.S01.E02.1080p.mkv")
        assertEquals(GuessKind.EPISODE, dotEp.kind)
        assertEquals(1, dotEp.season)
        assertEquals(2, dotEp.episode)

        // Reverse bilingual order (Latin first, CJK second) & preserved (上)
        val revBi = FileNameParser.parse("The.Wandering.Earth.II.流浪地球2.2023.1080p.mkv")
        assertEquals(GuessKind.MOVIE, revBi.kind)
        assertEquals("流浪地球2", revBi.title)
        assertEquals("The Wandering Earth II", revBi.altTitle)
        assertEquals(2023, revBi.year)

        val redCliff = FileNameParser.parse("赤壁(上).Red.Cliff.2008.1080p.BluRay.x265.HDR10+.mkv")
        assertEquals(GuessKind.MOVIE, redCliff.kind)
        assertEquals("赤壁(上)", redCliff.title)
        assertEquals("Red Cliff", redCliff.altTitle)
        assertEquals(2008, redCliff.year)
        assertEquals("HEVC", redCliff.codec)
        assertEquals("HDR10+", redCliff.hdr)

        // WALL-E 2008 must NOT misparse `E 2008` as Episode 2008
        val walle = FileNameParser.parse("WALL-E.2008.1080p.BluRay.x264.mkv")
        assertEquals(GuessKind.MOVIE, walle.kind)
        assertEquals("WALL-E", walle.title)
        assertEquals(2008, walle.year)
        assertNull(walle.episode)
        assertEquals("AVC", walle.codec)

        // Leading sole year kept as title
        val soleYear = FileNameParser.parse("1917.1080p.BluRay.mkv")
        assertEquals(GuessKind.MOVIE, soleYear.kind)
        assertEquals("1917", soleYear.title)
        assertNull(soleYear.year)

        // Generic 16+ hex filename inherits folder title & year
        val hexFile = FileNameParser.parse("a1b2c3d4e5f60708.mkv", folderPath = "Movies/沙丘 (2021)")
        assertEquals(GuessKind.MOVIE, hexFile.kind)
        assertEquals("沙丘", hexFile.title)
        assertEquals(2021, hexFile.year)

        val cnGeneric = FileNameParser.parse("正片.mp4", folderPath = "电影/黑客帝国 (1999)")
        assertEquals(GuessKind.MOVIE, cnGeneric.kind)
        assertEquals("黑客帝国", cnGeneric.title)
        assertEquals(1999, cnGeneric.year)

        // Local camera & screenrecord folders -> OTHER only for LOCAL source
        assertEquals(
            GuessKind.OTHER,
            FileNameParser.parse("Trip.2024.1080p.mp4", folderPath = "DCIM/Camera", sourceKind = SourceKind.LOCAL).kind,
        )
        assertEquals(
            GuessKind.OTHER,
            FileNameParser.parse("Clip.2024.mp4", folderPath = "Screenshots", sourceKind = SourceKind.LOCAL).kind,
        )
        assertEquals(
            GuessKind.OTHER,
            FileNameParser.parse("Demo.2024.mp4", folderPath = "Movies/screenrecord", sourceKind = SourceKind.LOCAL).kind,
        )
        assertEquals(
            GuessKind.OTHER,
            FileNameParser.parse("20250812_193000.mp4").kind,
        )
        assertEquals(
            GuessKind.OTHER,
            FileNameParser.parse("DJI_0042.MP4").kind,
        )
        assertEquals(
            GuessKind.OTHER,
            FileNameParser.parse("Screen Recording 2025.mov").kind,
        )
        assertEquals(
            GuessKind.OTHER,
            FileNameParser.parse("头显录屏.mp4").kind,
        )

        // Skip folders & files (and verify non-skip false positives!)
        assertTrue(FileNameParser.parse("a.mkv", folderPath = "Show/.actors").skipped)
        assertTrue(FileNameParser.parse("a.mkv", folderPath = "Movies/@eaDir/sub").skipped)
        assertTrue(FileNameParser.parse("a.mkv", folderPath = "#recycle").skipped)
        assertTrue(FileNameParser.parse("a.mkv", folderPath = ".@__thumb").skipped)
        assertTrue(FileNameParser.parse("a.mkv", folderPath = "\$RECYCLE.BIN").skipped)
        assertTrue(FileNameParser.parse("a.mkv", folderPath = "Movies/.hidden").skipped)
        assertTrue(FileNameParser.parse("a.mkv", folderPath = "Movies/Featurettes").skipped)
        assertTrue(FileNameParser.parse("movie-sample.mkv").skipped)
        assertTrue(FileNameParser.parse("movie.sample.mkv").skipped)
        assertFalse(FileNameParser.parse("Trailer.Park.Boys.S01E01.mkv").skipped)
        assertFalse(FileNameParser.parse("resample.2020.1080p.mkv").skipped)

        // Director's Cut, IMAX, DoVi, AV1, multi-part with movie year
        val dc = FileNameParser.parse("Blade.Runner.1982.Director's.Cut.2160p.DoVi.AV1.Part1.mkv")
        assertEquals(GuessKind.MOVIE, dc.kind)
        assertEquals("Blade Runner", dc.title)
        assertEquals(1982, dc.year)
        assertEquals("Director's Cut", dc.edition)
        assertEquals("DV", dc.hdr)
        assertEquals("AV1", dc.codec)
        assertEquals(1, dc.part)

        // Chinese numerals
        assertEquals(1, FileNameParser.parseChineseOrArabicInt("一"))
        assertEquals(2, FileNameParser.parseChineseOrArabicInt("两"))
        assertEquals(10, FileNameParser.parseChineseOrArabicInt("十"))
        assertEquals(15, FileNameParser.parseChineseOrArabicInt("十五"))
        assertEquals(20, FileNameParser.parseChineseOrArabicInt("二十"))
        assertEquals(37, FileNameParser.parseChineseOrArabicInt("三十七"))
        assertEquals(99, FileNameParser.parseChineseOrArabicInt("九十九"))
        assertEquals(100, FileNameParser.parseChineseOrArabicInt("一百"))
        assertEquals(105, FileNameParser.parseChineseOrArabicInt("一百零五"))
        assertEquals(105, FileNameParser.parseChineseOrArabicInt("一百〇五"))
        assertEquals(218, FileNameParser.parseChineseOrArabicInt("两百一十八"))
        assertEquals(5, FileNameParser.parseChineseOrArabicInt("零五"))

        // Season 0 specials via SP / OVA / 特别篇
        val sp = FileNameParser.parse("某番.SP02.1080p.mkv")
        assertEquals(GuessKind.EPISODE, sp.kind)
        assertEquals("某番", sp.title)
        assertEquals(0, sp.season)
        assertEquals(2, sp.episode)
    }

    @Test
    fun fuzzTestRandomAndAdversarialFilenamesFastAndNeverCrashes() {
        val rng = Random(0xD3F71234L)
        val alphabet = listOf(
            "a", "b", "Z", "0", "1", "9", ".", "_", "-", " ", "[", "]", "(", ")", "【", "】",
            "（", "）", "第", "季", "集", "话", "一", "十", "百", "零", "两", "流", "浪", "地", "球",
            "S01E02", "1080p", "2160p", "4K", "BluRay", "H.265", "DDP5.1", "2023", "1999",
            "CD2", "EP", "x", "Extended", "字幕组", "CHS", "/", "\\", "@", "!", "🔥", "\u0000", "\t",
        )
        val adversarial = listOf(
            "",
            "   ",
            ".mkv",
            "....mkv",
            "[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[.mkv",
            "((((((((((((((((((((((((((((((((.mp4",
            "-".repeat(500) + ".mkv",
            "0".repeat(500) + ".mkv",
            "S01E" + "9".repeat(200) + ".mkv",
            "第" + "百".repeat(100) + "集.mkv",
            "a.".repeat(1500) + "mkv",
            "a/".repeat(200) + "EP01.mkv",
            "【".repeat(200) + "】".repeat(200) + ".mp4",
            "1920x1080x720x480x2160.mkv",
            "2001.2002.2003.2004.2005.2006.mkv",
        )

        val generated = ArrayList<Pair<String, String>>(2500 + adversarial.size)
        for (a in adversarial) {
            generated += a to ""
        }
        repeat(2500) {
            val tokenCount = rng.nextInt(1, 24)
            val sb = StringBuilder()
            repeat(tokenCount) {
                sb.append(alphabet[rng.nextInt(alphabet.size)])
            }
            if (rng.nextBoolean()) {
                sb.append(if (rng.nextBoolean()) ".mkv" else ".mp4")
            }
            val folderDepth = rng.nextInt(0, 5)
            val folder = (0 until folderDepth).joinToString("/") {
                val fLen = rng.nextInt(1, 6)
                buildString { repeat(fLen) { append(alphabet[rng.nextInt(alphabet.size)]) } }
            }
            generated += sb.toString() to folder
        }

        // Warmup JIT
        repeat(200) { idx ->
            val (f, d) = generated[idx % generated.size]
            FileNameParser.parse(f, d)
        }

        val startNs = System.nanoTime()
        for ((file, folder) in generated) {
            val parsed = FileNameParser.parse(file, folder)
            assertNotNull(parsed)
            if (parsed.kind == GuessKind.EPISODE) {
                assertNotNull("EPISODE must have episode number for '$file'", parsed.episode)
                assertNotNull("EPISODE must have season number for '$file'", parsed.season)
            }
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        val avgMs = elapsedMs / generated.size
        assertTrue(
            "Average parse time must be < 1.0 ms per filename (got %.4f ms over %d files, total %.1f ms)"
                .format(avgMs, generated.size, elapsedMs),
            avgMs < 1.0,
        )
    }
}
