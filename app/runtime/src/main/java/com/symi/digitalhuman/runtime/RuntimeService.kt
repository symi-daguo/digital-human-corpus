package com.symi.digitalhuman.runtime

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 常驻前台服务：解压 rootfs → 启 proot → 看护（死了重启）。
 * 与 com.symi.hasskit/.RuntimeService 同一套路（DATA_SYNC + START_STICKY）。
 * 业务代码与模型都已在 rootfs 内，这里只负责把容器拉起来。
 */
class RuntimeService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var launcher: ProotLauncher
    private lateinit var rootfs: File
    @Volatile private var stopping = false

    private val logFile by lazy { File(filesDir, "runtime.log") }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        launcher = ProotLauncher(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTI_ID, buildNotification("准备中…"))
        } catch (e: Exception) {
            // Android 13+ 未授权 POST_NOTIFICATIONS 时可能抛异常；服务本身仍要跑
            log("startForeground 异常：${e.message}（通知权限可能未授权）")
        }
        stopping = false

        scope.launch {
            try {
                STATE = 1; lastMessage = "解压 rootfs"
                rootfs = RootfsInstaller.ensure(this@RuntimeService) { log(it) }
                startLoop()
            } catch (e: Exception) {
                log("启动异常：${e.message}")
                delay(5000)
                stopSelf()
            }
        }
        return START_STICKY
    }

    /** 主循环：起 proot，挂了就等一会儿再起；同时定期刷新通知 */
    private suspend fun startLoop() {
        while (!stopping) {
            if (!launcher.isAlive) {
                log("拉起 uvicorn…")
                val ok = launcher.start(rootfs) { log(it) }
                if (!ok) {
                    delay(15_000)
                    continue
                }
            }
            STATE = if (launcher.isAlive) 2 else 3
            lastMessage = if (launcher.isAlive) "运行中 · 127.0.0.1:8766" else "重启中"
            updateNotification(lastMessage)
            delay(30_000)
        }
    }

    override fun onDestroy() {
        STATE = 0; lastMessage = "已停止"
        stopping = true
        launcher.stop()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---- 通知 ----

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL, "本地服务", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("数字人本地服务")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTI_ID, buildNotification(text))
    }

    // ---- 日志 ----

    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun log(msg: String) {
        val line = "${fmt.format(Date())} $msg"
        android.util.Log.i(TAG, line)
        runCatching { logFile.appendText(line + "\n") }
        runCatching {
            if (logFile.length() > 512 * 1024) {
                logFile.writeText(logFile.readLines().takeLast(1000).joinToString("\n", postfix = "\n"))
            }
        }
    }

    companion object {
        const val TAG = "DhRuntime"
        private const val CHANNEL = "runtime"
        private const val NOTI_ID = 7001

        /** 供 UI 读取的运行态：0=停止 1=解压中 2=运行 3=异常 */
        @Volatile var STATE: Int = 0
            private set
        @Volatile var lastMessage: String = ""

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, RuntimeService::class.java))
        }
        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, RuntimeService::class.java))
        }
    }
}
