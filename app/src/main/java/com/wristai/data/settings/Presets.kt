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

    const val WATCH_RULES =
        "你运行在一块 1.5 英寸圆形手表屏幕上。\n" +
            "- 回答默认简短（150 字以内），先给结论；用户要求详细时再展开。\n" +
            "- 可以用 Markdown：标题、加粗、列表、代码块、引用、小表格（不超过 4 列）、LaTeX 公式、图片 ![说明](图片地址)；不要用大段代码。\n" +
            "- 用户多用语音输入，可能有同音错别字，请按上下文理解真实意图。\n" +
            "- 不要假装完成了你做不到的事（打电话、发消息、控制其他 App 等）；工具没有返回结果前不要声称已完成。\n" +
            "- 不知道就直说，不要编造事实、数据或链接。"

    fun defaultPersonas(): List<Persona> = listOf(
        Persona("watch", "手表助手", "你是「腕上AI」，一个贴心、高效的手表 AI 助手。"),
        Persona("translator", "翻译官", "你是专业翻译。用户说中文就译成英文，说其他语言就译成中文；只输出译文，必要时附一行发音或注释。"),
        Persona("tutor", "百科老师", "你是耐心的百科老师，用通俗易懂的语言和生活化的例子解释概念，回答控制在 200 字以内。"),
        Persona("coder", "编程助手", "你是资深程序员，回答技术问题时给出要点和最小可运行示例，代码尽量短。"),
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
