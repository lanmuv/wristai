package com.wristai.llm

import com.wristai.data.settings.Effort
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.Vendor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Anthropic Messages 接口（Claude，以及 DeepSeek 的 Anthropic 兼容端点）。
 * 服务端联网：
 * - DeepSeek：deepseek_web_search（思考模式下是多步深度搜索，会自己打开网页）+ deepseek_read_url（读用户消息里的链接）。
 *   这两个和客户端工具同时用时必须开思考；关思考又带客户端工具时退回旧的 web_search_20250305。
 * - Claude：web_search_20250305。
 */
object AnthropicAdapter : ProtocolAdapter {

    override fun buildRequest(req: LlmRequest): Request {
        val p = req.provider
        val v = p.vendor
        val budgetStyle = v != Vendor.ANTHROPIC
        val thinkingOn = req.effort != Effort.DEFAULT && req.effort != Effort.OFF
        val budget = if (budgetStyle && thinkingOn) Caps.budget(req.effort) else 0
        val body = buildJsonObject {
            put("model", req.model)
            put("max_tokens", req.maxTokens + budget)
            put("stream", true)
            // Claude 的上下文缓存要显式打断点（DeepSeek 自动按前缀缓存，不需要）：
            // 系统提示词一个，历史末尾一个，最近一批工具结果一个（否则每多一轮工具，前面几轮的网页全文都按原价重算）
            val claudeCache = v == Vendor.ANTHROPIC
            if (req.system.isNotBlank()) {
                if (claudeCache) putJsonArray("system") {
                    addJsonObject { put("type", "text"); put("text", req.system); putJsonObject("cache_control") { put("type", "ephemeral") } }
                } else put("system", req.system)
            }
            putJsonArray("messages") {
                req.history.forEachIndexed { i, m ->
                    val replay = m.replay
                    if (v == Vendor.DEEPSEEK && m.role == "assistant" && replay != null) {
                        replay.forEach { add(it) }
                        return@forEachIndexed
                    }
                    addJsonObject {
                        put("role", m.role)
                        val mark = claudeCache && i == req.history.lastIndex
                        if (mark || m.images.isNotEmpty()) {
                            putJsonArray("content") {
                                m.images.forEach { image ->
                                    addJsonObject {
                                        put("type", "image")
                                        putJsonObject("source") { put("type", "base64"); put("media_type", image.mime); put("data", image.base64) }
                                    }
                                }
                                addJsonObject {
                                    put("type", "text")
                                    put("text", m.text)
                                    if (mark) putJsonObject("cache_control") { put("type", "ephemeral") }
                                }
                            }
                        } else put("content", m.text)
                    }
                }
                val lastResults = req.turn.indexOfLast { it is TurnItem.ToolResults }
                req.turn.forEachIndexed { n, item ->
                    add(turnMessage(item, cache = claudeCache && n == lastResults, note = if (n == req.turn.lastIndex) req.finalNote else ""))
                }
            }
            val tools = buildJsonArray {
                req.tools.forEach { t ->
                    addJsonObject {
                        put("name", t.name)
                        put("description", t.description)
                        put("input_schema", t.parameters)
                    }
                }
                if (req.nativeSearch && Caps.nativeSearch(p)) {
                    if (useDeepSeekWebTools(req)) {
                        addJsonObject {
                            put("type", "deepseek_web_search")
                            put("name", "deepseek_web_search")
                        }
                        addJsonObject {
                            put("type", "deepseek_read_url")
                            put("name", "deepseek_read_url")
                        }
                    } else {
                        addJsonObject {
                            put("type", "web_search_20250305")
                            put("name", "web_search")
                            put("max_uses", 10)
                        }
                    }
                }
            }
            if (tools.isNotEmpty()) {
                put("tools", tools)
                if (req.finalNote.isNotEmpty()) putJsonObject("tool_choice") { put("type", "none") }
            }
            when {
                req.effort == Effort.DEFAULT -> Unit
                req.effort == Effort.OFF -> if (v == Vendor.DEEPSEEK) putJsonObject("thinking") { put("type", "disabled") }
                v == Vendor.ANTHROPIC -> {
                    // 现在的模型默认不返回思考内容（display 默认 omitted），要显式要摘要，思考过程才有字
                    putJsonObject("thinking") { put("type", "adaptive"); put("display", "summarized") }
                    putJsonObject("output_config") {
                        put("effort", when (req.effort) {
                            Effort.LOW -> "low"
                            Effort.MEDIUM -> "medium"
                            Effort.MAX -> "max"
                            else -> "high"
                        })
                    }
                }
                else -> {
                    putJsonObject("thinking") {
                        put("type", "enabled")
                        put("budget_tokens", budget)
                    }
                    if (v == Vendor.DEEPSEEK) putJsonObject("output_config") { put("effort", Caps.deepseekEffort(req.effort)) }
                }
            }
        }
        return Request.Builder()
            .url(messagesUrl(p.baseUrl))
            .credentialHeader("x-api-key", p.apiKey)
            .header("anthropic-version", "2023-06-01")
            .header("Accept", "text/event-stream")
            .post(body.toString().toRequestBody(Http.JSON_MEDIA))
            .build()
    }

    private fun turnMessage(item: TurnItem, cache: Boolean = false, note: String = ""): JsonObject = buildJsonObject {
        when (item) {
            is TurnItem.Assistant -> {
                put("role", "assistant")
                put("content", item.raw)
            }
            is TurnItem.ToolResults -> {
                put("role", "user")
                putJsonArray("content") {
                    item.results.forEachIndexed { k, r ->
                        addJsonObject {
                            put("type", "tool_result")
                            put("tool_use_id", r.callId)
                            put("content", r.content)
                            if (r.isError) put("is_error", true)
                            if (cache && k == item.results.lastIndex) putJsonObject("cache_control") { put("type", "ephemeral") }
                        }
                    }
                    if (note.isNotEmpty()) addJsonObject { put("type", "text"); put("text", note) }
                }
            }
        }
    }

    /**
     * 一条回答的全部原始消息，存下来给后面的对话逐字回传。
     * DeepSeek 的缓存只认完整一致的前缀：实测（2026-12）少了思考块或换个顺序，追问只命中 8%，原样回传命中 98%。
     * 新联网工具（带 kind）的搜索结果跨轮会被服务端丢弃，只有带签名的「读取链接」能留下，其余靠 [fallback] 里的明文记录。
     */
    fun replayMessages(turn: List<TurnItem>, last: JsonElement, fallback: String): JsonArray? {
        val items = turn + TurnItem.Assistant(last)
        val blocks = items.filterIsInstance<TurnItem.Assistant>().flatMap { (it.raw as? JsonArray)?.objects().orEmpty() }
        if (blocks.isEmpty()) return null
        if (blocks.none { it.str("kind") != null }) return JsonArray(items.map { turnMessage(slim(it)) })
        val uses = blocks.filter { it.str("type") == "server_tool_use" }.associateBy { it.str("id") }
        val pairs = blocks.filter {
            it.str("type") == "web_fetch_tool_result" && !it.str("signature").isNullOrBlank() && it.obj("content")?.str("type") == "web_fetch_result"
        }.flatMap { r -> uses[r.str("tool_use_id")]?.let { listOf(it, r) }.orEmpty() }
        if (pairs.isEmpty()) return null
        val text = buildJsonObject { put("type", "text"); put("text", fallback) }
        return JsonArray(listOf(turnMessage(TurnItem.Assistant(JsonArray(pairs + text)))))
    }

    /**
     * 搜索结果里只有标题、网址、日期和 encrypted_content 会进上下文。实测（2026-12）去掉其余几项，
     * token 数和缓存命中都不变，能少传一成。
     */
    private fun slim(item: TurnItem): TurnItem {
        val blocks = (item as? TurnItem.Assistant)?.raw as? JsonArray ?: return item
        return TurnItem.Assistant(JsonArray(blocks.map { b ->
            val results = (b as? JsonObject)?.takeIf { it.str("type") == "web_search_tool_result" }?.get("content") as? JsonArray
            if (results == null) b else JsonObject(b + ("content" to JsonArray(results.map { r ->
                if (r is JsonObject && r["encrypted_content"] != null) JsonObject(r - UNUSED_RESULT_FIELDS) else r
            })))
        }))
    }

    private val UNUSED_RESULT_FIELDS = setOf("snippet", "site_name", "site_icon")

    /**
     * DeepSeek 新联网工具（deepseek_web_search / deepseek_read_url）只在没有客户端工具时用。
     * 实测（2026-12）：和客户端工具同时提供时，模型一旦先调用客户端工具（如获取时间），
     * 就认为「工具列表里没有搜索工具」，整条回答都不再联网，只会拿 fetch_url 去硬抓网页；
     * 在提示词里点名工具也没用。旧版 web_search_20250305 以普通工具的形式出现，思考开关、
     * 和客户端工具混用都稳定，结果还能原样回传给下一轮。v4-pro 不支持新工具（400）。
     */
    fun useDeepSeekWebTools(req: LlmRequest): Boolean = useDeepSeekWebTools(req.provider, req.model, req.legacyWeb, req.tools.isNotEmpty())

    fun useDeepSeekWebTools(p: ProviderConfig, model: String, legacy: Boolean, clientTools: Boolean): Boolean =
        p.vendor == Vendor.DEEPSEEK && !legacy && !clientTools && !model.equals("deepseek-v4-pro", ignoreCase = true)

    /** base 可以写到 /anthropic、/v1 或完整的 /v1/messages，都能拼对 */
    private fun messagesUrl(base: String): String {
        val b = base.trimEnd('/')
        return when {
            b.endsWith("/messages") -> b
            b.endsWith("/v1") -> "$b/messages"
            else -> "$b/v1/messages"
        }
    }

    override fun newParser(req: LlmRequest): StreamParser = Parser()

    private class Block(
        val type: String,
        val start: JsonObject,
        val acc: StringBuilder = StringBuilder(),
        var signature: String = "",
        /** DeepSeek 新联网工具的调用块：内容在开头一次给全，回传时原样带上 */
        var complete: Boolean = false,
    ) {
        /** Claude 联网回答的引用标注：回传时少了它就算改动过历史，后面的思考块会被拒收 */
        val citations = mutableListOf<JsonObject>()
        val progress = ArgsProgress()
    }

    /** 把一次服务端联网调用转成时间线上的一步 */
    private fun serverStep(id: String, action: String, input: JsonObject, kind: String): LlmEvent.ServerStep {
        fun host(u: String?) = u?.toHttpUrlOrNull()?.host?.removePrefix("www.") ?: u.orEmpty().take(30)
        return when (action) {
            "search" -> {
                val queries = (input["queries"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                val title = when {
                    kind.contains("image") -> "以图搜索"
                    queries.isEmpty() -> "联网搜索"
                    else -> "搜索：" + queries.joinToString("、").take(40)
                }
                LlmEvent.ServerStep(id, "search", title)
            }
            "open_page" -> LlmEvent.ServerStep(id, "web", "打开 " + host(input.str("url")))
            "find_in_page" -> LlmEvent.ServerStep(id, "web", "页内查找「${input.str("pattern").orEmpty().take(16)}」")
            "read_link" -> LlmEvent.ServerStep(id, "web", "读取链接 " + host(input.str("url")))
            else -> LlmEvent.ServerStep(id, "web", action)
        }
    }

    /** 搜索结果的明文部分：日期 · 站点 + 摘要 */
    private fun snippetOf(r: JsonObject): String {
        val meta = listOfNotNull(
            r.str("page_age")?.take(10)?.takeIf { it.isNotBlank() },
            r.str("site_name")?.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
        val snippet = r.str("snippet").orEmpty().trim()
        return listOf(meta, snippet).filter { it.isNotBlank() }.joinToString("\n")
    }

    private class Parser : StreamParser {
        override var terminal = false
            private set
        private val blocks = sortedMapOf<Int, Block>()
        private val done = sortedMapOf<Int, Block>()
        private val calls = mutableListOf<LlmEvent.ToolCall>()
        // 输入量分三项上报，各取最后报的值
        private var freshTokens = 0
        private var cachedTokens = 0
        private var writtenTokens = 0
        private var outputTokens = 0
        private val inputTokens get() = freshTokens + cachedTokens + writtenTokens
        private var headTokens = 0
        private var headCached = 0
        /** 服务端联网调用了几次：每次之后模型都要从头再读一遍 */
        private var serverCalls = 0
        private var stop = "end_turn"
        private var searchErrors = 0
        private var searchSucceeded = false

        override fun onEvent(ev: SseEvent): List<LlmEvent> {
            val o = parseObj(ev.data) ?: return emptyList()
            val out = mutableListOf<LlmEvent>()
            when (o.str("type") ?: ev.event) {
                "message_stop" -> terminal = true
                "message_start" -> o.obj("message")?.obj("usage")?.let {
                    takeUsage(it)
                    headTokens = inputTokens
                    headCached = cachedTokens
                    // 先交一次：中途断开、停止时，已经计费的输入量不会丢
                    if (inputTokens > 0) out += usage()
                }
                "content_block_start" -> {
                    val idx = o.int("index") ?: return out
                    val cb = o.obj("content_block") ?: return out
                    val type = cb.str("type").orEmpty()
                    val b = Block(type, cb)
                    blocks[idx] = b
                    when (type) {
                        "server_tool_use" -> {
                            serverCalls++
                            // DeepSeek 新工具：调用内容在 content_block_start 里一次给全（带 action / kind）
                            val input = cb.obj("input")
                            val action = input?.str("action")
                            if (action != null) {
                                b.complete = true
                                out += serverStep(cb.str("id").orEmpty(), action, input, cb.str("kind").orEmpty())
                            } else {
                                out += LlmEvent.SearchStarted()
                            }
                        }
                        "web_search_tool_result" -> {
                            val items = when (val c = cb["content"]) {
                                is JsonArray -> c.objects()
                                is JsonObject -> listOf(c)
                                else -> emptyList()
                            }
                            // 部分查询成功时保留成功结果，不因单个错误重做整轮。
                            for (item in items) {
                                if (item.str("type") == "web_search_tool_result_error") searchErrors++
                                else if (!item.str("url").isNullOrBlank()) searchSucceeded = true
                            }
                            // 新搜索块跨轮会被丢弃，明文摘要、日期和引用仍需进入 tool_log。
                            val src = items.filter { it.str("type") != "web_search_tool_result_error" }.mapNotNull { r ->
                                r.str("url")?.takeIf { it.isNotBlank() }?.let { Source(r.str("title") ?: it, it, snippet = snippetOf(r)) }
                            }
                            if (src.isNotEmpty()) out += LlmEvent.Sources(src)
                            if (cb.str("kind") != null) {
                                val error = items.firstOrNull { it.str("type") == "web_search_tool_result_error" }?.str("error_code")
                                out += LlmEvent.ServerStepDone(
                                    cb.str("tool_use_id").orEmpty(),
                                    detail = if (error != null) "失败：$error" else "${src.size} 条",
                                    isError = error != null,
                                    text = src.take(8).joinToString("\n") { "· " + it.title.take(40) },
                                    result = src.mapIndexed { i, s -> "[${i + 1}] ${s.title}\n${s.url}\n${s.snippet}".trim() }
                                        .joinToString("\n\n"),
                                )
                            }
                        }
                        "web_fetch_tool_result" -> {
                            val c = cb.obj("content")
                            val ok = c?.str("type") == "web_fetch_result"
                            val url = c?.str("url")
                            val title = c?.obj("content")?.str("title")?.takeIf { it.isNotBlank() }
                            // DeepSeek 读取链接的正文是加密的（data 为空），Claude 的 web_fetch 会给出明文
                            val data = c?.obj("content")?.obj("source")?.str("data").orEmpty()
                            if (ok && !url.isNullOrBlank()) out += LlmEvent.Sources(listOf(Source(title ?: url, url)))
                            out += LlmEvent.ServerStepDone(
                                cb.str("tool_use_id").orEmpty(),
                                detail = if (ok) "完成" else "失败：${c?.str("error_code") ?: "无法读取"}",
                                isError = !ok,
                                text = listOfNotNull(title, url).joinToString("\n"),
                                result = listOfNotNull(title, url, data.takeIf { it.isNotBlank() }).joinToString("\n"),
                            )
                        }
                        "text" -> cb.str("text")?.takeIf { it.isNotEmpty() }?.let { b.acc.append(it); out += LlmEvent.Text(it) }
                    }
                }
                "content_block_delta" -> {
                    val b = blocks[o.int("index") ?: return out] ?: return out
                    val d = o.obj("delta") ?: return out
                    when (d.str("type")) {
                        "thinking_delta" -> d.str("thinking")?.let { b.acc.append(it); out += LlmEvent.Reasoning(it) }
                        "signature_delta" -> d.str("signature")?.let { b.signature += it }
                        "text_delta" -> d.str("text")?.let { b.acc.append(it); out += LlmEvent.Text(it) }
                        "input_json_delta" -> d.str("partial_json")?.let {
                            b.acc.append(it)
                            if (b.type == "tool_use") b.progress.of(b.start.str("name").orEmpty(), b.acc.length)?.let { p -> out += p }
                        }
                        "citations_delta" -> d.obj("citation")?.let { c ->
                            b.citations += c
                            c.str("url")?.let {
                                out += LlmEvent.Sources(listOf(Source(c.str("title") ?: it, it, cited = c.str("cited_text").orEmpty())))
                            }
                        }
                    }
                }
                "content_block_stop" -> {
                    val idx = o.int("index") ?: return out
                    val b = blocks.remove(idx) ?: return out
                    done[idx] = b
                    when (b.type) {
                        "server_tool_use" -> if (!b.complete) {
                            val q = serverInput(b).str("query")
                            if (!q.isNullOrBlank()) out += LlmEvent.SearchQuery(q)
                        }
                        "tool_use" -> calls += LlmEvent.ToolCall(
                            b.start.str("id").orEmpty(),
                            b.start.str("name").orEmpty(),
                            b.acc.toString(),
                        )
                    }
                }
                "message_delta" -> {
                    o.obj("delta")?.str("stop_reason")?.let { stop = it }
                    // 现在就交出去：达到长度上限时 finish 会抛出异常，用量不能跟着丢
                    o.obj("usage")?.let {
                        takeUsage(it)
                        out += usage()
                    }
                }
                // 过载、限流、内部错误是暂时的：还没输出内容时可以自动重试
                "error" -> throw LlmException(
                    o.obj("error")?.str("message") ?: o.toString(),
                    retryable = o.obj("error")?.str("type") in setOf("overloaded_error", "api_error", "rate_limit_error", "timeout_error"),
                )
            }
            return out
        }

        /**
         * message_start 里的输入量只是发请求时的提示词；服务端搜索把网页结果塞进上下文后，
         * 最终的 message_delta 才给出累计用量（含搜索结果、缓存命中），所以两处都读，以后报的为准。
         */
        private fun takeUsage(u: JsonObject) {
            val fresh = u.int("input_tokens")
            val cached = u.int("cache_read_input_tokens")
            val written = u.int("cache_creation_input_tokens")
            // 有的中转在结尾把输入量全报成 0
            if ((fresh ?: 0) + (cached ?: 0) + (written ?: 0) > 0) {
                fresh?.let { freshTokens = it }
                cached?.let { cachedTokens = it }
                written?.let { writtenTokens = it }
            }
            u.int("output_tokens")?.let { outputTokens = maxOf(outputTokens, it) }
        }

        private fun usage(): LlmEvent.Usage {
            // 没有服务端联网就只读了一遍
            if (serverCalls == 0) return LlmEvent.Usage(inputTokens, outputTokens, cachedTokens)
            // 开头没有报用量：分不出第一遍，不显示它的命中率
            if (headTokens == 0) return LlmEvent.Usage(inputTokens, outputTokens, cachedTokens, head = 0, headCached = 0)
            if (headTokens >= inputTokens) return LlmEvent.Usage(inputTokens, outputTokens, cachedTokens)
            // 只联网一次就是读了两遍，减掉第一遍就是最后的上下文。次数更多时分不出每一遍，只能估算：
            // 没命中的都是新内容，加上开头命中的；不会超过后面几遍之和
            val rest = inputTokens - headTokens
            val context = if (serverCalls == 1) rest else minOf(rest, headCached + inputTokens - cachedTokens)
            return LlmEvent.Usage(inputTokens, outputTokens, cachedTokens, context, headTokens, headCached)
        }

        private fun serverInput(b: Block) = if (b.acc.isNotBlank()) parseArgs(b.acc.toString())
            else b.start.obj("input") ?: JsonObject(emptyMap())

        /** 重建本轮 assistant 内容块，供工具循环原样回传 */
        private fun rawContent(): JsonArray = buildJsonArray {
            (done + blocks).values.forEach { b ->
                when (b.type) {
                    "thinking" -> if (b.acc.isNotEmpty() || b.signature.isNotEmpty()) addJsonObject {
                        put("type", "thinking")
                        put("thinking", b.acc.toString())
                        if (b.signature.isNotEmpty()) put("signature", b.signature)
                    }
                    "redacted_thinking" -> add(b.start)
                    "text" -> if (b.acc.isNotEmpty()) addJsonObject {
                        put("type", "text")
                        put("text", b.acc.toString())
                        if (b.citations.isNotEmpty()) put("citations", JsonArray(b.citations))
                    }
                    "tool_use" -> addJsonObject {
                        put("type", "tool_use")
                        put("id", b.start.str("id").orEmpty())
                        put("name", b.start.str("name").orEmpty())
                        put("input", parseArgs(b.acc.toString()) as JsonElement)
                    }
                    // 服务端工具块也要原样回传（含 kind / signature）。以前为省流量去掉了 DeepSeek 旧搜索的结果：
                    // 同一轮里又搜索又调用客户端工具时，模型下一次请求就看不到搜索结果，只好重搜一遍，缓存也断了
                    "server_tool_use" -> add(if (b.complete) b.start else JsonObject(b.start + ("input" to serverInput(b))))
                    "web_search_tool_result", "web_fetch_tool_result" -> add(b.start)
                }
            }
        }

        override fun finish(): List<LlmEvent> {
            if (!terminal) throw LlmException("连接提前结束，回答可能不完整", retryable = true)
            checkFinish(stop, calls.isNotEmpty())
            val out = mutableListOf<LlmEvent>()
            out += calls
            out += LlmEvent.Completed(
                rawContent(), if (calls.isNotEmpty()) "tool_use" else stop,
                searchFailed = searchErrors > 0 && !searchSucceeded,
            )
            return out
        }
    }

    override fun modelsRequest(p: ProviderConfig): Request = Request.Builder()
        .url(messagesUrl(p.baseUrl).removeSuffix("/messages") + "/models")
        .credentialHeader("x-api-key", p.apiKey)
        .header("anthropic-version", "2023-06-01")
        .get()
        .build()

    override fun parseModels(body: String): List<String> = OpenAiChatAdapter.parseModels(body)
}
