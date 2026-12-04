package com.symi.digitalhuman.audio

import android.content.res.AssetManager
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig

/**
 * 本机 ASR（sherpa-onnx OfflineRecognizer + SenseVoice int8）。
 *
 * 与 [SherpaVad] 的分工：VAD 只负责切段，本类负责把一段 PCM 转成文字。
 * 两者都从 assets 加载模型，不碰 Mac 服务端。
 *
 * 内存：SenseVoice int8 约 230MB，转写完必须 [close] 释放，
 * 否则和 LLM 同时驻留会顶穿 12GB 机型的余量（契约：顺序加载，峰值=单模型）。
 *
 * 验收：32 秒音频 ≤1 秒（int8 + 2 线程，实测见 docs）。
 */
class AsrEngine(
    assets: AssetManager,
    numThreads: Int = 2,
) : AutoCloseable {

    private val recognizer = OfflineRecognizer(
        assets,
        OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = MODEL_PATH,
                    language = LANGUAGE,
                    useInverseTextNormalization = true,
                ),
                tokens = TOKENS_PATH,
                numThreads = numThreads,
                debug = false,
                provider = "cpu",
            ),
            decodingMethod = "greedy_search",
        ),
    )

    /**
     * 转写一段 16kHz 单声道 PCM（取值 [-1, 1]）。
     * 返回去掉首尾空白的文本；失败返回空串，不抛异常（调用方按"空=无内容"处理）。
     */
    fun transcribe(samples: FloatArray, sampleRate: Int = SAMPLE_RATE): String {
        if (samples.isEmpty()) return ""
        return try {
            val stream = recognizer.createStream()
            try {
                stream.acceptWaveform(samples, sampleRate)
                recognizer.decode(stream)
                recognizer.getResult(stream).text.trim()
            } finally {
                stream.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "transcribe 失败: ${e.message}")
            ""
        }
    }

    override fun close() {
        try {
            recognizer.release()
        } catch (e: Exception) {
            Log.w(TAG, "release 失败: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "AsrEngine"
        private const val MODEL_PATH = "sensevoice/model.int8.onnx"
        private const val TOKENS_PATH = "sensevoice/tokens.txt"
        private const val LANGUAGE = "zh"
        const val SAMPLE_RATE = 16000

        /** 模型是否打进 assets（false 时调用方走首次下载流程）。 */
        fun isBundled(assets: AssetManager): Boolean = try {
            assets.open(MODEL_PATH).close()
            true
        } catch (e: Exception) {
            false
        }
    }
}
