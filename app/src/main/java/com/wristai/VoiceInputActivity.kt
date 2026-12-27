package com.wristai

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import com.wristai.ui.theme.WristTheme
import com.wristai.ui.voice.VoiceOverlay
import com.wristai.voice.MicState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 给别的应用用的语音输入（系统标准的 RECOGNIZE_SPEECH），国行手表大多没有自带的。
 * 每次都要用户自己说话、自己点完成，只把识别出来的文字交回去。
 */
class VoiceInputActivity : ComponentActivity() {
    private val voice get() = WristApp.instance.voice

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) listen() else fail("没有麦克风权限")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val ui = WristApp.instance.settings.current.ui
        setContent {
            val mic by voice.mic.collectAsState()
            WristTheme(ui.palette, ui.fontScale) { VoiceOverlay(mic, onFinish = { voice.finishListening() }, onCancel = { voice.cancelListening(); finish() }) }
        }
        // 识别失败、没有设置识别引擎的原因
        lifecycleScope.launch { WristApp.instance.engine.notice.collect { Toast.makeText(applicationContext, it, Toast.LENGTH_LONG).show() } }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) listen()
        else permission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun listen() {
        voice.startListening { text ->
            if (text.isBlank()) return@startListening fail("没听清，请再说一次")
            setResult(RESULT_OK, Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf(text)))
            finish()
        }
        // 没能开始，或者出错结束了
        lifecycleScope.launch {
            voice.mic.first { it is MicState.Idle }
            finish()
        }
    }

    private fun fail(reason: String) {
        Toast.makeText(applicationContext, reason, Toast.LENGTH_SHORT).show()
        finish()
    }

    override fun onStop() {
        super.onStop()
        // 权限窗口也会触发 onStop，那时还没开始录音
        if (voice.mic.value != MicState.Idle) {
            voice.cancelListening()
            finish()
        }
    }
}
