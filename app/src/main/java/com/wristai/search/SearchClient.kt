package com.wristai.search

import com.wristai.data.settings.SearchEngine
import com.wristai.data.settings.SearchSettings
import com.wristai.llm.Http
import com.wristai.llm.LlmException
import com.wristai.llm.arr
import com.wristai.llm.obj
import com.wristai.llm.objects
import com.wristai.llm.parseObj
import com.wristai.llm.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

    fun keyOf(s: SearchSettings, e: SearchEngine = s.engine) = s.keys[e.name].orEmpty()
    fun urlOf(s: SearchSettings, e: SearchEngine = s.engine) = s.urls[e.name].orEmpty().ifBlank { e.defaultUrl }

    /** 当前选中的引擎是否已配置好（有 Key / 有地址） */
    fun configured(s: SearchSettings): Boolean =
        if (s.engine.needsKey) keyOf(s).isNotBlank() else urlOf(s).isNotBlank()

    suspend fun search(s: SearchSettings, query: String): List<SearchResult> = withContext(Dispatchers.IO) {
        val n = s.maxResults.coerceIn(1, 10)
        val key = keyOf(s)
        val url = urlOf(s)
        val req: Request = when (s.engine) {
            SearchEngine.BOCHA -> post(url, buildJsonObject {
                put("query", query)
                put("summary", true)
                put("count", n)
                put("freshness", "noLimit")
            }).header("Authorization", "Bearer $key").build()
            SearchEngine.TAVILY -> post(url, buildJsonObject {
                put("query", query)
                put("max_results", n)
                put("search_depth", "basic")
            }).header("Authorization", "Bearer $key").build()
            SearchEngine.EXA -> post(url, buildJsonObject {
                put("query", query)
                put("numResults", n)
                putJsonObject("contents") { putJsonObject("text") { put("maxCharacters", 600) } }
            }).header("x-api-key", key).build()
            SearchEngine.JINA -> Request.Builder()
                .url(url.toHttpUrlOrNull()!!.newBuilder().addQueryParameter("q", query).build())
                .header("Authorization", "Bearer $key")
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
        val body = Http.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw Http.errorOf(resp)
            resp.body?.string().orEmpty()
        }
        val o = parseObj(body) ?: return@withContext emptyList()
        parse(s.engine, o).filter { it.url.isNotBlank() }.take(n)
    }

    private fun post(url: String, body: JsonObject) = Request.Builder()
        .url(url)
        .post(body.toString().toRequestBody(Http.JSON_MEDIA))

    fun parse(e: SearchEngine, o: JsonObject): List<SearchResult> = when (e) {
        SearchEngine.BOCHA -> o.obj("data")?.obj("webPages")?.arr("value")?.objects().orEmpty().map {
            SearchResult(it.str("name").orEmpty(), it.str("url").orEmpty(), (it.str("summary") ?: it.str("snippet")).orEmpty().take(800))
        }
        SearchEngine.TAVILY -> o.arr("results")?.objects().orEmpty().map {
            SearchResult(it.str("title").orEmpty(), it.str("url").orEmpty(), it.str("content").orEmpty().take(800))
        }
        SearchEngine.EXA -> o.arr("results")?.objects().orEmpty().map {
            SearchResult(it.str("title").orEmpty(), it.str("url").orEmpty(), it.str("text").orEmpty().take(800))
        }
        SearchEngine.JINA -> o.arr("data")?.objects().orEmpty().map {
            SearchResult(it.str("title").orEmpty(), it.str("url").orEmpty(), (it.str("description") ?: it.str("content")).orEmpty().take(800))
        }
        SearchEngine.SEARXNG -> o.arr("results")?.objects().orEmpty().map {
            SearchResult(it.str("title").orEmpty(), it.str("url").orEmpty(), it.str("content").orEmpty().take(800))
        }
    }
}
