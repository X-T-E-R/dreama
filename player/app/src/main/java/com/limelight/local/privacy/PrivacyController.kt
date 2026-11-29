package com.limelight.local.privacy

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns the source privacy state: the stored switches, whether a PIN exists, and the unlock
 * session. Every change goes through one mutex and is written to `privacy_excluded_sources`
 * before the new [state] is published, so Room queries and in-memory filters agree.
 *
 * [monotonic] backs the wrong-PIN cooldown within one run, so moving the wall clock forward
 * does not skip a wait until the app restarts.
 */
class PrivacyController(
    private val repo: PrivacyRepository,
    val session: PrivacySession,
    private val monotonic: () -> Long,
    private val hashDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(PrivacySnapshot.UNLOADED)
    val state: StateFlow<PrivacySnapshot> = _state.asStateFlow()

    private var flags: Map<String, SourcePrivacyFlags> = emptyMap()
    private var pinSet = false
    private var loaded = false
    private var writtenExcluded: Set<String>? = null
    private var monoCooldownUntil = 0L

    suspend fun load() = mutex.withLock {
        flags = repo.loadFlags()
        pinSet = repo.hasPin()
        loaded = true
        publish()
    }

    suspend fun awaitLoaded(): PrivacySnapshot = state.first { it.loaded }

    /** Re-publishes after the session flipped outside the controller (a timer, a broadcast). */
    suspend fun syncSession() = mutex.withLock { if (loaded) publish() }

    suspend fun lock(reason: LockReason) = mutex.withLock {
        session.lock(reason)
        if (loaded) publish()
    }

    /** Checks the idle window; true when it ran out and the session locked. */
    suspend fun checkIdle(): Boolean = mutex.withLock {
        val locked = session.checkIdle()
        if (locked && loaded) publish()
        locked
    }

    suspend fun setHidden(sourceId: String, hidden: Boolean) = mutex.withLock {
        update(sourceId) { it.copy(hidden = hidden) }
    }

    /** Turning protection on needs a PIN to exist; false (and nothing changes) without one. */
    suspend fun setLocked(sourceId: String, locked: Boolean): Boolean = mutex.withLock {
        if (locked && !pinSet) return@withLock false
        update(sourceId) { it.copy(locked = locked) }
        true
    }

    /** Sets both switches at once (used by 忘记密码 for sources that cannot be deleted). */
    suspend fun setFlags(sourceId: String, next: SourcePrivacyFlags) = mutex.withLock {
        update(sourceId) { if (next.locked && !pinSet) next.copy(locked = false) else next }
    }

    /** The source itself is gone: forget its switches too. */
    suspend fun removeSource(sourceId: String) = mutex.withLock {
        if (sourceId !in flags) return@withLock
        flags = flags - sourceId
        repo.removeSource(sourceId)
        publish()
    }

    /**
     * Creates the PIN the first time 需要密码 is turned on. Whoever just chose it is let in,
     * so the session opens. False if [pin] breaks [PinPolicy] or a PIN already exists.
     */
    suspend fun createPin(pin: String): Boolean = mutex.withLock {
        if (!PinPolicy.isValid(pin) || repo.hasPin()) return@withLock false
        val hashed = withContext(hashDispatcher) { PinHasher.hash(pin) }
        repo.setPin(hashed)
        pinSet = true
        monoCooldownUntil = 0L
        session.unlock()
        publish()
        true
    }

    /** Checks [pin]; on [PinCheckResult.Ok] opens the session when [unlockOnSuccess]. */
    suspend fun check(pin: String, unlockOnSuccess: Boolean): PinCheckResult = mutex.withLock {
        val result = checkLocked(pin)
        if (result == PinCheckResult.Ok && unlockOnSuccess) {
            session.unlock()
            publish()
        }
        result
    }

    /** Replaces the PIN after checking [current]; the counters start over. */
    suspend fun changePin(current: String, next: String): PinCheckResult = mutex.withLock {
        require(PinPolicy.isValid(next)) { "new PIN breaks the policy" }
        val result = checkLocked(current)
        if (result != PinCheckResult.Ok) return@withLock result
        val hashed = withContext(hashDispatcher) { PinHasher.hash(next) }
        repo.setPin(hashed)
        monoCooldownUntil = 0L
        session.unlock()
        publish()
        PinCheckResult.Ok
    }

    /** The cooldown left before another PIN may be tried, 0 when none. */
    suspend fun cooldownRemainingMs(): Long = mutex.withLock {
        val stored = repo.attemptState() ?: return@withLock 0L
        maxOf(
            PinAttemptPolicy.remainingCooldownMs(stored, repo.now()),
            (monoCooldownUntil - monotonic()).coerceAtLeast(0L),
        )
    }

    /**
     * 忘记密码, first half: locks the session and removes the PIN, leaving every protected
     * source protected (and so still left out) while the caller deletes them. Returns their ids.
     * With no PIN they cannot be opened any more, and the reset can simply be run again.
     */
    suspend fun beginForgottenPinReset(): Set<String> = mutex.withLock {
        session.lock(LockReason.PIN_RESET)
        repo.clearPin()
        pinSet = false
        monoCooldownUntil = 0L
        publish()
        flags.filterValues { it.locked }.keys
    }

    /**
     * 忘记密码, second half: drops whatever protection is left (sources the caller kept, such
     * as 本机, which it set hidden first). Nothing stays protected without a PIN.
     */
    suspend fun finishForgottenPinReset() = mutex.withLock {
        val stillLocked = flags.filterValues { it.locked }
        if (stillLocked.isEmpty()) return@withLock
        for ((id, f) in stillLocked) {
            val next = f.copy(locked = false)
            flags = if (next.isDefault) flags - id else flags + (id to next)
            repo.setFlags(id, next)
        }
        publish()
    }

    private suspend fun checkLocked(pin: String): PinCheckResult {
        val row = repo.pin() ?: return PinCheckResult.NoPin
        val stored = repo.attemptState() ?: return PinCheckResult.NoPin
        val remaining = maxOf(
            PinAttemptPolicy.remainingCooldownMs(stored, repo.now()),
            (monoCooldownUntil - monotonic()).coerceAtLeast(0L),
        )
        if (remaining > 0L) return PinCheckResult.CoolingDown(remaining)
        val ok = PinPolicy.isValid(pin) &&
            withContext(hashDispatcher) { PinHasher.matches(pin, row.salt, row.iterations, row.hash) }
        if (ok) {
            if (stored != PinAttemptState()) repo.saveAttempts(PinAttemptPolicy.afterSuccess())
            monoCooldownUntil = 0L
            return PinCheckResult.Ok
        }
        val next = PinAttemptPolicy.afterFailure(stored, repo.now())
        repo.saveAttempts(next)
        return if (next.cooldownMs > 0L) {
            monoCooldownUntil = monotonic() + next.cooldownMs
            PinCheckResult.Wrong(attemptsLeft = 0, cooldownMs = next.cooldownMs)
        } else {
            PinCheckResult.Wrong(attemptsLeft = PinAttemptPolicy.attemptsLeftBeforeCooldown(next), cooldownMs = 0L)
        }
    }

    private suspend fun update(sourceId: String, change: (SourcePrivacyFlags) -> SourcePrivacyFlags) {
        val before = flags[sourceId] ?: SourcePrivacyFlags()
        val after = change(before)
        if (after == before) return
        flags = if (after.isDefault) flags - sourceId else flags + (sourceId to after)
        repo.setFlags(sourceId, after)
        publish()
    }

    private suspend fun publish() {
        val snapshot = PrivacySnapshot(loaded = loaded, flags = flags, pinSet = pinSet, unlocked = session.isUnlocked)
        val excluded = snapshot.excludedSourceIds
        if (excluded != writtenExcluded) {
            repo.writeExcluded(excluded)
            writtenExcluded = excluded
        }
        _state.value = snapshot
    }
}
