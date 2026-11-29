package com.limelight.binding.video;

import java.util.function.LongSupplier;

/**
 * How much startup art one window after a frame may hand to the GPU, and which piece of it may
 * start. A window runs on the frame loop after nativeEndFrame, in the time the next xrWaitFrame
 * would otherwise spend blocked, so its budget is what is left of the display period once this
 * frame's own CPU time is taken out, less a margin (see {@link #activeBudgetNs}).
 *
 * <p>A piece only starts when its expected cost still fits before the window's deadline. The
 * expectation starts from a prior per kind and follows what the pieces of that kind are measured
 * to cost: up at once to a slower one, down a quarter of the way to a faster one. A kind that
 * does not fit is postponed; after {@link #STARVE_WINDOWS} windows in a row it is starved, and a
 * starved kind may start whatever it is expected to cost, but only as the first thing in a window.
 * The window after one starts with a starved kind has the window reserved for it: no other kind
 * starts before it has run, so a steady stream of small pieces cannot keep a heavy one out.
 *
 * <p>Render thread only. Nothing here allocates once built.
 */
final class ArtDrainBudget {

    // The kinds of piece, each with its own expectation
    static final int SPLASH = 0;
    static final int PANEL_SHEET = 1;
    static final int CONTROLLER = 2;
    static final int ROOM_MODEL = 3;
    static final int ROOM_BEGIN = 4;
    static final int ROOM_PART = 5;
    static final int ROOM_FINISH = 6;
    static final int KINDS = 7;

    /** The period assumed until the runtime has given one: 90 Hz. */
    static final long FALLBACK_PERIOD_NS = 11_111_111L;
    /**
     * The budget when the runtime has given no period yet, which is also what the window used to
     * be fixed at.
     */
    static final long FALLBACK_ACTIVE_NS = 3_000_000L;
    /**
     * Kept back from what is left of the period: the next xrWaitFrame has to be reached with
     * time to spare, and the frame loop does a little more after the window.
     */
    static final long MARGIN_NS = 2_000_000L;
    /** The most a window after a frame gets, however light the frame. */
    static final long MAX_ACTIVE_NS = 6_000_000L;
    /**
     * The window on a FRAME_IDLE iteration, where no frame is open and the native side has
     * already slept 10 ms, so the room goes up before the first frame while session events are
     * still polled every 10 to 18 ms.
     */
    static final long IDLE_NS = 8_000_000L;
    /** Windows a kind is postponed in a row before it is starved. */
    static final int STARVE_WINDOWS = 8;

    /**
     * What a piece of each kind is first expected to cost, per unit: one unit a piece, except for
     * the room's model and finish, whose unit is a byte of the mesh (a parse and copy of it, and
     * the geometry built from it). The atlas part is the measured upload rate of an ASTC atlas on
     * the XR2 (2.4 MB in 1.3 to 2.4 ms) for {@link RoomUploadSteps#PART_BYTES}; the rest are
     * deliberately on the high side, since the first measurement brings a high one down within a
     * few pieces while a low one would let a slow piece start late.
     */
    static double[] startupPriors() {
        double[] p = new double[KINDS];
        p[SPLASH] = 2_000_000.0;
        p[PANEL_SHEET] = 2_000_000.0;
        p[CONTROLLER] = 1_000_000.0;
        p[ROOM_MODEL] = 1.5;
        p[ROOM_BEGIN] = 500_000.0;
        p[ROOM_PART] = 1_000_000.0;
        p[ROOM_FINISH] = 1.5;
        return p;
    }

    /** The least a piece of each kind is expected to cost, whatever it measured, in ns. */
    static long[] startupFloors() {
        long[] f = new long[KINDS];
        f[ROOM_MODEL] = 500_000L;
        f[ROOM_FINISH] = 500_000L;
        return f;
    }

    /**
     * The window after a frame: the display period less this frame's measured CPU time (from
     * xrWaitFrame returning to nativeEndFrame returning) and {@link #MARGIN_NS}, kept within 0
     * and {@link #MAX_ACTIVE_NS}. With no period from the runtime yet it is
     * {@link #FALLBACK_ACTIVE_NS}. A frame that took the whole period leaves 0, where only a
     * starved kind starts.
     */
    static long activeBudgetNs(long periodNs, long frameCpuNs) {
        if (periodNs <= 0L) {
            return FALLBACK_ACTIVE_NS;
        }
        long left = periodNs - Math.max(frameCpuNs, 0L) - MARGIN_NS;
        if (left < 0L) {
            return 0L;
        }
        return Math.min(left, MAX_ACTIVE_NS);
    }

    /**
     * A budget that expects every piece to cost nothing and starves a kind at once: a piece
     * starts while the clock is short of the deadline, and the first of a window starts
     * whatever the clock says. The plain deadline the windows had before, for callers and tests
     * that give one.
     */
    static ArtDrainBudget plain(LongSupplier clock) {
        return new ArtDrainBudget(clock, new double[KINDS], new long[KINDS], 0, false);
    }

    private final LongSupplier clock;
    private final double[] expectedPerUnit;
    private final long[] floorNs;
    private final int starveWindows;
    // Whether the expectation follows what is measured; the plain budget's stays at nothing
    private final boolean adapts;
    private final int[] postponed = new int[KINDS];
    private long startNs;
    private long deadlineNs;
    private boolean ranInWindow;
    private int reservedFor = -1;
    // Kinds asked about in the window going on, and those refused in it, as bits
    private int asked;
    private int refused;

    ArtDrainBudget(LongSupplier clock, double[] expectedPerUnit, long[] floorNs,
                   int starveWindows) {
        this(clock, expectedPerUnit, floorNs, starveWindows, true);
    }

    private ArtDrainBudget(LongSupplier clock, double[] expectedPerUnit, long[] floorNs,
                           int starveWindows, boolean adapts) {
        if (expectedPerUnit.length != KINDS || floorNs.length != KINDS) {
            throw new IllegalArgumentException("one expectation and one floor per kind");
        }
        this.clock = clock;
        this.expectedPerUnit = expectedPerUnit.clone();
        this.floorNs = floorNs.clone();
        this.starveWindows = starveWindows;
        this.adapts = adapts;
    }

    /** A new window of {@code budgetNs} from now. */
    void openWindow(long budgetNs) {
        long now = clock.getAsLong();
        openWindowUntil(now, now + Math.max(budgetNs, 0L));
    }

    /** A new window that ends at {@code deadlineNs}. */
    void openWindowUntil(long deadlineNs) {
        openWindowUntil(clock.getAsLong(), deadlineNs);
    }

    private void openWindowUntil(long now, long deadline) {
        // A kind not asked about in the last window has nothing waiting, so it is no longer
        // owed anything
        for (int k = 0; k < KINDS; k++) {
            if ((asked & (1 << k)) == 0) {
                postponed[k] = 0;
            }
        }
        startNs = now;
        deadlineNs = deadline;
        ranInWindow = false;
        asked = 0;
        refused = 0;
        reservedFor = -1;
        int most = 0;
        for (int k = 0; k < KINDS; k++) {
            if (postponed[k] > 0 && postponed[k] >= starveWindows && postponed[k] > most) {
                most = postponed[k];
                reservedFor = k;
            }
        }
    }

    /** Something already ran in this window that the budget did not start, such as the splash. */
    void ranElsewhere() {
        ranInWindow = true;
    }

    boolean ranInWindow() {
        return ranInWindow;
    }

    long deadlineNs() {
        return deadlineNs;
    }

    /** How long the window has run so far. */
    long elapsedNs() {
        return clock.getAsLong() - startNs;
    }

    /** What a piece of {@code kind} over {@code units} is expected to cost now. */
    long expectedNs(int kind, long units) {
        double ns = expectedPerUnit[kind] * Math.max(units, 1L);
        long expected = ns >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) ns;
        return Math.max(expected, floorNs[kind]);
    }

    int postponedWindows(int kind) {
        return postponed[kind];
    }

    /**
     * Whether a piece of {@code kind} over {@code units} may start now. One that may not is
     * postponed, counted once a window. {@code firstOnly} is for the pieces whose cost does
     * not scale with a byte cap, which never start once something else has run in the window.
     */
    boolean tryStart(int kind, long units, boolean firstOnly) {
        asked |= 1 << kind;
        boolean starved = postponed[kind] >= starveWindows;
        if (reservedFor >= 0 && reservedFor != kind) {
            // Held back for the starved kind; not this kind's fault, so not counted against it
            return false;
        }
        boolean fits;
        if (firstOnly && ranInWindow) {
            fits = false;
        } else {
            long expected = expectedNs(kind, units);
            long now = clock.getAsLong();
            // Written so a huge expectation cannot wrap past the deadline
            fits = now < deadlineNs && expected < deadlineNs - now;
        }
        if (fits || (starved && !ranInWindow)) {
            return true;
        }
        if ((refused & (1 << kind)) == 0) {
            refused |= 1 << kind;
            postponed[kind]++;
        }
        return false;
    }

    /** A piece of {@code kind} over {@code units} ran, and took {@code costNs}. */
    void ran(int kind, long units, long costNs) {
        ranInWindow = true;
        postponed[kind] = 0;
        if (reservedFor == kind) {
            reservedFor = -1;
        }
        if (!adapts) {
            return;
        }
        double measured = Math.max(costNs, 0L) / (double) Math.max(units, 1L);
        double expected = expectedPerUnit[kind];
        expectedPerUnit[kind] = measured >= expected ? measured
                : expected - (expected - measured) / 4.0;
    }

    /** The clock this budget reads, so a caller times with the same one. */
    long now() {
        return clock.getAsLong();
    }
}
