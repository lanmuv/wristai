package com.wristai.data.settings

import android.content.Context
import android.util.Log
import com.wristai.data.db.MemoryExtraction
import kotlinx.coroutines.CancellationException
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
    private val file = SettingsFile(File(context.filesDir, "settings.bin"))
    private val _warning = MutableStateFlow<String?>(null)
    val warning = _warning.asStateFlow()
    private val writeLock = Mutex()

    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppSettings> = _state.asStateFlow()
    val current: AppSettings get() = _state.value

    private fun load(): AppSettings = try {
        file.load { bytes ->
            JSON.decodeFromString(AppSettings.serializer(), KeyVault.decrypt(bytes).toString(Charsets.UTF_8)).migrated()
        } ?: AppSettings(v = CURRENT_VERSION)
    } catch (e: Exception) {
        Log.e("WristAI", "设置读取失败：${e.javaClass.simpleName}")
        _warning.value = "设置读取失败，已改用默认设置；原设置已备份，系统恢复后下次启动会自动还原。"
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
        if (!current.agent.memory || !current.agent.autoMemory) MemoryExtraction.invalidate()
        scope.launch(Dispatchers.IO) {
            writeLock.withLock {
                try {
                    file.save { encryptedBefore ->
                        val snapshot = JSON.encodeToString(AppSettings.serializer(), _state.value)
                        KeyVault.encrypt(snapshot.toByteArray(), allowPlain = !encryptedBefore)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("WristAI", "设置保存失败：${e.javaClass.simpleName}")
                    _warning.value = "设置加密或写入失败，原文件已保留。请检查存储空间并重启重试。"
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

/**
 * 设置文件的读写保护：
 * - 读取失败（KeyStore 暂时不可用、密钥丢失、文件损坏）时，把原文件挪到 settings.bad 保留，然后照常使用默认值并允许保存，
 *   不会因为一次读取失败就永远存不了设置；
 * - 下次启动时先试着读 settings.bad，能读了（KeyStore 恢复）就把它还原回来；
 * - 原文件已加密时，保存不会降级成明文（见 [encrypted]）。
 */
internal class SettingsFile(private val file: File) {
    private val bad = File(file.parentFile, file.name.removeSuffix(".bin") + ".bad")

    /** 当前磁盘上的设置是否是加密格式（决定 KeyStore 不可用时能否退回明文） */
    var encrypted = false
        private set

    fun load(decode: (ByteArray) -> AppSettings): AppSettings? {
        if (bad.exists()) {
            val bytes = bad.readBytes()
            val restored = runCatching { decode(bytes) }.getOrNull()
            if (restored != null) {
                // 之前读不了的原设置现在能读了：还原它（期间用默认值做的改动作废）
                if (bad.renameTo(file) || run { file.writeBytes(bytes); bad.delete() }) {
                    encrypted = isEncrypted(bytes)
                    return restored
                }
            }
        }
        if (!file.exists()) return null
        val bytes = file.readBytes()
        encrypted = isEncrypted(bytes)
        return try {
            decode(bytes)
        } catch (e: Exception) {
            // 只保留第一份读不了的原文件；之后用默认值写新文件
            if (!bad.exists() && !file.renameTo(bad)) {
                bad.writeBytes(bytes)
                file.delete()
            }
            throw e
        }
    }

    fun save(bytesOf: (encryptedBefore: Boolean) -> ByteArray) {
        val bytes = bytesOf(encrypted || bad.exists())
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            tmp.outputStream().use { it.write(bytes); it.fd.sync() }
            // 在同一目录原子替换，失败时不删除旧文件。
            check(tmp.renameTo(file)) { "设置替换失败" }
            encrypted = isEncrypted(bytes)
        } finally {
            tmp.delete()
        }
    }

    private fun isEncrypted(b: ByteArray) = b.isNotEmpty() && b[0] == 1.toByte()
}
