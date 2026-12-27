package com.wristai.llm

import com.wristai.data.settings.Effort
import com.wristai.data.settings.Protocol
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.Vendor
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/** 用 MockWebServer 回放各协议的 SSE 流，验证解析出的事件与回传内容 */
class StreamParsingTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    private fun provider(vendor: Vendor, protocol: Protocol, path: String = "") =
        ProviderConfig("t", "test", vendor, protocol, server.url(path).toString(), apiKey = "k")

    private fun sse(vararg events: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(events.joinToString("") { "$it\n\n" })

    private fun run(req: LlmRequest): List<LlmEvent> = runBlocking { LlmClient.stream(req).toList() }

    /** 2026-12 实测的一条带搜索的追问：输入是两遍之和 47927，真正的上下文是 27936，以前的对话命中 19840 / 19991 */
    @Test
    fun serverSearchContextIsNotTheSumOfPasses() {
        server.enqueue(
            sse(
                """data: {"type":"message_start","message":{"usage":{"input_tokens":151,"cache_read_input_tokens":19840}}}""",
                """data: {"type":"content_block_start","index":5,"content_block":{"type":"server_tool_use","id":"s5","name":"web_search","input":{"query":"q"}}}""",
                """data: {"type":"content_block_stop","index":5}""",
                """data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"好"}}""",
                """data: {"type":"content_block_stop","index":0}""",
                """data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"input_tokens":7863,"cache_read_input_tokens":40064,"output_tokens":659}}""",
                """data: {"type":"message_stop"}""",
            ),
        )
        val u = run(LlmRequest(provider(Vendor.DEEPSEEK, Protocol.ANTHROPIC), "m", "", listOf(HistMsg("user", "hi"))))
            .filterIsInstance<LlmEvent.Usage>().last()
        assertEquals(LlmEvent.Usage(47927, 659, 40064, context = 27936, head = 19991, headCached = 19840), u)
    }

    private fun usageOf(vararg events: String): List<LlmEvent.Usage> {
        server.enqueue(sse(*events))
        val seen = mutableListOf<LlmEvent>()
        runCatching {
            runBlocking { LlmClient.stream(LlmRequest(provider(Vendor.DEEPSEEK, Protocol.ANTHROPIC), "m", "", listOf(HistMsg("user", "hi")))).collect { seen += it } }
        }
        return seen.filterIsInstance<LlmEvent.Usage>()
    }

    /** 开头没报用量：第一遍的命中率不知道，不能拿累计值冒充；分开报的字段要合起来算 */
    @Test
    fun usageWithMissingOrSplitFields() {
        val search = """data: {"type":"content_block_start","index":0,"content_block":{"type":"server_tool_use","id":"s","name":"web_search","input":{"query":"q"}}}"""
        val stop = """data: {"type":"message_stop"}"""
        val noStart = usageOf(
            """data: {"type":"message_start","message":{}}""", search,
            """data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"input_tokens":7863,"cache_read_input_tokens":40064,"output_tokens":659}}""", stop,
        ).last()
        assertEquals(LlmEvent.Usage(47927, 659, 40064, head = 0, headCached = 0), noStart)
        val split = usageOf(
            """data: {"type":"message_start","message":{"usage":{"input_tokens":100}}}""",
            """data: {"type":"message_delta","delta":{},"usage":{"cache_read_input_tokens":20}}""",
            """data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"input_tokens":0,"output_tokens":7}}""", stop,
        ).last()
        assertEquals(LlmEvent.Usage(120, 7, 20), split)
    }

    /** 正文写到一半断开：输入已经计费，要记下来 */
    @Test
    fun brokenStreamStillReportsInput() {
        val u = usageOf(
            """data: {"type":"message_start","message":{"usage":{"input_tokens":100,"cache_read_input_tokens":900}}}""",
            """data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"好"}}""",
        )
        assertEquals(LlmEvent.Usage(1000, 0, 900), u.single())
    }

    /** 达到长度上限会抛异常，但用量要先交出来 */
    @Test
    fun truncatedAnswerStillReportsUsage() {
        server.enqueue(
            sse(
                """data: {"type":"message_start","message":{"usage":{"input_tokens":100}}}""",
                """data: {"type":"message_delta","delta":{"stop_reason":"max_tokens"},"usage":{"input_tokens":100,"output_tokens":9}}""",
                """data: {"type":"message_stop"}""",
            ),
        )
        val seen = mutableListOf<LlmEvent>()
        val error = runCatching {
            runBlocking { LlmClient.stream(LlmRequest(provider(Vendor.DEEPSEEK, Protocol.ANTHROPIC), "m", "", listOf(HistMsg("user", "hi")))).collect { seen += it } }
        }.exceptionOrNull()
        assertTrue((error as LlmException).truncated)
        assertEquals(LlmEvent.Usage(100, 9), seen.filterIsInstance<LlmEvent.Usage>().last())
    }

    /** 服务端搜索后，最终 message_delta 的累计用量（含搜索结果、缓存命中）大于 message_start 时以它为准 */
    @Test
    fun anthropicUsageTakesFinalCumulativeDelta() {
        server.enqueue(
            sse(
                """data: {"type":"message_start","message":{"usage":{"input_tokens":50,"output_tokens":1}}}""",
                """data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                """data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"好"}}""",
                """data: {"type":"content_block_stop","index":0}""",
                """data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"input_tokens":3000,"cache_read_input_tokens":2000,"output_tokens":80}}""",
                """data: {"type":"message_stop"}""",
            ),
        )
        val events = run(LlmRequest(provider(Vendor.DEEPSEEK, Protocol.ANTHROPIC), "m", "", listOf(HistMsg("user", "hi"))))
        // 没有联网调用就只有一遍，以最后报的为准
        assertEquals(LlmEvent.Usage(5000, 80, 2000), events.filterIsInstance<LlmEvent.Usage>().last())
    }

    @Test
    fun anthropicDeepSeekWithSearchThinkingAndTool() {
        server.enqueue(
            sse(
                """event: message_start
data: {"type":"message_start","message":{"usage":{"input_tokens":120}}}""",
                """data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}""",
                """data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"想一想"}}""",
                """data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"SIG"}}""",
                """data: {"type":"content_block_stop","index":0}""",
                """data: {"type":"content_block_start","index":1,"content_block":{"type":"server_tool_use","id":"srv1","name":"web_search"}}""",
                """data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"query\":\"杭州"}}""",
                """data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"天气\"}"}}""",
                """data: {"type":"content_block_stop","index":1}""",
                """data: {"type":"content_block_start","index":2,"content_block":{"type":"web_search_tool_result","tool_use_id":"srv1","content":[{"type":"web_search_result","url":"https://a.com/x","title":"A"}]}}""",
                """data: {"type":"content_block_stop","index":2}""",
                """data: {"type":"content_block_start","index":3,"content_block":{"type":"text","text":""}}""",
                """data: {"type":"content_block_delta","index":3,"delta":{"type":"text_delta","text":"晴，"}}""",
                """data: {"type":"content_block_delta","index":3,"delta":{"type":"text_delta","text":"25度"}}""",
                """data: {"type":"content_block_stop","index":3}""",
                """data: {"type":"content_block_start","index":4,"content_block":{"type":"tool_use","id":"tu1","name":"run_js","input":{}}}""",
                """data: {"type":"content_block_delta","index":4,"delta":{"type":"input_json_delta","partial_json":"{\"code\":"}}""",
                """data: {"type":"content_block_delta","index":4,"delta":{"type":"input_json_delta","partial_json":"\"1+1\"}"}}""",
                """data: {"type":"content_block_stop","index":4}""",
                """data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":42}}""",
                """data: {"type":"message_stop"}""",
            ),
        )
        val p = provider(Vendor.DEEPSEEK, Protocol.ANTHROPIC, "/anthropic")
        val events = run(LlmRequest(p, "deepseek-flash", "sys", listOf(HistMsg("user", "天气")), nativeSearch = true, effort = Effort.LOW))

        val text = events.filterIsInstance<LlmEvent.Text>().joinToString("") { it.text }
        assertEquals("晴，25度", text)
        assertEquals("想一想", events.filterIsInstance<LlmEvent.Reasoning>().joinToString("") { it.text })
        assertEquals("杭州天气", events.filterIsInstance<LlmEvent.SearchQuery>().single().query)
        assertEquals("https://a.com/x", events.filterIsInstance<LlmEvent.Sources>().single().sources.single().url)
        val call = events.filterIsInstance<LlmEvent.ToolCall>().single()
        assertEquals("tu1", call.id)
        assertEquals("""{"code":"1+1"}""", call.args)
        assertEquals(LlmEvent.Usage(120, 42), events.filterIsInstance<LlmEvent.Usage>().last())

        val done = events.last() as LlmEvent.Completed
        assertEquals("tool_use", done.stopReason)
        val blocks = (done.raw as JsonArray).map { (it as JsonObject).str("type") }
        // 全部原样回传：少了搜索块，模型下一次请求就看不到结果，缓存也断了；thinking 必须带签名
        assertEquals(listOf("thinking", "server_tool_use", "web_search_tool_result", "text", "tool_use"), blocks)
        assertEquals("杭州天气", (done.raw[1] as JsonObject).obj("input")!!.str("query"))
        assertEquals("SIG", (done.raw[0] as JsonObject).str("signature"))

        // 请求体：DeepSeek 原生搜索 + 思考预算
        val recorded = server.takeRequest()
        assertEquals("/anthropic/v1/messages", recorded.path)
        assertEquals("k", recorded.getHeader("x-api-key"))
        val body = parseObj(recorded.body.readUtf8())!!
        val tools = body.arr("tools")!!.objects()
        // 开思考：用 DeepSeek 新联网工具
        assertTrue(tools.any { it.str("type") == "deepseek_web_search" })
        assertTrue(tools.any { it.str("type") == "deepseek_read_url" })
        assertTrue(tools.none { it.str("type") == "web_search_20250305" })
        assertEquals("enabled", body.obj("thinking")!!.str("type"))
        assertEquals("low", body.obj("output_config")!!.str("effort"))
    }

    /** DeepSeek 深度搜索（按 2026-11 实测流的结构）：调用块一次给全，结果块带 kind，回传时原样带上 */
    @Test
    fun anthropicDeepSeekWebToolsDeepSearch() {
        server.enqueue(
            sse(
                """data: {"type":"message_start","message":{"usage":{"input_tokens":900}}}""",
                """data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
                """data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"先搜"}}""",
                """data: {"type":"content_block_stop","index":0}""",
                """data: {"type":"content_block_start","index":1,"content_block":{"type":"server_tool_use","id":"s1","name":"deepseek_web_search","input":{"action":"search","queries":["杭州 天气","杭州 天气预报"]},"caller":{"type":"direct"},"kind":"deep_search"}}""",
                """data: {"type":"content_block_stop","index":1}""",
                """data: {"type":"content_block_start","index":2,"content_block":{"type":"web_search_tool_result","tool_use_id":"s1","content":[{"type":"web_search_result","title":"杭州天气预报","url":"https://t.com/hz","encrypted_content":"x","snippet":"晴"}],"kind":"deep_search"}}""",
                """data: {"type":"content_block_stop","index":2}""",
                """data: {"type":"content_block_start","index":3,"content_block":{"type":"server_tool_use","id":"s2","name":"deepseek_web_search","input":{"action":"open_page","url":"https://www.sina.cn/a"},"caller":{"type":"direct"},"kind":"deep_search"}}""",
                """data: {"type":"content_block_stop","index":3}""",
                """data: {"type":"content_block_start","index":4,"content_block":{"type":"web_fetch_tool_result","tool_use_id":"s2","content":{"type":"web_fetch_result","url":"https://www.sina.cn/a","content":{"type":"document","source":{"type":"text","media_type":"text/plain","data":""},"title":"今日杭州"},"published_at":null},"kind":"deep_search"}}""",
                """data: {"type":"content_block_stop","index":4}""",
                """data: {"type":"content_block_start","index":5,"content_block":{"type":"server_tool_use","id":"s3","name":"deepseek_web_search","input":{"action":"open_page","url":"https://bad.com/x"},"caller":{"type":"direct"},"kind":"deep_search"}}""",
                """data: {"type":"content_block_stop","index":5}""",
                """data: {"type":"content_block_start","index":6,"content_block":{"type":"web_fetch_tool_result","tool_use_id":"s3","content":{"type":"web_fetch_tool_result_error","error_code":"unavailable"},"kind":"deep_search"}}""",
                """data: {"type":"content_block_stop","index":6}""",
                """data: {"type":"content_block_start","index":7,"content_block":{"type":"text","text":""}}""",
                """data: {"type":"content_block_delta","index":7,"delta":{"type":"text_delta","text":"晴"}}""",
                """data: {"type":"content_block_delta","index":7,"delta":{"type":"citations_delta","citation":{"type":"web_search_result_location","url":"https://t.com/hz","title":"杭州天气预报","encrypted_index":"","cited_text":"今天杭州晴，最高 18 度"}}}""",
                """data: {"type":"content_block_stop","index":7}""",
                """data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"input_tokens":6272,"cache_read_input_tokens":3840,"output_tokens":522}}""",
                """data: {"type":"message_stop"}""",
            ),
        )
        val p = provider(Vendor.DEEPSEEK, Protocol.ANTHROPIC, "/anthropic")
        val events = run(LlmRequest(p, "deepseek-flash", "sys", listOf(HistMsg("user", "天气")), nativeSearch = true, effort = Effort.LOW))

        val steps = events.filterIsInstance<LlmEvent.ServerStep>()
        assertEquals(listOf("搜索：杭州 天气、杭州 天气预报", "打开 sina.cn", "打开 bad.com"), steps.map { it.title })
        assertEquals(listOf("search", "web", "web"), steps.map { it.kind })
        val done = events.filterIsInstance<LlmEvent.ServerStepDone>().associateBy { it.id }
        assertEquals("1 条", done.getValue("s1").detail)
        assertEquals("完成", done.getValue("s2").detail)
        assertTrue(done.getValue("s3").isError)
        // 旧事件不再出现
        assertTrue(events.none { it is LlmEvent.SearchStarted || it is LlmEvent.SearchQuery })
        val srcs = events.filterIsInstance<LlmEvent.Sources>().flatMap { it.sources }
        assertEquals(listOf("https://t.com/hz", "https://www.sina.cn/a", "https://t.com/hz"), srcs.map { it.url })
        // 明文摘要和引用片段要留下来，后续对话回传给模型
        assertEquals("晴", srcs[0].snippet)
        assertEquals("今天杭州晴，最高 18 度", srcs[2].cited)
        assertEquals("[1] 杭州天气预报\nhttps://t.com/hz\n晴", done.getValue("s1").result)
        assertEquals("今日杭州\nhttps://www.sina.cn/a", done.getValue("s2").result)
        assertEquals(LlmEvent.Usage(10112, 522, 3840, context = 6272, head = 900, headCached = 0), events.filterIsInstance<LlmEvent.Usage>().last())

        // 回传：DeepSeek 新联网块原样带上
        val raw = (events.last() as LlmEvent.Completed).raw as JsonArray
        val types = raw.map { (it as JsonObject).str("type") }
        assertEquals(
            listOf(
                "thinking", "server_tool_use", "web_search_tool_result", "server_tool_use", "web_fetch_tool_result",
                "server_tool_use", "web_fetch_tool_result", "text",
            ),
            types,
        )
        assertEquals("deep_search", (raw[1] as JsonObject).str("kind"))
    }

    /** 关思考又带客户端工具：DeepSeek 不允许新联网工具，退回 web_search_20250305 */
    @Test
    fun anthropicDeepSeekFallsBackToLegacySearchWhenThinkingOffWithClientTools() {
        server.enqueue(sse("""data: {"type":"message_stop"}"""))
        server.enqueue(sse("""data: {"type":"message_stop"}"""))
        val p = provider(Vendor.DEEPSEEK, Protocol.ANTHROPIC, "/anthropic")
        val tool = ToolSpec("get_time", "时间", kotlinx.serialization.json.buildJsonObject { })
        run(LlmRequest(p, "deepseek-flash", "", listOf(HistMsg("user", "q")), tools = listOf(tool), nativeSearch = true, effort = Effort.OFF))
        val legacy = parseObj(server.takeRequest().body.readUtf8())!!.arr("tools")!!.objects().mapNotNull { it.str("type") }
        assertEquals(listOf("web_search_20250305"), legacy)
        // 关思考但没有客户端工具：可以用新工具
        run(LlmRequest(p, "deepseek-flash", "", listOf(HistMsg("user", "q")), nativeSearch = true, effort = Effort.OFF))
        val fresh = parseObj(server.takeRequest().body.readUtf8())!!.arr("tools")!!.objects().mapNotNull { it.str("type") }
        assertEquals(listOf("deepseek_web_search", "deepseek_read_url"), fresh)
    }

    @Test
    fun openAiChatDeepSeekReasoningAndToolCalls() {
        server.enqueue(
            sse(
                """data: {"choices":[{"delta":{"reasoning_content":"先算"}}]}""",
                """data: {"choices":[{"delta":{"content":"好的"}}]}""",
                """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_js","arguments":"{\"co"}}]}}]}""",
                """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"de\":\"2*3\"}"}}]}}]}""",
                """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
                """data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}""",
                "data: [DONE]",
            ),
        )
        val p = provider(Vendor.DEEPSEEK, Protocol.OPENAI_CHAT)
        val tool = ToolSpec("run_js", "js", JsonObject(emptyMap()))
        val events = run(
            LlmRequest(
                p, "deepseek-flash", "sys",
                listOf(HistMsg("user", "q"), HistMsg("assistant", "a", reasoning = "旧思考"), HistMsg("user", "q2")),
                tools = listOf(tool), effort = Effort.OFF,
            ),
        )
        val call = events.filterIsInstance<LlmEvent.ToolCall>().single()
        assertEquals("""{"code":"2*3"}""", call.args)
        val done = events.last() as LlmEvent.Completed
        val raw = done.raw as JsonObject
        assertEquals("先算", raw.str("reasoning_content"))
        assertEquals("c1", raw.arr("tool_calls")!!.objects().single().str("id"))
        assertEquals(LlmEvent.Usage(10, 5), events.filterIsInstance<LlmEvent.Usage>().last())

        val body = parseObj(server.takeRequest().body.readUtf8())!!
        assertEquals("disabled", body.obj("thinking")!!.str("type"))
        // 带工具时历史 assistant 必须回传 reasoning_content
        val hist = body.arr("messages")!!.objects().first { it.str("role") == "assistant" }
        assertEquals("旧思考", hist.str("reasoning_content"))
    }

    @Test
    fun responsesFunctionCallAndCitations() {
        server.enqueue(
            sse(
                """event: response.output_item.added
data: {"type":"response.output_item.added","item":{"type":"web_search_call"}}""",
                """data: {"type":"response.output_item.done","item":{"type":"web_search_call","action":{"query":"news"}}}""",
                """data: {"type":"response.output_text.delta","delta":"Hi"}""",
                """data: {"type":"response.output_item.done","item":{"type":"message","content":[{"type":"output_text","text":"Hi","annotations":[{"type":"url_citation","url":"https://n.com","title":"N"}]}]}}""",
                """data: {"type":"response.output_item.done","item":{"type":"function_call","id":"fc_1","call_id":"call_9","name":"get_current_time","arguments":"{}"}}""",
                """data: {"type":"response.completed","response":{"usage":{"input_tokens":7,"output_tokens":3}}}""",
            ),
        )
        val p = provider(Vendor.OPENAI, Protocol.OPENAI_RESPONSES)
        val events = run(LlmRequest(p, "gpt-5-mini", "sys", listOf(HistMsg("user", "q")), nativeSearch = true))
        assertEquals("news", events.filterIsInstance<LlmEvent.SearchQuery>().single().query)
        assertEquals("https://n.com", events.filterIsInstance<LlmEvent.Sources>().single().sources.single().url)
        assertEquals("call_9", events.filterIsInstance<LlmEvent.ToolCall>().single().id)
        val raw = (events.last() as LlmEvent.Completed).raw.jsonArray
        assertEquals(2, raw.size)
        assertTrue(raw.none { it.jsonObject.containsKey("id") })
        val body = parseObj(server.takeRequest().body.readUtf8())!!
        assertTrue(body.arr("tools")!!.objects().any { it.str("type") == "web_search" })
    }

    @Test
    fun geminiThoughtsFunctionCallSignature() {
        server.enqueue(
            sse(
                """data: {"candidates":[{"content":{"parts":[{"text":"思考中","thought":true}]}}]}""",
                """data: {"candidates":[{"content":{"parts":[{"text":"答"}]}}]}""",
                """data: {"candidates":[{"content":{"parts":[{"functionCall":{"name":"get_weather","args":{"city":"杭州"}},"thoughtSignature":"ts"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":4}}""",
            ),
        )
        val p = provider(Vendor.GEMINI, Protocol.GEMINI)
        val events = run(LlmRequest(p, "gemini-2.5-flash", "sys", listOf(HistMsg("user", "q"))))
        assertEquals("思考中", events.filterIsInstance<LlmEvent.Reasoning>().single().text)
        val call = events.filterIsInstance<LlmEvent.ToolCall>().single()
        assertEquals("get_weather", call.name)
        assertTrue(call.args.contains("杭州"))
        val raw = (events.last() as LlmEvent.Completed).raw.jsonObject
        val parts = raw.arr("parts")!!.objects()
        assertEquals("答", parts[0].str("text"))
        assertEquals("ts", parts[1].str("thoughtSignature"))
    }

    @Test
    fun httpErrorIsReadable() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"Invalid API key"}}"""))
        val p = provider(Vendor.DEEPSEEK, Protocol.OPENAI_CHAT)
        val e = runCatching { run(LlmRequest(p, "m", "", listOf(HistMsg("user", "q")))) }.exceptionOrNull()
        assertTrue(e is LlmException)
        assertTrue(e!!.message!!.contains("Invalid API key"))
        assertTrue(e.message!!.contains("401"))
    }

    private fun request(protocol: Protocol) = LlmRequest(
        provider(if (protocol == Protocol.ANTHROPIC) Vendor.DEEPSEEK else Vendor.OPENAI, protocol),
        "model", "", listOf(HistMsg("user", "q")),
    )

    @Test fun protocolTerminatorStopsReadingEvenWithTrailingData() {
        val endings = mapOf(
            Protocol.OPENAI_CHAT to "[DONE]",
            Protocol.ANTHROPIC to """{"type":"message_stop"}""",
            Protocol.OPENAI_RESPONSES to """{"type":"response.completed","response":{}}""",
            Protocol.GEMINI to """{"candidates":[{"finishReason":"STOP"}]}""",
        )
        for ((protocol, end) in endings) {
            server.enqueue(sse("data: $end", """data: {"type":"error","error":{"message":"must not parse"}}"""))
            assertTrue(run(request(protocol)).last() is LlmEvent.Completed)
        }
    }

    @Test fun prematureEofCannotCompleteOrExecuteTools() {
        val partial = mapOf(
            Protocol.OPENAI_CHAT to """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"run_js","arguments":"{"}}]}}]}""",
            Protocol.ANTHROPIC to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"a"}}""",
            Protocol.OPENAI_RESPONSES to """{"type":"response.output_text.delta","delta":"a"}""",
            Protocol.GEMINI to """{"candidates":[{"content":{"parts":[{"text":"a"}]}}]}""",
        )
        for ((protocol, event) in partial) {
            server.enqueue(sse("data: $event"))
            val failure = assertThrows(LlmException::class.java) { run(request(protocol)) }
            assertTrue(failure.message.orEmpty().contains("提前结束"))
        }
    }

    @Test fun truncatedStreamsAreRejectedByAuxiliaryCalls() {
        val cases = mapOf(
            Protocol.OPENAI_CHAT to sse(
                """data: {"choices":[{"delta":{"content":"partial"},"finish_reason":"length"}]}""",
                "data: [DONE]",
            ),
            Protocol.ANTHROPIC to sse(
                """data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"partial"}}""",
                """data: {"type":"message_delta","delta":{"stop_reason":"max_tokens"}}""",
                """data: {"type":"message_stop"}""",
            ),
            Protocol.OPENAI_RESPONSES to sse(
                """data: {"type":"response.output_text.delta","delta":"partial"}""",
                """data: {"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}}""",
            ),
            Protocol.GEMINI to sse(
                """data: {"candidates":[{"content":{"parts":[{"text":"partial"}]},"finishReason":"MAX_TOKENS"}]}""",
            ),
        )
        for ((protocol, response) in cases) {
            server.enqueue(response)
            val ex = assertThrows(LlmException::class.java) { runBlocking { LlmClient.complete(request(protocol)) } }
            assertTrue(ex.message.orEmpty().contains("截断"))
        }
    }

    @Test fun partialTextDeliveredBeforeTruncationAndNoToolExecuted() {
        server.enqueue(sse(
            """data: {"choices":[{"delta":{"content":"半段","tool_calls":[{"index":0,"function":{"name":"run_js","arguments":"{"}}]},"finish_reason":"length"}]}""",
            "data: [DONE]",
        ))
        val events = mutableListOf<LlmEvent>()
        val failure = assertThrows(LlmException::class.java) {
            runBlocking { LlmClient.stream(request(Protocol.OPENAI_CHAT)).toList(events) }
        }
        assertTrue(failure.truncated)
        assertEquals(listOf(LlmEvent.Text("半段")), events)
    }

    @Test fun explicitFinishWithoutDoneStillAcceptsUsageAtEof() {
        server.enqueue(sse(
            """data: {"choices":[{"delta":{"content":"OK"},"finish_reason":"stop"}]}""",
            """data: {"choices":[],"usage":{"prompt_tokens":4,"completion_tokens":1}}""",
        ))
        val events = run(request(Protocol.OPENAI_CHAT))
        assertTrue(events.contains(LlmEvent.Usage(4, 1)))
        assertTrue(events.last() is LlmEvent.Completed)
    }

    @Test fun pauseTurnPreservedForAgentAndRejectedForSummary() {
        repeat(2) {
            server.enqueue(sse(
                """data: {"type":"message_delta","delta":{"stop_reason":"pause_turn"}}""",
                """data: {"type":"message_stop"}""",
            ))
        }
        val req = request(Protocol.ANTHROPIC)
        assertEquals("pause_turn", (run(req).last() as LlmEvent.Completed).stopReason)
        assertThrows(LlmException::class.java) { runBlocking { LlmClient.complete(req) } }
    }

    @Test fun geminiNativeSearchAndFunctionAvailabilityAgree() {
        assertFalse(Caps.supportsFunctions(Protocol.GEMINI, "gemini-2.5-pro", true))
        assertTrue(Caps.supportsFunctions(Protocol.GEMINI, "gemini-2.5-pro", false))
        assertTrue(Caps.supportsFunctions(Protocol.GEMINI, "gemini-3-pro", true))
    }
}
