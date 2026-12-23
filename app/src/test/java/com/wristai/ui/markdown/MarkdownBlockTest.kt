package com.wristai.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownBlockTest {
    private fun p(s: String) = MdParser.parse(s)

    /** 以前结束标记后面只要还有字，整篇剩下的内容都被当成公式 */
    @Test fun textAfterDisplayMathIsNotSwallowed() {
        assertEquals(listOf(MdBlock.Math("x"), MdBlock.Paragraph("其中 x 为正"), MdBlock.Paragraph("下一段")), p("$\$x$$ 其中 x 为正\n\n下一段"))
        assertEquals(listOf(MdBlock.Math("a\nb"), MdBlock.Paragraph("后文")), p("$$\na\nb$$。\n\n后文"))
        assertEquals(listOf(MdBlock.Math("x"), MdBlock.Paragraph("后文")), p("\\[\nx\n\\]，\n\n后文"))
    }

    @Test fun displayMathStillWorks() {
        assertEquals(listOf(MdBlock.Math("x^2")), p("$\$x^2$$"))
        assertEquals(listOf(MdBlock.Math("x")), p("$$\nx\n$$"))
        assertEquals(listOf(MdBlock.Math("x\ny")), p("$\$x\ny")) // 流式输出中还没写完
    }

    @Test fun singleDashTableSeparator() {
        assertTrue(p("|a|b|\n|-|:-:|\n|1|2|").single() is MdBlock.Table)
    }

    @Test fun headingKeepsTrailingSharpOfWord() {
        assertEquals(MdBlock.Heading(2, "C#"), p("## C#").single())
        assertEquals(MdBlock.Heading(2, "标题"), p("## 标题 ##").single())
    }
}
