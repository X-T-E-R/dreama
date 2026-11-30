@testable import DreamaProtocol
import XCTest

/// Random source returning scripted bytes first (then deterministic bytes).
private final class ScriptedRandom: RandomSource {
    var script: [Data]
    let fallback = DeterministicRandom(seed: 1)
    init(_ script: [Data]) { self.script = script }
    func bytes(_ count: Int) -> Data { script.isEmpty ? fallback.bytes(count) : script.removeFirst() }
}

final class PairingTests: XCTestCase {
    let fpC = Data(repeating: 0xc1, count: 32)
    let fpH = Data(repeating: 0x4f, count: 32)
    let fpEve = Data(repeating: 0xee, count: 32)
    let t0: UInt64 = 1_000_000_000

    struct Transcript {
        var host: PairingStep.Outcome?
        var client: PairingStep.Outcome?
        var hostClose = false
        var clientClose = false
        var commitsSeenByHost = 0
        var hostMessages: [ControlMessage] = []
    }

    /// Drives a host and a client session against each other (unchanged relay).
    func run(host: HostPairingSession, client: ClientPairingSession, pin: UInt32?, nowNs: UInt64? = nil) -> Transcript {
        let now = nowNs ?? t0
        var t = Transcript()
        _ = client.start(deviceName: "PICO 4")
        XCTAssertEqual(client.handle(host.readyMessage), PairingStep())
        XCTAssertTrue(client.isAwaitingPin)
        let first = client.providePin(pin)
        if let o = first.outcome { t.client = o; t.clientClose = first.close }
        var toHost = first.send
        var toClient: [ControlMessage] = []
        while !toHost.isEmpty || !toClient.isEmpty {
            if !toHost.isEmpty {
                let m = toHost.removeFirst()
                if case .pairCommitC = m { t.commitsSeenByHost += 1 }
                guard t.host == nil else { continue }
                let s = host.handle(m, nowNs: now)
                t.hostMessages += s.send
                toClient += s.send
                if let o = s.outcome { t.host = o; t.hostClose = s.close }
            } else {
                let m = toClient.removeFirst()
                guard t.client == nil else { continue }
                let s = client.handle(m)
                toHost += s.send
                if let o = s.outcome { t.client = o; t.clientClose = s.close }
            }
        }
        return t
    }

    func session(pin: UInt32, fpC: Data? = nil, fpH: Data? = nil, seed: UInt64 = 7) -> HostPairingSession {
        HostPairingSession(pin: pin, fpC: fpC ?? self.fpC, fpH: fpH ?? self.fpH, deviceName: "PICO 4", nowNs: t0,
                           random: DeterministicRandom(seed: seed))
    }

    func client(fpC: Data? = nil, fpH: Data? = nil, seed: UInt64 = 8) -> ClientPairingSession {
        ClientPairingSession(fpC: fpC ?? self.fpC, fpH: fpH ?? self.fpH, random: DeterministicRandom(seed: seed))
    }

    func testSuccessfulPairingRunsTwentyRounds() {
        for pin: UInt32 in [0, 1, 123_456, 999_999] {
            let h = session(pin: pin)
            let t = run(host: h, client: client(), pin: pin)
            XCTAssertEqual(t.host, .success)
            XCTAssertEqual(t.client, .success)
            XCTAssertFalse(t.hostClose)
            XCTAssertEqual(t.commitsSeenByHost, 20)
            XCTAssertEqual(t.hostMessages.last, .pairResult(PairResult(result: .success)))
            XCTAssertTrue(h.isFinished)
        }
        XCTAssertEqual(session(pin: 1).readyMessage, .pairReady(PairReady(digits: 6, timeoutSec: 60)))
    }

    func testWrongPinFailsAtFirstDifferingBit() {
        let pin: UInt32 = 0b1011_0110_0000_1111_0101
        for flip in [0, 3, 11, 19] {
            let wrong = pin ^ (1 << UInt32(flip))
            guard wrong < 1_000_000 else { continue }
            let t = run(host: session(pin: pin), client: client(), pin: wrong)
            XCTAssertEqual(t.host, .failed(.wrongPin))
            XCTAssertTrue(t.hostClose, "wrong PIN closes the connection")
            XCTAssertEqual(t.client, .failed(.wrongPin), "the client learns it from PAIR_RESULT(1)")
            XCTAssertEqual(t.commitsSeenByHost, flip + 1, "host stops in the round of the first wrong bit")
            XCTAssertEqual(t.hostMessages.last, .pairResult(PairResult(result: .wrongPin)))
        }
    }

    func testOutOfOrderMessagesAreViolations() {
        func isViolation(_ s: PairingStep) -> Bool {
            if case .protocolViolation = s.outcome { return s.close }
            return false
        }
        let commit = PairCommit(round: 0, commitment: Data(count: 32))
        let reveal = PairReveal(round: 0, nonce: Data(count: 16))
        XCTAssertTrue(isViolation(session(pin: 1).handle(.pairRevealC(reveal), nowNs: t0)), "reveal before commit")
        XCTAssertTrue(isViolation(session(pin: 1).handle(.pairDone(1), nowNs: t0)), "done before 20 rounds")
        XCTAssertTrue(isViolation(session(pin: 1).handle(.pairCommitC(PairCommit(round: 1, commitment: Data(count: 32))), nowNs: t0)))
        XCTAssertTrue(isViolation(session(pin: 1).handle(.pairCommitC(PairCommit(round: 0, commitment: Data(count: 31))), nowNs: t0)))
        XCTAssertTrue(isViolation(session(pin: 1).handle(.startStream(StartStreamRequest()), nowNs: t0)))
        let h = session(pin: 1)
        XCTAssertEqual(h.handle(.pairCommitC(commit), nowNs: t0).send.count, 1)
        XCTAssertTrue(isViolation(h.handle(.pairCommitC(commit), nowNs: t0)), "second commit in the same round")
        XCTAssertTrue(isViolation(h.handle(.pairCommitC(commit), nowNs: t0)), "finished sessions reject everything")

        // Client side.
        let c = client()
        XCTAssertTrue(isViolation(c.handle(.pairReady(PairReady()))), "PAIR_READY before PAIR_START")
        let c2 = client()
        _ = c2.start(deviceName: "x")
        _ = c2.handle(.pairReady(PairReady()))
        XCTAssertTrue(isViolation(c2.handle(.pairCommitH(commit))), "host commit before the PIN was entered")
        let c3 = client()
        _ = c3.start(deviceName: "x")
        _ = c3.handle(.pairReady(PairReady()))
        _ = c3.providePin(5)
        XCTAssertTrue(isViolation(c3.handle(.pairResult(PairResult(result: .success)))), "early PAIR_RESULT(0)")
        let c4 = client()
        XCTAssertTrue(isViolation(c4.providePin(5)), "PIN without PAIR_READY")
        let c5 = client()
        _ = c5.start(deviceName: "x")
        _ = c5.handle(.pairReady(PairReady()))
        XCTAssertEqual(c5.providePin(nil), PairingStep(outcome: .failed(.rejected), close: true), "user cancelled")
        let c6 = client()
        _ = c6.start(deviceName: "x")
        XCTAssertEqual(c6.handle(.pairResult(PairResult(result: .busy, retryAfterSec: 30))).outcome, .failed(.busy))
    }

    /// A relaying man in the middle terminates TLS on both sides, so the two ends see different
    /// certificate fingerprints. Forwarding every message unchanged then fails in round 0 whatever the PIN.
    func testRelayingMitmFailsInRoundZero() {
        for seed in UInt64(1)...50 {
            let pin = PairingPIN.generate(random: DeterministicRandom(seed: seed))
            let host = session(pin: pin, fpC: fpEve, fpH: fpH, seed: seed)     // host sees Eve's client cert
            let c = client(fpC: fpC, fpH: fpEve, seed: seed &+ 1000)           // headset sees Eve's host cert
            let t = run(host: host, client: c, pin: pin)
            XCTAssertEqual(t.host, .failed(.wrongPin), "seed \(seed)")
            XCTAssertEqual(t.commitsSeenByHost, 1)
            XCTAssertNotEqual(t.client, .success)
        }
    }

    /// An active attacker posing as the host must commit to each PIN bit before the client reveals its own.
    /// With a guessed PIN it is caught in the round of the first wrong bit, having learned only the bits
    /// before it; only the correct guess succeeds.
    func testGuessingAttackerOnlySucceedsWithTheRightPin() {
        let rng = DeterministicRandom(seed: 42)
        for trial in 0..<200 {
            let pin = PairingPIN.generate(random: rng)
            let guess = trial == 0 ? pin : PairingPIN.generate(random: rng)
            let c = client(fpH: fpEve, seed: UInt64(trial))
            _ = c.start(deviceName: "PICO 4")
            _ = c.handle(.pairReady(PairReady()))
            var step = c.providePin(pin)
            var rounds = 0
            var outcome: PairingStep.Outcome?
            while outcome == nil {
                guard case let .pairCommitC(cc)? = step.send.first else {
                    if step.send.first == .pairDone(1) { step = c.handle(.pairResult(PairResult(result: .success))) }
                    outcome = step.outcome
                    break
                }
                rounds += 1
                let i = Int(cc.round)
                let nb = rng.bytes(16)
                let ch = PairingCrypto.commitment(role: .host, nonce: nb, fpC: fpC, fpH: fpEve, round: UInt8(i),
                                                  bit: PairingPIN.bit(guess, round: i))
                step = c.handle(.pairCommitH(PairCommit(round: UInt8(i), commitment: ch)))
                guard case .pairRevealC? = step.send.first else { return XCTFail("expected REVEAL_C") }
                step = c.handle(.pairRevealH(PairReveal(round: UInt8(i), nonce: nb)))
                outcome = step.outcome
            }
            if guess == pin {
                XCTAssertEqual(outcome, .success)
                XCTAssertEqual(rounds, 20)
            } else {
                XCTAssertEqual(outcome, .hostVerificationFailed)
                let firstWrongBit = (pin ^ guess).trailingZeroBitCount
                XCTAssertEqual(rounds, firstWrongBit + 1)
            }
        }
    }

    func testTimeoutRejectAndSingleUse() {
        let h = session(pin: 111_111)
        XCTAssertEqual(h.expiresAtNs, t0 + 60_000_000_000)
        XCTAssertNil(h.tick(nowNs: t0 + 59_999_999_999))
        let timeout = h.tick(nowNs: t0 + 60_000_000_000)
        XCTAssertEqual(timeout?.outcome, .failed(.timeout))
        XCTAssertEqual(timeout?.send, [.pairResult(PairResult(result: .timeout))])
        XCTAssertNil(h.tick(nowNs: t0 + 200_000_000_000), "reported once")

        // A message arriving after expiry also ends with result 2.
        let h2 = session(pin: 111_111)
        XCTAssertEqual(h2.handle(.pairCommitC(PairCommit(round: 0, commitment: Data(count: 32))), nowNs: t0 + 61_000_000_000).outcome,
                       .failed(.timeout))

        let h3 = session(pin: 111_111)
        XCTAssertEqual(h3.reject(), PairingStep(send: [.pairResult(PairResult(result: .rejected))], outcome: .failed(.rejected)))
        XCTAssertNil(h3.reject())

        // Single use: a session that succeeded accepts nothing more, so the same PIN cannot pair twice.
        let h4 = session(pin: 222_222)
        XCTAssertEqual(run(host: h4, client: client(), pin: 222_222).host, .success)
        let again = run(host: h4, client: client(seed: 99), pin: 222_222)
        guard case .protocolViolation? = again.host else { return XCTFail("reuse must be refused") }
        XCTAssertNotEqual(again.client, .success)
    }

    /// The PIN is valid until the first commitment only; from then on the rounds have their own short
    /// deadline, and a stall there also closes the connection.
    func testFirstCommitAndRoundsDeadlines() {
        let s = UInt64(1_000_000_000)
        func make() -> HostPairingSession {
            HostPairingSession(pin: 123_456, fpC: fpC, fpH: fpH, deviceName: "PICO 4", nowNs: t0,
                               timeoutNs: 2 * s + 1, roundsTimeoutNs: s, random: DeterministicRandom(seed: 3))
        }
        XCTAssertEqual(make().readyMessage, .pairReady(PairReady(digits: 6, timeoutSec: 3)), "rounded up")

        // No commitment: the PIN expires; the connection stays (result 2 only).
        let idle = make()
        XCTAssertNil(idle.tick(nowNs: t0 + 2 * s))
        let expired = idle.tick(nowNs: t0 + 2 * s + 1)
        XCTAssertEqual(expired?.outcome, .failed(.timeout))
        XCTAssertEqual(expired?.close, false)
        XCTAssertFalse(idle.roundsStarted)

        // The first commitment moves the deadline to the rounds' deadline.
        let h = make()
        let first = h.handle(.pairCommitC(PairCommit(round: 0, commitment: Data(count: 32))), nowNs: t0 + 2 * s)
        XCTAssertEqual(first.send.count, 1)
        XCTAssertTrue(h.roundsStarted)
        XCTAssertEqual(h.expiresAtNs, t0 + 3 * s)
        XCTAssertNil(h.tick(nowNs: t0 + 3 * s - 1))
        let stalled = h.tick(nowNs: t0 + 3 * s)
        XCTAssertEqual(stalled?.outcome, .failed(.timeout))
        XCTAssertEqual(stalled?.send, [.pairResult(PairResult(result: .timeout))])
        XCTAssertEqual(stalled?.close, true, "stalled rounds close the connection")

        // Rounds finishing in time succeed even after the PIN's own validity has passed.
        let ok = HostPairingSession(pin: 654_321, fpC: fpC, fpH: fpH, deviceName: "PICO 4", nowNs: t0,
                                    timeoutNs: 2 * s, roundsTimeoutNs: s, random: DeterministicRandom(seed: 4))
        XCTAssertEqual(run(host: ok, client: client(), pin: 654_321, nowNs: t0 + 2 * s - 1).host, .success)
    }

    func testPairingBackoffGrowsPerSourceAndResetsOnSuccess() {
        let s = UInt64(1_000_000_000)
        var b = PairingBackoff(baseNs: 5 * s, maxNs: 40 * s)
        XCTAssertNil(b.retryAfterSec(source: "10.0.0.2", nowNs: t0))
        var t = t0
        for expected: UInt16 in [5, 10, 20, 40, 40] {
            b.recordFailure(source: "10.0.0.2", nowNs: t)
            XCTAssertEqual(b.retryAfterSec(source: "10.0.0.2", nowNs: t), expected)
            XCTAssertEqual(b.retryAfterSec(source: "10.0.0.2", nowNs: t + UInt64(expected) * s - s / 2), 1, "rounded up")
            XCTAssertNil(b.retryAfterSec(source: "10.0.0.2", nowNs: t + UInt64(expected) * s))
            XCTAssertNil(b.retryAfterSec(source: "10.0.0.3", nowNs: t), "other sources are not affected")
            t += UInt64(expected) * s
        }
        b.recordSuccess(source: "10.0.0.2")
        b.recordFailure(source: "10.0.0.2", nowNs: t)
        XCTAssertEqual(b.retryAfterSec(source: "10.0.0.2", nowNs: t), 5, "a success starts over")
        XCTAssertEqual(b.delayNs(failures: 1000), 40 * s, "no overflow")

        // Quiet sources are forgotten, and the table is bounded.
        var small = PairingBackoff(baseNs: s, maxNs: 2 * s, forgetAfterNs: 10 * s, maxEntries: 2)
        small.recordFailure(source: "a", nowNs: t0)
        small.recordFailure(source: "b", nowNs: t0 + 1)
        small.recordFailure(source: "c", nowNs: t0 + 2)
        XCTAssertEqual(small.count, 2)
        XCTAssertNil(small.retryAfterSec(source: "a", nowNs: t0 + 2), "the oldest entry was dropped")
        small.recordFailure(source: "d", nowNs: t0 + 20 * s)
        XCTAssertEqual(small.count, 1)

        // Base 0 turns it off.
        var off = PairingBackoff(baseNs: 0, maxNs: 0)
        off.recordFailure(source: "x", nowNs: t0)
        XCTAssertNil(off.retryAfterSec(source: "x", nowNs: t0))
    }

    func testRateLimiterLocksAfterFiveFailuresInTenMinutes() {
        var rl = PairingRateLimiter()
        var t = t0
        for _ in 0..<4 { rl.recordFailure(nowNs: t); t += 60_000_000_000 }
        XCTAssertNil(rl.retryAfterSec(nowNs: t))
        rl.recordFailure(nowNs: t)
        XCTAssertEqual(rl.retryAfterSec(nowNs: t), 600)
        XCTAssertEqual(rl.retryAfterSec(nowNs: t + 599_500_000_000), 1)
        XCTAssertNil(rl.retryAfterSec(nowNs: t + 600_000_000_000))

        // Failures spread over more than 10 minutes never lock.
        var rl2 = PairingRateLimiter()
        for i in 0..<20 { rl2.recordFailure(nowNs: t0 + UInt64(i) * 151_000_000_000) }
        XCTAssertNil(rl2.retryAfterSec(nowNs: t0 + 20 * 151_000_000_000))
    }

    func testPinGenerationIsUniformAndRejectsTheBiasedTail() {
        // 4 294 000 000 and above are rejected; the next value is used.
        let r = ScriptedRandom([Data([0xff, 0xf1, 0x3d, 0x80]), Data([0xff, 0xff, 0xff, 0xff]), Data([0x00, 0x01, 0xe2, 0x40])])
        XCTAssertEqual(PairingPIN.generate(random: r), 123_456)
        XCTAssertTrue(r.script.isEmpty)
        let r2 = ScriptedRandom([Data([0xff, 0xf1, 0x3d, 0x7f])]) // 4 293 999 999 is accepted
        XCTAssertEqual(PairingPIN.generate(random: r2), 999_999)

        // Chi-square on each of the six digit positions (9 degrees of freedom, p = 0.001 critical 27.9).
        let rng = DeterministicRandom(seed: 2024)
        let n = 100_000
        var counts = [[Int]](repeating: [Int](repeating: 0, count: 10), count: 6)
        for _ in 0..<n {
            var p = Int(PairingPIN.generate(random: rng))
            XCTAssertLessThan(p, 1_000_000)
            for d in 0..<6 { counts[d][p % 10] += 1; p /= 10 }
        }
        let expected = Double(n) / 10
        for d in 0..<6 {
            let chi = counts[d].reduce(0.0) { $0 + pow(Double($1) - expected, 2) / expected }
            XCTAssertLessThan(chi, 27.9, "digit \(d): \(counts[d])")
        }
        XCTAssertNotEqual(PairingPIN.generate(), PairingPIN.generate(), "system CSPRNG (fails with p = 1e-6)")
    }

    /// `roundsStarted` means a well-formed first commitment was accepted, not that one arrived: the
    /// server charges the per-Mac failure limit only for attempts past that point.
    func testRoundsStartOnlyWithAWellFormedFirstCommit() {
        func isViolation(_ s: PairingStep) -> Bool {
            if case .protocolViolation = s.outcome { return true }
            return false
        }
        let wrongRound = session(pin: 1)
        XCTAssertTrue(isViolation(wrongRound.handle(.pairCommitC(PairCommit(round: 1, commitment: Data(count: 32))), nowNs: t0)))
        XCTAssertFalse(wrongRound.roundsStarted)

        let shortCommitment = session(pin: 1)
        XCTAssertTrue(isViolation(shortCommitment.handle(.pairCommitC(PairCommit(round: 0, commitment: Data(count: 31))), nowNs: t0)))
        XCTAssertFalse(shortCommitment.roundsStarted)

        let early = session(pin: 1)
        XCTAssertTrue(isViolation(early.handle(.pairRevealC(PairReveal(round: 0, nonce: Data(count: 16))), nowNs: t0)))
        XCTAssertFalse(early.roundsStarted)

        // A valid commitment followed by garbage: the rounds had started.
        let late = session(pin: 1)
        XCTAssertEqual(late.handle(.pairCommitC(PairCommit(round: 0, commitment: Data(count: 32))), nowNs: t0).send.count, 1)
        XCTAssertTrue(isViolation(late.handle(.pairCommitC(PairCommit(round: 0, commitment: Data(count: 32))), nowNs: t0)))
        XCTAssertTrue(late.roundsStarted)
    }

    /// Result 5 ("pairing is not open on the Mac") decodes like any other code; unknown codes too.
    func testPairResultCodesDecodeTolerantly() throws {
        XCTAssertEqual(PairResultCode.notOpen.rawValue, 5)
        for raw: UInt8 in [5, 9, 255] {
            let m = ControlMessage.pairResult(PairResult(result: PairResultCode(rawValue: raw)))
            XCTAssertEqual(try ControlMessage.decode(type: m.type, payload: m.payload()), m)
        }
        XCTAssertEqual(ControlMessage.pairResult(PairResult(result: .notOpen)).encoded(), Data([0, 0, 0, 4, 0x0f, 5, 0, 0]))
        // The headset side ends the attempt with that code and keeps the connection.
        let c = client()
        _ = c.start(deviceName: "PICO 4")
        let step = c.handle(.pairResult(PairResult(result: .notOpen)))
        XCTAssertEqual(step.outcome, .failed(.notOpen))
        XCTAssertFalse(step.close)
    }
}
