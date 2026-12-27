package com.wristai.agent

import com.wristai.data.settings.Protocol
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.Vendor
import com.wristai.llm.HistMsg
import com.wristai.llm.Http
import com.wristai.llm.Source
import kotlinx.serialization.builtins.ListSerializer
import java.security.MessageDigest

/** 原始消息大约多少字节一个 token（2026-12 实测 4.9） */
internal const val REPLAY_BYTES_PER_TOKEN = 5

/**
 * 原样回传的总量上限（字节）。带搜索的回答一条就有约 100 KB，丢掉旧的会让后面整段缓存作废，
 * 所以比压缩的触发点稍高，先压缩、后丢弃。手表每次请求都要把它们重新上传一遍，总共不能超过 1 MiB（约 21 万 token）：
 * 压缩阈值选到 256k 以上时是先丢，丢的几条改用明文记录，对话内容不受影响。
 */
internal fun replayBudget(compressAt: Int): Int =
    (compressAt * 6L).coerceIn(96L * 1024, MAX_REPLAY_TOTAL.toLong()).toInt()
internal const val MAX_REPLAY_TOTAL = 1024 * 1024

/** 单条回答的上限：一行数据太大，数据库读不出来 */
internal const val MAX_REPLAY_BYTES = 384 * 1024

/**
 * 超出 [budget] 时要丢掉最早的几条（改用明文记录）。一次丢到只剩一半：
 * 每丢一次，后面的缓存就全部失效一次，不能每轮都丢。最新一条总是留着。[sizes] 从旧到新。
 */
internal fun replayDrop(sizes: List<Int>, budget: Int): Int {
    var total = sizes.sumOf { it.toLong() }
    if (total <= budget) return 0
    var n = 0
    while (n < sizes.size - 1 && total > budget / 2) total -= sizes[n++]
    return n
}

/** 仅允许同一服务商、端点和模型重放。绝不把地址、Key 或签名写到提示文本。 */
internal fun replayScope(p: ProviderConfig, model: String): String? {
    if (p.vendor != Vendor.DEEPSEEK || p.protocol != Protocol.ANTHROPIC) return null
    val identity = listOf(p.id, p.baseUrl.trimEnd('/'), model).joinToString("\u0000")
    return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
}

internal data class StoredTools(val steps: List<Step>, val sources: List<Source>) {
    /** 没有原始消息可回传时的后备：正文前面附上明文工具记录 */
    fun history(text: String, reasoning: String, limit: Int) = HistMsg("assistant", ToolLog.build(steps, sources, limit) + text, reasoning)

    companion object {
        private const val STEP_LIMIT = 192 * 1024
        private const val SOURCE_LIMIT = 64 * 1024
        private val stepList = ListSerializer(Step.serializer())
        private val sourceList = ListSerializer(Source.serializer())

        fun decode(steps: String, sources: String) = StoredTools(
            if (steps.isEmpty()) emptyList() else runCatching { Http.json.decodeFromString(stepList, steps) }.getOrDefault(emptyList()),
            if (sources.isEmpty()) emptyList() else runCatching { Http.json.decodeFromString(sourceList, sources) }.getOrDefault(emptyList()),
        )

        /** 预算按序列化后的字符数计，UTF-8 最多约 768 KiB。始终保留合法 JSON。 */
        fun encodeSteps(steps: List<Step>): String {
            if (steps.isEmpty()) return ""
            var left = STEP_LIMIT
            val trimmed = steps.map { step ->
                val result = step.result.take(left)
                left -= result.length
                step.copy(result = result)
            }
            // JSON 转义会让长度超出预算：逐级缩短每步的结果，而不是一超就把全部结果丢光
            for (cap in intArrayOf(Int.MAX_VALUE, 24_000, 12_000, 6_000, 2_000)) {
                val json = Http.json.encodeToString(stepList, trimmed.map { it.copy(result = it.result.take(cap)) })
                if (json.length <= STEP_LIMIT) return json
            }
            val brief = Http.json.encodeToString(stepList, trimmed.map { it.copy(result = "") })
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
