package com.limelight.local.library

import com.limelight.BuildConfig
import com.limelight.local.plugin.PluginLogger
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Shared secret redaction helper for TMDB logging and diagnostic report export.
 *
 * Delegates directly to [PluginLogger.redact] so there is a single canonical redaction
 * implementation across plugins, TMDB requests, and exported bug reports (`09-infuse-home.md`).
 */
object TmdbLogSanitizer {

    private val registeredSecrets = CopyOnWriteArraySet<String>()

    init {
        registerSecret(BuildConfig.TMDB_API_KEY)
    }

    /**
     * Registers a secret value (built-in or user-supplied TMDB key/token) so every subsequent
     * TMDB log line and diagnostic export redacts both its raw and URL-encoded forms.
     */
    @JvmStatic
    fun registerSecret(secret: String?) {
        val trimmed = secret?.trim().orEmpty()
        if (trimmed.length >= 3) {
            registeredSecrets.add(trimmed)
        }
    }

    /** Clears extra test secrets while keeping the build-time key registered. */
    internal fun resetForTest() {
        registeredSecrets.clear()
        registerSecret(BuildConfig.TMDB_API_KEY)
    }

    @JvmStatic
    fun snapshotSecrets(extraSecrets: Collection<String> = emptyList()): List<String> {
        if (extraSecrets.isEmpty()) return registeredSecrets.toList()
        val combined = LinkedHashSet<String>(registeredSecrets.size + extraSecrets.size)
        combined.addAll(registeredSecrets)
        for (s in extraSecrets) {
            val t = s.trim()
            if (t.length >= 3) combined.add(t)
        }
        return combined.toList()
    }

    /** Redacts a single log message or exception/body snippet using [PluginLogger.redact]. */
    @JvmStatic
    @JvmOverloads
    fun redact(text: String, extraSecrets: Collection<String> = emptyList()): String {
        if (text.isEmpty()) return text
        return PluginLogger.redact(text, snapshotSecrets(extraSecrets))
    }

    /**
     * Redacts potentially multi-megabyte diagnostic log exports (e.g. `BugReport`) via
     * [PluginLogger.redact] with a fast-path check so clean multi-MB logs export in < 1 ms
     * without altering byte-exact ordinary lines.
     */
    @JvmStatic
    @JvmOverloads
    fun redactLogText(text: String, extraSecrets: Collection<String> = emptyList()): String {
        if (text.isEmpty()) return text
        val secrets = snapshotSecrets(extraSecrets)
        if (!mightContainSecret(text, secrets)) return text
        // Process line-by-line preserving exact line endings so multi-MB logs stay bounded in memory
        // and no secret is ever split across arbitrary byte chunks.
        val out = StringBuilder(text.length)
        var start = 0
        val n = text.length
        while (start < n) {
            val nl = text.indexOf('\n', start)
            val end = if (nl >= 0) nl + 1 else n
            val line = text.substring(start, end)
            if (mightContainSecret(line, secrets)) {
                out.append(PluginLogger.redact(line, secrets))
            } else {
                out.append(line)
            }
            start = end
        }
        return out.toString()
    }

    private fun mightContainSecret(text: String, secrets: List<String>): Boolean {
        for (s in secrets) {
            if (s.length >= 3 && text.contains(s)) return true
        }
        // Fast ASCII check for auth/query/cookie/json secret indicators handled by PluginLogger.redact
        if (text.contains("://") && text.contains('@')) return true
        return containsIgnoreCase(text, "api_key") ||
            containsIgnoreCase(text, "apikey") ||
            containsIgnoreCase(text, "authorization") ||
            containsIgnoreCase(text, "cookie") ||
            containsIgnoreCase(text, "token") ||
            containsIgnoreCase(text, "password") ||
            containsIgnoreCase(text, "passwd") ||
            containsIgnoreCase(text, "secret") ||
            containsIgnoreCase(text, "sessdata") ||
            containsIgnoreCase(text, "bili_jct")
    }

    private fun containsIgnoreCase(haystack: String, needle: String): Boolean {
        val limit = haystack.length - needle.length
        if (limit < 0) return false
        for (i in 0..limit) {
            if (haystack.regionMatches(i, needle, 0, needle.length, ignoreCase = true)) {
                return true
            }
        }
        return false
    }
}
