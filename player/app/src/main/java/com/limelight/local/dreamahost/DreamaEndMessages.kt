package com.limelight.local.dreamahost

import java.util.Locale

/**
 * Why a Dreama Host session ended, as the user is told it. Each kind has one Chinese message in
 * strings_depth3d.xml (mapped in the app layer); [retriable] kinds reconnect by themselves first.
 */
enum class DreamaEndKind(val retriable: Boolean) {
    NORMAL(false),
    /** The Mac stopped capturing: no Screen Recording permission (or capture failed). */
    NO_SCREEN_RECORDING(false),
    ENCODE_FAILED(true),
    /** Another headset took over the stream. */
    REPLACED(false),
    MEDIA_TIMEOUT(true),
    VERSION_MISMATCH(false),
    NOT_PAIRED(false),
    /** A Mac this headset trusts said it is not paired (removed on the Mac): pair again on the headset. */
    HOST_FORGOT_HEADSET(false),
    IDENTITY_CHANGED(false),
    HOST_EXITING(false),
    TOO_MANY(false),
    PIN_WRONG(false),
    /** The headset rejected the Mac's reveal: cancel the pairing on the Mac, start again for a new PIN. */
    PAIR_UNVERIFIED(false),
    PAIR_TIMED_OUT(false),
    PAIR_BUSY(false),
    PAIR_REJECTED(false),
    PAIR_CANCELLED(false),
    /** PAIR_RESULT(5): the user has not opened pairing on the Mac. */
    PAIR_CLOSED(false),
    CONNECTION_FAILED(true),
    CONNECTION_LOST(true),
    TIMEOUT(true),
    PROTOCOL_ERROR(false),
    ;

    companion object {
        fun of(reason: EndReason): DreamaEndKind = when (reason) {
            EndReason.Local -> NORMAL
            is EndReason.HostStopped -> when (reason.stopReason) {
                StopReason.CAPTURE_FAILED -> NO_SCREEN_RECORDING
                StopReason.ENCODE_FAILED -> ENCODE_FAILED
                StopReason.REPLACED -> REPLACED
                StopReason.MEDIA_TIMEOUT -> MEDIA_TIMEOUT
                else -> NORMAL
            }
            is EndReason.HostBye -> when (reason.reason) {
                ByeReason.VERSION_MISMATCH -> VERSION_MISMATCH
                ByeReason.NOT_PAIRED -> NOT_PAIRED
                ByeReason.PROTOCOL_ERROR -> PROTOCOL_ERROR
                ByeReason.HOST_EXITING -> HOST_EXITING
                ByeReason.TOO_MANY_CONNECTIONS -> TOO_MANY
                else -> NORMAL
            }
            EndReason.IdentityChanged -> IDENTITY_CHANGED
            EndReason.HostForgotHeadset -> HOST_FORGOT_HEADSET
            EndReason.VersionMismatch -> VERSION_MISMATCH
            is EndReason.PairingFailed -> when (reason.outcome) {
                PairingOutcome.WrongPinOrInsecure -> PIN_WRONG
                PairingOutcome.HostVerificationFailed -> PAIR_UNVERIFIED
                PairingOutcome.TimedOut -> PAIR_TIMED_OUT
                is PairingOutcome.Busy -> PAIR_BUSY
                PairingOutcome.RejectedOnHost -> PAIR_REJECTED
                PairingOutcome.Cancelled -> PAIR_CANCELLED
                PairingOutcome.PairingClosed -> PAIR_CLOSED
                is PairingOutcome.ProtocolError -> PROTOCOL_ERROR
                is PairingOutcome.ConnectionLost -> CONNECTION_LOST
                is PairingOutcome.Success -> NORMAL
            }
            EndReason.MediaTimeout -> MEDIA_TIMEOUT
            is EndReason.Timeout -> TIMEOUT
            is EndReason.ConnectionFailed -> CONNECTION_FAILED
            is EndReason.ConnectionLost -> CONNECTION_LOST
            is EndReason.ProtocolError -> PROTOCOL_ERROR
        }
    }
}

/**
 * Reconnect pacing: retriable ends are retried up to [maxAttempts] times with growing delays before the
 * player gives up and shows the message. A stream that ran for [resetAfterMs] resets the count.
 */
class ReconnectPolicy(
    private val delaysMs: LongArray = longArrayOf(500, 1000, 2000, 3000, 5000),
    val maxAttempts: Int = delaysMs.size,
    private val resetAfterMs: Long = 30_000,
) {
    var attempts = 0
        private set

    /** Delay before the next attempt, or null to give up. */
    fun next(kind: DreamaEndKind): Long? {
        if (!kind.retriable || attempts >= maxAttempts) return null
        return delaysMs[minOf(attempts++, delaysMs.size - 1)]
    }

    /** The stream played for [streamedMs]: a long run earns a fresh set of attempts. */
    fun onStreamed(streamedMs: Long) {
        if (streamedMs >= resetAfterMs) attempts = 0
    }

    fun reset() {
        attempts = 0
    }
}

/** Which depth the user is seeing, for the stats overlay. */
enum class DepthSourceLabel { MAC, DEVICE, CROSSFADE, LOADING, NONE }

fun DepthShown.toLabel(): DepthSourceLabel = when (this) {
    DepthShown.MAC -> DepthSourceLabel.MAC
    DepthShown.DEVICE -> DepthSourceLabel.DEVICE
    DepthShown.CROSSFADE -> DepthSourceLabel.CROSSFADE
    DepthShown.DEVICE_LOADING -> DepthSourceLabel.LOADING
    DepthShown.NONE -> DepthSourceLabel.NONE
}

/** Text of the stats overlay. Labels come from resources so the overlay follows the app language. */
object DreamaStatsFormatter {
    class Labels(
        val video: String,
        val latency: String,
        val depth: String,
        val network: String,
        val sourceName: (DepthSourceLabel) -> String,
    )

    data class Input(
        val stats: StreamStats,
        val decodedFps: Double,
        val width: Int,
        val height: Int,
        val codec: String,
        val depthSource: DepthSourceLabel,
        /** Displayed minus depth frameId of the last Mac map; -1 when unknown. */
        val depthLagFrames: Long,
        val decoderDropped: Long,
        val audioLate: Long,
        val audioGaps: Long,
        /** The last 5 s window of the gated depth ring (逐帧), null when it is not in use. */
        val gated: GatedDepthWindow? = null,
        /** 逐帧 was asked for: what GatedRingCheck makes of the renderer's ring (PENDING otherwise). */
        val gatedRing: GatedRingCheck.Verdict = GatedRingCheck.Verdict.PENDING,
        /** This stream is not the one the renderer was started for (RendererPlan), localized; null when it is. */
        val planNote: String? = null,
    )

    fun format(i: Input, l: Labels, gatedLabels: GatedDepthWindow.Labels? = null): String {
        val s = i.stats
        fun ms(v: Double?) = if (v == null) "–" else String.format(Locale.US, "%.1f ms", v)
        val lag = if (i.depthLagFrames >= 0) " Δ${i.depthLagFrames}" else ""
        return buildString {
            append(l.video).append(' ')
                .append(i.width).append('×').append(i.height).append(' ').append(i.codec).append("  ")
                .append(String.format(Locale.US, "%.0f/%.0f fps", s.videoFps, i.decodedFps))
                .append("  ").append(String.format(Locale.US, "%.1f Mbps", s.receiveMbps)).append('\n')
            append(l.latency).append(' ').append(ms(s.captureToCompleteMs))
                .append("  rtt ").append(ms(s.rttMs)).append('\n')
            append(l.depth).append(' ').append(l.sourceName(i.depthSource)).append(lag).append("  ")
                .append(String.format(Locale.US, "%.0f fps", s.depthFps)).append("  ")
                .append(ms(s.depthCaptureToCompleteMs)).append('\n')
            val ringLine = gatedLabels?.ringLine(i.gatedRing)
            if (ringLine != null) {
                append(l.depth).append(' ').append(ringLine).append('\n')
            } else if (i.gated != null && gatedLabels != null && i.gated.presented > 0) {
                append(l.depth).append(' ').append(i.gated.overlayLine(gatedLabels)).append('\n')
            }
            if (!i.planNote.isNullOrEmpty()) {
                append(i.planNote).append('\n')
            }
            append(l.network).append(' ')
                .append(String.format(Locale.US, "loss %.1f%%", s.videoLossPercent))
                .append("  NACK ").append(s.nackedFragments)
                .append("  drop ").append(s.framesDropped + s.framesAbandoned + i.decoderDropped)
                .append("  audio ").append(i.audioLate).append('/').append(i.audioGaps)
        }
    }
}
