package com.wristai.agent

import com.wristai.data.settings.Protocol
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.Vendor
import com.wristai.llm.HistMsg
import com.wristai.llm.Http
import com.wristai.llm.Source
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import java.security.MessageDigest

/** 仅允许同一服务商、端点和模型重放。绝不把地址、Key 或签名写到提示文本。 */
internal fun replayScope(p: ProviderConfig, model: String): String? {
    if (p.vendor != Vendor.DEEPSEEK || p.protocol != Protocol.ANTHROPIC) return null
    val identity = listOf(p.id, p.baseUrl.trimEnd('/'), model).joinToString("\u0000")
    return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
}

internal data class StoredTools(val steps: List<Step>, val sources: List<Source>) {
    fun history(text: String, reasoning: String, limit: Int, scope: String?): HistMsg {
        val log = ToolLog.build(steps, sources, limit)
        val replay = if (scope != null) steps.firstOrNull { it.replayScope == scope }?.replay else null
        val rawSize = replay?.toString()?.toByteArray()?.size ?: 0
        if (replay == null || rawSize > MAX_REPLAY_BYTES || rawSize + log.length > limit) {
            return HistMsg("assistant", log + text, reasoning)
        }
        // 只有旧搜索时，原始块已包含结果，不再重复发送同一批摘要。
        val compact = steps.all { it.kind == "think" || it.name == "native" } &&
            steps.count { it.name == "native" } * 2 == replay.size
        return HistMsg("assistant", log + text, reasoning, replay, if (compact) text else log + text)
    }

    companion object {
        const val MAX_REPLAY_BYTES = 32 * 1024
        private const val STEP_LIMIT = 192 * 1024
        private const val SOURCE_LIMIT = 64 * 1024
        private val stepList = ListSerializer(Step.serializer())
        private val sourceList = ListSerializer(Source.serializer())

        fun decode(steps: String, sources: String) = StoredTools(
            if (steps.isEmpty()) emptyList() else runCatching { Http.json.decodeFromString(stepList, steps) }.getOrDefault(emptyList()),
            if (sources.isEmpty()) emptyList() else runCatching { Http.json.decodeFromString(sourceList, sources) }.getOrDefault(emptyList()),
        )

        /** 预算按序列化后的字符数计，UTF-8 最多约 768 KiB。始终保留合法 JSON。 */
        fun encodeSteps(steps: List<Step>, replay: JsonArray?, scope: String?): String {
            if (steps.isEmpty()) return ""
            var left = STEP_LIMIT
            val trimmed = steps.map { step ->
                val result = step.result.take(left)
                left -= result.length
                step.copy(result = result)
            }.toMutableList()
            if (replay != null && scope != null) {
                trimmed[0] = trimmed[0].copy(replay = replay, replayScope = scope)
            }
            val full = Http.json.encodeToString(stepList, trimmed)
            if (full.length <= STEP_LIMIT) return full
            val brief = Http.json.encodeToString(stepList, trimmed.map { it.copy(result = "", replay = null, replayScope = null) })
            return brief.takeIf { it.length <= STEP_LIMIT }.orEmpty()
        }

        fun encodeSources(sources: List<Source>): String {
            if (sources.isEmpty()) return ""
            val rows = sources.take(100)
            val full = Http.json.encodeToString(sourceList, rows)
            if (full.length <= SOURCE_LIMIT) return full
            val brief = rows.take(40).map { it.copy(title = it.title.take(100), snippet = it.snippet.take(320), cited = it.cited.take(200)) }
            return Http.json.encodeToString(sourceList, brief).takeIf { it.length <= SOURCE_LIMIT }.orEmpty()
        }
    }
}
