package com.wristai.llm

import com.wristai.data.settings.Effort
import com.wristai.data.settings.Presets
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 真实请求 DeepSeek（Anthropic 兼容端点 + 服务器搜索）。
 * 只在设置了环境变量 DEEPSEEK_API_KEY 时运行，平时自动跳过。
 */
class LiveDeepSeekTest {
    private val key = System.getenv("DEEPSEEK_API_KEY").orEmpty()

    @Test
    fun serverSearchReturnsSources() {
        assumeTrue(key.isNotBlank())
        val p = Presets.providerTemplates().first { it.id == "deepseek" }.copy(apiKey = key)
        val events = runBlocking {
            LlmClient.stream(
                LlmRequest(p, "deepseek-flash", "简短回答", listOf(HistMsg("user", "今天的国际新闻头条是什么？")), nativeSearch = true, effort = Effort.LOW),
            ).toList()
        }
        events.filter { it !is LlmEvent.Text && it !is LlmEvent.Reasoning }.forEach { println(it) }
        println(events.filterIsInstance<LlmEvent.Text>().joinToString("") { it.text })
        assertTrue(events.any { it is LlmEvent.SearchStarted })
        assertTrue(events.filterIsInstance<LlmEvent.Text>().isNotEmpty())
    }
}
