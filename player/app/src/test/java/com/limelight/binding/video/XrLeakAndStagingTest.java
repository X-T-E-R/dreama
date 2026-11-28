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
 * Pure-JVM unit tests for panel-art streaming peak memory, budgeted batch draining & early
 * cancellation, {@link TransportBufferQueue#release()}, {@link XrRenderer.SessionGate} refusal
 * and recovery, {@link MidasDepthSource} early cancellation, and {@link XrLeakDiagnostics}
 * retention auditing.
 */
public class XrLeakAndStagingTest {

    @Test
    public void panelArtStagingStreamsFullSetWithBoundedReusableSlots() throws Exception {
        final PanelArtStaging staging = new PanelArtStaging();
        // Full art pipeline item count: picker grid + env btn + hand hint + 13 cog sheets
        // + cog btn + 4 switch button pairs + 4 kb sheets + kb meta + 3 exit sheets + exit btn = 29
        final int totalItems = 1 + 1 + 1 + COG_ART_COUNT + 1 + 4 + KB_STATE_COUNT + 1 + EXIT_ART_COUNT + 1;
        final long expectedMaxPeak = (long) staging.getSlotCount()
                * (PanelArtStaging.PRIMARY_BUFFER_BYTES + PanelArtStaging.BUTTON_BUFFER_BYTES);
        final AtomicInteger uploaded = new AtomicInteger();
        final AtomicBoolean loaderFailed = new AtomicBoolean();
        final CountDownLatch loaderDone = new CountDownLatch(1);

        Thread loader = new Thread(() -> {
            try {
                for (int i = 0; i < totalItems; i++) {
                    PanelArtStaging.Slot slot = staging.acquireSlot();
                    assertNotNull(slot);
                    ByteBuffer primary = staging.acquirePrimaryBuffer(slot);
                    assertNotNull(primary);
                    assertEquals(PanelArtStaging.PRIMARY_BUFFER_BYTES, primary.capacity());
                    primary.put(0, (byte) (i & 0xFF));

                    // Four switch button pairs also touch the secondary 64 KB buffer
                    final boolean needsSecondary = (i >= 17 && i < 21);
                    if (needsSecondary) {
                        ByteBuffer secondary = staging.acquireSecondaryButtonBuffer(slot);
                        assertNotNull(secondary);
                        assertEquals(PanelArtStaging.BUTTON_BUFFER_BYTES, secondary.capacity());
                        secondary.put(0, (byte) ((i + 1) & 0xFF));
                    }

                    final int expectedTag = i & 0xFF;
                    boolean ok = staging.submit(slot, (buf, btn) -> {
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

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while ((loaderDone.getCount() > 0 || staging.hasPending()) && System.nanoTime() < deadline) {
            if (staging.drainWithinBudget(XrRenderer.ART_DRAIN_BUDGET_ACTIVE_NS) == 0) {
                Thread.sleep(1);
            }
        }
        assertTrue("Loader thread must finish within 10s", loaderDone.await(10, TimeUnit.SECONDS));
        while (staging.hasPending()) {
            staging.drainOne();
        }
        assertFalse("Loader encountered unexpected failure", loaderFailed.get());
        assertEquals(totalItems, uploaded.get());
        assertEquals(totalItems, staging.getSubmittedCount());
        assertEquals(totalItems, staging.getUploadedCount());
        assertEquals(0, staging.getCancelledCount());

        // Peak direct-buffer footprint is bounded to DEFAULT_SLOT_COUNT (2) primary+button slots
        // (~3.95 MiB total), never 13 cog sheets (25.6 MB) + 4 kb sheets (8.0 MB) simultaneously.
        assertTrue("Peak staging (" + staging.getPeakLiveBytes() + ") must not exceed " + expectedMaxPeak,
                staging.getPeakLiveBytes() <= expectedMaxPeak);
        assertTrue("Peak staging must stay under 4.5 MB", staging.getPeakLiveBytes() < 4_500_000L);
        // And the slots' buffers are made once each and reused for every sheet after, so all the
        // set ever allocated is the same bound: a buffer made per sheet would be 29 of them
        assertTrue("Total staging allocated (" + staging.getTotalAllocatedBytes()
                        + ") must not exceed " + expectedMaxPeak,
                staging.getTotalAllocatedBytes() <= expectedMaxPeak);
        assertTrue("At least one sheet and one button buffer were made",
                staging.getTotalAllocatedBytes()
                        >= PanelArtStaging.PRIMARY_BUFFER_BYTES + PanelArtStaging.BUTTON_BUFFER_BYTES);

        // Once finished and fully drained, all direct buffers are dropped
        assertEquals(0L, staging.getCurrentLiveBytes());
        assertTrue(XrLeakDiagnostics.auditRetainedFields(staging).isClean());
    }

    @Test
    public void panelArtStagingDrainsMultipleQueuedItemsInsideBudget() {
        PanelArtStaging staging = new PanelArtStaging(2, 1024, 256);
        AtomicInteger uploaded = new AtomicInteger();

        PanelArtStaging.Slot s0 = staging.acquireSlot();
        assertNotNull(s0);
        staging.acquirePrimaryBuffer(s0).put(0, (byte) 1);
        assertTrue(staging.submit(s0, (p, b) -> {
            assertEquals((byte) 1, p.get(0));
            uploaded.incrementAndGet();
        }));

        PanelArtStaging.Slot s1 = staging.acquireSlot();
        assertNotNull(s1);
        staging.acquirePrimaryBuffer(s1).put(0, (byte) 2);
        assertTrue(staging.submit(s1, (p, b) -> {
            assertEquals((byte) 2, p.get(0));
            uploaded.incrementAndGet();
        }));

        // Both queued slots drain in a single budgeted call without waiting for a second frame
        int drained = staging.drainWithinBudget(XrRenderer.ART_DRAIN_BUDGET_ACTIVE_NS);
        assertEquals(2, drained);
        assertEquals(2, uploaded.get());

        // With a 0 ns budget, drainWithinBudget still makes forward progress (drains exactly 1)
        s0 = staging.acquireSlot();
        s1 = staging.acquireSlot();
        assertTrue(staging.submit(s0, (p, b) -> uploaded.incrementAndGet()));
        assertTrue(staging.submit(s1, (p, b) -> uploaded.incrementAndGet()));
        assertEquals(1, staging.drainWithinBudget(0L));
        assertTrue(staging.hasPending());
        assertEquals(1, staging.drainWithinBudget(0L));
        assertFalse(staging.hasPending());

        staging.finish();
        assertEquals(0L, staging.getCurrentLiveBytes());
        assertTrue(XrLeakDiagnostics.auditRetainedFields(staging).isClean());
    }

    @Test
    public void panelArtStagingStopsEarlyAndDropsBuffersOnCancel() throws Exception {
        final PanelArtStaging staging = new PanelArtStaging();
        final int totalItems = 20;
        final AtomicInteger builtCount = new AtomicInteger();
        final CountDownLatch slotsFilled = new CountDownLatch(1);
        final CountDownLatch loaderDone = new CountDownLatch(1);

        Thread loader = new Thread(() -> {
            try {
                for (int i = 0; i < totalItems; i++) {
                    if (staging.isCancelled()) {
                        return;
                    }
                    PanelArtStaging.Slot slot = staging.acquireSlot();
                    if (slot == null) {
                        return;
                    }
                    ByteBuffer buf = staging.acquirePrimaryBuffer(slot);
                    if (buf == null) {
                        staging.abortSlot(slot);
                        return;
                    }
                    builtCount.incrementAndGet();
                    if (!staging.submit(slot, (primary, secondary) -> {
                        // simulated render-thread upload
                    })) {
                        return;
                    }
                    if (i == 3) {
                        // Two drained + two queued -> next acquireSlot() will block
                        slotsFilled.countDown();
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
        assertTrue(slotsFilled.await(5, TimeUnit.SECONDS));
        // Wait briefly so loader parks inside acquireSlot() for item #5
        Thread.sleep(20);

        // Cancel mid-stream as prepareForStop() does on a <1 s session
        staging.cancel();

        assertTrue("Cancelled loader must wake and exit promptly", loaderDone.await(5, TimeUnit.SECONDS));
        assertTrue(staging.isCancelled());
        assertEquals(2, staging.getUploadedCount());
        assertTrue("Loader must stop early instead of building all 20 sheets (built=" + builtCount.get() + ")",
                builtCount.get() <= 5);
        assertEquals("Staging buffers must be dropped immediately on cancel", 0L, staging.getCurrentLiveBytes());
        assertTrue(XrLeakDiagnostics.auditRetainedFields(staging).isClean());
    }

    @Test
    public void panelArtStagingCancelledBeforeFirstUseAllocatesZeroBytes() {
        PanelArtStaging staging = new PanelArtStaging();
        staging.cancel();
        assertNull(staging.acquireSlot());
        assertFalse(staging.submit(null, (p, s) -> {}));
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
                secondAcquired.await(5, TimeUnit.SECONDS));
        assertEquals(second, gate.currentOwner());

        gate.release(second);
        assertNull(gate.currentOwner());
        first.cleanup();
        second.cleanup();
    }

    @Test
    public void midasDepthSourceCancelCheckAbortsInitializeImmediately() {
        MidasDepthSource.Route route = MidasDepthSource.ZIPDEPTH.route(true, true);
        MidasDepthSource source = new MidasDepthSource(route);
        source.setCancelCheck(() -> true);

        int pixels = route.size.pixels();
        ByteBuffer[] inputs = new ByteBuffer[] {
                ByteBuffer.allocateDirect(pixels * 3 * 4),
                ByteBuffer.allocateDirect(pixels * 3 * 4)
        };
        ByteBuffer[] outputs = new ByteBuffer[] {
                ByteBuffer.allocateDirect(pixels * 4),
                ByteBuffer.allocateDirect(pixels * 4)
        };
        // Passing null context proves initialize() bails out at the cancel check before touching assets
        assertFalse(source.initialize(null, inputs, outputs));
        source.release();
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
    public void leakDiagnosticsFormatLineReportsJavaAndNativeHeapsAccurately() {
        String line = XrLeakDiagnostics.formatDiagnosticLine(
                10, 10, 3,
                42L * 1024L * 1024L,
                256L * 1024L * 1024L,
                18L * 1024L * 1024L + 512L * 1024L,
                0, 0L, 1);
        assertTrue(line.contains("created=10"));
        assertTrue(line.contains("destroyed=10"));
        assertTrue(line.contains("survivingDestroyed=3"));
        assertTrue(line.contains("javaHeapUsedMB=42.0"));
        assertTrue(line.contains("javaHeapMaxMB=256.0"));
        assertTrue(line.contains("nativeHeapAllocMB=18.5"));
        assertTrue(line.contains("survivingAppFlaggedFields=0"));
        assertTrue(line.contains("survivingAppBufferKB=0"));
        assertTrue(line.contains("orphanedXrCtx=1"));
        assertFalse(line.contains("survivingRetainedKB"));
    }
}
