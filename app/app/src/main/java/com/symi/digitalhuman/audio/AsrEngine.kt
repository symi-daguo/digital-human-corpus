package com.symi.digitalhuman.audio

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/**
 * 本机 ASR（sherpa-onnx），两级：
 *
 * 1. 已安装「精准语音包」（0.5.0）→ OfflineRecognizer + Qwen3-ASR-0.6B int8（filesDir/model-packs/qwen3/），
 *    离线精度最高，但加载后约 1.5GB、速度较慢；[heavy] = true，由 LocalPipeline 空闲 60 秒后释放内存。
 * 2. 已安装「语音增强包」→ OfflineRecognizer + SenseVoice int8（原线上精度，228MB，从
 *    filesDir/model-packs/voice/sensevoice/ 加载，filesystem 路径，不占 APK）。
 * 3. 未安装任何包 → 轻量流式 ASR（assets/asr_light 下 4 个文件，约 24MB）兜底，保证没有服务端
 *    也能离线识别；精度低于 SenseVoice，用户在设置页按需下载增强包/精准包即可升级。
 *
 * 旧版固定从 assets 加载 SenseVoice；0.4.0 起基础包不再内置 228MB 模型。
 * 通过 `OfflineRecognizer(null, config)` / `OnlineRecognizer(assets, config)` 区分文件/asset。
 */
class AsrEngine(context: Context, numThreads: Int = 2) : AutoCloseable {

    private val appContext = context.applicationContext
    private val offline: OfflineRecognizer?
    private val online: OnlineRecognizer?

    val backend: String
    /** 重型后端（Qwen3-ASR）：加载约 1.5GB，LocalPipeline 按需加载、空闲释放，不按段数重建。 */
    val heavy: Boolean

    init {
        val qwenDir = File(appContext.filesDir, "model-packs/qwen3")
        val qModel = File(qwenDir, "conv_frontend.onnx")
        val qEnc = File(qwenDir, "encoder.int8.onnx")
        val qDec = File(qwenDir, "decoder.int8.onnx")
        val qTokDir = File(qwenDir, "tokenizer")
        val qTokVocab = File(qTokDir, "vocab.json")
        val qTokMerges = File(qTokDir, "merges.txt")
        val packDir = File(appContext.filesDir, "model-packs/voice")
        val svModel = File(packDir, "sensevoice/model.int8.onnx")
        val svTokens = File(packDir, "sensevoice/tokens.txt")
        if (qModel.isFile && qModel.length() > 0L && qEnc.isFile && qEnc.length() > 0L &&
            qDec.isFile && qDec.length() > 0L && qTokVocab.isFile && qTokMerges.isFile
        ) {
            offline = OfflineRecognizer(
                null,
                OfflineRecognizerConfig(
                    modelConfig = OfflineModelConfig(
                        qwen3Asr = OfflineQwen3AsrModelConfig(
                            convFrontend = qModel.absolutePath,
                            encoder = qEnc.absolutePath,
                            decoder = qDec.absolutePath,
                            tokenizer = qTokDir.absolutePath,
                            maxTotalLen = 512,
                            maxNewTokens = 256,
                            temperature = 1e-6f,
                            topP = 0.8f,
                            seed = 42,
                            hotwords = "",
                        ),
                        numThreads = numThreads,
                        debug = false,
                        provider = "cpu",
                    ),
                    decodingMethod = "greedy_search",
                ),
            )
            online = null
            backend = "qwen3"
            heavy = true
        } else if (svModel.isFile && svModel.length() > 0L && svTokens.isFile) {
            offline = OfflineRecognizer(
                null,
                OfflineRecognizerConfig(
                    modelConfig = OfflineModelConfig(
                        senseVoice = OfflineSenseVoiceModelConfig(
                            model = svModel.absolutePath,
                            language = LANGUAGE,
                            useInverseTextNormalization = true,
                        ),
                        tokens = svTokens.absolutePath,
                        numThreads = numThreads,
                        debug = false,
                        provider = "cpu",
                    ),
                    decodingMethod = "greedy_search",
                ),
            )
            online = null
            backend = "sensevoice"
            heavy = false
        } else {
            offline = null
            val assets = appContext.assets
            online = OnlineRecognizer(
                assets,
                OnlineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                    modelConfig = OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(
                            encoder = "$LIGHT_DIR/encoder.onnx",
                            decoder = "$LIGHT_DIR/decoder.onnx",
                            joiner = "$LIGHT_DIR/joiner.onnx",
                        ),
                        tokens = "$LIGHT_DIR/tokens.txt",
                        numThreads = numThreads,
                        provider = "cpu",
                    ),
                    decodingMethod = "greedy_search",
                    enableEndpoint = false,
                ),
            )
            backend = "light"
            heavy = false
        }
        Log.i(TAG, "ASR 后端=$backend heavy=$heavy")
    }

    /**
     * 本次转写是长音频，交给 [LocalPipeline] 转写后重建引擎。
     *
     * 2026-12-23 实测：30~40s 的合并段会把 ORT arena 撑到 ~1GB（4 段后 Native Heap
     * Alloc 1.0GB），短段 4s 压测 102 次完全不涨；长段跑完立刻 close 可归还全部峰值。
     */
    @Volatile
    var recycleDue: Boolean = false
        private set

    /** 转写一段 16kHz 单声道 PCM（取值 [-1, 1]）；失败返回空串，不抛异常。 */
    fun transcribe(samples: FloatArray, sampleRate: Int = SAMPLE_RATE): String {
        if (samples.isEmpty()) return ""
        if (samples.size > sampleRate * LONG_AUDIO_SEC) recycleDue = true
        return try {
            if (offline != null) transcribeOffline(offline, samples, sampleRate)
            else transcribeOnline(online ?: return "", samples, sampleRate)
        } catch (e: Exception) {
            Log.w(TAG, "transcribe 失败: ${e.message}")
            ""
        }
    }

    private fun transcribeOffline(rec: OfflineRecognizer, samples: FloatArray, sr: Int): String {
        val stream = rec.createStream()
        return try {
            stream.acceptWaveform(samples, sr)
            rec.decode(stream)
            rec.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    private fun transcribeOnline(rec: OnlineRecognizer, samples: FloatArray, sr: Int): String {
        val stream = rec.createStream("")
        return try {
            stream.acceptWaveform(samples, sr)
            stream.inputFinished()
            while (rec.isReady(stream)) {
                rec.decode(stream)
            }
            rec.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    override fun close() {
        try {
            offline?.release()
        } catch (e: Exception) {
            Log.w(TAG, "release offline 失败: ${e.message}")
        }
        try {
            online?.release()
        } catch (e: Exception) {
            Log.w(TAG, "release online 失败: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "AsrEngine"
        private const val LIGHT_DIR = "asr_light"
        private const val LANGUAGE = "zh"
        const val SAMPLE_RATE = 16000
        /** 超过该秒数的段转写后立即重建引擎（回收长音频撑大的 ORT arena）。 */
        const val LONG_AUDIO_SEC = 12
    }
}
