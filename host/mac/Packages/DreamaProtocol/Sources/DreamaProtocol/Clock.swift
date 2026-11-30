import Foundation

/// A monotonic nanosecond clock. Injected everywhere time matters so tests can be deterministic.
public protocol MonotonicClock: AnyObject {
    func nowNs() -> UInt64
}

/// `CLOCK_UPTIME_RAW` — the clock ScreenCaptureKit / CoreMedia host time stamps use on the Mac.
public final class UptimeRawClock: MonotonicClock, @unchecked Sendable {
    public static let shared = UptimeRawClock()
    public init() {}
    public func nowNs() -> UInt64 { clock_gettime_nsec_np(CLOCK_UPTIME_RAW) }
}

/// A manually advanced clock for tests.
public final class ManualClock: MonotonicClock, @unchecked Sendable {
    private let lock = NSLock()
    private var current: UInt64

    public init(startNs: UInt64 = 1_000_000_000) { current = startNs }

    public func nowNs() -> UInt64 {
        lock.lock(); defer { lock.unlock() }
        return current
    }

    public func advance(ns: UInt64) {
        lock.lock(); current &+= ns; lock.unlock()
    }

    public func advance(ms: Double) { advance(ns: UInt64(ms * 1_000_000)) }

    public func set(_ ns: UInt64) {
        lock.lock(); current = ns; lock.unlock()
    }
}

public extension UInt64 {
    /// Saturating difference `self - other`, 0 when `other` is later.
    @inline(__always) func since(_ other: UInt64) -> UInt64 { self >= other ? self - other : 0 }
}

public enum Time {
    public static func ms(_ v: Double) -> UInt64 { UInt64(max(0, v) * 1_000_000) }
    public static func sec(_ v: Double) -> UInt64 { UInt64(max(0, v) * 1_000_000_000) }
}
