package com.limelight.binding.video;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Decides who frees the native {@code XrCtx} when a depth worker outlives the session.
 *
 * <p>The render thread owns the context and normally frees all of it in {@code nativeDestroy}
 * once the depth and depth-stage threads have ended. A worker can be stuck past the stop cap (a
 * model run or a fence wait that does not return), and then the render thread can only destroy
 * the OpenXR session and its own EGL context: the worker may still read the depth staging, and
 * its own EGL context keeps the share group alive. The render thread hands the context over
 * here instead, and whichever worker leaves last releases its EGL context, the depth staging
 * and {@code XrCtx} itself, exactly once, on its own thread.
 *
 * <p>Each worker is {@link #register registered} before it is started (or {@link #abandon
 * abandoned} if the start fails) and calls {@link #threadExit} as the very last thing it does
 * with the context. A worker counted here therefore always has the context's memory: the free
 * waits for the count to reach zero, and a worker leaves the count only after its own unbind
 * has returned.
 */
final class DepthCtxOrphan {

    /** The native half: frees what a partial teardown left, then {@code XrCtx}. */
    interface Native {
        /**
         * Called exactly once, from whichever thread ends up last: a worker with its own context
         * still current, or the render thread after every worker has unbound.
         */
        void freeOrphan(long ctx);
    }

    /** A worker's own unbind, which destroys its EGL context. */
    interface Unbind {
        void unbind(long ctx);
    }

    /** What the render thread's teardown found. */
    enum Teardown {
        /** No worker holds the context: the normal full destroy runs. */
        FULL,
        /** A worker finished during the partial teardown and the context was freed here. */
        FREED,
        /** A worker still holds it and frees it when it leaves; counted until then. */
        HANDED_OVER
    }

    private static final AtomicInteger OUTSTANDING = new AtomicInteger();
    private static final AtomicInteger ORPHANED_TOTAL = new AtomicInteger();

    private final long ctx;
    private final Native nativeOps;
    private final Object lock = new Object();

    private int holders;
    private boolean closed;
    private boolean orphaned;
    private boolean freed;
    private boolean counted;

    DepthCtxOrphan(long ctx, Native nativeOps) {
        if (ctx == 0L || nativeOps == null) {
            throw new IllegalArgumentException("Needs a context and its native free");
        }
        this.ctx = ctx;
        this.nativeOps = nativeOps;
    }

    long ctx() {
        return ctx;
    }

    /**
     * Counts a worker about to be started. Returns false once the render thread has freed or
     * closed the context, in which case the worker must not be started.
     */
    boolean register() {
        synchronized (lock) {
            if (closed || freed) {
                return false;
            }
            holders++;
            return true;
        }
    }

    /** Uncounts a registered worker whose thread never started. True if that freed it. */
    boolean abandon() {
        boolean freeHere;
        synchronized (lock) {
            if (holders <= 0) {
                throw new IllegalStateException("No worker registered");
            }
            holders--;
            freeHere = takeFreeLocked();
        }
        if (freeHere) {
            freeNow();
        }
        return freeHere;
    }

    /**
     * The worker's last act with the context. The last worker to leave an orphaned context frees
     * it (its native free also unbinds the worker's own context); any other worker unbinds
     * first and only then leaves the count. True if this call freed the context.
     */
    boolean threadExit(Unbind unbind) {
        boolean freeHere;
        synchronized (lock) {
            if (holders <= 0) {
                throw new IllegalStateException("No worker registered");
            }
            freeHere = orphaned && !freed && holders == 1;
            if (freeHere) {
                holders = 0;
                freed = true;
            }
        }
        if (freeHere) {
            freeNow();
            return true;
        }
        try {
            unbind.unbind(ctx);
        } finally {
            synchronized (lock) {
                holders--;
                freeHere = takeFreeLocked();
            }
        }
        if (freeHere) {
            freeNow();
        }
        return freeHere;
    }

    /**
     * Render thread, with {@code nativeCtx} already cleared: if no worker holds the context it
     * is closed here, so no worker can register again, and the caller destroys it in full.
     */
    boolean tryClose() {
        synchronized (lock) {
            if (holders == 0 && !orphaned && !freed) {
                closed = true;
                return true;
            }
            return false;
        }
    }

    /**
     * Render thread, after the partial teardown: hands the context to the workers. A worker
     * that finished during the partial teardown has left the count, so the context is freed
     * here. Otherwise it stays allocated until the last worker leaves, and is counted in
     * {@link #outstanding()} until then.
     */
    Teardown orphan() {
        boolean freeHere;
        synchronized (lock) {
            if (closed || orphaned) {
                throw new IllegalStateException("Context already closed or handed over");
            }
            orphaned = true;
            ORPHANED_TOTAL.incrementAndGet();
            freeHere = takeFreeLocked();
            if (!freeHere) {
                counted = true;
                OUTSTANDING.incrementAndGet();
            }
        }
        if (freeHere) {
            freeNow();
            return Teardown.FREED;
        }
        return Teardown.HANDED_OVER;
    }

    boolean isFreed() {
        synchronized (lock) {
            return freed;
        }
    }

    int holders() {
        synchronized (lock) {
            return holders;
        }
    }

    /** Orphaned contexts whose worker has not left yet: a real native leak while nonzero. */
    static int outstanding() {
        return OUTSTANDING.get();
    }

    /** Contexts handed over to a worker since the process started, freed or not. */
    static int orphanedTotal() {
        return ORPHANED_TOTAL.get();
    }

    private boolean takeFreeLocked() {
        if (orphaned && !freed && holders == 0) {
            freed = true;
            return true;
        }
        return false;
    }

    private void freeNow() {
        try {
            nativeOps.freeOrphan(ctx);
        } finally {
            boolean wasCounted;
            synchronized (lock) {
                wasCounted = counted;
                counted = false;
            }
            if (wasCounted) {
                OUTSTANDING.decrementAndGet();
            }
        }
    }
}
