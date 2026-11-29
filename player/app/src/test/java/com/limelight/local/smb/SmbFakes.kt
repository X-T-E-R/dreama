package com.limelight.local.smb

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Deterministic pseudo-random content, so a wrong offset shows up as a byte mismatch. */
internal fun fakeContent(size: Int, seed: Int = 7): ByteArray = Random(seed).nextBytes(size)

/**
 * In-memory [RemoteFile] whose reads complete on a background pool, like smbj's. Hooks let a
 * test slow reads down, make them hang, fail at an offset, or come back short.
 */
internal class FakeRemoteFile(
    private val content: ByteArray,
    override val maxReadSize: Int = 1 shl 20,
    private val pool: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "fake-smb").apply { isDaemon = true } },
) : RemoteFile {
    override val length: Long = content.size.toLong()

    @Volatile var latencyMs: Long = 0
    @Volatile var hang: Boolean = false
    /** Fail a read whose range covers this offset. */
    @Volatile var failAtOffset: Long = -1
    @Volatile var failure: () -> Throwable = { SmbException(SmbFailure.CONNECTION_LOST, "fake link dropped") }
    /** Return at most this many bytes for the read starting at [shortAtOffset]. */
    @Volatile var shortAtOffset: Long = -1
    @Volatile var shortCount: Int = 0
    /** Every read returns at most this many bytes, as smbj does when credits cap a READ. */
    @Volatile var perReadCap: Int = Int.MAX_VALUE

    val requests = CopyOnWriteArrayList<Pair<Long, Int>>()
    val hanging = CopyOnWriteArrayList<CompletableFuture<ReadResult>>()
    val closed = AtomicBoolean(false)
    val invalidated = AtomicBoolean(false)
    private val inFlight = AtomicInteger(0)
    val maxInFlight = AtomicInteger(0)

    override fun readAsync(offset: Long, length: Int): Future<ReadResult> {
        if (closed.get()) throw SmbException(SmbFailure.CONNECTION_LOST, "fake read after close")
        requests += offset to length
        if (hang) return CompletableFuture<ReadResult>().also { hanging += it }
        val now = inFlight.incrementAndGet()
        maxInFlight.accumulateAndGet(now) { a, b -> maxOf(a, b) }
        return pool.submit<ReadResult> {
            try {
                if (latencyMs > 0) Thread.sleep(latencyMs)
                if (failAtOffset >= 0 && failAtOffset >= offset && failAtOffset < offset + length) throw failure()
                if (offset >= content.size) return@submit ReadResult.EOF
                var n = minOf(length.toLong(), content.size - offset).toInt()
                if (offset == shortAtOffset) n = minOf(n, shortCount)
                n = minOf(n, perReadCap)
                ReadResult(content.copyOfRange(offset.toInt(), offset.toInt() + n), n)
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    override fun close() {
        closed.set(true)
        hanging.forEach { it.cancel(true) }
    }

    override fun invalidate() {
        invalidated.set(true)
    }
}

/** Hands out a fresh [FakeRemoteFile] per open; [configure] can set up each one. */
internal class FakeOpener(
    private val files: Map<String, ByteArray>,
    private val configure: (index: Int, file: FakeRemoteFile) -> Unit = { _, _ -> },
) : RemoteFileOpener {
    val opened = CopyOnWriteArrayList<FakeRemoteFile>()
    val openedPaths = CopyOnWriteArrayList<String>()
    @Volatile var openFailure: (() -> Throwable)? = null

    override fun open(cfg: SmbServerConfig, path: String): RemoteFile {
        openFailure?.let { throw it() }
        val bytes = files[path] ?: throw SmbException(SmbFailure.NOT_FOUND, "fake: no such file")
        openedPaths += path
        val f = FakeRemoteFile(bytes)
        configure(opened.size, f)
        opened += f
        return f
    }
}

internal val TEST_CFG = SmbServerConfig(
    id = "smb-test",
    name = "NAS",
    host = "nas.local",
    share = "影视",
    user = "alice",
    password = "not-a-real-secret",
)

/**
 * A TCP hop to a fake server that drops the way Wi-Fi does: [drop] cuts every connection
 * through it and stops listening, so a connect is refused; [restore] listens on the same port
 * again, as the network coming back.
 */
internal class DroppableLink(private val targetPort: Int) : java.io.Closeable {
    private val loopback = java.net.InetAddress.getLoopbackAddress()
    private val sockets = java.util.Collections.synchronizedList(ArrayList<java.net.Socket>())
    @Volatile private var listener: java.net.ServerSocket = listen(0)
    val port: Int = listener.localPort

    private fun listen(port: Int): java.net.ServerSocket = java.net.ServerSocket().also { ss ->
        ss.reuseAddress = true
        ss.bind(java.net.InetSocketAddress(loopback, port), 16)
        Thread({
            while (!ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                val upstream = runCatching { java.net.Socket(loopback, targetPort) }.getOrNull()
                if (upstream == null) {
                    client.close()
                    continue
                }
                sockets += client
                sockets += upstream
                pump(client, upstream)
                pump(upstream, client)
            }
        }, "link-accept").apply { isDaemon = true }.start()
    }

    private fun pump(from: java.net.Socket, to: java.net.Socket) = Thread({
        val buf = ByteArray(64 * 1024)
        try {
            val input = from.getInputStream()
            val output = to.getOutputStream()
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: java.io.IOException) {
        }
        runCatching { from.close() }
        runCatching { to.close() }
    }, "link-pump").apply { isDaemon = true }.start()

    fun drop() {
        runCatching { listener.close() }
        synchronized(sockets) {
            sockets.forEach { runCatching { it.close() } }
            sockets.clear()
        }
    }

    fun restore() {
        listener = listen(port)
    }

    override fun close() = drop()
}
