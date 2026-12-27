package com.wristai.agent

import com.wristai.data.db.MemoryEntity
import com.wristai.data.db.MessageEntity
import com.wristai.data.settings.AppSettings
import com.wristai.ui.chat.usageDetail
import com.wristai.ui.chat.usageLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheStabilityTest {
    /** 系统提示词排在最前面，日期、记忆、用没用过工具都不能进去：变一个字，后面整段缓存作废 */
    @Test fun systemPromptHasNothingThatChanges() {
        val s = AppSettings()
        val sys = Prompts.system(s, "", ToolRegistry.enabled(s, true), "测试搜索")
        assertFalse(Regex("\\d{1,2}:\\d{2}|\\d{4}年|今天是").containsMatchIn(sys))
        assertTrue(sys.contains(ToolLog.OPEN))
        assertTrue(sys.contains(Prompts.MEMORY_HEAD))
    }

    private fun mem(id: Long, at: Long) = MemoryEntity(id, "记忆$id", at)

    @Test fun newMemoryOnlyTouchesLaterMessages() {
        val old = listOf(mem(2, 50), mem(1, 10))
        val before = Prompts.memoryNotes(listOf(100, 200), old)
        assertEquals("【长期记忆】（编号：内容）\n- 1：记忆1\n- 2：记忆2\n\n", before[0])
        assertEquals("", before[1])
        // 第二条消息之后新记住一条，再发第三条：前两条发出去的内容一字不变
        val after = Prompts.memoryNotes(listOf(100, 200, 300), old + mem(3, 250))
        assertEquals(before, after.take(2))
        assertTrue(after[2].contains("- 3：记忆3"))
    }

    @Test fun memoryNeverGetsLost() {
        // 重新生成旧问题时，比它更晚的记忆也要带上
        assertTrue(Prompts.memoryNotes(listOf(100), listOf(mem(1, 500))).single().contains("记忆1"))
        assertEquals(emptyList<String>(), Prompts.memoryNotes(emptyList(), listOf(mem(1, 1))))
    }

    @Test fun replayBudgetDropsInBigStepsAndKeepsNewest() {
        assertEquals(0, replayDrop(listOf(90, 90, 90), 300))
        assertEquals(3, replayDrop(listOf(90, 90, 90, 90), 300)) // 一次丢到一半以下，之后好几轮都不用再丢
        assertEquals(1, replayDrop(listOf(90, 400), 300))
        assertEquals(0, replayDrop(listOf(400), 300))
        assertEquals(MAX_REPLAY_TOTAL, replayBudget(900_000))
        assertEquals(96 * 1024, replayBudget(10_000))
        // 压缩要先于丢弃触发，否则一段对话里会先后作废两次
        for (at in listOf(32_000, 64_000, 128_000)) assertTrue(replayBudget(at) > at * REPLAY_BYTES_PER_TOKEN)
    }

    @Test fun sentAtIsStablePerMessage() {
        val t = 1_765_000_000_000L
        assertEquals(Prompts.sentAt(t), Prompts.sentAt(t))
        assertTrue(Regex("（发送于 \\d{4}年\\d{1,2}月\\d{1,2}日 星期. \\d{2}:\\d{2}）$").containsMatchIn(Prompts.sentAt(t)))
    }

    @Test fun usageShowsLastContextAndCacheRate() {
        val m = MessageEntity(sessionId = 1, role = "assistant", content = "x",
            inputTokens = 1_100_000, outputTokens = 2100, cachedTokens = 990_000, contextTokens = 76_000, requests = 15)
        assertEquals("↑76k 缓存90% ↓2.1k", usageLine(m))
        assertTrue(usageDetail(m).startsWith("15 次请求 · 累计输入 1.1M（缓存命中 990k，90%）"))
        val head = usageDetail(m.copy(headTokens = 20_000, headCached = 19_840))
        assertTrue(head, head.contains("提问时已有的内容命中 99%"))
        // 实测（2026-12-27）的一次搜索回答：总命中 61%，没命中的都是新搜到的内容
        val search = m.copy(inputTokens = 36_382, cachedTokens = 22_272, contextTokens = 25_126, requests = 1, headTokens = 11_256, headCached = 11_008)
        assertEquals("↑25k 缓存97% 新增14k ↓2.1k", usageLine(search))
        assertTrue(usageDetail(search), usageDetail(search).contains("，61%）") && usageDetail(search).contains("这次新增的 14k"))
        // 纯文本回答没有新增
        assertEquals("↑25k 缓存98% ↓2.1k", usageLine(m.copy(inputTokens = 25_343, cachedTokens = 25_088, contextTokens = 25_343, requests = 1, headTokens = 25_343, headCached = 25_088)))
        // 第二次请求把旧内容也丢了：没命中的比新增的多，要照实显示总命中率
        assertEquals("↑26k 缓存30% ↓2.1k", usageLine(m.copy(inputTokens = 36_300, cachedTokens = 11_008, contextTokens = 25_500, requests = 2, headTokens = 11_256, headCached = 11_008)))
        // 旧消息没有新字段：退回累计输入
        assertEquals("↑1.1M ↓2.1k", usageLine(m.copy(cachedTokens = 0, contextTokens = 0, requests = 0)))
    }
}
