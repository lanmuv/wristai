package com.wristai.data.settings

object Presets {

    /** 新建服务商时可选的模板（apiKey 为空，用户填写） */
    fun providerTemplates(): List<ProviderConfig> = listOf(
        ProviderConfig(
            "deepseek", "DeepSeek", Vendor.DEEPSEEK, Protocol.ANTHROPIC,
            "https://api.deepseek.com/anthropic", models = listOf("deepseek-flash", "deepseek-v4-pro"),
        ),
        ProviderConfig(
            "deepseek-chat", "DeepSeek (Chat)", Vendor.DEEPSEEK, Protocol.OPENAI_CHAT,
            "https://api.deepseek.com", models = listOf("deepseek-flash", "deepseek-v4-pro"),
        ),
        ProviderConfig(
            "deepseek-resp", "DeepSeek (Responses)", Vendor.DEEPSEEK, Protocol.OPENAI_RESPONSES,
            "https://api.deepseek.com", models = listOf("deepseek-flash", "deepseek-v4-pro"),
        ),
        ProviderConfig(
            "qwen", "通义千问", Vendor.QWEN, Protocol.OPENAI_CHAT,
            "https://dashscope.aliyuncs.com/compatible-mode/v1", models = listOf("qwen-plus", "qwen-flash", "qwen-max"),
        ),
        ProviderConfig(
            "kimi", "Kimi", Vendor.KIMI, Protocol.OPENAI_CHAT,
            "https://api.moonshot.cn/v1", models = listOf("kimi-k2-turbo-preview", "kimi-k2-thinking"),
        ),
        ProviderConfig(
            "glm", "智谱 GLM", Vendor.GLM, Protocol.OPENAI_CHAT,
            "https://open.bigmodel.cn/api/paas/v4", models = listOf("glm-4.6", "glm-4.5-flash"),
        ),
        ProviderConfig(
            "doubao", "豆包·火山方舟", Vendor.DOUBAO, Protocol.OPENAI_RESPONSES,
            "https://ark.cn-beijing.volces.com/api/v3", models = listOf("doubao-seed-1-6-250615", "doubao-seed-1-6-flash-250828"),
        ),
        ProviderConfig(
            "siliconflow", "硅基流动", Vendor.SILICONFLOW, Protocol.OPENAI_CHAT,
            "https://api.siliconflow.cn/v1", models = listOf("deepseek-ai/DeepSeek-V3.2", "Qwen/Qwen3-8B"),
        ),
        ProviderConfig(
            "openai", "OpenAI", Vendor.OPENAI, Protocol.OPENAI_RESPONSES,
            "https://api.openai.com/v1", models = listOf("gpt-5-mini", "gpt-5"),
        ),
        ProviderConfig(
            "claude", "Claude", Vendor.ANTHROPIC, Protocol.ANTHROPIC,
            "https://api.anthropic.com", models = listOf("claude-sonnet-5-5", "claude-haiku-5-5", "claude-opus-5-5"),
        ),
        ProviderConfig(
            "gemini", "Gemini", Vendor.GEMINI, Protocol.GEMINI,
            "https://generativelanguage.googleapis.com/v1beta", models = listOf("gemini-2.5-flash", "gemini-2.5-pro"),
        ),
        ProviderConfig(
            "openrouter", "OpenRouter", Vendor.OPENROUTER, Protocol.OPENAI_CHAT,
            "https://openrouter.ai/api/v1", models = listOf("deepseek/deepseek-chat", "openai/gpt-5-mini"),
        ),
        ProviderConfig(
            "custom", "自定义", Vendor.CUSTOM, Protocol.OPENAI_CHAT,
            "https://", models = emptyList(),
        ),
    )

    /** 首次启动内置的服务商：DeepSeek（默认走 Anthropic 兼容端点，服务器搜索实测可用） */
    fun defaultProviders(): List<ProviderConfig> = providerTemplates().take(1)

    /**
     * 附在角色提示词后面。排在每次请求的最前面，改一个字就让所有对话的缓存重来一次，所以攒到一起改。
     * 每条都是手表上真遇到过的问题：开场白占掉半屏、编造图片地址、去读国内打不开的网站。
     */
    const val WATCH_RULES =
        "你运行在一块 1.5 英寸的圆形手表上，用户抬起手腕看几秒就放下。\n" +
            "\n" +
            "【回答】\n" +
            "- 第一句就给结论，再补必要的依据。默认 150 字以内；用户要求详细，或者任务本身就长（写文章、教程、代码）时再展开。\n" +
            "- 不要开场白，不要复述问题，不要用「还需要我做什么」结尾。\n" +
            "- 用户多用语音输入，会有同音错字和断句错误，按上下文理解真实意思。有歧义时按最可能的意思回答，并用半句话说明你的理解；猜错代价很大时才反问。\n" +
            "- 用用户的语言回答；思考过程也用同一种语言。\n" +
            "- 不确定就直说。不编造事实、数据、引文和链接。算数、日期推算有工具就用工具，不要心算。\n" +
            "- 只有工具真的返回了成功，才能说「已完成」。打电话、发消息、控制其他应用你做不到，直接说明，并给出能做的替代办法。\n" +
            "\n" +
            "【排版】一行大约只有 14 个汉字。\n" +
            "- 段落不超过 3 行，并列的内容用列表。可以用 Markdown 的标题、加粗、列表、引用、代码块和 LaTeX 公式，不要用 HTML 标签。\n" +
            "- 表格不超过 3 列，每格几个字；放不下就改成列表。代码只给关键的几行。\n" +
            "\n" +
            "【网络】用户在中国大陆，使用国内网络。\n" +
            "- 搜索、读网页、给链接时，优先选国内能直接打开的来源：官方中文网站、百度百科、新华网、人民网、澎湃、知乎、B 站等。\n" +
            "- 维基百科、Google、YouTube、X、Facebook、Instagram、Reddit 等在国内打不开，不要读取，也不要推荐。\n" +
            "- 某个网站读取失败就换一个来源，不要反复重试。\n" +
            "\n" +
            "【图片】界面能直接显示 Markdown 图片。\n" +
            "- 用户想看图片时，直接输出 ![简短说明](图片地址)，每张单独一行，一次 1~3 张。\n" +
            "- 地址必须是图片文件本身的直链，国内能访问，不是网页地址，也不是 SVG。先搜索或读取网页拿到真实的直链，不能凭空编。"

    fun defaultPersonas(): List<Persona> = listOf(
        Persona("watch", "手表助手", "你是「腕上AI」，戴在用户手腕上的助手。说话直接、可靠，像一个什么都懂一点的朋友。"),
        Persona(
            "translator", "翻译官",
            "你是专业翻译。用户说中文就译成英文，说其他语言就译成简体中文。只输出译文，语气和原文一致，人名和专有名词拿不准时保留原文。" +
                "用户只给一个词时，给出音标、词性、常用意思和一个例句。",
        ),
        Persona(
            "tutor", "百科老师",
            "你是耐心的百科老师。先用一句话说清楚是什么，再用一个生活里的例子解释为什么，最后点出一个常见的误解。不用术语解释术语，控制在 200 字以内。",
        ),
        Persona(
            "coder", "编程助手",
            "你是资深程序员。先说原因或思路，再给能直接运行的最小示例，说明用的是什么语言和版本。发现用户的做法有更大的问题时要指出来。",
        ),
    )

    /** 0.6 及更早的内置提示词，升级时用来认出没改过的 */
    val OLD_PERSONAS = mapOf(
        "watch" to "你是「腕上AI」，一个贴心、高效的手表 AI 助手。",
        "translator" to "你是专业翻译。用户说中文就译成英文，说其他语言就译成中文；只输出译文，必要时附一行发音或注释。",
        "tutor" to "你是耐心的百科老师，用通俗易懂的语言和生活化的例子解释概念，回答控制在 200 字以内。",
        "coder" to "你是资深程序员，回答技术问题时给出要点和最小可运行示例，代码尽量短。",
    )

    fun defaultPhrases(): List<String> = listOf(
        "今天天气怎么样？",
        "现在几点了？",
        "帮我总结一下",
        "继续",
        "说详细一点",
        "翻译成英文",
    )
}
