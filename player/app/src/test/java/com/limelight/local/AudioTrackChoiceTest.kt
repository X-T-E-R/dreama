package com.limelight.local

import android.app.Application
import android.media.MediaFormat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList

/**
 * Which audio track the player starts with (LocalTrackSelector): the app's
 * own rule, the same for every codec the headset or FFmpeg decodes. The
 * preferred language, then the container's default flag, then the system
 * language, then more channels (5.1 and 7.1 before 2.0, more than 7.1 as
 * 7.1), then the codec. Whether the headset's decoder is in hardware, and
 * which formats Media3 counts as within the device's channel constraints
 * (only Dolby ones above two channels without a spatializer), do not enter
 * into it: Media3's own ranking put both ahead of the channel count, so a
 * 5.1 DTS track lost to a 2.0 AAC one, and a 5.1 AC-3 one lost to it only on
 * a headset whose AAC decoder says it is in hardware.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AudioTrackChoiceTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()

    /**
     * A renderer that takes the given sample types, as the platform and FFmpeg
     * do, neither in hardware; the types in [exceeds] only beyond its stated
     * limits (tried, as the selector tries them).
     */
    private class Renderer(
        private val name: String,
        private val mimes: Set<String>,
        private val exceeds: Set<String> = emptySet(),
    ) : RendererCapabilities {
        override fun getName() = name
        override fun getTrackType() = C.TRACK_TYPE_AUDIO
        override fun supportsFormat(format: Format): Int = RendererCapabilities.create(when (format.sampleMimeType) {
            in mimes -> C.FORMAT_HANDLED
            in exceeds -> C.FORMAT_EXCEEDS_CAPABILITIES
            else -> C.FORMAT_UNSUPPORTED_SUBTYPE
        })
        override fun supportsMixedMimeTypeAdaptation() = RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
    }

    /** Takes WebVTT subtitles. */
    private class TextRenderer : RendererCapabilities {
        override fun getName() = "TextRenderer"
        override fun getTrackType() = C.TRACK_TYPE_TEXT
        override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
            if (format.sampleMimeType == MimeTypes.TEXT_VTT) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_TYPE)
        override fun supportsMixedMimeTypeAdaptation() = RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
    }

    private val ffmpegTypes = setOf(MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_DTS,
        MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_FLAC)

    // The headset decodes AAC; FFmpeg the rest. Platform first, as LocalRenderersFactory orders them
    private val renderers = arrayOf<RendererCapabilities>(
        Renderer("MediaCodecAudioRenderer", setOf(MimeTypes.AUDIO_AAC)),
        Renderer("FfmpegAudioRenderer", ffmpegTypes),
    )

    @After
    fun reset() {
        ShadowMediaCodecList.reset()
        MediaCodecUtil.clearDecoderInfoCache()
    }

    private fun track(
        id: String, mime: String, channels: Int, language: String? = null, default: Boolean = false,
        roles: Int = 0, bitrate: Int = Format.NO_VALUE,
    ) =
        Format.Builder()
            .setId(id)
            .setSampleMimeType(mime)
            .setChannelCount(channels)
            .setSampleRate(48_000)
            .setLanguage(language)
            .setSelectionFlags(if (default) C.SELECTION_FLAG_DEFAULT else 0)
            .setRoleFlags(roles)
            .setAverageBitrate(bitrate)
            .build()

    /** The id of the track the app's selector (or [selector]) starts with. */
    private fun chosen(
        vararg tracks: Format,
        audioLanguage: String? = null,
        renderers: Array<RendererCapabilities> = this.renderers,
        selector: DefaultTrackSelector = LocalPlayerXR.createTrackSelector(app),
        override: ((TrackGroupArray) -> TrackSelectionOverride)? = null,
        parameters: (DefaultTrackSelector.Parameters.Builder) -> Unit = {},
    ): String {
        if (audioLanguage != null) {
            selector.setParameters(selector.buildUponParameters().setPreferredAudioLanguage(audioLanguage))
        }
        selector.setParameters(selector.buildUponParameters().also(parameters))
        val groups = TrackGroupArray(*tracks.map { TrackGroup(it) }.toTypedArray())
        if (override != null) {
            selector.setParameters(selector.buildUponParameters().setOverrideForType(override(groups)))
        }
        selector.init({}, DefaultBandwidthMeter.Builder(app).build())
        val result = selector.selectTracks(renderers, groups, MediaSource.MediaPeriodId(Any()), Timeline.EMPTY)
        val selected = result.selections.filterNotNull()
        assertEquals("one audio track", 1, selected.size)
        return selected[0].selectedFormat.id!!
    }

    /** Everything the app's selector (or [selector]) selects of [groups]. */
    private fun selections(
        groups: List<TrackGroup>,
        renderers: Array<RendererCapabilities> = this.renderers,
        selector: DefaultTrackSelector = LocalPlayerXR.createTrackSelector(app),
        parameters: (DefaultTrackSelector.Parameters.Builder) -> Unit = {},
    ): List<ExoTrackSelection> {
        selector.setParameters(selector.buildUponParameters().also(parameters))
        selector.init({}, DefaultBandwidthMeter.Builder(app).build())
        return selector.selectTracks(renderers, TrackGroupArray(*groups.toTypedArray()),
            MediaSource.MediaPeriodId(Any()), Timeline.EMPTY).selections.filterNotNull()
    }

    @Test
    fun withNothingElseToGoOnTheTrackWithMoreChannelsWins() {
        assertEquals("ac3", chosen(track("aac", MimeTypes.AUDIO_AAC, 2), track("ac3", MimeTypes.AUDIO_AC3, 6)))
        assertEquals("ac3", chosen(track("ac3", MimeTypes.AUDIO_AC3, 6), track("aac", MimeTypes.AUDIO_AAC, 2)))
        assertEquals("eac3", chosen(track("aac", MimeTypes.AUDIO_AAC, 2), track("eac3", MimeTypes.AUDIO_E_AC3, 6)))
        // The same language on both tells them nothing apart either
        assertEquals("ac3", chosen(track("aac", MimeTypes.AUDIO_AAC, 2, "ja"), track("ac3", MimeTypes.AUDIO_AC3, 6, "ja")))
        assertEquals("stereo", chosen(track("mono", MimeTypes.AUDIO_AAC, 1), track("stereo", MimeTypes.AUDIO_AAC, 2)))
    }

    @Test
    fun aMultichannelDtsOrTrueHdTrackIsRankedAsAnyOther() {
        // Media3 put these behind stereo, not being Dolby; they are downmixed as AC-3 is
        assertEquals("dts", chosen(track("aac", MimeTypes.AUDIO_AAC, 2), track("dts", MimeTypes.AUDIO_DTS, 6)))
        assertEquals("truehd", chosen(track("truehd", MimeTypes.AUDIO_TRUEHD, 8), track("aac", MimeTypes.AUDIO_AAC, 2)))
        assertEquals("dts", chosen(track("dts", MimeTypes.AUDIO_DTS, 6)))
        // 7.1 before 5.1, whatever the codecs
        assertEquals("truehd", chosen(track("dts", MimeTypes.AUDIO_DTS, 6), track("truehd", MimeTypes.AUDIO_TRUEHD, 8)))
        assertEquals("eac3", chosen(track("dtshd", MimeTypes.AUDIO_DTS_HD, 6), track("eac3", MimeTypes.AUDIO_E_AC3, 8)))
    }

    @Test
    fun theSameChannelsGoByTheCodec() {
        assertEquals("dts", chosen(track("ac3", MimeTypes.AUDIO_AC3, 6), track("dts", MimeTypes.AUDIO_DTS, 6)))
        assertEquals("dtshd", chosen(track("dts", MimeTypes.AUDIO_DTS, 6), track("dtshd", MimeTypes.AUDIO_DTS_HD, 6)))
        assertEquals("truehd", chosen(track("eac3", MimeTypes.AUDIO_E_AC3, 8), track("truehd", MimeTypes.AUDIO_TRUEHD, 8)))
        assertEquals("eac3", chosen(track("ac3", MimeTypes.AUDIO_AC3, 6), track("eac3", MimeTypes.AUDIO_E_AC3, 6)))
        assertEquals("ac3", chosen(track("aac", MimeTypes.AUDIO_AAC, 6), track("ac3", MimeTypes.AUDIO_AC3, 6)))
        // Then the bitrate, then the first
        assertEquals("high", chosen(track("low", MimeTypes.AUDIO_AC3, 6, bitrate = 448_000),
            track("high", MimeTypes.AUDIO_AC3, 6, bitrate = 640_000)))
        assertEquals("first", chosen(track("first", MimeTypes.AUDIO_AC3, 6), track("second", MimeTypes.AUDIO_AC3, 6)))
    }

    @Test
    fun moreThanSevenOneRanksAsSevenOne() {
        // Folded into 7.1 (ChannelPlacement): no better for having more
        assertEquals("truehd", chosen(track("flac", MimeTypes.AUDIO_FLAC, 12), track("truehd", MimeTypes.AUDIO_TRUEHD, 8)))
        assertEquals("flac", chosen(track("flac", MimeTypes.AUDIO_FLAC, 12), track("dts", MimeTypes.AUDIO_DTS, 6)))
    }

    @Test
    fun theContainersDefaultFlagComesFirst() {
        assertEquals("aac", chosen(
            track("aac", MimeTypes.AUDIO_AAC, 2, default = true), track("ac3", MimeTypes.AUDIO_AC3, 6)))
        assertEquals("aac", chosen(
            track("ac3", MimeTypes.AUDIO_AC3, 6), track("aac", MimeTypes.AUDIO_AAC, 2, default = true)))
        assertEquals("aac", chosen(
            track("aac", MimeTypes.AUDIO_AAC, 2, default = true), track("truehd", MimeTypes.AUDIO_TRUEHD, 8)))
        // Both flagged: back to the channel count
        assertEquals("ac3", chosen(
            track("aac", MimeTypes.AUDIO_AAC, 2, default = true), track("ac3", MimeTypes.AUDIO_AC3, 6, default = true)))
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
        assertEquals("aac", chosen(track("aac", MimeTypes.AUDIO_AAC, 2, system), track("dts", MimeTypes.AUDIO_DTS, 6, other)))
    }

    @Test
    fun aCommentaryGivesWayToTheFilm() {
        assertEquals("film", chosen(track("commentary", MimeTypes.AUDIO_AC3, 6, roles = C.ROLE_FLAG_COMMENTARY),
            track("film", MimeTypes.AUDIO_AAC, 2)))
    }

    @Test
    fun aTrackOnlyTriedGivesWayToOneTheDecoderStatesItPlays() {
        val renderers = arrayOf<RendererCapabilities>(
            Renderer("MediaCodecAudioRenderer", setOf(MimeTypes.AUDIO_AAC)),
            Renderer("FfmpegAudioRenderer", setOf(MimeTypes.AUDIO_AC3), exceeds = setOf(MimeTypes.AUDIO_DTS)),
        )
        assertEquals("ac3", chosen(track("dts", MimeTypes.AUDIO_DTS, 8), track("ac3", MimeTypes.AUDIO_AC3, 6),
            renderers = renderers))
        // But is played when nothing else is
        assertEquals("dts", chosen(track("dts", MimeTypes.AUDIO_DTS, 8), renderers = renderers))
    }

    @Test
    fun theUsersOwnChoiceStands() {
        assertEquals("aac", chosen(track("aac", MimeTypes.AUDIO_AAC, 2), track("truehd", MimeTypes.AUDIO_TRUEHD, 8),
            override = { TrackSelectionOverride(it[0], 0) }))
    }

    /**
     * The headset's own MediaCodecAudioRenderer over one AAC decoder that says it is in hardware or not, as
     * Android 10 (API 29) lets a decoder say: the same 5.1 AC-3 track wins
     * either way. Media3's own selector, for the record, took the stereo AAC
     * track whenever the decoder said hardware.
     */
    @Test
    @Config(sdk = [29])
    fun whetherTheHeadsetsDecoderIsInHardwareChangesNothing() {
        for (hardware in listOf(true, false)) {
            val decoder = MediaCodecInfoBuilder.newBuilder()
                .setName(if (hardware) "c2.vendor.aac.decoder" else "c2.android.aac.decoder")
                .setIsEncoder(false)
                .setIsVendor(hardware)
                .setIsSoftwareOnly(!hardware)
                .setIsHardwareAccelerated(hardware)
                .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                    .setMediaFormat(MediaFormat.createAudioFormat(MimeTypes.AUDIO_AAC, 48_000, 8))
                    .setProfileLevels(arrayOf())
                    .build())
                .build()
            // After building it: under Robolectric that reads the codec list, which then stays as it was
            reset()
            ShadowMediaCodecList.addCodec(decoder)
            val platform = MediaCodecAudioRenderer(app, MediaCodecSelector.DEFAULT,
                null, null, DefaultAudioSink.Builder(app).build())
            val renderers = arrayOf<RendererCapabilities>(platform, Renderer("FfmpegAudioRenderer", ffmpegTypes))
            val aac = track("aac", MimeTypes.AUDIO_AAC, 2)
            val ac3 = track("ac3", MimeTypes.AUDIO_AC3, 6)
            assertEquals("the platform plays AAC (hardware: $hardware)", C.FORMAT_HANDLED,
                RendererCapabilities.getFormatSupport(platform.supportsFormat(aac)))
            assertEquals("hardware: $hardware", if (hardware) RendererCapabilities.HARDWARE_ACCELERATION_SUPPORTED
                else RendererCapabilities.HARDWARE_ACCELERATION_NOT_SUPPORTED,
                RendererCapabilities.getHardwareAccelerationSupport(platform.supportsFormat(aac)))

            assertEquals("hardware: $hardware", "ac3", chosen(aac, ac3, renderers = renderers))
            assertEquals("hardware: $hardware", "dts",
                chosen(aac, track("dts", MimeTypes.AUDIO_DTS, 6), renderers = renderers))
            assertEquals("hardware: $hardware", "aac6",
                chosen(track("aac6", MimeTypes.AUDIO_AAC, 6), track("ac3", MimeTypes.AUDIO_AC3, 2), renderers = renderers))
            // What made the rule ours
            assertEquals("Media3, hardware: $hardware", if (hardware) "aac" else "ac3",
                chosen(aac, ac3, renderers = renderers, selector = DefaultTrackSelector(app)))
        }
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

    @Test
    fun aTrackNeitherDecoderPlaysIsPassedOver() {
        // MPEG-H and Opus: neither the headset nor FFmpeg here, however they rank otherwise
        assertEquals("aac", chosen(track("mpegh", MimeTypes.AUDIO_MPEGH_MHA1, 8, default = true),
            track("aac", MimeTypes.AUDIO_AAC, 2)))
        assertEquals("ac3", chosen(track("ac3", MimeTypes.AUDIO_AC3, 6), track("opus", MimeTypes.AUDIO_OPUS, 8)))
        // With none either plays, no audio track at all, and no error
        assertTrue(selections(listOf(TrackGroup(track("mpegh", MimeTypes.AUDIO_MPEGH_MHA1, 8)),
            TrackGroup(track("opus", MimeTypes.AUDIO_OPUS, 2)))).isEmpty())
    }

    /**
     * A forced subtitle goes with the audio's language, and that is the
     * language of the track the rule picks, not of Media3's: Media3 gives its
     * text selection the audio selection this selector returns.
     */
    @Test
    fun aForcedSubtitleFollowsTheAudioLanguageThePlayerStartsWith() {
        val system = Util.getSystemLanguageCodes()[0]
        val (a, b) = listOf("ja", "ko", "fr").filter { !system.startsWith(it) }
        fun forced(id: String, language: String) = Format.Builder().setId(id).setSampleMimeType(MimeTypes.TEXT_VTT)
            .setLanguage(language).setSelectionFlags(C.SELECTION_FLAG_FORCED).build()
        val groups = listOf(
            TrackGroup(track("aac", MimeTypes.AUDIO_AAC, 2, a)), TrackGroup(track("dts", MimeTypes.AUDIO_DTS, 6, b)),
            TrackGroup(forced("forced-$a", a)), TrackGroup(forced("forced-$b", b)))
        val renderers = arrayOf(*renderers, TextRenderer())
        fun ids(selected: List<ExoTrackSelection>) = selected.map { it.selectedFormat.id }.toSet()

        // The 5.1 DTS track, and the forced subtitle in its language
        assertEquals(setOf("dts", "forced-$b"), ids(selections(groups, renderers)))
        // With the preferred audio language changed, the stereo track, and the subtitle with it
        assertEquals(setOf("aac", "forced-$a"),
            ids(selections(groups, renderers) { it.setPreferredAudioLanguage(a) }))
        // Media3's own, for the record, took the stereo track to begin with
        assertEquals(setOf("aac", "forced-$a"), ids(selections(groups, renderers, DefaultTrackSelector(app))))
    }

    /**
     * Media3's maxAudioChannelCount: a track within it before one beyond it,
     * after the languages, the default flag and the role, where Media3 has it;
     * beyond it only when no track is within it, and not at all without
     * exceedAudioConstraintsIfNecessary.
     */
    @Test
    fun aMaximumChannelCountIsKept() {
        val stereo: (DefaultTrackSelector.Parameters.Builder) -> Unit = { it.setMaxAudioChannelCount(2) }
        assertEquals("aac", chosen(track("aac", MimeTypes.AUDIO_AAC, 2), track("ac3", MimeTypes.AUDIO_AC3, 6),
            parameters = stereo))
        assertEquals("aac", chosen(track("truehd", MimeTypes.AUDIO_TRUEHD, 8),
            track("aac", MimeTypes.AUDIO_AAC, 2), parameters = stereo))
        assertEquals("ja", chosen(track("ja", MimeTypes.AUDIO_AC3, 6, "ja"), track("ko", MimeTypes.AUDIO_AAC, 2, "ko"),
            audioLanguage = "ja", parameters = stereo))
        // None within it: the rule as ever
        assertEquals("truehd", chosen(track("ac3", MimeTypes.AUDIO_AC3, 6), track("truehd", MimeTypes.AUDIO_TRUEHD, 8),
            parameters = stereo))
        // Not to be exceeded: only the track within it, or none
        val strictly: (DefaultTrackSelector.Parameters.Builder) -> Unit =
            { it.setMaxAudioChannelCount(2).setExceedAudioConstraintsIfNecessary(false) }
        assertEquals("aac", chosen(track("ac3", MimeTypes.AUDIO_AC3, 6), track("aac", MimeTypes.AUDIO_AAC, 2),
            parameters = strictly))
        assertTrue(selections(listOf(TrackGroup(track("ac3", MimeTypes.AUDIO_AC3, 6))), parameters = strictly).isEmpty())
    }

    /**
     * An HLS or DASH rendition with several bitrates stays adaptive when the
     * rule picks it over the one Media3 would: here the 5.1 AC-3 one FFmpeg
     * decodes, over a stereo AAC one the headset decodes in hardware, which
     * Media3 ranks first.
     */
    @Test
    fun anAdaptiveRenditionTheRulePicksStaysAdaptive() {
        class Adaptive(private val name: String, private val mime: String, private val hardware: Boolean) :
            RendererCapabilities {
            override fun getName() = name
            override fun getTrackType() = C.TRACK_TYPE_AUDIO
            override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
                if (format.sampleMimeType == mime) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE,
                RendererCapabilities.ADAPTIVE_SEAMLESS, RendererCapabilities.TUNNELING_NOT_SUPPORTED,
                if (hardware) RendererCapabilities.HARDWARE_ACCELERATION_SUPPORTED
                else RendererCapabilities.HARDWARE_ACCELERATION_NOT_SUPPORTED,
                RendererCapabilities.DECODER_SUPPORT_PRIMARY)
            override fun supportsMixedMimeTypeAdaptation() = RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
        }
        val renderers = arrayOf<RendererCapabilities>(
            Adaptive("MediaCodecAudioRenderer", MimeTypes.AUDIO_AAC, hardware = true),
            Adaptive("FfmpegAudioRenderer", MimeTypes.AUDIO_AC3, hardware = false),
        )
        fun rendition(name: String, mime: String, channels: Int, vararg bitrates: Int) = TrackGroup(name,
            *bitrates.map { track("$name-$it", mime, channels, bitrate = it) }.toTypedArray())
        val stereo = rendition("stereo", MimeTypes.AUDIO_AAC, 2, 64_000, 128_000, 256_000)
        val surround = rendition("surround", MimeTypes.AUDIO_AC3, 6, 192_000, 384_000, 640_000)

        val ours = selections(listOf(stereo, surround), renderers).single()
        assertSame(surround, ours.trackGroup)
        assertEquals("all three bitrates", 3, ours.length())
        // Media3's own: the stereo one, as adaptive
        val media3 = selections(listOf(stereo, surround), renderers, DefaultTrackSelector(app)).single()
        assertSame(stereo, media3.trackGroup)
        assertEquals(3, media3.length())
        // Where Media3 picks the same rendition, its selection is the one kept, as before
        val alone = selections(listOf(surround), renderers).single()
        assertSame(surround, alone.trackGroup)
        assertEquals(3, alone.length())
    }
}
