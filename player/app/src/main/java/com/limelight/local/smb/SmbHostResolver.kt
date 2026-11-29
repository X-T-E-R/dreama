package com.limelight.local.smb

import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.DatagramPacket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Turns the host the user typed into an address. Android 10 resolves neither `.local` names
 * nor NetBIOS names, and that is what a NAS usually calls itself, so:
 * - an IP literal is used as is, with no lookup;
 * - `name.local` asks mDNS first ([MdnsLookup]), then DNS;
 * - any other name asks DNS first, and a bare name without a dot (`nas`) then tries
 *   `nas.local`, which is how Samba, Synology and QNAP announce themselves.
 * A name nothing resolves is an [UnknownHostException], shown as 找不到这台主机.
 *
 * A name that resolved is remembered for [cacheMs] (each seek reopens the file, and a reconnect
 * after a Wi-Fi blip should not depend on an mDNS answer arriving in time); [forget] drops it
 * when the address it gave could not be reached, and [refresh] looks it up again at once.
 *
 * Only a name that has never resolved in this process is "not found". One that has resolved
 * before and does not now (Wi-Fi still down after a drop, the headset just woken, mDNS not
 * answering yet) gives its last address: connecting to it then fails as unreachable, which the
 * player retries, and works again once the network is back. A typo still fails on the first try.
 */
class SmbHostResolver(
    private val mdns: (String) -> InetAddress? = { MdnsLookup().lookup(it) },
    private val dns: (String) -> InetAddress = { InetAddress.getByName(it) },
    private val cacheMs: Long = DEFAULT_CACHE_MS,
    private val nanoClock: () -> Long = System::nanoTime,
) {
    /** Name to (address, nanoClock deadline). Guarded by itself, as is [lastGood]. */
    private val cache = HashMap<String, Pair<InetAddress, Long>>()

    /** Every name that resolved in this process, to the last address it gave. Never expires. */
    private val lastGood = HashMap<String, InetAddress>()

    /** An address, and whether it came from [cacheMs]'s memory rather than a lookup just now. */
    class Resolved(val address: InetAddress, val cached: Boolean)

    fun resolve(host: String): InetAddress = lookup(host).address

    fun lookup(host: String): Resolved {
        val h = host.trim().removePrefix("[").removeSuffix("]")
        if (h.isEmpty()) throw UnknownHostException("empty host")
        // Literals never touch a resolver. A dotted quad is read here, in decimal (the C parser
        // under Android's reads 010 as octal); one that is not an address (999.1.1.1) is a typo,
        // not a name to look up
        if (DOTTED_NUMBERS.matches(h)) return Resolved(ipv4(h) ?: throw UnknownHostException(h), cached = false)
        if (':' in h) return Resolved(InetAddress.getByName(h), cached = false)
        val name = h.trimEnd('.').lowercase(Locale.ROOT)
        cached(name)?.let { return Resolved(it, cached = true) }
        return Resolved(fresh(h, name), cached = false)
    }

    /**
     * Looks [host] up again now, after [stale] (from the cache) could not be reached: the
     * address it resolves to if that is another one, else null (the same address, a literal,
     * or nothing answering, which leaves [stale] as the last good address).
     */
    fun refresh(host: String, stale: InetAddress): InetAddress? {
        val h = host.trim().removePrefix("[").removeSuffix("]")
        if (h.isEmpty() || DOTTED_NUMBERS.matches(h) || ':' in h) return null
        val name = h.trimEnd('.').lowercase(Locale.ROOT)
        synchronized(cache) { cache.remove(name) }
        val address = try {
            lookUp(h, name)
        } catch (e: UnknownHostException) {
            return null
        }
        remember(name, address)
        return address.takeIf { it != stale }
    }

    /** Drops what [host] resolved to, so the next [resolve] asks again. */
    fun forget(host: String) {
        val name = host.trim().removePrefix("[").removeSuffix("]").trimEnd('.').lowercase(Locale.ROOT)
        synchronized(cache) { cache.remove(name) }
    }

    private fun fresh(h: String, name: String): InetAddress {
        val address = try {
            lookUp(h, name)
        } catch (e: UnknownHostException) {
            // Resolved before: the network, not the name (not cached, so the next try asks again)
            synchronized(cache) { lastGood[name] }?.let { return it }
            throw e
        }
        remember(name, address)
        return address
    }

    private fun remember(name: String, address: InetAddress) = synchronized(cache) {
        cache[name] = address to nanoClock() + TimeUnit.MILLISECONDS.toNanos(cacheMs)
        lastGood[name] = address
    }

    private fun ipv4(h: String): InetAddress? {
        val octets = h.trimEnd('.').split('.').map { if (it.length <= 3) it.toInt() else return null }
        if (octets.any { it > 255 }) return null
        return InetAddress.getByAddress(ByteArray(4) { octets[it].toByte() })
    }

    private fun cached(name: String): InetAddress? = synchronized(cache) {
        val (address, deadline) = cache[name] ?: return null
        if (nanoClock() - deadline < 0) return address
        cache.remove(name)
        null
    }

    private fun lookUp(h: String, name: String): InetAddress {
        if (name.endsWith(".local")) {
            mdns(name)?.let { return it }
            return dnsOrNull(h) ?: throw UnknownHostException(h)
        }
        dnsOrNull(h)?.let { return it }
        if ('.' !in name) mdns("$name.local")?.let { return it }
        throw UnknownHostException(h)
    }

    private fun dnsOrNull(h: String): InetAddress? = try {
        dns(h)
    } catch (e: UnknownHostException) {
        null
    }

    companion object {
        const val DEFAULT_CACHE_MS = 60_000L
        private val DOTTED_NUMBERS = Regex("""\d+(\.\d+){3}\.?""")
    }
}

/**
 * One-shot mDNS lookup of a host address (RFC 6762): its A record, or its AAAA record when it
 * has no IPv4 address. The query goes to the mDNS group from an
 * ephemeral port, which makes it a "legacy unicast" query (section 6.7): responders answer
 * straight back to that port by unicast, so no Wi-Fi multicast lock is needed and nothing is
 * left running afterwards. JmDNS, which the WebDAV discovery uses, has no host name lookup and
 * starts a whole responder for one.
 *
 * Sends the query again after [resendMs] in case the first packet was lost; null when nothing
 * answered within [timeoutMs].
 */
class MdnsLookup(
    private val target: InetSocketAddress = InetSocketAddress(MDNS_GROUP, MDNS_PORT),
    private val timeoutMs: Long = 1_500L,
    private val resendMs: Long = 500L,
) {
    fun lookup(name: String): InetAddress? {
        val query = try {
            buildQuery(Random.nextInt(1, 0x10000), name)
        } catch (e: IllegalArgumentException) {
            return null // not a valid DNS name
        }
        val id = ((query[0].toInt() and 0xFF) shl 8) or (query[1].toInt() and 0xFF)
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("mdns lookup interrupted")
        val socket = try {
            MulticastSocket()
        } catch (e: IOException) {
            return null
        }
        try {
            socket.timeToLive = 255
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            var nextSend = System.nanoTime()
            val buf = ByteArray(9_000)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException("mdns lookup interrupted")
                val now = System.nanoTime()
                if (now - deadline >= 0) return null
                if (now - nextSend >= 0) {
                    socket.send(DatagramPacket(query, query.size, target))
                    nextSend = now + TimeUnit.MILLISECONDS.toNanos(resendMs)
                }
                val waitNs = minOf(deadline - now, nextSend - now)
                socket.soTimeout = TimeUnit.NANOSECONDS.toMillis(waitNs).toInt().coerceAtLeast(1)
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                parseAnswer(buf, packet.length, id, name)?.let { return it }
            }
        } catch (e: SocketTimeoutException) {
            return null
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: IOException) {
            // An interrupt can surface as a closed channel; it is still a cancellation
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("mdns lookup interrupted")
            return null // no network, no route to the group: as good as no answer
        } finally {
            socket.close()
        }
    }

    companion object {
        const val MDNS_GROUP = "224.0.0.251"
        const val MDNS_PORT = 5353
        private const val TYPE_A = 1
        private const val TYPE_AAAA = 28
        private const val CLASS_IN = 1

        /** A standard query for the A and the AAAA record of [name]. */
        internal fun buildQuery(id: Int, name: String): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            out.write(id shr 8 and 0xFF); out.write(id and 0xFF)
            out.write(0); out.write(0) // flags: standard query
            out.write(0); out.write(2) // two questions
            repeat(6) { out.write(0) } // no answer, authority or additional records
            writeName(out, name)
            out.write(0); out.write(TYPE_A)
            out.write(0); out.write(CLASS_IN)
            out.write(0xC0); out.write(12) // the same name, compressed
            out.write(0); out.write(TYPE_AAAA)
            out.write(0); out.write(CLASS_IN)
            return out.toByteArray()
        }

        private fun writeName(out: java.io.ByteArrayOutputStream, name: String) {
            var total = 0
            for (label in name.trimEnd('.').split('.')) {
                val bytes = label.toByteArray(Charsets.UTF_8)
                require(bytes.isNotEmpty() && bytes.size <= 63) { "bad label" }
                total += bytes.size + 1
                require(total <= 254) { "name too long" }
                out.write(bytes.size)
                out.write(bytes)
            }
            out.write(0)
        }

        /**
         * The address for [name] in a response to query [id], from any section (responders put
         * it in answers, some also in additional records): IPv4 when the packet has one, else a
         * routable IPv6 one. A link-local IPv6 address is passed over, as it cannot be connected
         * to without naming the interface. Null for anything else; never throws on a malformed
         * packet.
         */
        internal fun parseAnswer(b: ByteArray, len: Int, id: Int, name: String): InetAddress? {
            if (len < 12 || len > b.size) return null
            val r = Reader(b, len)
            return try {
                if (r.u16() != id) return null
                if (r.u16() and 0x8000 == 0) return null // not a response
                val qd = r.u16()
                val records = r.u16() + r.u16() + r.u16()
                repeat(qd) {
                    r.name()
                    r.skip(4)
                }
                val want = name.trimEnd('.').lowercase(Locale.ROOT)
                var v6: InetAddress? = null
                repeat(records) {
                    val rrName = r.name()
                    val type = r.u16()
                    val cls = r.u16() and 0x7FFF // top bit is mDNS cache-flush
                    r.skip(4) // TTL
                    val rdLen = r.u16()
                    val ours = cls == CLASS_IN && rrName.lowercase(Locale.ROOT) == want
                    if (ours && type == TYPE_A && rdLen == 4) return Inet4Address.getByAddress(name, r.bytes(4))
                    if (ours && type == TYPE_AAAA && rdLen == 16 && v6 == null) {
                        val a = InetAddress.getByAddress(name, r.bytes(16))
                        if (a is Inet6Address && !a.isLinkLocalAddress) v6 = a
                    } else {
                        r.skip(rdLen)
                    }
                }
                v6
            } catch (e: IndexOutOfBoundsException) {
                null
            } catch (e: IllegalStateException) {
                null
            }
        }
    }

    private class Reader(private val b: ByteArray, private val len: Int) {
        var pos = 0

        fun u8(): Int {
            if (pos >= len) throw IndexOutOfBoundsException()
            return b[pos++].toInt() and 0xFF
        }

        fun u16(): Int = (u8() shl 8) or u8()

        fun skip(n: Int) {
            if (n < 0 || pos + n > len) throw IndexOutOfBoundsException()
            pos += n
        }

        fun bytes(n: Int): ByteArray {
            if (pos + n > len) throw IndexOutOfBoundsException()
            return b.copyOfRange(pos, pos + n).also { pos += n }
        }

        /** A possibly compressed name; pointers are followed a bounded number of times. */
        fun name(): String {
            val labels = ArrayList<String>()
            var p = pos
            var jumped = false
            var jumps = 0
            while (true) {
                if (p >= len) throw IndexOutOfBoundsException()
                val l = b[p].toInt() and 0xFF
                when {
                    l == 0 -> {
                        if (!jumped) pos = p + 1
                        return labels.joinToString(".")
                    }
                    l and 0xC0 == 0xC0 -> {
                        if (p + 1 >= len) throw IndexOutOfBoundsException()
                        check(++jumps <= 32) { "pointer loop" }
                        if (!jumped) pos = p + 2
                        jumped = true
                        p = ((l and 0x3F) shl 8) or (b[p + 1].toInt() and 0xFF)
                    }
                    l and 0xC0 != 0 -> throw IllegalStateException("bad label type")
                    else -> {
                        if (p + 1 + l > len) throw IndexOutOfBoundsException()
                        labels += String(b, p + 1, l, Charsets.UTF_8)
                        p += 1 + l
                    }
                }
            }
        }
    }
}
