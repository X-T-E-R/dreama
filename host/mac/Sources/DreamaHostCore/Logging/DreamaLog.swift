import Foundation
import os

/// Logging for Dreama Host: `os.Logger` (subsystem `dev.dreama.host`) plus a rotating plain-text
/// file in `~/Library/Logs/Dreama Host/`.
///
/// Every line carries the shared `depth3d:` prefix. Callers must never pass keys, PEM, passwords
/// or PINs; certificates are logged only as the first 16 hex characters of their SHA-256.
public enum DreamaLog {
    public static let subsystem = "dev.dreama.host"
    public static let prefix = "depth3d:"

    public enum Level: Int, Comparable, Sendable {
        case debug = 0, info, warning, error
        public static func < (a: Level, b: Level) -> Bool { a.rawValue < b.rawValue }
        var tag: String {
            switch self {
            case .debug: return "DEBUG"
            case .info: return "INFO"
            case .warning: return "WARN"
            case .error: return "ERROR"
            }
        }
    }

    public static var defaultLogDirectory: URL {
        FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent("Library/Logs/Dreama Host", isDirectory: true)
    }

    private static let state = LogState()

    /// Starts writing to `<directory>/dreama-host.log` (rotated at `maxBytes`, `keep` old files).
    public static func enableFileLogging(directory: URL = defaultLogDirectory,
                                         maxBytes: Int = 5 * 1024 * 1024, keep: Int = 3) {
        state.configureFile(directory: directory, maxBytes: maxBytes, keep: keep)
    }

    /// Also echo every line to standard error (headless and test modes).
    public static func setEchoToStderr(_ on: Bool) { state.setEcho(on) }

    public static func setMinimumLevel(_ level: Level) { state.setMinimum(level) }

    public static var logFileURL: URL? { state.currentFile }

    public static func debug(_ message: @autoclosure () -> String, category: String = "host") {
        log(.debug, message(), category: category)
    }

    public static func info(_ message: @autoclosure () -> String, category: String = "host") {
        log(.info, message(), category: category)
    }

    public static func warning(_ message: @autoclosure () -> String, category: String = "host") {
        log(.warning, message(), category: category)
    }

    public static func error(_ message: @autoclosure () -> String, category: String = "host") {
        log(.error, message(), category: category)
    }

    public static func log(_ level: Level, _ message: String, category: String) {
        guard level >= state.minimum else { return }
        let line = "\(prefix) [\(category)] \(message)"
        let logger = Logger(subsystem: subsystem, category: category)
        switch level {
        case .debug: logger.debug("\(line, privacy: .public)")
        case .info: logger.info("\(line, privacy: .public)")
        case .warning: logger.warning("\(line, privacy: .public)")
        case .error: logger.error("\(line, privacy: .public)")
        }
        state.write(level: level, line: line)
    }
}

private final class LogState: @unchecked Sendable {
    private let lock = NSLock()
    private var handle: FileHandle?
    private var fileURL: URL?
    private var maxBytes = 5 * 1024 * 1024
    private var keep = 3
    private var echo = false
    private var minLevel: DreamaLog.Level = .info
    private let formatter: ISO8601DateFormatter = {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return f
    }()

    var minimum: DreamaLog.Level { lock.withLock { minLevel } }
    var currentFile: URL? { lock.withLock { fileURL } }

    func setEcho(_ on: Bool) { lock.withLock { echo = on } }
    func setMinimum(_ level: DreamaLog.Level) { lock.withLock { minLevel = level } }

    func configureFile(directory: URL, maxBytes: Int, keep: Int) {
        lock.withLock {
            let fm = FileManager.default
            try? fm.createDirectory(at: directory, withIntermediateDirectories: true)
            let url = directory.appendingPathComponent("dreama-host.log")
            if !fm.fileExists(atPath: url.path) {
                fm.createFile(atPath: url.path, contents: nil, attributes: [.posixPermissions: 0o600])
            }
            try? handle?.close()
            handle = try? FileHandle(forWritingTo: url)
            _ = try? handle?.seekToEnd()
            fileURL = url
            self.maxBytes = maxBytes
            self.keep = max(1, keep)
        }
    }

    func write(level: DreamaLog.Level, line: String) {
        lock.withLock {
            let stamped = "\(formatter.string(from: Date())) \(level.tag) \(line)\n"
            let data = Data(stamped.utf8)
            if echo { FileHandle.standardError.write(data) }
            guard let handle else { return }
            handle.write(data)
            if let size = try? handle.offset(), size > UInt64(maxBytes) { rotate() }
        }
    }

    /// Caller holds the lock.
    private func rotate() {
        guard let url = fileURL else { return }
        let fm = FileManager.default
        try? handle?.close()
        handle = nil
        let base = url.path
        try? fm.removeItem(atPath: "\(base).\(keep)")
        if keep > 1 {
            for index in stride(from: keep - 1, through: 1, by: -1) {
                let from = "\(base).\(index)"
                if fm.fileExists(atPath: from) { try? fm.moveItem(atPath: from, toPath: "\(base).\(index + 1)") }
            }
        }
        try? fm.moveItem(atPath: base, toPath: "\(base).1")
        fm.createFile(atPath: base, contents: nil, attributes: [.posixPermissions: 0o600])
        handle = try? FileHandle(forWritingTo: url)
    }
}
