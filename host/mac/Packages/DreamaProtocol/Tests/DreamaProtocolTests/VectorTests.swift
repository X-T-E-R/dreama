import Compression
@testable import DreamaProtocol
import XCTest

func hex(_ s: String) -> Data {
    guard let d = Hex.decode(s.replacingOccurrences(of: " ", with: "").replacingOccurrences(of: "\n", with: "")) else {
        fatalError("bad hex in test")
    }
    return d
}

/// The spec's "测试向量" section, byte for byte.
final class VectorTests: XCTestCase {
    func testHelloVector() throws {
        let m = ControlMessage.hello(Hello(versionMin: 1, versionMax: 1, clientCaps: 0x0000_00a7, deviceName: "PICO 4"))
        let expected = hex("00 00 00 15 01 44 52 4d 48 00 01 00 01 00 00 00 a7 00 06 50 49 43 4f 20 34")
        XCTAssertEqual(m.encoded(), expected)
        var dec = ControlFrameDecoder()
        let frames = try dec.feed(expected)
        XCTAssertEqual(frames.count, 1)
        XCTAssertEqual(try ControlMessage.decode(frames[0]), m)
    }

    func testPingPongVectorAndClockMath() throws {
        let ping = ControlMessage.ping(PingMessage(id: 3, t0: 5_000_000_000))
        XCTAssertEqual(ping.encoded(), hex("00 00 00 0d 20 00 00 00 03 00 00 00 01 2a 05 f2 00"))
        let pong = ControlMessage.pong(PongMessage(id: 3, t0: 5_000_000_000, t1: 9_000_250_000, t2: 9_000_350_000))
        XCTAssertEqual(pong.encoded(), hex("00 00 00 1d 21 00 00 00 03 00 00 00 01 2a 05 f2 00 00 00 00 02 18 74 ea 90 00 00 00 02 18 76 71 30"))
        // The media channel payload is the same layout without the control frame header.
        XCTAssertEqual(PingMessage(id: 3, t0: 5_000_000_000).encoded(), ping.payload())
        XCTAssertEqual(try PongMessage.decode(pong.payload()), PongMessage(id: 3, t0: 5_000_000_000, t1: 9_000_250_000, t2: 9_000_350_000))

        let s = ClockSync.compute(t0: 5_000_000_000, t1: 9_000_250_000, t2: 9_000_350_000, t3: 5_002_100_000)
        XCTAssertEqual(s.rttNs, 2_000_000)
        XCTAssertEqual(s.offsetNs, 3_999_250_000)
    }

    func testMediaEncryptionVector() throws {
        let key = Data((0..<32).map { UInt8($0) })
        let cipher = try MediaCipher(key: key, sessionId: 0x0102_0304)
        let plaintext = AudioPayload(streamSeq: 9, captureTimeNs: 1_000_000_000, samples: 480, data: Data("OPUS".utf8)).encoded()
        XCTAssertEqual(plaintext, hex("00 00 00 09 00 00 00 00 3b 9a ca 00 01 e0 4f 50 55 53"))
        XCTAssertEqual(MediaCipher.nonce(direction: DreamaConstants.directionHostToClient, counter: 5),
                       hex("00 00 00 01 00 00 00 00 00 00 00 05"))
        let datagram = try cipher.seal(type: MediaType.audio, counter: 5, direction: DreamaConstants.directionHostToClient,
                                       plaintext: plaintext)
        let header = hex("01 03 00 00 01 02 03 04 00 00 00 00 00 00 00 05")
        let ct = hex("be 86 6d 1c 6e a6 95 6e d8 ea 43 e3 22 ef 3e ba 2c c4")
        let tag = hex("04 44 88 c6 8c ba 1d e7 fd db 3c 10 59 11 6b be")
        XCTAssertEqual(datagram, header + ct + tag)

        let (h, pt) = try cipher.open(datagram, direction: DreamaConstants.directionHostToClient)
        XCTAssertEqual(h, MediaHeader(type: MediaType.audio, sessionId: 0x0102_0304, counter: 5))
        XCTAssertEqual(pt, plaintext)
        XCTAssertEqual(try AudioPayload.decode(pt).data, Data("OPUS".utf8))
        // The other direction's nonce must not open it.
        XCTAssertThrowsError(try cipher.open(datagram, direction: DreamaConstants.directionClientToHost))
    }

    func testPairingCommitmentVectors() {
        let fpC = Data(repeating: 0x11, count: 32), fpH = Data(repeating: 0x22, count: 32)
        let na = Data(repeating: 0x33, count: 16), nb = Data(repeating: 0x44, count: 16)
        let pin: UInt32 = 123_456
        XCTAssertEqual(PairingPIN.bit(pin, round: 0), 0)
        XCTAssertEqual(PairingPIN.bit(pin, round: 6), 1)
        XCTAssertEqual(PairingCrypto.commitment(role: .client, nonce: na, fpC: fpC, fpH: fpH, round: 0, bit: PairingPIN.bit(pin, round: 0)),
                       hex("90 98 97 f3 59 32 cb e1 56 77 31 fe 46 f4 92 a6 5d 59 41 6a 8f 12 06 6e 86 1b 45 b0 39 71 86 0e"))
        XCTAssertEqual(PairingCrypto.commitment(role: .host, nonce: nb, fpC: fpC, fpH: fpH, round: 0, bit: PairingPIN.bit(pin, round: 0)),
                       hex("f2 31 99 15 e7 3e a3 31 e3 da 43 ee 29 15 5a 45 3c 06 c3 41 e3 87 6c 5a e4 f6 d0 32 51 84 d5 57"))
        XCTAssertEqual(PairingCrypto.commitment(role: .client, nonce: na, fpC: fpC, fpH: fpH, round: 6, bit: PairingPIN.bit(pin, round: 6)),
                       hex("97 22 eb 33 29 5a c0 d8 28 d3 cb 1e c0 c0 db 8a 14 a0 ee 53 02 87 cc 1e 7e be 85 45 a7 8a 91 f9"))
    }

    func testDepthVectors() throws {
        let q: [UInt8] = [0x00, 0x0a, 0x14, 0x1e, 0x05, 0x0f, 0x19, 0x23, 0xff, 0x00, 0x80, 0x40]
        let predicted: [UInt8] = [0x00, 0x0a, 0x0a, 0x0a, 0x05, 0x05, 0x05, 0x05, 0xfa, 0xf1, 0x67, 0x1d]
        XCTAssertEqual(DepthDataHeader.upPredict(q, width: 4, height: 3), predicted)
        XCTAssertEqual(DepthDataHeader.upReconstruct(predicted, width: 4, height: 3), q)

        let deflate = hex("63 e0 e2 e2 62 05 82 5f 1f d3 65 01")
        XCTAssertEqual(rawInflate(deflate, expectedSize: 12), predicted)

        let header = DepthDataHeader(width: 4, height: 3, kind: 0, format: 0, codec: 1, lo: 0.25, hi: 2.5, modelMs10: 221)
        let packed = DepthDataHeader.pack(header: header, pixels: deflate)
        XCTAssertEqual(packed, hex("00 04 00 03 00 00 01 00 3e 80 00 00 40 20 00 00 00 dd 00 00") + deflate)
        let (h2, pixels) = try DepthDataHeader.unpack(packed)
        XCTAssertEqual(h2, header)
        XCTAssertEqual(pixels, deflate)
        XCTAssertEqual(header.dequantise(0), 0.25)
        XCTAssertEqual(header.dequantise(255), 2.5, accuracy: 1e-6)
    }

    func testPinFormatting() {
        XCTAssertEqual(PairingPIN.format(42), "000042")
        XCTAssertEqual(PairingPIN.format(999_999), "999999")
        XCTAssertEqual(PairingPIN.parse("123456"), 123_456)
        XCTAssertEqual(PairingPIN.parse("123 456"), 123_456)
        XCTAssertNil(PairingPIN.parse("12345"))
        XCTAssertNil(PairingPIN.parse("12345a"))
        XCTAssertNil(PairingPIN.parse("１２３４５６")) // full-width digits are not ASCII
    }
}

/// Raw DEFLATE (RFC 1951) decoding with the Compression framework (COMPRESSION_ZLIB is raw deflate).
func rawInflate(_ data: Data, expectedSize: Int) -> [UInt8] {
    var out = [UInt8](repeating: 0, count: expectedSize + 64)
    let n = data.withUnsafeBytes { src in
        compression_decode_buffer(&out, out.count, src.bindMemory(to: UInt8.self).baseAddress!, data.count, nil, COMPRESSION_ZLIB)
    }
    return Array(out.prefix(n))
}
