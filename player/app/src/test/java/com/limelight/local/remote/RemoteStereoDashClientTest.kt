package com.limelight.local.remote

import com.limelight.preferences.PreferenceConfiguration
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemoteStereoDashClientTest {

    @Test
    fun startSessionSerializesDualStreamAndClassifies403EgressVs401Auth() {
        val server = MockWebServer()
        server.start()
        val streamUrl = server.url("/stream/s-dash.ts?g=1").toString()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok":true,"sessionId":"s-dash","generation":1,"streamUrl":"$streamUrl","stereo":"sbs","codec":"hevc","audioTracks":1,"hasAudio":true,"separateAudioAccepted":true}""",
            ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(422)
                .addHeader("X-Stereo-Error-Code", "disallowed_high_port")
                .setBody("""{"error_code":"disallowed_high_port","detail":"Outbound port 4483 is not permitted by egress policy"}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(401).setBody(
                """{"detail":"Authentication required"}""",
            ),
        )
        try {
            val base = server.url("").toString().trimEnd('/')
            val okRes = RemoteStereoClient.startSession(
                host = base,
                url = "https://upos-sz-mirrorcos.bilivideo.com/v.m4s",
                headers = mapOf("Referer" to "https://www.bilibili.com/"),
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0.0f,
                backupUrls = listOf("https://backup.bilivideo.com/v.m4s"),
                audioUrl = "https://upos-sz-mirrorcos.bilivideo.com/a.m4s",
                audioBackupUrls = listOf("https://backup.bilivideo.com/a.m4s"),
            )
            assertTrue(okRes.ok)
            assertTrue(okRes.separateAudioAccepted)
            val body = JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals("https://backup.bilivideo.com/v.m4s", body.getJSONArray("backupUrls").getString(0))
            assertEquals("https://upos-sz-mirrorcos.bilivideo.com/a.m4s", body.getString("audioUrl"))
            assertEquals("https://backup.bilivideo.com/a.m4s", body.getJSONArray("audioBackupUrls").getString(0))

            val egressRes = RemoteStereoClient.startSession(
                host = base,
                url = "https://upos-sz-mirrorcos.bilivideo.com:4483/v.m4s",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0.0f,
            )
            assertFalse(egressRes.ok)
            assertTrue("Expected egress_blocked, got ${egressRes.error}", egressRes.error.startsWith("egress_blocked"))

            val authRes = RemoteStereoClient.startSession(
                host = base,
                url = "https://upos-sz-mirrorcos.bilivideo.com/v.m4s",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0.0f,
            )
            assertFalse(authRes.ok)
            assertEquals("auth_required", authRes.error)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun legacyServerIgnoringAudioUrlEvenWithEmbeddedHasAudioTrueIsRejectedAndStopped() {
        val server = MockWebServer()
        server.start()
        val streamUrl = server.url("/stream/legacy-wrong-audio.ts?g=1").toString()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok":true,"sessionId":"legacy-wrong","generation":1,"streamUrl":"$streamUrl","stereo":"sbs","codec":"hevc","audioTracks":1,"hasAudio":true,"separateAudioAccepted":"true"}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"stopped":true}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok":true,"sessionId":"legacy-seek","generation":2,"streamUrl":"$streamUrl","stereo":"sbs","codec":"hevc","separateAudioAccepted":false}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"stopped":true}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok":true,"gpu":"Old GPU","default_engine":"ultimate_dav2","engines":{"ultimate_dav2":{"label":"Fast","ready":true}},"features":{"seek_endpoint":true}}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok":true,"sessionId":"legacy-direct","generation":1,"streamUrl":"$streamUrl","stereo":"sbs","codec":"hevc","audioTracks":1,"hasAudio":true}""",
            ),
        )
        try {
            val base = server.url("").toString().trimEnd('/')
            RemoteStereoClient.invalidateHealthCache(base)

            val res1 = RemoteStereoClient.startSession(
                host = base,
                url = "https://upos.example.com/v_with_wrong_embedded_audio.mp4",
                headers = mapOf("Referer" to "https://www.bilibili.com/"),
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0.0f,
                audioUrl = "https://upos.example.com/a_dub.m4s",
                audioHeaders = emptyMap(),
            )
            assertFalse(res1.ok)
            assertEquals(RemoteStereoClient.ERR_DUAL_STREAM_NOT_SUPPORTED, res1.error)

            val reqStart = server.takeRequest(2, TimeUnit.SECONDS)!!
            val startJson = JSONObject(reqStart.body.readUtf8())
            assertTrue(startJson.has("audioHeaders"))
            assertEquals(0, startJson.getJSONObject("audioHeaders").length())

            val reqStop = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/session/stop", reqStop.path)
            assertEquals("legacy-wrong", JSONObject(reqStop.body.readUtf8()).getString("sessionId"))

            val seekRes = RemoteStereoClient.seekSession(
                host = base,
                sessionId = "legacy-seek",
                positionMs = 12_000L,
                fallbackUrl = "https://upos.example.com/v.m4s",
                fallbackAudioUrl = "https://upos.example.com/a.m4s",
            )
            assertFalse(seekRes.ok)
            assertEquals(RemoteStereoClient.ERR_DUAL_STREAM_NOT_SUPPORTED, seekRes.error)
            assertEquals("/session/legacy-seek/seek", server.takeRequest(2, TimeUnit.SECONDS)!!.path)
            assertEquals("/session/stop", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

            val health = RemoteStereoClient.checkHealth(base)
            assertTrue(health.ok)
            server.takeRequest(2, TimeUnit.SECONDS)!!

            val res2 = RemoteStereoClient.startSession(
                host = base,
                url = "https://upos.example.com/v.m4s",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0.0f,
                audioUrl = "https://upos.example.com/a.m4s",
            )
            assertFalse(res2.ok)
            assertEquals(RemoteStereoClient.ERR_DUAL_STREAM_NOT_SUPPORTED, res2.error)

            val resDirect = RemoteStereoClient.startSession(
                host = base,
                url = "https://cdn.example.com/movie.mp4",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0.0f,
            )
            assertTrue(resDirect.ok)
            assertEquals("legacy-direct", resDirect.sessionId)
            assertEquals("/session/start", server.takeRequest(2, TimeUnit.SECONDS)!!.path)
        } finally {
            RemoteStereoClient.invalidateHealthCache()
            server.shutdown()
        }
    }

    @Test
    fun structuredErrorCodeHeaderDistinguishesLanRestrictedEgressAuthAndDraining() {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse().setResponseCode(403)
                .addHeader("X-Stereo-Error-Code", "egress_blocked")
                .setBody("""{"detail":"Access to loopback address is forbidden"}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(403)
                .addHeader("X-Stereo-Error-Code", "lan_restricted")
                .setBody("""{"detail":"Loopback access only"}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(503)
                .addHeader("X-Stereo-Error-Code", "session_draining")
                .setBody("""{"detail":"Previous generation still draining"}"""),
        )
        try {
            val base = server.url("").toString().trimEnd('/')
            val rEgress = RemoteStereoClient.startSession(
                host = base,
                url = "http://127.0.0.1/a.mp4",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0.0f,
            )
            assertEquals("egress_blocked", rEgress.error)

            val rLan = RemoteStereoClient.startSession(
                host = base,
                url = "https://cdn.example.com/a.mp4",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0.0f,
            )
            assertEquals("lan_restricted", rLan.error)

            val rDrain = RemoteStereoClient.seekSession(
                host = base,
                sessionId = "s-drain",
                positionMs = 5_000L,
            )
            assertFalse(rDrain.ok)
            assertEquals("session_draining", rDrain.error)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun parseHealthJsonReadsDualStreamFailoverAndSeparateAudioFeatures() {
        val snap = RemoteStereoDiscovery.parseHealthJson(
            """
            {
              "ok": true,
              "gpu": "Test GPU",
              "default_engine": "ultimate_dav2",
              "supported_codecs": ["hevc", "h264"],
              "engines": {"ultimate_dav2": {"label": "Fast", "ready": true}},
              "enhancer": {"vsr_ready": true, "vfi_ready": true, "vsr_modes": ["off", "auto", "fast", "anime"], "vfi_modes": ["off", "rife_2x"]},
              "features": {
                "dual_stream_dash": true,
                "cdn_failover": true,
                "separate_audio_confirmation": true,
                "vsr": true,
                "vfi": true
              }
            }
            """.trimIndent(),
        )
        assertTrue(snap.reachable)
        assertTrue(snap.dualStreamDash)
        assertTrue(snap.cdnFailover)
        assertTrue(snap.separateAudioConfirmation)
        assertTrue(snap.vsrReady)
        assertTrue(snap.vfiReady)
        assertTrue(snap.vsrModes.contains("anime"))
        assertTrue(snap.vfiModes.contains("rife_2x"))
    }
}
