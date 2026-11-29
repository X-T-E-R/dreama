package com.limelight.local.smb

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * A localhost SMB2 server just real enough for smbj to negotiate, log in over NTLM (or be
 * refused) and connect a tree, so the pool's own behaviour can be tested without a NAS:
 * how many logins it attempts, the READ size it settles on, how it closes. Past TREE_CONNECT
 * only the [files] are served (CREATE, the size query, READ, CLOSE), read-only; a CREATE for
 * any other path, and anything else, is never answered, as from a server that hangs.
 *
 * The NTLM exchange is not checked: any account gets in unless [rejectLogins] is set, in which
 * case every SESSION_SETUP is answered STATUS_LOGON_FAILURE straight away.
 */
internal class FakeSmb2Server(
    /** 0x0202 (no multi-credit) or 0x0210 (SMB 2.1). */
    private val dialect: Int = 0x0202,
    /** Offer LARGE_MTU, i.e. multi-credit (only meaningful from SMB 2.1 on). */
    private val largeMtu: Boolean = false,
    private val maxReadSize: Int = 8 * 1024 * 1024,
    @Volatile var rejectLogins: Boolean = false,
    /** Share paths (`/`-separated, as the app names them) and their bytes. */
    private val files: Map<String, ByteArray> = emptyMap(),
) : Closeable {
    private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
    private val sockets = Collections.synchronizedList(ArrayList<Socket>())

    val port: Int get() = server.localPort

    /** TCP connections accepted. */
    val connections = AtomicInteger()
    /** SESSION_SETUP requests seen (each NTLM login is two when accepted, one when refused). */
    val sessionSetups = AtomicInteger()
    /** Logins refused with STATUS_LOGON_FAILURE. */
    val refusedLogins = AtomicInteger()
    val logoffs = AtomicInteger()

    /** The Capabilities the client last sent in its NEGOTIATE request. */
    @Volatile var clientCapabilities: Int = -1

    /** CREATEs answered, i.e. files opened. */
    val creates = AtomicInteger()
    /** CREATEs that arrived, counted before any [createDelayMs]. */
    val createsReceived = AtomicInteger()
    /** How long a CREATE's answer is held back: the file is open on the server meanwhile. */
    @Volatile var createDelayMs: Long = 0
    /** Every READ answered: offset and length asked for, in arrival order. */
    val reads: MutableList<Pair<Long, Int>> = Collections.synchronizedList(ArrayList())
    private val open = java.util.concurrent.ConcurrentHashMap<Long, ByteArray>()
    /** Files opened and not closed yet. */
    val openFiles: Int get() = open.size
    private val nextFileId = java.util.concurrent.atomic.AtomicLong(0x100)

    /** When set, nothing more is answered (the host went away but its sockets stay open). */
    @Volatile var silent: Boolean = false

    init {
        Thread({
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                sockets += s
                connections.incrementAndGet()
                Thread({ serve(s) }, "fake-smb2-conn").apply { isDaemon = true }.start()
            }
        }, "fake-smb2-accept").apply { isDaemon = true }.start()
    }

    override fun close() {
        runCatching { server.close() }
        synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
    }

    private fun serve(s: Socket) {
        try {
            val input = DataInputStream(s.getInputStream())
            val out = s.getOutputStream()
            var nextSession = 0x1000L
            while (true) {
                val nb = ByteArray(4)
                input.readFully(nb)
                val len = ((nb[1].toInt() and 0xFF) shl 16) or ((nb[2].toInt() and 0xFF) shl 8) or (nb[3].toInt() and 0xFF)
                val msg = ByteArray(len)
                input.readFully(msg)
                if (silent) continue
                val req = ByteBuffer.wrap(msg).order(ByteOrder.LITTLE_ENDIAN)
                if (req.getInt(0) != SMB2_MAGIC) continue
                val command = req.getShort(12).toInt() and 0xFFFF
                val messageId = req.getLong(24)
                val treeId = req.getInt(36)
                var sessionId = req.getLong(40)
                val reply: Pair<Long, ByteArray> = when (command) {
                    NEGOTIATE -> {
                        clientCapabilities = req.getInt(64 + 8)
                        STATUS_SUCCESS to negotiateBody()
                    }
                    SESSION_SETUP -> {
                        sessionSetups.incrementAndGet()
                        when {
                            rejectLogins -> {
                                refusedLogins.incrementAndGet()
                                STATUS_LOGON_FAILURE to errorBody()
                            }
                            sessionId == 0L -> {
                                sessionId = nextSession++
                                STATUS_MORE_PROCESSING_REQUIRED to sessionSetupBody(negTokenTargWithChallenge())
                            }
                            else -> STATUS_SUCCESS to sessionSetupBody(ByteArray(0))
                        }
                    }
                    TREE_CONNECT -> STATUS_SUCCESS to treeConnectBody()
                    LOGOFF -> {
                        logoffs.incrementAndGet()
                        STATUS_SUCCESS to shortBody()
                    }
                    TREE_DISCONNECT -> STATUS_SUCCESS to shortBody()
                    CREATE -> {
                        val nameOffset = req.getShort(64 + 44).toInt() and 0xFFFF
                        val nameLength = req.getShort(64 + 46).toInt() and 0xFFFF
                        val name = String(msg, nameOffset, nameLength, Charsets.UTF_16LE)
                        val content = files["/" + name.replace('\\', '/')] ?: continue
                        val id = nextFileId.getAndIncrement()
                        open[id] = content
                        createsReceived.incrementAndGet()
                        if (createDelayMs > 0) Thread.sleep(createDelayMs)
                        creates.incrementAndGet()
                        STATUS_SUCCESS to createBody(id, content.size.toLong())
                    }
                    QUERY_INFO -> {
                        val content = open[req.getLong(64 + 24)] ?: continue
                        STATUS_SUCCESS to queryStandardInfoBody(content.size.toLong())
                    }
                    READ -> {
                        val length = req.getInt(64 + 4)
                        val offset = req.getLong(64 + 8)
                        val content = open[req.getLong(64 + 16)] ?: continue
                        reads += offset to length
                        if (offset >= content.size) STATUS_END_OF_FILE to errorBody()
                        else STATUS_SUCCESS to readBody(content, offset.toInt(), minOf(length.toLong(), content.size - offset).toInt())
                    }
                    CLOSE -> {
                        open.remove(req.getLong(64 + 8)) ?: continue
                        STATUS_SUCCESS to le(60) { putShort(60) }
                    }
                    else -> continue // anything else: never answered
                }
                val header = header(reply.first, command, messageId, if (command == TREE_CONNECT) 7 else treeId, sessionId)
                val packet = header + reply.second
                val framed = ByteArray(4 + packet.size)
                framed[1] = (packet.size shr 16).toByte()
                framed[2] = (packet.size shr 8).toByte()
                framed[3] = packet.size.toByte()
                System.arraycopy(packet, 0, framed, 4, packet.size)
                synchronized(out) {
                    out.write(framed)
                    out.flush()
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { s.close() }
        }
    }

    private fun le(size: Int, fill: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()

    private fun header(status: Long, command: Int, messageId: Long, treeId: Int, sessionId: Long) = le(64) {
        putInt(SMB2_MAGIC)
        putShort(64) // StructureSize
        putShort(0) // CreditCharge
        putInt(status.toInt())
        putShort(command.toShort())
        putShort(64) // CreditResponse
        putInt(1) // Flags: SERVER_TO_REDIR
        putInt(0) // NextCommand
        putLong(messageId)
        putInt(0) // Reserved (ProcessId)
        putInt(treeId)
        putLong(sessionId)
        // Signature: 16 zero bytes
    }

    private fun negotiateBody() = le(65) {
        putShort(65) // StructureSize
        putShort(1) // SecurityMode: signing enabled, not required
        putShort(dialect.toShort())
        putShort(0) // NegotiateContextCount
        put(ByteArray(16) { (it + 1).toByte() }) // ServerGuid
        putInt(if (largeMtu) CAP_LARGE_MTU else 0)
        putInt(maxReadSize) // MaxTransactSize
        putInt(maxReadSize) // MaxReadSize
        putInt(maxReadSize) // MaxWriteSize
        putLong(0) // SystemTime
        putLong(0) // ServerStartTime
        putShort(0) // SecurityBufferOffset
        putShort(0) // SecurityBufferLength: no SPNEGO hint, smbj then uses NTLM
        putInt(0) // NegotiateContextOffset
        // 1 byte of (empty) buffer
    }

    private fun sessionSetupBody(token: ByteArray): ByteArray {
        val body = le(8 + maxOf(1, token.size)) {
            putShort(9) // StructureSize
            putShort(0) // SessionFlags
            putShort(if (token.isEmpty()) 0 else 72) // SecurityBufferOffset: right after this
            putShort(token.size.toShort())
            put(token)
        }
        return body
    }

    private fun treeConnectBody() = le(16) {
        putShort(16) // StructureSize
        put(1) // ShareType: disk
        put(0)
        putInt(0) // ShareFlags
        putInt(0) // Capabilities
        putInt(0x001F01FF) // MaximalAccess
    }

    private fun shortBody() = le(4) { putShort(4) }

    private fun createBody(fileId: Long, size: Long) = le(89) {
        putShort(89) // StructureSize
        put(0) // OplockLevel
        put(0) // Flags
        putInt(1) // CreateAction: opened
        putLong(0); putLong(0); putLong(0); putLong(0) // Creation, LastAccess, LastWrite, Change
        putLong(size) // AllocationSize
        putLong(size) // EndofFile
        putInt(0x80) // FileAttributes: normal
        putInt(0) // Reserved2
        putLong(fileId) // FileId: persistent
        putLong(fileId) // and volatile
        putInt(0) // CreateContextsOffset
        putInt(0) // CreateContextsLength
    }

    /** FileStandardInformation, the one query the app's open makes. */
    private fun queryStandardInfoBody(size: Long) = le(8 + 24) {
        putShort(9) // StructureSize
        putShort((64 + 8).toShort()) // OutputBufferOffset: right after this
        putInt(24) // OutputBufferLength
        putLong(size) // AllocationSize
        putLong(size) // EndOfFile
        putInt(1) // NumberOfLinks
        put(0) // DeletePending
        put(0) // Directory
        putShort(0)
    }

    private fun readBody(content: ByteArray, offset: Int, count: Int) = le(16 + count) {
        putShort(17) // StructureSize
        put((64 + 16).toByte()) // DataOffset: right after this
        put(0)
        putInt(count) // DataLength
        putInt(0) // DataRemaining
        putInt(0) // Reserved2
        put(content, offset, count)
    }

    private fun errorBody() = le(9) {
        putShort(9) // StructureSize
        put(0) // ErrorContextCount
        put(0)
        putInt(0) // ByteCount
    }

    /** SPNEGO NegTokenTarg (accept-incomplete, NTLMSSP) around an NTLM CHALLENGE. */
    private fun negTokenTargWithChallenge(): ByteArray {
        val challenge = le(56 + 4) {
            put("NTLMSSP".toByteArray(Charsets.US_ASCII)); put(0)
            putInt(2) // CHALLENGE
            putShort(0); putShort(0); putInt(56) // TargetNameFields: none
            putInt(NTLM_FLAGS)
            put(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)) // ServerChallenge
            putLong(0) // Reserved
            putShort(4); putShort(4); putInt(56) // TargetInfoFields: just MsvAvEOL
            putLong(0) // Version (skipped: the flag is not set)
            putInt(0) // TargetInfo: MsvAvEOL
        }
        val ntlmOid = byteArrayOf(0x06, 0x0A, 0x2B, 0x06, 0x01, 0x04, 0x01, 0x82.toByte(), 0x37, 0x02, 0x02, 0x0A)
        val seq = der(0xA0, byteArrayOf(0x0A, 0x01, 0x01)) + // negResult: accept-incomplete
            der(0xA1, ntlmOid) + // supportedMech
            der(0xA2, der(0x04, challenge)) // responseToken
        return der(0xA1, der(0x30, seq))
    }

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        when {
            content.size < 0x80 -> out.write(content.size)
            content.size < 0x100 -> { out.write(0x81); out.write(content.size) }
            else -> { out.write(0x82); out.write(content.size shr 8); out.write(content.size and 0xFF) }
        }
        out.write(content)
        return out.toByteArray()
    }

    private companion object {
        const val SMB2_MAGIC = 0x424D53FE // FE 'S' 'M' 'B', little-endian
        const val NEGOTIATE = 0
        const val SESSION_SETUP = 1
        const val LOGOFF = 2
        const val TREE_CONNECT = 3
        const val TREE_DISCONNECT = 4
        const val CREATE = 5
        const val CLOSE = 6
        const val READ = 8
        const val QUERY_INFO = 16
        const val STATUS_END_OF_FILE = 0xC0000011L
        const val STATUS_SUCCESS = 0L
        const val STATUS_MORE_PROCESSING_REQUIRED = 0xC0000016L
        const val STATUS_LOGON_FAILURE = 0xC000006DL
        const val CAP_LARGE_MTU = 0x4
        // UNICODE | NTLM | EXTENDED_SESSIONSECURITY | TARGET_INFO | 128
        const val NTLM_FLAGS = 0x00000001 or 0x00000200 or 0x00080000 or 0x00800000 or 0x20000000
    }
}
