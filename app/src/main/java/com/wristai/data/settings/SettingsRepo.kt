package com.wristai.data.settings

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 设置仓库：整份 AppSettings 序列化成 JSON 后加密落盘。
 * 读：启动时同步读一次（文件很小），之后全部走内存 StateFlow。
 * 写：内存立即生效，磁盘异步写入（先写临时文件再 rename，避免写一半断电损坏）。
 */
class SettingsRepo(context: Context, private val scope: CoroutineScope) {
    private val file = File(context.filesDir, "settings.bin")
    private val writeLock = Mutex()

    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppSettings> = _state.asStateFlow()
    val current: AppSettings get() = _state.value

    private fun load(): AppSettings = try {
        if (!file.exists()) AppSettings(v = CURRENT_VERSION)
        else JSON.decodeFromString(AppSettings.serializer(), KeyVault.decrypt(file.readBytes()).toString(Charsets.UTF_8)).migrated()
    } catch (t: Throwable) {
        Log.e("WristAI", "设置读取失败，使用默认值", t)
        AppSettings(v = CURRENT_VERSION)
    }

    fun update(transform: (AppSettings) -> AppSettings) {
        _state.update(transform)
        persist()
    }

    /** 整体替换（导入备份） */
    fun replace(s: AppSettings) {
        _state.value = s
        persist()
    }

    private fun persist() {
        scope.launch(Dispatchers.IO) {
            writeLock.withLock {
                val snapshot = _state.value
                val bytes = KeyVault.encrypt(JSON.encodeToString(AppSettings.serializer(), snapshot).toByteArray())
                val tmp = File(file.parentFile, "settings.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(file)) {
                    file.delete()
                    tmp.renameTo(file)
                }
            }
        }
    }

    fun exportJson(): String = JSON_PRETTY.encodeToString(AppSettings.serializer(), current)

    fun importJson(text: String): AppSettings = JSON.decodeFromString(AppSettings.serializer(), text).migrated()

    companion object {
        val JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            coerceInputValues = true
        }
        private val JSON_PRETTY = Json(JSON) { prettyPrint = true }
    }
}
