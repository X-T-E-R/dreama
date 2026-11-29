package com.limelight.local.wall

import android.app.Application
import androidx.room.Room
import com.limelight.LimeLog
import com.limelight.local.library.DiscoveredFolder
import com.limelight.local.library.DiscoveredVideo
import com.limelight.local.library.FolderListing
import com.limelight.local.library.InMemoryLibraryScanPrefs
import com.limelight.local.library.LibraryScanner
import com.limelight.local.library.LibrarySourceDriver
import com.limelight.local.media.SourceKind
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WebDavSource
import com.limelight.local.stream.PhoneInputCopy
import com.limelight.local.stream.PhoneInputServer
import com.limelight.local.stream.PhoneSubmitResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WallModelWebDavRaceTest {

    private lateinit var app: Application
    private lateinit var db: WallDatabase
    private lateinit var scanner: LibraryScanner

    @Before
    fun setUp() {
        LibraryScanner.clearPlaybackHoldsForTest()
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        scanner = LibraryScanner(
            database = db,
            prefs = InMemoryLibraryScanPrefs(true),
            ioDispatcher = Dispatchers.IO.limitedParallelism(2),
            computeDispatcher = Dispatchers.Default.limitedParallelism(1),
        )
    }

    @After
    fun tearDown() {
        scanner.close()
        LibraryScanner.clearPlaybackHoldsForTest()
        runCatching { db.close() }
    }

    @Test
    fun librarySourceMutationQueue_rapidSaveThenRemove_neverResurrectsDeletedRows() = runBlocking {
        val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val queue = LibrarySourceMutationQueue(queueScope, Dispatchers.IO)
        try {
            repeat(30) { iter ->
                val slowDriver = DelayedWebDavDriver(
                    delayMs = (iter % 5).toLong() * 5L,
                    videos = listOf(
                        DiscoveredVideo("v-$iter-1", "雾港.2025.1080p.mkv", 1000L, 100L),
                        DiscoveredVideo("v-$iter-2", "三体.S01E01.1080p.mkv", 2000L, 100L),
                    ),
                )
                queue.enqueue { scanner.scanSource(slowDriver) }
                queue.enqueue { scanner.removeSource(WebDavSource.ID) }
                queue.drain()
                // Give any stray coroutine a chance to write if ordering were broken
                delay(10)
                val remaining = db.libraryFiles().listBySource(WebDavSource.ID)
                assertTrue(
                    "Iteration $iter resurrected deleted WebDAV rows: $remaining",
                    remaining.isEmpty(),
                )
            }
        } finally {
            queue.close()
            queueScope.cancel()
        }
    }

    @Test
    fun librarySourceMutationQueue_removeThenSave_strictFifoRetainsNewSource() = runBlocking {
        val oldDriver = DelayedWebDavDriver(
            delayMs = 0L,
            videos = listOf(DiscoveredVideo("old-1", "旧片.2020.1080p.mkv", 500L, 100L)),
        )
        assertTrue(scanner.scanSourceAndAwait(oldDriver).completed)
        assertEquals(1, db.libraryFiles().listBySource(WebDavSource.ID).size)

        val newDriver = DelayedWebDavDriver(
            delayMs = 5L,
            videos = listOf(DiscoveredVideo("new-1", "新片.2025.1080p.mkv", 800L, 200L)),
        )
        val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val queue = LibrarySourceMutationQueue(queueScope, Dispatchers.IO)
        try {
            queue.enqueue { scanner.removeSource(WebDavSource.ID) }
            queue.enqueue { scanner.scanSourceAndAwait(newDriver) }
            queue.drain()

            val rows = db.libraryFiles().listBySource(WebDavSource.ID)
            assertEquals(1, rows.size)
            assertEquals("new-1", rows.single().itemId)
        } finally {
            queue.close()
            queueScope.cancel()
        }
    }

    @Test
    fun librarySourceMutationQueue_drainReturnsOnceTheQueueIsClosed() = runBlocking {
        // 忘记密码 drains the wall's queue; a wall closing meanwhile must not leave it waiting
        val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val queue = LibrarySourceMutationQueue(queueScope, Dispatchers.IO)
        try {
            val blocker = CompletableDeferred<Unit>()
            queue.enqueue { blocker.await() }
            val draining = launch(Dispatchers.IO) { queue.drain() }
            delay(50L)
            assertFalse("still waiting on the queued work", draining.isCompleted)
            queue.close()
            withTimeout(5_000L) { draining.join() }
            // After close, drain does not even wait
            withTimeout(5_000L) { queue.drain() }
        } finally {
            queue.close()
            queueScope.cancel()
        }
    }

    @Test
    fun phoneInputServer_tmdbSecretAndAllowEmpty_neverEchoesRawKey_andAllowsBlankReset() {
        val fakeSecret = "test-secret-tmdb-key-not-real-9988"
        val received = CopyOnWriteArrayList<String>()
        val capturedLogs = CopyOnWriteArrayList<String>()
        val logger = Logger.getLogger(LimeLog::class.java.name)
        val handler = object : Handler() {
            override fun publish(record: LogRecord?) {
                record?.message?.let { capturedLogs += it }
            }
            override fun flush() {}
            override fun close() {}
        }
        logger.addHandler(handler)

        val copy = PhoneInputCopy(
            pageTitle = "TMDB Key",
            heading = "Enter Key",
            hint = "Leave empty to clear",
            codeLabel = "Code",
            codePlaceholder = "1234",
            valueLabel = "API Key",
            valuePlaceholder = "Paste key",
            submitLabel = "Save",
            errWrongCode = "Wrong code",
            errLockedOut = "Locked",
            errEmptyOrLong = "Invalid",
            doneTitle = "Done",
            doneSubtitle = "Close tab",
            doneCleared = "Cleared to built-in",
            doneSecretSaved = "Saved securely",
        )
        val server = PhoneInputServer(
            copy = copy,
            displayHost = "127.0.0.1",
            bindAddress = InetAddress.getLoopbackAddress(),
            allowEmpty = true,
            isSecret = true,
            onSubmitted = { value ->
                received += value
                PhoneSubmitResult.Accepted
            },
        ).start()
        try {
            // GET form must render password input and omit `required` on value field
            val (getStatus, getBody) = httpGet("${server.shortUrl}/?t=${server.token}")
            assertEquals(200, getStatus)
            assertTrue(getBody.contains("type=\"password\""))
            assertFalse("value input should allow empty submit", getBody.contains("name=\"value\" placeholder=\"Paste key\" autocomplete=\"off\" autocorrect=\"off\" autocapitalize=\"off\" required"))

            // POST secret must return 200 with masked last-4 only and NEVER echo raw secret
            val (postSecretStatus, postSecretBody) = httpPost(
                "${server.shortUrl}${PhoneInputServer.PATH_SUBMIT_QR}",
                "token=${URLEncoder.encode(server.token, "UTF-8")}&value=${URLEncoder.encode(fakeSecret, "UTF-8")}",
            )
            assertEquals(200, postSecretStatus)
            assertTrue("Expected masked tail 9988 in done page", postSecretBody.contains("••••9988"))
            assertFalse("Raw secret must never be echoed in done HTML", postSecretBody.contains(fakeSecret))

            // POST short secret (<= 8 chars) must NOT expose tail4, only doneSecretSaved copy
            val shortSecret = "12345678"
            val (postShortStatus, postShortBody) = httpPost(
                "${server.shortUrl}${PhoneInputServer.PATH_SUBMIT_QR}",
                "token=${URLEncoder.encode(server.token, "UTF-8")}&value=${URLEncoder.encode(shortSecret, "UTF-8")}",
            )
            assertEquals(200, postShortStatus)
            assertTrue("Short secret (<=8) must render doneSecretSaved", postShortBody.contains("Saved securely"))
            assertFalse("Short secret must not expose last 4 digits", postShortBody.contains("5678"))
            assertFalse("Raw short secret must never be echoed", postShortBody.contains(shortSecret))

            // POST blank value must be accepted and display doneCleared copy
            val (postEmptyStatus, postEmptyBody) = httpPost(
                "${server.shortUrl}${PhoneInputServer.PATH_SUBMIT_QR}",
                "token=${URLEncoder.encode(server.token, "UTF-8")}&value=",
            )
            assertEquals(200, postEmptyStatus)
            assertTrue(postEmptyBody.contains("Cleared to built-in"))

            assertEquals(listOf(fakeSecret, shortSecret, ""), received)
            for (line in capturedLogs) {
                assertFalse("Raw secret leaked in LimeLog: $line", line.contains(fakeSecret))
                assertFalse("Raw short secret leaked in LimeLog: $line", line.contains(shortSecret))
            }
        } finally {
            server.close()
            logger.removeHandler(handler)
        }
    }

    @Test
    fun runTmdbProbeAction_resetsProbingFlagOnCancellationAndError() = runBlocking {
        var probing = false
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()

        // 1) Cancellation mid-probe must reset probing back to false via try/finally
        val job = launch(Dispatchers.Default) {
            runTmdbProbeAction({ probing = it }) {
                started.complete(Unit)
                gate.await()
            }
        }
        started.await()
        assertTrue("Probing flag must be true while probe is running", probing)
        job.cancel()
        job.join()
        assertFalse("Probing flag must reset to false after cancellation", probing)

        // 2) Exception mid-probe must also reset probing back to false
        var threw = false
        try {
            runTmdbProbeAction({ probing = it }) {
                assertTrue(probing)
                error("boom")
            }
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertFalse("Probing flag must reset to false after exception", probing)
    }

    private fun httpGet(url: String): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 2000
            readTimeout = 2000
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it, StandardCharsets.UTF_8)).readText() }.orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }

    private fun httpPost(url: String, formBody: String): Pair<Int, String> {
        val bytes = formBody.toByteArray(StandardCharsets.UTF_8)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 2000
            readTimeout = 2000
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("Content-Length", bytes.size.toString())
        }
        return try {
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it, StandardCharsets.UTF_8)).readText() }.orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }

    private class DelayedWebDavDriver(
        private val delayMs: Long,
        private val videos: List<DiscoveredVideo>,
    ) : LibrarySourceDriver {
        override val sourceId: String = WebDavSource.ID
        override val sourceKind: SourceKind = SourceKind.WEBDAV

        override fun rootFolder(): DiscoveredFolder = DiscoveredFolder("/", "/", "", 0)

        override suspend fun listFolder(folder: DiscoveredFolder): FolderListing {
            if (delayMs > 0L) delay(delayMs)
            return FolderListing("/", emptyList(), videos, emptyList())
        }

        override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray? = null
    }
}
