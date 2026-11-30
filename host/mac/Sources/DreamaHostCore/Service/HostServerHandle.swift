import Foundation

/// A headset this Mac trusts (shown in the menu; removable).
public struct PairedDeviceInfo: Equatable, Sendable {
    public var name: String
    /// SHA-256 of the device certificate, lowercase hex.
    public var fingerprintHex: String
    public var pairedAt: Date?

    public init(name: String, fingerprintHex: String, pairedAt: Date? = nil) {
        self.name = name
        self.fingerprintHex = fingerprintHex
        self.pairedAt = pairedAt
    }

    /// For display and logs: the first 16 hex digits.
    public var shortFingerprint: String { String(fingerprintHex.prefix(16)) }
}

/// What the menu bar and the tools need from the running network server. Implemented by the
/// bridge to `DreamaServer`; the core and the UI stay independent of the protocol package.
public protocol HostServerHandle: AnyObject {
    var controlPort: UInt16 { get }
    /// SHA-256 of this host's certificate, lowercase hex.
    var hostFingerprintHex: String { get }
    func pairedDevices() -> [PairedDeviceInfo]
    func removePairedDevice(fingerprintHex: String)
    func rejectPendingPairing()
    /// Accept PAIR_START for the next 120 s (「配对新头显…」); closes after one pairing.
    func openPairing()
    /// Close pairing now and reject a pairing in progress (「停止配对」).
    func closePairing()
    func stop()
}
