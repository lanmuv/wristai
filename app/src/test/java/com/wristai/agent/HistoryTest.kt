package com.wristai.agent

import com.wristai.data.settings.Vendor
import com.wristai.llm.Caps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryTest {
    /** 0.6.6 的问题：上限 20 条时，第 21 条消息一来就整块丢掉 40 条，只剩最近 2 条 */
    @Test fun windowKeepsAtLeastHalfOfLimit() {
        for (limit in listOf(2, 3, 20, 50, 100, 200, 500, 2000)) for (total in 1..(limit * 3)) {
            val kept = total - historyDrop(total, limit)
            assertTrue("limit=$limit total=$total kept=$kept", kept <= limit && kept >= minOf(total, limit / 2))
        }
        assertEquals(0, historyDrop(20, 20))
        assertEquals(10, historyDrop(21, 20))
        assertEquals(40, historyDrop(201, 200))
    }

    @Test fun windowStartStaysPutBetweenSlides() {
        // 上限 100：连续 40 条消息内起点不变，上下文缓存才能命中
        assertEquals(1, (101..140).map { historyDrop(it, 100) }.distinct().size)
        assertEquals(80, historyDrop(141, 100))
    }

    @Test fun largeResultsShrinkInsteadOfDisappearing() {
        // 引号和换行转义后翻倍：5 个 4 万字的网页，按原文算没超、按 JSON 算超了
        val page = "\"引用\"\n".repeat(8000)
        val steps = List(5) { Step("tool", "fetch_url", "读取网页 $it", "完成", result = page) }
        val json = StoredTools.encodeSteps(steps)
        val back = StoredTools.decode(json, "").steps
        assertEquals(5, back.size)
        assertTrue(back.all { it.result.length >= 2_000 })
    }

    @Test fun auxCallsLeaveRoomForThinking() {
        assertEquals(0, Caps.auxHeadroom(Vendor.DEEPSEEK))
        for (v in listOf(Vendor.ANTHROPIC, Vendor.OPENAI, Vendor.GEMINI, Vendor.OPENROUTER, Vendor.CUSTOM)) assertTrue(Caps.auxHeadroom(v) >= 2000)
    }
}
