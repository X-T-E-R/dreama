package com.limelight.local.smb

import com.limelight.local.stream.MapPrefsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmbStoreTest {

    private fun cfg(
        id: String,
        host: String = "nas",
        share: String = "media",
        user: String = "alice",
        password: String = "pw-$id",
        guest: Boolean = false,
        port: Int = 445,
        subfolder: String = "/",
    ) = SmbServerConfig(id = id, name = "N $id", host = host, port = port, share = share, subfolder = subfolder, user = user, password = password, guest = guest)

    @Test
    fun keepsSeveralSourcesInOrderAndEditsInPlace() {
        val store = SmbStore(MapPrefsStore())
        val a = cfg("smb-a")
        val b = cfg("smb-b", host = "192.168.1.9", share = "电影", subfolder = "/华语/2024")
        store.save(a)
        store.save(b)
        assertEquals(listOf("smb-a", "smb-b"), store.all().map { it.id })
        assertEquals(b, store.get("smb-b"))
        assertEquals("/华语/2024", store.get("smb-b")!!.rootPath)

        // Edit keeps the position
        store.save(a.copy(name = "Renamed", password = "new"))
        assertEquals(listOf("smb-a", "smb-b"), store.all().map { it.id })
        assertEquals("Renamed", store.get("smb-a")!!.name)
        assertEquals("new", store.get("smb-a")!!.password)

        store.remove("smb-a")
        assertEquals(listOf("smb-b"), store.all().map { it.id })
        assertNull(store.get("smb-a"))
        // Removing an unknown id is harmless
        store.remove("smb-zzz")
        assertEquals(1, store.all().size)
    }

    @Test
    fun removeDropsEveryKeyIncludingThePassword() {
        val prefs = MapPrefsStore()
        val store = SmbStore(prefs)
        store.save(cfg("smb-a", password = "secret"))
        assertTrue(prefs.all.values.any { it == "secret" })
        store.remove("smb-a")
        assertFalse(prefs.all.values.any { it == "secret" })
        assertFalse(prefs.all.keys.any { it.startsWith("smb-a.") })
    }

    @Test
    fun guestAndAccountFieldsSurviveTheRoundTrip() {
        val store = SmbStore(MapPrefsStore())
        val g = SmbServerConfig(id = "smb-g", name = "Guest", host = "fe80::1", port = 4455, share = "pub", guest = true)
        val d = SmbServerConfig(id = "smb-d", name = "Dom", host = "nas", share = "s", user = "bob", password = "p", domain = "WORKGROUP")
        store.save(g)
        store.save(d)
        assertEquals(g, store.get("smb-g"))
        assertEquals(d, store.get("smb-d"))
    }

    @Test
    fun resolvePrefersTheSourceIdThenHostPortShare() {
        val store = SmbStore(MapPrefsStore())
        val a = cfg("smb-a", share = "Media")
        val b = cfg("smb-b", share = "Media", user = "bob")
        store.save(a)
        store.save(b)
        val urlB = SmbPaths.parse(b.urlFor("/x.mkv"))!!
        assertEquals("smb-b", store.resolve(urlB)!!.id)
        // No id (a hand-typed URL): the first source on that host and share, case-insensitive
        val bare = SmbPaths.parse("smb://NAS/media/x.mkv")!!
        assertEquals("smb-a", store.resolve(bare)!!.id)
        // Different port: no match
        assertNull(store.resolve(SmbPaths.parse("smb://nas:4455/media/x.mkv")!!))
        // A removed source falls back to a remaining one on the same share
        store.remove("smb-b")
        assertEquals("smb-a", store.resolve(urlB)!!.id)
        store.remove("smb-a")
        assertNull(store.resolve(urlB))
    }

    @Test
    fun toStringNeverShowsThePassword() {
        val c = cfg("smb-a", password = "hunter2-very-secret")
        assertFalse(c.toString().contains("hunter2"))
        assertTrue(c.toString().contains("<redacted>"))
    }

    @Test
    fun urlsCarryTheSourceIdNeverCredentials() {
        val c = cfg("smb-a", user = "alice", password = "hunter2")
        val url = c.urlFor("/电影/a b.mkv")
        assertTrue(url.startsWith("smb://smb-a@nas/media/"))
        assertFalse(url.contains("alice"))
        assertFalse(url.contains("hunter2"))
    }

    @Test
    fun endpointAndAccountComparison() {
        val a = cfg("smb-a")
        assertTrue(a.sameEndpoint(a.copy(id = "smb-other", host = "NAS", share = "MEDIA")))
        assertFalse(a.sameEndpoint(a.copy(password = "other")))
        assertFalse(a.sameEndpoint(a.copy(port = 4455)))
        val g1 = cfg("g1", guest = true, user = "", password = "")
        assertTrue(g1.sameAccount(g1.copy(id = "g2")))
        assertFalse(g1.sameAccount(a))
    }

    /** WallModel.saveSmb drops the scanned files of an edited source only when this says so. */
    @Test
    fun theLibraryMovesOnlyWithTheShareOrTheFolder() {
        val a = cfg("smb-a", host = "nas.local", share = "Media", subfolder = "/电影")
        // A new address, port or account still reaches the same files: the library stays
        for (edited in listOf(
            a.copy(host = "192.168.1.20"),
            a.copy(host = "NAS.LOCAL"),
            a.copy(port = 4455),
            a.copy(user = "bob", password = "other"),
            a.copy(domain = "WORKGROUP"),
            a.copy(guest = true, user = "", password = ""),
            a.copy(name = "Renamed"),
            a.copy(share = "MEDIA"),
            a.copy(subfolder = "电影/"),
            a.copy(subfolder = "\\电影\\"),
        )) {
            assertFalse(edited.toString(), edited.libraryMovedFrom(a))
        }
        // Another share or another folder is another library
        for (edited in listOf(
            a.copy(share = "Photos"),
            a.copy(subfolder = "/"),
            a.copy(subfolder = "/电影/华语"),
            a.copy(subfolder = "/电视剧"),
            a.copy(host = "192.168.1.20", share = "Photos"),
        )) {
            assertTrue(edited.toString(), edited.libraryMovedFrom(a))
        }
        // Folder names are case-sensitive on a Samba share, so a case change is a move
        assertTrue(a.copy(subfolder = "/Movies").libraryMovedFrom(a.copy(subfolder = "/movies")))
    }

    @Test
    fun displayAddressAndIds() {
        assertEquals("nas/media", cfg("x").displayAddress)
        assertEquals("nas:4455/media/sub/深", cfg("x", port = 4455, subfolder = "sub\\深\\").displayAddress)
        assertEquals("[fe80::1]/media", cfg("x", host = "fe80::1").displayAddress)
        val id1 = SmbStore.newId()
        val id2 = SmbStore.newId()
        assertNotEquals(id1, id2)
        assertTrue(SmbStore.isSmbSourceId(id1))
        assertFalse(SmbStore.isSmbSourceId("webdav"))
        assertFalse(SmbStore.isSmbSourceId(null))
    }
}
