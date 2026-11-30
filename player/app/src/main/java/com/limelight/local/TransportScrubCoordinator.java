package com.limelight.local;

/**
 * Coordinates mutually exclusive progress-bar scrubbing between the screen-attached
 * {@link TransportBar} and the palette-mounted {@link TransportDock} on the main thread.
 *
 * <p>When a scrub press on one surface cancels an active scrub on the other surface:
 * <ul>
 *   <li>{@link Listener#onScrubEnd(Long)} is invoked with {@code null} for the cancelled
 *       surface before {@link Listener#onScrubStart()} is invoked for the new scrub.</li>
 *   <li>The cancelled surface is latched so its eventual release returns
 *       {@link ReleaseAction#SWALLOW_CANCELLED} (early return: no click, seek, or toggle).</li>
 * </ul>
 */
final class TransportScrubCoordinator {

    interface Listener {
        void onScrubStart();

        /** Invoked immediately before {@link #onScrubEnd(Long)} when a scrub commits a seek. */
        void onScrubCommitSeek(long targetMs);

        /** {@code commitTargetMs == null} when the scrub is cancelled rather than committed. */
        void onScrubEnd(Long commitTargetMs);
    }

    enum ReleaseAction {
        /** Release belongs to a cancelled scrub — caller must return early (no click/seek/toggle). */
        SWALLOW_CANCELLED,
        /** An active scrub just ended (committed or cancelled via listener) — caller returns early. */
        END_SCRUB,
        /** No scrub was active or cancelled — caller handles a normal click/tap. */
        PASS_THROUGH
    }

    private boolean barScrubbing;
    private float barScrubFraction = Float.NaN;
    private boolean barScrubCancelled;

    private boolean dockScrubbing;
    private float dockScrubFraction = Float.NaN;
    private boolean dockScrubCancelled;

    boolean isBarScrubbing() {
        return barScrubbing;
    }

    boolean isDockScrubbing() {
        return dockScrubbing;
    }

    boolean isAnyScrubbing() {
        return barScrubbing || dockScrubbing;
    }

    float effectiveFraction() {
        return TransportDock.effectiveScrubFraction(
                dockScrubbing, dockScrubFraction, barScrubbing, barScrubFraction);
    }

    long effectivePositionMs(long positionMs, long durationMs) {
        return TransportDock.effectivePositionMs(
                positionMs, durationMs, dockScrubbing, dockScrubFraction,
                barScrubbing, barScrubFraction);
    }

    /** Clears any stale cancelled latch when a fresh bar press arrives. */
    void onBarPressStart() {
        barScrubCancelled = false;
    }

    /** Clears any stale cancelled latch when a fresh dock press arrives. */
    void onDockPressStart() {
        dockScrubCancelled = false;
    }

    /**
     * Begins scrubbing on {@link TransportBar}; if a {@link TransportDock} scrub is currently
     * active, cancels it first (notifying {@code listener.onScrubEnd(null)} and latching dock
     * release to swallow).
     */
    void startBarScrub(float fraction, Listener listener) {
        if (dockScrubbing) {
            dockScrubbing = false;
            dockScrubFraction = Float.NaN;
            dockScrubCancelled = true;
            if (listener != null) {
                listener.onScrubEnd(null);
            }
        }
        barScrubCancelled = false;
        barScrubbing = true;
        barScrubFraction = fraction;
        if (listener != null) {
            listener.onScrubStart();
        }
    }

    void updateBarScrub(float fraction) {
        if (barScrubbing && !Float.isNaN(fraction)) {
            barScrubFraction = fraction;
        }
    }

    /**
     * Handles {@link TransportBar} button release. If the bar scrub was cancelled by a dock
     * press, returns {@link ReleaseAction#SWALLOW_CANCELLED} so the caller returns early
     * without seeking, clicking, or toggling playback.
     */
    ReleaseAction releaseBar(float releaseFraction, long durationMs, boolean canCommit,
                             Listener listener) {
        if (barScrubCancelled) {
            barScrubCancelled = false;
            return ReleaseAction.SWALLOW_CANCELLED;
        }
        if (!barScrubbing) {
            return ReleaseAction.PASS_THROUGH;
        }
        float f = Float.isNaN(releaseFraction) ? barScrubFraction : releaseFraction;
        barScrubbing = false;
        barScrubFraction = Float.NaN;
        if (canCommit && !Float.isNaN(f) && durationMs > 0) {
            long targetMs = (long) (f * durationMs);
            if (listener != null) {
                listener.onScrubCommitSeek(targetMs);
                listener.onScrubEnd(targetMs);
            }
        } else if (listener != null) {
            listener.onScrubEnd(null);
        }
        return ReleaseAction.END_SCRUB;
    }

    /**
     * Begins scrubbing on {@link TransportDock}; if a {@link TransportBar} scrub is currently
     * active, cancels it first (notifying {@code listener.onScrubEnd(null)} and latching bar
     * release to swallow).
     */
    void startDockScrub(float fraction, Listener listener) {
        if (barScrubbing) {
            barScrubbing = false;
            barScrubFraction = Float.NaN;
            barScrubCancelled = true;
            if (listener != null) {
                listener.onScrubEnd(null);
            }
        }
        dockScrubCancelled = false;
        dockScrubbing = true;
        dockScrubFraction = fraction;
        if (listener != null) {
            listener.onScrubStart();
        }
    }

    void updateDockScrub(float fraction) {
        if (dockScrubbing && !Float.isNaN(fraction)) {
            dockScrubFraction = fraction;
        }
    }

    /**
     * Handles {@link TransportDock} track release. If the dock scrub was cancelled by a bar
     * press, returns {@link ReleaseAction#SWALLOW_CANCELLED} so the caller returns early
     * without seeking or notifying bridges again.
     */
    ReleaseAction releaseDock(float releaseFraction, long durationMs, boolean canCommit,
                              Listener listener) {
        if (dockScrubCancelled) {
            dockScrubCancelled = false;
            return ReleaseAction.SWALLOW_CANCELLED;
        }
        if (!dockScrubbing) {
            return ReleaseAction.PASS_THROUGH;
        }
        float f = Float.isNaN(releaseFraction) ? dockScrubFraction : releaseFraction;
        dockScrubbing = false;
        dockScrubFraction = Float.NaN;
        if (canCommit && !Float.isNaN(f) && durationMs > 0) {
            long targetMs = (long) (f * durationMs);
            if (listener != null) {
                listener.onScrubCommitSeek(targetMs);
                listener.onScrubEnd(targetMs);
            }
        } else if (listener != null) {
            listener.onScrubEnd(null);
        }
        return ReleaseAction.END_SCRUB;
    }
}
