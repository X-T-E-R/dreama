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
 * before the swap (old stream untouched), failure after the swap (rollback at the same
 * position), latest-choice-wins, waiting for READY / URL refresh, and the memory rule.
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

    private fun openItem(qualities: List<QualityOption> = reference, selected: String = "1080p") {
        sw.onLoading(keepDefault = false)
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
    }

    @Test
    fun commitRefusedForAReplacedItemDropsSilently() {
        openItem()
        startFetch("720p")
        host.prepares.single().done.onResult(prepared("720p"), null)
        host.commitResult = false
        host.notices.clear()
        sw.onPlayerReady()
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
        assertEquals("1080p", sw.committedId)
        assertTrue(host.notices.isEmpty())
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
        host.prepares.single().done.onResult(prepared("1080p"), null)
        assertTrue(host.swaps.isEmpty())
        assertEquals("没能切换到 720P 流畅，继续播放 1080P 高码率" to "片源没有给出这个清晰度。", host.notices.last())
    }

    @Test
    fun failureTextIsGenericWhenThePlayingQualityHasNoLabel() {
        sw.onLoading(false)
        sw.onLoaded(reference, null, null)
        startFetch("720p")
        host.prepares.single().done.onResult(null, SourceUnavailableException("服务器暂时不可用。"))
        assertEquals("没能切换到 720P 流畅，清晰度没有变" to "服务器暂时不可用。", host.notices.last())
    }

    // ---------------------------------------------------------------- failure after the swap

    @Test
    fun newStreamFailingBeforeReadyRollsBackAtTheSamePosition() {
        openItem()
        startFetch("720p")
        host.position = 75_000L
        host.prepares.single().done.onResult(prepared("720p"), null)
        host.position = 75_400L

        assertTrue(sw.onPlayerError(IOException("403 on segment")))
        assertEquals(PluginQualitySwitcher.Phase.ROLLING_BACK, sw.phase)
        assertTrue(sw.isBusy)
        val rb = host.rollbacks.single()
        assertEquals(75_000L, rb.positionMs)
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
        sw.onLoading(keepDefault = false) // another episode opened
        assertFalse(cb.isCurrent())
        cb.onFailed(IOException("late"))
        assertTrue(host.failures.isEmpty())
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

        first.done.onResult(prepared("720p", threeOpen), null)
        assertTrue(host.swaps.isEmpty())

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
    fun requestWhilePlaybackShowsAnErrorIsRefused() {
        openItem()
        host.errored = true
        sw.request("720p")
        assertEquals("现在不能切换清晰度" to null, host.notices.single())
        assertEquals("settled:720p:1080p:null", host.events.last())
        assertTrue(host.timers.isEmpty())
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
        sw.onLoading(keepDefault = false)
        assertEquals("loading", host.events.last())
        p.done.onResult(prepared("720p"), null)
        assertTrue(host.swaps.isEmpty())
        assertEquals(PluginQualitySwitcher.Phase.IDLE, sw.phase)
    }

    // ---------------------------------------------------------------- memory rule

    @Test
    fun theChoiceIsPerItemAndThePluginDefaultWinsOnANewItem() {
        // First open: the plugin's answer (its default-quality setting) is the reset target.
        sw.onLoading(keepDefault = false)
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
        sw.onLoading(keepDefault = true)
        sw.onLoaded(reference.map { it.copy(selected = it.id == "720p") }, "720p", "720p")
        assertEquals("options:3:720p:1080p", host.events.last())

        // Next episode: nothing carried over, the plugin chooses again.
        sw.onLoading(keepDefault = false)
        assertNull(sw.defaultId)
        assertNull(sw.committedId)
        sw.onLoaded(reference, "1080p", null)
        assertEquals("1080p", sw.committedId)
        assertEquals("1080p", sw.defaultId)
    }

    @Test
    fun retryWithoutAKnownDefaultTakesThePluginAnswer() {
        sw.onLoading(keepDefault = true)
        sw.onLoaded(reference, "720p", "720p")
        assertEquals("720p", sw.defaultId)
    }

    @Test
    fun lockedLabelsAndFallbackComeThroughTheMapper() {
        sw.onLoading(false)
        sw.onLoaded(listOf(QualityOption("a", "A", selected = true), QualityOption("b", "B", locked = "")), "a", null)
        assertEquals("暂不可选", sw.options[1].lockedReason)
    }
}
