package com.symi.digitalhuman.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.symi.digitalhuman.App
import com.symi.digitalhuman.R
import com.symi.digitalhuman.audio.KeywordGate
import com.symi.digitalhuman.audio.SherpaVad
import com.symi.digitalhuman.audio.toFloatPcm
import com.symi.digitalhuman.audio.toShortPcm
import com.symi.digitalhuman.data.AppDatabase
import com.symi.digitalhuman.data.Segment
import com.symi.digitalhuman.data.SegmentStatus
import com.symi.digitalhuman.data.Session
import com.symi.digitalhuman.data.SettingsStore
import com.symi.digitalhuman.data.TalkMode
import com.symi.digitalhuman.data.SegmentPlanner
import com.symi.digitalhuman.sync.PhoneTelemetry
import com.symi.digitalhuman.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * microphone 前台服务：AudioRecord 16kHz PCM → Silero VAD 切段 → WAV 落盘（WAL）。
 * 只录音不转写；触发源消失时由 GuardService 发 [ACTION_STOP]。
 */
class CaptureService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * 对话段队列：录音循环只负责投递，唤醒词判定 / 落盘 / 上传都在
     * [consumeTalkLoop] 里做。
     *
     * 容量 8：够吸收突发，满了就丢**新**段。对话段是「及时才有效」的时效数据，
     * 堆积几十秒前的旧指令毫无意义；而阻塞录音循环会丢真实的日记语料——两害相权，
     * 丢对话段。
     */
    private val talkQueue = Channel<ShortArray>(capacity = 8)

    private var sessionId: Long = -1L
    private var segIndex = 0
    private var savedSpeechMs = 0L
    private var recordJob: Job? = null

    @Volatile private var activeRecord: AudioRecord? = null
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null
    private var lastSilenceEventAt = 0L
    private var lastSilenceRestartAt = 0L
    private var lastStallLogAt = 0L

    // 合并缓冲与采样时钟锚点（0.1.8）：段真实起点用 SpeechSegment.start 采样下标推算，
    // 不再用「落盘墙钟 − 段长」（后者含 VAD 静音判定与合并延迟，时间戳会漂几秒）。
    private var pendingStartMs = 0L
    private var pendingAudioEndMs = 0L
    private var vadSample0WallMs = 0L

    /** 前台服务是否已在 onCreate 中成功挂起通知 */
    private var foregroundReady = false

    override fun onCreate() {
        super.onCreate()
        // Android 14+（targetSdk 36）：从后台启动 microphone 前台服务会被系统拒绝，
        // startForeground() 抛 SecurityException。若异常逃出 onCreate，进程直接崩溃，
        // 再叠加 onStartCommand 的 START_STICKY →「启动→崩溃→自动重启」死循环（实测已复现）。
        // 因此这里必须兜住，改为记录事件 + 发恢复通知 + 主动 stopSelf。
        foregroundReady = try {
            startAsForeground()
            true
        } catch (e: Exception) {
            onForegroundBlocked(e)
            false
        }
        if (Build.VERSION.SDK_INT >= 29) registerAudioSilenceCallback()
    }

    /**
     * 监听 Android 官方 AudioRecordingConfiguration.isClientSilenced（API 29+）。
     * 系统在麦克风被其它应用抢占、后台录音策略限制时会将本客户端静音（AudioRecord 持续吐全零帧），
     * 旧代码完全感知不到，表现为「录音循环活着、却二三十分钟一个段都没有」。
     */
    @androidx.annotation.RequiresApi(29)
    private fun registerAudioSilenceCallback() {
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val cb = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                    val list = configs.orEmpty()
                    CaptureState.activeRecorderCount = list.size
                    val rec = activeRecord
                    val sid = rec?.let { runCatching { it.audioSessionId }.getOrDefault(0) } ?: 0
                    val silenced = if (sid > 0) {
                        list.any { c ->
                            runCatching { c.isClientSilenced && c.clientAudioSessionId == sid }.getOrDefault(false)
                        }
                    } else false
                    CaptureState.micSilencedBySystem = silenced
                }
            }
            am.registerAudioRecordingCallback(cb, null)
            recordingCallback = cb
            // 同步一次当前活跃录音列表
            runCatching { cb.onRecordingConfigChanged(am.activeRecordingConfigurations) }
        }
    }

    /** 前台化失败：绝不把异常抛给框架 */
    private fun onForegroundBlocked(e: Exception) {
        CaptureState.captureRunning = false
        // 去重（2026-09-27）：start() 改成「先试后降级」后，被拒时会**每个探测周期重试一次**，
        // 而每次失败都写一条事件 → 一天能写几千行，正是要消灭的日志/库刷屏。
        // 只在本次「受阻期」的第一次记录 + 挂通知；恢复成功时 pendingRecoverNotify
        // 会被清掉（见 startCapture 路径），下次再受阻仍会如实记一条。
        if (CaptureState.pendingRecoverNotify) { stopSelf(); return }
        CaptureState.pendingRecoverNotify = true
        runCatching { RecoveryNotifier.notify(this, e.message ?: "FGS blocked") }
        PhoneTelemetry.reportSoon(this)
        val msg = e.message?.take(140) ?: e.javaClass.simpleName
        scope.launch {
            runCatching {
                AppDatabase.get(applicationContext).serviceEventDao().insert(
                    com.symi.digitalhuman.data.ServiceEvent(
                        type = "CAPTURE_BLOCKED",
                        detail = "后台启动麦克风前台服务被系统拒绝：$msg"
                    )
                )
            }
        }
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 前台化失败时不能再返回 START_STICKY，否则系统会不断重拉本服务
        if (!foregroundReady) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> { stopCapture("TRIGGER_GONE"); return START_NOT_STICKY }
            ACTION_RESTART -> {
                restartCapture(intent?.getStringExtra(EXTRA_TRIGGER_DETAIL) ?: "requested")
                return START_STICKY
            }
            ACTION_PAUSE -> { pauseCapture(); return START_STICKY }
            ACTION_RESUME -> { resumeCapture(
                intent.getStringExtra(EXTRA_TRIGGER_TYPE) ?: "AUTO",
                intent.getStringExtra(EXTRA_TRIGGER_DETAIL) ?: "")
                return START_STICKY }
            else -> startCapture(intent?.getStringExtra(EXTRA_TRIGGER_TYPE) ?: "MANUAL",
                                 intent?.getStringExtra(EXTRA_TRIGGER_DETAIL) ?: "",
                                 intent?.getLongExtra(EXTRA_SESSION_ID, -1L) ?: -1L)
        }
        return START_STICKY
    }

    private fun startAsForeground() {
        val n: Notification = buildNotification("正在记录您附近的语音")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else startForeground(NOTIF_ID, n)
    }

    /**
     * 构建前台通知。文案由 [captureStatusText] 动态生成。
     *
     * 用户 2026-09-11 反馈「讲了 20 分钟没有任何数据」，而通知栏当时只有一句
     * 静态的「正在记录您附近的语音」——在录音却切不出段时看不出任何异常。
     * 现在直接显示「已录 N 段 · 最近 HH:mm」，下拉通知栏即可自检；若连这条
     * 通知都不见了，说明进程已被系统强停（装机 / Force Stop），需要手动打开 App。
     */
    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, App.CHANNEL_CAPTURE)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("语料采集中")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(openAppIntent())
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    private fun openAppIntent(): PendingIntent =
        PendingIntent.getActivity(
            this, 12, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /**
     * 采集活性文案：以「最近落盘」为准，而不是录音心跳。
     * 心跳只证明 AudioRecord 还在读数，切不出段时它照样新鲜，看不出问题。
     */
    private fun captureStatusText(): String {
        if (CaptureState.micSilencedBySystem) return "麦克风被系统静音中 · 请点开 App"
        val last = CaptureState.lastSegmentAt
        if (last <= 0L) return "等待语音…（本次启动后尚无段落盘）"
        val hhmm = SimpleDateFormat("HH:mm", Locale.US).format(Date(last))
        val mins = (System.currentTimeMillis() - last) / 60_000L
        // 2026-12-23 文案修正：原来「已 690 分钟无新段」在清晨/安静环境会让人以为采集坏了。
        // 采集循环只要还在跑就是正常静默（VAD 在等有效人声），用「静默中」表达。
        val gap = if (mins >= 30) "（静默中）" else ""
        return "已录 $segIndex 段 · 最近 $hhmm$gap"
    }

    /** 刷新前台通知（任何失败都不能影响录音链路） */
    private fun refreshNotification() {
        if (!foregroundReady) return
        runCatching {
            androidx.core.app.NotificationManagerCompat.from(this)
                .notify(NOTIF_ID, buildNotification(captureStatusText()))
        }
    }

    private fun startCapture(triggerType: String, triggerDetail: String, existingSessionId: Long) {
        // 预热 ASR（2026-11-30）：229MB 模型首次加载 1-2 秒，
        // 放在采集启动时后台做，避免第一段录音转写要等。
        scope.launch { com.symi.digitalhuman.local.LocalPipeline.warmUp(this@CaptureService) }

        if (CaptureState.captureRunning) {
            // 服务活着但被触发暂停（AUTO 双触发全离线）→ 不是重复启动，而是恢复采集
            if (CaptureState.triggerPaused) resumeCapture(triggerType, triggerDetail)
            return
        }
        // 2026-12-20 修：onStartCommand 连续两次触发时，原来 captureRunning 要等协程
        // 插入 session 后才置 true，两个协程都通过检查 → 双 recordLoop（实测开机/装机后
        // 两个 AudioRecord 会话同时跑，CPU 16%→32%，两个循环轮流抢同一份状态）。
        // onStartCommand 在主线程串行，这里同步占位即可，协程里不再重复赋值。
        CaptureState.captureRunning = true
        recordJob = scope.launch {
            try {
                val db = AppDatabase.get(applicationContext)
                val sid = if (existingSessionId > 0) existingSessionId
                else db.sessionDao().insert(
                    Session(startedAt = System.currentTimeMillis(), triggerType = triggerType, triggerDetail = triggerDetail)
                )
                sessionId = sid
                CaptureState.sessionId = sessionId
                CaptureState.triggerPaused = false
                CaptureState.pendingRecoverNotify = false
                // 采集真的跑起来了 → 撤掉「点击恢复」通知，别让两条矛盾通知并存
                runCatching { RecoveryNotifier.cancel(this@CaptureService) }
                CaptureState.lastCaptureAliveAt = System.currentTimeMillis()
                db.serviceEventDao().insert(
                    com.symi.digitalhuman.data.ServiceEvent(type = "CAPTURE_STARTED", detail = "session=$sessionId")
                )
                acquireWakeLock()
                recordLoop()
            } catch (e: Exception) {
                android.util.Log.e(TAG, "启动采集失败: ${e.message}", e)
                runCatching {
                    AppDatabase.get(applicationContext).serviceEventDao().insert(
                        com.symi.digitalhuman.data.ServiceEvent(
                            type = "CAPTURE_LOOP_ERROR",
                            detail = "${e.javaClass.simpleName}: ${(e.message ?: "").take(120)}"
                        )
                    )
                }
                CaptureState.captureRunning = false
                PhoneTelemetry.reportSoon(applicationContext)
                stopSelf()
                // 立即请 Guard 重估拉起，不必干等 60s 自检
                runCatching { GuardService.requestRestore(applicationContext) }
            }
        }
    }

    private fun openMicRecorder(minBuf: Int): AudioRecord? = try {
        // AudioSource.MIC：VOICE_RECOGNITION 在此 MIUI 返回纯静音，只能用 MIC。
        val r = AudioRecord(
            MediaRecorder.AudioSource.MIC, SR, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, SR * 2),
        )
        if (r.state == AudioRecord.STATE_INITIALIZED) {
            r.startRecording()
            r
        } else {
            runCatching { r.release() }
            null
        }
    } catch (e: Exception) {
        android.util.Log.e(TAG, "AudioRecord 打开失败: ${e.message}", e)
        null
    }

    private suspend fun drainMainVad(db: AppDatabase, dir: File, vad: SherpaVad) {
        while (vad.hasSegment) {
            val seg = vad.nextSegment() ?: break
            val startMs = (vadSample0WallMs + seg.start * 1000L / SR).let { if (it > 0) it else System.currentTimeMillis() - seg.samples.size * 1000L / SR }
            handleSegment(db, dir, seg.samples.toShortPcm(), startMs)
            vad.pop()
        }
    }

    private fun drainTalkVad(talkVad: SherpaVad) {
        while (talkVad.hasSegment) {
            val seg = talkVad.nextSegment() ?: break
            handleTalkSegment(seg.samples.toShortPcm())
            talkVad.pop()
        }
    }

    private suspend fun recordLoop() {
        val db = AppDatabase.get(applicationContext)
        val minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        var record = openMicRecorder(minBuf) ?: run {
            db.serviceEventDao().insert(com.symi.digitalhuman.data.ServiceEvent(type = "CAPTURE_ERROR", detail = "AudioRecord 初始化失败 minBuf=$minBuf"))
            stopCapture("SERVICE_DIED"); return
        }
        activeRecord = record

        var vad = try { SherpaVad(assets) } catch (e: Exception) {
            android.util.Log.e(TAG, "VAD 初始化失败: ${e.message}", e)
            db.serviceEventDao().insert(com.symi.digitalhuman.data.ServiceEvent(type = "CAPTURE_ERROR", detail = "VAD init: ${e.message}"))
            runCatching { record.stop() }; record.release(); activeRecord = null
            stopCapture("SERVICE_DIED"); return
        }
        var nextVadRecycleAt = System.currentTimeMillis() + VAD_RECYCLE_MS
        var talkVad = try { SherpaVad.forTalk(assets) } catch (e: Exception) {
            null
        }
        val talkJob: Job? = if (talkVad != null) scope.launch { consumeTalkLoop() } else null
        android.util.Log.i(TAG, "recordLoop 开始: session=$sessionId minBuf=$minBuf talkVad=${talkVad != null}")

        val dir = sessionDir()
        val chunk = ShortArray(512)
        var dbgChunks = 0
        var lastDbgState = ""
        val fedPcmKeepAlive = ArrayDeque<FloatArray>()
        vadSample0WallMs = System.currentTimeMillis()
        CaptureState.lastAudioReadAt = System.currentTimeMillis()
        CaptureState.lastNonZeroAudioAt = System.currentTimeMillis()
        var lastChunkReadAt = System.currentTimeMillis()
        var wasPaused = false
        var pausedSince = 0L
        var zeroSinceLocal = 0L

        try {
            while (CaptureState.captureRunning && kotlinx.coroutines.currentCoroutineContext().isActive) {
                val now = System.currentTimeMillis()
                CaptureState.lastCaptureAliveAt = now
                val n = record.read(chunk, 0, chunk.size)
                if (n <= 0) {
                    if (now - lastChunkReadAt > 20_000L) {
                        if (now - lastStallLogAt > 30_000L) {
                            lastStallLogAt = now
                            android.util.Log.w(TAG, "AudioRecord.read 返回 $n 持续 ${(now - lastChunkReadAt) / 1000}s")
                            db.serviceEventDao().insert(
                                com.symi.digitalhuman.data.ServiceEvent(
                                    type = "CAPTURE_AUDIO_STALLED",
                                    detail = "read=$n idle=${(now - lastChunkReadAt) / 1000}s"
                                )
                            )
                            PhoneTelemetry.reportSoon(this)
                        }
                    }
                    delay(10)
                    continue
                }
                lastChunkReadAt = now
                CaptureState.lastAudioReadAt = now

                // 全零数字帧检测：真实麦克风物理底噪绝不会连续几十秒每个采样点都是 0/±1，
                // 只有系统对客户端静音（mic silencing）才会吐纯零 PCM。
                var maxAbs = 0
                for (i in 0 until n) {
                    val a = kotlin.math.abs(chunk[i].toInt())
                    if (a > maxAbs) maxAbs = a
                }
                if (maxAbs > 1) {
                    CaptureState.zeroAudioSince = 0L
                    zeroSinceLocal = 0L
                    CaptureState.lastNonZeroAudioAt = now
                } else {
                    if (CaptureState.zeroAudioSince == 0L) CaptureState.zeroAudioSince = now
                    if (zeroSinceLocal == 0L) zeroSinceLocal = now
                }
                val dbfs = rmsDbfs(chunk, n)
                CaptureState.audioRmsDbfs = CaptureState.audioRmsDbfs * 0.85f + dbfs * 0.15f
                CaptureState.level = rmsLevel(chunk, n)

                val pausedNow = CaptureState.capturePaused || CaptureState.triggerPaused ||
                    CaptureState.playingBack || CaptureState.talkPlaying
                if (pausedNow) {
                    if (!wasPaused) {
                        wasPaused = true
                        pausedSince = now
                        // 进入暂停前先把已说出口、还压在 VAD 与合并缓冲里的尾段落盘——
                        // 旧代码直接 continue，暂停前正在说的半句话被静默丢弃。
                        runCatching { vad.flush(); drainMainVad(db, dir, vad) }
                        flushPendingSeg(db, dir)
                        talkVad?.let { tv -> runCatching { tv.flush(); drainTalkVad(tv) } }
                        android.util.Log.i(TAG, "进入拾音暂停，已冲刷尾段 (capturePaused=${CaptureState.capturePaused} triggerPaused=${CaptureState.triggerPaused} playingBack=${CaptureState.playingBack} talkPlaying=${CaptureState.talkPlaying})")
                    }
                    CaptureState.level = 0f
                    delay(15)
                    continue
                }
                if (wasPaused) {
                    wasPaused = false
                    // 恢复拾音重建 VAD：Silero RNN 隐状态不能跨非连续录音间隙续算，
                    // 否则旧状态（尤其 trigger/temp_end 卡住）会导致恢复后长期切不出段。
                    val nv = runCatching { SherpaVad(assets) }.getOrNull()
                    val nt = if (talkVad != null) runCatching { SherpaVad.forTalk(assets) }.getOrNull() else null
                    if (nv != null && (talkVad == null || nt != null)) {
                        runCatching { vad.close() }
                        runCatching { talkVad?.close() }
                        vad = nv
                        talkVad = nt
                    }
                    vadSample0WallMs = now
                    nextVadRecycleAt = now + VAD_RECYCLE_MS
                    CaptureState.zeroAudioSince = 0L
                    zeroSinceLocal = 0L
                    db.serviceEventDao().insert(
                        com.symi.digitalhuman.data.ServiceEvent(
                            type = "CAPTURE_UNPAUSED",
                            detail = "resumed after ${(now - pausedSince) / 1000}s session=$sessionId"
                        )
                    )
                    android.util.Log.i(TAG, "从暂停恢复拾音，已重置 VAD，间隔 ${(now - pausedSince) / 1000}s")
                }

                // 系统静音/全零帧监测与 AudioRecord 自愈重建
                val sysSilenced = CaptureState.micSilencedBySystem
                val zeroStreakMs = if (zeroSinceLocal > 0L) now - zeroSinceLocal else 0L
                if (sysSilenced || zeroStreakMs >= 20_000L) {
                    if (now - lastSilenceEventAt > 300_000L) {
                        lastSilenceEventAt = now
                        db.serviceEventDao().insert(
                            com.symi.digitalhuman.data.ServiceEvent(
                                type = "MIC_SILENCED",
                                detail = "sys=$sysSilenced zeroSec=${zeroStreakMs / 1000} activeRec=${CaptureState.activeRecorderCount}"
                            )
                        )
                        PhoneTelemetry.reportSoon(this)
                    }
                    if (zeroStreakMs >= 60_000L && now - lastSilenceRestartAt >= 300_000L) {
                        lastSilenceRestartAt = now
                        val fresh = openMicRecorder(minBuf)
                        if (fresh != null) {
                            runCatching { record.stop() }
                            runCatching { record.release() }
                            record = fresh
                            activeRecord = fresh
                            val nv = runCatching { SherpaVad(assets) }.getOrNull()
                            if (nv != null) { runCatching { vad.close() }; vad = nv }
                            val nt = if (talkVad != null) runCatching { SherpaVad.forTalk(assets) }.getOrNull() else null
                            if (nt != null || talkVad == null) {
                                runCatching { talkVad?.close() }
                                talkVad = nt
                            }
                            vadSample0WallMs = now
                            zeroSinceLocal = now
                            CaptureState.zeroAudioSince = now
                            nextVadRecycleAt = now + VAD_RECYCLE_MS
                            db.serviceEventDao().insert(
                                com.symi.digitalhuman.data.ServiceEvent(
                                    type = "MIC_SILENCE_RESTART",
                                    detail = "reopened AudioRecord after ${zeroStreakMs / 1000}s silence"
                                )
                            )
                            android.util.Log.w(TAG, "持续静音 ${zeroStreakMs / 1000}s，已重建 AudioRecord 与 VAD")
                        }
                    }
                }

                if (++dbgChunks % 150 == 0) {
                    val st = "${vad.hasSegment}|${CaptureState.capturePaused}" +
                        "|${CaptureState.triggerPaused}|${CaptureState.playingBack}|${CaptureState.micSilencedBySystem}"
                    if (st != lastDbgState || dbgChunks % 1500 == 0) {
                        lastDbgState = st
                        android.util.Log.d(TAG, "dbg: chunks=$dbgChunks dbfs=${"%.1f".format(CaptureState.audioRmsDbfs)} " +
                            "hasSeg=${vad.hasSegment} paused=${CaptureState.capturePaused}/${CaptureState.triggerPaused}/${CaptureState.playingBack} silenced=${CaptureState.micSilencedBySystem}")
                    }
                    if (dbgChunks % 1500 == 0) refreshNotification()
                }

                val pcm = chunk.copyOf(n).toFloatPcm()
                vad.feed(pcm)
                val talkPcm = pcm.copyOf()
                talkVad?.feed(talkPcm)
                fedPcmKeepAlive.addLast(pcm)
                fedPcmKeepAlive.addLast(talkPcm)
                while (fedPcmKeepAlive.size > VAD_KEEPALIVE_ARRAYS) fedPcmKeepAlive.removeFirst()

                drainMainVad(db, dir, vad)
                talkVad?.let { drainTalkVad(it) }

                // 合并缓冲按墙钟超时冲刷：短句后长时间安静也会落盘，不会永远卡在内存里。
                if (pendingSeg != null && now - pendingEndAt >= PENDING_FLUSH_MS) {
                    flushPendingSeg(db, dir)
                }

                // VAD 定期重建（修复旧代码 nextVadRecycleAt=0L 导致只重建一次后永久失效）：
                // 仅在不在说话且无待取段的静音边界重建，不丢半句语音。
                if (nextVadRecycleAt > 0L && now >= nextVadRecycleAt) {
                    if (vad.isSpeaking || vad.hasSegment) {
                        nextVadRecycleAt = now + VAD_RECYCLE_RETRY_MS
                    } else {
                        val newVad = runCatching { SherpaVad(assets) }.getOrNull()
                        val newTalk = if (talkVad == null) null
                        else runCatching { SherpaVad.forTalk(assets) }.getOrNull()
                        if (newVad != null && (talkVad == null || newTalk != null)) {
                            runCatching { vad.close() }
                            runCatching { talkVad?.close() }
                            vad = newVad
                            talkVad = newTalk
                            fedPcmKeepAlive.clear()
                            vadSample0WallMs = System.currentTimeMillis()
                            nextVadRecycleAt = System.currentTimeMillis() + VAD_RECYCLE_MS
                            android.util.Log.i(TAG, "VAD 已定期重建，下次 ${VAD_RECYCLE_MS / 60_000} 分钟后")
                        } else {
                            nextVadRecycleAt = now + VAD_RECYCLE_RETRY_MS
                        }
                    }
                }
                delay(10)
            }
            runCatching { vad.flush(); drainMainVad(db, dir, vad) }
            talkVad?.let { runCatching { it.flush(); drainTalkVad(it) } }
            CaptureState.level = 0f
            flushPendingSeg(db, dir)
        } finally {
            try { record.stop() } catch (_: Exception) {}
            try { record.release() } catch (_: Exception) {}
            if (activeRecord === record) activeRecord = null
            vad.close()
            talkVad?.close()
            talkJob?.cancel()
        }
    }

    private fun rmsDbfs(chunk: ShortArray, n: Int): Float {
        if (n <= 0) return -80f
        var sum = 0.0
        for (i in 0 until n) { val v = chunk[i].toDouble(); sum += v * v }
        val r = kotlin.math.sqrt(sum / n)
        if (r < 1.0) return -80f
        return (20.0 * kotlin.math.log10(r / 32768.0)).toFloat().coerceIn(-80f, 0f)
    }

    /**
     * 对话段消费者。串行处理 [talkQueue] 里的每一段：
     * 本地唤醒词粗筛 → 落盘 → 送服务端。
     *
     * 唤醒词模型（4.6MB）在这里**惰性加载**：只在真正有对话段、且当前确实是
     * AUTO 模式时才加载。非对话用户（关闭 / 手动）永远不需要为它付内存与加载时间。
     * 加载失败不致命：降级成「不做本地筛选、所有段都上传」，功能仍可用，只是费流量
     * ——比整个 AUTO 模式失灵好得多。
     */
    private suspend fun consumeTalkLoop() {
        var gate: KeywordGate? = null
        var gateTried = false
        // 本地筛选「没生效」的原因只在第一次说明一次。
        //
        // 为什么必须留痕：`consumeTalkSegment` 只在 gate != null 时才打日志，
        // 于是「开关被关掉」与「模型加载失败」两种降级**在日志里完全静默**，
        // 排查时只能靠「一条唤醒词日志都没有」去反推——2026-09-10 排查
        // 「问了没反应 / 什么都能触发」时就卡在这里。明确打一行，下次一眼可见。
        var filterOffLogged = false
        try {
            for (samples in talkQueue) {
                try {
                    // 每段都重新读一次设置：设置页保存后 recordLoop 不会重启，
                    // 只有实时读取才能让「切成自动 / 切回手动」立即生效。
                    val st = SettingsStore(this).current()
                    if (st.talkMode != TalkMode.AUTO) continue
                    if (!st.talkKwsFilter) {
                        // 本地过滤被关掉：一律上传，唤醒词交给服务端判。
                        // 这是漏检的降级出口（详见 AppSettings.talkKwsFilter）。
                        if (!filterOffLogged) {
                            filterOffLogged = true
                            android.util.Log.i(TAG, "本地唤醒词过滤已关闭（设置项），对话段一律上传")
                        }
                        consumeTalkSegment(null, samples)
                        continue
                    }
                    if (!gateTried) {
                        gateTried = true
                        gate = try {
                            KeywordGate(assets)
                        } catch (e: Exception) {
                            android.util.Log.w(TAG, "唤醒词模型加载失败，本次会话对话段直接上传: ${e.message}")
                            null
                        }
                    }
                    if (gate == null && !filterOffLogged) {
                        filterOffLogged = true
                        android.util.Log.w(TAG, "本地唤醒词模型不可用，对话段一律上传（服务端仍会判唤醒词）")
                    }
                    consumeTalkSegment(gate, samples)
                } catch (e: Exception) {
                    // 单段失败不能拖垮消费者，否则后面所有对话段都堵死
                    android.util.Log.w(TAG, "对话段处理异常", e)
                }
            }
        } finally {
            gate?.close()
        }
    }

    /**
     * 处理一个对话段：本地判一次唤醒词，结果**只作为线索**随请求带上
     * （`X-Has-Alias`），不决定上传与否 —— 2026-09-11 起，要不要应答由智能体
     * 按**内容**判断，本地这一步只是帮它多一条「这是在叫我」的证据。
     *
     * 落盘的临时文件由 TalkController 负责删。
     */
    private suspend fun consumeTalkSegment(gate: KeywordGate?, samples: ShortArray) {
        val durationMs = samples.size * 1000L / SR
        if (durationMs < TALK_SEGMENT_MIN_MS) return
        if (avgRms(samples) < MIN_SEGMENT_RMS) return

        // 本地 KWS：从「硬门」降级为「提示」（2026-09-11 重新规划）。
        //
        // 旧实现在这里直接 `return` —— 本地没听到唤醒词的段**根本不落盘、不上传**，
        // 服务端连它存在过都不知道。叠加服务端自己还有一道同样的门，实测
        // talk_message 里 930 轮有 753 轮（81%）被两侧一起丢掉：用户说了话，
        // 全链路没有任何一处处理它。
        //
        // 现在的分工是「有语意就上传，要不要应答由 Hermes 按内容判断」，
        // 所以本地判定只作为一条线索随请求带上去（`X-Has-Alias`），
        // 不再决定上传与否。噪声与时长门槛（上面的 TALK_SEGMENT_MIN_MS / avgRms）
        // 保留——那是信号质量筛选，与语义无关。
        val kwsHit = gate?.detect(samples.toFloatPcm())
        if (gate != null) {
            if (kwsHit == null) {
                android.util.Log.d(TAG, "本地未命中唤醒词，仍上传交服务端判定 (dur=${durationMs}ms)")
            } else {
                android.util.Log.i(TAG, "本地命中唤醒词「$kwsHit」，上传 (dur=${durationMs}ms)")
            }
        }

        val dir = File(cacheDir, "talk").apply { mkdirs() }
        val file = File(dir, "auto_${System.currentTimeMillis()}.wav")
        try {
            val writer = com.symi.digitalhuman.audio.WavWriter(file, SR)
            writer.start()
            writer.write(samples)
            writer.close()
        } catch (e: Exception) {
            android.util.Log.w(TAG, "对话段落盘失败: ${e.message}")
            return
        }
        // ephemeral=true：临时产物，TalkController 无论成功失败都会删掉它
        com.symi.digitalhuman.sync.TalkController.onSegmentSaved(
            this, file, ephemeral = true, hasAlias = kwsHit != null)
    }

    /** 平滑后的电平（跨 chunk 保持，快攻慢放） */
    private var smoothLevel = 0f

    /**
     * dBFS 电平映射（0~1）——录音电平计的行业标法（微信/WhatsApp 同款思路）：
     *   db = 20·log10(rms / 32768)
     * 正常交谈距离语音 ≈ -30 ~ -18 dBFS，耳语 ≈ -40，环境噪声底 ≈ -55 ~ -45。
     * 线性映射 [-50, -3] dBFS → 0~1：正常讲话约 0.4~0.7 高度，只有贴近大喊才接近满格，
     * 声音的大小界限在柱子上可分辨（旧版 rms/3000 线性归一，正常讲话直接满格）。
     * 平滑采用快攻慢放：上升立即跟随（反应灵敏），回落按系数衰减（柱子不闪跳）。
     * 注：android.media.Visualizer 只支持播放输出，麦克风输入电平计的标准实现即本算法。
     */
    private fun rmsLevel(chunk: ShortArray, n: Int): Float {
        var sum = 0.0
        for (i in 0 until n) { val v = chunk[i].toDouble(); sum += v * v }
        val r = kotlin.math.sqrt(sum / kotlin.math.max(1, n))
        if (r < 1.0) {                       // 纯静音：只衰减不清零，柱子平滑落底
            smoothLevel *= LEVEL_RELEASE
            return smoothLevel
        }
        val db = 20.0 * kotlin.math.log10(r / 32768.0)
        val norm = ((db - LEVEL_DB_FLOOR) / (LEVEL_DB_CEIL - LEVEL_DB_FLOOR)).toFloat()
            .coerceIn(0f, 1f)
        smoothLevel = if (norm > smoothLevel) norm
                      else smoothLevel * LEVEL_RELEASE + norm * (1 - LEVEL_RELEASE)
        return smoothLevel
    }

    /** 段平均电平（线性 RMS，16bit 满幅 32768）：人声通常 >300，键盘/环境噪声 <150 */
    private fun avgRms(samples: ShortArray): Double {
        var sum = 0.0
        for (v in samples) { val x = v.toDouble(); sum += x * x }
        return kotlin.math.sqrt(sum / samples.size)
    }

    // ---------- 碎段合并缓冲 ----------

    /**
     * 碎段合并与落盘（0.1.8 重构）：
     * - 起点采用 VAD SpeechSegment.start 精确采样偏移换算出的墙钟时间（不是「落盘时刻−段长」）；
     * - 相邻段真实静音间隔 ≤ MERGE_GAP_MS(3.5s) 合并拼接，按真实间隔补静音（120..1000ms）；
     * - 单段凑够 MERGE_TARGET_MS(1.5s) 立即落盘；若对方只说了「嗯/好/可以」（0.8~1.5s），
     *   静音持续 PENDING_FLUSH_MS(2.5s) 后超时落盘——避免把短插话直接丢掉，也不会卡在内存里。
     */
    private var pendingSeg: ShortArray? = null
    private var pendingEndAt = 0L

    private suspend fun handleSegment(db: AppDatabase, dir: File, samples: ShortArray, segStartMs: Long) {
        val durationMs = samples.size * 1000L / SR
        val segEndMs = segStartMs + durationMs
        val prev = pendingSeg
        if (prev != null && SegmentPlanner.shouldMerge(pendingAudioEndMs, segStartMs, MERGE_GAP_MS)) {
            val padMs = SegmentPlanner.gapPaddingMs(pendingAudioEndMs, segStartMs)
            val pad = ShortArray((SR * padMs / 1000L).toInt())
            pendingSeg = prev + pad + samples
        } else {
            flushPendingSeg(db, dir)
            pendingSeg = samples
            pendingStartMs = segStartMs
        }
        pendingAudioEndMs = segEndMs
        pendingEndAt = System.currentTimeMillis()
        val cur = pendingSeg
        if (cur != null && cur.size * 1000L / SR >= MERGE_TARGET_MS) {
            saveSegment(db, dir, cur, pendingStartMs)
            pendingSeg = null
        }
    }

    /** 有新段落盘 → 立即安排一次增量上传（KEEP 去重），日报说完话约 1 分钟内更新 */
    private suspend fun scheduleUploadAfterCapture() {
        try {
            val allowMetered = runCatching { SettingsStore(this).current().uploadOnMetered }
                .getOrDefault(true)
            com.symi.digitalhuman.worker.WorkScheduler.uploadAfterCapture(this, allowMetered)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "schedule upload failed: ${e.message}")
        }
    }

    private suspend fun flushPendingSeg(db: AppDatabase, dir: File) {
        val p = pendingSeg ?: return
        val st = pendingStartMs
        pendingSeg = null
        saveSegment(db, dir, p, st)
    }

    /**
     * 段级过滤（0.1.8 放宽以「不漏人讲话」）：
     * ① 时长 ≥ [MIN_SEGMENT_MS]（0.8s，原 2.2s 会系统性丢掉短应答）；
     * ② 平均电平 ≥ [MIN_SEGMENT_RMS]（90 ≈ -51 dBFS，原 200 会丢掉远场/轻声说话人）；
     * Mac 端另有非人声识别（is_speech）做语义兜底，不用靠高阈值在端侧误杀。
     */
    private suspend fun saveSegment(db: AppDatabase, dir: File, samples: ShortArray, startMs: Long) {
        if (samples.isEmpty()) return
        val durationMs = samples.size * 1000L / SR
        if (durationMs < MIN_SEGMENT_MS || avgRms(samples) < MIN_SEGMENT_RMS) {
            if (durationMs >= 300L) {
                android.util.Log.d(TAG, "drop short/low seg: dur=${durationMs}ms rms=${"%.0f".format(avgRms(samples))}")
            }
            return
        }
        segIndex++
        val file = File(dir, "seg_%04d.wav".format(segIndex))
        val writer = com.symi.digitalhuman.audio.WavWriter(file, SR)
        writer.start()
        writer.write(samples)
        writer.close()
        savedSpeechMs += durationMs
        val ratio = speechWindowRatio(samples)
        val segId = db.segmentDao().insert(
            Segment(
                id = SettingsStore(this).allocateSegmentId(db),
                sessionId = sessionId, filePath = file.absolutePath,
                startOffsetMs = if (startMs > 0L) startMs else System.currentTimeMillis() - durationMs,
                durationMs = durationMs, hasSpeech = true,
                status = SegmentStatus.PENDING, speechRatio = ratio,
            )
        )
        CaptureState.lastSegmentAt = System.currentTimeMillis()
        refreshNotification()
        scheduleUploadAfterCapture()
        scope.launch {
            runCatching {
                val pcm = FloatArray(samples.size) { samples[it] / 32768f }
                val text = com.symi.digitalhuman.local.LocalPipeline.withAsr(this@CaptureService) {
                    it.transcribe(pcm, SR)
                }
                if (text.isNotBlank()) {
                    val speaker = runCatching {
                        if (!com.symi.digitalhuman.audio.VoiceprintEngine.init(this@CaptureService)) {
                            return@runCatching "他人"
                        }
                        if (com.symi.digitalhuman.audio.VoiceprintEngine
                                .ownerCount(this@CaptureService) == 0
                        ) {
                            val emb = com.symi.digitalhuman.audio.VoiceprintEngine
                                .embed(pcm, SR) ?: return@runCatching "他人"
                            com.symi.digitalhuman.audio.VoiceprintEngine
                                .enroll(this@CaptureService, "本人", emb, isOwner = true)
                            android.util.Log.i(TAG, "首段自动注册为「本人」声纹")
                            "本人"
                        } else {
                            val emb = com.symi.digitalhuman.audio.VoiceprintEngine
                                .embed(pcm, SR)
                            if (emb == null) {
                                "他人"
                            } else {
                                val label = com.symi.digitalhuman.audio.VoiceprintEngine
                                    .identify(this@CaptureService, emb)
                                if (label == com.symi.digitalhuman.audio.VoiceprintEngine.NEW_SPEAKER) {
                                    "他人"
                                } else {
                                    runCatching {
                                        com.symi.digitalhuman.audio.VoiceprintEngine
                                            .enroll(this@CaptureService, label, emb)
                                    }
                                    label
                                }
                            }
                        }
                    }.getOrDefault("他人")
                    db.segmentDao().updateTextAndSpeaker(segId, text, speaker)
                    android.util.Log.i(TAG, "asr ok: seg=$segId len=${text.length} speaker=$speaker")
                    runCatching {
                        val fmtDay = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
                        val day = fmtDay.format(java.util.Date(System.currentTimeMillis()))
                        com.symi.digitalhuman.local.LocalApiServer
                            .refreshReportTranscript(this@CaptureService, day)
                    }.onFailure { android.util.Log.w(TAG, "日报刷新失败: ${it.message}") }
                        runCatching {
                            val st = com.symi.digitalhuman.data.SettingsStore(this@CaptureService).current()
                            if (st.mode != com.symi.digitalhuman.data.RunMode.LOCAL) return@runCatching
                            val batch = st.cleanBatchSize.coerceIn(1, 100)
                            var pending = db.segmentDao().pendingCleanCount()
                            if (pending >= batch && !com.symi.digitalhuman.local.LocalApiServer.isCleanRunning()) {
                                android.util.Log.i(TAG, "待清洗 $pending 段达阈值 $batch，开始循环清洗")
                                var rounds = 0
                                while (pending >= 1 && rounds < 20) {
                                    if (com.symi.digitalhuman.local.LocalApiServer.isCleanRunning()) break
                                    val done = com.symi.digitalhuman.local.LocalApiServer
                                        .cleanBatch(this@CaptureService, batch)
                                    rounds++
                                    pending = db.segmentDao().pendingCleanCount()
                                    android.util.Log.i(TAG, "循环清洗第 $rounds 轮：本批 $done 段，剩余 $pending 段")
                                    if (done == 0) break
                                }
                            }
                        }.onFailure { android.util.Log.w(TAG, "增量清洗触发失败: ${it.message}") }
                }
            }.onFailure {
                runCatching { db.segmentDao().bumpAsrAttempt(segId) }
                runCatching { db.segmentDao().markAsrFailed(segId) }
                android.util.Log.w(TAG, "asr failed: seg=$segId ${it.message}")
            }
        }
        // ⚠️ 这里**不再**触发实时对话（2026-09-10 修）。
        //
        // 旧实现在此处调了一次 `TalkController.onSegmentSaved`，而对话 VAD 那条
        // 路径（`consumeTalkSegment`）末尾也调了一次 —— 同一路 pcm 被两个 VAD
        // 各切一份，两个 VAD 的段边界不同，于是**同一句话触发两轮对话、播两遍**。
        // 实测 18:45:02 / 18:45:14：日报段切出 2810ms（「帮我查一下…」），
        // 对话段切出另一半（「让大哥帮我查一下…」），ASR 只差一个字 →
        // Hermes 侧按文本哈希去重拦不住 → 用户听到「问一遍回两遍」。
        //
        // 两个 VAD 的分工本来就是：**日报 VAD 管语料、对话 VAD 管实时对话**。
        // 日报段还要进上传管线做双层 ASR，不该兼作对话触发源；而对话 VAD
        // （SherpaVad.forTalk：0.45s 静音 / 无合并）本来就是为短指令设计的，
        // 能完整覆盖这里能覆盖的一切。留着旧触发只会重复。
        //
        // 注意：对话触发**不是**被删掉了，只是收敛到唯一入口
        // ——`consumeTalkSegment`，见下方同名注释。
    }

    /**
     * 对话 VAD 切出一段 → 投递到 [talkQueue] 后立刻返回。
     *
     * 真正的处理（本地唤醒词判定 → 落盘 → 上传）在 [consumeTalkLoop] 里做。
     * 这里**必须**非阻塞：本方法由录音循环调用，只要它等一次磁盘或一次模型推理，
     * VAD 缓冲就会堆积、丢掉的正是用户真实说出口的话。
     *
     * 门槛比日报更聚焦短指令：「亖米，开灯」整句约 1.2s 就足够
     * 唤醒；但也设了 0.4s 下界，太短的碎片送给服务端只会白跑一次 ASR
     * （本地 KWS 虽然也能筛，但没必要让它们占队列格子）。
     */
    /** 段内非静音子窗占比（320ms 粒度，RMS≥90 视为有人声），替代原先硬编码的 1.0。 */
    private fun speechWindowRatio(samples: ShortArray): Float {
        if (samples.isEmpty()) return 0f
        val win = SR * 320 / 1000
        var total = 0
        var active = 0
        var i = 0
        while (i < samples.size) {
            val end = minOf(samples.size, i + win)
            if (avgRms(samples.copyOfRange(i, end)) >= MIN_SEGMENT_RMS) active++
            total++
            i = end
        }
        return if (total == 0) 0f else (kotlin.math.round(active * 100.0 / total) / 100.0).toFloat()
    }

    private fun handleTalkSegment(samples: ShortArray) {
        val durationMs = samples.size * 1000L / SR
        if (durationMs < TALK_SEGMENT_MIN_MS) return
        if (talkQueue.trySend(samples).isFailure) {
            android.util.Log.w(TAG, "对话段队列已满，丢弃 ${durationMs}ms 片段")
        }
    }

    private fun sessionDir(): File {
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        return File(getExternalFilesDir(null), "audio/$day/session_$sessionId").apply { mkdirs() }
    }

    /**
     * 触发暂停（AUTO 双触发全离线）：结束当前会话但**服务保持前台存活**。
     * 麦克风 FGS 在 Android 14+ 只能前台启动，服务一旦 stop，进程被杀后就只能靠
     * 恢复通知人工拉起——暂停保活让「Mac/蓝牙回来」时零人工干预无缝续录。
     */
    private fun pauseCapture() {
        if (!CaptureState.captureRunning || CaptureState.triggerPaused) return
        CaptureState.triggerPaused = true
        scope.launch {
            val db = AppDatabase.get(applicationContext)
            closeSession(db, "TRIGGER_GONE")
            db.serviceEventDao().insert(
                com.symi.digitalhuman.data.ServiceEvent(type = "CAPTURE_PAUSED", detail = "no trigger online")
            )
        }
    }

    /** 触发恢复：开新会话并解除暂停（服务存活时无缝续录；服务不在则走完整启动） */
    private fun resumeCapture(triggerType: String, triggerDetail: String) {
        if (!CaptureState.captureRunning || !CaptureState.triggerPaused) return
        // 先保持 triggerPaused=true（recordLoop 继续排空而不喂旧 session），等新 Session 落库并
        // 原子更新 sessionId 后再解除暂停——消除「段已产出但写进旧/错 sessionId」的并发窗口。
        scope.launch {
            val db = AppDatabase.get(applicationContext)
            val sid = db.sessionDao().insert(
                Session(startedAt = System.currentTimeMillis(), triggerType = triggerType, triggerDetail = triggerDetail)
            )
            sessionId = sid
            CaptureState.sessionId = sid
            CaptureState.lastCaptureAliveAt = System.currentTimeMillis()
            CaptureState.triggerPaused = false
            db.serviceEventDao().insert(
                com.symi.digitalhuman.data.ServiceEvent(type = "CAPTURE_RESUMED", detail = "session=$sid")
            )
        }
    }

    /**  watchdog 触发重启：先停旧 AudioRecord 唤醒阻塞的 read()，等旧循环退出后开新会话。 */
    private fun restartCapture(reason: String) {
        if (CaptureState.userStopped) return
        android.util.Log.w(TAG, "restartCapture reason=$reason oldSession=$sessionId")
        val oldJob = recordJob
        CaptureState.captureRunning = false
        runCatching { activeRecord?.stop() }
        scope.launch {
            runCatching { kotlinx.coroutines.withTimeoutOrNull(4_000L) { oldJob?.join() } }
            if (!CaptureState.userStopped) {
                CaptureState.captureRunning = false
                startCapture("RECOVER", "restart:$reason", -1L)
            }
        }
    }

    /** 结束当前会话（endReason 落库），不动服务生命周期 */
    private suspend fun closeSession(db: AppDatabase, endReason: String) {
        val sid = CaptureState.sessionId
        if (sid > 0) {
            db.sessionDao().openSession()?.let { s ->
                if (s.id == sid) db.sessionDao().update(s.copy(endedAt = System.currentTimeMillis(), endReason = endReason))
            }
        }
        CaptureState.sessionId = -1
    }

    private fun stopCapture(endReason: String) {
        android.util.Log.i(TAG, "stopCapture reason=$endReason session=$sessionId")
        if (!CaptureState.captureRunning && endReason != "MANUAL") return
        scope.launch {
            val db = AppDatabase.get(applicationContext)
            closeSession(db, endReason)
            db.serviceEventDao().insert(
                com.symi.digitalhuman.data.ServiceEvent(type = "CAPTURE_STOPPED", detail = "reason=$endReason")
            )
            CaptureState.captureRunning = false
            CaptureState.triggerPaused = false
            releaseWakeLock()
            stopSelf()
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "digitalhuman:capture").apply {
            setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try { wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
    }

    override fun onDestroy() {
        CaptureState.captureRunning = false
        activeRecord = null
        if (Build.VERSION.SDK_INT >= 29) {
            recordingCallback?.let { cb ->
                runCatching {
                    (getSystemService(Context.AUDIO_SERVICE) as AudioManager).unregisterAudioRecordingCallback(cb)
                }
            }
            recordingCallback = null
        }
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    companion object {
        const val EXTRA_TRIGGER_TYPE = "trigger_type"
        const val EXTRA_TRIGGER_DETAIL = "trigger_detail"
        const val EXTRA_SESSION_ID = "session_id"
        const val ACTION_STOP = "com.symi.digitalhuman.action.STOP_CAPTURE"
        const val ACTION_PAUSE = "com.symi.digitalhuman.action.PAUSE_CAPTURE"
        const val ACTION_RESUME = "com.symi.digitalhuman.action.RESUME_CAPTURE"
        const val ACTION_RESTART = "com.symi.digitalhuman.action.RESTART_CAPTURE"
        private const val NOTIF_ID = 2001
        private const val TAG = "CaptureSvc"
        private const val SR = 16000

        /**
         * VAD 实例的最长存活时长（2026-09-27）。
         *
         * 真机实测：sherpa 原生 VAD 在进程连续运行 37h / 39h 时各崩一次
         * （SIGSEGV in memcpy ← acceptWaveform，线程 DefaultDispatch），
         * 09-16 ~ 09-24 共 5 次 APP CRASH(NATIVE) 全是它。既然崩溃是「跑太久」而非
         * 「某一帧数据」，最省事的根治办法就是定期在段边界重建实例、让原生状态归零。
         * 2 小时 = 对 37h 有 18 倍余量；代价是每天 12 次毫秒级重建。
         */
        private const val VAD_RECYCLE_MS = 2 * 60 * 60 * 1000L

        /** 重建失败后的重试间隔（建不出新实例时保持旧实例继续采，不中断录音）。 */
        private const val VAD_RECYCLE_RETRY_MS = 5 * 60 * 1000L

        /** 喂给 VAD 的 FloatArray 保留强引用的个数（原生侧可能跨调用持有指针）。 */
        private const val VAD_KEEPALIVE_ARRAYS = 8

        /** 最短有效段落盘时长（引用 data 包共享常量，当前 0.8s），与回放列表 / 统计聚合 / 上传清理同源。 */
        internal const val MIN_SEGMENT_MS = com.symi.digitalhuman.data.MIN_SEGMENT_MS
        /** 合并缓冲凑够该时长即落盘（1.5s）；未凑够的超时 2.5s 也落盘（≥0.8s）。 */
        internal const val MERGE_TARGET_MS = 1500L
        /** 合并缓冲超时冲刷时长（ms），保证短句说完 2.5s 内落盘上传，不卡在内存。 */
        internal const val PENDING_FLUSH_MS = 2500L
        /** 最短有效段平均电平：90（≈ -51 dBFS，保留远场/轻声人声；原 200 会漏掉远处说话人） */
        internal const val MIN_SEGMENT_RMS = 90.0
        /** 电平柱 dBFS 映射下限：低于 -50 dBFS（环境噪声底以下）视为 0 */
        internal const val LEVEL_DB_FLOOR = -50.0
        /** 电平柱 dBFS 映射上限：-3 dBFS（几乎削波）即满格 */
        internal const val LEVEL_DB_CEIL = -3.0
        /** 电平回落系数（每 10ms chunk）：0.88 ≈ 80ms 时间常数，柱子快攻慢放不闪跳 */
        internal const val LEVEL_RELEASE = 0.88f
        /** 碎段合并窗口：相邻 VAD 段墙钟间隔 ≤5s 拼为同句（含 ~1s 静音判定延迟） */
        internal const val MERGE_GAP_MS = 3500L

        /**
         * 对话段最短时长（AUTO 模式专用）。
         *
         * 刻意不高于日报的 [MIN_SEGMENT_MS]（0.8s）：唤醒管家的是「亖米，开灯」
         * 这类短指令，整句约 1.2s，用日报门槛会被直接丢弃。0.4s 是「能容下两个
         * 音节 + 不吃进环境噪声」的下界，真正的语义判断交给服务端 ASR。
         */
        internal const val TALK_SEGMENT_MIN_MS = 400L

        /**
         * 判断一个既有段是否为无效段（供回放列表 / 统计聚合复用）。
         *
         * 只按时长判定，不读文件算 RMS：回放与统计面对的是已落盘的段，
         * 重新解码每个 WAV 算电平代价过高，且落盘时已过过一次能量关。
         */
        fun isInvalidSegment(durationMs: Long): Boolean = durationMs < MIN_SEGMENT_MS

        fun start(ctx: Context, triggerType: String, detail: String, sessionId: Long = -1L): Boolean =
            // 先真启动，失败再降级挂恢复通知（2026-09-27 变更）。
            //
            // 原实现在 Android 14+ 且界面不在前台时**连试都不试**，直接挂「点击恢复」通知，
            // 理由是「后台启动 microphone FGS 必定被系统拒绝」。这条假设过于绝对：
            // 应用进入**电池优化白名单**后系统会放行（白名单正确用法之一）。一律不试的
            // 代价很具体——进程一旦重启（崩溃 / 被清理 / 装机），就必须有人点一次通知
            // 才能恢复录音；长期驻留终端上等于「没人点就一直不录」（2026-09-24 那 3 天
            // 断采就是这么来的）。
            // 现在改成乐观尝试：能起就起（无人值守自愈），被拒时本服务的 onCreate 会
            // 捕获 SecurityException → onForegroundBlocked → 同样挂恢复通知 + stopSelf，
            // 不会出现「启动→崩溃→自动重启」死循环（那条路径有专门的兜底）。
            try {
                val i = Intent(ctx, CaptureService::class.java)
                    .putExtra(EXTRA_TRIGGER_TYPE, triggerType)
                    .putExtra(EXTRA_TRIGGER_DETAIL, detail)
                    .putExtra(EXTRA_SESSION_ID, sessionId)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
                true
            } catch (e: Exception) {
                // 兜底：任何启动失败都转为恢复通知，不让异常外泄
                CaptureState.pendingRecoverNotify = true
                runCatching { RecoveryNotifier.notify(ctx, e.message ?: "start failed") }
                false
            }

        fun restart(ctx: Context, reason: String) {
            val i = Intent(ctx, CaptureService::class.java).setAction(ACTION_RESTART)
                .putExtra(EXTRA_TRIGGER_DETAIL, reason)
            try { ctx.startService(i) } catch (_: Exception) {}
        }

        fun stop(ctx: Context) {
            val i = Intent(ctx, CaptureService::class.java).setAction(ACTION_STOP)
            try { ctx.startService(i) } catch (_: Exception) {}
        }

        /** 触发全离线：服务保持存活，仅暂停写入并结束会话（服务不在时等价于无操作） */
        fun pause(ctx: Context) {
            val i = Intent(ctx, CaptureService::class.java).setAction(ACTION_PAUSE)
            try { ctx.startService(i) } catch (_: Exception) {}
        }

        /** 触发恢复：服务存活时无缝续录；服务不在时走完整启动（含后台受限降级路径） */
        fun resume(ctx: Context, triggerType: String, detail: String) {
            if (!CaptureState.captureRunning) { start(ctx, triggerType, detail); return }
            val i = Intent(ctx, CaptureService::class.java)
                .setAction(ACTION_RESUME)
                .putExtra(EXTRA_TRIGGER_TYPE, triggerType)
                .putExtra(EXTRA_TRIGGER_DETAIL, detail)
            try { ctx.startService(i) } catch (_: Exception) {}
        }

        fun recoverIntent(ctx: Context): PendingIntent =
            PendingIntent.getForegroundService(
                ctx, 11,
                Intent(ctx, CaptureService::class.java).putExtra(EXTRA_TRIGGER_TYPE, "RECOVER"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
    }
}

/** 恢复通知（高优先级，点击即拉起麦克风前台服务） */
object RecoveryNotifier {
    fun notify(ctx: Context, detail: String) {
        val n = NotificationCompat.Builder(ctx, App.CHANNEL_RECOVER)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("采集需要一键恢复")
            .setContentText("检测到您在附近，点击恢复语音采集")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(CaptureService.recoverIntent(ctx))
            .build()
        androidx.core.app.NotificationManagerCompat.from(ctx).notify(3001, n)
    }

    /**
     * 撤销「点击恢复」通知（2026-09-27）。
     *
     * 采集真正跑起来时必须撤掉它。改之前只在内存里清了 pendingRecoverNotify 标志，
     * 通知本身一直挂在通知栏——用户看到的是「采集需要一键恢复」+「语料采集中」两条
     * 并存的矛盾状态，会以为采集没恢复而反复去点（点一次又会重启一次会话）。
     */
    fun cancel(ctx: Context) {
        runCatching { androidx.core.app.NotificationManagerCompat.from(ctx).cancel(3001) }
    }
}
