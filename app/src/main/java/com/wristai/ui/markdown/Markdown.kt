package com.wristai.ui.markdown

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.LruCache
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Text
import com.wristai.WristApp
import com.wristai.ui.common.horizontalScrollContained
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors

@Immutable
sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    /** [center]：HTML 里用 align="center" / <center> 包起来的段落 */
    data class Paragraph(val text: String, val center: Boolean = false) : MdBlock
    data class Code(val lang: String, val code: String) : MdBlock
    data class Quote(val blocks: List<MdBlock>) : MdBlock
    data class Item(val marker: String, val indent: Int, val text: String) : MdBlock
    data class Table(val rows: List<List<String>>, val aligns: List<TextAlign>) : MdBlock
    /** [width]：HTML <img width> 指定的宽度（按 dp 处理） */
    data class Image(val alt: String, val url: String, val width: Int? = null) : MdBlock
    data class Math(val tex: String) : MdBlock
    data object Rule : MdBlock
}

object MdParser {
    private val heading = Regex("^(#{1,6})\\s+(.*)$")
    private val bullet = Regex("^(\\s*)([-*+])\\s+(.*)$")
    private val ordered = Regex("^(\\s*)(\\d{1,3})[.)]\\s+(.*)$")
    private val rule = Regex("^\\s{0,3}([-*_])(\\s*\\1){2,}\\s*$")
    private val setext1 = Regex("^\\s{0,3}=+\\s*$")
    private val setext2 = Regex("^\\s{0,3}-+\\s*$")
    private val tableSep = Regex("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?\\s*$")
    /** 标题结尾的 # 前面要有空格才是标记（「# C#」里的不是） */
    private val headingTail = Regex("(^|\\s+)#+$")

    /** ![alt](url "title")；url 可以用尖括号包起来 */
    val image = Regex("!\\[([^\\]\\n]*)]\\(\\s*<?([^)\\s>]+)>?(?:\\s+\"[^\"]*\")?\\s*\\)")

    /** [![说明](图片)](链接)：README 徽章常见写法，只显示图片 */
    private val linkedImage = Regex("\\[!\\[([^\\]\\n]*)]\\(\\s*<?([^)\\s>]+)>?(?:\\s+\"[^\"]*\")?\\s*\\)]\\([^)\\n]*\\)")
    private val htmlImg = Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val attr = Regex("([a-zA-Z-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))")
    private val anchor = Regex("<a\\b([^>]*)>(.*?)</a>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    /** 只起排版作用的 HTML 标签：去掉标签、保留里面的内容 */
    private val wrapper = Regex("</?(?:p|div|center|figure|figcaption|picture|span|section|article)(?:\\s[^>]*)?>|<source\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val centerHint = Regex("^\\s*<(?:center\\b|(?:p|div|figure)\\b[^>]*(?:align\\s*=\\s*[\"']?center|text-align\\s*:\\s*center))", RegexOption.IGNORE_CASE)

    private val cache = LruCache<String, List<MdBlock>>(120)

    /** 已完成的消息解析结果缓存起来：滑动列表时消息反复进出屏幕，不必每次重新解析 */
    fun parseCached(src: String): List<MdBlock> = cache.get(src) ?: parse(src).also { cache.put(src, it) }

    fun parse(src: String): List<MdBlock> {
        val lines = src.replace("\r\n", "\n").split('\n')
        val out = mutableListOf<MdBlock>()
        val para = StringBuilder()
        fun flushPara() {
            if (para.isNotBlank()) out += splitImages(para.toString().trimEnd())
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
                // 块级公式：$$…$$ 或 \[…\]，可以单行也可以跨多行
                trimmed.startsWith("$$") || trimmed.startsWith("\\[") -> {
                    flushPara()
                    val close = if (trimmed.startsWith("$$")) "$$" else "\\]"
                    val tex = StringBuilder()
                    var part = trimmed.drop(2)
                    var end = part.indexOf(close)
                    while (end < 0 && i + 1 < lines.size) {
                        tex.append(part).append('\n')
                        part = lines[++i]
                        end = part.indexOf(close)
                    }
                    tex.append(if (end < 0) part else part.substring(0, end))
                    if (tex.isNotBlank()) out += MdBlock.Math(tex.toString().trim())
                    // 结束标记后面还有文字（「$$x$$ 其中…」）：接着当正文，不能让公式把后面整篇都吞掉。只剩句号就不单独占一行了
                    val rest = if (end < 0) "" else part.substring(end + 2).trim()
                    if (rest.any { it !in "。.，,；;" }) para.append(rest)
                }
                line.isBlank() -> flushPara()
                // Setext 标题：上一行文字 + 下一行 === / ---
                para.isNotEmpty() && setext1.matches(line) -> {
                    out += MdBlock.Heading(1, para.toString().trim())
                    para.setLength(0)
                }
                para.isNotEmpty() && setext2.matches(line) && !para.contains('\n') -> {
                    out += MdBlock.Heading(2, para.toString().trim())
                    para.setLength(0)
                }
                heading.matches(trimmed) -> {
                    flushPara()
                    val m = heading.find(trimmed)!!
                    out += MdBlock.Heading(m.groupValues[1].length, m.groupValues[2].trim().replace(headingTail, ""))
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
                        q.append(lines[i].trimStart().removePrefix(">").removePrefix(" "))
                        i++
                    }
                    // 引用里可以再嵌列表、代码、引用
                    out += MdBlock.Quote(parse(q.toString()))
                    continue
                }
                bullet.matches(line) -> {
                    flushPara()
                    val m = bullet.find(line)!!
                    var text = m.groupValues[3]
                    val level = m.groupValues[1].replace("\t", "  ").length / 2
                    var marker = when (level) {
                        0 -> "•"
                        1 -> "◦"
                        else -> "▪"
                    }
                    when {
                        text.startsWith("[ ] ") -> { marker = "☐"; text = text.drop(4) }
                        text.startsWith("[x] ", ignoreCase = true) -> { marker = "☑"; text = text.drop(4) }
                    }
                    out += MdBlock.Item(marker, level, text)
                }
                ordered.matches(line) -> {
                    flushPara()
                    val m = ordered.find(line)!!
                    out += MdBlock.Item("${m.groupValues[2]}.", m.groupValues[1].replace("\t", "  ").length / 2, m.groupValues[3])
                }
                trimmed.startsWith("|") && i + 1 < lines.size && tableSep.matches(lines[i + 1]) -> {
                    flushPara()
                    val header = cells(line)
                    val aligns = cells(lines[i + 1]).map { c ->
                        when {
                            c.startsWith(":") && c.endsWith(":") -> TextAlign.Center
                            c.endsWith(":") -> TextAlign.End
                            else -> TextAlign.Start
                        }
                    }
                    val rows = mutableListOf(header)
                    i += 2
                    while (i < lines.size && lines[i].trimStart().startsWith("|")) {
                        rows += cells(lines[i])
                        i++
                    }
                    out += MdBlock.Table(rows, aligns)
                    continue
                }
                // 列表项的续行（紧跟在列表项后、没有空行隔开）并入该项
                para.isEmpty() && out.lastOrNull() is MdBlock.Item && i > 0 && lines[i - 1].isNotBlank() -> {
                    val last = out.removeAt(out.lastIndex) as MdBlock.Item
                    out += last.copy(text = last.text + "\n" + trimmed)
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

    /**
     * 段落里的图片单独成块（居中显示），前后文字仍是段落。
     * 同时处理模型常写的 HTML：<p align="center"><img src=… width=…></p>、<a href><img></a>、<center> 等。
     */
    private fun splitImages(raw: String): List<MdBlock> {
        var text = raw
        val center = centerHint.containsMatchIn(text)
        if (text.contains('<')) text = outsideCode(text) { seg ->
            val linked = anchor.replace(seg) { m ->
                val inner = m.groupValues[2]
                val href = attrs(m.groupValues[1])["href"]
                if (inner.contains("<img", ignoreCase = true) || href.isNullOrBlank()) inner else "[${inner.trim()}]($href)"
            }
            wrapper.replace(linked, "")
        }
        if (!text.contains("![") && !text.contains("<img", ignoreCase = true)) {
            return if (text.isBlank()) emptyList() else listOf(MdBlock.Paragraph(text.trim(), center))
        }
        // 三种写法一起找，按出现位置排序；[![…](…)](…) 内部的 ![…](…) 不重复算
        val found = (linkedImage.findAll(text).map { it.range to MdBlock.Image(it.groupValues[1].trim(), it.groupValues[2].trim()) } +
            image.findAll(text).map { it.range to MdBlock.Image(it.groupValues[1].trim(), it.groupValues[2].trim()) } +
            htmlImg.findAll(text).mapNotNull { m -> htmlImage(m.value)?.let { m.range to it } })
            .sortedWith(compareBy({ it.first.first }, { -it.first.last }))
        val out = mutableListOf<MdBlock>()
        var last = 0
        found.forEach { (range, img) ->
            if (range.first < last) return@forEach
            val before = text.substring(last, range.first).trim()
            if (before.isNotEmpty()) out += MdBlock.Paragraph(before, center)
            out += img
            last = range.last + 1
        }
        val rest = text.substring(last).trim()
        if (rest.isNotEmpty()) out += MdBlock.Paragraph(rest, center)
        return out
    }

    private fun attrs(tag: String): Map<String, String> = attr.findAll(tag).associate { m ->
        m.groupValues[1].lowercase() to (m.groups[2] ?: m.groups[3] ?: m.groups[4])!!.value
    }

    private fun htmlImage(tag: String): MdBlock.Image? {
        val a = attrs(tag)
        var src = a["src"]?.trim().orEmpty()
        if (src.isEmpty()) return null
        if (src.startsWith("//")) src = "https:$src"
        val width = a["width"]?.trim()?.removeSuffix("px")?.toIntOrNull()?.takeIf { it > 0 }
        return MdBlock.Image(a["alt"].orEmpty().trim(), src, width)
    }

    /** 只改反引号代码以外的部分（`<p>` 这种写在代码里的标签不能删） */
    private fun outsideCode(text: String, f: (String) -> String): String =
        text.split('`').mapIndexed { i, seg -> if (i % 2 == 0) f(seg) else seg }.joinToString("`")

    private fun cells(line: String) = line.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim() }
}

/**
 * 行内样式：**粗体**、*斜体*、_斜体_、~~删除线~~、==高亮==、`代码`、[链接](url)、<网址>、裸网址、
 * 行内公式 $…$ / \(…\)、<br> <sup> <sub> <b> <i> <u> 等常见 HTML、[citation:1] / [^1] 角标。
 */
object MdInline {
    private val urlRegex = Regex("https?://[\\w\\-._~:/?#\\[\\]@!$&'()*+,;=%]+")
    private val citation = Regex("^\\[(?:citation:|\\^)(\\d{1,3})]")
    private val htmlTags = mapOf(
        "b" to SpanStyle(fontWeight = FontWeight.Bold),
        "strong" to SpanStyle(fontWeight = FontWeight.Bold),
        "i" to SpanStyle(fontStyle = FontStyle.Italic),
        "em" to SpanStyle(fontStyle = FontStyle.Italic),
        "u" to SpanStyle(textDecoration = TextDecoration.Underline),
        "ins" to SpanStyle(textDecoration = TextDecoration.Underline),
        "s" to SpanStyle(textDecoration = TextDecoration.LineThrough),
        "del" to SpanStyle(textDecoration = TextDecoration.LineThrough),
        "sup" to SpanStyle(baselineShift = BaselineShift.Superscript, fontSize = 10.sp),
        "sub" to SpanStyle(baselineShift = BaselineShift.Subscript, fontSize = 10.sp),
        "small" to SpanStyle(fontSize = 11.sp),
        "kbd" to SpanStyle(fontFamily = FontFamily.Monospace),
        "code" to SpanStyle(fontFamily = FontFamily.Monospace),
        "mark" to SpanStyle(background = Color(0x55FFD54F)),
    )

    private val cache = LruCache<String, AnnotatedString>(1500)

    fun renderCached(text: String, accent: Color, codeBg: Color): AnnotatedString {
        val key = "${accent.toArgb()}|$text"
        return cache.get(key) ?: render(text, accent, codeBg).also { cache.put(key, it) }
    }

    /** $…$ 是不是公式：排除「$5 和 $10」这种价格写法 */
    private fun looksLikeMath(s: String): Boolean {
        if (s.isEmpty() || s.length > 300 || s.contains('\n')) return false
        if (s.first().isWhitespace() || s.last().isWhitespace()) return false
        return s.any { it in "\\^_{}=+<>" } || (s.length <= 3 && s.all { it.isLetter() })
    }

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
        fun math(tex: String) {
            flush()
            withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = Color(0xFFE8E0FF))) { append(Tex.toUnicode(tex)) }
        }
        while (i < n) {
            val c = text[i]
            // 行内公式 \( … \)
            if (c == '\\' && text.startsWith("\\(", i)) {
                val end = text.indexOf("\\)", i + 2)
                if (end > i) {
                    math(text.substring(i + 2, end))
                    i = end + 2
                    continue
                }
            }
            // 转义
            if (c == '\\' && i + 1 < n && text[i + 1] in "\\`*_{}[]()#+-.!~|>$<=") {
                plain.append(text[i + 1]); i += 2; continue
            }
            if (c == '$' && i + 1 < n && text[i + 1] != '$') {
                val end = text.indexOf('$', i + 1)
                if (end > i + 1 && looksLikeMath(text.substring(i + 1, end)) && !(end + 1 < n && text[end + 1].isDigit())) {
                    math(text.substring(i + 1, end))
                    i = end + 1
                    continue
                }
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
            if (c == '<') {
                val close = text.indexOf('>', i + 1)
                if (close > i) {
                    val inner = text.substring(i + 1, close)
                    // <br> / <br/>：换行
                    if (inner.trim().trimEnd('/').trim().equals("br", ignoreCase = true)) {
                        plain.append('\n'); i = close + 1; continue
                    }
                    // <https://…> 自动链接
                    if (inner.startsWith("http://") || inner.startsWith("https://")) {
                        flush(); link(inner, inner, accent); i = close + 1; continue
                    }
                    // 行内 <img>（列表、表格里）：显示成链接
                    if (inner.startsWith("img ", ignoreCase = true)) {
                        val src = Regex("src\\s*=\\s*[\"']?([^\"'\\s>]+)", RegexOption.IGNORE_CASE).find(inner)?.groupValues?.get(1)
                        if (src != null) {
                            val alt = Regex("alt\\s*=\\s*[\"']([^\"']*)", RegexOption.IGNORE_CASE).find(inner)?.groupValues?.get(1).orEmpty()
                            flush(); link("🖼 " + alt.ifBlank { "图片" }, src, accent); i = close + 1; continue
                        }
                    }
                    val tag = inner.lowercase()
                    val style = htmlTags[tag]
                    if (style != null) {
                        val endTag = "</$tag>"
                        val end = text.indexOf(endTag, close + 1, ignoreCase = true)
                        if (end > close) {
                            flush()
                            withStyle(style) { append(render(text.substring(close + 1, end), accent, codeBg)) }
                            i = end + endTag.length
                            continue
                        }
                    }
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
            if (text.startsWith("==", i)) {
                val end = text.indexOf("==", i + 2)
                if (end > i + 2 && text[i + 2] != ' ' && !text.substring(i + 2, end).contains('\n')) {
                    flush()
                    withStyle(SpanStyle(background = accent.copy(alpha = 0.3f))) {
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
            // _斜体_：两侧不能是字母数字，避免把 snake_case 当成斜体
            if (c == '_' && i + 1 < n && text[i + 1] != ' ' && (i == 0 || !text[i - 1].isLetterOrDigit())) {
                val end = text.indexOf('_', i + 1)
                if (end > i + 1 && text[end - 1] != ' ' && (end + 1 >= n || !text[end + 1].isLetterOrDigit())) {
                    flush()
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        append(render(text.substring(i + 1, end), accent, codeBg))
                    }
                    i = end + 1
                    continue
                }
            }
            if (c == '!' && i + 1 < n && text[i + 1] == '[') {
                // 列表、表格里的行内图片：显示成链接（段落里的图片已单独成块）
                val close = text.indexOf("](", i + 2)
                val end = if (close > 0) text.indexOf(')', close + 2) else -1
                if (close > 0 && end > close) {
                    flush()
                    link("🖼 " + text.substring(i + 2, close).ifBlank { "图片" }, text.substring(close + 2, end).trim(), accent)
                    i = end + 1
                    continue
                }
            }
            if (c == '[') {
                // 搜索回答里的角标 [citation:1] / 脚注 [^1]
                val cite = citation.find(text.substring(i, minOf(n, i + 16)))
                if (cite != null) {
                    flush()
                    withStyle(SpanStyle(color = accent, baselineShift = BaselineShift.Superscript, fontSize = 9.sp)) {
                        append(cite.groupValues[1])
                    }
                    i += cite.value.length
                    continue
                }
                val close = text.indexOf("](", i + 1)
                val end = if (close > 0) text.indexOf(')', close + 2) else -1
                if (close > 0 && end > close && !text.substring(i + 1, close).contains('\n')) {
                    flush()
                    link(text.substring(i + 1, close), text.substring(close + 2, end).trim().removeSurrounding("<", ">"), accent)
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

private val CodeBg = Color(0xFF2A2E35)

/**
 * 预热：在后台线程把消息解析好、行内样式渲染好放进缓存。长时间没打开后第一次滑动时，
 * 列表就不用在 UI 线程上现解析（[fresh] 为 true 时不走缓存重新跑一遍，顺便让解析代码重新编译 / 换入内存）。
 */
fun warmMarkdown(texts: List<String>, accent: Color, fresh: Boolean = false) {
    fun inlines(blocks: List<MdBlock>): List<String> = blocks.flatMap { b ->
        when (b) {
            is MdBlock.Heading -> listOf(b.text)
            is MdBlock.Paragraph -> listOf(b.text)
            is MdBlock.Item -> listOf(b.text)
            is MdBlock.Table -> b.rows.flatten()
            is MdBlock.Quote -> inlines(b.blocks)
            else -> emptyList()
        }
    }
    texts.forEach { text ->
        val blocks = if (fresh) MdParser.parse(text) else MdParser.parseCached(text)
        inlines(blocks).forEach { t ->
            if (fresh) MdInline.render(t, accent, CodeBg) else MdInline.renderCached(t, accent, CodeBg)
        }
    }
}
private val MathBg = Color(0xFF1A1D21)

/**
 * [cache]：内容已定稿（不在流式生成中）时缓存解析结果，滑动列表时不重复解析；
 * 生成中每次内容都不同，缓存只会挤掉有用的条目。
 */
@Composable
fun Markdown(text: String, modifier: Modifier = Modifier, fontSize: Int = 14, color: Color = Color.White, cache: Boolean = true) {
    val blocks = remember(text) { if (cache) MdParser.parseCached(text) else MdParser.parse(text) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        blocks.forEach { b -> MdBlockView(b, fontSize, color, cache) }
    }
}

/** 单独显示一段：聊天列表把一条回答拆成很多行，每行一段 */
@Composable
fun MarkdownBlock(block: MdBlock, cache: Boolean) = MdBlockView(block, 14, Color.White, cache)

@Composable
private fun inline(text: String, cache: Boolean): AnnotatedString {
    val accent = LocalPalette.current.accent
    return remember(text, accent) { if (cache) MdInline.renderCached(text, accent, CodeBg) else MdInline.render(text, accent, CodeBg) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MdBlockView(b: MdBlock, fontSize: Int, color: Color, cache: Boolean) {
    val accent = LocalPalette.current.accent
    when (b) {
        is MdBlock.Heading -> Text(
            inline(b.text, cache),
            fontSize = (fontSize + when (b.level) { 1 -> 4; 2 -> 3; 3 -> 2; else -> 1 }).sp,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            modifier = Modifier.padding(top = 2.dp),
        )
        is MdBlock.Paragraph -> Text(
            inline(b.text, cache),
            fontSize = fontSize.sp,
            color = color,
            lineHeight = (fontSize * 1.45).sp,
            textAlign = if (b.center) TextAlign.Center else TextAlign.Start,
            modifier = if (b.center) Modifier.fillMaxWidth() else Modifier,
        )
        is MdBlock.Item -> Row(Modifier.padding(start = (b.indent * 10).dp)) {
            Text(
                b.marker,
                fontSize = fontSize.sp,
                color = accent,
                modifier = Modifier.width(if (b.marker.length > 2) 22.dp else 14.dp),
            )
            Text(
                inline(b.text, cache),
                fontSize = fontSize.sp,
                color = color,
                lineHeight = (fontSize * 1.4).sp,
            )
        }
        // 左侧竖线直接画出来，不用 IntrinsicSize 量高度：引用里的图片、表格用了 BoxWithConstraints，不支持固有尺寸测量
        is MdBlock.Quote -> Column(
            Modifier
                .drawBehind { drawRect(accent.copy(alpha = 0.6f), Offset.Zero, Size(3.dp.toPx(), size.height)) }
                .padding(start = 9.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            b.blocks.forEach { MdBlockView(it, fontSize, WColors.textDim, cache) }
        }
        is MdBlock.Code -> {
            val ctx = LocalContext.current
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(CodeBg)
                    // 长按复制整段代码
                    .combinedClickable(onClick = {}, onLongClick = { copy(ctx, b.code) }),
            ) {
                if (b.lang.isNotBlank()) {
                    Text(
                        b.lang,
                        fontSize = 9.sp,
                        color = WColors.textFaint,
                        modifier = Modifier.padding(start = 8.dp, top = 4.dp),
                    )
                }
                Box(Modifier.fillMaxWidth()) {
                    val sc = rememberScrollState()
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScrollContained(sc)
                            .padding(horizontal = 8.dp, vertical = if (b.lang.isNotBlank()) 4.dp else 8.dp),
                    ) {
                        Text(b.code, fontFamily = FontFamily.Monospace, fontSize = (fontSize - 2).sp, color = Color(0xFFE6E6E6), softWrap = false)
                    }
                    EdgeFades(sc, CodeBg)
                }
            }
        }
        is MdBlock.Table -> MdTable(b, fontSize, cache)
        is MdBlock.Image -> MdImage(b.alt, b.url, b.width)
        is MdBlock.Math -> Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(MathBg),
        ) {
            val sc = rememberScrollState()
            Box(
                Modifier
                    .fillMaxWidth()
                    .horizontalScrollContained(sc)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    remember(b.tex) { Tex.toUnicode(b.tex) },
                    fontSize = (fontSize + 1).sp,
                    fontStyle = FontStyle.Italic,
                    color = Color(0xFFE8E0FF),
                    lineHeight = (fontSize * 1.6).sp,
                )
            }
            EdgeFades(sc, MathBg)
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

/**
 * 表格：按列对齐的网格。先用固有宽度算出每列宽度（单列最宽 150dp，超出自动换行）：
 * - 总宽不到一屏时，多出的宽度平均分给各列，铺满整行；
 * - 超过一屏时在表格内横向滑动（滑到头不会带动整页翻页），两侧渐隐提示还有内容。
 * 表头加底色，格线画在背景上。
 */
@Composable
private fun MdTable(t: MdBlock.Table, fontSize: Int, cache: Boolean) {
    val cols = t.rows.maxOf { it.size }
    val headerBg = Color(0xFF353A42)
    val line = WColors.divider
    val geo = remember(t) { TableGeometry() }
    val scroll = rememberScrollState()
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(CodeBg),
    ) {
        val available = constraints.maxWidth
        Layout(
            content = {
                t.rows.forEachIndexed { r, row ->
                    for (c in 0 until cols) {
                        Text(
                            inline(row.getOrElse(c) { "" }, cache),
                            fontSize = (fontSize - 2).sp,
                            lineHeight = ((fontSize - 2) * 1.35).sp,
                            fontWeight = if (r == 0) FontWeight.Bold else FontWeight.Normal,
                            textAlign = t.aligns.getOrElse(c) { TextAlign.Start },
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                        )
                    }
                }
            },
            modifier = Modifier
                .horizontalScrollContained(scroll)
                .drawBehind {
                    if (geo.rowY.isEmpty()) return@drawBehind
                    drawRect(headerBg, Offset.Zero, Size(geo.width.toFloat(), geo.rowY.getOrElse(1) { geo.height }.toFloat()))
                    geo.rowY.drop(1).forEach { y -> drawRect(line, Offset(0f, y.toFloat()), Size(geo.width.toFloat(), 1f)) }
                    geo.colX.drop(1).forEach { x -> drawRect(line, Offset(x.toFloat(), 0f), Size(1f, geo.height.toFloat())) }
                },
        ) { measurables, _ ->
            val maxCol = 150.dp.roundToPx()
            val minCol = 24.dp.roundToPx()
            val widths = IntArray(cols) { c ->
                t.rows.indices.maxOf { r -> measurables[r * cols + c].maxIntrinsicWidth(Constraints.Infinity) }.coerceIn(minCol, maxCol)
            }
            // 放得下：把剩余宽度平均分给各列（余数给最后一列），表格铺满整行
            val natural = widths.sum()
            if (available != Constraints.Infinity && natural < available) {
                val extra = available - natural
                for (c in 0 until cols) widths[c] += extra / cols
                widths[cols - 1] += extra % cols
            }
            val placeables = measurables.mapIndexed { idx, m ->
                val w = widths[idx % cols]
                m.measure(Constraints(minWidth = w, maxWidth = w))
            }
            val heights = IntArray(t.rows.size) { r -> (0 until cols).maxOf { c -> placeables[r * cols + c].height } }
            val colX = IntArray(cols).also { for (c in 1 until cols) it[c] = it[c - 1] + widths[c - 1] }
            val rowY = IntArray(t.rows.size).also { for (r in 1 until t.rows.size) it[r] = it[r - 1] + heights[r - 1] }
            val width = widths.sum()
            val height = heights.sum()
            geo.colX = colX.toList()
            geo.rowY = rowY.toList()
            geo.width = width
            geo.height = height
            layout(width, height) {
                placeables.forEachIndexed { idx, p -> p.place(colX[idx % cols], rowY[idx / cols]) }
            }
        }
        EdgeFades(scroll, CodeBg)
    }
}

/** 横向还能滑的一侧加一道渐隐，提示表格 / 代码没显示完 */
@Composable
private fun BoxScope.EdgeFades(scroll: ScrollState, bg: Color) {
    val w = 18.dp
    if (scroll.canScrollBackward) {
        Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterStart) {
            Box(
                Modifier
                    .width(w)
                    .fillMaxHeight()
                    .background(Brush.horizontalGradient(listOf(bg, Color.Transparent))),
            )
        }
    }
    if (scroll.canScrollForward) {
        Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterEnd) {
            Box(
                Modifier
                    .width(w)
                    .fillMaxHeight()
                    .background(Brush.horizontalGradient(listOf(Color.Transparent, bg))),
            )
        }
    }
}

/** 表格排版结果，供背景绘制使用（绘制总在排版之后，所以不需要是 Compose 状态） */
private class TableGeometry {
    var colX: List<Int> = emptyList()
    var rowY: List<Int> = emptyList()
    var width = 0
    var height = 0
}

private fun copy(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("code", text))
    WristApp.instance.engine.notify("代码已复制")
}
