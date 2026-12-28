package com.symi.digitalhuman.sync

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.util.Log
import com.symi.digitalhuman.data.AppDatabase
import com.symi.digitalhuman.data.AppSettings
import com.symi.digitalhuman.data.CaptureWindow
import com.symi.digitalhuman.data.RunMode
import com.symi.digitalhuman.service.CaptureState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 手机远程诊断心跳与运行日志回传（0.1.8）。
 *
 * 解决「手机不在电脑旁，ADB / logcat 看不到，出问题无法定位」：
 * - 复用 [MacClient] 现有的局域网 / 外网中转自动切换、证书指纹锁定与 Bearer Token 鉴权；
 *   不引入任何第三方 SDK，零额外常驻连接，每 30s 一次小 JSON（约 1–2KB）。
 * - 增量日志直接复用手机本地 Room 的 `service_event` 表（按自增 id 水位增量发送），
 *   服务端落库返回 `acked_event_id` 后才推进本地水位，断网/失败下轮重发（服务端按 id 幂等去重）。
 * - 本机隐私红线：只含状态指标与系统事件（不含语音文本、不含说话内容）；`LOCAL` 本机模式下不上报。
 */
object PhoneTelemetry {

    private const val TAG = "PhoneTelemetry"
    private const val PREFS = "phone_telemetry"
    private const val K_LAST_ACK = "last_ack_id"
    private const val K_LAST_TRIM = "last_trim_at"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    @Volatile private var cachedClient: MacClient? = null
    @Volatile private var cachedClientKey: String = ""
    @Volatile private var lastSoonCallAt = 0L

    /** 关键异常（静音、卡死重启、前台化被拒）发生时立即排一次上报（4s 防抖合并突发）。 */
    fun reportSoon(ctx: Context) {
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (now - lastSoonCallAt < 4_000L) return
            lastSoonCallAt = now
        }
        val app = ctx.applicationContext
        scope.launch {
            runCatching { flush(app, force = false) }
                .onFailure { Log.w(TAG, "reportSoon failed: ${it.message}") }
        }
    }

    suspend fun flush(ctx: Context, force: Boolean = false) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val s = com.symi.digitalhuman.data.SettingsStore(ctx).current()
            // 本机模式不往 Mac 发送任何数据（隐私设置优先）
            if (s.mode != RunMode.LAN) return@withContext
            if (s.installId.isBlank() && s.relayAddress.isBlank() && s.macIp.isBlank()) return@withContext

            val db = AppDatabase.get(ctx)
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            // 首次升级：从当前最大事件 id 起算，只上报升级后的新事件（不回传数月历史日志）
            var lastAck = prefs.getLong(K_LAST_ACK, -1L)
            if (lastAck < 0L) {
                lastAck = db.serviceEventDao().maxId()
                prefs.edit().putLong(K_LAST_ACK, lastAck).apply()
            }

            val events = db.serviceEventDao().afterId(lastAck, 80)
            val maxSentId = events.maxOfOrNull { it.id } ?: lastAck
            val status = buildStatus(ctx, s)
            val body = JSONObject().apply {
                put("install_key", s.installId.ifBlank { "device_${s.ownerName}" }.take(64))
                put("device_label", s.ownerName.trim().ifBlank { Build.MODEL }.take(40))
                put("tenant", s.tenantId.trim())
                put("status", status)
                put("events", JSONArray().apply {
                    for (e in events) {
                        put(JSONObject().apply {
                            put("id", e.id)
                            put("at", e.at)
                            put("type", e.type.take(48))
                            put("detail", e.detail.take(240))
                        })
                    }
                })
            }.toString()

            val client = clientFor(s)
            val respObj = client.postPhoneTelemetry(body)
            val acked = respObj?.get("acked_event_id")?.jsonPrimitive?.longOrNull
            // 处理 Mac 下发的团队升级指令（非阻塞投递到 AppUpdater 自己的作用域）
            val updateObj = respObj?.get("update") as? kotlinx.serialization.json.JsonObject
            if (updateObj != null) {
                AppUpdater.onDirective(ctx, updateObj)
            }
            if (acked != null) {
                // 只推进到本次实际发送的最大 id（防御服务端异常返回更大的水位）
                val next = minOf(acked, maxSentId).coerceAtLeast(lastAck)
                prefs.edit().putLong(K_LAST_ACK, next).apply()
                // 每小时裁剪一次本地事件表到有界 2000 行（防长年驻留无限膨胀）
                val now = System.currentTimeMillis()
                if (now - prefs.getLong(K_LAST_TRIM, 0L) > 3_600_000L) {
                    db.serviceEventDao().trimToLatest(2_000)
                    prefs.edit().putLong(K_LAST_TRIM, now).apply()
                }
            }
        }
    }

    private fun clientFor(s: AppSettings): MacClient {
        val key = listOf(s.macIp, s.macPort, s.relayAddress, s.token, s.pinnedCertSha256, s.tenantId, s.installId).joinToString("|")
        cachedClient?.let { if (cachedClientKey == key) return it }
        return MacClient(s).also { cachedClient = it; cachedClientKey = key }
    }

    private fun buildStatus(ctx: Context, s: AppSettings): JSONObject {
        val now = System.currentTimeMillis()
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        runCatching { am.getMemoryInfo(mi) }

        val batt: Intent? = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batt?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batt?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100 / scale) else JSONObject.NULL
        val bStatus = batt?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = bStatus == BatteryManager.BATTERY_STATUS_CHARGING ||
            bStatus == BatteryManager.BATTERY_STATUS_FULL

        val pssMb = runCatching {
            am.getProcessMemoryInfo(intArrayOf(Process.myPid()))?.firstOrNull()?.totalPss?.let { it / 1024L }
        }.getOrNull() ?: -1L

        val verName = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
        }.getOrDefault("")

        val silenced = CaptureState.micSilencedBySystem ||
            (CaptureState.zeroAudioSince > 0L && now - CaptureState.zeroAudioSince > 20_000L)

        return JSONObject().apply {
            put("app_version", verName)
            put("version_code", runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode }.getOrDefault(0L))
            val upSnap = AppUpdater.statusSnapshot(ctx)
            put("update_phase", upSnap["update_phase"] as? String ?: "")
            put("update_target_version", upSnap["update_target_version"] as? String ?: "")
            put("update_progress", upSnap["update_progress"] as? Int ?: 0)
            put("update_error", upSnap["update_error"] as? String ?: "")
            put("model", Build.MODEL)
            put("sdk", Build.VERSION.SDK_INT)
            put("ts_ms", now)
            put("mode", s.mode)
            put("trigger_mode", s.triggerMode)
            put("paused", s.paused)
            put("capture_windows", s.captureWindows)
            put("in_capture_window", CaptureWindow.isActiveNow(s.captureWindows))
            put("capture_running", CaptureState.captureRunning)
            put("session_id", CaptureState.sessionId)
            put("trigger_up", CaptureState.triggerUp)
            put("trigger_paused", CaptureState.triggerPaused)
            put("capture_paused", CaptureState.capturePaused)
            put("playing_back", CaptureState.playingBack)
            put("talk_playing", CaptureState.talkPlaying)
            put("user_stopped", CaptureState.userStopped)
            put("offline_fallback", CaptureState.offlineFallback)
            put("mic_silenced", silenced)
            put("mic_silenced_system", CaptureState.micSilencedBySystem)
            put("audio_read_age_ms", if (CaptureState.lastAudioReadAt > 0L) now - CaptureState.lastAudioReadAt else -1L)
            put("loop_age_ms", if (CaptureState.lastCaptureAliveAt > 0L) now - CaptureState.lastCaptureAliveAt else -1L)
            put("last_segment_age_ms", if (CaptureState.lastSegmentAt > 0L) now - CaptureState.lastSegmentAt else -1L)
            put("rms_dbfs", CaptureState.audioRmsDbfs.toDouble().coerceIn(-100.0, 0.0))
            put("active_recorders", CaptureState.activeRecorderCount)
            put("battery_opt_ignored", runCatching { pm.isIgnoringBatteryOptimizations(ctx.packageName) }.getOrDefault(false))
            put("doze", runCatching { pm.isDeviceIdleMode }.getOrDefault(false))
            put("interactive", pm.isInteractive)
            put("battery_pct", batteryPct)
            put("charging", charging)
            put("avail_mem_mb", mi.availMem / (1024L * 1024L))
            put("low_memory", mi.lowMemory)
            put("app_pss_mb", pssMb)
            val viaRelay = CaptureState.lastLinkViaRelay
            put("via_relay", if (viaRelay == null) JSONObject.NULL else viaRelay)
        }
    }
}
