package com.symi.digitalhuman.data

/**
 * 日报文本合并的纯逻辑（零 Android 依赖，便于 JVM 单测）。
 *
 * 解决「服务端窗口外未处理时旧稿/空稿覆盖本机已转写稿」的回退问题：
 * 合并只允许内容变多或保持，绝不允许用空串或更少的行覆盖已有非空内容。
 */
object ReportMerger {

    fun nonBlankLineCount(s: String): Int =
        if (s.isBlank()) 0 else s.lineSequence().count { it.isNotBlank() }

    /** 原始稿：优先行数更多的版本（覆盖更完整的分段），行数相同时优先非空的 incoming。 */
    fun chooseRaw(local: String, incoming: String): String {
        val li = nonBlankLineCount(incoming)
        val ll = nonBlankLineCount(local)
        return when {
            li == 0 && ll == 0 -> incoming.ifBlank { local }
            li > ll -> incoming
            ll > li -> local
            else -> incoming.ifBlank { local }
        }
    }

    /** 干净稿/总结：incoming 非空才用 incoming，否则保留本地非空旧值。 */
    fun keepNonEmpty(local: String, incoming: String): String =
        if (incoming.isNotBlank()) incoming else local
}
