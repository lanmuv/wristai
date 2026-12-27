package com.wristai

import com.wristai.agent.Process
import com.wristai.agent.Step
import com.wristai.agent.mostlyForeign
import com.wristai.agent.translationParts
import com.wristai.data.db.UsageEntity
import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.Persona
import com.wristai.data.settings.Presets
import com.wristai.ui.settings.UsageRange
import com.wristai.ui.settings.total
import com.wristai.ui.settings.within
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class ThinkingAndUsageTest {
    @Test fun onlyForeignThinkingNeedsTranslation() {
        assertTrue(mostlyForeign("The user is asking about the weather in Hangzhou."))
        assertFalse(mostlyForeign("用户问的是 DeepSeek API 的价格，先搜索 pricing 页面再回答。"))
        assertFalse(mostlyForeign("OK, 1+1=2"))
    }

    @Test fun longThinkingIsSplitAtBoundaries() {
        assertEquals(listOf("short"), translationParts(" short "))
        val text = (1..40).joinToString("\n\n") { "Paragraph $it. " + "word ".repeat(30).trim() }
        val parts = translationParts(text, 1000)
        assertTrue(parts.all { it.length <= 1000 && it.startsWith("Paragraph") })
        assertEquals(text, parts.joinToString("\n\n"))
        assertEquals(2500, translationParts("x".repeat(2500), 1000).sumOf { it.length })
    }

    /** 译文按思考段的起点存，工具前后的两段不能混在一起 */
    @Test fun segmentsKnowWhereTheyStart() {
        val steps = listOf(Step("think", "think", "思考", len = 3), Step("tool", "t", "工具"), Step("think", "think", "思考", len = 2))
        val items = Process.items(steps, "abcde", 0, streaming = false, thinkingNow = false, showReasoning = true)
        assertEquals(listOf(0 to "abc", -1 to "", 3 to "de"), items.map { it.start to it.text })
        assertEquals(0, Process.items(emptyList(), "老消息", 0, false, false, true).single().start)
    }

    @Test fun usageRanges() {
        val today = LocalDate.of(2026, 3, 2)
        val rows = listOf(UsageEntity("2026-03-02", "a", 1, 2, 100, 50, 10), UsageEntity("2026-02-24", "a", 1, 1, 100, 0, 10), UsageEntity("2026-02-23", "b", 1, 1, 100, 0, 10))
        assertEquals(1, rows.within(UsageRange.TODAY, today).size)
        assertEquals(2, rows.within(UsageRange.WEEK, today).size)
        assertEquals(50L, rows.within(UsageRange.TODAY, today).total().hit)
        assertEquals(300L, rows.within(UsageRange.ALL, today).total().input)
    }

    @Test fun onlyUntouchedPersonasGetTheNewPrompt() {
        val old = Presets.OLD_PERSONAS.map { (id, prompt) -> Persona(id, id, prompt) }
        val mine = old.map { if (it.id == "coder") it.copy(prompt = "我改过的") else it }
        val out = AppSettings(personas = mine, v = 4).migrated().personas.associateBy { it.id }
        assertEquals("我改过的", out["coder"]?.prompt)
        assertEquals(Presets.defaultPersonas().first { it.id == "watch" }.prompt, out["watch"]?.prompt)
    }
}
