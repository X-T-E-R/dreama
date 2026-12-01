package com.limelight.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.limelight.local.playback.EpisodeQueueController
import com.limelight.local.playback.PlaybackQueueItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PluginPlayerSessionQueueTest {

    @Test
    fun createAndParseIntentRoundTripsOpaqueSiblingQueueWithoutLeakingUrls() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val queue = listOf(
            "ep-01" to "第 1 集 · 启程",
            "ep-02" to "第 2 集 · 星轨",
            "ep-03" to "第 3 集 · 回声",
        )
        val intent = PluginPlayerLaunch.createIntent(
            context = ctx,
            instanceId = "inst-sfw-anime",
            sourceId = "plugin:inst-sfw-anime",
            itemId = "ep-02",
            title = "第 2 集 · 星轨",
            startMs = 42_000L,
            durationMs = 1_440_000L,
            parentId = "series-cosmos",
            siblingQueue = queue,
        )

        // Strict PluginHostGuards contract: never write EXTRA_QUEUE_URIS or stream URLs/headers
        assertNull(intent.getStringArrayListExtra(LocalPlayerXR.EXTRA_QUEUE_URIS))
        assertNull(intent.data)
        assertNull(intent.getBundleExtra(LocalPlayerXR.EXTRA_HEADERS))

        val parsed = PluginPlayerLaunch.parseIntent(intent)
        assertNotNull(parsed)
        assertEquals("inst-sfw-anime", parsed!!.instanceId)
        assertEquals("plugin:inst-sfw-anime", parsed.sourceId)
        assertEquals("ep-02", parsed.itemId)
        assertEquals(42_000L, parsed.startMs)
        assertEquals(1_440_000L, parsed.durationMs)
        assertEquals("series-cosmos", parsed.parentId)
        assertEquals(3, parsed.siblingQueue.size)
        assertEquals(1, parsed.queueIndex)
        assertEquals("ep-01" to "第 1 集 · 启程", parsed.siblingQueue[0])
        assertEquals("ep-03" to "第 3 集 · 回声", parsed.siblingQueue[2])
    }

    @Test
    fun singleItemQueueIsOmittedAndBlankIdsAreFilteredCleanly() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val intent = PluginPlayerLaunch.createIntent(
            context = ctx,
            instanceId = "inst-sfw",
            sourceId = "plugin:inst-sfw",
            itemId = "only-ep",
            title = "单集影片",
            siblingQueue = listOf("only-ep" to "单集影片", "  " to "空ID"),
        )

        assertNull(intent.getStringArrayListExtra(LocalPlayerXR.EXTRA_QUEUE_IDS))
        val parsed = PluginPlayerLaunch.parseIntent(intent)!!
        assertTrue(parsed.siblingQueue.isEmpty())
        assertEquals(0, parsed.queueIndex)
    }

    @Test
    fun pluginEpisodeQueueAdvancesAndSelectsAcrossEpisodes() {
        val items = listOf(
            PlaybackQueueItem(id = "ep-1", title = "第 1 集", uri = "", pluginInstanceId = "inst-sfw", sourceId = "plugin:inst-sfw"),
            PlaybackQueueItem(id = "ep-2", title = "第 2 集", uri = "", pluginInstanceId = "inst-sfw", sourceId = "plugin:inst-sfw"),
            PlaybackQueueItem(id = "ep-3", title = "第 3 集", uri = "", pluginInstanceId = "inst-sfw", sourceId = "plugin:inst-sfw"),
        )
        val controller = EpisodeQueueController(items, initialIndex = 0)
        assertTrue(controller.hasNext)
        assertFalse(controller.hasPrevious)
        assertEquals("ep-1", controller.currentItem?.id)

        val next = controller.advanceToNext()
        assertEquals("ep-2", next?.id)
        assertTrue(controller.hasPrevious)
        assertTrue(controller.hasNext)

        val jumped = controller.selectIndex(2)
        assertEquals("ep-3", jumped?.id)
        assertFalse(controller.hasNext)
        assertNull(controller.advanceToNext())

        val prev = controller.stepPrevious()
        assertEquals("ep-2", prev?.id)
    }
}
