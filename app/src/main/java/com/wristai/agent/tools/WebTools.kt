package com.wristai.agent.tools

import com.wristai.agent.AgentTool
import com.wristai.agent.ToolContext
import com.wristai.agent.ToolOutput
import com.wristai.agent.argStr
import com.wristai.agent.schema
import com.wristai.llm.Http
import com.wristai.llm.awaitUse
import com.wristai.llm.Source
import com.wristai.llm.arr
import com.wristai.llm.obj
import com.wristai.llm.objects
import com.wristai.llm.parseObj
import com.wristai.llm.str
import com.wristai.search.SearchClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.doubleOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.net.InetAddress

object FetchUrlTool : AgentTool {
    override val name = "fetch_url"
    override val label = "读取网页"
    override val description = "抓取一个公开网页并返回正文文本（去掉导航、脚本等，最多约 3 万字），并列出页面里的图片直链。" +
        "用于阅读搜索结果、新闻、文档详情，或从网页里找图片地址。只支持 http/https 公网地址；国内无法访问的网站（维基百科、谷歌等）会超时，不要尝试。"
    override val parameters = schema(Triple("url", "string", "网页地址"))
    override val timeoutMs = 40_000L

    private const val MAX_BYTES = 4_000_000L
    private const val MAX_CHARS = 30_000
    private const val DEEPSEEK_FETCH = "https://api.deepseek.com/v1/tools/fetch"
    /** DeepSeek Fetch 最多等这么久，超时就改本地抓取，留出剩下的时间 */
    private const val DEEPSEEK_BUDGET_MS = 15_000L

    override fun title(args: JsonObject) = "读取 ${args.argStr("url").toHttpUrlOrNull()?.host ?: "网页"}"

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput {
        var url = args.argStr("url").trim().toHttpUrlOrNull() ?: return ToolOutput("网址无效", isError = true)
        if (!isPublicAsync(url.host)) return ToolOutput("不允许访问内网地址", isError = true)
        val dsKey = ctx.settings.deepseekKey
        if (ctx.settings.agent.deepseekFetch && dsKey.isNotBlank()) {
            val viaDs = withTimeoutOrNull(DEEPSEEK_BUDGET_MS) {
                try {
                    deepseekFetch(url.toString(), dsKey)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("WristAI", "DeepSeek Fetch 失败，改用本地抓取", e)
                    null
                }
            }
            if (viaDs != null) return viaDs
        }
        repeat(5) {
            if (!isPublicAsync(url.host)) return ToolOutput("不允许访问内网地址", isError = true)
            val req = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.6")
                .build()
            val current = url
            val (next, out) = Http.noRedirect.newCall(req).awaitUse { resp ->
                if (resp.isRedirect) {
                    val loc = resp.header("Location")?.let { current.resolve(it) }
                    loc to if (loc == null) ToolOutput("重定向地址无效", isError = true) else null
                } else {
                    null to read(resp, current.toString(), current.host)
                }
            }
            if (out != null) return out
            url = next ?: return ToolOutput("重定向地址无效", isError = true)
        }
        return ToolOutput("重定向次数过多", isError = true)
    }

    private fun read(resp: okhttp3.Response, url: String, host: String): ToolOutput {
        if (!resp.isSuccessful) return ToolOutput("HTTP ${resp.code}", isError = true, summary = "HTTP ${resp.code}")
        val body = resp.body ?: return ToolOutput("空响应", isError = true)
        val type = body.contentType()?.toString().orEmpty()
        if (type.startsWith("image/")) {
            return ToolOutput("这个地址本身就是图片，可以直接用 ![图片]($url) 展示", summary = "图片")
        }
        val source = body.source()
        source.request(MAX_BYTES)
        val bytes = source.buffer.let { b -> b.readByteArray(minOf(b.size, MAX_BYTES)) }
        val text = if (type.contains("html") || type.isEmpty()) extract(bytes, url) else bytes.toString(Charsets.UTF_8)
        return ToolOutput(
            text.take(MAX_CHARS) + if (text.length > MAX_CHARS) "\n…（已截断）" else "",
            summary = "${text.length} 字",
            sources = listOf(Source(host, url)),
        )
    }

    /** DeepSeek Fetch API：服务端抓取并转成 Markdown（含图片链接）。拿不到正文时返回 null，交给本地抓取 */
    private suspend fun deepseekFetch(url: String, key: String): ToolOutput? {
        val body = buildJsonObject { put("url", url) }.toString().toRequestBody(Http.JSON_MEDIA)
        val req = Request.Builder().url(DEEPSEEK_FETCH).header("Authorization", "Bearer $key").post(body).build()
        val o = Http.client.newCall(req).awaitUse { resp ->
            if (!resp.isSuccessful) throw Http.errorOf(resp)
            parseObj(resp.body?.string().orEmpty())
        } ?: return null
        val content = o.str("content").orEmpty().trim()
        if (content.isEmpty()) return null
        val title = o.str("title").orEmpty().trim()
        val text = if (title.isNotEmpty()) "标题：$title\n\n$content" else content
        return ToolOutput(
            text.take(MAX_CHARS) + if (text.length > MAX_CHARS) "\n…（已截断）" else "",
            summary = "${text.length} 字",
            sources = listOf(Source(title.ifEmpty { url.toHttpUrlOrNull()?.host ?: url }, url)),
        )
    }

    private fun extract(bytes: ByteArray, baseUrl: String): String {
        val doc = Jsoup.parse(bytes.inputStream(), null, baseUrl)
        doc.select("script, style, noscript, iframe, svg, nav, footer, header, aside, form, button").remove()
        val root = doc.selectFirst("article") ?: doc.selectFirst("main") ?: doc.body() ?: return doc.text()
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
        return buildString {
            if (title.isNotEmpty()) append("标题：").append(title).append("\n\n")
            append(body)
            if (images.isNotEmpty()) {
                append("\n\n页面中的图片（可用 ![说明](地址) 直接展示给用户）：\n")
                images.forEach { (alt, src) -> append("- ").append(alt.ifBlank { "图片" }).append("：").append(src).append('\n') }
            }
        }
    }

    internal fun isPublic(host: String): Boolean = runCatching {
        InetAddress.getAllByName(host).none { a ->
            a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress || a.isAnyLocalAddress
        }
    }.getOrDefault(false)

    private suspend fun isPublicAsync(host: String) = withContext(Dispatchers.IO) { isPublic(host) }
}

object WebSearchTool : AgentTool {
    override val name = "web_search"
    override val label = "联网搜索"
    override val description = "搜索互联网获取最新信息（新闻、价格、天气以外的实时信息、不确定的事实）。返回若干条结果的标题、链接和摘要；需要细节时再用 fetch_url 读取。"
    override val parameters = schema(Triple("query", "string", "搜索关键词，简洁明确"))

    override fun title(args: JsonObject) = "搜索：${args.argStr("query").take(20)}"

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput {
        val q = args.argStr("query")
        val results = SearchClient.search(ctx.settings, q)
        if (results.isEmpty()) return ToolOutput("没有搜索到结果", summary = "0 条")
        val text = results.mapIndexed { i, r -> "[${i + 1}] ${r.title}\n${r.url}\n${r.snippet}" }.joinToString("\n\n")
        return ToolOutput(text, summary = "${results.size} 条", sources = results.map { Source(it.title, it.url) })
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
