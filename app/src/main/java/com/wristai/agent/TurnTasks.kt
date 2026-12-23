package com.wristai.agent

import com.wristai.data.db.MessageEntity
import com.wristai.data.settings.SearchMode
import com.wristai.llm.LlmException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * scope 用 Main.immediate，申请、停止和释放都在主线程。后台发布时在同一把锁内
 * 检查代次并写状态，避免看门狗释放后旧任务覆盖新一轮。
 */
internal class TurnTasks(
    private val scope: CoroutineScope,
    private val onBusy: (Boolean) -> Unit,
    private val onStopping: () -> Unit,
    private val onClear: () -> Unit,
    private val worker: CoroutineDispatcher = Dispatchers.Default,
) {
    private var gen = 0L
    private var job: Job? = null

    @Synchronized
    fun publish(id: Long, action: () -> Unit): Boolean {
        if (id != gen || job?.isActive != true) return false
        action()
        return true
    }

    fun start(block: suspend (Long) -> Unit) {
        scope.launch {
            synchronized(this@TurnTasks) {
                if (job != null) return@launch
                val id = ++gen
                val task = scope.launch(worker, start = CoroutineStart.LAZY) { block(id) }
                job = task
                // 即使协程体还没执行就被取消，也会收尾。
                task.invokeOnCompletion { scope.launch { release(id, task) } }
                onBusy(true)
                task.start()
            }
        }
    }

    fun stop() {
        scope.launch {
            val task = job ?: return@launch
            val id = gen
            if (!task.isActive) return@launch
            task.cancel()
            synchronized(this@TurnTasks) {
                if (job === task && gen == id) onStopping()
            }
            delay(3000)
            if (!task.isCompleted) release(id, task)
        }
    }

    @Synchronized
    private fun release(id: Long, task: Job) {
        if (id != gen || job !== task) return
        job = null
        onClear()
        onBusy(false)
    }
}

/** 至少保留 keep 条；切在用户问题之前，避免把对应回答留在历史开头又被丢掉。 */
internal fun compressionEnd(messages: List<MessageEntity>, keep: Int): Int {
    for (i in messages.size - keep.coerceAtLeast(2) downTo 1) {
        if (messages[i].role == "user") return i
    }
    return 0
}

/** 历史超过条数上限时，每次整块丢掉的条数上限（而不是每轮丢一条，那样每轮都整段缓存失效） */
private const val WINDOW_STEP = 40

/**
 * 历史共 [total] 条、上限 [limit] 条时，从最早处丢掉几条。按块丢，前缀才能连续多轮不变；
 * 块不超过上限的一半，所以至少还留着 limit / 2 条（上限只有 20 条时不能一次丢掉 40 条）。
 */
internal fun historyDrop(total: Int, limit: Int): Int {
    if (total <= limit) return 0
    val step = minOf(WINDOW_STEP, limit / 2).coerceAtLeast(1)
    return (total - limit + step - 1) / step * step
}

internal data class SearchAccess(val native: Boolean, val client: Boolean)

internal fun searchAccess(mode: SearchMode, nativeAvailable: Boolean, clientAvailable: Boolean) = SearchAccess(
    native = nativeAvailable && (mode == SearchMode.AUTO || mode == SearchMode.NATIVE),
    client = clientAvailable && (mode == SearchMode.CLIENT || (mode == SearchMode.AUTO && !nativeAvailable)),
)

/** 轮数包含服务端 pause_turn。最后一次请求不再授权任何工具。 */
internal class ToolRounds(maxRounds: Int) {
    private var remaining = maxRounds.coerceIn(0, 64)
    val finalRequest get() = remaining == 0

    fun continueTurn(hasCalls: Boolean, stop: String): Boolean {
        if (!hasCalls && stop != "pause_turn") return false
        if (finalRequest) throw LlmException("达到工具轮数上限，模型未给出最终回答")
        remaining--
        return true
    }
}
