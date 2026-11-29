package com.limelight.local.smb

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Host names as a NAS announces itself: IP literals, `.local` over mDNS, bare names, DNS. */
class SmbHostResolverTest {

    private val nas: InetAddress = InetAddress.getByAddress("nas-box.local", byteArrayOf(192.toByte(), 168.toByte(), 1, 20))
    private val calls = CopyOnWriteArrayList<String>()
    private val responders = ArrayList<DatagramSocket>()

    @After
    fun tearDown() {
        responders.forEach { it.close() }
    }

    private fun resolver(
        mdns: Map<String, InetAddress> = emptyMap(),
        dns: Map<String, InetAddress> = emptyMap(),
        clock: () -> Long = System::nanoTime,
    ) = SmbHostResolver(
        mdns = { name -> calls += "mdns:$name"; mdns[name] },
        dns = { name -> calls += "dns:$name"; dns[name] ?: throw UnknownHostException(name) },
        nanoClock = clock,
    )

    private fun unknown(r: SmbHostResolver, host: String) {
        try {
            r.resolve(host)
            fail("$host should not resolve")
        } catch (e: UnknownHostException) {
            assertTrue(SmbErrors.classify(e) == SmbFailure.HOST_NOT_FOUND)
        }
    }

    @Test
    fun ipLiteralsAreUsedWithoutAnyLookup() {
        val r = resolver()
        assertArrayEquals(byteArrayOf(192.toByte(), 168.toByte(), 1, 20), r.resolve("192.168.1.20").address)
        assertEquals(16, r.resolve("fe80::1").address.size)
        assertEquals(16, r.resolve("[fe80::1]").address.size)
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), r.resolve("0.0.0.0").address)
        assertArrayEquals(byteArrayOf(-1, -1, -1, -1), r.resolve("255.255.255.255").address)
        // Leading zeros are decimal, as typed, not octal
        assertArrayEquals(byteArrayOf(192.toByte(), 168.toByte(), 1, 20), r.resolve("192.168.001.020").address)
        assertEquals("192.168.1.20", r.resolve("192.168.1.20").hostAddress)
        assertEquals(emptyList<String>(), calls)
        unknown(r, "")
        unknown(r, "  ")
        // A dotted quad out of range is a typo: neither an address nor a name worth a DNS query
        for (typo in listOf("999.1.1.1", "192.168.1.256", "192.168.001.300", "1.2.3.4444", "10.0.0.999.")) unknown(r, typo)
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun aResolvedNameIsRememberedForAMinute() {
        var now = 0L
        val r = resolver(mdns = mapOf("nas-box.local" to nas), clock = { now })
        assertEquals(nas, r.resolve("nas-box.local"))
        now += TimeUnit.SECONDS.toNanos(59)
        // Every seek reopens the file; the name is not asked for again each time
        assertEquals(nas, r.resolve("NAS-Box.local"))
        assertEquals(listOf("mdns:nas-box.local"), calls)
        now += TimeUnit.SECONDS.toNanos(2)
        assertEquals(nas, r.resolve("nas-box.local"))
        assertEquals(listOf("mdns:nas-box.local", "mdns:nas-box.local"), calls)

        // An address that could not be reached is looked up again at once
        calls.clear()
        r.forget("nas-box.local")
        assertEquals(nas, r.resolve("nas-box.local"))
        assertEquals(listOf("mdns:nas-box.local"), calls)

        // A name that did not resolve is asked again on the next try
        calls.clear()
        val none = resolver(clock = { now })
        unknown(none, "nas-typo.local")
        unknown(none, "nas-typo.local")
        assertEquals(2, calls.count { it == "mdns:nas-typo.local" })
    }

    @Test
    fun aNameThatResolvedBeforeIsNotATypoWhenTheNetworkIsDown() {
        var now = 0L
        val answers = HashMap(mapOf("nas-box.local" to nas))
        val r = resolver(mdns = answers, clock = { now })
        assertEquals(nas, r.resolve("nas-box.local"))

        // Wi-Fi drops: nothing answers. The name worked minutes ago, so its last address comes
        // back (a connect to it then fails as unreachable, which is retried), never "not found"
        answers.clear()
        now += TimeUnit.MINUTES.toNanos(30)
        calls.clear()
        repeat(3) { assertEquals(nas, r.resolve("nas-box.local")) }
        // Asked each time rather than cached, so the first answer after the drop is used
        assertEquals(3, calls.count { it == "mdns:nas-box.local" })
        assertEquals(false, r.lookup("nas-box.local").cached)

        // Back, at another address (a new lease): taken at once and remembered
        val moved = InetAddress.getByAddress("nas-box.local", byteArrayOf(192.toByte(), 168.toByte(), 1, 21))
        answers["nas-box.local"] = moved
        assertEquals(moved, r.resolve("nas-box.local"))
        assertEquals(true, r.lookup("nas-box.local").cached)

        // A name that never resolved in this process is still a typo, on the first try
        unknown(r, "nas-typo.local")
        unknown(resolver(), "nas-box.local")
    }

    @Test
    fun aCachedAddressThatCannotBeReachedIsLookedUpOnceMore() {
        val answers = HashMap(mapOf("nas-box.local" to nas))
        val r = resolver(mdns = answers)
        assertEquals(nas, r.resolve("nas-box.local"))
        val stale = r.lookup("nas-box.local")
        assertEquals(true, stale.cached)

        // Same answer: nothing new to try
        calls.clear()
        assertNull(r.refresh("nas-box.local", stale.address))
        assertEquals("looked up again, not from the cache", listOf("mdns:nas-box.local"), calls)

        // A new address: returned, and what the next lookup gives
        val moved = InetAddress.getByAddress("nas-box.local", byteArrayOf(192.toByte(), 168.toByte(), 1, 21))
        answers["nas-box.local"] = moved
        assertEquals(moved, r.refresh("nas-box.local", nas))
        assertEquals(moved, r.resolve("nas-box.local"))

        // Nothing answers: null, and the last good address stays for the next try
        answers.clear()
        assertNull(r.refresh("nas-box.local", moved))
        assertEquals(moved, r.resolve("nas-box.local"))

        // A literal has nothing to look up
        calls.clear()
        assertNull(r.refresh("192.168.1.20", nas))
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun dotLocalNamesAskMdnsFirstThenDns() {
        assertEquals(nas, resolver(mdns = mapOf("nas-box.local" to nas)).resolve("nas-box.local"))
        assertEquals(listOf("mdns:nas-box.local"), calls)

        calls.clear()
        // Case and a trailing dot do not matter to mDNS
        assertEquals(nas, resolver(mdns = mapOf("nas-box.local" to nas)).resolve("NAS-Box.local."))
        assertEquals(listOf("mdns:nas-box.local"), calls)

        calls.clear()
        // A router that serves .local names over DNS still works
        assertEquals(nas, resolver(dns = mapOf("nas-box.local" to nas)).resolve("nas-box.local"))
        assertEquals(listOf("mdns:nas-box.local", "dns:nas-box.local"), calls)

        calls.clear()
        unknown(resolver(), "nas-typo.local")
        assertEquals(listOf("mdns:nas-typo.local", "dns:nas-typo.local"), calls)
    }

    @Test
    fun bareNamesTryDnsThenTheirDotLocalName() {
        assertEquals(nas, resolver(dns = mapOf("nas-box" to nas)).resolve("nas-box"))
        assertEquals(listOf("dns:nas-box"), calls)

        calls.clear()
        // What Samba, Synology and QNAP announce: `nas-box` is reachable as `nas-box.local`
        assertEquals(nas, resolver(mdns = mapOf("nas-box.local" to nas)).resolve("nas-box"))
        assertEquals(listOf("dns:nas-box", "mdns:nas-box.local"), calls)

        calls.clear()
        unknown(resolver(), "nas-box")
        assertEquals(listOf("dns:nas-box", "mdns:nas-box.local"), calls)

        calls.clear()
        // A dotted DNS name is never guessed at over mDNS
        unknown(resolver(mdns = mapOf("nas.example.com.local" to nas)), "nas.example.com")
        assertEquals(listOf("dns:nas.example.com"), calls)
    }

    // ---- MdnsLookup against a responder on the loopback ----

    /** Answers queries for [name] with [addr], skipping the first [ignore] queries. */
    private fun responder(name: String, addr: ByteArray, ignore: Int = 0, garbleFirst: Boolean = false): Pair<InetSocketAddress, AtomicInteger> {
        val socket = DatagramSocket(0, InetAddress.getLoopbackAddress()).also { responders += it }
        val queries = AtomicInteger()
        Thread({
            val buf = ByteArray(1500)
            while (!socket.isClosed) {
                val p = DatagramPacket(buf, buf.size)
                runCatching { socket.receive(p) }.getOrNull() ?: break
                val n = queries.incrementAndGet()
                if (n <= ignore) continue
                val id = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
                val replies = ArrayList<ByteArray>()
                if (garbleFirst) {
                    replies += response(id xor 0x5A5A, name, addr) // someone else's answer
                    replies += response(id, "other-nas.local", byteArrayOf(10, 0, 0, 9)) // another host
                    replies += response(id, name, addr).copyOf(20) // truncated
                }
                replies += response(id, name, addr)
                for (r in replies) runCatching { socket.send(DatagramPacket(r, r.size, p.socketAddress)) }
            }
        }, "fake-mdns").apply { isDaemon = true }.start()
        return InetSocketAddress(InetAddress.getLoopbackAddress(), socket.localPort) to queries
    }

    @Test
    fun anAnswerFromTheResponderIsTheAddress() {
        val (target, queries) = responder("nas-box.local", byteArrayOf(192.toByte(), 168.toByte(), 1, 20))
        val a = MdnsLookup(target, timeoutMs = 2_000, resendMs = 300).lookup("nas-box.local")
        assertArrayEquals(byteArrayOf(192.toByte(), 168.toByte(), 1, 20), a!!.address)
        assertEquals("nas-box.local", a.hostName)
        assertEquals(1, queries.get())
    }

    @Test
    fun aLostQueryIsSentAgain() {
        val (target, queries) = responder("nas-box.local", byteArrayOf(10, 0, 0, 7), ignore = 1)
        val t0 = System.nanoTime()
        val a = MdnsLookup(target, timeoutMs = 2_000, resendMs = 200).lookup("nas-box.local")
        assertArrayEquals(byteArrayOf(10, 0, 0, 7), a!!.address)
        assertEquals(2, queries.get())
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1_500)
    }

    @Test
    fun otherAnswersAndBrokenPacketsAreIgnored() {
        val (target, _) = responder("nas-box.local", byteArrayOf(10, 0, 0, 8), garbleFirst = true)
        val a = MdnsLookup(target, timeoutMs = 2_000, resendMs = 500).lookup("nas-box.local")
        assertArrayEquals(byteArrayOf(10, 0, 0, 8), a!!.address)
    }

    @Test
    fun silenceIsNullWithinTheTimeout() {
        val (target, queries) = responder("nas-box.local", byteArrayOf(10, 0, 0, 8), ignore = Int.MAX_VALUE)
        val t0 = System.nanoTime()
        assertNull(MdnsLookup(target, timeoutMs = 600, resendMs = 200).lookup("nas-box.local"))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("$ms ms", ms in 550..1_500)
        assertTrue("resent: ${queries.get()}", queries.get() >= 3)
        // An unreachable target, or a name that is not one, is null too
        assertNull(MdnsLookup(InetSocketAddress(InetAddress.getLoopbackAddress(), 9), timeoutMs = 300).lookup("nas-box.local"))
        assertNull(MdnsLookup(target, timeoutMs = 300).lookup("a..local"))
        assertNull(MdnsLookup(target, timeoutMs = 300).lookup("x".repeat(64) + ".local"))
    }

    @Test
    fun anInterruptedLookupIsACancellation() {
        val (target, _) = responder("nas-box.local", byteArrayOf(10, 0, 0, 8), ignore = Int.MAX_VALUE)
        Thread.currentThread().interrupt()
        try {
            MdnsLookup(target, timeoutMs = 5_000).lookup("nas-box.local")
            fail()
        } catch (e: InterruptedIOException) {
            assertEquals(SmbFailure.CANCELLED, SmbErrors.classify(e))
        } finally {
            Thread.interrupted()
        }
    }

    // ---- The packet codec ----

    @Test
    fun theQueryAsksForTheAAndTheAaaaRecord() {
        val q = MdnsLookup.buildQuery(0x1234, "nas-box.local")
        val expected = byteArrayOf(0x12, 0x34, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0) +
            byteArrayOf(7) + "nas-box".toByteArray() + byteArrayOf(5) + "local".toByteArray() + byteArrayOf(0) +
            byteArrayOf(0, 1, 0, 1) +
            byteArrayOf(0xC0.toByte(), 12, 0, 28, 0, 1)
        assertArrayEquals(expected, q)
        try {
            MdnsLookup.buildQuery(1, "a.." + "local")
            fail()
        } catch (e: IllegalArgumentException) {
            // an empty label
        }
    }

    @Test
    fun parseAnswerFindsTheRecordWhereverItIsAndNeverThrows() {
        val addr = byteArrayOf(192.toByte(), 168.toByte(), 1, 20)
        val good = response(7, "nas-box.local", addr)
        assertArrayEquals(addr, MdnsLookup.parseAnswer(good, good.size, 7, "nas-box.local")!!.address)
        // Names compare without case
        assertArrayEquals(addr, MdnsLookup.parseAnswer(good, good.size, 7, "NAS-BOX.local")!!.address)
        // Not ours, not a response, or another name
        assertNull(MdnsLookup.parseAnswer(good, good.size, 8, "nas-box.local"))
        assertNull(MdnsLookup.parseAnswer(good, good.size, 7, "other.local"))
        val query = good.copyOf().also { it[2] = 0 }
        assertNull(MdnsLookup.parseAnswer(query, query.size, 7, "nas-box.local"))

        // An AAAA record first, then the A record in the additional section (Avahi does this)
        val mixed = packet(7, questions = listOf("nas-box.local"), answers = listOf(rr("nas-box.local", 28, ByteArray(16))),
            additional = listOf(rr("nas-box.local", 1, addr, cls = 0x8001)))
        assertArrayEquals(addr, MdnsLookup.parseAnswer(mixed, mixed.size, 7, "nas-box.local")!!.address)

        // A host without IPv4 answers with its IPv6 address; a link-local one cannot be dialled
        // without its interface, so a routable one is taken
        val v6 = InetAddress.getByName("fd12:3456::20").address
        val linkLocal = InetAddress.getByName("fe80::20").address
        val v6Only = packet(7, questions = listOf("nas-box.local"),
            answers = listOf(rr("nas-box.local", 28, linkLocal, cls = 0x8001), rr("nas-box.local", 28, v6, cls = 0x8001)))
        assertArrayEquals(v6, MdnsLookup.parseAnswer(v6Only, v6Only.size, 7, "nas-box.local")!!.address)
        val linkLocalOnly = packet(7, answers = listOf(rr("nas-box.local", 28, linkLocal)))
        assertNull(MdnsLookup.parseAnswer(linkLocalOnly, linkLocalOnly.size, 7, "nas-box.local"))
        // With both, IPv4 wins wherever it is in the packet
        val both = packet(7, answers = listOf(rr("nas-box.local", 28, v6)), additional = listOf(rr("nas-box.local", 1, addr)))
        assertArrayEquals(addr, MdnsLookup.parseAnswer(both, both.size, 7, "nas-box.local")!!.address)
        // Another host's AAAA, and one of the wrong length, are not ours
        val otherV6 = packet(7, answers = listOf(rr("other.local", 28, v6), rr("nas-box.local", 28, ByteArray(15))))
        assertNull(MdnsLookup.parseAnswer(otherV6, otherV6.size, 7, "nas-box.local"))

        // Every truncation of a good answer is null, never an exception
        for (cut in 0 until good.size) assertNull("cut $cut", MdnsLookup.parseAnswer(good, cut, 7, "nas-box.local"))
        assertNull(MdnsLookup.parseAnswer(good, good.size + 1, 7, "nas-box.local"))

        // A compression pointer loop
        val loop = byteArrayOf(0, 7, 0x84.toByte(), 0, 0, 0, 0, 1, 0, 0, 0, 0, 0xC0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 0, 0, 4, 1, 2, 3, 4)
        assertNull(MdnsLookup.parseAnswer(loop, loop.size, 7, "nas-box.local"))
        // A bad label type, and an A record of the wrong length
        val badLabel = good.copyOf().also { it[12] = 0x47 }
        assertNull(MdnsLookup.parseAnswer(badLabel, badLabel.size, 7, "nas-box.local"))
        val shortA = packet(7, answers = listOf(rr("nas-box.local", 1, byteArrayOf(1, 2, 3))))
        assertNull(MdnsLookup.parseAnswer(shortA, shortA.size, 7, "nas-box.local"))
        // Random bytes
        val rnd = kotlin.random.Random(5)
        repeat(2_000) {
            val junk = rnd.nextBytes(rnd.nextInt(0, 80)).also { if (it.size > 3) { it[0] = 0; it[1] = 7; it[2] = 0x84.toByte() } }
            MdnsLookup.parseAnswer(junk, junk.size, 7, "nas-box.local")
        }
    }

    // ---- DNS packet builders for the tests ----

    private class Rr(val name: String, val type: Int, val cls: Int, val data: ByteArray)

    private fun rr(name: String, type: Int, data: ByteArray, cls: Int = 1) = Rr(name, type, cls, data)

    /** A response; the answer's name is a compression pointer to the question when they match. */
    private fun response(id: Int, name: String, addr: ByteArray) =
        packet(id, questions = listOf(name), answers = listOf(rr(name, 1, addr, cls = 0x8001)))

    private fun packet(id: Int, questions: List<String> = emptyList(), answers: List<Rr> = emptyList(), additional: List<Rr> = emptyList()): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write(v shr 8 and 0xFF); out.write(v and 0xFF) }
        val names = HashMap<String, Int>()
        fun name(n: String) {
            names[n]?.let { u16(0xC000 or it); return }
            names[n] = out.size()
            for (label in n.split('.')) { out.write(label.length); out.write(label.toByteArray()) }
            out.write(0)
        }
        u16(id); u16(0x8400); u16(questions.size); u16(answers.size); u16(0); u16(additional.size)
        for (q in questions) { name(q); u16(1); u16(1) }
        for (r in answers + additional) {
            name(r.name); u16(r.type); u16(r.cls)
            u16(0); u16(120) // TTL
            u16(r.data.size); out.write(r.data)
        }
        return out.toByteArray()
    }
}
