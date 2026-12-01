package com.limelight.local.remote

import android.content.Context
import android.content.Intent
import com.limelight.LimeLog
import com.limelight.local.PluginPlayerLaunch
import com.limelight.local.library.PluginFavoriteKey
import com.limelight.local.media.WallDatabase
import com.limelight.local.playback.VrLaunchHelper
import com.limelight.local.privacy.PrivacyLaunchGate
import com.limelight.local.stream.AndroidPrefsStore
import com.limelight.local.stream.PrefsStore
import com.limelight.local.strm.StrmResolver
import com.limelight.local.strm.StrmTarget
import com.limelight.local.wall.PluginHost
import com.limelight.local.wall.WallActivity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Snapshot returned to the `:9978` phone web console via `GET /api/state`. */
data class RemotePlaybackState(
    val title: String = "",
    val playing: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val speed: Float = 1.0f,
    val seatPreset: Int = 0,
    val environment: String = "THEATER",
    val stereoMode: String = "AUTO",
    val btDelayMs: Long = 0L,
    val activeAudioId: String = "",
    val activeSubtitleId: String = "",
    val audioTracks: List<RemoteTrackOption> = emptyList(),
    val subtitleTracks: List<RemoteTrackOption> = emptyList(),
    val episodes: List<RemoteEpisodeOption> = emptyList(),
    val activeEpisodeIndex: Int = 0,
    val qualities: List<RemoteQualityOption> = emptyList(),
    val activeQualityId: String = "",
    val resolutionBadge: String = "",
    val aspectRatio: String = "AUTO",
    val singleLoop: Boolean = false,
)

data class RemoteTrackOption(val id: String, val label: String)
data class RemoteEpisodeOption(val index: Int, val title: String)
data class RemoteQualityOption(val id: String, val label: String, val lockedReason: String? = null)

/** Typed command routed from the `:9978` phone remote to the active VR player or wall. */
sealed interface PhoneRemoteCommand {
    data class SeekDelta(val deltaSec: Int) : PhoneRemoteCommand
    data class SeekFraction(val fraction: Float) : PhoneRemoteCommand
    data class PassthroughDimDelta(val steps: Int) : PhoneRemoteCommand
    data class VolumeDelta(val steps: Int) : PhoneRemoteCommand
    data object WakeHud : PhoneRemoteCommand
    data object TogglePlay : PhoneRemoteCommand
    data object HoldSpeedStart : PhoneRemoteCommand
    data object HoldSpeedEnd : PhoneRemoteCommand
    data class SetSeat(val preset: Int) : PhoneRemoteCommand
    data class SetEnvironment(val env: String) : PhoneRemoteCommand
    data class SetStereoMode(val mode: String) : PhoneRemoteCommand
    data class SetSpeed(val speed: Float) : PhoneRemoteCommand
    data class SelectAudioTrack(val trackId: String) : PhoneRemoteCommand
    data class SelectSubtitleTrack(val trackId: String?) : PhoneRemoteCommand
    data class AdjustBtDelay(val deltaMs: Long) : PhoneRemoteCommand
    data object Recenter : PhoneRemoteCommand
    data class SetCeilingLock(val locked: Boolean) : PhoneRemoteCommand
    data object EpisodeNext : PhoneRemoteCommand
    data object EpisodePrev : PhoneRemoteCommand
    data class EpisodeSelect(val index: Int) : PhoneRemoteCommand
    data object SkipIntro : PhoneRemoteCommand
    data class SelectQuality(val qualityId: String) : PhoneRemoteCommand
    data class SetAspectRatio(val mode: String) : PhoneRemoteCommand
    data class SetSingleLoop(val enabled: Boolean) : PhoneRemoteCommand
}

/** Normalized media push payload parsed from URL, `.strm`, `.m3u`, or Bilibili BV/URL. */
sealed interface PhonePushPayload {
    data class DirectStream(val target: StrmTarget, val playlist: List<StrmTarget> = listOf(target)) : PhonePushPayload
    data class BilibiliVideo(val bvid: String, val originalInput: String) : PhonePushPayload
}

/** Result of handling a command, push, or subtitle upload. */
data class RemoteActionResult(val ok: Boolean, val message: String = "")

/** Listener implemented by [LocalPlayerXR] and/or [WallActivity] via [PhoneRemoteBridge]. */
interface PhoneRemoteHandler {
    fun currentState(): RemotePlaybackState
    fun onCommand(command: PhoneRemoteCommand): RemoteActionResult
    fun onPush(payload: PhonePushPayload): RemoteActionResult
    fun onUploadSubtitle(filename: String, content: ByteArray): RemoteActionResult
    fun onGetSettingsJson(): String = """{"ok":false,"error":"settings unavailable"}"""
    fun onApplySettingsJson(body: JsonObject): RemoteActionResult =
        RemoteActionResult(false, "settings unavailable")
    fun onProbeRemoteHostJson(body: JsonObject): RemoteHttpJsonResult =
        RemoteHttpJsonResult(503, """{"ok":false,"error":"probe unavailable"}""")
    fun onListPluginsJson(): String = """{"ok":true,"plugins":[],"instances":[]}"""
    fun onSavePluginInstance(body: JsonObject): RemoteActionResult =
        RemoteActionResult(false, "plugins unavailable")
    fun onSavePluginInstanceHttp(body: JsonObject): RemoteHttpJsonResult {
        val res = onSavePluginInstance(body)
        return RemoteHttpJsonResult(
            if (res.ok) 200 else 400,
            """{"ok":${res.ok},"message":${JsonPrimitive(res.message)}}""",
        )
    }
    fun onDeletePluginInstance(body: JsonObject): RemoteActionResult =
        RemoteActionResult(false, "plugins unavailable")
    fun onDeletePluginInstanceHttp(body: JsonObject): RemoteHttpJsonResult {
        val res = onDeletePluginInstance(body)
        return RemoteHttpJsonResult(
            if (res.ok) 200 else 400,
            """{"ok":${res.ok},"message":${JsonPrimitive(res.message)}}""",
        )
    }
    fun onStartPluginAuthHttp(body: JsonObject): RemoteHttpJsonResult =
        RemoteHttpJsonResult(503, """{"ok":false,"error":"auth unavailable"}""")
    fun onPollPluginAuthHttp(body: JsonObject): RemoteHttpJsonResult =
        RemoteHttpJsonResult(503, """{"ok":false,"error":"auth unavailable"}""")
    fun onCancelPluginAuthHttp(body: JsonObject): RemoteHttpJsonResult =
        RemoteHttpJsonResult(503, """{"ok":false,"error":"auth unavailable"}""")
    fun onLogoutPluginInstanceHttp(body: JsonObject): RemoteHttpJsonResult =
        RemoteHttpJsonResult(503, """{"ok":false,"error":"logout unavailable"}""")
    fun onListSourcesJson(): String = """{"ok":true,"sources":[]}"""
    fun onSearchJson(body: JsonObject): RemoteHttpJsonResult =
        RemoteHttpJsonResult(503, """{"ok":false,"error":"search unavailable"}""")
    fun onOpenTarget(target: RemoteOpenTarget): RemoteHttpJsonResult =
        RemoteHttpJsonResult(503, """{"ok":false,"error":"open target unavailable"}""")
    fun onLiveSettingsSynced(payload: RemoteSettingsSyncPayload) {}
}

/**
 * Persistent LAN `:9978` smartphone push & blind-touchpad remote console (`FongMi/TV` + VisionOS
 * remote ergonomics).
 *
 * Security invariants:
 * - Persistent 4-digit PIN + 128-bit pairing token persisted in [PrefsStore].
 * - `POST /api/pair` verifies PIN in constant time (`MessageDigest.isEqual`) with brute-force
 *   attempt cap and issues `HttpOnly; SameSite=Strict` cookie + token.
 * - Every `/api/state`, `/api/cmd`, `/api/push`, and `/api/subtitle` call requires a valid
 *   session token via `Cookie: dreama_remote=<token>` or `X-Remote-Token: <token>`.
 */
class PhoneRemoteServer(
    private val handler: PhoneRemoteHandler,
    private val pin: String = generatePin(),
    private val sessionToken: String = generateSessionToken(),
    private val bindAddress: InetAddress? = null,
    private val port: Int = DEFAULT_PORT,
    private val deviceTitle: String = "Dreama Quest 3S",
    private val maxFailedPairs: Int = MAX_FAILED_PAIR_ATTEMPTS,
) : Closeable {

    private val closed = AtomicBoolean(false)
    private val failedPairs = AtomicInteger(0)
    private val concurrencyGate = Semaphore(MAX_CONCURRENT_CONNECTIONS)
    private val searchGate = Semaphore(MAX_CONCURRENT_SEARCHES)
    private val workers = Executors.newFixedThreadPool(WORKER_THREADS) { r ->
        Thread(r, "depth3d-remote-9978").apply { isDaemon = true }
    }
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val socketLock = Any()
    private var shuttingDown = false
    private val activeSockets = LinkedHashSet<Socket>()

    val boundPort: Int get() = serverSocket?.localPort ?: 0
    val pairingPin: String get() = pin
    val authToken: String get() = sessionToken
    val isRunning: Boolean get() = !closed.get() && serverSocket != null

    fun start(): PhoneRemoteServer {
        val ss = ServerSocket(port, 32, bindAddress)
        serverSocket = ss
        val t = Thread({ acceptLoop(ss) }, "depth3d-remote-accept").apply { isDaemon = true }
        acceptThread = t
        t.start()
        LimeLog.info("depth3d: phone remote console listening on port ${ss.localPort}")
        return this
    }

    override fun close() {
        val snapshot: List<Socket>
        synchronized(socketLock) {
            if (shuttingDown) return
            shuttingDown = true
            closed.set(true)
            snapshot = activeSockets.toList()
            activeSockets.clear()
        }
        runCatching { serverSocket?.close() }
        acceptThread?.interrupt()
        val unstarted = workers.shutdownNow()
        for (sock in snapshot) {
            runCatching { sock.close() }
        }
        repeat(unstarted.size) {
            concurrencyGate.release()
        }
        PhoneRemoteSettingsBridge.cancelAllAuthOps()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!closed.get()) {
            val client = try {
                ss.accept()
            } catch (_: Exception) {
                break
            }
            if (closed.get() || !concurrencyGate.tryAcquire()) {
                runCatching { client.close() }
                continue
            }
            var admitted = false
            synchronized(socketLock) {
                if (!shuttingDown) {
                    try {
                        activeSockets.add(client)
                        workers.execute {
                            try {
                                handleClient(client)
                            } catch (e: Exception) {
                                if (!closed.get()) {
                                    LimeLog.warning("depth3d: phone remote error: ${e.javaClass.simpleName}")
                                }
                            } finally {
                                synchronized(socketLock) {
                                    activeSockets.remove(client)
                                }
                                runCatching { client.close() }
                                concurrencyGate.release()
                            }
                        }
                        admitted = true
                    } catch (_: RejectedExecutionException) {
                        activeSockets.remove(client)
                    }
                }
            }
            if (!admitted) {
                concurrencyGate.release()
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = SOCKET_TIMEOUT_MS
        val input = BufferedInputStream(socket.getInputStream())
        val reqLine = readAsciiLine(input) ?: return
        val parts = reqLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0].uppercase(Locale.ROOT)
        val rawTarget = parts[1]
        val path = rawTarget.substringBefore('?')
        val queryString = rawTarget.substringAfter('?', "")

        val headers = LinkedHashMap<String, String>()
        var headerCount = 0
        while (headerCount < MAX_HEADER_LINES) {
            val line = readAsciiLine(input) ?: return
            if (line.isEmpty()) break
            headerCount++
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] =
                    line.substring(colon + 1).trim()
            }
        }

        val out = socket.getOutputStream()
        val maxBody = if (path == "/api/subtitle") MAX_SUBTITLE_BODY_BYTES else MAX_JSON_BODY_BYTES
        val rawContentLength = headers["content-length"]
        val contentLength = if (rawContentLength == null) {
            0
        } else {
            val parsed = rawContentLength.toLongOrNull()
            if (parsed == null || parsed < 0L) {
                writeJson(out, 400, "Bad Request", """{"ok":false,"error":"Invalid Content-Length"}""")
                gracefulEarlyClose(socket, input)
                return
            }
            if (parsed > maxBody.toLong()) {
                writeJson(out, 413, "Payload Too Large", """{"ok":false,"error":"Request body too large"}""")
                gracefulEarlyClose(socket, input)
                return
            }
            parsed.toInt()
        }
        val bodyBytes = if (method == "POST" && contentLength > 0) {
            val buf = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(buf, read, contentLength - read)
                if (n <= 0) return
                read += n
            }
            buf
        } else {
            ByteArray(0)
        }
        if (method == "GET" && (path == "/" || path == "/index.html")) {
            writeResponse(out, 200, "OK", "text/html; charset=utf-8", PhoneRemoteWebUi.renderIndexHtml(deviceTitle))
            return
        }

        if (method == "POST" && path == "/api/pair") {
            handlePair(bodyBytes, out)
            return
        }

        // All /api/* endpoints except /api/pair strictly require a valid session token
        if (!isAuthorized(headers)) {
            writeJson(out, 401, "Unauthorized", """{"ok":false,"error":"未配对或登录已失效"}""")
            return
        }

        when {
            method == "GET" && path == "/api/state" -> {
                writeJson(out, 200, "OK", serializeState(handler.currentState()))
            }
            method == "POST" && path == "/api/cmd" -> {
                handleCommand(bodyBytes, out)
            }
            method == "POST" && path == "/api/push" -> {
                handlePush(bodyBytes, out)
            }
            method == "POST" && path == "/api/subtitle" -> {
                handleSubtitleUpload(bodyBytes, out)
            }
            method == "GET" && path == "/api/settings" -> {
                writeJson(out, 200, "OK", handler.onGetSettingsJson())
            }
            method == "POST" && path == "/api/settings" -> {
                val json = parseJsonObj(bodyBytes)
                if (json == null) {
                    writeJson(out, 400, "Bad Request", """{"ok":false,"error":"invalid json"}""")
                } else {
                    val res = handler.onApplySettingsJson(json)
                    writeJson(
                        out,
                        if (res.ok) 200 else 400,
                        if (res.ok) "OK" else "Bad Request",
                        """{"ok":${res.ok},"message":${JsonPrimitive(res.message)}}""",
                    )
                }
            }
            method == "POST" && path == "/api/remote/probe" -> {
                val json = if (bodyBytes.isEmpty()) JsonObject(emptyMap()) else parseJsonObj(bodyBytes)
                if (json == null) {
                    writeJson(out, 400, "Bad Request", """{"ok":false,"error":"invalid json"}""")
                } else {
                    val res = runCatching { handler.onProbeRemoteHostJson(json) }.getOrElse {
                        RemoteHttpJsonResult(500, errorJson(it.message ?: "probe error"))
                    }
                    writeJson(out, res.status, httpReason(res.status), res.bodyJson)
                }
            }
            method == "GET" && path == "/api/plugins" -> {
                writeJson(out, 200, "OK", handler.onListPluginsJson())
            }
            method == "POST" && path == "/api/plugins/save" -> {
                val json = parseJsonObj(bodyBytes)
                if (json == null) {
                    writeJson(out, 400, "Bad Request", """{"ok":false,"error":"invalid json"}""")
                } else {
                    val res = runCatching { handler.onSavePluginInstanceHttp(json) }.getOrElse {
                        RemoteHttpJsonResult(500, errorJson(it.message ?: "save error"))
                    }
                    writeJson(out, res.status, httpReason(res.status), res.bodyJson)
                }
            }
            method == "POST" && path == "/api/plugins/delete" -> {
                val json = parseJsonObj(bodyBytes)
                if (json == null) {
                    writeJson(out, 400, "Bad Request", """{"ok":false,"error":"invalid json"}""")
                } else {
                    val res = runCatching { handler.onDeletePluginInstanceHttp(json) }.getOrElse {
                        RemoteHttpJsonResult(500, errorJson(it.message ?: "delete error"))
                    }
                    writeJson(out, res.status, httpReason(res.status), res.bodyJson)
                }
            }
            method == "POST" && path == "/api/plugins/auth/start" -> {
                val json = parseJsonObj(bodyBytes)
                if (json == null) {
                    writeJson(out, 400, "Bad Request", """{"ok":false,"error":"invalid json"}""")
                } else {
                    val res = runCatching { handler.onStartPluginAuthHttp(json) }.getOrElse {
                        RemoteHttpJsonResult(500, errorJson(it.message ?: "auth start error"))
                    }
                    writeJson(out, res.status, httpReason(res.status), res.bodyJson)
                }
            }
            method == "POST" && path == "/api/plugins/auth/poll" -> {
                val json = parseJsonObj(bodyBytes)
                if (json == null) {
                    writeJson(out, 400, "Bad Request", """{"ok":false,"error":"invalid json"}""")
                } else {
                    val res = runCatching { handler.onPollPluginAuthHttp(json) }.getOrElse {
                        RemoteHttpJsonResult(500, errorJson(it.message ?: "auth poll error"))
                    }
                    writeJson(out, res.status, httpReason(res.status), res.bodyJson)
                }
            }
            method == "POST" && path == "/api/plugins/auth/cancel" -> {
                val json = parseJsonObj(bodyBytes)
                if (json == null) {
                    writeJson(out, 400, "Bad Request", """{"ok":false,"error":"invalid json"}""")
                } else {
                    val res = runCatching { handler.onCancelPluginAuthHttp(json) }.getOrElse {
                        RemoteHttpJsonResult(500, errorJson(it.message ?: "auth cancel error"))
                    }
                    writeJson(out, res.status, httpReason(res.status), res.bodyJson)
                }
            }
            method == "POST" && path == "/api/plugins/auth/logout" -> {
                val json = parseJsonObj(bodyBytes)
                if (json == null) {
                    writeJson(out, 400, "Bad Request", """{"ok":false,"error":"invalid json"}""")
                } else {
                    val res = runCatching { handler.onLogoutPluginInstanceHttp(json) }.getOrElse {
                        RemoteHttpJsonResult(500, errorJson(it.message ?: "logout error"))
                    }
                    writeJson(out, res.status, httpReason(res.status), res.bodyJson)
                }
            }
            method == "GET" && path == "/api/sources" -> {
                handleSources(out)
            }
            (method == "POST" || method == "GET") && path == "/api/search" -> {
                handleSearch(method, queryString, bodyBytes, out)
            }
            method == "POST" && path == "/api/open" -> {
                handleOpen(bodyBytes, out)
            }
            else -> {
                writeJson(out, 404, "Not Found", """{"ok":false,"error":"unknown endpoint"}""")
            }
        }
    }

    private fun handlePair(bodyBytes: ByteArray, out: OutputStream) {
        if (failedPairs.get() >= maxFailedPairs) {
            writeJson(out, 429, "Too Many Requests", """{"ok":false,"error":"尝试次数过多，请重启遥控服务"}""")
            return
        }
        val json = parseJsonObj(bodyBytes)
        val submittedPin = json?.str("pin")?.trim().orEmpty()
        if (submittedPin.isNotEmpty() && constantTimeEquals(submittedPin, pin)) {
            failedPairs.set(0)
            val cookie = "$COOKIE_NAME=$sessionToken; HttpOnly; SameSite=Strict; Path=/; Max-Age=2592000"
            writeResponse(
                out = out,
                status = 200,
                reason = "OK",
                contentType = "application/json; charset=utf-8",
                body = """{"ok":true,"token":${JsonPrimitive(sessionToken)}}""",
                extraHeaders = listOf("Set-Cookie: $cookie"),
            )
        } else {
            failedPairs.incrementAndGet()
            writeJson(out, 403, "Forbidden", """{"ok":false,"error":"配对码错误"}""")
        }
    }

    private fun handleCommand(bodyBytes: ByteArray, out: OutputStream) {
        val json = parseJsonObj(bodyBytes)
        val action = json?.str("action")?.trim()?.lowercase(Locale.ROOT)
        val value = json?.str("value")?.trim().orEmpty()
        val cmd = parseCommand(action, value)
        if (cmd == null) {
            writeJson(out, 400, "Bad Request", """{"ok":false,"error":"invalid command"}""")
            return
        }
        val res = runCatching { handler.onCommand(cmd) }.getOrElse {
            RemoteActionResult(false, it.message ?: "command error")
        }
        val code = if (res.ok) 200 else 400
        writeJson(
            out,
            code,
            if (res.ok) "OK" else "Bad Request",
            """{"ok":${res.ok},"message":${JsonPrimitive(res.message)}}""",
        )
    }

    private fun handlePush(bodyBytes: ByteArray, out: OutputStream) {
        val json = parseJsonObj(bodyBytes)
        val raw = json?.str("payload") ?: json?.str("url") ?: json?.str("input") ?: ""
        val parsed = parsePushPayload(raw)
        if (parsed == null) {
            writeJson(out, 400, "Bad Request", """{"ok":false,"error":"无法识别的链接或内容"}""")
            return
        }
        val res = runCatching { handler.onPush(parsed) }.getOrElse {
            RemoteActionResult(false, it.message ?: "push error")
        }
        writeJson(
            out,
            if (res.ok) 200 else 400,
            if (res.ok) "OK" else "Bad Request",
            """{"ok":${res.ok},"message":${JsonPrimitive(res.message)}}""",
        )
    }

    private fun handleSubtitleUpload(bodyBytes: ByteArray, out: OutputStream) {
        val json = parseJsonObj(bodyBytes)
        val filename = json?.str("filename")?.trim().orEmpty().ifEmpty { "remote.srt" }
        val rawText = json?.str("content")
        val rawB64 = json?.str("contentBase64")
        val payloadBytes = when {
            !rawText.isNullOrBlank() -> rawText.toByteArray(StandardCharsets.UTF_8)
            !rawB64.isNullOrBlank() -> runCatching {
                java.util.Base64.getDecoder().decode(rawB64)
            }.getOrNull()
            else -> null
        }
        if (payloadBytes == null || payloadBytes.isEmpty()) {
            writeJson(out, 400, "Bad Request", """{"ok":false,"error":"字幕内容为空"}""")
            return
        }
        val ext = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext !in ALLOWED_SUB_EXTS) {
            writeJson(out, 400, "Bad Request", """{"ok":false,"error":"仅支持 .srt / .ass / .ssa / .vtt"}""")
            return
        }
        val res = runCatching {
            handler.onUploadSubtitle(filename, payloadBytes)
        }.getOrElse {
            RemoteActionResult(false, it.message ?: "subtitle error")
        }
        writeJson(
            out,
            if (res.ok) 200 else 400,
            if (res.ok) "OK" else "Bad Request",
            """{"ok":${res.ok},"message":${JsonPrimitive(res.message)}}""",
        )
    }

    private fun handleSources(out: OutputStream) {
        if (!searchGate.tryAcquire()) {
            writeJson(out, 429, "Too Many Requests", """{"ok":false,"error":"片源加载繁忙，请稍候重试"}""")
            return
        }
        try {
            val body = handler.onListSourcesJson()
            writeJson(out, 200, "OK", body)
        } catch (t: Throwable) {
            writeJson(
                out,
                500,
                "Internal Server Error",
                errorJson(t.message ?: "sources error"),
            )
        } finally {
            searchGate.release()
        }
    }

    private fun handleSearch(method: String, queryString: String, bodyBytes: ByteArray, out: OutputStream) {
        if (!searchGate.tryAcquire()) {
            writeJson(out, 429, "Too Many Requests", """{"ok":false,"error":"搜索繁忙，请稍候重试"}""")
            return
        }
        try {
            val json = if (method == "POST") {
                parseJsonObj(bodyBytes)
            } else {
                parseQueryStringToJson(queryString)
            }
            if (json == null) {
                writeJson(out, 400, "Bad Request", """{"ok":false,"error":"invalid search request"}""")
                return
            }
            val res = runCatching { handler.onSearchJson(json) }.getOrElse {
                RemoteHttpJsonResult(500, errorJson(it.message ?: "search error"))
            }
            writeJson(out, res.status, httpReason(res.status), res.bodyJson)
        } finally {
            searchGate.release()
        }
    }

    private fun handleOpen(bodyBytes: ByteArray, out: OutputStream) {
        val json = parseJsonObj(bodyBytes)
        if (json == null) {
            writeJson(out, 400, "Bad Request", """{"ok":false,"error":"invalid json"}""")
            return
        }
        val target = PhoneRemoteCatalogBridge.parseOpenTarget(json)
        if (target == null) {
            writeJson(out, 400, "Bad Request", """{"ok":false,"error":"无效的打开目标参数"}""")
            return
        }
        val res = runCatching { handler.onOpenTarget(target) }.getOrElse {
            RemoteHttpJsonResult(500, errorJson(it.message ?: "open error"))
        }
        writeJson(out, res.status, httpReason(res.status), res.bodyJson)
    }

    internal fun parseQueryStringToJson(qs: String): JsonObject {
        if (qs.isBlank()) return JsonObject(emptyMap())
        if (qs.any { it <= '\u001f' || it == '\u007f' }) return JsonObject(emptyMap())
        val parsed = runCatching {
            HttpUrl.Builder()
                .scheme("http")
                .host("localhost")
                .encodedQuery(qs)
                .build()
        }.getOrNull() ?: return JsonObject(emptyMap())
        val map = LinkedHashMap<String, String>()
        for (i in 0 until parsed.querySize) {
            val k = parsed.queryParameterName(i).trim()
            val v = (parsed.queryParameterValue(i) ?: "").trim()
            if (k.isNotEmpty()) map[k] = v
        }
        return buildJsonObject {
            for ((k, v) in map) put(k, v)
        }
    }

    private fun httpReason(status: Int): String = when (status) {
        200 -> "OK"
        202 -> "Accepted"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        409 -> "Conflict"
        429 -> "Too Many Requests"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        504 -> "Gateway Timeout"
        else -> "Internal Server Error"
    }

    private fun isAuthorized(headers: Map<String, String>): Boolean {
        val headerToken = headers["x-remote-token"]?.trim()
        if (!headerToken.isNullOrEmpty() && constantTimeEquals(headerToken, sessionToken)) {
            return true
        }
        val cookieHeader = headers["cookie"] ?: return false
        for (part in cookieHeader.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val k = part.substring(0, eq).trim()
            val v = part.substring(eq + 1).trim()
            if (k == COOKIE_NAME && v.isNotEmpty() && constantTimeEquals(v, sessionToken)) {
                return true
            }
        }
        return false
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder(64)
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > MAX_LINE_LEN) return null
        }
        return sb.toString()
    }

    // RFC 7230 §6.6: half-close output (FIN) and drain a bounded prefix before socket.close()
    // so Windows Winsock does not emit TCP RST while the peer is still flushing its request body.
    private fun gracefulEarlyClose(socket: Socket, input: InputStream) {
        runCatching { socket.shutdownOutput() }
        runCatching {
            socket.soTimeout = 150
            val scratch = ByteArray(4096)
            var drained = 0
            while (drained < 256 * 1024 && !closed.get()) {
                val n = input.read(scratch)
                if (n <= 0) break
                drained += n
            }
        }
    }

    private fun writeJson(out: OutputStream, status: Int, reason: String, json: String) {
        writeResponse(out, status, reason, "application/json; charset=utf-8", json)
    }

    private fun writeResponse(
        out: OutputStream,
        status: Int,
        reason: String,
        contentType: String,
        body: String,
        extraHeaders: List<String> = emptyList(),
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val headerText = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            for (h in extraHeaders) {
                append(h).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }.toByteArray(StandardCharsets.US_ASCII)
        out.write(headerText)
        out.write(bytes)
        out.flush()
    }

    companion object {
        const val DEFAULT_PORT = 9978
        const val COOKIE_NAME = "dreama_remote"
        const val PREFS_NAME = "depth3d_phone_remote_9978"
        const val MAX_FAILED_PAIR_ATTEMPTS = 8
        private const val MAX_CONCURRENT_CONNECTIONS = 12
        private const val MAX_CONCURRENT_SEARCHES = 2
        private const val WORKER_THREADS = 6
        private const val SOCKET_TIMEOUT_MS = 5_000
        private const val MAX_HEADER_LINES = 64
        private const val MAX_LINE_LEN = 4096
        internal const val MAX_JSON_BODY_BYTES = 128 * 1024
        private const val MAX_SUBTITLE_BODY_BYTES = 4 * 1024 * 1024
        private val ALLOWED_SUB_EXTS = setOf("srt", "ass", "ssa", "vtt")
        private val BVID_RE = Regex("""\b(BV[0-9A-Za-z]{10})\b""")
        private val LENIENT_JSON = Json { ignoreUnknownKeys = true; isLenient = true }
        private val RANDOM = SecureRandom()

        private fun errorJson(message: String): String =
            JSONObject().put("ok", false).put("error", message).toString()

        @JvmStatic
        fun generatePin(): String = (1000 + RANDOM.nextInt(9000)).toString()

        @JvmStatic
        fun generateSessionToken(): String {
            val raw = ByteArray(18)
            RANDOM.nextBytes(raw)
            return raw.toByteString().base64Url().trimEnd('=')
        }

        /** Loads or creates a persistent 4-digit PIN and 128-bit pairing token in [prefs]. */
        @JvmStatic
        fun loadOrCreateCredentials(prefs: PrefsStore): Pair<String, String> {
            val savedPin = prefs.getString("pin", null)?.takeIf { it.length == 4 && it.all(Char::isDigit) }
            val savedToken = prefs.getString("token", null)?.takeIf { it.length >= 16 }
            if (savedPin != null && savedToken != null) {
                return savedPin to savedToken
            }
            val pin = savedPin ?: generatePin()
            val token = savedToken ?: generateSessionToken()
            prefs.batch { p ->
                p.putString("pin", pin)
                p.putString("token", token)
            }
            return pin to token
        }

        @JvmStatic
        fun parseCommand(action: String?, value: String): PhoneRemoteCommand? = when (action) {
            "seek_delta" -> value.toIntOrNull()?.let { PhoneRemoteCommand.SeekDelta(it.coerceIn(-600, 600)) }
            "seek_frac", "seek_fraction" -> value.toFloatOrNull()?.takeIf { it.isFinite() }?.let {
                PhoneRemoteCommand.SeekFraction(it.coerceIn(0f, 1f))
            }
            "passthrough_dim_delta", "dim_delta" -> value.toIntOrNull()?.let { PhoneRemoteCommand.PassthroughDimDelta(it.coerceIn(-10, 10)) }
            "volume_delta" -> value.toIntOrNull()?.let { PhoneRemoteCommand.VolumeDelta(it.coerceIn(-10, 10)) }
            "wake_hud" -> PhoneRemoteCommand.WakeHud
            "toggle_play" -> PhoneRemoteCommand.TogglePlay
            "hold_speed_start" -> PhoneRemoteCommand.HoldSpeedStart
            "hold_speed_end" -> PhoneRemoteCommand.HoldSpeedEnd
            "seat", "set_seat" -> value.toIntOrNull()?.takeIf { it in 0..3 }?.let { PhoneRemoteCommand.SetSeat(it) }
            "env" -> value.uppercase(Locale.ROOT).takeIf { it.isNotEmpty() }?.let { PhoneRemoteCommand.SetEnvironment(it) }
            "stereo" -> value.uppercase(Locale.ROOT).takeIf { it.isNotEmpty() }?.let { PhoneRemoteCommand.SetStereoMode(it) }
            "speed", "set_speed" -> value.toFloatOrNull()?.takeIf { it.isFinite() }?.let { PhoneRemoteCommand.SetSpeed(it) }
            "audio_track", "select_audio" -> value.takeIf { it.isNotEmpty() }?.let { PhoneRemoteCommand.SelectAudioTrack(it) }
            "subtitle_track", "select_subtitle" -> PhoneRemoteCommand.SelectSubtitleTrack(value.takeIf { it.isNotEmpty() })
            "bt_delay_delta" -> value.toLongOrNull()?.let { PhoneRemoteCommand.AdjustBtDelay(it.coerceIn(-250L, 250L)) }
            "recenter" -> PhoneRemoteCommand.Recenter
            "ceiling_lock" -> PhoneRemoteCommand.SetCeilingLock(value == "1" || value.equals("true", ignoreCase = true))
            "episode_next" -> PhoneRemoteCommand.EpisodeNext
            "episode_prev" -> PhoneRemoteCommand.EpisodePrev
            "episode_select" -> value.toIntOrNull()?.takeIf { it >= 0 }?.let { PhoneRemoteCommand.EpisodeSelect(it) }
            "skip_intro" -> PhoneRemoteCommand.SkipIntro
            "select_quality", "quality" -> value.takeIf { it.isNotEmpty() }?.let { PhoneRemoteCommand.SelectQuality(it) }
            "aspect_ratio", "set_aspect" -> value.uppercase(Locale.ROOT).takeIf { it.isNotEmpty() }?.let { PhoneRemoteCommand.SetAspectRatio(it) }
            "single_loop", "set_loop" -> PhoneRemoteCommand.SetSingleLoop(value == "1" || value.equals("true", ignoreCase = true))
            else -> null
        }

        /**
         * Parses a user-pasted push payload: Bilibili BV / URL, `.m3u` / `.strm` text, or direct
         * HTTP/HLS/MP4/MKV URL.
         */
        @JvmStatic
        fun parsePushPayload(raw: String): PhonePushPayload? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            // Detect Bilibili BV ID or bilibili.com/video/BV...
            if (trimmed.contains("bilibili.com", ignoreCase = true) ||
                trimmed.contains("b23.tv", ignoreCase = true) ||
                trimmed.startsWith("BV", ignoreCase = false)
            ) {
                BVID_RE.find(trimmed)?.groupValues?.getOrNull(1)?.let { bvid ->
                    return PhonePushPayload.BilibiliVideo(bvid, trimmed)
                }
            }
            val playlist = StrmResolver.parsePlaylist(trimmed)
            if (playlist.isNotEmpty()) {
                return PhonePushPayload.DirectStream(playlist.first(), playlist)
            }
            return null
        }

        @JvmStatic
        fun serializeState(state: RemotePlaybackState): String {
            val audioArr = JsonArray(
                state.audioTracks.map {
                    JsonObject(mapOf("id" to JsonPrimitive(it.id), "label" to JsonPrimitive(it.label)))
                },
            )
            val subArr = JsonArray(
                state.subtitleTracks.map {
                    JsonObject(mapOf("id" to JsonPrimitive(it.id), "label" to JsonPrimitive(it.label)))
                },
            )
            val epArr = JsonArray(
                state.episodes.map {
                    JsonObject(mapOf("index" to JsonPrimitive(it.index), "title" to JsonPrimitive(it.title)))
                },
            )
            val qualArr = JsonArray(
                state.qualities.map { q ->
                    buildJsonObject {
                        put("id", q.id)
                        put("label", q.label)
                        if (!q.lockedReason.isNullOrBlank()) {
                            put("lockedReason", q.lockedReason)
                        }
                    }
                },
            )
            val obj = JsonObject(
                mapOf(
                    "ok" to JsonPrimitive(true),
                    "title" to JsonPrimitive(state.title),
                    "playing" to JsonPrimitive(state.playing),
                    "positionMs" to JsonPrimitive(state.positionMs),
                    "durationMs" to JsonPrimitive(state.durationMs),
                    "speed" to JsonPrimitive(state.speed),
                    "seatPreset" to JsonPrimitive(state.seatPreset),
                    "environment" to JsonPrimitive(state.environment),
                    "stereoMode" to JsonPrimitive(state.stereoMode),
                    "btDelayMs" to JsonPrimitive(state.btDelayMs),
                    "activeAudioId" to JsonPrimitive(state.activeAudioId),
                    "activeSubtitleId" to JsonPrimitive(state.activeSubtitleId),
                    "audioTracks" to audioArr,
                    "subtitleTracks" to subArr,
                    "episodes" to epArr,
                    "activeEpisodeIndex" to JsonPrimitive(state.activeEpisodeIndex),
                    "qualities" to qualArr,
                    "activeQualityId" to JsonPrimitive(state.activeQualityId),
                    "resolutionBadge" to JsonPrimitive(state.resolutionBadge),
                    "aspectRatio" to JsonPrimitive(state.aspectRatio),
                    "singleLoop" to JsonPrimitive(state.singleLoop),
                ),
            )
            return obj.toString()
        }

        internal fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(
                a.toByteArray(StandardCharsets.UTF_8),
                b.toByteArray(StandardCharsets.UTF_8),
            )

        private fun parseJsonObj(bytes: ByteArray): JsonObject? {
            if (bytes.isEmpty()) return null
            val text = String(bytes, StandardCharsets.UTF_8)
            return runCatching { LENIENT_JSON.parseToJsonElement(text).jsonObject }.getOrNull()
        }

        private fun JsonObject.str(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull
    }
}

/**
 * Process-wide host bridge holding the singleton `:9978` [PhoneRemoteServer] and routing commands,
 * stateless catalog queries, and typed [RemoteOpenTarget] handoffs between [LocalPlayerXR] and
 * [WallActivity] with dual-host reference-counted lifecycle safety.
 */
object PhoneRemoteBridge {
    private val lifecycleLock = Any()

    @Volatile
    private var activePlayer: PhoneRemoteHandler? = null

    @Volatile
    private var wallFallback: PhoneRemoteHandler? = null

    @Volatile
    private var playerForeground: Boolean = false

    @Volatile
    private var wallForeground: Boolean = false

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var server: PhoneRemoteServer? = null

    @Volatile
    private var pendingWallTarget: RemoteOpenTarget? = null

    @Volatile
    private var wallTargetDeliveredCallback: ((RemoteOpenTarget) -> Unit)? = null

    @Volatile
    private var wallPlayNonPluginCallback: ((RemoteOpenTarget.PlaySourceItem) -> RemoteActionResult)? = null

    @Volatile
    private var wallStarterOverride: ((Context, RemoteOpenTarget) -> Boolean)? = null

    @Volatile
    private var pluginPlayerStarterOverride: ((Context, RemoteOpenTarget.PlaySourceItem) -> Boolean)? = null

    @Volatile
    private var catalogDataSourceOverride: RemoteCatalogDataSource? = null

    @JvmStatic
    fun attachPlayer(handler: PhoneRemoteHandler) {
        synchronized(lifecycleLock) {
            activePlayer = handler
        }
    }

    @JvmStatic
    fun detachPlayer(handler: PhoneRemoteHandler) {
        releasePlayer(handler)
    }

    /**
     * Releases a [LocalPlayerXR] owner by identity. Closes the shared `:9978` server ONLY when
     * no wall or player host remains attached (P0-5).
     */
    @JvmStatic
    fun releasePlayer(handler: PhoneRemoteHandler) {
        synchronized(lifecycleLock) {
            if (activePlayer === handler) {
                activePlayer = null
                playerForeground = false
            }
            if (activePlayer == null && wallFallback == null) {
                stopLocked()
            }
        }
    }

    @JvmStatic
    fun setPlayerForeground(handler: PhoneRemoteHandler, foreground: Boolean) {
        synchronized(lifecycleLock) {
            if (activePlayer === handler) {
                playerForeground = foreground
            }
        }
    }

    @JvmStatic
    fun attachWallFallback(handler: PhoneRemoteHandler) {
        synchronized(lifecycleLock) {
            wallFallback = handler
        }
    }

    @JvmStatic
    fun detachWallFallback(handler: PhoneRemoteHandler) {
        releaseWallFallback(handler)
    }

    /**
     * Releases a [WallActivity] owner by identity. Never shuts down `:9978` while [LocalPlayerXR]
     * is still attached; shuts down cleanly once the last owner exits (P0-5).
     */
    @JvmStatic
    fun releaseWallFallback(handler: PhoneRemoteHandler) {
        synchronized(lifecycleLock) {
            if (wallFallback === handler) {
                wallFallback = null
                wallForeground = false
                wallTargetDeliveredCallback = null
                wallPlayNonPluginCallback = null
            }
            if (activePlayer == null && wallFallback == null) {
                stopLocked()
            }
        }
    }

    @JvmStatic
    fun setWallForeground(handler: PhoneRemoteHandler, foreground: Boolean) {
        synchronized(lifecycleLock) {
            if (wallFallback === handler) {
                wallForeground = foreground
            }
        }
    }

    @JvmStatic
    fun registerWallOpenCallbacks(
        handler: PhoneRemoteHandler,
        onTarget: (RemoteOpenTarget) -> Unit,
        onPlayNonPlugin: ((RemoteOpenTarget.PlaySourceItem) -> RemoteActionResult)? = null,
    ) {
        synchronized(lifecycleLock) {
            if (wallFallback === handler) {
                wallTargetDeliveredCallback = onTarget
                wallPlayNonPluginCallback = onPlayNonPlugin
            }
        }
    }

    @JvmStatic
    fun consumePendingWallTarget(): RemoteOpenTarget? = synchronized(lifecycleLock) {
        val t = pendingWallTarget
        pendingWallTarget = null
        if (t != null && !isTargetAllowedByPrivacy(appContext, t)) null else t
    }

    @JvmStatic
    fun hasActiveOwners(): Boolean = synchronized(lifecycleLock) {
        activePlayer != null || wallFallback != null
    }

    @JvmStatic
    fun ensureStarted(context: Context): PhoneRemoteServer? = synchronized(lifecycleLock) {
        val app = context.applicationContext ?: context
        appContext = app
        server?.takeIf { it.isRunning }?.let { return it }
        val prefs = AndroidPrefsStore(app.getSharedPreferences(PhoneRemoteServer.PREFS_NAME, Context.MODE_PRIVATE))
        val (pin, token) = PhoneRemoteServer.loadOrCreateCredentials(prefs)
        val composite = buildCompositeHandler(app)
        try {
            PhoneRemoteServer(handler = composite, pin = pin, sessionToken = token).start().also {
                server = it
            }
        } catch (e: Exception) {
            LimeLog.warning("depth3d: failed to bind phone remote :9978 (${e.javaClass.simpleName}): ${e.message}")
            null
        }
    }

    /**
     * Test/JVM hook to bind on an explicit address/port (e.g. `127.0.0.1:0`) while exercising
     * the exact same dual-host reference counting and routing logic.
     */
    internal fun ensureStartedForTest(
        context: Context,
        bindAddress: InetAddress = InetAddress.getLoopbackAddress(),
        port: Int = 0,
        pin: String = "4321",
        token: String = "tok_bridge_test_123456",
        catalogDataSource: RemoteCatalogDataSource? = null,
        wallStarter: ((Context, RemoteOpenTarget) -> Boolean)? = null,
        pluginPlayerStarter: ((Context, RemoteOpenTarget.PlaySourceItem) -> Boolean)? = null,
    ): PhoneRemoteServer = synchronized(lifecycleLock) {
        catalogDataSourceOverride = catalogDataSource
        wallStarterOverride = wallStarter
        pluginPlayerStarterOverride = pluginPlayerStarter
        server?.takeIf { it.isRunning }?.let { return it }
        val app = context.applicationContext ?: context
        appContext = app
        PhoneRemoteServer(
            handler = buildCompositeHandler(app),
            pin = pin,
            sessionToken = token,
            bindAddress = bindAddress,
            port = port,
        ).start().also {
            server = it
        }
    }

    internal fun resetForTest() = synchronized(lifecycleLock) {
        stopLocked()
        appContext = null
        activePlayer = null
        wallFallback = null
        playerForeground = false
        wallForeground = false
        pendingWallTarget = null
        wallTargetDeliveredCallback = null
        wallPlayNonPluginCallback = null
        wallStarterOverride = null
        pluginPlayerStarterOverride = null
        catalogDataSourceOverride = null
        PhoneRemoteCatalogBridge.privacySnapshotOverride = null
        PhoneRemoteSettingsBridge.resetForTest()
    }

    private fun buildCompositeHandler(app: Context): PhoneRemoteHandler = object : PhoneRemoteHandler {
        private fun preferredPlaybackHandler(): PhoneRemoteHandler? = synchronized(lifecycleLock) {
            val p = activePlayer
            val w = wallFallback
            when {
                p != null && playerForeground -> p
                w != null && wallForeground -> w
                p != null -> p
                else -> w
            }
        }

        override fun currentState(): RemotePlaybackState =
            preferredPlaybackHandler()?.currentState() ?: RemotePlaybackState()

        override fun onCommand(command: PhoneRemoteCommand): RemoteActionResult =
            preferredPlaybackHandler()?.onCommand(command)
                ?: RemoteActionResult(false, "当前没有活跃播放会话")

        override fun onPush(payload: PhonePushPayload): RemoteActionResult {
            if (!isPushAllowedByPrivacy(app, payload)) {
                return RemoteActionResult(false, "未找到指定播放源")
            }
            if (payload is PhonePushPayload.BilibiliVideo) {
                wallFallback?.let { return it.onPush(payload) }
            }
            return preferredPlaybackHandler()?.onPush(payload)
                ?: RemoteActionResult(false, "应用未就绪")
        }

        override fun onUploadSubtitle(filename: String, content: ByteArray): RemoteActionResult =
            activePlayer?.onUploadSubtitle(filename, content)
                ?: RemoteActionResult(false, "请先开始播放视频再上传字幕")

        override fun onGetSettingsJson(): String =
            PhoneRemoteSettingsBridge.readSettingsJson(app)

        override fun onApplySettingsJson(body: JsonObject): RemoteActionResult =
            PhoneRemoteSettingsBridge.applySettingsJson(app, body) { payload ->
                activePlayer?.onLiveSettingsSynced(payload)
            }

        override fun onProbeRemoteHostJson(body: JsonObject): RemoteHttpJsonResult =
            PhoneRemoteSettingsBridge.probeRemoteHostJson(app, body)

        override fun onListPluginsJson(): String =
            PhoneRemoteSettingsBridge.listPluginsJson(app)

        override fun onSavePluginInstance(body: JsonObject): RemoteActionResult =
            PhoneRemoteSettingsBridge.savePluginInstance(app, body)

        override fun onSavePluginInstanceHttp(body: JsonObject): RemoteHttpJsonResult =
            PhoneRemoteSettingsBridge.savePluginInstanceHttp(app, body)

        override fun onDeletePluginInstance(body: JsonObject): RemoteActionResult =
            PhoneRemoteSettingsBridge.deletePluginInstance(app, body)

        override fun onDeletePluginInstanceHttp(body: JsonObject): RemoteHttpJsonResult =
            PhoneRemoteSettingsBridge.deletePluginInstanceHttp(app, body)

        override fun onStartPluginAuthHttp(body: JsonObject): RemoteHttpJsonResult =
            PhoneRemoteSettingsBridge.startPluginAuthHttp(app, body)

        override fun onPollPluginAuthHttp(body: JsonObject): RemoteHttpJsonResult =
            PhoneRemoteSettingsBridge.pollPluginAuthHttp(app, body)

        override fun onCancelPluginAuthHttp(body: JsonObject): RemoteHttpJsonResult =
            PhoneRemoteSettingsBridge.cancelPluginAuthHttp(body)

        override fun onLogoutPluginInstanceHttp(body: JsonObject): RemoteHttpJsonResult =
            PhoneRemoteSettingsBridge.logoutPluginInstanceHttp(app, body)

        override fun onListSourcesJson(): String {
            val ds = catalogDataSourceOverride ?: AppRemoteCatalogDataSource(app)
            return PhoneRemoteCatalogBridge.listSourcesJson(ds)
        }

        override fun onSearchJson(body: JsonObject): RemoteHttpJsonResult {
            val ds = catalogDataSourceOverride ?: AppRemoteCatalogDataSource(app)
            return PhoneRemoteCatalogBridge.searchJson(ds, body)
        }

        override fun onOpenTarget(target: RemoteOpenTarget): RemoteHttpJsonResult =
            dispatchOpenTarget(app, target)
    }

    internal fun dispatchOpenTarget(app: Context, target: RemoteOpenTarget): RemoteHttpJsonResult {
        val snapshot = synchronized(lifecycleLock) {
            HostSnapshot(
                hasPlayer = activePlayer != null,
                hasWall = wallFallback != null,
                playerFg = playerForeground,
                wallFg = wallForeground,
                wallCallback = wallTargetDeliveredCallback,
                wallPlayNonPlugin = wallPlayNonPluginCallback,
                wallStarter = wallStarterOverride,
                pluginStarter = pluginPlayerStarterOverride,
            )
        }

        val playerInForeground = snapshot.hasPlayer && snapshot.playerFg
        val wallInForeground = snapshot.hasWall && snapshot.wallFg
        if (!playerInForeground && !wallInForeground) {
            return RemoteHttpJsonResult(503, """{"ok":false,"error":"头显应用未处于前台，无法推送打开"}""")
        }

        if (!isTargetAllowedByPrivacy(app, target)) {
            return RemoteHttpJsonResult(404, """{"ok":false,"error":"未找到指定播放源"}""")
        }

        if (target is RemoteOpenTarget.PlaySourceItem) {
            if (target.sourceId.startsWith(PluginHost.PLUGIN_SOURCE_PREFIX)) {
                val instanceId = target.sourceId.removePrefix(PluginHost.PLUGIN_SOURCE_PREFIX)
                if (instanceId.isBlank()) {
                    return RemoteHttpJsonResult(400, """{"ok":false,"error":"无效的插件实例 ID"}""")
                }
                val customStarter = snapshot.pluginStarter
                val launched = if (customStarter != null) {
                    customStarter(app, target)
                } else {
                    runCatching {
                        val intent = PluginPlayerLaunch.createIntent(
                            context = app,
                            instanceId = instanceId,
                            sourceId = target.sourceId,
                            itemId = target.itemId,
                            title = target.title,
                            startMs = target.startMs,
                            durationMs = null,
                            parentId = target.parentId,
                            siblingQueue = target.siblingQueue,
                        )
                        VrLaunchHelper.applyVrLaunchFlags(intent)
                        app.startActivity(intent)
                        true
                    }.getOrDefault(false)
                }
                return if (launched) {
                    RemoteHttpJsonResult(200, """{"ok":true,"message":"已在头显启动播放"}""")
                } else {
                    RemoteHttpJsonResult(500, """{"ok":false,"error":"启动头显播放器失败"}""")
                }
            }
            val nonPluginCb = snapshot.wallPlayNonPlugin
            if (wallInForeground && nonPluginCb != null) {
                val res = nonPluginCb(target)
                return RemoteHttpJsonResult(
                    if (res.ok) 200 else 502,
                    """{"ok":${res.ok},"message":${JsonPrimitive(res.message)}}""",
                )
            }
            return routeTargetToWall(
                app = app,
                target = target,
                snapshot = snapshot,
                acceptedStatus = 202,
                acceptedMessage = "已唤起头显影院墙，准备打开视频",
            )
        }

        return routeTargetToWall(app, target, snapshot)
    }

    private fun routeTargetToWall(
        app: Context,
        target: RemoteOpenTarget,
        snapshot: HostSnapshot,
        acceptedStatus: Int = 200,
        acceptedMessage: String = "已唤起头显并跳转目标页面",
    ): RemoteHttpJsonResult {
        if (snapshot.hasWall && snapshot.wallFg && snapshot.wallCallback != null) {
            snapshot.wallCallback.invoke(target)
            return RemoteHttpJsonResult(200, """{"ok":true,"message":"已推送至头显画面"}""")
        }

        synchronized(lifecycleLock) {
            pendingWallTarget = target
        }

        val customWallStarter = snapshot.wallStarter
        val broughtForward = if (customWallStarter != null) {
            customWallStarter(app, target)
        } else {
            runCatching {
                val intent = Intent(app, WallActivity::class.java)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    )
                app.startActivity(intent)
                true
            }.getOrDefault(false)
        }

        if (!broughtForward) {
            synchronized(lifecycleLock) {
                if (pendingWallTarget === target) pendingWallTarget = null
            }
            return RemoteHttpJsonResult(503, """{"ok":false,"error":"无法唤起头显影院墙"}""")
        }
        return RemoteHttpJsonResult(
            acceptedStatus,
            """{"ok":true,"message":${JsonPrimitive(acceptedMessage)}}""",
        )
    }

    internal fun isTargetAllowedByPrivacy(app: Context?, target: RemoteOpenTarget): Boolean {
        val privacy = PhoneRemoteCatalogBridge.currentPrivacySnapshot()
        if (!privacy.loaded) return false
        return when (target) {
            is RemoteOpenTarget.PlaySourceItem -> !privacy.isExcluded(target.sourceId)
            is RemoteOpenTarget.SourceItemDetail -> !privacy.isExcluded(target.sourceId)
            is RemoteOpenTarget.SourceBrowse -> !privacy.isExcluded(target.sourceId)
            is RemoteOpenTarget.GlobalSearch -> {
                val sid = target.targetSourceId
                sid == null || sid == PhoneRemoteCatalogBridge.LIBRARY_SOURCE_ID || !privacy.isExcluded(sid)
            }
            is RemoteOpenTarget.LibraryTitle -> {
                if (!privacy.loaded || privacy.resetPending) return false
                if (privacy.excludedSourceIds.isEmpty()) return true
                PluginFavoriteKey.decode(target.titleKey)?.let { decoded ->
                    return !privacy.isExcluded(decoded.first)
                }
                if (app == null) return false
                runCatching {
                    kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                        WallDatabase.get(app).libraryFiles().listActiveByTitleKeys(listOf(target.titleKey)).isNotEmpty()
                    }
                }.getOrDefault(false)
            }
        }
    }

    private fun isPushAllowedByPrivacy(app: Context, payload: PhonePushPayload): Boolean {
        val privacy = PhoneRemoteCatalogBridge.currentPrivacySnapshot()
        if (!privacy.loaded) return false
        return when (payload) {
            is PhonePushPayload.DirectStream -> {
                val targetIds = PrivacyLaunchGate.candidateSourceIdsForApp(app, dataUri = payload.target.streamUri)
                if (targetIds.any { privacy.isExcluded(it) }) return false
                payload.playlist.all { entry ->
                    val ids = PrivacyLaunchGate.candidateSourceIdsForApp(app, dataUri = entry.streamUri)
                    ids.none { privacy.isExcluded(it) }
                }
            }
            is PhonePushPayload.BilibiliVideo -> true
        }
    }

    private data class HostSnapshot(
        val hasPlayer: Boolean,
        val hasWall: Boolean,
        val playerFg: Boolean,
        val wallFg: Boolean,
        val wallCallback: ((RemoteOpenTarget) -> Unit)?,
        val wallPlayNonPlugin: ((RemoteOpenTarget.PlaySourceItem) -> RemoteActionResult)?,
        val wallStarter: ((Context, RemoteOpenTarget) -> Boolean)?,
        val pluginStarter: ((Context, RemoteOpenTarget.PlaySourceItem) -> Boolean)?,
    )

    /**
     * Returns the current `:9978` LAN discovery snapshot (URL + 4-digit PIN) for headset QR cards.
     */
    @JvmStatic
    @JvmOverloads
    fun consoleDiscovery(context: Context? = null): RemoteConsoleDiscovery {
        val s = synchronized(lifecycleLock) { server }
        if (s == null || !s.isRunning) {
            return RemoteConsoleDiscovery(running = false)
        }
        val port = s.boundPort.takeIf { it > 0 } ?: PhoneRemoteServer.DEFAULT_PORT
        val ip = detectLocalLanIpv4()
        val url = ip?.let { "http://$it:$port" }
        return RemoteConsoleDiscovery(
            running = true,
            port = port,
            lanIp = ip,
            url = url,
            pin = s.pairingPin,
        )
    }

    @JvmStatic
    fun detectLocalLanIpv4(): String? {
        val candidates = ArrayList<Inet4Address>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address) {
                        candidates += a
                    }
                }
            }
        }
        return pickBestLanIpv4(candidates)
    }

    /** Pure IPv4 picker preferring RFC1918 site-local LAN addresses (`192.168.*` > `10.*` > `172.16-31.*`). */
    @JvmStatic
    fun pickBestLanIpv4(candidates: Iterable<Inet4Address>): String? {
        val usable = candidates.filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress }
        if (usable.isEmpty()) return null
        fun score(addr: Inet4Address): Int {
            val host = addr.hostAddress ?: return 0
            return when {
                host.startsWith("192.168.") -> 40
                host.startsWith("10.") -> 30
                addr.isSiteLocalAddress -> 20
                else -> 10
            }
        }
        return usable.maxByOrNull(::score)?.hostAddress
    }

    @JvmStatic
    fun pairingPin(): String? = server?.pairingPin

    @JvmStatic
    fun boundPort(): Int = server?.boundPort ?: 0

    @JvmStatic
    fun stop() = synchronized(lifecycleLock) {
        stopLocked()
    }

    private fun stopLocked() {
        server?.close()
        server = null
    }
}
