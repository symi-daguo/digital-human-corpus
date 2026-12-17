package com.symi.digitalhuman

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import com.symi.digitalhuman.local.LocalApiServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class App : Application() {

    companion object {
        const val CHANNEL_GUARD = "guard_service"
        const val CHANNEL_CAPTURE = "capture_service"
        const val CHANNEL_RECOVER = "recover_notice"
        const val CHANNEL_TALK_OPEN = "talk_open"

        fun context(): Context = AppHolder.ctx
    }

    /** 应用级协程作用域：只用于启动期的一次性初始化，随进程存亡，无需取消。 */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        AppHolder.ctx = this
        // 启动清理（2026-12-03）：把「text 空且已重试 3 次」的段标 FAILED。
        // 这些段不会再被 reprocess 选中，不标就永远占「待处理」计数。
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching {
                val n = com.symi.digitalhuman.data.AppDatabase.get(this@App)
                    .segmentDao().purgeEmptyPending(System.currentTimeMillis() - 3600_000L)
                if (n > 0) android.util.Log.i("App", "启动清理：$n 个空 ASR 段标 FAILED")
            }
            // 启动清理（2026-12-03）：归档僵尸会话。
            // 进程被 kill / 崩溃时 closeSession 执行不到 → endedAt 永远 null
            // → 统计页永远显示「进行中」。这里统一收尾（5 分钟前开始的才算僵尸，
            // 避免误伤本次启动刚开的会话）。
            runCatching {
                val now = System.currentTimeMillis()
                val m = com.symi.digitalhuman.data.AppDatabase.get(this@App)
                    .sessionDao().closeStaleSessions(now, "APP_RESTART", now - 300_000L)
                if (m > 0) android.util.Log.i("App", "启动清理：$m 个僵尸会话已归档")
            }
        }
        createChannels()
        // 安装实例标识（2026-09-15）：越早生成越好——它决定服务端的设备命名空间，
        // 第一次上传之前必须已存在，否则那一刻的段会落到「按设备名分空间」的退路里。
        // 失败不影响启动（服务端有退路），所以不阻塞、不抛。
        appScope.launch {
            runCatching { com.symi.digitalhuman.data.SettingsStore(this@App).ensureInstallId() }
            runCatching { com.symi.digitalhuman.data.SettingsStore(this@App).ensureApiKey() }
        }
        // 本机 API 服务（契约 P1）：绑 127.0.0.1:8089，给上层 agent 取数据。
        // 失败不影响采集主链路（端口占用等），只记日志。
        appScope.launch {
            runCatching { LocalApiServer.start(this@App) }
                .onFailure { Log.w("App", "LocalApiServer 启动失败：${it.message}") }
        }
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_GUARD, "后台守护", NotificationManager.IMPORTANCE_MIN)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_CAPTURE, "语音采集", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_RECOVER, "采集恢复提醒", NotificationManager.IMPORTANCE_HIGH)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_TALK_OPEN, "打开对话 App 提醒", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }
}

object AppHolder {
    lateinit var ctx: Context
}
