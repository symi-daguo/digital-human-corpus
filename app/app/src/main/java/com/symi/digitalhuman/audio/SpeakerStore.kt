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
    private val tableReady = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 幂等建表。在 [VoiceprintEngine.init] 里调，不依赖 Room 的迁移链。 */
    @Synchronized
    fun ensureTable(context: Context): Boolean {
        if (tableReady.get()) return true
        return runCatching {
            val db = AppDatabase.get(context).openHelper.writableDatabase
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS speaker (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL,
                    embedding BLOB NOT NULL,
                    isOwner INTEGER NOT NULL,
                    updatedAt INTEGER NOT NULL,
                    note TEXT NOT NULL DEFAULT '',
                    samplePath TEXT NOT NULL DEFAULT ''
                )"""
            )
            // 老库补列（2026-12-09）：note=备注「这是谁」，samplePath=注册时那段录音。
            // 没有样本路径就无法试听、也就没法辨认一个陌生名字是不是自己要找的人。
            val cols: Set<String> = runCatching {
                val set = HashSet<String>()
                db.query("PRAGMA table_info(speaker)").use { c ->
                    while (c.moveToNext()) c.getString(1)?.let { set.add(it) }
                }
                set
            }.getOrDefault(emptySet<String>())
            for (col in listOf(
                "note" to "TEXT NOT NULL DEFAULT ''",
                "samplePath" to "TEXT NOT NULL DEFAULT ''",
            )) {
                if (col.first !in cols) {
                    runCatching { db.execSQL("ALTER TABLE speaker ADD COLUMN ${col.first} ${col.second}") }
                }
            }
            tableReady.set(true)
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
        if (!ensureTable(context)) return out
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
        if (!ensureTable(context)) return out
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
        if (!ensureTable(context)) return 0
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
    fun insert(
        context: Context,
        name: String,
        emb: FloatArray,
        isOwner: Boolean,
        note: String = "",
        samplePath: String = "",
    ) {
        if (!ensureTable(context)) return
        runCatching {
            val db = AppDatabase.get(context).openHelper.writableDatabase
            val st = db.compileStatement(
                "INSERT INTO speaker(name, embedding, isOwner, updatedAt, note, samplePath)" +
                    " VALUES(?,?,?,?,?,?)"
            )
            st.bindString(1, name)
            st.bindBlob(2, floatsToBytes(emb))
            st.bindLong(3, if (isOwner) 1 else 0)
            st.bindLong(4, System.currentTimeMillis())
            st.bindString(5, note)
            st.bindString(6, samplePath)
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
        if (!ensureTable(context)) return 0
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
    // ---------- 角色管理（2026-12-09） ----------

    /** 一个已注册角色（按 name 聚合，一人多锚点只显示一行）。 */
    data class Role(
        val name: String,
        val note: String,
        val samplePath: String,
        val anchors: Int,
        val isOwner: Boolean,
        val updatedAt: Long,
    )

    /**
     * 角色列表（按 name 聚合）。
     *
     * 为什么按 name 而不是按 id：一人多锚点是刻意设计（见文件头），
     * 列表要展示的是「有哪几个人」，不是「有几条向量」。
     * 备注与样本路径取该人最新一条非空值。
     */
    fun listRoles(context: Context): List<Role> {
        // 自查补列：老库没有 note/samplePath 时，直接查会 no such column 静默返回空，
        // 表现就是「明明注册了角色，列表却是空的」。
        ensureTable(context)
        val out = ArrayList<Role>()
        runCatching {
            AppDatabase.get(context).openHelper.readableDatabase.query(
                """SELECT name, COUNT(*) AS n, MAX(isOwner) AS owner,
                          MAX(updatedAt) AS ts,
                          COALESCE(MAX(NULLIF(note,'')), '') AS note,
                          COALESCE(MAX(NULLIF(samplePath,'')), '') AS sp
                   FROM speaker GROUP BY name ORDER BY owner DESC, ts DESC"""
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        Role(
                            name = c.getString(0) ?: continue,
                            anchors = c.getInt(1),
                            // 老数据的 isOwner 全是 0（早期自动注册写的），
                            // 以名字判定更可靠：「本人」就是机主。
                            isOwner = c.getString(0) == "本人",
                            updatedAt = c.getLong(3),
                            note = c.getString(4) ?: "",
                            samplePath = c.getString(5) ?: "",
                        )
                    )
                }
            }
        }.onFailure { Log.w(TAG, "列角色失败: ${it.message}") }
        return out
    }

    /** 改名：该人所有锚点一起改（保证判定时不会一半旧名一半新名）。 */
    fun rename(context: Context, from: String, to: String): Int {
        var n = 0
        if (!ensureTable(context)) return 0
        runCatching {
            val db = AppDatabase.get(context).openHelper.writableDatabase
            n = db.compileStatement("UPDATE speaker SET name=?, updatedAt=? WHERE name=?")
                .run {
                    bindString(1, to); bindLong(2, System.currentTimeMillis()); bindString(3, from)
                    executeUpdateDelete()
                }
            Log.i(TAG, "改名 $from → $to，影响 $n 条锚点")
        }.onFailure { Log.w(TAG, "改名失败: ${it.message}") }
        return n
    }

    /** 备注。空串 = 清空备注。 */
    fun updateNote(context: Context, name: String, note: String): Boolean {
        if (!ensureTable(context)) return false
        return runCatching {
            AppDatabase.get(context).openHelper.writableDatabase.compileStatement(
                "UPDATE speaker SET note=? WHERE name=?"
            ).run {
                bindString(1, note); bindString(2, name); executeUpdateDelete()
            }
            true
        }.getOrElse { Log.w(TAG, "写备注失败: ${it.message}"); false }
    }

    /**
     * 把 from 的全部锚点改挂到 into 名下（2026-12-09）。
     *
     * 用途：自动聚类把同一个声音拆成两簇（如「本人」+「TR」其实是同一个人），
     * 合并后只留一个名字，避免判定在两簇之间摇摆。
     * 目标不存在时直接改名，相当于「重命名并吸收」。
     */
    fun mergeInto(context: Context, from: String, into: String): Int {
        if (from == into) return 0
        if (!ensureTable(context)) return 0
        var n = 0
        runCatching {
            val db = AppDatabase.get(context).openHelper.writableDatabase
            n = db.compileStatement("UPDATE speaker SET name=?, updatedAt=? WHERE name=?")
                .run {
                    bindString(1, into); bindLong(2, System.currentTimeMillis()); bindString(3, from)
                    executeUpdateDelete()
                }
            // 合并后同一人锚点可能超过上限，按上限裁剪
            db.execSQL(
                """DELETE FROM speaker WHERE name = ? AND id NOT IN (
                       SELECT id FROM speaker WHERE name = ? ORDER BY updatedAt DESC LIMIT ?
                   )""",
                arrayOf<Any>(into, into, MAX_ANCHORS_PER_NAME),
            )
            Log.i(TAG, "合并 $from → $into，$n 条锚点改挂")
        }.onFailure { Log.w(TAG, "合并失败: ${it.message}") }
        return n
    }

    /** 删除整人（所有锚点）。返回删掉的锚点数。 */
    fun deleteRole(context: Context, name: String): Int {
        var n = 0
        if (!ensureTable(context)) return 0
        runCatching {
            n = AppDatabase.get(context).openHelper.writableDatabase
                .delete("speaker", "name = ?", arrayOf(name))
            Log.i(TAG, "删除角色 $name（$n 条锚点）")
        }.onFailure { Log.w(TAG, "删除失败: ${it.message}") }
        return n
    }

    /** 导出全部角色为 JSON（备份/迁移用，不含向量本体——向量可由样本重算）。 */
    fun exportJson(context: Context): String {
        val sb = StringBuilder("[")
        listRoles(context).forEachIndexed { i, r ->
            if (i > 0) sb.append(',')
            sb.append("{\"name\":\"").append(r.name.replace("\\", "\\\\").replace("\"", "\\\""))
                .append("\",\"note\":\"").append(r.note.replace("\\", "\\\\").replace("\"", "\\\""))
                .append("\",\"sample\":\"").append(r.samplePath.replace("\\", "\\\\").replace("\"", "\\\""))
                .append("\",\"anchors\":").append(r.anchors)
                .append(",\"owner\":").append(r.isOwner)
                .append('}')
        }
        return sb.append(']').toString()
    }
}
