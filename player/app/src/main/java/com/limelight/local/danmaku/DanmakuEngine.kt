package com.limelight.local.danmaku

import com.limelight.binding.video.ScreenReadout
import com.limelight.binding.video.XrShared
import com.limelight.local.GlobalPaletteSettings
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
) : DanmakuContextSink {
    private data class WaitingItem(
        val raw: DanmakuRawItem,
        val enqueuedRealMs: Long,
    )

    private var settings: DanmakuSettings = DanmakuSettings()
    private var screenFovDeg: Float = 50.0f
    private var screenAspect: Float = 16.0f / 9.0f
    private var screenDistM: Float = 3.0f
    private var screenCenterElevDeg: Float = 0.0f
    private var screenPitchDeg: Float? = null
    private var screenCurved: Boolean = false
    private var screenRadiusM: Float = 0.0f
    private var belowTopOffsetDeg: Float = 0.0f
    private var nativeResolvedLayout: NativeDanmakuResolvedLayout? = null
    // The near-screen state saved with the placement (GlobalPaletteSettings.screenNearSaved),
    // what the layout starts from until native publishes its own
    private var screenNearSaved: Boolean? = null
    private var lastAdoptedNativePos: DanmakuPosition? = null
    private var lastAdoptedNativeRows: Int = 0
    private var lastAdoptedAutoSurroundRows: Int = 0
    private var cylinderSupported: Boolean = true
    private var roomOn: Boolean = false
    private var roomMaxWidthDeg: Float = 60.0f
    private var stereoActive: Boolean = false
    private var sourceFormat: StereoSourceFormat = StereoSourceFormat.AUTO
    private var contentPhiDeg: Float = 0.0f

    private var paused: Boolean = false
    private var scrubbing: Boolean = false
    private var previewRequested: Boolean = false
    private var previewActive: Boolean = false
    // T2: True once the current preview session has spawned its initial batch so any preview
    // (re)spawning into a freed lane flies in from the right edge (x = 1.0) instead of mid-zone.
    private var previewSessionActive: Boolean = false
    // Hoisted once per engine instance to avoid per-tick array allocation in spawnPreviewItems
    private val previewScrollLabels: Array<String> = arrayOf(
        previewStrings.farLabel,
        previewStrings.midLabel,
        previewStrings.nearLabel,
        previewStrings.line4Label,
        previewStrings.line5Label,
    )
    // S3: 1 s enter/leave hysteresis timers around liveRealCount == 2 during playback
    private var lowRealCountSinceWallMs: Long = Long.MIN_VALUE
    private var highRealCountSinceWallMs: Long = Long.MIN_VALUE
    private var playbackSpeed: Float = 1.0f

    // Real-time timeline that freezes while paused/buffering so real items stay frozen at exact X
    private var lastWallRealMs: Long = clock.nowRealMs()
    private var timelineRealMs: Long = 0L
    // Dedicated wall-clock timeline for moving previews (keeps drifting even while video is paused!)
    private var previewTimelineMs: Long = 0L

    // Last processed video media timestamp (ms), seek origin (B1), scroll watermark (B12) & window anchor
    private var lastMediaMs: Long = 0L
    private var seekOriginMediaMs: Long = 0L
    private var mediaCursorReady: Boolean = false
    private var lastPrunedWindow: Int = Int.MIN_VALUE

    // Pending timeline items from active windows [cur-1 .. cur+1], strictly sorted by (timeMs, id)
    private var scheduled = ArrayList<DanmakuRawItem>()
    private val scheduledIds = HashSet<Long>()
    private val emittedItemIds = HashSet<Long>()
    private val loadedWindowIndices = HashSet<Int>()
    private var scheduledCursor: Int = 0 // SCROLL cursor (scans up to mediaPos + maxLeadMs)
    private var fixedCursor: Int = 0     // TOP / BOTTOM cursor (scans up to mediaPos)
    private var consumedThroughMediaMs: Long = Long.MIN_VALUE
    private var scrollWatermarkMs: Long = Long.MIN_VALUE

    // B1: Scroll items scanned up to maxLeadMs waiting for their per-layer departure timestamp
    private val pendingScroll = ArrayList<DanmakuRawItem>()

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

    private val usingPreviewClock: Boolean
        get() = paused && previewActive

    val activeItems: List<ActiveDanmakuItem>
        get() = active

    val scheduledItemCount: Int
        get() = scheduled.size

    val currentTimelineRealMs: Long
        get() = timelineRealMs

    /** Active anchor clock handed to native GL (moving preview clock only while paused+previewing, else playback clock). */
    val activeAnchorTimelineMs: Long
        get() = if (usingPreviewClock) previewTimelineMs else timelineRealMs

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

    /** Drops all scheduled, queued, active, and atlas state when the session closes. */
    fun clearAll() {
        scheduled.clear()
        scheduledIds.clear()
        emittedItemIds.clear()
        loadedWindowIndices.clear()
        pendingScroll.clear()
        waitQueue.clear()
        active.clear()
        deferredSlotReleases.clear()
        atlas.clear()
        scheduledCursor = 0
        fixedCursor = 0
        dirtySnapshot = true
    }

    private fun resolveFallbackZoneLayout(requestedRowsOverride: Int = settings.rows): DanmakuZoneLayout {
        val fovW = screenFovDeg.coerceIn(12.0f, 110.0f)
        val aspect = screenAspect.coerceIn(0.5f, 4.0f)
        // As native draws the picture (overlayPictureVFovDeg), curved too
        val vFov = DanmakuDepthMath.pictureVFovDeg(fovW, aspect, screenCurved, screenRadiusM, screenDistM)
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
            requestedRows = requestedRowsOverride,
            screenPitchDeg = screenPitchDeg,
            screenDistM = screenDistM,
            belowTopOffsetDeg = belowTopOffsetDeg,
            surroundManual = settings.surroundManual,
            surroundAzOffsetDeg = settings.surroundAzOffsetDeg,
            surroundElevDeg = settings.surroundElevDeg,
            surroundRadiusM = settings.surroundRadiusM,
            screenCurved = screenCurved,
            screenRadiusM = screenRadiusM,
            screenNear = nativeResolvedLayout?.screenNear
                ?: DanmakuDepthMath.surroundNearStart(screenNearSaved, screenDistM),
        )
    }

    private fun recordAdoptedNativeLayout(resolved: NativeDanmakuResolvedLayout) {
        val lay = resolved.layout
        lastAdoptedNativePos = lay.effectivePos
        lastAdoptedNativeRows = lay.rows.coerceAtLeast(1)
        if (lay.effectivePos == DanmakuPosition.SURROUND && !lay.surroundManual) {
            lastAdoptedAutoSurroundRows = lay.rows.coerceAtLeast(1)
        }
    }

    /** Resolves current cross-screen / above / below / inside / surround zone geometry matching `xr_overlay.c`. */
    fun computeZoneLayout(): DanmakuZoneLayout {
        val nativeLay = nativeResolvedLayout
        if (nativeLay != null && (nativeLay.liveDrag || nativeLay.matches(settings))) {
            return nativeLay.layout
        }
        val fallback = resolveFallbackZoneLayout()
        // When native has published a layout whose request tag does not match current settings yet
        // (e.g. native reset to auto before settings follow, drag release, or a palette edit),
        // cap the fallback by BOTH the currently published native layout's rows AND the last
        // adopted native row count for the same effective position so Kotlin never assigns new
        // comments to lanes the renderer will drop. Growth still recovers immediately once native
        // publishes a matching layout (which hits the first branch above and updates lastAdopted).
        if (nativeLay != null) {
            var rowCap = Int.MAX_VALUE
            if (nativeLay.layout.effectivePos == fallback.effectivePos) {
                rowCap = min(rowCap, nativeLay.layout.rows.coerceAtLeast(1))
            }
            if (lastAdoptedNativePos == fallback.effectivePos && lastAdoptedNativeRows > 0) {
                rowCap = min(rowCap, lastAdoptedNativeRows)
                if (fallback.effectivePos == DanmakuPosition.SURROUND && !settings.surroundManual
                    && lastAdoptedAutoSurroundRows > 0 && lastAdoptedAutoSurroundRows < rowCap
                ) {
                    rowCap = lastAdoptedAutoSurroundRows
                }
            }
            if (rowCap in 1 until fallback.rows) {
                return when (fallback.effectivePos) {
                    DanmakuPosition.SURROUND, DanmakuPosition.ABOVE, DanmakuPosition.BELOW ->
                        resolveFallbackZoneLayout(requestedRowsOverride = min(settings.rows, rowCap))
                    else -> fallback.copy(rows = rowCap, trackCount = min(fallback.trackCount, rowCap))
                }
            }
        }
        return fallback
    }

    /**
     * Adopts native `xr_danmaku.c`'s authoritative resolved zone layout (single source of truth
     * across curved/tilted/rolled screens, subtitle/control-bar stacks, and live drag).
     * Reconciles live comments cleanly if effective rows, dimensions, or position changed.
     */
    fun applyNativeResolvedLayout(resolved: NativeDanmakuResolvedLayout?): Boolean {
        if (resolved == nativeResolvedLayout) {
            return false
        }
        val prevZone = computeZoneLayout()
        val wasUsingPreviewClock = usingPreviewClock
        nativeResolvedLayout = resolved
        if (resolved == null) {
            lastAdoptedNativePos = null
            lastAdoptedNativeRows = 0
            lastAdoptedAutoSurroundRows = 0
        } else if (resolved.liveDrag || resolved.matches(settings)) {
            recordAdoptedNativeLayout(resolved)
        }
        val nextZone = computeZoneLayout()
        if (prevZone == nextZone) {
            return false
        }
        // Native moved the zone by itself (the automatic band giving way to the strip in front
        // of a near screen and back, the strip's side fallback): what is on screen is carried
        // over into the new zone rather than wiped
        val changed = reconcileActiveItemsForLayoutChange(
            computeLayoutMetricsForZone(prevZone),
            computeLayoutMetricsForZone(nextZone),
            carryOverPositionChange = true,
        )
        if (wasUsingPreviewClock != usingPreviewClock) {
            pendingClockReset = true
        }
        return changed
    }

    private fun reconcileActiveItemsForLayoutChange(
        prev: TrackLayoutMetrics,
        next: TrackLayoutMetrics,
        carryOverPositionChange: Boolean = false,
    ): Boolean {
        val posChanged = prev.effectivePos != next.effectivePos
        val rowsChanged = prev.scrollTrackCount != next.scrollTrackCount
            || prev.bottomTrackCount != next.bottomTrackCount
        val geomChanged = abs(prev.zoneHeightDeg - next.zoneHeightDeg) > 1e-3f
            || abs(prev.zoneWidthDeg - next.zoneWidthDeg) > 1e-3f
            || abs(prev.stripScale - next.stripScale) > 1e-4f
            || abs(prev.fontDeg - next.fontDeg) > 1e-3f
            || prev.texW != next.texW
            || prev.texH != next.texH
        if (!posChanged && !rowsChanged && !geomChanged) {
            return false
        }
        dirtySnapshot = true

        if (posChanged && !carryOverPositionChange) {
            // The user chose another position: a fresh zone
            clearActiveItems()
            previewActive = false
            previewSessionActive = false
            return true
        }

        if (previewActive) {
            removeActiveMatching { it.isPreview }
            previewActive = false
            previewSessionActive = false
        }

        if (active.isEmpty()) {
            return true
        }

        val maxTopRows = when (next.effectivePos) {
            DanmakuPosition.ABOVE, DanmakuPosition.BELOW ->
                ceil(next.scrollTrackCount / 2.0).toInt().coerceAtLeast(1)
            DanmakuPosition.SURROUND -> if (next.scrollTrackCount <= 1) 0 else 1
            else -> next.scrollTrackCount
        }
        val depthBands = computeCurrentDepthBands()
        val layered = depthBands.appliedSpreadPct > 0.1f
        val paddedHeightDeg = next.zoneHeightDeg + DanmakuDepthMath.ZONE_TEX_MARGIN_DEG * next.stripScale
        // Carried into another zone, a comment keeps its lane and takes the new zone's width
        // (a scroll goes on from where it is at the new zone's speed) and depth
        val widthChanged = abs(prev.zoneWidthDeg - next.zoneWidthDeg) > 1e-3f || posChanged
        if (posChanged) {
            for (it in active) {
                it.fixedPhiDeg = depthBands.phiFor(it.layerBand)
            }
            pendingDepthAnim = true
        }

        // Disappeared lanes (trackIndex >= new lane count) are dropped cleanly rather than
        // re-homed into surviving lanes (which would collide/overlap) or squeezed (which would
        // squash glyphs). Surviving lanes re-project yNormInArea/hNormInArea into the new
        // paddedHeightDeg at exact 1:1 glyph angular size.
        var i = active.size - 1
        while (i >= 0) {
            val item = active[i]
            val laneDisappeared = when (item.mode) {
                DanmakuMode.SCROLL -> item.trackIndex >= next.scrollTrackCount
                DanmakuMode.TOP -> item.trackIndex >= maxTopRows
                DanmakuMode.BOTTOM -> item.trackIndex >= next.bottomTrackCount
            }
            if (laneDisappeared) {
                item.atlasSlot?.let(::releaseSlot)
                active.removeAt(i)
                i--
                continue
            }
            val fontScale = if (layered) item.layerBand.fontScale() else 1.0f
            val itemHeightDeg = next.pitchDeg * fontScale
            val newHNorm = (itemHeightDeg / paddedHeightDeg).coerceIn(0.02f, 0.96f)
            val newYNorm = computeRowYNorm(item.mode, item.trackIndex, next, itemHeightDeg, newHNorm)
            val newWNorm = if (widthChanged) {
                (item.widthDeg / next.zoneWidthDeg).coerceIn(0.01f, 0.90f)
            } else {
                item.wNorm
            }
            active[i] = if (item.mode == DanmakuMode.SCROLL && widthChanged) {
                val curX = item.xNormAt(timelineRealMs)
                val speedDeg = bandSpeedDegPerSec(next, item.layerBand, layered)
                val newVel = -(speedDeg / next.zoneWidthDeg)
                val remTravel = max(0.05f, curX + newWNorm + 0.04f)
                val remDurMs = ((remTravel / (-newVel)) * 1000.0f).toLong().coerceAtLeast(250L)
                item.copy(
                    spawnRealMs = timelineRealMs,
                    durationRealMs = remDurMs,
                    xStartNorm = curX,
                    velNormPerSec = newVel,
                    yNormInArea = newYNorm,
                    wNorm = newWNorm,
                    hNormInArea = newHNorm,
                )
            } else if (item.mode != DanmakuMode.SCROLL && widthChanged) {
                item.copy(
                    xStartNorm = ((1.0f - newWNorm) * 0.5f).coerceIn(0.0f, 1.0f - newWNorm),
                    yNormInArea = newYNorm,
                    wNorm = newWNorm,
                    hNormInArea = newHNorm,
                )
            } else {
                item.copy(
                    yNormInArea = newYNorm,
                    hNormInArea = newHNorm,
                )
            }
            i--
        }
        return true
    }

    /** Computes current usable zone & track geometry matching §6.10 & §6.13 exactly. */
    fun computeLayoutMetrics(): TrackLayoutMetrics =
        computeLayoutMetricsForZone(computeZoneLayout())

    private fun computeLayoutMetricsForZone(zone: DanmakuZoneLayout): TrackLayoutMetrics {
        val fovW = screenFovDeg.coerceIn(12.0f, 110.0f)
        val aspect = screenAspect.coerceIn(0.5f, 4.0f)
        // As native draws the picture (overlayPictureVFovDeg), curved too
        val vFov = DanmakuDepthMath.pictureVFovDeg(fovW, aspect, screenCurved, screenRadiusM, screenDistM)
        val isStrip = zone.effectivePos == DanmakuPosition.ABOVE || zone.effectivePos == DanmakuPosition.BELOW
        val stripScale = if (isStrip) {
            if (zone.texMarginV > 0.001f && zone.texMarginV < 0.45f) {
                val texMarginDeg = zone.heightDeg * (2.0f * zone.texMarginV) / (1.0f - 2.0f * zone.texMarginV)
                (texMarginDeg / DanmakuDepthMath.ZONE_TEX_MARGIN_DEG).coerceIn(0.25f, 2.5f)
            } else {
                DanmakuDepthMath.stripDistanceScale(screenDistM)
            }
        } else {
            1.0f
        }
        val fontDeg = settings.fontAngularDeg() * stripScale
        val pitchDeg = fontDeg * TRACK_PITCH_RATIO

        val topSkipDeg = max(0.0f, vFov * 0.5f - MAX_ELEVATION_DEG)
        val areaBotFrac = if (zone.effectivePos == DanmakuPosition.CROSS || zone.effectivePos == DanmakuPosition.INSIDE) {
            zone.picOverlapBotFrac.coerceIn(0.15f, 1.0f)
        } else {
            0.5f
        }

        // Preserve 0.9 : 1.0 : 1.1 ratio across depth bands while guaranteeing v_near <= 12 deg/s (§6.13).
        // R5: Surround angular speed equals ABOVE strip's angular speed at the same speed setting
        // (text drifts across the viewer's FOV at the same deg/s; comments simply stay longer on the 150° arc).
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
            // At 1 effective SURROUND row, fixed TOP/BOTTOM comments are skipped so scrolling
            // comments on row 0 never run over a centered fixed comment.
            DanmakuPosition.SURROUND -> if (zone.rows <= 1) 0 else 1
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
            stripScale = stripScale,
            laneCompression = if (zone.effectivePos == DanmakuPosition.SURROUND) {
                DanmakuDepthMath.surroundLaneCompression(zone.topElevDeg, zone.botElevDeg)
            } else {
                1.0f
            },
        )
    }

    /**
     * Normalized x a scrolling comment of width [wNorm] enters at. SURROUND places comment centres
     * at their world azimuth while glyphs keep their band-angle width, so on a band row whose
     * azimuth spacing is compressed by `k` a comment reaches `w / (2k)` past its centre: it enters
     * that much further out so it is fully outside the content window at spawn at every head yaw.
     * 1.0 elsewhere (k = 1).
     */
    fun scrollEntryXNorm(m: TrackLayoutMetrics, wNorm: Float): Float =
        1.0f + 0.5f * wNorm * (1.0f / m.laneCompression - 1.0f)

    /** Normalized travel from [scrollEntryXNorm] until the comment has fully left the window (+0.04). */
    fun scrollTravelNorm(m: TrackLayoutMetrics, wNorm: Float): Float =
        1.0f + wNorm / m.laneCompression + 0.04f

    /**
     * Largest tail (x + w) a previous comment of width [prevWNorm] may have for a lane to accept a
     * new comment entering at [scrollEntryXNorm]: keeps [TrackLayoutMetrics.gapDeg] of band angle
     * between them on every SURROUND row at every head yaw (same `1 - gap` elsewhere).
     */
    fun scrollMaxPrevTailNorm(m: TrackLayoutMetrics, prevWNorm: Float): Float {
        val invK = 1.0f / m.laneCompression
        return 1.0f - (m.gapDeg / m.zoneWidthDeg) * invK - 0.5f * prevWNorm * (invK - 1.0f)
    }

    /** Computes angular speed for a given depth band (`0.9 : 1.0 : 1.1` when layered, capped at 12°/s). */
    fun bandSpeedDegPerSec(m: TrackLayoutMetrics, band: DanmakuLayerBand, layered: Boolean): Float {
        if (m.effectivePos == DanmakuPosition.SURROUND) {
            return m.speedDegPerSec
        }
        val mul = if (layered) band.speedScale() else 1.0f
        return min(MAX_SCROLL_DEG_PER_SEC, m.speedDegPerSec * mul)
    }

    /**
     * Computes per-layer early-departure media lead time in ms (`(e / v_band) * playbackSpeed`)
     * so each depth band's scrolling items cross the picture's right edge at exact `timeMs`
     * across 0.5x–2.0x playback speeds (§6.13, B1).
     */
    @JvmOverloads
    fun scrollLeadMs(
        m: TrackLayoutMetrics,
        band: DanmakuLayerBand = DanmakuLayerBand.MID,
        layered: Boolean = false,
    ): Long {
        if (m.overhangDeg <= 0.1f) return 0L
        val speedDeg = bandSpeedDegPerSec(m, band, layered)
        if (speedDeg <= 0.1f) return 0L
        return ((m.overhangDeg / speedDeg) * 1000.0f * playbackSpeed).roundToLong().coerceAtLeast(0L)
    }

    /**
     * Enqueues real-time live danmaku items (e.g. from native [BiliLiveDanmakuSource]) directly
     * into the bounded wait queue without touching VOD window buckets or QuickJS.
     */
    fun ingestLiveItems(items: List<DanmakuRawItem>) {
        if (items.isEmpty() || !settings.on || paused || scrubbing) return
        var addedAny = false
        for (raw in items) {
            if (settings.isBlocked(raw.mode, raw.colorRgb)) continue
            while (waitQueue.size >= MAX_LIVE_WAIT_QUEUE) {
                waitQueue.removeFirst()
                droppedCount++
            }
            waitQueue.addLast(WaitingItem(raw, timelineRealMs))
            addedAny = true
        }
        if (addedAny) {
            dirtySnapshot = true
        }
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
        updateSettings(DanmakuSettings.fromGlobalPalette(global))
        updateScreenContext(
            fovDeg = fovDeg,
            aspect = aspect,
            distM = distM,
            stereoActive = stereoActive,
            sourceFormat = sourceFormat,
            contentPhiDeg = contentPhiDeg,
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
        screenCurved: Boolean = this.screenCurved,
        screenRadiusM: Float = this.screenRadiusM,
        screenPitchDeg: Float? = this.screenPitchDeg,
        belowTopOffsetDeg: Float = this.belowTopOffsetDeg,
        screenNearSaved: Boolean? = this.screenNearSaved,
    ) {
        val prevMetrics = computeLayoutMetrics()
        val wasUsingPreviewClock = usingPreviewClock
        val f = fovDeg.coerceIn(12.0f, 110.0f)
        val a = aspect.coerceIn(0.5f, 4.0f)
        val d = distM.coerceIn(ScreenReadout.DIST_MIN_M, ScreenReadout.DIST_MAX_M)
        val pitchChanged = screenPitchDeg != this.screenPitchDeg
        val geomChanged = f != this.screenFovDeg || a != this.screenAspect || d != this.screenDistM
            || cylinderSupported != this.cylinderSupported || roomOn != this.roomOn
            || abs(roomMaxWidthDeg - this.roomMaxWidthDeg) > 0.25f
            || abs(screenCenterElevDeg - this.screenCenterElevDeg) > 0.1f
            || screenCurved != this.screenCurved
            || abs(screenRadiusM - this.screenRadiusM) > 0.01f
            || pitchChanged
            || abs(belowTopOffsetDeg - this.belowTopOffsetDeg) > 0.05f
            || screenNearSaved != this.screenNearSaved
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
        this.screenCurved = screenCurved
        this.screenRadiusM = screenRadiusM
        this.screenPitchDeg = screenPitchDeg
        this.belowTopOffsetDeg = belowTopOffsetDeg
        this.screenNearSaved = screenNearSaved
        this.stereoActive = stereoActive
        this.sourceFormat = sourceFormat
        this.contentPhiDeg = contentPhiDeg.coerceIn(0.0f, DanmakuDepthMath.MAX_NEAR_PHI_DEG)
        reconcileActiveItemsForLayoutChange(prevMetrics, computeLayoutMetrics())
        if (geomChanged && previewActive) {
            removeActiveMatching { it.isPreview }
            previewActive = false
            previewSessionActive = false
        }
        if (wasUsingPreviewClock != usingPreviewClock) {
            pendingClockReset = true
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
        val prevMetrics = computeLayoutMetrics()
        val wasUsingPreviewClock = usingPreviewClock
        this.settings = next
        nativeResolvedLayout?.let { nl ->
            if (nl.liveDrag || nl.matches(next)) {
                recordAdoptedNativeLayout(nl)
            }
        }
        dirtySnapshot = true

        // B8 (§6.13): When danmaku is OFF, neither live items nor preview may show.
        if (!next.on) {
            clearActiveItems()
            waitQueue.clear()
            pendingScroll.clear()
            previewActive = false
            previewSessionActive = false
            lowRealCountSinceWallMs = Long.MIN_VALUE
            highRealCountSinceWallMs = Long.MIN_VALUE
            if (wasUsingPreviewClock) {
                pendingClockReset = true
            }
            return
        }

        if (next.blockMask != prev.blockMask) {
            removeActiveMatching { !it.isPreview && next.isBlocked(it.mode, it.colorRgb) }
            pendingScroll.removeAll { next.isBlocked(it.mode, it.colorRgb) }
        }

        val zoneChanged = next.position != prev.position
            || abs(next.overhangDeg - prev.overhangDeg) > 0.05f
            || abs(next.gapDeg - prev.gapDeg) > 0.05f
            || next.rows != prev.rows
            || next.area != prev.area
            || next.sizeTier != prev.sizeTier
            || next.speed != prev.speed
            || next.surroundManual != prev.surroundManual
        if (zoneChanged) {
            if (previewActive) {
                removeActiveMatching { it.isPreview }
                previewActive = false
            }
            previewSessionActive = false
            if (next.position != prev.position) {
                // Switching placement re-maps Y coordinates cleanly (native runs 200 ms fade-out first)
                removeActiveMatching { !it.isPreview }
            } else {
                reconcileActiveItemsForLayoutChange(prevMetrics, computeLayoutMetrics())
            }
            if (wasUsingPreviewClock != usingPreviewClock) {
                pendingClockReset = true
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
        val wasUsingPreviewClock = usingPreviewClock
        advanceTimelineClock()
        if (previewActive) {
            val oldClock = if (wasUsingPreviewClock) previewTimelineMs else timelineRealMs
            val newClock = if (isPaused) previewTimelineMs else timelineRealMs
            for (i in active.indices) {
                val item = active[i]
                if (!item.isPreview) continue
                if (item.mode == DanmakuMode.SCROLL && item.velNormPerSec < 0f) {
                    active[i] = item.copy(
                        xStartNorm = item.xNormAt(oldClock),
                        spawnRealMs = newClock,
                    )
                } else {
                    active[i] = item.copy(spawnRealMs = newClock)
                }
            }
            pendingClockReset = true
        }
        this.paused = isPaused
        dirtySnapshot = true
    }

    fun setScrubbing(isScrubbing: Boolean) {
        if (this.scrubbing == isScrubbing) return
        val wasUsingPreviewClock = usingPreviewClock
        this.scrubbing = isScrubbing
        if (isScrubbing) {
            clearActiveItems()
            waitQueue.clear()
            pendingScroll.clear()
            previewActive = false
            previewSessionActive = false
            lowRealCountSinceWallMs = Long.MIN_VALUE
            highRealCountSinceWallMs = Long.MIN_VALUE
            if (wasUsingPreviewClock) {
                pendingClockReset = true
            }
        }
        dirtySnapshot = true
    }

    /**
     * Controls §6.13 moving preview when Danmaku tab is open or when adjusting Float / Layer
     * on the 3D tab. Strictly suppressed whenever danmaku is turned OFF (§6.13, B8).
     */
    @JvmOverloads
    fun setPreviewRequested(requested: Boolean, allowWhenDanmakuOff: Boolean = false) {
        @Suppress("UNUSED_PARAMETER") val ignored = allowWhenDanmakuOff
        if (this.previewRequested == requested) return
        val wasUsingPreviewClock = usingPreviewClock
        this.previewRequested = requested
        lowRealCountSinceWallMs = Long.MIN_VALUE
        highRealCountSinceWallMs = Long.MIN_VALUE
        if (!requested) {
            previewSessionActive = false
            if (previewActive) {
                removeActiveMatching { it.isPreview }
                previewActive = false
                if (wasUsingPreviewClock != usingPreviewClock) {
                    pendingClockReset = true
                }
                dirtySnapshot = true
            }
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
        pendingScroll.clear()
        emittedItemIds.clear()
        consumedThroughMediaMs = Long.MIN_VALUE
        scrollWatermarkMs = Long.MIN_VALUE
        previewActive = false
        previewSessionActive = false
        lowRealCountSinceWallMs = Long.MIN_VALUE
        highRealCountSinceWallMs = Long.MIN_VALUE
        lastMediaMs = pos
        seekOriginMediaMs = pos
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
        pendingScroll.clear()
        scheduled.clear()
        scheduledIds.clear()
        emittedItemIds.clear()
        loadedWindowIndices.clear()
        scheduledCursor = 0
        fixedCursor = 0
        consumedThroughMediaMs = Long.MIN_VALUE
        scrollWatermarkMs = Long.MIN_VALUE
        lastPrunedWindow = Int.MIN_VALUE
        atlas.clear()
        nativeResolvedLayout = null
        lastAdoptedNativePos = null
        lastAdoptedNativeRows = 0
        lastAdoptedAutoSurroundRows = 0
        val startPos = startMediaMs.coerceAtLeast(0L)
        lastMediaMs = startPos
        seekOriginMediaMs = startPos
        mediaCursorReady = false
        previewActive = false
        previewSessionActive = false
        lowRealCountSinceWallMs = Long.MIN_VALUE
        highRealCountSinceWallMs = Long.MIN_VALUE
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
        val wasUsingPreviewClock = usingPreviewClock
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

        // B8 (§6.13): When danmaku is OFF or scrubbing, neither live items nor preview may appear.
        if (!settings.on || scrubbing) {
            if (active.isNotEmpty()) {
                clearActiveItems()
                dirtySnapshot = true
            }
            pendingScroll.clear()
            previewActive = false
            previewSessionActive = false
            lowRealCountSinceWallMs = Long.MIN_VALUE
            highRealCountSinceWallMs = Long.MIN_VALUE
            if (wasUsingPreviewClock != usingPreviewClock) {
                pendingClockReset = true
            }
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
            seekOriginMediaMs = mediaPos
            scrollWatermarkMs = Long.MIN_VALUE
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

        // 1. Reap expired real items AND wrap moving preview items seamlessly around right edge
        val previewClockMs = if (paused) previewTimelineMs else timelineRealMs
        if (!paused) {
            val it = active.iterator()
            while (it.hasNext()) {
                val item = it.next()
                if (!item.isPreview && item.isExpiredAt(timelineRealMs)) {
                    item.atlasSlot?.let(::releaseSlot)
                    it.remove()
                    dirtySnapshot = true
                }
            }
        }
        if (previewActive) {
            // S2: When wrapping a scrolling preview item, never wrap into a lane occupied by a real
            // scrolling comment; evict the preview from that lane instead.
            var i = active.size - 1
            while (i >= 0) {
                val item = active[i]
                if (item.isPreview && item.mode == DanmakuMode.SCROLL && item.velNormPerSec < 0f) {
                    val exitTail = -0.04f - 0.5f * item.wNorm * (1.0f / metrics.laneCompression - 1.0f)
                    if (item.tailNormAt(previewClockMs) < exitTail) {
                        if (isLaneOccupiedByReal(DanmakuMode.SCROLL, item.trackIndex)) {
                            item.atlasSlot?.let(::releaseSlot)
                            active.removeAt(i)
                            dirtySnapshot = true
                        } else {
                            // Reuse already-rasterized atlas slot and wrap back to right overhang seamlessly!
                            active[i] = item.copy(
                                spawnRealMs = previewClockMs,
                                xStartNorm = scrollEntryXNorm(metrics, item.wNorm) + 0.02f,
                            )
                            dirtySnapshot = true
                        }
                    }
                }
                i--
            }
            previewActive = active.any { it.isPreview }
        }

        // 2. Collect due real items when playing & danmaku ON (B1: per-layer lead = (e / v_band) * playbackSpeed,
        //    post-seek items in [seekOrigin, seekOrigin + lead] delayed to depart cleanly at raw.timeMs from x = 1.0).
        val spawnBudget = maxNewSpawns.coerceAtLeast(0)
        val depthBands = computeCurrentDepthBands()
        val layered = depthBands.appliedSpreadPct > 0.1f
        if (!paused && settings.on) {
            if (scheduledCursor < scheduled.size && scheduled[scheduledCursor].timeMs < lastMediaMs - 50L) {
                val anchor = max(lastMediaMs, scrollWatermarkMs)
                scheduledCursor = cursorForAnchor(anchor, exclusiveIfConsumed = true)
            }
            if (fixedCursor < scheduled.size && scheduled[fixedCursor].timeMs < lastMediaMs - 50L) {
                fixedCursor = cursorForAnchor(lastMediaMs, exclusiveIfConsumed = true)
            }

            val leadFar = scrollLeadMs(metrics, DanmakuLayerBand.FAR, layered)
            val leadMid = scrollLeadMs(metrics, DanmakuLayerBand.MID, layered)
            val leadNear = scrollLeadMs(metrics, DanmakuLayerBand.NEAR, layered)
            val maxLeadMs = max(leadFar, max(leadMid, leadNear))

            // 2a. Scan upcoming scrolling items up to maxLeadMs into pendingScroll
            val scrollLimitMs = mediaPos + maxLeadMs
            while (scheduledCursor < scheduled.size && scheduled[scheduledCursor].timeMs <= scrollLimitMs) {
                val raw = scheduled[scheduledCursor++]
                if (raw.mode != DanmakuMode.SCROLL) continue
                if (!emittedItemIds.add(raw.id)) continue
                if (!settings.isBlocked(raw.mode, raw.colorRgb)) {
                    pendingScroll.add(raw)
                }
            }
            if (scrollLimitMs > scrollWatermarkMs) {
                scrollWatermarkMs = scrollLimitMs
            }

            // 2b. Top / bottom fixed items appear centered on picture at their exact timeMs.
            //     At 1 effective SURROUND row, fixed comments are skipped so scrolling row 0
            //     never runs over a centered fixed comment on the lone row.
            val skipFixedOnSingleRowSurround =
                metrics.effectivePos == DanmakuPosition.SURROUND && metrics.scrollTrackCount <= 1
            while (fixedCursor < scheduled.size && scheduled[fixedCursor].timeMs <= mediaPos) {
                val raw = scheduled[fixedCursor++]
                if (raw.mode == DanmakuMode.SCROLL) continue
                if (!emittedItemIds.add(raw.id)) continue
                if (skipFixedOnSingleRowSurround) continue
                if (!settings.isBlocked(raw.mode, raw.colorRgb)) {
                    waitQueue.addLast(WaitingItem(raw, timelineRealMs))
                }
            }

            lastMediaMs = mediaPos
            consumedThroughMediaMs = mediaPos

            // 2c. Dispatch pendingScroll items strictly when a track of a due depth band is free
            if (pendingScroll.isNotEmpty()) {
                var hasFarTrack = false
                var hasMidTrack = false
                var hasNearTrack = false
                for (t in 0 until metrics.scrollTrackCount) {
                    when (DanmakuLayerBand.forScrollTrack(t)) {
                        DanmakuLayerBand.FAR -> hasFarTrack = true
                        DanmakuLayerBand.MID -> hasMidTrack = true
                        DanmakuLayerBand.NEAR -> hasNearTrack = true
                    }
                }
                fun departMs(rawTimeMs: Long, lead: Long): Long =
                    if (rawTimeMs < seekOriginMediaMs + lead) rawTimeMs else rawTimeMs - lead

                val stillPending = ArrayList<DanmakuRawItem>(pendingScroll.size)
                for (raw in pendingScroll) {
                    if (settings.isBlocked(raw.mode, raw.colorRgb)) continue
                    val depFar = departMs(raw.timeMs, leadFar)
                    val depMid = departMs(raw.timeMs, leadMid)
                    val depNear = departMs(raw.timeMs, leadNear)
                    val dueFar = hasFarTrack && mediaPos >= depFar
                    val dueMid = hasMidTrack && mediaPos >= depMid
                    val dueNear = hasNearTrack && mediaPos >= depNear

                    var latestDep = Long.MIN_VALUE
                    if (hasFarTrack) latestDep = max(latestDep, depFar)
                    if (hasMidTrack) latestDep = max(latestDep, depMid)
                    if (hasNearTrack) latestDep = max(latestDep, depNear)
                    if (latestDep == Long.MIN_VALUE) latestDep = raw.timeMs

                    if (!dueFar && !dueMid && !dueNear) {
                        stillPending.add(raw)
                        continue
                    }

                    val forcedTrack = findFreeScrollTrackForBands(metrics, dueFar, dueMid, dueNear)
                    if (forcedTrack >= 0 && newlySpawned.size < spawnBudget) {
                        val placed = tryPlaceItem(raw, metrics, depthBands, forcedTrack)
                        if (placed != null) {
                            // S2: Evict any preview item in the lane claimed by this real comment.
                            evictPreviewInLane(placed.mode, placed.trackIndex)
                            active.add(placed)
                            newlySpawned.add(placed)
                            dirtySnapshot = true
                            continue
                        }
                    }

                    if (mediaPos >= latestDep) {
                        waitQueue.addLast(WaitingItem(raw, timelineRealMs))
                    } else {
                        stillPending.add(raw)
                    }
                }
                pendingScroll.clear()
                pendingScroll.addAll(stillPending)
            }

            // 3. Drain wait queue (drop items waiting > 1,000 ms real time; throttle to spawnBudget)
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
                    // S2: Evict any preview item in the lane claimed by this real comment (incl. TOP track 0).
                    evictPreviewInLane(placed.mode, placed.trackIndex)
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

        // 4. A1 + B8 + S2 + S3 (§6.13): Moving preview when danmaku ON & preview requested.
        //    - While paused: enter immediately into unoccupied lanes (preserving frozen real items).
        //    - While playing: 1 s hysteresis around liveRealCount == 2 (enter after < 2 continuously
        //      for >= 1 s; leave after >= 2 continuously for >= 1 s, or per-lane via S2 eviction).
        //    - Never respawn or re-rasterize preview items that are already alive in their lane.
        val liveRealCount = active.count { !it.isPreview }
        if (!settings.on || !previewRequested) {
            lowRealCountSinceWallMs = Long.MIN_VALUE
            highRealCountSinceWallMs = Long.MIN_VALUE
            previewSessionActive = false
            if (previewActive) {
                removeActiveMatching { it.isPreview }
                previewActive = false
                dirtySnapshot = true
            }
        } else if (paused) {
            lowRealCountSinceWallMs = Long.MIN_VALUE
            highRealCountSinceWallMs = Long.MIN_VALUE
            if (spawnBudget >= 3) {
                spawnPreviewItems(metrics, depthBands, newlySpawned)
            }
        } else if (liveRealCount < 2) {
            highRealCountSinceWallMs = Long.MIN_VALUE
            if (lowRealCountSinceWallMs == Long.MIN_VALUE) {
                lowRealCountSinceWallMs = nowWall
            }
            if ((nowWall - lowRealCountSinceWallMs) >= PREVIEW_HYSTERESIS_MS && spawnBudget >= 3) {
                spawnPreviewItems(metrics, depthBands, newlySpawned)
            }
        } else {
            lowRealCountSinceWallMs = Long.MIN_VALUE
            if (highRealCountSinceWallMs == Long.MIN_VALUE) {
                highRealCountSinceWallMs = nowWall
            }
            if ((previewActive || previewSessionActive)
                && (nowWall - highRealCountSinceWallMs) >= PREVIEW_HYSTERESIS_MS
            ) {
                if (previewActive) {
                    removeActiveMatching { it.isPreview }
                    previewActive = false
                    dirtySnapshot = true
                }
                previewSessionActive = false
            }
        }

        if (wasUsingPreviewClock != usingPreviewClock) {
            pendingClockReset = true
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
        val freezeReal = usingPreviewClock
        var count = 0
        for (i in 0 until active.size) {
            if (count >= maxItems) break
            val it = active[i]
            if (!it.rasterized) continue
            val slot = it.atlasSlot ?: continue
            val base = count * XrShared.DANMAKU_INSTANCE_FLOATS
            if (freezeReal && !it.isPreview) {
                out[base + 0] = it.xNormAt(timelineRealMs)
                out[base + 4] = 0.0f
                out[base + 13] = previewTimelineMs / 1000.0f
                out[base + 14] = 0.0f
            } else {
                out[base + 0] = it.xStartNorm
                out[base + 4] = it.velNormPerSec
                out[base + 13] = it.spawnRealMs / 1000.0f
                out[base + 14] = if (it.durationRealMs > 0L) it.durationRealMs / 1000.0f else 0.0f
            }
            out[base + 1] = it.yNormInArea
            out[base + 2] = it.wNorm
            out[base + 3] = it.hNormInArea
            out[base + 5] = slot.u0
            out[base + 6] = slot.v0
            out[base + 7] = slot.du
            out[base + 8] = slot.dv
            out[base + 9] = ((it.colorRgb ushr 16) and 0xFF) / 255.0f
            out[base + 10] = ((it.colorRgb ushr 8) and 0xFF) / 255.0f
            out[base + 11] = (it.colorRgb and 0xFF) / 255.0f
            out[base + 12] = 1.0f
            out[base + 15] = it.fadeMs / 1000.0f
            val modeCode = when (it.mode) {
                DanmakuMode.SCROLL -> XrShared.DANMAKU_MODE_SCROLL
                DanmakuMode.TOP -> XrShared.DANMAKU_MODE_TOP
                DanmakuMode.BOTTOM -> XrShared.DANMAKU_MODE_BOTTOM
            }
            out[base + 16] = (modeCode or (it.layerBand.nativeCode shl 8) or ((it.trackIndex and 0xFF) shl 16)).toFloat()
            out[base + 17] = it.fixedPhiDeg
            out[base + 18] = slot.slotIndex.toFloat()
            out[base + 19] = slot.generation.toFloat()
            count++
        }
        return count
    }

    fun computeCurrentDepthBands(): DanmakuDepthBands {
        val effContent = DanmakuDepthMath.resolveContentPhi(stereoActive, sourceFormat, contentPhiDeg)
        return DanmakuDepthMath.computeDepthBands(
            effContent, settings, screenDistM,
            nativeResolvedLayout?.screenNear ?: DanmakuDepthMath.surroundNearStart(screenNearSaved, screenDistM),
        )
    }

    private fun tryPlaceItem(
        raw: DanmakuRawItem,
        m: TrackLayoutMetrics,
        depthBands: DanmakuDepthBands,
        forcedTrackIdx: Int = -1,
    ): ActiveDanmakuItem? {
        val liveRealCount = active.count { !it.isPreview }
        if (liveRealCount >= m.maxOnScreen) return null

        val trackIdx = if (forcedTrackIdx >= 0) {
            forcedTrackIdx
        } else {
            when (raw.mode) {
                DanmakuMode.SCROLL -> findFreeScrollTrack(m)
                DanmakuMode.TOP -> findFreeTopTrack(m)
                DanmakuMode.BOTTOM -> findFreeBottomTrack(m)
            }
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
        val paddedHeightDeg = m.zoneHeightDeg + DanmakuDepthMath.ZONE_TEX_MARGIN_DEG * m.stripScale
        val hNormInArea = (itemHeightDeg / paddedHeightDeg).coerceIn(0.02f, 0.96f)
        val yNormInArea = computeRowYNorm(raw.mode, trackIdx, m, itemHeightDeg, hNormInArea)

        return if (raw.mode == DanmakuMode.SCROLL) {
            val speedDeg = bandSpeedDegPerSec(m, band, layered)
            val velNormPerSec = -(speedDeg / m.zoneWidthDeg)
            val totalTravelNorm = scrollTravelNorm(m, wNorm)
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
                xStartNorm = scrollEntryXNorm(m, wNorm),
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
        val texMarginDeg = DanmakuDepthMath.ZONE_TEX_MARGIN_DEG * m.stripScale
        val topMarginDeg = texMarginDeg * 0.5f
        val padDeg = 0.25f * m.stripScale
        val paddedHeightDeg = m.zoneHeightDeg + texMarginDeg
        val yDeg = topMarginDeg + when (mode) {
            DanmakuMode.BOTTOM -> {
                val rowFromBottom = trackIdx + 1
                m.zoneHeightDeg - padDeg - rowFromBottom * m.pitchDeg + centerOffset
            }
            else -> {
                padDeg + trackIdx * m.pitchDeg + centerOffset
            }
        }
        return (yDeg / paddedHeightDeg).coerceIn(0.0f, max(0.0f, 1.0f - hNormInArea))
    }

    private fun findFreeScrollTrackForBands(
        m: TrackLayoutMetrics,
        allowFar: Boolean,
        allowMid: Boolean,
        allowNear: Boolean,
    ): Int {
        for (track in 0 until m.scrollTrackCount) {
            val band = DanmakuLayerBand.forScrollTrack(track)
            val allowed = when (band) {
                DanmakuLayerBand.FAR -> allowFar
                DanmakuLayerBand.MID -> allowMid
                DanmakuLayerBand.NEAR -> allowNear
            }
            if (!allowed) continue
            var free = true
            for (it in active) {
                if (!it.isPreview && it.mode == DanmakuMode.SCROLL && it.trackIndex == track) {
                    if (it.tailNormAt(timelineRealMs) > scrollMaxPrevTailNorm(m, it.wNorm)) {
                        free = false
                        break
                    }
                }
            }
            if (free) return track
        }
        return -1
    }

    private fun findFreeScrollTrack(m: TrackLayoutMetrics): Int =
        findFreeScrollTrackForBands(m, allowFar = true, allowMid = true, allowNear = true)

    private fun findFreeTopTrack(m: TrackLayoutMetrics): Int {
        val maxTopRows = when (m.effectivePos) {
            DanmakuPosition.ABOVE, DanmakuPosition.BELOW -> ceil(m.scrollTrackCount / 2.0).toInt().coerceAtLeast(1)
            DanmakuPosition.SURROUND -> if (m.scrollTrackCount <= 1) 0 else 1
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

    private fun isLaneOccupiedByReal(mode: DanmakuMode, trackIndex: Int): Boolean =
        active.any { !it.isPreview && it.mode == mode && it.trackIndex == trackIndex }

    private fun isLaneOccupiedByPreview(mode: DanmakuMode, trackIndex: Int): Boolean =
        active.any { it.isPreview && it.mode == mode && it.trackIndex == trackIndex }

    private fun evictPreviewInLane(mode: DanmakuMode, trackIndex: Int) {
        var removed = false
        val it = active.iterator()
        while (it.hasNext()) {
            val item = it.next()
            if (item.isPreview && item.mode == mode && item.trackIndex == trackIndex) {
                item.atlasSlot?.let(::releaseSlot)
                it.remove()
                removed = true
            }
        }
        if (removed) {
            previewActive = active.any { item -> item.isPreview }
            dirtySnapshot = true
        }
    }

    private fun findFreePreviewScrollTrack(m: TrackLayoutMetrics, band: DanmakuLayerBand): Int {
        for (track in 0 until m.scrollTrackCount) {
            if (DanmakuLayerBand.forScrollTrack(track) == band
                && !isLaneOccupiedByPreview(DanmakuMode.SCROLL, track)
                && !isLaneOccupiedByReal(DanmakuMode.SCROLL, track)
            ) {
                return track
            }
        }
        return -1
    }

    /**
     * §6.13 Moving preview: spawns scrolling preview comments drifting smoothly right-to-left across
     * the active zone (even while paused or when the video has no danmaku source), plus a centered
     * top-fixed golden preview line so width, rows, gap, float, and depth spread are all visible live.
     * S2 + S3 + T2: Never spawns into a lane occupied by a real comment, never respawns or
     * re-rasterizes preview items already alive in their band/lane, picks the first free lane of
     * each depth band in busy scenes, and flies newly (re)spawned freed-lane previews in from x=1.0.
     */
    private fun spawnPreviewItems(
        m: TrackLayoutMetrics,
        depthBands: DanmakuDepthBands,
        newlySpawned: MutableList<ActiveDanmakuItem>,
    ) {
        val isStrip = m.effectivePos == DanmakuPosition.ABOVE || m.effectivePos == DanmakuPosition.BELOW ||
            m.effectivePos == DanmakuPosition.SURROUND
        val scrollSlots = if (isStrip) m.scrollTrackCount.coerceIn(1, 5) else PREVIEW_BANDS.size
        val layered = depthBands.appliedSpreadPct > 0.1f
        val paddedHeightDeg = m.zoneHeightDeg + DanmakuDepthMath.ZONE_TEX_MARGIN_DEG * m.stripScale
        val spawnClockMs = if (paused) previewTimelineMs else timelineRealMs
        val flyInFromRight = previewSessionActive
        var spawnedAny = false

        for (i in 0 until scrollSlots) {
            val trackIdx: Int
            val band: DanmakuLayerBand
            if (isStrip) {
                trackIdx = i
                if (isLaneOccupiedByPreview(DanmakuMode.SCROLL, trackIdx)
                    || isLaneOccupiedByReal(DanmakuMode.SCROLL, trackIdx)
                ) {
                    continue
                }
                band = DanmakuLayerBand.forScrollTrack(trackIdx)
            } else {
                band = PREVIEW_BANDS[i]
                if (active.any { it.isPreview && it.mode == DanmakuMode.SCROLL && it.layerBand == band }) {
                    continue
                }
                trackIdx = findFreePreviewScrollTrack(m, band)
                if (trackIdx < 0) {
                    continue
                }
            }
            val fontScale = if (layered) band.fontScale() else 1.0f
            val effFontDeg = m.fontDeg * fontScale
            val (txt, widthDeg) = DanmakuDepthMath.fitToMaxWidthDeg(
                previewScrollLabels[i % previewScrollLabels.size], effFontDeg, m.screenFovDeg * MAX_WIDTH_FRAC, measurer,
            )
            val (patchW, patchH) = estimateAtlasPatchPx(widthDeg, effFontDeg, m)
            val slot = atlas.allocate(patchW, patchH) ?: continue
            val wNorm = (widthDeg / m.zoneWidthDeg).coerceIn(0.04f, 0.85f)
            val itemHeightDeg = m.pitchDeg * fontScale
            val hNormInArea = (itemHeightDeg / paddedHeightDeg).coerceIn(0.02f, 0.96f)
            val yNormInArea = computeRowYNorm(DanmakuMode.SCROLL, trackIdx, m, itemHeightDeg, hNormInArea)
            // §6.13: Preview moves at each depth band's real speed (even while video is paused)
            val speedDeg = bandSpeedDegPerSec(m, band, layered)
            val velNormPerSec = -(speedDeg / m.zoneWidthDeg)
            val xNorm = if (flyInFromRight) {
                scrollEntryXNorm(m, wNorm)
            } else {
                PREVIEW_SCROLL_X_STARTS[i % PREVIEW_SCROLL_X_STARTS.size].coerceIn(0.06f, max(0.06f, 0.92f - wNorm))
            }

            val item = ActiveDanmakuItem(
                runtimeId = nextRuntimeId++,
                displayText = txt,
                colorRgb = PREVIEW_SCROLL_COLORS[i % PREVIEW_SCROLL_COLORS.size],
                mode = DanmakuMode.SCROLL,
                trackIndex = trackIdx,
                layerBand = band,
                fixedPhiDeg = depthBands.phiFor(band),
                spawnRealMs = spawnClockMs,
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
        if (m.scrollTrackCount >= 2 && previewStrings.topLabel.isNotBlank()
            && !isLaneOccupiedByPreview(DanmakuMode.TOP, 0)
            && !isLaneOccupiedByReal(DanmakuMode.TOP, 0)
        ) {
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
                val hNormInArea = (itemHeightDeg / paddedHeightDeg).coerceIn(0.02f, 0.96f)
                val yNormInArea = computeRowYNorm(DanmakuMode.TOP, 0, m, itemHeightDeg, hNormInArea)
                val item = ActiveDanmakuItem(
                    runtimeId = nextRuntimeId++,
                    displayText = txt,
                    colorRgb = 0xFFD86B,
                    mode = DanmakuMode.TOP,
                    trackIndex = 0,
                    layerBand = band,
                    fixedPhiDeg = depthBands.phiFor(band),
                    spawnRealMs = spawnClockMs,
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

        previewActive = active.any { it.isPreview }
        if (spawnedAny) {
            previewSessionActive = true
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
        fixedCursor = cursorForAnchor(anchorMs, exclusiveIfConsumed)
        // B12: When a loaded window is replaced (e.g., toggling mergeDuplicates), never re-emit
        // scroll comments inside the early-departure window [mediaPos, scrollWatermarkMs] that
        // were already scanned or placed on screen.
        scheduledCursor = if (exclusiveIfConsumed && scrollWatermarkMs > anchorMs) {
            upperBoundTime(scrollWatermarkMs)
        } else {
            fixedCursor
        }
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
        const val MAX_LIVE_WAIT_QUEUE = 120
        const val SEEK_BACKWARD_GUARD_MS = 1_500L
        const val SEEK_FORWARD_GUARD_MS = 1_500L
        const val PREVIEW_HYSTERESIS_MS = 1_000L
        private const val MAX_STEP_DT_MS = 250L
        private val PREVIEW_SCROLL_COLORS = intArrayOf(0xFFFFFF, 0x7FD7FF, 0x8FE3B0, 0xFFFFFF, 0xFFD86B)
        private val PREVIEW_SCROLL_X_STARTS = floatArrayOf(0.18f, 0.56f, 0.34f, 0.72f, 0.12f)
        private val PREVIEW_BANDS = arrayOf(DanmakuLayerBand.FAR, DanmakuLayerBand.MID, DanmakuLayerBand.NEAR)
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
    val effectivePos: DanmakuPosition = DanmakuPosition.ABOVE,
    val texW: Int = XrShared.DANMAKU_TEX_W,
    val texH: Int = XrShared.DANMAKU_TEX_H,
    val zoneLayout: DanmakuZoneLayout? = null,
    val stripScale: Float = 1.0f,
    /** SURROUND worst-case band-angle per world-azimuth rate (native `overlaySurroundLaneCompression`); 1 elsewhere. */
    val laneCompression: Float = 1.0f,
)
