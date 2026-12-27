package com.wristai.ui.chat

import com.wristai.agent.Process
import com.wristai.agent.Step
import org.junit.Assert.assertEquals
import org.junit.Test

class ProcessTest {
    private fun think(len: Int, ms: Long) = Step("think", "think", "思考", len = len, ms = ms)
    private fun search(q: String) = Step("search", "server", "搜索：$q", "完成", ms = 500)

    @Test
    fun adjacentThinkSegmentsMergeIntoOne() {
        val reasoning = "AAAA" + "BBBB" + "CCCCCC" + "DDDD"
        val steps = listOf(think(4, 1000), think(4, 1000), search("x"), think(6, 1000), think(4, 2000))
        val items = Process.items(steps, reasoning, 0, streaming = false, thinkingNow = false, showReasoning = true)
        assertEquals(listOf("think", "search", "think"), items.map { it.kind })
        assertEquals("AAAABBBB", items[0].text)
        assertEquals(2000L, items[0].ms)
        assertEquals("CCCCCCDDDD", items[2].text)
        assertEquals("已思考 3 秒", items[2].title)
    }

    @Test
    fun summaryShowsTotalDuration() {
        val reasoning = "AAAA" + "BBBB"
        val steps = listOf(think(4, 1000), search("a"), search("b"), think(4, 1000))
        val items = Process.items(steps, reasoning, 0, streaming = false, thinkingNow = false, showReasoning = true)
        assertEquals("思考 2 段 · 2 次工具 · 共 25 秒", Process.summary(items, 25_400))
        assertEquals("思考 2 段 · 2 次工具 · 共 1 分 5 秒", Process.summary(items, 65_000))
        // 旧消息没有总耗时：用各项之和
        assertEquals("思考 2 段 · 2 次工具 · 共 3 秒", Process.summary(items, 0))
    }
}
