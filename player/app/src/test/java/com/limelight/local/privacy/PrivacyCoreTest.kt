package com.limelight.local.privacy

import java.security.SecureRandom
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure rules of source privacy: PIN policy and hash, cooldowns, session, snapshot. */
class PrivacyCoreTest {

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    // RFC 7914 §11, the PBKDF2-HMAC-SHA256 vector: P = "passwd", S = "salt", c = 1, dkLen = 64
    private val rfc7914 = hex(
        "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc" +
            "49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783",
    )

    @Test
    fun pinPolicyAcceptsFourToSixAsciiDigitsOnly() {
        assertTrue(PinPolicy.isValid("0000"))
        assertTrue(PinPolicy.isValid("12345"))
        assertTrue(PinPolicy.isValid("987654"))
        assertFalse(PinPolicy.isValid(""))
        assertFalse(PinPolicy.isValid("123"))
        assertFalse(PinPolicy.isValid("1234567"))
        assertFalse(PinPolicy.isValid("12a4"))
        assertFalse(PinPolicy.isValid("12 34"))
        assertFalse(PinPolicy.isValid("١٢٣٤")) // Arabic-Indic digits are digits, but not on the keypad
    }

    @Test
    fun manualPbkdf2MatchesRfc7914Vector() {
        val out = PinHasher.deriveManually("passwd", "salt".toByteArray(), 1, 64)
        assertArrayEquals(rfc7914, out)
    }

    @Test
    fun providerPbkdf2MatchesRfc7914VectorWhereAvailable() {
        val out = PinHasher.deriveWithProvider("passwd", "salt".toByteArray(), 1, 64)
        // A JVM always has PBKDF2WithHmacSHA256; the manual one stands in on old Android only
        assertNotNull(out)
        assertArrayEquals(rfc7914, out)
    }

    @Test
    fun manualAndProviderAgreeOnManyIterationsAndOddKeyLengths() {
        val salt = ByteArray(16) { it.toByte() }
        for (len in listOf(16, 32, 33, 48)) {
            assertArrayEquals(
                PinHasher.deriveWithProvider("2468", salt, 4096, len),
                PinHasher.deriveManually("2468", salt, 4096, len),
            )
        }
    }

    @Test
    fun hashIsSaltedSlowAndVerifiesOnlyTheSamePin() {
        val a = PinHasher.hash("2468")
        assertTrue("at least 100k iterations", a.iterations >= 100_000)
        assertEquals(PinHasher.ITERATIONS, a.iterations)
        assertEquals(PinHasher.SALT_BYTES, a.salt.size)
        assertEquals(PinHasher.KEY_BYTES, a.hash.size)
        assertTrue(PinHasher.matches("2468", a.salt, a.iterations, a.hash))
        assertFalse(PinHasher.matches("2469", a.salt, a.iterations, a.hash))
        assertFalse(PinHasher.matches("24680", a.salt, a.iterations, a.hash))
        // Bad stored rows never match
        assertFalse(PinHasher.matches("2468", a.salt, 0, a.hash))
        assertFalse(PinHasher.matches("2468", a.salt, a.iterations, ByteArray(0)))

        // Same PIN, new salt, different hash: the stored bytes say nothing about the PIN
        val b = PinHasher.hash("2468")
        assertFalse(a.salt.contentEquals(b.salt))
        assertFalse(a.hash.contentEquals(b.hash))
    }

    @Test
    fun hashUsesTheGivenRandomForTheSalt() {
        class Fixed : SecureRandom() {
            override fun nextBytes(bytes: ByteArray) {
                for (i in bytes.indices) bytes[i] = (i * 7).toByte()
            }
        }
        val a = PinHasher.hash("1357", Fixed())
        val b = PinHasher.hash("1357", Fixed())
        assertArrayEquals(ByteArray(PinHasher.SALT_BYTES) { (it * 7).toByte() }, a.salt)
        // Same PIN and salt, same key: the hash is a pure function of them
        assertArrayEquals(a.hash, b.hash)
    }

    @Test
    fun fiveFreeAttemptsThenAnEscalatingCooldown() {
        var s = PinAttemptState()
        val now = 1_000_000L
        for (i in 1..4) {
            s = PinAttemptPolicy.afterFailure(s, now)
            assertEquals(i, s.failures)
            assertEquals(0L, s.cooldownMs)
            assertEquals(0L, PinAttemptPolicy.remainingCooldownMs(s, now))
            assertEquals(5 - i, PinAttemptPolicy.attemptsLeftBeforeCooldown(s))
        }
        val expected = listOf(30_000L, 60_000L, 300_000L, 900_000L, 1_800_000L, 3_600_000L, 3_600_000L, 3_600_000L)
        for (cooldown in expected) {
            s = PinAttemptPolicy.afterFailure(s, now)
            assertEquals(cooldown, s.cooldownMs)
            assertEquals(now + cooldown, s.cooldownUntilMs)
            assertEquals(cooldown, PinAttemptPolicy.remainingCooldownMs(s, now))
            assertEquals(0, PinAttemptPolicy.attemptsLeftBeforeCooldown(s))
        }
        assertEquals(1_000L, PinAttemptPolicy.remainingCooldownMs(s, now + 3_599_000L))
        assertEquals(0L, PinAttemptPolicy.remainingCooldownMs(s, now + 3_600_000L))
        assertEquals(PinAttemptState(), PinAttemptPolicy.afterSuccess())
    }

    @Test
    fun settingTheClockBackCannotStretchACooldown() {
        val s = PinAttemptState(failures = 5, cooldownUntilMs = 10_030_000L, cooldownMs = 30_000L)
        // A day back: the deadline is pulled in to now + the cooldown's own length
        val back = 10_000_000L - 86_400_000L
        val normalized = PinAttemptPolicy.normalize(s, back)
        assertEquals(back + 30_000L, normalized.cooldownUntilMs)
        assertEquals(30_000L, PinAttemptPolicy.remainingCooldownMs(s, back))
        // Within the window nothing changes, and past it there is nothing to wait for
        assertEquals(s, PinAttemptPolicy.normalize(s, 10_010_000L))
        assertEquals(s, PinAttemptPolicy.normalize(s, 10_040_000L))
    }

    @Test
    fun sessionStartsLockedAndOpensOnUnlock() {
        var now = 0L
        val session = PrivacySession(clock = { now })
        assertFalse(session.isUnlocked)
        assertFalse(session.lock(LockReason.MANUAL)) // nothing to lock
        session.unlock()
        assertTrue(session.isUnlocked)
        assertTrue(session.unlocked.value)
        now += 1_000L
        assertTrue(session.lock(LockReason.MANUAL))
        assertEquals(LockReason.MANUAL, session.lastLockReason)
        assertFalse(session.isUnlocked)
    }

    @Test
    fun sessionLocksAfterTenIdleMinutesAndInputKeepsItOpen() {
        var now = 5_000L
        val session = PrivacySession(clock = { now })
        assertEquals(10 * 60_000L, session.idleTimeoutMs)
        session.unlock()

        now += 9 * 60_000L
        assertFalse(session.checkIdle())
        assertEquals(60_000L, session.idleRemainingMs())
        assertFalse(session.onInteraction()) // input restarts the window
        now += 9 * 60_000L
        assertFalse(session.checkIdle())
        assertTrue(session.isUnlocked)

        now += 60_000L
        assertEquals(0L, session.idleRemainingMs())
        assertTrue(session.checkIdle())
        assertFalse(session.isUnlocked)
        assertEquals(LockReason.IDLE, session.lastLockReason)
        assertFalse(session.checkIdle())
    }

    @Test
    fun inputAfterTheIdleWindowLocksInsteadOfExtending() {
        var now = 0L
        val session = PrivacySession(clock = { now }, idleTimeoutMs = 1_000L)
        session.unlock()
        now = 1_500L // the timer has not fired yet, but the window is over
        assertTrue(session.onInteraction())
        assertFalse(session.isUnlocked)
        assertEquals(LockReason.IDLE, session.lastLockReason)
        assertFalse(session.onInteraction())
    }

    @Test
    fun backgroundAndScreenOffLock() {
        var now = 0L
        val session = PrivacySession(clock = { now })
        session.unlock()
        assertTrue(session.onAppBackground())
        assertEquals(LockReason.BACKGROUND, session.lastLockReason)
        assertFalse(session.onAppBackground())

        session.unlock()
        now += 10L
        assertTrue(session.onScreenOff())
        assertEquals(LockReason.SCREEN_OFF, session.lastLockReason)
    }

    @Test
    fun activityCounterReportsBackgroundOnlyWhenTheLastActivityReallyStops() {
        var backgrounds = 0
        val counter = StartedActivityCounter { backgrounds++ }
        counter.onStart() // wall
        counter.onStart() // the player starts before the wall stops
        counter.onStop(changingConfigurations = false)
        assertEquals(0, backgrounds)
        assertEquals(1, counter.count)

        // A recreate (configuration change) is not leaving the app
        counter.onStop(changingConfigurations = true)
        assertEquals(0, backgrounds)
        counter.onStart()

        counter.onStop(changingConfigurations = false)
        assertEquals(1, backgrounds)
        assertEquals(0, counter.count)

        // A stray stop never goes negative
        counter.onStop(changingConfigurations = false)
        assertEquals(0, counter.count)
    }

    @Test
    fun snapshotExcludesHiddenAlwaysAndProtectedWhileLocked() {
        val flags = mapOf(
            "local" to SourcePrivacyFlags(hidden = true),
            "smb:a" to SourcePrivacyFlags(locked = true),
            "plugin:j" to SourcePrivacyFlags(hidden = true, locked = true),
        )
        val locked = PrivacySnapshot(loaded = true, flags = flags, pinSet = true, unlocked = false)
        assertEquals(setOf("local", "plugin:j"), locked.hiddenIds)
        assertEquals(setOf("smb:a", "plugin:j"), locked.lockedIds)
        assertEquals(setOf("local", "smb:a", "plugin:j"), locked.excludedSourceIds)
        // Hidden wins: a hidden protected source gets no lock tile
        assertEquals(setOf("smb:a"), locked.lockedVisibleIds)
        assertTrue(locked.isLockedNow("smb:a"))
        assertFalse(locked.isExcluded("webdav"))
        assertTrue(locked.isExcluded("smb:a"))

        val open = locked.copy(unlocked = true)
        assertEquals(setOf("local", "plugin:j"), open.excludedSourceIds)
        assertTrue(open.lockedVisibleIds.isEmpty())
        assertFalse(open.isLockedNow("smb:a"))
        assertFalse(open.isExcluded("smb:a"))
        assertTrue(open.isExcluded("plugin:j"))
        assertTrue(open.isProtected("plugin:j"))
        assertEquals(SourcePrivacyFlags(), open.flagsFor("webdav"))
    }

    @Test
    fun anUnreadSnapshotExcludesEverything() {
        val s = PrivacySnapshot.UNLOADED
        assertTrue(s.isExcluded("local"))
        assertTrue(s.isExcluded("webdav"))
        assertTrue(s.shownOnly(listOf("local", "webdav")) { it }.isEmpty())
    }

    @Test
    fun shownOnlyKeepsOrderAndDropsExcluded() {
        val s = PrivacySnapshot(
            loaded = true,
            flags = mapOf("b" to SourcePrivacyFlags(hidden = true), "d" to SourcePrivacyFlags(locked = true)),
            pinSet = true,
            unlocked = false,
        )
        assertEquals(listOf("a", "c", "e"), s.shownOnly(listOf("a", "b", "c", "d", "e")) { it })
        assertEquals(listOf("a", "c", "d", "e"), s.copy(unlocked = true).shownOnly(listOf("a", "b", "c", "d", "e")) { it })
    }

    @Test
    fun defaultFlagsMeanVisibleAndUnlocked() {
        assertTrue(SourcePrivacyFlags().isDefault)
        assertFalse(SourcePrivacyFlags(hidden = true).isDefault)
        assertFalse(SourcePrivacyFlags(locked = true).isDefault)
    }

    @Test
    fun anUnlockAsksForTheLockEpochItStartedFrom() {
        val session = PrivacySession(clock = { 0L })
        val started = session.lockEpoch
        // Any lock request in between, even on a session that was already locked, wins
        assertFalse(session.onScreenOff())
        assertFalse(session.unlock(sinceEpoch = started))
        assertFalse(session.isUnlocked)
        assertTrue(session.unlock(sinceEpoch = session.lockEpoch))
        assertTrue(session.isUnlocked)

        val again = session.lockEpoch
        assertTrue(session.onAppBackground())
        assertFalse(session.unlock(sinceEpoch = again))
        assertFalse(session.isUnlocked)
    }

    @Test
    fun noUnlockWhileTheAppIsNotInFront() {
        var inFront = false
        val session = PrivacySession(clock = { 0L }, canUnlockNow = { inFront })
        assertFalse(session.unlock())
        assertFalse(session.isUnlocked)
        inFront = true
        assertTrue(session.unlock())
    }

    @Test
    fun sourcesBeingDeletedAreLeftOutEvenWhenOpenAndNeverPlay() {
        val s = PrivacySnapshot(
            loaded = true,
            flags = mapOf("smb:a" to SourcePrivacyFlags(locked = true), "local" to SourcePrivacyFlags(hidden = true)),
            pinSet = false,
            unlocked = true,
            resetPendingIds = setOf("smb:a", "plugin:gone"),
        )
        assertTrue(s.resetPending)
        assertEquals(setOf("local", "smb:a", "plugin:gone"), s.excludedSourceIds)
        assertTrue(s.lockedVisibleIds.isEmpty())
        assertTrue(s.copy(unlocked = false).lockedVisibleIds.isEmpty())
        assertEquals(LaunchVerdict.BLOCKED, s.launchVerdict(listOf("plugin:gone")))
        assertEquals(LaunchVerdict.BLOCKED, s.launchVerdict(listOf("local")))
        assertEquals(LaunchVerdict.PLAY, s.launchVerdict(listOf("webdav")))
        assertEquals(LaunchVerdict.PLAY, s.launchVerdict(emptyList()))
    }

    @Test
    fun launchVerdictBlocksHiddenAndAsksForThePinOnlyForLocked() {
        val locked = PrivacySnapshot(
            loaded = true,
            flags = mapOf(
                "smb:a" to SourcePrivacyFlags(locked = true),
                "local" to SourcePrivacyFlags(hidden = true),
                "plugin:j" to SourcePrivacyFlags(hidden = true, locked = true),
            ),
            pinSet = true,
            unlocked = false,
        )
        assertEquals(LaunchVerdict.NEEDS_PIN, locked.launchVerdict(listOf("smb:a")))
        assertEquals(LaunchVerdict.BLOCKED, locked.launchVerdict(listOf("local")))
        assertEquals(LaunchVerdict.BLOCKED, locked.launchVerdict(listOf("plugin:j")))
        // Hidden wins over locked when an intent names both
        assertEquals(LaunchVerdict.BLOCKED, locked.launchVerdict(listOf("smb:a", "local")))
        assertEquals(LaunchVerdict.PLAY, locked.launchVerdict(listOf("webdav")))

        val open = locked.copy(unlocked = true)
        assertEquals(LaunchVerdict.PLAY, open.launchVerdict(listOf("smb:a")))
        // Hidden stays blocked however open the session is
        assertEquals(LaunchVerdict.BLOCKED, open.launchVerdict(listOf("local")))
    }

    @Test
    fun searchHistoryIsHiddenWhileAnythingIsLockedOrBeingDeleted() {
        assertTrue("unread", PrivacySnapshot.UNLOADED.hidesSearchHistory)
        val none = PrivacySnapshot(loaded = true, flags = emptyMap(), pinSet = true, unlocked = false)
        assertFalse(none.hidesSearchHistory)
        val hiddenOnly = none.copy(flags = mapOf("local" to SourcePrivacyFlags(hidden = true)))
        assertTrue("Hiding a source also hides search history", hiddenOnly.hidesSearchHistory)
        val locked = none.copy(flags = mapOf("smb:a" to SourcePrivacyFlags(locked = true)))
        assertTrue(locked.hidesSearchHistory)
        assertFalse(locked.copy(unlocked = true).hidesSearchHistory)
        val deleting = none.copy(pinSet = false, unlocked = true, resetPendingIds = setOf("smb:a"))
        assertTrue(deleting.hidesSearchHistory)
    }

    @Test
    fun aHiddenProtectedSourceLockingIsARelockThatClosesItsPages() {
        // The only protected source is hidden: nothing drops out of the wall when it locks
        val open = PrivacySnapshot(
            loaded = true,
            flags = mapOf("plugin:j" to SourcePrivacyFlags(hidden = true, locked = true)),
            pinSet = true,
            unlocked = true,
        )
        val locked = open.copy(unlocked = false)
        assertEquals(emptySet<String>(), locked.excludedSourceIds - open.excludedSourceIds)
        assertTrue(locked.relockedSince(open))
        // Its config pages and the plugin's logs are what has to go
        assertEquals(emptySet<String>(), open.closedSourceIds)
        assertEquals(setOf("plugin:j"), locked.closedSourceIds - open.closedSourceIds)

        val shown = open.copy(flags = mapOf("smb:a" to SourcePrivacyFlags(locked = true)))
        assertTrue(shown.copy(unlocked = false).relockedSince(shown))
    }

    @Test
    fun onlyAnOpenSessionClosingOverSomethingProtectedIsARelock() {
        val hiddenOnly = PrivacySnapshot(
            loaded = true,
            flags = mapOf("local" to SourcePrivacyFlags(hidden = true)),
            pinSet = true,
            unlocked = true,
        )
        assertFalse("nothing protected", hiddenOnly.copy(unlocked = false).relockedSince(hiddenOnly))
        assertEquals(emptySet<String>(), hiddenOnly.copy(unlocked = false).closedSourceIds)

        val protected = hiddenOnly.copy(flags = mapOf("smb:a" to SourcePrivacyFlags(locked = true)), unlocked = false)
        assertFalse("already locked", protected.relockedSince(protected))
        assertFalse("opening", protected.copy(unlocked = true).relockedSince(protected))

        // 忘记密码 locks too, but takes only the pages of what it deletes
        val before = protected.copy(unlocked = true)
        val resetting = before.copy(pinSet = false, unlocked = false, resetPendingIds = setOf("smb:a"))
        assertFalse(resetting.relockedSince(before))
        assertEquals(setOf("smb:a"), resetting.closedSourceIds - before.closedSourceIds)
        // A hidden protected source being deleted closes too, with nothing dropping out
        val hiddenBefore = before.copy(flags = mapOf("plugin:j" to SourcePrivacyFlags(hidden = true, locked = true)))
        val hiddenResetting = hiddenBefore.copy(pinSet = false, unlocked = false, resetPendingIds = setOf("plugin:j"))
        assertFalse(hiddenResetting.relockedSince(hiddenBefore))
        assertEquals(emptySet<String>(), hiddenResetting.excludedSourceIds - hiddenBefore.excludedSourceIds)
        assertEquals(setOf("plugin:j"), hiddenResetting.closedSourceIds - hiddenBefore.closedSourceIds)
    }
}
