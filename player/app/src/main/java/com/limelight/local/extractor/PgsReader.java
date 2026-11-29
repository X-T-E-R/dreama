package com.limelight.local.extractor;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.ts.ElementaryStreamReader;
import androidx.media3.extractor.ts.TsPayloadReader;

import java.util.Arrays;

/**
 * Blu-ray PGS subtitles (stream type 0x90). The stream is a run of segments
 * (a type byte, a 16-bit length, the payload), usually one per PES packet;
 * a display set runs from a presentation composition segment (0x16) to an
 * end segment (0x80). Each set becomes one key-frame sample, its segments as
 * they came, at the PTS of the PES its composition segment starts in. That
 * is what Media3's PgsParser reads (as it does from Matroska), whether the
 * extractor turns it into cues or the renderer does.
 *
 * <p>Segments before the first composition segment, and after a seek until
 * the next one, belong to a set already lost and are skipped. A segment type
 * PGS does not have means the stream is not where it was thought to be: the
 * set is dropped and the rest of that PES skipped.
 */
@OptIn(markerClass = UnstableApi.class)
final class PgsReader implements ElementaryStreamReader {

    static final int SEGMENT_PALETTE = 0x14;
    static final int SEGMENT_OBJECT = 0x15;
    static final int SEGMENT_PRESENTATION = 0x16;
    static final int SEGMENT_WINDOW = 0x17;
    static final int SEGMENT_END = 0x80;

    private static final int SEGMENT_HEADER_SIZE = 3;
    /** Far above any real set (a 1920x1080 bitmap run-length coded); bounds a broken stream. */
    private static final int MAX_SET_SIZE = 4 << 20;

    @Nullable
    private final String language;

    private final byte[] header = new byte[SEGMENT_HEADER_SIZE];
    private final ParsableByteArray sampleData = new ParsableByteArray();
    private TrackOutput output;

    private long pesTimeUs;
    private boolean skippingPes;

    private int headerBytes;
    private long headerPesTimeUs;
    private int segmentType;
    private int segmentRemaining;

    // The display set being collected; inSet is false while waiting for a composition segment
    private boolean inSet;
    private long setTimeUs;
    private byte[] set = new byte[4096];
    private int setSize;

    PgsReader(@Nullable String language) {
        this.language = language;
    }

    @Override
    public void seek() {
        skippingPes = false;
        headerBytes = 0;
        segmentRemaining = 0;
        inSet = false;
        setSize = 0;
    }

    @Override
    public void createTracks(ExtractorOutput extractorOutput, TsPayloadReader.TrackIdGenerator idGenerator) {
        idGenerator.generateNewId();
        output = extractorOutput.track(idGenerator.getTrackId(), C.TRACK_TYPE_TEXT);
        output.format(new Format.Builder()
                .setId(idGenerator.getFormatId())
                .setContainerMimeType(MimeTypes.VIDEO_MP2T)
                .setSampleMimeType(MimeTypes.APPLICATION_PGS)
                .setLanguage(language)
                .build());
    }

    @Override
    public void packetStarted(long pesTimeUs, @TsPayloadReader.Flags int flags) {
        this.pesTimeUs = pesTimeUs;
        if (skippingPes) {
            // Realign on this PES: segments start PES packets
            skippingPes = false;
            headerBytes = 0;
            segmentRemaining = 0;
        }
    }

    @Override
    public void consume(ParsableByteArray data) {
        while (data.bytesLeft() > 0) {
            if (skippingPes) {
                data.skipBytes(data.bytesLeft());
                return;
            }
            if (segmentRemaining == 0 && headerBytes < SEGMENT_HEADER_SIZE) {
                if (headerBytes == 0) {
                    headerPesTimeUs = pesTimeUs;
                }
                int n = Math.min(SEGMENT_HEADER_SIZE - headerBytes, data.bytesLeft());
                data.readBytes(header, headerBytes, n);
                headerBytes += n;
                if (headerBytes == SEGMENT_HEADER_SIZE) {
                    segmentStarted();
                }
                continue;
            }
            int n = Math.min(segmentRemaining, data.bytesLeft());
            if (inSet) {
                data.readBytes(set, setSize, n);
                setSize += n;
            } else {
                data.skipBytes(n);
            }
            segmentRemaining -= n;
            if (segmentRemaining == 0) {
                segmentFinished();
            }
        }
    }

    private void segmentStarted() {
        segmentType = header[0] & 0xFF;
        segmentRemaining = (header[1] & 0xFF) << 8 | (header[2] & 0xFF);
        switch (segmentType) {
            case SEGMENT_PRESENTATION:
                // A set starts here; one left without its end is dropped
                inSet = true;
                setTimeUs = headerPesTimeUs;
                setSize = 0;
                break;
            case SEGMENT_PALETTE:
            case SEGMENT_OBJECT:
            case SEGMENT_WINDOW:
            case SEGMENT_END:
                break;
            default:
                inSet = false;
                skippingPes = true;
                return;
        }
        if (inSet) {
            if (setSize + SEGMENT_HEADER_SIZE + segmentRemaining > MAX_SET_SIZE) {
                inSet = false;
            } else {
                ensureCapacity(setSize + SEGMENT_HEADER_SIZE + segmentRemaining);
                System.arraycopy(header, 0, set, setSize, SEGMENT_HEADER_SIZE);
                setSize += SEGMENT_HEADER_SIZE;
            }
        }
        if (segmentRemaining == 0) {
            segmentFinished();
        }
    }

    private void segmentFinished() {
        headerBytes = 0;
        if (segmentType != SEGMENT_END || !inSet) {
            return;
        }
        inSet = false;
        if (setTimeUs == C.TIME_UNSET) {
            return; // A PES without a PTS: no time to show the set at
        }
        sampleData.reset(set, setSize);
        output.sampleData(sampleData, setSize);
        output.sampleMetadata(setTimeUs, C.BUFFER_FLAG_KEY_FRAME, setSize, 0, null);
        setSize = 0;
    }

    private void ensureCapacity(int size) {
        if (size > set.length) {
            set = Arrays.copyOf(set, Math.max(size, Math.min(MAX_SET_SIZE, set.length * 2)));
        }
    }
}
