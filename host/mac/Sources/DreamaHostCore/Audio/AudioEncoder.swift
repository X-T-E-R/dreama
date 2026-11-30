import AudioToolbox
import Foundation

/// Audio codec as numbered in `STREAM_STARTED.audioCodec`.
public enum AudioCodec: UInt8, Sendable, CaseIterable, CustomStringConvertible {
    case opus = 1
    case aacLC = 2
    case aacELD = 3

    var formatID: AudioFormatID {
        switch self {
        case .opus: return kAudioFormatOpus
        case .aacLC: return kAudioFormatMPEG4AAC
        case .aacELD: return kAudioFormatMPEG4AAC_ELD
        }
    }

    /// Samples per encoded frame: Opus 10 ms, AAC-ELD 480, AAC-LC 1024.
    public var frameSamples: Int {
        switch self {
        case .opus: return 480
        case .aacELD: return 480
        case .aacLC: return 1024
        }
    }

    /// Bit in `START_STREAM.audioCodecs` (bit0 Opus, bit1 AAC-LC, bit2 AAC-ELD).
    public var requestBit: UInt8 {
        switch self {
        case .opus: return 1 << 0
        case .aacLC: return 1 << 1
        case .aacELD: return 1 << 2
        }
    }

    /// Bit in `HELLO_ACK.hostCaps` (2 Opus, 3 AAC-LC, 4 AAC-ELD).
    public var hostCapBit: UInt32 {
        switch self {
        case .opus: return 1 << 2
        case .aacLC: return 1 << 3
        case .aacELD: return 1 << 4
        }
    }

    public var description: String {
        switch self {
        case .opus: return "Opus"
        case .aacLC: return "AAC-LC"
        case .aacELD: return "AAC-ELD"
        }
    }

    /// Spec preference: Opus, then AAC-ELD, then AAC-LC.
    public static let preference: [AudioCodec] = [.opus, .aacELD, .aacLC]
}

public enum AudioEncoderError: Error, CustomStringConvertible {
    case converterUnavailable(AudioCodec, OSStatus)
    case encodeFailed(OSStatus)

    public var description: String {
        switch self {
        case .converterUnavailable(let c, let s): return "\(c) encoder unavailable (\(s))"
        case .encodeFailed(let s): return "audio encode failed (\(s))"
        }
    }
}

/// AudioConverter wrapper: interleaved float32 PCM frames in, one compressed packet per frame out.
public final class AudioEncoder {
    public let codec: AudioCodec
    public let sampleRate: Int
    public let channels: Int
    public let frameSamples: Int
    /// Decoder configuration for `STREAM_STARTED.audioConfig`: OpusHead (RFC 7845 §5.1) or the
    /// AudioSpecificConfig.
    public let decoderConfig: Data
    /// Samples the decoder should discard at the start (encoder delay).
    public let primingSamples: Int

    private let converter: AudioConverterRef
    private let maxPacketSize: Int
    /// Stable storage for the frame being encoded: AudioConverter reads it after the input
    /// callback returns.
    private let inputBuffer: UnsafeMutablePointer<Float>
    private var inputConsumed = true
    private var timestamps: [UInt64] = []

    public init(codec: AudioCodec, sampleRate: Int = 48_000, channels: Int = 2, bitrate: Int = 128_000) throws {
        self.codec = codec
        self.sampleRate = sampleRate
        self.channels = channels
        self.frameSamples = codec.frameSamples
        inputBuffer = .allocate(capacity: codec.frameSamples * channels)
        inputBuffer.initialize(repeating: 0, count: codec.frameSamples * channels)
        var inFormat = AudioStreamBasicDescription(
            mSampleRate: Float64(sampleRate), mFormatID: kAudioFormatLinearPCM,
            mFormatFlags: kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked,
            mBytesPerPacket: UInt32(4 * channels), mFramesPerPacket: 1, mBytesPerFrame: UInt32(4 * channels),
            mChannelsPerFrame: UInt32(channels), mBitsPerChannel: 32, mReserved: 0)
        var outFormat = AudioStreamBasicDescription(
            mSampleRate: Float64(sampleRate), mFormatID: codec.formatID, mFormatFlags: 0, mBytesPerPacket: 0,
            mFramesPerPacket: UInt32(codec.frameSamples), mBytesPerFrame: 0, mChannelsPerFrame: UInt32(channels),
            mBitsPerChannel: 0, mReserved: 0)
        var created: AudioConverterRef?
        let status = AudioConverterNew(&inFormat, &outFormat, &created)
        guard status == noErr, let created else {
            inputBuffer.deallocate()
            throw AudioEncoderError.converterUnavailable(codec, status)
        }
        converter = created
        var rate = UInt32(bitrate)
        AudioConverterSetProperty(converter, kAudioConverterEncodeBitRate, UInt32(MemoryLayout<UInt32>.size), &rate)

        var size = UInt32(MemoryLayout<UInt32>.size)
        var maxPacket: UInt32 = 0
        AudioConverterGetProperty(converter, kAudioConverterPropertyMaximumOutputPacketSize, &size, &maxPacket)
        maxPacketSize = max(Int(maxPacket), 1500)

        var prime = AudioConverterPrimeInfo()
        size = UInt32(MemoryLayout<AudioConverterPrimeInfo>.size)
        AudioConverterGetProperty(converter, kAudioConverterPrimeInfo, &size, &prime)
        primingSamples = Int(prime.leadingFrames)

        switch codec {
        case .opus:
            decoderConfig = Self.opusHead(channels: channels, preSkip: primingSamples, inputSampleRate: sampleRate)
        case .aacLC, .aacELD:
            var cookieSize: UInt32 = 0
            AudioConverterGetPropertyInfo(converter, kAudioConverterCompressionMagicCookie, &cookieSize, nil)
            var cookie = [UInt8](repeating: 0, count: Int(cookieSize))
            if cookieSize > 0 {
                AudioConverterGetProperty(converter, kAudioConverterCompressionMagicCookie, &cookieSize, &cookie)
            }
            decoderConfig = Self.audioSpecificConfig(fromESDS: Array(cookie.prefix(Int(cookieSize)))) ?? Data()
        }
    }

    deinit {
        AudioConverterDispose(converter)
        inputBuffer.deallocate()
    }

    /// Codecs this Mac can encode, in spec preference order.
    public static func availableCodecs() -> [AudioCodec] {
        AudioCodec.preference.filter { (try? AudioEncoder(codec: $0)) != nil }
    }

    /// Encodes one frame of exactly `frameSamples × channels` samples. Returns zero or more
    /// packets (AAC may hold back the first frames while priming), each stamped with the time of
    /// its input frame in order.
    public func encode(_ samples: [Float], captureNs: UInt64) throws -> [AudioPacketOutput] {
        precondition(samples.count == frameSamples * channels, "audio frame size")
        samples.withUnsafeBufferPointer { src in
            inputBuffer.update(from: src.baseAddress!, count: src.count)
        }
        inputConsumed = false
        timestamps.append(captureNs)
        var packets: [AudioPacketOutput] = []
        // drain everything the converter can produce from the input given so far
        while true {
            var buffer = [UInt8](repeating: 0, count: maxPacketSize)
            var packetCount: UInt32 = 1
            var description = AudioStreamPacketDescription()
            let status: OSStatus = buffer.withUnsafeMutableBytes { raw in
                var list = AudioBufferList(mNumberBuffers: 1, mBuffers: AudioBuffer(
                    mNumberChannels: UInt32(channels), mDataByteSize: UInt32(maxPacketSize), mData: raw.baseAddress))
                return AudioConverterFillComplexBuffer(converter, Self.inputProc, Unmanaged.passUnretained(self).toOpaque(),
                                                       &packetCount, &list, &description)
            }
            if status != noErr && status != Self.noMoreInput { throw AudioEncoderError.encodeFailed(status) }
            guard packetCount > 0 else { break }
            let size = Int(description.mDataByteSize)
            let ts = timestamps.isEmpty ? captureNs : timestamps.removeFirst()
            packets.append(AudioPacketOutput(captureNs: ts, samples: UInt16(frameSamples),
                                             data: Data(buffer.prefix(size)), encodedNs: HostClock.nowNs()))
            if status == Self.noMoreInput { break }
        }
        // keep the timestamp queue bounded to the encoder's real look-ahead
        if timestamps.count > 8 { timestamps.removeFirst(timestamps.count - 8) }
        return packets
    }

    static let noMoreInput: OSStatus = 0x6e6f6474 // 'nodt'

    private static let inputProc: AudioConverterComplexInputDataProc = { _, ioPackets, ioData, _, user in
        guard let user else { return noMoreInput }
        let me = Unmanaged<AudioEncoder>.fromOpaque(user).takeUnretainedValue()
        guard !me.inputConsumed else {
            ioPackets.pointee = 0
            return noMoreInput
        }
        me.inputConsumed = true
        ioPackets.pointee = UInt32(me.frameSamples)
        let list = UnsafeMutableAudioBufferListPointer(ioData)
        list[0].mData = UnsafeMutableRawPointer(me.inputBuffer)
        list[0].mDataByteSize = UInt32(me.frameSamples * me.channels * 4)
        list[0].mNumberChannels = UInt32(me.channels)
        return noErr
    }

    // MARK: Decoder configuration

    /// RFC 7845 §5.1 identification header (little-endian fields), channel mapping family 0.
    public static func opusHead(channels: Int, preSkip: Int, inputSampleRate: Int) -> Data {
        var d = Data("OpusHead".utf8)
        d.append(1) // version
        d.append(UInt8(channels))
        d.append(UInt8(preSkip & 0xff)); d.append(UInt8(preSkip >> 8 & 0xff))
        for i in 0..<4 { d.append(UInt8(inputSampleRate >> (8 * i) & 0xff)) }
        d.append(0); d.append(0) // output gain
        d.append(0) // mapping family
        return d
    }

    /// Extracts the AudioSpecificConfig (DecoderSpecificInfo, tag 0x05) from an MPEG-4 ES
    /// descriptor, which is what AudioConverter returns as the AAC magic cookie.
    public static func audioSpecificConfig(fromESDS bytes: [UInt8]) -> Data? {
        func readDescriptor(_ i: inout Int) -> (tag: UInt8, start: Int, length: Int)? {
            guard i < bytes.count else { return nil }
            let tag = bytes[i]; i += 1
            var length = 0
            for _ in 0..<4 {
                guard i < bytes.count else { return nil }
                let b = bytes[i]; i += 1
                length = length << 7 | Int(b & 0x7f)
                if b & 0x80 == 0 { break }
            }
            guard i + length <= bytes.count else { return nil }
            return (tag, i, length)
        }
        func search(_ from: Int, _ end: Int) -> Data? {
            var i = from
            while i < end {
                guard let d = readDescriptor(&i) else { return nil }
                switch d.tag {
                case 0x03: // ES_Descriptor: ES_ID(2) flags(1) [+ optional fields]
                    var j = d.start + 2
                    guard j < bytes.count else { return nil }
                    let flags = bytes[j]; j += 1
                    if flags & 0x80 != 0 { j += 2 }
                    if flags & 0x40 != 0, j < bytes.count { j += 1 + Int(bytes[j]) }
                    if flags & 0x20 != 0 { j += 2 }
                    if let found = search(j, d.start + d.length) { return found }
                case 0x04: // DecoderConfigDescriptor: 13 fixed bytes, then children
                    if let found = search(d.start + 13, d.start + d.length) { return found }
                case 0x05:
                    return Data(bytes[d.start..<d.start + d.length])
                default:
                    break
                }
                i = d.start + d.length
            }
            return nil
        }
        return search(0, bytes.count)
    }
}
