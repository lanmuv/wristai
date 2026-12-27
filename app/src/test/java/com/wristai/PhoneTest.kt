package com.wristai

import com.wristai.data.settings.AppSettings
import com.wristai.llm.LlmException
import com.wristai.ui.SharedText
import com.wristai.web.PhoneFiles
import com.wristai.web.PhoneKeys
import com.wristai.web.PhoneServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder

class PhoneTest {
    private val base = AppSettings()

    @Test fun fillingKeysChangesOnlyWhatWasFilled() {
        val s = base.copy(providers = base.providers.map { it.copy(apiKey = "old") }, search = base.search.copy(keys = mapOf("TAVILY" to "t")))
        val (out, count) = PhoneKeys.apply(s, PhoneKeys.parse("""{"p:deepseek":" sk-new ","t:glm":"g","s:BOCHA":"b","v:siliconflow:apiKey":"v","s:EXA":"  "}"""))
        assertEquals(4, count)
        assertEquals("sk-new", out.providers.first().apiKey)
        assertEquals("deepseek", out.providerId)
        assertEquals("g", out.providers.single { it.name == "智谱 GLM" }.apiKey)
        assertEquals(mapOf("TAVILY" to "t", "BOCHA" to "b"), out.search.keys)
        assertEquals("v", out.voice.creds["siliconflow"]?.get("apiKey"))
    }

    @Test fun firstKeyBecomesTheCurrentModel() {
        val out = PhoneKeys.apply(base, mapOf("t:glm" to "g")).first
        assertEquals("智谱 GLM", out.provider?.name)
        assertEquals("glm-4.6", out.model)
    }

    @Test fun badInputIsRefused() {
        assertThrows(LlmException::class.java) { PhoneKeys.apply(base, emptyMap()) }
        assertThrows(LlmException::class.java) { PhoneKeys.apply(base, mapOf("p:deepseek" to "密钥")) }
        assertThrows(LlmException::class.java) { PhoneKeys.apply(base, mapOf("x:unknown" to "a")) }
    }

    @Test fun existingKeysNeverLeaveTheWatch() {
        val s = base.copy(providers = base.providers.map { it.copy(apiKey = "sk-7f3kq9") }, search = base.search.copy(keys = mapOf("TAVILY" to "tv-7f3kq9")))
        val html = PhoneKeys.html(s)
        assertFalse(html.contains("7f3kq9"))
        assertTrue(html.contains("name=\"p:deepseek\"") && html.contains("已填写"))
    }

    private fun request(url: String, body: String? = null): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        if (body != null) {
            c.requestMethod = "POST"
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        return code to (if (code < 400) c.inputStream else c.errorStream).use { it.readBytes().decodeToString() }
    }

    @Test fun onlyTheScannedAddressWorks() {
        var got = ""
        val server = PhoneServer(InetAddress.getLoopbackAddress(), page = { PhoneFiles.html() }) { name, body ->
            got = name + "|" + body.readBytes().decodeToString()
            if (name == "坏.txt") throw LlmException("读不了") else "收到"
        }.open()
        server.use {
            val url = server.url
            assertTrue(request(url).second.contains("传给腕上AI"))
            assertEquals(404, request(url.dropLast(1) + "x").first)
            assertEquals(404, request(url.substringBeforeLast('/') + "/").first)
            assertEquals("""{"ok":true,"text":"收到"}""", request(url + "?name=" + URLEncoder.encode("笔 记.txt", "UTF-8"), "内容").second)
            assertEquals("笔 记.txt|内容", got)
            assertEquals("""{"ok":false,"text":"读不了"}""", request(url + "?name=" + URLEncoder.encode("坏.txt", "UTF-8"), "x").second)
        }
        assertThrows(java.io.IOException::class.java) { request(server.url) }
    }

    @Test fun sharedTextQuestions() {
        assertNull(SharedText.of("  "))
        assertEquals(listOf("解释", "翻译"), SharedText.of("hello")!!.questions().map { it.first })
        assertEquals(3, SharedText.of("长".repeat(100))!!.questions().size)
        val page = SharedText.of("https://example.com/a", "标题")!!
        assertEquals("总结这个网页", page.questions().single().first)
        assertEquals("讲了什么\n\n标题\nhttps://example.com/a", page.ask("讲了什么"))
    }
}
