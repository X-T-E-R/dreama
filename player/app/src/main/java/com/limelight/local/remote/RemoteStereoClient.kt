package com.limelight.local.remote

import com.limelight.LimeLog
import com.limelight.local.WebDav
import com.limelight.preferences.PreferenceConfiguration
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class OffloadHealthResult(
    val ok: Boolean,
    val gpu: String = "",
    val dav2Ready: Boolean = false,
    val pro2Ready: Boolean = false,
    val error: String = "",
    val defaultEngineId: String? = null,
    val engines: List<RemoteEngineDescriptor> = emptyList(),
)

data class OffloadStartResult(
    val ok: Boolean,
    val streamUrl: String = "",
    val sessionId: String = "",
    val stereo: String = "sbs",
    val error: String = "",
    val codec: String = RemoteStereoClient.DEFAULT_CODEC,
    val audioTrackIndex: Int = 0,
    val audioTracks: Int = 0,
    val inpaint: Boolean = false,
    val engine: String = "",
    val generation: Long = 0L,
    val durationMs: Long = 0L,
    val httpStatusCode: Int = 0,
    val vsrMode: String = PreferenceConfiguration.DEFAULT_VR_REMOTE_VSR_MODE,
    val vfiMode: String = PreferenceConfiguration.DEFAULT_VR_REMOTE_VFI_MODE,
    val hasAudio: Boolean = false,
    val separateAudioAccepted: Boolean = false,
)

/** Latest-wins parameter payload pushed to an active remote GPU stereo session. */
data class OffloadParamSnapshot @JvmOverloads constructor(
    val host: String,
    val sessionId: String,
    val multiplier: Float,
    val convergence: Float,
    val engine: String,
    val inpaint: Boolean = false,
    val authToken: String = "",
    val vsrMode: String? = null,
    val vfiMode: String? = null,
)

/**
 * Single-thread conflated parameter pusher for remote GPU live tuning.
 *
 * Rapid slider drags overwrite [pending] in place instead of spawning concurrent threads,
 * guaranteeing strict FIFO ordering, zero out-of-order bounce-back, and delivery of the
 * exact final resting value once the in-flight request returns.
 */
class OffloadParamConflater(
    private val sender: (OffloadParamSnapshot) -> Unit = { snap ->
        RemoteStereoClient.updateParams(
            host = snap.host,
            sessionId = snap.sessionId,
            multiplier = snap.multiplier,
            convergence = snap.convergence,
            engine = snap.engine,
            inpaint = snap.inpaint,
            authToken = snap.authToken,
            vsrMode = snap.vsrMode,
            vfiMode = snap.vfiMode,
        )
    },
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dreama-remote-stereo-params").apply { isDaemon = true }
    },
    private val ownsExecutor: Boolean = true,
) : Closeable {
    private val pending = AtomicReference<OffloadParamSnapshot?>(null)
    private val scheduled = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    fun submit(snapshot: OffloadParamSnapshot) {
        if (closed.get()) return
        pending.set(snapshot)
        scheduleDrainIfNeeded()
    }

    /** Drops any queued parameter update (e.g. when switching episodes or stopping a session). */
    fun clearPending() {
        pending.set(null)
    }

    private fun scheduleDrainIfNeeded() {
        if (closed.get() || !scheduled.compareAndSet(false, true)) return
        try {
            executor.execute { drainLoop() }
        } catch (_: Throwable) {
            scheduled.set(false)
        }
    }

    private fun drainLoop() {
        try {
            while (!closed.get()) {
                val next = pending.getAndSet(null)
                if (next == null) {
                    scheduled.set(false)
                    if (!closed.get() && pending.get() != null && scheduled.compareAndSet(false, true)) {
                        continue
                    }
                    return
                }
                try {
                    sender(next)
                } catch (_: Throwable) {
                    // Best-effort live tuning push; continue draining any newer snapshot
                }
            }
        } finally {
            if (closed.get()) {
                scheduled.set(false)
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pending.set(null)
        if (ownsExecutor) {
            executor.shutdownNow()
        }
    }
}

/**
 * Hardware-agnostic client for offloading stereo 3D synthesis to a user-configured remote GPU
 * `stereo-server` endpoint.
 *
 * Wire contract (`25 §6`):
 * - `GET  /health` -> `{ok, gpu, default_engine?, supported_codecs?, engines: {<wireId>: {label, ready}}}`
 * - `POST /session/start` -> `{url, headers, startMs, engine, multiplier, convergence, codec, audioTrackIndex, inpaint}`
 * - `POST /session/<sessionId>/seek` -> `{positionMs}` (falls back to `startSession` on 404/405/501)
 * - `POST /session/<sessionId>/params` -> `{multiplier, convergence, engine, inpaint?}`
 * - `POST /session/stop` -> `{sessionId}`
 *
 * Security & discovery guarantees:
 * - Empty host returns `host_not_configured` immediately without making any network call.
 * - Optional `authToken` is forwarded via both `Authorization: Bearer` and `X-Stereo-Token` only to
 *   the configured stereo server origin (never injected into upstream source `headers`).
 * - Returned `streamUrl` (relative path or absolute URL) is validated against `http`/`https` and
 *   strict same-origin (`scheme`, `host`, `port`) matching the configured server base URL.
 * - Health checks populate [RemoteStereoDiscovery] cache and select the server's ready
 *   `default_engine` when the requested engine is not ready.
 */
object RemoteStereoClient {
    const val CODEC_HEVC = "hevc"
    const val CODEC_H264 = "h264"
    const val DEFAULT_CODEC = CODEC_HEVC
    const val ERR_HOST_NOT_CONFIGURED = "host_not_configured"
    const val ERR_INVALID_STREAM_URL = "invalid_stream_url_origin"
    const val ERR_DUAL_STREAM_NOT_SUPPORTED = "dual_stream_not_supported"

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val client by lazy {
        WebDav.newOriginScopedClientBuilder(null)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    @JvmStatic
    fun normalizeCodec(codec: String?): String {
        val raw = codec?.trim()?.lowercase().orEmpty()
        return if (raw == CODEC_H264 || raw == "avc" || raw == "avc1") CODEC_H264 else CODEC_HEVC
    }

    @JvmStatic
    fun shouldFallbackHevcToH264(
        errorCode: Int,
        activeCodec: String?,
        fallbackAlreadyUsed: Boolean,
        rendererMimeType: String? = null,
    ): Boolean {
        if (fallbackAlreadyUsed) return false
        if (normalizeCodec(activeCodec) != CODEC_HEVC) return false
        if (errorCode !in 4001..4005) return false
        if (!rendererMimeType.isNullOrBlank() && !rendererMimeType.startsWith("video/", ignoreCase = true)) {
            return false
        }
        return true
    }

    @JvmStatic
    fun isRemoteEngine(engine: String?): Boolean =
        PreferenceConfiguration.isRemoteRenderEngine(engine)

    @JvmStatic
    fun toWireEngine(engine: String?): String {
        val wire = PreferenceConfiguration.extractRemoteEngineWireId(engine)
        if (wire.isNotEmpty()) return wire
        return when (engine?.trim()) {
            "depth_pro_2_s", "depth_pro2" -> "depth_pro_2_s"
            else -> "ultimate_dav2"
        }
    }

    @JvmStatic
    fun toCanonicalClientEngine(wireOrClientEngine: String?, fallback: String): String {
        val raw = wireOrClientEngine?.trim().orEmpty()
        if (raw.isEmpty()) return PreferenceConfiguration.normalizeRenderEngine(fallback)
        val prefixed = if (raw.startsWith(PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_PREFIX, ignoreCase = true)
            || raw.equals(PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL, ignoreCase = true)
        ) {
            raw
        } else {
            "${PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_PREFIX}$raw"
        }
        val norm = PreferenceConfiguration.normalizeRenderEngine(prefixed)
        return if (norm == PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL &&
            !raw.equals(PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL, ignoreCase = true)
        ) {
            PreferenceConfiguration.normalizeRenderEngine(fallback)
        } else {
            norm
        }
    }

    @JvmStatic
    fun engineDisplayLabel(engine: String?): String {
        if (!PreferenceConfiguration.isRemoteRenderEngine(engine)) {
            return when (engine?.trim()) {
                "ultimate_dav2" -> RemoteStereoDiscovery.defaultLabelForWireId("ultimate_dav2")
                "depth_pro_2_s", "depth_pro2" -> RemoteStereoDiscovery.defaultLabelForWireId("depth_pro_2_s")
                else -> "头显本地"
            }
        }
        val wire = PreferenceConfiguration.extractRemoteEngineWireId(engine)
        return RemoteStereoDiscovery.defaultLabelForWireId(wire)
    }

    /**
     * Resolves a relative or absolute [rawStreamUrl] returned by the stereo server and verifies
     * that it uses `http`/`https` and matches the exact `(scheme, host, port)` origin of [baseUrl].
     * Returns null on malformed, non-HTTP(S), or cross-origin URLs.
     */
    @JvmStatic
    fun resolveAndValidateStreamUrl(baseUrl: String, rawStreamUrl: String?): String? {
        val base = baseUrl.trim().toHttpUrlOrNull() ?: return null
        if (base.scheme != "http" && base.scheme != "https") return null
        val trimmed = rawStreamUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val resolved = base.resolve(trimmed) ?: return null
        if (resolved.scheme != "http" && resolved.scheme != "https") return null
        if (!resolved.scheme.equals(base.scheme, ignoreCase = true)) return null
        if (!resolved.host.equals(base.host, ignoreCase = true)) return null
        if (resolved.port != base.port) return null
        return resolved.toString()
    }

    /** Builds isolated HTTP headers for ExoPlayer's GET TS request (server token only, zero origin cookies). */
    @JvmStatic
    fun buildStreamAuthHeaders(authToken: String?): Map<String, String> {
        val clean = authToken?.trim().orEmpty()
        if (clean.isEmpty()) return emptyMap()
        return mapOf(
            "Authorization" to "Bearer $clean",
            "X-Stereo-Token" to clean,
        )
    }

    private fun Request.Builder.applyServerToken(authToken: String?): Request.Builder {
        val clean = authToken?.trim().orEmpty()
        if (clean.isNotEmpty()) {
            header("Authorization", "Bearer $clean")
            header("X-Stereo-Token", clean)
        }
        return this
    }

    private data class CachedHealth(
        val snapshot: RemoteHostDiscoverySnapshot,
        val authFingerprint: Int,
        val cachedAtMs: Long,
    )

    private const val HEALTH_CACHE_TTL_MS = 15_000L
    private val healthCache = ConcurrentHashMap<String, CachedHealth>()

    @JvmStatic
    @JvmOverloads
    fun invalidateHealthCache(rawHost: String? = null) {
        if (rawHost == null) {
            healthCache.clear()
        } else {
            val baseUrl = PreferenceConfiguration.normalizeOffloadHost(rawHost)
            if (baseUrl.isNotEmpty()) healthCache.remove(baseUrl)
        }
        RemoteStereoDiscovery.invalidate(rawHost)
    }

    /**
     * Probes `/health` via [RemoteStereoDiscovery.probeNow] so discovery cache is always kept
     * warm and consistent with `:9978` settings UI.
     */
    @JvmStatic
    @JvmOverloads
    fun checkHealth(host: String?, authToken: String? = null): OffloadHealthResult {
        val baseUrl = PreferenceConfiguration.normalizeOffloadHost(host)
        if (baseUrl.isEmpty()) {
            return OffloadHealthResult(ok = false, error = ERR_HOST_NOT_CONFIGURED)
        }
        val snap = RemoteStereoDiscovery.probeNow(baseUrl, authToken)
        healthCache[baseUrl] = CachedHealth(
            snapshot = snap,
            authFingerprint = authToken?.trim().orEmpty().hashCode(),
            cachedAtMs = System.currentTimeMillis(),
        )
        return OffloadHealthResult(
            ok = snap.reachable,
            gpu = snap.gpuName.orEmpty(),
            dav2Ready = snap.engines.any { it.wireId == "ultimate_dav2" && it.ready },
            pro2Ready = snap.engines.any { it.wireId == "depth_pro_2_s" && it.ready },
            error = snap.error.orEmpty(),
            defaultEngineId = snap.defaultEngineId,
            engines = snap.engines,
        )
    }

    /**
     * Picks the wire engine to request against [host] using only the passive health cache
     * populated by prior [checkHealth] calls (never fires an unsolicited background `/health`
     * probe during `startSession`). If cached capabilities know the requested engine is
     * unavailable (`ready == false`) while the server advertises a ready `defaultEngineId`,
     * returns that ready fallback instead of sending a guaranteed-failing ID.
     */
    @JvmStatic
    fun resolveRequestedEngineForHost(
        host: String?,
        requestedEngine: String,
        authToken: String? = null,
    ): String {
        val normReq = PreferenceConfiguration.normalizeRenderEngine(requestedEngine)
        val baseUrl = PreferenceConfiguration.normalizeOffloadHost(host)
        if (baseUrl.isEmpty()) return normReq
        val hit = healthCache[baseUrl] ?: return normReq
        val tokenHash = authToken?.trim().orEmpty().hashCode()
        if (hit.authFingerprint != tokenHash) return normReq
        if (System.currentTimeMillis() - hit.cachedAtMs > HEALTH_CACHE_TTL_MS) return normReq
        val snap = hit.snapshot
        if (!snap.reachable || snap.engines.isEmpty()) return normReq
        val match = snap.engines.firstOrNull { it.id == normReq }
        if (match != null && match.ready) return normReq
        return snap.defaultEngineId ?: normReq
    }

    private const val MAX_CONTROL_RESPONSE_BYTES = 64 * 1024L

    private fun readBoundedBody(resp: okhttp3.Response): String {
        val source = resp.body.source()
        val buf = okio.Buffer()
        var remaining = MAX_CONTROL_RESPONSE_BYTES
        while (remaining > 0L) {
            val read = source.read(buf, remaining)
            if (read == -1L) break
            remaining -= read
        }
        return buf.readUtf8()
    }

    private fun isCachedDualStreamExplicitlyUnsupported(baseUrl: String, authToken: String?): Boolean {
        val hit = healthCache[baseUrl] ?: return false
        val tokenHash = authToken?.trim().orEmpty().hashCode()
        if (hit.authFingerprint != tokenHash) return false
        if (System.currentTimeMillis() - hit.cachedAtMs > HEALTH_CACHE_TTL_MS) return false
        return hit.snapshot.reachable && !hit.snapshot.dualStreamDash
    }

    @JvmStatic
    @JvmOverloads
    fun startSession(
        host: String?,
        url: String,
        headers: Map<String, String>?,
        startMs: Long,
        engine: String,
        multiplier: Float,
        convergence: Float,
        codec: String = DEFAULT_CODEC,
        audioTrackIndex: Int = 0,
        inpaint: Boolean = false,
        authToken: String? = null,
        vsrMode: String = PreferenceConfiguration.DEFAULT_VR_REMOTE_VSR_MODE,
        vfiMode: String = PreferenceConfiguration.DEFAULT_VR_REMOTE_VFI_MODE,
        backupUrls: List<String> = emptyList(),
        audioUrl: String? = null,
        audioBackupUrls: List<String> = emptyList(),
        audioHeaders: Map<String, String>? = null,
    ): OffloadStartResult {
        val baseUrl = PreferenceConfiguration.normalizeOffloadHost(host)
        if (baseUrl.isEmpty()) {
            return OffloadStartResult(false, error = ERR_HOST_NOT_CONFIGURED)
        }
        if (url.isBlank()) {
            return OffloadStartResult(false, error = "empty_source_url")
        }
        val cleanAudioUrl = audioUrl?.trim()?.takeIf(String::isNotEmpty)
        if (cleanAudioUrl != null && isCachedDualStreamExplicitlyUnsupported(baseUrl, authToken)) {
            return OffloadStartResult(false, error = ERR_DUAL_STREAM_NOT_SUPPORTED)
        }
        val effectiveClientEngine = resolveRequestedEngineForHost(baseUrl, engine, authToken)
        val wireEngine = toWireEngine(effectiveClientEngine)
        val wireCodec = normalizeCodec(codec)
        val wireAudioTrack = audioTrackIndex.coerceAtLeast(0)
        val cleanBackups = backupUrls.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct()
        val cleanAudioBackups = audioBackupUrls.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct()
        val payload = JSONObject().apply {
            put("url", url)
            val hdrObj = JSONObject()
            headers?.forEach { (k, v) -> if (k.isNotBlank()) hdrObj.put(k, v) }
            put("headers", hdrObj)
            if (cleanBackups.isNotEmpty()) {
                put("backupUrls", JSONArray(cleanBackups))
            }
            if (cleanAudioUrl != null) {
                put("audioUrl", cleanAudioUrl)
                if (cleanAudioBackups.isNotEmpty()) {
                    put("audioBackupUrls", JSONArray(cleanAudioBackups))
                }
                if (audioHeaders != null) {
                    val aHdrObj = JSONObject()
                    audioHeaders.forEach { (k, v) -> if (k.isNotBlank()) aHdrObj.put(k, v) }
                    put("audioHeaders", aHdrObj)
                }
            }
            put("startMs", startMs.coerceAtLeast(0L))
            put("engine", wireEngine)
            put("multiplier", multiplier.coerceIn(0f, 5f).toDouble())
            put("convergence", convergence.coerceIn(-1f, 1f).toDouble())
            put("codec", wireCodec)
            put("audioTrackIndex", wireAudioTrack)
            put("inpaint", inpaint)
            val normVsr = PreferenceConfiguration.normalizeVsrMode(vsrMode)
            val normVfi = PreferenceConfiguration.normalizeVfiMode(vfiMode)
            if (normVsr != PreferenceConfiguration.DEFAULT_VR_REMOTE_VSR_MODE) {
                put("vsrMode", normVsr)
            }
            if (normVfi != PreferenceConfiguration.DEFAULT_VR_REMOTE_VFI_MODE) {
                put("vfiMode", normVfi)
            }
        }
        return try {
            val req = Request.Builder()
                .url("$baseUrl/session/start")
                .applyServerToken(authToken)
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = readBoundedBody(resp)
                if (!resp.isSuccessful) {
                    return OffloadStartResult(
                        ok = false,
                        error = classifyHttpError(
                            resp.code,
                            raw,
                            resp.header("WWW-Authenticate"),
                            resp.header("X-Stereo-Error-Code"),
                        ),
                        httpStatusCode = resp.code,
                    )
                }
                val parsed = parseSessionResponse(
                    baseUrl = baseUrl,
                    rawJson = raw,
                    fallbackSessionId = "",
                    fallbackCodec = wireCodec,
                    fallbackAudioIdx = wireAudioTrack,
                    fallbackInpaint = inpaint,
                    fallbackEngine = effectiveClientEngine,
                    httpStatusCode = resp.code,
                )
                if (parsed.ok && cleanAudioUrl != null && !parsed.separateAudioAccepted) {
                    if (parsed.sessionId.isNotBlank()) {
                        stopSession(baseUrl, parsed.sessionId, authToken, parsed.generation)
                    }
                    return OffloadStartResult(
                        ok = false,
                        error = ERR_DUAL_STREAM_NOT_SUPPORTED,
                        httpStatusCode = resp.code,
                    )
                }
                parsed
            }
        } catch (t: Throwable) {
            LimeLog.warning("RemoteStereoClient startSession failed ($baseUrl): ${t.message}")
            OffloadStartResult(false, error = t.message ?: "unreachable")
        }
    }

    @JvmStatic
    @JvmOverloads
    fun seekSession(
        host: String?,
        sessionId: String?,
        positionMs: Long,
        fallbackUrl: String? = null,
        fallbackHeaders: Map<String, String>? = null,
        fallbackEngine: String? = null,
        fallbackMultiplier: Float = 1.0f,
        fallbackConvergence: Float = 0.0f,
        fallbackCodec: String = DEFAULT_CODEC,
        fallbackAudioTrackIndex: Int = 0,
        fallbackInpaint: Boolean = false,
        authToken: String? = null,
        fallbackVsrMode: String = PreferenceConfiguration.DEFAULT_VR_REMOTE_VSR_MODE,
        fallbackVfiMode: String = PreferenceConfiguration.DEFAULT_VR_REMOTE_VFI_MODE,
        fallbackBackupUrls: List<String> = emptyList(),
        fallbackAudioUrl: String? = null,
        fallbackAudioBackupUrls: List<String> = emptyList(),
        fallbackAudioHeaders: Map<String, String>? = null,
    ): OffloadStartResult {
        val baseUrl = PreferenceConfiguration.normalizeOffloadHost(host)
        if (baseUrl.isEmpty()) {
            return OffloadStartResult(false, error = ERR_HOST_NOT_CONFIGURED)
        }
        val targetMs = positionMs.coerceAtLeast(0L)
        val effEngine = fallbackEngine ?: PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2
        val cleanFallbackAudioUrl = fallbackAudioUrl?.trim()?.takeIf(String::isNotEmpty)
        if (sessionId.isNullOrBlank()) {
            return if (!fallbackUrl.isNullOrBlank()) {
                startSession(
                    host = baseUrl,
                    url = fallbackUrl,
                    headers = fallbackHeaders,
                    startMs = targetMs,
                    engine = effEngine,
                    multiplier = fallbackMultiplier,
                    convergence = fallbackConvergence,
                    codec = fallbackCodec,
                    audioTrackIndex = fallbackAudioTrackIndex,
                    inpaint = fallbackInpaint,
                    authToken = authToken,
                    vsrMode = fallbackVsrMode,
                    vfiMode = fallbackVfiMode,
                    backupUrls = fallbackBackupUrls,
                    audioUrl = cleanFallbackAudioUrl,
                    audioBackupUrls = fallbackAudioBackupUrls,
                    audioHeaders = fallbackAudioHeaders,
                )
            } else {
                OffloadStartResult(false, error = "missing_session_id")
            }
        }
        val payload = JSONObject().put("positionMs", targetMs)
        var shouldFallbackToStart = false
        try {
            val req = Request.Builder()
                .url("$baseUrl/session/$sessionId/seek")
                .applyServerToken(authToken)
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = readBoundedBody(resp)
                if (resp.code == 404 || resp.code == 405 || resp.code == 501) {
                    shouldFallbackToStart = true
                } else if (!resp.isSuccessful) {
                    return OffloadStartResult(
                        ok = false,
                        error = classifyHttpError(
                            resp.code,
                            raw,
                            resp.header("WWW-Authenticate"),
                            resp.header("X-Stereo-Error-Code"),
                        ),
                        httpStatusCode = resp.code,
                    )
                } else {
                    val parsed = parseSessionResponse(
                        baseUrl = baseUrl,
                        rawJson = raw,
                        fallbackSessionId = sessionId,
                        fallbackCodec = fallbackCodec,
                        fallbackAudioIdx = fallbackAudioTrackIndex,
                        fallbackInpaint = fallbackInpaint,
                        fallbackEngine = effEngine,
                        httpStatusCode = resp.code,
                    )
                    if (parsed.ok && cleanFallbackAudioUrl != null && !parsed.separateAudioAccepted) {
                        val sidToStop = parsed.sessionId.ifBlank { sessionId }
                        stopSession(baseUrl, sidToStop, authToken, parsed.generation)
                        return OffloadStartResult(
                            ok = false,
                            error = ERR_DUAL_STREAM_NOT_SUPPORTED,
                            httpStatusCode = resp.code,
                        )
                    }
                    return parsed
                }
            }
        } catch (t: Throwable) {
            LimeLog.warning("RemoteStereoClient seekSession failed ($baseUrl): ${t.message}")
            return OffloadStartResult(false, error = t.message ?: "unreachable")
        }
        if (shouldFallbackToStart && !fallbackUrl.isNullOrBlank()) {
            stopSession(baseUrl, sessionId, authToken)
            return startSession(
                host = baseUrl,
                url = fallbackUrl,
                headers = fallbackHeaders,
                startMs = targetMs,
                engine = effEngine,
                multiplier = fallbackMultiplier,
                convergence = fallbackConvergence,
                codec = fallbackCodec,
                audioTrackIndex = fallbackAudioTrackIndex,
                inpaint = fallbackInpaint,
                authToken = authToken,
                vsrMode = fallbackVsrMode,
                vfiMode = fallbackVfiMode,
                backupUrls = fallbackBackupUrls,
                audioUrl = cleanFallbackAudioUrl,
                audioBackupUrls = fallbackAudioBackupUrls,
                audioHeaders = fallbackAudioHeaders,
            )
        }
        return OffloadStartResult(false, error = "seek_not_supported", httpStatusCode = 404)
    }

    @JvmStatic
    @JvmOverloads
    fun updateParams(
        host: String?,
        sessionId: String?,
        multiplier: Float,
        convergence: Float,
        engine: String?,
        inpaint: Boolean? = null,
        authToken: String? = null,
        vsrMode: String? = null,
        vfiMode: String? = null,
    ): Boolean {
        if (sessionId.isNullOrBlank()) return false
        val baseUrl = PreferenceConfiguration.normalizeOffloadHost(host)
        if (baseUrl.isEmpty()) return false
        val payload = JSONObject().apply {
            put("multiplier", multiplier.coerceIn(0f, 5f).toDouble())
            put("convergence", convergence.coerceIn(-1f, 1f).toDouble())
            if (!engine.isNullOrBlank()) {
                put("engine", toWireEngine(engine))
            }
            if (inpaint != null) {
                put("inpaint", inpaint)
            }
            if (!vsrMode.isNullOrBlank()) {
                put("vsrMode", PreferenceConfiguration.normalizeVsrMode(vsrMode))
            }
            if (!vfiMode.isNullOrBlank()) {
                put("vfiMode", PreferenceConfiguration.normalizeVfiMode(vfiMode))
            }
        }
        return try {
            val req = Request.Builder()
                .url("$baseUrl/session/$sessionId/params")
                .applyServerToken(authToken)
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    @JvmOverloads
    fun resolveContainerAudioIndex(
        selectedId: String?,
        allTrackIds: List<String>,
        fallbackIndex: Int = 0,
    ): Int {
        if (selectedId.isNullOrEmpty() || allTrackIds.isEmpty()) {
            return fallbackIndex.coerceAtLeast(0)
        }
        val idx = allTrackIds.indexOf(selectedId)
        return if (idx >= 0) idx else fallbackIndex.coerceAtLeast(0)
    }

    @JvmStatic
    @JvmOverloads
    fun stopSession(
        host: String?,
        sessionId: String?,
        authToken: String? = null,
        generation: Long = 0L,
    ) {
        if (sessionId.isNullOrBlank()) return
        val baseUrl = PreferenceConfiguration.normalizeOffloadHost(host)
        if (baseUrl.isEmpty()) return
        val payload = JSONObject().put("sessionId", sessionId).apply {
            if (generation > 0L) {
                put("generation", generation)
            }
        }
        try {
            val req = Request.Builder()
                .url("$baseUrl/session/stop")
                .applyServerToken(authToken)
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().close()
        } catch (_: Throwable) {
            // Best-effort cleanup
        }
    }

    private fun parseSessionResponse(
        baseUrl: String,
        rawJson: String,
        fallbackSessionId: String,
        fallbackCodec: String,
        fallbackAudioIdx: Int,
        fallbackInpaint: Boolean,
        fallbackEngine: String,
        httpStatusCode: Int,
    ): OffloadStartResult {
        val json = JSONObject(rawJson)
        val rawStreamUrl = json.optString("streamUrl").ifBlank {
            json.optString("stream_url").ifBlank { json.optString("hlsUrl") }
        }
        if (rawStreamUrl.isBlank()) {
            return OffloadStartResult(false, error = "missing_stream_url", httpStatusCode = httpStatusCode)
        }
        val safeStreamUrl = resolveAndValidateStreamUrl(baseUrl, rawStreamUrl)
            ?: return OffloadStartResult(false, error = ERR_INVALID_STREAM_URL, httpStatusCode = httpStatusCode)
        val resolvedSid = json.optString("sessionId").ifBlank {
            json.optString("session_id").ifBlank { fallbackSessionId }
        }
        val stereo = json.optString("stereo", "sbs")
        val resolvedCodec = normalizeCodec(json.optString("codec", fallbackCodec).ifBlank { fallbackCodec })
        val resolvedAudioIdx = json.optInt("audioTrackIndex", fallbackAudioIdx).coerceAtLeast(0)
        val resolvedAudioCount = json.optInt("audioTracks", 0).coerceAtLeast(0)
        val resolvedInpaint = json.optBoolean("inpaint", fallbackInpaint)
        val rawEngine = json.optString("engine").ifBlank { json.optString("default_engine") }
        val resolvedEngine = toCanonicalClientEngine(rawEngine, fallbackEngine)
        val resolvedGen = json.optLong("generation", 0L).coerceAtLeast(0L)
        val resolvedDur = json.optLong("durationMs", json.optLong("duration_ms", 0L)).coerceAtLeast(0L)
        val resolvedVsr = PreferenceConfiguration.normalizeVsrMode(json.optString("vsrMode", ""))
        val resolvedVfi = PreferenceConfiguration.normalizeVfiMode(json.optString("vfiMode", ""))
        val resolvedHasAudio = json.optBoolean("hasAudio", resolvedAudioCount > 0)
        val resolvedSeparateAudioAccepted = (json.opt("separateAudioAccepted") as? Boolean) == true
        return OffloadStartResult(
            ok = json.optBoolean("ok", true),
            streamUrl = safeStreamUrl,
            sessionId = resolvedSid,
            stereo = stereo,
            codec = resolvedCodec,
            audioTrackIndex = resolvedAudioIdx,
            audioTracks = resolvedAudioCount,
            inpaint = resolvedInpaint,
            engine = resolvedEngine,
            generation = resolvedGen,
            durationMs = resolvedDur,
            httpStatusCode = httpStatusCode,
            vsrMode = resolvedVsr,
            vfiMode = resolvedVfi,
            hasAudio = resolvedHasAudio,
            separateAudioAccepted = resolvedSeparateAudioAccepted,
        )
    }

    @JvmStatic
    @JvmOverloads
    fun classifyHttpError(
        code: Int,
        rawBody: String,
        wwwAuthenticate: String? = null,
        errorCodeHeader: String? = null,
    ): String {
        var wireErrorCode = ""
        var detail = ""
        var detailIsStructuredArray = false
        runCatching {
            val obj = JSONObject(rawBody)
            wireErrorCode = obj.optString("error_code").trim().lowercase(java.util.Locale.ROOT)
            val errStr = obj.optString("error").trim()
            if (errStr.isNotEmpty()) {
                detail = errStr
            } else {
                val rawDetail = obj.opt("detail")
                when (rawDetail) {
                    is String -> detail = rawDetail.trim()
                    is org.json.JSONArray -> detailIsStructuredArray = true
                }
            }
        }
        val detailLower = detail.lowercase(java.util.Locale.ROOT)
        val headerCode = errorCodeHeader?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
        val effectiveCode = wireErrorCode.ifEmpty { headerCode }

        // 1. Honor typed wire error_code (JSON body or X-Stereo-Error-Code header) when present.
        if (effectiveCode.isNotEmpty()) {
            return when (effectiveCode) {
                "auth_required" -> "auth_required"
                "peer_denied" -> "peer_denied"
                "lan_restricted" -> "lan_restricted"
                "egress_blocked", "disallowed_port", "disallowed_high_port" ->
                    if (detail.isNotEmpty() && wireErrorCode.isNotEmpty()) "egress_blocked: $detail" else "egress_blocked"
                "server_busy", "engine_unavailable", "session_draining" -> effectiveCode
                else -> if (detail.isNotEmpty() && wireErrorCode.isNotEmpty()) "$effectiveCode: $detail" else effectiveCode
            }
        }

        // 2. Backwards-compatible classification for older servers without error_code.
        return when (code) {
            401 -> "auth_required"
            403 -> {
                val hasAuthChallenge = !wwwAuthenticate.isNullOrBlank()
                val isLegacyPeerDenial = detailLower == "loopback access only"
                    || detailLower.startsWith("access restricted to private lan")
                val isLegacyClientAuth = detailLower == "authentication required"
                    || detailLower == "unauthorized"
                    || detailLower == "invalid token"
                    || detailLower == "missing token"
                    || detailLower.contains("invalid bearer token")
                    || detailLower.contains("signed stream ticket required")
                when {
                    isLegacyPeerDenial -> "peer_denied"
                    hasAuthChallenge || isLegacyClientAuth -> "auth_required"
                    detail.isNotEmpty() -> "http_403: $detail"
                    else -> "http_403"
                }
            }
            422 -> {
                val looksLikeLegacyEgress = !detailIsStructuredArray && detailLower.isNotEmpty() && (
                    detailLower.contains("egress policy")
                        || detailLower.contains("egress blocked")
                        || detailLower.contains("is non-public")
                        || detailLower.contains("private/internal network")
                        || detailLower.contains("loopback address is forbidden")
                        || detailLower.contains("link-local address is forbidden")
                        || detailLower.contains("cloud metadata endpoint is forbidden")
                        || detailLower.contains("own listening port is forbidden")
                        || detailLower.contains("multicast/unspecified ip is forbidden")
                        || detailLower.contains("disallowed url scheme:")
                        || detailLower.contains("disallowed media scheme:")
                        || detailLower.contains("local file access is disabled by policy")
                        || detailLower.contains("file:// uris are not permitted")
                        || detailLower.contains("escapes dream_stereo_allow_local_dirs")
                        || detailLower.contains("direct symlink media paths are forbidden")
                    )
                when {
                    looksLikeLegacyEgress -> "egress_blocked: $detail"
                    detail.isNotEmpty() -> "http_422: $detail"
                    else -> "http_422"
                }
            }
            409, 503 -> if (detail.isNotEmpty()) detail else "server_busy"
            else -> if (detail.isNotEmpty()) detail else "http_$code"
        }
    }
}

/** Immutable `(host, sessionId, authToken, generation)` tuple for a live remote stereo session. */
data class ActiveOffloadSession @JvmOverloads constructor(
    val host: String,
    val sessionId: String,
    val authToken: String = "",
    val generation: Long = 0L,
)

/**
 * Thread-safe single source of truth for the active remote stereo `(host, sessionId)` pair.
 */
class OffloadSessionTracker @JvmOverloads constructor(
    private val stopper: (host: String, sessionId: String) -> Unit = { h, sid ->
        RemoteStereoClient.stopSession(h, sid)
    },
) {
    private val lock = Any()
    private var current: ActiveOffloadSession? = null

    fun currentSessionId(): String? = synchronized(lock) { current?.sessionId }

    fun currentHost(): String? = synchronized(lock) { current?.host }

    fun currentToken(): String = synchronized(lock) { current?.authToken.orEmpty() }

    fun currentGeneration(): Long = synchronized(lock) { current?.generation ?: 0L }

    private fun invokeStop(session: ActiveOffloadSession) {
        if (session.authToken.isNotEmpty() || session.generation > 0L) {
            RemoteStereoClient.stopSession(
                host = session.host,
                sessionId = session.sessionId,
                authToken = session.authToken,
                generation = session.generation,
            )
        } else {
            stopper(session.host, session.sessionId)
        }
    }

    fun stopActiveNow(): Boolean {
        val prev = synchronized(lock) {
            val s = current
            current = null
            s
        } ?: return false
        invokeStop(prev)
        return true
    }

    fun detachActive(): ActiveOffloadSession? = synchronized(lock) {
        val s = current
        current = null
        s
    }

    @JvmOverloads
    fun commitOrStopStale(
        host: String,
        sessionId: String,
        stillValid: Boolean,
        authToken: String = "",
        generation: Long = 0L,
    ): Boolean {
        if (sessionId.isBlank()) return false
        var toStop: ActiveOffloadSession? = null
        var accepted = false
        synchronized(lock) {
            if (!stillValid) {
                toStop = ActiveOffloadSession(host, sessionId, authToken, generation)
            } else {
                val prev = current
                if (prev != null && (prev.sessionId != sessionId || prev.host != host)) {
                    toStop = prev
                }
                current = ActiveOffloadSession(host, sessionId, authToken, generation)
                accepted = true
            }
        }
        toStop?.let(::invokeStop)
        return accepted
    }
}
