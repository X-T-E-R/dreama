package com.limelight.local.dreamahost

/**
 * Control-channel messages (spec "控制通道", "配对", "会话", "输入", "时钟同步").
 * Every message encodes to its payload only; [ControlCodec.frame] adds `u32 length + u8 type`.
 * Decoding ignores bytes after the last known field and rejects payloads below the minimum size.
 */
sealed class ControlMessage {
    abstract val type: Int
    internal abstract fun writePayload(w: ByteWriter)

    data class Hello(
        val versionMin: Int = DreamaProtocol.VERSION,
        val versionMax: Int = DreamaProtocol.VERSION,
        val clientCaps: Long,
        val deviceName: String,
    ) : ControlMessage() {
        override val type get() = ControlType.HELLO
        override fun writePayload(w: ByteWriter) {
            w.u32(DreamaProtocol.MAGIC).u16(versionMin).u16(versionMax).u32(clientCaps)
                .string(Utf8.truncate(deviceName, DreamaProtocol.MAX_STRING_BYTES))
        }
    }

    data class HelloAck(
        val version: Int,
        val hostCaps: Long,
        val paired: Boolean,
        val hostId: String,
        val hostName: String,
        val hostVersion: String,
    ) : ControlMessage() {
        override val type get() = ControlType.HELLO_ACK
        override fun writePayload(w: ByteWriter) {
            w.u32(DreamaProtocol.MAGIC).u16(version).u32(hostCaps).u8(if (paired) 1 else 0).u8(0)
                .string(hostId).string(hostName).string(hostVersion)
        }
    }

    data class PairStart(val deviceName: String) : ControlMessage() {
        override val type get() = ControlType.PAIR_START
        override fun writePayload(w: ByteWriter) {
            w.string(Utf8.truncate(deviceName, DreamaProtocol.MAX_STRING_BYTES))
        }
    }

    data class PairReady(val digits: Int, val timeoutSec: Int) : ControlMessage() {
        override val type get() = ControlType.PAIR_READY
        override fun writePayload(w: ByteWriter) {
            w.u8(digits).u16(timeoutSec)
        }
    }

    /** PAIR_COMMIT_C (headset) and PAIR_COMMIT_H (Mac) share a layout. */
    class PairCommit(override val type: Int, val round: Int, val commitment: ByteArray) : ControlMessage() {
        init {
            require(type == ControlType.PAIR_COMMIT_C || type == ControlType.PAIR_COMMIT_H)
            require(commitment.size == DreamaProtocol.PAIR_COMMIT_BYTES)
        }
        override fun writePayload(w: ByteWriter) {
            w.u8(round).raw(commitment)
        }
        override fun toString() = "PairCommit(type=$type, round=$round)"
    }

    /** PAIR_REVEAL_C (headset) and PAIR_REVEAL_H (Mac) share a layout. */
    class PairReveal(override val type: Int, val round: Int, val nonce: ByteArray) : ControlMessage() {
        init {
            require(type == ControlType.PAIR_REVEAL_C || type == ControlType.PAIR_REVEAL_H)
            require(nonce.size == DreamaProtocol.PAIR_NONCE_BYTES)
        }
        override fun writePayload(w: ByteWriter) {
            w.u8(round).raw(nonce)
        }
        // Nonces are secret until revealed; never print them.
        override fun toString() = "PairReveal(type=$type, round=$round)"
    }

    data class PairDone(val ok: Int = 1) : ControlMessage() {
        override val type get() = ControlType.PAIR_DONE
        override fun writePayload(w: ByteWriter) {
            w.u8(ok)
        }
    }

    data class PairResult(val result: Int, val retryAfterSec: Int) : ControlMessage() {
        override val type get() = ControlType.PAIR_RESULT
        override fun writePayload(w: ByteWriter) {
            w.u8(result).u16(retryAfterSec)
        }
    }

    data class StartStream(
        val videoCodecs: Int,
        val audioCodecs: Int,
        val flags: Int,
        val maxWidth: Int,
        val maxHeight: Int,
        val fps: Int,
        val maxBitrateKbps: Long,
        val displayId: Long,
        val depthWidth: Int,
        val depthHeight: Int,
        val depthFps: Int,
        val depthKind: Int,
        val depthCodec: Int,
    ) : ControlMessage() {
        override val type get() = ControlType.START_STREAM
        override fun writePayload(w: ByteWriter) {
            w.u8(videoCodecs).u8(audioCodecs).u8(flags).u8(0)
                .u16(maxWidth).u16(maxHeight).u16(fps).u32(maxBitrateKbps).u32(displayId)
                .u16(depthWidth).u16(depthHeight).u16(depthFps).u8(depthKind).u8(depthCodec).u32(0)
        }

        companion object {
            const val VIDEO_HEVC = 1
            const val VIDEO_H264 = 2
            const val AUDIO_OPUS = 1
            const val AUDIO_AAC_LC = 2
            const val AUDIO_AAC_ELD = 4
            const val FLAG_DEPTH = 1
            const val FLAG_INPUT = 2
            const val FLAG_MUTE_HOST = 4
            const val FLAG_ALIGNED = 8
        }
    }

    class StreamStarted(
        val sessionId: Long,
        val udpPort: Int,
        val mediaKey: ByteArray,
        val videoCodec: Int,
        val audioCodec: Int,
        val width: Int,
        val height: Int,
        val fps: Int,
        val initialBitrateKbps: Long,
        val displayWidth: Long,
        val displayHeight: Long,
        val audioSampleRate: Long,
        val audioChannels: Int,
        val audioFrameSamples: Int,
        val depthWidth: Int,
        val depthHeight: Int,
        val depthFps: Int,
        val depthKind: Int,
        val depthCodec: Int,
        val audioConfig: ByteArray,
    ) : ControlMessage() {
        init {
            require(mediaKey.size == DreamaProtocol.MEDIA_KEY_BYTES)
        }
        override val type get() = ControlType.STREAM_STARTED
        override fun writePayload(w: ByteWriter) {
            w.u32(sessionId).u16(udpPort).raw(mediaKey).u8(videoCodec).u8(audioCodec)
                .u16(width).u16(height).u16(fps).u32(initialBitrateKbps)
                .u32(displayWidth).u32(displayHeight).u32(audioSampleRate)
                .u8(audioChannels).u8(0).u16(audioFrameSamples)
                .u16(depthWidth).u16(depthHeight).u16(depthFps).u8(depthKind).u8(depthCodec)
                .lengthPrefixed(audioConfig)
        }
        // The media key must never reach a log line.
        override fun toString() =
            "StreamStarted(session=${java.lang.Long.toHexString(sessionId)}, port=$udpPort, video=$videoCodec, " +
                "audio=$audioCodec, ${width}x$height@$fps, depth=${depthWidth}x$depthHeight)"

        companion object {
            const val VIDEO_HEVC = 1
            const val VIDEO_H264 = 2
            const val AUDIO_NONE = 0
            const val AUDIO_OPUS = 1
            const val AUDIO_AAC_LC = 2
            const val AUDIO_AAC_ELD = 3
        }
    }

    data class StopStream(val reason: Int) : ControlMessage() {
        override val type get() = ControlType.STOP_STREAM
        override fun writePayload(w: ByteWriter) {
            w.u8(reason)
        }
    }

    data class SetStreamParams(
        val maxBitrateKbps: Long = 0,
        val fps: Int = 0,
        val depthFps: Int = 0,
        val flags: Int = 0,
        val convergence: Float = Float.NaN,
        val strength: Float = Float.NaN,
    ) : ControlMessage() {
        override val type get() = ControlType.SET_STREAM_PARAMS
        override fun writePayload(w: ByteWriter) {
            w.u32(maxBitrateKbps).u16(fps).u16(depthFps).u8(flags).u8(0).u16(0).f32(convergence).f32(strength)
        }

        companion object {
            const val FLAG_PAUSE_DEPTH = 1
            const val FLAG_MUTE_AUDIO = 2
            const val FLAG_MUTE_HOST = 4
        }
    }

    data class RequestKeyframe(val lastGoodFrameId: Long, val requestId: Long) : ControlMessage() {
        override val type get() = ControlType.REQUEST_KEYFRAME
        override fun writePayload(w: ByteWriter) {
            w.u32(lastGoodFrameId).u32(requestId)
        }
    }

    data class Ping(val id: Long, val t0: Long) : ControlMessage() {
        override val type get() = ControlType.PING
        override fun writePayload(w: ByteWriter) {
            w.u32(id).u64(t0)
        }
    }

    data class Pong(val id: Long, val t0: Long, val t1: Long, val t2: Long) : ControlMessage() {
        override val type get() = ControlType.PONG
        override fun writePayload(w: ByteWriter) {
            w.u32(id).u64(t0).u64(t1).u64(t2)
        }
    }

    data class Status(
        val flags: Int,
        val bitrateKbps: Long,
        val fps10: Int,
        val depthFps10: Int,
        val encodeMs10: Int,
        val depthMs10: Int,
    ) : ControlMessage() {
        override val type get() = ControlType.STATUS
        override fun writePayload(w: ByteWriter) {
            w.u16(flags).u16(0).u32(bitrateKbps).u16(fps10).u16(depthFps10).u16(encodeMs10).u16(depthMs10)
        }

        val hasScreenRecording get() = flags and 1 != 0
        val hasAccessibility get() = flags and 2 != 0
        val depthModelAvailable get() = flags and 4 != 0
        val depthPaused get() = flags and 8 != 0
        val screenStatic get() = flags and 16 != 0
    }

    data class PointerMove(val x: Int, val y: Int) : ControlMessage() {
        override val type get() = ControlType.POINTER_MOVE
        override fun writePayload(w: ByteWriter) {
            w.u16(x).u16(y)
        }
    }

    data class PointerMoveRel(val dx: Int, val dy: Int) : ControlMessage() {
        override val type get() = ControlType.POINTER_MOVE_REL
        override fun writePayload(w: ByteWriter) {
            w.i16(dx).i16(dy)
        }
    }

    data class PointerButton(val button: Int, val down: Boolean) : ControlMessage() {
        override val type get() = ControlType.POINTER_BUTTON
        override fun writePayload(w: ByteWriter) {
            w.u8(button).u8(if (down) 1 else 0)
        }
    }

    data class Scroll(val dx: Int, val dy: Int) : ControlMessage() {
        override val type get() = ControlType.SCROLL
        override fun writePayload(w: ByteWriter) {
            w.i16(dx).i16(dy)
        }
    }

    data class Key(val vk: Int, val down: Boolean, val modifiers: Int) : ControlMessage() {
        override val type get() = ControlType.KEY
        override fun writePayload(w: ByteWriter) {
            w.u16(vk).u8(if (down) 1 else 0).u8(modifiers)
        }
    }

    data class Text(val text: String) : ControlMessage() {
        override val type get() = ControlType.TEXT
        override fun writePayload(w: ByteWriter) {
            w.string(text, DreamaProtocol.MAX_TEXT_BYTES)
        }
    }

    data class Modifiers(val modifiers: Int) : ControlMessage() {
        override val type get() = ControlType.MODIFIERS
        override fun writePayload(w: ByteWriter) {
            w.u8(modifiers)
        }
    }

    data class Bye(val reason: Int, val message: String) : ControlMessage() {
        override val type get() = ControlType.BYE
        override fun writePayload(w: ByteWriter) {
            w.u8(reason).string(Utf8.truncate(message, DreamaProtocol.MAX_STRING_BYTES))
        }
    }

    /** A type this build does not know (including reserved stage 2/3 ranges); callers skip it. */
    data class Unknown(override val type: Int, val payloadSize: Int) : ControlMessage() {
        override fun writePayload(w: ByteWriter) = throw UnsupportedOperationException("unknown type")
    }
}

object ControlType {
    const val HELLO = 0x01
    const val HELLO_ACK = 0x02
    const val PAIR_START = 0x08
    const val PAIR_READY = 0x09
    const val PAIR_COMMIT_C = 0x0A
    const val PAIR_COMMIT_H = 0x0B
    const val PAIR_REVEAL_C = 0x0C
    const val PAIR_REVEAL_H = 0x0D
    const val PAIR_DONE = 0x0E
    const val PAIR_RESULT = 0x0F
    const val START_STREAM = 0x10
    const val STREAM_STARTED = 0x11
    const val STOP_STREAM = 0x12
    const val SET_STREAM_PARAMS = 0x14
    const val REQUEST_KEYFRAME = 0x15
    const val PING = 0x20
    const val PONG = 0x21
    const val STATUS = 0x30
    const val POINTER_MOVE = 0x40
    const val POINTER_MOVE_REL = 0x41
    const val POINTER_BUTTON = 0x42
    const val SCROLL = 0x43
    const val KEY = 0x44
    const val TEXT = 0x45
    const val MODIFIERS = 0x46
    const val BYE = 0x7F
}

/** BYE reasons (spec "BYE"). */
object ByeReason {
    const val NORMAL = 0
    const val VERSION_MISMATCH = 1
    const val NOT_PAIRED = 2
    const val PROTOCOL_ERROR = 3
    const val HOST_EXITING = 4
    const val TOO_MANY_CONNECTIONS = 5
}

/**
 * PAIR_RESULT result codes (spec "配对"). The decoder takes any u8; [PairingOutcome.fromResult] maps the
 * ones it knows and calls anything else a protocol error.
 */
object PairResultCode {
    const val OK = 0
    const val WRONG_PIN = 1
    const val TIMED_OUT = 2
    /** Busy, rate limited, or the Mac could not save the record; retryAfterSec says when to try again. */
    const val BUSY = 3
    const val REJECTED = 4
    /** Pairing is not open on the Mac (menu 「配对新头显…」 opens it for 120 s); answers PAIR_START. */
    const val PAIRING_CLOSED = 5
}

/** STOP_STREAM reasons. */
object StopReason {
    const val NORMAL = 0
    const val CAPTURE_FAILED = 1
    const val ENCODE_FAILED = 2
    const val REPLACED = 3
    const val MEDIA_TIMEOUT = 4
}

object ControlCodec {
    /** Minimum payload sizes from the spec, per known type. */
    private val MIN_PAYLOAD = mapOf(
        ControlType.HELLO to 14,
        ControlType.HELLO_ACK to 18,
        ControlType.PAIR_START to 2,
        ControlType.PAIR_READY to 3,
        ControlType.PAIR_COMMIT_C to 33,
        ControlType.PAIR_COMMIT_H to 33,
        ControlType.PAIR_REVEAL_C to 17,
        ControlType.PAIR_REVEAL_H to 17,
        ControlType.PAIR_DONE to 1,
        ControlType.PAIR_RESULT to 3,
        ControlType.START_STREAM to 30,
        ControlType.STREAM_STARTED to 76,
        ControlType.STOP_STREAM to 1,
        ControlType.SET_STREAM_PARAMS to 20,
        ControlType.REQUEST_KEYFRAME to 8,
        ControlType.PING to 12,
        ControlType.PONG to 28,
        ControlType.STATUS to 16,
        ControlType.POINTER_MOVE to 4,
        ControlType.POINTER_MOVE_REL to 4,
        ControlType.POINTER_BUTTON to 2,
        ControlType.SCROLL to 4,
        ControlType.KEY to 4,
        ControlType.TEXT to 2,
        ControlType.MODIFIERS to 1,
        ControlType.BYE to 3,
    )

    fun minPayload(type: Int): Int? = MIN_PAYLOAD[type]

    /** Encodes a full frame: u32 length (type + payload) + u8 type + payload. */
    fun frame(msg: ControlMessage): ByteArray {
        val payload = ByteWriter(64).also { msg.writePayload(it) }.toByteArray()
        val length = payload.size + 1
        require(length <= DreamaProtocol.MAX_CONTROL_LENGTH) { "control message too large: $length" }
        return ByteWriter(payload.size + 5).u32(length.toLong()).u8(msg.type).raw(payload).toByteArray()
    }

    /** Decodes a payload of [type]. Unknown types yield [ControlMessage.Unknown]. */
    fun decode(type: Int, buf: ByteArray, off: Int, len: Int): ControlMessage {
        val min = MIN_PAYLOAD[type] ?: return ControlMessage.Unknown(type, len)
        if (len < min) throw ProtocolException("type 0x${Integer.toHexString(type)} payload $len < $min")
        val r = ByteReader(buf, off, len)
        return when (type) {
            ControlType.HELLO -> {
                checkMagic(r.u32())
                ControlMessage.Hello(r.u16(), r.u16(), r.u32(), r.string())
            }
            ControlType.HELLO_ACK -> {
                checkMagic(r.u32())
                val version = r.u16()
                val caps = r.u32()
                val paired = r.u8() == 1
                r.u8()
                ControlMessage.HelloAck(version, caps, paired, r.string(), r.string(), r.string())
            }
            ControlType.PAIR_START -> ControlMessage.PairStart(r.string())
            ControlType.PAIR_READY -> ControlMessage.PairReady(r.u8(), r.u16())
            ControlType.PAIR_COMMIT_C, ControlType.PAIR_COMMIT_H ->
                ControlMessage.PairCommit(type, r.u8(), r.bytes(DreamaProtocol.PAIR_COMMIT_BYTES))
            ControlType.PAIR_REVEAL_C, ControlType.PAIR_REVEAL_H ->
                ControlMessage.PairReveal(type, r.u8(), r.bytes(DreamaProtocol.PAIR_NONCE_BYTES))
            ControlType.PAIR_DONE -> ControlMessage.PairDone(r.u8())
            ControlType.PAIR_RESULT -> ControlMessage.PairResult(r.u8(), r.u16())
            ControlType.START_STREAM -> {
                val vc = r.u8(); val ac = r.u8(); val flags = r.u8(); r.u8()
                ControlMessage.StartStream(
                    vc, ac, flags, r.u16(), r.u16(), r.u16(), r.u32(), r.u32(),
                    r.u16(), r.u16(), r.u16(), r.u8(), r.u8(),
                ).also { r.u32() }
            }
            ControlType.STREAM_STARTED -> {
                val sessionId = r.u32()
                val port = r.u16()
                val key = r.bytes(DreamaProtocol.MEDIA_KEY_BYTES)
                val vc = r.u8(); val ac = r.u8()
                val w = r.u16(); val h = r.u16(); val fps = r.u16()
                val bitrate = r.u32()
                val dw = r.u32(); val dh = r.u32()
                val rate = r.u32()
                val ch = r.u8(); r.u8()
                val frameSamples = r.u16()
                val depthW = r.u16(); val depthH = r.u16(); val depthFps = r.u16()
                val depthKind = r.u8(); val depthCodec = r.u8()
                val config = r.lengthPrefixed()
                ControlMessage.StreamStarted(
                    sessionId, port, key, vc, ac, w, h, fps, bitrate, dw, dh, rate, ch, frameSamples,
                    depthW, depthH, depthFps, depthKind, depthCodec, config,
                )
            }
            ControlType.STOP_STREAM -> ControlMessage.StopStream(r.u8())
            ControlType.SET_STREAM_PARAMS -> {
                val bitrate = r.u32(); val fps = r.u16(); val dfps = r.u16(); val flags = r.u8()
                r.u8(); r.u16()
                ControlMessage.SetStreamParams(bitrate, fps, dfps, flags, r.f32(), r.f32())
            }
            ControlType.REQUEST_KEYFRAME -> ControlMessage.RequestKeyframe(r.u32(), r.u32())
            ControlType.PING -> ControlMessage.Ping(r.u32(), r.u64())
            ControlType.PONG -> ControlMessage.Pong(r.u32(), r.u64(), r.u64(), r.u64())
            ControlType.STATUS -> {
                val flags = r.u16(); r.u16()
                ControlMessage.Status(flags, r.u32(), r.u16(), r.u16(), r.u16(), r.u16())
            }
            ControlType.POINTER_MOVE -> ControlMessage.PointerMove(r.u16(), r.u16())
            ControlType.POINTER_MOVE_REL -> ControlMessage.PointerMoveRel(r.i16(), r.i16())
            ControlType.POINTER_BUTTON -> ControlMessage.PointerButton(r.u8(), r.u8() == 1)
            ControlType.SCROLL -> ControlMessage.Scroll(r.i16(), r.i16())
            ControlType.KEY -> ControlMessage.Key(r.u16(), r.u8() == 1, r.u8())
            ControlType.TEXT -> ControlMessage.Text(r.string(DreamaProtocol.MAX_TEXT_BYTES))
            ControlType.MODIFIERS -> ControlMessage.Modifiers(r.u8())
            ControlType.BYE -> ControlMessage.Bye(r.u8(), r.string())
            else -> ControlMessage.Unknown(type, len)
        }
    }

    private fun checkMagic(m: Long) {
        if (m != DreamaProtocol.MAGIC) throw ProtocolException("bad magic 0x${java.lang.Long.toHexString(m)}")
    }
}

/**
 * Streaming decoder for control frames over arbitrarily chunked TCP reads.
 * Holds at most one partial frame (≤ 65 536 bytes + 4); a length outside 1..65536 throws.
 */
class ControlFrameDecoder {
    private val header = ByteArray(4)
    private var headerFill = 0
    private var frame: ByteArray? = null
    private var frameFill = 0

    /** Feeds bytes and returns every message completed by them, in order. */
    fun feed(buf: ByteArray, off: Int = 0, len: Int = buf.size - off): List<ControlMessage> {
        var out: MutableList<ControlMessage>? = null
        var p = off
        val end = off + len
        while (p < end) {
            val f = frame
            if (f == null) {
                val n = minOf(4 - headerFill, end - p)
                System.arraycopy(buf, p, header, headerFill, n)
                headerFill += n; p += n
                if (headerFill == 4) {
                    val length = ByteReader(header).u32()
                    if (length < 1 || length > DreamaProtocol.MAX_CONTROL_LENGTH) {
                        throw ProtocolException("control length out of range: $length")
                    }
                    frame = ByteArray(length.toInt())
                    frameFill = 0
                    headerFill = 0
                }
            } else {
                val n = minOf(f.size - frameFill, end - p)
                System.arraycopy(buf, p, f, frameFill, n)
                frameFill += n; p += n
                if (frameFill == f.size) {
                    frame = null
                    val msg = ControlCodec.decode(f[0].toInt() and 0xFF, f, 1, f.size - 1)
                    if (out == null) out = ArrayList(2)
                    out.add(msg)
                }
            }
        }
        return out ?: emptyList()
    }

    /** True when a frame is partially buffered (the peer closed mid-message). */
    val hasPartial: Boolean get() = headerFill != 0 || frame != null
}
