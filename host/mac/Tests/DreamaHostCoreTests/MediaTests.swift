import CoreMedia
import CoreVideo
import XCTest
@testable import DreamaHostCore

func hex(_ bytes: some Sequence<UInt8>) -> String { bytes.map { String(format: "%02x", $0) }.joined(separator: " ") }

final class DepthPayloadTests: XCTestCase {
    // docs/specs/dreama-host-protocol.md, depth test vector (4 × 3, kind 0, DEFLATE_UP)
    let q: [UInt8] = [0x00, 0x0a, 0x14, 0x1e, 0x05, 0x0f, 0x19, 0x23, 0xff, 0x00, 0x80, 0x40]
    let filtered: [UInt8] = [0x00, 0x0a, 0x0a, 0x0a, 0x05, 0x05, 0x05, 0x05, 0xfa, 0xf1, 0x67, 0x1d]
    let specDeflate: [UInt8] = [0x63, 0xe0, 0xe2, 0xe2, 0x62, 0x05, 0x82, 0x5f, 0x1f, 0xd3, 0x65, 0x01]
    let specHeader = "00 04 00 03 00 00 01 00 3e 80 00 00 40 20 00 00 00 dd 00 00"

    var header: DepthPayloadHeader {
        DepthPayloadHeader(width: 4, height: 3, codec: .deflateUp, lo: 0.25, hi: 2.5, modelMs10: 221)
    }

    func testUpPredictorMatchesSpec() {
        XCTAssertEqual(UpPredictor.filter(q, width: 4, height: 3), filtered)
        XCTAssertEqual(UpPredictor.unfilter(filtered, width: 4, height: 3), q)
    }

    func testHeaderBytesMatchSpec() {
        let data = DepthPayload.build(header, pixelData: [])
        XCTAssertEqual(hex(data), specHeader)
        XCTAssertEqual(try DepthPayload.parseHeader(data), header)
    }

    func testZlibLevel6IsBitExactWithSpec() throws {
        let compressed = try DepthPayloadCodec.encode(q, width: 4, height: 3, codec: .deflateUp,
                                                      deflater: ZlibRawDeflater(level: 6))
        XCTAssertEqual(hex(compressed), hex(specDeflate))
    }

    func testSpecPayloadDecodes() throws {
        let payload = DepthPayload.build(header, pixelData: specDeflate)
        let (h, pixels) = try DepthPayload.decode(payload)
        XCTAssertEqual(h, header)
        XCTAssertEqual(pixels, q)
    }

    func testEveryDeflaterRoundTrips() throws {
        var rng = SystemRandomNumberGenerator()
        let w = 64, h = 36
        let data = (0..<w * h).map { i in UInt8(truncatingIfNeeded: i / 7 + Int.random(in: 0...3, using: &rng)) }
        let deflaters: [RawDeflater] = [try ZlibRawDeflater(level: 1), try ZlibRawDeflater(level: 6), AppleRawDeflater()]
        for d in deflaters {
            let c = try DepthPayloadCodec.encode(data, width: w, height: h, codec: .deflateUp, deflater: d)
            XCTAssertEqual(try DepthPayloadCodec.decode(c, width: w, height: h, codec: .deflateUp), data, d.label)
            XCTAssertEqual(try RawInflate.apple(c, expectedSize: w * h), UpPredictor.filter(data, width: w, height: h))
        }
        let raw = try DepthPayloadCodec.encode(data, width: w, height: h, codec: .none, deflater: AppleRawDeflater())
        XCTAssertEqual(raw, data)
    }

    func testBadPayloadsAreRejected() {
        XCTAssertThrowsError(try DepthPayload.parseHeader(Data(count: 19)))
        var bad = DepthPayload.build(header, pixelData: specDeflate)
        bad[4] = 9
        XCTAssertThrowsError(try DepthPayload.parseHeader(bad))
        var truncated = DepthPayload.build(header, pixelData: specDeflate)
        truncated.removeLast(4)
        XCTAssertThrowsError(try DepthPayload.decode(truncated))
    }

    func testFrameEncoderProducesSpecPayload() throws {
        // 8 × 6 gradient, top row nearest (largest inverse depth)
        let w = 8, h = 6
        let values = (0..<w * h).map { i in Float(h - i / w) * 10 + Float(i % w) * 0.1 }
        let encoder = try DepthFrameEncoder(width: w, height: h, codec: .deflateUp)
        let out = try encoder.encode(DepthMap(width: w, height: h, values: values), modelNs: 22_149_000)
        let (header, pixels) = try DepthPayload.decode(out.payload)
        XCTAssertEqual(header.width, 8)
        XCTAssertEqual(header.height, 6)
        XCTAssertEqual(header.kind, .rawRelative)
        XCTAssertEqual(header.codec, .deflateUp)
        XCTAssertEqual(header.modelMs10, 221)
        XCTAssertEqual(header.lo, out.lo)
        XCTAssertLessThan(header.lo, header.hi)
        // row 0 = top of the picture: nearest → largest values
        XCTAssertGreaterThan(pixels[0], pixels[(h - 1) * w])
        for (i, v) in values.enumerated() {
            let back = Quantiser.dequantise(pixels[i], lo: header.lo, hi: header.hi)
            let clamped = min(max(v, header.lo), header.hi)
            XCTAssertEqual(back, clamped, accuracy: (header.hi - header.lo) / 255)
        }
    }

    func testFrameEncoderResizes() throws {
        let encoder = try DepthFrameEncoder(width: 16, height: 9, codec: .none)
        let out = try encoder.encode(DepthMap(width: 518, height: 294, repeating: 1), modelNs: 0)
        XCTAssertEqual(out.payload.count, 20 + 16 * 9)
    }
}

final class QuantiserTests: XCTestCase {
    func testBoundsArePercentiles() {
        let values = (0..<1000).map(Float.init)
        let (lo, hi) = Quantiser.bounds(of: values)
        XCTAssertEqual(lo, 5, accuracy: 1)
        XCTAssertEqual(hi, 995, accuracy: 1)
    }

    func testOutliersDoNotStretchTheRange() {
        var values = [Float](repeating: 1, count: 2000) + (0..<2000).map { Float($0) / 2000 }
        values.append(1e6)
        values.append(.nan)
        values.append(-.infinity)
        let (lo, hi) = Quantiser.bounds(of: values)
        XCTAssertLessThan(hi, 2)
        XCTAssertGreaterThanOrEqual(lo, 0)
    }

    func testFlatPicture() {
        let (lo, hi) = Quantiser.bounds(of: [Float](repeating: 3, count: 100))
        XCTAssertEqual(lo, 3)
        XCTAssertGreaterThan(hi, lo)
        XCTAssertEqual(Quantiser.quantise([3, 3], lo: lo, hi: hi), [0, 0])
    }

    func testQuantiseRoundsAndClamps() {
        XCTAssertEqual(Quantiser.quantise([0, 1, 0.5, -1, 2, .nan], lo: 0, hi: 1), [0, 255, 128, 0, 255, 0])
        XCTAssertEqual(Quantiser.dequantise(255, lo: 0.25, hi: 2.5), 2.5, accuracy: 1e-6)
    }
}

final class AnnexBTests: XCTestCase {
    func testConvertWithParameterSets() throws {
        let avcc = Data([0, 0, 0, 2, 0xaa, 0xbb, 0, 0, 0, 1, 0xcc])
        let out = try AnnexB.convert(avcc, nalLengthSize: 4, parameterSets: [Data([1, 2]), Data([3])])
        XCTAssertEqual(hex(out), "00 00 00 01 01 02 00 00 00 01 03 00 00 00 01 aa bb 00 00 00 01 cc")
        XCTAssertEqual(AnnexB.nalUnits(out), [Data([1, 2]), Data([3]), Data([0xaa, 0xbb]), Data([0xcc])])
    }

    func testThreeByteStartCodesAndErrors() throws {
        XCTAssertEqual(AnnexB.nalUnits(Data([0, 0, 1, 9, 9, 0, 0, 0, 1, 7])), [Data([9, 9]), Data([7])])
        XCTAssertThrowsError(try AnnexB.convert(Data([0, 0, 0, 5, 1]), nalLengthSize: 4))
        XCTAssertThrowsError(try AnnexB.convert(Data([0, 1]), nalLengthSize: 5))
        XCTAssertEqual(try AnnexB.convert(Data([0, 2, 7, 8]), nalLengthSize: 2), Data([0, 0, 0, 1, 7, 8]))
    }
}

final class AudioTests: XCTestCase {
    func run(_ n: Int, channels: Int = 2) -> [Float] { [Float](repeating: 0.1, count: n * channels) }

    func testFramerCutsFixedFramesWithTimestamps() {
        var f = AudioFramer(frameSamples: 480, channels: 2, sampleRate: 48_000)
        // SCK delivers 1024-sample runs
        let a = f.push(run(1024), frameCount: 1024, captureNs: 1_000_000_000)
        XCTAssertEqual(a.map(\.captureNs), [1_000_000_000, 1_010_000_000])
        XCTAssertTrue(a.allSatisfy { $0.samples.count == 960 })
        // 64 left over; the next run continues exactly
        let b = f.push(run(1024), frameCount: 1024, captureNs: 1_000_000_000 + 1024 * 1_000_000_000 / 48_000)
        XCTAssertEqual(b.map(\.captureNs), [1_020_000_000, 1_030_000_000])
        XCTAssertEqual(f.discontinuities, 0)
    }

    func testFramerRestartsAfterGap() {
        var f = AudioFramer(frameSamples: 480, channels: 2, sampleRate: 48_000)
        _ = f.push(run(500), frameCount: 500, captureNs: 0)
        let out = f.push(run(480), frameCount: 480, captureNs: 500_000_000)
        XCTAssertEqual(f.discontinuities, 1)
        XCTAssertEqual(out.map(\.captureNs), [500_000_000])
    }

    func testFramerSmallRuns() {
        var f = AudioFramer(frameSamples: 480, channels: 1, sampleRate: 48_000)
        var frames: [AudioFramer.Frame] = []
        for i in 0..<10 { frames += f.push(run(100, channels: 1), frameCount: 100, captureNs: UInt64(i) * 100 * 1_000_000_000 / 48_000) }
        XCTAssertEqual(frames.count, 2)
        XCTAssertEqual(frames[1].captureNs, 10_000_000)
    }

    func testOpusHead() {
        let head = AudioEncoder.opusHead(channels: 2, preSkip: 312, inputSampleRate: 48_000)
        XCTAssertEqual(hex(head), "4f 70 75 73 48 65 61 64 01 02 38 01 80 bb 00 00 00 00 00")
    }

    func testAudioSpecificConfigFromESDS() {
        // ES_Descriptor { DecoderConfigDescriptor { DecoderSpecificInfo 11 90 }, SLConfig }
        let esds: [UInt8] = [0x03, 0x19, 0x00, 0x00, 0x00,
                             0x04, 0x11, 0x40, 0x15, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                             0x05, 0x02, 0x11, 0x90,
                             0x06, 0x01, 0x02]
        XCTAssertEqual(AudioEncoder.audioSpecificConfig(fromESDS: esds), Data([0x11, 0x90]))
        // the same with 4-byte (0x80-extended) lengths
        let long: [UInt8] = [0x03, 0x80, 0x80, 0x80, 0x1f, 0x00, 0x00, 0x00,
                             0x04, 0x80, 0x80, 0x80, 0x14, 0x40, 0x15, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                             0x05, 0x80, 0x80, 0x80, 0x02, 0xf8, 0xe6,
                             0x06, 0x01, 0x02]
        XCTAssertEqual(AudioEncoder.audioSpecificConfig(fromESDS: long), Data([0xf8, 0xe6]))
        XCTAssertNil(AudioEncoder.audioSpecificConfig(fromESDS: [0x03, 0x40, 0x00]))
    }

    func testEncodersProducePackets() throws {
        let codecs = AudioEncoder.availableCodecs()
        guard !codecs.isEmpty else { throw XCTSkip("no audio encoder on this machine") }
        for codec in codecs {
            let encoder = try AudioEncoder(codec: codec)
            XCTAssertEqual(encoder.frameSamples, codec.frameSamples)
            var packets: [AudioPacketOutput] = []
            for i in 0..<100 {
                let samples = (0..<encoder.frameSamples * 2).map { Float(sin(Double($0 / 2 + i * encoder.frameSamples) * 0.06)) * 0.3 }
                packets += try encoder.encode(samples, captureNs: UInt64(i) * 10_000_000)
            }
            XCTAssertGreaterThan(packets.count, 80, "\(codec)")
            XCTAssertTrue(packets.allSatisfy { !$0.data.isEmpty && $0.samples == UInt16(codec.frameSamples) })
            let stamps = packets.map(\.captureNs)
            XCTAssertEqual(stamps, stamps.sorted(), "\(codec) timestamps in order")
            switch codec {
            case .opus:
                XCTAssertEqual(encoder.decoderConfig.prefix(8), Data("OpusHead".utf8))
                XCTAssertEqual(encoder.decoderConfig.count, 19)
            case .aacLC:
                XCTAssertEqual(hex(encoder.decoderConfig), "11 90") // AAC-LC, 48 kHz, stereo
            case .aacELD:
                XCTAssertFalse(encoder.decoderConfig.isEmpty)
            }
        }
    }
}

final class VideoEncoderTests: XCTestCase {
    func encodeFrames(codec: VideoCodec, count: Int, keyframeAt: Int? = nil) throws -> [EncodedVideoFrame] {
        let config = VideoEncoderConfiguration(width: 640, height: 360, fps: 60, bitrateKbps: 4000, codecs: [codec],
                                               requireHardware: false)
        let encoder: VideoEncoder
        do { encoder = try VideoEncoder(config) } catch { throw XCTSkip("\(codec) encoder unavailable: \(error)") }
        let lock = NSLock()
        var frames: [EncodedVideoFrame] = []
        encoder.onOutput = { f in lock.withLock { frames.append(f) } }
        let bgra = try SyntheticCaptureSource.makeBuffer(width: 640, height: 360, format: kCVPixelFormatType_32BGRA)
        for i in 0..<count {
            if i == keyframeAt { encoder.requestKeyframe() }
            SyntheticCaptureSource.draw(into: bgra, phase: Double(i) / 60)
            XCTAssertTrue(encoder.encode(bgra, frameId: UInt32(i + 1), captureNs: UInt64(i) * 16_666_667, hasDepth: i % 2 == 0))
        }
        encoder.flush()
        encoder.invalidate()
        return lock.withLock { frames }
    }

    func check(_ codec: VideoCodec) throws {
        let frames = try encodeFrames(codec: codec, count: 30, keyframeAt: 20)
        XCTAssertEqual(frames.map(\.frameId), Array(1...30))
        XCTAssertTrue(frames[0].isKeyframe)
        XCTAssertTrue(frames[0].hasParameterSets)
        XCTAssertTrue(frames[20].isKeyframe, "requested IDR")
        XCTAssertEqual(frames.filter(\.isKeyframe).count, 2, "no periodic IDR")
        XCTAssertTrue(frames.allSatisfy { $0.data.prefix(4) == Data([0, 0, 0, 1]) }, "Annex B")
        XCTAssertEqual(frames.map(\.hasDepth), (0..<30).map { $0 % 2 == 0 })
        // the first access unit starts with its parameter sets
        let types = AnnexB.nalUnits(frames[0].data).map { codec == .hevc ? ($0[0] >> 1) & 0x3f : $0[0] & 0x1f }
        if codec == .hevc {
            XCTAssertEqual(Array(types.prefix(3)), [32, 33, 34]) // VPS SPS PPS
            XCTAssertTrue(types.contains(19) || types.contains(20)) // IDR
        } else {
            XCTAssertEqual(Array(types.prefix(2)), [7, 8])
            XCTAssertTrue(types.contains(5))
        }
        XCTAssertFalse(frames[1].hasParameterSets)
    }

    func testHEVC() throws { try check(.hevc) }
    func testH264() throws { try check(.h264) }
}

final class LocalisationAndClockTests: XCTestCase {
    func testEveryKeyHasAChineseString() throws {
        guard L10n.resourceBundle != nil else { throw XCTSkip("resource bundle not found in this test layout") }
        for key in L10n.Key.allCases {
            XCTAssertTrue(L10n.hasTranslation(key), key.rawValue)
            let text = L10n.text(key)
            XCTAssertFalse(text.isEmpty, key.rawValue)
            for word in ["Sunshine", "Moonlight"] {
                XCTAssertFalse(text.localizedCaseInsensitiveContains(word), "\(key.rawValue) mentions \(word)")
            }
        }
        XCTAssertEqual(L10n.text(.pairingReject), "拒绝")
        XCTAssertEqual(L10n.text(.quit), "退出")
        XCTAssertEqual(L10n.text(.appName), "Dreama Host 串流预览版")
        XCTAssertEqual(L10n.format(.aboutLine, L10n.text(.appName), "0.1.0"), "Dreama Host 串流预览版 · 版本 0.1.0")
        XCTAssertEqual(L10n.format(.pairingPrompt, "PICO 4", "123 456"), "PICO 4 请求配对 — PIN 123 456")
        XCTAssertEqual(L10n.text(.pairingOpen), "配对新头显…")
        XCTAssertEqual(L10n.text(.pairingStop), "停止配对")
        XCTAssertEqual(L10n.format(.statusPairingOpen, "1:42"), "正在等待头显配对（还剩 1:42）")
    }

    func testPairingTimeLeftCountsDownInMinutesAndSeconds() {
        let now = Date(timeIntervalSince1970: 1_000_000)
        XCTAssertEqual(HostService.timeLeft(until: now.addingTimeInterval(120), now: now), "2:00")
        XCTAssertEqual(HostService.timeLeft(until: now.addingTimeInterval(101.2), now: now), "1:42")
        XCTAssertEqual(HostService.timeLeft(until: now.addingTimeInterval(9), now: now), "0:09")
        XCTAssertEqual(HostService.timeLeft(until: now.addingTimeInterval(-3), now: now), "0:00")
    }

    func testHostClockMatchesCaptureTimestamps() {
        let host = HostClock.nanoseconds(fromHostTime: CMClockGetTime(CMClockGetHostTimeClock()))!
        let now = HostClock.nowNs()
        XCTAssertLessThan(now &- host, 5_000_000)
        XCTAssertNil(HostClock.nanoseconds(fromHostTime: .invalid))
        XCTAssertEqual(HostClock.milliseconds(from: 2_000_000, to: 1_000_000), -1)
    }
}
