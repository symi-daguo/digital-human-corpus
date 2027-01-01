package com.symi.digitalhuman.audio

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import kotlin.math.sqrt

/**
 * 本机声纹识别（2026-12-01 移植自 Mac 端 server/app/store.py）。
 *
 * ## 为什么必须有
 * Mac 时代一直有这套能力（voiceprint / speaker / named_speaker 三张表 + 余弦 0.6 阈值），
 * 迁到手机后**没移植**，导致所有段都标「本人」——多人对话完全失真。
 *
 * ## 技术选型（最低内存）
 * - **sherpa-onnx 的 SpeakerEmbeddingExtractor**：AAR 里本来就有（`com/k2fsa/sherpa/onnx/`），
 *   不新增任何依赖。
 * - 模型：3D-Speaker CAM++（中文说话人向量，**27MB** int8 前端，192 维输出）。
 *   比 SenseVoice(229MB) 小一个数量级，常驻内存约 **60MB**。
 * - 判定：与 Mac 端一致的**余弦相似度 > 0.6**；多锚点（同一人多条样本取最大相似度）
 *   是 Mac 端 2026-09-10 的质量修复，这里同样支持（[SpeakerProfile] 一人多行）。
 *
 * ## 与 Mac 端的差异
 * Mac 端有完整聚类（甲乙丙丁 centroid 自动累积）。本机先做「本人 vs 他人N」两档：
 * 命中本人库 → 「本人」；否则按已有他人锚点找最近的，都不像就新建「他人N」。
 */
object VoiceprintEngine {

    private const val TAG = "Voiceprint"
    /** 0.4.0：声纹模型移出 APK，改为可选「语音增强包」下载到 filesDir 后加载。 */
    private const val PACK_MODEL = "model-packs/voice/speaker/speaker_ecapa.onnx"
    @Volatile
    private var missingLogged = false

    /**
     * 余弦相似度阈值。与 Mac 端 `SPEAKER_MATCH_THRESHOLD` 对齐。
     *
     * **只有一个阈值**（2026-12-01 修）：原来有 THRESHOLD(0.60) 和 CLUSTER_THRESHOLD(0.55)
     * 两个常量，但两个分支都返回 bestLabel → 实际生效的是 0.55，0.60 形同虚设，
     * 导致「差一点像」的声音被强行归到最近的人，簇越攒越错。
     * **2026-12-02 改成 0.55**：0.60 实测太严——同一人远场/近场差异能到 0.58，
     * 结果一天拆出 13 个「他人N」。Mac 端实测的卡线区间就是 0.55~0.62，取 0.55 更稳。
     */
    /**
     * 命中阈值（2026-12-03 从 0.55 提到 0.72）。
     *
     * 实测两个人同时说话时的分数分布：
     *   本人   0.80 ~ 0.95（8 个样本）
     *   另一个人 0.477 ~ 0.652（5 个样本）
     * 两组的分界在 0.65~0.75 之间，0.72 正好切开。
     *
     * 旧值 0.55 + MERGE 0.45 会把 0.477 的「另一个人」也合并成本人，
     * 表现就是「两个人说话全标本人」。
     */
    private const val THRESHOLD = 0.72f

    /**
     * 簇合并阈值（2026-12-02）。低于 [THRESHOLD] 但高于这个值 → **归到最近簇，不新建**。
     *
     * 为什么需要：CAM++ 在 3-4 秒远场音频上，同一人的相似度经常在 0.45~0.55 之间。
     * 原来只认 ≥0.55，一句一个簇，实测攒到 18 个（用户看到「他人77」是这个问题的极端表现）。
     * 0.45 以下才认为是真正的新说话人。
     */
    /**
     * 合并阈值（2026-12-03 从 0.45 提到 0.70）。
     *
     * 原来 0.45 太松：只要「有点像」就归到最近的人，导致新人永远建不起来。
     * 0.70 与 THRESHOLD 只差 0.02，合并窗口很窄——宁可新建「他人」也不错标成本人。
     */
    /**
     * 合并阈值（2026-12-03 二次调整 0.45 → 0.70 → 0.67）。
     *
     * 实测两组分数的真实边界：
     *   本人   最低 0.688（偶发），常见 0.72~0.96
     *   其他人 最高 0.652
     * 0.67 正好卡在两者之间——本人 0.688 能归到本人，其他人 0.652 会新建。
     * 0.70 太严：实测有一段本人只有 0.688，被误判成「他人」。
     */
    private const val MERGE_THRESHOLD = 0.67f

    @Volatile
    private var extractor: SpeakerEmbeddingExtractor? = null

    @Volatile
    private var appContext: Context? = null

    /**
     * 周期重建（2026-12-23 晚）：0.0.26 只回收了 ASR，实测 9h/510 段后非 ASR 原生堆仍涨到
     * ~575MB（每次 embed 约 1.1MB 不归还），ASR 重建后仍停在 633MB。这里每 20 次 embed
     * release 并置空 extractor，下一次 init 按需重载（512 维模型加载约 0.3s）。
     */
    private const val EMBED_RECYCLE_CALLS = 20
    private const val NATIVE_CAP_MB = 600L
    private const val LONG_AUDIO_SEC = 12
    private var embedCalls = 0

    /** 初始化（幂等）。增强包未安装时直接返回 false，不抛异常、不刷日志。 */
    @Synchronized
    fun init(context: Context): Boolean {
        appContext = context.applicationContext
        if (extractor != null) return true
        val modelFile = File(context.filesDir, PACK_MODEL)
        if (!modelFile.isFile || modelFile.length() == 0L) {
            if (!missingLogged) {
                missingLogged = true
                Log.i(TAG, "声纹增强包未安装，本机声纹暂不可用（设置页可下载语音增强包）")
            }
            return false
        }
        return runCatching {
            SpeakerStore.ensureTable(context)   // 建表（手动 SQL，不走 Room 迁移）
            extractor = SpeakerEmbeddingExtractor(
                null,
                SpeakerEmbeddingExtractorConfig(model = modelFile.absolutePath, numThreads = 1, debug = false, provider = "cpu"),
            )
            missingLogged = false
            Log.i(TAG, "声纹模型已加载（${extractor?.dim()} 维）")
            true
        }.getOrElse {
            Log.w(TAG, "声纹模型加载失败: ${it.message}")
            false
        }
    }

    /** 下载/移除增强包后调用：释放旧实例，下次按需重载。 */
    @Synchronized
    fun reset() {
        runCatching { extractor?.release() }
        extractor = null
        missingLogged = false
    }

    /** 提取说话人向量（512 维，已 L2 归一化）。失败返回 null。 */
    @Synchronized
    fun embed(samples: FloatArray, sampleRate: Int = 16000): FloatArray? {
        val ex = extractor ?: appContext?.let { if (init(it)) extractor else null } ?: return null
        if (samples.size < sampleRate / 2) return null   // 少于 0.5 秒没意义
        val stream = ex.createStream()
        val out = try {
            stream.acceptWaveform(samples, sampleRate)
            stream.inputFinished()
            if (!ex.isReady(stream)) return null
            val v = ex.compute(stream)
            // 诊断（2026-12-03）：embedding 出来先看数值是否合理。
            // 正常：L2 范数 = 1.0，各维在 [-0.5, 0.5]
            // 异常：范数接近 0（幅度问题）或含 NaN（模型问题）
            val before = v.take(3).joinToString(",") { "%.4f".format(it) }
            var rawNorm = 0.0
            for (x in v) rawNorm += x.toDouble() * x
            android.util.Log.i(
                "Voiceprint",
                "embed raw: dim=%d norm=%.4f head=[%s] audio=%d samples".format(
                    v.size, kotlin.math.sqrt(rawNorm), before, samples.size,
                ),
            )
            l2Normalize(v)
        } catch (e: Exception) {
            Log.w(TAG, "提取失败: ${e.message}")
            null
        } finally {
            runCatching { stream.release() }
        }
        if (out != null) {
            embedCalls++
            val nativeMb = android.os.Debug.getNativeHeapAllocatedSize() / 1048576L
            val longAudio = samples.size > sampleRate * LONG_AUDIO_SEC
            if (longAudio || embedCalls >= EMBED_RECYCLE_CALLS || nativeMb > NATIVE_CAP_MB) {
                val why = when {
                    longAudio -> "长音频>${LONG_AUDIO_SEC}s"
                    embedCalls >= EMBED_RECYCLE_CALLS -> "满${EMBED_RECYCLE_CALLS}次"
                    else -> "native>${NATIVE_CAP_MB}MB"
                }
                embedCalls = 0
                runCatching { extractor?.release() }
                extractor = null
                val after = android.os.Debug.getNativeHeapAllocatedSize() / 1048576L
                Log.i(TAG, "声纹引擎重建（$why）: native ${nativeMb}MB → ${after}MB")
            }
        }
        return out
    }

    /**
     * 判定说话人。命中返回已有标签，都不像返回 [NEW_SPEAKER]。
     * 多锚点取**最大**相似度（Mac 端 2026-09-10 的质量修复）。
     */
    fun identify(context: Context, emb: FloatArray): String {
        val anchors = SpeakerStore.all(context)
        if (anchors.isEmpty()) return NEW_SPEAKER
        var bestLabel = ""
        var bestScore = -1f
        for ((name, v) in anchors) {
            val sc = cosine(emb, v)
            if (sc > bestScore) {
                bestScore = sc
                bestLabel = name
            }
        }
        // 2026-12-02 加诊断日志：200 段全标「他人」时，需要知道真实相似度
        // 是 0.3 还是 0.5——判错方向和调阈值是两个完全不同的动作。
        android.util.Log.i(
            "Voiceprint",
            "identify: best=$bestLabel score=%.3f → %s".format(
                bestScore,
                when {
                    bestScore >= THRESHOLD -> "命中"
                    bestScore >= MERGE_THRESHOLD -> "合并"
                    else -> "新建/他人"
                },
            ),
        )
        return when {
            bestScore >= THRESHOLD -> bestLabel
            // 0.45~0.55：勉强像 → 归到最近的人，不新建簇（否则簇数爆炸）
            bestScore >= MERGE_THRESHOLD -> bestLabel
            else -> NEW_SPEAKER
        }
    }

    /** 追加锚点（同一人多次注册会累积多行）。 */
    fun enroll(
        context: Context,
        name: String,
        emb: FloatArray,
        isOwner: Boolean = false,
        note: String = "",
        samplePath: String = "",
    ) {
        SpeakerStore.insert(context, name, emb, isOwner, note, samplePath)
    }

    /** 注册录音的保存目录（filesDir 下，随 App 数据一起备份）。 */
    fun samplesDir(context: Context): java.io.File =
        java.io.File(context.filesDir, "voiceprints").apply { mkdirs() }

    /**
     * 把临时录音落到持久目录（2026-12-09）。
     *
     * 原来录完只取 embedding、wav 留在 cacheDir 随系统回收，
     * 结果「列出一个角色却没法试听、也不知道 TR 是谁」。
     * 现在按 `<名字>_<时间戳>.wav` 存到 filesDir/voiceprints，可回放、可备份。
     */
    fun persistSample(context: Context, name: String, tmp: java.io.File): String = runCatching {
        val safe = name.replace(Regex("[\\/:*?\"<>|\\s]"), "_").take(24)
        val dst = java.io.File(samplesDir(context), "${safe}_${System.currentTimeMillis()}.wav")
        tmp.inputStream().use { inS -> dst.outputStream().use { out -> inS.copyTo(out) } }
        Log.i("VoiceprintEngine", "样本已保存: ${dst.name} (${dst.length() / 1024}KB)")
        dst.absolutePath
    }.getOrElse { Log.w("VoiceprintEngine", "保存样本失败: ${it.message}"); "" }

    /** 机主锚点数（0 = 还没录，首段自动注册）。 */
    fun ownerCount(context: Context): Int = SpeakerStore.ownerCount(context)

    /** 释放模型（长时间空闲时调用；采集期间不必释放）。 */
    fun release() {
        runCatching { extractor?.release() }
        extractor = null
    }

    // ---------- 数学 ----------

    private fun l2Normalize(v: FloatArray): FloatArray {
        var sum = 0.0
        for (x in v) sum += x.toDouble() * x
        val n = sqrt(sum).toFloat()
        if (n <= 1e-6f) return v
        for (i in v.indices) v[i] = v[i] / n
        return v
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return -1f
        var dot = 0f
        var na = 0f
        var nb = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val d = sqrt(na) * sqrt(nb)
        return if (d <= 1e-6f) -1f else dot / d
    }

    /** 新说话人占位标签。调用方拿到它后应该 enroll 一条新锚点。 */
    const val NEW_SPEAKER = "NEW"
}
