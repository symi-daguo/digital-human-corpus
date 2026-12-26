package com.symi.digitalhuman.sync

import com.symi.digitalhuman.data.AppSettings

/**
 * 生效端点：host/port + 这条是不是外网中转。
 *
 * [viaRelay] 必须显式带出来，不能用「不等于 macIp」去猜——UI 与日志都要如实
 * 说明"当前走的是哪条路"，否则用户在外网看到"连不上 Mac"却查不出原因。
 */
data class LinkEndpoint(val host: String, val port: Int, val viaRelay: Boolean)

/**
 * 服务端能力声明（`GET /api/capability`）。
 *
 * [tier] 只有两个取值：
 * - `compute` 服务端有可用 LLM → 手机可以只采集上传原始音频，重活交给服务端。
 * - `storage` 服务端**不加载任何模型**，只存不算 → 手机必须自己做完 ASR + 清洗，
 *   只上传提炼结果。1–2 vCPU / 2–4GB 的最便宜云主机就够。
 *
 * 为什么必须问而不能猜：服务端有没有模型，从网络层看不出来（端口一样开、
 * TLS 一样握手成功）。猜错的后果是手机把原始音频传上去却没人处理，
 * 语料一直排队而界面上看不出任何异常。
 */
data class ServerCapability(val tier: String, val llmModel: String, val version: String) {
    val canCompute: Boolean get() = tier == "compute"
}

/** 用户在设置里选的算力策略。默认 [AUTO]。 */
enum class ComputeMode { AUTO, PHONE, SERVER }

/** 实际生效的档位。 */
enum class ComputeTier { PHONE, SERVER }

/**
 * 选档规则（2026-12-04 定稿，完整理由见 `docs/ARCHITECTURE.md`）。
 *
 * - [ComputeMode.PHONE]  强制手机算。
 * - [ComputeMode.SERVER] 想交给服务端，但**服务端没模型就必须退回手机** ——
 *   把活交给一个不会算的服务端，只会让语料一直排队而界面毫无异常。
 * - [ComputeMode.AUTO]   服务端有模型就交出去（质量更好，且给手机省电省内存）；
 *   没有就手机自己算（零云成本，这是出厂默认）；
 *   探不到服务端（离线）也手机自己算。
 *
 * 刻意**不**把「手机内存够不够」放进选档：那是 [com.symi.digitalhuman.local.LocalPipeline]
 * 的内存门控（`LLM_MIN_AVAIL_MB`，有 4B 实测依据）该管的事，选档只管「交给谁」。
 * 手机既跑不动、服务端又不会算的情况由 UI 明确报警，不在这里静默降级。
 */
fun resolveTier(mode: ComputeMode, cap: ServerCapability?): ComputeTier {
    val serverCan = cap?.canCompute == true
    return when (mode) {
        ComputeMode.PHONE -> ComputeTier.PHONE
        ComputeMode.SERVER -> if (serverCan) ComputeTier.SERVER else ComputeTier.PHONE
        ComputeMode.AUTO -> if (serverCan) ComputeTier.SERVER else ComputeTier.PHONE
    }
}

/**
 * 当前生效档位的**唯一事实源**，带 60s 缓存。
 *
 * 为什么要缓存：清洗循环每批都会问一次，而 `capability()` 要走一次 HTTP
 * （服务端侧还要先探一次自己的 LLM，已限 1.5s）。缓存节奏与 [Endpoints] 的
 * 端点缓存对齐。
 *
 * 拿不到能力声明（离线 / 老版本服务端 / 解析失败）**一律按手机自算** ——
 * 这是出厂默认档，也是唯一不会让语料静默排队的安全选择。
 */
object ComputeTierCache {

    private const val CACHE_MS = 60_000L

    @Volatile
    private var cached: Pair<ComputeTier, Long>? = null

    suspend fun current(context: android.content.Context, force: Boolean = false): ComputeTier {
        val now = System.currentTimeMillis()
        if (!force) {
            cached?.let { (t, at) -> if (now - at < CACHE_MS) return t }
        }
        val s = com.symi.digitalhuman.data.SettingsStore(context).current()
        val mode = runCatching { ComputeMode.valueOf(s.computeMode) }
            .getOrDefault(ComputeMode.AUTO)
        // MacClient.capability() 内部是阻塞式 OkHttp execute()，必须挪出主线程
        val cap = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            MacClient(s).capability()
        }
        val tier = resolveTier(mode, cap)
        cached = tier to now
        return tier
    }

    /** 设置页改了算力档位后立即失效，避免最长 60 秒仍按旧档位跑。 */
    fun invalidate() {
        cached = null
    }
}

/**
 * 手机侧「待处理」的唯一计数口径（2026-12-22 修 496 假待处理）。
 *
 * 旧口径是 `unprocessedCount(24h)` = 近 24h 内 `text='' OR cleaned=''`。
 * 但 SERVER 档下清洗在 Mac 做、手机本地 `cleaned` 永远为空，于是每一段采集都会被
 * 永久算成待处理（实测 496 段全部 SYNCED、Mac 侧 12-21 已处理完 492 段），数字只涨不降。
 *
 * 现在按档位区分：
 * - SERVER：手机只负责上传，待处理 = `pendingUploadCount()`（未上传段数）；
 * - PHONE：手机自己清洗，维持 `unprocessedCount(24h)`。
 * 首页计数与 `/api/v1/settings` 的 pending_count 都走这里，避免两处口径漂移。
 */
suspend fun pendingWorkCount(context: android.content.Context): Int {
    val dao = com.symi.digitalhuman.data.AppDatabase.get(context).segmentDao()
    // 2026-12-23 二次修正：不能按 tier 判。tier 由 /api/capability 探测决定，
    // Mac 重启/短暂离线的那 60 秒缓存窗口会回退成 PHONE，此时本地 cleaned 永远为空，
    // 24h 内 660 段全部被算成待处理（实测切到 LAN 后 pending_count 直接从 0 跳到 660）。
    // 改用用户选的运行模式：LAN=清洗在 Mac，只看未上传段；LOCAL=本机清洗，看未转写/未清洗。
    val s = com.symi.digitalhuman.data.SettingsStore(context).current()
    return if (s.mode == com.symi.digitalhuman.data.RunMode.LOCAL) {
        dao.unprocessedCount(System.currentTimeMillis() - 24L * 3600 * 1000)
    } else {
        dao.pendingUploadCount()
    }
}

/**
 * 端点选择：**局域网优先，局域网探不通且配了外网中转才走中转**。
 *
 * 为什么单独抽成一份：MacClient 的所有请求走这里，GuardService 的链路探测也
 * 必须走这里。以前两边各写一套——请求认中转、探测只看局域网——后果是人在外网
 * 时「Mac 不可达」一直亮着，而且**积压音频的补传上升沿永远不触发**
 * （uploadLinkUp 恒 false），只能干等 WorkManager 指数退避（最长 5 小时）。
 * 2026-09-21 排查"手机远程连不上 Mac"时定位到此处，别再拆开。
 *
 * 探测用 1.5s TCP 连接（端口开着就算在线，不必等 TLS 握手）；选择结果缓存 60s，
 * 免得每个请求都付一次探测成本。
 */
object Endpoints {

    private const val CACHE_MS = 60_000L

    @Volatile
    private var cached: Pair<LinkEndpoint, Long>? = null

    /**
     * 设置变更后清缓存（2026-12-12）。
     *
     * 原来改了 macIp/macPort 后，旧端点判断会在缓存里再活 60 秒——
     * 实测改成正确的 Mac IP + 端口后立刻触发上传，仍走旧的外网中转
     * 失败，等满 60 秒才切回局域网。
     * 保存设置时调一次，立即生效。
     */
    fun invalidate() {
        cached = null
    }

    /** 局域网端点（Mac 地址可能为空，调用方自行判空） */
    fun lan(s: AppSettings): LinkEndpoint =
        LinkEndpoint(s.macIp.trim(), s.macPort, viaRelay = false)

    /** 中转端点：relayAddress 必须是 host:port；解析失败或留空 → null（禁用） */
    fun relay(s: AppSettings): LinkEndpoint? =
        s.relayAddress.trim().takeIf { it.isNotBlank() }?.let { raw ->
            val i = raw.lastIndexOf(':')
            val port = if (i > 0) raw.substring(i + 1).toIntOrNull() else null
            if (port != null && port in 1..65535) {
                LinkEndpoint(raw.substring(0, i), port, viaRelay = true)
            } else {
                null
            }
        }

    /** 纯 TCP 连通性探测（不开 TLS，只要端口通就算在线） */
    fun tcpAlive(ep: LinkEndpoint): Boolean = try {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress(ep.host, ep.port), 1500) }
        true
    } catch (e: Exception) {
        false
    }

    /**
     * 选一次生效端点（60s 缓存）。
     *
     * [force] = true 时忽略缓存、现场重探。给 GuardService 的周期探测用：人刚走出门
     * 时局域网立刻不通，若被 60s 缓存挡住，会有最多一分钟的请求全打在不可达的
     * 局域网上（表现为"刚出门这一分钟怎么都传不上去"）。周期探测强制重选一次，
     * 随后缓存即翻到中转，请求路径也跟着切过去。
     */
    @Synchronized
    fun pick(s: AppSettings, force: Boolean = false): LinkEndpoint {
        val l = lan(s)
        val r = relay(s) ?: return l         // 没配中转 → 永远直连（原行为）
        val now = System.currentTimeMillis()
        if (!force) {
            cached?.let { (ep, at) -> if (now - at < CACHE_MS) return ep }
        }
        return if (tcpAlive(l)) {
            cached = l to now; l             // 在家：局域网（延迟低、不吃流量）
        } else {
            cached = r to now; r             // 出门：走中转，上传/报告照常
        }
    }

    /**
     * 探一次当前生效端点是否可达；两条路都不通返回 null。
     *
     * 与 [pick] 的区别：pick 只"选"，不看结果；本方法把选中的那条**真连一次**，
     * 供 GuardService 判断"上传链路现在通不通"。
     */
    fun probe(s: AppSettings, force: Boolean = false): LinkEndpoint? =
        pick(s, force).takeIf { tcpAlive(it) }

    /** 端点可读标签，直接进用户可见的失败提示 */
    fun label(ep: LinkEndpoint): String =
        "${ep.host}:${ep.port}" + if (ep.viaRelay) "（外网中转）" else ""
}
