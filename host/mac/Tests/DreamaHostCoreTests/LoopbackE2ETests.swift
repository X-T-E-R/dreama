import CoreGraphics
import DreamaHostCore
import DreamaHostServer
import DreamaNet
import XCTest

/// End to end on 127.0.0.1: in-process `DreamaServer` + the real pipeline (synthetic capture,
/// VideoToolbox encode, fake depth model, audio encoder, input) ↔ `DreamaClient` + VideoToolbox
/// decode. Pairs with the PIN, streams, checks video decodes, depth matches its video frames,
/// audio arrives and input reaches the injector.
final class LoopbackE2ETests: XCTestCase {
    final class RecordingInjector: InputInjector {
        let lock = NSLock()
        var events: [DreamaHostCore.InputEvent] = []
        var releases = 0
        func handle(_ event: DreamaHostCore.InputEvent) { lock.withLock { events.append(event) } }
        func releaseAll() { lock.withLock { releases += 1 } }
        func setDisplay(_ id: CGDirectDisplayID) {}
    }

    final class PinBox: @unchecked Sendable {
        let lock = NSLock()
        var pin: String?
        var observed: [String?] = []
        func set(_ p: String?) { lock.withLock { pin = p; observed.append(p) } }
        func wait() async -> String? {
            for _ in 0..<250 {
                if let p = lock.withLock({ pin }) { return p }
                try? await Task.sleep(nanoseconds: 20_000_000)
            }
            return nil
        }
    }

    final class Received: @unchecked Sendable {
        let lock = NSLock()
        let decodeQueue = DispatchQueue(label: "e2e.decode")
        /// Decode queue only. Frames that arrive before the stream setup names the codec wait here.
        var decoder: VideoDecoder?
        var pendingFrames: [(UInt32, Data)] = []
        var videoIds: [UInt32] = []
        var hasDepthIds = Set<UInt32>()
        var decodedIds = Set<UInt32>()
        var depthIds: [UInt32] = []
        var videoArrivalNs: [UInt32: UInt64] = [:]
        var depthArrivalNs: [UInt32: UInt64] = [:]
        var depthPayloadErrors = 0
        var audio = 0
        var keyframes = 0
        var statuses = 0

        /// Decode queue.
        func decode(_ id: UInt32, _ data: Data) {
            guard decoder?.decode(data) != nil else { return }
            lock.withLock { _ = decodedIds.insert(id) }
        }

        func setDecoder(_ d: VideoDecoder) {
            decodeQueue.async { [self] in
                decoder = d
                for (id, data) in pendingFrames { decode(id, data) }
                pendingFrames.removeAll()
            }
        }

        func handle(_ e: DreamaClientEvent) {
            lock.lock(); defer { lock.unlock() }
            switch e {
            case .video(let v):
                videoIds.append(v.frameId)
                videoArrivalNs[v.frameId] = HostClock.nowNs()
                if v.hasDepth { hasDepthIds.insert(v.frameId) }
                if v.isKeyframe { keyframes += 1 }
                let data = v.data, id = v.frameId
                decodeQueue.async { [self] in
                    guard decoder != nil else { pendingFrames.append((id, data)); return }
                    decode(id, data)
                }
            case .depth(let d):
                depthIds.append(d.frameId)
                depthArrivalNs[d.frameId] = HostClock.nowNs()
                if (try? DepthPayload.decode(d.payload)) == nil { depthPayloadErrors += 1 }
            case .audio:
                audio += 1
            case .status:
                statuses += 1
            default:
                break
            }
        }
    }

    func tempDir(_ name: String) throws -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("dreama-e2e-\(name)-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: url) }
        return url
    }

    func runLoopback(aligned: Bool, seconds: Double) async throws -> (Received, RecordingInjector, PinBox) {
        guard !VideoEncoder.availableCodecs(requireHardware: false).isEmpty else {
            throw XCTSkip("no VideoToolbox encoder on this machine")
        }
        var options = HostService.Options()
        options.capture = .synthetic(width: 1280, height: 720)
        options.model = .fake(delayMs: 25)
        options.requireHardwareEncoder = false
        let injector = RecordingInjector()
        let service = HostService(options: options, injector: injector)
        service.loadModel()
        for _ in 0..<200 where service.modelAvailable == false { try await Task.sleep(nanoseconds: 10_000_000) }
        XCTAssertTrue(service.modelAvailable)

        let pins = PinBox()
        let bridge = try HostServerBridge.start(service: service, port: 0, stateDirectory: try tempDir("host"),
                                                hostName: "e2e-host", advertise: false, pairingObserver: pins.set)
        defer { bridge.stop() }
        XCTAssertNotEqual(bridge.controlPort, 0)

        let client = try DreamaClient(configuration: .init(deviceName: "e2e-headset",
                                                           clientCaps: ClientCaps.hevc | ClientCaps.h264 | ClientCaps.opus
                                                               | ClientCaps.aacLC | ClientCaps.aacELD
                                                               | ClientCaps.depthKind0 | ClientCaps.sendsInput,
                                                           stateDirectory: try tempDir("client")))
        defer { client.disconnect() }
        let ack = try await client.connect(host: "127.0.0.1", port: bridge.controlPort)
        XCTAssertFalse(ack.paired)
        XCTAssertEqual(ack.hostCaps & HostCaps.depthKind0, HostCaps.depthKind0)
        // Pairing is refused until the user opens it (「配对新头显…」).
        do {
            _ = try await client.pair { _ in await pins.wait() }
            XCTFail("pairing is not open")
        } catch let e as DreamaClientError {
            XCTAssertEqual(e, .pairingFailed(.notOpen, retryAfterSec: 0))
        }
        bridge.openPairing()
        for _ in 0..<200 where !service.pairingWindow.isOpen { try await Task.sleep(nanoseconds: 10_000_000) }
        XCTAssertNotNil(service.pairingWindow.closesAt)
        _ = try await client.pair { _ in await pins.wait() }
        XCTAssertEqual(bridge.pairedDevices().map(\.name), ["e2e-headset"])
        // A successful pairing closes it again; the bridge passes that on to the service.
        for _ in 0..<200 where service.pairingWindow.isOpen { try await Task.sleep(nanoseconds: 10_000_000) }
        XCTAssertEqual(service.pairingWindow, .closed)

        let received = Received()
        client.eventHandler = { received.handle($0) }
        var flags = StartStreamRequest.Flag.depth | StartStreamRequest.Flag.input
        if aligned { flags |= StartStreamRequest.Flag.alignedDepth }
        let started = try await client.startStream(StartStreamRequest(
            videoCodecs: 0b11, audioCodecs: 0b111, flags: flags, maxWidth: 1280, maxHeight: 720, fps: 30,
            maxBitrateKbps: 8000, depthWidth: 256, depthHeight: 144))
        XCTAssertEqual(started.setup.width, 1280)
        XCTAssertEqual(started.setup.height, 720)
        XCTAssertEqual(started.setup.depthWidth, 256)
        XCTAssertNotEqual(started.setup.audioCodec, 0)
        XCTAssertFalse(started.setup.audioConfig.isEmpty)
        let codec: VideoCodec = started.setup.videoCodec == 2 ? .h264 : .hevc
        received.setDecoder(VideoDecoder(codec: codec))
        XCTAssertTrue(service.isStreaming)

        try await Task.sleep(nanoseconds: UInt64(seconds / 2 * 1e9))
        client.send(input: .pointerMove(x: 32768, y: 32768))
        client.send(input: .pointerButton(button: 0, down: true))
        client.send(input: .pointerButton(button: 0, down: false))
        client.send(input: .key(vk: 0x41, down: true, modifiers: 0b1000))
        client.send(input: .key(vk: 0x41, down: false, modifiers: 0b1000))
        client.send(input: .scroll(dx: 0, dy: 120))
        client.send(input: .text("你好"))
        try await Task.sleep(nanoseconds: UInt64(seconds / 2 * 1e9))

        client.stopStream()
        for _ in 0..<200 where service.isStreaming || injector.lock.withLock({ injector.releases == 0 }) {
            try await Task.sleep(nanoseconds: 10_000_000)
        }
        XCTAssertFalse(service.isStreaming, "server reported the stop to the service")
        received.decodeQueue.sync {}
        return (received, injector, pins)
    }

    func check(_ r: Received, seconds: Double) {
        r.lock.lock(); defer { r.lock.unlock() }
        print("e2e: video \(r.videoIds.count) decoded \(r.decodedIds.count) depth \(r.depthIds.count) audio \(r.audio)")
        let expected = Int(seconds * 30 * 0.6)
        XCTAssertGreaterThan(r.videoIds.count, expected, "video frames")
        XCTAssertGreaterThan(r.decodedIds.count, expected, "decoded frames")
        XCTAssertEqual(r.videoIds, r.videoIds.sorted(), "video in order")
        XCTAssertGreaterThanOrEqual(r.keyframes, 1)
        XCTAssertGreaterThan(r.depthIds.count, Int(seconds * 3), "depth frames (debug build, busy machine: ~6-12 fps)")
        XCTAssertEqual(r.depthPayloadErrors, 0)
        // every depth frame belongs to a decoded video frame that promised depth
        for id in r.depthIds {
            XCTAssertTrue(r.hasDepthIds.contains(id), "depth \(id) without a hasDepth video frame")
            XCTAssertTrue(r.decodedIds.contains(id), "depth \(id) for a video frame that did not decode")
        }
        XCTAssertGreaterThan(r.audio, Int(seconds * 50), "audio packets")
        XCTAssertGreaterThan(r.statuses, 0)
    }

    func checkInput(_ injector: RecordingInjector) {
        injector.lock.lock(); defer { injector.lock.unlock() }
        XCTAssertEqual(injector.events, [
            .pointerMove(x: 32768, y: 32768), .button(0, down: true), .button(0, down: false),
            .key(vk: 0x41, down: true, modifiers: .command), .key(vk: 0x41, down: false, modifiers: .command),
            .scroll(dx: 0, dy: 120), .text("你好")
        ])
        XCTAssertGreaterThanOrEqual(injector.releases, 1, "input released when the stream stopped")
    }

    /// Depth arrival minus its video's arrival, ms, per frame that has both.
    func depthLagMs(_ r: Received) -> [Double] {
        r.lock.withLock {
            r.depthArrivalNs.compactMap { id, depthNs in
                r.videoArrivalNs[id].map { Double(Int64(bitPattern: depthNs &- $0)) / 1e6 }
            }.sorted()
        }
    }

    func testLoopbackDefaultMode() async throws {
        let (received, injector, pins) = try await runLoopback(aligned: false, seconds: 3)
        check(received, seconds: 3)
        checkInput(injector)
        // video does not wait for depth: the 25 ms model shows up as depth lag
        let lag = depthLagMs(received)
        XCTAssertGreaterThan(lag[lag.count / 2], 15, "median depth lag \(lag[lag.count / 2]) ms")
        // the bench PIN hook saw the PIN once and its removal
        pins.lock.withLock {
            XCTAssertEqual(pins.observed.compactMap { $0 }.count, 1)
            XCTAssertEqual(pins.observed.first.flatMap { $0 }?.count, 6)
            XCTAssertEqual(pins.observed.dropFirst().compactMap { $0 }.count, 0, "afterwards only removals")
        }
    }

    func testLoopbackAlignedModeSendsDepthBeforeItsVideo() async throws {
        let (received, injector, _) = try await runLoopback(aligned: true, seconds: 3)
        check(received, seconds: 3)
        checkInput(injector)
        // video is held until its depth is done: both arrive at about the same time ("基本同时到")
        let lag = depthLagMs(received)
        XCTAssertLessThan(abs(lag[lag.count / 2]), 8, "median depth lag \(lag[lag.count / 2]) ms")
    }
}
