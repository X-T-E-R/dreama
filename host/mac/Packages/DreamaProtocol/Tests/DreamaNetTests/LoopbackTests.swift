@testable import DreamaNet
import XCTest

/// End-to-end over real TLS (Network.framework) and UDP on 127.0.0.1.
final class LoopbackTests: XCTestCase {
    var dirs: [URL] = []

    override func tearDown() {
        for d in dirs { try? FileManager.default.removeItem(at: d) }
        dirs = []
        super.tearDown()
    }

    func tempDir(_ name: String) throws -> URL {
        let d = try makeTempDirectory(name)
        dirs.append(d)
        return d
    }

    /// Pairing, then 300 video frames (~40 KB P, ~150 KB IDR every 60 and on request), depth on every
    /// other frame and 10 ms audio over a link dropping 2 % of the host's datagrams.
    func testPairAndStreamOverLossyLoopback() async throws {
        let delegate = RecordingDelegate()
        let server = try makeServer(try tempDir("host"), delegate: delegate,
                                    conditioner: LinkConditioner(dropRate: 0.02, seed: 7))
        try server.start()
        defer { server.stop() }
        server.openPairing()
        let port = server.controlPort
        XCTAssertNotEqual(port, 0)

        let log = EventLog()
        let clientDir = try tempDir("client")
        let client = try makeClient(clientDir, log: log)
        defer { client.disconnect() }

        // HELLO / HELLO_ACK
        let ack = try await client.connect(host: "127.0.0.1", port: port)
        XCTAssertFalse(ack.paired)
        XCTAssertEqual(ack.hostId, server.hostId)
        XCTAssertEqual(ack.hostName, "Test Mac")

        // Pairing with the PIN the Mac shows.
        let trusted = try await client.pair(pinProvider: pinFrom(delegate))
        XCTAssertEqual(trusted.fingerprintHex, server.hostFingerprintHex)
        XCTAssertEqual(trusted.hostId, server.hostId)
        XCTAssertEqual(delegate.pins.first?.deviceName, "Test PICO")
        XCTAssertEqual(delegate.pins.first?.pin.count, 6)
        XCTAssertEqual(delegate.pins.first?.deviceFingerprintPrefix, String(client.fingerprintHex.prefix(16)))
        assertTrue(await eventually { delegate.pairingEnded.count == 1 })
        XCTAssertEqual(delegate.pairingEnded.first?.0, .paired)
        XCTAssertEqual(delegate.pairingEnded.first?.1?.fingerprintHex, client.fingerprintHex)
        XCTAssertEqual(server.pairedDevices().map(\.fingerprintHex), [client.fingerprintHex])
        XCTAssertEqual(client.trustStore.host(id: server.hostId)?.fingerprintHex, server.hostFingerprintHex)
        XCTAssertEqual(filePermissions(server.configuration.stateDirectory.appendingPathComponent("paired-devices.json")), 0o600)
        XCTAssertEqual(filePermissions(clientDir.appendingPathComponent("trusted-hosts.json")), 0o600)

        // START_STREAM → STREAM_STARTED.
        let started = try await client.startStream(StartStreamRequest())
        XCTAssertNotEqual(started.sessionId, 0)
        XCTAssertNotEqual(started.udpPort, 0)
        XCTAssertEqual(started.mediaKey.count, 32)
        XCTAssertEqual(started.setup.width, 1920)
        XCTAssertEqual(delegate.startRequests.count, 1)

        // The host asks for a keyframe once it learned the headset's UDP address.
        assertTrue(await eventually { delegate.keyframeRequests >= 1 }, "UDP_HELLO must reach the host")

        let sent = await produce(server: server, delegate: delegate, frames: 300)

        assertTrue(await eventually(3) { log.video.last?.frameId == 300 && log.depth.last?.frameId == 300 },
                      "last frame delivered (got \(log.video.last?.frameId ?? 0))")
        let video = log.video
        let ids = video.map(\.frameId)
        XCTAssertEqual(ids, ids.sorted(), "frameId order")
        XCTAssertEqual(Set(ids).count, ids.count, "no duplicates")
        XCTAssertGreaterThanOrEqual(ids.count, 285, "delivered \(ids.count) of 300 at 2 % loss")
        var retransmitted = 0
        for v in video {
            guard let s = sent.video[v.frameId] else { XCTFail("unknown frame \(v.frameId)"); continue }
            XCTAssertEqual(v.data, s.data, "frame \(v.frameId) bytes")
            XCTAssertEqual(v.isKeyframe, s.isKeyframe)
            XCTAssertEqual(v.hasDepth, s.hasDepth)
            XCTAssertEqual(v.captureTimeNs, s.captureTimeNs)
            XCTAssertLessThan(v.hostDelayUs, 1_000_000)
            if let at = v.receivedCompleteAtNs { XCTAssertGreaterThan(at, v.captureTimeNs) }
            retransmitted += v.retransmittedFragments
        }
        XCTAssertGreaterThan(retransmitted, 0, "losses must have been repaired by NACK")
        XCTAssertTrue(video.suffix(200).allSatisfy { $0.receivedCompleteAtNs != nil }, "clock sync established")
        for (a, b) in zip(video, video.dropFirst()) where b.frameId != a.frameId + 1 {
            XCTAssertTrue(b.isKeyframe, "frame \(b.frameId) after a gap must be a keyframe")
        }

        // Depth: aligned with video frames that carry the hasDepth flag.
        let depth = log.depth
        let depthIds = depth.map(\.frameId)
        XCTAssertEqual(depthIds, depthIds.sorted())
        XCTAssertGreaterThanOrEqual(depth.count, 140, "depth delivered \(depth.count) of 150")
        for d in depth {
            XCTAssertEqual(d.payload, sent.depth[d.frameId], "depth \(d.frameId)")
            XCTAssertEqual(sent.video[d.frameId]?.hasDepth, true, "depth \(d.frameId) has a matching video frame")
        }
        let videoWithDepth = Set(video.filter(\.hasDepth).map(\.frameId))
        XCTAssertGreaterThanOrEqual(Set(depthIds).intersection(videoWithDepth).count, 135)

        // Audio: unreliable, but most of it arrives, in sequence.
        let audio = log.audio
        XCTAssertGreaterThanOrEqual(Double(audio.count), Double(sent.audioCount) * 0.9, "audio \(audio.count)/\(sent.audioCount)")
        XCTAssertEqual(audio.map(\.streamSeq), audio.map(\.streamSeq).sorted())
        XCTAssertTrue(audio.allSatisfy { $0.samples == 480 && $0.data.count == 160 })

        let stats = client.statistics()
        XCTAssertGreaterThan(stats.nackPacketsSent, 0)
        XCTAssertGreaterThan(stats.feedbackSent, 10)
        XCTAssertNotNil(stats.clockRttNs)
        XCTAssertLessThan(abs(stats.clockOffsetNs ?? .max), 5_000_000, "same machine: offset ~0")
        let host = try XCTUnwrap(server.mediaStats())
        XCTAssertGreaterThan(host.retransmits, 0)
        XCTAssertGreaterThan(host.feedbackReceived, 10)
        XCTAssertEqual(host.authFailures, 0)

        // Input and SET_STREAM_PARAMS reach the delegate.
        client.send(input: .key(vk: 0x31, down: true, modifiers: 2))
        client.send(input: .text("hello 深度"))
        client.setStreamParams(StreamParams(maxBitrateKbps: 30_000, fps: 60, depthFps: 15, flags: 0, convergence: 0.25, strength: 1))
        assertTrue(await eventually { delegate.inputs.count == 2 && delegate.params.count == 1 })
        XCTAssertEqual(delegate.inputs, [.key(vk: 0x31, down: true, modifiers: 2), .text("hello 深度")])
        XCTAssertEqual(delegate.params.first?.depthFps, 15)

        // STATUS round trip.
        let status = HostStatusSnapshot(flags: 0b11, bitrateKbps: 12_345, fps10: 600, depthFps10: 150, encodeMs10: 30, depthMs10: 90)
        server.updateStatus(status)
        assertTrue(await eventually { log.statuses.contains(status) })

        // A dead uplink pauses the stream after 3 s; traffic resumes it.
        client.suppressUplink = true
        assertTrue(await eventually(6) { delegate.paused == [true] }, "paused after 3 s of silence")
        client.suppressUplink = false
        assertTrue(await eventually(3) { delegate.paused == [true, false] })

        // Removing the device on the Mac drops the connection with BYE(2).
        server.removePairedDevice(fingerprintHex: client.fingerprintHex)
        assertTrue(await eventually { log.disconnected })
        XCTAssertEqual(log.byes.map(\.reason), [.notPaired])
        XCTAssertTrue(server.pairedDevices().isEmpty)
        assertTrue(await eventually { delegate.stopped.count == 1 })
        XCTAssertNil(server.mediaStats())
    }

    struct SentFrame { var data: Data; var isKeyframe: Bool; var hasDepth: Bool; var captureTimeNs: UInt64 }
    struct Sent { var video: [UInt32: SentFrame] = [:]; var depth: [UInt32: Data] = [:]; var audioCount = 0 }

    /// Producer at ~60 fps on its own thread: IDR every 60 frames and whenever the host asks.
    func produce(server: DreamaServer, delegate: RecordingDelegate, frames: Int) async -> Sent {
        await withCheckedContinuation { (cont: CheckedContinuation<Sent, Never>) in
            Thread {
                var sent = Sent()
                let clock = UptimeRawClock.shared
                let start = clock.nowNs()
                var nextAudio = start
                for fid in UInt32(1)...UInt32(frames) {
                    let due = start + UInt64(fid - 1) * 16_666_667
                    while clock.nowNs() < due {
                        if clock.nowNs() >= nextAudio {
                            server.submitAudio(AudioPacketOut(captureTimeNs: clock.nowNs(), samples: 480,
                                                              data: frameBytes(frameId: UInt32(sent.audioCount), size: 160, salt: 99)))
                            sent.audioCount += 1
                            nextAudio += 10_000_000
                        }
                        usleep(500)
                    }
                    let requested = delegate.takeKeyframeRequest()
                    let key = fid == 1 || (fid - 1) % 60 == 0 || requested
                    let hasDepth = fid % 2 == 0
                    let now = clock.nowNs()
                    let data = frameBytes(frameId: fid, size: key ? 150_000 : 40_000)
                    sent.video[fid] = SentFrame(data: data, isKeyframe: key, hasDepth: hasDepth, captureTimeNs: now)
                    server.submitVideo(VideoFrameOut(frameId: fid, captureTimeNs: now, isKeyframe: key, hasDepth: hasDepth,
                                                     hasParameterSets: key, data: data))
                    if hasDepth {
                        let header = DepthDataHeader(width: 512, height: 288, kind: 0, format: 0, codec: 1, lo: 0.1, hi: 10,
                                                     modelMs10: 120)
                        let payload = DepthDataHeader.pack(header: header, pixels: frameBytes(frameId: fid, size: 6000, salt: 7))
                        sent.depth[fid] = payload
                        server.submitDepth(DepthFrameOut(frameId: fid, captureTimeNs: now, hostDelayUs: 12_000, payload: payload))
                    }
                }
                cont.resume(returning: sent)
            }.start()
        }
    }

    func testWrongPinThenRejectThenUnpairedStartIsRefused() async throws {
        let delegate = RecordingDelegate()
        var limits = ServerLimits()
        limits.pairingBackoffBaseNs = 0 // the per-source backoff has its own test
        let server = try makeServer(try tempDir("host"), delegate: delegate, limits: limits)
        try server.start()
        defer { server.stop() }
        server.openPairing()
        let log = EventLog()
        let client = try makeClient(try tempDir("client"), log: log)
        defer { client.disconnect() }

        // Wrong PIN: PAIR_RESULT(1) and the host closes the connection.
        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        do {
            _ = try await client.pair(pinProvider: pinFrom(delegate) { pin in
                PairingPIN.format((PairingPIN.parse(pin)! + 1) % 1_000_000)
            })
            XCTFail("wrong PIN must fail")
        } catch let e as DreamaClientError {
            guard case .pairingFailed(.wrongPin, _) = e else { return XCTFail("\(e)") }
        }
        assertTrue(await eventually { delegate.pairingEnded.map(\.0) == [.wrongPin] })
        XCTAssertTrue(server.pairedDevices().isEmpty)
        assertTrue(await eventually { log.disconnected })

        // The user rejects on the Mac: PAIR_RESULT(4).
        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        do {
            _ = try await client.pair(pinProvider: { _ in
                _ = await eventually { delegate.pins.count == 2 }
                server.rejectPendingPairing()
                try? await Task.sleep(nanoseconds: 2_000_000_000)
                return nil
            })
            XCTFail("rejected pairing must fail")
        } catch let e as DreamaClientError {
            guard case .pairingFailed(.rejected, _) = e else { return XCTFail("\(e)") }
        }
        assertTrue(await eventually { delegate.pairingEnded.map(\.0) == [.wrongPin, .rejected] })
        XCTAssertEqual(delegate.pins.count, 2, "each attempt gets its own PIN")
        XCTAssertNotEqual(delegate.pins[0].pin, delegate.pins[1].pin, "a failed PIN is never offered again")

        // An unpaired headset asking for a stream is dropped with BYE(2).
        do { _ = try await client.startStream(StartStreamRequest()); XCTFail("client refuses locally") } catch {
            XCTAssertEqual(error as? DreamaClientError, .notPaired)
        }
        client.sendRawControlForTesting(.startStream(StartStreamRequest()))
        // The first BYE(0) closed the wrong-PIN connection; after PAIR_RESULT(4) the connection stays open (the spec only mandates closing on a wrong PIN).
        assertTrue(await eventually { log.byes.map(\.reason) == [.normal, .notPaired] }, "\(log.byes)")
        XCTAssertTrue(delegate.startRequests.isEmpty)
    }

    func testIdentityPersistsAndPinnedHostChangeIsDetected() async throws {
        let hostDir = try tempDir("host")
        let delegate = RecordingDelegate()
        var server: DreamaServer? = try makeServer(hostDir, delegate: delegate)
        let fp = try XCTUnwrap(server?.hostFingerprintHex)
        let hostId = try XCTUnwrap(server?.hostId)
        XCTAssertEqual(fp.count, 64)
        XCTAssertNotNil(UUID(uuidString: hostId))
        // Same state directory → same identity.
        let again = try makeServer(hostDir, delegate: delegate)
        XCTAssertEqual(again.hostFingerprintHex, fp)
        XCTAssertEqual(again.hostId, hostId)
        for f in ["identity/host.p12", "identity/host.p12.pass", "host-id"] {
            XCTAssertEqual(filePermissions(hostDir.appendingPathComponent(f)), 0o600, f)
        }
        XCTAssertEqual(filePermissions(hostDir.appendingPathComponent("identity")), 0o700)
        let contents = try FileManager.default.contentsOfDirectory(atPath: hostDir.appendingPathComponent("identity").path)
        XCTAssertEqual(Set(contents), ["host.p12", "host.p12.pass", "host.cert.pem"], "no unencrypted private key left behind")

        try server?.start()
        server?.openPairing()
        let log = EventLog()
        let clientDir = try tempDir("client")
        let client = try makeClient(clientDir, log: log)
        _ = try await client.connect(host: "127.0.0.1", port: try XCTUnwrap(server?.controlPort))
        _ = try await client.pair(pinProvider: pinFrom(delegate))
        client.disconnect()
        server?.stop()
        server = nil

        // Reconnect to the same host: paired.
        let server2 = try makeServer(hostDir, delegate: delegate)
        try server2.start()
        let client2 = try makeClient(clientDir, log: log)
        let ack = try await client2.connect(host: "127.0.0.1", port: server2.controlPort)
        XCTAssertTrue(ack.paired, "paired devices survive a restart")
        XCTAssertTrue(client2.isPaired)
        client2.disconnect()
        server2.stop()

        // A different certificate claiming the same host id: the pinned client refuses it.
        let impostorDir = try tempDir("impostor")
        try FileManager.default.copyItem(at: hostDir.appendingPathComponent("host-id"), to: impostorDir.appendingPathComponent("host-id"))
        let impostor = try makeServer(impostorDir, delegate: RecordingDelegate())
        XCTAssertEqual(impostor.hostId, hostId)
        XCTAssertNotEqual(impostor.hostFingerprintHex, fp)
        try impostor.start()
        defer { impostor.stop() }
        let client3 = try makeClient(clientDir, log: log)
        do {
            _ = try await client3.connect(host: "127.0.0.1", port: impostor.controlPort)
            XCTFail("a changed host identity must be refused")
        } catch {
            XCTAssertEqual(error as? DreamaClientError, .hostIdentityChanged)
        }
    }
}
