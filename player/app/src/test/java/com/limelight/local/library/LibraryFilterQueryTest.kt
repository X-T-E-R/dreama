package com.limelight.local.library

import android.app.Application
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WatchProgress
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Comprehensive Robolectric + real SQLite verification of the merged-library multi-dimensional
 * query engine (`WallDatabase` v6, `LibraryFilterSpec`, `LibraryQueryBuilder`, `LibraryQueryEngine`).
 *
 * Uses 100% SFW Blender Open Movies fixtures (`Sintel`, `Tears of Steel`, `Big Buck Bunny`,
 * `Cosmos Laundromat`, `Spring`, `Charge`, `Elephants Dream`, `Sprite Fright`, `Agent 327`, `Hero`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryFilterQueryTest {

    private lateinit var app: Application
    private lateinit var db: WallDatabase
    private lateinit var engine: LibraryQueryEngine

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        engine = LibraryQueryEngine(db)
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
    }

    @Test
    fun parseGenres_strictlyFiltersNonStringsTrimsAndDeduplicates() {
        assertEquals(
            listOf("Sci-Fi", "Adventure"),
            LibraryFormatting.parseGenres("""[" Sci-Fi ", 42, true, false, null, {"a":1}, [1], "", "   ", "Sci-Fi", "Adventure"]"""),
        )
        assertTrue(LibraryFormatting.parseGenres(null).isEmpty())
        assertTrue(LibraryFormatting.parseGenres("").isEmpty())
        assertTrue(LibraryFormatting.parseGenres("[]").isEmpty())
        assertTrue(LibraryFormatting.parseGenres("""{"genre":"Sci-Fi"}""").isEmpty())
        assertTrue(LibraryFormatting.parseGenres("[broken").isEmpty())
    }

    @Test
    fun keywordSearch_matchesTitleOriginalOverviewPeopleFileNameParsedTitleAndEscapesWildcards() = runBlocking {
        seedMovie(
            key = "tmdb:movie:sintel",
            title = "Sintel",
            originalTitle = "Durian Open Movie",
            overview = "A lonely warrior searches the frozen peaks for a baby dragon named Scales.",
            year = 2010,
            genres = listOf("Fantasy", "Adventure"),
            people = listOf("Colin Levy", "Halina Reijn"),
            files = listOf(
                file(source = "nas_a", item = "sintel_1080", fileName = "Sintel.2010.1080p.mkv", parsedTitle = "Sintel"),
                file(source = "nas_b", item = "sintel_dir", fileName = "Sintel.DirectorsCut.4K.mkv", parsedTitle = "Sintel Special"),
            ),
        )
        seedMovie(
            key = "tmdb:movie:charge",
            title = "100% Charge_v2",
            originalTitle = "Project\\Heist",
            overview = "An elderly scavenger breaks into a high-voltage battery depot.",
            year = 2022,
            genres = listOf("Action", "Sci-Fi"),
            people = listOf("Hjalti Hjalmarsson"),
            files = listOf(
                file(source = "nas_a", item = "charge_4k", fileName = "Charge.2022.2160p.mkv", parsedTitle = "Charge_2022", parsedAltTitle = "BatteryRun"),
            ),
        )
        seedMovie(
            key = "tmdb:movie:charge_decoy",
            title = "1000 ChargeXv2",
            originalTitle = "ProjectXHeist",
            overview = "Decoy title that must NOT match escaped wildcards.",
            year = 2023,
            genres = listOf("Action"),
            files = listOf(
                file(source = "nas_a", item = "decoy_1", fileName = "Decoy.2023.mkv", parsedTitle = "Decoy"),
            ),
        )

        // Match by title
        assertEquals(listOf("tmdb:movie:sintel"), movieKeys(LibraryFilterSpec(query = "sintel")))
        // Match by originalTitle
        assertEquals(listOf("tmdb:movie:sintel"), movieKeys(LibraryFilterSpec(query = "Durian")))
        // Match by overview (P1-3)
        assertEquals(listOf("tmdb:movie:sintel"), movieKeys(LibraryFilterSpec(query = "baby dragon")))
        assertEquals(listOf("tmdb:movie:charge"), movieKeys(LibraryFilterSpec(query = "battery depot")))
        // Match by people.name
        assertEquals(listOf("tmdb:movie:sintel"), movieKeys(LibraryFilterSpec(query = "Halina")))
        assertEquals(listOf("tmdb:movie:charge"), movieKeys(LibraryFilterSpec(query = "Hjalti")))
        // Match by fileName & parsedAltTitle
        assertEquals(listOf("tmdb:movie:sintel"), movieKeys(LibraryFilterSpec(query = "DirectorsCut")))
        assertEquals(listOf("tmdb:movie:charge"), movieKeys(LibraryFilterSpec(query = "BatteryRun")))
        // Filename search respects sourceIds (nas_a has no DirectorsCut file!)
        assertTrue(movieKeys(LibraryFilterSpec(query = "DirectorsCut", sourceIds = setOf("nas_a"))).isEmpty())
        assertEquals(
            listOf("tmdb:movie:sintel"),
            movieKeys(LibraryFilterSpec(query = "DirectorsCut", sourceIds = setOf("nas_b"))),
        )

        // LIKE wildcard escaping: %, _, \
        assertEquals(listOf("tmdb:movie:charge"), movieKeys(LibraryFilterSpec(query = "100%")))
        assertEquals(listOf("tmdb:movie:charge"), movieKeys(LibraryFilterSpec(query = "Charge_v2")))
        assertEquals(listOf("tmdb:movie:charge"), movieKeys(LibraryFilterSpec(query = "Project\\Heist")))
    }

    @Test
    fun multiGenreAndSourceSpecColocation_preventsCrossSourceAndResolutionFalsePositives() = runBlocking {
        // Sintel: nas_a has 1080p SDR, nas_b has 4K HDR10
        seedMovie(
            key = "tmdb:movie:sintel",
            title = "Sintel",
            year = 2010,
            genres = listOf("Fantasy", "Adventure", "Animation"),
            files = listOf(
                file(source = "nas_a", item = "sintel_1080", fileName = "Sintel.1080p.mkv", height = 1080, hdr = "SDR"),
                file(source = "nas_b", item = "sintel_4k", fileName = "Sintel.2160p.HDR10.mkv", height = 2160, hdr = "HDR10"),
            ),
        )
        // Tears of Steel: 4K SDR copy + 1080p DV copy (must NOT match 4K+HDR together!)
        seedMovie(
            key = "tmdb:movie:tears",
            title = "Tears of Steel",
            year = 2012,
            genres = listOf("Sci-Fi", "Adventure"),
            files = listOf(
                file(source = "nas_a", item = "tears_4k_sdr", fileName = "Tears.2160p.mkv", height = 2160, hdr = null),
                file(source = "nas_a", item = "tears_1080_dv", fileName = "Tears.1080p.DV.mkv", height = 1080, hdr = "Dolby Vision"),
            ),
        )
        // Spring: 1440p QHD (must NOT match FHD_1080P or UHD_4K!)
        seedMovie(
            key = "tmdb:movie:spring",
            title = "Spring",
            year = 2019,
            genres = listOf("Fantasy", "Animation"),
            files = listOf(
                file(source = "nas_a", item = "spring_1440", fileName = "Spring.1440p.HDR.mkv", height = 1440, hdr = "HDR"),
            ),
        )
        // Charge: 1400p boundary (LibraryFormatting.resolutionLabel(1400) == "1440p", must NOT match 1080p!)
        seedMovie(
            key = "tmdb:movie:charge",
            title = "Charge",
            year = 2022,
            genres = listOf("Action"),
            files = listOf(
                file(source = "nas_a", item = "charge_1400", fileName = "Charge.1400p.mkv", height = 1400, hdr = "SDR"),
            ),
        )

        // Cross-source isolation: nas_a only has 1080p Sintel -> nas_a + 4K must NOT match Sintel
        assertEquals(
            listOf("tmdb:movie:tears"),
            movieKeys(LibraryFilterSpec(sourceIds = setOf("nas_a"), specs = setOf(LibrarySpecFilter.UHD_4K))),
        )
        // nas_b + 4K + HDR matches Sintel
        assertEquals(
            listOf("tmdb:movie:sintel"),
            movieKeys(
                LibraryFilterSpec(
                    sourceIds = setOf("nas_b"),
                    specs = setOf(LibrarySpecFilter.UHD_4K, LibrarySpecFilter.HDR_DV),
                ),
            ),
        )
        // 4K + HDR across all sources: Tears has 4K SDR + 1080p DV on separate files -> ONLY Sintel matches!
        assertEquals(
            listOf("tmdb:movie:sintel"),
            movieKeys(LibraryFilterSpec(specs = setOf(LibrarySpecFilter.UHD_4K, LibrarySpecFilter.HDR_DV))),
        )
        // Resolution OR (4K OR 1080p) AND HDR: Sintel (4K HDR) + Tears (1080p DV); Spring (1440p HDR) excluded!
        assertEquals(
            setOf("tmdb:movie:sintel", "tmdb:movie:tears"),
            movieKeys(
                LibraryFilterSpec(
                    specs = setOf(LibrarySpecFilter.UHD_4K, LibrarySpecFilter.FHD_1080P, LibrarySpecFilter.HDR_DV),
                ),
            ).toSet(),
        )
        // 1080p strictly excludes 1440p and 1400p
        assertEquals(
            setOf("tmdb:movie:sintel", "tmdb:movie:tears"),
            movieKeys(LibraryFilterSpec(specs = setOf(LibrarySpecFilter.FHD_1080P))).toSet(),
        )
        // Multi-genre AND intersection
        assertEquals(
            listOf("tmdb:movie:sintel"),
            movieKeys(LibraryFilterSpec(genres = setOf("Fantasy", "Adventure"))),
        )
        assertEquals(
            setOf("tmdb:movie:sintel", "tmdb:movie:spring"),
            movieKeys(LibraryFilterSpec(genres = setOf("Fantasy", "Animation"))).toSet(),
        )
    }

    @Test
    fun stereo3dFilter_usesWordBoundaryMatchingAndRejectsSubstrings() = runBlocking {
        // Negative cases containing "ou", "tab", "hou", "sbs" inside normal English words
        val negatives = listOf(
            "neg_spring" to "Spring.Tour.2019.1080p.mp4",
            "neg_about" to "About.Time.2013.1080p.mkv",
            "neg_taboo" to "Taboo.Archive.2017.mkv",
            "neg_house" to "House.of.Mirrors.2020.mkv",
            "neg_sound" to "Soundtrack.Session.2021.mp4",
        )
        for ((id, fname) in negatives) {
            seedMovie(
                key = "tmdb:movie:$id",
                title = id,
                year = 2020,
                files = listOf(file(source = "local", item = id, fileName = fname)),
            )
        }

        // Positive cases with genuine delimited 3D tokens
        val positives = listOf(
            "pos_hsbs" to "Sintel.2010.1080p.HSBS.mkv",
            "pos_3d_sbs" to "Tears.of.Steel.[3D].SBS.mp4",
            "pos_half_ou" to "Cosmos_Laundromat_Half-OU.mkv",
            "pos_vr180" to "Charge(VR180)_2160p.mp4",
            "pos_tab" to "Big.Buck.Bunny.3D-TAB.mkv",
            "pos_mvc" to "Hero.2018.MVC.mkv",
            "pos_prefix_3d" to "3D.Elephants.Dream.mkv",
            "pos_ou" to "Sprite.Fright.OU.mkv",
        )
        for ((id, fname) in positives) {
            seedMovie(
                key = "tmdb:movie:$id",
                title = id,
                year = 2020,
                files = listOf(file(source = "local", item = id, fileName = fname)),
            )
        }

        val matched = movieKeys(LibraryFilterSpec(specs = setOf(LibrarySpecFilter.STEREO_3D))).toSet()
        assertEquals(positives.map { "tmdb:movie:${it.first}" }.toSet(), matched)
    }

    @Test
    fun ratingThresholdAndBidirectionalSorts_honorProviderRulesNullsLastAndStableTieBreakers() = runBlocking {
        // 1. Valid TMDB (uppercase provider, >= 20 votes)
        seedMovie(
            key = "tmdb:movie:a_sintel",
            title = "Sintel",
            year = 2010,
            rating = 7.8f,
            voteCount = 20,
            runtimeMin = 15,
            provider = TmdbProvider.PROVIDER_TMDB,
            lastAddedAt = 2_000L,
            files = listOf(file(source = "local", item = "a", fileName = "Sintel.mkv")),
        )
        // 2. Valid NFO (voteCount = null is valid for non-TMDB!)
        seedMovie(
            key = "tmdb:movie:b_cosmos",
            title = "Cosmos Laundromat",
            year = 2015,
            rating = 8.6f,
            voteCount = null,
            runtimeMin = 12,
            provider = NfoProvider.PROVIDER_NFO,
            lastAddedAt = 3_000L,
            files = listOf(file(source = "local", item = "b", fileName = "Cosmos.mkv")),
        )
        // 3. Invalid TMDB uppercase (voteCount = null -> hidden/invalid!)
        seedMovie(
            key = "tmdb:movie:c_tmdb_nullvotes",
            title = "Elephants Dream",
            year = 2006,
            rating = 9.5f,
            voteCount = null,
            runtimeMin = 11,
            provider = TmdbProvider.PROVIDER_TMDB,
            lastAddedAt = 1_000L,
            files = listOf(file(source = "local", item = "c", fileName = "Elephants.mkv")),
        )
        // 4. Invalid TMDB lowercase (voteCount = 19 < 20 -> invalid!)
        seedMovie(
            key = "tmdb:movie:d_lowvotes",
            title = "Agent 327",
            year = 2017,
            rating = 9.1f,
            voteCount = 19,
            runtimeMin = null,
            provider = "tmdb",
            lastAddedAt = 4_000L,
            files = listOf(file(source = "local", item = "d", fileName = "Agent.mkv")),
        )
        // 5. Missing year, zero rating, missing runtime -> always NULLS LAST
        seedMovie(
            key = "tmdb:movie:e_unrated",
            title = "Big Buck Bunny",
            year = null,
            rating = 0f,
            voteCount = 500,
            runtimeMin = 0,
            provider = TmdbProvider.PROVIDER_TMDB,
            lastAddedAt = 4_000L, // tie with d_lowvotes on lastAddedAt!
            files = listOf(file(source = "local", item = "e", fileName = "Bunny.mkv")),
        )

        // Watch progress for RECENT_WATCHED sort (only b and a watched; others never watched -> NULLS LAST)
        db.progress().upsert(WatchProgress("local", "a", "Sintel", 60_000L, 900_000L, updatedAt = 500L))
        db.progress().upsert(WatchProgress("local", "b", "Cosmos", 60_000L, 720_000L, updatedAt = 900L))

        // Rating threshold (>= 7.5): ONLY NFO (8.6) and TMDB >=20 votes (7.8) qualify!
        assertEquals(
            listOf("tmdb:movie:b_cosmos", "tmdb:movie:a_sintel"),
            movieKeys(LibraryFilterSpec(minRating = 7.5f, sortField = LibrarySortField.RATING, sortDescending = true)),
        )
        // Verify LibraryRating.displayRating agrees on uppercase TMDB with null votes
        assertEquals(null, LibraryRating.displayRating(9.5f, voteCount = null, provider = "TMDB"))
        assertEquals(8.6f, LibraryRating.displayRating(8.6f, voteCount = null, provider = "NFO"))

        // RATING DESC: valid descending first (8.6, 7.8), then 3 invalid rows at bottom
        val ratingDesc = movieKeys(LibraryFilterSpec(sortField = LibrarySortField.RATING, sortDescending = true))
        assertEquals(listOf("tmdb:movie:b_cosmos", "tmdb:movie:a_sintel"), ratingDesc.take(2))
        assertEquals(
            setOf("tmdb:movie:c_tmdb_nullvotes", "tmdb:movie:d_lowvotes", "tmdb:movie:e_unrated"),
            ratingDesc.drop(2).toSet(),
        )
        // RATING ASC: valid ascending first (7.8, 8.6), invalid STILL NULLS LAST!
        val ratingAsc = movieKeys(LibraryFilterSpec(sortField = LibrarySortField.RATING, sortDescending = false))
        assertEquals(listOf("tmdb:movie:a_sintel", "tmdb:movie:b_cosmos"), ratingAsc.take(2))
        assertEquals(
            setOf("tmdb:movie:c_tmdb_nullvotes", "tmdb:movie:d_lowvotes", "tmdb:movie:e_unrated"),
            ratingAsc.drop(2).toSet(),
        )

        // YEAR DESC & ASC: null year (e_unrated) ALWAYS last
        assertEquals(
            listOf("tmdb:movie:d_lowvotes", "tmdb:movie:b_cosmos", "tmdb:movie:a_sintel", "tmdb:movie:c_tmdb_nullvotes", "tmdb:movie:e_unrated"),
            movieKeys(LibraryFilterSpec(sortField = LibrarySortField.YEAR, sortDescending = true)),
        )
        assertEquals(
            listOf("tmdb:movie:c_tmdb_nullvotes", "tmdb:movie:a_sintel", "tmdb:movie:b_cosmos", "tmdb:movie:d_lowvotes", "tmdb:movie:e_unrated"),
            movieKeys(LibraryFilterSpec(sortField = LibrarySortField.YEAR, sortDescending = false)),
        )

        // RUNTIME DESC & ASC: null/zero runtime (d_lowvotes, e_unrated) ALWAYS last
        val rtDesc = movieKeys(LibraryFilterSpec(sortField = LibrarySortField.RUNTIME, sortDescending = true))
        assertEquals(listOf("tmdb:movie:a_sintel", "tmdb:movie:b_cosmos", "tmdb:movie:c_tmdb_nullvotes"), rtDesc.take(3))
        val rtAsc = movieKeys(LibraryFilterSpec(sortField = LibrarySortField.RUNTIME, sortDescending = false))
        assertEquals(listOf("tmdb:movie:c_tmdb_nullvotes", "tmdb:movie:b_cosmos", "tmdb:movie:a_sintel"), rtAsc.take(3))

        // RECENT_WATCHED DESC & ASC: never-watched ALWAYS last
        val rwDesc = movieKeys(LibraryFilterSpec(sortField = LibrarySortField.RECENT_WATCHED, sortDescending = true))
        assertEquals(listOf("tmdb:movie:b_cosmos", "tmdb:movie:a_sintel"), rwDesc.take(2))
        val rwAsc = movieKeys(LibraryFilterSpec(sortField = LibrarySortField.RECENT_WATCHED, sortDescending = false))
        assertEquals(listOf("tmdb:movie:a_sintel", "tmdb:movie:b_cosmos"), rwAsc.take(2))

        // NAME ASC & DESC
        assertEquals(
            listOf("tmdb:movie:d_lowvotes", "tmdb:movie:e_unrated", "tmdb:movie:b_cosmos", "tmdb:movie:c_tmdb_nullvotes", "tmdb:movie:a_sintel"),
            movieKeys(LibraryFilterSpec(sortField = LibrarySortField.NAME, sortDescending = false)),
        )
        assertEquals(
            listOf("tmdb:movie:a_sintel", "tmdb:movie:c_tmdb_nullvotes", "tmdb:movie:b_cosmos", "tmdb:movie:e_unrated", "tmdb:movie:d_lowvotes"),
            movieKeys(LibraryFilterSpec(sortField = LibrarySortField.NAME, sortDescending = true)),
        )

        // RECENT_ADDED DESC with tie on lastAddedAt=4000L: breaks by title COLLATE NOCASE ASC ("Agent 327" < "Big Buck Bunny")
        assertEquals(
            listOf("tmdb:movie:d_lowvotes", "tmdb:movie:e_unrated", "tmdb:movie:b_cosmos", "tmdb:movie:a_sintel", "tmdb:movie:c_tmdb_nullvotes"),
            movieKeys(LibraryFilterSpec(sortField = LibrarySortField.RECENT_ADDED, sortDescending = true)),
        )
    }

    @Test
    fun watchStatesAndFavoriteComposition_alignWithMultiVersionMovieAndSeriesSlotRules() = runBlocking {
        // --- Movies ---
        // m1: untouched (favorited)
        seedMovie("tmdb:movie:m1", "M1 Untouched", files = listOf(file("local", "m1_f", "M1.mkv")))
        db.titlePrefs().setFavorite("tmdb:movie:m1", 10_000L)
        // m2: opened for 5s (<30s threshold) -> UNWATCHED
        seedMovie("tmdb:movie:m2", "M2 Glanced", files = listOf(file("local", "m2_f", "M2.mkv")))
        db.progress().upsert(WatchProgress("local", "m2_f", "M2", 5_000L, 6_000_000L, 1_000L))
        // m3: multi-version — older watched, newer resumable -> IN_PROGRESS (favorited)
        seedMovie(
            "tmdb:movie:m3",
            "M3 Rewatching",
            files = listOf(file("local", "m3_a", "M3.1080p.mkv"), file("webdav", "m3_b", "M3.4K.mkv")),
        )
        db.titlePrefs().setFavorite("tmdb:movie:m3", 20_000L)
        db.progress().upsert(WatchProgress("local", "m3_a", "M3", 6_000_000L, 6_000_000L, 1_000L))
        db.progress().upsert(WatchProgress("webdav", "m3_b", "M3", 1_200_000L, 6_000_000L, 2_000L))
        // m4: multi-version — older resumable, newer watched -> WATCHED
        seedMovie(
            "tmdb:movie:m4",
            "M4 Finished",
            files = listOf(file("local", "m4_a", "M4.1080p.mkv"), file("webdav", "m4_b", "M4.4K.mkv")),
        )
        db.progress().upsert(WatchProgress("local", "m4_a", "M4", 1_200_000L, 6_000_000L, 1_000L))
        db.progress().upsert(WatchProgress("webdav", "m4_b", "M4", 5_950_000L, 6_000_000L, 2_000L))

        val unwatchedMovies = movieKeys(LibraryFilterSpec(watchFilter = LibraryWatchFilter.UNWATCHED)).toSet()
        val inProgMovies = movieKeys(LibraryFilterSpec(watchFilter = LibraryWatchFilter.IN_PROGRESS)).toSet()
        val watchedMovies = movieKeys(LibraryFilterSpec(watchFilter = LibraryWatchFilter.WATCHED)).toSet()
        assertEquals(setOf("tmdb:movie:m1", "tmdb:movie:m2"), unwatchedMovies)
        assertEquals(setOf("tmdb:movie:m3"), inProgMovies)
        assertEquals(setOf("tmdb:movie:m4"), watchedMovies)

        // Favorite + WatchState composition (P1-4)
        assertEquals(
            setOf("tmdb:movie:m1", "tmdb:movie:m3"),
            movieKeys(LibraryFilterSpec(watchFilter = LibraryWatchFilter.FAVORITE)).toSet(),
        )
        assertEquals(
            listOf("tmdb:movie:m1"),
            movieKeys(LibraryFilterSpec(watchFilter = LibraryWatchFilter.UNWATCHED, favoriteOnly = true)),
        )
        assertEquals(
            listOf("tmdb:movie:m3"),
            movieKeys(LibraryFilterSpec(watchFilter = LibraryWatchFilter.IN_PROGRESS, favoriteOnly = true)),
        )
        assertTrue(
            movieKeys(LibraryFilterSpec(watchFilter = LibraryWatchFilter.WATCHED, favoriteOnly = true)).isEmpty(),
        )

        // --- Series ---
        // s1: 2 regular eps, ONLY E1 watched -> IN_PROGRESS (NOT WATCHED, NOT UNWATCHED!)
        seedSeries(
            "tmdb:tv:s1",
            "S1 Partial",
            files = listOf(
                file("local", "s1_e1", "S1E01.mkv", guessKind = GuessKind.EPISODE, season = 1, episode = 1),
                file("local", "s1_e2", "S1E02.mkv", guessKind = GuessKind.EPISODE, season = 1, episode = 2),
            ),
        )
        db.progress().upsert(WatchProgress("local", "s1_e1", "E1", 2_700_000L, 2_700_000L, 1_000L))

        // s2: 2 regular eps + 1 unwatched special (S0E1), both regular eps watched (E1 multi-version latest watched) -> WATCHED!
        seedSeries(
            "tmdb:tv:s2",
            "S2 CompleteWithSpecial",
            files = listOf(
                file("local", "s2_e1a", "S1E01.1080p.mkv", guessKind = GuessKind.EPISODE, season = 1, episode = 1),
                file("webdav", "s2_e1b", "S1E01.4K.mkv", guessKind = GuessKind.EPISODE, season = 1, episode = 1),
                file("local", "s2_e2", "S1E02.mkv", guessKind = GuessKind.EPISODE, season = 1, episode = 2),
                file("local", "s2_sp1", "S0E01.mkv", guessKind = GuessKind.EPISODE, season = 0, episode = 1),
            ),
        )
        db.progress().upsert(WatchProgress("local", "s2_e1a", "E1", 600_000L, 2_700_000L, 1_000L))
        db.progress().upsert(WatchProgress("webdav", "s2_e1b", "E1", 2_700_000L, 2_700_000L, 2_000L))
        db.progress().upsert(WatchProgress("local", "s2_e2", "E2", 2_700_000L, 2_700_000L, 3_000L))

        // s3: untouched regular series -> UNWATCHED
        seedSeries(
            "tmdb:tv:s3",
            "S3 Untouched",
            files = listOf(
                file("local", "s3_e1", "S1E01.mkv", guessKind = GuessKind.EPISODE, season = 1, episode = 1),
            ),
        )

        // s4: specials-only series with S0E1 resumable -> IN_PROGRESS
        seedSeries(
            "tmdb:tv:s4",
            "S4 SpecialsOnly",
            files = listOf(
                file("local", "s4_sp1", "S0E01.mkv", guessKind = GuessKind.EPISODE, season = 0, episode = 1),
            ),
        )
        db.progress().upsert(WatchProgress("local", "s4_sp1", "SP1", 500_000L, 2_700_000L, 1_500L))

        val unwatchedSeries = seriesKeys(LibraryFilterSpec(watchFilter = LibraryWatchFilter.UNWATCHED)).toSet()
        val inProgSeries = seriesKeys(LibraryFilterSpec(watchFilter = LibraryWatchFilter.IN_PROGRESS)).toSet()
        val watchedSeries = seriesKeys(LibraryFilterSpec(watchFilter = LibraryWatchFilter.WATCHED)).toSet()
        assertEquals(setOf("tmdb:tv:s3"), unwatchedSeries)
        assertEquals(setOf("tmdb:tv:s1", "tmdb:tv:s4"), inProgSeries)
        assertEquals(setOf("tmdb:tv:s2"), watchedSeries)
        assertEquals(4, unwatchedSeries.size + inProgSeries.size + watchedSeries.size)
    }

    @Test
    fun otherVideos_supportsFilteringSortingMembershipFacetsAndRejectsUnsupportedFilters() = runBlocking {
        db.libraryFiles().upsertAll(
            listOf(
                file("nas_a", "clip_shared", "Spring.Tour.2019.1080p.mp4", parsedTitle = "Spring Tour", parsedYear = 2019, height = 1080, durationMs = 300_000L, firstSeenAt = 1_000L),
                file("nas_b", "clip_shared", "Cosmos.Demo.2022.2160p.HSBS.mkv", parsedTitle = "Cosmos 3D", parsedYear = 2022, height = 2160, hdr = "HDR10", durationMs = 900_000L, firstSeenAt = 3_000L),
                file("nas_a", "clip_3", "Blender.Reel.1988.mkv", parsedTitle = "Blender Classic", parsedYear = 1988, height = 720, durationMs = null, firstSeenAt = 2_000L),
            ),
        )
        db.progress().upsert(WatchProgress("nas_a", "clip_shared", "Spring Tour", 300_000L, 300_000L, 500L))
        db.progress().upsert(WatchProgress("nas_b", "clip_shared", "Cosmos 3D", 180_000L, 900_000L, 900L))

        // 3D filter matches ONLY Cosmos HSBS, NOT Spring.Tour!
        val stereoOther = engine.loadFilteredOtherPage(LibraryFilterSpec(specs = setOf(LibrarySpecFilter.STEREO_3D)), 50, 0)
        assertEquals(listOf("nas_b" to "clip_shared"), stereoOther.map { it.sourceId to it.itemId })

        // Watch state partition on Other Videos
        assertEquals(
            listOf("nas_a" to "clip_shared"),
            engine.loadFilteredOtherPage(LibraryFilterSpec(watchFilter = LibraryWatchFilter.WATCHED), 50, 0).map { it.sourceId to it.itemId },
        )
        assertEquals(
            listOf("nas_b" to "clip_shared"),
            engine.loadFilteredOtherPage(LibraryFilterSpec(watchFilter = LibraryWatchFilter.IN_PROGRESS), 50, 0).map { it.sourceId to it.itemId },
        )
        assertEquals(
            listOf("nas_a" to "clip_3"),
            engine.loadFilteredOtherPage(LibraryFilterSpec(watchFilter = LibraryWatchFilter.UNWATCHED), 50, 0).map { it.sourceId to it.itemId },
        )

        // Composite key disambiguation when nas_a and nas_b share itemId="clip_shared"
        val matchedOther = engine.findMatchingOtherKeys(
            spec = LibraryFilterSpec(sourceIds = setOf("nas_a")),
            candidateCompoundKeys = listOf("nas_a" to "clip_shared", "nas_b" to "clip_shared", "nas_a" to "clip_3"),
        )
        assertEquals(setOf("nas_a" to "clip_shared", "nas_a" to "clip_3"), matchedOther)

        // Encoded key convenience helper matches LibraryPaginatedFeed key format
        val matchedEncoded = engine.findMatchingOtherEncodedKeys(
            spec = LibraryFilterSpec(sourceIds = setOf("nas_b")),
            encodedKeys = listOf("nas_a\u0000clip_shared", "nas_b\u0000clip_shared"),
        )
        assertEquals(setOf("nas_b\u0000clip_shared"), matchedEncoded)

        // Runtime ASC keeps null durationMs NULLS LAST
        val rtAsc = engine.loadFilteredOtherPage(LibraryFilterSpec(sortField = LibrarySortField.RUNTIME, sortDescending = false), 50, 0)
        assertEquals(listOf("nas_a" to "clip_shared", "nas_b" to "clip_shared", "nas_a" to "clip_3"), rtAsc.map { it.sourceId to it.itemId })

        // Year buckets on Other Videos
        val otherBuckets = engine.loadAvailableOtherYearBuckets()
        assertEquals(listOf("2020s", "2010s", "before_1990"), otherBuckets.map { it.id })

        // Unsupported title-only filters on Other Videos honestly return 0 rows
        assertEquals(0, engine.observeFilteredOtherCount(LibraryFilterSpec(genres = setOf("Sci-Fi"))).first())
        assertTrue(engine.loadFilteredOtherPage(LibraryFilterSpec(minRating = 7.0f), 50, 0).isEmpty())
        assertTrue(engine.loadFilteredOtherPage(LibraryFilterSpec(favoriteOnly = true), 50, 0).isEmpty())
        assertTrue(engine.loadFilteredOtherPage(LibraryFilterSpec(personName = "Colin Levy"), 50, 0).isEmpty())
    }

    @Test
    fun dynamicChunking_handlesOver1200CandidateKeysWithMultiConditionSpec(): Unit = runBlocking {
        val total = 1_350
        val titles = ArrayList<TitleEntity>(total)
        val files = ArrayList<LibraryFileEntity>(total)
        val expectedMatched = LinkedHashSet<String>()

        for (i in 0 until total) {
            val key = "tmdb:movie:bulk_$i"
            val inTargetSource = i % 2 == 0
            val hasBothGenres = i % 3 == 0
            val highRating = i % 4 == 0
            val is4k = i % 5 == 0
            val genresJson = if (hasBothGenres) """["Sci-Fi","Animation"]""" else """["Drama"]"""
            titles += TitleEntity(
                titleKey = key,
                kind = TitleKind.MOVIE.name,
                title = if (i % 2 == 0) "OpenMovie $i" else "OtherWork $i",
                year = 2020 + (i % 5),
                rating = if (highRating) 8.4f else 6.0f,
                voteCount = 200,
                genres = genresJson,
                language = "en",
                provider = TmdbProvider.PROVIDER_TMDB,
                fetchedAt = 1_000L,
                addedAt = 1_000L + i,
                lastAddedAt = 1_000L + i,
            )
            files += file(
                source = if (inTargetSource) "src_a" else "src_b",
                item = "item_$i",
                fileName = "OpenMovie_$i.mkv",
                titleKey = key,
                height = if (is4k) 2160 else 1080,
            )
            if (inTargetSource && hasBothGenres && highRating && is4k) {
                expectedMatched += key
            }
        }
        db.titles().upsertAll(titles)
        db.libraryFiles().upsertAll(files)

        val multiSpec = LibraryFilterSpec(
            query = "OpenMovie",
            sourceIds = setOf("src_a", "src_extra_1", "src_extra_2"),
            genres = setOf("Sci-Fi", "Animation"),
            yearMin = 2020,
            yearMax = 2025,
            minRating = 8.0f,
            specs = setOf(LibrarySpecFilter.UHD_4K),
        )
        val fixedBindings = LibraryQueryBuilder.countFixedBindingsForTitles(TitleKind.MOVIE, multiSpec)
        val chunkSize = LibraryQueryBuilder.computeCandidateChunkSize(fixedBindings, bindingsPerKey = 1)
        assertTrue("Fixed bindings ($fixedBindings) + chunkSize ($chunkSize) must stay <= 900", fixedBindings + chunkSize <= 900)
        assertTrue("1350 candidates must span >= 2 chunks", total > chunkSize)

        val allKeys = (0 until total).map { "tmdb:movie:bulk_$it" } + listOf("tmdb:movie:nonexistent")
        val actualMatched = engine.findMatchingTitleKeys(TitleKind.MOVIE, multiSpec, allKeys)
        assertEquals(expectedMatched, actualMatched)
        assertEquals(expectedMatched.size, engine.observeFilteredTitlesCount(TitleKind.MOVIE, multiSpec).first())

        // Also test >1200 compound keys on Other Videos
        val otherTotal = 1_250
        val otherFiles = ArrayList<LibraryFileEntity>(otherTotal)
        val otherCandidates = ArrayList<Pair<String, String>>(otherTotal)
        val expectedOther = LinkedHashSet<Pair<String, String>>()
        for (i in 0 until otherTotal) {
            val sid = if (i % 2 == 0) "nas_1" else "nas_2"
            val iid = "other_$i"
            otherFiles += file(source = sid, item = iid, fileName = "Clip_$i.mkv", titleKey = null, height = if (i % 3 == 0) 2160 else 1080)
            otherCandidates += sid to iid
            if (sid == "nas_1" && i % 3 == 0) expectedOther += sid to iid
        }
        db.libraryFiles().upsertAll(otherFiles)
        val otherSpec = LibraryFilterSpec(sourceIds = setOf("nas_1"), specs = setOf(LibrarySpecFilter.UHD_4K))
        assertEquals(expectedOther, engine.findMatchingOtherKeys(otherSpec, otherCandidates))

        // Explicitly reject specs that blow the 900-bind budget rather than silently dropping conditions
        val hugeSources = (1..905).map { "src_$it" }.toSet()
        assertThrows(IllegalArgumentException::class.java) {
            LibraryQueryBuilder.buildFilteredTitlesCountQuery(TitleKind.MOVIE, LibraryFilterSpec(sourceIds = hugeSources))
        }
        return@runBlocking
    }

    @Test
    fun reactiveCountInvalidationAndPaginatedFeed_handlesSameCountUnwatchedReplacement() = runBlocking {
        seedMovie("tmdb:movie:m1", "M1 Sintel", lastAddedAt = 3_000L, files = listOf(file("local", "f1", "M1.mkv")))
        seedMovie("tmdb:movie:m2", "M2 Tears", lastAddedAt = 2_000L, files = listOf(file("local", "f2", "M2.mkv")))
        seedMovie("tmdb:movie:m3", "M3 Spring", lastAddedAt = 1_000L, files = listOf(file("local", "f3", "M3.mkv")))

        val unwatchedSpec = LibraryFilterSpec(
            watchFilter = LibraryWatchFilter.UNWATCHED,
            sortField = LibrarySortField.RECENT_ADDED,
            sortDescending = true,
        )
        val feed = LibraryPaginatedFeed(
            pageSize = 120,
            includeHeadOnRefresh = true,
            keyOf = { it.titleKey },
            loadPage = { limit, offset -> engine.loadFilteredTitlesPage(TitleKind.MOVIE, unwatchedSpec, limit, offset) },
            findExistingKeys = { keys -> engine.findMatchingTitleKeys(TitleKind.MOVIE, unwatchedSpec, keys) },
            throttleMs = 10L,
        )

        val job = launch {
            feed.run(engine.observeFilteredTitlesCount(TitleKind.MOVIE, unwatchedSpec))
        }
        try {
            // Wait for initial load
            waitUntil { feed.state.value.loadedOnce && feed.state.value.items.size == 3 }
            assertEquals(listOf("tmdb:movie:m1", "tmdb:movie:m2", "tmdb:movie:m3"), feed.state.value.items.map { it.titleKey })

            // Same-count replacement: finish watching M1 AND add new unwatched M4 -> count stays 3!
            db.progress().upsert(WatchProgress("local", "f1", "M1", 900_000L, 900_000L, 5_000L))
            seedMovie("tmdb:movie:m4", "M4 Charge", lastAddedAt = 4_000L, files = listOf(file("local", "f4", "M4.mkv")))

            waitUntil {
                val keys = feed.state.value.items.map { it.titleKey }.toSet()
                "tmdb:movie:m4" in keys && "tmdb:movie:m1" !in keys
            }
            assertEquals(
                setOf("tmdb:movie:m4", "tmdb:movie:m2", "tmdb:movie:m3"),
                feed.state.value.items.map { it.titleKey }.toSet(),
            )
            assertEquals(3, feed.state.value.latestTotalCount)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun facetsAndStatelessQuickSearch_returnRealActiveCountsAndCrossSectionResults() = runBlocking {
        seedMovie(
            "tmdb:movie:sintel",
            "Sintel",
            year = 2010,
            genres = listOf("Fantasy", "Adventure"),
            files = listOf(file("nas_a", "s1", "Sintel.2010.2160p.mkv", height = 2160)),
        )
        seedMovie(
            "tmdb:movie:spring",
            "Spring",
            year = 2019,
            genres = listOf("Fantasy", "Animation"),
            files = listOf(file("nas_a", "sp1", "Spring.2019.1080p.mkv", height = 1080)),
        )
        // Missing-file title MUST NOT appear in facets or search
        db.titles().upsert(
            TitleEntity(
                titleKey = "tmdb:movie:ghost",
                kind = TitleKind.MOVIE.name,
                title = "Ghost Sintel",
                year = 1985,
                genres = """["GhostGenre"]""",
                language = "en",
                provider = TmdbProvider.PROVIDER_TMDB,
                fetchedAt = 1_000L,
                addedAt = 1_000L,
                lastAddedAt = 1_000L,
            ),
        )
        db.libraryFiles().upsert(file("nas_a", "ghost_f", "Ghost.mkv", titleKey = "tmdb:movie:ghost", missingSince = 999L))

        seedSeries(
            "tmdb:tv:blender_series",
            "Sintel Chronicles",
            year = 2021,
            genres = listOf("Fantasy"),
            files = listOf(file("nas_a", "bs_e1", "Sintel.Chronicles.S01E01.mkv", guessKind = GuessKind.EPISODE, season = 1, episode = 1)),
        )
        db.libraryFiles().upsert(
            file("nas_a", "other_sintel", "Sintel.BehindTheScenes.mp4", titleKey = null, parsedTitle = "Sintel Making Of", parsedYear = 2010),
        )

        // Library-wide active genres for MOVIE exclude missing-file GhostGenre
        val movieGenres = engine.loadAvailableGenres(TitleKind.MOVIE)
        assertEquals(
            listOf(
                LibraryFacetCount("Fantasy", 2),
                LibraryFacetCount("Adventure", 1),
                LibraryFacetCount("Animation", 1),
            ),
            movieGenres,
        )

        // Spec-scoped facets: under 4K filter, ONLY Sintel's genres appear ("Animation" from 1080p Spring is excluded -> guaranteed non-empty!)
        val uhdGenres = engine.loadAvailableGenres(TitleKind.MOVIE, LibraryFilterSpec(specs = setOf(LibrarySpecFilter.UHD_4K)))
        assertEquals(
            listOf(LibraryFacetCount("Adventure", 1), LibraryFacetCount("Fantasy", 1)),
            uhdGenres,
        )

        // Year buckets ignore spec.yearMin/yearMax so user can switch decades, while honoring specs
        val allBuckets = engine.loadAvailableYearBuckets(TitleKind.MOVIE)
        assertEquals(listOf(LibraryYearBucket("2010s", "2010s", 2010, 2019, 2)), allBuckets)
        val uhdBuckets = engine.loadAvailableYearBuckets(
            TitleKind.MOVIE,
            LibraryFilterSpec(specs = setOf(LibrarySpecFilter.UHD_4K), yearMin = 2020, yearMax = 2029),
        )
        assertEquals(listOf(LibraryYearBucket("2010s", "2010s", 2010, 2019, 1)), uhdBuckets)

        // Stateless quick search: blank query + default spec -> empty
        assertTrue(engine.searchLibrary("   ").isEmpty)

        // Stateless quick search for "Sintel" hits Movies + Series + Other Videos simultaneously
        val search = engine.searchLibrary("Sintel")
        assertEquals(1, search.totalMovies)
        assertEquals(listOf("tmdb:movie:sintel"), search.movies.map { it.titleKey })
        assertEquals(1, search.totalSeries)
        assertEquals(listOf("tmdb:tv:blender_series"), search.series.map { it.titleKey })
        assertEquals(1, search.totalOtherVideos)
        assertEquals(listOf("other_sintel"), search.otherVideos.map { it.itemId })
        assertEquals(3, search.totalCount)
    }

    @Test
    fun benchmark20000SyntheticSfwWorks_logsExplainPlanAndRealTimings() = runBlocking {
        val total = 20_000
        val genrePool = listOf(
            "Animation", "Sci-Fi", "Fantasy", "Adventure", "Action",
            "Comedy", "Drama", "Documentary", "Short", "Mystery",
        )
        val titles = ArrayList<TitleEntity>(total)
        val files = ArrayList<LibraryFileEntity>(total)
        val people = ArrayList<TitlePersonEntity>(total)

        for (i in 0 until total) {
            val key = "tmdb:movie:sfw_$i"
            val g1 = genrePool[i % genrePool.size]
            val g2 = genrePool[(i * 3 + 1) % genrePool.size]
            val rare = if (i % 400 == 0) ""","OpenBlenderRare"""" else ""
            titles += TitleEntity(
                titleKey = key,
                kind = TitleKind.MOVIE.name,
                title = "Blender Open Movie #$i",
                originalTitle = "OpenFilm_$i",
                overview = "SFW synthetic benchmark entry $i featuring open animation craft.",
                year = 1985 + (i % 41),
                rating = 5.5f + ((i % 37) / 10.0f),
                voteCount = 25 + (i % 500),
                runtimeMin = 10 + (i % 150),
                genres = """["$g1","$g2"$rare]""",
                language = "en",
                provider = TmdbProvider.PROVIDER_TMDB,
                fetchedAt = 1_000L,
                addedAt = 1_000L + i,
                lastAddedAt = 1_000L + i,
            )
            files += file(
                source = if (i % 2 == 0) "nas_main" else "local",
                item = "f_$i",
                fileName = if (i % 50 == 0) "OpenMovie_$i.2160p.HSBS.mkv" else "OpenMovie_$i.1080p.mkv",
                titleKey = key,
                height = if (i % 4 == 0) 2160 else 1080,
                hdr = if (i % 8 == 0) "HDR10" else "SDR",
                firstSeenAt = 1_000L + i,
            )
            people += TitlePersonEntity(
                titleKey = key,
                ord = 0,
                name = "Director_${i % 200}",
                job = "Director",
            )
        }

        // Seed 20,000 works via real Room DAOs
        for (chunk in titles.chunked(2_000)) db.titles().upsertAll(chunk)
        for (chunk in files.chunked(2_000)) db.libraryFiles().upsertAll(chunk)
        for (chunk in people.chunked(2_000)) db.titles().upsertPeople(chunk)

        // Inspect EXPLAIN QUERY PLAN for key queries
        val defaultQuery = LibraryQueryBuilder.buildFilteredTitlesPageQuery(TitleKind.MOVIE, LibraryFilterSpec(), 120, 0)
        val genreSpec = LibraryFilterSpec(genres = setOf("OpenBlenderRare"))
        val genreQuery = LibraryQueryBuilder.buildFilteredTitlesPageQuery(TitleKind.MOVIE, genreSpec, 120, 0)
        val facetQuery = LibraryQueryBuilder.buildAvailableGenresQuery(TitleKind.MOVIE, LibraryFilterSpec())

        val defaultPlan = explainPlan(defaultQuery)
        val genrePlan = explainPlan(genreQuery)
        val facetPlan = explainPlan(facetQuery)
        assertTrue(
            "Genre query must use title_genres index: $genrePlan",
            genrePlan.contains("index_title_genres_genre_titleKey") || genrePlan.contains("title_genres"),
        )

        // Measure real cold & warm timings
        val (defaultColdMs, defaultPage) = measureMs {
            engine.loadFilteredTitlesPage(TitleKind.MOVIE, LibraryFilterSpec(), 120, 0)
        }
        val (defaultWarmMs, _) = measureMs {
            engine.loadFilteredTitlesPage(TitleKind.MOVIE, LibraryFilterSpec(), 120, 0)
        }
        val (deepPageMs, deepPage) = measureMs {
            engine.loadFilteredTitlesPage(TitleKind.MOVIE, LibraryFilterSpec(), 120, 10_000)
        }
        val (rareGenreMs, rareGenreRows) = measureMs {
            engine.loadFilteredTitlesPage(TitleKind.MOVIE, genreSpec, 120, 0)
        }
        val (commonGenreMs, commonGenreRows) = measureMs {
            engine.loadFilteredTitlesPage(TitleKind.MOVIE, LibraryFilterSpec(genres = setOf("Sci-Fi")), 120, 0)
        }
        val multiSpec = LibraryFilterSpec(
            sourceIds = setOf("nas_main"),
            genres = setOf("Sci-Fi"),
            minRating = 8.0f,
            specs = setOf(LibrarySpecFilter.UHD_4K, LibrarySpecFilter.HDR_DV),
            sortField = LibrarySortField.YEAR,
            sortDescending = true,
        )
        val (multiFilterMs, multiRows) = measureMs {
            engine.loadFilteredTitlesPage(TitleKind.MOVIE, multiSpec, 120, 0)
        }
        val (stereo3dMs, stereo3dRows) = measureMs {
            engine.loadFilteredTitlesPage(TitleKind.MOVIE, LibraryFilterSpec(specs = setOf(LibrarySpecFilter.STEREO_3D)), 120, 0)
        }
        val (keywordMs, keywordRows) = measureMs {
            engine.loadFilteredTitlesPage(TitleKind.MOVIE, LibraryFilterSpec(query = "Movie #1999"), 120, 0)
        }
        val (facetColdMs, facets) = measureMs {
            engine.loadAvailableGenres(TitleKind.MOVIE)
        }
        val (facetWarmMs, _) = measureMs {
            engine.loadAvailableGenres(TitleKind.MOVIE)
        }
        val (yearBucketMs, yearBuckets) = measureMs {
            engine.loadAvailableYearBuckets(TitleKind.MOVIE)
        }
        val candidateKeys = (0 until 1_500).map { "tmdb:movie:sfw_${it * 10}" }
        val (membershipMs, matchedKeys) = measureMs {
            engine.findMatchingTitleKeys(TitleKind.MOVIE, multiSpec, candidateKeys)
        }

        assertEquals(120, defaultPage.size)
        assertEquals(120, deepPage.size)
        assertEquals(50, rareGenreRows.size)
        assertEquals(120, commonGenreRows.size)
        assertTrue(multiRows.isNotEmpty())
        assertEquals(120, stereo3dRows.size)
        assertTrue(keywordRows.isNotEmpty())
        assertEquals(11, facets.size)
        assertTrue(yearBuckets.isNotEmpty())
        assertTrue(matchedKeys.isNotEmpty())

        println(
            "LIBRARY_DB_BENCHMARK_20K: " +
                "defaultColdMs=$defaultColdMs defaultWarmMs=$defaultWarmMs deepPageMs=$deepPageMs " +
                "rareGenreMs=$rareGenreMs commonGenreMs=$commonGenreMs multiFilterMs=$multiFilterMs " +
                "stereo3dMs=$stereo3dMs keywordMs=$keywordMs " +
                "facetColdMs=$facetColdMs facetWarmMs=$facetWarmMs yearBucketMs=$yearBucketMs " +
                "membership1500Ms=$membershipMs " +
                "| plans: default=[$defaultPlan] genre=[$genrePlan] facet=[$facetPlan]",
        )
    }

    private suspend fun movieKeys(spec: LibraryFilterSpec): List<String> =
        engine.loadFilteredTitlesPage(TitleKind.MOVIE, spec, 200, 0).map { it.titleKey }

    private suspend fun seriesKeys(spec: LibraryFilterSpec): List<String> =
        engine.loadFilteredTitlesPage(TitleKind.SERIES, spec, 200, 0).map { it.titleKey }

    private suspend fun seedMovie(
        key: String,
        title: String,
        originalTitle: String? = null,
        overview: String? = null,
        year: Int? = 2020,
        rating: Float? = 7.5f,
        voteCount: Int? = 100,
        runtimeMin: Int? = 90,
        genres: List<String> = emptyList(),
        people: List<String> = emptyList(),
        provider: String = TmdbProvider.PROVIDER_TMDB,
        lastAddedAt: Long = 1_000L,
        files: List<LibraryFileEntity>,
    ) {
        val genresJson = genres.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }
        db.titles().upsert(
            TitleEntity(
                titleKey = key,
                kind = TitleKind.MOVIE.name,
                title = title,
                originalTitle = originalTitle,
                overview = overview,
                year = year,
                rating = rating,
                voteCount = voteCount,
                runtimeMin = runtimeMin,
                genres = genresJson,
                language = "en",
                provider = provider,
                fetchedAt = 1_000L,
                addedAt = lastAddedAt,
                lastAddedAt = lastAddedAt,
            ),
        )
        if (people.isNotEmpty()) {
            db.titles().replacePeople(
                key,
                people.mapIndexed { idx, name -> TitlePersonEntity(titleKey = key, ord = idx, name = name) },
            )
        }
        db.libraryFiles().upsertAll(files.map { it.copy(titleKey = key) })
    }

    private suspend fun seedSeries(
        key: String,
        title: String,
        year: Int? = 2020,
        genres: List<String> = emptyList(),
        lastAddedAt: Long = 1_000L,
        files: List<LibraryFileEntity>,
    ) {
        val genresJson = genres.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }
        db.titles().upsert(
            TitleEntity(
                titleKey = key,
                kind = TitleKind.SERIES.name,
                title = title,
                year = year,
                genres = genresJson,
                language = "en",
                provider = TmdbProvider.PROVIDER_TMDB,
                fetchedAt = 1_000L,
                addedAt = lastAddedAt,
                lastAddedAt = lastAddedAt,
            ),
        )
        db.libraryFiles().upsertAll(files.map { it.copy(titleKey = key) })
    }

    private fun file(
        source: String,
        item: String,
        fileName: String,
        titleKey: String? = null,
        parsedTitle: String = fileName.substringBeforeLast('.'),
        parsedAltTitle: String? = null,
        parsedYear: Int? = null,
        guessKind: GuessKind = GuessKind.MOVIE,
        season: Int? = null,
        episode: Int? = null,
        height: Int? = 1080,
        hdr: String? = null,
        durationMs: Long? = 600_000L,
        firstSeenAt: Long = 1_000L,
        missingSince: Long? = null,
    ): LibraryFileEntity = LibraryFileEntity(
        sourceId = source,
        itemId = item,
        folderPath = "/movies",
        fileName = fileName,
        sizeBytes = 500_000_000L,
        modifiedAt = firstSeenAt,
        durationMs = durationMs,
        height = height,
        hdr = hdr,
        parsedTitle = parsedTitle,
        parsedAltTitle = parsedAltTitle,
        parsedYear = parsedYear,
        guessKind = guessKind.name,
        titleKey = titleKey,
        season = season,
        episode = episode,
        matchState = if (titleKey != null) MatchState.MATCHED.name else MatchState.OTHER.name,
        matchSource = if (titleKey != null) MatchSource.TMDB.name else MatchSource.NONE.name,
        confidence = if (titleKey != null) 1.0f else 0.0f,
        locked = false,
        firstSeenAt = firstSeenAt,
        lastSeenAt = firstSeenAt,
        missingSince = missingSince,
    )

    private fun explainPlan(query: androidx.sqlite.db.SupportSQLiteQuery): String {
        val rawDb = db.openHelper.readableDatabase
        val explain = SimpleSQLiteQuery("EXPLAIN QUERY PLAN ${query.sql}", extractArgs(query))
        val lines = ArrayList<String>()
        rawDb.query(explain).use { c ->
            val detailIdx = c.getColumnIndex("detail").takeIf { it >= 0 } ?: (c.columnCount - 1)
            while (c.moveToNext()) {
                lines += c.getString(detailIdx)
            }
        }
        return lines.joinToString(" ; ")
    }

    private fun extractArgs(query: androidx.sqlite.db.SupportSQLiteQuery): Array<Any?> {
        val captured = ArrayList<Any?>()
        query.bindTo(
            object : androidx.sqlite.db.SupportSQLiteProgram {
                override fun bindNull(index: Int) { setAt(index, null) }
                override fun bindLong(index: Int, value: Long) { setAt(index, value) }
                override fun bindDouble(index: Int, value: Double) { setAt(index, value) }
                override fun bindString(index: Int, value: String) { setAt(index, value) }
                override fun bindBlob(index: Int, value: ByteArray) { setAt(index, value) }
                override fun clearBindings() { captured.clear() }
                override fun close() {}
                private fun setAt(index: Int, value: Any?) {
                    while (captured.size < index) captured.add(null)
                    captured[index - 1] = value
                }
            },
        )
        return captured.toTypedArray()
    }

    private suspend fun <T> measureMs(block: suspend () -> T): Pair<Long, T> {
        val start = System.nanoTime()
        val result = block()
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        return elapsedMs to result
    }

    private suspend fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            delay(20L)
        }
        assertFalse("Timed out waiting for reactive condition", !predicate())
    }
}
