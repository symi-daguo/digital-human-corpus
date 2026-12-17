package com.symi.digitalhuman.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.symi.digitalhuman.BuildConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock

private val Context.dataStore by preferencesDataStore(name = "settings")

/** 采集触发模式。存字符串以便 DataStore 直接读写。 */
object TriggerMode {
    /**
     * 自动：双触发状态机。Mac 在线（TCP 可达）或指定蓝牙设备连接，任一满足即自动采集；
     * 两者都离线才暂停（服务保活，恢复在线自动续录）。用户点「停止」优先级最高。
     */
    const val AUTO = "AUTO"
    /** 手动：完全不依赖 Mac/蓝牙，用户点「开始录音」才录，点「停止」才停。离线可用。 */
    const val MANUAL = "MANUAL"
    /** 常驻：App 运行期间持续采集，不依赖 Mac/蓝牙。离线可用。 */
    const val ALWAYS = "ALWAYS"

    val ALL = listOf(MANUAL, AUTO, ALWAYS)

    fun label(mode: String): String = when (mode) {
        AUTO -> "自动（Mac 在线 / 蓝牙连接）"
        MANUAL -> "手动（点按钮开始，离线可用）"
        ALWAYS -> "常驻（持续采集，离线可用）"
        else -> mode
    }

}

/**
 * 实时对话模式（Hermes 对接，2026-09-10）。
 *
 * OFF    关闭——完全不碰 /api/talk，退回纯语音日记。
 * MANUAL 手动——用户点状态页的「对话」按钮录一段，说完自动播放管家回复。
 *         像对讲机，触发时机完全可控，也不会被误唤醒打断。
 * AUTO   自动——每段采集落盘后立即送上服务端，服务端转写发现唤醒词才回话，
 *         手机收到回复就播放。真正「喊一声就答应」，代价是每段都要多跑一次
 *         网络往返（服务端对无唤醒词的段会秒回 skipped，不调大模型）。
 *
 * 为什么默认 MANUAL 而不是 AUTO：AUTO 会在用户正常说话时突然从扬声器冒出一句
 * 回复，而扬声器的声音又会被本机麦克风录进去（形成回声自激）。门店演示场景下
 * 这种意外比「多点一下按钮」糟得多。要自动的用户自己开。
 */
/**
 * Agent 目标（2026-12-02）。唤醒「大锅」之后由谁应答。
 *
 * - [MAC_HERMES] Mac 上的 Hermes（旧路径，局域网 /api/talk）
 * - [LOCAL_LLM]  手机本机 4B 模型（/v1/chat/completions，离线可用）
 * - [DSH_APP]    拉起 DeepSeek Harness Go（Intent，交给它处理）
 *
 * **为什么 DSH_APP 是「拉起」而不是「API 调用」**：
 * 实测 dsh_app 的 Node 引擎（127.0.0.1:38591）所有路径都 404，
 * 手机端没有对外 Agent API——官方 ds-harness-remote 的 README 也写明
 * 「Harness keeps running on your work computer」，手机只是远程窗口。
 */
object AgentTarget {
    const val MAC_HERMES = "mac_hermes"
    const val LOCAL_LLM = "local_llm"
    const val DSH_APP = "dsh_app"

    /** DSH 的包名（Intent 拉起用）。 */
    const val DSH_PACKAGE = "io.github.ccch1mneyyy.dsh_app"
}

object TalkMode {
    const val OFF = "off"
    const val MANUAL = "manual"
    const val AUTO = "auto"
}

/**
 * 送给智能体的范围（2026-09-12 用户要求，APK 上可选）。
 *
 * 这道开关决定的是**服务端还要不要按唤醒词先筛一遍**，与「要不要回话」是两件事
 * —— 后者的闸门在智能体侧（`hermes_wake_receiver.should_reply`，零 token）。
 *
 * ⚠️ 2026-09-14 起，**回话的硬门是「识别出的文字里有没有唤醒词」**，两种范围都成立
 * （`DH_TALK_REPLY_REQUIRES_ALIAS=1`）。所以两者的差别退化成「要不要送出去」：
 *
 * KEYWORD 仅唤醒词（默认）。不命中唤醒词的轮次在服务端落 `no_alias` 直接丢，
 *         智能体根本看不到它。绝对不打扰，代价是漏听。
 * ALL     全部语音。所有段都送给智能体**留档**（语料不丢、方便事后回看），
 *         但文字里没有唤醒词的同样不会回话，只落库记录（status=noted）。
 *
 * 历史坑：09-11~09-14 期间 ALL 曾是默认，本机 KWS 的「命中」声明又与文本取或，
 * 于是本地误触发就能把不含唤醒词的轮次送进智能体并**真的回话**——实测 163 条
 * 回复里有 49 条（30%）文本里没有唤醒词。现已改成文本优先 + 硬门。
 */
/** 唤醒词：内置词不可删，追加词存 AppSettings.wakeWords。 */
object WakeWords {
    const val DEFAULT = "大锅"
}

object TalkScope {
    const val ALL = "all"
    const val KEYWORD = "keyword"

    /** 设置页二选一的展示顺序：默认项在前 */
    val OPTIONS = listOf(KEYWORD, ALL)

    fun label(v: String): String = when (v) {
        ALL -> "全部语音"
        KEYWORD -> "仅唤醒词（推荐）"
        else -> v
    }
}

/**
 * 运行模式（2026-11-30）：手机取代 Mac 之后必须能明确「这机器在哪跑」。
 *
 * - LOCAL：本机 ASR + 本机 LLM，不依赖网络。**不需要填任何 IP**。
 * - LAN：沿用旧架构，采集/转写交给局域网内的 Mac 服务。
 *
 * 默认 LOCAL——用户买回去开机即用，不该先让他填 IP。
 */
object RunMode {
    const val LOCAL = "LOCAL"
    const val LAN = "LAN"
}

data class AppSettings(
    val macIp: String,           // Mac 固定 IP（触发探测 + 上传目标）
    val macPort: Int,            // 服务端口（probe 与 REST 同端口）
    val token: String,           // 配对 token（默认 DEFAULT_TOKEN，与服务端 config.DEFAULT_TOKEN 一致）
    val btMac: String,           // 备用触发手机蓝牙 MAC（空=禁用）
    val processMinuteOfDay: Int, // 每日处理时间（默认 17:30 = 1050）
    val retentionDays: Int,      // 手机音频保留天数
    val maxStorageMb: Int,       // 存储阈值 LRU（0=不启用）
    val probeIntervalSec: Int,   // 探测间隔（默认 30）
    val paused: Boolean,         // 一键暂停采集
    val triggerMode: String,     // 见 TriggerMode
    val pinnedCertSha256: String, // Mac 自签证书指纹（base64 SHA-256），非空则启用 pinning
    val realtimeUpload: Boolean,  // 准实时上传：每 realtimeIntervalMin 分钟增量上传并触发转写
    val realtimeIntervalMin: Int, // 准实时上传间隔（分钟），可选 15/30/60
    /**
     * 外网中转地址（host:port，空=禁用）。
     *
     * 自适应连接：局域网内直连 macIp:macPort（延迟低）；探测不到 Mac 时自动
     * 切到中转（frp 公网隧道指向同一台 Mac，同一张自签证书与 Token）。
     * 手机离家仍可上传/拉报告，回家自动切回局域网——用户无感。
     */
    val relayAddress: String,
    /** 设备名称（空=用手机型号）。随每段上传 ?device= 传给服务端落 device_label。 */
    val ownerName: String,
    /**
     * 租户空间 ID（多租户，2026-09-09）：每部手机一个空间，服务端按
     * data/tenants/<id>/ 物理隔离各自的数据（录音/日报/声纹/角色）。
     * 空 = default 空间（旧版行为）；填错未注册的 ID 会被服务端 403 拒绝，
     * 绝不静默混进别人的空间。由管理员在工作台「空间管理」创建后分发。
     */
    val tenantId: String,
    /**
     * AUTO 模式下 Mac 与蓝牙都离线时，自动降级为常驻采集（等效 ALWAYS）。
     *
     * 为什么需要：AUTO 的本意是「人在电脑旁才录」，但它同时意味着
     * 「Mac 没开 = 一整天不录」。现场跑动、Mac 休眠、网络抖动都会触发后者，
     * 结果是白丢一整天语料。降级后离线照样录，Mac 回来自动恢复 AUTO 语义。
     */
    val offlineAlwaysFallback: Boolean = true,
    /** 实时对话模式，见 [TalkMode]。默认手动（不自动播放）。 */
    val talkMode: String = TalkMode.MANUAL,
    /** Agent 目标：mac_hermes / local_llm / dsh_app（2026-12-02） */
    val agentTarget: String = AgentTarget.MAC_HERMES,
    /** 用户追加的唤醒词（逗号/换行分隔）。内置 DEFAULT_WAKE_WORD 永远生效、不可删。 */
    val wakeWords: String = "",
    /**
     * 对话录音时长（秒）。**0 = 自适应**（默认），正数 = 固定秒数。
     *
     * 原来的默认值是 6 秒，问题在于说「大锅，开灯」只用约 1.2 秒，剩下 4.8 秒
     * 全是静音：用户干等、语音占比被稀释、ASR 更容易出空结果。改成自适应后由
     * 对话专用 VAD 判断「说完」（静音 ≥0.85s 收尾），15 秒硬上限兜底。
     *
     * 保留固定秒数选项是为了排查问题：VAD 断句异常时，固定时长能立刻区分
     * 「是录音的问题」还是「是断句的问题」。
     */
    val talkRecordSec: Int = 0,
    /**
     * AUTO 对话模式下是否跑**本地唤醒词检测**（默认开）。
     *
     * ⚠️ 2026-09-14 起这条线索**已不参与任何回话判定**：本地 KWS 会误触发
     * （相似音、远场、环境声），而它一旦报「命中」，就会把一条**识别文本里根本
     * 没有唤醒词**的轮次推进回话通路 —— 用户的原话是「我都没说大锅/四米，
     * 怎么能错误识别并跟我反馈」。现在服务端与智能体两侧都改成「文本优先」，
     * 这条声明只留着对比、把本地误触发率打进日志。
     *
     * 开：手机本地跑 sherpa-onnx KeywordSpotter；
     * 关：不跑本地模型（省电、少一次推理）。
     * 两者都**不影响**「会不会回话」——回话只看识别文本里有没有「大锅」。
     */
    val talkKwsFilter: Boolean = true,
    /**
     * 送给智能体的范围，见 [TalkScope]。
     *
     * 2026-09-14 起默认 [TalkScope.KEYWORD]：用户在真实使用中发现 ALL 会把大量
     * 「不是在跟管家说话」的轮次（打电话、跟客人聊天）送进智能体并**真的回话**。
     * 默认要安静；切到 ALL 则变成「全部留档」——能回话的仍然只有带唤醒词的那些。
     */
    val talkScope: String = TalkScope.KEYWORD,
    /**
     * 采集时段（2026-09-15 新增）。空 = 全天不限（默认，保持旧行为）。
     *
     * 长期驻留的终端不必 7×24 录音：夜间/闭店后录到的只有噪声，白费电与存储，
     * 还给服务端塞一堆无意义音频。格式与语义见 [CaptureWindow]。
     *
     * ⚠️ 这条是**计划**，与「用户暂停」([paused] / `CaptureState.userStopped`)
     * 是「与」关系，两者都要满足才采集。时段结束只负责收尾会话，绝不改写
     * 用户意图；时段恢复也不会替用户把暂停解开。
     */
    val captureWindows: String = CaptureWindow.ALL_DAY,
    /**
     * 安装实例标识（2026-09-15）。首次启动生成、此后永不变更的随机串。
     *
     * 用途：作为服务端的**设备命名空间键**。服务端按它给每台设备分配互不重叠的
     * 段号区间，从而根治「两台设备都从 1 号段开始上传，后上传的把先上传的原始
     * 音频整段覆盖」这个数据丢失问题（实测已发生）。
     *
     * 为什么不用 [ownerName]：那是用户可改的中文名，两台设备完全可能被起成同一个
     * 名字。把唯一性建立在「用户不会起重名」之上是不可靠的。
     *
     * 空 = 尚未生成（旧版本升级上来的短暂窗口）→ 服务端退回按设备名分空间，
     * 不丢数据，只是这一小段时间的空间划分粒度粗一级。
     */
    val installId: String = "",
    /**
     * 移动网络（计费网络）下是否也上传语料，默认**开**。
     *
     * ⚠️ 这是个**真实数据丢失事故**换来的开关（2026-09-21 实测）。
     *
     * 修复前：上传任务一律带 `NetworkType.UNMETERED` 约束（只允许 WiFi），意图是
     * 「24h 录音走蜂窝半个月能吃掉一个月套餐，且用户毫无感知」。但手机一旦离开
     * WiFi（在车上/在路上，用移动数据），这条约束**永不满足** → 增量上传任务
     * 永不执行；而唯一不带网络约束的自动通路 `WorkScheduler.uploadOnReconnect()`
     * 当时挂在「局域网 TCP 上升沿」上，人在外网同样永不触发。
     *
     * 两条路一起锁死 ⇒ 现象：**人在外网 + 移动数据 = 对话正常（talk 路径无约束），
     * 但语料一条都传不上去**。实测 2026-09-21 上午 1127 轮对话、0 段音频入库，
     * 而 09-18（家里 WiFi）503 段、09-20（别的 WiFi）556 段 —— 差别只在
     * 那个 WiFi 是不是计费网络。
     *
     * 开：上传走 `NetworkType.CONNECTED`，蜂窝也传 —— 外网/移动数据下语料不丢。
     * 关：维持旧的 `NetworkType.UNMETERED`，只走 WiFi，省流量，代价是离家后
     *     语料一直压在手机里（不会丢，但要等回到 WiFi 才补传）。
     *
     * 默认开：语料采集是这套系统的**唯一目的**，静默不采集比多花流量严重得多。
     * 想省流量的人在设置页关掉即可。
     */
    val uploadOnMetered: Boolean = true,

    /** 运行模式：LOCAL=本机处理（不需要任何 IP），LAN=连 Mac 服务。见 [RunMode]。 */
    val mode: String = "LOCAL",
    /** 算力交给谁：AUTO（默认）/ PHONE / SERVER，见 sync/Endpoints.kt 的 resolveTier。 */
    val computeMode: String = "AUTO",
    /**
     * Agent 调用密钥。外部 agent 访问 api/v1 下所有端点必须带 `X-API-Key`，否则 401。
     * 首次启动随机生成 32 位，设置页可复制。
     */
    val apiKey: String = "",
    /**
     * 增量清洗批大小（2026-12-01）。每累计 N 段待清洗就自动跑一批，
     * 单批只跑 10 段约 45 秒，温度升不到门控线，不会把手机烤热。
     */
    val cleanBatchSize: Int = 10,
    /**
     * 上次成功生成日报总结的时间（#10，2026-12-01）。
     * 原来存在 `GuardService` 的进程内变量里，进程一重启就变 0 → 立刻又跑一次总结。
     */
    val lastSummaryAt: Long = 0,
) {
    companion object {
        /**
         * 默认配对 Token：不再内置公开默认口令（服务端首次启动生成随机值）。
         * 首次配对需从 Mac 端「配对」界面复制 Token 填到设置页。
         */
        const val DEFAULT_TOKEN = ""

        /** 准实时上传默认间隔（分钟）与可选值 */
        const val DEFAULT_REALTIME_INTERVAL_MIN = 30
        val REALTIME_INTERVAL_OPTIONS = listOf(15, 30, 60)
    }
}

class SettingsStore(private val ctx: Context) {
    /**
     * 密钥生成 / 轮换的互斥锁（2026-12-03）。
     *
     * ensureApiKey 有两个并发调用方（App 启动流程、LocalApiServer.start），
     * 不加锁时它们可能各生成一把 key，DataStore 最后写入的与服务端缓存的不是同一把。
     */
    private val apiKeyLock = kotlinx.coroutines.sync.Mutex()

    private object K {
        val mode = stringPreferencesKey("run_mode")
        val apiKey = stringPreferencesKey("api_key")
        val cleanBatchSize = intPreferencesKey("clean_batch_size")
        val lastSummaryAt = longPreferencesKey("last_summary_at")
        val macIp = stringPreferencesKey("mac_ip")
        val macPort = intPreferencesKey("mac_port")
        val token = stringPreferencesKey("token")
        val btMac = stringPreferencesKey("bt_mac")
        val processMinute = intPreferencesKey("process_minute")
        val retentionDays = intPreferencesKey("retention_days")
        val maxStorageMb = intPreferencesKey("max_storage_mb")
        val probeInterval = intPreferencesKey("probe_interval")
        val paused = booleanPreferencesKey("paused")
        val triggerMode = stringPreferencesKey("trigger_mode")
        val pinnedCert = stringPreferencesKey("pinned_cert_sha256")
        val realtimeUpload = booleanPreferencesKey("realtime_upload")
        val realtimeInterval = intPreferencesKey("realtime_interval_min")
        val offlineAlwaysFallback = booleanPreferencesKey("offline_always_fallback")
        val uploadOnMetered = booleanPreferencesKey("upload_on_metered")
        val relayAddress = stringPreferencesKey("relay_address")
        val ownerName = stringPreferencesKey("owner_name")
        val tenantId = stringPreferencesKey("tenant_id")
        val talkMode = stringPreferencesKey("talk_mode")
        val agentTarget = stringPreferencesKey("agent_target")
        val wakeWords = stringPreferencesKey("wake_words")
        val talkRecordSec = intPreferencesKey("talk_record_sec")
        val talkKwsFilter = booleanPreferencesKey("talk_kws_filter")
        val talkScope = stringPreferencesKey("talk_scope")
        val captureWindows = stringPreferencesKey("capture_windows")
        val installId = stringPreferencesKey("install_id")
        val computeMode = stringPreferencesKey("compute_mode")
        val segmentIdNext = longPreferencesKey("segment_id_next")
    }

    val settings: Flow<AppSettings> = ctx.dataStore.data.map { p ->
        AppSettings(
            // 出厂默认地址来自 BuildConfig.DEFAULT_MAC_HOST（app/dh.properties，
            // 不入库），缺失时为空串 —— 用户在设置页填自己的服务端地址即可。
            mode = p[K.mode] ?: "LOCAL",
            computeMode = p[K.computeMode] ?: "AUTO",
            apiKey = p[K.apiKey] ?: "",
            cleanBatchSize = p[K.cleanBatchSize] ?: 10,
            lastSummaryAt = p[K.lastSummaryAt] ?: 0L,
            macIp = p[K.macIp] ?: BuildConfig.DEFAULT_MAC_HOST,
            macPort = p[K.macPort] ?: 8766,
            // 空串也要兜底：历史上保存过「留空」的用户升级后应当拿到新默认值，
            // 而不是退化成无鉴权的 HTTP。想关鉴权得服务端也把 DH_TOKEN 置空。
            token = p[K.token]?.takeIf { it.isNotBlank() } ?: AppSettings.DEFAULT_TOKEN,
            btMac = p[K.btMac] ?: "",
            processMinuteOfDay = p[K.processMinute] ?: 1050,
            // 默认 330 天（约 11 个月）：音频是唯一大头，按实测每天约 29MB 算 330 天约 9.6GB，
            // 94GB 可用空间的机型完全放得下；文字永久保留、占比可忽略（2026-11-30 定）。
            retentionDays = p[K.retentionDays] ?: 330,
            maxStorageMb = p[K.maxStorageMb] ?: 0,
            probeIntervalSec = p[K.probeInterval] ?: 30,
            paused = p[K.paused] ?: false,
            // 默认手动：App 不应在 Mac 不可达时变成「什么也录不了」。
            // 需要自动触发的用户在设置页切到 AUTO 即可。
            triggerMode = p[K.triggerMode] ?: TriggerMode.MANUAL,
            pinnedCertSha256 = p[K.pinnedCert] ?: "",
            // 默认开启：Mac 全天在线时，用户期望随时能看到今天的转写，
            // 而不是等到 17:30 才一次性出结果。
            realtimeUpload = p[K.realtimeUpload] ?: true,
            realtimeIntervalMin = p[K.realtimeInterval] ?: AppSettings.DEFAULT_REALTIME_INTERVAL_MIN,
            offlineAlwaysFallback = p[K.offlineAlwaysFallback] ?: true,
            uploadOnMetered = p[K.uploadOnMetered] ?: true,
            relayAddress = p[K.relayAddress] ?: "",
            ownerName = p[K.ownerName] ?: "",
            tenantId = p[K.tenantId] ?: "",
            talkMode = p[K.talkMode] ?: TalkMode.MANUAL,
            agentTarget = p[K.agentTarget] ?: AgentTarget.MAC_HERMES,
            wakeWords = p[K.wakeWords] ?: "",
            talkRecordSec = p[K.talkRecordSec] ?: 0,
            talkKwsFilter = p[K.talkKwsFilter] ?: true,
            talkScope = p[K.talkScope] ?: TalkScope.KEYWORD,
            // 空串也走默认「全天」。历史上没存过这个键的设备升级后第一件事
            // 就是拿到「不限时段」——绝不能因为缺键而变成「整天不采集」。
            captureWindows = p[K.captureWindows] ?: CaptureWindow.ALL_DAY,
            installId = p[K.installId] ?: "",
        )
    }

    suspend fun current(): AppSettings = settings.first()

    /**
     * 首次启动生成 Agent 调用密钥（32 位 hex）。已存在则不动。
     * 由 App.onCreate 调用——比「设置页打开时生成」可靠：agent 可能在用户
     * 从未打开过设置页的情况下就来取数。
     *
     * 2026-12-03 加锁：调用方有两个（App 启动流程 + LocalApiServer.start），
     * 两者是并发的协程。原先各自「读空 → 生成 → 写盘」，两个调用各生成一把 key 时，
     * **DataStore 最后写入的那把与服务端缓存的那把可能不是同一把**——
     * 表现是设置页显示的密钥与服务端要求的不一致，所有 agent 请求 401，
     * 而且只有重启 App 才自愈。加锁保证全进程只有一把。
     */
    suspend fun ensureApiKey(): String = apiKeyLock.withLock {
        val cur = current()
        if (cur.apiKey.isNotBlank()) return@withLock cur.apiKey
        val key = java.util.UUID.randomUUID().toString().replace("-", "")
        ctx.dataStore.edit { it[K.apiKey] = key }
        key
    }

    /**
     * 轮换 Agent 密钥（2026-12-03）。
     *
     * 旧密钥可能已经泄露（截图、日志、对话记录）时用。写完立即生效：
     * 调用方要同步 [com.symi.digitalhuman.local.LocalApiServer.refreshApiKey]
     * 换掉服务里的缓存，否则旧密钥在服务进程存活期内仍然有效。
     *
     * 旧密钥**立即作废**（不保留宽限期）——已经配了旧密钥的外部 agent
     * 会断连，这是轮换的预期行为，调用方要在 UI 上先提示用户。
     */
    suspend fun rotateApiKey(): String = apiKeyLock.withLock {
        val key = java.util.UUID.randomUUID().toString().replace("-", "")
        ctx.dataStore.edit { it[K.apiKey] = key }
        key
    }

    /**
     * 取安装实例标识，没有就生成一个并落盘（幂等，可在任意启动路径重复调用）。
     *
     * 刻意不做在 [settings] 的 flow 映射里：flow 每次收集都会重跑，
     * 在里面写库是典型的副作用泄漏（改个设置就多写一次 UUID，甚至可能与
     * 生成时的读构成竞态）。这里用 suspend + 进程内缓存，只在真正缺时才落盘。
     */
    @Volatile private var cachedInstallId: String? = null

    suspend fun ensureInstallId(): String {
        cachedInstallId?.let { return it }
        val existing = ctx.dataStore.data.first()[K.installId].orEmpty()
        if (existing.isNotBlank()) {
            cachedInstallId = existing
            return existing
        }
        // 32 位十六进制（128 bit 随机），足够避免任何现实中的碰撞。
        val fresh = buildString {
            while (length < 32) append("%08x".format(java.security.SecureRandom().nextInt()))
        }.take(32)
        ctx.dataStore.edit { it[K.installId] = fresh }
        cachedInstallId = fresh
        return fresh
    }

    suspend fun setPaused(v: Boolean) = ctx.dataStore.edit { it[K.paused] = v }

    /**
     * 单调递增的段 ID（v0.0.19）。手机清库/重建库后 Room autoGenerate 会从 1 重新发号，
     * 而 install_id 仍在 → 服务端全局段号（slot+seg_id）与历史旧录音撞号，旧转写会被
     * 当重传保留并挪到新一天（2026-12-17 实测）。这里把发号游标存进 DataStore：
     * 只要 install_id 不变，段号就不回退；若 DataStore 一起被清，install_id 也会换新，
     * 服务端命名空间随之隔离。
     */
    suspend fun allocateSegmentId(db: AppDatabase): Long {
        val dbMax = db.segmentDao().maxSegmentId() ?: 0L
        var chosen = 1L
        ctx.dataStore.edit { p ->
            chosen = maxOf(p[K.segmentIdNext] ?: 0L, dbMax + 1L, 1L)
            p[K.segmentIdNext] = chosen + 1L
        }
        return chosen
    }

    suspend fun update(
        macIp: String? = null, macPort: Int? = null, token: String? = null,
        btMac: String? = null, processMinuteOfDay: Int? = null,
        retentionDays: Int? = null, maxStorageMb: Int? = null, cleanBatchSize: Int? = null,
        lastSummaryAt: Long? = null,
        agentTarget: String? = null,
        wakeWords: String? = null,
        probeIntervalSec: Int? = null, triggerMode: String? = null,
        pinnedCertSha256: String? = null,
        realtimeUpload: Boolean? = null, realtimeIntervalMin: Int? = null,
        offlineAlwaysFallback: Boolean? = null,
        uploadOnMetered: Boolean? = null,
        relayAddress: String? = null,
        ownerName: String? = null,
        tenantId: String? = null,
        talkMode: String? = null,
        talkRecordSec: Int? = null,
        talkKwsFilter: Boolean? = null,
        talkScope: String? = null,
        captureWindows: String? = null,
        installId: String? = null,
        /**
         * 运行模式（本机 / 局域网 Mac）。
         *
         * 2026-12-03 补：原来**根本没有这个形参**，K.mode 只在 [current] 里被读、
         * 全仓零写入点 → 「局域网 Mac」模式永远存不下来，App 锁死在 LOCAL，
         * 整个局域网产品形态（上传到 Mac、Mac 侧 ASR/LLM、备份到服务端…）从用户
         * 视角根本不可达。设置页点「局域网 Mac」→ 保存 → 重启后又变回「本机」。
         */
        mode: String? = null,
        /** 算力策略 AUTO / PHONE / SERVER，见 sync/Endpoints.kt 的 resolveTier。 */
        computeMode: String? = null,
    ) {
        ctx.dataStore.edit { p ->
            macIp?.let { p[K.macIp] = it }
            macPort?.let { p[K.macPort] = it }
            token?.let { p[K.token] = it }
            btMac?.let { p[K.btMac] = it }
            processMinuteOfDay?.let { p[K.processMinute] = it }
            retentionDays?.let { p[K.retentionDays] = it }
            cleanBatchSize?.let { p[K.cleanBatchSize] = it }
            lastSummaryAt?.let { p[K.lastSummaryAt] = it }
            maxStorageMb?.let { p[K.maxStorageMb] = it }
            probeIntervalSec?.let { p[K.probeInterval] = it }
            triggerMode?.let { p[K.triggerMode] = it }
            pinnedCertSha256?.let { p[K.pinnedCert] = it }
            realtimeUpload?.let { p[K.realtimeUpload] = it }
            realtimeIntervalMin?.let { p[K.realtimeInterval] = it }
            offlineAlwaysFallback?.let { p[K.offlineAlwaysFallback] = it }
            uploadOnMetered?.let { p[K.uploadOnMetered] = it }
            relayAddress?.let { p[K.relayAddress] = it }
            ownerName?.let { p[K.ownerName] = it }
            tenantId?.let { p[K.tenantId] = it }
            talkMode?.let { p[K.talkMode] = it }
            agentTarget?.let { p[K.agentTarget] = it }
            wakeWords?.let { p[K.wakeWords] = it }
            talkRecordSec?.let { p[K.talkRecordSec] = it }
            talkKwsFilter?.let { p[K.talkKwsFilter] = it }
            talkScope?.let { p[K.talkScope] = it }
            // 运行模式：见上面 update(mode=) 的说明（这一行以前不存在）
            mode?.let { p[K.mode] = it }
            computeMode?.let { p[K.computeMode] = it }
            // 落盘前规范化：用户输入 "9:0-12:0" 也存成 "09:00-12:00"，
            // 免得非法/异体写法长期留在库里，日后排查时看不出实际生效的是什么。
            captureWindows?.let { p[K.captureWindows] = CaptureWindow.normalize(it) }
            installId?.let { p[K.installId] = it }
        }
    }
}
