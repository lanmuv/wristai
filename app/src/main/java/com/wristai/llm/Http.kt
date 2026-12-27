package com.wristai.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource
import java.util.concurrent.TimeUnit

/** 在 OkHttp 校验前拦截，避免异常文本包含密钥。 */
internal fun Request.Builder.credentialHeader(name: String, value: String): Request.Builder {
    if (value.any { it !in ' '..'~' }) throw LlmException("请检查 API Key，不能包含换行或非英文符号")
    return header(name, value)
}

object Http {
    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    /**
     * 手表经手机蓝牙共享网络，延迟高、偶发卡顿：读超时放宽到 300s（长上下文 + 深度思考时首字可能很慢），
     * 全局只用一个 client，复用连接池减少 TLS 握手耗电。
     *
     * 空闲连接只保留 20s：蓝牙代理 / NAT 会悄悄丢掉空闲连接且不发 FIN，
     * 复用这种「死连接」时请求能写出去却永远等不到回应（界面一直「思考中」）。
     */
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(5, 20, TimeUnit.SECONDS))
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /** 模型流式请求专用：HTTP/2 连接定期 ping，连接中途失效时尽快报错重试，而不是干等读超时 */
    val stream: OkHttpClient = client.newBuilder().pingInterval(15, TimeUnit.SECONDS).build()

    /** 丢弃所有空闲连接（回到前台、网络切换、重试前调用；进行中的请求不受影响） */
    fun resetConnections() {
        runCatching { client.connectionPool.evictAll() }
    }

    /** 不跟随重定向的 client（抓网页时手动校验每一跳） */
    val noRedirect: OkHttpClient = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    fun joinUrl(base: String, path: String): String = base.trimEnd('/') + "/" + path.trimStart('/')

    /** 把 HTTP 错误响应转成可读的异常（尽量取出 JSON 里的 message） */
    fun errorOf(resp: Response): LlmException {
        val body = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
        val msg = extractError(body) ?: body.take(200).ifBlank { resp.message }
        val hint = when (resp.code) {
            401, 403 -> "（API Key 无效或无权限）"
            402 -> "（余额不足）"
            404 -> "（地址或模型名错误）"
            429 -> "（请求太频繁或额度用完）"
            else -> ""
        }
        return LlmException(
            "HTTP ${resp.code}$hint：$msg",
            httpCode = resp.code,
            retryable = resp.code == 429 || resp.code >= 500,
        )
    }

    fun extractError(body: String): String? = runCatching {
        val o = json.parseToJsonElement(body)
        val obj = when (o) {
            is JsonObject -> o
            else -> (o as? kotlinx.serialization.json.JsonArray)?.firstOrNull()?.jsonObject
        } ?: return null
        val err = obj["error"]
        when (err) {
            is JsonObject -> err["message"]?.jsonPrimitive?.contentOrNull
            null -> obj["message"]?.jsonPrimitive?.contentOrNull ?: obj["msg"]?.jsonPrimitive?.contentOrNull
            else -> err.jsonPrimitive.contentOrNull
        }
    }.getOrNull()
}

/**
 * 可取消的同步请求。OkHttp 的 execute() 是阻塞调用，协程取消（点停止 / 超时）打断不了它，
 * 网站在国内连不上时会一直卡到连接 / 读超时。这里在协程被取消的瞬间 cancel 掉请求，阻塞的连接和读取立刻抛错返回。
 * [block] 在 IO 线程里处理响应（可以读响应体）。
 */
suspend fun <T> Call.awaitUse(block: (Response) -> T): T = coroutineScope {
    val call = this@awaitUse
    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            call.cancel()
        }
    }
    try {
        withContext(Dispatchers.IO) { call.execute().use(block) }
    } finally {
        watcher.cancel()
    }
}

/** 系统禁止明文 HTTP（targetSdk 28+ 默认）：标准端口的 http 地址直接改用 https，绝大多数网站都支持 */
internal fun HttpUrl.secure(): HttpUrl = if (!isHttps && port == 80) newBuilder().scheme("https").port(443).build() else this

/** 一条 SSE 事件 */
data class SseEvent(val event: String?, val data: String)

/**
 * onEvent 返回 false 时立即结束读取。逐行解析 SSE：event: / data:（可多行）/ 空行分发。
 * 有些服务结尾不带空行，读到流尾时把缓存的事件也分发出去。
 */
inline fun BufferedSource.forEachSse(onEvent: (SseEvent) -> Boolean) {
    var event: String? = null
    val data = StringBuilder()
    while (true) {
        val line = readUtf8Line() ?: break
        when {
            line.isEmpty() -> {
                if (data.isNotEmpty() && !onEvent(SseEvent(event, data.toString()))) return
                event = null
                data.setLength(0)
            }
            line.startsWith(":") -> Unit
            line.startsWith("event:") -> event = line.substring(6).trim()
            line.startsWith("data:") -> {
                if (data.isNotEmpty()) data.append('\n')
                data.append(line.substring(5).removePrefix(" "))
            }
            // 少数服务直接逐行吐 JSON（非标准 SSE）
            line.startsWith("{") -> if (!onEvent(SseEvent(null, line))) return
        }
    }
    if (data.isNotEmpty()) onEvent(SseEvent(event, data.toString()))
}
