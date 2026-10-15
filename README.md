# 腕上AI（WristAI）

为 OPPO Watch X2 国行（ColorOS Watch，Android 11，466×466 圆屏）设计的 AI 助手。

## 安装

手表浏览器打开 <https://muvmu.cn-nb1.rains3.com/wristai/latest.apk> 下载安装；之后可在 设置 → 关于与更新 里一键更新。

## 操作

- 聊天页（默认）：中间大按钮语音提问，左边打字，右边快捷短语；点顶部标题快速切换模型 / 思考强度 / 联网 / 角色。
- 右滑：会话列表（长按收藏、改名、删除）。左滑：设置。二级页面右滑或返回键关闭。
- 长按消息：重新生成、朗读、复制、分支、删除、编辑重发。

## 功能

| 模块 | 内容 |
|---|---|
| 协议 | OpenAI Chat、OpenAI Responses、Anthropic Messages、Gemini |
| 厂商预设 | DeepSeek（默认走 Anthropic 兼容端点，服务器搜索）、通义、Kimi、智谱、豆包、硅基流动、OpenAI、Claude、Gemini、OpenRouter、自定义 |
| 思考强度 | 默认 / 关 / 低 / 中 / 高 / 最大，按厂商方言映射 |
| 搜索 | 原生搜索（DeepSeek、通义、Kimi、智谱、方舟、OpenAI、Claude、Gemini、OpenRouter）+ 第三方（博查、Tavily、Exa、Jina、SearXNG），自动降级 |
| Agent | 追问建议、自动标题、上下文压缩、长期记忆（含自动提取）、QuickJS、读网页、时间/农历、天气、设备状态、主动提问、日历提醒；均可开关 |
| 语音 | 识别：硅基流动、百炼、豆包、讯飞（流式）、腾讯云、百度、智谱、OpenAI 兼容、系统；朗读：以上 + MiniMax、系统 |
| 其他 | 6 套主题、字号、表冠灵敏度、后台继续生成（前台服务，结束即停）、设置/会话导入导出、App 内更新 |

## 开发

```
scripts/remote.sh assembleRelease        # 同步到构建服务器并编译
scripts/remote.sh :app:testReleaseUnitTest
# 在构建服务器上：sh scripts/release.sh "更新说明"   上传到 S3
```

版本号在 `version.properties`。签名密钥和 S3 凭据只存在构建服务器上，不进仓库。
