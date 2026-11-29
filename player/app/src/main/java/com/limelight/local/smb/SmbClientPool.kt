package com.limelight.local.smb

import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.messages.SMB2Logoff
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
import java.util.concurrent.locks.ReentrantLock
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
 * - **One refused login per user action**: a wrong password or refused guest is remembered per
 *   key for [authFailureTtlMs], so the probes, sidecar lookups and scans that follow a failed
 *   open get the same answer without logging in again (a server may lock the account after a
 *   few failures). Editing the source ([evict]), the form's checks and 重试 / 检查设置
 *   ([forgetAuthFailures]) clear it.
 *
 * Holds no Android Context. Credentials stay inside smbj's AuthenticationContext and the
 * entry key keeps only a SHA-256 of the password.
 */
class SmbClientPool(
    private val idleMs: Long = DEFAULT_IDLE_MS,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    internal val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    private val multiProtocolNegotiate: Boolean = false,
    private val authFailureTtlMs: Long = DEFAULT_AUTH_FAILURE_TTL_MS,
    private val resolver: SmbHostResolver = SmbHostResolver(),
    private val nanoClock: () -> Long = System::nanoTime,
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

        /** The largest READ worth asking for on this connection (see [effectiveMaxReadSize]). */
        val maxReadSize: Int
            get() = effectiveMaxReadSize(
                connection.connectionContext.supportsMultiCredit(),
                connection.negotiatedProtocol.maxReadSize,
            )

        internal fun usable(): Boolean = !broken.get() && !closed.get() && connection.isConnected && share.isConnected

        /**
         * Drops the TCP connection. [graceful] first sends a LOGOFF (which also ends the tree
         * connect) and waits at most [GRACEFUL_CLOSE_MS] for its answer: the server frees the
         * session when the connection closes anyway, and smbj's own close would wait the whole
         * request timeout per step on a host that went away, holding up the reaper thread.
         */
        internal fun closeNow(graceful: Boolean) {
            if (!closed.compareAndSet(false, true)) return
            if (graceful && connection.isConnected) {
                runCatching {
                    session.send<SMB2Logoff>(SMB2Logoff(dialect, session.sessionId))
                        .get(GRACEFUL_CLOSE_MS, TimeUnit.MILLISECONDS)
                }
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
    private val connectLocks = HashMap<Key, ReentrantLock>()
    /** Refused logins: key to (failure, nanoClock deadline). Guarded by itself. */
    private val authFailures = HashMap<Key, Pair<SmbFailure, Long>>()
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
        // No directory leases: smbj would keep a handle open on the NAS for every folder it
        // lists (a library scan lists thousands) and close each of them, waiting for an answer,
        // when the connection closes; after a LOGOFF or on a host that went away that is the
        // whole request timeout per folder, on the reaper thread
        .withDirectoryLeasingEnabled(false)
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
        val lock = synchronized(connectLocks) { connectLocks.getOrPut(key) { ReentrantLock() } }
        // Another thread may be connecting to the same server for up to the connect timeout;
        // a seek or the player's release must not wait that out
        try {
            lock.lockInterruptibly()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw SmbErrors.toIOException(e, what = "smb connect")
        }
        try {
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
        } finally {
            lock.unlock()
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
        forgetAuthFailures()
        val all = synchronized(entries) { entries.values.toList().also { entries.clear() } }
        for (e in all) e.broken.set(true)
        all.filter { it.leases == 0 }.forEach { e -> reaper.execute { e.closeNow(graceful = true) } }
    }

    /**
     * Closes sessions for [cfg]'s server/account so a changed password or removed source is not
     * reused, and forgets a refused login for it, so the next attempt asks the server again.
     */
    fun evict(cfg: SmbServerConfig) {
        val key = keyOf(cfg)
        forgetAuthFailure(cfg)
        val e = synchronized(entries) { entries.remove(key) } ?: return
        e.broken.set(true)
        if (e.leases == 0) reaper.execute { e.closeNow(graceful = true) }
    }

    /** For tests and diagnostics: TCP connections this pool currently holds open. */
    fun openConnectionCount(): Int = liveConnections.get()

    /** The user asked again (重试, 检查设置): every remembered refusal is tried once more. */
    fun forgetAuthFailures() {
        synchronized(authFailures) { authFailures.clear() }
    }

    /** As [forgetAuthFailures], for [cfg]'s key only. */
    fun forgetAuthFailure(cfg: SmbServerConfig) {
        val key = keyOf(cfg)
        synchronized(authFailures) { authFailures.remove(key) }
    }

    private fun recentAuthFailure(key: Key): SmbFailure? = synchronized(authFailures) {
        val (failure, until) = authFailures[key] ?: return null
        if (nanoClock() - until >= 0) {
            authFailures.remove(key)
            null
        } else {
            failure
        }
    }

    private fun rememberAuthFailure(key: Key, failure: SmbFailure) {
        if (authFailureTtlMs <= 0) return
        synchronized(authFailures) {
            authFailures[key] = failure to (nanoClock() + TimeUnit.MILLISECONDS.toNanos(authFailureTtlMs))
        }
    }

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
        val key = keyOf(cfg)
        recentAuthFailure(key)?.let { failure ->
            // Refused a moment ago: say so again without another login attempt
            throw SmbException(failure, "smb connect: $failure (refused moments ago, not tried again)")
        }
        val client = SMBClient(config)
        var connection: Connection? = null
        try {
            // Resolved here, mDNS included, and connected by address: smbj would otherwise
            // resolve the name through DNS alone, which knows no `.local` names on Android
            val resolved = resolver.lookup(cfg.host)
            connection = try {
                client.connect(resolved.address.hostAddress, cfg.port)
            } catch (e: IOException) {
                // A remembered address may be stale (a new DHCP lease, another network since the
                // lookup): one fresh lookup before reporting, and a different answer is tried once
                if (!resolved.cached || Thread.currentThread().isInterrupted) throw e
                val fresh = resolver.refresh(cfg.host, resolved.address) ?: throw e
                client.connect(fresh.hostAddress, cfg.port)
            }
            liveConnections.incrementAndGet()
            return Triple(client, connection, authenticate(connection, cfg))
        } catch (t: Throwable) {
            if (connection != null) {
                runCatching { connection.close(true) }
                liveConnections.decrementAndGet()
            } else {
                // The address may be stale (a new DHCP lease): the next attempt looks it up again
                resolver.forget(cfg.host)
            }
            runCatching { client.close() }
            if (t is Error) throw t
            val e = SmbErrors.toIOException(t, cfg.guest, "smb connect")
            val failure = (e as? SmbException)?.failure
            if (failure == SmbFailure.AUTH_FAILED || failure == SmbFailure.GUEST_REJECTED) rememberAuthFailure(key, failure)
            throw e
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
        /** How long a refused login is answered from memory (see the class comment). */
        const val DEFAULT_AUTH_FAILURE_TTL_MS = 30_000L
        /** Upper bound smbj will accept for one READ; the reader picks its own size below this. */
        const val MAX_READ_BUFFER = 8 * 1024 * 1024
        /** One credit's worth of payload: the most a READ carries without multi-credit. */
        const val SINGLE_CREDIT_READ = 64 * 1024
        /** How long a graceful close waits for the LOGOFF answer before it just hangs up. */
        const val GRACEFUL_CLOSE_MS = 1_000L
        private const val SOCKET_BUFFER = 4 * 1024 * 1024
        private val IDLE_SLACK_NS = TimeUnit.MILLISECONDS.toNanos(50)

        private val sharedPool = lazy { SmbClientPool() }

        /** The pool every playback, scan and listing in the app shares. */
        val shared: SmbClientPool by sharedPool

        /**
         * The user pressed 重试 or 检查设置 on an SMB source: refused logins are tried again.
         * Does not start the shared pool when nothing used SMB yet.
         */
        @JvmStatic
        fun onUserRetry() {
            if (sharedPool.isInitialized()) shared.forgetAuthFailures()
        }

        /**
         * The READ size to ask for. Without multi-credit (SMB 2.0.2, or a server that does not
         * offer LARGE_MTU) smbj sends at most one credit's 64 KiB whatever the request says,
         * although it reports the server's larger MaxReadSize; asking for more then only comes
         * back short. With multi-credit, the negotiated MaxReadSize, within what smbj buffers.
         */
        internal fun effectiveMaxReadSize(multiCredit: Boolean, negotiated: Int): Int =
            if (!multiCredit) SINGLE_CREDIT_READ else negotiated.coerceIn(SINGLE_CREDIT_READ, MAX_READ_BUFFER)

        private fun sha256(s: String): String {
            val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            return d.joinToString("") { "%02x".format(it) }
        }
    }
}
