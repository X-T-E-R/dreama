@testable import DreamaNet
import XCTest

/// Thread-safe value holder for closures that outlive a test step.
private final class LockedBox<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var _value: T
    init(_ value: T) { _value = value }
    var value: T {
        get { lock.lock(); defer { lock.unlock() }; return _value }
        set { lock.lock(); _value = newValue; lock.unlock() }
    }
}

/// Connection limits, pairing limits, trust-store failures and stream generations, over real TLS on
/// 127.0.0.1 with shortened limits.
final class ServerLimitsTests: XCTestCase {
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

    private func streamStops(_ log: EventLog) -> [StopReason] {
        log.events.compactMap { if case let .streamStopped(r) = $0 { return r }; return nil }
    }

    // MARK: A. Control-listener exhaustion

    /// Unpaired connections that only PING can neither fill the listener nor stay forever: when their
    /// pool is full the oldest makes room, a paired headset always gets in, and each is closed after
    /// its lifetime.
    func testUnpairedConnectionsAreEvictedAndTimeLimitedWhilePairedOnesStay() async throws {
        let delegate = RecordingDelegate()
        var limits = ServerLimits()
        limits.maxUnpairedConnections = 2
        limits.unpairedLifetimeNs = 3_000_000_000
        let server = try makeServer(try tempDir("host"), delegate: delegate, limits: limits)
        try server.start()
        defer { server.stop() }
        server.openPairing()
        let port = server.controlPort

        let pLog = EventLog()
        let pDir = try tempDir("paired")
        let first = try makeClient(pDir, log: pLog)
        _ = try await first.connect(host: "127.0.0.1", port: port)
        _ = try await first.pair(pinProvider: pinFrom(delegate))
        first.disconnect()

        // Three unpaired headsets that only PING: the third pushes out the first.
        var logs: [EventLog] = []
        var idle: [DreamaClient] = []
        for i in 0..<3 {
            let log = EventLog()
            let c = try makeClient(try tempDir("idle\(i)"), log: log)
            let ack = try await c.connect(host: "127.0.0.1", port: port)
            XCTAssertFalse(ack.paired)
            logs.append(log)
            idle.append(c)
        }
        defer { idle.forEach { $0.disconnect() } }
        assertTrue(await eventually { logs[0].byes.map(\.reason) == [.tooManyConnections] }, "\(logs[0].byes)")

        // The paired headset gets in although the unpaired pool is full (the oldest makes room).
        let paired = try makeClient(pDir, log: pLog)
        defer { paired.disconnect() }
        let ack = try await paired.connect(host: "127.0.0.1", port: port)
        XCTAssertTrue(ack.paired)
        assertTrue(await eventually { logs[1].byes.map(\.reason) == [.tooManyConnections] }, "\(logs[1].byes)")

        // The last unpaired one is closed at its lifetime; the paired one stays.
        assertTrue(await eventually(6) { logs[2].byes.map(\.reason) == [.notPaired] }, "\(logs[2].byes)")
        try await Task.sleep(nanoseconds: 500_000_000)
        XCTAssertTrue(pLog.byes.isEmpty, "\(pLog.byes)")
        XCTAssertFalse(pLog.disconnected)
        XCTAssertTrue(paired.isPaired)
        XCTAssertEqual(delegate.pins.count, 1)
    }

    /// A pairing in progress outlives the unpaired lifetime; when its headset leaves, the pairing slot
    /// is free at once and the next attempt gets a new PIN.
    func testPairingOutlivesUnpairedLifetimeAndItsSlotIsFreedOnDisconnect() async throws {
        let delegate = RecordingDelegate()
        var limits = ServerLimits()
        limits.unpairedLifetimeNs = 1_000_000_000
        limits.pairingBackoffBaseNs = 0
        let server = try makeServer(try tempDir("host"), delegate: delegate, limits: limits)
        try server.start()
        defer { server.stop() }
        server.openPairing()

        let bLog = EventLog()
        let b = try makeClient(try tempDir("b"), log: bLog)
        _ = try await b.connect(host: "127.0.0.1", port: server.controlPort)
        let pairing = Task {
            try await b.pair(pinProvider: { _ in
                _ = await eventually(10) { delegate.pairingEnded.count >= 1 }
                return nil
            })
        }
        assertTrue(await eventually { delegate.pins.count == 1 })
        try await Task.sleep(nanoseconds: 1_600_000_000)
        XCTAssertTrue(bLog.byes.isEmpty, "a pairing connection is not closed at the unpaired lifetime")
        XCTAssertFalse(bLog.disconnected)

        b.disconnect()
        do { _ = try await pairing.value; XCTFail("pairing must fail") } catch {}
        assertTrue(await eventually { delegate.pairingEnded.map(\.0) == [.cancelled] })

        let cLog = EventLog()
        let c = try makeClient(try tempDir("c"), log: cLog)
        defer { c.disconnect() }
        _ = try await c.connect(host: "127.0.0.1", port: server.controlPort)
        _ = try await c.pair(pinProvider: pinFrom(delegate, index: 1))
        XCTAssertEqual(delegate.pins.count, 2)
        XCTAssertNotEqual(delegate.pins[0].pin, delegate.pins[1].pin)
        assertTrue(await eventually { delegate.pairingEnded.map(\.0) == [.cancelled, .paired] })
    }

    /// After a cancelled attempt the same address must wait before PAIR_START works again; during the
    /// wait no PIN is shown on the Mac.
    func testPairStartIsBackedOffPerSourceAfterACancelledAttempt() async throws {
        let delegate = RecordingDelegate()
        var limits = ServerLimits()
        limits.pairingBackoffBaseNs = 1_500_000_000
        limits.pairingBackoffMaxNs = 10_000_000_000
        let server = try makeServer(try tempDir("host"), delegate: delegate, limits: limits)
        try server.start()
        defer { server.stop() }
        server.openPairing()

        let log = EventLog()
        let client = try makeClient(try tempDir("client"), log: log)
        defer { client.disconnect() }
        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        do {
            _ = try await client.pair(pinProvider: { _ in
                _ = await eventually { delegate.pins.count == 1 }
                return nil // the user cancels on the headset: it closes the connection
            })
            XCTFail("cancelled pairing must fail")
        } catch {}
        assertTrue(await eventually { delegate.pairingEnded.map(\.0) == [.cancelled] })

        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        do {
            _ = try await client.pair(pinProvider: pinFrom(delegate, index: 1))
            XCTFail("must be backed off")
        } catch let e as DreamaClientError {
            guard case let .pairingFailed(.busy, retry) = e else { return XCTFail("\(e)") }
            XCTAssertTrue((1...2).contains(retry), "retry after \(retry)")
        }
        XCTAssertEqual(delegate.pins.count, 1, "no PIN shown while backed off")

        // After the wait the same connection may pair, with a new PIN.
        try await Task.sleep(nanoseconds: 1_600_000_000)
        _ = try await client.pair(pinProvider: pinFrom(delegate, index: 1))
        XCTAssertEqual(delegate.pins.count, 2)
        XCTAssertNotEqual(delegate.pins[0].pin, delegate.pins[1].pin)
        XCTAssertEqual(server.pairedDevices().map(\.fingerprintHex), [client.fingerprintHex])
    }

    // MARK: D. PIN validity

    /// PAIR_READY carries the PIN's validity, and an unanswered PIN expires with PAIR_RESULT(2).
    func testUnansweredPinExpires() async throws {
        let delegate = RecordingDelegate()
        var limits = ServerLimits()
        limits.pinTimeoutNs = 1_000_000_000
        let server = try makeServer(try tempDir("host"), delegate: delegate, limits: limits)
        try server.start()
        defer { server.stop() }
        server.openPairing()
        let client = try makeClient(try tempDir("client"), log: EventLog())
        defer { client.disconnect() }
        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        let readyTimeout = LockedBox<UInt16>(0)
        let started = Date()
        do {
            _ = try await client.pair(pinProvider: { ready in
                readyTimeout.value = ready.timeoutSec
                _ = await eventually(5) { !delegate.pairingEnded.isEmpty }
                return delegate.pins.first?.pin
            })
            XCTFail("an expired PIN must fail")
        } catch let e as DreamaClientError {
            guard case .pairingFailed(.timeout, _) = e else { return XCTFail("\(e)") }
        }
        XCTAssertEqual(readyTimeout.value, 1)
        XCTAssertLessThan(Date().timeIntervalSince(started), 4)
        let expiresIn = try XCTUnwrap(delegate.pins.first?.expiresAt).timeIntervalSince(started)
        XCTAssertTrue((0.5...2).contains(expiresIn), "the Mac's prompt shows the same deadline (\(expiresIn) s)")
        assertTrue(await eventually { delegate.pairingEnded.map(\.0) == [.timedOut] })
        XCTAssertTrue(server.pairedDevices().isEmpty)
    }

    // MARK: C. Trust-store failure

    /// If the Mac cannot save the headset, the pairing fails with PAIR_RESULT(3) instead of reporting
    /// success, and neither side keeps a record.
    func testPairingFailsWhenThePairedDeviceCannotBeSaved() async throws {
        let delegate = RecordingDelegate()
        let hostDir = try tempDir("host")
        let server = try makeServer(hostDir, delegate: delegate)
        try server.start()
        defer { server.stop() }
        server.openPairing()
        // Read-only state directory: the atomic write of paired-devices.json fails.
        XCTAssertEqual(chmod(hostDir.path, 0o500), 0)
        defer { _ = chmod(hostDir.path, 0o700) }

        let log = EventLog()
        let client = try makeClient(try tempDir("client"), log: log)
        defer { client.disconnect() }
        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        do {
            _ = try await client.pair(pinProvider: pinFrom(delegate))
            XCTFail("pairing must fail when the Mac cannot save it")
        } catch let e as DreamaClientError {
            guard case let .pairingFailed(.busy, retry) = e else { return XCTFail("\(e)") }
            XCTAssertEqual(retry, ServerLimits().saveFailedRetryAfterSec)
        }
        assertTrue(await eventually { delegate.pairingEnded.map(\.0) == [.saveFailed] })
        XCTAssertNil(delegate.pairingEnded.first?.1)
        XCTAssertTrue(server.pairedDevices().isEmpty)
        XCTAssertFalse(client.isPaired)
        XCTAssertNil(client.trustStore.host(id: server.hostId), "the headset keeps no record either")
        assertTrue(await eventually { log.byes.map(\.reason) == [.normal] }, "\(log.byes)")
    }

    // MARK: B. Stream generations

    /// A START_STREAM still pending is superseded by another headset's: the first is told
    /// STOP_STREAM(3) at once, and the late stop of its prepared stream cannot end the new one.
    func testSupersededPendingStartIsToldAndItsStaleStopIsIgnored() async throws {
        let delegate = RecordingDelegate()
        let server = try makeServer(try tempDir("host"), delegate: delegate)
        try server.start()
        defer { server.stop() }
        server.openPairing()
        let port = server.controlPort
        let aLog = EventLog(), bLog = EventLog()
        let a = try makeClient(try tempDir("a"), log: aLog)
        let b = try makeClient(try tempDir("b"), log: bLog)
        defer { a.disconnect(); b.disconnect() }
        _ = try await a.connect(host: "127.0.0.1", port: port)
        _ = try await a.pair(pinProvider: pinFrom(delegate, index: 0))
        server.openPairing() // a pairing closes the window
        _ = try await b.connect(host: "127.0.0.1", port: port)
        _ = try await b.pair(pinProvider: pinFrom(delegate, index: 1))

        delegate.holdStarts = true
        let startA = Task { try await a.startStream(StartStreamRequest()) }
        assertTrue(await eventually { delegate.startGenerations.count == 1 })
        let startB = Task { try await b.startStream(StartStreamRequest()) }
        assertTrue(await eventually { delegate.startGenerations.count == 2 })
        let gA = delegate.startGenerations[0], gB = delegate.startGenerations[1]
        XCTAssertNotEqual(gA, gB)

        // A learns right away, before its pipeline even answers.
        do { _ = try await startA.value; XCTFail("A must be replaced") } catch {
            XCTAssertEqual(error as? DreamaClientError, .streamStopped(.replaced))
        }

        // A's pipeline answers late: the server reports that stream (and only it) stopped.
        delegate.releaseStart(generation: gA)
        assertTrue(await eventually { delegate.stoppedGenerations == [gA] }, "\(delegate.stoppedGenerations)")
        delegate.releaseStart(generation: gB)
        let started = try await startB.value
        XCTAssertNotEqual(started.sessionId, 0)

        // A stale failure report for A's generation is a no-op.
        server.stopStream(reason: .captureFailed, generation: gA)
        try await Task.sleep(nanoseconds: 300_000_000)
        XCTAssertEqual(delegate.stoppedGenerations, [gA])
        XCTAssertNotNil(server.mediaStats())
        XCTAssertTrue(streamStops(bLog).isEmpty)

        // The running stream's own generation ends it.
        server.stopStream(reason: .captureFailed, generation: gB)
        assertTrue(await eventually { self.streamStops(bLog) == [.captureFailed] })
        assertTrue(await eventually { delegate.stoppedGenerations == [gA, gB] })
        XCTAssertEqual(delegate.stopped, [.normal, .captureFailed])
        XCTAssertNil(server.mediaStats())

        // A failure reported for a start still pending answers that START_STREAM with the stop.
        let startC = Task { try await a.startStream(StartStreamRequest()) }
        assertTrue(await eventually { delegate.startGenerations.count == 3 })
        let gC = delegate.startGenerations[2]
        server.stopStream(reason: .encodeFailed, generation: gC)
        do { _ = try await startC.value; XCTFail("start must fail") } catch {
            XCTAssertEqual(error as? DreamaClientError, .streamStopped(.encodeFailed))
        }
        delegate.releaseStart(generation: gC)
        assertTrue(await eventually { delegate.stoppedGenerations == [gA, gB, gC] })
        XCTAssertNil(server.mediaStats())
    }
}
