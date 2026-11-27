package com.limelight.binding.video;

import org.tensorflow.lite.Delegate;
import org.tensorflow.lite.TensorFlowLite;

/**
 * LiteRT's XNNPACK delegate on a chosen number of threads (and optionally with
 * {@code TFLITE_XNNPACK_DELEGATE_FLAG_FORCE_FP16}), made in libdepth-xnnpack
 * out of the runtime library the AAR already ships. The default XNNPACK path
 * runs one thread whatever the interpreter is asked for, and LiteRT has no Java
 * class for the delegate or its FP16 flag.
 *
 * <p>Closed after the interpreter it was handed to, never before.
 */
final class XnnpackDelegate implements Delegate {

    private static final boolean LOADED;
    private static final ThreadLocal<String> LAST_ERROR = new ThreadLocal<>();

    static {
        boolean loaded;
        try {
            System.loadLibrary("depth-xnnpack");
            loaded = true;
        }
        catch (UnsatisfiedLinkError e) {
            loaded = false;
        }
        LOADED = loaded;
    }

    private long handle;
    private final boolean forceFp16;

    private XnnpackDelegate(long handle, boolean forceFp16) {
        this.handle = handle;
        this.forceFp16 = forceFp16;
    }

    /**
     * A delegate on this many threads without forced FP16, or null when there
     * is none to be had. Logcat and {@link #lastError()} have the reason.
     */
    static XnnpackDelegate create(int threads) {
        return create(threads, false);
    }

    /**
     * A delegate on this many threads, optionally forcing FP16 arithmetic via
     * {@code TFLITE_XNNPACK_DELEGATE_FLAG_FORCE_FP16}. Returns null if the
     * library or symbols are unavailable, the CPU lacks FP16 arithmetic, or
     * the delegate does not come back with the requested threads/flags.
     */
    static XnnpackDelegate create(int threads, boolean forceFp16) {
        LAST_ERROR.remove();
        if (!LOADED) {
            LAST_ERROR.set("libdepth-xnnpack native library not loaded");
            return null;
        }
        try {
            // The native side only looks the runtime up, it never loads it
            TensorFlowLite.init();
        }
        catch (Throwable e) {
            LAST_ERROR.set("LiteRT runtime init failed: " + e.getMessage());
            return null;
        }
        long handle = nativeCreate(threads, forceFp16);
        if (handle == 0) {
            String err = nativeGetLastError();
            LAST_ERROR.set(err != null ? err : "XNNPACK delegate creation failed");
            return null;
        }
        return new XnnpackDelegate(handle, forceFp16);
    }

    /**
     * Probes whether CPU FP16 XNNPACK delegation can be created and verified
     * on this device (symbols present, CPU supports FP16 arithmetic, and
     * FORCE_FP16 flag round-trips via TfLiteXNNPackDelegateGetFlags).
     *
     * @return null if supported, or an exact human-readable reason why not.
     */
    static String probeCpuFp16() {
        LAST_ERROR.remove();
        if (!LOADED) {
            String err = "libdepth-xnnpack native library not loaded";
            LAST_ERROR.set(err);
            return err;
        }
        try {
            TensorFlowLite.init();
        }
        catch (Throwable e) {
            String err = "LiteRT runtime init failed: " + e.getMessage();
            LAST_ERROR.set(err);
            return err;
        }
        if (nativeProbeCpuFp16()) {
            return null;
        }
        String err = nativeGetLastError();
        if (err == null || err.isEmpty()) {
            err = "CPU FP16 XNNPACK delegate probe failed";
        }
        LAST_ERROR.set(err);
        return err;
    }

    /** Exact reason for the last failed {@link #create} or {@link #probeCpuFp16} on this thread. */
    static String lastError() {
        return LAST_ERROR.get();
    }

    /** Current CPU index of the calling thread, or -1 if unavailable. */
    static int currentCpu() {
        return LOADED ? nativeCurrentCpu() : -1;
    }

    /**
     * Excludes {@code avoidCpu} from the calling thread's CPU affinity mask
     * when strictly more than {@code minRemainingCpus} CPUs are allowed, so
     * XNNPACK's worker pool (inherited on creation) stays off the XR render
     * thread's core without oversubscribing.
     */
    static boolean excludeCpu(int avoidCpu, int minRemainingCpus) {
        return LOADED && avoidCpu >= 0 && nativeExcludeCpu(avoidCpu, minRemainingCpus);
    }

    /** Restores the calling thread's affinity mask saved by {@link #excludeCpu}. */
    static void restoreAffinity() {
        if (LOADED) {
            nativeRestoreAffinity();
        }
    }

    boolean isForceFp16() {
        return forceFp16;
    }

    @Override
    public long getNativeHandle() {
        return handle;
    }

    @Override
    public void close() {
        if (handle != 0) {
            nativeDelete(handle);
            handle = 0;
        }
    }

    private static native long nativeCreate(int threads, boolean forceFp16);

    private static native boolean nativeProbeCpuFp16();

    private static native String nativeGetLastError();

    private static native void nativeDelete(long handle);

    private static native int nativeCurrentCpu();

    private static native boolean nativeExcludeCpu(int avoidCpu, int minRemainingCpus);

    private static native void nativeRestoreAffinity();
}
