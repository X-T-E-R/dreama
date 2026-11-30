package com.limelight.local

import com.limelight.binding.video.XrShared
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Where a point on the dock (the bar's controls over the palette's top edge while the picture
 * is round the viewer) lands: the palette's points above its edge, the three buttons, the track
 * native takes as a drag, and the error card's two pills.
 */
class TransportDockTest {

    private val btnCy = (XrShared.DOCK_BTN_Y0 + XrShared.DOCK_BTN_Y1) / 2f
    private fun btnCx(x: Int) = x + XrShared.DOCK_BTN_W / 2f
    private val errCy = (XrShared.DOCK_ERR_Y0 + XrShared.DOCK_ERR_Y1) / 2f

    @Test
    fun aDockPointIsThePalettesAboveItsTopEdge() {
        assertTrue(TransportDock.isPalettePoint(500f, -1f))
        assertTrue(TransportDock.isPalettePoint(500f, -XrShared.DOCK_TEX_H.toFloat()))
        assertFalse("on the palette's face", TransportDock.isPalettePoint(500f, 0f))
        assertFalse(TransportDock.isPalettePoint(500f, 300f))
        assertFalse("above the dock", TransportDock.isPalettePoint(500f, -XrShared.DOCK_TEX_H - 1f))
        assertFalse("no hover (-1, -1)", TransportDock.isPalettePoint(-1f, -1f))
        assertFalse(TransportDock.isPalettePoint(Float.NaN, -10f))
        assertEquals(0f, TransportDock.dockY(-XrShared.DOCK_TEX_H.toFloat()), 0f)
        assertEquals(XrShared.DOCK_TEX_H - 1f, TransportDock.dockY(-1f), 0f)
    }

    @Test
    fun aPointGoesAcrossAsOneWord() {
        val p = TransportDock.packPoint(512.25f, -0.5f)
        assertEquals(512.25f, TransportDock.pointX(p), 0f)
        assertEquals(-0.5f, TransportDock.pointY(p), 0f)
        val q = TransportDock.packPoint(-3f, 95.75f)
        assertEquals(-3f, TransportDock.pointX(q), 0f)
        assertEquals(95.75f, TransportDock.pointY(q), 0f)
        assertTrue(TransportDock.pointX(TransportDock.NO_POINT).isNaN())
        assertTrue(TransportDock.pointY(TransportDock.NO_POINT).isNaN())
        // Off the dock as hotAt reads it
        assertEquals(TransportDock.HOT_NONE, TransportDock.hotAt(
            TransportDock.pointX(TransportDock.NO_POINT), TransportDock.pointY(TransportDock.NO_POINT),
            false, false))
    }

    @Test
    fun theThreeButtons() {
        assertEquals(TransportDock.HOT_PLAY, TransportDock.buttonAt(btnCx(XrShared.DOCK_PLAY_X), btnCy))
        assertEquals(TransportDock.HOT_BACK, TransportDock.buttonAt(btnCx(XrShared.DOCK_BACK_X), btnCy))
        assertEquals(TransportDock.HOT_FWD, TransportDock.buttonAt(btnCx(XrShared.DOCK_FWD_X), btnCy))
        // A little slack round each, none between them past it
        assertEquals(TransportDock.HOT_PLAY, TransportDock.buttonAt(XrShared.DOCK_PLAY_X - 6f, btnCy))
        assertEquals(TransportDock.HOT_NONE, TransportDock.buttonAt(XrShared.DOCK_PLAY_X - 12f, btnCy))
        assertEquals(TransportDock.HOT_NONE, TransportDock.buttonAt(btnCx(XrShared.DOCK_PLAY_X), XrShared.DOCK_BTN_Y1 + 20f))
        // The title and the time to their right are none
        assertEquals(TransportDock.HOT_NONE, TransportDock.buttonAt(700f, btnCy))
        assertEquals(TransportDock.HOT_NONE, TransportDock.buttonAt(Float.NaN, btnCy))
    }

    @Test
    fun theTrackIsWhereNativeTakesADrag() {
        val y = XrShared.DOCK_TRACK_Y.toFloat()
        assertTrue(TransportDock.onTrackBand(XrShared.DOCK_TRACK_X0.toFloat(), y))
        assertTrue(TransportDock.onTrackBand(XrShared.DOCK_TRACK_X1 + 20f, y))
        assertFalse(TransportDock.onTrackBand(XrShared.DOCK_TRACK_X1 + 30f, y))
        assertTrue(TransportDock.onTrackBand(500f, XrShared.DOCK_TRACK_BAND_Y0.toFloat()))
        assertFalse(TransportDock.onTrackBand(500f, XrShared.DOCK_TRACK_BAND_Y0 - 1f))
        assertFalse("the buttons are not the track", TransportDock.onTrackBand(btnCx(XrShared.DOCK_PLAY_X), btnCy))
        // Along it 0..1, held at its ends
        assertEquals(0f, TransportDock.scrubFraction(XrShared.DOCK_TRACK_X0.toFloat()), 0f)
        assertEquals(1f, TransportDock.scrubFraction(XrShared.DOCK_TRACK_X1.toFloat()), 0f)
        assertEquals(0.5f, TransportDock.scrubFraction((XrShared.DOCK_TRACK_X0 + XrShared.DOCK_TRACK_X1) / 2f), 1e-6f)
        assertEquals(0f, TransportDock.scrubFraction(0f), 0f)
        assertEquals(1f, TransportDock.scrubFraction(XrShared.DOCK_TEX_W.toFloat()), 0f)
        assertTrue(TransportDock.scrubFraction(Float.NaN).isNaN())
    }

    @Test
    fun theErrorCardsPills() {
        val retryX = (XrShared.DOCK_ERR_RETRY_X0 + XrShared.DOCK_ERR_RETRY_X1) / 2f
        val backX = (XrShared.DOCK_ERR_BACK_X0 + XrShared.DOCK_ERR_BACK_X1) / 2f
        assertTrue(TransportDock.onErrorRetry(retryX, errCy))
        assertFalse(TransportDock.onErrorRetry(backX, errCy))
        assertTrue(TransportDock.onErrorBack(backX, errCy, true))
        assertFalse(TransportDock.onErrorBack(retryX, errCy, true))
        // With no retry 返回 is the row's width
        assertTrue(TransportDock.onErrorBack(retryX, errCy, false))
        assertFalse(TransportDock.onErrorBack(backX, btnCy, false))
        // What is hot
        assertEquals(TransportDock.HOT_RETRY, TransportDock.hotAt(retryX, errCy, true, true))
        assertEquals(TransportDock.HOT_ERR_BACK, TransportDock.hotAt(retryX, errCy, true, false))
        assertEquals(TransportDock.HOT_ERR_BACK, TransportDock.hotAt(backX, errCy, true, true))
        // An error has no buttons or track
        assertEquals(TransportDock.HOT_NONE, TransportDock.hotAt(btnCx(XrShared.DOCK_PLAY_X), btnCy, true, true))
        // Playing, the same points are the controls'
        assertEquals(TransportDock.HOT_PLAY, TransportDock.hotAt(btnCx(XrShared.DOCK_PLAY_X), btnCy, false, false))
        assertEquals(TransportDock.HOT_TRACK, TransportDock.hotAt(500f, XrShared.DOCK_TRACK_Y.toFloat(), false, false))
        assertEquals(TransportDock.HOT_NONE, TransportDock.hotAt(Float.NaN, Float.NaN, false, false))
    }

    @Test
    fun flatBarAndPaletteDockScrubSync() {
        val durationMs = 120_000L
        val playerPosMs = 30_000L

        // Idle: neither scrubbing -> NaN scrub fraction and player position passes through
        assertTrue(TransportDock.effectiveScrubFraction(false, Float.NaN, false, Float.NaN).isNaN())
        assertEquals(
            playerPosMs,
            TransportDock.effectivePositionMs(playerPosMs, durationMs, false, Float.NaN, false, Float.NaN)
        )

        // Scrubbing the flat screen-attached bar drives the palette dock's live scrub indicator
        assertEquals(0.75f, TransportDock.effectiveScrubFraction(false, Float.NaN, true, 0.75f), 1e-6f)
        assertEquals(
            90_000L,
            TransportDock.effectivePositionMs(playerPosMs, durationMs, false, Float.NaN, true, 0.75f)
        )

        // Scrubbing the palette dock drives the flat screen-attached bar's live position too
        assertEquals(0.40f, TransportDock.effectiveScrubFraction(true, 0.40f, false, Float.NaN), 1e-6f)
        assertEquals(
            48_000L,
            TransportDock.effectivePositionMs(playerPosMs, durationMs, true, 0.40f, false, Float.NaN)
        )

        // Out-of-range scrub fractions clamp to [0, 1]; zero duration falls back to playerPosMs
        assertEquals(0f, TransportDock.effectiveScrubFraction(true, -0.2f, false, Float.NaN), 0f)
        assertEquals(1f, TransportDock.effectiveScrubFraction(false, Float.NaN, true, 1.5f), 0f)
        assertEquals(
            playerPosMs,
            TransportDock.effectivePositionMs(playerPosMs, 0L, true, 0.5f, false, Float.NaN)
        )
    }

    @Test
    fun barPressCancelsActiveDockScrubNotifiesBridgeAndSwallowsDockRelease() {
        val events = mutableListOf<String>()
        val listener = object : TransportScrubCoordinator.Listener {
            override fun onScrubStart() { events += "start" }
            override fun onScrubCommitSeek(targetMs: Long) { events += "seek:$targetMs" }
            override fun onScrubEnd(commitTargetMs: Long?) { events += "end:$commitTargetMs" }
        }
        val coord = TransportScrubCoordinator()
        val durMs = 100_000L

        // 1. Start dock scrub
        coord.onDockPressStart()
        coord.startDockScrub(0.25f, listener)
        assertTrue(coord.isDockScrubbing)
        assertFalse(coord.isBarScrubbing)
        assertEquals(listOf("start"), events)

        // 2. TransportBar press cancels dock scrub -> bridge gets onScrubEnd(null) BEFORE onScrubStart()
        coord.onBarPressStart()
        coord.startBarScrub(0.60f, listener)
        assertFalse(coord.isDockScrubbing)
        assertTrue(coord.isBarScrubbing)
        assertEquals(0.60f, coord.effectiveFraction(), 1e-6f)
        assertEquals(listOf("start", "end:null", "start"), events)

        // 3. Cancelled dock scrub releases -> swallowed cleanly (no seek, no click/toggle, no extra onScrubEnd)
        val dockRel = coord.releaseDock(0.30f, durMs, true, listener)
        assertEquals(TransportScrubCoordinator.ReleaseAction.SWALLOW_CANCELLED, dockRel)
        assertTrue(coord.isBarScrubbing)
        assertEquals(listOf("start", "end:null", "start"), events)

        // 4. Active bar scrub releases -> commits seek and ends bar scrub
        val barRel = coord.releaseBar(0.75f, durMs, true, listener)
        assertEquals(TransportScrubCoordinator.ReleaseAction.END_SCRUB, barRel)
        assertFalse(coord.isAnyScrubbing)
        assertEquals(listOf("start", "end:null", "start", "seek:75000", "end:75000"), events)

        // 5. Subsequent normal bar click without scrub passes through
        assertEquals(
            TransportScrubCoordinator.ReleaseAction.PASS_THROUGH,
            coord.releaseBar(Float.NaN, durMs, true, listener)
        )
    }

    @Test
    fun dockPressCancelsActiveBarScrubNotifiesBridgeAndSwallowsBarRelease() {
        val events = mutableListOf<String>()
        val listener = object : TransportScrubCoordinator.Listener {
            override fun onScrubStart() { events += "start" }
            override fun onScrubCommitSeek(targetMs: Long) { events += "seek:$targetMs" }
            override fun onScrubEnd(commitTargetMs: Long?) { events += "end:$commitTargetMs" }
        }
        val coord = TransportScrubCoordinator()
        val durMs = 200_000L

        // 1. Start bar scrub
        coord.onBarPressStart()
        coord.startBarScrub(0.20f, listener)
        assertTrue(coord.isBarScrubbing)
        assertFalse(coord.isDockScrubbing)
        assertEquals(listOf("start"), events)

        // 2. Dock press cancels bar scrub -> bridge gets onScrubEnd(null) BEFORE onScrubStart()
        coord.onDockPressStart()
        coord.startDockScrub(0.50f, listener)
        assertFalse(coord.isBarScrubbing)
        assertTrue(coord.isDockScrubbing)
        assertEquals(0.50f, coord.effectiveFraction(), 1e-6f)
        assertEquals(listOf("start", "end:null", "start"), events)

        // 3. Cancelled bar scrub releases (even over play/track/button) -> swallowed cleanly
        //    (early return in onVrButton: NO click, NO seek, NO play/pause toggle)
        val barRel = coord.releaseBar(0.80f, durMs, true, listener)
        assertEquals(TransportScrubCoordinator.ReleaseAction.SWALLOW_CANCELLED, barRel)
        assertTrue(coord.isDockScrubbing)
        assertEquals(listOf("start", "end:null", "start"), events)

        // 4. Active dock scrub releases -> commits seek and ends dock scrub
        val dockRel = coord.releaseDock(0.45f, durMs, true, listener)
        assertEquals(TransportScrubCoordinator.ReleaseAction.END_SCRUB, dockRel)
        assertFalse(coord.isAnyScrubbing)
        assertEquals(listOf("start", "end:null", "start", "seek:90000", "end:90000"), events)

        // 5. Subsequent normal bar tap passes through (cancelled latch was consumed once)
        assertEquals(
            TransportScrubCoordinator.ReleaseAction.PASS_THROUGH,
            coord.releaseBar(Float.NaN, durMs, true, listener)
        )
    }

    @Test
    fun freshPressClearsStaleCancelledLatchAndUnseekableEndNotifiesNull() {
        val events = mutableListOf<String>()
        val listener = object : TransportScrubCoordinator.Listener {
            override fun onScrubStart() { events += "start" }
            override fun onScrubCommitSeek(targetMs: Long) { events += "seek:$targetMs" }
            override fun onScrubEnd(commitTargetMs: Long?) { events += "end:$commitTargetMs" }
        }
        val coord = TransportScrubCoordinator()

        // Bar scrub cancelled by dock press, then suppose bar release was lost before a fresh tap
        coord.onBarPressStart()
        coord.startBarScrub(0.30f, listener)
        coord.onDockPressStart()
        coord.startDockScrub(0.40f, listener)
        coord.releaseDock(0.40f, 100_000L, false, listener) // unseekable -> onScrubEnd(null)
        assertEquals(listOf("start", "end:null", "start", "end:null"), events)

        // Fresh bar press clears stale cancelled latch so its release is a normal click
        coord.onBarPressStart()
        assertEquals(
            TransportScrubCoordinator.ReleaseAction.PASS_THROUGH,
            coord.releaseBar(Float.NaN, 100_000L, true, listener)
        )
    }
}
