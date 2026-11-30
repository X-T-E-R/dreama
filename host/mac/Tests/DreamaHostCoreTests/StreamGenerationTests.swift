import DreamaHostCore
import XCTest

/// `HostService.stopStream(generation:)`: the stop of a superseded stream, reported late by the
/// server, must not end the stream that replaced it.
final class StreamGenerationTests: XCTestCase {
    final class NullSink: MediaSink {
        func submitVideo(_ frame: EncodedVideoFrame) {}
        func submitDepth(_ frame: DepthFrameOutput) {}
        func submitAudio(_ packet: AudioPacketOutput) {}
        var sendBacklogNs: UInt64 { 0 }
    }

    func start(_ service: HostService, generation: UInt64, sink: MediaSink) async -> Result<StreamSetupInfo, StreamStartFailure> {
        await withCheckedContinuation { cont in
            service.startStream(StreamStartRequest(maxWidth: 640, maxHeight: 360, fps: 30), generation: generation,
                                deviceName: "test", sink: sink) { cont.resume(returning: $0) }
        }
    }

    func testStaleStopLeavesTheNewerStreamRunning() async throws {
        guard !VideoEncoder.availableCodecs(requireHardware: false).isEmpty else {
            throw XCTSkip("no VideoToolbox encoder on this machine")
        }
        var options = HostService.Options()
        options.capture = .synthetic(width: 640, height: 360)
        options.model = .none
        options.requireHardwareEncoder = false
        let service = HostService(options: options)
        let sink = NullSink()
        defer { service.stopStream() }

        guard case .success = await start(service, generation: 1, sink: sink) else { return XCTFail("start 1") }
        XCTAssertTrue(service.isStreaming)
        guard case .success = await start(service, generation: 2, sink: sink) else { return XCTFail("start 2") }

        service.stopStream(generation: 1) // the superseded stream's late stop
        XCTAssertTrue(service.isStreaming, "a stale stop is a no-op")
        service.stopStream(generation: 3) // a generation that never ran
        XCTAssertTrue(service.isStreaming)
        service.stopStream(generation: 2)
        XCTAssertFalse(service.isStreaming)

        // Without a generation (the Mac user's stop) any stream ends.
        guard case .success = await start(service, generation: 4, sink: sink) else { return XCTFail("start 4") }
        service.stopStream()
        XCTAssertFalse(service.isStreaming)
        service.stopStream(generation: 4)
        XCTAssertFalse(service.isStreaming)
    }
}
