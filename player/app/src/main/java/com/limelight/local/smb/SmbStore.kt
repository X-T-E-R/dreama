package com.limelight.local.smb

import android.content.Context
import com.limelight.local.stream.AndroidPrefsStore
import com.limelight.local.stream.PrefsStore
import java.util.UUID

/**
 * One configured SMB share. [subfolder] is a share path (see [SmbPaths]) the source is rooted
 * at; `/` means the whole share. With [guest] the account fields are ignored.
 *
 * [toString] never prints the password.
 */
data class SmbServerConfig(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = SmbPaths.DEFAULT_PORT,
    val share: String,
    val subfolder: String = "/",
    val user: String = "",
    val password: String = "",
    val domain: String = "",
    val guest: Boolean = false,
) {
    val rootPath: String get() = SmbPaths.normalize(subfolder)

    /** `host/share/sub`, as shown under the source name. */
    val displayAddress: String
        get() {
            val host = SmbPaths.formatHost(host) + if (port != SmbPaths.DEFAULT_PORT) ":$port" else ""
            val sub = rootPath.takeIf { it != "/" }.orEmpty()
            return "$host/$share$sub"
        }

    fun urlFor(path: String): String = SmbPaths.toUrl(id, host, port, share, path)

    /**
     * Whether what was scanned for [previous] (the same source before an edit) no longer belongs
     * here: another share, or another folder in it. Library items and watch history are keyed by
     * the source id and the path inside the share, so a new address for the same share (the NAS
     * got another IP, or `nas.local` replaced it) keeps them.
     */
    fun libraryMovedFrom(previous: SmbServerConfig): Boolean =
        !share.equals(previous.share, ignoreCase = true) || rootPath != previous.rootPath

    /** Same server, share and account: two configs that can share one session. */
    fun sameEndpoint(other: SmbServerConfig): Boolean =
        host.equals(other.host, ignoreCase = true) && port == other.port &&
            share.equals(other.share, ignoreCase = true) && sameAccount(other)

    fun sameAccount(other: SmbServerConfig): Boolean =
        guest == other.guest && (guest || (user == other.user && password == other.password &&
            domain.equals(other.domain, ignoreCase = true)))

    override fun toString(): String =
        "SmbServerConfig(id=$id, host=$host, port=$port, share=$share, subfolder=$subfolder, " +
            "user=${if (guest) "<guest>" else user}, domain=$domain, password=<redacted>)"
}

/**
 * Saved SMB sources. Stored exactly like the WebDAV source stores its account
 * ([com.limelight.local.WebDav.save]): app-private SharedPreferences in plain text, which only
 * this app (and root) can read. Several sources may exist; each keeps its own keys.
 */
class SmbStore(private val prefs: PrefsStore) {

    @Synchronized
    fun all(): List<SmbServerConfig> = ids().mapNotNull(::read)

    @Synchronized
    fun get(id: String): SmbServerConfig? = if (id in ids()) read(id) else null

    @Synchronized
    fun save(cfg: SmbServerConfig) {
        val ids = ids().toMutableList()
        if (cfg.id !in ids) ids += cfg.id
        prefs.batch { p ->
            p.putString(k(cfg.id, "name"), cfg.name)
            p.putString(k(cfg.id, "host"), cfg.host)
            p.putInt(k(cfg.id, "port"), cfg.port)
            p.putString(k(cfg.id, "share"), cfg.share)
            p.putString(k(cfg.id, "sub"), SmbPaths.normalize(cfg.subfolder))
            p.putString(k(cfg.id, "user"), cfg.user)
            p.putString(k(cfg.id, "pass"), cfg.password)
            p.putString(k(cfg.id, "domain"), cfg.domain)
            p.putBoolean(k(cfg.id, "guest"), cfg.guest)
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
     * The config that owns an `smb://` URL: the source id in its user-info when that source
     * still exists, otherwise the first saved source on the same host, port and share.
     */
    @Synchronized
    fun resolve(parsed: SmbPaths.Parsed): SmbServerConfig? {
        parsed.sourceId?.let { id -> get(id)?.let { return it } }
        return all().firstOrNull {
            it.host.equals(parsed.host, ignoreCase = true) && it.port == parsed.port &&
                it.share.equals(parsed.share, ignoreCase = true)
        }
    }

    private fun ids(): List<String> =
        prefs.getString(KEY_IDS, null).orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    private fun read(id: String): SmbServerConfig? {
        val host = prefs.getString(k(id, "host"), null) ?: return null
        val share = prefs.getString(k(id, "share"), null) ?: return null
        return SmbServerConfig(
            id = id,
            name = prefs.getString(k(id, "name"), null) ?: host,
            host = host,
            port = prefs.getInt(k(id, "port"), SmbPaths.DEFAULT_PORT),
            share = share,
            subfolder = prefs.getString(k(id, "sub"), "/") ?: "/",
            user = prefs.getString(k(id, "user"), "") ?: "",
            password = prefs.getString(k(id, "pass"), "") ?: "",
            domain = prefs.getString(k(id, "domain"), "") ?: "",
            guest = prefs.getBoolean(k(id, "guest"), false),
        )
    }

    private fun k(id: String, field: String) = "$id.$field"

    companion object {
        const val PREFS = "depth3d_smb"
        const val ID_PREFIX = "smb-"
        private const val KEY_IDS = "ids"
        private val FIELDS = listOf("name", "host", "port", "share", "sub", "user", "pass", "domain", "guest")

        fun isSmbSourceId(id: String?): Boolean = id != null && id.startsWith(ID_PREFIX)

        fun newId(): String = ID_PREFIX + UUID.randomUUID().toString().replace("-", "").take(10)

        @Volatile private var shared: Pair<Context, SmbStore>? = null

        /**
         * The process-wide store, so every caller goes through one lock for the id list.
         * Keeps only the application context, never the [context] passed in: a context without
         * one (an Activity cannot be one, but a bare ContextImpl can) gets a store of its own
         * that holds just the SharedPreferences and is not kept.
         */
        fun of(context: Context): SmbStore {
            val app = context.applicationContext ?: return uncached(context)
            shared?.let { (c, store) -> if (c === app) return store }
            return synchronized(this) {
                shared?.takeIf { it.first === app }?.second
                    ?: SmbStore(AndroidPrefsStore(app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)))
                        .also { shared = app to it }
            }
        }

        private fun uncached(context: Context): SmbStore =
            SmbStore(AndroidPrefsStore(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)))
    }
}
