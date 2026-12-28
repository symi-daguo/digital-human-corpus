package com.symi.digitalhuman.data

/**
 * 碎段合并与切分的纯规则（零 Android 依赖，供单测覆盖）。
 */
object SegmentPlanner {

    /** 两段 VAD 输出起点/终点间隔不超过 mergeWindowMs 时视为同一句的抖动切片。 */
    fun shouldMerge(prevAudioEndMs: Long, nextAudioStartMs: Long, mergeWindowMs: Long): Boolean {
        if (nextAudioStartMs < prevAudioEndMs) return true   // 轻微重叠也合并（防重复漏词由后续去重处理）
        return nextAudioStartMs - prevAudioEndMs <= mergeWindowMs
    }

    /** 拼接两段之间的静音长度（毫秒）：按真实间隔补足，夹在 120ms..1000ms，防词硬切又不拉长时间。 */
    fun gapPaddingMs(prevAudioEndMs: Long, nextAudioStartMs: Long): Long {
        val gap = nextAudioStartMs - prevAudioEndMs
        return gap.coerceIn(120L, 1000L)
    }

    /** 段级时间轴空洞检测：连续相邻段间隔超过阈值（毫秒）记为空洞，返回空洞列表。 */
    fun findTimelineGaps(
        segments: List<Pair<Long, Long>>,   // (startMs, durationMs) 升序
        thresholdMs: Long,
    ): List<Pair<Long, Long>> {
        if (segments.size < 2) return emptyList()
        val sorted = segments.sortedBy { it.first }
        val out = ArrayList<Pair<Long, Long>>()
        var prevEnd = sorted[0].let { it.first + it.second }
        for (i in 1 until sorted.size) {
            val (s, d) = sorted[i]
            if (s - prevEnd > thresholdMs) out.add(prevEnd to s)
            prevEnd = maxOf(prevEnd, s + d)
        }
        return out
    }
}
