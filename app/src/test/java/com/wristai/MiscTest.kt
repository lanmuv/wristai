package com.wristai

import com.wristai.data.settings.Effort
import com.wristai.data.settings.SearchEngine
import com.wristai.data.settings.Vendor
import com.wristai.llm.OpenAiChatAdapter
import com.wristai.llm.parseObj
import com.wristai.search.SearchClient
import com.wristai.ui.markdown.MdBlock
import com.wristai.ui.markdown.MdParser
import com.wristai.voice.SpeechText
import com.wristai.voice.Tc3
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MiscTest {
    @Test
    fun markdownBlocks() {
        val md = "# 标题\n正文**粗**\n\n- a\n  - b\n1. one\n> 引用\n```kotlin\nval x = 1\n```\n| a | b |\n|---|---|\n| 1 | 2 |\n---"
        val b = MdParser.parse(md)
        assertEquals(MdBlock.Heading(1, "标题"), b[0])
        assertEquals(MdBlock.Paragraph("正文**粗**"), b[1])
        assertEquals(MdBlock.Item("•", 0, "a"), b[2])
        assertEquals(MdBlock.Item("•", 1, "b"), b[3])
        assertEquals(MdBlock.Item("1.", 0, "one"), b[4])
        assertEquals(MdBlock.Quote("引用"), b[5])
        assertEquals(MdBlock.Code("kotlin", "val x = 1"), b[6])
        assertEquals(MdBlock.Table(listOf(listOf("a", "b"), listOf("1", "2"))), b[7])
        assertEquals(MdBlock.Rule, b[8])
    }

    @Test
    fun unclosedFenceDuringStreaming() {
        val b = MdParser.parse("看代码：\n```py\nprint(1)")
        assertEquals(MdBlock.Code("py", "print(1)"), b[1])
    }

    @Test
    fun speechTextStripsMarkdownAndSplits() {
        val plain = SpeechText.plain("## 结论\n**今天**晴。详见[链接](https://x.com)！\n```\ncode\n```")
        assertFalse(plain.contains("*"))
        assertFalse(plain.contains("https"))
        assertTrue(plain.contains("链接"))
        val parts = SpeechText.sentences("第一句话比较长一些。第二句！好。" + "很长".repeat(100))
        assertTrue(parts.all { it.length <= 240 })
        assertTrue(parts.first().startsWith("第一句"))
    }

    @Test
    fun reasoningDialects() {
        assertEquals(JsonPrimitive(false), OpenAiChatAdapter.reasoningParams(Vendor.QWEN, Effort.OFF)["enable_thinking"])
        assertEquals(JsonPrimitive("max"), OpenAiChatAdapter.reasoningParams(Vendor.DEEPSEEK, Effort.MAX)["reasoning_effort"])
        assertTrue(OpenAiChatAdapter.reasoningParams(Vendor.OPENAI, Effort.DEFAULT).isEmpty())
    }

    @Test
    fun searchResultParsing() {
        val bocha = parseObj("""{"code":200,"data":{"webPages":{"value":[{"name":"T","url":"https://u","snippet":"s","summary":"sum"}]}}}""")!!
        val r = SearchClient.parse(SearchEngine.BOCHA, bocha).single()
        assertEquals("T", r.title)
        assertEquals("sum", r.snippet)
    }

    @Test
    fun tc3AuthorizationFormat() {
        val auth = Tc3.authorization("asr", "asr.tencentcloudapi.com", "application/json; charset=utf-8", "{}", "AKID", "KEY", 1551113065)
        assertTrue(auth.startsWith("TC3-HMAC-SHA256 Credential=AKID/2019-02-25/asr/tc3_request, SignedHeaders=content-type;host, Signature="))
        assertEquals(64, auth.substringAfter("Signature=").length)
    }
}
