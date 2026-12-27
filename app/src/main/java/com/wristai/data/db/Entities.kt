package com.wristai.data.db

import androidx.compose.runtime.Immutable
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Immutable
@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    /** 用户手动改名后不再被自动标题覆盖 */
    val titleLocked: Boolean = false,
    val starred: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    /** 上下文压缩产生的摘要，覆盖 id <= summarizedUpTo 的消息 */
    val summary: String = "",
    val summarizedUpTo: Long = 0,
    /** 最近一次回答的追问建议（JSON 字符串数组） */
    val suggestions: String = "",
)

object MsgStatus {
    const val DONE = 0
    const val STREAMING = 1
    const val ERROR = 2
    const val STOPPED = 3
}

@Immutable
@Entity(
    tableName = "messages",
    indices = [Index("sessionId")],
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    /** "user" | "assistant" */
    val role: String,
    val content: String,
    val reasoning: String = "",
    val reasoningMs: Long = 0,
    /** 工具调用 / 搜索步骤（JSON，见 Step） */
    val steps: String = "",
    /** 引用来源（JSON，见 Source） */
    val sources: String = "",
    val status: Int = MsgStatus.DONE,
    val error: String = "",
    val model: String = "",
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    /** 整条回答的总耗时（毫秒，含思考、工具和输出）；0 表示旧版本没记录 */
    @ColumnInfo(defaultValue = "0") val durationMs: Long = 0,
    /** inputTokens 里命中上下文缓存的部分（各次请求累计） */
    @ColumnInfo(defaultValue = "0") val cachedTokens: Int = 0,
    /** 最后一次请求的上下文大小，约等于这条回答结束时的上下文占用 */
    @ColumnInfo(defaultValue = "0") val contextTokens: Int = 0,
    /** 这条回答一共发了几次模型请求（工具调用每轮一次） */
    @ColumnInfo(defaultValue = "0") val requests: Int = 0,
    /** 刚发出问题时（还没搜索、没调用工具）的输入量，和其中命中缓存的部分：看以前的对话有没有命中 */
    @ColumnInfo(defaultValue = "0") val headTokens: Int = 0,
    @ColumnInfo(defaultValue = "0") val headCached: Int = 0,
    /** 用户消息带的图片和文件（JSON，见 Attachment） */
    @ColumnInfo(defaultValue = "") val attachments: String = "",
    /** 附件大约相当于多少字，算上下文大小时用 */
    @ColumnInfo(defaultValue = "0") val extraChars: Int = 0,
)

/** 一段思考的译文。[start] 是这段在 reasoning 里的起点，只给人看，不会发给模型 */
@Entity(
    tableName = "translations",
    primaryKeys = ["messageId", "start"],
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["messageId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class TranslationEntity(val messageId: Long, val start: Int, val text: String)

/** 每天每个模型的用量。单独记账，删掉会话也不会少 */
@Immutable
@Entity(tableName = "usage", primaryKeys = ["day", "model"])
data class UsageEntity(
    /** 本地日期 yyyy-MM-dd */
    val day: String,
    val model: String,
    /** 完整回答了几次 */
    val answers: Int = 0,
    /** 发了几次请求，包括标题、追问、翻译这些辅助调用 */
    val requests: Int = 0,
    val input: Long = 0,
    /** input 里命中缓存的部分 */
    val cached: Long = 0,
    val output: Long = 0,
)

/**
 * 一条回答当时和接口来回的原始消息（思考、搜索结果、工具调用，JSON 数组）。
 * 下一轮逐字回传，前缀才和服务端缓存的一致；单独放一张表，列表和导出都不会误读到它。
 */
@Entity(
    tableName = "replays",
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["messageId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class ReplayEntity(
    @PrimaryKey val messageId: Long,
    /** 服务商 + 地址 + 模型的摘要：只有完全相同时才能回传 */
    val scope: String,
    val data: String,
    val bytes: Int,
)

@Immutable
@Entity(tableName = "memories")
data class MemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val text: String,
    val createdAt: Long = System.currentTimeMillis(),
)
