package com.limelight.local.audio;

import android.content.Context;
import android.util.Pair;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;

import com.limelight.local.extractor.HdmvPayloadReaderFactory;

import java.util.Arrays;
import java.util.List;

/**
 * Media3's track selector with the app's own rule for the audio track an
 * item starts with. Video and text, the user's own choice of track (an
 * override) and everything else are Media3's.
 *
 * <p>Media3 ranks the audio tracks a renderer can play by a long list that
 * puts whether the decoder is hardware accelerated, and whether a format is
 * within the device's channel constraints (more than two channels only for
 * Dolby formats on a device without a spatializer), ahead of the channel
 * count. So which track a film started with depended on how the headset's
 * AAC decoder happens to describe itself, and a 5.1 DTS or TrueHD track lost
 * to a 2.0 AAC one where a 5.1 AC-3 track won. Every track here is downmixed
 * to the same stereo, by the platform's decoder or by FFmpeg, so none of that
 * says anything about which track is better. The rule, the same for every
 * codec either decoder plays:
 *
 * <ol>
 *   <li>within the decoder's stated capabilities, before a track it is only
 *       tried with;
 *   <li>the preferred audio language ({@link Parameters#preferredAudioLanguages},
 *       matched as Media3 matches it);
 *   <li>the container's default flag;
 *   <li>a main track (or one with no role) before commentary or a description;
 *   <li>the system language;
 *   <li>more channels, up to {@value #MAX_RANKED_CHANNELS} (7.1): 5.1 and 7.1
 *       before 2.0, before mono; more than 7.1 ranks as 7.1, as it is folded
 *       into it;
 *   <li>the codec, by what it carries: TrueHD, DTS-HD, DTS:X, FLAC, ALAC, PCM, then
 *       E-AC-3 with Atmos, E-AC-3, AC-4, DTS, AC-3, DTS Express, AAC, Opus,
 *       Vorbis, MP3, MP2;
 *   <li>the higher bitrate, then the higher sample rate, then the first.
 * </ol>
 *
 * <p>Media3's own pick stands when it is the same track (so an adaptive
 * selection within a group, which only Media3 builds, is kept); otherwise the
 * pick here is taken as a fixed selection. It is made with the tracks, before
 * anything is rendered, so the track never switches audibly.
 */
@OptIn(markerClass = UnstableApi.class)
public class LocalTrackSelector extends DefaultTrackSelector {

    /** The most channels that rank higher: the downmix takes up to 7.1 as it is. */
    static final int MAX_RANKED_CHANNELS = 8;

    // Best first
    private static final List<String> CODEC_ORDER = Arrays.asList(
            MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_X, MimeTypes.AUDIO_FLAC,
            MimeTypes.AUDIO_ALAC, MimeTypes.AUDIO_RAW, HdmvPayloadReaderFactory.MIME_LPCM,
            MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_AC4, MimeTypes.AUDIO_DTS,
            MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_DTS_EXPRESS, MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_OPUS,
            MimeTypes.AUDIO_VORBIS, MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_MPEG_L2, MimeTypes.AUDIO_MPEG_L1);

    public LocalTrackSelector(Context context) {
        super(context);
    }

    @Nullable
    @Override
    protected Pair<ExoTrackSelection.Definition, Integer> selectAudioTrack(
            MappedTrackInfo mappedTrackInfo,
            @RendererCapabilities.Capabilities int[][][] rendererFormatSupports,
            @RendererCapabilities.AdaptiveSupport int[] rendererMixedMimeTypeAdaptationSupports,
            Parameters params)
            throws ExoPlaybackException {
        Pair<ExoTrackSelection.Definition, Integer> media3 = super.selectAudioTrack(
                mappedTrackInfo, rendererFormatSupports, rendererMixedMimeTypeAdaptationSupports, params);
        String[] systemLanguages = Util.getSystemLanguageCodes();
        Rank best = null;
        for (int r = 0; r < mappedTrackInfo.getRendererCount(); r++) {
            if (mappedTrackInfo.getRendererType(r) != C.TRACK_TYPE_AUDIO) {
                continue;
            }
            TrackGroupArray groups = mappedTrackInfo.getTrackGroups(r);
            for (int g = 0; g < groups.length; g++) {
                TrackGroup group = groups.get(g);
                for (int t = 0; t < group.length; t++) {
                    Rank rank = Rank.of(r, group, t, rendererFormatSupports[r][g][t], params, systemLanguages);
                    // Strictly better only: the first of equals wins, the platform's renderer before FFmpeg's
                    if (rank != null && (best == null || rank.compareTo(best) > 0)) {
                        best = rank;
                    }
                }
            }
        }
        if (best == null) {
            return media3;
        }
        if (media3 != null && media3.first.group == best.group && contains(media3.first.tracks, best.track)) {
            return media3;
        }
        return Pair.create(new ExoTrackSelection.Definition(best.group, best.track), best.renderer);
    }

    private static boolean contains(int[] tracks, int track) {
        for (int t : tracks) {
            if (t == track) {
                return true;
            }
        }
        return false;
    }

    /** Where a codec stands in {@link #CODEC_ORDER}: higher is better, 0 for one not in it. */
    static int codecRank(@Nullable String mimeType) {
        int i = mimeType != null ? CODEC_ORDER.indexOf(mimeType) : -1;
        return i < 0 ? 0 : CODEC_ORDER.size() - i;
    }

    /** One playable track, comparable by the rule above: greater is better. */
    static final class Rank implements Comparable<Rank> {
        final int renderer;
        final TrackGroup group;
        final int track;
        private final boolean withinCapabilities;
        private final int languageIndex;
        private final int languageScore;
        private final boolean isDefault;
        private final boolean isMain;
        private final int systemLanguageIndex;
        private final int systemLanguageScore;
        private final int channels;
        private final int codec;
        private final int bitrate;
        private final int sampleRate;

        private Rank(int renderer, TrackGroup group, int track, boolean withinCapabilities, int[] language,
                     int[] systemLanguage) {
            Format format = group.getFormat(track);
            this.renderer = renderer;
            this.group = group;
            this.track = track;
            this.withinCapabilities = withinCapabilities;
            languageIndex = language[0];
            languageScore = language[1];
            isDefault = (format.selectionFlags & C.SELECTION_FLAG_DEFAULT) != 0;
            isMain = format.roleFlags == 0 || (format.roleFlags & C.ROLE_FLAG_MAIN) != 0;
            systemLanguageIndex = systemLanguage[0];
            systemLanguageScore = systemLanguage[1];
            // Not stated: taken as stereo, neither the best nor the worst
            channels = Math.min(format.channelCount == Format.NO_VALUE ? 2 : format.channelCount,
                    MAX_RANKED_CHANNELS);
            codec = codecRank(format.sampleMimeType);
            bitrate = format.bitrate;
            sampleRate = format.sampleRate;
        }

        /** The track's rank, or null when the renderer cannot play it under these parameters. */
        @Nullable
        static Rank of(int renderer, TrackGroup group, int track, @RendererCapabilities.Capabilities int support,
                       Parameters params, String[] systemLanguages) {
            if (!RendererCapabilities.isFormatSupported(support, params.exceedRendererCapabilitiesIfNecessary)) {
                return null;
            }
            Format format = group.getFormat(track);
            boolean withinConstraints =
                    (format.bitrate == Format.NO_VALUE || format.bitrate <= params.maxAudioBitrate)
                            && (format.channelCount == Format.NO_VALUE
                            || format.channelCount <= params.maxAudioChannelCount);
            if (!withinConstraints && !params.exceedAudioConstraintsIfNecessary) {
                return null;
            }
            return new Rank(renderer, group, track,
                    RendererCapabilities.isFormatSupported(support, /* allowExceedsCapabilities= */ false),
                    bestLanguage(format, params.preferredAudioLanguages.toArray(new String[0])),
                    bestLanguage(format, systemLanguages));
        }

        /** The first of the languages the format's matches, and how well: {index, score}. */
        private static int[] bestLanguage(Format format, String[] languages) {
            for (int i = 0; i < languages.length; i++) {
                int score = getFormatLanguageScore(format, languages[i], /* allowUndeterminedFormatLanguage= */ false);
                if (score > 0) {
                    return new int[] {i, score};
                }
            }
            return new int[] {Integer.MAX_VALUE, 0};
        }

        @Override
        public int compareTo(Rank o) {
            int c = Boolean.compare(withinCapabilities, o.withinCapabilities);
            if (c == 0) c = Integer.compare(o.languageIndex, languageIndex);
            if (c == 0) c = Integer.compare(languageScore, o.languageScore);
            if (c == 0) c = Boolean.compare(isDefault, o.isDefault);
            if (c == 0) c = Boolean.compare(isMain, o.isMain);
            if (c == 0) c = Integer.compare(o.systemLanguageIndex, systemLanguageIndex);
            if (c == 0) c = Integer.compare(systemLanguageScore, o.systemLanguageScore);
            if (c == 0) c = Integer.compare(channels, o.channels);
            if (c == 0) c = Integer.compare(codec, o.codec);
            if (c == 0) c = Integer.compare(bitrate, o.bitrate);
            if (c == 0) c = Integer.compare(sampleRate, o.sampleRate);
            return c;
        }
    }
}
