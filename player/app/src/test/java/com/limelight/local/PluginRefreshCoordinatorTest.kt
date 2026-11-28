package com.limelight.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PluginRefreshCoordinator.isRefreshInFlight] ends with every refresh, whatever its outcome,
 * and only the latest refresh's answer changes it: a refresh that a newer load replaced
 * (`onDiscarded`) must not leave it set, which would block every later refresh and quality
 * switch and the pause reports.
 */
class PluginRefreshCoordinatorTest {

    private class FakeHost : PluginRefreshCoordinator.Host {
        val callbacks = mutableListOf<PluginPlayerSession.RefreshCallback>()
        val failures = mutableListOf<Throwable>()
        var mediaReady = 0
        override fun isDestroyedOrFinishing() = false
        override fun isReady() = true
        override fun isErrored() = false
        override fun currentPositionMs() = 42_000L
        override fun computeResumePositionMs() = 40_000L
        override fun shouldProactiveRefresh() = true
        override fun canAttemptReactiveRefresh(httpCode: Int?) = true
        override fun requestRefreshAsync(resumePosMs: Long, httpCode: Int?, callback: PluginPlayerSession.RefreshCallback) {
            callbacks += callback
        }
        override fun onBridgesRefreshStarted() = Unit
        override fun showRefreshingNotice() = Unit
        override fun onRefreshedMediaReady(media: LoadedPluginMedia, effectiveStartMs: Long) { mediaReady++ }
        override fun onReactiveFailure(error: Throwable) { failures += error }
    }

    private val error = IllegalStateException("HTTP 403")

    @Test
    fun aDiscardedReactiveRefreshClearsTheFlagAndShowsNoError() {
        val host = FakeHost()
        val c = PluginRefreshCoordinator(host, clockMs = { 0L })
        assertTrue(c.tryTriggerReactiveRefresh(403, error))
        assertTrue(c.isRefreshInFlight)
        host.callbacks.single().onDiscarded()
        assertFalse(c.isRefreshInFlight)
        assertTrue(host.failures.isEmpty())
        // The next error can refresh again.
        assertTrue(c.tryTriggerReactiveRefresh(403, error))
    }

    @Test
    fun aDiscardedProactiveRefreshClearsTheFlagWithoutBackingOff() {
        val host = FakeHost()
        val c = PluginRefreshCoordinator(host, clockMs = { 0L })
        assertTrue(c.maybeTriggerProactiveRefresh())
        host.callbacks.single().onDiscarded()
        assertFalse(c.isRefreshInFlight)
        assertEquals(0, c.proactiveFailureCount)
        assertTrue(c.maybeTriggerProactiveRefresh())
    }

    @Test
    fun aLateAnswerOfAnOlderRefreshLeavesTheNewerOneInFlight() {
        val host = FakeHost()
        val c = PluginRefreshCoordinator(host, clockMs = { 0L })
        assertTrue(c.tryTriggerReactiveRefresh(403, error))
        // A new item loads; its stream fails and refreshes too.
        c.resetForNewItem()
        assertTrue(c.tryTriggerReactiveRefresh(401, error))
        val (old, current) = host.callbacks
        old.onDiscarded()
        old.onFailed(error)
        old.onNoRefreshNeeded()
        assertTrue(c.isRefreshInFlight)
        assertTrue(host.failures.isEmpty())
        current.onFailed(error)
        assertFalse(c.isRefreshInFlight)
        assertEquals(listOf<Throwable>(error), host.failures)
    }

    @Test
    fun aFailedReactiveRefreshStillReachesTheErrorUi() {
        val host = FakeHost()
        val c = PluginRefreshCoordinator(host, clockMs = { 0L })
        assertTrue(c.tryTriggerReactiveRefresh(403, error))
        host.callbacks.single().onNoRefreshNeeded()
        assertFalse(c.isRefreshInFlight)
        assertEquals(listOf<Throwable>(error), host.failures)
        assertEquals(0, host.mediaReady)
    }
}
