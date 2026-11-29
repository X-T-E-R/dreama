package com.limelight.local.extractor;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.extractor.Ac3Util;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.ts.ElementaryStreamReader;
import androidx.media3.extractor.ts.TsPayloadReader;

import java.util.Objects;

/**
 * Dolby TrueHD as Blu-ray carries it (stream type 0x83). That PID interleaves
 * two streams in separate PES packets: TrueHD (PES extension id 0x72) and its
 * AC-3 core (0x76). Media3's PesReader does not pass the extension id on, so
 * a PES whose payload opens with the AC-3 sync word 0x0B77 is taken to be the
 * core and dropped; only TrueHD is exposed, as the better of the two.
 *
 * <p>A TrueHD access unit cannot open with 0x0B77: its first 16 bits are a
 * check nibble and the unit's length in 16-bit words, so 0x0B77 would be a
 * 0xB77-word (5870-byte) unit. A unit lasts 1/1200 s at 48 kHz-family rates
 * (40, 80 or 160 samples), and even at Media3's ceiling of 24.5 Mbit/s for
 * TrueHD (Blu-ray allows 18) a unit is at most about 2550 bytes. A PES that
 * continues a unit begun in the one before (Blu-ray never does this) could
 * open with those bytes by chance; that costs sync until the next major sync.
 *
 * <p>Access units are found by their length field and checked as FFmpeg's
 * parser checks them: a major sync (0xF8726FBA at offset 4) by its checksum, any
 * other unit by its parity nibble. Nothing is output before the first major
 * sync, and after a seek or lost sync the stream is searched for the next one;
 * when that is not where a PES starts, its time is not known, and output waits
 * for the next PTS.
 * Units may span PES packets. Up to {@link Ac3Util#TRUEHD_RECHUNK_SAMPLE_COUNT}
 * units make a sample, as Media3 groups TrueHD from Matroska; a major sync
 * always starts a new one, and such samples are key frames. A unit takes the
 * PTS of its PES when it is the first unit to start there; others follow the
 * one before by one unit's duration (samples per unit / sample rate).
 */
@OptIn(markerClass = UnstableApi.class)
final class TrueHdReader implements ElementaryStreamReader {

    private static final int MAX_ACCESS_UNIT_SIZE = 0xFFF * 2;
    private static final int MAJOR_SYNC = 0xF8726FBA;
    private static final int MAJOR_SYNC_MIN_SIZE = 28;
    /** Bytes kept between searches: the 4-byte unit header and 3 of the sync word. */
    private static final int SEARCH_CARRY = 7;
    private static final int MAX_CHANNELS = 8;

    /** Channels per bit of a TrueHD channel assignment (FFmpeg's thd_chancount). */
    private static final int[] CHANNELS_PER_ASSIGNMENT_BIT = {2, 1, 1, 2, 2, 2, 2, 1, 1, 2, 2, 1, 1};

    @Nullable
    private final String language;
    private final @C.RoleFlags int roleFlags;

    private final byte[] unit = new byte[MAX_ACCESS_UNIT_SIZE];
    private final ParsableByteArray unitData = new ParsableByteArray();
    private final byte[] pesHead = new byte[2];

    private TrackOutput output;
    private String formatId;
    @Nullable
    private Format format;

    // The PES being read: its first two bytes decide whether it is the AC-3 core
    private boolean pesHeadPending;
    private int pesHeadBytes;
    private boolean droppingPes;
    private long pendingPesTimeUs;

    // The TrueHD byte stream: where the current and previous PES started in it, and their PTS
    private long streamPosition;
    private long pesStart;
    private long pesTimeUs;
    private boolean pesTimeUsed;
    private long previousPesStart;
    private long previousPesTimeUs;
    private boolean previousPesTimeUsed;

    // unit[0, unitBytes) is either the unit being read (synced) or the search window
    private boolean synced;
    private int unitBytes;
    private int unitLength;
    private int substreams;
    private int sampleRate;
    private int samplesPerUnit;

    // Unit timing: anchorTimeUs plus samplesSinceAnchor at anchorSampleRate, counted
    // from the last PTS (or rate change) so that rounding does not build up
    private long anchorTimeUs;
    private int anchorSampleRate;
    private long samplesSinceAnchor;

    // The sample being built
    private int sampleUnits;
    private long sampleTimeUs;
    private @C.BufferFlags int sampleFlags;
    private int sampleSize;

    TrueHdReader(@Nullable String language, @C.RoleFlags int roleFlags) {
        this.language = language;
        this.roleFlags = roleFlags;
        seek();
    }

    @Override
    public void seek() {
        pesHeadPending = false;
        droppingPes = false;
        streamPosition = 0;
        pesStart = 0;
        pesTimeUs = C.TIME_UNSET;
        pesTimeUsed = true;
        previousPesStart = 0;
        previousPesTimeUs = C.TIME_UNSET;
        previousPesTimeUsed = true;
        synced = false;
        unitBytes = 0;
        unitLength = C.LENGTH_UNSET;
        anchorTimeUs = C.TIME_UNSET;
        samplesSinceAnchor = 0;
        sampleUnits = 0;
    }

    @Override
    public void createTracks(ExtractorOutput extractorOutput, TsPayloadReader.TrackIdGenerator idGenerator) {
        idGenerator.generateNewId();
        formatId = idGenerator.getFormatId();
        output = extractorOutput.track(idGenerator.getTrackId(), C.TRACK_TYPE_AUDIO);
    }

    @Override
    public void packetStarted(long pesTimeUs, @TsPayloadReader.Flags int flags) {
        pendingPesTimeUs = pesTimeUs;
        pesHeadPending = true;
        pesHeadBytes = 0;
        droppingPes = false;
    }

    @Override
    public void consume(ParsableByteArray data) {
        if (droppingPes) {
            data.skipBytes(data.bytesLeft());
            return;
        }
        if (pesHeadPending) {
            int n = Math.min(2 - pesHeadBytes, data.bytesLeft());
            data.readBytes(pesHead, pesHeadBytes, n);
            pesHeadBytes += n;
            if (pesHeadBytes < 2) {
                return;
            }
            pesHeadPending = false;
            if ((pesHead[0] & 0xFF) == 0x0B && (pesHead[1] & 0xFF) == 0x77) {
                droppingPes = true;
                data.skipBytes(data.bytesLeft());
                return;
            }
            startTrueHdPes();
            feed(pesHead, 0, 2);
        }
        int n = data.bytesLeft();
        feed(data.getData(), data.getPosition(), n);
        data.skipBytes(n);
    }

    @Override
    public void packetFinished() {
        if (pesHeadPending && pesHeadBytes > 0) {
            // A one-byte PES: too short to be an AC-3 frame
            pesHeadPending = false;
            startTrueHdPes();
            feed(pesHead, 0, pesHeadBytes);
        }
    }

    @Override
    public void endOfInputReached() {
        outputSample();
    }

    private void startTrueHdPes() {
        previousPesStart = pesStart;
        previousPesTimeUs = pesTimeUs;
        previousPesTimeUsed = pesTimeUsed;
        pesStart = streamPosition;
        pesTimeUs = pendingPesTimeUs;
        pesTimeUsed = false;
    }

    // Access units

    private void feed(byte[] data, int offset, int length) {
        int end = offset + length;
        while (offset < end) {
            int n;
            if (!synced) {
                n = Math.min(end - offset, unit.length - unitBytes);
                System.arraycopy(data, offset, unit, unitBytes, n);
                unitBytes += n;
                streamPosition += n;
                offset += n;
                search(Math.max(0, unitBytes - n - SEARCH_CARRY));
                continue;
            }
            int want = unitLength == C.LENGTH_UNSET ? 2 : unitLength;
            n = Math.min(end - offset, want - unitBytes);
            System.arraycopy(data, offset, unit, unitBytes, n);
            unitBytes += n;
            streamPosition += n;
            offset += n;
            if (unitBytes < want) {
                continue;
            }
            if (unitLength == C.LENGTH_UNSET) {
                unitLength = ((unit[0] & 0x0F) << 8 | (unit[1] & 0xFF)) * 2;
                if (unitLength < 4) {
                    loseSync();
                }
            } else {
                unitComplete();
            }
        }
    }

    /**
     * Looks for a major sync in the search window from {@code from} on. Found,
     * the window is moved to start at its unit, which is then read as any other;
     * not found, only the last few bytes are kept.
     */
    private void search(int from) {
        for (int i = Math.max(from, 0); i + 8 <= unitBytes; i++) {
            if (readInt(unit, i + 4) != MAJOR_SYNC) {
                continue;
            }
            int length = ((unit[i] & 0x0F) << 8 | (unit[i + 1] & 0xFF)) * 2;
            if (length < 4 + MAJOR_SYNC_MIN_SIZE) {
                continue;
            }
            dropFront(i);
            synced = true;
            unitLength = length;
            forgetTimesPassedOver(streamPosition - unitBytes);
            if (unitBytes >= unitLength) {
                // Whole unit already here; anything after it is the next unit's start
                int extra = unitBytes - unitLength;
                byte[] rest = new byte[extra];
                System.arraycopy(unit, unitLength, rest, 0, extra);
                unitBytes = unitLength;
                streamPosition -= extra;
                unitComplete();
                feed(rest, 0, extra);
            }
            return;
        }
        if (unitBytes > SEARCH_CARRY) {
            dropFront(unitBytes - SEARCH_CARRY);
        }
    }

    /**
     * A PES's PTS is that of the first unit to start in it. A major sync found
     * after its PES's start may not be that unit (one the search passed over
     * may have been), so that PTS is not used: the units wait for the next
     * PTS, and the player for the next major sync.
     */
    private void forgetTimesPassedOver(long syncStart) {
        if (syncStart > pesStart) {
            pesTimeUsed = true;
        } else if (syncStart < pesStart && syncStart > previousPesStart) {
            previousPesTimeUsed = true;
        }
    }

    private void dropFront(int count) {
        System.arraycopy(unit, count, unit, 0, unitBytes - count);
        unitBytes -= count;
    }

    /** Back to searching, from the byte after the start of the unit that failed. */
    private void loseSync() {
        synced = false;
        unitLength = C.LENGTH_UNSET;
        anchorTimeUs = C.TIME_UNSET;
        outputSample();
        if (unitBytes > 0) {
            dropFront(1);
        }
        search(0);
    }

    private void unitComplete() {
        long unitStart = streamPosition - unitLength;
        boolean majorSync = unitLength >= 4 + MAJOR_SYNC_MIN_SIZE && readInt(unit, 4) == MAJOR_SYNC;
        if (majorSync ? !readMajorSync() : !parityHolds()) {
            loseSync();
            return;
        }
        long timeUs = unitTimeUs(unitStart);
        if (timeUs != C.TIME_UNSET) {
            writeUnit(timeUs, majorSync);
        }
        unitBytes = 0;
        unitLength = C.LENGTH_UNSET;
    }

    private long unitTimeUs(long unitStart) {
        long pts = C.TIME_UNSET;
        if (unitStart >= pesStart) {
            if (!pesTimeUsed) {
                pesTimeUsed = true;
                pts = pesTimeUs;
            }
        } else if (unitStart >= previousPesStart && !previousPesTimeUsed) {
            previousPesTimeUsed = true;
            pts = previousPesTimeUs;
        }
        long timeUs;
        if (pts != C.TIME_UNSET) {
            timeUs = pts;
        } else if (anchorTimeUs != C.TIME_UNSET) {
            timeUs = anchorTimeUs + Util.scaleLargeTimestamp(
                    samplesSinceAnchor, C.MICROS_PER_SECOND, anchorSampleRate);
        } else {
            // First unit after a seek or lost sync, begun in an earlier PES than the one
            // just started: the next unit, the first to start there, takes that PES's time
            timeUs = unitStart >= pesStart || pesTimeUs == C.TIME_UNSET
                    ? C.TIME_UNSET
                    : pesTimeUs - Util.scaleLargeTimestamp(samplesPerUnit, C.MICROS_PER_SECOND, sampleRate);
        }
        if (timeUs == C.TIME_UNSET) {
            return C.TIME_UNSET;
        }
        if (pts != C.TIME_UNSET || anchorTimeUs == C.TIME_UNSET || sampleRate != anchorSampleRate) {
            // Re-anchored at each PTS, and where a major sync changes the rate
            anchorTimeUs = timeUs;
            anchorSampleRate = sampleRate;
            samplesSinceAnchor = 0;
        }
        samplesSinceAnchor += samplesPerUnit;
        return timeUs;
    }

    private void writeUnit(long timeUs, boolean majorSync) {
        if (sampleUnits > 0) {
            long expectedUs = sampleTimeUs + Util.scaleLargeTimestamp(
                    (long) sampleUnits * samplesPerUnit, C.MICROS_PER_SECOND, sampleRate);
            long unitUs = Util.scaleLargeTimestamp(samplesPerUnit, C.MICROS_PER_SECOND, sampleRate);
            if (majorSync || Math.abs(timeUs - expectedUs) > unitUs) {
                // A key frame, or a gap the sample's single timestamp could not express
                outputSample();
            }
        }
        if (sampleUnits == 0) {
            sampleTimeUs = timeUs;
            sampleFlags = majorSync ? C.BUFFER_FLAG_KEY_FRAME : 0;
            sampleSize = 0;
        }
        unitData.reset(unit, unitLength);
        output.sampleData(unitData, unitLength);
        sampleSize += unitLength;
        if (++sampleUnits == Ac3Util.TRUEHD_RECHUNK_SAMPLE_COUNT) {
            outputSample();
        }
    }

    private void outputSample() {
        if (sampleUnits > 0) {
            output.sampleMetadata(sampleTimeUs, sampleFlags, sampleSize, 0, null);
            sampleUnits = 0;
        }
    }

    /**
     * The parity nibble FFmpeg's parser checks on units without a major sync:
     * over the 4-byte unit header and each substream's 2- or 4-byte directory entry.
     */
    private boolean parityHolds() {
        if (substreams == 0) {
            return false;
        }
        int parity = 0;
        int p = 0;
        for (int i = -1; i < substreams; i++) {
            if (p + 2 > unitLength) {
                return false;
            }
            parity ^= unit[p++] ^ unit[p++];
            if (i < 0 || (unit[p - 2] & 0x80) != 0) {
                if (p + 2 > unitLength) {
                    return false;
                }
                parity ^= unit[p++] ^ unit[p++];
            }
        }
        return (((parity >> 4) ^ parity) & 0xF) == 0xF;
    }

    /**
     * Reads the major sync at unit offset 4 (FFmpeg's ff_mlp_read_major_sync,
     * TrueHD branch) and outputs the format if it changed. False if the sync is
     * not a TrueHD one or its checksum fails.
     */
    private boolean readMajorSync() {
        int s = 4;
        if ((unit[s + 3] & 0xFF) != 0xBA) {
            return false; // 0xBB: MLP, which Blu-ray does not use
        }
        int headerSize = MAJOR_SYNC_MIN_SIZE;
        if ((unit[s + 25] & 1) != 0) {
            headerSize += 2 + ((unit[s + 26] & 0xFF) >> 4) * 2;
        }
        if (s + headerSize > unitLength || !checksumHolds(s, headerSize)) {
            return false;
        }
        int rateBits = (unit[s + 4] & 0xFF) >> 4;
        int rate = rateBits == 0xF ? 0 : ((rateBits & 8) != 0 ? 44_100 : 48_000) << (rateBits & 7);
        int assignment6 = ((unit[s + 5] & 0x0F) << 1) | ((unit[s + 6] & 0xFF) >> 7);
        int assignment8 = ((unit[s + 6] & 0x1F) << 8) | (unit[s + 7] & 0xFF);
        int count = (unit[s + 16] & 0xFF) >> 4;
        int channels = channelCount(count, channelsOf(assignment6), channelsOf(assignment8));
        int perUnit = Ac3Util.parseTrueHdSyncframeAudioSampleCount(unit);
        if (rate == 0 || count == 0 || channels == 0 || perUnit == 0) {
            return false;
        }
        substreams = count;
        sampleRate = rate;
        samplesPerUnit = perUnit;
        Format f = new Format.Builder()
                .setId(formatId)
                .setContainerMimeType(MimeTypes.VIDEO_MP2T)
                .setSampleMimeType(MimeTypes.AUDIO_TRUEHD)
                .setChannelCount(channels)
                .setSampleRate(rate)
                .setLanguage(language)
                .setRoleFlags(roleFlags)
                .build();
        if (!Objects.equals(f, format)) {
            format = f;
            output.format(f);
        }
        return true;
    }

    /**
     * The presentation FFmpeg's TrueHD decoder outputs by default: with one
     * substream, that substream's (the 6-channel field); with more, the
     * 8-channel presentation (its third substream at most, so an Atmos
     * stream's 7.1 bed), falling back to the 6-channel field when the
     * 8-channel one is empty. Never more than 8, which is all the sink takes.
     */
    static int channelCount(int substreams, int channels6, int channels8) {
        int channels = substreams > 1 && channels8 > 0 ? channels8 : channels6;
        return Math.min(channels, MAX_CHANNELS);
    }

    static int channelsOf(int assignment) {
        int channels = 0;
        for (int i = 0; i < CHANNELS_PER_ASSIGNMENT_BIT.length; i++) {
            if ((assignment >> i & 1) != 0) {
                channels += CHANNELS_PER_ASSIGNMENT_BIT[i];
            }
        }
        return channels;
    }

    /**
     * FFmpeg's ff_mlp_checksum16 test: a CRC-16 (polynomial 0x002D, MSB first,
     * zero start) over all but the last 4 header bytes, XORed with the next two,
     * equals the last two.
     */
    private boolean checksumHolds(int offset, int headerSize) {
        int crc = 0;
        int end = offset + headerSize - 4;
        for (int i = offset; i < end; i++) {
            crc ^= (unit[i] & 0xFF) << 8;
            for (int b = 0; b < 8; b++) {
                crc = (crc & 0x8000) != 0 ? (crc << 1) ^ 0x002D : crc << 1;
            }
            crc &= 0xFFFF;
        }
        int xor = (unit[end] & 0xFF) << 8 | (unit[end + 1] & 0xFF);
        int expected = (unit[end + 2] & 0xFF) << 8 | (unit[end + 3] & 0xFF);
        return (crc ^ xor) == expected;
    }

    private static int readInt(byte[] b, int i) {
        return (b[i] & 0xFF) << 24 | (b[i + 1] & 0xFF) << 16 | (b[i + 2] & 0xFF) << 8 | (b[i + 3] & 0xFF);
    }
}
