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
import java.util.concurrent.atomic.AtomicBoolean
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
    const val VOICE_URL_GH =
        "https://gh-proxy.com/https://github.com/symi-daguo/digital-human-corpus/releases/download/model-packs-v1/phone-voice-pack-v1.zip"
    val VOICE_URLS = listOf(VOICE_URL, VOICE_URL_GH)

    // 0.5.0 新增：精准语音包（Qwen3-ASR-0.6B int8，离线终稿精度最高，按需加载、空闲释放）
    const val QWEN_PACK_ID = "qwen3"
    const val QWEN_URL =
        "https://www.cnsymi.cn/digital-human-corpus/models/qwen3-asr-pack-v1.zip"
    /** 主源：GitHub Release 资产经 gh-proxy（实测 20MB/s+）；站点直链作回退。 */
    const val QWEN_URL_GH =
        "https://gh-proxy.com/https://github.com/symi-daguo/digital-human-corpus/releases/download/model-packs-v1/qwen3-asr-pack-v1.zip"
    val QWEN_URLS = listOf(QWEN_URL_GH, QWEN_URL)
    const val QWEN_SHA256 =
        "cda9f7bc5541808c92813dbdf90c585537d8ac26b07f272cb9be437faaaeac5e"
    const val QWEN_ZIP_BYTES = 851_917_495L
    const val QWEN_UI_SIZE = "约 812 MB 下载 / 解压约 941 MB"
    const val QWEN_MIN_FREE_MB = 2500L

    /** 防并发：0.5.0 实测发现 UI 作用域取消不会中断阻塞 IO 循环，重复点击会两个线程同时写同一 tmp 导致文件损坏。 */
    private val voiceLock = AtomicBoolean(false)
    private val qwenLock = AtomicBoolean(false)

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
        if (!voiceLock.compareAndSet(false, true)) throw IOException("语音增强包正在下载中，请稍候")
        try {
        val root = File(ctx.filesDir, "model-packs").apply { mkdirs() }
        val tmp = File(root, "voice-download.tmp")
        fetchToFile(VOICE_URLS, tmp, VOICE_ZIP_BYTES, onProgress)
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
        } finally {
            voiceLock.set(false)
        }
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

    // ---------- 0.5.0 精准语音包（Qwen3-ASR-0.6B） ----------

    fun qwenPackDir(ctx: Context): File = File(ctx.filesDir, "model-packs/qwen3")

    fun isQwenInstalled(ctx: Context): Boolean {
        val dir = qwenPackDir(ctx)
        return File(dir, "conv_frontend.onnx").let { it.isFile && it.length() > 0L } &&
            File(dir, "encoder.int8.onnx").let { it.isFile && it.length() > 0L } &&
            File(dir, "decoder.int8.onnx").let { it.isFile && it.length() > 0L } &&
            File(dir, "tokenizer/vocab.json").let { it.isFile && it.length() > 0L } &&
            File(dir, "tokenizer/merges.txt").let { it.isFile && it.length() > 0L }
    }

    fun qwenInstalledBytes(ctx: Context): Long {
        val dir = qwenPackDir(ctx)
        if (!dir.isDirectory) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    data class QwenRecommendation(
        val totalRamGb: Int,
        val freeStorageMb: Long,
        val recommended: Boolean,
        val canInstall: Boolean,
        val summary: String,
    )

    /** 按手机总内存与可用存储给出精准包建议：包大、加载后约 1.5GB，低内存机型不建议。 */
    fun recommendQwen(ctx: Context): QwenRecommendation {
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
        val canInstall = freeMb >= QWEN_MIN_FREE_MB
        val recommended = canInstall && ramGb >= 8
        val summary = when {
            !canInstall -> "可用存储仅 ${freeMb} MB，需至少 ${QWEN_MIN_FREE_MB} MB（下载 + 解压）才能安装；请先清理空间"
            ramGb >= 8 -> "本机约 ${ramGb} GB 内存：推荐安装，离线终稿精度最高；冷加载约 1.5 GB，连续转写超阈值自动重建，空闲 60 秒释放"
            ramGb >= 6 -> "本机约 ${ramGb} GB 内存：可安装；冷加载约 1.5 GB，后台内存紧张时可能被回收并回退增强包/轻量识别"
            else -> "本机约 ${ramGb} GB 内存：不建议安装；请先用离线语音增强包或保持轻量基础包"
        }
        return QwenRecommendation(ramGb, freeMb, recommended, canInstall, summary)
    }

    /** 下载并安装精准语音包。**阻塞调用**，必须在 IO 线程执行。 */
    fun downloadQwen(ctx: Context, onProgress: (Int) -> Unit): Result<Unit> = runCatching {
        if (!qwenLock.compareAndSet(false, true)) throw IOException("精准语音包正在下载中，请稍候")
        try {
        val root = File(ctx.filesDir, "model-packs").apply { mkdirs() }
        val tmp = File(root, "qwen-download.tmp")
        fetchToFile(QWEN_URLS, tmp, QWEN_ZIP_BYTES, onProgress)
        val sha = sha256(tmp)
        if (!sha.equals(QWEN_SHA256, ignoreCase = true)) {
            tmp.delete()
            throw IOException("安装包校验失败（SHA256 不匹配），已删除，请重试")
        }
        onProgress(100)
        val stage = File(root, "qwen.new")
        stage.deleteRecursively()
        stage.mkdirs()
        unzipSafe(tmp, stage) { pct -> onProgress(100 + (pct / 2).coerceIn(0, 100)) }
        val required = listOf(
            "conv_frontend.onnx",
            "encoder.int8.onnx",
            "decoder.int8.onnx",
            "tokenizer/vocab.json",
            "tokenizer/merges.txt",
        )
        required.forEach { rel ->
            val f = File(stage, rel)
            if (!f.isFile || f.length() == 0L) throw IOException("压缩包缺少文件：$rel")
        }
        val target = qwenPackDir(ctx)
        if (target.exists()) target.deleteRecursively()
        if (!stage.renameTo(target)) throw IOException("安装精准语音包失败：无法落盘")
        tmp.delete()
        LocalPipeline.releaseAsr()
        Log.i(TAG, "精准语音包安装完成：${target.absolutePath}")
        } finally {
            qwenLock.set(false)
        }
    }

    /** 卸载精准语音包，回退到离线语音增强包或轻量识别。 */
    fun uninstallQwen(ctx: Context): Result<Unit> = runCatching {
        val dir = qwenPackDir(ctx)
        if (dir.exists() && !dir.deleteRecursively()) throw IOException("删除精准语音包失败")
        File(ctx.filesDir, "model-packs/qwen-download.tmp").delete()
        LocalPipeline.releaseAsr()
        Log.i(TAG, "精准语音包已移除")
    }

    /**
     * 按候选 URL 顺序下载到临时文件，支持断点续传（Range + Content-Range 起点校验）。
     * 任一源失败自动换下一个；临时文件异常（>= 目标大小或续传起点不一致）会清掉重下。
     */
    private fun fetchToFile(urls: List<String>, tmp: File, totalBytes: Long, onProgress: (Int) -> Unit) {
        var lastErr: Exception? = null
        for (url in urls) {
            try {
                var existing = if (tmp.isFile) tmp.length() else 0L
                if (existing >= totalBytes) { tmp.delete(); existing = 0L }
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", "DigitalHuman/${com.symi.digitalhuman.BuildConfig.VERSION_NAME}")
                if (existing in 1L until totalBytes) reqBuilder.header("Range", "bytes=$existing-")
                http.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("下载失败：HTTP ${resp.code}")
                    val rangeStart = Regex("bytes\\s+(\\d+)-").find(resp.header("Content-Range") ?: "")
                        ?.groupValues?.get(1)?.toLongOrNull()
                    val append = resp.code == 206 && existing in 1L until totalBytes && rangeStart == existing
                    if (!append) {
                        tmp.delete()
                        if (resp.code != 200) throw IOException("续传位置不一致（HTTP ${resp.code}）")
                    }
                    var done = if (append) existing else 0L
                    resp.body.byteStream().use { ins ->
                        FileOutputStream(tmp, append).use { out ->
                            val buf = ByteArray(256 * 1024)
                            while (true) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                onProgress(((done * 100 / totalBytes).coerceIn(0, 100)).toInt())
                            }
                            out.fd.sync()
                        }
                    }
                    if (tmp.length() != totalBytes) {
                        throw IOException("下载不完整：${tmp.length()} / $totalBytes 字节")
                    }
                }
                return
            } catch (e: Exception) {
                lastErr = e
                Log.w(TAG, "下载源失败 ${e.message} ($url)")
                if (tmp.isFile && tmp.length() >= totalBytes) tmp.delete()
            }
        }
        throw lastErr ?: IOException("下载失败：没有可用下载源")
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
