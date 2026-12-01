package com.limelight.local.strm

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Resolved playable stream target parsed from a `.strm`, `.strmlnk`, or `.m3u` payload. */
data class StrmTarget(
    val streamUri: String,
    val requestHeaders: Map<String, String> = emptyMap(),
    val title: String? = null,
    val mimeType: String? = null,
)

/**
 * Direct-stream `.strm` / `.strmlnk` / `.m3u` resolver for Local, USB OTG, SMB, WebDAV, and
 * `:9978` phone push workflows (the standard format used by Emby + 115 / CloudDrive2 / OpenList
 * media libraries).
 *
 * Supported formats:
 * - Plain URL line (`https://...`, `http://...`, `smb://...`, `file://...`)
 * - VLC/Kodi options: `#EXTVLCOPT:http-user-agent=...`, `#EXTVLCOPT:http-referrer=...`,
 *   `#EXTVLCOPT:http-header=Name: Value`
 * - Optional `#EXTINF:-1,Title` title metadata
 * - Kodi pipe suffix: `https://host/file.mkv|User-Agent=Foo&Referer=https://bar`
 */
object StrmResolver {
    const val MAX_STRM_BYTES = 64 * 1024

    private val STRM_EXTS = setOf("strm", "strmlnk")
    private val ALLOWED_SCHEMES = setOf("http", "https", "smb", "file", "rtsp", "rtsps", "rtmp", "rtmps")

    @JvmStatic
    fun isStrmFile(nameOrUrl: String?): Boolean {
        if (nameOrUrl.isNullOrBlank()) return false
        val stripped = nameOrUrl.substringBefore('?').substringBefore('#')
        val ext = stripped.substringAfterLast('/', stripped)
            .substringAfterLast('.', "")
            .lowercase(Locale.ROOT)
        return ext in STRM_EXTS
    }

    /**
     * Parses a `.strm` / `.strmlnk` file's UTF-8 text into a [StrmTarget], or returns `null` when
     * no valid target URL exists or the URL scheme is disallowed.
     */
    @JvmStatic
    @JvmOverloads
    fun parse(rawContent: String, baseUri: String? = null): StrmTarget? {
        val cleaned = rawContent.removePrefix("\uFEFF")
        val headers = LinkedHashMap<String, String>()
        var title: String? = null
        var rawUrlLine: String? = null

        for (rawLine in cleaned.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                parseDirective(line, headers)?.let { parsedTitle ->
                    if (title == null) title = parsedTitle
                }
                continue
            }
            rawUrlLine = line
            break
        }

        val line = rawUrlLine ?: return null
        return buildTarget(line, headers, title, baseUri)
    }

    /**
     * Parses one or more entries from an `.m3u` / `.m3u8` playlist or multi-line push payload.
     * Useful when pushing a playlist or `.strm` body from the `:9978` phone remote console.
     */
    @JvmStatic
    @JvmOverloads
    fun parsePlaylist(rawContent: String, baseUri: String? = null): List<StrmTarget> {
        val cleaned = rawContent.removePrefix("\uFEFF")
        val results = ArrayList<StrmTarget>()
        var pendingHeaders = LinkedHashMap<String, String>()
        var pendingTitle: String? = null

        for (rawLine in cleaned.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                parseDirective(line, pendingHeaders)?.let { pendingTitle = it }
                continue
            }
            buildTarget(line, pendingHeaders, pendingTitle, baseUri)?.let { results.add(it) }
            pendingHeaders = LinkedHashMap()
            pendingTitle = null
        }
        return results
    }

    private fun parseDirective(line: String, headers: MutableMap<String, String>): String? {
        if (line.startsWith("#EXTINF:", ignoreCase = true)) {
            val comma = line.indexOf(',')
            if (comma >= 0 && comma + 1 < line.length) {
                return line.substring(comma + 1).trim().takeIf { it.isNotEmpty() }
            }
            return null
        }
        if (line.startsWith("#EXTVLCOPT:", ignoreCase = true)) {
            val opt = line.substring("#EXTVLCOPT:".length).trim()
            val eq = opt.indexOf('=')
            if (eq <= 0) return null
            val key = opt.substring(0, eq).trim().lowercase(Locale.ROOT)
            val value = opt.substring(eq + 1).trim()
            if (value.isEmpty()) return null
            when (key) {
                "http-user-agent" -> headers["User-Agent"] = value
                "http-referrer", "http-referer" -> headers["Referer"] = value
                "http-cookie" -> headers["Cookie"] = value
                "http-header" -> {
                    val colon = value.indexOf(':')
                    if (colon > 0) {
                        val hName = value.substring(0, colon).trim()
                        val hVal = value.substring(colon + 1).trim()
                        if (hName.isNotEmpty() && isSafeHeaderName(hName)) {
                            headers[hName] = hVal
                        }
                    }
                }
            }
        }
        return null
    }

    private fun buildTarget(
        rawUrlLine: String,
        inheritedHeaders: Map<String, String>,
        title: String?,
        baseUri: String?,
    ): StrmTarget? {
        val headers = LinkedHashMap<String, String>(inheritedHeaders)
        val pipe = rawUrlLine.indexOf('|')
        val urlPart = (if (pipe >= 0) rawUrlLine.substring(0, pipe) else rawUrlLine).trim()
        if (urlPart.isEmpty()) return null

        if (pipe >= 0 && pipe + 1 < rawUrlLine.length) {
            parseKodiPipeHeaders(rawUrlLine.substring(pipe + 1), headers)
        }

        val resolvedUrl = resolveAgainstBase(urlPart, baseUri) ?: return null
        val scheme = extractScheme(resolvedUrl) ?: return null
        if (scheme !in ALLOWED_SCHEMES) return null

        val mime = inferMimeType(resolvedUrl)
        return StrmTarget(
            streamUri = resolvedUrl,
            requestHeaders = headers,
            title = title,
            mimeType = mime,
        )
    }

    private fun parseKodiPipeHeaders(pipeQuery: String, out: MutableMap<String, String>) {
        for (pair in pipeQuery.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val rawK = pair.substring(0, eq).trim()
            val rawV = pair.substring(eq + 1).trim()
            val k = decodeComponent(rawK)
            val v = decodeComponent(rawV)
            if (k.isNotEmpty() && isSafeHeaderName(k)) {
                out[canonicalHeaderName(k)] = v
            }
        }
    }

    private fun resolveAgainstBase(urlPart: String, baseUri: String?): String? {
        if (extractScheme(urlPart) != null) {
            return urlPart
        }
        if (baseUri.isNullOrBlank()) return null
        return runCatching {
            URI(baseUri).resolve(urlPart).toString()
        }.getOrNull()
    }

    private fun extractScheme(url: String): String? {
        val idx = url.indexOf("://")
        if (idx <= 0) {
            val colon = url.indexOf(':')
            if (colon > 0) return url.substring(0, colon).lowercase(Locale.ROOT)
            return null
        }
        return url.substring(0, idx).lowercase(Locale.ROOT)
    }

    private fun inferMimeType(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return when {
            path.endsWith(".m3u8") -> "application/x-mpegURL"
            path.endsWith(".mpd") -> "application/dash+xml"
            else -> null
        }
    }

    private fun canonicalHeaderName(name: String): String = when (name.lowercase(Locale.ROOT)) {
        "user-agent" -> "User-Agent"
        "referer", "referrer" -> "Referer"
        "authorization" -> "Authorization"
        "cookie" -> "Cookie"
        "origin" -> "Origin"
        else -> name
    }

    private fun isSafeHeaderName(name: String): Boolean =
        name.all { c -> c in '!'..'~' && c != ':' && c != '\r' && c != '\n' }

    private fun decodeComponent(s: String): String = try {
        URLDecoder.decode(s, StandardCharsets.UTF_8.name())
    } catch (_: Exception) {
        s
    }
}
