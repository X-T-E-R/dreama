package com.limelight.local.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.share.PipeShare
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.EnumSet

/**
 * Lists the disk shares a server offers: DCE/RPC `NetrShareEnum` (level 1) from MS-SRVS over
 * the `\PIPE\srvsvc` named pipe on `IPC$`. smbj has no share enumeration and the rpc add-on
 * pulls Guava and two Apache Commons jars, so this is the ~200 lines it takes by hand.
 *
 * Servers may refuse (anonymous access off, `restrict anonymous`, RPC disabled); callers then
 * let the user type the share name.
 */
object SmbShareEnum {

    data class ShareInfo(val name: String, val type: Long, val remark: String)

    /** Disk shares only: no IPC$/printers/devices, no hidden `$` admin shares. */
    fun isBrowsableDisk(s: ShareInfo): Boolean =
        (s.type and 0x0FFFFFFFL) == STYPE_DISKTREE && (s.type and STYPE_SPECIAL) == 0L && !s.name.endsWith("$")

    /** Opens `IPC$` on an authenticated session of [pool] for [cfg] and enumerates. */
    fun list(cfg: SmbServerConfig, pool: SmbClientPool): List<ShareInfo> {
        // IPC$ is not a disk share, so this uses a short-lived session outside the pool
        val bare = pool.openBareSession(cfg)
        try {
            val share = bare.session.connectShare("IPC$") as? PipeShare
                ?: throw SmbException(SmbFailure.PROTOCOL, "smb: IPC$ is not a pipe share")
            try {
                val pipe = share.open(
                    "srvsvc",
                    SMB2ImpersonationLevel.Impersonation,
                    EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_WRITE_DATA, AccessMask.FILE_READ_ATTRIBUTES),
                    null,
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
                    SMB2CreateDisposition.FILE_OPEN,
                    null,
                )
                try {
                    val bindAck = pipe.transact(bindPdu(callId = 1))
                    checkBindAck(bindAck)
                    var response = pipe.transact(requestPdu(callId = 2, opnum = OPNUM_NETR_SHARE_ENUM, stub = shareEnumStub(cfg.host)))
                    val stub = StubAssembler()
                    while (true) {
                        val frag = parseResponseFragment(response)
                        stub.add(frag.stub)
                        if (frag.last) break
                        val next = ByteArray(MAX_FRAG)
                        val n = pipe.read(next)
                        if (n <= 0) throw IOException("srvsvc: truncated response")
                        response = next.copyOf(n)
                    }
                    return parseShareEnumResponse(stub.bytes())
                } finally {
                    runCatching { pipe.close() }
                }
            } finally {
                runCatching { share.close() }
            }
        } catch (t: Throwable) {
            if (t is Error) throw t
            throw SmbErrors.toIOException(t, cfg.guest, "smb share enum")
        } finally {
            bare.close()
        }
    }

    // ---- DCE/RPC framing (C706 ch. 12), little-endian NDR ----

    private const val PTYPE_REQUEST = 0
    private const val PTYPE_RESPONSE = 2
    private const val PTYPE_FAULT = 3
    private const val PTYPE_BIND = 11
    private const val PTYPE_BIND_ACK = 12
    private const val PTYPE_BIND_NAK = 13
    private const val PFC_FIRST_FRAG = 0x01
    private const val PFC_LAST_FRAG = 0x02
    /** Bounds on a reassembled NetrShareEnum answer (thousands of shares fit in far less). */
    internal const val MAX_STUB_BYTES = 1024 * 1024
    internal const val MAX_FRAGMENTS = 256
    private const val MAX_FRAG = 4280
    internal const val OPNUM_NETR_SHARE_ENUM = 15

    private const val STYPE_DISKTREE = 0L
    private const val STYPE_SPECIAL = 0x80000000L

    private val SRVSVC_UUID = uuidBytes("4b324fc8-1670-01d3-1278-5a47bf6ee188")
    private val NDR_UUID = uuidBytes("8a885d04-1ceb-11c9-9fe8-08002b104860")

    internal fun bindPdu(callId: Int): ByteArray {
        val b = le(72)
        header(b, PTYPE_BIND, 72, callId)
        b.putShort(MAX_FRAG.toShort()).putShort(MAX_FRAG.toShort()).putInt(0) // max xmit/recv frag, assoc group
        b.put(1).put(0).putShort(0)                                            // one context
        b.putShort(0).put(1).put(0)                                            // context id 0, one transfer syntax
        b.put(SRVSVC_UUID).putShort(3).putShort(0)                             // srvsvc v3.0
        b.put(NDR_UUID).putInt(2)                                              // NDR v2
        return b.array()
    }

    internal fun requestPdu(callId: Int, opnum: Int, stub: ByteArray): ByteArray {
        val len = 24 + stub.size
        val b = le(len)
        header(b, PTYPE_REQUEST, len, callId)
        b.putInt(stub.size).putShort(0).putShort(opnum.toShort())
        b.put(stub)
        return b.array()
    }

    internal fun checkBindAck(pdu: ByteArray) {
        if (pdu.size < 16) throw IOException("srvsvc: short bind reply")
        when (pdu[2].toInt()) {
            PTYPE_BIND_ACK -> Unit
            PTYPE_BIND_NAK -> throw IOException("srvsvc: bind refused")
            else -> throw IOException("srvsvc: unexpected bind reply type ${pdu[2]}")
        }
    }

    internal class Fragment(val stub: ByteArray, val last: Boolean)

    internal fun parseResponseFragment(pdu: ByteArray): Fragment {
        if (pdu.size < 24) throw IOException("srvsvc: short response")
        val b = ByteBuffer.wrap(pdu).order(ByteOrder.LITTLE_ENDIAN)
        val type = pdu[2].toInt()
        val flags = pdu[3].toInt()
        val fragLen = b.getShort(8).toInt() and 0xFFFF
        val authLen = b.getShort(10).toInt() and 0xFFFF
        if (type == PTYPE_FAULT) {
            throw IOException("srvsvc: rpc fault 0x" + Integer.toHexString(b.getInt(24)))
        }
        if (type != PTYPE_RESPONSE) throw IOException("srvsvc: unexpected pdu type $type")
        val stubEnd = minOf(pdu.size, fragLen) - (if (authLen > 0) authLen + 8 else 0)
        if (stubEnd < 24) throw IOException("srvsvc: bad fragment length")
        return Fragment(pdu.copyOfRange(24, stubEnd), (flags and PFC_LAST_FRAG) != 0)
    }

    /** NetrShareEnum request: ServerName, InfoStruct{Level=1, empty container}, PreferedMaximumLength, ResumeHandle. */
    internal fun shareEnumStub(host: String): ByteArray {
        val w = NdrWriter()
        w.uniqueString("\\\\" + host)
        w.u32(1)           // InfoStruct.Level
        w.u32(1)           // union discriminant
        w.u32(0x00020004)  // referent: SHARE_INFO_1_CONTAINER*
        w.u32(0)           // EntriesRead
        w.u32(0)           // Buffer = NULL
        w.u32(0xFFFFFFFFL) // PreferedMaximumLength: everything
        w.u32(0x00020008)  // referent: ResumeHandle*
        w.u32(0)           // *ResumeHandle
        return w.bytes()
    }

    /** Parses the NetrShareEnum response stub; throws when WindowsError is not 0. */
    internal fun parseShareEnumResponse(stub: ByteArray): List<ShareInfo> {
        val r = NdrReader(stub)
        val level = r.u32()
        r.u32() // discriminant
        if (level != 1L) throw IOException("srvsvc: unexpected level $level")
        val containerPtr = r.u32()
        val out = ArrayList<ShareInfo>()
        if (containerPtr != 0L) {
            val entries = r.u32().toInt()
            val bufferPtr = r.u32()
            if (bufferPtr != 0L && entries > 0) {
                val max = r.u32().toInt()
                if (max < entries || entries > 10_000) throw IOException("srvsvc: bad entry count")
                val raw = ArrayList<Triple<Long, Long, Long>>(entries)
                repeat(entries) { raw += Triple(r.u32(), r.u32(), r.u32()) } // netname ptr, type, remark ptr
                for ((namePtr, type, remarkPtr) in raw) {
                    val name = if (namePtr != 0L) r.conformantString() else ""
                    val remark = if (remarkPtr != 0L) r.conformantString() else ""
                    out += ShareInfo(name, type, remark)
                }
            }
        }
        r.u32() // TotalEntries
        if (r.u32() != 0L) r.u32() // ResumeHandle pointer and value
        val status = r.u32()
        if (status != 0L) throw IOException("srvsvc: NetrShareEnum error 0x" + java.lang.Long.toHexString(status))
        return out
    }

    private fun header(b: ByteBuffer, type: Int, len: Int, callId: Int) {
        b.put(5).put(0).put(type.toByte()).put((PFC_FIRST_FRAG or PFC_LAST_FRAG).toByte())
        b.put(0x10).put(0).put(0).put(0) // data representation: little-endian, ASCII, IEEE
        b.putShort(len.toShort()).putShort(0).putInt(callId)
    }

    private fun le(n: Int): ByteBuffer = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

    /** UUID in DCE wire order: the first three fields little-endian, the rest as written. */
    internal fun uuidBytes(s: String): ByteArray {
        val hex = s.replace("-", "")
        val raw = ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        return byteArrayOf(
            raw[3], raw[2], raw[1], raw[0], raw[5], raw[4], raw[7], raw[6],
            raw[8], raw[9], raw[10], raw[11], raw[12], raw[13], raw[14], raw[15],
        )
    }

    internal class NdrWriter {
        private val out = ByteArrayOutputStream()

        fun u32(v: Long) {
            align4()
            for (i in 0 until 4) out.write(((v ushr (8 * i)) and 0xFF).toInt())
        }

        fun u32(v: Int) = u32(v.toLong() and 0xFFFFFFFFL)

        fun uniqueString(s: String) {
            u32(0x00020000)
            conformantString(s)
        }

        fun conformantString(s: String) {
            val chars = s + "\u0000"
            u32(chars.length)
            u32(0)
            u32(chars.length)
            out.write(chars.toByteArray(Charsets.UTF_16LE))
            align4()
        }

        fun align4() {
            while (out.size() % 4 != 0) out.write(0)
        }

        fun bytes(): ByteArray = out.toByteArray()
    }

    /**
     * Joins response fragments, within bounds: a share list is a few KiB, so a server that keeps
     * sending fragments (or a huge one) ends the listing instead of filling the memory.
     */
    internal class StubAssembler(
        private val maxBytes: Int = MAX_STUB_BYTES,
        private val maxFragments: Int = MAX_FRAGMENTS,
    ) {
        private val out = ByteArrayOutputStream()
        private var fragments = 0

        fun add(stub: ByteArray) {
            if (++fragments > maxFragments) throw IOException("srvsvc: too many fragments")
            if (stub.size > maxBytes - out.size()) throw IOException("srvsvc: response too large")
            out.write(stub)
        }

        fun bytes(): ByteArray = out.toByteArray()
    }

    internal class NdrReader(private val b: ByteArray) {
        private var pos = 0

        fun u32(): Long {
            align4()
            if (pos + 4 > b.size) throw IOException("srvsvc: truncated stub")
            var v = 0L
            for (i in 0 until 4) v = v or ((b[pos + i].toLong() and 0xFF) shl (8 * i))
            pos += 4
            return v
        }

        fun conformantString(): String {
            u32() // max count
            u32() // offset
            val actual = u32()
            // Long arithmetic: a count near 2^31 must not wrap round into a "fits" answer
            if (actual > (b.size - pos).toLong() / 2) throw IOException("srvsvc: bad string")
            val bytes = actual.toInt() * 2
            val s = String(b, pos, bytes, Charsets.UTF_16LE)
            pos += bytes
            return s.trimEnd('\u0000')
        }

        private fun align4() {
            while (pos % 4 != 0) pos++
        }
    }
}
