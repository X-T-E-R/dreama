package com.limelight.local.privacy

import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.MediaSource
import com.limelight.local.media.Page as MediaPage
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.Shelf
import com.limelight.local.media.Source
import com.limelight.local.media.SourceKind
import com.limelight.local.plugin.InstalledPluginEntity
import com.limelight.local.plugin.PluginInstanceEntity
import com.limelight.local.wall.WallPluginSourceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A hidden plugin instance, or a protected one while locked, leaves the wall the way a
 * disabled one does: it is not open at all, so it has no shelves, search or continue watching.
 */
class PrivacyPluginReconcileTest {

    private fun fake(instanceId: String) = object : MediaSource {
        override val source = Source("plugin:$instanceId", instanceId, SourceKind.PLUGIN, "test")
        override suspend fun home(): List<Shelf> = emptyList()
        override suspend fun browse(categoryId: String, page: Int): MediaPage<Item> = MediaPage(emptyList(), null)
        override suspend fun detail(itemId: String): Item = Item(itemId, ItemKind.VIDEO, itemId)
        override suspend fun playback(itemId: String): PlaybackInfo = PlaybackInfo("http://127.0.0.1/x.mp4")
    }

    private val pkg = InstalledPluginEntity(
        pluginId = "dev.dreama.test",
        name = "Test",
        version = "1.0.0",
        author = "t",
        description = "t",
        manifestJson = "{}",
        packagePath = "/tmp",
        sourceUrl = null,
        repoUrl = null,
        sourceOrigin = "other:builtin:dev.dreama.test",
        sha256 = "00",
        enabled = true,
        needsPermissionReconfirm = false,
        approvedPermissionsJson = "{}",
        installedAt = 1L,
        updatedAt = 1L,
    )

    private fun instance(id: String) = PluginInstanceEntity(
        instanceId = id,
        pluginId = pkg.pluginId,
        displayName = id,
        encryptedConfig = "",
        enabled = true,
        authState = "AUTHENTICATED",
        authUserJson = null,
        createdAt = 1L,
        updatedAt = 1L,
    )

    @Test
    fun excludedInstancesAreClosedLikeDisabledOnesAndComeBackWhenShown() = runBlocking {
        val opened = ArrayList<String>()
        val manager = WallPluginSourceManager(
            scope = this,
            openSource = { id -> opened += id; fake(id) },
            ioDispatcher = Dispatchers.IO,
        )
        val instances = listOf(instance("jf"), instance("kids"), instance("open"))

        val all = manager.reconcile(listOf(pkg), instances)
        assertEquals(setOf("plugin:jf", "plugin:kids", "plugin:open"), all.sources.map { it.source.id }.toSet())

        // 隐藏 kids, and jf protected while the session is locked
        val locked = PrivacySnapshot(
            loaded = true,
            flags = mapOf("plugin:kids" to SourcePrivacyFlags(hidden = true), "plugin:jf" to SourcePrivacyFlags(locked = true)),
            pinSet = true,
            unlocked = false,
        )
        val r1 = manager.reconcile(listOf(pkg), instances, privacyExcludedSourceIds = locked.excludedSourceIds)
        assertEquals(listOf("plugin:open"), r1.sources.map { it.source.id })
        assertEquals(setOf("plugin:jf", "plugin:kids"), r1.removedSourceIds)

        // Unlocked: jf comes back, the hidden one stays out
        opened.clear()
        val r2 = manager.reconcile(listOf(pkg), instances, privacyExcludedSourceIds = locked.copy(unlocked = true).excludedSourceIds)
        assertEquals(setOf("plugin:jf", "plugin:open"), r2.sources.map { it.source.id }.toSet())
        assertEquals(listOf("jf"), opened)
        assertTrue(r2.removedSourceIds.isEmpty())

        // Before the flags are read nothing reconciles in (WallModel waits for loaded)
        assertTrue(PrivacySnapshot.UNLOADED.isExcluded("plugin:open"))
        manager.cancelAll()
    }
}
