package com.limelight.binding.video;

import java.nio.ByteBuffer;

import static com.limelight.binding.video.XrShared.*;

/**
 * Bounded pipelined staging ring for streaming XR panel art from the background
 * {@code "Video - XR Environment"} loader thread to the GL render thread.
 *
 * <p>Why this exists: on ART, {@link ByteBuffer#allocateDirect(int)} allocates a non-movable
 * {@code byte[]} counted against the 256 MB Dalvik growth limit. Previously, building all
 * 13 cog sheets (25.6 MB), 4 keyboard sheets (8.0 MB), 3 exit sheets, picker grid, and hand hint
 * up front kept ~43 MB parked on the Java heap simultaneously (and ~86 MB if a fast restart
 * overlapped two loaders). Reusing {@link #DEFAULT_SLOT_COUNT} (2) lazily allocated staging slots
 * (~4.0 MiB peak total, >90% reduction) lets the loader draw sheet N+1 while sheet N awaits GL
 * upload, allows the render thread to drain multiple queued sheets per frame inside a time budget
 * (and during {@code FRAME_IDLE}), and lets {@link #cancel()} wake and abort the loader
 * immediately on session stop.
 */
final class PanelArtStaging {

    static final int DEFAULT_SLOT_COUNT = 2;

    static final int PRIMARY_BUFFER_BYTES = Math.max(
            Math.max(COG_TEX_W * COG_TEX_H * 4, KB_TEX_W * KB_TEX_H * 4),
            Math.max(
                    Math.max(PICKER_TEX_W * PICKER_TEX_H * 4, HINT_TEX_W * HINT_TEX_H * 4),
                    EXIT_TEX_W * EXIT_TEX_H * 4));
    static final int BUTTON_BUFFER_BYTES = BUTTON_TEX * BUTTON_TEX * 4;

    interface UploadAction {
        void upload(ByteBuffer primary, ByteBuffer secondaryButton);
    }

    private static final int SLOT_FREE = 0;
    private static final int SLOT_BUILDING = 1;
    private static final int SLOT_QUEUED = 2;
    private static final int SLOT_UPLOADING = 3;

    static final class Slot {
        final int index;
        ByteBuffer primaryBuffer;
        ByteBuffer secondaryButtonBuffer;
        UploadAction pendingAction;
        int state = SLOT_FREE;

        Slot(int index) {
            this.index = index;
        }
    }

    private final int slotCount;
    private final int primaryCapacity;
    private final int buttonCapacity;
    private final Object lock = new Object();
    private final Slot[] slots;
    private final int[] queue;
    private int qHead;
    private int qSize;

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
        this(DEFAULT_SLOT_COUNT, PRIMARY_BUFFER_BYTES, BUTTON_BUFFER_BYTES);
    }

    PanelArtStaging(int slotCount) {
        this(slotCount, PRIMARY_BUFFER_BYTES, BUTTON_BUFFER_BYTES);
    }

    PanelArtStaging(int slotCount, int primaryCapacity, int buttonCapacity) {
        if (slotCount <= 0 || primaryCapacity <= 0 || buttonCapacity <= 0) {
            throw new IllegalArgumentException("Slot count and capacities must be positive");
        }
        this.slotCount = slotCount;
        this.primaryCapacity = primaryCapacity;
        this.buttonCapacity = buttonCapacity;
        this.slots = new Slot[slotCount];
        for (int i = 0; i < slotCount; i++) {
            this.slots[i] = new Slot(i);
        }
        this.queue = new int[slotCount];
    }

    int getSlotCount() {
        return slotCount;
    }

    boolean isCancelled() {
        synchronized (lock) {
            return cancelled;
        }
    }

    boolean hasPending() {
        synchronized (lock) {
            return qSize > 0;
        }
    }

    /**
     * Acquires a free staging slot on the loader thread, blocking only when all {@link #slotCount}
     * slots are currently queued or uploading. Returns {@code null} immediately if cancelled,
     * finished, or interrupted.
     */
    Slot acquireSlot() {
        synchronized (lock) {
            while (!cancelled && !finished) {
                Slot free = findFreeSlotLocked();
                if (free != null) {
                    free.state = SLOT_BUILDING;
                    return free;
                }
                try {
                    lock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    cancelLocked();
                    return null;
                }
            }
            return null;
        }
    }

    /**
     * Returns this slot's reusable primary staging buffer, allocating it lazily on first use,
     * or {@code null} if the pipeline has been cancelled or finished.
     */
    ByteBuffer acquirePrimaryBuffer(Slot slot) {
        synchronized (lock) {
            if (slot == null || slot.state != SLOT_BUILDING || cancelled || finished) {
                return null;
            }
            if (slot.primaryBuffer == null) {
                slot.primaryBuffer = ByteBuffer.allocateDirect(primaryCapacity);
                recordAllocLocked(primaryCapacity);
            }
            slot.primaryBuffer.clear();
            return slot.primaryBuffer;
        }
    }

    /**
     * Returns this slot's reusable secondary 128x128 button buffer, allocating it lazily on
     * first use, or {@code null} if cancelled or finished.
     */
    ByteBuffer acquireSecondaryButtonBuffer(Slot slot) {
        synchronized (lock) {
            if (slot == null || slot.state != SLOT_BUILDING || cancelled || finished) {
                return null;
            }
            if (slot.secondaryButtonBuffer == null) {
                slot.secondaryButtonBuffer = ByteBuffer.allocateDirect(buttonCapacity);
                recordAllocLocked(buttonCapacity);
            }
            slot.secondaryButtonBuffer.clear();
            return slot.secondaryButtonBuffer;
        }
    }

    /**
     * Enqueues a populated slot for render-thread upload without blocking the loader thread.
     * The loader can immediately acquire the next slot and overlap CPU drawing with GL upload.
     *
     * @return {@code true} if enqueued; {@code false} if cancelled or finished.
     */
    boolean submit(Slot slot, UploadAction action) {
        if (slot == null || action == null) {
            return false;
        }
        synchronized (lock) {
            if (slot.state != SLOT_BUILDING) {
                return false;
            }
            if (cancelled || finished) {
                slot.state = SLOT_FREE;
                releaseSlotBuffersLocked(slot);
                cancelledCount++;
                lock.notifyAll();
                return false;
            }
            slot.pendingAction = action;
            slot.state = SLOT_QUEUED;
            queue[(qHead + qSize) % slotCount] = slot.index;
            qSize++;
            submittedCount++;
            lock.notifyAll();
            return true;
        }
    }

    /**
     * Returns an acquired slot that was not submitted (e.g. loader aborted mid-draw).
     */
    void abortSlot(Slot slot) {
        if (slot == null) {
            return;
        }
        synchronized (lock) {
            if (slot.state == SLOT_BUILDING) {
                slot.pendingAction = null;
                slot.state = SLOT_FREE;
                if (cancelled || finished) {
                    releaseSlotBuffersLocked(slot);
                }
                lock.notifyAll();
            }
        }
    }

    /**
     * Called on the GL render thread to upload at most one queued art item and release its slot
     * back to the loader thread. Never blocks waiting for the loader.
     *
     * @return {@code true} if an item was uploaded.
     */
    boolean drainOne() {
        final Slot slot;
        final UploadAction action;
        final ByteBuffer primary;
        final ByteBuffer secondary;
        synchronized (lock) {
            if (cancelled || qSize == 0) {
                return false;
            }
            int idx = queue[qHead];
            qHead = (qHead + 1) % slotCount;
            qSize--;
            slot = slots[idx];
            action = slot.pendingAction;
            slot.pendingAction = null;
            slot.state = SLOT_UPLOADING;
            primary = slot.primaryBuffer;
            secondary = slot.secondaryButtonBuffer;
        }
        try {
            action.upload(primary, secondary);
        } finally {
            synchronized (lock) {
                slot.state = SLOT_FREE;
                uploadedCount++;
                if (cancelled || finished) {
                    releaseSlotBuffersLocked(slot);
                }
                lock.notifyAll();
            }
        }
        return true;
    }

    /**
     * Drains queued art items on the GL render thread until the queue is empty or
     * {@code budgetNs} has elapsed (always draining at least one item if one is ready).
     * Never blocks waiting for the loader thread.
     *
     * @return number of items uploaded in this call.
     */
    int drainWithinBudget(long budgetNs) {
        ArtDrainBudget budget = ArtDrainBudget.plain(System::nanoTime);
        budget.openWindow(budgetNs);
        return drain(budget);
    }

    /**
     * Drains queued art items on the GL render thread while {@code budget} lets the next sheet
     * start, timing each so the expectation follows what a sheet costs. Never blocks waiting
     * for the loader thread.
     *
     * @return number of items uploaded in this call.
     */
    int drain(ArtDrainBudget budget) {
        int drained = 0;
        while (hasPending()) {
            if (!budget.tryStart(ArtDrainBudget.PANEL_SHEET, 1L, false)) {
                break;
            }
            long start = budget.now();
            if (!drainOne()) {
                break;
            }
            budget.ran(ArtDrainBudget.PANEL_SHEET, 1L, budget.now() - start);
            drained++;
        }
        return drained;
    }

    /**
     * Marks normal completion of the loader thread. Idle slots drop their staging buffers
     * immediately; any remaining queued/in-flight slots drop theirs as soon as they finish
     * draining on the render thread.
     */
    void finish() {
        synchronized (lock) {
            finished = true;
            for (Slot s : slots) {
                if (s.state == SLOT_FREE) {
                    releaseSlotBuffersLocked(s);
                }
            }
            lock.notifyAll();
        }
    }

    /**
     * Aborts the pipeline immediately, wakes any blocked loader thread, drops all unconsumed
     * queued slots, and releases staging buffers for all non-in-flight slots.
     */
    void cancel() {
        synchronized (lock) {
            cancelLocked();
        }
    }

    private void cancelLocked() {
        cancelled = true;
        while (qSize > 0) {
            int idx = queue[qHead];
            qHead = (qHead + 1) % slotCount;
            qSize--;
            Slot s = slots[idx];
            s.pendingAction = null;
            s.state = SLOT_FREE;
            cancelledCount++;
            releaseSlotBuffersLocked(s);
        }
        for (Slot s : slots) {
            if (s.state == SLOT_FREE) {
                releaseSlotBuffersLocked(s);
            }
        }
        lock.notifyAll();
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

    private Slot findFreeSlotLocked() {
        for (Slot s : slots) {
            if (s.state == SLOT_FREE) {
                return s;
            }
        }
        return null;
    }

    private void recordAllocLocked(int bytes) {
        totalAllocatedBytes += bytes;
        currentLiveBytes += bytes;
        if (currentLiveBytes > peakLiveBytes) {
            peakLiveBytes = currentLiveBytes;
        }
    }

    private void releaseSlotBuffersLocked(Slot slot) {
        if (slot.primaryBuffer != null) {
            slot.primaryBuffer = null;
            currentLiveBytes = Math.max(0L, currentLiveBytes - primaryCapacity);
        }
        if (slot.secondaryButtonBuffer != null) {
            slot.secondaryButtonBuffer = null;
            currentLiveBytes = Math.max(0L, currentLiveBytes - buttonCapacity);
        }
    }
}
