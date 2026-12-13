package com.wristai.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

class TexTest {
    private val samples = listOf(
        "a \\not\\in B",
        "x \\not= y",
        "\\frac{1}{2} + \\sqrt[3]{x^{2}} - \\binom{n}{k}",
        "\\begin{array}{cc} a & b \\\\ c & d \\end{array}",
        "\\mathbb{R}^n \\to \\hat{x}_{i} \\text{ok}",
        "\\color{red}{x} \\boxed{y} \\label{eq}",
    )

    /** 流式输出时公式会在任意位置被截断，每个前缀都不能抛异常 */
    @Test
    fun everyPrefixConvertsWithoutThrowing() {
        samples.forEach { full ->
            for (n in 0..full.length) Tex.convert(full.substring(0, n))
        }
    }

    @Test
    fun trailingNot() {
        assertEquals("a ¬", Tex.convert("a \\not"))
        assertEquals("a ∉ B", Tex.convert("a \\not\\in B"))
        assertEquals("x ≠ y", Tex.convert("x \\not= y"))
        assertEquals("x ≠ y", Tex.convert("x \\not = y"))
    }
}
