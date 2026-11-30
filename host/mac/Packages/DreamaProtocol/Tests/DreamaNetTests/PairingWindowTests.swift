@testable import DreamaNet
import XCTest

/// The pairing window (PAIR_START only while the user has opened pairing on the Mac) and what a
/// failed attempt counts against, over real TLS on 127.0.0.1.
final class PairingWindowTests: XCTestCase {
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

    /// PAIR_START and the PAIR_RESULT code it got (only for starts that are refused: had the Mac
    /// answered PAIR_READY, this cancels and reports 4).
    private func pairStartResult(_ client: DreamaClient) async throws -> (PairResultCode, UInt16)? {
        do {
            _ = try await client.pair(pinProvider: { _ in nil })
            return nil
        } catch let e as DreamaClientError {
            if case let .pairingFailed(code, retry) = e { return (code, retry) }
            throw e
        }
    }

    // MARK: Window

    /// Outside the window PAIR_START gets PAIR_RESULT(5): no PIN, no prompt, nothing recorded (the
    /// default 5 s backoff and the 5-failure limit would both show), and the connection stays open.
    /// Inside it pairing works, and a success closes the window.
    func testPairStartOutsideTheWindowGetsResultFiveAndRecordsNothing() async throws {
        let delegate = RecordingDelegate()
        let server = try makeServer(try tempDir("host"), delegate: delegate)
        try server.start()
        defer { server.stop() }
        XCTAssertEqual(server.pairingWindowState, .closed)

        let log = EventLog()
        let client = try makeClient(try tempDir("client"), log: log)
        defer { client.disconnect() }
        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        for _ in 0..<6 {
            do {
                _ = try await client.pair(pinProvider: pinFrom(delegate))
                XCTFail("pairing is not open")
            } catch let e as DreamaClientError {
                XCTAssertEqual(e, .pairingFailed(.notOpen, retryAfterSec: 0))
            }
        }
        XCTAssertTrue(delegate.pins.isEmpty, "no PIN, no prompt")
        XCTAssertTrue(delegate.pairingEnded.isEmpty)
        XCTAssertTrue(log.byes.isEmpty, "\(log.byes)")
        XCTAssertFalse(log.disconnected, "the connection stays open")

        // Same connection, right away: neither the source nor the Mac is backed off.
        let started = Date()
        server.openPairing()
        let open = server.pairingWindowState
        XCTAssertTrue(open.isOpen)
        let left = try XCTUnwrap(open.closesAt).timeIntervalSince(started)
        XCTAssertTrue((119...121).contains(left), "120 s window (\(left))")
        _ = try await client.pair(pinProvider: pinFrom(delegate))
        XCTAssertEqual(delegate.pins.count, 1)
        XCTAssertEqual(server.pairedDevices().map(\.fingerprintHex), [client.fingerprintHex])

        // The success closed the window: the next headset is refused again.
        XCTAssertEqual(server.pairingWindowState, .closed)
        assertTrue(await eventually { delegate.windows.map(\.isOpen) == [true, false] }, "\(delegate.windows)")
        let other = try makeClient(try tempDir("other"), log: EventLog())
        defer { other.disconnect() }
        _ = try await other.connect(host: "127.0.0.1", port: server.controlPort)
        let refused = try await pairStartResult(other)
        XCTAssertEqual(refused?.0, .notOpen)
        XCTAssertEqual(delegate.pins.count, 1)
    }

    /// The window closes on its own at its deadline.
    func testPairingWindowExpires() async throws {
        let delegate = RecordingDelegate()
        let server = try makeServer(try tempDir("host"), delegate: delegate)
        try server.start()
        defer { server.stop() }
        server.openPairing(durationSec: 0.6)
        XCTAssertTrue(server.pairingWindowState.isOpen)
        assertTrue(await eventually(3) { !server.pairingWindowState.isOpen })
        assertTrue(await eventually { delegate.windows.map(\.isOpen) == [true, false] }, "\(delegate.windows)")

        let client = try makeClient(try tempDir("client"), log: EventLog())
        defer { client.disconnect() }
        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        let result = try await pairStartResult(client)
        XCTAssertEqual(result?.0, .notOpen)
        XCTAssertTrue(delegate.pins.isEmpty)
    }

    /// Stopping pairing closes the window and rejects the pairing in progress (PAIR_RESULT(4)).
    func testClosePairingRejectsThePairingInProgress() async throws {
        let delegate = RecordingDelegate()
        var limits = ServerLimits()
        limits.pairingBackoffBaseNs = 0
        let server = try makeServer(try tempDir("host"), delegate: delegate, limits: limits)
        try server.start()
        defer { server.stop() }
        server.openPairing()

        let client = try makeClient(try tempDir("client"), log: EventLog())
        defer { client.disconnect() }
        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        do {
            _ = try await client.pair(pinProvider: { _ in
                _ = await eventually { delegate.pins.count == 1 }
                server.closePairing()
                _ = await eventually { !delegate.pairingEnded.isEmpty }
                return nil
            })
            XCTFail("stopped pairing must fail")
        } catch let e as DreamaClientError {
            guard case .pairingFailed(.rejected, _) = e else { return XCTFail("\(e)") }
        }
        assertTrue(await eventually { delegate.pairingEnded.map(\.0) == [.rejected] })
        XCTAssertEqual(server.pairingWindowState, .closed)
        // The headset's cancelled PIN prompt may have closed its connection first: start afresh.
        client.disconnect()
        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        let again = try await pairStartResult(client)
        XCTAssertEqual(again?.0, .notOpen)
        XCTAssertEqual(delegate.pins.count, 1)
    }

    /// A failed attempt (here a wrong PIN) leaves the window open for the next try.
    func testWindowStaysOpenAfterAFailedAttempt() async throws {
        let delegate = RecordingDelegate()
        var limits = ServerLimits()
        limits.pairingBackoffBaseNs = 0
        let server = try makeServer(try tempDir("host"), delegate: delegate, limits: limits)
        try server.start()
        defer { server.stop() }
        server.openPairing()

        let client = try makeClient(try tempDir("client"), log: EventLog())
        defer { client.disconnect() }
        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        do {
            _ = try await client.pair(pinProvider: pinFrom(delegate) { pin in
                PairingPIN.format((PairingPIN.parse(pin)! + 1) % 1_000_000)
            })
            XCTFail("wrong PIN must fail")
        } catch {}
        // Either side can see the wrong PIN first: close this connection, and let the Mac end that
        // attempt (one pairing at a time) before the next one.
        client.disconnect()
        assertTrue(await eventually { delegate.pairingEnded.count == 1 })
        XCTAssertTrue(server.pairingWindowState.isOpen)
        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        _ = try await client.pair(pinProvider: pinFrom(delegate, index: 1))
        XCTAssertFalse(server.pairingWindowState.isOpen)
    }

    /// The test bench keeps pairing open for its whole run: several headsets pair one after another.
    func testWindowWithoutDeadlineThatStaysOpenAfterPairing() async throws {
        let delegate = RecordingDelegate()
        let server = try makeServer(try tempDir("host"), delegate: delegate)
        try server.start()
        defer { server.stop() }
        server.openPairing(durationSec: nil, closeAfterPairing: false)
        XCTAssertEqual(server.pairingWindowState, PairingWindowState(isOpen: true, closesAt: nil))
        for i in 0..<2 {
            let c = try makeClient(try tempDir("c\(i)"), log: EventLog())
            defer { c.disconnect() }
            _ = try await c.connect(host: "127.0.0.1", port: server.controlPort)
            _ = try await c.pair(pinProvider: pinFrom(delegate, index: i))
        }
        XCTAssertEqual(server.pairedDevices().count, 2)
        XCTAssertTrue(server.pairingWindowState.isOpen)
    }

    // MARK: What a failure counts against

    /// Sends a PAIR_START, then the given messages as soon as PAIR_READY arrives, and waits for the
    /// Mac to end the connection.
    private func attempt(_ client: DreamaClient, _ log: EventLog, port: UInt16, sending messages: [ControlMessage]) async throws {
        func ends() -> Int { log.events.filter { if case .disconnected = $0 { return true }; return false }.count }
        let before = ends()
        _ = try await client.connect(host: "127.0.0.1", port: port)
        do {
            _ = try await client.pair(pinProvider: { _ in
                for m in messages { client.sendRawControlForTesting(m) }
                _ = await eventually { ends() > before }
                return nil
            })
            XCTFail("the attempt must fail")
        } catch {}
        assertTrue(await eventually { ends() > before })
    }

    private static let garbageCommit = ControlMessage.pairCommitC(PairCommit(round: 3, commitment: Data(count: 32)))
    private static let validFirstCommit = ControlMessage.pairCommitC(PairCommit(round: 0, commitment: Data(count: 32)))

    /// A malformed first PAIR_COMMIT_C is a violation (BYE(3)) that costs only the source's
    /// backoff: five of them leave pairing available for the Mac.
    func testMalformedFirstCommitDoesNotCountAgainstTheMac() async throws {
        let delegate = RecordingDelegate()
        var limits = ServerLimits()
        limits.pairingBackoffBaseNs = 0 // loopback is one source; the backoff has its own test below
        let server = try makeServer(try tempDir("host"), delegate: delegate, limits: limits)
        try server.start()
        defer { server.stop() }
        server.openPairing()

        let log = EventLog()
        let client = try makeClient(try tempDir("client"), log: log)
        defer { client.disconnect() }
        for _ in 0..<DreamaConstants.pairingMaxFailures {
            try await attempt(client, log, port: server.controlPort, sending: [Self.garbageCommit])
        }
        XCTAssertEqual(log.byes.map(\.reason), Array(repeating: .protocolError, count: DreamaConstants.pairingMaxFailures))
        assertTrue(await eventually { delegate.pairingEnded.count == DreamaConstants.pairingMaxFailures })

        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        _ = try await client.pair(pinProvider: pinFrom(delegate, index: DreamaConstants.pairingMaxFailures))
        XCTAssertEqual(server.pairedDevices().map(\.fingerprintHex), [client.fingerprintHex])
    }

    /// The same malformed commitment backs its source off.
    func testMalformedFirstCommitBacksItsSourceOff() async throws {
        let delegate = RecordingDelegate()
        var limits = ServerLimits()
        limits.pairingBackoffBaseNs = 3_000_000_000
        let server = try makeServer(try tempDir("host"), delegate: delegate, limits: limits)
        try server.start()
        defer { server.stop() }
        server.openPairing()

        let log = EventLog()
        let client = try makeClient(try tempDir("client"), log: log)
        defer { client.disconnect() }
        try await attempt(client, log, port: server.controlPort, sending: [Self.garbageCommit])
        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        let result = try await pairStartResult(client)
        XCTAssertEqual(result?.0, .busy)
        XCTAssertTrue((1...3).contains(result?.1 ?? 0), "retry after \(result?.1 ?? 0)")
        XCTAssertEqual(delegate.pins.count, 1, "no PIN while backed off")
    }

    /// A violation after a well-formed first commitment still counts: five of them lock pairing on
    /// the Mac (PAIR_RESULT(3) with the 10-minute lockout).
    func testViolationAfterAValidCommitCountsAgainstTheMac() async throws {
        let delegate = RecordingDelegate()
        var limits = ServerLimits()
        limits.pairingBackoffBaseNs = 0
        let server = try makeServer(try tempDir("host"), delegate: delegate, limits: limits)
        try server.start()
        defer { server.stop() }
        server.openPairing()

        let log = EventLog()
        let client = try makeClient(try tempDir("client"), log: log)
        defer { client.disconnect() }
        for _ in 0..<DreamaConstants.pairingMaxFailures {
            // A valid round-0 commitment, then the same again where a reveal is due.
            try await attempt(client, log, port: server.controlPort, sending: [Self.validFirstCommit, Self.validFirstCommit])
        }
        assertTrue(await eventually { delegate.pairingEnded.count == DreamaConstants.pairingMaxFailures })

        _ = try await client.connect(host: "127.0.0.1", port: server.controlPort)
        let result = try await pairStartResult(client)
        XCTAssertEqual(result?.0, .busy)
        XCTAssertGreaterThan(result?.1 ?? 0, 500, "the per-Mac lockout")
        XCTAssertEqual(delegate.pins.count, DreamaConstants.pairingMaxFailures)
    }
}
