package com.limelight.local.smb

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections

/**
 * The add-source validation against tiny localhost servers that misbehave the way real ones
 * do: an SMB1-only box, a host with nothing listening, and one that accepts and never answers.
 * No real SMB server is involved.
 */
class SmbConnectorFakeServerTest {

    private enum class Mode { SMB1_ONLY, SILENT }

    private val sockets = Collections.synchronizedList(ArrayList<Socket>())
    private val seen = Collections.synchronizedList(ArrayList<String>())
    private var server: ServerSocket? = null

    private fun start(mode: Mode): Int {
        val ss = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        server = ss
        Thread({
            while (!ss.isClosed) {
                val s = runCatching { ss.accept() }.getOrNull() ?: break
                sockets += s
                Thread({ serve(s, mode) }, "fake-smb-conn").apply { isDaemon = true }.start()
            }
        }, "fake-smb-accept").apply { isDaemon = true }.start()
        return ss.localPort
    }

    private fun serve(s: Socket, mode: Mode) {
        try {
            val input = DataInputStream(s.getInputStream())
            val nb = ByteArray(4)
            input.readFully(nb)
            val len = ((nb[1].toInt() and 0xFF) shl 16) or ((nb[2].toInt() and 0xFF) shl 8) or (nb[3].toInt() and 0xFF)
            val body = ByteArray(len)
            input.readFully(body)
            val proto = when {
                body[0] == 0xFE.toByte() && body[1] == 'S'.code.toByte() -> "SMB2"
                body[0] == 0xFF.toByte() && body[1] == 'S'.code.toByte() -> "SMB1"
                else -> "?"
            }
            seen += proto
            when (mode) {
                Mode.SILENT -> Thread.sleep(30_000)
                Mode.SMB1_ONLY -> if (proto == "SMB2") {
                    // An SMB1-only server does not understand SMB2 and hangs up
                    s.close()
                } else {
                    s.getOutputStream().write(smb1NegotiateReply())
                    s.getOutputStream().flush()
                    Thread.sleep(2_000)
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { s.close() }
        }
    }

    /** SMB_COM_NEGOTIATE reply: no offered dialect accepted (an SMB1-only server's answer to "SMB 2.???"). */
    private fun smb1NegotiateReply(): ByteArray {
        val smb = byteArrayOf(
            0xFF.toByte(), 'S'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte(),
            0x72,                                   // SMB_COM_NEGOTIATE
            0, 0, 0, 0,                             // status
            0x98.toByte(),                          // flags: reply
            0x01, 0xC8.toByte(),                    // flags2
            0, 0,                                   // PID high
            0, 0, 0, 0, 0, 0, 0, 0,                 // security features
            0, 0,                                   // reserved
            0, 0,                                   // TID
            0xFE.toByte(), 0xFF.toByte(),           // PID low
            0, 0,                                   // UID
            0, 0,                                   // MID
            1,                                      // word count
            0xFF.toByte(), 0xFF.toByte(),           // dialect index: none
            0, 0,                                   // byte count
        )
        return byteArrayOf(0, 0, 0, smb.size.toByte()) + smb
    }

    private fun cfg(port: Int) = SmbServerConfig(
        id = "smb-fake", name = "Fake", host = "127.0.0.1", port = port, share = "media",
        user = "alice", password = "not-a-real-secret",
    )

    private fun failureOf(block: () -> Unit): SmbFailure {
        try {
            block()
        } catch (e: SmbException) {
            return e.failure
        }
        fail("expected an SmbException")
        throw AssertionError()
    }

    @After
    fun tearDown() {
        runCatching { server?.close() }
        synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
    }

    @Test
    fun anSmb1OnlyServerIsNamedAsSuch() {
        val port = start(Mode.SMB1_ONLY)
        val pool = SmbClientPool(connectTimeoutMs = 2_000, requestTimeoutMs = 4_000)
        try {
            val t0 = System.nanoTime()
            assertEquals(SmbFailure.SMB1_ONLY, failureOf { SmbConnector.validate(cfg(port), pool) })
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue("answered in ${ms}ms", ms < 10_000)
            // First a plain SMB2 negotiate, then the SMB1-wrapped probe that tells the two apart
            assertEquals(listOf("SMB2", "SMB1"), seen.toList())
            // Share listing on the same server says the same, not "share not found"
            seen.clear()
            assertEquals(SmbFailure.SMB1_ONLY, failureOf { SmbConnector.listShares(cfg(port), pool) })
        } finally {
            pool.closeAll()
        }
    }

    @Test
    fun nothingListeningIsHostUnreachableAndQuick() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val pool = SmbClientPool(connectTimeoutMs = 2_000, requestTimeoutMs = 4_000)
        try {
            val t0 = System.nanoTime()
            assertEquals(SmbFailure.HOST_UNREACHABLE, failureOf { SmbConnector.validate(cfg(port), pool) })
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 3_000)
        } finally {
            pool.closeAll()
        }
    }

    @Test
    fun aServerThatNeverAnswersTimesOutInsteadOfHanging() {
        val port = start(Mode.SILENT)
        val pool = SmbClientPool(connectTimeoutMs = 2_000, requestTimeoutMs = 1_500)
        try {
            val t0 = System.nanoTime()
            val failure = failureOf { SmbConnector.validate(cfg(port), pool) }
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertEquals(SmbFailure.TIMEOUT, failure)
            assertTrue("gave up after ${ms}ms", ms < 8_000)
        } finally {
            pool.closeAll()
        }
    }
}
