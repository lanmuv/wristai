package com.wristai.agent

import com.wristai.llm.Source

/**
 * 历史回答附带的工具记录。
 *
 * 跨轮只传文本，原生的工具调用块不会留到下一轮（DeepSeek 服务端联网的结果块在之后的对话里会被服务端直接丢掉，
 * 正文还是加密的），模型下一轮就会以为自己没搜索过，把上一轮的数据说成「没核实」「编的」。
 * 所以把当时能拿到的明文（客户端工具的完整输出、搜索摘要、被引用的原文片段）整理成一段文本，放在回答前面。
 */
object ToolLog {
    const val OPEN = "<tool_log>"
    const val CLOSE = "</tool_log>"

    /** 记录里每个结果最少保留的字数（预算不够时按比例截断，但不少于这个数） */
    private const val MIN_PER_ITEM = 400

    /**
     * @param limit 这条记录最多多少字；<= 0 只列出调用了什么，不带结果
     */
    fun build(steps: List<Step>, sources: List<Source>, limit: Int): String {
        val calls = steps.filter { it.kind != "think" }
        val detailed = limit > 0
        if (calls.isEmpty() && (sources.isEmpty() || !detailed)) return ""

        // 每一项：标题行 + 结果正文
        val heads = calls.map { st ->
            "- " + st.title + if (st.detail.isNotBlank()) "（${st.detail}）" else ""
        }
        val bodies = calls.map { st -> if (detailed) st.result.ifBlank { st.text }.trim() else "" }.toMutableList()

        // 搜索结果已经在某一步的结果里列过的网址就不再重复摘要，只补被引用的原文
        val shownInSteps = bodies.joinToString("\n")
        val srcLines = if (!detailed) emptyList() else sources.mapNotNull { s ->
            val shown = shownInSteps.contains(s.url)
            if (s.url.isBlank() || (shown && s.cited.isBlank())) return@mapNotNull null
            val snippet = s.snippet.takeIf { it.isNotBlank() && !shown }
            buildString {
                append("· ").append(s.title.take(80)).append('\n').append("  ").append(s.url)
                if (snippet != null) append('\n').append(snippet.prependIndent("  "))
                if (s.cited.isNotBlank()) append('\n').append("  回答中引用的原文：").append(s.cited.trim())
            }
        }

        // 超出预算时按比例截断每一项结果
        val total = bodies.sumOf { it.length } + srcLines.sumOf { it.length }
        if (detailed && total > limit) {
            val ratio = limit.toDouble() / total
            for (i in bodies.indices) bodies[i] = cut(bodies[i], (bodies[i].length * ratio).toInt())
        }
        val srcShown = if (detailed && total > limit) {
            val ratio = limit.toDouble() / total
            srcLines.map { cut(it, (it.length * ratio).toInt()) }
        } else {
            srcLines
        }

        if (heads.isEmpty() && srcShown.isEmpty()) return ""
        val log = buildString {
            append(OPEN).append('\n')
            append(if (detailed) "我在这条回答之前调用工具的记录和结果：\n" else "我在这条回答之前调用过的工具：\n")
            heads.forEachIndexed { i, h ->
                append(h).append('\n')
                if (bodies[i].isNotEmpty()) append(bodies[i].prependIndent("  ")).append('\n')
            }
            if (srcShown.isNotEmpty()) {
                append("来源：\n")
                srcShown.forEach { append(it).append('\n') }
            }
            append(CLOSE).append("\n\n")
        }
        if (!detailed || log.length <= limit) return log
        // 标题、缩进、最小保留长度也要计入最终预算，截断时始终闭合标签。
        val suffix = "…（已截断）\n$CLOSE\n\n"
        if (limit < OPEN.length + 32 + suffix.length) return ""
        return log.take(limit - suffix.length).trimEnd() + suffix
    }

    private fun cut(s: String, n: Int): String {
        val keep = n.coerceAtLeast(MIN_PER_ITEM)
        return if (s.length <= keep) s else s.take(keep) + "…（已截断）"
    }
}
