package com.limelight.local.danmaku

import com.limelight.local.plugin.DanmakuItem
import com.limelight.local.plugin.DanmakuMode
import com.limelight.local.plugin.DecompressionLimitException
import com.limelight.local.plugin.HostDanmakuTransport
import com.limelight.local.plugin.HostWebSocketListener
import com.limelight.local.plugin.LiveDanmakuConfig
import com.limelight.local.plugin.PluginCrypto
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.Deflater

class LiveDanmakuAndDanDanPlayTest {

    private fun zlibCompress(input: ByteArray): ByteArray {
        val def = Deflater(Deflater.DEFAULT_COMPRESSION, false)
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

    @Test
    fun biliLivePacketFramingEncodesAndDecodesZlibAndDanmuMsgPrefix() {
        val auth = BiliLiveDanmakuSource.buildAuthPacket(
            roomId = 21452505L,
            uid = 1001L,
            token = "tok123",
            buvid = "BUV999",
        )
        assertTrue(auth.size > BiliLiveDanmakuSource.HEADER_LEN)
        val packetLen = ((auth[0].toInt() and 0xFF) shl 24) or
            ((auth[1].toInt() and 0xFF) shl 16) or
            ((auth[2].toInt() and 0xFF) shl 8) or
            (auth[3].toInt() and 0xFF)
        assertEquals(auth.size, packetLen)
        val op = ((auth[8].toInt() and 0xFF) shl 24) or
            ((auth[9].toInt() and 0xFF) shl 16) or
            ((auth[10].toInt() and 0xFF) shl 8) or
            (auth[11].toInt() and 0xFF)
        assertEquals(BiliLiveDanmakuSource.OP_AUTH, op)
        val authJson = String(auth, 16, auth.size - 16, Charsets.UTF_8)
        assertTrue(authJson.contains("\"roomid\":21452505"))
        assertTrue(authJson.contains("\"protover\":2"))
        assertTrue(authJson.contains("\"key\":\"tok123\""))

        // Build two inner DANMU_MSG packets (including DANMU_MSG:4:0:2:2:2:0 prefix variant) wrapped in protover=2 zlib
        val msg1 = """{"cmd":"DANMU_MSG","info":[[0,1,25,16777215],"666666"]}"""
        val msg2 = """{"cmd":"DANMU_MSG:4:0:2:2:2:0","info":[[0,5,28,16711680],"顶部红字弹幕"]}"""
        val msgIgnored = """{"cmd":"INTERACT_WORD","data":{"uname":"test"}}"""
        val innerBatch = ByteArrayOutputStream().apply {
            write(BiliLiveDanmakuSource.encodePacket(BiliLiveDanmakuSource.OP_COMMAND, msg1.toByteArray(Charsets.UTF_8), BiliLiveDanmakuSource.PROTO_JSON))
            write(BiliLiveDanmakuSource.encodePacket(BiliLiveDanmakuSource.OP_COMMAND, msg2.toByteArray(Charsets.UTF_8), BiliLiveDanmakuSource.PROTO_JSON))
            write(BiliLiveDanmakuSource.encodePacket(BiliLiveDanmakuSource.OP_COMMAND, msgIgnored.toByteArray(Charsets.UTF_8), BiliLiveDanmakuSource.PROTO_JSON))
        }.toByteArray()
        val zlibOuter = BiliLiveDanmakuSource.encodePacket(
            op = BiliLiveDanmakuSource.OP_COMMAND,
            body = zlibCompress(innerBatch),
            protover = BiliLiveDanmakuSource.PROTO_ZLIB,
        )

        val parsed = BiliLiveDanmakuSource.parseFrame(zlibOuter, timestampMs = 12_345L)
        assertEquals(2, parsed.items.size)
        assertEquals("666666", parsed.items[0].text)
        assertEquals(DanmakuMode.SCROLL, parsed.items[0].mode)
        assertEquals("#FFFFFF", parsed.items[0].color)
        assertEquals(12_345L, parsed.items[0].timeMs)

        assertEquals("顶部红字弹幕", parsed.items[1].text)
        assertEquals(DanmakuMode.TOP, parsed.items[1].mode)
        assertEquals("#FF0000", parsed.items[1].color)

        // Zlib bomb inside protover=2 frame MUST throw DecompressionLimitException
        val bombOuter = BiliLiveDanmakuSource.encodePacket(
            op = BiliLiveDanmakuSource.OP_COMMAND,
            body = zlibCompress(ByteArray(PluginCrypto.MAX_DECOMPRESSED_BYTES + 65_536) { 0x41 }),
            protover = BiliLiveDanmakuSource.PROTO_ZLIB,
        )
        try {
            BiliLiveDanmakuSource.parseFrame(bombOuter)
            fail("Expected DecompressionLimitException for zlib bomb in live WS frame")
        } catch (_: DecompressionLimitException) {
            // expected
        }
    }

    @Test
    fun biliLiveWebSocketClientPerformsAuthHeartbeatReceivesDanmakuAndClosesCleanly() {
        val server = MockWebServer()
        val authReceivedLatch = CountDownLatch(1)
        val heartbeatReceivedLatch = CountDownLatch(1)
        val danmakuReceivedLatch = CountDownLatch(1)
        val receivedItems = CopyOnWriteArrayList<DanmakuItem>()

        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val arr = bytes.toByteArray()
                        val op = ((arr[8].toInt() and 0xFF) shl 24) or
                            ((arr[9].toInt() and 0xFF) shl 16) or
                            ((arr[10].toInt() and 0xFF) shl 8) or
                            (arr[11].toInt() and 0xFF)
                        if (op == BiliLiveDanmakuSource.OP_AUTH) {
                            authReceivedLatch.countDown()
                            val ack = BiliLiveDanmakuSource.encodePacket(
                                BiliLiveDanmakuSource.OP_AUTH_REPLY,
                                """{"code":0}""".toByteArray(Charsets.UTF_8),
                                BiliLiveDanmakuSource.PROTO_INT32_BE,
                            )
                            webSocket.send(ack.toByteString())
                        } else if (op == BiliLiveDanmakuSource.OP_HEARTBEAT) {
                            heartbeatReceivedLatch.countDown()
                            val dmJson = """{"cmd":"DANMU_MSG","info":[[0,1,25,65535],"直播弹幕测试"]}"""
                            val inner = BiliLiveDanmakuSource.encodePacket(
                                BiliLiveDanmakuSource.OP_COMMAND,
                                dmJson.toByteArray(Charsets.UTF_8),
                                BiliLiveDanmakuSource.PROTO_JSON,
                            )
                            val outer = BiliLiveDanmakuSource.encodePacket(
                                BiliLiveDanmakuSource.OP_COMMAND,
                                zlibCompress(inner),
                                BiliLiveDanmakuSource.PROTO_ZLIB,
                            )
                            webSocket.send(outer.toByteString())
                        }
                    }
                },
            ),
        )
        server.start()
        val wsUrl = server.url("/sub").toString().replaceFirst("http://", "ws://")
        val client = OkHttpClient()
        val source = BiliLiveDanmakuSource(
            config = LiveDanmakuConfig(provider = "bilibili", roomId = 7777L, token = "t"),
            onDanmaku = { items ->
                receivedItems.addAll(items)
                danmakuReceivedLatch.countDown()
            },
            timestampProviderMs = { 5000L },
            webSocketConnector = HostDanmakuTransport.webSocketConnectorFromClient(client, requireWss = false),
            heartbeatIntervalMs = 1_500L,
            endpointUrlOverrideForTesting = wsUrl,
        )
        try {
            source.start()
            assertTrue("Expected auth packet", authReceivedLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Expected heartbeat packet after auth ack", heartbeatReceivedLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Expected DANMU_MSG item callback", danmakuReceivedLatch.await(5, TimeUnit.SECONDS))
            assertEquals(1, receivedItems.size)
            assertEquals("直播弹幕测试", receivedItems[0].text)
            assertEquals("#00FFFF", receivedItems[0].color)
        } finally {
            source.close()
            server.shutdown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun danDanPlayComputes16MbHeadMd5OnlyAndParsesMatchAndComments() {
        // Synthetic 18 MB stream: first 16 MiB = 0x5A, trailing 2 MiB = 0x11 vs 0x22.
        // The 16 MB head MD5 MUST be identical regardless of bytes past 16 MiB!
        fun syntheticStream(tailByte: Int): InputStream = object : InputStream() {
            private var pos = 0L
            private val total = 18L * 1024 * 1024
            override fun read(): Int {
                if (pos >= total) return -1
                val b = if (pos < DanDanPlayMatcher.HASH_HEAD_BYTES) 0x5A else tailByte
                pos++
                return b
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= total) return -1
                val rem = minOf(len.toLong(), total - pos).toInt()
                for (i in 0 until rem) {
                    b[off + i] = (if (pos + i < DanDanPlayMatcher.HASH_HEAD_BYTES) 0x5A else tailByte).toByte()
                }
                pos += rem
                return rem
            }
        }

        val md5A = DanDanPlayMatcher.computeFileHeadMd5(syntheticStream(0x11))
        val md5B = DanDanPlayMatcher.computeFileHeadMd5(syntheticStream(0x22))
        assertEquals(32, md5A.length)
        assertEquals(md5A, md5B)

        val server = MockWebServer()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "isMatched": true,
                  "matches": [
                    {
                      "episodeId": 100010001,
                      "animeId": 10001,
                      "animeTitle": "葬送的芙莉莲",
                      "episodeTitle": "第1话",
                      "shift": 1.5
                    }
                  ]
                }
                """.trimIndent(),
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "count": 3,
                  "comments": [
                    {"cid": 1, "p": "10.25,1,16777215,u1", "m": "神作预定"},
                    {"cid": 2, "p": "20.00,5,16753920,u2", "m": "顶部橙字"},
                    {"cid": 3, "p": "5.00,4,65280,u3", "m": "底部绿字"}
                  ]
                }
                """.trimIndent(),
            ),
        )
        server.start()
        val client = OkHttpClient()
        try {
            val matcher = DanDanPlayMatcher(
                httpRequester = HostDanmakuTransport.httpRequesterFromClient(client, requireHttps = false),
                baseUrl = server.url("/").toString(),
            )
            val fp = DanDanPlayMatcher.computeStreamFingerprint(
                fileName = "[Sub] Frieren - 01.mkv",
                stream = ByteArrayInputStream("short-sample".toByteArray(Charsets.UTF_8)),
                totalFileSize = 1_234_567L,
            )
            val matched = matcher.matchAndFetchDanmaku(fp, videoDurationSec = 1440)
            assertNotNull(matched)
            assertEquals(100010001L, matched!!.match.episodeId)
            assertEquals(3, matched.items.size)
            // Sorted ascending by shifted timeMs (+1.5s shift applied)
            assertEquals(6_500L, matched.items[0].timeMs)
            assertEquals(DanmakuMode.BOTTOM, matched.items[0].mode)
            assertEquals("#00FF00", matched.items[0].color)
            assertEquals("底部绿字", matched.items[0].text)

            assertEquals(11_750L, matched.items[1].timeMs)
            assertEquals(DanmakuMode.SCROLL, matched.items[1].mode)
            assertEquals("#FFFFFF", matched.items[1].color)

            assertEquals(21_500L, matched.items[2].timeMs)
            assertEquals(DanmakuMode.TOP, matched.items[2].mode)
            assertEquals("#FFA500", matched.items[2].color)

            val matchReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/api/v2/match", matchReq.path)
            assertTrue(matchReq.body.readUtf8().contains(fp.fileHash))

            val commentReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/api/v2/comment/100010001?withRelated=true&chConvert=1", commentReq.path)
        } finally {
            server.shutdown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun danmakuEngineIngestsLiveItemsDirectlyIntoActivePool() {
        var nowMs = 1_000L
        val engine = DanmakuEngine(clock = { nowMs })
        engine.updateSettings(DanmakuSettings(on = true, position = DanmakuPosition.ABOVE))
        engine.step(mediaTimeMs = 1_000L)

        engine.ingestLiveItems(
            listOf(
                DanmakuRawItem(id = 1_000_000_001L, timeMs = 1_000L, text = "实时直播弹幕A", colorRgb = 0xFFFFFF, mode = DanmakuMode.SCROLL),
                DanmakuRawItem(id = 1_000_000_002L, timeMs = 1_000L, text = "实时直播弹幕B", colorRgb = 0xFF0000, mode = DanmakuMode.TOP),
            ),
        )
        nowMs += 50L
        val stepRes = engine.step(mediaTimeMs = 1_050L, maxNewSpawns = 8)
        assertEquals(2, stepRes.newlySpawned.size)
        assertEquals(2, engine.activeItems.size)
    }

    @Test
    fun hostDanmakuTransportRejectsLoopbackPrivateAndCleartextUrls() {
        val noopListener = object : HostWebSocketListener {}
        for (badWs in listOf(
            "ws://broadcastlv.chat.bilibili.com:2244/sub",
            "wss://127.0.0.1:443/sub",
            "wss://localhost:443/sub",
            "wss://10.0.0.1:443/sub",
            "wss://169.254.169.254:443/sub",
        )) {
            try {
                HostDanmakuTransport.defaultLiveWebSocketConnector.connect(badWs, emptyMap(), noopListener)
                fail("Expected SecurityException for unsafe WS URL: $badWs")
            } catch (_: SecurityException) {
                // expected
            }
        }
        try {
            HostDanmakuTransport.defaultPublicHttpRequester.execute("GET", "http://api.dandanplay.net/api/v2/comment/1", emptyMap(), null)
            fail("Expected SecurityException for cleartext HTTP DanDanPlay URL")
        } catch (_: SecurityException) {
            // expected
        }
        try {
            HostDanmakuTransport.PUBLIC_ONLY_DNS.lookup("localhost")
            fail("Expected UnknownHostException for localhost DNS lookup")
        } catch (_: java.net.UnknownHostException) {
            // expected
        }
    }
}
