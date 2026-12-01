/**
 * Bounded host-side Protobuf wire decoder matching Android `PluginProtobuf.kt` 1:1.
 * Supports generic wire decoding (varint=0, fixed64=1, length-delimited=2, fixed32=5)
 * and direct Bilibili `DmSegMobileReply` (`seg.so`) decoding.
 */

export const WIRE_VARINT = 0;
export const WIRE_FIXED64 = 1;
export const WIRE_LENGTH_DELIMITED = 2;
export const WIRE_FIXED32 = 5;

export const MAX_INPUT_BYTES = 8 * 1024 * 1024;
export const MAX_FIELDS = 100_000;
export const MAX_BILI_DM_ELEMS = 50_000;

const MAX_SAFE_BIGINT = BigInt(Number.MAX_SAFE_INTEGER);

function readVarint(buf, start, end) {
  let result = 0n;
  let shift = 0n;
  let pos = start;
  while (pos < end) {
    const b = buf[pos++];
    if (shift === 63n && (b & 0x7e) !== 0) {
      throw new Error(`Malformed protobuf varint overflow at offset ${pos - 1}`);
    }
    result |= BigInt(b & 0x7f) << shift;
    if ((b & 0x80) === 0) {
      return [result, pos];
    }
    shift += 7n;
    if (shift > 63n) {
      throw new Error(`Malformed protobuf varint (>10 bytes) at offset ${start}`);
    }
  }
  throw new Error(`Truncated protobuf varint at offset ${start}`);
}

function readFixed32Le(buf, offset) {
  return (
    (buf[offset] |
      (buf[offset + 1] << 8) |
      (buf[offset + 2] << 16) |
      (buf[offset + 3] << 24)) >>> 0
  );
}

function readFixed64Le(buf, offset) {
  const lo = BigInt(readFixed32Le(buf, offset));
  const hi = BigInt(readFixed32Le(buf, offset + 4));
  return lo | (hi << 32n);
}

function skipField(buf, start, end, wireType) {
  if (wireType === WIRE_VARINT) {
    return readVarint(buf, start, end)[1];
  }
  if (wireType === WIRE_FIXED64) {
    if (start + 8 > end) throw new Error(`Truncated protobuf fixed64 at offset ${start}`);
    return start + 8;
  }
  if (wireType === WIRE_LENGTH_DELIMITED) {
    const [lenBig, p] = readVarint(buf, start, end);
    const len = Number(lenBig);
    if (lenBig < 0n || lenBig > BigInt(end - p)) {
      throw new Error(`Truncated protobuf length-delimited field at offset ${p}`);
    }
    return p + len;
  }
  if (wireType === WIRE_FIXED32) {
    if (start + 4 > end) throw new Error(`Truncated protobuf fixed32 at offset ${start}`);
    return start + 4;
  }
  throw new Error(`Unsupported protobuf wireType: ${wireType}`);
}

function bigIntToJsValue(v) {
  if (v >= 0n && v <= MAX_SAFE_BIGINT) return Number(v);
  return v.toString(10);
}

export function decodeProtobuf(input) {
  const buf = Buffer.isBuffer(input) ? input : Buffer.from(input);
  if (buf.length > MAX_INPUT_BYTES) {
    throw new Error(`Protobuf payload exceeds ${MAX_INPUT_BYTES / (1024 * 1024)} MB limit`);
  }
  const out = [];
  let pos = 0;
  const end = buf.length;
  while (pos < end) {
    if (out.length >= MAX_FIELDS) {
      throw new Error(`Protobuf field count exceeds limit (${MAX_FIELDS})`);
    }
    const [tag, nextPos] = readVarint(buf, pos, end);
    pos = nextPos;
    const wireType = Number(tag & 0x7n);
    const fieldBig = tag >> 3n;
    if (fieldBig <= 0n || fieldBig > 0x7fffffffn) {
      throw new Error(`Invalid protobuf field number: ${fieldBig.toString()}`);
    }
    const field = Number(fieldBig);
    if (wireType === WIRE_VARINT) {
      const [v, p] = readVarint(buf, pos, end);
      pos = p;
      out.push({ field, wireType: WIRE_VARINT, value: bigIntToJsValue(v) });
    } else if (wireType === WIRE_FIXED64) {
      if (pos + 8 > end) throw new Error(`Truncated protobuf fixed64 at offset ${pos}`);
      const v = readFixed64Le(buf, pos);
      pos += 8;
      out.push({ field, wireType: WIRE_FIXED64, value: bigIntToJsValue(v) });
    } else if (wireType === WIRE_LENGTH_DELIMITED) {
      const [lenBig, p] = readVarint(buf, pos, end);
      pos = p;
      if (lenBig < 0n || lenBig > BigInt(end - pos)) {
        throw new Error(`Truncated protobuf length-delimited field ${field} (len=${lenBig.toString()})`);
      }
      const len = Number(lenBig);
      const slice = Uint8Array.from(buf.subarray(pos, pos + len));
      pos += len;
      out.push({ field, wireType: WIRE_LENGTH_DELIMITED, value: slice });
    } else if (wireType === WIRE_FIXED32) {
      if (pos + 4 > end) throw new Error(`Truncated protobuf fixed32 at offset ${pos}`);
      const v = readFixed32Le(buf, pos);
      pos += 4;
      out.push({ field, wireType: WIRE_FIXED32, value: v });
    } else {
      throw new Error(`Unsupported protobuf wireType: ${wireType}`);
    }
  }
  return out;
}

export function decodeProtobufToWireJson(input) {
  const fields = decodeProtobuf(input);
  const wire = fields.map((f) => {
    if (f.wireType === WIRE_LENGTH_DELIMITED) {
      return {
        field: f.field,
        wireType: WIRE_LENGTH_DELIMITED,
        valueBase64: Buffer.from(f.value).toString('base64'),
      };
    }
    return { field: f.field, wireType: f.wireType, value: f.value };
  });
  return JSON.stringify(wire);
}

function parseBiliDmElem(buf, start, end) {
  let pos = start;
  let idBig = null;
  let idStr = null;
  let timeMs = 0;
  let mode = 1;
  let fontSize = 25;
  let color = 0xffffff;
  let text = null;
  let weight = null;

  while (pos < end) {
    const [tag, nextPos] = readVarint(buf, pos, end);
    pos = nextPos;
    const wireType = Number(tag & 0x7n);
    const fieldNum = tag >> 3n;
    if (fieldNum <= 0n) {
      throw new Error(`Invalid protobuf field number in DanmakuElem: ${fieldNum.toString()}`);
    }
    if (fieldNum === 1n && wireType === WIRE_VARINT) {
      const [v, p] = readVarint(buf, pos, end);
      pos = p;
      idBig = v;
    } else if (fieldNum === 2n && wireType === WIRE_VARINT) {
      const [v, p] = readVarint(buf, pos, end);
      pos = p;
      // Treat as signed 64-bit / clamp negative progress to 0
      const signed = v >= (1n << 63n) ? 0n : v;
      timeMs = signed > MAX_SAFE_BIGINT ? Number.MAX_SAFE_INTEGER : Number(signed);
    } else if (fieldNum === 3n && wireType === WIRE_VARINT) {
      const [v, p] = readVarint(buf, pos, end);
      pos = p;
      mode = Number(v & 0xffffffffn) | 0;
    } else if (fieldNum === 4n && wireType === WIRE_VARINT) {
      const [v, p] = readVarint(buf, pos, end);
      pos = p;
      fontSize = Number(v & 0xffffffffn) | 0;
    } else if (fieldNum === 5n && wireType === WIRE_VARINT) {
      const [v, p] = readVarint(buf, pos, end);
      pos = p;
      color = Number(v & 0xffffffn);
    } else if (fieldNum === 7n && wireType === WIRE_LENGTH_DELIMITED) {
      const [lenBig, p] = readVarint(buf, pos, end);
      pos = p;
      if (lenBig < 0n || lenBig > BigInt(end - pos)) {
        throw new Error(`Truncated DanmakuElem.content at offset ${pos}`);
      }
      const len = Number(lenBig);
      text = buf.toString('utf8', pos, pos + len);
      pos += len;
    } else if (fieldNum === 9n && wireType === WIRE_VARINT) {
      const [v, p] = readVarint(buf, pos, end);
      pos = p;
      weight = Number(v & 0xffffffffn) | 0;
    } else if (fieldNum === 12n && wireType === WIRE_LENGTH_DELIMITED) {
      const [lenBig, p] = readVarint(buf, pos, end);
      pos = p;
      if (lenBig < 0n || lenBig > BigInt(end - pos)) {
        throw new Error(`Truncated DanmakuElem.idStr at offset ${pos}`);
      }
      const len = Number(lenBig);
      idStr = buf.toString('utf8', pos, pos + len);
      pos += len;
    } else {
      pos = skipField(buf, pos, end, wireType);
    }
  }

  if (!text) return null;
  const resolvedIdStr = idStr || (idBig !== null ? idBig.toString(10) : null);
  const item = { timeMs, mode, fontSize, color, text };
  if (resolvedIdStr !== null) item.idStr = resolvedIdStr;
  if (weight !== null) item.weight = weight;
  return item;
}

export function decodeBiliDmSeg(input) {
  const buf = Buffer.isBuffer(input) ? input : Buffer.from(input);
  if (buf.length > MAX_INPUT_BYTES) {
    throw new Error(`DmSegMobileReply payload exceeds ${MAX_INPUT_BYTES / (1024 * 1024)} MB limit`);
  }
  const out = [];
  let pos = 0;
  const end = buf.length;
  while (pos < end) {
    const [tag, nextPos] = readVarint(buf, pos, end);
    pos = nextPos;
    const wireType = Number(tag & 0x7n);
    const fieldNum = tag >> 3n;
    if (fieldNum <= 0n) {
      throw new Error(`Invalid protobuf field number: ${fieldNum.toString()}`);
    }
    if (fieldNum === 1n && wireType === WIRE_LENGTH_DELIMITED) {
      const [lenBig, p] = readVarint(buf, pos, end);
      pos = p;
      if (lenBig < 0n || lenBig > BigInt(end - pos)) {
        throw new Error(`Truncated DanmakuElem at offset ${pos} (len=${lenBig.toString()})`);
      }
      const elemEnd = pos + Number(lenBig);
      if (out.length < MAX_BILI_DM_ELEMS) {
        const elem = parseBiliDmElem(buf, pos, elemEnd);
        if (elem) out.push(elem);
      }
      pos = elemEnd;
    } else {
      pos = skipField(buf, pos, end, wireType);
    }
  }
  return out;
}
