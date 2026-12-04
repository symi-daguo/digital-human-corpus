package com.symi.digitalhuman.runtime

import android.content.Context
import java.io.File

/**
 * 用 proot 把 rootfs 当 "/" 跑起来。
 *
 * 命令行参照手机上 com.symi.hasskit / io.github.ccch1mneyyy.dsh_app 的实际参数：
 *   libproot.so -0 -l --kill-on-exit -r <rootfs> -w / -b /proc -b /dev -b /sys <cmd>
 */
class ProotLauncher(private val ctx: Context) {

    @Volatile var process: Process? = null
        private set

    fun start(rootfs: File, onLog: (String) -> Unit): Boolean {
        val proot = File(ctx.applicationInfo.nativeLibraryDir, "libproot.so")
        if (!proot.exists()) {
            onLog("缺 libproot.so（${proot.absolutePath}）")
            return false
        }
        val py = File(rootfs, "opt/python/bin/python3")
        if (!py.exists()) {
            onLog("rootfs 里没有 /opt/python（${py.absolutePath}）")
            return false
        }
        val main = File(rootfs, "app/main.py")
        if (!main.exists()) {
            onLog("rootfs 里没有 app/main.py（${main.absolutePath}）")
            return false
        }
        // proot 会把宿主的 /dev bind 进来，但容器内若 /dev/null 不可写，很多库会崩
        if (!File("/dev/null").canWrite()) onLog("警告：/dev/null 不可写")

        val cmd = listOf(
            proot.absolutePath,
            "-0",                       // 伪装 uid 0（proot 用户态，不需要真 root）
            "-l",                       // 用 rootfs 里的 ld-linux
            "--kill-on-exit",
            "-r", rootfs.absolutePath,
            "-w", "/",
            "-b", "/proc", "-b", "/dev", "-b", "/sys",
            "/opt/python/bin/python3", "-OO", "-m", "uvicorn",
            "app.main:app", "--host", "127.0.0.1", "--port", "8766", "--workers", "1",
        )
        onLog("启动：${cmd.joinToString(" ")}")

        return try {
            val pb = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .directory(rootfs)
            val env = pb.environment()
            env["DH_DATA_DIR"] = File(ctx.filesDir, "data").absolutePath
            env["DH_ENV_FILE"] = File(ctx.filesDir, "env.local").absolutePath
            env["PYTHONUNBUFFERED"] = "1"
            env["PYTHONDONTWRITEBYTECODE"] = "1"   // 不给闪存写 .pyc
            env["HOME"] = "/root"
            // 关键：Android 的 Bionic 链接器不会自动搜索 nativeLibraryDir，
            // libproot.so 依赖 libtalloc.so / libandroid-shmem.so（都在同一目录），
            // 不设这个变量会报 "library libtalloc.so not found"。
            env["LD_LIBRARY_PATH"] = ctx.applicationInfo.nativeLibraryDir
            // 这个 proot 是 Termux 改版，内部硬编码了
            // /data/data/com.termux/files/usr/tmp —— 我们的包名不同，必须用 TMPDIR /
            // PROOT_TMP_DIR 覆盖，否则它会 "can't canonicalize ... <termux tmp>" 然后
            // 连带 execve 失败（表现为 "interpreter not found"，极易误判成缺 ld-linux）。
            val tmp = File(ctx.cacheDir, "proot-tmp").apply { mkdirs() }
            env["TMPDIR"] = tmp.absolutePath
            env["PROOT_TMP_DIR"] = tmp.absolutePath
            // 容器内的 /tmp 也要真实存在，proot 会在里面建临时文件
            File(rootfs, "tmp").mkdirs()
            val p = pb.start()
            process = p
            Thread({ p.inputStream.bufferedReader().forEachLine { onLog("[svc] $it") } },
                   "proot-log").apply { isDaemon = true }.start()
            true
        } catch (e: Exception) {
            onLog("启动失败：${e.message}")
            false
        }
    }

    fun stop() {
        process?.destroy()
        process = null
    }

    val isAlive: Boolean get() = process?.isAlive == true
}
