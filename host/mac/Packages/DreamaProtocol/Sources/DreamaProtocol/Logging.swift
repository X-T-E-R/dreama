import Foundation

public enum DreamaLogLevel: Int, Comparable, Sendable {
    case debug = 0, info, warning, error
    public static func < (a: DreamaLogLevel, b: DreamaLogLevel) -> Bool { a.rawValue < b.rawValue }
}

/// Injectable logger. Implementations receive messages that never contain keys, PINs, private keys or
/// certificates; fingerprints are pre-shortened to 16 hex characters with `Fingerprint.short`.
public protocol DreamaLogger: AnyObject {
    func log(_ level: DreamaLogLevel, _ category: String, _ message: @autoclosure () -> String)
}

/// Discards everything.
public final class NullLogger: DreamaLogger, @unchecked Sendable {
    public static let shared = NullLogger()
    public init() {}
    public func log(_ level: DreamaLogLevel, _ category: String, _ message: @autoclosure () -> String) {}
}

/// Writes `depth3d: [category] message` to stderr (the repository's uniform log prefix).
public final class StderrLogger: DreamaLogger, @unchecked Sendable {
    public let minLevel: DreamaLogLevel
    private let lock = NSLock()
    public init(minLevel: DreamaLogLevel = .info) { self.minLevel = minLevel }
    public func log(_ level: DreamaLogLevel, _ category: String, _ message: @autoclosure () -> String) {
        guard level >= minLevel else { return }
        let line = "depth3d: [\(category)] \(message())\n"
        lock.lock(); defer { lock.unlock() }
        FileHandle.standardError.write(Data(line.utf8))
    }
}

/// Collects lines in memory (tests).
public final class MemoryLogger: DreamaLogger, @unchecked Sendable {
    private let lock = NSLock()
    private var storage: [String] = []
    public init() {}
    public var lines: [String] { lock.lock(); defer { lock.unlock() }; return storage }
    public func log(_ level: DreamaLogLevel, _ category: String, _ message: @autoclosure () -> String) {
        let line = "[\(category)] \(message())"
        lock.lock(); storage.append(line); if storage.count > 10_000 { storage.removeFirst(5_000) }; lock.unlock()
    }
}

public enum Fingerprint {
    /// First 16 lowercase hex characters — the only form allowed in logs and UI.
    public static func short(_ hex: String) -> String { String(hex.lowercased().prefix(16)) }
    public static func short(_ fp: Data) -> String { short(Hex.encode(fp)) }
}
