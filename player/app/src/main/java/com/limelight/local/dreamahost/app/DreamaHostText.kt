package com.limelight.local.dreamahost.app

import android.content.Context
import com.limelight.R
import com.limelight.local.dreamahost.DepthSourceLabel
import com.limelight.local.dreamahost.GatedDepthWindow
import com.limelight.local.dreamahost.DreamaEndKind
import com.limelight.local.dreamahost.DreamaStatsFormatter
import com.limelight.local.dreamahost.RendererPlan

/** The Chinese message for each way a Dreama Host session can end (strings_depth3d.xml). */
fun DreamaEndKind.messageRes(): Int = when (this) {
    DreamaEndKind.NORMAL -> R.string.dreama_end_normal
    DreamaEndKind.NO_SCREEN_RECORDING -> R.string.dreama_end_no_screen_recording
    DreamaEndKind.ENCODE_FAILED -> R.string.dreama_end_encode_failed
    DreamaEndKind.REPLACED -> R.string.dreama_end_replaced
    DreamaEndKind.MEDIA_TIMEOUT -> R.string.dreama_end_media_timeout
    DreamaEndKind.VERSION_MISMATCH -> R.string.dreama_end_version
    DreamaEndKind.NOT_PAIRED -> R.string.dreama_end_not_paired
    DreamaEndKind.HOST_FORGOT_HEADSET -> R.string.dreama_end_host_forgot
    DreamaEndKind.IDENTITY_CHANGED -> R.string.dreama_end_identity
    DreamaEndKind.HOST_EXITING -> R.string.dreama_end_host_exiting
    DreamaEndKind.TOO_MANY -> R.string.dreama_end_too_many
    DreamaEndKind.PIN_WRONG -> R.string.dreama_end_pin_wrong
    DreamaEndKind.PAIR_UNVERIFIED -> R.string.dreama_end_pair_unverified
    DreamaEndKind.PAIR_TIMED_OUT -> R.string.dreama_end_pair_timeout
    DreamaEndKind.PAIR_BUSY -> R.string.dreama_end_pair_busy
    DreamaEndKind.PAIR_REJECTED -> R.string.dreama_end_pair_rejected
    DreamaEndKind.PAIR_CANCELLED -> R.string.dreama_end_pair_cancelled
    DreamaEndKind.PAIR_CLOSED -> R.string.dreama_end_pair_closed
    DreamaEndKind.CONNECTION_FAILED -> R.string.dreama_end_connection_failed
    DreamaEndKind.CONNECTION_LOST -> R.string.dreama_end_connection_lost
    DreamaEndKind.TIMEOUT -> R.string.dreama_end_timeout
    DreamaEndKind.PROTOCOL_ERROR -> R.string.dreama_end_protocol
}

fun dreamaStatsLabels(context: Context) = DreamaStatsFormatter.Labels(
    video = context.getString(R.string.dreama_stats_video),
    latency = context.getString(R.string.dreama_stats_latency),
    depth = context.getString(R.string.dreama_stats_depth),
    network = context.getString(R.string.dreama_stats_network),
    sourceName = { label ->
        context.getString(when (label) {
            DepthSourceLabel.MAC -> R.string.dreama_depth_src_mac
            DepthSourceLabel.DEVICE -> R.string.dreama_depth_src_device
            DepthSourceLabel.CROSSFADE -> R.string.dreama_depth_src_crossfade
            DepthSourceLabel.LOADING -> R.string.dreama_depth_src_loading
            DepthSourceLabel.NONE -> R.string.dreama_depth_src_none
        })
    },
)

fun dreamaGatedLabels(context: Context) = GatedDepthWindow.Labels(
    exact = context.getString(R.string.dreama_stats_gated_exact),
    held = context.getString(R.string.dreama_stats_gated_held),
    fallback = context.getString(R.string.dreama_stats_gated_fallback),
    between = context.getString(R.string.dreama_stats_gated_between),
    hold = context.getString(R.string.dreama_stats_gated_hold),
    notInPlace = context.getString(R.string.dreama_stats_gated_not_in_place),
    overCap = context.getString(R.string.dreama_stats_gated_over_cap),
    glFailed = context.getString(R.string.dreama_stats_gated_gl_failed),
)

/** The overlay's (and the notice's) line for a stream this renderer was not started for, null for NONE. */
fun dreamaPlanNote(context: Context, plan: RendererPlan, note: RendererPlan.Note,
                   width: Int, height: Int, fps: Int): String? = when (note) {
    RendererPlan.Note.NONE -> null
    RendererPlan.Note.STREAM_CHANGED -> context.getString(R.string.dreama_stats_plan_stream_changed,
        RendererPlan.shortForm(width, height, fps), plan.shortForm())
    RendererPlan.Note.DEPTH_LATE -> context.getString(R.string.dreama_stats_plan_depth_late)
    RendererPlan.Note.EXACT_NO_DEPTH -> context.getString(R.string.dreama_stats_plan_exact_no_depth)
}
