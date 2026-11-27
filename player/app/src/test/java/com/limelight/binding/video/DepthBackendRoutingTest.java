package com.limelight.binding.video;

import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for CPU FP16 depth backend selection, runtime fallback,
 * bundled-asset model whitelist, thread-count clamping, and TFLite tensor-shape
 * inspection.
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

    private static MidasDepthSource.CpuFp16Probe fp16Supported() {
        return () -> null;
    }

    private static MidasDepthSource.CpuFp16Probe fp16Unsupported(final String reason) {
        return () -> reason;
    }

    // --- Default behavior preserved when debug properties are unset ---

    @Test
    public void unsetPropertiesPreserveExactDefaultBehaviour() {
        AtomicInteger probeCalls = new AtomicInteger();
        MidasDepthSource.CpuFp16Probe countingProbe = () -> {
            probeCalls.incrementAndGet();
            return null;
        };

        // Gen 1 local playback (PICO 4): GPU 512x288
        MidasDepthSource.ResolvedRoute picoLocal = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "", "", "", BUNDLED, fixedSizes(), countingProbe);
        assertEquals(MidasDepthSource.Backend.GPU, picoLocal.route.backend);
        assertTrue(picoLocal.route.gpu);
        assertEquals("zipdepth_512x288_fp16.tflite", picoLocal.route.asset);
        assertEquals(new DepthSize(512, 288), picoLocal.route.size);
        assertEquals("gen2 (gpu)", picoLocal.routeSummary());
        assertFalse(picoLocal.backendOverridden);
        assertFalse(picoLocal.fellBackFromCpuFp16);
        assertTrue(picoLocal.warnings.isEmpty());

        // Gen 1 PC streaming: CPU int8dr 256x256 on 2 threads
        MidasDepthSource.ResolvedRoute picoStream = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, false, true,
                null, null, null, BUNDLED, fixedSizes(), countingProbe);
        assertEquals(MidasDepthSource.Backend.CPU, picoStream.route.backend);
        assertFalse(picoStream.route.gpu);
        assertEquals("zipdepth_256_int8dr.tflite", picoStream.route.asset);
        assertEquals(DepthSize.square(256), picoStream.route.size);
        assertEquals(2, picoStream.route.threads);
        assertEquals("gen1 (cpu)", picoStream.routeSummary());
        assertTrue(picoStream.warnings.isEmpty());

        // Gen 2 PC streaming: GPU 512x288
        MidasDepthSource.ResolvedRoute gen2Stream = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, false, false, true,
                "", "", "", BUNDLED, fixedSizes(), countingProbe);
        assertEquals(MidasDepthSource.Backend.GPU, gen2Stream.route.backend);
        assertEquals("zipdepth_512x288_fp16.tflite", gen2Stream.route.asset);
        assertEquals("gen2 (gpu)", gen2Stream.routeSummary());

        // Probe must never run when CPU FP16 was not selected
        assertEquals(0, probeCalls.get());
    }

    @Test
    public void releaseBuildIgnoresAllDebugProperties() {
        AtomicInteger probeCalls = new AtomicInteger();
        MidasDepthSource.ResolvedRoute res = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, false,
                "cpu16", "4", "base_448x256_fp16.tflite",
                BUNDLED, fixedSizes(), () -> {
                    probeCalls.incrementAndGet();
                    return null;
                });
        assertEquals(MidasDepthSource.Backend.GPU, res.route.backend);
        assertEquals("zipdepth_512x288_fp16.tflite", res.route.asset);
        assertEquals(new DepthSize(512, 288), res.route.size);
        assertFalse(res.backendOverridden);
        assertFalse(res.modelOverridden);
        assertEquals(0, probeCalls.get());
    }

    // --- Backend selection ---

    @Test
    public void cpu16BackendUsesFp16ModelAndDefaultFourThreads() {
        MidasDepthSource.ResolvedRoute res = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "", "", BUNDLED, fixedSizes(), fp16Supported());
        assertEquals(MidasDepthSource.Backend.CPU_FP16, res.route.backend);
        assertFalse(res.route.gpu);
        assertTrue(res.route.fallbackToGpu);
        assertEquals("zipdepth_512x288_fp16.tflite", res.route.asset);
        assertEquals(new DepthSize(512, 288), res.route.size);
        assertEquals(4, res.route.threads);
        assertEquals("zipdepth_512x288_fp16.tflite on cpu fp16 (4 threads)", res.route.label());
        assertTrue(MidasDepthSource.usesCpuDelegate(res.route));
        assertTrue(res.backendOverridden);
        assertFalse(res.fellBackFromCpuFp16);
        assertTrue(res.warnings.isEmpty());
    }

    @Test
    public void gpuAndCpu8OverridesForceRespectiveRoutes() {
        // Force GPU on gen1 PC streaming (normally cpu8)
        MidasDepthSource.ResolvedRoute forcedGpu = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, false, true,
                " GPU ", "", "", BUNDLED, fixedSizes(), fp16Supported());
        assertEquals(MidasDepthSource.Backend.GPU, forcedGpu.route.backend);
        assertEquals("zipdepth_512x288_fp16.tflite", forcedGpu.route.asset);
        assertEquals(new DepthSize(512, 288), forcedGpu.route.size);
        assertTrue(forcedGpu.backendOverridden);

        // Force cpu8 on gen1 local playback (normally gpu)
        MidasDepthSource.ResolvedRoute forcedCpu8 = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "Cpu8", "", "", BUNDLED, fixedSizes(), fp16Supported());
        assertEquals(MidasDepthSource.Backend.CPU, forcedCpu8.route.backend);
        assertEquals("zipdepth_256_int8dr.tflite", forcedCpu8.route.asset);
        assertEquals(DepthSize.square(256), forcedCpu8.route.size);
        assertEquals(2, forcedCpu8.route.threads);
        assertTrue(forcedCpu8.backendOverridden);
    }

    @Test
    public void unknownBackendPropertyWarnsAndKeepsDefault() {
        MidasDepthSource.ResolvedRoute res = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "nnapi", "", "", BUNDLED, fixedSizes(), fp16Supported());
        assertEquals(MidasDepthSource.Backend.GPU, res.route.backend);
        assertFalse(res.backendOverridden);
        assertEquals(1, res.warnings.size());
        assertTrue(res.warnings.get(0).contains("nnapi"));
    }

    // --- CPU FP16 fallback when hardware/delegate says no ---

    @Test
    public void cpu16FallsBackToGpuOnLocalMediaWhenHardwareLacksFp16() {
        String why = "CPU lacks ARMv8.2 FP16 arithmetic (AT_HWCAP=0x1, missing FPHP ASIMDHP)";
        MidasDepthSource.ResolvedRoute res = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "4", "", BUNDLED, fixedSizes(), fp16Unsupported(why));
        assertTrue(res.fellBackFromCpuFp16);
        assertEquals(why, res.fallbackReason);
        assertEquals(MidasDepthSource.Backend.GPU, res.route.backend);
        assertEquals("zipdepth_512x288_fp16.tflite", res.route.asset);
        assertEquals(new DepthSize(512, 288), res.route.size);
        assertTrue(res.routeSummary().startsWith("cpu16->fallback"));
        assertFalse(res.warnings.isEmpty());
        assertTrue(res.warnings.get(0).contains(why));
    }

    @Test
    public void cpu16FallsBackToCpu8OnGen1StreamWhenDelegateFails() {
        String why = "XNNPACK delegate FORCE_FP16 flag mismatch";
        MidasDepthSource.ResolvedRoute res = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, false, true,
                "cpu16", "4", "", BUNDLED, fixedSizes(), fp16Unsupported(why));
        assertTrue(res.fellBackFromCpuFp16);
        assertEquals(why, res.fallbackReason);
        assertEquals(MidasDepthSource.Backend.CPU, res.route.backend);
        assertEquals("zipdepth_256_int8dr.tflite", res.route.asset);
        assertEquals(DepthSize.square(256), res.route.size);
        assertEquals(2, res.route.threads);
        assertFalse(res.route.fallbackToGpu);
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
                "cpu16", "1", "", BUNDLED, fixedSizes(), fp16Supported());
        assertEquals(2, low.route.threads);

        MidasDepthSource.ResolvedRoute mid = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "3", "", BUNDLED, fixedSizes(), fp16Supported());
        assertEquals(3, mid.route.threads);

        MidasDepthSource.ResolvedRoute high = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "8", "", BUNDLED, fixedSizes(), fp16Supported());
        assertEquals(4, high.route.threads);

        MidasDepthSource.ResolvedRoute bad = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "fast", "", BUNDLED, fixedSizes(), fp16Supported());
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
                BUNDLED, fixedSizes(), fp16Supported());
        assertEquals("base_448x256_fp16.tflite", r448.route.asset);
        assertEquals(new DepthSize(448, 256), r448.route.size);
        assertTrue(r448.modelOverridden);
        assertTrue(r448.warnings.isEmpty());

        MidasDepthSource.ResolvedRoute r384 = MidasDepthSource.resolveRoute(
                MidasDepthSource.ZIPDEPTH, true, true, true,
                "cpu16", "3", "base_384x224_fp16.tflite",
                BUNDLED, fixedSizes(), fp16Supported());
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
                BUNDLED, fixedSizes(), fp16Supported());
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
                BUNDLED, badShapeReader, fp16Supported());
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

    /**
     * Builds a tiny valid TFLite v3 FlatBuffer containing a single SubGraph
     * with one input tensor and one output tensor of the requested shapes.
     */
    private static ByteBuffer buildMinimalTflite(int[] inShape, int[] outShape) {
        ByteBuffer b = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN);
        // Header: uoffset to root Model table (at offset 32) + "TFL3"
        int modelVtable = 16; // 10 bytes: 16..25
        int modelTable = 32;  // 8 bytes: 32..39
        int subgraphsVec = 48; // 8 bytes: 48..55
        int sgVtable = 64;    // 10 bytes: 64..73
        int sgTable = 80;     // 16 bytes: 80..95
        int tensorsVec = 96;  // 12 bytes: 96..107
        int inputsVec = 112;  // 8 bytes: 112..119
        int outputsVec = 128; // 8 bytes: 128..135
        int tensorVtable = 144; // 6 bytes: 144..149
        int t0 = 160;         // 8 bytes: 160..167
        int t0Shape = 176;    // 4 + 4*inShape.length bytes
        int t1 = 224;         // 8 bytes: 224..231
        int t1Shape = 240;    // 4 + 4*outShape.length bytes

        b.putInt(0, modelTable);
        b.put(4, (byte) 'T').put(5, (byte) 'F').put(6, (byte) 'L').put(7, (byte) '3');

        // Model vtable: vtableLen=10, tableLen=8, f0=0, f1=0, f2(subgraphs)=4
        b.putShort(modelVtable, (short) 10);
        b.putShort(modelVtable + 2, (short) 8);
        b.putShort(modelVtable + 4, (short) 0);
        b.putShort(modelVtable + 6, (short) 0);
        b.putShort(modelVtable + 8, (short) 4);
        b.putInt(modelTable, modelTable - modelVtable);
        b.putInt(modelTable + 4, subgraphsVec - (modelTable + 4));

        // subgraphs vector: len=1, entry0 -> sgTable
        b.putInt(subgraphsVec, 1);
        b.putInt(subgraphsVec + 4, sgTable - (subgraphsVec + 4));

        // SubGraph vtable: vtableLen=10, tableLen=16, f0(tensors)=4, f1(inputs)=8, f2(outputs)=12
        b.putShort(sgVtable, (short) 10);
        b.putShort(sgVtable + 2, (short) 16);
        b.putShort(sgVtable + 4, (short) 4);
        b.putShort(sgVtable + 6, (short) 8);
        b.putShort(sgVtable + 8, (short) 12);
        b.putInt(sgTable, sgTable - sgVtable);
        b.putInt(sgTable + 4, tensorsVec - (sgTable + 4));
        b.putInt(sgTable + 8, inputsVec - (sgTable + 8));
        b.putInt(sgTable + 12, outputsVec - (sgTable + 12));

        // inputs=[0], outputs=[1]
        b.putInt(inputsVec, 1);
        b.putInt(inputsVec + 4, 0);
        b.putInt(outputsVec, 1);
        b.putInt(outputsVec + 4, 1);

        // Shared Tensor vtable: vtableLen=6, tableLen=8, f0(shape)=4
        b.putShort(tensorVtable, (short) 6);
        b.putShort(tensorVtable + 2, (short) 8);
        b.putShort(tensorVtable + 4, (short) 4);

        // tensors vector: len=2, [t0, t1]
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
                MidasDepthSource.Backend.CPU_FP16, 1, true);
        assertTrue(MidasDepthSource.usesCpuDelegate(oneThreadFp16));
        assertEquals(2, MidasDepthSource.fallbackThreads(oneThreadFp16));
    }
}
