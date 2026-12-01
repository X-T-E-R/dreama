package com.limelight.local.danmaku

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.limelight.LimeLog
import com.limelight.binding.video.XrRenderer
import com.limelight.binding.video.XrShared
import com.limelight.local.DiagnosticLogSanitizer
import com.limelight.local.GlobalPaletteSettings
import com.limelight.local.LocalSidecarResolver
import com.limelight.local.PaletteController
import com.limelight.local.PaletteEnvironment
import com.limelight.local.PluginPlayerSession
import com.limelight.local.StereoSourceFormat
import com.limelight.local.plugin.DanmakuItem
import com.limelight.local.plugin.LiveDanmakuConfig
import com.limelight.local.stream.DepthStrength
import java.io.Closeable
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToLong

/** Opens a non-plugin local or WebDAV sidecar `.xml` stream (implemented in audited host layer). */
fun interface SidecarXmlStreamOpener {
    fun open(videoUri: Uri?, xmlUrl: String, headers: Map<String, String>): InputStream?
}

/** Sink updated by [DanmakuContextSync.syncFromPalette]; implemented by [DanmakuSessionManager] and [DanmakuEngine]. */
interface DanmakuContextSink {
    fun applySyncedDanmakuContext(
        global: GlobalPaletteSettings,
        fovDeg: Float,
        aspect: Float,
        distM: Float,
        stereoActive: Boolean,
        sourceFormat: StereoSourceFormat,
        cylinderSupported: Boolean,
        roomOn: Boolean,
        screenCenterElevDeg: Float,
        screenCurved: Boolean,
        screenRadiusM: Float,
        screenPitchDeg: Float?,
        belowTopOffsetDeg: Float,
    )
}

/**
 * Production bridge syncing [PaletteController] and [DanmakuContextSink] from live screen
 * curvature, elevation, pitch, and under-screen subtitle reserve (called by `LocalPlayerXR`).
 */
object DanmakuContextSync {
    @JvmStatic
    fun syncFromPalette(
        palette: PaletteController,
        sink: DanmakuContextSink,
        videoWidth: Int,
        videoHeight: Int,
        contentPhiDeg: Float,
        screenCenterElevDeg: Float,
        screenPitchDeg: Float?,
        belowSubtitleReserveDeg: Float,
        nativeLayout: NativeDanmakuResolvedLayout?,
    ) {
        val g = palette.global
        val w = if (videoWidth > 0) videoWidth else 1920
        val h = if (videoHeight > 0) videoHeight else 1080
        val fmt = palette.effectiveSourceFormat
        val aspect = PaletteController.effectiveVideoAspect(w, h, fmt, palette.aspectRatioMode)
        val effReserve = if (belowSubtitleReserveDeg > 0.0f) belowSubtitleReserveDeg else 0.0f
        palette.videoAspect = aspect
        palette.contentPhiDeg = contentPhiDeg
        palette.screenCenterElevDeg = screenCenterElevDeg
        palette.screenPitchDeg = screenPitchDeg
        palette.belowSubtitleReserveDeg = effReserve
        palette.nativeDanmakuLayout = nativeLayout
        val stereoOn = palette.effectiveStrength != DepthStrength.OFF ||
            (fmt != StereoSourceFormat.AUTO && !fmt.isImmersive)
        val inRoom = g.environment == PaletteEnvironment.THEATER
        val curve = g.screenCurvaturePct / 100.0f
        val screenCurved = palette.cylinderSupported && !inRoom && curve > DanmakuDepthMath.SCREEN_CURVE_EPS
        val screenRadiusM = if (screenCurved) {
            DanmakuDepthMath.screenCurvatureRadius(g.screenDistM, curve)
        } else {
            0.0f
        }
        sink.applySyncedDanmakuContext(
            global = g,
            fovDeg = g.screenFovDeg,
            aspect = aspect,
            distM = g.screenDistM,
            stereoActive = stereoOn,
            sourceFormat = fmt,
            cylinderSupported = palette.cylinderSupported,
            roomOn = inRoom,
            screenCenterElevDeg = screenCenterElevDeg,
            screenCurved = screenCurved,
            screenRadiusM = screenRadiusM,
            screenPitchDeg = screenPitchDeg,
            belowTopOffsetDeg = effReserve,
        )
    }
}

/**
 * Thread-safe holder and native-telemetry dispatcher for live screen geometry flowing from
 * `inputState` (`IN_SCREEN_CENTER_ELEV_TENTHS`, `IN_SCREEN_PITCH_TENTHS`,
 * `IN_SUBTITLE_BELOW_RESERVE_TENTHS`) through `XrRenderer` -> `LocalPlayerXR` ->
 * [DanmakuContextSync].
 */
class DanmakuLiveScreenGeometry {
    @Volatile var screenCenterElevDeg: Float = 0.0f
        private set
    @Volatile var screenPitchDeg: Float = Float.NaN
        private set
    @Volatile var belowSubtitleReserveDeg: Float = 0.0f
        private set

    fun updateFromRenderer(elevDeg: Float, pitchDeg: Float, belowReserveDeg: Float) {
        screenCenterElevDeg = elevDeg
        screenPitchDeg = pitchDeg
        belowSubtitleReserveDeg = if (belowReserveDeg > 0.0f) belowReserveDeg else 0.0f
    }

    fun resolvedPitchOrNull(): Float? =
        if (screenPitchDeg.isNaN()) null else screenPitchDeg

    fun applyToPalette(palette: PaletteController) {
        palette.screenCenterElevDeg = screenCenterElevDeg
        palette.screenPitchDeg = resolvedPitchOrNull()
        palette.belowSubtitleReserveDeg = belowSubtitleReserveDeg
    }

    fun syncDanmakuContext(
        palette: PaletteController,
        sink: DanmakuContextSink,
        videoWidth: Int,
        videoHeight: Int,
        contentPhiDeg: Float,
        nativeLayout: NativeDanmakuResolvedLayout?,
    ) {
        DanmakuContextSync.syncFromPalette(
            palette = palette,
            sink = sink,
            videoWidth = videoWidth,
            videoHeight = videoHeight,
            contentPhiDeg = contentPhiDeg,
            screenCenterElevDeg = screenCenterElevDeg,
            screenPitchDeg = resolvedPitchOrNull(),
            belowSubtitleReserveDeg = belowSubtitleReserveDeg,
            nativeLayout = nativeLayout,
        )
    }

    companion object {
        /**
         * Production telemetry dispatcher called from `XrRenderer`'s frame loop. Decodes
         * `IN_SCREEN_CENTER_ELEV_TENTHS`, `IN_SCREEN_PITCH_TENTHS`, and
         * `IN_SUBTITLE_BELOW_RESERVE_TENTHS` and forwards any >= 0.1 deg change to [listener].
         */
        @JvmStatic
        fun dispatchInputState(
            inputState: FloatArray?,
            lastReported3: FloatArray?,
            listener: XrRenderer.InputListener?,
        ): Boolean {
            if (inputState == null || lastReported3 == null || listener == null
                || inputState.size < XrShared.IN_SLOTS || lastReported3.size < 3
            ) {
                return false
            }
            val screenElev = inputState[XrShared.IN_SCREEN_CENTER_ELEV_TENTHS] / 10.0f
            val screenPitch = inputState[XrShared.IN_SCREEN_PITCH_TENTHS] / 10.0f
            val subBelowReserve = maxOf(0.0f, inputState[XrShared.IN_SUBTITLE_BELOW_RESERVE_TENTHS] / 10.0f)
            val elevChanged = lastReported3[0].isNaN()
                || kotlin.math.abs(screenElev - lastReported3[0]) >= 0.1f
            val pitchChanged = lastReported3[1].isNaN()
                || kotlin.math.abs(screenPitch - lastReported3[1]) >= 0.1f
            val reserveChanged = lastReported3[2].isNaN()
                || kotlin.math.abs(subBelowReserve - lastReported3[2]) >= 0.1f
            if (!elevChanged && !pitchChanged && !reserveChanged) {
                return false
            }
            lastReported3[0] = screenElev
            lastReported3[1] = screenPitch
            lastReported3[2] = subBelowReserve
            if (elevChanged) {
                listener.onVrScreenCenterElevChanged(screenElev)
            }
            listener.onVrScreenGeometryChanged(screenElev, screenPitch, subBelowReserve)
            return true
        }
    }
}

/**
 * Dedicated off-render-thread coordinator owning [DanmakuWindowFetcher], [DanmakuEngine], and
 * [DanmakuRasterizer] for [com.limelight.local.LocalPlayerXR].
 *
 * Key guarantees:
 * - Runs track allocation, collision checks, and premultiplied RGBA8 rasterization on
 *   `HandlerThread("depth3d-danmaku")` at ~20 Hz while native GL interpolates smoothly at 72/90 Hz
 *   using monotonic `(anchorTimelineMs, System.nanoTime())` anchors (zero snapshot jitter).
 * - Sidecar `.xml` network/file I/O runs on a SEPARATE `depth3d-danmaku-io` thread with generation
 *   cancellation and per-60s-window bucketing so slow WebDAV I/O NEVER blocks seek or settings.
 * - Plugin fetches use `fetchDanmakuIfIdle` (`tryLock`, ~5 s timeout, max concurrency 1) and pause
 *   while `refreshInFlight` or `!ready` so danmaku NEVER blocks `playback` or stream refresh.
 * - Throttles per-tick spawns to remaining native upload queue space, retries rejected uploads on
 *   subsequent ticks, and tags every instance with `(slotIndex, generation)` so un-uploaded or
 *   reused slots NEVER render stale/corrupt text.
 */
class DanmakuSessionManager @JvmOverloads constructor(
    context: Context,
    previewStrings: DanmakuPreviewStrings,
    private val sidecarOpener: SidecarXmlStreamOpener,
    private val onSupportChanged: (supported: Boolean) -> Unit,
    private val onLoadFailedChanged: (failed: Boolean) -> Unit,
    private val onWindowEmptyChanged: (empty: Boolean) -> Unit = {},
) : DanmakuPlaybackSink, DanmakuContextSink, Closeable {
    private val appContext = context.applicationContext
    private val thread = HandlerThread("depth3d-danmaku").apply { start() }
    private val handler = Handler(thread.looper)
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "depth3d-danmaku-io").apply { isDaemon = true }
    }
    private val closed = AtomicBoolean(false)
    private val glUnavailable = AtomicBoolean(false)
    private val sidecarLoadGen = AtomicLong(0L)

    private val rasterizer = DanmakuRasterizer()
    private val engine = DanmakuEngine(
        clock = { SystemClock.elapsedRealtime() },
        measurer = rasterizer,
        previewStrings = previewStrings,
        monoClockNs = System::nanoTime,
        deferSlotRelease = true,
    )
    private val fetcher = DanmakuWindowFetcher(
        onWindowReady = { windowIndex, items ->
            post {
                engine.ingestWindowItems(items, windowIndex)
                tickOnWorker(forcePush = false)
            }
        },
        onLoadStateChanged = { failed ->
            onLoadFailedChanged(failed)
        },
        onWindowEmptyChanged = { empty ->
            onWindowEmptyChanged(empty)
        },
    )

    // Pre-allocated JNI transfer & native-layout polling buffers (worker thread only; zero per-tick alloc)
    private val packedInstances = FloatArray(XrShared.DANMAKU_MAX_ITEMS * XrShared.DANMAKU_INSTANCE_FLOATS)
    private val nativeLayoutScratch = FloatArray(NativeDanmakuResolvedLayout.NATIVE_FLOAT_COUNT)
    private val lastNativeLayoutRaw = FloatArray(NativeDanmakuResolvedLayout.NATIVE_FLOAT_COUNT)
    private var hasLastNativeLayoutRaw: Boolean = false

    // Latest playback position & renderer published lock-free from main / render threads
    @Volatile private var rendererRef: XrRenderer? = null
    @Volatile private var latestMediaMs: Long = 0L
    @Volatile private var latestPlaybackSpeed: Float = 1.0f
    @Volatile private var btAudioLagMs: Long = 0L
    @Volatile private var latestContentPhiDeg: Float = 0.0f
    @Volatile private var hasActiveSource: Boolean = false
    private val activeLiveSource = AtomicReference<BiliLiveDanmakuSource?>(null)
    private val nextLiveItemId = AtomicLong(1_000_000_000L)
    private var requestedOutlineMode: Int = XrShared.DANMAKU_OUTLINE_NONE
    private var previewUntilWallMs: Long = 0L
    private var tabPreviewActive: Boolean = false
    @Volatile private var immersiveSuspended: Boolean = false
    private var playbackFetchPaused: Boolean = false
    private var givenSettings: DanmakuSettings? = null
    private var deferredSidecarBind: (() -> Unit)? = null

    // D1 rate-limited diagnostic state (worker thread only)
    private var firstItemLoggedForItem: Boolean = false
    private var lastLoggedEnabled: Boolean? = null
    private var lastZeroVisibleReason: String? = null
    private var lastZeroVisibleLogMs: Long = 0L

    private var tickScheduled = false
    private val tickTask = Runnable {
        tickScheduled = false
        if (!closed.get()) {
            tickOnWorker(forcePush = false)
            scheduleNextTickIfNeeded()
        }
    }

    internal fun currentRendererForTest(): XrRenderer? = rendererRef

    fun attachRenderer(renderer: XrRenderer?) {
        if (closed.get()) {
            rendererRef = null
            return
        }
        rendererRef = renderer
        post {
            hasLastNativeLayoutRaw = false
            if (renderer != null && !closed.get()) {
                renderer.clearDanmakuAtlas()
                engine.onSeek(latestMediaMs)
                engine.commitPublishedSnapshot()
                engine.atlas.clear()
                if (hasActiveSource && engine.currentSettings.on) {
                    fetcher.hydrateEngineAround(latestMediaMs, engine)
                }
                tickOnWorker(forcePush = true)
                scheduleNextTickIfNeeded()
            }
        }
    }

    /**
     * Permanently stops danmaku fetching & ticking for this session when native GPU atlas/swapchain
     * initialization fails so we never keep polling plugin `danmaku` endpoints pointlessly.
     */
    fun markGlUnavailable() {
        if (!glUnavailable.compareAndSet(false, true)) return
        LimeLog.warning("depth3d: danmaku GL unavailable; stopping danmaku fetcher and worker")
        sidecarLoadGen.incrementAndGet()
        stopLiveSource()
        hasActiveSource = false
        onLoadFailedChanged(false)
        onWindowEmptyChanged(false)
        post {
            handler.removeCallbacks(tickTask)
            tickScheduled = false
            fetcher.setFetchPaused(true)
            fetcher.setDataSource(null, engine.currentSettings.mergeDuplicates)
            engine.resetForNewItem(latestMediaMs)
            tickOnWorker(forcePush = true)
        }
    }

    /** Configures a plugin item's danmaku source through non-blocking [PluginPlayerSession.fetchDanmakuIfIdle]. */
    @JvmOverloads
    fun bindPluginSource(
        session: PluginPlayerSession?,
        supported: Boolean,
        startMediaMs: Long,
        mergeDuplicates: Boolean,
        sourceId: String? = null,
    ) {
        sidecarLoadGen.incrementAndGet()
        stopLiveSource()
        val effectiveSupported = supported && session != null
        hasActiveSource = effectiveSupported && !glUnavailable.get()
        latestMediaMs = startMediaMs.coerceAtLeast(0L)
        val safeSrc = DiagnosticLogSanitizer.sanitizeMessageHead(sourceId ?: "plugin", 40)
        LimeLog.info(
            "depth3d: danmaku bind sourceId=$safeSrc pluginDeclaresDanmaku=${if (effectiveSupported) "yes" else "no"} " +
                "sidecar=no startMs=$latestMediaMs glUnavailable=${glUnavailable.get()}",
        )
        onSupportChanged(effectiveSupported)
        onLoadFailedChanged(false)
        onWindowEmptyChanged(false)
        post {
            deferredSidecarBind = null
            hasLastNativeLayoutRaw = false
            firstItemLoggedForItem = false
            lastZeroVisibleReason = null
            engine.resetForNewItem(startMediaMs)
            rendererRef?.clearDanmakuAtlas()
            if (effectiveSupported && !glUnavailable.get()) {
                val src = DanmakuDataSource { fromMs, toMs ->
                    val list = session.fetchDanmakuIfIdle(fromMs, toMs)
                    if (list == null) DanmakuFetchResult.Busy else DanmakuFetchResult.Loaded(list)
                }
                fetcher.setDataSource(
                    source = src,
                    mergeDuplicates = mergeDuplicates,
                    maxConcurrency = DanmakuWindowFetcher.MAX_CONCURRENT_PLUGIN_FETCHES,
                )
                fetcher.ensureWindowsFor(startMediaMs)
            } else {
                fetcher.setDataSource(null, mergeDuplicates)
            }
            tickOnWorker(forcePush = true)
            scheduleNextTickIfNeeded()
        }
    }

    /**
     * Probes and binds a local (`file://` or MediaStore `content://` via [LocalSidecarResolver])
     * or WebDAV sidecar `.xml` file on the dedicated [ioExecutor] (S10), indexing parsed items by
     * 60-second window bucket so [DanmakuWindowFetcher] serves only active windows.
     */
    @JvmOverloads
    fun bindSidecarXmlSource(
        videoUri: Uri?,
        httpHeaders: Map<String, String>,
        startMediaMs: Long,
        mergeDuplicates: Boolean,
        sourceId: String? = null,
    ) {
        val loadGen = sidecarLoadGen.incrementAndGet()
        stopLiveSource()
        hasActiveSource = false
        latestMediaMs = startMediaMs.coerceAtLeast(0L)
        val safeSrc = DiagnosticLogSanitizer.sanitizeMessageHead(sourceId ?: "local", 40)
        onSupportChanged(false)
        onLoadFailedChanged(false)
        onWindowEmptyChanged(false)
        post {
            deferredSidecarBind = null
            hasLastNativeLayoutRaw = false
            firstItemLoggedForItem = false
            lastZeroVisibleReason = null
            engine.resetForNewItem(startMediaMs)
            rendererRef?.clearDanmakuAtlas()
            fetcher.setDataSource(null, mergeDuplicates)
            tickOnWorker(forcePush = true)
        }
        if (videoUri == null || glUnavailable.get()) {
            LimeLog.info(
                "depth3d: danmaku bind sourceId=$safeSrc pluginDeclaresDanmaku=no sidecar=no " +
                    "reason=${if (glUnavailable.get()) "gl_unavailable" else "no_uri"}",
            )
            return
        }
        val scheme = videoUri.scheme?.lowercase(Locale.US).orEmpty()
        val headersCopy = HashMap(httpHeaders)
        ioExecutor.execute {
            if (closed.get() || glUnavailable.get() || sidecarLoadGen.get() != loadGen) return@execute
            val xmlUrl = if (scheme == "content" || scheme == "file") {
                LocalSidecarResolver.findSiblingDanmakuXmlUri(appContext, videoUri)
                    ?: DanmakuXmlParser.sidecarXmlUrlFor(videoUri.toString())
            } else {
                DanmakuXmlParser.sidecarXmlUrlFor(videoUri.toString())
            }
            if (xmlUrl == null) {
                LimeLog.info(
                    "depth3d: danmaku bind sourceId=$safeSrc pluginDeclaresDanmaku=no sidecar=no scheme=$scheme",
                )
                return@execute
            }
            if (immersiveSuspended) {
                post {
                    if (closed.get() || sidecarLoadGen.get() != loadGen) return@post
                    val rebind = {
                        if (!closed.get() && sidecarLoadGen.get() == loadGen) {
                            bindSidecarXmlSource(
                                videoUri, headersCopy, latestMediaMs,
                                givenSettings?.mergeDuplicates ?: mergeDuplicates, sourceId,
                            )
                        }
                    }
                    if (immersiveSuspended) {
                        LimeLog.info("depth3d: danmaku sidecar for sourceId=$safeSrc deferred while immersive")
                        deferredSidecarBind = rebind
                    } else {
                        rebind()
                    }
                }
                return@execute
            }
            val parsed = loadSidecarXmlBlocking(videoUri, xmlUrl, headersCopy)
            if (closed.get() || glUnavailable.get() || sidecarLoadGen.get() != loadGen) return@execute
            if (parsed == null || parsed.isEmpty()) {
                LimeLog.info(
                    "depth3d: danmaku bind sourceId=$safeSrc pluginDeclaresDanmaku=no sidecar=no scheme=$scheme items=0",
                )
                return@execute
            }

            // Bucket once by 60-second window so playback only slices active windows in O(1)
            val buckets = HashMap<Int, ArrayList<DanmakuItem>>()
            for (item in parsed) {
                val w = (item.timeMs / DanmakuWindowFetcher.WINDOW_MS).toInt()
                buckets.getOrPut(w) { ArrayList() }.add(item)
            }
            val totalCount = parsed.size
            post {
                if (closed.get() || glUnavailable.get() || sidecarLoadGen.get() != loadGen) return@post
                hasActiveSource = true
                onSupportChanged(true)
                val src = DanmakuDataSource { fromMs, _ ->
                    val w = (fromMs / DanmakuWindowFetcher.WINDOW_MS).toInt()
                    DanmakuFetchResult.Loaded(buckets[w] ?: emptyList())
                }
                fetcher.setDataSource(
                    source = src,
                    mergeDuplicates = mergeDuplicates,
                    maxConcurrency = DanmakuWindowFetcher.MAX_CONCURRENT_LOCAL_FETCHES,
                )
                fetcher.ensureWindowsFor(latestMediaMs)
                LimeLog.info(
                    "depth3d: danmaku bind sourceId=$safeSrc pluginDeclaresDanmaku=no sidecar=yes " +
                        "items=$totalCount windows=${buckets.size}",
                )
                tickOnWorker(forcePush = true)
                scheduleNextTickIfNeeded()
            }
        }
    }

    /**
     * Binds a native host live danmaku WebSocket client (e.g. Bilibili Live via
     * [BiliLiveDanmakuSource]), pushing incoming comments straight into [DanmakuEngine] on the
     * danmaku worker thread without ever touching `PluginRuntime.callMutex`.
     */
    @JvmOverloads
    fun bindLiveDanmakuSource(
        config: LiveDanmakuConfig?,
        startMediaMs: Long = 0L,
        sourceId: String? = null,
    ) {
        val loadGen = sidecarLoadGen.incrementAndGet()
        stopLiveSource()
        val supported = config != null && config.provider.equals("bilibili", ignoreCase = true) && config.roomId > 0L
        hasActiveSource = supported && !glUnavailable.get()
        latestMediaMs = startMediaMs.coerceAtLeast(0L)
        onSupportChanged(supported)
        onLoadFailedChanged(false)
        onWindowEmptyChanged(false)
        post {
            stopLiveSource()
            if (closed.get() || sidecarLoadGen.get() != loadGen) return@post
            hasLastNativeLayoutRaw = false
            firstItemLoggedForItem = false
            lastZeroVisibleReason = null
            engine.resetForNewItem(latestMediaMs)
            rendererRef?.clearDanmakuAtlas()
            fetcher.setDataSource(null, engine.currentSettings.mergeDuplicates)
            if (supported && !glUnavailable.get()) {
                val cfg = config
                val safeSrc = DiagnosticLogSanitizer.sanitizeMessageHead(sourceId ?: "bili-live", 40)
                LimeLog.info("depth3d: danmaku bind live sourceId=$safeSrc roomId=${cfg.roomId}")
                val live = BiliLiveDanmakuSource(
                    config = cfg,
                    timestampProviderMs = { effectiveDanmakuMediaMs(latestMediaMs) },
                    onDanmaku = { batch ->
                        if (closed.get() || glUnavailable.get() || sidecarLoadGen.get() != loadGen) return@BiliLiveDanmakuSource
                        val liveTimeMs = effectiveDanmakuMediaMs(latestMediaMs)
                        val rawItems = batch.mapNotNull { item ->
                            val clean = DanmakuDepthMath.sanitizeText(item.text)
                            if (clean.isEmpty()) return@mapNotNull null
                            DanmakuRawItem(
                                id = nextLiveItemId.getAndIncrement(),
                                timeMs = liveTimeMs,
                                text = clean,
                                colorRgb = DanmakuDepthMath.parseColorRgb(item.color),
                                mode = item.mode,
                                repeatCount = 1,
                                windowIndex = -1,
                            )
                        }
                        if (rawItems.isNotEmpty()) {
                            post {
                                if (!closed.get() && !glUnavailable.get() && sidecarLoadGen.get() == loadGen) {
                                    engine.ingestLiveItems(rawItems)
                                    tickOnWorker(forcePush = false)
                                    scheduleNextTickIfNeeded()
                                }
                            }
                        }
                    },
                )
                activeLiveSource.getAndSet(live)?.close()
                if (closed.get() || sidecarLoadGen.get() != loadGen) {
                    stopLiveSource()
                    return@post
                }
                live.start()
            }
            tickOnWorker(forcePush = true)
            scheduleNextTickIfNeeded()
        }
    }

    /**
     * Binds pre-resolved danmaku items (e.g. from [DanDanPlayMatcher] 16 MB MD5 lookup for
     * local/SMB/WebDAV anime/movies), bucketed into 60-second windows for O(1) window slicing.
     */
    @JvmOverloads
    fun bindResolvedDanmakuItems(
        items: List<DanmakuItem>,
        startMediaMs: Long,
        mergeDuplicates: Boolean,
        sourceId: String? = null,
    ) {
        sidecarLoadGen.incrementAndGet()
        stopLiveSource()
        latestMediaMs = startMediaMs.coerceAtLeast(0L)
        if (items.isEmpty() || glUnavailable.get()) {
            hasActiveSource = false
            onSupportChanged(false)
            onLoadFailedChanged(false)
            onWindowEmptyChanged(false)
            return
        }
        val buckets = HashMap<Int, ArrayList<DanmakuItem>>()
        for (item in items) {
            val w = (item.timeMs.coerceAtLeast(0L) / DanmakuWindowFetcher.WINDOW_MS).toInt()
            buckets.getOrPut(w) { ArrayList() }.add(item)
        }
        val safeSrc = DiagnosticLogSanitizer.sanitizeMessageHead(sourceId ?: "dandanplay", 40)
        post {
            if (closed.get() || glUnavailable.get()) return@post
            hasLastNativeLayoutRaw = false
            firstItemLoggedForItem = false
            lastZeroVisibleReason = null
            engine.resetForNewItem(latestMediaMs)
            rendererRef?.clearDanmakuAtlas()
            hasActiveSource = true
            onSupportChanged(true)
            onLoadFailedChanged(false)
            onWindowEmptyChanged(false)
            val src = DanmakuDataSource { fromMs, _ ->
                val w = (fromMs / DanmakuWindowFetcher.WINDOW_MS).toInt()
                DanmakuFetchResult.Loaded(buckets[w] ?: emptyList())
            }
            fetcher.setDataSource(
                source = src,
                mergeDuplicates = mergeDuplicates,
                maxConcurrency = DanmakuWindowFetcher.MAX_CONCURRENT_LOCAL_FETCHES,
            )
            fetcher.ensureWindowsFor(latestMediaMs)
            LimeLog.info(
                "depth3d: danmaku bind resolved sourceId=$safeSrc items=${items.size} windows=${buckets.size}",
            )
            tickOnWorker(forcePush = true)
            scheduleNextTickIfNeeded()
        }
    }

    private fun stopLiveSource() {
        val prev = activeLiveSource.getAndSet(null)
        runCatching { prev?.close() }
    }

    override fun applySyncedDanmakuContext(
        global: GlobalPaletteSettings,
        fovDeg: Float,
        aspect: Float,
        distM: Float,
        stereoActive: Boolean,
        sourceFormat: StereoSourceFormat,
        cylinderSupported: Boolean,
        roomOn: Boolean,
        screenCenterElevDeg: Float,
        screenCurved: Boolean,
        screenRadiusM: Float,
        screenPitchDeg: Float?,
        belowTopOffsetDeg: Float,
    ) {
        updateSettings(global)
        updateScreenAndStereo(
            fovDeg = fovDeg,
            aspect = aspect,
            distM = distM,
            stereoActive = stereoActive,
            sourceFormat = sourceFormat,
            cylinderSupported = cylinderSupported,
            roomOn = roomOn,
            screenCenterElevDeg = screenCenterElevDeg,
            screenCurved = screenCurved,
            screenRadiusM = screenRadiusM,
            screenPitchDeg = screenPitchDeg,
            belowTopOffsetDeg = belowTopOffsetDeg,
            screenNearSaved = global.screenNearSaved,
        )
    }

    fun updateSettings(global: GlobalPaletteSettings) {
        val given = DanmakuSettings.fromGlobalPalette(global)
        post {
            givenSettings = given
            applySettingsOnWorker(given)
        }
    }

    fun setImmersiveSuspended(suspended: Boolean) {
        if (closed.get()) return
        post {
            if (immersiveSuspended == suspended) return@post
            immersiveSuspended = suspended
            LimeLog.info(
                if (suspended) "depth3d: danmaku stood down, immersive video active"
                else "depth3d: danmaku resumed for flat video",
            )
            applyFetchPauseOnWorker()
            givenSettings?.let { applySettingsOnWorker(it) }
            if (!suspended) {
                val rebind = deferredSidecarBind
                deferredSidecarBind = null
                rebind?.invoke()
            }
        }
    }

    private fun applyFetchPauseOnWorker() {
        fetcher.setFetchPaused(fetchPausedFor(playbackFetchPaused, glUnavailable.get(), immersiveSuspended))
    }

    private fun applySettingsOnWorker(given: DanmakuSettings) {
        val dm = effectiveSettings(given, immersiveSuspended)
        if (lastLoggedEnabled != dm.on) {
            lastLoggedEnabled = dm.on
            LimeLog.info(
                "depth3d: danmaku toggle enabled=${dm.on} hasSource=$hasActiveSource " +
                    "glUnavailable=${glUnavailable.get()} immersive=$immersiveSuspended",
            )
        }
        fetcher.setMergeDuplicates(dm.mergeDuplicates)
        engine.updateSettings(dm)
        if (dm.on && hasActiveSource) {
            fetcher.ensureWindowsFor(latestMediaMs)
            fetcher.hydrateEngineAround(latestMediaMs, engine)
        }
        tickOnWorker(forcePush = true)
        scheduleNextTickIfNeeded()
    }

    @JvmOverloads
    fun updateScreenAndStereo(
        fovDeg: Float,
        aspect: Float,
        distM: Float,
        stereoActive: Boolean,
        sourceFormat: StereoSourceFormat,
        cylinderSupported: Boolean = true,
        roomOn: Boolean = false,
        screenCenterElevDeg: Float = 0.0f,
        screenCurved: Boolean = false,
        screenRadiusM: Float = 0.0f,
        screenPitchDeg: Float? = null,
        belowTopOffsetDeg: Float = 0.0f,
        screenNearSaved: Boolean? = null,
    ) {
        post {
            rasterizer.setScreenFovDeg(fovDeg)
            engine.updateScreenContext(
                fovDeg = fovDeg,
                aspect = aspect,
                distM = distM,
                stereoActive = stereoActive,
                sourceFormat = sourceFormat,
                contentPhiDeg = latestContentPhiDeg,
                cylinderSupported = cylinderSupported,
                roomOn = roomOn,
                screenCenterElevDeg = screenCenterElevDeg,
                screenCurved = screenCurved,
                screenRadiusM = screenRadiusM,
                screenPitchDeg = screenPitchDeg,
                belowTopOffsetDeg = belowTopOffsetDeg,
                screenNearSaved = screenNearSaved,
            )
            rasterizer.setTexelsPerDeg(engine.computeZoneLayout().texelsPerDeg)
            tickOnWorker(forcePush = false)
        }
    }

    /** Called lock-free from XR render thread with latest smoothed 98th-percentile content disparity. */
    fun offerContentPhiFromRenderThread(contentPhiDeg: Float) {
        latestContentPhiDeg = contentPhiDeg
    }

    override fun setFetchPaused(paused: Boolean) {
        post {
            playbackFetchPaused = paused
            applyFetchPauseOnWorker()
        }
    }

    override fun setPausedWithoutPosition() {
        post {
            engine.setPaused(true)
            tickOnWorker(forcePush = false)
        }
    }

    /** Updates active Bluetooth audio lag compensation in ms (`[-500, +500]`) so danmaku matches BT ears + video. */
    fun setBluetoothAudioLagMs(lagMs: Long) {
        val clamped = lagMs.coerceIn(-MAX_BT_AUDIO_LAG_MS, MAX_BT_AUDIO_LAG_MS)
        if (btAudioLagMs == clamped) return
        btAudioLagMs = clamped
        post {
            tickOnWorker(forcePush = true)
            scheduleNextTickIfNeeded()
        }
    }

    private fun effectiveDanmakuMediaMs(rawMediaMs: Long): Long =
        compensatedMediaTimeMs(rawMediaMs, btAudioLagMs, latestPlaybackSpeed)

    override fun updatePlaybackPosition(mediaTimeMs: Long, playing: Boolean, playbackSpeed: Float) {
        latestMediaMs = mediaTimeMs.coerceAtLeast(0L)
        latestPlaybackSpeed = if (playbackSpeed.isFinite()) playbackSpeed.coerceIn(0.25f, 4.0f) else 1.0f
        post {
            engine.setPlaybackSpeed(playbackSpeed)
            engine.setPaused(!playing)
            val syncedMs = effectiveDanmakuMediaMs(latestMediaMs)
            if (hasActiveSource && engine.currentSettings.on) {
                fetcher.ensureWindowsFor(syncedMs)
            }
            tickOnWorker(forcePush = false)
            scheduleNextTickIfNeeded()
        }
    }

    override fun setScrubbing(scrubbing: Boolean) {
        post {
            engine.setScrubbing(scrubbing)
            tickOnWorker(forcePush = true)
        }
    }

    override fun onSeek(targetMs: Long) {
        latestMediaMs = targetMs.coerceAtLeast(0L)
        post {
            val syncedMs = effectiveDanmakuMediaMs(latestMediaMs)
            rendererRef?.clearDanmakuAtlas()
            engine.onSeek(syncedMs)
            engine.commitPublishedSnapshot()
            engine.atlas.clear()
            if (hasActiveSource && engine.currentSettings.on) {
                fetcher.onSeek(syncedMs)
                fetcher.hydrateEngineAround(syncedMs, engine)
            }
            tickOnWorker(forcePush = true)
            scheduleNextTickIfNeeded()
        }
    }

    fun setPreviewRequested(requested: Boolean) {
        setOutlineAndPreview(
            outlineMode = if (requested) XrShared.DANMAKU_OUTLINE_IDLE else XrShared.DANMAKU_OUTLINE_NONE,
            tabPreview = requested,
        )
    }

    /** Updates §6.13 outline visibility and moving preview state (only when danmaku is ON). */
    fun setOutlineAndPreview(outlineMode: Int, tabPreview: Boolean) {
        post {
            requestedOutlineMode = outlineMode
            tabPreviewActive = tabPreview
            val timedPreview = SystemClock.elapsedRealtime() < previewUntilWallMs
            engine.setPreviewRequested(
                requested = tabPreviewActive || timedPreview,
                allowWhenDanmakuOff = false,
            )
            tickOnWorker(forcePush = true)
            scheduleNextTickIfNeeded()
        }
    }

    /** Triggers a 3-second moving preview when adjusting Float / Layer on Tab 0 (3D) (§6.13, only when danmaku is ON). */
    fun pulseDepthPreview(durationMs: Long = 3_000L) {
        post {
            if (!engine.currentSettings.on) {
                return@post
            }
            previewUntilWallMs = SystemClock.elapsedRealtime() + durationMs.coerceAtLeast(500L)
            engine.setPreviewRequested(requested = true, allowWhenDanmakuOff = false)
            tickOnWorker(forcePush = true)
            scheduleNextTickIfNeeded()
        }
    }

    fun retryFetch() {
        if (glUnavailable.get()) return
        post {
            if (!glUnavailable.get()) {
                fetcher.retryCurrentWindow()
            }
        }
    }

    private fun tickOnWorker(forcePush: Boolean) {
        val xr = rendererRef
        engine.updateContentPhi(latestContentPhiDeg)

        // Single source of truth: read native's resolved zone layout into a reused scratch buffer,
        // compare in place, and allocate/adopt only when the raw layout payload actually changed.
        val nativeLayoutChanged = if (xr != null) {
            if (xr.readDanmakuResolvedLayout(nativeLayoutScratch)) {
                if (!hasLastNativeLayoutRaw || !nativeLayoutScratch.contentEquals(lastNativeLayoutRaw)) {
                    nativeLayoutScratch.copyInto(lastNativeLayoutRaw)
                    hasLastNativeLayoutRaw = true
                    engine.applyNativeResolvedLayout(
                        NativeDanmakuResolvedLayout.fromNativeArray(nativeLayoutScratch),
                    )
                } else {
                    false
                }
            } else if (hasLastNativeLayoutRaw) {
                hasLastNativeLayoutRaw = false
                engine.applyNativeResolvedLayout(null)
            } else {
                false
            }
        } else {
            false
        }

        // Expire temporary 3D-tab depth preview cleanly once its 3 s pulse finishes
        if (previewUntilWallMs > 0L && SystemClock.elapsedRealtime() >= previewUntilWallMs) {
            previewUntilWallMs = 0L
            engine.setPreviewRequested(requested = tabPreviewActive, allowWhenDanmakuOff = false)
        }
        rasterizer.setTexelsPerDeg(engine.computeZoneLayout().texelsPerDeg)

        // Ensure any cached windows in [curWin-1 .. curWin+1] are resident before stepping
        // (covers normal forward playback advancing into previously cached windows).
        val syncedMediaMs = effectiveDanmakuMediaMs(latestMediaMs)
        if (hasActiveSource && engine.currentSettings.on) {
            fetcher.hydrateEngineAround(syncedMediaMs, engine)
        }

        // Throttle per-tick spawns against remaining native upload ring headroom so bursts
        // never drop patches or exceed DANMAKU_UPLOAD_QUEUE_CAP.
        val pendingUploads = engine.activeItems.count { !it.rasterized }
        val maxNewSpawns = if (xr == null) {
            0
        } else {
            val freeQueue = xr.getDanmakuUploadQueueFree()
            (freeQueue - pendingUploads).coerceIn(0, MAX_SPAWNS_PER_TICK)
        }

        val res = engine.step(syncedMediaMs, maxNewSpawns)
        if (res.clockReset && hasActiveSource && engine.currentSettings.on) {
            // An unannounced forward/backward jump pruned scheduled windows inside step();
            // re-hydrate cached windows around the new position and ensure missing ones fetch.
            fetcher.ensureWindowsFor(syncedMediaMs)
            fetcher.hydrateEngineAround(syncedMediaMs, engine)
        }
        if (xr == null) {
            engine.commitPublishedSnapshot()
            return
        }

        // Rasterize and upload ALL un-uploaded active items (retrying any rejected on earlier ticks)
        var anyUploaded = false
        for (item in engine.activeItems) {
            if (item.rasterized) continue
            val slot = item.atlasSlot ?: continue
            val buf = rasterizer.rasterizeToRgbaBuffer(item.displayText, item.colorRgb, slot)
            if (xr.uploadDanmakuAtlasPatch(
                    slot.x, slot.y, slot.width, slot.height,
                    slot.slotIndex, slot.generation, buf,
                )
            ) {
                item.rasterized = true
                anyUploaded = true
            } else {
                // Native queue temporarily full: retry remaining items on next 50 ms tick
                break
            }
        }

        if (res.snapshotChanged || anyUploaded || nativeLayoutChanged || forcePush) {
            val count = engine.packInstances(packedInstances)
            val s = engine.currentSettings
            val snapZone = res.zoneLayout ?: engine.computeZoneLayout()
            val snapTexMarginDeg = if (snapZone.texMarginV > 0.001f && snapZone.texMarginV < 0.45f) {
                snapZone.heightDeg * (2.0f * snapZone.texMarginV) / (1.0f - 2.0f * snapZone.texMarginV)
            } else {
                DanmakuDepthMath.ZONE_TEX_MARGIN_DEG
            }
            // B4 + B8 + S1 (§6.13): Kotlin owns policy (glUnavailable, settings.on, active source /
            // preview / outline); native overlayShouldInitDanmakuGl enforces the render-thread guard
            // (never initializes GL or renders outline when wantEnabled == 0).
            val outlineForNative = if (s.on && !glUnavailable.get()) requestedOutlineMode else XrShared.DANMAKU_OUTLINE_NONE
            val enabledForNative = shouldEnableNativeDanmaku(
                glUnavailable = glUnavailable.get(),
                danmakuOn = s.on,
                hasActiveSource = hasActiveSource,
                previewActive = engine.isPreviewActive,
                outlineMode = outlineForNative,
            )
            if (count > 0 && !firstItemLoggedForItem && !engine.isPreviewActive) {
                firstItemLoggedForItem = true
                lastZeroVisibleReason = null
                LimeLog.info("depth3d: danmaku first item emitted mediaMs=$latestMediaMs active=$count")
            }
            xr.setDanmakuSnapshot(
                enabledForNative,
                engine.effectivePausedForRender,
                engine.activeAnchorTimelineMs,
                res.anchorMonoNs,
                res.clockReset,
                res.areaBotFrac,
                s.opacityPct / 100.0f,
                s.curvatureMode.nativeCode,
                s.customCurvaturePct.toFloat(),
                s.floatAuto,
                s.floatPct.toFloat(),
                s.spreadPct(),
                s.position.nativeCode,
                s.area.ordinal,
                s.overhangDeg,
                s.gapDeg,
                s.rows,
                s.fontAngularDeg(),
                s.backingMode.nativeCode,
                s.shadowOn,
                s.debugLiftInsideCap,
                outlineForNative,
                res.animateDepthTransition,
                s.surroundManual,
                s.surroundAzOffsetDeg,
                s.surroundElevDeg,
                s.surroundRadiusM,
                snapZone.effectivePos.nativeCode,
                snapZone.widthDeg,
                snapZone.heightDeg,
                snapTexMarginDeg,
                packedInstances,
                count,
            )
            // Release slots freed before this snapshot strictly AFTER publishing it so same-tick
            // allocations never overwrite atlas pixels still referenced by the previous snapshot.
            engine.commitPublishedSnapshot()
        }
        maybeLogZeroVisibleDiagnosticOnWorker()
    }

    /** D1: rate-limited diagnostic explaining why 0 danmaku items are visible while enabled. */
    private fun maybeLogZeroVisibleDiagnosticOnWorker() {
        val s = engine.currentSettings
        if (!s.on) return
        if (engine.activeItems.isNotEmpty()) {
            lastZeroVisibleReason = null
            return
        }
        if (engine.isPaused) return
        val curWin = fetcher.windowIndexFor(latestMediaMs)
        val cached = fetcher.getCachedWindow(curWin)
        val reason = when {
            glUnavailable.get() -> "gl_unavailable"
            !hasActiveSource -> "no_source"
            fetcher.isLoadFailed -> "fetch_failing"
            fetcher.isWindowInFlight(curWin) -> "fetching"
            cached != null && cached.isEmpty() -> "window_empty"
            cached != null && cached.isNotEmpty() && cached.all { s.isBlocked(it.mode, it.colorRgb) } -> "filtered_to_zero"
            else -> return
        }
        val now = SystemClock.elapsedRealtime()
        if (reason != lastZeroVisibleReason || now - lastZeroVisibleLogMs >= ZERO_VISIBLE_LOG_INTERVAL_MS) {
            lastZeroVisibleReason = reason
            lastZeroVisibleLogMs = now
            LimeLog.info("depth3d: danmaku 0 visible reason=$reason mediaMs=$latestMediaMs seg=$curWin")
        }
    }

    private fun scheduleNextTickIfNeeded() {
        if (closed.get() || glUnavailable.get() || tickScheduled) return
        val sOn = engine.currentSettings.on
        if (!sOn) return
        val hasPendingUploads = engine.activeItems.any { !it.rasterized }
        val previewOrOutline = engine.isPreviewActive || tabPreviewActive
            || SystemClock.elapsedRealtime() < previewUntilWallMs
            || requestedOutlineMode > XrShared.DANMAKU_OUTLINE_NONE
        if (previewOrOutline || (hasActiveSource
            && (!engine.isPaused || engine.activeItems.isNotEmpty() || hasPendingUploads))
        ) {
            tickScheduled = true
            handler.postDelayed(tickTask, TICK_INTERVAL_MS)
        }
    }

    private fun post(block: () -> Unit) {
        if (!closed.get()) {
            handler.post(block)
        }
    }

    private fun loadSidecarXmlBlocking(
        videoUri: Uri?,
        xmlUrl: String,
        headers: Map<String, String>,
    ): List<DanmakuItem>? {
        return try {
            sidecarOpener.open(videoUri, xmlUrl, headers)?.use { stream ->
                DanmakuXmlParser.parse(stream)
            }
        } catch (e: Exception) {
            LimeLog.info("depth3d: sidecar danmaku XML not available (" + e.javaClass.simpleName + ")")
            null
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        rendererRef = null
        sidecarLoadGen.incrementAndGet()
        stopLiveSource()
        fetcher.close()
        ioExecutor.shutdownNow()
        handler.removeCallbacksAndMessages(null)
        handler.post {
            rendererRef = null
            engine.clearAll()
            rasterizer.release()
        }
        thread.quitSafely()
    }

    companion object {
        private const val TICK_INTERVAL_MS = 50L // 20 Hz worker tick; native GL interpolates at 72/90 Hz
        private const val MAX_SPAWNS_PER_TICK = 12
        private const val ZERO_VISIBLE_LOG_INTERVAL_MS = 10_000L
        const val MAX_BT_AUDIO_LAG_MS = 500L

        /**
         * Deducts Bluetooth A2DP/LE Audio wall-clock lag (`lagMs * playbackSpeed`) from the master
         * audio clock so danmaku arrival matches delayed Bluetooth audio and video presentation.
         */
        @JvmStatic
        fun compensatedMediaTimeMs(rawMediaMs: Long, btAudioLagMs: Long, playbackSpeed: Float): Long {
            val base = rawMediaMs.coerceAtLeast(0L)
            val clampedLag = btAudioLagMs.coerceIn(-MAX_BT_AUDIO_LAG_MS, MAX_BT_AUDIO_LAG_MS)
            if (clampedLag == 0L) return base
            val spd = if (playbackSpeed.isFinite()) playbackSpeed.coerceIn(0.25f, 4.0f) else 1.0f
            return (base - (clampedLag * spd).roundToLong()).coerceAtLeast(0L)
        }

        /**
         * S1: Policy gate deciding whether native danmaku rendering & lazy GL init are enabled.
         * Agrees with native `overlayShouldInitDanmakuGl(wantEnabled, outlineMode)`:
         * - Kotlin decides whether danmaku is enabled (`!glUnavailable && danmakuOn && (hasActiveSource || previewActive || outline)`).
         * - Native enforces the render-thread invariant (never initializes GL or draws outline when `wantEnabled == 0`).
         */
        @JvmStatic
        fun effectiveSettings(given: DanmakuSettings, immersiveSuspended: Boolean): DanmakuSettings =
            if (immersiveSuspended && given.on) given.copy(on = false) else given

        @JvmStatic
        fun fetchPausedFor(playbackPaused: Boolean, glUnavailable: Boolean, immersiveSuspended: Boolean): Boolean =
            playbackPaused || glUnavailable || immersiveSuspended

        @JvmStatic
        fun shouldEnableNativeDanmaku(
            glUnavailable: Boolean,
            danmakuOn: Boolean,
            hasActiveSource: Boolean,
            previewActive: Boolean,
            outlineMode: Int,
        ): Boolean {
            if (glUnavailable || !danmakuOn) return false
            return hasActiveSource || previewActive || outlineMode > XrShared.DANMAKU_OUTLINE_NONE
        }
    }
}
