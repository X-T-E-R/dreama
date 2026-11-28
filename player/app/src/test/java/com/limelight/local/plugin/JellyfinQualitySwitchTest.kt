package com.limelight.local.plugin

import com.limelight.local.PluginPlayerSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The built-in Jellyfin plugin and the host's quality switch together (protocol §11.5),
 * against the recorded Jellyfin 12 responses. The fake server gives every PlaybackInfo
 * call a new PlaySessionId, as Jellyfin does.
 *
 * - A switch stops the old PlaySessionId and starts the new one, also when paused (then
 *   the new one is reported paused), and each session keeps its own PlayMethod.
 * - So does a URL refresh that comes back with a new PlaySessionId, and the final
 *   `Stopped` goes to the session that played last, at the real position.
 * - A stream prepared for a switch that never played only ends its transcode
 *   (`DELETE /Videos/ActiveEncodings`); Jellyfin gets no `Stopped` for it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class JellyfinQualitySwitchTest {

    private val repoRoot = ManifestAndPermissionTest.locateRepoRoot()
    private val json = Json { ignoreUnknownKeys = true }
    private val jfDir = File(repoRoot, "plugins/jellyfin")
    private val fixtures = json.parseToJsonElement(File(jfDir, "fixtures/recorded-responses.json").readText()).jsonObject
    private val hevcMovieId = fixtures["_meta"]!!.jsonObject["ids"]!!.jsonObject["hevcMovieId"]!!.jsonPrimitive.content
    private val token = fixtures["authSuccess"]!!.jsonObject["AccessToken"]!!.jsonPrimitive.content

    /** "METHOD /path?query" for every progress and encoding request, in arrival order. */
    private val reports = CopyOnWriteArrayList<Pair<String, JsonObject?>>()
    private val sessionSeq = AtomicInteger(0)

    private lateinit var server: MockWebServer
    private lateinit var rootDir: File
    private lateinit var mgr: PluginPackageManager
    private lateinit var instanceId: String

    @Before
    fun setUp(): Unit = runBlocking {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                val path = url.encodedPath
                fun ok(el: JsonElement) = MockResponse().setResponseCode(200)
                    .addHeader("Content-Type", "application/json").setBody(el.toString())
                if (path == "/System/Info/Public") return ok(fixtures["systemInfoPublic"]!!)
                if (path == "/Users/AuthenticateByName") return ok(fixtures["authSuccess"]!!)
                if (!request.getHeader("Authorization").orEmpty().contains("""Token="$token"""")) {
                    return MockResponse().setResponseCode(401)
                }
                return when {
                    path.endsWith("/PlaybackInfo") -> {
                        val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        val direct = body["DeviceProfile"]!!.jsonObject["DirectPlayProfiles"].toString() != "[]"
                        val itemId = path.split("/")[2]
                        val recorded = fixtures["playbackInfo"]!!.jsonObject["$itemId:${if (direct) "direct" else "transcode"}"]!!.jsonObject
                        ok(JsonObject(recorded + ("PlaySessionId" to JsonPrimitive("ps-${sessionSeq.incrementAndGet()}"))))
                    }
                    Regex("^/Items/[^/]+$").matches(path) -> ok(fixtures["itemsById"]!!.jsonObject[path.split("/")[2]]!!)
                    path.startsWith("/Sessions/Playing") -> {
                        reports += "${request.method} $path" to json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        MockResponse().setResponseCode(204)
                    }
                    path == "/Videos/ActiveEncodings" -> {
                        reports += "${request.method} $path?playSessionId=${url.queryParameter("playSessionId")}" +
                            "&deviceId=${url.queryParameter("deviceId")?.substringBefore('-')}" to null
                        MockResponse().setResponseCode(204)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        rootDir = Files.createTempDirectory("d3-jf-quality").toFile()
        val okHttp = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .socketFactory(LocalRedirectSocketFactory("192.168.1.50", server.port))
            .build()
        mgr = PluginPackageManager(rootDir = rootDir, store = InMemoryPluginStore(), secretBox = SoftwareAesSecretBox(), okHttpClient = okHttp)
        mgr.installFromBytes(
            PackageManagerAndMigrationTest.buildPluginZip(
                manifestJson = File(jfDir, "manifest.json").readText(),
                mainJs = File(jfDir, "main.js").readText(),
                locales = mapOf("zh-CN" to File(jfDir, "locales/zh-CN.json").readText()),
            ),
        )
        instanceId = mgr.createInstance(
            pluginId = "dev.dreama.jellyfin",
            displayName = "客厅 Jellyfin",
            config = mapOf(
                "server" to JsonPrimitive("http://192.168.1.50:${server.port}"),
                "username" to JsonPrimitive("d3tester"),
                "password" to JsonPrimitive("correct-pw"),
                "quality" to JsonPrimitive("direct"),
            ),
        ).instanceId
        assertTrue(openSource().loginForm().ok)
    }

    @After
    fun tearDown() {
        runBlocking { mgr.shutdownAll() }
        server.shutdown()
        rootDir.deleteRecursively()
    }

    private suspend fun openSource(): PluginMediaSource =
        mgr.openSource(instanceId) { listOf(InetAddress.getByName("192.168.1.50")) }

    private fun newSession() = PluginPlayerSession(
        openPluginSource = { openSource() },
        ioDispatcher = Dispatchers.IO,
        callbackDispatcher = Dispatchers.IO,
    )

    private fun awaitReports(count: Int) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (reports.size < count && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals("reports: ${reports.map { it.first }}", count, reports.size)
    }

    private fun assertReport(index: Int, what: String, session: String, playMethod: String) {
        val (line, body) = reports[index]
        assertEquals(what, line)
        assertEquals(session, body!!["PlaySessionId"]!!.jsonPrimitive.content)
        assertEquals(playMethod, body["PlayMethod"]!!.jsonPrimitive.content)
    }

    @Test
    fun aSwitchStopsTheOldPlaySessionAndStartsTheNewOne(): Unit = runBlocking {
        val session = newSession()
        try {
            val first = session.load(instanceId, hevcMovieId, resumePositionMs = 0L, fallbackDurationMs = null)
            assertEquals("ps-1", first.sessionId)
            assertEquals("direct", first.selectedQualityId)
            assertTrue(session.reportStart(500L, DURATION_MS))
            awaitReports(1)
            assertReport(0, "POST /Sessions/Playing", "ps-1", "DirectPlay")

            // Playing: switch to 480P (a transcode) and land it.
            val to480 = session.prepareQualitySwitch("480p", positionMs = 1_000L)
            assertEquals("ps-2", to480.media.sessionId)
            assertTrue(session.commitQualitySwitch(to480, positionMs = 1_100L, durationMs = DURATION_MS, playing = true))
            awaitReports(3)
            assertReport(1, "POST /Sessions/Playing/Stopped", "ps-1", "DirectPlay")
            assertEquals(11_000_000L, reports[1].second!!["PositionTicks"]!!.jsonPrimitive.content.toLong())
            assertReport(2, "POST /Sessions/Playing", "ps-2", "Transcode")

            // Paused: switch to 720P; the new session starts and is reported paused at once.
            val to720 = session.prepareQualitySwitch("720p", positionMs = 2_000L)
            assertTrue(session.commitQualitySwitch(to720, positionMs = 2_000L, durationMs = DURATION_MS, playing = false))
            awaitReports(6)
            assertReport(3, "POST /Sessions/Playing/Stopped", "ps-2", "Transcode")
            assertReport(4, "POST /Sessions/Playing", "ps-3", "Transcode")
            assertReport(5, "POST /Sessions/Playing/Progress", "ps-3", "Transcode")
            assertEquals("true", reports[5].second!!["IsPaused"]!!.jsonPrimitive.content)
            // Playing again sends no second start.
            assertFalse(session.reportStart(2_100L, DURATION_MS))

            // A seek while paused, then the viewer leaves: the last session stops where they were.
            assertTrue(session.reportStop(3_300L, DURATION_MS))
            awaitReports(7)
            assertReport(6, "POST /Sessions/Playing/Stopped", "ps-3", "Transcode")
            assertEquals(33_000_000L, reports[6].second!!["PositionTicks"]!!.jsonPrimitive.content.toLong())
            Thread.sleep(300)
            assertEquals(7, reports.size)
        } finally {
            session.close()
        }
    }

    @Test
    fun aRefreshWithANewPlaySessionHandsTheReportingOverAndTheStopReachesIt(): Unit = runBlocking {
        val session = newSession()
        try {
            session.load(instanceId, hevcMovieId, resumePositionMs = 0L, fallbackDurationMs = null)
            assertTrue(session.reportStart(500L, DURATION_MS))
            awaitReports(1)
            // The stream answered 403: the refresh asks Jellyfin again, which gives ps-2.
            val refreshed = session.refreshIfExpiredOrFailed(1_000L, httpStatusCode = 403)
            assertEquals("ps-2", refreshed!!.sessionId)
            assertTrue(session.reportStop(3_000L, DURATION_MS))
            awaitReports(4)
            assertReport(0, "POST /Sessions/Playing", "ps-1", "DirectPlay")
            assertReport(1, "POST /Sessions/Playing/Stopped", "ps-1", "DirectPlay")
            assertEquals(10_000_000L, reports[1].second!!["PositionTicks"]!!.jsonPrimitive.content.toLong())
            assertReport(2, "POST /Sessions/Playing", "ps-2", "DirectPlay")
            assertReport(3, "POST /Sessions/Playing/Stopped", "ps-2", "DirectPlay")
            assertEquals(30_000_000L, reports[3].second!!["PositionTicks"]!!.jsonPrimitive.content.toLong())
            Thread.sleep(300)
            assertEquals(4, reports.size)
        } finally {
            session.close()
        }
    }

    @Test
    fun aPausedRefreshStartsThePausedNewSessionAndTheExitStopReachesIt(): Unit = runBlocking {
        val session = newSession()
        try {
            session.load(instanceId, hevcMovieId, resumePositionMs = 0L, fallbackDurationMs = null)
            assertTrue(session.reportStart(500L, DURATION_MS))
            assertTrue(session.reportPause(900L, DURATION_MS))
            awaitReports(2)
            session.refreshIfExpiredOrFailed(1_000L, httpStatusCode = 410, playing = false)
            // Exit right after: the stop goes out from the process-wide scope, after the handover.
            session.reportStopFireAndForget(2_500L, DURATION_MS)
            session.close()
            awaitReports(6)
            assertReport(2, "POST /Sessions/Playing/Stopped", "ps-1", "DirectPlay")
            assertReport(3, "POST /Sessions/Playing", "ps-2", "DirectPlay")
            assertReport(4, "POST /Sessions/Playing/Progress", "ps-2", "DirectPlay")
            assertEquals("true", reports[4].second!!["IsPaused"]!!.jsonPrimitive.content)
            assertReport(5, "POST /Sessions/Playing/Stopped", "ps-2", "DirectPlay")
            assertEquals(25_000_000L, reports[5].second!!["PositionTicks"]!!.jsonPrimitive.content.toLong())
        } finally {
            session.close()
        }
    }

    @Test
    fun aStreamPreparedButNeverPlayedOnlyEndsItsTranscode(): Unit = runBlocking {
        val session = newSession()
        try {
            session.load(instanceId, hevcMovieId, resumePositionMs = 0L, fallbackDurationMs = null)
            assertTrue(session.reportStart(500L, DURATION_MS))
            awaitReports(1)

            // Superseded or rolled back: the host hands the unused stream back.
            val unused = session.prepareQualitySwitch("480p", positionMs = 1_000L)
            session.abandonQualitySwitch(unused, positionMs = 1_100L)
            awaitReports(2)
            assertEquals("DELETE /Videos/ActiveEncodings?playSessionId=ps-2&deviceId=depth3d", reports[1].first)

            // The playing stream still reports as itself (the prepare did not overwrite it).
            assertTrue(session.reportPause(1_200L, DURATION_MS))
            awaitReports(3)
            assertReport(2, "POST /Sessions/Playing/Progress", "ps-1", "DirectPlay")
            assertTrue(session.reportStop(1_300L, DURATION_MS))
            awaitReports(4)
            assertReport(3, "POST /Sessions/Playing/Stopped", "ps-1", "DirectPlay")
            assertEquals("direct", session.committedQualityId)
        } finally {
            session.close()
        }
    }

    @Test
    fun aStopForAnItemThatNeverStartedIsStillAStop(): Unit = runBlocking {
        // Unchanged behaviour outside a quality switch: nothing of this item was started.
        val source = openSource()
        val pb = source.playback(hevcMovieId, quality = "480p")
        source.reportProgress(hevcMovieId, 2_500L, 4_000L, ProgressEvent.STOP, pb.sessionId)
        awaitReports(1)
        assertReport(0, "POST /Sessions/Playing/Stopped", pb.sessionId!!, "Transcode")
    }

    private companion object {
        /** The recorded HEVC clip: RunTimeTicks 40 230 000. */
        const val DURATION_MS = 4_023L
    }
}
