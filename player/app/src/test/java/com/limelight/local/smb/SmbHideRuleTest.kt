package com.limelight.local.smb

import com.limelight.local.library.FileNameParser
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a share hides, in the browser and the library scan alike (both list through SmbFs.list). */
class SmbHideRuleTest {

    private val hidden = 0x2L
    private val system = 0x4L
    private val directory = 0x10L
    private val readOnly = 0x1L
    private val archive = 0x20L

    private val housekeeping = listOf(
        "#recycle", "@eaDir", "@Recycle", "#snapshot", "@Recently-Snapshot",
        "\$RECYCLE.BIN", "System Volume Information", "lost+found",
        ".recycle", ".snapshot", ".DS_Store", "._Blade Runner.mkv", ".AppleDouble", ".Trashes", ".@__thumb",
        "Thumbs.db", "thumbs.db", "~\$notes.docx",
    )

    @Test
    fun housekeepingEntriesAreHiddenWhateverTheirCase() {
        for (name in housekeeping) {
            assertFalse(name, SmbFs.isListable(name))
            assertFalse(name, SmbFs.isListable(name, directory))
        }
        assertFalse(SmbFs.isListable("#RECYCLE", directory))
        assertFalse(SmbFs.isListable("\$recycle.bin", directory))
        assertFalse(SmbFs.isListable("SYSTEM VOLUME INFORMATION", directory))
        assertFalse(SmbFs.isListable(""))
    }

    @Test
    fun windowsHiddenSystemEntriesAreHiddenButHiddenAloneIsNot() {
        // Windows marks its own folders (a share's desktop.ini, a recycle bin under another name)
        // hidden *and* system; a user's hidden folder stays visible, as Explorer shows it
        assertFalse(SmbFs.isListable("desktop.ini", hidden or system or archive))
        assertFalse(SmbFs.isListable("Config.Msi", hidden or system or directory))
        assertTrue(SmbFs.isListable("Private films", hidden or directory))
        assertTrue(SmbFs.isListable("Kernel films", system or directory))
        assertTrue(SmbFs.isListable("Blade Runner.mkv", readOnly or archive))
    }

    @Test
    fun ordinaryNamesThatOnlyLookSpecialStay() {
        for (name in listOf(
            "Extras", "Trailers", "Sample", // the scan skips these as folders, browsing shows them
            "recycle", "eaDir", "lost and found", "Recycle Bin films",
            "#1 Hits", "@home", "\$5 a day.mkv", "~notes.txt", "Thumbs.db.mkv",
            "电影", "千と千尋の神隠し 2001.mkv", "a.b.c.mkv",
        )) {
            assertTrue(name, SmbFs.isListable(name))
            assertTrue(name, SmbFs.isListable(name, directory))
        }
    }

    @Test
    fun theScanSkipsEverythingBrowsingHidesAndExtrasOnTop() {
        // The library scan skips folders with FileNameParser.shouldSkipFolder, which builds on
        // the same isSystemEntry list, so nothing hidden while browsing turns up in the library
        for (name in listOf(
            "#recycle", "@eaDir", "@Recycle", "#snapshot", "@Recently-Snapshot",
            "\$RECYCLE.BIN", "System Volume Information", "lost+found", ".recycle", ".snapshot",
        )) {
            assertTrue(name, FileNameParser.isSystemEntry(name))
            assertTrue(name, FileNameParser.shouldSkipFolder(name))
        }
        for (name in listOf("Extras", "featurettes", "Behind The Scenes", "Trailers", "Sample")) {
            assertFalse(name, FileNameParser.isSystemEntry(name))
            assertTrue(name, FileNameParser.shouldSkipFolder(name))
        }
        for (name in listOf("电影", "Season 1", "recycle", "#1 Hits")) {
            assertFalse(name, FileNameParser.isSystemEntry(name))
            assertFalse(name, FileNameParser.shouldSkipFolder(name))
        }
    }
}
