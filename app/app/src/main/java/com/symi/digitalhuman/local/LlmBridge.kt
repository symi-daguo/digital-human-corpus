package com.symi.digitalhuman.local

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * LLM 桥：把本机 API 的 /v1/chat/completions 转发给 runtime 里的 llama-server。
 *
 * 为什么走转发而不是 JNI：
 * - runtime 模块已有 proot 容器（rootfs.bin 326MB，能跑 Linux arm64 二进制）
 * - llama-server 是现成的 OpenAI 兼容服务，不用自己写 JNI 胶水
 * - 契约要求「顺序加载、峰值=单模型」：进程由 [LocalPipeline] 的 withLlm 保证不重叠
 *
 * 端口约定：llama-server 绑 127.0.0.1:1239（与 Mac 服务端 8766 不冲突）。
 */
object LlmBridge {

    private const val TAG = "LlmBridge"
    const val DEFAULT_PORT = 1239

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(600, TimeUnit.SECONDS)   // 长文本生成可能几分钟
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    /** llama-server 是否在跑（给 device/info 用）。 */
    fun isAlive(port: Int = DEFAULT_PORT): Boolean = try {
        val req = Request.Builder().url("http://127.0.0.1:$port/health").get().build()
        http.newCall(req).execute().use { it.isSuccessful }
    } catch (e: Exception) {
        false
    }

    /**
     * 把 OpenAI 兼容的请求体原样转发，返回原始 JSON。
     * 失败返回 OpenAI 风格的 error 对象，不抛异常（agent 侧好处理）。
     */
    fun forward(body: String, port: Int = DEFAULT_PORT): String {
        return try {
            val req = Request.Builder()
                .url("http://127.0.0.1:$port/v1/chat/completions")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful) text
                else """{"error":{"message":"llama-server $resp.code","detail":${quote(text)}}}"""
            }
        } catch (e: Exception) {
            Log.w(TAG, "转发失败: ${e.message}")
            """{"error":{"message":"llm_unavailable","detail":${quote(e.message ?: "")}}}"""
        }
    }

    /**
     * MiniCPM5-1B 自训清洗模型的专用通道：走 llama.cpp 的 `/completion`，
     * prompt 由调用方按**训练时的形态**手工拼。
     *
     * 为什么不能用 `/v1/chat/completions`（2026-12-03 实测）：
     * MiniCPM5 的 chat 模板在 assistant 起始处会按 enable_thinking 追加
     * `<think>\n\n</think>\n\n`，而 mlx_lm 训练时 assistant 起始是**光秃秃的**
     * `<|im_start|>assistant\n`。多这一段 → 分布对不上 → 输出为空/乱码。
     * 实测同一模型：/completion 手工拼 → 正常改写；chat 端点 → 空输出。
     *
     * 返回正文；失败返回空串（调用方按失败处理）。
     */
    fun forwardCompletion(prompt: String, maxTokens: Int = 800, port: Int = DEFAULT_PORT): String {
        return try {
            // 注：llama.cpp 默认 min_p=0.05 会滤掉模型打破复读循环所需的低概率 token
            // （OpenBMB 在 MiniCPM5-15B-A2.5B 说明里点名）。本版**未改** —— 该建议针对
            // 15B-A2.5B 而非我们手机上的 1B，且我们的复读率本就是 0，需先 A/B 验证。
            // 评测工具已具备能力（tools/training/eval_real_blind.py --min-p / --seed /
            // --fixed-jsonl），验证后再决定是否启用。
            val body = """{"prompt":${quote(prompt)},"n_predict":$maxTokens,"temperature":0.2,""" +
                """"repeat_penalty":1.1,"stop":["<|im_end|>"],"cache_prompt":false}"""
            val req = Request.Builder()
                .url("http://127.0.0.1:$port/completion")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.w(TAG, "/completion 返回 ${resp.code}: ${text.take(120)}")
                    return ""
                }
                // llama.cpp 的 /completion 返回 {"content": "...", ...}
                val m = Regex("\"content\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(text)
                if (m == null) {
                    Log.w(TAG, "/completion 响应里没有 content: ${text.take(160)}")
                    ""
                } else {
                    unescapeJsonString(m.groupValues[1])
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "/completion 失败: ${e.message}")
            ""
        }
    }

    /** llama-server 当前加载的模型路径（用于判断该走哪条推理协议）。取不到返回空串。 */
    fun modelPath(port: Int = DEFAULT_PORT): String = try {
        val req = Request.Builder().url("http://127.0.0.1:$port/props").get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) ""
            else Regex("\"model_path\"\\s*:\\s*\"([^\"]*)\"")
                .find(resp.body?.string().orEmpty())?.groupValues?.get(1).orEmpty()
        }
    } catch (e: Exception) {
        ""
    }

    /**
     * 当前跑的是不是 MiniCPM5-1B 自训清洗模型。
     * 这类模型的推理协议（/completion + 手工拼 prompt）与 4B 不同，必须分开走。
     */
    fun isMiniCpm(port: Int = DEFAULT_PORT): Boolean =
        modelPath(port).contains("minicpm", ignoreCase = true)

    private fun unescapeJsonString(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    'u' -> {
                        if (i + 5 < s.length) {
                            val hex = s.substring(i + 2, i + 6)
                            sb.append(hex.toIntOrNull(16)?.toChar() ?: n)
                            i += 6
                        } else { sb.append(c); i++ }
                    }
                    else -> { sb.append(n); i += 2 }
                }
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }

    private fun quote(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
}
