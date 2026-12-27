# 腕上AI（WristAI）

为 OPPO Watch X2 国行（ColorOS Watch，Android 11，466×466 圆屏）设计的 AI 助手。

## 安装

在 [Releases](https://github.com/lanmuv/wristai/releases/latest) 下载安装；之后可在 设置 → 关于与更新 里一键更新。更新默认从 GitHub 下载，连不上时自动换备用地址。

需要自备至少一家模型厂商的 API Key，在 设置 里填写；Key 只存在手表上，请求直接发给对应厂商。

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
| 网页内核 | 手表没有 WebView，可在 设置 → 网页内核 另外安装[腕上浏览器](https://github.com/lanmuv/watch-web)：点链接直接在手表上看网页，读网页工具能读要运行脚本的页面；这两种只能访问公网，不装则一切照旧。1.0 以上都能用，建议 1.2 以上 |
| 上下文缓存 | DeepSeek 的回答连同搜索结果原样回传，追问时旧内容基本全部命中；在 外观 里打开「显示 token 用量」后，点回答下面的数字看明细 |
| 其他 | 6 套主题、字号、表冠灵敏度、后台继续生成（前台服务，结束即停）、设置/会话导入导出、App 内更新 |

## 上下文缓存

缓存按前缀匹配，前面有一处不同，后面就全部重新计费。改动请求内容时注意：

- 系统提示词和工具定义在一套设置下固定不变；时间、记忆跟着各自的用户消息走。最后一轮也不去掉工具定义。
- DeepSeek（Anthropic 接口）的原始消息存在 `replays` 表里，下一轮逐字回传；压缩要先于丢弃触发（总量最多 1 MiB，压缩阈值选到 256k 以上时会先丢几条，改用明文记录）。滑出历史窗口的会删掉。
- 新搜到、读到的内容第一次发送时不可能命中，每次搜索约 7 千 token。所以回答下面分开显示：「缓存98% 新增14k」是提问时已有的内容命中 98%，另有 14k 是这次新加的；总命中率在明细里。没命中的比新增的还多时说明旧内容也丢了，这时直接显示总命中率。
- 实测（2026-12-27，同一个问题各四次）：DeepSeek 自带搜索每次新增 14–16k，设成「仅第三方」用它的 Search API 约 8k。
- DeepSeek 把一次请求里服务端搜索的几遍输入加在一起上报，不等于上下文大小。

`LiveDeepSeekTest` 会实测命中率，设置环境变量 `DEEPSEEK_API_KEY` 才运行。

## 开发

```sh
./gradlew assembleRelease           # 没有正式密钥时用 debug 签名
./gradlew :app:testReleaseUnitTest
```

需要 JDK 17、Android SDK 35、NDK 28.2 和 CMake。版本号在 `version.properties`。debug 签名的包不能覆盖安装正式版，也用不了「腕上浏览器」（它按签名核对调用方）。

推送到 GitHub 后，[Actions](https://github.com/lanmuv/wristai/actions) 会跑测试并打包；`main` 分支的包还会签名，产物 `signed` 能直接安装。签名密钥放在只有 `main` 能用的 `release` 环境里，其他分支和 PR 的包没有签名。

`scripts/` 里的脚本依赖作者自己的服务器，发布时依次运行：

```sh
scripts/sign.sh                  # 把当前提交的包取到服务器；不是 main 的包在这里签名
scripts/release.sh "更新说明"    # 核对后上传到对象存储（备用），再发到 GitHub Release（应用优先从这里更新）
```

`remote.sh` 在服务器上直接编译，现在只在做带测试入口的包时用。版本号在 `version.properties`，存储凭据只在服务器上。

## 许可证

[GPL-3.0](LICENSE)。`app/src/main/cpp/quickjs` 是 [QuickJS](https://bellard.org/quickjs/)，按它自己的 [MIT 许可证](app/src/main/cpp/quickjs/LICENSE) 使用。
