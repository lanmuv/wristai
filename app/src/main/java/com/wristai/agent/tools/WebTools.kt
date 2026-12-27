package com.wristai.agent.tools

import com.wristai.llm.credentialHeader
import com.wristai.agent.AgentTool
import com.wristai.agent.ToolContext
import com.wristai.agent.ToolOutput
import com.wristai.agent.argStr
import com.wristai.agent.schema
import android.os.SystemClock
import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.SearchEngine
import com.wristai.llm.Http
import com.wristai.llm.LlmException
import com.wristai.llm.awaitUse
import com.wristai.llm.Source
import com.wristai.llm.arr
import com.wristai.llm.obj
import com.wristai.llm.objects
import com.wristai.llm.parseObj
import com.wristai.llm.secure
import com.wristai.llm.str
import com.wristai.search.SearchClient
import com.wristai.web.WebEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.putJsonArray
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.net.InetAddress

object FetchUrlTool : AgentTool {
    override val name = "fetch_url"
    override val label = "读取网页"
    override val description = "抓取一个公开网页并返回正文文本（去掉导航、脚本等，最多约 3 万字），并列出页面里的图片直链。" +
        "用于阅读搜索结果、新闻、文档详情，或从网页里找图片地址。只支持 http/https 公网地址；国内无法访问的网站（维基百科、谷歌等）会超时，不要尝试。" +
        "需要搜索时用联网搜索工具，不要用它打开百度、必应、搜狗等搜索结果页。"
    override val parameters = schema(Triple("url", "string", "网页地址"))

    /** 装了网页内核时多留出渲染的时间 */
    override val timeoutMs get() = if (WebEngine.isReady()) 60_000L + RENDER_MS else 60_000L

    private const val MAX_BYTES = 4_000_000L
    private const val MAX_CHARS = 30_000
    private const val DEEPSEEK_FETCH = "https://api.deepseek.com/v1/tools/fetch"
    private const val TAVILY_EXTRACT = "https://api.tavily.com/extract"
    private const val EXA_CONTENTS = "https://api.exa.ai/contents"
    private const val JINA_READER = "https://r.jina.ai/"
    /** 单个服务端抓取最多等多久；所有服务端抓取加起来最多多久（剩下的时间留给本地抓取） */
    private const val REMOTE_EACH_MS = 15_000L
    private const val REMOTE_TOTAL_MS = 32_000L
    /** 网页内核渲染最多等多久（手表上冷启动内核就要好几秒） */
    private const val RENDER_MS = 45_000L
    /** 正文少于这么多字，又带脚本的网页，多半要运行脚本才有内容 */
    private const val SHELL_CHARS = 200
    /** 常见的反爬状态码：返回一段脚本，浏览器运行后才给真正的网页 */
    private val CHALLENGE_CODES = setOf(403, 412, 503, 521)
    /**
     * 渲染后取源码：正文够长，并且连续两次长度不变才算加载好；一直很短就等十来次后有什么交什么。
     * 返回 null 表示还没好，内核过一会儿再执行一次。
     */
    private const val RENDER_JS = """(function(){
var b=document.body;if(!b)return null;
var s=window.__wristai||(window.__wristai={n:0,len:-1});
var len=(b.innerText||'').trim().length;s.n++;
if((len>=$SHELL_CHARS&&len===s.len)||s.n>=12)return document.documentElement.outerHTML.slice(0,2000000);
s.len=len;return null;})()"""

    /** 服务端抓取：名字 + 抓取函数（拿不到正文返回 null） */
    private class Reader(val name: String, val read: suspend (String) -> ToolOutput?)

    /**
     * 可用的服务端抓取，按顺序尝试：搜索设置里选中的那家排第一，其余填过 Key 的依次备用。
     * 服务端抓取能读更多网站（反爬、需要渲染的页面），国内网络也更稳。
     */
    private fun readers(s: AppSettings): List<Reader> {
        if (!s.agent.deepseekFetch) return emptyList()
        val all = buildList {
            s.deepseekKey.takeIf { it.isNotBlank() }?.let { k -> add(SearchEngine.DEEPSEEK to Reader("DeepSeek") { deepseekFetch(it, k) }) }
            SearchClient.readerKey(s, SearchEngine.TAVILY).takeIf { it.isNotBlank() }?.let { k -> add(SearchEngine.TAVILY to Reader("Tavily") { tavilyExtract(it, k) }) }
            SearchClient.readerKey(s, SearchEngine.EXA).takeIf { it.isNotBlank() }?.let { k -> add(SearchEngine.EXA to Reader("Exa") { exaContents(it, k) }) }
            SearchClient.readerKey(s, SearchEngine.JINA).takeIf { it.isNotBlank() }?.let { k -> add(SearchEngine.JINA to Reader("Jina") { jinaRead(it, k) }) }
        }
        return all.sortedBy { if (it.first == s.search.engine) 0 else 1 }.map { it.second }
    }

    override fun title(args: JsonObject) = "读取 ${args.argStr("url").toHttpUrlOrNull()?.host ?: "网页"}"

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput {
        var url = args.argStr("url").trim().toHttpUrlOrNull() ?: return ToolOutput("网址无效", isError = true)
        // 模型拿搜索引擎的结果页当搜索用：抓回来的大多是验证码、广告和残缺的列表，直接改走搜索 API
        val s = ctx.settings
        val q = searchQueryOf(url)
        if (q != null && ctx.clientSearch) {
            return WebSearchTool.searchOutput(s, q, from = url.host)
        }
        // 手表上解析不出来的域名（DNS 污染、网络不稳）服务端多半能打开，先不判失败
        if (hostKindAsync(url.host) == HostKind.PRIVATE) return PRIVATE_HOST
        val started = SystemClock.elapsedRealtime()
        for (r in readers(s)) {
            val left = REMOTE_TOTAL_MS - (SystemClock.elapsedRealtime() - started)
            if (left < 3_000) break
            val out = withTimeoutOrNull(minOf(REMOTE_EACH_MS, left)) {
                try {
                    r.read(url.toString())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("WristAI", "${r.name} 抓取失败，换下一个", e)
                    null
                }
            }
            if (out != null) return out.copy(summary = out.summary + " · " + r.name)
        }
        repeat(5) {
            url = url.secure()
            when (hostKindAsync(url.host)) {
                HostKind.PRIVATE -> return PRIVATE_HOST
                HostKind.UNKNOWN -> return ToolOutput("域名解析失败：${url.host}（网址有误，或当前网络打不开）", isError = true)
                HostKind.PUBLIC -> Unit
            }
            val req = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.6")
                .build()
            val current = url
            val (next, out) = Http.noRedirect.newCall(req).awaitUse { resp ->
                if (resp.isRedirect) {
                    val loc = resp.header("Location")?.let { current.resolve(it) }
                    loc to if (loc == null) Local(ToolOutput("重定向地址无效", isError = true)) else null
                } else {
                    null to read(resp, current.toString(), current.host)
                }
            }
            if (out != null) return if (out.needsScript) rendered(current, out) else out.fallback()
            url = next ?: return ToolOutput("重定向地址无效", isError = true)
        }
        return ToolOutput("重定向次数过多", isError = true)
    }

    /** 本地抓取的结果。needsScript：看起来要运行网页脚本才有正文 */
    internal class Local(val output: ToolOutput, val needsScript: Boolean = false, /** HTML 正文字数 */ val chars: Int? = null) {
        fun fallback(problem: String? = null): ToolOutput {
            // 标题和图片链接可以保留，但不能当作正文。
            val base = if (chars == 0) output.copy(
                content = "未提取到网页正文。\n" + output.content,
                summary = "未提取到正文", isError = true,
            ) else output
            if (problem == null) return base
            return base.copy(content = base.content + "\n（网页内核读取失败：$problem）", summary = base.summary + " · 内核失败")
        }
    }

    /** 用网页内核打开再读一遍。没装内核、失败，或者读到的并不更多时，仍用原来的结果 */
    private suspend fun rendered(url: HttpUrl, local: Local): ToolOutput {
        val plain = local.output
        if (!WebEngine.isReady()) return local.fallback()
        return try {
            val r = WebEngine.render(url.toString(), RENDER_JS, maxWaitMs = 8_000, timeoutMs = RENDER_MS)
            val final = r.url.toHttpUrlOrNull() ?: url
            val page = withContext(Dispatchers.Default) { parse(r.body.toByteArray(), final.toString(), "UTF-8") }
            // 原来是 HTTP 错误的，渲染后还很短多半仍是报错或验证页
            val better = if (plain.isError) page.chars >= SHELL_CHARS else page.chars > (local.chars ?: 0)
            if (!better) local.fallback() else textOutput(page.text, final.toString(), final.host, " · 网页内核")
        } catch (e: LlmException) {
            android.util.Log.w("WristAI", "网页内核读取失败：${e.message}")
            local.fallback(e.message ?: "未知错误")
        }
    }

    private fun read(resp: okhttp3.Response, url: String, host: String): Local {
        val html = resp.body?.contentType()?.subtype?.contains("html") == true
        if (!resp.isSuccessful) {
            return Local(ToolOutput("HTTP ${resp.code}", isError = true, summary = "HTTP ${resp.code}"), html && resp.code in CHALLENGE_CODES)
        }
        val body = resp.body ?: return Local(ToolOutput("空响应", isError = true))
        val type = body.contentType()?.toString().orEmpty()
        if (type.startsWith("image/")) {
            return Local(ToolOutput("这个地址本身就是图片，可以直接用 ![图片]($url) 展示", summary = "图片"))
        }
        if (type.startsWith("audio/") || type.startsWith("video/") || type.startsWith("font/")) return Local(notText(type))
        val source = body.source()
        source.request(MAX_BYTES)
        val bytes = source.buffer.let { b -> b.readByteArray(minOf(b.size, MAX_BYTES)) }
        if (looksBinary(type, bytes)) return Local(notText(type))
        // 响应头里声明的编码优先（很多 GBK 网站只写在响应头里）
        val charset = body.contentType()?.charset()
        if (type.contains("html") || type.isEmpty()) {
            val page = parse(bytes, url, charset?.name())
            return Local(textOutput(page.text, url, host), page.needsScript, page.chars)
        }
        return Local(textOutput(bytes.toString(charset ?: Charsets.UTF_8), url, host))
    }

    private fun textOutput(text: String, url: String, host: String, via: String = "") = ToolOutput(
        text.take(MAX_CHARS) + if (text.length > MAX_CHARS) "\n…（已截断）" else "",
        summary = "${text.length} 字$via",
        sources = listOf(Source(host, url)),
    )

    /** DeepSeek Fetch API：服务端抓取并转成 Markdown（含图片链接）。拿不到正文时返回 null，交给下一个 */
    private suspend fun deepseekFetch(url: String, key: String): ToolOutput? {
        val req = Request.Builder().url(DEEPSEEK_FETCH).credentialHeader("Authorization", "Bearer $key")
            .post(buildJsonObject { put("url", url) }.toString().toRequestBody(Http.JSON_MEDIA)).build()
        val o = callJson(req) ?: return null
        return page(url, o.str("title"), o.str("content"))
    }

    /** Tavily Extract：返回 Markdown 正文（raw_content） */
    internal suspend fun tavilyExtract(url: String, key: String): ToolOutput? {
        val req = Request.Builder().url(TAVILY_EXTRACT).credentialHeader("Authorization", "Bearer $key")
            .post(buildJsonObject { putJsonArray("urls") { add(JsonPrimitive(url)) } }.toString().toRequestBody(Http.JSON_MEDIA)).build()
        val r = callJson(req)?.arr("results")?.objects()?.firstOrNull() ?: return null
        return page(url, r.str("title"), r.str("raw_content"))
    }

    /** Exa Contents：返回正文文本（有缓存，取不到时 Exa 会实时抓取） */
    internal suspend fun exaContents(url: String, key: String): ToolOutput? {
        val req = Request.Builder().url(EXA_CONTENTS).credentialHeader("x-api-key", key)
            .post(
                buildJsonObject {
                    putJsonArray("urls") { add(JsonPrimitive(url)) }
                    put("text", true)
                }.toString().toRequestBody(Http.JSON_MEDIA),
            ).build()
        val r = callJson(req)?.arr("results")?.objects()?.firstOrNull() ?: return null
        return page(url, r.str("title"), r.str("text"))
    }

    /** Jina Reader：r.jina.ai/<网址>，返回 Markdown */
    internal suspend fun jinaRead(url: String, key: String): ToolOutput? {
        val req = Request.Builder().url(JINA_READER + url)
            .credentialHeader("Authorization", "Bearer $key")
            .header("Accept", "application/json")
            .build()
        val d = callJson(req)?.obj("data") ?: return null
        return page(url, d.str("title"), d.str("content"))
    }

    private suspend fun callJson(req: Request): JsonObject? = Http.client.newCall(req).awaitUse { resp ->
        if (!resp.isSuccessful) throw Http.errorOf(resp)
        parseObj(resp.body?.string().orEmpty())
    }

    /** 服务端抓取的结果统一成工具输出；正文太短（多半是验证页、空壳页）当作失败 */
    private fun page(url: String, title: String?, content: String?): ToolOutput? {
        val body = content.orEmpty().trim()
        if (body.length < 50) return null
        val t = title.orEmpty().trim()
        val text = if (t.isNotEmpty()) "标题：$t\n\n$body" else body
        return ToolOutput(
            text.take(MAX_CHARS) + if (text.length > MAX_CHARS) "\n…（已截断）" else "",
            summary = "${text.length} 字",
            sources = listOf(Source(t.ifEmpty { url.toHttpUrlOrNull()?.host ?: url }, url)),
        )
    }

    /** 搜索引擎结果页的关键词（百度、必应、搜狗、360、谷歌等）；不是结果页返回 null */
    internal fun searchQueryOf(url: HttpUrl): String? {
        val h = url.host.lowercase()
        val p = url.encodedPath
        fun q(vararg names: String) = names.firstNotNullOfOrNull { url.queryParameter(it)?.takeIf { v -> v.isNotBlank() } }
        return when {
            h.endsWith("baidu.com") && (p == "/s" || p.startsWith("/s/") || p == "/from=844b/s") -> q("wd", "word")
            h.endsWith("bing.com") && p.startsWith("/search") -> q("q")
            h.endsWith("sogou.com") && (p.startsWith("/web") || p.startsWith("/sogou") || p.startsWith("/s")) -> q("query", "keyword")
            h.endsWith("so.com") && p == "/s" -> q("q")
            h.endsWith("sm.cn") && p == "/s" -> q("q")
            h == "so.toutiao.com" && p.startsWith("/search") -> q("keyword")
            (h.startsWith("www.google.") || h.startsWith("google.")) && p == "/search" -> q("q")
            h.endsWith("duckduckgo.com") -> q("q")
            else -> null
        }?.trim()
    }

    private fun notText(type: String) =
        ToolOutput("这个地址是文件（${type.substringBefore(';').ifBlank { "二进制" }}），不是网页，无法读取正文", isError = true, summary = "不是网页")

    /** PDF、压缩包等：按文本解码只会得到几万字乱码，白白占满上下文 */
    internal fun looksBinary(type: String, bytes: ByteArray): Boolean {
        if (bytes.size >= 4 && bytes[0] == '%'.code.toByte() && bytes[1] == 'P'.code.toByte() && bytes[2] == 'D'.code.toByte() && bytes[3] == 'F'.code.toByte()) return true
        return !type.startsWith("text/") && (0 until minOf(bytes.size, 1024)).any { bytes[it] == 0.toByte() }
    }

    /** chars：正文字数，不含标题和图片列表 */
    internal class Parsed(val text: String, val chars: Int, val needsScript: Boolean)

    internal fun extract(bytes: ByteArray, baseUrl: String, charset: String? = null): String = parse(bytes, baseUrl, charset).text

    internal fun parse(bytes: ByteArray, baseUrl: String, charset: String? = null): Parsed {
        val doc = Jsoup.parse(bytes.inputStream(), charset, baseUrl)
        val scripted = doc.selectFirst("script") != null
        doc.select("script, style, noscript, iframe, svg, nav, footer, header, aside, form, button").remove()
        val root = doc.selectFirst("article") ?: doc.selectFirst("main") ?: doc.body() ?: return Parsed(doc.text(), 0, scripted)
        val lines = LinkedHashSet<String>()
        root.select("h1, h2, h3, h4, p, li, pre, blockquote, td").forEach { e ->
            val t = e.text().trim()
            if (t.length >= 2) lines += t
        }
        val body = if (lines.sumOf { it.length } >= 200) lines.joinToString("\n") else root.text()
        val title = doc.title().trim()
        // 页面里的图片直链：模型要给用户看图时可以直接引用（跳过图标、头像这类小图）
        val images = root.select("img").asSequence()
            .mapNotNull { img ->
                val src = listOf("data-original", "data-src", "src").firstNotNullOfOrNull { a -> img.absUrl(a).takeIf { it.startsWith("http") } }
                    ?: return@mapNotNull null
                val w = img.attr("width").toIntOrNull()
                if (w != null && w < 80) return@mapNotNull null
                if (src.contains("icon", ignoreCase = true) || src.contains("logo", ignoreCase = true) || src.endsWith(".svg") || src.endsWith(".gif")) return@mapNotNull null
                img.attr("alt").trim().take(30) to src
            }
            .distinctBy { it.second }
            .take(8)
            .toList()
        val text = buildString {
            if (title.isNotEmpty()) append("标题：").append(title).append("\n\n")
            append(body)
            if (images.isNotEmpty()) {
                append("\n\n页面中的图片（可用 ![说明](地址) 直接展示给用户）：\n")
                images.forEach { (alt, src) -> append("- ").append(alt.ifBlank { "图片" }).append("：").append(src).append('\n') }
            }
        }
        return Parsed(text, body.length, scripted && body.length < SHELL_CHARS)
    }

    /** UNKNOWN：域名解析失败 */
    internal enum class HostKind { PUBLIC, PRIVATE, UNKNOWN }

    private val PRIVATE_HOST = ToolOutput("不允许访问内网地址", isError = true)

    internal fun hostKind(host: String): HostKind = try {
        if (InetAddress.getAllByName(host).any(::isPrivate)) HostKind.PRIVATE else HostKind.PUBLIC
    } catch (e: Exception) {
        HostKind.UNKNOWN
    }

    /** 198.18.0.0/15 不算内网：手机上的代理软件用它做 fake-ip，挡掉就什么网页都打不开了 */
    private fun isPrivate(a: InetAddress): Boolean {
        if (a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress || a.isAnyLocalAddress) return true
        val b = a.address.map { it.toInt() and 0xFF }
        return if (b.size == 4) b[0] == 100 && b[1] in 64..127 // 运营商级 NAT（Tailscale 等也用）
        else b[0] and 0xFE == 0xFC // IPv6 内网地址 fc00::/7
    }

    private suspend fun hostKindAsync(host: String) = withContext(Dispatchers.IO) { hostKind(host) }
}

object WebSearchTool : AgentTool {
    override val name = "web_search"
    override val label = "联网搜索"
    override val description = "搜索互联网获取最新信息（新闻、价格、天气以外的实时信息、不确定的事实）。返回若干条结果的标题、链接和摘要；需要细节时再用 fetch_url 读取。"
    override val parameters = schema(Triple("query", "string", "搜索关键词，简洁明确"))

    /** 要够 3 个引擎依次超时（每个 12 秒） */
    override val timeoutMs = 45_000L

    override fun title(args: JsonObject) = "搜索：${args.argStr("query").take(20)}"

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput = searchOutput(ctx.settings, args.argStr("query"))

    /** from：模型原本想打开的搜索结果页（百度等），改走搜索 API 时在结果里注明 */
    suspend fun searchOutput(s: AppSettings, q: String, from: String? = null): ToolOutput {
        val out = SearchClient.searchAny(s, q)
        val via = out.engine.label
        val note = if (from != null) "（$from 的结果页已改用 $via 搜索「$q」）\n\n" else ""
        if (out.results.isEmpty()) return ToolOutput(note + "没有搜索到结果", summary = "0 条 · $via")
        val text = out.results.mapIndexed { i, r -> "[${i + 1}] ${r.title}\n${r.url}\n${r.snippet}" }.joinToString("\n\n")
        return ToolOutput(
            note + text,
            summary = (if (from != null) "改用搜索 · " else "") + "${out.results.size} 条 · $via",
            sources = out.results.map { Source(it.title, it.url, snippet = it.snippet) },
        )
    }
}

object WeatherTool : AgentTool {
    override val name = "get_weather"
    override val label = "查天气"
    override val description = "查询城市的实时天气和未来 3 天预报（数据来自 Open-Meteo）。用户没说城市时不填，使用设置里的默认城市。"
    override val parameters = schema(Triple("city", "string", "城市名，如：杭州"), required = emptyList())

    override fun title(args: JsonObject) = "天气 ${args.argStr("city")}".trim()

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput = withContext(Dispatchers.IO) {
        val city = args.argStr("city").ifBlank { ctx.settings.agent.weatherCity }
        if (city.isBlank()) return@withContext ToolOutput("用户没有指定城市，设置里也没有默认城市，请询问用户所在城市", isError = true)
        val geoUrl = "https://geocoding-api.open-meteo.com/v1/search".toHttpUrlOrNull()!!.newBuilder()
            .addQueryParameter("name", city).addQueryParameter("count", "1").addQueryParameter("language", "zh").build()
        val geo = getJson(geoUrl.toString())?.arr("results")?.objects()?.firstOrNull()
            ?: return@withContext ToolOutput("找不到城市「$city」", isError = true)
        val lat = (geo["latitude"] as? JsonPrimitive)?.doubleOrNull ?: return@withContext ToolOutput("坐标无效", isError = true)
        val lon = (geo["longitude"] as? JsonPrimitive)?.doubleOrNull ?: return@withContext ToolOutput("坐标无效", isError = true)
        val name = listOfNotNull(geo.str("admin1"), geo.str("name")).distinct().joinToString(" ")
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
            "&timezone=auto&forecast_days=3"
        val w = getJson(url) ?: return@withContext ToolOutput("天气服务暂时不可用", isError = true)
        val cur = w.obj("current")
        val sb = StringBuilder("$name\n")
        if (cur != null) {
            sb.append("现在：${desc(cur.num("weather_code"))}，${cur.num("temperature_2m")}°C（体感 ${cur.num("apparent_temperature")}°C），")
                .append("湿度 ${cur.num("relative_humidity_2m")}%，风速 ${cur.num("wind_speed_10m")} km/h\n")
        }
        val d = w.obj("daily")
        val days = d?.arr("time")?.map { (it as JsonPrimitive).content }.orEmpty()
        days.forEachIndexed { i, day ->
            fun at(k: String) = (d?.arr(k)?.getOrNull(i) as? JsonPrimitive)?.content ?: "-"
            sb.append("$day：${desc(at("weather_code").toDoubleOrNull())}，${at("temperature_2m_min")}~${at("temperature_2m_max")}°C，降水概率 ${at("precipitation_probability_max")}%\n")
        }
        ToolOutput(sb.toString().trim(), summary = name)
    }

    private fun JsonObject.num(k: String): Double? = (this[k] as? JsonPrimitive)?.doubleOrNull

    private suspend fun getJson(url: String): JsonObject? = try {
        Http.client.newCall(Request.Builder().url(url).build()).awaitUse { r ->
            if (r.isSuccessful) parseObj(r.body?.string().orEmpty()) else null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun desc(code: Double?): String = when (code?.toInt()) {
        0 -> "晴"
        1 -> "大部晴朗"
        2 -> "多云"
        3 -> "阴"
        45, 48 -> "雾"
        51, 53, 55 -> "毛毛雨"
        56, 57 -> "冻毛毛雨"
        61 -> "小雨"
        63 -> "中雨"
        65 -> "大雨"
        66, 67 -> "冻雨"
        71 -> "小雪"
        73 -> "中雪"
        75 -> "大雪"
        77 -> "雪粒"
        80, 81, 82 -> "阵雨"
        85, 86 -> "阵雪"
        95 -> "雷阵雨"
        96, 99 -> "雷阵雨伴冰雹"
        else -> "未知"
    }
}
