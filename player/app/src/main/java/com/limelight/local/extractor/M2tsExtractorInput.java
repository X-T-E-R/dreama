package com.limelight.local.extractor;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.ExtractorInput;

import java.io.EOFException;
import java.io.IOException;

/**
 * A Blu-ray / AVCHD transport stream (192-byte packets: a 4-byte TP_extra_header,
 * then a 188-byte MPEG-TS packet) seen as the plain 188-byte stream it carries,
 * so an unmodified {@code TsExtractor} can read it.
 *
 * <p>Positions map between the physical stream (p) and the virtual one (v) as
 * <pre>
 *   v(p) = (p / 192) * 188 + max(0, p % 192 - 4)
 *   p(v) = k * 192            when r == 0
 *          k * 192 + 4 + r    otherwise,   with k = v / 188, r = v % 188
 * </pre>
 * Every header byte maps to the virtual offset of the packet it precedes, and
 * {@code p(v)} of a packet boundary is the start of that packet's header, so a
 * seek there reads the header again rather than starting inside it. {@code
 * v(p(v)) == v} for every v; TsExtractor's duration reader depends on it, as
 * it seeks and then checks that the input stands exactly where it asked.
 *
 * <p>A file cut off at its start (a capture or a copy that began mid-stream)
 * has its first whole packet at {@code first}, not 0. The bytes before it are
 * a packet with no header to read, and are treated as one long header: they
 * map to virtual 0 and are never read as content, and the formulas above apply
 * to {@code p - first}. Virtual 0 is then at {@code first}, so a seek to the
 * start lands on the first whole packet.
 *
 * <p>No position is kept here: each call derives the virtual read and peek
 * positions from the wrapped input's physical ones, because the player hands
 * the extractor a new input after every seek and after every load retry. Reads
 * pull physical bytes straight into the caller's array and drop the headers in
 * place (one upstream read for many packets); skips and peek advances are
 * sized in physical bytes. Leading header bytes are skipped without asking for
 * a full read, so a file cut off inside a header simply ends there.
 */
@OptIn(markerClass = UnstableApi.class)
final class M2tsExtractorInput implements ExtractorInput {

    static final int PACKET_SIZE = 192;
    static final int HEADER_SIZE = 4;
    static final int TS_PACKET_SIZE = 188;

    private final ExtractorInput input;
    private final int first;
    // Large enough for the bytes before the first whole packet
    private final byte[] headerScratch = new byte[PACKET_SIZE];

    M2tsExtractorInput(ExtractorInput input) {
        this(input, 0);
    }

    /** @param first Where the first whole packet (its header) starts, 0 to 191. */
    M2tsExtractorInput(ExtractorInput input, int first) {
        this.input = input;
        this.first = first;
    }

    /** The wrapped, physical input. */
    ExtractorInput physicalInput() {
        return input;
    }

    /** Physical to virtual position; a header byte maps to its packet's start. */
    static long toVirtual(long physical) {
        long k = physical / PACKET_SIZE;
        long r = physical % PACKET_SIZE;
        return k * TS_PACKET_SIZE + Math.max(0, r - HEADER_SIZE);
    }

    /** Virtual to physical position; a packet boundary maps to its header's start. */
    static long toPhysical(long virtual) {
        long k = virtual / TS_PACKET_SIZE;
        long r = virtual % TS_PACKET_SIZE;
        return r == 0 ? k * PACKET_SIZE : k * PACKET_SIZE + HEADER_SIZE + r;
    }

    /** As {@link #toVirtual(long)}, for a stream whose first whole packet is at {@code first}. */
    static long toVirtual(long physical, int first) {
        return physical < first ? 0 : toVirtual(physical - first);
    }

    /** As {@link #toPhysical(long)}, for a stream whose first whole packet is at {@code first}. */
    static long toPhysical(long virtual, int first) {
        return toPhysical(virtual) + first;
    }

    /**
     * Physical bytes from {@code physical} up to and including the content byte
     * {@code length} virtual bytes on ({@code length} > 0), capped to an int.
     */
    private int physicalSpan(long physical, int length) {
        // Not toPhysical(): that puts a packet's first byte at its header
        long last = toVirtual(physical, first) + length - 1;
        long lastContent = first + last / TS_PACKET_SIZE * PACKET_SIZE + HEADER_SIZE + last % TS_PACKET_SIZE;
        return (int) Math.min(Integer.MAX_VALUE, lastContent + 1 - physical);
    }

    /** Bytes from {@code physical} to the next content byte: 0 on one, else header bytes. */
    private int headerLeft(long physical) {
        if (physical < first) {
            return (int) (first - physical) + HEADER_SIZE;
        }
        int r = (int) ((physical - first) % PACKET_SIZE);
        return r < HEADER_SIZE ? HEADER_SIZE - r : 0;
    }

    /**
     * Drops the header bytes from {@code buffer[offset, offset + length)}, which
     * holds the physical stream from {@code physical} on. Returns the content
     * byte count, now at the front of that range.
     */
    private int stripHeaders(long physical, byte[] buffer, int offset, int length) {
        int read = offset;
        int write = offset;
        int end = offset + length;
        long p = physical;
        while (read < end) {
            int header = headerLeft(p);
            int n;
            if (header > 0) {
                n = Math.min(header, end - read);
            } else {
                n = Math.min(PACKET_SIZE - (int) ((p - first) % PACKET_SIZE), end - read);
                if (write != read) {
                    System.arraycopy(buffer, read, buffer, write, n);
                }
                write += n;
            }
            read += n;
            p += n;
        }
        return write - offset;
    }

    // Reading

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        input.resetPeekPosition();
        while (true) {
            long start = input.getPosition();
            int n = input.read(buffer, offset, length);
            if (n == C.RESULT_END_OF_INPUT) {
                return C.RESULT_END_OF_INPUT;
            }
            int content = stripHeaders(start, buffer, offset, n);
            if (content > 0) {
                return content;
            }
            // Only header bytes so far: the content is next
        }
    }

    @Override
    public boolean readFully(byte[] target, int offset, int length, boolean allowEndOfInput)
            throws IOException {
        input.resetPeekPosition();
        int done = 0;
        while (done < length) {
            long start = input.getPosition();
            // Never more physical bytes than content still wanted, so nothing is over-read
            int n = input.read(target, offset + done, length - done);
            if (n == C.RESULT_END_OF_INPUT) {
                if (done == 0 && allowEndOfInput) {
                    return false;
                }
                throw new EOFException();
            }
            done += stripHeaders(start, target, offset + done, n);
        }
        return true;
    }

    @Override
    public void readFully(byte[] target, int offset, int length) throws IOException {
        readFully(target, offset, length, false);
    }

    @Override
    public int skip(int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        input.resetPeekPosition();
        while (true) {
            long start = input.getPosition();
            int n = input.skip(physicalSpan(start, length));
            if (n == C.RESULT_END_OF_INPUT) {
                return C.RESULT_END_OF_INPUT;
            }
            int content = (int) (toVirtual(start + n, first) - toVirtual(start, first));
            if (content > 0) {
                return content;
            }
        }
    }

    @Override
    public boolean skipFully(int length, boolean allowEndOfInput) throws IOException {
        input.resetPeekPosition();
        int done = 0;
        while (done < length) {
            long start = input.getPosition();
            // skip(), not skipFully(): running out inside a trailing header is the end, not an error
            int n = input.skip(physicalSpan(start, length - done));
            if (n == C.RESULT_END_OF_INPUT) {
                if (done == 0 && allowEndOfInput) {
                    return false;
                }
                throw new EOFException();
            }
            done += (int) (toVirtual(start + n, first) - toVirtual(start, first));
        }
        return true;
    }

    @Override
    public void skipFully(int length) throws IOException {
        skipFully(length, false);
    }

    // Peeking. A peek that fails leaves the peek position where it was, as
    // DefaultExtractorInput does; the bytes are already buffered, so moving
    // it back costs no I/O.

    @Override
    public int peek(byte[] target, int offset, int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        long before = input.getPeekPosition();
        while (true) {
            long start = input.getPeekPosition();
            int n = input.peek(target, offset, length);
            if (n == C.RESULT_END_OF_INPUT) {
                restorePeek(before);
                return C.RESULT_END_OF_INPUT;
            }
            int content = stripHeaders(start, target, offset, n);
            if (content > 0) {
                return content;
            }
        }
    }

    @Override
    public boolean peekFully(byte[] target, int offset, int length, boolean allowEndOfInput)
            throws IOException {
        long before = input.getPeekPosition();
        int done = 0;
        try {
            while (done < length) {
                long start = input.getPeekPosition();
                int n = input.peek(target, offset + done, length - done);
                if (n == C.RESULT_END_OF_INPUT) {
                    restorePeek(before);
                    if (done == 0 && allowEndOfInput) {
                        return false;
                    }
                    throw new EOFException();
                }
                done += stripHeaders(start, target, offset + done, n);
            }
        } catch (EOFException e) {
            restorePeek(before);
            throw e;
        }
        return true;
    }

    @Override
    public void peekFully(byte[] target, int offset, int length) throws IOException {
        peekFully(target, offset, length, false);
    }

    @Override
    public boolean advancePeekPosition(int length, boolean allowEndOfInput) throws IOException {
        if (length == 0) {
            return true;
        }
        long before = input.getPeekPosition();
        try {
            if (!skipPeekHeader()
                    || !input.advancePeekPosition(physicalSpan(input.getPeekPosition(), length), true)) {
                // Nothing of the content advanced over: the end of input, before any byte
                restorePeek(before);
                if (allowEndOfInput) {
                    return false;
                }
                throw new EOFException();
            }
        } catch (EOFException e) {
            restorePeek(before);
            throw e;
        }
        return true;
    }

    @Override
    public void advancePeekPosition(int length) throws IOException {
        advancePeekPosition(length, false);
    }

    /** Peeks over the rest of a header the peek position is in; false at the end of input. */
    private boolean skipPeekHeader() throws IOException {
        while (true) {
            int header = headerLeft(input.getPeekPosition());
            if (header == 0) {
                return true;
            }
            if (input.peek(headerScratch, 0, Math.min(header, headerScratch.length)) == C.RESULT_END_OF_INPUT) {
                return false;
            }
        }
    }

    private void restorePeek(long peekPosition) throws IOException {
        input.resetPeekPosition();
        int back = (int) (peekPosition - input.getPosition());
        if (back > 0) {
            input.advancePeekPosition(back);
        }
    }

    @Override
    public void resetPeekPosition() {
        input.resetPeekPosition();
    }

    // Positions

    @Override
    public long getPeekPosition() {
        return toVirtual(input.getPeekPosition(), first);
    }

    @Override
    public long getPosition() {
        return toVirtual(input.getPosition(), first);
    }

    @Override
    public long getLength() {
        long length = input.getLength();
        return length == C.LENGTH_UNSET ? C.LENGTH_UNSET : toVirtual(length, first);
    }

    @Override
    public <E extends Throwable> void setRetryPosition(long position, E e) throws E {
        input.setRetryPosition(toPhysical(position, first), e);
    }
}
