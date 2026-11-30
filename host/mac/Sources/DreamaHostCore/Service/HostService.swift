import CoreGraphics
import CoreML
import CoreVideo
import Foundation

/// Host-side behaviour behind the network server: turns stream requests into a running
/// `StreamPipeline`, applies parameter changes, keyframe and bitrate requests, routes input, and
/// keeps the state the menu bar shows. Knows nothing about the wire protocol; a thin bridge
/// connects it to `DreamaServer`.
public final class HostService {
    public enum CaptureChoice: Sendable, Equatable {
        case screen
        /// Moving test content with a pretend display size.
        case synthetic(width: Int, height: Int)
    }

    public enum ModelChoice: Sendable, Equatable {
        case coreML(URL)
        /// Luminance "depth" with an optional fixed inference time (tests, benchmarks).
        case fake(delayMs: Double)
        case none
    }

    public struct Options: Sendable {
        public var capture: CaptureChoice = .screen
        public var model: ModelChoice = .coreML(CoreMLDepthModel.defaultModelURL)
        public var computeUnits: MLComputeUnits = .cpuAndNeuralEngine
        public var requireHardwareEncoder = true
        public var pixelFormat: OSType = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        public var maxPendingDepth = 1
        public init() {}
    }

    public enum ModelState: Equatable, Sendable {
        case notLoaded
        case loading
        case ready(String)
        case missing
        case failed(String)
    }

    /// What the menu shows about the current stream.
    public struct StreamInfo: Equatable, Sendable {
        public var deviceName: String
        public var width: Int
        public var height: Int
        public var fps: Int
        public var videoCodec: VideoCodec
        public var depthRequested: Bool
        public var aligned: Bool
    }

    /// A pairing request waiting for the PIN to be entered on the headset. The PIN is only for
    /// the on-screen prompt: never log it.
    public struct PairingPrompt: Equatable, Sendable {
        public var deviceName: String
        public var pin: String
        public var expiresAt: Date
    }

    /// Whether the user has opened pairing on this Mac (「配对新头显…」) and until when.
    public struct PairingWindow: Equatable, Sendable {
        public var isOpen: Bool
        /// nil while open without a deadline (the test bench).
        public var closesAt: Date?
        public static let closed = PairingWindow(isOpen: false, closesAt: nil)
        public init(isOpen: Bool, closesAt: Date?) {
            self.isOpen = isOpen
            self.closesAt = closesAt
        }
    }

    public let options: Options
    public let videoCodecs: [VideoCodec]
    public let audioCodecs: [AudioCodec]
    public var hostCaps: UInt32 { HostCapabilities.compute(videoCodecs: videoCodecs, audioCodecs: audioCodecs) }

    /// UI refresh hook; called on an arbitrary queue.
    public var onChange: (() -> Void)?
    /// STATUS to send (at least once a second while streaming, and on changes).
    public var onStatus: ((HostStatusInfo) -> Void)?
    /// The service wants the stream of this generation ended (capture or encoder failure).
    public var onStopRequest: ((StreamStopReason, UInt64) -> Void)?

    private let lock = NSLock()
    private let injector: InputInjector
    private var model: DepthModel?
    private var modelStateValue: ModelState = .notLoaded
    private var pipeline: StreamPipeline?
    /// The server's generation of the running pipeline's stream.
    private var pipelineGeneration: UInt64?
    private var source: CaptureSource?
    private var streamInfoValue: StreamInfo?
    private var wantsInput = false
    private var mediaPaused = false
    private var depthPausedByClient = false
    private var audioMuted = false
    private var pairing: PairingPrompt?
    private var pairingWindowValue = PairingWindow.closed
    private var displayOverrideValue: CGDirectDisplayID?
    private var lastTrusted = false
    private var timer: DispatchSourceTimer?
    private let timerQueue = DispatchQueue(label: "dev.dreama.service.timer")
    private let startQueue = DispatchQueue(label: "dev.dreama.service.start", qos: .userInitiated)

    public init(options: Options = Options(), injector: InputInjector? = nil) {
        self.options = options
        self.injector = injector ?? CGEventInjector()
        self.videoCodecs = VideoEncoder.availableCodecs(requireHardware: options.requireHardwareEncoder)
        self.audioCodecs = AudioEncoder.availableCodecs()
        lastTrusted = AccessibilityPermission.isTrusted
        let t = DispatchSource.makeTimerSource(queue: timerQueue)
        t.schedule(deadline: .now() + 1, repeating: 1)
        t.setEventHandler { [weak self] in self?.tick() }
        t.resume()
        timer = t
        DreamaLog.info("host service: video \(videoCodecs.map(\.description)), audio \(audioCodecs.map(\.description))",
                       category: "service")
    }

    deinit { timer?.cancel() }

    // MARK: Model

    public var modelState: ModelState { lock.withLock { modelStateValue } }

    /// Loads the depth model in the background (compiles on first use). A stream that is already
    /// running gets depth as soon as the model is ready.
    public func loadModel() {
        lock.lock()
        guard modelStateValue == .notLoaded || { if case .failed = modelStateValue { return true }; return modelStateValue == .missing }() else {
            lock.unlock()
            return
        }
        modelStateValue = .loading
        lock.unlock()
        onChange?()
        let choice = options.model
        let units = options.computeUnits
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let result: (DepthModel?, ModelState)
            switch choice {
            case .none:
                result = (nil, .missing)
            case .fake(let delayMs):
                let fake = FakeDepthModel(delay: delayMs / 1000)
                result = (fake, .ready(fake.name))
            case .coreML(let url):
                if !FileManager.default.fileExists(atPath: url.path) {
                    DreamaLog.warning("depth model not installed (run scripts/fetch-model.sh)", category: "model")
                    result = (nil, .missing)
                } else {
                    do {
                        let m = try CoreMLDepthModel(url: url, computeUnits: units)
                        DreamaLog.info("depth model ready: \(m.name) \(m.inputSize.width)x\(m.inputSize.height), "
                                       + "\(m.inputKind.rawValue) input, load \(String(format: "%.1f", m.loadSeconds)) s",
                                       category: "model")
                        result = (m, .ready(m.name))
                    } catch {
                        DreamaLog.error("depth model failed to load: \(error)", category: "model")
                        result = (nil, .failed("\(error)"))
                    }
                }
            }
            guard let self else { return }
            let pipeline: StreamPipeline? = self.lock.withLock {
                self.model = result.0
                self.modelStateValue = result.1
                return self.pipeline
            }
            if let m = result.0, let pipeline { pipeline.setModel(m) }
            self.onChange?()
            self.publishStatus()
        }
    }

    public var modelAvailable: Bool { lock.withLock { model != nil } }

    // MARK: Display

    public var displayOverride: CGDirectDisplayID? {
        get { lock.withLock { displayOverrideValue } }
        set {
            lock.withLock { displayOverrideValue = newValue }
            onChange?()
        }
    }

    /// The display a request streams: the request's display if online, else the menu's choice,
    /// else the main display.
    public func resolveDisplay(_ requested: UInt32) -> CGDirectDisplayID {
        if case .synthetic = options.capture { return requested == 0 ? CGMainDisplayID() : requested }
        if requested != 0, DisplayCatalog.online().contains(where: { $0.id == requested }) { return requested }
        return DisplayCatalog.resolve(displayOverride)
    }

    private func displaySize(_ id: CGDirectDisplayID) -> (width: Int, height: Int) {
        if case .synthetic(let w, let h) = options.capture { return (w, h) }
        return DisplayCatalog.pixelSize(of: id)
    }

    // MARK: Stream lifecycle

    public var streamInfo: StreamInfo? { lock.withLock { streamInfoValue } }
    public var isStreaming: Bool { lock.withLock { pipeline != nil } }

    /// Decides the stream setup, builds and starts the pipeline, and answers. Replaces a running
    /// stream (the server has already told the old headset). `generation` is the server's id of this
    /// stream: `stopStream(generation:)` with an older one leaves this stream running.
    public func startStream(_ request: StreamStartRequest, generation: UInt64 = 0, deviceName: String, sink: MediaSink,
                            respond: @escaping (Result<StreamSetupInfo, StreamStartFailure>) -> Void) {
        startQueue.async { [weak self] in
            guard let self else { return }
            respond(self.startStreamNow(request, generation: generation, deviceName: deviceName, sink: sink))
        }
    }

    func startStreamNow(_ request: StreamStartRequest, generation: UInt64 = 0, deviceName: String,
                        sink: MediaSink) -> Result<StreamSetupInfo, StreamStartFailure> {
        stopStream()
        guard request.maxWidth >= 16, request.maxHeight >= 16, request.fps > 0 else {
            return .failure(.invalidRequest("size or fps"))
        }
        if case .screen = options.capture, !ScreenCapturePermission.preflight() {
            return .failure(.screenCaptureNotPermitted)
        }
        let codecs = videoCodecs.filter { request.videoCodecs & $0.capabilityBit != 0 }
        guard !codecs.isEmpty else { return .failure(.noCommonVideoCodec) }
        let audio = audioCodecs.first { request.audioCodecs & $0.requestBit != 0 }

        let displayID = resolveDisplay(request.displayId)
        let display = displaySize(displayID)
        let size = StreamGeometry.fit(displayWidth: display.width, displayHeight: display.height,
                                      maxWidth: request.maxWidth, maxHeight: request.maxHeight)
        let fps = min(max(1, request.fps), 120)
        let bitrate = InitialBitrate.kbps(width: size.width, height: size.height, fps: fps, maxKbps: request.maxBitrateKbps)

        let modelInstalled: Bool = {
            switch options.model {
            case .none: return false
            case .fake: return true
            case .coreML(let url): return FileManager.default.fileExists(atPath: url.path)
            }
        }()
        var depth: DepthSettings?
        if request.wantsDepth, modelInstalled, request.depthWidth > 0, request.depthHeight > 0,
           request.depthWidth <= 2048, request.depthHeight <= 2048 {
            depth = DepthSettings(width: request.depthWidth, height: request.depthHeight, fps: request.depthFps,
                                  codec: DepthCodec(rawValue: request.depthCodec) ?? .deflateUp,
                                  // aligned mode: a frame queued behind a running inference would wait
                                  // about 2 × the inference time, past the hold timeout, and its video
                                  // would go without it; only start depth when the model is idle
                                  maxPending: request.aligned ? 0 : options.maxPendingDepth)
        }
        let config = StreamConfiguration(displayID: displayID, width: size.width, height: size.height, fps: fps,
                                         pixelFormat: options.pixelFormat, videoCodecs: codecs, bitrateKbps: bitrate,
                                         requireHardwareEncoder: options.requireHardwareEncoder, depth: depth,
                                         aligned: request.aligned, audioCodec: audio)
        let source: CaptureSource
        switch options.capture {
        case .screen: source = ScreenCaptureSource()
        case .synthetic(let w, let h): source = SyntheticCaptureSource(displayWidth: w, displayHeight: h)
        }
        let pipeline: StreamPipeline
        do {
            pipeline = try StreamPipeline(configuration: config, source: source, model: lock.withLock { model }, sink: sink)
        } catch {
            return .failure(.encoderUnavailable("\(error)"))
        }
        pipeline.onFailure = { [weak self] failure in
            guard let self else { return }
            let reason: StreamStopReason
            switch failure {
            case .capture: reason = .captureFailed
            case .encoder: reason = .encoderFailed
            }
            self.stopStream(generation: generation)
            self.onStopRequest?(reason, generation)
        }
        let info = StreamInfo(deviceName: deviceName, width: size.width, height: size.height, fps: fps,
                              videoCodec: pipeline.videoCodec, depthRequested: depth != nil, aligned: request.aligned)
        lock.withLock {
            self.pipeline = pipeline
            self.pipelineGeneration = generation
            self.source = source
            self.streamInfoValue = info
            self.wantsInput = request.wantsInput
            self.mediaPaused = false
            self.depthPausedByClient = false
            self.audioMuted = false
        }
        injector.setDisplay(displayID)
        pipeline.start()
        if model == nil, depth != nil { loadModel() }
        DreamaLog.info("stream started: \(size.width)x\(size.height)@\(fps) \(pipeline.videoCodec) \(bitrate) kbps, "
                       + "depth \(depth.map { "\($0.width)x\($0.height)" } ?? "off"), "
                       + "audio \(audio?.description ?? "off"), aligned \(request.aligned)", category: "service")
        onChange?()
        publishStatus()

        let encoder = pipeline.audioEncoder
        return .success(StreamSetupInfo(
            videoCodec: pipeline.videoCodec.rawValue, audioCodec: audio?.rawValue ?? 0,
            width: size.width, height: size.height, fps: fps, initialBitrateKbps: bitrate,
            displayWidth: display.width, displayHeight: display.height,
            audioSampleRate: encoder?.sampleRate ?? 48_000, audioChannels: encoder?.channels ?? 2,
            audioFrameSamples: encoder?.frameSamples ?? 0,
            depthWidth: depth?.width ?? 0, depthHeight: depth?.height ?? 0, depthFps: depth?.fps ?? 0,
            depthKind: DepthKind.rawRelative.rawValue, depthCodec: depth?.codec.rawValue ?? 0,
            audioConfig: encoder?.decoderConfig ?? Data()))
    }

    /// Stops the current stream (server reported it stopped, or the service ended it), releases
    /// held input. With a `generation`, only the stream of that generation: a stale stop (for a
    /// stream that a newer one has already replaced) is a no-op.
    public func stopStream(generation: UInt64? = nil) {
        let pipeline: StreamPipeline? = lock.withLock {
            if let generation, generation != pipelineGeneration { return nil }
            defer {
                self.pipeline = nil
                self.pipelineGeneration = nil
                self.source = nil
                self.streamInfoValue = nil
                self.wantsInput = false
            }
            return self.pipeline
        }
        guard let pipeline else {
            if let generation { DreamaLog.debug("stop of stream \(generation) ignored: not running", category: "service") }
            return
        }
        // lift held keys and buttons first: stopping the pipeline can take a while
        injector.releaseAll()
        pipeline.onFailure = nil
        pipeline.stop()
        DreamaLog.info("stream stopped", category: "service")
        onChange?()
    }

    /// Media heartbeat lost / regained.
    public func setMediaPaused(_ paused: Bool) {
        let pipeline: StreamPipeline? = lock.withLock {
            mediaPaused = paused
            return self.pipeline
        }
        pipeline?.setPaused(paused)
        if paused { injector.releaseAll() }
        onChange?()
    }

    public func applyParams(_ params: StreamParamsUpdate) {
        let pipeline: StreamPipeline? = lock.withLock {
            depthPausedByClient = params.depthPaused
            audioMuted = params.audioMuted
            return self.pipeline
        }
        guard let pipeline else { return }
        if params.fps > 0 { pipeline.setFrameRate(params.fps) }
        if params.depthFps > 0 { pipeline.setDepthFps(params.depthFps) }
        if params.maxBitrateKbps > 0, pipeline.currentBitrateKbps > params.maxBitrateKbps {
            pipeline.setBitrate(kbps: max(2_000, params.maxBitrateKbps))
        }
        pipeline.setDepthPaused(params.depthPaused)
        publishStatus()
    }

    public func keyframeRequested() { lock.withLock { pipeline }?.requestKeyframe() }

    public func setTargetBitrate(_ kbps: UInt32) { lock.withLock { pipeline }?.setBitrate(kbps: kbps) }

    /// Input from the headset: only while streaming to a client that asked to send input, and
    /// only with Accessibility permission (the injector drops it otherwise).
    public func handleInput(_ event: InputEvent) {
        guard lock.withLock({ pipeline != nil && wantsInput && !mediaPaused }) else { return }
        injector.handle(event)
    }

    /// Disconnect of the streaming client: lift everything held.
    public func releaseInput() { injector.releaseAll() }

    public func pipelineSnapshot() -> PipelineStats? { lock.withLock { pipeline }?.snapshot() }

    // MARK: Pairing UI

    public var pairingPrompt: PairingPrompt? { lock.withLock { pairing } }

    public func pairingRequested(deviceName: String, pin: String, expiresAt: Date) {
        lock.withLock { pairing = PairingPrompt(deviceName: deviceName, pin: pin, expiresAt: expiresAt) }
        DreamaLog.info("pairing requested by \(deviceName)", category: "pairing")
        onChange?()
    }

    public func pairingEnded() {
        lock.withLock { pairing = nil }
        onChange?()
    }

    public var pairingWindow: PairingWindow { lock.withLock { pairingWindowValue } }

    /// The server opened or closed pairing (user action, expiry, or a successful pairing).
    public func pairingWindowChanged(_ window: PairingWindow) {
        lock.withLock { pairingWindowValue = window }
        DreamaLog.info("pairing \(window.isOpen ? "open" : "closed")", category: "pairing")
        onChange?()
    }

    /// Time left as "m:ss" (rounded up, so the display reaches 0:00 only at the deadline).
    public static func timeLeft(until deadline: Date, now: Date = Date()) -> String {
        let seconds = max(0, Int(deadline.timeIntervalSince(now).rounded(.up)))
        return String(format: "%d:%02d", seconds / 60, seconds % 60)
    }

    // MARK: Status

    public func statusInfo() -> HostStatusInfo {
        let (pipeline, hasModel) = lock.withLock { (self.pipeline, self.model != nil) }
        let s = pipeline?.snapshot()
        var flags: UInt16 = 0
        if case .synthetic = options.capture { flags |= HostStatusInfo.screenRecording }
        else if ScreenCapturePermission.preflight() { flags |= HostStatusInfo.screenRecording }
        if AccessibilityPermission.isTrusted { flags |= HostStatusInfo.accessibility }
        if hasModel { flags |= HostStatusInfo.depthModel }
        if s?.depthPaused == true { flags |= HostStatusInfo.depthPaused }
        if s?.screenStatic == true { flags |= HostStatusInfo.screenStatic }
        return HostStatusInfo(flags: flags, bitrateKbps: s?.bitrateKbps ?? 0,
                              fps10: HostStatusInfo.tenths(s?.encodedFps), depthFps10: HostStatusInfo.tenths(s?.depthFps),
                              encodeMs10: HostStatusInfo.tenths(s?.encodeMsMedian),
                              depthMs10: HostStatusInfo.tenths(s?.depthLatencyMsMedian))
    }

    private func publishStatus() {
        guard isStreaming else { return }
        onStatus?(statusInfo())
    }

    private func tick() {
        let trusted = AccessibilityPermission.isTrusted
        let changed: Bool = lock.withLock {
            defer { lastTrusted = trusted }
            return trusted != lastTrusted
        }
        if changed {
            DreamaLog.info("accessibility permission \(trusted ? "granted" : "not granted")", category: "service")
            onChange?()
        }
        if let prompt = pairingPrompt, prompt.expiresAt < Date() { pairingEnded() }
        // The countdown in the menu and the waiting panel.
        if pairingWindow.closesAt != nil, !changed { onChange?() }
        publishStatus()
    }
}
