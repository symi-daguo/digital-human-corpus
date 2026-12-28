package com.symi.digitalhuman.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/** 供 Room @Query 字符串模板使用的编译期常量（SQL 里不能引用运行时对象）。 */
private const val DELETED_STATUS = "DELETED"

/**
 * 待上传段的最小投影（v0.0.19）。
 * 不查 text/cleaned 等大字段：一次查数千行整行对象会超过 Android CursorWindow 2MB
 * 上限（实测 0.0.19 初版触发 `Failed to read row 1037 ... 2MB`），也会白占内存。
 */
data class UploadCandidate(
    val id: Long,
    val sessionId: Long,
    val startOffsetMs: Long,
    val durationMs: Long,
    val speechRatio: Float,
    val filePath: String,
    val text: String = "",
    val speakerLabel: String = "",
)

@Dao
interface SessionDao {
    @Insert
    suspend fun insert(s: Session): Long

    @Update
    suspend fun update(s: Session)

    @Query("SELECT * FROM session ORDER BY startedAt DESC LIMIT 1")
    suspend fun latest(): Session?

    @Query("SELECT * FROM session WHERE endedAt IS NULL ORDER BY startedAt DESC LIMIT 1")
    suspend fun openSession(): Session?

    /**
     * 归档「没来得及结束」的会话（2026-12-03）。
     *
     * 进程被 kill / 崩溃 / 被系统回收时，[CaptureService.closeSession] 根本执行不到
     * → 这些 session 的 endedAt 永远是 null → 统计页 `endedAt ?: "进行中"`
     * **永远显示「进行中」**（实测：一天里强杀重启十几次 App，统计页出现
     * 十几个「进行中」的僵尸会话）。
     *
     * 用 startedAt 兜底：只归档比 [cutoff] 早开始的会话，避免误伤刚开的新会话。
     */
    @Query("UPDATE session SET endedAt = :now, endReason = :reason WHERE endedAt IS NULL AND startedAt < :cutoff")
    suspend fun closeStaleSessions(now: Long, reason: String, cutoff: Long): Int
    @Query("SELECT * FROM session WHERE startedAt >= :dayStart AND startedAt < :dayEnd ORDER BY startedAt DESC")
    fun observeBetween(dayStart: Long, dayEnd: Long): Flow<List<Session>>

    @Query("SELECT * FROM session WHERE startedAt >= :dayStart AND startedAt < :dayEnd ORDER BY startedAt")
    suspend fun listBetween(dayStart: Long, dayEnd: Long): List<Session>
}

@Dao
interface SegmentDao {
    @Insert
    suspend fun insert(s: Segment): Long

    @Update
    suspend fun update(s: Segment)

    @Query("SELECT * FROM segment WHERE id = :id")
    suspend fun byId(id: Long): Segment?

    @Query("SELECT MAX(id) FROM segment")
    suspend fun maxSegmentId(): Long?

    /** 契约 API-2：按时间倒序取最近 N 段，供本机 HTTP / api/v1/segments 使用。 */
    @Query("SELECT * FROM segment ORDER BY startOffsetMs DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<Segment>

    /** 分页版（#9）：支持 offset，配合 /segments 的翻页。 */
    @Query("SELECT * FROM segment ORDER BY startOffsetMs DESC LIMIT :limit OFFSET :offset")
    suspend fun recentPage(limit: Int, offset: Int): List<Segment>

    /** 本机 ASR 转写完成后回填原文。只改 text，不动上传状态。 */
    @Query("UPDATE segment SET text = :text WHERE id = :id")
    suspend fun updateText(id: Long, text: String)

    /**
     * ASR + 声纹一次写完（2026-12-01）：避免两次 UPDATE 造成
     * 「有 text 但 speaker 还是空」的中间态被日报读到。
     */
    @Query("UPDATE segment SET text = :text, speakerLabel = :speaker WHERE id = :id")
    suspend fun updateTextAndSpeaker(id: Long, text: String, speaker: String)

    /** LLM 清洗完成后回填书面稿 + 模型版本，并把状态推进到 PROCESSED。 */
    @Query("UPDATE segment SET cleaned = :cleaned, modelVersion = :mv, status = 'PROCESSED' WHERE id = :id")
    suspend fun updateCleaned(id: Long, cleaned: String, mv: String)

    /**
     * 待清洗：有 text 但 cleaned 还空着，**且限定时间窗**。
     * 与 unprocessed 同理：不加下界会把 2.5 万条历史段全拉进来（已实测返回 199 而非 30）。
     */
    @Query("SELECT * FROM segment WHERE text != '' AND cleaned = '' AND startOffsetMs > :since AND cleanAttempts < 3 ORDER BY id")
    suspend fun pendingClean(since: Long): List<Segment>

    /**
     * 全部待清洗段（**不设时间窗**，2026-12-01 修）。
     *
     * 原实现只看 24h 内，导致 11-30 那 143 段永远处理不到——
     * 用户看到「待处理在减少」，但历史欠账一点没动。
     * 用 LIMIT 控制单批上限，避免一次拉太多把内存顶爆。
     *
     * 2026-12-16 修：**去掉 status='PENDING' 条件**。
     * 实测 463 段 `cleaned=''` 但 status 全是 `SYNCED`（上传成功后 markSynced 改的），
     * 于是永远排不进清洗队列 → 首页「待处理 429」卡死不动。
     * 清洗只该看 text/cleaned，与上传状态无关；SYNCED 段照样要在本地出干净稿。
     */
    @Query("SELECT * FROM segment WHERE text != '' AND cleaned = '' AND cleanAttempts < 3 ORDER BY startOffsetMs DESC LIMIT :limit")
    suspend fun pendingCleanAll(limit: Int): List<Segment>

    /** 待清洗段数（只取数量，不捞对象）。增量清洗的触发依据。 */
    @Query("SELECT COUNT(*) FROM segment WHERE text != '' AND cleaned = '' AND cleanAttempts < 3")
    suspend fun pendingCleanCount(): Int

    /**
     * 当天已清洗的段（响应式）。日报页在 `daily_report` 还没生成时用它兜底，
     * 让用户立刻看到原文和清洗稿，而不是空页面（2026-11-30 用户反馈「什么都没有」）。
     */
    @Query("SELECT * FROM segment WHERE cleaned != '' AND startOffsetMs >= :dayStart AND startOffsetMs < :dayEnd ORDER BY startOffsetMs")
    fun observeCleanedOfDay(dayStart: Long, dayEnd: Long): Flow<List<Segment>>

    /**
     * 当天**有原始稿**的段（不管清洗没清洗）。
     * 日报的「原始转写」栏必须用它——原实现用 cleanedOfDay，
     * 新录的段只有 text 没有 cleaned，永远进不了日报（2026-12-01 实测：
     * 14:19 说的话，日报最后一行还停在 14:16）。
     */
    @Query("SELECT * FROM segment WHERE text != '' AND startOffsetMs >= :dayStart AND startOffsetMs < :dayEnd ORDER BY startOffsetMs")
    suspend fun textOfDay(dayStart: Long, dayEnd: Long): List<Segment>

    /** 同上但返回 Flow（日报页兜底显示本机已转写段，防服务端旧稿未就绪时页面空白）。 */
    @Query("SELECT * FROM segment WHERE text != '' AND status != '$DELETED_STATUS' AND startOffsetMs >= :dayStart AND startOffsetMs < :dayEnd ORDER BY startOffsetMs")
    fun observeTextOfDay(dayStart: Long, dayEnd: Long): Flow<List<Segment>>

    /** 当天已落盘但本机 ASR 尚未回填文本的段数（用于诊断页判断本地积压）。 */
    @Query("SELECT COUNT(*) FROM segment WHERE text = '' AND status != '$DELETED_STATUS' AND startOffsetMs >= :dayStart")
    suspend fun untranscribedSince(dayStart: Long): Int

    /** 某天已清洗的段（按开始时间升序），供日报生成。 */
    @Query("SELECT * FROM segment WHERE cleaned != '' AND startOffsetMs >= :dayStart AND startOffsetMs < :dayEnd ORDER BY startOffsetMs")
    suspend fun cleanedOfDay(dayStart: Long, dayEnd: Long): List<Segment>

    @Query("SELECT * FROM segment WHERE sessionId = :sessionId ORDER BY startOffsetMs")
    suspend fun ofSession(sessionId: Long): List<Segment>

    @Query("SELECT * FROM segment WHERE status = 'PENDING' ORDER BY id")
    suspend fun pending(): List<Segment>

    /**
     * 待上传（v0.0.19 修）：只看 uploadedAt / uploadEnabled，不再看处理状态。
     *
     * 旧实现只用 pending()（status='PENDING'）。本机模式里边录边做本地 ASR/清洗，
     * 清洗先完成会把 status 改成 PROCESSED，于是上传 worker 再也选不到它——
     * 实测 2026-12-16 手机 1391 段里 314 段（约 35 分钟）永远没同步到 Mac，
     * 两端日报不一致。状态表示本地处理进度，与是否已上传是两件事，必须分开。
     * 只取最小投影并按时间倒序 + LIMIT，避免 CursorWindow 2MB 上限与一次传太久。
     */
    @Query(
        "SELECT id, sessionId, startOffsetMs, durationMs, speechRatio, filePath, text, speakerLabel FROM segment " +
        "WHERE status != '$DELETED_STATUS' AND uploadEnabled = 1 " +
        "AND uploadedAt IS NULL AND filePath != '' " +
        "ORDER BY startOffsetMs ASC LIMIT :limit"
    )
    suspend fun pendingUpload(limit: Int): List<UploadCandidate>

    /** 待上传数量（只查 COUNT，不加载行）。 */
    @Query(
        "SELECT COUNT(*) FROM segment WHERE status != '$DELETED_STATUS' " +
        "AND uploadEnabled = 1 AND uploadedAt IS NULL AND filePath != ''"
    )
    suspend fun pendingUploadCount(): Int

    /**
     * 本机模式下「还没处理完」的段：缺 text（没转写）或缺 cleaned（没清洗）。
     *
     * **必须带时间下界**：历史库里有一批早期老段（那时还没有本机 ASR），
     * 它们 text 恒为空。不加 [since] 会让首页显示「25756 待处理」，把真正要处理的
     * 几十条彻底淹没。
     */
    @Query("SELECT * FROM segment WHERE (text = '' OR cleaned = '') AND startOffsetMs > :since AND asrAttempts < 3 AND cleanAttempts < 3 AND status != 'FAILED' ORDER BY id")
    suspend fun unprocessed(since: Long): List<Segment>

    /**
     * 只要数量，不捞对象（2026-11-30 修）。
     * 首页每 5 秒轮询一次，原来用 unprocessed().size 会把这批 Segment 全查出来再丢弃，
     * 2.5 万条的表上这是纯浪费，而且跑在主线程。
     *
     * 2026-12-03 修：谓词必须与 [unprocessed] **逐字一致**。
     * 原来这里少了 `asrAttempts < 3 AND cleanAttempts < 3` → 计数把「已经重试到
     * 放弃」的段也算进去，而工作集不选它们 → 「待处理 N」永久大于实际能处理的量，
     * 用户看「待处理不动」但没人能修（早期修复只覆盖了 FAILED 那一维，
     * 这一维还漏着）。计数与工作集用同一谓词，才不会出现「永远清不掉」。
     */
    @Query("SELECT COUNT(*) FROM segment WHERE (text = '' OR cleaned = '') AND startOffsetMs > :since AND asrAttempts < 3 AND cleanAttempts < 3 AND status != 'FAILED'")
    suspend fun unprocessedCount(since: Long): Int

    /**
     * 一段时间内「有音频文件且不是无效段」的所有段，**一条 SQL 取代 N+1**（2026-11-30 修）。
     * 原来统计页是 listBetween(会话) → 每个会话再 ofSession(段)，
     * 7 天有几百个会话就是几百次查询，每 10 秒一轮。
     */
    @Query("SELECT * FROM segment WHERE filePath != '' AND startOffsetMs >= :start AND startOffsetMs < :end ORDER BY startOffsetMs")
    suspend fun withFileBetween(start: Long, end: Long): List<Segment>

    /**
     * 上传成功：只记 uploadedAt；status 仅把 PENDING 推进到 SYNCED。
     * 已 PROCESSED（本地已清洗）的段不能被降级回 SYNCED，否则保留期与清洗逻辑会误判。
     */
    @Query(
        "UPDATE segment SET uploadedAt = :at, " +
        "status = CASE WHEN status = 'PENDING' THEN 'SYNCED' ELSE status END " +
        "WHERE id IN (:ids)"
    )
    suspend fun markSynced(ids: List<Long>, at: Long)

    /**
     * 保留期到期：**只清音频，文字长期保留**（2026-11-30 定）。
     * 把 filePath 置空（observePlayable 用 filePath != '' 过滤，自动不可播放），
     * 记下清理时间，status 保持不变——这条记录本身仍然有效。
     */
    @Query("UPDATE segment SET filePath = '', audioPurgedAt = :at WHERE id IN (:ids)")
    suspend fun purgeAudioOnly(ids: List<Long>, at: Long)

    /**
     * FTS5 全文检索（2026-12-01）。Agent 通过 /api/v1/search 调取。
     * 走倒排索引，不是 LIKE 全表扫；按 bm25 相关度排序。
     */
    /** FTS5 不可用时的兜底（老设备/虚拟表缺失）。 */
    @Query("SELECT * FROM segment WHERE text LIKE :q OR cleaned LIKE :q ORDER BY startOffsetMs DESC LIMIT :limit")
    suspend fun likeSearch(q: String, limit: Int): List<Segment>

    /**
     * 当天按小时聚合（2026-12-01）。「今日录音分布」用它，**不再依赖 stat 表**
     * （stat 表只有 RetentionWorker 偶尔刷，平时是空的 → 板块永远没数据）。
     */
    @Query("""
        SELECT CAST(strftime('%H', startOffsetMs/1000, 'unixepoch', 'localtime') AS INTEGER) AS hour,
               COUNT(*) AS cnt, SUM(durationMs) AS ms
        FROM segment
        WHERE startOffsetMs >= :dayStart AND startOffsetMs < :dayEnd
        GROUP BY hour ORDER BY hour
    """)
    fun observeHourlyAgg(dayStart: Long, dayEnd: Long): Flow<List<HourlyAgg>>

    /** ASR 失败计数 +1（失败 3 次后 unprocessed 不再返回它）。 */
    @Query("UPDATE segment SET asrAttempts = asrAttempts + 1 WHERE id = :id")
    suspend fun bumpAsrAttempt(id: Long)

    /** 清洗失败计数 +1（失败 3 次后 pendingClean 不再返回它）。 */
    /** ASR 三次失败后标记 FAILED，别让它永远占 PENDING（2026-12-03）。 */
    @Query("UPDATE segment SET status = 'FAILED' WHERE id = :id AND asrAttempts >= 3")
    suspend fun markAsrFailed(id: Long)
    /** 启动清理：把「text 空且已重试 3 次」的段标 FAILED（2026-12-03）。
     *  这些段不会再被 reprocess 选中，不标就永远占 PENDING。 */
    @Query("UPDATE segment SET status = 'FAILED' WHERE text = '' AND status = 'PENDING' AND startOffsetMs < :cutoff")
    suspend fun purgeEmptyPending(cutoff: Long): Int


    @Query("UPDATE segment SET cleanAttempts = cleanAttempts + 1 WHERE id = :id")
    suspend fun bumpCleanAttempt(id: Long)

    /** 重新处理某天：把 cleaned 清空、状态回 PENDING，让 clean 再跑一遍。 */
    @Query("UPDATE segment SET cleaned = '', status = 'PENDING' WHERE id IN (:ids)")
    suspend fun clearCleaned(ids: List<Long>)

    /** 软删除：只改状态不删文件，真实文件交给 RetentionWorker 延迟清理（可回滚）。 */
    @Query("UPDATE segment SET status = 'DELETED' WHERE id IN (:ids)")
    suspend fun markDeleted(ids: List<Long>)

    // ---- 按天重传 + 保留期清理 ----

    /** 某天（本地日界 [from, to)）的全部段，排除已删。重传入口用。 */
    @Query(
        "SELECT * FROM segment WHERE startOffsetMs >= :from AND startOffsetMs < :to " +
        "AND status != 'DELETED' ORDER BY startOffsetMs"
    )
    suspend fun ofDay(from: Long, to: Long): List<Segment>

    /**
     * 重传：把段改回 PENDING 并清掉 uploadedAt，让 DailyUploadWorker 重新上传。
     *
     * 服务端按 X-Start-Offset-Ms 落库（date = fromtimestamp(start_ms)），
     * 同一 install 的同一 seg_id 走 upsert + 覆盖同名 wav —— 重传幂等，不会串日期。
     */
    @Query("UPDATE segment SET uploadedAt = NULL, uploadEnabled = 1 WHERE id IN (:ids)")
    suspend fun requeue(ids: List<Long>)

    /**
     * 音频已可安全回收的段（保留期清理 + LRU 共用）。
     *
     * 条件（v0.0.19）：已上传且上传时间早于 cutoff，**或** 本机已清洗完成
     * （PROCESSED）且录制时间早于 cutoff。旧实现只认 SYNCED，而本机模式清洗后
     * 状态是 PROCESSED，导致音频永远不会按保留天数清理，长期占满存储。
     * PENDING（唯一副本）与 DELETED 不在此列；文字/清洗稿始终保留。
     */
    @Query(
        "SELECT * FROM segment WHERE status != 'DELETED' AND filePath != '' AND (" +
        "(uploadedAt IS NOT NULL AND uploadedAt < :cutoff) OR " +
        "(status = 'PROCESSED' AND startOffsetMs < :cutoff)) " +
        "ORDER BY COALESCE(uploadedAt, startOffsetMs)"
    )
    suspend fun purgeableBefore(cutoff: Long): List<Segment>

    /** 所有未删段的时间戳：设置页据此列出「哪些天有本地音频」可重传。 */
    @Query("SELECT startOffsetMs FROM segment WHERE status != 'DELETED' ORDER BY startOffsetMs")
    suspend fun activeOffsets(): List<Long>

    /**
     * 一次性写回 Mac 回流的说话人判定结果。
     *
     * isUser / isSpeech 刻意保留三态（可为 NULL）：null = Mac 尚未回流或无法判定，
     * 与「已判定为 false」语义不同。手机端 UI 依此区分「灰点（未知）」与「非本人」。
     */
    @Query(
        "UPDATE segment SET isUser = :isUser, speechRatio = :ratio,"
            + " speakerLabel = :speakerLabel, isSpeech = :isSpeech WHERE id = :id"
    )
    suspend fun markSpeaker(
        id: Long,
        isUser: Boolean?,
        ratio: Float,
        speakerLabel: String,
        isSpeech: Boolean?,
    )
    /** 全部可回放段（有音频文件、时长达标、未软删除），倒序，供状态页按天分组 + 分页。
     *  时长阈值引用共享常量 MIN_SEGMENT_MS：与 VAD 落盘、统计聚合、上传清理同源，
     *  避免改阈值时漏改导致「列表有、统计没有」的静默不一致。
     *  必须排除 DELETED：软删除后文件仍在（保留期后才真删），若这里不过滤，
     *  列表会显示已标记删除的段，点播放时文件可能已经被清掉。 */
    @Query(
        "SELECT * FROM segment WHERE filePath != '' AND durationMs >= $MIN_SEGMENT_MS"
            + " AND status != '$DELETED_STATUS'"
            + " ORDER BY startOffsetMs DESC"
    )
    fun observePlayable(): Flow<List<Segment>>

    /**
     * 按时间区间取段（SQL 层过滤）。
     * 统计聚合曾先 listAll() 把整张 segment 表读进内存再在 Kotlin 里过滤，
     * 一年十几万段后是 O(n) 全表扫描 + 全量对象驻留。改用区间查询只取需要的行。
     */
    @Query(
        "SELECT * FROM segment WHERE startOffsetMs >= :start AND startOffsetMs < :end"
            + " AND filePath != '' AND durationMs >= $MIN_SEGMENT_MS"
            + " AND status != '$DELETED_STATUS'"
            + " ORDER BY startOffsetMs"
    )
    suspend fun listBetween(start: Long, end: Long): List<Segment>

    /** 已软删除但文件仍在的段（供 RetentionWorker 在保留期后真正清理，留出回滚窗口） */
    @Query(
        "SELECT * FROM segment WHERE status = '$DELETED_STATUS' AND filePath != ''"
    )
    suspend fun deletedWithFile(): List<Segment>
}

@Dao
interface ReportDao {
    // REPLACE：同一天重复写入时覆盖（@Insert 遇主键冲突会抛异常 → Worker 无限 retry，实测踩坑）
    @Insert(onConflict = androidx.room.OnConflictStrategy.REPLACE)
    suspend fun upsert(r: DailyReport)

    @Query("SELECT * FROM daily_report WHERE date = :date")
    suspend fun of(date: String): DailyReport?

    /**
     * 只更新原文/清洗稿两栏，**不动 summary 与 summaryCards**（2026-12-01）。
     *
     * 原来的做法是 upsert 整条记录（summary 用 old?.summary ?: ""），
     * 一旦 refreshReportTranscript 在 generateReport 之后跑，
     * 就会把刚生成好的总结覆盖成空——实测「cards 一直是 0」的真因之一。
     */
    @Query("UPDATE daily_report SET rawTranscript = :raw, cleanTranscript = :clean, ready = 1 WHERE date = :date")
    suspend fun updateTranscripts(date: String, raw: String, clean: String): Int

    /** 单独更新总结两栏（规则版总结写入用）。 */
    @Query("UPDATE daily_report SET summary = :summary, summaryCards = :cards WHERE date = :date")
    suspend fun updateSummary(date: String, summary: String, cards: String)

    @Query("SELECT * FROM daily_report ORDER BY date DESC")
    fun observeAll(): Flow<List<DailyReport>>
}

@Dao
interface StatDao {
    // REPLACE：复合主键 (date, hour) 重复聚合时覆盖（裸 @Insert 冲突抛异常 → Worker 崩溃，实测踩坑）
    @Insert(onConflict = androidx.room.OnConflictStrategy.REPLACE)
    suspend fun upsert(s: StatHour)
    /** 重算某天统计前先清空，避免「数据从有变无」时残留旧值。 */
    @Query("DELETE FROM stat_hour WHERE date = :date")
    suspend fun clearDate(date: String)
}

@Dao
interface ServiceEventDao {
    @Insert
    suspend fun insert(e: ServiceEvent)

    @Query("SELECT * FROM service_event ORDER BY at DESC LIMIT :limit")
    fun observeRecent(limit: Int = 50): Flow<List<ServiceEvent>>

    /** 增量拉取自上次上报水位之后的运行事件（用于远程日志回传到 Mac）。 */
    @Query("SELECT * FROM service_event WHERE id > :afterId ORDER BY id ASC LIMIT :limit")
    suspend fun afterId(afterId: Long, limit: Int): List<ServiceEvent>

    /** 本地事件表有界保留最近 [keep] 行，避免长跑无限膨胀。 */
    @Query("DELETE FROM service_event WHERE id NOT IN (SELECT id FROM service_event ORDER BY id DESC LIMIT :keep)")
    suspend fun trimToLatest(keep: Int)

    @Query("SELECT COALESCE(MAX(id), 0) FROM service_event")
    suspend fun maxId(): Long
}

/** segment 表按小时聚合的临时结果（非实体，@Query 直接映射）。 */
data class HourlyAgg(
    val hour: Int,
    val cnt: Int,
    val ms: Long,
)
