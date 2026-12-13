package com.wristai.data.db

import androidx.room.Dao
import androidx.room.Insert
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

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE sessionId = :sid ORDER BY id")
    fun observe(sid: Long): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE sessionId = :sid ORDER BY id")
    suspend fun list(sid: Long): List<MessageEntity>

    @Query("SELECT id FROM messages WHERE sessionId = :sid ORDER BY id")
    suspend fun ids(sid: Long): List<Long>

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun get(id: Long): MessageEntity?

    @Insert
    suspend fun insert(m: MessageEntity): Long

    @Insert
    suspend fun insertAll(m: List<MessageEntity>)

    @Update
    suspend fun update(m: MessageEntity)

    /** 终态落库后，排队中的旧快照不能再修改这条消息。 */
    @Query("""UPDATE messages SET content = :content, reasoning = :reasoning, reasoningMs = :reasoningMs,
        steps = :steps, sources = :sources, inputTokens = :inputTokens, outputTokens = :outputTokens,
        durationMs = :durationMs WHERE id = :id AND status = 1""")
    suspend fun saveSnapshot(
        id: Long, content: String, reasoning: String, reasoningMs: Long, steps: String,
        sources: String, inputTokens: Int, outputTokens: Int, durationMs: Long,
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

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memories ORDER BY id DESC")
    fun observeAll(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories ORDER BY id DESC")
    suspend fun all(): List<MemoryEntity>

    @Insert
    suspend fun insert(m: MemoryEntity): Long

    @Update
    suspend fun update(m: MemoryEntity)

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM memories")
    suspend fun clear()

    /** 只保留最新的 keep 条 */
    @Query("DELETE FROM memories WHERE id NOT IN (SELECT id FROM memories ORDER BY id DESC LIMIT :keep)")
    suspend fun trim(keep: Int)

    @Transaction
    suspend fun replaceAll(items: List<MemoryEntity>) {
        clear()
        items.forEach { insert(it.copy(id = 0)) }
    }
}
