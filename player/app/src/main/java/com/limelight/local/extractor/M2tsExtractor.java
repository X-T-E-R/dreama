package com.limelight.local.extractor;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.ts.TsExtractor;

import java.io.EOFException;
import java.io.IOException;

/**
 * Blu-ray and AVCHD transport streams (.m2ts, .mts): 192-byte packets, each a
 * 4-byte TP_extra_header and a 188-byte MPEG-TS packet. A {@link TsExtractor}
 * with the Blu-ray stream types ({@link HdmvPayloadReaderFactory}, HDMV
 * meanings forced) reads them through {@link M2tsExtractorInput}; byte
 * positions it asks to seek to, and those in its seek map, are mapped back to
 * the file's.
 */
@OptIn(markerClass = UnstableApi.class)
public final class M2tsExtractor implements Extractor {

    /**
     * Packets that must line up for {@link #sniff}, as TsExtractor wants five
     * 188-byte ones. Shorter files are not taken: two sync bytes 192 bytes apart
     * are too weak a sign, and such a file holds no picture anyway.
     */
    private static final int SNIFF_PACKET_COUNT = 5;

    private final TsExtractor ts;
    private final PositionHolder virtualSeek = new PositionHolder();
    @Nullable
    private M2tsExtractorInput wrapped;

    /**
     * @param subtitleParserFactory The parser factory DefaultExtractorsFactory hands its TsExtractor.
     * @param textTrackTranscoding  Whether subtitles are parsed during extraction (Media3's default).
     */
    public M2tsExtractor(SubtitleParser.Factory subtitleParserFactory, boolean textTrackTranscoding) {
        ts = new TsExtractor(
                TsExtractor.MODE_SINGLE_PMT,
                textTrackTranscoding ? 0 : TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                subtitleParserFactory,
                new TimestampAdjuster(0),
                new HdmvPayloadReaderFactory(/* forceHdmv= */ true),
                TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES);
    }

    /**
     * Only files that start on a packet: a sync byte after each of the first
     * {@link #SNIFF_PACKET_COUNT} headers. Blu-ray and camcorder files always do.
     */
    @Override
    public boolean sniff(ExtractorInput input) throws IOException {
        byte[] head = new byte[SNIFF_PACKET_COUNT * M2tsExtractorInput.PACKET_SIZE];
        try {
            if (!input.peekFully(head, 0, head.length, /* allowEndOfInput= */ true)) {
                return false;
            }
        } catch (EOFException e) {
            return false; // Shorter than that
        }
        for (int i = 0; i < SNIFF_PACKET_COUNT; i++) {
            if (head[M2tsExtractorInput.HEADER_SIZE + i * M2tsExtractorInput.PACKET_SIZE]
                    != TsExtractor.TS_SYNC_BYTE) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void init(ExtractorOutput output) {
        ts.init(new PhysicalPositionsOutput(output));
    }

    @Override
    public @ReadResult int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
        M2tsExtractorInput w = wrapped;
        if (w == null || w.physicalInput() != input) {
            // A new input after every seek and load retry; nothing is carried over
            w = new M2tsExtractorInput(input);
            wrapped = w;
        }
        int result = ts.read(w, virtualSeek);
        if (result == RESULT_SEEK) {
            seekPosition.position = M2tsExtractorInput.toPhysical(virtualSeek.position);
        }
        return result;
    }

    @Override
    public void seek(long position, long timeUs) {
        ts.seek(M2tsExtractorInput.toVirtual(position), timeUs);
    }

    @Override
    public void release() {
        wrapped = null;
        ts.release();
    }

    /**
     * The TsExtractor doing the work. Media3 uses this for names in errors and
     * analytics, and to reach an Mp3Extractor to disable its seeking; neither
     * cares that the input is translated.
     */
    @Override
    public Extractor getUnderlyingImplementation() {
        return ts;
    }

    /** Passes everything on, with seek map positions turned physical. */
    private static final class PhysicalPositionsOutput implements ExtractorOutput {

        private final ExtractorOutput output;

        PhysicalPositionsOutput(ExtractorOutput output) {
            this.output = output;
        }

        @Override
        public TrackOutput track(int id, int type) {
            return output.track(id, type);
        }

        @Override
        public void endTracks() {
            output.endTracks();
        }

        @Override
        public void seekMap(SeekMap seekMap) {
            output.seekMap(new PhysicalSeekMap(seekMap));
        }
    }

    private static final class PhysicalSeekMap implements SeekMap {

        private final SeekMap map;

        PhysicalSeekMap(SeekMap map) {
            this.map = map;
        }

        @Override
        public boolean isSeekable() {
            return map.isSeekable();
        }

        @Override
        public long getDurationUs() {
            return map.getDurationUs();
        }

        @Override
        public boolean isEstimated() {
            return map.isEstimated();
        }

        @Override
        public SeekPoints getSeekPoints(long timeUs) {
            SeekPoints points = map.getSeekPoints(timeUs);
            SeekPoint first = physical(points.first);
            return points.first == points.second
                    ? new SeekPoints(first)
                    : new SeekPoints(first, physical(points.second));
        }

        private static SeekPoint physical(SeekPoint point) {
            return new SeekPoint(point.timeUs, M2tsExtractorInput.toPhysical(point.position));
        }
    }
}
