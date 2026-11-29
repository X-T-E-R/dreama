package com.limelight.local.privacy

import android.app.Application
import androidx.room.Room
import com.limelight.local.media.WallDatabase
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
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

/** [PrivacyController] on a real (in-memory) WallDatabase with injected clocks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivacyControllerRoomTest {

    private lateinit var app: Application
    private lateinit var db: WallDatabase
    private var wall = 1_700_000_000_000L
    private var mono = 50_000L

    private fun controller(): PrivacyController = PrivacyController(
        repo = PrivacyRepository(db.privacy(), wallClock = { wall }),
        session = PrivacySession(clock = { mono }),
        monotonic = { mono },
        hashDispatcher = Dispatchers.Unconfined,
    )

    private suspend fun loaded(): PrivacyController = controller().also { it.load() }

    private suspend fun excludedTable(): Set<String> = db.privacy().listExcluded().toSet()

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java)
            .addCallback(WallDatabase.PRIVACY_ON_OPEN)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
    }

    @Test
    fun noRowsMeansEverySourceVisibleAndUnlocked() = runBlocking {
        val c = controller()
        assertTrue("excluded until read", c.state.value.isExcluded("local"))
        c.load()
        val s = c.state.value
        assertTrue(s.loaded)
        assertFalse(s.pinSet)
        assertTrue(s.flags.isEmpty())
        assertFalse(s.isExcluded("local"))
        assertFalse(s.isExcluded("webdav"))
        assertTrue(excludedTable().isEmpty())
    }

    @Test
    fun createPinStoresOnlyASaltedSlowHashAndOpensTheSession() = runBlocking {
        val c = loaded()
        assertFalse("too short", c.createPin("123"))
        assertFalse("not digits", c.createPin("12ab"))
        assertTrue(c.createPin("482916"))
        assertTrue(c.state.value.pinSet)
        assertTrue(c.state.value.unlocked)
        assertFalse("only one PIN", c.createPin("1111"))

        val row = db.privacy().getPin()!!
        assertEquals(PinHasher.ALGORITHM, row.algorithm)
        assertTrue(row.iterations >= 100_000)
        assertEquals(PinHasher.SALT_BYTES, row.salt.size)
        assertEquals(PinHasher.KEY_BYTES, row.hash.size)
        assertFalse(String(row.hash, Charsets.ISO_8859_1).contains("482916"))
        assertTrue(PinHasher.matches("482916", row.salt, row.iterations, row.hash))
        assertEquals(0, row.failedAttempts)
    }

    @Test
    fun protectionNeedsAPinButHidingDoesNot() = runBlocking {
        val c = loaded()
        assertFalse(c.setLocked("smb:nas", true))
        assertTrue(db.privacy().listFlags().isEmpty())
        assertFalse(c.state.value.isProtected("smb:nas"))

        c.setHidden("local", true)
        assertTrue(c.state.value.isHidden("local"))
        assertEquals(setOf("local"), excludedTable())

        // Back to both off: the row goes, as after the migration
        c.setHidden("local", false)
        assertTrue(db.privacy().listFlags().isEmpty())
        assertTrue(excludedTable().isEmpty())
    }

    @Test
    fun excludedTableFollowsTheSession() = runBlocking {
        val c = loaded()
        assertTrue(c.createPin("2468"))
        assertTrue(c.setLocked("smb:nas", true))
        c.setHidden("webdav", true)
        // Open: only the hidden one is left out
        assertEquals(setOf("webdav"), excludedTable())
        assertEquals(setOf("webdav"), c.state.value.excludedSourceIds)

        c.lock(LockReason.MANUAL)
        assertEquals(setOf("webdav", "smb:nas"), excludedTable())
        assertEquals(setOf("smb:nas"), c.state.value.lockedVisibleIds)

        assertEquals(PinCheckResult.Ok, c.check("2468", unlockOnSuccess = true))
        assertEquals(setOf("webdav"), excludedTable())

        // A check that does not unlock (to confirm 关闭需要密码) leaves the session as it was
        c.lock(LockReason.MANUAL)
        assertEquals(PinCheckResult.Ok, c.check("2468", unlockOnSuccess = false))
        assertFalse(c.state.value.unlocked)
        assertEquals(setOf("webdav", "smb:nas"), excludedTable())
    }

    @Test
    fun theDatabaseOpensWithEveryProtectedSourceLeftOut() = runBlocking {
        db.privacy().upsertFlags(SourcePrivacyEntity("smb:nas", hidden = false, locked = true, updatedAtMs = 1L))
        db.privacy().upsertFlags(SourcePrivacyEntity("local", hidden = true, locked = false, updatedAtMs = 1L))
        db.privacy().upsertFlags(SourcePrivacyEntity("webdav", hidden = false, locked = false, updatedAtMs = 1L))
        db.privacy().replaceExcluded(emptySet())

        db.openHelper.writableDatabase.let(::rebuildPrivacyExcludedOnOpen)
        assertEquals(setOf("smb:nas", "local"), excludedTable())
    }

    @Test
    fun idleTimeoutLocksAndRepublishes() = runBlocking {
        val c = loaded()
        assertTrue(c.createPin("2468"))
        assertTrue(c.setLocked("plugin:jf", true))
        mono += PrivacySession.DEFAULT_IDLE_TIMEOUT_MS - 1
        assertFalse(c.checkIdle())
        assertTrue(c.state.value.unlocked)
        mono += 1
        assertTrue(c.checkIdle())
        assertFalse(c.state.value.unlocked)
        assertEquals(LockReason.IDLE, c.session.lastLockReason)
        assertEquals(setOf("plugin:jf"), excludedTable())
    }

    @Test
    fun wrongPinsStartACooldownThatSurvivesARestart() = runBlocking {
        val c = loaded()
        assertTrue(c.createPin("2468"))
        c.lock(LockReason.MANUAL)

        for (left in 4 downTo 1) {
            assertEquals(PinCheckResult.Wrong(attemptsLeft = left, cooldownMs = 0L), c.check("0000", true))
        }
        assertEquals(PinCheckResult.Wrong(attemptsLeft = 0, cooldownMs = 30_000L), c.check("0000", true))
        // Even the right PIN waits
        assertTrue(c.check("2468", true) is PinCheckResult.CoolingDown)
        assertFalse(c.state.value.unlocked)
        assertEquals(5, db.privacy().getPin()!!.failedAttempts)

        // A new process: a fresh controller, session and monotonic clock on the same database
        wall += 10_000L
        mono = 0L
        val restarted = loaded()
        assertTrue(restarted.state.value.pinSet)
        assertFalse(restarted.state.value.unlocked)
        assertEquals(20_000L, restarted.cooldownRemainingMs())
        assertEquals(PinCheckResult.CoolingDown(20_000L), restarted.check("2468", true))

        // The next miss after the wait climbs the ladder
        wall += 20_000L
        assertEquals(0L, restarted.cooldownRemainingMs())
        assertEquals(PinCheckResult.Wrong(attemptsLeft = 0, cooldownMs = 60_000L), restarted.check("1111", true))

        wall += 60_000L
        mono += 60_000L
        assertEquals(PinCheckResult.Ok, restarted.check("2468", true))
        assertTrue(restarted.state.value.unlocked)
        val row = db.privacy().getPin()!!
        assertEquals(0, row.failedAttempts)
        assertEquals(0L, row.cooldownUntilMs)
    }

    @Test
    fun movingTheWallClockForwardDoesNotSkipAWaitWithinOneRun() = runBlocking {
        val c = loaded()
        assertTrue(c.createPin("2468"))
        c.lock(LockReason.MANUAL)
        repeat(5) { c.check("0000", true) }
        wall += 24 * 3_600_000L // the wall clock jumps a day; the monotonic one does not
        assertEquals(PinCheckResult.CoolingDown(30_000L), c.check("2468", true))
        mono += 30_000L
        assertEquals(PinCheckResult.Ok, c.check("2468", true))
    }

    @Test
    fun settingTheWallClockBackIsCappedAcrossARestart() = runBlocking {
        val c = loaded()
        assertTrue(c.createPin("2468"))
        repeat(5) { c.check("0000", true) }
        wall -= 7 * 24 * 3_600_000L
        mono = 0L
        val restarted = loaded()
        assertEquals(30_000L, restarted.cooldownRemainingMs())
        // ...and the pulled-in deadline is saved
        assertEquals(wall + 30_000L, db.privacy().getPin()!!.cooldownUntilMs)
    }

    @Test
    fun changePinNeedsTheCurrentOne() = runBlocking {
        val c = loaded()
        assertTrue(c.createPin("2468"))
        c.lock(LockReason.MANUAL)
        assertEquals(PinCheckResult.Wrong(attemptsLeft = 4, cooldownMs = 0L), c.changePin("1111", "13579"))
        assertFalse(c.state.value.unlocked)
        assertEquals(PinCheckResult.Ok, c.changePin("2468", "13579"))
        assertTrue(c.state.value.unlocked)
        c.lock(LockReason.MANUAL)
        assertTrue(c.check("2468", true) is PinCheckResult.Wrong)
        assertEquals(PinCheckResult.Ok, c.check("13579", true))
        assertEquals(0, db.privacy().getPin()!!.failedAttempts)
    }

    @Test
    fun checkWithoutAPinSaysSo() = runBlocking {
        val c = loaded()
        assertEquals(PinCheckResult.NoPin, c.check("2468", true))
        assertFalse(c.state.value.unlocked)
    }

    @Test
    fun removingASourceForgetsItsSwitches() = runBlocking {
        val c = loaded()
        assertTrue(c.createPin("2468"))
        assertTrue(c.setLocked("smb:nas", true))
        c.lock(LockReason.MANUAL)
        assertEquals(setOf("smb:nas"), excludedTable())
        c.removeSource("smb:nas")
        assertTrue(db.privacy().listFlags().isEmpty())
        assertTrue(excludedTable().isEmpty())
    }

    @Test
    fun flagsSurviveARestart() = runBlocking {
        val c = loaded()
        assertTrue(c.createPin("2468"))
        assertTrue(c.setLocked("smb:nas", true))
        c.setFlags("plugin:jf", SourcePrivacyFlags(hidden = true, locked = true))
        val restarted = loaded()
        val s = restarted.state.value
        assertEquals(SourcePrivacyFlags(locked = true), s.flagsFor("smb:nas"))
        assertEquals(SourcePrivacyFlags(hidden = true, locked = true), s.flagsFor("plugin:jf"))
        assertFalse("a new process starts locked", s.unlocked)
        assertEquals(setOf("smb:nas", "plugin:jf"), excludedTable())
    }

    @Test
    fun setFlagsCannotProtectWithoutAPin() = runBlocking {
        val c = loaded()
        c.setFlags("smb:nas", SourcePrivacyFlags(hidden = true, locked = true))
        assertEquals(SourcePrivacyFlags(hidden = true), c.state.value.flagsFor("smb:nas"))
    }

    @Test
    fun forgottenPinResetHalvesKeepSourcesLeftOutUntilTheEnd() = runBlocking {
        val c = loaded()
        assertTrue(c.createPin("2468"))
        assertTrue(c.setLocked("smb:nas", true))
        assertTrue(c.setLocked("local", true))
        c.setHidden("webdav", true)

        val ids = c.beginForgottenPinReset()
        assertEquals(setOf("smb:nas", "local"), ids)
        assertNull(db.privacy().getPin())
        assertFalse(c.state.value.pinSet)
        assertFalse(c.state.value.unlocked)
        assertEquals(LockReason.PIN_RESET, c.session.lastLockReason)
        // Still protected, so still left out while the caller deletes them
        assertEquals(setOf("smb:nas", "local", "webdav"), excludedTable())
        assertEquals(PinCheckResult.NoPin, c.check("2468", true))

        c.finishForgottenPinReset()
        assertTrue(c.state.value.lockedIds.isEmpty())
        assertEquals(setOf("webdav"), c.state.value.hiddenIds)
        assertEquals(setOf("webdav"), excludedTable())
    }

    /**
     * A controller whose PIN hashing runs [duringHash] first, the way a screen-off broadcast or
     * the app going to the background lands while the slow hash runs on another thread.
     */
    private class Racing(db: WallDatabase, wall: () -> Long, mono: () -> Long, inFront: () -> Boolean) {
        var duringHash: (PrivacySession) -> Unit = {}
        val session = PrivacySession(clock = mono, canUnlockNow = inFront)
        private val hashing = object : CoroutineDispatcher() {
            override fun isDispatchNeeded(context: CoroutineContext) = true
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                duringHash(session)
                block.run()
            }
        }
        val c = PrivacyController(
            repo = PrivacyRepository(db.privacy(), wallClock = wall),
            session = session,
            monotonic = mono,
            hashDispatcher = hashing,
        )
    }

    private fun racing(inFront: () -> Boolean = { true }) = Racing(db, { wall }, { mono }, inFront)

    @Test
    fun aLockWhileTheRightPinIsBeingCheckedKeepsTheSessionLocked() = runBlocking<Unit> {
        val r = racing()
        r.c.load()
        assertTrue(r.c.createPin("2468"))
        assertTrue(r.c.setLocked("smb:nas", true))
        r.c.lock(LockReason.MANUAL)

        r.duringHash = { it.onScreenOff() }
        assertEquals(PinCheckResult.Interrupted, r.c.check("2468", unlockOnSuccess = true))
        assertFalse(r.session.isUnlocked)
        assertFalse(r.c.state.value.unlocked)
        assertTrue(r.c.state.value.isExcluded("smb:nas"))
        assertEquals(setOf("smb:nas"), excludedTable())
        // A right PIN is not a failure: no attempts used up
        assertEquals(0, db.privacy().getPin()!!.failedAttempts)

        r.duringHash = { it.onAppBackground() }
        assertEquals(PinCheckResult.Interrupted, r.c.check("2468", unlockOnSuccess = true))
        assertFalse(r.session.isUnlocked)

        // Nothing in between: it opens
        r.duringHash = {}
        assertEquals(PinCheckResult.Ok, r.c.check("2468", unlockOnSuccess = true))
        assertTrue(r.c.state.value.unlocked)
        assertTrue(excludedTable().isEmpty())
    }

    @Test
    fun aLockRequestedEvenWhileAlreadyLockedStillCountsAgainstACheckInFlight() = runBlocking<Unit> {
        // The session is locked when the check starts; a screen-off during it changes nothing
        // visible, but the check must still not open the session afterwards.
        val r = racing()
        r.c.load()
        assertTrue(r.c.createPin("2468"))
        assertTrue(r.c.setLocked("smb:nas", true))
        r.c.lock(LockReason.MANUAL)
        val before = r.session.lockEpoch
        r.duringHash = { assertFalse(it.onScreenOff()) }
        assertEquals(PinCheckResult.Interrupted, r.c.check("2468", unlockOnSuccess = true))
        assertTrue(r.session.lockEpoch > before)
        assertFalse(r.session.isUnlocked)
    }

    @Test
    fun aRightPinDoesNotOpenWhileTheAppIsNotInFrontOrTheScreenIsOff() = runBlocking<Unit> {
        var inFront = true
        val r = racing(inFront = { inFront })
        r.c.load()
        assertTrue(r.c.createPin("2468"))
        assertTrue(r.c.setLocked("smb:nas", true))
        r.c.lock(LockReason.MANUAL)

        inFront = false
        assertEquals(PinCheckResult.Interrupted, r.c.check("2468", unlockOnSuccess = true))
        assertFalse(r.c.state.value.unlocked)
        assertFalse(r.session.unlock())

        inFront = true
        assertEquals(PinCheckResult.Ok, r.c.check("2468", unlockOnSuccess = true))
        assertTrue(r.c.state.value.unlocked)
    }

    @Test
    fun aCheckThatOnlyVerifiesIsNotInterrupted() = runBlocking<Unit> {
        val r = racing()
        r.c.load()
        assertTrue(r.c.createPin("2468"))
        r.c.lock(LockReason.MANUAL)
        r.duringHash = { it.onScreenOff() }
        // Confirming a change (unlockOnSuccess = false) needs the PIN, not an open session
        assertEquals(PinCheckResult.Ok, r.c.check("2468", unlockOnSuccess = false))
        assertFalse(r.session.isUnlocked)
    }

    @Test
    fun aLockDuringCreateOrChangeKeepsTheNewPinButNotTheSessionOpen() = runBlocking<Unit> {
        val r = racing()
        r.c.load()
        r.duringHash = { it.onScreenOff() }
        assertTrue(r.c.createPin("2468"))
        assertTrue(r.c.state.value.pinSet)
        assertFalse("locked while the PIN was being made", r.c.state.value.unlocked)

        assertEquals(PinCheckResult.Ok, r.c.changePin("2468", "13579"))
        assertFalse(r.c.state.value.unlocked)

        r.duringHash = {}
        assertTrue(r.c.check("2468", unlockOnSuccess = true) is PinCheckResult.Wrong)
        assertEquals(PinCheckResult.Ok, r.c.check("13579", unlockOnSuccess = true))
        assertTrue(r.c.state.value.unlocked)
    }

    @Test
    fun noPinIsCreatedWhileAForgottenPinResetIsUnfinished() = runBlocking<Unit> {
        val c = loaded()
        assertTrue(c.createPin("2468"))
        assertTrue(c.setLocked("smb:nas", true))
        c.beginForgottenPinReset()
        assertTrue(c.state.value.resetPending)
        assertFalse(c.createPin("1357"))
        assertNull(db.privacy().getPin())
        // The source being deleted is left out even with the session open
        c.session.unlock()
        c.syncSession()
        assertTrue(c.state.value.isExcluded("smb:nas"))
        assertEquals(setOf("smb:nas"), excludedTable())

        c.finishForgottenPinReset()
        assertFalse(c.state.value.resetPending)
        assertTrue(db.privacy().listResetPending().isEmpty())
        assertTrue(c.createPin("1357"))
        assertTrue(c.state.value.lockedIds.isEmpty())
    }
}
