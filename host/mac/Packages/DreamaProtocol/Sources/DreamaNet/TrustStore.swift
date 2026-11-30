import DreamaProtocol
import Foundation

/// A headset paired with this Mac.
public struct PairedDevice: Codable, Equatable, Sendable {
    /// Lowercase hex SHA-256 of the headset certificate DER (64 characters).
    public var fingerprintHex: String
    public var name: String
    public var pairedAt: Date

    public init(fingerprintHex: String, name: String, pairedAt: Date) {
        self.fingerprintHex = fingerprintHex.lowercased(); self.name = name; self.pairedAt = pairedAt
    }

    public var shortFingerprint: String { Fingerprint.short(fingerprintHex) }
}

/// A Mac the headset (reference client) has paired with.
public struct TrustedHost: Codable, Equatable, Sendable {
    public var hostId: String
    public var name: String
    public var fingerprintHex: String
    public var pairedAt: Date

    public init(hostId: String, name: String, fingerprintHex: String, pairedAt: Date) {
        self.hostId = hostId.lowercased(); self.name = name; self.fingerprintHex = fingerprintHex.lowercased(); self.pairedAt = pairedAt
    }
}

/// Thread-safe JSON array persisted at `url` (0600, atomic replace).
final class JSONListFile<Element: Codable>: @unchecked Sendable {
    private let url: URL
    private let lock = NSLock()
    private var items: [Element]

    init(url: URL) throws {
        self.url = url
        try PersistentIdentity.ensurePrivateDirectory(url.deletingLastPathComponent())
        if let data = try? Data(contentsOf: url) {
            let decoder = JSONDecoder()
            decoder.dateDecodingStrategy = .iso8601
            items = (try? decoder.decode([Element].self, from: data)) ?? []
        } else {
            items = []
        }
    }

    func all() -> [Element] {
        lock.lock(); defer { lock.unlock() }
        return items
    }

    /// Applies `change` and persists. Returns the change's result.
    @discardableResult
    func mutate<R>(_ change: (inout [Element]) -> R) throws -> R {
        lock.lock(); defer { lock.unlock() }
        var copy = items
        let r = change(&copy)
        let encoder = JSONEncoder()
        encoder.dateEncodingStrategy = .iso8601
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        try PersistentIdentity.writePrivate(try encoder.encode(copy), to: url)
        items = copy
        return r
    }
}

/// Paired headsets, stored as `paired-devices.json` in the state directory.
public final class TrustStore: @unchecked Sendable {
    private let file: JSONListFile<PairedDevice>

    public init(stateDirectory: URL) throws {
        file = try JSONListFile(url: stateDirectory.appendingPathComponent("paired-devices.json"))
    }

    public func list() -> [PairedDevice] { file.all().sorted { $0.pairedAt < $1.pairedAt } }

    public func contains(fingerprintHex: String) -> Bool {
        let fp = fingerprintHex.lowercased()
        return file.all().contains { $0.fingerprintHex == fp }
    }

    public func device(fingerprintHex: String) -> PairedDevice? {
        let fp = fingerprintHex.lowercased()
        return file.all().first { $0.fingerprintHex == fp }
    }

    /// Adds or replaces the entry with the same fingerprint.
    public func add(_ device: PairedDevice) throws {
        try file.mutate { list in
            list.removeAll { $0.fingerprintHex == device.fingerprintHex }
            list.append(device)
        }
    }

    @discardableResult
    public func remove(fingerprintHex: String) throws -> Bool {
        let fp = fingerprintHex.lowercased()
        return try file.mutate { list -> Bool in
            let before = list.count
            list.removeAll { $0.fingerprintHex == fp }
            return list.count != before
        }
    }
}

/// Hosts trusted by the reference client, stored as `trusted-hosts.json`.
public final class ClientTrustStore: @unchecked Sendable {
    private let file: JSONListFile<TrustedHost>

    public init(stateDirectory: URL) throws {
        file = try JSONListFile(url: stateDirectory.appendingPathComponent("trusted-hosts.json"))
    }

    public func list() -> [TrustedHost] { file.all() }

    public func host(id: String) -> TrustedHost? {
        let id = id.lowercased()
        return file.all().first { $0.hostId == id }
    }

    public func add(_ host: TrustedHost) throws {
        try file.mutate { list in
            list.removeAll { $0.hostId == host.hostId }
            list.append(host)
        }
    }

    @discardableResult
    public func remove(hostId: String) throws -> Bool {
        let id = hostId.lowercased()
        return try file.mutate { list -> Bool in
            let before = list.count
            list.removeAll { $0.hostId == id }
            return list.count != before
        }
    }
}
