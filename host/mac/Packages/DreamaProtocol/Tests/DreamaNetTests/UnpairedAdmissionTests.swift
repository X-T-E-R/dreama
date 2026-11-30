@testable import DreamaNet
import Foundation
import XCTest

/// Who makes room in the unpaired pool: the pure policy, and a plain-TCP flood over loopback.
final class UnpairedAdmissionTests: XCTestCase {
    typealias Conn = UnpairedAdmission.Connection
    let policy = UnpairedAdmission(maxUnpaired: 8, maxHandshakingPerSource: 2)

    /// Feeds `count` handshaking newcomers from `source` through the policy, applying each decision.
    private func flood(_ pool: inout [Conn], from source: String, count: Int, firstId: Int, startNs: UInt64,
                       handshaking: Bool = true) {
        for i in 0..<count {
            let d = policy.decide(newSource: source, unpaired: pool)
            pool.removeAll { d.close.contains($0.id) }
            if d.admit {
                pool.append(Conn(id: firstId + i, source: source, createdNs: startNs + UInt64(i), handshaking: handshaking,
                                 pairing: false))
            }
            XCTAssertLessThanOrEqual(pool.count, 8)
        }
    }

    /// A paired headset still in the TLS handshake from A (no fingerprint yet, so it counts as
    /// unpaired) survives any number of handshakes from B: B only pushes out its own.
    func testHandshakeFromOneSourceSurvivesAHandshakeFloodFromAnother() {
        var pool = [Conn(id: 1, source: "A", createdNs: 0, handshaking: true, pairing: false)]
        flood(&pool, from: "B", count: 50, firstId: 100, startNs: 10)
        XCTAssertTrue(pool.contains { $0.id == 1 })
        XCTAssertEqual(pool.filter { $0.source == "B" }.map(\.id), [148, 149], "B keeps its 2 newest handshakes")
    }

    /// B completed TLS with throwaway certificates and holds the pool with unpaired connections:
    /// the lone connection from A is still never the victim while B holds more.
    func testFullPoolEvictsFromTheSourceHoldingTheMost() {
        var pool = [Conn(id: 1, source: "A", createdNs: 0, handshaking: true, pairing: false)]
        for i in 0..<7 { pool.append(Conn(id: 10 + i, source: "B", createdNs: 10 + UInt64(i), handshaking: false, pairing: false)) }
        let d = policy.decide(newSource: "B", unpaired: pool)
        XCTAssertEqual(d, UnpairedAdmission.Decision(close: [10], admit: true))

        // A third source arriving: B still holds the most, so B gives way, not A.
        let c = policy.decide(newSource: "C", unpaired: pool)
        XCTAssertEqual(c, UnpairedAdmission.Decision(close: [10], admit: true))

        // B's pairing connection is skipped; its next oldest goes.
        pool[1].pairing = true
        XCTAssertEqual(policy.decide(newSource: "C", unpaired: pool).close, [11])
    }

    /// Over the per-source handshake cap the newcomer's own oldest handshake goes (a headset that
    /// reconnects fast still gets in), whatever other sources hold.
    func testPerSourceHandshakeCapClosesTheNewcomersOwnOldest() {
        let pool = [
            Conn(id: 1, source: "B", createdNs: 0, handshaking: true, pairing: false),
            Conn(id: 2, source: "A", createdNs: 1, handshaking: true, pairing: false),
            Conn(id: 3, source: "A", createdNs: 2, handshaking: true, pairing: false),
            Conn(id: 4, source: "A", createdNs: 3, handshaking: false, pairing: false)
        ]
        XCTAssertEqual(policy.decide(newSource: "A", unpaired: pool), UnpairedAdmission.Decision(close: [2], admit: true))
        XCTAssertEqual(policy.decide(newSource: "B", unpaired: pool), UnpairedAdmission.Decision(close: [], admit: true))
    }

    /// Every source holding one: the oldest that is not pairing goes, as before.
    func testDistinctSourcesEvictTheOldestNotPairing() {
        var pool: [Conn] = []
        for i in 0..<8 { pool.append(Conn(id: i, source: "S\(i)", createdNs: UInt64(i), handshaking: false, pairing: i == 0)) }
        XCTAssertEqual(policy.decide(newSource: "N", unpaired: pool), UnpairedAdmission.Decision(close: [1], admit: true))
    }

    /// The newcomer's source holds the most but has nothing to give except a pairing connection:
    /// the newcomer is refused, and nobody with fewer is closed.
    func testNewcomerIsRefusedWhenOnlyItCouldGiveWay() {
        var pool = [Conn(id: 1, source: "A", createdNs: 0, handshaking: false, pairing: true)]
        for i in 0..<7 { pool.append(Conn(id: 10 + i, source: "S\(i)", createdNs: 10 + UInt64(i), handshaking: false, pairing: false)) }
        XCTAssertEqual(policy.decide(newSource: "A", unpaired: pool), .refuse)
    }

    func testRoomLeftAdmitsWithoutClosing() {
        let pool = (0..<7).map { Conn(id: $0, source: "B", createdNs: UInt64($0), handshaking: false, pairing: false) }
        XCTAssertEqual(policy.decide(newSource: "B", unpaired: pool), UnpairedAdmission.Decision(close: [], admit: true))
    }

    // MARK: Loopback

    /// A plain TCP connection to `host` that never starts TLS (a headset mid-handshake, or a flooder).
    private func rawConnect(_ host: String, port: UInt16) -> Int32? {
        var hints = addrinfo()
        hints.ai_socktype = SOCK_STREAM
        hints.ai_flags = AI_NUMERICHOST
        var res: UnsafeMutablePointer<addrinfo>?
        guard getaddrinfo(host, "\(port)", &hints, &res) == 0, let ai = res else { return nil }
        defer { freeaddrinfo(res) }
        let fd = socket(ai.pointee.ai_family, SOCK_STREAM, IPPROTO_TCP)
        guard fd >= 0 else { return nil }
        guard connect(fd, ai.pointee.ai_addr, ai.pointee.ai_addrlen) == 0 else { close(fd); return nil }
        return fd
    }

    /// True once the server closed the socket (EOF or reset).
    private func closedByPeer(_ fd: Int32) -> Bool {
        var byte: UInt8 = 0
        let n = recv(fd, &byte, 1, MSG_PEEK | MSG_DONTWAIT)
        if n == 0 { return true }
        return n < 0 && errno != EAGAIN && errno != EWOULDBLOCK
    }

    /// A connection from ::1 still in the TLS handshake survives a plain-TCP flood from 127.0.0.1:
    /// the flood keeps at most 2 handshakes open and pushes out only its own.
    func testHandshakeSurvivesAPlainTcpFloodFromAnotherAddress() async throws {
        let dir = try makeTempDirectory("admission-host")
        defer { try? FileManager.default.removeItem(at: dir) }
        var limits = ServerLimits()
        limits.tlsHandshakeTimeoutNs = 30_000_000_000 // keep handshakes open for the whole test
        let server = try makeServer(dir, delegate: RecordingDelegate(), limits: limits)
        try server.start()
        defer { server.stop() }
        let port = server.controlPort

        guard let lone = rawConnect("::1", port: port) else { throw XCTSkip("no IPv6 loopback") }
        defer { close(lone) }
        try await Task.sleep(nanoseconds: 200_000_000)

        var flood: [Int32] = []
        defer { flood.forEach { close($0) } }
        for _ in 0..<12 {
            guard let fd = rawConnect("127.0.0.1", port: port) else { return XCTFail("connect") }
            flood.append(fd)
            try await Task.sleep(nanoseconds: 30_000_000)
        }
        let fds = flood
        assertTrue(await eventually { fds.filter { self.closedByPeer($0) }.count == 10 },
                   "flood sockets closed: \(fds.filter { closedByPeer($0) }.count)")
        XCTAssertFalse(closedByPeer(fds[10]))
        XCTAssertFalse(closedByPeer(fds[11]))
        try await Task.sleep(nanoseconds: 300_000_000)
        XCTAssertFalse(closedByPeer(lone), "the handshake from the other address is still open")
    }
}
