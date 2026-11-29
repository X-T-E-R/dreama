package com.limelight.local.smb

import com.limelight.local.smb.SmbShareEnum.NdrReader
import com.limelight.local.smb.SmbShareEnum.NdrWriter
import com.limelight.local.smb.SmbShareEnum.ShareInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The hand-written srvsvc NetrShareEnum codec, against stubs laid out as Samba and Windows send them. */
class SmbShareEnumTest {

    private data class Share(val name: String, val type: Long, val remark: String?)

    /** A level-1 NetrShareEnum response stub. */
    private fun response(shares: List<Share>, status: Long = 0, resume: Boolean = true): ByteArray {
        val w = NdrWriter()
        w.u32(1)            // level
        w.u32(1)            // union discriminant
        w.u32(0x00020000)   // container pointer
        w.u32(shares.size)  // EntriesRead
        if (shares.isEmpty()) {
            w.u32(0)        // Buffer = NULL
        } else {
            w.u32(0x00020004)
            w.u32(shares.size) // conformant array max count
            var ref = 0x00020008L
            for (s in shares) {
                w.u32(ref); ref += 4
                w.u32(s.type)
                if (s.remark != null) { w.u32(ref); ref += 4 } else w.u32(0)
            }
            for (s in shares) {
                w.conformantString(s.name)
                if (s.remark != null) w.conformantString(s.remark)
            }
        }
        w.u32(shares.size)  // TotalEntries
        if (resume) { w.u32(0x00020100); w.u32(0) } else w.u32(0)
        w.u32(status)
        return w.bytes()
    }

    private fun pdu(type: Int, stub: ByteArray, flags: Int = 0x03, authLen: Int = 0): ByteArray {
        val auth = if (authLen > 0) 8 + authLen else 0
        val len = 24 + stub.size + auth
        val b = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
        b.put(5).put(0).put(type.toByte()).put(flags.toByte())
        b.put(0x10).put(0).put(0).put(0)
        b.putShort(len.toShort()).putShort(authLen.toShort()).putInt(1)
        b.putInt(stub.size).putShort(0).put(0).put(0)
        b.put(stub)
        return b.array()
    }

    @Test
    fun parsesSharesWithUnicodeNamesAndOddPadding() {
        val shares = listOf(
            Share("IPC$", 0x80000003L, "IPC Service (Samba)"),
            Share("shares", 0, ""),
            Share("影视", 0, "家庭影院 4K"),
            Share("a", 0, null),
            Share("print$", 0, "Printer Drivers"),
            Share("HP", 1, "printer"),
        )
        val parsed = SmbShareEnum.parseShareEnumResponse(response(shares))
        assertEquals(shares.map { it.name }, parsed.map { it.name })
        assertEquals(shares.map { it.type }, parsed.map { it.type })
        assertEquals(shares.map { it.remark ?: "" }, parsed.map { it.remark })
        assertEquals(listOf("shares", "影视", "a"), parsed.filter(SmbShareEnum::isBrowsableDisk).map { it.name })
    }

    @Test
    fun anEmptyListAndNoResumeHandleParse() {
        assertEquals(emptyList<ShareInfo>(), SmbShareEnum.parseShareEnumResponse(response(emptyList())))
        assertEquals(1, SmbShareEnum.parseShareEnumResponse(response(listOf(Share("x", 0, "")), resume = false)).size)
    }

    @Test
    fun aServerErrorOrTruncatedStubIsAnIOException() {
        expectIo { SmbShareEnum.parseShareEnumResponse(response(listOf(Share("x", 0, "")), status = 5)) }
        val good = response(listOf(Share("shares", 0, "remark")))
        for (cut in listOf(0, 3, 8, 20, good.size - 4)) {
            expectIo { SmbShareEnum.parseShareEnumResponse(good.copyOf(cut)) }
        }
        // Level 2 is not what was asked for
        val w = NdrWriter()
        w.u32(2); w.u32(2); w.u32(0); w.u32(0); w.u32(0); w.u32(0)
        expectIo { SmbShareEnum.parseShareEnumResponse(w.bytes()) }
        // An absurd entry count does not allocate
        val huge = NdrWriter()
        huge.u32(1); huge.u32(1); huge.u32(0x20000); huge.u32(5_000_000); huge.u32(0x20004); huge.u32(5_000_000)
        expectIo { SmbShareEnum.parseShareEnumResponse(huge.bytes()) }
    }

    @Test
    fun browsableMeansAPlainDiskShare() {
        assertTrue(SmbShareEnum.isBrowsableDisk(ShareInfo("Media", 0, "")))
        assertFalse(SmbShareEnum.isBrowsableDisk(ShareInfo("ADMIN$", 0x80000000L, "")))
        assertFalse(SmbShareEnum.isBrowsableDisk(ShareInfo("C$", 0, "")))
        assertFalse(SmbShareEnum.isBrowsableDisk(ShareInfo("IPC$", 3, "")))
        assertFalse(SmbShareEnum.isBrowsableDisk(ShareInfo("printer", 1, "")))
        assertFalse(SmbShareEnum.isBrowsableDisk(ShareInfo("dev", 2, "")))
        // STYPE_TEMPORARY (0x40000000) is still a disk share
        assertTrue(SmbShareEnum.isBrowsableDisk(ShareInfo("tmp", 0x40000000L, "")))
    }

    @Test
    fun requestStubEncodesTheServerNameAsAUniqueString() {
        val stub = SmbShareEnum.shareEnumStub("nas")
        val r = NdrReader(stub)
        assertEquals(0x00020000L, r.u32())
        assertEquals("\\\\nas", r.conformantString())
        assertEquals(1L, r.u32())               // level
        assertEquals(1L, r.u32())               // discriminant
        assertTrue(r.u32() != 0L)               // container referent
        assertEquals(0L, r.u32())               // entries
        assertEquals(0L, r.u32())               // buffer
        assertEquals(0xFFFFFFFFL, r.u32())      // preferred max length
        assertTrue(r.u32() != 0L)               // resume handle referent
        assertEquals(0L, r.u32())
        assertEquals(stub.size % 4, 0)
        // An odd-length host is padded so the following fields stay aligned
        val r2 = NdrReader(SmbShareEnum.shareEnumStub("192.168.1.9"))
        r2.u32()
        assertEquals("\\\\192.168.1.9", r2.conformantString())
        assertEquals(1L, r2.u32())
    }

    @Test
    fun pduFramingAndUuidWireOrder() {
        val bind = SmbShareEnum.bindPdu(7)
        assertEquals(72, bind.size)
        assertEquals(5, bind[0].toInt())
        assertEquals(11, bind[2].toInt())
        val bb = ByteBuffer.wrap(bind).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(72, bb.getShort(8).toInt())
        assertEquals(7, bb.getInt(12))
        // srvsvc v3.0 in DCE wire order
        assertArrayEquals(
            byteArrayOf(0xc8.toByte(), 0x4f, 0x32, 0x4b, 0x70, 0x16, 0xd3.toByte(), 0x01,
                0x12, 0x78, 0x5a, 0x47, 0xbf.toByte(), 0x6e, 0xe1.toByte(), 0x88.toByte()),
            bind.copyOfRange(32, 48),
        )

        val stub = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val req = SmbShareEnum.requestPdu(9, 15, stub)
        val rb = ByteBuffer.wrap(req).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, req[2].toInt())
        assertEquals(32, rb.getShort(8).toInt())
        assertEquals(8, rb.getInt(16))  // alloc hint
        assertEquals(15, rb.getShort(22).toInt()) // opnum NetrShareEnum
        assertArrayEquals(stub, req.copyOfRange(24, 32))
    }

    @Test
    fun responseFragmentsBindRepliesAndFaults() {
        val stub = response(listOf(Share("x", 0, "")))
        val frag = SmbShareEnum.parseResponseFragment(pdu(2, stub))
        assertTrue(frag.last)
        assertArrayEquals(stub, frag.stub)
        // A first fragment of several, and one with an auth trailer stripped
        assertFalse(SmbShareEnum.parseResponseFragment(pdu(2, stub, flags = 0x01)).last)
        assertArrayEquals(stub, SmbShareEnum.parseResponseFragment(pdu(2, stub, authLen = 16)).stub)

        expectIo { SmbShareEnum.parseResponseFragment(pdu(3, byteArrayOf(5, 0, 0, 0))) } // fault: access denied
        expectIo { SmbShareEnum.parseResponseFragment(pdu(12, ByteArray(0))) }
        expectIo { SmbShareEnum.parseResponseFragment(ByteArray(10)) }

        SmbShareEnum.checkBindAck(pdu(12, ByteArray(8)))
        expectIo { SmbShareEnum.checkBindAck(pdu(13, ByteArray(8))) }
        expectIo { SmbShareEnum.checkBindAck(ByteArray(4)) }
    }

    @Test
    fun aStringLengthThatWouldWrapAroundIsRejected() {
        // actual count * 2 overflows an Int to a small number: it must not "fit"
        for (actual in listOf(0x80000001L, 0x7FFFFFFFL, 0xFFFFFFFFL, 1_000L)) {
            val w = NdrWriter()
            w.u32(actual); w.u32(0); w.u32(actual)
            w.u32(0x00410041) // "AA", far shorter than any count above
            expectIo { NdrReader(w.bytes()).conformantString() }
        }
        val ok = NdrWriter().apply { conformantString("影视") }
        assertEquals("影视", NdrReader(ok.bytes()).conformantString())
    }

    @Test
    fun reassemblyStopsAtTheFragmentAndSizeBounds() {
        val many = SmbShareEnum.StubAssembler(maxBytes = 1_000, maxFragments = 4)
        repeat(4) { many.add(ByteArray(10) { i -> i.toByte() }) }
        assertEquals(40, many.bytes().size)
        expectIo { many.add(ByteArray(0)) }

        val big = SmbShareEnum.StubAssembler(maxBytes = 1_000, maxFragments = 100)
        big.add(ByteArray(600))
        big.add(ByteArray(400)) // exactly the bound
        assertEquals(1_000, big.bytes().size)
        expectIo { big.add(ByteArray(1)) }
        expectIo { SmbShareEnum.StubAssembler(maxBytes = 1_000).add(ByteArray(1_001)) }

        // The defaults hold a real answer many times over, not an endless one
        val real = response(List(500) { Share("share-$it", 0, "remark $it") })
        val d = SmbShareEnum.StubAssembler()
        real.toList().chunked(4_256).forEach { d.add(it.toByteArray()) }
        assertEquals(500, SmbShareEnum.parseShareEnumResponse(d.bytes()).size)
        val endless = SmbShareEnum.StubAssembler()
        expectIo { repeat(SmbShareEnum.MAX_FRAGMENTS + 1) { endless.add(ByteArray(16)) } }
        val huge = SmbShareEnum.StubAssembler()
        expectIo { repeat(SmbShareEnum.MAX_STUB_BYTES / 64_000 + 1) { huge.add(ByteArray(64_000)) } }
    }

    private fun expectIo(block: () -> Unit) {
        try {
            block()
            fail("expected an IOException")
        } catch (e: IOException) {
            // expected
        }
    }
}
