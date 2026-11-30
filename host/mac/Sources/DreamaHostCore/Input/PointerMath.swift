import CoreGraphics

/// Absolute headset coordinates (0...65535) → global CGEvent points on the streamed display.
public enum PointerMapper {
    public static func point(x: UInt16, y: UInt16, in bounds: CGRect) -> CGPoint {
        let fx = CGFloat(x) / 65535, fy = CGFloat(y) / 65535
        // 65535 is the far edge; keep the point on the display (the last point row/column)
        let px = bounds.minX + min(fx * bounds.width, max(0, bounds.width - 1))
        let py = bounds.minY + min(fy * bounds.height, max(0, bounds.height - 1))
        return CGPoint(x: px.rounded(.down), y: py.rounded(.down))
    }

    /// Clamps a point (after a relative move) to the display.
    public static func clamp(_ p: CGPoint, to bounds: CGRect) -> CGPoint {
        CGPoint(x: min(max(p.x, bounds.minX), bounds.maxX - 1), y: min(max(p.y, bounds.minY), bounds.maxY - 1))
    }
}

/// Headset scroll (120 = one notch, `dy > 0` up, `dx > 0` right) → CGEvent scroll-wheel events.
///
/// Whole notches become line-unit events (what a mouse wheel sends, so apps apply their usual
/// line step); fractional amounts (smooth scrolling from a thumbstick or pinch-drag) become
/// pixel-unit events at `pixelsPerNotch`, with the rounding remainder carried to the next event.
/// CGEvent wheel 1 positive = up; wheel 2 positive = left, so `dx` is negated.
public struct ScrollConverter: Sendable {
    public struct Step: Equatable, Sendable {
        public let units: CGScrollEventUnit
        public let vertical: Int32
        public let horizontal: Int32
    }

    public var pixelsPerNotch: Double
    private var residualX = 0.0
    private var residualY = 0.0

    public init(pixelsPerNotch: Double = 40) { self.pixelsPerNotch = pixelsPerNotch }

    public mutating func convert(dx: Int16, dy: Int16) -> Step? {
        guard dx != 0 || dy != 0 else { return nil }
        if Int(dx) % 120 == 0 && Int(dy) % 120 == 0 && residualX == 0 && residualY == 0 {
            return Step(units: .line, vertical: Int32(dy) / 120, horizontal: -Int32(dx) / 120)
        }
        let vx = Double(dx) * pixelsPerNotch / 120 + residualX
        let vy = Double(dy) * pixelsPerNotch / 120 + residualY
        let px = vx.rounded(.towardZero), py = vy.rounded(.towardZero)
        residualX = vx - px
        residualY = vy - py
        guard px != 0 || py != 0 else { return nil }
        return Step(units: .pixel, vertical: Int32(py), horizontal: -Int32(px))
    }

    public mutating func reset() {
        residualX = 0
        residualY = 0
    }
}

/// Double/triple-click detection for synthesized clicks (CGEvent needs an explicit click state).
public struct ClickCounter: Sendable {
    public var intervalNs: UInt64
    public var radius: CGFloat
    private var last: (button: UInt8, at: UInt64, point: CGPoint, count: Int64)?

    public init(intervalNs: UInt64 = 500_000_000, radius: CGFloat = 4) {
        self.intervalNs = intervalNs
        self.radius = radius
    }

    public mutating func down(button: UInt8, at t: UInt64, point: CGPoint) -> Int64 {
        var count: Int64 = 1
        if let last, last.button == button, t >= last.at, t - last.at <= intervalNs,
           abs(last.point.x - point.x) <= radius, abs(last.point.y - point.y) <= radius {
            count = last.count + 1
        }
        last = (button, t, point, count)
        return count
    }

    public func current(button: UInt8) -> Int64 {
        guard let last, last.button == button else { return 1 }
        return last.count
    }
}
