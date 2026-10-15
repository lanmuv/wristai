package com.wristai

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.focusable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.wristai.agent.js.QuickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** M0 设备诊断页：确认 ABI、网络、QuickJS、输入法、表冠事件 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                val scope = rememberCoroutineScope()
                var net by remember { mutableStateOf("未测试") }
                var js by remember { mutableStateOf("未测试") }
                var rotary by remember { mutableIntStateOf(0) }
                var text by remember { mutableStateOf("") }
                val focus = remember { FocusRequester() }
                ScalingLazyColumn(
                    Modifier
                        .onRotaryScrollEvent { rotary++; false }
                        .focusRequester(focus)
                        .focusable(),
                ) {
                    item { Text("腕上AI · 设备诊断") }
                    item { Text("Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}", fontSize = 12.sp) }
                    item { Text("ABI: ${Build.SUPPORTED_ABIS.joinToString()}", fontSize = 12.sp) }
                    item { Text("机型: ${Build.MANUFACTURER} ${Build.MODEL}", fontSize = 12.sp) }
                    item { Text("表冠事件: $rotary", fontSize = 12.sp) }
                    item {
                        Chip(onClick = {
                            scope.launch {
                                net = "测试中…"
                                net = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val t = System.currentTimeMillis()
                                        OkHttpClient().newCall(Request.Builder().url("https://api.deepseek.com").build())
                                            .execute().use { "HTTP ${it.code} · ${System.currentTimeMillis() - t}ms" }
                                    }.getOrElse { "失败: ${it.message}" }
                                }
                            }
                        }, label = { Text("网络: $net", fontSize = 12.sp) })
                    }
                    item {
                        Chip(onClick = {
                            scope.launch {
                                val r = QuickJs.eval("console.log('hi'); [1,2,3].map(x=>x*x).reduce((a,b)=>a+b) + '😀'")
                                js = if (r.ok) "${r.result} ${r.logs.trim()}" else "错误: ${r.error}"
                            }
                        }, label = { Text("QuickJS: $js", fontSize = 12.sp) })
                    }
                    item {
                        BasicTextField(
                            value = text,
                            onValueChange = { text = it },
                            textStyle = TextStyle(color = Color.White, fontSize = 14.sp),
                            cursorBrush = SolidColor(Color.White),
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0x33FFFFFF), RoundedCornerShape(12.dp))
                                .padding(10.dp),
                        )
                    }
                    item { Text("输入法测试：点上方输入框", fontSize = 11.sp) }
                }
                androidx.compose.runtime.LaunchedEffect(Unit) { focus.requestFocus() }
            }
        }
    }
}
