import DreamaProtocol
import Foundation
import Network
import Security

/// TLS parameter construction shared by the server and the reference client.
enum TLSSetup {
    /// Server: TLS 1.2…1.3, client certificate required, any self-signed certificate accepted at the TLS
    /// layer (trust comes from pairing), ALPN `dreama-host/1` offered.
    static func serverParameters(identity: TLSIdentity, queue: DispatchQueue) -> NWParameters {
        let tls = NWProtocolTLS.Options()
        let sec = tls.securityProtocolOptions
        if let local = sec_identity_create(identity.secIdentity) {
            sec_protocol_options_set_local_identity(sec, local)
        }
        sec_protocol_options_set_min_tls_protocol_version(sec, .TLSv12)
        sec_protocol_options_set_max_tls_protocol_version(sec, .TLSv13)
        sec_protocol_options_set_peer_authentication_required(sec, true)
        sec_protocol_options_add_tls_application_protocol(sec, DreamaConstants.alpn)
        sec_protocol_options_set_verify_block(sec, { _, trust, complete in
            // Accept any certificate; require that one was presented. Pairing decides trust.
            let secTrust = sec_trust_copy_ref(trust).takeRetainedValue()
            complete(SecTrustGetCertificateCount(secTrust) > 0)
        }, queue)
        return parameters(tls: tls)
    }

    /// Client: presents `identity`; reports the server's leaf certificate DER to `verify`, which decides.
    static func clientParameters(identity: TLSIdentity, queue: DispatchQueue, verify: @escaping (Data) -> Bool) -> NWParameters {
        let tls = NWProtocolTLS.Options()
        let sec = tls.securityProtocolOptions
        if let local = sec_identity_create(identity.secIdentity) {
            sec_protocol_options_set_local_identity(sec, local)
        }
        sec_protocol_options_set_min_tls_protocol_version(sec, .TLSv12)
        sec_protocol_options_set_max_tls_protocol_version(sec, .TLSv13)
        sec_protocol_options_add_tls_application_protocol(sec, DreamaConstants.alpn)
        sec_protocol_options_set_verify_block(sec, { _, trust, complete in
            let secTrust = sec_trust_copy_ref(trust).takeRetainedValue()
            guard let der = leafDER(secTrust) else { complete(false); return }
            complete(verify(der))
        }, queue)
        return parameters(tls: tls)
    }

    private static func parameters(tls: NWProtocolTLS.Options) -> NWParameters {
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.connectionTimeout = 5
        // No allowLocalEndpointReuse: the listener must not share a port another process is listening on.
        return NWParameters(tls: tls, tcp: tcp)
    }

    static func leafDER(_ trust: SecTrust) -> Data? {
        guard let chain = SecTrustCopyCertificateChain(trust) as? [SecCertificate], let leaf = chain.first else { return nil }
        return SecCertificateCopyData(leaf) as Data
    }

    /// The peer's leaf certificate DER after the handshake completed.
    static func peerCertificateDER(_ connection: NWConnection) -> Data? {
        guard let meta = connection.metadata(definition: NWProtocolTLS.definition) as? NWProtocolTLS.Metadata else { return nil }
        var der: Data?
        sec_protocol_metadata_access_peer_certificate_chain(meta.securityProtocolMetadata) { cert in
            if der == nil {
                let ref = sec_certificate_copy_ref(cert).takeRetainedValue()
                der = SecCertificateCopyData(ref) as Data
            }
        }
        return der
    }

    static func negotiatedALPN(_ connection: NWConnection) -> String? {
        guard let meta = connection.metadata(definition: NWProtocolTLS.definition) as? NWProtocolTLS.Metadata,
              let p = sec_protocol_metadata_get_negotiated_protocol(meta.securityProtocolMetadata) else { return nil }
        return String(cString: p)
    }
}

/// A framed control connection over an `NWConnection`. All callbacks run on `queue`.
final class ControlConnection: @unchecked Sendable {
    static let maxPendingSendBytes = 4 * 1024 * 1024

    let connection: NWConnection
    let queue: DispatchQueue
    let id: Int
    private var decoder = ControlFrameDecoder()
    private var pendingSendBytes = 0
    private(set) var closed = false

    var onReady: (() -> Void)?
    var onMessage: ((ControlMessage) -> Void)?
    /// A framing or decoding error: the owner must send BYE(3) and close.
    var onProtocolError: ((String) -> Void)?
    var onClosed: ((NWError?) -> Void)?

    init(connection: NWConnection, queue: DispatchQueue, id: Int) {
        self.connection = connection
        self.queue = queue
        self.id = id
    }

    func start() {
        connection.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                self.onReady?()
                self.receive()
            case let .failed(err):
                self.finish(err)
            case .cancelled:
                self.finish(nil)
            case let .waiting(err):
                // A refused / unreachable peer: do not wait for the path to change.
                self.finish(err)
            default:
                break
            }
        }
        connection.start(queue: queue)
    }

    private func receive() {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, isComplete, error in
            guard let self, !self.closed else { return }
            if let data, !data.isEmpty {
                do {
                    let frames = try self.decoder.feed(data)
                    for f in frames {
                        if self.closed || self.closedForInput { return }
                        do {
                            self.onMessage?(try ControlMessage.decode(f))
                        } catch {
                            self.onProtocolError?("malformed \(String(format: "0x%02x", f.type)): \(error)")
                            return
                        }
                    }
                } catch {
                    self.onProtocolError?("framing: \(error)")
                    return
                }
            }
            if isComplete || error != nil {
                self.close()
                return
            }
            self.receive()
        }
    }

    func send(_ message: ControlMessage) {
        guard !closed else { return }
        let bytes = message.encoded()
        if pendingSendBytes + bytes.count > Self.maxPendingSendBytes {
            // The peer is not reading; never queue without bound.
            close()
            return
        }
        pendingSendBytes += bytes.count
        connection.send(content: bytes, completion: .contentProcessed { [weak self] _ in
            guard let self else { return }
            self.pendingSendBytes -= bytes.count
        })
    }

    /// Sends BYE and closes once it has been handed to TLS.
    func sendByeAndClose(_ reason: ByeReason, _ message: String) {
        guard !closed else { return }
        let bytes = ControlMessage.bye(Bye(reason: reason, message: message)).encoded()
        // Strong captures on purpose: the owner usually drops this object right away, and the BYE must
        // still be flushed. Both paths end in close(), so the retain is bounded (at most 1 s).
        connection.send(content: bytes, isComplete: true, completion: .contentProcessed { _ in
            self.queue.asyncAfter(deadline: .now() + 0.05) { self.close() }
        })
        queue.asyncAfter(deadline: .now() + 1) { self.close() }
        // Stop processing input right away.
        closedForInput = true
    }

    private(set) var closedForInput = false

    func close() {
        guard !closed else { return }
        connection.cancel()
        finish(nil)
    }

    private func finish(_ error: NWError?) {
        guard !closed else { return }
        closed = true
        connection.stateUpdateHandler = nil
        connection.cancel()
        let cb = onClosed
        onClosed = nil
        onMessage = nil
        onReady = nil
        onProtocolError = nil
        cb?(error)
    }

    var peerCertificateDER: Data? { TLSSetup.peerCertificateDER(connection) }
}
