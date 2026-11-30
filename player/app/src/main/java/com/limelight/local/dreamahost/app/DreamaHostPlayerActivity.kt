package com.limelight.local.dreamahost.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import com.limelight.LimeLog
import com.limelight.R
import com.limelight.binding.video.XrLeakDiagnostics
import com.limelight.binding.video.XrRenderer
import com.limelight.binding.video.XrShared
import com.limelight.binding.video.XrStartFailure
import com.limelight.local.dreamahost.AudioDelayController
import com.limelight.local.dreamahost.AudioPacket
import com.limelight.local.dreamahost.ControlMessage
import com.limelight.local.dreamahost.DecoderSupport
import com.limelight.local.dreamahost.DepthFrame
import com.limelight.local.dreamahost.DepthFrameRing
import com.limelight.local.dreamahost.DepthShown
import com.limelight.local.dreamahost.DreamaCaps
import com.limelight.local.dreamahost.DreamaDepthAlign
import com.limelight.local.dreamahost.DreamaDepthSource
import com.limelight.local.dreamahost.DreamaEndKind
import com.limelight.local.dreamahost.DreamaHostEndpoint
import com.limelight.local.dreamahost.DreamaHostException
import com.limelight.local.dreamahost.DreamaHostListener
import com.limelight.local.dreamahost.DreamaHostSession
import com.limelight.local.dreamahost.DreamaHostSettings
import com.limelight.local.dreamahost.DreamaInputMapper
import com.limelight.local.dreamahost.DreamaProtocol
import com.limelight.local.dreamahost.DreamaStatsFormatter
import com.limelight.local.dreamahost.EndReason
import com.limelight.local.dreamahost.FramePtsMap
import com.limelight.local.dreamahost.GatedDepthWindow
import com.limelight.local.dreamahost.GatedRingCheck
import com.limelight.local.dreamahost.HoldBoundEstimator
import com.limelight.local.dreamahost.HostDepthCore
import com.limelight.local.dreamahost.HostDepthHealth
import com.limelight.local.dreamahost.HostInfo
import com.limelight.local.dreamahost.PinProvider
import com.limelight.local.dreamahost.ReconnectPolicy
import com.limelight.local.dreamahost.RendererPlan
import com.limelight.local.dreamahost.SessionState
import com.limelight.local.dreamahost.StartStreamRequest
import com.limelight.local.dreamahost.StreamInfo
import com.limelight.local.dreamahost.VideoAccessUnit
import com.limelight.local.dreamahost.VideoFrameLog
import com.limelight.local.dreamahost.gatingWanted
import com.limelight.local.dreamahost.toLabel
import com.limelight.local.library.LibraryScanner
import com.limelight.local.stream.AndroidPrefsStore
import com.limelight.preferences.PreferenceConfiguration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A Mac running Dreama Host, in VR: the session's video into a MediaCodec decoder drawing into the
 * renderer's input surface, Mac depth matched frame by frame (falling back to the on-device model), the
 * Mac's sound, and the controllers and keyboard driving the Mac.
 *
 * Started from the cast page once the Mac is paired. Retriable ends (connection lost, media timeout, ...)
 * reconnect in place with the renderer kept; anything else shows its message and closes. Leaving (the
 * bar's exit, or taking the headset off after it has been focused) ends the stream.
 */
class DreamaHostPlayerActivity : Activity(), XrRenderer.InputListener, XrRenderer.SessionListener {
    companion object {
        const val EXTRA_HOST = "dreama.host"
        const val EXTRA_PORT = "dreama.port"
        const val EXTRA_HOST_ID = "dreama.hostId"
        const val EXTRA_NAME = "dreama.name"

        private const val TAG = "depth3d: dreama-host:"
        private const val END_NOTICE_MS = 4_000L
        private const val STATS_PERIOD_MS = 1_000L
        private const val GATE_PERIOD_MS = 100L
        private const val DEPTH_WAIT_NS = 20_000_000L
    }

    private val playbackToken = Any()
    private val main = Handler(Looper.getMainLooper())
    // Last line of defence: a coroutine that still throws ends the stream with a message, not the process.
    private val crashHandler = CoroutineExceptionHandler { _, e ->
        LimeLog.severe("$TAG coroutine failed: $e")
        main.post { if (!destroyed) fail(getString(R.string.dreama_end_protocol)) }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + crashHandler)
    private val lock = Any()

    // Under lock
    private var renderer: XrRenderer? = null
    private var decoder: HostVideoDecoder? = null
    private var audio: HostAudioPlayer? = null
    @Volatile private var destroyed = false

    private lateinit var endpoint: DreamaHostEndpoint
    private var hostName = ""
    private lateinit var settings: DreamaHostSettings
    private var decoders: DecoderSupport = DecoderSupport.ALL

    @Volatile private var session: DreamaHostSession? = null
    /** The session that reached STREAM_STARTED; its later end is handled from its state. */
    private var streamingSession: DreamaHostSession? = null
    @Volatile private var host: HostInfo? = null
    @Volatile private var stream: StreamInfo? = null
    private var request: StartStreamRequest? = null
    private var rendererStarting = false
    private var streamStartedAtMs = 0L
    private var ending = false

    private val ptsMap = FramePtsMap()
    private val frameLog = VideoFrameLog()
    private val depthRing = DepthFrameRing()
    @Volatile private var depthCore: HostDepthCore? = null
    @Volatile private var hostModelAvailable = true
    @Volatile private var connected = true
    private val reconnect = ReconnectPolicy()

    // Status notices, each once per stream
    private var warnedScreen = false
    private var warnedInput = false
    private var warnedModel = false

    private var lastRendered = 0L
    private var lastStatsMs = 0L
    @Volatile private var overlayOn = false

    // 逐帧 depth (main thread): the gated ring's hold bound, the sound delay that follows its hold and
    // the last 5 s window for the overlay
    @Volatile private var gatedMode = false
    private var holdBound: HoldBoundEstimator? = null
    private val audioDelay = AudioDelayController()
    private val gatedLags = LongArray(64)
    private val gatedStats = LongArray(GatedDepthWindow.SIZE)
    private var lastGatedWindow: GatedDepthWindow? = null
    // On the headset: that 逐帧 really got its ring (main thread, gateStep)
    private val gatedRingCheck = GatedRingCheck()
    private val gatedRingStatus = LongArray(GatedRingCheck.STATUS_SIZE)
    private var gatingOn = false
    // What the renderer was started for: its size, rate, depth and 逐帧 ring stay with the first stream
    @Volatile private var rendererPlan: RendererPlan? = null

    private val input: DreamaInputMapper = DreamaInputMapper(
        send = { e -> session?.sendInput(e) },
        scheduleFlush = { delayNs -> main.postDelayed({ flushInput() }, maxOf(1L, delayNs / 1_000_000L)) },
    )

    private fun flushInput() {
        input.flush()
    }

    // ---- start ----

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val address = intent.getStringExtra(EXTRA_HOST)
        if (address.isNullOrBlank()) {
            finish()
            return
        }
        endpoint = DreamaHostEndpoint(address, intent.getIntExtra(EXTRA_PORT, DreamaProtocol.DEFAULT_CONTROL_PORT),
            intent.getStringExtra(EXTRA_HOST_ID))
        hostName = intent.getStringExtra(EXTRA_NAME).orEmpty()
        settings = DreamaHostSettings.read(AndroidPrefsStore.defaultPrefs(this))
        LibraryScanner.acquirePlaybackHold(playbackToken)
        scope.launch { connectAndStart(first = true) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    /** Connects, starts the stream and (the first time) the renderer. Main thread. */
    private suspend fun connectAndStart(first: Boolean) {
        val identity = DreamaHostDirectory.identity(this)
        if (identity == null) {
            fail(getString(R.string.dreama_identity_unavailable))
            return
        }
        decoders = DreamaHostDirectory.decoders()
        if (destroyed) return
        var pinAsked = false
        val l = SessionListener()
        val s = DreamaHostSession(identity, DreamaHostDirectory.trustStore(this), DreamaHostDirectory.deviceName(),
            decoders.clientCaps(), l)
        l.owner = s
        session = s
        try {
            // Pairing happens on the cast page (repair stays off here): a trusted Mac that no longer knows this
            // headset ends with HOST_FORGOT_HEADSET; one that wants a PIN here was never paired.
            val h = s.connect(endpoint, repair = false, PinProvider { pinAsked = true; null })
            host = h
            if (hostName.isEmpty()) hostName = h.hostName
            val req = settings.toStartStreamRequest(decoders, h.hostCaps)
            request = req
            LimeLog.info("$TAG starting ${req.maxWidth}x${req.maxHeight}@${req.fps} depth=${req.wantDepth} " +
                "align=${settings.depthAlign.key} input=${req.wantInput} on ${h.hostName}")
            val st = s.startStream(req)
            if (destroyed || session !== s) {
                s.stop()
                return
            }
            onStreamStarted(s, h, st, req, first)
        } catch (e: DreamaHostException) {
            if (session !== s) return
            val kind = if (pinAsked) DreamaEndKind.NOT_PAIRED else DreamaEndKind.of(e.reason)
            onSessionEnded(s, e.reason, kind)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A bug or an unexpected platform error: end this session and say so instead of crashing.
            LimeLog.severe("$TAG connect/start failed: $e")
            s.stop()
            if (session !== s) return
            onSessionEnded(s, EndReason.ProtocolError("headset: ${e.javaClass.simpleName}"),
                DreamaEndKind.PROTOCOL_ERROR)
        }
    }

    private fun onStreamStarted(s: DreamaHostSession, h: HostInfo, st: StreamInfo, req: StartStreamRequest,
                                first: Boolean) {
        stream = st
        streamingSession = s
        streamStartedAtMs = SystemClock.uptimeMillis()
        connected = true
        depthCore?.let {
            it.connected = true
            it.depthRequested = st.hasDepth
        }
        warnedScreen = false
        warnedInput = false
        warnedModel = false
        LimeLog.info("$TAG stream ${st.width}x${st.height}@${st.fps} video=${st.videoCodec} " +
            "audio=${st.audioCodec} depth=${st.depthWidth}x${st.depthHeight}@${st.depthFps}")
        input.frameWidth = st.width
        input.frameHeight = st.height
        input.enabled = req.wantInput && DreamaCaps.has(h.hostCaps, DreamaCaps.HOST_INPUT)
        startAudio(st)
        if (first) {
            if (!rendererStarting) {
                rendererStarting = true
                Thread({ startRenderer(st) }, "dreama-host-start").start()
            }
        } else {
            synchronized(lock) {
                decoder?.setStreamSize(st.width, st.height)
            }
            // A new stream: the gated ring forgets the last one's frames and the depths they waited for
            renderer?.resetLiveDepthGate()
            session?.requestKeyframe()
            // The renderer keeps the size, rate, depth and ring it was started for: say when this one differs
            val plan = rendererPlan
            val note = plan?.note(st.width, st.height, st.fps, st.hasDepth) ?: RendererPlan.Note.NONE
            if (plan != null && note != RendererPlan.Note.NONE) {
                plan.logLine(note, st.width, st.height, st.fps, st.hasDepth)?.let { LimeLog.warning("$TAG $it") }
                renderer?.showNotice(getString(R.string.dreama_notice_reconnect_needed),
                    dreamaPlanNote(this, plan, note, st.width, st.height, st.fps))
            } else {
                renderer?.showNotice(getString(R.string.dreama_connected_to, hostName), null)
            }
        }
        // An end that came in before this point was not handled by handleState (not streaming yet).
        (s.state.value as? SessionState.Ended)?.let { onStreamingEnded(s, it.reason) }
    }

    private fun startAudio(st: StreamInfo) {
        val old: HostAudioPlayer?
        synchronized(lock) {
            old = audio
            audio = null
        }
        old?.release()
        if (st.audioCodec == 0) return
        val p = HostAudioPlayer.create(st)
        // A new player keeps the delay the gated ring's hold asks for
        p?.jitter?.setExtraDelayNs(audioDelay.appliedNs)
        synchronized(lock) {
            if (destroyed) {
                p?.release()
                return
            }
            audio = p
        }
    }

    /** Off the main thread: start() waits for the OpenXR session. */
    private fun startRenderer(st: StreamInfo) {
        val prefs = PreferenceConfiguration.readPreferences(applicationContext)
        prefs.enableVrMode = true
        prefs.width = st.width
        prefs.height = st.height
        prefs.fps = st.fps
        prefs.vrDepthMode = XrShared.DEPTH_MODE_MODEL
        val macDepth = settings.depthSource == DreamaDepthSource.MAC && st.hasDepth
        if (macDepth) {
            // Mac depth is cheap here: take every map the Mac sends (up to the renderer's top rate).
            prefs.vrDepthRate = (if (st.depthFps > 0) st.depthFps else st.fps).coerceIn(prefs.vrDepthRate,
                XrShared.DEPTH_RATE_MAX)
        }
        prefs.enablePerfOverlay = settings.statsOverlay
        overlayOn = prefs.enablePerfOverlay
        val plan = RendererPlan(st.width, st.height, st.fps, macSource = settings.depthSource == DreamaDepthSource.MAC,
            hasDepth = st.hasDepth, exact = settings.depthAlign == DreamaDepthAlign.EXACT)
        rendererPlan = plan
        plan.logLine(plan.note(st.width, st.height, st.fps, st.hasDepth), st.width, st.height, st.fps,
            st.hasDepth)?.let { LimeLog.warning("$TAG $it") }

        val r = XrRenderer()
        r.setLocalMedia(false)
        r.setStreamHostName(hostName)
        r.setInputListener(this)
        r.setSessionListener(this)
        if (macDepth) {
            if (settings.depthAlign == DreamaDepthAlign.EXACT) {
                // 逐帧: frames that carry a Mac depth wait in the renderer's ring for it (xr_depthalign.h)
                val frameNs = 1_000_000_000L / maxOf(1, st.fps)
                val est = HoldBoundEstimator(frameNs)
                holdBound = est
                gatedMode = true
                r.setLiveDepthGate(object : XrRenderer.LiveDepthGate {
                    override fun frameNeedsDepth(ptsUs: Long): Boolean =
                        depthCore?.frameNeedsDepth(ptsUs) ?: false

                    override fun depthState(ptsUs: Long): Int =
                        depthCore?.depthState(ptsUs) ?: XrRenderer.LiveDepthGate.GONE

                    override fun wantsDeviceDepth(): Boolean =
                        depthCore?.let { it.source != HostDepthHealth.Source.HOST } ?: false
                }, st.fps.toFloat())
                r.setDepthHoldBoundNs(est.boundNs)
                r.setDepthGating(true)
                gatingOn = true
                LimeLog.info("$TAG depth align exact: hold bound ${est.boundNs / 1_000_000} ms to start")
            }
            r.setDepthSourceFactory { size, local ->
                val core = HostDepthCore(size.width, size.height, ptsMap, frameLog, ring = depthRing,
                    waitNs = DEPTH_WAIT_NS)
                core.cancelled = { destroyed }
                core.connected = connected
                core.hostModelAvailable = hostModelAvailable
                core.depthRequested = stream?.hasDepth ?: true
                depthCore = core
                HostDepthSource(core, local)
            }
        }
        synchronized(lock) {
            if (destroyed) {
                r.cleanup()
                return
            }
        }
        if (!r.start(this, st.width, st.height, prefs)) {
            onVrUnavailable(r.startFailure ?: XrStartFailure.unknown())
            return
        }
        val hevc = st.videoCodec == ControlMessage.StreamStarted.VIDEO_HEVC
        val d = HostVideoDecoder(r.inputSurface, hevc, ptsMap, frameLog,
            onFrameShown = { pts, releaseNs -> r.onVideoFrameMetadata(pts, releaseNs) },
            onNeedKeyframe = { session?.requestKeyframe() })
        d.setStreamSize(st.width, st.height)
        val late: Boolean
        synchronized(lock) {
            late = destroyed
            if (!late) {
                renderer = r
                decoder = d
            }
        }
        if (late) {
            d.release()
            r.prepareForStop()
            r.cleanup()
            return
        }
        session?.requestKeyframe()
        main.post {
            r.showNotice(getString(R.string.dreama_connected_to, hostName), null)
            scheduleStats()
            if (gatedMode) main.postDelayed(gateTick, GATE_PERIOD_MS)
        }
    }

    // ---- session events (media and control threads) ----

    private inner class SessionListener : DreamaHostListener {
        @Volatile var owner: DreamaHostSession? = null

        override fun onVideoFrame(unit: VideoAccessUnit) {
            val d = decoder ?: return
            d.feed(unit)
        }

        override fun onDepthFrame(frame: DepthFrame) {
            val c = depthCore
            if (c != null) c.onDepthFrame(frame) else depthRing.put(frame)
        }

        override fun onAudioPacket(packet: AudioPacket) {
            audio?.push(packet)
        }

        override fun onStatus(status: ControlMessage.Status) {
            main.post { handleStatus(status) }
        }

        override fun onStateChanged(state: SessionState) {
            val s = owner ?: return
            main.post { handleState(s, state) }
        }
    }

    private fun handleStatus(status: ControlMessage.Status) {
        if (destroyed) return
        hostModelAvailable = status.depthModelAvailable
        depthCore?.hostModelAvailable = status.depthModelAvailable
        val r = renderer ?: return
        if (!status.hasScreenRecording && !warnedScreen) {
            warnedScreen = true
            r.showNotice(getString(R.string.dreama_end_no_screen_recording), null)
        } else if (input.enabled && !status.hasAccessibility && !warnedInput) {
            warnedInput = true
            r.showNotice(getString(R.string.dreama_status_no_accessibility), null)
        } else if (request?.wantDepth == true && !status.depthModelAvailable && !warnedModel) {
            warnedModel = true
            r.showNotice(getString(R.string.dreama_status_no_model), null)
        }
    }

    private fun handleState(s: DreamaHostSession, state: SessionState) {
        if (destroyed || session !== s) return
        when (state) {
            is SessionState.Reconnecting -> {
                connected = false
                depthCore?.connected = false
                renderer?.showNotice(getString(R.string.dreama_reconnecting), null)
            }
            is SessionState.Streaming -> {
                connected = true
                depthCore?.connected = true
            }
            // Ends before streaming surface as the exception from connect/startStream instead.
            is SessionState.Ended -> if (streamingSession === s) onStreamingEnded(s, state.reason)
            else -> Unit
        }
    }

    /** A session that had started streaming ended on its own (onStateChanged → Ended). */
    private fun onStreamingEnded(s: DreamaHostSession, reason: EndReason) {
        if (session !== s) return
        onSessionEnded(s, reason, DreamaEndKind.of(reason))
    }

    private fun onSessionEnded(s: DreamaHostSession, reason: EndReason, kind: DreamaEndKind) {
        if (destroyed || ending || session !== s) return
        if (reason == EndReason.Local) return
        LimeLog.info("$TAG session ended: $kind")
        input.releaseAll()
        connected = false
        depthCore?.connected = false
        if (streamStartedAtMs != 0L) reconnect.onStreamed(SystemClock.uptimeMillis() - streamStartedAtMs)
        streamStartedAtMs = 0L
        val delay = if (renderer != null || rendererStarting) reconnect.next(kind) else null
        if (delay != null) {
            renderer?.showNotice(getString(R.string.dreama_reconnecting), null)
            session = null
            main.postDelayed({ if (!destroyed) scope.launch { reconnectNow() } }, delay)
            return
        }
        if (kind == DreamaEndKind.HOST_FORGOT_HEADSET || kind == DreamaEndKind.NOT_PAIRED) {
            // The player never pairs: the Mac's card on the cast page offers 配对 from now on.
            DreamaHostDirectory.markNeedsRepair(endpoint.hostId ?: host?.hostId)
        }
        fail(getString(kind.messageRes()))
    }

    private suspend fun reconnectNow() {
        LimeLog.info("$TAG reconnecting (attempt ${reconnect.attempts})")
        ptsMap.newEpoch()
        frameLog.clear()
        depthCore?.resetStream() ?: depthRing.clear()
        synchronized(lock) {
            decoder?.reset()
            audio?.clear()
        }
        connectAndStart(first = !rendererStarting)
    }

    /** Shows [message] and closes: in the headset when the renderer is up, else as a toast. */
    private fun fail(message: String) {
        if (ending) return
        ending = true
        session?.stop()
        val r = renderer
        if (r != null) {
            r.showNotice(message, null)
            main.postDelayed({ finish() }, END_NOTICE_MS)
        } else {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    // ---- stats overlay ----

    private fun scheduleStats() {
        main.postDelayed(statsTick, STATS_PERIOD_MS)
    }

    private val statsTick = object : Runnable {
        override fun run() {
            if (destroyed) return
            if (overlayOn) postStats()
            main.postDelayed(this, STATS_PERIOD_MS)
        }
    }

    /**
     * 逐帧 depth, every 100 ms: Mac depth health (the depth thread only runs when a depth has come), gating on
     * while Mac depth is in use and off (draining) for on-device depth or a crossfade, the hold bound from the
     * lags the ring measured, the sound delay that follows the hold, and the ring's 5 s window.
     */
    private val gateTick = object : Runnable {
        override fun run() {
            if (destroyed) return
            val r = renderer
            val est = holdBound
            if (r != null && est != null) gateStep(r, est)
            main.postDelayed(this, GATE_PERIOD_MS)
        }
    }

    private fun gateStep(r: XrRenderer, est: HoldBoundEstimator) {
        val now = System.nanoTime()
        val core = depthCore
        val on = if (core != null) {
            val src = core.tickHealth(now)
            gatingWanted(settings.depthAlign, stream?.hasDepth == true, src, core.shown)
        } else {
            true
        }
        if (on != gatingOn) {
            gatingOn = on
            r.setDepthGating(on)
            LimeLog.info("$TAG depth gating ${if (on) "on" else "off (draining)"}" +
                " (source ${core?.source}, shown ${core?.shown})")
        }
        val n = r.takeGatedDepthLags(gatedLags)
        for (i in 0 until n) est.add(gatedLags[i])
        r.setDepthHoldBoundNs(est.boundNs)
        est.takeLogLine(now)?.let { LimeLog.info("$TAG $it") }

        val hold = if (on) r.getGatedHoldNs() else 0L
        audioDelay.update(hold, now)?.let { d ->
            synchronized(lock) { audio }?.jitter?.setExtraDelayNs(d)
            LimeLog.info("$TAG audio delayed ${d / 1_000_000} ms for the depth hold")
        }
        if (r.takeGatedDepthStats(gatedStats)) {
            val w = GatedDepthWindow.of(gatedStats)
            lastGatedWindow = w
            LimeLog.info("$TAG ${w.logLine()}")
        }
        // The start order on the device: the ring got its memory and is presenting frames for their depth
        gatedRingCheck.step(if (r.getGatedRingStatus(gatedRingStatus)) gatedRingStatus else null)?.let {
            if (it.error) LimeLog.severe("$TAG ${it.text}") else LimeLog.info("$TAG ${it.text}")
        }
    }

    private fun postStats() {
        val r = renderer ?: return
        val s = session ?: return
        val st = stream ?: return
        val d = decoder
        val now = SystemClock.uptimeMillis()
        val rendered = d?.rendered?.get() ?: 0L
        val fps = if (lastStatsMs != 0L && now > lastStatsMs) (rendered - lastRendered) * 1000.0 / (now - lastStatsMs)
        else 0.0
        lastRendered = rendered
        lastStatsMs = now
        val core = depthCore
        val shown = when {
            core != null -> core.shown
            settings.depthSource == DreamaDepthSource.DEVICE || !st.hasDepth -> DepthShown.DEVICE
            else -> DepthShown.NONE
        }
        val a = audio
        val text = DreamaStatsFormatter.format(DreamaStatsFormatter.Input(
            stats = s.stats.value,
            decodedFps = fps,
            width = st.width,
            height = st.height,
            codec = if (st.videoCodec == ControlMessage.StreamStarted.VIDEO_HEVC) "HEVC" else "H.264",
            depthSource = shown.toLabel(),
            depthLagFrames = if (shown == DepthShown.MAC || shown == DepthShown.CROSSFADE)
                core?.lastHostLagFrames ?: -1 else -1,
            decoderDropped = d?.dropped?.get() ?: 0L,
            audioLate = a?.jitter?.late ?: 0L,
            audioGaps = a?.jitter?.gaps ?: 0L,
            gated = if (gatedMode) lastGatedWindow else null,
            gatedRing = if (gatedMode) gatedRingCheck.verdict else GatedRingCheck.Verdict.PENDING,
            planNote = rendererPlan?.let { p ->
                dreamaPlanNote(this, p, p.note(st.width, st.height, st.fps, st.hasDepth), st.width, st.height, st.fps)
            },
        ), dreamaStatsLabels(this), dreamaGatedLabels(this))
        r.setOverlayText(text)
    }

    // ---- input ----

    override fun onVrPointerMove(u: Float, v: Float) = input.pointerMove(u, v)
    override fun onVrMouseMove(dx: Int, dy: Int) = input.mouseMove(dx, dy)
    override fun onVrButton(button: Int, down: Boolean) = input.button(button, down)
    override fun onVrScroll(clicks: Int) = input.scroll(clicks)
    override fun onVrGamepadPlugged(plugged: Boolean) {}
    override fun onVrGamepadState(buttons: Int, lt: Int, rt: Int, lx: Int, ly: Int, rx: Int, ry: Int) {}
    override fun onVrKey(code: Int, modifiers: Int) = input.key(code, modifiers)
    override fun onVrModifiers(modifiers: Int) = input.modifiers(modifiers)

    override fun onVrExit() {
        main.post { finish() }
    }

    // ---- renderer session ----

    override fun onVrUnavailable(failure: XrStartFailure) {
        LimeLog.warning("$TAG VR unavailable: $failure")
        val msg = if (failure.isSessionBusy) R.string.vr_fail_session_busy else R.string.player_vr_unavailable
        main.post {
            Toast.makeText(this, getString(msg), Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onVrSessionEnded(reason: String) {
        LimeLog.info("$TAG VR session ended: $reason")
        main.post { finish() }
    }

    // ---- lifecycle ----

    override fun onStop() {
        super.onStop()
        val r = synchronized(lock) { renderer }
        // Before the first focus a boundary prompt can stop us without the user having left.
        if (r != null && r.hasBeenFocused()) finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!this::endpoint.isInitialized) return
        LibraryScanner.releasePlaybackHold(playbackToken)
        main.removeCallbacksAndMessages(null)
        val r: XrRenderer?
        val d: HostVideoDecoder?
        val a: HostAudioPlayer?
        synchronized(lock) {
            destroyed = true
            r = renderer
            d = decoder
            a = audio
            renderer = null
            decoder = null
            audio = null
        }
        input.releaseAll()
        input.enabled = false
        session?.stop()
        session = null
        scope.cancel()
        // The decoder lets go of the renderer's surface before the renderer frees it.
        d?.release()
        a?.release()
        if (r != null) {
            r.prepareForStop()
            r.cleanup()
        }
        XrLeakDiagnostics.onOtherXrPlayerDestroyed("DreamaHostPlayerActivity", this)
    }

}
