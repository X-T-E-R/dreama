package com.limelight.binding.video;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Pure-JVM tests for {@link DepthCtxOrphan}: the native context of a session is freed exactly
 * once, by the full teardown when no depth worker holds it, or by whichever worker leaves last
 * when one outlives the session, never while a worker can still unbind with it, and is counted
 * as a leak while a worker never leaves.
 */
public class DepthCtxOrphanTest {

    private static final long CTX = 0x7f00_1234_5000L;

    /** Records native calls and fails on any call that reaches a freed context. */
    private static final class FakeNative implements DepthCtxOrphan.Native {
        final AtomicInteger frees = new AtomicInteger();
        final AtomicInteger unbinds = new AtomicInteger();
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<String> violation = new AtomicReference<>();
        final AtomicReference<Long> freedCtx = new AtomicReference<>();
        volatile boolean freed;

        @Override
        public void freeOrphan(long ctx) {
            if (freed) {
                violation.compareAndSet(null, "double free");
            }
            freed = true;
            freedCtx.set(ctx);
            frees.incrementAndGet();
            calls.add("free:" + Thread.currentThread().getName());
        }

        DepthCtxOrphan.Unbind unbind(String who) {
            return ctx -> {
                if (freed) {
                    violation.compareAndSet(null, who + " unbound a freed context");
                }
                if (ctx != CTX) {
                    violation.compareAndSet(null, who + " unbound the wrong context");
                }
                unbinds.incrementAndGet();
                calls.add("unbind:" + who);
            };
        }
    }

    @Test
    public void bothWorkersEndingBeforeTeardownLeaveTheFullDestroyToTheRenderThread() {
        FakeNative nat = new FakeNative();
        DepthCtxOrphan owner = new DepthCtxOrphan(CTX, nat);
        int before = DepthCtxOrphan.outstanding();
        assertTrue(owner.register());
        assertTrue(owner.register());

        // Both end after the stop cap but before the render thread decides
        assertFalse(owner.threadExit(nat.unbind("stage")));
        assertFalse(owner.threadExit(nat.unbind("depth")));
        assertEquals(2, nat.unbinds.get());
        assertEquals(0, owner.holders());

        assertTrue("No worker holds it, so the render thread frees it in full", owner.tryClose());
        assertEquals(0, nat.frees.get());
        assertFalse(owner.isFreed());
        assertFalse("Closed context takes no new worker", owner.register());
        assertEquals(before, DepthCtxOrphan.outstanding());
        assertNull(nat.violation.get());
    }

    @Test
    public void stuckDepthThreadFreesTheContextWhenItFinallyEnds() {
        FakeNative nat = new FakeNative();
        DepthCtxOrphan owner = new DepthCtxOrphan(CTX, nat);
        int before = DepthCtxOrphan.outstanding();
        int totalBefore = DepthCtxOrphan.orphanedTotal();
        owner.register(); // depth
        owner.register(); // stage

        // The stage thread ends, the depth thread is stuck in a model run
        assertFalse(owner.threadExit(nat.unbind("stage")));
        assertFalse(owner.tryClose());
        assertEquals(DepthCtxOrphan.Teardown.HANDED_OVER, owner.orphan());
        assertEquals("A worker that has not ended is counted as a leak",
                before + 1, DepthCtxOrphan.outstanding());
        assertEquals(totalBefore + 1, DepthCtxOrphan.orphanedTotal());
        assertEquals(0, nat.frees.get());

        // It ends: its own unbind is part of the free, so it does not unbind first
        assertTrue(owner.threadExit(nat.unbind("depth")));
        assertEquals(1, nat.frees.get());
        assertEquals(Long.valueOf(CTX), nat.freedCtx.get());
        assertEquals(1, nat.unbinds.get());
        assertTrue(owner.isFreed());
        assertEquals(before, DepthCtxOrphan.outstanding());
        assertFalse(owner.register());
        assertNull(nat.violation.get());
    }

    @Test
    public void stuckStageThreadAloneFreesTheContextWhenItEnds() {
        FakeNative nat = new FakeNative();
        DepthCtxOrphan owner = new DepthCtxOrphan(CTX, nat);
        int before = DepthCtxOrphan.outstanding();
        owner.register(); // depth
        owner.register(); // stage

        // The depth thread gives up waiting on the stage thread and ends
        assertFalse(owner.threadExit(nat.unbind("depth")));
        assertFalse(owner.tryClose());
        assertEquals(DepthCtxOrphan.Teardown.HANDED_OVER, owner.orphan());
        assertEquals(before + 1, DepthCtxOrphan.outstanding());

        assertTrue(owner.threadExit(nat.unbind("stage")));
        assertEquals(1, nat.frees.get());
        assertEquals(1, nat.unbinds.get());
        assertEquals("unbind:depth", nat.calls.get(0));
        assertTrue(nat.calls.get(1).startsWith("free:"));
        assertEquals(before, DepthCtxOrphan.outstanding());
        assertNull(nat.violation.get());
    }

    @Test
    public void bothThreadsStuckThenEndingFreeOnceFromTheLastOne() {
        FakeNative nat = new FakeNative();
        DepthCtxOrphan owner = new DepthCtxOrphan(CTX, nat);
        int before = DepthCtxOrphan.outstanding();
        owner.register();
        owner.register();
        assertFalse(owner.tryClose());
        assertEquals(DepthCtxOrphan.Teardown.HANDED_OVER, owner.orphan());

        assertFalse("Not last: unbinds its own context only", owner.threadExit(nat.unbind("stage")));
        assertEquals(0, nat.frees.get());
        assertEquals(before + 1, DepthCtxOrphan.outstanding());
        assertTrue(owner.threadExit(nat.unbind("depth")));
        assertEquals(1, nat.frees.get());
        assertEquals(1, nat.unbinds.get());
        assertEquals(before, DepthCtxOrphan.outstanding());
        assertNull(nat.violation.get());
    }

    @Test
    public void workerEndingDuringThePartialTeardownIsFreedByTheRenderThread() {
        FakeNative nat = new FakeNative();
        DepthCtxOrphan owner = new DepthCtxOrphan(CTX, nat);
        int before = DepthCtxOrphan.outstanding();
        owner.register();

        assertFalse(owner.tryClose());
        // nativeDestroy(ctx, true) runs here, and the worker ends meanwhile
        assertFalse(owner.threadExit(nat.unbind("depth")));
        assertEquals(0, nat.frees.get());

        assertEquals(DepthCtxOrphan.Teardown.FREED, owner.orphan());
        assertEquals(1, nat.frees.get());
        assertEquals(1, nat.unbinds.get());
        assertEquals("Freed on the spot, never counted", before, DepthCtxOrphan.outstanding());
        assertNull(nat.violation.get());
    }

    @Test
    public void workerThatNeverEndsStaysCountedAndUnfreed() {
        FakeNative nat = new FakeNative();
        DepthCtxOrphan owner = new DepthCtxOrphan(CTX, nat);
        int before = DepthCtxOrphan.outstanding();
        owner.register();
        assertFalse(owner.tryClose());
        assertEquals(DepthCtxOrphan.Teardown.HANDED_OVER, owner.orphan());

        assertEquals(before + 1, DepthCtxOrphan.outstanding());
        assertFalse(owner.isFreed());
        assertEquals(0, nat.frees.get());
        assertEquals(1, owner.holders());
        String line = XrLeakDiagnostics.formatDiagnosticLine(1, 1, 0, 0L, 1L, 0L, 0, 0L,
                DepthCtxOrphan.outstanding());
        assertTrue(line, line.contains("orphanedXrCtx=" + (before + 1)));

        // Leave the process-wide count as found for the other tests
        assertTrue(owner.threadExit(nat.unbind("depth")));
        assertEquals(before, DepthCtxOrphan.outstanding());
    }

    @Test
    public void abandonedRegistrationNeitherLeaksNorFreesTwice() {
        FakeNative nat = new FakeNative();
        DepthCtxOrphan owner = new DepthCtxOrphan(CTX, nat);
        owner.register();
        assertFalse(owner.abandon());
        assertEquals(0, owner.holders());
        assertTrue(owner.tryClose());
        assertEquals(0, nat.frees.get());

        FakeNative nat2 = new FakeNative();
        DepthCtxOrphan owner2 = new DepthCtxOrphan(CTX, nat2);
        int before = DepthCtxOrphan.outstanding();
        owner2.register(); // depth, running
        owner2.register(); // stage, whose start then fails
        assertFalse(owner2.tryClose());
        assertEquals(DepthCtxOrphan.Teardown.HANDED_OVER, owner2.orphan());
        assertFalse(owner2.abandon());
        assertTrue(owner2.threadExit(nat2.unbind("depth")));
        assertEquals(1, nat2.frees.get());
        assertEquals(before, DepthCtxOrphan.outstanding());
        assertNull(nat2.violation.get());
    }

    @Test
    public void unbindThatThrowsStillLeavesTheCount() {
        FakeNative nat = new FakeNative();
        DepthCtxOrphan owner = new DepthCtxOrphan(CTX, nat);
        owner.register();
        try {
            owner.threadExit(ctx -> {
                throw new IllegalStateException("eglMakeCurrent went wrong");
            });
            fail("Expected the unbind's exception");
        } catch (IllegalStateException expected) {
            // propagated
        }
        assertEquals(0, owner.holders());
        assertTrue(owner.tryClose());
    }

    @Test
    public void misuseIsRefused() {
        FakeNative nat = new FakeNative();
        try {
            new DepthCtxOrphan(0L, nat);
            fail("A zero context is not a context");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        DepthCtxOrphan owner = new DepthCtxOrphan(CTX, nat);
        try {
            owner.threadExit(nat.unbind("depth"));
            fail("Exit without register");
        } catch (IllegalStateException expected) {
            // ok
        }
        assertTrue(owner.tryClose());
        try {
            owner.orphan();
            fail("A closed context cannot be handed over");
        } catch (IllegalStateException expected) {
            // ok
        }
        assertEquals(0, nat.frees.get());
    }

    /**
     * The render thread's teardown races both workers' exits from every interleaving the
     * scheduler offers. Whatever the order: the context is freed at most once, by the full
     * destroy when the render thread closed it and by exactly one free otherwise, and no unbind
     * ever lands on a freed context.
     */
    @Test
    public void concurrentTeardownAndExitsFreeExactlyOnce() throws Exception {
        final int rounds = 2000;
        int before = DepthCtxOrphan.outstanding();
        for (int round = 0; round < rounds; round++) {
            final int r = round;
            final FakeNative nat = new FakeNative();
            final DepthCtxOrphan owner = new DepthCtxOrphan(CTX, nat);
            owner.register();
            owner.register();
            final CyclicBarrier go = new CyclicBarrier(3);
            final CountDownLatch done = new CountDownLatch(2);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicBoolean[] exited = {new AtomicBoolean(), new AtomicBoolean()};
            for (int w = 0; w < 2; w++) {
                final int index = w;
                final String who = w == 0 ? "depth" : "stage";
                Thread worker = new Thread(() -> {
                    try {
                        go.await(5, TimeUnit.SECONDS);
                        if ((index + r) % 3 == 0) {
                            Thread.yield();
                        }
                        owner.threadExit(nat.unbind(who));
                        exited[index].set(true);
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    } finally {
                        done.countDown();
                    }
                }, "worker-" + who);
                worker.start();
            }
            go.await(5, TimeUnit.SECONDS);
            boolean full = owner.tryClose();
            if (!full) {
                owner.orphan();
            }
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertNull(failure.get());
            assertNull(nat.violation.get());
            if (full) {
                assertEquals("Full destroy owns the free", 0, nat.frees.get());
                assertEquals(2, nat.unbinds.get());
            } else {
                assertEquals("Exactly one free once all have left", 1, nat.frees.get());
                assertTrue(owner.isFreed());
                assertTrue("Each worker either unbound or did the free",
                        nat.unbinds.get() == 1 || nat.unbinds.get() == 2);
            }
            assertEquals(0, owner.holders());
        }
        assertEquals("Nothing left counted once every worker has ended",
                before, DepthCtxOrphan.outstanding());
    }
}
