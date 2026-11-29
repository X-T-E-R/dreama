package com.limelight.local.extractor;

import android.util.SparseArray;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.extractor.ts.ElementaryStreamReader;
import androidx.media3.extractor.ts.PesReader;
import androidx.media3.extractor.ts.TsExtractor;
import androidx.media3.extractor.ts.TsPayloadReader;

/**
 * Media3's payload readers plus the Blu-ray (HDMV) stream types:
 * <ul>
 *   <li>0x83 Dolby TrueHD, with or without its AC-3 core ({@link TrueHdReader}, TrueHD only)</li>
 *   <li>0x84 E-AC-3 and 0xA1 secondary E-AC-3, as E-AC-3</li>
 *   <li>0x85 DTS-HD High Resolution, 0x86 DTS-HD Master Audio and 0xA2 secondary DTS-HD,
 *       as DTS (Media3's DtsReader takes the core and the extension substream together)</li>
 *   <li>0x90 PGS subtitles ({@link PgsReader})</li>
 *   <li>0xEA VC-1 and 0x80 LPCM, which nothing here reads, as tracks that only name their
 *       format ({@link #MIME_VC1}, {@link #MIME_LPCM}) and carry no samples. No decoder
 *       takes those types, so the player says it cannot decode the picture instead of
 *       playing sound over black, and lists the sound as one it cannot play</li>
 *   <li>0x91 interactive graphics and 0x92 text subtitles: no track</li>
 * </ul>
 * DTS under 0x82 is Media3's own (enabled with the flag LocalExtractorsFactory has always set).
 *
 * <p>Two of these types mean something else outside Blu-ray: 0x80 is DigiCipher II
 * video (MPEG-2) and 0x86 SCTE-35 splice information. They get the Blu-ray
 * meaning only in HDMV mode: always for .m2ts ({@code forceHdmv}), and for a
 * plain .ts only when the program's descriptors ({@link HdmvTsExtractor} finds
 * them) or the stream's carry an "HDMV" registration descriptor, as Blu-ray
 * authoring tools write. The other Blu-ray types clash with nothing Media3
 * reads, so a remux saved as plain .ts gets them anyway.
 */
@OptIn(markerClass = UnstableApi.class)
public final class HdmvPayloadReaderFactory implements TsPayloadReader.Factory {

    /** The sample type a Blu-ray LPCM track is listed with; nothing decodes it. */
    public static final String MIME_LPCM = "audio/x-hdmv-lpcm";
    /**
     * The sample type a VC-1 track is listed with. Not {@code video/wvc1}: a headset
     * with a VC-1 decoder would select the track and wait for samples that never come.
     */
    public static final String MIME_VC1 = "video/x-hdmv-vc1";

    static final int STREAM_TYPE_LPCM = 0x80;
    static final int STREAM_TYPE_TRUEHD = 0x83;
    static final int STREAM_TYPE_E_AC3 = 0x84;
    static final int STREAM_TYPE_DTS_HD_HRA = 0x85;
    static final int STREAM_TYPE_DTS_HD_MA = 0x86;
    static final int STREAM_TYPE_PGS = 0x90;
    static final int STREAM_TYPE_IG = 0x91;
    static final int STREAM_TYPE_TEXT_SUBTITLE = 0x92;
    static final int STREAM_TYPE_SECONDARY_E_AC3 = 0xA1;
    static final int STREAM_TYPE_SECONDARY_DTS_HD = 0xA2;
    static final int STREAM_TYPE_VC1 = 0xEA;

    private static final int DESCRIPTOR_TAG_REGISTRATION = 0x05;
    private static final long FORMAT_IDENTIFIER_HDMV = 0x48444D56L; // "HDMV"

    private final boolean forceHdmv;
    // The program registered as HDMV (set by HdmvTsExtractor before the streams are created)
    private boolean programHdmv;
    private final DefaultTsPayloadReaderFactory media3 =
            new DefaultTsPayloadReaderFactory(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS);

    /** @param forceHdmv Whether 0x80 and 0x86 always take their Blu-ray meaning (.m2ts). */
    public HdmvPayloadReaderFactory(boolean forceHdmv) {
        this.forceHdmv = forceHdmv;
    }

    /** Whether the stream's program carries an "HDMV" registration descriptor. */
    void setProgramHdmv(boolean programHdmv) {
        this.programHdmv = programHdmv;
    }

    @Override
    public SparseArray<TsPayloadReader> createInitialPayloadReaders() {
        return media3.createInitialPayloadReaders();
    }

    @Nullable
    @Override
    public TsPayloadReader createPayloadReader(int streamType, TsPayloadReader.EsInfo esInfo) {
        switch (streamType) {
            case STREAM_TYPE_TRUEHD:
                return new PesReader(new TrueHdReader(esInfo.language, esInfo.getRoleFlags()));
            case STREAM_TYPE_E_AC3:
            case STREAM_TYPE_SECONDARY_E_AC3:
                return media3.createPayloadReader(TsExtractor.TS_STREAM_TYPE_E_AC3, esInfo);
            case STREAM_TYPE_DTS_HD_HRA:
            case STREAM_TYPE_SECONDARY_DTS_HD:
                return media3.createPayloadReader(TsExtractor.TS_STREAM_TYPE_HDMV_DTS, esInfo);
            case STREAM_TYPE_PGS:
                return new PesReader(new PgsReader(esInfo.language));
            case STREAM_TYPE_IG:
            case STREAM_TYPE_TEXT_SUBTITLE:
                return null;
            case STREAM_TYPE_VC1:
                return new PesReader(new FormatOnlyReader(C.TRACK_TYPE_VIDEO, MIME_VC1, null));
            case STREAM_TYPE_LPCM:
                // Listed, rather than an MPEG-2 decoder fed PCM
                return isHdmv(esInfo)
                        ? new PesReader(new FormatOnlyReader(C.TRACK_TYPE_AUDIO, MIME_LPCM, esInfo.language))
                        : media3.createPayloadReader(streamType, esInfo);
            case STREAM_TYPE_DTS_HD_MA:
                return media3.createPayloadReader(
                        isHdmv(esInfo) ? TsExtractor.TS_STREAM_TYPE_HDMV_DTS : streamType, esInfo);
            default:
                return media3.createPayloadReader(streamType, esInfo);
        }
    }

    private boolean isHdmv(TsPayloadReader.EsInfo esInfo) {
        return forceHdmv || programHdmv || hasHdmvRegistration(esInfo.descriptorBytes);
    }

    /** Whether an ES_info descriptor loop has a registration descriptor for "HDMV". */
    static boolean hasHdmvRegistration(byte[] descriptors) {
        int i = 0;
        while (i + 2 <= descriptors.length) {
            int tag = descriptors[i] & 0xFF;
            int length = descriptors[i + 1] & 0xFF;
            int body = i + 2;
            if (body + length > descriptors.length) {
                return false;
            }
            if (tag == DESCRIPTOR_TAG_REGISTRATION && length >= 4) {
                long id = ((descriptors[body] & 0xFFL) << 24) | ((descriptors[body + 1] & 0xFF) << 16)
                        | ((descriptors[body + 2] & 0xFF) << 8) | (descriptors[body + 3] & 0xFF);
                if (id == FORMAT_IDENTIFIER_HDMV) {
                    return true;
                }
            }
            i = body + length;
        }
        return false;
    }

    /**
     * A track that only names its format, in a sample type no decoder takes.
     * The player sees a picture or a sound it has no decoder for and says so.
     * Left unselected, as a track nothing can decode is, it holds nothing up:
     * ProgressiveMediaPeriod only needs a track's format to finish preparing,
     * and buffering only waits on enabled tracks.
     */
    static final class FormatOnlyReader implements ElementaryStreamReader {

        private final @C.TrackType int trackType;
        private final String sampleMimeType;
        @Nullable
        private final String language;

        FormatOnlyReader(@C.TrackType int trackType, String sampleMimeType, @Nullable String language) {
            this.trackType = trackType;
            this.sampleMimeType = sampleMimeType;
            this.language = language;
        }

        @Override
        public void createTracks(ExtractorOutput extractorOutput, TsPayloadReader.TrackIdGenerator idGenerator) {
            idGenerator.generateNewId();
            extractorOutput.track(idGenerator.getTrackId(), trackType)
                    .format(new Format.Builder()
                            .setId(idGenerator.getFormatId())
                            .setContainerMimeType(MimeTypes.VIDEO_MP2T)
                            .setSampleMimeType(sampleMimeType)
                            .setLanguage(language)
                            .build());
        }

        @Override
        public void seek() {
        }

        @Override
        public void packetStarted(long pesTimeUs, @TsPayloadReader.Flags int flags) {
        }

        @Override
        public void consume(ParsableByteArray data) {
            data.skipBytes(data.bytesLeft());
        }
    }
}
