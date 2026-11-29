package com.limelight.local.smb

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.limelight.local.media.ItemNotFoundException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * Which failed SMB loads Media3 tries again. Its default policy retries any IOException for
 * a while (a refused password once a second), unless a FileNotFoundException is somewhere in
 * the cause chain; the player's error then shows on the first attempt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmbLoadRetryTest {

    private val policy = DefaultLoadErrorHandlingPolicy()
    private val path = "/电影/a.mkv"
    private val servers = ArrayList<FakeSmb2Server>()
    private val pools = ArrayList<SmbClientPool>()

    @After
    fun tearDown() {
        pools.forEach { it.closeAll() }
        servers.forEach { it.close() }
    }

    private fun retryDelay(e: IOException, errorCount: Int = 1): Long {
        val spec = DataSpec(Uri.parse(TEST_CFG.urlFor(path)))
        val info = LoadErrorHandlingPolicy.LoadErrorInfo(
            LoadEventInfo(LoadEventInfo.getNewId(), spec, 0L),
            MediaLoadData(C.DATA_TYPE_MEDIA),
            e,
            errorCount,
        )
        return policy.getRetryDelayMsFor(info)
    }

    private fun openFailure(failure: SmbFailure, resolve: (SmbPaths.Parsed) -> SmbServerConfig? = { TEST_CFG }): IOException {
        val opener = FakeOpener(emptyMap()).apply { openFailure = { SmbException(failure, "fake $failure") } }
        val ds = SmbDataSource.Factory(resolve, opener).createDataSource()
        try {
            ds.open(DataSpec(Uri.parse(TEST_CFG.urlFor(path))))
        } catch (e: IOException) {
            return e
        }
        fail("expected the open to fail")
        throw AssertionError()
    }

    @Test
    fun failuresOnlySettingsFixAreNotRetried() {
        for (failure in SmbFailure.values().filter { it.needsSetup }) {
            val e = openFailure(failure)
            assertEquals(failure.name, C.TIME_UNSET, retryDelay(e))
            // The domain exception stays the direct cause, for the wall's and player's copy
            val setup = (e as DataSourceException).cause as SmbSetupException
            assertEquals(failure, setup.failure)
            assertTrue(setup.cause is SmbNotRetriableException)
        }
    }

    @Test
    fun aMissingFileIsNotRetried() {
        val e = openFailure(SmbFailure.NOT_FOUND)
        assertEquals(C.TIME_UNSET, retryDelay(e))
        assertTrue((e as DataSourceException).cause is ItemNotFoundException)
    }

    @Test
    fun aHostNameThatDoesNotResolveIsNotRetried() {
        // Was ten seconds of Media3 retries before the error showed
        val e = openFailure(SmbFailure.HOST_NOT_FOUND)
        assertEquals(C.TIME_UNSET, retryDelay(e))
        // Still the 重试 kind of error, with the host-not-found sentence
        val unavailable = (e as DataSourceException).cause as SmbUnavailableException
        assertEquals(SmbFailure.HOST_NOT_FOUND, unavailable.failure)
        assertTrue(unavailable.cause is SmbNotRetriableException)
    }

    @Test
    fun aSourceThatWasRemovedIsNotRetried() {
        val e = openFailure(SmbFailure.AUTH_FAILED, resolve = { null })
        assertEquals(C.TIME_UNSET, retryDelay(e))
        assertTrue((e as DataSourceException).cause is SmbSetupException)
    }

    @Test
    fun networkTroubleIsStillRetried() {
        for (failure in listOf(
            SmbFailure.HOST_UNREACHABLE, SmbFailure.TIMEOUT, SmbFailure.CONNECTION_LOST,
            SmbFailure.SESSION_EXPIRED, SmbFailure.PROTOCOL, SmbFailure.FILE_IN_USE,
        )) {
            val e = openFailure(failure)
            assertNotEquals(failure.name, C.TIME_UNSET, retryDelay(e))
            assertEquals(failure, ((e as DataSourceException).cause as SmbUnavailableException).failure)
        }
    }

    /**
     * End to end on a server that refuses the password: the open fails without a retry, and the
     * probe, sidecar listing and scan that come with a playback do not log in again.
     */
    @Test
    fun aRefusedPasswordIsOneLoginForTheWholePlayback() {
        val server = FakeSmb2Server(rejectLogins = true).also { servers += it }
        val pool = SmbClientPool(connectTimeoutMs = 2_000, requestTimeoutMs = 4_000).also { pools += it }
        val cfg = TEST_CFG.copy(host = "127.0.0.1", port = server.port)
        val factory = SmbDataSource.Factory({ cfg }, SmbjFileOpener(pool))
        val uri = Uri.parse(cfg.urlFor(path))

        // What Media3's Loader does: open, ask the policy, open again while it says so
        var attempts = 0
        while (true) {
            attempts++
            val e = try {
                factory.createDataSource().open(DataSpec(uri))
                fail("a refused login cannot open")
                return
            } catch (e: IOException) {
                e
            }
            if (retryDelay(e, attempts) == C.TIME_UNSET || attempts >= 6) break
        }
        assertEquals("no retry", 1, attempts)
        // The size probe and the subtitle listing that run beside the open
        runCatching { SmbjFileOpener(pool).open(cfg, path) }
        runCatching { SmbFs.list(cfg, "/电影", pool) }
        assertEquals(1, server.sessionSetups.get())
    }

    /**
     * The reviewer's case, end to end: a share named `nas-box.local` plays, the Wi-Fi drops for
     * 2 s (connections cut, connects refused, mDNS and DNS silent) and comes back. Media3's
     * retries meanwhile hear "unreachable", never "no such host", and the film plays on from
     * the byte it was at without an error.
     */
    @Test
    fun aWifiDropOnANamedHostRecoversByItself() {
        val content = fakeContent(3 * 1024 * 1024)
        val server = FakeSmb2Server(files = mapOf(path to content)).also { servers += it }
        val link = DroppableLink(server.port)
        val networkUp = java.util.concurrent.atomic.AtomicBoolean(true)
        val lookups = java.util.concurrent.atomic.AtomicInteger()
        val lookupsWhileDown = java.util.concurrent.atomic.AtomicInteger()
        val resolver = SmbHostResolver(
            mdns = {
                lookups.incrementAndGet()
                if (networkUp.get()) java.net.InetAddress.getLoopbackAddress() else null.also { lookupsWhileDown.incrementAndGet() }
            },
            dns = { throw java.net.UnknownHostException(it) },
        )
        val pool = SmbClientPool(connectTimeoutMs = 2_000, requestTimeoutMs = 4_000, resolver = resolver).also { pools += it }
        val cfg = TEST_CFG.copy(host = "nas-box.local", port = link.port)
        val factory = SmbDataSource.Factory({ cfg }, SmbjFileOpener(pool))
        val uri = Uri.parse(cfg.urlFor(path))
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        val failures = ArrayList<SmbFailure>()

        try {
            var ds = factory.createDataSource().apply { open(DataSpec(uri)) }
            var errors = 0
            var dropped = false
            val t0 = System.nanoTime()
            while (out.size() < content.size) {
                if (!dropped && out.size() >= 1024 * 1024) {
                    dropped = true
                    networkUp.set(false)
                    link.drop()
                    Thread({
                        Thread.sleep(2_000)
                        link.restore()
                        networkUp.set(true)
                    }, "network-back").apply { isDaemon = true }.start()
                }
                val n = try {
                    ds.read(buf, 0, buf.size)
                } catch (e: IOException) {
                    // What Media3's Loader does: ask the policy, wait, open again where it was
                    var failed: IOException? = e
                    while (failed != null) {
                        errors++
                        failures += when (val c = failed.cause) {
                            is SmbUnavailableException -> c.failure
                            is SmbSetupException -> c.failure
                            else -> SmbErrors.classify(failed)
                        }
                        val delay = retryDelay(failed, errors)
                        if (delay == C.TIME_UNSET) throw AssertionError("the playback failed after ${failures}", failed)
                        Thread.sleep(delay)
                        runCatching { ds.close() }
                        ds = factory.createDataSource()
                        failed = try {
                            ds.open(DataSpec.Builder().setUri(uri).setPosition(out.size().toLong()).build())
                            null
                        } catch (again: IOException) {
                            again
                        }
                    }
                    continue
                }
                if (n == C.RESULT_END_OF_INPUT) break
                out.write(buf, 0, n)
                assertTrue("still not playing 10 s later", System.nanoTime() - t0 < 10_000_000_000L)
            }
            ds.close()
        } finally {
            link.close()
        }
        assertTrue("the drop was felt", failures.isNotEmpty())
        assertTrue("names were asked for while the network was down", lookupsWhileDown.get() > 0)
        assertTrue("never 找不到这台主机: $failures", SmbFailure.HOST_NOT_FOUND !in failures)
        assertTrue(java.util.Arrays.equals(content, out.toByteArray()))
    }

    /** A name that has never resolved is a typo: the first open fails the playback, at once. */
    @Test
    fun aNameThatNeverResolvedFailsOnTheFirstAttempt() {
        val resolver = SmbHostResolver(mdns = { null }, dns = { throw java.net.UnknownHostException(it) })
        val pool = SmbClientPool(connectTimeoutMs = 2_000, requestTimeoutMs = 4_000, resolver = resolver).also { pools += it }
        val cfg = TEST_CFG.copy(host = "nas-typo.local", port = 445)
        val t0 = System.nanoTime()
        val e = try {
            SmbDataSource.Factory({ cfg }, SmbjFileOpener(pool)).createDataSource().open(DataSpec(Uri.parse(cfg.urlFor(path))))
            fail("nothing to connect to")
            return
        } catch (e: IOException) {
            e
        }
        assertTrue(System.nanoTime() - t0 < 1_000_000_000L)
        assertEquals(C.TIME_UNSET, retryDelay(e))
        assertEquals(SmbFailure.HOST_NOT_FOUND, ((e as DataSourceException).cause as SmbUnavailableException).failure)
    }
}
