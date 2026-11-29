package com.limelight.local.smb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmbPathsTest {

    @Test
    fun normalizeCollapsesSeparatorsDotsAndBackslashes() {
        assertEquals("/", SmbPaths.normalize(null))
        assertEquals("/", SmbPaths.normalize(""))
        assertEquals("/", SmbPaths.normalize("/"))
        assertEquals("/a/b", SmbPaths.normalize("a//b/"))
        assertEquals("/a/b", SmbPaths.normalize("\\a\\b\\"))
        assertEquals("/a/c", SmbPaths.normalize("/a/./b/../c"))
        // ".." never climbs above the share root
        assertEquals("/x", SmbPaths.normalize("/../../x"))
        assertEquals("/电影/Blade Runner (1982)", SmbPaths.normalize("电影\\Blade Runner (1982)\\"))
    }

    @Test
    fun folderIdNameParentJoinAndIsUnder() {
        assertEquals("/", SmbPaths.folderId("/"))
        assertEquals("/电影/剧集/", SmbPaths.folderId("电影/剧集"))
        assertEquals("", SmbPaths.name("/"))
        assertEquals("权力的游戏 S01E01.mkv", SmbPaths.name("/剧集/权力的游戏/权力的游戏 S01E01.mkv"))
        assertEquals("/剧集/权力的游戏", SmbPaths.parent("/剧集/权力的游戏/权力的游戏 S01E01.mkv"))
        assertEquals("/", SmbPaths.parent("/top.mkv"))
        assertEquals("/", SmbPaths.parent("/"))
        assertEquals("/a/b c/d", SmbPaths.join("/a/b c", "d"))
        assertEquals("/a/d", SmbPaths.join("/a/b", "../d"))
        assertTrue(SmbPaths.isUnder("/电影/x.mkv", "/电影"))
        assertTrue(SmbPaths.isUnder("/电影", "/电影/"))
        assertTrue(SmbPaths.isUnder("/anything", "/"))
        // A sibling that shares a prefix is not inside
        assertFalse(SmbPaths.isUnder("/电影2/x.mkv", "/电影"))
    }

    @Test
    fun smbjPathUsesBackslashesWithoutLeadingSeparator() {
        assertEquals("", SmbPaths.toSmbjPath("/"))
        assertEquals("电影\\Blade Runner (1982)\\Blade Runner.mkv", SmbPaths.toSmbjPath("/电影/Blade Runner (1982)/Blade Runner.mkv"))
    }

    @Test
    fun urlEncodesEverySegmentAndRoundTrips() {
        val path = "/电影/Blade Runner (1982)/100% #1 [Remux] 'final'?.mkv"
        val url = SmbPaths.toUrl("smb-abc", "nas.local", 445, "Media Share", path)
        assertTrue(url, url.startsWith("smb://smb-abc@nas.local/Media%20Share/%E7%94%B5%E5%BD%B1/"))
        // Nothing that would end a path or start a query/fragment survives unencoded
        val afterAuthority = url.substringAfter("nas.local/")
        assertFalse(afterAuthority.contains(' '))
        assertFalse(afterAuthority.contains('#'))
        assertFalse(afterAuthority.contains('?'))
        assertTrue(afterAuthority.contains("100%25%20%231"))

        val parsed = SmbPaths.parse(url)!!
        assertEquals("smb-abc", parsed.sourceId)
        assertEquals("nas.local", parsed.host)
        assertEquals(445, parsed.port)
        assertEquals("Media Share", parsed.share)
        assertEquals(path, parsed.path)
    }

    @Test
    fun deepUnicodePathsRoundTrip() {
        val segments = (1..40).map { i -> "第${i}层 folder ${"é".repeat(i % 3)} 🎬" }
        val path = "/" + segments.joinToString("/") + "/最终 文件.mkv"
        val url = SmbPaths.toUrl("smb-1", "192.168.1.5", 4455, "共享", path)
        val parsed = SmbPaths.parse(url)!!
        assertEquals(path, parsed.path)
        assertEquals(4455, parsed.port)
        assertEquals("共享", parsed.share)
        assertEquals(SmbPaths.toSmbjPath(path).count { it == '\\' }, 40)
    }

    @Test
    fun shareRootUrlAndDefaultPortAreOmitted() {
        val url = SmbPaths.toUrl(null, "nas", 445, "/movies/", "/")
        assertEquals("smb://nas/movies", url)
        val parsed = SmbPaths.parse(url)!!
        assertNull(parsed.sourceId)
        assertEquals("movies", parsed.share)
        assertEquals("/", parsed.path)
    }

    @Test
    fun ipv6HostsAreBracketed() {
        assertEquals("[fe80::1]", SmbPaths.formatHost("fe80::1"))
        assertEquals("[fe80::1]", SmbPaths.formatHost("[fe80::1]"))
        val url = SmbPaths.toUrl("id", "fe80::1", 8445, "s", "/a.mkv")
        assertEquals("smb://id@[fe80::1]:8445/s/a.mkv", url)
        val parsed = SmbPaths.parse(url)!!
        assertEquals("fe80::1", parsed.host)
        assertEquals(8445, parsed.port)
    }

    @Test
    fun parseRejectsWhatIsNotAnSmbUrl() {
        assertNull(SmbPaths.parse(null))
        assertNull(SmbPaths.parse("http://nas/share/a.mkv"))
        assertNull(SmbPaths.parse("smb://"))
        assertNull(SmbPaths.parse("smb://nas"))
        assertNull(SmbPaths.parse("smb://nas:notaport/share"))
        assertNull(SmbPaths.parse("smb://[fe80::1/share"))
        // Scheme is case-insensitive
        assertEquals("share", SmbPaths.parse("SMB://nas/share/a")!!.share)
    }

    @Test
    fun decodeIsStrictUtf8AndKeepsStrayPercents() {
        assertEquals("100%", SmbPaths.decode("100%"))
        assertEquals("a%zzb", SmbPaths.decode("a%zzb"))
        assertEquals("电影", SmbPaths.decode("%E7%94%B5%E5%BD%B1"))
        assertEquals("a b", SmbPaths.decode("a%20b"))
        // A literal non-ASCII char next to escapes survives
        assertEquals("电 影", SmbPaths.decode("电%20影"))
        assertEquals("a+b", SmbPaths.decode("a+b"))
        assertEquals("%E7%94%B5", SmbPaths.encodeSegment("电"))
        assertEquals("a-b_c.d~e", SmbPaths.encodeSegment("a-b_c.d~e"))
    }

    @Test
    fun hostInputAcceptsPlainHostsUncPathsAndUrls() {
        SmbPaths.parseHostInput("nas").let {
            assertEquals("nas", it!!.host); assertEquals(445, it.port); assertEquals("", it.share); assertEquals("/", it.path)
        }
        SmbPaths.parseHostInput("  192.168.1.20:4455 ").let {
            assertEquals("192.168.1.20", it!!.host); assertEquals(4455, it.port)
        }
        SmbPaths.parseHostInput("\\\\NAS\\影视 库\\电影\\2024").let {
            assertEquals("NAS", it!!.host); assertEquals("影视 库", it.share); assertEquals("/电影/2024", it.path)
        }
        SmbPaths.parseHostInput("//nas/share").let {
            assertEquals("nas", it!!.host); assertEquals("share", it.share)
        }
        SmbPaths.parseHostInput("smb://user@nas.local:445/share/sub/").let {
            assertEquals("nas.local", it!!.host); assertEquals("share", it.share); assertEquals("/sub", it.path)
        }
        SmbPaths.parseHostInput("[fe80::2]").let { assertEquals("fe80::2", it!!.host) }
        assertNull(SmbPaths.parseHostInput(""))
        assertNull(SmbPaths.parseHostInput("   "))
        assertNull(SmbPaths.parseHostInput("my nas"))
        assertNull(SmbPaths.parseHostInput("nas:port"))
    }

    @Test
    fun extensionIsLowercaseAndEmptyWithoutDot() {
        assertEquals("mkv", SmbPaths.extension("Film.2024.MKV"))
        assertEquals("", SmbPaths.extension("README"))
        assertEquals("", SmbPaths.extension("trailing."))
    }
}
