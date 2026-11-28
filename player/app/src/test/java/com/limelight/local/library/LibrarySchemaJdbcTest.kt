package com.limelight.local.library

import androidx.sqlite.db.SupportSQLiteDatabase
import com.limelight.local.media.WallDatabase
import com.limelight.local.plugin.ManifestAndPermissionTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager

/**
 * Pure-JVM SQLite JDBC verification of [WallDatabase.MIGRATION_3_4] against exported
 * Room schemas `3.json` and `4.json` (kept outside Robolectric so `DriverManager` always
 * loads `sqlite-jdbc` on the standard JVM application classloader).
 */
class LibrarySchemaJdbcTest {

    @Test
    fun realSqliteJdbcMigration3To4MatchesExportedSchema4JsonExactly() {
        val repoRoot = ManifestAndPermissionTest.locateRepoRoot()
        val schemasDir = File(repoRoot, "player/app/schemas/com.limelight.local.media.WallDatabase")
        val json = Json { ignoreUnknownKeys = true }
        val v3Schema = json.parseToJsonElement(File(schemasDir, "3.json").readText()).jsonObject
        val v4Schema = json.parseToJsonElement(File(schemasDir, "4.json").readText()).jsonObject

        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            conn.createStatement().execute("PRAGMA foreign_keys = ON")
            val v3Entities = v3Schema["database"]!!.jsonObject["entities"]!!.jsonArray
            for (entityEl in v3Entities) {
                val e = entityEl.jsonObject
                val table = e["tableName"]!!.jsonPrimitive.content
                val sql = e["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table)
                conn.createStatement().execute(sql)
                e["indices"]?.jsonArray?.forEach { idxEl ->
                    val idxSql = idxEl.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table)
                    conn.createStatement().execute(idxSql)
                }
            }

            conn.createStatement().execute(
                "INSERT INTO watch_progress VALUES ('local','v:1','雾港',60000,7200000,1730000000000,NULL)",
            )
            conn.createStatement().execute(
                "INSERT INTO plugin_packages VALUES ('com.test.p','P','1.0.0','A','D','{}','/tmp',NULL,NULL,'local-file','abc',1,0,'{}',1,1)",
            )
            conn.createStatement().execute(
                "INSERT INTO plugin_instances VALUES ('inst-1','com.test.p','My P','enc',1,'NONE',NULL,1,1)",
            )
            conn.createStatement().execute(
                "INSERT INTO plugin_repositories VALUES ('https://repo.example/index.json','R',1,NULL)",
            )

            WallDatabase.MIGRATION_3_4.migrate(jdbcSupportDbProxy(conn))

            // Verify every pre-existing table preserved its rows
            conn.createStatement().executeQuery("SELECT title, positionMs FROM watch_progress WHERE itemId = 'v:1'").use { rs ->
                assertTrue(rs.next())
                assertEquals("雾港", rs.getString(1))
                assertEquals(60000L, rs.getLong(2))
            }
            conn.createStatement().executeQuery("SELECT COUNT(*) FROM plugin_packages").use { rs ->
                assertTrue(rs.next())
                assertEquals(1, rs.getInt(1))
            }
            conn.createStatement().executeQuery("SELECT COUNT(*) FROM plugin_instances").use { rs ->
                assertTrue(rs.next())
                assertEquals(1, rs.getInt(1))
            }
            conn.createStatement().executeQuery("SELECT COUNT(*) FROM plugin_repositories").use { rs ->
                assertTrue(rs.next())
                assertEquals(1, rs.getInt(1))
            }

            // Verify every table and column matches 4.json
            val v4Entities = v4Schema["database"]!!.jsonObject["entities"]!!.jsonArray
            assertEquals("Expected 4 legacy + 9 new tables = 13 entities", 13, v4Entities.size)
            for (entityEl in v4Entities) {
                val e = entityEl.jsonObject
                val table = e["tableName"]!!.jsonPrimitive.content
                val expectedCols = e["fields"]!!.jsonArray.associate { f ->
                    val fo = f.jsonObject
                    fo["columnName"]!!.jsonPrimitive.content to Pair(
                        fo["affinity"]!!.jsonPrimitive.content,
                        (fo["notNull"] as? JsonPrimitive)?.booleanOrNull ?: false,
                    )
                }
                val actualCols = LinkedHashMap<String, Pair<String, Boolean>>()
                conn.createStatement().executeQuery("PRAGMA table_info(`$table`)").use { rs ->
                    while (rs.next()) {
                        actualCols[rs.getString("name")] = Pair(rs.getString("type"), rs.getInt("notnull") == 1)
                    }
                }
                assertEquals("Columns mismatch for table $table", expectedCols, actualCols)

                val expectedIndices = e["indices"]?.jsonArray?.map { it.jsonObject["name"]!!.jsonPrimitive.content }?.toSet() ?: emptySet()
                val actualIndices = HashSet<String>()
                conn.createStatement().executeQuery("PRAGMA index_list(`$table`)").use { rs ->
                    while (rs.next()) {
                        val name = rs.getString("name")
                        if (!name.startsWith("sqlite_autoindex_")) {
                            actualIndices += name
                        }
                    }
                }
                assertEquals("Indices mismatch for table $table", expectedIndices, actualIndices)
            }
        }
    }

    @Test
    fun realSqliteJdbcMigration4To5MatchesExportedSchema5JsonExactly() {
        val repoRoot = ManifestAndPermissionTest.locateRepoRoot()
        val schemasDir = File(repoRoot, "player/app/schemas/com.limelight.local.media.WallDatabase")
        val json = Json { ignoreUnknownKeys = true }
        val v4Schema = json.parseToJsonElement(File(schemasDir, "4.json").readText()).jsonObject
        val v5Schema = json.parseToJsonElement(File(schemasDir, "5.json").readText()).jsonObject

        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            conn.createStatement().execute("PRAGMA foreign_keys = ON")
            val v4Entities = v4Schema["database"]!!.jsonObject["entities"]!!.jsonArray
            for (entityEl in v4Entities) {
                val e = entityEl.jsonObject
                val table = e["tableName"]!!.jsonPrimitive.content
                val sql = e["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table)
                conn.createStatement().execute(sql)
                e["indices"]?.jsonArray?.forEach { idxEl ->
                    val idxSql = idxEl.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table)
                    conn.createStatement().execute(idxSql)
                }
            }

            conn.createStatement().execute(
                "INSERT INTO watch_progress VALUES ('local','v:1','星际穿越',60000,7200000,1730000000000,NULL)",
            )
            conn.createStatement().execute(
                "INSERT INTO library_sources VALUES ('local',1730000000000,1730000000000,1730000000000,NULL)",
            )

            WallDatabase.MIGRATION_4_5.migrate(jdbcSupportDbProxy(conn))

            conn.createStatement().executeQuery("SELECT title, positionMs FROM watch_progress WHERE itemId = 'v:1'").use { rs ->
                assertTrue(rs.next())
                assertEquals("星际穿越", rs.getString(1))
                assertEquals(60000L, rs.getLong(2))
            }

            val v5Entities = v5Schema["database"]!!.jsonObject["entities"]!!.jsonArray
            assertEquals("Expected 13 v4 + 2 new cache tables = 15 entities", 15, v5Entities.size)
            for (entityEl in v5Entities) {
                val e = entityEl.jsonObject
                val table = e["tableName"]!!.jsonPrimitive.content
                val expectedCols = e["fields"]!!.jsonArray.associate { f ->
                    val fo = f.jsonObject
                    fo["columnName"]!!.jsonPrimitive.content to Pair(
                        fo["affinity"]!!.jsonPrimitive.content,
                        (fo["notNull"] as? JsonPrimitive)?.booleanOrNull ?: false,
                    )
                }
                val actualCols = LinkedHashMap<String, Pair<String, Boolean>>()
                conn.createStatement().executeQuery("PRAGMA table_info(`$table`)").use { rs ->
                    while (rs.next()) {
                        actualCols[rs.getString("name")] = Pair(rs.getString("type"), rs.getInt("notnull") == 1)
                    }
                }
                assertEquals("Columns mismatch for table $table", expectedCols, actualCols)

                val expectedIndices = e["indices"]?.jsonArray?.map { it.jsonObject["name"]!!.jsonPrimitive.content }?.toSet() ?: emptySet()
                val actualIndices = HashSet<String>()
                conn.createStatement().executeQuery("PRAGMA index_list(`$table`)").use { rs ->
                    while (rs.next()) {
                        val name = rs.getString("name")
                        if (!name.startsWith("sqlite_autoindex_")) {
                            actualIndices += name
                        }
                    }
                }
                assertEquals("Indices mismatch for table $table", expectedIndices, actualIndices)
            }
        }
    }

    private fun jdbcSupportDbProxy(conn: Connection): SupportSQLiteDatabase =
        Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.size == 1 && args[0] is String) {
                conn.createStatement().use { it.execute(args[0] as String) }
                null
            } else {
                throw UnsupportedOperationException("Unexpected SupportSQLiteDatabase call: ${method.name}")
            }
        } as SupportSQLiteDatabase
}
