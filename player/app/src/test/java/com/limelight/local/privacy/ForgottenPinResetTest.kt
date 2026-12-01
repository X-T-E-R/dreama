package com.limelight.local.privacy

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WatchProgress
import com.limelight.local.search.SearchHistoryStore
import com.limelight.local.stream.AndroidPrefsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 忘记密码: what goes, what stays, that nothing protected shows while it runs, and that one cut
 * short (an error, the process killed, the wall closing) is carried on before anything opens.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ForgottenPinResetTest {

    private lateinit var app: Application
    private lateinit var db: WallDatabase
    private lateinit var controller: PrivacyController

    /** A controller on the same database, as the next process would build it. */
    private fun newController(): PrivacyController = PrivacyController(
        repo = PrivacyRepository(db.privacy(), wallClock = { 1_700_000_000_000L }),
        session = PrivacySession(clock = { 0L }),
        monotonic = { 0L },
        hashDispatcher = Dispatchers.Unconfined,
    )

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java)
            .addCallback(WallDatabase.PRIVACY_ON_OPEN)
            .allowMainThreadQueries()
            .build()
        controller = newController()
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
    }

    /** Records what the reset asked for; [failOn] makes one step throw, as a crash would stop it. */
    private inner class RecordingOps(
        private val smbShares: MutableSet<String>,
        private val failOn: String? = null,
    ) : ForgottenPinReset.Ops {
        val calls = ArrayList<String>()
        var pinWhenHistoryCleared: Boolean? = null
        var excludedWhenRemovingLibraries: Set<String> = emptySet()

        private fun record(call: String) {
            calls += call
            if (call == failOn) throw IllegalStateException("stopped at $call")
        }

        override suspend fun clearSearchHistory() {
            pinWhenHistoryCleared = db.privacy().getPin() != null
            record("history")
        }

        override suspend fun deleteWebDav(sourceId: String) =
            record(if (sourceId == "webdav") "webdav" else "webdav:$sourceId")

        override suspend fun deletePluginInstance(instanceId: String) = record("plugin:$instanceId")

        override suspend fun deleteSmb(sourceId: String) {
            if (smbShares.remove(sourceId)) record("smb:$sourceId")
        }

        override suspend fun deleteProgress(sourceId: String) {
            record("progress:$sourceId")
            db.progress().deleteBySource(sourceId)
        }

        override suspend fun forgetInMemory(sourceIds: Set<String>) = record("forget")

        override suspend fun removeLibrary(sourceId: String) {
            excludedWhenRemovingLibraries = db.privacy().listExcluded().toSet()
            record("library:$sourceId")
        }

        override suspend fun onFinished(sourceIds: Set<String>) = record("finished")
    }

    /** Unfiltered: the privacy-aware queries would hide rows that are still there. */
    private fun progressRows(src: String): Int =
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM watch_progress WHERE sourceId = ?", arrayOf(src)).use {
            it.moveToFirst()
            it.getInt(0)
        }

    private suspend fun progress(src: String, id: String) =
        db.progress().upsert(WatchProgress(src, id, id, 600_000L, 6_000_000L, 1L))

    private suspend fun protectFive() {
        controller.load()
        assertTrue(controller.createPin("8642"))
        for (id in listOf("local", "webdav", "plugin:jf", "smb:nas", "smb:gone")) {
            assertTrue(controller.setLocked(id, true))
        }
    }

    @Test
    fun removesProtectedSourcesWithTheirHistoryAndKeepsTheRest() = runBlocking<Unit> {
        protectFive()
        controller.setHidden("plugin:kids", true) // hidden only: not touched
        controller.setHidden("smb:nas", true) // hidden and protected: removed like any protected one
        for (src in listOf("local", "webdav", "plugin:jf", "smb:nas", "smb:other", "plugin:kids")) progress(src, "x")

        val ops = RecordingOps(smbShares = mutableSetOf("smb:nas", "smb:other"))
        val removed = ForgottenPinReset(controller, ops).run()

        assertEquals(setOf("local", "webdav", "plugin:jf", "smb:nas", "smb:gone"), removed)
        // Search history goes first, while the PIN still guards everything
        assertEquals("history", ops.calls.first())
        assertEquals(true, ops.pinWhenHistoryCleared)
        assertTrue("webdav" in ops.calls)
        assertTrue("plugin:jf" in ops.calls)
        assertTrue("smb:smb:nas" in ops.calls)
        assertFalse("an unprotected share stays", "smb:smb:other" in ops.calls)
        assertFalse("hidden-only plugin stays", ops.calls.any { it == "plugin:kids" })
        for (id in removed) assertTrue("progress:$id" in ops.calls)
        // 本机's files are the headset's own: its library is not removed
        assertFalse("library:local" in ops.calls)
        for (id in removed - "local") assertTrue("library:$id" in ops.calls)
        // The wall forgot them before their libraries went, and was told at the very end
        assertTrue(ops.calls.indexOf("forget") < ops.calls.indexOf("library:webdav"))
        assertEquals("finished", ops.calls.last())

        // While the library removals ran, every protected source was still left out
        assertTrue(ops.excludedWhenRemovingLibraries.containsAll(removed))

        // No PIN, nothing protected, nothing pending; 本机 stays, hidden; the unprotected rows are kept
        assertNull(db.privacy().getPin())
        assertTrue(db.privacy().listResetPending().isEmpty())
        val s = controller.state.value
        assertFalse(s.pinSet)
        assertFalse(s.resetPending)
        assertTrue(s.lockedIds.isEmpty())
        assertEquals(SourcePrivacyFlags(hidden = true), s.flagsFor("local"))
        assertEquals(SourcePrivacyFlags(hidden = true), s.flagsFor("plugin:kids"))
        assertEquals(SourcePrivacyFlags(), s.flagsFor("webdav"))
        assertEquals(SourcePrivacyFlags(), s.flagsFor("smb:nas"))
        assertEquals(setOf("local", "plugin:kids"), db.privacy().listExcluded().toSet())

        for (id in removed) assertEquals("history of $id", 0, progressRows(id))
        assertEquals(1, progressRows("smb:other"))
        assertEquals(1, progressRows("plugin:kids"))
    }

    @Test
    fun withNothingProtectedItOnlyRemovesThePinAndTheSearchHistory() = runBlocking<Unit> {
        controller.load()
        assertTrue(controller.createPin("8642"))
        controller.setHidden("webdav", true)
        progress("webdav", "x")
        val ops = RecordingOps(smbShares = mutableSetOf())
        assertTrue(ForgottenPinReset(controller, ops).run().isEmpty())
        assertEquals(listOf("history", "forget", "finished"), ops.calls)
        assertNull(db.privacy().getPin())
        assertEquals(1, progressRows("webdav"))
        assertTrue(controller.state.value.isHidden("webdav"))
        // A new PIN can be made afterwards
        assertTrue(controller.createPin("1357"))
    }

    @Test
    fun aResetCutShortIsCarriedOnBeforeANewPinCanOpenAnything() = runBlocking<Unit> {
        protectFive()
        for (src in listOf("webdav", "plugin:jf", "smb:nas")) progress(src, "x")

        // The first run stops half way, after the PIN went but before the plugin was deleted
        val broken = RecordingOps(smbShares = mutableSetOf("smb:nas"), failOn = "plugin:jf")
        try {
            ForgottenPinReset(controller, broken).run()
            fail("the step was made to throw")
        } catch (e: IllegalStateException) {
            // expected
        }
        assertNull(db.privacy().getPin())
        val expected = setOf("local", "webdav", "plugin:jf", "smb:nas", "smb:gone")
        assertEquals(expected, db.privacy().listResetPending().toSet())
        assertTrue(db.privacy().listExcluded().toSet().containsAll(expected))

        // The next process: everything on the list stays left out, and no new PIN can be made
        val next = newController()
        next.load()
        val s = next.state.value
        assertTrue(s.resetPending)
        assertFalse(s.pinSet)
        assertEquals(expected, s.resetPendingIds)
        for (id in expected) {
            assertTrue("$id left out", s.isExcluded(id))
            assertTrue(s.isResetPending(id))
            assertEquals(LaunchVerdict.BLOCKED, s.launchVerdict(listOf(id)))
        }
        assertFalse("no PIN over sources still being deleted", next.createPin("1357"))
        assertFalse(next.setLocked("smb:other", true))
        // Even an open session does not show them
        next.session.unlock()
        next.syncSession()
        for (id in expected) assertTrue(next.state.value.isExcluded(id))
        assertTrue(db.privacy().listExcluded().toSet().containsAll(expected))

        // Carried on from the top: every step is safe to repeat
        val ops = RecordingOps(smbShares = mutableSetOf())
        val removed = ForgottenPinReset(next, ops).run()
        assertEquals(expected, removed)
        assertTrue("plugin:jf" in ops.calls)
        assertEquals("finished", ops.calls.last())
        assertTrue(db.privacy().listResetPending().isEmpty())
        val done = next.state.value
        assertFalse(done.resetPending)
        assertTrue(done.lockedIds.isEmpty())
        assertEquals(setOf("local"), db.privacy().listExcluded().toSet())
        for (id in listOf("webdav", "plugin:jf", "smb:nas")) assertEquals(0, progressRows(id))

        // Now a new PIN can be made, and it opens nothing that the old one guarded
        assertTrue(next.createPin("1357"))
        assertTrue(next.state.value.lockedIds.isEmpty())
        assertEquals(SourcePrivacyFlags(hidden = true), next.state.value.flagsFor("local"))
    }

    @Test
    fun cancellingTheCallerDoesNotStopTheResetHalfWay() = runBlocking<Unit> {
        protectFive()
        val gate = CompletableDeferred<Unit>()
        val reachedGate = CompletableDeferred<Unit>()
        val ops = object : ForgottenPinReset.Ops by RecordingOps(smbShares = mutableSetOf()) {
            override suspend fun deleteWebDav(sourceId: String) {
                reachedGate.complete(Unit)
                gate.await() // the wall closes while the reset waits here
            }
        }
        val caller = launch(Dispatchers.Default) { ForgottenPinReset(controller, ops).run() }
        reachedGate.await()
        caller.cancel()
        gate.complete(Unit)
        caller.join()

        // It ran to the end: nothing pending, nothing protected
        assertTrue(db.privacy().listResetPending().isEmpty())
        assertFalse(controller.state.value.resetPending)
        assertTrue(controller.state.value.lockedIds.isEmpty())
        assertNull(db.privacy().getPin())
    }

    @Test
    fun aProtectedSourceLeftWithoutAPinIsPutOnTheListToDelete() = runBlocking<Unit> {
        controller.load()
        assertTrue(controller.createPin("8642"))
        assertTrue(controller.setLocked("smb:nas", true))
        controller.setHidden("webdav", true)
        // What a build without the list left behind when it was cut short: the PIN gone, the switch not
        db.privacy().deletePin()

        val next = newController()
        next.load()
        val s = next.state.value
        assertEquals(setOf("smb:nas"), s.resetPendingIds)
        assertEquals(listOf("smb:nas"), db.privacy().listResetPending())
        assertTrue(s.isExcluded("smb:nas"))
        assertFalse(next.createPin("1357"))
        assertFalse("hidden only is not deleted", s.isResetPending("webdav"))
    }

    @Test
    fun appOpsClearTheStoredHistoryAndTellEveryWallEvenIfOneFails() = runBlocking<Unit> {
        val prefs = app.getSharedPreferences(SearchHistoryStore.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(SearchHistoryStore.KEY_HISTORY_JSON, "[\"降临\",\"secret\"]").commit()

        val told = ArrayList<String>()
        val failing = listener("closing") { throw CancellationException("the wall's scope went away") }
        val failingHard = listener("broken") { throw IllegalStateException("broken") }
        val fine = listener("fine") { told += "fine" }
        val ops = AppForgottenPinOps(app) { listOf(failing, failingHard, fine) }

        ops.clearSearchHistory()
        assertNull(prefs.getString(SearchHistoryStore.KEY_HISTORY_JSON, null))
        assertEquals(listOf("fine"), told)

        // And the store, read again, has nothing to show
        val store = SearchHistoryStore(
            historyStore = AndroidPrefsStore.namedPrefs(app, SearchHistoryStore.PREFS_NAME),
            settingsStore = AndroidPrefsStore.defaultPrefs(app),
        )
        store.reload()
        assertTrue(store.entries.value.isEmpty())
    }

    private fun listener(name: String, onCleared: () -> Unit) = object : ForgottenPinReset.Listener {
        override suspend fun onSearchHistoryCleared() = onCleared()
        override suspend fun onSourcesDeleted(sourceIds: Set<String>) = Unit
        override suspend fun onResetFinished(sourceIds: Set<String>) = Unit
        override fun toString() = name
    }
}
