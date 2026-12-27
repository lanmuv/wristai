package com.wristai.agent

import com.wristai.agent.tools.FetchUrlTool
import com.wristai.agent.tools.FetchUrlTool.HostKind
import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.Presets
import com.wristai.data.settings.SearchEngine
import com.wristai.data.settings.SearchSettings
import com.wristai.llm.secure
import com.wristai.search.SearchClient
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebToolsTest {
    @Test fun classifiesHosts() {
        for (h in listOf("127.0.0.1", "10.0.0.1", "192.168.1.1", "172.16.0.1", "169.254.1.1", "100.64.0.1", "100.127.1.1", "::1", "fd12::1", "fe80::1", "0.0.0.0"))
            assertEquals(h, HostKind.PRIVATE, FetchUrlTool.hostKind(h))
        // 198.18 是代理软件的 fake-ip，不能挡
        for (h in listOf("1.1.1.1", "100.63.0.1", "100.128.0.1", "198.18.0.5", "2606:4700::1111"))
            assertEquals(h, HostKind.PUBLIC, FetchUrlTool.hostKind(h))
        assertEquals(HostKind.UNKNOWN, FetchUrlTool.hostKind("no-such-host.invalid"))
    }

    @Test fun upgradesPlainHttpOnDefaultPortOnly() {
        assertEquals("https://a.com/x?y=1", "http://a.com/x?y=1".toHttpUrl().secure().toString())
        assertEquals("http://a.com:8080/", "http://a.com:8080/".toHttpUrl().secure().toString())
        assertEquals("https://a.com/", "https://a.com/".toHttpUrl().secure().toString())
    }

    @Test fun binaryIsNotDecodedAsText() {
        assertTrue(FetchUrlTool.looksBinary("application/octet-stream", byteArrayOf(80, 75, 3, 4, 0, 0)))
        assertTrue(FetchUrlTool.looksBinary("text/html", "%PDF-1.7".toByteArray()))
        assertFalse(FetchUrlTool.looksBinary("application/json", "{\"a\":1}".toByteArray()))
        assertFalse(FetchUrlTool.looksBinary("text/plain", "ab".toByteArray(Charsets.UTF_16LE)))
    }

    @Test fun charsetFromHeaderIsHonoured() {
        val html = "<html><head><title>标题</title></head><body><p>简体中文内容</p></body></html>".toByteArray(charset("GBK"))
        assertTrue(FetchUrlTool.extract(html, "https://a.com/", "GBK").contains("简体中文内容"))
    }

    /** 空壳网页才交给网页内核：短但完整的静态网页、内容够长的网页都不用 */
    @Test fun recognisesPagesThatNeedScripts() {
        fun page(body: String) = FetchUrlTool.parse("<html><head><title>应用</title></head><body>$body</body></html>".toByteArray(), "https://a.com/", "UTF-8")
        assertTrue(page("<div id=app></div><script src=/a.js></script>").needsScript)
        assertTrue(page("<noscript>请开启 JavaScript</noscript><div id=root>加载中</div><script>run()</script>").needsScript)
        assertFalse(page("<p>很短的静态网页</p>").needsScript)
        assertFalse(page("<p>${"正文".repeat(150)}</p><script>track()</script>").needsScript)
    }

    @Test fun fallbackDistinguishesEmptyHtmlFromPartialText() {
        val shell = FetchUrlTool.Local(ToolOutput("标题：应用\n图片列表"), true, 0)
        for (out in listOf(shell.fallback(), shell.fallback("超时"))) {
            assertTrue(out.isError)
            assertTrue(out.summary.contains("未提取到正文"))
            assertTrue(out.content.contains("图片列表"))
        }
        assertTrue(shell.fallback("超时").content.contains("超时"))
        val partial = FetchUrlTool.Local(ToolOutput("短正文"), true, 3).fallback("超时")
        assertFalse(partial.isError)
        assertTrue(partial.content.contains("短正文"))
        assertTrue(partial.content.contains("超时"))
        val image = ToolOutput("图片")
        assertEquals(image, FetchUrlTool.Local(image).fallback())
    }

    /** 第一个引擎连上了但不返回：到时间就换下一个，而不是把整个工具的时间耗光 */
    @Test fun hangingEngineFallsThroughToNext() {
        val server = MockWebServer().apply { start() }
        val old = SearchClient.engineTimeoutMs
        try {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(MockResponse().setBody("""{"results":[{"title":"T","url":"https://a.com","text":"正文"}]}"""))
            SearchClient.engineTimeoutMs = 700
            val url = server.url("/").toString()
            val s = AppSettings(
                providers = emptyList(),
                search = SearchSettings(engine = SearchEngine.TAVILY, keys = mapOf("TAVILY" to "t", "EXA" to "e"), urls = mapOf("TAVILY" to url, "EXA" to url)),
            )
            val out = runBlocking { SearchClient.searchAny(s, "q") }
            assertEquals(SearchEngine.EXA, out.engine)
        } finally {
            SearchClient.engineTimeoutMs = old
            server.shutdown()
        }
    }

    /** 中转站的 Key 不能发给 DeepSeek 官方接口 */
    @Test fun relayKeyIsNotUsedForOfficialEndpoints() {
        val ds = Presets.providerTemplates().first { it.id == "deepseek" }.copy(apiKey = "relay")
        assertEquals("relay", AppSettings(providers = listOf(ds)).deepseekKey)
        for (u in listOf("https://relay.example.com/anthropic", "https://deepseek.com.evil.com", "https://notdeepseek.com", ""))
            assertEquals(u, "", AppSettings(providers = listOf(ds.copy(baseUrl = u))).deepseekKey)
    }
}
