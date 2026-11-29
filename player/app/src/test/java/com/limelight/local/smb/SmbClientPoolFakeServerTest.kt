package com.limelight.local.smb

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The pool against [FakeSmb2Server]: how many logins a refused account costs, the READ size a
 * connection settles on, and how quickly an idle session on a vanished host is let go.
 */
class SmbClientPoolFakeServerTest {

    private val servers = ArrayList<FakeSmb2Server>()
    private val pools = ArrayList<SmbClientPool>()

    private fun server(dialect: Int = 0x0202, largeMtu: Boolean = false, maxRead: Int = 8 * 1024 * 1024, reject: Boolean = false) =
        FakeSmb2Server(dialect, largeMtu, maxRead, reject).also { servers += it }

    private fun pool(
        idleMs: Long = SmbClientPool.DEFAULT_IDLE_MS,
        requestTimeoutMs: Long = 4_000,
        clock: () -> Long = System::nanoTime,
    ) = SmbClientPool(idleMs = idleMs, connectTimeoutMs = 2_000, requestTimeoutMs = requestTimeoutMs, nanoClock = clock)
        .also { pools += it }

    private fun cfg(port: Int, password: String = "not-a-real-secret") = SmbServerConfig(
        id = "smb-fake", name = "Fake", host = "127.0.0.1", port = port, share = "media",
        user = "alice", password = password,
    )

    private fun failureOf(block: () -> Unit): SmbFailure {
        try {
            block()
        } catch (e: SmbException) {
            return e.failure
        }
        fail("expected an SmbException")
        throw AssertionError()
    }

    @After
    fun tearDown() {
        pools.forEach { it.closeAll() }
        servers.forEach { it.close() }
    }

    @Test
    fun aRefusedAccountCostsOneLoginPerUserAction() {
        val server = server(reject = true)
        var now = 0L
        val pool = pool(clock = { now })
        val cfg = cfg(server.port)
        val opener = SmbjFileOpener(pool)

        // The form's check: one login, refused
        assertEquals(SmbFailure.AUTH_FAILED, failureOf { SmbConnector.validate(cfg, pool) })
        assertEquals(1, server.sessionSetups.get())

        // What a failed playback drags along (the open, the size probe, the sidecar listing,
        // a library scan) hears the same answer without asking the server again
        repeat(3) { assertEquals(SmbFailure.AUTH_FAILED, failureOf { opener.open(cfg, "/电影/a.mkv") }) }
        assertEquals(SmbFailure.AUTH_FAILED, failureOf { SmbFs.list(cfg, "/", pool) })
        assertEquals(SmbFailure.AUTH_FAILED, failureOf { pool.openBareSession(cfg).close() })
        assertEquals("answered from memory", 1, server.sessionSetups.get())
        assertEquals("not even a TCP connection", 1, server.connections.get())

        // 重试 / 检查设置: asked once more, then remembered again
        pool.forgetAuthFailures()
        repeat(2) { assertEquals(SmbFailure.AUTH_FAILED, failureOf { opener.open(cfg, "/电影/a.mkv") }) }
        assertEquals(2, server.sessionSetups.get())

        // The memory fades by itself
        now += TimeUnit.MILLISECONDS.toNanos(SmbClientPool.DEFAULT_AUTH_FAILURE_TTL_MS - 1_000)
        assertEquals(SmbFailure.AUTH_FAILED, failureOf { opener.open(cfg, "/电影/a.mkv") })
        assertEquals(2, server.sessionSetups.get())
        now += TimeUnit.MILLISECONDS.toNanos(2_000)
        assertEquals(SmbFailure.AUTH_FAILED, failureOf { opener.open(cfg, "/电影/a.mkv") })
        assertEquals(3, server.sessionSetups.get())

        // The form listing shares, a source edit (evict), the form's check: each asks once
        assertEquals(SmbFailure.AUTH_FAILED, failureOf { SmbConnector.listShares(cfg, pool) })
        assertEquals(4, server.sessionSetups.get())
        pool.evict(cfg)
        assertEquals(SmbFailure.AUTH_FAILED, failureOf { opener.open(cfg, "/电影/a.mkv") })
        assertEquals(5, server.sessionSetups.get())
        assertEquals(SmbFailure.AUTH_FAILED, failureOf { SmbConnector.validate(cfg, pool) })
        assertEquals(6, server.sessionSetups.get())

        // Another password is another account: nothing remembered for it
        assertEquals(SmbFailure.AUTH_FAILED, failureOf { opener.open(cfg(server.port, "typed-again"), "/电影/a.mkv") })
        assertEquals(7, server.sessionSetups.get())
        assertEquals(server.sessionSetups.get(), server.refusedLogins.get())
    }

    @Test
    fun anAccountThatGetsInIsNotRemembered() {
        val server = server()
        val pool = pool()
        val cfg = cfg(server.port)
        pool.acquire(cfg).close()
        assertEquals("NTLM: negotiate, then authenticate", 2, server.sessionSetups.get())
        pool.acquire(cfg).close()
        assertEquals("the pooled session is reused", 2, server.sessionSetups.get())
        // The password fixed on the server side: after 重试 the same account gets in
        pool.evict(cfg)
        server.rejectLogins = true
        assertEquals(SmbFailure.AUTH_FAILED, failureOf { pool.acquire(cfg).close() })
        server.rejectLogins = false
        pool.forgetAuthFailure(cfg)
        pool.acquire(cfg).close()
        pool.evict(cfg)
        pool.acquire(cfg).close()
        assertEquals(1, server.refusedLogins.get())
        assertEquals(2 + 1 + 2 + 2, server.sessionSetups.get())
    }

    @Test
    fun aDotLocalNameConnectsThroughTheResolverAndATypoIsHostNotFound() {
        val server = server()
        val loopback = java.net.InetAddress.getLoopbackAddress()
        val resolver = SmbHostResolver(
            mdns = { name -> if (name == "nas-box.local") loopback else null },
            dns = { name -> throw java.net.UnknownHostException(name) },
        )
        val pool = SmbClientPool(connectTimeoutMs = 2_000, requestTimeoutMs = 4_000, resolver = resolver).also { pools += it }
        pool.acquire(cfg(server.port).copy(host = "nas-box.local")).close()
        pool.acquire(cfg(server.port).copy(host = "nas-box")).close() // the bare name finds it too
        assertEquals(2, server.connections.get())

        val t0 = System.nanoTime()
        assertEquals(SmbFailure.HOST_NOT_FOUND, failureOf { pool.acquire(cfg(server.port).copy(host = "nas-typo.local")).close() })
        assertEquals(SmbFailure.HOST_NOT_FOUND, failureOf { SmbConnector.validate(cfg(server.port).copy(host = "nas-typo"), pool) })
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1_000)
        assertEquals(2, server.connections.get())
    }

    @Test
    fun anAddressThatCouldNotBeReachedIsLookedUpAgain() {
        val lookups = AtomicInteger()
        val loopback = java.net.InetAddress.getLoopbackAddress()
        val resolver = SmbHostResolver(mdns = { lookups.incrementAndGet(); loopback }, dns = { throw java.net.UnknownHostException(it) })
        val pool = SmbClientPool(connectTimeoutMs = 2_000, requestTimeoutMs = 4_000, resolver = resolver).also { pools += it }
        val closedPort = java.net.ServerSocket(0).use { it.localPort }
        val cfg = cfg(closedPort).copy(host = "nas-box.local")
        repeat(2) { assertEquals(SmbFailure.HOST_UNREACHABLE, failureOf { pool.acquire(cfg).close() }) }
        assertEquals("a refused connect drops the remembered address", 2, lookups.get())

        // One that connects stays remembered
        val server = server()
        pool.acquire(cfg(server.port).copy(host = "nas-box.local")).close()
        pool.closeAll()
        pool.acquire(cfg(server.port).copy(host = "nas-box.local")).close()
        assertEquals(3, lookups.get())
    }

    @Test
    fun aStaleRememberedAddressIsLookedUpOnceMoreBeforeReporting() {
        val server = server()
        val lookups = AtomicInteger()
        // The address the name had (nothing listens on the IPv6 loopback at this port), then
        // the one it has now, as after a new DHCP lease or on another network
        var answer: java.net.InetAddress = java.net.InetAddress.getByName("::1")
        val resolver = SmbHostResolver(mdns = { lookups.incrementAndGet(); answer }, dns = { throw java.net.UnknownHostException(it) })
        val pool = SmbClientPool(connectTimeoutMs = 2_000, requestTimeoutMs = 4_000, resolver = resolver).also { pools += it }
        val cfg = cfg(server.port).copy(host = "nas-box.local")
        resolver.resolve(cfg.host)
        answer = java.net.InetAddress.getLoopbackAddress()

        // The remembered address is refused: one fresh lookup, and its answer connects, no error
        pool.acquire(cfg).close()
        assertEquals(2, lookups.get())
        assertEquals(1, server.connections.get())

        // A fresh lookup that answers the same unreachable address reports it, after one more ask
        pool.closeAll()
        val closedPort = java.net.ServerSocket(0).use { it.localPort }
        val gone = cfg(closedPort).copy(host = "nas-box.local")
        assertEquals(SmbFailure.HOST_UNREACHABLE, failureOf { pool.acquire(gone).close() })
        assertEquals(3, lookups.get())
    }

    @Test
    fun anInterruptWhileAnotherThreadConnectsIsACancellation() {
        // A server that takes the connection and never answers NEGOTIATE: the first thread is
        // stuck connecting, the second waits for it to finish with the same server
        val silent = java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
        val accepted = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
        Thread({ while (!silent.isClosed) runCatching { accepted += silent.accept() } }, "silent-smb").apply { isDaemon = true }.start()
        val pool = pool(requestTimeoutMs = 10_000)
        val cfg = cfg(silent.localPort)
        try {
            val first = Thread { runCatching { pool.acquire(cfg).close() } }.apply { start() }
            val t0 = System.nanoTime()
            while (accepted.isEmpty() && System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(3)) Thread.sleep(5)
            assertEquals(1, accepted.size)

            val result = AtomicReference<Throwable?>()
            val second = Thread { result.set(runCatching { pool.acquire(cfg).close() }.exceptionOrNull()) }.apply { start() }
            Thread.sleep(200)
            assertTrue("waiting for the other connect", second.isAlive)
            val t1 = System.nanoTime()
            second.interrupt()
            second.join(5_000)
            val ms = (System.nanoTime() - t1) / 1_000_000
            val e = result.get()
            assertTrue("ended ${ms}ms after the interrupt: ${e?.javaClass?.simpleName}", e is InterruptedIOException)
            assertTrue(ms < 1_000)
            assertEquals(SmbFailure.CANCELLED, SmbErrors.classify(e!!))
            assertEquals("no second connection", 1, accepted.size)
            first.interrupt()
            first.join(5_000)
        } finally {
            silent.close()
            accepted.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun withoutMultiCreditAReadIsOneCreditWhateverTheServerAdvertises() {
        // SMB 2.0.2 offering an 8 MiB MaxReadSize: smbj still puts at most 64 KiB on the wire
        val s202 = server(dialect = 0x0202, maxRead = 8 * 1024 * 1024)
        pool().acquire(cfg(s202.port)).use { assertEquals(64 * 1024, it.entry.maxReadSize) }

        // SMB 2.1 without LARGE_MTU: the same
        val s21 = server(dialect = 0x0210, largeMtu = false, maxRead = 1024 * 1024)
        pool().acquire(cfg(s21.port)).use { assertEquals(64 * 1024, it.entry.maxReadSize) }

        // SMB 2.1 with LARGE_MTU: the negotiated size, within what smbj buffers
        val mtu = server(dialect = 0x0210, largeMtu = true, maxRead = 1024 * 1024)
        pool().acquire(cfg(mtu.port)).use { assertEquals(1024 * 1024, it.entry.maxReadSize) }
        val huge = server(dialect = 0x0210, largeMtu = true, maxRead = 64 * 1024 * 1024)
        pool().acquire(cfg(huge.port)).use { assertEquals(SmbClientPool.MAX_READ_BUFFER, it.entry.maxReadSize) }

        assertEquals(64 * 1024, SmbClientPool.effectiveMaxReadSize(false, 8 * 1024 * 1024))
        assertEquals(64 * 1024, SmbClientPool.effectiveMaxReadSize(true, 4096))
    }

    @Test
    fun anIdleSessionOnAHostThatWentAwayIsDroppedQuickly() {
        val server = server()
        // A long request timeout: smbj's own tree and session close would wait it out twice
        val pool = pool(idleMs = 200, requestTimeoutMs = 10_000)
        pool.acquire(cfg(server.port)).close()
        assertEquals(1, pool.openConnectionCount())
        server.silent = true
        val t0 = System.nanoTime()
        while (pool.openConnectionCount() > 0 && System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(15)) Thread.sleep(20)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals(0, pool.openConnectionCount())
        assertTrue("reaped in ${ms}ms", ms < 3_000)
    }

    @Test
    fun noLeasesAreAskedForSoClosingNeverWaitsOnCachedFolders() {
        // With directory leases smbj keeps every listed folder open on the server and closes
        // each one, waiting for its answer, when the connection goes
        // (the client offers them in its NEGOTIATE whatever dialect the server picks)
        val server = server()
        pool().acquire(cfg(server.port)).close()
        val caps = server.clientCapabilities
        assertTrue("negotiated", caps >= 0)
        assertEquals("no LEASING", 0, caps and 0x02)
        assertEquals("no DIRECTORY_LEASING", 0, caps and 0x20)
        assertEquals("multi-credit still offered", 0x04, caps and 0x04)
    }

    @Test
    fun aGracefulCloseStillSaysGoodbye() {
        val server = server()
        val pool = pool()
        pool.acquire(cfg(server.port)).close()
        pool.closeAll()
        val t0 = System.nanoTime()
        while (pool.openConnectionCount() > 0 && System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5)) Thread.sleep(20)
        assertEquals(0, pool.openConnectionCount())
        assertEquals(1, server.logoffs.get())
    }

    @Test
    fun anInterruptWhileOpeningAFileIsACancellation() {
        // The server never answers the CREATE, so the open is waiting on smbj when interrupted
        val server = server()
        val pool = pool(requestTimeoutMs = 10_000)
        val opener = SmbjFileOpener(pool)
        val cfg = cfg(server.port)
        pool.acquire(cfg).close() // logged in already, as when a seek reopens the file
        val result = AtomicReference<Throwable?>()
        val t = Thread {
            result.set(runCatching { opener.open(cfg, "/电影/a.mkv").close() }.exceptionOrNull())
        }
        t.start()
        Thread.sleep(300)
        val t0 = System.nanoTime()
        t.interrupt()
        t.join(5_000)
        val ms = (System.nanoTime() - t0) / 1_000_000
        val e = result.get()
        assertTrue("open ended ${ms}ms after the interrupt: ${e?.javaClass?.simpleName}", e is InterruptedIOException)
        assertTrue(ms < 2_000)
        assertEquals(SmbFailure.CANCELLED, SmbErrors.classify(e!!))
    }

    @Test
    fun aHandleLetGoOnAnInterruptedThreadIsClosedOnTheServer() {
        // Media3 interrupts its loading thread to cancel a load (every seek during a read, and
        // the player's release), and closes the data source on that thread with the flag still
        // set; smbj's wait for a credit gives up at once on such a thread (SmbBlurayStreamTest
        // has the same through the data source)
        val path = "/电影/a.mkv"
        val server = FakeSmb2Server(files = mapOf(path to ByteArray(200_000) { it.toByte() })).also { servers += it }
        val pool = pool()
        val cfg = cfg(server.port)
        val opener = SmbjFileOpener(pool)

        val file = opener.open(cfg, path)
        assertEquals(4_096, file.readAsync(0, 4_096).get().count)
        assertEquals(1, server.openFiles)
        Thread.currentThread().interrupt()
        file.close()
        assertTrue("the interrupt is kept for whoever asked for it", Thread.interrupted())
        awaitClosed(server)

    }

    @Test
    fun twentyOpensInterruptedWhileTheServerOpensTheFileLeaveNoHandleOpen() {
        // Each CREATE is interrupted after it reached the server and before its answer: the file
        // is open there, so a caller that just gave up would leave a handle for every seek
        val path = "/电影/a.mkv"
        val server = FakeSmb2Server(files = mapOf(path to ByteArray(100_000))).also { servers += it }
        val pool = pool()
        val cfg = cfg(server.port)
        val opener = SmbjFileOpener(pool)
        opener.open(cfg, path).close() // logged in already, as when a seek reopens the file
        awaitClosed(server)
        val logins = server.sessionSetups.get()
        server.createDelayMs = 250

        var slowest = 0L
        repeat(20) { i ->
            val received = server.createsReceived.get()
            val result = AtomicReference<Throwable?>()
            val t = Thread { result.set(runCatching { opener.open(cfg, path).close() }.exceptionOrNull()) }
            t.start()
            val t0 = System.nanoTime()
            while (server.createsReceived.get() == received && System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(3)) {
                Thread.sleep(1)
            }
            assertEquals("CREATE $i reached the server", received + 1, server.createsReceived.get())
            val t1 = System.nanoTime()
            t.interrupt()
            t.join(5_000)
            slowest = maxOf(slowest, (System.nanoTime() - t1) / 1_000_000)
            val e = result.get()
            assertTrue("open $i: ${e?.javaClass?.simpleName}", e is InterruptedIOException)
            assertEquals(SmbFailure.CANCELLED, SmbErrors.classify(e!!))
        }
        // The caller returned before the answer came, not after it
        assertTrue("an interrupted open waited ${slowest}ms", slowest < 200)
        awaitClosed(server, waitMs = 10_000)
        assertEquals(21, server.creates.get())
        // Closed on the session already open: no new login, no second connection
        assertEquals(logins, server.sessionSetups.get())
        assertEquals(1, server.connections.get())
        server.createDelayMs = 0
        opener.open(cfg, path).close()
        awaitClosed(server)
    }

    private fun awaitClosed(server: FakeSmb2Server, waitMs: Long = 3_000) {
        val t0 = System.nanoTime()
        while (server.openFiles > 0 && System.nanoTime() - t0 < TimeUnit.MILLISECONDS.toNanos(waitMs)) Thread.sleep(10)
        assertEquals("handles still open on the server", 0, server.openFiles)
    }
}
