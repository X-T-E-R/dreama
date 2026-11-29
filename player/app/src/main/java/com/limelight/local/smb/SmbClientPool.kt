package com.limelight.local.smb

import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import java.io.Closeable
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

/**
 * Process-wide pool of SMB sessions, one per (server, share, account).
 *
 * - **Reuse**: every open, listing, probe and sidecar read borrows a [Lease] on the pooled
 *   session instead of logging in again. smbj multiplexes concurrent requests over one
 *   connection (message ids + credits), so leases may be used from several threads at once.
 * - **Idle close**: an entry with no leases is logged off and closed after [idleMs]; the reaper
 *   thread itself times out when nothing is pending, so an idle app keeps no SMB threads.
 * - **Reconnect**: a lease whose connection dropped (Wi-Fi blip, server idle disconnect,
 *   expired session) is [Lease.invalidate]d; the next [acquire] builds a fresh session.
 *   [withShare] does that once automatically.
 *
 * Holds no Android Context. Credentials stay inside smbj's AuthenticationContext and the
 * entry key keeps only a SHA-256 of the password.
 */
class SmbClientPool(
    private val idleMs: Long = DEFAULT_IDLE_MS,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    private val multiProtocolNegotiate: Boolean = false,
) {

    internal data class Key(
        val host: String,
        val port: Int,
        val share: String,
        val guest: Boolean,
        val user: String,
        val domain: String,
        val passwordHash: String,
    )

    /** One live session on one share. */
    inner class Entry internal constructor(
        internal val key: Key,
        private val client: SMBClient,
        val connection: Connection,
        val session: Session,
        val share: DiskShare,
    ) {
        internal var leases = 0
        internal var idleSince = 0L
        internal val broken = AtomicBoolean(false)
        private val closed = AtomicBoolean(false)

        val dialect: SMB2Dialect get() = connection.negotiatedProtocol.dialect
        val maxReadSize: Int get() = connection.negotiatedProtocol.maxReadSize

        internal fun usable(): Boolean = !broken.get() && !closed.get() && connection.isConnected && share.isConnected

        /** Logs off and drops the TCP connection. [graceful] sends LOGOFF first (blocking up to the request timeout). */
        internal fun closeNow(graceful: Boolean) {
            if (!closed.compareAndSet(false, true)) return
            if (graceful && connection.isConnected) {
                runCatching { share.close() }
                runCatching { session.close() }
            }
            runCatching { connection.close(true) }
            runCatching { client.close() }
            liveConnections.decrementAndGet()
        }
    }

    /** A borrowed session. Close it when done; [invalidate] it when the connection proved dead. */
    inner class Lease internal constructor(val entry: Entry) : Closeable {
        private val released = AtomicBoolean(false)
        val share: DiskShare get() = entry.share
        val session: Session get() = entry.session

        fun invalidate() {
            entry.broken.set(true)
            synchronized(entries) { if (entries[entry.key] === entry) entries.remove(entry.key) }
        }

        override fun close() {
            if (released.compareAndSet(false, true)) release(entry)
        }
    }

    private val entries = HashMap<Key, Entry>()
    private val connectLocks = HashMap<Key, Any>()
    private val liveConnections = AtomicInteger(0)

    private val reaper = ScheduledThreadPoolExecutor(1, ThreadFactory { r ->
        Thread(r, "dreama-smb-idle").apply { isDaemon = true }
    }).apply {
        setKeepAliveTime(5, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
        removeOnCancelPolicy = true
        executeExistingDelayedTasksAfterShutdownPolicy = false
    }

    private val config: SmbConfig = SmbConfig.builder()
        .withDialects(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0, SMB2Dialect.SMB_2_1, SMB2Dialect.SMB_2_0_2)
        // Lightweight BouncyCastle API directly: no JCE provider registration, so Android's
        // stripped built-in "BC" provider never shadows the bcprov the app ships
        .withSecurityProvider(BCSecurityProvider())
        .withMultiProtocolNegotiate(multiProtocolNegotiate)
        .withDfsEnabled(false)
        .withSigningRequired(false)
        .withEncryptData(false)
        .withReadBufferSize(MAX_READ_BUFFER)
        .withTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
        .withSocketFactory(ConnectTimeoutSocketFactory(connectTimeoutMs))
        .build()

    /** Borrows (or builds) the session for [cfg]. Blocking network I/O; throws [SmbException] or InterruptedIOException. */
    fun acquire(cfg: SmbServerConfig): Lease {
        val key = keyOf(cfg)
        synchronized(entries) {
            entries[key]?.let { e ->
                if (e.usable()) {
                    e.leases++
                    return Lease(e)
                }
                entries.remove(key)
                if (e.leases == 0) reaper.execute { e.closeNow(graceful = false) }
            }
        }
        val lock = synchronized(connectLocks) { connectLocks.getOrPut(key) { Any() } }
        synchronized(lock) {
            // Someone else may have connected while this thread waited for the lock
            synchronized(entries) {
                entries[key]?.takeIf { it.usable() }?.let { e ->
                    e.leases++
                    return Lease(e)
                }
            }
            if (Thread.currentThread().isInterrupted) throw SmbErrors.toIOException(InterruptedException(), what = "smb connect")
            val fresh = connect(cfg, key)
            synchronized(entries) {
                entries[key] = fresh
                fresh.leases = 1
            }
            return Lease(fresh)
        }
    }

    /** Runs [block] on a leased share, reconnecting and retrying once when the session proved stale. */
    fun <T> withShare(cfg: SmbServerConfig, block: (DiskShare) -> T): T {
        var attempt = 0
        while (true) {
            val lease = acquire(cfg)
            try {
                return block(lease.share)
            } catch (t: Throwable) {
                val failure = SmbErrors.classify(t, cfg.guest)
                if (failure.reconnectable || failure == SmbFailure.TIMEOUT) lease.invalidate()
                if (attempt == 0 && failure.reconnectable) {
                    attempt++
                    continue
                }
                if (t is Error) throw t
                throw SmbErrors.toIOException(t, cfg.guest)
            } finally {
                lease.close()
            }
        }
    }

    /** Closes every pooled session now (used by tests and when a source is removed). */
    fun closeAll() {
        val all = synchronized(entries) { entries.values.toList().also { entries.clear() } }
        for (e in all) e.broken.set(true)
        all.filter { it.leases == 0 }.forEach { e -> reaper.execute { e.closeNow(graceful = true) } }
    }

    /** Closes sessions for [cfg]'s server/account so a changed password or removed source is not reused. */
    fun evict(cfg: SmbServerConfig) {
        val key = keyOf(cfg)
        val e = synchronized(entries) { entries.remove(key) } ?: return
        e.broken.set(true)
        if (e.leases == 0) reaper.execute { e.closeNow(graceful = true) }
    }

    /** For tests and diagnostics: TCP connections this pool currently holds open. */
    fun openConnectionCount(): Int = liveConnections.get()

    private fun release(e: Entry) {
        var closeBroken = false
        synchronized(entries) {
            e.leases--
            if (e.leases > 0) return
            e.idleSince = System.nanoTime()
            if (e.broken.get() || entries[e.key] !== e) closeBroken = true
        }
        if (closeBroken) {
            reaper.execute { e.closeNow(graceful = false) }
        } else {
            reaper.schedule({ reapIfIdle(e) }, idleMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun reapIfIdle(e: Entry) {
        synchronized(entries) {
            if (e.leases > 0) return
            if (System.nanoTime() - e.idleSince < TimeUnit.MILLISECONDS.toNanos(idleMs) - IDLE_SLACK_NS) return
            if (entries[e.key] === e) entries.remove(e.key)
        }
        e.closeNow(graceful = true)
    }

    /** A one-off authenticated session with no share attached (IPC$ for share enumeration). Not pooled. */
    inner class BareSession internal constructor(
        private val client: SMBClient,
        private val connection: Connection,
        val session: Session,
    ) : Closeable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            if (connection.isConnected) runCatching { session.close() }
            runCatching { connection.close(true) }
            runCatching { client.close() }
            liveConnections.decrementAndGet()
        }
    }

    /** Connects and logs in without opening a share. Blocking; throws [SmbException]. */
    fun openBareSession(cfg: SmbServerConfig): BareSession {
        val (client, connection, session) = connectAndLogin(cfg)
        return BareSession(client, connection, session)
    }

    private fun connect(cfg: SmbServerConfig, key: Key): Entry {
        val (client, connection, session) = connectAndLogin(cfg)
        try {
            val share = session.connectShare(cfg.share)
            if (share !is DiskShare) {
                runCatching { share.close() }
                throw SmbException(SmbFailure.SHARE_NOT_FOUND, "smb: share is not a disk share")
            }
            return Entry(key, client, connection, session, share)
        } catch (t: Throwable) {
            runCatching { session.close() }
            runCatching { connection.close(true) }
            runCatching { client.close() }
            liveConnections.decrementAndGet()
            if (t is Error) throw t
            throw SmbErrors.toIOException(t, cfg.guest, "smb tree connect")
        }
    }

    private fun connectAndLogin(cfg: SmbServerConfig): Triple<SMBClient, Connection, Session> {
        val client = SMBClient(config)
        var connection: Connection? = null
        try {
            connection = client.connect(cfg.host, cfg.port)
            liveConnections.incrementAndGet()
            return Triple(client, connection, authenticate(connection, cfg))
        } catch (t: Throwable) {
            if (connection != null) {
                runCatching { connection.close(true) }
                liveConnections.decrementAndGet()
            }
            runCatching { client.close() }
            if (t is Error) throw t
            throw SmbErrors.toIOException(t, cfg.guest, "smb connect")
        }
    }

    private fun authenticate(connection: Connection, cfg: SmbServerConfig): Session {
        if (!cfg.guest) {
            return connection.authenticate(
                AuthenticationContext(cfg.user, cfg.password.toCharArray(), cfg.domain.ifBlank { null }),
            )
        }
        // Guest first (Samba "map to guest", Windows Guest account); some servers only take anonymous
        return try {
            connection.authenticate(AuthenticationContext.guest())
        } catch (first: Throwable) {
            if (SmbErrors.classify(first, guest = true) != SmbFailure.GUEST_REJECTED || !connection.isConnected) throw first
            connection.authenticate(AuthenticationContext.anonymous())
        }
    }

    internal fun keyOf(cfg: SmbServerConfig): Key = Key(
        host = cfg.host.trim().lowercase(),
        port = cfg.port,
        share = cfg.share.trim().lowercase(),
        guest = cfg.guest,
        user = if (cfg.guest) "" else cfg.user,
        domain = if (cfg.guest) "" else cfg.domain.trim().lowercase(),
        passwordHash = if (cfg.guest) "" else sha256(cfg.password),
    )

    /**
     * smbj's own transport calls `createSocket(host, port)`, which has no connect timeout.
     * Sockets always connect directly: SMB is a LAN protocol, and a SOCKS proxy picked up from
     * the system would answer for hosts that do not exist and then hang up.
     */
    private class ConnectTimeoutSocketFactory(private val timeoutMs: Int) : SocketFactory() {
        override fun createSocket(): Socket = Socket(Proxy.NO_PROXY)

        override fun createSocket(host: String, port: Int): Socket = connected(InetSocketAddress(host, port))

        override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            connected(InetSocketAddress(host, port))

        override fun createSocket(host: InetAddress, port: Int): Socket = connected(InetSocketAddress(host, port))

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            connected(InetSocketAddress(address, port))

        private fun connected(addr: InetSocketAddress): Socket {
            if (addr.isUnresolved) throw java.net.UnknownHostException(addr.hostString)
            val s = Socket(Proxy.NO_PROXY)
            try {
                s.tcpNoDelay = true
                s.receiveBufferSize = SOCKET_BUFFER
                s.connect(addr, timeoutMs)
                return s
            } catch (e: java.io.InterruptedIOException) {
                runCatching { s.close() }
                if (e !is SocketTimeoutException) throw e
                throw ConnectException("connect timed out").also { it.initCause(e) }
            } catch (e: IOException) {
                runCatching { s.close() }
                // Whatever stops the TCP handshake ("Network is unreachable", "Host is down",
                // refused) means the host cannot be reached; a plain SocketException would
                // otherwise read as a dropped connection
                if (e is ConnectException) throw e
                throw ConnectException(e.javaClass.simpleName).also { it.initCause(e) }
            }
        }
    }

    companion object {
        const val DEFAULT_IDLE_MS = 30_000L
        const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000
        const val DEFAULT_REQUEST_TIMEOUT_MS = 15_000L
        /** Upper bound smbj will accept for one READ; the reader picks its own size below this. */
        const val MAX_READ_BUFFER = 8 * 1024 * 1024
        private const val SOCKET_BUFFER = 4 * 1024 * 1024
        private val IDLE_SLACK_NS = TimeUnit.MILLISECONDS.toNanos(50)

        /** The pool every playback, scan and listing in the app shares. */
        val shared: SmbClientPool by lazy { SmbClientPool() }

        private fun sha256(s: String): String {
            val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            return d.joinToString("") { "%02x".format(it) }
        }
    }
}
