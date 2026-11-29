package com.limelight.local

import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The 字幕音轨 page's audio tracks: codec and layout in the label, unsupported ones marked and never defaulted to. */
class PaletteAudioTracksTest {

    private val labels = TrackLabelStrings()

    private fun raw(
        g: Int, lang: String?, label: String?, mime: String, ch: Int,
        selected: Boolean = false, default: Boolean = false, supported: Boolean = true,
    ) = RawTrackInfo(g, 0, "a$g", lang, label, mime, channelCount = ch, isSelected = selected,
        isDefaultFlag = default, isSupported = supported)

    private fun label(r: RawTrackInfo) = PaletteTrackManager.formatAudioLabel(r, 1, labels)

    @Test
    fun labelsNameTheCodecAndLayout() {
        assertEquals("英语 · DTS-HD 5.1", label(raw(0, "en", null, MimeTypes.AUDIO_DTS_HD, 6)))
        assertEquals("国语 · AAC 2.0", label(raw(0, "zh", "国语", MimeTypes.AUDIO_AAC, 2)))
        assertEquals("TrueHD 7.1", label(raw(0, null, "TrueHD 7.1", MimeTypes.AUDIO_TRUEHD, 8)))
        // The track's own name already says it
        assertEquals("DTS-HD MA 5.1", label(raw(0, "en", "DTS-HD MA 5.1", MimeTypes.AUDIO_DTS, 6)))
        assertEquals("Commentary · AC3 2.0", label(raw(0, "en", "Commentary", MimeTypes.AUDIO_AC3, 2)))
        assertEquals("音轨 1 · E-AC3 Atmos 5.1", label(raw(0, null, null, MimeTypes.AUDIO_E_AC3_JOC, 6)))
        // Unknown codec and count: nothing invented
        assertEquals("英语", label(raw(0, "en", null, "audio/x-odd", 0)))
    }

    @Test
    fun unsupportedTracksAreMarked() {
        val l = label(raw(0, "en", null, MimeTypes.AUDIO_DTS_X, 8, supported = false))
        assertEquals("英语 · DTS:X 7.1 (不支持)", l)
    }

    @Test
    fun anUnsupportedTrackIsNeverTheDefault() {
        val snap = PaletteTrackManager.buildTracks(emptyList(), listOf(
            // Flagged default, but nothing decodes it
            raw(1, "en", "Atmos", MimeTypes.AUDIO_DTS_X, 8, default = true, supported = false),
            raw(2, "zh", "国语", MimeTypes.AUDIO_AAC, 2),
            raw(3, "en", null, MimeTypes.AUDIO_AC3, 6),
        ), labels)
        assertEquals(3, snap.audios.size)
        assertTrue(snap.audios[0].isUnsupported)
        assertFalse(snap.audios[1].isUnsupported)
        assertEquals(snap.audios[1].id, snap.naturalDefaultAudId)

        val c = PaletteController()
        c.setTracks(snap.subtitles, snap.audios, snap.naturalDefaultSubId, snap.naturalDefaultAudId)
        assertEquals(snap.audios[1].id, c.selectedAudioTrack?.id)
    }

    @Test
    fun theSupportedFlaggedOrSelectedTrackStillLeads() {
        val snap = PaletteTrackManager.buildTracks(emptyList(), listOf(
            raw(1, "zh", null, MimeTypes.AUDIO_AAC, 2),
            raw(2, "en", null, MimeTypes.AUDIO_DTS, 6, default = true),
            raw(3, "en", null, MimeTypes.AUDIO_AC3, 6, selected = true),
        ), labels)
        assertEquals(snap.audios[2].id, snap.naturalDefaultAudId)
        val flagged = PaletteTrackManager.buildTracks(emptyList(), listOf(
            raw(1, "zh", null, MimeTypes.AUDIO_AAC, 2),
            raw(2, "en", null, MimeTypes.AUDIO_DTS, 6, default = true),
        ), labels)
        assertEquals(flagged.audios[1].id, flagged.naturalDefaultAudId)
    }

    @Test
    fun withOnlyUnsupportedTracksTheFirstIsShown() {
        val snap = PaletteTrackManager.buildTracks(emptyList(), listOf(
            raw(1, "en", null, MimeTypes.AUDIO_DTS_X, 8, supported = false),
            raw(2, "en", null, MimeTypes.AUDIO_AC4, 6, supported = false),
        ), labels)
        assertEquals(snap.audios[0].id, snap.naturalDefaultAudId)
    }

    @Test
    fun choosingAnUnsupportedTrackLeavesThePlayersAudioAlone() {
        val bad = PaletteAudioTrack("aud:x", "英语 · DTS:X 7.1 (不支持)", 4, 0, isUnsupported = true)
        val plan = PaletteTrackManager.planSelection(false, null, bad)
        assertEquals(-1, plan.audioOverrideGroup)
        assertEquals(-1, plan.audioOverrideTrack)
        val good = PaletteAudioTrack("aud:y", "英语 · AC3 5.1", 5, 1)
        val ok = PaletteTrackManager.planSelection(false, null, good)
        assertEquals(5, ok.audioOverrideGroup)
        assertEquals(1, ok.audioOverrideTrack)
    }
}
