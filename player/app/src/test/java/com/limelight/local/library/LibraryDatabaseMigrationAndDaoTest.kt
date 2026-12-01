package com.limelight.local.library

import android.app.Application
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import com.limelight.local.media.WallDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryDatabaseMigrationAndDaoTest {

    private lateinit var app: Application
    private lateinit var db: WallDatabase

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
    }

    private fun migrationDbPath(name: String): String {
        val file = app.getDatabasePath(name)
        file.parentFile?.mkdirs()
        file.delete()
        return file.absolutePath
    }

    @Test
    fun roomMigrationTestHelperV3ToV4PreservesEveryWatchProgressAndPluginRow() {
        val dbName = migrationDbPath("wall-migration-3-4-test.db")
        val helper = MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            WallDatabase::class.java,
        )

        helper.createDatabase(dbName, 3).apply {
            execSQL("PRAGMA foreign_keys = ON")
            // Pre-populate watch_progress (both null and non-null parentId)
            execSQL(
                "INSERT INTO watch_progress (sourceId, itemId, title, positionMs, durationMs, updatedAt, parentId) " +
                    "VALUES ('local', 'v:101', '流浪地球2', 360000, 10380000, 1730000000000, NULL)",
            )
            execSQL(
                "INSERT INTO watch_progress (sourceId, itemId, title, positionMs, durationMs, updatedAt, parentId) " +
                    "VALUES ('plugin:jf-1', 'ep-204', '第 4 集', 120000, 2700000, 1730000050000, 'season-2')",
            )
            // Pre-populate plugin_packages, plugin_instances, plugin_repositories
            execSQL(
                "INSERT INTO plugin_packages VALUES " +
                    "('dev.dreama.jellyfin','Jellyfin','1.0.2','depth3d','Official JF','{}','/pkg/jf'," +
                    "'builtin:dev.dreama.jellyfin','https://repo.example/index.json','repo:https://repo.example/index.json'," +
                    "'sha256abc',1,0,'{\"lan\":true}',1700000001000,1700000002000)",
            )
            execSQL(
                "INSERT INTO plugin_packages VALUES " +
                    "('dev.dreama.ref','Reference','1.0.0','depth3d','Ref','{}','/pkg/ref'," +
                    "NULL,NULL,'local-file','sha256def',0,1,'{}',1700000003000,1700000004000)",
            )
            execSQL(
                "INSERT INTO plugin_instances VALUES " +
                    "('jf-1','dev.dreama.jellyfin','客厅 NAS','cipher-payload-1',1,'AUTHENTICATED','{\"name\":\"alice\"}',1700000005000,1700000006000)",
            )
            execSQL(
                "INSERT INTO plugin_instances VALUES " +
                    "('jf-2','dev.dreama.jellyfin','书房服务器','cipher-payload-2',0,'NEEDS_AUTH',NULL,1700000007000,1700000008000)",
            )
            execSQL(
                "INSERT INTO plugin_repositories VALUES " +
                    "('https://repo.example/index.json','官方仓库',1700000009000,'{\"plugins\":[]}')",
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 4, true, WallDatabase.MIGRATION_3_4)
        migrated.use { mdb ->
            // Verify watch_progress rows are 100% intact
            mdb.query("SELECT sourceId, itemId, title, positionMs, durationMs, updatedAt, parentId FROM watch_progress ORDER BY itemId ASC").use { c ->
                assertEquals(2, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("plugin:jf-1", c.getString(0))
                assertEquals("ep-204", c.getString(1))
                assertEquals("第 4 集", c.getString(2))
                assertEquals(120000L, c.getLong(3))
                assertEquals(2700000L, c.getLong(4))
                assertEquals(1730000050000L, c.getLong(5))
                assertEquals("season-2", c.getString(6))

                assertTrue(c.moveToNext())
                assertEquals("local", c.getString(0))
                assertEquals("v:101", c.getString(1))
                assertEquals("流浪地球2", c.getString(2))
                assertEquals(360000L, c.getLong(3))
                assertEquals(10380000L, c.getLong(4))
                assertEquals(1730000000000L, c.getLong(5))
                assertTrue(c.isNull(6))
            }

            // Verify plugin_packages rows are 100% intact
            mdb.query("SELECT pluginId, version, sha256, enabled FROM plugin_packages ORDER BY pluginId ASC").use { c ->
                assertEquals(2, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("dev.dreama.jellyfin", c.getString(0))
                assertEquals("1.0.2", c.getString(1))
                assertEquals("sha256abc", c.getString(2))
                assertEquals(1, c.getInt(3))
                assertTrue(c.moveToNext())
                assertEquals("dev.dreama.ref", c.getString(0))
                assertEquals("1.0.0", c.getString(1))
                assertEquals("sha256def", c.getString(2))
                assertEquals(0, c.getInt(3))
            }

            // Verify plugin_instances rows are 100% intact
            mdb.query("SELECT instanceId, displayName, encryptedConfig, authState FROM plugin_instances ORDER BY instanceId ASC").use { c ->
                assertEquals(2, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("jf-1", c.getString(0))
                assertEquals("客厅 NAS", c.getString(1))
                assertEquals("cipher-payload-1", c.getString(2))
                assertEquals("AUTHENTICATED", c.getString(3))
                assertTrue(c.moveToNext())
                assertEquals("jf-2", c.getString(0))
                assertEquals("书房服务器", c.getString(1))
                assertEquals("cipher-payload-2", c.getString(2))
                assertEquals("NEEDS_AUTH", c.getString(3))
            }

            // Verify plugin_repositories rows are 100% intact
            mdb.query("SELECT url, name, lastSyncedAt FROM plugin_repositories").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("https://repo.example/index.json", c.getString(0))
                assertEquals("官方仓库", c.getString(1))
                assertEquals(1700000009000L, c.getLong(2))
            }

            // Verify new tables (including library_sources) are usable right after migration
            mdb.execSQL(
                "INSERT INTO home_rows (rowId, position, enabled) VALUES ('upnext', 0, 1)",
            )
            mdb.query("SELECT COUNT(*) FROM home_rows").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
            mdb.execSQL(
                "INSERT INTO library_sources (sourceId, firstScanDoneAt, lastSuccessAt, lastAttemptAt, lastError) " +
                    "VALUES ('webdav', 1730000100000, 1730000200000, 1730000200000, NULL)",
            )
            mdb.query("SELECT sourceId, firstScanDoneAt, lastSuccessAt, lastError FROM library_sources").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("webdav", c.getString(0))
                assertEquals(1730000100000L, c.getLong(1))
                assertEquals(1730000200000L, c.getLong(2))
                assertTrue(c.isNull(3))
            }
            mdb.execSQL(
                "INSERT INTO library_folders (sourceId, folderPath, sidecarDigest, emptySince) " +
                    "VALUES ('webdav', '/Movies', 'digest123', NULL)",
            )
            mdb.query("SELECT sourceId, folderPath, sidecarDigest, emptySince FROM library_folders").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("webdav", c.getString(0))
                assertEquals("/Movies", c.getString(1))
                assertEquals("digest123", c.getString(2))
                assertTrue(c.isNull(3))
            }
        }
    }

    @Test
    fun roomMigrationTestHelperFullChainV1ToV4PreservesData() {
        val dbName = migrationDbPath("wall-migration-1-4-test.db")
        val helper = MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            WallDatabase::class.java,
        )

        helper.createDatabase(dbName, 1).apply {
            execSQL(
                "INSERT INTO watch_progress (sourceId, itemId, title, positionMs, durationMs, updatedAt) " +
                    "VALUES ('webdav', '/movies/dune.mkv', '沙丘', 90000, 9300000, 1700000000000)",
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(
            dbName,
            4,
            true,
            WallDatabase.MIGRATION_1_2,
            WallDatabase.MIGRATION_2_3,
            WallDatabase.MIGRATION_3_4,
        )
        migrated.use { mdb ->
            mdb.query("SELECT sourceId, itemId, title, positionMs, parentId FROM watch_progress").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("webdav", c.getString(0))
                assertEquals("/movies/dune.mkv", c.getString(1))
                assertEquals("沙丘", c.getString(2))
                assertEquals(90000L, c.getLong(3))
                assertTrue(c.isNull(4))
            }
            // Verify v1 -> v4 created library_sources as well
            mdb.execSQL(
                "INSERT INTO library_sources (sourceId, firstScanDoneAt, lastSuccessAt, lastAttemptAt, lastError) " +
                    "VALUES ('local', NULL, NULL, 1730000000000, 'timeout')",
            )
            mdb.query("SELECT sourceId, lastError FROM library_sources").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("local", c.getString(0))
                assertEquals("timeout", c.getString(1))
            }
            // Verify v1 -> v4 created library_folders as well
            mdb.execSQL(
                "INSERT INTO library_folders (sourceId, folderPath, sidecarDigest, emptySince) " +
                    "VALUES ('local', '/Movies', 'empty', 1730000000000)",
            )
            mdb.query("SELECT sourceId, folderPath, emptySince FROM library_folders").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("local", c.getString(0))
                assertEquals("/Movies", c.getString(1))
                assertEquals(1730000000000L, c.getLong(2))
            }
        }
    }

    @Test
    fun roomMigrationTestHelperV4ToV5PreservesAllExistingLibraryAndPluginData() {
        val dbName = migrationDbPath("wall-migration-4-5-test.db")
        val helper = MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            WallDatabase::class.java,
        )

        helper.createDatabase(dbName, 4).apply {
            execSQL("PRAGMA foreign_keys = ON")
            execSQL(
                "INSERT INTO watch_progress (sourceId, itemId, title, positionMs, durationMs, updatedAt, parentId) " +
                    "VALUES ('local', 'v:401', '星际穿越', 180000, 10140000, 1730000000000, NULL)",
            )
            execSQL(
                "INSERT INTO plugin_packages VALUES " +
                    "('com.example.douban','豆瓣','1.0.0','Author','Desc','{}','/pkg/db'," +
                    "NULL,NULL,'local-file','sha45',1,0,'{}',1700000001000,1700000002000)",
            )
            execSQL(
                "INSERT INTO library_sources (sourceId, firstScanDoneAt, lastSuccessAt, lastAttemptAt, lastError) " +
                    "VALUES ('local', 1730000100000, 1730000200000, 1730000200000, NULL)",
            )
            execSQL(
                "INSERT INTO titles (titleKey, kind, tmdbId, imdbId, title, originalTitle, year, overview, rating, voteCount, " +
                    "runtimeMin, genres, posterUrl, backdropUrl, status, seasonCount, language, provider, fetchedAt, addedAt, lastAddedAt) " +
                    "VALUES ('tmdb:movie:157336','MOVIE','157336','tt0816692','星际穿越','Interstellar',2014,'简介',8.4,1000,169,'[\"科幻\"]',NULL,NULL,NULL,NULL,'zh-CN','tmdb',1000,1000,1000)",
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 5, true, WallDatabase.MIGRATION_4_5)
        migrated.use { mdb ->
            mdb.query("SELECT title, positionMs FROM watch_progress WHERE itemId = 'v:401'").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("星际穿越", c.getString(0))
                assertEquals(180000L, c.getLong(1))
            }
            mdb.query("SELECT pluginId, version FROM plugin_packages").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("com.example.douban", c.getString(0))
                assertEquals("1.0.0", c.getString(1))
            }
            mdb.query("SELECT titleKey, title FROM titles").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("tmdb:movie:157336", c.getString(0))
                assertEquals("星际穿越", c.getString(1))
            }
            // Verify new v5 tables accept rows immediately after migration
            mdb.execSQL(
                "INSERT INTO metadata_plugin_lookup_cache (pluginId, fileFingerprint, expiresAtMs, failureCount) " +
                    "VALUES ('com.example.douban', 'local|v:401|100|1000||MOVIE|interstellar|2014', 1730086400000, 0)",
            )
            mdb.query("SELECT pluginId, failureCount FROM metadata_plugin_lookup_cache").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("com.example.douban", c.getString(0))
                assertEquals(0, c.getInt(1))
            }
            mdb.execSQL(
                "INSERT INTO metadata_plugin_backoff (pluginId, consecutiveFailures, backoffLevel, backoffUntilMs) " +
                    "VALUES ('com.example.douban', 0, 1, 1730000600000)",
            )
            mdb.query("SELECT pluginId, backoffLevel, backoffUntilMs FROM metadata_plugin_backoff").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("com.example.douban", c.getString(0))
                assertEquals(1, c.getInt(1))
                assertEquals(1730000600000L, c.getLong(2))
            }
        }
    }

    @Test
    fun roomMigrationTestHelperFullChainV1ToV5PreservesData() {
        val dbName = migrationDbPath("wall-migration-1-5-test.db")
        val helper = MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            WallDatabase::class.java,
        )

        helper.createDatabase(dbName, 1).apply {
            execSQL(
                "INSERT INTO watch_progress (sourceId, itemId, title, positionMs, durationMs, updatedAt) " +
                    "VALUES ('webdav', '/movies/arrival.mkv', '降临', 120000, 6960000, 1700000000000)",
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(
            dbName,
            5,
            true,
            WallDatabase.MIGRATION_1_2,
            WallDatabase.MIGRATION_2_3,
            WallDatabase.MIGRATION_3_4,
            WallDatabase.MIGRATION_4_5,
        )
        migrated.use { mdb ->
            mdb.query("SELECT title, positionMs FROM watch_progress").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("降临", c.getString(0))
                assertEquals(120000L, c.getLong(1))
            }
            mdb.execSQL(
                "INSERT INTO metadata_plugin_backoff (pluginId, consecutiveFailures, backoffLevel, backoffUntilMs) " +
                    "VALUES ('p.chain', 2, 0, 0)",
            )
            mdb.query("SELECT pluginId, consecutiveFailures FROM metadata_plugin_backoff").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("p.chain", c.getString(0))
                assertEquals(2, c.getInt(1))
            }
        }
    }

    @Test
    fun roomMigrationTestHelperV6ToV7BackfillsGenresPreservesPrivacyAndSupportsCascade(): Unit = runBlocking {
        val dbName = migrationDbPath("wall-migration-6-7-test.db")
        val helper = MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            WallDatabase::class.java,
        )

        helper.createDatabase(dbName, 6).apply {
            execSQL("PRAGMA foreign_keys = ON")
            execSQL(
                "INSERT INTO watch_progress (sourceId, itemId, title, positionMs, durationMs, updatedAt, parentId) " +
                    "VALUES ('local', 'v:sintel', 'Sintel', 120000, 888000, 1730000000000, NULL)",
            )
            execSQL(
                "INSERT INTO plugin_packages (pluginId, name, version, author, description, manifestJson, packagePath, " +
                    "sourceUrl, repoUrl, sourceOrigin, sha256, enabled, needsPermissionReconfirm, approvedPermissionsJson, " +
                    "installedAt, updatedAt) VALUES " +
                    "('dev.dreama.jellyfin','Jellyfin','1.0.0','Dreama','','{}','/tmp/jf.d3plugin',NULL,NULL,'BUILTIN','abc',1,0,'{}',1700000000000,1700000000000)",
            )
            execSQL(
                "INSERT INTO plugin_instances VALUES " +
                    "('jf-1','dev.dreama.jellyfin','NAS','cipher',1,'AUTHENTICATED',NULL,1700000005000,1700000006000)",
            )
            execSQL("INSERT INTO source_privacy (sourceId, hidden, locked, updatedAtMs) VALUES ('smb:locked', 0, 1, 100)")
            execSQL(
                "INSERT INTO privacy_pin (id, algorithm, iterations, salt, hash, failedAttempts, cooldownUntilMs, cooldownMs, updatedAtMs) " +
                    "VALUES (1, 'PBKDF2WithHmacSHA256', 10000, 'AQID', 'BAUG', 0, 0, 0, 100)",
            )
            execSQL("INSERT INTO privacy_reset_pending (sourceId) VALUES ('plugin:gone')")

            // 1. Clean JSON array (visible source)
            execSQL(
                "INSERT INTO titles VALUES ('tmdb:movie:sintel','MOVIE','45745','tt1727587','Sintel','Sintel',2010," +
                    "'A lonely young woman searches for a baby dragon.',7.5,820,15,'[\"Fantasy\",\"Adventure\"]'," +
                    "NULL,NULL,NULL,NULL,'en','TMDB',1000,1000,1000)",
            )
            // 2. Dirty JSON array: whitespace, duplicate, numbers, boolean, null, nested object, blank strings
            execSQL(
                "INSERT INTO titles VALUES ('tmdb:movie:tears','MOVIE','130198','tt2285752','Tears of Steel','Tears of Steel',2012," +
                    "'Scientists in Amsterdam attempt to save the world.',6.8,450,12," +
                    "'[\" Sci-Fi \", 123, true, null, {\"bad\":1}, \"\", \"   \", \"Sci-Fi\", \"Action\"]'," +
                    "NULL,NULL,NULL,NULL,'en','TMDB',1000,1000,2000)",
            )
            // 3. Empty array (excluded source only)
            execSQL(
                "INSERT INTO titles VALUES ('tmdb:movie:bunny','MOVIE','10378','tt1254207','Big Buck Bunny','Big Buck Bunny',2008," +
                    "'A large rabbit deals with three rodents.',6.9,900,10,'[\"Comedy\"]'," +
                    "NULL,NULL,NULL,NULL,'en','TMDB',1000,1000,3000)",
            )
            // 4. Malformed JSON string & JSON object (must skip safely without throwing)
            execSQL(
                "INSERT INTO titles VALUES ('tmdb:movie:malformed','MOVIE',NULL,NULL,'Charge','Charge',2022," +
                    "'Action short film.',7.2,120,4,'[broken-json'," +
                    "NULL,NULL,NULL,NULL,'en','NFO',1000,1000,4000)",
            )
            execSQL(
                "INSERT INTO titles VALUES ('tmdb:movie:object','MOVIE',NULL,NULL,'Spring','Spring',2019," +
                    "'A shepherd girl and her dog.',7.6,310,8,'{\"genre\":\"Fantasy\"}'," +
                    "NULL,NULL,NULL,NULL,'en','NFO',1000,1000,5000)",
            )
            execSQL(
                "INSERT INTO library_files (sourceId, itemId, folderPath, fileName, sizeBytes, modifiedAt, etag, " +
                    "durationMs, height, hdr, codec, parsedTitle, parsedAltTitle, parsedYear, guessKind, edition, part, " +
                    "titleKey, season, episode, episodeEnd, matchState, matchSource, confidence, locked, firstSeenAt, lastSeenAt, missingSince) VALUES " +
                    "('local','f:sintel','/movies','Sintel.mkv',1000,1000,NULL,888000,1080,NULL,NULL,'Sintel',NULL,2010,'MOVIE',NULL,NULL,'tmdb:movie:sintel',NULL,NULL,NULL,'MATCHED','TMDB',1.0,0,1000,1000,NULL)," +
                    "('local','f:tears','/movies','Tears.mkv',1000,1000,NULL,720000,2160,NULL,NULL,'Tears of Steel',NULL,2012,'MOVIE',NULL,NULL,'tmdb:movie:tears',NULL,NULL,NULL,'MATCHED','TMDB',1.0,0,1000,1000,NULL)," +
                    "('smb:locked','f:bunny','/private','Bunny.mkv',1000,1000,NULL,600000,1080,NULL,NULL,'Big Buck Bunny',NULL,2008,'MOVIE',NULL,NULL,'tmdb:movie:bunny',NULL,NULL,NULL,'MATCHED','TMDB',1.0,0,1000,1000,NULL)",
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 7, true, WallDatabase.MIGRATION_6_7)
        migrated.use { mdb ->
            mdb.query("SELECT title, positionMs FROM watch_progress WHERE itemId = 'v:sintel'").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("Sintel", c.getString(0))
                assertEquals(120000L, c.getLong(1))
            }
            mdb.query("SELECT displayName FROM plugin_instances WHERE instanceId = 'jf-1'").use { c ->
                assertEquals(1, c.count)
            }
            mdb.query("SELECT COUNT(*) FROM privacy_pin").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
            mdb.query("SELECT sourceId FROM privacy_reset_pending").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("plugin:gone", c.getString(0))
            }
            val backfilled = LinkedHashMap<String, MutableList<String>>()
            mdb.query("SELECT titleKey, genre FROM title_genres ORDER BY titleKey ASC, genre ASC").use { c ->
                while (c.moveToNext()) {
                    backfilled.getOrPut(c.getString(0)) { mutableListOf() }.add(c.getString(1))
                }
            }
            assertEquals(
                mapOf(
                    "tmdb:movie:bunny" to listOf("Comedy"),
                    "tmdb:movie:sintel" to listOf("Adventure", "Fantasy"),
                    "tmdb:movie:tears" to listOf("Action", "Sci-Fi"),
                ),
                backfilled,
            )
        }

        // Reopen through the production Room builder + PRIVACY_ON_OPEN callback
        val roomDb = Room.databaseBuilder(app, WallDatabase::class.java, dbName)
            .addMigrations(
                WallDatabase.MIGRATION_1_2,
                WallDatabase.MIGRATION_2_3,
                WallDatabase.MIGRATION_3_4,
                WallDatabase.MIGRATION_4_5,
                WallDatabase.MIGRATION_5_6,
                WallDatabase.MIGRATION_6_7,
            )
            .addCallback(WallDatabase.PRIVACY_ON_OPEN)
            .allowMainThreadQueries()
            .build()
        try {
            val titleDao = roomDb.titles()
            assertEquals(listOf("Adventure", "Fantasy"), titleDao.listGenres("tmdb:movie:sintel"))
            assertEquals(listOf("Action", "Sci-Fi"), titleDao.listGenres("tmdb:movie:tears"))
            assertTrue(titleDao.listGenres("tmdb:movie:malformed").isEmpty())
            assertTrue(titleDao.listGenres("tmdb:movie:object").isEmpty())

            // Excluded locked source must be hidden at startup in BOTH rows and counts
            val engine = LibraryQueryEngine(roomDb)
            val rows = engine.loadFilteredTitlesPage(TitleKind.MOVIE, LibraryFilterSpec(), limit = 20, offset = 0)
            val count = engine.observeFilteredTitlesCount(TitleKind.MOVIE, LibraryFilterSpec()).first()
            assertEquals(2, count)
            assertEquals(setOf("tmdb:movie:sintel", "tmdb:movie:tears"), rows.map { it.titleKey }.toSet())
            val genres = engine.loadAvailableGenres(TitleKind.MOVIE, LibraryFilterSpec()).map { it.value }.toSet()
            assertFalse("Comedy from excluded source must not leak into genre facets", "Comedy" in genres)

            // Synchronized upsert & cascade delete
            val sintel = titleDao.get("tmdb:movie:sintel")!!
            titleDao.upsert(sintel.copy(genres = """["Animation","Short"]"""))
            assertEquals(listOf("Animation", "Short"), titleDao.listGenres("tmdb:movie:sintel"))

            titleDao.deleteTitle("tmdb:movie:bunny")
            assertNull(titleDao.get("tmdb:movie:bunny"))
            assertTrue(titleDao.listGenres("tmdb:movie:bunny").isEmpty())
        } finally {
            roomDb.close()
            java.io.File(dbName).delete()
        }
    }

    @Test
    fun roomMigrationTestHelperV5ToV6ToV7AndFullChainV1ToV7PreserveData(): Unit = runBlocking {
        // Chain 5 -> 6 (privacy) -> 7 (genres)
        val db57 = migrationDbPath("wall-migration-5-6-7-test.db")
        val helper = MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            WallDatabase::class.java,
        )
        helper.createDatabase(db57, 5).apply {
            execSQL(
                "INSERT INTO watch_progress (sourceId, itemId, title, positionMs, durationMs, updatedAt, parentId) " +
                    "VALUES ('local', '/movies/spring.mkv', 'Spring', 60000, 480000, 1730000000000, NULL)",
            )
            execSQL(
                "INSERT INTO titles VALUES ('tmdb:movie:spring','MOVIE','591955',NULL,'Spring','Spring',2019," +
                    "NULL,7.6,310,8,'[\"Animation\",\"Fantasy\"]',NULL,NULL,NULL,NULL,'en','TMDB',1000,1000,1000)",
            )
            close()
        }
        helper.runMigrationsAndValidate(
            db57,
            7,
            true,
            WallDatabase.MIGRATION_5_6,
            WallDatabase.MIGRATION_6_7,
        ).use { mdb ->
            mdb.query("SELECT genre FROM title_genres WHERE titleKey = 'tmdb:movie:spring' ORDER BY genre ASC").use { c ->
                val genres = mutableListOf<String>()
                while (c.moveToNext()) genres += c.getString(0)
                assertEquals(listOf("Animation", "Fantasy"), genres)
            }
            mdb.query("SELECT COUNT(*) FROM source_privacy").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0, c.getInt(0))
            }
        }
        java.io.File(db57).delete()

        // Full chain 1 -> 2 -> 3 -> 4 -> 5 -> 6 -> 7
        val db17 = migrationDbPath("wall-migration-1-7-test.db")
        helper.createDatabase(db17, 1).apply {
            execSQL(
                "INSERT INTO watch_progress (sourceId, itemId, title, positionMs, durationMs, updatedAt) " +
                    "VALUES ('local', '/movies/cosmos.mkv', 'Cosmos Laundromat', 150000, 726000, 1700000000000)",
            )
            close()
        }
        helper.runMigrationsAndValidate(
            db17,
            7,
            true,
            WallDatabase.MIGRATION_1_2,
            WallDatabase.MIGRATION_2_3,
            WallDatabase.MIGRATION_3_4,
            WallDatabase.MIGRATION_4_5,
            WallDatabase.MIGRATION_5_6,
            WallDatabase.MIGRATION_6_7,
        ).use { mdb ->
            mdb.query("SELECT title, positionMs FROM watch_progress").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("Cosmos Laundromat", c.getString(0))
                assertEquals(150000L, c.getLong(1))
            }
        }
        java.io.File(db17).delete()
    }

    @Test
    fun libraryDaosHandleActiveViewsTitlePrefsMergeOrphanCleanupAndHomeRows() = runBlocking {
        val fileDao = db.libraryFiles()
        val titleDao = db.titles()
        val prefsDao = db.titlePrefs()
        val rowDao = db.homeRows()
        val sourceDao = db.librarySources()

        val movieKey = TitleKeys.tmdbMovie("842675")
        val seriesKey = TitleKeys.tmdbTv("200100")

        titleDao.upsertAll(
            listOf(
                TitleEntity(
                    titleKey = movieKey,
                    kind = TitleKind.MOVIE.name,
                    tmdbId = "842675",
                    imdbId = "tt13539646",
                    title = "流浪地球2",
                    originalTitle = "流浪地球2",
                    year = 2023,
                    overview = "地球危机",
                    rating = 8.1f,
                    voteCount = 1200,
                    runtimeMin = 173,
                    genres = """["科幻","冒险"]""",
                    posterUrl = "/poster.jpg",
                    backdropUrl = "/backdrop.jpg",
                    language = "zh-CN",
                    provider = "TMDB",
                    fetchedAt = 1_000L,
                    addedAt = 1_000L,
                    lastAddedAt = 2_000L,
                ),
                TitleEntity(
                    titleKey = seriesKey,
                    kind = TitleKind.SERIES.name,
                    tmdbId = "200100",
                    title = "潮汐表",
                    year = 2024,
                    status = "Returning Series",
                    seasonCount = 2,
                    language = "zh-CN",
                    provider = "TMDB",
                    fetchedAt = 1_000L,
                    addedAt = 1_500L,
                    lastAddedAt = 3_000L,
                ),
            ),
        )
        titleDao.upsertSeasons(
            listOf(TitleSeasonEntity(seriesKey, 1, "第 1 季", "/s1.jpg", 10)),
        )
        titleDao.upsertEpisodes(
            listOf(
                TitleEpisodeEntity(seriesKey, 1, 1, "起风", "第一集简介", "/e1.jpg", "2024-01-01", 45),
                TitleEpisodeEntity(seriesKey, 1, 2, "退潮", "第二集简介", "/e2.jpg", "2024-01-08", 46),
            ),
        )
        titleDao.replacePeople(
            movieKey,
            listOf(
                TitlePersonEntity(movieKey, 0, "吴京", role = "刘培强", job = null, profileUrl = "/p1.jpg", personId = "10"),
                TitlePersonEntity(movieKey, 1, "郭帆", role = null, job = "Director", profileUrl = "/p2.jpg", personId = "11"),
            ),
        )

        // Two versions of the same movie across two sources + one episode + one OTHER + one user-locked OTHER + one PENDING
        fileDao.upsertAll(
            listOf(
                sampleFile("webdav", "/m/we2-4k.mkv", titleKey = movieKey, height = 2160, matchState = MatchState.MATCHED),
                sampleFile("local", "v:10", titleKey = movieKey, height = 1080, matchState = MatchState.MATCHED),
                sampleFile("webdav", "/tv/s1e1.mkv", titleKey = seriesKey, guessKind = GuessKind.EPISODE, season = 1, episode = 1, matchState = MatchState.MATCHED),
                sampleFile("local", "v:20", titleKey = null, guessKind = GuessKind.OTHER, matchState = MatchState.OTHER, locked = false, matchSource = MatchSource.NONE),
                sampleFile("local", "v:21", titleKey = null, guessKind = GuessKind.OTHER, matchState = MatchState.OTHER, locked = true, matchSource = MatchSource.USER),
                sampleFile("webdav", "/m/pending.mkv", titleKey = null, guessKind = GuessKind.MOVIE, matchState = MatchState.PENDING, matchSource = MatchSource.NONE),
            ),
        )

        // Active views deduplicate multi-version movie to 1 title row
        assertEquals(listOf(movieKey), titleDao.observeActiveByKind(TitleKind.MOVIE.name).first().map { it.titleKey })
        assertEquals(listOf(seriesKey), titleDao.observeActiveByKind(TitleKind.SERIES.name).first().map { it.titleKey })
        assertEquals(listOf(seriesKey, movieKey), titleDao.observeRecentActive(10).first().map { it.titleKey })
        assertEquals(listOf(2160, 1080), fileDao.observeActiveByTitleKey(movieKey).first().map { it.height })
        assertEquals(2, titleDao.listPeople(movieKey).size)
        assertEquals(2, titleDao.listEpisodes(seriesKey).size)
        assertEquals(1, titleDao.listSeasons(seriesKey).size)

        // Other videos = titleKey IS NULL && missingSince IS NULL (includes both auto OTHER, user OTHER, pending)
        assertEquals(3, fileDao.observeOtherVideos().first().size)
        // Unmatched for settings excludes user-marked "不是影视" (locked=1 && matchSource=USER && matchState=OTHER)
        assertEquals(listOf("v:20"), fileDao.observeUnmatchedForSettings().first().map { it.itemId })
        assertEquals(1, fileDao.observePendingCount().first())

        val stats = fileDao.observeStats().first()
        assertEquals(6, stats.total)
        assertEquals(3, stats.matched)
        assertEquals(1, stats.unmatched)
        assertEquals(1, stats.pending)

        // title_prefs merge when old unmatched key upgrades to TMDB key
        val oldKey = TitleKeys.unmatchedMovie("local", "v:10")
        prefsDao.upsert(
            TitlePrefsEntity(
                titleKey = oldKey,
                favoriteAt = 5_000L,
                preferredFile = "local/v:10",
                preferredSourceId = "local",
                upNextDismissedAt = 4_000L,
            ),
        )
        prefsDao.upsert(
            TitlePrefsEntity(
                titleKey = movieKey,
                favoriteAt = null,
                preferredFile = "webdav//m/we2-4k.mkv",
                preferredSourceId = null,
                upNextDismissedAt = null,
            ),
        )
        prefsDao.mergeOnTitleKeyChange(oldKey, movieKey)
        assertNull("Old key row must be deleted after merge", prefsDao.get(oldKey))
        val merged = prefsDao.get(movieKey)!!
        assertEquals("Favorite preserved from old key", 5_000L, merged.favoriteAt)
        assertEquals("Existing preferredFile on new key takes precedence", "webdav//m/we2-4k.mkv", merged.preferredFile)
        assertEquals("Fallback preferredSourceId inherited when new key had null", "local", merged.preferredSourceId)
        assertEquals("Dismissal timestamp preserved", 4_000L, merged.upNextDismissedAt)

        // Favorites query returns active favorited movie
        assertEquals(listOf(movieKey), titleDao.observeFavoritesActive(10).first().map { it.titleKey })

        // Mark all movie files missing -> movie disappears from active views, but titles & title_prefs stay
        fileDao.markMissing("webdav", "/m/we2-4k.mkv", 10_000L)
        fileDao.markMissing("local", "v:10", 10_000L)
        assertTrue(titleDao.observeActiveByKind(TitleKind.MOVIE.name).first().isEmpty())
        assertTrue(titleDao.observeFavoritesActive(10).first().isEmpty())
        assertNotNull(titleDao.get(movieKey))
        assertNotNull(prefsDao.get(movieKey))

        // Delete missing files older than 90 days -> then purge orphan titles older than cutoff -> title_prefs still preserved!
        assertEquals(2, fileDao.deleteMissingOlderThan(20_000L))
        assertEquals(1, titleDao.deleteOrphanTitlesOlderThan(5_000L))
        assertNull(titleDao.get(movieKey))
        assertTrue(titleDao.listPeople(movieKey).isEmpty())
        assertNotNull("title_prefs must survive orphan title cleanup", prefsDao.get(movieKey))
        assertNotNull("Referenced series title must not be deleted", titleDao.get(seriesKey))

        // Active file slim projection honors limit (4 active remain after deleting 2 missing movie files)
        val activeSummaries = fileDao.observeAllActive(limit = 2).first()
        assertEquals(2, activeSummaries.size)
        assertEquals(4, fileDao.observeAllActive().first().size)

        // Home rows: defaults + source shelves + exact prefix deletion (even with underscore in sourceId!)
        rowDao.replaceAll(
            HomeRowIds.defaultBuiltInRows() + listOf(
                HomeRowEntity(HomeRowIds.sourceShelf("src_a", "recent"), 6, true),
                HomeRowEntity(HomeRowIds.sourceShelf("srcXa", "recent"), 7, true),
            ),
        )
        assertEquals(8, rowDao.listAll().size)
        // Deleting prefix `src:src_a:` must NOT match `src:srcXa:` (SQL LIKE `_` trap!)
        assertEquals(1, rowDao.deleteByPrefix(HomeRowIds.sourcePrefix("src_a")))
        val remainingIds = rowDao.listAll().map { it.rowId }
        assertTrue(HomeRowIds.sourceShelf("srcXa", "recent") in remainingIds)
        assertEquals(7, remainingIds.size)

        // LibrarySourceDao CRUD
        sourceDao.upsert(
            LibrarySourceEntity(
                sourceId = "webdav",
                firstScanDoneAt = 10_000L,
                lastSuccessAt = 12_000L,
                lastAttemptAt = 12_000L,
                lastError = null,
            ),
        )
        val loadedSrc = sourceDao.get("webdav")!!
        assertEquals(10_000L, loadedSrc.firstScanDoneAt)
        assertEquals(12_000L, loadedSrc.lastSuccessAt)
        assertNull(loadedSrc.lastError)
        assertEquals(1, sourceDao.observeAll().first().size)
        sourceDao.delete("webdav")
        assertNull(sourceDao.get("webdav"))

        // LibraryFolderDao CRUD
        val folderDao = db.libraryFolders()
        folderDao.upsert(LibraryFolderEntity("webdav", "/Movies", sidecarDigest = "abc", emptySince = null))
        folderDao.upsert(LibraryFolderEntity("webdav", "/Show", sidecarDigest = "def", emptySince = 99_000L))
        assertEquals("abc", folderDao.get("webdav", "/Movies")?.sidecarDigest)
        assertEquals(99_000L, folderDao.get("webdav", "/Show")?.emptySince)
        assertEquals(2, folderDao.listBySource("webdav").size)
        folderDao.delete("webdav", "/Movies")
        assertNull(folderDao.get("webdav", "/Movies"))
        folderDao.deleteBySource("webdav")
        assertTrue(folderDao.listBySource("webdav").isEmpty())
    }

    private fun sampleFile(
        sourceId: String,
        itemId: String,
        titleKey: String?,
        guessKind: GuessKind = GuessKind.MOVIE,
        height: Int? = 1080,
        season: Int? = null,
        episode: Int? = null,
        matchState: MatchState = MatchState.MATCHED,
        matchSource: MatchSource = MatchSource.TMDB,
        locked: Boolean = false,
    ): LibraryFileEntity = LibraryFileEntity(
        sourceId = sourceId,
        itemId = itemId,
        folderPath = "/root",
        fileName = itemId.substringAfterLast('/'),
        sizeBytes = 1_000_000L,
        modifiedAt = 1_000L,
        height = height,
        parsedTitle = "Test",
        guessKind = guessKind.name,
        titleKey = titleKey,
        season = season,
        episode = episode,
        matchState = matchState.name,
        matchSource = matchSource.name,
        confidence = if (matchState == MatchState.MATCHED) 1.0f else 0.0f,
        locked = locked,
        firstSeenAt = 1_000L,
        lastSeenAt = 1_000L,
    )
}
