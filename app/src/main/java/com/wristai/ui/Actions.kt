package com.wristai.ui

import android.Manifest
import androidx.compose.runtime.staticCompositionLocalOf
import com.wristai.WristApp
import com.wristai.data.settings.AppSettings
import com.wristai.ui.common.MenuItem
import com.wristai.ui.common.Overlays
import com.wristai.ui.common.menu
import com.wristai.ui.common.pick
import com.wristai.ui.input.TextRequest
import com.wristai.ui.input.input

/** 运行时权限请求（由 MainActivity 实现） */
fun interface Permissions {
    fun request(permission: String, onGranted: () -> Unit)
}

/** 打开系统的文件选择（由 MainActivity 实现） */
fun interface FilePicker {
    fun open()
}

val LocalFilePicker = staticCompositionLocalOf { FilePicker { } }

val LocalPermissions = staticCompositionLocalOf<Permissions> { Permissions { _, ok -> ok() } }

object Actions {
    private val app get() = WristApp.instance

    /** 语音提问：录音 → 识别 → 直接发送或先编辑 */
    fun voiceAsk(overlays: Overlays, perms: Permissions) {
        val s = app.settings.current
        perms.request(Manifest.permission.RECORD_AUDIO) {
            app.voice.startListening { text ->
                when {
                    text.isBlank() -> app.engine.notify("没听清，请再说一次")
                    s.voice.sendAfterStt -> app.engine.send(text)
                    else -> overlays.input(TextRequest("确认后发送", initial = text) { t -> app.engine.send(t) })
                }
            }
        }
    }

    fun typeAsk(overlays: Overlays) {
        overlays.input(TextRequest("输入消息", hint = "想问点什么？") { t -> if (t.isNotBlank()) app.engine.send(t) })
    }

    fun phrases(overlays: Overlays, s: AppSettings) {
        if (s.quickPhrases.isEmpty()) {
            app.engine.notify("还没有快捷短语，可在 设置 → 快捷短语 添加")
            return
        }
        overlays.menu("快捷短语", s.quickPhrases.map { ph -> MenuItem(ph) { app.engine.send(ph) } })
    }

    /** 选择模型：先选服务商，再选模型 */
    fun pickModel(overlays: Overlays, s: AppSettings, onPick: (providerId: String, model: String) -> Unit) {
        val providers = s.providers.filter { it.enabled }
        if (providers.isEmpty()) {
            app.engine.notify("请先在 设置 → 模型服务 添加服务商")
            return
        }
        fun models(pid: String) {
            val p = providers.first { it.id == pid }
            if (p.models.isEmpty()) {
                app.engine.notify("「${p.name}」还没有模型，请在设置里拉取或手动添加")
                return
            }
            overlays.pick(p.name, p.models.map { it to it }, if (pid == s.providerId) s.model else null) { m -> onPick(pid, m) }
        }
        if (providers.size == 1) models(providers[0].id)
        else overlays.pick("选择服务商", providers.map { it.id to it.name }, s.providerId, subtitle = { id ->
            val p = providers.first { it.id == id }
            "${p.models.size} 个模型" + if (p.apiKey.isBlank()) " · 未填 Key" else ""
        }) { pid -> models(pid) }
    }
}
