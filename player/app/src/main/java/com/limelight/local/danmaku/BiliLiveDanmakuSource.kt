package com.limelight.local.danmaku

import com.limelight.LimeLog
import com.limelight.local.plugin.DanmakuItem
import com.limelight.local.plugin.DanmakuMode
import com.limelight.local.plugin.HostDanmakuTransport
import com.limelight.local.plugin.HostWebSocketConnection
import com.limelight.local.plugin.HostWebSocketConnector
import com.limelight.local.plugin.HostWebSocketListener
import com.limelight.local.plugin.LiveDanmakuConfig
import com.limelight.local.plugin.LiveDanmakuHost
import com.limelight.local.plugin.PluginCrypto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Decoded result of one Bilibili Live WebSocket binary frame (may contain multiple
 * concatenated or zlib-compressed inner packets).
 */
data class ParsedBiliLiveFrame(
    val authAcked: Boolean = false,
    val popularity: Int? = null,
    val items: List<DanmakuItem> = emptyList(),
)

/**
 * Native host WebSocket live danmaku client for Bilibili Live rooms.
 *
 * Architectural guarantees:
 * - Runs completely off QuickJS on OkHttp's WebSocket threads + a dedicated daemon scheduler;
 *   NEVER acquires `PluginRuntime.callMutex` and allocates 0 bytes on the QuickJS heap.
 * - Implements Bilibili Live 16-byte big-endian binary framing:
 *   `[0..3] packetLen`, `[4..5] headerLen=16`, `[6..7] protover (0/1=JSON/int32, 2=zlib, 3=brotli fallback)`,
 *   `[8..11] op (2=heartbeat 30s, 3=heartbeat_ack, 5=command, 7=auth, 8=auth_ack)`, `[12..15] seq=1`.
 * - Enforces the 8 MB decompression ceiling via [PluginCrypto.inflateZlib] and caps recursion depth
 *   and per-frame item count so bursty mega-streams cannot OOM the host.
 * - Exponential backoff reconnect (`1s -> 2s -> 4s -> 8s -> 16s -> 30s`) across `hostList`,
 *   cleanly stopped on [close].
 */
class BiliLiveDanmakuSource(
    private val config: LiveDanmakuConfig,
    private val onDanmaku: (List<DanmakuItem>) -> Unit,
    private val timestampProviderMs: () -> Long = { 0L },
    private val onPopularity: ((Int) -> Unit)? = null,
    private val webSocketConnector: HostWebSocketConnector = HostDanmakuTransport.defaultLiveWebSocketConnector,
    private val heartbeatIntervalMs: Long = HEARTBEAT_INTERVAL_MS,
    private val backoffScheduleMs: LongArray = DEFAULT_BACKOFF_MS,
    internal val endpointUrlOverrideForTesting: String? = null,
) : Closeable {

    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val reconnectAttempt = AtomicInteger(0)
    private val hostCursor = AtomicInteger(0)
    private val stateLock = Any()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "depth3d-bili-live-${config.roomId}").apply { isDaemon = true }
    }

    private var activeSocket: HostWebSocketConnection? = null
    private var heartbeatTask: ScheduledFuture<*>? = null
    private var reconnectTask: ScheduledFuture<*>? = null

    fun start() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        connectCurrentHost()
    }

    private fun resolveNextEndpointUrl(): String {
        endpointUrlOverrideForTesting?.let { return it }
        val hosts = config.hostList.ifEmpty {
            listOf(LiveDanmakuHost(DEFAULT_HOST, DEFAULT_WSS_PORT))
        }
        val idx = Math.floorMod(hostCursor.getAndIncrement(), hosts.size)
        val target = hosts[idx]
        val hostStr = target.host.trim()
        val bracketed = if (hostStr.contains(':') && !hostStr.startsWith("[")) "[$hostStr]" else hostStr
        val port = target.wssPort.coerceIn(1, 65535)
        return "wss://$bracketed:$port/sub"
    }

    private fun connectCurrentHost() {
        if (closed.get()) return
        val url = resolveNextEndpointUrl()
        val headers = mapOf(
            "User-Agent" to DEFAULT_USER_AGENT,
            "Origin" to "https://live.bilibili.com",
        )

        val listener = object : HostWebSocketListener {
            override fun onOpen(connection: HostWebSocketConnection) {
                if (closed.get()) {
                    connection.close(1000, "closed")
                    return
                }
                val authBytes = buildAuthPacket(
                    roomId = config.roomId,
                    uid = config.uid,
                    token = config.token,
                    buvid = config.buvid,
                )
                connection.sendBinary(authBytes)
            }

            override fun onMessage(connection: HostWebSocketConnection, bytes: ByteArray) {
                if (closed.get()) return
                val parsed = try {
                    parseFrame(bytes, timestampProviderMs())
                } catch (e: Exception) {
                    LimeLog.warning("depth3d: bili live frame parse error: ${e.javaClass.simpleName}")
                    return
                }
                if (parsed.authAcked) {
                    reconnectAttempt.set(0)
                    startHeartbeatLoop(connection)
                }
                parsed.popularity?.let { pop ->
                    runCatching { onPopularity?.invoke(pop) }
                }
                if (parsed.items.isNotEmpty()) {
                    runCatching { onDanmaku(parsed.items) }
                }
            }

            override fun onClosing(connection: HostWebSocketConnection, code: Int, reason: String) {
                connection.close(1000, null)
            }

            override fun onClosed(connection: HostWebSocketConnection, code: Int, reason: String) {
                handleDisconnect(connection)
            }

            override fun onFailure(connection: HostWebSocketConnection, error: Throwable) {
                LimeLog.info("depth3d: bili live ws disconnected (${error.javaClass.simpleName}); scheduling reconnect")
                handleDisconnect(connection)
            }
        }

        val ws = try {
            webSocketConnector.connect(url, headers, listener)
        } catch (e: Exception) {
            LimeLog.warning("depth3d: bili live ws connect rejected (${e.javaClass.simpleName})")
            scheduleReconnectLocked()
            return
        }
        synchronized(stateLock) {
            if (closed.get()) {
                ws.close(1000, "closed")
            } else {
                activeSocket?.cancel()
                activeSocket = ws
            }
        }
    }

    private fun startHeartbeatLoop(socket: HostWebSocketConnection) {
        synchronized(stateLock) {
            if (closed.get() || activeSocket !== socket) return
            heartbeatTask?.cancel(false)
            // Send first heartbeat immediately, then every heartbeatIntervalMs (30s)
            val interval = heartbeatIntervalMs.coerceAtLeast(1_000L)
            heartbeatTask = scheduler.scheduleAtFixedRate(
                {
                    if (closed.get()) return@scheduleAtFixedRate
                    val current = synchronized(stateLock) { activeSocket }
                    if (current === socket) {
                        current.sendBinary(buildHeartbeatPacket())
                    }
                },
                0L,
                interval,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun handleDisconnect(disconnected: HostWebSocketConnection) {
        synchronized(stateLock) {
            if (activeSocket === disconnected) {
                activeSocket = null
                heartbeatTask?.cancel(false)
                heartbeatTask = null
            }
            if (closed.get()) return
            scheduleReconnectAlreadySynchronized()
        }
    }

    private fun scheduleReconnectLocked() {
        synchronized(stateLock) {
            if (closed.get()) return
            scheduleReconnectAlreadySynchronized()
        }
    }

    private fun scheduleReconnectAlreadySynchronized() {
        if (reconnectTask != null && !reconnectTask!!.isDone) return
        val attempt = reconnectAttempt.getAndIncrement()
        val delayMs = backoffScheduleMs[attempt.coerceIn(0, backoffScheduleMs.lastIndex)]
        reconnectTask = scheduler.schedule(
            {
                if (!closed.get()) {
                    connectCurrentHost()
                }
            },
            delayMs,
            TimeUnit.MILLISECONDS,
        )
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val socketToClose: HostWebSocketConnection?
        synchronized(stateLock) {
            heartbeatTask?.cancel(true)
            heartbeatTask = null
            reconnectTask?.cancel(true)
            reconnectTask = null
            socketToClose = activeSocket
            activeSocket = null
        }
        runCatching { socketToClose?.close(1000, "closed") }
        runCatching { socketToClose?.cancel() }
        scheduler.shutdownNow()
    }

    companion object {
        const val HEADER_LEN = 16
        const val PROTO_JSON = 0
        const val PROTO_INT32_BE = 1
        const val PROTO_ZLIB = 2
        const val PROTO_BROTLI = 3

        const val OP_HEARTBEAT = 2
        const val OP_HEARTBEAT_REPLY = 3
        const val OP_COMMAND = 5
        const val OP_AUTH = 7
        const val OP_AUTH_REPLY = 8

        const val HEARTBEAT_INTERVAL_MS = 30_000L
        const val DEFAULT_HOST = "broadcastlv.chat.bilibili.com"
        const val DEFAULT_WSS_PORT = 443
        const val MAX_ITEMS_PER_FRAME = 200
        private const val MAX_DECOMPRESS_DEPTH = 4
        private const val DEFAULT_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

        val DEFAULT_BACKOFF_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L)

        private val json = Json { ignoreUnknownKeys = true }
        private val brotliWarned = AtomicBoolean(false)

        /** Encodes a Bilibili Live binary packet with 16-byte big-endian header. */
        @JvmStatic
        @JvmOverloads
        fun encodePacket(
            op: Int,
            body: ByteArray,
            protover: Int = PROTO_INT32_BE,
            seq: Int = 1,
        ): ByteArray {
            val packetLen = HEADER_LEN + body.size
            val out = ByteArray(packetLen)
            writeInt32Be(out, 0, packetLen)
            writeInt16Be(out, 4, HEADER_LEN)
            writeInt16Be(out, 6, protover)
            writeInt32Be(out, 8, op)
            writeInt32Be(out, 12, seq)
            System.arraycopy(body, 0, out, HEADER_LEN, body.size)
            return out
        }

        /** Builds an `op=7` authentication packet requesting `protover=2` (zlib) framing. */
        @JvmStatic
        @JvmOverloads
        fun buildAuthPacket(
            roomId: Long,
            uid: Long = 0L,
            token: String? = null,
            buvid: String? = null,
        ): ByteArray {
            val payload = buildJsonObject {
                put("uid", uid.coerceAtLeast(0L))
                put("roomid", roomId)
                put("protover", PROTO_ZLIB)
                put("platform", "web")
                put("type", 2)
                if (!token.isNullOrBlank()) put("key", token)
                if (!buvid.isNullOrBlank()) put("buvid", buvid)
            }.toString()
            return encodePacket(
                op = OP_AUTH,
                body = payload.toByteArray(Charsets.UTF_8),
                protover = PROTO_INT32_BE,
                seq = 1,
            )
        }

        /** Builds an `op=2` client heartbeat packet sent every 30 seconds. */
        @JvmStatic
        fun buildHeartbeatPacket(): ByteArray = encodePacket(
            op = OP_HEARTBEAT,
            body = "[object Object]".toByteArray(Charsets.UTF_8),
            protover = PROTO_INT32_BE,
            seq = 1,
        )

        /**
         * Decodes one WebSocket binary frame (including concatenated and zlib/brotli-compressed
         * inner packets) into structured auth/popularity signals and [DanmakuItem]s.
         */
        @JvmStatic
        @JvmOverloads
        fun parseFrame(bytes: ByteArray, timestampMs: Long = 0L): ParsedBiliLiveFrame {
            var authAcked = false
            var popularity: Int? = null
            val items = ArrayList<DanmakuItem>()

            fun parseBuffer(buf: ByteArray, depth: Int) {
                if (depth > MAX_DECOMPRESS_DEPTH) return
                var offset = 0
                while (offset + HEADER_LEN <= buf.size) {
                    val packetLen = readInt32Be(buf, offset)
                    val headerLen = readInt16Be(buf, offset + 4)
                    val protover = readInt16Be(buf, offset + 6)
                    val op = readInt32Be(buf, offset + 8)
                    if (packetLen < HEADER_LEN || headerLen < HEADER_LEN || headerLen > packetLen) {
                        break
                    }
                    if (offset + packetLen > buf.size) {
                        break
                    }
                    val bodyStart = offset + headerLen
                    val bodyLen = packetLen - headerLen
                    when (op) {
                        OP_AUTH_REPLY -> {
                            authAcked = true
                        }
                        OP_HEARTBEAT_REPLY -> {
                            if (bodyLen >= 4) {
                                popularity = readInt32Be(buf, bodyStart)
                            }
                        }
                        OP_COMMAND -> {
                            if (bodyLen > 0) {
                                when (protover) {
                                    PROTO_JSON, PROTO_INT32_BE -> {
                                        if (items.size < MAX_ITEMS_PER_FRAME) {
                                            val textJson = String(buf, bodyStart, bodyLen, Charsets.UTF_8)
                                            parseDanmuMsgJson(textJson, timestampMs)?.let(items::add)
                                        }
                                    }
                                    PROTO_ZLIB -> {
                                        val compressed = buf.copyOfRange(bodyStart, bodyStart + bodyLen)
                                        val inflated = PluginCrypto.inflateZlib(compressed)
                                        parseBuffer(inflated, depth + 1)
                                    }
                                    PROTO_BROTLI -> {
                                        val compressed = buf.copyOfRange(bodyStart, bodyStart + bodyLen)
                                        tryDecompressBrotli(compressed)?.let { inflated ->
                                            parseBuffer(inflated, depth + 1)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    offset += packetLen
                }
            }

            parseBuffer(bytes, depth = 0)
            return ParsedBiliLiveFrame(
                authAcked = authAcked,
                popularity = popularity,
                items = items,
            )
        }

        /**
         * Parses a single Bilibili Live JSON command where `cmd.startsWith("DANMU_MSG")`
         * (e.g. `DANMU_MSG` or `DANMU_MSG:4:0:2:2:2:0`):
         * `info[1]` = text, `info[0][1]` = mode, `info[0][2]` = fontSize, `info[0][3]` = RGB24 color.
         */
        internal fun parseDanmuMsgJson(rawJson: String, timestampMs: Long): DanmakuItem? {
            val obj = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return null
            val cmd = (obj["cmd"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (!cmd.startsWith("DANMU_MSG")) return null
            val info = obj["info"] as? JsonArray ?: return null
            val rawText = (info.getOrNull(1) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            val text = DanmakuDepthMath.sanitizeText(rawText)
            if (text.isEmpty()) return null

            val meta = info.getOrNull(0) as? JsonArray
            val modeCode = (meta?.getOrNull(1) as? JsonPrimitive)?.intOrNull ?: 1
            val mode = when (modeCode) {
                4 -> DanmakuMode.BOTTOM
                5 -> DanmakuMode.TOP
                else -> DanmakuMode.SCROLL
            }
            val colorInt = (meta?.getOrNull(3) as? JsonPrimitive)?.longOrNull
                ?.takeIf { it in 0L..0xFFFFFFL }
                ?.toInt()
                ?: 0xFFFFFF
            val hexColor = String.format(Locale.US, "#%06X", colorInt and 0xFFFFFF)

            return DanmakuItem(
                timeMs = timestampMs.coerceAtLeast(0L),
                text = text,
                color = hexColor,
                mode = mode,
            )
        }

        private fun tryDecompressBrotli(compressed: ByteArray): ByteArray? {
            return try {
                val cls = Class.forName("org.brotli.dec.BrotliInputStream")
                val ctor = cls.getConstructor(InputStream::class.java)
                val stream = ctor.newInstance(ByteArrayInputStream(compressed)) as InputStream
                stream.use { input ->
                    val out = ByteArrayOutputStream(minOf(compressed.size * 2, 65_536))
                    val buf = ByteArray(8_192)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > PluginCrypto.MAX_DECOMPRESSED_BYTES) {
                            throw IllegalArgumentException("Decompressed Brotli frame exceeds 8 MB limit")
                        }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            } catch (_: ClassNotFoundException) {
                if (brotliWarned.compareAndSet(false, true)) {
                    LimeLog.info("depth3d: received protover=3 (brotli) live frame without brotli decoder; skipping")
                }
                null
            } catch (e: Exception) {
                LimeLog.warning("depth3d: brotli frame decode failed: ${e.javaClass.simpleName}")
                null
            }
        }

        private fun writeInt32Be(out: ByteArray, offset: Int, v: Int) {
            out[offset] = ((v ushr 24) and 0xFF).toByte()
            out[offset + 1] = ((v ushr 16) and 0xFF).toByte()
            out[offset + 2] = ((v ushr 8) and 0xFF).toByte()
            out[offset + 3] = (v and 0xFF).toByte()
        }

        private fun writeInt16Be(out: ByteArray, offset: Int, v: Int) {
            out[offset] = ((v ushr 8) and 0xFF).toByte()
            out[offset + 1] = (v and 0xFF).toByte()
        }

        private fun readInt32Be(buf: ByteArray, offset: Int): Int =
            ((buf[offset].toInt() and 0xFF) shl 24) or
                ((buf[offset + 1].toInt() and 0xFF) shl 16) or
                ((buf[offset + 2].toInt() and 0xFF) shl 8) or
                (buf[offset + 3].toInt() and 0xFF)

        private fun readInt16Be(buf: ByteArray, offset: Int): Int =
            ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
    }
}
