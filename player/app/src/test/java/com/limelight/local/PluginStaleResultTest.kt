package com.limelight.local

import com.limelight.local.plugin.InMemoryPluginStore
import com.limelight.local.plugin.LocalRedirectSocketFactory
import com.limelight.local.plugin.PluginPackageManager
import com.limelight.local.plugin.SoftwareAesSecretBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A plugin answer for a session that was replaced while the plugin worked on it must not
 * change the new session: no state written, no `stop`/`start` sent, no callback.
 *
 * The test plugin's `playback` waits on the fake server's `/gate`, which the test can hold.
 * Two instances of it run on separate runtimes, so a newer load can finish while the older
 * call is still held (calls on one instance are serial, protocol §11.1).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PluginStaleResultTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var pm: PluginPackageManager
    private lateinit var session: PluginPlayerSession
    private lateinit var instA: String
    private lateinit var instB: String
    private val clock = AtomicLong(System.currentTimeMillis())

    /** "event|itemId|session" for every progress report, in arrival order. */
    private val progress = CopyOnWriteArrayList<String>()

    /** Set before a call to hold its `/gate` request until [Gate.release]. */
    private val gate = AtomicReference<Gate?>(null)

    private class Gate {
        val hit = CountDownLatch(1)
        private val open = CountDownLatch(1)
        fun release() = open.countDown()
        fun await() = open.await(10, TimeUnit.SECONDS)
    }

    @Before
    fun setUp(): Unit = runBlocking {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                return when (path) {
                    "/gate" -> {
                        gate.getAndSet(null)?.let { it.hit.countDown(); it.await() }
                        MockResponse().setResponseCode(204)
                    }
                    "/progress" -> {
                        progress += request.body.readUtf8()
                        MockResponse().setResponseCode(204)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val baseUrl = "http://192.168.1.50:${server.port}"
        val okHttp = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .socketFactory(LocalRedirectSocketFactory("192.168.1.50", server.port))
            .build()
        pm = PluginPackageManager(
            rootDir = tempFolder.newFolder("plugins"),
            store = InMemoryPluginStore(),
            secretBox = SoftwareAesSecretBox(),
            okHttpClient = okHttp,
        )
        pm.installFromBytes(pluginZip())
        instA = pm.createInstance("dev.dreama.staletest", "A", config = mapOf("server" to JsonPrimitive(baseUrl))).instanceId
        instB = pm.createInstance("dev.dreama.staletest", "B", config = mapOf("server" to JsonPrimitive(baseUrl))).instanceId
        session = PluginPlayerSession(
            openPluginSource = { id -> pm.openSource(id) { listOf(InetAddress.getByName("192.168.1.50")) } },
            clockMs = { clock.get() },
            progressIntervalMs = 10_000L,
            ioDispatcher = Dispatchers.IO,
            callbackDispatcher = Dispatchers.IO,
        )
    }

    @After
    fun tearDown(): Unit = runBlocking {
        gate.getAndSet(null)?.release()
        session.close()
        pm.shutdownAll()
        server.shutdown()
    }

    private fun pluginZip(): ByteArray {
        val manifest = """
            {
              "api": 1,
              "id": "dev.dreama.staletest",
              "name": "StaleTest",
              "version": "1.0.0",
              "minApp": "1.0.0",
              "author": "depth3d",
              "description": "Holds playback on the test server's gate",
              "license": "GPL-3.0-or-later",
              "multiInstance": true,
              "capabilities": ["progress"],
              "auth": "none",
              "permissions": { "hosts": [], "userHosts": true, "lan": true },
              "config": [ { "key": "server", "type": "url", "label": "Server", "required": true } ]
            }
        """.trimIndent()
        val mainJs = """
            let n = 0;
            export default {
              async home(ctx) { return []; },
              async browse(ctx) { return { items: [] }; },
              async detail(ctx, id) { return { id, kind: "movie", title: id, durationMs: 600000 }; },
              async playback(ctx, { itemId, quality = null }) {
                n += 1;
                const q = quality || "1080p";
                await ctx.fetch(ctx.config.server + "/gate");
                return {
                  url: ctx.config.server + "/" + itemId + "-" + q + "-" + n + ".mp4",
                  durationMs: 600000,
                  expiresAt: Date.now() + 3600000,
                  session: ctx.instanceId.slice(0, 4) + "-" + itemId + "-" + n,
                  qualities: [
                    { id: "1080p", label: "1080P", selected: q === "1080p" },
                    { id: "720p", label: "720P", selected: q === "720p" }
                  ]
                };
              },
              async reportProgress(ctx, p) {
                await ctx.fetch(ctx.config.server + "/progress", {
                  method: "POST",
                  headers: { "Content-Type": "text/plain" },
                  body: p.event + "|" + p.itemId + "|" + p.session
                });
              }
            };
        """.trimIndent()
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifest.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("main.js"))
            zos.write(mainJs.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return out.toByteArray()
    }

    private fun awaitProgress(count: Int) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (progress.size < count && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals("progress: $progress", count, progress.size)
    }

    private fun hold(): Gate = Gate().also { gate.set(it) }

    /** Plays [itemId] on instance B while instance A's call is held, then reports as the new session. */
    private suspend fun replaceWithB(itemId: String): LoadedPluginMedia {
        val media = session.load(instB, itemId, resumePositionMs = 0L, fallbackDurationMs = null)
        assertTrue(session.reportStart(1_000L, 600_000L))
        return media
    }

    /** After the stale answer is dropped, B's session still reports as itself and nothing else was sent. */
    private suspend fun assertOnlyBReports(bSession: String, reportsBefore: List<String>) {
        assertTrue(session.reportPause(2_000L, 600_000L))
        awaitProgress(reportsBefore.size + 2)
        assertEquals(reportsBefore + listOf("start|ep2|$bSession", "pause|ep2|$bSession"), progress.toList())
        assertEquals("1080p", session.committedQualityId)
    }

    @Test
    fun aRollbackRebuildForAReplacedItemChangesNothing(): Unit = runBlocking {
        session.load(instA, "ep1", resumePositionMs = 0L, fallbackDurationMs = null, quality = "720p")
        assertTrue(session.reportStart(500L, 600_000L))
        awaitProgress(1)
        val before = progress.toList()
        // Past the URL's refresh time, so the rebuild asks the plugin again.
        clock.addAndGet(3_600_000L)

        val held = hold()
        val rebuild = async(Dispatchers.IO) { runCatching { session.rebuildCommitted(30_000L) } }
        assertTrue(held.hit.await(10, TimeUnit.SECONDS))
        clock.set(System.currentTimeMillis())
        val b = replaceWithB("ep2")
        held.release()

        val result = rebuild.await()
        assertTrue("${result.exceptionOrNull()}", result.exceptionOrNull() is StalePlaybackResultException)
        assertOnlyBReports(b.sessionId!!, before)
    }

    @Test
    fun aUrlRefreshForAReplacedItemChangesNothing(): Unit = runBlocking {
        session.load(instA, "ep1", resumePositionMs = 0L, fallbackDurationMs = null)
        assertTrue(session.reportStart(500L, 600_000L))
        awaitProgress(1)
        val before = progress.toList()

        val held = hold()
        val refresh = async(Dispatchers.IO) { runCatching { session.refreshIfExpiredOrFailed(30_000L, httpStatusCode = 403) } }
        assertTrue(held.hit.await(10, TimeUnit.SECONDS))
        val b = replaceWithB("ep2")
        held.release()

        val result = refresh.await()
        assertTrue("${result.exceptionOrNull()}", result.exceptionOrNull() is StalePlaybackResultException)
        assertOnlyBReports(b.sessionId!!, before)
    }

    @Test
    fun aUrlRefreshWhileTheNextItemIsStillLoadingChangesNothing(): Unit = runBlocking {
        session.load(instA, "ep1", resumePositionMs = 0L, fallbackDurationMs = null)
        assertTrue(session.reportStart(500L, 600_000L))
        awaitProgress(1)
        val before = progress.toList()

        // B's load has begun (and holds) but has not replaced A's session yet.
        val held = hold()
        val next = async(Dispatchers.IO) { session.load(instB, "ep2", resumePositionMs = 0L, fallbackDurationMs = null) }
        assertTrue(held.hit.await(10, TimeUnit.SECONDS))
        val refresh = runCatching { session.refreshIfExpiredOrFailed(30_000L, httpStatusCode = 403) }
        assertTrue("${refresh.exceptionOrNull()}", refresh.exceptionOrNull() is StalePlaybackResultException)
        held.release()

        val b = next.await()
        assertTrue(session.reportStart(1_000L, 600_000L))
        assertOnlyBReports(b.sessionId!!, before)
    }

    @Test
    fun aLoadThatANewerLoadOvertookChangesNothing(): Unit = runBlocking {
        val held = hold()
        val first = async(Dispatchers.IO) {
            runCatching { session.load(instA, "ep1", resumePositionMs = 0L, fallbackDurationMs = null, quality = "720p") }
        }
        assertTrue(held.hit.await(10, TimeUnit.SECONDS))
        val b = replaceWithB("ep2")
        held.release()

        val result = first.await()
        assertTrue("${result.exceptionOrNull()}", result.exceptionOrNull() is StalePlaybackResultException)
        assertOnlyBReports(b.sessionId!!, emptyList())
    }

    @Test
    fun theAsyncCallbacksOfAReplacedItemAreNeverCalled(): Unit = runBlocking {
        // The player's real path: one instance, the newer load queued behind the held call.
        session.load(instA, "ep1", resumePositionMs = 0L, fallbackDurationMs = null)
        val calls = CopyOnWriteArrayList<String>()
        val loaded = CountDownLatch(1)

        clock.addAndGet(3_600_000L)
        val held = hold()
        session.rebuildCommittedAsync(30_000L, object : PluginPlayerSession.LoadCallback {
            override fun onLoaded(media: LoadedPluginMedia) { calls += "rebuild loaded" }
            override fun onFailed(error: Throwable) { calls += "rebuild failed" }
        })
        assertTrue(held.hit.await(10, TimeUnit.SECONDS))
        session.loadAsync(instA, "ep2", 0L, null, object : PluginPlayerSession.LoadCallback {
            override fun onLoaded(media: LoadedPluginMedia) { calls += "ep2 loaded ${media.sessionId}"; loaded.countDown() }
            override fun onFailed(error: Throwable) { calls += "ep2 failed $error"; loaded.countDown() }
        })
        held.release()

        assertTrue(loaded.await(10, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertEquals(1, calls.size)
        assertTrue(calls[0], calls[0].startsWith("ep2 loaded ") && calls[0].contains("-ep2-"))
    }
}
