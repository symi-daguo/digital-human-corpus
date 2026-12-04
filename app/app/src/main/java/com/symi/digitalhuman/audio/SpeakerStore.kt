package com.symi.digitalhuman.audio

import android.content.Context
import android.util.Log
import com.symi.digitalhuman.data.AppDatabase
import java.nio.ByteBuffer

/**
 * 声纹库（2026-12-01）。**完全绕开 Room 的 @Entity / @Dao**。
 *
 * ## 为什么不用 Room
 * 试过两版：`@Entity(tableName="speaker")` + `MIGRATION_6_7/7_8` 建表，
 * 每次装机都崩在 `Migration didn't properly handle: speaker(SpeakerProfile)`——
 * Room 会逐列校验类型/约束/DEFAULT，和手写 CREATE TABLE 极难对上。
 * 这张表只有「名字 + 192 维向量」两个有效字段，用 Cursor 手读手写完全够，
 * 没必要为了 ORM 的便利牺牲稳定性。
 *
 * ## 表结构（对应 Mac 端 `speaker` + `named_speaker`）
 * ```sql
 * CREATE TABLE speaker (
 *   id INTEGER PRIMARY KEY AUTOINCREMENT,
 *   name TEXT NOT NULL,          -- 「本人」/「他人1」…
 *   embedding BLOB NOT NULL,     -- 192 × float32 小端，已 L2 归一化
 *   isOwner INTEGER NOT NULL,
 *   updatedAt INTEGER NOT NULL
 * )
 * ```
 * **一人多行**是刻意设计：Mac 端实测同一个人不同环境相似度 0.55~0.62，
 * 单锚点必漏判 → 同一 name 允许多条样本，判定取最大相似度。
 */
object SpeakerStore {

    private const val TAG = "SpeakerStore"

    /** 幂等建表。在 [VoiceprintEngine.init] 里调，不依赖 Room 的迁移链。 */
    fun ensureTable(context: Context): Boolean {
        return runCatching {
            AppDatabase.get(context).openHelper.writableDatabase.execSQL(
                """CREATE TABLE IF NOT EXISTS speaker (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL,
                    embedding BLOB NOT NULL,
                    isOwner INTEGER NOT NULL,
                    updatedAt INTEGER NOT NULL
                )"""
            )
            Log.i(TAG, "speaker 表就绪")
            true
        }.getOrElse {
            Log.w(TAG, "建表失败（声纹将降级为不判定）: ${it.message}")
            false
        }
    }

    /** 全部锚点（名字 + 向量）。 */
    fun all(context: Context): List<Pair<String, FloatArray>> {
        val out = ArrayList<Pair<String, FloatArray>>()
        runCatching {
            AppDatabase.get(context).openHelper.readableDatabase
                .query("SELECT name, embedding FROM speaker")
                .use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(0) ?: continue
                        val blob = c.getBlob(1) ?: continue
                        bytesToFloats(blob)?.let { out.add(name to it) }
                    }
                }
        }.onFailure { Log.w(TAG, "读取失败: ${it.message}") }
        return out
    }

    /** 已有名字（给「他人N」编号用）。 */
    fun allNames(context: Context): List<String> {
        val out = ArrayList<String>()
        runCatching {
            AppDatabase.get(context).openHelper.readableDatabase
                .query("SELECT DISTINCT name FROM speaker")
                .use { c -> while (c.moveToNext()) c.getString(0)?.let { out.add(it) } }
        }
        return out
    }

    /** 机主锚点条数（0 = 还没录，首段自动注册）。 */
    fun ownerCount(context: Context): Int {
        var n = 0
        runCatching {
            AppDatabase.get(context).openHelper.readableDatabase
                .query("SELECT COUNT(*) FROM speaker WHERE name = '本人'")
                .use { c -> if (c.moveToFirst()) n = c.getInt(0) }
        }
        return n
    }

    /** 每人最多保留的锚点数（#7，2026-12-01）。 */
    private const val MAX_ANCHORS_PER_NAME = 5

    /**
     * 追加一条锚点。
     *
     * **每人上限 5 条**（#7）：原来无限累积，10 天 2000 段后锚点上千，
     * 每段都要全表算余弦。超过上限就删该人最旧的一条。
     */
    fun insert(context: Context, name: String, emb: FloatArray, isOwner: Boolean) {
        runCatching {
            val db = AppDatabase.get(context).openHelper.writableDatabase
            val st = db.compileStatement(
                "INSERT INTO speaker(name, embedding, isOwner, updatedAt) VALUES(?,?,?,?)"
            )
            st.bindString(1, name)
            st.bindBlob(2, floatsToBytes(emb))
            st.bindLong(3, if (isOwner) 1 else 0)
            st.bindLong(4, System.currentTimeMillis())
            st.executeInsert()
            // 超出上限就删该人最旧的一条
            db.execSQL(
                """DELETE FROM speaker WHERE name = ? AND id NOT IN (
                       SELECT id FROM speaker WHERE name = ? ORDER BY updatedAt DESC LIMIT ?
                   )""",
                arrayOf<Any>(name, name, MAX_ANCHORS_PER_NAME),
            )
            Log.i(TAG, "锚点已存: $name (owner=$isOwner)")
        }.onFailure { Log.w(TAG, "写入失败: ${it.message}") }
    }

    /**
     * 清掉所有非「本人」的簇（2026-12-02）。
     *
     * 用途：阈值调整或算法变更后，旧的错误簇会继续吸走正确的声音，
     * 必须清一次重新聚类。只删自动累积的「他人N」，**不动「本人」**。
     *
     * @return 删掉的行数
     */
    fun deleteNonOwner(context: Context): Int {
        var n = 0
        runCatching {
            val db = AppDatabase.get(context).openHelper.writableDatabase
            n = db.delete("speaker", "name != ?", arrayOf("本人"))
            Log.i(TAG, "已清掉 $n 条非本人簇，保留「本人」")
        }.onFailure { Log.w(TAG, "清簇失败: ${it.message}") }
        return n
    }

    private fun floatsToBytes(v: FloatArray): ByteArray {
        val bb = ByteBuffer.allocate(v.size * 4)
        v.forEach { bb.putFloat(it) }
        return bb.array()
    }

    private fun bytesToFloats(b: ByteArray): FloatArray? {
        if (b.size % 4 != 0) return null
        val bb = ByteBuffer.wrap(b)
        return FloatArray(b.size / 4) { bb.getFloat() }
    }
}
