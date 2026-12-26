package com.symi.digitalhuman.local

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import com.symi.digitalhuman.audio.AsrEngine

/**
 * 本机处理管线：ASR（原始稿，随叫随到）→ 清洗（干净稿，空闲时跑）。
 *
 * ## 调度契约（2026-11-30 定，按用户要求）
 *
 * 1. **ASR 常驻，立刻出原始稿**——录完一段就转写，不排队、不等清洗。
 *    229MB 的 int8 模型在 11GB 机型上常驻毫无压力，反复加载才是浪费（1-2 秒/次）。
 * 2. **LLM 低优先级**——清洗只在「内存够 + 温度正常 + 没有待转写」时推进。
 * 3. **ASR 优先**——清洗循环通过 [shouldYieldLlm] 主动让位，绝不阻塞录音转写。
 * 4. **内存门控**——可用内存低于 [LLM_MIN_AVAIL_MB] 时不加载/释放 LLM。
 *
 * ## 历史坑（别再犯）
 * 旧实现用 `check(!llmActive)` + `finally { releaseAsr() }`：
 * - 清洗一启动，新段的 ASR 直接抛 IllegalStateException → **原始稿丢失**
 * - 每段都重新加载 229MB 模型 → 慢且内存抖动
 */
object LocalPipeline {

    private const val TAG = "LocalPipeline"

    /** LLM 运行所需的最低可用内存（4B @4K 实测 RSS 约 3.1GB，留 1GB 余量给系统）。 */
    private const val LLM_MIN_AVAIL_MB = 1200L

    @Volatile
    private var asr: AsrEngine? = null

    /**
     * ASR 引擎周期重建（2026-12-23）：长期运行的采集进程里原生堆在高水位常驻
     * （22h Native Heap alloc 1.07GB / 换出 1GB，PSS 1.16GB）。每转写 [ASR_RECYCLE_CALLS]
     * 段释放并重建一次 OfflineRecognizer，把 ORT 会话峰值内存还给系统；
     * 代价是下一次转写按需重载 1~2 秒（异步执行，不阻塞录音循环）。
     */
    private const val ASR_RECYCLE_CALLS = 100
    /** 原生堆超过该值就重建引擎（长音频 arena 高水位兜底）。 */
    private const val ASR_NATIVE_CAP_MB = 600L
    private var asrCalls = 0

    @Volatile
    private var llmActive = false

    /** 正在等 ASR 的请求数。>0 时清洗必须让位。 */
    private val asrPending = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * ASR 串行锁。sherpa-onnx 的 OfflineRecognizer 不是线程安全的：
     * 两个段同时到（VAD 连切）时并发调 transcribe 会 SIGSEGV。
     * 这把锁只保证「同一时刻只有一个转写」，不是「排队等清洗」。
     */
    private val asrMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * ASR 阶段：**常驻不释放**，随叫随到。
     * 与 LLM 可以共存（229MB + 3.1GB 在 11GB 机型上没问题）。
     */
    suspend fun <T> withAsr(context: Context, block: (AsrEngine) -> T): T {
        asrPending.incrementAndGet()
        try {
            asrMutex.lock()
            try {
                val engine = asr ?: AsrEngine(context.assets).also {
                    asr = it
                    Log.i(TAG, "ASR 首次加载完成（之后常驻）")
                }
                val out = block(engine)
                asrCalls++
                val nativeMb = android.os.Debug.getNativeHeapAllocatedSize() / 1048576L
                val longAudio = engine.recycleDue
                if (longAudio || asrCalls >= ASR_RECYCLE_CALLS || nativeMb > ASR_NATIVE_CAP_MB) {
                    val why = when {
                        longAudio -> "长音频>${AsrEngine.LONG_AUDIO_SEC}s"
                        asrCalls >= ASR_RECYCLE_CALLS -> "满${ASR_RECYCLE_CALLS}段"
                        else -> "native>${ASR_NATIVE_CAP_MB}MB"
                    }
                    asrCalls = 0
                    runCatching { engine.close() }
                    asr = null
                    val after = android.os.Debug.getNativeHeapAllocatedSize() / 1048576L
                    Log.i(TAG, "ASR 引擎重建（$why）: native ${nativeMb}MB → ${after}MB，下次转写按需重载")
                }
                return out
            } finally {
                asrMutex.unlock()
            }
        } finally {
            asrPending.decrementAndGet()
        }
    }

    /** 预热：启动采集时后台加载一次，避免第一段等 1-2 秒。 */
    suspend fun warmUp(context: Context) {
        runCatching {
            asrMutex.lock()
            try {
                if (asr == null) {
                    asr = AsrEngine(context.assets)
                    Log.i(TAG, "ASR 预热完成")
                }
            } finally {
                asrMutex.unlock()
            }
        }
    }

    /** LLM 阶段：标记进行中，供 [shouldYieldLlm] 判断。 */
    suspend fun <T> withLlm(block: suspend () -> T): T {
        llmActive = true
        return try {
            block()
        } finally {
            llmActive = false
        }
    }

    /**
     * 清洗循环每段前调用：**有转写请求就让位**。
     * 返回 true 表示「先别清洗，去等 ASR 跑完」。
     */
    fun shouldYieldLlm(): Boolean =
        asrPending.get() > 0 || LlmQueue.hasHighPriorityWaiting()

    /** 当前可用内存（MB）。取不到时返回 Long.MAX_VALUE（宁可跑，不要静默停摆）。 */
    fun availableMemMb(context: Context): Long = try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        info.availMem / (1024L * 1024L)
    } catch (e: Exception) {
        Long.MAX_VALUE
    }

    /** 现在是否适合跑 LLM（内存够）。 */
    fun canRunLlm(context: Context): Boolean = availableMemMb(context) >= LLM_MIN_AVAIL_MB

    /** 显式释放 ASR（只在「长时间空闲」时调，别在每段之后调）。 */
    fun releaseAsr() {
        asr?.let {
            it.close()
            asr = null
            Log.i(TAG, "ASR 已释放（空闲回收）")
        }
    }

    fun isAsrLoaded(): Boolean = asr != null

    fun isLlmActive(): Boolean = llmActive
}
