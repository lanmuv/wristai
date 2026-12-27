package com.wristai.web

import android.content.Context
import org.jsoup.Jsoup
import java.io.File

/** AI 做的网页，一个网页一个文件，编号就是文件名 */
object Pages {
    class Made(val id: String, val title: String, val time: Long)

    private const val KEEP = 60
    private const val MAX_CHARS = 400_000
    private val ID = Regex("p[0-9a-z]{1,12}")

    private fun dir(context: Context) = File(context.filesDir, "pages").apply { mkdirs() }
    private fun file(context: Context, id: String) = File(dir(context), "$id.html").takeIf { ID.matches(id) }

    fun read(context: Context, id: String): String? = file(context, id)?.takeIf { it.isFile }?.readText()

    /** [id] 是要改的那个网页；没有这个网页时当作新的 */
    fun save(context: Context, id: String, title: String, html: String): String {
        require(html.length <= MAX_CHARS) { "网页太大" }
        val old = file(context, id)?.takeIf { it.isFile }
        val target = old ?: File(dir(context), "p${java.lang.Long.toString(System.currentTimeMillis() / 100, 36)}.html")
        val temp = File(target.path + ".tmp")
        temp.writeText(complete(html, title))
        check(temp.renameTo(target)) { "网页没有保存" }
        dir(context).listFiles()?.filter { it.extension == "html" }?.sortedByDescending { it.lastModified() }?.drop(KEEP)?.forEach { it.delete() }
        return target.nameWithoutExtension
    }

    fun all(context: Context): List<Made> = dir(context).listFiles().orEmpty().filter { it.extension == "html" }
        .sortedByDescending { it.lastModified() }
        .map { Made(it.nameWithoutExtension, titleOf(it.readText()), it.lastModified()) }

    fun delete(context: Context, id: String) = file(context, id)?.delete()

    fun titleOf(html: String) = Regex("<title>([^<]*)</title>", RegexOption.IGNORE_CASE).find(html)
        ?.let { org.jsoup.parser.Parser.unescapeEntities(it.groupValues[1], false).trim() }?.ifEmpty { null } ?: "网页"

    /** 模型常常漏掉这几样：没有 doctype 排版不对，没有 viewport 字小得看不清 */
    internal fun complete(html: String, title: String): String {
        var text = html.trim().removeSurrounding("```html", "```").removeSurrounding("```", "```").trim()
        if (!text.contains("<html", true)) {
            val at = text.indexOf("<!doctype", ignoreCase = true).takeIf { it >= 0 }?.let { text.indexOf('>', it) + 1 } ?: 0
            text = text.take(at) + "<html lang=\"zh\">" + text.drop(at) + "</html>"
        }
        if (!text.contains("<!doctype", true)) text = "<!DOCTYPE html>$text"
        val head = buildString {
            if (!text.contains("charset", true)) append("<meta charset=\"utf-8\">")
            if (!text.contains("viewport", true)) append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
            if (!text.contains("<title", true)) append("<title>").append(org.jsoup.nodes.Entities.escape(title)).append("</title>")
        }
        if (head.isEmpty()) return text
        val open = Regex("<head\\b[^>]*>", RegexOption.IGNORE_CASE).find(text)
        if (open != null) return text.replaceRange(open.range.last + 1, open.range.last + 1, head)
        val root = Regex("<html\\b[^>]*>", RegexOption.IGNORE_CASE).find(text)!!
        return text.replaceRange(root.range.last + 1, root.range.last + 1, "<head>$head</head>")
    }

    /** 脚本有没有明显写断：结尾缺了一截的网页打开是空白，不如让模型重写 */
    internal fun broken(html: String): String? {
        val opened = Regex("<script\\b", RegexOption.IGNORE_CASE).findAll(html).count()
        val closed = Regex("</script>", RegexOption.IGNORE_CASE).findAll(html).count()
        if (opened != closed) return "<script> 没有写完整"
        val body = Jsoup.parse(html).body()
        return if (body.children().isEmpty() && body.text().isBlank()) "网页是空的" else null
    }
}
