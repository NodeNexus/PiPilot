package ai.pipilot.data.local

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

/** Last known telemetry, so the dashboard shows something meaningful while reconnecting. */
@Entity(tableName = "snapshot_cache")
data class CachedSnapshot(@PrimaryKey val id: Int = 1, val json: String, val ts: Long)

/** Alerts seen by this phone; `notified` prevents duplicate notifications. */
@Entity(tableName = "alerts")
data class AlertEntity(
    @PrimaryKey val id: String,
    val kind: String,
    val severity: String,
    val message: String,
    val startedAt: Long,
    val resolvedAt: Long?,
    val notified: Boolean,
)

@Dao
interface CacheDao {
    @Query("SELECT * FROM snapshot_cache WHERE id = 1")
    suspend fun snapshot(): CachedSnapshot?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putSnapshot(s: CachedSnapshot)

    @Query("SELECT * FROM alerts ORDER BY startedAt DESC LIMIT 200")
    fun alerts(): Flow<List<AlertEntity>>

    @Query("SELECT id FROM alerts WHERE notified = 1")
    suspend fun notifiedIds(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putAlerts(items: List<AlertEntity>)

    @Query("DELETE FROM alerts WHERE startedAt < :before")
    suspend fun pruneAlerts(before: Long)

    @Query("DELETE FROM alerts")
    suspend fun clearAlerts()
}

@Database(entities = [CachedSnapshot::class, AlertEntity::class], version = 1, exportSchema = true)
abstract class CacheDatabase : RoomDatabase() {
    abstract fun dao(): CacheDao

    companion object {
        fun create(context: Context): CacheDatabase =
            Room.databaseBuilder(context, CacheDatabase::class.java, "pipilot-cache.db")
                .fallbackToDestructiveMigration(dropAllTables = true) // cache only: safe to rebuild
                .build()
    }
}
