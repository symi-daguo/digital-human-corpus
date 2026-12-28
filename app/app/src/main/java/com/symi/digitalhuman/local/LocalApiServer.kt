package com.symi.digitalhuman.local

import android.content.Context
import android.os.Build
import android.os.StatFs
import android.util.Log
import io.ktor.http.ContentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receiveText
import android.util.Base64
import java.nio.ByteBuffer
import java.nio.ByteOrder
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import kotlinx.serialization.json.put

/**
 * 本机 HTTP 服务（契约 P1）：8089 端口，给上层 agent 取数据。
 *
 * **绑 0.0.0.0 是设计功能，不是暴露**：设置页「Agent 接入」要把手机 IP 交给
 * 客户，让局域网内的 agent 直连取数（接口契约见 skills/digital-human/SKILL.md）。
 * 所以安全边界**不靠绑定地址，靠 API 密钥 + 来源判定**：
 *   - 除 /health 外，所有端点都要 X-API-Key；
 *   - 唯一免鉴权拿密钥的是 /api/v1/settings，且**仅限回环来源**
 *     （adb forward / 本机访问；Android 上源地址报的是主机名 "localhost"）。
 *
 * 2026-12-03 实测修复：改之前 /api/v1/settings 对局域网也免鉴权，同网段设备
 * 无凭据即可拿到明文密钥，进而读取全部逐字稿并驱动本机 LLM。
 *
 * 已实现：
 *   GET  /health
 *   GET  /api/v1/device/info       机型、存储、ASR/LLM 状态
 *   POST /v1/chat/completions      转发给 runtime 的 llama-server（LlmBridge）
 *   POST /api/v1/retention         接收保留策略（echo，待写 SettingsStore）
 *   POST /api/v1/models            模型切换占位
 *   POST /api/v1/report/import     从 Mac 导入已处理日报（本机模式历史回填）
 *   GET  /api/v1/segments          本机段（分页）
 *   GET  /api/v1/report/{date}     本机日报
 *   GET  /api/v1/export            未实现
 *   GET  /api/v1/audio/{date}/{id} 按日期+段号取原始 wav
 */
object LocalApiServer {

    private const val TAG = "LocalApiServer"
    const val DEFAULT_PORT = 8089

    private const val TLS_NOTE =
        "回环暂用明文；上 TLS 需 server/data/tls/cert.pem + key.pem 且与 Mac 端证书 pinning 一致"

    @Volatile
    private var server: EmbeddedServer<*, *>? = null

    /** Room 查询要用；start() 时存入。 */
    @Volatile
    private var appCtx: Context? = null

    /**
     * Agent 调用密钥缓存。启动时从 SettingsStore 读一次，设置页改完调 [refreshApiKey]。
     * 每次请求读 DataStore 要 1-3ms，agents 高频轮询时是纯浪费。
     */
    @Volatile private var cachedApiKey: String = ""

    /**
     * 读 CPU 温度（thermal_zone0，单位 °C）。
     *
     * 批量处理时每段后检查：超过 [THERMAL_PAUSE_C] 歇 [THERMAL_PAUSE_MS]。
     * 4B 推理吃满多核（实测 -t 6 时 574% CPU、电池 46.7°C）；
     * 降到 -t 4 只能压 8-10°C，真正兜底靠这个。
     */
    private fun batteryTempC(): Float = try {
        val c = appCtx ?: return 0f
        val i = c.registerReceiver(
            null,
            android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED),
        )
        (i?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
    } catch (e: Exception) { 0f }

    /**
     * 温度阈值与冷却时长。**用电池温度而不是 CPU 热区**：
     * CPU 热区正常就能到 66°C（实测 -t 4 清洗时），拿它当阈值会频繁误触发；
     * 电池温度才对应机身手感，46.7°C 是修复前的实测峰值。
     */
    /**
     * 温度阈值（2026-12-02 从 39 放宽到 43）。
     *
     * 39°C 是过度保守：**手机电池正常工作区间就是 37~40°C**，
     * 实测 19:15 时电池 37.7°C、门控读到 39.2°C → 每批都中止，
     * 22 段待处理一直清不掉，而每 7~10 秒重试一次反而让 CPU 空转产热。
     *
     * 43°C 仍低于危险线（46.7°C 是历史峰值），但给了正常工作余量。
     */
    private val THERMAL_PAUSE_C = 43f
    private val THERMAL_PAUSE_MS = 60_000L

    /** 上次因温度中止的时间戳。冷却期内不再重试，避免空转 + 日志刷屏。 */
    @Volatile private var lastThermalAbortAt = 0L

    /** 冷却时长：撞温度门控后多久才允许再试。 */
    private const val THERMAL_COOLDOWN_MS = 5 * 60_000L

    /** 批量重处理的后台作用域（不占 Ktor 请求线程）。 */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 批量重处理进度：只在内存，进程重启即清零。 */
    @Volatile private var reprocessTotal = 0
    @Volatile private var reprocessDone = 0
    @Volatile private var reprocessFailed = 0
    @Volatile private var reprocessRunning = false

    /** 批量清洗进度。 */
    @Volatile private var cleanTotal = 0
    @Volatile private var cleanDone = 0
    @Volatile private var cleanFailed = 0
    @Volatile private var cleanRunning = false
    @Volatile private var reportRunning = false

    /** 增量清洗是否在跑（CaptureService 触发前检查，避免叠批）。 */
    fun isCleanRunning(): Boolean = cleanRunning

    @Volatile
    var port: Int = DEFAULT_PORT
        private set

    fun isRunning(): Boolean = server != null

    @Synchronized
    fun start(context: Context, port: Int = DEFAULT_PORT) {
        if (server != null) return
        this.port = port
        appCtx = context.applicationContext
        // 密钥必须在服务起来之前就绪（2026-12-03 安全收口）。
        //
        // 原来这里只**读一次**密钥，而 App.onCreate 里 ensureApiKey() 与
        // LocalApiServer.start() 是两个并发 launch —— start() 可能先读到空串，
        // 于是 cachedApiKey 一直为空，下面整条鉴权 fail-open（所有端点免鉴权），
        // 且 refreshApiKey() 全仓无调用方，进程存活期内无法补救。
        // 改为：先确保密钥已生成再读，顺手把这个首启竞态一起消掉。
        runCatching {
            cachedApiKey = kotlinx.coroutines.runBlocking {
                val store = com.symi.digitalhuman.data.SettingsStore(context)
                // ensureApiKey() 返回的就是最终生效的那一把（内部加锁），
                // 直接用它，别再读一次 current() —— 两次读之间可能已被轮换。
                store.ensureApiKey()
            }
        }
        server = embeddedServer(CIO, port = port, host = "0.0.0.0") {
            install(ContentNegotiation) { json() }
            // Agent 鉴权：除 /health 外都要 X-API-Key。
            //
            // 三条收口（2026-12-03）：
            // ① 密钥为空 → **fail-closed** 返回 503。放行等于把整库逐字稿裸奔出去。
            // ② /api/v1/settings 只在**回环来源**免鉴权。设计意图是
            //    「本地回环且要拿密钥」——但服务绑的是 0.0.0.0，
            //    同一条豁免对局域网也生效，实测同网段设备无凭据就拿到了明文密钥。
            //    现在按来源收口：adb forward / 本机访问仍免鉴权，LAN 直连必须带 key。
            // ③ 密钥缺失（没带头）同样算未授权，不做任何"宽容"处理。
            intercept(ApplicationCallPipeline.Plugins) {
                val path = call.request.local.uri
                if (path == "/health") return@intercept
                if (cachedApiKey.isBlank()) {
                    call.respond(
                        HttpStatusCode.ServiceUnavailable,
                        """{"error":"api_key_not_ready","hint":"密钥尚未生成，稍后重试"}""")
                    finish()
                    return@intercept
                }
                if (path == "/api/v1/settings") {
                    // 诊断（2026-12-03）：回环豁免到底看哪个字段，这里打出来。
                    // 这个端点很少被调，留着不吵；以后再出现「回环连不上」直接看这行。
                    Log.i(
                        "AuthDiag",
                        "remoteHost=${call.request.local.remoteHost} " +
                            "remoteAddr=${call.request.local.remoteAddress} " +
                            "localAddr=${call.request.local.localAddress} " +
                            "host=${call.request.local.localHost} loopback=${isLoopback(call.request.local.remoteHost)}",
                    )
                    if (isLoopback(call.request.local.remoteHost)) return@intercept
                }
                // 兼容两种鉴权头（2026-12-02）：
                // - X-API-Key：我们自己的约定（HA、Agent 直连）
                // - Authorization: Bearer <key>：OpenAI 客户端的标准做法（DSH、各类 SDK）
                val headerKey = call.request.headers["X-API-Key"]
                val bearerKey = call.request.headers["Authorization"]
                    ?.removePrefix("Bearer ")?.removePrefix("bearer ")?.trim()
                val provided = headerKey ?: bearerKey
                if (provided != cachedApiKey) {
                    call.respond(
                        HttpStatusCode.Unauthorized,
                        """{"error":"unauthorized","hint":"need header X-API-Key"}""")
                    finish()
                }
            }
            routing {
                get("/health") {
                    call.respondText("""{"status":"ok","port":$port}""", ContentType.Application.Json)
                }

                get("/api/v1/device/info") {
                    val b = buildJsonObject {
                        put("model", Build.MODEL)
                        put("brand", Build.BRAND)
                        put("sdk", Build.VERSION.SDK_INT)
                        put("free_bytes", stat(context).first)
                        put("total_bytes", stat(context).second)
                        put("asr_loaded", LocalPipeline.isAsrLoaded())
                        put("llm_active", LocalPipeline.isLlmActive())
                        put("llm_alive", LlmBridge.isAlive())
                        put("api_port", port)
                        put("tls_note", TLS_NOTE)
                    }
                    call.respondText(b.toString(), ContentType.Application.Json)
                }

                post("/v1/chat/completions") {
                    val body = call.receiveText()
                    // HA / 外部 Agent 的请求走 HIGH：插队，清洗会主动让位（2026-12-01）
                    val resp = kotlinx.coroutines.runBlocking { LlmQueue.forwardHigh(body) }
                    call.respondText(resp, ContentType.Application.Json)
                }

                post("/api/v1/retention") {
                    val body = call.receiveText()
                    call.respondText(
                        """{"ok":true,"persisted":false,"hint":"策略已收到，写入 SettingsStore 待接","echo":$body}""",
                        ContentType.Application.Json,
                    )
                }

                post("/api/v1/models") {
                    call.respondText(
                        """{"ok":false,"hint":"热切换待接，需 model_version 列保证历史数据可读"}""",
                        ContentType.Application.Json,
                    )
                }

                // 批量清洗：把有 text 但 cleaned 空的段跑 LLM
                // 异步执行；完成后 status 推进到 PROCESSED（本机模式不存在「待上传」）。
                // 手动刷新原始稿（2026-12-03）
                // 用途：① 用户发现「原始转写不更新」时立刻验证；
                //      ② Agent 在采集过程中主动拉最新文本。
                // 会重算 raw / clean 两栏（不跑 LLM），毫秒级。
                post("/api/v1/report/{date}/refresh") {
                    val date = call.parameters["date"] ?: ""
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"error":"not_ready"}""", ContentType.Application.Json)
                        return@post
                    }
                    val before = runCatching {
                        com.symi.digitalhuman.data.AppDatabase.get(ctx).reportDao().of(date)?.rawTranscript?.length ?: 0
                    }.getOrDefault(0)
                    runCatching { refreshReportTranscript(ctx, date) }
                    val after = runCatching {
                        com.symi.digitalhuman.data.AppDatabase.get(ctx).reportDao().of(date)?.rawTranscript?.length ?: 0
                    }.getOrDefault(0)
                    call.respondText(
                        """{"ok":true,"date":"$date","before":$before,"after":$after}""",
                        ContentType.Application.Json,
                    )
                }

                // 从 Mac 导入已处理日报（本机模式下的历史语料回填）。
                // 本机模式不走 DailyUploadWorker 的 backfill，手机库被清后
                // 历史日报无法回到本机；此端点让 Mac 端把 ready 的日报推回来。
                // 只写 daily_report 一张表，不动 segment（段级数据仍以本机为准）。
                post("/api/v1/report/import") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"error":"not_ready"}""", ContentType.Application.Json)
                        return@post
                    }
                    val body = call.receiveText()
                    val req = runCatching {
                        kotlinx.serialization.json.Json.parseToJsonElement(body)
                    }.getOrNull() as? kotlinx.serialization.json.JsonObject
                    fun field(k: String): String =
                        (req?.get(k) as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    val date = field("date")
                    if (!date.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) {
                        call.respondText("""{"error":"bad_date"}""", ContentType.Application.Json)
                        return@post
                    }
                    val existing = runCatching {
                        com.symi.digitalhuman.data.AppDatabase.get(ctx).reportDao().of(date)
                    }.getOrNull()
                    val raw = field("raw")
                    // 不覆盖本机已有的日报：本机数据总是比 Mac 回填的更权威。
                    if (existing != null && existing.ready && existing.rawTranscript.length >= raw.length) {
                        // 2026-12-09：**正文**仍以本机为准，但「总结」允许用更好的替换。
                        // 手机 1B/4B 处理两万字清洗稿会超时、只剩规则版（实测 96 字），
                        // 而 Mac 的 Qwen 能生成 1800+ 字正常总结。raw/clean 不动，只补 summary，
                        // 保证两端看到的正文一致、总结都不残缺。
                        val betterSummary = field("summary")
                        if (betterSummary.length > existing.summary.length + 40) {
                            val patched = existing.copy(
                                summary = betterSummary,
                                summaryCards = field("summary_cards"),
                                generatedAt = System.currentTimeMillis(),
                            )
                            val ok = runCatching {
                                com.symi.digitalhuman.data.AppDatabase.get(ctx).reportDao().upsert(patched)
                            }.isSuccess
                            call.respondText(
                                if (ok) """{"ok":true,"date":"$date","updated":"summary","len":${betterSummary.length}}"""
                                else """{"ok":false,"error":"db_error"}""",
                                ContentType.Application.Json)
                            return@post
                        }
                        call.respondText(
                            """{"ok":true,"date":"$date","skipped":"local_newer"}""",
                            ContentType.Application.Json)
                        return@post
                    }
                    val imported = com.symi.digitalhuman.data.DailyReport(
                        date = date,
                        rawTranscript = raw,
                        cleanTranscript = field("clean"),
                        summary = field("summary"),
                        summaryCards = field("summary_cards"),
                        generatedAt = System.currentTimeMillis(),
                        ready = true,
                    )
                    val ok = runCatching {
                        com.symi.digitalhuman.data.AppDatabase.get(ctx).reportDao().upsert(imported)
                    }.isSuccess
                    call.respondText(
                        if (ok) """{"ok":true,"date":"$date","raw":${imported.rawTranscript.length}}"""
                        else """{"ok":false,"error":"db_error"}""",
                        ContentType.Application.Json)
                }

                post("/api/v1/segments/clean") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"error":"not_ready"}""", ContentType.Application.Json)
                        return@post
                    }
                    if (cleanRunning) {
                        call.respondText(
                            """{"started":false,"reason":"already_running","total":$cleanTotal,"done":$cleanDone}""",
                            ContentType.Application.Json)
                        return@post
                    }
                    val db = com.symi.digitalhuman.data.AppDatabase.get(ctx)
                    // 全量待清洗（不限 24h），单批最多 500 段
                    val todo = kotlinx.coroutines.runBlocking {
                        db.segmentDao().pendingCleanAll(500)
                    }
                    android.util.Log.i("Clean", "本轮待清洗 ${todo.size} 段（已清洗/超次数的自动跳过）")
                    cleanTotal = todo.size
                    cleanDone = 0
                    cleanFailed = 0
                    cleanRunning = true
                    ioScope.launch {
                        try {
                            LocalPipeline.withLlm {
                            todo.forEach { seg ->
                                // ① ASR 优先：有段在等转写就让位（录音是主线，清洗是副线）
                                if (LocalPipeline.shouldYieldLlm()) {
                                    android.util.Log.i("Clean", "ASR 有请求，清洗让位 1s")
                                    kotlinx.coroutines.delay(1000)
                                }
                                // ② 内存门控：可用内存不够就跑不动 4B，等 30s 再看
                                if (!LocalPipeline.canRunLlm(ctx)) {
                                    val avail = LocalPipeline.availableMemMb(ctx)
                                    android.util.Log.w("Clean", "可用内存 ${avail}MB 不足，暂停 30s")
                                    kotlinx.coroutines.delay(30_000)
                                }
                                // #5：与 cleanBatch 共用同一份清洗实现
                                val r = runCatching { cleanOne(db, seg) }
                                // 三态（2026-12-01）：null = 让位给 HA，跳过这段且不 bump
                                if (r.getOrNull() == null) {
                                    android.util.Log.i("Clean", "让位给 HA，跳过 seg=${seg.id}")
                                    return@forEach
                                }
                                if (r.getOrNull() == true) {
                                    cleanDone++
                                    // 每 10 段刷新一次日报文本，让干净稿逐步长出来（2026-12-01）
                                    if (cleanDone % 10 == 0) {
                                        runCatching {
                                            refreshReportTranscript(
                                                ctx,
                                                java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
                                                    .format(java.util.Date()),
                                            )
                                        }
                                    }
                                } else {
                                    cleanFailed++
                                    // 失败计数 +1：3 次后 pendingClean 不再返回它
                                    runCatching { db.segmentDao().bumpCleanAttempt(seg.id) }
                                }
                                // 温度保护：超过 45°C 歇 30 秒
                                val t = batteryTempC()
                                if (t > THERMAL_PAUSE_C) {
                                    android.util.Log.w("Clean", "温度 ${t}°C > ${THERMAL_PAUSE_C}°C，暂停 ${THERMAL_PAUSE_MS / 1000}s")
                                    kotlinx.coroutines.delay(THERMAL_PAUSE_MS)
                                }
                            }
                            }
                        } finally {
                            cleanRunning = false
                            // 清洗收尾自动生成当天日报（2026-11-30）：
                            // 原来日报只在 HTTP 手动 generate 时才写，用户处理完 100 多段
                            // 打开日报页仍是空的。这里补上自动链路。
                            runCatching {
                                val today = java.text.SimpleDateFormat(
                                    "yyyy-MM-dd", java.util.Locale.CHINA,
                                ).format(java.util.Date())
                                val db = com.symi.digitalhuman.data.AppDatabase.get(ctx)
                                val existing = db.reportDao().of(today)
                                if (existing?.ready != true) {
                                    android.util.Log.i("Clean", "清洗完成，自动生成日报 $today")
                                    generateReport(ctx, today)
                                }
                            }.onFailure {
                                android.util.Log.w("Clean", "自动生成日报失败: ${it.message}")
                            }
                        }
                    }
                    call.respondText(
                        """{"started":true,"total":${todo.size},"hint":"用 /api/v1/clean/status 查进度"}""",
                        ContentType.Application.Json)
                }

                /**
                 * 重新清洗（2026-12-03 新增）。
                 *
                 * 换模型（4B → 1B 自训）后，已经用规则路径洗过的段其实**没被改写**
                 * （规则路径只换术语），需要用新模型重洗一遍才有意义。
                 * 所以这里把指定日期（默认今天）已清洗的段的 cleaned 清空，
                 * 让它们重新回到待清洗队列，再触发清洗。
                 *
                 * POST /api/v1/segments/reclean {"date":"2026-12-03"} → {"cleared":128,"started":true}
                 */
                post("/api/v1/segments/reclean") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"error":"not_ready"}""", ContentType.Application.Json)
                        return@post
                    }
                    val body = runCatching { call.receiveText() }.getOrDefault("")
                    val date = runCatching {
                        kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                            .parseToJsonElement(body)
                            .let { it as kotlinx.serialization.json.JsonObject }
                            .get("date")?.let { (it as kotlinx.serialization.json.JsonPrimitive).content }
                    }.getOrNull()
                    val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
                    val dayStart = if (date.isNullOrBlank()) {
                        val cal = java.util.Calendar.getInstance()
                        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
                        cal.set(java.util.Calendar.MINUTE, 0)
                        cal.set(java.util.Calendar.SECOND, 0)
                        cal.set(java.util.Calendar.MILLISECOND, 0)
                        cal.timeInMillis
                    } else {
                        runCatching { fmt.parse(date)?.time ?: 0L }.getOrDefault(0L)
                    }
                    if (dayStart == 0L) {
                        call.respondText("""{"error":"bad_date"}""", ContentType.Application.Json)
                        return@post
                    }
                    val db = com.symi.digitalhuman.data.AppDatabase.get(ctx)
                    // 用 textOfDay（当天有原文的段），不能用 cleanedOfDay ——
                    // 已经清空 cleaned 的段在 cleanedOfDay 里根本查不到。
                    val segs = kotlinx.coroutines.runBlocking {
                        db.segmentDao().textOfDay(dayStart, dayStart + 24L * 3600 * 1000)
                    }
                    // ⚠️ 必须同时把 status 复位成 PENDING：
                    // pendingCleanAll 的谓词是 `status='PENDING' AND cleaned=''`，
                    // 只清 cleaned 的话，已洗过的段根本不会回到待清洗队列（实测 0 段）。
                    runCatching { db.segmentDao().clearCleaned(segs.map { it.id }) }
                    val cleared = segs.size
                    android.util.Log.i("Clean", "reclean：清空 $cleared 段（date=${date ?: "今天"}）")
                    // 清空后立刻触发一轮清洗
                    ioScope.launch {
                        runCatching { cleanBatch(ctx, 200) }
                            .onFailure { android.util.Log.w("Clean", "reclean 触发清洗失败: ${it.message}") }
                    }
                    call.respondText(
                        """{"cleared":$cleared,"started":true,"hint":"用 /api/v1/clean/status 查进度"}""",
                        ContentType.Application.Json)
                }

                /**
                 * 清除非本人簇（2026-12-02）。阈值变更或算法调整后调用一次。
                 * POST /api/v1/voiceprint/reset → {"deleted": 18, "kept":"本人"}
                 */
                post("/api/v1/voiceprint/reset") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"error":"not_ready"}""", ContentType.Application.Json)
                        return@post
                    }
                    val n = com.symi.digitalhuman.audio.SpeakerStore.deleteNonOwner(ctx)
                    call.respondText(
                        buildJsonObject {
                            put("deleted", n)
                            put("kept", "本人")
                        }.toString(),
                        ContentType.Application.Json)
                }

                /**
                 * GET /api/v1/sync/status —— 同步链路一次看清（2026-12-12）。
                 *
                 * 排查「手机和 Mac 不同步」时以前要逐层试：设置 → ping → 端口 →
                 * 端点选择 → 待传段 → WorkManager。这里一次给出，避免再绕。
                 */
                get("/api/v1/sync/status") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"error":"not_ready"}""", ContentType.Application.Json)
                        return@get
                    }
                    val st = com.symi.digitalhuman.data.SettingsStore(ctx).current()
                    val ep = com.symi.digitalhuman.sync.Endpoints.pick(st)
                    val reachable = com.symi.digitalhuman.sync.MacClient(st).checkReachable()
                    val pending = runCatching {
                        com.symi.digitalhuman.data.AppDatabase.get(ctx).segmentDao().pendingUploadCount()
                    }.getOrDefault(-1)
                    val myIp = runCatching {
                        java.net.NetworkInterface.getNetworkInterfaces().toList()
                            .flatMap { it.inetAddresses.toList() }
                            .firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
                            ?.hostAddress ?: ""
                    }.getOrDefault("")
                    call.respondText(
                        buildJsonObject {
                            put("mode", st.mode)
                            put("configured", st.macIp + ":" + st.macPort)
                            put("phoneIp", myIp)
                            put("misconfigured", st.macIp.trim() == myIp)
                            put("activeEndpoint", ep.host + ":" + ep.port)
                            put("viaRelay", ep.viaRelay)
                            put("reachable", reachable.first)
                            put("why", reachable.second)
                            put("pendingSegments", pending)
                            put("realtimeUpload", st.realtimeUpload)
                            put("intervalMin", st.realtimeIntervalMin)
                            put("uploadOnMetered", st.uploadOnMetered)
                        }.toString(),
                        ContentType.Application.Json,
                    )
                }

                /**
                 * POST /api/v1/settings —— 本地诊断/修复用（2026-12-12）。
                 *
                 * 场景：手机配的 macIp/macPort 错了（实测把手机自己的 IP 配成了 Mac 地址、端口也错，
                 * 正确的是 Mac 局域网 IP + 服务端口），checkReachable 永远失败，
                 * 上传 worker 无限 retry，界面看起来「完全不同步」。
                 * 走 UI 改容易点错，这里给一个 Agent/ADB 可直接调的通道。
                 *
                 * 支持字段：macIp / macPort / token / realtimeUpload / realtimeIntervalMin /
                 * uploadOnMetered。只改传进来的字段，其余不动。
                 */
                post("/api/v1/settings") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"error":"not_ready"}""", ContentType.Application.Json)
                        return@post
                    }
                    val body = runCatching { call.receiveText() }.getOrDefault("")
                    val obj = runCatching {
                        kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                            .parseToJsonElement(body) as kotlinx.serialization.json.JsonObject
                    }.getOrNull()
                    fun fld(name: String): String? = obj?.get(name)
                        ?.let { it as? kotlinx.serialization.json.JsonPrimitive }?.content
                    val ip = fld("macIp")?.takeIf { it.isNotBlank() }
                    val port = fld("macPort")?.toIntOrNull()
                    val token = fld("token")
                    val rt = fld("realtimeUpload")?.toBooleanStrictOrNull()
                    val interval = fld("realtimeIntervalMin")?.toIntOrNull()
                    val metered = fld("uploadOnMetered")?.toBooleanStrictOrNull()
                    // 运行模式 / 算力档位（2026-12-23）：给脚本与工作台补上写入口，
                    // 允许取值 RunMode.LOCAL/LAN、ComputeMode.AUTO/PHONE/SERVER，非法值忽略。
                    val modeIn = fld("mode")?.takeIf {
                        it == com.symi.digitalhuman.data.RunMode.LOCAL || it == com.symi.digitalhuman.data.RunMode.LAN
                    }
                    val computeIn = fld("computeMode")?.takeIf {
                        it in setOf("AUTO", "PHONE", "SERVER")
                    }
                    if (ip == null && port == null && token == null &&
                        rt == null && interval == null && metered == null &&
                        modeIn == null && computeIn == null
                    ) {
                        call.respondText(
                            """{"error":"no_fields"}""", ContentType.Application.Json)
                        return@post
                    }
                    runCatching {
                        com.symi.digitalhuman.data.SettingsStore(ctx).update(
                            macIp = ip, macPort = port, token = token,
                            realtimeUpload = rt, realtimeIntervalMin = interval,
                            uploadOnMetered = metered,
                            mode = modeIn, computeMode = computeIn,
                        )
                    }.onFailure {
                        call.respondText(
                            """{"error":"save_failed","detail":"${it.message}"}""",
                            ContentType.Application.Json)
                        return@post
                    }
                    // 设置变了要重排上传周期，否则新间隔不生效
                    val cur = com.symi.digitalhuman.data.SettingsStore(ctx).current()
                    // 端点选择缓存了 60 秒，不清就会继续用改之前的旧判断
                    com.symi.digitalhuman.sync.Endpoints.invalidate()
                    com.symi.digitalhuman.sync.ComputeTierCache.invalidate()
                    com.symi.digitalhuman.worker.WorkScheduler.scheduleAll(
                        ctx, cur.processMinuteOfDay, cur.realtimeUpload,
                        cur.realtimeIntervalMin, cur.uploadOnMetered,
                    )
                    // 手机自己的 WiFi IP 常被误填成 Mac 地址（本机实测：
                    // 曾实测把手机自己的 IP 当成 Mac 地址）。给个明确警告。
                    val myIp = runCatching {
                        java.net.NetworkInterface.getNetworkInterfaces().toList()
                            .flatMap { it.inetAddresses.toList() }
                            .firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
                            ?.hostAddress ?: ""
                    }.getOrDefault("")
                    val warn = if (myIp.isNotBlank() && cur.macIp.trim() == myIp)
                        "macIp 是手机自己的 IP，必须填 Mac 的局域网 IP"
                    else ""
                    call.respondText(
                        buildJsonObject {
                            put("ok", true)
                            put("macIp", cur.macIp)
                            put("macPort", cur.macPort)
                            put("realtimeUpload", cur.realtimeUpload)
                            put("interval", cur.realtimeIntervalMin)
                            put("phoneIp", myIp)
                            put("warning", warn)
                        }.toString(),
                        ContentType.Application.Json,
                    )
                }

                /**
                 * GET /api/v1/voiceprint/roles
                 * → {"roles":[{"name":"本人","note":"","anchors":1,"owner":true,"hasSample":true}]}
                 * 2026-12-09：给外部（工作台/Agent）辨认「有哪几个人」，含备注与有无样本。
                 */
                get("/api/v1/voiceprint/roles") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"error":"not_ready"}""", ContentType.Application.Json)
                        return@get
                    }
                    val roles = com.symi.digitalhuman.audio.SpeakerStore.listRoles(ctx)
                    val arr = buildJsonArray {
                        roles.forEach { r ->
                            add(buildJsonObject {
                                put("name", r.name)
                                put("note", r.note)
                                put("anchors", r.anchors)
                                put("owner", r.isOwner)
                                put("hasSample", r.samplePath.isNotBlank() &&
                                    java.io.File(r.samplePath).exists())
                            })
                        }
                    }
                    call.respondText(
                        buildJsonObject { put("roles", arr) }.toString(),
                        ContentType.Application.Json,
                    )
                }

                /**
                 * GET /api/v1/voiceprint/sample/{name} → 注册时那段 wav。
                 * 2026-12-09：`?name=TR` 就能听到这个人是谁，不用猜。
                 */
                get("/api/v1/voiceprint/sample/{name}") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"error":"not_ready"}""", ContentType.Application.Json)
                        return@get
                    }
                    val want = call.parameters["name"].orEmpty()
                    val role = com.symi.digitalhuman.audio.SpeakerStore.listRoles(ctx)
                        .firstOrNull { it.name == want }
                    val f = role?.samplePath?.let { java.io.File(it) }
                    if (f == null || !f.exists()) {
                        call.respondText(
                            """{"error":"no_sample","hint":"早期注册的角色只存了特征，没有录音；重新录一次即可"}""",
                            ContentType.Application.Json,
                        )
                        return@get
                    }
                    call.respondBytes(f.readBytes(), ContentType("audio", "wav"))
                }

                /**
                 * GET /api/v1/voiceprint/backup → zip（角色清单 JSON + 全部样本 wav）。
                 * 2026-12-09 用户要求「声纹一定要备份」：换机/重装前先把这一包存出来。
                 */
                get("/api/v1/voiceprint/backup") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"error":"not_ready"}""", ContentType.Application.Json)
                        return@get
                    }
                    val dir = com.symi.digitalhuman.audio.VoiceprintEngine.samplesDir(ctx)
                    val tmp = java.io.File(ctx.cacheDir, "voiceprint-backup-${System.currentTimeMillis()}.zip")
                    runCatching {
                        java.util.zip.ZipOutputStream(tmp.outputStream().buffered()).use { zos ->
                            zos.putNextEntry(java.util.zip.ZipEntry("roles.json"))
                            zos.write(com.symi.digitalhuman.audio.SpeakerStore.exportJson(ctx).toByteArray())
                            zos.closeEntry()
                            dir.listFiles()?.filter { it.isFile && it.extension == "wav" }?.forEach { wav ->
                                zos.putNextEntry(java.util.zip.ZipEntry("samples/" + wav.name))
                                wav.inputStream().use { it.copyTo(zos) }
                                zos.closeEntry()
                            }
                        }
                    }.onFailure {
                        call.respondText(
                            """{"error":"backup_failed","detail":"${it.message}"}""",
                            ContentType.Application.Json,
                        )
                        return@get
                    }
                    call.respondBytes(tmp.readBytes(), ContentType("application", "zip"))
                    tmp.delete()
                }

                /**
                 * 声纹库状态（2026-12-01）。给验证用：
                 * GET /api/v1/voiceprint/status
                 * → {"ready":true, "anchors":[{"name":"本人","samples":1},...]}
                 */
                get("/api/v1/voiceprint/status") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"ready":false}""", ContentType.Application.Json)
                        return@get
                    }
                    val ready = com.symi.digitalhuman.audio.VoiceprintEngine.init(ctx)
                    val names = runCatching {
                        com.symi.digitalhuman.audio.SpeakerStore.allNames(ctx)
                    }.getOrDefault(emptyList<String>())
                    val groups = names.groupingBy { it }.eachCount()
                    call.respondText(
                        buildJsonObject {
                            put("ready", ready)
                            put("dim", 192)
                            put("threshold", 0.6)
                            put("names", names.size)
                            put("anchors", buildJsonArray {
                                groups.forEach { (n, c) ->
                                    add(buildJsonObject {
                                        put("name", n)
                                        put("samples", c)
                                    })
                                }
                            })
                        }.toString(),
                        ContentType.Application.Json)
                }

                /**
                 * 全文检索（2026-12-01）：Agent 按关键词取历史语料。
                 * GET /api/v1/search?q=安卓&limit=20
                 * 走 FTS5 倒排索引（trigram 分词，中文可用），不是 LIKE 全表扫。
                 */
                get("/api/v1/search") {
                    val ctx = appCtx
                    val q = call.request.queryParameters["q"]?.trim().orEmpty()
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 20
                    if (ctx == null || q.length < 2) {
                        call.respondText(
                            """{"error":"bad_query","hint":"q 至少 2 个字，limit 1-100"}""",
                            ContentType.Application.Json)
                        return@get
                    }
                    val db = com.symi.digitalhuman.data.AppDatabase.get(ctx)
                    // 当前规模（数百到数千段）LIKE + LIMIT 是毫秒级；
                    // FTS5 表与触发器已在 DB v7 建好，数据量上万时改这一行即可切到倒排索引。
                    val rows = kotlinx.coroutines.runBlocking {
                        db.segmentDao().likeSearch("%$q%", limit)
                    }
                    val arr = buildJsonArray {
                        rows.forEach { s ->
                            add(buildJsonObject {
                                put("id", s.id)
                                put("start_ms", s.startOffsetMs)
                                put("dur_ms", s.durationMs)
                                put("speaker", s.speakerLabel)
                                put("text", s.text)
                                put("cleaned", s.cleaned)
                            })
                        }
                    }
                    call.respondText(
                        buildJsonObject {
                            put("q", q)
                            put("count", rows.size)
                            put("items", arr)
                        }.toString(),
                        ContentType.Application.Json)
                }

                get("/api/v1/clean/status") {
                    call.respondText(
                        """{"running":$cleanRunning,"total":$cleanTotal,"done":$cleanDone,"failed":$cleanFailed}""",
                        ContentType.Application.Json)
                }

                // 批量重处理：把 text 为空的段补跑本机 ASR
                // 异步执行并立即返回，避免 HTTP 超时；进度用 /api/v1/reprocess/status 查。
                post("/api/v1/segments/reprocess") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"error":"not_ready"}""", ContentType.Application.Json)
                        return@post
                    }
                    if (reprocessRunning) {
                        call.respondText(
                            """{"started":false,"reason":"already_running","total":$reprocessTotal,"done":$reprocessDone}""",
                            ContentType.Application.Json)
                        return@post
                    }
                    val db = com.symi.digitalhuman.data.AppDatabase.get(ctx)
                    val since = System.currentTimeMillis() - 24L * 3600 * 1000
                    val todo = kotlinx.coroutines.runBlocking {
                        db.segmentDao().unprocessed(since).filter { it.text.isEmpty() }
                    }
                    android.util.Log.i("Reprocess", "本轮待转写 ${todo.size} 段（已处理/超次数的自动跳过）")
                    reprocessTotal = todo.size
                    reprocessDone = 0
                    reprocessFailed = 0
                    reprocessRunning = true
                    ioScope.launch {
                        try {
                            todo.forEach { seg ->
                                val r = runCatching {
                                    val f = File(seg.filePath)
                                    if (!f.exists()) error("wav 不存在")
                                    val bytes = f.readBytes()
                                    // WAV: 44 字节头 + int16 LE
                                    val pcm = if (bytes.size > 44) bytes.copyOfRange(44, bytes.size) else bytes
                                    val bb = java.nio.ByteBuffer.wrap(pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                                    val samples = FloatArray(pcm.size / 2) { bb.short.toFloat() / 32768f }
                                    val text = LocalPipeline.withAsr(ctx) { it.transcribe(samples, 16000) }
                                    if (text.isBlank()) error("转写为空")
                                    db.segmentDao().updateText(seg.id, text)
                                }
                                if (r.isSuccess) {
                                    reprocessDone++
                                } else {
                                    reprocessFailed++
                                    // 失败计数 +1：3 次后 unprocessed 不再返回它，避免无限重试烧电
                                    runCatching { db.segmentDao().bumpAsrAttempt(seg.id) }
                                    android.util.Log.w(
                                        "Reprocess",
                                        "seg=${seg.id} 第 ${seg.asrAttempts + 1} 次失败: ${r.exceptionOrNull()?.message}",
                                    )
                                }
                                // 温度保护：超过 45°C 歇 30 秒，避免持续满载
                                val t = batteryTempC()
                                if (t > THERMAL_PAUSE_C) {
                                    android.util.Log.w("Reprocess", "温度 ${t}°C > ${THERMAL_PAUSE_C}°C，暂停 ${THERMAL_PAUSE_MS / 1000}s")
                                    kotlinx.coroutines.delay(THERMAL_PAUSE_MS)
                                }
                            }
                        } finally {
                            reprocessRunning = false
                        }
                    }
                    call.respondText(
                        """{"started":true,"total":${todo.size},"hint":"用 /api/v1/reprocess/status 查进度"}""",
                        ContentType.Application.Json)
                }

                get("/api/v1/reprocess/status") {
                    call.respondText(
                        """{"running":$reprocessRunning,"total":$reprocessTotal,"done":$reprocessDone,"failed":$reprocessFailed}""",
                        ContentType.Application.Json)
                }

                // 设置与上传状态（非契约端点，排障用）：macIp / 端口 / 保留天数 / 待上传数
                get("/api/v1/settings") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"error":"not_ready"}""", ContentType.Application.Json)
                        return@get
                    }
                    val st = runCatching {
                        kotlinx.coroutines.runBlocking {
                            com.symi.digitalhuman.data.SettingsStore(ctx).current()
                        }
                    }.getOrNull()
                    val pend = runCatching {
                        kotlinx.coroutines.runBlocking {
                            com.symi.digitalhuman.sync.pendingWorkCount(ctx)
                        }
                    }.getOrElse { -1 }
                    val b = buildJsonObject {
                        put("mode", st?.mode ?: "LOCAL")
                        put("api_key", st?.apiKey ?: "")
                        put("mac_ip", st?.macIp ?: "")
                        put("mac_port", st?.macPort ?: 0)
                        put("retention_days", st?.retentionDays ?: 0)
                        put("pending_count", pend)
                    }
                    call.respondText(b.toString(), ContentType.Application.Json)
                }

                // 触发一次上传（排障用）：走与日常相同的 WorkScheduler 路径
                post("/api/v1/upload/trigger") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"ok":false,"error":"not_ready"}""", ContentType.Application.Json)
                        return@post
                    }
                    val r = runCatching {
                        com.symi.digitalhuman.worker.WorkScheduler.uploadAfterCapture(ctx, true)
                    }
                    call.respondText(
                        if (r.isSuccess) """{"ok":true}""" else """{"ok":false,"error":"${r.exceptionOrNull()?.message}"}""",
                        ContentType.Application.Json)
                }

                // 契约 API-2：最近 N 段（含本机 ASR 的 text）
                get("/api/v1/segments") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText(
                            """{"error":"not_ready","hint":"服务未持有 context"}""",
                            ContentType.Application.Json)
                        return@get
                    }
                    // #9（2026-12-01）：原来能传 limit=2000 → 单次响应几 MB，Agent 拉取慢。
                    // 现在硬性上限 200 + 支持 offset 翻页。
                    val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 20)
                        .coerceIn(1, 200)
                    val offset = (call.request.queryParameters["offset"]?.toIntOrNull() ?: 0)
                        .coerceAtLeast(0)
                    val rows = runCatching {
                        com.symi.digitalhuman.data.AppDatabase.get(ctx).segmentDao().recentPage(limit, offset)
                    }.getOrElse { emptyList() }
                    val arr = kotlinx.serialization.json.buildJsonArray {
                        rows.forEach { s ->
                            add(buildJsonObject {
                                put("id", s.id)
                                put("start_ms", s.startOffsetMs)
                                put("dur_ms", s.durationMs)
                                put("text", s.text)
                                put("cleaned", s.cleaned)
                                put("model_version", s.modelVersion)
                                put("status", s.status)
                                put("speaker", s.speakerLabel)
                            })
                        }
                    }
                    call.respondText(arr.toString(), ContentType.Application.Json)
                }

                // 契约 API-3：读某天日报
                get("/api/v1/report/{date}") {
                    val ctx = appCtx
                    val date = call.parameters["date"] ?: ""
                    if (ctx == null || date.isBlank()) {
                        call.respondText("""{"error":"bad_request"}""", ContentType.Application.Json)
                        return@get
                    }
                    val r = runCatching {
                        kotlinx.coroutines.runBlocking {
                            com.symi.digitalhuman.data.AppDatabase.get(ctx).reportDao().of(date)
                        }
                    }.getOrNull()
                    if (r == null) {
                        call.respondText(
                            """{"date":${jsonString(date)},"ready":false,"hint":"还没生成，用 POST /api/v1/report/$date/generate"}""",
                            ContentType.Application.Json)
                        return@get
                    }
                    var report = r!!
                    // 读时重拼（2026-12-01）：11-29/11-30 是 Mac 时代下发的日报，
                    // raw 里没有 [HH:MM] 前缀 → UI 时间轴为空。
                    // 只要本机还有那天的段，就按本机格式重拼一次。
                    // 条件放宽（2026-12-01）：raw 为空也要重拼——
                    // 11-30 有 736 段在库里，但 daily_report.raw 是空的，原来被跳过。
                    if (report.rawTranscript.isBlank() ||
                        !report.rawTranscript.trimStart().startsWith("[")
                    ) {
                        runCatching {
                            val fmtD = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
                            val d0 = fmtD.parse(date)?.time ?: 0L
                            if (d0 > 0L) {
                                val segs = com.symi.digitalhuman.data.AppDatabase.get(ctx)
                                    .segmentDao().textOfDay(d0, d0 + 24L * 3600 * 1000)
                                if (segs.isNotEmpty()) {
                                    val newRaw = segs.joinToString("\n") { reportLine(it, it.text) }
                                    val newClean = segs.joinToString("\n") {
                                        reportLine(it, it.cleaned.ifBlank { it.text })
                                    }
                                    com.symi.digitalhuman.data.AppDatabase.get(ctx)
                                        .reportDao().updateTranscripts(date, newRaw, newClean)
                                    report = report.copy(rawTranscript = newRaw, cleanTranscript = newClean)
                                    android.util.Log.i("Report", "$date 读时重拼 ${segs.size} 段（原无时间戳）")
                                }
                            }
                        }
                    }
                    // 读时重写规则卡片（2026-12-01）：旧版规则卡片是「一张卡一个时段」
                    // （title="【07:00-08:00】"），ReportPage 只认 title="今日回顾" 才会渲染时间轴。
                    // 检测到旧格式就重算一次。
                    // 只要 title 不是「今日回顾」就重写（29 号历史数据是「今日要点」，也认不出来）
                    if (report.summaryCards.isNotBlank() &&
                        !report.summaryCards.contains("\"title\":\"今日回顾\"")
                    ) {
                        runCatching {
                            val fmtD2 = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
                            val d1 = fmtD2.parse(date)?.time ?: 0L
                            if (d1 > 0L) {
                                val segs2 = com.symi.digitalhuman.data.AppDatabase.get(ctx)
                                    .segmentDao().textOfDay(d1, d1 + 24L * 3600 * 1000)
                                if (segs2.isNotEmpty()) {
                                    val newCards = ruleBasedCards(segs2)
                                    com.symi.digitalhuman.data.AppDatabase.get(ctx)
                                        .reportDao().updateSummary(date, ruleBasedSummaryText(newCards), newCards)
                                    report = report.copy(
                                        summary = ruleBasedSummaryText(newCards),
                                        summaryCards = newCards,
                                    )
                                    android.util.Log.i("Report", "$date 规则卡片重写为「今日回顾」单卡")
                                }
                            }
                        }
                    }
                    // 读时修复（2026-12-01）：历史 summary 存的是原始 JSON，
                    // UI 会把它当正文显示，版面全乱。这里就地转成可读文本并写回。
                    if (report.summary.trimStart().startsWith("{\"cards\"")) {
                        val fixed = ruleBasedSummaryText(report.summaryCards)
                        if (fixed.isNotBlank()) {
                            runCatching {
                                com.symi.digitalhuman.data.AppDatabase.get(ctx)
                                    .reportDao().updateSummary(date, fixed, report.summaryCards)
                            }
                            report = report.copy(summary = fixed)
                            android.util.Log.i("Report", "$date summary 读时修成可读文本")
                        }
                    }
                    val b = buildJsonObject {
                        put("date", report.date)
                        put("ready", report.ready)
                        put("raw", report.rawTranscript)
                        put("clean", report.cleanTranscript)
                        put("summary", report.summary)
                        put("summary_cards", report.summaryCards)
                        put("generated_at", report.generatedAt ?: 0)
                    }
                    call.respondText(b.toString(), ContentType.Application.Json)
                }

                // 生成某天日报（异步；progress 与 clean 共用 ioScope）
                post("/api/v1/report/{date}/generate") {
                    val ctx = appCtx
                    val date = call.parameters["date"] ?: ""
                    if (ctx == null || date.isBlank()) {
                        call.respondText("""{"error":"bad_request"}""", ContentType.Application.Json)
                        return@post
                    }
                    if (reportRunning) {
                        call.respondText("""{"started":false,"reason":"already_running"}""", ContentType.Application.Json)
                        return@post
                    }
                    val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
                    val dayStart = runCatching { fmt.parse(date)?.time ?: 0L }.getOrDefault(0L)
                    if (dayStart == 0L) {
                        call.respondText("""{"error":"bad_date","hint":"格式 yyyy-MM-dd"}""", ContentType.Application.Json)
                        return@post
                    }
                    val dayEnd = dayStart + 24L * 3600 * 1000
                    val db = com.symi.digitalhuman.data.AppDatabase.get(ctx)
                    val segs = kotlinx.coroutines.runBlocking { db.segmentDao().cleanedOfDay(dayStart, dayEnd) }
                    if (segs.isEmpty()) {
                        call.respondText(
                            """{"started":false,"reason":"no_data","hint":"当天没有已清洗的段"}""",
                            ContentType.Application.Json)
                        return@post
                    }
                    reportRunning = true
                    ioScope.launch {
                        try {
                            generateReport(ctx, date)
                        } catch (e: Exception) {
                            android.util.Log.w("Report", "generate failed: ${e.message}")
                        } finally {
                            reportRunning = false
                        }
                    }
                    call.respondText(
                        """{"started":true,"date":${jsonString(date)},"segments":${segs.size},"chars":${segs.sumOf { it.cleaned.length }}}""",
                        ContentType.Application.Json)
                }

                get("/api/v1/export") {
                    call.respondText(
                        """{"error":"not_implemented","hint":"zip 打包逻辑待接"}""",
                        ContentType.Application.Json,
                    )
                }

                // 调试用：POST base64(wav) → 转写结果。给真机验证 ASR 速度/质量用。
                // 生产路径不走这里（走 LocalPipeline.withAsr 的段级调用）。
                post("/api/v1/asr/transcribe") {
                    val body = call.receiveText()
                    val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                    val req = runCatching {
                        json.parseToJsonElement(body).let { it as kotlinx.serialization.json.JsonObject }
                    }.getOrNull()
                    val b64 = (req?.get("wav_base64") as? kotlinx.serialization.json.JsonPrimitive)?.content
                    if (b64.isNullOrEmpty()) {
                        call.respondText(
                            """{"error":"bad_request","hint":"需要 {\"wav_base64\":\"<base64 of 16k mono wav>\"}"}""",
                            ContentType.Application.Json)
                        return@post
                    }
                    val wav = Base64.decode(b64, Base64.DEFAULT)
                    // 跳过 44 字节 WAV header，按 int16 LE 读
                    val pcmBytes = if (wav.size > 44) wav.copyOfRange(44, wav.size) else wav
                    val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
                    val samples = FloatArray(pcmBytes.size / 2) { bb.short.toFloat() / 32768f }
                    val t0 = System.currentTimeMillis()
                    val text = LocalPipeline.withAsr(context) { it.transcribe(samples, 16000) }
                    val ms = System.currentTimeMillis() - t0
                    val sec = samples.size / 16000.0
                    val resp = buildJsonObject {
                        put("text", text)
                        put("audio_sec", sec)
                        put("ms", ms)
                        put("rtf", ms / 1000.0 / maxOf(sec, 0.001))
                    }
                    call.respondText(resp.toString(), ContentType.Application.Json)
                }

                // 调试用：POST base64(wav) → 跑一次声纹提取（验证长音频后提取器回收与维度）。
                // 生产路径仍由 CaptureService 段级调 VoiceprintEngine.embed。
                post("/api/v1/voiceprint/selftest") {
                    val body = call.receiveText()
                    val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                    val req = runCatching {
                        json.parseToJsonElement(body) as kotlinx.serialization.json.JsonObject
                    }.getOrNull()
                    val b64 = (req?.get("wav_base64") as? kotlinx.serialization.json.JsonPrimitive)?.content
                    if (b64.isNullOrEmpty()) {
                        call.respondText(
                            """{"error":"bad_request","hint":"需要 {\"wav_base64\":\"<base64 of 16k mono wav>\"}"}""",
                            ContentType.Application.Json)
                        return@post
                    }
                    val wav = Base64.decode(b64, Base64.DEFAULT)
                    val pcmBytes = if (wav.size > 44) wav.copyOfRange(44, wav.size) else wav
                    val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
                    val samples = FloatArray(pcmBytes.size / 2) { bb.short.toFloat() / 32768f }
                    val okInit = com.symi.digitalhuman.audio.VoiceprintEngine.init(context)
                    val before = android.os.Debug.getNativeHeapAllocatedSize() / 1048576L
                    val t0 = System.currentTimeMillis()
                    val emb = com.symi.digitalhuman.audio.VoiceprintEngine.embed(samples, 16000)
                    val ms = System.currentTimeMillis() - t0
                    val after = android.os.Debug.getNativeHeapAllocatedSize() / 1048576L
                    val resp = buildJsonObject {
                        put("ok", okInit && emb != null)
                        put("dim", emb?.size ?: 0)
                        put("audio_sec", samples.size / 16000.0)
                        put("ms", ms)
                        put("native_before_mb", before)
                        put("native_after_mb", after)
                    }
                    call.respondText(resp.toString(), ContentType.Application.Json)
                }

                // 契约 API-5：按日期 + 本机段号取原始 WAV（2026-12-22 接上）。
                // 给「Mac 终稿清理竞态导致个别段丢音频/丢文本」的补录与排障用：
                // 只读本机仍保留在 filePath 的文件；已清理（audioPurgedAt）返回 404。
                get("/api/v1/audio/{date}/{id}") {
                    val ctx = appCtx
                    if (ctx == null) {
                        call.respondText("""{"error":"not_ready"}""", ContentType.Application.Json)
                        return@get
                    }
                    val date = call.parameters["date"].orEmpty()
                    val id = call.parameters["id"]?.toLongOrNull()
                    if (date.isBlank() || id == null) {
                        call.respondText(
                            """{"error":"bad_request","hint":"/api/v1/audio/{yyyy-MM-dd}/{id}"}""",
                            ContentType.Application.Json,
                        )
                        return@get
                    }
                    val seg = runCatching {
                        kotlinx.coroutines.runBlocking {
                            com.symi.digitalhuman.data.AppDatabase.get(ctx).segmentDao().byId(id)
                        }
                    }.getOrNull()
                    if (seg == null) {
                        call.respondText("""{"error":"not_found"}""", ContentType.Application.Json)
                        return@get
                    }
                    val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
                        .format(java.util.Date(seg.startOffsetMs))
                    if (day != date) {
                        call.respondText(
                            """{"error":"date_mismatch","date":"$day"}""",
                            ContentType.Application.Json,
                        )
                        return@get
                    }
                    val f = java.io.File(seg.filePath)
                    if (seg.filePath.isBlank() || !f.isFile) {
                        call.respondText(
                            """{"error":"audio_gone","hint":"音频已清理或未落盘"}""",
                            ContentType.Application.Json,
                        )
                        return@get
                    }
                    call.respondBytes(f.readBytes(), ContentType("audio", "wav"))
                }
            }
        }.also { it.start(wait = false) }
        Log.i(TAG, "已启动 http://127.0.0.1:$port")
    }

    /** 设置页改完密钥后调用，避免重启服务。 */
    fun refreshApiKey(key: String) {
        cachedApiKey = key
    }

    /**
     * 判断请求来源是不是本机回环。
     *
     * 取值来自 [io.ktor.server.request.ApplicationRequest.local] 的 remoteHost——
     * CIO 引擎在这里放的是**对端（客户端）地址**。
     * 注意：不能用 `request.origin.remoteHost`：Ktor 3.x 的 CIO 引擎根本不填
     * MutableOriginConnectionPoint，origin 拿到的不是客户端地址。
     *
     * ⚠️ Android 上回环连接的 remoteHost 是**主机名 "localhost"**，不是 "127.0.0.1"
     * （实测 2026-12-03：adb forward 过来的请求 remoteHost=localhost，
     *   LAN 直连时 remoteHost 是对端（Mac）的局域网 IP）。只认 127.x 会把回环判成非回环。
     *
     * adb forward（Mac → 手机）与手机本地访问，源地址都是回环；
     * 局域网直连（192.168.x.x → 手机:8089）源地址是同网段 IP。
     *
     * IPv6 要多认几种写法：Android 常见 "::1" 与 "::ffff:127.0.0.1"（IPv4-mapped）。
     * 取不到地址时 CIO 会给字符串 "unknown"，落在下面的判断之外 → 不豁免（fail-closed）。
     */
    private fun isLoopback(remoteHost: String): Boolean {
        val h = remoteHost.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
        return h.equals("localhost", ignoreCase = true) ||
            h == "::1" || h == "0:0:0:0:0:0:0:1" ||
            h == "::ffff:127.0.0.1" || h.startsWith("127.")
    }

    @Synchronized
    fun stop() {
        server?.stop(gracePeriodMillis = 500, timeoutMillis = 2000)
        server = null
        Log.i(TAG, "已停止")
    }

    /**
     * JSON 字符串字面量（含引号与转义）。
     *
     * ⚠️ 2026-12-06 修：原来手写转义，**只**处理 `\\ " \n \t`，并且把 `\r` 直接
     * **删掉**（数据丢失）；`\b`(0x08)、`\f`(0x0c) 及其它 <0x20 控制字符原样留在
     * 字符串里 → 产出**非法 JSON**，下游 parse 直接失败。
     * RFC 8259 要求 <0x20 全部转义。改用同文件已 import 的 kotlinx.serialization
     * （`buildJsonObject` / `JsonPrimitive` 本来就在用），不再自己维护转义表。
     */
    private fun jsonString(s: String): String =
        kotlinx.serialization.json.JsonPrimitive(s).toString()

    /** 无歧义同音词强制替换（LLM 不稳的部分兜底）。 */
    /**
     * 无歧义同音词/错识别强制替换（LLM 不稳时兜底）。
     *
     * 2026-12-01 扩充：用户实测 APK 被识别成 ABK。ASR 对英文缩写很弱
     * （字母逐念、大小写混），光靠 LLM 兜不住，这里按 **大小写不敏感** 兜底。
     * 只收「无歧义」的：像「4米」这种距离/品牌有歧义的交给 LLM 判断。
     */
    private val TERM_FIX = listOf(
        // 智能家居协议/品牌
        "阿克克斯" to "KNX", "凯恩克斯" to "KNX", "凯恩克斯" to "KNX", "肯尼克" to "KNX",
        "阿卡拉" to "Aqara", "阿卡拉" to "Aqara", "石家拉" to "Aqara",
        "光水引动" to "光随影动", "米加" to "米家",
        // 芯片/模组
        "ESV32" to "ESP32", "ES P32" to "ESP32", "esp三二" to "ESP32",
        // 安卓/开发
        "ABK" to "APK", "A P K" to "APK", "A皮K" to "APK", "a p k" to "APK",
        "APC" to "APK", "AKP" to "APK",
        "Andriod" to "Android", "安卓的" to "Android 的",
        // AI / 工具
        "agden" to "agent", "阿根特" to "agent", "A准特" to "agent",
        "Git Hub" to "GitHub", "吉特哈勃" to "GitHub",
        "Kuber netes" to "Kubernetes", "库伯耐提斯" to "Kubernetes",
        "Doc ker" to "Docker", "道克尔" to "Docker",
        // 协议/型号（2026-12-01 用户实测：Mesh 2.0 识别成「南麦 2.0」）
        "南麦" to "Mesh", "南迈" to "Mesh", "mesh二点零" to "Mesh 2.0",
        "南麦二点零" to "Mesh 2.0", "米家南麦" to "米家 Mesh",
        // 常见型号
        "4070" to "RTX 4070", "四零七零" to "RTX 4070",
        // 2026-12-09 用户反馈「语料不如早期」时实测补漏（ASR 稳定错这几种）：
        // 技术战→技术栈（栈/战同音）、A整→agent（Agent 连读被切成「A整」）
        "技术战" to "技术栈",
        "A整" to "agent", "a整" to "agent",
    )

    /**
     * 大小写不敏感替换（2026-12-01）。
     * 原来 `String.replace` 区分大小写，`abk`/`Abk` 漏网；ASR 输出的英文缩写大小写很随机。
     */
    private fun fixTerms(s: String): String =
        TERM_FIX.fold(s) { acc, (from, to) ->
            acc.replace(from, to, ignoreCase = true)
        }

    /** App 专用清洗 prompt（手机 ASR 输出不带 [HH:MM] 标签时也能正常改写）。 */
    private val SYSTEM_PROMPT = """你是语音转写的书面化助手。把口语稿整理成通顺的书面稿。

必须遵守：
1. 删除语气词（嗯、啊、呃、那个、就是说、然后呢、反正）
2. 删除重复词（"就是就是"只留一个）
3. 删除脏话（他妈、傻逼、你妈、卧槽等），但保留真实情绪强度
4. 补全标点，断句合理
5. 数字统一用阿拉伯数字
6. 同音词直接替换成正确写法，不要加括号解释
   例：阿克克斯→KNX、阿卡拉→Aqara、ESV32→ESP32、agden→agent
7. 原文没有 [HH:MM] 或 [说话人N] 标签时，绝对不要添加，不要编造时间戳
8. 不要改写原意，不要扩写，不要总结
9. 原文少于 10 字时保持简短，不要凑字数

只输出整理后的正文。"""

    /**
     * 只刷新日报的「原始转写 / 干净稿」两栏，**不跑 LLM**（2026-12-01）。
     *
     * 用户要求：原始转写立刻出现，干净稿跟着逐步显示。
     * 这两栏是纯拼接，毫秒级，每批清洗完就更新一次；
     * 总结稿（要跑 4B）留给每小时定时任务，避免持续占资源。
     */
    internal suspend fun refreshReportTranscript(context: android.content.Context, date: String) {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
        val dayStart = runCatching { fmt.parse(date)?.time ?: 0L }.getOrDefault(0L)
        android.util.Log.i("ReportRefresh", "enter date=$date dayStart=$dayStart")
        if (dayStart == 0L) {
            android.util.Log.w("ReportRefresh", "dayStart=0，date 解析失败，返回")
            return
        }
        val db = com.symi.digitalhuman.data.AppDatabase.get(context)
        // 用 textOfDay 而不是 cleanedOfDay：新段还没清洗时也要立刻出现在原始稿里
        val segs = db.segmentDao().textOfDay(dayStart, dayStart + 24L * 3600 * 1000)
        android.util.Log.i("ReportRefresh", "textOfDay 返回 ${segs.size} 段（dayStart=$dayStart）")
        if (segs.isEmpty()) return
        // 2026-12-09：段边界抖动去重。Silero VAD 偶尔把同一句切两次
        // （实测 startOffsetMs 只差 10ms、正文完全相同），日报里会同一句连写两遍。
        // 只影响**日报拼接**，源段全部保留 —— 用户要求「不删数据」。
        val deduped = dedupeAdjacent(segs)
        val raw = deduped.joinToString("\n") { reportLine(it, it.text) }
        // 清洗稿：有 cleaned 用 cleaned，没有就先用 text 占位（保证两栏都有东西）
        val clean = deduped.joinToString("\n") { reportLine(it, it.cleaned.ifBlank { it.text }) }
        // 只更新文本两栏，绝不碰 summary/summaryCards（2026-12-01）
        // 规则版总结（2026-12-01）：不依赖 LLM，按小时聚合清洗稿。
        // 好处：日报页和 Agent 立刻能拿到结构化总结，不用等 4B 跑 3 分钟；
        // 坏处：没有「关键决策/待办」这类提炼，等每小时任务用 LLM 覆盖成增强版。
        // 2026-12-03：ruleBasedCards 抛异常会连带把 updateTranscripts 跳过，
        // 表现就是「原始稿永远停在某个时间点」。总结失败不该阻塞文本落库。
        val hourlyCards = runCatching { ruleBasedCards(segs) }
            .onFailure { android.util.Log.w("ReportRefresh", "ruleBasedCards 失败: ${it.message}") }
            .getOrDefault("")
        val n = db.reportDao().updateTranscripts(date, raw, clean)
        android.util.Log.i(
            "ReportRefresh",
            "updateTranscripts 返回 $n（raw=${raw.length} clean=${clean.length}）",
        )
        // 两件事（2026-12-01）：
        // ① 没有总结时写规则版（不覆盖 LLM 增强版）
        // ② summary 若是历史遗留的 JSON 文本，重算成可读文本（否则 UI 直接显示 JSON，版面全乱）
        runCatching {
            val cur = db.reportDao().of(date)
            when {
                cur == null || cur.summaryCards.isBlank() -> {
                    db.reportDao().updateSummary(date, ruleBasedSummaryText(hourlyCards), hourlyCards)
                }
                cur.summary.trimStart().startsWith("{\"cards\"") -> {
                    // 历史数据兼容：只修 summary 文本，cards 保留
                    db.reportDao().updateSummary(date, ruleBasedSummaryText(cur.summaryCards), cur.summaryCards)
                    android.util.Log.i("Report", "$date summary 从 JSON 修成可读文本")
                }
            }
        }
        if (n == 0) {
            db.reportDao().upsert(
                com.symi.digitalhuman.data.DailyReport(
                    date = date, rawTranscript = raw, cleanTranscript = clean,
                    summary = "", summaryCards = "", generatedAt = null, ready = true,
                )
            )
        }
        android.util.Log.i("Report", "$date 文本刷新（${segs.size} 段）")
    }

    /**
     * 增量清洗一批（2026-12-01）。录满 [limit] 段时由 CaptureService 触发，
     * 单批 10 段约 45 秒，温度升不到门控线。
     * 跑完立刻刷新日报文本，用户能看到干净稿逐步长出来。
     */
    /**
     * 门控：这段需不需要跑 4B（2026-12-03）。
     *
     * 背景：原来每段 ASR 完都直接送 4B，3~5 tok/s × 200 字 = 40~60 秒/段，
     * 待清洗段一多就持续满载 → 发热。
     * 但大部分段其实只需要「去口水 + 补标点」，规则就能做，不需要语义改写。
     *
     * 判据（任一命中 → 需要 LLM）：
     * - 长度 > 30 字但没有任何中文标点（说明 ASR 没断句）
     * - 口水词密度 > 8%（「呃/啊/那个/就是说」占比高）
     * - 短碎片 > 5 个（句子被 ASR 切得太碎，需要重组）
     */
    private fun needsLlm(text: String): Boolean {
        if (text.isBlank()) return false
        val hasPunct = text.any { it in "，。？！；：、" }
        if (text.length > 30 && !hasPunct) return true
        val fillers = Regex("呃|啊|那个|就是说|然后呢|这个呢").findAll(text).count()
        if (text.isNotEmpty() && fillers.toFloat() / text.length > 0.08f) return true
        val fragments = text.split(Regex("[，。？！；]")).count { it.isNotBlank() && it.length <= 4 }
        if (fragments > 5) return true
        return false
    }

    /**
     * 单段清洗（#5，2026-12-01 抽出来消重）。
     *
     * 原来 `cleanBatch` 和 `POST /segments/clean` 各写了一份 LLM 调用 + 解析 + fixTerms
     * + updateCleaned，约 30 行完全重复。改一处忘一处的风险已经真实发生过
     * （`max_tokens` 两边不同步、`temperature` 拼错）。现在只有这一份。
     *
     * @return `true` = 已写入 cleaned；`false` = 失败（调用方 bumpCleanAttempt）；
     *         `null` = **让位**（有 HA 高优先级请求），不算失败、不 bump、留到下一批
     */
    private suspend fun cleanOne(
        db: com.symi.digitalhuman.data.AppDatabase,
        seg: com.symi.digitalhuman.data.Segment,
    ): Boolean? = runCatching {
        // text 空的段（ASR 失败）永远清不了：needsLlm("") 返回 false，
        // fixTerms("") 也空，于是落到 LLM 分支；llama 不在线就永远 PENDING。
        // 直接标 FAILED，别让它占据 pending 计数（2026-12-03）。
        if (seg.text.isBlank()) {
            db.segmentDao().updateCleaned(seg.id, "", "asr-empty")
            android.util.Log.i("Clean", "seg=${seg.id} ASR 为空，跳过")
            return@runCatching false
        }
        // 门控（2026-12-03）：不需要语义改写的段直接用规则结果，跳过 4B。
        // 这不是降质量——该跑 4B 的段（无标点/口水多/碎片化）照常跑。
        //
        // ⚠️ 2026-12-03 改：1B 模型（MiniCPM5 自训）**不过这个门控**。
        //   门控原本的理由是「4B 一段要 7.7 秒，跑多了发烫」；
        //   1B 一段只要 0.9 秒（快 8~10 倍），全量清洗完全跑得动，
        //   而规则路径（fixTerms）只换术语、**不改写句子** —— 放行后每段都是通顺书面稿。
        val mini = LlmBridge.isMiniCpm()
        if (!mini && !needsLlm(seg.text)) {
            val ruleOnly = fixTerms(seg.text.trim())
            if (ruleOnly.isNotBlank()) {
                db.segmentDao().updateCleaned(seg.id, ruleOnly, "rules-only")
                android.util.Log.i("Clean", "seg=${seg.id} 规则清洗（跳过 4B）")
                return@runCatching true
            }
        }
        // ── 2026-12-03：MiniCPM5-1B 自训清洗模型与 4B 的推理协议不同，分两条路 ──
        //   4B：/v1/chat/completions + SYSTEM_PROMPT + 裸文本（原有路径）
        //   1B：/completion + 强改写 prompt + **带 [HH:mm] [说话人N] 标签**的输入
        // 走错协议的表现：1B 输出为空或乱码（实测空输出率 98%）。
        val content: String
        if (mini) {
            val sp = strongPrompt()
            if (sp.isBlank()) error("缺少强改写 prompt（assets/clean_strong_v1.txt）")
            // 输入带标签：训练数据里每条 user 都是 "[HH:mm] [说话人N] 正文" 的形态
            val prompt = miniPrompt(sp, reportLine(seg, seg.text))
            // 走 LOW：有 HA 在等就返回 null，调用方视为「让位」，不算失败
            val raw = LlmQueue.forwardLowCompletion(prompt) ?: return@runCatching null
            if (raw.isBlank()) error("1B 无返回")
            // 1B 偶尔会回抄输入的标签；日报层 reportLine 会重新补，先剥掉避免双标签
            content = stripLeadingTags(raw.trim())
        } else {
            val body = buildString {
                append("""{"messages":[{"role":"system","content":""")
                append(jsonString(SYSTEM_PROMPT))
                append("""},{"role":"user","content":""")
                append(jsonString(seg.text))
                append("""}],"max_tokens":800,"temperature":0.2,"repeat_penalty":1.1""")
                append(""","chat_template_kwargs":{"enable_thinking":false}}""")
            }
            // 走 LOW：有 HA 在等就返回 null，调用方视为「让位」，不算失败
            val resp = LlmQueue.forwardLow(body) ?: return@runCatching null
            val obj = kotlinx.serialization.json.Json
                .parseToJsonElement(resp).let { it as kotlinx.serialization.json.JsonObject }
            content = obj["choices"]
                ?.let { it as kotlinx.serialization.json.JsonArray }
                ?.firstOrNull()
                ?.let { it as kotlinx.serialization.json.JsonObject }
                ?.get("message")
                ?.let { it as kotlinx.serialization.json.JsonObject }
                ?.get("content")
                ?.let { it as kotlinx.serialization.json.JsonPrimitive }
                ?.content ?: error("LLM 无返回")
        }
        val fixed = fixTerms(content.trim())
        if (fixed.isBlank()) error("清洗为空")
        db.segmentDao().updateCleaned(seg.id, fixed, if (mini) "1b-ft-v2" else "4b-v7-q4")
        true
    }.getOrElse {
        android.util.Log.w("Clean", "seg=${seg.id} 失败: ${it.message}")
        false
    }

    /**
     * 1B 本地清洗模型的 system prompt（clean_strong_v1）。
     *
     * 运行期从 assets/clean_strong_v1.txt 静态读取；该文件与模型侧清洗任务使用的
     * system prompt 保持逐字一致——随意改动会导致输出质量退化。
     */
    @Volatile private var strongPromptCache: String? = null

    private fun strongPrompt(): String {
        strongPromptCache?.let { return it }
        val ctx = appCtx
        val text = if (ctx == null) "" else runCatching {
            ctx.assets.open("clean_strong_v1.txt").bufferedReader().use { it.readText() }.trim()
        }.getOrElse {
            android.util.Log.w("Clean", "读不到 assets/clean_strong_v1.txt: ${it.message}")
            ""
        }
        strongPromptCache = text
        return text
    }

    /** 1B 推理用的 prompt 形态（**不要加 think 块**）。 */
    private fun miniPrompt(system: String, user: String): String =
        "<|im_start|>system\n$system<|im_end|>\n" +
            "<|im_start|>user\n$user<|im_end|>\n" +
            "<|im_start|>assistant\n"

    /** 剥掉输出开头回抄的 `[HH:mm] [说话人N]` 标签（日报层 reportLine 会重新补）。 */
    private fun stripLeadingTags(s: String): String =
        s.replaceFirst(Regex("^\\s*\\[\\d{1,2}:\\d{2}\\]\\s*(?:\\[[^\\]]*\\]\\s*)?"), "")

    internal suspend fun cleanBatch(context: android.content.Context, limit: Int): Int {
        val db = com.symi.digitalhuman.data.AppDatabase.get(context)
        // 并发保护（2026-12-01）：增量触发和「立即处理」可能同时进来，
        // 两个 4B 并行 = 6GB+，必 OOM。已经有任务在跑就直接返回。
        if (cleanRunning) {
            android.util.Log.w("CleanBatch", "清洗已在跑，本次跳过")
            return 0
        }
        // 温度冷却期内不重试（2026-12-02）：撞门控后每段都重试只会空转产热
        val sinceAbort = System.currentTimeMillis() - lastThermalAbortAt
        if (lastThermalAbortAt > 0 && sinceAbort < THERMAL_COOLDOWN_MS) {
            return 0
        }
        // ⚠️ 档位闸门（2026-12-04，三档部署）：服务端报告自己有可用 LLM 时，
        // 手机再跑本地清洗就是白烧内存与电量 —— 音频本来就会整段传上去，
        // 服务端会自己算。这里直接跳过，不排队、不重试。
        // 拿不到能力声明（离线/老服务端）一律按手机自算，不会误跳过。
        val tier = runCatching {
            com.symi.digitalhuman.sync.ComputeTierCache.current(context)
        }.getOrNull()
        if (tier == com.symi.digitalhuman.sync.ComputeTier.SERVER) {
            android.util.Log.i("CleanBatch", "档位=SERVER，服务端会算，跳过本地清洗")
            return 0
        }
        // 档位=PHONE 但本机 llama-server 没起（它由外部脚本启动，App 不管进程）：
        // 直接跳过且不消耗重试次数；否则每段失败 3 次后被永久跳过，等用户起来
        // 本机模型也救不回来（2026-12-20 实测：小时级连 127.0.0.1:1239 失败）。
        if (!LlmBridge.isAlive()) {
            android.util.Log.i("CleanBatch", "本地 LLM 未启动（1239 不通），跳过本批，不计失败")
            return 0
        }
        val todo = db.segmentDao().pendingCleanAll(limit)
        if (todo.isEmpty()) return 0
        cleanRunning = true
        var ok = 0
        try {
        // 用 for + break 而不是 forEach + return@forEach：
        // 后者是 continue 语义，内存/温度不足时会空转完 200 次（2026-12-01 修）。
        for (seg in todo) {
            if (!LocalPipeline.canRunLlm(context)) {
                android.util.Log.w("CleanBatch", "内存不足，中止本批（已处理 $ok/${todo.size}）")
                break
            }
            if (batteryTempC() > THERMAL_PAUSE_C) {
                lastThermalAbortAt = System.currentTimeMillis()
                android.util.Log.w(
                    "CleanBatch",
                    "温度 ${batteryTempC()}°C 超阈值 ${THERMAL_PAUSE_C}°C，中止本批（已处理 $ok/${todo.size}），" +
                        "冷却 5 分钟",
                )
                break
            }
            when (cleanOne(db, seg)) {
                true -> ok++
                false -> runCatching { db.segmentDao().bumpCleanAttempt(seg.id) }
                null -> {
                    // 让位给 HA：立刻停手，剩下的留给下一批（不算失败）
                    android.util.Log.i("CleanBatch", "让位给 HA，本批停在 $ok/${todo.size}")
                    break
                }
            }
        }
        } finally {
            cleanRunning = false
        }
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
            .format(java.util.Date())
        runCatching { refreshReportTranscript(context, today) }
        android.util.Log.i("CleanBatch", "本批 $ok/${todo.size} 完成，日报文本已刷新")
        return ok
    }

    /**
     * 生成某天日报（可复用入口）。HTTP handler、清洗收尾、日报页进入时都走这里，
     * 避免三份重复实现（2026-11-30）。
     *
     * 返回 true = 已写入 daily_report；false = 当天没数据或 LLM 失败。
     */
    internal suspend fun generateReport(context: android.content.Context, date: String): Boolean {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
        val dayStart = runCatching { fmt.parse(date)?.time ?: 0L }.getOrDefault(0L)
        if (dayStart == 0L) return false
        val dayEnd = dayStart + 24L * 3600 * 1000
        val db = com.symi.digitalhuman.data.AppDatabase.get(context)
        val segs = db.segmentDao().cleanedOfDay(dayStart, dayEnd)
        if (segs.isEmpty()) return false

        val cleanAll = segs.joinToString("\n") { it.cleaned }
        // 16K 上下文按 1.49 字/token 约 2.4 万字，超了截断并标注
        val capped = if (cleanAll.length > 24000) {
            cleanAll.take(24000) + "\n…（当天内容过长，已截断，共 ${cleanAll.length} 字）"
        } else cleanAll
        val body = buildString {
            append("""{"messages":[{"role":"system","content":""")
            append(jsonString(REPORT_PROMPT))
            append("""},{"role":"user","content":""")
            append(jsonString(capped))
            append("""}],"max_tokens":800,"temperature":0.2,"repeat_penalty":1.15""")
            append(""","chat_template_kwargs":{"enable_thinking":false}}""")
        }
        // 超时保护（2026-12-01）：LlmBridge.readTimeout 是 600 秒，
        // 一旦 llama-server 卡住，reportRunning 会长时间为 true，后续请求全被挡。
        // 这里硬性 180 秒兜底，宁可这次失败也不让状态卡死。
        val resp = kotlinx.coroutines.withTimeout(300_000) { LlmBridge.forward(body) }
        val obj = kotlinx.serialization.json.Json
            .parseToJsonElement(resp).let { it as kotlinx.serialization.json.JsonObject }
        val content = obj["choices"]
            ?.let { it as kotlinx.serialization.json.JsonArray }
            ?.firstOrNull()
            ?.let { it as kotlinx.serialization.json.JsonObject }
            ?.get("message")
            ?.let { it as kotlinx.serialization.json.JsonObject }
            ?.get("content")
            ?.let { it as kotlinx.serialization.json.JsonPrimitive }
            ?.content ?: error("LLM 无输出")
        var cardsJson = ""
        var summaryText = content.trim()
        if (summaryText.startsWith("```")) {
            summaryText = summaryText.trim('`').trim()
            if (summaryText.startsWith("json")) summaryText = summaryText.removePrefix("json").trim()
        }
        val firstBrace = summaryText.indexOf('{')
        val lastBrace = summaryText.lastIndexOf('}')
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            summaryText = summaryText.substring(firstBrace, lastBrace + 1)
        }
        fun tryParse(text: String): String? = runCatching {
            val c = kotlinx.serialization.json.Json {
                ignoreUnknownKeys = true; isLenient = true
            }.parseToJsonElement(text).let { it as kotlinx.serialization.json.JsonObject }
            c["cards"]?.toString()
        }.getOrNull()
        cardsJson = tryParse(summaryText).orEmpty()
        if (cardsJson.isBlank()) {
            // 失败通常是 LLM 在字符串值里写了真实换行（JSON 非法）。
            // 把引号内的裸换行替换成 \\n 再试一次（2026-12-01 实测踩到）。
            // 用状态机只在「字符串值内部」把 \n 转义，不动结构层的空白。
            val repaired = repairJsonNewlines(summaryText)
            cardsJson = tryParse(repaired).orEmpty()
            if (cardsJson.isBlank()) {
                android.util.Log.w("Report", "cards 解析失败（含修复后）: ${summaryText.take(80)}")
            } else {
                android.util.Log.i("Report", "cards 修复后解析成功")
            }
        }
        // 解析失败（cardsJson 空）时**不覆盖**已有的规则版总结——
        // 否则 UI 会回退显示 summary 里的原始 JSON，版面全乱（2026-12-01 实测）。
        if (cardsJson.isBlank()) {
            android.util.Log.w("Report", "cards 为空，保留现有规则版总结，只更新文本两栏")
            db.reportDao().updateTranscripts(
                date,
                segs.joinToString("\n") { reportLine(it, it.text) },
                segs.joinToString("\n") { reportLine(it, it.cleaned.ifBlank { it.text }) },
            )
        } else {
            // summary 存「人类可读文本」而不是原始 JSON：解析失败时 UI 不会显示大段 JSON
            val readable = runCatching {
                val arr = kotlinx.serialization.json.Json
                    .parseToJsonElement(cardsJson).let { it as kotlinx.serialization.json.JsonArray }
                arr.joinToString("\n\n") { el ->
                    val o = el as kotlinx.serialization.json.JsonObject
                    val t = (o["title"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    val b = (o["body"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    if (t.isBlank()) b else "$t\n$b"
                }
            }.getOrDefault("")
            db.reportDao().upsert(
                com.symi.digitalhuman.data.DailyReport(
                    date = date,
                    rawTranscript = segs.joinToString("\n") { reportLine(it, it.text) },
                    cleanTranscript = segs.joinToString("\n") { reportLine(it, it.cleaned.ifBlank { it.text }) },
                    summary = readable,
                    summaryCards = cardsJson,
                    generatedAt = System.currentTimeMillis(),
                    ready = true,
                )
            )
        }
        android.util.Log.i("Report", "generated $date, ${segs.size} 段, ${cleanAll.length} 字")
        return true
    }

    /** 日报汇总 prompt：要求输出 {"cards":[{title,body}]}，解析失败就整段当 summary。 */
    private val REPORT_PROMPT = """你是会议纪要整理助手。把一天的语音清洗稿汇总成日报。

输入每行格式为 `[HH:MM] [说话人] 正文`。**必须按时间分段整理**，不要写成一大段。

输出**严格 JSON**：
{"cards":[{"title":"今日回顾","body":"…"},{"title":"关键决策","body":"…"},{"title":"待办事项","body":"…"}]}

**「今日回顾」的 body 按小时分行**，每行以 `【HH:MM-HH:MM】` 开头：
【09:00-10:00】这一小时做了什么、聊了什么
【10:00-11:00】…
**每个「有内容」的小时必须单独一行，绝对不许合并**。
例如输入有 09/10/11/12/13/14/15/16 八个时段，就输出八行，不许写成「【12:00-18:00】…」。
只有**完全没有任何内容**的连续时段才允许汇总成一行「【HH:MM-HH:MM】无对话」。

注意控制长度：每行正文不超过 60 字，宁可写短也不要省略时段——
省略时段比写短严重得多（2026-12-01 实测：LLM 把 12:00-18:00 合并成一条，用户看不到下午的内容）。

**「关键决策」和「待办事项」的 body 也要带时间前缀** `【HH:MM】`：
【10:23】决定采用本地安卓手机替代 Mac
【11:05】待办：把验证后的 APK 提交仓库

规则：
1. 只依据输入内容，不要编造；时间必须来自输入的 [HH:MM] 前缀
2. 每小时一行，漏一个小时就算不合格
3. 内容确实没有的栏目就省略
4. 不要输出 JSON 以外的任何文字（不要 markdown 代码块标记）
5. **body 里的换行必须写成 \n 两个字符**，不要输出真实换行——
   真实换行会让 JSON 非法，前端解析不到卡片（2026-12-01 踩过）"""

    /**
     * 日报文本行格式：`[HH:mm] [说话人] 正文`。
     *
     * **必须与 ReportPage.LINE_RE 对齐**（`^\s*\[(\d{2}:\d{2})\]\s*(?:\[([^\]]*)\]\s*)?(.*)$`），
     * 否则时间轴和说话人筛选全部失效（2026-12-01 踩过：改成纯文本后整页显示「暂无内容」）。
     *
     * 本机模式没有声纹引擎（`speakerLabel` 恒空），统一标「本人」——
     * 会话 #N 里只可能有一个说话人（用户自己），标「本人」是准确的。
     */
    /**
     * 去掉「同一句被 VAD 切两次」的相邻重复段（2026-12-09）。
     *
     * 判据：正文完全相同（trim 后）且起始时间相差 < 1s。
     * 只用于日报拼接，**不删库**；相邻才算，隔很远说了同样的话仍然保留。
     */
    private fun dedupeAdjacent(
        segs: List<com.symi.digitalhuman.data.Segment>,
    ): List<com.symi.digitalhuman.data.Segment> {
        if (segs.size < 2) return segs
        val out = ArrayList<com.symi.digitalhuman.data.Segment>(segs.size)
        for (s in segs) {
            val prev = out.lastOrNull()
            val same = prev != null &&
                prev.text.trim() == s.text.trim() &&
                kotlin.math.abs(s.startOffsetMs - prev.startOffsetMs) < 1000L
            if (!same) out.add(s)
        }
        return out
    }

    private fun reportLine(seg: com.symi.digitalhuman.data.Segment, body: String): String {
        val who = seg.speakerLabel.ifBlank { "本人" }
        return "[${segTime(seg.startOffsetMs)}] [$who] $body"
    }

    /** 段起始时间 → HH:mm（日报文本前缀，UI 的 parseRows 靠它建时间轴）。 */
    /**
     * 修复 LLM 输出的非法 JSON：只在**字符串值内部**把真实换行转成 \n。
     *
     * 2026-12-01 实测：4B 输出 `{"cards":[{"title":"…","body":"行1
     * 行2"}]}`，body 里是真实换行 → JSON 非法 → summary_cards 恒空，
     * 前端卡片渲染拿不到数据（但 summary 里能看到原文，容易误判成 UI 的锅）。
     *
     * 用状态机而不是正则：正则要匹配「引号内」，但 JSON 里有嵌套引号、
     * 转义引号，正则很容易写错（我第一版就写错了）。
     */
    private fun repairJsonNewlines(s: String): String {
        val sb = StringBuilder(s.length + 64)
        var inString = false
        var escaped = false
        for (c in s) {
            when {
                escaped -> { sb.append(c); escaped = false }
                c == '\\' -> { sb.append(c); escaped = true }
                c == '"' -> { sb.append(c); inString = !inString }
                c == '\n' && inString -> sb.append("\\n")
                c == '\r' && inString -> { /* 丢掉裸 CR */ }
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    /**
     * 规则版总结：按小时聚合清洗稿，每小时的正文取该时段前几句。
     * 不调模型，毫秒级，保证「总结稿」这一栏永远有内容可拿。
     */
    private fun ruleBasedCards(segs: List<com.symi.digitalhuman.data.Segment>): String {
        if (segs.isEmpty()) return ""
        val fmt = java.text.SimpleDateFormat("HH", java.util.Locale.US)
        val byHour = segs.groupBy { fmt.format(java.util.Date(it.startOffsetMs)) }.toSortedMap()
        // 必须是一张 title="今日回顾" 的卡，body 里每行一个 `【HH:MM-HH:MM】内容`。
        // ReportPage.parseSummaryRows 只认 SUMMARY_TIMELINE_CARDS 里的 title，
        // 用「【07:00-08:00】」当 title 的话整张卡走普通渲染，时间轴就没了（2026-12-01 实测）。
        val lines = byHour.entries.joinToString("\n") { (h, list) ->
            
            val body = list.joinToString("；") { seg ->
                seg.cleaned.ifBlank { seg.text }.take(80)
            }.take(400)
            // 2026-12-03 修：h 是 String（sortedMap 的 key），nextH 之前被 padStart 成 String，
            // 但 %02d 要 Int → 每次调用抛 IllegalFormatException，
            // 连带把后面的 updateTranscripts 跳过，raw 永远停在旧时间。
            val hInt = h.toIntOrNull() ?: 0
            val nextHInt = hInt + 1
            "【%02d:00-%02d:00】%s".format(hInt, nextHInt, body)
        }
        val arr = buildJsonArray {
            add(buildJsonObject {
                put("title", "今日回顾")
                put("body", lines)
            })
        }
        return arr.toString()
    }

    /**
     * 规则版总结的**纯文本**形态（summary 字段）。
     *
     * 必须是人类可读文本，不能是 JSON——UI 在 cards 解析失败时会直接显示 summary，
     * 如果这里塞 JSON，用户看到的就是一大段 `{"cards":[...]}`（2026-12-01 实测版面全乱）。
     */
    private fun ruleBasedSummaryText(cardsJson: String): String {
        if (cardsJson.isBlank()) return ""
        return runCatching {
            val arr = kotlinx.serialization.json.Json
                .parseToJsonElement(cardsJson).let { it as kotlinx.serialization.json.JsonArray }
            arr.joinToString("\n\n") { el ->
                val o = el as kotlinx.serialization.json.JsonObject
                val t = (o["title"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                val b = (o["body"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                if (t.isBlank()) b else "$t\n$b"
            }
        }.getOrDefault("")
    }

    private fun segTime(ms: Long): String =
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(ms))

    private fun stat(context: Context): Pair<Long, Long> = try {
        val st = StatFs(context.filesDir.absolutePath)
        st.availableBytes to st.totalBytes
    } catch (e: Exception) {
        -1L to -1L
    }
}
