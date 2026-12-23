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

    /**
     * 系统提示词排在请求最前面，后面依次是工具定义和全部历史：这里改动一个字，后面的上下文缓存就全部失效。
     * 所以只放在同一套设置下固定不变的内容；日期时间见 [sentAt]，长期记忆见 [memoryNotes]，都跟着用户消息走。
     */
    fun system(
        s: AppSettings,
        summary: String,
        tools: List<AgentTool>,
        searchName: String?,
    ): String = buildString {
        append(s.persona.prompt.trim()).append("\n\n")
        append(Presets.WATCH_RULES).append("\n\n")
        append("用户每条消息末尾的「（发送于 …）」是系统附加的发送时间，最后一条的就是现在的日期和时间；你的回答里不要加这种标注。\n")
        if (s.agent.memory) {
            append("用户消息开头的「$MEMORY_HEAD」是系统附加的、以前记住的关于用户的信息，不是用户这次说的话；需要时自然地用上，不要复述。\n")
        }
        if (searchName != null) {
            append("你可以联网搜索（$searchName）。涉及新闻、价格、比分、版本号等时效性信息时先搜索再回答，回答末尾不需要罗列链接（界面会显示来源）。\n")
        }
        if (tools.isNotEmpty()) {
            append("可用工具：").append(tools.joinToString("、") { it.label }).append("。需要时直接调用，不要先征求同意。\n")
        }
        // 一直都写：只在用过工具后才出现的话，第二轮的前缀就和第一轮不一样了
        if (searchName != null || tools.isNotEmpty()) {
            append("历史回答开头如果有 <tool_log>，那是系统附加的、你当时真实调用工具（含联网搜索）的记录和结果：" +
                "那些搜索和网页你确实查过，之前回答里的数据就来自这些结果，不要说自己没搜索过、也不要把它们说成编造的。" +
                "优先使用可见的历史工具结果、摘要和引用，已有材料不足时再调用工具查，" +
                "确实没有依据的内容才说明无法核实。你自己的回答里不要输出 <tool_log>。\n")
        }
        if (summary.isNotBlank()) {
            append("\n【更早对话的摘要】\n").append(summary.trim()).append('\n')
        }
    }.trim()

    /** 附在用户消息后的发送时间（按消息自己的时间戳，之后每轮都一样，不破坏上下文缓存） */
    fun sentAt(createdAt: Long): String = "\n\n（发送于 " + SimpleDateFormat("yyyy年M月d日 EEEE HH:mm", Locale.CHINA).format(Date(createdAt)) + "）"

    const val MEMORY_HEAD = "【长期记忆】"

    /**
     * 把记忆分配到各条用户消息上（[times] 是它们的发送时间，从旧到新），返回每条消息开头要附加的文字。
     * 每条记忆放在它产生之后的第一条用户消息上，位置固定：新增记忆只影响最新的消息，不会让前面的缓存失效。
     */
    fun memoryNotes(times: List<Long>, memories: List<MemoryEntity>): List<String> {
        if (times.isEmpty()) return emptyList()
        val groups = memories.sortedBy { it.id }.groupBy { m -> times.indexOfFirst { m.createdAt <= it }.let { if (it < 0) times.lastIndex else it } }
        return times.indices.map { i ->
            groups[i]?.joinToString("\n", "$MEMORY_HEAD（编号：内容）\n", "\n\n") { "- ${it.id}：${it.text}" }.orEmpty()
        }
    }

    const val FINAL_ROUND = "工具轮数已用完，请根据已有结果直接给出最终回答。"

    const val TITLE = "用不超过 12 个字概括下面这段对话的主题，作为会话标题。只输出标题本身，不要标点和引号。"

    const val FOLLOW_UPS = "根据下面的对话，写出用户接下来最可能问的 3 个追问。" +
        "每个不超过 14 个字，口语化，站在用户的角度提问。每行一个，不要编号、不要引号、不要其他内容。"

    const val COMPRESS = "把下面的对话压缩成一段摘要，供之后继续对话时参考。" +
        "保留：用户的目标与偏好、已得出的结论和关键数据、尚未解决的问题。1000 字以内，只输出摘要。"

    const val MEMORY_EXTRACT = "你负责维护用户的长期记忆。阅读下面这轮对话，找出值得长期记住的关于用户本人的信息" +
        "（称呼、偏好、生日、常住地、身份、长期计划等）。已有记忆里有的不要重复，一次性的请求不算。" +
        "每条一行，每条 30 字以内；没有就只输出「无」。"
}
