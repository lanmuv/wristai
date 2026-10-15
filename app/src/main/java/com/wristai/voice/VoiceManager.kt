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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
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
        val streaming = SttEngines.streaming(s.stt, s.creds)
        val batch = if (streaming == null) SttEngines.batch(s.stt, s.creds) else null
        if (streaming == null && batch == null) {
            notice("请先在 设置 → 语音 里选择识别引擎")
            return
        }
        val rec = Recorder()
        recorder = rec
        _mic.value = MicState.Listening(0f, 0)
        listenJob = scope.launch {
            try {
                val partialJob = streaming?.let { st -> launch { st.partial.collect { p -> updatePartial(p) } } }
                val pcm = rec.record(
                    onLevel = { level, ms ->
                        val cur = _mic.value
                        _mic.value = MicState.Listening(level, ms, (cur as? MicState.Listening)?.partial.orEmpty())
                    },
                    onChunk = streaming?.let { st -> { chunk: ByteArray -> st.feed(chunk) } },
                )
                if (!rec.heardSpeech || pcm.size < Recorder.RATE) {
                    streaming?.cancel()
                    partialJob?.cancel()
                    onText("")
                    return@launch
                }
                _mic.value = MicState.Recognizing
                val text = streaming?.finish() ?: batch!!.transcribe(pcm)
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
                _mic.value = MicState.Idle
                recorder = null
            }
        }
    }

    private fun updatePartial(p: String) {
        val cur = _mic.value
        if (cur is MicState.Listening) _mic.value = cur.copy(partial = p)
    }

    /** 用户点「说完了」：停止录音，进入识别 */
    fun finishListening() {
        recorder?.stopRequested = true
        systemRecognizer?.stopListening()
    }

    fun cancelListening() {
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

    fun speak(id: Long, text: String) {
        stopSpeaking()
        val sentences = SpeechText.sentences(SpeechText.plain(text))
        if (sentences.isEmpty()) return
        _speaking.value = id
        val s = settings
        speakJob = scope.launch {
            if (app.settings.current.ui.backgroundWork) WorkService.start(app, "正在朗读…")
            try {
                if (s.tts == "system") {
                    speakSystem(sentences, s.speed)
                } else {
                    val engine = TtsEngines.create(s.tts, s.creds, s.speed)
                        ?: throw IllegalStateException("请先在 设置 → 语音 里选择朗读引擎")
                    // 播放当前句的同时合成下一句，句间几乎无停顿
                    var next: Deferred<AudioClip>? = async { engine.synthesize(sentences[0]) }
                    for (i in sentences.indices) {
                        val clip = next!!.await()
                        next = if (i + 1 < sentences.size) async { engine.synthesize(sentences[i + 1]) } else null
                        player.play(clip)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("WristAI", "朗读失败", e)
                notice("朗读失败：${e.message}")
            } finally {
                if (_speaking.value == id) _speaking.value = null
                WorkService.stop(app)
            }
        }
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
        return suspendCancellableCoroutine { cont ->
            var created: TextToSpeech? = null
            created = TextToSpeech(app) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    ttsReady = true
                    tts = created
                    created?.language = java.util.Locale.CHINA
                    if (cont.isActive) cont.resume(created!!)
                } else if (cont.isActive) {
                    cont.resumeWith(Result.failure(IllegalStateException("系统没有可用的朗读引擎")))
                }
            }
        }
    }

    private suspend fun speakSystem(sentences: List<String>, speed: Float) {
        val engine = ensureSystemTts()
        engine.setSpeechRate(speed)
        for ((i, s) in sentences.withIndex()) {
            suspendCancellableCoroutine { cont ->
                val uid = "u$i"
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == uid && cont.isActive) cont.resume(Unit)
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (cont.isActive) cont.resume(Unit)
                    }
                })
                cont.invokeOnCancellation { engine.stop() }
                engine.speak(s, TextToSpeech.QUEUE_FLUSH, null, uid)
            }
        }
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

    fun sentences(text: String, maxLen: Int = 120): List<String> {
        val parts = mutableListOf<String>()
        val sb = StringBuilder()
        for (ch in text) {
            sb.append(ch)
            val end = ch in "。！？!?；;\n" || (sb.length >= maxLen && ch in "，,、 ")
            if (end || sb.length >= maxLen * 2) {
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
