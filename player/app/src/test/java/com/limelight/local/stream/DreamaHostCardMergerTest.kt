package com.limelight.local.stream

import com.limelight.local.dreamahost.DreamaEndKind
import com.limelight.local.dreamahost.ManualHost
import com.limelight.local.dreamahost.TrustRecord
import com.limelight.local.dreamahost.app.messageRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The cast page's Mac cards: mDNS, typed addresses and paired Macs merged into one list. */
class DreamaHostCardMergerTest {
    private fun svc(name: String, addr: String, id: String? = null, display: String? = null, v: String? = "1") =
        DiscoveredLanService("_dreama-host._tcp", name, addr, 48100,
            buildMap { id?.let { put("id", it) }; display?.let { put("name", it) }; v?.let { put("v", it) } })

    private fun trust(id: String, name: String) = TrustRecord(id, name, ByteArray(32), 0)

    @Test
    fun mdnsCardsUseTheTxtIdAndNameAndMarkPairing() {
        val cards = DreamaHostCardMerger.merge(
            listOf(svc("Mac-A", "10.0.0.2", id = "h1", display = "书房"), svc("Mac-B", "10.0.0.3", id = "h2")),
            emptyList(), listOf(trust("h1", "书房")),
        )
        assertEquals(listOf("h1", "h2"), cards.map { it.key })
        val a = cards[0]
        assertEquals("书房", a.name)
        assertTrue(a.paired && a.online)
        assertEquals("10.0.0.2", a.address)
        assertEquals("Mac-B", cards[1].name)
        assertFalse(cards[1].paired)
    }

    @Test
    fun aServiceWithoutIdIsKeyedByAddressAndCannotBePaired() {
        val cards = DreamaHostCardMerger.merge(listOf(svc("Mac", "10.0.0.9", id = null)), emptyList(), emptyList())
        assertEquals("mdns:10.0.0.9:48100", cards.single().key)
        assertNull(cards.single().hostId)
        assertFalse(cards.single().paired)
    }

    @Test
    fun anotherProtocolVersionIsFlagged() {
        val cards = DreamaHostCardMerger.merge(
            listOf(svc("New", "10.0.0.2", id = "h1", v = "2"), svc("Same", "10.0.0.3", id = "h2", v = "1"),
                svc("None", "10.0.0.4", id = "h3", v = null)),
            emptyList(), emptyList(), protocolVersion = 1,
        )
        assertEquals(mapOf("h1" to true, "h2" to false, "h3" to false), cards.associate { it.key to it.versionMismatch })
    }

    @Test
    fun aTypedAddressMergesIntoItsMdnsCardOnceItsIdIsKnown() {
        val cards = DreamaHostCardMerger.merge(
            listOf(svc("Mac-A", "10.0.0.2", id = "h1")),
            listOf(ManualHost("mac.local", hostId = "h1"), ManualHost("10.0.0.50")),
            listOf(trust("h1", "Mac-A")),
        )
        assertEquals(2, cards.size)
        val merged = cards.first { it.key == "h1" }
        assertEquals("mac.local:48100", merged.manualKey)
        assertTrue(merged.online)
        val typed = cards.first { it.key == "manual:10.0.0.50:48100" }
        assertFalse(typed.online)
        assertFalse(typed.paired)
        assertEquals("10.0.0.50", typed.address)
    }

    @Test
    fun aPairedTypedMacOffMdnsKeepsItsAddress() {
        val cards = DreamaHostCardMerger.merge(emptyList(), listOf(ManualHost("10.0.0.7", 48200, "h9")),
            listOf(trust("h9", "办公室")))
        val c = cards.single()
        assertEquals("h9", c.key)
        assertEquals("办公室", c.name)
        assertTrue(c.paired)
        assertFalse(c.online)
        assertEquals("10.0.0.7", c.address)
        assertEquals(48200, c.port)
    }

    @Test
    fun pairedMacsNotSeenAreOfflineWithoutAnAddressAndSortLast() {
        val cards = DreamaHostCardMerger.merge(
            listOf(svc("Z unpaired", "10.0.0.3", id = "h2"), svc("Y paired", "10.0.0.2", id = "h1")),
            listOf(ManualHost("10.0.0.50")),
            listOf(trust("h1", "Y paired"), trust("h3", "Away")),
        )
        assertEquals(listOf("h1", "h2", "manual:10.0.0.50:48100", "h3"), cards.map { it.key })
        val away = cards.last()
        assertNull(away.address)
        assertTrue(away.paired)
        assertFalse(away.online)
    }

    @Test
    fun everyEndReasonHasAChineseMessageAndTheUiNamesNoOtherProduct() {
        for (kind in DreamaEndKind.entries) {
            val text = XmlStringLookup.get(kind.messageRes())
            assertTrue("$kind", text.isNotBlank())
            assertTrue("$kind is Chinese: $text", text.any { it.code in 0x4E00..0x9FFF })
        }
        assertTrue(XmlStringLookup.get(DreamaEndKind.NO_SCREEN_RECORDING.messageRes()).contains("录屏"))
        assertEquals("Mac 上还没有打开配对。请在 Mac 菜单栏选「配对新头显」，再在头显上重新配对",
            XmlStringLookup.get(DreamaEndKind.PAIR_CLOSED.messageRes()))
        assertEquals("这台 Mac 已经不认识这台头显，需要重新配对。请先在 Mac 菜单栏选「配对新头显」，再在头显上重新配对",
            XmlStringLookup.get(DreamaEndKind.HOST_FORGOT_HEADSET.messageRes()))
        val xml = listOf(File("src/main/res/values/strings_depth3d.xml"), File("app/src/main/res/values/strings_depth3d.xml"))
            .first { it.isFile }.readLines().filter { it.contains("name=\"dreama_") }
        assertTrue(xml.size > 50)
        for (line in xml) {
            assertFalse(line, line.contains("Moonlight", ignoreCase = true) || line.contains("Sunshine", ignoreCase = true))
        }
    }
}
