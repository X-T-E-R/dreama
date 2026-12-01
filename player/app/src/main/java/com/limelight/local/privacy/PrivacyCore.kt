package com.limelight.local.privacy

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The pure parts of source privacy (播放源隐藏与密码): the PIN rules, its slow hash, the
 * wrong-PIN cooldown ladder, the unlock session with its relock triggers, and the snapshot
 * every list in the wall filters by. Nothing here touches Android, so it runs in JVM tests.
 */

/** The app-wide 隐私密码: 4 to 6 ASCII digits, typed on the in-VR keypad. */
object PinPolicy {
    const val MIN_LENGTH = 4
    const val MAX_LENGTH = 6

    fun isValid(pin: CharSequence): Boolean =
        pin.length in MIN_LENGTH..MAX_LENGTH && pin.all { it in '0'..'9' }
}

/**
 * PBKDF2-HMAC-SHA256 over the PIN with a random per-PIN salt. Only the salt, the iteration
 * count and the derived key are ever stored; the PIN itself never leaves the keypad's state.
 *
 * `PBKDF2WithHmacSHA256` is only guaranteed by Android from API 26 and the app's minSdk is 23,
 * so a plain HMAC implementation of RFC 8018 stands in where the provider lacks it. Both give
 * the same bytes (the tests run both against RFC 7914's vector).
 *
 * The work is deliberately slow (about a few hundred ms on the headset), so callers run it off
 * the main thread.
 */
object PinHasher {
    const val ALGORITHM = "PBKDF2-HMAC-SHA256"
    const val ITERATIONS = 120_000
    const val SALT_BYTES = 16
    const val KEY_BYTES = 32

    private const val JCA_NAME = "PBKDF2WithHmacSHA256"

    class Hashed(val iterations: Int, val salt: ByteArray, val hash: ByteArray)

    fun hash(pin: String, random: SecureRandom = SecureRandom()): Hashed {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        return Hashed(ITERATIONS, salt, derive(pin, salt, ITERATIONS, KEY_BYTES))
    }

    /** Constant-time comparison of what [pin] derives to with the stored [expected] key. */
    fun matches(pin: String, salt: ByteArray, iterations: Int, expected: ByteArray): Boolean {
        if (iterations <= 0 || expected.isEmpty()) return false
        val actual = derive(pin, salt, iterations, expected.size)
        return MessageDigest.isEqual(actual, expected)
    }

    fun derive(pin: String, salt: ByteArray, iterations: Int, keyBytes: Int): ByteArray =
        deriveWithProvider(pin, salt, iterations, keyBytes) ?: deriveManually(pin, salt, iterations, keyBytes)

    internal fun deriveWithProvider(pin: String, salt: ByteArray, iterations: Int, keyBytes: Int): ByteArray? {
        val chars = pin.toCharArray()
        val spec = PBEKeySpec(chars, salt, iterations, keyBytes * 8)
        return try {
            SecretKeyFactory.getInstance(JCA_NAME).generateSecret(spec).encoded
        } catch (_: java.security.GeneralSecurityException) {
            null
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
        }
    }

    /** RFC 8018 §5.2 with HMAC-SHA256 as the PRF. The PIN is ASCII, so UTF-8 bytes match JCA's. */
    internal fun deriveManually(pin: String, salt: ByteArray, iterations: Int, keyBytes: Int): ByteArray {
        val password = pin.toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        // An empty key is legal for HMAC but not for SecretKeySpec
        mac.init(SecretKeySpec(if (password.isEmpty()) ByteArray(1) else password, "HmacSHA256"))
        password.fill(0)
        val hLen = mac.macLength
        val blocks = (keyBytes + hLen - 1) / hLen
        val out = ByteArray(keyBytes)
        val u = ByteArray(hLen)
        val t = ByteArray(hLen)
        for (block in 1..blocks) {
            mac.update(salt)
            mac.update(byteArrayOf((block ushr 24).toByte(), (block ushr 16).toByte(), (block ushr 8).toByte(), block.toByte()))
            mac.doFinal(u, 0)
            u.copyInto(t)
            for (i in 1 until iterations) {
                mac.update(u)
                mac.doFinal(u, 0)
                for (j in 0 until hLen) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
            }
            val offset = (block - 1) * hLen
            t.copyInto(out, offset, 0, minOf(hLen, keyBytes - offset))
        }
        u.fill(0)
        t.fill(0)
        return out
    }
}

/** Wrong-PIN bookkeeping, persisted with the hash so a restart does not reset it. */
data class PinAttemptState(
    val failures: Int = 0,
    val cooldownUntilMs: Long = 0L,
    val cooldownMs: Long = 0L,
)

/**
 * Five free tries, then a cooldown after every further wrong PIN: 30 s, 1 min, 5 min, 15 min,
 * 30 min, then an hour each time. A right PIN clears it all.
 */
object PinAttemptPolicy {
    const val FREE_ATTEMPTS = 5
    val COOLDOWN_LADDER_MS: List<Long> = listOf(
        30_000L,
        60_000L,
        5 * 60_000L,
        15 * 60_000L,
        30 * 60_000L,
        60 * 60_000L,
    )

    /**
     * The state with its deadline moved back to `now + cooldownMs` when the wall clock was set
     * back past the cooldown's own length, so turning the clock back cannot stretch a 30 s wait
     * into hours. (Setting the clock forward does skip a wait across restarts; within one run
     * [PrivacyController] also counts on the monotonic clock.)
     */
    fun normalize(state: PinAttemptState, nowMs: Long): PinAttemptState {
        if (state.cooldownUntilMs <= nowMs) return state
        val cap = state.cooldownMs.coerceAtLeast(0L)
        return if (state.cooldownUntilMs - nowMs > cap) state.copy(cooldownUntilMs = nowMs + cap) else state
    }

    fun remainingCooldownMs(state: PinAttemptState, nowMs: Long): Long {
        val s = normalize(state, nowMs)
        return (s.cooldownUntilMs - nowMs).coerceAtLeast(0L)
    }

    fun afterFailure(state: PinAttemptState, nowMs: Long): PinAttemptState {
        val failures = state.failures + 1
        if (failures < FREE_ATTEMPTS) return PinAttemptState(failures = failures)
        val step = (failures - FREE_ATTEMPTS).coerceAtMost(COOLDOWN_LADDER_MS.lastIndex)
        val cooldown = COOLDOWN_LADDER_MS[step]
        return PinAttemptState(failures = failures, cooldownUntilMs = nowMs + cooldown, cooldownMs = cooldown)
    }

    fun afterSuccess(): PinAttemptState = PinAttemptState()

    /** Wrong PINs still allowed before the first cooldown; 0 once cooldowns have started. */
    fun attemptsLeftBeforeCooldown(state: PinAttemptState): Int =
        (FREE_ATTEMPTS - state.failures).coerceAtLeast(0)
}

/** What checking a typed PIN came to. */
sealed interface PinCheckResult {
    data object Ok : PinCheckResult

    /** [attemptsLeft] before the cooldowns start; [cooldownMs] > 0 when this miss started one. */
    data class Wrong(val attemptsLeft: Int, val cooldownMs: Long) : PinCheckResult

    data class CoolingDown(val remainingMs: Long) : PinCheckResult

    data object NoPin : PinCheckResult

    /**
     * The PIN was right, but the session was locked while it was being checked (the headset
     * came off, the app went to the background) or the app is not in front with the screen on:
     * the session stays locked and whatever waited for the PIN does not run.
     */
    data object Interrupted : PinCheckResult
}

enum class LockReason { MANUAL, BACKGROUND, SCREEN_OFF, IDLE, PIN_RESET }

/**
 * One unlock opens every protected source until the app goes to the background, the screen
 * turns off (the headset comes off), the wall sees no input for [idleTimeoutMs], or 立即锁定.
 * [clock] is monotonic (elapsedRealtime on the device) and injected for tests.
 *
 * Checking a PIN takes a few hundred ms. Every lock request bumps [lockEpoch], even one that
 * finds the session already locked, so a check that started before the headset came off cannot
 * open the session after it ([unlock] with the epoch read when the check began). [canUnlockNow]
 * says whether the app is in front with the screen on; no unlock happens otherwise.
 */
class PrivacySession(
    private val clock: () -> Long,
    val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val canUnlockNow: () -> Boolean = { true },
) {
    private val guard = Any()
    private val _unlocked = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

    private var lastInteractionMs = 0L
    private var epoch = 0L

    @Volatile
    var lastLockReason: LockReason? = null
        private set

    val isUnlocked: Boolean get() = _unlocked.value

    /** Bumped by every lock request; read before a PIN check and handed to [unlock]. */
    val lockEpoch: Long get() = synchronized(guard) { epoch }

    /**
     * Opens the session, unless a lock was requested since [sinceEpoch] or the app is not in
     * front with the screen on. True when the session is open afterwards.
     */
    fun unlock(sinceEpoch: Long = lockEpoch): Boolean = synchronized(guard) {
        if (epoch != sinceEpoch || !canUnlockNow()) return false
        lastInteractionMs = clock()
        _unlocked.value = true
        true
    }

    /** True when this call locked a session that was open. */
    fun lock(reason: LockReason): Boolean = synchronized(guard) {
        epoch++
        if (!_unlocked.value) return false
        _unlocked.value = false
        lastLockReason = reason
        true
    }

    /**
     * Wall input. An input that arrives after the idle window has already run out locks instead
     * of extending, so a timer that fired late never lets the session live on.
     */
    fun onInteraction(): Boolean = synchronized(guard) {
        if (!_unlocked.value) return false
        if (clock() - lastInteractionMs >= idleTimeoutMs) return lock(LockReason.IDLE)
        lastInteractionMs = clock()
        false
    }

    /** Locks when the idle window has run out; true when it did. */
    fun checkIdle(): Boolean = synchronized(guard) {
        if (!_unlocked.value) return false
        if (idleRemainingMs() <= 0L) lock(LockReason.IDLE) else false
    }

    fun idleRemainingMs(): Long = synchronized(guard) {
        if (!_unlocked.value) 0L else (idleTimeoutMs - (clock() - lastInteractionMs)).coerceAtLeast(0L)
    }

    fun onAppBackground(): Boolean = lock(LockReason.BACKGROUND)

    fun onScreenOff(): Boolean = lock(LockReason.SCREEN_OFF)

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 10 * 60_000L
    }
}

/**
 * Counts started activities across the app so going to the background (the last one stops,
 * not for a rotation-style recreate) can lock the session. The wall handing over to the
 * player keeps the count above zero: the player starts before the wall stops.
 */
class StartedActivityCounter(private val onBackground: () -> Unit) {
    @Volatile
    private var started = 0

    val count: Int get() = started

    /** Some activity of the app is started (visible). */
    val inForeground: Boolean get() = started > 0

    @Synchronized
    fun onStart() {
        started++
    }

    @Synchronized
    fun onStop(changingConfigurations: Boolean) {
        if (started > 0) started--
        if (started == 0 && !changingConfigurations) onBackground()
    }
}

/** A source's two privacy switches. No stored row means both off (visible, no PIN). */
data class SourcePrivacyFlags(val hidden: Boolean = false, val locked: Boolean = false) {
    val isDefault: Boolean get() = !hidden && !locked
}

/**
 * What the wall filters by right now. Before the stored flags are read ([loaded] false)
 * every source counts as excluded, so nothing protected can flash up during startup.
 *
 * [resetPendingIds] are the sources 忘记密码 is still deleting (persisted, so a reset cut short
 * by the process dying carries on at the next start). They stay left out whatever the session
 * says, and cannot be opened, played or protected again until the reset is done.
 */
data class PrivacySnapshot(
    val loaded: Boolean,
    val flags: Map<String, SourcePrivacyFlags>,
    val pinSet: Boolean,
    val unlocked: Boolean,
    val resetPendingIds: Set<String> = emptySet(),
) {
    val hiddenIds: Set<String> = flags.filterValues { it.hidden }.keys

    /** Sources with 需要密码 on (hidden or not). */
    val lockedIds: Set<String> = flags.filterValues { it.locked }.keys

    /** Hidden sources, those 忘记密码 is deleting, and, while the session is locked, every protected one. */
    val excludedSourceIds: Set<String> =
        (if (unlocked) hiddenIds else hiddenIds + lockedIds) + resetPendingIds

    /** Protected sources that are listed (not hidden) but closed right now: shown with a lock. */
    val lockedVisibleIds: Set<String> = if (unlocked) emptySet() else lockedIds - hiddenIds - resetPendingIds

    /**
     * Sources none of whose own pages (config, plugin logs) may be open right now: every
     * protected one while the session is locked, hidden or not, and those 忘记密码 is deleting.
     */
    val closedSourceIds: Set<String> = (if (unlocked) emptySet() else lockedIds) + resetPendingIds

    /** 忘记密码 has not finished deleting yet. */
    val resetPending: Boolean get() = resetPendingIds.isNotEmpty()

    /**
     * The session locked again, after [before], while something is protected (hidden or not):
     * the wall shuts every sheet and page and goes back to Home. 忘记密码 locks too, but is
     * not this: it takes only the pages of what it deletes.
     */
    fun relockedSince(before: PrivacySnapshot): Boolean =
        before.unlocked && !unlocked && lockedIds.isNotEmpty() && !resetPending

    /**
     * Unattributed plain-text search history and history-based suggestions stay off whenever
     * any source is excluded (hidden, locked while closed, or pending reset) or before the
     * first read: past unattributed queries can name what a hidden or protected source holds.
     */
    val hidesSearchHistory: Boolean
        get() = !loaded || resetPending || excludedSourceIds.isNotEmpty()

    fun flagsFor(sourceId: String): SourcePrivacyFlags = flags[sourceId] ?: SourcePrivacyFlags()

    fun isHidden(sourceId: String): Boolean = flags[sourceId]?.hidden == true

    fun isProtected(sourceId: String): Boolean = flags[sourceId]?.locked == true

    /** 忘记密码 is deleting this source: nothing of it opens or plays. */
    fun isResetPending(sourceId: String): Boolean = sourceId in resetPendingIds

    /** Protected and the session closed: browsing, playing or opening its config needs the PIN. */
    fun isLockedNow(sourceId: String): Boolean = !unlocked && isProtected(sourceId)

    /** Whether aggregated views (Home, Library, Search, continue watching, pickers) skip it. */
    fun isExcluded(sourceId: String): Boolean = !loaded || sourceId in excludedSourceIds

    /** [items] without those from sources the wall leaves out right now; order is kept. */
    inline fun <T> shownOnly(items: Iterable<T>, sourceIdOf: (T) -> String): List<T> =
        items.filterNot { isExcluded(sourceIdOf(it)) }

    /**
     * Whether a playback of [sourceIds] may start: a hidden source, or one being deleted, plays
     * from nowhere; a locked one waits for the PIN. Only meaningful once [loaded].
     */
    fun launchVerdict(sourceIds: Collection<String>): LaunchVerdict = when {
        sourceIds.any { isHidden(it) || isResetPending(it) } -> LaunchVerdict.BLOCKED
        sourceIds.any(::isLockedNow) -> LaunchVerdict.NEEDS_PIN
        else -> LaunchVerdict.PLAY
    }

    companion object {
        val UNLOADED = PrivacySnapshot(loaded = false, flags = emptyMap(), pinSet = false, unlocked = false)
    }
}

/** What [PrivacySnapshot.launchVerdict] says about a playback. */
enum class LaunchVerdict { PLAY, NEEDS_PIN, BLOCKED }
