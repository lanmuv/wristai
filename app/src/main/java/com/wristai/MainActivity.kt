package com.wristai

import android.content.pm.PackageManager
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.wristai.data.db.MsgStatus
import com.wristai.ui.AppRoot
import com.wristai.ui.Permissions
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var pendingGrant: (() -> Unit)? = null

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val cb = pendingGrant
        pendingGrant = null
        if (ok) cb?.invoke() else WristApp.instance.engine.notify("没有获得权限")
    }

    private val permissions = Permissions { permission, onGranted ->
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            onGranted()
        } else {
            pendingGrant = onGranted
            permLauncher.launch(permission)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = WristApp.instance
        setContent { AppRoot(permissions) }

        // 生成中保持亮屏（防止息屏后网络被系统挂起导致回答中断）
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(app.engine.busy, app.voice.speaking, app.settings.state) { busy, speaking, s ->
                    s.ui.keepScreenOn && (busy || speaking != null)
                }.collect { keep ->
                    if (keep) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }

        // 回答完成：震动提示、自动朗读
        lifecycleScope.launch {
            app.engine.finished.collect { msg ->
                val s = app.settings.current
                if (s.ui.haptics) {
                    runCatching {
                        getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
                    }
                }
                if (s.voice.autoRead && msg.status == MsgStatus.DONE) app.voice.speak(msg.id, msg.content)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // 离开界面时停止录音，避免后台占用麦克风耗电
        WristApp.instance.voice.cancelListening()
    }
}
