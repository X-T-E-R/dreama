package com.limelight.local.library

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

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

    fun containsCjk(text: String): Boolean {
        for (i in text.indices) {
            if (isCjkIdeograph(text[i])) return true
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

    fun preferredFileKey(sourceId: String, itemId: String): String =
        "${sourceId.lowercase(Locale.ROOT)}/$itemId"
}
