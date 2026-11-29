package com.limelight.local.smb

import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Paths and URLs for SMB sources. Pure Kotlin so the JVM tests can pin the edge cases
 * (spaces, unicode, Chinese names, `%` and `#` in names, deep trees).
 *
 * Two forms are used:
 *  - a **share path**: decoded, forward slashes, always starting with `/`, relative to the
 *    share root, e.g. `/电影/Blade Runner (1982)/Blade Runner.mkv`. Folders end with `/` when
 *    used as item ids. This is what item ids, library rows and sidecar paths hold.
 *  - a **URL** handed to the player: `smb://<sourceId>@host[:port]/<share>/<path>` with every
 *    segment percent-encoded as UTF-8. The user-info part carries the source id (never a user
 *    name or password) so the data source can find the stored credentials without the Intent
 *    ever carrying a secret.
 *
 * smbj wants backslash-separated paths relative to the share, without a leading separator;
 * [toSmbjPath] does that conversion.
 */
object SmbPaths {

    const val SCHEME = "smb"
    const val DEFAULT_PORT = 445

    /** Parsed form of an `smb://` URL. [path] is a decoded share path starting with `/`. */
    data class Parsed(
        val sourceId: String?,
        val host: String,
        val port: Int,
        val share: String,
        val path: String,
    )

    /** Joins and normalizes into a share path: forward slashes, one leading `/`, no `.`/`..`, no doubled separators. */
    fun normalize(raw: String?): String {
        if (raw.isNullOrEmpty()) return "/"
        val out = ArrayList<String>()
        for (seg in raw.replace('\\', '/').split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1)
                else -> out += seg
            }
        }
        return "/" + out.joinToString("/")
    }

    /** As [normalize] but keeps a trailing `/` so the result can be used as a folder item id. */
    fun folderId(raw: String?): String {
        val n = normalize(raw)
        return if (n == "/") "/" else "$n/"
    }

    fun join(parent: String, child: String): String = normalize(normalize(parent) + "/" + child)

    /** Last segment of a share path, `""` for the root. */
    fun name(path: String): String = normalize(path).substringAfterLast('/')

    /** Parent folder of a share path (no trailing slash; `/` for top-level entries). */
    fun parent(path: String): String {
        val n = normalize(path)
        if (n == "/") return "/"
        val p = n.substringBeforeLast('/')
        return if (p.isEmpty()) "/" else p
    }

    fun isUnder(path: String, root: String): Boolean {
        val n = normalize(path)
        val r = normalize(root)
        return r == "/" || n == r || n.startsWith("$r/")
    }

    /** smbj form: backslashes, no leading separator; `""` is the share root. */
    fun toSmbjPath(path: String): String = normalize(path).removePrefix("/").replace('/', '\\')

    /** Builds a player URL for [path] on the given server and share. */
    fun toUrl(sourceId: String?, host: String, port: Int, share: String, path: String): String {
        val sb = StringBuilder("smb://")
        if (!sourceId.isNullOrEmpty()) sb.append(encodeSegment(sourceId)).append('@')
        sb.append(formatHost(host))
        if (port != DEFAULT_PORT && port > 0) sb.append(':').append(port)
        sb.append('/').append(encodeSegment(share.trim('/', '\\')))
        val n = normalize(path)
        if (n != "/") {
            for (seg in n.removePrefix("/").split('/')) sb.append('/').append(encodeSegment(seg))
        }
        return sb.toString()
    }

    /** Parses an `smb://` URL built by [toUrl] (or typed by hand). Returns null when it is not one. */
    fun parse(url: String?): Parsed? {
        if (url == null) return null
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0 || !url.substring(0, schemeEnd).equals(SCHEME, ignoreCase = true)) return null
        var rest = url.substring(schemeEnd + 3)
        // Fragment and query never belong to an SMB path; a literal # or ? in a name is encoded
        rest = rest.substringBefore('#').substringBefore('?')
        val slash = rest.indexOf('/')
        val authority = if (slash < 0) rest else rest.substring(0, slash)
        val pathPart = if (slash < 0) "" else rest.substring(slash + 1)
        val at = authority.lastIndexOf('@')
        val sourceId = if (at >= 0) decode(authority.substring(0, at)).takeIf { it.isNotEmpty() } else null
        val hostPort = if (at >= 0) authority.substring(at + 1) else authority
        val host: String
        var port = DEFAULT_PORT
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close < 0) return null
            host = hostPort.substring(1, close)
            val after = hostPort.substring(close + 1)
            if (after.startsWith(":")) port = after.substring(1).toIntOrNull() ?: return null
        } else {
            val colon = hostPort.lastIndexOf(':')
            if (colon >= 0) {
                host = hostPort.substring(0, colon)
                port = hostPort.substring(colon + 1).toIntOrNull() ?: return null
            } else {
                host = hostPort
            }
        }
        if (host.isEmpty()) return null
        val segs = pathPart.split('/').filter { it.isNotEmpty() }.map(::decode)
        if (segs.isEmpty()) return null
        val share = segs.first()
        val path = normalize(segs.drop(1).joinToString("/"))
        return Parsed(sourceId, host, port, share, path)
    }

    /** RFC 3986 unreserved characters stay; everything else is UTF-8 percent-encoded. */
    fun encodeSegment(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            if ((c in 'a'.code..'z'.code) || (c in 'A'.code..'Z'.code) || (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code
            ) {
                sb.append(c.toChar())
            } else {
                sb.append('%').append(HEX[c shr 4]).append(HEX[c and 0xF])
            }
        }
        return sb.toString()
    }

    /** Strict percent-decoding (UTF-8); a stray `%` that is not followed by two hex digits is kept literally. */
    fun decode(s: String): String {
        if (s.indexOf('%') < 0) return s
        val out = ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length && hex(s[i + 1]) >= 0 && hex(s[i + 2]) >= 0) {
                out.write((hex(s[i + 1]) shl 4) or hex(s[i + 2]))
                i += 3
            } else {
                val end = if (Character.isHighSurrogate(c) && i + 1 < s.length) i + 2 else i + 1
                out.write(s.substring(i, end).toByteArray(Charsets.UTF_8))
                i = end
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /** Host part for display and URLs; IPv6 literals get brackets. */
    fun formatHost(host: String): String =
        if (host.contains(':') && !host.startsWith("[")) "[$host]" else host

    /**
     * Accepts what people type into the host field: `nas`, `192.168.1.5`, `nas.local:4455`,
     * `\\nas\share\sub`, `smb://nas/share/sub`. Returns host, port and any share/subfolder the
     * text carried, or null when no host can be read out of it.
     */
    fun parseHostInput(raw: String?): Parsed? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty()) return null
        val body = when {
            t.startsWith("smb://", ignoreCase = true) -> t.substring(6)
            t.startsWith("\\\\") || t.startsWith("//") -> t.substring(2)
            else -> t
        }.replace('\\', '/')
        val authority = body.substringBefore('/').substringAfterLast('@')
        if (authority.isEmpty() || authority.any { it.isWhitespace() }) return null
        val hostPort = parse("smb://$authority/_") ?: return null
        val segs = body.substringAfter('/', "").split('/').filter { it.isNotEmpty() }
        return Parsed(
            sourceId = null,
            host = hostPort.host,
            port = hostPort.port,
            share = segs.firstOrNull().orEmpty(),
            path = normalize(segs.drop(1).joinToString("/")),
        )
    }

    fun extension(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot < 0 || dot == name.length - 1) "" else name.substring(dot + 1).lowercase(Locale.ROOT)
    }

    private fun hex(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private val HEX = "0123456789ABCDEF".toCharArray()
}
