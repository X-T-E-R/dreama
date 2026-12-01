package com.limelight.local

import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.limelight.binding.video.XrShared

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

    private fun palette(vararg tracks: PaletteAudioTrack, saved: String? = null): PaletteController {
        val c = PaletteController(initialVideo = VideoPaletteOverrides(audioId = saved))
        c.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        c.stepPage(-1) // Audio track selector lives on Tab 3 Page 1
        c.setTracks(emptyList(), tracks.toList(), defaultAudId = tracks.first { !it.isUnsupported }.id,
            forceResetDefaults = true)
        return c
    }

    private val aac = PaletteAudioTrack("aud:aac", "国语 · AAC 2.0", 1, 0)
    private val dtsx = PaletteAudioTrack("aud:x", "英语 · DTS:X 7.1 (不支持)", 2, 0, isUnsupported = true)
    private val ac3 = PaletteAudioTrack("aud:ac3", "英语 · AC3 5.1", 3, 0)

    @Test
    fun thePaletteStepsPastAnUnsupportedTrackAndSaysSo() {
        val c = palette(aac, dtsx, ac3)
        val res = c.stepRow(1, 1)
        assertTrue(res.audioTrackChanged)
        assertEquals("aud:ac3", c.selectedAudioTrack?.id)
        assertEquals(PaletteStrings().audioUnsupportedSkipped, res.toastMessage)
        // And back the other way
        val back = c.stepRow(1, -1)
        assertEquals("aud:aac", c.selectedAudioTrack?.id)
        assertEquals(PaletteStrings().audioUnsupportedSkipped, back.toastMessage)
        // Next to each other: no notice
        val plain = c.stepRow(1, -1)
        assertEquals("aud:ac3", c.selectedAudioTrack?.id)
        assertNull(plain.toastMessage)
    }

    @Test
    fun withNothingElseToPlayTheSelectionStaysOnTheTrackThatPlays() {
        val c = palette(aac, dtsx)
        for (step in listOf(1, -1)) {
            val res = c.stepRow(1, step)
            assertFalse(res.audioTrackChanged)
            assertFalse(res.saveVideoOverrides)
            assertEquals("aud:aac", c.selectedAudioTrack?.id)
            assertEquals(PaletteStrings().audioUnsupportedNotice, res.toastMessage)
        }
        assertNull(c.video.audioId)
    }

    @Test
    fun anUnsupportedTrackSavedEarlierShowsTheTrackThatPlays() {
        // Chosen in an older version, or before the decoder for it went away
        val c = palette(aac, dtsx, ac3, saved = "aud:x")
        assertEquals("aud:aac", c.selectedAudioTrack?.id)
        assertFalse(c.selectedAudioTrack!!.isUnsupported)
        // A supported one saved earlier still wins over the default
        assertEquals("aud:ac3", palette(aac, dtsx, ac3, saved = "aud:ac3").selectedAudioTrack?.id)
    }
}
