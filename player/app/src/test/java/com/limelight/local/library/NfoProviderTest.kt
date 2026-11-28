package com.limelight.local.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NfoProviderTest {

    @Test
    fun sidecarArtLocatorRoundTripsAndBuildsExpectedCacheKey() {
        val entry = SidecarEntry(
            name = "poster.jpg",
            path = "/Movies/%E9%9B%BE%E6%B8%AF/poster.jpg",
            modifiedAt = 1730000000000L,
            etag = "\"etag-v1\"",
        )
        val encoded = SidecarArtLocator.encode("webdav", entry)
        assertTrue(SidecarArtLocator.isSidecarUrl(encoded))
        assertFalse(SidecarArtLocator.isSidecarUrl("/tmdb_poster.jpg"))
        assertFalse(SidecarArtLocator.isSidecarUrl("https://image.tmdb.org/t/p/w342/a.jpg"))

        val decoded = SidecarArtLocator.decode(encoded)
        assertNotNull(decoded)
        assertEquals("webdav", decoded!!.sourceId)
        assertEquals("/Movies/%E9%9B%BE%E6%B8%AF/poster.jpg", decoded.path)
        assertEquals("\"etag-v1\"", decoded.version)
        assertEquals("webdav:/Movies/%E9%9B%BE%E6%B8%AF/poster.jpg:\"etag-v1\"", decoded.cacheKey())

        // Falls back to modifiedAt when etag is absent
        val localEntry = SidecarEntry(
            name = "fanart.png",
            path = "/storage/emulated/0/Movies/雾港/fanart.png",
            modifiedAt = 1730000001234L,
            etag = null,
        )
        val localDecoded = SidecarArtLocator.decode(SidecarArtLocator.encode("local", localEntry))!!
        assertEquals("local", localDecoded.sourceId)
        assertEquals("/storage/emulated/0/Movies/雾港/fanart.png", localDecoded.path)
        assertEquals("1730000001234", localDecoded.version)
    }

    @Test
    fun sidecarMatcherResolvesMovieFilesAndRestrictsMovieNfoToSingleVideoFolders() {
        val siblings = listOf(
            SidecarEntry("movie.nfo", "/m/movie.nfo"),
            SidecarEntry("POSTER.PNG", "/m/POSTER.PNG"),
            SidecarEntry("folder.jpg", "/m/folder.jpg"),
            SidecarEntry("backdrop.webp", "/m/backdrop.webp"),
        )

        // Single video in folder -> uses movie.nfo + poster.png + backdrop.webp (case-insensitive)
        val single = SidecarMatcher.findMovieSidecars(
            videoFileName = "雾港.2025.mkv",
            siblings = siblings,
            videoCountInFolder = 1,
        )
        assertEquals("/m/movie.nfo", single.nfo?.path)
        assertEquals("/m/POSTER.PNG", single.poster?.path)
        assertEquals("/m/backdrop.webp", single.backdrop?.path)

        // Multiple videos in same folder -> movie.nfo MUST NOT be used; folder-level poster/backdrop disabled when allowFolderArt=false
        val multi = SidecarMatcher.findMovieSidecars(
            videoFileName = "雾港.2025.mkv",
            siblings = siblings + listOf(
                SidecarEntry("雾港.2025.nfo", "/m/雾港.2025.nfo"),
                SidecarEntry("雾港.2025-poster.jpg", "/m/雾港.2025-poster.jpg"),
                SidecarEntry("雾港.2025-fanart.jpeg", "/m/雾港.2025-fanart.jpeg"),
            ),
            videoCountInFolder = 2,
            allowFolderArt = false,
        )
        assertEquals("/m/雾港.2025.nfo", multi.nfo?.path)
        assertEquals("/m/雾港.2025-poster.jpg", multi.poster?.path)
        assertEquals("/m/雾港.2025-fanart.jpeg", multi.backdrop?.path)

        val multiNoExact = SidecarMatcher.findMovieSidecars(
            videoFileName = "Other.2024.mkv",
            siblings = siblings,
            videoCountInFolder = 2,
            allowFolderArt = false,
        )
        assertNull("movie.nfo must not apply when folder has multiple distinct movies", multiNoExact.nfo)
        assertNull(multiNoExact.poster)
        assertNull(multiNoExact.backdrop)

        // Multi-part / multi-version of the SAME movie (allowFolderArt=true) DOES use movie.nfo & folder art
        val sameMovieMultiPart = SidecarMatcher.findMovieSidecars(
            videoFileName = "CD1.avi",
            siblings = siblings,
            videoCountInFolder = 2,
            allowFolderArt = true,
        )
        assertEquals("/m/movie.nfo", sameMovieMultiPart.nfo?.path)
        assertEquals("/m/POSTER.PNG", sameMovieMultiPart.poster?.path)
        assertEquals("/m/backdrop.webp", sameMovieMultiPart.backdrop?.path)
    }

    @Test
    fun webDavParseHttpDateSupportsAllFormatsThreadSafely() {
        val rfc1123 = com.limelight.local.WebDav.parseHttpDate("Mon, 20 Jan 2025 12:00:00 GMT")
        assertTrue(rfc1123 > 0L)
        assertEquals(rfc1123, com.limelight.local.WebDav.parseHttpDate("2025-01-20T12:00:00Z"))
        assertEquals(rfc1123, com.limelight.local.WebDav.parseHttpDate("2025-01-20T12:00:00+00:00"))
        assertEquals(rfc1123, com.limelight.local.WebDav.parseHttpDate("Mon Jan 20 12:00:00 2025"))
        assertTrue(com.limelight.local.WebDav.parseHttpDate("Monday, 20-Jan-25 12:00:00 GMT") > 0L)
        assertEquals(0L, com.limelight.local.WebDav.parseHttpDate("not-a-date"))
        assertEquals(0L, com.limelight.local.WebDav.parseHttpDate(null))

        // Verify thread-safe concurrent parsing across threads
        val threads = (1..8).map {
            Thread {
                repeat(200) {
                    assertEquals(rfc1123, com.limelight.local.WebDav.parseHttpDate("Mon, 20 Jan 2025 12:00:00 GMT"))
                }
            }.apply { start() }
        }
        threads.forEach { it.join() }
    }

    @Test
    fun sidecarMatcherResolvesShowSeasonAndEpisodeSidecars() {
        val showSiblings = listOf(
            SidecarEntry("TVShow.NFO", "/tv/TVShow.NFO"),
            SidecarEntry("cover.jpg", "/tv/cover.jpg"),
            SidecarEntry("fanart.png", "/tv/fanart.png"),
            SidecarEntry("season01-poster.jpg", "/tv/season01-poster.jpg"),
            SidecarEntry("season-specials-poster.webp", "/tv/season-specials-poster.webp"),
        )
        val show = SidecarMatcher.findShowSidecars(showSiblings)
        assertEquals("/tv/TVShow.NFO", show.tvshowNfo?.path)
        assertEquals("/tv/cover.jpg", show.poster?.path)
        assertEquals("/tv/fanart.png", show.backdrop?.path)
        assertEquals("/tv/season01-poster.jpg", show.seasonPosters[1]?.path)
        assertEquals("/tv/season-specials-poster.webp", show.seasonPosters[0]?.path)

        val seasonSiblings = listOf(
            SidecarEntry("folder.jpg", "/tv/S1/folder.jpg"),
            SidecarEntry("EP01.nfo", "/tv/S1/EP01.nfo"),
            SidecarEntry("EP01-thumb.jpg", "/tv/S1/EP01-thumb.jpg"),
        )
        assertEquals("/tv/S1/folder.jpg", SidecarMatcher.findSeasonFolderPoster(seasonSiblings)?.path)
        val ep = SidecarMatcher.findEpisodeSidecars("EP01.mkv", seasonSiblings)
        assertEquals("/tv/S1/EP01.nfo", ep.nfo?.path)
        assertEquals("/tv/S1/EP01-thumb.jpg", ep.thumb?.path)
    }

    @Test
    fun nfoProviderMapsDirectorsToStandardEnglishJobKeyAndPreservesActorOrder() {
        val nfo = NfoData(
            kind = NfoKind.MOVIE,
            title = "流浪地球2",
            originalTitle = "流浪地球2",
            year = 2023,
            plot = "地球推进器计划",
            runtimeMin = 173,
            rating = 8.1f,
            voteCount = 1200,
            tmdbId = "842675",
            imdbId = "tt13539646",
            genres = listOf("科幻", "冒险"),
            directors = listOf("郭帆"),
            actors = listOf(
                NfoActor("吴京", "刘培强", 0),
                NfoActor("刘德华", "图恒宇", 1),
            ),
        )
        val key = TitleKeys.tmdbMovie("842675")
        val title = NfoProvider.buildTitleEntity(
            titleKey = key,
            kind = TitleKind.MOVIE,
            nfo = nfo,
            fallbackTitle = "fallback",
            fallbackYear = 2022,
            posterUrl = "sidecar://webdav/1/poster.jpg",
            backdropUrl = "sidecar://webdav/1/fanart.jpg",
            fileAddedAt = 5_000L,
            nowMs = 10_000L,
            existing = null,
        )
        assertEquals("流浪地球2", title.title)
        assertEquals(2023, title.year)
        assertEquals("""["科幻","冒险"]""", title.genres)
        assertEquals("NFO", title.provider)
        assertEquals(5_000L, title.addedAt)
        assertEquals(5_000L, title.lastAddedAt)

        val people = NfoProvider.buildPeopleEntities(key, nfo)
        assertEquals(3, people.size)
        assertEquals("郭帆", people[0].name)
        assertEquals("Director", people[0].job)
        assertNull(people[0].role)
        assertEquals("吴京", people[1].name)
        assertEquals("刘培强", people[1].role)
        assertNull(people[1].job)
        assertEquals("刘德华", people[2].name)
        assertEquals("图恒宇", people[2].role)
    }
}
