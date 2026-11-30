import Darwin
import DreamaProtocol
import Foundation

/// A socket address (IPv4 or IPv6) stored by value.
public struct SocketAddress: Hashable, Sendable, CustomStringConvertible {
    var storage: Data // raw sockaddr bytes (length == sa_len)

    init(storage: sockaddr_storage, length: socklen_t) {
        var s = storage
        self.storage = withUnsafeBytes(of: &s) { Data($0.prefix(Int(length))) }
    }

    var family: Int32 { storage.count >= 2 ? Int32(storage[storage.startIndex + 1]) : AF_UNSPEC }

    func withSockaddr<R>(_ body: (UnsafePointer<sockaddr>, socklen_t) -> R) -> R {
        var ss = sockaddr_storage()
        let n = min(storage.count, MemoryLayout<sockaddr_storage>.size)
        _ = withUnsafeMutableBytes(of: &ss) { dst in storage.prefix(n).copyBytes(to: dst) }
        return withUnsafePointer(to: &ss) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { body($0, socklen_t(n)) }
        }
    }

    public var port: UInt16 {
        withSockaddr { sa, _ in
            switch Int32(sa.pointee.sa_family) {
            case AF_INET: return sa.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { UInt16(bigEndian: $0.pointee.sin_port) }
            case AF_INET6: return sa.withMemoryRebound(to: sockaddr_in6.self, capacity: 1) { UInt16(bigEndian: $0.pointee.sin6_port) }
            default: return 0
            }
        }
    }

    /// Numeric host (for tests and debug logs on loopback only; real device IPs are not logged).
    public var numericHost: String {
        withSockaddr { sa, len in
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            guard getnameinfo(sa, len, &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 else { return "?" }
            return String(cString: host)
        }
    }

    public var description: String { "udp:\(port)" }

    /// Resolves a numeric or DNS host name; IPv4 preferred.
    public static func resolve(host: String, port: UInt16) -> SocketAddress? {
        var hints = addrinfo()
        hints.ai_socktype = SOCK_DGRAM
        hints.ai_flags = AI_NUMERICSERV
        var res: UnsafeMutablePointer<addrinfo>?
        guard getaddrinfo(host, String(port), &hints, &res) == 0, let first = res else { return nil }
        defer { freeaddrinfo(first) }
        var chosen: SocketAddress?
        var p: UnsafeMutablePointer<addrinfo>? = first
        while let ai = p {
            if let addr = ai.pointee.ai_addr {
                var ss = sockaddr_storage()
                withUnsafeMutableBytes(of: &ss) { dst in
                    dst.copyMemory(from: UnsafeRawBufferPointer(start: addr, count: Int(ai.pointee.ai_addrlen)))
                }
                let a = SocketAddress(storage: ss, length: ai.pointee.ai_addrlen)
                if ai.pointee.ai_family == AF_INET { return a }
                if chosen == nil { chosen = a }
            }
            p = ai.pointee.ai_next
        }
        return chosen
    }
}

public enum UDPSocketError: Error {
    case socket(Int32)
    case bind(Int32)
}

/// Non-blocking POSIX UDP socket with a `DispatchSourceRead`. Chosen over `NWListener`/`NWConnection`
/// because the host must answer whichever source address last sent an authenticated datagram (the
/// headset may roam), which needs per-datagram source addresses and `sendto`; it also gives direct
/// control over SO_SNDBUF / SO_RCVBUF and avoids per-flow connection objects.
final class UDPSocket: @unchecked Sendable {
    let fd: Int32
    let queue: DispatchQueue
    private var source: DispatchSourceRead?
    private(set) var localPort: UInt16 = 0
    let family: Int32

    /// Called on `queue` for each datagram.
    var onDatagram: ((Data, SocketAddress) -> Void)?

    private(set) var sendFailures: UInt64 = 0
    private(set) var datagramsSent: UInt64 = 0
    private(set) var bytesSent: UInt64 = 0

    /// - family: AF_INET6 = dual-stack (IPv4-mapped addresses accepted), AF_INET = IPv4 only.
    init(family requested: Int32 = AF_INET6, port: UInt16 = 0, queue: DispatchQueue,
         sendBuffer: Int32 = 4 << 20, receiveBuffer: Int32 = 4 << 20) throws {
        var fam = requested
        var s = socket(fam, SOCK_DGRAM, IPPROTO_UDP)
        if s < 0 && fam == AF_INET6 {
            fam = AF_INET
            s = socket(fam, SOCK_DGRAM, IPPROTO_UDP)
        }
        guard s >= 0 else { throw UDPSocketError.socket(errno) }
        fd = s
        family = fam
        self.queue = queue
        _ = fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK)
        _ = fcntl(fd, F_SETFD, FD_CLOEXEC)
        Self.setBuffer(fd, SO_SNDBUF, sendBuffer)
        Self.setBuffer(fd, SO_RCVBUF, receiveBuffer)
        var bound: Int32
        if fam == AF_INET6 {
            var off: Int32 = 0
            setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &off, socklen_t(MemoryLayout<Int32>.size))
            var addr = sockaddr_in6()
            addr.sin6_len = UInt8(MemoryLayout<sockaddr_in6>.size)
            addr.sin6_family = sa_family_t(AF_INET6)
            addr.sin6_port = port.bigEndian
            addr.sin6_addr = in6addr_any
            bound = withUnsafePointer(to: &addr) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in6>.size)) } }
        } else {
            var addr = sockaddr_in()
            addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            addr.sin_family = sa_family_t(AF_INET)
            addr.sin_port = port.bigEndian
            addr.sin_addr.s_addr = INADDR_ANY
            bound = withUnsafePointer(to: &addr) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) } }
        }
        guard bound == 0 else {
            let e = errno
            Darwin.close(fd)
            throw UDPSocketError.bind(e)
        }
        var ss = sockaddr_storage()
        var len = socklen_t(MemoryLayout<sockaddr_storage>.size)
        _ = withUnsafeMutablePointer(to: &ss) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(fd, $0, &len) } }
        localPort = SocketAddress(storage: ss, length: len).port
    }

    private static func setBuffer(_ fd: Int32, _ opt: Int32, _ size: Int32) {
        // Try the requested size, halving until the kernel accepts it.
        var v = size
        while v >= 65536 {
            if setsockopt(fd, SOL_SOCKET, opt, &v, socklen_t(MemoryLayout<Int32>.size)) == 0 { return }
            v /= 2
        }
    }

    func start() {
        let src = DispatchSource.makeReadSource(fileDescriptor: fd, queue: queue)
        src.setEventHandler { [weak self] in self?.drain() }
        let fd = self.fd
        src.setCancelHandler { Darwin.close(fd) }
        source = src
        src.resume()
    }

    private func drain() {
        var buf = [UInt8](repeating: 0, count: 2048)
        for _ in 0..<256 {
            var ss = sockaddr_storage()
            var len = socklen_t(MemoryLayout<sockaddr_storage>.size)
            let n = buf.withUnsafeMutableBytes { b in
                withUnsafeMutablePointer(to: &ss) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    recvfrom(fd, b.baseAddress, b.count, 0, $0, &len) } }
            }
            if n < 0 { return } // EAGAIN or error
            if n == 0 { continue }
            onDatagram?(Data(buf[0..<n]), SocketAddress(storage: ss, length: len))
        }
    }

    /// Sends one datagram without blocking. Returns false when the kernel refused it (dropped).
    @discardableResult
    func send(_ data: Data, to address: SocketAddress) -> Bool {
        guard !isClosed else { return false }
        var target = address
        if family == AF_INET6, address.family == AF_INET { target = Self.mapToV6(address) }
        let r = data.withUnsafeBytes { b in
            target.withSockaddr { sa, len in sendto(fd, b.baseAddress, b.count, 0, sa, len) }
        }
        if r < 0 { sendFailures &+= 1; return false }
        datagramsSent &+= 1
        bytesSent &+= UInt64(r)
        return true
    }

    /// IPv4 address → IPv4-mapped IPv6 for a dual-stack socket.
    static func mapToV6(_ a: SocketAddress) -> SocketAddress {
        a.withSockaddr { sa, _ -> SocketAddress in
            let v4 = sa.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee }
            var v6 = sockaddr_in6()
            v6.sin6_len = UInt8(MemoryLayout<sockaddr_in6>.size)
            v6.sin6_family = sa_family_t(AF_INET6)
            v6.sin6_port = v4.sin_port
            withUnsafeMutableBytes(of: &v6.sin6_addr) { p in
                p[10] = 0xFF; p[11] = 0xFF
                withUnsafeBytes(of: v4.sin_addr) { src in for i in 0..<4 { p[12 + i] = src[i] } }
            }
            var ss = sockaddr_storage()
            withUnsafeMutableBytes(of: &ss) { dst in withUnsafeBytes(of: v6) { dst.copyMemory(from: $0) } }
            return SocketAddress(storage: ss, length: socklen_t(MemoryLayout<sockaddr_in6>.size))
        }
    }

    private var isClosed = false

    func close() {
        guard !isClosed else { return }
        isClosed = true
        onDatagram = nil
        if let s = source {
            source = nil
            s.cancel()
        } else {
            Darwin.close(fd)
        }
    }
}
