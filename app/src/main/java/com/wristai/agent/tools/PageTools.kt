package com.wristai.agent.tools

import com.wristai.agent.AgentTool
import com.wristai.agent.ToolContext
import com.wristai.agent.ToolOutput
import com.wristai.agent.argStr
import com.wristai.agent.schema
import com.wristai.web.Pages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** 做一个网页存在手表上，回答里出现「打开」按钮，用户点了才在腕上浏览器里打开 */
object MakePageTool : AgentTool {
    override val name = "make_page"
    override val label = "做网页"
    override val description =
        "做一个能在手表上打开的网页：小工具、小游戏、倒计时、图表、测验、图文卡片等。用户要求做网页、小程序、小游戏，或者内容需要交互、画图才说得清时使用；普通问答不要用。\n" +
            "要求：\n" +
            "- 一个完整的 HTML 文件，CSS 和 JS 都写在里面，不引用外部的脚本、字体、图片和 CDN。\n" +
            "- 屏幕是圆形，宽高约 230 CSS 像素，四角看不见：重要内容放在中间，上下各留 30px，左右各留 16px；内容多就上下滚动，不要左右滚动。\n" +
            "- 只能用手指点和滑：按钮至少 40px 高，正文至少 15px，不依赖键盘和鼠标悬停。深色背景、浅色文字。\n" +
            "- 不能用 localStorage、sessionStorage、cookie、alert、prompt，会直接报错或没有反应。\n" +
            "- 代码精简，控制在 250 行以内。\n" +
            "修改以前做的网页时填 page_id，并给出改好的完整网页；手头没有源码就先用 read_page 读取。"
    override val parameters = schema(
        Triple("title", "string", "网页标题，10 个字以内"),
        Triple("html", "string", "完整的 HTML 源码"),
        Triple("page_id", "string", "要修改的网页编号，新做的不填"),
        required = listOf("title", "html"),
    )

    override fun title(args: JsonObject) = "做网页：${args.argStr("title").take(16)}"

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput = withContext(Dispatchers.IO) {
        val html = args.argStr("html")
        Pages.broken(html)?.let { return@withContext ToolOutput("没有保存：$it，请重新给出完整的网页", isError = true, summary = it) }
        val title = args.argStr("title").trim().ifEmpty { "网页" }.take(30)
        val id = Pages.save(ctx.app, args.argStr("page_id").trim(), title, html)
        ToolOutput(
            "网页已保存，编号 $id。回答下面会出现「打开」按钮，由用户自己点开。用一两句话说明怎么用就行，不要再贴代码，也不要说已经替用户打开了。",
            summary = "已做好",
            page = id,
        )
    }
}

object ReadPageTool : AgentTool {
    override val name = "read_page"
    override val label = "读取做过的网页"
    override val description = "读取以前用 make_page 做的网页的源码，修改之前使用。"
    override val parameters = schema(Triple("page_id", "string", "网页编号"))

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput = withContext(Dispatchers.IO) {
        val html = Pages.read(ctx.app, args.argStr("page_id").trim())
        if (html == null) ToolOutput("没有这个网页，可能已经被删掉了", isError = true) else ToolOutput(html, summary = "${html.length} 字")
    }
}
