package com.symi.digitalhuman.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [Session::class, Segment::class, DailyReport::class, StatHour::class, ServiceEvent::class],
    version = 9,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao
    abstract fun segmentDao(): SegmentDao
    abstract fun reportDao(): ReportDao
    abstract fun statDao(): StatDao
    abstract fun serviceEventDao(): ServiceEventDao

    companion object {
        @Volatile private var inst: AppDatabase? = null

        /**
         * v1 → v2：为 segment 补说话人回流字段（speakerLabel / isSpeech）+ 高频查询索引。
         *
         * 必须显式提供迁移。此前用的是 fallbackToDestructiveMigration()，
         * 它会在任何版本变更时**静默清空整库**——session/segment/report/stat 全丢。
         * 只要还需要升版本（本次加字段就是），就不能留它：宁可漏迁移时崩溃报错，
         * 也不能让用户的历史录音记录无声无息消失。
         */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE segment ADD COLUMN speakerLabel TEXT NOT NULL DEFAULT ''"
                )
                db.execSQL(
                    "ALTER TABLE segment ADD COLUMN isSpeech INTEGER DEFAULT NULL"
                )
                // 索引名必须与 Room 为 @Index 自动生成的命名一致，否则校验失败：
                // index_<表名>_<列名>
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_segment_sessionId` ON `segment` (`sessionId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_segment_status` ON `segment` (`status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_segment_startOffsetMs` ON `segment` (`startOffsetMs`)")
            }
        }

        /**
         * v2 → v3：为 daily_report 补「总结卡片」字段（Mac 端按栏目解析后的结构化总结）。
         *
         * 同样是显式迁移：历史日报不能因为加字段被清空。默认值空串表示
         * 「没有卡片」，UI 回退展示整段总结文本——老数据无需回填也能正常显示。
         */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE daily_report ADD COLUMN summaryCards TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        /**
         * v3 → v4：为 segment 补本机转写与清洗字段。
         *
         * 本机 ASR 产出 text；cleaned/modelVersion 为后续 LLM 清洗预留。
         * 只增不改：三列都带默认值空串，老数据无需回填即视为「尚未转写」。
         */
        /**
         * v4 → v5：为 segment 补 audioPurgedAt。
         * 保留期到期只清音频、文字永久留；这个字段记「何时清的」，
         * 也让 UI 能区分「音频已腾空间」和「用户删了整条」。
         */
        /**
         * v7 → v8：修复 speaker 建表（2026-12-01）。
         *
         * v7 的建表带了 `DEFAULT 0`，但实体用的是 Kotlin 默认值（没有 @ColumnInfo(defaultValue)），
         * Room 的 schema 校验认为不一致 → `Migration didn't properly handle: speaker` → App 崩。
         * 这里 DROP 重建成不带 DEFAULT 的版本。
         */
        /**
         * v8 → v9（v0.0.19）：上传待办与本地处理状态解耦，增加 uploadEnabled。
         *
         * 迁移时把升级前遗留、早于昨天 00:00 的未上传段标为不自动补传，
         * 避免一次把多天 LOCAL 本机历史（数千段）灌回 Mac、触发多天日报重算；
         * 昨天与今天的未上传段保留补传，之后新录段默认 true。
         */
        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE segment ADD COLUMN uploadEnabled INTEGER NOT NULL DEFAULT 1")
                val cal = java.util.Calendar.getInstance().apply {
                    add(java.util.Calendar.DAY_OF_YEAR, -1)
                    set(java.util.Calendar.HOUR_OF_DAY, 0)
                    set(java.util.Calendar.MINUTE, 0)
                    set(java.util.Calendar.SECOND, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                }
                db.execSQL(
                    "UPDATE segment SET uploadEnabled = 0 " +
                        "WHERE uploadedAt IS NULL AND status != 'DELETED' AND startOffsetMs < ?",
                    arrayOf<Any>(cal.timeInMillis),
                )
            }
        }

        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 2026-12-01 回退：Room 的 speaker 表 schema 校验反复失败导致 App 崩溃，
                // 先 DROP 掉让 App 起得来；声纹功能改为「独立表 + 手动 SQL」后续再做。
                db.execSQL("DROP TABLE IF EXISTS speaker")
            }
        }

        /** v6 → v7：声纹库（2026-12-01，移植 Mac 端 speaker/named_speaker）。 */
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 2026-12-01 回退：见 MIGRATION_7_8 的说明，暂不建表
            }
        }

        /** v5 → v6：加 ASR/清洗尝试计数，失败 3 次后不再重试（防无限重试烧电）。 */
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE segment ADD COLUMN asrAttempts INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE segment ADD COLUMN cleanAttempts INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE segment ADD COLUMN audioPurgedAt INTEGER DEFAULT NULL")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE segment ADD COLUMN text TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE segment ADD COLUMN cleaned TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE segment ADD COLUMN modelVersion TEXT NOT NULL DEFAULT ''")
            }
        }

        fun get(ctx: Context): AppDatabase = inst ?: synchronized(this) {
            inst ?: Room.databaseBuilder(
                ctx.applicationContext, AppDatabase::class.java, "digital-human.db"
            )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
                // 降级必须显式报错，绝不静默清库。
                // fallbackToDestructiveMigrationOnDowngrade(true) 会在装回旧版时清空
                // session/segment/report 全部历史（实测 2026-12-04：重装旧 APK 后
                // 段 ID 从 1 重来、音频文件还在但转写与日报全丢）。宁可 App 起不来
                // 让用户升级回来，也不能让录音记录无声无息消失。
                .build().also { inst = it }
        }
    }
}
