package com.wristai.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [SessionEntity::class, MessageEntity::class, MemoryEntity::class, ReplayEntity::class,
        TranslationEntity::class, UsageEntity::class],
    version = 6,
    exportSchema = true,
)
abstract class AppDb : RoomDatabase() {
    abstract fun sessions(): SessionDao
    abstract fun messages(): MessageDao
    abstract fun memories(): MemoryDao
    abstract fun replays(): ReplayDao
    abstract fun translations(): TranslationDao
    abstract fun usage(): UsageDao

    companion object {
        /** 2：消息加总耗时 durationMs */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN durationMs INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** 3：上下文缓存命中量、最后一次请求的上下文、请求次数 */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN cachedTokens INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN contextTokens INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN requests INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** 4：原样回传用的原始消息 */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `replays` (`messageId` INTEGER NOT NULL, `scope` TEXT NOT NULL, `data` TEXT NOT NULL, " +
                        "`bytes` INTEGER NOT NULL, PRIMARY KEY(`messageId`), FOREIGN KEY(`messageId`) REFERENCES `messages`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
            }
        }

        /** 5：单独记下以前的对话有没有命中缓存 */
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN headTokens INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN headCached INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** 6：消息附件、思考译文、按天的用量（用现有的消息算出以前的） */
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN attachments TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE messages ADD COLUMN extraChars INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `translations` (`messageId` INTEGER NOT NULL, `start` INTEGER NOT NULL, `text` TEXT NOT NULL, " +
                        "PRIMARY KEY(`messageId`, `start`), FOREIGN KEY(`messageId`) REFERENCES `messages`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `usage` (`day` TEXT NOT NULL, `model` TEXT NOT NULL, `answers` INTEGER NOT NULL, " +
                        "`requests` INTEGER NOT NULL, `input` INTEGER NOT NULL, `cached` INTEGER NOT NULL, `output` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`day`, `model`))",
                )
                db.execSQL(
                    "INSERT INTO `usage` (day, model, answers, requests, input, cached, output) " +
                        "SELECT date(createdAt / 1000, 'unixepoch', 'localtime') AS d, model, SUM(status = 0), SUM(MAX(requests, 1)), " +
                        "SUM(inputTokens), SUM(cachedTokens), SUM(outputTokens) FROM messages " +
                        "WHERE role = 'assistant' AND (inputTokens > 0 OR outputTokens > 0) GROUP BY d, model",
                )
            }
        }

        fun create(context: Context): AppDb =
            Room.databaseBuilder(context, AppDb::class.java, "wristai.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                .build()
    }
}
