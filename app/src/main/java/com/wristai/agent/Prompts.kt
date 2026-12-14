package com.wristai.agent

import com.wristai.agent.js.QuickJs
import com.wristai.agent.tools.AskUserTool
import com.wristai.agent.tools.CalendarTool
import com.wristai.agent.tools.DeviceTool
import com.wristai.agent.tools.FetchUrlTool
import com.wristai.agent.tools.MemoryForgetTool
import com.wristai.agent.tools.MemorySaveTool
import com.wristai.agent.tools.RunJsTool
import com.wristai.agent.tools.TimeTool
import com.wristai.agent.tools.WeatherTool
import com.wristai.agent.tools.WebSearchTool
import com.wristai.data.db.MemoryEntity
import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.Presets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ToolRegistry {
    fun enabled(s: AppSettings, clientSearch: Boolean): List<AgentTool> = buildList {
        val a = s.agent
        if (a.time) add(TimeTool)
        if (clientSearch) add(WebSearchTool)
        if (a.fetchUrl) add(FetchUrlTool)
        if (a.runJs && QuickJs.available) add(RunJsTool)
        if (a.weather) add(WeatherTool)
        if (a.device) add(DeviceTool)
        if (a.askUser) add(AskUserTool)
        if (a.memory) {
            add(MemorySaveTool)
            add(MemoryForgetTool)
        }
        if (a.calendar) add(CalendarTool)
    }
}

object Prompts {

    fun system(
        s: AppSettings,
        summary: String,
        memories: List<MemoryEntity>,
        tools: List<AgentTool>,
        searchName: String?,
        /** 历史回答里附带了工具记录 */
        toolLog: Boolean = false,
    ): String = buildString {
        append(s.persona.prompt.trim()).append("\n\n")
        append(Presets.WATCH_RULES).append("\n\n")
        // 系统提示词里只放日期（一天内不变，才能命中上下文缓存）；精确时间见 withTime
        append("今天是").append(SimpleDateFormat("yyyy年M月d日 EEEE", Locale.CHINA).format(Date()))
            .append("。用户每条消息末尾的「（发送于 …）」是系统附加的发送时间，最后一条的就是现在的时间；你的回答里不要加这种标注。\n")
        if (searchName != null) {
            append("你可以联网搜索（$searchName）。涉及新闻、价格、比分、版本号等时效性信息时先搜索再回答，回答末尾不需要罗列链接（界面会显示来源）。\n")
        }
        if (tools.isNotEmpty()) {
            append("可用工具：").append(tools.joinToString("、") { it.label }).append("。需要时直接调用，不要先征求同意。\n")
        }
        if (toolLog) {
            append("历史回答开头的 <tool_log> 是系统附加的、你当时真实调用工具（含联网搜索）的记录和结果：" +
                "那些搜索和网页你确实查过，之前回答里的数据就来自这些结果，不要说自己没搜索过、也不要把它们说成编造的。" +
                "优先使用可见的历史工具结果、摘要和引用，已有材料不足时再调用工具查，" +
                "确实没有依据的内容才说明无法核实。你自己的回答里不要输出 <tool_log>。\n")
        }
        if (s.agent.memory && memories.isNotEmpty()) {
            append("\n【关于用户的长期记忆】（编号：内容）\n")
            memories.take(100).forEach { append("- ").append(it.id).append("：").append(it.text).append('\n') }
        }
        if (summary.isNotBlank()) {
            append("\n【更早对话的摘要】\n").append(summary.trim()).append('\n')
        }
    }.trim()

    /** 附在用户消息后的发送时间（按消息自己的时间戳，之后每轮都一样，不破坏上下文缓存） */
    fun sentAt(createdAt: Long): String = "\n\n（发送于 " + SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(Date(createdAt)) + "）"

    const val TITLE = "用不超过 12 个字概括下面这段对话的主题，作为会话标题。只输出标题本身，不要标点和引号。"

    const val FOLLOW_UPS = "根据下面的对话，写出用户接下来最可能问的 3 个追问。" +
        "每个不超过 14 个字，口语化，站在用户的角度提问。每行一个，不要编号、不要引号、不要其他内容。"

    const val COMPRESS = "把下面的对话压缩成一段摘要，供之后继续对话时参考。" +
        "保留：用户的目标与偏好、已得出的结论和关键数据、尚未解决的问题。1000 字以内，只输出摘要。"

    const val MEMORY_EXTRACT = "你负责维护用户的长期记忆。阅读下面这轮对话，找出值得长期记住的关于用户本人的信息" +
        "（称呼、偏好、生日、常住地、身份、长期计划等）。已有记忆里有的不要重复，一次性的请求不算。" +
        "每条一行，每条 30 字以内；没有就只输出「无」。"
}
