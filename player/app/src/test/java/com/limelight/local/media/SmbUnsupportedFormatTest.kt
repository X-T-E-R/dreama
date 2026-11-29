package com.limelight.local.media

import com.limelight.local.smb.FakeOpener
import com.limelight.local.smb.FakeSmb2Server
import com.limelight.local.smb.SmbClientPool
import com.limelight.local.smb.SmbFailure
import com.limelight.local.smb.SmbFs
import com.limelight.local.smb.SmbServerConfig
import com.limelight.local.smb.SmbSetupException
import com.limelight.local.smb.SmbUnavailableException
import com.limelight.local.smb.fakeContent
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * An SMB share is held to the same rule as WebDAV (ContainerSnifferTest, UnsupportedFormatSourcesTest):
 * the badge comes from the name, a file is looked into only when it is played and only when its
 * name is one the player cannot open, and a look that fails is the share's failure (重试 or
 * 检查设置), never 「暂不支持」.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SmbUnsupportedFormatTest {

    private val pools = ArrayList<SmbClientPool>()
    private val servers = ArrayList<FakeSmb2Server>()

    @After
    fun tearDown() {
        pools.forEach { it.closeAll() }
        servers.forEach { it.close() }
    }

    private fun head(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("test-media/heads/$name.head")!!.use { it.readBytes() }

    private fun cfg(host: String = "192.168.1.20", port: Int = 445) = SmbServerConfig(
        id = "smb-nas", name = "NAS", host = host, port = port, share = "影视",
        user = "alice", password = "not-a-real-secret",
    )

    private fun pool(requestTimeoutMs: Long = 4_000) =
        SmbClientPool(connectTimeoutMs = 2_000, requestTimeoutMs = requestTimeoutMs).also { pools += it }

    /** A share whose files are [files], read through [SmbFs.readHead] as playback reads them. */
    private fun shareOf(opener: FakeOpener): SmbSource {
        val cfg = cfg()
        return SmbSource(cfg, pool()) { SmbFs.readHead(cfg, it, ContainerSniffer.HEAD_BYTES, opener) }
    }

    private fun assertRefused(format: String, block: suspend () -> Unit) = runBlocking {
        try {
            block()
            fail("played it")
        } catch (e: UnsupportedFormatException) {
            assertEquals(format, e.formatName)
            assertEquals(ContainerSupport.message(format), e.message)
        }
    }

    @Test
    fun theNameGivesTheBadgeAndNothingIsRead() = runBlocking {
        val opener = FakeOpener(emptyMap())
        val share = shareOf(opener)
        val rm = share.detail("/电影/Old.rmvb")
        assertEquals("Old", rm.title)
        assertEquals(listOf("暂不支持 RMVB"), rm.badges)
        assertEquals("暂不支持 RMVB · 电影", rm.subtitle)
        assertEquals(listOf("暂不支持 ISO 光盘镜像"), share.detail("/Disc.iso").badges)
        val mkv = share.detail("/电影/New.mkv")
        assertTrue(mkv.badges.isEmpty())
        assertFalse(mkv.subtitle.orEmpty().contains("暂不支持"))
        // A Blu-ray stream is a file like any other
        assertTrue(share.detail("/BDMV/STREAM/00001.m2ts").badges.isEmpty())
        assertTrue(opener.openedPaths.isEmpty())
    }

    @Test
    fun aMisnamedMp4PlaysAfterOneSmallReadAndARealRmvbIsRefused() = runBlocking {
        val opener = FakeOpener(mapOf(
            "/电影/Disguised.rmvb" to head("mp4") + fakeContent(1_000_000),
            "/电影/Real.rmvb" to head("rm") + fakeContent(1_000_000),
            "/电影/Clip.wmv" to head("ts"),
            "/电影/Empty.wmv" to ByteArray(0),
        ))
        val share = shareOf(opener)

        val info = share.playback("/电影/Disguised.rmvb")
        assertEquals(cfg().urlFor("/电影/Disguised.rmvb"), info.url)
        assertEquals(SourceKind.SMB, info.sourceKind)
        // One CREATE, one READ of the head at the start, the handle closed again
        assertEquals(listOf(0L to ContainerSniffer.HEAD_BYTES), opener.opened.single().requests.toList())
        assertTrue(opener.opened.single().closed.get())

        assertRefused("RMVB") { share.playback("/电影/Real.rmvb") }
        assertEquals(listOf(0L to ContainerSniffer.HEAD_BYTES), opener.opened[1].requests.toList())

        // Shorter than a head: what there is decides
        assertEquals(cfg().urlFor("/电影/Clip.wmv"), share.playback("/电影/Clip.wmv").url)
        assertRefused("WMV") { share.playback("/电影/Empty.wmv") }

        // A name the player opens is never looked into
        share.playback("/电影/New.mkv")
        share.playback("/BDMV/STREAM/00001.m2ts")
        assertEquals(
            listOf("/电影/Disguised.rmvb", "/电影/Real.rmvb", "/电影/Clip.wmv", "/电影/Empty.wmv"),
            opener.openedPaths.toList(),
        )
        assertTrue(opener.opened.all { it.closed.get() })
    }

    @Test
    fun aTypeScriptSourceNamedTsSaysItIsNotAVideo() = runBlocking {
        val opener = FakeOpener(mapOf(
            "/代码/src/index.ts" to "export const answer: number = 42;\n".repeat(300).toByteArray(),
            "/电影/Clip.ts" to head("ts") + fakeContent(1_000_000),
            "/电影/Disc.TRP" to head("m2ts") + fakeContent(1_000_000),
        ))
        val share = shareOf(opener)
        try {
            share.playback("/代码/src/index.ts")
            fail("played a TypeScript source")
        } catch (e: UnsupportedFormatException) {
            // Not a container message: it is not a video at all
            assertTrue(e.notAVideo)
            assertEquals("这不是视频文件", e.message)
        }
        assertEquals(cfg().urlFor("/电影/Clip.ts"), share.playback("/电影/Clip.ts").url)
        assertEquals(cfg().urlFor("/电影/Disc.TRP"), share.playback("/电影/Disc.TRP").url)
        // One small read at the start of each, every handle closed again
        assertEquals(listOf("/代码/src/index.ts", "/电影/Clip.ts", "/电影/Disc.TRP"), opener.openedPaths.toList())
        assertTrue(opener.opened.all { f -> f.requests.toList() == listOf(0L to ContainerSniffer.HEAD_BYTES) })
        assertTrue(opener.opened.all { it.closed.get() })
    }

    @Test
    fun aHeadThatCannotBeReadIsTheShareFailing() = runBlocking {
        val opener = FakeOpener(mapOf("/电影/Old.rmvb" to head("rm") + fakeContent(10_000))) { _, f -> f.failAtOffset = 0 }
        val share = shareOf(opener)
        try {
            share.playback("/电影/Old.rmvb")
            fail("played it")
        } catch (e: SmbUnavailableException) {
            assertEquals(SmbFailure.CONNECTION_LOST, e.failure)
        }
        // A file gone since the listing is the item's failure
        try {
            share.playback("/电影/Gone.rmvb")
            fail("played it")
        } catch (e: ItemNotFoundException) {
            assertEquals("/电影/Gone.rmvb", e.itemId)
        }
    }

    @Test
    fun aSniffThatTimesOutAsksForARetryOnTheSessionAlreadyOpen() = runBlocking {
        // The fake logs in and connects the tree but never answers a CREATE
        val server = FakeSmb2Server().also { servers += it }
        val share = SmbSource(cfg("127.0.0.1", server.port), pool(requestTimeoutMs = 300))
        share.probeReachable(5_000)
        val logins = server.sessionSetups.get()
        assertEquals(1, server.connections.get())

        val t0 = System.nanoTime()
        try {
            share.playback("/电影/Old.rmvb")
            fail("played it")
        } catch (e: SmbUnavailableException) {
            // The wall marks the share unreachable and offers 重试, not 「暂不支持 RMVB」
            assertEquals(SmbFailure.TIMEOUT, e.failure)
            assertFalse(e.message.orEmpty().contains("暂不支持"))
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("gave up in $ms ms", ms < 3_000)
        // The look went over the pooled session: no second login, no second connection
        assertEquals(logins, server.sessionSetups.get())
        assertEquals(1, server.connections.get())

        // A playable name still plays without a word to the share
        assertEquals(cfg("127.0.0.1", server.port).urlFor("/电影/New.mkv"), share.playback("/电影/New.mkv").url)
    }

    @Test
    fun aLoginRefusedDuringTheSniffAsksToCheckTheSettings() = runBlocking {
        val server = FakeSmb2Server(rejectLogins = true).also { servers += it }
        val share = SmbSource(cfg("127.0.0.1", server.port), pool())
        repeat(2) {
            try {
                share.playback("/电影/Old.rmvb")
                fail("played it")
            } catch (e: SmbSetupException) {
                assertEquals(SmbFailure.AUTH_FAILED, e.failure)
            }
        }
        // Asked once; the second playback heard the answer from the pool's memory
        assertEquals(1, server.sessionSetups.get())
    }
}
