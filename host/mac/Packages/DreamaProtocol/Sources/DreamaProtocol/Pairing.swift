import CryptoKit
import Foundation
import Security

/// Source of random bytes (injectable so pairing tests are deterministic).
public protocol RandomSource: AnyObject {
    func bytes(_ count: Int) -> Data
}

/// `SecRandomCopyBytes`. Traps only if the system CSPRNG fails, which never returns to a safe state.
public final class SecureRandomSource: RandomSource, @unchecked Sendable {
    public static let shared = SecureRandomSource()
    public init() {}
    public func bytes(_ count: Int) -> Data {
        var d = Data(count: count)
        let status = d.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, count, $0.baseAddress!) }
        precondition(status == errSecSuccess, "SecRandomCopyBytes failed")
        return d
    }

    public func u32() -> UInt32 {
        let b = bytes(4)
        return b.reduce(0) { $0 << 8 | UInt32($1) }
    }
}

/// SplitMix64-based deterministic generator for tests and the link conditioner.
public final class DeterministicRandom: RandomSource, @unchecked Sendable {
    private var state: UInt64
    private let lock = NSLock()
    public init(seed: UInt64) { state = seed }

    public func next() -> UInt64 {
        lock.lock(); defer { lock.unlock() }
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }

    /// Uniform in [0, 1).
    public func unit() -> Double { Double(next() >> 11) / Double(1 << 53) }

    public func bytes(_ count: Int) -> Data {
        var d = Data(capacity: count)
        while d.count < count {
            var v = next()
            for _ in 0..<8 where d.count < count { d.append(UInt8(truncatingIfNeeded: v)); v >>= 8 }
        }
        return d
    }
}

public enum PairingPIN {
    /// Uniform PIN in 000000...999999 by rejection sampling over 32-bit values.
    public static func generate(random: RandomSource = SecureRandomSource.shared) -> UInt32 {
        let limit: UInt32 = 4_294_000_000 // largest multiple of 1_000_000 not above 2^32
        while true {
            let v = random.bytes(4).reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
            if v < limit { return v % 1_000_000 }
        }
    }

    public static func format(_ pin: UInt32) -> String { String(format: "%06u", pin % 1_000_000) }

    /// Parses exactly six ASCII digits (spaces ignored, so "123 456" works).
    public static func parse(_ s: String) -> UInt32? {
        let digits = s.filter { $0 != " " }
        guard digits.count == 6, digits.allSatisfy({ $0.isASCII && $0.isNumber }) else { return nil }
        return UInt32(digits)
    }

    /// r_i = (p >> i) & 1.
    public static func bit(_ pin: UInt32, round: Int) -> UInt8 { UInt8((pin >> UInt32(round)) & 1) }
}

/// The bitwise commitment construction.
public enum PairingCrypto {
    public enum Role { case client, host }
    public static let nonceSize = 16

    /// C = HMAC-SHA256(key = nonce, label ‖ fpC ‖ fpH ‖ u8 i ‖ u8 (0x80 | r_i)).
    public static func commitment(role: Role, nonce: Data, fpC: Data, fpH: Data, round: UInt8, bit: UInt8) -> Data {
        var msg = Data(role == .client ? "dreama-pair-c".utf8 : "dreama-pair-h".utf8)
        msg.append(fpC)
        msg.append(fpH)
        msg.append(round)
        msg.append(0x80 | (bit & 1))
        let mac = HMAC<SHA256>.authenticationCode(for: msg, using: SymmetricKey(data: nonce))
        return Data(mac)
    }
}

/// Failures allowed per Mac: 5 within 10 minutes, then result 3 for 10 minutes. The server counts
/// only attempts that got past a well-formed first commitment.
public struct PairingRateLimiter: Sendable {
    public let maxFailures: Int
    public let windowNs: UInt64
    public let lockoutNs: UInt64
    private var failures: [UInt64] = []
    private var lockedUntil: UInt64?

    public init(maxFailures: Int = DreamaConstants.pairingMaxFailures, windowNs: UInt64 = DreamaConstants.pairingFailureWindowNs,
                lockoutNs: UInt64 = DreamaConstants.pairingLockoutNs) {
        self.maxFailures = maxFailures; self.windowNs = windowNs; self.lockoutNs = lockoutNs
    }

    public mutating func recordFailure(nowNs: UInt64) {
        failures = failures.filter { nowNs.since($0) < windowNs }
        failures.append(nowNs)
        if failures.count >= maxFailures {
            lockedUntil = nowNs &+ lockoutNs
            failures.removeAll()
        }
    }

    /// nil when pairing may start; otherwise seconds until it may (at least 1).
    public func retryAfterSec(nowNs: UInt64) -> UInt16? {
        guard let until = lockedUntil, nowNs < until else { return nil }
        let sec = (until - nowNs + 999_999_999) / 1_000_000_000
        return UInt16(min(UInt64(UInt16.max), max(1, sec)))
    }
}

/// Per source address PAIR_START limit: after an attempt that did not succeed (wrong PIN, timeout,
/// rejection, the headset leaving), the next PAIR_START from that address must wait `baseNs`,
/// doubling with every further failure up to `maxNs`. A success clears the address. Addresses quiet
/// for `forgetAfterNs` past their wait are forgotten, and at most `maxEntries` are kept.
public struct PairingBackoff: Sendable {
    public let baseNs: UInt64
    public let maxNs: UInt64
    public let forgetAfterNs: UInt64
    public let maxEntries: Int
    private struct Entry: Sendable {
        var failures: Int
        var notBeforeNs: UInt64
    }
    private var entries: [String: Entry] = [:]

    public init(baseNs: UInt64 = DreamaConstants.pairingBackoffBaseNs, maxNs: UInt64 = DreamaConstants.pairingBackoffMaxNs,
                forgetAfterNs: UInt64 = DreamaConstants.pairingFailureWindowNs, maxEntries: Int = 256) {
        self.baseNs = baseNs; self.maxNs = max(baseNs, maxNs); self.forgetAfterNs = forgetAfterNs; self.maxEntries = maxEntries
    }

    /// Number of addresses currently remembered.
    public var count: Int { entries.count }

    /// The wait after `failures` consecutive failures.
    public func delayNs(failures: Int) -> UInt64 {
        guard failures > 0, baseNs > 0 else { return 0 }
        var d = baseNs
        for _ in 1..<failures {
            if d >= maxNs / 2 { return maxNs }
            d *= 2
        }
        return min(d, maxNs)
    }

    /// nil when `source` may start pairing now; otherwise seconds until it may (at least 1).
    public func retryAfterSec(source: String, nowNs: UInt64) -> UInt16? {
        guard let e = entries[source], nowNs < e.notBeforeNs else { return nil }
        let sec = (e.notBeforeNs - nowNs + 999_999_999) / 1_000_000_000
        return UInt16(min(UInt64(UInt16.max), max(1, sec)))
    }

    public mutating func recordFailure(source: String, nowNs: UInt64) {
        prune(nowNs: nowNs)
        var e = entries[source] ?? Entry(failures: 0, notBeforeNs: 0)
        e.failures += 1
        e.notBeforeNs = nowNs &+ delayNs(failures: e.failures)
        entries[source] = e
        if entries.count > maxEntries, let oldest = entries.min(by: { $0.value.notBeforeNs < $1.value.notBeforeNs })?.key {
            entries.removeValue(forKey: oldest)
        }
    }

    public mutating func recordSuccess(source: String) { entries.removeValue(forKey: source) }

    private mutating func prune(nowNs: UInt64) {
        entries = entries.filter { nowNs < $0.value.notBeforeNs || nowNs.since($0.value.notBeforeNs) < forgetAfterNs }
    }
}

/// What a pairing state machine wants done after handling an event.
public struct PairingStep: Equatable {
    public enum Outcome: Equatable {
        case success
        /// The session ended with this PAIR_RESULT code (sent by the host / received by the client).
        case failed(PairResultCode)
        /// Client only: the host's reveal did not match its commitment ("PIN 不对或连接不安全").
        case hostVerificationFailed
        /// A message out of order or malformed: end the connection with BYE(3).
        case protocolViolation(String)
    }

    public var send: [ControlMessage] = []
    public var outcome: Outcome?
    /// Close the connection after sending (wrong PIN, violation).
    public var close = false

    public init(send: [ControlMessage] = [], outcome: Outcome? = nil, close: Bool = false) {
        self.send = send; self.outcome = outcome; self.close = close
    }
}

/// Mac-side pairing state machine for one PIN (one attempt). Strict order:
/// COMMIT_C(i) → COMMIT_H(i) → REVEAL_C(i) → REVEAL_H(i) for i = 0…19, then PAIR_DONE → PAIR_RESULT(0).
///
/// Two deadlines keep a PIN from being held open: the first PAIR_COMMIT_C must arrive within
/// `timeoutNs` of PAIR_START (the PIN's validity, sent in PAIR_READY), and the rounds and PAIR_DONE
/// must finish within `roundsTimeoutNs` of that first commitment. Whatever ends the session, its PIN
/// is never used again: the next attempt gets a new one.
public final class HostPairingSession {
    private enum State: Equatable {
        case awaitingCommit(Int)
        case awaitingReveal(Int)
        case awaitingDone
        case finished
    }

    public let deviceName: String
    /// The current deadline: the PIN's validity until the first commitment, then the rounds' deadline.
    public private(set) var expiresAtNs: UInt64
    public let fpC: Data
    public let fpH: Data
    private let pin: UInt32
    private let timeoutNs: UInt64
    private let roundsTimeoutNs: UInt64
    private let random: RandomSource
    private var state: State = .awaitingCommit(0)
    private var clientCommitment = Data()
    private var hostNonce = Data()
    /// True once a well-formed first PAIR_COMMIT_C (round 0, 32-byte commitment) was accepted. A
    /// malformed one ends the session as a violation and leaves this false.
    public private(set) var roundsStarted = false

    public init(pin: UInt32, fpC: Data, fpH: Data, deviceName: String, nowNs: UInt64,
                timeoutNs: UInt64 = UInt64(DreamaConstants.pinTimeoutSec) * 1_000_000_000,
                roundsTimeoutNs: UInt64 = DreamaConstants.pairingRoundsTimeoutNs,
                random: RandomSource = SecureRandomSource.shared) {
        self.pin = pin; self.fpC = fpC; self.fpH = fpH; self.deviceName = deviceName
        self.timeoutNs = timeoutNs; self.roundsTimeoutNs = roundsTimeoutNs
        self.expiresAtNs = nowNs &+ timeoutNs; self.random = random
    }

    public var isFinished: Bool { state == .finished }

    /// The PAIR_READY to send right after creating the session (`timeoutSec` = the PIN's validity).
    public var readyMessage: ControlMessage {
        let sec = UInt16(clamping: max(1, (timeoutNs + 999_999_999) / 1_000_000_000))
        return .pairReady(PairReady(digits: DreamaConstants.pinDigits, timeoutSec: sec))
    }

    private func finish(_ code: PairResultCode, close: Bool) -> PairingStep {
        state = .finished
        return PairingStep(send: [.pairResult(PairResult(result: code))],
                           outcome: code == .success ? .success : .failed(code), close: close)
    }

    private func violation(_ why: String) -> PairingStep {
        state = .finished
        return PairingStep(outcome: .protocolViolation(why), close: true)
    }

    /// Timer: ends the session with result 2 after the PIN expired, or when the rounds stall (then
    /// the connection is closed too: a real headset never stalls between rounds).
    public func tick(nowNs: UInt64) -> PairingStep? {
        guard state != .finished, nowNs >= expiresAtNs else { return nil }
        return finish(.timeout, close: roundsStarted)
    }

    /// The user pressed "拒绝" on the Mac.
    public func reject() -> PairingStep? {
        guard state != .finished else { return nil }
        return finish(.rejected, close: false)
    }

    /// Ends the session without a message (connection lost).
    public func cancel() { state = .finished }

    public func handle(_ message: ControlMessage, nowNs: UInt64) -> PairingStep {
        if state == .finished { return violation("pairing message after the session ended") }
        if let t = tick(nowNs: nowNs) { return t }
        switch (state, message) {
        case let (.awaitingCommit(i), .pairCommitC(c)):
            guard Int(c.round) == i, c.commitment.count == 32 else { return violation("commit round") }
            if !roundsStarted {
                roundsStarted = true
                expiresAtNs = nowNs &+ roundsTimeoutNs
            }
            clientCommitment = c.commitment
            hostNonce = random.bytes(PairingCrypto.nonceSize)
            let cb = PairingCrypto.commitment(role: .host, nonce: hostNonce, fpC: fpC, fpH: fpH, round: UInt8(i),
                                              bit: PairingPIN.bit(pin, round: i))
            state = .awaitingReveal(i)
            return PairingStep(send: [.pairCommitH(PairCommit(round: UInt8(i), commitment: cb))])
        case let (.awaitingReveal(i), .pairRevealC(r)):
            guard Int(r.round) == i, r.nonce.count == PairingCrypto.nonceSize else { return violation("reveal round") }
            let expected = PairingCrypto.commitment(role: .client, nonce: r.nonce, fpC: fpC, fpH: fpH, round: UInt8(i),
                                                    bit: PairingPIN.bit(pin, round: i))
            guard constantTimeEquals(expected, clientCommitment) else { return finish(.wrongPin, close: true) }
            let reveal = ControlMessage.pairRevealH(PairReveal(round: UInt8(i), nonce: hostNonce))
            state = i + 1 < DreamaConstants.pinRounds ? .awaitingCommit(i + 1) : .awaitingDone
            return PairingStep(send: [reveal])
        case let (.awaitingDone, .pairDone(v)):
            guard v == 1 else { return violation("PAIR_DONE value") }
            return finish(.success, close: false)
        default:
            return violation("unexpected \(message.name) during pairing")
        }
    }
}

/// Headset-side pairing state machine (used by DreamaClient and tests).
public final class ClientPairingSession {
    private enum State: Equatable {
        case idle
        case awaitingReady
        case awaitingPin
        case awaitingCommitH(Int)
        case awaitingRevealH(Int)
        case awaitingResult
        case finished
    }

    public let fpC: Data
    public let fpH: Data
    private let random: RandomSource
    private var state: State = .idle
    private var pin: UInt32 = 0
    private var clientNonce = Data()
    private var hostCommitment = Data()
    public private(set) var ready: PairReady?

    public init(fpC: Data, fpH: Data, random: RandomSource = SecureRandomSource.shared) {
        self.fpC = fpC; self.fpH = fpH; self.random = random
    }

    public var isAwaitingPin: Bool { state == .awaitingPin }
    public var isFinished: Bool { state == .finished }

    public func start(deviceName: String) -> ControlMessage {
        state = .awaitingReady
        return .pairStart(deviceName: deviceName)
    }

    private func violation(_ why: String) -> PairingStep {
        state = .finished
        return PairingStep(outcome: .protocolViolation(why), close: true)
    }

    private func commit(_ i: Int) -> ControlMessage {
        clientNonce = random.bytes(PairingCrypto.nonceSize)
        let ca = PairingCrypto.commitment(role: .client, nonce: clientNonce, fpC: fpC, fpH: fpH, round: UInt8(i),
                                          bit: PairingPIN.bit(pin, round: i))
        return .pairCommitC(PairCommit(round: UInt8(i), commitment: ca))
    }

    /// The user entered the PIN (nil = cancelled).
    public func providePin(_ pinValue: UInt32?) -> PairingStep {
        guard state == .awaitingPin else { return violation("PIN provided out of order") }
        guard let p = pinValue, p < 1_000_000 else {
            state = .finished
            return PairingStep(outcome: .failed(.rejected), close: true)
        }
        pin = p
        state = .awaitingCommitH(0)
        return PairingStep(send: [commit(0)])
    }

    public func handle(_ message: ControlMessage) -> PairingStep {
        if case let .pairResult(r) = message {
            // Success is only meaningful after all 20 rounds verified and PAIR_DONE was sent.
            if r.result == .success {
                guard state == .awaitingResult else { return violation("early PAIR_RESULT(0)") }
                state = .finished
                return PairingStep(outcome: .success)
            }
            guard state != .idle && state != .finished else { return violation("unexpected PAIR_RESULT") }
            state = .finished
            return PairingStep(outcome: .failed(r.result), close: false)
        }
        switch (state, message) {
        case let (.awaitingReady, .pairReady(r)):
            ready = r
            state = .awaitingPin
            return PairingStep()
        case let (.awaitingCommitH(i), .pairCommitH(c)):
            guard Int(c.round) == i, c.commitment.count == 32 else { return violation("commit round") }
            hostCommitment = c.commitment
            state = .awaitingRevealH(i)
            return PairingStep(send: [.pairRevealC(PairReveal(round: UInt8(i), nonce: clientNonce))])
        case let (.awaitingRevealH(i), .pairRevealH(r)):
            guard Int(r.round) == i, r.nonce.count == PairingCrypto.nonceSize else { return violation("reveal round") }
            let expected = PairingCrypto.commitment(role: .host, nonce: r.nonce, fpC: fpC, fpH: fpH, round: UInt8(i),
                                                    bit: PairingPIN.bit(pin, round: i))
            guard constantTimeEquals(expected, hostCommitment) else {
                state = .finished
                return PairingStep(outcome: .hostVerificationFailed, close: true)
            }
            if i + 1 < DreamaConstants.pinRounds {
                state = .awaitingCommitH(i + 1)
                return PairingStep(send: [commit(i + 1)])
            }
            state = .awaitingResult
            return PairingStep(send: [.pairDone(1)])
        default:
            return violation("unexpected \(message.name) during pairing")
        }
    }
}
