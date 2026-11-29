package com.limelight.binding.video;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Thread-safe double-buffered mailbox for handing off RGBA transport-bar frames
 * from the UI thread to the OpenXR GL render thread without dropping newer frames
 * or racing with {@code glTexSubImage2D}.
 *
 * <p>Ownership invariant:
 * <ul>
 *   <li>{@link #post(ByteBuffer)} copies incoming pixels into {@code staging} under the lock
 *       and marks {@code dirty = true}. The caller may immediately reuse or mutate its source
 *       buffer after {@code post} returns.</li>
 *   <li>{@link #pollForUpload()} is called sequentially on the GL render thread. When
 *       {@code dirty} is true, it swaps {@code staging} and {@code upload} under the lock
 *       and returns {@code upload}. Because {@code post} only writes to {@code staging},
 *       the returned {@code upload} buffer is exclusively owned by the GL thread until the
 *       next {@code pollForUpload()} call.</li>
 * </ul>
 */
public final class TransportBufferQueue {
    private final int byteCapacity;
    private final Object lock = new Object();
    private ByteBuffer staging;
    private ByteBuffer upload;
    private int stagingTag;
    private int uploadTag;
    private boolean dirty;
    private boolean released;

    public TransportBufferQueue(int byteCapacity) {
        if (byteCapacity <= 0) {
            throw new IllegalArgumentException("byteCapacity must be positive: " + byteCapacity);
        }
        this.byteCapacity = byteCapacity;
        this.staging = ByteBuffer.allocateDirect(byteCapacity).order(ByteOrder.nativeOrder());
        this.upload = ByteBuffer.allocateDirect(byteCapacity).order(ByteOrder.nativeOrder());
    }

    public int getByteCapacity() {
        return byteCapacity;
    }

    /**
     * Copies {@code byteCapacity} bytes from {@code pixels} (starting at its current position)
     * into the staging buffer. Never drops the latest update and never mutates the caller's
     * buffer position/limit.
     */
    public boolean post(ByteBuffer pixels) {
        return post(pixels, 0);
    }

    /**
     * Atomically copies {@code byteCapacity} bytes from {@code pixels} together with an integer
     * {@code tag} (e.g. subtitle {@code cueId}) under the queue lock so the GL thread always
     * receives the exact tag matching the uploaded pixels (S2).
     */
    public boolean post(ByteBuffer pixels, int tag) {
        if (pixels == null || pixels.remaining() < byteCapacity) {
            return false;
        }
        ByteBuffer slice = pixels.duplicate();
        slice.limit(slice.position() + byteCapacity);
        synchronized (lock) {
            if (released || staging == null) {
                return false;
            }
            staging.clear();
            staging.put(slice);
            staging.flip();
            stagingTag = tag;
            dirty = true;
        }
        return true;
    }

    /**
     * Called on the GL render thread to obtain the latest posted frame for upload, or
     * {@code null} if nothing new was posted since the last poll.
     */
    public ByteBuffer pollForUpload() {
        return pollForUpload(null);
    }

    /**
     * Atomically swaps the staging buffer and its associated tag under the queue lock (S2).
     * When non-null and {@code outTag} has length >= 1, writes the matching tag to {@code outTag[0]}.
     */
    public ByteBuffer pollForUpload(int[] outTag) {
        synchronized (lock) {
            if (released || !dirty || staging == null || upload == null) {
                return null;
            }
            ByteBuffer swapped = staging;
            staging = upload;
            upload = swapped;
            uploadTag = stagingTag;
            dirty = false;
            upload.rewind();
            if (outTag != null && outTag.length > 0) {
                outTag[0] = uploadTag;
            }
            return upload;
        }
    }

    public void clear() {
        synchronized (lock) {
            dirty = false;
            stagingTag = 0;
            uploadTag = 0;
        }
    }

    /**
     * Releases both direct buffers once the render thread has stopped reading from this queue.
     * Subsequent {@link #post} and {@link #pollForUpload} calls safely no-op.
     */
    public void release() {
        synchronized (lock) {
            released = true;
            dirty = false;
            stagingTag = 0;
            uploadTag = 0;
            staging = null;
            upload = null;
        }
    }

    public boolean isReleased() {
        synchronized (lock) {
            return released;
        }
    }
}
