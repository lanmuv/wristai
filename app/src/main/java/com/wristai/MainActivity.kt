package com.wristai

import android.content.pm.PackageManager
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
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
import com.wristai.ui.common.CrownBus
import com.wristai.voice.MicState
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
                // 录音期间无条件亮屏：息屏会让录音中断、识别失败
                // 等用户回答提问时不算「生成中」：没人看着就让它正常息屏，否则会一直亮到没电
                combine(app.engine.busy, app.engine.ask, app.voice.speaking, app.voice.mic, app.settings.state) { busy, ask, speaking, mic, s ->
                    mic != MicState.Idle || (s.ui.keepScreenOn && ((busy && ask == null) || speaking != null))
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
                if (s.voice.autoRead && msg.sessionId == app.engine.sessionId.value && msg.status == MsgStatus.DONE) app.voice.speak(msg.id, msg.content)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // 离开界面时结束录音并照常识别（不丢已说的内容），避免后台一直占用麦克风
        WristApp.instance.voice.finishListening()
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean =
        CrownBus.onGenericMotion(ev, ViewConfiguration.get(this)) || super.dispatchGenericMotionEvent(ev)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        CrownBus.onKey(event, resources.displayMetrics.density) || super.dispatchKeyEvent(event)
}
