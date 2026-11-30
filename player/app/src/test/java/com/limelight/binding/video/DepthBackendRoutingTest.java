package com.limelight.binding.video;

import com.limelight.preferences.PreferenceConfiguration;

import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for depth backend routing: Gen 1 local CPU FP16 default, big-core
 * thread detection, the {@code list_vr_depth_backend} user setting, depth-thread
 * GPU fallback, debug-property overrides, bundled-asset model whitelist,
 * thread/nice/avoidrender knobs, and TFLite tensor-shape inspection.
 */
public class DepthBackendRoutingTest {

    private static final List<String> BUNDLED = Arrays.asList(
            "zipdepth_512x288_fp16.tflite",
            "zipdepth_256_int8dr.tflite",
            "midas_v21_small_256_fp16.tflite",
            "base_448x256_fp16.tflite",
            "base_384x224_fp16.tflite"
    );

    private static MidasDepthSource.ModelSizeReader fixedSizes() {
        final Map<String, DepthSize> sizes = new HashMap<>();
        sizes.put("zipdepth_512x288_fp16.tflite", new DepthSize(512, 288));
        sizes.put("zipdepth_256_int8dr.tflite", DepthSize.square(256));
        sizes.put("midas_v21_small_256_fp16.tflite", DepthSize.square(256));
        sizes.put("base_448x256_fp16.tflite", new DepthSize(448, 256));
        sizes.put("base_384x224_fp16.tflite", new DepthSize(384, 224));
        return sizes::get;
    }

    private static Map<Integer, Long> pico4Freqs() {
        // XR2 Gen 1 (kona) 4+3+1 layout: 4 little (1.80 GHz), 3 big (2.42 GHz), 1 prime (2.84 GHz)
        Map<Integer, Long> freqs = new HashMap<>();
        for (int i = 0; i < 4; i++) {
            freqs.put(i, 1804800L);
        }
        for (int i = 4; i < 7; i++) {
            freqs.put(i, 2419200L);
        }
        freqs.put(7, 2841600L);
        return freqs;
    }

    private static Set<Integer> cpuSet(int... cpus) {
        Set<Integer> set = new LinkedHashSet<>();
        for (int cpu : cpus) {
            set.add(cpu);
        }
        return set;
    }

    // --- Default routes & release-build guarantees ---

    @Test
    public void unsetPropertiesPreserveExactDefaultBehaviour() {
        AtomicInteger whitelistCalls = new AtomicInteger();
        AtomicInteger bigCoreCalls = new AtomicInteger();
        MidasDepthSource.AssetWhitelistSupplier countingWhitelist = () -> {
            whitelistCalls.incrementAndGet();
            return BUNDLED;
        };
        MidasDepthSource.CpuFp16ThreadsSupplier countingBigCores = () -> {
            bigCoreCalls.incrementAndGet();
            return 4;
        };

        // Gen 1 local playback (PICO 4): CPU FP16 512x288, 4 threads, nice +1,
        // no core exclusion, runtime fallback = same-size GPU route
        MidasDepthSource.ResolvedRoute picoLocal = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "", "", "", "", "", countingWhitelist, fixedSizes(), countingBigCores);
        assertEquals(MidasDepthSource.Backend.CPU_FP16, picoLocal.route.backend);
        assertFalse(picoLocal.route.gpu);
        assertTrue(picoLocal.route.fallbackToGpu);
        assertEquals("zipdepth_512x288_fp16.tflite", picoLocal.route.asset);
        assertEquals(new DepthSize(512, 288), picoLocal.route.size);
        assertEquals(4, picoLocal.route.threads);
        assertEquals(MidasDepthSource.CPU_FP16_DEFAULT_NICE, picoLocal.route.nice);
        assertFalse(picoLocal.route.avoidRenderCore);
        assertEquals("gen1 local (cpu16)", picoLocal.routeSummary());
        assertFalse(picoLocal.backendOverridden);
        assertTrue(picoLocal.warnings.isEmpty());
        MidasDepthSource.Route localFb = MidasDepthSource.runtimeFallbackRoute(picoLocal.route);
        assertEquals(MidasDepthSource.Backend.GPU, localFb.backend);
        assertEquals(picoLocal.route.asset, localFb.asset);
        assertEquals(picoLocal.route.size, localFb.size);
        assertEquals(1, bigCoreCalls.get());

        // Gen 1 PC streaming: CPU int8dr 256x256 on 2 threads, historic nice -1, no render-core exclusion
        MidasDepthSource.ResolvedRoute picoStream = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, false,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                null, null, null, null, null, countingWhitelist, fixedSizes(), countingBigCores);
        assertEquals(MidasDepthSource.Backend.CPU, picoStream.route.backend);
        assertFalse(picoStream.route.gpu);
        assertEquals("zipdepth_256_int8dr.tflite", picoStream.route.asset);
        assertEquals(DepthSize.square(256), picoStream.route.size);
        assertEquals(2, picoStream.route.threads);
        assertEquals(MidasDepthSource.DEFAULT_DEPTH_THREAD_NICE, picoStream.route.nice);
        assertFalse(picoStream.route.avoidRenderCore);
        assertEquals("gen1 (cpu)", picoStream.routeSummary());
        assertTrue(picoStream.warnings.isEmpty());

        // Gen 2 local playback: GPU 512x288, historic nice -1
        MidasDepthSource.ResolvedRoute gen2Local = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, false, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "", "", "", "", "", countingWhitelist, fixedSizes(), countingBigCores);
        assertEquals(MidasDepthSource.Backend.GPU, gen2Local.route.backend);
        assertEquals("zipdepth_512x288_fp16.tflite", gen2Local.route.asset);
        assertEquals(new DepthSize(512, 288), gen2Local.route.size);
        assertEquals(MidasDepthSource.DEFAULT_DEPTH_THREAD_NICE, gen2Local.route.nice);
        assertFalse(gen2Local.route.avoidRenderCore);
        assertEquals("gen2 (gpu)", gen2Local.routeSummary());

        // Gen 2 PC streaming: GPU 512x288
        MidasDepthSource.ResolvedRoute gen2Stream = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, false, false,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "", "", "", "", "", countingWhitelist, fixedSizes(), countingBigCores);
        assertEquals(MidasDepthSource.Backend.GPU, gen2Stream.route.backend);
        assertEquals("zipdepth_512x288_fp16.tflite", gen2Stream.route.asset);
        assertEquals(MidasDepthSource.DEFAULT_DEPTH_THREAD_NICE, gen2Stream.route.nice);
        assertFalse(gen2Stream.route.avoidRenderCore);
        assertEquals("gen2 (gpu)", gen2Stream.routeSummary());

        // MiDaS stays on GPU even when gen1 && localMedia
        MidasDepthSource.ResolvedRoute midasLocal = MidasDepthSource.resolveRoute(
                MidasDepthSource.MIDAS, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "", "", "", "", "", countingWhitelist, fixedSizes(), countingBigCores);
        assertEquals(MidasDepthSource.Backend.GPU, midasLocal.route.backend);
        assertEquals("midas_v21_small_256_fp16.tflite", midasLocal.route.asset);
        assertEquals(DepthSize.square(256), midasLocal.route.size);
        assertEquals(MidasDepthSource.DEFAULT_DEPTH_THREAD_NICE, midasLocal.route.nice);
        assertEquals("gen2 (gpu)", midasLocal.routeSummary());

        // Non-CPU_FP16 routes never read CPU topology; unset model never enumerates APK assets
        assertEquals(1, bigCoreCalls.get());
        assertEquals(0, whitelistCalls.get());
    }

    @Test
    public void releaseBuildIgnoresAllDebugProperties() {
        AtomicInteger whitelistCalls = new AtomicInteger();
        AtomicInteger sizeReaderCalls = new AtomicInteger();
        MidasDepthSource.ModelSizeReader countingSizes = asset -> {
            sizeReaderCalls.incrementAndGet();
            return fixedSizes().read(asset);
        };
        MidasDepthSource.AssetWhitelistSupplier countingWhitelist = () -> {
            whitelistCalls.incrementAndGet();
            return BUNDLED;
        };

        // Gen 1 local release build: defaults to CPU FP16 (ignoring debug backend/threads/model/nice/avoidrender)
        MidasDepthSource.ResolvedRoute gen1Local = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, false,
                "gpu", "2", "base_448x256_fp16.tflite", "5", "1",
                countingWhitelist, countingSizes, () -> 4);
        assertEquals(MidasDepthSource.Backend.CPU_FP16, gen1Local.route.backend);
        assertEquals("zipdepth_512x288_fp16.tflite", gen1Local.route.asset);
        assertEquals(new DepthSize(512, 288), gen1Local.route.size);
        assertEquals(4, gen1Local.route.threads);
        assertEquals(MidasDepthSource.CPU_FP16_DEFAULT_NICE, gen1Local.route.nice);
        assertFalse(gen1Local.route.avoidRenderCore);
        assertFalse(gen1Local.backendOverridden);
        assertFalse(gen1Local.modelOverridden);
        assertEquals("gen1 local (cpu16)", gen1Local.routeSummary());
        MidasDepthSource.Route fb = MidasDepthSource.runtimeFallbackRoute(gen1Local.route);
        assertEquals(MidasDepthSource.Backend.GPU, fb.backend);
        assertEquals("zipdepth_512x288_fp16.tflite", fb.asset);
        assertEquals(new DepthSize(512, 288), fb.size);

        // Gen 1 PC streaming release build: stays int8dr 256 on 2 threads
        MidasDepthSource.ResolvedRoute gen1Stream = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, false,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, false,
                "cpu16", "4", "base_448x256_fp16.tflite", "5", "1",
                countingWhitelist, countingSizes, () -> 4);
        assertEquals(MidasDepthSource.Backend.CPU, gen1Stream.route.backend);
        assertEquals("zipdepth_256_int8dr.tflite", gen1Stream.route.asset);
        assertEquals(DepthSize.square(256), gen1Stream.route.size);
        assertEquals(2, gen1Stream.route.threads);
        assertEquals(MidasDepthSource.DEFAULT_DEPTH_THREAD_NICE, gen1Stream.route.nice);
        assertEquals("gen1 (cpu)", gen1Stream.routeSummary());

        // Gen 2 local release build: stays GPU 512x288
        MidasDepthSource.ResolvedRoute gen2Local = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, false, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, false,
                "cpu16", "4", "base_448x256_fp16.tflite", "5", "1",
                countingWhitelist, countingSizes, () -> 4);
        assertEquals(MidasDepthSource.Backend.GPU, gen2Local.route.backend);
        assertEquals("zipdepth_512x288_fp16.tflite", gen2Local.route.asset);
        assertEquals(new DepthSize(512, 288), gen2Local.route.size);
        assertEquals("gen2 (gpu)", gen2Local.routeSummary());

        // Release builds never enumerate APK assets or map .tflite headers to read shapes
        assertEquals(0, whitelistCalls.get());
        assertEquals(0, sizeReaderCalls.get());
    }

    // --- Big-core thread detection ---

    @Test
    public void bigCoreThreadCountMatchesTopologyAllowedSetAndFallbackRules() {
        // PICO 4 layout 4+3+1 with all 8 CPUs allowed -> 4 big cores -> 4 threads
        assertEquals(4, MidasDepthSource.computeCpuFp16Threads(
                pico4Freqs(), cpuSet(0, 1, 2, 3, 4, 5, 6, 7)));

        // Device exposing only 3 big cores (prime core reserved out of allowed set) -> 3 threads
        assertEquals(3, MidasDepthSource.computeCpuFp16Threads(
                pico4Freqs(), cpuSet(0, 1, 2, 3, 4, 5, 6)));
        // Device whose app cpuset exposes only the 3 big cores -> 3 threads
        assertEquals(3, MidasDepthSource.computeCpuFp16Threads(
                pico4Freqs(), cpuSet(4, 5, 6)));
        // 4+3 topology (no prime core) -> 3 threads
        Map<Integer, Long> fourPlusThree = new HashMap<>();
        for (int i = 0; i < 4; i++) {
            fourPlusThree.put(i, 1804800L);
        }
        for (int i = 4; i < 7; i++) {
            fourPlusThree.put(i, 2419200L);
        }
        assertEquals(3, MidasDepthSource.computeCpuFp16Threads(
                fourPlusThree, cpuSet(0, 1, 2, 3, 4, 5, 6)));

        // Never below 2: only 1 big core or only little cores allowed -> 2 threads
        assertEquals(2, MidasDepthSource.computeCpuFp16Threads(
                pico4Freqs(), cpuSet(0, 1, 2, 3, 4)));
        assertEquals(2, MidasDepthSource.computeCpuFp16Threads(
                pico4Freqs(), cpuSet(0, 1, 2, 3)));

        // Capped at 4: 6 big cores -> 4 threads
        Map<Integer, Long> twoPlusSix = new HashMap<>();
        twoPlusSix.put(0, 1800000L);
        twoPlusSix.put(1, 1800000L);
        for (int i = 2; i < 8; i++) {
            twoPlusSix.put(i, 2600000L);
        }
        assertEquals(4, MidasDepthSource.computeCpuFp16Threads(
                twoPlusSix, cpuSet(0, 1, 2, 3, 4, 5, 6, 7)));

        // Unreadable frequencies or allowed set or homogeneous clusters -> 4 threads
        assertEquals(4, MidasDepthSource.computeCpuFp16Threads(null, cpuSet(0, 1, 2, 3)));
        assertEquals(4, MidasDepthSource.computeCpuFp16Threads(Collections.emptyMap(), cpuSet(0, 1, 2, 3)));
        assertEquals(4, MidasDepthSource.computeCpuFp16Threads(pico4Freqs(), null));
        assertEquals(4, MidasDepthSource.computeCpuFp16Threads(pico4Freqs(), Collections.emptySet()));
        Map<Integer, Long> uniform = new HashMap<>();
        for (int i = 0; i < 8; i++) {
            uniform.put(i, 2000000L);
        }
        assertEquals(4, MidasDepthSource.computeCpuFp16Threads(
                uniform, cpuSet(0, 1, 2, 3, 4, 5, 6, 7)));

        // Linux Cpus_allowed_list parser
        assertEquals(cpuSet(0, 1, 2, 3, 4, 5, 6, 7), MidasDepthSource.parseCpuList("0-7"));
        assertEquals(cpuSet(0, 1, 2, 3, 5, 6, 7), MidasDepthSource.parseCpuList("0-3,5-7"));
        assertEquals(cpuSet(4, 5, 6), MidasDepthSource.parseCpuList(" 4-6 "));
        assertNull(MidasDepthSource.parseCpuList(null));
        assertNull(MidasDepthSource.parseCpuList(""));
        assertNull(MidasDepthSource.parseCpuList("not-a-list"));

        // Integrated into resolveRoute: 3-big-core device gets 3 threads in debug and release
        MidasDepthSource.ResolvedRoute releaseThree = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, false,
                "", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 3);
        assertEquals(3, releaseThree.route.threads);
        assertEquals("gen1 local (cpu16)", releaseThree.routeSummary());

        MidasDepthSource.ResolvedRoute debugThree = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 3);
        assertEquals(3, debugThree.route.threads);
        assertEquals("gen1 local (cpu16)", debugThree.routeSummary());
    }

    // --- User setting: 深度计算 (auto / cpu / gpu) & debug override ---

    @Test
    public void userSettingControlsLocalPlaybackOnAnyHeadsetWithoutAffectingPcStreaming() {
        for (boolean debugBuild : new boolean[] { false, true }) {
            // 1. AUTO -> route table default
            MidasDepthSource.ResolvedRoute autoGen1Local = MidasDepthSource.resolveRoute(
                    MidasDepthSource.ZIPDEPTH, true, true,
                    PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, debugBuild,
                    "", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 4);
            assertEquals(MidasDepthSource.Backend.CPU_FP16, autoGen1Local.route.backend);
            assertEquals("gen1 local (cpu16)", autoGen1Local.routeSummary());

            MidasDepthSource.ResolvedRoute autoGen2Local = MidasDepthSource.resolveRoute(
                    MidasDepthSource.ZIPDEPTH, false, true,
                    PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, debugBuild,
                    "", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 4);
            assertEquals(MidasDepthSource.Backend.GPU, autoGen2Local.route.backend);
            assertEquals("gen2 (gpu)", autoGen2Local.routeSummary());

            // 2. CPU (处理器) -> forces CPU FP16 with GPU fallback for ZipDepth local playback on ANY headset
            MidasDepthSource.ResolvedRoute cpuGen2Local = MidasDepthSource.resolveRoute(
                    MidasDepthSource.ZIPDEPTH, false, true,
                    PreferenceConfiguration.VR_DEPTH_BACKEND_CPU, debugBuild,
                    "", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 4);
            assertEquals(MidasDepthSource.Backend.CPU_FP16, cpuGen2Local.route.backend);
            assertEquals("zipdepth_512x288_fp16.tflite", cpuGen2Local.route.asset);
            assertEquals(new DepthSize(512, 288), cpuGen2Local.route.size);
            assertEquals(4, cpuGen2Local.route.threads);
            assertEquals(MidasDepthSource.CPU_FP16_DEFAULT_NICE, cpuGen2Local.route.nice);
            assertFalse(cpuGen2Local.route.avoidRenderCore);
            assertTrue(cpuGen2Local.backendOverridden);
            MidasDepthSource.Route cpuGen2Fb = MidasDepthSource.runtimeFallbackRoute(cpuGen2Local.route);
            assertEquals(MidasDepthSource.Backend.GPU, cpuGen2Fb.backend);
            assertEquals("zipdepth_512x288_fp16.tflite", cpuGen2Fb.asset);
            assertEquals(new DepthSize(512, 288), cpuGen2Fb.size);

            MidasDepthSource.ResolvedRoute cpuGen1Local = MidasDepthSource.resolveRoute(
                    MidasDepthSource.ZIPDEPTH, true, true,
                    PreferenceConfiguration.VR_DEPTH_BACKEND_CPU, debugBuild,
                    "", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 3);
            assertEquals(MidasDepthSource.Backend.CPU_FP16, cpuGen1Local.route.backend);
            assertEquals(3, cpuGen1Local.route.threads);
            assertEquals(MidasDepthSource.Backend.GPU,
                    MidasDepthSource.runtimeFallbackRoute(cpuGen1Local.route).backend);

            // MiDaS stays on GPU even when setting is CPU
            MidasDepthSource.ResolvedRoute cpuMidasLocal = MidasDepthSource.resolveRoute(
                    MidasDepthSource.MIDAS, false, true,
                    PreferenceConfiguration.VR_DEPTH_BACKEND_CPU, debugBuild,
                    "", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 4);
            assertEquals(MidasDepthSource.Backend.GPU, cpuMidasLocal.route.backend);
            assertEquals("midas_v21_small_256_fp16.tflite", cpuMidasLocal.route.asset);

            // PC streaming unaffected by CPU setting
            MidasDepthSource.ResolvedRoute cpuGen1Stream = MidasDepthSource.resolveRoute(
                    MidasDepthSource.ZIPDEPTH, true, false,
                    PreferenceConfiguration.VR_DEPTH_BACKEND_CPU, debugBuild,
                    "", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 4);
            assertEquals(MidasDepthSource.Backend.CPU, cpuGen1Stream.route.backend);
            assertEquals("zipdepth_256_int8dr.tflite", cpuGen1Stream.route.asset);
            assertEquals(2, cpuGen1Stream.route.threads);

            MidasDepthSource.ResolvedRoute cpuGen2Stream = MidasDepthSource.resolveRoute(
                    MidasDepthSource.ZIPDEPTH, false, false,
                    PreferenceConfiguration.VR_DEPTH_BACKEND_CPU, debugBuild,
                    "", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 4);
            assertEquals(MidasDepthSource.Backend.GPU, cpuGen2Stream.route.backend);

            // 3. GPU (图形处理器) -> forces GPU route on local playback (including Gen 1)
            MidasDepthSource.ResolvedRoute gpuGen1Local = MidasDepthSource.resolveRoute(
                    MidasDepthSource.ZIPDEPTH, true, true,
                    PreferenceConfiguration.VR_DEPTH_BACKEND_GPU, debugBuild,
                    "", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 4);
            assertEquals(MidasDepthSource.Backend.GPU, gpuGen1Local.route.backend);
            assertTrue(gpuGen1Local.route.gpu);
            assertEquals("zipdepth_512x288_fp16.tflite", gpuGen1Local.route.asset);
            assertEquals(new DepthSize(512, 288), gpuGen1Local.route.size);
            assertEquals(MidasDepthSource.DEFAULT_DEPTH_THREAD_NICE, gpuGen1Local.route.nice);
            assertFalse(gpuGen1Local.route.avoidRenderCore);
            assertTrue(gpuGen1Local.backendOverridden);

            // PC streaming unaffected by GPU setting (Gen 1 stays int8dr 256 2 threads)
            MidasDepthSource.ResolvedRoute gpuGen1Stream = MidasDepthSource.resolveRoute(
                    MidasDepthSource.ZIPDEPTH, true, false,
                    PreferenceConfiguration.VR_DEPTH_BACKEND_GPU, debugBuild,
                    "", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 4);
            assertEquals(MidasDepthSource.Backend.CPU, gpuGen1Stream.route.backend);
            assertEquals("zipdepth_256_int8dr.tflite", gpuGen1Stream.route.asset);
            assertEquals(2, gpuGen1Stream.route.threads);
        }
    }

    @Test
    public void debugBackendPropertyOverridesUserSettingInDebugBuildsOnly() {
        // Debug: prop=cpu16 overrides setting=gpu
        MidasDepthSource.ResolvedRoute debugForceCpu = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_GPU, true,
                "cpu16", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 4);
        assertEquals(MidasDepthSource.Backend.CPU_FP16, debugForceCpu.route.backend);
        assertTrue(debugForceCpu.backendOverridden);

        // Debug: prop=gpu overrides setting=cpu
        MidasDepthSource.ResolvedRoute debugForceGpu = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, false, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_CPU, true,
                "gpu", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 4);
        assertEquals(MidasDepthSource.Backend.GPU, debugForceGpu.route.backend);
        assertTrue(debugForceGpu.backendOverridden);

        // Debug: prop=gpu overrides Gen 1 local default (auto -> cpu16)
        MidasDepthSource.ResolvedRoute debugGpuOnGen1Auto = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "gpu", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 4);
        assertEquals(MidasDepthSource.Backend.GPU, debugGpuOnGen1Auto.route.backend);
        assertTrue(debugGpuOnGen1Auto.backendOverridden);

        // Release: debug property is ignored and the user setting still applies
        MidasDepthSource.ResolvedRoute releaseGpuWins = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_GPU, false,
                "cpu16", "2", "", "5", "1", () -> BUNDLED, fixedSizes(), () -> 4);
        assertEquals(MidasDepthSource.Backend.GPU, releaseGpuWins.route.backend);

        MidasDepthSource.ResolvedRoute releaseCpuWins = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, false, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_CPU, false,
                "gpu", "2", "", "5", "1", () -> BUNDLED, fixedSizes(), () -> 4);
        assertEquals(MidasDepthSource.Backend.CPU_FP16, releaseCpuWins.route.backend);
        assertEquals(4, releaseCpuWins.route.threads);
        assertEquals(MidasDepthSource.CPU_FP16_DEFAULT_NICE, releaseCpuWins.route.nice);
        assertFalse(releaseCpuWins.route.avoidRenderCore);
    }

    // --- Depth-thread GPU fallback ---

    @Test
    public void cpuFp16BuildFailureLogsWarningAndFileLogEventAndContinuesOnGpu() {
        MidasDepthSource.ResolvedRoute resolved = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, false,
                "", "", "", "", "", () -> BUNDLED, fixedSizes(), () -> 4);
        assertEquals(MidasDepthSource.Backend.CPU_FP16, resolved.route.backend);

        List<String> warnings = new ArrayList<>();
        List<String> events = new ArrayList<>();
        MidasDepthSource.FallbackLog log = new MidasDepthSource.FallbackLog() {
            @Override
            public void warning(String message) {
                warnings.add(message);
            }

            @Override
            public void event(String message) {
                events.add(message);
            }
        };

        AtomicReference<MidasDepthSource.Route> builtFallback = new AtomicReference<>();
        String reason = "CPU lacks ARMv8.2 FP16 arithmetic";
        boolean ok = MidasDepthSource.buildWithFallback(resolved.route,
                new MidasDepthSource.RouteBuilder() {
                    @Override
                    public boolean buildCpuFp16(MidasDepthSource.Route route) {
                        return false;
                    }

                    @Override
                    public boolean buildFallback(MidasDepthSource.Route fallback) {
                        builtFallback.set(fallback);
                        return true;
                    }

                    @Override
                    public String lastCpuFp16Error() {
                        return reason;
                    }

                    @Override
                    public String activeRuntimeDescription() {
                        return builtFallback.get().asset + " on gpu";
                    }
                }, log);

        assertTrue(ok);
        assertNotNull(builtFallback.get());
        assertEquals(MidasDepthSource.Backend.GPU, builtFallback.get().backend);
        assertEquals(resolved.route.asset, builtFallback.get().asset);
        assertEquals(resolved.route.size, builtFallback.get().size);
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains(reason));
        assertTrue(warnings.get(0).contains("on gpu"));
        assertEquals(1, events.size());
        assertTrue(events.get(0).contains(reason));
        assertTrue(events.get(0).contains("on gpu"));

        // When CPU FP16 succeeds, fallback is not invoked and nothing is logged
        warnings.clear();
        events.clear();
        AtomicBoolean fallbackCalled = new AtomicBoolean(false);
        boolean okPrimary = MidasDepthSource.buildWithFallback(resolved.route,
                new MidasDepthSource.RouteBuilder() {
                    @Override
                    public boolean buildCpuFp16(MidasDepthSource.Route route) {
                        return true;
                    }

                    @Override
                    public boolean buildFallback(MidasDepthSource.Route fallback) {
                        fallbackCalled.set(true);
                        return true;
                    }

                    @Override
                    public String lastCpuFp16Error() {
                        return null;
                    }

                    @Override
                    public String activeRuntimeDescription() {
                        return resolved.route.label();
                    }
                }, log);
        assertTrue(okPrimary);
        assertFalse(fallbackCalled.get());
        assertTrue(warnings.isEmpty());
        assertTrue(events.isEmpty());
    }

    // --- Backend selection & scheduling knobs ---

    @Test
    public void cpu16BackendUsesFp16ModelDefaultFourThreadsNicePlusOneAndNoRenderCoreExclude() {
        MidasDepthSource.ResolvedRoute res = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "", "", BUNDLED, fixedSizes());
        assertEquals(MidasDepthSource.Backend.CPU_FP16, res.route.backend);
        assertFalse(res.route.gpu);
        assertTrue(res.route.fallbackToGpu);
        assertEquals("zipdepth_512x288_fp16.tflite", res.route.asset);
        assertEquals(new DepthSize(512, 288), res.route.size);
        assertEquals(4, res.route.threads);
        assertEquals(MidasDepthSource.CPU_FP16_DEFAULT_NICE, res.route.nice);
        assertFalse(res.route.avoidRenderCore);
        assertEquals("zipdepth_512x288_fp16.tflite on cpu fp16 (4 threads)", res.route.label());
        assertTrue(MidasDepthSource.usesCpuDelegate(res.route));
        assertTrue(res.backendOverridden);
        assertTrue(res.warnings.isEmpty());
    }

    @Test
    public void gpuAndCpu8OverridesForceRespectiveRoutesAndKeepHistoricScheduling() {
        // Force GPU on gen1 PC streaming (normally cpu8); nice & avoidrender must be ignored
        MidasDepthSource.ResolvedRoute forcedGpu = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, false,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                " GPU ", "", "", "5", "1", () -> BUNDLED, fixedSizes(), null);
        assertEquals(MidasDepthSource.Backend.GPU, forcedGpu.route.backend);
        assertEquals("zipdepth_512x288_fp16.tflite", forcedGpu.route.asset);
        assertEquals(new DepthSize(512, 288), forcedGpu.route.size);
        assertEquals(MidasDepthSource.DEFAULT_DEPTH_THREAD_NICE, forcedGpu.route.nice);
        assertFalse(forcedGpu.route.avoidRenderCore);
        assertTrue(forcedGpu.backendOverridden);

        // Force cpu8 on gen1 local playback (normally cpu16); nice & avoidrender must be ignored
        MidasDepthSource.ResolvedRoute forcedCpu8 = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "Cpu8", "", "", "5", "1", () -> BUNDLED, fixedSizes(), null);
        assertEquals(MidasDepthSource.Backend.CPU, forcedCpu8.route.backend);
        assertEquals("zipdepth_256_int8dr.tflite", forcedCpu8.route.asset);
        assertEquals(DepthSize.square(256), forcedCpu8.route.size);
        assertEquals(2, forcedCpu8.route.threads);
        assertEquals(MidasDepthSource.DEFAULT_DEPTH_THREAD_NICE, forcedCpu8.route.nice);
        assertFalse(forcedCpu8.route.avoidRenderCore);
        assertTrue(forcedCpu8.backendOverridden);
    }

    @Test
    public void unknownBackendPropertyWarnsAndKeepsDefault() {
        MidasDepthSource.ResolvedRoute res = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "nnapi", "", "", BUNDLED, fixedSizes());
        assertEquals(MidasDepthSource.Backend.CPU_FP16, res.route.backend);
        assertEquals(MidasDepthSource.CPU_FP16_DEFAULT_NICE, res.route.nice);
        assertFalse(res.route.avoidRenderCore);
        assertFalse(res.backendOverridden);
        assertEquals(1, res.warnings.size());
        assertTrue(res.warnings.get(0).contains("nnapi"));
    }

    @Test
    public void avoidRenderCoreIsOptInForCpu16Only() {
        MidasDepthSource.ResolvedRoute offDefault = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "cpu16", "", "", "", "", () -> BUNDLED, fixedSizes(), null);
        assertFalse(offDefault.route.avoidRenderCore);

        MidasDepthSource.ResolvedRoute offExplicit = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "cpu16", "", "", "", "0", () -> BUNDLED, fixedSizes(), null);
        assertFalse(offExplicit.route.avoidRenderCore);
        assertTrue(offExplicit.warnings.isEmpty());

        MidasDepthSource.ResolvedRoute on = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "cpu16", "", "", "", "1", () -> BUNDLED, fixedSizes(), null);
        assertTrue(on.route.avoidRenderCore);
        assertTrue(on.routeSummary().contains("avoidrender 1"));
        assertTrue(on.warnings.isEmpty());

        MidasDepthSource.ResolvedRoute bad = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "cpu16", "", "", "", "maybe", () -> BUNDLED, fixedSizes(), null);
        assertFalse(bad.route.avoidRenderCore);
        assertEquals(1, bad.warnings.size());

        // Ignored on default gen1 int8dr CPU route even if set
        MidasDepthSource.ResolvedRoute gen1Default = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, false,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "", "", "", "", "1", () -> BUNDLED, fixedSizes(), null);
        assertEquals(MidasDepthSource.Backend.CPU, gen1Default.route.backend);
        assertFalse(gen1Default.route.avoidRenderCore);
    }

    @Test
    public void niceKnobClampsMinusFourToTenForCpu16Only() {
        assertEquals(-4, MidasDepthSource.clampDebugNice(-20));
        assertEquals(-4, MidasDepthSource.clampDebugNice(-4));
        assertEquals(0, MidasDepthSource.clampDebugNice(0));
        assertEquals(1, MidasDepthSource.clampDebugNice(1));
        assertEquals(10, MidasDepthSource.clampDebugNice(10));
        assertEquals(10, MidasDepthSource.clampDebugNice(19));

        assertNull(MidasDepthSource.parseNiceProperty(null));
        assertNull(MidasDepthSource.parseNiceProperty(""));
        assertNull(MidasDepthSource.parseNiceProperty("high"));
        assertEquals(Integer.valueOf(-4), MidasDepthSource.parseNiceProperty("-8"));
        assertEquals(Integer.valueOf(-2), MidasDepthSource.parseNiceProperty(" -2 "));
        assertEquals(Integer.valueOf(10), MidasDepthSource.parseNiceProperty("15"));

        MidasDepthSource.ResolvedRoute clampedLow = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "cpu16", "", "", "-9", "", () -> BUNDLED, fixedSizes(), null);
        assertEquals(-4, clampedLow.route.nice);
        assertTrue(clampedLow.warnings.isEmpty());

        MidasDepthSource.ResolvedRoute zero = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "cpu16", "", "", "0", "", () -> BUNDLED, fixedSizes(), null);
        assertEquals(0, zero.route.nice);

        MidasDepthSource.ResolvedRoute clampedHigh = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "cpu16", "", "", "15", "", () -> BUNDLED, fixedSizes(), null);
        assertEquals(10, clampedHigh.route.nice);

        MidasDepthSource.ResolvedRoute invalid = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "cpu16", "", "", "urgent", "", () -> BUNDLED, fixedSizes(), null);
        assertEquals(MidasDepthSource.CPU_FP16_DEFAULT_NICE, invalid.route.nice);
        assertEquals(1, invalid.warnings.size());

        // Ignored on default gen1 int8dr route (stays historic -1)
        MidasDepthSource.ResolvedRoute gen1Default = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, false,
                PreferenceConfiguration.VR_DEPTH_BACKEND_AUTO, true,
                "", "", "", "4", "", () -> BUNDLED, fixedSizes(), null);
        assertEquals(MidasDepthSource.DEFAULT_DEPTH_THREAD_NICE, gen1Default.route.nice);
    }

    @Test
    public void cpu16RuntimeFallbackRouteMatchesNonFp16Route() {
        // Gen 1 local playback: runtime fallback is GPU 512x288 (even if model was overridden)
        MidasDepthSource.ResolvedRoute local = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "4", "base_448x256_fp16.tflite", BUNDLED, fixedSizes());
        MidasDepthSource.Route localFb = MidasDepthSource.runtimeFallbackRoute(local.route);
        assertEquals(MidasDepthSource.Backend.GPU, localFb.backend);
        assertEquals("zipdepth_512x288_fp16.tflite", localFb.asset);
        assertEquals(new DepthSize(512, 288), localFb.size);
        assertEquals(MidasDepthSource.DEFAULT_DEPTH_THREAD_NICE, localFb.nice);
        assertFalse(localFb.avoidRenderCore);

        // Gen 1 PC streaming: runtime fallback is 256 int8dr on 2 CPU threads, NOT 512x288 FP32
        MidasDepthSource.ResolvedRoute stream = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, false, true,
                "cpu16", "4", "", BUNDLED, fixedSizes());
        MidasDepthSource.Route streamFb = MidasDepthSource.runtimeFallbackRoute(stream.route);
        assertEquals(MidasDepthSource.Backend.CPU, streamFb.backend);
        assertEquals("zipdepth_256_int8dr.tflite", streamFb.asset);
        assertEquals(DepthSize.square(256), streamFb.size);
        assertEquals(2, streamFb.threads);
        assertEquals(MidasDepthSource.DEFAULT_DEPTH_THREAD_NICE, streamFb.nice);
        assertFalse(streamFb.avoidRenderCore);

        // MiDaS on Gen 2: runtime fallback is MiDaS on GPU 256x256
        MidasDepthSource.ResolvedRoute midas = MidasDepthSource.resolveRoute(
                MidasDepthSource.MIDAS, false, true, true,
                "cpu16", "4", "", BUNDLED, fixedSizes());
        MidasDepthSource.Route midasFb = MidasDepthSource.runtimeFallbackRoute(midas.route);
        assertEquals(MidasDepthSource.Backend.GPU, midasFb.backend);
        assertEquals("midas_v21_small_256_fp16.tflite", midasFb.asset);
        assertEquals(DepthSize.square(256), midasFb.size);
    }

    @Test
    public void fallbackResamplersPreserveConstantAndGradientValues() {
        int srcW = 8, srcH = 4, dstW = 4, dstH = 4;
        ByteBuffer srcRgb = ByteBuffer.allocateDirect(srcW * srcH * 3 * 4)
                .order(ByteOrder.nativeOrder());
        FloatBuffer sf = srcRgb.asFloatBuffer();
        for (int y = 0; y < srcH; y++) {
            for (int x = 0; x < srcW; x++) {
                sf.put(x / (float) (srcW - 1));
                sf.put(0.25f);
                sf.put(y / (float) (srcH - 1));
            }
        }
        ByteBuffer dstRgb = ByteBuffer.allocateDirect(dstW * dstH * 3 * 4)
                .order(ByteOrder.nativeOrder());
        MidasDepthSource.resampleRgb(srcRgb, srcW, srcH, dstRgb, dstW, dstH);
        FloatBuffer df = dstRgb.asFloatBuffer();
        for (int y = 0; y < dstH; y++) {
            for (int x = 0; x < dstW; x++) {
                int idx = (y * dstW + x) * 3;
                assertEquals(0.25f, df.get(idx + 1), 1e-5f);
                assertEquals(y / (float) (srcH - 1), df.get(idx + 2), 1e-5f);
            }
            // Monotonic ramp along X
            assertTrue(df.get((y * dstW + dstW - 1) * 3) > df.get((y * dstW) * 3));
        }

        // Depth upsample 4x4 -> 8x4
        ByteBuffer srcDepth = ByteBuffer.allocateDirect(dstW * dstH * 4)
                .order(ByteOrder.nativeOrder());
        FloatBuffer sd = srcDepth.asFloatBuffer();
        for (int y = 0; y < dstH; y++) {
            for (int x = 0; x < dstW; x++) {
                sd.put(0.75f);
            }
        }
        ByteBuffer dstDepth = ByteBuffer.allocateDirect(srcW * srcH * 4)
                .order(ByteOrder.nativeOrder());
        MidasDepthSource.resampleDepth(srcDepth, dstW, dstH, dstDepth, srcW, srcH);
        FloatBuffer dd = dstDepth.asFloatBuffer();
        for (int i = 0; i < srcW * srcH; i++) {
            assertEquals(0.75f, dd.get(i), 1e-5f);
        }
    }

    @Test
    public void fallbackResamplersIgnoreStaleBufferPositionsAndGuardUndersizedBuffers() {
        int srcW = 4, srcH = 4, dstW = 8, dstH = 4;
        ByteBuffer srcDepth = ByteBuffer.allocateDirect(srcW * srcH * 4)
                .order(ByteOrder.nativeOrder());
        for (int i = 0; i < srcW * srcH; i++) {
            srcDepth.putFloat(0.6f);
        }
        // Position is now at limit (identical to TFLite Interpreter.run()).
        assertEquals(0, srcDepth.remaining());

        ByteBuffer dstDepth = ByteBuffer.allocateDirect(dstW * dstH * 4)
                .order(ByteOrder.nativeOrder());
        dstDepth.position(dstDepth.capacity());
        MidasDepthSource.resampleDepth(srcDepth, srcW, srcH, dstDepth, dstW, dstH);

        ByteBuffer dup = dstDepth.duplicate();
        dup.clear();
        FloatBuffer dd = dup.order(ByteOrder.nativeOrder()).asFloatBuffer();
        for (int i = 0; i < dstW * dstH; i++) {
            assertEquals(0.6f, dd.get(i), 1e-5f);
        }

        // Undersized destination must not throw.
        ByteBuffer tiny = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder());
        MidasDepthSource.resampleDepth(srcDepth, srcW, srcH, tiny, dstW, dstH);
    }

    // --- Thread-count clamping ---

    @Test
    public void threadCountClampsToTwoThroughFour() {
        assertEquals(2, MidasDepthSource.clampDebugThreads(-10));
        assertEquals(2, MidasDepthSource.clampDebugThreads(0));
        assertEquals(2, MidasDepthSource.clampDebugThreads(1));
        assertEquals(2, MidasDepthSource.clampDebugThreads(2));
        assertEquals(3, MidasDepthSource.clampDebugThreads(3));
        assertEquals(4, MidasDepthSource.clampDebugThreads(4));
        assertEquals(4, MidasDepthSource.clampDebugThreads(5));
        assertEquals(4, MidasDepthSource.clampDebugThreads(16));

        assertNull(MidasDepthSource.parseThreadsProperty(null));
        assertNull(MidasDepthSource.parseThreadsProperty(""));
        assertNull(MidasDepthSource.parseThreadsProperty("   "));
        assertNull(MidasDepthSource.parseThreadsProperty("four"));
        assertEquals(Integer.valueOf(2), MidasDepthSource.parseThreadsProperty("1"));
        assertEquals(Integer.valueOf(3), MidasDepthSource.parseThreadsProperty(" 3 "));
        assertEquals(Integer.valueOf(4), MidasDepthSource.parseThreadsProperty("6"));
    }

    @Test
    public void cpu16RespectsClampedThreadsOverrideAndWarnsOnGarbage() {
        MidasDepthSource.ResolvedRoute low = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "1", "", BUNDLED, fixedSizes());
        assertEquals(2, low.route.threads);

        MidasDepthSource.ResolvedRoute mid = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "3", "", BUNDLED, fixedSizes());
        assertEquals(3, mid.route.threads);

        MidasDepthSource.ResolvedRoute high = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "8", "", BUNDLED, fixedSizes());
        assertEquals(4, high.route.threads);

        MidasDepthSource.ResolvedRoute bad = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "fast", "", BUNDLED, fixedSizes());
        assertEquals(4, bad.route.threads);
        assertEquals(1, bad.warnings.size());
    }

    // --- Bundled model whitelist & dynamic tensor-shape sizing ---

    @Test
    public void modelWhitelistAcceptsBundledTfliteAndRejectsUnsafeOrMissingNames() {
        assertTrue(MidasDepthSource.isAllowedModelAsset("zipdepth_512x288_fp16.tflite", BUNDLED));
        assertTrue(MidasDepthSource.isAllowedModelAsset("base_448x256_fp16.tflite", BUNDLED));

        // Not bundled
        assertFalse(MidasDepthSource.isAllowedModelAsset("not_bundled.tflite", BUNDLED));
        // Path traversal / subdirectories / absolute paths
        assertFalse(MidasDepthSource.isAllowedModelAsset("../zipdepth_512x288_fp16.tflite", BUNDLED));
        assertFalse(MidasDepthSource.isAllowedModelAsset("sub/base_448x256_fp16.tflite", BUNDLED));
        assertFalse(MidasDepthSource.isAllowedModelAsset("/data/local/tmp/model.tflite", BUNDLED));
        assertFalse(MidasDepthSource.isAllowedModelAsset("a\\b.tflite", BUNDLED));
        assertFalse(MidasDepthSource.isAllowedModelAsset("a..b.tflite", BUNDLED));
        // Non-tflite or malformed names
        assertFalse(MidasDepthSource.isAllowedModelAsset("LICENSE.txt",
                Collections.singletonList("LICENSE.txt")));
        assertFalse(MidasDepthSource.isAllowedModelAsset(".tflite",
                Collections.singletonList(".tflite")));
        assertFalse(MidasDepthSource.isAllowedModelAsset("-bad.tflite",
                Collections.singletonList("-bad.tflite")));
        assertFalse(MidasDepthSource.isAllowedModelAsset("bad name.tflite",
                Collections.singletonList("bad name.tflite")));
        assertFalse(MidasDepthSource.isAllowedModelAsset(null, BUNDLED));
        assertFalse(MidasDepthSource.isAllowedModelAsset("", BUNDLED));
    }

    @Test
    public void modelOverrideDerivesSizeFromTensorShapeWithoutConstants() {
        MidasDepthSource.ResolvedRoute r448 = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "4", "base_448x256_fp16.tflite",
                BUNDLED, fixedSizes());
        assertEquals("base_448x256_fp16.tflite", r448.route.asset);
        assertEquals(new DepthSize(448, 256), r448.route.size);
        assertTrue(r448.modelOverridden);
        assertTrue(r448.warnings.isEmpty());

        MidasDepthSource.ResolvedRoute r384 = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "3", "base_384x224_fp16.tflite",
                BUNDLED, fixedSizes());
        assertEquals("base_384x224_fp16.tflite", r384.route.asset);
        assertEquals(new DepthSize(384, 224), r384.route.size);
        assertEquals(3, r384.route.threads);
    }

    @Test
    public void rejectedOrInvalidShapeModelOverrideFallsBackCleanly() {
        // Rejected by whitelist
        MidasDepthSource.ResolvedRoute unbundled = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "4", "../evil.tflite",
                BUNDLED, fixedSizes());
        assertEquals("zipdepth_512x288_fp16.tflite", unbundled.route.asset);
        assertEquals(new DepthSize(512, 288), unbundled.route.size);
        assertFalse(unbundled.modelOverridden);
        assertEquals(1, unbundled.warnings.size());

        // Allowed name, but tensor shape exceeds DEPTH_TEX_W_MAX / DEPTH_TEX_H_MAX
        MidasDepthSource.ModelSizeReader badShapeReader = asset ->
                "base_448x256_fp16.tflite".equals(asset)
                        ? new DepthSize(640, 360)
                        : new DepthSize(512, 288);
        MidasDepthSource.ResolvedRoute oversized = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "4", "base_448x256_fp16.tflite",
                BUNDLED, badShapeReader);
        assertEquals("zipdepth_512x288_fp16.tflite", oversized.route.asset);
        assertEquals(new DepthSize(512, 288), oversized.route.size);
        assertFalse(oversized.modelOverridden);
        assertEquals(1, oversized.warnings.size());
    }

    // --- Real bundled .tflite FlatBuffer shape parsing ---

    @Test
    public void flatBufferReaderParsesAllShippedDepthAssets() throws Exception {
        File assetsDir = new File("src/main/assets");
        assertTrue("Expected assets dir at " + assetsDir.getAbsolutePath(), assetsDir.isDirectory());

        checkAssetShape(new File(assetsDir, "zipdepth_512x288_fp16.tflite"),
                new int[] { 1, 288, 512, 3 }, new DepthSize(512, 288));
        checkAssetShape(new File(assetsDir, "zipdepth_256_int8dr.tflite"),
                new int[] { 1, 256, 256, 3 }, DepthSize.square(256));
        checkAssetShape(new File(assetsDir, "midas_v21_small_256_fp16.tflite"),
                new int[] { 1, 256, 256, 3 }, DepthSize.square(256));
    }

    private static void checkAssetShape(File file, int[] expectedIn, DepthSize expectedSize)
            throws Exception {
        assertTrue("Missing asset: " + file.getAbsolutePath(), file.isFile());
        try (FileInputStream fis = new FileInputStream(file)) {
            ByteBuffer mapped = fis.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, file.length());
            TfliteModelInfo info = TfliteModelInfo.parse(mapped);
            assertNotNull("Failed to parse " + file.getName(), info);
            assertArrayEquals(expectedIn, info.inputShape);
            assertEquals(expectedSize, info.depthSize());
            assertTrue(MidasDepthSource.isDepthSizeValid(info.depthSize()));
        }
    }

    @Test
    public void flatBufferReaderHandlesSyntheticArbitraryResolutionAndCorruptInput() {
        ByteBuffer synthetic448 = buildMinimalTflite(
                new int[] { 1, 256, 448, 3 }, new int[] { 1, 256, 448, 1 });
        TfliteModelInfo info = TfliteModelInfo.parse(synthetic448);
        assertNotNull(info);
        assertArrayEquals(new int[] { 1, 256, 448, 3 }, info.inputShape);
        assertArrayEquals(new int[] { 1, 256, 448, 1 }, info.outputShape);
        assertEquals(new DepthSize(448, 256), info.depthSize());

        // Corrupt / wrong magic / truncated inputs must return null safely
        assertNull(TfliteModelInfo.parse(null));
        assertNull(TfliteModelInfo.parse(ByteBuffer.allocate(4)));
        assertNull(TfliteModelInfo.parse(ByteBuffer.allocate(64)));
        ByteBuffer badRoot = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
        badRoot.putInt(0, 999999);
        badRoot.put(4, (byte) 'T').put(5, (byte) 'F').put(6, (byte) 'L').put(7, (byte) '3');
        assertNull(TfliteModelInfo.parse(badRoot));
    }

    private static ByteBuffer buildMinimalTflite(int[] inShape, int[] outShape) {
        ByteBuffer b = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN);
        int modelVtable = 16;   // 10 bytes: 16..25
        int modelTable = 32;    // 8 bytes: 32..39
        int subgraphsVec = 48;  // 8 bytes: 48..55
        int sgVtable = 64;      // 10 bytes: 64..73
        int sgTable = 80;       // 16 bytes: 80..95
        int tensorsVec = 96;    // 12 bytes: 96..107
        int inputsVec = 112;    // 8 bytes: 112..119
        int outputsVec = 128;   // 8 bytes: 128..135
        int tensorVtable = 144; // 6 bytes: 144..149
        int t0 = 160;           // 8 bytes: 160..167
        int t0Shape = 176;      // 4 + 4*inShape.length bytes
        int t1 = 224;           // 8 bytes: 224..231
        int t1Shape = 240;      // 4 + 4*outShape.length bytes

        b.putInt(0, modelTable);
        b.put(4, (byte) 'T').put(5, (byte) 'F').put(6, (byte) 'L').put(7, (byte) '3');

        b.putShort(modelVtable, (short) 10);
        b.putShort(modelVtable + 2, (short) 8);
        b.putShort(modelVtable + 4, (short) 0);
        b.putShort(modelVtable + 6, (short) 0);
        b.putShort(modelVtable + 8, (short) 4);
        b.putInt(modelTable, modelTable - modelVtable);
        b.putInt(modelTable + 4, subgraphsVec - (modelTable + 4));

        b.putInt(subgraphsVec, 1);
        b.putInt(subgraphsVec + 4, sgTable - (subgraphsVec + 4));

        b.putShort(sgVtable, (short) 10);
        b.putShort(sgVtable + 2, (short) 16);
        b.putShort(sgVtable + 4, (short) 4);
        b.putShort(sgVtable + 6, (short) 8);
        b.putShort(sgVtable + 8, (short) 12);
        b.putInt(sgTable, sgTable - sgVtable);
        b.putInt(sgTable + 4, tensorsVec - (sgTable + 4));
        b.putInt(sgTable + 8, inputsVec - (sgTable + 8));
        b.putInt(sgTable + 12, outputsVec - (sgTable + 12));

        b.putInt(inputsVec, 1);
        b.putInt(inputsVec + 4, 0);
        b.putInt(outputsVec, 1);
        b.putInt(outputsVec + 4, 1);

        b.putShort(tensorVtable, (short) 6);
        b.putShort(tensorVtable + 2, (short) 8);
        b.putShort(tensorVtable + 4, (short) 4);

        b.putInt(tensorsVec, 2);
        b.putInt(tensorsVec + 4, t0 - (tensorsVec + 4));
        b.putInt(tensorsVec + 8, t1 - (tensorsVec + 8));

        b.putInt(t0, t0 - tensorVtable);
        b.putInt(t0 + 4, t0Shape - (t0 + 4));
        b.putInt(t0Shape, inShape.length);
        for (int i = 0; i < inShape.length; i++) {
            b.putInt(t0Shape + 4 + i * 4, inShape[i]);
        }

        b.putInt(t1, t1 - tensorVtable);
        b.putInt(t1 + 4, t1Shape - (t1 + 4));
        b.putInt(t1Shape, outShape.length);
        for (int i = 0; i < outShape.length; i++) {
            b.putInt(t1Shape + 4 + i * 4, outShape[i]);
        }
        return b;
    }

    // --- Stage labels and delegate predicates ---

    @Test
    public void stageLabelsIncludeBackendAndThreads() {
        assertEquals("GPU", MidasDepthSource.formatStageLabel(true, false, 0));
        assertEquals("CPU FP16, 4 threads", MidasDepthSource.formatStageLabel(false, true, 4));
        assertEquals("CPU FP16, 1 thread", MidasDepthSource.formatStageLabel(false, true, 1));
        assertEquals("CPU, 2 threads", MidasDepthSource.formatStageLabel(false, false, 2));
        assertEquals("CPU, 1 thread", MidasDepthSource.formatStageLabel(false, false, 1));
    }

    @Test
    public void cpuFp16AlwaysUsesCustomDelegateEvenOnOneThread() {
        MidasDepthSource.Route oneThreadFp16 = new MidasDepthSource.Route(
                "zipdepth_512x288_fp16.tflite", new DepthSize(512, 288),
                MidasDepthSource.Backend.CPU_FP16, 1,
                MidasDepthSource.CPU_FP16_DEFAULT_NICE, false,
                MidasDepthSource.ZIPDEPTH.route(false));
        assertTrue(MidasDepthSource.usesCpuDelegate(oneThreadFp16));
        assertEquals(2, MidasDepthSource.fallbackThreads(oneThreadFp16));
    }
}
