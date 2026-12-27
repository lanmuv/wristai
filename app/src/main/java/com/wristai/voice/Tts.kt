package com.wristai.voice

import com.wristai.llm.credentialHeader
import android.util.Base64
import com.wristai.llm.Http
import com.wristai.llm.awaitUse
import com.wristai.llm.LlmException
import com.wristai.llm.int
import com.wristai.llm.obj
import com.wristai.llm.parseObj
import com.wristai.llm.secure
import com.wristai.llm.str
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.ByteArrayOutputStream
import java.util.UUID

/** 一段合成好的音频 */
class AudioClip(val bytes: ByteArray, val format: Format, val sampleRate: Int = 16000) {
    enum class Format { MP3, WAV, PCM }
}

fun interface TtsEngine {
    suspend fun synthesize(text: String): AudioClip
}

object TtsEngines {

    /** speed：1.0 为正常语速 */
    fun create(platform: String, creds: Map<String, Map<String, String>>, speed: Float): TtsEngine? {
        fun v(k: String) = VoicePlatforms.value(creds, platform, k)
        return when (platform) {
            "deepseek" -> TtsEngine { deepseek(DeepSeekVoice.key(v("apiKey")), v("voice"), it) }
            "openai" -> TtsEngine { openAi(v("baseUrl"), v("apiKey"), v("ttsModel"), v("voice"), speed, it) }
            "siliconflow" -> TtsEngine {
                val model = v("ttsModel")
                val voice = v("voice").let { if (it.contains(":")) it else "$model:$it" }
                openAi("https://api.siliconflow.cn/v1", v("apiKey"), model, voice, speed, it)
            }
            "zhipu" -> TtsEngine { zhipu(v("apiKey"), v("voice"), speed, it) }
            "dashscope" -> TtsEngine { dashscope(v("apiKey"), v("ttsModel"), v("voice"), it) }
            "volc" -> TtsEngine { volc(v("appId"), v("token"), v("cluster"), v("voice"), speed, it) }
            "minimax" -> TtsEngine { minimax(v("apiKey"), v("ttsModel"), v("voice"), speed, it) }
            "xfyun" -> TtsEngine { xfyun(v("appId"), v("apiKey"), v("apiSecret"), v("voice"), speed, it) }
            "tencent" -> TtsEngine { tencent(v("secretId"), v("secretKey"), v("voice"), speed, it) }
            "baidu" -> TtsEngine { baidu(v("apiKey"), v("secretKey"), v("voice"), speed, it) }
            else -> null
        }
    }

    private fun require(vararg values: String) {
        if (values.any { it.isBlank() }) throw LlmException("朗读服务的密钥没有填写完整（设置 → 语音）")
    }

    /** 可取消：点停止朗读时立刻中断合成请求 */
    private suspend fun <T> call(req: Request, block: (Response) -> T): T = Http.client.newCall(req).awaitUse(block)

    /** DeepSeek TTS：要 24kHz 16-bit 单声道 PCM，直接用 AudioTrack 播放，不用再解码；Markdown 由服务端过滤 */
    private suspend fun deepseek(key: String, voice: String, text: String): AudioClip {
        require(key)
        val body = buildJsonObject {
            put("text", DeepSeekVoice.clip(text))
            put("voice_id", voice.ifBlank { "stella" })
            put("format", "pcm")
        }
        return call(
            Request.Builder().url(DeepSeekVoice.TTS_URL)
                .credentialHeader("Authorization", "Bearer $key")
                .post(body.toString().toRequestBody(Http.JSON_MEDIA)).build(),
        ) { r ->
            if (!r.isSuccessful) throw Http.errorOf(r)
            val pcm = r.body!!.bytes()
            // 合成中途失败时响应会被截断，按文档视为失败；空音频也算失败
            if (pcm.size < 2) throw LlmException("DeepSeek 朗读没有返回音频")
            AudioClip(pcm, AudioClip.Format.PCM, sampleRate = 24_000)
        }
    }

    private suspend fun openAi(base: String, key: String, model: String, voice: String, speed: Float, text: String): AudioClip {
        require(key)
        val body = buildJsonObject {
            put("model", model)
            put("input", text)
            put("voice", voice)
            put("response_format", "mp3")
            put("speed", speed.toDouble())
        }
        return call(
            Request.Builder().url(Http.joinUrl(base, "audio/speech"))
                .credentialHeader("Authorization", "Bearer $key")
                .post(body.toString().toRequestBody(Http.JSON_MEDIA)).build(),
        ) { r ->
            if (!r.isSuccessful) throw Http.errorOf(r)
            AudioClip(r.body!!.bytes(), AudioClip.Format.MP3)
        }
    }

    private suspend fun zhipu(key: String, voice: String, speed: Float, text: String): AudioClip {
        require(key)
        val body = buildJsonObject {
            put("model", "glm-tts")
            put("input", text.take(1000))
            put("voice", voice)
            put("response_format", "wav")
            put("speed", speed.toDouble().coerceIn(0.5, 2.0))
        }
        return call(
            Request.Builder().url("https://open.bigmodel.cn/api/paas/v4/audio/speech")
                .credentialHeader("Authorization", "Bearer $key")
                .post(body.toString().toRequestBody(Http.JSON_MEDIA)).build(),
        ) { r ->
            if (!r.isSuccessful) throw Http.errorOf(r)
            AudioClip(r.body!!.bytes(), AudioClip.Format.WAV)
        }
    }

    private suspend fun dashscope(key: String, model: String, voice: String, text: String): AudioClip {
        require(key)
        val body = buildJsonObject {
            put("model", model)
            putJsonObject("input") {
                put("text", text.take(600))
                put("voice", voice)
                put("language_type", "Chinese")
            }
        }
        val url = call(
            Request.Builder().url("https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation")
                .credentialHeader("Authorization", "Bearer $key")
                .post(body.toString().toRequestBody(Http.JSON_MEDIA)).build(),
        ) { r ->
            if (!r.isSuccessful) throw Http.errorOf(r)
            parseObj(r.body?.string().orEmpty())?.obj("output")?.obj("audio")?.str("url")
                ?: throw LlmException("百炼没有返回音频")
        }
        // 返回的音频地址是 http://，系统禁止明文请求
        val audio = url.toHttpUrlOrNull()?.secure() ?: throw LlmException("百炼返回的音频地址无效")
        return call(Request.Builder().url(audio).build()) { r ->
            if (!r.isSuccessful) throw Http.errorOf(r)
            AudioClip(r.body!!.bytes(), AudioClip.Format.WAV)
        }
    }

    private suspend fun volc(appId: String, token: String, cluster: String, voice: String, speed: Float, text: String): AudioClip {
        require(appId, token)
        val body = buildJsonObject {
            putJsonObject("app") {
                put("appid", appId)
                put("token", token)
                put("cluster", cluster)
            }
            putJsonObject("user") { put("uid", "wristai") }
            putJsonObject("audio") {
                put("voice_type", voice)
                put("encoding", "mp3")
                put("speed_ratio", speed.toDouble().coerceIn(0.8, 2.0))
            }
            putJsonObject("request") {
                put("reqid", UUID.randomUUID().toString())
                put("text", text)
                put("operation", "query")
            }
        }
        return call(
            Request.Builder().url("https://openspeech.bytedance.com/api/v1/tts")
                .credentialHeader("Authorization", "Bearer;$token")
                .post(body.toString().toRequestBody(Http.JSON_MEDIA)).build(),
        ) { r ->
            val o = parseObj(r.body?.string().orEmpty()) ?: throw LlmException("豆包语音返回异常 HTTP ${r.code}")
            val code = o.int("code") ?: -1
            if (code != 3000) throw LlmException("豆包语音合成失败 $code：${o.str("message")}")
            AudioClip(Base64.decode(o.str("data").orEmpty(), Base64.DEFAULT), AudioClip.Format.MP3)
        }
    }

    private suspend fun minimax(key: String, model: String, voice: String, speed: Float, text: String): AudioClip {
        require(key)
        val body = buildJsonObject {
            put("model", model)
            put("text", text)
            put("stream", false)
            putJsonObject("voice_setting") {
                put("voice_id", voice)
                put("speed", speed.toDouble().coerceIn(0.5, 2.0))
            }
            putJsonObject("audio_setting") {
                put("sample_rate", 32000)
                put("format", "mp3")
                put("channel", 1)
            }
        }
        return call(
            Request.Builder().url("https://api.minimax.cn/v1/t2a_v2")
                .credentialHeader("Authorization", "Bearer $key")
                .post(body.toString().toRequestBody(Http.JSON_MEDIA)).build(),
        ) { r ->
            if (!r.isSuccessful) throw Http.errorOf(r)
            val o = parseObj(r.body?.string().orEmpty()) ?: throw LlmException("MiniMax 返回异常")
            val base = o.obj("base_resp")
            if ((base?.int("status_code") ?: 0) != 0) throw LlmException("MiniMax 合成失败：${base?.str("status_msg")}")
            val hex = o.obj("data")?.str("audio").orEmpty()
            AudioClip(hexToBytes(hex), AudioClip.Format.MP3)
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) out[i] = ((Character.digit(hex[i * 2], 16) shl 4) or Character.digit(hex[i * 2 + 1], 16)).toByte()
        return out
    }

    private suspend fun tencent(id: String, key: String, voice: String, speed: Float, text: String): AudioClip {
        require(id, key)
        // 速度映射：[-2, 6] 对应 0.6x ~ 2.5x，1.0x 为 0
        val sp = when {
            speed >= 1f -> ((speed - 1f) / 1.5f * 6f).coerceIn(0f, 6f)
            else -> ((speed - 1f) / 0.4f * 2f).coerceIn(-2f, 0f)
        }
        val payload = buildJsonObject {
            put("Text", text.take(150))
            put("SessionId", UUID.randomUUID().toString())
            put("VoiceType", voice.toLongOrNull() ?: 101001)
            put("Codec", "mp3")
            put("SampleRate", 16000)
            put("Speed", sp.toDouble())
        }.toString()
        return call(Tc3.request("tts", "tts.tencentcloudapi.com", "TextToVoice", "2019-08-23", payload, id, key, region = "ap-guangzhou")) { r ->
            val resp = parseObj(r.body?.string().orEmpty())?.obj("Response") ?: throw LlmException("腾讯云返回异常")
            resp.obj("Error")?.let { throw LlmException("腾讯云合成失败：${it.str("Message")}") }
            AudioClip(Base64.decode(resp.str("Audio").orEmpty(), Base64.DEFAULT), AudioClip.Format.MP3)
        }
    }

    private suspend fun baidu(ak: String, sk: String, voice: String, speed: Float, text: String): AudioClip {
        require(ak, sk)
        val token = withContext(Dispatchers.IO) { BaiduToken.get(ak, sk) }
        val form = FormBody.Builder()
            .add("tex", text)
            .add("tok", token)
            .add("cuid", "wristai")
            .add("ctp", "1")
            .add("lan", "zh")
            .add("spd", (speed * 5).toInt().coerceIn(0, 15).toString())
            .add("per", voice)
            .add("aue", "3")
            .build()
        return call(Request.Builder().url("https://tsn.baidu.com/text2audio").post(form).build()) { r ->
            val type = r.header("Content-Type").orEmpty()
            val bytes = r.body?.bytes() ?: ByteArray(0)
            if (!type.startsWith("audio")) {
                throw LlmException("百度合成失败：${parseObj(bytes.toString(Charsets.UTF_8))?.str("err_msg") ?: "HTTP ${r.code}"}")
            }
            AudioClip(bytes, AudioClip.Format.MP3)
        }
    }

    private suspend fun xfyun(appId: String, key: String, secret: String, voice: String, speed: Float, text: String): AudioClip {
        require(appId, key, secret)
        val done = CompletableDeferred<ByteArray>()
        val pcm = ByteArrayOutputStream()
        val url = XfAuth.url("tts-api.xfyun.cn", "/v2/tts", key, secret)
        val frame = buildJsonObject {
            putJsonObject("common") { put("app_id", appId) }
            putJsonObject("business") {
                put("aue", "raw")
                put("auf", "audio/L16;rate=16000")
                put("vcn", voice)
                put("speed", (speed * 50).toInt().coerceIn(0, 100))
                put("tte", "UTF8")
            }
            putJsonObject("data") {
                put("status", 2)
                put("text", Base64.encodeToString(text.toByteArray(), Base64.NO_WRAP))
            }
        }.toString()
        val ws = Http.client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(frame)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val o = parseObj(text) ?: return
                val code = o.int("code") ?: -1
                if (code != 0) {
                    done.completeExceptionally(LlmException("讯飞合成错误 $code：${o.str("message")}"))
                    webSocket.close(1000, null)
                    return
                }
                val data = o.obj("data") ?: return
                data.str("audio")?.takeIf { it.isNotEmpty() }?.let { pcm.write(Base64.decode(it, Base64.DEFAULT)) }
                if (data.int("status") == 2) {
                    done.complete(pcm.toByteArray())
                    webSocket.close(1000, null)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                done.completeExceptionally(LlmException("讯飞合成连接失败：${t.message}"))
            }
        })
        return try {
            AudioClip(withTimeoutOrNull(20_000) { done.await() } ?: throw LlmException("讯飞合成超时"), AudioClip.Format.PCM, 16000)
        } finally {
            ws.cancel()
        }
    }
}
