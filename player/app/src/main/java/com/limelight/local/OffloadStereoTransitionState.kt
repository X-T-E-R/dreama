package com.limelight.local

/**
 * Atomic stereo/size transition state machine between local playback and remote GPU Full-SBS
 * (`3840x1080`) offload streams.
 *
 * Enforces PictureHold invariants:
 * 1. `STEREO_SRC_SBS` for offload is ONLY allowed when [shouldApplyOffloadSbs] is true (a remote
 *    Full-SBS frame is genuinely on the SurfaceTexture), never while a 2D stream is still displayed.
 * 2. Incoming video dimensions during a pending 2D <-> remote transition are deferred until both
 *    the matching generation's readiness/size signal and `onRenderedFirstFrame` are latched
 *    (dual-signal latch: whichever arrives second triggers commit so an early first-frame before
 *    `STATE_READY` never stalls, while a stale queued 2D callback never falsely flips SBS).
 * 3. Remote -> remote transitions (seek / reconnect) also track per-generation dual-signal latches
 *    ([isExpectedOffloadGenConfirmed]) so an active SBS layout from the old generation is never
 *    mistaken for confirmed first-frame arrival of the new seek generation.
 * 4. Every failure, timeout, cancel, or teardown releases startup hold via [abortEnteringOffload]
 *    or [resetImmediate].
 */
class OffloadStereoTransitionState {
    companion object {
        const val OFFLOAD_MEDIA_ID_PREFIX = "remote_offload:"

        /** Mirrors `androidx.media3.common.Player.STATE_READY` without pulling ExoPlayer into pure logic. */
        const val PLAYER_STATE_READY = 3

        @JvmStatic
        fun offloadMediaId(gen: Long): String = "$OFFLOAD_MEDIA_ID_PREFIX$gen"

        @JvmStatic
        fun isOffloadMediaId(mediaId: String?): Boolean =
            mediaId != null && mediaId.startsWith(OFFLOAD_MEDIA_ID_PREFIX)

        @JvmStatic
        fun parseOffloadMediaGen(mediaId: String?): Long {
            if (mediaId == null || !mediaId.startsWith(OFFLOAD_MEDIA_ID_PREFIX)) return -1L
            return mediaId.substring(OFFLOAD_MEDIA_ID_PREFIX.length).toLongOrNull() ?: -1L
        }
    }

    enum class Phase {
        LOCAL,
        CONNECTING_OFFLOAD,
        AWAITING_OFFLOAD_FIRST_FRAME,
        OFFLOAD_ACTIVE,
        AWAITING_LOCAL_FIRST_FRAME,
    }

    enum class CommitAction {
        NONE,
        COMMITTED_TO_OFFLOAD_SBS,
        COMMITTED_TO_LOCAL,
    }

    data class CommitResult(
        val action: CommitAction,
        val deferredWidth: Int,
        val deferredHeight: Int,
        val releaseStartupHold: Boolean,
    ) {
        companion object {
            @JvmField
            val NO_OP = CommitResult(CommitAction.NONE, 0, 0, false)
        }
    }

    @Volatile
    private var phase: Phase = Phase.LOCAL

    @Volatile
    private var startupHold: Boolean = false

    private var expectedOffloadMediaId: String? = null
    private var offloadStreamSizeSeen: Boolean = false
    private var offloadFirstFrameSeen: Boolean = false
    private var offloadStreamPreparedConfirmed: Boolean = false
    private var expectedOffloadGenConfirmed: Boolean = false

    private var localStreamReadySeen: Boolean = false
    private var pendingLocalFirstFrameOnReady: Boolean = false
    private var deferredWidth: Int = 0
    private var deferredHeight: Int = 0

    @Synchronized
    fun currentPhase(): Phase = phase

    /** True ONLY when a remote Full-SBS frame is currently on the SurfaceTexture. */
    @Synchronized
    fun isOffloadFrameActive(): Boolean =
        phase == Phase.OFFLOAD_ACTIVE || phase == Phase.AWAITING_LOCAL_FIRST_FRAME

    /** True ONLY when the renderer may sample the SurfaceTexture as remote Full-SBS. */
    @Synchronized
    fun shouldApplyOffloadSbs(): Boolean = isOffloadFrameActive()

    /** True when a remote offload stream is connecting, switching, or actively framing. */
    @Synchronized
    fun isOffloadInProgressOrActive(): Boolean = phase != Phase.LOCAL

    @Synchronized
    fun isStartupHoldActive(): Boolean = startupHold

    /** True once the latest prepared remote generation has confirmed BOTH readiness/size AND first frame. */
    @Synchronized
    fun isExpectedOffloadGenConfirmed(): Boolean = expectedOffloadGenConfirmed

    @Synchronized
    fun expectedMediaId(): String? = expectedOffloadMediaId

    /** Holds video presentation when opening a new flat video whose preferred engine is remote. */
    @Synchronized
    fun armStartupHold() {
        startupHold = true
    }

    /** Clears startup hold (returns true if it was active). */
    @Synchronized
    fun clearStartupHold(): Boolean {
        val was = startupHold
        startupHold = false
        return was
    }

    /** Marks a remote HTTP start request as in flight. */
    @Synchronized
    fun beginConnectingOffload() {
        deferredWidth = 0
        deferredHeight = 0
        offloadStreamSizeSeen = false
        offloadFirstFrameSeen = false
        offloadStreamPreparedConfirmed = false
        expectedOffloadGenConfirmed = false
        localStreamReadySeen = false
        pendingLocalFirstFrameOnReady = false
        phase = when (phase) {
            Phase.OFFLOAD_ACTIVE, Phase.AWAITING_LOCAL_FIRST_FRAME -> Phase.OFFLOAD_ACTIVE
            Phase.AWAITING_OFFLOAD_FIRST_FRAME -> Phase.AWAITING_OFFLOAD_FIRST_FRAME
            Phase.LOCAL, Phase.CONNECTING_OFFLOAD -> Phase.CONNECTING_OFFLOAD
        }
    }

    /**
     * Called on the main thread right before preparing the remote offload `MediaItem`.
     * Resets dual-signal latches for [mediaId] so both initial enter AND remote->remote seek
     * track whether this exact generation has genuinely produced its first frame.
     */
    @Synchronized
    fun onOffloadMediaPrepared(mediaId: String) {
        expectedOffloadMediaId = mediaId
        offloadStreamSizeSeen = false
        offloadFirstFrameSeen = false
        offloadStreamPreparedConfirmed = false
        expectedOffloadGenConfirmed = false
        localStreamReadySeen = false
        pendingLocalFirstFrameOnReady = false
        deferredWidth = 0
        deferredHeight = 0
        phase = if (isOffloadFrameActive()) {
            Phase.OFFLOAD_ACTIVE
        } else {
            Phase.AWAITING_OFFLOAD_FIRST_FRAME
        }
    }

    /**
     * Called when returning from remote offload to the original stream (manual switch to local,
     * error fallback, or VR180/360 circuit-breaker). Keeps [shouldApplyOffloadSbs] true until the
     * original stream renders its first frame, or returns immediately to LOCAL if no remote frame
     * was ever rendered.
     */
    @Synchronized
    fun beginReturningToLocal(): Boolean {
        startupHold = false
        expectedOffloadMediaId = null
        offloadStreamSizeSeen = false
        offloadFirstFrameSeen = false
        offloadStreamPreparedConfirmed = false
        expectedOffloadGenConfirmed = false
        localStreamReadySeen = false
        pendingLocalFirstFrameOnReady = false
        deferredWidth = 0
        deferredHeight = 0
        return if (isOffloadFrameActive()) {
            phase = Phase.AWAITING_LOCAL_FIRST_FRAME
            true
        } else {
            phase = Phase.LOCAL
            false
        }
    }

    /**
     * Aborts an in-flight remote connect/start when no remote frame is on screen, returning any
     * deferred non-SBS dimensions that should be flushed to the local renderer.
     */
    @Synchronized
    fun abortEnteringOffload(): IntArray? {
        startupHold = false
        expectedOffloadMediaId = null
        offloadStreamSizeSeen = false
        offloadFirstFrameSeen = false
        offloadStreamPreparedConfirmed = false
        expectedOffloadGenConfirmed = false
        if (isOffloadFrameActive()) {
            return null
        }
        phase = Phase.LOCAL
        val w = deferredWidth
        val h = deferredHeight
        deferredWidth = 0
        deferredHeight = 0
        return if (w > 0 && h > 0 && w < h * 3) intArrayOf(w, h) else null
    }

    /** Hard reset (new item loaded, fatal fallback, activity teardown). */
    @Synchronized
    fun resetImmediate() {
        phase = Phase.LOCAL
        startupHold = false
        expectedOffloadMediaId = null
        offloadStreamSizeSeen = false
        offloadFirstFrameSeen = false
        offloadStreamPreparedConfirmed = false
        expectedOffloadGenConfirmed = false
        localStreamReadySeen = false
        pendingLocalFirstFrameOnReady = false
        deferredWidth = 0
        deferredHeight = 0
    }

    /**
     * Filters `onVideoSizeChanged` dimensions before forwarding to native `setSourceVideoSize`.
     * Returns true if the caller may dispatch `(width, height)` immediately; returns false when
     * deferred until the matching stream's first frame commits.
     */
    @Synchronized
    fun shouldDispatchVideoSizeNow(
        width: Int,
        height: Int,
        currentMediaId: String?,
        playbackState: Int,
    ): Boolean {
        if (width <= 0 || height <= 0) return false
        return when (phase) {
            Phase.AWAITING_OFFLOAD_FIRST_FRAME -> {
                if (currentMediaId == expectedOffloadMediaId &&
                    (playbackState == PLAYER_STATE_READY || width >= height * 2)
                ) {
                    deferredWidth = width
                    deferredHeight = height
                    offloadStreamSizeSeen = true
                    offloadStreamPreparedConfirmed = true
                }
                false
            }
            Phase.AWAITING_LOCAL_FIRST_FRAME -> {
                if (!isOffloadMediaId(currentMediaId)) {
                    deferredWidth = width
                    deferredHeight = height
                }
                false
            }
            Phase.CONNECTING_OFFLOAD -> {
                if (width >= height * 3) {
                    deferredWidth = width
                    deferredHeight = height
                    false
                } else {
                    true
                }
            }
            Phase.OFFLOAD_ACTIVE -> {
                if (currentMediaId == expectedOffloadMediaId &&
                    (playbackState == PLAYER_STATE_READY || width >= height * 2)
                ) {
                    offloadStreamSizeSeen = true
                    offloadStreamPreparedConfirmed = true
                    if (offloadFirstFrameSeen) {
                        expectedOffloadGenConfirmed = true
                    }
                }
                true
            }
            Phase.LOCAL -> true
        }
    }

    /**
     * Dual-signal latch on `STATE_READY`:
     * - For `AWAITING_OFFLOAD_FIRST_FRAME`: if `onRenderedFirstFrame` arrived before `STATE_READY`
     *   (or after matching SBS size), `STATE_READY` commits `COMMITTED_TO_OFFLOAD_SBS` immediately.
     * - For `OFFLOAD_ACTIVE` (remote->remote seek): latches readiness and confirms the generation
     *   once `offloadFirstFrameSeen` is also latched.
     * - For `AWAITING_LOCAL_FIRST_FRAME`: commits `COMMITTED_TO_LOCAL` if local first frame was
     *   latched one tick before `STATE_READY`.
     */
    @Synchronized
    fun onPlaybackStateChanged(playbackState: Int, currentMediaId: String?): CommitResult {
        if (playbackState != PLAYER_STATE_READY) {
            return CommitResult.NO_OP
        }
        return when (phase) {
            Phase.AWAITING_OFFLOAD_FIRST_FRAME -> {
                if (currentMediaId == expectedOffloadMediaId) {
                    offloadStreamPreparedConfirmed = true
                    if (offloadFirstFrameSeen && offloadStreamSizeSeen) {
                        return commitToOffloadLocked()
                    }
                }
                CommitResult.NO_OP
            }
            Phase.OFFLOAD_ACTIVE -> {
                if (currentMediaId == expectedOffloadMediaId) {
                    offloadStreamPreparedConfirmed = true
                    if (offloadFirstFrameSeen) {
                        expectedOffloadGenConfirmed = true
                    }
                }
                CommitResult.NO_OP
            }
            Phase.AWAITING_LOCAL_FIRST_FRAME -> {
                if (!isOffloadMediaId(currentMediaId)) {
                    localStreamReadySeen = true
                    if (pendingLocalFirstFrameOnReady) {
                        return commitToLocalLocked()
                    }
                }
                CommitResult.NO_OP
            }
            else -> CommitResult.NO_OP
        }
    }

    /**
     * Dual-signal latch on ExoPlayer `onRenderedFirstFrame()`.
     * - Rejects queued 2D callbacks during `AWAITING_OFFLOAD_FIRST_FRAME` while `STATE_BUFFERING`
     *   without confirmed SBS size, yet latches [offloadFirstFrameSeen] so that if this genuinely
     *   was an early remote first frame, the subsequent `STATE_READY` still commits cleanly.
     * - Tracks remote->remote seek generation confirmation under `OFFLOAD_ACTIVE`.
     * - Rejects stale remote callbacks during `AWAITING_LOCAL_FIRST_FRAME`.
     */
    @Synchronized
    fun onRenderedFirstFrame(currentMediaId: String?, playbackState: Int): CommitResult {
        return when (phase) {
            Phase.AWAITING_OFFLOAD_FIRST_FRAME -> {
                if (currentMediaId != expectedOffloadMediaId) {
                    return CommitResult.NO_OP
                }
                if (playbackState == PLAYER_STATE_READY) {
                    offloadStreamPreparedConfirmed = true
                }
                if (!offloadStreamSizeSeen && !offloadStreamPreparedConfirmed) {
                    // Latch first-frame-seen only after size or READY arrives — wait: if this is an
                    // early remote first frame arriving 1 tick before READY, latch it so STATE_READY
                    // can commit, while returning NO_OP right now so SBS never flips while BUFFERING.
                    offloadFirstFrameSeen = true
                    return CommitResult.NO_OP
                }
                commitToOffloadLocked()
            }
            Phase.OFFLOAD_ACTIVE -> {
                if (currentMediaId == expectedOffloadMediaId) {
                    offloadFirstFrameSeen = true
                    if (playbackState == PLAYER_STATE_READY || offloadStreamSizeSeen) {
                        offloadStreamPreparedConfirmed = true
                    }
                    if (offloadStreamPreparedConfirmed) {
                        expectedOffloadGenConfirmed = true
                    }
                }
                CommitResult.NO_OP
            }
            Phase.AWAITING_LOCAL_FIRST_FRAME -> {
                if (isOffloadMediaId(currentMediaId)) {
                    return CommitResult.NO_OP
                }
                val confirmedLocal = playbackState == PLAYER_STATE_READY ||
                    localStreamReadySeen ||
                    (deferredWidth > 0 && deferredWidth < deferredHeight * 2)
                if (!confirmedLocal) {
                    pendingLocalFirstFrameOnReady = true
                    return CommitResult.NO_OP
                }
                commitToLocalLocked()
            }
            else -> CommitResult.NO_OP
        }
    }

    private fun commitToOffloadLocked(): CommitResult {
        phase = Phase.OFFLOAD_ACTIVE
        offloadStreamSizeSeen = false
        offloadFirstFrameSeen = true
        offloadStreamPreparedConfirmed = true
        expectedOffloadGenConfirmed = true
        val w = deferredWidth
        val h = deferredHeight
        deferredWidth = 0
        deferredHeight = 0
        val releaseHold = startupHold
        startupHold = false
        return CommitResult(CommitAction.COMMITTED_TO_OFFLOAD_SBS, w, h, releaseHold)
    }

    private fun commitToLocalLocked(): CommitResult {
        phase = Phase.LOCAL
        localStreamReadySeen = false
        pendingLocalFirstFrameOnReady = false
        expectedOffloadGenConfirmed = false
        val w = deferredWidth
        val h = deferredHeight
        deferredWidth = 0
        deferredHeight = 0
        val releaseHold = startupHold
        startupHold = false
        return CommitResult(CommitAction.COMMITTED_TO_LOCAL, w, h, releaseHold)
    }
}
