package com.wristai.llm

import com.wristai.data.settings.Effort
import com.wristai.data.settings.Presets
import com.wristai.agent.Prompts
import com.wristai.agent.SearchSession
import com.wristai.agent.ToolRegistry
import com.wristai.data.settings.AppSettings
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

    /**
     * 回归：和 App 一样带上客户端工具、先让模型调用「获取时间」，同一条回答后续轮次必须还能联网。
     * 0.6.4 用 deepseek_web_search 时模型会说「工具列表里没有搜索工具」，只会用 fetch_url 硬抓。
     */
    @Test
    fun searchStillWorksAfterClientToolCall() {
        assumeTrue(key.isNotBlank())
        val p = Presets.providerTemplates().first { it.id == "deepseek" }.copy(apiKey = key)
        val s = AppSettings(providers = listOf(p), providerId = p.id, model = "deepseek-flash", effort = Effort.HIGH)
        val tools = ToolRegistry.enabled(s, false)
        val q = listOf(HistMsg("user", "先调用获取时间工具确认现在的准确时间，然后告诉我今天的科技新闻"))
        val session = SearchSession(s, p, q)
        val sys = Prompts.system(s, "", emptyList(), tools, session.label(tools))
        repeat(2) { attempt ->
            val turn = mutableListOf<TurnItem>()
            var searched = false
            for (round in 1..4) {
                val ev = collect(LlmRequest(p, s.model, sys, q, turn.toList(), tools.map { it.spec() }, s.effort, nativeSearch = true, maxTokens = 4096))
                searched = searched || ev.any { it is LlmEvent.SearchStarted || (it is LlmEvent.ServerStep && it.kind == "search") }
                val calls = ev.filterIsInstance<LlmEvent.ToolCall>()
                println("attempt $attempt round $round: calls=${calls.map { it.name }} searched=$searched")
                if (calls.isEmpty()) break
                turn += TurnItem.Assistant(ev.filterIsInstance<LlmEvent.Completed>().single().raw)
                turn += TurnItem.ToolResults(calls.map { ToolResult(it.id, it.name, "2026年12月14日 星期一 10:45") })
            }
            assertTrue("第 ${attempt + 1} 次没有联网", searched)
        }
    }

    /** 带客户端工具 + 思考开：上一轮的搜索块原样回传，下一轮接口接受且能正常回答 */
    @Test
    fun replayWithThinkingAndTools() {
        assumeTrue(key.isNotBlank())
        val p = Presets.providerTemplates().first { it.id == "deepseek" }.copy(apiKey = key)
        val s = AppSettings(providers = listOf(p), providerId = p.id, model = "deepseek-flash", effort = Effort.HIGH)
        val tools = ToolRegistry.enabled(s, false).map { it.spec() }
        val q = HistMsg("user", "搜索一下英伟达最近一个交易日的收盘价，简短回答")
        val first = collect(LlmRequest(p, s.model, "", listOf(q), tools = tools, effort = s.effort, nativeSearch = true))
        val done = first.filterIsInstance<LlmEvent.Completed>().single()
        val answer = text(first)
        println("replay blocks: ${done.replay?.size}; turn1: ${answer.take(120)}")
        assertTrue(done.replay != null)
        val second = collect(
            LlmRequest(
                p, s.model, "",
                listOf(q, HistMsg("assistant", answer, replay = done.replay, replayText = answer), HistMsg("user", "刚才搜索结果里第一条的网站标题是什么？不要再搜索")),
                tools = tools, effort = s.effort, nativeSearch = true,
            ),
        )
        println("turn2: " + text(second).take(200))
        assertTrue(text(second).isNotBlank())
    }

    /** 连续两条消息：第二条请求的前缀（系统提示词 + 历史）应当基本都命中缓存 */
    @Test
    fun consecutiveTurnsHitContextCache() {
        assumeTrue(key.isNotBlank())
        val p = Presets.providerTemplates().first { it.id == "deepseek" }.copy(apiKey = key)
        val s = AppSettings(providers = listOf(p), providerId = p.id, model = "deepseek-flash", effort = Effort.OFF)
        val tools = ToolRegistry.enabled(s, false)
        val long = "（资料）" + (1..400).joinToString("；") { "第${it}条背景资料，内容编号$it" }
        val t0 = 1_765_000_000_000L
        val q1 = HistMsg("user", long + "\n请用一句话回答：1+1 等于几？" + Prompts.sentAt(t0))
        fun usage(history: List<HistMsg>): LlmEvent.Usage {
            // 每次都重新生成系统提示词，和 App 一样；隔了几秒也必须一模一样
            val sys = Prompts.system(s, "", emptyList(), tools, "DeepSeek 联网搜索")
            return collect(LlmRequest(p, s.model, sys, history, tools = tools.map { it.spec() }, effort = s.effort, maxTokens = 64))
                .filterIsInstance<LlmEvent.Usage>().last()
        }
        val u1 = usage(listOf(q1))
        Thread.sleep(3000)
        val u2 = usage(listOf(q1, HistMsg("assistant", "等于 2。"), HistMsg("user", "那 2+2 呢？" + Prompts.sentAt(t0 + 90_000))))
        println("turn1 $u1  turn2 $u2")
        assertTrue("第二条只命中了 ${u2.cached}/${u2.input}", u2.cached >= u1.input * 8 / 10)
    }
}
