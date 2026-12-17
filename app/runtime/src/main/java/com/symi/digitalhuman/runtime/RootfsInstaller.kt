package com.symi.digitalhuman.runtime

import android.content.Context
import java.io.File

/**
 * 首次启动把 assets 里的 rootfs.tar.gz 解压到 files/rootfs。
 *
 * 为什么扩展名是 .bin 而不是 .gz：内容其实是 tar.gz，但故意用 .bin 后缀 —— AGP 会把 assets 里的
 * `.gz` 自动解包（实测 328MB 的包被展开成 736MB 的 .tar，APK 里反而丢掉），
 * `.bin` 不在它的已知压缩列表里，会原样保留。
 * Android 自带 toybox tar（0.8.13）实测支持 `tar xzf -`（stdin）与 symlink 保留。
 *
 * 解压后必须校验关键文件，否则包损坏也会写 marker，之后永远起不来。
 */
object RootfsInstaller {

    private const val ASSET = "rootfs.bin"
    private const val MARKER = ".installed"
    /** 解压后约 726 MB，留 1.3 倍余量做空间检查 */
    private const val NEED_BYTES = (726L * 1024 * 1024 * 13) / 10

    /** rootfs 必须存在的文件，缺一个就判定失败 */
    private val REQUIRED = listOf(
        "opt/python/bin/python3",
        "usr/lib/ld-linux-aarch64.so.1",
        "app/main.py",
    )

    fun ensure(ctx: Context, onLog: (String) -> Unit): File {
        val root = File(ctx.filesDir, "rootfs")
        if (File(root, MARKER).exists() && verify(root, onLog)) {
            onLog("rootfs 已就绪：${root.absolutePath}")
            return root
        }

        repeat(2) { attempt ->
            onLog("解压 rootfs（第 ${attempt + 1} 次）…")
            val free = ctx.filesDir.usableSpace
            if (free < NEED_BYTES) {
                error("空间不足：可用 ${free / 1024 / 1024} MB，需要约 950 MB")
            }
            root.deleteRecursively()
            root.mkdirs()
            val t0 = System.currentTimeMillis()
            try {
                ctx.assets.open(ASSET).use { input ->
                    val p = ProcessBuilder("tar", "xzf", "-", "-C", root.absolutePath)
                        .redirectErrorStream(true)
                        .start()
                    p.outputStream.use { input.copyTo(it, 1 shl 16) }
                    val out = p.inputStream.bufferedReader().readText()
                    if (p.waitFor() != 0) error("tar 退出码非 0\n$out")
                }
                if (!verify(root, onLog)) error("解压后校验失败")
                File(root, MARKER).writeText(System.currentTimeMillis().toString())
                onLog("解压完成 ${(System.currentTimeMillis() - t0) / 1000}s")
                return root
            } catch (e: Exception) {
                onLog("失败：${e.message}")
                root.deleteRecursively()
            }
        }
        error("rootfs 解压两次都失败，请检查 APK 完整性")
    }

    private fun verify(root: File, onLog: (String) -> Unit): Boolean {
        val missing = REQUIRED.filterNot { File(root, it).exists() }
        if (missing.isNotEmpty()) {
            onLog("校验缺文件：${missing.joinToString()}")
            return false
        }
        return true
    }
}
