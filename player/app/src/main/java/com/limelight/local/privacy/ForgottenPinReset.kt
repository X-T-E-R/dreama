package com.limelight.local.privacy

import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.WebDavSource
import com.limelight.local.wall.PluginHost

/**
 * 忘记密码: removes the PIN and, for every source that needed it, its configuration, its
 * credentials, its scanned files and its watch progress. 本机 cannot be removed (its videos are
 * the headset's own files), so it loses its progress and is left hidden instead.
 *
 * The protected sources stay left out the whole time: their switches are dropped only once
 * [Ops.awaitLibraryRemovals] says their scanned files are gone, so nothing of them shows in
 * between. The steps that touch the rest of the app come in through [Ops], for tests.
 */
class ForgottenPinReset(
    private val controller: PrivacyController,
    private val ops: Ops,
) {
    interface Ops {
        /** Forgets the saved WebDAV / Dreama Host server and its password. */
        suspend fun deleteWebDav()

        /** Deletes a plugin instance with its stored credentials. */
        suspend fun deletePluginInstance(instanceId: String)

        /** Deletes a saved SMB share and its password; false when no share has [sourceId]. */
        suspend fun deleteSmb(sourceId: String): Boolean

        suspend fun deleteProgress(sourceId: String)

        fun forgetSearchCache(sourceId: String)

        /** Suspends until the scanned files of the sources removed above are deleted. */
        suspend fun awaitLibraryRemovals()
    }

    /** Runs the reset; returns the ids of the sources that needed the PIN. */
    suspend fun run(): Set<String> {
        val protectedIds = controller.beginForgottenPinReset()
        for (id in protectedIds) {
            // Progress first: deleting a plugin instance drops its switches at once
            ops.deleteProgress(id)
            ops.forgetSearchCache(id)
            when {
                id == LocalVideoSource.ID ->
                    controller.setFlags(id, SourcePrivacyFlags(hidden = true, locked = false))
                id == WebDavSource.ID -> ops.deleteWebDav()
                id.startsWith(PluginHost.PLUGIN_SOURCE_PREFIX) ->
                    ops.deletePluginInstance(id.removePrefix(PluginHost.PLUGIN_SOURCE_PREFIX))
                else -> ops.deleteSmb(id)
            }
        }
        ops.awaitLibraryRemovals()
        for (id in protectedIds) if (id != LocalVideoSource.ID) controller.removeSource(id)
        controller.finishForgottenPinReset()
        return protectedIds
    }
}
