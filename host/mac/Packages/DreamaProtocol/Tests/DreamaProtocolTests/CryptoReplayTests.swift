@testable import DreamaProtocol
import XCTest

final class CryptoReplayTests: XCTestCase {
    func testReplayWindowBasics() {
        var w = ReplayWindow()
        XCTAssertFalse(w.accept(0), "counter 0 is never valid")
        XCTAssertTrue(w.accept(1))
        XCTAssertFalse(w.accept(1), "duplicate")
        XCTAssertTrue(w.accept(5))
        XCTAssertTrue(w.accept(3), "out of order inside the window")
        XCTAssertFalse(w.accept(3))
        XCTAssertTrue(w.accept(2000))
        XCTAssertTrue(w.check(2000 - 1023), "oldest value inside the 1024 window")
        XCTAssertFalse(w.check(2000 - 1024), "just outside the window")
        XCTAssertFalse(w.accept(5), "too old")
        XCTAssertTrue(w.accept(1999))
        XCTAssertEqual(w.highestAccepted, 2000)
    }

    func testReplayWindowAgainstReferenceModel() {
        let rng = DeterministicRandom(seed: 5)
        var w = ReplayWindow()
        var seen = Set<UInt64>()
        var highest: UInt64 = 0
        var next: UInt64 = 1
        for _ in 0..<50000 {
            // Mostly increasing with jitter, duplicates and occasional jumps.
            let r = rng.unit()
            let c: UInt64
            if r < 0.1, !seen.isEmpty { c = max(1, next &- UInt64(rng.next() % 1500)) }
            else if r < 0.12 { next += UInt64(rng.next() % 3000); c = next }
            else { next += 1; c = next }
            let expected = c != 0 && !seen.contains(c) && (c > highest || highest - c < 1024)
            XCTAssertEqual(w.check(c), expected)
            XCTAssertEqual(w.accept(c), expected)
            if expected { seen.insert(c); highest = max(highest, c) }
        }
    }

    func testCipherRejectsTamperingWrongSessionAndOversize() throws {
        let key = Data(repeating: 9, count: 32)
        let c = try MediaCipher(key: key, sessionId: 42)
        let d = try c.seal(type: MediaType.video, counter: 1, direction: 1, plaintext: Data(repeating: 1, count: 100))
        XCTAssertEqual(d.count, 16 + 100 + 16)
        for i in [0, 1, 5, 15, 16, 60, d.count - 1] {
            var t = d
            t[i] ^= 0x01
            XCTAssertThrowsError(try c.open(t, direction: 1), "byte \(i)")
        }
        let other = try MediaCipher(key: key, sessionId: 43)
        XCTAssertThrowsError(try other.open(d, direction: 1)) { XCTAssertEqual($0 as? MediaCryptoError, .wrongSession) }
        let wrongKey = try MediaCipher(key: Data(repeating: 8, count: 32), sessionId: 42)
        XCTAssertThrowsError(try wrongKey.open(d, direction: 1)) { XCTAssertEqual($0 as? MediaCryptoError, .authenticationFailed) }
        XCTAssertThrowsError(try c.open(d.prefix(31), direction: 1))
        XCTAssertThrowsError(try c.seal(type: 1, counter: 2, direction: 1, plaintext: Data(count: 1369)))
        XCTAssertEqual(try c.seal(type: 1, counter: 2, direction: 1, plaintext: Data(count: 1368)).count, 1400)
        XCTAssertThrowsError(try MediaCipher(key: Data(count: 16), sessionId: 1))
    }
}
