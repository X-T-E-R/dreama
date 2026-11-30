import CoreGraphics
import CoreML
import CoreVideo
import DreamaHostCore
import Foundation

// dreama-host-bench: the Mac host pipeline without UI.
//
//   pipeline  capture → skip → depth → encode → align → a recording sink, in-process (no network)
//   model     depth model latency on the Neural Engine
//   scaler    capture-frame → model-input scaling, VTPixelTransferSession vs vImage
//   serve     the full host with the network server (pairing PIN to --pin-file; test use only)
//
// Uses real ScreenCaptureKit only if Screen Recording is already granted to this process
// (CGPreflightScreenCaptureAccess); otherwise synthetic content. Never asks for permission.

setvbuf(stdout, nil, _IOLBF, 0)

struct BenchError: Error, CustomStringConvertible {
    let description: String
    init(_ d: String) { description = d }
}

let usage = """
usage: dreama-host-bench pipeline [--capture auto|screen|synthetic] [--display-size WxH] [--width W] [--height H]
                                  [--fps N] [--duration S] [--codec hevc|h264] [--no-depth] [--aligned]
                                  [--depth-size WxH] [--depth-fps N] [--model PATH | --fake-model MS]
                                  [--format 420v|bgra] [--no-audio] [--software] [--json PATH]
       dreama-host-bench model [--model PATH] [--units ane|all|gpu|cpu] [--iterations N] [--json PATH]
       dreama-host-bench scaler [--width W] [--height H] [--iterations N] [--json PATH]
       dreama-host-bench serve [--port N] [--state-dir DIR] [--pin-file PATH] [--capture …] [--display-size WxH]
                               [--model PATH | --fake-model MS] [--duration S] [--no-mdns] [--loss PCT]
                               [--software]
"""

final class Args {
    var items: [String]
    init(_ a: [String]) { items = a }
    func flag(_ name: String) -> Bool {
        guard let i = items.firstIndex(of: name) else { return false }
        items.remove(at: i)
        return true
    }
    func value(_ name: String) throws -> String? {
        guard let i = items.firstIndex(of: name) else { return nil }
        guard i + 1 < items.count else { throw BenchError("\(name) needs a value") }
        let v = items[i + 1]
        items.removeSubrange(i...(i + 1))
        return v
    }
    func int(_ name: String, _ def: Int) throws -> Int {
        guard let s = try value(name) else { return def }
        guard let v = Int(s) else { throw BenchError("\(name) needs a number") }
        return v
    }
    func double(_ name: String, _ def: Double) throws -> Double {
        guard let s = try value(name) else { return def }
        guard let v = Double(s) else { throw BenchError("\(name) needs a number") }
        return v
    }
    func size(_ name: String, _ def: (Int, Int)) throws -> (Int, Int) {
        guard let s = try value(name) else { return def }
        let p = s.lowercased().split(separator: "x").compactMap { Int($0) }
        guard p.count == 2, p[0] > 0, p[1] > 0 else { throw BenchError("\(name) must be WxH") }
        return (p[0], p[1])
    }
    func finish() throws {
        if !items.isEmpty { throw BenchError("unknown arguments: \(items.joined(separator: " "))\n\(usage)") }
    }
}

func percentile(_ values: [Double], _ p: Double) -> Double? {
    guard !values.isEmpty else { return nil }
    let s = values.sorted()
    return s[min(s.count - 1, max(0, Int((Double(s.count - 1) * p).rounded())))]
}

func summary(_ values: [Double]) -> [String: Any] {
    var d: [String: Any] = ["count": values.count]
    if let v = percentile(values, 0.5) { d["median"] = (v * 100).rounded() / 100 }
    if let v = percentile(values, 0.95) { d["p95"] = (v * 100).rounded() / 100 }
    if let v = values.max() { d["max"] = (v * 100).rounded() / 100 }
    return d
}

func fmt(_ d: [String: Any]) -> String {
    let m = d["median"].map { "\($0)" } ?? "-"
    let p = d["p95"].map { "\($0)" } ?? "-"
    return "median \(m) ms, p95 \(p) ms (n=\(d["count"] ?? 0))"
}

func writeJSON(_ object: [String: Any], to path: String?) throws {
    guard let path else { return }
    let data = try JSONSerialization.data(withJSONObject: object, options: [.prettyPrinted, .sortedKeys])
    try data.write(to: URL(fileURLWithPath: path))
    print("wrote \(path)")
}

func uptimeLoad() -> String {
    var loads = [Double](repeating: 0, count: 3)
    guard getloadavg(&loads, 3) == 3 else { return "?" }
    return loads.map { String(format: "%.2f", $0) }.joined(separator: " ")
}

func parseModel(_ args: Args) throws -> HostService.ModelChoice {
    if let ms = try args.value("--fake-model") {
        guard let v = Double(ms) else { throw BenchError("--fake-model needs milliseconds") }
        return .fake(delayMs: v)
    }
    if let path = try args.value("--model") { return .coreML(URL(fileURLWithPath: path)) }
    return .coreML(CoreMLDepthModel.defaultModelURL)
}

func parseCapture(_ args: Args) throws -> (HostService.CaptureChoice, String) {
    let mode = try args.value("--capture") ?? "auto"
    let display = try args.size("--display-size", (2560, 1440))
    switch mode {
    case "screen":
        guard ScreenCapturePermission.preflight() else {
            throw BenchError("Screen Recording is not granted to this process (not requesting it)")
        }
        return (.screen, "screencapturekit")
    case "synthetic":
        return (.synthetic(width: display.0, height: display.1), "synthetic")
    case "auto":
        return ScreenCapturePermission.preflight() ? (.screen, "screencapturekit")
                                                   : (.synthetic(width: display.0, height: display.1), "synthetic")
    default:
        throw BenchError("--capture must be auto, screen or synthetic")
    }
}

// MARK: pipeline

/// Records what the pipeline hands to the network layer.
final class RecordingSink: MediaSink {
    struct Video { let frameId: UInt32; let captureNs: UInt64; let encodedNs: UInt64; let sinkNs: UInt64
                   let bytes: Int; let keyframe: Bool; let hasDepth: Bool }
    struct Depth { let frameId: UInt32; let hostDelayUs: UInt32; let modelNs: UInt64; let sinkNs: UInt64; let bytes: Int }
    private let lock = NSLock()
    private(set) var video: [Video] = []
    private(set) var depth: [Depth] = []
    private(set) var audioPackets = 0
    private(set) var audioBytes = 0
    private(set) var order: [(isDepth: Bool, frameId: UInt32)] = []
    var sendBacklogNs: UInt64 { 0 }

    func submitVideo(_ f: EncodedVideoFrame) {
        let now = HostClock.nowNs()
        lock.withLock {
            video.append(Video(frameId: f.frameId, captureNs: f.captureNs, encodedNs: f.encodedNs, sinkNs: now,
                               bytes: f.data.count, keyframe: f.isKeyframe, hasDepth: f.hasDepth))
            order.append((false, f.frameId))
        }
    }

    func submitDepth(_ d: DepthFrameOutput) {
        let now = HostClock.nowNs()
        lock.withLock {
            depth.append(Depth(frameId: d.frameId, hostDelayUs: d.hostDelayUs, modelNs: d.modelNs, sinkNs: now,
                               bytes: d.payload.count))
            order.append((true, d.frameId))
        }
    }

    func submitAudio(_ a: AudioPacketOutput) {
        lock.withLock {
            audioPackets += 1
            audioBytes += a.data.count
        }
    }

    func snapshot() -> ([Video], [Depth], Int, Int, [(isDepth: Bool, frameId: UInt32)]) {
        lock.withLock { (video, depth, audioPackets, audioBytes, order) }
    }
}

func runPipeline(_ args: Args) throws {
    let (capture, captureLabel) = try parseCapture(args)
    var options = HostService.Options()
    options.capture = capture
    options.model = try parseModel(args)
    options.requireHardwareEncoder = !args.flag("--software")
    let format = try args.value("--format") ?? "420v"
    switch format {
    case "420v": options.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
    case "bgra": options.pixelFormat = kCVPixelFormatType_32BGRA
    default: throw BenchError("--format must be 420v or bgra")
    }
    var request = StreamStartRequest()
    request.maxWidth = try args.int("--width", 1920)
    request.maxHeight = try args.int("--height", 1080)
    request.fps = try args.int("--fps", 60)
    switch try args.value("--codec") ?? "hevc" {
    case "hevc": request.videoCodecs = 0b01
    case "h264": request.videoCodecs = 0b10
    case "any": request.videoCodecs = 0b11
    default: throw BenchError("--codec must be hevc, h264 or any")
    }
    let depthSize = try args.size("--depth-size", (512, 288))
    request.depthWidth = depthSize.0
    request.depthHeight = depthSize.1
    request.depthFps = try args.int("--depth-fps", 0)
    var flags: UInt8 = 0b0010
    if !args.flag("--no-depth") { flags |= 0b0001 }
    if args.flag("--aligned") { flags |= 0b1000 }
    request.flags = flags
    if args.flag("--no-audio") { request.audioCodecs = 0 }
    request.maxBitrateKbps = UInt32(try args.int("--max-bitrate", 50_000))
    let duration = try args.double("--duration", 10)
    let json = try args.value("--json")
    try args.finish()

    let loadBefore = uptimeLoad()
    let service = HostService(options: options, injector: NullInjector())
    if request.wantsDepth {
        service.loadModel()
        let deadline = Date().addingTimeInterval(120)
        while Date() < deadline {
            if case .loading = service.modelState { Thread.sleep(forTimeInterval: 0.05); continue }
            if case .notLoaded = service.modelState { Thread.sleep(forTimeInterval: 0.05); continue }
            break
        }
        print("depth model: \(service.modelState)")
    }
    let sink = RecordingSink()
    let started = DispatchSemaphore(value: 0)
    var setupResult: Result<StreamSetupInfo, StreamStartFailure>?
    service.startStream(request, deviceName: "bench", sink: sink) { result in
        setupResult = result
        started.signal()
    }
    started.wait()
    let setup: StreamSetupInfo
    switch setupResult! {
    case .success(let s): setup = s
    case .failure(let e): throw BenchError("start failed: \(e)")
    }
    print("capture: \(captureLabel); stream \(setup.width)x\(setup.height)@\(setup.fps) "
          + "\(VideoCodec(rawValue: setup.videoCodec).map(\.description) ?? "?") \(setup.initialBitrateKbps) kbps; "
          + "depth \(setup.depthWidth)x\(setup.depthHeight); audio codec \(setup.audioCodec); "
          + "aligned \(request.aligned); format \(format)")
    // warm-up excluded from the numbers
    let warmup = min(2.0, duration / 4)
    Thread.sleep(forTimeInterval: warmup)
    let t0 = HostClock.nowNs()
    Thread.sleep(forTimeInterval: duration)
    let t1 = HostClock.nowNs()
    let stats = service.pipelineSnapshot()
    service.stopStream()
    let loadAfter = uptimeLoad()

    let (allVideo, allDepth, audioPackets, audioBytes, order) = sink.snapshot()
    let video = allVideo.filter { $0.captureNs >= t0 && $0.captureNs < t1 }
    let depth = allDepth.filter { d in video.contains { $0.frameId == d.frameId } }
    let seconds = Double(t1 - t0) / 1e9
    func ms(_ a: UInt64, _ b: UInt64) -> Double { Double(Int64(bitPattern: a &- b)) / 1e6 }
    let encode = video.map { ms($0.encodedNs, $0.captureNs) }
    let send = video.map { ms($0.sinkNs, $0.captureNs) }
    let depthLatency = depth.map { Double($0.hostDelayUs) / 1000 }
    let model = depth.map { Double($0.modelNs) / 1e6 }
    let videoKbps = Double(video.reduce(0) { $0 + $1.bytes }) * 8 / seconds / 1000
    let depthKbps = Double(depth.reduce(0) { $0 + $1.bytes }) * 8 / seconds / 1000
    let videoIds = Dictionary(allVideo.map { ($0.frameId, $0.hasDepth) }, uniquingKeysWith: { a, _ in a })
    let orphanDepth = allDepth.filter { videoIds[$0.frameId] != true }.count
    let promised = allVideo.filter(\.hasDepth).count
    // aligned mode: depth must precede its video
    var seen = Set<UInt32>()
    var depthAfterVideo = 0
    for item in order {
        if item.isDepth { if seen.contains(item.frameId) { depthAfterVideo += 1 } } else { seen.insert(item.frameId) }
    }
    var ids = allVideo.map(\.frameId)
    let outOfOrder = zip(ids, ids.dropFirst()).filter { $0 >= $1 }.count
    ids.removeAll()

    let result: [String: Any] = [
        "capture": captureLabel,
        "format": format,
        "width": setup.width, "height": setup.height, "fps": setup.fps,
        "codec": VideoCodec(rawValue: setup.videoCodec).map(\.description) ?? "?",
        "aligned": request.aligned,
        "depthEnabled": setup.depthWidth > 0,
        "depthModel": "\(service.modelState)",
        "durationSeconds": (seconds * 10).rounded() / 10,
        "videoFrames": video.count,
        "videoFps": (Double(video.count) / seconds * 10).rounded() / 10,
        "depthFrames": depth.count,
        "depthFps": (Double(depth.count) / seconds * 10).rounded() / 10,
        "captureToEncodedMs": summary(encode),
        "captureToSendMs": summary(send),
        "depthLatencyMs": summary(depthLatency),
        "depthModelMs": summary(model),
        "videoKbps": videoKbps.rounded(),
        "depthKbps": depthKbps.rounded(),
        "audioPackets": audioPackets,
        "audioKbps": (Double(audioBytes) * 8 / (Double(t1 - t0) / 1e9 + warmup) / 1000).rounded(),
        "keyframes": allVideo.filter(\.keyframe).count,
        "sourceDrops": stats?.sourceDrops ?? 0,
        "alignedTimeouts": stats?.alignedTimeouts ?? 0,
        "depthPromised": promised,
        "depthDelivered": allDepth.count,
        "orphanDepth": orphanDepth,
        "depthAfterVideo": depthAfterVideo,
        "videoOutOfOrder": outOfOrder,
        "hardwareEncoder": stats?.hardwareEncoder ?? false,
        "lowLatencyRateControl": stats?.lowLatencyRateControl ?? false,
        "loadBefore": loadBefore,
        "loadAfter": loadAfter
    ]
    print("video \(video.count) frames (\(result["videoFps"]!) fps), \(Int(videoKbps)) kbps, keyframes \(result["keyframes"]!), "
          + "source drops \(result["sourceDrops"]!)")
    print("capture→encoded  \(fmt(summary(encode)))")
    print("capture→send     \(fmt(summary(send)))")
    print("depth latency    \(fmt(summary(depthLatency)))  (\(depth.count) frames, \(result["depthFps"]!) fps)")
    print("depth model      \(fmt(summary(model)))")
    print("depth promised \(promised), delivered \(allDepth.count), orphans \(orphanDepth), "
          + "depth after its video \(depthAfterVideo), aligned timeouts \(result["alignedTimeouts"]!)")
    print("audio \(audioPackets) packets; load \(loadBefore) → \(loadAfter)")
    try writeJSON(result, to: json)
}

final class NullInjector: InputInjector {
    func handle(_ event: InputEvent) {}
    func releaseAll() {}
    func setDisplay(_ id: CGDirectDisplayID) {}
}

// MARK: model

func runModel(_ args: Args) throws {
    let url = try args.value("--model").map { URL(fileURLWithPath: $0) } ?? CoreMLDepthModel.defaultModelURL
    let units: MLComputeUnits
    switch try args.value("--units") ?? "ane" {
    case "ane": units = .cpuAndNeuralEngine
    case "all": units = .all
    case "gpu": units = .cpuAndGPU
    case "cpu": units = .cpuOnly
    default: throw BenchError("--units must be ane, all, gpu or cpu")
    }
    let iterations = try args.int("--iterations", 200)
    let json = try args.value("--json")
    try args.finish()
    guard FileManager.default.fileExists(atPath: url.path) else {
        throw BenchError("model not found (run scripts/fetch-model.sh)")
    }
    let loadBefore = uptimeLoad()
    let model = try CoreMLDepthModel(url: url, computeUnits: units)
    let input = try CoreMLDepthModel.makeBGRABuffer(width: model.inputSize.width, height: model.inputSize.height)
    SyntheticCaptureSource.draw(into: input, phase: 0.3)
    for _ in 0..<10 { _ = try model.predict(input) }
    var times: [Double] = []
    var map: DepthMap?
    for _ in 0..<iterations {
        let t0 = HostClock.nowNs()
        map = try model.predict(input)
        times.append(Double(HostClock.nowNs() - t0) / 1e6)
    }
    let encoder = try DepthFrameEncoder(width: 512, height: 288, codec: .deflateUp)
    var encodeTimes: [Double] = []
    var sizes: [Double] = []
    for _ in 0..<50 {
        let t0 = HostClock.nowNs()
        let out = try encoder.encode(map!, modelNs: 0)
        encodeTimes.append(Double(HostClock.nowNs() - t0) / 1e6)
        sizes.append(Double(out.payload.count))
    }
    // where the encode time goes
    var steps: [String: [Double]] = [:]
    let deflater = try ZlibRawDeflater(level: 6)
    for _ in 0..<30 {
        var t = HostClock.nowNs()
        func lap(_ name: String) {
            let now = HostClock.nowNs()
            steps[name, default: []].append(Double(now - t) / 1e6)
            t = now
        }
        let values = Resampler.resize(map!, width: 512, height: 288); lap("resize")
        let (lo, hi) = Quantiser.bounds(of: values); lap("bounds")
        let q = Quantiser.quantise(values, lo: lo, hi: hi); lap("quantise")
        _ = try DepthPayloadCodec.encode(q, width: 512, height: 288, codec: .deflateUp, deflater: deflater); lap("deflateUp")
    }
    // deflater choices on the same frame
    let values = Resampler.resize(map!, width: 512, height: 288)
    let (lo, hi) = Quantiser.bounds(of: values)
    let q = Quantiser.quantise(values, lo: lo, hi: hi)
    let filtered = UpPredictor.filter(q, width: 512, height: 288)
    let deflaters: [RawDeflater] = [try ZlibRawDeflater(level: 1), try ZlibRawDeflater(level: 3),
                                    try ZlibRawDeflater(level: 6), AppleRawDeflater()]
    for d in deflaters {
        var times: [Double] = []
        var size = 0
        for _ in 0..<30 {
            let t0 = HostClock.nowNs()
            size = try d.compress(filtered).count
            times.append(Double(HostClock.nowNs() - t0) / 1e6)
        }
        steps["deflate \(d.label) (\(size) B)"] = times
    }
    for (name, v) in steps.sorted(by: { $0.key < $1.key }) { print("  \(name): \(fmt(summary(v)))") }
    let result: [String: Any] = [
        "model": model.name, "input": "\(model.inputSize.width)x\(model.inputSize.height)",
        "inputKind": model.inputKind.rawValue, "loadSeconds": (model.loadSeconds * 100).rounded() / 100,
        "predictMs": summary(times), "encode512x288Ms": summary(encodeTimes),
        "payloadBytesMedian": percentile(sizes, 0.5) ?? 0,
        "loadBefore": loadBefore, "loadAfter": uptimeLoad()
    ]
    print("model \(model.name) \(model.inputSize.width)x\(model.inputSize.height) (\(model.inputKind.rawValue) input), "
          + "load \(String(format: "%.2f", model.loadSeconds)) s")
    print("predict  \(fmt(summary(times)))")
    print("quantise+DEFLATE_UP 512x288  \(fmt(summary(encodeTimes))), payload \(Int(percentile(sizes, 0.5) ?? 0)) B")
    try writeJSON(result, to: json)
}

// MARK: scaler

func runScaler(_ args: Args) throws {
    let width = try args.int("--width", 1920)
    let height = try args.int("--height", 1080)
    let iterations = try args.int("--iterations", 300)
    let json = try args.value("--json")
    try args.finish()
    var result: [String: Any] = ["source": "\(width)x\(height)", "target": "518x294"]
    let formats: [(String, OSType)] = [("420v", kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange), ("bgra", kCVPixelFormatType_32BGRA)]
    for (name, format) in formats {
        let source = try SyntheticCaptureSource.makeBuffer(width: width, height: height, format: format)
        for backend in [FrameScaler.Backend.pixelTransfer, .vImage] {
            if backend == .vImage && format != kCVPixelFormatType_32BGRA { continue }
            let scaler = try FrameScaler(width: 518, height: 294, backend: backend)
            for _ in 0..<10 { _ = try scaler.scale(source) }
            var times: [Double] = []
            for _ in 0..<iterations {
                let t0 = HostClock.nowNs()
                _ = try scaler.scale(source)
                times.append(Double(HostClock.nowNs() - t0) / 1e6)
            }
            result["\(name)-\(backend.rawValue)"] = summary(times)
            print("\(name) → BGRA 518x294 via \(backend.rawValue): \(fmt(summary(times)))")
        }
    }
    try writeJSON(result, to: json)
}

// MARK: main

do {
    var argv = Array(CommandLine.arguments.dropFirst())
    let command = argv.isEmpty ? "pipeline" : argv.removeFirst()
    let args = Args(argv)
    DreamaLog.setEchoToStderr(args.flag("--verbose"))
    switch command {
    case "pipeline": try runPipeline(args)
    case "model": try runModel(args)
    case "scaler": try runScaler(args)
    case "serve": try runServe(args)
    case "-h", "--help", "help": print(usage)
    default: throw BenchError("unknown command \(command)\n\(usage)")
    }
    exit(0)
} catch {
    FileHandle.standardError.write(Data("dreama-host-bench: \(error)\n".utf8))
    exit(1)
}
