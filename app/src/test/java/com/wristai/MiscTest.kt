package com.wristai

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import com.wristai.agent.Step
import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.Effort
import com.wristai.data.settings.Presets
import com.wristai.data.settings.SearchSettings
import com.wristai.data.settings.VoiceSettings
import com.wristai.voice.DeepSeekVoice
import com.wristai.data.settings.SearchEngine
import com.wristai.data.settings.Vendor
import com.wristai.llm.OpenAiChatAdapter
import com.wristai.llm.parseObj
import com.wristai.search.SearchClient
import com.wristai.ui.chat.Process
import com.wristai.ui.markdown.MdBlock
import com.wristai.ui.markdown.MdInline
import com.wristai.ui.markdown.MdParser
import com.wristai.ui.markdown.Tex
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
        assertEquals(MdBlock.Item("◦", 1, "b"), b[3])
        assertEquals(MdBlock.Item("1.", 0, "one"), b[4])
        assertEquals(MdBlock.Quote(listOf(MdBlock.Paragraph("引用"))), b[5])
        assertEquals(MdBlock.Code("kotlin", "val x = 1"), b[6])
        assertEquals(MdBlock.Table(listOf(listOf("a", "b"), listOf("1", "2")), listOf(TextAlign.Start, TextAlign.Start)), b[7])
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
    fun markdownExtras() {
        val md = "标题\n===\n看图：![猫](https://a.com/c.png) 结束\n\n$$\n\\frac{1}{2}\n$$\n- 第一项\n  续行\n\n| 名 | 值 |\n|:--|--:|\n| a | 1 |\n> - 引用里的列表"
        val b = MdParser.parse(md)
        assertEquals(MdBlock.Heading(1, "标题"), b[0])
        assertEquals(MdBlock.Paragraph("看图："), b[1])
        assertEquals(MdBlock.Image("猫", "https://a.com/c.png"), b[2])
        assertEquals(MdBlock.Paragraph("结束"), b[3])
        assertEquals(MdBlock.Math("\\frac{1}{2}"), b[4])
        assertEquals(MdBlock.Item("•", 0, "第一项\n续行"), b[5])
        val t = b[6] as MdBlock.Table
        assertEquals(listOf(listOf("名", "值"), listOf("a", "1")), t.rows)
        assertEquals(listOf(TextAlign.Start, TextAlign.End), t.aligns)
        assertEquals(MdBlock.Quote(listOf(MdBlock.Item("•", 0, "引用里的列表"))), b[7])
    }

    @Test
    fun htmlImagesAndCentering() {
        val md = "<p align=\"center\">\n  <img src=\"https://a.com/logo.png\" alt=\"Logo\" width=\"200\">\n</p>\n\n" +
            "<p align=\"center\">居中文字</p>\n\n" +
            "[![徽章](https://img.shields.io/x.svg)](https://github.com/x)\n\n" +
            "<a href=\"https://b.com\">链接</a> 和 `<p>` 代码"
        val b = MdParser.parse(md)
        assertEquals(MdBlock.Image("Logo", "https://a.com/logo.png", 200), b[0])
        assertEquals(MdBlock.Paragraph("居中文字", center = true), b[1])
        assertEquals(MdBlock.Image("徽章", "https://img.shields.io/x.svg"), b[2])
        assertEquals(MdBlock.Paragraph("[链接](https://b.com) 和 `<p>` 代码"), b[3])
        assertEquals(4, b.size)
    }

    @Test
    fun processTimelineSlicesThinkingSegments() {
        val steps = listOf(
            Step("think", "think", "思考", len = 3, ms = 2000),
            Step("tool", "fetch_url", "读取 a.com", "完成", text = "结果", ms = 1500),
            Step("think", "think", "思考", len = 2, ms = 900),
        )
        val items = Process.items(steps, "想一想再想", 0, streaming = false, thinkingNow = false, showReasoning = true)
        assertEquals(listOf("think", "tool", "think"), items.map { it.kind })
        assertEquals("想一想", items[0].text)
        assertEquals("再想", items[2].text)
        assertEquals("读取 a.com · 完成 · 1.5s", items[1].title)
        assertEquals("思考 2 段 · 1 次工具 · 共 4 秒", Process.summary(items, 0))
        // 关闭「显示思考过程」只剩工具
        assertEquals(listOf("tool"), Process.items(steps, "想一想再想", 0, false, false, showReasoning = false).map { it.kind })
        // 老消息：没有思考步骤，整段 reasoning 放最前
        val legacy = Process.items(listOf(Step("search", "native", "搜索：x", "完成")), "旧思考", 3000, false, false, true)
        assertEquals(listOf("think", "search"), legacy.map { it.kind })
        assertEquals("已思考 3 秒", legacy[0].title)
        // 生成中：最后一段思考是进行中
        val live = Process.items(steps, "想一想再想", 0, streaming = true, thinkingNow = true, showReasoning = true)
        assertTrue(live.last().active)
    }

    @Test
    fun texToUnicode() {
        assertEquals("1/2", Tex.toUnicode("\\frac{1}{2}"))
        assertEquals("x² + y₁ ≤ √(a+b)", Tex.toUnicode("x^2 + y_1 \\le \\sqrt{a+b}"))
        assertEquals("α × β → ∞", Tex.toUnicode("\\alpha \\times \\beta \\to \\infty"))
        assertEquals("ℝⁿ", Tex.toUnicode("\\mathbb{R}^n"))
        assertEquals("E = mc²", Tex.toUnicode("E = mc^{2}"))
        assertEquals("sin x", Tex.toUnicode("\\sin x"))
        assertEquals("(a+b)/(c-d)", Tex.toUnicode("\\frac{a+b}{c-d}"))
    }

    @Test
    fun inlineMathAndPrices() {
        val accent = Color.Cyan
        assertEquals("面积 π r²", MdInline.render("面积 \$\\pi r^2\$", accent, Color.Black).text)
        // 价格不是公式
        assertEquals("花了 \$5 和 \$10", MdInline.render("花了 \$5 和 \$10", accent, Color.Black).text)
        assertEquals("第一行\n第二行", MdInline.render("第一行<br>第二行", accent, Color.Black).text)
        assertEquals("据报道1", MdInline.render("据报道[citation:1]", accent, Color.Black).text)
        assertEquals("snake_case_name", MdInline.render("snake_case_name", accent, Color.Black).text)
    }

    @Test
    fun deepseekSearchParsing() {
        val o = parseObj("""{"results":[{"rerank_score":2.1,"title":"T","url":"https://u","snippet":"short","summary":"long summary","content":"","site_name":"新华网","date":"2026-10-17T08:00:00Z","authority":4}]}""")!!
        val r = SearchClient.parse(SearchEngine.DEEPSEEK, o).single()
        assertEquals("T", r.title)
        assertEquals("（新华网 · 2026-10-17）long summary", r.snippet)
    }

    @Test
    fun settingsMigrationSwitchesUnconfiguredBochaToDeepSeek() {
        val old = AppSettings(search = SearchSettings(engine = SearchEngine.BOCHA), v = 2).migrated()
        assertEquals(SearchEngine.DEEPSEEK, old.search.engine)
        val kept = AppSettings(search = SearchSettings(engine = SearchEngine.BOCHA, keys = mapOf("BOCHA" to "k")), v = 2).migrated()
        assertEquals(SearchEngine.BOCHA, kept.search.engine)
    }

    @Test
    fun voiceMigrationPrefersDeepSeekWhenUnconfigured() {
        val ds = Presets.providerTemplates().first { it.id == "deepseek" }.copy(apiKey = "k")
        // 默认的硅基流动没填 Key、朗读是系统默认 → 都换成 DeepSeek
        val fresh = AppSettings(providers = listOf(ds), voice = VoiceSettings(stt = "siliconflow", tts = "system"), v = 3).migrated()
        assertEquals("deepseek", fresh.voice.stt)
        assertEquals("deepseek", fresh.voice.tts)
        // 已经配好的平台保持不动
        val configured = AppSettings(
            providers = listOf(ds),
            voice = VoiceSettings(stt = "xfyun", tts = "minimax", creds = mapOf("xfyun" to mapOf("apiKey" to "a"))),
            v = 3,
        ).migrated()
        assertEquals("xfyun", configured.voice.stt)
        assertEquals("minimax", configured.voice.tts)
        assertEquals("你好世界", DeepSeekVoice.clip("你好世界"))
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
