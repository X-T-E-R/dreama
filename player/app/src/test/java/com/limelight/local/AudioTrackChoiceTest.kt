package com.limelight.local

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Which audio track the player starts with, now that FFmpeg decodes AC-3,
 * E-AC-3, DTS and TrueHD where the headset has no decoder for them.
 *
 * Media3 ranks the tracks it can play by, in order: a preferred language,
 * the container's default flag, the system language, whether the track is
 * within the device's channel constraints, then (among others) the channel
 * count. A device without a spatializer, as the headsets are, has only Dolby
 * formats (AC-3, E-AC-3, AC-4) of more than two channels within those
 * constraints. So a 5.1 AC-3 or E-AC-3 track, unplayable before, now beats a
 * 2.0 AAC one when nothing else tells them apart. That is deliberate (the
 * multichannel track is usually the main mix, and it is downmixed to the same
 * stereo), and the language and the default flag still decide first. A
 * multichannel DTS or TrueHD track still gives way to a stereo one, unless it
 * is flagged default, in the language or the only one, and between two such
 * tracks Media3 takes the one with fewer channels.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AudioTrackChoiceTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()

    /** A renderer that takes the given sample types, as the platform and FFmpeg do, neither in hardware. */
    private class Renderer(private val name: String, private val mimes: Set<String>) : RendererCapabilities {
        override fun getName() = name
        override fun getTrackType() = C.TRACK_TYPE_AUDIO
        override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
            if (format.sampleMimeType in mimes) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE)
        override fun supportsMixedMimeTypeAdaptation() = RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
    }

    // The headset decodes AAC; FFmpeg the rest. Platform first, as LocalRenderersFactory orders them
    private val renderers = arrayOf<RendererCapabilities>(
        Renderer("MediaCodecAudioRenderer", setOf(MimeTypes.AUDIO_AAC)),
        Renderer("FfmpegAudioRenderer",
            setOf(MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_TRUEHD)),
    )

    private fun track(id: String, mime: String, channels: Int, language: String? = null, default: Boolean = false) =
        Format.Builder()
            .setId(id)
            .setSampleMimeType(mime)
            .setChannelCount(channels)
            .setSampleRate(48_000)
            .setLanguage(language)
            .setSelectionFlags(if (default) C.SELECTION_FLAG_DEFAULT else 0)
            .build()

    /** The id of the track the app's selector starts with. */
    private fun chosen(vararg tracks: Format, audioLanguage: String? = null): String {
        val selector = LocalPlayerXR.createTrackSelector(app)
        if (audioLanguage != null) {
            selector.setParameters(selector.buildUponParameters().setPreferredAudioLanguage(audioLanguage))
        }
        selector.init({}, DefaultBandwidthMeter.Builder(app).build())
        val groups = TrackGroupArray(*tracks.map { TrackGroup(it) }.toTypedArray())
        val result = selector.selectTracks(renderers, groups, MediaSource.MediaPeriodId(Any()), Timeline.EMPTY)
        val selected = result.selections.filterNotNull()
        assertEquals("one audio track", 1, selected.size)
        return selected[0].selectedFormat.id!!
    }

    @Test
    fun withNothingElseToGoOnADolbyMultichannelTrackWins() {
        assertEquals("ac3", chosen(track("aac", MimeTypes.AUDIO_AAC, 2), track("ac3", MimeTypes.AUDIO_AC3, 6)))
        assertEquals("ac3", chosen(track("ac3", MimeTypes.AUDIO_AC3, 6), track("aac", MimeTypes.AUDIO_AAC, 2)))
        assertEquals("eac3", chosen(track("aac", MimeTypes.AUDIO_AAC, 2), track("eac3", MimeTypes.AUDIO_E_AC3, 6)))
        // The same language on both tells them nothing apart either
        assertEquals("ac3", chosen(track("aac", MimeTypes.AUDIO_AAC, 2, "ja"), track("ac3", MimeTypes.AUDIO_AC3, 6, "ja")))
    }

    @Test
    fun aMultichannelDtsOrTrueHdTrackGivesWayToAStereoOne() {
        assertEquals("aac", chosen(track("aac", MimeTypes.AUDIO_AAC, 2), track("dts", MimeTypes.AUDIO_DTS, 6)))
        assertEquals("aac", chosen(track("truehd", MimeTypes.AUDIO_TRUEHD, 8), track("aac", MimeTypes.AUDIO_AAC, 2)))
        // But is played when it is the only one. Among such tracks Media3 takes the fewest channels
        assertEquals("dts", chosen(track("dts", MimeTypes.AUDIO_DTS, 6)))
        assertEquals("dts", chosen(track("truehd", MimeTypes.AUDIO_TRUEHD, 8), track("dts", MimeTypes.AUDIO_DTS, 6)))
        // A Dolby one beats it
        assertEquals("ac3", chosen(track("dts", MimeTypes.AUDIO_DTS, 6), track("ac3", MimeTypes.AUDIO_AC3, 6)))
    }

    @Test
    fun theContainersDefaultFlagComesFirst() {
        assertEquals("aac", chosen(
            track("aac", MimeTypes.AUDIO_AAC, 2, default = true), track("ac3", MimeTypes.AUDIO_AC3, 6)))
        assertEquals("aac", chosen(
            track("ac3", MimeTypes.AUDIO_AC3, 6), track("aac", MimeTypes.AUDIO_AAC, 2, default = true)))
        // Both flagged: back to the channel count
        assertEquals("ac3", chosen(
            track("aac", MimeTypes.AUDIO_AAC, 2, default = true), track("ac3", MimeTypes.AUDIO_AC3, 6, default = true)))
        // A flagged DTS track wins over an unflagged stereo one
        assertEquals("dts", chosen(
            track("aac", MimeTypes.AUDIO_AAC, 2), track("dts", MimeTypes.AUDIO_DTS, 6, default = true)))
    }

    @Test
    fun aPreferredLanguageComesFirst() {
        assertEquals("aac", chosen(
            track("aac", MimeTypes.AUDIO_AAC, 2, "ja"), track("ac3", MimeTypes.AUDIO_AC3, 6, "ko", default = true),
            audioLanguage = "ja"))
        assertEquals("dts", chosen(
            track("aac", MimeTypes.AUDIO_AAC, 2, "ko", default = true), track("dts", MimeTypes.AUDIO_DTS, 6, "ja"),
            audioLanguage = "ja"))
    }

    @Test
    fun theSystemLanguageComesBeforeTheChannelCount() {
        val system = Util.getSystemLanguageCodes()[0]
        val other = if (system.startsWith("ja")) "ko" else "ja"
        assertEquals("aac", chosen(track("aac", MimeTypes.AUDIO_AAC, 2, system), track("ac3", MimeTypes.AUDIO_AC3, 6, other)))
    }

    @Test
    fun theSilentAudioCheckAndThePaletteShareOnePlayableRule() {
        // Beyond the decoder's stated limits is still tried, as the selector tries it
        val g = Tracks.Group(
            TrackGroup(track("a", MimeTypes.AUDIO_AC3, 2), track("b", MimeTypes.AUDIO_AC3, 6), track("c", MimeTypes.AUDIO_AC3, 8)),
            false,
            intArrayOf(C.FORMAT_HANDLED, C.FORMAT_EXCEEDS_CAPABILITIES, C.FORMAT_UNSUPPORTED_SUBTYPE),
            booleanArrayOf(true, false, false),
        )
        assertTrue(LocalPlayerXR.playable(g, 0))
        assertTrue(LocalPlayerXR.playable(g, 1))
        assertFalse(LocalPlayerXR.playable(g, 2))
    }
}
