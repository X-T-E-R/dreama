import CoreGraphics
import CoreVideo
import Foundation
import VideoToolbox

/// A capture source with moving test content and a test tone (tests, benchmarks, `--synthetic`).
/// Needs no Screen Recording permission and no display.
///
/// A ring of frames is drawn once at start (IOSurface-backed, in the requested pixel format), then
/// handed out at the requested rate, so producing a frame costs nothing and measurements see only
/// the pipeline. Capture time is the clock reading when a frame is handed out.
public final class SyntheticCaptureSource: CaptureSource {
    public let label = "synthetic"
    /// Pretend display size, used for the stream geometry.
    public let displayWidth: Int
    public let displayHeight: Int
    public let ringSize: Int
    /// When true, emits `.idle` events instead of frames (a screen that does not change).
    public var simulateIdle = false

    private let videoQueue = DispatchQueue(label: "dev.dreama.capture.synthetic.video", qos: .userInteractive)
    private let audioQueue = DispatchQueue(label: "dev.dreama.capture.synthetic.audio", qos: .userInitiated)
    private var videoTimer: DispatchSourceTimer?
    private var audioTimer: DispatchSourceTimer?
    private var request: CaptureRequest?
    private var videoHandler: ((CaptureEvent) -> Void)?
    private var audioHandler: ((CapturedAudio) -> Void)?
    private var ring: [CVPixelBuffer] = []
    private var ringKey: (Int, Int, OSType)?
    private var index = 0
    private var audioStartNs: UInt64 = 0
    private var audioFrames: UInt64 = 0

    public init(displayWidth: Int = 1920, displayHeight: Int = 1080, ringSize: Int = 60) {
        self.displayWidth = displayWidth
        self.displayHeight = displayHeight
        self.ringSize = max(2, ringSize)
    }

    public func start(_ request: CaptureRequest, video: @escaping (CaptureEvent) -> Void,
                      audio: @escaping (CapturedAudio) -> Void) {
        videoQueue.async {
            self.cancelTimers()
            self.request = request
            self.videoHandler = video
            self.audioHandler = audio
            do {
                try self.prepareRing(width: request.width, height: request.height, format: request.pixelFormat)
            } catch {
                video(.failed(.streamFailed("synthetic frames: \(error)")))
                return
            }
            self.scheduleVideo(fps: request.fps)
            if request.captureAudio { self.scheduleAudio() }
        }
    }

    public func setFrameRate(_ fps: Int) {
        videoQueue.async {
            guard var request = self.request, request.fps != fps else { return }
            request.fps = max(1, fps)
            self.request = request
            self.videoTimer?.cancel()
            self.scheduleVideo(fps: request.fps)
        }
    }

    public func stop() {
        videoQueue.sync {
            cancelTimers()
            request = nil
            videoHandler = nil
        }
        audioQueue.sync { audioHandler = nil }
    }

    private func cancelTimers() {
        videoTimer?.cancel()
        videoTimer = nil
        audioTimer?.cancel()
        audioTimer = nil
    }

    private func scheduleVideo(fps: Int) {
        let t = DispatchSource.makeTimerSource(flags: .strict, queue: videoQueue)
        let interval = 1.0 / Double(max(1, fps))
        t.schedule(deadline: .now() + interval, repeating: interval, leeway: .microseconds(200))
        t.setEventHandler { [weak self] in self?.tickVideo() }
        videoTimer = t
        t.resume()
    }

    private func scheduleAudio() {
        let handler = audioHandler
        audioQueue.sync {
            self.audioHandler = handler
            self.audioStartNs = HostClock.nowNs()
            self.audioFrames = 0
        }
        let t = DispatchSource.makeTimerSource(flags: .strict, queue: audioQueue)
        t.schedule(deadline: .now() + .milliseconds(10), repeating: .milliseconds(10), leeway: .microseconds(500))
        t.setEventHandler { [weak self] in self?.tickAudio() }
        audioTimer = t
        t.resume()
    }

    private func tickVideo() {
        guard let handler = videoHandler, !ring.isEmpty else { return }
        if simulateIdle {
            handler(.idle(captureNs: HostClock.nowNs()))
            return
        }
        let buffer = ring[index % ring.count]
        index += 1
        handler(.frame(CapturedFrame(pixelBuffer: buffer, captureNs: HostClock.nowNs())))
    }

    /// Emits whatever samples are due (a 440 Hz tone), timestamped by sample count from the start.
    private func tickAudio() {
        guard let handler = audioHandler else { return }
        let rate: UInt64 = 48_000
        let due = (HostClock.nowNs() - audioStartNs) * rate / 1_000_000_000
        guard due > audioFrames else { return }
        let count = Int(due - audioFrames)
        var samples = [Float](repeating: 0, count: count * 2)
        for i in 0..<count {
            let t = Double(audioFrames + UInt64(i)) / Double(rate)
            let v = Float(0.2 * sin(2 * Double.pi * 440 * t))
            samples[2 * i] = v
            samples[2 * i + 1] = v
        }
        let ns = audioStartNs + audioFrames * 1_000_000_000 / rate
        audioFrames += UInt64(count)
        handler(CapturedAudio(samples: samples, frameCount: count, channels: 2, sampleRate: Int(rate), captureNs: ns))
    }

    // MARK: Frames

    private func prepareRing(width: Int, height: Int, format: OSType) throws {
        if let key = ringKey, key == (width, height, format), ring.count == ringSize { return }
        ring = []
        ringKey = (width, height, format)
        var transfer: VTPixelTransferSession?
        if format != kCVPixelFormatType_32BGRA {
            VTPixelTransferSessionCreate(allocator: nil, pixelTransferSessionOut: &transfer)
            if let transfer {
                VTSessionSetProperty(transfer, key: kVTPixelTransferPropertyKey_DestinationYCbCrMatrix,
                                     value: kCVImageBufferYCbCrMatrix_ITU_R_709_2)
            }
        }
        defer { if let transfer { VTPixelTransferSessionInvalidate(transfer) } }
        for i in 0..<ringSize {
            let bgra = try Self.makeBuffer(width: width, height: height, format: kCVPixelFormatType_32BGRA)
            Self.draw(into: bgra, phase: Double(i) / Double(ringSize))
            if format == kCVPixelFormatType_32BGRA {
                ring.append(bgra)
            } else {
                guard let transfer else { throw DepthModelError.unsupportedPixelBuffer("no pixel transfer session") }
                let out = try Self.makeBuffer(width: width, height: height, format: format)
                let status = VTPixelTransferSessionTransferImage(transfer, from: bgra, to: out)
                guard status == noErr else { throw DepthModelError.unsupportedPixelBuffer("transfer \(status)") }
                ring.append(out)
            }
        }
    }

    public static func makeBuffer(width: Int, height: Int, format: OSType) throws -> CVPixelBuffer {
        let attrs: [CFString: Any] = [
            kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary,
            kCVPixelBufferMetalCompatibilityKey: true
        ]
        var buffer: CVPixelBuffer?
        let status = CVPixelBufferCreate(kCFAllocatorDefault, width, height, format, attrs as CFDictionary, &buffer)
        guard status == kCVReturnSuccess, let buffer else {
            throw DepthModelError.unsupportedPixelBuffer("create \(width)x\(height) failed: \(status)")
        }
        return buffer
    }

    /// A desktop-like picture: gradient wallpaper, a "window" with scrolling text lines, and a
    /// lit sphere drifting across. `phase` is 0..<1 around the ring.
    public static func draw(into buffer: CVPixelBuffer, phase: Double) {
        CVPixelBufferLockBaseAddress(buffer, [])
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        guard let base = CVPixelBufferGetBaseAddress(buffer) else { return }
        let w = CVPixelBufferGetWidth(buffer), h = CVPixelBufferGetHeight(buffer)
        let space = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        guard let ctx = CGContext(data: base, width: w, height: h, bitsPerComponent: 8,
                                  bytesPerRow: CVPixelBufferGetBytesPerRow(buffer), space: space,
                                  bitmapInfo: CGImageAlphaInfo.premultipliedFirst.rawValue
                                      | CGBitmapInfo.byteOrder32Little.rawValue) else { return }
        let W = CGFloat(w), H = CGFloat(h)
        let colors = [CGColor(srgbRed: 0.10, green: 0.18, blue: 0.40, alpha: 1),
                      CGColor(srgbRed: 0.55, green: 0.30, blue: 0.45, alpha: 1)] as CFArray
        if let gradient = CGGradient(colorsSpace: space, colors: colors, locations: [0, 1]) {
            ctx.drawLinearGradient(gradient, start: .zero, end: CGPoint(x: W, y: H), options: [])
        }
        // window with text-like lines scrolling up
        let win = CGRect(x: W * 0.08, y: H * 0.12, width: W * 0.5, height: H * 0.7)
        ctx.setFillColor(CGColor(srgbRed: 0.97, green: 0.97, blue: 0.96, alpha: 1))
        ctx.fill(win)
        ctx.saveGState()
        ctx.clip(to: win.insetBy(dx: W * 0.01, dy: H * 0.02))
        let lineH = max(4, H / 45)
        let offset = CGFloat(phase) * lineH * 8
        var y = win.minY - lineH * 8 + offset
        var line = 0
        while y < win.maxY {
            let len = (0.35 + 0.6 * Double((line * 37) % 11) / 10) * Double(win.width * 0.9)
            ctx.setFillColor(CGColor(srgbRed: 0.15, green: 0.15, blue: 0.18, alpha: 1))
            var x = win.minX + W * 0.02
            var word = 0
            while Double(x - win.minX) < len {
                let ww = lineH * CGFloat(1 + (line + word * 3) % 5)
                ctx.fill(CGRect(x: x, y: y, width: ww, height: lineH * 0.55))
                x += ww + lineH * 0.5
                word += 1
            }
            y += lineH
            line += 1
        }
        ctx.restoreGState()
        // sphere
        let r = min(W, H) * 0.16
        let cx = W * (0.55 + 0.3 * CGFloat(sin(2 * .pi * phase)))
        let cy = H * (0.5 + 0.25 * CGFloat(cos(2 * .pi * phase)))
        let ball = [CGColor(srgbRed: 1, green: 0.95, blue: 0.8, alpha: 1),
                    CGColor(srgbRed: 0.85, green: 0.35, blue: 0.1, alpha: 1)] as CFArray
        if let gradient = CGGradient(colorsSpace: space, colors: ball, locations: [0, 1]) {
            ctx.saveGState()
            ctx.addEllipse(in: CGRect(x: cx - r, y: cy - r, width: 2 * r, height: 2 * r))
            ctx.clip()
            ctx.drawRadialGradient(gradient, startCenter: CGPoint(x: cx - r * 0.3, y: cy + r * 0.3), startRadius: 0,
                                   endCenter: CGPoint(x: cx, y: cy), endRadius: r, options: [])
            ctx.restoreGState()
        }
    }
}
