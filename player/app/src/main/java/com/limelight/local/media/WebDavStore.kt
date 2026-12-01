package com.limelight.local.media

import android.content.Context
import android.os.Build
import com.limelight.LimeLog
import com.limelight.local.WebDav
import com.limelight.local.plugin.AndroidKeystoreSecretBox
import com.limelight.local.plugin.SecretBox
import com.limelight.local.plugin.SoftwareAesSecretBox
import com.limelight.local.stream.AndroidPrefsStore
import com.limelight.local.stream.PrefsStore
import java.util.Locale
import java.util.UUID

/** Known WebDAV server preset archetypes (for sensible anti-ban defaults and UI labels). */
enum class WebDavPreset(val label: String, val allowBackgroundSpider: Boolean) {
    OPENLIST("OpenList / AList", allowBackgroundSpider = false),
    CLOUDDRIVE2("CloudDrive2", allowBackgroundSpider = false),
    RCLONE("rclone", allowBackgroundSpider = true),
    SYNOLOGY("Synology NAS", allowBackgroundSpider = true),
    FNOS("fnOS NAS", allowBackgroundSpider = true),
    GENERIC("WebDAV", allowBackgroundSpider = false),
}

/** One configured WebDAV server stored with AES-GCM encrypted credentials. */
data class WebDavServerConfig(
    val id: String,
    val name: String,
    val base: String,
    val user: String,
    val pass: String,
    val preset: WebDavPreset = WebDavPreset.GENERIC,
    /** False for cloud drives (OpenList / CloudDrive2 / 115 / Quark) to prevent anti-ban spidering. */
    val allowBackgroundScan: Boolean = preset.allowBackgroundSpider,
) {
    fun toWebDavServer(): WebDav.Server = WebDav.Server(base, user, pass, name)

    override fun toString(): String =
        "WebDavServerConfig(id=$id, name=$name, base=$base, user=$user, pass=<redacted>, preset=$preset)"
}

/**
 * Multi-instance encrypted WebDAV credential store backed by [SecretBox] (`AndroidKeyStore`
 * AES-256-GCM on device; injectable [com.limelight.local.plugin.SoftwareAesSecretBox] in JVM tests).
 *
 * Replaces single-server plaintext storage while staying 100% backward compatible with legacy
 * `depth3d_webdav` entries: on first read, any legacy server is migrated into encrypted storage
 * and the plaintext password key is wiped.
 */
class WebDavStore(
    private val prefs: PrefsStore,
    private val secretBox: SecretBox,
) {
    @Synchronized
    fun all(): List<WebDavServerConfig> = ids().mapNotNull(::read)

    @Synchronized
    fun get(id: String): WebDavServerConfig? = if (id in ids()) read(id) else null

    @Synchronized
    fun primary(): WebDavServerConfig? = all().firstOrNull()

    @Synchronized
    fun save(config: WebDavServerConfig) {
        val cleanBase = config.base.trim().trimEnd('/')
        val cleanName = config.name.trim().ifEmpty { inferDefaultName(cleanBase, config.preset) }
        val encryptedPass = if (config.pass.isEmpty()) "" else secretBox.encryptToBase64(config.pass)
        val ids = ids().toMutableList()
        if (config.id !in ids) ids += config.id
        prefs.batch { p ->
            p.putString(k(config.id, "name"), cleanName)
            p.putString(k(config.id, "base"), cleanBase)
            p.putString(k(config.id, "user"), config.user)
            p.putString(k(config.id, "pass_enc"), encryptedPass)
            p.remove(k(config.id, "pass"))
            p.putString(k(config.id, "preset"), config.preset.name)
            p.putBoolean(k(config.id, "bg_scan"), config.allowBackgroundScan)
            p.putString(KEY_IDS, ids.joinToString(","))
        }
    }

    @Synchronized
    fun remove(id: String) {
        val ids = ids().filter { it != id }
        prefs.batch { p ->
            for (f in FIELDS) p.remove(k(id, f))
            p.putString(KEY_IDS, ids.joinToString(","))
        }
    }

    /**
     * Migrates a legacy single-instance plaintext entry (`base`, `user`, `pass`, `name`) stored
     * in [legacyPrefs] into this encrypted store and erases the plaintext password.
     */
    @Synchronized
    fun migrateLegacyIfNeeded(legacyPrefs: PrefsStore) {
        val legacyBase = legacyPrefs.getString("base", null)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val legacyUser = legacyPrefs.getString("user", "depth3d") ?: "depth3d"
        val legacyPass = legacyPrefs.getString("pass", "") ?: ""
        val legacyName = legacyPrefs.getString("name", null)
        val alreadyExists = all().any { it.base.equals(legacyBase.trimEnd('/'), ignoreCase = true) }
        if (!alreadyExists) {
            val preset = detectPreset(legacyBase, legacyName)
            save(
                WebDavServerConfig(
                    id = WebDavSource.ID,
                    name = legacyName?.takeIf { it.isNotBlank() } ?: inferDefaultName(legacyBase, preset),
                    base = legacyBase,
                    user = legacyUser,
                    pass = legacyPass,
                    preset = preset,
                    allowBackgroundScan = preset.allowBackgroundSpider,
                ),
            )
        }
        // Always scrub legacy plaintext password once migrated
        legacyPrefs.batch { p ->
            p.remove("base")
            p.remove("user")
            p.remove("pass")
            p.remove("name")
        }
    }

    private fun ids(): List<String> =
        prefs.getString(KEY_IDS, null).orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun read(id: String): WebDavServerConfig? {
        val base = prefs.getString(k(id, "base"), null)?.takeIf { it.isNotBlank() } ?: return null
        val encPass = prefs.getString(k(id, "pass_enc"), "") ?: ""
        val pass = if (encPass.isEmpty()) {
            ""
        } else {
            runCatching { secretBox.decryptFromBase64(encPass) }.getOrElse { e ->
                LimeLog.warning("depth3d: failed to decrypt WebDAV password for $id: ${e.javaClass.simpleName}")
                ""
            }
        }
        val presetName = prefs.getString(k(id, "preset"), null)
        val preset = WebDavPreset.entries.firstOrNull { it.name == presetName }
            ?: detectPreset(base, prefs.getString(k(id, "name"), null))
        val name = prefs.getString(k(id, "name"), null)?.takeIf { it.isNotBlank() }
            ?: inferDefaultName(base, preset)
        val bgScan = prefs.getBoolean(k(id, "bg_scan"), preset.allowBackgroundSpider)
        return WebDavServerConfig(
            id = id,
            name = name,
            base = base,
            user = prefs.getString(k(id, "user"), "") ?: "",
            pass = pass,
            preset = preset,
            allowBackgroundScan = bgScan,
        )
    }

    private fun k(id: String, field: String) = "$id.$field"

    companion object {
        const val PREFS_NAME = "depth3d_webdav_v2"
        const val LEGACY_PREFS_NAME = "depth3d_webdav"
        const val KEYSTORE_ALIAS = "depth3d_webdav_secret_v1"
        const val ID_PREFIX = "webdav-"
        private const val KEY_IDS = "ids"
        private val FIELDS = listOf("name", "base", "user", "pass", "pass_enc", "preset", "bg_scan")

        @Volatile
        private var shared: Pair<Context, WebDavStore>? = null

        @JvmStatic
        fun newId(): String = ID_PREFIX + UUID.randomUUID().toString().replace("-", "").take(10)

        @JvmStatic
        fun detectPreset(base: String, name: String? = null): WebDavPreset {
            val s = "${base.lowercase(Locale.ROOT)} ${(name ?: "").lowercase(Locale.ROOT)}"
            return when {
                s.contains("openlist") || s.contains("alist") || s.contains(":5244") -> WebDavPreset.OPENLIST
                s.contains("clouddrive") || s.contains(":19798") -> WebDavPreset.CLOUDDRIVE2
                s.contains("rclone") || s.contains(":8890") -> WebDavPreset.RCLONE
                s.contains("synology") || s.contains(":5005") || s.contains(":5006") -> WebDavPreset.SYNOLOGY
                s.contains("fnos") || s.contains("trim") || s.contains(":5666") -> WebDavPreset.FNOS
                else -> WebDavPreset.GENERIC
            }
        }

        private fun inferDefaultName(base: String, preset: WebDavPreset): String {
            val host = base.substringAfter("://").substringBefore('/')
            return if (preset != WebDavPreset.GENERIC) "${preset.label} ($host)" else host.ifEmpty { "WebDAV" }
        }

        internal fun setForTesting(context: Context, store: WebDavStore?) {
            synchronized(this) {
                val app = context.applicationContext ?: context
                shared = if (store != null) app to store else null
            }
        }

        @JvmStatic
        fun of(context: Context): WebDavStore {
            val app = context.applicationContext ?: context
            shared?.let { (c, store) -> if (c === app) return store }
            return synchronized(this) {
                shared?.takeIf { it.first === app }?.second ?: run {
                    val prefs = AndroidPrefsStore(app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
                    val legacy = AndroidPrefsStore(app.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE))
                    val box: SecretBox = if ("robolectric".equals(Build.FINGERPRINT, ignoreCase = true)) {
                        SoftwareAesSecretBox(ByteArray(32) { i -> (i * 7 + 13).toByte() })
                    } else {
                        AndroidKeystoreSecretBox(KEYSTORE_ALIAS)
                    }
                    val store = WebDavStore(prefs, box)
                    store.migrateLegacyIfNeeded(legacy)
                    if (context.applicationContext != null) {
                        shared = app to store
                    }
                    store
                }
            }
        }
    }
}
