package com.limelight.local.privacy

import android.content.Context
import com.limelight.LimeLog
import com.limelight.local.WebDav
import com.limelight.local.library.HomeRowIds
import com.limelight.local.library.LibraryScanner
import com.limelight.local.library.PluginFavoriteKey
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WebDavSource
import com.limelight.local.media.WebDavStore
import com.limelight.local.plugin.PluginMediaSource
import com.limelight.local.search.SearchHistoryStore
import com.limelight.local.smb.SmbClientPool
import com.limelight.local.smb.SmbStore
import com.limelight.local.usb.UsbVolumeHelper
import com.limelight.local.wall.PluginHost
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * 忘记密码: removes the PIN and, for every source that needed it, its configuration, its
 * credentials, its scanned files and its watch progress; all past search queries go too. 本机
 * cannot be removed (its videos are the headset's own files), so it loses its progress and is
 * left hidden instead.
 *
 * The sources to delete are written down in the same transaction that removes the PIN
 * ([PrivacyController.beginForgottenPinReset]) and stay left out until the list is emptied at
 * the very end, whatever happens to their switches in between. A reset cut short (the process
 * killed, an error) is run again from the top at the next start; every step is safe to repeat.
 * It runs on [SourcePrivacy]'s own scope and is not cancellable, so a closing activity does not
 * stop it half way. The steps that touch the rest of the app come in through [Ops], for tests.
 */
class ForgottenPinReset(
    private val controller: PrivacyController,
    private val ops: Ops,
) {
    interface Ops {
        /** Wipes every stored search query and structured filter preset in one atomic commit. */
        suspend fun clearSearchHistory()

        /** Forgets the saved WebDAV server [sourceId] and its credentials without touching siblings. */
        suspend fun deleteWebDav(sourceId: String)

        /** Deletes a plugin instance with its stored credentials, favorites and Home rows. */
        suspend fun deletePluginInstance(instanceId: String)

        /** Deletes a saved SMB share and its password, if there is one with [sourceId]. */
        suspend fun deleteSmb(sourceId: String)

        /** Revokes any persisted SAF grant for a USB OTG source without touching physical media. */
        suspend fun revokeUsbAccess(sourceId: String) = Unit

        suspend fun deleteProgress(sourceId: String)

        /**
         * The configurations are gone: whatever the wall holds in memory for [sourceIds] goes too,
         * and library work it queued for them before has finished.
         */
        suspend fun forgetInMemory(sourceIds: Set<String>)

        /** Deletes the scanned files, folders and library rows of [sourceId]. */
        suspend fun removeLibrary(sourceId: String)

        /** The reset is done and [sourceIds] no longer exist (本机 aside). */
        suspend fun onFinished(sourceIds: Set<String>)
    }

    /** What the wall does when 忘记密码 deletes sources under it (see [SourcePrivacy]). */
    interface Listener {
        /** The stored search history is gone; what is held of it in memory must go too. */
        suspend fun onSearchHistoryCleared()

        suspend fun onSourcesDeleted(sourceIds: Set<String>)

        suspend fun onResetFinished(sourceIds: Set<String>)
    }

    /** Runs (or carries on) the reset; returns the ids of the sources that needed the PIN. */
    suspend fun run(): Set<String> = withContext(NonCancellable) {
        // Before the PIN goes, so no PIN-less moment still shows them
        ops.clearSearchHistory()
        val protectedIds = controller.beginForgottenPinReset()
        val keptHiddenIds = LinkedHashSet<String>()
        val removeLibraryIds = LinkedHashSet<String>()
        for (id in protectedIds) {
            ops.deleteProgress(id)
            when {
                id == LocalVideoSource.ID -> {
                    keptHiddenIds += id
                    controller.setFlags(id, SourcePrivacyFlags(hidden = true, locked = false))
                }
                UsbVolumeHelper.isUsbSourceId(id) -> {
                    ops.revokeUsbAccess(id)
                    keptHiddenIds += id
                    removeLibraryIds += id
                    controller.setFlags(id, SourcePrivacyFlags(hidden = true, locked = false))
                }
                id == WebDavSource.ID || id.startsWith(WebDavStore.ID_PREFIX) -> {
                    ops.deleteWebDav(id)
                    removeLibraryIds += id
                }
                id.startsWith(PluginHost.PLUGIN_SOURCE_PREFIX) -> {
                    ops.deletePluginInstance(id.removePrefix(PluginHost.PLUGIN_SOURCE_PREFIX))
                    removeLibraryIds += id
                }
                SmbStore.isSmbSourceId(id) || id.startsWith("smb:") -> {
                    ops.deleteSmb(id)
                    removeLibraryIds += id
                }
                else -> {
                    // Unknown/non-deletable source kinds stay hidden rather than falling through to deleteSmb
                    keptHiddenIds += id
                    removeLibraryIds += id
                    controller.setFlags(id, SourcePrivacyFlags(hidden = true, locked = false))
                }
            }
        }
        val removedFlags = protectedIds - keptHiddenIds
        ops.forgetInMemory(protectedIds)
        for (id in removeLibraryIds) ops.removeLibrary(id)
        for (id in removedFlags) controller.removeSource(id)
        controller.finishForgottenPinReset()
        ops.onFinished(protectedIds)
        protectedIds
    }
}

/**
 * [ForgottenPinReset.Ops] against the app's own stores, usable with no wall open (a reset
 * carried on at start). The wall, while it is up, follows through [listeners].
 */
internal class AppForgottenPinOps(
    private val app: Context,
    private val listeners: () -> List<ForgottenPinReset.Listener>,
) : ForgottenPinReset.Ops {
    override suspend fun clearSearchHistory() = withContext(Dispatchers.IO) {
        val saved = app.getSharedPreferences(SearchHistoryStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(SearchHistoryStore.KEY_HISTORY_JSON)
            .remove(SearchHistoryStore.KEY_FILTER_PRESETS_JSON)
            .commit()
        if (!saved) {
            LimeLog.warning("depth3d: privacy: could not clear search history and structured presets")
            throw IOException("Failed to commit search history and preset wipe")
        }
        each { it.onSearchHistoryCleared() }
    }

    override suspend fun deleteWebDav(sourceId: String) = withContext(Dispatchers.IO) {
        WebDav.removeServer(app, sourceId)
    }

    override suspend fun revokeUsbAccess(sourceId: String) = withContext(Dispatchers.IO) {
        UsbVolumeHelper.revokeSafTreeForSource(app, sourceId)
        Unit
    }

    override suspend fun deletePluginInstance(instanceId: String) {
        val host = PluginHost.get(app)
        val sourceId = PluginMediaSource.sourceIdFor(instanceId)
        withContext(Dispatchers.IO) {
            host.packageManager().deleteInstance(instanceId)
            val db = WallDatabase.get(app)
            db.homeRows().deleteByPrefix(HomeRowIds.sourcePrefix(sourceId))
            db.titles().deleteByTitleKeyPrefix(PluginFavoriteKey.sourcePrefix(sourceId))
            db.titlePrefs().deleteByTitleKeyPrefix(PluginFavoriteKey.sourcePrefix(sourceId))
        }
        host.notifyChanged()
    }

    override suspend fun deleteSmb(sourceId: String) = withContext(Dispatchers.IO) {
        val store = SmbStore.of(app)
        val cfg = store.get(sourceId) ?: return@withContext
        store.remove(sourceId)
        if (store.all().none { it.sameEndpoint(cfg) }) SmbClientPool.shared.evict(cfg)
    }

    override suspend fun deleteProgress(sourceId: String) = withContext(Dispatchers.IO) {
        WallDatabase.get(app).progress().deleteBySource(sourceId)
    }

    override suspend fun forgetInMemory(sourceIds: Set<String>) =
        each { it.onSourcesDeleted(sourceIds) }

    override suspend fun removeLibrary(sourceId: String) = LibraryScanner.get(app).removeSource(sourceId)

    override suspend fun onFinished(sourceIds: Set<String>) = each { it.onResetFinished(sourceIds) }

    /**
     * A wall that fails to follow does not stop the deletion; it reads everything again later.
     * That includes a wall whose own scope was cancelled as it closed: the reset runs
     * [NonCancellable], so a cancellation seen here is the wall's, never the reset's.
     */
    private suspend fun each(block: suspend (ForgottenPinReset.Listener) -> Unit) {
        for (listener in listeners()) {
            try {
                block(listener)
            } catch (e: Exception) {
                LimeLog.warning("depth3d: privacy: the wall could not follow 忘记密码: ${e.javaClass.simpleName}")
            }
        }
    }
}
