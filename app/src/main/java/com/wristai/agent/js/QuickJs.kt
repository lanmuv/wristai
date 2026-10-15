package com.wristai.agent.js

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** QuickJS 沙箱：纯计算，没有文件 / 网络 / 进程访问 */
object QuickJs {
    val available: Boolean = try {
        System.loadLibrary("wristai_qjs")
        true
    } catch (t: Throwable) {
        Log.e("WristAI", "QuickJS 加载失败", t)
        false
    }

    @Serializable
    data class Result(
        val ok: Boolean,
        val result: String? = null,
        val logs: String = "",
        val error: String? = null,
        val stack: String? = null,
        val logsTruncated: Boolean = false,
    )

    private val json = Json { ignoreUnknownKeys = true }

    @JvmStatic
    private external fun nativeEval(code: ByteArray, timeoutMs: Int, memLimitMb: Int): ByteArray

    suspend fun eval(code: String, timeoutMs: Int = 3000, memLimitMb: Int = 32): Result =
        withContext(Dispatchers.Default) {
            if (!available) return@withContext Result(ok = false, error = "JS 引擎在此设备上不可用")
            try {
                val out = nativeEval(code.toByteArray(Charsets.UTF_8), timeoutMs, memLimitMb)
                json.decodeFromString(Result.serializer(), out.toString(Charsets.UTF_8))
            } catch (t: Throwable) {
                Result(ok = false, error = "引擎错误：${t.message}")
            }
        }
}
