package com.wristai

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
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
import com.wristai.data.Attachments
import com.wristai.data.db.MsgStatus
import com.wristai.ui.AppRoot
import com.wristai.ui.Incoming
import com.wristai.ui.Permissions
import com.wristai.ui.SharedText
import com.wristai.ui.common.CrownBus
import com.wristai.voice.MicState
import kotlinx.coroutines.flow.MutableStateFlow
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

    private val shared = MutableStateFlow<SharedText?>(null)

    private val fileLauncher = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { attach(it) }

    private fun attach(uris: List<Uri>) {
        val app = WristApp.instance
        uris.take(Attachments.MAX_COUNT).forEach { uri -> app.engine.attach { Attachments.import(app, uri) } }
    }

    private fun pickFiles() {
        fun missing() = WristApp.instance.engine.notify("手表上没有文件管理器，可以从手机传")
        // 有些手表放了一个只会退出的空壳顶替文件管理器
        val target = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").resolveActivity(packageManager)
        if (target?.packageName?.endsWith(".frameworkpackagestubs") == true) return missing()
        try {
            fileLauncher.launch("*/*")
        } catch (_: ActivityNotFoundException) {
            missing()
        }
    }

    /** 点通知回到那个会话；别的应用分享来的文字和文件 */
    private fun handle(intent: Intent) {
        // 从最近任务里重新打开时，系统会把上次的 intent 再给一遍
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val session = intent.getLongExtra(SESSION, 0)
        if (session != 0L) WristApp.instance.engine.openSession(session)
        val uris = Incoming.uris(intent)
        if (uris.isNotEmpty()) attach(uris) else Incoming.text(intent)?.let { shared.value = it }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = WristApp.instance
        if (savedInstanceState == null) handle(intent)
        setContent { AppRoot(permissions, ::pickFiles, shared) }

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
                // 不在前台时由通知来震动
                if (s.ui.haptics && (app.inForeground || !s.ui.notifyDone)) {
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

    companion object {
        /** 通知要打开的会话 */
        const val SESSION = "session"
    }
}
