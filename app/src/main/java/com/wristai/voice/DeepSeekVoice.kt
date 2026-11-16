package com.wristai.voice

import com.wristai.WristApp

/** DeepSeek 官方语音接口（2026-11 上线）：识别 /v1/tools/asr，朗读 /v1/tools/tts */
object DeepSeekVoice {
    const val ASR_URL = "https://api.deepseek.com/v1/tools/asr"
    const val TTS_URL = "https://api.deepseek.com/v1/tools/tts"

    /** 单次朗读最多 1 万计费字符（汉字算 2 个），留些余量 */
    private const val MAX_BILLED = 9_000

    /** 语音设置里没单独填 Key 时，用 DeepSeek 服务商的 Key */
    fun key(own: String): String = own.ifBlank { WristApp.instance.settings.current.deepseekKey }

    /** 按计费字符数截断：汉字等非 ASCII 字符算 2，其余算 1 */
    fun clip(text: String): String {
        var billed = 0
        val sb = StringBuilder()
        for (ch in text) {
            billed += if (ch.code < 128) 1 else 2
            if (billed > MAX_BILLED) break
            sb.append(ch)
        }
        return sb.toString()
    }
}
