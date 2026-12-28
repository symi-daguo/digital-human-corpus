package com.symi.digitalhuman.sync

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.symi.digitalhuman.App
import com.symi.digitalhuman.R
import com.symi.digitalhuman.audio.SherpaVad
import com.symi.digitalhuman.audio.WavWriter
import com.symi.digitalhuman.audio.toFloatPcm
import com.symi.digitalhuman.data.SettingsStore
import com.symi.digitalhuman.data.TalkMode
import com.symi.digitalhuman.service.CaptureService
import com.symi.digitalhuman.service.CaptureState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 实时对话编排（Hermes 对接，2026-09-10）。
 *
 * 两条入口，对应设置里的 [TalkMode]：
 *
 * - **MANUAL**：[manualTalk] —— 用户点状态页的「对话」按钮，录 [AppSettings.talkRecordSec]
 *   秒，上传，播放管家回复。触发时机完全由用户掌握。
 * - **AUTO**：[onSegmentSaved] —— 采集管线每落盘一段就送给服务端；服务端转写后
 *   判断有没有唤醒词，有才调管家并回话，手机收到回复就播放。
 *
 * ## 并发与麦克风互斥
 *
 * 手动录音必须**先暂停采集**再开新的 AudioRecord。MIUI 上两个 AudioRecord 同时
 * 抢麦克风时，后开的那个往往拿到的是静音流（不报错，录出来一段无声 wav），
 * 表现为「对着手机说了半天，管家一点反应都没有」。暂停-录音-恢复三步走，
 * 用 600ms 等 service 处理完 ACTION_PAUSE（Intent 是异步投递的）。
 *
 * ## 为什么不阻塞调用方
 *
 * AUTO 模式的调用点在采集的录音循环里（CaptureService.saveSegment）。
 * 那里一旦被网络请求阻塞，VAD 缓冲区就会堆积、丢音。所以 [onSegmentSaved]
 * 是非挂起函数，内部 launch 到自己的 IO 作用域后立即返回。
 */
object TalkController {
    /** 独立的 IO 作用域：不绑任何生命周期，网络失败自生自灭，绝不拖累采集。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 同一时刻只处理一轮对话。并发多轮会让扬声器里的回复互相叠加。 */
    private val gate = Mutex()

    /** 最近一次对话的状态，供状态页展示（内存态，重启即清）。 */
    @Volatile
    var lastMessage: String = ""
        private set

    /**
     * 播报打断请求（2026-09-10）。置位后 [play] 的等待循环下一拍就退出，
     * 停掉扬声器、缩短静默期，本轮立即结束并释放 [gate]。
     *
     * ## 为什么用标志位而不是直接 `MediaPlayer.stop()`
     *
     * `MediaPlayer` 不是线程安全的。从别的线程调 `stop()` 去打断一个正在
     * `isPlaying` 轮询里的播放器，属于跨线程操作同一对象——大多数情况侥幸能跑，
     * 偶发会抛 `IllegalStateException` 甚至卡住解码线程。更稳的做法是只设标志，
     * 由持有播放器的那条协程自己收尾。代价是最多 50ms 延迟（轮询间隔），
     * 人耳无感。
     */
    @Volatile
    private var playInterrupted = false

    /**
     * 打断当前播报。幂等，未在播报时是空操作。
     *
     * 两个调用点：状态页的「停止播报」按钮（用户主动），
     * 以及新一轮对话发起时（抢占——旧回复还在念，用户已经说了新的话）。
     */
    fun stopPlayback(reason: String) {
        if (!CaptureState.talkPlaying) return
        playInterrupted = true
        Log.i(TAG, "打断播报：$reason")
    }

    sealed class Outcome {
        data class Ok(val asr: String, val reply: String, val via: String, val ms: Long) : Outcome()
        data class Skipped(val asr: String, val reason: String) : Outcome()
        data class Failed(val msg: String) : Outcome()
    }

    /**
     * 手动模式：录音 → 上传 → 播放回复。挂起直到整轮结束，供 UI 显示结果。
     *
     * 调用前会暂停采采、结束后恢复；若调用时采集本来没在跑，则不做无谓的恢复。
     */
    suspend fun manualTalk(ctx: Context): Outcome {
        // 抢占：上一轮回复还在念，用户已经按了「对话」——先把旧播报停掉。
        // 不先停的话 gate 要等它把整段念完（最长十几秒）才轮到本次，
        // 用户感受就是「按了没反应」。必须在取锁之前调，取了锁再调就晚了。
        stopPlayback("手动对话抢占")
        return gate.withLock {
            val s = SettingsStore(ctx).current()
            if (s.talkMode == TalkMode.OFF) {
                return@withLock Outcome.Failed("实时对话已关闭（设置 → 实时对话）")
            }

            val dir = File(ctx.cacheDir, "talk").apply { mkdirs() }
            val wav = File(dir, "manual_${System.currentTimeMillis()}.wav")

            val wasRunning = CaptureState.captureRunning
            var recOk = false
            try {
                if (wasRunning) {
                    CaptureService.pause(ctx)
                    delay(600)
                }
                // talkRecordSec <= 0 表示「自适应」：录到用户说完为止，而不是固定秒数。
                recOk = if (s.talkRecordSec <= 0) {
                    recordVadWav(ctx, TALK_VAD_MAX_SEC, wav)
                } else {
                    recordFixedWav(s.talkRecordSec, wav)
                }
            } finally {
                // 切界面/切 App 导致对话协程被取消或抛异常时也必须恢复主采集——
                // NonCancellable 保证即使当前协程已取消，恢复指令仍会送达 CaptureService。
                if (wasRunning) {
                    withContext(NonCancellable) {
                        CaptureService.resume(ctx, "TALK", "对话结束")
                    }
                }
            }
            if (!recOk) {
                wav.delete()
                // recOk=false 既可能是 openMic 失败，也可能是自适应模式 5s 内无人说话——如实说明两种情况
                return@withLock Outcome.Failed(
                    "未录到有效语音：麦克风不可用，或 ${NO_SPEECH_GIVEUP_MS / 1000} 秒内未检测到说话声"
                )
            }

            // 手动模式没有本地 KWS（是用户主动点的「对话」），直接标 hasAlias=true：
            // 「主动发起」本身就是最明确的对话意图。
            val outcome = send(ctx, s, wav, hasAlias = true, manual = true)
            wav.delete()
            lastMessage = describe(outcome)
            outcome
        }
    }

    /**
     * 测试播报（2026-09-15，设置页「测试播报」按钮）。
     *
     * 把服务端合成好的一段音频直接从扬声器放出来。刻意复用真实的 [play]：
     * 挂起拾音、播后静默期、打断响应全套保护都走同一条路径——否则「测试通过」
     * 并不代表真实回话可用，而用户点这个按钮的全部意义就在于确认那件事。
     *
     * 不影响 [gate]：测试播报不该把正在进行的真实回话挡住（也不该被它挡住），
     * 最坏情况是两段声音叠在一起，用户再点一次即可。
     */
    /**
     * 本机 4B 应答（2026-12-02）。唤醒后不依赖 Mac，完全离线。
     *
     * 链路：wav → ASR → /v1/chat/completions（HIGH 优先级）→ 文字回复。
     * **不合成语音**：Outcome.reply 交给 UI / 系统 TTS，避免再引入一个 TTS 模型。
     *
     * ⚠️ 2026-12-03：手机端换成 MiniCPM5-1B 自训模型后，这条链路有两个必须对齐的点：
     *  ① **带 tools**：1B 是按「带 control_device 工具协议」训练的，
     *     不带 tools 的 prompt 它没见过 → 会退化成自然语言，不会出结构化指令。
     *  ② **enable_thinking 必须传 null**：llama.cpp 默认按 false 渲染，会给
     *     assistant 起始追加 `<think>\n\n</think>\n\n`；
     *     而训练时（mlx_lm 渲染）**没有**这一段 → 推理 prompt 与训练不一致，
     *     模型会输出空或乱码（实测 Mac 上 chat 端点直接空输出）。
     *     传 null 后 llama.cpp 渲染结果与训练**逐字一致**（已用 /apply-template 核对）。
     *  4B 保持原样：它就是按 enable_thinking=false 训的。
     */
    private suspend fun sendLocalLlm(ctx: Context, file: File, extraWakeWords: String = ""): Outcome {
        val t0 = System.currentTimeMillis()
        val pcm = runCatching { readWavPcm(file) }.getOrNull()
            ?: return Outcome.Failed("读音频失败")
        val text = runCatching {
            com.symi.digitalhuman.local.LocalPipeline.withAsr(ctx) { it.transcribe(pcm, 16000) }
        }.getOrElse { return Outcome.Failed("ASR 失败：${it.message}") }
        if (text.isBlank()) return Outcome.Skipped("", "没听清")
        // 唤醒词硬门（本机模式）：ASR 转写文本里必须有内置词或用户追加词才触发 Agent。
        // native KWS 只认「亖米」且仅作提示，自定义词靠这里做文本匹配。
        val hits = mutableListOf<String>()
        if (text.contains(com.symi.digitalhuman.data.WakeWords.DEFAULT)) {
            hits.add(com.symi.digitalhuman.data.WakeWords.DEFAULT)
        }
        extraWakeWords.split(',', '，', '\n', ';', '；')
            .map { it.trim() }.filter { it.isNotEmpty() && text.contains(it) }
            .forEach { hits.add(it) }
        if (hits.isEmpty()) {
            android.util.Log.i(TAG, "本机唤醒词未命中，跳过 Agent（asr=${text.take(40)}）")
            return Outcome.Skipped(text, "no_alias")
        }
        android.util.Log.i(TAG, "本机唤醒词命中 ${hits.joinToString("/")}，触发 Agent")
        val mini = com.symi.digitalhuman.local.LlmBridge.isMiniCpm()
        val raw: String
        if (mini) {
            // 1B（MiniCPM5 自训）：走 /completion + 手工拼 prompt（与训练渲染逐字一致）
            val prompt = "<|im_start|>system\n" + LOCAL_SYSTEM_PROMPT + "\n\n" +
                LOCAL_TOOLS_BLOCK + "<|im_end|>\n" +
                "<|im_start|>user\n" + text + "<|im_end|>\n" +
                "<|im_start|>assistant\n"
            raw = com.symi.digitalhuman.local.LlmQueue.forwardHighCompletion(prompt)
        } else {
            val body = buildString {
                append("""{"messages":[{"role":"system","content":""")
                append(kotlinx.serialization.json.JsonPrimitive(LOCAL_SYSTEM_PROMPT))
                append("""},{"role":"user","content":""")
                append(kotlinx.serialization.json.JsonPrimitive(text).toString())
                append("""}],"max_tokens":200,"temperature":0.3}""")
            }
            val resp = com.symi.digitalhuman.local.LlmQueue.forwardHigh(body)
            raw = runCatching {
                val obj = kotlinx.serialization.json.Json
                    .parseToJsonElement(resp).let { it as kotlinx.serialization.json.JsonObject }
                obj["choices"]?.let { it as kotlinx.serialization.json.JsonArray }
                    ?.firstOrNull()?.let { it as kotlinx.serialization.json.JsonObject }
                    ?.get("message")?.let { it as kotlinx.serialization.json.JsonObject }
                    ?.get("content")?.let { it as kotlinx.serialization.json.JsonPrimitive }?.content
            }.getOrNull() ?: return Outcome.Failed("模型无回复")
        }
        // 1B 会把控制意图输出成结构化工具调用（<function …>）。
        // 这里解析出来、校验，再还原成一句自然语言指令往下走——
        // 上层（UI / TTS / Mac 侧的规则解析）拿到的仍是人话，不改既有链路。
        val (reply, intent) = if (mini) {
            val call = parseToolCall(raw)
            if (call != null) call.toSentence() to call else raw.trim() to null
        } else {
            raw.trim() to null
        }
        // 回复后播报（2026-12-02 用户选定系统 TTS）
        speakSystem(ctx, reply)
        intent?.let {
            android.util.Log.i(
                "TalkController",
                "本机模型给出设备指令: area=${it.area} device=${it.device} action=${it.action} value=${it.value}",
            )
        }
        return Outcome.Ok(text, reply, if (mini) "local-1b" else "local-4b", System.currentTimeMillis() - t0)
    }

    /** 本机对话域的 system prompt（与本地模型对话模板保持一致）。 */
    private const val LOCAL_SYSTEM_PROMPT =
        "你是智能家居管家。用户说话时，需要控制设备就调用 control_device 工具，" +
            "不需要就正常回答。"

    /**
     * 本机对话域的 tools 块（**必须是 MiniCPM5 模板渲染出来的原文**，与训练逐字一致）。
     *
     * 为什么手抄而不是让 llama.cpp 渲染：
     *  · llama.cpp 的 chat 端点会自动追加 think 块（与训练不一致），
     *    传 enable_thinking=null 又会 500；
     *  · 所以对话域统一走 /completion + 手工拼 prompt，tools 块也手工拼。
     * 改动这里的任何一个字符都要同步更新模型侧的对话模板，避免解析不一致。
     */
    private const val LOCAL_TOOLS_BLOCK = """# Tools

You are provided with function signatures within <tools></tools> XML tags:
<tools>
{"type": "function", "function": {"name": "control_device", "description": "控制智能家居设备", "parameters": {"type": "object", "properties": {"area": {"type": "string", "description": "区域，如 客厅/主卧/全部"}, "device": {"type": "string", "description": "设备，如 灯/空调/窗帘"}, "action": {"type": "string", "description": "动作，如 打开/关闭/调节"}, "value": {"type": "string", "description": "调节目标值，如 百分之五十 或 26度"}}, "required": ["area", "device", "action"]}}}
</tools>

Tool usage guidelines:
- You may call zero or more functions. If no function calls are needed, just answer normally and do not include any <function ... </function>.
- When calling a function, return an XML object within <function ... </function> using:
<function name="function-name"><param name="param-name">param-value</param></function>
- param-value may be multi-line. If it contains <, & or newline characters, wrap it in a CDATA block: <param name="param-name"><![CDATA[...multi-line value...]]></param>"""

    /** 解析出来的设备指令。 */
    data class DeviceIntent(val area: String, val device: String, val action: String, val value: String?) {
        /** 还原成一句人话（上层与 Hermes 的规则解析都吃自然语言）。 */
        fun toSentence(): String {
            val act = when (action) {
                "打开" -> "打开"
                "关闭" -> "关闭"
                "调节" -> "调节到" + (value ?: "指定值")
                else -> action
            }
            val where = if (area.isBlank() || area == "全部") "" else area + "的"
            return "将${where}${device}${act}。"
        }
    }

    private val FUNC_RE = Regex("""<function\s+name="([^"]+)"\s*>(.*?)</function>""", RegexOption.DOT_MATCHES_ALL)
    private val PARAM_RE = Regex("""<param\s+name="([^"]+)"\s*>(.*?)</param>""", RegexOption.DOT_MATCHES_ALL)

    /** 解析模型输出的 XML 工具调用；不是工具调用则返回 null。 */
    private fun parseToolCall(text: String): DeviceIntent? {
        val m = FUNC_RE.find(text) ?: return null
        if (m.groupValues[1] != "control_device") return null
        val params = PARAM_RE.findAll(m.groupValues[2])
            .associate { it.groupValues[1] to it.groupValues[2].trim() }
        val area = params["area"] ?: return null
        val device = params["device"] ?: return null
        val action = params["action"] ?: return null
        // 护栏（2026-12-03）：必填项缺失 → 不认；action 只认这三种，其余一律拒绝
        // （防止模型编出「删除」「重置」这类危险动作被下游当真）。
        if (action !in setOf("打开", "关闭", "调节")) {
            android.util.Log.w("TalkController", "拒绝未知动作: $action")
            return null
        }
        return DeviceIntent(area, device, action, params["value"])
    }

    /** DSH_APP 自动拉起限频：避免每一段语音都重复申请把 App 带到前台。 */
    private const val DSH_COOLDOWN_MS = 15_000L
    @Volatile private var lastDshAttemptAt = 0L
    private const val DSH_NOTIFY_ID = 3010

    /**
     * 拉起 DeepSeek Harness Go（2026-12-02；v0.0.19 适配 Android 17 后台限制）。
     *
     * **为什么是拉起而不是 API 调用**：实测 dsh_app 的 Node 引擎
     * （127.0.0.1:38591）所有路径返回 404，手机端没有对外 Agent API。
     * 官方 ds-harness-remote 的 README 也写明 Harness 跑在工作电脑上，
     * 手机只是远程窗口。所以这里只负责把 App 带到前台，后续交互由用户在 DSH 里完成。
     *
     * Android 10+ / 17 禁止后台服务直接 startActivity（系统只记
     * `Background activity launch blocked!`，不抛异常，于是旧实现还会误报「已打开」）。
     * 因此：
     *  - App 在前台（用户手动点对话）→ 直接拉起；
     *  - 后台自动模式 → 发一条可点击通知，由用户点通知进入，绝不反复 startActivity；
     *  - 自动模式额外限频，并只在本地唤醒词命中后才调用（见 [send]）。
     */
    private fun launchDsh(ctx: Context, auto: Boolean): Outcome {
        val open = ctx.packageManager.getLaunchIntentForPackage(
            com.symi.digitalhuman.data.AgentTarget.DSH_PACKAGE
        ) ?: return Outcome.Failed("未安装 DeepSeek Harness Go")
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (auto) {
            val now = SystemClock.elapsedRealtime()
            synchronized(this) {
                if (now - lastDshAttemptAt < DSH_COOLDOWN_MS) {
                    return Outcome.Skipped("", "dsh_cooldown")
                }
                lastDshAttemptAt = now
            }
        }
        val foreground = runCatching {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val imp = am?.runningAppProcesses
                ?.firstOrNull { it.pid == Process.myPid() }?.importance
            imp != null && imp <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }.getOrDefault(false)
        if (foreground) {
            return runCatching {
                ctx.startActivity(open)
                Outcome.Ok("", "已打开 DeepSeek Harness Go，请在 App 内继续对话", "dsh-app", 0L)
            }.getOrElse { Outcome.Failed("拉起失败：${it.message}") }
        }
        // 后台：不调用 startActivity（Android 17 会 BAL_BLOCK 并刷系统错误日志）。
        // 改为通知；用户点击通知产生的 PendingIntent 属于用户主动操作，可正常打开。
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) {
            return Outcome.Skipped("", "dsh_bg_blocked")
        }
        val pending = PendingIntent.getActivity(
            ctx, 41, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(ctx, App.CHANNEL_TALK_OPEN)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("打开 DeepSeek Harness Go")
            .setContentText("已听到唤醒词，点击进入对话")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pending)
            .build()
        runCatching { nm.notify(DSH_NOTIFY_ID, n) }
            .onFailure { Log.w(TAG, "DSH 通知发送失败：${it.message}") }
        return Outcome.Skipped("", "dsh_notified")
    }

    /** 读 16kHz 单声道 wav 成 float PCM。 */
    private fun readWavPcm(file: File): FloatArray {
        val bytes = file.readBytes()
        if (bytes.size < 44) return FloatArray(0)
        // 跳过 44 字节头，按 16-bit little-endian 读
        val n = (bytes.size - 44) / 2
        val out = FloatArray(n)
        for (i in 0 until n) {
            val lo = bytes[44 + i * 2].toInt() and 0xFF
            val hi = bytes[44 + i * 2 + 1].toInt()
            val s = (hi shl 8) or lo
            out[i] = s / 32768f
        }
        return out
    }

    private var sysTts: android.speech.tts.TextToSpeech? = null

    /**
     * 系统 TTS 播报（2026-12-02 用户选定方案）。
     *
     * 为什么用系统引擎而不是内置模型：
     * - Matcha（72MB）的 tar 包只有 onnx，缺 vocoder/tokens/lexicon，凑齐要下 3 个包；
     * - VITS（113MB）完整，但 APK 要从 301M 涨到 420M，与「最小体积」矛盾。
     * 系统引擎零体积、中文可用，音质取决于机型（小米/华为的还行）。
     *
     * **初始化是异步的**：第一次 `TextToSpeech(context){}` 回调到达前不能 speak。
     * 所以这里用「已就绪就播，没就绪就预热并跳过本次」的策略——第一句话可能不播，
     * 第二句开始正常。比阻塞等 300ms 更不打断对话节奏。
     */
    private fun speakSystem(ctx: Context, text: String) {
        if (text.isBlank()) return
        val app = ctx.applicationContext
        val existing = sysTts
        if (existing != null) {
            runCatching {
                existing.language = java.util.Locale.CHINA
                existing.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "talk-${System.currentTimeMillis()}")
            }
            return
        }
        // 首次：创建并预热，本次不播
        sysTts = android.speech.tts.TextToSpeech(app) { status ->
            if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                runCatching {
                    sysTts?.language = java.util.Locale.CHINA
                    android.util.Log.i("TalkTts", "系统 TTS 就绪")
                }
            } else {
                android.util.Log.w("TalkTts", "系统 TTS 不可用（status=$status），跳过播报")
                sysTts = null
            }
        }
    }

    fun speakTest(ctx: Context, wav: ByteArray) {
        val app = ctx.applicationContext
        scope.launch { play(app, wav) }
    }

    /**
     * 自动模式：把刚落盘的一段音频送给服务端。
     *
     * 非挂起——调用点在录音循环里，绝不能让它等网络。
     * 服务端对不含唤醒词的段会立刻返回 skipped，不会白跑一次大模型。
     *
     * @param ephemeral 该文件是否是一次性产物。`true` 表示来自
     *   `CaptureService.handleTalkSegment` 的对话专用段（落在 `cacheDir/talk/`），
     *   与日报段不同，它没有任何后续消费者，无论这轮成功失败都必须在 finally 里删掉，
     *   否则缓存目录会随使用时长无限堆积。日报段必须保留（上传管线还要用），传 false。
     */
    fun onSegmentSaved(ctx: Context, file: File, ephemeral: Boolean = false,
                       hasAlias: Boolean = false) {
        val app = ctx.applicationContext
        scope.launch {
            try {
                val s = SettingsStore(app).current()
                if (s.talkMode != TalkMode.AUTO) return@launch
                if (!file.exists()) return@launch
                // gate 已被占用 = 上一轮还在跑（录音 / 上传 / 播报）。
                // **直接丢弃本段，不排队**（2026-09-10 改）。
                //
                // 旧实现用 `gate.withLock` 排队，问题在于用户**完全感知不到排队**：
                // 他以为系统空闲，其实锁后面压着一段几秒前切出来的音频。
                // 上一轮播报刚结束，那一轮立刻开播 —— 实测 18:45:02 切出的第二段
                // 一直等到 18:45:14 第一轮念完才开始，用户正在开口，
                // 听到的就是「我话还没说完就被它打断」。
                //
                // 丢弃的代价是「被打断时那一句没被答」；排队的代价是
                // 「之后每一句都会被插一句错位的回复」。后者的破坏大得多。
                //
                // 顺带：既然不上传，也就不该再调 stopPlayback 去掐当前播报——
                // 「打断」只对**将要应答**的新指令有意义（manualTalk 仍保留该行为）。
                if (!gate.tryLock()) {
                    Log.i(TAG, "上一轮对话尚未结束，丢弃本段（不排队）")
                    return@launch
                }
                try {
                    val outcome = send(app, s, file, hasAlias = hasAlias, manual = false)
                    lastMessage = describe(outcome)
                    if (outcome is Outcome.Ok) {
                        Log.i(TAG, "自动对话已应答: ${outcome.reply}")
                    }
                } finally {
                    gate.unlock()
                }
            } catch (e: Exception) {
                // 这里兜住所有异常：本协程挂在无生命周期的 SupervisorJob 上，
                // 漏出去就是一条无人处理的崩溃日志。
                Log.w(TAG, "自动对话失败", e)
            } finally {
                if (ephemeral) runCatching { file.delete() }
            }
        }
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /**
     * 本次对话的会话 ID。
     *
     * 语义：**同一次会话内的所有对话共用一个 ID，换会话才换 ID**——服务端与
     * Hermes 都按它维护多轮上下文。此前这里写死成 `talkStart(0L)`，等于全世界
     * 的对话都挤在 session `"0"` 里：跨设备、跨天全部串在一起，
     * 「那第二个呢」可能接的是别人昨天的上下文。
     *
     * 取值优先级：
     *  ① 采集会话 id（[CaptureState.sessionId]）——用户点「结束会话」就是天然的
     *     分界线，与他的心智模型一致；
     *  ② 采集没在跑时（手动模式常见）退化为时间窗分桶：同一桶内的连续提问仍算
     *     一次会话，不至于问一句就断上下文。
     *
     * 前缀设备名：采集会话 id 只是 Room 的自增主键，两台手机的 1 号和 1 号会撞。
     */
    private fun conversationSessionId(s: com.symi.digitalhuman.data.AppSettings): String {
        val dev = s.ownerName.trim().ifBlank { android.os.Build.MODEL }
        val sid = CaptureState.sessionId
        return if (sid > 0L) "$dev-$sid"
        else "$dev-t${System.currentTimeMillis() / TALK_SESSION_BUCKET_MS}"
    }

    private suspend fun send(ctx: Context, s: com.symi.digitalhuman.data.AppSettings,
                      file: File, hasAlias: Boolean = true, manual: Boolean = false): Outcome = withContext(Dispatchers.IO) {
        // 按 Agent 目标分流（2026-12-02）。
        // 默认 MAC_HERMES 走原路径，新增两条：本机 4B、拉起 DSH App。
        when (s.agentTarget) {
            com.symi.digitalhuman.data.AgentTarget.LOCAL_LLM -> return@withContext sendLocalLlm(ctx, file, s.wakeWords)
            com.symi.digitalhuman.data.AgentTarget.DSH_APP -> {
                // 自动模式：DSH App 没有服务端文本过滤，只能靠本地 KWS 命中兜底；
                // 若每段都触发，会变成「旁边有人说话就反复弹 App」。手动点击不受此限。
                if (!manual && !hasAlias) return@withContext Outcome.Skipped("", "no_alias")
                return@withContext launchDsh(ctx, auto = !manual)
            }
            else -> { /* MAC_HERMES：落到下面的原逻辑 */ }
        }
        val c = MacClient(s)
        // 四种失败分开报：403（空间 ID）和连不上在用户眼里一样，处理方式却相反。
        val turnId = when (val start = c.talkStart(conversationSessionId(s), s.wakeWords)) {
            is MacClient.StartResult.Ok -> start.turnId
            MacClient.StartResult.TenantRejected -> return@withContext Outcome.Failed(
                "空间 ID「${s.tenantId.trim()}」在 Mac 上不存在。" +
                    "设置 → 空间 ID 留空即用默认空间"
            )
            MacClient.StartResult.AuthRejected -> return@withContext Outcome.Failed(
                "配对 Token 不对，请在「设置 → Mac 服务连接」重新复制"
            )
            is MacClient.StartResult.Failed -> return@withContext Outcome.Failed(
                "连不上 Mac 服务（${start.reason}）"
            )
        }

        // scope 决定服务端还要不要按唤醒词先筛一遍（见 data/TalkScope）。
        // 手动对话不受影响：那条路径 hasAlias=true，服务端一定命中，
        // 与 scope 取什么值无关 —— 用户点「对话」本身就是明确意图。
        val res = c.talkAudio(turnId, file, hasAlias = hasAlias, scope = s.talkScope)
            ?: pollReply(c, turnId)
        if (res == null) {
            c.talkEnd(turnId, 0L)
            return@withContext Outcome.Failed("对话超时：服务端 6 秒内没给出结果")
        }
        // 服务端跳过时 hermes.status 固定是 skipped；补拉路径拿到的可能是
        // 内存态里的原始取值（no_alias / empty / loop_guard / not_owner / dup），
        // 两种都要认，否则会把「没听到唤醒词」误报成「管家没给回复」。
        //
        // `dup` 是 2026-09-10 新增：近重复抑制或 Hermes 回声去重命中。它同样是
        // **防护生效**而非故障——原先 Hermes 回 voice_echo（空 reply）时走的
        // 是下面的 `replyText.isBlank()` 分支，客户端弹「管家没有给出回复」，
        // 用户看到「坏了」，实际是我们替他挡掉了一次重复播报。
        // 服务端明确拒绝（400/413）：音频超时长或超体积。**必须说出来**——
        // 旧实现把非 2xx 一律吞成 null，用户干等 6 秒后只看到「对话超时」，
        // 既不知道原因，那一段内容也被丢弃（日志实测这样丢过 24 轮）。
        if (res.status == "rejected") {
            c.talkEnd(turnId, 0L)
            return@withContext Outcome.Failed(
                when (res.reason) {
                    "audio_too_long" -> "这段话太长，服务端没收下（单句上限 20 秒），请分两句说"
                    else -> "服务端拒绝了这段音频（${res.reason}）"
                }
            )
        }
        // 「判为仅记录」是分流生效，不是故障（2026-09-11）：Hermes 按内容判断
        // 这句不是在跟它说话，于是只落库、不回复。归到 Skipped 一档。
        if (res.status == "skipped" || res.status == "no_alias"
            || res.status == "empty" || res.status == "loop_guard"
            || res.status == "not_owner" || res.status == "dup"
            || res.status == "noted") {
            c.talkEnd(turnId, 0L)
            // 传状态码而不是拼好的人话：文案统一由 describe() 出口，
            // 在这里拼会让「状态 → 文案」的映射散成两处，加一档就得改两个地方。
            return@withContext Outcome.Skipped(res.asrText, res.status)
        }
        if (res.replyText.isBlank()) {
            c.talkEnd(turnId, 0L)
            return@withContext Outcome.Failed("管家没有给出回复")
        }

        var playedMs = 0L
        if (res.audioUrl != null) {
            val bytes = c.downloadTalkAudio(res.audioUrl)
            if (bytes != null) playedMs = play(ctx, bytes)
        }
        // 播完才回调 end：服务端据此统计播报成功率，并删掉对话音频
        c.talkEnd(turnId, playedMs)
        Outcome.Ok(res.asrText, res.replyText, res.via, res.totalMs)
    }

    /**
     * 补拉一轮结果：`/api/talk/audio` 没回来时，回头问服务端要。
     *
     * 该端点是**同步**跑完 ASR → Hermes → TTS 才返回的，Hermes 侧最坏
     * `DH_HERMES_TIMEOUT(30s) × DH_HERMES_RETRY(3)` 会超过客户端读超时。
     * 超时只说明「这一次请求没等到」，不代表服务端没算完——结果早已写进
     * 服务端内存态，再问一次就能拿到，没必要让用户白说一遍。
     *
     * 节奏取 500ms × 12 ≈ 6s（规格 §5.3 给的是 200ms × 30 = 6s，同一时间窗但
     * 请求数少一个量级）。判终态用 [MacClient.TalkResult.terminal] 白名单——
     * 服务端未处理完时回的是 `open` 而不是 `pending`，只认 pending 会立刻误判。
     */
    private suspend fun pollReply(c: MacClient, turnId: String): MacClient.TalkResult? {
        repeat(12) {
            delay(500)
            val r = c.talkReply(turnId)
            if (r != null && r.terminal) return r
        }
        return null
    }

    private fun describe(o: Outcome): String = when (o) {
        is Outcome.Ok -> "管家：${o.reply}"
        is Outcome.Skipped -> when (o.reason) {
            // 分流生效：这句不是在跟管家说话，已记录但不打扰（2026-09-11）
            "noted" -> "已记录（这句不是在跟管家说话）"
            "no_alias" -> "未听到唤醒词"
            // 熔断不是故障，是防护生效。必须给出可执行的下一步，否则用户
            // 只会看到「不响应」并以为程序坏了。
            "loop_guard" -> "检测到回声自激，已暂停应答；请戴耳机或改用「手动」模式"
            "not_owner" -> "这个角色没被管家认出来"
            // 同样是防护生效。说清「为什么没答」，否则用户会以为漏听了。
            "dup" -> "和前一句重复，已跳过"
            "dsh_cooldown" -> "刚刚已尝试打开 DeepSeek Harness Go"
            "dsh_notified" -> "已发通知，请点击通知打开 DeepSeek Harness Go"
            "dsh_bg_blocked" -> "手机在后台无法直接打开，请手动打开 DeepSeek Harness Go"
            else -> "没有有效语音"
        }
        is Outcome.Failed -> o.msg
    }

    /**
     * 开一个 16kHz 单声道 [AudioRecord]（已初始化、**未** start）。失败返回 null。
     *
     * AudioSource 用 `MIC` 而不是 `VOICE_RECOGNITION`：后者在本机 MIUI 上曾被实测
     * 返回纯静音（1e-13 量级，原始音源被系统保留），采集服务为此早就换成了 MIC。
     * 对话录音这里一直没跟上——两个 AudioRecord 走不同音源，一旦系统策略变化就会
     * 出现「手动对话录出一段无声 wav」这种极难定位的故障。统一成 MIC。
     */
    private fun openMic(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            Log.w(TAG, "AudioRecord.getMinBufferSize 返回 $minBuf")
            return null
        }
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, SR,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4
            )
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord 创建失败", e)
            return null
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "AudioRecord 未初始化")
            rec.release()
            return null
        }
        return rec
    }

    /** 录 [seconds] 秒 16kHz 单声道 PCM 到 WAV。失败返回 false（不抛异常）。 */
    private suspend fun recordFixedWav(seconds: Int, out: File): Boolean =
        withContext(Dispatchers.IO) {
            val rec = openMic() ?: return@withContext false
            val w = WavWriter(out, SR)
            try {
                w.start()
                rec.startRecording()
                val buf = ShortArray(1024)
                val target = SR * seconds
                var got = 0
                while (got < target && kotlinx.coroutines.currentCoroutineContext().isActive) {
                    // 用非阻塞的 read：超时返回 0 就继续转，避免 read 卡死整个协程
                    val n = rec.read(buf, 0, minOf(buf.size, target - got))
                    if (n < 0) {
                        Log.w(TAG, "AudioRecord.read 返回 $n")
                        break
                    }
                    if (n > 0) {
                        w.write(buf, 0, n)
                        got += n
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "录音过程异常", e)
            } finally {
                runCatching { rec.stop() }
                runCatching { rec.release() }
                runCatching { w.close() }
            }
            out.exists() && out.length() > 44
        }

    /**
     * 录到「用户说完」为止，而不是固定秒数。返回是否录到了有效内容。
     *
     * 断句用对话专用 VAD（[SherpaVad.forTalk]，静音 0.45s 出段）。**必须在拿到
     * 第一段之前一直录**——「亖米」两个字不到 0.4s，任何固定前置等待都可能把
     * 唤醒词本身切掉。两道兜底：
     *  ① 开口前 [NO_SPEECH_GIVEUP_MS] 内始终没出段 → 判定用户没开口，放弃上传
     *     （比「录满 6 秒再传一段静音」省一次往返，也让用户更早知道没录上）；
     *  ② 总时长到 [maxSeconds] → 硬停，防止有人对着手机长篇大论把请求撑爆。
     *
     * 音频**整段连续写入**（不是只写 VAD 切出的语音段）：服务端要的是自然连续的
     * 音频，中间短停顿由它自己的 VAD/ASR 处理，客户端不该替它裁剪。
     */
    private suspend fun recordVadWav(ctx: Context, maxSeconds: Int, out: File): Boolean =
        withContext(Dispatchers.IO) {
            val rec = openMic() ?: return@withContext false
            val vad = try {
                SherpaVad.forTalk(ctx.assets, maxSpeechSeconds = maxSeconds.toFloat())
            } catch (e: Exception) {
                // 拿不到 VAD 就退回定长录音：宁可多等几秒，也不能直接不让用户说话
                Log.w(TAG, "对话 VAD 创建失败，退回定长 ${TALK_VAD_FALLBACK_SEC}s", e)
                rec.release()
                return@withContext recordFixedWav(TALK_VAD_FALLBACK_SEC, out)
            }

            val w = WavWriter(out, SR)
            val started = System.currentTimeMillis()
            var lastVoiceAt = 0L
            var spoke = false
            try {
                w.start()
                rec.startRecording()
                val buf = ShortArray(1024)
                while (true) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n < 0) {
                        Log.w(TAG, "AudioRecord.read 返回 $n")
                        break
                    }
                    if (n == 0) { delay(5); continue }
                    w.write(buf, 0, n)
                    vad.feed(buf.copyOf(n).toFloatPcm())
                    var hit = false
                    while (vad.hasSegment) {
                        vad.nextSegment()?.let { hit = true }
                        vad.pop()
                    }
                    val now = System.currentTimeMillis()
                    if (hit) {
                        spoke = true
                        lastVoiceAt = now
                    }
                    if (!spoke && now - started >= NO_SPEECH_GIVEUP_MS) {
                        Log.i(TAG, "对话录音：${NO_SPEECH_GIVEUP_MS}ms 内无语音，放弃")
                        break
                    }
                    if (spoke && now - lastVoiceAt >= TALK_TAIL_SILENCE_MS) break
                    if (now - started >= maxSeconds * 1000L) break
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "对话录音异常", e)
            } finally {
                runCatching { rec.stop() }
                runCatching { rec.release() }
                runCatching { vad.close() }
                runCatching { w.close() }
            }
            Log.i(TAG, "对话录音结束: spoke=$spoke 时长=${(System.currentTimeMillis() - started)}ms")
            spoke && out.exists() && out.length() > 44
        }

    /**
     * 播放一段 wav，返回实际播放时长（ms）。失败返回 0。
     *
     * ## 回声自激防护（2026-09-10 修）
     *
     * AUTO 模式下 TTS 是**外放**的，而麦克风一直在录。播报期间若不挂起拾音，
     * 播报内容会被录进下一段 → 送服务端 → ASR 认出唤醒词（管家回复常以「亖米」
     * 开头）→ 再调管家 → 再外放，形成无限自激环：实测措辞逐轮复制、音色相近
     * （「亖米，开灯」反复出现）。
     *
     * 防护分两层：
     *  ① 播报全程置 [CaptureState.playingBack]，`recordLoop` 会排空缓冲而不喂 VAD
     *     （与「录音回放」复用同一道闸，见 `AppViewModel.togglePlayback`）；
     *  ② 播完再保持 [TALK_PLAY_TAIL_MS] 的静默期——扬声器停振 ≠ 声音消失，
     *     腔体余响、房间混响、麦克风 AGC 回落都需要时间，立刻恢复拾音会把
     *     尾巴切成一段「含唤醒词」的短音频，等于把自激环的入口留在原地。
     *
     * 音轨用 `USAGE_ASSISTANT`（回放用的是 `USAGE_MEDIA`）：走语音助手音量，
     * 与媒体音量解耦，用户调小音乐不会误伤管家回话。
     *
     * ⚠️ 静默期的 `delay` 必须包在 [NonCancellable] 里：本函数跑在
     * [scope] 的独立协程上，若此时进程被回收/作用域被取消，普通 `delay` 会立刻
     * 抛 CancellationException 跳过后续赋值，`playingBack` 就永久卡在 true，
     * 表现为「说完一句话后再也不录音了」。
     */
    private suspend fun play(ctx: Context, bytes: ByteArray): Long = withContext(Dispatchers.IO) {
        val f = File(ctx.cacheDir, "talk_reply.wav")
        return@withContext try {
            f.writeBytes(bytes)
            val mp = MediaPlayer()
            var ms = 0L
            var played = 0L
            try {
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                mp.setDataSource(f.absolutePath)
                mp.prepare()
                ms = mp.duration.toLong()
                played = ms
                // 消费掉上一轮可能残留的打断请求：不清的话「用户打断过 A 轮」
                // 会让紧随其后的 B 轮一开播就被掐掉。
                playInterrupted = false
                // ① 挂起拾音：先置位再 start，宁可早关 1 帧也不漏掉起播瞬间
                CaptureState.talkPlaying = true
                CaptureState.playingBack = true
                val startedAt = System.currentTimeMillis()
                mp.start()
                // 等播放结束再释放，否则会「刚出声就被掐断」
                val deadline = startedAt + ms + 5000
                var interrupted = false
                while (mp.isPlaying && System.currentTimeMillis() < deadline) {
                    if (playInterrupted) { interrupted = true; break }
                    delay(50)
                }
                if (interrupted) {
                    runCatching { mp.stop() }
                    // 报「实际播了多久」而不是音频总时长：打断后若照报总时长，
                    // 服务端统计的播报成功率会虚高。
                    played = (System.currentTimeMillis() - startedAt).coerceAtMost(ms)
                }
                // ② 静默期：清标志放到 delay 之后，让余响彻底衰减掉。
                //    被打断时扬声器已静音，只留一个短尾（不是 0——停振瞬间仍有
                //    腔体余响，立刻恢复拾音会把尾巴切进下一段）。
                withContext(NonCancellable) {
                    delay(if (interrupted) TALK_INTERRUPT_TAIL_MS else TALK_PLAY_TAIL_MS)
                }
            } finally {
                runCatching { mp.release() }
                CaptureState.playingBack = false
                CaptureState.talkPlaying = false
            }
            played
        } catch (e: Exception) {
            Log.w(TAG, "播放失败", e)
            CaptureState.playingBack = false
            CaptureState.talkPlaying = false
            0L
        } finally {
            runCatching { f.delete() }
        }
    }

    private const val TAG = "TalkController"
    private const val SR = 16000

    /**
     * 播报结束后的静默期（ms）。扬声器停振 ≠ 声音消失：腔体余响 + 房间混响 +
     * 麦克风 AGC 从「听到大音量」回落都需要时间，800ms 足以让残余能量衰减到
     * 环境底噪量级。设为 0 会在恢复拾音的瞬间把尾部切成一段短音频。
     */
    private const val TALK_PLAY_TAIL_MS = 800L

    /**
     * 被打断后的静默期（ms）。比自然播完短得多：打断时我们主动停了扬声器，
     * 没有「把最后一句念完」的余响，只剩腔体阻尼的尾巴。400ms 够衰减到环境底噪，
     * 又不至于让用户觉得「按了停止还在等」。
     */
    private const val TALK_INTERRUPT_TAIL_MS = 400L

    /**
     * 会话 ID 的时间分桶宽度（ms）。**只在采集没跑、拿不到采集会话 id 时**用：
     * 同一个 10 分钟窗口内的连续提问算一次会话，共享多轮上下文；隔久了自然
     * 开新会话，避免把「昨天问的那句话」当成上文。
     */
    private const val TALK_SESSION_BUCKET_MS = 10 * 60 * 1000L

    /** 自适应录音的总时长上限（秒）。超过就硬停，防止有人长篇大论撑爆请求。 */
    private const val TALK_VAD_MAX_SEC = 15

    /**
     * 开口超时（ms）：这段时间内 VAD 一段都没切出来，就判定用户没开口。
     * 5 秒比「录满固定秒数再上传」体验好——用户更快知道没录上，也省一次往返。
     */
    private const val NO_SPEECH_GIVEUP_MS = 5000L

    /**
     * 说完之后的确认静默（ms）。VAD 自己的 minSilence 是 0.45s，这里再等
     * 400ms 才收尾：中间停顿超过 0.85s 才算「说完」。纯粹用 VAD 的 0.45s
     * 会把「亖米，把客厅的灯…（停顿）…打开」从中间截断。
     */
    private const val TALK_TAIL_SILENCE_MS = 400L

    /** VAD 不可用时的定长录音兜底秒数（宁可多等，也不能不让用户说话）。 */
    private const val TALK_VAD_FALLBACK_SEC = 6
}
