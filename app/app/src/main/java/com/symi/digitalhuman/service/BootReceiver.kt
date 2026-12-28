package com.symi.digitalhuman.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 开机/升级自启：启动守护服务（系统豁免清单内允许从后台启动） */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // 2026-12-03：Android 12+ 在后台启动前台服务会抛
                // ForegroundServiceStartNotAllowedException。
                // 覆盖安装（MY_PACKAGE_REPLACED）时 App 处于后台态，必中此限制。
                // 不 catch 的话整个进程崩掉，用户看到的就是「装完打不开」。
                runCatching {
                    GuardService.start(context)
                    // 2026-12-16：开机/升级后补一次恢复评估。
                    // restoreNow() 会按 triggerMode/paused/时段/触发源真实评估，
                    // MANUAL 与用户主动停止都不会被误拉起。
                    // ⚠️ 实测边界：Android 12+ 禁止「后台启动的 FGS 访问麦克风」，
                    // 所以这里即使拉起 CaptureService 也会被系统立刻 destroyService。
                    // 真要采集仍需用户点开 App 进前台（MainActivity.onResume 已有恢复）。
                    // 保留此调用的价值：提前把 GuardService/调度/探测状态就绪，
                    // 用户点开 App 后恢复更快，且留下可诊断的日志。
                    GuardService.requestRestore(context)
                }.onFailure {
                    android.util.Log.w("BootReceiver", "GuardService 恢复失败（后台限制）: ${it.message}")
                }
            }
        }
    }
}
