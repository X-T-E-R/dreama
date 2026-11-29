package com.limelight.local.library

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.limelight.BuildConfig
import com.limelight.LimeLog
import com.limelight.local.WebDav
import com.limelight.local.plugin.AndroidKeystoreSecretBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/**
 * Exponential backoff tracker shared by TMDB API probing and TMDB image CDN loading:
 * 1 min → 5 min → 30 min → 2 h → 6 h (and 6 h thereafter).
 * Reset on network change, user "重试", or custom base URL update.
 */
class TmdbBackoffTracker(
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private var consecutiveFailures: Int = 0
    private var nextRetryAtMs: Long = 0L

    fun isCoolingDown(nowMs: Long = clock()): Boolean = synchronized(lock) {
        nextRetryAtMs > 0L && nowMs < nextRetryAtMs
    }

    fun nextRetryAtMs(): Long = synchronized(lock) { nextRetryAtMs }

    fun failureCount(): Int = synchronized(lock) { consecutiveFailures }

    /** Records one failed round and returns the new `nextRetryAtMs`. */
    fun recordFailure(nowMs: Long = clock()): Long = synchronized(lock) {
        val idx = consecutiveFailures.coerceAtMost(SCHEDULE_MS.lastIndex)
        consecutiveFailures++
        val delayMs = SCHEDULE_MS[idx]
        nextRetryAtMs = nowMs + delayMs
        nextRetryAtMs
    }

    fun reset() = synchronized(lock) {
        consecutiveFailures = 0
        nextRetryAtMs = 0L
    }

    companion object {
        val SCHEDULE_MS: LongArray = longArrayOf(
            1L * 60 * 1000,      // 1 min
            5L * 60 * 1000,      // 5 min
            30L * 60 * 1000,     // 30 min
            2L * 60 * 60 * 1000, // 2 h
            6L * 60 * 60 * 1000, // 6 h (and every 6 h thereafter)
        )
    }
}

/**
 * Global TMDB request rate limiter (`docs/specs/09-infuse-home.md`):
 * - Token bucket at 4 requests/second (burst 4), max 2 in-flight concurrent requests.
 * - On HTTP 429: waits `Retry-After` (capped at 60 s), halves request rate to 2 req/s for 10 min,
 *   then automatically restores to 4 req/s.
 */
class TmdbRateLimiter(
    private val baseRequestsPerSec: Double = DEFAULT_BASE_RPS,
    private val maxConcurrent: Int = MAX_CONCURRENT_REQUESTS,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleeper: suspend (Long) -> Unit = { ms -> delay(ms) },
) {
    private val concurrency = Semaphore(maxConcurrent)
    private val bucketMutex = Mutex()
    private var tokens: Double = baseRequestsPerSec
    private var lastRefillMs: Long = clock()
    private var throttledUntilMs: Long = 0L
    private var pausedUntilMs: Long = 0L

    internal fun currentRatePerSec(nowMs: Long = clock()): Double =
        if (nowMs < throttledUntilMs) baseRequestsPerSec / 2.0 else baseRequestsPerSec

    suspend fun <T> withPermit(block: suspend () -> T): T {
        acquireToken()
        return concurrency.withPermit {
            block()
        }
    }

    private suspend fun acquireToken() {
        while (true) {
            val waitMs: Long = bucketMutex.withLock {
                val now = clock()
                if (now < lastRefillMs) {
                    lastRefillMs = now
                }
                if (pausedUntilMs - now > MAX_RETRY_AFTER_MS) {
                    pausedUntilMs = now + MAX_RETRY_AFTER_MS
                }
                if (now < pausedUntilMs) {
                    pausedUntilMs - now
                } else {
                    val rate = currentRatePerSec(now)
                    val elapsedMs = (now - lastRefillMs).coerceAtLeast(0L)
                    if (elapsedMs > 0L) {
                        tokens = minOf(rate, tokens + (elapsedMs.toDouble() / 1000.0) * rate)
                        lastRefillMs = now
                    }
                    if (tokens >= 1.0) {
                        tokens -= 1.0
                        0L
                    } else {
                        val needed = 1.0 - tokens
                        ceil((needed / rate) * 1000.0).toLong().coerceAtLeast(1L)
                    }
                }
            }
            if (waitMs <= 0L) return
            sleeper(waitMs)
        }
    }

    /**
     * Records a 429 Too Many Requests response: sets a global pause of [retryAfterMs] (capped to
     * `1..60_000` ms) and halves the token-bucket rate for 10 minutes.
     */
    suspend fun onRateLimited(retryAfterMs: Long): Long {
        val clamped = retryAfterMs.coerceIn(1_000L, MAX_RETRY_AFTER_MS)
        bucketMutex.withLock {
            val now = clock()
            pausedUntilMs = maxOf(pausedUntilMs, now + clamped)
            throttledUntilMs = maxOf(throttledUntilMs, now + THROTTLE_DURATION_MS)
            tokens = 0.0
            lastRefillMs = now
        }
        return clamped
    }

    companion object {
        const val DEFAULT_BASE_RPS = 4.0
        const val MAX_CONCURRENT_REQUESTS = 2
        const val MAX_RETRY_AFTER_MS = 60_000L
        const val THROTTLE_DURATION_MS = 10L * 60 * 1000 // 10 minutes
    }
}

sealed interface TmdbHttpResult {
    data class Success(val body: String) : TmdbHttpResult
    data object NotFound : TmdbHttpResult
    data object KeyMissing : TmdbHttpResult
    data class KeyRejected(val usingUserKey: Boolean) : TmdbHttpResult
    data class Unavailable(val reason: String) : TmdbHttpResult
}

sealed interface TmdbSaveBaseResult {
    data object Saved : TmdbSaveBaseResult
    data class Rejected(val reason: RejectReason) : TmdbSaveBaseResult

    enum class RejectReason {
        INVALID_URL,
        HTTPS_REQUIRED,
        NOT_TMDB_ENDPOINT,
        UNREACHABLE,
    }
}

/**
 * Dedicated HTTP client for TMDB metadata API endpoints (`docs/specs/09-infuse-home.md` P3).
 *
 * Responsibilities:
 * - Supports both v4 Bearer tokens (`eyJ...`) and v3 `api_key` query keys.
 * - Probes `/3/configuration` lazily on first need, caches good base for 24h, handles failover
 *   between user custom base -> `api.tmdb.org` -> `api.themoviedb.org`, and backs off on failure.
 * - Enforces global 4 req/s + max 2 concurrent rate limit, 429 Retry-After (<= 60s) + 10 min
 *   rate halving, and 5xx 2s single retry.
 * - Strictly redacts built-in & user keys via [TmdbLogSanitizer.redact] before ANY log emission
 *   and never installs an OkHttp logging interceptor.
 */
class TmdbClient(
    val config: TmdbConfigStore,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val officialApiBases: List<String> = listOf(
        TmdbConfigStore.DEFAULT_API_BASE_PRIMARY,
        TmdbConfigStore.DEFAULT_API_BASE_FALLBACK,
    ),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleeper: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val rateLimiter: TmdbRateLimiter = TmdbRateLimiter(clock = clock, sleeper = sleeper),
    private val allowLoopbackCustomUrlsForTest: Boolean = false,
    private val logSink: (Int, String) -> Unit = { level, line ->
        when (level) {
            LOG_INFO -> LimeLog.info(line)
            LOG_WARN -> LimeLog.warning(line)
            else -> LimeLog.severe(line)
        }
    },
    private val onClose: (() -> Unit)? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val probeMutex = Mutex()
    private val apiBackoff = TmdbBackoffTracker(clock)
    val imageBackoff = TmdbBackoffTracker(clock)
    private val availabilityListeners = CopyOnWriteArrayList<() -> Unit>()
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    @Volatile
    private var everRequested: Boolean = false

    private val _status = MutableStateFlow(computeInitialStatus())
    val status: StateFlow<TmdbStatus> = _status.asStateFlow()

    private fun computeInitialStatus(): TmdbStatus {
        if (config.effectiveApiKey().isEmpty()) {
            return TmdbStatus.KeyMissing
        }
        val cached = config.getCachedGoodApiBase()
        if (cached != null) {
            val (base, at) = cached
            val candidates = candidateApiBases()
            if (base in candidates && clock() - at < PROBE_CACHE_TTL_MS) {
                return TmdbStatus.Ok(base)
            }
        }
        return TmdbStatus.Idle
    }

    fun addOnBecameAvailableListener(listener: () -> Unit) {
        availabilityListeners += listener
    }

    fun removeOnBecameAvailableListener(listener: () -> Unit) {
        availabilityListeners -= listener
    }

    /** Candidate API base URLs in exact spec order: user custom base -> official primary -> fallback. */
    fun candidateApiBases(): List<String> = buildList {
        config.getCustomApiBaseUrl()?.let { add(it) }
        for (base in officialApiBases) {
            val clean = base.trimEnd('/')
            if (clean !in this) add(clean)
        }
    }

    fun imageBaseUrl(): String = config.effectiveImageBaseUrl()

    /**
     * Resolves an active TMDB API base URL using the 24h cache or a `/3/configuration` probe.
     * Returns `null` when key is missing, rejected (401), or all bases are unreachable/backing off.
     *
     * When [forceProbe] is `true` and [resetBackoff] is `false` (e.g. IO failover inside [getJson]),
     * a failed probe continues escalating [apiBackoff] instead of resetting back to 1 minute; only
     * a successful probe or an explicit user/network reset ([resetBackoff] = `true`) clears backoff.
     */
    suspend fun ensureReady(
        forceProbe: Boolean = false,
        resetBackoff: Boolean = false,
    ): String? = withContext(ioDispatcher) {
        everRequested = true
        val key = config.effectiveApiKey()
        if (key.isEmpty()) {
            _status.value = TmdbStatus.KeyMissing
            return@withContext null
        }

        if (!forceProbe) {
            val curStatus = _status.value
            if (curStatus is TmdbStatus.KeyRejected) {
                return@withContext null
            }
            val now = clock()
            val cached = config.getCachedGoodApiBase()
            if (cached != null && cached.first in candidateApiBases() && now - cached.second < PROBE_CACHE_TTL_MS) {
                if (curStatus !is TmdbStatus.Ok || curStatus.baseUrl != cached.first) {
                    transitionStatus(TmdbStatus.Ok(cached.first))
                }
                return@withContext cached.first
            }
            if (apiBackoff.isCoolingDown(now)) {
                val cur = _status.value
                if (cur !is TmdbStatus.Unreachable) {
                    _status.value = TmdbStatus.Unreachable(apiBackoff.nextRetryAtMs(), candidateApiBases())
                }
                return@withContext null
            }
        }

        probeMutex.withLock {
            val lockedKey = config.effectiveApiKey()
            if (lockedKey.isEmpty()) {
                _status.value = TmdbStatus.KeyMissing
                return@withLock null
            }
            val now = clock()
            if (!forceProbe) {
                val cached = config.getCachedGoodApiBase()
                if (cached != null && cached.first in candidateApiBases() && now - cached.second < PROBE_CACHE_TTL_MS) {
                    transitionStatus(TmdbStatus.Ok(cached.first))
                    return@withLock cached.first
                }
                if (apiBackoff.isCoolingDown(now)) {
                    return@withLock null
                }
            } else {
                if (resetBackoff) {
                    apiBackoff.reset()
                    imageBackoff.reset()
                }
                config.clearCachedGoodApiBase()
            }

            val candidates = candidateApiBases()
            val tried = ArrayList<String>(candidates.size)
            for (base in candidates) {
                tried += base
                when (val outcome = probeSingleBase(base, lockedKey)) {
                    ProbeOutcome.OK -> {
                        val okAt = clock()
                        apiBackoff.reset()
                        config.setCachedGoodApiBase(base, okAt)
                        transitionStatus(TmdbStatus.Ok(base))
                        logSafe(LOG_INFO, "depth3d: tmdb probe succeeded via ${TmdbUrlValidator.displayHost(base)}")
                        return@withLock base
                    }
                    ProbeOutcome.UNAUTHORIZED -> {
                        // 401 -> key is rejected; do NOT try remaining bases
                        config.clearCachedGoodApiBase()
                        val rej = TmdbStatus.KeyRejected(usingUserKey = config.hasUserApiKey())
                        transitionStatus(rej)
                        logSafe(LOG_WARN, "depth3d: tmdb api key rejected (401, userKey=${config.hasUserApiKey()})")
                        return@withLock null
                    }
                    ProbeOutcome.FAILED -> {
                        // Try next candidate
                    }
                }
            }

            val nextRetryAt = apiBackoff.recordFailure(clock())
            config.clearCachedGoodApiBase()
            transitionStatus(TmdbStatus.Unreachable(nextRetryAtMs = nextRetryAt, triedBases = tried))
            logSafe(
                LOG_WARN,
                "depth3d: tmdb probe unreachable after ${tried.size} base(s); next retry in ${(nextRetryAt - clock()).coerceAtLeast(0L) / 1000L}s",
            )
            null
        }
    }

    /** Clears backoff and probes immediately (used by user "重试" button and network recovery). */
    suspend fun retryNow(): TmdbStatus {
        ensureReady(forceProbe = true, resetBackoff = true)
        return _status.value
    }

    /** Called by [ConnectivityManager.NetworkCallback] when network connectivity changes. */
    fun onNetworkChanged() {
        apiBackoff.reset()
        imageBackoff.reset()
        if (!everRequested && _status.value is TmdbStatus.Idle) {
            return
        }
        if (config.effectiveApiKey().isEmpty()) {
            _status.value = TmdbStatus.KeyMissing
            return
        }
        scope.launch {
            ensureReady(forceProbe = true, resetBackoff = true)
        }
    }

    /**
     * Validates a custom TMDB API base URL BEFORE saving (`09-infuse-home.md` & `settings.html#proxy`):
     * - Blank input clears the custom URL (returns to automatic) and resets probe cache.
     * - Non-blank input must pass [TmdbUrlValidator] (`https://`, or LAN private `http://`) AND
     *   pass a live `/3/configuration` probe; if probing fails, nothing is saved.
     */
    suspend fun validateAndSaveCustomApiBase(rawUrl: String): TmdbSaveBaseResult = withContext(ioDispatcher) {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            config.setCustomApiBaseUrl(null)
            config.clearCachedGoodApiBase()
            apiBackoff.reset()
            if (config.effectiveApiKey().isNotEmpty()) {
                ensureReady(forceProbe = true, resetBackoff = true)
            } else {
                _status.value = TmdbStatus.KeyMissing
            }
            return@withContext TmdbSaveBaseResult.Saved
        }

        val validated = when (val v = TmdbUrlValidator.validateCustomBaseUrl(trimmed, allowLoopbackCustomUrlsForTest)) {
            is TmdbUrlValidator.ValidationResult.Valid -> v.normalizedBaseUrl
            is TmdbUrlValidator.ValidationResult.Invalid -> {
                return@withContext TmdbSaveBaseResult.Rejected(
                    if (v.reason == TmdbUrlValidator.Reason.SCHEME_HTTPS_REQUIRED) {
                        TmdbSaveBaseResult.RejectReason.HTTPS_REQUIRED
                    } else {
                        TmdbSaveBaseResult.RejectReason.INVALID_URL
                    },
                )
            }
        }

        val key = config.effectiveApiKey()
        val outcome = probeSingleBase(validated, key, allowUnauthenticated401Proof = key.isEmpty())
        when (outcome) {
            ProbeOutcome.OK -> {
                config.setCustomApiBaseUrl(validated)
                apiBackoff.reset()
                if (key.isNotEmpty()) {
                    config.setCachedGoodApiBase(validated, clock())
                    transitionStatus(TmdbStatus.Ok(validated))
                } else {
                    config.clearCachedGoodApiBase()
                    _status.value = TmdbStatus.KeyMissing
                }
                TmdbSaveBaseResult.Saved
            }
            ProbeOutcome.UNAUTHORIZED -> {
                if (key.isEmpty()) {
                    // Without a key, TMDB /3/configuration returns 401 with status_code=7 JSON,
                    // confirming this is a valid TMDB API proxy.
                    config.setCustomApiBaseUrl(validated)
                    config.clearCachedGoodApiBase()
                    _status.value = TmdbStatus.KeyMissing
                    TmdbSaveBaseResult.Saved
                } else {
                    // Valid TMDB server, but the active key was rejected
                    config.setCustomApiBaseUrl(validated)
                    config.clearCachedGoodApiBase()
                    transitionStatus(TmdbStatus.KeyRejected(usingUserKey = config.hasUserApiKey()))
                    TmdbSaveBaseResult.Saved
                }
            }
            ProbeOutcome.FAILED -> TmdbSaveBaseResult.Rejected(TmdbSaveBaseResult.RejectReason.NOT_TMDB_ENDPOINT)
        }
    }

    /**
     * Validates a custom TMDB image CDN base URL BEFORE saving:
     * - Blank clears back to automatic (`https://image.tmdb.org`).
     * - Non-blank must pass [TmdbUrlValidator] and answer over HTTP/TLS (not connection error / 5xx).
     */
    suspend fun validateAndSaveCustomImageBase(rawUrl: String): TmdbSaveBaseResult = withContext(ioDispatcher) {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            config.setCustomImageBaseUrl(null)
            imageBackoff.reset()
            return@withContext TmdbSaveBaseResult.Saved
        }
        val validated = when (val v = TmdbUrlValidator.validateCustomBaseUrl(trimmed, allowLoopbackCustomUrlsForTest)) {
            is TmdbUrlValidator.ValidationResult.Valid -> v.normalizedBaseUrl
            is TmdbUrlValidator.ValidationResult.Invalid -> {
                return@withContext TmdbSaveBaseResult.Rejected(
                    if (v.reason == TmdbUrlValidator.Reason.SCHEME_HTTPS_REQUIRED) {
                        TmdbSaveBaseResult.RejectReason.HTTPS_REQUIRED
                    } else {
                        TmdbSaveBaseResult.RejectReason.INVALID_URL
                    },
                )
            }
        }
        val reachable = probeImageBase(validated)
        if (!reachable) {
            return@withContext TmdbSaveBaseResult.Rejected(TmdbSaveBaseResult.RejectReason.UNREACHABLE)
        }
        config.setCustomImageBaseUrl(validated)
        imageBackoff.reset()
        TmdbSaveBaseResult.Saved
    }

    /**
     * Saves (encrypted via [SecretBox]) or clears the user's own API key, resets backoff, and
     * refreshes [status] when a key is present. Never logs the raw key.
     */
    suspend fun saveUserApiKey(rawKey: String?): TmdbStatus = withContext(ioDispatcher) {
        val clean = rawKey?.trim()?.takeIf { it.isNotEmpty() }
        config.setUserApiKey(clean)
        config.clearCachedGoodApiBase()
        apiBackoff.reset()
        if (config.effectiveApiKey().isEmpty()) {
            _status.value = TmdbStatus.KeyMissing
            return@withContext _status.value
        }
        ensureReady(forceProbe = true, resetBackoff = true)
        _status.value
    }

    /**
     * Executes a rate-limited TMDB GET request against the active base URL.
     * Handles:
     * - Empty key -> zero HTTP calls (`KeyMissing`).
     * - 429 -> waits `Retry-After` (<= 60s), halves rate for 10 min, retries once.
     * - 5xx -> waits 2s, retries once.
     * - 401 -> marks `KeyRejected`, no retry.
     * - Network / IO error -> clears cached base & re-probes fallback base once before failing.
     */
    suspend fun getJson(
        path: String,
        queryParams: Map<String, String> = emptyMap(),
    ): TmdbHttpResult = withContext(ioDispatcher) {
        everRequested = true
        val key = config.effectiveApiKey()
        if (key.isEmpty()) {
            _status.value = TmdbStatus.KeyMissing
            return@withContext TmdbHttpResult.KeyMissing
        }
        val base = ensureReady(forceProbe = false)
            ?: return@withContext when (val s = _status.value) {
                TmdbStatus.KeyMissing -> TmdbHttpResult.KeyMissing
                is TmdbStatus.KeyRejected -> TmdbHttpResult.KeyRejected(s.usingUserKey)
                else -> TmdbHttpResult.Unavailable("TMDB unreachable")
            }

        var currentBase = base
        var retried429 = false
        var retried5xx = false
        var failedOver = false

        while (true) {
            val req = buildAuthorizedRequest(currentBase, path, queryParams, key)
                ?: return@withContext TmdbHttpResult.Unavailable("Invalid request URL")

            val response = try {
                rateLimiter.withPermit {
                    executeBlockingCall(req)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                logSafe(
                    LOG_WARN,
                    "depth3d: tmdb request IO failure ($path): ${e.javaClass.simpleName}: ${e.message.orEmpty()}",
                )
                if (!failedOver) {
                    failedOver = true
                    config.clearCachedGoodApiBase()
                    val fallbackBase = ensureReady(forceProbe = true, resetBackoff = false)
                    if (fallbackBase != null) {
                        currentBase = fallbackBase
                        continue
                    }
                }
                return@withContext TmdbHttpResult.Unavailable(e.javaClass.simpleName)
            }

            when {
                response.code == 200 -> return@withContext TmdbHttpResult.Success(response.body)
                response.code == 404 -> return@withContext TmdbHttpResult.NotFound
                response.code == 401 -> {
                    config.clearCachedGoodApiBase()
                    val rej = TmdbStatus.KeyRejected(usingUserKey = config.hasUserApiKey())
                    transitionStatus(rej)
                    logSafe(LOG_WARN, "depth3d: tmdb request unauthorized 401 ($path)")
                    return@withContext TmdbHttpResult.KeyRejected(rej.usingUserKey)
                }
                response.code == 429 && !retried429 -> {
                    retried429 = true
                    val retryAfterMs = parseRetryAfterMs(response.retryAfterHeader, clock())
                    val waitMs = rateLimiter.onRateLimited(retryAfterMs)
                    logSafe(LOG_WARN, "depth3d: tmdb rate limited 429 ($path), waiting ${waitMs}ms and halving rate")
                    sleeper(waitMs)
                    continue
                }
                response.code in 500..599 && !retried5xx -> {
                    retried5xx = true
                    logSafe(LOG_WARN, "depth3d: tmdb server error ${response.code} ($path), retrying in ${RETRY_5XX_DELAY_MS}ms")
                    sleeper(RETRY_5XX_DELAY_MS)
                    continue
                }
                else -> {
                    logSafe(
                        LOG_WARN,
                        "depth3d: tmdb request failed HTTP ${response.code} ($path): ${response.body.take(120)}",
                    )
                    return@withContext TmdbHttpResult.Unavailable("HTTP ${response.code}")
                }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        TmdbHttpResult.Unavailable("Unreachable")
    }

    fun close() {
        onClose?.invoke()
    }

    private enum class ProbeOutcome { OK, UNAUTHORIZED, FAILED }

    private data class RawHttpResponse(
        val code: Int,
        val body: String,
        val retryAfterHeader: String?,
    )

    private suspend fun probeSingleBase(
        baseUrl: String,
        apiKey: String,
        allowUnauthenticated401Proof: Boolean = false,
    ): ProbeOutcome {
        val req = buildAuthorizedRequest(baseUrl, "/3/configuration", emptyMap(), apiKey)
            ?: return ProbeOutcome.FAILED
        return try {
            val resp = executeBlockingCall(req)
            when (resp.code) {
                200 -> if (isValidTmdbConfigurationJson(resp.body)) ProbeOutcome.OK else ProbeOutcome.FAILED
                401 -> {
                    if (allowUnauthenticated401Proof) {
                        if (isValidTmdbUnauthorizedJson(resp.body)) ProbeOutcome.UNAUTHORIZED else ProbeOutcome.FAILED
                    } else if (isValidTmdbUnauthorizedJson(resp.body) || resp.body.contains("status_code")) {
                        ProbeOutcome.UNAUTHORIZED
                    } else {
                        // Some non-TMDB proxy requiring its own basic auth 401 -> treat as unauthorized
                        // only for official bases or TMDB-formatted 401; otherwise fail custom probe.
                        if (baseUrl in officialApiBases) ProbeOutcome.UNAUTHORIZED else ProbeOutcome.FAILED
                    }
                }
                else -> {
                    logSafe(
                        LOG_WARN,
                        "depth3d: tmdb probe HTTP ${resp.code} (${TmdbUrlValidator.displayHost(baseUrl)}): ${resp.body.take(100)}",
                    )
                    ProbeOutcome.FAILED
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            logSafe(
                LOG_WARN,
                "depth3d: tmdb probe failed (${TmdbUrlValidator.displayHost(baseUrl)}): ${t.javaClass.simpleName}: ${t.message.orEmpty()}",
            )
            ProbeOutcome.FAILED
        }
    }

    private suspend fun probeImageBase(baseUrl: String): Boolean {
        val url = "${baseUrl.trimEnd('/')}/t/p/".toHttpUrlOrNull() ?: return false
        val req = Request.Builder()
            .url(url)
            .head()
            .header("Accept", "image/*,*/*;q=0.8")
            .build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                // Accept only 2xx or 304 Not Modified on HEAD /t/p/; 4xx, 5xx, and 3xx redirects fail.
                resp.code in 200..299 || resp.code == 304
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            logSafe(
                LOG_WARN,
                "depth3d: tmdb image base probe failed (${TmdbUrlValidator.displayHost(baseUrl)}): ${t.javaClass.simpleName}",
            )
            false
        }
    }

    private fun executeBlockingCall(request: Request): RawHttpResponse {
        httpClient.newCall(request).execute().use { resp ->
            val body = resp.body.string()
            return RawHttpResponse(
                code = resp.code,
                body = body,
                retryAfterHeader = resp.header("Retry-After"),
            )
        }
    }

    private fun buildAuthorizedRequest(
        baseUrl: String,
        path: String,
        queryParams: Map<String, String>,
        apiKey: String,
    ): Request? {
        val cleanBase = baseUrl.trimEnd('/')
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        val parsed = "$cleanBase$cleanPath".toHttpUrlOrNull() ?: return null
        val urlBuilder: HttpUrl.Builder = parsed.newBuilder()
        for ((k, v) in queryParams) {
            if (v.isNotEmpty()) {
                urlBuilder.addQueryParameter(k, v)
            }
        }
        val reqBuilder = Request.Builder().header("Accept", "application/json")
        if (apiKey.isNotEmpty()) {
            if (TmdbConfigStore.isBearerToken(apiKey)) {
                reqBuilder.header("Authorization", "Bearer $apiKey")
            } else {
                urlBuilder.addQueryParameter("api_key", apiKey)
            }
        }
        return reqBuilder.url(urlBuilder.build()).get().build()
    }

    private fun isValidTmdbConfigurationJson(body: String): Boolean {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return false
        val images = root["images"] as? JsonObject ?: return false
        return images.containsKey("secure_base_url") || images.containsKey("base_url")
    }

    private fun isValidTmdbUnauthorizedJson(body: String): Boolean {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return false
        val statusCode = root["status_code"]?.jsonPrimitive?.intOrNull ?: return false
        return statusCode == 7 || statusCode == 3 || statusCode == 10
    }

    private fun transitionStatus(next: TmdbStatus) {
        val prev = _status.value
        _status.value = next
        if (next is TmdbStatus.Ok && prev !is TmdbStatus.Ok) {
            for (listener in availabilityListeners) {
                runCatching { listener() }
            }
        }
    }

    private fun logSafe(level: Int, rawMessage: String) {
        val redacted = TmdbLogSanitizer.redact(rawMessage, config.allKnownSecrets())
        logSink(level, redacted)
    }

    companion object {
        const val PROBE_CONNECT_TIMEOUT_SEC = 5L
        const val PROBE_READ_TIMEOUT_SEC = 10L
        const val PROBE_CACHE_TTL_MS = 24L * 60 * 60 * 1000 // 24 hours
        const val RETRY_5XX_DELAY_MS = 2_000L
        private const val LOG_INFO = 0
        private const val LOG_WARN = 1

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(PROBE_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(PROBE_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

        internal fun parseRetryAfterMs(header: String?, nowMs: Long): Long {
            val raw = header?.trim().orEmpty()
            if (raw.isEmpty()) return 1_000L
            raw.toLongOrNull()?.let { secs ->
                return (secs.coerceAtLeast(1L) * 1000L).coerceAtMost(TmdbRateLimiter.MAX_RETRY_AFTER_MS)
            }
            val parsedEpoch = WebDav.parseHttpDate(raw)
            if (parsedEpoch > 0L) {
                val delta = (parsedEpoch - nowMs).coerceIn(1_000L, TmdbRateLimiter.MAX_RETRY_AFTER_MS)
                return delta
            }
            return 1_000L
        }

        @Volatile
        private var instance: TmdbClient? = null

        fun getIfInitialized(): TmdbClient? = instance

        fun get(context: Context): TmdbClient = instance ?: synchronized(this) {
            instance ?: createAppSingleton(context.applicationContext).also { instance = it }
        }

        private fun createAppSingleton(app: Context): TmdbClient {
            val prefs = app.getSharedPreferences(SharedPrefsTmdbKeyValueStore.PREFS_NAME, Context.MODE_PRIVATE)
            val store = TmdbConfigStore(
                kv = SharedPrefsTmdbKeyValueStore(prefs),
                secretBox = AndroidKeystoreSecretBox(TmdbConfigStore.KEYSTORE_ALIAS),
                builtInApiKey = BuildConfig.TMDB_API_KEY,
            )
            var cleanupCallback: (() -> Unit)? = null
            lateinit var client: TmdbClient
            client = TmdbClient(
                config = store,
                onClose = { cleanupCallback?.invoke() },
            )
            cleanupCallback = registerNetworkCallback(app) {
                client.onNetworkChanged()
            }
            return client
        }

        private fun registerNetworkCallback(app: Context, onChanged: () -> Unit): (() -> Unit)? {
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            var initialSeen = false
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!initialSeen) {
                        initialSeen = true
                        return
                    }
                    onChanged()
                }
            }
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val registered = runCatching {
                cm.registerNetworkCallback(req, callback)
                true
            }.getOrDefault(false)
            if (!registered) return null
            return {
                runCatching { cm.unregisterNetworkCallback(callback) }
            }
        }
    }
}
