package com.limelight.local.library

import com.limelight.local.media.WatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A version in a container the player cannot open (RMVB, WMV, ISO…) is never chosen for the user. */
class UnsupportedVersionSelectionTest {

    private fun file(sourceId: String, name: String, height: Int, size: Long = 1_000L) = LibraryFileEntity(
        sourceId = sourceId,
        itemId = "/Movies/$name",
        folderPath = "/Movies",
        fileName = name,
        sizeBytes = size,
        modifiedAt = 1L,
        height = height,
        parsedTitle = "Film",
        guessKind = GuessKind.MOVIE.name,
        matchState = MatchState.MATCHED.name,
        matchSource = MatchSource.NONE.name,
        confidence = 1f,
        locked = false,
        firstSeenAt = 1L,
        lastSeenAt = 1L,
    )

    private val rmvb = file("nas", "Film.1080p.rmvb", 1080, 9_000L)
    private val mkv = file("nas", "Film.720p.mkv", 720)
    private val mp4 = file("drive", "Film.480p.mp4", 480)

    @Test
    fun unsupportedVersionsSortLast() {
        assertEquals(listOf(mkv, mp4, rmvb), LibraryVersionSelector.sortVersions(listOf(rmvb, mkv, mp4), listOf("nas", "drive")))
        // Behind even a copy on a source that is offline now
        val offlineMkv = file("drive", "Film.720p.mkv", 720)
        assertEquals(listOf(offlineMkv, rmvb),
            LibraryVersionSelector.sortVersions(listOf(rmvb, offlineMkv), listOf("nas", "drive"), unavailableSourceIds = setOf("drive")))
    }

    @Test
    fun theDefaultIsPlayableWhenOneIs() {
        val watched = mapOf(("nas" to rmvb.itemId) to WatchProgress("nas", rmvb.itemId, "Film", 60_000L, 7_200_000L, 99L))
        assertEquals(mkv, LibraryVersionSelector.pickDefaultVersion(listOf(rmvb, mkv), null, watched, listOf("nas")))
        val preferred = TitlePrefsEntity("film", preferredFile = FileKeyCodec.encode("nas", rmvb.itemId))
        assertEquals(mkv, LibraryVersionSelector.pickDefaultVersion(listOf(rmvb, mkv), preferred, emptyMap(), listOf("nas")))
        // Nothing else: it is still shown, and opening it says why it cannot play
        assertEquals(rmvb, LibraryVersionSelector.pickDefaultVersion(listOf(rmvb), null, emptyMap(), listOf("nas")))
    }

    @Test
    fun anUnsupportedVersionIsNeverTheFallback() {
        assertEquals(mp4, LibraryVersionSelector.pickFallbackVersion(mkv, listOf(mkv, rmvb, mp4), listOf("nas", "drive"), emptySet()))
        assertNull(LibraryVersionSelector.pickFallbackVersion(mkv, listOf(mkv, rmvb), listOf("nas"), emptySet()))
        // From an unsupported file, another version on the same source will do
        assertEquals(mkv, LibraryVersionSelector.pickFallbackVersion(rmvb, listOf(rmvb, mkv), listOf("nas"), emptySet()))
    }
}
