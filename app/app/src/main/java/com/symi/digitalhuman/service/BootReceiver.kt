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
                runCatching { GuardService.start(context) }
                    .onFailure {
                        android.util.Log.w("BootReceiver", "GuardService 启动失败（后台限制）: ${it.message}")
                    }
            }
        }
    }
}
