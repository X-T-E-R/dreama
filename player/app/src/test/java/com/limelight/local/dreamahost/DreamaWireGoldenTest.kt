package com.limelight.local.dreamahost

import com.limelight.local.dreamahost.DreamaTestSupport.bytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Every test vector in docs/specs/dreama-host-protocol.md ("测试向量"), byte for byte. */
class DreamaWireGoldenTest {

    @Test
    fun helloVector() {
        val expected = bytes("00 00 00 15 01 44 52 4d 48 00 01 00 01 00 00 00 a7 00 06 50 49 43 4f 20 34")
        val msg = ControlMessage.Hello(1, 1, 0xa7, "PICO 4")
        assertArrayEquals(expected, ControlCodec.frame(msg))
        val decoded = ControlFrameDecoder().feed(expected).single()
        assertEquals(msg, decoded)
    }

    @Test
    fun pingPongVectorsAndClockMath() {
        val ping = bytes("00 00 00 0d 20 00 00 00 03 00 00 00 01 2a 05 f2 00")
        val pong = bytes("00 00 00 1d 21 00 00 00 03 00 00 00 01 2a 05 f2 00 00 00 00 02 18 74 ea 90 00 00 00 02 18 76 71 30")
        assertArrayEquals(ping, ControlCodec.frame(ControlMessage.Ping(3, 5_000_000_000L)))
        assertArrayEquals(pong, ControlCodec.frame(ControlMessage.Pong(3, 5_000_000_000L, 9_000_250_000L, 9_000_350_000L)))
        // The media channel carries the same payloads.
        assertArrayEquals(ping.copyOfRange(5, ping.size), UdpPingCodec.encodePing(3, 5_000_000_000L))
        assertArrayEquals(pong.copyOfRange(5, pong.size),
            UdpPingCodec.encodePong(3, 5_000_000_000L, 9_000_250_000L, 9_000_350_000L))

        val p = ControlFrameDecoder().feed(pong).single() as ControlMessage.Pong
        val sample = ClockSync.compute(p.t0, p.t1, p.t2, 5_002_100_000L)!!
        assertEquals(2_000_000L, sample.rttNs)
        assertEquals(3_999_250_000L, sample.offsetNs)

        val sync = ClockSync()
        val id = sync.newPing(5_000_000_000L)
        assertEquals(true, sync.onPong(id, p.t0, p.t1, p.t2, 5_002_100_000L))
        assertEquals(3_999_250_000L, sync.offsetNs)
        assertEquals(2_000_000L, sync.minRttNs)
    }

    @Test
    fun audioDatagramVector() {
        val key = ByteArray(32) { it.toByte() }
        val header = bytes("01 03 00 00 01 02 03 04 00 00 00 00 00 00 00 05")
        val plain = bytes("00 00 00 09 00 00 00 00 3b 9a ca 00 01 e0 4f 50 55 53")
        val cipher = bytes("be 86 6d 1c 6e a6 95 6e d8 ea 43 e3 22 ef 3e ba 2c c4")
        val tag = bytes("04 44 88 c6 8c ba 1d e7 fd db 3c 10 59 11 6b be")
        val datagram = header + cipher + tag

        assertArrayEquals(plain, AudioPayload(9, 1_000_000_000L, 480, "OPUS".toByteArray()).encode())

        // Mac → headset is direction 1; sealing reproduces the vector exactly.
        val sealed = MediaSealer(key, 0x01020304L, DreamaProtocol.DIRECTION_HOST_TO_HEADSET)
            .sealWithCounter(MediaType.AUDIO, plain, 5)
        assertArrayEquals(datagram, sealed)

        val opener = MediaOpener(key, 0x01020304L, DreamaProtocol.DIRECTION_HOST_TO_HEADSET)
        val packet = opener.open(datagram, 0, datagram.size)
        assertNotNull(packet)
        assertEquals(MediaType.AUDIO, packet!!.type)
        assertEquals(5L, packet.counter)
        assertArrayEquals(plain, packet.payload)
        val audio = AudioPayload.decode(packet.payload)
        assertEquals(9L, audio.streamSeq)
        assertEquals(1_000_000_000L, audio.captureTimeNs)
        assertEquals(480, audio.samples)
        assertArrayEquals("OPUS".toByteArray(), audio.data)

        // The same bytes do not open as headset → Mac traffic (direction 2 nonce).
        val wrongDirection = MediaOpener(key, 0x01020304L, DreamaProtocol.DIRECTION_HEADSET_TO_HOST)
        assertNull(wrongDirection.open(datagram, 0, datagram.size))
        assertEquals(MediaDrop.AUTH_FAILED, wrongDirection.lastDrop)
    }

    @Test
    fun pairingCommitmentVectors() {
        val fpC = ByteArray(32) { 0x11 }
        val fpH = ByteArray(32) { 0x22 }
        val na = ByteArray(16) { 0x33 }
        val nb = ByteArray(16) { 0x44 }
        val pin = PairingCommitments.parsePin("123456")!!
        assertEquals(123456, pin)
        assertEquals(0, PairingCommitments.bit(pin, 0))
        assertEquals(1, PairingCommitments.bit(pin, 6))
        assertArrayEquals(
            bytes("90 98 97 f3 59 32 cb e1 56 77 31 fe 46 f4 92 a6 5d 59 41 6a 8f 12 06 6e 86 1b 45 b0 39 71 86 0e"),
            PairingCommitments.headset(na, fpC, fpH, 0, PairingCommitments.bit(pin, 0)),
        )
        assertArrayEquals(
            bytes("f2 31 99 15 e7 3e a3 31 e3 da 43 ee 29 15 5a 45 3c 06 c3 41 e3 87 6c 5a e4 f6 d0 32 51 84 d5 57"),
            PairingCommitments.host(nb, fpC, fpH, 0, PairingCommitments.bit(pin, 0)),
        )
        assertArrayEquals(
            bytes("97 22 eb 33 29 5a c0 d8 28 d3 cb 1e c0 c0 db 8a 14 a0 ee 53 02 87 cc 1e 7e be 85 45 a7 8a 91 f9"),
            PairingCommitments.headset(na, fpC, fpH, 6, PairingCommitments.bit(pin, 6)),
        )
    }

    @Test
    fun depthVectors() {
        val q = bytes("00 0a 14 1e 05 0f 19 23 ff 00 80 40")
        val up = bytes("00 0a 0a 0a 05 05 05 05 fa f1 67 1d")
        val deflate = bytes("63 e0 e2 e2 62 05 82 5f 1f d3 65 01")
        assertArrayEquals(up, DepthCodec.filterUp(q, 4, 3))
        assertArrayEquals(deflate, DreamaTestSupport.deflateRaw(up, 6))
        val inflated = DepthCodec.inflateExact(deflate, 0, deflate.size, 12)
        assertArrayEquals(up, inflated)
        DepthCodec.unfilterUp(inflated, 4, 3)
        assertArrayEquals(q, inflated)

        val data = bytes("00 04 00 03 00 00 01 00 3e 80 00 00 40 20 00 00 00 dd 00 00") + deflate
        val header = DepthDataHeader(4, 3, 0, 0, 1, 0, 0.25f, 2.5f, 221).encode()
        assertArrayEquals(data.copyOfRange(0, 20), header)
        val frame = DepthCodec.decode(77, data)
        assertEquals(77L, frame.frameId)
        assertEquals(4, frame.width)
        assertEquals(3, frame.height)
        assertEquals(0, frame.kind)
        assertEquals(0.25f, frame.lo)
        assertEquals(2.5f, frame.hi)
        assertEquals(221, frame.modelMs10)
        assertArrayEquals(q, frame.q)
        assertEquals(2.5f, frame.value(8), 1e-6f) // q = 255 → hi
        assertEquals(0.25f, frame.value(0), 0f)
    }
}
