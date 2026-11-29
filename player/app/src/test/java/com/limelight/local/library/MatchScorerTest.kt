package com.limelight.local.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchScorerTest {

    @Test
    fun exactMatchScoresFull1Point0() {
        val query = MatchQuery(title = "流浪地球2", year = 2023)
        val cand = MatchCandidate(id = "842675", title = "流浪地球2", originalTitle = "流浪地球2", year = 2023)
        val scored = MatchScorer.pickBest(query, listOf(cand))!!
        assertEquals(1.0f, scored.score, 0.0001f)
        assertEquals(MatchLevel.CONFIDENT, scored.level)
        assertTrue(scored.exactTitleMatch)
    }

    @Test
    fun yearOffByOneDeducts005AndRemainsConfident() {
        val query = MatchQuery(title = "流浪地球2", year = 2022)
        val cand = MatchCandidate(id = "842675", title = "流浪地球2", year = 2023)
        val scored = MatchScorer.pickBest(query, listOf(cand))!!
        assertEquals(0.95f, scored.score, 0.0001f)
        assertEquals(MatchLevel.CONFIDENT, scored.level)
    }

    @Test
    fun noYearUniqueMatchDeducts005AndRemainsConfident() {
        val query = MatchQuery(title = "雾港", year = null)
        val cand = MatchCandidate(id = "101", title = "雾港", year = 2025)
        val scored = MatchScorer.pickBest(query, listOf(cand))!!
        assertEquals(0.95f, scored.score, 0.0001f)
        assertEquals(MatchLevel.CONFIDENT, scored.level)
    }

    @Test
    fun noYearAmbiguousTwoSameNameWorksCappedAt075LowConfidence() {
        val query = MatchQuery(title = "雾港", year = null)
        val candidates = listOf(
            MatchCandidate(id = "201", title = "雾港", year = 2025),
            MatchCandidate(id = "202", title = "雾港", year = 1998),
        )
        val all = MatchScorer.scoreAll(query, candidates)
        assertEquals(2, all.size)
        assertEquals(0.75f, all[0].score, 0.0001f)
        assertEquals(0.75f, all[1].score, 0.0001f)
        assertEquals(MatchLevel.LOW_CONFIDENCE, all[0].level)
        // Preserves provider order on tie
        assertEquals("201", all[0].candidate.id)

        val best = MatchScorer.pickBest(query, candidates)!!
        assertEquals(0.75f, best.score, 0.0001f)
        assertEquals(MatchLevel.LOW_CONFIDENCE, best.level)
    }

    @Test
    fun chineseQueryHitsEnglishCandidateViaAltTitle() {
        val query = MatchQuery(title = "流浪地球2", altTitle = "The Wandering Earth II", year = 2023)
        val cand = MatchCandidate(id = "842675", title = "The Wandering Earth II", originalTitle = null, year = 2023)
        val best = MatchScorer.pickBest(query, listOf(cand))!!
        assertEquals(1.0f, best.score, 0.0001f)
        assertEquals(MatchLevel.CONFIDENT, best.level)
    }

    @Test
    fun remakeSameNameDifferentYearPicksMatchingYearAndPenalizesWrongYearBy030() {
        val query = MatchQuery(title = "雾港", year = 2025)
        val oldRemake = MatchCandidate(id = "1998-id", title = "雾港", year = 1998)
        val newRelease = MatchCandidate(id = "2025-id", title = "雾港", year = 2025)

        val scoredOldOnly = MatchScorer.scoreCandidate(query, oldRemake)
        assertEquals(0.70f, scoredOldOnly.score, 0.0001f)
        assertEquals(MatchLevel.LOW_CONFIDENCE, scoredOldOnly.level)

        val best = MatchScorer.pickBest(query, listOf(oldRemake, newRelease))!!
        assertEquals("2025-id", best.candidate.id)
        assertEquals(1.0f, best.score, 0.0001f)
        assertEquals(MatchLevel.CONFIDENT, best.level)
    }

    @Test
    fun matchesWhenOnlyOriginalTitleMatches() {
        val query = MatchQuery(title = "雾港", year = 2025)
        val cand = MatchCandidate(id = "301", title = "Fog Harbor", originalTitle = "雾港", year = 2025)
        val best = MatchScorer.pickBest(query, listOf(cand))!!
        assertEquals(1.0f, best.score, 0.0001f)
        assertEquals(MatchLevel.CONFIDENT, best.level)
        assertTrue(best.exactTitleMatch)
    }

    @Test
    fun normalizationContainmentEditDistanceAndThresholdsWorkAsSpecified() {
        // Fullwidth, punctuation, spaces, case ignored
        assertEquals(
            1.0,
            MatchScorer.titleSimilarity("Spider-Man: No Way Home!", "ＳＰＩＤＥＲＭＡＮ　no way home"),
            0.0001,
        )

        // Containment with length ratio >= 0.8 -> 0.9
        // "interstella" (11) vs "interstellar" (12) -> 11/12 = 0.916 >= 0.8
        assertEquals(0.9, MatchScorer.titleSimilarity("Interstella", "Interstellar"), 0.0001)
        // 0.9 - 0.05 = 0.85 exact float boundary -> CONFIDENT
        val boundary = MatchScorer.scoreCandidate(
            MatchQuery("Interstella", year = 2013),
            MatchCandidate("1", "Interstellar", year = 2014),
        )
        assertEquals(0.85f, boundary.score, 0.0001f)
        assertEquals(MatchLevel.CONFIDENT, boundary.level)

        // Containment with length ratio < 0.8 -> uses 1 - editDistance / maxLen
        // "star" (4) vs "starwars" (8) -> ratio 0.5 < 0.8 -> dist 4 -> 1 - 4/8 = 0.5
        assertEquals(0.5, MatchScorer.titleSimilarity("Star", "Star Wars"), 0.0001)

        // Score < 0.6 -> UNMATCHED and pickBest returns null
        val poor = MatchScorer.pickBest(
            MatchQuery("Completely Different Film", year = 2020),
            listOf(MatchCandidate("99", "雾港", year = 1998)),
        )
        assertNull(poor)

        // UNKNOWN title-like threshold (0.85): 0.75 ambiguous match must be rejected
        val unknownRejected = MatchScorer.pickBest(
            query = MatchQuery("雾港", year = null),
            candidates = listOf(
                MatchCandidate("1", "雾港", year = 2025),
                MatchCandidate("2", "雾港", year = 1998),
            ),
            minMatchThreshold = MatchScorer.THRESHOLD_CONFIDENT,
        )
        assertNull(unknownRejected)
    }

    @Test
    fun titleKeysFollowExactSpecFormats() {
        assertEquals("tmdb:movie:842675", TitleKeys.tmdbMovie("842675"))
        assertEquals("tmdb:tv:12345", TitleKeys.tmdbTv("12345"))
        assertEquals("meta:douban:movie:35267208", TitleKeys.pluginMovie("douban", "35267208"))
        assertEquals("meta:douban:tv:35460157", TitleKeys.pluginTv("douban", "35460157"))
        assertEquals("file:local:v:42", TitleKeys.unmatchedMovie("local", "v:42"))

        val k1 = TitleKeys.unmatchedSeries("webdav", "/剧集/潮汐表/", "潮汐表")
        val k2 = TitleKeys.unmatchedSeries("webdav", "/剧集/潮汐表", "潮汐表！")
        val k3 = TitleKeys.unmatchedSeries("local", "/剧集/潮汐表", "潮汐表")
        assertTrue(k1.startsWith("local:tv:webdav:"))
        assertEquals("local:tv:webdav:".length + 16, k1.length)
        assertEquals("Trailing slash and punctuation in title normalize to same local:tv key", k1, k2)
        assertNotEquals("Different sourceId produces different local:tv key", k1, k3)
        assertTrue(TitleKeys.isTmdbKey("tmdb:movie:1"))
        assertFalse(TitleKeys.isTmdbKey(k1))
        assertTrue(TitleKeys.isUnmatchedKey(k1))
        assertNotNull(TitleKeys.tmdbKindFromKey("tmdb:tv:99"))

        // preferredFileKey preserves sourceId case and round-trips slashes, colons, Unicode, %, and newlines
        val samples = listOf(
            "local" to "v:42",
            "plugin:MyJellyfin_1" to "Item/ABC:123",
            "webdav" to "/电影/流浪地球2 (2023)/movie.mkv",
            "CustomSource%Upper" to "path/with%20and\nnewline\r\nend",
        )
        for ((src, item) in samples) {
            val encoded = TitleKeys.preferredFileKey(src, item)
            val decoded = TitleKeys.parsePreferredFileKey(encoded)
            assertEquals("Round-trip failed for ($src, $item)", src to item, decoded)
            assertEquals("sourceId case must be preserved", src, decoded?.first)
        }
        assertNull(TitleKeys.parsePreferredFileKey(null))
        assertNull(TitleKeys.parsePreferredFileKey(""))
        assertNull(TitleKeys.parsePreferredFileKey("no-separator"))
        assertNull(TitleKeys.parsePreferredFileKey("a\nb\nc"))
        assertNull(TitleKeys.parsePreferredFileKey("bad%ZZ\nitem"))
    }
}
