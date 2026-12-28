package com.symi.digitalhuman

import com.symi.digitalhuman.data.ReportMerger
import com.symi.digitalhuman.data.SegmentPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureLogicTest {

    @Test
    fun reportMergerNeverRegressesToShorterOrBlank() {
        val local = "[08:43] [本人] 第一句话\n[08:44] [本人] 第二句话\n[08:45] [他人] 第三句话"
        val staleServer = "[08:43] [本人] 第一句话"
        assertEquals(local, ReportMerger.chooseRaw(local, staleServer))
        assertEquals(staleServer, ReportMerger.chooseRaw("", staleServer))

        // 本地稿非空时，服务端空干净稿/空总结绝不覆盖
        assertEquals("本机清洗稿", ReportMerger.keepNonEmpty("本机清洗稿", ""))
        assertEquals("Mac清洗稿", ReportMerger.keepNonEmpty("本机清洗稿", "Mac清洗稿"))
        assertEquals(3, ReportMerger.nonBlankLineCount(local))
        assertEquals(0, ReportMerger.nonBlankLineCount("  \n \n"))
    }

    @Test
    fun segmentPlannerMergesAdjacentAndCapsSilencePadding() {
        assertTrue(SegmentPlanner.shouldMerge(prevAudioEndMs = 10_000L, nextAudioStartMs = 12_500L, mergeWindowMs = 3_500L))
        assertFalse(SegmentPlanner.shouldMerge(prevAudioEndMs = 10_000L, nextAudioStartMs = 15_000L, mergeWindowMs = 3_500L))
        assertEquals(120L, SegmentPlanner.gapPaddingMs(10_000L, 10_010L))
        assertEquals(250L, SegmentPlanner.gapPaddingMs(10_000L, 10_250L))
        assertEquals(1_000L, SegmentPlanner.gapPaddingMs(10_000L, 13_000L))
    }

    @Test
    fun segmentPlannerFindsGapsAndKeepsMonotonicTimeline() {
        val segs = listOf(
            1_000L to 30_000L,   // end 31s
            31_200L to 30_000L,  // end 61.2s (连续 >30s 切分衔接间隔 0.2s，不是空洞)
            61_200L + 26 * 60_000L to 10_000L, // 26 分钟空洞
        )
        val gaps = SegmentPlanner.findTimelineGaps(segs, thresholdMs = 10 * 60_000L)
        assertEquals(1, gaps.size)
        assertEquals(61_200L, gaps[0].first)
        assertEquals(61_200L + 26 * 60_000L, gaps[0].second)
    }


    @Test
    fun bundledKwsKeywordsAreValidAndContainNoPersonalNickname() {
        val assets = java.io.File("src/main/assets/kws")
        val tokens = java.io.File(assets, "tokens.txt").readLines()
            .mapNotNull { it.trim().substringBefore(' ').takeIf { t -> t.isNotEmpty() } }.toHashSet()
        val lines = java.io.File(assets, "keywords.txt").readLines()
        var validLines = 0
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            assertFalse("keywords.txt 不支持注释行: $line", line.startsWith("#"))
            val at = line.lastIndexOf('@')
            assertTrue("缺少 发音@显示名 结构: $line", at > 0 && at < line.length - 1)
            val missing = line.substring(0, at).trim().split(' ', '\t').filter { it.isNotEmpty() && it !in tokens }
            assertTrue("含 tokens.txt 中不存在的发音: $missing", missing.isEmpty())
            validLines++
        }
        assertTrue(validLines >= 1)
    }


    @Test
    fun appUpdateRulesRespectCooldownMeteringAndResume() {
        assertTrue(com.symi.digitalhuman.data.AppUpdateRules.shouldAutoPrompt(0L, 0L, 155L, 10_000L))
        assertFalse(com.symi.digitalhuman.data.AppUpdateRules.shouldAutoPrompt(10_000L, 155L, 155L, 10_000L + 60_000L))
        assertTrue(com.symi.digitalhuman.data.AppUpdateRules.shouldAutoPrompt(10_000L, 155L, 156L, 10_000L + 60_000L))
        assertTrue(com.symi.digitalhuman.data.AppUpdateRules.shouldAutoPrompt(10_000L, 155L, 155L, 10_000L + 31 * 60_000L))

        assertTrue(com.symi.digitalhuman.data.AppUpdateRules.shouldDownloadNow(allowMetered = false, isMeteredNetwork = false))
        assertFalse(com.symi.digitalhuman.data.AppUpdateRules.shouldDownloadNow(allowMetered = false, isMeteredNetwork = true))
        assertTrue(com.symi.digitalhuman.data.AppUpdateRules.shouldDownloadNow(allowMetered = true, isMeteredNetwork = true))

        assertEquals("append", com.symi.digitalhuman.data.AppUpdateRules.actionForHttpCode(206, 1000L))
        assertEquals("overwrite", com.symi.digitalhuman.data.AppUpdateRules.actionForHttpCode(200, 1000L))
        assertEquals("overwrite", com.symi.digitalhuman.data.AppUpdateRules.actionForHttpCode(206, 0L))
        assertEquals("reset", com.symi.digitalhuman.data.AppUpdateRules.actionForHttpCode(416, 5000L))
        assertEquals("fail", com.symi.digitalhuman.data.AppUpdateRules.actionForHttpCode(500, 0L))

        assertTrue(com.symi.digitalhuman.data.AppUpdateRules.canReuseLocalFile(1000L, 1000L, true))
        assertFalse(com.symi.digitalhuman.data.AppUpdateRules.canReuseLocalFile(1000L, 900L, true))
        assertFalse(com.symi.digitalhuman.data.AppUpdateRules.canReuseLocalFile(1000L, 1000L, false))
    }
}
