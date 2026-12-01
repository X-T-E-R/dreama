package com.limelight.local.remote

import android.content.Context
import android.preference.PreferenceManager
import com.limelight.binding.video.ScreenReadout
import com.limelight.headset.Headsets
import com.limelight.local.DanmakuArea
import com.limelight.local.DanmakuSpeed
import com.limelight.local.DepthLayerLevel
import com.limelight.local.GlobalPaletteSettings
import com.limelight.local.PaletteController
import com.limelight.local.PaletteEnvironment
import com.limelight.local.PaletteStore
import com.limelight.local.TextSizeTier
import com.limelight.local.audio.BluetoothLatencyStore
import com.limelight.local.danmaku.DanmakuDensity
import com.limelight.local.danmaku.DanmakuPosition
import com.limelight.local.stream.AndroidPrefsStore
import com.limelight.local.subtitle.SubtitleBackgroundMode
import com.limelight.local.subtitle.SubtitlePosition
import com.limelight.local.wall.PluginHost
import com.limelight.preferences.PreferenceConfiguration
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Unified snapshot of applied settings pushed to an active [com.limelight.local.LocalPlayerXR]
 * session (if running) whenever `POST /api/settings` updates global preferences from `:9978`.
 */
data class RemoteSettingsSyncPayload(
    val global: GlobalPaletteSettings,
    val stereoFormat: String?,
    val environmentId: Int,
    val passthroughDim: Boolean,
    val seatPreset: Int,
    val ambilight: Boolean,
    val ambilightLevel: Int,
    val roomLight: Boolean,
    val ipdOffsetMm: Float,
    val btDelayMs: Long?,
    val subtitleOffsetMs: Long?,
)

/**
 * Single public facade for `:9978` settings (`GET/POST /api/settings`, `POST /api/remote/probe`),
 * delegating media-source CRUD to [PhoneRemoteSourcesBridge] and bounded interactive QR/DEVICE
 * authentication to [PhoneRemoteAuthManager].
 */
object PhoneRemoteSettingsBridge {

    internal const val WEBDAV_VIRTUAL_PLUGIN_ID = "__webdav__"
    internal const val SMB_VIRTUAL_PLUGIN_ID = "__smb__"

    @Volatile
    internal var monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L }

    /** Test-only override for [RemoteStereoDiscovery] probe snapshots. */
    @Volatile
    internal var remoteDiscoveryOverride: ((host: String, token: String, syncProbe: Boolean) -> RemoteHostDiscoverySnapshot)? = null

    /** Test-only override for [PluginHost] lookup so unit tests can run isolated Room + packages. */
    @Volatile
    internal var pluginHostOverride: ((Context) -> PluginHost)? = null

    internal fun resolvePluginHost(app: Context): PluginHost =
        pluginHostOverride?.invoke(app) ?: PluginHost.get(app)

    @JvmStatic
    fun readSettingsJson(context: Context): String {
        val app = context.applicationContext ?: context
        val sp = PreferenceManager.getDefaultSharedPreferences(app)
        val store = AndroidPrefsStore(sp)
        val g = PaletteStore.readGlobal(store, Headsets.profile())
        val envId = sp.getInt(
            PreferenceConfiguration.VR_ENVIRONMENT_ID_PREF_STRING,
            PreferenceConfiguration.VR_ENV_GRAND_CINEMA,
        )
        val ptDim = sp.getBoolean(
            PreferenceConfiguration.VR_PASSTHROUGH_DIM_PREF_STRING,
            PreferenceConfiguration.DEFAULT_VR_PASSTHROUGH_DIM,
        )
        val seat = sp.getInt(
            PreferenceConfiguration.VR_CINEMA_SEAT_PRESET_PREF_STRING,
            com.limelight.binding.video.XrShared.CINEMA_SEAT_PRESET_CENTER,
        ).coerceIn(0, 3)
        val ambilight = sp.getBoolean(
            PreferenceConfiguration.VR_AMBILIGHT_PREF_STRING,
            PreferenceConfiguration.DEFAULT_VR_AMBILIGHT,
        )
        val ambiLevel = sp.getInt(
            PreferenceConfiguration.VR_AMBILIGHT_LEVEL_PREF_STRING,
            PreferenceConfiguration.DEFAULT_VR_AMBILIGHT_LEVEL,
        ).coerceIn(0, 100)
        val roomLight = sp.getBoolean(
            PreferenceConfiguration.VR_ROOM_LIGHT_PREF_STRING,
            PreferenceConfiguration.DEFAULT_VR_ROOM_LIGHT,
        )
        val ipdMm = sp.getInt(
            PreferenceConfiguration.VR_STEREO_IPD_OFFSET_TENTHS_PREF_STRING,
            PreferenceConfiguration.DEFAULT_VR_STEREO_IPD_OFFSET_TENTHS,
        ).coerceIn(-30, 30) / 10f
        val btDelay = runCatching { BluetoothLatencyStore.create(app).current.lagMs }.getOrDefault(0L)
        val stereoFmt = sp.getString("vr_remote_stereo_format", "AUTO") ?: "AUTO"
        val mult = g.depthMultTenths / 10f
        val popout = g.popoutOffsetHundredths / 100f

        // Non-blocking discovery peek so offline LAN IPs never stall HTTP workers
        val discovery = remoteDiscoveryOverride?.invoke(g.offloadHost, g.offloadToken, false)
            ?: RemoteStereoDiscovery.peekOrRefreshAsync(g.offloadHost, g.offloadToken)
        val remoteEnginesArr = serializeRemoteEngines(discovery)

        val root = JSONObject().apply {
            put("ok", true)
            // 1. 3D & Hardware-agnostic Remote GPU Stereo
            put("depthMultiplier", mult.toDouble())
            put("separation", (mult * com.limelight.binding.video.XrShared.DEPTH_MULT_UNIT_SEP).toDouble())
            put("popoutOffset", popout.toDouble())
            put("convergence", (0.5f - 0.5f * popout).coerceIn(0f, 1f).toDouble())
            put("stereoFormat", stereoFmt)
            put("renderEngine", g.renderEngine)
            put("offloadHost", g.offloadHost)
            put("offloadToken", "")
            put("offloadTokenSet", g.offloadToken.isNotEmpty())
            put("remoteConfigured", discovery.configured)
            put("remoteReachable", discovery.reachable)
            put("remoteGpuName", discovery.gpuName ?: JSONObject.NULL)
            put("remoteDefaultEngine", discovery.defaultEngineId ?: JSONObject.NULL)
            put("remoteError", discovery.error ?: JSONObject.NULL)
            put("remoteEngines", remoteEnginesArr)
            put("remoteVsrReady", discovery.vsrReady)
            put("remoteVfiReady", discovery.vfiReady)
            put("remoteVsrModes", JSONArray(discovery.vsrModes))
            put("remoteVfiModes", JSONArray(discovery.vfiModes))
            put("offloadInpaint", g.offloadInpaint)
            put("offloadVsrMode", g.offloadVsrMode)
            put("offloadVfiMode", g.offloadVfiMode)
            put("proxy4kFusion", g.proxy4kFusion)
            put("btDelayMs", btDelay)
            // 2. Theater & Screen
            put("environment", envIdToKey(envId, ptDim))
            put("seatPreset", seat)
            put("screenDistM", g.screenDistM.toDouble())
            put("screenFovDeg", g.screenFovDeg.toDouble())
            put("screenCurvaturePct", g.screenCurvaturePct)
            put("ambilight", ambilight)
            put("ambilightLevel", ambiLevel)
            put("roomLight", roomLight)
            put("ipdOffsetMm", ipdMm.toDouble())
            // 3. Danmaku & Subtitles
            put("danmakuOn", g.danmakuOn)
            put("danmakuArea", g.danmakuArea.name)
            put("danmakuPosition", g.danmakuPosition.name)
            put("danmakuOpacityPct", g.danmakuOpacityPct)
            put("danmakuSize", g.danmakuSize.name)
            put("danmakuSpeed", g.danmakuSpeed.name)
            put("danmakuDensity", g.danmakuDensity.name)
            put("danmakuMergeDuplicates", g.danmakuMergeDuplicates)
            put("danmakuBlockMask", g.danmakuBlockMask)
            put("floatAuto", g.floatAuto)
            put("floatPct", g.floatPct)
            put("depthLayer", g.depthLayer.name)
            put("subtitleTextSize", g.subtitleTextSize.name)
            put("subtitlePosition", g.subtitlePosition.name)
            put("subtitlePosDeg", g.subtitlePosDeg.toDouble())
            put("subtitleBackground", g.subtitleBackground.name)
            put("subtitleOffsetMs", sp.getLong("vr_remote_subtitle_offset_ms", 0L))
        }
        return root.toString()
    }

    @JvmStatic
    fun probeRemoteHostJson(context: Context, body: JsonObject): RemoteHttpJsonResult {
        val app = context.applicationContext ?: context
        val sp = PreferenceManager.getDefaultSharedPreferences(app)
        val cur = PaletteStore.readGlobal(AndroidPrefsStore(sp), Headsets.profile())
        val rawHost = body.str("offloadHost") ?: cur.offloadHost
        val normalizedHost = PreferenceConfiguration.normalizeOffloadHost(rawHost)
        val clearToken = body.bool("clearOffloadToken") == true
        val tokenInput = body.str("offloadToken")?.trim()
        val effectiveToken = when {
            clearToken -> ""
            !tokenInput.isNullOrEmpty() -> tokenInput
            else -> cur.offloadToken
        }
        if (normalizedHost.isEmpty()) {
            val out = JSONObject().apply {
                put("ok", true)
                put("configured", false)
                put("reachable", false)
                put("gpuName", JSONObject.NULL)
                put("defaultEngine", JSONObject.NULL)
                put("engines", JSONArray())
                put("error", "未配置远程 GPU 渲染主机地址")
            }
            return RemoteHttpJsonResult(200, out.toString())
        }
        val snap = remoteDiscoveryOverride?.invoke(normalizedHost, effectiveToken, true)
            ?: RemoteStereoDiscovery.probeNow(normalizedHost, effectiveToken)
        val out = JSONObject().apply {
            put("ok", true)
            put("configured", snap.configured)
            put("reachable", snap.reachable)
            put("gpuName", snap.gpuName ?: JSONObject.NULL)
            put("defaultEngine", snap.defaultEngineId ?: JSONObject.NULL)
            put("supportedCodecs", JSONArray(snap.supportedCodecs))
            put("engines", serializeRemoteEngines(snap))
            put("vsrReady", snap.vsrReady)
            put("vfiReady", snap.vfiReady)
            put("vsrModes", JSONArray(snap.vsrModes))
            put("vfiModes", JSONArray(snap.vfiModes))
            put("error", snap.error ?: JSONObject.NULL)
        }
        return RemoteHttpJsonResult(200, out.toString())
    }

    @JvmStatic
    fun applySettingsJson(
        context: Context,
        body: JsonObject,
        onLiveSync: ((RemoteSettingsSyncPayload) -> Unit)? = null,
    ): RemoteActionResult {
        val app = context.applicationContext ?: context
        val sp = PreferenceManager.getDefaultSharedPreferences(app)
        val store = AndroidPrefsStore(sp)
        val cur = PaletteStore.readGlobal(store, Headsets.profile())

        val nextMultTenths = body.dbl("depthMultiplier")?.let {
            (it.toFloat().coerceIn(0f, 5f) * 10f).roundToInt().coerceIn(0, 50)
        } ?: cur.depthMultTenths
        val nextPopoutHundredths = body.dbl("popoutOffset")?.let {
            ((it.toFloat().coerceIn(-1f, 1f) * 100f / 5f).roundToInt() * 5).coerceIn(-100, 100)
        } ?: cur.popoutOffsetHundredths
        val nextProxy4k = body.bool("proxy4kFusion") ?: cur.proxy4kFusion
        val nextEngine = body.str("renderEngine")?.let {
            PreferenceConfiguration.normalizeRenderEngine(it)
        } ?: cur.renderEngine
        val hasHostField = body.containsKey("offloadHost")
        val nextHost = if (hasHostField) {
            PreferenceConfiguration.normalizeOffloadHost(body.str("offloadHost"))
        } else {
            cur.offloadHost
        }
        val clearToken = body.bool("clearOffloadToken") == true
        val tokenArg = body.str("offloadToken")?.trim()
        val nextToken = when {
            clearToken -> ""
            !tokenArg.isNullOrEmpty() -> tokenArg
            else -> cur.offloadToken
        }
        val nextOffloadInpaint = body.bool("offloadInpaint") ?: cur.offloadInpaint
        val nextOffloadVsrMode = body.str("offloadVsrMode")?.let {
            PreferenceConfiguration.normalizeVsrMode(it)
        } ?: cur.offloadVsrMode
        val nextOffloadVfiMode = body.str("offloadVfiMode")?.let {
            PreferenceConfiguration.normalizeVfiMode(it)
        } ?: cur.offloadVfiMode

        val nextDistM = body.dbl("screenDistM")?.toFloat()
            ?.coerceIn(ScreenReadout.DIST_MIN_M, ScreenReadout.DIST_MAX_M) ?: cur.screenDistM
        val nextFovDeg = body.dbl("screenFovDeg")?.toFloat()?.coerceIn(30f, 105f) ?: cur.screenFovDeg
        val nextCurvePct = body.int("screenCurvaturePct")?.coerceIn(0, 100) ?: cur.screenCurvaturePct

        val envKey = body.str("environment")
        val (targetEnvId, targetPtDim, targetPaletteEnv) = if (envKey != null) {
            keyToEnv(envKey)
        } else {
            val existingEnvId = sp.getInt(
                PreferenceConfiguration.VR_ENVIRONMENT_ID_PREF_STRING,
                PreferenceConfiguration.VR_ENV_GRAND_CINEMA,
            )
            val existingDim = sp.getBoolean(
                PreferenceConfiguration.VR_PASSTHROUGH_DIM_PREF_STRING,
                PreferenceConfiguration.DEFAULT_VR_PASSTHROUGH_DIM,
            )
            Triple(existingEnvId, existingDim, cur.environment)
        }

        val seatPreset = body.int("seatPreset")?.coerceIn(0, 3)
            ?: sp.getInt(
                PreferenceConfiguration.VR_CINEMA_SEAT_PRESET_PREF_STRING,
                com.limelight.binding.video.XrShared.CINEMA_SEAT_PRESET_CENTER,
            ).coerceIn(0, 3)
        val resolvedRoomEnvId = if (PreferenceConfiguration.isRoomEnvironment(targetEnvId)) {
            targetEnvId
        } else {
            cur.roomEnvId
        }

        val updated = cur.copy(
            depthMultTenths = nextMultTenths,
            defaultStrength = PaletteController.multTenthsToStrength(nextMultTenths),
            popoutOffsetHundredths = nextPopoutHundredths,
            proxy4kFusion = nextProxy4k,
            renderEngine = nextEngine,
            offloadHost = nextHost,
            offloadToken = nextToken,
            offloadInpaint = nextOffloadInpaint,
            offloadVsrMode = nextOffloadVsrMode,
            offloadVfiMode = nextOffloadVfiMode,
            screenDistM = nextDistM,
            screenFovDeg = nextFovDeg,
            screenCurvaturePct = nextCurvePct,
            environment = targetPaletteEnv,
            roomEnvId = resolvedRoomEnvId,
            seatPreset = seatPreset,
            danmakuOn = body.bool("danmakuOn") ?: cur.danmakuOn,
            danmakuArea = body.str("danmakuArea")?.let { enumOr(DanmakuArea.entries, it) } ?: cur.danmakuArea,
            danmakuPosition = body.str("danmakuPosition")?.let { enumOr(DanmakuPosition.entries, it) } ?: cur.danmakuPosition,
            danmakuOpacityPct = body.int("danmakuOpacityPct")?.coerceIn(20, 100) ?: cur.danmakuOpacityPct,
            danmakuSize = body.str("danmakuSize")?.let { enumOr(TextSizeTier.entries, it) } ?: cur.danmakuSize,
            danmakuSpeed = body.str("danmakuSpeed")?.let { enumOr(DanmakuSpeed.entries, it) } ?: cur.danmakuSpeed,
            danmakuDensity = body.str("danmakuDensity")?.let { enumOr(DanmakuDensity.entries, it) } ?: cur.danmakuDensity,
            danmakuMergeDuplicates = body.bool("danmakuMergeDuplicates") ?: cur.danmakuMergeDuplicates,
            danmakuBlockMask = body.int("danmakuBlockMask") ?: cur.danmakuBlockMask,
            floatAuto = body.bool("floatAuto") ?: cur.floatAuto,
            floatPct = body.int("floatPct")?.coerceIn(0, 50) ?: cur.floatPct,
            depthLayer = body.str("depthLayer")?.let { enumOr(DepthLayerLevel.entries, it) } ?: cur.depthLayer,
            subtitleTextSize = body.str("subtitleTextSize")?.let { enumOr(TextSizeTier.entries, it) } ?: cur.subtitleTextSize,
            subtitlePosition = body.str("subtitlePosition")?.let { enumOr(SubtitlePosition.entries, it) } ?: cur.subtitlePosition,
            subtitlePosDeg = body.dbl("subtitlePosDeg")?.toFloat()?.coerceIn(1f, 12f) ?: cur.subtitlePosDeg,
            subtitleBackground = body.str("subtitleBackground")?.let { enumOr(SubtitleBackgroundMode.entries, it) } ?: cur.subtitleBackground,
        )

        PaletteStore.saveGlobal(store, updated)
        if (nextHost != cur.offloadHost || nextToken != cur.offloadToken) {
            RemoteStereoDiscovery.invalidate(cur.offloadHost)
            RemoteStereoDiscovery.invalidate(nextHost)
            if (nextHost.isNotEmpty() && remoteDiscoveryOverride == null) {
                RemoteStereoDiscovery.peekOrRefreshAsync(nextHost, nextToken)
            }
        }

        val ambilight = body.bool("ambilight")
            ?: sp.getBoolean(PreferenceConfiguration.VR_AMBILIGHT_PREF_STRING, PreferenceConfiguration.DEFAULT_VR_AMBILIGHT)
        val ambiLevel = body.int("ambilightLevel")?.coerceIn(0, 100)
            ?: sp.getInt(PreferenceConfiguration.VR_AMBILIGHT_LEVEL_PREF_STRING, PreferenceConfiguration.DEFAULT_VR_AMBILIGHT_LEVEL)
        val roomLight = body.bool("roomLight")
            ?: sp.getBoolean(PreferenceConfiguration.VR_ROOM_LIGHT_PREF_STRING, PreferenceConfiguration.DEFAULT_VR_ROOM_LIGHT)
        val ipdMm = body.dbl("ipdOffsetMm")?.toFloat()?.coerceIn(-3f, 3f)
            ?: (sp.getInt(PreferenceConfiguration.VR_STEREO_IPD_OFFSET_TENTHS_PREF_STRING, 0) / 10f)
        val stereoFmt = body.str("stereoFormat")
        val subOffsetMs = body.lng("subtitleOffsetMs")

        sp.edit().apply {
            putInt(PreferenceConfiguration.VR_ENVIRONMENT_ID_PREF_STRING, targetEnvId)
            putBoolean(PreferenceConfiguration.VR_PASSTHROUGH_PREF_STRING, targetEnvId == PreferenceConfiguration.VR_ENV_PASSTHROUGH)
            putBoolean(PreferenceConfiguration.VR_PASSTHROUGH_DIM_PREF_STRING, targetPtDim)
            putInt(PreferenceConfiguration.VR_CINEMA_SEAT_PRESET_PREF_STRING, seatPreset)
            putBoolean(PreferenceConfiguration.VR_AMBILIGHT_PREF_STRING, ambilight)
            putInt(PreferenceConfiguration.VR_AMBILIGHT_LEVEL_PREF_STRING, ambiLevel)
            putBoolean(PreferenceConfiguration.VR_ROOM_LIGHT_PREF_STRING, roomLight)
            putInt(PreferenceConfiguration.VR_STEREO_IPD_OFFSET_TENTHS_PREF_STRING, (ipdMm * 10f).roundToInt().coerceIn(-30, 30))
            if (stereoFmt != null) putString("vr_remote_stereo_format", stereoFmt)
            if (subOffsetMs != null) putLong("vr_remote_subtitle_offset_ms", subOffsetMs.coerceIn(-10_000L, 10_000L))
            apply()
        }

        val btDelayMs = body.lng("btDelayMs")?.let { ms ->
            runCatching { BluetoothLatencyStore.create(app).setCurrentLagMs(ms).lagMs }.getOrNull()
        }

        onLiveSync?.invoke(
            RemoteSettingsSyncPayload(
                global = updated,
                stereoFormat = stereoFmt,
                environmentId = targetEnvId,
                passthroughDim = targetPtDim,
                seatPreset = seatPreset,
                ambilight = ambilight,
                ambilightLevel = ambiLevel,
                roomLight = roomLight,
                ipdOffsetMm = ipdMm,
                btDelayMs = btDelayMs,
                subtitleOffsetMs = subOffsetMs,
            ),
        )
        return RemoteActionResult(true, "已保存并同步生效")
    }

    // -----------------------------------------------------------------------
    // Thin public facades delegating to PhoneRemoteSourcesBridge & PhoneRemoteAuthManager
    // -----------------------------------------------------------------------

    @JvmStatic
    fun listPluginsJson(context: Context): String = PhoneRemoteSourcesBridge.listPluginsJson(context)

    @JvmStatic
    fun savePluginInstance(context: Context, body: JsonObject): RemoteActionResult {
        val res = savePluginInstanceHttp(context, body)
        val parsed = runCatching { JSONObject(res.bodyJson) }.getOrNull()
        val msg = parsed?.optString("message")?.takeIf { it.isNotEmpty() }
            ?: parsed?.optString("error")?.takeIf { it.isNotEmpty() }
            ?: if (res.status in 200..299) "已保存" else "保存失败"
        return RemoteActionResult(res.status in 200..299, msg)
    }

    @JvmStatic
    fun savePluginInstanceHttp(context: Context, body: JsonObject): RemoteHttpJsonResult =
        PhoneRemoteSourcesBridge.savePluginInstanceHttp(context, body)

    @JvmStatic
    fun deletePluginInstance(context: Context, body: JsonObject): RemoteActionResult {
        val res = deletePluginInstanceHttp(context, body)
        val parsed = runCatching { JSONObject(res.bodyJson) }.getOrNull()
        val msg = parsed?.optString("message")?.takeIf { it.isNotEmpty() }
            ?: parsed?.optString("error")?.takeIf { it.isNotEmpty() }
            ?: if (res.status in 200..299) "已删除" else "删除失败"
        return RemoteActionResult(res.status in 200..299, msg)
    }

    @JvmStatic
    fun deletePluginInstanceHttp(context: Context, body: JsonObject): RemoteHttpJsonResult =
        PhoneRemoteSourcesBridge.deletePluginInstanceHttp(context, body)

    @JvmStatic
    fun startPluginAuthHttp(context: Context, body: JsonObject): RemoteHttpJsonResult =
        PhoneRemoteAuthManager.startPluginAuthHttp(context, body)

    @JvmStatic
    fun pollPluginAuthHttp(context: Context, body: JsonObject): RemoteHttpJsonResult =
        PhoneRemoteAuthManager.pollPluginAuthHttp(context, body)

    @JvmStatic
    fun cancelPluginAuthHttp(body: JsonObject): RemoteHttpJsonResult =
        PhoneRemoteAuthManager.cancelPluginAuthHttp(body)

    @JvmStatic
    fun logoutPluginInstanceHttp(context: Context, body: JsonObject): RemoteHttpJsonResult =
        PhoneRemoteAuthManager.logoutPluginInstanceHttp(context, body)

    @JvmStatic
    fun cancelAllAuthOps() = PhoneRemoteAuthManager.cancelAllAuthOps()

    @JvmStatic
    fun renderQrSvg(payload: String, quietZoneModules: Int = 4): String? =
        PhoneRemoteAuthManager.renderQrSvg(payload, quietZoneModules)

    internal fun sanitizeHttpUrl(raw: String?): String? =
        PhoneRemoteAuthManager.sanitizeHttpUrl(raw)

    // -----------------------------------------------------------------------
    // Shared JSON / HTTP Helpers
    // -----------------------------------------------------------------------

    private fun serializeRemoteEngines(snapshot: RemoteHostDiscoverySnapshot): JSONArray {
        val arr = JSONArray()
        if (!snapshot.configured) return arr
        for (e in snapshot.engines) {
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("wireId", e.wireId)
                    .put("label", e.label)
                    .put("ready", e.ready),
            )
        }
        return arr
    }

    internal fun notFoundSource(): RemoteHttpJsonResult =
        RemoteHttpJsonResult(404, PhoneRemoteCatalogBridge.NOT_FOUND_SOURCE_ERROR_JSON)

    internal fun badRequest(message: String): RemoteHttpJsonResult =
        RemoteHttpJsonResult(
            400,
            JSONObject().put("ok", false).put("error", message).put("message", message).toString(),
        )

    internal fun okInstanceResult(
        instanceId: String,
        sourceId: String,
        displayName: String,
        authState: String,
        authUserName: String,
        message: String,
    ): RemoteHttpJsonResult = RemoteHttpJsonResult(
        200,
        JSONObject()
            .put("ok", true)
            .put("instanceId", instanceId)
            .put("sourceId", sourceId)
            .put("displayName", displayName)
            .put("authState", authState)
            .put("authUserName", authUserName)
            .put("message", message)
            .toString(),
    )

    private fun envIdToKey(envId: Int, passthroughDim: Boolean): String = when (envId) {
        PreferenceConfiguration.VR_ENV_GRAND_CINEMA -> "GIANT"
        PreferenceConfiguration.VR_ENV_HOME_THEATER -> "THEATER"
        PreferenceConfiguration.VR_ENV_MOONLIT_LAKE -> "STARLAKE"
        PreferenceConfiguration.VR_ENV_SYNTHWAVE -> "SYNTHWAVE"
        PreferenceConfiguration.VR_ENV_PASSTHROUGH -> if (passthroughDim) "DIM" else "PASSTHROUGH"
        PreferenceConfiguration.VR_ENV_VOID -> "VOID"
        else -> "GIANT"
    }

    private fun keyToEnv(key: String): Triple<Int, Boolean, PaletteEnvironment> = when (key.uppercase()) {
        "GIANT", "GRAND_CINEMA" -> Triple(PreferenceConfiguration.VR_ENV_GRAND_CINEMA, false, PaletteEnvironment.THEATER)
        "THEATER", "HOME_THEATER" -> Triple(PreferenceConfiguration.VR_ENV_HOME_THEATER, false, PaletteEnvironment.THEATER)
        "STARLAKE", "MOONLIT_LAKE" -> Triple(PreferenceConfiguration.VR_ENV_MOONLIT_LAKE, false, PaletteEnvironment.THEATER)
        "SYNTHWAVE" -> Triple(PreferenceConfiguration.VR_ENV_SYNTHWAVE, false, PaletteEnvironment.THEATER)
        "PASSTHROUGH" -> Triple(PreferenceConfiguration.VR_ENV_PASSTHROUGH, false, PaletteEnvironment.PASSTHROUGH)
        "DIM" -> Triple(PreferenceConfiguration.VR_ENV_PASSTHROUGH, true, PaletteEnvironment.DIM)
        "VOID" -> Triple(PreferenceConfiguration.VR_ENV_VOID, false, PaletteEnvironment.VOID)
        else -> Triple(PreferenceConfiguration.VR_ENV_GRAND_CINEMA, false, PaletteEnvironment.THEATER)
    }

    internal fun <T : Enum<T>> enumOr(entries: List<T>, raw: String): T? =
        entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }

    internal fun resetForTest() {
        PhoneRemoteAuthManager.cancelAllAuthOps()
        monotonicClockMs = { System.nanoTime() / 1_000_000L }
        remoteDiscoveryOverride = null
        pluginHostOverride = null
    }
}

internal fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull
internal fun JsonObject.lng(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull
internal fun JsonObject.dbl(k: String): Double? = (this[k] as? JsonPrimitive)?.doubleOrNull
