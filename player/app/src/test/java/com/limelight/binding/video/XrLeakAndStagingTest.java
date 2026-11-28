package com.limelight.binding.video;

import org.junit.Test;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.limelight.binding.video.XrShared.*;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM unit tests for panel-art streaming peak memory & early cancellation,
 * {@link TransportBufferQueue#release()}, {@link XrRenderer.SessionGate} concurrency exclusion,
 * and {@link XrLeakDiagnostics} retention auditing.
 */
public class XrLeakAndStagingTest {

    @Test
    public void panelArtStagingStreamsFullSetWithSingleReusableBuffer() throws Exception {
        final PanelArtStaging staging = new PanelArtStaging();
        // Full art pipeline item count: picker grid + env btn + hand hint + 13 cog sheets
        // + cog btn + 4 switch button pairs + 4 kb sheets + kb meta + 3 exit sheets + exit btn = 29
        final int totalItems = 1 + 1 + 1 + COG_ART_COUNT + 1 + 4 + KB_STATE_COUNT + 1 + EXIT_ART_COUNT + 1;
        final int expectedMaxPeak = PanelArtStaging.PRIMARY_BUFFER_BYTES + PanelArtStaging.BUTTON_BUFFER_BYTES;
        final AtomicInteger uploaded = new AtomicInteger();
        final AtomicBoolean loaderFailed = new AtomicBoolean();
        final CountDownLatch loaderDone = new CountDownLatch(1);

        Thread loader = new Thread(() -> {
            try {
                for (int i = 0; i < totalItems; i++) {
                    ByteBuffer primary = staging.acquirePrimaryBuffer();
                    assertNotNull(primary);
                    assertEquals(PanelArtStaging.PRIMARY_BUFFER_BYTES, primary.capacity());
                    primary.put(0, (byte) (i & 0xFF));

                    // Four switch button pairs also touch the secondary 64 KB buffer
                    final boolean needsSecondary = (i >= 17 && i < 21);
                    if (needsSecondary) {
                        ByteBuffer secondary = staging.acquireSecondaryButtonBuffer();
                        assertNotNull(secondary);
                        assertEquals(PanelArtStaging.BUTTON_BUFFER_BYTES, secondary.capacity());
                        secondary.put(0, (byte) ((i + 1) & 0xFF));
                    }

                    final int expectedTag = i & 0xFF;
                    boolean ok = staging.submitAndWait((buf, btn) -> {
                        assertEquals((byte) expectedTag, buf.get(0));
                        if (needsSecondary) {
                            assertNotNull(btn);
                            assertEquals((byte) ((expectedTag + 1) & 0xFF), btn.get(0));
                        }
                        uploaded.incrementAndGet();
                    });
                    if (!ok) {
                        loaderFailed.set(true);
                        return;
                    }
                }
            } catch (Throwable t) {
                loaderFailed.set(true);
            } finally {
                staging.finish();
                loaderDone.countDown();
            }
        }, "test-panel-loader");
        loader.start();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (loaderDone.getCount() > 0 && System.nanoTime() < deadline) {
            if (!staging.drainOne()) {
                Thread.sleep(1);
            }
        }
        assertTrue("Loader thread must finish within 5s", loaderDone.await(1, TimeUnit.SECONDS));
        assertFalse("Loader encountered unexpected failure", loaderFailed.get());
        assertEquals(totalItems, uploaded.get());
        assertEquals(totalItems, staging.getSubmittedCount());
        assertEquals(totalItems, staging.getUploadedCount());
        assertEquals(0, staging.getCancelledCount());

        // Peak direct-buffer footprint is bounded to 1 primary sheet (~1.91 MiB) + 1 button (64 KiB),
        // never 13 cog sheets (25.6 MB) + 4 kb sheets (8.0 MB) simultaneously.
        assertEquals(expectedMaxPeak, staging.getPeakLiveBytes());
        assertEquals(expectedMaxPeak, staging.getTotalAllocatedBytes());
        assertTrue("Peak staging must stay under 2.2 MB", staging.getPeakLiveBytes() < 2_200_000L);

        // Once finished, all direct buffers are dropped
        assertEquals(0L, staging.getCurrentLiveBytes());
        assertTrue(XrLeakDiagnostics.auditRetainedFields(staging).isClean());
    }

    @Test
    public void panelArtStagingStopsEarlyAndDropsBuffersOnCancel() throws Exception {
        final PanelArtStaging staging = new PanelArtStaging();
        final int totalItems = 20;
        final AtomicInteger builtCount = new AtomicInteger();
        final CountDownLatch thirdSubmitted = new CountDownLatch(1);
        final CountDownLatch loaderDone = new CountDownLatch(1);

        Thread loader = new Thread(() -> {
            try {
                for (int i = 0; i < totalItems; i++) {
                    if (staging.isCancelled()) {
                        return;
                    }
                    ByteBuffer buf = staging.acquirePrimaryBuffer();
                    if (buf == null) {
                        return;
                    }
                    builtCount.incrementAndGet();
                    if (i == 2) {
                        // Signal that item #3 is about to park in submitAndWait
                        thirdSubmitted.countDown();
                    }
                    if (!staging.submitAndWait((primary, secondary) -> {
                        // simulated render-thread upload
                    })) {
                        return;
                    }
                }
            } finally {
                staging.finish();
                loaderDone.countDown();
            }
        }, "test-panel-cancel");
        loader.start();

        // Drain exactly 2 items on the simulated render thread
        int drained = 0;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (drained < 2 && System.nanoTime() < deadline) {
            if (staging.drainOne()) {
                drained++;
            } else {
                Thread.sleep(1);
            }
        }
        assertEquals(2, drained);
        assertTrue(thirdSubmitted.await(2, TimeUnit.SECONDS));
        // Wait briefly so loader parks inside submitAndWait for item #3
        Thread.sleep(20);

        // Cancel mid-stream as prepareForStop() does on a <1 s session
        staging.cancel();

        assertTrue("Cancelled loader must wake and exit promptly", loaderDone.await(2, TimeUnit.SECONDS));
        assertTrue(staging.isCancelled());
        assertEquals(2, staging.getUploadedCount());
        assertTrue("Loader must stop early instead of building all 20 sheets (built=" + builtCount.get() + ")",
                builtCount.get() <= 4);
        assertEquals("Staging buffers must be dropped immediately on cancel", 0L, staging.getCurrentLiveBytes());
        assertTrue(XrLeakDiagnostics.auditRetainedFields(staging).isClean());
    }

    @Test
    public void panelArtStagingCancelledBeforeFirstUseAllocatesZeroBytes() {
        PanelArtStaging staging = new PanelArtStaging();
        staging.cancel();
        assertNull(staging.acquirePrimaryBuffer());
        assertNull(staging.acquireSecondaryButtonBuffer());
        assertFalse(staging.submitAndWait((p, s) -> {}));
        assertEquals(0L, staging.getTotalAllocatedBytes());
        assertEquals(0L, staging.getPeakLiveBytes());
        assertEquals(0L, staging.getCurrentLiveBytes());
        assertTrue(XrLeakDiagnostics.auditRetainedFields(staging).isClean());
    }

    @Test
    public void transportBufferQueueReleaseDropsDirectBuffers() {
        TransportBufferQueue queue = new TransportBufferQueue(1024);
        ByteBuffer src = ByteBuffer.allocateDirect(1024);
        assertTrue(queue.post(src, 42));
        int[] tag = new int[1];
        assertNotNull(queue.pollForUpload(tag));
        assertEquals(42, tag[0]);

        XrLeakDiagnostics.AuditReport before = XrLeakDiagnostics.auditRetainedFields(queue);
        assertFalse("Unreleased queue holds two direct buffers", before.isClean());
        assertEquals(2048L, before.estimatedBytes);

        queue.release();
        assertTrue(queue.isReleased());
        assertFalse(queue.post(src, 43));
        assertNull(queue.pollForUpload(tag));

        XrLeakDiagnostics.AuditReport after = XrLeakDiagnostics.auditRetainedFields(queue);
        assertTrue("Released queue must retain zero buffers: " + after.retainedFields, after.isClean());
        assertEquals(0L, after.estimatedBytes);
    }

    @Test
    public void sessionGatePreventsConcurrentSessionsUntilOldDestroyCompletes() throws Exception {
        XrRenderer.SessionGate gate = new XrRenderer.SessionGate();
        XrRenderer first = new XrRenderer();
        XrRenderer second = new XrRenderer();

        assertTrue(gate.acquire(first, 100));
        assertEquals(first, gate.currentOwner());

        // Wrong owner cannot release the gate
        gate.release(second);
        assertEquals(first, gate.currentOwner());

        // Second session cannot enter while first still holds OpenXR instance
        assertFalse(gate.acquire(second, 50));

        // Second session waiting concurrently succeeds as soon as first releases after nativeDestroy
        CountDownLatch secondAcquired = new CountDownLatch(1);
        Thread waiter = new Thread(() -> {
            if (gate.acquire(second, 2000)) {
                secondAcquired.countDown();
            }
        });
        waiter.start();
        Thread.sleep(30);
        assertEquals(1, secondAcquired.getCount());

        gate.release(first);
        assertTrue("Waiting session must acquire gate after old session destroys instance",
                secondAcquired.await(2, TimeUnit.SECONDS));
        assertEquals(second, gate.currentOwner());

        gate.release(second);
        assertNull(gate.currentOwner());
        first.cleanup();
        second.cleanup();
    }

    @Test
    public void xrRendererCleanupDropsAllBuffersAndListeners() throws Exception {
        XrRenderer renderer = new XrRenderer();
        renderer.setInputListener(new XrRenderer.InputListener() {
            @Override public void onVrPointerMove(float u, float v) {}
            @Override public void onVrMouseMove(int dx, int dy) {}
            @Override public void onVrButton(int button, boolean down) {}
            @Override public void onVrScroll(int clicks) {}
            @Override public void onVrGamepadPlugged(boolean plugged) {}
            @Override public void onVrGamepadState(int b, int lt, int rt, int lx, int ly, int rx, int ry) {}
            @Override public void onVrKey(int code, int modifiers) {}
            @Override public void onVrModifiers(int modifiers) {}
            @Override public void onVrExit() {}
        });
        renderer.setSessionListener(new XrRenderer.SessionListener() {
            @Override public void onVrUnavailable(XrStartFailure failure) {}
            @Override public void onVrSessionEnded(String reason) {}
        });

        // Simulate parked splash buffer before teardown
        Field splashField = XrRenderer.class.getDeclaredField("pendingSplash");
        splashField.setAccessible(true);
        @SuppressWarnings("unchecked")
        AtomicReference<ByteBuffer> pendingSplash = (AtomicReference<ByteBuffer>) splashField.get(renderer);
        pendingSplash.set(ByteBuffer.allocateDirect(64 * 1024));

        XrLeakDiagnostics.AuditReport before = XrLeakDiagnostics.auditRetainedFields(renderer);
        assertFalse("Fresh XrRenderer holds 3 TransportBufferQueues + pendingSplash", before.isClean());
        assertTrue("Expected >12 MB before cleanup, got " + before.estimatedBytes,
                before.estimatedBytes > 12_000_000L);

        renderer.prepareForStop();
        renderer.cleanup();

        XrLeakDiagnostics.AuditReport after = XrLeakDiagnostics.auditRetainedFields(renderer);
        assertTrue("Cleaned-up XrRenderer must retain nothing large: " + after.retainedFields,
                after.isClean());
        assertEquals(0L, after.estimatedBytes);

        // Verify listener back-references were cleared
        Field inField = XrRenderer.class.getDeclaredField("inputListener");
        inField.setAccessible(true);
        assertNull(inField.get(renderer));
        Field sessField = XrRenderer.class.getDeclaredField("sessionListener");
        sessField.setAccessible(true);
        assertNull(sessField.get(renderer));
    }

    @Test
    public void leakDiagnosticsFormatLineReportsAllFields() {
        String line = XrLeakDiagnostics.formatDiagnosticLine(
                10, 10, 3,
                42L * 1024L * 1024L,
                256L * 1024L * 1024L,
                0, 0L);
        assertTrue(line.contains("created=10"));
        assertTrue(line.contains("destroyed=10"));
        assertTrue(line.contains("survivingDestroyed=3"));
        assertTrue(line.contains("heapUsedMB=42.0"));
        assertTrue(line.contains("heapMaxMB=256.0"));
        assertTrue(line.contains("survivingRetainedFields=0"));
        assertTrue(line.contains("survivingRetainedKB=0"));
    }
}
