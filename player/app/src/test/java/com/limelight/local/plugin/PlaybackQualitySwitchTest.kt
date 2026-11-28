package com.limelight.local.plugin

import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.QualityOption
import com.limelight.local.media.SourceForbiddenException
import com.limelight.local.media.SourceUnsupportedException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Quality switching in [PlaybackSessionController]: prepare without side effects,
 * commit only what played, the quality the plugin actually returned, and the
 * reference plugin's separated-DASH item as an end-to-end fixture.
 */
class PlaybackQualitySwitchTest {

    private val factory = PlaybackMediaSourceFactory(
        networkPolicy = NetworkPolicy(PluginPermissions(lan = false)),
        deviceCodecs = listOf("avc", "hevc"),
    )

    private data class Fetch(val itemId: String, val quality: String?, val audio: String?)

    private class FakePlugin {
        val fetches = ArrayList<Fetch>()
        var now = 1_000_000L
        /** Quality the plugin serves when asked for nothing (its "default quality" setting). */
        var defaultQuality = "1080p"
        /** When set, the plugin ignores the request and serves this quality. */
        var forceServe: String? = null
        /** When set, the response no longer offers 720P (for example the account lost it). */
        var drop720 = false
        var brokenUrl = false

        fun info(itemId: String, quality: String?): PlaybackInfo {
            val served = forceServe ?: quality ?: defaultQuality
            return PlaybackInfo(
                url = if (brokenUrl) "http://127.0.0.1/x.m3u8" else "https://cdn.example.com/$itemId/$served.m3u8?n=${fetches.size}",
                title = itemId,
                expiresAtMs = now + 600_000L,
                qualities = listOfNotNull(
                    QualityOption("4k", "4K", locked = "需要大会员"),
                    QualityOption("1080p", "1080P", selected = served == "1080p"),
                    QualityOption("720p", "720P", selected = served == "720p").takeUnless { drop720 },
                ),
            )
        }
    }

    private fun controller(p: FakePlugin) = PlaybackSessionController(
        fetchPlayback = { itemId, quality, audio ->
            p.fetches.add(Fetch(itemId, quality, audio))
            p.info(itemId, quality)
        },
        factory = factory,
        clockMs = { p.now },
    )

    @Test
    fun effectiveQualityTrustsAnOfferedRequestAndOtherwiseWhatThePluginMarked() {
        val list = listOf(
            QualityOption("4k", "4K", locked = "需要大会员", selected = true),
            QualityOption("1080p", "1080P", selected = true),
            QualityOption("720p", "720P"),
        )
        // No request: the plugin's own (unlocked) choice.
        assertEquals("1080p", PlaybackSessionController.effectiveQualityId(null, list))
        // The request is offered and unlocked: the request, whatever `selected` says
        // (a plugin that marks its default setting instead of what it served).
        assertEquals("1080p", PlaybackSessionController.effectiveQualityId("1080p", list))
        assertEquals("720p", PlaybackSessionController.effectiveQualityId("720p", list))
        assertEquals("720p", PlaybackSessionController.effectiveQualityId("720p", list.map { it.copy(selected = false) }))
        // The request is locked now, or no longer offered: what the plugin marked.
        assertEquals("1080p", PlaybackSessionController.effectiveQualityId("4k", list))
        assertEquals("1080p", PlaybackSessionController.effectiveQualityId("8k", list))
        assertNull(PlaybackSessionController.effectiveQualityId("8k", list.map { it.copy(selected = false) }))
        // Nothing to go on.
        assertNull(PlaybackSessionController.effectiveQualityId(null, emptyList()))
        assertEquals("x", PlaybackSessionController.effectiveQualityId("x", emptyList()))
    }

    @Test
    fun prepareDoesNotTouchStateAndCommitMovesRefreshToTheNewQuality() = runTest {
        val p = FakePlugin()
        val c = controller(p)
        val first = c.load("ep1")
        assertEquals("1080p", first.selectedQualityId)
        assertEquals("1080p", c.committedQualityId)

        val prepared = c.prepareQuality("720p", currentPositionMs = 42_000L)
        assertEquals("720p", prepared.selectedQualityId)
        assertEquals(42_000L, prepared.resumePositionMs)
        assertEquals(Fetch("ep1", "720p", null), p.fetches.last())
        // Not committed: a refresh now still fetches the playing quality.
        assertEquals("1080p", c.committedQualityId)
        c.refreshIfExpiredOrFailed(currentPositionMs = 43_000L, httpStatusCode = 403)
        assertEquals(Fetch("ep1", "1080p", null), p.fetches.last())

        c.commit(prepared)
        assertEquals("720p", c.committedQualityId)
        val refreshed = c.refreshIfExpiredOrFailed(currentPositionMs = 50_000L, httpStatusCode = 410)
        assertEquals(Fetch("ep1", "720p", null), p.fetches.last())
        assertEquals("720p", refreshed!!.selectedQualityId)
        assertTrue(refreshed.info.url.contains("/720p.m3u8"))
    }

    @Test
    fun lockedQualityIsRefusedWithThePluginReasonBeforeAnyFetch() = runTest {
        val p = FakePlugin()
        val c = controller(p)
        c.load("ep1")
        val before = p.fetches.size
        try {
            c.prepareQuality("4k", 0L)
            fail("locked option must be refused")
        } catch (e: SourceForbiddenException) {
            assertEquals("需要大会员", e.message)
        }
        assertEquals(before, p.fetches.size)
        assertEquals("1080p", c.committedQualityId)
    }

    @Test
    fun prepareWithoutAnItemIsUnsupported() = runTest {
        val c = controller(FakePlugin())
        try {
            c.prepareQuality("720p", 0L)
            fail()
        } catch (e: SourceUnsupportedException) {
            assertEquals("当前没有正在播放的内容。", e.message)
        }
    }

    @Test
    fun failedPlanLeavesThePlayingSessionInCharge() = runTest {
        val p = FakePlugin()
        val c = controller(p)
        c.load("ep1")
        p.brokenUrl = true
        try {
            c.prepareQuality("720p", 0L)
            fail("private address must not plan")
        } catch (_: Exception) {
        }
        try {
            c.load("ep1", quality = "720p")
            fail("private address must not plan")
        } catch (_: Exception) {
        }
        assertEquals("1080p", c.committedQualityId)
        p.brokenUrl = false
        c.refreshIfExpiredOrFailed(0L, httpStatusCode = 401)
        assertEquals(Fetch("ep1", "1080p", null), p.fetches.last())
    }

    @Test
    fun theChosenAudioTravelsWithAQualitySwitch() = runTest {
        val p = FakePlugin()
        val c = controller(p)
        c.load("ep1", audio = "a-dolby")
        val prepared = c.prepareQuality("720p", 0L)
        assertEquals(Fetch("ep1", "720p", "a-dolby"), p.fetches.last())
        assertEquals("a-dolby", prepared.selectedAudioId)
        c.commit(prepared)
        assertEquals("a-dolby", c.committedAudioId)
    }

    @Test
    fun pluginServingAnotherQualityIsRecordedAsWhatPlays() = runTest {
        val p = FakePlugin()
        val c = controller(p)
        c.load("ep1")
        // The plugin no longer offers 720P and serves (and marks) 1080P instead.
        p.forceServe = "1080p"
        p.drop720 = true
        val prepared = c.prepareQuality("720p", 0L)
        assertEquals("1080p", prepared.selectedQualityId)
    }

    @Test
    fun pluginThatMarksItsDefaultSettingStillRecordsTheOfferedRequest() = runTest {
        val p = FakePlugin()
        val c = controller(p)
        c.load("ep1")
        // Serves 720P but marks its "default quality" setting (1080P) as selected.
        p.forceServe = "1080p"
        val prepared = c.prepareQuality("720p", 0L)
        assertEquals("720p", prepared.selectedQualityId)
    }

    @Test
    fun switchQualityStillPreparesAndCommitsInOneStep() = runTest {
        val p = FakePlugin()
        val c = controller(p)
        c.load("ep1")
        val s = c.switchQuality("720p", 10_000L)
        assertEquals("720p", s.selectedQualityId)
        assertEquals("720p", c.committedQualityId)
    }

    // ---------------------------------------------------------------- reference plugin

    @Test
    fun referencePluginSeparatedDashSwitchesVideoTrackAndRefusesLocked4K(): Unit = runBlocking {
        val repoRoot = ManifestAndPermissionTest.locateRepoRoot()
        val rootDir = Files.createTempDirectory("d3-ref-quality").toFile()
        val mgr = PluginPackageManager(rootDir = rootDir, store = InMemoryPluginStore(), secretBox = SoftwareAesSecretBox())
        try {
            val refDir = File(repoRoot, "plugins/reference")
            mgr.installFromBytes(
                PackageManagerAndMigrationTest.buildPluginZip(
                    manifestJson = File(refDir, "manifest.json").readText(),
                    mainJs = File(refDir, "main.js").readText(),
                    locales = mapOf("zh-CN" to File(refDir, "locales/zh-CN.json").readText()),
                ),
            )
            val inst = mgr.createInstance("dev.dreama.reference", "清晰度测试")
            val source = mgr.openSource(inst.instanceId)
            val c = PluginPlayback.createSessionController(source)

            val first = c.load("dash-separated")
            assertEquals("1080p", first.selectedQualityId)
            assertEquals(
                listOf("4k-vip" to "需要会员", "1080p" to null, "720p" to null),
                first.info.qualities.map { it.id to it.locked },
            )
            val mpd1080 = (first.plan.stream as ResolvedStreamPlan.SynthesizedDashMpd).mpdXml
            assertTrue(mpd1080.contains("v-1080-avc"))
            assertFalse(mpd1080.contains("v-720-avc"))

            val to720 = c.prepareQuality("720p", 120_000L)
            assertEquals("720p", to720.selectedQualityId)
            val mpd720 = (to720.plan.stream as ResolvedStreamPlan.SynthesizedDashMpd).mpdXml
            assertTrue(mpd720.contains("v-720-avc"))
            assertFalse(mpd720.contains("v-1080-avc"))
            assertEquals("1080p", c.committedQualityId)
            c.commit(to720)
            assertEquals("720p", c.committedQualityId)

            // Locked option: refused with the plugin's own short reason, no call made.
            try {
                c.prepareQuality("4k-vip", 0L)
                fail()
            } catch (e: SourceForbiddenException) {
                assertEquals("需要会员", e.message)
            }
            // Asked directly anyway, the plugin itself refuses with Forbidden.
            try {
                source.playback("dash-separated", quality = "4k-vip")
                fail()
            } catch (e: SourceForbiddenException) {
                assertEquals("4K 超清画质需要会员账号。", e.message)
            }

            // The plugin lists two audio variants but the stream carries one audio track.
            assertEquals(listOf("a-aac-192", "a-dolby"), first.info.audios.map { it.id })
            assertEquals(1, first.info.dash!!.audio.size)
            val dolby = source.playback("dash-separated", quality = "720p", audio = "a-dolby")
            assertEquals("a-dolby", dolby.dash!!.audio.single().id)
            assertNotNull(dolby.expiresAtMs)
        } finally {
            mgr.shutdownAll()
            rootDir.deleteRecursively()
        }
    }
}
