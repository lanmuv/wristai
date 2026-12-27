package com.wristai.llm

import com.wristai.data.settings.Effort
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.Protocol
import com.wristai.data.settings.Vendor
import okhttp3.Request

/** 协议适配器：把统一的 LlmRequest 翻译成各家 HTTP 请求，并把 SSE 流翻译回 LlmEvent */
interface ProtocolAdapter {
    fun buildRequest(req: LlmRequest): Request
    fun newParser(req: LlmRequest): StreamParser
    fun modelsRequest(p: ProviderConfig): Request
    fun parseModels(body: String): List<String>
}

interface StreamParser {
    /** 协议终止事件；不用等代理关闭 HTTP 响应。 */
    val terminal: Boolean

    /** 解析一条 SSE 事件；遇到服务端错误事件时抛 LlmException */
    fun onEvent(ev: SseEvent): List<LlmEvent>
    /** 流结束：补发累积的工具调用、用量和 Completed */
    fun finish(): List<LlmEvent>
}

/** 只在已确认正常结束后才允许发出 ToolCall，截断的参数不能执行。 */
internal fun checkFinish(reason: String, hasCalls: Boolean) {
    when (reason.lowercase()) {
        "stop", "end_turn", "stop_sequence", "pause_turn" -> Unit
        "tool_calls", "tool_use" -> if (!hasCalls) throw LlmException("工具调用不完整")
        "length", "max_tokens", "max_output_tokens" -> throw LlmException("达到输出长度上限，回答已截断", truncated = true)
        "refusal", "content_filter", "safety", "prohibited_content", "blocklist" ->
            throw LlmException("模型出于安全策略拒绝了这次回答，请换个问法或换个模型")
        else -> throw LlmException("回答未正常完成（${reason.take(64)}）")
    }
}

/** 每多写 200 个字报一次进度；短的参数一下就写完，不用报 */
internal class ArgsProgress {
    private var next = 200

    fun of(name: String, chars: Int): LlmEvent.ToolProgress? {
        if (name.isEmpty() || chars < next) return null
        next = chars + 200
        return LlmEvent.ToolProgress(name, chars)
    }
}

object Caps {
    private val glmVision = Regex("glm-[\\d.]+v")

    /** 能不能看图片。只排除确定看不了的，其余交给接口自己判断 */
    fun canSee(v: Vendor, model: String): Boolean {
        val m = model.lowercase()
        return when {
            v == Vendor.DEEPSEEK || m.startsWith("deepseek") -> "flash" in m
            v == Vendor.GLM -> glmVision.containsMatchIn(m)
            else -> "kimi-k2-" !in m
        }
    }

    fun supportsFunctions(protocol: Protocol, model: String, nativeSearch: Boolean): Boolean =
        protocol != Protocol.GEMINI || !nativeSearch || model.contains("gemini-3")

    /** 该服务商 + 协议组合是否有服务端原生联网搜索 */
    fun nativeSearch(p: ProviderConfig): Boolean = when (p.protocol) {
        Protocol.ANTHROPIC -> p.vendor == Vendor.DEEPSEEK || p.vendor == Vendor.ANTHROPIC
        // DeepSeek 的 Responses 端点会忽略 web_search（实测不执行）
        Protocol.OPENAI_RESPONSES -> p.vendor == Vendor.OPENAI || p.vendor == Vendor.DOUBAO
        Protocol.OPENAI_CHAT -> p.vendor in setOf(Vendor.QWEN, Vendor.KIMI, Vendor.GLM, Vendor.OPENROUTER)
        Protocol.GEMINI -> true
    }

    fun nativeSearchName(p: ProviderConfig): String = when {
        p.protocol == Protocol.ANTHROPIC && p.vendor == Vendor.DEEPSEEK -> "DeepSeek 联网搜索"
        p.protocol == Protocol.GEMINI -> "Google 搜索"
        p.vendor == Vendor.QWEN -> "通义联网"
        p.vendor == Vendor.KIMI -> "Kimi 联网"
        p.vendor == Vendor.GLM -> "智谱搜索"
        p.vendor == Vendor.DOUBAO -> "方舟联网"
        p.vendor == Vendor.OPENROUTER -> "OpenRouter Web"
        else -> "原生搜索"
    }

    /** 思考预算（用于按 token 预算控制思考的接口） */
    fun budget(e: Effort): Int = when (e) {
        Effort.LOW -> 1024
        Effort.MEDIUM -> 4096
        Effort.HIGH -> 8192
        Effort.MAX -> 16384
        else -> 0
    }

    /** 辅助调用（标题、追问、压缩等）能可靠关掉思考的服务商 */
    private val canDisableThinking = setOf(Vendor.DEEPSEEK, Vendor.QWEN, Vendor.GLM, Vendor.SILICONFLOW, Vendor.DOUBAO, Vendor.KIMI)

    fun auxEffort(v: Vendor): Effort = when (v) {
        in canDisableThinking, Vendor.GEMINI -> Effort.OFF
        Vendor.ANTHROPIC, Vendor.OPENAI -> Effort.LOW
        else -> Effort.DEFAULT
    }

    /** 思考关不掉时多留的输出额度：否则 40 个 token 的标题全被思考用光，什么也拿不到 */
    fun auxHeadroom(v: Vendor): Int = if (v in canDisableThinking) 0 else AUX_THINKING
    const val AUX_THINKING = 2048

    /** DeepSeek 只接受 low / high / max */
    fun deepseekEffort(e: Effort): String = when (e) {
        Effort.LOW -> "low"
        Effort.MAX -> "max"
        else -> "high"
    }

    fun openaiEffort(e: Effort): String = when (e) {
        Effort.OFF -> "none"
        Effort.LOW -> "low"
        Effort.MEDIUM -> "medium"
        else -> "high"
    }

    fun adapter(protocol: Protocol): ProtocolAdapter = when (protocol) {
        Protocol.OPENAI_CHAT -> OpenAiChatAdapter
        Protocol.OPENAI_RESPONSES -> ResponsesAdapter
        Protocol.ANTHROPIC -> AnthropicAdapter
        Protocol.GEMINI -> GeminiAdapter
    }
}
