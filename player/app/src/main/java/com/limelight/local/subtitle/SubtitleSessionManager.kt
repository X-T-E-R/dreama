package com.limelight.local.subtitle

import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.media3.common.text.CueGroup
import com.limelight.LimeLog
import com.limelight.binding.video.XrRenderer
import com.limelight.local.GlobalPaletteSettings
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Opens a non-plugin local or WebDAV sidecar subtitle stream (implemented in audited host layer). */
fun interface SidecarSubtitleStreamOpener {
    fun open(videoUri: Uri?, subtitleUrl: String, headers: Map<String, String>): InputStream?
}

/**
 * Dedicated off-render-thread coordinator for G3 VR static subtitle rendering:
 * - Owns [SubtitleTimelineController] & [SubtitleRasterizer] exclusively on `HandlerThread("depth3d-subtitle")`.
 * - Performs all external subtitle downloads (plugin `PlaybackInfo.subtitles` via policy-enforced
 *   loaders AND local/WebDAV sidecar `.srt`/`.ass`/`.vtt`) on `depth3d-subtitle-io` completely
 *   decoupled from ExoPlayer so external subtitle failures NEVER fail video playback.
 * - Redraws & uploads the 1440×400 RGBA8 subtitle texture ONLY when cue content or style changes.
 * - Runs a lightweight 25 Hz tick ONLY while an external track is playing (or delayed embedded cues
 *   are queued); stays completely idle otherwise.
 */
class SubtitleSessionManager(
    private val sidecarOpener: SidecarSubtitleStreamOpener,
    private val onExternalTracksDiscovered: (List<ExternalSubtitleDescriptor>) -> Unit,
    private val onExternalLoadFailedChanged: (trackId: String?, failed: Boolean) -> Unit,
) : SubtitlePlaybackSink, Closeable {

    private val thread = HandlerThread("depth3d-subtitle").apply { start() }
    private val handler = Handler(thread.looper)
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "depth3d-subtitle-io").apply { isDaemon = true }
    }
    private val closed = AtomicBoolean(false)
    private val itemGen = AtomicLong(0L)

    private val rasterizer = SubtitleRasterizer()
    private val controller = SubtitleTimelineController { SystemClock.elapsedRealtime() }

    private val externalSpecs = LinkedHashMap<String, ExternalSubtitleSpec>()
    private val parsedCache = HashMap<String, List<SubtitleCue>>()

    @Volatile private var rendererRef: XrRenderer? = null
    private var tickScheduled = false
    private val tickTask = Runnable {
        tickScheduled = false
        if (!closed.get()) {
            evaluateAndPushOnWorker(forceUpload = false)
            scheduleTickIfNeeded()
        }
    }

    fun attachRenderer(renderer: XrRenderer?) {
        rendererRef = renderer
        post {
            if (renderer != null) {
                evaluateAndPushOnWorker(forceUpload = true)
                scheduleTickIfNeeded()
            }
        }
    }

    /**
     * Binds plugin-declared external subtitles (`PlaybackInfo.subtitles`).
     * On stream refresh (`preserveCache = true`), keeps already-parsed cues for unchanged track IDs
     * so URL refresh never drops or flashes the active subtitle.
     */
    fun bindPluginExternalSubtitles(specs: List<ExternalSubtitleSpec>, preserveCache: Boolean) {
        val gen = if (preserveCache) itemGen.get() else itemGen.incrementAndGet()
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
        }
    }

    /** Probes local or WebDAV sibling `.srt`/`.ass`/`.ssa`/`.vtt` files off the main thread. */
    fun probeNonPluginSidecars(videoUri: Uri?, httpHeaders: Map<String, String>) {
        val gen = itemGen.incrementAndGet()
        post {
            externalSpecs.clear()
            parsedCache.clear()
            onExternalTracksDiscovered(emptyList())
        }
        if (videoUri == null) return
        val headersCopy = HashMap(httpHeaders)
        ioExecutor.execute {
            if (closed.get() || itemGen.get() != gen) return@execute
            val discovered = discoverNonPluginSidecarsBlocking(videoUri, headersCopy)
            if (closed.get() || itemGen.get() != gen) return@execute
            post {
                if (closed.get() || itemGen.get() != gen) return@post
                externalSpecs.clear()
                val descriptors = ArrayList<ExternalSubtitleDescriptor>(discovered.size)
                for (s in discovered) {
                    externalSpecs[s.id] = s
                    descriptors.add(ExternalSubtitleDescriptor(s.id, s.label, s.language, s.isDefault, s.origin))
                }
                onExternalTracksDiscovered(descriptors)
            }
        }
    }

    /** Activates OFF, an embedded ExoPlayer track, an unsupported track, or an external track. */
    fun selectTrack(trackId: String?, isExternal: Boolean, isUnsupported: Boolean) {
        post {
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
                evaluateAndPushOnWorker(forceUpload = false)
                return@post
            }
            val cached = parsedCache[trackId]
            if (cached != null) {
                val loadGen = controller.beginExternalLoad(trackId)
                controller.onExternalLoadSucceeded(loadGen, trackId, cached)
                onExternalLoadFailedChanged(trackId, false)
                evaluateAndPushOnWorker(forceUpload = false)
                scheduleTickIfNeeded()
                return@post
            }
            startExternalFetchOnWorker(spec)
        }
    }

    /** Retries loading the currently selected external subtitle track after a failure. */
    fun retryActiveExternalTrack() {
        post {
            val id = controller.activeTrackId ?: return@post
            val spec = externalSpecs[id] ?: return@post
            parsedCache.remove(id)
            startExternalFetchOnWorker(spec)
        }
    }

    /** Receives embedded text or bitmap cues from ExoPlayer `Player.Listener.onCues`. */
    fun onEmbeddedCues(cueGroup: CueGroup) {
        val snap = SubtitleTextLayout.fromMedia3Cues(cueGroup.cues)
        post {
            controller.onEmbeddedCues(snap)
            evaluateAndPushOnWorker(forceUpload = false)
            scheduleTickIfNeeded()
        }
    }

    fun updateSettings(global: GlobalPaletteSettings, offsetMs: Long, screenFovDeg: Float) {
        val settings = SubtitleSettings.fromGlobalPalette(global, offsetMs)
        post {
            controller.updateScreenFovDeg(screenFovDeg)
            controller.updateSettings(settings)
            evaluateAndPushOnWorker(forceUpload = false)
            scheduleTickIfNeeded()
        }
    }

    override fun onNewItemLoading() {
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
            evaluateAndPushOnWorker(forceUpload = false)
            scheduleTickIfNeeded()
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
            evaluateAndPushOnWorker(forceUpload = false)
            scheduleTickIfNeeded()
        }
    }

    override fun onUserSeek(targetMs: Long) {
        post {
            controller.onUserSeek(targetMs)
            evaluateAndPushOnWorker(forceUpload = false)
            scheduleTickIfNeeded()
        }
    }

    override fun onScrubbing(scrubbing: Boolean) {
        post {
            controller.onScrubbing(scrubbing)
            evaluateAndPushOnWorker(forceUpload = false)
        }
    }

    private fun startExternalFetchOnWorker(spec: ExternalSubtitleSpec) {
        val loadGen = controller.beginExternalLoad(spec.id)
        val curItemGen = itemGen.get()
        onExternalLoadFailedChanged(spec.id, false)
        evaluateAndPushOnWorker(forceUpload = false)
        ioExecutor.execute {
            if (closed.get() || itemGen.get() != curItemGen) return@execute
            try {
                val bytes = runBlocking { spec.loader() }
                if (closed.get() || itemGen.get() != curItemGen) return@execute
                val cues = SubtitleParsers.parse(bytes, spec.formatHint, spec.fileNameHint)
                post {
                    if (closed.get() || itemGen.get() != curItemGen) return@post
                    parsedCache[spec.id] = cues
                    if (controller.onExternalLoadSucceeded(loadGen, spec.id, cues)) {
                        onExternalLoadFailedChanged(spec.id, false)
                        evaluateAndPushOnWorker(forceUpload = false)
                        scheduleTickIfNeeded()
                    }
                }
            } catch (e: Throwable) {
                LimeLog.warning("depth3d: external subtitle load failed (${spec.id}): ${e.javaClass.simpleName}")
                post {
                    if (closed.get() || itemGen.get() != curItemGen) return@post
                    if (controller.onExternalLoadFailed(loadGen, spec.id)) {
                        onExternalLoadFailedChanged(spec.id, true)
                        evaluateAndPushOnWorker(forceUpload = false)
                    }
                }
            }
        }
    }

    private fun evaluateAndPushOnWorker(forceUpload: Boolean) {
        val xr = rendererRef ?: return
        val cmd = controller.evaluate(forceUpload = forceUpload)
        if (!cmd.stateChanged && !cmd.needsTextureUpload) return

        if (cmd.visible && cmd.needsTextureUpload) {
            val buf = if (cmd.isBitmap && cmd.bitmap != null) {
                rasterizer.rasterizeBitmap(cmd.bitmap, cmd.settings)
            } else {
                rasterizer.rasterizeText(cmd.lines, cmd.settings, controller.screenFovDeg)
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
        if (closed.get() || tickScheduled) return
        if (controller.needsPeriodicTick) {
            tickScheduled = true
            handler.postDelayed(tickTask, TICK_INTERVAL_MS)
        }
    }

    private fun discoverNonPluginSidecarsBlocking(
        videoUri: Uri,
        reqHeaders: Map<String, String>,
    ): List<ExternalSubtitleSpec> {
        val scheme = videoUri.scheme?.lowercase(Locale.US).orEmpty()
        val out = ArrayList<ExternalSubtitleSpec>()

        if (scheme == "file") {
            val path = videoUri.path ?: return emptyList()
            val videoFile = File(path)
            val parent = videoFile.parentFile ?: return emptyList()
            val stem = videoFile.name.substringBeforeLast('.', "")
            if (stem.isEmpty()) return emptyList()
            val siblings = parent.listFiles() ?: return emptyList()
            val matching = siblings.filter { f ->
                if (!f.isFile || !f.canRead()) return@filter false
                val name = f.name
                val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
                if (ext !in SUPPORTED_SIDECAR_EXTS) return@filter false
                val base = name.substringBeforeLast('.')
                base.equals(stem, ignoreCase = true) ||
                    (base.startsWith("$stem.", ignoreCase = true) && base.length > stem.length + 1)
            }.sortedBy { it.name.lowercase(Locale.US) }

            for (f in matching) {
                val ext = f.name.substringAfterLast('.', "").lowercase(Locale.US)
                val base = f.name.substringBeforeLast('.')
                val langSuffix = if (base.length > stem.length + 1) base.substring(stem.length + 1) else null
                val fileUri = Uri.fromFile(f).toString()
                val label = if (!langSuffix.isNullOrBlank()) {
                    "$langSuffix (${ext.uppercase(Locale.US)})"
                } else {
                    ext.uppercase(Locale.US)
                }
                out.add(
                    ExternalSubtitleSpec(
                        id = "sidecar|file=${f.name}",
                        label = label,
                        language = langSuffix,
                        formatHint = ext,
                        fileNameHint = f.name,
                        isDefault = out.isEmpty(),
                        origin = SubtitleTrackOrigin.EXTERNAL_SIDECAR,
                        loader = { readStreamCapped(sidecarOpener.open(videoUri, fileUri, emptyMap())) },
                    ),
                )
            }
            return out
        }

        if (scheme == "http" || scheme == "https") {
            val candidates = SubtitleParsers.sidecarCandidateUrlsFor(videoUri.toString())
            for ((ext, candidateUrl) in candidates) {
                try {
                    val stream = sidecarOpener.open(videoUri, candidateUrl, reqHeaders) ?: continue
                    // Cache bytes immediately from the successful probe so playback needs no 2nd HTTP GET!
                    val initialBytes = readStreamCapped(stream)
                    if (initialBytes.isNotEmpty()) {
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
                                val reopened = sidecarOpener.open(videoUri, candidateUrl, reqHeaders)
                                if (reopened != null) readStreamCapped(reopened) else initialBytes
                            },
                        )
                        out.add(spec)
                    }
                } catch (_: Throwable) {
                    // Missing sidecar (404/timeout) is normal and must NEVER disrupt playback
                }
            }
        }
        return out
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

    private fun post(block: () -> Unit) {
        if (!closed.get()) {
            handler.post(block)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        itemGen.incrementAndGet()
        ioExecutor.shutdownNow()
        handler.removeCallbacksAndMessages(null)
        handler.post { rasterizer.release() }
        thread.quitSafely()
    }

    companion object {
        private const val TICK_INTERVAL_MS = 40L // 25 Hz external cue check when active & playing
        private val SUPPORTED_SIDECAR_EXTS = setOf("srt", "ass", "ssa", "vtt")
    }
}
