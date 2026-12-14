package com.wristai.agent

import com.wristai.data.db.MessageEntity
import com.wristai.data.settings.AppSettings
import com.wristai.ui.chat.usageDetail
import com.wristai.ui.chat.usageLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheStabilityTest {
    @Test fun systemPromptHasNoClockTime() {
        val sys = Prompts.system(AppSettings(), "", emptyList(), emptyList(), null)
        assertFalse(Regex("\\d{1,2}:\\d{2}").containsMatchIn(sys))
        assertTrue(sys.contains("今天是"))
    }

    @Test fun sentAtIsStablePerMessage() {
        val t = 1_765_000_000_000L
        assertEquals(Prompts.sentAt(t), Prompts.sentAt(t))
        assertTrue(Regex("（发送于 \\d{1,2}月\\d{1,2}日 \\d{2}:\\d{2}）$").containsMatchIn(Prompts.sentAt(t)))
    }

    @Test fun usageShowsLastContextAndCacheRate() {
        val m = MessageEntity(sessionId = 1, role = "assistant", content = "x",
            inputTokens = 1_100_000, outputTokens = 2100, cachedTokens = 990_000, contextTokens = 76_000, requests = 15)
        assertEquals("↑76k 缓存90% ↓2.1k", usageLine(m))
        assertTrue(usageDetail(m).startsWith("15 次请求 · 累计输入 1.1M（缓存命中 990k）"))
        // 旧消息没有新字段：退回累计输入
        assertEquals("↑1.1M ↓2.1k", usageLine(m.copy(cachedTokens = 0, contextTokens = 0, requests = 0)))
    }
}
