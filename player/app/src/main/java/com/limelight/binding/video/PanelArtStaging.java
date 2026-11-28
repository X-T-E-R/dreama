package com.limelight.binding.video;

import java.nio.ByteBuffer;

import static com.limelight.binding.video.XrShared.*;

/**
 * Single-slot synchronous staging handoff for streaming XR panel art from the background
 * {@code "Video - XR Environment"} loader thread to the GL render thread one sheet at a time.
 *
 * <p>Why this exists: on ART, {@link ByteBuffer#allocateDirect(int)} allocates a non-movable
 * {@code byte[]} counted against the 256 MB Dalvik growth limit. Previously, building all
 * 13 cog sheets (25.6 MB), 4 keyboard sheets (8.0 MB), 3 exit sheets, picker grid, and hand hint
 * up front kept ~43 MB parked on the Java heap simultaneously (and ~86 MB if a fast restart
 * overlapped two loaders). Reusing one primary staging buffer sized to the largest single sheet
 * ({@link #PRIMARY_BUFFER_BYTES}, ~2.0 MB) plus one secondary 64 KB button buffer drops the
 * peak direct-buffer footprint by >95%, while {@link #cancel()} wakes and aborts the loader
 * immediately on session stop.
 */
final class PanelArtStaging {

    static final int PRIMARY_BUFFER_BYTES = Math.max(
            Math.max(COG_TEX_W * COG_TEX_H * 4, KB_TEX_W * KB_TEX_H * 4),
            Math.max(
                    Math.max(PICKER_TEX_W * PICKER_TEX_H * 4, HINT_TEX_W * HINT_TEX_H * 4),
                    EXIT_TEX_W * EXIT_TEX_H * 4));
    static final int BUTTON_BUFFER_BYTES = BUTTON_TEX * BUTTON_TEX * 4;

    interface UploadAction {
        void upload(ByteBuffer primary, ByteBuffer secondaryButton);
    }

    private final int primaryCapacity;
    private final int buttonCapacity;
    private final Object lock = new Object();

    private ByteBuffer primaryBuffer;
    private ByteBuffer secondaryButtonBuffer;
    private UploadAction pendingAction;
    private boolean pendingInFlight;
    private boolean cancelled;
    private boolean finished;

    // Pure accounting for JVM unit tests
    private long totalAllocatedBytes;
    private long currentLiveBytes;
    private long peakLiveBytes;
    private int submittedCount;
    private int uploadedCount;
    private int cancelledCount;

    PanelArtStaging() {
        this(PRIMARY_BUFFER_BYTES, BUTTON_BUFFER_BYTES);
    }

    PanelArtStaging(int primaryCapacity, int buttonCapacity) {
        if (primaryCapacity <= 0 || buttonCapacity <= 0) {
            throw new IllegalArgumentException("Capacities must be positive");
        }
        this.primaryCapacity = primaryCapacity;
        this.buttonCapacity = buttonCapacity;
    }

    boolean isCancelled() {
        synchronized (lock) {
            return cancelled;
        }
    }

    /**
     * Returns the single reusable primary staging buffer, allocating it lazily on first use,
     * or {@code null} if this pipeline has already been cancelled or finished.
     * Loader thread only.
     */
    ByteBuffer acquirePrimaryBuffer() {
        synchronized (lock) {
            if (cancelled || finished) {
                return null;
            }
            if (primaryBuffer == null) {
                primaryBuffer = ByteBuffer.allocateDirect(primaryCapacity);
                recordAllocLocked(primaryCapacity);
            }
            primaryBuffer.clear();
            return primaryBuffer;
        }
    }

    /**
     * Returns the single reusable secondary 128x128 button buffer (used for two-face switch
     * buttons), allocating it lazily on first use, or {@code null} if cancelled/finished.
     * Loader thread only.
     */
    ByteBuffer acquireSecondaryButtonBuffer() {
        synchronized (lock) {
            if (cancelled || finished) {
                return null;
            }
            if (secondaryButtonBuffer == null) {
                secondaryButtonBuffer = ByteBuffer.allocateDirect(buttonCapacity);
                recordAllocLocked(buttonCapacity);
            }
            secondaryButtonBuffer.clear();
            return secondaryButtonBuffer;
        }
    }

    /**
     * Hands the populated staging buffer(s) to the render thread and blocks until either
     * {@link #drainOne()} finishes running {@code action} or {@link #cancel()} aborts the session.
     *
     * @return {@code true} if the render thread consumed the item; {@code false} if cancelled or interrupted.
     */
    boolean submitAndWait(UploadAction action) {
        if (action == null) {
            return false;
        }
        synchronized (lock) {
            if (cancelled || finished) {
                cancelledCount++;
                return false;
            }
            pendingAction = action;
            submittedCount++;
            while ((pendingAction != null || pendingInFlight) && !cancelled && !finished) {
                try {
                    lock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    pendingAction = null;
                    cancelled = true;
                    cancelledCount++;
                    releaseBuffersLocked();
                    lock.notifyAll();
                    return false;
                }
            }
            return !cancelled && !finished;
        }
    }

    /**
     * Called on the GL render thread to upload at most one queued art item and release the slot
     * back to the loader thread. Never blocks waiting for the loader.
     *
     * @return {@code true} if an item was uploaded.
     */
    boolean drainOne() {
        final UploadAction action;
        final ByteBuffer primary;
        final ByteBuffer secondary;
        synchronized (lock) {
            if (cancelled || pendingAction == null) {
                return false;
            }
            action = pendingAction;
            pendingAction = null;
            pendingInFlight = true;
            primary = primaryBuffer;
            secondary = secondaryButtonBuffer;
        }
        try {
            action.upload(primary, secondary);
        } finally {
            synchronized (lock) {
                pendingInFlight = false;
                uploadedCount++;
                if (cancelled || finished) {
                    releaseBuffersLocked();
                }
                lock.notifyAll();
            }
        }
        return true;
    }

    /**
     * Marks normal completion of the loader thread and drops the staging buffers once no
     * render-thread upload is actively reading them.
     */
    void finish() {
        synchronized (lock) {
            finished = true;
            if (!pendingInFlight) {
                releaseBuffersLocked();
            }
            lock.notifyAll();
        }
    }

    /**
     * Aborts the pipeline immediately, wakes any blocked loader thread, drops any unconsumed
     * slot, and releases staging buffers once no in-flight upload is reading them.
     */
    void cancel() {
        synchronized (lock) {
            cancelled = true;
            if (pendingAction != null) {
                pendingAction = null;
                cancelledCount++;
            }
            if (!pendingInFlight) {
                releaseBuffersLocked();
            }
            lock.notifyAll();
        }
    }

    long getTotalAllocatedBytes() {
        synchronized (lock) {
            return totalAllocatedBytes;
        }
    }

    long getPeakLiveBytes() {
        synchronized (lock) {
            return peakLiveBytes;
        }
    }

    long getCurrentLiveBytes() {
        synchronized (lock) {
            return currentLiveBytes;
        }
    }

    int getSubmittedCount() {
        synchronized (lock) {
            return submittedCount;
        }
    }

    int getUploadedCount() {
        synchronized (lock) {
            return uploadedCount;
        }
    }

    int getCancelledCount() {
        synchronized (lock) {
            return cancelledCount;
        }
    }

    private void recordAllocLocked(int bytes) {
        totalAllocatedBytes += bytes;
        currentLiveBytes += bytes;
        if (currentLiveBytes > peakLiveBytes) {
            peakLiveBytes = currentLiveBytes;
        }
    }

    private void releaseBuffersLocked() {
        if (primaryBuffer != null) {
            primaryBuffer = null;
            currentLiveBytes = Math.max(0L, currentLiveBytes - primaryCapacity);
        }
        if (secondaryButtonBuffer != null) {
            secondaryButtonBuffer = null;
            currentLiveBytes = Math.max(0L, currentLiveBytes - buttonCapacity);
        }
    }
}
