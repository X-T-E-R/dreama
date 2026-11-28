package com.limelight.binding.video;

import android.content.Context;
import android.graphics.Bitmap;

import com.limelight.R;
import com.limelight.preferences.PreferenceConfiguration;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Robolectric tests for:
 * - {@link XrPanels#copyToBuffer(Bitmap, ByteBuffer)} failing loudly when staging is undersized.
 * - {@link XrRenderer#buildPanelArt} delivering every panel kind (splash, picker, env button,
 *   hand hint, 13 cog tabs, cog button, 4 switch button pairs, 4 keyboard sheets + meta,
 *   3 exit sheets + exit button with markComplete) exactly once per session through
 *   {@link PanelArtStaging}.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class PanelArtDeliveryAndCopyTest {

    @Test
    public void copyToBufferThrowsWhenStagingIsTooSmall() {
        Bitmap bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888);
        try {
            int needed = 16 * 16 * 4;
            ByteBuffer tooSmall = ByteBuffer.allocateDirect(needed - 1);
            try {
                XrPanels.copyToBuffer(bmp, tooSmall);
                fail("Expected IllegalArgumentException when staging buffer is smaller than bitmap");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("too small"));
            }

            // Exact-size staging buffer is reused in-place
            ByteBuffer exact = ByteBuffer.allocateDirect(needed);
            ByteBuffer reused = XrPanels.copyToBuffer(bmp, exact);
            assertSame(exact, reused);
            assertEquals(needed, reused.remaining());

            // Oversized staging buffer is reused in-place with limit trimmed to needed
            ByteBuffer larger = ByteBuffer.allocateDirect(needed * 2);
            ByteBuffer reusedLarge = XrPanels.copyToBuffer(bmp, larger);
            assertSame(larger, reusedLarge);
            assertEquals(needed, reusedLarge.remaining());

            // Null staging allocates a new direct buffer of exact size
            ByteBuffer allocated = XrPanels.copyToBuffer(bmp, null);
            assertNotNull(allocated);
            assertTrue(allocated.isDirect());
            assertEquals(needed, allocated.remaining());
        } finally {
            bmp.recycle();
        }
    }

    @Test
    public void buildPanelArtDeliversEveryPanelKindExactlyOnceThroughStaging() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        PreferenceConfiguration prefs = PreferenceConfiguration.readPreferences(app);
        prefs.vrDepthMode = DEPTH_MODE_MODEL;

        XrPanels panels = new XrPanels(app, prefs.vrGamepadToggle, true, "TestHost", prefs);

        // 1. Splash sheet (built before the frame loop starts)
        ByteBuffer splash = panels.buildSplash();
        assertNotNull(splash);
        assertEquals(SPLASH_TEX_W * SPLASH_TEX_H * 4, splash.remaining());

        // 2. Full streamed panel art set through PanelArtStaging
        RecordingSink sink = new RecordingSink();
        runPanelArtSession(panels, prefs, true, true, true, sink);

        assertEquals(1, sink.pickerGridCount.get());
        assertEquals(ENV_CELL_COUNT, sink.pickerCellCount.get());
        assertEquals(1, sink.envButtonCount.get());
        assertEquals(1, sink.handHintCount.get());

        // All 13 cog tabs delivered exactly once each
        assertEquals(COG_ART_COUNT, sink.cogSheetCounts.size());
        for (int art = 0; art < COG_ART_COUNT; art++) {
            assertEquals("cog sheet " + art + " must be delivered exactly once",
                    Integer.valueOf(1), sink.cogSheetCounts.get(art));
        }
        assertEquals(1, sink.cogButtonCount.get());

        // All 4 switch button pairs delivered exactly once each
        assertEquals(1, sink.stereoButtonsCount.get());
        assertEquals(1, sink.rayButtonsCount.get());
        assertEquals(1, sink.aimButtonsCount.get());
        assertEquals(1, sink.padButtonsCount.get());

        // All 4 keyboard sheets + metadata delivered exactly once each
        assertEquals(KB_STATE_COUNT, sink.kbSheetCounts.size());
        for (int state = 0; state < KB_STATE_COUNT; state++) {
            assertEquals("keyboard sheet " + state + " must be delivered exactly once",
                    Integer.valueOf(1), sink.kbSheetCounts.get(state));
        }
        assertEquals(1, sink.kbMetaCount.get());
        assertTrue(sink.kbKeyRectsLen.get() > 0);
        assertEquals(KB_STATE_COUNT, sink.kbKeyCodesStates.get());

        // All 3 exit sheets + exit button with markComplete=true delivered exactly once each
        assertEquals(EXIT_ART_COUNT, sink.exitSheetCounts.size());
        for (int zone = 0; zone < EXIT_ART_COUNT; zone++) {
            assertEquals("exit sheet " + zone + " must be delivered exactly once",
                    Integer.valueOf(1), sink.exitSheetCounts.get(zone));
        }
        assertEquals(1, sink.exitButtonCount.get());
        assertTrue("Final exit button upload must mark panel art complete", sink.exitMarkComplete.get());
        assertCompletionSignalledLast(sink);
    }

    @Test
    public void buildPanelArtOmitsOptionalHintAndStereoWhenDisabled() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        PreferenceConfiguration prefs = PreferenceConfiguration.readPreferences(app);
        prefs.vrDepthMode = DEPTH_MODE_OFF;

        XrPanels panels = new XrPanels(app, prefs.vrGamepadToggle, false, null, prefs);
        RecordingSink sink = new RecordingSink();
        runPanelArtSession(panels, prefs, false, false, false, sink);

        assertEquals(1, sink.pickerGridCount.get());
        assertEquals(1, sink.envButtonCount.get());
        assertEquals(0, sink.handHintCount.get());
        assertEquals(0, sink.stereoButtonsCount.get());
        assertEquals(COG_ART_COUNT, sink.cogSheetCounts.size());
        assertEquals(KB_STATE_COUNT, sink.kbSheetCounts.size());
        assertEquals(EXIT_ART_COUNT, sink.exitSheetCounts.size());
        assertEquals(1, sink.exitButtonCount.get());
        assertTrue(sink.exitMarkComplete.get());
        assertCompletionSignalledLast(sink);
    }

    // The splash stops waiting on the panels at the delivery that marks them complete, so
    // that has to be the last one: anything after it would be art the splash lifted without
    private static void assertCompletionSignalledLast(RecordingSink sink) {
        assertTrue("Something must have been delivered", sink.deliveries.get() > 1);
        assertEquals("Completion must be signalled by the last delivery",
                sink.deliveries.get(), sink.completeAtDelivery.get());
        assertEquals("Nothing may be delivered after completion",
                0, sink.deliveredAfterComplete.get());
    }

    @Test
    public void sessionGateTimeoutRefusesWithSessionBusyAndRecoversAfterRelease() {
        Context app = RuntimeEnvironment.getApplication();
        XrRenderer.SessionGate gate = new XrRenderer.SessionGate();
        XrRenderer first = new XrRenderer();
        XrRenderer refused = new XrRenderer();
        XrRenderer recovered = new XrRenderer();

        assertTrue(first.acquireSessionGateOrFail(gate, 100L, app));
        assertEquals(first, gate.currentOwner());

        // Refusal while first still holds the gate: exercises FileLog.event, keepStartFailure, and cleanup
        assertFalse(refused.acquireSessionGateOrFail(gate, 60L, app));
        XrStartFailure failure = refused.getStartFailure();
        assertNotNull(failure);
        assertEquals("session_busy", failure.step);
        assertTrue(failure.isSessionBusy());
        assertEquals(R.string.vr_fail_session_busy, failure.reasonRes());
        assertNull(failure.reasonArg());
        assertEquals("Refused start must not disturb active gate owner", first, gate.currentOwner());
        assertTrue("Refused renderer must clean up all its buffers",
                XrLeakDiagnostics.auditRetainedFields(refused).isClean());

        // Recovery once first finishes nativeDestroy and releases the gate
        gate.release(first);
        assertNull(gate.currentOwner());
        assertTrue("New session must succeed after gate release",
                recovered.acquireSessionGateOrFail(gate, 500L, app));
        assertEquals(recovered, gate.currentOwner());
        assertNull(recovered.getStartFailure());

        gate.release(recovered);
        first.cleanup();
        recovered.cleanup();
    }

    private static void runPanelArtSession(XrPanels panels, PreferenceConfiguration prefs,
                                           boolean handHint, boolean curveOk, boolean stereoOk,
                                           RecordingSink sink) throws Exception {
        XrRenderer renderer = new XrRenderer();
        PanelArtStaging staging = new PanelArtStaging();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch loaderDone = new CountDownLatch(1);

        Thread loader = new Thread(() -> {
            try {
                renderer.buildPanelArt(panels, prefs, handHint, curveOk, stereoOk, staging, sink);
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                staging.finish();
                loaderDone.countDown();
            }
        }, "test-build-panel-art");
        loader.start();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while ((loaderDone.getCount() > 0 || staging.hasPending()) && System.nanoTime() < deadline) {
            if (staging.drainWithinBudget(XrRenderer.ART_DRAIN_BUDGET_ACTIVE_NS) == 0) {
                Thread.sleep(1);
            }
        }
        assertTrue("Panel art loader must finish within 15s", loaderDone.await(15, TimeUnit.SECONDS));
        while (staging.hasPending()) {
            staging.drainOne();
        }
        if (failure.get() != null) {
            throw new AssertionError("buildPanelArt threw unexpectedly", failure.get());
        }

        long maxExpectedPeak = (long) staging.getSlotCount()
                * (PanelArtStaging.PRIMARY_BUFFER_BYTES + PanelArtStaging.BUTTON_BUFFER_BYTES);
        assertTrue("Peak staging (" + staging.getPeakLiveBytes() + ") must stay bounded <= " + maxExpectedPeak,
                staging.getPeakLiveBytes() <= maxExpectedPeak);
        assertEquals("Staging buffers must be dropped once finished & drained",
                0L, staging.getCurrentLiveBytes());
        assertTrue(XrLeakDiagnostics.auditRetainedFields(staging).isClean());
        renderer.cleanup();
    }

    private static final class RecordingSink implements XrRenderer.PanelArtSink {
        final AtomicInteger pickerGridCount = new AtomicInteger();
        final AtomicInteger pickerCellCount = new AtomicInteger();
        final AtomicInteger envButtonCount = new AtomicInteger();
        final AtomicInteger handHintCount = new AtomicInteger();
        final Map<Integer, Integer> cogSheetCounts = new HashMap<>();
        final AtomicInteger cogButtonCount = new AtomicInteger();
        final AtomicInteger stereoButtonsCount = new AtomicInteger();
        final AtomicInteger rayButtonsCount = new AtomicInteger();
        final AtomicInteger aimButtonsCount = new AtomicInteger();
        final AtomicInteger padButtonsCount = new AtomicInteger();
        final Map<Integer, Integer> kbSheetCounts = new HashMap<>();
        final AtomicInteger kbMetaCount = new AtomicInteger();
        final AtomicInteger kbKeyRectsLen = new AtomicInteger();
        final AtomicInteger kbKeyCodesStates = new AtomicInteger();
        final Map<Integer, Integer> exitSheetCounts = new HashMap<>();
        final AtomicInteger exitButtonCount = new AtomicInteger();
        final AtomicBoolean exitMarkComplete = new AtomicBoolean();
        // Every delivery in the order the render thread made them, and which one marked the art
        // complete, which the splash takes as everything having arrived
        final AtomicInteger deliveries = new AtomicInteger();
        final AtomicInteger completeAtDelivery = new AtomicInteger(-1);
        final AtomicInteger deliveredAfterComplete = new AtomicInteger();

        private void delivered() {
            deliveries.incrementAndGet();
            if (exitMarkComplete.get()) {
                deliveredAfterComplete.incrementAndGet();
            }
        }

        @Override
        public void uploadPickerGrid(ByteBuffer grid, int cellCount) {
            delivered();
            assertNotNull(grid);
            assertEquals(PICKER_TEX_W * PICKER_TEX_H * 4, grid.remaining());
            pickerGridCount.incrementAndGet();
            pickerCellCount.set(cellCount);
        }

        @Override
        public void uploadEnvButton(ByteBuffer button, int cellCount) {
            delivered();
            assertNotNull(button);
            assertEquals(BUTTON_TEX * BUTTON_TEX * 4, button.remaining());
            envButtonCount.incrementAndGet();
        }

        @Override
        public void uploadHandHint(ByteBuffer pixels) {
            delivered();
            assertNotNull(pixels);
            assertEquals(HINT_TEX_W * HINT_TEX_H * 4, pixels.remaining());
            handHintCount.incrementAndGet();
        }

        @Override
        public void uploadCogSheet(int art, ByteBuffer sheet) {
            delivered();
            assertNotNull(sheet);
            assertEquals(COG_TEX_W * COG_TEX_H * 4, sheet.remaining());
            cogSheetCounts.merge(art, 1, Integer::sum);
        }

        @Override
        public void uploadCogButton(ByteBuffer button) {
            delivered();
            assertNotNull(button);
            assertEquals(BUTTON_TEX * BUTTON_TEX * 4, button.remaining());
            cogButtonCount.incrementAndGet();
        }

        @Override
        public void uploadStereoButtons(ByteBuffer off, ByteBuffer on) {
            delivered();
            assertNotNull(off);
            assertNotNull(on);
            assertEquals(BUTTON_TEX * BUTTON_TEX * 4, off.remaining());
            assertEquals(BUTTON_TEX * BUTTON_TEX * 4, on.remaining());
            stereoButtonsCount.incrementAndGet();
        }

        @Override
        public void uploadRayButtons(ByteBuffer off, ByteBuffer on) {
            delivered();
            assertNotNull(off);
            assertNotNull(on);
            assertEquals(BUTTON_TEX * BUTTON_TEX * 4, off.remaining());
            assertEquals(BUTTON_TEX * BUTTON_TEX * 4, on.remaining());
            rayButtonsCount.incrementAndGet();
        }

        @Override
        public void uploadAimButtons(ByteBuffer off, ByteBuffer on) {
            delivered();
            assertNotNull(off);
            assertNotNull(on);
            assertEquals(BUTTON_TEX * BUTTON_TEX * 4, off.remaining());
            assertEquals(BUTTON_TEX * BUTTON_TEX * 4, on.remaining());
            aimButtonsCount.incrementAndGet();
        }

        @Override
        public void uploadPadButtons(ByteBuffer off, ByteBuffer on) {
            delivered();
            assertNotNull(off);
            assertNotNull(on);
            assertEquals(BUTTON_TEX * BUTTON_TEX * 4, off.remaining());
            assertEquals(BUTTON_TEX * BUTTON_TEX * 4, on.remaining());
            padButtonsCount.incrementAndGet();
        }

        @Override
        public void uploadKeyboardSheet(int state, ByteBuffer sheet) {
            delivered();
            assertNotNull(sheet);
            assertEquals(KB_TEX_W * KB_TEX_H * 4, sheet.remaining());
            kbSheetCounts.merge(state, 1, Integer::sum);
        }

        @Override
        public void uploadKeyboardMeta(ByteBuffer button, float[] keyRects, int[][] keyCodes) {
            delivered();
            assertNotNull(button);
            assertEquals(BUTTON_TEX * BUTTON_TEX * 4, button.remaining());
            assertNotNull(keyRects);
            assertNotNull(keyCodes);
            kbMetaCount.incrementAndGet();
            kbKeyRectsLen.set(keyRects.length);
            kbKeyCodesStates.set(keyCodes.length);
        }

        @Override
        public void uploadExitSheet(int zone, ByteBuffer sheet) {
            delivered();
            assertNotNull(sheet);
            assertEquals(EXIT_TEX_W * EXIT_TEX_H * 4, sheet.remaining());
            exitSheetCounts.merge(zone, 1, Integer::sum);
        }

        @Override
        public void uploadExitButton(ByteBuffer button, boolean markComplete) {
            delivered();
            assertNotNull(button);
            assertEquals(BUTTON_TEX * BUTTON_TEX * 4, button.remaining());
            exitButtonCount.incrementAndGet();
            if (markComplete) {
                completeAtDelivery.set(deliveries.get());
            }
            exitMarkComplete.set(markComplete);
        }
    }
}
