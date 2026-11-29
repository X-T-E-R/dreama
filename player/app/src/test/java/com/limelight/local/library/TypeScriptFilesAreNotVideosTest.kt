package com.limelight.local.library

import com.limelight.local.WebDav
import com.limelight.local.media.ContainerSupport
import com.limelight.local.media.WebDavSource
import com.limelight.local.smb.SmbEntry
import com.limelight.local.smb.SmbServerConfig
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/**
 * A code repository on a share holds TypeScript sources (`.ts`) next to, or instead of, videos.
 * Browse and the library scan list a .ts/.tp/.trp as a video only from [ContainerSupport.MIN_TS_BYTES]
 * on, or under it when it is a whole number of 188- or 192-byte packets, going by the size the
 * listing already gives, for every source.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TypeScriptFilesAreNotVideosTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var dav: MockWebServer

    private val big = 6L * 1024 * 1024
    private val small = 3_001L

    /** Name to size: what a project folder with a couple of recordings in it holds. */
    private val files = linkedMapOf(
        "index.ts" to small,
        "empty.ts" to 0L,
        "Clip.ts" to 188L * 2_000, // a short real clip: whole TS packets
        "Cut.TRP" to 192L * 500, // and whole M2TS-style packets
        "app.component.ts" to 40L * 1024,
        "lib.dom.d.ts" to 1_800L * 1024, // a large declaration file is still code
        "Recording.ts" to big,
        "Broadcast.TP" to big,
        "Satellite.trp" to ContainerSupport.MIN_TS_BYTES,
        "tiny.trp" to ContainerSupport.MIN_TS_BYTES - 1,
        "Short.mkv" to 10L, // the size rule is the .ts family's alone
        "notes.txt" to small,
    )
    private val videos = listOf("Clip.ts", "Cut.TRP", "Recording.ts", "Broadcast.TP", "Satellite.trp", "Short.mkv")

    @Before
    fun setUp() {
        dav = MockWebServer()
        dav.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(207)
                .setHeader("Content-Type", "application/xml; charset=utf-8")
                .setBody(multistatus("/dav/repo/"))
        }
        dav.start()
    }

    @After
    fun tearDown() {
        dav.shutdown()
    }

    private fun multistatus(self: String): String {
        val sb = StringBuilder("""<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">""")
        sb.append("<D:response><D:href>$self</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype>")
        sb.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
        for ((name, size) in files) {
            sb.append("<D:response><D:href>$self$name</D:href><D:propstat><D:prop><D:resourcetype/>")
            sb.append("<D:getcontentlength>$size</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
        }
        // A server that gives no length: kept, the open then says what it is
        sb.append("<D:response><D:href>${self}NoLength.ts</D:href><D:propstat><D:prop><D:resourcetype/>")
        sb.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
        sb.append("</D:multistatus>")
        return sb.toString()
    }

    private fun davServer() = WebDav.Server(dav.url("").toString().trimEnd('/'), "u", "not-a-real-secret", "NAS")

    @Test
    fun smbBrowseRuleAndLibraryScanKeepOnlyStreams() = runBlocking {
        val cfg = SmbServerConfig(id = "smb-t", name = "NAS", host = "nas-box", share = "work", user = "alice", password = "x")
        val entries = files.map { (name, size) -> SmbEntry(name, "/repo/$name", false, size, 0L) }
        // The predicate SmbSource's browse applies to each entry of a listing
        assertEquals(videos, entries.filter { ContainerSupport.isVideoFile(it.name, it.size) }.map { it.name })

        val driver = SmbLibraryDriver(cfg, lister = { _, _ -> entries }, reader = { _, _, _ -> null })
        val listing = driver.listFolder(DiscoveredFolder("/repo", "/repo", "repo", 0))
        assertEquals(videos.sorted(), listing.videos.map { it.fileName }.sorted())
    }

    @Test
    fun webDavBrowseAndLibraryScanKeepOnlyStreams() = runBlocking {
        val browse = WebDavSource(davServer()).browse("/dav/repo/", 0).items.map { it.id.substringAfterLast('/') }
        assertEquals((videos + "NoLength.ts").sorted(), browse.sorted())

        val http = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
        val driver = WebDavLibraryDriver(davServer(), session = WebDav.LibrarySession(http, 10_000, 10_000))
        val listing = driver.listFolder(DiscoveredFolder("/dav/repo", "/dav/repo/", "repo", 0))
        assertEquals((videos + "NoLength.ts").sorted(), listing.videos.map { it.fileName }.sorted())
    }

    @Test
    fun aLocalFolderKeepsOnlyStreams() = runBlocking {
        val root = temp.newFolder("repo")
        for ((name, size) in files) RandomAccessFile(File(root, name), "rw").use { it.setLength(size) }
        val driver = LocalDirectoryLibraryDriver(rootDir = root, sourceId = "local-test")
        val listing = driver.listFolder(driver.rootFolder())
        assertEquals(videos.sorted(), listing.videos.map { it.fileName }.sorted())
        assertEquals(big, listing.videos.single { it.fileName == "Recording.ts" }.sizeBytes)
    }
}
