package com.wristai.data.settings

import androidx.compose.runtime.Immutable
import com.wristai.llm.Caps
import com.wristai.llm.LlmException
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** 接口协议 */
@Serializable
enum class Protocol(val label: String) {
    OPENAI_CHAT("OpenAI Chat"),
    OPENAI_RESPONSES("OpenAI Responses"),
    ANTHROPIC("Anthropic Messages"),
    GEMINI("Gemini"),
}

/** 厂商：决定思考参数、原生搜索、历史回传等细节的方言 */
@Serializable
enum class Vendor(val label: String) {
    DEEPSEEK("DeepSeek"),
    OPENAI("OpenAI"),
    ANTHROPIC("Claude"),
    GEMINI("Gemini"),
    QWEN("通义千问"),
    KIMI("Kimi"),
    GLM("智谱 GLM"),
    DOUBAO("豆包·火山方舟"),
    SILICONFLOW("硅基流动"),
    OPENROUTER("OpenRouter"),
    CUSTOM("自定义"),
}

@Serializable
enum class Effort(val label: String) {
    DEFAULT("默认"),
    OFF("关闭"),
    LOW("低"),
    MEDIUM("中"),
    HIGH("高"),
    MAX("最大"),
}

@Immutable
@Serializable
data class ProviderConfig(
    val id: String,
    val name: String,
    val vendor: Vendor,
    val protocol: Protocol,
    val baseUrl: String,
    val apiKey: String = "",
    val models: List<String> = emptyList(),
    val enabled: Boolean = true,
) {
    /** 地址真的是 DeepSeek 官方：只有这时 Key 才能用于官方的搜索 / 抓取 / 语音 / 模型列表接口 */
    val officialDeepSeek: Boolean
        get() = vendor == Vendor.DEEPSEEK && baseUrl.trim().toHttpUrlOrNull()?.host.orEmpty().let { it == "deepseek.com" || it.endsWith(".deepseek.com") }
}

/** 联网搜索模式 */
@Serializable
enum class SearchMode(val label: String) {
    OFF("关闭搜索"),
    AUTO("自动"),
    NATIVE("仅原生"),
    CLIENT("仅第三方"),
}

@Serializable
enum class SearchEngine(val label: String, val needsKey: Boolean, val defaultUrl: String) {
    /** DeepSeek 官方 Search API（2026-10 上线），没填 Key 时用 DeepSeek 服务商的 Key */
    DEEPSEEK("DeepSeek", true, "https://api.deepseek.com/v1/tools/search"),
    BOCHA("博查", true, "https://api.bochaai.com/v1/web-search"),
    TAVILY("Tavily", true, "https://api.tavily.com/search"),
    EXA("Exa", true, "https://api.exa.ai/search"),
    JINA("Jina", true, "https://s.jina.ai/"),
    SEARXNG("SearXNG", false, ""),
}

@Immutable
@Serializable
data class SearchSettings(
    val mode: SearchMode = SearchMode.AUTO,
    val engine: SearchEngine = SearchEngine.DEEPSEEK,
    /** 每个第三方搜索引擎各自的 Key / 地址 */
    val keys: Map<String, String> = emptyMap(),
    val urls: Map<String, String> = emptyMap(),
    val maxResults: Int = 8,
)

@Immutable
@Serializable
data class AgentSettings(
    val followUps: Boolean = true,
    val autoTitle: Boolean = true,
    val compress: Boolean = true,
    /** 历史估算 token 超过该值时压缩 */
    val compressAt: Int = 128_000,
    /** 压缩时保留的最近消息条数 */
    val keepRecent: Int = 10,
    val memory: Boolean = true,
    /** 每轮结束后自动提取值得记住的信息（多一次辅助调用） */
    val autoMemory: Boolean = false,
    val runJs: Boolean = true,
    val fetchUrl: Boolean = true,
    /** 读网页优先走 DeepSeek Fetch API（服务端抓取，返回 Markdown），失败再本地抓取 */
    val deepseekFetch: Boolean = true,
    val time: Boolean = true,
    val device: Boolean = true,
    val weather: Boolean = true,
    val askUser: Boolean = true,
    val calendar: Boolean = false,
    val maxToolRounds: Int = 16,
    val weatherCity: String = "",
    /** 单次请求最多带的历史消息条数 */
    val historyLimit: Int = 200,
    val maxOutputTokens: Int = 8192,
    /** 做网页（小工具、小游戏、图表），用腕上浏览器打开 */
    val makePages: Boolean = true,
    /** 回答完成后自动把外文的思考过程译成中文（多一次辅助调用） */
    val translateThinking: Boolean = false,
    /** 看图模型：填了就由它先看图片、写成文字再交给主模型；空表示主模型自己看 */
    val visionProviderId: String = "",
    val visionModel: String = "",
)

@Immutable
@Serializable
data class Persona(
    val id: String,
    val name: String,
    val prompt: String,
)

/** 语音平台：识别 / 朗读各选一个，凭据按平台分开保存 */
@Immutable
@Serializable
data class VoiceSettings(
    val stt: String = "deepseek",
    val tts: String = "deepseek",
    /** 平台 id -> 字段名 -> 值 */
    val creds: Map<String, Map<String, String>> = emptyMap(),
    val autoRead: Boolean = false,
    val sendAfterStt: Boolean = true,
    /** 打开 App / 新对话时自动开始录音 */
    val autoListen: Boolean = false,
    val speed: Float = 1.0f,
)

@Immutable
@Serializable
data class UiSettings(
    val palette: Int = 0,
    val fontScale: Float = 1.0f,
    val bubbles: Boolean = true,
    /** 表冠灵敏度 0 慢 / 1 中 / 2 快 */
    val crownSpeed: Int = 1,
    val crownReverse: Boolean = false,
    val showTime: Boolean = true,
    val keepScreenOn: Boolean = true,
    /** 生成 / 朗读期间允许息屏后继续（前台服务 + 唤醒锁，较耗电） */
    val backgroundWork: Boolean = true,
    val haptics: Boolean = true,
    val showReasoning: Boolean = true,
    val showUsage: Boolean = false,
    /** 自动加载回答里的网络图片；关闭后点一下才加载 */
    val loadImages: Boolean = true,
    /** 离开界面后，回答完成时发通知 */
    val notifyDone: Boolean = true,
    /** 有新版时提示，每天最多查一次 */
    val updateReminder: Boolean = true,
)

@Immutable
@Serializable
data class AppSettings(
    val providers: List<ProviderConfig> = Presets.defaultProviders(),
    val providerId: String = "deepseek",
    val model: String = "deepseek-flash",
    /** 辅助模型：标题、追问、压缩、记忆提取。为空则用主模型 */
    val auxProviderId: String = "",
    val auxModel: String = "",
    val effort: Effort = Effort.LOW,
    val search: SearchSettings = SearchSettings(),
    val agent: AgentSettings = AgentSettings(),
    val personas: List<Persona> = Presets.defaultPersonas(),
    val personaId: String = "watch",
    val quickPhrases: List<String> = Presets.defaultPhrases(),
    val voice: VoiceSettings = VoiceSettings(),
    val ui: UiSettings = UiSettings(),
    /** 设置格式版本，用于升级时迁移默认值 */
    val v: Int = 0,
) {
    val provider: ProviderConfig? get() = providers.firstOrNull { it.enabled && it.id == providerId }
    /** 第一个填了 Key 的 DeepSeek 官方服务商的 Key（Search / Fetch / 语音 API 共用；中转站的 Key 不算） */
    val deepseekKey: String get() = providers.firstOrNull { it.enabled && it.officialDeepSeek && it.apiKey.isNotBlank() }?.apiKey.orEmpty()

    val persona: Persona get() = personas.firstOrNull { it.id == personaId } ?: personas.firstOrNull() ?: Presets.defaultPersonas()[0]

    /** 旧版本设置升级：放宽各项上限、识别后直接发送 */
    fun migrated(): AppSettings {
        var s = this
        if (s.v < 2) {
            val a = s.agent
            s = s.copy(
                agent = a.copy(
                    compressAt = maxOf(a.compressAt, 128_000),
                    keepRecent = maxOf(a.keepRecent, 10),
                    maxToolRounds = maxOf(a.maxToolRounds, 16),
                    historyLimit = maxOf(a.historyLimit, 200),
                    maxOutputTokens = maxOf(a.maxOutputTokens, 8192),
                ),
                search = s.search.copy(maxResults = maxOf(s.search.maxResults, 8)),
                voice = s.voice.copy(sendAfterStt = true),
            )
        }
        if (s.v < 3) {
            // 没配博查 Key 的老用户改用 DeepSeek Search（可直接复用 DeepSeek 服务商的 Key）
            val se = s.search
            if (se.engine == SearchEngine.BOCHA && se.keys[SearchEngine.BOCHA.name].isNullOrBlank()) {
                s = s.copy(search = se.copy(engine = SearchEngine.DEEPSEEK))
            }
        }
        if (s.v < 4 && s.deepseekKey.isNotBlank()) {
            // DeepSeek 上线了识别和朗读：还没配置识别 Key 的、朗读仍是「系统自带」默认值的，改用 DeepSeek
            val vs = s.voice
            val sttReady = vs.stt == "system" || vs.creds[vs.stt]?.values?.any { it.isNotBlank() } == true
            s = s.copy(
                voice = vs.copy(
                    stt = if (sttReady) vs.stt else "deepseek",
                    tts = if (vs.tts == "system") "deepseek" else vs.tts,
                ),
            )
        }
        if (s.v < 5) {
            // 没改过的内置角色换成新写的提示词，用户改过的不动
            val fresh = Presets.defaultPersonas().associateBy { it.id }
            s = s.copy(personas = s.personas.map { p -> if (p.prompt == Presets.OLD_PERSONAS[p.id]) fresh[p.id] ?: p else p })
        }
        return s.copy(v = CURRENT_VERSION)
    }

    fun withoutProvider(id: String): AppSettings {
        val rest = providers.filter { it.id != id }
        val next = rest.firstOrNull { it.enabled }
        return copy(
            providers = rest,
            providerId = if (providerId == id) next?.id.orEmpty() else providerId,
            model = if (providerId == id) next?.models?.firstOrNull().orEmpty() else model,
            auxProviderId = if (auxProviderId == id) "" else auxProviderId,
            auxModel = if (auxProviderId == id) "" else auxModel,
            agent = if (agent.visionProviderId == id) agent.copy(visionProviderId = "", visionModel = "") else agent,
        )
    }

    fun auxTarget(): Pair<ProviderConfig, String>? {
        val aux = providers.firstOrNull { it.enabled && it.id == auxProviderId && it.apiKey.isNotBlank() }
        if (aux != null && auxModel.isNotBlank()) return aux to auxModel
        val p = provider ?: return null
        return p to model
    }
}

/**
 * 图片交给谁看。主模型自己能看时返回 null；它看不了时返回替它看的模型。
 * DeepSeek 的 v4-pro 收到图片既不看也不报错，会编一张图出来（2026-12 实测），所以不能发过去试试再说。
 */
fun AppSettings.visionTarget(): Pair<ProviderConfig, String>? {
    val main = provider
    val chosen = providers.firstOrNull { it.enabled && it.id == agent.visionProviderId && it.apiKey.isNotBlank() }
    if (chosen != null && agent.visionModel.isNotBlank()) {
        return if (chosen.id == main?.id && agent.visionModel == model) null else chosen to agent.visionModel
    }
    if (main == null || Caps.canSee(main.vendor, model)) return null
    val deepSeek = providers.firstOrNull { it.enabled && it.officialDeepSeek && it.apiKey.isNotBlank() }
        ?: throw LlmException("当前模型看不了图片。换一个能看图的模型，或在 设置 → Agent 功能 → 看图模型 里选一个")
    return deepSeek to "deepseek-flash"
}

const val CURRENT_VERSION = 5
