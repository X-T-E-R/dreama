package com.limelight.local.subtitle

import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.media3.common.text.CueGroup
import com.limelight.LimeLog
import com.limelight.binding.video.XrRenderer
import com.limelight.local.DiagnosticLogSanitizer
import com.limelight.local.GlobalPaletteSettings
import com.limelight.local.LocalSidecarEntry
import com.limelight.local.LocalSidecarResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Opens a non-plugin local or WebDAV sidecar subtitle stream (implemented in audited host layer). */
fun interface SidecarSubtitleStreamOpener {
    fun open(videoUri: Uri?, subtitleUrl: String, headers: Map<String, String>): InputStream?
}

/** Discovers local sibling subtitle files for a `file://` or MediaStore `content://` video URI (S10). */
fun interface LocalSidecarSubtitleDiscoverer {
    fun discover(videoUri: Uri): List<LocalSidecarEntry>
}

/**
 * Dedicated off-render-thread coordinator for G3 VR static subtitle rendering:
 * - Owns [SubtitleTimelineController] & [SubtitleRasterizer] exclusively on `HandlerThread("depth3d-subtitle")`.
 * - Performs all external subtitle downloads (plugin `PlaybackInfo.subtitles` via policy-enforced
 *   loaders AND local/WebDAV sidecar `.srt`/`.ass`/`.vtt`) on a cancellable coroutine scope with
 *   explicit per-probe / per-fetch total deadlines (S5), completely decoupled from ExoPlayer.
 * - Cancels in-flight probes/fetches immediately on item switch, track switch, GL unavailability,
 *   or close, and reuses WebDAV probe bytes on first load without a second HTTP GET (S5).
 * - Automatically re-fetches an active `EXTERNAL_FAILED` track when stream refresh delivers fresh
 *   signed URLs via `bindPluginExternalSubtitles(..., preserveCache = true)` (S1).
 * - Stops rasterising & fetching immediately if native subtitle swapchain allocation fails (S8).
 */
class SubtitleSessionManager @JvmOverloads constructor(
    private val sidecarOpener: SidecarSubtitleStreamOpener,
    private val onExternalTracksDiscovered: (List<ExternalSubtitleDescriptor>) -> Unit,
    private val onExternalLoadFailedChanged: (trackId: String?, failed: Boolean) -> Unit,
    private val localDiscoverer: LocalSidecarSubtitleDiscoverer = LocalSidecarSubtitleDiscoverer { uri ->
        if (uri.scheme.equals("file", ignoreCase = true)) {
            uri.path?.let { LocalSidecarResolver.discoverSubtitlesInDirectory(File(it)) }.orEmpty()
        } else {
            emptyList()
        }
    },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val probeDeadlineMs: Long = DEFAULT_PROBE_DEADLINE_MS,
    private val fetchDeadlineMs: Long = DEFAULT_FETCH_DEADLINE_MS,
) : SubtitlePlaybackSink, Closeable {

    private val thread = HandlerThread("depth3d-subtitle").apply { start() }
    private val handler = Handler(thread.looper)
    private val ioScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val ioJobLock = Any()
    private var activeProbeJob: Job? = null
    private var activeFetchJob: Job? = null

    private val closed = AtomicBoolean(false)
    private val glUnavailable = AtomicBoolean(false)
    private val itemGen = AtomicLong(0L)

    private var rasterizer: SubtitleRasterizer? = null
    private val controller = SubtitleTimelineController { SystemClock.elapsedRealtime() }

    private val externalSpecs = LinkedHashMap<String, ExternalSubtitleSpec>()
    private val parsedCache = HashMap<String, List<SubtitleCue>>()

    @Volatile private var rendererRef: XrRenderer? = null
    private var tickScheduled = false
    private val tickTask = Runnable {
        tickScheduled = false
        if (!closed.get() && !glUnavailable.get()) {
            evaluateAndPushOnWorker(forceUpload = false)
            scheduleTickIfNeeded()
        }
    }

    fun attachRenderer(renderer: XrRenderer?) {
        rendererRef = renderer
        post {
            if (renderer != null && !glUnavailable.get()) {
                evaluateAndPushOnWorker(forceUpload = true)
                scheduleTickIfNeeded()
            }
        }
    }

    /**
     * Permanently stops subtitle rasterising, uploading, and external fetching for this session
     * when native subtitle swapchain/flip-buffer allocation fails (S8).
     */
    fun markGlUnavailable() {
        if (!glUnavailable.compareAndSet(false, true)) return
        LimeLog.warning("depth3d: subtitle GL unavailable; stopping subtitle rasterization")
        cancelAllIoJobs()
        post {
            handler.removeCallbacks(tickTask)
            tickScheduled = false
            controller.selectOff()
            onExternalLoadFailedChanged(null, false)
            val xr = rendererRef
            if (xr != null) {
                val s = controller.settings
                xr.setSubtitleState(
                    false, 0, s.posDeg, s.curvatureMode.nativeCode, s.customCurvaturePct.toFloat(),
                    s.floatAuto, s.floatAutoOffsetSteps, s.floatFixedSteps, false,
                )
            }
        }
    }

    /**
     * Binds plugin-declared external subtitles (`PlaybackInfo.subtitles`).
     * On stream refresh (`preserveCache = true`), keeps already-parsed cues for unchanged track IDs
     * AND automatically re-fetches an active `EXTERNAL_FAILED` track using the refreshed URLs (S1).
     */
    fun bindPluginExternalSubtitles(specs: List<ExternalSubtitleSpec>, preserveCache: Boolean) {
        if (!preserveCache) {
            cancelAllIoJobs()
        }
        val gen = if (preserveCache) itemGen.get() else itemGen.incrementAndGet()
        LimeLog.info("depth3d: subtitle bind plugin count=${specs.size} preserveCache=$preserveCache")
        post {
            if (closed.get() || itemGen.get() != gen) return@post
            externalSpecs.clear()
            if (!preserveCache) {
                parsedCache.clear()
            }
            val descriptors = ArrayList<ExternalSubtitleDescriptor>(specs.size)
            for (s in specs) {
                externalSpecs[s.id] = s
                descriptors.add(ExternalSubtitleDescriptor(s.id, s.label, s.language, s.isDefault, s.origin))
            }
            onExternalTracksDiscovered(descriptors)

            // S1: if the active external track previously failed (e.g. expired URL), re-fetch with new URLs
            if (preserveCache && !glUnavailable.get() && controller.isExternalTrackFailed) {
                val failedId = controller.activeTrackId
                val refreshedSpec = failedId?.let { externalSpecs[it] }
                if (refreshedSpec != null) {
                    LimeLog.info("depth3d: subtitle auto-retrying failed track after refresh track=$failedId")
                    parsedCache.remove(failedId)
                    startExternalFetchOnWorker(refreshedSpec)
                }
            }
        }
    }

    /** Probes local (`file://` or MediaStore `content://`) or WebDAV sibling subtitle files with deadline & cancellation (S5/S10). */
    fun probeNonPluginSidecars(videoUri: Uri?, httpHeaders: Map<String, String>) {
        cancelAllIoJobs()
        val gen = itemGen.incrementAndGet()
        post {
            externalSpecs.clear()
            parsedCache.clear()
            onExternalTracksDiscovered(emptyList())
        }
        if (videoUri == null || glUnavailable.get()) return
        val headersCopy = HashMap(httpHeaders)
        val startMs = SystemClock.elapsedRealtime()
        val job = ioScope.launch {
            try {
                val discovered = withTimeout(probeDeadlineMs) {
                    discoverNonPluginSidecarsSuspend(videoUri, headersCopy)
                }
                if (closed.get() || glUnavailable.get() || itemGen.get() != gen) return@launch
                val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                LimeLog.info(
                    "depth3d: subtitle probe non-plugin scheme=${videoUri.scheme ?: "none"} " +
                        "found=${discovered.size} ms=$elapsed",
                )
                post {
                    if (closed.get() || glUnavailable.get() || itemGen.get() != gen) return@post
                    externalSpecs.clear()
                    val descriptors = ArrayList<ExternalSubtitleDescriptor>(discovered.size)
                    for (s in discovered) {
                        externalSpecs[s.id] = s
                        descriptors.add(ExternalSubtitleDescriptor(s.id, s.label, s.language, s.isDefault, s.origin))
                    }
                    onExternalTracksDiscovered(descriptors)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                LimeLog.warning(
                    "depth3d: subtitle probe failed scheme=${videoUri.scheme ?: "none"} " +
                        "error=${e.javaClass.simpleName} msg=${DiagnosticLogSanitizer.sanitizeMessageHead(e.message)} ms=$elapsed",
                )
            }
        }
        setActiveProbeJob(job)
    }

    /** Activates OFF, an embedded ExoPlayer track, an unsupported track, or an external track. */
    fun selectTrack(trackId: String?, isExternal: Boolean, isUnsupported: Boolean) {
        // S5: immediately disconnect any in-flight external fetch for the previous track
        cancelActiveFetchJob()
        post {
            if (glUnavailable.get()) {
                controller.selectOff()
                onExternalLoadFailedChanged(null, false)
                return@post
            }
            LimeLog.info(
                "depth3d: subtitle select track=${trackId ?: "off"} external=$isExternal unsupported=$isUnsupported",
            )
            if (trackId == null) {
                controller.selectOff()
                onExternalLoadFailedChanged(null, false)
                evaluateAndPushOnWorker(forceUpload = false)
                return@post
            }
            if (isUnsupported) {
                controller.selectUnsupported(trackId)
                onExternalLoadFailedChanged(null, false)
                evaluateAndPushOnWorker(forceUpload = false)
                return@post
            }
            if (!isExternal) {
                controller.selectEmbedded(trackId)
                onExternalLoadFailedChanged(null, false)
                evaluateAndPushOnWorker(forceUpload = false)
                scheduleTickIfNeeded()
                return@post
            }
            val spec = externalSpecs[trackId]
            if (spec == null) {
                val loadGen = controller.beginExternalLoad(trackId)
                controller.onExternalLoadFailed(loadGen, trackId)
                onExternalLoadFailedChanged(trackId, true)
                LimeLog.warning("depth3d: subtitle load failed track=$trackId error=MissingSpec")
                evaluateAndPushOnWorker(forceUpload = false)
                return@post
            }
            val cached = parsedCache[trackId]
            if (cached != null) {
                val loadGen = controller.beginExternalLoad(trackId)
                controller.onExternalLoadSucceeded(loadGen, trackId, cached)
                onExternalLoadFailedChanged(trackId, false)
                LimeLog.info("depth3d: subtitle load cache-hit track=$trackId cues=${cached.size}")
                evaluateAndPushOnWorker(forceUpload = false)
                scheduleTickIfNeeded()
                return@post
            }
            startExternalFetchOnWorker(spec)
        }
    }

    /** Retries loading the currently selected external subtitle track after a failure. */
    fun retryActiveExternalTrack() {
        if (glUnavailable.get()) return
        cancelActiveFetchJob()
        post {
            if (glUnavailable.get()) return@post
            val id = controller.activeTrackId ?: return@post
            val spec = externalSpecs[id] ?: return@post
            parsedCache.remove(id)
            startExternalFetchOnWorker(spec)
        }
    }

    /** Receives embedded text or bitmap cues from ExoPlayer `Player.Listener.onCues`. */
    fun onEmbeddedCues(cueGroup: CueGroup) {
        if (glUnavailable.get()) return
        val snap = SubtitleTextLayout.fromMedia3Cues(cueGroup.cues)
        post {
            if (glUnavailable.get()) return@post
            controller.onEmbeddedCues(snap)
            evaluateAndPushOnWorker(forceUpload = false)
            scheduleTickIfNeeded()
        }
    }

    @JvmOverloads
    fun updateSettings(
        global: GlobalPaletteSettings,
        offsetMs: Long,
        screenFovDeg: Float,
        videoAspectRatio: Float = 16.0f / 9.0f,
    ) {
        val settings = SubtitleSettings.fromGlobalPalette(global, offsetMs)
        post {
            controller.updateScreenContext(screenFovDeg, videoAspectRatio)
            controller.updateSettings(settings)
            if (!glUnavailable.get()) {
                evaluateAndPushOnWorker(forceUpload = false)
                scheduleTickIfNeeded()
            }
        }
    }

    override fun onNewItemLoading() {
        cancelAllIoJobs()
        itemGen.incrementAndGet()
        post {
            externalSpecs.clear()
            parsedCache.clear()
            controller.onNewItemLoading()
            onExternalLoadFailedChanged(null, false)
            evaluateAndPushOnWorker(forceUpload = false)
        }
    }

    override fun onPluginRefreshStarted() {
        post {
            controller.onPluginRefreshStarted()
            evaluateAndPushOnWorker(forceUpload = false)
        }
    }

    override fun onPlayerReady(resolvedStartMs: Long, actuallyPlaying: Boolean, playbackSpeed: Float) {
        post {
            controller.onPlayerReady(resolvedStartMs, actuallyPlaying, playbackSpeed)
            if (!glUnavailable.get()) {
                evaluateAndPushOnWorker(forceUpload = false)
                scheduleTickIfNeeded()
            }
        }
    }

    override fun onPlaybackUpdate(
        mediaTimeMs: Long,
        actuallyPlaying: Boolean,
        buffering: Boolean,
        playbackSpeed: Float,
    ) {
        post {
            controller.onPlaybackUpdate(mediaTimeMs, actuallyPlaying, buffering, playbackSpeed)
            if (!glUnavailable.get()) {
                evaluateAndPushOnWorker(forceUpload = false)
                scheduleTickIfNeeded()
            }
        }
    }

    override fun onUserSeek(targetMs: Long) {
        post {
            controller.onUserSeek(targetMs)
            if (!glUnavailable.get()) {
                evaluateAndPushOnWorker(forceUpload = false)
                scheduleTickIfNeeded()
            }
        }
    }

    override fun onScrubbing(scrubbing: Boolean) {
        post {
            controller.onScrubbing(scrubbing)
            if (!glUnavailable.get()) {
                evaluateAndPushOnWorker(forceUpload = false)
            }
        }
    }

    private fun startExternalFetchOnWorker(spec: ExternalSubtitleSpec) {
        if (glUnavailable.get()) return
        cancelActiveFetchJob()
        val loadGen = controller.beginExternalLoad(spec.id)
        val curItemGen = itemGen.get()
        onExternalLoadFailedChanged(spec.id, false)
        evaluateAndPushOnWorker(forceUpload = false)

        val startMs = SystemClock.elapsedRealtime()
        val job = ioScope.launch {
            if (closed.get() || glUnavailable.get() || itemGen.get() != curItemGen) return@launch
            try {
                val bytes = withTimeout(fetchDeadlineMs) {
                    spec.loader()
                }
                ensureActive()
                if (closed.get() || glUnavailable.get() || itemGen.get() != curItemGen) return@launch
                val cues = SubtitleParsers.parse(bytes, spec.formatHint, spec.fileNameHint)
                val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                LimeLog.info(
                    "depth3d: subtitle load ok track=${spec.id} format=${spec.formatHint ?: "auto"} " +
                        "cues=${cues.size} bytes=${bytes.size} ms=$elapsed",
                )
                post {
                    if (closed.get() || glUnavailable.get() || itemGen.get() != curItemGen) return@post
                    parsedCache[spec.id] = cues
                    if (controller.onExternalLoadSucceeded(loadGen, spec.id, cues)) {
                        onExternalLoadFailedChanged(spec.id, false)
                        evaluateAndPushOnWorker(forceUpload = false)
                        scheduleTickIfNeeded()
                    }
                }
            } catch (ce: CancellationException) {
                // Distinguish total-deadline timeout (TimeoutCancellationException) from explicit
                // job cancellation on item/track switch!
                if (ce is kotlinx.coroutines.TimeoutCancellationException) {
                    val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                    LimeLog.warning(
                        "depth3d: subtitle load failed track=${spec.id} error=TimeoutCancellationException " +
                            "msg=deadline_${fetchDeadlineMs}ms ms=$elapsed",
                    )
                    post {
                        if (closed.get() || itemGen.get() != curItemGen) return@post
                        if (controller.onExternalLoadFailed(loadGen, spec.id)) {
                            onExternalLoadFailedChanged(spec.id, true)
                            evaluateAndPushOnWorker(forceUpload = false)
                        }
                    }
                } else {
                    throw ce
                }
            } catch (e: Throwable) {
                val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                LimeLog.warning(
                    "depth3d: subtitle load failed track=${spec.id} error=${e.javaClass.simpleName} " +
                        "msg=${DiagnosticLogSanitizer.sanitizeMessageHead(e.message)} ms=$elapsed",
                )
                post {
                    if (closed.get() || itemGen.get() != curItemGen) return@post
                    if (controller.onExternalLoadFailed(loadGen, spec.id)) {
                        onExternalLoadFailedChanged(spec.id, true)
                        evaluateAndPushOnWorker(forceUpload = false)
                    }
                }
            }
        }
        setActiveFetchJob(job)
    }

    private fun evaluateAndPushOnWorker(forceUpload: Boolean) {
        val xr = rendererRef ?: return
        if (glUnavailable.get()) return
        val cmd = controller.evaluate(forceUpload = forceUpload)
        if (!cmd.stateChanged && !cmd.needsTextureUpload) return

        if (cmd.visible && cmd.needsTextureUpload) {
            val r = rasterizer ?: SubtitleRasterizer().also { rasterizer = it }
            val buf = if (cmd.isBitmap && cmd.bitmaps.isNotEmpty()) {
                r.rasterizeBitmaps(cmd.bitmaps, cmd.settings, cmd.videoAspectRatio)
            } else {
                r.rasterizeText(cmd.lines, cmd.settings, controller.screenFovDeg)
            }
            xr.postSubtitle(buf, cmd.cueId)
        }
        val s = cmd.settings
        xr.setSubtitleState(
            cmd.visible,
            cmd.cueId,
            s.posDeg,
            s.curvatureMode.nativeCode,
            s.customCurvaturePct.toFloat(),
            s.floatAuto,
            s.floatAutoOffsetSteps,
            s.floatFixedSteps,
            cmd.animateDepth,
        )
    }

    private fun scheduleTickIfNeeded() {
        if (closed.get() || glUnavailable.get() || tickScheduled) return
        if (controller.needsPeriodicTick) {
            tickScheduled = true
            handler.postDelayed(tickTask, TICK_INTERVAL_MS)
        }
    }

    private suspend fun discoverNonPluginSidecarsSuspend(
        videoUri: Uri,
        reqHeaders: Map<String, String>,
    ): List<ExternalSubtitleSpec> {
        val scheme = videoUri.scheme?.lowercase(Locale.US).orEmpty()
        val out = ArrayList<ExternalSubtitleSpec>()

        if (scheme == "file" || scheme == "content") {
            val entries = localDiscoverer.discover(videoUri)
            for (entry in entries) {
                coroutineContextCheck()
                val label = if (!entry.languageSuffix.isNullOrBlank()) {
                    "${entry.languageSuffix} (${entry.extension.uppercase(Locale.US)})"
                } else {
                    entry.extension.uppercase(Locale.US)
                }
                out.add(
                    ExternalSubtitleSpec(
                        id = "sidecar|file=${entry.displayName}",
                        label = label,
                        language = entry.languageSuffix,
                        formatHint = entry.extension,
                        fileNameHint = entry.displayName,
                        isDefault = out.isEmpty(),
                        origin = SubtitleTrackOrigin.EXTERNAL_SIDECAR,
                        loader = { readStreamCapped(sidecarOpener.open(videoUri, entry.uriString, emptyMap())) },
                    ),
                )
            }
            return out
        }

        if (scheme == "http" || scheme == "https") {
            val candidates = SubtitleParsers.sidecarCandidateUrlsFor(videoUri.toString())
            for ((ext, candidateUrl) in candidates) {
                coroutineContextCheck()
                try {
                    val stream = sidecarOpener.open(videoUri, candidateUrl, reqHeaders) ?: continue
                    val initialBytes = readStreamCapped(stream)
                    if (initialBytes.isNotEmpty()) {
                        // S5: reuse probe bytes on first load without a 2nd HTTP GET;
                        // clearing after first consumption ensures explicit Retry re-fetches cleanly.
                        val prefetched = AtomicReference<ByteArray?>(initialBytes)
                        val id = "sidecar|webdav=$ext"
                        val spec = ExternalSubtitleSpec(
                            id = id,
                            label = ext.uppercase(Locale.US),
                            language = null,
                            formatHint = ext,
                            fileNameHint = "subtitle.$ext",
                            isDefault = out.isEmpty(),
                            origin = SubtitleTrackOrigin.EXTERNAL_SIDECAR,
                            loader = {
                                val cached = prefetched.getAndSet(null)
                                cached ?: readStreamCapped(sidecarOpener.open(videoUri, candidateUrl, reqHeaders))
                            },
                        )
                        out.add(spec)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Missing sidecar (404/timeout) is normal and must NEVER disrupt playback
                }
            }
        }
        return out
    }

    private suspend fun coroutineContextCheck() {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
    }

    private fun readStreamCapped(stream: InputStream?): ByteArray {
        if (stream == null) throw java.io.IOException("Subtitle stream unavailable")
        stream.use { input ->
            val bos = ByteArrayOutputStream(8192)
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > SubtitleParsers.MAX_SUBTITLE_BYTES) {
                    throw java.io.IOException("Subtitle exceeds max byte limit")
                }
                bos.write(buf, 0, n)
            }
            return bos.toByteArray()
        }
    }

    private fun setActiveProbeJob(job: Job) {
        val prev: Job?
        synchronized(ioJobLock) {
            prev = activeProbeJob
            activeProbeJob = job
        }
        prev?.cancel()
    }

    private fun setActiveFetchJob(job: Job) {
        val prev: Job?
        synchronized(ioJobLock) {
            prev = activeFetchJob
            activeFetchJob = job
        }
        prev?.cancel()
    }

    private fun cancelActiveFetchJob() {
        val job: Job?
        synchronized(ioJobLock) {
            job = activeFetchJob
            activeFetchJob = null
        }
        job?.cancel()
    }

    private fun cancelAllIoJobs() {
        val probe: Job?
        val fetch: Job?
        synchronized(ioJobLock) {
            probe = activeProbeJob
            fetch = activeFetchJob
            activeProbeJob = null
            activeFetchJob = null
        }
        probe?.cancel()
        fetch?.cancel()
    }

    private fun post(block: () -> Unit) {
        if (!closed.get()) {
            handler.post(block)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        itemGen.incrementAndGet()
        cancelAllIoJobs()
        ioScope.cancel()
        handler.removeCallbacksAndMessages(null)
        handler.post {
            rasterizer?.release()
            rasterizer = null
        }
        thread.quitSafely()
    }

    companion object {
        private const val TICK_INTERVAL_MS = 40L // 25 Hz external cue check when active & playing
        const val DEFAULT_PROBE_DEADLINE_MS = 10_000L
        const val DEFAULT_FETCH_DEADLINE_MS = 15_000L
    }
}
