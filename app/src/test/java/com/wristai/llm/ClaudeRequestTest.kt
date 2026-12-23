package com.wristai.llm

import com.wristai.data.settings.Effort
import com.wristai.data.settings.Protocol
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.Vendor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeRequestTest {
    private val claude = ProviderConfig("c", "Claude", Vendor.ANTHROPIC, Protocol.ANTHROPIC, "https://api.anthropic.com", "k")
    private val tool = ToolSpec("run_js", "d", buildJsonObject {})
    private fun results(vararg ids: String) = TurnItem.ToolResults(ids.map { ToolResult(it, "run_js", "r-$it") })
    private val raw = TurnItem.Assistant(JsonArray(emptyList()))
    private fun req(note: String = "", turn: List<TurnItem> = listOf(raw, results("a"), raw, results("b", "c"))) = LlmRequest(
        claude, "claude-opus-5-6", "sys", listOf(HistMsg("user", "hi")), turn, listOf(tool), Effort.HIGH, finalNote = note,
    )
    private fun body(r: LlmRequest): JsonObject = Buffer().also { AnthropicAdapter.buildRequest(r).body!!.writeTo(it) }.readUtf8().let { parseObj(it)!! }

    @Test fun thinkingSummaryIsRequested() {
        assertEquals("summarized", body(req()).obj("thinking")!!.str("display"))
    }

    @Test fun onlyLastToolResultCarriesCacheBreakpoint() {
        val text = body(req()).toString()
        assertEquals(3, Regex("cache_control").findAll(text).count()) // 上限 4 个
        val last = body(req()).arr("messages")!!.objects().last().arr("content")!!.objects()
        assertNull(last[0]["cache_control"])
        assertTrue(last[1]["cache_control"] != null)
    }

    /** 最后一轮：system、tools、之前的消息必须和上一轮逐字相同，否则 Claude 拒收已签名的思考块 */
    @Test fun finalRoundKeepsPrefixAndForbidsTools() {
        val a = body(req())
        val b = body(req(note = "直接回答"))
        assertEquals(a["system"], b["system"])
        assertEquals(a["tools"], b["tools"])
        assertEquals(a.arr("messages")!!.dropLast(1), b.arr("messages")!!.dropLast(1))
        assertNull(a["tool_choice"])
        assertEquals("none", b.obj("tool_choice")!!.str("type"))
        val content = b.arr("messages")!!.objects().last().arr("content")!!.objects()
        assertEquals(listOf("tool_result", "tool_result", "text"), content.map { it.str("type") })
        assertEquals("直接回答", content.last().str("text"))
    }

    private fun event(json: String) = SseEvent(null, json)

    @Test fun citationsSurviveReplay() {
        val p = AnthropicAdapter.newParser(req())
        listOf(
            """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"答"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"citations_delta","citation":{"type":"web_search_result_location","url":"https://a.com","title":"A","encrypted_index":"E","cited_text":"c"}}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
            """{"type":"message_stop"}""",
        ).forEach { p.onEvent(event(it)) }
        val raw = (p.finish().last() as LlmEvent.Completed).raw as JsonArray
        assertEquals("E", raw.objects().single().arr("citations")!!.objects().single().str("encrypted_index"))
    }

    @Test fun overloadIsRetryableButBadRequestIsNot() {
        fun err(type: String) = assertThrows(LlmException::class.java) {
            AnthropicAdapter.newParser(req()).onEvent(event("""{"type":"error","error":{"type":"$type","message":"m"}}"""))
        }
        assertTrue(err("overloaded_error").retryable)
        assertFalse(err("invalid_request_error").retryable)
    }

    @Test fun blankFinishReasonIsIgnored() {
        val p = OpenAiChatAdapter.newParser(req())
        p.onEvent(event("""{"choices":[{"delta":{"content":"好"},"finish_reason":""}]}"""))
        p.onEvent(event("""{"choices":[{"delta":{},"finish_reason":"stop"}]}"""))
        p.onEvent(event("""{"choices":[{"delta":{},"finish_reason":""}]}"""))
        p.onEvent(event("[DONE]"))
        assertEquals("stop", (p.finish().last() as LlmEvent.Completed).stopReason)
    }
}
