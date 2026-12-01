package com.limelight.local.plugin

import com.limelight.local.media.DashStream
import com.limelight.local.media.MediaTrack
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.QualityOption
import com.limelight.preferences.PreferenceConfiguration
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashOffloadAndFakeIpTest {

    @Test
    fun networkPolicyAllowsHttpsPublicDomainsOnRfc2544FakeIpWhileBlockingAllSsrfVectors() {
        val fakeIpDns: (String) -> List<InetAddress> = { host ->
            when (host) {
                "api.bilibili.com" -> listOf(InetAddress.getByName("198.18.0.12"))
                "upos-sz-mirrorcos.bilivideo.com" -> listOf(InetAddress.getByName("198.19.255.10"))
                "i0.hdslb.com" -> listOf(InetAddress.getByName("198.18.10.20"))
                "router.local" -> listOf(InetAddress.getByName("198.18.0.99"))
                "intranet" -> listOf(InetAddress.getByName("198.18.0.99"))
                "mixed-loopback.example.com" -> listOf(
                    InetAddress.getByName("198.18.0.12"),
                    InetAddress.getByName("127.0.0.1"),
                )
                "mixed-lan.example.com" -> listOf(
                    InetAddress.getByName("198.18.0.12"),
                    InetAddress.getByName("192.168.1.50"),
                )
                "lan-rfc1918.example.com" -> listOf(InetAddress.getByName("192.168.50.1"))
                "v4mapped-fakeip.example.com" -> listOf(NetworkPolicy.parseAnyIpLiteral("::ffff:198.18.0.12")!!)
                else -> listOf(InetAddress.getByName("93.184.216.34"))
            }
        }

        val biliPolicy = NetworkPolicy(
            permissions = PluginPermissions(
                hosts = listOf("api.bilibili.com", "*.bilibili.com"),
                userHosts = false,
                lan = false,
            ),
            dnsResolver = fakeIpDns,
        )

        val vFetch = biliPolicy.validateFetchUrl("https://api.bilibili.com/x/player/wbi/playurl")
        assertEquals("api.bilibili.com", vFetch.canonicalHost)
        val vRes = biliPolicy.validateResourceUrl("https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/video.m4s")
        assertEquals("upos-sz-mirrorcos.bilivideo.com", vRes.canonicalHost)
        val vImg = biliPolicy.validateResourceUrl("https://i0.hdslb.com/bfs/archive/cover.jpg")
        assertEquals("i0.hdslb.com", vImg.canonicalHost)

        val blockedFetch = listOf(
            "http://api.bilibili.com/x/player/wbi/playurl",
            "https://198.18.0.12/x/player/wbi/playurl",
            "https://router.local/api",
            "https://intranet/api",
        )
        for (url in blockedFetch) {
            try {
                biliPolicy.validateFetchUrl(url)
                fail("Expected validateFetchUrl to reject $url")
            } catch (_: NetworkPolicyException) {
            }
        }

        val blockedResource = listOf(
            "http://upos-sz-mirrorcos.bilivideo.com/video.m4s",
            "https://198.18.0.12/video.m4s",
            "https://198.19.1.5/video.m4s",
            "https://router.local/video.m4s",
            "https://intranet/video.m4s",
            "https://mixed-loopback.example.com/video.m4s",
            "https://mixed-lan.example.com/video.m4s",
            "https://lan-rfc1918.example.com/video.m4s",
            "https://v4mapped-fakeip.example.com/video.m4s",
        )
        for (url in blockedResource) {
            try {
                biliPolicy.validateResourceUrl(url)
                fail("Expected validateResourceUrl to reject $url")
            } catch (_: NetworkPolicyException) {
            }
        }

        val devPolicy = NetworkPolicy.forDevServer(
            devHost = "api.bilibili.com",
            dnsResolver = fakeIpDns,
        )
        try {
            devPolicy.validateFetchUrl("https://api.bilibili.com/manifest.json")
            fail("Dev server policy must still reject 198.18.0.0/15")
        } catch (_: NetworkPolicyException) {
        }

        assertTrue(
            NetworkPolicy.isTransparentProxyFakeIpHostResolution(
                "broadcastlv.chat.bilibili.com",
                listOf(InetAddress.getByName("198.18.0.88")),
            ),
        )
        assertFalse(
            NetworkPolicy.isTransparentProxyFakeIpHostResolution(
                "198.18.0.88",
                listOf(InetAddress.getByName("198.18.0.88")),
            ),
        )
        val wsConnector = HostDanmakuTransport.webSocketConnectorFromClient(OkHttpClient(), requireWss = true)
        try {
            wsConnector.connect("wss://198.18.0.88/sub", emptyMap(), object : HostWebSocketListener {})
            fail("Expected literal 198.18.0.88 WebSocket URL to be rejected")
        } catch (_: SecurityException) {
        }
    }

    @Test
    fun resolveRemoteOffloadTargetSelectsBestDashTrackAndPreservesAuthorizedPrimaryCredentials() {
        val mcdnVideo = "https://xy111x22x33x44xy.mcdn.bilivideo.cn:4480/v_hevc.m4s"
        val uposVideo = "https://upos-sz-mirrorcos.bilivideo.com/v_hevc.m4s"
        val stdVideo = "https://cn-zj-cm-01-01.bilivideo.com/v_hevc.m4s"
        val mcdnAudio = "https://xy222x33x44x55xy.mcdn.bilivideo.cn:4480/a_192.m4s"
        val uposAudio = "https://upos-sz-estgoss.bilivideo.com/a_192.m4s"

        val biliInfo = PlaybackInfo(
            url = "",
            headers = mapOf(
                "Referer" to "https://www.bilibili.com/",
                "User-Agent" to "Mozilla/5.0 DreamaTest",
            ),
            dash = DashStream(
                video = listOf(
                    MediaTrack(
                        id = "v-80-avc",
                        url = "https://upos-sz-mirrorcos.bilivideo.com/v_avc.m4s",
                        mime = "video/mp4",
                        codecs = "avc1.640032",
                        bandwidth = 4_000_000,
                        width = 1920,
                        height = 1080,
                        frameRate = 29.970,
                        quality = "80",
                    ),
                    MediaTrack(
                        id = "v-80-hevc",
                        url = mcdnVideo,
                        backupUrls = listOf(stdVideo, uposVideo),
                        mime = "video/mp4",
                        codecs = "hev1.1.6.L120.90",
                        bandwidth = 2_800_000,
                        width = 1920,
                        height = 1080,
                        frameRate = 29.966,
                        quality = "80",
                    ),
                    MediaTrack(
                        id = "v-80-av1",
                        url = "https://upos-sz-mirrorcos.bilivideo.com/v_av1.m4s",
                        mime = "video/mp4",
                        codecs = "av01.0.08M.08",
                        bandwidth = 2_400_000,
                        width = 1920,
                        height = 1080,
                        frameRate = 30.0,
                        quality = "80",
                    ),
                    MediaTrack(
                        id = "v-116-hevc",
                        url = "https://upos-sz-mirrorcos.bilivideo.com/v_1080p60.m4s",
                        mime = "video/mp4",
                        codecs = "hev1.1.6.L123.90",
                        bandwidth = 6_000_000,
                        width = 1920,
                        height = 1080,
                        frameRate = 60.0,
                        quality = "116",
                    ),
                ),
                audio = listOf(
                    MediaTrack(
                        id = "30216",
                        url = "https://upos-sz-mirrorcos.bilivideo.com/a_64.m4s",
                        mime = "audio/mp4",
                        codecs = "mp4a.40.2",
                        bandwidth = 64_000,
                    ),
                    MediaTrack(
                        id = "30280",
                        url = mcdnAudio,
                        backupUrls = listOf(uposAudio),
                        mime = "audio/mp4",
                        codecs = "mp4a.40.2",
                        bandwidth = 192_000,
                    ),
                ),
            ),
            durationMs = 120_000L,
        )

        val target80 = PlaybackSessionController.resolveRemoteOffloadTarget(
            info = biliInfo,
            selectedQualityId = "80",
            selectedAudioId = null,
        )
        assertNotNull(target80)
        assertEquals(uposVideo, target80!!.videoUrl)
        assertEquals(listOf(stdVideo, mcdnVideo), target80.backupUrls)
        assertEquals(uposAudio, target80.audioUrl)
        assertEquals(listOf(mcdnAudio), target80.audioBackupUrls)
        assertEquals("https://www.bilibili.com/", target80.headers["Referer"])

        val targetAuto = PlaybackSessionController.resolveRemoteOffloadTarget(
            info = biliInfo,
            selectedQualityId = null,
            selectedAudioId = "30216",
        )
        assertNotNull(targetAuto)
        assertEquals("https://upos-sz-mirrorcos.bilivideo.com/v_1080p60.m4s", targetAuto!!.videoUrl)
        assertEquals("https://upos-sz-mirrorcos.bilivideo.com/a_64.m4s", targetAuto.audioUrl)

        val silentInfo = biliInfo.copy(dash = biliInfo.dash!!.copy(audio = emptyList()))
        val silentTarget = PlaybackSessionController.resolveRemoteOffloadTarget(silentInfo, "80", null)
        assertNotNull(silentTarget)
        assertEquals(uposVideo, silentTarget!!.videoUrl)
        assertNull(silentTarget.audioUrl)
        assertTrue(silentTarget.audioBackupUrls.isEmpty())

        val authPrimaryVideo = "https://auth-origin.example.com/v_hevc.m4s"
        val authPrimaryAudio = "https://auth-origin.example.com/a_192.m4s"
        val authInfo = PlaybackInfo(
            url = "https://legacy-fallback.example.com/low.mp4",
            headers = mapOf(
                "Authorization" to "Bearer secret-tok",
                "Cookie" to "sid=xyz",
                "Referer" to "https://auth-origin.example.com/",
            ),
            dash = DashStream(
                video = listOf(
                    MediaTrack(
                        id = "v-auth",
                        url = authPrimaryVideo,
                        backupUrls = listOf(uposVideo, stdVideo),
                        mime = "video/mp4",
                        codecs = "hev1.1.6.L120.90",
                        bandwidth = 3_000_000,
                        width = 1920,
                        height = 1080,
                        frameRate = 30.0,
                        quality = "80",
                    ),
                ),
                audio = listOf(
                    MediaTrack(
                        id = "a-auth",
                        url = authPrimaryAudio,
                        backupUrls = listOf(uposAudio),
                        mime = "audio/mp4",
                        codecs = "mp4a.40.2",
                        bandwidth = 192_000,
                    ),
                ),
            ),
            durationMs = 120_000L,
        )
        val authTarget = PlaybackSessionController.resolveRemoteOffloadTarget(authInfo, "80", null)
        assertNotNull(authTarget)
        assertEquals(authPrimaryVideo, authTarget!!.videoUrl)
        assertEquals(listOf(uposVideo, stdVideo), authTarget.backupUrls)
        assertEquals("Bearer secret-tok", authTarget.headers["Authorization"])
        assertEquals("sid=xyz", authTarget.headers["Cookie"])
        assertEquals(authPrimaryAudio, authTarget.audioUrl)
        assertEquals(listOf(uposAudio), authTarget.audioBackupUrls)
        assertEquals("Bearer secret-tok", authTarget.audioHeaders?.get("Authorization"))
    }

    @Test
    fun sessionControllerStartAndSeekFallbackSendDashDualStreamAndFrame0VsrVfiPayload() = runBlocking {
        val server = MockWebServer()
        server.start()
        val stream1 = server.url("/stream/dash-1.ts?g=1").toString()
        val stream2 = server.url("/stream/dash-2.ts?g=1").toString()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok":true,"sessionId":"dash-1","generation":1,"streamUrl":"$stream1","stereo":"sbs","codec":"hevc","audioTracks":1,"hasAudio":true,"separateAudioAccepted":true,"vsrMode":"anime","vfiMode":"rife_2x"}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok":true,"sessionId":"dash-2","generation":1,"streamUrl":"$stream2","stereo":"sbs","codec":"hevc","audioTracks":1,"hasAudio":true,"separateAudioAccepted":true,"vsrMode":"anime","vfiMode":"rife_2x"}""",
            ),
        )
        try {
            val policy = NetworkPolicy(
                permissions = PluginPermissions(hosts = listOf("api.bilibili.com"), lan = false),
                dnsResolver = { listOf(InetAddress.getByName("93.184.216.34")) },
            )
            val factory = PlaybackMediaSourceFactory(networkPolicy = policy)
            val info = PlaybackInfo(
                url = "",
                headers = mapOf("Referer" to "https://www.bilibili.com/", "User-Agent" to "DreamaBili/1.0"),
                durationMs = 180_000L,
                qualities = listOf(QualityOption(id = "80", label = "1080P", selected = true)),
                dash = DashStream(
                    video = listOf(
                        MediaTrack(
                            id = "v-80-hevc",
                            url = "https://xy1x2x3x4xy.mcdn.bilivideo.cn/v.m4s",
                            backupUrls = listOf("https://upos-sz-mirrorcos.bilivideo.com/v.m4s"),
                            mime = "video/mp4",
                            codecs = "hev1.1.6.L120.90",
                            bandwidth = 3_000_000,
                            width = 1920,
                            height = 1080,
                            frameRate = 30.0,
                            quality = "80",
                        ),
                    ),
                    audio = listOf(
                        MediaTrack(
                            id = "30280",
                            url = "https://xy1x2x3x4xy.mcdn.bilivideo.cn/a.m4s",
                            backupUrls = listOf("https://upos-sz-mirrorcos.bilivideo.com/a.m4s"),
                            mime = "audio/mp4",
                            codecs = "mp4a.40.2",
                            bandwidth = 192_000,
                        ),
                    ),
                ),
            )
            val controller = PlaybackSessionController(
                fetchPlayback = { _, _, _ -> info },
                factory = factory,
            )
            controller.load("BV1test")

            val host = server.url("").toString().trimEnd('/')
            val startRes = controller.startRemoteOffloadSession(
                host = host,
                startMs = 15_000L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.5f,
                convergence = 0.0f,
                vsrMode = "anime",
                vfiMode = "rife_2x",
            )
            assertTrue("Expected DASH offload start to succeed, got ${startRes.error}", startRes.ok)
            assertEquals("dash-1", startRes.sessionId)
            assertTrue(startRes.separateAudioAccepted)
            assertEquals("anime", startRes.vsrMode)
            assertEquals("rife_2x", startRes.vfiMode)

            val startReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            val startJson = JSONObject(startReq.body.readUtf8())
            assertEquals("https://upos-sz-mirrorcos.bilivideo.com/v.m4s", startJson.getString("url"))
            assertEquals("https://xy1x2x3x4xy.mcdn.bilivideo.cn/v.m4s", startJson.getJSONArray("backupUrls").getString(0))
            assertEquals("https://upos-sz-mirrorcos.bilivideo.com/a.m4s", startJson.getString("audioUrl"))
            assertEquals("https://xy1x2x3x4xy.mcdn.bilivideo.cn/a.m4s", startJson.getJSONArray("audioBackupUrls").getString(0))
            assertEquals("https://www.bilibili.com/", startJson.getJSONObject("headers").getString("Referer"))
            assertEquals("anime", startJson.getString("vsrMode"))
            assertEquals("rife_2x", startJson.getString("vfiMode"))

            val seekRes = controller.seekRemoteOffloadSession(
                host = host,
                sessionId = "dash-1",
                positionMs = 45_000L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.5f,
                convergence = 0.0f,
                vsrMode = "anime",
                vfiMode = "rife_2x",
            )
            assertTrue(seekRes.ok)
            assertEquals("dash-2", seekRes.sessionId)
            assertEquals("/session/dash-1/seek", server.takeRequest(2, TimeUnit.SECONDS)!!.path)
            assertEquals("/session/stop", server.takeRequest(2, TimeUnit.SECONDS)!!.path)
            val fallbackStart = JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals("https://upos-sz-mirrorcos.bilivideo.com/v.m4s", fallbackStart.getString("url"))
            assertEquals("https://upos-sz-mirrorcos.bilivideo.com/a.m4s", fallbackStart.getString("audioUrl"))
            assertEquals(45_000L, fallbackStart.getLong("startMs"))
            assertEquals("anime", fallbackStart.getString("vsrMode"))
            assertEquals("rife_2x", fallbackStart.getString("vfiMode"))
        } finally {
            server.shutdown()
        }
    }
}
