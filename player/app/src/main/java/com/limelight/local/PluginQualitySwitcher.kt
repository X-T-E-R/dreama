package com.limelight.local

import com.limelight.LimeLog
import com.limelight.local.media.QualityOption

/**
 * Main-thread state machine behind the palette's 清晰度 row during plugin playback.
 *
 * A switch runs in three steps, and the stream that is playing is only replaced once
 * the new one is ready to be tried:
 *
 * 1. **Settle** ([SETTLE_DELAY_MS]): stepping through the row only asks for the option
 *    the viewer stops on. Picking the playing quality again cancels.
 * 2. **Fetch**: the plugin resolves the new quality off the main thread
 *    ([Host.prepare]). The old stream keeps playing; failure here leaves it untouched.
 * 3. **Swap**: the new stream replaces the old one at the live position
 *    ([Host.swapTo]). Once the player is READY the switch is committed, so URL refresh
 *    and auto-recovery fetch the new quality from then on. If the new stream fails
 *    before READY, the previous quality is rebuilt at the same position
 *    ([Host.rollBack]) and the viewer gets a plain-language reason.
 *
 * Only one switch runs at a time; the latest choice wins. All methods must be called
 * on the main thread, and [Host] calls happen there too. The switcher holds no
 * Android objects itself; timers go through [Host.postDelayed] and stop by
 * themselves once [Host.isGone] reports true.
 *
 * Memory rule: the chosen quality belongs to the item that is open. It survives URL
 * refresh, auto-recovery and retry of that item; a new item or episode, and every app
 * start, opens with the plugin's own choice (normally its "default quality" setting).
 */
class PluginQualitySwitcher<P : Any> @JvmOverloads constructor(
    private val host: Host<P>,
    private val strings: PaletteStrings,
    private val settleDelayMs: Long = SETTLE_DELAY_MS,
    private val waitPollMs: Long = WAIT_POLL_MS,
) {
    fun interface Prepared<P : Any> {
        fun onResult(prepared: P?, error: Throwable?)
    }

    /** Handed to [Host.rollBack]. */
    interface RollbackCallback {
        /**
         * False once the rollback was superseded (another item opened, the player is
         * gone); the host must then drop the rebuilt stream instead of playing it.
         */
        fun isCurrent(): Boolean
        /** The previous quality could not be rebuilt either. */
        fun onFailed(error: Throwable)
    }

    interface Host<P : Any> {
        /** The activity is finishing or the plugin session is gone; stop all work. */
        fun isGone(): Boolean
        /** Playback is showing an error (the retry UI owns the screen). */
        fun isPlaybackErrored(): Boolean
        /** READY on the committed stream, no URL refresh in flight. */
        fun canSwapNow(): Boolean
        fun positionMs(): Long
        /** Resolve [qualityId] off the main thread and report back on the main thread. */
        fun prepare(qualityId: String, positionMs: Long, done: Prepared<P>)
        fun qualityIdOf(prepared: P): String?
        fun qualitiesOf(prepared: P): List<QualityOption>
        /** Replace the playing stream with [prepared] at the live position; returns that position. */
        fun swapTo(prepared: P): Long
        /** Make [prepared] the committed session; false when it belongs to a replaced item. */
        fun commit(prepared: P): Boolean
        /**
         * Rebuild the committed quality off the main thread and, if [callback] is still
         * current, swap to it at [positionMs]; report a failed rebuild to [callback].
         */
        fun rollBack(positionMs: Long, callback: RollbackCallback)
        /** Hand an unrecoverable error to the normal playback error UI. */
        fun failPlayback(error: Throwable)
        /** Plain-language reason for [error], from the player's error mapping. */
        fun describeError(error: Throwable): String
        fun showNotice(text: String, more: String?)
        fun publishLoading()
        fun publishOptions(options: List<PaletteQualityOption>, activeId: String?, defaultId: String?)
        fun publishSettled(requestedId: String?, activeId: String?, options: List<PaletteQualityOption>?)
        fun postDelayed(task: Runnable, delayMs: Long)
        fun removeCallbacks(task: Runnable)
    }

    enum class Phase { IDLE, SETTLING, WAITING, FETCHING, SWAPPING, ROLLING_BACK }

    var phase: Phase = Phase.IDLE
        private set

    /** Quality that is playing, as the plugin reported it. */
    var committedId: String? = null
        private set

    /** The plugin's own choice for this item (what the first load returned). */
    var defaultId: String? = null
        private set

    /** Latest choice that is not playing yet, or null. */
    var targetId: String? = null
        private set

    var options: List<PaletteQualityOption> = emptyList()
        private set

    private var gen = 0
    private var activeRequestId: String? = null
    private var swapping: P? = null
    private var swapPositionMs = 0L
    private var failureReason: String? = null

    private val settleTask = Runnable { tryStart() }
    private val pollTask = Runnable { tryStart() }

    /** A fetch, swap or rollback is running (URL refresh should wait). */
    val isBusy: Boolean
        get() = phase == Phase.FETCHING || phase == Phase.SWAPPING || phase == Phase.ROLLING_BACK

    /**
     * An item (or a reload of it) starts loading. Pass [keepDefault] for a retry of the
     * same item so reset still means the plugin's original choice.
     */
    fun onLoading(keepDefault: Boolean) {
        cancelWork()
        targetId = null
        committedId = null
        options = emptyList()
        if (!keepDefault) defaultId = null
        host.publishLoading()
    }

    /**
     * The item loaded. [requestedQualityId] is the quality the load asked for (null on a
     * fresh open, where the plugin's answer becomes the reset target).
     */
    fun onLoaded(qualities: List<QualityOption>, selectedQualityId: String?, requestedQualityId: String?) {
        options = PaletteQualityOption.fromSource(qualities, strings.qualityLockedFallback)
        committedId = selectedQualityId
        if (requestedQualityId == null || defaultId == null) defaultId = selectedQualityId
        host.publishOptions(options, committedId, defaultId)
    }

    /** A URL refresh replaced the stream with the same quality; the plugin may have sent a new list. */
    fun onRefreshed(qualities: List<QualityOption>, selectedQualityId: String?) {
        options = PaletteQualityOption.fromSource(qualities, strings.qualityLockedFallback)
        committedId = selectedQualityId ?: committedId
        host.publishOptions(options, committedId, defaultId)
    }

    /** The viewer chose [qualityId] on the palette row. */
    fun request(qualityId: String) {
        if (host.isPlaybackErrored()) {
            cancelWork()
            targetId = null
            host.showNotice(strings.toastQualityUnavailableNow, null)
            host.publishSettled(qualityId, committedId, null)
            return
        }
        when (phase) {
            Phase.IDLE, Phase.SETTLING, Phase.WAITING, Phase.FETCHING -> {
                // Nothing has been swapped yet, so a newer choice simply replaces the old one.
                val dropped = if (phase == Phase.FETCHING) activeRequestId else null
                cancelWork()
                if (qualityId == committedId) {
                    targetId = null
                    host.publishSettled(dropped ?: qualityId, committedId, null)
                    return
                }
                targetId = qualityId
                phase = Phase.SETTLING
                host.postDelayed(settleTask, settleDelayMs)
            }
            Phase.SWAPPING, Phase.ROLLING_BACK -> {
                // The swap cannot be undone halfway; run the newest choice after it lands.
                targetId = qualityId
            }
        }
    }

    /** First READY after a media change. */
    fun onPlayerReady() {
        when (phase) {
            Phase.SWAPPING -> finishSwap()
            Phase.ROLLING_BACK -> finishRollback()
            Phase.WAITING -> {
                host.removeCallbacks(pollTask)
                tryStart()
            }
            else -> Unit
        }
    }

    /**
     * Player error. Returns true when the switcher owns it (the new stream failed before
     * it played) and the caller must not run its own error handling.
     */
    fun onPlayerError(error: Throwable): Boolean = when (phase) {
        Phase.SWAPPING -> {
            startRollback(host.describeError(error))
            true
        }
        Phase.ROLLING_BACK -> {
            // The previous quality failed too: normal recovery / error UI takes over.
            val requested = activeRequestId
            cancelWork()
            targetId = null
            host.publishSettled(requested, committedId, null)
            false
        }
        Phase.FETCHING -> {
            // The old stream broke while the new one was being fetched. Let normal
            // recovery run, then fetch again from the recovered position.
            cancelWork()
            phase = Phase.WAITING
            host.postDelayed(pollTask, waitPollMs)
            false
        }
        else -> false
    }

    private fun tryStart() {
        if (host.isGone()) {
            cancelWork()
            return
        }
        host.removeCallbacks(pollTask)
        val t = targetId
        if (t == null) {
            phase = Phase.IDLE
            return
        }
        if (t == committedId) {
            targetId = null
            phase = Phase.IDLE
            host.publishSettled(t, committedId, null)
            return
        }
        if (host.isPlaybackErrored()) {
            // The error UI already explains what happened; drop the choice quietly.
            targetId = null
            phase = Phase.IDLE
            host.publishSettled(t, committedId, null)
            return
        }
        if (!host.canSwapNow()) {
            phase = Phase.WAITING
            host.postDelayed(pollTask, waitPollMs)
            return
        }
        phase = Phase.FETCHING
        activeRequestId = t
        val g = ++gen
        host.showNotice(String.format(strings.toastQualitySwitching, labelOf(t)), null)
        host.prepare(t, host.positionMs()) { prepared, error -> onPrepared(g, t, prepared, error) }
    }

    private fun onPrepared(g: Int, requested: String, prepared: P?, error: Throwable?) {
        if (g != gen || phase != Phase.FETCHING || host.isGone()) return
        if (prepared == null) {
            val reason = if (error != null) host.describeError(error) else null
            LimeLog.warning("depth3d: quality switch fetch failed: ${error?.javaClass?.simpleName}")
            failKept(requested, reason)
            return
        }
        if (host.qualityIdOf(prepared) == committedId) {
            // The plugin answered with the quality that is already playing.
            failKept(requested, strings.qualityNotOfferedReason)
            return
        }
        if (!host.canSwapNow()) {
            if (host.isPlaybackErrored()) {
                targetId = null
                phase = Phase.IDLE
                host.publishSettled(requested, committedId, null)
            } else {
                phase = Phase.WAITING
                host.postDelayed(pollTask, waitPollMs)
            }
            return
        }
        phase = Phase.SWAPPING
        swapping = prepared
        swapPositionMs = host.swapTo(prepared)
    }

    private fun finishSwap() {
        val p = swapping
        val requested = activeRequestId
        swapping = null
        if (p == null || !host.commit(p)) {
            phase = Phase.IDLE
            return
        }
        committedId = host.qualityIdOf(p)
        options = PaletteQualityOption.fromSource(host.qualitiesOf(p), strings.qualityLockedFallback)
        phase = Phase.IDLE
        if (targetId == requested) targetId = null
        host.showNotice(String.format(strings.toastQualitySwitched, labelOf(committedId)), null)
        host.publishSettled(requested, committedId, options)
        if (targetId != null) tryStart()
    }

    private fun startRollback(reason: String) {
        val requested = activeRequestId
        swapping = null
        phase = Phase.ROLLING_BACK
        failureReason = reason
        val g = ++gen
        LimeLog.warning("depth3d: new quality failed before playing; rolling back")
        host.rollBack(swapPositionMs, object : RollbackCallback {
            override fun isCurrent(): Boolean = g == gen && phase == Phase.ROLLING_BACK && !host.isGone()

            override fun onFailed(error: Throwable) {
                if (!isCurrent()) return
                LimeLog.warning("depth3d: previous quality could not be rebuilt: ${error.javaClass.simpleName}")
                cancelWork()
                targetId = null
                host.publishSettled(requested, committedId, null)
                host.failPlayback(error)
            }
        })
    }

    private fun finishRollback() {
        val requested = activeRequestId
        val reason = failureReason
        phase = Phase.IDLE
        if (targetId == requested) targetId = null
        host.showNotice(failureText(requested, rolledBack = true), reason)
        host.publishSettled(requested, committedId, null)
        if (targetId != null) tryStart()
    }

    /** The switch failed before anything was swapped; the old stream never stopped. */
    private fun failKept(requested: String, reason: String?) {
        phase = Phase.IDLE
        if (targetId == requested) targetId = null
        host.showNotice(failureText(requested, rolledBack = false), reason)
        host.publishSettled(requested, committedId, null)
        if (targetId != null) tryStart()
    }

    private fun failureText(requested: String?, rolledBack: Boolean): String {
        val want = labelOf(requested)
        val current = committedId?.let { id -> options.firstOrNull { it.id == id }?.label }
        return when {
            current == null -> String.format(strings.toastQualityFailedGeneric, want)
            rolledBack -> String.format(strings.toastQualityRolledBack, want, current)
            else -> String.format(strings.toastQualityFailed, want, current)
        }
    }

    private fun labelOf(id: String?): String {
        if (id == null) return strings.qualityDefaultLabel
        return options.firstOrNull { it.id == id }?.label ?: id
    }

    private fun cancelWork() {
        host.removeCallbacks(settleTask)
        host.removeCallbacks(pollTask)
        gen++
        swapping = null
        activeRequestId = null
        failureReason = null
        phase = Phase.IDLE
    }

    companion object {
        /** Stepping through options only asks for the one the viewer stops on. */
        const val SETTLE_DELAY_MS = 450L
        /** Re-check interval while waiting for READY or a URL refresh to finish. */
        const val WAIT_POLL_MS = 500L
    }
}
