package com.wristai.ui.settings

import android.app.Activity
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import com.wristai.ui.common.ActionButton
import com.wristai.ui.common.Hint
import com.wristai.ui.common.Overlays
import com.wristai.ui.common.Page
import com.wristai.update.LatestInfo
import com.wristai.update.Updater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** 新版本说明、下载和安装 */
@Composable
fun UpdatePage(info: LatestInfo, close: () -> Unit) {
    val activity = LocalContext.current as Activity
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    Page("新版本 ${info.versionName}") {
        if (info.notes.isNotBlank()) item { Hint(info.notes) }
        item {
            ActionButton(status.ifEmpty { "下载并安装" }, enabled = status.isEmpty()) {
                status = "准备下载…"
                scope.launch {
                    try {
                        val file = Updater.download(activity, info) { pct -> status = "下载 $pct%" }
                        if (!Updater.install(activity, file)) notify("请允许「安装未知应用」后再点一次")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        notify("更新失败：${e.message}")
                    } finally {
                        status = ""
                    }
                }
            }
        }
        item { ActionButton("以后再说", onClick = close) }
    }
}

/** 打开应用后悄悄查一次更新，每天最多一次；同一个版本只提醒一次 */
@Composable
fun UpdateReminder(overlays: Overlays) {
    LaunchedEffect(Unit) {
        if (!app.settings.current.ui.updateReminder) return@LaunchedEffect
        val prefs = app.getSharedPreferences("updates", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        // 时间被改到过去时也要能再查
        if (now - prefs.getLong("checked", 0) in 0 until DAY) return@LaunchedEffect
        delay(4000)
        val info = try {
            Updater.check()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@LaunchedEffect
        }
        prefs.edit().putLong("checked", now).apply()
        if (!Updater.hasUpdate(info) || prefs.getInt("reminded", 0) >= info.versionCode) return@LaunchedEffect
        // 不打断正在做的事
        combine(snapshotFlow { overlays.isEmpty }, app.engine.busy) { idle, busy -> idle && !busy }.first { it }
        prefs.edit().putInt("reminded", info.versionCode).apply()
        overlays.push { close -> UpdatePage(info, close) }
    }
}

private const val DAY = 24 * 3600_000L
