package com.wristai.llm

import com.wristai.data.settings.Effort
import com.wristai.data.settings.ProviderConfig
import kotlinx.serialization.json.JsonArray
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

/** Google Gemini generateContent（SSE 流式） */
object GeminiAdapter : ProtocolAdapter {

    private fun isGemini3(model: String) = model.contains("gemini-3")

    override fun buildRequest(req: LlmRequest): Request {
        val p = req.provider
        val search = req.nativeSearch && Caps.nativeSearch(p)
        // Gemini 2.x 的 generateContent 不支持 googleSearch 与函数调用同时使用
        val functions = if (Caps.supportsFunctions(p.protocol, req.model, search)) req.tools else emptyList()
        val body = buildJsonObject {
            if (req.system.isNotBlank()) putJsonObject("systemInstruction") {
                putJsonArray("parts") { addJsonObject { put("text", req.system) } }
            }
            putJsonArray("contents") {
                req.history.forEach { m ->
                    addJsonObject {
                        put("role", if (m.role == "assistant") "model" else "user")
                        putJsonArray("parts") {
                            m.images.forEach { i ->
                                addJsonObject { putJsonObject("inlineData") { put("mimeType", i.mime); put("data", i.base64) } }
                            }
                            addJsonObject { put("text", m.text) }
                        }
                    }
                }
                req.turn.forEach { item ->
                    when (item) {
                        is TurnItem.Assistant -> add(item.raw)
                        is TurnItem.ToolResults -> addJsonObject {
                            put("role", "user")
                            putJsonArray("parts") {
                                item.results.forEach { r ->
                                    addJsonObject {
                                        putJsonObject("functionResponse") {
                                            if (!r.callId.startsWith("gcall_")) put("id", r.callId)
                                            put("name", r.name)
                                            putJsonObject("response") { put("result", r.content) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val tools = buildJsonArray {
                if (functions.isNotEmpty()) addJsonObject {
                    putJsonArray("functionDeclarations") {
                        functions.forEach { t ->
                            addJsonObject {
                                put("name", t.name)
                                put("description", t.description)
                                put("parameters", t.parameters)
                            }
                        }
                    }
                }
                if (search) addJsonObject { putJsonObject("googleSearch") {} }
            }
            if (tools.isNotEmpty()) put("tools", tools)
            putJsonObject("generationConfig") {
                put("maxOutputTokens", req.maxTokens)
                if (req.effort != Effort.DEFAULT) putJsonObject("thinkingConfig") {
                    if (isGemini3(req.model)) {
                        put("thinkingLevel", if (req.effort == Effort.OFF || req.effort == Effort.LOW) "low" else "high")
                    } else {
                        val off = if (req.model.contains("pro")) 128 else 0
                        put("thinkingBudget", if (req.effort == Effort.OFF) off else Caps.budget(req.effort))
                    }
                    put("includeThoughts", req.effort != Effort.OFF)
                }
            }
        }
        return Request.Builder()
            .url(Http.joinUrl(p.baseUrl, "models/${req.model}:streamGenerateContent?alt=sse"))
            .credentialHeader("x-goog-api-key", p.apiKey)
            .header("Accept", "text/event-stream")
            .post(body.toString().toRequestBody(Http.JSON_MEDIA))
            .build()
    }

    override fun newParser(req: LlmRequest): StreamParser = Parser()

    private class Parser : StreamParser {
        override var terminal = false
            private set
        /** 回传用的 parts：思考摘要不回传；带签名的 part 原样保留 */
        private val parts = mutableListOf<JsonObject>()
        private val text = StringBuilder()
        private val calls = mutableListOf<LlmEvent.ToolCall>()
        private val queries = mutableSetOf<String>()
        private var stop = "STOP"

        private fun flushText() {
            if (text.isNotEmpty()) {
                parts += buildJsonObject { put("text", text.toString()) }
                text.setLength(0)
            }
        }

        override fun onEvent(ev: SseEvent): List<LlmEvent> {
            val o = parseObj(ev.data) ?: return emptyList()
            o.obj("error")?.let { throw LlmException(it.str("message") ?: it.toString()) }
            val out = mutableListOf<LlmEvent>()
            o.obj("usageMetadata")?.let { u ->
                out += LlmEvent.Usage(
                    u.int("promptTokenCount") ?: 0, (u.int("candidatesTokenCount") ?: 0) + (u.int("thoughtsTokenCount") ?: 0),
                    u.int("cachedContentTokenCount") ?: 0,
                )
            }
            val cand = o.arr("candidates")?.objects()?.firstOrNull() ?: return out
            cand.str("finishReason")?.let { stop = it; terminal = true }
            cand.obj("content")?.arr("parts")?.objects()?.forEach { part ->
                val t = part.str("text")
                val fc = part.obj("functionCall")
                when {
                    fc != null -> {
                        flushText()
                        parts += part
                        val id = fc.str("id") ?: "gcall_${calls.size}"
                        calls += LlmEvent.ToolCall(id, fc.str("name").orEmpty(), (fc["args"] ?: JsonObject(emptyMap())).toString())
                    }
                    t != null && part.bool("thought") == true -> out += LlmEvent.Reasoning(t)
                    t != null -> {
                        if (part.containsKey("thoughtSignature")) {
                            flushText()
                            parts += part
                        } else {
                            text.append(t)
                        }
                        out += LlmEvent.Text(t)
                    }
                }
            }
            cand.obj("groundingMetadata")?.let { g ->
                g.arr("webSearchQueries")?.forEach { q ->
                    val s = (q as? JsonPrimitive)?.content
                    if (!s.isNullOrBlank() && queries.add(s)) {
                        out += LlmEvent.SearchStarted(s)
                        out += LlmEvent.SearchQuery(s)
                    }
                }
                g.arr("groundingChunks")?.objects()?.mapNotNull { c ->
                    val w = c.obj("web") ?: return@mapNotNull null
                    w.str("uri")?.let { Source(w.str("title") ?: it, it) }
                }?.takeIf { it.isNotEmpty() }?.let { out += LlmEvent.Sources(it) }
            }
            return out
        }

        override fun finish(): List<LlmEvent> {
            if (!terminal) throw LlmException("连接提前结束，回答可能不完整", retryable = true)
            checkFinish(stop, calls.isNotEmpty())
            flushText()
            val out = mutableListOf<LlmEvent>()
            out += calls
            val raw = buildJsonObject {
                put("role", "model")
                put("parts", JsonArray(parts.toList()))
            }
            out += LlmEvent.Completed(raw, if (calls.isNotEmpty()) "tool_calls" else stop)
            return out
        }
    }

    override fun modelsRequest(p: ProviderConfig): Request = Request.Builder()
        .url(Http.joinUrl(p.baseUrl, "models?pageSize=200"))
        .credentialHeader("x-goog-api-key", p.apiKey)
        .get()
        .build()

    override fun parseModels(body: String): List<String> =
        parseObj(body)?.arr("models")?.objects().orEmpty()
            .filter { m -> m.arr("supportedGenerationMethods")?.any { (it as? JsonPrimitive)?.content == "generateContent" } != false }
            .mapNotNull { it.str("name")?.removePrefix("models/") }
            .sorted()
}
