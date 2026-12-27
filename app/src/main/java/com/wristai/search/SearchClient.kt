package com.wristai.search

import com.wristai.llm.credentialHeader
import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.SearchEngine
import com.wristai.llm.Http
import com.wristai.llm.LlmException
import com.wristai.llm.arr
import com.wristai.llm.awaitUse
import com.wristai.llm.obj
import com.wristai.llm.objects
import com.wristai.llm.parseObj
import com.wristai.llm.str
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class SearchResult(val title: String, val url: String, val snippet: String)

/** 第三方搜索引擎（模型没有原生搜索时，作为 web_search 工具提供给模型） */
object SearchClient {
    /** 单个引擎最多等多久（最多试 3 个，工具总时限见 WebSearchTool） */
    internal var engineTimeoutMs = 12_000L

    /** 搜索引擎自己的 Key；DeepSeek 没单独填时用 DeepSeek 服务商的 Key */
    fun ownKey(s: AppSettings, e: SearchEngine = s.search.engine) = s.search.keys[e.name].orEmpty()
    fun keyOf(s: AppSettings, e: SearchEngine = s.search.engine) =
        ownKey(s, e).ifBlank { if (e == SearchEngine.DEEPSEEK && official(s, e)) s.deepseekKey else "" }
    fun urlOf(s: AppSettings, e: SearchEngine = s.search.engine) = s.search.urls[e.name].orEmpty().ifBlank { e.defaultUrl }

    private fun official(s: AppSettings, e: SearchEngine): Boolean {
        val url = urlOf(s, e).toHttpUrlOrNull() ?: return false
        val default = e.defaultUrl.toHttpUrlOrNull() ?: return false
        return url.isHttps && url.host == default.host && url.port == default.port
    }

    /** 抓取只走官方接口，不能带上自建搜索的凭据。 */
    internal fun readerKey(s: AppSettings, e: SearchEngine) = if (official(s, e)) ownKey(s, e) else ""

    /** 某个引擎是否已配置好（有 Key / 有地址） */
    fun ready(s: AppSettings, e: SearchEngine): Boolean =
        if (e.needsKey) keyOf(s, e).isNotBlank() else urlOf(s, e).isNotBlank()

    /**
     * 实际能用的引擎：选中的排第一，其它填过 Key 的依次作为备用。
     * 以前只看选中的那个，没填 Key 就整个不提供搜索工具，模型只好去抓百度、必应的网页来「搜索」。
     */
    fun available(s: AppSettings): List<SearchEngine> =
        (listOf(s.search.engine) + SearchEngine.entries).distinct().filter { ready(s, it) }

    fun configured(s: AppSettings): Boolean = available(s).isNotEmpty()

    /** 当前实际生效的引擎 */
    fun active(s: AppSettings): SearchEngine? = available(s).firstOrNull()

    class Outcome(val engine: SearchEngine, val results: List<SearchResult>)

    suspend fun search(s: AppSettings, query: String): List<SearchResult> = searchAny(s, query).results

    /** 依次尝试可用的引擎（最多 3 个），出错或没结果就换下一个 */
    suspend fun searchAny(s: AppSettings, query: String): Outcome {
        val engines = available(s).take(3)
        if (engines.isEmpty()) throw LlmException("没有配置第三方搜索：在 设置 → 联网搜索 里填一个搜索引擎的 Key")
        var error: Exception? = null
        var empty: Outcome? = null
        for (e in engines) {
            try {
                // 单个引擎卡住时不能把整个工具的时间用完，否则后面的备用引擎永远轮不到
                val r = withTimeoutOrNull(engineTimeoutMs) { searchWith(s, e, query) }
                    ?: throw LlmException("${e.label} ${engineTimeoutMs / 1000} 秒没有响应")
                if (r.isNotEmpty()) return Outcome(e, r)
                if (empty == null) empty = Outcome(e, r)
            } catch (c: CancellationException) {
                throw c
            } catch (x: Exception) {
                Log.w("WristAI", "${e.label} 搜索失败，换下一个", x)
                if (error == null) error = x
            }
        }
        return empty ?: throw error!!
    }

    suspend fun searchWith(s: AppSettings, engine: SearchEngine, query: String): List<SearchResult> = withContext(Dispatchers.IO) {
        val n = s.search.maxResults.coerceIn(1, 10)
        val key = keyOf(s, engine)
        val url = urlOf(s, engine)
        val req: Request = when (engine) {
            SearchEngine.DEEPSEEK -> post(url, buildJsonObject {
                put("query", query.take(128))
                put("count", n)
            }).credentialHeader("Authorization", "Bearer $key").build()
            SearchEngine.BOCHA -> post(url, buildJsonObject {
                put("query", query)
                put("summary", true)
                put("count", n)
                put("freshness", "noLimit")
            }).credentialHeader("Authorization", "Bearer $key").build()
            SearchEngine.TAVILY -> post(url, buildJsonObject {
                put("query", query)
                put("max_results", n)
                put("search_depth", "basic")
            }).credentialHeader("Authorization", "Bearer $key").build()
            SearchEngine.EXA -> post(url, buildJsonObject {
                put("query", query)
                put("numResults", n)
                putJsonObject("contents") { putJsonObject("text") { put("maxCharacters", 1500) } }
            }).credentialHeader("x-api-key", key).build()
            SearchEngine.JINA -> Request.Builder()
                .url(url.toHttpUrlOrNull()!!.newBuilder().addQueryParameter("q", query).build())
                .credentialHeader("Authorization", "Bearer $key")
                .header("Accept", "application/json")
                .header("X-Respond-With", "no-content")
                .build()
            SearchEngine.SEARXNG -> Request.Builder()
                .url(
                    (Http.joinUrl(url, "search")).toHttpUrlOrNull()?.newBuilder()
                        ?.addQueryParameter("q", query)
                        ?.addQueryParameter("format", "json")
                        ?.addQueryParameter("language", "zh-CN")
                        ?.build() ?: throw LlmException("SearXNG 地址无效"),
                )
                .build()
        }
        val body = Http.client.newCall(req).awaitUse { resp ->
            if (!resp.isSuccessful) throw Http.errorOf(resp)
            resp.body?.string().orEmpty()
        }
        val o = parseObj(body) ?: return@withContext emptyList()
        parse(engine, o).filter { it.url.isNotBlank() }.take(n)
    }

    private fun post(url: String, body: JsonObject) = Request.Builder()
        .url(url)
        .post(body.toString().toRequestBody(Http.JSON_MEDIA))

    fun parse(e: SearchEngine, o: JsonObject): List<SearchResult> = when (e) {
        // summary 是给模型看的 600~800 字摘要，snippet 是给界面的短摘要
        SearchEngine.DEEPSEEK -> o.arr("results")?.objects().orEmpty().map {
            val date = it.str("date")?.take(10)
            val site = it.str("site_name")
            val head = listOfNotNull(site, date).joinToString(" · ")
            val body = (it.str("summary")?.takeIf { s -> s.isNotBlank() } ?: it.str("snippet")).orEmpty().take(800)
            SearchResult(it.str("title").orEmpty(), it.str("url").orEmpty(), if (head.isEmpty()) body else "（$head）$body")
        }
        SearchEngine.BOCHA -> o.obj("data")?.obj("webPages")?.arr("value")?.objects().orEmpty().map {
            SearchResult(it.str("name").orEmpty(), it.str("url").orEmpty(), (it.str("summary") ?: it.str("snippet")).orEmpty().take(800))
        }
        SearchEngine.TAVILY -> o.arr("results")?.objects().orEmpty().map {
            SearchResult(it.str("title").orEmpty(), it.str("url").orEmpty(), it.str("content").orEmpty().take(800))
        }
        SearchEngine.EXA -> o.arr("results")?.objects().orEmpty().map {
            SearchResult(it.str("title").orEmpty(), it.str("url").orEmpty(), it.str("text").orEmpty().take(1500))
        }
        SearchEngine.JINA -> o.arr("data")?.objects().orEmpty().map {
            SearchResult(it.str("title").orEmpty(), it.str("url").orEmpty(), (it.str("description") ?: it.str("content")).orEmpty().take(800))
        }
        SearchEngine.SEARXNG -> o.arr("results")?.objects().orEmpty().map {
            SearchResult(it.str("title").orEmpty(), it.str("url").orEmpty(), it.str("content").orEmpty().take(800))
        }
    }
}
