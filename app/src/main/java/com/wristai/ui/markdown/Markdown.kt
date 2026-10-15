package com.wristai.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Text
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors

@Immutable
sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Paragraph(val text: String) : MdBlock
    data class Code(val lang: String, val code: String) : MdBlock
    data class Quote(val text: String) : MdBlock
    data class Item(val marker: String, val indent: Int, val text: String) : MdBlock
    data class Table(val rows: List<List<String>>) : MdBlock
    data object Rule : MdBlock
}

object MdParser {
    private val heading = Regex("^(#{1,6})\\s+(.*)$")
    private val bullet = Regex("^(\\s*)([-*+])\\s+(.*)$")
    private val ordered = Regex("^(\\s*)(\\d{1,3})[.)]\\s+(.*)$")
    private val rule = Regex("^\\s{0,3}([-*_])(\\s*\\1){2,}\\s*$")
    private val tableSep = Regex("^\\s*\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?\\s*$")

    fun parse(src: String): List<MdBlock> {
        val lines = src.replace("\r\n", "\n").split('\n')
        val out = mutableListOf<MdBlock>()
        val para = StringBuilder()
        fun flushPara() {
            if (para.isNotBlank()) out += MdBlock.Paragraph(para.toString().trimEnd())
            para.setLength(0)
        }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()
            when {
                trimmed.startsWith("```") || trimmed.startsWith("~~~") -> {
                    flushPara()
                    val fence = trimmed.take(3)
                    val lang = trimmed.drop(3).trim()
                    val code = StringBuilder()
                    i++
                    while (i < lines.size && !lines[i].trimStart().startsWith(fence)) {
                        if (code.isNotEmpty()) code.append('\n')
                        code.append(lines[i])
                        i++
                    }
                    out += MdBlock.Code(lang, code.toString())
                }
                line.isBlank() -> flushPara()
                heading.matches(trimmed) -> {
                    flushPara()
                    val m = heading.find(trimmed)!!
                    out += MdBlock.Heading(m.groupValues[1].length, m.groupValues[2].trim().trimEnd('#').trim())
                }
                rule.matches(line) -> {
                    flushPara()
                    out += MdBlock.Rule
                }
                trimmed.startsWith(">") -> {
                    flushPara()
                    val q = StringBuilder()
                    while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                        if (q.isNotEmpty()) q.append('\n')
                        q.append(lines[i].trimStart().removePrefix(">").removePrefix(">").trimStart())
                        i++
                    }
                    out += MdBlock.Quote(q.toString())
                    continue
                }
                bullet.matches(line) -> {
                    flushPara()
                    val m = bullet.find(line)!!
                    var text = m.groupValues[3]
                    var marker = "•"
                    when {
                        text.startsWith("[ ] ") -> { marker = "☐"; text = text.drop(4) }
                        text.startsWith("[x] ", ignoreCase = true) -> { marker = "☑"; text = text.drop(4) }
                    }
                    out += MdBlock.Item(marker, m.groupValues[1].length / 2, text)
                }
                ordered.matches(line) -> {
                    flushPara()
                    val m = ordered.find(line)!!
                    out += MdBlock.Item("${m.groupValues[2]}.", m.groupValues[1].length / 2, m.groupValues[3])
                }
                trimmed.startsWith("|") && i + 1 < lines.size && tableSep.matches(lines[i + 1]) -> {
                    flushPara()
                    val rows = mutableListOf<List<String>>()
                    rows += cells(line)
                    i += 2
                    while (i < lines.size && lines[i].trimStart().startsWith("|")) {
                        rows += cells(lines[i])
                        i++
                    }
                    out += MdBlock.Table(rows)
                    continue
                }
                else -> {
                    if (para.isNotEmpty()) para.append('\n')
                    para.append(line.trimEnd())
                }
            }
            i++
        }
        flushPara()
        return out
    }

    private fun cells(line: String) = line.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim() }
}

/** 行内样式：**粗体**、*斜体*、~~删除线~~、`代码`、[链接](url)、裸网址 */
object MdInline {
    private val urlRegex = Regex("https?://[\\w\\-._~:/?#\\[\\]@!$&'()*+,;=%]+")

    fun render(text: String, accent: Color, codeBg: Color): AnnotatedString = buildAnnotatedString {
        var i = 0
        val n = text.length
        val plain = StringBuilder()
        fun flush() {
            if (plain.isNotEmpty()) {
                append(plain.toString())
                plain.setLength(0)
            }
        }
        while (i < n) {
            val c = text[i]
            // 转义
            if (c == '\\' && i + 1 < n && text[i + 1] in "\\`*_{}[]()#+-.!~|>") {
                plain.append(text[i + 1]); i += 2; continue
            }
            if (c == '`') {
                val ticks = if (text.startsWith("``", i)) 2 else 1
                val end = text.indexOf("`".repeat(ticks), i + ticks)
                if (end > i) {
                    flush()
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg, color = Color(0xFFE6E6E6))) {
                        append(text.substring(i + ticks, end).trim())
                    }
                    i = end + ticks
                    continue
                }
            }
            if (text.startsWith("***", i)) {
                val end = text.indexOf("***", i + 3)
                if (end > i + 3) {
                    flush()
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)) {
                        append(render(text.substring(i + 3, end), accent, codeBg))
                    }
                    i = end + 3
                    continue
                }
            }
            if (text.startsWith("**", i) || text.startsWith("__", i)) {
                val mark = text.substring(i, i + 2)
                val end = text.indexOf(mark, i + 2)
                if (end > i + 2) {
                    flush()
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = Color.White)) {
                        append(render(text.substring(i + 2, end), accent, codeBg))
                    }
                    i = end + 2
                    continue
                }
            }
            if (text.startsWith("~~", i)) {
                val end = text.indexOf("~~", i + 2)
                if (end > i + 2) {
                    flush()
                    withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                        append(render(text.substring(i + 2, end), accent, codeBg))
                    }
                    i = end + 2
                    continue
                }
            }
            if (c == '*' && i + 1 < n && text[i + 1] != ' ') {
                val end = text.indexOf('*', i + 1)
                if (end > i + 1 && text[end - 1] != ' ') {
                    flush()
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        append(render(text.substring(i + 1, end), accent, codeBg))
                    }
                    i = end + 1
                    continue
                }
            }
            if (c == '!' && i + 1 < n && text[i + 1] == '[') {
                // 图片：小屏不加载，显示为链接
                val close = text.indexOf("](", i + 2)
                val end = if (close > 0) text.indexOf(')', close + 2) else -1
                if (close > 0 && end > close) {
                    flush()
                    val label = text.substring(i + 2, close).ifBlank { "图片" }
                    link("🖼 $label", text.substring(close + 2, end), accent)
                    i = end + 1
                    continue
                }
            }
            if (c == '[') {
                val close = text.indexOf("](", i + 1)
                val end = if (close > 0) text.indexOf(')', close + 2) else -1
                if (close > 0 && end > close && !text.substring(i + 1, close).contains('\n')) {
                    flush()
                    link(text.substring(i + 1, close), text.substring(close + 2, end).trim(), accent)
                    i = end + 1
                    continue
                }
            }
            if (c == 'h' && (text.startsWith("http://", i) || text.startsWith("https://", i))) {
                val m = urlRegex.find(text, i)
                if (m != null && m.range.first == i) {
                    flush()
                    val url = m.value.trimEnd('.', ',', ')', '。', '，')
                    link(url, url, accent)
                    i += url.length
                    continue
                }
            }
            plain.append(c)
            i++
        }
        flush()
    }

    private fun AnnotatedString.Builder.link(label: String, url: String, accent: Color) {
        if (url.startsWith("http://") || url.startsWith("https://")) {
            withLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(color = accent, textDecoration = TextDecoration.Underline)))) {
                append(label)
            }
        } else {
            withStyle(SpanStyle(color = accent)) { append(label) }
        }
    }
}

@Composable
fun Markdown(text: String, modifier: Modifier = Modifier, fontSize: Int = 14, color: Color = Color.White) {
    val blocks = remember(text) { MdParser.parse(text) }
    val accent = LocalPalette.current.accent
    val codeBg = Color(0xFF2A2E35)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        blocks.forEach { b ->
            when (b) {
                is MdBlock.Heading -> Text(
                    remember(b) { MdInline.render(b.text, accent, codeBg) },
                    fontSize = (fontSize + when (b.level) { 1 -> 4; 2 -> 3; 3 -> 2; else -> 1 }).sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier.padding(top = 2.dp),
                )
                is MdBlock.Paragraph -> Text(
                    remember(b) { MdInline.render(b.text, accent, codeBg) },
                    fontSize = fontSize.sp,
                    color = color,
                    lineHeight = (fontSize * 1.45).sp,
                )
                is MdBlock.Item -> Row(Modifier.padding(start = (b.indent * 10).dp)) {
                    Text(
                        b.marker,
                        fontSize = fontSize.sp,
                        color = accent,
                        modifier = Modifier.width(if (b.marker.length > 2) 22.dp else 14.dp),
                    )
                    Text(
                        remember(b) { MdInline.render(b.text, accent, codeBg) },
                        fontSize = fontSize.sp,
                        color = color,
                        lineHeight = (fontSize * 1.4).sp,
                    )
                }
                is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
                    Box(
                        Modifier
                            .width(3.dp)
                            .fillMaxHeight()
                            .background(accent.copy(alpha = 0.6f)),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        remember(b) { MdInline.render(b.text, accent, codeBg) },
                        fontSize = fontSize.sp,
                        color = WColors.textDim,
                        lineHeight = (fontSize * 1.4).sp,
                    )
                }
                is MdBlock.Code -> Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(codeBg)
                        .horizontalScroll(rememberScrollState())
                        .padding(8.dp),
                ) {
                    Text(b.code, fontFamily = FontFamily.Monospace, fontSize = (fontSize - 2).sp, color = Color(0xFFE6E6E6), softWrap = false)
                }
                is MdBlock.Table -> Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(codeBg)
                        .horizontalScroll(rememberScrollState())
                        .padding(6.dp),
                ) {
                    b.rows.forEachIndexed { r, row ->
                        Text(
                            remember(row) { MdInline.render(row.joinToString("  │  "), accent, codeBg) },
                            fontSize = (fontSize - 2).sp,
                            fontWeight = if (r == 0) FontWeight.Bold else FontWeight.Normal,
                            softWrap = false,
                        )
                    }
                }
                MdBlock.Rule -> Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .height(1.dp)
                        .background(WColors.divider),
                )
            }
        }
    }
}
