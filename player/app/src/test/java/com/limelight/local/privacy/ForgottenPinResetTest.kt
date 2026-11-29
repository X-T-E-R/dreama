package com.limelight.local.privacy

import android.app.Application
import androidx.room.Room
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WatchProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 忘记密码: what goes, what stays, and that nothing protected shows while it runs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ForgottenPinResetTest {

    private lateinit var app: Application
    private lateinit var db: WallDatabase
    private lateinit var controller: PrivacyController

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java)
            .addCallback(WallDatabase.PRIVACY_ON_OPEN)
            .allowMainThreadQueries()
            .build()
        controller = PrivacyController(
            repo = PrivacyRepository(db.privacy(), wallClock = { 1_700_000_000_000L }),
            session = PrivacySession(clock = { 0L }),
            monotonic = { 0L },
            hashDispatcher = Dispatchers.Unconfined,
        )
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
    }

    /** Records what the reset asked for; behaves like WallModel where order matters. */
    private inner class RecordingOps(private val smbShares: MutableSet<String>) : ForgottenPinReset.Ops {
        val calls = ArrayList<String>()
        var excludedWhenAwaiting: Set<String> = emptySet()

        override suspend fun deleteWebDav() {
            calls += "webdav"
        }

        override suspend fun deletePluginInstance(instanceId: String) {
            calls += "plugin:$instanceId"
            // WallModel.deletePluginInstance drops the switches at once: progress must be gone by now
            assertEquals(0, progressRows("plugin:$instanceId"))
            controller.removeSource("plugin:$instanceId")
        }

        override suspend fun deleteSmb(sourceId: String): Boolean {
            if (!smbShares.remove(sourceId)) return false
            calls += "smb:$sourceId"
            return true
        }

        override suspend fun deleteProgress(sourceId: String) {
            calls += "progress:$sourceId"
            db.progress().deleteBySource(sourceId)
        }

        override fun forgetSearchCache(sourceId: String) {
            calls += "search:$sourceId"
        }

        override suspend fun awaitLibraryRemovals() {
            calls += "await"
            excludedWhenAwaiting = db.privacy().listExcluded().toSet()
        }
    }

    /** Unfiltered: the privacy-aware queries would hide rows that are still there. */
    private fun progressRows(src: String): Int =
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM watch_progress WHERE sourceId = ?", arrayOf(src)).use {
            it.moveToFirst()
            it.getInt(0)
        }

    private suspend fun progress(src: String, id: String) =
        db.progress().upsert(WatchProgress(src, id, id, 600_000L, 6_000_000L, 1L))

    @Test
    fun removesProtectedSourcesWithTheirHistoryAndKeepsTheRest() = runBlocking {
        controller.load()
        assertTrue(controller.createPin("8642"))
        for (id in listOf("local", "webdav", "plugin:jf", "smb:nas", "smb:gone")) {
            assertTrue(controller.setLocked(id, true))
        }
        controller.setHidden("plugin:kids", true) // hidden only: not touched
        controller.setHidden("smb:nas", true) // hidden and protected: removed like any protected one
        for (src in listOf("local", "webdav", "plugin:jf", "smb:nas", "smb:other", "plugin:kids")) progress(src, "x")

        val ops = RecordingOps(smbShares = mutableSetOf("smb:nas", "smb:other"))
        val removed = ForgottenPinReset(controller, ops).run()

        assertEquals(setOf("local", "webdav", "plugin:jf", "smb:nas", "smb:gone"), removed)
        assertTrue("webdav" in ops.calls)
        assertTrue("plugin:jf" in ops.calls)
        assertTrue("smb:smb:nas" in ops.calls)
        assertFalse("an unprotected share stays", "smb:smb:other" in ops.calls)
        assertFalse("hidden-only plugin stays", ops.calls.any { it == "plugin:kids" })
        for (id in removed) {
            assertTrue("progress:$id" in ops.calls)
            assertTrue("search:$id" in ops.calls)
        }

        // While the library removals ran, every protected source was still left out
        assertTrue(ops.excludedWhenAwaiting.containsAll(removed - "plugin:jf"))
        // ...and the switches went only after them
        assertEquals("await", ops.calls.last())

        // No PIN, nothing protected; 本机 stays, hidden; the unprotected rows are kept
        assertNull(db.privacy().getPin())
        val s = controller.state.value
        assertFalse(s.pinSet)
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
    fun withNothingProtectedItOnlyRemovesThePin() = runBlocking {
        controller.load()
        assertTrue(controller.createPin("8642"))
        controller.setHidden("webdav", true)
        progress("webdav", "x")
        val ops = RecordingOps(smbShares = mutableSetOf())
        assertTrue(ForgottenPinReset(controller, ops).run().isEmpty())
        assertEquals(listOf("await"), ops.calls)
        assertNull(db.privacy().getPin())
        assertTrue(controller.state.value.isHidden("webdav"))
        // A new PIN can be made afterwards
        assertTrue(controller.createPin("1357"))
    }
}
