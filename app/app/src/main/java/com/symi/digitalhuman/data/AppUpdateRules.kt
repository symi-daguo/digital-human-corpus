package com.symi.digitalhuman.data

/**
 * 团队 OTA 升级的纯决策规则（零 Android 依赖，供 JVM 单测覆盖）。
 */
object AppUpdateRules {

    /** 后台/前台提醒冷却：同一版本 30 分钟内不重复主动弹窗，避免用户点「取消」后被每 30 秒骚扰。 */
    const val PROMPT_COOLDOWN_MS: Long = 30 * 60 * 1000L

    fun shouldAutoPrompt(
        lastPromptAtMs: Long,
        lastPromptVersion: Long,
        targetVersion: Long,
        nowMs: Long,
        cooldownMs: Long = PROMPT_COOLDOWN_MS,
    ): Boolean {
        if (targetVersion <= 0) return false
        if (lastPromptVersion != targetVersion || lastPromptAtMs <= 0L) return true
        return nowMs - lastPromptAtMs >= cooldownMs
    }

    /** 是否允许立即下载：用户在设置里允许移动网络上传，或当前本来就是非计费网络（Wi-Fi）。 */
    fun shouldDownloadNow(allowMetered: Boolean, isMeteredNetwork: Boolean): Boolean =
        allowMetered || !isMeteredNetwork

    /** 下载接口 HTTP 状态决策：append=从断点追加写，overwrite=从头覆盖写，reset=本地断点越界删掉重下，fail=重试。 */
    fun actionForHttpCode(code: Int, rangeStart: Long): String = when {
        code == 206 && rangeStart > 0L -> "append"
        code == 200 || code == 206 -> "overwrite"
        code == 416 -> "reset"
        else -> "fail"
    }

    /** 本地已完整文件是否直接复用（免重复下载 300MB）。 */
    fun canReuseLocalFile(expectedSize: Long, actualSize: Long, shaMatches: Boolean): Boolean =
        expectedSize > 0L && actualSize == expectedSize && shaMatches
}
