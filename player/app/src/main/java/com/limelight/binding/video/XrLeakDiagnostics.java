package com.limelight.binding.video;

import android.app.Activity;
import android.graphics.Bitmap;
import android.os.Debug;

import com.limelight.BuildConfig;
import com.limelight.FileLog;
import com.limelight.LimeLog;

import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Debug-build teardown retention auditor and headset session-end leak telemetry.
 *
 * <p>Two responsibilities:
 * <ol>
 *   <li>{@link #auditRetainedFields(Object)}: reflects over {@code com.limelight.*} declared
 *       instance fields of a destroyed player Activity or torn-down {@link XrRenderer} and flags
 *       any lingering reference to buffers, bitmaps, renderers, players, or session managers.</li>
 *   <li>Headset session-end diagnostic line (debug builds only): logs one line per
 *       {@code LocalPlayerXR} teardown to {@code depth3d.log} ({@link FileLog#event(String)})
 *       a few seconds after teardown + explicit GC showing created/destroyed counts, Java heap
 *       used/max, count of destroyed player instances still reachable via {@link WeakReference},
 *       and cheap retained-field/byte totals across those surviving instances.</li>
 * </ol>
 */
public final class XrLeakDiagnostics {

    private static final long POST_GC_DELAY_MS = 3000L;

    private static final Set<String> FORBIDDEN_CLASS_NAMES;
    static {
        Set<String> s = new HashSet<>();
        s.add("com.limelight.binding.video.XrRenderer");
        s.add("com.limelight.binding.video.TransportBufferQueue");
        s.add("com.limelight.binding.video.XrPanels");
        s.add("com.limelight.binding.video.XrPanels$Readout");
        s.add("com.limelight.binding.video.XrPanels$Marks");
        s.add("com.limelight.binding.video.XrPanels$ClockStrip");
        s.add("com.limelight.binding.video.XrPanels$Toast");
        s.add("com.limelight.binding.video.XrPanels$ReportSheet");
        s.add("com.limelight.binding.video.MidasDepthSource");
        s.add("com.limelight.binding.video.GlPassthroughRenderer");
        s.add("com.limelight.local.TransportBar");
        s.add("com.limelight.local.PaletteRenderer");
        s.add("com.limelight.local.StickBadgeRenderer");
        s.add("com.limelight.local.PluginPlayerSession");
        s.add("com.limelight.local.AlignedDepthRenderersFactory");
        s.add("com.limelight.local.stream.StreamControlBar");
        s.add("com.limelight.local.danmaku.DanmakuSessionManager");
        s.add("com.limelight.local.danmaku.LocalDanmakuPlaybackBridge");
        s.add("com.limelight.local.danmaku.DanmakuRasterizer");
        s.add("com.limelight.local.subtitle.SubtitleSessionManager");
        s.add("com.limelight.local.subtitle.LocalSubtitlePlaybackBridge");
        s.add("com.limelight.local.subtitle.SubtitleRasterizer");
        s.add("androidx.media3.exoplayer.ExoPlayer");
        s.add("androidx.media3.exoplayer.ExoPlayerImpl");
        FORBIDDEN_CLASS_NAMES = Collections.unmodifiableSet(s);
    }

    public static final class AuditReport {
        public final List<String> retainedFields;
        public final long estimatedBytes;

        public AuditReport(List<String> retainedFields, long estimatedBytes) {
            this.retainedFields = Collections.unmodifiableList(retainedFields);
            this.estimatedBytes = estimatedBytes;
        }

        public boolean isClean() {
            return retainedFields.isEmpty();
        }
    }

    private static final AtomicInteger localPlayerCreated = new AtomicInteger();
    private static final AtomicInteger localPlayerDestroyed = new AtomicInteger();
    private static final Object destroyedLock = new Object();
    private static final List<WeakReference<Object>> destroyedLocalPlayers = new ArrayList<>();
    private static volatile ScheduledExecutorService diagExecutor;

    private XrLeakDiagnostics() {
    }

    /** Records creation of a {@code LocalPlayerXR} instance (debug builds only). */
    public static void onLocalPlayerCreated() {
        if (!BuildConfig.DEBUG) {
            return;
        }
        localPlayerCreated.incrementAndGet();
    }

    /**
     * Records destruction of a {@code LocalPlayerXR} instance, runs the immediate teardown
     * reflection self-check, and schedules the one-line post-GC diagnostic report to
     * {@code depth3d.log} (debug builds only).
     */
    public static void onLocalPlayerDestroyed(Activity player) {
        if (!BuildConfig.DEBUG || player == null) {
            return;
        }
        localPlayerDestroyed.incrementAndGet();
        synchronized (destroyedLock) {
            destroyedLocalPlayers.add(new WeakReference<>(player));
        }
        logSelfCheck("LocalPlayerXR", player);
        schedulePostGcReport();
    }

    /** Debug-only teardown self-check for non-LocalPlayerXR activities (AirPlayPlayerXR, GameXR). */
    public static void onOtherXrPlayerDestroyed(String tag, Activity player) {
        if (!BuildConfig.DEBUG || player == null) {
            return;
        }
        logSelfCheck(tag, player);
    }

    /** Debug-only teardown self-check for an {@link XrRenderer} after {@code releaseRetainedState}. */
    public static void onRendererReleased(XrRenderer renderer) {
        if (!BuildConfig.DEBUG || renderer == null) {
            return;
        }
        logSelfCheck("XrRenderer", renderer);
    }

    private static void logSelfCheck(String label, Object target) {
        AuditReport report = auditRetainedFields(target);
        if (!report.isClean()) {
            String msg = String.format(Locale.US,
                    "leak-selfcheck: %s flagged %d app field(s) (~%d KB app buffers): %s",
                    label, report.retainedFields.size(), report.estimatedBytes / 1024L,
                    report.retainedFields);
            LimeLog.warning(msg);
            FileLog.event(msg);
        }
    }

    private static void schedulePostGcReport() {
        ScheduledExecutorService exec = getExecutor();
        exec.schedule(XrLeakDiagnostics::runPostGcDiagnosticLine, POST_GC_DELAY_MS,
                TimeUnit.MILLISECONDS);
    }

    private static ScheduledExecutorService getExecutor() {
        ScheduledExecutorService exec = diagExecutor;
        if (exec != null) {
            return exec;
        }
        synchronized (XrLeakDiagnostics.class) {
            if (diagExecutor == null) {
                diagExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "depth3d-leak-diag");
                    t.setDaemon(true);
                    return t;
                });
            }
            return diagExecutor;
        }
    }

    private static void runPostGcDiagnosticLine() {
        Runtime rt = Runtime.getRuntime();
        rt.gc();
        try {
            Thread.sleep(100L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        rt.gc();

        int survivingCount = 0;
        int retainedFieldsSum = 0;
        long retainedBytesSum = 0L;
        synchronized (destroyedLock) {
            Iterator<WeakReference<Object>> it = destroyedLocalPlayers.iterator();
            while (it.hasNext()) {
                Object ref = it.next().get();
                if (ref == null) {
                    it.remove();
                    continue;
                }
                survivingCount++;
                AuditReport audit = auditRetainedFields(ref);
                retainedFieldsSum += audit.retainedFields.size();
                retainedBytesSum += audit.estimatedBytes;
            }
        }
        long usedBytes = Math.max(0L, rt.totalMemory() - rt.freeMemory());
        long maxBytes = rt.maxMemory();
        long nativeHeapBytes = safeNativeHeapAllocatedSize();
        String line = formatDiagnosticLine(
                localPlayerCreated.get(),
                localPlayerDestroyed.get(),
                survivingCount,
                usedBytes,
                maxBytes,
                nativeHeapBytes,
                retainedFieldsSum,
                retainedBytesSum,
                DepthCtxOrphan.outstanding());
        FileLog.event(line);
    }

    private static long safeNativeHeapAllocatedSize() {
        try {
            return Math.max(0L, Debug.getNativeHeapAllocatedSize());
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    /**
     * Formats the single session-end diagnostic line written to {@code depth3d.log}.
     * Note: {@code survivingAppFlaggedFields} and {@code survivingAppBufferKB} count only
     * {@code com.limelight.*}-declared fields (not Android framework Activity/Window/View trees),
     * while {@code nativeHeapAllocMB} reports process-wide native heap allocations (including
     * native Bitmap pixel storage on Android 8+). {@code orphanedXrCtx} counts native XR contexts
     * whose session has ended but whose depth worker never did, so they are still allocated: any
     * nonzero value is a real native leak (see {@link DepthCtxOrphan}).
     */
    public static String formatDiagnosticLine(int created, int destroyed, int survivingDestroyed,
                                              long javaHeapUsedBytes, long javaHeapMaxBytes,
                                              long nativeHeapAllocBytes,
                                              int survivingAppFlaggedFields,
                                              long survivingAppBufferBytes,
                                              int orphanedXrCtx) {
        double usedMb = javaHeapUsedBytes / (1024.0 * 1024.0);
        double maxMb = javaHeapMaxBytes / (1024.0 * 1024.0);
        double nativeMb = nativeHeapAllocBytes >= 0L
                ? nativeHeapAllocBytes / (1024.0 * 1024.0)
                : -1.0;
        long appBufKb = (survivingAppBufferBytes + 1023L) / 1024L;
        return String.format(Locale.US,
                "leak-diag: localPlayer created=%d destroyed=%d survivingDestroyed=%d "
                        + "javaHeapUsedMB=%.1f javaHeapMaxMB=%.1f nativeHeapAllocMB=%.1f "
                        + "survivingAppFlaggedFields=%d survivingAppBufferKB=%d orphanedXrCtx=%d",
                created, destroyed, survivingDestroyed, usedMb, maxMb, nativeMb,
                survivingAppFlaggedFields, appBufKb, orphanedXrCtx);
    }

    /**
     * Reflects over declared instance fields in {@code com.limelight.*} classes on {@code target}
     * (including 1-level {@link AtomicReference} and array contents, plus {@link TransportBufferQueue}
     * / {@link PanelArtStaging} backing buffers) and reports any lingering reference to buffers,
     * bitmaps, renderers, managers, players, or (when {@code target} is not an Activity) an Activity.
     */
    public static AuditReport auditRetainedFields(Object target) {
        if (target == null) {
            return new AuditReport(Collections.emptyList(), 0L);
        }
        boolean targetIsActivity = isActivityInstance(target);
        List<String> flagged = new ArrayList<>();
        long[] bytes = new long[1];

        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            String className = c.getName();
            if (!className.startsWith("com.limelight.")) {
                continue;
            }
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                Object val;
                try {
                    f.setAccessible(true);
                    val = f.get(target);
                } catch (Throwable ignored) {
                    continue;
                }
                if (val == null) {
                    continue;
                }
                inspectValue(c.getSimpleName() + "." + f.getName(), val, targetIsActivity,
                        flagged, bytes);
            }
        }
        return new AuditReport(flagged, bytes[0]);
    }

    private static void inspectValue(String path, Object val, boolean targetIsActivity,
                                     List<String> flagged, long[] bytesOut) {
        if (val instanceof AtomicReference<?>) {
            Object inner = ((AtomicReference<?>) val).get();
            if (inner != null) {
                inspectValue(path + ".get()", inner, targetIsActivity, flagged, bytesOut);
            }
            return;
        }
        if (val instanceof TransportBufferQueue) {
            TransportBufferQueue q = (TransportBufferQueue) val;
            if (!q.isReleased()) {
                flagged.add(path + "(unreleased TransportBufferQueue)");
                bytesOut[0] += q.getByteCapacity() * 2L;
            }
            return;
        }
        if (val instanceof PanelArtStaging) {
            PanelArtStaging staging = (PanelArtStaging) val;
            long live = staging.getCurrentLiveBytes();
            if (live > 0L) {
                flagged.add(path + "(live PanelArtStaging=" + live + "B)");
                bytesOut[0] += live;
            }
            return;
        }
        if (val instanceof RoomUploadSteps) {
            long held = ((RoomUploadSteps) val).heldBytes();
            if (held > 0L) {
                flagged.add(path + "(RoomUploadSteps holding " + held + "B)");
                bytesOut[0] += held;
            }
            return;
        }
        if (val instanceof MediaCodecDecoderRenderer) {
            // Game keeps decoderRenderer non-null across onDestroy so late moonlight callbacks
            // cannot NPE while conn.stop() runs; only flag if it still holds heavy sub-objects.
            inspectNamedField(path, val, "xrRenderer", targetIsActivity, flagged, bytesOut);
            inspectNamedField(path, val, "glPassthrough", targetIsActivity, flagged, bytesOut);
            inspectNamedField(path, val, "videoDecoder", targetIsActivity, flagged, bytesOut);
            return;
        }
        if (val instanceof ByteBuffer) {
            int cap = ((ByteBuffer) val).capacity();
            flagged.add(path + "(ByteBuffer:" + cap + "B)");
            bytesOut[0] += cap;
            return;
        }
        if (isBitmapInstance(val)) {
            long b = bitmapBytesSafe(val);
            flagged.add(path + "(Bitmap:" + b + "B)");
            bytesOut[0] += b;
            return;
        }
        if (!targetIsActivity && isActivityInstance(val)) {
            flagged.add(path + "(Activity:" + val.getClass().getSimpleName() + ")");
            return;
        }
        if (val.getClass().isArray()) {
            Class<?> comp = val.getClass().getComponentType();
            if (comp != null && !comp.isPrimitive()) {
                int len = Array.getLength(val);
                for (int i = 0; i < len; i++) {
                    Object elem = Array.get(val, i);
                    if (elem != null) {
                        inspectValue(path + "[" + i + "]", elem, targetIsActivity, flagged, bytesOut);
                    }
                }
            }
            return;
        }
        if (isForbiddenType(val.getClass())) {
            flagged.add(path + "(" + val.getClass().getSimpleName() + ")");
            bytesOut[0] += shallowBufferEstimate(val);
        }
    }

    private static void inspectNamedField(String parentPath, Object owner, String fieldName,
                                          boolean targetIsActivity, List<String> flagged,
                                          long[] bytesOut) {
        try {
            Field f = owner.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            Object v = f.get(owner);
            if (v == null) {
                return;
            }
            if (v instanceof XrRenderer) {
                AuditReport sub = auditRetainedFields(v);
                if (!sub.isClean()) {
                    flagged.add(parentPath + "." + fieldName + "(unreleased XrRenderer)");
                    bytesOut[0] += sub.estimatedBytes;
                }
            } else if ("videoDecoder".equals(fieldName)) {
                flagged.add(parentPath + "." + fieldName + "(" + v.getClass().getSimpleName() + ")");
            } else {
                inspectValue(parentPath + "." + fieldName, v, targetIsActivity, flagged, bytesOut);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isForbiddenType(Class<?> clazz) {
        for (Class<?> c = clazz; c != null && c != Object.class; c = c.getSuperclass()) {
            if (FORBIDDEN_CLASS_NAMES.contains(c.getName())) {
                return true;
            }
            for (Class<?> iface : c.getInterfaces()) {
                if (FORBIDDEN_CLASS_NAMES.contains(iface.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isActivityInstance(Object obj) {
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            if ("android.app.Activity".equals(c.getName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBitmapInstance(Object obj) {
        return "android.graphics.Bitmap".equals(obj.getClass().getName());
    }

    private static long bitmapBytesSafe(Object bitmapObj) {
        try {
            Bitmap b = (Bitmap) bitmapObj;
            if (b.isRecycled()) {
                return 0L;
            }
            return b.getAllocationByteCount();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static long shallowBufferEstimate(Object obj) {
        long sum = 0L;
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            if (!c.getName().startsWith("com.limelight.")) {
                continue;
            }
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    if (v instanceof ByteBuffer) {
                        sum += ((ByteBuffer) v).capacity();
                    } else if (v instanceof TransportBufferQueue && !((TransportBufferQueue) v).isReleased()) {
                        sum += ((TransportBufferQueue) v).getByteCapacity() * 2L;
                    } else if (v != null && isBitmapInstance(v)) {
                        sum += bitmapBytesSafe(v);
                    } else if (v instanceof ByteBuffer[]) {
                        for (ByteBuffer b : (ByteBuffer[]) v) {
                            if (b != null) sum += b.capacity();
                        }
                    } else if (v instanceof byte[]) {
                        sum += ((byte[]) v).length;
                    } else if (v instanceof int[]) {
                        sum += ((int[]) v).length * 4L;
                    } else if (v instanceof float[]) {
                        sum += ((float[]) v).length * 4L;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return sum;
    }
}
