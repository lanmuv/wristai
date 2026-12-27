package com.wristai.agent

import com.wristai.data.db.MessageEntity
import com.wristai.data.settings.SearchMode
import com.wristai.llm.LlmException
import com.wristai.llm.ToolResult
import com.wristai.llm.TurnItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TurnTasksTest {
    @Test fun cancelBeforeFirstDispatchReleasesBusy() = runTest {
        val events = mutableListOf<Boolean>()
        val tasks = TurnTasks(this, { events.add(it) }, {}, {}, StandardTestDispatcher(testScheduler))
        tasks.start { fail("已取消的任务不应执行") }
        tasks.start { fail("busy 时不应再启动任务") }
        tasks.stop()
        runCurrent()
        assertEquals(listOf(true, false), events)
    }

    @Test fun watchdogReleasesOnlyItsOwnTurn() = runTest {
        val stalled = CompletableDeferred<Unit>()
        var busy = false
        var cleared = 0
        val tasks = TurnTasks(this, { busy = it }, {}, { cleared++ }, StandardTestDispatcher(testScheduler))
        var old = 0L
        tasks.start { id ->
            old = id
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { stalled.await() }
            }
        }
        runCurrent()
        tasks.stop()
        runCurrent()
        assertFalse(tasks.publish(old) { fail() })
        advanceTimeBy(3000)
        assertTrue(busy)
        runCurrent()
        assertFalse(busy)
        var current = 0L
        tasks.start { current = it; awaitCancellation() }
        runCurrent()
        stalled.complete(Unit)
        runCurrent()
        assertTrue(busy)
        assertEquals(1, cleared)
        assertFalse(tasks.publish(old) { fail() })
        assertTrue(tasks.publish(current) {})
        tasks.stop()
        runCurrent()
        assertFalse(busy)
        assertEquals(2, cleared)
    }

    @Test fun resultPageRewriteRequiresActualClientSearchAccess() {
        assertFalse(searchAccess(SearchMode.OFF, true, true).client)
        assertFalse(searchAccess(SearchMode.NATIVE, false, true).client)
        assertFalse(searchAccess(SearchMode.AUTO, true, true).client)
        assertTrue(searchAccess(SearchMode.AUTO, false, true).client)
        assertTrue(searchAccess(SearchMode.CLIENT, true, true).client)
        assertFalse(searchAccess(SearchMode.CLIENT, true, false).client)
        assertFalse(searchAccess(SearchMode.CLIENT, true, true).native)
    }

    @Test fun pauseAndToolUseShareOneLimit() {
        val rounds = ToolRounds(2)
        assertTrue(rounds.continueTurn(false, "pause_turn"))
        assertFalse(rounds.finalRequest)
        assertTrue(rounds.continueTurn(true, "tool_use"))
        assertTrue(rounds.finalRequest)
        assertThrows(LlmException::class.java) { rounds.continueTurn(false, "pause_turn") }
        assertThrows(LlmException::class.java) { rounds.continueTurn(true, "tool_calls") }
        assertFalse(rounds.continueTurn(false, "end_turn"))
    }

    @Test fun compressionKeepsBothSidesOfExchange() {
        val messages = List(14) { i ->
            MessageEntity(id = i + 1L, sessionId = 1, role = if (i % 2 == 0) "user" else "assistant", content = "m$i")
        }
        assertEquals(2, compressionEnd(messages.take(13), 10))
        assertEquals(4, compressionEnd(messages, 10))
        assertEquals(0, compressionEnd(messages.take(11), 10))
        assertEquals(0, compressionEnd(emptyList(), 10))
        // 搜索结果很大时，留下的几条也要压到一半以下，不然下一轮又要压缩
        val big = messages.take(9)
        assertEquals(0, compressionEnd(big, 10))
        val cut = compressionEnd(big, 10, room = 30) { 10 }
        assertEquals("user", big[cut].role)
        assertTrue(big.size - cut <= 3)
        // 至少留最近一问一答
        assertTrue(compressionEnd(big, 10, room = 1) { 10 } <= big.size - 2)
        // 后面跟着没得到回答的提问时，最近一次完整的问答还是要留下
        val unanswered = messages.take(4) + List(3) { MessageEntity(id = 20L + it, sessionId = 1, role = "user", content = "再问") }
        assertEquals(2, compressionEnd(unanswered, 2, room = 1) { 10 })
        for (n in 1..14) {
            val cut = compressionEnd(messages.take(n), 4)
            assertEquals("user", messages[cut].role)
            assertTrue(n - cut >= minOf(4, n))
        }
    }

    /** 最后一轮不去掉工具定义（那会让整段缓存作废），只在最后一个结果后面附提示 */
    @Test fun finalRoundNoteGoesAfterLastResult() {
        val turn = mutableListOf<TurnItem>(TurnItem.ToolResults(listOf(ToolResult("a", "t", "一"), ToolResult("b", "t", "二"))))
        assertTrue(noteFinalRound(turn))
        assertEquals(listOf("一", "二\n\n" + Prompts.FINAL_ROUND), (turn.single() as TurnItem.ToolResults).results.map { it.content })
        // Kimi 内置搜索的参数要原样传回去
        val kimi = mutableListOf<TurnItem>(TurnItem.ToolResults(listOf(ToolResult("a", "t", "一"), ToolResult("b", "\$web_search", "{}"))))
        assertFalse(noteFinalRound(kimi))
        assertEquals("{}", (kimi.single() as TurnItem.ToolResults).results.last().content)
        assertFalse(noteFinalRound(mutableListOf()))
        assertFalse(noteFinalRound(mutableListOf(TurnItem.Assistant(kotlinx.serialization.json.JsonArray(emptyList())))))
    }
}
