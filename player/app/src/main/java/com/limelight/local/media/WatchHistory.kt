package com.limelight.local.media

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.limelight.LimeLog
import com.limelight.local.library.HomeRowDao
import com.limelight.local.library.HomeRowEntity
import com.limelight.local.library.LibraryFileDao
import com.limelight.local.library.LibraryFileEntity
import com.limelight.local.library.LibraryFolderDao
import com.limelight.local.library.LibraryFolderEntity
import com.limelight.local.library.LibrarySourceDao
import com.limelight.local.library.LibrarySourceEntity
import com.limelight.local.library.MetadataPluginBackoffEntity
import com.limelight.local.library.MetadataPluginCacheDao
import com.limelight.local.library.MetadataPluginLookupCacheEntity
import com.limelight.local.library.TitleDao
import com.limelight.local.library.TitleEntity
import com.limelight.local.library.TitleEpisodeEntity
import com.limelight.local.library.TitleGenreEntity
import com.limelight.local.library.TitlePersonEntity
import com.limelight.local.library.TitlePrefsDao
import com.limelight.local.library.TitlePrefsEntity
import com.limelight.local.library.TitleSeasonEntity
import com.limelight.local.library.WALL_DATABASE_MIGRATION_3_4
import com.limelight.local.library.WALL_DATABASE_MIGRATION_4_5
import com.limelight.local.library.WALL_DATABASE_MIGRATION_6_7
import com.limelight.local.plugin.InstalledPluginEntity
import com.limelight.local.plugin.PluginInstanceDao
import com.limelight.local.plugin.PluginInstanceEntity
import com.limelight.local.plugin.PluginPackageDao
import com.limelight.local.plugin.PluginRepoDao
import com.limelight.local.plugin.PluginRepoEntity
import com.limelight.local.plugin.WALL_DATABASE_MIGRATION_1_2
import com.limelight.local.privacy.PRIVACY_EXCLUDED_SOURCES_SQL
import com.limelight.local.privacy.PrivacyDao
import com.limelight.local.privacy.PrivacyExcludedSourceEntity
import com.limelight.local.privacy.PrivacyPinEntity
import com.limelight.local.privacy.PrivacyResetPendingEntity
import com.limelight.local.privacy.SourcePrivacyEntity
import com.limelight.local.privacy.WALL_DATABASE_MIGRATION_5_6
import com.limelight.local.privacy.rebuildPrivacyExcludedOnOpen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Where each item was left, keyed by the source and the source's own item id,
 * so "continue watching" can mix every source and outlives any one of them.
 * The title is kept only so a row can still be drawn while its source is away.
 */
@Entity(tableName = "watch_progress", primaryKeys = ["sourceId", "itemId"])
data class WatchProgress(
    val sourceId: String,
    val itemId: String,
    val title: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val parentId: String? = null,
) {
    /** Far enough in to be worth resuming, and not so far that it is done. */
    val resumable: Boolean
        get() = positionMs >= MIN_RESUME_MS && durationMs > 0 &&
            durationMs - positionMs >= maxOf(MIN_LEFT_MS, durationMs / 20)

    val remainingMs: Long get() = (durationMs - positionMs).coerceAtLeast(0)

    companion object {
        const val MIN_RESUME_MS = 30_000L
        const val MIN_LEFT_MS = 60_000L
    }
}

@Dao
interface WatchProgressDao {
    // The aggregated lists (继续观看, 接下来看, search's recently watched) leave out sources that
    // are hidden or locked right now (`privacy_excluded_sources`)
    @Query(
        "SELECT * FROM watch_progress WHERE sourceId NOT IN " + PRIVACY_EXCLUDED_SOURCES_SQL +
            " ORDER BY updatedAt DESC LIMIT :limit",
    )
    fun recent(limit: Int): Flow<List<WatchProgress>>

    @Query(
        "SELECT * FROM watch_progress WHERE sourceId NOT IN " + PRIVACY_EXCLUDED_SOURCES_SQL +
            " ORDER BY updatedAt DESC LIMIT :limit",
    )
    suspend fun listRecent(limit: Int): List<WatchProgress>

    @Query(
        "SELECT CAST(COUNT(*) AS TEXT) || '|' || COALESCE(MAX(updatedAt), 0) || '|' || " +
            "COALESCE(SUM(positionMs), 0) || '|' || COALESCE(SUM(durationMs), 0) FROM watch_progress",
    )
    fun observeRevisionSignal(): Flow<String>

    @Query("SELECT * FROM watch_progress WHERE sourceId = :sourceId AND itemId = :itemId")
    suspend fun get(sourceId: String, itemId: String): WatchProgress?

    @Query("SELECT * FROM watch_progress WHERE sourceId = :sourceId AND itemId = :itemId")
    fun observe(sourceId: String, itemId: String): Flow<WatchProgress?>

    @Query(
        "SELECT wp.* FROM watch_progress wp " +
            "INNER JOIN library_files lf ON lf.sourceId = wp.sourceId AND lf.itemId = wp.itemId " +
            "WHERE lf.titleKey = :titleKey AND lf.missingSince IS NULL " +
            "AND wp.sourceId NOT IN " + PRIVACY_EXCLUDED_SOURCES_SQL + " " +
            "ORDER BY wp.updatedAt DESC",
    )
    fun observeForTitle(titleKey: String): Flow<List<WatchProgress>>

    @Query(
        "SELECT wp.* FROM watch_progress wp " +
            "INNER JOIN library_files lf ON lf.sourceId = wp.sourceId AND lf.itemId = wp.itemId " +
            "WHERE lf.titleKey IS NULL AND lf.missingSince IS NULL " +
            "AND wp.sourceId NOT IN " + PRIVACY_EXCLUDED_SOURCES_SQL + " " +
            "ORDER BY wp.updatedAt DESC LIMIT :limit",
    )
    fun observeForOtherVideos(limit: Int = 500): Flow<List<WatchProgress>>

    @Upsert
    suspend fun upsertRow(progress: WatchProgress)

    /**
     * Atomically upserts [progress] while preserving any previously stored non-null `parentId`
     * when the incoming write carries a null/blank `parentId` (COALESCE semantics inside a Room
     * transaction, compatible with all `minSdk 23+` SQLite versions).
     */
    @Transaction
    suspend fun upsert(progress: WatchProgress) {
        val cleanNew = progress.parentId?.trim()?.takeIf { it.isNotEmpty() }
        val effectiveParentId = cleanNew ?: get(progress.sourceId, progress.itemId)?.parentId
        upsertRow(progress.copy(parentId = effectiveParentId))
    }

    @Query("DELETE FROM watch_progress WHERE sourceId = :sourceId AND itemId = :itemId")
    suspend fun delete(sourceId: String, itemId: String)

    /** Every row of one source (忘记密码 wipes a protected source's history). */
    @Query("DELETE FROM watch_progress WHERE sourceId = :sourceId")
    suspend fun deleteBySource(sourceId: String)
}

@Database(
    entities = [
        WatchProgress::class,
        InstalledPluginEntity::class,
        PluginInstanceEntity::class,
        PluginRepoEntity::class,
        LibraryFileEntity::class,
        TitleEntity::class,
        TitleGenreEntity::class,
        TitleSeasonEntity::class,
        TitleEpisodeEntity::class,
        TitlePersonEntity::class,
        TitlePrefsEntity::class,
        HomeRowEntity::class,
        LibrarySourceEntity::class,
        LibraryFolderEntity::class,
        MetadataPluginLookupCacheEntity::class,
        MetadataPluginBackoffEntity::class,
        SourcePrivacyEntity::class,
        PrivacyPinEntity::class,
        PrivacyExcludedSourceEntity::class,
        PrivacyResetPendingEntity::class,
    ],
    version = 7,
    exportSchema = true,
)
abstract class WallDatabase : RoomDatabase() {
    abstract fun progress(): WatchProgressDao
    abstract fun pluginPackages(): PluginPackageDao
    abstract fun pluginInstances(): PluginInstanceDao
    abstract fun pluginRepos(): PluginRepoDao
    abstract fun libraryFiles(): LibraryFileDao
    abstract fun titles(): TitleDao
    abstract fun titlePrefs(): TitlePrefsDao
    abstract fun homeRows(): HomeRowDao
    abstract fun librarySources(): LibrarySourceDao
    abstract fun libraryFolders(): LibraryFolderDao
    abstract fun metadataPluginCache(): MetadataPluginCacheDao
    abstract fun privacy(): PrivacyDao

    companion object {
        val MIGRATION_1_2 = WALL_DATABASE_MIGRATION_1_2

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `watch_progress` ADD COLUMN `parentId` TEXT")
            }
        }

        val MIGRATION_3_4 = WALL_DATABASE_MIGRATION_3_4
        val MIGRATION_4_5 = WALL_DATABASE_MIGRATION_4_5
        val MIGRATION_5_6 = WALL_DATABASE_MIGRATION_5_6
        val MIGRATION_6_7 = WALL_DATABASE_MIGRATION_6_7

        /** Rebuilds the excluded-source table as the database opens (the session starts locked). */
        val PRIVACY_ON_OPEN: RoomDatabase.Callback = object : RoomDatabase.Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) = rebuildPrivacyExcludedOnOpen(db)
        }

        @Volatile
        private var instance: WallDatabase? = null

        fun get(context: Context): WallDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, WallDatabase::class.java, "wall.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                .addCallback(PRIVACY_ON_OPEN)
                .build().also { instance = it }
        }
    }
}

/**
 * The player's way in: LocalPlayerXR is Java and calls this from the main
 * thread as it pauses or leaves, so the write is pushed off it here.
 */
object WatchHistory {
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @JvmStatic
    @JvmOverloads
    fun save(
        context: Context,
        sourceId: String,
        itemId: String,
        title: String?,
        positionMs: Long,
        durationMs: Long,
        parentId: String? = null,
        videoHeight: Int = 0,
    ) {
        if (durationMs <= 0) {
            return
        }
        val app = context.applicationContext
        val cleanParentId = parentId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanHeight = videoHeight.takeIf { it > 0 }
        io.launch {
            try {
                val db = WallDatabase.get(app)
                db.progress().upsert(
                    WatchProgress(
                        sourceId = sourceId,
                        itemId = itemId,
                        title = title ?: itemId,
                        positionMs = positionMs,
                        durationMs = durationMs,
                        updatedAt = System.currentTimeMillis(),
                        parentId = cleanParentId,
                    ),
                )
                db.libraryFiles().updatePlaybackFacts(
                    sourceId = sourceId,
                    itemId = itemId,
                    durationMs = durationMs,
                    height = cleanHeight,
                )
            } catch (e: Exception) {
                LimeLog.warning("depth3d: saving progress for $sourceId/$itemId failed: $e")
            }
        }
    }
}
