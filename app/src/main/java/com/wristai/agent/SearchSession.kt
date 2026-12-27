package com.wristai.agent

import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.Protocol
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.SearchMode
import com.wristai.data.settings.Vendor
import com.wristai.llm.AnthropicAdapter
import com.wristai.llm.Caps
import com.wristai.llm.HistMsg
import com.wristai.llm.LlmEvent
import com.wristai.llm.LlmException
import com.wristai.llm.LlmRequest
import com.wristai.search.SearchClient
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap

/** 每条回答的联网策略。切换只重试当前模型请求，不重放之前已执行过的客户端工具。 */
internal class SearchSession(
    private val s: AppSettings,
    private val provider: ProviderConfig,
    history: List<HistMsg>,
) {
    private val deepSeek = provider.vendor == Vendor.DEEPSEEK && provider.protocol == Protocol.ANTHROPIC
    private val key = Triple(provider.id, provider.baseUrl, s.model)
    private val configured = SearchClient.configured(s)
    private var access = searchAccess(s.search.mode, Caps.nativeSearch(provider), configured)
    private var legacy = deepSeek && key in legacyOnly
    private var history = history
    /** 中途换成了客户端搜索：这条回答里的原生搜索块不能再回传 */
    var failedOver = false
        private set
    /** 接口拒收了原样回传的历史（签名过期等） */
    var replayRejected = false
        private set
    val client get() = access.client
    val native get() = access.native

    fun tools(): List<AgentTool> = if (Caps.supportsFunctions(provider.protocol, s.model, native)) {
        ToolRegistry.enabled(s, client)
    } else emptyList()

    fun label(tools: List<AgentTool>): String? = when {
        client -> SearchClient.active(s)?.label
        !native -> null
        deepSeek && AnthropicAdapter.useDeepSeekWebTools(provider, s.model, legacy, tools.isNotEmpty()) ->
            "DeepSeek 联网搜索，能自己打开网页、读取用户消息里的链接"
        else -> Caps.nativeSearchName(provider)
    }

    suspend fun request(
        make: () -> LlmRequest,
        retry: (String) -> Unit,
        send: suspend (LlmRequest) -> LlmEvent.Completed,
    ): LlmEvent.Completed {
        val rejectedBefore = replayRejected
        while (true) {
            currentCoroutineContext().ensureActive()
            val req = make().copy(history = history, legacyWeb = legacy)
            val canSwitch = deepSeek && req.nativeSearch && s.search.mode == SearchMode.AUTO && configured
            try {
                val done = send(req)
                if (!canSwitch || !done.searchFailed) return done
            } catch (e: LlmException) {
                if (!deepSeek) throw e
                val message = e.message.orEmpty().lowercase()
                val named = "deepseek_web_search" in message || "deepseek_read_url" in message ||
                    "server-side tool" in message || "server_tool_use" in message
                if (req.nativeSearch && AnthropicAdapter.useDeepSeekWebTools(req) && e.httpCode == 400 &&
                    named && unsupported.any { it in message }
                ) {
                    legacyOnly.add(key)
                    legacy = true
                    retry("已切换到 DeepSeek 兼容搜索")
                    continue
                }
                // 模型名写错之类的，换什么方式重发都没用
                if (e.httpCode == 400 && "model" in message && "exist" in message) throw e
                if (e.httpCode == 400 && history.any { it.replay != null }) {
                    // 签名过期、密钥轮换等情况下仍有完整的纯文本后备。
                    history = history.map { it.copy(replay = null) }
                    replayRejected = true
                    retry("改用历史搜索摘要")
                    continue
                }
                val webError = named || "web_search" in message || "web search" in message
                if (!canSwitch || (e.httpCode != 400 && !webError) || e.httpCode == 401 || e.truncated) throw e
            }
            access = SearchAccess(native = false, client = true)
            failedOver = true
            // 去掉原始消息之后仍然失败，说明问题出在联网上，存着的原始消息没有坏（之前的请求已经确认坏了的除外）
            replayRejected = rejectedBefore
            history = history.map { it.copy(replay = null) }
            retry("DeepSeek 原生联网不可用，改用客户端搜索")
        }
    }

    fun instruction(): String = if (failedOver) "\n原生联网不可用。需要搜索时请调用客户端 web_search 获取结果后再回答。" else ""

    companion object {
        // 只记录明确的能力拒绝，网络错误、历史块错误和鉴权失败均不污染能力缓存。
        private val legacyOnly = ConcurrentHashMap.newKeySet<Triple<String, String, String>>()
        private val unsupported = listOf("unavailable", "not available", "not support", "unsupported", "does not support", "不支持", "不可用")
    }
}
