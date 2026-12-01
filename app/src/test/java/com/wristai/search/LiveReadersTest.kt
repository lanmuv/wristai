package com.wristai.search

import com.wristai.agent.tools.FetchUrlTool
import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.SearchEngine
import com.wristai.data.settings.SearchSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 真实调用 Tavily / Exa 的搜索和抓取；只在设置了环境变量时运行 */
class LiveReadersTest {
    private val tavily = System.getenv("TAVILY_API_KEY").orEmpty()
    private val exa = System.getenv("EXA_API_KEY").orEmpty()
    private val page = "https://www.qbitai.com/"

    @Test
    fun tavily() = runBlocking {
        assumeTrue(tavily.isNotBlank())
        val out = FetchUrlTool.tavilyExtract(page, tavily)
        println("Tavily extract: ${out?.summary} ${out?.content?.take(120)}")
        assertTrue(out != null && out.content.length > 200)
        val s = AppSettings(providers = emptyList(), search = SearchSettings(engine = SearchEngine.TAVILY, keys = mapOf("TAVILY" to tavily)))
        val r = SearchClient.searchAny(s, "英伟达 H20 最新消息")
        println("Tavily search: ${r.results.size} ${r.results.firstOrNull()?.title}")
        assertTrue(r.results.isNotEmpty())
    }

    @Test
    fun exa() = runBlocking {
        assumeTrue(exa.isNotBlank())
        val out = FetchUrlTool.exaContents(page, exa)
        println("Exa contents: ${out?.summary} ${out?.content?.take(120)}")
        assertTrue(out != null && out.content.length > 200)
        // 选中的 DeepSeek 没配置：自动改用 Exa
        val s = AppSettings(providers = emptyList(), search = SearchSettings(engine = SearchEngine.DEEPSEEK, keys = mapOf("EXA" to exa)))
        val r = SearchClient.searchAny(s, "英伟达 H20 最新消息")
        println("Exa search via fallback: ${r.engine} ${r.results.size} ${r.results.firstOrNull()?.title}")
        assertTrue(r.engine == SearchEngine.EXA && r.results.isNotEmpty())
    }
}
