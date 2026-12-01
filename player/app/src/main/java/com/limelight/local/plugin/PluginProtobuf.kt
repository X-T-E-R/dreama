package com.limelight.local.plugin

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Single decoded Protobuf wire-format field returned by `ctx.protobuf.decode(bytes)`.
 */
data class ProtobufWireField(
    val field: Int,
    val wireType: Int,
    val varintValue: Long? = null,
    val fixed64Value: Long? = null,
    val fixed32Value: Long? = null,
    val bytesValue: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ProtobufWireField) return false
        return field == other.field &&
            wireType == other.wireType &&
            varintValue == other.varintValue &&
            fixed64Value == other.fixed64Value &&
            fixed32Value == other.fixed32Value &&
            (bytesValue contentEquals other.bytesValue)
    }

    override fun hashCode(): Int {
        var result = field
        result = 31 * result + wireType
        result = 31 * result + (varintValue?.hashCode() ?: 0)
        result = 31 * result + (fixed64Value?.hashCode() ?: 0)
        result = 31 * result + (fixed32Value?.hashCode() ?: 0)
        result = 31 * result + (bytesValue?.contentHashCode() ?: 0)
        return result
    }
}

/**
 * Single decoded Bilibili `DanmakuElem` from `DmSegMobileReply` returned by
 * `ctx.protobuf.decodeBiliDmSeg(bytes)`.
 */
data class BiliDmSegElem(
    val timeMs: Long,
    val mode: Int,
    val fontSize: Int,
    val color: Int,
    val text: String,
    val idStr: String? = null,
    val weight: Int? = null,
)

/**
 * Bounded host-side Protobuf wire decoder (`ctx.protobuf`) providing:
 * 1. Generic wire-format decoding (`decode`) for varint (0), fixed64 (1),
 *    length-delimited (2), and fixed32 (5) fields with strict input & field bounds.
 * 2. Fast zero-JS-allocation Bilibili `DmSegMobileReply` decoding (`decodeBiliDmSeg`)
 *    so a 6-minute `seg.so` segment decodes in <2 ms on the host without bloating QuickJS heap.
 */
object PluginProtobuf {
    const val WIRE_VARINT = 0
    const val WIRE_FIXED64 = 1
    const val WIRE_LENGTH_DELIMITED = 2
    const val WIRE_FIXED32 = 5

    const val MAX_INPUT_BYTES = 8 * 1024 * 1024
    const val MAX_FIELDS = 100_000
    const val MAX_BILI_DM_ELEMS = 50_000

    private const val JS_MAX_SAFE_INTEGER = 9_007_199_254_740_991L // 2^53 - 1

    fun decode(bytes: ByteArray): List<ProtobufWireField> {
        require(bytes.size <= MAX_INPUT_BYTES) {
            "Protobuf payload exceeds ${MAX_INPUT_BYTES / (1024 * 1024)} MB limit"
        }
        val out = ArrayList<ProtobufWireField>()
        var pos = 0
        val end = bytes.size
        while (pos < end) {
            if (out.size >= MAX_FIELDS) {
                throw IllegalArgumentException("Protobuf field count exceeds limit ($MAX_FIELDS)")
            }
            val (tag, nextPos) = readVarint(bytes, pos, end)
            pos = nextPos
            val wireType = (tag and 0x7L).toInt()
            val fieldNumLong = tag ushr 3
            if (fieldNumLong <= 0L || fieldNumLong > Int.MAX_VALUE.toLong()) {
                throw IllegalArgumentException("Invalid protobuf field number: $fieldNumLong")
            }
            val fieldNum = fieldNumLong.toInt()
            when (wireType) {
                WIRE_VARINT -> {
                    val (v, p) = readVarint(bytes, pos, end)
                    pos = p
                    out.add(ProtobufWireField(field = fieldNum, wireType = WIRE_VARINT, varintValue = v))
                }
                WIRE_FIXED64 -> {
                    if (pos + 8 > end) throw IllegalArgumentException("Truncated protobuf fixed64 at offset $pos")
                    val v = readFixed64Le(bytes, pos)
                    pos += 8
                    out.add(ProtobufWireField(field = fieldNum, wireType = WIRE_FIXED64, fixed64Value = v))
                }
                WIRE_LENGTH_DELIMITED -> {
                    val (lenLong, p) = readVarint(bytes, pos, end)
                    pos = p
                    if (lenLong < 0L || lenLong > (end - pos).toLong()) {
                        throw IllegalArgumentException("Truncated protobuf length-delimited field $fieldNum (len=$lenLong)")
                    }
                    val len = lenLong.toInt()
                    val slice = bytes.copyOfRange(pos, pos + len)
                    pos += len
                    out.add(ProtobufWireField(field = fieldNum, wireType = WIRE_LENGTH_DELIMITED, bytesValue = slice))
                }
                WIRE_FIXED32 -> {
                    if (pos + 4 > end) throw IllegalArgumentException("Truncated protobuf fixed32 at offset $pos")
                    val v = readFixed32Le(bytes, pos)
                    pos += 4
                    out.add(ProtobufWireField(field = fieldNum, wireType = WIRE_FIXED32, fixed32Value = v))
                }
                else -> throw IllegalArgumentException("Unsupported protobuf wireType: $wireType")
            }
        }
        return out
    }

    fun decodeToWireJson(bytes: ByteArray): String {
        val fields = decode(bytes)
        return buildJsonArray {
            for (f in fields) {
                add(
                    buildJsonObject {
                        put("field", f.field)
                        put("wireType", f.wireType)
                        when (f.wireType) {
                            WIRE_VARINT -> putUnsignedLongAsJsValue(f.varintValue ?: 0L)
                            WIRE_FIXED64 -> putUnsignedLongAsJsValue(f.fixed64Value ?: 0L)
                            WIRE_FIXED32 -> put("value", f.fixed32Value ?: 0L)
                            WIRE_LENGTH_DELIMITED -> {
                                val raw = f.bytesValue ?: ByteArray(0)
                                put("valueBase64", PluginCrypto.base64Encode(raw))
                            }
                        }
                    },
                )
            }
        }.toString()
    }

    /**
     * Decodes Bilibili `DmSegMobileReply` (`seg.so`):
     * Top-level field `1` (repeated length-delimited `DanmakuElem`):
     * - `1`: id (int64)
     * - `2`: progress (int32 ms -> `timeMs`)
     * - `3`: mode (int32 -> `mode`, default 1)
     * - `4`: fontsize (int32 -> `fontSize`, default 25)
     * - `5`: color (uint32 RGB24 -> `color`, default 0xFFFFFF)
     * - `7`: content (UTF-8 string -> `text`)
     * - `9`: weight (int32 -> `weight`)
     * - `12`: idStr (UTF-8 string -> `idStr`, fallback to unsigned decimal `id`)
     */
    fun decodeBiliDmSeg(bytes: ByteArray): List<BiliDmSegElem> {
        require(bytes.size <= MAX_INPUT_BYTES) {
            "DmSegMobileReply payload exceeds ${MAX_INPUT_BYTES / (1024 * 1024)} MB limit"
        }
        val out = ArrayList<BiliDmSegElem>(minOf(bytes.size / 32, 2048))
        var pos = 0
        val end = bytes.size
        while (pos < end) {
            val (tag, nextPos) = readVarint(bytes, pos, end)
            pos = nextPos
            val wireType = (tag and 0x7L).toInt()
            val fieldNum = tag ushr 3
            if (fieldNum <= 0L) {
                throw IllegalArgumentException("Invalid protobuf field number: $fieldNum")
            }
            if (fieldNum == 1L && wireType == WIRE_LENGTH_DELIMITED) {
                val (lenLong, p) = readVarint(bytes, pos, end)
                pos = p
                if (lenLong < 0L || lenLong > (end - pos).toLong()) {
                    throw IllegalArgumentException("Truncated DanmakuElem at offset $pos (len=$lenLong)")
                }
                val elemEnd = pos + lenLong.toInt()
                if (out.size < MAX_BILI_DM_ELEMS) {
                    parseBiliDmElem(bytes, pos, elemEnd)?.let(out::add)
                }
                pos = elemEnd
            } else {
                pos = skipField(bytes, pos, end, wireType)
            }
        }
        return out
    }

    fun decodeBiliDmSegToJson(bytes: ByteArray): String {
        val elems = decodeBiliDmSeg(bytes)
        return buildJsonArray {
            for (e in elems) {
                add(
                    buildJsonObject {
                        put("timeMs", e.timeMs)
                        put("mode", e.mode)
                        put("fontSize", e.fontSize)
                        put("color", e.color)
                        put("text", e.text)
                        if (e.idStr != null) put("idStr", e.idStr)
                        if (e.weight != null) put("weight", e.weight)
                    },
                )
            }
        }.toString()
    }

    private fun parseBiliDmElem(bytes: ByteArray, start: Int, end: Int): BiliDmSegElem? {
        var pos = start
        var idLong: Long? = null
        var idStr: String? = null
        var progressMs = 0L
        var mode = 1
        var fontSize = 25
        var color = 0xFFFFFF
        var text: String? = null
        var weight: Int? = null

        while (pos < end) {
            val (tag, nextPos) = readVarint(bytes, pos, end)
            pos = nextPos
            val wireType = (tag and 0x7L).toInt()
            val fieldNum = tag ushr 3
            if (fieldNum <= 0L) {
                throw IllegalArgumentException("Invalid protobuf field number in DanmakuElem: $fieldNum")
            }
            when {
                fieldNum == 1L && wireType == WIRE_VARINT -> {
                    val (v, p) = readVarint(bytes, pos, end)
                    pos = p
                    idLong = v
                }
                fieldNum == 2L && wireType == WIRE_VARINT -> {
                    val (v, p) = readVarint(bytes, pos, end)
                    pos = p
                    progressMs = v.coerceAtLeast(0L)
                }
                fieldNum == 3L && wireType == WIRE_VARINT -> {
                    val (v, p) = readVarint(bytes, pos, end)
                    pos = p
                    mode = v.toInt()
                }
                fieldNum == 4L && wireType == WIRE_VARINT -> {
                    val (v, p) = readVarint(bytes, pos, end)
                    pos = p
                    fontSize = v.toInt()
                }
                fieldNum == 5L && wireType == WIRE_VARINT -> {
                    val (v, p) = readVarint(bytes, pos, end)
                    pos = p
                    color = (v and 0xFFFFFFL).toInt()
                }
                fieldNum == 7L && wireType == WIRE_LENGTH_DELIMITED -> {
                    val (lenLong, p) = readVarint(bytes, pos, end)
                    pos = p
                    if (lenLong < 0L || lenLong > (end - pos).toLong()) {
                        throw IllegalArgumentException("Truncated DanmakuElem.content at offset $pos")
                    }
                    val len = lenLong.toInt()
                    text = String(bytes, pos, len, Charsets.UTF_8)
                    pos += len
                }
                fieldNum == 9L && wireType == WIRE_VARINT -> {
                    val (v, p) = readVarint(bytes, pos, end)
                    pos = p
                    weight = v.toInt()
                }
                fieldNum == 12L && wireType == WIRE_LENGTH_DELIMITED -> {
                    val (lenLong, p) = readVarint(bytes, pos, end)
                    pos = p
                    if (lenLong < 0L || lenLong > (end - pos).toLong()) {
                        throw IllegalArgumentException("Truncated DanmakuElem.idStr at offset $pos")
                    }
                    val len = lenLong.toInt()
                    idStr = String(bytes, pos, len, Charsets.UTF_8)
                    pos += len
                }
                else -> {
                    pos = skipField(bytes, pos, end, wireType)
                }
            }
        }
        val content = text?.takeIf { it.isNotEmpty() } ?: return null
        val resolvedIdStr = idStr?.takeIf { it.isNotEmpty() }
            ?: idLong?.let { java.lang.Long.toUnsignedString(it) }
        return BiliDmSegElem(
            timeMs = progressMs,
            mode = mode,
            fontSize = fontSize,
            color = color,
            text = content,
            idStr = resolvedIdStr,
            weight = weight,
        )
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putUnsignedLongAsJsValue(raw: Long) {
        if (raw in 0L..JS_MAX_SAFE_INTEGER) {
            put("value", raw)
        } else {
            put("value", JsonPrimitive(java.lang.Long.toUnsignedString(raw)))
        }
    }

    private fun skipField(bytes: ByteArray, start: Int, end: Int, wireType: Int): Int = when (wireType) {
        WIRE_VARINT -> readVarint(bytes, start, end).second
        WIRE_FIXED64 -> {
            if (start + 8 > end) throw IllegalArgumentException("Truncated protobuf fixed64 at offset $start")
            start + 8
        }
        WIRE_LENGTH_DELIMITED -> {
            val (lenLong, p) = readVarint(bytes, start, end)
            if (lenLong < 0L || lenLong > (end - p).toLong()) {
                throw IllegalArgumentException("Truncated protobuf length-delimited field at offset $p")
            }
            p + lenLong.toInt()
        }
        WIRE_FIXED32 -> {
            if (start + 4 > end) throw IllegalArgumentException("Truncated protobuf fixed32 at offset $start")
            start + 4
        }
        else -> throw IllegalArgumentException("Unsupported protobuf wireType: $wireType")
    }

    private fun readVarint(bytes: ByteArray, start: Int, end: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < end) {
            val b = bytes[pos++].toInt() and 0xFF
            if (shift == 63 && (b and 0x7E) != 0) {
                throw IllegalArgumentException("Malformed protobuf varint overflow at offset ${pos - 1}")
            }
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                return result to pos
            }
            shift += 7
            if (shift > 63) {
                throw IllegalArgumentException("Malformed protobuf varint (>10 bytes) at offset $start")
            }
        }
        throw IllegalArgumentException("Truncated protobuf varint at offset $start")
    }

    private fun readFixed32Le(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

    private fun readFixed64Le(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24) or
            ((bytes[offset + 4].toLong() and 0xFFL) shl 32) or
            ((bytes[offset + 5].toLong() and 0xFFL) shl 40) or
            ((bytes[offset + 6].toLong() and 0xFFL) shl 48) or
            ((bytes[offset + 7].toLong() and 0xFFL) shl 56)
}
