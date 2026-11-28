package com.limelight.local

import com.limelight.local.plugin.InMemoryPluginStore
import com.limelight.local.plugin.LocalRedirectSocketFactory
import com.limelight.local.plugin.PluginPackageManager
import com.limelight.local.plugin.SoftwareAesSecretBox
import kotlinx.coroutines.CoroutineDispatcher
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
import org.junit.Assert.assertFalse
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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * A plugin answer for a session that was replaced while the plugin worked on it must not
 * change the new session: no state written, no `stop`/`start` for the reported sessions,
 * and the async call ends in `onDiscarded`. What the plugin set up for the answer is
 * released with one `stop` for its own session (protocol §11.5).
 *
 * Also how the reporting moves when a stream is replaced (URL refresh, rollback rebuild,
 * retry, close): the plugin always gets `stop` for the old session and `start` for the
 * new one, so the final `stop` reaches the session that played last.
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

    /**
     * After the stale answer is dropped, B's session still reports as itself, and the only
     * other report is the `stop` releasing each of [released] (sent from another coroutine,
     * so its place in the order is free).
     */
    private suspend fun assertOnlyBReports(bSession: String, reportsBefore: List<String>, released: List<String> = emptyList()) {
        assertTrue(session.reportPause(2_000L, 600_000L))
        awaitProgress(reportsBefore.size + 2 + released.size)
        Thread.sleep(200)
        val all = progress.toList()
        assertEquals("progress: $all", reportsBefore, all.take(reportsBefore.size))
        val rest = all.drop(reportsBefore.size)
        assertEquals("progress: $all", listOf("start|ep2|$bSession", "pause|ep2|$bSession"), rest.filterNot { it in released })
        assertEquals("progress: $all", released.sorted(), rest.filter { it in released }.sorted())
        assertEquals("1080p", session.committedQualityId)
    }

    /** Session id the test plugin gives the [n]th `playback` call of [inst] for [itemId]. */
    private fun sid(inst: String, itemId: String, n: Int) = inst.take(4) + "-" + itemId + "-" + n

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
        assertOnlyBReports(b.sessionId!!, before, released = listOf("stop|ep1|${sid(instA, "ep1", 2)}"))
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
        assertOnlyBReports(b.sessionId!!, before, released = listOf("stop|ep1|${sid(instA, "ep1", 2)}"))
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
        assertOnlyBReports(b.sessionId!!, emptyList(), released = listOf("stop|ep1|${sid(instA, "ep1", 1)}"))
    }

    @Test
    fun theAsyncCallbacksOfAReplacedItemEndInDiscarded(): Unit = runBlocking {
        // The player's real path: one instance, the newer load queued behind the held call.
        session.load(instA, "ep1", resumePositionMs = 0L, fallbackDurationMs = null)
        val calls = CopyOnWriteArrayList<String>()
        val loaded = CountDownLatch(2)

        clock.addAndGet(3_600_000L)
        val held = hold()
        session.rebuildCommittedAsync(30_000L, recorder("rebuild", calls, loaded))
        assertTrue(held.hit.await(10, TimeUnit.SECONDS))
        session.loadAsync(instA, "ep2", 0L, null, recorder("ep2", calls, loaded))
        held.release()

        assertTrue(loaded.await(10, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertEquals("calls: $calls", 2, calls.size)
        assertTrue("calls: $calls", "rebuild discarded" in calls)
        assertTrue("calls: $calls", calls.any { it.startsWith("ep2 loaded ") && it.contains("-ep2-") })
        // ep1 never started: its stream and the rebuilt one are released.
        awaitProgress(2)
        assertEquals(
            listOf("stop|ep1|${sid(instA, "ep1", 1)}", "stop|ep1|${sid(instA, "ep1", 2)}"),
            progress.toList().sorted(),
        )
    }

    // ---- Async results that land after a newer load: the callback gate ----

    /**
     * Holds every callback delivery until [release], so a test can start a newer load
     * between "the plugin answered" and "the player hears of it".
     */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val queued = LinkedBlockingQueue<Runnable>()
        @Volatile private var open = false
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (open) Dispatchers.IO.dispatch(context, block) else queued.add(block)
        }
        fun awaitQueued() {
            val deadline = System.currentTimeMillis() + 10_000L
            while (queued.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertTrue("no callback was queued", queued.isNotEmpty())
        }
        fun release() {
            open = true
            while (true) Dispatchers.IO.dispatch(EmptyCoroutineContext, queued.poll() ?: break)
        }
    }

    private fun heldSession(callbacks: HeldDispatcher) = PluginPlayerSession(
        openPluginSource = { id -> pm.openSource(id) { listOf(InetAddress.getByName("192.168.1.50")) } },
        clockMs = { clock.get() },
        progressIntervalMs = 10_000L,
        ioDispatcher = Dispatchers.IO,
        callbackDispatcher = callbacks,
    )

    private fun recorder(name: String, calls: MutableList<String>, done: CountDownLatch) = object : PluginPlayerSession.LoadCallback {
        override fun onLoaded(media: LoadedPluginMedia) { calls += "$name loaded ${media.sessionId}"; done.countDown() }
        override fun onFailed(error: Throwable) { calls += "$name failed $error"; done.countDown() }
        override fun onDiscarded() { calls += "$name discarded"; done.countDown() }
    }

    private fun refreshRecorder(calls: MutableList<String>, done: CountDownLatch) = object : PluginPlayerSession.RefreshCallback {
        override fun onRefreshed(media: LoadedPluginMedia) { calls += "refreshed ${media.sessionId}"; done.countDown() }
        override fun onNoRefreshNeeded() { calls += "no refresh"; done.countDown() }
        override fun onFailed(error: Throwable) { calls += "refresh failed $error"; done.countDown() }
        override fun onDiscarded() { calls += "refresh discarded"; done.countDown() }
    }

    /**
     * Runs [start] on a session whose callbacks are held, opens ep2 once it answered, and
     * returns the calls. The session is closed after, which releases ep2 (never started).
     */
    private fun answeredThenReplaced(
        prepare: suspend (PluginPlayerSession) -> Unit = {},
        start: (PluginPlayerSession, CountDownLatch, MutableList<String>) -> Unit,
    ): List<String> = runBlocking {
        val callbacks = HeldDispatcher()
        val s = heldSession(callbacks)
        try {
            prepare(s)
            val calls = CopyOnWriteArrayList<String>()
            val done = CountDownLatch(1)
            start(s, done, calls)
            callbacks.awaitQueued()
            s.load(instA, "ep2", resumePositionMs = 0L, fallbackDurationMs = null)
            callbacks.release()
            assertTrue(done.await(10, TimeUnit.SECONDS))
            Thread.sleep(200)
            calls.toList()
        } finally {
            s.close()
        }
    }

    @Test
    fun aLoadThatAnsweredBeforeANewerLoadStartedIsDiscarded() {
        val calls = answeredThenReplaced { s, done, calls ->
            s.loadAsync(instA, "ep1", 0L, null, recorder("ep1", calls, done))
        }
        assertEquals(listOf("ep1 discarded"), calls)
        // It had installed its stream, which never played: the newer load released it.
        assertReleased(sid(instA, "ep1", 1), sid(instA, "ep2", 2))
    }

    /** Every report was a `stop` releasing one of [sessions] (ep1's, then ep2's at close). */
    private fun assertReleased(vararg sessions: String) {
        awaitProgress(sessions.size)
        Thread.sleep(200)
        // A session id is the instance's first four characters, "-", the item, "-", a count.
        val expected = sessions.map { s -> "stop|" + s.drop(5).substringBeforeLast('-') + "|" + s }
        assertEquals("progress: $progress", expected.sorted(), progress.toList().sorted())
    }

    @Test
    fun aRebuildThatAnsweredBeforeANewerLoadStartedIsDiscarded() {
        val calls = answeredThenReplaced(prepare = { s -> s.load(instA, "ep1", 0L, null) }) { s, done, calls ->
            // The committed URLs are still valid: rebuilt without asking the plugin.
            s.rebuildCommittedAsync(30_000L, recorder("rebuild", calls, done))
        }
        assertEquals(listOf("rebuild discarded"), calls)
        assertReleased(sid(instA, "ep1", 1), sid(instA, "ep2", 2))
    }

    @Test
    fun aRefreshThatAnsweredBeforeANewerLoadStartedIsDiscarded() {
        val calls = answeredThenReplaced(prepare = { s -> s.load(instA, "ep1", 0L, null) }) { s, done, calls ->
            s.refreshAsync(30_000L, 403, true, refreshRecorder(calls, done))
        }
        assertEquals(listOf("refresh discarded"), calls)
        // ep1's first stream gave way to the refreshed one before it started; both are released.
        assertReleased(sid(instA, "ep1", 1), sid(instA, "ep1", 2), sid(instA, "ep2", 3))
    }

    @Test
    fun aQualityThatAnsweredBeforeANewerLoadStartedIsDiscardedAndReleased() {
        val calls = answeredThenReplaced(prepare = { s -> s.load(instA, "ep1", 0L, null) }) { s, done, calls ->
            s.prepareQualitySwitchAsync("720p", 30_000L, object : PluginPlayerSession.QualitySwitchCallback {
                override fun onPrepared(prepared: PreparedQualitySwitch) { calls += "prepared"; done.countDown() }
                override fun onFailed(error: Throwable) { calls += "failed $error"; done.countDown() }
                override fun onDiscarded() { calls += "discarded"; done.countDown() }
            })
        }
        assertEquals(listOf("discarded"), calls)
        // ep1's stream (never started) and the unused 720P stream are both released.
        assertReleased(sid(instA, "ep1", 1), sid(instA, "ep1", 2), sid(instA, "ep2", 3))
    }

    @Test
    fun closingBeforeTheAnswerStillEndsTheCallOnce(): Unit = runBlocking {
        session.load(instA, "ep1", resumePositionMs = 0L, fallbackDurationMs = null)
        val calls = CopyOnWriteArrayList<String>()
        val done = CountDownLatch(1)
        clock.addAndGet(3_600_000L)
        val held = hold()
        session.rebuildCommittedAsync(30_000L, recorder("rebuild", calls, done))
        assertTrue(held.hit.await(10, TimeUnit.SECONDS))
        session.close()
        // Whether or not the plugin call ends with the cancel, its answer is never used.
        held.release()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        Thread.sleep(300)
        assertEquals(listOf("rebuild discarded"), calls)
        assertTrue("progress: $progress", "stop|ep1|${sid(instA, "ep1", 1)}" in progress)
        assertTrue("progress: $progress", progress.all { it.startsWith("stop|ep1|") })
    }

    // ---- The reported session when the stream is replaced ----

    @Test
    fun aPausedRebuildStartsAndPausesTheNewSessionWhichGetsTheFinalStop(): Unit = runBlocking {
        session.load(instA, "ep1", resumePositionMs = 0L, fallbackDurationMs = null, quality = "720p")
        assertTrue(session.reportStart(500L, 600_000L))
        clock.addAndGet(3_600_000L)
        session.rebuildCommitted(30_000L, playing = false)
        assertTrue(session.reportStop(31_000L, 600_000L))
        awaitProgress(5)
        assertEquals(
            listOf(
                "start|ep1|${sid(instA, "ep1", 1)}",
                "stop|ep1|${sid(instA, "ep1", 1)}",
                "start|ep1|${sid(instA, "ep1", 2)}",
                "pause|ep1|${sid(instA, "ep1", 2)}",
                "stop|ep1|${sid(instA, "ep1", 2)}",
            ),
            progress.toList(),
        )
    }

    @Test
    fun aRetryOfAStartedItemStopsItsOldSession(): Unit = runBlocking {
        session.load(instA, "ep1", resumePositionMs = 0L, fallbackDurationMs = null)
        assertTrue(session.reportStart(500L, 600_000L))
        session.load(instA, "ep1", resumePositionMs = 20_000L, fallbackDurationMs = null)
        assertTrue(session.reportStart(20_000L, 600_000L))
        awaitProgress(3)
        // Two sessions, so the order of the old one's stop and the new one's start is free.
        assertEquals("start|ep1|${sid(instA, "ep1", 1)}", progress[0])
        assertEquals(
            listOf("start|ep1|${sid(instA, "ep1", 2)}", "stop|ep1|${sid(instA, "ep1", 1)}"),
            progress.drop(1).sorted(),
        )
    }

    @Test
    fun closingAStreamThatNeverStartedReleasesIt(): Unit = runBlocking {
        session.load(instA, "ep1", resumePositionMs = 0L, fallbackDurationMs = null)
        session.close()
        awaitProgress(1)
        assertEquals(listOf("stop|ep1|${sid(instA, "ep1", 1)}"), progress.toList())
    }

    @Test
    fun aRefreshDiscardedWhileTheNextItemLoadsFreesTheCoordinator(): Unit = runBlocking {
        // The player's real path (MUST 2): the next item's load holds, then the old stream fails.
        val first = CountDownLatch(1)
        session.loadAsync(instA, "ep1", 0L, null, recorder("ep1", CopyOnWriteArrayList(), first))
        assertTrue(first.await(10, TimeUnit.SECONDS))
        val held = hold()
        session.loadAsync(instA, "ep2", 0L, null, recorder("ep2", CopyOnWriteArrayList(), CountDownLatch(1)))
        assertTrue(held.hit.await(10, TimeUnit.SECONDS))

        val ended = CountDownLatch(1)
        val outcomes = CopyOnWriteArrayList<String>()
        val failures = CopyOnWriteArrayList<Throwable>()
        val coordinator = PluginRefreshCoordinator(object : PluginRefreshCoordinator.Host {
            override fun isDestroyedOrFinishing() = false
            override fun isReady() = true
            override fun isErrored() = false
            override fun currentPositionMs() = 30_000L
            override fun computeResumePositionMs() = 30_000L
            override fun shouldProactiveRefresh() = false
            override fun canAttemptReactiveRefresh(httpCode: Int?) = true
            override fun requestRefreshAsync(resumePosMs: Long, httpCode: Int?, callback: PluginPlayerSession.RefreshCallback) {
                session.refreshAsync(resumePosMs, httpCode, true, object : PluginPlayerSession.RefreshCallback {
                    override fun onRefreshed(media: LoadedPluginMedia) { callback.onRefreshed(media); outcomes += "refreshed"; ended.countDown() }
                    override fun onNoRefreshNeeded() { callback.onNoRefreshNeeded(); outcomes += "no refresh"; ended.countDown() }
                    override fun onFailed(error: Throwable) { callback.onFailed(error); outcomes += "failed"; ended.countDown() }
                    override fun onDiscarded() { callback.onDiscarded(); outcomes += "discarded"; ended.countDown() }
                })
            }
            override fun onBridgesRefreshStarted() = Unit
            override fun showRefreshingNotice() = Unit
            override fun onRefreshedMediaReady(media: LoadedPluginMedia, effectiveStartMs: Long) { outcomes += "media ready" }
            override fun onReactiveFailure(error: Throwable) { failures += error }
        })
        assertTrue(coordinator.tryTriggerReactiveRefresh(403, IllegalStateException("HTTP 403")))
        assertTrue(ended.await(10, TimeUnit.SECONDS))
        held.release()
        assertEquals(listOf("discarded"), outcomes)
        assertTrue(failures.isEmpty())
        assertFalse(coordinator.isRefreshInFlight)
    }
}
