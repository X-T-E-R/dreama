import CryptoKit
import DreamaProtocol
import Foundation
import Security

public enum IdentityError: Error, LocalizedError {
    case generationFailed(String)
    case importFailed(OSStatus)
    case missingIdentity
    case fileError(String)

    public var errorDescription: String? {
        switch self {
        case let .generationFailed(m): return "TLS identity generation failed: \(m)"
        case let .importFailed(s): return "TLS identity import failed (\(s))"
        case .missingIdentity: return "TLS identity missing from PKCS#12"
        case let .fileError(m): return "identity file error: \(m)"
        }
    }
}

/// A loaded TLS identity: private key + self-signed certificate, and its fingerprint
/// (SHA-256 of the certificate DER).
public struct TLSIdentity: @unchecked Sendable {
    public let secIdentity: SecIdentity
    public let certificateDER: Data
    public let fingerprint: Data

    public var fingerprintHex: String { Hex.encode(fingerprint) }
    public var shortFingerprint: String { Fingerprint.short(fingerprint) }

    public static func fingerprint(ofDER der: Data) -> Data { Data(SHA256.hash(data: der)) }
}

/// Persistent self-signed identity on disk, created with the system `/usr/bin/openssl` (LibreSSL) and
/// imported with `SecPKCS12Import` — the approach of `host/Sources/Depth3DHostCore/TLSIdentityManager.swift`.
///
/// Files (directory 0700, files 0600):
///   `<name>.p12`        PKCS#12 with the RSA-2048 key and certificate (10-year validity)
///   `<name>.p12.pass`   random 128-bit passphrase for the PKCS#12
///   `<name>.cert.pem`   certificate (public)
/// The unencrypted key PEM produced by openssl is deleted right after export. The passphrase lives
/// next to the PKCS#12 rather than in the Keychain: the PKCS#12 must be readable by an unsigned
/// command-line build and by tests without Keychain prompts, and a Keychain item would not add
/// protection against an attacker who can already read this user's 0600 files. On macOS 15+ the
/// import is memory-only (`kSecImportToMemoryOnly`), so nothing is written to the login keychain.
public enum PersistentIdentity {
    public static func loadOrCreate(directory: URL, name: String, commonName: String,
                                    logger: DreamaLogger = NullLogger.shared) throws -> TLSIdentity {
        let fm = FileManager.default
        try ensurePrivateDirectory(directory)
        let p12 = directory.appendingPathComponent("\(name).p12")
        let pass = directory.appendingPathComponent("\(name).p12.pass")
        let cert = directory.appendingPathComponent("\(name).cert.pem")

        if fm.fileExists(atPath: p12.path), fm.fileExists(atPath: pass.path) {
            do {
                return try load(p12: p12, pass: pass)
            } catch {
                logger.log(.error, "identity", "stored \(name) identity unreadable (\(error)); generating a new one")
            }
        }
        try generate(directory: directory, name: name, commonName: commonName, p12: p12, pass: pass, cert: cert)
        let id = try load(p12: p12, pass: pass)
        logger.log(.info, "identity", "generated \(name) identity fp=\(id.shortFingerprint)")
        return id
    }

    static func ensurePrivateDirectory(_ url: URL) throws {
        let fm = FileManager.default
        do {
            try fm.createDirectory(at: url, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
            try fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: url.path)
        } catch {
            throw IdentityError.fileError("cannot create \(url.lastPathComponent): \(error.localizedDescription)")
        }
    }

    /// Writes `data` atomically with mode 0600.
    static func writePrivate(_ data: Data, to url: URL) throws {
        let tmp = url.deletingLastPathComponent().appendingPathComponent(".\(url.lastPathComponent).\(UUID().uuidString).tmp")
        guard FileManager.default.createFile(atPath: tmp.path, contents: data, attributes: [.posixPermissions: 0o600]) else {
            throw IdentityError.fileError("cannot write \(url.lastPathComponent)")
        }
        if rename(tmp.path, url.path) != 0 {
            try? FileManager.default.removeItem(at: tmp)
            throw IdentityError.fileError("cannot replace \(url.lastPathComponent)")
        }
    }

    private static func load(p12: URL, pass: URL) throws -> TLSIdentity {
        let passphrase = try String(contentsOf: pass, encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines)
        let data = try Data(contentsOf: p12)
        var options: [String: Any] = [kSecImportExportPassphrase as String: passphrase]
        if #available(macOS 15.0, *) {
            options[kSecImportToMemoryOnly as String] = kCFBooleanTrue
        }
        var items: CFArray?
        let status = SecPKCS12Import(data as CFData, options as CFDictionary, &items)
        guard status == errSecSuccess else { throw IdentityError.importFailed(status) }
        guard let array = items as? [[String: Any]], let first = array.first,
              let ref = first[kSecImportItemIdentity as String] else { throw IdentityError.missingIdentity }
        guard CFGetTypeID(ref as CFTypeRef) == SecIdentityGetTypeID() else { throw IdentityError.missingIdentity }
        let identity = ref as! SecIdentity // type checked above
        var certRef: SecCertificate?
        guard SecIdentityCopyCertificate(identity, &certRef) == errSecSuccess, let certificate = certRef else {
            throw IdentityError.missingIdentity
        }
        let der = SecCertificateCopyData(certificate) as Data
        return TLSIdentity(secIdentity: identity, certificateDER: der, fingerprint: TLSIdentity.fingerprint(ofDER: der))
    }

    private static func generate(directory: URL, name: String, commonName: String, p12: URL, pass: URL, cert: URL) throws {
        let fm = FileManager.default
        // Work inside a private scratch directory so the temporary key PEM is never world-readable.
        let work = directory.appendingPathComponent(".gen-\(UUID().uuidString)")
        try ensurePrivateDirectory(work)
        defer { try? fm.removeItem(at: work) }
        let key = work.appendingPathComponent("key.pem")
        let crt = work.appendingPathComponent("cert.pem")
        let out = work.appendingPathComponent("identity.p12")
        let pw = work.appendingPathComponent("pass")

        let passphrase = Hex.encode(SecureRandomSource.shared.bytes(16))
        try writePrivate(Data(passphrase.utf8), to: pw)

        let cn = commonName.unicodeScalars.filter { $0.isASCII && $0 != "/" && $0 != "\\" && $0 != "=" && $0.value >= 0x20 }
        let safeCN = String(String.UnicodeScalarView(cn)).prefix(60)
        let subject = "/CN=\(safeCN.isEmpty ? "Dreama" : String(safeCN))"
        let openssl = "/usr/bin/openssl"
        try run(openssl, ["req", "-x509", "-newkey", "rsa:2048", "-sha256", "-keyout", key.path, "-out", crt.path,
                          "-days", "3650", "-nodes", "-subj", subject])
        _ = chmod(key.path, 0o600)
        // The passphrase is passed via file so it never appears in argv.
        try run(openssl, ["pkcs12", "-export", "-out", out.path, "-inkey", key.path, "-in", crt.path,
                          "-passout", "file:\(pw.path)"])

        try writePrivate(try Data(contentsOf: out), to: p12)
        try writePrivate(Data(passphrase.utf8), to: pass)
        try writePrivate(try Data(contentsOf: crt), to: cert)
    }

    private static func run(_ executable: String, _ arguments: [String]) throws {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: executable)
        proc.arguments = arguments
        let errPipe = Pipe()
        proc.standardOutput = FileHandle.nullDevice
        proc.standardError = errPipe
        proc.standardInput = FileHandle.nullDevice
        do { try proc.run() } catch { throw IdentityError.generationFailed("cannot run openssl") }
        let errData = errPipe.fileHandleForReading.readDataToEndOfFile()
        proc.waitUntilExit()
        if proc.terminationStatus != 0 {
            // openssl's stderr contains no secrets (key material goes to files), keep the tail only.
            let msg = String(decoding: errData.suffix(300), as: UTF8.self)
            throw IdentityError.generationFailed(msg.trimmingCharacters(in: .whitespacesAndNewlines))
        }
    }
}

/// The Mac's identity: TLS identity + persistent lowercase `hostId` UUID.
public struct HostIdentity: @unchecked Sendable {
    public let tls: TLSIdentity
    public let hostId: String

    public static func loadOrCreate(stateDirectory: URL, commonName: String, logger: DreamaLogger = NullLogger.shared) throws -> HostIdentity {
        let tls = try PersistentIdentity.loadOrCreate(directory: stateDirectory.appendingPathComponent("identity"),
                                                      name: "host", commonName: commonName, logger: logger)
        let idURL = stateDirectory.appendingPathComponent("host-id")
        if let s = try? String(contentsOf: idURL, encoding: .utf8),
           let uuid = UUID(uuidString: s.trimmingCharacters(in: .whitespacesAndNewlines)) {
            return HostIdentity(tls: tls, hostId: uuid.uuidString.lowercased())
        }
        let id = UUID().uuidString.lowercased()
        try PersistentIdentity.writePrivate(Data(id.utf8), to: idURL)
        return HostIdentity(tls: tls, hostId: id)
    }
}

/// The headset's identity (reference client): TLS client certificate.
public struct ClientIdentity: @unchecked Sendable {
    public let tls: TLSIdentity

    public static func loadOrCreate(stateDirectory: URL, commonName: String = "Dreama Headset",
                                    logger: DreamaLogger = NullLogger.shared) throws -> ClientIdentity {
        let tls = try PersistentIdentity.loadOrCreate(directory: stateDirectory.appendingPathComponent("identity"),
                                                      name: "client", commonName: commonName, logger: logger)
        return ClientIdentity(tls: tls)
    }
}
