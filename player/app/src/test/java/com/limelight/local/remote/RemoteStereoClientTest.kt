package com.limelight.local.remote

import com.limelight.preferences.PreferenceConfiguration
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemoteStereoClientTest {

    @Test
    fun seekSessionPostsPositionMsAndReturnsStreamUrl() {
        val server = MockWebServer()
        server.start()
        val expectedStreamUrl = server.url("/session/sid-42/stream.ts?t=2").toString()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"sessionId":"sid-42","streamUrl":"$expectedStreamUrl","stereo":"sbs"}"""),
        )
        try {
            val base = server.url("").toString().trimEnd('/')
            val res = RemoteStereoClient.seekSession(base, "sid-42", 1_800_000L)
            assertTrue(res.ok)
            assertEquals("sid-42", res.sessionId)
            assertEquals(expectedStreamUrl, res.streamUrl)

            val req = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("POST", req.method)
            assertEquals("/session/sid-42/seek", req.path)
            val body = JSONObject(req.body.readUtf8())
            assertEquals(1_800_000L, body.getLong("positionMs"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun seekSessionFallsBackToStopAndStartOn404LegacyServer() {
        val server = MockWebServer()
        server.start()
        val expectedStreamUrl = server.url("/session/sid-new/stream.ts").toString()
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"sessionId":"sid-new","streamUrl":"$expectedStreamUrl","stereo":"sbs"}"""),
        )
        try {
            val base = server.url("").toString().trimEnd('/')
            val res = RemoteStereoClient.seekSession(
                host = base,
                sessionId = "sid-old",
                positionMs = 945_000L,
                fallbackUrl = "http://nas.local/movie.mkv",
                fallbackHeaders = mapOf("Authorization" to "Bearer tok"),
                fallbackEngine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_PRO2,
                fallbackMultiplier = 2.5f,
                fallbackConvergence = 0.25f,
            )
            assertTrue(res.ok)
            assertEquals("sid-new", res.sessionId)
            assertEquals(expectedStreamUrl, res.streamUrl)

            val seekReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/session/sid-old/seek", seekReq.path)
            val stopReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/session/stop", stopReq.path)
            assertEquals("sid-old", JSONObject(stopReq.body.readUtf8()).getString("sessionId"))
            val startReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/session/start", startReq.path)
            val startJson = JSONObject(startReq.body.readUtf8())
            assertEquals("http://nas.local/movie.mkv", startJson.getString("url"))
            assertEquals(945_000L, startJson.getLong("startMs"))
            assertEquals("depth_pro_2_s", startJson.getString("engine"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun paramConflaterCoalescesBurstInStrictOrderAndDeliversFinalRestingValue() {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val finalDelivered = CountDownLatch(1)
        val delivered = Collections.synchronizedList(ArrayList<Float>())

        val conflater = OffloadParamConflater(
            sender = { snap ->
                delivered.add(snap.multiplier)
                if (snap.multiplier == 1.0f) {
                    firstStarted.countDown()
                    releaseFirst.await(3, TimeUnit.SECONDS)
                }
                if (snap.multiplier == 5.0f) {
                    finalDelivered.countDown()
                }
            },
        )
        try {
            conflater.submit(OffloadParamSnapshot("http://127.0.0.1:9979", "s1", 1.0f, 0f, "local"))
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))

            // Burst 40 intermediate slider steps while first request is in-flight
            for (i in 11..50) {
                conflater.submit(OffloadParamSnapshot("http://127.0.0.1:9979", "s1", i / 10f, 0f, "local"))
            }
            releaseFirst.countDown()
            assertTrue(finalDelivered.await(2, TimeUnit.SECONDS))

            // Only first + final coalesced snapshot should be sent, in exact order with zero bounce
            assertEquals(listOf(1.0f, 5.0f), delivered)
        } finally {
            conflater.close()
        }
    }

    @Test
    fun startSessionSendsHevcAudioTrackAndInpaintAndParsesV3Response() {
        val server = MockWebServer()
        server.start()
        val streamUrl = server.url("/session/sid-v3/stream.ts").toString()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"ok":true,"sessionId":"sid-v3","streamUrl":"$streamUrl","stereo":"sbs","codec":"hevc","audioTrackIndex":2,"audioTracks":3,"inpaint":true}""",
                ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        try {
            val base = server.url("").toString().trimEnd('/')
            val res = RemoteStereoClient.startSession(
                host = base,
                url = "http://nas.local/anime.mkv",
                headers = mapOf("Referer" to "https://media.example.test/"),
                startMs = 45_000L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_PRO2,
                multiplier = 2.0f,
                convergence = 0.1f,
                codec = RemoteStereoClient.DEFAULT_CODEC,
                audioTrackIndex = 2,
                inpaint = true,
            )
            assertTrue(res.ok)
            assertEquals("sid-v3", res.sessionId)
            assertEquals("hevc", res.codec)
            assertEquals(2, res.audioTrackIndex)
            assertEquals(3, res.audioTracks)
            assertTrue(res.inpaint)

            val startReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            val startJson = JSONObject(startReq.body.readUtf8())
            assertEquals("hevc", startJson.getString("codec"))
            assertEquals(2, startJson.getInt("audioTrackIndex"))
            assertEquals(true, startJson.getBoolean("inpaint"))

            assertTrue(
                RemoteStereoClient.updateParams(
                    host = base,
                    sessionId = "sid-v3",
                    multiplier = 2.5f,
                    convergence = 0.05f,
                    engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_PRO2,
                    inpaint = true,
                ),
            )
            val paramReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            val paramJson = JSONObject(paramReq.body.readUtf8())
            assertEquals(true, paramJson.getBoolean("inpaint"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun shouldFallbackHevcToH264MatchesOnlyFirstVideoDecoderFailure() {
        assertTrue(RemoteStereoClient.shouldFallbackHevcToH264(4003, "hevc", false, "video/hevc"))
        assertTrue(RemoteStereoClient.shouldFallbackHevcToH264(4001, "HEVC", false, null))
        assertTrue(!RemoteStereoClient.shouldFallbackHevcToH264(4003, "hevc", true, "video/hevc"))
        assertTrue(!RemoteStereoClient.shouldFallbackHevcToH264(4003, "h264", false, "video/avc"))
        assertTrue(!RemoteStereoClient.shouldFallbackHevcToH264(4003, "hevc", false, "audio/mp4a-latm"))
        assertTrue(!RemoteStereoClient.shouldFallbackHevcToH264(2001, "hevc", false, "video/hevc"))
    }

    @Test
    fun sessionTrackerPreventsOrphanSessionsAcrossRapidConsecutiveSwitchesAndStaleCommits() {
        val liveSessions = Collections.synchronizedSet(LinkedHashSet<String>())
        val stoppedSessions = Collections.synchronizedList(ArrayList<String>())
        val tracker = OffloadSessionTracker { host, sid ->
            val key = "$host|$sid"
            liveSessions.remove(key)
            stoppedSessions.add(key)
        }

        // Initial active session sid0 on hostA
        liveSessions.add("hostA|sid0")
        assertTrue(tracker.commitOrStopStale("hostA", "sid0", stillValid = true))

        // Rapid consecutive switches: A (sidA) succeeds just before B (sidB) runs on control executor.
        // Because B stops via tracker.stopActiveNow() at execution time (never a stale worker snapshot),
        // sidA is guaranteed to be stopped before sidB starts!
        assertTrue(tracker.stopActiveNow())
        liveSessions.add("hostA|sidA")
        assertTrue(tracker.commitOrStopStale("hostA", "sidA", stillValid = true))

        assertTrue(tracker.stopActiveNow())
        liveSessions.add("hostB|sidB")
        assertTrue(tracker.commitOrStopStale("hostB", "sidB", stillValid = true))

        // Overlapping stale request C returns after gen advanced -> commitOrStopStale stops sidC immediately
        liveSessions.add("hostB|sidC_stale")
        assertTrue(!tracker.commitOrStopStale("hostB", "sidC_stale", stillValid = false))

        // Only sidB remains live; sid0, sidA, and sidC_stale were all cleanly stopped (zero orphans!)
        assertEquals(setOf("hostB|sidB"), liveSessions)
        assertEquals(listOf("hostA|sid0", "hostA|sidA", "hostB|sidC_stale"), stoppedSessions)
        assertEquals("sidB", tracker.currentSessionId())
        assertEquals("hostB", tracker.currentHost())

        // Final detach on teardown/destroy returns exact active (hostB, sidB)
        val detached = tracker.detachActive()
        assertEquals(ActiveOffloadSession("hostB", "sidB"), detached)
        assertEquals(null, tracker.currentSessionId())
    }

    @Test
    fun resolveContainerAudioIndexPreservesContainerOrdinalWhenFirstTrackUnsupported() {
        // Container has Track 0 = TrueHD (unsupported on headset), Track 1 = AAC Japanese, Track 2 = AAC Chinese
        val containerTracks = listOf("aud_truehd_0", "aud_aac_1", "aud_aac_2")
        // Selecting AAC Japanese must map to ffmpeg -map 0:a:1 (NOT 0!)
        assertEquals(1, RemoteStereoClient.resolveContainerAudioIndex("aud_aac_1", containerTracks, 0))
        assertEquals(2, RemoteStereoClient.resolveContainerAudioIndex("aud_aac_2", containerTracks, 0))
        assertEquals(0, RemoteStereoClient.resolveContainerAudioIndex("aud_truehd_0", containerTracks, 0))
        assertEquals(1, RemoteStereoClient.resolveContainerAudioIndex("missing", containerTracks, 1))
    }

    @Test
    fun startSessionMaps422EgressErrorSeparatelyFrom401And403AuthErrors() {
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("").toString().trimEnd('/')

            // 1a. Typed HTTP 422 from stereo-server egress policy (Fake-IP / blocked port) -> egress_blocked
            server.enqueue(
                MockResponse()
                    .setResponseCode(422)
                    .setBody("""{"error_code":"egress_blocked","detail":"egress blocked: resolved IP 198.18.0.1 is non-public"}"""),
            )
            val egressRes = RemoteStereoClient.startSession(
                host = base,
                url = "https://cdn.example.test:4483/video.m4s",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0f,
            )
            assertTrue(!egressRes.ok)
            assertTrue("Expected egress_blocked, got ${egressRes.error}", egressRes.error!!.startsWith("egress_blocked"))

            // 1b. Non-egress HTTP 422 (FastAPI schema validation array) -> http_422, NEVER egress_blocked
            server.enqueue(
                MockResponse()
                    .setResponseCode(422)
                    .setBody("""{"detail":[{"loc":["body","url"],"msg":"Field required"}]}"""),
            )
            val schema422Res = RemoteStereoClient.startSession(
                host = base,
                url = "https://cdn.example.test/video.mp4",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0f,
            )
            assertTrue(!schema422Res.ok)
            assertEquals("http_422", schema422Res.error)

            // 2. HTTP 401 -> auth_required
            server.enqueue(
                MockResponse()
                    .setResponseCode(401)
                    .addHeader("WWW-Authenticate", "Bearer")
                    .setBody("""{"error_code":"auth_required","detail":"Authentication required"}"""),
            )
            val unauthRes = RemoteStereoClient.startSession(
                host = base,
                url = "https://cdn.example.test/video.mp4",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0f,
            )
            assertTrue(!unauthRes.ok)
            assertEquals("auth_required", unauthRes.error)

            // 3. HTTP 403 peer_denied (typed & legacy Loopback access only) -> peer_denied, NEVER auth_required
            server.enqueue(
                MockResponse()
                    .setResponseCode(403)
                    .setBody("""{"error_code":"peer_denied","detail":"Loopback access only"}"""),
            )
            val peerDeniedRes = RemoteStereoClient.startSession(
                host = base,
                url = "https://cdn.example.test/video.mp4",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0f,
            )
            assertTrue(!peerDeniedRes.ok)
            assertEquals("peer_denied", peerDeniedRes.error)
            assertEquals("peer_denied", RemoteStereoClient.classifyHttpError(403, """{"detail":"Loopback access only"}"""))

            // 4. Bare/non-JSON 403 AND upstream 403 mentioning "token" without auth challenge -> NEVER auth_required
            server.enqueue(MockResponse().setResponseCode(403).setBody(""))
            val bare403Res = RemoteStereoClient.startSession(
                host = base,
                url = "https://cdn.example.test/video.mp4",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0f,
            )
            assertTrue(!bare403Res.ok)
            assertEquals("http_403", bare403Res.error)

            val mediaToken403 = RemoteStereoClient.classifyHttpError(
                403,
                """{"detail":"upstream media server rejected token parameter"}""",
            )
            assertTrue("Upstream media 403 mentioning token must not map to auth_required: $mediaToken403", mediaToken403 != "auth_required")

            // 5. Legacy 403 with explicit WWW-Authenticate challenge -> auth_required
            assertEquals(
                "auth_required",
                RemoteStereoClient.classifyHttpError(403, """{"detail":"forbidden"}""", "Bearer"),
            )

            // 6. Seek endpoint: non-egress 422 ("positionMs is required") vs typed 422 egress_blocked
            server.enqueue(
                MockResponse()
                    .setResponseCode(422)
                    .setBody("""{"detail":"positionMs is required"}"""),
            )
            val seekInvalid = RemoteStereoClient.seekSession(base, "sess-1", 10_000L)
            assertTrue(!seekInvalid.ok)
            assertEquals("http_422: positionMs is required", seekInvalid.error)

            server.enqueue(
                MockResponse()
                    .setResponseCode(422)
                    .setBody("""{"error_code":"egress_blocked","detail":"redirect to 198.18.0.5 blocked"}"""),
            )
            val seekEgress = RemoteStereoClient.seekSession(base, "sess-1", 10_000L)
            assertTrue(!seekEgress.ok)
            assertTrue("Expected egress_blocked on seek, got ${seekEgress.error}", seekEgress.error!!.startsWith("egress_blocked"))

            // 7. Ordinary media fetch/not-found failures MUST NOT be misclassified as egress_blocked
            server.enqueue(
                MockResponse()
                    .setResponseCode(404)
                    .setBody("""{"error_code":"media_not_found","detail":"Local media file does not exist"}"""),
            )
            val missingFileRes = RemoteStereoClient.startSession(
                host = base,
                url = "/srv/media/missing.mp4",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0f,
            )
            assertTrue(!missingFileRes.ok)
            assertEquals("media_not_found: Local media file does not exist", missingFileRes.error)
            assertTrue(!missingFileRes.error!!.startsWith("egress_blocked"))

            server.enqueue(
                MockResponse()
                    .setResponseCode(502)
                    .setBody("""{"error_code":"upstream_unreachable","detail":"DNS resolution failed for 'cdn.invalid'"}"""),
            )
            val dnsFailRes = RemoteStereoClient.startSession(
                host = base,
                url = "https://cdn.invalid/video.mp4",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0f,
            )
            assertTrue(!dnsFailRes.ok)
            assertEquals("upstream_unreachable: DNS resolution failed for 'cdn.invalid'", dnsFailRes.error)
            assertTrue(!dnsFailRes.error!!.startsWith("egress_blocked"))

            // 8. Legacy untyped 422 containing "Unsupported" (substring "port") must stay http_422, not egress_blocked
            assertEquals(
                "http_422: Unsupported container format",
                RemoteStereoClient.classifyHttpError(422, """{"detail":"Unsupported container format"}"""),
            )
            assertEquals(
                "egress_blocked: Outbound port 22 is not permitted by egress policy",
                RemoteStereoClient.classifyHttpError(422, """{"detail":"Outbound port 22 is not permitted by egress policy"}"""),
            )
        } finally {
            server.shutdown()
        }
    }
}
