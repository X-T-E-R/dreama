@testable import DreamaProtocol
import XCTest

final class CodecTests: XCTestCase {
    static let sampleSetup = StreamSetup(videoCodec: 1, audioCodec: 1, width: 1920, height: 1080, fps: 60,
                                         initialBitrateKbps: 20000, displayWidth: 3840, displayHeight: 2160,
                                         depthWidth: 512, depthHeight: 288, depthFps: 30, depthKind: 0, depthCodec: 1,
                                         audioConfig: Data([1, 2, 3]))

    static var allMessages: [ControlMessage] {
        [
            .hello(Hello(clientCaps: 0xa7, deviceName: "PICO 4")),
            .helloAck(HelloAck(version: 1, hostCaps: 0x3ff, paired: true, hostId: "0b8a6d0e-1111-4222-8333-944455556666",
                               hostName: "Mac Studio", hostVersion: "0.1.0")),
            .pairStart(deviceName: "PICO 4"),
            .pairReady(PairReady()),
            .pairCommitC(PairCommit(round: 7, commitment: Data(repeating: 0xab, count: 32))),
            .pairCommitH(PairCommit(round: 19, commitment: Data(repeating: 0xcd, count: 32))),
            .pairRevealC(PairReveal(round: 3, nonce: Data(repeating: 1, count: 16))),
            .pairRevealH(PairReveal(round: 3, nonce: Data(repeating: 2, count: 16))),
            .pairDone(1),
            .pairResult(PairResult(result: .busy, retryAfterSec: 321)),
            .startStream(StartStreamRequest(flags: StartStreamRequest.Flag.depth | StartStreamRequest.Flag.alignedDepth, depthFps: 30)),
            .streamStarted(StreamStarted(sessionId: 0xdead_beef, udpPort: 50123, mediaKey: Data((0..<32).map { UInt8($0) }),
                                         setup: sampleSetup)),
            .stopStream(.replaced),
            .setStreamParams(StreamParams(maxBitrateKbps: 30000, fps: 72, depthFps: 15, flags: StreamParams.Flag.pauseDepth,
                                          convergence: 0.5, strength: 1.25)),
            .requestKeyframe(KeyframeRequest(lastGoodFrameId: 99, requestId: 4)),
            .ping(PingMessage(id: 1, t0: 2)),
            .pong(PongMessage(id: 1, t0: 2, t1: 3, t2: 4)),
            .status(HostStatusSnapshot(flags: 0b10101, bitrateKbps: 18000, fps10: 600, depthFps10: 300, encodeMs10: 42, depthMs10: 221)),
            .input(.pointerMove(x: 1000, y: 2000)),
            .input(.pointerMoveRelative(dx: -5, dy: 7)),
            .input(.pointerButton(button: 2, down: true)),
            .input(.scroll(dx: 0, dy: -120)),
            .input(.key(vk: 0x31, down: false, modifiers: 0b101)),
            .input(.text("你好 VR")),
            .input(.modifiers(3)),
            .bye(Bye(reason: .notPaired, message: "device removed")),
        ]
    }

    func testRoundTripEveryMessage() throws {
        var stream = Data()
        for m in Self.allMessages {
            let encoded = m.encoded()
            XCTAssertLessThanOrEqual(encoded.count, 4 + WireLimits.maxFrameLength)
            XCTAssertEqual(try ControlMessage.decode(type: m.type, payload: m.payload()), m, m.name)
            stream.append(encoded)
        }
        // Feed the concatenation one byte at a time.
        var dec = ControlFrameDecoder()
        var frames: [ControlFrame] = []
        for b in stream { frames += try dec.feed(Data([b])) }
        XCTAssertEqual(try frames.map { try ControlMessage.decode($0) }, Self.allMessages)
        XCTAssertEqual(dec.bufferedCount, 0)
    }

    func testMinimumSizesMatchSpec() {
        let expected: [UInt8: Int] = [0x01: 14, 0x02: 18, 0x08: 2, 0x09: 3, 0x0A: 33, 0x0B: 33, 0x0C: 17, 0x0D: 17, 0x0E: 1,
                                      0x0F: 3, 0x10: 30, 0x11: 76, 0x12: 1, 0x14: 20, 0x15: 8, 0x20: 12, 0x21: 28, 0x30: 16,
                                      0x40: 4, 0x41: 4, 0x42: 2, 0x43: 4, 0x44: 4, 0x45: 2, 0x46: 1, 0x7F: 3]
        for (t, n) in expected { XCTAssertEqual(ControlMessage.minPayloadSize(t), n, String(format: "type 0x%02x", t)) }
        XCTAssertNil(ControlMessage.minPayloadSize(0x55))
    }

    func testTruncatedPayloadsThrowAndTrailingBytesAreIgnored() throws {
        for m in Self.allMessages {
            let p = m.payload()
            let minSize = ControlMessage.minPayloadSize(m.type) ?? 0
            for n in 0..<minSize {
                XCTAssertThrowsError(try ControlMessage.decode(type: m.type, payload: p.prefix(n)), "\(m.name) len \(n)")
            }
            // Extensions: bytes appended after known fields are ignored.
            XCTAssertEqual(try ControlMessage.decode(type: m.type, payload: p + Data([9, 9, 9, 9])), m, m.name)
        }
    }

    func testStringLengthInconsistentThrows() {
        // HELLO whose name length claims 200 bytes but only 6 follow.
        var w = ByteWriter()
        w.u32(DreamaConstants.magic); w.u16(1); w.u16(1); w.u32(0); w.u16(200); w.raw(Array("PICO 4".utf8))
        XCTAssertThrowsError(try ControlMessage.decode(type: ControlType.hello, payload: w.data))
        // Over the 256-byte cap.
        var w2 = ByteWriter()
        w2.u8(0); w2.u16(300); w2.raw([UInt8](repeating: 0x41, count: 300))
        XCTAssertThrowsError(try ControlMessage.decode(type: ControlType.bye, payload: w2.data))
        // Invalid UTF-8.
        var w3 = ByteWriter()
        w3.u16(2); w3.raw([0xff, 0xfe])
        XCTAssertThrowsError(try ControlMessage.decode(type: ControlType.pairStart, payload: w3.data))
    }

    func testLongStringsAreCutOnScalarBoundary() throws {
        let name = String(repeating: "深", count: 100) // 300 UTF-8 bytes
        let m = ControlMessage.pairStart(deviceName: name)
        guard case let .pairStart(decoded) = try ControlMessage.decode(type: m.type, payload: m.payload()) else { return XCTFail() }
        XCTAssertEqual(decoded.utf8.count, 255)
        XCTAssertTrue(name.hasPrefix(decoded))
        let text = String(repeating: "x", count: 5000)
        guard case let .input(.text(t)) = try ControlMessage.decode(type: 0x45, payload: ControlMessage.input(.text(text)).payload())
        else { return XCTFail() }
        XCTAssertEqual(t.count, 4096)
    }

    func testUnknownTypeIsSkipped() throws {
        let f = ControlFrame(type: 0x5a, payload: Data([1, 2, 3]))
        XCTAssertEqual(try ControlMessage.decode(f), .unknown(type: 0x5a, payload: Data([1, 2, 3])))
    }

    func testFramingRejectsBadLengths() {
        var dec = ControlFrameDecoder()
        XCTAssertThrowsError(try dec.feed(Data([0, 0, 0, 0, 1])))
        // Stays failed.
        XCTAssertThrowsError(try dec.feed(ControlMessage.ping(PingMessage(id: 1, t0: 1)).encoded()))
        var dec2 = ControlFrameDecoder()
        XCTAssertThrowsError(try dec2.feed(Data([0, 1, 0, 1]))) // 65537
        var dec3 = ControlFrameDecoder()
        // Exactly 65536 is allowed (type + 65535 payload bytes).
        let big = ControlFrame(type: 0x5a, payload: Data(count: 65535)).encoded()
        XCTAssertEqual(try dec3.feed(big).count, 1)
    }

    func testControlFuzzNeverCrashes() {
        let rng = DeterministicRandom(seed: 0xF00D)
        for _ in 0..<20000 {
            let type = UInt8(truncatingIfNeeded: rng.next())
            let len = Int(rng.next() % 96)
            let payload = rng.bytes(len)
            _ = try? ControlMessage.decode(type: type, payload: payload)
        }
        // Mutated valid messages.
        for m in Self.allMessages {
            var p = [UInt8](m.payload())
            for _ in 0..<300 {
                if p.isEmpty { break }
                p[Int(rng.next() % UInt64(p.count))] = UInt8(truncatingIfNeeded: rng.next())
                _ = try? ControlMessage.decode(type: m.type, payload: Data(p))
            }
        }
        // Random byte streams into the frame decoder.
        for _ in 0..<500 {
            var dec = ControlFrameDecoder()
            for _ in 0..<20 {
                let chunk = rng.bytes(Int(rng.next() % 40))
                guard let frames = try? dec.feed(chunk) else { break }
                for f in frames { _ = try? ControlMessage.decode(f) }
            }
        }
    }

    // MARK: Media payloads

    func testMediaPayloadRoundTrips() throws {
        let fh = FragmentHeader(streamSeq: 77, frameId: 5, fragIndex: 2, fragCount: 3,
                                frameFlags: FrameFlags.keyframe | FrameFlags.hasDepth, captureTimeNs: 123_456_789,
                                hostDelayUs: 4321, frameSize: 1210)
        // chunk = ceil(1210 / 3) = 404, so the last fragment carries 1210 - 2 * 404 = 402 bytes.
        let fp = FragmentPacket(header: fh, data: Data(repeating: 7, count: 402))
        let enc = fp.encoded()
        XCTAssertEqual(enc.count, 32 + 402)
        XCTAssertEqual(enc[FragmentHeader.frameFlagsOffset], FrameFlags.keyframe | FrameFlags.hasDepth)
        XCTAssertEqual(try FragmentPacket.decode(enc), fp)
        XCTAssertEqual(fh.expectedDataLength(), 402)

        let audio = AudioPayload(streamSeq: 1, captureTimeNs: 2, samples: 960, data: Data([1, 2]))
        XCTAssertEqual(try AudioPayload.decode(audio.encoded()), audio)
        XCTAssertEqual(try UdpHello.decode(UdpHello(sessionId: 9).encoded()), UdpHello(sessionId: 9))
        let fb = FeedbackPacket(highestVideoSeq: 1, videoReceived: 2, videoLost: 3, lastDecodedFrameId: 4, framesDropped: 5,
                                queueDelayUs: -6, receiveKbps: 7)
        XCTAssertEqual(fb.encoded().count, 32)
        XCTAssertEqual(try FeedbackPacket.decode(fb.encoded()), fb)
        let k = KeyframeRequest(lastGoodFrameId: 8, requestId: 9)
        XCTAssertEqual(try KeyframeRequest.decode(k.encoded()), k)
        let nack = NackPacket(stream: 1, ranges: [.init(firstSeq: 10, count: 3), .init(firstSeq: 20, count: 1)])
        XCTAssertEqual(try NackPacket.decode(nack.encoded()), nack)
    }

    func testTruncatedMediaPayloadsThrow() {
        let fb = FeedbackPacket().encoded()
        for n in 0..<fb.count { XCTAssertThrowsError(try FeedbackPacket.decode(fb.prefix(n))) }
        for n in 0..<32 { XCTAssertThrowsError(try FragmentPacket.decode(Data(count: n))) }
        for n in 0..<14 { XCTAssertThrowsError(try AudioPayload.decode(Data(count: n))) }
        for n in 0..<4 { XCTAssertThrowsError(try UdpHello.decode(Data(count: n))) }
        for n in 0..<8 { XCTAssertThrowsError(try KeyframeRequest.decode(Data(count: n))) }
        for n in 0..<12 { XCTAssertThrowsError(try PingMessage.decode(Data(count: n))) }
        for n in 0..<28 { XCTAssertThrowsError(try PongMessage.decode(Data(count: n))) }
        for n in 0..<20 { XCTAssertThrowsError(try DepthDataHeader.decode(Data(count: n))) }
        XCTAssertThrowsError(try NackPacket.decode(Data([1, 0])))         // count 0
        XCTAssertThrowsError(try NackPacket.decode(Data([1, 65])))        // count > 64
        XCTAssertThrowsError(try NackPacket.decode(Data([1, 2, 0, 0, 0, 1, 0, 1]))) // second range missing
        XCTAssertNil(MediaHeader.peek(Data(count: 15)))
    }

    func testFragmentHeaderConsistencyChecks() {
        func h(_ size: Int, _ count: Int, _ idx: Int) -> FragmentHeader {
            FragmentHeader(streamSeq: 1, frameId: 1, fragIndex: UInt16(idx), fragCount: UInt16(count), frameFlags: 0,
                           captureTimeNs: 0, hostDelayUs: 0, frameSize: UInt32(size))
        }
        XCTAssertNil(h(100, 0, 0).expectedDataLength())          // zero fragments
        XCTAssertNil(h(100, 2, 2).expectedDataLength())          // index out of range
        XCTAssertNil(h(5000, 2, 0).expectedDataLength())         // chunk 2500 > 1336
        XCTAssertEqual(h(10, 4, 3).expectedDataLength(), 1)
        XCTAssertNil(h(9, 4, 3).expectedDataLength())            // chunk 3 × 3 = 9: last fragment empty
        XCTAssertEqual(h(0, 1, 0).expectedDataLength(), 0)
        XCTAssertNil(h(WireLimits.maxFrameSize + 1, 65535, 0).expectedDataLength())
    }

    func testNackCoalescing() {
        let packets = NackPacket.make(stream: 2, seqs: [5, 3, 4, 10, 4, 12, 11, 20])
        XCTAssertEqual(packets, [NackPacket(stream: 2, ranges: [.init(firstSeq: 3, count: 3), .init(firstSeq: 10, count: 3),
                                                                 .init(firstSeq: 20, count: 1)])])
        let many = NackPacket.make(stream: 1, seqs: (0..<200).map { UInt32($0 * 2 + 1) })
        XCTAssertEqual(many.count, 4)
        XCTAssertTrue(many.allSatisfy { $0.ranges.count <= 64 && $0.encoded().count <= WireLimits.maxMediaPlaintext })
        XCTAssertEqual(many.reduce(0) { $0 + $1.ranges.count }, 200)
    }

    func testMediaFuzzNeverCrashes() throws {
        let rng = DeterministicRandom(seed: 99)
        let cipher = try MediaCipher(key: rng.bytes(32), sessionId: 7)
        var window = ReplayWindow()
        let assembler = FragmentAssembler(stream: 1)
        for i in 0..<5000 {
            let d = rng.bytes(Int(rng.next() % 1500))
            _ = MediaHeader.peek(d)
            _ = try? cipher.open(d, direction: 1)
            _ = try? NackPacket.decode(d)
            _ = try? FeedbackPacket.decode(d)
            _ = try? AudioPayload.decode(d)
            if let p = try? FragmentPacket.decode(d) { _ = assembler.ingest(p, nowNs: UInt64(i)) }
            _ = window.accept(rng.next() % 4096)
        }
        _ = assembler.poll(nowNs: 10_000_000_000, rttNs: 0)
        XCTAssertGreaterThan(assembler.malformed, 0)
    }
}
