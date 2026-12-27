package com.wristai.voice

import com.wristai.llm.credentialHeader
import android.util.Base64
import com.wristai.llm.Http
import com.wristai.llm.LlmException
import com.wristai.llm.parseObj
import com.wristai.llm.str
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal fun hmac(key: ByteArray, msg: String): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(msg.toByteArray(Charsets.UTF_8))
    }

internal fun sha256Hex(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

/** 腾讯云 API 3.0 签名（TC3-HMAC-SHA256） */
object Tc3 {
    fun request(
        service: String,
        host: String,
        action: String,
        version: String,
        payload: String,
        secretId: String,
        secretKey: String,
        region: String? = null,
        timestamp: Long = System.currentTimeMillis() / 1000,
    ): Request {
        val ct = "application/json; charset=utf-8"
        val auth = authorization(service, host, ct, payload, secretId, secretKey, timestamp)
        return Request.Builder()
            .url("https://$host/")
            .credentialHeader("Authorization", auth)
            .header("X-TC-Action", action)
            .header("X-TC-Version", version)
            .header("X-TC-Timestamp", timestamp.toString())
            .apply { if (region != null) header("X-TC-Region", region) }
            .post(payload.toRequestBody(ct.toMediaType()))
            .build()
    }

    fun authorization(
        service: String,
        host: String,
        contentType: String,
        payload: String,
        secretId: String,
        secretKey: String,
        timestamp: Long,
    ): String {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(timestamp * 1000))
        val canonical = "POST\n/\n\ncontent-type:$contentType\nhost:$host\n\ncontent-type;host\n${sha256Hex(payload)}"
        val scope = "$date/$service/tc3_request"
        val toSign = "TC3-HMAC-SHA256\n$timestamp\n$scope\n${sha256Hex(canonical)}"
        val kDate = hmac(("TC3$secretKey").toByteArray(), date)
        val kService = hmac(kDate, service)
        val kSigning = hmac(kService, "tc3_request")
        val sig = hmac(kSigning, toSign).hex()
        return "TC3-HMAC-SHA256 Credential=$secretId/$scope, SignedHeaders=content-type;host, Signature=$sig"
    }
}

/** 讯飞 WebSocket 鉴权 URL（听写 / 合成通用） */
object XfAuth {
    fun url(host: String, path: String, apiKey: String, apiSecret: String): String {
        val date = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }.format(Date())
        val origin = "host: $host\ndate: $date\nGET $path HTTP/1.1"
        val signature = Base64.encodeToString(hmac(apiSecret.toByteArray(), origin), Base64.NO_WRAP)
        val authOrigin = "api_key=\"$apiKey\", algorithm=\"hmac-sha256\", headers=\"host date request-line\", signature=\"$signature\""
        val authorization = Base64.encodeToString(authOrigin.toByteArray(), Base64.NO_WRAP)
        return "wss://$host$path?authorization=${URLEncoder.encode(authorization, "UTF-8")}" +
            "&date=${URLEncoder.encode(date, "UTF-8")}&host=$host"
    }
}

/** 百度 access_token（缓存 25 天） */
object BaiduToken {
    private var cached: Pair<String, Long>? = null
    private var cachedFor = ""

    @Synchronized
    fun get(ak: String, sk: String): String {
        val now = System.currentTimeMillis()
        cached?.let { (t, exp) -> if (cachedFor == ak && now < exp) return t }
        val req = Request.Builder()
            .url("https://aip.baidubce.com/oauth/2.0/token")
            .post(FormBody.Builder().add("grant_type", "client_credentials").add("client_id", ak).add("client_secret", sk).build())
            .build()
        val body = Http.client.newCall(req).execute().use { it.body?.string().orEmpty() }
        val o = parseObj(body) ?: throw LlmException("百度鉴权失败")
        val token = o.str("access_token") ?: throw LlmException("百度鉴权失败：${o.str("error_description") ?: body.take(100)}")
        cached = token to now + 25L * 24 * 3600 * 1000
        cachedFor = ak
        return token
    }
}
