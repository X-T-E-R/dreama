import Foundation

/// Test hook that impairs outgoing datagrams: drop a fraction, duplicate, or reorder (swap with the
/// next datagram). Deterministic for a given seed. Thread-safe; rates may be changed while running
/// (e.g. to simulate a loss burst).
public final class LinkConditioner: @unchecked Sendable {
    private let lock = NSLock()
    private let random: DeterministicRandom
    private var held: Data?
    private var _dropRate: Double
    private var _duplicateRate: Double
    private var _reorderRate: Double

    public private(set) var dropped: UInt64 = 0
    public private(set) var duplicated: UInt64 = 0
    public private(set) var reordered: UInt64 = 0
    public private(set) var passed: UInt64 = 0

    public init(dropRate: Double = 0, duplicateRate: Double = 0, reorderRate: Double = 0, seed: UInt64 = 1) {
        _dropRate = dropRate; _duplicateRate = duplicateRate; _reorderRate = reorderRate
        random = DeterministicRandom(seed: seed)
    }

    public var dropRate: Double {
        get { lock.lock(); defer { lock.unlock() }; return _dropRate }
        set { lock.lock(); _dropRate = newValue; lock.unlock() }
    }

    public var duplicateRate: Double {
        get { lock.lock(); defer { lock.unlock() }; return _duplicateRate }
        set { lock.lock(); _duplicateRate = newValue; lock.unlock() }
    }

    public var reorderRate: Double {
        get { lock.lock(); defer { lock.unlock() }; return _reorderRate }
        set { lock.lock(); _reorderRate = newValue; lock.unlock() }
    }

    /// Returns the datagrams to actually transmit now, in order.
    public func process(_ datagram: Data) -> [Data] {
        lock.lock(); defer { lock.unlock() }
        if random.unit() < _dropRate {
            dropped &+= 1
            return flushLocked()
        }
        var out: [Data] = []
        if held == nil, random.unit() < _reorderRate {
            held = datagram
            reordered &+= 1
            return []
        }
        out.append(datagram)
        passed &+= 1
        if random.unit() < _duplicateRate {
            out.append(datagram)
            duplicated &+= 1
        }
        out.append(contentsOf: flushLocked())
        return out
    }

    /// Releases a datagram held for reordering.
    public func flush() -> [Data] {
        lock.lock(); defer { lock.unlock() }
        return flushLocked()
    }

    private func flushLocked() -> [Data] {
        guard let h = held else { return [] }
        held = nil
        return [h]
    }
}
