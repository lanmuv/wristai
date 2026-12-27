package com.wristai.llm

import com.wristai.data.settings.Effort
import com.wristai.data.settings.ProviderConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.util.Base64

/** text 始终含纯文本后备。[replay] 是这条回答当时的原始消息（协议原生格式），有它就逐字回传、不用 text。 */
data class HistMsg(
    val role: String, val text: String, val reasoning: String = "",
    val replay: JsonArray? = null,
    /** 用户消息带的图片，放在文字前面 */
    val images: List<ImagePart> = emptyList(),
)

/** 一张图片。内容用到时才读，同一条回答里多次请求只读一次 */
class ImagePart(val mime: String, private val read: () -> ByteArray) {
    val base64: String by lazy { Base64.getEncoder().encodeToString(read()) }
    val dataUrl get() = "data:$mime;base64,$base64"
}

/** 本轮工具循环中产生的条目，原样回传给同一个协议 */
sealed interface TurnItem {
    /** 协议原生格式的 assistant 消息 / 输出项 */
    data class Assistant(val raw: JsonElement) : TurnItem
    data class ToolResults(val results: List<ToolResult>) : TurnItem
}

data class ToolResult(val callId: String, val name: String, val content: String, val isError: Boolean = false)

/** 客户端工具定义（JSON Schema 参数） */
data class ToolSpec(val name: String, val description: String, val parameters: JsonObject)

data class LlmRequest(
    val provider: ProviderConfig,
    val model: String,
    val system: String,
    val history: List<HistMsg>,
    val turn: List<TurnItem> = emptyList(),
    val tools: List<ToolSpec> = emptyList(),
    val effort: Effort = Effort.DEFAULT,
    val nativeSearch: Boolean = false,
    val maxTokens: Int = 4096,
    val legacyWeb: Boolean = false,
    /** 非空：最后一轮。工具定义照常发送但禁止再调用，这句话附在工具结果后面（Claude：system 和 tools 一改，已签名的思考块就会被拒收） */
    val finalNote: String = "",
)

@Serializable
data class Source(
    val title: String,
    val url: String,
    /** 搜索结果摘要（含发布日期），界面不显示，后续对话时回传给模型 */
    val snippet: String = "",
    /** 模型回答时引用的原文片段 */
    val cited: String = "",
)

sealed interface LlmEvent {
    data class Reasoning(val text: String) : LlmEvent
    data class Text(val text: String) : LlmEvent
    /** 原生（服务端）搜索开始；query 可能稍后才知道 */
    data class SearchStarted(val query: String = "") : LlmEvent
    data class SearchQuery(val query: String) : LlmEvent
    data class Sources(val sources: List<Source>) : LlmEvent
    /** 服务端工具的一步（DeepSeek 联网：搜索 / 打开网页 / 页内查找 / 读取链接），结果稍后由 [ServerStepDone] 给出 */
    data class ServerStep(val id: String, val kind: String, val title: String) : LlmEvent
    data class ServerStepDone(
        val id: String,
        val detail: String,
        val isError: Boolean = false,
        /** 界面上展开显示的简短内容 */
        val text: String = "",
        /** 完整的明文结果（搜索摘要 / 网页正文），后续对话时回传给模型 */
        val result: String = "",
    ) : LlmEvent
    /** 模型正在写工具参数，写了 [chars] 个字。做网页要写一分钟，得让人看到在动 */
    data class ToolProgress(val name: String, val chars: Int) : LlmEvent
    data class ToolCall(val id: String, val name: String, val args: String) : LlmEvent
    /**
     * input 含缓存命中的部分；cached 是其中命中缓存的 token 数。
     * 服务端搜索在一次请求里要让模型读好几遍上下文，input 是这几遍之和：
     * [context] 是结束时真正的上下文大小，[head] / [headCached] 是第一遍（还没有搜索结果时）的输入量和命中量。
     */
    data class Usage(
        val input: Int, val output: Int, val cached: Int = 0,
        val context: Int = input, val head: Int = input, val headCached: Int = cached,
    ) : LlmEvent
    /** 本次请求结束：raw 为协议原生的 assistant 内容，供工具循环回传 */
    data class Completed(
        val raw: JsonElement, val stopReason: String,
        val searchFailed: Boolean = false,
    ) : LlmEvent
}

class LlmException(
    message: String,
    val httpCode: Int = 0,
    /** 网络错误 / 429 / 5xx 可以重试 */
    val retryable: Boolean = false,
    val truncated: Boolean = false,
) : Exception(message)
