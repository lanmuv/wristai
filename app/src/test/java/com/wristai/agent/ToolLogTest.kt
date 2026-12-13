package com.wristai.agent

import com.wristai.llm.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolLogTest {
    private val steps = listOf(
        Step("think", "think", "思考", len = 10),
        Step("search", "server", "搜索：英伟达 H20", "2 条", result = "[1] H20 停产\nhttps://a.com/1\n2026-11-05 · TechPowerUp\n售价 140 万元"),
        Step("tool", "fetch_url", "读取网页 b.com", "完成", result = "参数：{\"url\":\"https://b.com\"}\n\n" + "正文".repeat(5000)),
    )
    private val sources = listOf(
        Source("H20 停产", "https://a.com/1", snippet = "售价 140 万元", cited = "售价 140 万元"),
        Source("别的", "https://c.com", snippet = "只在来源里出现的摘要"),
    )

    @Test
    fun detailedLogKeepsResultsAndCitations() {
        val log = ToolLog.build(steps, sources, 100_000)
        assertTrue(log.startsWith(ToolLog.OPEN))
        assertTrue(log.contains("- 搜索：英伟达 H20（2 条）"))
        assertTrue(log.contains("售价 140 万元"))
        assertTrue(log.contains("正文".repeat(5000)))
        assertTrue(log.contains("回答中引用的原文：售价 140 万元"))
        // 已在步骤结果里出现的网址不重复摘要；没出现过的补上
        assertTrue(log.contains("只在来源里出现的摘要"))
        assertFalse(log.contains("思考"))
    }

    @Test
    fun overBudgetTruncatesProportionally() {
        val log = ToolLog.build(steps, sources, 3000)
        assertTrue(log.length < 4500)
        assertTrue(log.contains("（已截断）"))
        assertTrue(log.contains("- 读取网页 b.com（完成）"))
    }

    @Test
    fun briefLogListsCallsOnly() {
        val log = ToolLog.build(steps, sources, 0)
        assertTrue(log.contains("- 搜索：英伟达 H20（2 条）"))
        assertFalse(log.contains("售价"))
        assertEquals("", ToolLog.build(listOf(Step("think", "think", "思考")), emptyList(), 0))
    }

    @Test fun titleAndUrlOnlySourcesSurvive() {
        val log = ToolLog.build(emptyList(), listOf(Source("天气", "https://weather.example")), 1000)
        assertTrue(log.contains("天气"))
        assertTrue(log.contains("https://weather.example"))
    }

    @Test fun manyResultsAndHeadersFitHardLimit() {
        val log = ToolLog.build(List(20) { steps[2] }, sources, 1500)
        assertTrue(log.length <= 1500)
        assertTrue(log.startsWith(ToolLog.OPEN))
        assertTrue(log.trimEnd().endsWith(ToolLog.CLOSE))
        assertTrue(log.contains("正文"))
    }
}
