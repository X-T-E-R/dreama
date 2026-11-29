package com.limelight.binding.video;

import android.content.Context;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

/**
 * The depth model's start stopped by a cancel at the points past the first one
 * that the JVM can reach: after the staging is checked and before the model is
 * read, and after the model is read and before an interpreter is built. The one
 * before anything is in {@link XrLeakAndStagingTest}; past these the build needs
 * the TFLite runtime, which only the headset has. Robolectric, since the start
 * reads the clock through SystemClock before the second check.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class MidasCancelPointsTest {

    private static MidasDepthSource.Route route() {
        return MidasDepthSource.ZIPDEPTH.route(true, true);
    }

    private static ByteBuffer[] inputs(MidasDepthSource.Route route) {
        int pixels = route.size.pixels();
        return new ByteBuffer[] {
                ByteBuffer.allocateDirect(pixels * 3 * 4),
                ByteBuffer.allocateDirect(pixels * 3 * 4)
        };
    }

    private static ByteBuffer[] outputs(MidasDepthSource.Route route) {
        int pixels = route.size.pixels();
        return new ByteBuffer[] {
                ByteBuffer.allocateDirect(pixels * 4),
                ByteBuffer.allocateDirect(pixels * 4)
        };
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = MidasDepthSource.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    @Test
    public void aCancelAfterTheStagingIsCheckedStopsBeforeTheModelIsRead() throws Exception {
        MidasDepthSource.Route route = route();
        MidasDepthSource source = new MidasDepthSource(route);
        AtomicInteger asked = new AtomicInteger();
        // Not yet at the first look, cancelled by the second
        source.setCancelCheck(() -> asked.incrementAndGet() >= 2);
        // No context: reading the model with it would throw, so returning false
        // here is the second check stopping the start before the read
        assertFalse(source.initialize(null, inputs(route), outputs(route)));
        assertEquals(2, asked.get());
        assertNull(field(source, "model"));
        assertNull(field(source, "interpreter"));
        source.release();
    }

    @Test
    public void aCancelAfterTheModelIsReadStopsBeforeAnInterpreterIsBuilt() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        MidasDepthSource.Route route = route();
        MidasDepthSource source = new MidasDepthSource(route);
        AtomicInteger asked = new AtomicInteger();
        source.setCancelCheck(() -> asked.incrementAndGet() >= 3);
        assertFalse(source.initialize(app, inputs(route), outputs(route)));
        // A third look means the model was read: a read that failed returns
        // before it
        assertEquals(3, asked.get());
        assertNull("no interpreter is built once cancelled", field(source, "interpreter"));
        source.release();
    }
}
