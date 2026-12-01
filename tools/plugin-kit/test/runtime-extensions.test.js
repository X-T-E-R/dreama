import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { test } from 'node:test';
import zlib from 'node:zlib';

import { validateMethodResult } from '../src/check.js';
import { MAX_DECOMPRESSED_BYTES, pluginCrypto } from '../src/crypto.js';
import { NetworkPolicy } from '../src/network-policy.js';
import { decodeBiliDmSeg, decodeProtobuf } from '../src/protobuf.js';
import { QuickJsPluginHost } from '../src/runtime.js';
import { validateProtocolType } from '../src/schema.js';

function encodeVarint(value) {
  let v = BigInt(value);
  const bytes = [];
  do {
    let b = Number(v & 0x7fn);
    v >>= 7n;
    if (v > 0n) b |= 0x80;
    bytes.push(b);
  } while (v > 0n);
  return Buffer.from(bytes);
}

function encodeFieldVarint(fieldNum, value) {
  return Buffer.concat([encodeVarint((BigInt(fieldNum) << 3n) | 0n), encodeVarint(value)]);
}

function encodeFieldBytes(fieldNum, payload) {
  const buf = Buffer.isBuffer(payload) ? payload : Buffer.from(payload);
  return Buffer.concat([
    encodeVarint((BigInt(fieldNum) << 3n) | 2n),
    encodeVarint(buf.length),
    buf,
  ]);
}

function encodeFieldFixed32(fieldNum, value) {
  const b = Buffer.alloc(4);
  b.writeUInt32LE(value >>> 0, 0);
  return Buffer.concat([encodeVarint((BigInt(fieldNum) << 3n) | 5n), b]);
}

function encodeFieldFixed64(fieldNum, value) {
  const b = Buffer.alloc(8);
  b.writeBigUInt64LE(BigInt(value), 0);
  return Buffer.concat([encodeVarint((BigInt(fieldNum) << 3n) | 1n), b]);
}

function buildBiliDmSeg(items) {
  const parts = [];
  for (const it of items) {
    const elemParts = [];
    if (it.id !== undefined) elemParts.push(encodeFieldVarint(1, it.id));
    if (it.progress !== undefined) elemParts.push(encodeFieldVarint(2, it.progress));
    if (it.mode !== undefined) elemParts.push(encodeFieldVarint(3, it.mode));
    if (it.fontSize !== undefined) elemParts.push(encodeFieldVarint(4, it.fontSize));
    if (it.color !== undefined) elemParts.push(encodeFieldVarint(5, it.color));
    if (it.midHash !== undefined) elemParts.push(encodeFieldBytes(6, Buffer.from(it.midHash, 'utf8')));
    if (it.content !== undefined) elemParts.push(encodeFieldBytes(7, Buffer.from(it.content, 'utf8')));
    if (it.weight !== undefined) elemParts.push(encodeFieldVarint(9, it.weight));
    if (it.idStr !== undefined) elemParts.push(encodeFieldBytes(12, Buffer.from(it.idStr, 'utf8')));
    parts.push(encodeFieldBytes(1, Buffer.concat(elemParts)));
  }
  return Buffer.concat(parts);
}

test('pluginCrypto inflateRaw, inflateZlib, gunzip, md5Bytes, sha256Base64 + 8MB zip-bomb rejection', () => {
  const sample = Buffer.from('Dreama Quest 3S 弹幕压缩测试 payload! '.repeat(200), 'utf8');
  const rawDeflated = zlib.deflateRawSync(sample);
  const zlibDeflated = zlib.deflateSync(sample);
  const gzipped = zlib.gzipSync(sample);

  assert.deepEqual(pluginCrypto.inflateRaw(rawDeflated), sample);
  // inflateRaw gracefully falls back when given zlib-wrapped stream
  assert.deepEqual(pluginCrypto.inflateRaw(zlibDeflated), sample);
  assert.deepEqual(pluginCrypto.inflateZlib(zlibDeflated), sample);
  assert.deepEqual(pluginCrypto.gunzip(gzipped), sample);

  assert.equal(
    pluginCrypto.md5Bytes(sample),
    crypto.createHash('md5').update(sample).digest('hex'),
  );
  assert.equal(
    pluginCrypto.sha256Base64(sample),
    crypto.createHash('sha256').update(sample).digest('base64'),
  );

  // 8 MB + 64 KB highly-compressible bomb MUST be rejected cleanly
  const bombPlain = Buffer.alloc(MAX_DECOMPRESSED_BYTES + 65_536, 0x41);
  const rawBomb = zlib.deflateRawSync(bombPlain);
  const zlibBomb = zlib.deflateSync(bombPlain);
  const gzipBomb = zlib.gzipSync(bombPlain);
  assert.ok(rawBomb.length < 64 * 1024, 'bomb input should be tiny');

  assert.throws(() => pluginCrypto.inflateRaw(rawBomb), /exceeds 8 MB limit/i);
  assert.throws(() => pluginCrypto.inflateRaw(zlibBomb), /exceeds 8 MB limit/i);
  assert.throws(() => pluginCrypto.inflateZlib(zlibBomb), /exceeds 8 MB limit/i);
  assert.throws(() => pluginCrypto.gunzip(gzipBomb), /exceeds 8 MB limit/i);
});

test('decodeProtobuf and decodeBiliDmSeg handle all wire types, 64-bit IDs, and bounds', () => {
  const bigId = '18446744073709551610';
  const wire = Buffer.concat([
    encodeFieldVarint(1, 42),
    encodeFieldFixed64(2, 9_007_199_254_740_999n),
    encodeFieldBytes(3, Buffer.from('hello-pb', 'utf8')),
    encodeFieldFixed32(4, 0xdeadbeef),
    encodeFieldVarint(5, BigInt(bigId)),
  ]);
  const decoded = decodeProtobuf(wire);
  assert.equal(decoded.length, 5);
  assert.deepEqual(decoded[0], { field: 1, wireType: 0, value: 42 });
  assert.deepEqual(decoded[1], { field: 2, wireType: 1, value: '9007199254740999' });
  assert.equal(decoded[2].field, 3);
  assert.equal(decoded[2].wireType, 2);
  assert.equal(Buffer.from(decoded[2].value).toString('utf8'), 'hello-pb');
  assert.deepEqual(decoded[3], { field: 4, wireType: 5, value: 0xdeadbeef });
  assert.deepEqual(decoded[4], { field: 5, wireType: 0, value: bigId });

  // Truncated length-delimited field throws
  assert.throws(() => decodeProtobuf(Buffer.from([0x12, 0x10, 0x01, 0x02])), /Truncated/i);
  // Unsupported wire type 3 (start group) throws
  assert.throws(() => decodeProtobuf(Buffer.from([0x0b])), /Unsupported protobuf wireType/i);

  // Bilibili DmSegMobileReply
  const seg = buildBiliDmSeg([
    { id: 1234567890123456789n, progress: 12500, mode: 1, fontSize: 25, color: 0xff6699, midHash: 'abc', content: '前方高能', weight: 8 },
    { id: 42n, progress: 60000, mode: 5, fontSize: 30, color: 0xffffff, content: '顶部字幕弹幕', idStr: 'custom-id-42', weight: 10 },
  ]);
  const dm = decodeBiliDmSeg(seg);
  assert.equal(dm.length, 2);
  assert.deepEqual(dm[0], {
    timeMs: 12500,
    mode: 1,
    fontSize: 25,
    color: 0xff6699,
    text: '前方高能',
    idStr: '1234567890123456789',
    weight: 8,
  });
  assert.deepEqual(dm[1], {
    timeMs: 60000,
    mode: 5,
    fontSize: 30,
    color: 0xffffff,
    text: '顶部字幕弹幕',
    idStr: 'custom-id-42',
    weight: 10,
  });
});

test('QuickJS sandbox exposes ctx.crypto.{inflateRaw,gunzip,md5Bytes,sha256Base64} & ctx.protobuf.{decode,decodeBiliDmSeg}', async () => {
  const sampleText = 'Bilibili seg.so & list.so test payload 弹幕!';
  const rawDeflatedB64 = zlib.deflateRawSync(Buffer.from(sampleText, 'utf8')).toString('base64');
  const gzippedB64 = zlib.gzipSync(Buffer.from(sampleText, 'utf8')).toString('base64');
  const bombB64 = zlib.deflateRawSync(Buffer.alloc(MAX_DECOMPRESSED_BYTES + 32_768, 0x5a)).toString('base64');
  const dmSegB64 = buildBiliDmSeg([
    { id: 9007199254740999n, progress: 5432, mode: 1, fontSize: 25, color: 0x00ffcc, content: '233333', weight: 7 },
    { id: 99n, progress: 15000, mode: 4, fontSize: 22, color: 0xffff00, content: '底部弹幕', weight: 4 },
  ]).toString('base64');

  const manifest = {
    api: 1,
    id: 'dev.dreama.exttest',
    name: 'ExtTest',
    version: '1.0.0',
    permissions: { hosts: ['api.example.com'] },
  };
  const mainJs = `
    export default {
      async home(ctx) {
        const rawBytes = ctx.crypto.base64.decode(${JSON.stringify(rawDeflatedB64)});
        const gzBytes = ctx.crypto.base64.decode(${JSON.stringify(gzippedB64)});
        const bombBytes = ctx.crypto.base64.decode(${JSON.stringify(bombB64)});
        const segBytes = ctx.crypto.base64.decode(${JSON.stringify(dmSegB64)});

        const inflatedU8 = await ctx.crypto.inflateRaw(rawBytes);
        const inflatedFromAb = await ctx.crypto.inflateRaw(rawBytes.buffer);
        const gunzippedU8 = await ctx.crypto.gunzip(gzBytes);
        const dec = new TextDecoder();

        let bombRejected = false;
        try {
          await ctx.crypto.inflateRaw(bombBytes);
        } catch (e) {
          bombRejected = /8 MB/i.test(String(e.message || e));
        }

        const md5FromBytes = await ctx.crypto.md5Bytes(inflatedU8);
        const md5FromStr = await ctx.crypto.md5Bytes(${JSON.stringify(sampleText)});
        const sha256B64 = await ctx.crypto.sha256Base64(inflatedU8);

        const pbFields = ctx.protobuf.decode(segBytes);
        const dmItems = ctx.protobuf.decodeBiliDmSeg(segBytes);

        await ctx.storage.set('result', {
          inflatedText: dec.decode(inflatedU8),
          inflatedFromAbText: dec.decode(inflatedFromAb),
          gunzippedText: dec.decode(gunzippedU8),
          isUint8Array: (inflatedU8 instanceof Uint8Array) && (gunzippedU8 instanceof Uint8Array),
          bombRejected,
          md5FromBytes,
          md5FromStr,
          sha256B64,
          pbFieldCount: pbFields.length,
          pbFirstIsU8: pbFields[0].value instanceof Uint8Array,
          dmItems,
        });
        return [];
      },
      browse() { return { items: [] }; },
      detail() { return { id: '1', kind: 'video', title: '1' }; },
      playback() { return { url: 'https://cdn.example.com/1.mp4' }; },
    };
  `;

  const host = new QuickJsPluginHost({ manifest, mainJs, logSink: () => {} });
  try {
    await host.invoke('home');
    const res = host.storage.get('result');
    assert.equal(res.inflatedText, sampleText);
    assert.equal(res.inflatedFromAbText, sampleText);
    assert.equal(res.gunzippedText, sampleText);
    assert.equal(res.isUint8Array, true);
    assert.equal(res.bombRejected, true);
    const expectedMd5 = crypto.createHash('md5').update(sampleText, 'utf8').digest('hex');
    const expectedShaB64 = crypto.createHash('sha256').update(sampleText, 'utf8').digest('base64');
    assert.equal(res.md5FromBytes, expectedMd5);
    assert.equal(res.md5FromStr, expectedMd5);
    assert.equal(res.sha256B64, expectedShaB64);
    assert.equal(res.pbFieldCount, 2);
    assert.equal(res.pbFirstIsU8, true);
    assert.equal(res.dmItems.length, 2);
    assert.equal(res.dmItems[0].text, '233333');
    assert.equal(res.dmItems[0].timeMs, 5432);
    assert.equal(res.dmItems[0].color, 0x00ffcc);
    assert.equal(res.dmItems[0].idStr, '9007199254740999');
    assert.equal(res.dmItems[1].mode, 4);
  } finally {
    await host.dispose();
  }
});

test('PlaybackInfo schema & validator accept chapters, stereo, and liveDanmaku and reject SSRF hostList', () => {
  const validPlayback = {
    url: 'https://cdn.example.com/live/stream.m3u8',
    live: true,
    stereo: 'sbs',
    chapters: [
      { title: '片头', startMs: 0, endMs: 90_000, kind: 'intro' },
      { title: '正片高能', startMs: 120_000, kind: 'highlight' },
      { title: '恰饭跳过', startMs: 300_000, endMs: 345_000, kind: 'sponsor' },
      { title: '片尾', startMs: 1_200_000, endMs: 1_320_000, kind: 'outro' },
    ],
    liveDanmaku: {
      provider: 'bilibili',
      roomId: 21452505,
      token: 'tok_xyz',
      hostList: [{ host: 'broadcastlv.chat.bilibili.com', wssPort: 443 }],
      uid: 12345,
      buvid: 'XY123456',
    },
  };

  assert.equal(validateProtocolType('PlaybackInfo', validPlayback).valid, true);
  const manifest = { api: 1, id: 'dev.dreama.bili', name: 'Bili', version: '2.0.0', permissions: { hosts: ['api.bilibili.com'] } };
  const policy = new NetworkPolicy(manifest.permissions);
  assert.deepEqual(validateMethodResult('playback', validPlayback, manifest, policy), []);

  // Invalid chapter endMs < startMs caught by validator
  const badChapter = {
    ...validPlayback,
    chapters: [{ title: 'Bad', startMs: 50_000, endMs: 10_000, kind: 'chapter' }],
  };
  const chErrs = validateMethodResult('playback', badChapter, manifest, policy);
  assert.ok(chErrs.some((e) => e.includes('endMs')));

  // SSRF loopback host in liveDanmaku.hostList MUST be rejected by network policy
  const ssrfLive = {
    ...validPlayback,
    liveDanmaku: {
      provider: 'bilibili',
      roomId: 123,
      hostList: [{ host: '127.0.0.1', wssPort: 443 }],
    },
  };
  const ssrfErrs = validateMethodResult('playback', ssrfLive, manifest, policy);
  assert.ok(ssrfErrs.some((e) => e.includes('liveDanmaku.hostList[0]')));

  // Undeclared public host in liveDanmaku.hostList MUST be rejected (prevents session token exfiltration)
  const exfilLive = {
    ...validPlayback,
    liveDanmaku: {
      provider: 'bilibili',
      roomId: 123,
      token: 'secret-token',
      hostList: [{ host: 'attacker.example.com', wssPort: 443 }],
    },
  };
  const exfilErrs = validateMethodResult('playback', exfilLive, manifest, policy);
  assert.ok(exfilErrs.some((e) => e.includes('liveDanmaku.hostList[0]')));

  // Invalid liveDanmaku missing roomId fails schema
  const missingRoom = {
    url: 'https://cdn.example.com/a.m3u8',
    liveDanmaku: { provider: 'bilibili' },
  };
  assert.equal(validateProtocolType('PlaybackInfo', missingRoom).valid, false);
});
