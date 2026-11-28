package com.limelight.local

import com.limelight.R
import com.limelight.local.media.SourceForbiddenException
import com.limelight.local.media.SourceKind
import com.limelight.local.media.SourceUnsupportedException
import com.limelight.local.plugin.InMemoryPluginStore
import com.limelight.local.plugin.ManifestAndPermissionTest
import com.limelight.local.plugin.PackageManagerAndMigrationTest
import com.limelight.local.plugin.PluginPackageManager
import com.limelight.local.plugin.SoftwareAesSecretBox
import com.limelight.local.stream.XmlStringLookup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong

/**
 * [PluginPlayerSession] quality switching against the reference plugin's
 * `dash-separated` item (locked 4K, 1080P default, 720P; 120 s URL lifetime).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PluginQualitySessionTest {

    private lateinit var rootDir: File
    private lateinit var pm: PluginPackageManager
    private lateinit var instanceId: String
    private val clock = AtomicLong(System.currentTimeMillis())
    private lateinit var session: PluginPlayerSession

    @Before
    fun setUp(): Unit = runBlocking {
        val repoRoot = ManifestAndPermissionTest.locateRepoRoot()
        rootDir = Files.createTempDirectory("d3-quality-session").toFile()
        pm = PluginPackageManager(rootDir = rootDir, store = InMemoryPluginStore(), secretBox = SoftwareAesSecretBox())
        val refDir = File(repoRoot, "plugins/reference")
        pm.installFromBytes(
            PackageManagerAndMigrationTest.buildPluginZip(
                manifestJson = File(refDir, "manifest.json").readText(),
                mainJs = File(refDir, "main.js").readText(),
                locales = mapOf("zh-CN" to File(refDir, "locales/zh-CN.json").readText()),
            ),
        )
        instanceId = pm.createInstance("dev.dreama.reference", "清晰度会话").instanceId
        session = PluginPlayerSession(
            openPluginSource = { id -> pm.openSource(id) },
            clockMs = { clock.get() },
            progressIntervalMs = 10_000L,
            ioDispatcher = Dispatchers.IO,
            callbackDispatcher = Dispatchers.IO,
        )
    }

    @After
    fun tearDown(): Unit = runBlocking {
        session.close()
        pm.shutdownAll()
        rootDir.deleteRecursively()
    }

    private fun open(quality: String? = null) = runBlocking {
        session.load(instanceId, "dash-separated", resumePositionMs = 0L, fallbackDurationMs = null, quality = quality)
    }

    @Test
    fun loadCarriesTheQualitiesAndThePluginDefault() {
        val media = open()
        assertEquals("1080p", media.selectedQualityId)
        assertEquals(listOf("4k-vip", "1080p", "720p"), media.qualities.map { it.id })
        assertEquals("需要会员", media.qualities[0].locked)
        assertEquals("1080p", session.committedQualityId)
    }

    @Test
    fun switchIsPreparedThenCommittedAndRefreshKeepsIt() = runBlocking {
        open()
        val prepared = session.prepareQualitySwitch("720p", positionMs = 30_000L)
        assertEquals("720p", prepared.qualityId)
        assertEquals("720p", prepared.media.selectedQualityId)
        assertEquals(30_000L, prepared.media.resumePositionMs)
        assertEquals(3, prepared.media.qualities.size)
        // Nothing changed until it plays.
        assertEquals("1080p", session.committedQualityId)

        assertTrue(session.commitQualitySwitch(prepared))
        assertEquals("720p", session.committedQualityId)

        // A 403 on a segment refreshes the URL: still 720P, same position.
        val refreshed = session.refreshIfExpiredOrFailed(currentPositionMs = 41_000L, httpStatusCode = 403)
        assertNotNull(refreshed)
        assertEquals("720p", refreshed!!.selectedQualityId)
        assertEquals(41_000L, refreshed.resumePositionMs)

        // URL expiry (120 s lifetime, refreshed 60 s early) keeps it too.
        clock.addAndGet(61_000L)
        val expired = session.refreshIfExpiredOrFailed(currentPositionMs = 102_000L)
        assertNotNull(expired)
        assertEquals("720p", expired!!.selectedQualityId)
    }

    @Test
    fun rollbackRebuildsThePlayingQualityAtThePosition() = runBlocking {
        open()
        session.prepareQualitySwitch("720p", positionMs = 30_000L) // tried, never committed
        val back = session.rebuildCommitted(positionMs = 31_500L)
        assertEquals("1080p", back.selectedQualityId)
        assertEquals(31_500L, back.resumePositionMs)
        assertEquals("1080p", session.committedQualityId)
    }

    @Test
    fun aSwitchPreparedForAReplacedItemIsNotCommitted() = runBlocking {
        open()
        val stale = session.prepareQualitySwitch("720p", positionMs = 0L)
        open() // next episode / reload
        assertFalse(session.commitQualitySwitch(stale))
        assertEquals("1080p", session.committedQualityId)
    }

    @Test
    fun lockedOptionIsRefusedWithThePluginReason() = runBlocking {
        open()
        try {
            session.prepareQualitySwitch("4k-vip", positionMs = 0L)
            fail()
        } catch (e: SourceForbiddenException) {
            assertEquals("需要会员", e.message)
        }
        assertEquals("1080p", session.committedQualityId)
    }

    @Test
    fun retryKeepsTheChosenQualityAndFallsBackWhenThePluginRefusesIt() {
        assertEquals("720p", open(quality = "720p").selectedQualityId)
        // The plugin now refuses (Forbidden): the retry still plays, on the plugin's own choice.
        assertEquals("1080p", open(quality = "4k-vip").selectedQualityId)
        assertTrue(PluginPlayerSession.isQualityRefusal(SourceForbiddenException("x")))
        assertTrue(PluginPlayerSession.isQualityRefusal(SourceUnsupportedException("x")))
        assertFalse(PluginPlayerSession.isQualityRefusal(IOException("x")))
    }

    @Test
    fun failureReasonsComeFromThePlayerErrorMapping() {
        val forbidden = PluginPlayerSession.formatPlayerError(
            SourceForbiddenException("4K 超清画质需要会员账号。"), SourceKind.PLUGIN, "参考插件", XmlStringLookup,
        )
        assertEquals("4K 超清画质需要会员账号。", forbidden.reason)
        val network = PluginPlayerSession.formatPlayerError(IOException("reset"), SourceKind.PLUGIN, "参考插件", XmlStringLookup)
        assertEquals(XmlStringLookup.get(R.string.plugin_player_error_network), network.reason)
        val unsupported = PluginPlayerSession.formatPlayerError(
            SourceUnsupportedException("这个清晰度需要 HEVC 解码。"), SourceKind.PLUGIN, "参考插件", XmlStringLookup,
        )
        assertEquals("这个清晰度需要 HEVC 解码。", unsupported.reason)
    }
}
