import Foundation

/// Control message type codes.
public enum ControlType {
    public static let hello: UInt8 = 0x01
    public static let helloAck: UInt8 = 0x02
    public static let pairStart: UInt8 = 0x08
    public static let pairReady: UInt8 = 0x09
    public static let pairCommitC: UInt8 = 0x0A
    public static let pairCommitH: UInt8 = 0x0B
    public static let pairRevealC: UInt8 = 0x0C
    public static let pairRevealH: UInt8 = 0x0D
    public static let pairDone: UInt8 = 0x0E
    public static let pairResult: UInt8 = 0x0F
    public static let startStream: UInt8 = 0x10
    public static let streamStarted: UInt8 = 0x11
    public static let stopStream: UInt8 = 0x12
    public static let setStreamParams: UInt8 = 0x14
    public static let requestKeyframe: UInt8 = 0x15
    public static let ping: UInt8 = 0x20
    public static let pong: UInt8 = 0x21
    public static let status: UInt8 = 0x30
    public static let pointerMove: UInt8 = 0x40
    public static let pointerMoveRel: UInt8 = 0x41
    public static let pointerButton: UInt8 = 0x42
    public static let scroll: UInt8 = 0x43
    public static let key: UInt8 = 0x44
    public static let text: UInt8 = 0x45
    public static let modifiers: UInt8 = 0x46
    public static let bye: UInt8 = 0x7F
}

// MARK: - Reason / result codes

/// `BYE.reason`.
public struct ByeReason: RawRepresentable, Hashable, Sendable, CustomStringConvertible {
    public var rawValue: UInt8
    public init(rawValue: UInt8) { self.rawValue = rawValue }
    public static let normal = ByeReason(rawValue: 0)
    public static let versionMismatch = ByeReason(rawValue: 1)
    public static let notPaired = ByeReason(rawValue: 2)
    public static let protocolError = ByeReason(rawValue: 3)
    public static let hostShutdown = ByeReason(rawValue: 4)
    public static let tooManyConnections = ByeReason(rawValue: 5)
    public var description: String { "bye(\(rawValue))" }
}

/// `STOP_STREAM.reason`.
public struct StopReason: RawRepresentable, Hashable, Sendable, CustomStringConvertible {
    public var rawValue: UInt8
    public init(rawValue: UInt8) { self.rawValue = rawValue }
    public static let normal = StopReason(rawValue: 0)
    public static let captureFailed = StopReason(rawValue: 1)
    public static let encodeFailed = StopReason(rawValue: 2)
    public static let replaced = StopReason(rawValue: 3)
    public static let mediaTimeout = StopReason(rawValue: 4)
    public var description: String { "stop(\(rawValue))" }
}

/// `PAIR_RESULT.result`.
public struct PairResultCode: RawRepresentable, Hashable, Sendable, CustomStringConvertible {
    public var rawValue: UInt8
    public init(rawValue: UInt8) { self.rawValue = rawValue }
    public static let success = PairResultCode(rawValue: 0)
    public static let wrongPin = PairResultCode(rawValue: 1)
    public static let timeout = PairResultCode(rawValue: 2)
    public static let busy = PairResultCode(rawValue: 3)
    public static let rejected = PairResultCode(rawValue: 4)
    /// Pairing is not open on the Mac (the user has not chosen 「配对新头显…」). No PIN was made.
    public static let notOpen = PairResultCode(rawValue: 5)
    /// Any other value decodes as is; a receiver treats an unknown code as a failure.
    public var description: String { "pairResult(\(rawValue))" }
}

// MARK: - Messages

public struct Hello: Equatable, Sendable {
    public static let minSize = 14
    public var magic: UInt32 = DreamaConstants.magic
    public var versionMin: UInt16 = 1
    public var versionMax: UInt16 = 1
    public var clientCaps: UInt32
    public var deviceName: String

    public init(magic: UInt32 = DreamaConstants.magic, versionMin: UInt16 = 1, versionMax: UInt16 = 1,
                clientCaps: UInt32, deviceName: String) {
        self.magic = magic; self.versionMin = versionMin; self.versionMax = versionMax
        self.clientCaps = clientCaps; self.deviceName = deviceName
    }

    func encode(_ w: inout ByteWriter) {
        w.u32(magic); w.u16(versionMin); w.u16(versionMax); w.u32(clientCaps); w.string(deviceName)
    }

    static func decode(_ r: inout ByteReader) throws -> Hello {
        Hello(magic: try r.u32(), versionMin: try r.u16(), versionMax: try r.u16(),
              clientCaps: try r.u32(), deviceName: try r.string())
    }
}

/// Headset capability bits (`HELLO.clientCaps`).
public enum ClientCaps {
    public static let hevc: UInt32 = 1 << 0
    public static let h264: UInt32 = 1 << 1
    public static let opus: UInt32 = 1 << 2
    public static let aacLC: UInt32 = 1 << 3
    public static let aacELD: UInt32 = 1 << 4
    public static let depthKind0: UInt32 = 1 << 5
    public static let depthKind1: UInt32 = 1 << 6
    public static let sendsInput: UInt32 = 1 << 7
    public static let sbs: UInt32 = 1 << 8
}

/// Mac capability bits (`HELLO_ACK.hostCaps`).
public enum HostCaps {
    public static let hevc: UInt32 = 1 << 0
    public static let h264: UInt32 = 1 << 1
    public static let opus: UInt32 = 1 << 2
    public static let aacLC: UInt32 = 1 << 3
    public static let aacELD: UInt32 = 1 << 4
    public static let depthKind0: UInt32 = 1 << 5
    public static let input: UInt32 = 1 << 6
    public static let multiDisplay: UInt32 = 1 << 7
    public static let depthKind1: UInt32 = 1 << 8
    public static let convergenceStrength: UInt32 = 1 << 9
    public static let sceneCutFlag: UInt32 = 1 << 10
    public static let frameInterpolation: UInt32 = 1 << 16
    public static let sbs: UInt32 = 1 << 17
}

public struct HelloAck: Equatable, Sendable {
    public static let minSize = 18
    public var magic: UInt32 = DreamaConstants.magic
    public var version: UInt16
    public var hostCaps: UInt32
    public var paired: Bool
    public var hostId: String
    public var hostName: String
    public var hostVersion: String

    public init(magic: UInt32 = DreamaConstants.magic, version: UInt16, hostCaps: UInt32, paired: Bool,
                hostId: String, hostName: String, hostVersion: String) {
        self.magic = magic; self.version = version; self.hostCaps = hostCaps; self.paired = paired
        self.hostId = hostId; self.hostName = hostName; self.hostVersion = hostVersion
    }

    func encode(_ w: inout ByteWriter) {
        w.u32(magic); w.u16(version); w.u32(hostCaps); w.u8(paired ? 1 : 0); w.u8(0)
        w.string(hostId); w.string(hostName); w.string(hostVersion)
    }

    static func decode(_ r: inout ByteReader) throws -> HelloAck {
        let magic = try r.u32(), version = try r.u16(), caps = try r.u32(), paired = try r.u8()
        _ = try r.u8()
        return HelloAck(magic: magic, version: version, hostCaps: caps, paired: paired == 1,
                        hostId: try r.string(), hostName: try r.string(), hostVersion: try r.string())
    }
}

public struct PairReady: Equatable, Sendable {
    public static let minSize = 3
    public var digits: UInt8 = 6
    public var timeoutSec: UInt16 = DreamaConstants.pinTimeoutSec
    public init(digits: UInt8 = 6, timeoutSec: UInt16 = DreamaConstants.pinTimeoutSec) { self.digits = digits; self.timeoutSec = timeoutSec }
}

public struct PairCommit: Equatable, Sendable {
    public static let minSize = 33
    public var round: UInt8
    public var commitment: Data // 32 bytes
    public init(round: UInt8, commitment: Data) { self.round = round; self.commitment = commitment }
}

public struct PairReveal: Equatable, Sendable {
    public static let minSize = 17
    public var round: UInt8
    public var nonce: Data // 16 bytes
    public init(round: UInt8, nonce: Data) { self.round = round; self.nonce = nonce }
}

public struct PairResult: Equatable, Sendable {
    public static let minSize = 3
    public var result: PairResultCode
    public var retryAfterSec: UInt16
    public init(result: PairResultCode, retryAfterSec: UInt16 = 0) { self.result = result; self.retryAfterSec = retryAfterSec }
}

/// `START_STREAM` (0x10).
public struct StartStreamRequest: Equatable, Sendable {
    public static let minSize = 30

    public enum Flag {
        public static let depth: UInt8 = 1 << 0
        public static let input: UInt8 = 1 << 1
        public static let muteHost: UInt8 = 1 << 2
        public static let alignedDepth: UInt8 = 1 << 3
        public static let frameInterpolation: UInt8 = 1 << 4
        public static let sbs: UInt8 = 1 << 5
    }

    public var videoCodecs: UInt8
    public var audioCodecs: UInt8
    public var flags: UInt8
    public var maxWidth: UInt16
    public var maxHeight: UInt16
    public var fps: UInt16
    public var maxBitrateKbps: UInt32
    public var displayId: UInt32
    public var depthWidth: UInt16
    public var depthHeight: UInt16
    public var depthFps: UInt16
    public var depthKind: UInt8
    public var depthCodec: UInt8

    public init(videoCodecs: UInt8 = 0b01, audioCodecs: UInt8 = 0b001, flags: UInt8 = Flag.depth | Flag.input,
                maxWidth: UInt16 = 1920, maxHeight: UInt16 = 1080, fps: UInt16 = 60, maxBitrateKbps: UInt32 = 40000,
                displayId: UInt32 = 0, depthWidth: UInt16 = 512, depthHeight: UInt16 = 288, depthFps: UInt16 = 0,
                depthKind: UInt8 = 0, depthCodec: UInt8 = 1) {
        self.videoCodecs = videoCodecs; self.audioCodecs = audioCodecs; self.flags = flags
        self.maxWidth = maxWidth; self.maxHeight = maxHeight; self.fps = fps; self.maxBitrateKbps = maxBitrateKbps
        self.displayId = displayId; self.depthWidth = depthWidth; self.depthHeight = depthHeight
        self.depthFps = depthFps; self.depthKind = depthKind; self.depthCodec = depthCodec
    }

    public var wantsDepth: Bool { flags & Flag.depth != 0 }
    public var wantsInput: Bool { flags & Flag.input != 0 }
    public var muteHost: Bool { flags & Flag.muteHost != 0 }
    public var alignedDepth: Bool { flags & Flag.alignedDepth != 0 }

    func encode(_ w: inout ByteWriter) {
        w.u8(videoCodecs); w.u8(audioCodecs); w.u8(flags); w.u8(0)
        w.u16(maxWidth); w.u16(maxHeight); w.u16(fps); w.u32(maxBitrateKbps); w.u32(displayId)
        w.u16(depthWidth); w.u16(depthHeight); w.u16(depthFps); w.u8(depthKind); w.u8(depthCodec); w.u32(0)
    }

    static func decode(_ r: inout ByteReader) throws -> StartStreamRequest {
        let vc = try r.u8(), ac = try r.u8(), flags = try r.u8()
        _ = try r.u8()
        let mw = try r.u16(), mh = try r.u16(), fps = try r.u16(), br = try r.u32(), disp = try r.u32()
        let dw = try r.u16(), dh = try r.u16(), dfps = try r.u16(), dk = try r.u8(), dc = try r.u8()
        _ = try r.u32()
        return StartStreamRequest(videoCodecs: vc, audioCodecs: ac, flags: flags, maxWidth: mw, maxHeight: mh,
                                  fps: fps, maxBitrateKbps: br, displayId: disp, depthWidth: dw, depthHeight: dh,
                                  depthFps: dfps, depthKind: dk, depthCodec: dc)
    }
}

/// Everything in `STREAM_STARTED` that the media pipeline decides (the server adds sessionId, udpPort
/// and mediaKey).
public struct StreamSetup: Equatable, Sendable {
    public var videoCodec: UInt8          // 1 HEVC, 2 H.264
    public var audioCodec: UInt8          // 0 none, 1 Opus, 2 AAC-LC, 3 AAC-ELD
    public var width: UInt16
    public var height: UInt16
    public var fps: UInt16
    public var initialBitrateKbps: UInt32
    public var displayWidth: UInt32
    public var displayHeight: UInt32
    public var audioSampleRate: UInt32
    public var audioChannels: UInt8
    public var audioFrameSamples: UInt16
    public var depthWidth: UInt16         // 0 = no depth
    public var depthHeight: UInt16
    public var depthFps: UInt16
    public var depthKind: UInt8
    public var depthCodec: UInt8
    public var audioConfig: Data

    public init(videoCodec: UInt8 = 1, audioCodec: UInt8 = 1, width: UInt16, height: UInt16, fps: UInt16,
                initialBitrateKbps: UInt32, displayWidth: UInt32, displayHeight: UInt32,
                audioSampleRate: UInt32 = 48000, audioChannels: UInt8 = 2, audioFrameSamples: UInt16 = 480,
                depthWidth: UInt16 = 0, depthHeight: UInt16 = 0, depthFps: UInt16 = 0, depthKind: UInt8 = 0,
                depthCodec: UInt8 = 0, audioConfig: Data = Data()) {
        self.videoCodec = videoCodec; self.audioCodec = audioCodec; self.width = width; self.height = height
        self.fps = fps; self.initialBitrateKbps = initialBitrateKbps; self.displayWidth = displayWidth
        self.displayHeight = displayHeight; self.audioSampleRate = audioSampleRate
        self.audioChannels = audioChannels; self.audioFrameSamples = audioFrameSamples
        self.depthWidth = depthWidth; self.depthHeight = depthHeight; self.depthFps = depthFps
        self.depthKind = depthKind; self.depthCodec = depthCodec; self.audioConfig = audioConfig
    }
}

/// `STREAM_STARTED` (0x11).
public struct StreamStarted: Equatable, Sendable {
    public static let minSize = 76
    public var sessionId: UInt32
    public var udpPort: UInt16
    public var mediaKey: Data // 32 bytes
    public var setup: StreamSetup

    public init(sessionId: UInt32, udpPort: UInt16, mediaKey: Data, setup: StreamSetup) {
        self.sessionId = sessionId; self.udpPort = udpPort; self.mediaKey = mediaKey; self.setup = setup
    }

    func encode(_ w: inout ByteWriter) {
        let s = setup
        w.u32(sessionId); w.u16(udpPort)
        var key = mediaKey.prefix(32)
        if key.count < 32 { key.append(Data(count: 32 - key.count)) }
        w.raw(key)
        w.u8(s.videoCodec); w.u8(s.audioCodec); w.u16(s.width); w.u16(s.height); w.u16(s.fps)
        w.u32(s.initialBitrateKbps); w.u32(s.displayWidth); w.u32(s.displayHeight); w.u32(s.audioSampleRate)
        w.u8(s.audioChannels); w.u8(0); w.u16(s.audioFrameSamples)
        w.u16(s.depthWidth); w.u16(s.depthHeight); w.u16(s.depthFps); w.u8(s.depthKind); w.u8(s.depthCodec)
        w.bytes(s.audioConfig)
    }

    static func decode(_ r: inout ByteReader) throws -> StreamStarted {
        let sid = try r.u32(), port = try r.u16(), key = try r.raw(32)
        let vc = try r.u8(), ac = try r.u8(), w = try r.u16(), h = try r.u16(), fps = try r.u16()
        let br = try r.u32(), dw = try r.u32(), dh = try r.u32(), asr = try r.u32()
        let ach = try r.u8()
        _ = try r.u8()
        let afs = try r.u16()
        let depw = try r.u16(), deph = try r.u16(), dfps = try r.u16(), dk = try r.u8(), dc = try r.u8()
        let cfg = try r.bytesField()
        let setup = StreamSetup(videoCodec: vc, audioCodec: ac, width: w, height: h, fps: fps, initialBitrateKbps: br,
                                displayWidth: dw, displayHeight: dh, audioSampleRate: asr, audioChannels: ach,
                                audioFrameSamples: afs, depthWidth: depw, depthHeight: deph, depthFps: dfps,
                                depthKind: dk, depthCodec: dc, audioConfig: cfg)
        return StreamStarted(sessionId: sid, udpPort: port, mediaKey: key, setup: setup)
    }
}

/// `SET_STREAM_PARAMS` (0x14).
public struct StreamParams: Equatable, Sendable {
    public static let minSize = 20

    public enum Flag {
        public static let pauseDepth: UInt8 = 1 << 0
        public static let muteAudio: UInt8 = 1 << 1
        public static let muteHost: UInt8 = 1 << 2
    }

    public var maxBitrateKbps: UInt32
    public var fps: UInt16
    public var depthFps: UInt16
    public var flags: UInt8
    public var convergence: Float
    public var strength: Float

    public init(maxBitrateKbps: UInt32 = 0, fps: UInt16 = 0, depthFps: UInt16 = 0, flags: UInt8 = 0,
                convergence: Float = .nan, strength: Float = .nan) {
        self.maxBitrateKbps = maxBitrateKbps; self.fps = fps; self.depthFps = depthFps; self.flags = flags
        self.convergence = convergence; self.strength = strength
    }

    public var pauseDepth: Bool { flags & Flag.pauseDepth != 0 }
    public var muteAudio: Bool { flags & Flag.muteAudio != 0 }
    public var muteHost: Bool { flags & Flag.muteHost != 0 }

    // NaN != NaN, so compare bit patterns.
    public static func == (a: StreamParams, b: StreamParams) -> Bool {
        a.maxBitrateKbps == b.maxBitrateKbps && a.fps == b.fps && a.depthFps == b.depthFps && a.flags == b.flags
            && a.convergence.bitPattern == b.convergence.bitPattern && a.strength.bitPattern == b.strength.bitPattern
    }

    func encode(_ w: inout ByteWriter) {
        w.u32(maxBitrateKbps); w.u16(fps); w.u16(depthFps); w.u8(flags); w.u8(0); w.u16(0)
        w.f32(convergence); w.f32(strength)
    }

    static func decode(_ r: inout ByteReader) throws -> StreamParams {
        let br = try r.u32(), fps = try r.u16(), dfps = try r.u16(), flags = try r.u8()
        _ = try r.u8(); _ = try r.u16()
        return StreamParams(maxBitrateKbps: br, fps: fps, depthFps: dfps, flags: flags,
                            convergence: try r.f32(), strength: try r.f32())
    }
}

/// `REQUEST_KEYFRAME` (control 0x15) and `KEYFRAME_REQUEST` (media 0x13) share this layout.
public struct KeyframeRequest: Equatable, Sendable {
    public static let size = 8
    public var lastGoodFrameId: UInt32
    public var requestId: UInt32
    public init(lastGoodFrameId: UInt32, requestId: UInt32) { self.lastGoodFrameId = lastGoodFrameId; self.requestId = requestId }

    public func encoded() -> Data { var w = ByteWriter(); w.u32(lastGoodFrameId); w.u32(requestId); return w.data }

    public static func decode(_ data: Data) throws -> KeyframeRequest {
        var r = ByteReader(data)
        return KeyframeRequest(lastGoodFrameId: try r.u32(), requestId: try r.u32())
    }
}

/// `PING` / `UDP_PING`.
public struct PingMessage: Equatable, Sendable {
    public static let size = 12
    public var id: UInt32
    public var t0: UInt64
    public init(id: UInt32, t0: UInt64) { self.id = id; self.t0 = t0 }

    public func encoded() -> Data { var w = ByteWriter(); w.u32(id); w.u64(t0); return w.data }

    public static func decode(_ data: Data) throws -> PingMessage {
        var r = ByteReader(data)
        return PingMessage(id: try r.u32(), t0: try r.u64())
    }
}

/// `PONG` / `UDP_PONG`.
public struct PongMessage: Equatable, Sendable {
    public static let size = 28
    public var id: UInt32
    public var t0: UInt64
    public var t1: UInt64
    public var t2: UInt64
    public init(id: UInt32, t0: UInt64, t1: UInt64, t2: UInt64) { self.id = id; self.t0 = t0; self.t1 = t1; self.t2 = t2 }

    public func encoded() -> Data { var w = ByteWriter(); w.u32(id); w.u64(t0); w.u64(t1); w.u64(t2); return w.data }

    public static func decode(_ data: Data) throws -> PongMessage {
        var r = ByteReader(data)
        return PongMessage(id: try r.u32(), t0: try r.u64(), t1: try r.u64(), t2: try r.u64())
    }
}

/// `STATUS` (0x30).
public struct HostStatusSnapshot: Equatable, Sendable {
    public static let minSize = 16

    public enum Flag {
        public static let screenRecordingPermission: UInt16 = 1 << 0
        public static let accessibilityPermission: UInt16 = 1 << 1
        public static let depthModelAvailable: UInt16 = 1 << 2
        public static let depthPaused: UInt16 = 1 << 3
        public static let screenStatic: UInt16 = 1 << 4
    }

    public var flags: UInt16
    public var bitrateKbps: UInt32
    public var fps10: UInt16
    public var depthFps10: UInt16
    public var encodeMs10: UInt16
    public var depthMs10: UInt16

    public init(flags: UInt16 = 0, bitrateKbps: UInt32 = 0, fps10: UInt16 = 0, depthFps10: UInt16 = 0,
                encodeMs10: UInt16 = 0, depthMs10: UInt16 = 0) {
        self.flags = flags; self.bitrateKbps = bitrateKbps; self.fps10 = fps10; self.depthFps10 = depthFps10
        self.encodeMs10 = encodeMs10; self.depthMs10 = depthMs10
    }

    func encode(_ w: inout ByteWriter) {
        w.u16(flags); w.u16(0); w.u32(bitrateKbps); w.u16(fps10); w.u16(depthFps10); w.u16(encodeMs10); w.u16(depthMs10)
    }

    static func decode(_ r: inout ByteReader) throws -> HostStatusSnapshot {
        let flags = try r.u16()
        _ = try r.u16()
        return HostStatusSnapshot(flags: flags, bitrateKbps: try r.u32(), fps10: try r.u16(), depthFps10: try r.u16(),
                                  encodeMs10: try r.u16(), depthMs10: try r.u16())
    }
}

/// Input messages 0x40–0x46.
public enum InputEvent: Equatable, Sendable {
    /// Absolute position, 0...65535 across the streamed display.
    case pointerMove(x: UInt16, y: UInt16)
    /// Relative motion in display pixels, right / down positive.
    case pointerMoveRelative(dx: Int16, dy: Int16)
    /// button 0 left, 1 right, 2 middle.
    case pointerButton(button: UInt8, down: Bool)
    /// 120 = one notch; dy positive scrolls up (away from the user), dx positive scrolls right.
    case scroll(dx: Int16, dy: Int16)
    /// Windows virtual-key code.
    case key(vk: UInt16, down: Bool, modifiers: UInt8)
    case text(String)
    /// bit0 Ctrl, bit1 Shift, bit2 Alt, bit3 Win.
    case modifiers(UInt8)

    public var type: UInt8 {
        switch self {
        case .pointerMove: return ControlType.pointerMove
        case .pointerMoveRelative: return ControlType.pointerMoveRel
        case .pointerButton: return ControlType.pointerButton
        case .scroll: return ControlType.scroll
        case .key: return ControlType.key
        case .text: return ControlType.text
        case .modifiers: return ControlType.modifiers
        }
    }

    static func minSize(_ type: UInt8) -> Int? {
        switch type {
        case ControlType.pointerMove, ControlType.pointerMoveRel, ControlType.scroll, ControlType.key: return 4
        case ControlType.pointerButton, ControlType.text: return 2
        case ControlType.modifiers: return 1
        default: return nil
        }
    }

    func encode(_ w: inout ByteWriter) {
        switch self {
        case let .pointerMove(x, y): w.u16(x); w.u16(y)
        case let .pointerMoveRelative(dx, dy): w.i16(dx); w.i16(dy)
        case let .pointerButton(button, down): w.u8(button); w.u8(down ? 1 : 0)
        case let .scroll(dx, dy): w.i16(dx); w.i16(dy)
        case let .key(vk, down, mods): w.u16(vk); w.u8(down ? 1 : 0); w.u8(mods)
        case let .text(s): w.string(s, maxBytes: WireLimits.maxTextString)
        case let .modifiers(m): w.u8(m)
        }
    }

    static func decode(type: UInt8, _ r: inout ByteReader) throws -> InputEvent {
        switch type {
        case ControlType.pointerMove: return .pointerMove(x: try r.u16(), y: try r.u16())
        case ControlType.pointerMoveRel: return .pointerMoveRelative(dx: try r.i16(), dy: try r.i16())
        case ControlType.pointerButton: return .pointerButton(button: try r.u8(), down: try r.u8() == 1)
        case ControlType.scroll: return .scroll(dx: try r.i16(), dy: try r.i16())
        case ControlType.key: return .key(vk: try r.u16(), down: try r.u8() == 1, modifiers: try r.u8())
        case ControlType.text: return .text(try r.string(maxBytes: WireLimits.maxTextString))
        case ControlType.modifiers: return .modifiers(try r.u8())
        default: throw WireError.invalidField("input type")
        }
    }
}

public struct Bye: Equatable, Sendable {
    public static let minSize = 3
    public var reason: ByeReason
    public var message: String
    public init(reason: ByeReason, message: String = "") { self.reason = reason; self.message = message }
}

// MARK: - Message enum

public enum ControlMessage: Equatable, Sendable {
    case hello(Hello)
    case helloAck(HelloAck)
    case pairStart(deviceName: String)
    case pairReady(PairReady)
    case pairCommitC(PairCommit)
    case pairCommitH(PairCommit)
    case pairRevealC(PairReveal)
    case pairRevealH(PairReveal)
    case pairDone(UInt8)
    case pairResult(PairResult)
    case startStream(StartStreamRequest)
    case streamStarted(StreamStarted)
    case stopStream(StopReason)
    case setStreamParams(StreamParams)
    case requestKeyframe(KeyframeRequest)
    case ping(PingMessage)
    case pong(PongMessage)
    case status(HostStatusSnapshot)
    case input(InputEvent)
    case bye(Bye)
    /// A type this version does not know; receivers skip it.
    case unknown(type: UInt8, payload: Data)

    public var type: UInt8 {
        switch self {
        case .hello: return ControlType.hello
        case .helloAck: return ControlType.helloAck
        case .pairStart: return ControlType.pairStart
        case .pairReady: return ControlType.pairReady
        case .pairCommitC: return ControlType.pairCommitC
        case .pairCommitH: return ControlType.pairCommitH
        case .pairRevealC: return ControlType.pairRevealC
        case .pairRevealH: return ControlType.pairRevealH
        case .pairDone: return ControlType.pairDone
        case .pairResult: return ControlType.pairResult
        case .startStream: return ControlType.startStream
        case .streamStarted: return ControlType.streamStarted
        case .stopStream: return ControlType.stopStream
        case .setStreamParams: return ControlType.setStreamParams
        case .requestKeyframe: return ControlType.requestKeyframe
        case .ping: return ControlType.ping
        case .pong: return ControlType.pong
        case .status: return ControlType.status
        case let .input(e): return e.type
        case .bye: return ControlType.bye
        case let .unknown(t, _): return t
        }
    }

    /// Short name for logs (never includes field values that might be sensitive).
    public var name: String {
        switch self {
        case .hello: return "HELLO"
        case .helloAck: return "HELLO_ACK"
        case .pairStart: return "PAIR_START"
        case .pairReady: return "PAIR_READY"
        case .pairCommitC: return "PAIR_COMMIT_C"
        case .pairCommitH: return "PAIR_COMMIT_H"
        case .pairRevealC: return "PAIR_REVEAL_C"
        case .pairRevealH: return "PAIR_REVEAL_H"
        case .pairDone: return "PAIR_DONE"
        case .pairResult: return "PAIR_RESULT"
        case .startStream: return "START_STREAM"
        case .streamStarted: return "STREAM_STARTED"
        case .stopStream: return "STOP_STREAM"
        case .setStreamParams: return "SET_STREAM_PARAMS"
        case .requestKeyframe: return "REQUEST_KEYFRAME"
        case .ping: return "PING"
        case .pong: return "PONG"
        case .status: return "STATUS"
        case .input: return "INPUT"
        case .bye: return "BYE"
        case let .unknown(t, _): return String(format: "UNKNOWN(0x%02x)", t)
        }
    }

    public func payload() -> Data {
        var w = ByteWriter()
        switch self {
        case let .hello(m): m.encode(&w)
        case let .helloAck(m): m.encode(&w)
        case let .pairStart(name): w.string(name)
        case let .pairReady(m): w.u8(m.digits); w.u16(m.timeoutSec)
        case let .pairCommitC(m), let .pairCommitH(m):
            w.u8(m.round); w.raw(Self.fixed(m.commitment, 32))
        case let .pairRevealC(m), let .pairRevealH(m):
            w.u8(m.round); w.raw(Self.fixed(m.nonce, 16))
        case let .pairDone(v): w.u8(v)
        case let .pairResult(m): w.u8(m.result.rawValue); w.u16(m.retryAfterSec)
        case let .startStream(m): m.encode(&w)
        case let .streamStarted(m): m.encode(&w)
        case let .stopStream(r): w.u8(r.rawValue)
        case let .setStreamParams(m): m.encode(&w)
        case let .requestKeyframe(m): w.raw(m.encoded())
        case let .ping(m): w.raw(m.encoded())
        case let .pong(m): w.raw(m.encoded())
        case let .status(m): m.encode(&w)
        case let .input(e): e.encode(&w)
        case let .bye(m): w.u8(m.reason.rawValue); w.string(m.message)
        case let .unknown(_, p): w.raw(p)
        }
        return w.data
    }

    public func frame() -> ControlFrame { ControlFrame(type: type, payload: payload()) }

    /// Complete wire bytes (`length` + `type` + payload).
    public func encoded() -> Data { frame().encoded() }

    private static func fixed(_ d: Data, _ n: Int) -> Data {
        if d.count >= n { return d.prefix(n) }
        return d + Data(count: n - d.count)
    }

    /// Minimum payload size of known types; nil for unknown types.
    public static func minPayloadSize(_ type: UInt8) -> Int? {
        switch type {
        case ControlType.hello: return Hello.minSize
        case ControlType.helloAck: return HelloAck.minSize
        case ControlType.pairStart: return 2
        case ControlType.pairReady: return PairReady.minSize
        case ControlType.pairCommitC, ControlType.pairCommitH: return PairCommit.minSize
        case ControlType.pairRevealC, ControlType.pairRevealH: return PairReveal.minSize
        case ControlType.pairDone: return 1
        case ControlType.pairResult: return PairResult.minSize
        case ControlType.startStream: return StartStreamRequest.minSize
        case ControlType.streamStarted: return StreamStarted.minSize
        case ControlType.stopStream: return 1
        case ControlType.setStreamParams: return StreamParams.minSize
        case ControlType.requestKeyframe: return KeyframeRequest.size
        case ControlType.ping: return PingMessage.size
        case ControlType.pong: return PongMessage.size
        case ControlType.status: return HostStatusSnapshot.minSize
        case ControlType.bye: return Bye.minSize
        default: return InputEvent.minSize(type)
        }
    }

    /// Decodes one frame. Known types shorter than their minimum, or with inconsistent string lengths,
    /// throw (a protocol error); bytes after the known fields are ignored; unknown types become `.unknown`.
    public static func decode(_ frame: ControlFrame) throws -> ControlMessage {
        try decode(type: frame.type, payload: frame.payload)
    }

    public static func decode(type: UInt8, payload: Data) throws -> ControlMessage {
        guard let minSize = minPayloadSize(type) else { return .unknown(type: type, payload: payload) }
        guard payload.count >= minSize else { throw WireError.truncated(needed: minSize, available: payload.count) }
        var r = ByteReader(payload)
        switch type {
        case ControlType.hello: return .hello(try Hello.decode(&r))
        case ControlType.helloAck: return .helloAck(try HelloAck.decode(&r))
        case ControlType.pairStart: return .pairStart(deviceName: try r.string())
        case ControlType.pairReady: return .pairReady(PairReady(digits: try r.u8(), timeoutSec: try r.u16()))
        case ControlType.pairCommitC: return .pairCommitC(PairCommit(round: try r.u8(), commitment: try r.raw(32)))
        case ControlType.pairCommitH: return .pairCommitH(PairCommit(round: try r.u8(), commitment: try r.raw(32)))
        case ControlType.pairRevealC: return .pairRevealC(PairReveal(round: try r.u8(), nonce: try r.raw(16)))
        case ControlType.pairRevealH: return .pairRevealH(PairReveal(round: try r.u8(), nonce: try r.raw(16)))
        case ControlType.pairDone: return .pairDone(try r.u8())
        case ControlType.pairResult:
            return .pairResult(PairResult(result: PairResultCode(rawValue: try r.u8()), retryAfterSec: try r.u16()))
        case ControlType.startStream: return .startStream(try StartStreamRequest.decode(&r))
        case ControlType.streamStarted: return .streamStarted(try StreamStarted.decode(&r))
        case ControlType.stopStream: return .stopStream(StopReason(rawValue: try r.u8()))
        case ControlType.setStreamParams: return .setStreamParams(try StreamParams.decode(&r))
        case ControlType.requestKeyframe: return .requestKeyframe(try KeyframeRequest.decode(payload))
        case ControlType.ping: return .ping(try PingMessage.decode(payload))
        case ControlType.pong: return .pong(try PongMessage.decode(payload))
        case ControlType.status: return .status(try HostStatusSnapshot.decode(&r))
        case ControlType.bye:
            let reason = ByeReason(rawValue: try r.u8())
            return .bye(Bye(reason: reason, message: try r.string()))
        default: return .input(try InputEvent.decode(type: type, &r))
        }
    }
}
