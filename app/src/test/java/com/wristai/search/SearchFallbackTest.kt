package com.wristai.search

import com.wristai.agent.tools.FetchUrlTool
import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.Presets
import com.wristai.data.settings.SearchEngine
import com.wristai.data.settings.SearchSettings
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class SearchFallbackTest {
    @Test
    fun unconfiguredEngineFallsBackToOthersWithKeys() {
        // 选了 DeepSeek 但没有 DeepSeek 服务商、只填了 Tavily / Exa 的 Key：以前整个不提供搜索
        val s = AppSettings(
            providers = emptyList(),
            search = SearchSettings(engine = SearchEngine.DEEPSEEK, keys = mapOf("EXA" to "e", "TAVILY" to "t")),
        )
        assertEquals(listOf(SearchEngine.TAVILY, SearchEngine.EXA), SearchClient.available(s))
        assertEquals(SearchEngine.TAVILY, SearchClient.active(s))
    }

    @Test
    fun selectedEngineComesFirst() {
        val ds = Presets.providerTemplates().first { it.id == "deepseek" }.copy(apiKey = "k")
        val s = AppSettings(
            providers = listOf(ds),
            search = SearchSettings(engine = SearchEngine.EXA, keys = mapOf("EXA" to "e")),
        )
        assertEquals(listOf(SearchEngine.EXA, SearchEngine.DEEPSEEK), SearchClient.available(s))
    }

    @Test
    fun credentialsStayOnTheirOrigin() {
        val s = AppSettings(providers = listOf(Presets.defaultProviders().first().copy(apiKey = "model")))
        val ds = SearchEngine.DEEPSEEK
        assertEquals("model", SearchClient.keyOf(s))
        okhttp3.mockwebserver.MockWebServer().use { server ->
            val custom = server.url("/").toString()
            val moved = s.copy(search = SearchSettings(urls = mapOf(ds.name to custom)))
            assertFalse(SearchClient.ready(moved, ds))
            assertEquals("", SearchClient.keyOf(moved))
            for (engine in listOf(SearchEngine.TAVILY, SearchEngine.EXA, SearchEngine.JINA)) {
                val cfg = SearchSettings(keys = mapOf(engine.name to "search"))
                assertEquals("search", SearchClient.readerKey(s.copy(search = cfg), engine))
                val other = s.copy(search = cfg.copy(urls = mapOf(engine.name to custom)))
                assertEquals("", SearchClient.readerKey(other, engine))
                assertEquals("search", SearchClient.keyOf(other, engine))
            }
        }
    }

    @Test
    fun nothingConfigured() {
        val s = AppSettings(providers = emptyList(), search = SearchSettings(engine = SearchEngine.TAVILY))
        assertFalse(SearchClient.configured(s))
        assertNull(SearchClient.active(s))
    }

    @Test
    fun recognisesSearchEngineResultPages() {
        fun q(u: String) = FetchUrlTool.searchQueryOf(u.toHttpUrl())
        assertEquals("英伟达 回归", q("https://www.baidu.com/s?wd=%E8%8B%B1%E4%BC%9F%E8%BE%BE%20%E5%9B%9E%E5%BD%92"))
        assertEquals("nvidia h20", q("https://m.baidu.com/s?word=nvidia+h20"))
        assertEquals("量子位", q("https://cn.bing.com/search?q=%E9%87%8F%E5%AD%90%E4%BD%8D&form=QBLH"))
        assertEquals("AI 新闻", q("https://www.sogou.com/web?query=AI+%E6%96%B0%E9%97%BB"))
        assertEquals("x", q("https://www.so.com/s?q=x"))
        assertEquals("x", q("https://www.google.com/search?q=x"))
        // 普通网页、搜索引擎首页不算
        assertNull(q("https://www.qbitai.com/2026/11/511757.html"))
        assertNull(q("https://www.sogou.com/"))
        assertNull(q("https://www.baidu.com/s"))
        assertNull(q("https://baike.baidu.com/item/英伟达"))
    }
}
