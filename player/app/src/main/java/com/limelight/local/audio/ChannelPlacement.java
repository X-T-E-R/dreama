package com.limelight.local.audio;

/**
 * Where each channel FFmpeg decodes goes in the Android layout
 * {@link StereoDownmix} reads, so a channel reaches the stereo mix at the
 * same level whichever layout the stream came in and whichever decoder made
 * it.
 *
 * <p>FFmpeg hands over a stream's channels in its own order (6.1 is FL FR FC
 * LFE BC SL SR), while Android, and so MediaCodec and the downmix, read N
 * channels in the order of the default channel mask for N:
 *
 * <pre>
 *   3  FL FR FC
 *   4  FL FR BL BR
 *   5  FL FR FC BL BR
 *   6  FL FR FC LFE BL BR
 *   7  FL FR FC LFE BL BR BC
 *   8  FL FR FC LFE BL BR SL SR
 * </pre>
 *
 * <p>So the output is the smallest of those layouts with a slot for every
 * kind of channel the stream has (a centre, an LFE, one or two surround
 * pairs, a back centre) and each channel is moved into its slot at unity
 * gain. Nothing is mixed on the way and swresample's normalisation never
 * runs, so the downmix sees exactly what MediaCodec would have given it: a
 * 6.1 back centre gets the downmix's back-centre coefficient, a 6.0 or 7.0
 * surround its surround coefficient, and so on. A single surround pair goes
 * to the BL/BR slots whatever the stream calls it (side in most codecs), as
 * Android's 5.1 does.
 *
 * <p>Channels Android has no slot for are folded, the way swresample's own
 * defaults do it: front left/right of centre and wide left/right into the
 * front of their side at unity, height and bottom channels into the nearest
 * slot at -3 dB, a back centre in a layout that also has two surround pairs
 * into both back slots at unity (so it reaches each side at the 6.1 level),
 * a second LFE into the LFE slot. Streams of more than eight channels are
 * folded the same way, so the AudioTrack never sees more than eight.
 *
 * <p>A fold adds channels together, and the sum is 16-bit PCM before the
 * downmix's limiter ever sees it: two full-scale channels in one slot would
 * clip there. So a layout with a slot whose weights add up to more than one
 * (6.0 and 7.0 "front", 7.1 "wide" and octagonal at 2, the x.1.2 and x.1.4
 * height layouts and cube at 1.707) has its whole matrix scaled down until
 * that slot adds up to exactly one: no slot can then pass full scale, and
 * every channel keeps its level relative to the others, the stream only
 * playing that much quieter: 4.6 to 6 dB for those, up to 11 dB for the
 * x.1.6, 9.1 and 22.2 layouts that fold the most. Scaling only the folded
 * slots, or folding at equal power (0.707 each), would make those slots
 * quieter than the rest, and equal power still passes full scale (1.41) when
 * both channels are loud together.
 * The common layouts (stereo to 7.1, 6.1, the back and side variants) fold
 * nothing and are placed at unity, exactly as decoded. The decoder mixes in
 * floating point whenever the matrix is anything but such a placement (see
 * ffmpeg-audio/channel_matrix.h), so rounding can never wrap a sample.
 *
 * <p>Mono and stereo stay as they are. Channels FFmpeg cannot name
 * (unknown, unused, ambisonic) are left out, unless none has a name, when a
 * stream of up to eight channels is taken to be in Android's order already
 * and one of more keeps its first eight.
 */
public final class ChannelPlacement {

    /** The most channels the placement outputs. */
    public static final int MAX_CHANNELS = 8;

    // FFmpeg's enum AVChannel (libavutil/channel_layout.h)
    static final int FL = 0, FR = 1, FC = 2, LFE = 3, BL = 4, BR = 5, FLC = 6, FRC = 7, BC = 8,
            SL = 9, SR = 10, TC = 11, TFL = 12, TFC = 13, TFR = 14, TBL = 15, TBC = 16, TBR = 17,
            STEREO_LEFT = 29, STEREO_RIGHT = 30, WL = 31, WR = 32, SDL = 33, SDR = 34, LFE2 = 35,
            TSL = 36, TSR = 37, BFC = 38, BFL = 39, BFR = 40, SSL = 41, SSR = 42, TSUL = 43,
            TSUR = 44;

    static final double MINUS_3DB = Math.sqrt(0.5);

    private ChannelPlacement() {
    }

    /**
     * The placement for a stream whose channels are, in order, the FFmpeg
     * channel ids given: {@code outputs * ids.length} weights, output by
     * output ({@code [o * ids.length + i]} is input i's weight in output o),
     * the layout swresample's {@code swr_set_matrix} takes with a stride of
     * {@code ids.length}. The output count is the length over the input count.
     * No slot's weights add up to more than one.
     */
    public static double[] matrix(int[] ids) {
        return ids.length == 0 ? new double[0] : withinFullScale(placement(ids), ids.length);
    }

    /** {@link #matrix} before it is kept within full scale: each channel at its fold's weight. */
    static double[] placement(int[] ids) {
        int in = ids.length;
        if (in == 0) {
            return new double[0];
        }
        if (in <= 2 || noneNamed(ids)) {
            return identity(in);
        }
        boolean centre = has(ids, FC);
        boolean lfe = has(ids, LFE) || has(ids, LFE2);
        boolean backPair = has(ids, BL) || has(ids, BR);
        boolean sidePair = has(ids, SL) || has(ids, SR) || has(ids, SDL) || has(ids, SDR)
                || has(ids, SSL) || has(ids, SSR);
        boolean backCentre = has(ids, BC);
        boolean fronts = has(ids, FL) || has(ids, FR);
        int pairs = (backPair ? 1 : 0) + (sidePair ? 1 : 0);

        int out;
        if (pairs == 2) {
            out = 8;
        } else if (backCentre) {
            out = 7;
        } else if (lfe) {
            out = 6;
        } else if (pairs == 1) {
            out = centre ? 5 : 4;
        } else {
            out = 3;
        }
        Slots s = new Slots(out);
        // With one pair, both names share the BL/BR slots; with two, the
        // back pair keeps BL/BR and the side pair takes SL/SR
        int backL = s.bl, backR = s.br;
        int sideL = pairs == 2 ? s.sl : s.bl, sideR = pairs == 2 ? s.sr : s.br;
        int surL = backPair ? backL : sidePair ? sideL : -1;
        int surR = backPair ? backR : sidePair ? sideR : -1;
        int upperL = sidePair ? sideL : surL, upperR = sidePair ? sideR : surR;

        double[] m = new double[out * in];
        for (int i = 0; i < in; i++) {
            switch (ids[i]) {
                case FL: case FLC: case WL:
                    put(m, in, s.fl, i, 1);
                    break;
                case FR: case FRC: case WR:
                    put(m, in, s.fr, i, 1);
                    break;
                case STEREO_LEFT:
                    if (!fronts) put(m, in, s.fl, i, 1);
                    break;
                case STEREO_RIGHT:
                    if (!fronts) put(m, in, s.fr, i, 1);
                    break;
                case FC:
                    put(m, in, s.fc, i, 1);
                    break;
                case LFE: case LFE2:
                    put(m, in, s.lfe, i, 1);
                    break;
                case BL:
                    put(m, in, backL, i, 1);
                    break;
                case BR:
                    put(m, in, backR, i, 1);
                    break;
                case SL: case SDL: case SSL:
                    put(m, in, sideL, i, 1);
                    break;
                case SR: case SDR: case SSR:
                    put(m, in, sideR, i, 1);
                    break;
                case BC:
                    if (s.bc >= 0) {
                        put(m, in, s.bc, i, 1);
                    } else {
                        // Two pairs: the downmix gives each back slot half
                        // to its side, so a whole BC in each is the 6.1 level
                        put(m, in, backL, i, 1);
                        put(m, in, backR, i, 1);
                    }
                    break;
                case TFL: case BFL:
                    put(m, in, s.fl, i, MINUS_3DB);
                    break;
                case TFR: case BFR:
                    put(m, in, s.fr, i, MINUS_3DB);
                    break;
                case TFC: case TC: case BFC:
                    centre(m, in, s, i, MINUS_3DB);
                    break;
                case TBL:
                    leftOrFront(m, in, s, surL, i);
                    break;
                case TBR:
                    rightOrFront(m, in, s, surR, i);
                    break;
                case TSL: case TSUL:
                    leftOrFront(m, in, s, upperL, i);
                    break;
                case TSR: case TSUR:
                    rightOrFront(m, in, s, upperR, i);
                    break;
                case TBC:
                    if (s.bc >= 0) {
                        put(m, in, s.bc, i, MINUS_3DB);
                    } else if (surL >= 0) {
                        put(m, in, surL, i, MINUS_3DB * (pairs == 2 ? 1 : MINUS_3DB));
                        put(m, in, surR, i, MINUS_3DB * (pairs == 2 ? 1 : MINUS_3DB));
                    } else {
                        // A back centre's half per side, -3 dB
                        put(m, in, s.fl, i, 0.5 * MINUS_3DB);
                        put(m, in, s.fr, i, 0.5 * MINUS_3DB);
                    }
                    break;
                default:
                    // Unknown, unused or ambisonic: no position to put it in
                    break;
            }
        }
        return m;
    }

    /** The most a slot of {@code m} (input count {@code in}) can add up to: its largest row's sum. */
    static double peakGain(double[] m, int in) {
        double peak = 0;
        for (int o = 0; o < m.length / in; o++) {
            double sum = 0;
            for (int i = 0; i < in; i++) {
                sum += Math.abs(m[o * in + i]);
            }
            peak = Math.max(peak, sum);
        }
        return peak;
    }

    /** {@code m} scaled as a whole so that no slot adds up to more than one. */
    private static double[] withinFullScale(double[] m, int in) {
        double peak = peakGain(m, in);
        if (peak > 1) {
            for (int k = 0; k < m.length; k++) {
                m[k] /= peak;
            }
        }
        return m;
    }

    /** The number of channels {@link #matrix} outputs for these input channels. */
    public static int outputChannelCount(int[] ids) {
        return ids.length == 0 ? 0 : matrix(ids).length / ids.length;
    }

    private static void leftOrFront(double[] m, int in, Slots s, int slot, int i) {
        put(m, in, slot >= 0 ? slot : s.fl, i, MINUS_3DB);
    }

    private static void rightOrFront(double[] m, int in, Slots s, int slot, int i) {
        put(m, in, slot >= 0 ? slot : s.fr, i, MINUS_3DB);
    }

    /** Into the centre slot, or split between the fronts where there is none. */
    private static void centre(double[] m, int in, Slots s, int i, double w) {
        if (s.fc >= 0) {
            put(m, in, s.fc, i, w);
        } else {
            put(m, in, s.fl, i, w * MINUS_3DB);
            put(m, in, s.fr, i, w * MINUS_3DB);
        }
    }

    private static void put(double[] m, int in, int out, int i, double w) {
        m[out * in + i] += w;
    }

    private static double[] identity(int n) {
        int out = Math.min(n, MAX_CHANNELS);
        double[] m = new double[out * n];
        for (int c = 0; c < out; c++) {
            m[c * n + c] = 1;
        }
        return m;
    }

    private static boolean has(int[] ids, int id) {
        for (int x : ids) {
            if (x == id) {
                return true;
            }
        }
        return false;
    }

    private static boolean noneNamed(int[] ids) {
        for (int x : ids) {
            if (x >= FL && x <= TSUR) {
                return false;
            }
        }
        return true;
    }

    /** Slot indices of Android's default layout for a channel count, -1 where it has none. */
    static final class Slots {
        final int fl = 0, fr = 1;
        final int fc, lfe, bl, br, bc, sl, sr;

        Slots(int count) {
            switch (count) {
                case 3: fc = 2; lfe = -1; bl = -1; br = -1; bc = -1; sl = -1; sr = -1; break;
                case 4: fc = -1; lfe = -1; bl = 2; br = 3; bc = -1; sl = -1; sr = -1; break;
                case 5: fc = 2; lfe = -1; bl = 3; br = 4; bc = -1; sl = -1; sr = -1; break;
                case 6: fc = 2; lfe = 3; bl = 4; br = 5; bc = -1; sl = -1; sr = -1; break;
                case 7: fc = 2; lfe = 3; bl = 4; br = 5; bc = 6; sl = -1; sr = -1; break;
                case 8: fc = 2; lfe = 3; bl = 4; br = 5; bc = -1; sl = 6; sr = 7; break;
                default: throw new IllegalArgumentException("count " + count);
            }
        }
    }
}
