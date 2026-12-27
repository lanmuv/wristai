package com.wristai

import com.wristai.data.Attachment
import com.wristai.data.Attachments
import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.Presets
import com.wristai.data.settings.Protocol
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.Vendor
import com.wristai.data.settings.visionTarget
import com.wristai.llm.Caps
import com.wristai.llm.HistMsg
import com.wristai.llm.ImagePart
import com.wristai.llm.LlmException
import com.wristai.llm.LlmRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AttachmentTest {
    private fun zip(vararg entries: Pair<String, String>) = File.createTempFile("office", ".zip").apply {
        deleteOnExit()
        ZipOutputStream(outputStream()).use { z ->
            entries.forEach { (name, text) -> z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry() }
        }
    }

    @Test fun readsWordAndSlidesInOrder() {
        val word = zip("word/document.xml" to "<w:document><w:p><w:r><w:t>第一段 &amp; 甲</w:t></w:r></w:p><w:p><w:t>a</w:t><w:tab/><w:t>b</w:t></w:p></w:document>")
        assertEquals("第一段 & 甲\na\tb", Attachments.office(word))
        val slides = zip("ppt/slides/slide10.xml" to "<a:p><a:t>十</a:t></a:p>", "ppt/slides/slide2.xml" to "<a:p><a:t>二</a:t></a:p>")
        assertEquals("二\n\n\n十", Attachments.office(slides))
        assertNull(Attachments.office(zip("a.txt" to "x")))
    }

    @Test fun decodesUtf8AndGbk() {
        assertEquals("中文", Attachments.decodeText("\uFEFF中文".toByteArray()))
        assertEquals("中文内容", Attachments.decodeText("中文内容".toByteArray(charset("GB18030"))))
    }

    @Test fun namesCannotBreakOutOfTheTag() {
        assertEquals("a/file.txt".substringAfter('/'), Attachments.safeName("a/file.txt"))
        assertEquals("xy", Attachments.safeName("\"x<\n>y"))
        assertEquals("文件", Attachments.safeName("  "))
    }

    @Test fun jsonRoundTrip() {
        val items = listOf(Attachment("图", "1.jpg", image = true, note = "一只猫"), Attachment("文", "2.txt", image = false, chars = 10))
        assertEquals(items, Attachments.decode(Attachments.encode(items)))
        assertEquals("", Attachments.encode(emptyList()))
        assertEquals(emptyList<Attachment>(), Attachments.decode("坏的"))
    }

    // ---- 谁来看图

    private val deepSeek = Presets.providerTemplates().first().copy(apiKey = "k")
    private val glm = Presets.providerTemplates().first { it.id == "glm" }.copy(apiKey = "g")

    @Test fun modelsThatCannotSeeHandOverToOneThatCan() {
        val flash = AppSettings(providers = listOf(deepSeek), model = "deepseek-flash")
        assertNull(flash.visionTarget())
        assertEquals("deepseek-flash", flash.copy(model = "deepseek-v4-pro").visionTarget()?.second)
        val main = AppSettings(providers = listOf(glm), providerId = "glm", model = "glm-4.6")
        assertThrows(LlmException::class.java) { main.visionTarget() }
        assertNull(main.copy(model = "glm-4.6v-flash").visionTarget())
        // 指定了看图模型就用它
        val chosen = flash.copy(providers = listOf(deepSeek, glm)).let { it.copy(agent = it.agent.copy(visionProviderId = "glm", visionModel = "glm-4.6v")) }
        assertEquals(glm to "glm-4.6v", chosen.visionTarget())
        assertEquals("", chosen.withoutProvider("glm").agent.visionModel)
    }

    @Test fun visionModels() {
        assertTrue(Caps.canSee(Vendor.DEEPSEEK, "deepseek-flash"))
        assertFalse(Caps.canSee(Vendor.SILICONFLOW, "deepseek-ai/DeepSeek-V3.2"))
        assertFalse(Caps.canSee(Vendor.KIMI, "kimi-k2-thinking"))
        assertTrue(Caps.canSee(Vendor.OPENAI, "gpt-5"))
    }

    // ---- 各协议里图片的写法

    private fun body(p: Protocol): String {
        val provider = ProviderConfig("x", "x", Vendor.CUSTOM, p, "https://example.com/v1", "k", listOf("m"))
        val req = LlmRequest(provider, "m", "s", listOf(HistMsg("user", "这是什么", images = listOf(ImagePart("image/jpeg") { byteArrayOf(1, 2, 3) }))))
        return Buffer().also { Caps.adapter(p).buildRequest(req).body!!.writeTo(it) }.readUtf8()
    }

    @Test fun imagesInEveryProtocol() {
        val data = "AQID"
        assertTrue(body(Protocol.OPENAI_CHAT).contains("\"image_url\":{\"url\":\"data:image/jpeg;base64,$data\""))
        assertTrue(body(Protocol.OPENAI_RESPONSES).contains("\"image_url\":\"data:image/jpeg;base64,$data\""))
        assertTrue(body(Protocol.GEMINI).contains("\"data\":\"$data\""))
        assertTrue(body(Protocol.ANTHROPIC).let { it.contains("\"media_type\":\"image/jpeg\"") && it.contains("\"data\":\"$data\"") })
        Protocol.entries.forEach { assertTrue(it.name, body(it).contains("这是什么")) }
    }
}
