package com.wristai.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlin.math.sqrt

/**
 * 16kHz / 16bit / 单声道录音，带简单的音量 VAD：
 * 说话后静音 [silenceMs] 自动结束；一直没开口 [noSpeechMs] 后结束；最长 [maxMs]。
 */
class Recorder(
    private val silenceMs: Long = 1800,
    private val noSpeechMs: Long = 8000,
    private val maxMs: Long = 60_000,
) {
    @Volatile
    var stopRequested = false

    /** 是否检测到过人声 */
    var heardSpeech = false
        private set

    @SuppressLint("MissingPermission")
    suspend fun record(
        onLevel: (level: Float, elapsedMs: Long) -> Unit,
        onChunk: ((ByteArray) -> Unit)? = null,
    ): ByteArray = withContext(Dispatchers.IO) {
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, CHUNK * 4),
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("麦克风不可用")
        }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(CHUNK)
        val t0 = SystemClock.elapsedRealtime()
        var lastVoice = t0
        // 噪声底：取开头几帧的平均能量，动态确定人声阈值
        var noiseFloor = -1.0
        var frames = 0
        try {
            rec.startRecording()
            var emptyReads = 0
            while (coroutineContext.isActive && !stopRequested) {
                if (SystemClock.elapsedRealtime() - t0 > maxMs) break
                val n = rec.read(buf, 0, buf.size)
                // 负数是错误码（设备失效、录音服务异常），继续读只会空转耗电
                if (n < 0) throw IllegalStateException("录音设备出错（$n）")
                if (n == 0) {
                    if (++emptyReads > MAX_EMPTY_READS) throw IllegalStateException("录音设备没有数据")
                    Thread.sleep(10)
                    continue
                }
                emptyReads = 0
                // read() 阻塞期间可能已被取消 / 点了说完，这一帧不再处理
                if (!coroutineContext.isActive || stopRequested) break
                val chunk = buf.copyOf(n)
                out.write(chunk)
                onChunk?.invoke(chunk)
                val rms = rms(chunk)
                frames++
                if (frames <= 5) noiseFloor = if (noiseFloor < 0) rms else (noiseFloor * (frames - 1) + rms) / frames
                val threshold = maxOf(500.0, noiseFloor * 2.5)
                val now = SystemClock.elapsedRealtime()
                if (rms > threshold) {
                    heardSpeech = true
                    lastVoice = now
                }
                onLevel((rms / 6000.0).coerceIn(0.0, 1.0).toFloat(), now - t0)
                if (heardSpeech && now - lastVoice > silenceMs) break
                if (!heardSpeech && now - t0 > noSpeechMs) break
                if (now - t0 > maxMs) break
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
        out.toByteArray()
    }

    private fun rms(b: ByteArray): Double {
        val sb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var sum = 0.0
        val n = sb.remaining()
        for (i in 0 until n) {
            val s = sb.get(i).toDouble()
            sum += s * s
        }
        return if (n == 0) 0.0 else sqrt(sum / n)
    }

    companion object {
        /** 连续读不到数据的次数上限（每次间隔 10ms，约 2 秒） */
        private const val MAX_EMPTY_READS = 200

        const val RATE = 16000
        /** 40ms 一帧 = 1280 字节（讯飞建议的发送节奏） */
        const val CHUNK = 1280

        /** 给 PCM 加 44 字节 WAV 头 */
        fun wav(pcm: ByteArray, rate: Int = RATE): ByteArray {
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2)
                .putShort(2).putShort(16)
            h.put("data".toByteArray()).putInt(pcm.size)
            return h.array() + pcm
        }
    }
}
