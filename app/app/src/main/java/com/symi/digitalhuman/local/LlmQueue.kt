package com.symi.digitalhuman.local

import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

/**
 * LLM 请求优先级队列（2026-12-01）。
 *
 * ## 为什么需要
 * 手机上的 llama-server 是**单槽串行**（`-np 1`）。4B 模型一份就要 3.1GB，
 * 开两个槽 = 6.2GB，11GB 机型会 OOM。所以并发只能靠**排队**，排队的顺序就是优先级。
 *
 * ## 优先级
 * - **HIGH（`/v1/chat/completions`）**：HA（Home Assistant）和外部 Agent 的请求。
 *   用户对着 HA 说话时要**立刻有响应**，这是交互，等 6 秒就是坏了。
 * - **LOW（清洗）**：后台任务，晚几秒没人感知。
 *
 * ## 规则
 * 1. HIGH 不排队——直接抢 `mutex`（当前正在跑的那一段会让它等 ≤6 秒）
 * 2. LOW 拿到锁**前后各检查一次** `highPending`，有 HIGH 在等就返回 null 让位
 * 3. 计数用 `AtomicInteger`，进出成对，异常也保证释放
 */
object LlmQueue {

    private const val TAG = "LlmQueue"

    private val mutex = Mutex()

    /** 正在等待或正在执行的高优先级请求数。 */
    private val highPending = AtomicInteger(0)

    /** 是否有高优先级请求在等（清洗循环用它决定让不让位）。 */
    fun hasHighPriorityWaiting(): Boolean = highPending.get() > 0

    /**
     * 高优先级转发（HA / 外部 Agent）。
     * 一定会执行，只是要等当前正在跑的那一段结束。
     */
    suspend fun forwardHigh(body: String): String {
        highPending.incrementAndGet()
        return try {
            mutex.withLock {
                Log.i(TAG, "HIGH 请求开始（等它的有 ${highPending.get() - 1} 个）")
                LlmBridge.forward(body)
            }
        } finally {
            highPending.decrementAndGet()
        }
    }

    /**
     * 低优先级转发（清洗）。
     *
     * @return 响应；**null 表示让位了**——调用方应该把这段留到下一批，不算失败。
     */
    suspend fun forwardLow(body: String): String? {
        if (highPending.get() > 0) {
            Log.i(TAG, "LOW 请求让位（有 ${highPending.get()} 个 HIGH 在等）")
            return null
        }
        return mutex.withLock {
            // 拿到锁后再查一次：可能在排队期间 HA 来了
            if (highPending.get() > 0) {
                Log.i(TAG, "LOW 请求拿到锁后让位")
                null
            } else {
                LlmBridge.forward(body)
            }
        }
    }

    /**
     * 低优先级转发（MiniCPM5-1B 自训清洗模型，走 /completion）。
     *
     * 让位语义与 [forwardLow] 一致：返回 null = 让位，不算失败。
     * 返回空串 = 调用失败（llama-server 没起来/报错）。
     */
    suspend fun forwardLowCompletion(prompt: String, maxTokens: Int = 800): String? {
        if (highPending.get() > 0) {
            Log.i(TAG, "LOW(completion) 让位（有 ${highPending.get()} 个 HIGH 在等）")
            return null
        }
        return mutex.withLock {
            if (highPending.get() > 0) {
                Log.i(TAG, "LOW(completion) 拿到锁后让位")
                null
            } else {
                LlmBridge.forwardCompletion(prompt, maxTokens)
            }
        }
    }

    /**
     * 高优先级转发（MiniCPM5-1B 自训模型，走 /completion）。
     *
     * 为什么对话域不用 /v1/chat/completions（2026-12-03 实测）：
     *  · chat 端点默认给 assistant 起始追加 `<think>\n\n</think>\n\n`，与训练时的渲染不一致；
     *  · 传 chat_template_kwargs={"enable_thinking":null} 又会触发 500（peg 格式检测）。
     * → 对话域统一走 /completion + 手工拼 prompt（与训练渲染逐字一致）。
     */
    suspend fun forwardHighCompletion(prompt: String, maxTokens: Int = 800): String {
        highPending.incrementAndGet()
        return try {
            mutex.withLock {
                Log.i(TAG, "HIGH(completion) 请求开始")
                LlmBridge.forwardCompletion(prompt, maxTokens)
            }
        } finally {
            highPending.decrementAndGet()
        }
    }
}
