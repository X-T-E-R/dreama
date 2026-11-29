package com.limelight.local.smb

import com.hierynomus.mssmb.SMB1NotSupportedException
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.common.SMBRuntimeException
import com.limelight.local.media.ItemNotFoundException
import com.limelight.local.media.SourceNeedsSetupException
import com.limelight.local.media.SourceUnavailableException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException

class SmbErrorsTest {

    private fun api(status: Long, cmd: SMB2MessageCommandCode = SMB2MessageCommandCode.SMB2_CREATE) =
        SMBApiException(status, cmd, "fake", null)

    @Test
    fun aFileInUseIsWorthAnotherTryNotASettingsCheck() {
        // A download still writing the file opens it without sharing; that ends on its own
        val e = SmbErrors.toSourceException(api(0xC0000043L), itemId = "/a.mkv", host = "nas.local", share = "影视")
        assertTrue(e is SmbUnavailableException)
        assertEquals(SmbFailure.FILE_IN_USE, (e as SmbUnavailableException).failure)
        assertFalse(SmbFailure.FILE_IN_USE.needsSetup)
    }

    @Test
    fun statusCodesMapToWhatTheUserCanDo() {
        val cases = mapOf(
            0xC000006DL to SmbFailure.AUTH_FAILED,        // LOGON_FAILURE
            0xC000006AL to SmbFailure.AUTH_FAILED,        // WRONG_PASSWORD
            0xC0000072L to SmbFailure.AUTH_FAILED,        // ACCOUNT_DISABLED
            0xC0000234L to SmbFailure.AUTH_FAILED,        // ACCOUNT_LOCKED_OUT
            0xC00000CCL to SmbFailure.SHARE_NOT_FOUND,    // BAD_NETWORK_NAME
            0xC0000022L to SmbFailure.ACCESS_DENIED,      // ACCESS_DENIED
            0xC00000CAL to SmbFailure.ACCESS_DENIED,      // NETWORK_ACCESS_DENIED
            0xC0000043L to SmbFailure.FILE_IN_USE,        // SHARING_VIOLATION
            0xC0000034L to SmbFailure.NOT_FOUND,          // OBJECT_NAME_NOT_FOUND
            0xC000003AL to SmbFailure.NOT_FOUND,          // OBJECT_PATH_NOT_FOUND
            0xC000000FL to SmbFailure.NOT_FOUND,          // NO_SUCH_FILE
            0xC0000203L to SmbFailure.SESSION_EXPIRED,    // USER_SESSION_DELETED
            0xC000035CL to SmbFailure.SESSION_EXPIRED,    // NETWORK_SESSION_EXPIRED
            0xC00000C9L to SmbFailure.SESSION_EXPIRED,    // NETWORK_NAME_DELETED
            0xC000020DL to SmbFailure.CONNECTION_LOST,    // CONNECTION_RESET
            0xC00000BEL to SmbFailure.HOST_UNREACHABLE,   // BAD_NETWORK_PATH
            0xC00000B5L to SmbFailure.TIMEOUT,            // IO_TIMEOUT
            0xC0000001L to SmbFailure.PROTOCOL,           // UNSUCCESSFUL
        )
        for ((status, failure) in cases) {
            assertEquals("0x" + java.lang.Long.toHexString(status), failure, SmbErrors.classifyStatus(status))
        }
        // A sign-extended int status (as some APIs hand it over) classifies the same
        assertEquals(SmbFailure.AUTH_FAILED, SmbErrors.classifyStatus(0xC000006DL.toInt().toLong()))
        // A refused guest login is its own failure
        assertEquals(SmbFailure.GUEST_REJECTED, SmbErrors.classifyStatus(0xC000006DL, guest = true))
        assertEquals(SmbFailure.SHARE_NOT_FOUND, SmbErrors.classifyStatus(0xC00000CCL, guest = true))
    }

    @Test
    fun classifyLooksThroughSmbjWrappers() {
        val wrapped = SMBRuntimeException(TransportException(ExecutionException(api(0xC00000CCL))))
        assertEquals(SmbFailure.SHARE_NOT_FOUND, SmbErrors.classify(wrapped))
        assertEquals(SmbFailure.SMB1_ONLY, SmbErrors.classify(TransportException(SMB1NotSupportedException())))
        assertEquals(SmbFailure.HOST_UNREACHABLE, SmbErrors.classify(TransportException(ConnectException("refused"))))
        // A name nothing resolves is its own failure (找不到这台主机), not "unreachable"
        assertEquals(SmbFailure.HOST_NOT_FOUND, SmbErrors.classify(UnknownHostException("nas.local")))
        assertEquals(SmbFailure.HOST_NOT_FOUND, SmbErrors.classify(TransportException(UnknownHostException("nas"))))
        assertEquals(SmbFailure.HOST_UNREACHABLE, SmbErrors.classify(NoRouteToHostException()))
        // A connect timeout is "unreachable", not "timeout"
        assertEquals(
            SmbFailure.HOST_UNREACHABLE,
            SmbErrors.classify(ConnectException("connect timed out").also { it.initCause(SocketTimeoutException()) }),
        )
        assertEquals(SmbFailure.TIMEOUT, SmbErrors.classify(SMBRuntimeException(TimeoutException("Timeout expired"))))
        assertEquals(SmbFailure.TIMEOUT, SmbErrors.classify(SocketTimeoutException("read timed out")))
        assertEquals(SmbFailure.CONNECTION_LOST, SmbErrors.classify(TransportException(EOFException())))
        assertEquals(SmbFailure.CONNECTION_LOST, SmbErrors.classify(SocketException("Connection reset")))
        assertEquals(SmbFailure.CONNECTION_LOST, SmbErrors.classify(SMBRuntimeException("Connection closed")))
        assertEquals(SmbFailure.CANCELLED, SmbErrors.classify(SMBRuntimeException(InterruptedException())))
        assertEquals(SmbFailure.CANCELLED, SmbErrors.classify(InterruptedIOException()))
        assertEquals(SmbFailure.CANCELLED, SmbErrors.classify(java.util.concurrent.CancellationException()))
        // smbj's credit wait swallows the InterruptedException and keeps only this message
        assertEquals(SmbFailure.CANCELLED, SmbErrors.classify(SMBRuntimeException("Got interrupted waiting for 1 to be available. Credits available at this moment: 0")))
        assertEquals(SmbFailure.CANCELLED, SmbErrors.classify(TransportException(SMBRuntimeException("Got interrupted"))))
        assertEquals(SmbFailure.PROTOCOL, SmbErrors.classify(IllegalStateException("weird")))
        // Our own exception wins over whatever caused it
        assertEquals(SmbFailure.ACCESS_DENIED, SmbErrors.classify(SmbException(SmbFailure.ACCESS_DENIED, "x", EOFException())))
        // A cyclic cause chain terminates
        val a = IOException("a")
        val b = IOException("b", a)
        a.initCause(b)
        assertEquals(SmbFailure.PROTOCOL, SmbErrors.classify(a))
    }

    @Test
    fun toIOExceptionKeepsCancellationsAndNeverEchoesMessages() {
        val cancelled = InterruptedIOException("x")
        assertSame(cancelled, SmbErrors.toIOException(cancelled))
        assertTrue(SmbErrors.toIOException(InterruptedException()) is InterruptedIOException)
        val own = SmbException(SmbFailure.TIMEOUT, "x")
        assertSame(own, SmbErrors.toIOException(own))
        // A cancellation is an InterruptedIOException, whatever smbj threw for it
        assertTrue(SmbErrors.toIOException(SMBRuntimeException("Got interrupted waiting for 1 to be available")) is InterruptedIOException)
        assertTrue(SmbErrors.toIOException(SmbException(SmbFailure.CANCELLED, "x")) is InterruptedIOException)

        // Server and socket messages may hold paths or user names; only kinds and types are kept
        val leaky = SMBRuntimeException("open \\\\nas\\private\\alice-secret-folder failed", api(0xC0000022L))
        val e = SmbErrors.toIOException(leaky, what = "smb open") as SmbException
        assertEquals(SmbFailure.ACCESS_DENIED, e.failure)
        assertFalse(e.message!!.contains("alice"))
        assertTrue(e.message!!, e.message!!.contains("ACCESS_DENIED"))
        assertTrue(e.message!!, e.message!!.contains("0xc0000022"))
    }

    @Test
    fun sourceExceptionsFollowTheWallsVocabulary() {
        val notFound = SmbErrors.toSourceException(SmbException(SmbFailure.NOT_FOUND, "x"), itemId = "/a/b.mkv")
        assertEquals("/a/b.mkv", (notFound as ItemNotFoundException).itemId)

        for (f in listOf(SmbFailure.AUTH_FAILED, SmbFailure.GUEST_REJECTED, SmbFailure.SHARE_NOT_FOUND, SmbFailure.ACCESS_DENIED, SmbFailure.SMB1_ONLY)) {
            val e = SmbErrors.toSourceException(SmbException(f, "x"), host = "nas", share = "s")
            assertTrue(f.name, e is SmbSetupException && e is SourceNeedsSetupException)
            assertEquals(f, (e as SmbSetupException).failure)
            assertEquals("nas", e.host)
            assertEquals("s", e.share)
            assertTrue(f.needsSetup)
            assertFalse(f.reconnectable)
        }
        for (f in listOf(SmbFailure.HOST_UNREACHABLE, SmbFailure.HOST_NOT_FOUND, SmbFailure.TIMEOUT, SmbFailure.CONNECTION_LOST, SmbFailure.SESSION_EXPIRED, SmbFailure.PROTOCOL)) {
            val e = SmbErrors.toSourceException(SmbException(f, "x"), host = "nas", share = "s")
            assertTrue(f.name, e is SmbUnavailableException && e is SourceUnavailableException)
            assertEquals(f, (e as SmbUnavailableException).failure)
            assertFalse(f.needsSetup)
        }
        // NOT_FOUND without an item id (a missing subfolder root) is "unavailable", not a crash
        assertTrue(SmbErrors.toSourceException(SmbException(SmbFailure.NOT_FOUND, "x")) is SmbUnavailableException)
        assertTrue(SmbErrors.toSourceException(InterruptedIOException()) is InterruptedIOException)
        assertTrue(SmbFailure.CONNECTION_LOST.reconnectable)
        assertTrue(SmbFailure.SESSION_EXPIRED.reconnectable)
    }
}
