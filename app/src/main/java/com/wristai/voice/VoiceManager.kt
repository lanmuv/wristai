package com.wristai.voice

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.compose.runtime.Immutable
import com.wristai.WristApp
import com.wristai.service.WorkService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

@Immutable
sealed interface MicState {
    data object Idle : MicState
    data class Listening(val level: Float, val elapsedMs: Long, val partial: String = "") : MicState
    data object Recognizing : MicState
}

/** 语音输入（录音 + 识别）与朗读（分句合成 + 顺序播放）的统一入口 */
class VoiceManager(private val app: WristApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val player = AudioPlayer(app)

    private val _mic = MutableStateFlow<MicState>(MicState.Idle)
    val mic: StateFlow<MicState> = _mic.asStateFlow()

    /** 正在朗读的消息 id */
    private val _speaking = MutableStateFlow<Long?>(null)
    val speaking: StateFlow<Long?> = _speaking.asStateFlow()

    private var listenJob: Job? = null
    private var recorder: Recorder? = null
    /** 每次录音 +1；旧任务收尾时不能清掉新录音的状态（录音线程也会读，所以 volatile） */
    @Volatile
    private var listenGen = 0L
    private var speakJob: Job? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val settings get() = app.settings.current.voice

    private fun notice(msg: String) = app.engine.notify(msg)

    // ---------------------------------------------------------------- 识别

    val systemSttAvailable: Boolean get() = SpeechRecognizer.isRecognitionAvailable(app)

    /** 开始录音并识别，识别结果通过 onText 回调（空字符串表示没听清） */
    fun startListening(onText: (String) -> Unit) {
        if (listenJob?.isActive == true) return
        stopSpeaking()
        val s = settings
        if (s.stt == "system") {
            listenSystem(onText)
            return
        }
        val streaming = try {
            SttEngines.streaming(s.stt, s.creds)
        } catch (e: Exception) {
            notice(if (e is com.wristai.llm.LlmException) e.message.orEmpty() else "识别引擎启动失败，请检查语音设置")
            return
        }
        val batch = if (streaming == null) SttEngines.batch(s.stt, s.creds) else null
        if (streaming == null && batch == null) {
            notice("请先在 设置 → 语音 里选择识别引擎")
            return
        }
        val rec = Recorder()
        recorder = rec
        val myGen = ++listenGen
        _mic.value = MicState.Listening(0f, 0)
        listenJob = scope.launch {
            // partial 是永不结束的 StateFlow：任何退出路径都要取消它，否则 listenJob 一直不结束，录音按钮从此失灵
            val partialJob = streaming?.let { st -> launch { st.partial.collect { p -> if (listenGen == myGen) updatePartial(p) } } }
            try {
                val pcm = rec.record(
                    onLevel = { level, ms ->
                        // 取消后阻塞中的 read() 还可能返回最后一帧，不能把界面切回录音中
                        // （录音线程和识别文字的协程同时改，用原子更新，免得互相覆盖）
                        if (listenGen == myGen) _mic.update { if (it is MicState.Listening) it.copy(level = level, elapsedMs = ms) else it }
                    },
                    onChunk = streaming?.let { st -> { chunk: ByteArray -> st.feed(chunk) } },
                )
                if (!rec.heardSpeech || pcm.size < Recorder.RATE) {
                    streaming?.cancel()
                    onText("")
                    return@launch
                }
                _mic.value = MicState.Recognizing
                // 批量识别要把几 MB 的 PCM 编码成 WAV / Base64 / JSON，放后台线程，别卡界面
                val text = streaming?.finish() ?: withContext(Dispatchers.Default) { batch!!.transcribe(pcm) }
                partialJob?.cancel()
                onText(text.trim())
            } catch (e: CancellationException) {
                streaming?.cancel()
                throw e
            } catch (e: Exception) {
                Log.e("WristAI", "语音识别失败", e)
                streaming?.cancel()
                notice(if (e is SecurityException) "没有麦克风权限" else "识别失败：${e.message}")
            } finally {
                partialJob?.cancel()
                if (listenGen == myGen) {
                    _mic.value = MicState.Idle
                    if (recorder === rec) recorder = null
                }
            }
        }
    }

    private fun updatePartial(p: String) {
        _mic.update { if (it is MicState.Listening) it.copy(partial = p) else it }
    }

    /** 用户点「说完了」：停止录音，进入识别 */
    fun finishListening() {
        recorder?.stopRequested = true
        systemRecognizer?.stopListening()
    }

    fun cancelListening() {
        listenGen++
        recorder?.stopRequested = true
        recorder = null
        listenJob?.cancel()
        systemRecognizer?.cancel()
        systemRecognizer?.destroy()
        systemRecognizer = null
        _mic.value = MicState.Idle
    }

    private var systemRecognizer: SpeechRecognizer? = null

    private fun listenSystem(onText: (String) -> Unit) {
        if (!systemSttAvailable) {
            notice("这块手表没有系统语音识别，请在设置里换一个识别引擎")
            return
        }
        val sr = SpeechRecognizer.createSpeechRecognizer(app)
        systemRecognizer = sr
        _mic.value = MicState.Listening(0f, 0)
        val t0 = System.currentTimeMillis()
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {
                val cur = _mic.value as? MicState.Listening ?: return
                _mic.value = cur.copy(level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f), elapsedMs = System.currentTimeMillis() - t0)
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                _mic.value = MicState.Recognizing
            }
            override fun onError(error: Int) {
                _mic.value = MicState.Idle
                sr.destroy()
                systemRecognizer = null
                onText("")
            }
            override fun onResults(results: Bundle?) {
                _mic.value = MicState.Idle
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                sr.destroy()
                systemRecognizer = null
                onText(text)
            }
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { updatePartial(it) }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        sr.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true),
        )
    }

    // ---------------------------------------------------------------- 朗读

    fun toggleSpeak(id: Long, text: String) {
        if (_speaking.value == id) stopSpeaking() else speak(id, text)
    }

    fun speak(id: Long, text: String, platform: String = settings.tts) {
        stopSpeaking()
        val sentences = SpeechText.sentences(SpeechText.plain(text), hardLimit = if (platform == "tencent") 150 else 240)
        if (sentences.isEmpty()) return
        _speaking.value = id
        val s = settings
        speakJob = scope.launch(start = CoroutineStart.LAZY) {
            val held = app.settings.current.ui.backgroundWork && WorkService.start(app, "正在朗读…")
            try {
                if (platform == "system") {
                    speakSystem(sentences, s.speed)
                } else {
                    val engine = TtsEngines.create(platform, s.creds, s.speed)
                        ?: throw IllegalStateException("请先在 设置 → 语音 里选择朗读引擎")
                    // 播放当前句的同时合成下一句，句间几乎无停顿。
                    // 预合成放在 supervisorScope 里：合成失败只在 await() 处抛出由下面的 catch 处理，
                    // 不会顺着父协程冒成未捕获异常把应用弄崩
                    supervisorScope {
                        var next: Deferred<AudioClip>? = async { engine.synthesize(sentences[0]) }
                        try {
                            for (i in sentences.indices) {
                                val clip = next!!.await()
                                next = if (i + 1 < sentences.size) async { engine.synthesize(sentences[i + 1]) } else null
                                player.play(clip)
                            }
                        } finally {
                            next?.cancel()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("WristAI", "朗读失败", e)
                notice("朗读失败：${e.message}")
            } finally {
                if (speakJob === coroutineContext[Job]) {
                    speakJob = null
                    _speaking.value = null
                }
                if (held) WorkService.stop(app)
            }
        }
        speakJob?.start()
    }

    fun stopSpeaking() {
        speakJob?.cancel()
        speakJob = null
        tts?.stop()
        _speaking.value = null
    }

    val systemTtsAvailable: Boolean
        get() = app.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0).isNotEmpty()

    private suspend fun ensureSystemTts(): TextToSpeech {
        tts?.let { if (ttsReady) return it }
        var created: TextToSpeech? = null
        val ready = try {
            withTimeoutOrNull(TTS_INIT_TIMEOUT_MS) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    created = TextToSpeech(app) { status ->
                        if (cont.isActive) cont.resume(status == TextToSpeech.SUCCESS)
                    }
                }
            }
        } catch (e: CancellationException) {
            runCatching { created?.shutdown() }
            throw e
        }
        val engine = created
        if (ready != true || engine == null) {
            // 初始化失败 / 超时 / 被取消：新建的实例要关掉，否则一直占着系统朗读服务
            runCatching { engine?.shutdown() }
            throw IllegalStateException("系统没有可用的朗读引擎")
        }
        engine.language = java.util.Locale.CHINA
        tts?.let { old -> if (old !== engine) runCatching { old.shutdown() } }
        tts = engine
        ttsReady = true
        return engine
    }

    private suspend fun speakSystem(sentences: List<String>, speed: Float) {
        val engine = ensureSystemTts()
        engine.setSpeechRate(speed)
        val batch = ++utteranceBatch
        for ((i, s) in sentences.withIndex()) {
            // 回调丢失（引擎断开等）时不能一直挂着：按句子长度给一个宽松的上限
            val limit = 15_000L + s.length * 400L
            val finished = withTimeoutOrNull(limit) { speakOne(engine, s, "u$batch-$i") }
            if (finished == null) {
                engine.stop()
                throw IllegalStateException("系统朗读没有响应")
            }
        }
    }

    private var utteranceBatch = 0L

    private suspend fun speakOne(engine: TextToSpeech, s: String, uid: String) {
        suspendCancellableCoroutine<Unit> { cont ->
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == uid && cont.isActive) cont.resume(Unit)
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == uid && cont.isActive) cont.resumeWith(Result.failure(IllegalStateException("系统朗读失败")))
                }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId == uid && cont.isActive) {
                        cont.resumeWith(Result.failure(IllegalStateException("系统朗读失败（$errorCode）")))
                    }
                }
            })
            cont.invokeOnCancellation { engine.stop() }
            if (engine.speak(s, TextToSpeech.QUEUE_FLUSH, null, uid) != TextToSpeech.SUCCESS && cont.isActive) {
                cont.resumeWith(Result.failure(IllegalStateException("系统朗读失败")))
            }
        }
    }

    private companion object {
        const val TTS_INIT_TIMEOUT_MS = 10_000L
    }
}

/** 把 Markdown 回答整理成适合朗读的纯文本，并切成短句 */
object SpeechText {
    fun plain(md: String): String = md
        .replace(Regex("```[\\s\\S]*?```"), "（代码略）")
        .replace(Regex("!\\[[^\\]]*]\\([^)]*\\)"), "")
        .replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1")
        .replace(Regex("https?://\\S+"), "")
        .replace(Regex("`([^`]*)`"), "$1")
        .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
        .replace(Regex("(?m)^\\s*>\\s?"), "")
        .replace(Regex("(?m)^\\s*[-*+]\\s+"), "")
        .replace(Regex("(?m)^\\s*\\|?[-:| ]+\\|?\\s*$"), "")
        .replace("|", "，")
        .replace(Regex("[*_~]{1,3}"), "")
        .trim()

    fun sentences(text: String, maxLen: Int = 120, hardLimit: Int = maxLen * 2): List<String> {
        val parts = mutableListOf<String>()
        val sb = StringBuilder()
        for (ch in text) {
            if (sb.length == hardLimit - 1 && ch.isHighSurrogate()) {
                parts += sb.toString()
                sb.setLength(0)
            }
            sb.append(ch)
            val end = ch in "。！？!?；;\n" || (sb.length >= maxLen && ch in "，,、 ")
            if (end || sb.length >= hardLimit) {
                val s = sb.toString().trim()
                if (s.isNotEmpty()) parts += s
                sb.setLength(0)
            }
        }
        sb.toString().trim().takeIf { it.isNotEmpty() }?.let { parts += it }
        // 太短的句子并到下一句，减少请求次数
        val merged = mutableListOf<String>()
        for (p in parts) {
            if (merged.isNotEmpty() && merged.last().length < 12 && merged.last().length + p.length <= maxLen) {
                merged[merged.size - 1] = merged.last() + p
            } else {
                merged += p
            }
        }
        return merged.filter { s -> s.any { it.isLetterOrDigit() } }
    }
}
