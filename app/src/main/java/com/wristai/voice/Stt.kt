package com.wristai.voice

import com.wristai.llm.credentialHeader
import android.util.Base64
import com.wristai.llm.Http
import com.wristai.llm.LlmException
import com.wristai.llm.arr
import com.wristai.llm.awaitUse
import com.wristai.llm.int
import com.wristai.llm.obj
import com.wristai.llm.objects
import com.wristai.llm.parseObj
import com.wristai.llm.str
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.TreeMap
import java.util.UUID

/** 录完再整段识别的引擎 */
fun interface BatchStt {
    suspend fun transcribe(pcm: ByteArray): String
}

/** 边录边识别的引擎（讯飞、百炼实时） */
interface StreamingStt {
    val partial: MutableStateFlow<String>
    fun feed(chunk: ByteArray)
    suspend fun finish(): String
    fun cancel()
}

object SttEngines {

    fun batch(platform: String, creds: Map<String, Map<String, String>>): BatchStt? {
        fun v(k: String) = VoicePlatforms.value(creds, platform, k)
        return when (platform) {
            "deepseek" -> BatchStt { deepseek(DeepSeekVoice.key(v("apiKey")), it) }
            "siliconflow" -> BatchStt { openAiTranscribe("https://api.siliconflow.cn/v1", v("apiKey"), v("sttModel"), it) }
            "openai" -> BatchStt { openAiTranscribe(v("baseUrl"), v("apiKey"), v("sttModel"), it) }
            "zhipu" -> BatchStt { openAiTranscribe("https://open.bigmodel.cn/api/paas/v4", v("apiKey"), v("sttModel"), it) }
            "dashscope" -> if (DashscopeRealtimeStt.isRealtime(v("sttModel"))) null
                else BatchStt { dashscope(v("apiKey"), v("sttModel"), it) }
            "volc" -> BatchStt { volc(v("apiKey"), v("appId"), v("token"), it) }
            "tencent" -> BatchStt { tencent(v("secretId"), v("secretKey"), it) }
            "baidu" -> BatchStt { baidu(v("apiKey"), v("secretKey"), it) }
            else -> null
        }
    }

    fun streaming(platform: String, creds: Map<String, Map<String, String>>): StreamingStt? {
        fun v(k: String) = VoicePlatforms.value(creds, platform, k)
        return when (platform) {
            "xfyun" -> XfyunIat(v("appId"), v("apiKey"), v("apiSecret"))
            "dashscope" -> if (DashscopeRealtimeStt.isRealtime(v("sttModel"))) DashscopeRealtimeStt(v("apiKey"), v("sttModel").trim()) else null
            else -> null
        }
    }

    private fun require(vararg values: String) {
        if (values.any { it.isBlank() }) throw LlmException("语音识别的密钥没有填写完整（设置 → 语音）")
    }

    /** 可取消：录完点取消 / 离开页面时立刻中断上传和识别 */
    private suspend fun exec(req: Request): String =
        Http.client.newCall(req).awaitUse { resp: Response ->
            if (!resp.isSuccessful) throw Http.errorOf(resp)
            resp.body?.string().orEmpty()
        }

    /** DeepSeek ASR：整段上传 16-bit WAV，最长 120 秒（超出部分截掉） */
    private suspend fun deepseek(key: String, pcm: ByteArray): String {
        require(key)
        val maxBytes = Recorder.RATE * 2 * 119
        val clip = if (pcm.size > maxBytes) pcm.copyOf(maxBytes) else pcm
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "speech.wav", Recorder.wav(clip).toRequestBody("audio/wav".toMediaType()))
            .build()
        val text = exec(
            Request.Builder().url(DeepSeekVoice.ASR_URL)
                .credentialHeader("Authorization", "Bearer $key").post(body).build(),
        )
        return parseObj(text)?.str("text")?.trim().orEmpty()
    }

    private suspend fun openAiTranscribe(base: String, key: String, model: String, pcm: ByteArray): String {
        require(key)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart("file", "audio.wav", Recorder.wav(pcm).toRequestBody("audio/wav".toMediaType()))
            .build()
        val text = exec(
            Request.Builder().url(Http.joinUrl(base, "audio/transcriptions"))
                .credentialHeader("Authorization", "Bearer $key").post(body).build(),
        )
        return parseObj(text)?.str("text") ?: text.trim()
    }

    private suspend fun dashscope(key: String, model: String, pcm: ByteArray): String {
        require(key)
        val dataUrl = "data:audio/wav;base64," + Base64.encodeToString(Recorder.wav(pcm), Base64.NO_WRAP)
        val body = buildJsonObject {
            put("model", model)
            put("stream", false)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "input_audio")
                            putJsonObject("input_audio") { put("data", dataUrl) }
                        }
                    }
                }
            }
            putJsonObject("asr_options") { put("enable_itn", true) }
        }
        val text = exec(
            Request.Builder().url("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions")
                .credentialHeader("Authorization", "Bearer $key")
                .post(body.toString().toRequestBody(Http.JSON_MEDIA)).build(),
        )
        return parseObj(text)?.arr("choices")?.objects()?.firstOrNull()?.obj("message")?.str("content").orEmpty()
    }

    private suspend fun volc(apiKey: String, appId: String, token: String, pcm: ByteArray): String {
        if (apiKey.isBlank()) require(appId, token)
        val body = buildJsonObject {
            putJsonObject("user") { put("uid", "wristai") }
            putJsonObject("audio") { put("data", Base64.encodeToString(Recorder.wav(pcm), Base64.NO_WRAP)) }
            putJsonObject("request") { put("model_name", "bigmodel") }
        }
        val req = Request.Builder()
            .url("https://openspeech.bytedance.com/api/v3/auc/bigmodel/recognize/flash")
            .header("X-Api-Resource-Id", "volc.bigasr.auc_turbo")
            .header("X-Api-Request-Id", UUID.randomUUID().toString())
            .header("X-Api-Sequence", "-1")
            .apply {
                if (apiKey.isNotBlank()) credentialHeader("X-Api-Key", apiKey)
                else credentialHeader("X-Api-App-Key", appId).credentialHeader("X-Api-Access-Key", token)
            }
            .post(body.toString().toRequestBody(Http.JSON_MEDIA))
            .build()
        // awaitUse：取消录音时立即中断上传，不必等请求自己结束
        return Http.client.newCall(req).awaitUse { resp ->
            val status = resp.header("X-Api-Status-Code")
            val text = resp.body?.string().orEmpty()
            if (status == "20000003") return@awaitUse ""
            if (status != null && status != "20000000") {
                throw LlmException("豆包识别失败 $status：${resp.header("X-Api-Message").orEmpty()}")
            }
            if (!resp.isSuccessful) throw LlmException("HTTP ${resp.code}：${text.take(120)}")
            parseObj(text)?.obj("result")?.str("text").orEmpty()
        }
    }

    private suspend fun tencent(id: String, key: String, pcm: ByteArray): String {
        require(id, key)
        val wav = Recorder.wav(pcm)
        val payload = buildJsonObject {
            put("EngSerViceType", "16k_zh")
            put("SourceType", 1)
            put("VoiceFormat", "wav")
            put("Data", Base64.encodeToString(wav, Base64.NO_WRAP))
            put("DataLen", wav.size)
        }.toString()
        val text = exec(Tc3.request("asr", "asr.tencentcloudapi.com", "SentenceRecognition", "2019-06-14", payload, id, key))
        val r = parseObj(text)?.obj("Response") ?: throw LlmException("腾讯云返回异常")
        r.obj("Error")?.let { throw LlmException("腾讯云识别失败：${it.str("Message")}") }
        return r.str("Result").orEmpty()
    }

    private suspend fun baidu(ak: String, sk: String, pcm: ByteArray): String {
        require(ak)
        val body = buildJsonObject {
            put("format", "pcm")
            put("rate", 16000)
            put("channel", 1)
            put("cuid", "wristai")
            put("dev_pid", 1537)
            put("speech", Base64.encodeToString(pcm, Base64.NO_WRAP))
            put("len", pcm.size)
            if (sk.isNotBlank()) put("token", withContext(Dispatchers.IO) { BaiduToken.get(ak, sk) })
        }
        val req = Request.Builder().url("https://vop.baidu.com/server_api")
            .apply { if (sk.isBlank()) credentialHeader("Authorization", "Bearer $ak") }
            .post(body.toString().toRequestBody(Http.JSON_MEDIA)).build()
        val o = parseObj(exec(req)) ?: throw LlmException("百度返回异常")
        val err = o.int("err_no") ?: 0
        if (err == 3301) return "" // 音频质量差 / 没说话
        if (err != 0) throw LlmException("百度识别失败 $err：${o.str("err_msg")}")
        return o.arr("result")?.firstOrNull()?.let { (it as? JsonPrimitive)?.content }.orEmpty()
    }
}

/**
 * 讯飞流式听写：WebSocket 连接后按 40ms/1280B 的实时节奏发送 PCM，
 * wpgs 动态修正实时返回中间结果，结束帧后拿终稿。
 */
class XfyunIat(private val appId: String, private val apiKey: String, private val apiSecret: String) : StreamingStt {
    override val partial = MutableStateFlow("")
    private val queue = Channel<ByteArray>(capacity = Channel.UNLIMITED)
    private val result = CompletableDeferred<String>()
    private val sn = TreeMap<Int, String>()
    private var ws: WebSocket? = null
    private var sender: Thread? = null

    init {
        if (appId.isBlank() || apiKey.isBlank() || apiSecret.isBlank()) {
            result.completeExceptionally(LlmException("讯飞的 APPID / APIKey / APISecret 没有填写完整"))
        } else {
            connect()
        }
    }

    private fun connect() {
        val url = XfAuth.url("iat-api.xfyun.cn", "/v2/iat", apiKey, apiSecret)
        ws = Http.client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sender = Thread { sendLoop(webSocket) }.apply { start() }
            }

            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                result.completeExceptionally(LlmException("讯飞连接失败：${t.message ?: response?.code}"))
            }
        })
    }

    private fun sendLoop(socket: WebSocket) {
        var first = true
        var sentMs = 0L
        val t0 = System.currentTimeMillis()
        try {
            while (true) {
                val chunk = kotlinx.coroutines.runBlocking { queue.receiveCatching().getOrNull() } ?: break
                if (chunk.isEmpty()) {
                    socket.send(frame(2, ""))
                    break
                }
                socket.send(frame(if (first) 0 else 1, Base64.encodeToString(chunk, Base64.NO_WRAP)))
                first = false
                sentMs += chunk.size / 32
                val ahead = sentMs - (System.currentTimeMillis() - t0)
                if (ahead > 120) Thread.sleep(ahead - 120)
            }
        } catch (_: Exception) {
        }
    }

    private fun frame(status: Int, audio: String): String = buildJsonObject {
        if (status == 0) {
            putJsonObject("common") { put("app_id", appId) }
            putJsonObject("business") {
                put("language", "zh_cn")
                put("domain", "iat")
                put("accent", "mandarin")
                put("eos", 3000)
                put("dwa", "wpgs")
                put("ptt", 1)
            }
        }
        putJsonObject("data") {
            put("status", status)
            put("format", "audio/L16;rate=16000")
            put("encoding", "raw")
            put("audio", audio)
        }
    }.toString()

    private fun handle(text: String) {
        val root = parseObj(text) ?: return
        val code = root.int("code") ?: -1
        if (code != 0) {
            result.completeExceptionally(LlmException("讯飞错误 $code：${root.str("message")}"))
            ws?.close(1000, null)
            return
        }
        val data = root.obj("data") ?: return
        data.obj("result")?.let { r ->
            val n = r.int("sn") ?: 0
            val words = r.arr("ws")?.objects()?.joinToString("") { w ->
                w.arr("cw")?.objects()?.firstOrNull()?.str("w").orEmpty()
            }.orEmpty()
            if (r.str("pgs") == "rpl") {
                val rg = r.arr("rg")
                val a = (rg?.getOrNull(0) as? JsonPrimitive)?.content?.toIntOrNull()
                val b = (rg?.getOrNull(1) as? JsonPrimitive)?.content?.toIntOrNull()
                if (a != null && b != null) sn.keys.filter { it in a..b }.forEach { sn.remove(it) }
            }
            sn[n] = words
            partial.value = sn.values.joinToString("")
        }
        if (data.int("status") == 2) {
            result.complete(sn.values.joinToString(""))
            ws?.close(1000, null)
        }
    }

    override fun feed(chunk: ByteArray) {
        if (chunk.isNotEmpty()) queue.trySend(chunk)
    }

    override suspend fun finish(): String {
        queue.trySend(ByteArray(0))
        return try {
            withTimeoutOrNull(10_000) { result.await() } ?: throw LlmException("讯飞识别超时")
        } finally {
            queue.close()
        }
    }

    override fun cancel() {
        queue.close()
        ws?.cancel()
        if (!result.isCompleted) result.cancel()
    }
}

