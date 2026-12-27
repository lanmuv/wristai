package com.wristai.agent

import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.Effort
import com.wristai.data.settings.Presets
import com.wristai.data.settings.SearchEngine
import com.wristai.data.settings.SearchMode
import com.wristai.data.settings.SearchSettings
import com.wristai.llm.AnthropicAdapter
import com.wristai.llm.HistMsg
import com.wristai.llm.LlmEvent
import com.wristai.llm.LlmException
import com.wristai.llm.LlmRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchSessionTest {
    private val deepseek = Presets.providerTemplates().first { it.id == "deepseek" }.copy(id = "ds-test", apiKey = "k")
    private fun settings(model: String, mode: SearchMode = SearchMode.AUTO, tavily: Boolean = true) = AppSettings(
        providers = listOf(deepseek), providerId = deepseek.id, model = model, effort = Effort.HIGH,
        search = SearchSettings(mode = mode, engine = SearchEngine.TAVILY, keys = if (tavily) mapOf("TAVILY" to "t") else emptyMap()),
    )
    private val history = listOf(HistMsg("user", "英伟达昨天收盘价"))
    private val ok = LlmEvent.Completed(JsonNull, "end_turn")
    private val unsupported = LlmException(
        "HTTP 400：The server-side tool calls (deepseek_web_search, deepseek_read_url) and the title generation feature " +
            "are unavailable for model deepseek-x. Please use deepseek-flash instead.",
        httpCode = 400,
    )

    private fun run(session: SearchSession, s: AppSettings, send: (Int, LlmRequest) -> LlmEvent.Completed): Pair<List<LlmRequest>, List<String>> {
        val reqs = mutableListOf<LlmRequest>()
        val notes = mutableListOf<String>()
        runBlocking {
            session.request(
                make = { LlmRequest(deepseek, s.model, "", history, nativeSearch = session.native, effort = s.effort) },
                retry = { notes += it },
                send = { req -> reqs += req; send(reqs.size, req) },
            )
        }
        return reqs to notes
    }

    @Test fun unsupportedNewToolsFallBackToLegacySearchInSameTurn() {
        val s = settings("deepseek-x")
        val session = SearchSession(s, deepseek, history)
        val (reqs, notes) = run(session, s) { n, _ -> if (n == 1) throw unsupported else ok }
        assertEquals(2, reqs.size)
        assertTrue(AnthropicAdapter.useDeepSeekWebTools(reqs[0]))
        assertTrue(reqs[1].legacyWeb && reqs[1].nativeSearch)
        assertFalse(AnthropicAdapter.useDeepSeekWebTools(reqs[1]))
        assertEquals(1, notes.size)
        // 记住了：同一模型的下一轮直接用旧版搜索
        val (next, _) = run(SearchSession(s, deepseek, history), s) { _, _ -> ok }
        assertTrue(next.single().legacyWeb)
    }

    @Test fun v4ProNeverSendsNewWebTools() {
        val s = settings("deepseek-v4-pro")
        val (reqs, _) = run(SearchSession(s, deepseek, history), s) { _, _ -> ok }
        assertTrue(reqs.single().nativeSearch)
        assertFalse(AnthropicAdapter.useDeepSeekWebTools(reqs.single()))
    }

    @Test fun failedNativeSearchSwitchesToClientSearch() {
        val s = settings("deepseek-flash")
        val session = SearchSession(s, deepseek, history)
        val (reqs, notes) = run(session, s) { n, _ -> if (n == 1) ok.copy(searchFailed = true) else ok }
        assertEquals(2, reqs.size)
        assertFalse(reqs[1].nativeSearch)
        assertTrue(session.client)
        assertTrue(notes.single().contains("客户端搜索"))
    }

    @Test fun nativeOnlyModeAndAuthErrorsDoNotFailOver() {
        val native = settings("deepseek-flash", mode = SearchMode.NATIVE)
        val (reqs, _) = run(SearchSession(native, deepseek, history), native) { _, _ -> ok.copy(searchFailed = true) }
        assertEquals(1, reqs.size)
        val s = settings("deepseek-flash")
        assertThrows(LlmException::class.java) {
            run(SearchSession(s, deepseek, history), s) { _, _ -> throw LlmException("HTTP 401（API Key 无效或无权限）", httpCode = 401) }
        }
    }

    private val withReplay = listOf(HistMsg("assistant", "明文", replay = kotlinx.serialization.json.JsonArray(emptyList())))

    /** 模型名写错，换什么方式重发都没用 */
    @Test fun wrongModelIsNotRetried() {
        val s = settings("deepseek-flash")
        val session = SearchSession(s, deepseek, withReplay)
        var sent = 0
        assertThrows(LlmException::class.java) { run(session, s) { _, _ -> sent++; throw LlmException("HTTP 400：Model Not Exist", httpCode = 400) } }
        assertEquals(1, sent)
        assertFalse(session.replayRejected)
    }

    /** 去掉原始消息就好了，才说明它们坏了；换成客户端搜索才好的，存着的原始消息要留下 */
    @Test fun replayIsOnlyBlamedWhenDroppingItHelps() {
        val s = settings("deepseek-flash")
        val bad = LlmException("HTTP 400：invalid request", httpCode = 400)
        val fixed = SearchSession(s, deepseek, withReplay)
        run(fixed, s) { n, _ -> if (n == 1) throw bad else ok }
        assertTrue(fixed.replayRejected)
        val other = SearchSession(s, deepseek, withReplay)
        run(other, s) { n, _ -> if (n <= 2) throw bad else ok }
        assertTrue(other.failedOver)
        assertFalse(other.replayRejected)
        // 前一次请求已经确认坏了，后一次换成客户端搜索也不能忘掉
        run(fixed, s) { n, _ -> if (n == 1) ok.copy(searchFailed = true) else ok }
        assertTrue(fixed.failedOver)
        assertTrue(fixed.replayRejected)
    }
}
