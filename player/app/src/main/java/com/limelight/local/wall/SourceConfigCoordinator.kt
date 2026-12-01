package com.limelight.local.wall

import android.content.Context
import com.limelight.LimeLog
import com.limelight.local.WebDav
import com.limelight.local.library.HomeRowIds
import com.limelight.local.library.LibraryScanner
import com.limelight.local.library.PluginFavoriteKey
import com.limelight.local.library.SmbLibraryDriver
import com.limelight.local.library.WebDavLibraryDriver
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WebDavServerConfig
import com.limelight.local.media.WebDavStore
import com.limelight.local.plugin.PluginMediaSource
import com.limelight.local.privacy.SourcePrivacy
import com.limelight.local.smb.SmbClientPool
import com.limelight.local.smb.SmbConnector
import com.limelight.local.smb.SmbServerConfig
import com.limelight.local.smb.SmbStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Application-scoped single owner for WebDAV, SMB, and Plugin source persistence, validation,
 * index/privacy cleanup, and monotonic configuration versioning.
 *
 * Shared by both in-headset [WallModel] and `:9978` [com.limelight.local.remote.PhoneRemoteSettingsBridge]
 * so mutations work identically when the Wall is foregrounded, backgrounded, or not yet created
 * (e.g. while `LocalPlayerXR` runs alone).
 */
object SourceConfigCoordinator {
    private val versionCounter = AtomicLong(0L)
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutationQueue = LibrarySourceMutationQueue(appScope, Dispatchers.IO)
    private val perSourceLocks = ConcurrentHashMap<String, Mutex>()

    private val _globalVersion = MutableStateFlow(0L)
    val globalVersion: StateFlow<Long> = _globalVersion.asStateFlow()

    private val _webDavVersion = MutableStateFlow(0L)
    val webDavVersion: StateFlow<Long> = _webDavVersion.asStateFlow()

    private val _smbVersion = MutableStateFlow(0L)
    val smbVersion: StateFlow<Long> = _smbVersion.asStateFlow()

    private val _sourceVersions = MutableStateFlow<Map<String, Long>>(emptyMap())
    val sourceVersions: StateFlow<Map<String, Long>> = _sourceVersions.asStateFlow()

    /** Test-injectable validator overrides so JVM/Robolectric tests never hit real LAN sockets. */
    @Volatile
    internal var webDavValidatorOverride: ((WebDav.Server) -> Unit)? = null

    @Volatile
    internal var smbValidatorOverride: ((SmbServerConfig) -> Unit)? = null

    @Volatile
    internal var skipBackgroundLibraryMutationsForTest: Boolean = false

    fun lockForSource(key: String): Mutex = perSourceLocks.computeIfAbsent(key) { Mutex() }

    fun versionFor(sourceId: String): Long = _sourceVersions.value[sourceId] ?: 0L

    fun notifySourceChanged(sourceId: String, bumpWebDav: Boolean = false, bumpSmb: Boolean = false): Long {
        val next = versionCounter.incrementAndGet()
        _sourceVersions.update { prev ->
            LinkedHashMap(prev).apply { put(sourceId, next) }
        }
        if (bumpWebDav) _webDavVersion.value = next
        if (bumpSmb) _smbVersion.value = next
        _globalVersion.value = next
        return next
    }

    /**
     * Validates a WebDAV share via `WebDav.list(server, "/")`, persists via [WebDavStore] keeping
     * [config.id], enqueues conditional library scan (respecting [WebDavServerConfig.allowBackgroundScan]),
     * and publishes a new monotonic source version.
     */
    suspend fun saveWebDav(
        context: Context,
        config: WebDavServerConfig,
        skipValidation: Boolean = false,
    ): Long = lockForSource(config.id).withLock {
        val app = context.applicationContext ?: context
        withContext(Dispatchers.IO) {
            if (!skipValidation) {
                val validator = webDavValidatorOverride ?: { srv -> WebDav.list(srv, "/") }
                validator(config.toWebDavServer())
            }
            WebDavStore.of(app).save(config)
        }
        val ver = notifySourceChanged(config.id, bumpWebDav = true)
        if (config.allowBackgroundScan && !skipBackgroundLibraryMutationsForTest) {
            mutationQueue.enqueue {
                LibraryScanner.get(app).scanSource(WebDavLibraryDriver(config.toWebDavServer(), config.id))
            }
        }
        ver
    }

    /**
     * Removes one WebDAV share by [sourceId] (preserving legacy auto-config suppression when
     * `sourceId == "webdav"`), cleans its library index rows BEFORE removing privacy flags, and
     * publishes a new monotonic source version.
     */
    suspend fun removeWebDav(
        context: Context,
        sourceId: String,
    ): Long = lockForSource(sourceId).withLock {
        val app = context.applicationContext ?: context
        withContext(Dispatchers.IO) {
            WebDav.removeServer(app, sourceId)
        }
        val ver = notifySourceChanged(sourceId, bumpWebDav = true)
        if (!skipBackgroundLibraryMutationsForTest) {
            mutationQueue.enqueue {
                LibraryScanner.get(app).removeSource(sourceId)
                if (SourcePrivacy.isInitialized) {
                    SourcePrivacy.controller().removeSource(sourceId)
                }
            }
        } else if (SourcePrivacy.isInitialized) {
            runCatching { SourcePrivacy.controller().removeSource(sourceId) }
        }
        ver
    }

    /**
     * Validates an SMB share via [SmbConnector.validate], persists to [SmbStore], evicts stale
     * pooled endpoints when endpoint/account changed, drops old scanned rows when share/subfolder
     * moved (`libraryMovedFrom`), schedules a fresh scan, and publishes a monotonic source version.
     */
    suspend fun saveSmb(
        context: Context,
        config: SmbServerConfig,
        skipValidation: Boolean = false,
    ): SaveSmbResult = lockForSource(config.id).withLock {
        val app = context.applicationContext ?: context
        val previous = withContext(Dispatchers.IO) {
            if (!skipValidation) {
                val validator = smbValidatorOverride ?: { cfg -> SmbConnector.validate(cfg) }
                validator(config)
            }
            val store = SmbStore.of(app)
            val old = store.get(config.id)
            store.save(config)
            old
        }
        val moved = previous != null && config.libraryMovedFrom(previous)
        if (previous != null && !previous.sameEndpoint(config)) {
            runCatching { SmbClientPool.shared.evict(previous) }
        }
        val ver = notifySourceChanged(config.id, bumpSmb = true)
        if (!skipBackgroundLibraryMutationsForTest) {
            mutationQueue.enqueue {
                val scanner = LibraryScanner.get(app)
                if (moved) scanner.removeSource(config.id)
                scanner.scanSource(SmbLibraryDriver(config))
            }
        }
        SaveSmbResult(version = ver, previous = previous, moved = moved)
    }

    /** Renames an existing SMB share in place without re-validating or re-scanning. */
    fun renameSmb(context: Context, sourceId: String, newName: String): Long? {
        val app = context.applicationContext ?: context
        val store = SmbStore.of(app)
        val cfg = store.get(sourceId) ?: return null
        store.save(cfg.copy(name = newName))
        return notifySourceChanged(sourceId, bumpSmb = true)
    }

    /**
     * Deletes an SMB share, evicts its pooled session if no sibling uses the same endpoint,
     * removes scanned library rows before clearing privacy records, and publishes a new version.
     */
    suspend fun removeSmb(
        context: Context,
        sourceId: String,
    ): Long = lockForSource(sourceId).withLock {
        val app = context.applicationContext ?: context
        val cfg = withContext(Dispatchers.IO) {
            val store = SmbStore.of(app)
            store.get(sourceId).also { store.remove(sourceId) }
        }
        if (cfg != null) {
            val stillInUse = withContext(Dispatchers.IO) {
                SmbStore.of(app).all().any { it.sameEndpoint(cfg) }
            }
            if (!stillInUse) {
                runCatching { SmbClientPool.shared.evict(cfg) }
            }
        }
        val ver = notifySourceChanged(sourceId, bumpSmb = true)
        if (!skipBackgroundLibraryMutationsForTest) {
            mutationQueue.enqueue {
                LibraryScanner.get(app).removeSource(sourceId)
                if (SourcePrivacy.isInitialized) {
                    SourcePrivacy.controller().removeSource(sourceId)
                }
            }
        } else if (SourcePrivacy.isInitialized) {
            runCatching { SourcePrivacy.controller().removeSource(sourceId) }
        }
        ver
    }

    /**
     * Deletes a plugin instance and all associated app-level rows (`home_rows`, `titles`,
     * `title_prefs`, `SourcePrivacy`), notifies [PluginHost], and bumps source version.
     *
     * When [beforeLockedDelete] is supplied, it runs inside the per-source [Mutex] right before
     * deletion; returning `false` aborts cleanly (returning `null`) without touching storage.
     */
    suspend fun deletePluginInstance(
        context: Context,
        instanceId: String,
        hostOverride: PluginHost? = null,
        beforeLockedDelete: (suspend () -> Boolean)? = null,
    ): Long? = lockForSource(PluginMediaSource.sourceIdFor(instanceId)).withLock {
        if (beforeLockedDelete != null && !beforeLockedDelete()) {
            return@withLock null
        }
        val app = context.applicationContext ?: context
        val sourceId = PluginMediaSource.sourceIdFor(instanceId)
        val host = hostOverride ?: PluginHost.get(app)
        withContext(Dispatchers.IO) {
            host.packageManager().deleteInstance(instanceId)
            val db = WallDatabase.get(app)
            db.homeRows().deleteByPrefix(HomeRowIds.sourcePrefix(sourceId))
            db.titles().deleteByTitleKeyPrefix(PluginFavoriteKey.sourcePrefix(sourceId))
            db.titlePrefs().deleteByTitleKeyPrefix(PluginFavoriteKey.sourcePrefix(sourceId))
        }
        if (SourcePrivacy.isInitialized) {
            runCatching { SourcePrivacy.controller().removeSource(sourceId) }
        }
        host.notifyChanged()
        notifySourceChanged(sourceId)
    }

    fun enqueueLibraryMutation(action: suspend () -> Unit) {
        if (!skipBackgroundLibraryMutationsForTest) {
            mutationQueue.enqueue(action)
        }
    }

    suspend fun drainLibraryMutations() {
        mutationQueue.drain()
    }

    internal fun resetForTest() {
        webDavValidatorOverride = null
        smbValidatorOverride = null
        skipBackgroundLibraryMutationsForTest = false
        _sourceVersions.value = emptyMap()
        _webDavVersion.value = 0L
        _smbVersion.value = 0L
        _globalVersion.value = 0L
    }

    data class SaveSmbResult(
        val version: Long,
        val previous: SmbServerConfig?,
        val moved: Boolean,
    )
}
