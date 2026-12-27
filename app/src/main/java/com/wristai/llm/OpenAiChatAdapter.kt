package com.wristai.llm

import com.wristai.data.settings.Effort
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.Vendor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** OpenAI Chat Completions 及其兼容接口（DeepSeek / 通义 / Kimi / GLM / 硅基流动 / OpenRouter …） */
object OpenAiChatAdapter : ProtocolAdapter {

    /** 思考模式 + 工具调用时，这些厂商要求把历史 reasoning_content 原样回传 */
    private fun echoReasoning(v: Vendor) = v == Vendor.DEEPSEEK || v == Vendor.KIMI

    override fun buildRequest(req: LlmRequest): Request {
        val p = req.provider
        val v = p.vendor
        val search = req.nativeSearch && Caps.nativeSearch(p)
        val body = buildJsonObject {
            put("model", req.model)
            put("stream", true)
            if (v != Vendor.GLM) putJsonObject("stream_options") { put("include_usage", true) }
            if (v == Vendor.OPENAI) put("max_completion_tokens", req.maxTokens) else put("max_tokens", req.maxTokens)
            putJsonArray("messages") {
                if (req.system.isNotBlank()) addJsonObject {
                    put("role", "system")
                    put("content", req.system)
                }
                val withReasoning = echoReasoning(v) && req.tools.isNotEmpty()
                req.history.forEach { m ->
                    addJsonObject {
                        put("role", m.role)
                        if (m.images.isEmpty()) put("content", m.text) else putJsonArray("content") {
                            m.images.forEach { i ->
                                addJsonObject { put("type", "image_url"); putJsonObject("image_url") { put("url", i.dataUrl) } }
                            }
                            addJsonObject { put("type", "text"); put("text", m.text) }
                        }
                        if (withReasoning && m.role == "assistant" && m.reasoning.isNotBlank()) {
                            put("reasoning_content", m.reasoning)
                        }
                    }
                }
                req.turn.forEach { item ->
                    when (item) {
                        is TurnItem.Assistant -> add(item.raw)
                        is TurnItem.ToolResults -> item.results.forEach { r ->
                            addJsonObject {
                                put("role", "tool")
                                put("tool_call_id", r.callId)
                                if (v == Vendor.KIMI) put("name", r.name)
                                put("content", r.content)
                            }
                        }
                    }
                }
            }
            val tools = buildJsonArray {
                req.tools.forEach { t ->
                    addJsonObject {
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", t.name)
                            put("description", t.description)
                            put("parameters", t.parameters)
                        }
                    }
                }
                if (search && v == Vendor.KIMI) addJsonObject {
                    put("type", "builtin_function")
                    putJsonObject("function") { put("name", "\$web_search") }
                }
                if (search && v == Vendor.GLM) addJsonObject {
                    put("type", "web_search")
                    putJsonObject("web_search") {
                        put("enable", true)
                        put("search_engine", "search_std")
                        put("search_result", true)
                    }
                }
            }
            if (tools.isNotEmpty()) put("tools", tools)
            if (search && v == Vendor.QWEN) {
                put("enable_search", true)
                putJsonObject("search_options") { put("enable_source", true) }
            }
            if (search && v == Vendor.OPENROUTER) putJsonArray("plugins") { addJsonObject { put("id", "web") } }
            reasoningParams(v, req.effort).forEach { (k, value) -> put(k, value) }
        }
        return Request.Builder()
            .url(Http.joinUrl(p.baseUrl, "chat/completions"))
            .credentialHeader("Authorization", "Bearer ${p.apiKey}")
            .header("Accept", "text/event-stream")
            .post(body.toString().toRequestBody(Http.JSON_MEDIA))
            .build()
    }

    /** 各家思考开关 / 强度的方言 */
    fun reasoningParams(v: Vendor, e: Effort): Map<String, kotlinx.serialization.json.JsonElement> {
        if (e == Effort.DEFAULT) return emptyMap()
        val off = e == Effort.OFF
        fun type(t: String) = buildJsonObject { put("type", t) }
        return when (v) {
            Vendor.DEEPSEEK -> if (off) mapOf("thinking" to type("disabled"))
            else mapOf("thinking" to type("enabled"), "reasoning_effort" to JsonPrimitive(Caps.deepseekEffort(e)))
            Vendor.GLM, Vendor.KIMI -> mapOf("thinking" to type(if (off) "disabled" else "enabled"))
            Vendor.DOUBAO -> if (off) mapOf("thinking" to type("disabled"))
            else mapOf("thinking" to type("enabled"), "reasoning_effort" to JsonPrimitive(Caps.openaiEffort(e)))
            Vendor.QWEN, Vendor.SILICONFLOW -> if (off) mapOf("enable_thinking" to JsonPrimitive(false))
            else mapOf("enable_thinking" to JsonPrimitive(true), "thinking_budget" to JsonPrimitive(Caps.budget(e)))
            Vendor.OPENROUTER -> mapOf(
                "reasoning" to if (off) buildJsonObject { put("enabled", false) }
                else buildJsonObject { put("effort", Caps.openaiEffort(e)) },
            )
            Vendor.OPENAI -> mapOf("reasoning_effort" to JsonPrimitive(Caps.openaiEffort(e)))
            else -> if (off) emptyMap() else mapOf("reasoning_effort" to JsonPrimitive(Caps.openaiEffort(e)))
        }
    }

    override fun newParser(req: LlmRequest): StreamParser = Parser(req.provider.vendor)

    private class Call(var id: String = "", var name: String = "", val args: StringBuilder = StringBuilder())

    private class Parser(private val vendor: Vendor) : StreamParser {
        override var terminal = false
            private set
        private val content = StringBuilder()
        private val reasoning = StringBuilder()
        private val calls = sortedMapOf<Int, Call>()
        private var finish: String? = null
        private var searchAnnounced = false
        private val progress = ArgsProgress()

        override fun onEvent(ev: SseEvent): List<LlmEvent> {
            if (ev.data.trim() == "[DONE]") {
                terminal = true
                return emptyList()
            }
            val o = parseObj(ev.data) ?: return emptyList()
            o.obj("error")?.let { throw LlmException(it.str("message") ?: it.toString()) }
            val out = mutableListOf<LlmEvent>()

            // 智谱：web_search 结果在顶层字段
            o.arr("web_search")?.objects()?.let { list ->
                val src = list.mapNotNull { s ->
                    val url = s.str("link") ?: s.str("url") ?: return@mapNotNull null
                    val meta = listOfNotNull(s.str("publish_date"), s.str("media")).filter { it.isNotBlank() }.joinToString(" · ")
                    Source(s.str("title") ?: url, url, snippet = listOf(meta, s.str("content").orEmpty().trim()).filter { it.isNotBlank() }.joinToString("\n"))
                }
                if (src.isNotEmpty()) {
                    if (!searchAnnounced) { out += LlmEvent.SearchStarted(); searchAnnounced = true }
                    out += LlmEvent.Sources(src)
                }
            }
            // 通义：search_info.search_results
            o.obj("search_info")?.arr("search_results")?.objects()?.let { list ->
                val src = list.mapNotNull { s -> s.str("url")?.let { Source(s.str("title") ?: it, it) } }
                if (src.isNotEmpty()) {
                    if (!searchAnnounced) { out += LlmEvent.SearchStarted(); searchAnnounced = true }
                    out += LlmEvent.Sources(src)
                }
            }
            o.obj("usage")?.let { u ->
                val i = u.int("prompt_tokens") ?: 0
                val c = u.int("completion_tokens") ?: 0
                // OpenAI / 通义 / 智谱 / Kimi：prompt_tokens_details.cached_tokens；DeepSeek：prompt_cache_hit_tokens
                val hit = u.obj("prompt_tokens_details")?.int("cached_tokens") ?: u.int("prompt_cache_hit_tokens") ?: u.int("cached_tokens") ?: 0
                if (i > 0 || c > 0) out += LlmEvent.Usage(i, c, hit)
            }
            val choice = o.arr("choices")?.objects()?.firstOrNull() ?: return out
            // 有的中转每个分片都带空的 finish_reason
            choice.str("finish_reason")?.takeIf { it.isNotBlank() }?.let { finish = it }
            val delta = choice.obj("delta") ?: choice.obj("message") ?: return out

            (delta.str("reasoning_content") ?: delta.str("reasoning"))?.takeIf { it.isNotEmpty() }?.let {
                reasoning.append(it)
                out += LlmEvent.Reasoning(it)
            }
            delta.str("content")?.takeIf { it.isNotEmpty() }?.let {
                content.append(it)
                out += LlmEvent.Text(it)
            }
            delta.arr("tool_calls")?.objects()?.forEach { tc ->
                val idx = tc.int("index") ?: calls.size
                val call = calls.getOrPut(idx) { Call() }
                tc.str("id")?.takeIf { it.isNotEmpty() }?.let { call.id = it }
                tc.obj("function")?.let { f ->
                    f.str("name")?.takeIf { it.isNotEmpty() }?.let { call.name = it }
                    f.str("arguments")?.let { call.args.append(it) }
                    progress.of(call.name, call.args.length)?.let { out += it }
                }
            }
            // OpenRouter：url_citation 注释
            delta.arr("annotations")?.objects()?.mapNotNull { a ->
                val c = a.obj("url_citation") ?: return@mapNotNull null
                val url = c.str("url") ?: return@mapNotNull null
                Source(c.str("title") ?: url, url, snippet = c.str("content").orEmpty().trim())
            }?.takeIf { it.isNotEmpty() }?.let { out += LlmEvent.Sources(it) }
            return out
        }

        override fun finish(): List<LlmEvent> {
            val out = mutableListOf<LlmEvent>()
            // 兼容只发 finish_reason 后 EOF 的服务。正常流继续读取末尾 usage，直到 [DONE]。
            if (!terminal && finish == null) throw LlmException("连接提前结束，回答可能不完整", retryable = true)
            val reason = finish ?: "stop"
            checkFinish(reason, calls.isNotEmpty())
            calls.forEach { (i, c) -> if (c.id.isEmpty()) c.id = "call_$i" }
            calls.values.forEach { c ->
                if (c.name.startsWith("$")) out += LlmEvent.SearchStarted()
                out += LlmEvent.ToolCall(c.id, c.name, c.args.toString())
            }
            val raw = buildJsonObject {
                put("role", "assistant")
                if (content.isEmpty() && calls.isNotEmpty()) put("content", JsonNull) else put("content", content.toString())
                if (echoReasoning(vendor) && reasoning.isNotEmpty()) put("reasoning_content", reasoning.toString())
                if (calls.isNotEmpty()) putJsonArray("tool_calls") {
                    calls.values.forEach { c ->
                        addJsonObject {
                            put("id", c.id)
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", c.name)
                                put("arguments", c.args.toString().ifBlank { "{}" })
                            }
                        }
                    }
                }
            }
            out += LlmEvent.Completed(raw, if (calls.isNotEmpty()) "tool_calls" else reason)
            return out
        }
    }

    override fun modelsRequest(p: ProviderConfig): Request = Request.Builder()
        .url(Http.joinUrl(p.baseUrl, "models"))
        .credentialHeader("Authorization", "Bearer ${p.apiKey}")
        .get()
        .build()

    override fun parseModels(body: String): List<String> =
        (parseObj(body)?.arr("data") ?: JsonArray(emptyList())).objects().mapNotNull { it.str("id") }.sorted()
}
