package com.limelight.local.library

import android.content.SharedPreferences
import com.limelight.BuildConfig
import com.limelight.local.plugin.SecretBox
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class TmdbLanguage(val code: String) {
    ZH_CN("zh-CN"),
    EN_US("en-US"),
    ;

    companion object {
        fun fromCodeOrNull(code: String?): TmdbLanguage? = when (code?.trim()?.lowercase(Locale.ROOT)) {
            "zh-cn", "zh", "zh-hans" -> ZH_CN
            "en-us", "en" -> EN_US
            else -> null
        }

        fun defaultForLocale(locale: Locale = Locale.getDefault()): TmdbLanguage =
            if (locale.language.equals("zh", ignoreCase = true)) ZH_CN else EN_US
    }
}

/**
 * Observable connectivity / credential state of TMDB (`docs/specs/09-infuse-home.md`).
 * Read by Settings › 资料来源 / TMDB subpage and Library "资料拿不到" banner.
 */
sealed interface TmdbStatus {
    /** Not yet probed since app launch (no cached 24h probe yet, and no TMDB request needed yet). */
    data object Idle : TmdbStatus

    /** Reachable via [baseUrl] (e.g. `https://api.tmdb.org`). */
    data class Ok(val baseUrl: String) : TmdbStatus

    /** Neither built-in `BuildConfig.TMDB_API_KEY` nor a user key is configured; offline mode. */
    data object KeyMissing : TmdbStatus

    /** Server returned HTTP 401 Unauthorized for the active API key/token. */
    data class KeyRejected(val usingUserKey: Boolean) : TmdbStatus

    /** All candidate API bases failed; waiting until [nextRetryAtMs] per backoff schedule. */
    data class Unreachable(
        val nextRetryAtMs: Long,
        val triedBases: List<String>,
    ) : TmdbStatus
}

/**
 * Validates user-supplied TMDB API and image proxy/mirror base URLs (`09-infuse-home.md`):
 * - Always allows `https://` with a non-empty host.
 * - Allows `http://` ONLY for private LAN targets (`10/8`, `172.16/12`, `192.168/16`, `.local`).
 * - Rejects embedded credentials (`user:pass@`), query strings, fragments, and non-HTTP schemes.
 */
object TmdbUrlValidator {

    sealed interface ValidationResult {
        data class Valid(val normalizedBaseUrl: String) : ValidationResult
        data class Invalid(val reason: Reason) : ValidationResult
    }

    enum class Reason {
        SYNTAX,
        SCHEME_HTTPS_REQUIRED,
        USERINFO_FORBIDDEN,
        QUERY_OR_FRAGMENT_FORBIDDEN,
    }

    fun validateCustomBaseUrl(
        raw: String,
        allowLoopbackForTest: Boolean = false,
    ): ValidationResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isISOControl() || it.isWhitespace() }) {
            return ValidationResult.Invalid(Reason.SYNTAX)
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: return ValidationResult.Invalid(Reason.SYNTAX)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
            ?: return ValidationResult.Invalid(Reason.SYNTAX)
        if (scheme != "https" && scheme != "http") {
            return ValidationResult.Invalid(Reason.SCHEME_HTTPS_REQUIRED)
        }
        if (!uri.rawUserInfo.isNullOrEmpty()) {
            return ValidationResult.Invalid(Reason.USERINFO_FORBIDDEN)
        }
        if (!uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()) {
            return ValidationResult.Invalid(Reason.QUERY_OR_FRAGMENT_FORBIDDEN)
        }
        val host = uri.host?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }
            ?: return ValidationResult.Invalid(Reason.SYNTAX)
        if (uri.port != -1 && uri.port !in 1..65535) {
            return ValidationResult.Invalid(Reason.SYNTAX)
        }
        if (scheme == "http" && !isAllowedHttpLanHost(host, allowLoopbackForTest)) {
            return ValidationResult.Invalid(Reason.SCHEME_HTTPS_REQUIRED)
        }
        val rawPath = uri.rawPath.orEmpty().trimEnd('/')
        val portPart = if (uri.port != -1) ":${uri.port}" else ""
        val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val normalized = "$scheme://$hostPart$portPart$rawPath"
        return ValidationResult.Valid(normalized)
    }

    fun displayHost(baseUrl: String): String {
        val uri = runCatching { URI(baseUrl) }.getOrNull() ?: return baseUrl
        val host = uri.host ?: return baseUrl
        val path = uri.rawPath.orEmpty().trimEnd('/')
        val portPart = if (uri.port != -1) ":${uri.port}" else ""
        return "$host$portPart$path"
    }

    internal fun isAllowedHttpLanHost(host: String, allowLoopbackForTest: Boolean = false): Boolean {
        val clean = host.trim().lowercase(Locale.ROOT).trimStart('[').trimEnd(']')
        if (clean.isEmpty()) return false
        if (allowLoopbackForTest && (clean == "127.0.0.1" || clean == "localhost" || clean == "::1")) {
            return true
        }
        // `.local` mDNS hostname (must have at least one non-empty label before `.local`)
        if (clean.endsWith(".local") && clean.length > ".local".length) {
            val prefix = clean.removeSuffix(".local")
            if (prefix.isNotEmpty() && !prefix.startsWith('.') && !prefix.endsWith('.')) {
                return true
            }
        }
        // Strict dotted-quad IPv4 check (rejects leading zeros / octal notation)
        val parts = clean.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val seg = parts[i]
            if (seg.isEmpty() || seg.length > 3 || !seg.all { it in '0'..'9' }) return false
            if (seg.length > 1 && seg[0] == '0') return false
            val v = seg.toIntOrNull() ?: return false
            if (v !in 0..255) return false
            octets[i] = v
        }
        val a = octets[0]
        val b = octets[1]
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168)
    }
}

/** Minimal key-value backing store for [TmdbConfigStore] (SharedPreferences in app, in-memory in tests). */
interface TmdbKeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun getLong(key: String, default: Long = 0L): Long
    fun putLong(key: String, value: Long)
}

class SharedPrefsTmdbKeyValueStore(private val prefs: SharedPreferences) : TmdbKeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String?) {
        val ed = prefs.edit()
        if (value == null) ed.remove(key) else ed.putString(key, value)
        ed.apply()
    }

    override fun getLong(key: String, default: Long): Long = prefs.getLong(key, default)

    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }

    companion object {
        const val PREFS_NAME = "depth3d_tmdb_config"
    }
}

class InMemoryTmdbKeyValueStore : TmdbKeyValueStore {
    private val strings = ConcurrentHashMap<String, String>()
    private val longs = ConcurrentHashMap<String, Long>()

    override fun getString(key: String): String? = strings[key]

    override fun putString(key: String, value: String?) {
        if (value == null) strings.remove(key) else strings[key] = value
    }

    override fun getLong(key: String, default: Long): Long = longs[key] ?: default

    override fun putLong(key: String, value: Long) {
        longs[key] = value
    }
}

/**
 * Persists TMDB configuration:
 * - User API key encrypted via [SecretBox] (`AndroidKeystoreSecretBox` in production), never
 *   stored in plaintext and exposed to UI solely via its last 4 characters ([userApiKeyTail4]).
 * - Custom API base & image base URLs (normalized; `null` = automatic).
 * - Metadata language preference (`zh-CN` / `en-US`, defaulting to system locale).
 * - 24-hour cached reachable API base URL + timestamp.
 */
class TmdbConfigStore(
    private val kv: TmdbKeyValueStore,
    private val secretBox: SecretBox,
    private val builtInApiKey: String = BuildConfig.TMDB_API_KEY,
    private val localeProvider: () -> Locale = { Locale.getDefault() },
) {
    private val lock = Any()
    private var userKeyLoaded = false
    private var cachedUserKey: String? = null

    init {
        TmdbLogSanitizer.registerSecret(builtInApiKey)
    }

    fun builtInKeyPresent(): Boolean = builtInApiKey.trim().isNotEmpty()

    fun getUserApiKey(): String? = synchronized(lock) {
        if (userKeyLoaded) return cachedUserKey
        val enc = kv.getString(KEY_USER_API_KEY_ENC)
        val plain = if (!enc.isNullOrBlank()) {
            runCatching { secretBox.decryptFromBase64(enc).trim().takeIf { it.isNotEmpty() } }
                .getOrNull()
        } else {
            null
        }
        cachedUserKey = plain
        userKeyLoaded = true
        if (plain != null) {
            TmdbLogSanitizer.registerSecret(plain)
        }
        plain
    }

    fun setUserApiKey(rawKey: String?) {
        val clean = rawKey?.trim()?.takeIf { it.isNotEmpty() }
        synchronized(lock) {
            if (clean == null) {
                kv.putString(KEY_USER_API_KEY_ENC, null)
                cachedUserKey = null
                userKeyLoaded = true
            } else {
                TmdbLogSanitizer.registerSecret(clean)
                val enc = secretBox.encryptToBase64(clean)
                kv.putString(KEY_USER_API_KEY_ENC, enc)
                cachedUserKey = clean
                userKeyLoaded = true
            }
        }
    }

    fun hasUserApiKey(): Boolean = getUserApiKey() != null

    /**
     * Returns only the last 4 characters of the user's key for UI display (`已填 · 尾号 xxxx`),
     * or `null` when unset or length `<= 8` (so short keys display only `"已设置"` without exposing
     * half or more of the secret).
     */
    fun userApiKeyTail4(): String? {
        val k = getUserApiKey() ?: return null
        return if (k.length <= 8) null else k.takeLast(4)
    }

    /** Active key: user's key when set (ignoring built-in), otherwise built-in `BuildConfig.TMDB_API_KEY`. */
    fun effectiveApiKey(): String = getUserApiKey() ?: builtInApiKey.trim()

    fun allKnownSecrets(): List<String> = buildList(2) {
        val b = builtInApiKey.trim()
        if (b.isNotEmpty()) add(b)
        getUserApiKey()?.let { add(it) }
    }

    fun getCustomApiBaseUrl(): String? = kv.getString(KEY_CUSTOM_API_BASE)?.trim()?.takeIf { it.isNotEmpty() }

    fun setCustomApiBaseUrl(normalizedUrl: String?) {
        kv.putString(KEY_CUSTOM_API_BASE, normalizedUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() })
    }

    fun getCustomImageBaseUrl(): String? = kv.getString(KEY_CUSTOM_IMAGE_BASE)?.trim()?.takeIf { it.isNotEmpty() }

    fun setCustomImageBaseUrl(normalizedUrl: String?) {
        kv.putString(KEY_CUSTOM_IMAGE_BASE, normalizedUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() })
    }

    fun effectiveImageBaseUrl(): String = getCustomImageBaseUrl() ?: DEFAULT_IMAGE_BASE

    fun getLanguage(): TmdbLanguage =
        TmdbLanguage.fromCodeOrNull(kv.getString(KEY_LANGUAGE))
            ?: TmdbLanguage.defaultForLocale(localeProvider())

    fun setLanguage(language: TmdbLanguage) {
        kv.putString(KEY_LANGUAGE, language.code)
    }

    fun getCachedGoodApiBase(): Pair<String, Long>? {
        val base = kv.getString(KEY_CACHED_API_BASE)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val ts = kv.getLong(KEY_CACHED_API_AT, 0L)
        return if (ts > 0L) base to ts else null
    }

    fun setCachedGoodApiBase(baseUrl: String, timestampMs: Long) {
        kv.putString(KEY_CACHED_API_BASE, baseUrl)
        kv.putLong(KEY_CACHED_API_AT, timestampMs)
    }

    fun clearCachedGoodApiBase() {
        kv.putString(KEY_CACHED_API_BASE, null)
        kv.putLong(KEY_CACHED_API_AT, 0L)
    }

    companion object {
        const val DEFAULT_API_BASE_PRIMARY = "https://api.tmdb.org"
        const val DEFAULT_API_BASE_FALLBACK = "https://api.themoviedb.org"
        const val DEFAULT_IMAGE_BASE = "https://image.tmdb.org"
        const val KEYSTORE_ALIAS = "depth3d_tmdb_key_v1"

        private const val KEY_USER_API_KEY_ENC = "user_api_key_enc"
        private const val KEY_CUSTOM_API_BASE = "custom_api_base"
        private const val KEY_CUSTOM_IMAGE_BASE = "custom_image_base"
        private const val KEY_LANGUAGE = "metadata_language"
        private const val KEY_CACHED_API_BASE = "cached_api_base"
        private const val KEY_CACHED_API_AT = "cached_api_at"

        /** v4 Read Access Tokens are JWTs starting with `eyJ` -> `Authorization: Bearer`; else v3 `api_key`. */
        fun isBearerToken(key: String): Boolean = key.trim().startsWith("eyJ")
    }
}
