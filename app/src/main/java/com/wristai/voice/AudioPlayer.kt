package com.wristai.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 顺序播放音频片段：MP3 / WAV 走 MediaPlayer，PCM 走 AudioTrack */
class AudioPlayer(private val context: Context) {

    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    suspend fun play(clip: AudioClip) {
        if (clip.bytes.isEmpty()) return
        when (clip.format) {
            AudioClip.Format.PCM -> playPcm(clip.bytes, clip.sampleRate)
            else -> playFile(clip)
        }
    }

    private suspend fun playFile(clip: AudioClip) {
        val ext = if (clip.format == AudioClip.Format.MP3) "mp3" else "wav"
        val file = withContext(Dispatchers.IO) {
            File.createTempFile("tts", ".$ext", context.cacheDir).apply { writeBytes(clip.bytes) }
        }
        val mp = MediaPlayer()
        try {
            suspendCancellableCoroutine { cont ->
                mp.setAudioAttributes(attrs)
                mp.setDataSource(file.absolutePath)
                mp.setOnCompletionListener { if (cont.isActive) cont.resume(Unit) }
                mp.setOnErrorListener { _, what, _ ->
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("音频播放失败 $what"))
                    true
                }
                mp.setOnPreparedListener { it.start() }
                cont.invokeOnCancellation { runCatching { mp.stop() } }
                mp.prepareAsync()
            }
        } finally {
            mp.release()
            file.delete()
        }
    }

    private suspend fun playPcm(pcm: ByteArray, rate: Int) = withContext(Dispatchers.IO) {
        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            )
            .setBufferSizeInBytes(pcm.size)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            track.write(pcm, 0, pcm.size)
            track.play()
            val frames = pcm.size / 2
            // MODE_STATIC 没有播完回调：轮询播放头
            while (track.playbackHeadPosition < frames) {
                delay(50)
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) break
            }
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }
}
