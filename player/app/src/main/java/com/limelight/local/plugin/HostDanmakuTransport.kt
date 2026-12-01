package com.limelight.local.plugin

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Narrow host-owned WebSocket connection handle used by `local/danmaku/` so
 * danmaku transports never construct raw `OkHttpClient` instances directly and
 * always inherit `NetworkPolicy` SSRF / DNS-rebinding guards.
 */
interface HostWebSocketConnection {
    fun sendBinary(bytes: ByteArray): Boolean
    fun close(code: Int, reason: String?)
    fun cancel()
}

interface HostWebSocketListener {
    fun onOpen(connection: HostWebSocketConnection) {}
    fun onMessage(connection: HostWebSocketConnection, bytes: ByteArray) {}
    fun onClosing(connection: HostWebSocketConnection, code: Int, reason: String) {}
    fun onClosed(connection: HostWebSocketConnection, code: Int, reason: String) {}
    fun onFailure(connection: HostWebSocketConnection, error: Throwable) {}
}

fun interface HostWebSocketConnector {
    fun connect(
        url: String,
        headers: Map<String, String>,
        listener: HostWebSocketListener,
    ): HostWebSocketConnection
}

data class HostHttpResponse(
    val code: Int,
    val body: String,
) {
    val isSuccessful: Boolean
        get() = code in 200..299
}

fun interface HostHttpRequester {
    @Throws(IOException::class)
    fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        jsonBody: String?,
    ): HostHttpResponse
}

/**
 * NetworkPolicy-hardened host transport factory for native danmaku consumers
 * (`BiliLiveDanmakuSource`, `DanDanPlayMatcher`).
 *
 * Security invariants:
 * - Enforces `Proxy.NO_PROXY`, `followRedirects(false)`, `followSslRedirects(false)`.
 * - Enforces public-only DNS resolution via [NetworkPolicy.isAlwaysBlockedAddress] and
 *   [NetworkPolicy.isPrivateAddress] to prevent DNS rebinding / SSRF to loopback,
 *   RFC1918, CGNAT, or cloud metadata endpoints when dialing plugin-supplied live
 *   danmaku `hostList` entries or public danmaku APIs.
 * - Bounds HTTP response body reads to [DEFAULT_MAX_HTTP_RESPONSE_BYTES] (16 MiB).
 */
object HostDanmakuTransport {
    const val DEFAULT_MAX_HTTP_RESPONSE_BYTES = 16 * 1024 * 1024
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    internal val PUBLIC_ONLY_DNS: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val canonical = NetworkPolicy.canonicalizeHost(hostname)
            if (canonical.isEmpty() || NetworkPolicy.isForbiddenHostName(canonical)) {
                throw UnknownHostException("Blocked forbidden host: $hostname")
            }
            val resolved = Dns.SYSTEM.lookup(hostname)
            if (resolved.isEmpty()) {
                throw UnknownHostException("Empty DNS result for $hostname")
            }
            val isFakeIpProxy = NetworkPolicy.isTransparentProxyFakeIpHostResolution(canonical, resolved)
            for (addr in resolved) {
                if (NetworkPolicy.isAlwaysBlockedAddress(addr) ||
                    (!isFakeIpProxy && NetworkPolicy.isPrivateAddress(addr))
                ) {
                    throw UnknownHostException("Blocked non-public IP address for host: $hostname")
                }
            }
            return resolved
        }
    }

    private val SAFE_WS_CLIENT: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .dns(PUBLIC_ONLY_DNS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val SAFE_HTTP_CLIENT: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .dns(PUBLIC_ONLY_DNS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    val defaultLiveWebSocketConnector: HostWebSocketConnector =
        webSocketConnectorFromClient(SAFE_WS_CLIENT, requireWss = true)

    val defaultPublicHttpRequester: HostHttpRequester =
        httpRequesterFromClient(SAFE_HTTP_CLIENT, requireHttps = true)

    /**
     * Wraps a caller-supplied [OkHttpClient] (e.g. for `MockWebServer` unit tests).
     * Production callers should use [defaultLiveWebSocketConnector].
     */
    fun webSocketConnectorFromClient(
        client: OkHttpClient,
        requireWss: Boolean = false,
    ): HostWebSocketConnector = HostWebSocketConnector { url, headers, listener ->
        validateWebSocketUrl(url, requireWss)
        val reqBuilder = Request.Builder().url(url)
        for ((k, v) in headers) {
            reqBuilder.header(k, v)
        }
        val handleRef = java.util.concurrent.atomic.AtomicReference<OkHttpWebSocketHandle?>()
        fun resolveHandle(webSocket: WebSocket): HostWebSocketConnection {
            handleRef.get()?.let { return it }
            val created = OkHttpWebSocketHandle(webSocket)
            return if (handleRef.compareAndSet(null, created)) created else handleRef.get()!!
        }
        val okListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                listener.onOpen(resolveHandle(webSocket))
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                listener.onMessage(resolveHandle(webSocket), bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                listener.onClosing(resolveHandle(webSocket), code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                listener.onClosed(resolveHandle(webSocket), code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                listener.onFailure(resolveHandle(webSocket), t)
            }
        }
        val ws = client.newWebSocket(reqBuilder.build(), okListener)
        resolveHandle(ws)
    }

    /**
     * Wraps a caller-supplied [OkHttpClient] (e.g. for `MockWebServer` unit tests).
     * Production callers should use [defaultPublicHttpRequester].
     */
    fun httpRequesterFromClient(
        client: OkHttpClient,
        requireHttps: Boolean = false,
        maxResponseBytes: Int = DEFAULT_MAX_HTTP_RESPONSE_BYTES,
    ): HostHttpRequester = HostHttpRequester { method, url, headers, jsonBody ->
        val parsed = url.toHttpUrlOrNull()
            ?: throw IOException("Invalid HTTP URL: $url")
        if (requireHttps && !parsed.scheme.equals("https", ignoreCase = true)) {
            throw SecurityException("Public danmaku HTTP requests require https:// scheme")
        }
        val reqBuilder = Request.Builder().url(parsed)
        for ((k, v) in headers) {
            reqBuilder.header(k, v)
        }
        when (method.uppercase(Locale.US)) {
            "GET" -> reqBuilder.get()
            "POST" -> reqBuilder.post((jsonBody ?: "").toRequestBody(JSON_MEDIA_TYPE))
            else -> throw IllegalArgumentException("Unsupported HTTP method: $method")
        }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            val bodyStr = readBoundedUtf8Body(resp, maxResponseBytes)
            HostHttpResponse(code = resp.code, body = bodyStr)
        }
    }

    private fun validateWebSocketUrl(url: String, requireWss: Boolean) {
        val lower = url.trim().lowercase(Locale.US)
        val normalizedHttp = when {
            lower.startsWith("wss://") -> "https://" + url.trim().substring(6)
            !requireWss && lower.startsWith("ws://") -> "http://" + url.trim().substring(5)
            lower.startsWith("https://") -> url.trim()
            !requireWss && lower.startsWith("http://") -> url.trim()
            else -> throw SecurityException("WebSocket URL requires wss:// scheme")
        }
        val parsed = normalizedHttp.toHttpUrlOrNull()
            ?: throw SecurityException("Malformed WebSocket URL")
        if (requireWss) {
            val canonical = NetworkPolicy.canonicalizeHost(parsed.host)
            if (canonical.isEmpty() || NetworkPolicy.isForbiddenHostName(canonical)) {
                throw SecurityException("Blocked forbidden WebSocket host: ${parsed.host}")
            }
            val literalIp = NetworkPolicy.parseAnyIpLiteral(canonical)
            if (literalIp != null &&
                (NetworkPolicy.isAlwaysBlockedAddress(literalIp) || NetworkPolicy.isPrivateAddress(literalIp))
            ) {
                throw SecurityException("Blocked non-public WebSocket IP literal: ${parsed.host}")
            }
        }
    }

    private fun readBoundedUtf8Body(resp: Response, maxBytes: Int): String {
        val body = resp.body
        val input = body.byteStream()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8_192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw IOException("HTTP response exceeds max size ($maxBytes bytes)")
            }
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private class OkHttpWebSocketHandle(
        private val ws: WebSocket,
    ) : HostWebSocketConnection {
        override fun sendBinary(bytes: ByteArray): Boolean = ws.send(bytes.toByteString())
        override fun close(code: Int, reason: String?) {
            ws.close(code, reason)
        }
        override fun cancel() {
            ws.cancel()
        }
    }
}
