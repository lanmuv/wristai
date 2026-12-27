package com.wristai.voice

import com.wristai.llm.credentialHeader
import android.util.Base64
import com.wristai.llm.Http
import com.wristai.llm.LlmException
import com.wristai.llm.obj
import com.wristai.llm.parseObj
import com.wristai.llm.str
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/**
 * 百炼 Qwen3-ASR 实时识别（qwen3-asr-flash-realtime），WebSocket 边说边出字。
 *
 * 用服务端 VAD 模式：服务端按停顿把一段话切成多个 item，每个 item 先不断推送
 * `…transcription.text`（text 是已确定的前缀，stash 是可能还会改的尾巴），最后给 `…completed`。
 * 说完后发 session.finish，等 session.finished，再把所有 item 的最终文字按顺序拼起来。
 */
class DashscopeRealtimeStt(
    private val apiKey: String,
    private val model: String,
    private val language: String = "zh",
    private val url: String = DEFAULT_URL,
) : StreamingStt {
    override val partial = MutableStateFlow("")
    private val result = CompletableDeferred<String>()
    private val lock = Any()

    /** item 出现的顺序 → 最终文字（completed）或当前预览（text + stash） */
    private val order = mutableListOf<String>()
    private val finals = HashMap<String, String>()
    private val previews = HashMap<String, String>()

    /** 连接建立前录到的音频先存着，连上后按顺序补发 */
    private val pending = mutableListOf<ByteArray>()
    private var opened = false
    private var finishing = false
    private var ws: WebSocket? = null

    init {
        if (apiKey.isBlank()) {
            result.completeExceptionally(LlmException("百炼的 API Key 没有填写（设置 → 语音）"))
        } else {
            connect()
        }
    }

    private fun connect() {
        val sep = if ('?' in url) '&' else '?'
        val req = Request.Builder()
            .url("$url${sep}model=$model")
            .credentialHeader("Authorization", "Bearer $apiKey")
            .header("OpenAI-Beta", "realtime=v1")
            .build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(sessionUpdate())
                synchronized(lock) {
                    opened = true
                    pending.forEach { webSocket.send(append(it)) }
                    pending.clear()
                    if (finishing) webSocket.send(event("session.finish"))
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val why = when (response?.code) {
                    401, 403 -> "API Key 无效或没有开通实时识别"
                    null -> t.message ?: t.javaClass.simpleName
                    else -> "HTTP ${response.code}"
                }
                fail("百炼实时识别连接失败：$why")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                // 服务端先关了连接：已经拿到的文字就是结果
                if (!result.isCompleted) complete()
            }
        })
    }

    private fun sessionUpdate(): String = buildJsonObject {
        put("type", "session.update")
        putJsonObject("session") {
            putJsonArray("modalities") { add("text") }
            put("input_audio_format", "pcm")
            put("sample_rate", Recorder.RATE)
            if (language.isNotBlank()) putJsonObject("input_audio_transcription") { put("language", language) }
            putJsonObject("turn_detection") {
                put("type", "server_vad")
                put("threshold", 0.0)
                // 停顿稍长一点再切段，少把一句话切碎
                put("silence_duration_ms", 800)
            }
        }
    }.toString()

    private fun append(chunk: ByteArray) = buildJsonObject {
        put("type", "input_audio_buffer.append")
        put("audio", Base64.encodeToString(chunk, Base64.NO_WRAP))
    }.toString()

    private fun event(type: String) = buildJsonObject { put("type", type) }.toString()

    private fun handle(text: String) {
        val o = parseObj(text) ?: return
        when (o.str("type")) {
            "conversation.item.input_audio_transcription.text" -> {
                val id = o.str("item_id") ?: return
                synchronized(lock) {
                    see(id)
                    previews[id] = o.str("text").orEmpty() + o.str("stash").orEmpty()
                }
                publish()
            }
            "conversation.item.input_audio_transcription.completed" -> {
                val id = o.str("item_id") ?: return
                synchronized(lock) {
                    see(id)
                    finals[id] = o.str("transcript").orEmpty()
                    previews.remove(id)
                }
                publish()
            }
            "conversation.item.input_audio_transcription.failed" -> {
                // 单段识别失败不影响其他段；全部失败时 finish 会返回空串（界面提示没听清）
                val id = o.str("item_id") ?: return
                synchronized(lock) { finals[id] = ""; previews.remove(id) }
            }
            "input_audio_buffer.speech_started", "input_audio_buffer.committed", "conversation.item.created" -> {
                val id = o.str("item_id") ?: o.obj("item")?.str("id") ?: return
                synchronized(lock) { see(id) }
            }
            "session.finished" -> {
                complete()
                ws?.close(1000, null)
            }
            "error" -> {
                val e = o.obj("error")
                fail("百炼实时识别出错：${e?.str("message") ?: e?.str("code") ?: "未知错误"}")
            }
        }
    }

    private fun see(id: String) {
        if (id !in order) order += id
    }

    /** 各段按顺序拼起来；还没有最终结果的段用它最新的预览文字（结束时也用它兜底） */
    private fun joined(): String = synchronized(lock) {
        order.joinToString("") { id -> finals[id] ?: previews[id].orEmpty() }
    }

    private fun publish() {
        partial.value = joined()
    }

    private fun complete() {
        result.complete(joined())
    }

    private fun fail(msg: String) {
        if (!result.isCompleted) result.completeExceptionally(LlmException(msg))
        ws?.cancel()
    }

    override fun feed(chunk: ByteArray) {
        if (chunk.isEmpty() || result.isCompleted) return
        synchronized(lock) {
            if (finishing) return
            if (opened) ws?.send(append(chunk)) else pending += chunk
        }
    }

    override suspend fun finish(): String {
        synchronized(lock) {
            if (!finishing) {
                finishing = true
                if (opened) ws?.send(event("session.finish"))
            }
        }
        return try {
            withTimeoutOrNull(FINISH_TIMEOUT_MS) { result.await() } ?: run {
                // 等不到 session.finished：已经有文字就用，没有才算超时
                val got = joined()
                if (got.isNotBlank()) got else throw LlmException("百炼实时识别超时")
            }
        } finally {
            ws?.cancel()
        }
    }

    override fun cancel() {
        ws?.cancel()
        if (!result.isCompleted) result.cancel()
    }

    companion object {
        const val DEFAULT_URL = "wss://dashscope.aliyuncs.com/api-ws/v1/realtime"
        private const val FINISH_TIMEOUT_MS = 10_000L

        fun isRealtime(model: String) = model.trim().endsWith("-realtime")

        /** 说话中途可能几秒没有服务端消息：关掉读超时，靠 WebSocket ping 保活 */
        private val client by lazy {
            Http.client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(15, TimeUnit.SECONDS).build()
        }
    }
}
