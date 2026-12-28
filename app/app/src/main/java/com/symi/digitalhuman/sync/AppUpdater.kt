package com.symi.digitalhuman.sync

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import com.symi.digitalhuman.App
import com.symi.digitalhuman.R
import com.symi.digitalhuman.data.AppDatabase
import com.symi.digitalhuman.data.AppUpdateRules
import com.symi.digitalhuman.data.ServiceEvent
import com.symi.digitalhuman.data.SettingsStore
import com.symi.digitalhuman.service.CaptureState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * 团队 OTA 自动升级执行器（0.1.10）。
 *
 * 触发路径：
 *  1) Mac 每 30s 遥测响应中带回 `update` 指令 → [onDirective]（自动推送主通道）；
 *  2) 用户打开 App / 周期上传 Worker → [checkNow]（主动拉取兜底）。
 *
 * 安全与体验护栏：
 * - 只下载 Mac 服务端经 Bearer Token 鉴权托管的包，支持 HTTP Range 断点续传；
 * - 落盘完整后先校验 SHA256，再校验 APK 签名证书与当前安装包证书 SHA-256 一致，任一不符立即删除且绝不弹出安装；
 * - 遵循手机端既有「移动网络下也上传」开关：关闭且处于计费网络时等 Wi-Fi（遥测状态可见 `waiting_wifi`）；
 * - 同一版本 30 分钟内不重复打扰；手机在前台直接调起系统安装框，在后台发高优通知（点通知即打开安装框，绕开后台拉 Activity 限制）。
 */
object AppUpdater {

    private const val TAG = "AppUpdater"
    private const val PREFS = "app_updater"
    private const val NOTIF_ID = 3002

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    fun onDirective(ctx: Context, update: JsonObject?) {
        if (update == null) return
        val vc = update["version_code"]?.jsonPrimitive?.longOrNull ?: return
        val vn = update["version_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val sha = update["sha256"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
        val size = update["size_bytes"]?.jsonPrimitive?.longOrNull ?: 0L
        val autoPrompt = update["auto_prompt"]?.jsonPrimitive?.booleanOrNull ?: true
        val app = ctx.applicationContext
        scope.launch { runLocked(app) { processTarget(app, vc, vn, sha, size, autoPrompt) } }
    }

    fun checkNow(ctx: Context, minIntervalMs: Long = 15 * 60_000L) {
        val app = ctx.applicationContext
        scope.launch {
            runLocked(app) {
                val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val now = System.currentTimeMillis()
                if (now - prefs.getLong("last_check_at", 0L) < minIntervalMs) return@runLocked
                val s = SettingsStore(app).current()
                if (s.mode != com.symi.digitalhuman.data.RunMode.LAN) return@runLocked
                prefs.edit().putLong("last_check_at", now).apply()
                val installedVc = installedVersionCode(app)
                val obj = try { clientFor(s).fetchAppUpdateInfo(installedVc) } catch (_: Exception) { null }
                val upd = obj?.get("update") as? JsonObject
                if (upd != null) {
                    val vc = upd["version_code"]?.jsonPrimitive?.longOrNull ?: return@runLocked
                    val vn = upd["version_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val sha = upd["sha256"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                    val size = upd["size_bytes"]?.jsonPrimitive?.longOrNull ?: 0L
                    val autoPrompt = upd["auto_prompt"]?.jsonPrimitive?.booleanOrNull ?: true
                    processTarget(app, vc, vn, sha, size, autoPrompt)
                }
            }
        }
    }

    private suspend fun runLocked(ctx: Context, block: suspend () -> Unit) {
        if (!mutex.tryLock()) return   // 已有下载/安装流程在跑，直接跳过（不排队堆积）
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "OTA 流程异常: ${e.message}", e)
            savePhase(prefs, "failed", error = (e.message ?: "异常").take(120))
        } finally {
            mutex.unlock()
        }
    }

    fun statusSnapshot(ctx: Context): Map<String, Any> {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return mapOf(
            "update_phase" to p.getString("phase", "idle").orEmpty(),
            "update_target_version" to p.getString("target_version_name", "").orEmpty(),
            "update_progress" to p.getInt("progress", 0),
            "update_error" to p.getString("error", "").orEmpty(),
        )
    }

    private fun savePhase(
        prefs: android.content.SharedPreferences,
        phase: String,
        progress: Int? = null,
        error: String? = null,
        versionCode: Long? = null,
        versionName: String? = null,
    ) {
        prefs.edit().apply {
            putString("phase", phase)
            if (progress != null) putInt("progress", progress)
            putString("error", error ?: "")
            if (versionCode != null) putLong("target_version_code", versionCode)
            if (versionName != null) putString("target_version_name", versionName)
        }.apply()
    }

    private suspend fun processTarget(
        ctx: Context,
        vc: Long,
        vn: String,
        sha: String,
        size: Long,
        autoPrompt: Boolean,
    ) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (vc <= 0 || sha.length != 64 || size <= 0L) return
        val installed = installedVersionCode(ctx)
        if (vc <= installed) {
            savePhase(prefs, "idle", progress = 100, versionCode = vc, versionName = vn)
            return
        }

        val dir = File(ctx.filesDir, "updates").apply { mkdirs() }
        val apkFile = File(dir, "update_$vc.apk")
        val partFile = File(dir, "update_$vc.apk.part")
        pruneOldFiles(dir, keepVc = vc)

        // 已有完整校验包则跳过下载
        if (apkFile.isFile && AppUpdateRules.canReuseLocalFile(size, apkFile.length(), sha256File(apkFile) == sha)) {
            savePhase(prefs, "ready", progress = 100, versionCode = vc, versionName = vn)
            maybePromptInstall(ctx, prefs, apkFile, vc, vn, autoPrompt)
            return
        }

        // 计费网络检查（沿用用户「移动网络下也上传」开关）
        val s = SettingsStore(ctx).current()
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val metered = runCatching { cm.isActiveNetworkMetered }.getOrDefault(false)
        if (!AppUpdateRules.shouldDownloadNow(s.uploadOnMetered, metered)) {
            savePhase(prefs, "waiting_wifi", versionCode = vc, versionName = vn)
            logEventOnce(ctx, prefs, "wait_wifi_$vc", "APP_UPDATE_WAIT_WIFI", "version=$vc waiting for unmetered network")
            return
        }

        val client = clientFor(s)
        var completed = false
        var lastErr = ""
        for (attempt in 1..3) {
            val rangeStart = if (partFile.isFile) partFile.length() else 0L
            savePhase(prefs, "downloading", progress = (rangeStart * 100 / size).toInt().coerceIn(0, 99), versionCode = vc, versionName = vn)
            var resp: okhttp3.Response? = null
            try {
                resp = withContext(Dispatchers.IO) { client.openApkDownload(rangeStart) }
                val code = resp.code
                when (AppUpdateRules.actionForHttpCode(code, rangeStart)) {
                    "reset" -> {
                        partFile.delete()
                        delay(500)
                        continue
                    }
                    "fail" -> {
                        lastErr = "HTTP $code"
                        resp.close()
                        delay(8_000L * attempt)
                        continue
                    }
                    else -> Unit
                }
                val append = AppUpdateRules.actionForHttpCode(code, rangeStart) == "append"
                val baseBytes = if (append) partFile.length() else 0L
                val input = resp.body.byteStream()
                var out: FileOutputStream? = null
                try {
                    out = FileOutputStream(partFile, append)
                    val buf = ByteArray(64 * 1024)
                    var written = baseBytes
                    var lastUiUpdate = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                        val now = System.currentTimeMillis()
                        if (now - lastUiUpdate >= 700L) {
                            lastUiUpdate = now
                            val pct = (written * 100 / size).toInt().coerceIn(0, 99)
                            savePhase(prefs, "downloading", progress = pct, versionCode = vc, versionName = vn)
                        }
                    }
                    out.flush()
                } finally {
                    runCatching { out?.close() }
                    runCatching { input.close() }
                    runCatching { resp.close() }
                }
                if (partFile.length() == size) {
                    completed = true
                    break
                } else {
                    lastErr = "下载长度不足 ${partFile.length()}/$size"
                }
            } catch (e: Exception) {
                runCatching { resp?.close() }
                lastErr = "${e.javaClass.simpleName}: ${(e.message ?: "").take(80)}"
                Log.w(TAG, "OTA 下载第 $attempt 次中断（保留断点 ${partFile.length()}B）：$lastErr")
                delay(8_000L * attempt)
            }
        }

        if (!completed) {
            savePhase(prefs, "failed", error = lastErr.take(120), versionCode = vc, versionName = vn)
            AppDatabase.get(ctx).serviceEventDao().insert(
                ServiceEvent(type = "APP_UPDATE_DOWNLOAD_FAIL", detail = lastErr.take(200))
            )
            PhoneTelemetry.reportSoon(ctx)
            return
        }

        savePhase(prefs, "verifying", progress = 100, versionCode = vc, versionName = vn)
        partFile.copyTo(apkFile, overwrite = true)
        partFile.delete()

        val actualSha = sha256File(apkFile)
        if (!actualSha.equals(sha, ignoreCase = true)) {
            apkFile.delete()
            savePhase(prefs, "failed", error = "SHA256 校验不匹配，已删除", versionCode = vc, versionName = vn)
            AppDatabase.get(ctx).serviceEventDao().insert(ServiceEvent(type = "APP_UPDATE_HASH_FAIL", detail = "version=$vc"))
            PhoneTelemetry.reportSoon(ctx)
            return
        }
        if (!signatureMatches(ctx, apkFile)) {
            apkFile.delete()
            savePhase(prefs, "failed", error = "安装包签名与当前应用不一致，已删除", versionCode = vc, versionName = vn)
            AppDatabase.get(ctx).serviceEventDao().insert(ServiceEvent(type = "APP_UPDATE_SIG_FAIL", detail = "version=$vc"))
            PhoneTelemetry.reportSoon(ctx)
            return
        }

        savePhase(prefs, "ready", progress = 100, versionCode = vc, versionName = vn)
        logEventOnce(ctx, prefs, "downloaded_$vc", "APP_UPDATE_DOWNLOADED", "version=$vn($vc) sha256 verified")
        maybePromptInstall(ctx, prefs, apkFile, vc, vn, autoPrompt)
    }

    private suspend fun maybePromptInstall(
        ctx: Context,
        prefs: android.content.SharedPreferences,
        apkFile: File,
        vc: Long,
        vn: String,
        autoPrompt: Boolean,
    ) {
        val pi = installPendingIntent(ctx, apkFile, vc)
        val label = vn.ifBlank { vc.toString() }
        val n = NotificationCompat.Builder(ctx, App.CHANNEL_RECOVER)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("团队新版 $label 已准备好")
            .setContentText("安装包已下载并校验通过，点这里一键安装")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(NOTIF_ID, n) }

        val now = System.currentTimeMillis()
        if (autoPrompt && CaptureState.activityResumed) {
            // 应用在前台：可直接调起系统安装器（不受后台启动 Activity 限制）
            runCatching { ctx.startActivity(apkInstallIntent(ctx, apkFile)) }
                .onFailure { Log.w(TAG, "前台调起安装失败: ${it.message}") }
            prefs.edit().putLong("last_prompt_at", now).putLong("last_prompt_version", vc).apply()
            savePhase(prefs, "prompted", progress = 100, versionCode = vc)
        } else {
            if (AppUpdateRules.shouldAutoPrompt(
                    prefs.getLong("last_prompt_at", 0L),
                    prefs.getLong("last_prompt_version", 0L),
                    vc, now,
                )
            ) {
                prefs.edit().putLong("last_prompt_at", now).putLong("last_prompt_version", vc).apply()
            }
            savePhase(prefs, "prompted", progress = 100, versionCode = vc)
        }
        PhoneTelemetry.reportSoon(ctx)
    }

    private fun installPendingIntent(ctx: Context, apkFile: File, vc: Long): PendingIntent =
        PendingIntent.getActivity(
            ctx, vc.toInt(), apkInstallIntent(ctx, apkFile),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun apkInstallIntent(ctx: Context, apkFile: File): Intent {
        val uri: Uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun pruneOldFiles(dir: File, keepVc: Long) {
        val keepNames = setOf("update_$keepVc.apk", "update_$keepVc.apk.part")
        dir.listFiles()?.forEach { f ->
            if (f.name !in keepNames) runCatching { f.delete() }
        }
    }

    private fun installedVersionCode(ctx: Context): Long =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    private fun clientFor(s: com.symi.digitalhuman.data.AppSettings) = MacClient(s)

    private fun sha256File(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { inp ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun signatureMatches(ctx: Context, apkFile: File): Boolean = try {
        val piArchive = ctx.packageManager.getPackageArchiveInfo(
            apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES
        ) ?: return false
        val piSelf = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        fun signerHashes(signingInfo: android.content.pm.SigningInfo?): Set<String> {
            if (signingInfo == null) return emptySet()
            val arr = if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners
            else signingInfo.signingCertificateHistory
            return arr.map { sig ->
                MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                    .joinToString("") { "%02x".format(it) }
            }.toSet()
        }
        val a = signerHashes(piArchive.signingInfo)
        val b = signerHashes(piSelf.signingInfo)
        a.isNotEmpty() && a == b
    } catch (e: Exception) {
        Log.w(TAG, "签名校验异常: ${e.message}")
        false
    }

    private suspend fun logEventOnce(
        ctx: Context,
        prefs: android.content.SharedPreferences,
        key: String,
        type: String,
        detail: String,
    ) {
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("ev_$key", 0L) < 3_600_000L) return
        prefs.edit().putLong("ev_$key", now).apply()
        runCatching { AppDatabase.get(ctx).serviceEventDao().insert(ServiceEvent(type = type, detail = detail)) }
    }
}
