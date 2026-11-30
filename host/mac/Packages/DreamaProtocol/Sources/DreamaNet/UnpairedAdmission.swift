import Foundation

/// Decides which connections of the unpaired pool (still in the TLS handshake, or not paired) make
/// room for a newly accepted one. Pure, so it is tested without sockets.
///
/// A connection in the handshake has no certificate yet, so even a paired headset counts here. Two
/// rules keep a flood from one address from pushing such a headset out:
/// 1. Each source address may have at most `maxHandshakingPerSource` connections in the handshake;
///    a newcomer over that closes the oldest handshakes of its own source.
/// 2. When the pool is still full, the victim comes from the source holding the most connections
///    (the newcomer counted for its source): its oldest one that is not pairing. A connection of a
///    source holding fewer is never chosen. If that would be the newcomer, it is refused.
struct UnpairedAdmission {
    struct Connection: Equatable {
        var id: Int
        var source: String
        var createdNs: UInt64
        var handshaking: Bool
        var pairing: Bool
    }

    struct Decision: Equatable {
        /// Connections to close before taking the newcomer.
        var close: [Int]
        /// False: refuse the newcomer (then nothing is closed).
        var admit: Bool

        static let refuse = Decision(close: [], admit: false)
    }

    var maxUnpaired: Int
    var maxHandshakingPerSource: Int

    init(maxUnpaired: Int, maxHandshakingPerSource: Int) {
        self.maxUnpaired = maxUnpaired
        self.maxHandshakingPerSource = maxHandshakingPerSource
    }

    init(limits: ServerLimits) {
        self.init(maxUnpaired: limits.maxUnpairedConnections, maxHandshakingPerSource: limits.maxHandshakingPerSource)
    }

    private static func older(_ a: Connection, _ b: Connection) -> Bool {
        (a.createdNs, a.id) < (b.createdNs, b.id)
    }

    func decide(newSource: String, unpaired: [Connection]) -> Decision {
        var pool = unpaired
        var close: [Int] = []

        // 1. The newcomer's own source: at most `maxHandshakingPerSource` in the handshake.
        if maxHandshakingPerSource > 0 {
            let own = pool.filter { $0.handshaking && $0.source == newSource }.sorted(by: Self.older)
            if own.count >= maxHandshakingPerSource {
                let drop = own.prefix(own.count - maxHandshakingPerSource + 1).map(\.id)
                close += drop
                pool.removeAll { drop.contains($0.id) }
            }
        }

        // 2. Pool size: the biggest source gives way.
        while pool.count >= max(1, maxUnpaired) {
            var counts: [String: Int] = [:]
            for c in pool { counts[c.source, default: 0] += 1 }
            counts[newSource, default: 0] += 1
            guard let top = counts.values.max() else { return .refuse }
            let biggest = Set(counts.filter { $0.value == top }.keys)
            guard let victim = pool.filter({ biggest.contains($0.source) && !$0.pairing }).min(by: Self.older) else {
                // Only the newcomer (or a pairing connection) is left to give way.
                return .refuse
            }
            close.append(victim.id)
            pool.removeAll { $0.id == victim.id }
        }
        return Decision(close: close, admit: true)
    }
}
