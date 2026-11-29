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
 *    the viewer stops on (the row says 「即将切换」 meanwhile). Picking the playing
 *    quality again cancels.
 * 2. **Fetch**: the plugin resolves the new quality off the main thread
 *    ([Host.prepare]; the row says 「切换中」). The old stream keeps playing; failure
 *    here leaves it untouched.
 * 3. **Swap**: the new stream replaces the old one at the live position
 *    ([Host.swapTo]). Once the player is READY the switch is committed, so URL refresh
 *    and auto-recovery fetch the new quality from then on. If the new stream fails
 *    before READY, the previous quality is rebuilt at the position the player had when
 *    it failed ([Host.rollBack]) and the viewer gets a plain-language reason.
 *
 * Only one switch runs at a time; the latest choice wins. Every phase ends on each
 * thing the player can report: READY ([onPlayerReady]), an error ([onPlayerError]),
 * the end of the item ([onPlaybackEnded]), another load ([onLoading]) and the player
 * going away ([release], [Host.isGone]). A prepared stream that will never be played
 * goes back through [Host.abandon] so the plugin can release it.
 *
 * While playback shows an error, choosing a quality loads the item again with it
 * ([Host.reloadWith]) instead of switching a stream that is not playing.
 *
 * All methods must be called on the main thread, and [Host] calls happen there too.
 * The switcher holds no Android objects itself; timers go through [Host.postDelayed].
 *
 * Memory rule: the chosen quality belongs to the item that is open, keyed by its item
 * id ([qualityForRetry]). It survives URL refresh, auto-recovery and retry of that item,
 * including a retry after a failed reload; a new item or episode, and every app start,
 * opens with the plugin's own choice (normally its "default quality" setting).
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
        /** The previous quality could not be rebuilt either (or there is nothing to rebuild it from). */
        fun onFailed(error: Throwable)
    }

    interface Host<P : Any> {
        /** The activity is finishing or the plugin session is gone; stop all work. */
        fun isGone(): Boolean
        /** Playback is showing an error (the retry UI owns the screen). */
        fun isPlaybackErrored(): Boolean
        /** READY on the committed stream, no URL refresh in flight. */
        fun canSwapNow(): Boolean
        /** Live playback position, including a seek made while a new stream loads. */
        fun positionMs(): Long
        /** Resolve [qualityId] off the main thread and report back on the main thread. */
        fun prepare(qualityId: String, positionMs: Long, done: Prepared<P>)
        fun qualityIdOf(prepared: P): String?
        fun qualitiesOf(prepared: P): List<QualityOption>
        /** Replace the playing stream with [prepared] at the live position; returns that position. */
        fun swapTo(prepared: P): Long
        /**
         * Make [prepared] the committed session, handing the plugin's progress reports
         * over at the live position and play state; false when it belongs to a replaced item.
         */
        fun commit(prepared: P): Boolean
        /** [prepared] will never be played (superseded, failed, rolled back): let the plugin release it. */
        fun abandon(prepared: P, positionMs: Long)
        /**
         * Rebuild the committed quality off the main thread and, if [callback] is still
         * current, swap to it at [positionMs]; report a failed rebuild to [callback].
         */
        fun rollBack(positionMs: Long, callback: RollbackCallback)
        /** Playback shows an error and the viewer chose [qualityId]: load the item again with it. */
        fun reloadWith(qualityId: String)
        /** Hand an unrecoverable error to the normal playback error UI. */
        fun failPlayback(error: Throwable)
        /** Plain-language reason for [error], from the player's error mapping. */
        fun describeError(error: Throwable): String
        fun showNotice(text: String, more: String?)
        fun publishLoading()
        /** The item failed to load and its qualities are unknown. */
        fun publishUnavailable()
        fun publishOptions(options: List<PaletteQualityOption>, activeId: String?, defaultId: String?)
        /** The fetch for [qualityId] started (the row's 「即将切换」 becomes 「切换中」). */
        fun publishApplying(qualityId: String)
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

    /** Item the switcher's memory belongs to (the one loading or loaded). */
    var itemId: String? = null
        private set

    /** Quality that last played for [itemId]; what a retry of that item asks for. */
    private var keptQualityId: String? = null
    /** Options last known for [itemId], shown again when a reload of it fails. */
    private var keptOptions: List<PaletteQualityOption> = emptyList()

    private var gen = 0
    private var activeRequestId: String? = null
    private var swapping: P? = null
    private var swapPositionMs = 0L
    private var failureReason: String? = null
    /** The pending choice was made while playback showed an error: it reloads the item. */
    private var errorChoice = false
    /** A reload started for this quality from the error screen; checked when it loads. */
    private var reloadingFor: String? = null

    private val settleTask = Runnable { tryStart() }
    private val pollTask = Runnable { tryStart() }

    /** A fetch, swap or rollback is running (URL refresh should wait). */
    val isBusy: Boolean
        get() = phase == Phase.FETCHING || phase == Phase.SWAPPING || phase == Phase.ROLLING_BACK

    /** Quality a retry of [itemId] should ask for: the one that last played for it, or null (plugin's choice). */
    fun qualityForRetry(itemId: String?): String? =
        if (itemId != null && itemId == this.itemId) keptQualityId else null

    /** Playback shows an error and another unlocked quality of this item is known. */
    fun hasOtherChoice(): Boolean = options.any { !it.locked && it.id != committedId }

    /**
     * The first unlocked option after the playing one in the plugin's order (wrapping round),
     * or null when [hasOtherChoice] is false. What the error strip picks without a palette.
     */
    fun nextChoice(): String? {
        val at = options.indexOfFirst { it.id == committedId }
        for (step in 1..options.size) {
            val o = options[(at + step).mod(options.size)]
            if (!o.locked && o.id != committedId) return o.id
        }
        return null
    }

    /**
     * [itemId] (or a reload of it) starts loading. Anything in flight is dropped. The
     * memory (reset target, kept quality) stays only when [itemId] is the item it
     * belongs to.
     */
    fun onLoading(itemId: String?) {
        cancelWork()
        val sameItem = itemId != null && itemId == this.itemId
        if (sameItem) {
            if (options.isNotEmpty()) keptOptions = options
        } else {
            defaultId = null
            keptQualityId = null
            keptOptions = emptyList()
            reloadingFor = null
        }
        this.itemId = itemId
        targetId = null
        committedId = null
        options = emptyList()
        host.publishLoading()
    }

    /**
     * The item loaded. [requestedQualityId] is the quality the load asked for (null on a
     * fresh open, where the plugin's answer becomes the reset target).
     */
    fun onLoaded(qualities: List<QualityOption>, selectedQualityId: String?, requestedQualityId: String?) {
        options = PaletteQualityOption.fromSource(qualities, strings.qualityLockedFallback)
        committedId = selectedQualityId
        keptQualityId = selectedQualityId
        keptOptions = options
        if (requestedQualityId == null || defaultId == null) defaultId = selectedQualityId
        host.publishOptions(options, committedId, defaultId)
        val wanted = reloadingFor ?: return
        reloadingFor = null
        if (selectedQualityId == wanted) {
            host.showNotice(String.format(strings.toastQualitySwitched, labelOf(wanted)), null)
        } else {
            // The plugin refused the choice on reload and played its own default instead.
            host.showNotice(failureText(wanted, rolledBack = false), strings.qualityNotOfferedReason)
        }
    }

    /**
     * The load failed; the error screen takes over. A failed reload of the same item
     * shows that item's qualities again, so the viewer can pick another one there; for
     * an item that never loaded the row says nothing can be switched.
     */
    fun onLoadFailed() {
        cancelWork()
        reloadingFor = null
        targetId = null
        if (keptOptions.isNotEmpty()) {
            options = keptOptions
            committedId = keptQualityId
            host.publishOptions(options, committedId, defaultId)
        } else {
            host.publishUnavailable()
        }
    }

    /** A URL refresh replaced the stream with the same quality; the plugin may have sent a new list. */
    fun onRefreshed(qualities: List<QualityOption>, selectedQualityId: String?) {
        options = PaletteQualityOption.fromSource(qualities, strings.qualityLockedFallback)
        committedId = selectedQualityId ?: committedId
        keptQualityId = committedId
        keptOptions = options
        host.publishOptions(options, committedId, defaultId)
    }

    /** The viewer chose [qualityId] on the palette row. */
    fun request(qualityId: String) {
        if (host.isGone()) return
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
                errorChoice = host.isPlaybackErrored()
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
            startRollback(reasonOf(error))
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
            // recovery run, then fetch again from the recovered position (the answer
            // to this fetch is dropped and released when it arrives).
            cancelWork()
            phase = Phase.WAITING
            host.postDelayed(pollTask, waitPollMs)
            false
        }
        else -> false
    }

    /**
     * The player reached the end of the item. A stream that was being swapped in (or
     * rebuilt) played, so it counts as landed: READY can be skipped when the swap
     * position is at the very end. (While a rollback is still rebuilding, the player is
     * stopped on the error and cannot end.) A choice that had not been swapped yet is
     * dropped.
     */
    fun onPlaybackEnded() {
        when (phase) {
            Phase.SWAPPING -> finishSwap()
            Phase.ROLLING_BACK -> finishRollback()
            Phase.SETTLING, Phase.WAITING, Phase.FETCHING -> {
                val requested = activeRequestId ?: targetId
                cancelWork()
                targetId = null
                host.publishSettled(requested, committedId, null)
            }
            Phase.IDLE -> Unit
        }
    }

    /** The player is going away: drop everything and release a stream that was never committed. */
    fun release() {
        cancelWork()
        targetId = null
        reloadingFor = null
    }

    private fun tryStart() {
        if (host.isGone()) {
            cancelWork()
            targetId = null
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
            targetId = null
            phase = Phase.IDLE
            if (errorChoice) {
                // Chosen on the error screen: nothing plays, so load the item again with it.
                errorChoice = false
                reloadingFor = t
                LimeLog.info("depth3d: reloading the item with the quality chosen on the error screen")
                host.reloadWith(t)
            } else {
                // The error UI already explains what happened; drop the choice quietly.
                host.publishSettled(t, committedId, null)
            }
            return
        }
        errorChoice = false
        if (!host.canSwapNow()) {
            phase = Phase.WAITING
            host.postDelayed(pollTask, waitPollMs)
            return
        }
        phase = Phase.FETCHING
        activeRequestId = t
        val g = ++gen
        host.showNotice(String.format(strings.toastQualitySwitching, labelOf(t)), null)
        host.publishApplying(t)
        host.prepare(t, host.positionMs()) { prepared, error -> onPrepared(g, t, prepared, error) }
    }

    private fun onPrepared(g: Int, requested: String, prepared: P?, error: Throwable?) {
        if (g != gen || phase != Phase.FETCHING || host.isGone()) {
            // Superseded while the plugin answered: what it set up will not be played.
            if (prepared != null) host.abandon(prepared, host.positionMs())
            return
        }
        if (prepared == null) {
            val reason = if (error != null) reasonOf(error) else null
            LimeLog.warning("depth3d: quality switch fetch failed: ${error?.javaClass?.simpleName}")
            failKept(requested, reason)
            return
        }
        if (host.qualityIdOf(prepared) == committedId) {
            // The plugin answered with the quality that is already playing.
            host.abandon(prepared, host.positionMs())
            failKept(requested, strings.qualityNotOfferedReason)
            return
        }
        if (!host.canSwapNow()) {
            // Fetched again once the player can take it, from the position it has then.
            host.abandon(prepared, host.positionMs())
            if (host.isPlaybackErrored()) {
                targetId = null
                activeRequestId = null
                phase = Phase.IDLE
                host.publishSettled(requested, committedId, null)
            } else {
                activeRequestId = null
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
        activeRequestId = null
        phase = Phase.IDLE
        if (p == null || !host.commit(p)) {
            // Belongs to an item that has since been replaced; whatever loads next takes over.
            if (p != null) host.abandon(p, host.positionMs())
            if (targetId == requested) targetId = null
            host.publishSettled(requested, committedId, null)
            return
        }
        committedId = host.qualityIdOf(p)
        options = PaletteQualityOption.fromSource(host.qualitiesOf(p), strings.qualityLockedFallback)
        keptQualityId = committedId
        keptOptions = options
        if (targetId == requested) targetId = null
        host.showNotice(String.format(strings.toastQualitySwitched, labelOf(committedId)), null)
        host.publishSettled(requested, committedId, options)
        if (targetId != null) tryStart()
    }

    private fun startRollback(reason: String?) {
        val failed = swapping
        swapping = null
        phase = Phase.ROLLING_BACK
        failureReason = reason
        val g = ++gen
        // Where the viewer is now: a seek made while the new stream loaded counts.
        val pos = host.positionMs().takeIf { it > 0L } ?: swapPositionMs
        if (failed != null) host.abandon(failed, pos)
        LimeLog.warning("depth3d: new quality failed before playing; rolling back")
        host.rollBack(pos, object : RollbackCallback {
            override fun isCurrent(): Boolean = g == gen && phase == Phase.ROLLING_BACK && !host.isGone()

            override fun onFailed(error: Throwable) {
                if (g != gen || phase != Phase.ROLLING_BACK) return
                LimeLog.warning("depth3d: previous quality could not be rebuilt: ${error.javaClass.simpleName}")
                val requested = activeRequestId
                cancelWork()
                targetId = null
                host.publishSettled(requested, committedId, null)
                if (!host.isGone()) host.failPlayback(error)
            }
        })
    }

    private fun finishRollback() {
        val requested = activeRequestId
        val reason = failureReason
        activeRequestId = null
        failureReason = null
        phase = Phase.IDLE
        if (targetId == requested) targetId = null
        host.showNotice(failureText(requested, rolledBack = true), reason)
        host.publishSettled(requested, committedId, null)
        if (targetId != null) tryStart()
    }

    /** The switch failed before anything was swapped; the old stream never stopped. */
    private fun failKept(requested: String, reason: String?) {
        phase = Phase.IDLE
        activeRequestId = null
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

    /** Toast-safe label of [id]: the cleaned option label, else the cleaned id. */
    private fun labelOf(id: String?): String {
        if (id == null) return strings.qualityDefaultLabel
        val label = options.firstOrNull { it.id == id }?.label
            ?: keptOptions.firstOrNull { it.id == id }?.label
            ?: PaletteQualityOption.cleanText(id)
        return label.ifEmpty { strings.qualityDefaultLabel }
    }

    /** The reason line of a toast: the player's mapping of [error], cleaned and capped like plugin labels. */
    private fun reasonOf(error: Throwable): String? =
        PaletteQualityOption.cleanText(host.describeError(error)).ifEmpty { null }

    private fun cancelWork() {
        host.removeCallbacks(settleTask)
        host.removeCallbacks(pollTask)
        gen++
        val s = swapping
        swapping = null
        if (s != null) host.abandon(s, host.positionMs())
        activeRequestId = null
        failureReason = null
        errorChoice = false
        phase = Phase.IDLE
    }

    companion object {
        /** Stepping through options only asks for the one the viewer stops on. */
        const val SETTLE_DELAY_MS = 900L
        /** Re-check interval while waiting for READY or a URL refresh to finish. */
        const val WAIT_POLL_MS = 500L
    }
}
