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
}
