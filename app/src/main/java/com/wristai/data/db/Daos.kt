package com.wristai.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface SessionDao {
    /** 收藏置顶，其余按最近更新排序 */
    @Query("SELECT * FROM sessions ORDER BY starred DESC, updatedAt DESC")
    fun observeAll(): Flow<List<SessionEntity>>

    @Query("SELECT * FROM sessions ORDER BY starred DESC, updatedAt DESC")
    suspend fun all(): List<SessionEntity>

    @Query("SELECT * FROM sessions WHERE id = :id")
    fun observe(id: Long): Flow<SessionEntity?>

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun get(id: Long): SessionEntity?

    @Insert
    suspend fun insert(s: SessionEntity): Long

    @Update
    suspend fun update(s: SessionEntity)

    @Query("UPDATE sessions SET title = :title, titleLocked = :locked WHERE id = :id")
    suspend fun rename(id: Long, title: String, locked: Boolean)

    @Query("""UPDATE sessions SET title = :title WHERE id = :id AND titleLocked = 0
        AND EXISTS (SELECT 1 FROM messages WHERE sessionId = :id AND id = :answerId)""")
    suspend fun autoTitle(id: Long, answerId: Long, title: String)

    @Query("""UPDATE sessions SET suggestions = :json WHERE id = :id
        AND (SELECT MAX(id) FROM messages WHERE sessionId = :id) = :answerId""")
    suspend fun latestSuggestions(id: Long, answerId: Long, json: String)

    @Query("UPDATE sessions SET summary = '', summarizedUpTo = 0 WHERE id = :sid AND summarizedUpTo >= :changedId")
    suspend fun invalidateSummary(sid: Long, changedId: Long)

    @Query("UPDATE sessions SET starred = :starred WHERE id = :id")
    suspend fun setStarred(id: Long, starred: Boolean)

    @Query("UPDATE sessions SET updatedAt = :t WHERE id = :id")
    suspend fun touch(id: Long, t: Long = System.currentTimeMillis())

    @Query("UPDATE sessions SET suggestions = :json WHERE id = :id")
    suspend fun setSuggestions(id: Long, json: String)

    @Query("UPDATE sessions SET summary = :summary, summarizedUpTo = :upTo WHERE id = :id")
    suspend fun setSummary(id: Long, summary: String, upTo: Long)

    @Query("DELETE FROM sessions WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM sessions WHERE starred = 0")
    suspend fun deleteUnstarred()

    /** 删掉没有任何消息的空会话（新建后没用过的） */
    @Query("DELETE FROM sessions WHERE id != :keep AND id NOT IN (SELECT DISTINCT sessionId FROM messages)")
    suspend fun deleteEmpty(keep: Long)
}

data class ToolRow(val id: Long, val steps: String, val sources: String)
data class MessageDetails(val reasoning: String, val steps: String, val sources: String)
data class ExportRow(
    val id: Long, val role: String, val content: String, val reasoning: String, val createdAt: Long,
    val status: Int, val sources: String,
    val inputTokens: Int, val outputTokens: Int, val cachedTokens: Int, val contextTokens: Int,
    val requests: Int, val headTokens: Int, val headCached: Int,
)
data class MessageWeight(val id: Long, val chars: Int, val replayBytes: Int)
/** 一条回答有没有过程、来源和做好的网页：列表先占好位置，内容显示到时再读 */
data class MessageFlags(val id: Long, val process: Boolean, val sources: Boolean, val page: Boolean)
data class UserExcerpt(val id: Long, val content: String)

// 兼容旧版的超大记录，避免一次把超出 CursorWindow 的工具 JSON 搬到应用进程。
private const val TOOL_COLUMNS = "CASE WHEN length(CAST(steps AS BLOB)) <= 1048576 THEN steps ELSE '' END AS steps, " +
    "CASE WHEN length(CAST(sources AS BLOB)) <= 393216 THEN sources ELSE '' END AS sources"
private const val DISPLAY_COLUMNS = "id, sessionId, role, content, reasoningMs, status, error, model, " +
    "inputTokens, outputTokens, createdAt, durationMs, cachedTokens, contextTokens, requests, headTokens, headCached, attachments, extraChars, '' AS steps, '' AS sources"
private const val HISTORY_FILTER = "sessionId = :sid AND id > :upTo AND status IN (0,3) AND content != ''"

@Dao
interface MessageDao {
    /** 聊天列表不携带步骤、引用、思考全文；只有屏幕内的回答按需读取详情。 */
    @Query("SELECT " + DISPLAY_COLUMNS + ", '' AS reasoning FROM messages WHERE sessionId = :sid ORDER BY id")
    fun observe(sid: Long): Flow<List<MessageEntity>>

    @Query("SELECT id, (length(steps) > 2 OR reasoning != '') AS process, length(sources) > 2 AS sources, " +
        "instr(steps, '\"page\":\"p') > 0 AS page FROM messages WHERE id IN (:ids)")
    suspend fun flags(ids: List<Long>): List<MessageFlags>

    @Query("SELECT attachments FROM messages WHERE attachments != ''")
    suspend fun allAttachments(): List<String>

    @Query("UPDATE messages SET attachments = :json WHERE id = :id")
    suspend fun setAttachments(id: Long, json: String)

    @Query("SELECT reasoning, " + TOOL_COLUMNS + " FROM messages WHERE id = :id")
    suspend fun details(id: Long): MessageDetails?

    @Query("SELECT id, " + TOOL_COLUMNS + " FROM messages WHERE id IN (:ids)")
    suspend fun tools(ids: List<Long>): List<ToolRow>

    @Query("SELECT " + DISPLAY_COLUMNS + ", CASE WHEN :withReasoning THEN reasoning ELSE '' END AS reasoning " +
        "FROM messages WHERE " + HISTORY_FILTER + " ORDER BY id DESC LIMIT :limit")
    suspend fun recent(sid: Long, upTo: Long, limit: Int, withReasoning: Boolean): List<MessageEntity>

    /**
     * 每条历史消息大约多大：能原样回传的按原始消息的字节数，其余按正文加工具数据的字数
     *（工具数据最多按 [toolCap] 字算，实际回传时有同样的上限）
     */
    @Query("SELECT id, length(content) + extraChars + MIN(length(steps) + length(sources), :toolCap) AS chars, " +
        "COALESCE((SELECT bytes FROM replays WHERE messageId = messages.id AND scope = :scope), 0) AS replayBytes " +
        "FROM messages WHERE " + HISTORY_FILTER)
    suspend fun weights(sid: Long, upTo: Long, toolCap: Int, scope: String): List<MessageWeight>

    @Query("SELECT id FROM messages WHERE " + HISTORY_FILTER + " ORDER BY id")
    suspend fun historyIds(sid: Long, upTo: Long): List<Long>

    @Query("""SELECT id, substr(content, 1, 6000) AS content FROM messages
        WHERE sessionId = :sid AND role = 'user' AND status = 0 AND id < :answerId AND content != ''
        ORDER BY id DESC LIMIT 1""")
    suspend fun previousUser(sid: Long, answerId: Long): UserExcerpt?

    @Query("SELECT COUNT(*) FROM messages WHERE sessionId = :sid AND role = 'assistant' AND status = 0 AND content != ''")
    suspend fun answerCount(sid: Long): Int

    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE id = :id)")
    suspend fun exists(id: Long): Boolean

    @Query("SELECT id, role, content, reasoning, createdAt, status, sources, inputTokens, outputTokens, " +
        "cachedTokens, contextTokens, requests, headTokens, headCached FROM messages WHERE sessionId = :sid ORDER BY id")
    suspend fun exportRows(sid: Long): List<ExportRow>

    /** 把会话里 id <= upTo 的消息（不含生成中的）复制到另一个会话，顺序不变 */
    @Query("""INSERT INTO messages (sessionId, role, content, reasoning, reasoningMs, steps, sources, status, error, model,
        inputTokens, outputTokens, createdAt, durationMs, cachedTokens, contextTokens, requests, headTokens, headCached,
        attachments, extraChars)
        SELECT :target, role, content, reasoning, reasoningMs, steps, sources, status, error, model,
        inputTokens, outputTokens, createdAt, durationMs, cachedTokens, contextTokens, requests, headTokens, headCached,
        attachments, extraChars
        FROM messages WHERE sessionId = :sid AND id <= :upTo AND status != 1 ORDER BY id""")
    suspend fun copyTo(sid: Long, target: Long, upTo: Long)

    @Query("SELECT COUNT(*) FROM messages WHERE sessionId = :sid AND id <= :upTo AND status != 1")
    suspend fun countUpTo(sid: Long, upTo: Long): Int

    @Query("SELECT id FROM messages WHERE sessionId = :sid ORDER BY id LIMIT 1 OFFSET :index")
    suspend fun nthId(sid: Long, index: Int): Long?

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun get(id: Long): MessageEntity?

    @Insert
    suspend fun insert(m: MessageEntity): Long

    @Insert
    suspend fun insertAll(m: List<MessageEntity>): List<Long>

    @Update
    suspend fun update(m: MessageEntity)

    /** 终态落库后，排队中的旧快照不能再修改这条消息。 */
    @Query("""UPDATE messages SET content = :content, reasoning = :reasoning, reasoningMs = :reasoningMs,
        steps = :steps, sources = :sources, inputTokens = :inputTokens, outputTokens = :outputTokens,
        durationMs = :durationMs, cachedTokens = :cachedTokens, contextTokens = :contextTokens, requests = :requests,
        headTokens = :headTokens, headCached = :headCached WHERE id = :id AND status = 1""")
    suspend fun saveSnapshot(
        id: Long, content: String, reasoning: String, reasoningMs: Long, steps: String,
        sources: String, inputTokens: Int, outputTokens: Int, durationMs: Long,
        cachedTokens: Int, contextTokens: Int, requests: Int, headTokens: Int, headCached: Int,
    )

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM messages WHERE sessionId = :sid AND id >= :fromId")
    suspend fun deleteFrom(sid: Long, fromId: Long)

    /** 进程被杀时可能残留「生成中」的消息，启动时统一标记为已中断 */
    @Query("UPDATE messages SET status = 3 WHERE status = 1")
    suspend fun markInterrupted()

    @Query("SELECT COUNT(*) FROM messages WHERE sessionId = :sid")
    suspend fun count(sid: Long): Int
}

data class ReplaySize(val messageId: Long, val bytes: Int)

@Dao
interface ReplayDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(r: ReplayEntity)

    @Query("SELECT messageId, bytes FROM replays WHERE scope = :scope AND messageId IN (SELECT id FROM messages WHERE sessionId = :sid) ORDER BY messageId")
    suspend fun sizes(sid: Long, scope: String): List<ReplaySize>

    @Query("SELECT data FROM replays WHERE messageId = :id")
    suspend fun data(id: Long): String?

    @Query("SELECT messageId FROM replays WHERE messageId <= :upTo AND messageId IN (SELECT id FROM messages WHERE sessionId = :sid)")
    suspend fun idsUpTo(sid: Long, upTo: Long): List<Long>

    @Query("INSERT OR REPLACE INTO replays (messageId, scope, data, bytes) SELECT :to, scope, data, bytes FROM replays WHERE messageId = :from")
    suspend fun copy(from: Long, to: Long)

    @Query("DELETE FROM replays WHERE messageId IN (:ids)")
    suspend fun delete(ids: List<Long>)

    @Query("DELETE FROM replays WHERE scope = :scope AND messageId IN (SELECT id FROM messages WHERE sessionId = :sid)")
    suspend fun deleteScope(sid: Long, scope: String)

    @Query("DELETE FROM replays WHERE messageId <= :upTo AND messageId IN (SELECT id FROM messages WHERE sessionId = :sid)")
    suspend fun deleteUpTo(sid: Long, upTo: Long)

    /** 服务端缓存最多留几天，太久没聊的会话不再占空间。还在聊的会话整个留着：只删旧的那些，后面的缓存会跟着作废 */
    @Query("DELETE FROM replays WHERE messageId IN (SELECT id FROM messages WHERE sessionId IN (SELECT id FROM sessions WHERE updatedAt < :before))")
    suspend fun deleteBefore(before: Long)
}

@Dao
interface TranslationDao {
    @Query("SELECT * FROM translations WHERE messageId = :id")
    fun observe(id: Long): Flow<List<TranslationEntity>>

    /** 消息已经删掉时外键会拒绝写入，调用方要能接受失败 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(t: TranslationEntity)
}

@Dao
interface UsageDao {
    @Query("SELECT * FROM usage ORDER BY day DESC")
    fun observeAll(): Flow<List<UsageEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun create(u: UsageEntity)

    @Query("""UPDATE usage SET answers = answers + :answers, requests = requests + :requests, input = input + :input,
        cached = cached + :cached, output = output + :output WHERE day = :day AND model = :model""")
    suspend fun increase(day: String, model: String, answers: Int, requests: Int, input: Long, cached: Long, output: Long)

    @Transaction
    suspend fun add(u: UsageEntity) {
        create(UsageEntity(u.day, u.model))
        increase(u.day, u.model, u.answers, u.requests, u.input, u.cached, u.output)
    }

    @Query("DELETE FROM usage")
    suspend fun clear()
}

/** 清除记忆或关掉自动提取后，旧请求即使返回也不能写回。 */
internal object MemoryExtraction {
    const val LIMIT = 150
    private val revision = java.util.concurrent.atomic.AtomicLong()
    fun invalidate() { revision.incrementAndGet() }
    fun current() = revision.get()
}

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memories ORDER BY id DESC")
    fun observeAll(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories ORDER BY id DESC")
    suspend fun all(): List<MemoryEntity>

    @Insert
    suspend fun insert(m: MemoryEntity): Long

    @Transaction
    suspend fun add(m: MemoryEntity): Long {
        val id = insert(m)
        trim(MemoryExtraction.LIMIT)
        return id
    }

    @Update
    suspend fun update(m: MemoryEntity)

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun deleteRow(id: Long)

    @Query("DELETE FROM memories")
    suspend fun deleteAll()

    @Transaction
    suspend fun delete(id: Long) {
        MemoryExtraction.invalidate()
        deleteRow(id)
    }

    @Transaction
    suspend fun clear() {
        MemoryExtraction.invalidate()
        deleteAll()
    }

    /** 只保留最新的 keep 条 */
    @Query("DELETE FROM memories WHERE id NOT IN (SELECT id FROM memories ORDER BY id DESC LIMIT :keep)")
    suspend fun trim(keep: Int)

    @Transaction
    suspend fun replaceAll(items: List<MemoryEntity>) {
        clear()
        items.forEach { insert(it.copy(id = 0)) }
    }
}
