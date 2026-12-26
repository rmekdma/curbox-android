package neth.iecal.curbox.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [ReelStatsEntity::class, ReelUsageStatsEntity::class, ScrollPatternEntity::class, FocusStatsEntity::class, WebsiteStatsEntity::class, IntentLogEntity::class, AppUsageEntity::class, ForegroundSessionEntity::class, ForegroundLaunchEntity::class],
    // v14 records whether a foreground session belongs to statistics or enforcement-only data.
    // The database intentionally keeps fallbackToDestructiveMigration because the app-rule
    // rollout accepts local usage loss, including this additional upgrade loss.
    version = 14,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun reelStatsDao(): ReelStatsDao
    abstract fun reelUsageStatsDao(): ReelUsageStatsDao
    abstract fun scrollPatternDao(): ScrollPatternDao
    abstract fun focusStatsDao(): FocusStatsDao
    abstract fun websiteStatsDao(): WebsiteStatsDao
    abstract fun intentLogDao(): IntentLogDao
    abstract fun appUsageDao(): AppUsageDao
    abstract fun foregroundSessionDao(): ForegroundSessionDao
    abstract fun foregroundLaunchDao(): ForegroundLaunchDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE website_stats ADD COLUMN hourlyUsage BLOB NOT NULL DEFAULT X''"
                )
            }
        }

        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `reel_usage_stats` (
                        `date` TEXT NOT NULL,
                        `packageName` TEXT NOT NULL,
                        `totalTime` INTEGER NOT NULL,
                        `reelCount` INTEGER NOT NULL,
                        `lastUpdated` INTEGER NOT NULL,
                        PRIMARY KEY(`date`, `packageName`)
                    )""".trimIndent()
                )
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "curbox_db"
                ).addMigrations(MIGRATION_8_9, MIGRATION_9_10)
                    .enableMultiInstanceInvalidation()
                    .fallbackToDestructiveMigration()
                    .addCallback(OldDayKeyConversion)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
