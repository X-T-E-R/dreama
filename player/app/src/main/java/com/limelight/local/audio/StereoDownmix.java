package com.limelight.local.audio;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Folds 3 to 8 channels of 16-bit PCM down to stereo for the headset, the
 * same way whichever decoder produced them (platform MediaCodec or FFmpeg).
 *
 * <p>Input channels are in the order of Android's default channel mask for
 * the count, which MediaCodec outputs and libffmpegJNI places FFmpeg's
 * channels into ({@link ChannelPlacement}):
 *
 * <pre>
 *   3  FL FR FC
 *   4  FL FR BL BR
 *   5  FL FR FC BL BR
 *   6  FL FR FC LFE BL BR            (5.1)
 *   7  FL FR FC LFE BL BR BC         (6.1)
 *   8  FL FR FC LFE BL BR SL SR      (7.1)
 * </pre>
 *
 * <p>The mix is the ITU-R BS.775 / ATSC A/52 Lo/Ro one: each front channel
 * to its side, the centre to both at -3 dB (so dialogue keeps its power
 * between the two), the surrounds to their side at -3 dB, LFE left out as
 * A/52 does (headset speakers do not reach it, and it would only take
 * headroom from the dialogue). With two surround pairs (7.1) each pair gets
 * -6 dB, so a sound panned across both is as loud as on a single 5.1 pair;
 * a back centre goes to both sides at -6 dB.
 *
 * <p>The whole mix is then taken down by {@link #OUTPUT_GAIN} (-3 dB) and run
 * through a peak limiter: the gain drops at once to whatever keeps the
 * loudest of the two samples under {@link #LIMIT}, then recovers over
 * {@link #RELEASE_MS}. Nothing clips, and there is no lookahead, so the mix
 * adds no latency to the audio clock video is aligned to.
 */
public final class StereoDownmix {

    static final float MINUS_3DB = 0.70710677f;
    static final float MINUS_6DB = 0.5f;

    /** Centre into each side. */
    static final float CENTRE = MINUS_3DB;
    /** A single surround pair (4 to 6 channels) into its side. */
    static final float SURROUND = MINUS_3DB;
    /** Each of two surround pairs (7.1), and a back centre into each side. */
    static final float SURROUND_SPLIT = MINUS_6DB;
    /** LFE into each side: left out, as ATSC A/52's Lo/Ro downmix does. */
    static final float LFE = 0f;
    /** Applied to the whole mix before the limiter. */
    static final float OUTPUT_GAIN = MINUS_3DB;
    /** Peak the limiter holds the output under, of full scale. */
    static final float LIMIT = 0.98f;
    /** Time constant the limiter's gain recovers with. */
    static final float RELEASE_MS = 150f;

    private static final int FL = 0, FR = 1, FC = 2, LFE_CH = 3, BL = 4, BR = 5;

    /** Whether channelCount is one this mixes (3 to 8); 1 and 2 pass through. */
    public static boolean mixes(int channelCount) {
        return channelCount >= 3 && channelCount <= 8;
    }

    /**
     * The coefficients for channelCount before {@link #OUTPUT_GAIN}: row 0
     * makes the left output, row 1 the right, one column per input channel.
     * Null for counts this does not mix.
     */
    static float[][] matrix(int channelCount) {
        if (!mixes(channelCount)) {
            return null;
        }
        float[] l = new float[channelCount];
        float[] r = new float[channelCount];
        l[FL] = 1f;
        r[FR] = 1f;
        switch (channelCount) {
            case 3: // FL FR FC
                l[FC] = CENTRE;
                r[FC] = CENTRE;
                break;
            case 4: // FL FR BL BR
                l[2] = SURROUND;
                r[3] = SURROUND;
                break;
            case 5: // FL FR FC BL BR
                l[FC] = CENTRE;
                r[FC] = CENTRE;
                l[3] = SURROUND;
                r[4] = SURROUND;
                break;
            case 6: // FL FR FC LFE BL BR
                front(l, r);
                l[BL] = SURROUND;
                r[BR] = SURROUND;
                break;
            case 7: // FL FR FC LFE BL BR BC
                front(l, r);
                l[BL] = SURROUND;
                r[BR] = SURROUND;
                l[6] = SURROUND_SPLIT;
                r[6] = SURROUND_SPLIT;
                break;
            case 8: // FL FR FC LFE BL BR SL SR
                front(l, r);
                l[BL] = SURROUND_SPLIT;
                r[BR] = SURROUND_SPLIT;
                l[6] = SURROUND_SPLIT;
                r[7] = SURROUND_SPLIT;
                break;
            default:
                return null;
        }
        return new float[][] {l, r};
    }

    private static void front(float[] l, float[] r) {
        l[FC] = CENTRE;
        r[FC] = CENTRE;
        l[LFE_CH] = LFE;
        r[LFE_CH] = LFE;
    }

    private final int channelCount;
    private final int sampleRate;
    private final float[] left;
    private final float[] right;
    private final float release;
    private float gain = 1f;

    /** For channelCount 3 to 8 ({@link #mixes}). */
    public StereoDownmix(int channelCount, int sampleRate) {
        float[][] m = matrix(channelCount);
        if (m == null || sampleRate <= 0) {
            throw new IllegalArgumentException("channels " + channelCount + " rate " + sampleRate);
        }
        this.channelCount = channelCount;
        this.sampleRate = sampleRate;
        left = new float[channelCount];
        right = new float[channelCount];
        for (int c = 0; c < channelCount; c++) {
            // In units of full scale, so the limiter works on -1..1
            left[c] = m[0][c] * OUTPUT_GAIN / 32768f;
            right[c] = m[1][c] * OUTPUT_GAIN / 32768f;
        }
        release = (float) (1.0 - Math.exp(-1000.0 / (RELEASE_MS * sampleRate)));
    }

    /** Whether this was made for channelCount and sampleRate. */
    public boolean matches(int channelCount, int sampleRate) {
        return this.channelCount == channelCount && this.sampleRate == sampleRate;
    }

    /** Back to unity gain, for a seek or a new stream. */
    public void reset() {
        gain = 1f;
    }

    /** The limiter's current gain, 1 when it is not holding anything down. */
    float gain() {
        return gain;
    }

    /**
     * Mixes every whole frame of 16-bit native-order PCM between the
     * position and limit of input into output (2 channels, 16-bit, native
     * order), advancing both. Returns the number of frames.
     */
    public int process(ByteBuffer input, ByteBuffer output) {
        ByteBuffer in = input.order() == ByteOrder.nativeOrder() ? input : input.duplicate().order(ByteOrder.nativeOrder());
        ByteBuffer out = output.order() == ByteOrder.nativeOrder() ? output : output.duplicate().order(ByteOrder.nativeOrder());
        int frames = Math.min(in.remaining() / (2 * channelCount), out.remaining() / 4);
        int ip = in.position();
        int op = out.position();
        float g = gain;
        for (int f = 0; f < frames; f++) {
            float l = 0f;
            float r = 0f;
            for (int c = 0; c < channelCount; c++) {
                float s = in.getShort(ip);
                ip += 2;
                l += s * left[c];
                r += s * right[c];
            }
            float peak = Math.max(Math.abs(l), Math.abs(r));
            if (peak * g > LIMIT) {
                g = LIMIT / peak;
            } else if (g < 1f) {
                g += (1f - g) * release;
                if (peak * g > LIMIT) {
                    g = LIMIT / peak;
                }
            }
            out.putShort(op, toShort(l * g));
            out.putShort(op + 2, toShort(r * g));
            op += 4;
        }
        gain = g;
        input.position(ip);
        output.position(op);
        return frames;
    }

    private static short toShort(float v) {
        int s = Math.round(v * 32768f);
        // Only rounding can reach past the limit
        if (s > Short.MAX_VALUE) {
            return Short.MAX_VALUE;
        }
        if (s < Short.MIN_VALUE) {
            return Short.MIN_VALUE;
        }
        return (short) s;
    }
}
