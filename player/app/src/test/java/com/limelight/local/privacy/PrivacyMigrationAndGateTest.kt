package com.limelight.local.privacy

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.BadParcelableException
import android.os.Bundle
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import com.limelight.local.LocalPlayerXR
import com.limelight.local.media.WallDatabase
import com.limelight.local.smb.SmbPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** WallDatabase v5 → v6 and the gate in front of player intents from outside the app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivacyMigrationAndGateTest {

    private fun migrationDbPath(name: String): String {
        val app = RuntimeEnvironment.getApplication() as Application
        val file = app.getDatabasePath(name)
        file.parentFile?.mkdirs()
        file.delete()
        return file.absolutePath
    }

    @Test
    fun migration5To6AddsEmptyPrivacyTablesAndKeepsEverything() {
        val dbName = migrationDbPath("wall-migration-5-6-test.db")
        val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), WallDatabase::class.java)
        helper.createDatabase(dbName, 5).apply {
            execSQL(
                "INSERT INTO watch_progress (sourceId, itemId, title, positionMs, durationMs, updatedAt, parentId) " +
                    "VALUES ('smb:nas', '/电影/降临.mkv', '降临', 120000, 6960000, 1730000000000, NULL)",
            )
            execSQL(
                "INSERT INTO plugin_instances VALUES " +
                    "('jf-1','dev.dreama.jellyfin','客厅 NAS','cipher',1,'AUTHENTICATED',NULL,1700000005000,1700000006000)",
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 6, true, WallDatabase.MIGRATION_5_6)
        migrated.use { mdb ->
            mdb.query("SELECT title FROM watch_progress").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("降临", c.getString(0))
            }
            mdb.query("SELECT displayName FROM plugin_instances").use { c ->
                assertEquals(1, c.count)
            }
            for (table in listOf("source_privacy", "privacy_pin", "privacy_excluded_sources", "privacy_reset_pending")) {
                mdb.query("SELECT COUNT(*) FROM $table").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("$table starts empty", 0, c.getInt(0))
                }
            }
            rebuildPrivacyExcludedOnOpen(mdb)
            mdb.query("SELECT COUNT(*) FROM privacy_excluded_sources").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0, c.getInt(0))
            }

            // Every open starts from what is protected, hidden or still being deleted by 忘记密码
            mdb.execSQL("INSERT INTO source_privacy (sourceId, hidden, locked, updatedAtMs) VALUES ('smb:nas', 0, 1, 1)")
            mdb.execSQL("INSERT INTO source_privacy (sourceId, hidden, locked, updatedAtMs) VALUES ('local', 1, 0, 1)")
            mdb.execSQL("INSERT INTO privacy_reset_pending (sourceId) VALUES ('plugin:gone')")
            mdb.execSQL("INSERT INTO privacy_reset_pending (sourceId) VALUES ('smb:nas')")
            rebuildPrivacyExcludedOnOpen(mdb)
            val excluded = HashSet<String>()
            mdb.query("SELECT sourceId FROM privacy_excluded_sources").use { c ->
                while (c.moveToNext()) excluded += c.getString(0)
            }
            assertEquals(setOf("smb:nas", "local", "plugin:gone"), excluded)
        }
    }

    @Test
    fun aMigratedDatabaseLoadsWithEverySourceVisibleAndNoPin() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as Application
        val dbName = migrationDbPath("wall-migration-5-6-open-test.db")
        val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), WallDatabase::class.java)
        helper.createDatabase(dbName, 5).close()

        val db = Room.databaseBuilder(app, WallDatabase::class.java, dbName)
            .addMigrations(WallDatabase.MIGRATION_5_6, WallDatabase.MIGRATION_6_7)
            .addCallback(WallDatabase.PRIVACY_ON_OPEN)
            .allowMainThreadQueries()
            .build()
        try {
            val c = PrivacyController(
                repo = PrivacyRepository(db.privacy()),
                session = PrivacySession(clock = { 0L }),
                monotonic = { 0L },
                hashDispatcher = Dispatchers.Unconfined,
            )
            c.load()
            val s = c.state.value
            assertTrue(s.loaded)
            assertFalse(s.pinSet)
            assertTrue(s.flags.isEmpty())
            for (id in listOf("local", "webdav", "smb:nas", "plugin:jf-1")) assertFalse(s.isExcluded(id))
            assertNull(db.privacy().getPin())
        } finally {
            db.close()
        }
    }

    @Test
    fun gateFindsTheSourceAPlayerIntentPlaysFrom() {
        val smbUrl = SmbPaths.toUrl("smb:nas", "192.168.1.20", 445, "Movies", "/电影/降临.mkv")
        val bareSmbUrl = SmbPaths.toUrl(null, "192.168.1.20", 445, "Movies", "/电影/降临.mkv")
        val resolveShare: (String) -> String? = { url ->
            SmbPaths.parse(url)?.takeIf { it.host == "192.168.1.20" && it.share == "Movies" }?.let { "smb:nas" }
        }
        val base = "http://192.168.1.5:8080/dav"

        assertEquals(
            setOf("plugin:jf-1"),
            PrivacyLaunchGate.candidateSourceIds("jf-1", null, "https://cdn.example/x.m3u8", resolveShare, base),
        )
        assertEquals(setOf("smb:nas"), PrivacyLaunchGate.candidateSourceIds(null, null, smbUrl, resolveShare, base))
        // A hand-made URL without the id still maps to the saved share that would lend its password
        assertEquals(setOf("smb:nas"), PrivacyLaunchGate.candidateSourceIds(null, null, bareSmbUrl, resolveShare, base))
        assertEquals(
            setOf("webdav"),
            PrivacyLaunchGate.candidateSourceIds(null, null, "$base/电影/a.mkv", resolveShare, base),
        )
        assertEquals(setOf("local"), PrivacyLaunchGate.candidateSourceIds(null, "local", "content://media/1", resolveShare, base))
        // Another app's file, or a DLNA cast URL, names no configured source
        assertTrue(PrivacyLaunchGate.candidateSourceIds(null, null, "content://com.other/file.mp4", resolveShare, base).isEmpty())
        assertTrue(PrivacyLaunchGate.candidateSourceIds(null, null, "http://192.168.1.5:8080/davx/a.mkv", resolveShare, base).isEmpty())
        assertTrue(PrivacyLaunchGate.candidateSourceIds(" ", " ", null, resolveShare, null).isEmpty())
    }

    @Test
    fun baseMatchingRespectsPathBoundaries() {
        val base = "http://host:8080/dav/"
        assertTrue(PrivacyLaunchGate.isUnderBase("http://host:8080/dav", base))
        assertTrue(PrivacyLaunchGate.isUnderBase("http://host:8080/dav/a.mkv", base))
        assertTrue(PrivacyLaunchGate.isUnderBase("HTTP://HOST:8080/dav/a.mkv", base))
        assertTrue(PrivacyLaunchGate.isUnderBase("http://host:8080/dav?x=1", base))
        assertFalse(PrivacyLaunchGate.isUnderBase("http://host:8080/davinci/a.mkv", base))
        assertFalse(PrivacyLaunchGate.isUnderBase("http://other:8080/dav/a.mkv", base))
        assertFalse(PrivacyLaunchGate.isUnderBase("http://host:8080/dav/a.mkv", "/"))
    }

    @Test
    fun aHeldPlaybackKeepsOnlyThePlayersOwnExtrasAndComesBackStamped() {
        val app = RuntimeEnvironment.getApplication()
        val outside = Intent(Intent.ACTION_VIEW, Uri.parse("smb://192.168.1.20/Movies/a.mkv"))
            .putExtra(LocalPlayerXR.EXTRA_TITLE, "降临")
            .putExtra(LocalPlayerXR.EXTRA_SOURCE_ID, "smb:nas")
            .putExtra(LocalPlayerXR.EXTRA_START_MS, 120_000L)
            .putExtra("com.other.EVIL", "x")
            .putExtra(PrivacyLaunchGate.EXTRA_TOKEN, "forged")
        val held = PrivacyLaunchGate.sanitize(outside)
        assertEquals("降临", held.getString(LocalPlayerXR.EXTRA_TITLE))
        assertEquals(120_000L, held.getLong(LocalPlayerXR.EXTRA_START_MS))
        assertFalse(held.containsKey("com.other.EVIL"))
        assertFalse(held.containsKey(PrivacyLaunchGate.EXTRA_TOKEN))

        val again = PrivacyLaunchGate.playerIntent(app, held)
        assertEquals("smb://192.168.1.20/Movies/a.mkv", again.dataString)
        assertEquals("smb:nas", again.getStringExtra(LocalPlayerXR.EXTRA_SOURCE_ID))
        assertTrue(SourcePrivacy.isTrustedLaunch(again.getStringExtra(PrivacyLaunchGate.EXTRA_TOKEN)))
        assertFalse(SourcePrivacy.isTrustedLaunch("forged"))
        assertFalse(SourcePrivacy.isTrustedLaunch(null))
    }

    private fun handOver(token: String?): Intent {
        val held = Bundle().apply {
            putString(LocalPlayerXR.EXTRA_SOURCE_ID, "smb:nas")
            putString("data", "smb://192.168.1.20/Movies/a.mkv")
            putLong(LocalPlayerXR.EXTRA_START_MS, 120_000L)
        }
        val intent = Intent(Intent.ACTION_MAIN).putExtra(PrivacyLaunchGate.EXTRA_PENDING_PLAYBACK, held)
        if (token != null) intent.putExtra(PrivacyLaunchGate.EXTRA_TOKEN, token)
        return intent
    }

    @Test
    fun theWallTakesAHeldPlaybackOnlyFromThePlayersOwnHandOver() {
        assertNull(PrivacyLaunchGate.takePendingPlayback(null))
        assertNull(PrivacyLaunchGate.takePendingPlayback(Intent(Intent.ACTION_MAIN)))

        // Another app sending the wall a playback to start, with no token or a guessed one
        for (token in listOf(null, "forged", "")) {
            val outside = handOver(token)
            assertNull("token $token", PrivacyLaunchGate.takePendingPlayback(outside))
            assertFalse(outside.hasExtra(PrivacyLaunchGate.EXTRA_PENDING_PLAYBACK))
            assertFalse(outside.hasExtra(PrivacyLaunchGate.EXTRA_TOKEN))
        }

        val own = handOver(SourcePrivacy.launchToken)
        val taken = PrivacyLaunchGate.takePendingPlayback(own)
        assertEquals("smb:nas", taken?.getString(LocalPlayerXR.EXTRA_SOURCE_ID))
        assertEquals(120_000L, taken?.getLong(LocalPlayerXR.EXTRA_START_MS))
        // Taken once: the same intent (a recreate, a re-delivery) holds nothing more
        assertFalse(own.hasExtra(PrivacyLaunchGate.EXTRA_PENDING_PLAYBACK))
        assertNull(PrivacyLaunchGate.takePendingPlayback(own))
    }

    @Test
    fun aHeldPlaybackThatCannotBeReadIsDroppedNotThrown() {
        val malformed = object : Intent(Intent.ACTION_MAIN) {
            override fun getBundleExtra(name: String?): Bundle? = throw BadParcelableException("ClassNotFoundException when unmarshalling")
        }
        malformed.putExtra(PrivacyLaunchGate.EXTRA_PENDING_PLAYBACK, Bundle())
        malformed.putExtra(PrivacyLaunchGate.EXTRA_TOKEN, SourcePrivacy.launchToken)
        assertNull(PrivacyLaunchGate.takePendingPlayback(malformed))
        assertFalse(malformed.hasExtra(PrivacyLaunchGate.EXTRA_PENDING_PLAYBACK))
    }

    @Test
    fun extrasThatCannotBeReadAreDroppedBeforeAnythingReadsThem() {
        var broken = true
        val malformed = object : Intent(Intent.ACTION_MAIN) {
            override fun getExtras(): Bundle? = if (broken) throw BadParcelableException("bad parcelable") else super.getExtras()
            override fun replaceExtras(extras: Bundle?): Intent {
                broken = false
                return super.replaceExtras(extras)
            }
        }
        malformed.putExtra("x", "y")
        assertTrue(PrivacyLaunchGate.dropUnreadableExtras(malformed))
        assertNull(malformed.getStringExtra("x"))

        val fine = Intent(Intent.ACTION_MAIN).putExtra("x", "y")
        assertFalse(PrivacyLaunchGate.dropUnreadableExtras(fine))
        assertEquals("y", fine.getStringExtra("x"))
        assertFalse(PrivacyLaunchGate.dropUnreadableExtras(null))
    }

    @Test
    fun aHeldBundleKeepsKnownKeysWithTheRightTypesOnly() {
        val held = Bundle().apply {
            putString(LocalPlayerXR.EXTRA_TITLE, "降临")
            putInt(LocalPlayerXR.EXTRA_SOURCE_ID, 7) // wrong type
            putString(LocalPlayerXR.EXTRA_START_MS, "120000") // wrong type
            putLong(LocalPlayerXR.EXTRA_DURATION_MS, 6_960_000L)
            putString("data", "smb://192.168.1.20/Movies/a.mkv")
            putString("com.other.EVIL", "x")
            putBundle("nested", Bundle())
        }
        val copy = PrivacyLaunchGate.copyKnown(held)
        assertEquals(setOf(LocalPlayerXR.EXTRA_TITLE, LocalPlayerXR.EXTRA_DURATION_MS, "data"), copy.keySet())
        assertEquals("降临", copy.getString(LocalPlayerXR.EXTRA_TITLE))
        assertEquals(6_960_000L, copy.getLong(LocalPlayerXR.EXTRA_DURATION_MS))
    }
}
