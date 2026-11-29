package com.limelight.local.extractor;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.ParserException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.extractor.text.SubtitleParser;

import java.io.IOException;
import java.util.Locale;

/**
 * Media3's Matroska extractor, but an audio track in a codec it does not read
 * (MLP, RealAudio, WavPack, TTA…) is listed rather than left out. Media3
 * drops such a track as if it were not there, so a file whose only sound is
 * MLP played silent with nothing said. Listed, with a sample type no decoder
 * takes and no samples, it is never selected; the palette shows it as one it
 * cannot play, and when it is the only audio the player says the sound
 * cannot be decoded ({@code checkUndecodableTracks}), naming MLP.
 */
@OptIn(markerClass = UnstableApi.class)
public final class MatroskaAllAudioExtractor implements Extractor {

    /** The sample type a Matroska MLP track is listed with ({@code A_MLP}); nothing decodes it. */
    public static final String MIME_MLP = "audio/x-mlp";

    private static final String CODEC_MLP = "A_MLP";
    // MatroskaExtractor's element ids
    private static final int ID_TRACK_ENTRY = 0xAE;
    private static final int ID_LANGUAGE = 0x22B59C;

    private final Lister lister;

    public MatroskaAllAudioExtractor(SubtitleParser.Factory subtitleParserFactory, @MatroskaExtractor.Flags int flags) {
        lister = new Lister(subtitleParserFactory, flags);
    }

    /** The sample type an audio track in Matroska codec {@code codecId} is listed with. */
    static String placeholderMime(String codecId) {
        return CODEC_MLP.equals(codecId) ? MIME_MLP
                : "audio/x-matroska-" + codecId.toLowerCase(Locale.ROOT).replace('/', '-');
    }

    @Override
    public boolean sniff(ExtractorInput input) throws IOException {
        return lister.sniff(input);
    }

    @Override
    public void init(ExtractorOutput output) {
        // MatroskaExtractor.init is final: the lister is handed the output here
        lister.output = output;
        lister.init(output);
    }

    @Override
    public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
        return lister.read(input, seekPosition);
    }

    @Override
    public void seek(long position, long timeUs) {
        lister.seek(position, timeUs);
    }

    @Override
    public void release() {
        lister.release();
    }

    @Override
    public Extractor getUnderlyingImplementation() {
        return lister;
    }

    private static final class Lister extends MatroskaExtractor {

        @Nullable ExtractorOutput output;
        @Nullable private String language;

        Lister(SubtitleParser.Factory subtitleParserFactory, int flags) {
            super(subtitleParserFactory, flags);
        }

        @Override
        protected void startMasterElement(int id, long contentPosition, long contentSize) throws ParserException {
            super.startMasterElement(id, contentPosition, contentSize);
            if (id == ID_TRACK_ENTRY) {
                language = null;
            }
        }

        @Override
        protected void stringElement(int id, String value) throws ParserException {
            super.stringElement(id, value);
            if (id == ID_LANGUAGE) {
                language = value;
            }
        }

        @Override
        protected void endMasterElement(int id) throws ParserException {
            Track track = id == ID_TRACK_ENTRY ? getCurrentTrack(id) : null;
            super.endMasterElement(id);
            // A track Media3 kept has its output by now
            if (track == null || track.output != null || track.type != C.TRACK_TYPE_AUDIO
                    || track.codecId == null || output == null) {
                return;
            }
            output.track(track.number, C.TRACK_TYPE_AUDIO).format(new Format.Builder()
                    .setId(Integer.toString(track.number))
                    .setContainerMimeType(MimeTypes.VIDEO_MATROSKA)
                    .setSampleMimeType(placeholderMime(track.codecId))
                    .setCodecs(track.codecId)
                    .setChannelCount(track.channelCount)
                    .setSampleRate(track.sampleRate)
                    .setLanguage(language != null ? language : "eng")
                    .setLabel(track.name)
                    .setSelectionFlags((track.flagDefault ? C.SELECTION_FLAG_DEFAULT : 0)
                            | (track.flagForced ? C.SELECTION_FLAG_FORCED : 0))
                    .build());
        }
    }
}
