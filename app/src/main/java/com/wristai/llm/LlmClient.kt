package com.wristai.llm

import com.wristai.data.settings.ProviderConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

object LlmClient {
    private const val HEADERS_TIMEOUT_MS = 30_000L

    /**
     * 流式调用。OkHttp 的阻塞读放在 IO 线程，收集方取消时 awaitClose 里 cancel 掉请求，
     * 从而打断阻塞中的 socket 读。
     */
    fun stream(req: LlmRequest): Flow<LlmEvent> = callbackFlow {
        val adapter = Caps.adapter(req.provider.protocol)
        if (req.provider.apiKey.isBlank()) throw LlmException("「${req.provider.name}」还没有填写 API Key")
        val call = Http.stream.newCall(adapter.buildRequest(req))
        // 响应头看门狗：流式接口正常几秒内就返回响应头，迟迟不来多半是连接已失效，取消后交给上层重试
        val headersTimedOut = AtomicBoolean(false)
        val job = launch(Dispatchers.IO) {
            val watchdog = launch {
                delay(HEADERS_TIMEOUT_MS)
                headersTimedOut.set(true)
                call.cancel()
            }
            try {
                call.execute().use { resp ->
                    watchdog.cancel()
                    if (!resp.isSuccessful) throw Http.errorOf(resp)
                    val source = resp.body?.source() ?: throw LlmException("空响应")
                    val parser = adapter.newParser(req)
                    try {
                        source.forEachSse { ev ->
                            parser.onEvent(ev).forEach { send(it) }
                            !parser.terminal
                        }
                    } catch (e: IOException) {
                        if (call.isCanceled()) throw e
                        throw LlmException("连接中断，回答可能不完整：${e.message ?: "网络错误"}", retryable = true)
                    }
                    parser.finish().forEach { send(it) }
                }
                close()
            } catch (e: LlmException) {
                close(e)
            } catch (e: IOException) {
                close(
                    when {
                        headersTimedOut.get() -> LlmException("服务器 ${HEADERS_TIMEOUT_MS / 1000} 秒没有响应", retryable = true)
                        call.isCanceled() -> e
                        else -> LlmException("网络连接失败：${e.message ?: e.javaClass.simpleName}", retryable = true)
                    },
                )
            } catch (e: Exception) {
                close(e)
            } finally {
                watchdog.cancel()
            }
        }
        awaitClose {
            call.cancel()
            job.cancel()
        }
    }.buffer(Channel.UNLIMITED)

    /**
     * 非交互的辅助调用：收集全部正文（标题、追问、压缩等）。
     * [allowTruncated]：只取开头一部分就够用的调用（如标题），达到长度上限时返回已收到的正文
     */
    suspend fun complete(req: LlmRequest, allowTruncated: Boolean = false, onUsage: (LlmEvent.Usage) -> Unit = {}): String {
        val sb = StringBuilder()
        var completed = false
        var usage = LlmEvent.Usage(0, 0)
        try {
            stream(req).collect {
                when (it) {
                    is LlmEvent.Text -> sb.append(it.text)
                    is LlmEvent.Completed -> completed = it.stopReason.lowercase() in setOf("end_turn", "stop", "stop_sequence")
                    is LlmEvent.ToolCall -> throw LlmException("辅助调用意外返回了工具请求")
                    // 有的服务每个分片都带累计用量，取最大值
                    is LlmEvent.Usage -> usage = LlmEvent.Usage(maxOf(usage.input, it.input), maxOf(usage.output, it.output), maxOf(usage.cached, it.cached))
                    else -> Unit
                }
            }
        } catch (e: LlmException) {
            if (allowTruncated && e.truncated && sb.isNotBlank()) return sb.toString().trim()
            throw e
        } finally {
            if (usage.input > 0 || usage.output > 0) onUsage(usage)
        }
        if (!completed) throw LlmException("辅助调用未正常完成")
        return sb.toString().trim()
    }

    suspend fun listModels(p: ProviderConfig): List<String> = withContext(Dispatchers.IO) {
        val request = if (p.officialDeepSeek) {
            // DeepSeek 各个端点共用同一个模型列表接口。只对官方地址这样做：中转站的 Key 不能发给官方
            Request.Builder().url("https://api.deepseek.com/models")
                .credentialHeader("Authorization", "Bearer ${p.apiKey}").get().build()
        } else {
            Caps.adapter(p.protocol).modelsRequest(p)
        }
        Http.client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw Http.errorOf(resp)
            Caps.adapter(p.protocol).parseModels(resp.body?.string().orEmpty())
        }
    }
}
