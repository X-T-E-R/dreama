import crypto from 'node:crypto';
import zlib from 'node:zlib';

const MAX_RANDOM_BYTES = 65_536;
export const MAX_DECOMPRESSED_BYTES = 8 * 1024 * 1024;
export const MAX_COMPRESSED_INPUT_BYTES = 8 * 1024 * 1024;

function looksLikeZlibHeader(buf) {
  if (!buf || buf.length < 2) return false;
  const cmf = buf[0];
  const flg = buf[1];
  const cm = cmf & 0x0f;
  const cinfo = cmf >>> 4;
  return cm === 8 && cinfo <= 7 && (((cmf << 8) | flg) % 31 === 0);
}

function validateDecompressInputs(buf, maxOutputBytes) {
  if (!Number.isInteger(maxOutputBytes) || maxOutputBytes < 1 || maxOutputBytes > MAX_DECOMPRESSED_BYTES) {
    throw new Error(`maxOutputBytes must be in 1..${MAX_DECOMPRESSED_BYTES}`);
  }
  if (!buf || buf.length === 0) {
    throw new Error('Compressed input must not be empty');
  }
  if (buf.length > MAX_COMPRESSED_INPUT_BYTES) {
    throw new Error(`Compressed input exceeds ${MAX_COMPRESSED_INPUT_BYTES / (1024 * 1024)} MB limit`);
  }
}

function mapZlibError(err, kind, maxOutputBytes) {
  if (err && (err.code === 'ERR_BUFFER_TOO_LARGE' || /Cannot create a Buffer larger than|maxOutputLength/i.test(String(err.message)))) {
    const limitErr = new Error(`Decompressed ${kind} payload exceeds ${Math.round(maxOutputBytes / (1024 * 1024))} MB limit`);
    limitErr.code = 'DECOMPRESSION_LIMIT_EXCEEDED';
    return limitErr;
  }
  return new Error(`Invalid ${kind} stream: ${err?.message || err}`);
}

export const pluginCrypto = {
  md5(buf) {
    return crypto.createHash('md5').update(buf).digest('hex');
  },
  md5Bytes(buf) {
    return crypto.createHash('md5').update(buf).digest('hex');
  },
  sha1(buf) {
    return crypto.createHash('sha1').update(buf).digest('hex');
  },
  sha256(buf) {
    return crypto.createHash('sha256').update(buf).digest('hex');
  },
  sha256Base64(buf) {
    return crypto.createHash('sha256').update(buf).digest('base64');
  },
  inflateRaw(buf, maxOutputBytes = MAX_DECOMPRESSED_BYTES) {
    validateDecompressInputs(buf, maxOutputBytes);
    try {
      return zlib.inflateRawSync(buf, { maxOutputLength: maxOutputBytes });
    } catch (err) {
      const mapped = mapZlibError(err, 'DEFLATE', maxOutputBytes);
      if (mapped.code === 'DECOMPRESSION_LIMIT_EXCEEDED') throw mapped;
      if (looksLikeZlibHeader(buf)) {
        return pluginCrypto.inflateZlib(buf, maxOutputBytes);
      }
      throw mapped;
    }
  },
  inflateZlib(buf, maxOutputBytes = MAX_DECOMPRESSED_BYTES) {
    validateDecompressInputs(buf, maxOutputBytes);
    try {
      return zlib.inflateSync(buf, { maxOutputLength: maxOutputBytes });
    } catch (err) {
      throw mapZlibError(err, 'DEFLATE', maxOutputBytes);
    }
  },
  gunzip(buf, maxOutputBytes = MAX_DECOMPRESSED_BYTES) {
    validateDecompressInputs(buf, maxOutputBytes);
    try {
      return zlib.gunzipSync(buf, { maxOutputLength: maxOutputBytes });
    } catch (err) {
      throw mapZlibError(err, 'GZIP', maxOutputBytes);
    }
  },
  hmac(algo, keyBuf, dataBuf) {
    const norm = String(algo).toLowerCase().replace(/-/g, '');
    if (!['md5', 'sha1', 'sha256', 'sha512'].includes(norm)) {
      throw new Error(`Unsupported HMAC algorithm: ${algo}`);
    }
    return crypto.createHmac(norm, keyBuf).update(dataBuf).digest('hex');
  },
  aesEncrypt(mode, keyBuf, ivBuf, dataBuf, aadBuf = null) {
    const bits = keyBuf.length * 8;
    if (![128, 192, 256].includes(bits)) {
      throw new Error(`AES key must be 16, 24, or 32 bytes (got ${keyBuf.length})`);
    }
    const m = String(mode).toUpperCase();
    if (m === 'CBC' || m === 'AES-CBC') {
      if (ivBuf.length !== 16) throw new Error(`AES-CBC IV must be 16 bytes (got ${ivBuf.length})`);
      const cipher = crypto.createCipheriv(`aes-${bits}-cbc`, keyBuf, ivBuf);
      return Buffer.concat([cipher.update(dataBuf), cipher.final()]);
    }
    if (m === 'GCM' || m === 'AES-GCM') {
      if (ivBuf.length !== 12 && ivBuf.length !== 16) {
        throw new Error(`AES-GCM IV must be 12 or 16 bytes (got ${ivBuf.length})`);
      }
      const cipher = crypto.createCipheriv(`aes-${bits}-gcm`, keyBuf, ivBuf);
      if (aadBuf && aadBuf.length > 0) cipher.setAAD(aadBuf);
      const enc = Buffer.concat([cipher.update(dataBuf), cipher.final()]);
      const tag = cipher.getAuthTag();
      return Buffer.concat([enc, tag]);
    }
    throw new Error(`Unsupported AES mode: ${mode}`);
  },
  aesDecrypt(mode, keyBuf, ivBuf, dataBuf, aadBuf = null) {
    const bits = keyBuf.length * 8;
    if (![128, 192, 256].includes(bits)) {
      throw new Error(`AES key must be 16, 24, or 32 bytes (got ${keyBuf.length})`);
    }
    const m = String(mode).toUpperCase();
    if (m === 'CBC' || m === 'AES-CBC') {
      if (ivBuf.length !== 16) throw new Error(`AES-CBC IV must be 16 bytes (got ${ivBuf.length})`);
      const decipher = crypto.createDecipheriv(`aes-${bits}-cbc`, keyBuf, ivBuf);
      return Buffer.concat([decipher.update(dataBuf), decipher.final()]);
    }
    if (m === 'GCM' || m === 'AES-GCM') {
      if (ivBuf.length !== 12 && ivBuf.length !== 16) {
        throw new Error(`AES-GCM IV must be 12 or 16 bytes (got ${ivBuf.length})`);
      }
      if (dataBuf.length < 16) throw new Error('Invalid AES-GCM ciphertext');
      const ct = dataBuf.subarray(0, dataBuf.length - 16);
      const tag = dataBuf.subarray(dataBuf.length - 16);
      const decipher = crypto.createDecipheriv(`aes-${bits}-gcm`, keyBuf, ivBuf);
      if (aadBuf && aadBuf.length > 0) decipher.setAAD(aadBuf);
      decipher.setAuthTag(tag);
      return Buffer.concat([decipher.update(ct), decipher.final()]);
    }
    throw new Error(`Unsupported AES mode: ${mode}`);
  },
  rsaEncrypt(publicKeyPem, dataBuf, padding = 'PKCS1') {
    const pem = publicKeyPem.includes('BEGIN PUBLIC KEY')
      ? publicKeyPem
      : `-----BEGIN PUBLIC KEY-----\n${publicKeyPem.trim()}\n-----END PUBLIC KEY-----`;
    const p = String(padding || 'PKCS1').toUpperCase();
    let opts;
    if (p === 'PKCS1' || p === 'RSA/ECB/PKCS1PADDING') {
      opts = { key: pem, padding: crypto.constants.RSA_PKCS1_PADDING };
    } else if (p === 'OAEP' || p === 'OAEP-SHA256') {
      opts = { key: pem, padding: crypto.constants.RSA_PKCS1_OAEP_PADDING, oaepHash: 'sha256' };
    } else if (p === 'OAEP-SHA1') {
      opts = { key: pem, padding: crypto.constants.RSA_PKCS1_OAEP_PADDING, oaepHash: 'sha1' };
    } else {
      throw new Error(`Unsupported RSA padding: ${padding}`);
    }
    return crypto.publicEncrypt(opts, dataBuf);
  },
  randomBytes(n) {
    const len = Number(n);
    if (!Number.isInteger(len) || len < 0 || len > MAX_RANDOM_BYTES) {
      throw new Error(`randomBytes length must be in 0..${MAX_RANDOM_BYTES}`);
    }
    return crypto.randomBytes(len);
  },
  base64Encode(buf, urlSafe = false) {
    if (urlSafe) {
      return buf.toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
    }
    return buf.toString('base64');
  },
  base64Decode(str) {
    const norm = String(str).trim().replace(/-/g, '+').replace(/_/g, '/');
    return Buffer.from(norm, 'base64');
  },
  hexEncode(buf) {
    return buf.toString('hex');
  },
  hexDecode(hex) {
    const clean = String(hex).trim();
    if (clean.length % 2 !== 0 || !/^[0-9a-fA-F]*$/.test(clean)) {
      throw new Error('Invalid hex string');
    }
    return Buffer.from(clean, 'hex');
  },
};
