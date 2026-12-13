package com.wristai.voice

/** 一个可编辑的凭据 / 参数字段 */
data class Field(
    val key: String,
    val label: String,
    val secret: Boolean = false,
    val default: String = "",
    /** 可选值（音色等），为空则自由输入 */
    val options: List<Pair<String, String>> = emptyList(),
)

data class VoicePlatform(
    val id: String,
    val name: String,
    val fields: List<Field>,
    val stt: Boolean,
    val tts: Boolean,
    val note: String = "",
)

object VoicePlatforms {
    val all: List<VoicePlatform> = listOf(
        VoicePlatform("system", "系统自带", emptyList(), stt = true, tts = true, note = "使用手表系统的语音识别 / 朗读引擎（国行手表可能没有）"),
        VoicePlatform(
            "deepseek", "DeepSeek",
            listOf(
                Field("apiKey", "API Key（留空则用 DeepSeek 服务商的 Key）", secret = true),
                Field("voice", "音色", default = "stella", options = listOf("stella" to "Stella · 女声", "tide" to "Tide · 男声")),
            ),
            stt = true, tts = true, note = "官方识别 + 朗读，直接用 DeepSeek 的 Key；朗读不支持调语速",
        ),
        VoicePlatform(
            "siliconflow", "硅基流动",
            listOf(
                Field("apiKey", "API Key", secret = true),
                Field("sttModel", "识别模型", default = "FunAudioLLM/SenseVoiceSmall"),
                Field("ttsModel", "朗读模型", default = "FunAudioLLM/CosyVoice2-0.5B"),
                Field(
                    "voice", "音色", default = "anna",
                    options = listOf(
                        "anna" to "沉稳女声", "bella" to "激情女声", "claire" to "温柔女声", "diana" to "欢快女声",
                        "alex" to "沉稳男声", "benjamin" to "低沉男声", "charles" to "磁性男声", "david" to "欢快男声",
                    ),
                ),
            ),
            stt = true, tts = true, note = "SenseVoice 识别免费，国内直连",
        ),
        VoicePlatform(
            "dashscope", "阿里云百炼",
            listOf(
                Field("apiKey", "API Key", secret = true),
                Field("sttModel", "识别模型", default = "qwen3-asr-flash-realtime"),
                Field("ttsModel", "朗读模型", default = "qwen3-tts-flash"),
                Field(
                    "voice", "音色", default = "Cherry",
                    options = listOf("Cherry" to "芊悦", "Ethan" to "晨煦", "Serena" to "苏瑶", "Chelsie" to "千雪"),
                ),
            ),
            stt = true, tts = true,
            note = "识别模型以 -realtime 结尾（默认 qwen3-asr-flash-realtime）时边说边出字；填 qwen3-asr-flash 则录完整段识别",
        ),
        VoicePlatform(
            "volc", "火山引擎·豆包语音",
            listOf(
                Field("appId", "APP ID"),
                Field("token", "Access Token", secret = true),
                Field("apiKey", "API Key（新版控制台，可替代上两项用于识别）", secret = true),
                Field(
                    "voice", "音色", default = "zh_female_cancan_mars_bigtts",
                    options = listOf(
                        "zh_female_cancan_mars_bigtts" to "灿灿",
                        "zh_female_shuangkuaisisi_moon_bigtts" to "爽快思思",
                        "zh_male_wennuanahu_moon_bigtts" to "温暖阿虎",
                        "zh_female_wanwanxiaohe_moon_bigtts" to "湾湾小何",
                    ),
                ),
                Field("cluster", "朗读集群", default = "volcano_tts"),
            ),
            stt = true, tts = true,
        ),
        VoicePlatform(
            "xfyun", "讯飞开放平台",
            listOf(
                Field("appId", "APPID"),
                Field("apiKey", "APIKey", secret = true),
                Field("apiSecret", "APISecret", secret = true),
                Field(
                    "voice", "发音人", default = "xiaoyan",
                    options = listOf(
                        "xiaoyan" to "小燕", "aisjiuxu" to "许久", "aisxping" to "小萍",
                        "aisjinger" to "小婧", "aisbabyxu" to "许小宝", "x4_lingxiaolu_en" to "聆小璐",
                    ),
                ),
            ),
            stt = true, tts = true, note = "识别支持边说边出字",
        ),
        VoicePlatform(
            "tencent", "腾讯云",
            listOf(
                Field("secretId", "SecretId"),
                Field("secretKey", "SecretKey", secret = true),
                Field(
                    "voice", "音色", default = "101001",
                    options = listOf("101001" to "智瑜", "101002" to "智聆", "101004" to "智云", "101016" to "智甜"),
                ),
            ),
            stt = true, tts = true,
        ),
        VoicePlatform(
            "baidu", "百度智能云",
            listOf(
                Field("apiKey", "API Key", secret = true),
                Field("secretKey", "Secret Key", secret = true),
                Field(
                    "voice", "发音人", default = "0",
                    options = listOf("0" to "度小美", "1" to "度小宇", "3" to "度逍遥", "4" to "度丫丫"),
                ),
            ),
            stt = true, tts = true,
        ),
        VoicePlatform(
            "zhipu", "智谱",
            listOf(
                Field("apiKey", "API Key", secret = true),
                Field("sttModel", "识别模型", default = "glm-asr-2512"),
                Field(
                    "voice", "音色", default = "tongtong",
                    options = listOf("tongtong" to "彤彤", "chuichui" to "锤锤", "xiaochen" to "小陈"),
                ),
            ),
            stt = true, tts = true,
        ),
        VoicePlatform(
            "minimax", "MiniMax",
            listOf(
                Field("apiKey", "API Key", secret = true),
                Field("ttsModel", "朗读模型", default = "speech-2.8-turbo"),
                Field(
                    "voice", "音色", default = "female-shaonv",
                    options = listOf(
                        "female-shaonv" to "少女", "female-yujie" to "御姐", "male-qn-qingse" to "青涩青年",
                        "male-qn-jingying" to "精英青年", "presenter_female" to "女主持",
                    ),
                ),
            ),
            stt = false, tts = true,
        ),
        VoicePlatform(
            "openai", "OpenAI 兼容",
            listOf(
                Field("baseUrl", "接口地址", default = "https://api.openai.com/v1"),
                Field("apiKey", "API Key", secret = true),
                Field("sttModel", "识别模型", default = "whisper-1"),
                Field("ttsModel", "朗读模型", default = "gpt-4o-mini-tts"),
                Field("voice", "音色", default = "alloy"),
            ),
            stt = true, tts = true, note = "也可填 Groq 等任意 OpenAI 兼容服务",
        ),
    )

    fun byId(id: String) = all.firstOrNull { it.id == id }

    /** 读取字段值（未填时用默认值） */
    fun value(creds: Map<String, Map<String, String>>, platform: String, key: String): String {
        val v = creds[platform]?.get(key).orEmpty()
        if (v.isNotBlank()) return v
        return byId(platform)?.fields?.firstOrNull { it.key == key }?.default.orEmpty()
    }
}
