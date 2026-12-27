package com.wristai.llm

import com.wristai.data.settings.Effort
import com.wristai.data.settings.Presets
import com.wristai.agent.Prompts
import com.wristai.agent.SearchSession
import com.wristai.agent.ToolRegistry
import com.wristai.agent.noteFinalRound
import com.wristai.data.db.MemoryEntity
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

    /** 和 App 一样把工具循环走完，返回可以原样回传的全部消息和最后一次的回答 */
    private fun answer(req: LlmRequest): Pair<kotlinx.serialization.json.JsonArray?, String> {
        val turn = mutableListOf<TurnItem>()
        while (true) {
            val ev = collect(req.copy(turn = turn.toList()))
            val calls = ev.filterIsInstance<LlmEvent.ToolCall>()
            println("round ${turn.size / 2 + 1}: ${ev.filterIsInstance<LlmEvent.Usage>().last()} calls=${calls.map { it.name }}")
            val raw = ev.filterIsInstance<LlmEvent.Completed>().single().raw
            if (calls.isEmpty()) return AnthropicAdapter.replayMessages(turn, raw, text(ev)) to text(ev)
            assertTrue("工具轮数过多", turn.size < 12)
            turn += TurnItem.Assistant(raw)
            turn += TurnItem.ToolResults(calls.map { ToolResult(it.id, it.name, "2026年12月23日 星期三 16:53，电量 80%") })
            Thread.sleep(4000)
        }
    }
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
        val answer = text(first)
        val replay = AnthropicAdapter.replayMessages(emptyList(), done.raw, answer)
        val second = collect(
            LlmRequest(
                p, "deepseek-v4-pro", "",
                listOf(q, HistMsg("assistant", answer, replay = replay), HistMsg("user", "刚才搜索结果里第一条的网站标题是什么？不要再搜索")),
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
        val sys = Prompts.system(s, "", tools, session.label(tools))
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
        val (replay, answer) = answer(LlmRequest(p, s.model, "", listOf(q), tools = tools, effort = s.effort, nativeSearch = true))
        assertTrue(replay != null)
        Thread.sleep(5000)
        val second = collect(
            LlmRequest(
                p, s.model, "",
                listOf(q, HistMsg("assistant", answer, replay = replay), HistMsg("user", "刚才搜索结果里第一条的网站标题是什么？不要再搜索")),
                tools = tools, effort = s.effort, nativeSearch = true,
            ),
        )
        val u = second.filterIsInstance<LlmEvent.Usage>().last()
        println("turn2 $u")
        // 上一轮搜到的全部内容都应当命中缓存
        assertTrue("追问只命中了 ${u.cached}/${u.input}", u.cached >= u.input * 8 / 10)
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
            val sys = Prompts.system(s, "", tools, "DeepSeek 联网搜索")
            return collect(LlmRequest(p, s.model, sys, history, tools = tools.map { it.spec() }, effort = s.effort, maxTokens = 64))
                .filterIsInstance<LlmEvent.Usage>().last()
        }
        val u1 = usage(listOf(q1))
        Thread.sleep(3000)
        val u2 = usage(listOf(q1, HistMsg("assistant", "等于 2。"), HistMsg("user", "那 2+2 呢？" + Prompts.sentAt(t0 + 90_000))))
        println("turn1 $u1  turn2 $u2")
        assertTrue("第二条只命中了 ${u2.cached}/${u2.input}", u2.cached >= u1.input * 8 / 10)
    }

    /** 同一轮里先搜索再调用客户端工具，之后追问：每次请求都应当命中前面全部内容 */
    @Test
    fun toolRoundsAndFollowUpStayCached() {
        assumeTrue(key.isNotBlank())
        val p = Presets.providerTemplates().first { it.id == "deepseek" }.copy(apiKey = key)
        val s = AppSettings(providers = listOf(p), providerId = p.id, model = "deepseek-flash", effort = Effort.HIGH)
        val tools = ToolRegistry.enabled(s, false)
        val sys = Prompts.system(s, "", tools, "DeepSeek 联网搜索")
        val specs = tools.map { it.spec() }
        val t0 = System.currentTimeMillis()
        val q = HistMsg("user", "先联网搜索今天的科技新闻，搜到以后再调用获取时间工具，最后简短总结" + Prompts.sentAt(t0))
        val (replay, _) = answer(LlmRequest(p, s.model, sys, listOf(q), tools = specs, effort = s.effort, nativeSearch = true, maxTokens = 4096))
        Thread.sleep(5000)
        val history = listOf(q, HistMsg("assistant", "x", replay = replay), HistMsg("user", "第一条再说详细点，不用搜索" + Prompts.sentAt(t0 + 60_000)))
        val ev = collect(LlmRequest(p, s.model, sys, history, tools = specs, effort = s.effort, nativeSearch = true, maxTokens = 4096))
        val u = ev.filterIsInstance<LlmEvent.Usage>().last()
        println("follow-up $u " + text(ev).take(150))
        assertTrue("追问只命中了 ${u.cached}/${u.input}", u.cached >= u.input * 8 / 10)
    }

    /** 工具轮数用完的那次请求：工具定义还在、只附一句提示，缓存要保住，模型也要直接作答 */
    @Test
    fun finalRoundKeepsCacheAndAnswers() {
        assumeTrue(key.isNotBlank())
        val p = Presets.providerTemplates().first { it.id == "deepseek" }.copy(apiKey = key)
        val s = AppSettings(providers = listOf(p), providerId = p.id, model = "deepseek-flash", effort = Effort.HIGH)
        val tools = ToolRegistry.enabled(s, false)
        val long = (1..400).joinToString("；") { "第${it}条背景资料，内容编号$it" }
        val q = HistMsg("user", "$long\n先看时间，再看天气（北京），再看电量，一个一个来" + Prompts.sentAt(System.currentTimeMillis()))
        val req = LlmRequest(p, s.model, Prompts.system(s, "", tools, "DeepSeek 联网搜索"), listOf(q), tools = tools.map { it.spec() }, effort = s.effort, nativeSearch = true)
        val first = collect(req)
        val calls = first.filterIsInstance<LlmEvent.ToolCall>()
        assertTrue(calls.isNotEmpty())
        val turn = mutableListOf<TurnItem>(
            TurnItem.Assistant(first.filterIsInstance<LlmEvent.Completed>().single().raw),
            TurnItem.ToolResults(calls.map { ToolResult(it.id, it.name, "2026年12月23日 星期三 16:53") }),
        )
        assertTrue(noteFinalRound(turn))
        Thread.sleep(5000)
        val last = collect(req.copy(turn = turn))
        val u = last.filterIsInstance<LlmEvent.Usage>().last()
        println("final $u " + text(last).take(100))
        assertTrue("只命中了 ${u.cached}/${u.input}", u.cached >= u.input * 8 / 10)
        assertTrue(last.none { it is LlmEvent.ToolCall } && text(last).isNotBlank())
    }

    /** 记忆和日期挪到用户消息里之后，模型照样要知道 */
    @Test
    fun memoryAndDateInUserMessageAreUsed() {
        assumeTrue(key.isNotBlank())
        val p = Presets.providerTemplates().first { it.id == "deepseek" }.copy(apiKey = key)
        val s = AppSettings(providers = listOf(p), providerId = p.id, model = "deepseek-flash", effort = Effort.OFF)
        val at = 1_797_900_000_000L
        val note = Prompts.memoryNotes(listOf(at), listOf(MemoryEntity(7, "用户叫小林，家里养了一只叫豆包的猫", 1)))[0]
        val ev = collect(LlmRequest(p, s.model, Prompts.system(s, "", emptyList(), null), listOf(HistMsg("user", note + "我叫什么？今天是几月几号？" + Prompts.sentAt(at))), effort = s.effort))
        println(text(ev))
        assertTrue(text(ev).contains("小林") && text(ev).contains("12"))
    }
}
