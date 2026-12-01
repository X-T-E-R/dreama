package com.limelight.local.remote

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class PhoneRemoteServerTest {

    private val client = OkHttpClient()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private class RecordingHandler : PhoneRemoteHandler {
        val commands = ArrayList<PhoneRemoteCommand>()
        val pushes = ArrayList<PhonePushPayload>()
        val subtitles = ArrayList<Pair<String, String>>()

        override fun currentState(): RemotePlaybackState = RemotePlaybackState(
            title = "Blade Runner 2049",
            playing = true,
            positionMs = 120_000L,
            durationMs = 9_800_000L,
            speed = 1.25f,
            seatPreset = 0,
            environment = "THEATER",
            stereoMode = "AUTO",
            btDelayMs = 180L,
            activeAudioId = "a0",
            activeSubtitleId = "s0",
            audioTracks = listOf(RemoteTrackOption("a0", "TrueHD 7.1")),
            subtitleTracks = listOf(RemoteTrackOption("s0", "简英双语.ass")),
        )

        override fun onCommand(command: PhoneRemoteCommand): RemoteActionResult {
            commands.add(command)
            return RemoteActionResult(true, "ok")
        }

        override fun onPush(payload: PhonePushPayload): RemoteActionResult {
            pushes.add(payload)
            return RemoteActionResult(true, "pushed")
        }

        override fun onUploadSubtitle(filename: String, content: ByteArray): RemoteActionResult {
            subtitles.add(filename to String(content, Charsets.UTF_8))
            return RemoteActionResult(true, "loaded")
        }
    }

    @Test
    fun enforcesPinPairingCookieAuthAndRoutesAllCommandsPushesAndSubtitles() {
        val handler = RecordingHandler()
        val server = PhoneRemoteServer(
            handler = handler,
            pin = "4289",
            sessionToken = "tok_test_1234567890abcdef",
            bindAddress = InetAddress.getLoopbackAddress(),
            port = 0,
            maxFailedPairs = 3,
        ).start()

        try {
            val base = "http://127.0.0.1:${server.boundPort}"

            // 1. GET / serves dark-OLED blind-touchpad remote UI without leaking secrets
            client.newCall(Request.Builder().url("$base/").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                val html = r.body!!.string()
                assertTrue(html.contains("盲滑触控板"))
                // P0 seat enum alignment: CENTER=0 (皇帝位), FRONT=1 (前排沉浸), BACK=2, RECLINE=3
                assertTrue(html.contains("""onclick="cmd('seat','0')">皇帝位"""))
                assertTrue(html.contains("""onclick="cmd('seat','1')">前排沉浸"""))
                assertTrue(html.contains("""onclick="cmd('seat','2')">后排全景"""))
                assertTrue(html.contains("""onclick="cmd('seat','3')">躺平仰视"""))
                // Tab 3 depth presets include 1.5x + inpaint & BT latency controls; engine/env use grid3
                assertTrue(html.contains("""class="grid3""""))
                assertTrue(html.contains("""setDepthPreset(1.5)"""))
                assertTrue(html.contains("""setDepthPreset(5.0)"""))
                assertTrue(html.contains("chkOffloadInpaint"))
                assertTrue(html.contains("""min="-500" max="500""""))
                assertTrue(html.contains("setBtDelay(180)"))
                assertTrue(html.contains("f.type === 'toggle'"))
            }

            // 2. Unauthenticated API calls MUST fail with 401
            client.newCall(Request.Builder().url("$base/api/state").get().build()).execute().use { r ->
                assertEquals(401, r.code)
            }
            client.newCall(
                Request.Builder().url("$base/api/cmd")
                    .post("""{"action":"toggle_play","value":"1"}""".toRequestBody(jsonType))
                    .build(),
            ).execute().use { r ->
                assertEquals(401, r.code)
            }

            // 3. Wrong PIN returns 403
            client.newCall(
                Request.Builder().url("$base/api/pair")
                    .post("""{"pin":"0000"}""".toRequestBody(jsonType))
                    .build(),
            ).execute().use { r ->
                assertEquals(403, r.code)
            }

            // 4. Correct PIN returns 200 + HttpOnly SameSite=Strict pairing cookie
            val cookieHeader: String
            client.newCall(
                Request.Builder().url("$base/api/pair")
                    .post("""{"pin":"4289"}""".toRequestBody(jsonType))
                    .build(),
            ).execute().use { r ->
                assertEquals(200, r.code)
                val setCookie = r.header("Set-Cookie")
                assertNotNull(setCookie)
                assertTrue(setCookie!!.contains("dreama_remote=tok_test_1234567890abcdef"))
                assertTrue(setCookie.contains("HttpOnly"))
                assertTrue(setCookie.contains("SameSite=Strict"))
                cookieHeader = setCookie.substringBefore(';')
            }

            // 5. Authenticated /api/state returns live snapshot
            client.newCall(
                Request.Builder().url("$base/api/state").header("Cookie", cookieHeader).get().build(),
            ).execute().use { r ->
                assertEquals(200, r.code)
                val body = r.body!!.string()
                assertTrue(body.contains("Blade Runner 2049"))
                assertTrue(body.contains("180"))
            }

            // 6. Authenticated commands route accurately
            val cmdsToSend = listOf(
                """{"action":"seek_delta","value":"15"}""",
                """{"action":"passthrough_dim_delta","value":"2"}""",
                """{"action":"volume_delta","value":"-1"}""",
                """{"action":"wake_hud","value":"1"}""",
                """{"action":"toggle_play","value":"1"}""",
                """{"action":"hold_speed_start","value":"2.0"}""",
                """{"action":"hold_speed_end","value":"1"}""",
                """{"action":"seat","value":"3"}""",
                """{"action":"env","value":"STARLAKE"}""",
                """{"action":"stereo","value":"SBS"}""",
                """{"action":"bt_delay_delta","value":"25"}""",
                """{"action":"recenter","value":"1"}""",
                """{"action":"episode_next","value":"1"}""",
                """{"action":"skip_intro","value":"1"}""",
            )
            for (json in cmdsToSend) {
                client.newCall(
                    Request.Builder().url("$base/api/cmd")
                        .header("Cookie", cookieHeader)
                        .post(json.toRequestBody(jsonType))
                        .build(),
                ).execute().use { r ->
                    assertEquals("Command failed: $json", 200, r.code)
                }
            }
            assertEquals(cmdsToSend.size, handler.commands.size)
            assertEquals(PhoneRemoteCommand.SeekDelta(15), handler.commands[0])
            assertEquals(PhoneRemoteCommand.HoldSpeedStart, handler.commands[5])
            assertEquals(PhoneRemoteCommand.SetSeat(3), handler.commands[7])
            assertEquals(PhoneRemoteCommand.AdjustBtDelay(25L), handler.commands[10])

            // 7. Push direct URL + Bilibili BV + .strm
            client.newCall(
                Request.Builder().url("$base/api/push")
                    .header("Cookie", cookieHeader)
                    .post("""{"payload":"https://www.bilibili.com/video/BV1xx411c7mD"}""".toRequestBody(jsonType))
                    .build(),
            ).execute().use { r -> assertEquals(200, r.code) }

            client.newCall(
                Request.Builder().url("$base/api/push")
                    .header("Cookie", cookieHeader)
                    .post("""{"payload":"#EXTVLCOPT:http-user-agent=Quest3S\nhttps://cdn.example/demo.mkv"}""".toRequestBody(jsonType))
                    .build(),
            ).execute().use { r -> assertEquals(200, r.code) }

            assertEquals(2, handler.pushes.size)
            val bili = handler.pushes[0] as PhonePushPayload.BilibiliVideo
            assertEquals("BV1xx411c7mD", bili.bvid)
            val strm = handler.pushes[1] as PhonePushPayload.DirectStream
            assertEquals("https://cdn.example/demo.mkv", strm.target.streamUri)
            assertEquals("Quest3S", strm.target.requestHeaders["User-Agent"])

            // 8. Upload .srt subtitle
            client.newCall(
                Request.Builder().url("$base/api/subtitle")
                    .header("Cookie", cookieHeader)
                    .post("""{"filename":"demo.srt","content":"1\n00:00:01,000 --> 00:00:03,000\nHello VR"}""".toRequestBody(jsonType))
                    .build(),
            ).execute().use { r -> assertEquals(200, r.code) }
            assertEquals(1, handler.subtitles.size)
            assertEquals("demo.srt", handler.subtitles[0].first)

            // 9. Legacy command aliases and contentBase64 subtitle upload also succeed
            client.newCall(
                Request.Builder().url("$base/api/cmd")
                    .header("Cookie", cookieHeader)
                    .post("""{"action":"set_seat","value":"0"}""".toRequestBody(jsonType))
                    .build(),
            ).execute().use { r -> assertEquals(200, r.code) }
            assertEquals(PhoneRemoteCommand.SetSeat(0), handler.commands.last())
            val b64Sub = java.util.Base64.getEncoder().encodeToString("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHi".toByteArray())
            client.newCall(
                Request.Builder().url("$base/api/subtitle")
                    .header("Cookie", cookieHeader)
                    .post("""{"filename":"demo.vtt","contentBase64":"$b64Sub"}""".toRequestBody(jsonType))
                    .build(),
            ).execute().use { r -> assertEquals(200, r.code) }
            assertEquals(2, handler.subtitles.size)
            assertEquals("demo.vtt", handler.subtitles[1].first)
        } finally {
            server.close()
        }
    }

    @Test
    fun locksOutAfterRepeatedWrongPinAttempts() {
        val server = PhoneRemoteServer(
            handler = RecordingHandler(),
            pin = "7712",
            bindAddress = InetAddress.getLoopbackAddress(),
            port = 0,
            maxFailedPairs = 2,
        ).start()
        try {
            val url = "http://127.0.0.1:${server.boundPort}/api/pair"
            repeat(2) {
                client.newCall(Request.Builder().url(url).post("""{"pin":"1111"}""".toRequestBody(jsonType)).build())
                    .execute().use { assertEquals(403, it.code) }
            }
            // 3rd attempt even with correct PIN is locked out with 429
            client.newCall(Request.Builder().url(url).post("""{"pin":"7712"}""".toRequestBody(jsonType)).build())
                .execute().use { assertEquals(429, it.code) }
        } finally {
            server.close()
        }
    }

    @Test
    fun rejectsOversizedBodyWith413AndClosesActiveSocketsOnShutdown() {
        val server = PhoneRemoteServer(
            handler = RecordingHandler(),
            pin = "4242",
            bindAddress = InetAddress.getLoopbackAddress(),
            port = 0,
        ).start()
        try {
            val base = "http://127.0.0.1:${server.boundPort}"
            // 1. Oversized Content-Length on /api/pair must be rejected with 413, not silently truncated
            val hugeBody = "x".repeat(PhoneRemoteServer.MAX_JSON_BODY_BYTES + 128)
            client.newCall(
                Request.Builder()
                    .url("$base/api/pair")
                    .post(hugeBody.toRequestBody(jsonType))
                    .build(),
            ).execute().use { r ->
                assertEquals(413, r.code)
            }

            // 2. Saturate all 6 worker threads AND queue 4 extra accepted sockets (10 <= 12 concurrency cap),
            //    then call close(): BOTH active worker sockets and queued-but-unstarted sockets must close cleanly.
            val tenSockets = ArrayList<java.net.Socket>(10)
            try {
                repeat(10) { idx ->
                    val s = java.net.Socket("127.0.0.1", server.boundPort)
                    s.soTimeout = 2000
                    // Incomplete request line holds each worker blocked in readAsciiLine; sockets 6..9 wait in workers queue
                    s.getOutputStream().write("GET /api/state?idx=$idx ".toByteArray())
                    s.getOutputStream().flush()
                    tenSockets.add(s)
                }
                Thread.sleep(100)
                server.close()
                for ((idx, s) in tenSockets.withIndex()) {
                    val closedCleanly = try {
                        s.getInputStream().read() == -1
                    } catch (_: java.net.SocketException) {
                        true
                    }
                    assertTrue("Accepted socket #$idx (in-flight or queued) must be closed by server.close()", closedCleanly)
                }
            } finally {
                tenSockets.forEach { runCatching { it.close() } }
            }

            // 3. Direct encodedQuery parser: decodes UTF-8/repeats cleanly and rejects control chars explicitly
            val parsedGood = server.parseQueryStringToJson("q=%E6%98%9F%E9%99%85&sort=latest&sort=rating")
            assertEquals("\"星际\"", parsedGood["q"].toString())
            assertEquals("\"rating\"", parsedGood["sort"].toString())
            val parsedControl = server.parseQueryStringToJson("q=abc\u0000def")
            assertTrue(parsedControl.isEmpty())
        } finally {
            server.close()
        }
    }
}
