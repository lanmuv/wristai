package com.wristai.llm

import com.wristai.data.settings.Protocol
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.Vendor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReplayTest {
    private val ds = ProviderConfig("d", "DeepSeek", Vendor.DEEPSEEK, Protocol.ANTHROPIC, "https://api.deepseek.com/anthropic", "k")
    private fun arr(json: String) = Http.json.parseToJsonElement(json) as JsonArray
    private fun messages(r: LlmRequest): List<JsonObject> =
        Buffer().also { AnthropicAdapter.buildRequest(r).body!!.writeTo(it) }.readUtf8().let { parseObj(it)!! }.arr("messages")!!.objects()

    private val q = HistMsg("user", "问题")
    private val round1 = arr("""[{"type":"thinking","thinking":"想","signature":"S"},{"type":"server_tool_use","id":"s1","name":"web_search","input":{"query":"x"}},
        {"type":"web_search_tool_result","tool_use_id":"s1","content":[{"type":"web_search_result","url":"https://a.com","encrypted_content":"E"}]},{"type":"tool_use","id":"t1","name":"get_current_time","input":{}}]""")
    private val round2 = arr("""[{"type":"text","text":"答案"}]""")
    private val turn = listOf(TurnItem.Assistant(round1), TurnItem.ToolResults(listOf(ToolResult("t1", "get_current_time", "16:53"))))

    /** 追问的消息列表必须以上一轮最后一次请求的消息列表开头，一字不差，才能命中整段缓存 */
    @Test fun followUpStartsWithExactlyWhatWasSentBefore() {
        val before = messages(LlmRequest(ds, "m", "sys", listOf(q), turn))
        // 存库再读出来
        val stored = arr(AnthropicAdapter.replayMessages(turn, round2, "后备").toString())
        val after = messages(LlmRequest(ds, "m", "sys", listOf(q, HistMsg("assistant", "后备", replay = stored), HistMsg("user", "追问"))))
        assertEquals(before, after.take(before.size))
        assertEquals(listOf("user", "assistant", "user", "assistant", "user"), after.map { it.str("role") })
        assertEquals(round2, after[3]["content"])
    }

    @Test fun withoutReplayFallsBackToText() {
        assertEquals("后备", messages(LlmRequest(ds, "m", "", listOf(q, HistMsg("assistant", "后备"), q)))[1].str("content"))
    }

    /** 新联网工具的搜索结果跨轮会被服务端丢弃：只留带签名的读链接，其余用明文记录 */
    @Test fun newWebToolsKeepOnlySignedLinksPlusText() {
        val deep = arr("""[{"type":"server_tool_use","id":"a","name":"deepseek_web_search","input":{},"kind":"deep_search"},{"type":"web_search_tool_result","tool_use_id":"a","content":[],"kind":"deep_search"},{"type":"text","text":"答"}]""")
        assertNull(AnthropicAdapter.replayMessages(emptyList(), deep, "记录+答"))
        val link = arr("""[{"type":"server_tool_use","id":"b","name":"deepseek_read_url","input":{},"kind":"read_link"},{"type":"web_fetch_tool_result","tool_use_id":"b","signature":"S","content":{"type":"web_fetch_result","url":"https://a.com"},"kind":"read_link"},{"type":"text","text":"答"}]""")
        val m = AnthropicAdapter.replayMessages(emptyList(), link, "记录+答")!!.objects().single().arr("content")!!.objects()
        assertEquals(listOf("server_tool_use", "web_fetch_tool_result", "text"), m.map { it.str("type") })
        assertEquals("记录+答", m.last().str("text"))
    }
}
