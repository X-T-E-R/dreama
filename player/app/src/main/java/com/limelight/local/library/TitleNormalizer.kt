package com.limelight.local.library

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Shared text normalization and canonical `titleKey` helpers used across
 * [FileNameParser], [MatchScorer], and the local library database.
 *
 * Pure Kotlin / JVM — zero Android dependencies.
 */
object TitleNormalizer {

    /**
     * Converts fullwidth ASCII digits, letters, brackets, punctuation, and
     * ideographic spaces to their halfwidth ASCII equivalents.
     */
    fun toHalfWidth(input: String): String {
        if (input.isEmpty()) return input
        var changed = false
        for (i in input.indices) {
            val c = input[i]
            if (c == '\u3000' || c in '\uFF01'..'\uFF5E') {
                changed = true
                break
            }
        }
        if (!changed) return input
        val sb = StringBuilder(input.length)
        for (i in input.indices) {
            val c = input[i]
            when {
                c == '\u3000' -> sb.append(' ')
                c in '\uFF01'..'\uFF5E' -> sb.append((c.code - 0xFEE0).toChar())
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    /**
     * Normalizes a title for equality / similarity comparison and hashing:
     * fullwidth -> halfwidth, lowercase, stripping all whitespace and punctuation
     * (retaining only Unicode letters and digits).
     */
    fun normalizeForMatch(input: String): String {
        if (input.isEmpty()) return ""
        val half = toHalfWidth(input)
        val sb = StringBuilder(half.length)
        for (i in half.indices) {
            val c = half[i]
            if (Character.isLetterOrDigit(c)) {
                sb.append(c.lowercaseChar())
            }
        }
        return sb.toString()
    }

    fun isCjkIdeograph(c: Char): Boolean {
        val code = c.code
        return (code in 0x4E00..0x9FFF) ||
            (code in 0x3400..0x4DBF) ||
            (code in 0xF900..0xFAFF)
    }

    /** True for Japanese Hiragana / Katakana or Korean Hangul characters. */
    fun isKanaOrHangul(c: Char): Boolean {
        val code = c.code
        return (code in 0x3040..0x309F) || // Hiragana
            (code in 0x30A0..0x30FF) || // Katakana
            (code in 0x31F0..0x31FF) || // Katakana Phonetic Extensions
            (code in 0xAC00..0xD7AF) || // Hangul Syllables
            (code in 0x1100..0x11FF) || // Hangul Jamo
            (code in 0x3130..0x318F)    // Hangul Compatibility Jamo
    }

    fun containsCjk(text: String): Boolean {
        for (i in text.indices) {
            if (isCjkIdeograph(text[i])) return true
        }
        return false
    }

    fun containsCjkKanaOrHangul(text: String): Boolean {
        for (i in text.indices) {
            val c = text[i]
            if (isCjkIdeograph(c) || isKanaOrHangul(c)) return true
        }
        return false
    }

    fun sha1Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest(input.toByteArray(StandardCharsets.UTF_8))
        val hex = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val b = digest[i].toInt() and 0xFF
            hex[i * 2] = digits[b ushr 4]
            hex[i * 2 + 1] = digits[b and 0x0F]
        }
        return String(hex)
    }
}

/**
 * Canonical `titleKey` builders matching docs/specs/09-infuse-home.md:
 * - TMDB movie / series: `tmdb:movie:<id>` / `tmdb:tv:<id>`
 * - Metadata plugin without TMDB id: `meta:<pluginId>:<movie|tv>:<id>`
 * - Unmatched movie-like file: `file:<sourceId>:<itemId>`
 * - Unmatched series-like files: `local:tv:<sourceId>:<sha1(showFolderPath + "\n" + normalizedTitle)[0..15]>`
 * - Other videos: `null` (no work row)
 */
object TitleKeys {
    private const val PREFERRED_FILE_SEP = '\n'

    fun tmdbMovie(tmdbId: String): String = "tmdb:movie:${tmdbId.trim()}"

    fun tmdbTv(tmdbId: String): String = "tmdb:tv:${tmdbId.trim()}"

    fun pluginMovie(pluginId: String, id: String): String = "meta:${pluginId.trim()}:movie:${id.trim()}"

    fun pluginTv(pluginId: String, id: String): String = "meta:${pluginId.trim()}:tv:${id.trim()}"

    fun unmatchedMovie(sourceId: String, itemId: String): String = "file:$sourceId:$itemId"

    fun unmatchedSeries(sourceId: String, showFolderPath: String, showTitle: String): String {
        val cleanFolder = showFolderPath.replace('\\', '/').trimEnd('/')
        val normalizedTitle = TitleNormalizer.normalizeForMatch(showTitle)
        val hash16 = TitleNormalizer.sha1Hex("$cleanFolder\n$normalizedTitle").substring(0, 16)
        return "local:tv:$sourceId:$hash16"
    }

    fun isTmdbKey(titleKey: String): Boolean = titleKey.startsWith("tmdb:")

    fun isUnmatchedKey(titleKey: String): Boolean =
        titleKey.startsWith("file:") || titleKey.startsWith("local:tv:")

    fun tmdbKindFromKey(titleKey: String): String? = when {
        titleKey.startsWith("tmdb:movie:") -> "MOVIE"
        titleKey.startsWith("tmdb:tv:") -> "SERIES"
        else -> null
    }

    /**
     * Losslessly encodes `(sourceId, itemId)` for `title_prefs.preferredFile` without
     * altering case and without colliding with `/` or `:` inside IDs.
     */
    fun preferredFileKey(sourceId: String, itemId: String): String =
        "${escapeSep(sourceId)}$PREFERRED_FILE_SEP${escapeSep(itemId)}"

    /**
     * Decodes a string produced by [preferredFileKey] back into `(sourceId, itemId)`,
     * or returns `null` if malformed.
     */
    fun parsePreferredFileKey(encoded: String?): Pair<String, String>? {
        if (encoded.isNullOrEmpty()) return null
        val sepIdx = encoded.indexOf(PREFERRED_FILE_SEP)
        if (sepIdx <= 0 || sepIdx >= encoded.length - 1) return null
        if (encoded.indexOf(PREFERRED_FILE_SEP, sepIdx + 1) >= 0) return null
        val sourceId = unescapeSep(encoded.substring(0, sepIdx)) ?: return null
        val itemId = unescapeSep(encoded.substring(sepIdx + 1)) ?: return null
        return sourceId to itemId
    }

    private fun escapeSep(raw: String): String {
        if (raw.indexOf('%') < 0 && raw.indexOf('\n') < 0 && raw.indexOf('\r') < 0) return raw
        val sb = StringBuilder(raw.length + 4)
        for (c in raw) {
            when (c) {
                '%' -> sb.append("%25")
                '\n' -> sb.append("%0A")
                '\r' -> sb.append("%0D")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun unescapeSep(escaped: String): String? {
        if (escaped.indexOf('%') < 0) return escaped
        val sb = StringBuilder(escaped.length)
        var i = 0
        while (i < escaped.length) {
            val c = escaped[i]
            if (c == '%') {
                if (i + 2 >= escaped.length) return null
                val hi = Character.digit(escaped[i + 1], 16)
                val lo = Character.digit(escaped[i + 2], 16)
                if (hi < 0 || lo < 0) return null
                sb.append(((hi shl 4) or lo).toChar())
                i += 3
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }
}
