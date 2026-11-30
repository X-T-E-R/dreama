import XCTest
@testable import DreamaHostCore

func videoFrame(_ id: UInt32, captureMs: UInt64, hasDepth: Bool, keyframe: Bool = false) -> EncodedVideoFrame {
    EncodedVideoFrame(frameId: id, captureNs: captureMs * 1_000_000, isKeyframe: keyframe, hasParameterSets: keyframe,
                      hasDepth: hasDepth, data: Data([0, 0, 0, 1, UInt8(id & 0xff)]),
                      encodedNs: captureMs * 1_000_000 + 5_000_000, encodeNs: 5_000_000)
}

func depthFrame(_ id: UInt32, captureMs: UInt64, doneMs: UInt64) -> DepthFrameOutput {
    DepthFrameOutput(frameId: id, captureNs: captureMs * 1_000_000, doneNs: doneMs * 1_000_000, modelNs: 20_000_000,
                     payload: Data(repeating: UInt8(id & 0xff), count: 24))
}

extension FrameAligner.Output {
    var tag: String {
        switch self {
        case .video(let v): return "v\(v.frameId)"
        case .depth(let d): return "d\(d.frameId)"
        }
    }
}

let ms: UInt64 = 1_000_000

final class FrameSkipPolicyTests: XCTestCase {
    func testSkipReasons() {
        let interval: UInt64 = 16_666_667
        XCTAssertNil(FrameSkipPolicy.skipReason(sendBacklogNs: 0, frameIntervalNs: interval, encoderInFlight: 0))
        XCTAssertNil(FrameSkipPolicy.skipReason(sendBacklogNs: interval, frameIntervalNs: interval, encoderInFlight: 1))
        XCTAssertEqual(FrameSkipPolicy.skipReason(sendBacklogNs: interval + 1, frameIntervalNs: interval, encoderInFlight: 0),
                       .sendBacklog)
        XCTAssertEqual(FrameSkipPolicy.skipReason(sendBacklogNs: 0, frameIntervalNs: interval, encoderInFlight: 2),
                       .encoderBusy)
    }
}

final class FrameAlignerTests: XCTestCase {
    func testDefaultModePassesEverythingThrough() {
        let a = FrameAligner(aligned: false)
        XCTAssertEqual(a.addVideo(videoFrame(1, captureMs: 0, hasDepth: true), now: 5 * ms).map(\.tag), ["v1"])
        XCTAssertEqual(a.addDepth(depthFrame(1, captureMs: 0, doneMs: 30), now: 30 * ms).map(\.tag), ["d1"])
        XCTAssertNil(a.nextDeadlineNs)
        XCTAssertTrue(a.poll(now: 1000 * ms).isEmpty)
    }

    func testAlignedHoldsVideoUntilDepthThenSendsDepthFirst() {
        let a = FrameAligner(aligned: true, timeoutNs: 50 * ms)
        XCTAssertTrue(a.addVideo(videoFrame(1, captureMs: 0, hasDepth: true), now: 5 * ms).isEmpty)
        // frames without depth wait behind their predecessor
        XCTAssertTrue(a.addVideo(videoFrame(2, captureMs: 16, hasDepth: false), now: 21 * ms).isEmpty)
        XCTAssertTrue(a.addVideo(videoFrame(3, captureMs: 33, hasDepth: true), now: 38 * ms).isEmpty)
        XCTAssertEqual(a.heldCount, 3)
        XCTAssertEqual(a.nextDeadlineNs, 50 * ms)
        XCTAssertEqual(a.addDepth(depthFrame(1, captureMs: 0, doneMs: 40), now: 40 * ms).map(\.tag), ["d1", "v1", "v2"])
        // depth 3 arrives: released
        XCTAssertEqual(a.addDepth(depthFrame(3, captureMs: 33, doneMs: 60), now: 60 * ms).map(\.tag), ["d3", "v3"])
        XCTAssertEqual(a.heldCount, 0)
        XCTAssertEqual(a.timeouts, 0)
    }

    func testDepthArrivingOutOfOrderIsHeldForItsVideo() {
        let a = FrameAligner(aligned: true, timeoutNs: 50 * ms)
        _ = a.addVideo(videoFrame(1, captureMs: 0, hasDepth: true), now: 5 * ms)
        _ = a.addVideo(videoFrame(2, captureMs: 16, hasDepth: true), now: 21 * ms)
        XCTAssertTrue(a.addDepth(depthFrame(2, captureMs: 16, doneMs: 30), now: 30 * ms).isEmpty)
        XCTAssertEqual(a.addDepth(depthFrame(1, captureMs: 0, doneMs: 35), now: 35 * ms).map(\.tag),
                       ["d1", "v1", "d2", "v2"])
    }

    func testDepthBeforeItsVideo() {
        // depth can finish before the encoder hands the video back
        let a = FrameAligner(aligned: true, timeoutNs: 50 * ms)
        XCTAssertTrue(a.addDepth(depthFrame(1, captureMs: 0, doneMs: 4), now: 4 * ms).isEmpty)
        XCTAssertEqual(a.addVideo(videoFrame(1, captureMs: 0, hasDepth: true), now: 6 * ms).map(\.tag), ["d1", "v1"])
    }

    func testTimeoutReleasesVideoAndLateDepthFollows() {
        let a = FrameAligner(aligned: true, timeoutNs: 50 * ms)
        _ = a.addVideo(videoFrame(1, captureMs: 0, hasDepth: true), now: 5 * ms)
        _ = a.addVideo(videoFrame(2, captureMs: 16, hasDepth: false), now: 21 * ms)
        XCTAssertTrue(a.poll(now: 49 * ms).isEmpty)
        XCTAssertEqual(a.poll(now: 50 * ms).map(\.tag), ["v1", "v2"])
        XCTAssertEqual(a.timeouts, 1)
        // the late depth is not held (its video is gone)
        XCTAssertEqual(a.addDepth(depthFrame(1, captureMs: 0, doneMs: 70), now: 70 * ms).map(\.tag), ["d1"])
    }

    func testOrphanDepthIsNotHeldForever() {
        // the encoder dropped video 1: its depth goes out when a later video is released
        let a = FrameAligner(aligned: true, timeoutNs: 50 * ms)
        XCTAssertTrue(a.addDepth(depthFrame(1, captureMs: 0, doneMs: 25), now: 25 * ms).isEmpty)
        XCTAssertEqual(a.addVideo(videoFrame(2, captureMs: 16, hasDepth: false), now: 26 * ms).map(\.tag), ["v2", "d1"])
    }

    func testFlushKeepsOrder() {
        let a = FrameAligner(aligned: true, timeoutNs: 50 * ms)
        _ = a.addVideo(videoFrame(1, captureMs: 0, hasDepth: true), now: 5 * ms)
        _ = a.addVideo(videoFrame(2, captureMs: 16, hasDepth: true), now: 21 * ms)
        _ = a.addDepth(depthFrame(2, captureMs: 16, doneMs: 30), now: 30 * ms)
        XCTAssertEqual(a.flush().map(\.tag), ["v1", "d2", "v2"])
        XCTAssertEqual(a.heldCount, 0)
    }

    func testOrderIsPreservedUnderRandomCompletion() {
        var rng = SystemRandomNumberGenerator()
        let a = FrameAligner(aligned: true, timeoutNs: 50 * ms)
        var out: [FrameAligner.Output] = []
        var pendingDepth: [(UInt32, UInt64)] = []
        for id in UInt32(1)...200 {
            let capture = UInt64(id) * 16
            let hasDepth = id % 2 == 1
            out += a.addVideo(videoFrame(id, captureMs: capture, hasDepth: hasDepth), now: (capture + 5) * ms)
            if hasDepth { pendingDepth.append((id, capture + UInt64.random(in: 10...40, using: &rng))) }
            pendingDepth.sort { $0.1 < $1.1 }
            while let first = pendingDepth.first, first.1 <= capture + 16 {
                out += a.addDepth(depthFrame(first.0, captureMs: first.0 == 0 ? 0 : UInt64(first.0) * 16, doneMs: first.1),
                                  now: first.1 * ms)
                pendingDepth.removeFirst()
            }
            out += a.poll(now: (capture + 16) * ms)
        }
        out += a.flush()
        let videoIds = out.compactMap { if case .video(let v) = $0 { return v.frameId } else { return nil } }
        XCTAssertEqual(videoIds, Array(1...200))
        // every depth goes before its video (none timed out: max 40 ms < 50 ms)
        var sent = Set<UInt32>()
        for item in out {
            switch item {
            case .video(let v): sent.insert(v.frameId)
            case .depth(let d): XCTAssertFalse(sent.contains(d.frameId), "depth \(d.frameId) after its video")
            }
        }
        XCTAssertEqual(a.timeouts, 0)
    }
}

final class AudioDelayLineTests: XCTestCase {
    func packet(_ captureMs: UInt64) -> AudioPacketOutput {
        AudioPacketOutput(captureNs: captureMs * ms, samples: 480, data: Data([1, 2, 3]), encodedNs: captureMs * ms)
    }

    func testWithoutVideoNoDelay() {
        var line = AudioDelayLine()
        XCTAssertEqual(line.add(packet(100), now: 100 * ms).count, 1)
    }

    func testDelaysByMedianVideoDelay() {
        var line = AudioDelayLine()
        for (i, delay) in [30, 40, 35, 38, 100].enumerated() {
            let capture = UInt64(1000 + i * 16)
            line.recordVideo(captureNs: capture * ms, releasedNs: (capture + UInt64(delay)) * ms)
        }
        XCTAssertEqual(line.medianDelayNs, 38 * ms)
        XCTAssertTrue(line.add(packet(1100), now: 1100 * ms).isEmpty)
        XCTAssertTrue(line.add(packet(1110), now: 1110 * ms).isEmpty)
        XCTAssertEqual(line.nextDeadlineNs, 1138 * ms)
        XCTAssertEqual(line.poll(now: 1138 * ms).map(\.captureNs), [1100 * ms])
        XCTAssertEqual(line.poll(now: 1200 * ms).map(\.captureNs), [1110 * ms])
        XCTAssertNil(line.nextDeadlineNs)
    }
}

final class DepthAdmissionTests: XCTestCase {
    func testLatestOnlyWithOnePending() {
        var a = DepthAdmission(maxPending: 1, depthFps: 0)
        XCTAssertTrue(a.admit(captureNs: 0, enabled: true))     // runs
        XCTAssertTrue(a.admit(captureNs: 16 * ms, enabled: true)) // waits
        XCTAssertFalse(a.admit(captureNs: 33 * ms, enabled: true)) // queue full: no depth for this frame
        a.finished()
        XCTAssertTrue(a.admit(captureNs: 50 * ms, enabled: true))
        XCTAssertFalse(a.admit(captureNs: 66 * ms, enabled: false)) // paused
    }

    func testDepthFpsCap() {
        var a = DepthAdmission(maxPending: 4, depthFps: 30)
        XCTAssertTrue(a.admit(captureNs: 0, enabled: true))
        XCTAssertFalse(a.admit(captureNs: 16_666_667, enabled: true))
        XCTAssertTrue(a.admit(captureNs: 33_333_333, enabled: true))
        a.setDepthFps(0)
        XCTAssertTrue(a.admit(captureNs: 50_000_000, enabled: true))
    }
}

final class StreamDecisionTests: XCTestCase {
    func testGeometryKeepsAspectWithEvenSizes() {
        XCTAssertTrue(StreamGeometry.fit(displayWidth: 3024, displayHeight: 1964, maxWidth: 1920, maxHeight: 1080)
                      == (1662, 1080))
        XCTAssertTrue(StreamGeometry.fit(displayWidth: 2560, displayHeight: 1440, maxWidth: 1920, maxHeight: 1080)
                      == (1920, 1080))
        // never upscales
        XCTAssertTrue(StreamGeometry.fit(displayWidth: 1280, displayHeight: 800, maxWidth: 1920, maxHeight: 1080)
                      == (1280, 800))
        // odd results become even
        let s = StreamGeometry.fit(displayWidth: 1001, displayHeight: 777, maxWidth: 4000, maxHeight: 4000)
        XCTAssertEqual(s.width % 2, 0)
        XCTAssertEqual(s.height % 2, 0)
        XCTAssertTrue(StreamGeometry.fit(displayWidth: 5120, displayHeight: 2160, maxWidth: 2560, maxHeight: 1440)
                      == (2560, 1080))
    }

    func testInitialBitrate() {
        XCTAssertEqual(InitialBitrate.kbps(width: 1920, height: 1080, fps: 60, maxKbps: 100_000), 20_000)
        XCTAssertEqual(InitialBitrate.kbps(width: 2560, height: 1440, fps: 60, maxKbps: 100_000), 30_000)
        XCTAssertEqual(InitialBitrate.kbps(width: 2560, height: 1440, fps: 60, maxKbps: 25_000), 25_000)
        XCTAssertLessThan(InitialBitrate.kbps(width: 1280, height: 720, fps: 60, maxKbps: 100_000), 20_000)
        XCTAssertGreaterThanOrEqual(InitialBitrate.kbps(width: 64, height: 64, fps: 1, maxKbps: 100_000), 2_000)
    }

    func testHostCaps() {
        let caps = HostCapabilities.compute(videoCodecs: [.hevc, .h264], audioCodecs: [.opus, .aacELD, .aacLC])
        XCTAssertEqual(caps, 0b1111_1111)
        XCTAssertEqual(HostCapabilities.compute(videoCodecs: [.h264], audioCodecs: []), 0b1110_0010)
    }

    func testRequestFlags() {
        let r = StreamStartRequest(flags: 0b1011)
        XCTAssertTrue(r.wantsDepth)
        XCTAssertTrue(r.wantsInput)
        XCTAssertFalse(r.muteMac)
        XCTAssertTrue(r.aligned)
        XCTAssertTrue(StreamParamsUpdate(flags: 0b01).depthPaused)
        XCTAssertTrue(StreamParamsUpdate(flags: 0b10).audioMuted)
    }

    func testStatusTenths() {
        XCTAssertEqual(HostStatusInfo.tenths(59.94), 599)
        XCTAssertEqual(HostStatusInfo.tenths(nil), 0)
        XCTAssertEqual(HostStatusInfo.tenths(.nan), 0)
        XCTAssertEqual(HostStatusInfo.tenths(1e9), UInt16.max)
    }

    func testRollingWindow() {
        var w = RollingWindow(spanNs: 1_000 * ms)
        for i in 0..<60 { w.add(Double(i), at: UInt64(i) * 16 * ms) }
        XCTAssertEqual(w.rate(now: 960 * ms), 60, accuracy: 2)
        w.trim(now: 2_000 * ms)
        XCTAssertEqual(w.count, 0)
    }
}
