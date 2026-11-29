package com.limelight.local.wall

import com.limelight.R
import com.limelight.local.WebDav
import com.limelight.local.media.ContainerSupport
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.SmbSource
import com.limelight.local.media.SourceUnavailableException
import com.limelight.local.media.UnsupportedFormatException
import com.limelight.local.media.WebDavSource
import com.limelight.local.smb.FakeSmb2Server
import com.limelight.local.smb.SmbClientPool
import com.limelight.local.smb.SmbFailure
import com.limelight.local.smb.SmbServerConfig
import com.limelight.local.smb.SmbSetupException
import com.limelight.local.smb.SmbUnavailableException
import com.limelight.local.smb.SmbjFileOpener
import com.limelight.local.smb.fakeContent
import com.limelight.local.stream.AndroidStringLookup
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A play the user starts on an SMB share, from the library or a browsed folder: a login refused
 * earlier is asked once more on each such play (the password may have been fixed on the server
 * meanwhile), and a play that cannot start says why in the share's own terms.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmbPlayStartTest {

    private val servers = ArrayList<FakeSmb2Server>()
    private val pools = ArrayList<SmbClientPool>()
    private val strings by lazy { AndroidStringLookup(RuntimeEnvironment.getApplication()) }
    private val path = "/电影/Old.rmvb"

    @After
    fun tearDown() {
        pools.forEach { it.closeAll() }
        servers.forEach { it.close() }
    }

    private fun head(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("test-media/heads/$name.head")!!.use { it.readBytes() }

    private fun cfg(port: Int) = SmbServerConfig(
        id = "smb-fake", name = "Fake", host = "127.0.0.1", port = port, share = "media",
        user = "alice", password = "not-a-real-secret",
    )

    @Test
    fun eachPlayTheUserStartsAsksAgainOnceAfterARefusedLogin() = runBlocking {
        // A misnamed MP4, so the play also runs the format check on the share
        val server = FakeSmb2Server(rejectLogins = true, files = mapOf(path to head("mp4") + fakeContent(200_000)))
            .also { servers += it }
        val pool = SmbClientPool(connectTimeoutMs = 2_000, requestTimeoutMs = 4_000).also { pools += it }
        val cfg = cfg(server.port)
        val share = SmbSource(cfg, pool)

        for (play in 1..2) {
            try {
                resolveLibraryPlaybackInfo(share, path, fallbackTitle = null, startMs = 0, shouldProbeWebDav = play == 1)
                fail("a refused login cannot play")
            } catch (e: SmbSetupException) {
                assertEquals(SmbFailure.AUTH_FAILED, e.failure)
            }
            // One login for the play: the probe, the format check, the player's open and its
            // retries that follow hear the refusal from the pool's memory
            runCatching { share.playback(path) }
            runCatching { SmbjFileOpener(pool).open(cfg, path) }
            assertEquals("play $play", play, server.sessionSetups.get())
        }

        // The password is fixed on the server; the next play gets in without a 重试 anywhere
        server.rejectLogins = false
        val info = resolveLibraryPlaybackInfo(share, path, fallbackTitle = "旧片", startMs = 42_000, shouldProbeWebDav = true)
        assertEquals(cfg.urlFor(path), info.url)
        assertEquals("旧片", info.title)
        assertEquals(42_000L, info.startPositionMs)
        // One accepted NTLM login (negotiate, then authenticate) on top of the two refused ones,
        // and the play's own open finds the session in the pool
        assertEquals(2 + 2, server.sessionSetups.get())
        assertEquals(2, server.refusedLogins.get())
        SmbjFileOpener(pool).open(cfg, path).close()
        assertEquals(2 + 2, server.sessionSetups.get())
    }

    @Test
    fun aPlayThatCannotStartSaysWhyInTheSharesTerms() {
        val smb = SmbSource(cfg(445))
        val dav = WebDavSource(WebDav.Server("http://nas-box:5005", "u", "p", "NAS"))
        val local = LocalVideoSource(RuntimeEnvironment.getApplication())
        val generic = strings.get(R.string.wall_play_failed)

        // What the library page and the source page say, not the generic 「无法播放」
        val refused = SmbSetupException(SmbFailure.AUTH_FAILED, "x", "192.168.1.20", "media")
        assertEquals(SourceErrorDispatcher.dispatch(refused, smb.source.kind, smb.source.name, strings).message,
            playFailureText(refused, smb, strings))
        assertEquals(strings.get(R.string.smb_err_auth), playFailureText(refused, smb, strings))
        val offline = SmbUnavailableException(SmbFailure.HOST_UNREACHABLE, "x", host = "192.168.1.20", share = "media")
        assertTrue(playFailureText(offline, smb, strings).contains("192.168.1.20"))
        val inUse = SmbUnavailableException(SmbFailure.FILE_IN_USE, "x", host = "192.168.1.20", share = "media")
        assertEquals(strings.get(R.string.smb_err_file_in_use), playFailureText(inUse, smb, strings))
        assertNotEquals(generic, playFailureText(SourceUnavailableException("down"), dav, strings))

        // A file that is not a video, or a format the player cannot open, in its own words
        val code = UnsupportedFormatException("MPEG-TS", ContainerSupport.NOT_A_VIDEO, notAVideo = true)
        assertEquals("这不是视频文件", playFailureText(code, smb, strings))
        assertEquals("这不是视频文件", playFailureText(code, local, strings))
        val rm = UnsupportedFormatException("RMVB", ContainerSupport.message("RMVB"))
        assertEquals(ContainerSupport.message("RMVB"), playFailureText(rm, dav, strings))
        val notAVideo = SourceErrorDispatcher.dispatch(code, smb.source.kind, smb.source.name, strings)
        assertEquals(strings.get(R.string.action_got_it), notAVideo.primary.label)

        // Other sources keep the generic sentence
        assertEquals(generic, playFailureText(IllegalStateException("boom"), local, strings))
    }
}
