package com.limelight.local

import com.limelight.local.media.QualityOption
import com.limelight.local.media.SourceForbiddenException
import com.limelight.local.media.SourceUnavailableException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * [PluginQualitySwitcher] against a fake host with a manual clock: success, failure
 * before the swap (old stream untouched), failure after the swap (rollback where the
 * player was when it failed), latest-choice-wins, waiting for READY / URL refresh, the
 * end of the item, choosing on the error screen, releasing unused streams, and the
 * per-item memory rule.
 */
class PluginQualitySwitcherTest {

    private data class Prepared(val qualityId: String?, val qualities: List<QualityOption>)

    private val reference = listOf(
        QualityOption("4k-vip", "4K 超清", locked = "需要会员"),
        QualityOption("1080p", "1080P 高码率", selected = true),
        QualityOption("720p", "720P 流畅"),
    )
    private val threeOpen = listOf(
        QualityOption("1080p", "1080P", selected = true),
        QualityOption("720p", "720P"),
        QualityOption("480p", "480P"),
    )

    private class PendingPrepare(val id: String, val positionMs: Long, val done: PluginQualitySwitcher.Prepared<Prepared>)
    private class PendingRollback(val positionMs: Long, val callback: PluginQualitySwitcher.RollbackCallback)

    private inner class FakeHost : PluginQualitySwitcher.Host<Prepared> {
        var gone = false
        var errored = false
        var canSwap = true
        var position = 60_000L
        var commitResult = true
        val prepares = ArrayList<PendingPrepare>()
        val swaps = ArrayList<Prepared>()
        val commits = ArrayList<Prepared>()
        val rollbacks = ArrayList<PendingRollback>()
        val failures = ArrayList<Throwable>()
        val abandoned = ArrayList<Pair<Prepared, Long>>()
        val reloads = ArrayList<String>()
        val notices = ArrayList<Pair<String, String?>>()
        val events = ArrayList<String>()
        val timers = ArrayList<Pair<Runnable, Long>>()
        var now = 0L

        override fun isGone() = gone
        override fun isPlaybackErrored() = errored
        override fun canSwapNow() = canSwap
        override fun positionMs() = position
        override fun prepare(qualityId: String, positionMs: Long, done: PluginQualitySwitcher.Prepared<Prepared>) {
            prepares.add(PendingPrepare(qualityId, positionMs, done))
        }
        override fun qualityIdOf(prepared: Prepared) = prepared.qualityId
        override fun qualitiesOf(prepared: Prepared) = prepared.qualities
        override fun swapTo(prepared: Prepared): Long {
            swaps.add(prepared)
            return position
        }
        override fun commit(prepared: Prepared): Boolean {
            commits.add(prepared)
            return commitResult
        }
        override fun abandon(prepared: Prepared, positionMs: Long) {
            abandoned.add(prepared to positionMs)
        }
        override fun reloadWith(qualityId: String) {
            reloads.add(qualityId)
        }
        override fun rollBack(positionMs: Long, callback: PluginQualitySwitcher.RollbackCallback) {
            rollbacks.add(PendingRollback(positionMs, callback))
        }
        override fun failPlayback(error: Throwable) {
            failures.add(error)
        }
        override fun describeError(error: Throwable) = when (error) {
            is IOException -> "网络连接失败，请检查网络后重试。"
            else -> error.message ?: "未知错误"
        }
        override fun showNotice(text: String, more: String?) {
            notices.add(text to more)
        }
        override fun publishLoading() {
            events.add("loading")
        }
        override fun publishUnavailable() {
            events.add("unavailable")
        }
        override fun publishApplying(qualityId: String) {
            events.add("applying:$qualityId")
        }
        override fun publishOptions(options: List<PaletteQualityOption>, activeId: String?, defaultId: String?) {
            events.add("options:${options.size}:$activeId:$defaultId")
        }
        override fun publishSettled(requestedId: String?, activeId: String?, options: List<PaletteQualityOption>?) {
            events.add("settled:$requestedId:$activeId:${options?.size}")
        }
        override fun postDelayed(task: Runnable, delayMs: Long) {
            timers.add(task to now + delayMs)
        }
        override fun removeCallbacks(task: Runnable) {
            timers.removeAll { it.first === task }
        }

        fun advance(ms: Long) {
            val until = now + ms
            while (true) {
                val next = timers.filter { it.second <= until }.minByOrNull { it.second } ?: break
                timers.remove(next)
                now = next.second
                next.first.run()
            }
            now = until
        }
    }

    private lateinit var host: FakeHost
    private lateinit var sw: PluginQualitySwitcher<Prepared>

    @Before
    fun setUp() {
        host = FakeHost()
        sw = PluginQualitySwitcher(host, PaletteStrings())
    }

    private fun openItem(qualities: List<QualityOption> = reference, selected: String = "1080p", item: String = "ep1") {
        sw.onLoading(item)
        sw.onLoaded(qualities, selected, null)
        host.events.clear()
    }

    private fun prepared(id: String, qualities: List<QualityOption> = reference) =
        Prepared(id, qualities.map { it.copy(selected = it.id == id) })

    /** request → settle delay → fetch started. */
    private fun startFetch(id: String) {
        sw.request(id)
        host.advance(PluginQualitySwitcher.SETTLE_DELAY_MS)
    }

    // ---------------------------------------------------------------- success

    @Test
    fun successSwapsAtTheLivePositionAndCommitsOnReady() {
        openItem()
        sw.request("720p")
        assertEquals(PluginQualitySwitcher.Phase.SETTLING, sw.phase)
        assertTrue(host.prepares.isEmpty())
        host.advance(PluginQualitySwitcher.SETTLE_DELAY_MS - 1)
        assertTrue(host.prepares.isEmpty())
        host.advance(1)

        assertEquals(PluginQualitySwitcher.Phase.FETCHING, sw.phase)
        assertTrue(sw.isBusy)
        assertEquals("正在切换到 720P 流畅…" to null, host.notices.last())
        assertEquals("applying:720p", host.events.last())
        val p = host.prepares.single()
        assertEquals("720p", p.id)
        assertEquals(60_000L, p.positionMs)

        host.position = 61_500L
        val ready = prepared("720p")
        p.done.onResult(ready, null)
        assertEquals(PluginQualitySwitcher.Phase.SWAPPING, sw.phase)
        assertSame(ready, host.swaps.single())
        assertTrue(host.commits.isEmpty())
        assertEquals("1080p", sw.committedId)

        sw.onPlayerReady()
        assertSame(ready, host.commits.single())
        assertEquals("720p", sw.committedId)
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
        assertFalse(sw.isBusy)
        assertNull(sw.targetId)
        assertEquals("已切换到 720P 流畅" to null, host.notices.last())
        assertEquals("settled:720p:720p:3", host.events.last())
        // Reset still means the plugin's own choice for this item.
        assertEquals("1080p", sw.defaultId)
        assertTrue(host.abandoned.isEmpty())
    }

    @Test
    fun settleDelayIsLongEnoughToStepPastAnOption() {
        assertEquals(900L, PluginQualitySwitcher.SETTLE_DELAY_MS)
    }

    @Test
    fun commitRefusedForAReplacedItemSettlesTheRowAndReleasesTheStream() {
        openItem()
        startFetch("720p")
        val p = prepared("720p")
        host.prepares.single().done.onResult(p, null)
        host.commitResult = false
        host.notices.clear()
        host.position = 64_000L
        sw.onPlayerReady()
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
        assertEquals("1080p", sw.committedId)
        assertTrue(host.notices.isEmpty())
        assertEquals("settled:720p:1080p:null", host.events.last())
        assertEquals(p to 64_000L, host.abandoned.single())
        assertNull(sw.targetId)
    }

    // ---------------------------------------------------------------- failure before the swap

    @Test
    fun fetchFailureKeepsTheOldStreamAndSaysWhy() {
        openItem()
        startFetch("720p")
        host.prepares.single().done.onResult(null, SourceForbiddenException("这个清晰度需要登录。"))
        assertTrue(host.swaps.isEmpty())
        assertTrue(host.rollbacks.isEmpty())
        assertEquals("没能切换到 720P 流畅，继续播放 1080P 高码率" to "这个清晰度需要登录。", host.notices.last())
        assertEquals("settled:720p:1080p:null", host.events.last())
        assertEquals("1080p", sw.committedId)
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
    }

    @Test
    fun networkFailureUsesThePlayerErrorMapping() {
        openItem()
        startFetch("720p")
        host.prepares.single().done.onResult(null, IOException("timeout"))
        assertEquals("网络连接失败，请检查网络后重试。", host.notices.last().second)
    }

    @Test
    fun pluginAnsweringWithThePlayingQualityIsReportedAsNotOffered() {
        openItem()
        startFetch("720p")
        val same = prepared("1080p")
        host.prepares.single().done.onResult(same, null)
        assertTrue(host.swaps.isEmpty())
        assertEquals("没能切换到 720P 流畅，继续播放 1080P 高码率" to "片源没有给出这个清晰度。", host.notices.last())
        assertSame(same, host.abandoned.single().first)
    }

    @Test
    fun failureTextIsGenericWhenThePlayingQualityHasNoLabel() {
        sw.onLoading("ep1")
        sw.onLoaded(reference, null, null)
        startFetch("720p")
        host.prepares.single().done.onResult(null, SourceUnavailableException("服务器暂时不可用。"))
        assertEquals("没能切换到 720P 流畅，清晰度没有变" to "服务器暂时不可用。", host.notices.last())
    }

    // ---------------------------------------------------------------- failure after the swap

    @Test
    fun newStreamFailingBeforeReadyRollsBackWhereThePlayerWas() {
        openItem()
        startFetch("720p")
        host.position = 75_000L
        val failed = prepared("720p")
        host.prepares.single().done.onResult(failed, null)
        host.position = 75_400L

        assertTrue(sw.onPlayerError(IOException("403 on segment")))
        assertEquals(PluginQualitySwitcher.Phase.ROLLING_BACK, sw.phase)
        assertTrue(sw.isBusy)
        val rb = host.rollbacks.single()
        assertEquals(75_400L, rb.positionMs)
        // The stream that failed will never play: the plugin may release it.
        assertEquals(failed to 75_400L, host.abandoned.single())
        assertTrue(rb.callback.isCurrent())
        assertTrue(host.commits.isEmpty())
        assertEquals("1080p", sw.committedId)

        sw.onPlayerReady()
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
        assertEquals("没能切换到 720P 流畅，已回到 1080P 高码率" to "网络连接失败，请检查网络后重试。", host.notices.last())
        assertEquals("settled:720p:1080p:null", host.events.last())
        assertTrue(host.commits.isEmpty())
        assertFalse(rb.callback.isCurrent())
    }

    @Test
    fun aSeekWhileTheNewStreamLoadsCountsWhenItFails() {
        openItem()
        startFetch("720p")
        host.prepares.single().done.onResult(prepared("720p"), null)
        assertEquals(1, host.swaps.size)
        host.position = 1_200_000L // the viewer scrubbed ahead while the new stream loaded
        assertTrue(sw.onPlayerError(IOException("boom")))
        assertEquals(1_200_000L, host.rollbacks.single().positionMs)
    }

    @Test
    fun rollbackFallsBackToTheSwapPositionWhenThePlayerHasNone() {
        openItem()
        startFetch("720p")
        host.position = 42_000L
        host.prepares.single().done.onResult(prepared("720p"), null)
        host.position = 0L
        sw.onPlayerError(IOException("boom"))
        assertEquals(42_000L, host.rollbacks.single().positionMs)
    }

    @Test
    fun rollbackThatCannotRebuildHandsOverToTheErrorScreen() {
        openItem()
        startFetch("720p")
        host.prepares.single().done.onResult(prepared("720p"), null)
        sw.onPlayerError(IOException("boom"))
        val err = SourceUnavailableException("播放地址刷新后仍已过期，请稍后重试。")
        host.rollbacks.single().callback.onFailed(err)
        assertSame(err, host.failures.single())
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
        assertEquals("settled:720p:1080p:null", host.events.last())
    }

    @Test
    fun previousQualityFailingTooIsLeftToNormalRecovery() {
        openItem()
        startFetch("720p")
        host.prepares.single().done.onResult(prepared("720p"), null)
        sw.onPlayerError(IOException("boom"))
        assertFalse(sw.onPlayerError(IOException("boom again")))
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
        assertEquals("settled:720p:1080p:null", host.events.last())
    }

    @Test
    fun supersededRollbackIsIgnored() {
        openItem()
        startFetch("720p")
        host.prepares.single().done.onResult(prepared("720p"), null)
        sw.onPlayerError(IOException("boom"))
        val cb = host.rollbacks.single().callback
        sw.onLoading("ep2") // another episode opened
        assertFalse(cb.isCurrent())
        cb.onFailed(IOException("late"))
        assertTrue(host.failures.isEmpty())
    }

    @Test
    fun rollbackFailingAfterThePlayerWentAwayOnlySettles() {
        openItem()
        startFetch("720p")
        host.prepares.single().done.onResult(prepared("720p"), null)
        sw.onPlayerError(IOException("boom"))
        host.gone = true
        host.rollbacks.single().callback.onFailed(IOException("no session"))
        assertTrue(host.failures.isEmpty())
        assertEquals("settled:720p:1080p:null", host.events.last())
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
    }

    // ---------------------------------------------------------------- latest wins

    @Test
    fun choosingThePlayingQualityAgainCancelsBeforeAnythingIsFetched() {
        openItem()
        sw.request("720p")
        host.advance(200)
        sw.request("1080p")
        assertEquals("settled:1080p:1080p:null", host.events.last())
        host.advance(5_000)
        assertTrue(host.prepares.isEmpty())
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
    }

    @Test
    fun aNewChoiceDuringTheFetchReplacesItAndTheStaleAnswerIsDropped() {
        openItem(threeOpen)
        startFetch("720p")
        val first = host.prepares.single()
        sw.request("480p")
        assertEquals(PluginQualitySwitcher.Phase.SETTLING, sw.phase)
        host.advance(PluginQualitySwitcher.SETTLE_DELAY_MS)
        assertEquals(2, host.prepares.size)

        val stale = prepared("720p", threeOpen)
        first.done.onResult(stale, null)
        assertTrue(host.swaps.isEmpty())
        assertSame(stale, host.abandoned.single().first)

        host.prepares[1].done.onResult(prepared("480p", threeOpen), null)
        assertEquals("480p", host.swaps.single().qualityId)
    }

    @Test
    fun cancellingDuringTheFetchSettlesTheDroppedRequest() {
        openItem()
        startFetch("720p")
        sw.request("1080p")
        assertEquals("settled:720p:1080p:null", host.events.last())
        host.prepares.single().done.onResult(prepared("720p"), null)
        assertTrue(host.swaps.isEmpty())
        assertEquals("720p", host.abandoned.single().first.qualityId)
    }

    @Test
    fun aChoiceDuringTheSwapRunsRightAfterItLands() {
        openItem(threeOpen)
        startFetch("720p")
        host.prepares.single().done.onResult(prepared("720p", threeOpen), null)
        sw.request("480p")
        assertEquals(PluginQualitySwitcher.Phase.SWAPPING, sw.phase)
        sw.onPlayerReady()
        assertEquals("720p", sw.committedId)
        assertEquals(PluginQualitySwitcher.Phase.FETCHING, sw.phase)
        assertEquals("480p", host.prepares.last().id)
    }

    // ---------------------------------------------------------------- waiting

    @Test
    fun waitsWhileNotReadyOrARefreshIsInFlight() {
        openItem()
        host.canSwap = false
        startFetch("720p")
        assertEquals(PluginQualitySwitcher.Phase.WAITING, sw.phase)
        assertFalse(sw.isBusy)
        host.advance(PluginQualitySwitcher.WAIT_POLL_MS * 3)
        assertTrue(host.prepares.isEmpty())
        host.canSwap = true
        sw.onPlayerReady()
        assertEquals(PluginQualitySwitcher.Phase.FETCHING, sw.phase)
        assertEquals("720p", host.prepares.single().id)
    }

    @Test
    fun refreshStartingDuringTheFetchDefersTheSwap() {
        openItem()
        startFetch("720p")
        host.canSwap = false
        host.prepares.single().done.onResult(prepared("720p"), null)
        assertTrue(host.swaps.isEmpty())
        assertEquals(1, host.abandoned.size)
        assertEquals(PluginQualitySwitcher.Phase.WAITING, sw.phase)
        host.canSwap = true
        host.advance(PluginQualitySwitcher.WAIT_POLL_MS)
        assertEquals(2, host.prepares.size)
    }

    @Test
    fun oldStreamBreakingDuringTheFetchRetriesAfterRecovery() {
        openItem()
        startFetch("720p")
        val first = host.prepares.single()
        assertFalse(sw.onPlayerError(IOException("old stream died")))
        assertEquals(PluginQualitySwitcher.Phase.WAITING, sw.phase)
        first.done.onResult(prepared("720p"), null)
        assertTrue(host.swaps.isEmpty())
        host.advance(PluginQualitySwitcher.WAIT_POLL_MS)
        assertEquals(2, host.prepares.size)
    }

    @Test
    fun choosingOnTheErrorScreenReloadsTheItemWithThatQuality() {
        openItem()
        host.errored = true
        sw.request("720p")
        assertEquals(PluginQualitySwitcher.Phase.SETTLING, sw.phase)
        host.advance(PluginQualitySwitcher.SETTLE_DELAY_MS)
        assertEquals("720p", host.reloads.single())
        assertTrue(host.prepares.isEmpty())
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)

        // The player reloads the same item asking for 720P and it plays.
        host.errored = false
        sw.onLoading("ep1")
        sw.onLoaded(reference.map { it.copy(selected = it.id == "720p") }, "720p", "720p")
        assertEquals("已切换到 720P 流畅" to null, host.notices.last())
        assertEquals("720p", sw.committedId)
        assertEquals("1080p", sw.defaultId)
        assertEquals("720p", sw.qualityForRetry("ep1"))
    }

    @Test
    fun aQualityRefusedOnTheErrorScreenReloadSaysSo() {
        openItem()
        host.errored = true
        startFetch("720p")
        sw.onLoading("ep1")
        // The plugin refused 720P on reload and the session fell back to its default.
        sw.onLoaded(reference, "1080p", "720p")
        assertEquals("没能切换到 720P 流畅，继续播放 1080P 高码率" to "片源没有给出这个清晰度。", host.notices.last())
    }

    @Test
    fun aFailedReloadFromTheErrorScreenShowsTheItemsQualitiesAgain() {
        openItem()
        host.errored = true
        startFetch("720p")
        sw.onLoading("ep1")
        host.events.clear()
        sw.onLoadFailed()
        assertEquals("options:3:1080p:1080p", host.events.single())
        assertTrue(sw.hasOtherChoice())
        // Another choice there reloads again.
        startFetch("720p")
        assertEquals(listOf("720p", "720p"), host.reloads)
    }

    @Test
    fun errorAppearingBeforeTheFetchDropsTheChoiceQuietly() {
        openItem()
        sw.request("720p")
        host.errored = true
        host.advance(PluginQualitySwitcher.SETTLE_DELAY_MS)
        assertTrue(host.prepares.isEmpty())
        assertTrue(host.notices.isEmpty())
        assertEquals("settled:720p:1080p:null", host.events.last())
    }

    @Test
    fun theStepperOnTheErrorScreenStillCancelsOnThePlayingQuality() {
        openItem()
        host.errored = true
        sw.request("720p")
        sw.request("1080p")
        host.advance(PluginQualitySwitcher.SETTLE_DELAY_MS)
        assertTrue(host.reloads.isEmpty())
        assertEquals("settled:1080p:1080p:null", host.events.last())
    }

    @Test
    fun hasOtherChoiceNeedsAnUnlockedQualityThatIsNotPlaying() {
        openItem()
        assertTrue(sw.hasOtherChoice())
        openItem(listOf(QualityOption("4k", "4K", locked = "需要会员"), QualityOption("1080p", "1080P", selected = true)))
        assertFalse(sw.hasOtherChoice())
        sw.onLoading("ep9")
        assertFalse(sw.hasOtherChoice())
    }

    @Test
    fun nextChoiceIsTheFirstUnlockedQualityAfterThePlayingOneWrappingRound() {
        openItem()
        assertEquals("720p", sw.nextChoice())
        openItem(threeOpen, selected = "480p")
        assertEquals("1080p", sw.nextChoice())
        openItem(listOf(QualityOption("4k", "4K", locked = "需要会员"), QualityOption("1080p", "1080P", selected = true)))
        assertNull(sw.nextChoice())
        sw.onLoading("ep9")
        assertNull(sw.nextChoice())

        // Without a palette the error strip takes it, which reloads the item with that quality.
        openItem()
        host.errored = true
        sw.request(sw.nextChoice()!!)
        host.advance(PluginQualitySwitcher.SETTLE_DELAY_MS)
        assertEquals("720p", host.reloads.single())
    }

    @Test
    fun goneStopsEverything() {
        openItem()
        sw.request("720p")
        host.gone = true
        host.advance(PluginQualitySwitcher.SETTLE_DELAY_MS)
        assertTrue(host.prepares.isEmpty())
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
        assertTrue(host.timers.isEmpty())
    }

    @Test
    fun newItemDropsAnInFlightFetch() {
        openItem()
        startFetch("720p")
        val p = host.prepares.single()
        sw.onLoading("ep2")
        assertEquals("loading", host.events.last())
        p.done.onResult(prepared("720p"), null)
        assertTrue(host.swaps.isEmpty())
        assertEquals(1, host.abandoned.size)
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
    }

    @Test
    fun newItemDuringTheSwapReleasesTheStreamThatWasLoading() {
        openItem()
        startFetch("720p")
        val p = prepared("720p")
        host.prepares.single().done.onResult(p, null)
        sw.onLoading("ep2")
        assertSame(p, host.abandoned.single().first)
        sw.onPlayerReady()
        assertTrue(host.commits.isEmpty())
    }

    // ---------------------------------------------------------------- terminal states

    @Test
    fun endOfTheItemDuringTheSwapLandsIt() {
        openItem()
        startFetch("720p")
        val p = prepared("720p")
        host.prepares.single().done.onResult(p, null)
        sw.onPlaybackEnded() // swapped in at the very end: ENDED without READY
        assertSame(p, host.commits.single())
        assertEquals("720p", sw.committedId)
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
        assertEquals("settled:720p:720p:3", host.events.last())
        assertTrue(host.abandoned.isEmpty())
    }

    @Test
    fun endOfTheItemDropsAChoiceThatHadNotSwapped() {
        openItem()
        startFetch("720p")
        sw.onPlaybackEnded()
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
        assertEquals("settled:720p:1080p:null", host.events.last())
        assertNull(sw.targetId)
        host.prepares.single().done.onResult(prepared("720p"), null)
        assertTrue(host.swaps.isEmpty())
        assertEquals(1, host.abandoned.size)

        sw.request("720p")
        sw.onPlaybackEnded()
        host.advance(PluginQualitySwitcher.SETTLE_DELAY_MS)
        assertEquals(1, host.prepares.size)
        assertEquals("settled:720p:1080p:null", host.events.last())
    }

    @Test
    fun endOfTheItemDuringARollbackFinishesIt() {
        openItem()
        startFetch("720p")
        host.prepares.single().done.onResult(prepared("720p"), null)
        sw.onPlayerError(IOException("boom"))
        sw.onPlaybackEnded()
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
        assertEquals("没能切换到 720P 流畅，已回到 1080P 高码率" to "网络连接失败，请检查网络后重试。", host.notices.last())
    }

    @Test
    fun releaseDropsEverythingAndReleasesAStreamThatWasSwappingIn() {
        openItem()
        startFetch("720p")
        val p = prepared("720p")
        host.prepares.single().done.onResult(p, null)
        sw.release()
        assertSame(p, host.abandoned.single().first)
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
        assertTrue(host.timers.isEmpty())
        sw.onPlayerReady()
        assertTrue(host.commits.isEmpty())
    }

    @Test
    fun releaseDuringTheFetchReleasesTheLateAnswer() {
        openItem()
        startFetch("720p")
        sw.release()
        host.prepares.single().done.onResult(prepared("720p"), null)
        assertTrue(host.swaps.isEmpty())
        assertEquals(1, host.abandoned.size)
    }

    // ---------------------------------------------------------------- memory rule

    @Test
    fun theChoiceIsPerItemAndThePluginDefaultWinsOnANewItem() {
        // First open: the plugin's answer (its default-quality setting) is the reset target.
        sw.onLoading("ep1")
        sw.onLoaded(reference, "1080p", null)
        assertEquals("options:3:1080p:1080p", host.events.last())

        // Viewer switches to 720P.
        startFetch("720p")
        host.prepares.single().done.onResult(prepared("720p"), null)
        sw.onPlayerReady()
        assertEquals("720p", sw.committedId)

        // URL refresh of the same item keeps 720P and the original default.
        sw.onRefreshed(reference.map { it.copy(selected = it.id == "720p") }, "720p")
        assertEquals("options:3:720p:1080p", host.events.last())
        sw.onRefreshed(reference, null)
        assertEquals("720p", sw.committedId)

        // Retry of the same item asks for 720P; reset still points at the plugin default.
        assertEquals("720p", sw.qualityForRetry("ep1"))
        sw.onLoading("ep1")
        sw.onLoaded(reference.map { it.copy(selected = it.id == "720p") }, "720p", "720p")
        assertEquals("options:3:720p:1080p", host.events.last())

        // Next episode: nothing carried over, the plugin chooses again.
        sw.onLoading("ep2")
        assertNull(sw.qualityForRetry("ep2"))
        assertNull(sw.defaultId)
        assertNull(sw.committedId)
        sw.onLoaded(reference, "1080p", null)
        assertEquals("1080p", sw.committedId)
        assertEquals("1080p", sw.defaultId)
    }

    @Test
    fun retryWithoutAKnownDefaultTakesThePluginAnswer() {
        sw.onLoading("ep1")
        sw.onLoaded(reference, "720p", "720p")
        assertEquals("720p", sw.defaultId)
    }

    @Test
    fun aRetryAfterTheNextEpisodeFailedToLoadAsksForThePluginsChoice() {
        // Episode 1 played in 720P.
        openItem()
        startFetch("720p")
        host.prepares.single().done.onResult(prepared("720p"), null)
        sw.onPlayerReady()
        assertEquals("720p", sw.qualityForRetry("ep1"))

        // Episode 2 failed to load: retrying it must not carry episode 1's 720P.
        sw.onLoading("ep2")
        host.events.clear()
        sw.onLoadFailed()
        assertEquals("unavailable", host.events.single())
        assertNull(sw.qualityForRetry("ep2"))
        assertNull(sw.qualityForRetry("ep1"))
        assertFalse(sw.hasOtherChoice())
    }

    @Test
    fun aRetryOfTheSameItemAfterAFailedReloadKeepsItsQuality() {
        openItem()
        startFetch("720p")
        host.prepares.single().done.onResult(prepared("720p"), null)
        sw.onPlayerReady()
        sw.onLoading("ep1") // auto-recovery or 重试 reload
        sw.onLoadFailed()
        assertEquals("720p", sw.qualityForRetry("ep1"))
        assertEquals("720p", sw.committedId)
    }

    @Test
    fun pluginTextInToastsIsCleanedAndCapped() {
        val long = "超".repeat(100)
        openItem(listOf(QualityOption("1080p", "1080P", selected = true), QualityOption("x", "720P\u202E\u0007 流畅")))
        startFetch("x")
        assertEquals("正在切换到 720P 流畅…" to null, host.notices.last())
        host.prepares.single().done.onResult(null, SourceForbiddenException(long))
        val reason = host.notices.last().second!!
        assertEquals(PaletteQualityOption.MAX_TEXT_CODE_POINTS, reason.codePointCount(0, reason.length))
        assertTrue(reason.endsWith("…"))
    }

    @Test
    fun lockedLabelsAndFallbackComeThroughTheMapper() {
        sw.onLoading("ep1")
        sw.onLoaded(listOf(QualityOption("a", "A", selected = true), QualityOption("b", "B", locked = "")), "a", null)
        assertEquals("暂不可选", sw.options[1].lockedReason)
    }
}
