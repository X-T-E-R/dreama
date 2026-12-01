package com.limelight.local.plugin

import android.content.Intent
import com.limelight.headset.QuestPlatform
import com.limelight.local.PluginPlayerLaunch
import com.limelight.local.media.SourceForbiddenException
import com.limelight.local.media.StereoHint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PluginCryptoProtobufAndPlaybackExtTest {

    private fun deflateBytes(input: ByteArray, nowrap: Boolean): ByteArray {
        val def = Deflater(Deflater.DEFAULT_COMPRESSION, nowrap)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        try {
            def.setInput(input)
            def.finish()
            while (!def.finished()) {
                val n = def.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
        } finally {
            def.end()
        }
        return out.toByteArray()
    }

    private fun gzipBytes(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(input) }
        return out.toByteArray()
    }

    private fun encodeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
    }

    private fun encodeFieldVarint(out: ByteArrayOutputStream, field: Int, value: Long) {
        encodeVarint(out, (field.toLong() shl 3) or 0L)
        encodeVarint(out, value)
    }

    private fun encodeFieldBytes(out: ByteArrayOutputStream, field: Int, data: ByteArray) {
        encodeVarint(out, (field.toLong() shl 3) or 2L)
        encodeVarint(out, data.size.toLong())
        out.write(data)
    }

    private fun buildSampleDmSeg(): ByteArray {
        val root = ByteArrayOutputStream()
        val e1 = ByteArrayOutputStream().apply {
            encodeFieldVarint(this, 1, 9_007_199_254_740_999L)
            encodeFieldVarint(this, 2, 12_500L)
            encodeFieldVarint(this, 3, 1L)
            encodeFieldVarint(this, 4, 25L)
            encodeFieldVarint(this, 5, 0xFF6699L)
            encodeFieldBytes(this, 7, "前方高能".toByteArray(Charsets.UTF_8))
            encodeFieldVarint(this, 9, 8L)
        }.toByteArray()
        val e2 = ByteArrayOutputStream().apply {
            encodeFieldVarint(this, 1, 42L)
            encodeFieldVarint(this, 2, 45_000L)
            encodeFieldVarint(this, 3, 5L)
            encodeFieldVarint(this, 4, 28L)
            encodeFieldVarint(this, 5, 0xFFFFFFL)
            encodeFieldBytes(this, 7, "顶部弹幕".toByteArray(Charsets.UTF_8))
            encodeFieldBytes(this, 12, "custom-42".toByteArray(Charsets.UTF_8))
        }.toByteArray()
        encodeFieldBytes(root, 1, e1)
        encodeFieldBytes(root, 1, e2)
        return root.toByteArray()
    }

    @Test
    fun cryptoInflateGunzipHashesAndZipBombGuard() {
        val sample = "Dreama Quest 3S 压缩与哈希验证!".repeat(150).toByteArray(Charsets.UTF_8)
        val rawDeflated = deflateBytes(sample, nowrap = true)
        val zlibDeflated = deflateBytes(sample, nowrap = false)
        val gz = gzipBytes(sample)

        assertArrayEquals(sample, PluginCrypto.inflateRaw(rawDeflated))
        assertArrayEquals(sample, PluginCrypto.inflateRaw(zlibDeflated))
        assertArrayEquals(sample, PluginCrypto.inflateZlib(zlibDeflated))
        assertArrayEquals(sample, PluginCrypto.gunzip(gz))

        assertEquals(PluginCrypto.md5(sample), PluginCrypto.md5Bytes(sample))
        assertEquals(44, PluginCrypto.sha256Base64(sample).length)

        // 8 MB + 64 KB zip bomb MUST throw DecompressionLimitException
        val bombPlain = ByteArray(PluginCrypto.MAX_DECOMPRESSED_BYTES + 65_536) { 0x42 }
        val rawBomb = deflateBytes(bombPlain, nowrap = true)
        val zlibBomb = deflateBytes(bombPlain, nowrap = false)
        val gzBomb = gzipBytes(bombPlain)

        try {
            PluginCrypto.inflateRaw(rawBomb)
            fail("Expected DecompressionLimitException for raw DEFLATE bomb")
        } catch (_: DecompressionLimitException) {
            // expected
        }
        try {
            PluginCrypto.inflateRaw(zlibBomb)
            fail("Expected DecompressionLimitException for zlib bomb via inflateRaw")
        } catch (_: DecompressionLimitException) {
            // expected
        }
        try {
            PluginCrypto.gunzip(gzBomb)
            fail("Expected DecompressionLimitException for GZIP bomb")
        } catch (_: DecompressionLimitException) {
            // expected
        }
    }

    @Test
    fun protobufDecodesWireFieldsAndBiliDmSeg() {
        val segBytes = buildSampleDmSeg()
        val rawFields = PluginProtobuf.decode(segBytes)
        assertEquals(2, rawFields.size)
        assertEquals(1, rawFields[0].field)
        assertEquals(PluginProtobuf.WIRE_LENGTH_DELIMITED, rawFields[0].wireType)

        val dm = PluginProtobuf.decodeBiliDmSeg(segBytes)
        assertEquals(2, dm.size)
        assertEquals(12_500L, dm[0].timeMs)
        assertEquals(1, dm[0].mode)
        assertEquals(25, dm[0].fontSize)
        assertEquals(0xFF6699, dm[0].color)
        assertEquals("前方高能", dm[0].text)
        assertEquals("9007199254740999", dm[0].idStr)
        assertEquals(8, dm[0].weight)

        assertEquals(45_000L, dm[1].timeMs)
        assertEquals(5, dm[1].mode)
        assertEquals("custom-42", dm[1].idStr)
    }

    @Test
    fun quickJsRuntimeExecutesNewCryptoAndProtobufApisEndToEnd() = runBlocking {
        val sampleStr = "QuickJS Android host bridge 弹幕解压校验!"
        val sampleBytes = sampleStr.toByteArray(Charsets.UTF_8)
        val rawDeflatedB64 = PluginCrypto.base64Encode(deflateBytes(sampleBytes, nowrap = true))
        val gzipB64 = PluginCrypto.base64Encode(gzipBytes(sampleBytes))
        val bombB64 = PluginCrypto.base64Encode(
            deflateBytes(ByteArray(PluginCrypto.MAX_DECOMPRESSED_BYTES + 32_768) { 0x33 }, nowrap = true),
        )
        val segB64 = PluginCrypto.base64Encode(buildSampleDmSeg())

        val tmpDir = Files.createTempDirectory("d3-ext-qjs").toFile()
        val secretBox = SoftwareAesSecretBox()
        val storage = InstanceStorage(File(tmpDir, "storage.enc"), secretBox)
        val cookieJar = PluginCookieJar(File(tmpDir, "cookies.enc"), secretBox)
        val manifest = PluginManifest(
            api = 1,
            id = "dev.dreama.extqjs",
            name = "ExtQjs",
            version = "1.0.0",
            permissions = PluginPermissions(hosts = listOf("api.example.com")),
        )
        val mainJs = """
            export default {
              async home(ctx) {
                const rawBytes = ctx.crypto.base64.decode("$rawDeflatedB64");
                const gzBytes = ctx.crypto.base64.decode("$gzipB64");
                const bombBytes = ctx.crypto.base64.decode("$bombB64");
                const segBytes = ctx.crypto.base64.decode("$segB64");

                const inflated = await ctx.crypto.inflateRaw(rawBytes);
                const gunzipped = await ctx.crypto.gunzip(gzBytes);
                const dec = new TextDecoder();

                let bombCaught = false;
                try {
                  await ctx.crypto.inflateRaw(bombBytes);
                } catch (e) {
                  bombCaught = true;
                }

                const md5 = await ctx.crypto.md5Bytes(inflated);
                const shaB64 = await ctx.crypto.sha256Base64(inflated);
                const pb = ctx.protobuf.decode(segBytes);
                const dm = ctx.protobuf.decodeBiliDmSeg(segBytes);

                await ctx.storage.set('out', {
                  inflatedText: dec.decode(inflated),
                  gunzippedText: dec.decode(gunzipped),
                  bombCaught,
                  md5,
                  shaB64,
                  pbCount: pb.length,
                  pbFirstIsU8: pb[0].value instanceof Uint8Array,
                  dmCount: dm.length,
                  dm0Text: dm[0].text,
                  dm0TimeMs: dm[0].timeMs,
                  dm0Color: dm[0].color,
                });
                return [];
              },
              browse() { return { items: [] }; },
              detail() { return { id: '1', kind: 'video', title: '1' }; },
              playback() { return { url: 'https://cdn.example.com/1.mp4' }; },
            };
        """.trimIndent()

        val policy = NetworkPolicy(manifest.permissions)
        val runtime = PluginRuntime(
            manifest = manifest,
            instanceId = "inst-ext",
            mainJsSource = mainJs,
            config = emptyMap(),
            fetchGateway = PluginFetchGateway(policy, cookieJar),
            storage = storage,
            cookieJar = cookieJar,
            logger = PluginLogger(manifest.id, "inst-ext"),
        )
        try {
            runtime.invoke("home")
            val out = storage.get("out")!!.jsonObject
            assertEquals(sampleStr, out["inflatedText"]!!.jsonPrimitive.content)
            assertEquals(sampleStr, out["gunzippedText"]!!.jsonPrimitive.content)
            assertTrue(out["bombCaught"]!!.jsonPrimitive.boolean)
            assertEquals(PluginCrypto.md5Bytes(sampleBytes), out["md5"]!!.jsonPrimitive.content)
            assertEquals(PluginCrypto.sha256Base64(sampleBytes), out["shaB64"]!!.jsonPrimitive.content)
            assertEquals(2, out["pbCount"]!!.jsonPrimitive.int)
            assertTrue(out["pbFirstIsU8"]!!.jsonPrimitive.boolean)
            assertEquals(2, out["dmCount"]!!.jsonPrimitive.int)
            assertEquals("前方高能", out["dm0Text"]!!.jsonPrimitive.content)
            assertEquals(12_500L, out["dm0TimeMs"]!!.jsonPrimitive.long)
            assertEquals(0xFF6699, out["dm0Color"]!!.jsonPrimitive.int)
        } finally {
            runtime.close()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun protocolMapperMapsChaptersStereoAndLiveDanmakuAndBlocksSsrfHosts() {
        val mapper = PluginProtocolMapper(NetworkPolicy(PluginPermissions(hosts = listOf("api.bilibili.com"))))
        val payload = Json.parseToJsonElement(
            """
            {
              "url": "https://cdn.example.com/live.m3u8",
              "live": true,
              "stereo": "ou",
              "chapters": [
                {"title": "恰饭", "startMs": 300000, "endMs": 350000, "kind": "sponsor"},
                {"title": "片头", "startMs": 0, "endMs": 85000, "kind": "intro"}
              ],
              "liveDanmaku": {
                "provider": "bilibili",
                "roomId": 21452505,
                "token": "abc-token",
                "hostList": [{"host": "broadcastlv.chat.bilibili.com", "wssPort": 443}],
                "uid": 9988,
                "buvid": "BUV123"
              }
            }
            """.trimIndent(),
        )

        val mapped = mapper.mapPlaybackDetailed(payload, fallbackTitle = "直播间")
        assertEquals(StereoHint.OU, mapped.info.stereoHint)
        assertEquals(2, mapped.chapters.size)
        // Sorted by startMs
        assertEquals("片头", mapped.chapters[0].title)
        assertEquals(PlaybackChapterKind.INTRO, mapped.chapters[0].kind)
        assertEquals("恰饭", mapped.chapters[1].title)
        assertEquals(PlaybackChapterKind.SPONSOR, mapped.chapters[1].kind)
        assertEquals(350_000L, mapped.chapters[1].endMs)

        val live = mapped.liveDanmaku
        assertNotNull(live)
        assertEquals("bilibili", live!!.provider)
        assertEquals(21452505L, live.roomId)
        assertEquals("abc-token", live.token)
        assertEquals(1, live.hostList.size)
        assertEquals("broadcastlv.chat.bilibili.com", live.hostList[0].host)
        assertEquals(443, live.hostList[0].wssPort)
        assertEquals(9988L, live.uid)
        assertEquals("BUV123", live.buvid)

        // Stereo "2d" maps cleanly to MONO
        val monoPayload = Json.parseToJsonElement("""{"url":"https://cdn.example.com/a.mp4","stereo":"2d"}""")
        assertEquals(StereoHint.MONO, mapper.mapPlaybackDetailed(monoPayload, null).info.stereoHint)

        // SSRF host in liveDanmaku.hostList MUST be rejected
        val ssrfPayload = Json.parseToJsonElement(
            """
            {
              "url": "https://cdn.example.com/live.m3u8",
              "liveDanmaku": {
                "provider": "bilibili",
                "roomId": 100,
                "hostList": [{"host": "127.0.0.1", "wssPort": 443}]
              }
            }
            """.trimIndent(),
        )
        try {
            mapper.mapPlaybackDetailed(ssrfPayload, null)
            fail("Expected SourceForbiddenException for loopback liveDanmaku host")
        } catch (_: SourceForbiddenException) {
            // expected
        }

        // Undeclared public host in liveDanmaku.hostList MUST be rejected (prevents session token exfiltration)
        val exfilPayload = Json.parseToJsonElement(
            """
            {
              "url": "https://cdn.example.com/live.m3u8",
              "liveDanmaku": {
                "provider": "bilibili",
                "roomId": 100,
                "token": "secret-session-token",
                "hostList": [{"host": "attacker.example.com", "wssPort": 443}]
              }
            }
            """.trimIndent(),
        )
        try {
            mapper.mapPlaybackDetailed(exfilPayload, null)
            fail("Expected SourceForbiddenException for undeclared public liveDanmaku host")
        } catch (_: SourceForbiddenException) {
            // expected
        }
    }

    @Test
    fun pluginPlayerLaunchAttachesQuestVrCategoryAndNewTaskFlag() {
        val ctx = RuntimeEnvironment.getApplication()
        val intent = PluginPlayerLaunch.createIntent(
            context = ctx,
            instanceId = "inst-q3s",
            sourceId = "plugin:inst-q3s",
            itemId = "ep-1",
            title = "测试剧集",
        )
        assertTrue(
            "Must attach com.oculus.intent.category.VR for Quest immersive launch",
            intent.hasCategory(QuestPlatform.VR_INTENT_CATEGORY),
        )
        assertTrue(
            "Must attach FLAG_ACTIVITY_NEW_TASK",
            (intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0,
        )
    }

    @Test
    fun deviceInfoHdrGateRequiresApi31AndHdr10Decoder() {
        assertTrue(DeviceInfo.supportsHdrTransfer(sdkInt = 31, hasHdr10Decoder = true))
        assertTrue(DeviceInfo.supportsHdrTransfer(sdkInt = 34, hasHdr10Decoder = true))
        assertFalse(DeviceInfo.supportsHdrTransfer(sdkInt = 30, hasHdr10Decoder = true))
        assertFalse(DeviceInfo.supportsHdrTransfer(sdkInt = 34, hasHdr10Decoder = false))
    }
}
