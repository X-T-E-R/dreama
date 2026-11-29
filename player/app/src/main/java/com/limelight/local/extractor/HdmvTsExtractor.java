package com.limelight.local.extractor;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SniffFailure;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.ts.TsExtractor;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/**
 * Plain MPEG-TS (.ts): a {@link TsExtractor} with the Blu-ray stream types
 * ({@link HdmvPayloadReaderFactory}), which takes the stream as Blu-ray when
 * its program carries the "HDMV" registration descriptor, not only when a
 * stream does.
 *
 * <p>Blu-ray tools and FFmpeg's m2ts mode register the program; some also
 * register each stream, some do not. TsExtractor reads the program's
 * descriptors past without showing them to the payload readers, so before
 * the first read the start of the stream is peeked for the program table (at
 * most {@link #SCAN_BYTES}) and what it says goes to the payload reader
 * factory. A Blu-ray stream saved or renamed as .ts then keeps DTS-HD Master
 * Audio and LPCM (types that mean SCTE-35 and DigiCipher II video elsewhere).
 */
@OptIn(markerClass = UnstableApi.class)
public final class HdmvTsExtractor implements Extractor {

    /** How far in the program table is looked for: as far as TsExtractor looks for timestamps. */
    static final int SCAN_BYTES = TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES;

    private static final int PACKET = TsExtractor.TS_PACKET_SIZE;
    private static final int TABLE_PAT = 0x00;
    private static final int TABLE_PMT = 0x02;

    private final HdmvPayloadReaderFactory payloadReaders = new HdmvPayloadReaderFactory(/* forceHdmv= */ false);
    private final TsExtractor ts;
    private boolean scanned;

    /**
     * @param subtitleParserFactory The parser factory DefaultExtractorsFactory hands its TsExtractor.
     * @param textTrackTranscoding  Whether subtitles are parsed during extraction (Media3's default).
     */
    public HdmvTsExtractor(SubtitleParser.Factory subtitleParserFactory, boolean textTrackTranscoding) {
        ts = new TsExtractor(
                TsExtractor.MODE_SINGLE_PMT,
                textTrackTranscoding ? 0 : TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                subtitleParserFactory,
                new TimestampAdjuster(0),
                payloadReaders,
                TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES);
    }

    @Override
    public boolean sniff(ExtractorInput input) throws IOException {
        return ts.sniff(input);
    }

    @Override
    public List<SniffFailure> getSniffFailureDetails() {
        return ts.getSniffFailureDetails();
    }

    @Override
    public void init(ExtractorOutput output) {
        ts.init(output);
    }

    @Override
    public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
        if (!scanned) {
            // The streams are created as TsExtractor reads the program table, after this; it reads
            // from the input's position, whatever was peeked
            payloadReaders.setProgramHdmv(programIsHdmv(input));
            scanned = true;
        }
        return ts.read(input, seekPosition);
    }

    @Override
    public void seek(long position, long timeUs) {
        ts.seek(position, timeUs);
    }

    @Override
    public void release() {
        ts.release();
    }

    /** The TsExtractor doing the work, as M2tsExtractor gives it. */
    @Override
    public Extractor getUnderlyingImplementation() {
        return ts;
    }

    /**
     * Whether the first program table within {@link #SCAN_BYTES} of the
     * input's position, of a program the association table names, carries an
     * "HDMV" registration descriptor. Peeks only, from the input's position.
     */
    static boolean programIsHdmv(ExtractorInput input) throws IOException {
        byte[] head = new byte[2 * PACKET];
        int length = peek(input, head);
        int first = firstSync(head, length);
        if (first < 0) {
            return false;
        }
        input.resetPeekPosition();
        if (!input.advancePeekPosition(first, /* allowEndOfInput= */ true)) {
            return false;
        }
        byte[] packet = new byte[PACKET];
        int[] programTables = new int[0];
        for (int read = first; read + PACKET <= SCAN_BYTES && peek(input, packet) == PACKET; read += PACKET) {
            if (packet[0] != TsExtractor.TS_SYNC_BYTE) {
                return false;
            }
            int section = sectionStart(packet);
            if (section < 0) {
                continue;
            }
            int pid = ((packet[1] & 0x1F) << 8) | (packet[2] & 0xFF);
            int table = packet[section] & 0xFF;
            // Up to the CRC, or what of the section this packet holds
            int end = Math.min(PACKET,
                    section + 3 + (((packet[section + 1] & 0x0F) << 8) | (packet[section + 2] & 0xFF)) - 4);
            if (pid == 0 && table == TABLE_PAT && programTables.length == 0) {
                programTables = programTables(packet, section, end);
            } else if (table == TABLE_PMT && contains(programTables, pid)) {
                int info = section + 12;
                if (info > end) {
                    return false;
                }
                int infoLength = ((packet[section + 10] & 0x0F) << 8) | (packet[section + 11] & 0xFF);
                return HdmvPayloadReaderFactory.hasHdmvRegistration(
                        Arrays.copyOfRange(packet, info, Math.min(end, info + infoLength)));
            }
        }
        return false;
    }

    /** The first offset in the first packet with sync bytes a packet apart (or one, in a stream that short). */
    private static int firstSync(byte[] head, int length) {
        for (int i = 0; i < PACKET && i < length; i++) {
            if (head[i] == TsExtractor.TS_SYNC_BYTE
                    && (i + PACKET >= length || head[i + PACKET] == TsExtractor.TS_SYNC_BYTE)) {
                return i;
            }
        }
        return -1;
    }

    /** Where a section starts in a packet that starts one (past the pointer field), else -1. */
    private static int sectionStart(byte[] packet) {
        boolean unitStart = (packet[1] & 0x40) != 0;
        int adaptation = (packet[3] >> 4) & 0x03;
        if (!unitStart || (adaptation & 0x01) == 0) {
            return -1;
        }
        int p = 4;
        if ((adaptation & 0x02) != 0) {
            p += 1 + (packet[4] & 0xFF);
        }
        if (p >= PACKET) {
            return -1;
        }
        p += 1 + (packet[p] & 0xFF);
        // table_id and section_length, and the 12 bytes up to a PMT's descriptors
        return p + 12 <= PACKET ? p : -1;
    }

    /** The PIDs of the program tables an association table lists (program 0 is the network's). */
    private static int[] programTables(byte[] packet, int section, int end) {
        int[] pids = new int[0];
        for (int k = section + 8; k + 4 <= end; k += 4) {
            int program = ((packet[k] & 0xFF) << 8) | (packet[k + 1] & 0xFF);
            if (program != 0) {
                pids = Arrays.copyOf(pids, pids.length + 1);
                pids[pids.length - 1] = ((packet[k + 2] & 0x1F) << 8) | (packet[k + 3] & 0xFF);
            }
        }
        return pids;
    }

    private static boolean contains(int[] values, int value) {
        for (int v : values) {
            if (v == value) {
                return true;
            }
        }
        return false;
    }

    /** Peeks as much of target as the input has; the bytes peeked. */
    private static int peek(ExtractorInput input, byte[] target) throws IOException {
        int n = 0;
        while (n < target.length) {
            int r = input.peek(target, n, target.length - n);
            if (r == C.RESULT_END_OF_INPUT) {
                break;
            }
            n += r;
        }
        return n;
    }
}
