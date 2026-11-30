package com.limelight.binding.video;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.os.SystemClock;

import com.limelight.BuildConfig;
import com.limelight.FileLog;
import com.limelight.LimeLog;
import com.limelight.preferences.PreferenceConfiguration;

import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.gpu.CompatibilityList;
import org.tensorflow.lite.gpu.GpuDelegate;
import org.tensorflow.lite.gpu.GpuDelegateFactory;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A relative depth model on LiteRT: ZipDepth, or MiDaS v2.1 small on an XR2
 * Gen 2 headset. Which asset, at which size and on which runtime depends on
 * the headset and optional debug-build overrides, see Spec, Route and
 * {@link #resolveSessionRoute}. All the assets are our own conversions
 * (tools/convert_zipdepth.py, tools/quantize_depth.py, tools/convert_midas.py).
 * Both models normalize their input inside the graph, so the input is plain
 * RGB in 0..1, and both give relative inverse depth, larger is nearer.
 *
 * Must be created and used on the thread holding the GL context, since the
 * GPU delegate (and any runtime fallback to it) binds to it.
 */
public class MidasDepthSource implements DepthSource {

    /** Which inference runtime a depth route targets. */
    public enum Backend {
        /** LiteRT GPU delegate (OpenCL / OpenGL). */
        GPU("gpu"),
        /** XNNPACK CPU delegate with TFLITE_XNNPACK_DELEGATE_FLAG_FORCE_FP16. */
        CPU_FP16("cpu16"),
        /** XNNPACK CPU delegate without force-FP16 (int8 dynamic range / FP32). */
        CPU("cpu8");

        public final String propValue;

        Backend(String propValue) {
            this.propValue = propValue;
        }
    }

    /** How one headset generation or debug override runs a model. */
    public static final class Route {
        public final String asset;
        // The input/output size of the model, probed from the TFLite tensor
        // shape at route resolution time when available
        public final DepthSize size;
        public final Backend backend;
        public final boolean gpu;
        // What a CPU interpreter gets on this route
        public final int threads;
        // Depth worker Linux nice priority. Only customized for CPU_FP16
        // (default +1, debug.dreama.depth.nice in -4..10); non-CPU_FP16 routes
        // keep the historic THREAD_PRIORITY_MORE_FAVORABLE (-1).
        public final int nice;
        // CPU_FP16 opt-in (debug.dreama.depth.avoidrender=1, default false):
        // exclude the XR render thread's sampled core from inference workers.
        public final boolean avoidRenderCore;
        // Session's normal default route (what unset properties select), used
        // if CPU_FP16 fails at Interpreter build time. Null on static default
        // Route templates.
        public final Route fallbackRoute;
        // Convenience flag: whether the normal fallback target is GPU.
        public final boolean fallbackToGpu;

        Route(String asset, DepthSize size, boolean gpu, int threads) {
            this(asset, size, gpu ? Backend.GPU : Backend.CPU, threads,
                    DEFAULT_DEPTH_THREAD_NICE, false, null, gpu);
        }

        Route(String asset, DepthSize size, Backend backend, int threads,
              int nice, boolean avoidRenderCore, Route fallbackRoute) {
            this(asset, size, backend, threads, nice, avoidRenderCore, fallbackRoute,
                    fallbackRoute != null ? fallbackRoute.gpu : (backend == Backend.GPU));
        }

        private Route(String asset, DepthSize size, Backend backend, int threads,
                      int nice, boolean avoidRenderCore, Route fallbackRoute,
                      boolean fallbackToGpu) {
            this.asset = asset;
            this.size = size;
            this.backend = backend;
            this.gpu = backend == Backend.GPU;
            this.threads = threads;
            this.nice = nice;
            this.avoidRenderCore = avoidRenderCore;
            this.fallbackRoute = fallbackRoute;
            this.fallbackToGpu = fallbackToGpu;
        }

        /** The asset and the runtime, as the log words them. */
        public String label() {
            if (backend == Backend.GPU) {
                return asset + " on gpu";
            }
            if (backend == Backend.CPU_FP16) {
                return asset + " on cpu fp16 (" + threadCount(threads) + ")";
            }
            return asset + " on cpu (" + threadCount(threads) + ")";
        }
    }

    /**
     * One model: the list_vr_depth_source value that picks it, the 3D pair it
     * starts on, and the route each headset generation takes. How far the eyes
     * can be pulled apart before it strains depends on the map the model
     * makes, so the separation and convergence nobody has chosen belong to the
     * model. The two generations do not run the same export, so the size
     * belongs to the route.
     */
    public static final class Spec {
        public final String key;
        public final String name;
        // In the preferences' units: tenths of a percent of frame width, and
        // percent
        public final int defaultSeparation;
        public final int defaultConvergence;
        private final Route gen2Route;
        private final Route gen1Route;
        private final Route gen1LocalRoute;

        Spec(String key, String name, int defaultSeparation, int defaultConvergence,
             Route gen2Route, Route gen1Route, Route gen1LocalRoute) {
            this.key = key;
            this.name = name;
            this.defaultSeparation = defaultSeparation;
            this.defaultConvergence = defaultConvergence;
            this.gen2Route = gen2Route;
            this.gen1Route = gen1Route;
            this.gen1LocalRoute = gen1LocalRoute;
        }

        public Route route(boolean gen1) {
            return gen1 ? gen1Route : gen2Route;
        }

        public Route route(boolean gen1, boolean localMedia) {
            if (gen1 && localMedia) {
                return gen1LocalRoute;
            }
            return gen1 ? gen1Route : gen2Route;
        }
    }

    /** Reads the input/output image dimensions from a bundled TFLite asset. */
    interface ModelSizeReader {
        DepthSize read(String asset);
    }

    /** Supplies the APK's bundled {@code *.tflite} whitelist only when needed. */
    interface AssetWhitelistSupplier {
        Collection<String> get();
    }

    /** Supplies the default CPU FP16 thread count from CPU topology only when needed. */
    interface CpuFp16ThreadsSupplier {
        int get();
    }

    /** Logs warning + FileLog event when CPU FP16 falls back on the depth thread. */
    interface FallbackLog {
        void warning(String message);
        void event(String message);
    }

    /** Seam for testing CPU FP16 interpreter-build fallback cleanly on the JVM. */
    interface RouteBuilder {
        boolean buildCpuFp16(Route route);
        boolean buildFallback(Route fallback);
        String lastCpuFp16Error();
        String activeRuntimeDescription();
    }

    /** Optional cooperative cancellation predicate checked during model startup/warmup/benchmark. */
    interface CancelCheck {
        boolean isCancelled();
    }

    private static final FallbackLog DEFAULT_FALLBACK_LOG = new FallbackLog() {
        @Override
        public void warning(String message) {
            LimeLog.warning(message);
        }

        @Override
        public void event(String message) {
            FileLog.event(message);
        }
    };

    /** Result of resolving a session's depth route, including any warnings. */
    public static final class ResolvedRoute {
        public final Route route;
        public final Route defaultRoute;
        public final boolean backendOverridden;
        public final boolean modelOverridden;
        public final List<String> warnings;

        ResolvedRoute(Route route, Route defaultRoute, boolean backendOverridden,
                      boolean modelOverridden, List<String> warnings) {
            this.route = route;
            this.defaultRoute = defaultRoute;
            this.backendOverridden = backendOverridden;
            this.modelOverridden = modelOverridden;
            this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
        }

        /** Human-readable route summary for the session startup log line. */
        public String routeSummary() {
            if (!backendOverridden && !modelOverridden
                    && route.threads == defaultRoute.threads
                    && route.nice == defaultRoute.nice
                    && route.avoidRenderCore == defaultRoute.avoidRenderCore) {
                if (route.backend == Backend.CPU_FP16) {
                    return "gen1 local (cpu16)";
                }
                return route.gpu ? "gen2 (gpu)" : "gen1 (cpu)";
            }
            if (route.backend == Backend.CPU_FP16) {
                return route.backend.propValue + " (" + route.label()
                        + ", nice " + route.nice
                        + (route.avoidRenderCore ? ", avoidrender 1" : "") + ")";
            }
            return route.backend.propValue + " (" + route.label() + ")";
        }
    }

    // Debug-build-only system properties for backend/thread/model/scheduling A/B testing
    static final String PROP_DEPTH_BACKEND = "debug.dreama.depth.backend";
    static final String PROP_DEPTH_THREADS = "debug.dreama.depth.threads";
    static final String PROP_DEPTH_MODEL = "debug.dreama.depth.model";
    static final String PROP_DEPTH_NICE = "debug.dreama.depth.nice";
    static final String PROP_DEPTH_AVOID_RENDER = "debug.dreama.depth.avoidrender";

    // What a gen1 int8dr CPU route runs on. LiteRT's default XNNPACK path stays
    // on one thread whatever it is asked for, so the route brings its own
    // XNNPACK delegate, which honours the count. An app on a Quest 2 only gets
    // three big cores, which a stream's own threads need too: two threads took
    // a map from 54.6 to 31.2 ms there, and a third only to 27.2 ms for more
    // than twice the wake delay on everything else.
    private static final int CPU_THREADS = 2;
    // Default threads for the CPU FP16 XNNPACK backend (4 big/prime A77 cores
    // on XR2 Gen 1 "kona" measured 33-35 ms vs 41 ms at 3 threads, 56 ms at 2).
    static final int CPU_FP16_DEFAULT_THREADS = 4;
    static final int DEBUG_THREADS_MIN = 2;
    static final int DEBUG_THREADS_MAX = 4;
    // Historic depth-thread nice (Process.THREAD_PRIORITY_MORE_FAVORABLE = -1)
    // kept byte-for-byte for GPU and default int8dr CPU routes.
    static final int DEFAULT_DEPTH_THREAD_NICE = -1;
    // CPU FP16 default nice (+1: strictly yields to URGENT_DISPLAY -8 and
    // decoder 0 while staying out of Android's BACKGROUND +10 little-core cpuset).
    // Configurable via debug.dreama.depth.nice in [-4, 10] on CPU_FP16 only.
    static final int CPU_FP16_DEFAULT_NICE = 1;
    static final int DEBUG_NICE_MIN = -4;
    static final int DEBUG_NICE_MAX = 10;
    // What the default path is asked for when that delegate cannot be had,
    // which is what it runs anyway
    private static final int DEFAULT_PATH_THREADS = 1;
    // What a GPU delegate that will not load falls back to
    private static final int FALLBACK_CPU_THREADS = 2;

    // A step past MiDaS's pair. Its map holds up further apart: in a blind
    // comparison on this model 6 read clearly deeper than 5 for a little more
    // strain, and 7 and 8 strained more again for no more depth.
    public static final int ZIPDEPTH_SEPARATION = 6;

    // 16:9, so a 16:9 frame is not squashed on the way in, with the pixels of
    // the 384 square ZipDepth is trained and published at
    private static final Route ZIPDEPTH_GPU_ROUTE = new Route(
            "zipdepth_512x288_fp16.tflite", new DepthSize(512, 288), true, CPU_THREADS);
    // PC streaming on Gen 1 stays on the 256 int8dr CPU route (2 threads)
    private static final Route ZIPDEPTH_GEN1_STREAM_ROUTE = new Route(
            "zipdepth_256_int8dr.tflite", DepthSize.square(256), false, CPU_THREADS);
    // Local playback on Gen 1 defaults to CPU FP16 (nice +1, no core exclusion,
    // runtime fallback to the same-size GPU route) so the compositor is not starved
    private static final Route ZIPDEPTH_GEN1_LOCAL_ROUTE = new Route(
            "zipdepth_512x288_fp16.tflite", new DepthSize(512, 288),
            Backend.CPU_FP16, CPU_FP16_DEFAULT_THREADS, CPU_FP16_DEFAULT_NICE, false,
            ZIPDEPTH_GPU_ROUTE);

    public static final Spec ZIPDEPTH = new Spec(PreferenceConfiguration.VR_DEPTH_SOURCE_ZIPDEPTH,
            "ZipDepth", ZIPDEPTH_SEPARATION, PreferenceConfiguration.DEFAULT_VR_CONVERGENCE,
            ZIPDEPTH_GPU_ROUTE, ZIPDEPTH_GEN1_STREAM_ROUTE, ZIPDEPTH_GEN1_LOCAL_ROUTE);

    // The same on both generations, though a Gen 1 headset is never offered it.
    // The pair every session started on before there was a second model.
    private static final Route MIDAS_GPU_ROUTE = new Route(
            "midas_v21_small_256_fp16.tflite", DepthSize.square(256), true, CPU_THREADS);

    public static final Spec MIDAS = new Spec(PreferenceConfiguration.VR_DEPTH_SOURCE_MIDAS,
            "MiDaS", PreferenceConfiguration.DEFAULT_VR_SEPARATION,
            PreferenceConfiguration.DEFAULT_VR_CONVERGENCE,
            MIDAS_GPU_ROUTE, MIDAS_GPU_ROUTE, MIDAS_GPU_ROUTE);

    // Fallback whitelist when AssetManager enumeration is unavailable.
    static final List<String> DEFAULT_BUNDLED_ASSETS = Collections.unmodifiableList(Arrays.asList(
            "zipdepth_512x288_fp16.tflite",
            "zipdepth_256_int8dr.tflite",
            "midas_v21_small_256_fp16.tflite"
    ));

    // Where the GPU delegate keeps its compiled kernels, under the app's
    // cache. Compiling them takes seconds at the first stream start; read back
    // from here it is a fraction of that, and a cache the system clears only
    // costs the compile once more.
    private static final String KERNEL_CACHE_DIR = "depth-kernels";

    private static final int WARMUP_RUNS = 3;
    private static final int BENCHMARK_RUNS = 10;
    // CPU is slow enough that a long reference run is a waste of startup time
    private static final int CPU_BENCHMARK_RUNS = 3;

    // Times a CPU interpreter alongside the GPU one at startup. The point is
    // to prove the delegate is really running on the GPU rather than having
    // silently fallen back, which a bare timing number cannot show. Costs
    // about a second at stream start, so it stays off now that the comparison
    // has been made (183 to 265 ms CPU against 13.5 ms GPU).
    private static final boolean BENCHMARK_CPU = false;

    private final Route route;
    // Render thread CPU core to avoid for CPU_FP16 workers (only when
    // debug.dreama.depth.avoidrender=1), or -1 when disabled.
    private final int avoidCpu;
    // The asset and dimensions actually loaded (differ from route only if
    // CPU_FP16 fell back at interpreter build to a differently sized default route).
    private String activeAsset;
    private DepthSize activeSize;
    // The interpreter reads the model for as long as it lives
    private MappedByteBuffer model;
    private Interpreter interpreter;
    private GpuDelegate gpuDelegate;
    private XnnpackDelegate cpuDelegate;
    // The staging for every pair the renderer handed over, and the pair the
    // next run reads and writes. Warmup and the benchmark use the first.
    private ByteBuffer[] inputs;
    private ByteBuffer[] outputs;
    private ByteBuffer input;
    private ByteBuffer output;
    // Allocated only when runtime fallback loads a default route whose tensor
    // dimensions differ from the already-allocated staging buffers.
    private ByteBuffer fallbackInput;
    private ByteBuffer fallbackOutput;
    private boolean affinityModified;
    private String lastCpuDelegateError;
    private boolean gpuAccelerated;
    private boolean cpuFp16Active;
    private boolean kernelCache;
    private int cpuThreads;
    private long loadMs;
    private long lastInferenceNs;
    private volatile CancelCheck cancelCheck;

    public MidasDepthSource(Route route) {
        this(route, -1);
    }

    public MidasDepthSource(Route route, int avoidCpu) {
        this.route = route;
        this.avoidCpu = avoidCpu;
        this.activeAsset = route.asset;
        this.activeSize = route.size;
    }

    public void setCancelCheck(CancelCheck cancelCheck) {
        this.cancelCheck = cancelCheck;
    }

    private boolean isCancelled() {
        CancelCheck check = cancelCheck;
        return (check != null && check.isCancelled()) || Thread.currentThread().isInterrupted();
    }

    /** The model a list_vr_depth_source value names, ZipDepth for anything but MiDaS. */
    public static Spec specFor(String value) {
        return MIDAS.key.equals(value) ? MIDAS : ZIPDEPTH;
    }

    /** The models a headset offers, in the order the settings list them. */
    public static List<Spec> offeredSpecs(boolean gen1) {
        List<Spec> offered = new ArrayList<>();
        for (Spec spec : new Spec[] { ZIPDEPTH, MIDAS }) {
            if (PreferenceConfiguration.isDepthSourceOffered(spec.key, gen1)) {
                offered.add(spec);
            }
        }
        return offered;
    }

    /**
     * The size a session's depth map runs at: the input size of the export
     * this headset loads for that value. The renderer allocates its staging
     * at this before the depth thread starts.
     */
    public static DepthSize sessionSize(String value, boolean gen1) {
        return specFor(value).route(gen1).size;
    }

    /** Parses {@code debug.dreama.depth.backend} ("gpu" | "cpu16" | "cpu8"), or null if unset/unknown. */
    static Backend parseBackendProperty(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase(Locale.US);
        if (trimmed.isEmpty()) {
            return null;
        }
        switch (trimmed) {
            case "gpu":
                return Backend.GPU;
            case "cpu16":
                return Backend.CPU_FP16;
            case "cpu8":
                return Backend.CPU;
            default:
                return null;
        }
    }

    /** Clamps a debug thread count override into the safe range [2, 4]. */
    static int clampDebugThreads(int requested) {
        if (requested < DEBUG_THREADS_MIN) {
            return DEBUG_THREADS_MIN;
        }
        if (requested > DEBUG_THREADS_MAX) {
            return DEBUG_THREADS_MAX;
        }
        return requested;
    }

    /** Parses and clamps {@code debug.dreama.depth.threads}, or null if unset/invalid. */
    static Integer parseThreadsProperty(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        try {
            return clampDebugThreads(Integer.parseInt(trimmed));
        }
        catch (NumberFormatException e) {
            return null;
        }
    }

    /** Clamps {@code debug.dreama.depth.nice} (CPU FP16 only) into [-4, 10]. */
    static int clampDebugNice(int requested) {
        if (requested < DEBUG_NICE_MIN) {
            return DEBUG_NICE_MIN;
        }
        if (requested > DEBUG_NICE_MAX) {
            return DEBUG_NICE_MAX;
        }
        return requested;
    }

    /** Parses and clamps {@code debug.dreama.depth.nice}, or null if unset/invalid. */
    static Integer parseNiceProperty(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        try {
            return clampDebugNice(Integer.parseInt(trimmed));
        }
        catch (NumberFormatException e) {
            return null;
        }
    }

    /** Parses a boolean debug flag ("1"/"true" vs "0"/"false"), or null if unset/invalid. */
    static Boolean parseFlagProperty(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase(Locale.US);
        if (trimmed.isEmpty()) {
            return null;
        }
        if ("1".equals(trimmed) || "true".equals(trimmed)) {
            return Boolean.TRUE;
        }
        if ("0".equals(trimmed) || "false".equals(trimmed)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /**
     * Validates a bare {@code *.tflite} asset filename (no path separators,
     * no parent traversal, ASCII identifier characters only).
     */
    static boolean isValidModelFilename(String name) {
        if (name == null || name.length() <= ".tflite".length() || name.length() > 128) {
            return false;
        }
        if (!name.endsWith(".tflite") || name.contains("..")) {
            return false;
        }
        char first = name.charAt(0);
        if (!isAsciiAlphaNum(first)) {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!isAsciiAlphaNum(c) && c != '.' && c != '_' && c != '-') {
                return false;
            }
        }
        return true;
    }

    private static boolean isAsciiAlphaNum(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    /**
     * Whether {@code name} is a valid bare {@code *.tflite} filename present in
     * the APK's bundled asset whitelist.
     */
    static boolean isAllowedModelAsset(String name, Collection<String> bundledAssets) {
        return isValidModelFilename(name) && bundledAssets != null && bundledAssets.contains(name);
    }

    /** Matches native {@code depthSizeOk}: 64..DEPTH_TEX_W_MAX x 64..DEPTH_TEX_H_MAX, multiples of 8. */
    static boolean isDepthSizeValid(DepthSize size) {
        return size != null
                && size.width >= 64
                && size.height >= 64
                && size.width <= XrShared.DEPTH_TEX_W_MAX
                && size.height <= XrShared.DEPTH_TEX_H_MAX
                && size.width % 8 == 0
                && size.height % 8 == 0;
    }

    /**
     * Enumerates the bundled root {@code *.tflite} assets in the APK. Any new
     * depth model dropped into {@code assets/} for A/B testing automatically
     * enters this bundled-asset whitelist without Java changes, while external
     * paths, subdirectories, and non-model assets are excluded.
     */
    static Set<String> bundledModelWhitelist(Context context) {
        Set<String> allowed = new LinkedHashSet<>();
        if (context != null) {
            try {
                String[] entries = context.getAssets().list("");
                if (entries != null) {
                    for (String entry : entries) {
                        if (isValidModelFilename(entry)) {
                            allowed.add(entry);
                        }
                    }
                }
            }
            catch (IOException ignored) {
            }
        }
        if (allowed.isEmpty()) {
            allowed.addAll(DEFAULT_BUNDLED_ASSETS);
        }
        return Collections.unmodifiableSet(allowed);
    }

    /**
     * Computes the default CPU FP16 thread count as {@code min(4, bigCoresAllowed)},
     * clamped to never fall below 2. Big cores are CPUs whose {@code cpuinfo_max_freq}
     * is strictly above the lowest cluster's frequency, intersected with the process's
     * allowed CPU set. Returns {@link #CPU_FP16_DEFAULT_THREADS} (4) if the frequencies
     * or allowed set cannot be read or cannot distinguish clusters.
     */
    static int computeCpuFp16Threads(Map<Integer, Long> cpuMaxFreqKhz, Set<Integer> allowedCpus) {
        if (cpuMaxFreqKhz == null || cpuMaxFreqKhz.isEmpty()
                || allowedCpus == null || allowedCpus.isEmpty()) {
            return CPU_FP16_DEFAULT_THREADS;
        }
        long minFreq = Long.MAX_VALUE;
        long maxFreq = Long.MIN_VALUE;
        for (Long freq : cpuMaxFreqKhz.values()) {
            if (freq != null && freq > 0L) {
                if (freq < minFreq) {
                    minFreq = freq;
                }
                if (freq > maxFreq) {
                    maxFreq = freq;
                }
            }
        }
        if (minFreq == Long.MAX_VALUE || maxFreq <= minFreq) {
            return CPU_FP16_DEFAULT_THREADS;
        }
        int readableAllowed = 0;
        int bigAllowed = 0;
        for (Integer cpu : allowedCpus) {
            if (cpu == null) {
                continue;
            }
            Long freq = cpuMaxFreqKhz.get(cpu);
            if (freq != null && freq > 0L) {
                readableAllowed++;
                if (freq > minFreq) {
                    bigAllowed++;
                }
            }
        }
        if (readableAllowed == 0) {
            return CPU_FP16_DEFAULT_THREADS;
        }
        return clampDebugThreads(bigAllowed);
    }

    /** Parses a Linux CPU list (e.g. {@code "0-7"} or {@code "0-3,5-7"}) into CPU indices. */
    static Set<Integer> parseCpuList(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        Set<Integer> cpus = new LinkedHashSet<>();
        String[] parts = trimmed.split(",");
        for (String part : parts) {
            String token = part.trim();
            if (token.isEmpty()) {
                continue;
            }
            int dash = token.indexOf('-');
            try {
                if (dash < 0) {
                    int cpu = Integer.parseInt(token);
                    if (cpu < 0 || cpu > 1024) {
                        return null;
                    }
                    cpus.add(cpu);
                }
                else {
                    int start = Integer.parseInt(token.substring(0, dash).trim());
                    int end = Integer.parseInt(token.substring(dash + 1).trim());
                    if (start < 0 || end < start || end > 1024) {
                        return null;
                    }
                    for (int cpu = start; cpu <= end; cpu++) {
                        cpus.add(cpu);
                    }
                }
            }
            catch (NumberFormatException e) {
                return null;
            }
        }
        return cpus.isEmpty() ? null : cpus;
    }

    private static String readFirstLine(String path) {
        try (BufferedReader reader = new BufferedReader(new FileReader(path))) {
            return reader.readLine();
        }
        catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static Set<Integer> readAllowedCpus(String procStatusPath) {
        try (BufferedReader reader = new BufferedReader(new FileReader(procStatusPath))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("Cpus_allowed_list:")) {
                    return parseCpuList(line.substring("Cpus_allowed_list:".length()));
                }
            }
        }
        catch (IOException | RuntimeException ignored) {
        }
        return null;
    }

    /** Reads sysfs {@code cpuinfo_max_freq} and {@code /proc/self/status} allowed CPUs. */
    static int detectCpuFp16Threads() {
        Set<Integer> allowed = readAllowedCpus("/proc/self/status");
        if (allowed == null || allowed.isEmpty()) {
            return CPU_FP16_DEFAULT_THREADS;
        }
        Set<Integer> candidateCpus = new LinkedHashSet<>(allowed);
        Set<Integer> possible = parseCpuList(readFirstLine("/sys/devices/system/cpu/possible"));
        if (possible != null) {
            candidateCpus.addAll(possible);
        }
        int maxCpu = Runtime.getRuntime().availableProcessors() - 1;
        for (int cpu : candidateCpus) {
            if (cpu > maxCpu) {
                maxCpu = cpu;
            }
        }
        int upper = Math.min(maxCpu, 63);
        for (int cpu = 0; cpu <= upper; cpu++) {
            candidateCpus.add(cpu);
        }
        Map<Integer, Long> freqs = new HashMap<>();
        for (int cpu : candidateCpus) {
            String line = readFirstLine("/sys/devices/system/cpu/cpu" + cpu
                    + "/cpufreq/cpuinfo_max_freq");
            if (line == null) {
                continue;
            }
            try {
                long khz = Long.parseLong(line.trim());
                if (khz > 0L) {
                    freqs.put(cpu, khz);
                }
            }
            catch (NumberFormatException ignored) {
            }
        }
        return computeCpuFp16Threads(freqs, allowed);
    }

    private static int resolveCpuFp16Threads(CpuFp16ThreadsSupplier supplier) {
        if (supplier == null) {
            return CPU_FP16_DEFAULT_THREADS;
        }
        return clampDebugThreads(supplier.get());
    }

    private static Backend applyBackendSetting(Spec spec, boolean localMedia,
                                               Route templateDefault, String depthBackendPref) {
        if (!localMedia) {
            return templateDefault.backend;
        }
        if (PreferenceConfiguration.VR_DEPTH_BACKEND_CPU.equals(depthBackendPref)) {
            return spec == ZIPDEPTH ? Backend.CPU_FP16 : templateDefault.backend;
        }
        if (PreferenceConfiguration.VR_DEPTH_BACKEND_GPU.equals(depthBackendPref)) {
            return Backend.GPU;
        }
        return templateDefault.backend;
    }

    /**
     * Resolves the depth route for a session using the product route table,
     * the user's {@code list_vr_depth_backend} setting (for local playback),
     * Android system properties (debug builds only), the APK's bundled
     * {@code *.tflite} whitelist (only enumerated when {@code debug.dreama.depth.model}
     * is set), and the asset's FlatBuffer input tensor shape (debug builds only).
     * Never probes CPU FP16 on the render thread: interpreter-build fallback runs
     * on the depth thread instead.
     */
    public static ResolvedRoute resolveSessionRoute(final Context context, Spec spec,
                                                    boolean gen1, boolean localMedia,
                                                    String depthBackendPref) {
        boolean debug = BuildConfig.DEBUG;
        String backendProp = debug ? readDebugSystemProperty(PROP_DEPTH_BACKEND) : "";
        String threadsProp = debug ? readDebugSystemProperty(PROP_DEPTH_THREADS) : "";
        String modelProp = debug ? readDebugSystemProperty(PROP_DEPTH_MODEL) : "";
        Route templateDefault = spec.route(gen1, localMedia);
        Backend debugBackend = debug ? parseBackendProperty(backendProp) : null;
        Backend effectiveBackend = debugBackend != null
                ? debugBackend
                : applyBackendSetting(spec, localMedia, templateDefault, depthBackendPref);
        boolean askingCpu16 = debug && effectiveBackend == Backend.CPU_FP16;
        String niceProp = askingCpu16 ? readDebugSystemProperty(PROP_DEPTH_NICE) : "";
        String avoidRenderProp = askingCpu16 ? readDebugSystemProperty(PROP_DEPTH_AVOID_RENDER) : "";
        AssetWhitelistSupplier whitelistSupplier = new AssetWhitelistSupplier() {
            @Override
            public Collection<String> get() {
                return bundledModelWhitelist(context);
            }
        };
        ModelSizeReader sizeReader = new ModelSizeReader() {
            @Override
            public DepthSize read(String asset) {
                TfliteModelInfo info = TfliteModelInfo.fromAsset(context, asset);
                return info != null ? info.depthSize() : null;
            }
        };
        CpuFp16ThreadsSupplier threadsSupplier = new CpuFp16ThreadsSupplier() {
            @Override
            public int get() {
                return detectCpuFp16Threads();
            }
        };
        return resolveRoute(spec, gen1, localMedia, depthBackendPref, debug,
                backendProp, threadsProp, modelProp, niceProp, avoidRenderProp,
                whitelistSupplier, sizeReader, threadsSupplier);
    }

    /** Convenience overload for tests using default auto setting and 4 big cores. */
    static ResolvedRoute resolveRoute(Spec spec, boolean gen1, boolean localMedia,
                                      boolean debugBuild,
                                      String backendProp, String threadsProp, String modelProp,
                                      final Collection<String> bundledAssets,
                                      ModelSizeReader sizeReader) {
        return resolveRoute(spec, gen1, localMedia,
                PreferenceConfiguration.DEFAULT_VR_DEPTH_BACKEND, debugBuild,
                backendProp, threadsProp, modelProp, "", "",
                new AssetWhitelistSupplier() {
                    @Override
                    public Collection<String> get() {
                        return bundledAssets;
                    }
                }, sizeReader, null);
    }

    /**
     * Pure route selection, validation, fallback wiring, and (debug-only)
     * tensor-shape sizing logic. Applies the Gen 1 local CPU FP16 default and
     * the user's {@code depthBackendPref} setting in both debug and release
     * builds, never probing CPU FP16 on the render thread.
     */
    static ResolvedRoute resolveRoute(Spec spec, boolean gen1, boolean localMedia,
                                      String depthBackendPref,
                                      boolean debugBuild,
                                      String backendProp, String threadsProp, String modelProp,
                                      String niceProp, String avoidRenderProp,
                                      AssetWhitelistSupplier whitelistSupplier,
                                      ModelSizeReader sizeReader,
                                      CpuFp16ThreadsSupplier cpuFp16ThreadsSupplier) {
        List<String> warnings = new ArrayList<>();
        Route templateDefault = spec.route(gen1, localMedia);
        // Runtime fallback if CPU_FP16 fails to build on the depth thread:
        // local playback (and Gen 2 / MiDaS) falls back to the same-size GPU route;
        // Gen 1 PC streaming falls back to its 256 int8dr 2-thread CPU route.
        Route nonFp16Fallback = spec.route(gen1 && !localMedia);

        // 1. User setting ("auto" | "cpu" | "gpu"), local playback only
        Backend settingBackend = applyBackendSetting(spec, localMedia, templateDefault,
                depthBackendPref);
        boolean settingOverridden = settingBackend != templateDefault.backend;

        if (!debugBuild) {
            int cpuFp16Threads = settingBackend == Backend.CPU_FP16
                    ? resolveCpuFp16Threads(cpuFp16ThreadsSupplier)
                    : templateDefault.threads;
            Route resolvedDefault = templateDefault.backend == Backend.CPU_FP16
                    && cpuFp16Threads != templateDefault.threads
                    ? new Route(templateDefault.asset, templateDefault.size, Backend.CPU_FP16,
                                cpuFp16Threads, CPU_FP16_DEFAULT_NICE, false, nonFp16Fallback)
                    : templateDefault;
            Route route;
            if (settingBackend == Backend.CPU_FP16) {
                Route fp16Template = spec.route(false);
                route = new Route(fp16Template.asset, fp16Template.size, Backend.CPU_FP16,
                        cpuFp16Threads, CPU_FP16_DEFAULT_NICE, false, nonFp16Fallback);
            }
            else if (settingBackend == Backend.GPU) {
                route = spec.route(false);
            }
            else {
                route = spec.route(true);
            }
            return new ResolvedRoute(route, resolvedDefault, settingOverridden, false, warnings);
        }

        // 2. Debug backend override (takes precedence over the user setting)
        String rawBackend = backendProp != null ? backendProp.trim() : "";
        Backend backend = settingBackend;
        boolean debugBackendOverridden = false;
        if (!rawBackend.isEmpty()) {
            Backend parsed = parseBackendProperty(rawBackend);
            if (parsed != null) {
                backend = parsed;
                debugBackendOverridden = true;
            }
            else {
                warnings.add("ignoring unknown " + PROP_DEPTH_BACKEND + "='" + rawBackend
                        + "' (expected gpu|cpu16|cpu8), using " + templateDefault.label());
            }
        }
        boolean backendOverridden = debugBackendOverridden || settingOverridden;

        // 3. Base asset for the selected backend
        String baseAsset;
        DepthSize baseFallbackSize;
        if (backend == Backend.GPU || backend == Backend.CPU_FP16) {
            Route fp16Route = spec.route(false);
            baseAsset = fp16Route.asset;
            baseFallbackSize = fp16Route.size;
        }
        else {
            Route cpu8Route = spec.route(true);
            baseAsset = cpu8Route.asset;
            baseFallbackSize = cpu8Route.size;
        }

        // 4. Thread count selection and clamping (2..4)
        int defaultThreads = backend == Backend.CPU_FP16
                ? resolveCpuFp16Threads(cpuFp16ThreadsSupplier)
                : (backend == Backend.CPU ? CPU_THREADS : templateDefault.threads);
        int threads = defaultThreads;
        String rawThreads = threadsProp != null ? threadsProp.trim() : "";
        if (!rawThreads.isEmpty()) {
            Integer parsedThreads = parseThreadsProperty(rawThreads);
            if (parsedThreads != null) {
                threads = parsedThreads;
            }
            else {
                warnings.add("ignoring invalid " + PROP_DEPTH_THREADS + "='" + rawThreads
                        + "' (expected integer 2..4), using " + defaultThreads);
            }
        }

        // 5. Optional model override restricted to bundled .tflite assets.
        // Only enumerate APK assets when the override property is actually set.
        String asset = baseAsset;
        boolean modelOverridden = false;
        String rawModel = modelProp != null ? modelProp.trim() : "";
        if (!rawModel.isEmpty()) {
            Collection<String> bundledAssets = whitelistSupplier != null
                    ? whitelistSupplier.get() : null;
            if (isAllowedModelAsset(rawModel, bundledAssets)) {
                asset = rawModel;
                modelOverridden = true;
            }
            else {
                warnings.add("rejecting " + PROP_DEPTH_MODEL + "='" + rawModel
                        + "' (not in bundled .tflite asset whitelist), using " + baseAsset);
            }
        }

        // 6. CPU FP16-only scheduling knobs (debug.dreama.depth.nice, debug.dreama.depth.avoidrender).
        // Non-CPU_FP16 routes always keep the exact historic nice (-1) and no render-core exclusion.
        int nice = DEFAULT_DEPTH_THREAD_NICE;
        boolean avoidRenderCore = false;
        if (backend == Backend.CPU_FP16) {
            nice = CPU_FP16_DEFAULT_NICE;
            String rawNice = niceProp != null ? niceProp.trim() : "";
            if (!rawNice.isEmpty()) {
                Integer parsedNice = parseNiceProperty(rawNice);
                if (parsedNice != null) {
                    nice = parsedNice;
                }
                else {
                    warnings.add("ignoring invalid " + PROP_DEPTH_NICE + "='" + rawNice
                            + "' (expected integer -4..10), using " + CPU_FP16_DEFAULT_NICE);
                }
            }
            String rawAvoid = avoidRenderProp != null ? avoidRenderProp.trim() : "";
            if (!rawAvoid.isEmpty()) {
                Boolean parsedAvoid = parseFlagProperty(rawAvoid);
                if (parsedAvoid != null) {
                    avoidRenderCore = parsedAvoid;
                }
                else {
                    warnings.add("ignoring invalid " + PROP_DEPTH_AVOID_RENDER + "='" + rawAvoid
                            + "' (expected 0|1), using 0");
                }
            }
        }

        // 7. Derive input size from the model's tensor shape in debug builds
        DepthSize size = null;
        if (sizeReader != null) {
            DepthSize probed = sizeReader.read(asset);
            if (isDepthSizeValid(probed)) {
                size = probed;
            }
            else if (modelOverridden) {
                warnings.add("model override '" + asset + "' has unreadable or unsupported "
                        + "input shape (" + probed + "), falling back to " + baseAsset);
                asset = baseAsset;
                modelOverridden = false;
                DepthSize retry = sizeReader.read(asset);
                if (isDepthSizeValid(retry)) {
                    size = retry;
                }
            }
            else if (probed != null) {
                warnings.add("model '" + asset + "' reported unsupported size " + probed
                        + ", keeping fallback size " + baseFallbackSize);
            }
        }
        if (size == null) {
            size = baseFallbackSize;
        }

        // 8. Build the runtime fallback route when CPU_FP16 is active
        Route runtimeFallback = null;
        if (backend == Backend.CPU_FP16) {
            DepthSize fallbackSize = nonFp16Fallback.asset.equals(asset)
                    ? size
                    : probeValidSize(nonFp16Fallback.asset, nonFp16Fallback.size, sizeReader);
            runtimeFallback = fallbackSize.equals(nonFp16Fallback.size)
                    ? nonFp16Fallback
                    : new Route(nonFp16Fallback.asset, fallbackSize, nonFp16Fallback.backend,
                                nonFp16Fallback.threads, DEFAULT_DEPTH_THREAD_NICE, false, null);
        }

        Route resolvedDefault = templateDefault;
        if (templateDefault.backend == Backend.CPU_FP16 && defaultThreads != templateDefault.threads) {
            resolvedDefault = new Route(templateDefault.asset, templateDefault.size,
                    Backend.CPU_FP16, defaultThreads, CPU_FP16_DEFAULT_NICE, false,
                    runtimeFallback != null ? runtimeFallback : nonFp16Fallback);
        }

        Route resolved = new Route(asset, size, backend, threads, nice, avoidRenderCore,
                runtimeFallback);
        return new ResolvedRoute(resolved, resolvedDefault, backendOverridden, modelOverridden,
                warnings);
    }

    private static DepthSize probeValidSize(String asset, DepthSize fallback,
                                            ModelSizeReader sizeReader) {
        if (sizeReader != null) {
            DepthSize probed = sizeReader.read(asset);
            if (isDepthSizeValid(probed)) {
                return probed;
            }
        }
        return fallback;
    }

    /** Debug builds only: reads a system property via android.os.SystemProperties. */
    private static String readDebugSystemProperty(String name) {
        if (!BuildConfig.DEBUG) {
            return "";
        }
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            String v = (String) sp.getMethod("get", String.class, String.class)
                    .invoke(null, name, "");
            return v != null ? v.trim() : "";
        }
        catch (Throwable ignored) {
            return "";
        }
    }

    @Override
    public boolean initialize(Context context, ByteBuffer[] inputBuffers,
                              ByteBuffer[] outputBuffers) {
        if (isCancelled()) {
            return false;
        }
        long start = SystemClock.elapsedRealtime();
        int pairs = Math.min(inputBuffers.length, outputBuffers.length);
        if (pairs == 0) {
            LimeLog.severe("No depth staging handed over");
            return false;
        }
        inputs = new ByteBuffer[pairs];
        outputs = new ByteBuffer[pairs];
        for (int i = 0; i < pairs; i++) {
            inputs[i] = inputBuffers[i].order(ByteOrder.nativeOrder());
            outputs[i] = outputBuffers[i].order(ByteOrder.nativeOrder());
            if (!stagingFits(inputs[i].capacity(), outputs[i].capacity(), route.size)) {
                LimeLog.severe("Depth staging is " + inputs[i].capacity() + " and "
                        + outputs[i].capacity() + " bytes, not a " + route.size + " map's");
                return false;
            }
        }
        usePair(0);

        activeAsset = route.asset;
        activeSize = route.size;
        if (isCancelled()) {
            return false;
        }
        try {
            model = loadModel(context, activeAsset);
        }
        catch (IOException e) {
            LimeLog.severe("Depth model asset unreadable: " + activeAsset + ": " + e.getMessage());
            return false;
        }
        if (isCancelled() || !buildInterpreter(context)) {
            release();
            return false;
        }
        if (isCancelled()) {
            release();
            return false;
        }
        loadMs = SystemClock.elapsedRealtime() - start;

        int[] inputShape = interpreter.getInputTensor(0).shape();
        int[] outputShape = interpreter.getOutputTensor(0).shape();
        LimeLog.info("Depth model loaded in " + loadMs + " ms, " + activeAsset + " on "
                + runtimeLabel() + ", kernel cache " + (kernelCache ? "on" : "off") + ", input "
                + shapeToString(inputShape) + " output " + shapeToString(outputShape));

        if (!inputFits(inputShape, activeSize) || !outputFits(outputShape, activeSize)) {
            LimeLog.severe("Depth model shape mismatch: input " + shapeToString(inputShape)
                    + " and output " + shapeToString(outputShape) + " for a " + activeSize
                    + " map");
            release();
            return false;
        }

        if (!activeSize.equals(route.size)) {
            fallbackInput = ByteBuffer.allocateDirect(activeSize.pixels() * 3 * 4)
                    .order(ByteOrder.nativeOrder());
            fallbackOutput = ByteBuffer.allocateDirect(activeSize.pixels() * 4)
                    .order(ByteOrder.nativeOrder());
            LimeLog.info("Depth fallback model runs at " + activeSize
                    + " (resampling staging " + route.size + ")");
        }

        for (int i = 0; i < WARMUP_RUNS; i++) {
            if (isCancelled() || !estimate()) {
                release();
                return false;
            }
        }
        if (isCancelled()) {
            release();
            return false;
        }
        float avgBenchMs = benchmark(interpreter, BENCHMARK_RUNS);
        if (isCancelled() || avgBenchMs < 0.0f) {
            release();
            return false;
        }
        LimeLog.info("Depth model warmup done, " + runtimeLabel() + " inference "
                + String.format(Locale.US, "%.1f", avgBenchMs)
                + " ms avg over " + BENCHMARK_RUNS + " runs");

        if (gpuAccelerated && BENCHMARK_CPU && !isCancelled()) {
            benchmarkCpuForComparison();
        }
        return !isCancelled();
    }

    /**
     * Builds the interpreter on the route's runtime. For CPU FP16, attempts
     * XNNPACK with {@code TFLITE_XNNPACK_DELEGATE_FLAG_FORCE_FP16} first and
     * falls back cleanly to the route's runtime fallback (the existing GPU route
     * for local playback, or gen1 CPU 256 int8dr for PC streaming), restoring
     * affinity and logging a warning + FileLog event.
     */
    private boolean buildInterpreter(final Context context) {
        return buildWithFallback(route, new RouteBuilder() {
            @Override
            public boolean buildCpuFp16(Route target) {
                return buildOnCpuDelegate(target.threads, true);
            }

            @Override
            public boolean buildFallback(Route fallback) {
                if (isCancelled()) {
                    return false;
                }
                if (route.backend == Backend.CPU_FP16) {
                    restoreAffinityIfModified();
                    if (!fallback.asset.equals(activeAsset)) {
                        try {
                            model = loadModel(context, fallback.asset);
                        }
                        catch (IOException e) {
                            LimeLog.severe("Fallback depth model asset unreadable: "
                                    + fallback.asset + ": " + e.getMessage());
                            return false;
                        }
                    }
                    activeAsset = fallback.asset;
                    activeSize = fallback.size;
                }
                return buildForRoute(context, fallback);
            }

            @Override
            public String lastCpuFp16Error() {
                return lastCpuDelegateError;
            }

            @Override
            public String activeRuntimeDescription() {
                return activeAsset + " on " + runtimeLabel();
            }
        }, DEFAULT_FALLBACK_LOG);
    }

    /**
     * Executes CPU FP16 interpreter build with fallback to {@link #runtimeFallbackRoute},
     * emitting a warning and a {@link FileLog} event on failure before continuing on
     * the fallback route (GPU for local playback).
     */
    static boolean buildWithFallback(Route route, RouteBuilder builder, FallbackLog log) {
        if (route.backend != Backend.CPU_FP16) {
            return builder.buildFallback(route);
        }
        if (builder.buildCpuFp16(route)) {
            return true;
        }
        Route fallback = runtimeFallbackRoute(route);
        String why = builder.lastCpuFp16Error();
        String detail = (why != null && !why.isEmpty()) ? why : "interpreter build failed";
        log.warning("CPU FP16 failed to build for " + route.asset
                + " (" + detail + "), falling back to " + fallback.label());
        boolean ok = builder.buildFallback(fallback);
        log.event("depth cpu16 fallback: " + route.label() + " (" + detail + ") -> "
                + (ok ? builder.activeRuntimeDescription() : "failed"));
        return ok;
    }

    private boolean buildForRoute(Context context, Route target) {
        if (usesCpuDelegate(target)) {
            if (buildOnCpuDelegate(target.threads, false)) {
                return true;
            }
            restoreAffinityIfModified();
        }

        if (target.gpu) {
            return buildOnGpuWithCpuFallback(context, target);
        }
        return buildOnDefaultCpu(DEFAULT_PATH_THREADS);
    }

    /** The session's normal default route used if CPU_FP16 fails at Interpreter build time. */
    static Route runtimeFallbackRoute(Route route) {
        if (route.fallbackRoute != null) {
            return route.fallbackRoute;
        }
        return route.fallbackToGpu ? ZIPDEPTH.route(false) : ZIPDEPTH.route(true);
    }

    private boolean buildOnGpuWithCpuFallback(Context context, Route target) {
        Interpreter.Options options = new Interpreter.Options();
        useGpu(context, options, target.asset);
        try {
            interpreter = new Interpreter(model, options);
            return true;
        }
        catch (Exception e) {
            LimeLog.warning("Depth model failed to load on " + runtimeLabel() + ": "
                    + e.getMessage());
            releaseDelegate();
            return buildOnDefaultCpu(fallbackThreads(target));
        }
    }

    private boolean buildOnDefaultCpu(int threads) {
        try {
            Interpreter.Options cpuOptions = new Interpreter.Options();
            useCpu(cpuOptions, threads);
            interpreter = new Interpreter(model, cpuOptions);
            return true;
        }
        catch (Exception e) {
            LimeLog.severe("Depth model failed to load: " + e.getMessage());
            return false;
        }
    }

    /** Whether a route runs on an XNNPACK delegate of its own rather than the default path. */
    static boolean usesCpuDelegate(Route route) {
        return route.backend == Backend.CPU_FP16
                || (route.backend == Backend.CPU && route.threads > 1);
    }

    /** What the default path is asked for once the route's first choice has failed to load. */
    static int fallbackThreads(Route route) {
        return (route.gpu || route.fallbackToGpu) ? FALLBACK_CPU_THREADS : DEFAULT_PATH_THREADS;
    }

    /**
     * Builds the interpreter on a custom XNNPACK delegate (with optional
     * FORCE_FP16). Applies render-core affinity exclusion only when explicitly
     * requested for CPU FP16 ({@code debug.dreama.depth.avoidrender=1}), and
     * restores affinity on any failure path.
     */
    private boolean buildOnCpuDelegate(int threads, boolean forceFp16) {
        lastCpuDelegateError = null;
        String modeLabel = forceFp16 ? "XNNPACK FP16" : "XNNPACK";
        if (forceFp16 && route.avoidRenderCore && avoidCpu >= 0) {
            if (XnnpackDelegate.excludeCpu(avoidCpu, threads)) {
                affinityModified = true;
            }
        }
        cpuDelegate = XnnpackDelegate.create(threads, forceFp16);
        if (cpuDelegate == null) {
            String why = XnnpackDelegate.lastError();
            lastCpuDelegateError = why;
            LimeLog.warning("No " + modeLabel + " delegate on " + threadCount(threads)
                    + (why != null ? " (" + why + ")" : ""));
            restoreAffinityIfModified();
            return false;
        }
        Interpreter.Options options = new Interpreter.Options();
        // For the few ops the delegate leaves behind
        options.setNumThreads(threads);
        // In place of the default delegate, not beside it
        options.setUseXNNPACK(false);
        options.addDelegate(cpuDelegate);
        try {
            interpreter = new Interpreter(model, options);
        }
        catch (Exception e) {
            lastCpuDelegateError = e.getMessage();
            LimeLog.warning("Depth model failed to load on " + modeLabel + " delegate on "
                    + threadCount(threads) + ": " + e.getMessage());
            releaseDelegate();
            restoreAffinityIfModified();
            return false;
        }
        gpuAccelerated = false;
        cpuFp16Active = forceFp16;
        kernelCache = false;
        cpuThreads = threads;
        return true;
    }

    private void restoreAffinityIfModified() {
        if (affinityModified) {
            XnnpackDelegate.restoreAffinity();
            affinityModified = false;
        }
    }

    private void useGpu(Context context, Interpreter.Options options, String asset) {
        // The compatibility list is a shipped allowlist of known device and
        // driver strings, not a capability check, and headsets are not on it.
        // Log what it thinks but ignore it: the only real test is creating
        // the delegate and seeing whether the model loads.
        CompatibilityList compatibility = new CompatibilityList();
        LimeLog.info("Depth model: GPU allowlist says "
                + compatibility.isDelegateSupportedOnThisDevice() + ", trying the delegate anyway");

        try {
            GpuDelegateFactory.Options gpuOptions = new GpuDelegateFactory.Options();
            // fp16 math, which is what the model already carries
            gpuOptions.setPrecisionLossAllowed(true);
            gpuOptions.setInferencePreference(
                    GpuDelegateFactory.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED);
            String cacheDir = kernelCacheDir(context);
            if (cacheDir != null) {
                gpuOptions.setSerializationParams(cacheDir,
                        kernelToken(asset, model.capacity()));
                kernelCache = true;
            }
            gpuDelegate = new GpuDelegate(gpuOptions);
            options.addDelegate(gpuDelegate);
            gpuAccelerated = true;
            cpuFp16Active = false;
        }
        catch (Exception e) {
            LimeLog.warning("GPU delegate creation failed, using CPU: " + e.getMessage());
            useCpu(options, FALLBACK_CPU_THREADS);
        }
    }

    private void useCpu(Interpreter.Options options, int threads) {
        gpuAccelerated = false;
        cpuFp16Active = false;
        kernelCache = false;
        cpuThreads = threads;
        options.setNumThreads(threads);
        // Already the default for a float model, asked for so it stays that
        // way. XNNPACK is also what has kernels for int8 dynamic range weights.
        options.setUseXNNPACK(true);
    }

    /**
     * What the delegate checks its kernel cache against: the asset's name and
     * its size in bytes, so a changed asset never reads back the kernels of
     * the one before it.
     */
    static String kernelToken(String asset, int bytes) {
        return asset.substring(asset.lastIndexOf('/') + 1) + "-" + bytes;
    }

    // Null if the folder cannot be made, which only costs the compile again
    private static String kernelCacheDir(Context context) {
        File dir = new File(context.getCacheDir(), KERNEL_CACHE_DIR);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            LimeLog.warning("No depth kernel cache at " + dir);
            return null;
        }
        return dir.getAbsolutePath();
    }

    /** Whether a model input is one RGB image of this size, rows then columns. */
    static boolean inputFits(int[] shape, DepthSize size) {
        return shape != null && shape.length == 4 && shape[0] == 1 && shape[1] == size.height
                && shape[2] == size.width && shape[3] == 3;
    }

    /**
     * Whether a model output is one value per pixel of this size, rows then
     * columns. Axes of 1 are ignored, so 1xHxW, 1xHxWx1 and 1x1xHxW all fit;
     * each lays the values out the same way.
     */
    static boolean outputFits(int[] shape, DepthSize size) {
        if (shape == null) {
            return false;
        }
        int[] kept = new int[2];
        int count = 0;
        for (int dim : shape) {
            if (dim == 1) {
                continue;
            }
            if (count == 2) {
                return false;
            }
            kept[count++] = dim;
        }
        return count == 2 && kept[0] == size.height && kept[1] == size.width;
    }

    /** Whether the staging the renderer handed over holds a map of this size. */
    static boolean stagingFits(int inputBytes, int outputBytes, DepthSize size) {
        return inputBytes == size.pixels() * 3 * 4 && outputBytes == size.pixels() * 4;
    }

    /** Full-capacity native-order FloatBuffer view regardless of stale position/limit. */
    private static FloatBuffer clearedFloatView(ByteBuffer buf) {
        ByteBuffer dup = buf.duplicate();
        dup.clear();
        return dup.order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    /**
     * Bilinear resample for RGB float32 images when a runtime CPU_FP16 fallback
     * loads a differently sized default model (e.g. 256x256 int8dr behind 512x288
     * staging).
     */
    static void resampleRgb(ByteBuffer srcBytes, int srcW, int srcH,
                            ByteBuffer dstBytes, int dstW, int dstH) {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) {
            return;
        }
        FloatBuffer src = clearedFloatView(srcBytes);
        FloatBuffer dst = clearedFloatView(dstBytes);
        if (src.capacity() < srcW * srcH * 3 || dst.capacity() < dstW * dstH * 3) {
            LimeLog.severe("resampleRgb staging mismatch: src=" + src.capacity()
                    + " need " + (srcW * srcH * 3) + ", dst=" + dst.capacity()
                    + " need " + (dstW * dstH * 3));
            return;
        }
        float scaleX = srcW / (float) dstW;
        float scaleY = srcH / (float) dstH;
        for (int y = 0; y < dstH; y++) {
            float fy = (y + 0.5f) * scaleY - 0.5f;
            int y0 = Math.max(0, Math.min(srcH - 1, (int) Math.floor(fy)));
            int y1 = Math.min(srcH - 1, y0 + 1);
            float wy = Math.max(0.0f, Math.min(1.0f, fy - y0));
            int row0 = y0 * srcW * 3;
            int row1 = y1 * srcW * 3;
            int dstRow = y * dstW * 3;
            for (int x = 0; x < dstW; x++) {
                float fx = (x + 0.5f) * scaleX - 0.5f;
                int x0 = Math.max(0, Math.min(srcW - 1, (int) Math.floor(fx)));
                int x1 = Math.min(srcW - 1, x0 + 1);
                float wx = Math.max(0.0f, Math.min(1.0f, fx - x0));
                int i00 = row0 + x0 * 3;
                int i01 = row0 + x1 * 3;
                int i10 = row1 + x0 * 3;
                int i11 = row1 + x1 * 3;
                int outIdx = dstRow + x * 3;
                for (int c = 0; c < 3; c++) {
                    float top = src.get(i00 + c) + wx * (src.get(i01 + c) - src.get(i00 + c));
                    float bot = src.get(i10 + c) + wx * (src.get(i11 + c) - src.get(i10 + c));
                    dst.put(outIdx + c, top + wy * (bot - top));
                }
            }
        }
    }

    /** Bilinear resample for single-channel float32 depth maps on size-mismatched fallback. */
    static void resampleDepth(ByteBuffer srcBytes, int srcW, int srcH,
                              ByteBuffer dstBytes, int dstW, int dstH) {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) {
            return;
        }
        FloatBuffer src = clearedFloatView(srcBytes);
        FloatBuffer dst = clearedFloatView(dstBytes);
        if (src.capacity() < srcW * srcH || dst.capacity() < dstW * dstH) {
            LimeLog.severe("resampleDepth staging mismatch: src=" + src.capacity()
                    + " need " + (srcW * srcH) + ", dst=" + dst.capacity()
                    + " need " + (dstW * dstH));
            return;
        }
        float scaleX = srcW / (float) dstW;
        float scaleY = srcH / (float) dstH;
        for (int y = 0; y < dstH; y++) {
            float fy = (y + 0.5f) * scaleY - 0.5f;
            int y0 = Math.max(0, Math.min(srcH - 1, (int) Math.floor(fy)));
            int y1 = Math.min(srcH - 1, y0 + 1);
            float wy = Math.max(0.0f, Math.min(1.0f, fy - y0));
            int row0 = y0 * srcW;
            int row1 = y1 * srcW;
            int dstRow = y * dstW;
            for (int x = 0; x < dstW; x++) {
                float fx = (x + 0.5f) * scaleX - 0.5f;
                int x0 = Math.max(0, Math.min(srcW - 1, (int) Math.floor(fx)));
                int x1 = Math.min(srcW - 1, x0 + 1);
                float wx = Math.max(0.0f, Math.min(1.0f, fx - x0));
                float top = src.get(row0 + x0) + wx * (src.get(row0 + x1) - src.get(row0 + x0));
                float bot = src.get(row1 + x0) + wx * (src.get(row1 + x1) - src.get(row1 + x0));
                dst.put(dstRow + x, top + wy * (bot - top));
            }
        }
    }

    private ByteBuffer modelInputBuffer() {
        return fallbackInput != null ? fallbackInput : input;
    }

    private ByteBuffer modelOutputBuffer() {
        return fallbackOutput != null ? fallbackOutput : output;
    }

    private void benchmarkCpuForComparison() {
        Interpreter cpu = null;
        try {
            Interpreter.Options options = new Interpreter.Options();
            options.setNumThreads(FALLBACK_CPU_THREADS);
            cpu = new Interpreter(model, options);
            ByteBuffer inBuf = modelInputBuffer();
            ByteBuffer outBuf = modelOutputBuffer();
            for (int i = 0; i < WARMUP_RUNS; i++) {
                inBuf.clear();
                outBuf.clear();
                cpu.run(inBuf, outBuf);
            }
            inBuf.clear();
            outBuf.clear();
            LimeLog.info("Depth model CPU reference: "
                    + String.format(Locale.US, "%.1f", benchmark(cpu, CPU_BENCHMARK_RUNS))
                    + " ms avg over " + CPU_BENCHMARK_RUNS + " runs");
        }
        catch (Exception e) {
            LimeLog.warning("CPU reference benchmark failed: " + e.getMessage());
        }
        finally {
            if (cpu != null) {
                cpu.close();
            }
        }
    }

    private float benchmark(Interpreter target, int runs) {
        ByteBuffer inBuf = modelInputBuffer();
        ByteBuffer outBuf = modelOutputBuffer();
        long total = 0;
        for (int i = 0; i < runs; i++) {
            if (isCancelled()) {
                inBuf.clear();
                outBuf.clear();
                return -1.0f;
            }
            long start = System.nanoTime();
            inBuf.clear();
            outBuf.clear();
            target.run(inBuf, outBuf);
            total += System.nanoTime() - start;
        }
        inBuf.clear();
        outBuf.clear();
        return total / (float) runs / 1000000.0f;
    }

    static String shapeToString(int[] shape) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < shape.length; i++) {
            sb.append(i == 0 ? "" : "x").append(shape[i]);
        }
        return sb.toString();
    }

    private static MappedByteBuffer loadModel(Context context, String asset) throws IOException {
        AssetFileDescriptor fd = context.getAssets().openFd(asset);
        try {
            FileInputStream stream = new FileInputStream(fd.getFileDescriptor());
            try {
                return stream.getChannel().map(FileChannel.MapMode.READ_ONLY,
                        fd.getStartOffset(), fd.getDeclaredLength());
            }
            finally {
                stream.close();
            }
        }
        finally {
            fd.close();
        }
    }

    private void usePair(int pair) {
        input = inputs[pair];
        output = outputs[pair];
    }

    /**
     * Runs the model on a pair. The renderer never writes either of a pair's
     * buffers while the model has it, so nothing here has to guard them.
     */
    @Override
    public boolean estimate(int pair) {
        if (inputs == null || pair < 0 || pair >= inputs.length) {
            return false;
        }
        usePair(pair);
        return estimate();
    }

    private boolean estimate() {
        if (interpreter == null) {
            return false;
        }
        long start = System.nanoTime();
        try {
            if (fallbackInput != null && fallbackOutput != null) {
                resampleRgb(input, route.size.width, route.size.height,
                        fallbackInput, activeSize.width, activeSize.height);
                fallbackInput.clear();
                fallbackOutput.clear();
                interpreter.run(fallbackInput, fallbackOutput);
                resampleDepth(fallbackOutput, activeSize.width, activeSize.height,
                        output, route.size.width, route.size.height);
                fallbackInput.clear();
                fallbackOutput.clear();
                output.clear();
            }
            else {
                input.clear();
                output.clear();
                interpreter.run(input, output);
                input.clear();
                output.clear();
            }
        }
        catch (Exception e) {
            LimeLog.severe("Depth inference failed: " + e.getMessage());
            return false;
        }
        lastInferenceNs = System.nanoTime() - start;
        return true;
    }

    @Override
    public float getLastInferenceMs() {
        return lastInferenceNs / 1000000.0f;
    }

    @Override
    public boolean isGpuAccelerated() {
        return gpuAccelerated;
    }

    /** Whether this source is actively running on the XNNPACK FORCE_FP16 delegate. */
    public boolean isCpuFp16Active() {
        return cpuFp16Active;
    }

    /** The asset file name actually running (may differ from route.asset after fallback). */
    public String activeAsset() {
        return activeAsset;
    }

    /** The model dimensions actually running (may differ from route.size after fallback). */
    public DepthSize activeSize() {
        return activeSize;
    }

    /** gpu, cpu fp16, or cpu with its thread count, whichever the model really runs on. */
    public String runtimeLabel() {
        if (gpuAccelerated) {
            return "gpu";
        }
        if (cpuFp16Active) {
            return "cpu fp16 (" + threadCount(cpuThreads) + ")";
        }
        return "cpu (" + threadCount(cpuThreads) + ")";
    }

    @Override
    public String stageLabel() {
        return formatStageLabel(gpuAccelerated, cpuFp16Active, cpuThreads);
    }

    static String formatStageLabel(boolean gpu, boolean cpuFp16, int threads) {
        if (gpu) {
            return "GPU";
        }
        if (cpuFp16) {
            return "CPU FP16, " + threadCount(threads);
        }
        return "CPU, " + threadCount(threads);
    }

    static String threadCount(int threads) {
        return threads + (threads == 1 ? " thread" : " threads");
    }

    /** How long the model took to map and build, kernel compile or cache read included. */
    public long getLoadMs() {
        return loadMs;
    }

    private void releaseDelegate() {
        if (gpuDelegate != null) {
            gpuDelegate.close();
            gpuDelegate = null;
        }
        if (cpuDelegate != null) {
            cpuDelegate.close();
            cpuDelegate = null;
        }
    }

    @Override
    public void release() {
        if (interpreter != null) {
            interpreter.close();
            interpreter = null;
        }
        releaseDelegate();
        restoreAffinityIfModified();
    }
}
