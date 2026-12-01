package com.limelight.local.subtitle

import com.limelight.binding.video.ScreenReadout
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Abstract playback-state sink driven by [LocalSubtitlePlaybackBridge] and implemented by
 * [SubtitleSessionManager] (or a deterministic fake in JVM integration tests).
 */
interface SubtitlePlaybackSink {
    fun onNewItemLoading()
    fun onPluginRefreshStarted()
    fun onPlayerReady(resolvedStartMs: Long, actuallyPlaying: Boolean, playbackSpeed: Float)
    fun onPlaybackUpdate(mediaTimeMs: Long, actuallyPlaying: Boolean, buffering: Boolean, playbackSpeed: Float)
    fun onUserSeek(targetMs: Long)
    fun onScrubbing(scrubbing: Boolean)
}

/**
 * Pure-Kotlin ExoPlayer -> Subtitle wiring bridge mirroring [com.limelight.local.danmaku.LocalDanmakuPlaybackBridge]:
 * - Suppresses `position = 0` ticks BEFORE `STATE_READY` and during plugin URL refresh so
 *   0:00 subtitles never flash before resuming at e.g. 40:30.
 * - Freezes media-clock extrapolation immediately during `STATE_BUFFERING` even when
 *   `playWhenReady == true` so active subtitles stay cleanly on screen without drifting ahead.
 * - Propagates pause, playback speed (0.5x–2.0x), seek, scrubbing, episode switch, and refresh.
 */
class LocalSubtitlePlaybackBridge(
    private val sink: SubtitlePlaybackSink,
) {
    private var ready: Boolean = false
    private var refreshInFlight: Boolean = false
    private var scrubbing: Boolean = false

    val isReady: Boolean get() = ready
    val isRefreshing: Boolean get() = refreshInFlight
    val isScrubbing: Boolean get() = scrubbing

    fun onNewItemLoading() {
        ready = false
        refreshInFlight = false
        scrubbing = false
        sink.onNewItemLoading()
    }

    fun onPluginRefreshStarted() {
        ready = false
        refreshInFlight = true
        sink.onPluginRefreshStarted()
    }

    fun onPlayerReady(resolvedStartMs: Long, actuallyPlaying: Boolean, playbackSpeed: Float) {
        ready = true
        refreshInFlight = false
        sink.onPlayerReady(resolvedStartMs.coerceAtLeast(0L), actuallyPlaying, playbackSpeed)
    }

    fun onPlaybackUpdate(
        positionMs: Long,
        playbackState: Int,
        playWhenReady: Boolean,
        errored: Boolean,
        playbackSpeed: Float,
    ) {
        if (!ready || refreshInFlight) return
        val isReady = playbackState == PLAYBACK_STATE_READY
        val isBuffering = playbackState == PLAYBACK_STATE_BUFFERING
        val actuallyPlaying = isReady && playWhenReady && !errored && !scrubbing
        sink.onPlaybackUpdate(
            mediaTimeMs = positionMs.coerceAtLeast(0L),
            actuallyPlaying = actuallyPlaying,
            buffering = isBuffering,
            playbackSpeed = playbackSpeed,
        )
    }

    fun onUserSeek(targetMs: Long) {
        if (!ready) return
        sink.onUserSeek(targetMs.coerceAtLeast(0L))
    }

    fun onScrubStart() {
        scrubbing = true
        sink.onScrubbing(true)
    }

    fun onScrubEnd(commitTargetMs: Long?) {
        scrubbing = false
        sink.onScrubbing(false)
        if (commitTargetMs != null && ready) {
            sink.onUserSeek(commitTargetMs.coerceAtLeast(0L))
        }
    }

    companion object {
        const val PLAYBACK_STATE_IDLE = 1
        const val PLAYBACK_STATE_BUFFERING = 2
        const val PLAYBACK_STATE_READY = 3
        const val PLAYBACK_STATE_ENDED = 4
    }
}

/** Active mode of the subtitle rendering controller. */
enum class SubtitleActiveMode {
    OFF,
    EMBEDDED,
    EXTERNAL_LOADING,
    EXTERNAL_READY,
    EXTERNAL_FAILED,
    UNSUPPORTED,
}

/** Pure output produced by [SubtitleTimelineController.evaluate] telling the worker what to upload. */
data class SubtitleRenderCommand(
    val visible: Boolean,
    val cueId: Int,
    val needsTextureUpload: Boolean,
    val lines: List<StyledSubtitleLine>,
    val bitmaps: List<BitmapCueObject>,
    val isBitmap: Boolean,
    val videoAspectRatio: Float,
    val settings: SubtitleSettings,
    val animateDepth: Boolean,
    val stateChanged: Boolean,
    val trackActive: Boolean = false,
    val authoredTopAligned: Boolean = false,
    val actualScreenFovDeg: Float = 50.0f,
    val screenDistM: Float = 3.0f,
    val reservedSlotLines: Int = 0,
    val reserveHeightFrac: Float = 0.0f,
)

/**
 * Pure-Kotlin deterministic subtitle timeline & track state machine (100% JVM-testable).
 *
 * Guarantees:
 * - External subtitles query `SubtitleTimelineIndex` using media clock minus `settings.offsetMs`
 *   (full `-10 s .. +10 s` offset support) and interpolate cleanly between 200 ms player ticks at
 *   any playback speed while freezing immediately on pause, buffering, or stream refresh.
 * - Embedded subtitles render immediately from `onCues` (or delayed by `+offsetMs` when offset > 0).
 * - External load failures isolate strictly to that track (`EXTERNAL_FAILED`) with zero impact on
 *   video playback and support instant Retry or switching to another track.
 * - Emits `needsTextureUpload = true` ONLY when cue content or visual style changes (never per-frame).
 */
class SubtitleTimelineController(
    private val wallClockMs: () -> Long,
) {
    private data class DelayedEmbeddedCue(
        val deliverAtMediaMs: Long,
        val snapshot: EmbeddedCueSnapshot,
    )

    var settings: SubtitleSettings = SubtitleSettings()
        private set
    var screenFovDeg: Float = 50.0f
        private set
    var actualScreenFovDeg: Float = 50.0f
        private set
    var screenDistM: Float = 3.0f
        private set
    var videoAspectRatio: Float = 16.0f / 9.0f
        private set

    var mode: SubtitleActiveMode = SubtitleActiveMode.OFF
        private set
    var activeTrackId: String? = null
        private set
    var loadGeneration: Long = 0L
        private set
    /** Active Bluetooth A2DP / LE Audio latency compensation in ms (`[-500, +500]`). */
    var btAudioLagMs: Long = 0L
        private set

    private var externalIndex: SubtitleTimelineIndex? = null
    private var embeddedActive: EmbeddedCueSnapshot = EmbeddedCueSnapshot()
    private val delayedEmbedded = ArrayDeque<DelayedEmbeddedCue>()

    // Media clock anchor (freezes on pause / buffering / refresh / !ready / scrubbing)
    private var anchorMediaMs: Long = 0L
    private var anchorWallMs: Long = wallClockMs()
    private var playbackSpeed: Float = 1.0f
    private var clockRunning: Boolean = false
    private var ready: Boolean = false
    private var scrubbing: Boolean = false

    // Render deduplication state
    private var currentCueId: Int = 0
    private var lastContentKey: Long = 0L
    private var lastVisualStyleKey: Long = 0L
    private var lastVisible: Boolean = false
    private var stickySlotLines: Int = 2
    private var stickyMinReserveFrac: Float = 0.0f
    private var lastReserveHeightFrac: Float = 0.0f
    private var pendingDepthAnim: Boolean = false
    private var stateDirty: Boolean = true
    private var forceRedraw: Boolean = false

    private fun resetStickyReserve() {
        stickySlotLines = 2
        stickyMinReserveFrac = 0.0f
    }

    private fun computeEffectiveReserveHeightFrac(trackActive: Boolean): Float {
        if (!trackActive) return 0.0f
        val baseSlot = SubtitleTextPanelLayout.computeStableReserveHeightFrac(
            slotLines = stickySlotLines,
            settings = settings,
            refScreenFovDeg = screenFovDeg,
            actualScreenFovDeg = actualScreenFovDeg,
        )
        return max(baseSlot, stickyMinReserveFrac)
    }

    val isExternalTrackFailed: Boolean
        get() = mode == SubtitleActiveMode.EXTERNAL_FAILED

    val needsPeriodicTick: Boolean
        get() = ready && !scrubbing && clockRunning && (
            mode == SubtitleActiveMode.EXTERNAL_READY || delayedEmbedded.isNotEmpty()
        )

    fun currentMediaTimeMs(): Long {
        if (!clockRunning || !ready || scrubbing) {
            return anchorMediaMs
        }
        val elapsedWall = (wallClockMs() - anchorWallMs).coerceIn(0L, MAX_EXTRAPOLATE_MS)
        return anchorMediaMs + (elapsedWall * playbackSpeed).toLong()
    }

    fun updateSettings(next: SubtitleSettings) {
        val prev = this.settings
        if (next == prev) return
        this.settings = next
        stateDirty = true

        val visualChanged = next.sizeTier != prev.sizeTier
            || next.bitmapScalePct != prev.bitmapScalePct
            || next.background != prev.background
            || next.position != prev.position
        if (visualChanged) {
            forceRedraw = true
        }
        if (next.sizeTier != prev.sizeTier
            || next.bitmapScalePct != prev.bitmapScalePct
            || next.position != prev.position
        ) {
            // T1/U4: Reset sticky slot & tall-cue reserve back to 2 lines when font size / scale / position changes.
            resetStickyReserve()
        }
        val depthChanged = next.floatAuto != prev.floatAuto
            || next.floatAutoOffsetSteps != prev.floatAutoOffsetSteps
            || next.floatFixedSteps != prev.floatFixedSteps
        if (depthChanged) {
            pendingDepthAnim = true
        }
        if (next.offsetMs != prev.offsetMs && mode == SubtitleActiveMode.EMBEDDED) {
            // If effective delay dropped back to <= 0, flush delayed queue immediately
            if (next.offsetMs + effectiveBtLagMediaMs() <= 0L && delayedEmbedded.isNotEmpty()) {
                embeddedActive = delayedEmbedded.last().snapshot
                delayedEmbedded.clear()
            }
        }
    }

    /**
     * Applies Bluetooth audio output lag compensation (`[-500, +500] ms`, wall-clock) so
     * subtitles align tightly with delayed Bluetooth audio and video release without polluting
     * the user's manual [SubtitleSettings.offsetMs] preference.
     */
    fun setBluetoothAudioLagMs(lagMs: Long) {
        val clamped = lagMs.coerceIn(-MAX_BT_AUDIO_LAG_MS, MAX_BT_AUDIO_LAG_MS)
        if (clamped == btAudioLagMs) return
        btAudioLagMs = clamped
        stateDirty = true
        if (mode == SubtitleActiveMode.EMBEDDED
            && settings.offsetMs + effectiveBtLagMediaMs() <= 0L
            && delayedEmbedded.isNotEmpty()
        ) {
            embeddedActive = delayedEmbedded.last().snapshot
            delayedEmbedded.clear()
        }
    }

    private fun effectiveBtLagMediaMs(): Long {
        val lag = btAudioLagMs
        if (lag == 0L) return 0L
        val spd = if (playbackSpeed.isFinite()) playbackSpeed.coerceIn(0.25f, 4.0f) else 1.0f
        return (lag * spd).roundToLong()
    }

    fun updateScreenFovDeg(fovDeg: Float) {
        updateScreenContext(fovDeg, videoAspectRatio, fovDeg, screenDistM)
    }

    @JvmOverloads
    fun updateScreenContext(
        fovDeg: Float,
        aspectRatio: Float,
        actualFovDeg: Float = fovDeg,
        distM: Float = this.screenDistM,
    ) {
        val clampedFov = fovDeg.coerceIn(12.0f, 110.0f)
        if (kotlin.math.abs(clampedFov - screenFovDeg) >= 0.5f) {
            screenFovDeg = clampedFov
            forceRedraw = true
        }
        val clampedActual = actualFovDeg.coerceIn(12.0f, 110.0f)
        if (kotlin.math.abs(clampedActual - actualScreenFovDeg) >= 0.5f) {
            actualScreenFovDeg = clampedActual
            forceRedraw = true
        }
        val clampedDist = distM.coerceIn(ScreenReadout.DIST_MIN_M, ScreenReadout.DIST_MAX_M)
        if (kotlin.math.abs(clampedDist - screenDistM) >= 0.05f) {
            screenDistM = clampedDist
            forceRedraw = true
        }
        val clampedAspect = if (aspectRatio.isFinite() && aspectRatio > 0.1f) {
            aspectRatio.coerceIn(0.5f, 3.5f)
        } else {
            16.0f / 9.0f
        }
        if (kotlin.math.abs(clampedAspect - videoAspectRatio) >= 0.02f) {
            videoAspectRatio = clampedAspect
            forceRedraw = true
        }
    }

    fun selectOff() {
        loadGeneration++
        mode = SubtitleActiveMode.OFF
        activeTrackId = null
        externalIndex = null
        embeddedActive = EmbeddedCueSnapshot()
        delayedEmbedded.clear()
        resetStickyReserve()
        stateDirty = true
    }

    fun selectUnsupported(trackId: String) {
        loadGeneration++
        mode = SubtitleActiveMode.UNSUPPORTED
        activeTrackId = trackId
        externalIndex = null
        embeddedActive = EmbeddedCueSnapshot()
        delayedEmbedded.clear()
        resetStickyReserve()
        stateDirty = true
    }

    fun selectEmbedded(trackId: String) {
        loadGeneration++
        val trackChanged = activeTrackId != trackId || mode != SubtitleActiveMode.EMBEDDED
        mode = SubtitleActiveMode.EMBEDDED
        activeTrackId = trackId
        externalIndex = null
        if (trackChanged) {
            embeddedActive = EmbeddedCueSnapshot()
            delayedEmbedded.clear()
            resetStickyReserve()
            forceRedraw = true
        }
        stateDirty = true
    }

    /** Begins loading an external track; returns the generation token to guard async callbacks. */
    fun beginExternalLoad(trackId: String): Long {
        val gen = ++loadGeneration
        mode = SubtitleActiveMode.EXTERNAL_LOADING
        activeTrackId = trackId
        externalIndex = null
        embeddedActive = EmbeddedCueSnapshot()
        delayedEmbedded.clear()
        resetStickyReserve()
        stateDirty = true
        return gen
    }

    /** Completes an external track load if [gen] matches the current generation; discards stale results. */
    fun onExternalLoadSucceeded(gen: Long, trackId: String, cues: List<SubtitleCue>): Boolean {
        if (gen != loadGeneration || activeTrackId != trackId) return false
        externalIndex = SubtitleTimelineIndex(cues)
        mode = SubtitleActiveMode.EXTERNAL_READY
        resetStickyReserve()
        forceRedraw = true
        stateDirty = true
        return true
    }

    /** T1: Promotes the active track's reserved below-screen slot from 2 lines to 3 lines (sticky until reset). */
    fun promoteSlotToThreeLines() {
        if (stickySlotLines < 3) {
            stickySlotLines = 3
            stateDirty = true
        }
    }

    /**
     * T1/U4: Records an actual rasterized cue height fraction (bitmap or 4+ line text cue).
     * - Exceeding the 2-line slot promotes sticky slot to 3 lines.
     * - Exceeding the 3-line slot grows the sticky track reserve to `max(3-line slot, cue height)`
     *   for the rest of the track so the transport bar and BELOW danmaku strip never overlap it.
     */
    fun recordMeasuredCueHeight(measuredHeightFrac: Float): Float {
        val trackActive = mode == SubtitleActiveMode.EMBEDDED || mode == SubtitleActiveMode.EXTERNAL_READY
        if (!trackActive) return 0.0f
        val cueFrac = measuredHeightFrac.coerceIn(0.16f, 1.0f)
        val twoLineFrac = SubtitleTextPanelLayout.computeStableReserveHeightFrac(
            slotLines = 2,
            settings = settings,
            refScreenFovDeg = screenFovDeg,
            actualScreenFovDeg = actualScreenFovDeg,
        )
        val threeLineFrac = SubtitleTextPanelLayout.computeStableReserveHeightFrac(
            slotLines = 3,
            settings = settings,
            refScreenFovDeg = screenFovDeg,
            actualScreenFovDeg = actualScreenFovDeg,
        )
        if (cueFrac > twoLineFrac + 0.01f && stickySlotLines < 3) {
            stickySlotLines = 3
            stateDirty = true
        }
        if (cueFrac > threeLineFrac + 1e-3f) {
            if (stickySlotLines < 3) {
                stickySlotLines = 3
            }
            if (cueFrac > stickyMinReserveFrac + 1e-4f) {
                stickyMinReserveFrac = cueFrac
                stateDirty = true
            }
        }
        val effective = computeEffectiveReserveHeightFrac(trackActive)
        lastReserveHeightFrac = effective
        return effective
    }

    /** Marks the active external track failed without affecting video playback or other tracks. */
    fun onExternalLoadFailed(gen: Long, trackId: String): Boolean {
        if (gen != loadGeneration || activeTrackId != trackId) return false
        externalIndex = null
        mode = SubtitleActiveMode.EXTERNAL_FAILED
        stateDirty = true
        return true
    }

    fun onEmbeddedCues(snapshot: EmbeddedCueSnapshot) {
        if (mode != SubtitleActiveMode.EMBEDDED) return
        val delayMs = settings.offsetMs + effectiveBtLagMediaMs()
        if (delayMs > 0L && ready) {
            val deliverAt = currentMediaTimeMs() + delayMs
            delayedEmbedded.addLast(DelayedEmbeddedCue(deliverAt, snapshot))
            while (delayedEmbedded.size > MAX_DELAYED_EMBEDDED) {
                delayedEmbedded.removeFirst()
            }
        } else {
            delayedEmbedded.clear()
            embeddedActive = snapshot
        }
        stateDirty = true
    }

    fun onNewItemLoading() {
        loadGeneration++
        ready = false
        clockRunning = false
        scrubbing = false
        anchorMediaMs = 0L
        anchorWallMs = wallClockMs()
        mode = SubtitleActiveMode.OFF
        activeTrackId = null
        externalIndex = null
        embeddedActive = EmbeddedCueSnapshot()
        delayedEmbedded.clear()
        lastVisible = false
        lastContentKey = 0L
        resetStickyReserve()
        stateDirty = true
    }

    /** Preserves active external track & parsed cues across stream URL refresh while pausing output. */
    fun onPluginRefreshStarted() {
        ready = false
        clockRunning = false
        embeddedActive = EmbeddedCueSnapshot()
        delayedEmbedded.clear()
        stateDirty = true
    }

    fun onPlayerReady(resolvedStartMs: Long, actuallyPlaying: Boolean, speed: Float) {
        ready = true
        anchorMediaMs = resolvedStartMs.coerceAtLeast(0L)
        anchorWallMs = wallClockMs()
        playbackSpeed = if (speed.isFinite()) speed.coerceIn(0.25f, 4.0f) else 1.0f
        clockRunning = actuallyPlaying && !scrubbing
        delayedEmbedded.clear()
        stateDirty = true
    }

    fun onPlaybackUpdate(mediaTimeMs: Long, actuallyPlaying: Boolean, buffering: Boolean, speed: Float) {
        if (!ready) return
        anchorMediaMs = mediaTimeMs.coerceAtLeast(0L)
        anchorWallMs = wallClockMs()
        playbackSpeed = if (speed.isFinite()) speed.coerceIn(0.25f, 4.0f) else 1.0f
        clockRunning = actuallyPlaying && !buffering && !scrubbing
    }

    fun onUserSeek(targetMs: Long) {
        anchorMediaMs = targetMs.coerceAtLeast(0L)
        anchorWallMs = wallClockMs()
        delayedEmbedded.clear()
        if (mode == SubtitleActiveMode.EMBEDDED) {
            embeddedActive = EmbeddedCueSnapshot()
        }
        stateDirty = true
    }

    fun onScrubbing(isScrubbing: Boolean) {
        if (scrubbing == isScrubbing) return
        scrubbing = isScrubbing
        if (isScrubbing) {
            clockRunning = false
            delayedEmbedded.clear()
        }
        stateDirty = true
    }

    /** Evaluates current subtitle state and returns a render command (zero-upload if unchanged). */
    fun evaluate(forceUpload: Boolean = false): SubtitleRenderCommand {
        val nowMedia = currentMediaTimeMs()

        // Drain any due delayed embedded cues
        if (mode == SubtitleActiveMode.EMBEDDED && delayedEmbedded.isNotEmpty()) {
            while (delayedEmbedded.isNotEmpty() && delayedEmbedded.first().deliverAtMediaMs <= nowMedia) {
                embeddedActive = delayedEmbedded.removeFirst().snapshot
            }
        }

        val lines: List<StyledSubtitleLine>
        val bitmaps: List<BitmapCueObject>
        // T4: INSIDE mode matches main (all cues including ASS top-aligned dialogue render in the
        // bottom subtitle band with pinned-palette avoidance and R9 size floor); BELOW normalizes
        // dialogue + top notes/signs into the below-screen panel.
        val authoredTop = false
        val normalizeBelow = settings.position == SubtitlePosition.BELOW
        if (!ready || scrubbing) {
            lines = emptyList()
            bitmaps = emptyList()
        } else {
            when (mode) {
                SubtitleActiveMode.EXTERNAL_READY -> {
                    val idx = externalIndex
                    val queryMs = nowMedia - settings.offsetMs - effectiveBtLagMediaMs()
                    if (idx != null && queryMs >= 0L) {
                        val (combined, _) = idx.combinedCueBlockAt(queryMs, includeTopNotes = normalizeBelow)
                        lines = combined
                    } else {
                        lines = emptyList()
                    }
                    bitmaps = emptyList()
                }
                SubtitleActiveMode.EMBEDDED -> {
                    lines = embeddedActive.lines
                    bitmaps = embeddedActive.bitmaps
                }
                else -> {
                    lines = emptyList()
                    bitmaps = emptyList()
                }
            }
        }
        val trackActive = mode == SubtitleActiveMode.EMBEDDED || mode == SubtitleActiveMode.EXTERNAL_READY

        val visible = lines.isNotEmpty() || bitmaps.isNotEmpty()
        // T1/U4: Stable below-screen slot reservation: 2 lines while track is active, promoted to
        // 3 lines when a 3-line cue is shown, and expanded to max(3-line slot, cue height) sticky
        // for the track when a 4+ line text cue (or tall bitmap cue via recordMeasuredCueHeight)
        // exceeds the 3-line slot; reset on track/size/scale/position/new-video; 0 when off.
        if (trackActive && visible && bitmaps.isEmpty()) {
            if (lines.size >= 3 && stickySlotLines < 3) {
                stickySlotLines = 3
            }
            if (lines.size >= 4) {
                val belowSettings = if (settings.position == SubtitlePosition.BELOW) {
                    settings
                } else {
                    settings.copy(position = SubtitlePosition.BELOW)
                }
                val tallFrac = SubtitleTextPanelLayout.computeMetrics(
                    lineCount = lines.size,
                    settings = belowSettings,
                    refScreenFovDeg = screenFovDeg,
                    actualScreenFovDeg = actualScreenFovDeg,
                ).contentHeightFrac
                val threeLineFrac = SubtitleTextPanelLayout.computeStableReserveHeightFrac(
                    slotLines = 3,
                    settings = settings,
                    refScreenFovDeg = screenFovDeg,
                    actualScreenFovDeg = actualScreenFovDeg,
                )
                if (tallFrac > threeLineFrac + 1e-3f && tallFrac > stickyMinReserveFrac + 1e-4f) {
                    stickyMinReserveFrac = tallFrac
                }
            }
        }
        val reservedSlotLines = if (trackActive) stickySlotLines else 0
        val reserveHeightFrac = computeEffectiveReserveHeightFrac(trackActive)
        val reserveChanged = kotlin.math.abs(reserveHeightFrac - lastReserveHeightFrac) > 1e-4f
        lastReserveHeightFrac = reserveHeightFrac

        val contentKey = if (visible) computeContentKey(lines, bitmaps, authoredTop) else 0L
        val styleKey = computeVisualStyleKey()

        var needsUpload = false
        if (visible) {
            if (contentKey != lastContentKey) {
                currentCueId = max(1, currentCueId + 1)
                lastContentKey = contentKey
                lastVisualStyleKey = styleKey
                needsUpload = true
            } else if (styleKey != lastVisualStyleKey || forceRedraw || forceUpload || !lastVisible) {
                lastVisualStyleKey = styleKey
                needsUpload = true
            }
        } else if (lastVisible) {
            lastContentKey = 0L
        }

        val visChanged = visible != lastVisible
        lastVisible = visible
        val anim = pendingDepthAnim
        val changed = stateDirty || visChanged || needsUpload || anim || forceUpload || reserveChanged
        stateDirty = false
        pendingDepthAnim = false
        forceRedraw = false

        return SubtitleRenderCommand(
            visible = visible,
            cueId = if (visible) currentCueId else 0,
            needsTextureUpload = needsUpload,
            lines = lines,
            bitmaps = bitmaps,
            isBitmap = bitmaps.isNotEmpty(),
            videoAspectRatio = videoAspectRatio,
            settings = settings,
            animateDepth = anim,
            stateChanged = changed,
            trackActive = trackActive,
            authoredTopAligned = authoredTop,
            actualScreenFovDeg = actualScreenFovDeg,
            screenDistM = screenDistM,
            reservedSlotLines = reservedSlotLines,
            reserveHeightFrac = reserveHeightFrac,
        )
    }

    private fun computeContentKey(
        lines: List<StyledSubtitleLine>,
        bitmaps: List<BitmapCueObject>,
        authoredTop: Boolean,
    ): Long {
        var h = -3750763034362895579L
        fun mix(v: Long) {
            h = (h xor v) * 1099511628211L
        }
        mix(if (authoredTop) 1L else 0L)
        if (bitmaps.isNotEmpty()) {
            mix(0xB17A4FL)
            mix(bitmaps.size.toLong())
            for (obj in bitmaps) {
                mix(System.identityHashCode(obj.bitmap).toLong())
                mix(obj.bitmap.width.toLong())
                mix(obj.bitmap.height.toLong())
                mix(java.lang.Float.floatToRawIntBits(obj.widthFraction).toLong())
                mix(java.lang.Float.floatToRawIntBits(obj.heightFraction).toLong())
                mix(java.lang.Float.floatToRawIntBits(obj.positionFraction).toLong())
                mix(java.lang.Float.floatToRawIntBits(obj.lineFraction).toLong())
            }
        }
        mix(lines.size.toLong())
        for (line in lines) {
            mix(line.spans.size.toLong())
            for (sp in line.spans) {
                mix(sp.text.hashCode().toLong())
                mix(if (sp.bold) 1L else 0L)
                mix(if (sp.italic) 2L else 0L)
                mix((sp.colorRgb ?: -1).toLong())
            }
        }
        return if (h == 0L) 1L else h
    }

    private fun computeVisualStyleKey(): Long {
        var h = 1469598103934665603L
        fun mix(v: Long) {
            h = (h xor v) * 1099511628211L
        }
        mix(settings.sizeTier.ordinal.toLong())
        mix(settings.bitmapScalePct.toLong())
        mix(settings.background.ordinal.toLong())
        mix(settings.position.ordinal.toLong())
        mix((screenFovDeg * 10f).toLong())
        val refFov = screenFovDeg.coerceIn(12.0f, 110.0f)
        val actFov = actualScreenFovDeg.coerceIn(12.0f, 110.0f)
        // R9 legibility scale stays 1.00 across normal distances (~1.2..5 m) so no wasted redraws,
        // and triggers re-rasterization beyond ~5..6 m where subtitle text grows physically.
        val r9Scale = if (settings.position == SubtitlePosition.BELOW) {
            max(1.0f, 0.6f * refFov / actFov)
        } else {
            1.0f
        }
        mix((r9Scale * 100f).toLong())
        mix((videoAspectRatio * 100f).toLong())
        return h
    }

    companion object {
        private const val MAX_EXTRAPOLATE_MS = 1_500L
        private const val MAX_DELAYED_EMBEDDED = 32
        const val MAX_BT_AUDIO_LAG_MS = 500L
    }
}
