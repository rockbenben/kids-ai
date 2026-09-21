# AI 小伙伴 · 儿童 AI 自动语音聊天

> 面向儿童的 Android 原生语音聊天应用，孩子不把话说完 AI 绝不抢话

[![License: MIT](https://img.shields.io/badge/license-MIT-green.svg)](LICENSE) [![365 开源计划 #040](https://img.shields.io/badge/365%20%E5%BC%80%E6%BA%90%E8%AE%A1%E5%88%92-%23040-1f6feb)](https://github.com/rockbenben/365opensource)

[⬇ 下载 APK (v0.1.0)](https://github.com/rockbenben/365opensource/releases) · [📦 离线安装包](release-artifacts/0.1.0/) · [📖 开发文档](docs/README.md)

![一句「恐龙有多大？」要走过五步](docs/images/01-how-it-works.png)

专为儿童设计的 Android 原生连续语音交流应用。与传统「静音 0.8 秒就抢话」的语音助手不同，本项目内置完整的 Conversation Engine：结合端侧 VAD、语义完整性与自适应时延判定，容纳儿童思考停顿；支持随时插话打断，默认全程离线识别，严格守护孩子的声音隐私。

## 支持范围

| 维度 | 支持情况 | 备注 |
|---|---|---|
| **操作系统** | Android 8.0+（API 26+） | 已在 Android 8.0 至 Android 15 实机验证通过 |
| **设备架构** | arm64-v8a、armeabi-v7a、x86_64 | 独立 ABI 拆分打包，动态库均满足 16 KB 页面对齐 |
| **离线识别** | Vosk 中文轻量模型 (`vosk-model-small-cn-0.22`) | 完全离线，音频不出设备（默认路径） |
| **云端大模型** | OpenAI 兼容标准接口 | 支持 DeepSeek、ChatGPT、硅基流动、阿里百炼等直接填 Key 调用 |
| **参考后端** | Node.js + WebSocket 双向流式通信 | 可选组件，适合统一管控 API Key 与多设备分发 |

## 能做什么

- **孩子不把话说完，AI 绝不抢话** —— 结合 Silero VAD 与语义完整性分类，自适应拉长等待时间，精准区分思考停顿与发言结束。
- **随时插话打断（Barge-in）** —— 孩子一开口立即毫秒级停止播放；AI 发声期间动态抬升识别门槛，杜绝扬声器回音误打断。
- **默认全程离线，音频不出设备** —— 内置离线语音识别与端侧语音活动检测，未主动配置云端服务前绝对不发起网络请求。
- **自带密钥直连，无需搭建服务器** —— 家长直接填入大模型服务商 API Key，密钥保存在本地硬件加密存储区，零第三方中转风险。
- **状态透明不静默** —— 网络断开、密钥错误或麦克风故障均由界面顶部横幅明确提示，提供脱敏诊断信息一键复制。

> [!TIP]
> **儿童隐私保护**：未主动配置云端大模型服务前，音频录制与语音识别完全在手机本地完成，不产生任何网络流量；用户填写的 API Key 均存储在设备本地硬件安全区（Android Keystore），不随诊断日志上报，也不通过任何第三方服务器中转。

## 快速开始

1. **下载安装**：从 [Releases](https://github.com/rockbenben/365opensource/releases) 或 [release-artifacts/0.1.0/](release-artifacts/0.1.0/) 下载对应架构安装包（现代手机通常选 `app-arm64-v8a-release.apk`）并安装。
2. **首次准备**：打开应用并授予麦克风权限；应用会自动初始化端侧离线识别模型，顶部显示就绪后即可使用。
3. **开始对话**：进入「设置 → AI 供应商」填入你使用的 API Key（如 DeepSeek 或 OpenAI），回到主界面点击「开始聊天」即可自然畅聊。

## 怎么用

### 模式 ①：自带密钥直连（推荐家庭使用）

使用者在「设置 → AI 供应商」中填入自己的 API Key（支持 DeepSeek、OpenAI、硅基流动、阿里百炼等任意 OpenAI 兼容服务），客户端直连供应商官方接口，**无需配置任何服务器**。密钥通过 Android Keystore 与 AES256-GCM 本地加密保存。

### 模式 ②：自建后端服务（适合多家庭或机构托管）

对于需要集中管理模型密钥或内网分发的场景，可启动仓库提供的参考后端（`backend/`）：

```bash
cd backend
npm install
npm start
```

在客户端「设置 → 自建后端」填入 `ws://` 或 `wss://` 服务地址即可。详细协议字段见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)。

## 限制

- **离线模型语言**：端侧离线语音识别当前针对中文普通话优化，复杂方言建议在稳定网络下选用优质云端识别。
- **冷启动就绪窗口**：初次安装运行时需要解压约 44 MB 的离线模型，启动前几秒「开始聊天」按钮呈就绪加载状态。
- **大模型仍需联网**：虽然语音拾取、断句与识别完全在设备本地完成，但自带密钥调用大语言模型生成回答仍需要网络连接。
- **与云端端到端语音模型的差距**：真机实测下，连续对话的自然度与体感响应与云端端到端实时语音模型（GPT-Realtime、Gemini Live 一类）差距明显。本应用走的是「ASR → LLM → TTS」分段式管线，端到端是另一条技术路线；此差距如实记录，本仓不追赶。

## 本地开发与测试

环境要求：JDK 21、Android SDK 37（Android 15 Platform）、Node.js >= 20。

```bash
# 编译 Debug APK
./gradlew :app:assembleDebug

# 运行全量单元测试（纯 JVM，Robolectric 驱动 Compose UI 测试）
./gradlew :app:testDebugUnitTest

# 刷新测试清单
python3 tools/test-inventory.py
```

架构设计、状态机、混淆验证与工程红线请参阅 [开发与架构指南（docs/DEVELOPMENT.md）](docs/DEVELOPMENT.md)，完整文档索引见 [docs/README.md](docs/README.md)。

<details>
<summary>点击展开查看完整测试清单（1180 个用例 / 94 个测试类）</summary>

<!-- BEGIN: test-inventory -->
| 测试 | 用例数 | 覆盖内容 |
| --- | --- | --- |
| `ConversationMemoryTest` | 12 | 对话记忆（方案 §30 / §32 / §55）。 |
| `DecisionParserCorpusTest` | 32 | LLM 结构化输出的**解析语料回归**（方案 §29）。 |
| `DecisionParserTest` | 16 | 解析 LLM 的结构化输出（方案 §29）。 |
| `RemoteChatEngineTest` | 22 | 对话决策引擎（方案 §25 / §27 / §29 / §53 / §66）。 |
| `SafetyFilterCorpusTest` | 11 | 安全过滤的**语料回归**（方案 §53 / §54）。 |
| `SafetyFilterTest` | 18 | 儿童内容安全过滤（方案 §53 / §54）。 |
| `SwitchingLlmProviderTest` | 7 | 「填了密钥走直连，否则走自建后端」的选路。 |
| `AiProviderSelectionTest` | 16 | 「设置 → 实际请求参数」的解析与校验。 |
| `AsrProviderCatalogTest` | 11 | 语音识别目录的完整性，以及**两条从厂商文档核实来的事实**。 |
| `DirectOpenAiLlmProviderTest` | 31 | 客户端**直连** LLM 供应商（用户自己填密钥的那条路）。 |
| `LlmProviderCatalogTest` | 12 | 供应商目录的完整性。 |
| `StreamingTextTest` | 27 | 流式返回时的两个纯函数。 |
| `TtsProviderCatalogTest` | 21 | 语音合成目录的完整性 + [TtsProviderSpec.voiceFor] 的三条规则。 |
| `AppContainerTest` | 1 | 装配容器的**构造**。 |
| `NothingConfiguredMessageTest` | 4 | 「什么都没配」时那句话。 |
| `AsrConfigTest` | 6 | pre-roll 是 400ms（12800 字节），一次性塞进一个二进制帧对后端不友好；而且切块必须**不丢字节、不重复字节**，否则识别结果会出现莫名其妙的重复字。 |
| `AsrProviderSelectionTest` | 17 | 「设置 → 实际转写参数」的解析与校验。 |
| `AsrRoutingTest` | 11 | 这是一个**产品决策**而不是技术细节，所以它必须是纯函数、必须被测试覆盖 —— 埋在 `if` 里的话就只能靠真机验证，而那意味着它实际上不会被验证。 |
| `DirectOpenAiAsrProviderTest` | 21 | 客户端**直连**语音转写。 |
| `RemoteAsrEngineTest` | 13 | ASR 会话编排。 |
| `RemoteAsrProviderTest` | 19 | WebSocket 上的 ASR 传输层（方案 §39 / §40 / §97）。 |
| `RoutingAsrProviderTest` | 10 | 三条路之间的转发与**锁定**。 |
| `OnDeviceModelAssetTest` | 3 | 真实 assets 里的模型压缩包**结构**是否和安装器的假设一致。 |
| `OnDeviceModelInstallTest` | 6 | 模型安装的**端到端**验证（解压 → 找到模型在哪 → 返回给 Vosk 的那个路径）。 |
| `OnDeviceModelInstallerTest` | 13 | 模型解压时的路径解析。 |
| `VoskAsrProviderTest` | 14 | 端侧识别 provider 的**逻辑**（用假的识别器驱动，跑在 JVM 上）。 |
| `VoskResultParserTest` | 15 | 解析 Vosk 的输出。 |
| `AudioBufferTest` | 10 | Pre-roll / post-roll 环形缓冲（方案 §89 / §90）。 |
| `AudioChunkBusTest` | 6 | 音频广播与**丢弃计数**。 |
| `AudioFormatTest` | 15 | 音频格式计算（方案 §12）。 |
| `AudioLevelTest` | 7 | 16-bit 小端 PCM 电平计算。 |
| `AudioRecordRecorderFailureTest` | 2 | 麦克风**意外中断**之后，录音器必须能收拾干净并重新开起来。 |
| `AudioSourceNameTest` | 2 | 音源名（调试面板与诊断报告里那一行）。 |
| `PcmFrameSlicerTest` | 8 | PCM 切帧器。 |
| `PcmResamplerTest` | 9 | 重采样（方案 §33：本地 TTS fallback 需要把 22.05kHz 转到 16kHz）。 |
| `WavReaderTest` | 11 | WAV 解析与声道降混。 |
| `WavWriterTest` | 10 | WAV 封装的逐字段核对。 |
| `RuleBasedSpeechClassifierTest` | 23 | 规则版声音分类器（方案 §16）。 |
| `SpeechClassifierRulesTest` | 9 | 「拿到分类结果之后该怎么处理」这半边的规则。 |
| `AsrConfidenceSemanticsTest` | 3 | 置信度那个字段的**语义**：`null` = 「这条路给不出」，不是「置信度很低」。 |
| `AudioDiagnosticsVisibilityTest` | 5 | 麦克风那三个「设备相关」的事实必须**送到界面上**。 |
| `AudioDropAlarmTest` | 5 | 「设备跟不上、音频在丢」的报警文案。 |
| `BargeInJudgeTest` | 12 | 伪双工的判据：孩子插话时说的到底是**一句话**，还是**一声附和**。 |
| `BargeInTest` | 19 | Barge-in（方案 §34 / §35 / §102）。 |
| `ConversationConfigTest` | 8 | 会话时序配置（方案 §21 / §57 / §89 / §90）。 |
| `ConversationEngineIntegrationTest` | 32 | **全链路集成**：连续讲话 / 中途停顿 / 噪音 / AI 不回复 / LLM 超时 / TTS 失败 / 网络失败 + 并发压力 |
| `ConversationMetricsTest` | 14 | 会话质量指标（方案 §58 / §59 / §102）。 |
| `ConversationReducerTest` | 26 | 状态机测试（方案 §10 / §61 / §101）。 |
| `ConversationSettingsApplierTest` | 15 | 用户设置 → 引擎配置的映射（方案 §70 / §71）。 |
| `ConversationStateResourcesTest` | 5 | 状态 → 文案的映射（方案 §103 要求 5：Notification 显示当前聊天状态）。 |
| `ConversationViewModelTest` | 7 | UI 与引擎之间的边界（方案 §69 / §103）。 |
| `DegradationVisibilityTest` | 16 | 「降级必须看得见」（方案 §86）。 |
| `EngineCommandOrderingTest` | 2 | `start()` / `stop()` 的**执行顺序**。 |
| `MicFailureVisibilityTest` | 3 | 麦克风**在会话中途意外中断**时必须说出来。 |
| `NoRecognitionAlarmTest` | 6 | 两条「孩子说了话，却什么都没发生」的提示。 |
| `Spec110ScenarioTest` | 11 | 方案 §110 的十个验收场景 —— **逐条点名**的回归测试。 |
| `SpeechClassificationIntegrationTest` | 7 | 声音分类接进链路之后的行为（方案 §16 / §62）。 |
| `SwitchingConversationEngineTest` | 11 | 按设置切换引擎的那一层。 |
| `ApiKeyStoreTest` | 9 | 密钥存储的行为契约。 |
| `SettingsRepositoryMappingTest` | 7 | 设置映射（DataStore 键值 ⇄ [AppSettings]）。 |
| `ApiClientHealthTest` | 7 | 后端自述（`/health`）的解析。 |
| `MessageProtocolTest` | 18 | WebSocket 协议编解码（方案 §39 / §40 / §41）。 |
| `OkHttpWebSocketClientTest` | 17 | WebSocket 客户端的**端到端**验证（方案 §77 / §78 / §97）。 |
| `ReconnectPolicyTest` | 7 | 断线重连退避（方案 §77）。 |
| `RemoteMetricsReporterTest` | 7 | 会话指标上报（方案 §58）。 |
| `OkHttpRealtimeVoiceClientTest` | 14 | 实时语音连接层的端到端验证。 |
| `RealtimeConversationEngineTest` | 22 | 实时语音引擎：**服务端事件 → 状态机**的映射。 |
| `RealtimeFailureTextTest` | 4 | [realtimeFailureText] —— 把服务商的报错归类成中文，**且不回显原文**。 |
| `RealtimeProtocolTest` | 23 | 实时语音协议的编解码。 |
| `DefaultTtsEngineTest` | 34 | TTS 引擎（方案 §33 / §57 / §67 / §100）。 |
| `DirectOpenAiTtsProviderTest` | 21 | 客户端**直连**语音合成（`POST /v1/audio/speech`）。 |
| `RemoteTtsProviderTest` | 13 | WebSocket 上的流式 TTS（方案 §33 / §40 / §100 要求 3）。 |
| `TtsProviderSelectionTest` | 19 | 语音合成选择：默认值、音色解析、配置校验。 |
| `DefaultTurnDetectorTest` | 26 | TurnDetector 的时序 + 语义联合判定（方案 §21 / §24 / §98 / §102）。 |
| `RuleBasedSemanticCompletionDetectorTest` | 18 | 规则型语义完整性判断（方案 §22 / §23 / §102）。 |
| `SemanticCompletionCorpusTest` | 16 | 语义完整性判定的**语料回归**（方案 §19 / §22 / §23 / §98）。 |
| `TurnConfigTest` | 8 | Turn 时序配置（方案 §21）。 |
| `TurnDetectorSpecTest` | 9 | 方案 §98「必须测试」清单的逐条对照。 |
| `TurnTimingSpecTest` | 3 | 方案 §21「第一版 Turn Detector 规则」里**时间档位**那部分的逐条对照。 |
| `DebugPanelTest` | 4 | 调试面板的「一键复制诊断」。 |
| `DiagnosticsPrivacyTest` | 4 | 「复制出去的诊断报告里不能有孩子说的话」—— 这条红线的**专项守卫**。 |
| `StartChatDestinationTest` | 2 | 「开始聊天」的去向（见 [startChatDestination]）。 |
| `ConversationScreenTest` | 9 | 对话页的**界面**测试（Robolectric，跑在 JVM 上）。 |
| `HomeScreenTest` | 9 | 首页在「模型还没准备好」时该挡住「开始聊天」。 |
| `KeyStorageStatusTest` | 13 | 设置页两个状态行的**分支矩阵**测试（纯 JVM，不需要 Robolectric）。 |
| `RealtimeSectionTest` | 14 | 实时语音那一栏。 |
| `ServerUrlValidationTest` | 10 | 服务器地址的输入校验。 |
| `SettingsScreenTest` | 53 | 设置页的**界面**测试（Robolectric，跑在 JVM 上）。 |
| `SettingsViewModelTest` | 5 | 「这台设备上密钥能不能存下来」从存储传到设置页的**那一段接线**。 |
| `TtsStatusResTest` | 7 | 「语音合成」状态行的分支矩阵（纯 JVM，不需要 Robolectric）。 |
| `EnergyVadEngineTest` | 9 | 能量型 VAD（Silero 不可用时的降级实现）。 |
| `NoopVadEngineTest` | 4 | 占位 VAD 的行为约定。 |
| `SileroVadModelTest` | 10 | Silero VAD 的**真实推理**验证。 |
| `VadSegmenterTest` | 17 | VAD 滞回分段。 |

合计 **1180 个用例**（94 个测试类）。

> 这张表由 `tools/test-inventory.py` 从测试报告生成 —— **不要手改数字**。
> 加了测试之后跑一次 `./gradlew :app:testDebugUnitTest && python3 tools/test-inventory.py`。
> 「覆盖内容」那一列是人工维护的（新类会自动取它自己的 KDoc 第一句）。
<!-- END: test-inventory -->

</details>

## 许可证

本项目开源代码采用 [MIT License](LICENSE) 许可协议。第三方开源组件与模型许可证说明详见 [docs/THIRD-PARTY-NOTICES.md](docs/THIRD-PARTY-NOTICES.md)。

## 关于 365 开源计划

[365 开源计划](https://github.com/rockbenben/365opensource) 的第 **#040** 个项目——一个人 + AI，一年 300+ 个开源项目。

[提交你的需求 →](https://365.aishort.top/) · [Discord](https://discord.gg/PZTQfJ4GjX) · [Telegram](https://t.me/aishort_top)
