package com.symi.digitalhuman.runtime

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {

    private val askNoti = registerForActivityResult(
        ActivityResultContracts.RequestPermission()) { /* 拒绝也能跑，只是看不到通知 */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensureNotificationPermission()
        RuntimeService.start(this)
        setContent { MaterialTheme { Screen() } }
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNoti.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    @Composable
    private fun Screen() {
        var log by remember { mutableStateOf("") }
        var state by remember { mutableIntStateOf(0) }
        var msg by remember { mutableStateOf("") }
        var whitelisted by remember { mutableStateOf(isWhitelisted()) }

        LaunchedEffect(Unit) {
            while (true) {
                state = RuntimeService.STATE
                msg = RuntimeService.lastMessage
                log = withContext(Dispatchers.IO) {
                    val f = File(filesDir, "runtime.log")
                    if (f.exists()) f.readLines().takeLast(30).joinToString("\n") else "（暂无日志）"
                }
                whitelisted = isWhitelisted()
                delay(3000)
            }
        }

        Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState())) {
            Text("数字人本地服务", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(8.dp))
            Text(
                when (state) {
                    2 -> "运行中"
                    1 -> "解压中（首次约 1-2 分钟）"
                    3 -> "异常：$msg"
                    else -> "已停止"
                },
                style = MaterialTheme.typography.titleMedium)

            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { RuntimeService.start(this@MainActivity) }) { Text("启动") }
                OutlinedButton(onClick = { RuntimeService.stop(this@MainActivity) }) { Text("停止") }
            }

            Spacer(Modifier.height(16.dp))
            Card {
                Column(Modifier.padding(12.dp)) {
                    Text("后台保活（三项都要开）", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(6.dp))
                    Text(if (whitelisted) "① 电池优化：已放行" else "① 电池优化：未放行")
                    if (!whitelisted) {
                        Spacer(Modifier.height(6.dp))
                        Button(onClick = { requestWhitelist() }) { Text("去放行") }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text("② 自启动：系统「自启动管理」里打开本应用")
                    Spacer(Modifier.height(6.dp))
                    Text("③ 最近任务锁：后台卡片下拉点锁图标")
                }
            }

            Spacer(Modifier.height(16.dp))
            Text("日志", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(6.dp))
            Text(log, style = MaterialTheme.typography.bodySmall)
        }
    }

    private fun isWhitelisted(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestWhitelist() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")))
        }
    }
}
