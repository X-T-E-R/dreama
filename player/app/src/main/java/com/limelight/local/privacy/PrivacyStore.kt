package com.limelight.local.privacy

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Source privacy lives in `wall.db` next to the rest of the wall's state, so Android's backup
 * (which keeps the database and drops only shared preferences, see `backup_rules.xml`) carries
 * the switches and the PIN hash together. Plugin sources are keyed by their `plugin:<instance>`
 * id, which survives package updates; removing a source removes its row.
 */
@Entity(tableName = "source_privacy")
data class SourcePrivacyEntity(
    @PrimaryKey val sourceId: String,
    val hidden: Boolean,
    val locked: Boolean,
    val updatedAtMs: Long,
)

/**
 * The single 隐私密码 row (`id` = 1): a salted PBKDF2-HMAC-SHA256 key, never the PIN, and the
 * wrong-PIN counter with its cooldown so a restart does not reset either.
 */
@Entity(tableName = "privacy_pin")
class PrivacyPinEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    val algorithm: String,
    val iterations: Int,
    val salt: ByteArray,
    val hash: ByteArray,
    val failedAttempts: Int,
    val cooldownUntilMs: Long,
    val cooldownMs: Long,
    val updatedAtMs: Long,
) {
    val attemptState: PinAttemptState
        get() = PinAttemptState(failedAttempts, cooldownUntilMs, cooldownMs)

    companion object {
        const val SINGLETON_ID = 1
    }
}

/**
 * The source ids aggregated queries leave out right now: the hidden ones, plus the protected
 * ones while the session is locked. Derived, never edited by hand: [PrivacyController]
 * rewrites it on every change, and opening the database rebuilds it as "everything protected
 * is locked" before the first query runs (the session always starts locked).
 *
 * Library and history queries read it through [PRIVACY_EXCLUDED_SOURCES_SQL]; Room sees the
 * table in those queries, so their Flows emit again the moment it changes.
 */
@Entity(tableName = "privacy_excluded_sources")
data class PrivacyExcludedSourceEntity(@PrimaryKey val sourceId: String)

/**
 * The sources 忘记密码 still has to delete. Written in the same transaction that removes the PIN,
 * so there is never a moment without a PIN in which a protected source is not marked here;
 * emptied only once they are all gone. A reset cut short (the process killed, an error) leaves
 * rows here, and the next start carries it on (see [PrivacyController.load]).
 */
@Entity(tableName = "privacy_reset_pending")
data class PrivacyResetPendingEntity(@PrimaryKey val sourceId: String)

/** `x NOT IN` + this keeps a row only when its source is not excluded right now. */
const val PRIVACY_EXCLUDED_SOURCES_SQL = "(SELECT pes.sourceId FROM privacy_excluded_sources pes)"

@Dao
interface PrivacyDao {
    @Query("SELECT * FROM source_privacy")
    suspend fun listFlags(): List<SourcePrivacyEntity>

    @Upsert
    suspend fun upsertFlags(row: SourcePrivacyEntity)

    @Query("DELETE FROM source_privacy WHERE sourceId = :sourceId")
    suspend fun deleteFlags(sourceId: String)

    @Query("SELECT * FROM privacy_pin WHERE id = 1")
    suspend fun getPin(): PrivacyPinEntity?

    @Upsert
    suspend fun upsertPin(row: PrivacyPinEntity)

    @Query(
        "UPDATE privacy_pin SET failedAttempts = :failures, cooldownUntilMs = :cooldownUntilMs, " +
            "cooldownMs = :cooldownMs, updatedAtMs = :nowMs WHERE id = 1",
    )
    suspend fun updateAttempts(failures: Int, cooldownUntilMs: Long, cooldownMs: Long, nowMs: Long)

    @Query("DELETE FROM privacy_pin")
    suspend fun deletePin()

    @Query("SELECT sourceId FROM privacy_excluded_sources ORDER BY sourceId")
    suspend fun listExcluded(): List<String>

    @Query("DELETE FROM privacy_excluded_sources")
    suspend fun clearExcluded()

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertExcluded(rows: List<PrivacyExcludedSourceEntity>)

    @Transaction
    suspend fun replaceExcluded(sourceIds: Collection<String>) {
        clearExcluded()
        if (sourceIds.isNotEmpty()) insertExcluded(sourceIds.distinct().map(::PrivacyExcludedSourceEntity))
    }

    @Query("SELECT sourceId FROM privacy_reset_pending ORDER BY sourceId")
    suspend fun listResetPending(): List<String>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertResetPending(rows: List<PrivacyResetPendingEntity>)

    @Query("DELETE FROM privacy_reset_pending")
    suspend fun clearResetPending()

    /** 忘记密码 starts: the sources to delete are written down, and only then the PIN goes. */
    @Transaction
    suspend fun beginReset(sourceIds: Collection<String>) {
        if (sourceIds.isNotEmpty()) insertResetPending(sourceIds.distinct().map(::PrivacyResetPendingEntity))
        deletePin()
    }

    /** 忘记密码 is done: what is left of the switches is written, and the list is emptied. */
    @Transaction
    suspend fun finishReset(remaining: Map<String, SourcePrivacyEntity?>) {
        for ((id, row) in remaining) if (row == null) deleteFlags(id) else upsertFlags(row)
        clearResetPending()
    }
}

/** v5 → v6: the privacy tables. No rows means every source visible and unlocked. */
val WALL_DATABASE_MIGRATION_5_6: Migration = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `source_privacy` (`sourceId` TEXT NOT NULL, `hidden` INTEGER NOT NULL, " +
                "`locked` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`sourceId`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `privacy_pin` (`id` INTEGER NOT NULL, `algorithm` TEXT NOT NULL, " +
                "`iterations` INTEGER NOT NULL, `salt` BLOB NOT NULL, `hash` BLOB NOT NULL, " +
                "`failedAttempts` INTEGER NOT NULL, `cooldownUntilMs` INTEGER NOT NULL, " +
                "`cooldownMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `privacy_excluded_sources` (`sourceId` TEXT NOT NULL, PRIMARY KEY(`sourceId`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `privacy_reset_pending` (`sourceId` TEXT NOT NULL, PRIMARY KEY(`sourceId`))",
        )
    }
}

/**
 * Run as the database opens, before any query: the process starts with the session locked,
 * so hidden and protected sources, and those 忘记密码 has not finished deleting, are all left
 * out until the PIN is entered (the last ones until they are gone).
 */
fun rebuildPrivacyExcludedOnOpen(db: SupportSQLiteDatabase) {
    db.beginTransaction()
    try {
        db.execSQL("DELETE FROM privacy_excluded_sources")
        db.execSQL(
            "INSERT OR IGNORE INTO privacy_excluded_sources (sourceId) " +
                "SELECT sourceId FROM source_privacy WHERE hidden = 1 OR locked = 1 " +
                "UNION SELECT sourceId FROM privacy_reset_pending",
        )
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
}

/** Reads and writes the privacy tables; holds no state of its own. */
class PrivacyRepository(
    private val dao: PrivacyDao,
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    suspend fun loadFlags(): Map<String, SourcePrivacyFlags> =
        dao.listFlags().associate { it.sourceId to SourcePrivacyFlags(it.hidden, it.locked) }

    /** Stores [flags]; a source back at both-off loses its row (the migration default). */
    suspend fun setFlags(sourceId: String, flags: SourcePrivacyFlags) {
        if (flags.isDefault) {
            dao.deleteFlags(sourceId)
        } else {
            dao.upsertFlags(SourcePrivacyEntity(sourceId, flags.hidden, flags.locked, wallClock()))
        }
    }

    suspend fun removeSource(sourceId: String) = dao.deleteFlags(sourceId)

    suspend fun hasPin(): Boolean = dao.getPin() != null

    suspend fun setPin(hashed: PinHasher.Hashed) {
        dao.upsertPin(
            PrivacyPinEntity(
                algorithm = PinHasher.ALGORITHM,
                iterations = hashed.iterations,
                salt = hashed.salt,
                hash = hashed.hash,
                failedAttempts = 0,
                cooldownUntilMs = 0L,
                cooldownMs = 0L,
                updatedAtMs = wallClock(),
            ),
        )
    }

    suspend fun clearPin() = dao.deletePin()

    suspend fun pin(): PrivacyPinEntity? = dao.getPin()

    /** The stored attempt state, its deadline pulled in (and saved) if the clock went back. */
    suspend fun attemptState(): PinAttemptState? {
        val row = dao.getPin() ?: return null
        val now = wallClock()
        val stored = row.attemptState
        val normalized = PinAttemptPolicy.normalize(stored, now)
        if (normalized != stored) saveAttempts(normalized)
        return normalized
    }

    suspend fun saveAttempts(state: PinAttemptState) =
        dao.updateAttempts(state.failures, state.cooldownUntilMs, state.cooldownMs, wallClock())

    fun now(): Long = wallClock()

    suspend fun loadResetPending(): Set<String> = dao.listResetPending().toSet()

    suspend fun addResetPending(sourceIds: Collection<String>) {
        if (sourceIds.isNotEmpty()) dao.insertResetPending(sourceIds.distinct().map(::PrivacyResetPendingEntity))
    }

    /** Marks [sourceIds] for deletion and removes the PIN, in one transaction. */
    suspend fun beginReset(sourceIds: Collection<String>) = dao.beginReset(sourceIds)

    /** Writes the switches left after 忘记密码 ([remaining], null for none) and clears the list. */
    suspend fun finishReset(remaining: Map<String, SourcePrivacyFlags>) = dao.finishReset(
        remaining.mapValues { (id, f) -> if (f.isDefault) null else SourcePrivacyEntity(id, f.hidden, f.locked, wallClock()) },
    )

    suspend fun writeExcluded(sourceIds: Set<String>) = dao.replaceExcluded(sourceIds)

    suspend fun readExcluded(): Set<String> = dao.listExcluded().toSet()
}
