package com.wristai.ui.chat

import com.wristai.agent.LiveState
import com.wristai.agent.Step
import com.wristai.data.db.MessageEntity
import com.wristai.data.db.MessageFlags
import com.wristai.data.db.MsgStatus
import com.wristai.ui.common.glideStep
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRowsTest {
    private fun user(id: Long) = MessageEntity(id = id, sessionId = 1, role = "user", content = "问$id")
    private fun answer(id: Long, content: String = "一\n\n二", status: Int = MsgStatus.DONE) =
        MessageEntity(id = id, sessionId = 1, role = "assistant", content = content, status = status)

    private val rows = ChatRows { ids -> ids.map { MessageFlags(it, process = true, sources = it % 4 == 0L, page = false) } }

    private suspend fun ChatRows.pages(m: List<MessageEntity>, live: LiveState? = null) = flow(flowOf(m), MutableStateFlow(live), flowOf(true)).let { f ->
        var last: ChatPage? = null
        kotlinx.coroutines.withTimeoutOrNull(1500) { f.collect { last = it } }
        last!!
    }

    @Test fun answerIsSplitIntoRowsNewestFirst() = runBlocking {
        val page = rows.pages(listOf(user(1), answer(2), user(3), answer(4)))
        assertEquals(listOf("m4:f", "m4:r", "m4:b1", "m4:b0", "m4:p", "m3", "m2:f", "m2:b1", "m2:b0", "m2:p", "m1"), page.rows.map { it.key })
        assertEquals(listOf("m4:p", "m3", "m2:p", "m1"), page.rows.filter { it.first }.map { it.key })
    }

    @Test fun longSessionShowsRecentPartFirst() = runBlocking {
        val all = (1L..200).map { if (it % 2 == 1L) user(it) else answer(it) }
        val first = rows.flow(flowOf(all), MutableStateFlow(null), flowOf(true)).first()
        assertTrue(first.rows.size < 200)
        assertEquals("m200:f", first.rows.first().key)
        val full = rows.pages(all)
        assertEquals("m1", full.rows.last().key)
        assertEquals(full.rows.size, full.rows.map { it.key }.toSet().size)
    }

    @Test fun finishingDoesNotFlashOldContent() {
        val streaming = listOf(user(1), answer(2, content = "旧快照", status = MsgStatus.STREAMING))
        val live = LiveState(1, 2, content = "完整的回答", phase = "回答中…")
        val during = rows.build(streaming, live, true)
        // live 先撤掉，库里的状态还没到
        assertEquals(during, rows.build(streaming, null, true))
    }

    @Test fun onlyLastBlockChangesWhileStreaming() {
        val m = listOf(answer(2, status = MsgStatus.STREAMING))
        val a = rows.build(m, LiveState(1, 2, content = "第一段\n\n第二"), true)
        val b = rows.build(m, LiveState(1, 2, content = "第一段\n\n第二段"), true)
        assertEquals(a.last(), b.last())
        assertTrue(a.first() != b.first())
    }

    @Test fun phaseIsHiddenWhenTimelineShowsProgress() {
        val m = listOf(answer(2, content = "", status = MsgStatus.STREAMING))
        val running = LiveState(1, 2, steps = listOf(Step("tool", "t", "工具", "进行中…")), phase = "工具…")
        assertEquals(listOf("m2:p"), rows.build(m, running, true).map { it.key })
        assertEquals(listOf("m2:h", "m2:p"), rows.build(m, running.copy(phase = "正在停止…"), true).map { it.key })
        assertEquals("连接中…", (rows.build(m, LiveState(1, 2, phase = "连接中…"), true).single() as ChatRow.Phase).text)
    }

    @Test fun crownGlideReachesTheEnd() {
        var left = 300f
        var frames = 0
        while (left != 0f) { left -= glideStep(left); frames++ }
        assertTrue("$frames", frames in 5..14)
        assertEquals(2f, glideStep(2f))
    }
}
