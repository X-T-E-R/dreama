package com.limelight.binding.video;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.view.Surface;
import android.view.SurfaceHolder;

import com.limelight.GameXR;
import com.limelight.R;
import com.limelight.preferences.PreferenceConfiguration;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * The teardown follow-ups that can be driven on the JVM: a depth worker whose thread cannot be
 * built or started gives its count on the context back; a renderer refuses a second start, which
 * is what lets the depth workers read nativeCtx; an environment loader that failed is taken once,
 * with one notice; and a VR decoder being stopped hands back no surface.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class XrTeardownFollowUpsTest {

    private static Object field(Object target, String name) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object call(Object target, String name, Class<?>[] types, Object... args)
            throws Exception {
        Method m = target.getClass().getDeclaredMethod(name, types);
        m.setAccessible(true);
        try {
            return m.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw (Error) cause;
        }
    }

    // ---- item 5: a worker that never starts gives its count back ----

    private static final class CountingFree implements DepthCtxOrphan.Native {
        final AtomicInteger frees = new AtomicInteger();

        @Override
        public void freeOrphan(long ctx) {
            frees.incrementAndGet();
        }
    }

    private static MidasDepthSource.Route route() {
        return new MidasDepthSource.Route("test.tflite", new DepthSize(256, 256), false, 1);
    }

    private static void startDepthThread(XrRenderer renderer) throws Exception {
        call(renderer, "startDepthThread",
                new Class<?>[] { Context.class, MidasDepthSource.Spec.class,
                        MidasDepthSource.Route.class },
                null, null, route());
    }

    private static void startDepthStage(XrRenderer renderer, DepthCtxOrphan owner)
            throws Exception {
        call(renderer, "startDepthStage",
                new Class<?>[] { DepthCtxOrphan.class, DepthSource.class, boolean.class },
                owner, null, false);
    }

    private static void assertGivenBack(DepthCtxOrphan owner, CountingFree free) {
        assertEquals("the failed worker is no longer counted", 0, owner.holders());
        // So the render thread's teardown still finds no worker and destroys the context in full
        assertTrue(owner.tryClose());
        assertFalse(owner.isFreed());
        assertEquals("nothing freed it behind the full destroy", 0, free.frees.get());
    }

    @Test
    public void aDepthThreadThatCannotBeBuiltGivesItsCountBack() throws Exception {
        XrRenderer renderer = new XrRenderer();
        CountingFree free = new CountingFree();
        DepthCtxOrphan owner = new DepthCtxOrphan(0x1234L, free);
        setField(renderer, "depthCtxOwner", owner);
        renderer.depthWorkerFactory = body -> {
            throw new OutOfMemoryError("pthread_create (1040KB stack) failed");
        };
        startDepthThread(renderer);
        assertNull(field(renderer, "depthThread"));
        assertGivenBack(owner, free);
    }

    @Test
    public void aDepthThreadThatCannotBeStartedGivesItsCountBack() throws Exception {
        XrRenderer renderer = new XrRenderer();
        CountingFree free = new CountingFree();
        DepthCtxOrphan owner = new DepthCtxOrphan(0x1234L, free);
        setField(renderer, "depthCtxOwner", owner);
        renderer.depthWorkerFactory = body -> new Thread(body) {
            @Override
            public synchronized void start() {
                throw new IllegalThreadStateException("no start");
            }
        };
        startDepthThread(renderer);
        assertNull(field(renderer, "depthThread"));
        assertGivenBack(owner, free);
    }

    @Test
    public void aDepthStageThatCannotBeBuiltGivesItsCountBack() throws Exception {
        XrRenderer renderer = new XrRenderer();
        CountingFree free = new CountingFree();
        DepthCtxOrphan owner = new DepthCtxOrphan(0x1234L, free);
        // The depth thread's own count, which the stage's register rides on
        assertTrue(owner.register());
        renderer.depthWorkerFactory = body -> {
            throw new OutOfMemoryError("pthread_create failed");
        };
        startDepthStage(renderer, owner);
        assertNull(field(renderer, "depthStageThread"));
        assertEquals("only the depth thread's count is left", 1, owner.holders());
        owner.abandon();
        assertGivenBack(owner, free);
    }

    @Test
    public void aDepthWorkerThatStartsIsCountedUntilItLeaves() throws Exception {
        XrRenderer renderer = new XrRenderer();
        CountingFree free = new CountingFree();
        DepthCtxOrphan owner = new DepthCtxOrphan(0x1234L, free);
        assertTrue(owner.register());
        // Built but never run, so the count it took stays until it would leave
        renderer.depthWorkerFactory = body -> new Thread(() -> { });
        startDepthStage(renderer, owner);
        Thread stage = (Thread) field(renderer, "depthStageThread");
        assertEquals("Video - XR Depth stage", stage.getName());
        stage.join(5_000L);
        assertEquals(2, owner.holders());
    }

    // ---- item 3: one start per renderer ----

    @Test
    public void aSecondStartIsRefused() throws Exception {
        XrRenderer renderer = new XrRenderer();
        try {
            renderer.start(null, 1920, 1080, null);
        } catch (Throwable expected) {
            // No native library or activity here; the first call still claims the start
        }
        try {
            renderer.start(null, 1920, 1080, null);
            fail("a second start must be refused");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("start called twice"));
        }
        renderer.cleanup();
    }

    // ---- item 2: the environment loader's failure, taken once ----

    @Test
    public void anEnvironmentLoaderFailureIsTakenOnceWithOneNotice() throws Exception {
        XrRenderer renderer = new XrRenderer();
        Context app = RuntimeEnvironment.getApplication();
        setField(renderer, "prefsContext", app);
        PanelArtStaging staging = new PanelArtStaging();
        assertFalse("nothing failed yet", renderer.takeEnvironmentLoaderFailure());

        renderer.runEnvironmentLoader(staging, () -> {
            throw new IllegalStateException("picker sheet would not draw");
        });
        assertTrue(staging.isCancelled());

        Queue<?> notices = (Queue<?>) field(renderer, "pendingNotices");
        notices.clear();
        assertTrue(renderer.takeEnvironmentLoaderFailure());
        assertEquals(1, notices.size());
        Object notice = notices.peek();
        assertEquals(app.getString(R.string.vr_toast_panels_failed), field(notice, "text"));
        assertEquals("部分界面没有加载出来，退出后重新进入可以恢复",
                app.getString(R.string.vr_toast_panels_failed));
        // Once a session: the next frames take nothing and say nothing more
        assertFalse(renderer.takeEnvironmentLoaderFailure());
        assertFalse(renderer.takeEnvironmentLoaderFailure());
        assertEquals(1, notices.size());
        renderer.cleanup();
    }

    @Test
    public void anEnvironmentLoaderThatFinishesLeavesNothingToTake() throws Exception {
        XrRenderer renderer = new XrRenderer();
        setField(renderer, "prefsContext", RuntimeEnvironment.getApplication());
        PanelArtStaging staging = new PanelArtStaging();
        renderer.runEnvironmentLoader(staging, () -> { });
        assertFalse(renderer.takeEnvironmentLoaderFailure());
        assertTrue(((Queue<?>) field(renderer, "pendingNotices")).isEmpty());
        renderer.cleanup();
    }

    @Test
    public void aRoomLoaderFailureIsOnlyLogged() throws Exception {
        XrRenderer renderer = new XrRenderer();
        Context app = RuntimeEnvironment.getApplication();
        setField(renderer, "prefsContext", app);
        Context broken = new android.content.ContextWrapper(app) {
            @Override
            public android.content.res.AssetManager getAssets() {
                throw new IllegalStateException("assets gone");
            }
        };
        renderer.runRoomLoader(broken, XrShared.ENV_CELL_HOME_THEATER, 0);
        assertFalse(renderer.takeEnvironmentLoaderFailure());
        assertTrue(((Queue<?>) field(renderer, "pendingNotices")).isEmpty());
        renderer.cleanup();
    }

    // ---- item 4: a VR decoder being stopped hands back no surface ----

    /** A window surface holder that counts how often its surface is asked for. */
    private static final class CountingHolder implements SurfaceHolder {
        final AtomicInteger asked = new AtomicInteger();

        @Override public void addCallback(Callback callback) { }
        @Override public void removeCallback(Callback callback) { }
        @Override public boolean isCreating() { return false; }
        @Override public void setType(int type) { }
        @Override public void setFixedSize(int width, int height) { }
        @Override public void setSizeFromLayout() { }
        @Override public void setFormat(int format) { }
        @Override public void setKeepScreenOn(boolean screenOn) { }
        @Override public Canvas lockCanvas() { return null; }
        @Override public Canvas lockCanvas(Rect dirty) { return null; }
        @Override public void unlockCanvasAndPost(Canvas canvas) { }
        @Override public Rect getSurfaceFrame() { return new Rect(); }

        @Override
        public Surface getSurface() {
            asked.incrementAndGet();
            return new Surface(new android.graphics.SurfaceTexture(0));
        }
    }

    @Test
    public void aVrDecoderBeingStoppedHandsBackNoSurface() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        MediaCodecHelper.initialize(app, "Adreno 650");
        Activity activity = Robolectric.buildActivity(GameXR.class,
                new Intent(app, GameXR.class)).get();
        PreferenceConfiguration prefs = PreferenceConfiguration.readPreferences(app);
        prefs.enableVrMode = true;
        prefs.enableGlRenderPath = true;
        MediaCodecDecoderRenderer decoder = new MediaCodecDecoderRenderer(activity, prefs,
                e -> { }, 0, false, false, "Adreno", (GameXR) activity);
        CountingHolder holder = new CountingHolder();
        decoder.setRenderTarget(holder);
        decoder.prepareForStop();

        Object surface = call(decoder, "getRenderSurface", new Class<?>[0]);
        assertNull("no surface for a stream being stopped", surface);
        assertEquals("the window's surface is not even asked for", 0, holder.asked.get());
        assertNull("no flat passthrough put up on the window", field(decoder, "glPassthrough"));
        decoder.cleanup();
    }
}
