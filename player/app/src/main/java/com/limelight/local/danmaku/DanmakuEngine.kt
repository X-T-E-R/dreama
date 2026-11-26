package com.limelight.local.danmaku

import com.limelight.binding.video.XrShared
import com.limelight.local.StereoSourceFormat
import com.limelight.local.plugin.DanmakuMode
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Localized moving preview text shown on Danmaku / 3D tabs (§6.13). */
data class DanmakuPreviewStrings(
    val farLabel: String = "弹幕预览",
    val midLabel: String = "从右边飞进来",
    val nearLabel: String = "这一行离你最近",
    val line4Label: String = "第 4 行",
    val line5Label: String = "第 5 行",
    val topLabel: String = "顶部弹幕停在这里",
)

/** Summary returned by each [DanmakuEngine.step] call telling the worker what needs rasterization/upload. */
data class DanmakuStepResult(
    val snapshotChanged: Boolean,
    val newlySpawned: List<ActiveDanmakuItem>,
    val animateDepthTransition: Boolean,
    val clockReset: Boolean,
    val activeCount: Int,
    val areaBotFrac: Float,
    val anchorMonoNs: Long = 0L,
    val zoneLayout: DanmakuZoneLayout? = null,
)

/**
 * Pure-Kotlin, 100% deterministic danmaku track allocator, collision avoider, timeline engine,
 * cross-screen zone scheduler, and stereoscopic layered-float controller (ux-spec.md §6.10, §6.13).
 *
 * Hard invariants:
 * - Forward media jumps exceeding `expectedAdvance + 1.5 s` AND backward jumps exceeding `1.5 s`
 *   are treated as clean seeks with ZERO backfill.
 * - Cross-screen scrolling items depart the right overhang early (`t_depart = t - e / v`) so they
 *   cross the right edge of the video picture at their exact timestamp `t`. After a seek to `t`,
 *   scroll items in `[t, t + e / v]` enter from the right edge of the zone rather than popping mid-screen.
 * - Scheduled items are bounded to `[currentWindow - 1, currentWindow + 1]` and capped at
 *   [MAX_ITEMS_PER_WINDOW] per window, merged in O(N + M) without full re-sorting.
 * - Moving preview items drift continuously on wall-clock time even while video playback is paused
 *   or when the current video has no danmaku source.
 * - [packInstances] emits ONLY items whose atlas patch has already been rasterized & accepted,
 *   tagging each instance with `(slotIndex, generation)` for GPU-side landing verification.
 */
class DanmakuEngine(
    private val clock: DanmakuClock,
    private val measurer: DanmakuTextMeasurer = HeuristicDanmakuMeasurer,
    val atlas: DanmakuAtlasAllocator = DanmakuAtlasAllocator(),
    private val previewStrings: DanmakuPreviewStrings = DanmakuPreviewStrings(),
    private val windowMs: Long = DanmakuWindowFetcher.WINDOW_MS,
    private val monoClockNs: () -> Long = System::nanoTime,
    private val deferSlotRelease: Boolean = false,
) {
    private data class WaitingItem(
        val raw: DanmakuRawItem,
        val enqueuedRealMs: Long,
    )

    private var settings: DanmakuSettings = DanmakuSettings()
    private var screenFovDeg: Float = 50.0f
    private var screenAspect: Float = 16.0f / 9.0f
    private var screenDistM: Float = 3.0f
    private var screenCenterElevDeg: Float = 0.0f
    private var cylinderSupported: Boolean = true
    private var roomOn: Boolean = false
    private var roomMaxWidthDeg: Float = 60.0f
    private var stereoActive: Boolean = false
    private var sourceFormat: StereoSourceFormat = StereoSourceFormat.AUTO
    private var contentPhiDeg: Float = 0.0f

    private var paused: Boolean = false
    private var scrubbing: Boolean = false
    private var previewRequested: Boolean = false
    private var previewAllowsWhenOff: Boolean = false
    private var previewActive: Boolean = false
    private var playbackSpeed: Float = 1.0f

    // Real-time timeline that freezes while paused/buffering so real items stay frozen at exact X
    private var lastWallRealMs: Long = clock.nowRealMs()
    private var timelineRealMs: Long = 0L
    // Dedicated wall-clock timeline for moving previews (keeps drifting even while video is paused!)
    private var previewTimelineMs: Long = 0L

    // Last processed video media timestamp (ms) and bounded window anchor
    private var lastMediaMs: Long = 0L
    private var mediaCursorReady: Boolean = false
    private var lastPrunedWindow: Int = Int.MIN_VALUE

    // Pending timeline items from active windows [cur-1 .. cur+1], strictly sorted by (timeMs, id)
    private var scheduled = ArrayList<DanmakuRawItem>()
    private val scheduledIds = HashSet<Long>()
    private val emittedItemIds = HashSet<Long>()
    private val loadedWindowIndices = HashSet<Int>()
    private var scheduledCursor: Int = 0 // SCROLL cursor (scans up to mediaPos + scrollLeadMs)
    private var fixedCursor: Int = 0     // TOP / BOTTOM cursor (scans up to mediaPos)
    private var consumedThroughMediaMs: Long = Long.MIN_VALUE

    // Bounded 1 s wait queue when tracks, density cap, atlas, or upload queue are temporarily full
    private val waitQueue = ArrayDeque<WaitingItem>()

    // Currently live items on screen (or moving preview items)
    private val active = ArrayList<ActiveDanmakuItem>()
    private val deferredSlotReleases = ArrayList<DanmakuAtlasSlot>()
    private var nextRuntimeId: Long = 1L

    private var pendingDepthAnim: Boolean = false
    private var pendingClockReset: Boolean = true
    private var dirtySnapshot: Boolean = true
    private var droppedCount: Int = 0

    val activeItems: List<ActiveDanmakuItem>
        get() = active

    val scheduledItemCount: Int
        get() = scheduled.size

    val currentTimelineRealMs: Long
        get() = timelineRealMs

    /** Active anchor clock handed to native GL (moving preview clock when previewing, else playback clock). */
    val activeAnchorTimelineMs: Long
        get() = if (previewActive) previewTimelineMs else timelineRealMs

    val isPreviewActive: Boolean
        get() = previewActive

    val isPaused: Boolean
        get() = paused

    /** Native GL pause flag: stays false while moving preview runs so preview glides smoothly when paused. */
    val effectivePausedForRender: Boolean
        get() = paused && !previewActive

    val totalDroppedCount: Int
        get() = droppedCount

    val currentSettings: DanmakuSettings
        get() = settings

    fun hasWindowLoaded(windowIndex: Int): Boolean = loadedWindowIndices.contains(windowIndex)

    fun commitPublishedSnapshot() {
        if (deferredSlotReleases.isEmpty()) return
        for (slot in deferredSlotReleases) {
            atlas.release(slot)
        }
        deferredSlotReleases.clear()
    }

    /** Resolves current cross-screen / above / below / inside zone geometry matching `xr_overlay.c`. */
    fun computeZoneLayout(): DanmakuZoneLayout {
        val fovW = screenFovDeg.coerceIn(30.0f, 90.0f)
        val aspect = screenAspect.coerceIn(0.5f, 4.0f)
        val vFov = fovW / aspect
        return DanmakuDepthMath.resolveZoneLayout(
            requestedPos = settings.position,
            screenFovDeg = fovW,
            screenVFovDeg = vFov,
            screenCenterElevDeg = screenCenterElevDeg,
            cylinderSupported = cylinderSupported,
            roomOn = roomOn,
            roomMaxWidthDeg = roomMaxWidthDeg,
            area = settings.area,
            fontDeg = settings.fontAngularDeg(),
            requestedOverhangDeg = settings.overhangDeg,
            requestedGapDeg = settings.gapDeg,
            requestedRows = settings.rows,
        )
    }

    /** Computes current usable zone & track geometry matching §6.10 & §6.13 exactly. */
    fun computeLayoutMetrics(): TrackLayoutMetrics {
        val fovW = screenFovDeg.coerceIn(30.0f, 90.0f)
        val aspect = screenAspect.coerceIn(0.5f, 4.0f)
        val vFov = fovW / aspect
        val fontDeg = settings.fontAngularDeg()
        val pitchDeg = fontDeg * TRACK_PITCH_RATIO
        val zone = computeZoneLayout()

        val topSkipDeg = max(0.0f, vFov * 0.5f - MAX_ELEVATION_DEG)
        val areaBotFrac = if (zone.effectivePos == DanmakuPosition.CROSS || zone.effectivePos == DanmakuPosition.INSIDE) {
            zone.picOverlapBotFrac.coerceIn(0.15f, 1.0f)
        } else {
            0.5f
        }

        // Preserve 0.9 : 1.0 : 1.1 ratio across depth bands while guaranteeing v_near <= 12 deg/s (§6.13)
        val rawMidSpeed = fovW / settings.transitDurationSec()
        val scaleCap = min(1.0f, MAX_SCROLL_DEG_PER_SEC / max(0.01f, rawMidSpeed * 1.1f))
        val speedDegPerSec = rawMidSpeed * scaleCap

        // §6.13 density scaling: cap grows proportionally to W/S up to 2.0x (never exceeds DANMAKU_MAX_ITEMS)
        val widthRatio = (zone.widthDeg / fovW).coerceIn(1.0f, 2.0f)
        val maxOnScreen = min(
            XrShared.DANMAKU_MAX_ITEMS,
            (settings.density.maxOnScreen * widthRatio).roundToInt(),
        )

        val scrollTracks = zone.trackCount
        val bottomTracks = when (zone.effectivePos) {
            DanmakuPosition.ABOVE, DanmakuPosition.BELOW -> {
                val topFixedRows = ceil(zone.rows / 2.0).toInt().coerceAtLeast(1)
                max(1, zone.rows - topFixedRows)
            }
            else -> min(MAX_BOTTOM_ROWS, scrollTracks)
        }

        return TrackLayoutMetrics(
            screenFovDeg = fovW,
            screenVFovDeg = vFov,
            fontDeg = fontDeg,
            pitchDeg = pitchDeg,
            topSkipDeg = topSkipDeg,
            areaBottomDeg = zone.heightDeg,
            areaBotFrac = areaBotFrac,
            scrollTrackCount = scrollTracks,
            bottomTrackCount = bottomTracks,
            speedDegPerSec = speedDegPerSec,
            gapDeg = settings.density.tailGapChars * fontDeg,
            maxOnScreen = maxOnScreen,
            zoneWidthDeg = zone.widthDeg,
            overhangDeg = zone.overhangDeg,
            zoneHeightDeg = zone.heightDeg,
            effectivePos = zone.effectivePos,
            texW = zone.texW,
            texH = zone.texH,
            zoneLayout = zone,
        )
    }

    /** Computes angular speed for a given depth band (`0.9 : 1.0 : 1.1` when layered, capped at 12°/s). */
    fun bandSpeedDegPerSec(m: TrackLayoutMetrics, band: DanmakuLayerBand, layered: Boolean): Float {
        val mul = if (layered) band.speedScale() else 1.0f
        return min(MAX_SCROLL_DEG_PER_SEC, m.speedDegPerSec * mul)
    }

    /** Computes early-departure lead time in ms (`e / v`) so scroll items hit the picture edge at `timeMs`. */
    fun scrollLeadMs(m: TrackLayoutMetrics): Long {
        if (m.overhangDeg <= 0.1f || m.speedDegPerSec <= 0.1f) return 0L
        return ((m.overhangDeg / m.speedDegPerSec) * 1000.0f).roundToLong().coerceAtLeast(0L)
    }

    fun ingestWindowItems(items: List<DanmakuRawItem>, windowIndex: Int = -1) {
        if (windowIndex >= 0 && mediaCursorReady) {
            val curWin = windowIndexFor(lastMediaMs)
            if (abs(windowIndex - curWin) > 1) {
                return
            }
        }
        val replacingLoadedWindow = windowIndex >= 0 && loadedWindowIndices.contains(windowIndex)
        if (windowIndex >= 0) {
            removeWindowFromScheduled(windowIndex)
            loadedWindowIndices.add(windowIndex)
        }
        if (items.isEmpty()) {
            if (mediaCursorReady) {
                recomputeCursors(lastMediaMs, exclusiveIfConsumed = replacingLoadedWindow)
            }
            return
        }

        val cappedCount = min(items.size, MAX_ITEMS_PER_WINDOW)
        val incoming = ArrayList<DanmakuRawItem>(cappedCount)
        var alreadySorted = true
        var prevTime = Long.MIN_VALUE
        var prevId = Long.MIN_VALUE
        for (i in 0 until cappedCount) {
            val raw = items[i]
            val tagged = if (windowIndex >= 0 && raw.windowIndex != windowIndex) {
                raw.copy(windowIndex = windowIndex)
            } else {
                raw
            }
            if (scheduledIds.add(tagged.id)) {
                if (tagged.timeMs < prevTime || (tagged.timeMs == prevTime && tagged.id < prevId)) {
                    alreadySorted = false
                }
                prevTime = tagged.timeMs
                prevId = tagged.id
                incoming.add(tagged)
            }
        }
        if (incoming.isEmpty()) return
        if (!alreadySorted) {
            incoming.sortWith(ITEM_COMPARATOR)
        }
        mergeSortedIntoScheduled(incoming)
        if (mediaCursorReady) {
            pruneScheduledAround(lastMediaMs, lastMediaMs)
            recomputeCursors(lastMediaMs, exclusiveIfConsumed = replacingLoadedWindow)
        }
    }

    /** Updates screen, room, cylinder, and stereo geometry from renderer/palette. */
    @JvmOverloads
    fun updateScreenContext(
        fovDeg: Float,
        aspect: Float,
        distM: Float,
        stereoActive: Boolean,
        sourceFormat: StereoSourceFormat,
        contentPhiDeg: Float,
        cylinderSupported: Boolean = this.cylinderSupported,
        roomOn: Boolean = this.roomOn,
        roomMaxWidthDeg: Float = this.roomMaxWidthDeg,
        screenCenterElevDeg: Float = this.screenCenterElevDeg,
    ) {
        val f = fovDeg.coerceIn(30.0f, 90.0f)
        val a = aspect.coerceIn(0.5f, 4.0f)
        val d = distM.coerceIn(1.5f, 8.0f)
        val geomChanged = f != this.screenFovDeg || a != this.screenAspect || d != this.screenDistM
            || cylinderSupported != this.cylinderSupported || roomOn != this.roomOn
            || abs(roomMaxWidthDeg - this.roomMaxWidthDeg) > 0.25f
        if (geomChanged || stereoActive != this.stereoActive || sourceFormat != this.sourceFormat) {
            dirtySnapshot = true
        }
        this.screenFovDeg = f
        this.screenAspect = a
        this.screenDistM = d
        this.cylinderSupported = cylinderSupported
        this.roomOn = roomOn
        this.roomMaxWidthDeg = roomMaxWidthDeg
        this.screenCenterElevDeg = screenCenterElevDeg
        this.stereoActive = stereoActive
        this.sourceFormat = sourceFormat
        this.contentPhiDeg = contentPhiDeg.coerceIn(0.0f, DanmakuDepthMath.MAX_NEAR_PHI_DEG)
        if (geomChanged && previewActive) {
            clearActiveItems()
            previewActive = false
        }
    }

    fun updateContentPhi(contentPhiDeg: Float) {
        this.contentPhiDeg = contentPhiDeg.coerceIn(0.0f, DanmakuDepthMath.MAX_NEAR_PHI_DEG)
    }

    fun setPlaybackSpeed(speed: Float) {
        playbackSpeed = if (speed.isFinite()) speed.coerceIn(0.25f, 4.0f) else 1.0f
    }

    /** Updates settings live per §6.10 & §6.13 rules (block immediately removes, float/layer animates 200 ms). */
    fun updateSettings(next: DanmakuSettings) {
        val prev = this.settings
        if (next == prev) return
        this.settings = next
        dirtySnapshot = true

        if (!next.on && !previewAllowsWhenOff) {
            clearActiveItems()
            waitQueue.clear()
            previewActive = false
            return
        }

        if (next.blockMask != prev.blockMask) {
            removeActiveMatching { !it.isPreview && next.isBlocked(it.mode, it.colorRgb) }
        }

        val zoneChanged = next.position != prev.position
            || abs(next.overhangDeg - prev.overhangDeg) > 0.05f
            || abs(next.gapDeg - prev.gapDeg) > 0.05f
            || next.rows != prev.rows
            || next.area != prev.area
            || next.sizeTier != prev.sizeTier
            || next.speed != prev.speed
        if (zoneChanged) {
            if (previewActive) {
                clearActiveItems()
                previewActive = false
            }
            if (next.position != prev.position) {
                // Switching placement re-maps Y coordinates cleanly (native also runs 200 ms fade)
                removeActiveMatching { !it.isPreview }
            } else {
                val metrics = computeLayoutMetrics()
                removeActiveMatching {
                    !it.isPreview && (
                        (it.mode != DanmakuMode.BOTTOM && it.trackIndex >= metrics.scrollTrackCount)
                            || (it.mode == DanmakuMode.BOTTOM && it.trackIndex >= metrics.bottomTrackCount)
                        )
                }
            }
        }

        val depthChanged = next.floatAuto != prev.floatAuto
            || next.floatPct != prev.floatPct
            || next.depthLayer != prev.depthLayer
            || next.position != prev.position
            || next.debugLiftInsideCap != prev.debugLiftInsideCap
        if (depthChanged && active.isNotEmpty()) {
            val bands = computeCurrentDepthBands()
            for (it in active) {
                it.fixedPhiDeg = bands.phiFor(it.layerBand)
            }
            pendingDepthAnim = true
        }
    }

    fun setPaused(isPaused: Boolean) {
        if (this.paused == isPaused) return
        advanceTimelineClock()
        this.paused = isPaused
        dirtySnapshot = true
    }

    fun setScrubbing(isScrubbing: Boolean) {
        if (this.scrubbing == isScrubbing) return
        this.scrubbing = isScrubbing
        if (isScrubbing) {
            clearActiveItems()
            waitQueue.clear()
            previewActive = false
        }
        dirtySnapshot = true
    }

    /**
     * Controls §6.13 moving preview when Danmaku tab is open (even on unsupported sources!) or when
     * adjusting Float / Layer on the 3D tab.
     */
    @JvmOverloads
    fun setPreviewRequested(requested: Boolean, allowWhenDanmakuOff: Boolean = false) {
        if (this.previewRequested == requested && this.previewAllowsWhenOff == allowWhenDanmakuOff) return
        this.previewRequested = requested
        this.previewAllowsWhenOff = allowWhenDanmakuOff
        if (!requested && previewActive) {
            clearActiveItems()
            previewActive = false
            pendingClockReset = true
            dirtySnapshot = true
        }
    }

    /** Seek handler (§6.10 & §6.13): drops active/waiting items and jumps cursors with ZERO backfill. */
    fun onSeek(newMediaMs: Long) {
        applySeekInternal(newMediaMs, advanceClock = true)
    }

    private fun applySeekInternal(newMediaMs: Long, advanceClock: Boolean) {
        val pos = newMediaMs.coerceAtLeast(0L)
        if (advanceClock) {
            advanceTimelineClock()
        }
        clearActiveItems()
        waitQueue.clear()
        emittedItemIds.clear()
        consumedThroughMediaMs = Long.MIN_VALUE
        previewActive = false
        lastMediaMs = pos
        mediaCursorReady = true
        pruneScheduledAround(pos, pos)
        val idx = lowerBoundTime(pos)
        scheduledCursor = idx
        fixedCursor = idx
        pendingClockReset = true
        dirtySnapshot = true
    }

    /** Full reset for switching video / episode (clears cache, atlas, active, wait queue, timeline). */
    fun resetForNewItem(startMediaMs: Long = 0L) {
        clearActiveItems()
        deferredSlotReleases.clear()
        waitQueue.clear()
        scheduled.clear()
        scheduledIds.clear()
        emittedItemIds.clear()
        loadedWindowIndices.clear()
        scheduledCursor = 0
        fixedCursor = 0
        consumedThroughMediaMs = Long.MIN_VALUE
        lastPrunedWindow = Int.MIN_VALUE
        atlas.clear()
        lastMediaMs = startMediaMs.coerceAtLeast(0L)
        mediaCursorReady = false
        previewActive = false
        scrubbing = false
        droppedCount = 0
        lastWallRealMs = clock.nowRealMs()
        timelineRealMs = 0L
        previewTimelineMs = 0L
        pendingClockReset = true
        dirtySnapshot = true
    }

    fun step(mediaTimeMs: Long, maxNewSpawns: Int = Int.MAX_VALUE): DanmakuStepResult {
        val newlySpawned = ArrayList<ActiveDanmakuItem>()
        val nowWall = clock.nowRealMs()
        val anchorMonoNs = monoClockNs()
        val wallDt = (nowWall - lastWallRealMs).coerceIn(0L, MAX_STEP_DT_MS)
        val dt = if (!paused) {
            wallDt.also { timelineRealMs += it }
        } else {
            0L
        }
        previewTimelineMs += wallDt
        lastWallRealMs = nowWall

        val metrics = computeLayoutMetrics()

        if ((!settings.on && !(previewRequested && previewAllowsWhenOff)) || scrubbing) {
            if (active.isNotEmpty()) {
                clearActiveItems()
                dirtySnapshot = true
            }
            previewActive = false
            val changed = dirtySnapshot
            val anim = pendingDepthAnim
            val reset = pendingClockReset
            dirtySnapshot = false
            pendingDepthAnim = false
            pendingClockReset = false
            return DanmakuStepResult(
                changed, newlySpawned, anim, reset, 0, metrics.areaBotFrac, anchorMonoNs, metrics.zoneLayout,
            )
        }

        val mediaPos = mediaTimeMs.coerceAtLeast(0L)
        if (!mediaCursorReady) {
            mediaCursorReady = true
            lastMediaMs = mediaPos
            pruneScheduledAround(mediaPos, mediaPos)
            val idx = lowerBoundTime(mediaPos)
            scheduledCursor = idx
            fixedCursor = idx
        } else if (!paused) {
            val expectedAdvanceMs = (dt * max(1.0f, playbackSpeed)).toLong()
            val jumpedBackward = mediaPos + SEEK_BACKWARD_GUARD_MS < lastMediaMs
            val jumpedForward = mediaPos > lastMediaMs + expectedAdvanceMs + SEEK_FORWARD_GUARD_MS
            if (jumpedBackward || jumpedForward) {
                applySeekInternal(mediaPos, advanceClock = false)
            }
        }

        pruneScheduledAround(mediaPos, lastMediaMs)

        // 1. Reap expired real items (or wrap moving preview items cleanly around the right edge!)
        if (!previewActive && !paused) {
            val it = active.iterator()
            while (it.hasNext()) {
                val item = it.next()
                if (item.isExpiredAt(timelineRealMs)) {
                    item.atlasSlot?.let(::releaseSlot)
                    it.remove()
                    dirtySnapshot = true
                }
            }
        } else if (previewActive) {
            for (i in active.indices) {
                val item = active[i]
                if (item.isPreview && item.mode == DanmakuMode.SCROLL && item.velNormPerSec < 0f) {
                    if (item.tailNormAt(previewTimelineMs) < -0.04f) {
                        // Reuse already-rasterized atlas slot and wrap back to right overhang seamlessly!
                        active[i] = item.copy(
                            spawnRealMs = previewTimelineMs,
                            xStartNorm = 1.02f,
                        )
                        dirtySnapshot = true
                    }
                }
            }
        }

        // 2. If playing with danmaku ON and real danmaku exist, exit preview mode cleanly
        if (!paused && settings.on && previewActive && (scheduled.isNotEmpty() || !previewRequested)) {
            clearActiveItems()
            previewActive = false
            pendingClockReset = true
            dirtySnapshot = true
        }

        // 3. Collect due real items when playing & danmaku ON (with §6.13 early scroll departure t - e/v)
        val spawnBudget = maxNewSpawns.coerceAtLeast(0)
        val leadMs = scrollLeadMs(metrics)
        if (!paused && settings.on) {
            if (scheduledCursor < scheduled.size && scheduled[scheduledCursor].timeMs < lastMediaMs - 50L) {
                scheduledCursor = cursorForAnchor(lastMediaMs, exclusiveIfConsumed = true)
            }
            if (fixedCursor < scheduled.size && scheduled[fixedCursor].timeMs < lastMediaMs - 50L) {
                fixedCursor = cursorForAnchor(lastMediaMs, exclusiveIfConsumed = true)
            }

            // 3a. Scrolling items depart early by leadMs = e / v so they enter the picture edge at timeMs
            val scrollLimitMs = mediaPos + leadMs
            while (scheduledCursor < scheduled.size && scheduled[scheduledCursor].timeMs <= scrollLimitMs) {
                val raw = scheduled[scheduledCursor++]
                if (raw.mode != DanmakuMode.SCROLL) continue
                if (!emittedItemIds.add(raw.id)) continue
                if (!settings.isBlocked(raw.mode, raw.colorRgb)) {
                    waitQueue.addLast(WaitingItem(raw, timelineRealMs))
                }
            }

            // 3b. Top / bottom fixed items appear centered on picture at their exact timeMs
            while (fixedCursor < scheduled.size && scheduled[fixedCursor].timeMs <= mediaPos) {
                val raw = scheduled[fixedCursor++]
                if (raw.mode == DanmakuMode.SCROLL) continue
                if (!emittedItemIds.add(raw.id)) continue
                if (!settings.isBlocked(raw.mode, raw.colorRgb)) {
                    waitQueue.addLast(WaitingItem(raw, timelineRealMs))
                }
            }

            lastMediaMs = mediaPos
            consumedThroughMediaMs = mediaPos

            // 4. Drain wait queue (drop items waiting > 1,000 ms real time; throttle to spawnBudget)
            val depthBands = computeCurrentDepthBands()
            val retryQueue = ArrayList<WaitingItem>()
            while (waitQueue.isNotEmpty()) {
                val w = waitQueue.removeFirst()
                if (timelineRealMs - w.enqueuedRealMs > MAX_WAIT_REAL_MS) {
                    droppedCount++
                    continue
                }
                if (settings.isBlocked(w.raw.mode, w.raw.colorRgb)) {
                    continue
                }
                if (newlySpawned.size >= spawnBudget) {
                    retryQueue.add(w)
                    continue
                }
                val placed = tryPlaceItem(w.raw, metrics, depthBands)
                if (placed != null) {
                    if (previewActive) {
                        clearActiveItems()
                        previewActive = false
                        pendingClockReset = true
                    }
                    active.add(placed)
                    newlySpawned.add(placed)
                    dirtySnapshot = true
                } else {
                    retryQueue.add(w)
                }
            }
            for (r in retryQueue) {
                waitQueue.addLast(r)
            }
        }

        // 5. §6.13 Moving preview when Danmaku tab is open (or 3D Float/Layer adjusted) & paused or no live real items
        val hasRealActive = active.any { !it.isPreview }
        val wantPreview = previewRequested && (paused || !hasRealActive || (!settings.on && previewAllowsWhenOff))
        if (wantPreview && !previewActive && !hasRealActive && spawnBudget >= 3) {
            spawnPreviewItems(metrics, computeCurrentDepthBands(), newlySpawned)
        } else if (!wantPreview && previewActive) {
            clearActiveItems()
            previewActive = false
            pendingClockReset = true
            dirtySnapshot = true
        }

        val changed = dirtySnapshot || newlySpawned.isNotEmpty()
        val anim = pendingDepthAnim
        val reset = pendingClockReset
        dirtySnapshot = false
        pendingDepthAnim = false
        pendingClockReset = false
        return DanmakuStepResult(
            changed, newlySpawned, anim, reset, active.size, metrics.areaBotFrac, anchorMonoNs, metrics.zoneLayout,
        )
    }

    fun packInstances(out: FloatArray): Int {
        val maxItems = min(active.size, min(XrShared.DANMAKU_MAX_ITEMS, out.size / XrShared.DANMAKU_INSTANCE_FLOATS))
        var count = 0
        for (i in 0 until active.size) {
            if (count >= maxItems) break
            val it = active[i]
            if (!it.rasterized) continue
            val slot = it.atlasSlot ?: continue
            val base = count * XrShared.DANMAKU_INSTANCE_FLOATS
            out[base + 0] = it.xStartNorm
            out[base + 1] = it.yNormInArea
            out[base + 2] = it.wNorm
            out[base + 3] = it.hNormInArea
            out[base + 4] = it.velNormPerSec
            out[base + 5] = slot.u0
            out[base + 6] = slot.v0
            out[base + 7] = slot.du
            out[base + 8] = slot.dv
            out[base + 9] = ((it.colorRgb ushr 16) and 0xFF) / 255.0f
            out[base + 10] = ((it.colorRgb ushr 8) and 0xFF) / 255.0f
            out[base + 11] = (it.colorRgb and 0xFF) / 255.0f
            out[base + 12] = 1.0f
            out[base + 13] = it.spawnRealMs / 1000.0f
            out[base + 14] = if (it.durationRealMs > 0L) it.durationRealMs / 1000.0f else 0.0f
            out[base + 15] = it.fadeMs / 1000.0f
            val modeCode = when (it.mode) {
                DanmakuMode.SCROLL -> XrShared.DANMAKU_MODE_SCROLL
                DanmakuMode.TOP -> XrShared.DANMAKU_MODE_TOP
                DanmakuMode.BOTTOM -> XrShared.DANMAKU_MODE_BOTTOM
            }
            out[base + 16] = (modeCode or (it.layerBand.nativeCode shl 8)).toFloat()
            out[base + 17] = it.fixedPhiDeg
            out[base + 18] = slot.slotIndex.toFloat()
            out[base + 19] = slot.generation.toFloat()
            count++
        }
        return count
    }

    fun computeCurrentDepthBands(): DanmakuDepthBands {
        val effContent = DanmakuDepthMath.resolveContentPhi(stereoActive, sourceFormat, contentPhiDeg)
        return DanmakuDepthMath.computeDepthBands(effContent, settings, screenDistM)
    }

    private fun tryPlaceItem(
        raw: DanmakuRawItem,
        m: TrackLayoutMetrics,
        depthBands: DanmakuDepthBands,
    ): ActiveDanmakuItem? {
        val liveRealCount = active.count { !it.isPreview }
        if (liveRealCount >= m.maxOnScreen) return null

        val trackIdx = when (raw.mode) {
            DanmakuMode.SCROLL -> findFreeScrollTrack(m)
            DanmakuMode.TOP -> findFreeTopTrack(m)
            DanmakuMode.BOTTOM -> findFreeBottomTrack(m)
        }
        if (trackIdx < 0) return null

        val band = when (raw.mode) {
            DanmakuMode.SCROLL -> DanmakuLayerBand.forScrollTrack(trackIdx)
            DanmakuMode.TOP, DanmakuMode.BOTTOM -> DanmakuLayerBand.NEAR
        }
        val layered = depthBands.appliedSpreadPct > 0.1f
        val fontScale = if (layered) band.fontScale() else 1.0f
        val effFontDeg = m.fontDeg * fontScale

        val maxWidthDeg = m.screenFovDeg * MAX_WIDTH_FRAC
        val (displayText, widthDeg) = DanmakuDepthMath.fitToMaxWidthDeg(
            raw.displayText, effFontDeg, maxWidthDeg, measurer,
        )
        if (displayText.isEmpty()) return null

        val (patchW, patchH) = estimateAtlasPatchPx(widthDeg, effFontDeg, m)
        val slot = atlas.allocate(patchW, patchH) ?: return null

        val fixedPhi = depthBands.phiFor(band)
        val wNorm = (widthDeg / m.zoneWidthDeg).coerceIn(0.01f, 0.90f)
        val itemHeightDeg = m.pitchDeg * fontScale
        val hNormInArea = (itemHeightDeg / m.zoneHeightDeg).coerceIn(0.02f, 0.96f)
        val yNormInArea = computeRowYNorm(raw.mode, trackIdx, m, itemHeightDeg, hNormInArea)

        return if (raw.mode == DanmakuMode.SCROLL) {
            val speedDeg = bandSpeedDegPerSec(m, band, layered)
            val velNormPerSec = -(speedDeg / m.zoneWidthDeg)
            val totalTravelNorm = 1.0f + wNorm + 0.04f
            val durationMs = ((totalTravelNorm / (-velNormPerSec)) * 1000.0f).toLong().coerceAtLeast(1000L)
            ActiveDanmakuItem(
                runtimeId = nextRuntimeId++,
                displayText = displayText,
                colorRgb = raw.colorRgb,
                mode = DanmakuMode.SCROLL,
                trackIndex = trackIdx,
                layerBand = band,
                fixedPhiDeg = fixedPhi,
                spawnRealMs = timelineRealMs,
                durationRealMs = durationMs,
                fadeMs = 0L,
                xStartNorm = 1.0f,
                velNormPerSec = velNormPerSec,
                yNormInArea = yNormInArea,
                wNorm = wNorm,
                hNormInArea = hNormInArea,
                widthDeg = widthDeg,
                isPreview = false,
                atlasSlot = slot,
                rasterized = false,
            )
        } else {
            ActiveDanmakuItem(
                runtimeId = nextRuntimeId++,
                displayText = displayText,
                colorRgb = raw.colorRgb,
                mode = raw.mode,
                trackIndex = trackIdx,
                layerBand = DanmakuLayerBand.NEAR,
                fixedPhiDeg = fixedPhi,
                spawnRealMs = timelineRealMs,
                durationRealMs = FIXED_STAY_REAL_MS,
                fadeMs = FIXED_FADE_REAL_MS,
                xStartNorm = ((1.0f - wNorm) * 0.5f).coerceIn(0.0f, 1.0f - wNorm),
                velNormPerSec = 0.0f,
                yNormInArea = yNormInArea,
                wNorm = wNorm,
                hNormInArea = hNormInArea,
                widthDeg = widthDeg,
                isPreview = false,
                atlasSlot = slot,
                rasterized = false,
            )
        }
    }

    private fun computeRowYNorm(
        mode: DanmakuMode,
        trackIdx: Int,
        m: TrackLayoutMetrics,
        itemHeightDeg: Float,
        hNormInArea: Float,
    ): Float {
        val centerOffset = (m.pitchDeg - itemHeightDeg) * 0.5f
        val yDeg = when (mode) {
            DanmakuMode.BOTTOM -> {
                val rowFromBottom = trackIdx + 1
                m.zoneHeightDeg - 0.25f - rowFromBottom * m.pitchDeg + centerOffset
            }
            else -> {
                0.25f + trackIdx * m.pitchDeg + centerOffset
            }
        }
        return (yDeg / m.zoneHeightDeg).coerceIn(0.0f, max(0.0f, 1.0f - hNormInArea))
    }

    private fun findFreeScrollTrack(m: TrackLayoutMetrics): Int {
        val gapNorm = m.gapDeg / m.zoneWidthDeg
        val maxAllowedTail = 1.0f - gapNorm
        for (track in 0 until m.scrollTrackCount) {
            var free = true
            for (it in active) {
                if (!it.isPreview && it.mode == DanmakuMode.SCROLL && it.trackIndex == track) {
                    if (it.tailNormAt(timelineRealMs) > maxAllowedTail) {
                        free = false
                        break
                    }
                }
            }
            if (free) return track
        }
        return -1
    }

    private fun findFreeTopTrack(m: TrackLayoutMetrics): Int {
        val maxTopRows = when (m.effectivePos) {
            DanmakuPosition.ABOVE, DanmakuPosition.BELOW -> ceil(m.scrollTrackCount / 2.0).toInt().coerceAtLeast(1)
            else -> m.scrollTrackCount
        }
        for (track in 0 until maxTopRows) {
            if (active.none { !it.isPreview && it.mode == DanmakuMode.TOP && it.trackIndex == track }) {
                return track
            }
        }
        return -1
    }

    private fun findFreeBottomTrack(m: TrackLayoutMetrics): Int {
        for (track in 0 until m.bottomTrackCount) {
            if (active.none { !it.isPreview && it.mode == DanmakuMode.BOTTOM && it.trackIndex == track }) {
                return track
            }
        }
        return -1
    }

    /**
     * §6.13 Moving preview: spawns scrolling preview comments drifting smoothly right-to-left across
     * the active zone (even while paused or when the video has no danmaku source), plus a centered
     * top-fixed golden preview line so width, rows, gap, float, and depth spread are all visible live.
     */
    private fun spawnPreviewItems(
        m: TrackLayoutMetrics,
        depthBands: DanmakuDepthBands,
        newlySpawned: MutableList<ActiveDanmakuItem>,
    ) {
        val scrollLabels = arrayOf(
            previewStrings.farLabel,
            previewStrings.midLabel,
            previewStrings.nearLabel,
            previewStrings.line4Label,
            previewStrings.line5Label,
        )
        val scrollColors = intArrayOf(0xFFFFFF, 0x7FD7FF, 0x8FE3B0, 0xFFFFFF, 0xFFD86B)
        val xStarts = floatArrayOf(0.18f, 0.56f, 0.34f, 0.72f, 0.12f)
        val isStrip = m.effectivePos == DanmakuPosition.ABOVE || m.effectivePos == DanmakuPosition.BELOW
        val scrollCount = if (isStrip) m.scrollTrackCount.coerceIn(1, 5) else min(3, max(1, m.scrollTrackCount))
        val layered = depthBands.appliedSpreadPct > 0.1f
        var spawnedAny = false

        for (i in 0 until scrollCount) {
            val trackIdx = min(i, max(1, m.scrollTrackCount) - 1)
            val band = DanmakuLayerBand.forScrollTrack(trackIdx)
            val fontScale = if (layered) band.fontScale() else 1.0f
            val effFontDeg = m.fontDeg * fontScale
            val (txt, widthDeg) = DanmakuDepthMath.fitToMaxWidthDeg(
                scrollLabels[i % scrollLabels.size], effFontDeg, m.screenFovDeg * MAX_WIDTH_FRAC, measurer,
            )
            val (patchW, patchH) = estimateAtlasPatchPx(widthDeg, effFontDeg, m)
            val slot = atlas.allocate(patchW, patchH) ?: continue
            val wNorm = (widthDeg / m.zoneWidthDeg).coerceIn(0.04f, 0.85f)
            val itemHeightDeg = m.pitchDeg * fontScale
            val hNormInArea = (itemHeightDeg / m.zoneHeightDeg).coerceIn(0.02f, 0.96f)
            val yNormInArea = computeRowYNorm(DanmakuMode.SCROLL, trackIdx, m, itemHeightDeg, hNormInArea)
            val speedDeg = bandSpeedDegPerSec(m, band, layered) * PREVIEW_SPEED_FACTOR
            val velNormPerSec = -(speedDeg / m.zoneWidthDeg)
            val xNorm = xStarts[i % xStarts.size].coerceIn(0.06f, max(0.06f, 0.92f - wNorm))

            val item = ActiveDanmakuItem(
                runtimeId = nextRuntimeId++,
                displayText = txt,
                colorRgb = scrollColors[i % scrollColors.size],
                mode = DanmakuMode.SCROLL,
                trackIndex = trackIdx,
                layerBand = band,
                fixedPhiDeg = depthBands.phiFor(band),
                spawnRealMs = previewTimelineMs,
                durationRealMs = 0L, // Wraps continuously while preview is active
                fadeMs = 0L,
                xStartNorm = xNorm,
                velNormPerSec = velNormPerSec,
                yNormInArea = yNormInArea,
                wNorm = wNorm,
                hNormInArea = hNormInArea,
                widthDeg = widthDeg,
                isPreview = true,
                atlasSlot = slot,
                rasterized = false,
            )
            active.add(item)
            newlySpawned.add(item)
            spawnedAny = true
        }

        // Optional golden top-fixed preview line when there are >= 2 rows (matches dmzone.py L116-146)
        if (m.scrollTrackCount >= 2 && previewStrings.topLabel.isNotBlank()) {
            val band = DanmakuLayerBand.NEAR
            val fontScale = if (layered) band.fontScale() else 1.0f
            val effFontDeg = m.fontDeg * fontScale
            val (txt, widthDeg) = DanmakuDepthMath.fitToMaxWidthDeg(
                previewStrings.topLabel, effFontDeg, m.screenFovDeg * MAX_WIDTH_FRAC, measurer,
            )
            val (patchW, patchH) = estimateAtlasPatchPx(widthDeg, effFontDeg, m)
            val slot = atlas.allocate(patchW, patchH)
            if (slot != null) {
                val wNorm = (widthDeg / m.zoneWidthDeg).coerceIn(0.04f, 0.85f)
                val itemHeightDeg = m.pitchDeg * fontScale
                val hNormInArea = (itemHeightDeg / m.zoneHeightDeg).coerceIn(0.02f, 0.96f)
                val yNormInArea = computeRowYNorm(DanmakuMode.TOP, 0, m, itemHeightDeg, hNormInArea)
                val item = ActiveDanmakuItem(
                    runtimeId = nextRuntimeId++,
                    displayText = txt,
                    colorRgb = 0xFFD86B,
                    mode = DanmakuMode.TOP,
                    trackIndex = 0,
                    layerBand = band,
                    fixedPhiDeg = depthBands.phiFor(band),
                    spawnRealMs = previewTimelineMs,
                    durationRealMs = 0L,
                    fadeMs = 0L,
                    xStartNorm = ((1.0f - wNorm) * 0.5f).coerceIn(0.0f, 1.0f - wNorm),
                    velNormPerSec = 0.0f,
                    yNormInArea = yNormInArea,
                    wNorm = wNorm,
                    hNormInArea = hNormInArea,
                    widthDeg = widthDeg,
                    isPreview = true,
                    atlasSlot = slot,
                    rasterized = false,
                )
                active.add(item)
                newlySpawned.add(item)
                spawnedAny = true
            }
        }

        if (spawnedAny) {
            previewActive = true
            pendingClockReset = true
            dirtySnapshot = true
        }
    }

    private fun estimateAtlasPatchPx(widthDeg: Float, effFontDeg: Float, m: TrackLayoutMetrics): Pair<Int, Int> {
        // Dynamic 40 texel/deg (or 3072/W above 76.8 deg) mapped into 76 / 88 / 108 px shelves
        // so SMALL (<=74 px), MEDIUM (<=86 px), and near-layer x1.08 LARGE (1.84 deg -> 104 px)
        // each land in their dedicated shelf tier at full 1:1 resolution with zero downscaling.
        val pxPerDeg = m.zoneLayout?.texelsPerDeg ?: min(40.0f, XrShared.DANMAKU_TEX_W.toFloat() / m.zoneWidthDeg)
        val rawH = (effFontDeg * pxPerDeg * 1.41f).roundToInt()
        val hPx = when {
            rawH <= 74 -> max(56, rawH)
            rawH <= 86 -> rawH
            else -> min(106, rawH)
        }
        val wPx = (widthDeg * pxPerDeg).roundToInt().coerceIn(32, 1280)
        return wPx to hPx
    }

    private fun advanceTimelineClock() {
        val nowWall = clock.nowRealMs()
        val wallDt = (nowWall - lastWallRealMs).coerceIn(0L, MAX_STEP_DT_MS)
        if (!paused) {
            timelineRealMs += wallDt
        }
        previewTimelineMs += wallDt
        lastWallRealMs = nowWall
    }

    private fun releaseSlot(slot: DanmakuAtlasSlot) {
        if (deferSlotRelease) {
            deferredSlotReleases.add(slot)
        } else {
            atlas.release(slot)
        }
    }

    private fun clearActiveItems() {
        for (it in active) {
            it.atlasSlot?.let(::releaseSlot)
        }
        active.clear()
    }

    private fun removeActiveMatching(predicate: (ActiveDanmakuItem) -> Boolean) {
        val it = active.iterator()
        while (it.hasNext()) {
            val item = it.next()
            if (predicate(item)) {
                item.atlasSlot?.let(::releaseSlot)
                it.remove()
                dirtySnapshot = true
            }
        }
    }

    private fun windowIndexFor(mediaMs: Long): Int =
        (mediaMs.coerceAtLeast(0L) / windowMs).toInt()

    private fun removeWindowFromScheduled(windowIndex: Int) {
        loadedWindowIndices.remove(windowIndex)
        if (scheduled.isEmpty()) return
        val kept = ArrayList<DanmakuRawItem>(scheduled.size)
        for (it in scheduled) {
            if (it.windowIndex == windowIndex) {
                scheduledIds.remove(it.id)
            } else {
                kept.add(it)
            }
        }
        scheduled = kept
    }

    private fun pruneScheduledAround(windowAnchorMs: Long, cursorAnchorMs: Long) {
        val curWin = windowIndexFor(windowAnchorMs)
        if (curWin == lastPrunedWindow) return
        lastPrunedWindow = curWin
        val minKeep = curWin - 1
        val maxKeep = curWin + 1
        loadedWindowIndices.removeAll { it < minKeep || it > maxKeep }
        if (scheduled.isEmpty()) return
        var anyDropped = false
        for (it in scheduled) {
            if (it.windowIndex >= 0 && (it.windowIndex < minKeep || it.windowIndex > maxKeep)) {
                anyDropped = true
                break
            }
        }
        if (!anyDropped) return
        val kept = ArrayList<DanmakuRawItem>(scheduled.size)
        for (it in scheduled) {
            if (it.windowIndex >= 0 && (it.windowIndex < minKeep || it.windowIndex > maxKeep)) {
                scheduledIds.remove(it.id)
                emittedItemIds.remove(it.id)
            } else {
                kept.add(it)
            }
        }
        scheduled = kept
        recomputeCursors(cursorAnchorMs, exclusiveIfConsumed = true)
    }

    private fun recomputeCursors(anchorMs: Long, exclusiveIfConsumed: Boolean) {
        val idx = cursorForAnchor(anchorMs, exclusiveIfConsumed)
        scheduledCursor = idx
        fixedCursor = idx
    }

    private fun mergeSortedIntoScheduled(incoming: List<DanmakuRawItem>) {
        if (scheduled.isEmpty()) {
            scheduled.addAll(incoming)
            return
        }
        val merged = ArrayList<DanmakuRawItem>(scheduled.size + incoming.size)
        var i = 0
        var j = 0
        while (i < scheduled.size && j < incoming.size) {
            val a = scheduled[i]
            val b = incoming[j]
            if (ITEM_COMPARATOR.compare(a, b) <= 0) {
                merged.add(a)
                i++
            } else {
                merged.add(b)
                j++
            }
        }
        while (i < scheduled.size) merged.add(scheduled[i++])
        while (j < incoming.size) merged.add(incoming[j++])
        scheduled = merged
    }

    private fun cursorForAnchor(anchorMs: Long, exclusiveIfConsumed: Boolean): Int =
        if (exclusiveIfConsumed && consumedThroughMediaMs >= anchorMs) {
            upperBoundTime(anchorMs)
        } else {
            lowerBoundTime(anchorMs)
        }

    private fun lowerBoundTime(targetMs: Long): Int {
        var lo = 0
        var hi = scheduled.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (scheduled[mid].timeMs < targetMs) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun upperBoundTime(targetMs: Long): Int {
        var lo = 0
        var hi = scheduled.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (scheduled[mid].timeMs <= targetMs) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {
        const val TRACK_PITCH_RATIO = 1.3f
        const val SUBTITLE_ZONE_DEG = 6.5f
        const val MAX_ELEVATION_DEG = 18.0f
        const val MAX_SCROLL_DEG_PER_SEC = 12.0f
        const val MAX_WIDTH_FRAC = 0.60f
        const val MAX_WAIT_REAL_MS = 1_000L
        const val FIXED_STAY_REAL_MS = 4_000L
        const val FIXED_FADE_REAL_MS = 150L
        const val MAX_BOTTOM_ROWS = 3
        const val MAX_ITEMS_PER_WINDOW = DanmakuWindowFetcher.MAX_ITEMS_PER_WINDOW
        const val SEEK_BACKWARD_GUARD_MS = 1_500L
        const val SEEK_FORWARD_GUARD_MS = 1_500L
        private const val MAX_STEP_DT_MS = 250L
        private const val PREVIEW_SPEED_FACTOR = 0.65f
        private val ITEM_COMPARATOR = compareBy<DanmakuRawItem> { it.timeMs }.thenBy { it.id }
    }
}

/** Computed track & zone layout snapshot for inspection & deterministic testing. */
data class TrackLayoutMetrics(
    val screenFovDeg: Float,
    val screenVFovDeg: Float,
    val fontDeg: Float,
    val pitchDeg: Float,
    val topSkipDeg: Float,
    val areaBottomDeg: Float,
    val areaBotFrac: Float,
    val scrollTrackCount: Int,
    val bottomTrackCount: Int,
    val speedDegPerSec: Float,
    val gapDeg: Float,
    val maxOnScreen: Int,
    val zoneWidthDeg: Float = screenFovDeg,
    val overhangDeg: Float = 0.0f,
    val zoneHeightDeg: Float = areaBottomDeg,
    val effectivePos: DanmakuPosition = DanmakuPosition.CROSS,
    val texW: Int = XrShared.DANMAKU_TEX_W,
    val texH: Int = XrShared.DANMAKU_TEX_H,
    val zoneLayout: DanmakuZoneLayout? = null,
)
