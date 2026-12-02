package com.voicechat.assistant.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ChatEntity::class,
        MessageEntity::class,
        MemoryFactEntity::class,
        SyncOutboxEntity::class,
    ],
    version = 4,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun chatDao(): ChatDao

    abstract fun messageDao(): MessageDao

    abstract fun memoryDao(): MemoryDao

    abstract fun syncOutboxDao(): SyncOutboxDao

    companion object {

        /**
         * Adds device memory. The build falls back to a destructive migration
         * only for unhandled versions, so this table must be created here: a
         * version bump without a migration would wipe every chat.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `memory_facts` (" +
                        "`id` TEXT NOT NULL, " +
                        "`kind` TEXT NOT NULL, " +
                        "`subject` TEXT NOT NULL, " +
                        "`text` TEXT NOT NULL, " +
                        "`keywords` TEXT NOT NULL, " +
                        "`confidence` REAL NOT NULL, " +
                        "`pinned` INTEGER NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, " +
                        "`lastUsedAt` INTEGER NOT NULL, " +
                        "`useCount` INTEGER NOT NULL, " +
                        "`sourceChatId` TEXT, " +
                        "PRIMARY KEY(`id`))",
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_memory_facts_kind_subject` " +
                        "ON `memory_facts` (`kind`, `subject`)",
                )
            }
        }

        /**
         * Adds the cloud-sync metadata to every synced table: a tombstone flag, a
         * per-record clock and the id of the device that wrote the version.
         * `messages` gains `updatedAt`, which is backfilled from `createdAt`, and
         * each table gains an `updatedAt` index for the incremental pull.
         *
         * The same migration runs for `voicechat.db` and `spanish-tutor.db`
         * (they are separate `AppDatabase` instances), so both databases stay
         * schema-compatible; the mode is a path segment, not a table.
         *
         * The statements live in [SyncMigrations] so `SyncMigrationSqlTest` can
         * check them on the JVM.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                SyncMigrations.V2_TO_V3.forEach { statement ->
                    db.execSQL(statement)
                }
            }
        }

        /**
         * Adds the offline outbox (`sync_outbox`). A new table, so no existing
         * row is touched; the outbox survives process death, which is what makes
         * an offline write uploadable after the app is killed.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                SyncMigrations.V3_TO_V4.forEach { statement ->
                    db.execSQL(statement)
                }
            }
        }

        fun build(context: Context, name: String = "voicechat.db"): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, name)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .fallbackToDestructiveMigration(dropAllTables = false)
                .build()
    }
}
