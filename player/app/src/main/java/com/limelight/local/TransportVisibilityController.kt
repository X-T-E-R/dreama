package com.limelight.local

/**
 * Pure monotonic-clock visibility state machine for local VR playback HUD surfaces:
 * - Flat `TransportBar` (and immersive fallback `TransportBar` when dock swapchain fails)
 * - Explicitly opened / pinned settings `PanelDock`
 * - Temporarily summoned VR180/360 `TransportDock`
 *
 * Enforces HUD auto-hide invariants:
 * - Startup debut, explicit wake, hidden blank tap, bottom discovery band (`v >= 0.78f`), or
 *   temporary immersive dock summon displays for [AUTO_HIDE_MS] (1400 ms).
 * - While flat bar is hidden, upper-canvas (`v < 0.78f`) pointer tremor/motion never wakes it.
 * - Hovering actual `TransportBar` geometry (`onBarHotZone`) or scrubbing keeps it alive;
 *   leaving the hot zone (or pointer leaving the screen / releasing scrub off-bar) hides after
 *   [HOVER_EXIT_HIDE_MS] (1200 ms) without mid-canvas motion extending the timer.
 * - Short blank-canvas tap while visible immediately dismisses (`0 ms`) and suppresses
 *   re-wake while the ray stays in place; while user-paused, explicit dismiss stays hidden
 *   until the next real wake or play/pause transition (buffering is never user-paused).
 * - Explicitly opened settings panels never auto-close on the 1400 ms timer; only temporary
 *   immersive Dock summons auto-fold (via real `closePalette()` callback) when unused.
 */
class TransportVisibilityController @JvmOverloads constructor(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    enum class BarState {
        HIDDEN,
        TIMED,
        HOVER_OR_SCRUB,
    }

    enum class BlankTapOutcome {
        WAKE_BAR,
        HIDE_BAR,
        SUMMON_TEMP_DOCK,
        FOLD_TEMP_DOCK,
        NO_OP,
    }

    private var barState: BarState = BarState.HIDDEN
    private var barHideAtMs: Long = 0L
    private var pointerOnScreen: Boolean = false
    private var pointerOnBar: Boolean = false
    private var pointerInBottomBand: Boolean = false
    private var barScrubbing: Boolean = false
    private var suppressedAfterBlankTap: Boolean = false
    private var userDismissedWhilePaused: Boolean = false

    // Temporary immersive Dock (summoned via blank trigger / phone wake in VR180/360)
    private var tempDockActive: Boolean = false
    private var tempDockHovered: Boolean = false
    private var tempDockScrubbing: Boolean = false
    private var tempDockHideAtMs: Long = 0L

    // Track explicit panel open state so flat bar doesn't fight an open panel
    private var explicitPanelOpen: Boolean = false

    fun currentBarState(): BarState = barState

    fun isPointerOnBar(): Boolean = pointerOnBar

    fun isTempDockActive(): Boolean = tempDockActive

    fun isExplicitPanelOpen(): Boolean = explicitPanelOpen

    fun isSuppressedAfterBlankTap(): Boolean = suppressedAfterBlankTap

    fun isUserDismissedWhilePaused(): Boolean = userDismissedWhilePaused

    /** Called on fresh playback start (initial ready or episode switch). */
    @JvmOverloads
    fun onStartupDebut(nowMs: Long = clockMs()) {
        userDismissedWhilePaused = false
        suppressedAfterBlankTap = false
        barState = if (pointerOnBar || barScrubbing) BarState.HOVER_OR_SCRUB else BarState.TIMED
        barHideAtMs = nowMs + AUTO_HIDE_MS
    }

    /**
     * Explicit idempotent wake (e.g. phone `:9978` `WakeHud` or native summon).
     * Never toggles off if already visible.
     */
    @JvmOverloads
    fun onExplicitWake(immersiveDock: Boolean, nowMs: Long = clockMs()) {
        userDismissedWhilePaused = false
        suppressedAfterBlankTap = false
        if (immersiveDock) {
            if (!explicitPanelOpen) {
                tempDockActive = true
                tempDockHideAtMs = nowMs + AUTO_HIDE_MS
            }
            return
        }
        barState = if (pointerOnBar || barScrubbing) BarState.HOVER_OR_SCRUB else BarState.TIMED
        barHideAtMs = nowMs + AUTO_HIDE_MS
    }

    /**
     * Handles a pointer frame while `IN_HIT != 0` on the flat canvas.
     * [onBarHotZone] must reflect actual `TransportBar.texX(u, v)` hit geometry (aspect/yield/scale).
     */
    @JvmOverloads
    fun onFlatPointerMove(
        u: Float,
        v: Float,
        onBarHotZone: Boolean,
        nowMs: Long = clockMs(),
    ) {
        val inBottomBand = v >= BOTTOM_DISCOVERY_V
        val wasOnBar = pointerOnBar
        pointerOnScreen = true
        pointerOnBar = onBarHotZone
        pointerInBottomBand = inBottomBand

        if (suppressedAfterBlankTap) {
            // Stay suppressed while resting at the dismiss spot; re-arm only once ray leaves bottom band.
            if (!inBottomBand && !onBarHotZone) {
                suppressedAfterBlankTap = false
            } else {
                return
            }
        }

        when (barState) {
            BarState.HIDDEN -> {
                if (onBarHotZone) {
                    userDismissedWhilePaused = false
                    barState = BarState.HOVER_OR_SCRUB
                    barHideAtMs = 0L
                } else if (inBottomBand) {
                    userDismissedWhilePaused = false
                    barState = BarState.TIMED
                    barHideAtMs = nowMs + AUTO_HIDE_MS
                }
                // Upper-canvas (v < 0.78f) tremor/movement while hidden MUST NOT wake the bar.
            }
            BarState.TIMED -> {
                if (onBarHotZone || barScrubbing) {
                    barState = BarState.HOVER_OR_SCRUB
                    barHideAtMs = 0L
                } else if (nowMs >= barHideAtMs) {
                    barState = BarState.HIDDEN
                    barHideAtMs = 0L
                }
                // Moving across mid-canvas while TIMED never extends barHideAtMs.
            }
            BarState.HOVER_OR_SCRUB -> {
                if (!onBarHotZone && !barScrubbing && wasOnBar) {
                    barState = BarState.TIMED
                    barHideAtMs = nowMs + HOVER_EXIT_HIDE_MS
                }
            }
        }
    }

    /**
     * Fired when `IN_HIT` transitions from hit to miss (`1 -> 0`) or tracking is lost.
     * Immediately invalidates cached UV hover so the bar cannot stay stuck open off-screen.
     */
    @JvmOverloads
    fun onFlatPointerLeave(nowMs: Long = clockMs()) {
        val wasHovering = pointerOnBar || barState == BarState.HOVER_OR_SCRUB
        pointerOnScreen = false
        pointerOnBar = false
        pointerInBottomBand = false
        suppressedAfterBlankTap = false
        if (wasHovering && !barScrubbing && barState == BarState.HOVER_OR_SCRUB) {
            barState = BarState.TIMED
            barHideAtMs = nowMs + HOVER_EXIT_HIDE_MS
        }
    }

    @JvmOverloads
    fun onBarScrubStart(nowMs: Long = clockMs()) {
        barScrubbing = true
        userDismissedWhilePaused = false
        suppressedAfterBlankTap = false
        barState = BarState.HOVER_OR_SCRUB
        barHideAtMs = 0L
    }

    @JvmOverloads
    fun onBarScrubEnd(stillOnBarHotZone: Boolean, nowMs: Long = clockMs()) {
        barScrubbing = false
        pointerOnBar = stillOnBarHotZone
        if (stillOnBarHotZone) {
            barState = BarState.HOVER_OR_SCRUB
            barHideAtMs = 0L
        } else {
            barState = BarState.TIMED
            barHideAtMs = nowMs + HOVER_EXIT_HIDE_MS
        }
    }

    @JvmOverloads
    fun onBarControlClicked(stillOnBarHotZone: Boolean, nowMs: Long = clockMs()) {
        userDismissedWhilePaused = false
        suppressedAfterBlankTap = false
        pointerOnBar = stillOnBarHotZone
        if (stillOnBarHotZone || barScrubbing) {
            barState = BarState.HOVER_OR_SCRUB
            barHideAtMs = 0L
        } else {
            barState = BarState.TIMED
            barHideAtMs = nowMs + HOVER_EXIT_HIDE_MS
        }
    }

    /**
     * Dedicated play/pause toggle (A/X button, bar Play button, phone TogglePlay).
     * Never misclassified as pointer movement: pausing shows bar by default, resuming arms 1400 ms hide.
     */
    @JvmOverloads
    fun onPlayPauseChanged(nowPlaying: Boolean, nowMs: Long = clockMs()) {
        userDismissedWhilePaused = false
        suppressedAfterBlankTap = false
        if (nowPlaying) {
            if (barState != BarState.HIDDEN || !pointerOnBar) {
                barState = if (pointerOnBar || barScrubbing) BarState.HOVER_OR_SCRUB else BarState.TIMED
                barHideAtMs = nowMs + AUTO_HIDE_MS
            }
        } else {
            // User paused: bar stays visible via isUserPaused unless explicitly dismissed later.
            if (barState == BarState.HIDDEN) {
                barState = BarState.TIMED
                barHideAtMs = nowMs + AUTO_HIDE_MS
            }
        }
    }

    /**
     * Blank-canvas short tap toggle (0 ms immediate hide when visible, 1400 ms wake when hidden).
     * Caller MUST swallow the tap without toggling play/pause or seeking.
     */
    @JvmOverloads
    fun onBlankCanvasShortTap(
        immersiveDock: Boolean,
        isUserPaused: Boolean,
        isErrored: Boolean,
        nowMs: Long = clockMs(),
    ): BlankTapOutcome {
        if (isErrored) {
            return BlankTapOutcome.NO_OP
        }
        if (immersiveDock) {
            return if (tempDockActive) {
                tempDockActive = false
                tempDockHovered = false
                tempDockScrubbing = false
                tempDockHideAtMs = 0L
                BlankTapOutcome.FOLD_TEMP_DOCK
            } else if (!explicitPanelOpen) {
                tempDockActive = true
                tempDockHovered = false
                tempDockHideAtMs = nowMs + AUTO_HIDE_MS
                BlankTapOutcome.SUMMON_TEMP_DOCK
            } else {
                // Explicitly opened settings panel obeys panel owner, not accidental blank tap.
                BlankTapOutcome.NO_OP
            }
        }
        val shown = isBarVisible(
            nowMs = nowMs,
            isUserPaused = isUserPaused,
            isErrored = false,
            isSuppressed = false,
            immersiveDock = false,
        )
        return if (shown) {
            barState = BarState.HIDDEN
            barHideAtMs = 0L
            pointerOnBar = false
            suppressedAfterBlankTap = true
            if (isUserPaused) {
                userDismissedWhilePaused = true
            }
            BlankTapOutcome.HIDE_BAR
        } else {
            userDismissedWhilePaused = false
            suppressedAfterBlankTap = false
            barState = BarState.TIMED
            barHideAtMs = nowMs + AUTO_HIDE_MS
            BlankTapOutcome.WAKE_BAR
        }
    }

    /** Called when user explicitly opens the settings panel (e.g. Bar「调整」, Menu button, Quality row). */
    fun onExplicitPanelOpened() {
        explicitPanelOpen = true
        tempDockActive = false
        tempDockHideAtMs = 0L
    }

    /** Called when user interacts with settings controls inside a temporarily summoned immersive panel. */
    fun onPanelSettingsInteracted() {
        if (tempDockActive) {
            tempDockActive = false
            tempDockHideAtMs = 0L
            explicitPanelOpen = true
        }
    }

    /** Called when the native palette+dock closes (clearing dock hover/capture cleanly). */
    @JvmOverloads
    fun onPanelClosed(nowMs: Long = clockMs()) {
        val wasOpen = explicitPanelOpen || tempDockActive
        explicitPanelOpen = false
        tempDockActive = false
        tempDockHovered = false
        tempDockScrubbing = false
        tempDockHideAtMs = 0L
        if (wasOpen && barState == BarState.HOVER_OR_SCRUB && !pointerOnBar && !barScrubbing) {
            barState = BarState.TIMED
            barHideAtMs = nowMs + HOVER_EXIT_HIDE_MS
        }
    }

    /** Updates hover/scrub state for the palette Dock (pixel-space hit test, independent of flat canvas `v`). */
    @JvmOverloads
    fun onDockPointerState(
        hoveredOnDockOrPalette: Boolean,
        scrubbingDock: Boolean,
        nowMs: Long = clockMs(),
    ) {
        val wasEngaged = tempDockHovered || tempDockScrubbing
        tempDockHovered = hoveredOnDockOrPalette
        tempDockScrubbing = scrubbingDock
        if (!tempDockActive) return
        if (hoveredOnDockOrPalette || scrubbingDock) {
            tempDockHideAtMs = 0L
        } else if (wasEngaged) {
            tempDockHideAtMs = nowMs + HOVER_EXIT_HIDE_MS
        } else if (tempDockHideAtMs == 0L) {
            tempDockHideAtMs = nowMs + AUTO_HIDE_MS
        }
    }

    @JvmOverloads
    fun onDockButtonPressed(nowMs: Long = clockMs()) {
        if (tempDockActive && !tempDockHovered && !tempDockScrubbing) {
            tempDockHideAtMs = nowMs + HOVER_EXIT_HIDE_MS
        }
    }

    /**
     * Evaluates whether the flat (or fallback) `TransportBar` should be visible at [nowMs].
     *
     * Note: [isUserPaused] MUST be `true` only for genuine user pause (`!playWhenReady && state != ENDED`),
     * never for buffering while `playWhenReady == true`.
     */
    @JvmOverloads
    fun isBarVisible(
        nowMs: Long = clockMs(),
        isUserPaused: Boolean,
        isErrored: Boolean,
        isSuppressed: Boolean,
        immersiveDock: Boolean,
    ): Boolean {
        if (isErrored) {
            return true
        }
        if (isSuppressed) {
            return false
        }
        if (immersiveDock) {
            return false
        }
        if (barScrubbing) {
            return true
        }
        if (isUserPaused && !userDismissedWhilePaused) {
            return true
        }
        return when (barState) {
            BarState.HIDDEN -> false
            BarState.HOVER_OR_SCRUB -> true
            BarState.TIMED -> {
                if (nowMs < barHideAtMs) {
                    true
                } else {
                    barState = BarState.HIDDEN
                    barHideAtMs = 0L
                    false
                }
            }
        }
    }

    /**
     * Evaluates whether a temporarily summoned VR180/360 Dock should be folded right now.
     * Explicitly opened settings panels, error overlays, hovered/scrubbed docks, or pinned panels
     * never auto-fold.
     */
    @JvmOverloads
    fun shouldAutoFoldTempDock(
        nowMs: Long = clockMs(),
        isErrored: Boolean,
        isPinnedByUser: Boolean = false,
        isModalOpen: Boolean = false,
    ): Boolean {
        if (!tempDockActive || explicitPanelOpen || isErrored || isPinnedByUser || isModalOpen) {
            return false
        }
        if (tempDockHovered || tempDockScrubbing) {
            return false
        }
        if (tempDockHideAtMs > 0L && nowMs >= tempDockHideAtMs) {
            tempDockActive = false
            tempDockHideAtMs = 0L
            return true
        }
        return false
    }

    /**
     * Exact delay in ms until the next scheduled HUD visibility transition (bar hide or temp-dock
     * fold), or `-1L` when no timed transition is pending.
     */
    @JvmOverloads
    fun nextExpiryDelayMs(
        nowMs: Long = clockMs(),
        isUserPaused: Boolean,
        isErrored: Boolean,
        isSuppressed: Boolean,
        immersiveDock: Boolean,
    ): Long {
        if (isErrored) return -1L
        var minDelay = Long.MAX_VALUE
        if (!immersiveDock && !isSuppressed && !barScrubbing
            && !(isUserPaused && !userDismissedWhilePaused)
            && barState == BarState.TIMED && barHideAtMs > 0L
        ) {
            minDelay = minOf(minDelay, (barHideAtMs - nowMs).coerceAtLeast(1L))
        }
        if (tempDockActive && !explicitPanelOpen && !tempDockHovered && !tempDockScrubbing && tempDockHideAtMs > 0L) {
            minDelay = minOf(minDelay, (tempDockHideAtMs - nowMs).coerceAtLeast(1L))
        }
        return if (minDelay == Long.MAX_VALUE) -1L else minDelay
    }

    fun resetForNewItem() {
        barState = BarState.HIDDEN
        barHideAtMs = 0L
        pointerOnBar = false
        pointerInBottomBand = false
        barScrubbing = false
        suppressedAfterBlankTap = false
        userDismissedWhilePaused = false
        tempDockActive = false
        tempDockHovered = false
        tempDockScrubbing = false
        tempDockHideAtMs = 0L
    }

    companion object {
        const val AUTO_HIDE_MS = 1_400L
        const val HOVER_EXIT_HIDE_MS = 1_200L
        const val BOTTOM_DISCOVERY_V = 0.78f
    }
}
