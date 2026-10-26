package com.wristai.llm

import com.wristai.data.settings.Effort
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.Vendor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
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
 * DeepSeek 的服务器联网搜索走这里：tools 里带 web_search_20250305 即可，由服务端执行。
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
            if (req.system.isNotBlank()) put("system", req.system)
            putJsonArray("messages") {
                req.history.forEach { m ->
                    addJsonObject {
                        put("role", m.role)
                        put("content", m.text)
                    }
                }
                req.turn.forEach { item ->
                    when (item) {
                        is TurnItem.Assistant -> addJsonObject {
                            put("role", "assistant")
                            put("content", item.raw)
                        }
                        is TurnItem.ToolResults -> addJsonObject {
                            put("role", "user")
                            putJsonArray("content") {
                                item.results.forEach { r ->
                                    addJsonObject {
                                        put("type", "tool_result")
                                        put("tool_use_id", r.callId)
                                        put("content", r.content)
                                        if (r.isError) put("is_error", true)
                                    }
                                }
                            }
                        }
                    }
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
                if (req.nativeSearch && Caps.nativeSearch(p)) addJsonObject {
                    put("type", "web_search_20250305")
                    put("name", "web_search")
                    put("max_uses", 10)
                }
            }
            if (tools.isNotEmpty()) put("tools", tools)
            when {
                req.effort == Effort.DEFAULT -> Unit
                req.effort == Effort.OFF -> if (v == Vendor.DEEPSEEK) putJsonObject("thinking") { put("type", "disabled") }
                v == Vendor.ANTHROPIC -> {
                    putJsonObject("thinking") { put("type", "adaptive") }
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
            .header("x-api-key", p.apiKey)
            .header("anthropic-version", "2023-06-01")
            .header("Accept", "text/event-stream")
            .post(body.toString().toRequestBody(Http.JSON_MEDIA))
            .build()
    }

    /** base 可以写到 /anthropic、/v1 或完整的 /v1/messages，都能拼对 */
    private fun messagesUrl(base: String): String {
        val b = base.trimEnd('/')
        return when {
            b.endsWith("/messages") -> b
            b.endsWith("/v1") -> "$b/messages"
            else -> "$b/v1/messages"
        }
    }

    override fun newParser(req: LlmRequest): StreamParser = Parser(req.provider.vendor)

    private class Block(
        val type: String,
        val start: JsonObject,
        val acc: StringBuilder = StringBuilder(),
        var signature: String = "",
    )

    private class Parser(private val vendor: Vendor) : StreamParser {
        private val blocks = sortedMapOf<Int, Block>()
        private val done = sortedMapOf<Int, Block>()
        private val calls = mutableListOf<LlmEvent.ToolCall>()
        private var inputTokens = 0
        private var outputTokens = 0
        private var stop = "end_turn"

        override fun onEvent(ev: SseEvent): List<LlmEvent> {
            val o = parseObj(ev.data) ?: return emptyList()
            val out = mutableListOf<LlmEvent>()
            when (o.str("type") ?: ev.event) {
                "message_start" -> o.obj("message")?.obj("usage")?.let(::takeUsage)
                "content_block_start" -> {
                    val idx = o.int("index") ?: return out
                    val cb = o.obj("content_block") ?: return out
                    val type = cb.str("type").orEmpty()
                    val b = Block(type, cb)
                    blocks[idx] = b
                    when (type) {
                        "server_tool_use" -> out += LlmEvent.SearchStarted()
                        "web_search_tool_result" -> {
                            val src = (cb["content"] as? JsonArray)?.objects()?.mapNotNull { r ->
                                r.str("url")?.takeIf { it.isNotBlank() }?.let { Source(r.str("title") ?: it, it) }
                            }.orEmpty()
                            if (src.isNotEmpty()) out += LlmEvent.Sources(src)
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
                        "input_json_delta" -> d.str("partial_json")?.let { b.acc.append(it) }
                        "citations_delta" -> d.obj("citation")?.let { c ->
                            c.str("url")?.let { out += LlmEvent.Sources(listOf(Source(c.str("title") ?: it, it))) }
                        }
                    }
                }
                "content_block_stop" -> {
                    val idx = o.int("index") ?: return out
                    val b = blocks.remove(idx) ?: return out
                    done[idx] = b
                    when (b.type) {
                        "server_tool_use" -> {
                            val q = parseArgs(b.acc.toString()).str("query")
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
                    o.obj("usage")?.let(::takeUsage)
                }
                "error" -> throw LlmException(o.obj("error")?.str("message") ?: o.toString())
            }
            return out
        }

        /**
         * message_start 里的输入量只是发请求时的提示词；服务端搜索把网页结果塞进上下文后，
         * 最终的 message_delta 才给出累计用量（含搜索结果、缓存命中），所以两处都读、取较大值。
         */
        private fun takeUsage(u: JsonObject) {
            val input = (u.int("input_tokens") ?: 0) + (u.int("cache_read_input_tokens") ?: 0) + (u.int("cache_creation_input_tokens") ?: 0)
            inputTokens = maxOf(inputTokens, input)
            u.int("output_tokens")?.let { outputTokens = maxOf(outputTokens, it) }
        }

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
                    }
                    "tool_use" -> addJsonObject {
                        put("type", "tool_use")
                        put("id", b.start.str("id").orEmpty())
                        put("name", b.start.str("name").orEmpty())
                        put("input", parseArgs(b.acc.toString()) as JsonElement)
                    }
                    // Claude 要求服务端工具块也一并回传；DeepSeek 实测不需要，省流量
                    "server_tool_use" -> if (vendor == Vendor.ANTHROPIC) addJsonObject {
                        put("type", "server_tool_use")
                        put("id", b.start.str("id").orEmpty())
                        put("name", b.start.str("name").orEmpty())
                        put("input", parseArgs(b.acc.toString()) as JsonElement)
                    }
                    "web_search_tool_result" -> if (vendor == Vendor.ANTHROPIC) add(b.start)
                }
            }
        }

        override fun finish(): List<LlmEvent> {
            val out = mutableListOf<LlmEvent>()
            out += calls
            if (inputTokens > 0 || outputTokens > 0) out += LlmEvent.Usage(inputTokens, outputTokens)
            out += LlmEvent.Completed(rawContent(), if (calls.isNotEmpty()) "tool_use" else stop)
            return out
        }
    }

    override fun modelsRequest(p: ProviderConfig): Request = Request.Builder()
        .url(messagesUrl(p.baseUrl).removeSuffix("/messages") + "/models")
        .header("x-api-key", p.apiKey)
        .header("anthropic-version", "2023-06-01")
        .get()
        .build()

    override fun parseModels(body: String): List<String> = OpenAiChatAdapter.parseModels(body)
}
