package com.wristai.update

import com.wristai.llm.Http
import com.wristai.llm.LlmException
import com.wristai.llm.awaitUse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 版本信息和安装包从哪里取：先用 GitHub Release，取不到再用对象存储（流量有限，只作备用）。
 * 两边是同一个文件，换来源时下到一半的可以接着下。
 */
internal class UpdateSource(repo: String, private val backup: String, private val manifest: String) {
    private val releases = "https://github.com/$repo/releases"

    /** 给人看的下载页 */
    val page = "$releases/latest"

    fun manifestUrls() = listOf("$page/download/$manifest", "$backup$manifest?t=${System.currentTimeMillis()}")

    fun apkUrls(versionName: String, apk: String) = listOf("$releases/download/v$versionName/$apk", backup + apk)

    /** 读取并解析版本信息。内容不对（比如网络登录页）也换下一个来源 */
    suspend fun <T> manifest(parse: (String) -> T): T = firstWorking(manifestUrls()) { url ->
        val call = client.newCall(Request.Builder().url(url).build())
        call.timeout().timeout(20, TimeUnit.SECONDS)
        parse(call.awaitUse { r ->
            if (!r.isSuccessful) throw LlmException("读取版本信息失败 HTTP ${r.code}")
            r.body?.string().orEmpty()
        })
    }

    companion object {
        val APP = UpdateSource("lanmuv/wristai", "https://mumu.cn-nb2.rains3.com/wristai/", "latest.json")

        /** 网页内核「腕上浏览器」 */
        val ENGINE = UpdateSource("lanmuv/watch-web", "https://mumu.cn-nb2.rains3.com/wristweb/", "web.json")

        /** 断网时连接不会报错，15 秒没有数据就算断开 */
        val client: OkHttpClient by lazy {
            Http.client.newBuilder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
        }

        /** 后面还有备用地址时用。GitHub 的下载服务器有 4 个 IP，连不上时每个都要等满超时，等 10 秒就太久了 */
        fun impatient(client: OkHttpClient): OkHttpClient = client.newBuilder().connectTimeout(4, TimeUnit.SECONDS).build()
    }
}

/** 依次试每个地址，返回第一个成功的结果；都不行时抛出最后一个错误。取消时不再往下试 */
internal suspend fun <T> firstWorking(urls: List<String>, block: suspend (String) -> T): T {
    for (url in urls.dropLast(1)) {
        try {
            return block(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
        }
    }
    return block(urls.last())
}
