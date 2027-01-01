package com.symi.digitalhuman.local

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * 手机端可选模型包管理（0.4.0）。
 *
 * 基础 APK 只带轻量流式 ASR（约 24MB）；SenseVoice 228MB + 声纹 38MB 改为
 * 「语音增强包」按需下载到 app 私有目录，安装后本机精度恢复到原线上水平，
 * 并重新启用车载/声纹能力。文件全部落在 `filesDir/model-packs/voice/`，
 * 不占公共存储、不需要存储权限，卸载 App 一并清理。
 */
object ModelPackManager {

    private const val TAG = "ModelPackManager"
    const val VOICE_PACK_ID = "voice"
    const val VOICE_URL =
        "https://www.cnsymi.cn/digital-human-corpus/models/phone-voice-pack-v1.zip"
    const val VOICE_SHA256 =
        "07c1df5d9362bd2d5fbc8d91922733f0f0f85cabe6d01e2d050a13167d966c80"
    const val VOICE_ZIP_BYTES = 197_079_516L
    const val VOICE_UI_SIZE = "约 188 MB 下载 / 解压约 266 MB"

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.MINUTES)
        .build()

    fun voicePackDir(ctx: Context): File = File(ctx.filesDir, "model-packs/voice")

    fun isVoiceInstalled(ctx: Context): Boolean {
        val dir = voicePackDir(ctx)
        return File(dir, "sensevoice/model.int8.onnx").let { it.isFile && it.length() > 0L } &&
            File(dir, "sensevoice/tokens.txt").let { it.isFile && it.length() > 0L } &&
            File(dir, "speaker/speaker_ecapa.onnx").let { it.isFile && it.length() > 0L }
    }

    fun voiceInstalledBytes(ctx: Context): Long {
        val dir = voicePackDir(ctx)
        if (!dir.isDirectory) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    data class VoiceRecommendation(
        val totalRamGb: Int,
        val freeStorageMb: Long,
        val recommended: Boolean,
        val canInstall: Boolean,
        val summary: String,
    )

    /** 按手机总内存与可用存储给出增强包建议（0.4.1，用户要求按机型内存推荐）。 */
    fun recommendVoice(ctx: Context): VoiceRecommendation {
        val ramGb = try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            (mi.totalMem / (1024L * 1024L * 1024L)).toInt().coerceAtLeast(1)
        } catch (_: Exception) {
            0
        }
        val freeMb = try {
            val stat = android.os.StatFs(ctx.filesDir.absolutePath)
            stat.availableBytes / (1024L * 1024L)
        } catch (_: Exception) {
            0L
        }
        val canInstall = freeMb >= 600L
        val recommended = canInstall && ramGb >= 6
        val summary = when {
            !canInstall -> "可用存储仅 ${freeMb} MB，需至少 600 MB 才能下载/解压；请先清理空间"
            ramGb >= 8 -> "本机约 ${ramGb} GB 内存：推荐安装，离线高精度转写与声纹都可用（常驻约 300–500 MB）"
            ramGb >= 6 -> "本机约 ${ramGb} GB 内存：建议安装以恢复高精度与声纹；后台内存紧张时可能被系统回收并自动回退轻量识别"
            else -> "本机约 ${ramGb} GB 内存：建议保持轻量基础包（轻量识别准确率有限）；如确需声纹可自行安装，但后台更容易被系统回收"
        }
        return VoiceRecommendation(ramGb, freeMb, recommended, canInstall, summary)
    }

    /**
     * 下载并安装语音增强包。**阻塞调用**，必须在 IO 线程执行。
     * @param onProgress 0..100；>100 表示正在解压（101..199，用 100 显示）。
     */
    fun downloadVoice(ctx: Context, onProgress: (Int) -> Unit): Result<Unit> = runCatching {
        val root = File(ctx.filesDir, "model-packs").apply { mkdirs() }
        val tmp = File(root, "voice-download.tmp")
        val existing = if (tmp.isFile) tmp.length() else 0L
        val reqBuilder = Request.Builder()
            .url(VOICE_URL)
            .header("User-Agent", "DigitalHuman/${com.symi.digitalhuman.BuildConfig.VERSION_NAME}")
        if (existing in 1L until VOICE_ZIP_BYTES) {
            reqBuilder.header("Range", "bytes=$existing-")
        }
        http.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("下载失败：HTTP ${resp.code}")
            val append = resp.code == 206 && existing in 1L until VOICE_ZIP_BYTES
            if (!append) {
                tmp.delete()
                if (resp.code != 200) throw IOException("下载失败：HTTP ${resp.code}")
            }
            val total = VOICE_ZIP_BYTES
            var done = if (append) existing else 0L
            resp.body.byteStream().use { ins ->
                FileOutputStream(tmp, append).use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        onProgress(((done * 100 / total).coerceIn(0, 100)).toInt())
                    }
                    out.fd.sync()
                }
            }
            if (tmp.length() != VOICE_ZIP_BYTES) {
                throw IOException("下载不完整：${tmp.length()} / $VOICE_ZIP_BYTES 字节，可重试续传")
            }
        }
        val sha = sha256(tmp)
        if (!sha.equals(VOICE_SHA256, ignoreCase = true)) {
            tmp.delete()
            throw IOException("安装包校验失败（SHA256 不匹配），已删除，请重试")
        }
        onProgress(100)
        val stage = File(root, "voice.new")
        stage.deleteRecursively()
        stage.mkdirs()
        unzipSafe(tmp, stage) { pct -> onProgress(100 + (pct / 2).coerceIn(0, 100)) }
        val required = listOf(
            "sensevoice/model.int8.onnx",
            "sensevoice/tokens.txt",
            "speaker/speaker_ecapa.onnx",
        )
        required.forEach { rel ->
            val f = File(stage, rel)
            if (!f.isFile || f.length() == 0L) throw IOException("压缩包缺少文件：$rel")
        }
        // 覆盖旧包：先删旧目录再 rename（同一 filesDir 内原子性足够；中途失败下次会重新下载）
        val target = voicePackDir(ctx)
        if (target.exists()) target.deleteRecursively()
        if (!stage.renameTo(target)) throw IOException("安装增强包失败：无法落盘")
        tmp.delete()
        // 释放旧 ASR / 声纹实例，下次识别自动切到 SenseVoice，声纹恢复
        LocalPipeline.releaseAsr()
        com.symi.digitalhuman.audio.VoiceprintEngine.reset()
        Log.i(TAG, "语音增强包安装完成：${target.absolutePath}")
    }

    /** 卸载增强包，回到基础轻量 ASR（声纹暂不可用）。 */
    fun uninstallVoice(ctx: Context): Result<Unit> = runCatching {
        val dir = voicePackDir(ctx)
        if (dir.exists() && !dir.deleteRecursively()) throw IOException("删除增强包失败")
        File(ctx.filesDir, "model-packs/voice-download.tmp").delete()
        LocalPipeline.releaseAsr()
        com.symi.digitalhuman.audio.VoiceprintEngine.reset()
        Log.i(TAG, "语音增强包已移除")
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun unzipSafe(zip: File, dest: File, onProgress: (Int) -> Unit) {
        val destPath = dest.canonicalPath + File.separator
        val totalBytes = zip.length().coerceAtLeast(1L)
        var unzipped = 0L
        ZipInputStream(BufferedInputStream(zip.inputStream())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val outFile = File(dest, entry.name)
                if (!outFile.canonicalPath.startsWith(destPath)) {
                    throw IOException("压缩包包含非法路径：${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { out -> zis.copyTo(out, 256 * 1024) }
                    unzipped += outFile.length()
                    onProgress(((unzipped * 200 / totalBytes).coerceIn(0, 200)).toInt())
                }
                zis.closeEntry()
            }
        }
    }
}
