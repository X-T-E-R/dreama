import CoreVideo
import Foundation

/// Which captured frames get depth (spec「深度」): only while depth is wanted, not paused and the
/// model is loaded; at most one inference running plus `maxPending` waiting (latest-only: a frame
/// that finds the queue full gets no depth, so a promise made with `hasDepth` is always kept);
/// and no faster than the `depthFps` cap.
public struct DepthAdmission: Sendable {
    public var maxPending: Int
    /// Minimum capture-time spacing of depth frames, ns; 0 = no cap.
    public var minIntervalNs: UInt64
    public private(set) var outstanding = 0
    public private(set) var lastAcceptedNs: UInt64?

    public init(maxPending: Int = 1, depthFps: Int = 0) {
        self.maxPending = max(0, maxPending)
        self.minIntervalNs = 0
        setDepthFps(depthFps)
    }

    public mutating func setDepthFps(_ fps: Int) {
        // 10 % slack so capture-time jitter does not halve the rate at an exact multiple
        minIntervalNs = fps > 0 ? UInt64(0.9e9 / Double(fps)) : 0
    }

    public mutating func admit(captureNs: UInt64, enabled: Bool) -> Bool {
        guard enabled, outstanding < 1 + maxPending else { return false }
        if let last = lastAcceptedNs, minIntervalNs > 0, captureNs &- last < minIntervalNs, captureNs >= last {
            return false
        }
        outstanding += 1
        lastAcceptedNs = captureNs
        return true
    }

    public mutating func finished() { outstanding = max(0, outstanding - 1) }

    public mutating func reset() {
        outstanding = 0
        lastAcceptedNs = nil
    }
}

/// Sliding window of samples for medians and rates.
public struct RollingWindow: Sendable {
    public let spanNs: UInt64
    private var items: [(t: UInt64, v: Double)] = []

    public init(spanNs: UInt64 = 1_000_000_000) { self.spanNs = spanNs }

    public mutating func add(_ value: Double, at t: UInt64) {
        items.append((t, value))
        trim(now: t)
    }

    public mutating func trim(now: UInt64) {
        let cutoff = now > spanNs ? now - spanNs : 0
        if let i = items.firstIndex(where: { $0.t >= cutoff }) {
            if i > 0 { items.removeFirst(i) }
        } else {
            items.removeAll()
        }
    }

    public var count: Int { items.count }
    public var values: [Double] { items.map(\.v) }

    public func median() -> Double? { percentile(0.5) }

    public func percentile(_ p: Double) -> Double? {
        guard !items.isEmpty else { return nil }
        let s = items.map(\.v).sorted()
        let i = min(s.count - 1, max(0, Int((Double(s.count) * p).rounded(.up)) - 1))
        return s[i]
    }

    /// Events per second over the window ending at `now`.
    public func rate(now: UInt64) -> Double {
        let cutoff = now > spanNs ? now - spanNs : 0
        return Double(items.filter { $0.t >= cutoff }.count) * 1e9 / Double(spanNs)
    }
}

/// The depth stage: scale the captured frame to the model input, run Core ML, resize, quantise and
/// compress. One inference at a time on its own queue; video never waits for it.
public final class DepthStage {
    public let outputWidth: Int
    public let outputHeight: Int
    public let codec: DepthCodec
    /// Called on the depth queue.
    public var onDepth: ((DepthFrameOutput) -> Void)?

    private let model: DepthModel
    private let scaler: FrameScaler
    private let encoder: DepthFrameEncoder
    private let queue = DispatchQueue(label: "dev.dreama.depth", qos: .userInitiated)
    private let lock = NSLock()
    private var admission: DepthAdmission
    private var paused = false
    private var modelTimes = RollingWindow(spanNs: 2_000_000_000)
    private var latencies = RollingWindow()
    private var scaleTimes = RollingWindow()
    private var generation = 0

    public init(model: DepthModel, width: Int, height: Int, codec: DepthCodec, depthFps: Int,
                maxPending: Int = 1, scalerBackend: FrameScaler.Backend = .pixelTransfer) throws {
        self.model = model
        self.outputWidth = width
        self.outputHeight = height
        self.codec = codec
        self.scaler = try FrameScaler(width: model.inputSize.width, height: model.inputSize.height, backend: scalerBackend)
        self.encoder = try DepthFrameEncoder(width: width, height: height, codec: codec)
        self.admission = DepthAdmission(maxPending: maxPending, depthFps: depthFps)
    }

    public var modelName: String { model.name }

    public func setPaused(_ on: Bool) { lock.withLock { paused = on } }
    public var isPaused: Bool { lock.withLock { paused } }

    public func setDepthFps(_ fps: Int) { lock.withLock { admission.setDepthFps(fps) } }

    /// Decides at capture time whether this frame gets depth; if so, scales it right away (so the
    /// capture buffer goes back to ScreenCaptureKit) and queues the inference. Call from the capture
    /// queue; returns the decision for the video frame's `hasDepth` flag.
    public func offer(_ frame: CapturedFrame, frameId: UInt32) -> Bool {
        let (admitted, generation): (Bool, Int) = lock.withLock {
            (admission.admit(captureNs: frame.captureNs, enabled: !paused), self.generation)
        }
        guard admitted else { return false }
        let t0 = HostClock.nowNs()
        let input: CVPixelBuffer
        do {
            input = try scaler.scale(frame.pixelBuffer)
        } catch {
            lock.withLock { admission.finished() }
            DreamaLog.warning("depth scale failed: \(error)", category: "depth")
            return false
        }
        let t1 = HostClock.nowNs()
        lock.withLock { scaleTimes.add(Double(t1 - t0) / 1e6, at: t1) }
        let captureNs = frame.captureNs
        queue.async { [weak self] in
            self?.run(input, frameId: frameId, captureNs: captureNs, generation: generation)
        }
        return true
    }

    private func run(_ input: CVPixelBuffer, frameId: UInt32, captureNs: UInt64, generation: Int) {
        defer { lock.withLock { if self.generation == generation { admission.finished() } } }
        let t0 = HostClock.nowNs()
        do {
            let map = try model.predict(input)
            let t1 = HostClock.nowNs()
            let out = try encoder.encode(map, modelNs: t1 - t0)
            let done = HostClock.nowNs()
            let frame = DepthFrameOutput(frameId: frameId, captureNs: captureNs, doneNs: done, modelNs: t1 - t0,
                                         payload: out.payload)
            let current: Bool = lock.withLock {
                modelTimes.add(Double(t1 - t0) / 1e6, at: done)
                latencies.add(Double(done - captureNs) / 1e6, at: done)
                return self.generation == generation
            }
            if current { onDepth?(frame) }
        } catch {
            DreamaLog.warning("depth inference failed: \(error)", category: "depth")
        }
    }

    /// Drops queued work's results (stream stop / restart). Inference already running finishes.
    public func reset() {
        lock.withLock {
            generation += 1
            admission.reset()
        }
    }

    /// Waits for queued inferences (tests).
    public func drain() { queue.sync {} }

    public struct Stats: Sendable {
        public var modelMsMedian: Double?
        public var latencyMsMedian: Double?
        public var scaleMsMedian: Double?
        public var fps: Double
    }

    public func stats(now: UInt64 = HostClock.nowNs()) -> Stats {
        lock.withLock {
            latencies.trim(now: now)
            scaleTimes.trim(now: now)
            return Stats(modelMsMedian: modelTimes.median(), latencyMsMedian: latencies.median(),
                         scaleMsMedian: scaleTimes.median(), fps: latencies.rate(now: now))
        }
    }
}
