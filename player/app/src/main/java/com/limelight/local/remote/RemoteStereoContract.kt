package com.limelight.local.remote

import com.limelight.local.WebDav
import com.limelight.preferences.PreferenceConfiguration
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Cross-slice contract for hardware-agnostic remote GPU stereo rendering.
 *
 * Shared read-only by `:9978` Web Console and VR Player / Offload client.
 */
data class RemoteEngineDescriptor(
    /** Canonical client preference value (`"remote:<wireId>"`), directly accepted by `POST /api/settings`. */
    val id: String,
    /** Bare server engine identifier (`"ultimate_dav2"`, `"depth_pro_2_s"`, etc.). */
    val wireId: String,
    /** Human-readable display label reported by `/health` or fallback table. */
    val label: String,
    /** Whether the server currently has weights loaded and warmed for this engine. */
    val ready: Boolean,
)

data class RemoteHostDiscoverySnapshot(
    val configured: Boolean,
    val reachable: Boolean,
    val gpuName: String? = null,
    val defaultEngineId: String? = null,
    val supportedCodecs: List<String> = emptyList(),
    val engines: List<RemoteEngineDescriptor> = emptyList(),
    val vsrReady: Boolean = false,
    val vfiReady: Boolean = false,
    val vsrModes: List<String> = listOf("off"),
    val vfiModes: List<String> = listOf("off"),
    val error: String? = null,
    val checkedAtMs: Long = 0L,
    val dualStreamDash: Boolean = false,
    val cdnFailover: Boolean = false,
    val separateAudioConfirmation: Boolean = false,
)

object RemoteStereoDiscovery {
    private const val CACHE_TTL_MS = 15_000L
    private val wireIdRegex = Regex("^[a-zA-Z0-9_.-]{1,64}$")

    private data class CacheEntry(
        val authFingerprint: Int,
        val snapshot: RemoteHostDiscoverySnapshot,
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val probeExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "dreama-remote-stereo-probe").apply { isDaemon = true }
    }
    private val httpClient by lazy {
        WebDav.newOriginScopedClientBuilder(null)
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(2000, TimeUnit.MILLISECONDS)
            .callTimeout(3000, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    @JvmStatic
    fun defaultLabelForWireId(wireId: String): String = when (wireId) {
        "ultimate_dav2", "dav2_vits" -> "远程 GPU · 极速 (DAV2)"
        "depth_pro_2_s", "depth_pro2" -> "远程 GPU · 精细 (Pro)"
        else -> "远程 GPU · $wireId"
    }

    @JvmStatic
    fun fallbackDescriptors(): List<RemoteEngineDescriptor> = listOf(
        RemoteEngineDescriptor(
            id = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
            wireId = "ultimate_dav2",
            label = defaultLabelForWireId("ultimate_dav2"),
            ready = false,
        ),
        RemoteEngineDescriptor(
            id = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_PRO2,
            wireId = "depth_pro_2_s",
            label = defaultLabelForWireId("depth_pro_2_s"),
            ready = false,
        ),
    )

    /**
     * Non-blocking snapshot lookup for `GET /api/settings` so HTTP workers never stall on an
     * offline LAN IP; triggers an asynchronous background refresh when stale or missing.
     */
    @JvmStatic
    @JvmOverloads
    fun peekOrRefreshAsync(
        rawHost: String?,
        authToken: String? = null,
        clockMs: () -> Long = System::currentTimeMillis,
    ): RemoteHostDiscoverySnapshot {
        val baseUrl = PreferenceConfiguration.normalizeOffloadHost(rawHost)
        if (baseUrl.isEmpty()) {
            return RemoteHostDiscoverySnapshot(configured = false, reachable = false)
        }
        val tokenHash = authToken?.trim().orEmpty().hashCode()
        val now = clockMs()
        val hit = cache[baseUrl]
        if (hit != null && hit.authFingerprint == tokenHash && now - hit.snapshot.checkedAtMs <= CACHE_TTL_MS) {
            return hit.snapshot
        }
        val key = "$baseUrl#$tokenHash"
        if (inFlight.add(key)) {
            probeExecutor.execute {
                try {
                    probeNow(baseUrl, authToken, clockMs)
                } finally {
                    inFlight.remove(key)
                }
            }
        }
        return hit?.takeIf { it.authFingerprint == tokenHash }?.snapshot
            ?: RemoteHostDiscoverySnapshot(
                configured = true,
                reachable = false,
                engines = fallbackDescriptors(),
                error = "probing",
                checkedAtMs = 0L,
            )
    }

    /** Synchronous bounded `/health` probe (max 3s) for explicit test button or player preflight. */
    @JvmStatic
    @JvmOverloads
    fun probeNow(
        rawHost: String?,
        authToken: String? = null,
        clockMs: () -> Long = System::currentTimeMillis,
    ): RemoteHostDiscoverySnapshot {
        val baseUrl = PreferenceConfiguration.normalizeOffloadHost(rawHost)
        if (baseUrl.isEmpty()) {
            return RemoteHostDiscoverySnapshot(configured = false, reachable = false, checkedAtMs = clockMs())
        }
        val cleanToken = authToken?.trim().orEmpty()
        val snap = try {
            val reqBuilder = Request.Builder().url("$baseUrl/health").get()
            if (cleanToken.isNotEmpty()) {
                reqBuilder.header("Authorization", "Bearer $cleanToken")
                reqBuilder.header("X-Stereo-Token", cleanToken)
            }
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    RemoteHostDiscoverySnapshot(
                        configured = true,
                        reachable = false,
                        engines = fallbackDescriptors(),
                        error = if (resp.code == 401 || resp.code == 403) "auth_required" else "http_${resp.code}",
                        checkedAtMs = clockMs(),
                    )
                } else {
                    parseHealthJson(raw, clockMs())
                }
            }
        } catch (t: Throwable) {
            RemoteHostDiscoverySnapshot(
                configured = true,
                reachable = false,
                engines = fallbackDescriptors(),
                error = t.message?.take(120) ?: "unreachable",
                checkedAtMs = clockMs(),
            )
        }
        cache[baseUrl] = CacheEntry(cleanToken.hashCode(), snap)
        return snap
    }

    @JvmStatic
    @JvmOverloads
    fun parseHealthJson(rawJson: String, nowMs: Long = System.currentTimeMillis()): RemoteHostDiscoverySnapshot {
        val json = JSONObject(rawJson)
        val ok = json.optBoolean("ok", true)
        val gpu = json.optString("gpu", "").trim().ifEmpty { null }
        val codecsJson = json.optJSONArray("supported_codecs")
        val codecs = buildList {
            if (codecsJson != null) {
                for (i in 0 until codecsJson.length()) {
                    val c = codecsJson.optString(i, "").trim().lowercase()
                    if (c.isNotEmpty()) add(c)
                }
            }
        }
        val enginesObj = json.optJSONObject("engines")
        val parsedEngines = ArrayList<RemoteEngineDescriptor>()
        if (enginesObj != null) {
            val keys = enginesObj.keys()
            while (keys.hasNext()) {
                val wireId = keys.next().trim()
                if (!wireIdRegex.matches(wireId)) continue
                val item = enginesObj.optJSONObject(wireId) ?: continue
                val ready = item.optBoolean("ready", false)
                val label = item.optString("label", "").trim().ifEmpty {
                    defaultLabelForWireId(wireId)
                }
                parsedEngines += RemoteEngineDescriptor(
                    id = "${PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_PREFIX}$wireId",
                    wireId = wireId,
                    label = label,
                    ready = ready,
                )
            }
        }
        val rawDefault = json.optString("default_engine", "").trim()
        val resolvedDefault = when {
            rawDefault.isNotEmpty() && parsedEngines.any { it.wireId == rawDefault && it.ready } ->
                "${PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_PREFIX}$rawDefault"
            else -> parsedEngines.firstOrNull { it.ready }?.id
        }
        val enhancerObj = json.optJSONObject("enhancer")
        val featuresObj = json.optJSONObject("features")
        val vsrReady = enhancerObj?.optBoolean("vsr_ready", false)
            ?: featuresObj?.optBoolean("vsr", false)
            ?: false
        val vfiReady = enhancerObj?.optBoolean("vfi_ready", false)
            ?: featuresObj?.optBoolean("vfi", false)
            ?: false
        val vsrModesJson = enhancerObj?.optJSONArray("vsr_modes")
        val vsrModes = buildList {
            if (vsrModesJson != null) {
                for (i in 0 until vsrModesJson.length()) {
                    val m = vsrModesJson.optString(i, "").trim().lowercase()
                    if (m.isNotEmpty()) add(m)
                }
            }
        }.ifEmpty { listOf("off") }
        val vfiModesJson = enhancerObj?.optJSONArray("vfi_modes")
        val vfiModes = buildList {
            if (vfiModesJson != null) {
                for (i in 0 until vfiModesJson.length()) {
                    val m = vfiModesJson.optString(i, "").trim().lowercase()
                    if (m.isNotEmpty()) add(m)
                }
            }
        }.ifEmpty { listOf("off") }
        return RemoteHostDiscoverySnapshot(
            configured = true,
            reachable = ok,
            gpuName = gpu,
            defaultEngineId = resolvedDefault,
            supportedCodecs = codecs,
            engines = if (parsedEngines.isNotEmpty()) parsedEngines else fallbackDescriptors(),
            vsrReady = vsrReady,
            vfiReady = vfiReady,
            vsrModes = vsrModes,
            vfiModes = vfiModes,
            error = if (ok) null else json.optString("error", "unavailable"),
            checkedAtMs = nowMs,
            dualStreamDash = featuresObj?.optBoolean("dual_stream_dash", false) ?: false,
            cdnFailover = featuresObj?.optBoolean("cdn_failover", false) ?: false,
            separateAudioConfirmation = featuresObj?.optBoolean("separate_audio_confirmation", false) ?: false,
        )
    }

    @JvmStatic
    fun invalidate(rawHost: String? = null) {
        if (rawHost == null) {
            cache.clear()
        } else {
            val baseUrl = PreferenceConfiguration.normalizeOffloadHost(rawHost)
            if (baseUrl.isNotEmpty()) cache.remove(baseUrl)
        }
    }
}

/**
 * Pure reconnect policy guarding plugin quality-switch / rollback / URL-refresh streams so
 * active remote GPU sessions (with VSR/VFI params) survive quality changes instead of falling
 * back to local playback, while explicit local-fallback swaps never reconnect in a loop.
 */
object RemoteOffloadReconnectPolicy {
    @JvmStatic
    fun shouldReconnectAfterPluginSwap(
        reconnectAllowed: Boolean,
        sourceEligibleForRemote: Boolean,
        configuredEngine: String?,
        configuredHost: String?,
    ): Boolean {
        if (!reconnectAllowed || !sourceEligibleForRemote) return false
        val normEngine = PreferenceConfiguration.normalizeRenderEngine(configuredEngine)
        if (!RemoteStereoClient.isRemoteEngine(normEngine)) return false
        return PreferenceConfiguration.normalizeOffloadHost(configuredHost).isNotEmpty()
    }
}
