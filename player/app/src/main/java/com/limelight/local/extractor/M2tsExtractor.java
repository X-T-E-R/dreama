package com.limelight.local.extractor;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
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

import java.io.IOException;

/**
 * Blu-ray and AVCHD transport streams (.m2ts, .mts): 192-byte packets, each a
 * 4-byte TP_extra_header and a 188-byte MPEG-TS packet. A {@link TsExtractor}
 * with the Blu-ray stream types ({@link HdmvPayloadReaderFactory}, HDMV
 * meanings forced) reads them through {@link M2tsExtractorInput}; byte
 * positions it asks to seek to, and those in its seek map, are mapped back to
 * the file's. A file that starts part-way into a packet is read from its first
 * whole one, found as {@link #firstSync} finds it.
 */
@OptIn(markerClass = UnstableApi.class)
public final class M2tsExtractor implements Extractor {

    /**
     * Packets that must line up for {@link #sniff}, as TsExtractor wants five
     * 188-byte ones. Shorter files are not taken: two sync bytes 192 bytes apart
     * are too weak a sign, and such a file holds no picture anyway.
     */
    private static final int SNIFF_PACKET_COUNT = 5;

    /** Bytes {@link #firstSync} needs to see the cadence wherever in the first packet it starts. */
    public static final int SNIFF_BYTES =
            M2tsExtractorInput.PACKET_SIZE + M2tsExtractorInput.HEADER_SIZE
                    + (SNIFF_PACKET_COUNT - 1) * M2tsExtractorInput.PACKET_SIZE;

    private final TsExtractor ts;
    private final PositionHolder virtualSeek = new PositionHolder();
    @Nullable
    private M2tsExtractorInput wrapped;
    // Where the file's first whole packet starts; C.INDEX_UNSET until sniffed or first read
    private int first = C.INDEX_UNSET;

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
     * The one rule for telling a 192-byte stream, here and in ContainerSniffer:
     * {@link #SNIFF_PACKET_COUNT} sync bytes a packet apart, the first of them
     * after a whole header in the first packet (offset 4 to 195), as
     * TsExtractor searches its first packet. A Blu-ray or camcorder file has it
     * at 4; a copy cut off at its start has it wherever the cut left it.
     *
     * @return The first sync byte's offset in {@code head[0, length)}, or
     *     {@link C#INDEX_UNSET} when there is no such cadence.
     */
    public static int firstSync(byte[] head, int length) {
        int packet = M2tsExtractorInput.PACKET_SIZE;
        int from = M2tsExtractorInput.HEADER_SIZE;
        for (int start = from; start < from + packet; start++) {
            if (start + (SNIFF_PACKET_COUNT - 1) * packet >= length) {
                return C.INDEX_UNSET;
            }
            boolean all = true;
            for (int i = 0; i < SNIFF_PACKET_COUNT && all; i++) {
                all = head[start + i * packet] == TsExtractor.TS_SYNC_BYTE;
            }
            if (all) {
                return start;
            }
        }
        return C.INDEX_UNSET;
    }

    @Override
    public boolean sniff(ExtractorInput input) throws IOException {
        first = findFirstPacket(input);
        return first != C.INDEX_UNSET;
    }

    /**
     * Where the first whole packet starts (its header), peeking from {@code
     * input}'s position (the file's start, in practice); C.INDEX_UNSET when the
     * bytes there are not a 192-byte stream. Packets are 192 bytes from there
     * on, so this is also where they stand in the file: 0 to 191.
     */
    private static int findFirstPacket(ExtractorInput input) throws IOException {
        byte[] head = new byte[SNIFF_BYTES];
        int n = 0;
        while (n < head.length) {
            int got = input.peek(head, n, head.length - n);
            if (got == C.RESULT_END_OF_INPUT) {
                break; // A short file: what there is decides
            }
            n += got;
        }
        int sync = firstSync(head, n);
        return sync == C.INDEX_UNSET ? C.INDEX_UNSET : (int) ((input.getPeekPosition() - n + sync
                - M2tsExtractorInput.HEADER_SIZE) % M2tsExtractorInput.PACKET_SIZE);
    }

    @Override
    public void init(ExtractorOutput output) {
        ts.init(new PhysicalPositionsOutput(output));
    }

    @Override
    public @ReadResult int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
        if (first == C.INDEX_UNSET) {
            // Not sniffed (the only extractor for the file): looked for at the first read
            input.resetPeekPosition();
            int found = findFirstPacket(input);
            input.resetPeekPosition();
            first = found == C.INDEX_UNSET ? 0 : found;
        }
        M2tsExtractorInput w = wrapped;
        if (w == null || w.physicalInput() != input) {
            // A new input after every seek and load retry; nothing is carried over
            w = new M2tsExtractorInput(input, first);
            wrapped = w;
        }
        int result = ts.read(w, virtualSeek);
        if (result == RESULT_SEEK) {
            seekPosition.position = M2tsExtractorInput.toPhysical(virtualSeek.position, first);
        }
        return result;
    }

    @Override
    public void seek(long position, long timeUs) {
        // Before the first read (the player seeks to 0 first), any start maps to 0
        ts.seek(M2tsExtractorInput.toVirtual(position, Math.max(first, 0)), timeUs);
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
    private final class PhysicalPositionsOutput implements ExtractorOutput {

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
            // Sent while reading, so the first packet is known
            output.seekMap(new PhysicalSeekMap(seekMap, first));
        }
    }

    private static final class PhysicalSeekMap implements SeekMap {

        private final SeekMap map;
        private final int first;

        PhysicalSeekMap(SeekMap map, int first) {
            this.map = map;
            this.first = first;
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

        private SeekPoint physical(SeekPoint point) {
            return new SeekPoint(point.timeUs, M2tsExtractorInput.toPhysical(point.position, first));
        }
    }
}
