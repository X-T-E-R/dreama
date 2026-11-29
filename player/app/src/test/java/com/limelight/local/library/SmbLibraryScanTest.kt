package com.limelight.local.library

import android.app.Application
import androidx.room.Room
import com.limelight.local.media.SourceKind
import com.limelight.local.media.WallDatabase
import com.limelight.local.smb.SmbEntry
import com.limelight.local.smb.SmbException
import com.limelight.local.smb.SmbFailure
import com.limelight.local.smb.SmbServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.InterruptedIOException
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** [SmbLibraryDriver] under the real [LibraryScanner] and Room, over an in-memory share. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmbLibraryScanTest {

    private lateinit var app: Application
    private lateinit var db: WallDatabase

    private val cfg = SmbServerConfig(
        id = "smb-t1", name = "客厅 NAS", host = "nas", share = "影视", subfolder = "/媒体库",
        user = "alice", password = "not-a-real-secret",
    )
    private val mtime = 1_737_374_400_000L // 2025-01-20 12:00 UTC

    private val movieNfo = """
        <movie>
          <title>雾港</title>
          <originaltitle>Fog Harbor</originaltitle>
          <year>2025</year>
          <uniqueid type="tmdb">842675</uniqueid>
        </movie>
    """.trimIndent().toByteArray(StandardCharsets.UTF_8)

    /** Folder path -> children, as SmbFs.list returns them (one call per folder). */
    private val tree = ConcurrentHashMap<String, List<SmbEntry>>()
    private val failing = ConcurrentHashMap<String, SmbFailure>()
    private val listings = Collections.synchronizedList(ArrayList<String>())
    private val reads = Collections.synchronizedList(ArrayList<String>())

    private fun dir(parent: String, name: String) = SmbEntry(name, "$parent/$name", true, 0, mtime)
    private fun file(parent: String, name: String, size: Long) = SmbEntry(name, "$parent/$name", false, size, mtime)

    private fun buildTree() {
        val root = "/媒体库"
        val movies = "$root/电影"
        val movie = "$movies/雾港 (2025)"
        val shows = "$root/剧集"
        val season = "$shows/潮汐表/Season 1"
        tree[root] = listOf(dir(root, "电影"), dir(root, "剧集"), file(root, "让子弹飞 2010.mkv", 1_500_000_000L))
        tree[movies] = listOf(dir(movies, "雾港 (2025)"))
        tree[movie] = listOf(
            file(movie, "雾港.2025.2160p.mkv", 8_000_000_000L),
            file(movie, "movie.nfo", movieNfo.size.toLong()),
            file(movie, "poster.jpg", 12_000),
        )
        tree[shows] = listOf(dir(shows, "潮汐表"))
        tree["$shows/潮汐表"] = listOf(dir("$shows/潮汐表", "Season 1"))
        tree[season] = listOf(
            file(season, "潮汐表 S01E01.mkv", 500_000_000L),
            file(season, "潮汐表 S01E02.mkv", 520_000_000L),
        )
    }

    private fun driver(lister: ((SmbServerConfig, String) -> List<SmbEntry>)? = null) = SmbLibraryDriver(
        cfg,
        lister = lister ?: { c, path ->
            assertEquals(cfg.id, c.id)
            listings += path
            failing[path]?.let { throw SmbException(it, "fake ${it.name}") }
            tree[path] ?: throw SmbException(SmbFailure.NOT_FOUND, "fake: no folder")
        },
        reader = { _, path, _ ->
            reads += path
            if (path.endsWith("movie.nfo")) movieNfo else null
        },
    )

    private fun scanner(folderTimeoutMs: Long = 15_000L) = LibraryScanner(
        database = db,
        prefs = InMemoryLibraryScanPrefs(),
        ioDispatcher = Dispatchers.IO.limitedParallelism(2),
        computeDispatcher = Dispatchers.Default.limitedParallelism(1),
        thermalPausedFlow = MutableStateFlow(false),
        folderTimeoutMs = folderTimeoutMs,
    )

    @Before
    fun setUp() {
        LibraryScanner.clearPlaybackHoldsForTest()
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java).allowMainThreadQueries().build()
        buildTree()
    }

    @After
    fun tearDown() {
        LibraryScanner.clearPlaybackHoldsForTest()
        runCatching { db.close() }
    }

    @Test
    fun scansWithOneListingPerFolderAndReadsOnlyTheNfo() = runBlocking {
        val driver = driver()
        assertEquals(SourceKind.SMB, driver.sourceKind)
        assertEquals("/媒体库", driver.rootFolder().folderPath)

        val r = scanner().scanSourceAndAwait(driver)
        assertTrue(r.completed)
        assertEquals(0, r.failedFolders)
        assertEquals(4, r.discoveredVideos)
        // Every folder listed exactly once, and nothing else was asked of the server
        assertEquals(tree.keys.sorted(), listings.sorted())
        assertEquals(listings.size, listings.toSet().size)
        assertEquals(listOf("/媒体库/电影/雾港 (2025)/movie.nfo"), reads.toList())

        val rows = db.libraryFiles().listBySource(cfg.id).associateBy { it.fileName }
        assertEquals(4, rows.size)
        val film = rows.getValue("雾港.2025.2160p.mkv")
        // Item ids are share paths; size and mtime come from the listing
        assertEquals("/媒体库/电影/雾港 (2025)/雾港.2025.2160p.mkv", film.itemId)
        assertEquals(8_000_000_000L, film.sizeBytes)
        assertEquals(mtime, film.modifiedAt)

        val title = db.titles().get(TitleKeys.tmdbMovie("842675"))!!
        assertEquals("雾港", title.title)
        assertEquals("NFO", title.provider)
        val poster = SidecarArtLocator.decode(title.posterUrl)!!
        assertEquals(cfg.id, poster.sourceId)
        assertEquals("/媒体库/电影/雾港 (2025)/poster.jpg", poster.path)
        assertNull(db.librarySources().get(cfg.id)!!.lastError)
    }

    @Test
    fun anUnreachableServerOrAFailedFolderNeverWipesEntries() = runBlocking {
        val scanner = scanner()
        val driver = driver()
        assertTrue(scanner.scanSourceAndAwait(driver).completed)
        assertEquals(4, db.libraryFiles().countBySource(cfg.id))

        // Server gone: the root listing fails, the scan stops, every row stays as it was
        failing["/媒体库"] = SmbFailure.HOST_UNREACHABLE
        val down = scanner.scanSourceAndAwait(driver)
        assertFalse(down.completed)
        assertEquals(0, down.markedMissing)
        assertEquals(4, db.libraryFiles().countBySource(cfg.id))
        assertTrue(db.libraryFiles().listBySource(cfg.id).all { it.missingSince == null })
        val err = db.librarySources().get(cfg.id)!!.lastError
        assertNotNull(err)
        assertFalse("no credentials in the stored error", err!!.contains("not-a-real-secret"))

        // One folder denied: the rest scans, that folder's episodes are not marked missing
        failing.clear()
        failing["/媒体库/剧集"] = SmbFailure.ACCESS_DENIED
        val partial = scanner.scanSourceAndAwait(driver)
        assertTrue(partial.completed)
        assertEquals(1, partial.failedFolders)
        assertEquals(0, partial.markedMissing)
        assertEquals(4, db.libraryFiles().countBySource(cfg.id))
        assertTrue(db.libraryFiles().listBySource(cfg.id).all { it.missingSince == null })

        // A file that is really gone, in a folder that listed fine, is marked missing
        failing.clear()
        tree["/媒体库"] = tree.getValue("/媒体库").filterNot { it.name.startsWith("让子弹飞") }
        val gone = scanner.scanSourceAndAwait(driver)
        assertTrue(gone.completed)
        assertEquals(1, gone.markedMissing)
        assertNotNull(db.libraryFiles().listBySource(cfg.id).single { it.fileName.startsWith("让子弹飞") }.missingSince)
    }

    @Test
    fun startingPlaybackInterruptsAListingAndTheFolderIsRetriedAfterwards() = runBlocking {
        val slowArrived = CountDownLatch(1)
        val slowAttempts = AtomicInteger(0)
        val root = "/媒体库"
        val fakeTree = mapOf(
            root to listOf(dir(root, "A_Slow"), dir(root, "Z_Fast")),
            "$root/A_Slow" to listOf(file("$root/A_Slow", "SlowMovie.2024.1080p.mkv", 1000)),
            "$root/Z_Fast" to listOf(file("$root/Z_Fast", "FastMovie.2024.1080p.mkv", 1000)),
        )
        val driver = driver { _, path ->
            if (path == "$root/A_Slow" && slowAttempts.incrementAndGet() == 1) {
                slowArrived.countDown()
                try {
                    Thread.sleep(10_000)
                } catch (e: InterruptedException) {
                    // What SmbFs does with an interrupted smbj wait
                    throw InterruptedIOException("smb list cancelled")
                }
            }
            fakeTree.getValue(path)
        }
        val tokenA = Any()
        val scanner = scanner()
        val deferred = async(Dispatchers.Default) { scanner.scanSourceAndAwait(driver) }
        assertTrue(slowArrived.await(5, TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        LibraryScanner.acquirePlaybackHold(tokenA)
        delay(300)
        assertEquals("nothing scans while the film plays", 0, db.libraryFiles().countBySource(cfg.id))
        LibraryScanner.releasePlaybackHold(tokenA)
        val res = deferred.await()
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(res.completed)
        assertEquals("an interrupted listing is not a failed folder", 0, res.failedFolders)
        assertEquals(2, slowAttempts.get())
        assertEquals(2, db.libraryFiles().countBySource(cfg.id))
        assertTrue("the blocked listing gave way at once (${ms}ms)", ms < 4_000)
    }

    @Test
    fun anInterruptedCallNeverLeavesTheIoThreadInterrupted() = runBlocking(Dispatchers.IO) {
        val driver = driver { _, _ ->
            Thread.currentThread().interrupt()
            throw InterruptedIOException("smb list cancelled")
        }
        try {
            driver.listFolder(driver.rootFolder())
        } catch (e: InterruptedIOException) {
            // expected
        }
        assertFalse(Thread.currentThread().isInterrupted)
    }
}
