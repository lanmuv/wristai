package com.wristai.llm

import com.wristai.data.settings.Effort
import com.wristai.data.settings.Presets
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 真实请求 DeepSeek（Anthropic 兼容端点 + 服务器搜索）。
 * 只在设置了环境变量 DEEPSEEK_API_KEY 时运行，平时自动跳过。
 */
class LiveDeepSeekTest {
    private val key = System.getenv("DEEPSEEK_API_KEY").orEmpty()

    @Test
    fun serverSearchReturnsSources() {
        assumeTrue(key.isNotBlank())
        val p = Presets.providerTemplates().first { it.id == "deepseek" }.copy(apiKey = key)
        val events = runBlocking {
            LlmClient.stream(
                LlmRequest(p, "deepseek-flash", "简短回答", listOf(HistMsg("user", "今天的国际新闻头条是什么？")), nativeSearch = true, effort = Effort.LOW),
            ).toList()
        }
        events.filter { it !is LlmEvent.Text && it !is LlmEvent.Reasoning }.forEach { println(it) }
        println(events.filterIsInstance<LlmEvent.Text>().joinToString("") { it.text })
        // 新版 deepseek_web_search 产生 ServerStep（搜索 / 打开网页），旧版 web_search 产生 SearchStarted
        assertTrue(events.any { it is LlmEvent.SearchStarted || (it is LlmEvent.ServerStep && it.kind == "search") })
        assertTrue(events.filterIsInstance<LlmEvent.Text>().isNotEmpty())
    }

    private fun collect(req: LlmRequest): List<LlmEvent> = runBlocking { LlmClient.stream(req).toList() }
    private fun text(ev: List<LlmEvent>) = ev.filterIsInstance<LlmEvent.Text>().joinToString("") { it.text }

    /** v4-pro 不支持 deepseek_web_search，必须自动走旧版 web_search，且能真的搜到 */
    @Test
    fun v4ProNativeSearchUsesLegacyTool() {
        assumeTrue(key.isNotBlank())
        val p = Presets.providerTemplates().first { it.id == "deepseek" }.copy(apiKey = key)
        listOf(Effort.HIGH, Effort.OFF).forEach { effort ->
            val ev = collect(LlmRequest(p, "deepseek-v4-pro", "简短回答", listOf(HistMsg("user", "英伟达最近一个交易日收盘价是多少？")), nativeSearch = true, effort = effort))
            println("v4-pro $effort: " + text(ev).take(200))
            assertTrue(ev.any { it is LlmEvent.SearchStarted || it is LlmEvent.Sources })
            assertTrue(text(ev).isNotBlank())
        }
    }

    /** 上一轮的旧版搜索结果块原样放进历史，DeepSeek 接受且第二轮能用 */
    @Test
    fun legacySearchReplayIsAcceptedNextTurn() {
        assumeTrue(key.isNotBlank())
        val p = Presets.providerTemplates().first { it.id == "deepseek" }.copy(apiKey = key)
        val q = HistMsg("user", "搜索一下英伟达最近一个交易日的收盘价，只回答数字")
        val first = collect(LlmRequest(p, "deepseek-v4-pro", "", listOf(q), nativeSearch = true, effort = Effort.OFF))
        val done = first.filterIsInstance<LlmEvent.Completed>().single()
        println("replay blocks: ${done.replay?.size}")
        val answer = text(first)
        val second = collect(
            LlmRequest(
                p, "deepseek-v4-pro", "",
                listOf(q, HistMsg("assistant", answer, replay = done.replay, replayText = answer), HistMsg("user", "刚才搜索结果里第一条的网站标题是什么？不要再搜索")),
                effort = Effort.OFF,
            ),
        )
        println("turn2: " + text(second).take(300))
        assertTrue(text(second).isNotBlank())
    }
}
