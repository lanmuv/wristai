package com.wristai.llm

import com.wristai.data.settings.Effort
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.Vendor
import kotlinx.serialization.json.JsonArray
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
 * OpenAI Responses 接口（OpenAI / 火山方舟 / DeepSeek）。
 * 一律 store=false 无状态调用，每次带全量历史；本轮输出项由我们自己重建后回传，
 * 不带服务端 id（无状态时引用 id 会报 “item not found”）。
 */
object ResponsesAdapter : ProtocolAdapter {

    override fun buildRequest(req: LlmRequest): Request {
        val p = req.provider
        val v = p.vendor
        val body = buildJsonObject {
            put("model", req.model)
            put("stream", true)
            put("store", false)
            put("max_output_tokens", req.maxTokens)
            if (req.system.isNotBlank()) put("instructions", req.system)
            putJsonArray("input") {
                val withReasoning = v == Vendor.DEEPSEEK && req.tools.isNotEmpty()
                req.history.forEach { m ->
                    if (withReasoning && m.role == "assistant" && m.reasoning.isNotBlank()) add(reasoningItem(m.reasoning))
                    addJsonObject {
                        put("role", m.role)
                        if (m.images.isEmpty()) put("content", m.text) else putJsonArray("content") {
                            m.images.forEach { i -> addJsonObject { put("type", "input_image"); put("image_url", i.dataUrl) } }
                            addJsonObject { put("type", "input_text"); put("text", m.text) }
                        }
                    }
                }
                req.turn.forEach { item ->
                    when (item) {
                        is TurnItem.Assistant -> (item.raw as? JsonArray)?.forEach { add(it) }
                        is TurnItem.ToolResults -> item.results.forEach { r ->
                            addJsonObject {
                                put("type", "function_call_output")
                                put("call_id", r.callId)
                                put("output", r.content)
                            }
                        }
                    }
                }
            }
            val tools = buildJsonArray {
                req.tools.forEach { t ->
                    addJsonObject {
                        put("type", "function")
                        put("name", t.name)
                        put("description", t.description)
                        put("parameters", t.parameters)
                    }
                }
                if (req.nativeSearch && Caps.nativeSearch(p)) addJsonObject { put("type", "web_search") }
            }
            if (tools.isNotEmpty()) put("tools", tools)
            if (req.effort != Effort.DEFAULT) {
                when (v) {
                    Vendor.DEEPSEEK -> putJsonObject("reasoning") {
                        put("effort", if (req.effort == Effort.OFF) "none" else Caps.deepseekEffort(req.effort))
                    }
                    Vendor.DOUBAO -> {
                        putJsonObject("thinking") { put("type", if (req.effort == Effort.OFF) "disabled" else "enabled") }
                        if (req.effort != Effort.OFF) putJsonObject("reasoning") { put("effort", Caps.openaiEffort(req.effort)) }
                    }
                    else -> putJsonObject("reasoning") {
                        put("effort", Caps.openaiEffort(req.effort))
                        if (v == Vendor.OPENAI && req.effort != Effort.OFF) put("summary", "auto")
                    }
                }
            }
        }
        return Request.Builder()
            .url(Http.joinUrl(p.baseUrl, "responses"))
            .credentialHeader("Authorization", "Bearer ${p.apiKey}")
            .header("Accept", "text/event-stream")
            .post(body.toString().toRequestBody(Http.JSON_MEDIA))
            .build()
    }

    private fun reasoningItem(text: String): JsonObject = buildJsonObject {
        put("type", "reasoning")
        putJsonArray("summary") {}
        putJsonArray("content") {
            addJsonObject {
                put("type", "reasoning_text")
                put("text", text)
            }
        }
    }

    override fun newParser(req: LlmRequest): StreamParser = Parser(req.provider.vendor)

    private class Parser(private val vendor: Vendor) : StreamParser {
        override var terminal = false
            private set
        private val echo = mutableListOf<JsonObject>()
        private val calls = mutableListOf<LlmEvent.ToolCall>()
        private var stop = "stop"

        override fun onEvent(ev: SseEvent): List<LlmEvent> {
            val o = parseObj(ev.data) ?: return emptyList()
            val type = o.str("type") ?: ev.event ?: return emptyList()
            val out = mutableListOf<LlmEvent>()
            when (type) {
                "response.output_text.delta" -> o.str("delta")?.let { out += LlmEvent.Text(it) }
                "response.reasoning_text.delta", "response.reasoning_summary_text.delta" ->
                    o.str("delta")?.let { out += LlmEvent.Reasoning(it) }
                "response.reasoning_summary_part.done" -> out += LlmEvent.Reasoning("\n\n")
                "response.output_item.added" -> {
                    val item = o.obj("item")
                    if (item?.str("type") == "web_search_call") out += LlmEvent.SearchStarted()
                }
                "response.output_item.done" -> o.obj("item")?.let { out += onItemDone(it) }
                "response.completed", "response.incomplete" -> {
                    terminal = true
                    val r = o.obj("response")
                    r?.obj("usage")?.let { u -> out += LlmEvent.Usage(u.int("input_tokens") ?: 0, u.int("output_tokens") ?: 0, u.obj("input_tokens_details")?.int("cached_tokens") ?: 0) }
                    if (type == "response.incomplete") {
                        val reason = r?.obj("incomplete_details")?.str("reason")
                        stop = if (reason == null || reason == "max_output_tokens" || reason == "length") "length" else "incomplete: $reason"
                    }
                }
                "response.failed" -> throw LlmException(
                    o.obj("response")?.obj("error")?.str("message") ?: "生成失败",
                )
                "error" -> throw LlmException(o.str("message") ?: o.obj("error")?.str("message") ?: o.toString())
            }
            return out
        }

        private fun onItemDone(item: JsonObject): List<LlmEvent> {
            val out = mutableListOf<LlmEvent>()
            when (item.str("type")) {
                "message" -> {
                    val parts = item.arr("content")?.objects().orEmpty()
                    val text = parts.filter { it.str("type") == "output_text" }.joinToString("") { it.str("text").orEmpty() }
                    echo += buildJsonObject {
                        put("role", "assistant")
                        put("content", text)
                    }
                    val src = parts.flatMap { it.arr("annotations")?.objects().orEmpty() }
                        .filter { it.str("type") == "url_citation" }
                        .mapNotNull { a -> a.str("url")?.let { Source(a.str("title") ?: it, it) } }
                    if (src.isNotEmpty()) out += LlmEvent.Sources(src)
                }
                "function_call" -> {
                    val callId = item.str("call_id") ?: item.str("id") ?: "call_${calls.size}"
                    val name = item.str("name").orEmpty()
                    val args = item.str("arguments").orEmpty()
                    echo += buildJsonObject {
                        put("type", "function_call")
                        put("call_id", callId)
                        put("name", name)
                        put("arguments", args.ifBlank { "{}" })
                    }
                    calls += LlmEvent.ToolCall(callId, name, args)
                }
                "reasoning" -> if (vendor == Vendor.DEEPSEEK) {
                    val text = item.arr("content")?.objects()?.joinToString("") { it.str("text").orEmpty() }.orEmpty()
                    if (text.isNotBlank()) echo += reasoningItem(text)
                }
                "web_search_call" -> {
                    val q = item.obj("action")?.str("query")
                    if (!q.isNullOrBlank()) out += LlmEvent.SearchQuery(q)
                    item.obj("action")?.arr("sources")?.objects()
                        ?.mapNotNull { s -> s.str("url")?.let { Source(s.str("title") ?: it, it) } }
                        ?.takeIf { it.isNotEmpty() }?.let { out += LlmEvent.Sources(it) }
                }
            }
            return out
        }

        override fun finish(): List<LlmEvent> {
            if (!terminal) throw LlmException("连接提前结束，回答可能不完整", retryable = true)
            checkFinish(stop, calls.isNotEmpty())
            val out = mutableListOf<LlmEvent>()
            out += calls
            out += LlmEvent.Completed(JsonArray(echo.toList()), if (calls.isNotEmpty()) "tool_calls" else stop)
            return out
        }
    }

    override fun modelsRequest(p: ProviderConfig): Request = OpenAiChatAdapter.modelsRequest(p)

    override fun parseModels(body: String): List<String> = OpenAiChatAdapter.parseModels(body)
}
