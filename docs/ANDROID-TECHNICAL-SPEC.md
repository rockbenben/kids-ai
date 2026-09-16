# 儿童 AI 自动语音聊天 Android 技术方案

## 1. 项目概述

### 1.1 项目目标

开发一个 Android 独立 AI 语音聊天应用，主要用于儿童与 AI 进行自然、连续的语音交流。

核心目标不是简单实现：

> 语音 → ASR → LLM → TTS

而是解决传统语音 AI 的核心体验问题：

1. 儿童说话中途停顿时，AI 不应过早抢话。
2. 环境噪音、咳嗽、笑声、碰撞、电视声等不能被误判成儿童说话结束。
3. 儿童说话较慢、思考时间较长时，AI 应耐心等待。
4. 儿童说完后，AI 应快速决定是否需要回复。
5. AI 不需要每句话都进行长篇回复。
6. AI 可以使用“嗯嗯”“哦～”“真的吗？”等短反馈维持自然对话。
7. AI 回复完成后自动重新进入监听状态。
8. 儿童可以随时打断 AI。
9. 音频处理、ASR、LLM、TTS 必须模块化，后续可以替换供应商或切换本地模型。
10. 尽可能减少儿童原始语音的长期存储。

---

# 2. 核心产品原则

整个项目遵循以下原则。

## 2.1 VAD 不等于一句话结束

这是整个系统最重要的原则。

不能使用：

```text
检测到静音
    ↓
认为用户说完
    ↓
调用 LLM
```

必须使用：

```text
声音检测
    ↓
语音检测
    ↓
ASR
    ↓
语义完整性判断
    ↓
Turn Detector
    ↓
决定是否结束当前 turn
```

例如：

```text
孩子：

“爸爸今天给我买了一个……”

停顿 1 秒
```

不能立即回复。

应该继续监听。

随后：

```text
“奥特曼。”
```

最终得到：

```text
爸爸今天给我买了一个奥特曼。
```

才认为 turn 完成。

---

# 3. 产品第一阶段范围

第一版本只实现一个核心模式：

## 自动聊天模式

打开应用：

```text
开始监听
    ↓
儿童说话
    ↓
自动识别
    ↓
自动判断是否说完
    ↓
判断 AI 是否需要回复
    ↓
生成回复
    ↓
播放语音
    ↓
继续监听
```

不实现：

- 用户账号
- 社交系统
- 多人聊天
- 复杂角色商城
- 推荐系统
- 云端音频历史
- 广告
- 支付
- 社区
- 复杂家长后台

第一版本重点验证：

> **AI 是否真的能够自然地和儿童连续聊天。**

---

# 4. Android 技术栈

## 4.1 基础

- Kotlin
- Android Gradle Plugin
- Gradle Kotlin DSL
- Jetpack Compose
- Material 3
- Kotlin Coroutines
- Kotlin Flow
- ViewModel
- Navigation Compose
- DataStore
- OkHttp
- kotlinx.serialization

UI 使用 Jetpack Compose。

Compose 本身采用声明式 UI，非常适合将聊天状态机直接映射到 UI 状态。

---

# 5. Android 版本策略

建议：

```text
minSdk = 26
targetSdk = 当前稳定 Android SDK
compileSdk = 当前稳定 Android SDK
```

不要为了兼容非常老的 Android 版本增加大量音频代码复杂度。

目标设备主要是：

```text
Android 10+
```

重点测试：

- Android 12
- Android 13
- Android 14
- Android 15
- 当前 Android 版本

---

# 6. 项目结构

推荐使用单 App 模块，但内部保持清晰分层。

```text
app/
├── src/main/java/io/github/rockbenben/kidsai/
│
├── MainActivity.kt
│
├── app/
│   ├── KidsAiApplication.kt
│   └── AppContainer.kt
│
├── ui/
│   ├── App.kt
│   ├── navigation/
│   ├── theme/
│   ├── screen/
│   │   ├── HomeScreen.kt
│   │   ├── ConversationScreen.kt
│   │   ├── SettingsScreen.kt
│   │   └── PermissionScreen.kt
│   └── component/
│
├── conversation/
│   ├── ConversationEngine.kt
│   ├── ConversationState.kt
│   ├── ConversationEvent.kt
│   ├── ConversationReducer.kt
│   └── ConversationConfig.kt
│
├── audio/
│   ├── AudioRecorder.kt
│   ├── AudioPlayer.kt
│   ├── AudioBuffer.kt
│   ├── AudioFormat.kt
│   └── AudioFocusManager.kt
│
├── vad/
│   ├── VadEngine.kt
│   ├── VadResult.kt
│   └── VadConfig.kt
│
├── asr/
│   ├── AsrEngine.kt
│   ├── AsrResult.kt
│   ├── AsrProvider.kt
│   └── RemoteAsrProvider.kt
│
├── turn/
│   ├── TurnDetector.kt
│   ├── TurnDecision.kt
│   ├── TurnContext.kt
│   └── SemanticCompletionDetector.kt
│
├── classifier/
│   ├── SpeechClassifier.kt
│   ├── SpeechClass.kt
│   └── ClassificationResult.kt
│
├── ai/
│   ├── ChatEngine.kt
│   ├── ResponseDecision.kt
│   ├── ChatMessage.kt
│   └── PromptBuilder.kt
│
├── tts/
│   ├── TtsEngine.kt
│   ├── TtsProvider.kt
│   └── RemoteTtsProvider.kt
│
├── network/
│   ├── ApiClient.kt
│   ├── WebSocketClient.kt
│   └── NetworkState.kt
│
├── data/
│   ├── settings/
│   ├── conversation/
│   └── local/
│
├── service/
│   └── ConversationForegroundService.kt
│
└── util/
    ├── Logger.kt
    ├── Time.kt
    └── Json.kt
```

---

# 7. 最重要的核心：ConversationEngine

整个应用的核心不是 Activity，也不是 ViewModel。

而是：

```text
ConversationEngine
```

它负责整个自动聊天生命周期。

核心接口：

```kotlin
interface ConversationEngine {

    fun start()

    fun stop()

    fun interrupt()

    fun observeState(): StateFlow<ConversationState>
}
```

---

# 8. ConversationState

定义明确状态：

```kotlin
sealed interface ConversationState {

    data object Idle : ConversationState

    data object Starting : ConversationState

    data object Listening : ConversationState

    data class ChildSpeaking(
        val partialText: String? = null
    ) : ConversationState

    data class WaitingForContinuation(
        val text: String,
        val elapsedMs: Long
    ) : ConversationState

    data class Thinking(
        val text: String
    ) : ConversationState

    data class PreparingResponse(
        val text: String
    ) : ConversationState

    data class Speaking(
        val text: String
    ) : ConversationState

    data class Error(
        val message: String
    ) : ConversationState
}
```

UI 只观察：

```text
ConversationState
```

不要让 UI 自己判断：

- 是否录音
- 是否结束
- 是否调用 LLM
- 是否播放 TTS

这些全部由 ConversationEngine 管理。

---

# 9. ConversationEvent

所有内部事件统一定义：

```kotlin
sealed interface ConversationEvent {

    data object Start : ConversationEvent

    data object Stop : ConversationEvent

    data object SpeechStarted : ConversationEvent

    data class PartialTranscript(
        val text: String
    ) : ConversationEvent

    data class FinalTranscript(
        val text: String
    ) : ConversationEvent

    data class NoiseDetected(
        val type: String
    ) : ConversationEvent

    data object PossibleSpeechEnd : ConversationEvent

    data object ConfirmSpeechEnd : ConversationEvent

    data object AiResponseStarted : ConversationEvent

    data object AiResponseFinished : ConversationEvent

    data object UserInterrupted : ConversationEvent

    data class Error(
        val throwable: Throwable
    ) : ConversationEvent
}
```

---

# 10. 完整状态机

核心流程：

```text
                    ┌──────────────┐
                    │     IDLE     │
                    └──────┬───────┘
                           │ start
                           ▼
                    ┌──────────────┐
                    │  LISTENING   │
                    └──────┬───────┘
                           │ speech detected
                           ▼
                    ┌──────────────┐
                    │ CHILD_SPEAK  │
                    └──────┬───────┘
                           │ silence
                           ▼
                ┌──────────────────────┐
                │ POSSIBLE_END         │
                └──────────┬───────────┘
                           │
                 ┌─────────┴─────────┐
                 │                   │
           incomplete             complete
                 │                   │
                 ▼                   ▼
        WAITING_FOR_MORE          THINKING
                 │                   │
                 │                   ▼
                 │              RESPONSE
                 │                   │
                 └───────┐     ┌─────┘
                         │     │
                         ▼     ▼
                      LISTENING
```

---

# 11. 音频采集

使用 Android 原生：

```text
AudioRecord
```

不要使用 Android `SpeechRecognizer` 作为核心连续识别方案。

Android 官方明确说明，`SpeechRecognizer` 的实现可能将音频流式传输到远程服务器，而且不适合连续识别，因为持续使用会消耗较多电量和带宽。

因此核心音频链路使用：

```text
AudioRecord
    ↓
PCM
    ↓
VAD
    ↓
ASR
```

---

# 12. 音频格式

第一版统一：

```text
PCM
16-bit
mono
16 kHz
```

即：

```text
sampleRate = 16000
channel = MONO
encoding = PCM_16BIT
```

所有 ASR Provider 尽量统一接受这个格式。

这样可以避免不同 ASR 服务之间不断进行格式转换。

---

# 13. AudioRecorder

接口：

```kotlin
interface AudioRecorder {

    suspend fun start()

    suspend fun stop()

    fun audioFlow(): Flow<ByteArray>
}
```

音频块建议：

```text
20ms ~ 40ms
```

不要一次缓存几秒再发送。

目标：

```text
AudioRecord
 ↓
20~40ms PCM chunk
 ↓
VAD
 ↓
ASR
```

---

# 14. VAD

VAD 只负责：

> “这一段音频有没有明显的人声？”

VAD 不负责：

> “孩子是不是说完了？”

必须严格区分。

接口：

```kotlin
interface VadEngine {

    fun process(audio: ByteArray): VadResult
}
```

结果：

```kotlin
data class VadResult(
    val speech: Boolean,
    val confidence: Float
)
```

---

# 15. VAD 第一版

建议优先采用成熟的小型 VAD，而不是自己训练。

要求：

- Android 本地运行
- CPU 消耗低
- 延迟低
- 不依赖网络
- 可以连续运行

候选：

```text
Silero VAD
```

或者其他 ONNX Runtime Mobile 兼容 VAD。

第一版允许通过接口替换：

```text
VadEngine
```

不要把具体 VAD 模型写死在 ConversationEngine 中。

---

# 16. SpeechClassifier

VAD 只知道：

```text
有声音
```

SpeechClassifier 判断：

```text
CHILD_SPEECH
ADULT_SPEECH
NOISE
LAUGHTER
COUGH
MUSIC
TV
UNKNOWN
```

第一版可以先采用：

```text
VAD + ASR confidence + 文本规则
```

不要第一版就训练复杂音频分类模型。

例如：

```text
没有 ASR 文本
+
短促声音
+
低 confidence
=
noise
```

后续再替换成专门的音频分类模型。

---

# 17. ASR 接口

```kotlin
interface AsrEngine {

    suspend fun start()

    suspend fun stop()

    fun sendAudio(audio: ByteArray)

    fun results(): Flow<AsrResult>
}
```

结果：

```kotlin
data class AsrResult(
    val text: String,
    val isFinal: Boolean,
    val confidence: Float,
    val startTimeMs: Long,
    val endTimeMs: Long
)
```

---

# 18. ASR 必须支持 Partial Result

例如儿童说：

```text
“我今天在学校……”
```

ASR 应该不断产生：

```text
我
我今天
我今天在
我今天在学校
```

系统利用 partial transcript 提前判断：

```text
语义是否已经完整？
```

而不是等最终 ASR 结果才开始处理。

---

# 19. TurnDetector

这是本项目最核心的模块之一。

接口：

```kotlin
interface TurnDetector {

    fun onSpeechStarted()

    fun onPartialText(text: String)

    fun onFinalText(text: String)

    fun onSilence(durationMs: Long): TurnDecision
}
```

---

# 20. TurnDetector 判断因素

不要只看：

```text
silenceMs
```

至少考虑：

```text
1. 静音时间
2. 当前文本长度
3. 文本是否语义完整
4. 是否存在未完成句式
5. ASR confidence
6. 儿童历史说话节奏
7. 最近是否连续出现 partial transcript
```

---

# 21. 第一版 Turn Detector 规则

建议：

```text
短静音 < 700ms
→ 不处理

700~1500ms
→ POSSIBLE_END

> 1500ms
→ 进一步判断

如果语义未完成
→ WAIT

如果语义完整
→ END
```

儿童模式可以默认：

```text
baseSilenceTimeout = 1800ms
```

而不是普通语音助手常用的较短 timeout。

---

# 22. 未完成句式检测

以下文本优先继续等待：

```text
我今天……
然后我……
因为……
但是……
可是……
我觉得……
那个……
我想说……
后来……
还有……
然后他就……
我妈妈说……
```

还包括：

```text
以“一个”
以“那个”
以“然后”
以“因为”
以“所以”
结尾
```

以及明显未完成的句子。

---

# 23. SemanticCompletionDetector

接口：

```kotlin
interface SemanticCompletionDetector {

    suspend fun isComplete(
        text: String,
        context: ConversationContext
    ): CompletionResult
}
```

结果：

```kotlin
data class CompletionResult(
    val complete: Boolean,
    val confidence: Float,
    val reason: String
)
```

---

# 24. 第一版不要每次调用大模型

可以采用：

```text
规则判断
    ↓
明显未完成
    ↓
直接 WAIT

明显完整
    ↓
直接 END

不确定
    ↓
调用轻量模型 / 后端小模型
```

这样可以降低：

- API 成本
- 延迟
- 网络请求数量

---

# 25. Response Decision

Turn 完成之后，不直接让 LLM 输出答案。

先判断：

> AI 是否需要回复？

接口：

```kotlin
interface ResponseDecisionEngine {

    suspend fun decide(
        context: ConversationContext
    ): ResponseDecision
}
```

---

# 26. ResponseDecision

```kotlin
sealed interface ResponseDecision {

    data object Silent : ResponseDecision

    data class Backchannel(
        val text: String
    ) : ResponseDecision

    data class Question(
        val text: String
    ) : ResponseDecision

    data class FullResponse(
        val text: String
    ) : ResponseDecision
}
```

---

# 27. 回复类型

## SILENT

例如：

```text
孩子：

“然后我就继续玩了。”
```

如果上下文没有继续交流必要，可以不回复。

继续监听。

---

## BACKCHANNEL

例如：

```text
嗯嗯。
```

```text
哦～
```

```text
真的吗？
```

---

## QUESTION

例如：

```text
“后来呢？”
```

```text
“你最喜欢哪个？”
```

---

## FULL_RESPONSE

真正需要解释、回答问题时才使用。

---

# 28. LLM Prompt 原则

系统 Prompt 不应该要求：

> 回答用户问题。

而应该要求：

> 作为一个自然、耐心、适合儿童交流的 AI 对话伙伴，根据儿童当前说话内容和上下文判断是否需要回应。

核心规则：

```text
1. 不要每句话都回复。
2. 不要长篇大论。
3. 儿童停顿时不要抢话。
4. 不确定儿童是否说完时等待。
5. 儿童讲故事时优先鼓励继续讲。
6. 多使用简短自然反馈。
7. 儿童主动提问时认真回答。
8. 不要假装自己是真人。
9. 不鼓励危险行为。
10. 不要求儿童提供敏感个人信息。
```

---

# 29. LLM 输出必须结构化

不要直接让模型返回自然语言。

推荐：

```json
{
  "action": "question",
  "text": "后来呢？",
  "emotion": "curious",
  "should_continue_listening": true
}
```

Action：

```text
silent
backchannel
question
response
```

---

# 30. ConversationContext

```kotlin
data class ConversationContext(
    val recentMessages: List<ChatMessage>,
    val currentText: String,
    val childProfile: ChildProfile?,
    val sessionSummary: String?,
    val timestamp: Long
)
```

---

# 31. ChatMessage

```kotlin
data class ChatMessage(
    val role: Role,
    val text: String,
    val timestamp: Long
)

enum class Role {
    CHILD,
    AI
}
```

---

# 32. 上下文策略

不要无限发送聊天历史。

采用：

```text
最近 10~20 轮
+
长期摘要
```

例如：

```text
Summary:

孩子喜欢恐龙和奥特曼。
今天去了学校。
老师表扬了孩子。
孩子现在正在讲学校发生的事情。
```

---

# 33. TTS

接口：

```kotlin
interface TtsEngine {

    suspend fun speak(text: String)

    suspend fun stop()

    fun isSpeaking(): Boolean
}
```

TTS Provider：

```text
LocalTtsProvider
RemoteTtsProvider
```

第一版允许：

```text
系统 Android TTS
```

作为 fallback。

---

# 34. TTS 播放必须支持 Interrupt

非常重要。

当 AI 正在说：

> “原来是这样呀，那你后来……”

孩子突然：

> “不是！”

系统必须：

```text
停止 TTS
 ↓
清除剩余音频
 ↓
立即切换 Listening
 ↓
重新识别儿童语音
```

不能让 AI 把整句话播放完。

---

# 35. Barge-in

定义：

> 用户在 AI 说话过程中开始说话。

状态：

```text
AI_SPEAKING
      │
      │ VAD detects child speech
      ▼
INTERRUPTING
      │
      ├── stop TTS
      ├── flush audio buffer
      └── start ASR
              │
              ▼
          CHILD_SPEAKING
```

这是体验非常关键的一项。

---

# 36. 防止 TTS 自己触发麦克风

AI 播放声音时，麦克风仍可能收到扬声器声音。

必须增加：

```text
echo control
```

优先使用：

```text
Android Acoustic Echo Canceler
```

以及：

```text
AudioRecord
+
AudioTrack
+
AudioFocus
```

并在软件层增加：

```text
TTS playback state
```

---

# 37. 音频状态

定义：

```kotlin
enum class AudioMode {
    LISTENING,
    CHILD_SPEAKING,
    AI_SPEAKING,
    INTERRUPTED
}
```

AI 播放时：

```text
VAD sensitivity
```

需要适当调整。

---

# 38. WebSocket

推荐：

```text
Android
   │
   │ WebSocket
   ▼
Backend
```

而不是 Android 直接连接多个 AI 服务。

原因：

```text
Android
 ↓
一个 WebSocket
 ↓
Backend
 ↓
ASR / LLM / TTS
```

更容易：

- 换模型
- 换供应商
- 隐藏 API Key
- 做日志
- 做限流
- 做成本控制

---

# 39. WebSocket 消息协议

统一 JSON：

```json
{
  "type": "speech.partial",
  "sessionId": "xxx",
  "text": "我今天在学校"
}
```

事件类型：

```text
session.start
session.stop

audio.start
audio.chunk
audio.end

speech.started
speech.partial
speech.final

turn.waiting
turn.completed

ai.thinking
ai.response

tts.started
tts.chunk
tts.finished

error
```

---

# 40. Audio chunk

如果采用 WebSocket 音频流：

```json
{
  "type": "audio.chunk",
  "seq": 1234,
  "timestamp": 123456789,
  "data": "..."
}
```

实际生产环境建议：

```text
Binary WebSocket Frame
```

发送 PCM。

不要把 PCM Base64 后塞进 JSON。

---

# 41. Session

每次聊天建立：

```text
sessionId
```

例如：

```text
session_20260916_xxxxx
```

客户端：

```text
session.start
```

服务器返回：

```json
{
  "type": "session.started",
  "sessionId": "xxx"
}
```

---

# 42. 后端推荐结构

第一阶段：

```text
backend/
├── src/
│   ├── main.ts
│   ├── websocket/
│   ├── session/
│   ├── asr/
│   ├── llm/
│   ├── tts/
│   ├── conversation/
│   ├── safety/
│   └── config/
│
├── package.json
├── Dockerfile
└── docker-compose.yml
```

推荐：

```text
Node.js
TypeScript
Fastify
WebSocket
```

原因是你本身已经比较熟悉 TypeScript/Next.js 生态，用 TypeScript 写这个中间层会更容易交给 AI Coding Agent 维护。

---

# 43. Backend Provider 抽象

ASR：

```typescript
interface AsrProvider {
  start(session: Session): Promise<void>
  sendAudio(audio: Buffer): Promise<void>
  stop(session: Session): Promise<void>
}
```

LLM：

```typescript
interface LlmProvider {
  generate(
    context: ConversationContext
  ): Promise<ResponseDecision>
}
```

TTS：

```typescript
interface TtsProvider {
  synthesize(
    text: string
  ): AsyncIterable<Buffer>
}
```

---

# 44. Provider 配置

不要把服务商名称写死。

例如：

```env
ASR_PROVIDER=xxx
LLM_PROVIDER=xxx
TTS_PROVIDER=xxx
```

配置：

```env
LLM_API_KEY=
LLM_BASE_URL=
LLM_MODEL=

ASR_API_KEY=
ASR_BASE_URL=
ASR_MODEL=

TTS_API_KEY=
TTS_BASE_URL=
TTS_MODEL=
```

---

# 45. 不要把 API Key 放 Android

这是硬性要求。

错误：

```text
Android APK
 ↓
OPENAI_API_KEY
```

因为 APK 可以被反编译。

正确：

```text
Android
 ↓
自己的 Backend
 ↓
第三方 API
```

---

# 46. Android 前台服务

如果需要在应用 UI 之外持续使用麦克风，必须认真处理 Android Foreground Service。

Android 14+ 对前台服务类型和权限有明确要求；麦克风场景需要声明 `microphone` 类型并申请相应权限。

Manifest 至少需要考虑：

```xml
<uses-permission
    android:name="android.permission.RECORD_AUDIO" />

<uses-permission
    android:name="android.permission.FOREGROUND_SERVICE" />

<uses-permission
    android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />
```

Service：

```xml
<service
    android:name=".service.ConversationForegroundService"
    android:exported="false"
    android:foregroundServiceType="microphone" />
```

---

# 47. 前台服务启动时机

不能设计成：

```text
App 在后台
 ↓
随时启动 microphone foreground service
```

Android 12+ 对后台启动前台服务有限制；Android 14+ 对 microphone 前台服务还会检查 `RECORD_AUDIO` 等前置条件。

因此第一版：

```text
用户打开 App
 ↓
用户点击“开始聊天”
 ↓
申请 RECORD_AUDIO
 ↓
确认权限
 ↓
启动 ConversationForegroundService
```

不要做：

```text
手机开机
 ↓
自动偷偷开始监听
```

Android 当前系统限制也明确涉及 microphone 前台服务从后台启动的场景。

---

# 48. Permission UX

第一次打开：

```text
欢迎来到 AI 小伙伴

为了能够听到你说话，
需要使用麦克风。

[开始设置]
```

系统权限：

```text
允许使用麦克风
```

拒绝后：

```text
无法进行语音聊天。

[重新授权]
```

不要不停弹权限窗口。

---

# 49. 首页 UI

第一版极简：

```text
┌──────────────────────┐
│                      │
│       AI 小伙伴      │
│                      │
│        🤖            │
│                      │
│     正在等待你       │
│                      │
│                      │
│     [ 开始聊天 ]      │
│                      │
│                      │
│       设置            │
└──────────────────────┘
```

开始后：

```text
┌──────────────────────┐
│       AI 小伙伴      │
│                      │
│          ●           │
│       正在听         │
│                      │
│ “我今天去了学校……”  │
│                      │
│                      │
│       [结束聊天]      │
└──────────────────────┘
```

---

# 50. Conversation UI

状态动态显示：

```text
正在听……
```

```text
我在想一想……
```

```text
AI 正在说……
```

```text
你可以随时说话打断我
```

不要显示大量技术状态。

Debug 模式可以显示：

```text
VAD
ASR
TURN
LLM
TTS
latency
```

正式模式隐藏。

---

# 51. Settings

第一版只需要：

```text
AI 声音
AI 说话速度
回复长度
等待时间
是否保存聊天记录
```

高级设置：

```text
ASR Provider
LLM Provider
TTS Provider
Server URL
```

开发版本允许。

正式版本可以隐藏。

---

# 52. Child Mode

可以设置：

```text
儿童年龄：

3-5
6-8
9-12
13+
```

年龄主要影响：

```text
语言复杂度
回复长度
等待时间
提问方式
```

例如：

```text
3-5：
短句
简单词语
更多情绪反馈

9-12：
可以进行更复杂解释
```

---

# 53. 家长安全策略

这是儿童产品必须考虑的核心模块。

建立：

```text
SafetyFilter
```

处理：

```text
child input
AI output
```

AI 输出必须经过安全检查。

流程：

```text
Child Speech
 ↓
ASR
 ↓
Conversation Decision
 ↓
LLM
 ↓
Safety Filter
 ↓
TTS
```

不要：

```text
LLM
 ↓
直接 TTS
```

---

# 54. 安全策略

AI 不应该：

- 鼓励危险行为
- 教导儿童伤害自己或他人
- 鼓励逃离家长监管
- 要求儿童提供密码
- 要求儿童提供银行卡信息
- 要求儿童提供详细住址
- 要求儿童发送照片
- 鼓励儿童隐瞒危险事情
- 主动发展不适当的亲密关系

遇到高风险内容：

```text
简短回应
+
鼓励联系可信任的成年人
```

---

# 55. 隐私设计

默认原则：

```text
原始音频：
不长期保存
```

推荐：

```text
AudioRecord
 ↓
ASR
 ↓
处理完成
 ↓
释放 Buffer
```

聊天记录：

```text
默认本地保存
```

提供：

```text
删除全部聊天记录
```

如果使用云端 ASR / LLM / TTS，需要在产品中明确告知家长数据处理方式。

---

# 56. 日志系统

开发版本保存：

```text
sessionId
state
VAD event
ASR latency
LLM latency
TTS latency
network latency
error
```

不要默认记录：

```text
完整儿童原始音频
```

日志可以记录：

```text
textLength
```

而不是完整文本。

例如：

```text
ASR final:
length=28
confidence=0.96
```

---

# 57. 性能目标

第一阶段目标：

```text
VAD latency
< 100ms

ASR partial
< 500ms

Turn detection
< 300ms

LLM response
尽量 < 1.5s

TTS first audio
尽量 < 700ms
```

最终：

```text
儿童说完
 ↓
AI 开始发声
```

目标：

```text
< 2 seconds
```

理想状态：

```text
~1 second
```

---

# 58. 关键指标

必须统计：

```text
speech_to_response_ms
```

即：

```text
儿童最后一个有效语音
→
AI 第一个可听见声音
```

同时统计：

```text
false_turn_end_rate
```

即：

> AI 错误认为儿童已经说完的比例。

这个指标比普通 ASR accuracy 更重要。

---

# 59. 核心质量指标

第一版重点：

### ① 错误抢话率

儿童没有说完：

```text
AI 提前回复
```

越低越好。

### ② 错误等待率

儿童已经说完：

```text
AI 长时间不回复
```

越低越好。

### ③ 打断成功率

儿童：

```text
“不是！”
```

AI 是否能立即停止。

### ④ 噪声误触发率

例如：

```text
咳嗽
笑
碰桌子
电视
玩具
```

是否导致 AI 回复。

---

# 60. 测试数据集

开发阶段建立：

```text
test/audio/
```

分类：

```text
normal/
pause/
noise/
child/
adult/
laughter/
cough/
tv/
music/
unfinished/
complete/
interrupt/
```

例如：

```text
unfinished_001.wav
unfinished_002.wav

noise_001.wav
noise_002.wav

interrupt_001.wav
```

---

# 61. 自动化 Turn Detector 测试

输入：

```text
“爸爸今天给我买了一个”
silence=2000ms
```

预期：

```text
WAIT
```

输入：

```text
“爸爸今天给我买了一个奥特曼”
silence=1800ms
```

预期：

```text
END
```

输入：

```text
“然后……”
silence=2000ms
```

预期：

```text
WAIT
```

---

# 62. Noise 测试

输入：

```text
咳嗽
```

预期：

```text
NOISE
```

输入：

```text
笑声
```

预期：

```text
NOISE / BACKCHANNEL
```

不能直接：

```text
调用 LLM
```

---

# 63. Interrupt 测试

场景：

```text
AI：

“其实恐龙生活在很久很久以前……”

儿童：

“不是！”
```

要求：

```text
检测儿童语音
 ↓
< 300ms
 ↓
停止 TTS
```

---

# 64. 网络断开

不能导致 App 崩溃。

状态：

```text
NETWORK_ERROR
```

UI：

```text
网络连接出现问题
```

如果 AI 正在播放：

```text
播放当前已经收到的音频
```

然后进入：

```text
Listening / Retry
```

---

# 65. ASR 失败

策略：

```text
重试一次
```

如果继续失败：

```text
“我刚才没有听清，你再说一次好吗？”
```

然后恢复：

```text
Listening
```

---

# 66. LLM 超时

不要一直等待。

例如：

```text
timeout = 8s
```

超时：

```text
“嗯，我想听你继续说。”
```

然后恢复监听。

---

# 67. TTS 失败

如果 TTS 失败：

```text
切换本地 Android TTS
```

如果本地 TTS 也不可用：

```text
显示文本
```

开发阶段必须保证：

> TTS 故障不能让整个 ConversationEngine 崩溃。

---

# 68. App 生命周期

状态：

```text
Activity
   │
   └── ViewModel
          │
          └── ConversationEngine
```

后台：

```text
ConversationForegroundService
          │
          └── ConversationEngine
```

不要让：

```text
Activity
```

直接控制：

```text
AudioRecord
```

否则 Activity 重建、屏幕旋转等都会造成音频状态混乱。

---

# 69. ViewModel

```kotlin
class ConversationViewModel(
    private val engine: ConversationEngine
) : ViewModel() {

    val state =
        engine.observeState()

    fun start() {
        engine.start()
    }

    fun stop() {
        engine.stop()
    }

    fun interrupt() {
        engine.interrupt()
    }
}
```

---

# 70. DataStore

用于保存：

```text
voice
speechRate
responseLength
waitTimeout
childAgeGroup
saveHistory
serverUrl
```

不要使用 SharedPreferences 保存复杂配置。

---

# 71. 配置模型

```kotlin
data class AppSettings(
    val childAgeGroup: ChildAgeGroup = ChildAgeGroup.AGE_6_8,
    val speechRate: Float = 1.0f,
    val waitTimeoutMs: Long = 1800,
    val responseLength: ResponseLength = ResponseLength.SHORT,
    val saveHistory: Boolean = true
)
```

---

# 72. AI 回复长度

默认：

```text
SHORT
```

规则：

```text
普通聊天：
1~2 句话

孩子提问：
根据问题回答

故事：
优先鼓励孩子继续

复杂知识：
可以适当增加长度
```

不要默认生成长文章。

---

# 73. AI 语气

应该：

```text
自然
温和
有耐心
简短
有一点活泼
```

避免：

```text
机械
说教
过度兴奋
每句话都“太棒啦！”
```

尤其不要：

```text
孩子：
“我摔了一跤。”

AI：
“哇！太棒啦！”
```

应该理解上下文。

---

# 74. AI 主动性

AI 可以主动：

```text
提问
追问
鼓励
回应情绪
```

但不能：

```text
连续追问
```

例如：

```text
“后来呢？”

孩子回答

“为什么？”

孩子回答

“那你觉得呢？”

```

连续这样会像审问。

应该适当：

```text
statement
+
question
```

---

# 75. 会话摘要

超过：

```text
20 turns
```

生成摘要：

```text
ConversationSummary
```

然后删除旧消息上下文。

---

# 76. Backend Session

服务器保存：

```text
sessionId
createdAt
lastActiveAt
conversationSummary
recentMessages
```

默认：

```text
session结束后不永久保存
```

除非用户明确启用历史记录。

---

# 77. WebSocket 重连

客户端：

```text
CONNECTED
DISCONNECTED
RECONNECTING
FAILED
```

策略：

```text
1s
2s
4s
8s
```

最多：

```text
3~5 次
```

不要无限重连。

---

# 78. 服务器心跳

每：

```text
20~30s
```

发送：

```text
ping
```

客户端：

```text
pong
```

避免 NAT / 移动网络连接被无声断开。

---

# 79. Android 网络切换

需要监听：

```text
WiFi
Mobile
Offline
```

如果：

```text
WiFi → 5G
```

WebSocket 断开：

```text
自动重连
```

但是不要丢失本地 Conversation State。

---

# 80. 本地模型设计

第一版不要强制全部本地化。

推荐：

```text
本地：
VAD
音频处理
Turn Detector 基础规则

服务器：
ASR
LLM
TTS
```

以后再逐步：

```text
本地 ASR
本地 TTS
本地小模型
```

---

# 81. 为什么不建议第一版全本地

因为你的真正难点不是模型运行。

真正难点：

```text
什么时候听
什么时候等
什么时候回复
什么时候打断
什么时候保持沉默
```

先验证 Conversation Engine。

模型可以随时替换。

---

# 82. Provider 架构

最终：

```text
Audio
 │
 ▼
VAD
 │
 ▼
SpeechClassifier
 │
 ▼
ASR Provider
 │
 ▼
TurnDetector
 │
 ▼
ResponseDecision
 │
 ▼
LLM Provider
 │
 ▼
SafetyFilter
 │
 ▼
TTS Provider
 │
 ▼
AudioPlayer
```

每层都必须可以单独替换。

---

# 83. Dependency Injection

建议使用：

```text
手写 AppContainer
```

第一版不需要为了 DI 引入过重框架。

例如：

```kotlin
class AppContainer {

    val audioRecorder = AudioRecorderImpl()

    val vadEngine = SileroVadEngine()

    val asrEngine = RemoteAsrEngine()

    val turnDetector = TurnDetectorImpl()

    val llmEngine = RemoteLlmEngine()

    val ttsEngine = RemoteTtsEngine()

    val conversationEngine =
        ConversationEngineImpl(
            audioRecorder,
            vadEngine,
            asrEngine,
            turnDetector,
            llmEngine,
            ttsEngine
        )
}
```

---

# 84. Error Handling

所有底层模块都不能直接：

```kotlin
throw RuntimeException()
```

导致整个聊天结束。

统一：

```kotlin
sealed interface EngineError {

    data object MicrophonePermissionDenied : EngineError

    data object AudioUnavailable : EngineError

    data object NetworkUnavailable : EngineError

    data object AsrFailed : EngineError

    data object LlmTimeout : EngineError

    data object TtsFailed : EngineError

    data class Unknown(
        val message: String
    ) : EngineError
}
```

---

# 85. Logging

统一：

```kotlin
Logger.d(...)
Logger.i(...)
Logger.w(...)
Logger.e(...)
```

禁止：

```kotlin
println()
```

生产版本可以关闭 debug logging。

---

# 86. Debug 面板

开发版本提供：

```text
Conversation Debug

State:
LISTENING

VAD:
speech=true
confidence=0.92

ASR:
“我今天在学校……”

Turn:
WAITING
silence=1100ms

LLM:
waiting

TTS:
idle
```

这样调试会非常方便。

---

# 87. Debug Metrics

每轮记录：

```text
sessionId
turnId

speechStart
speechEnd

asrFirstPartial
asrFinal

turnDecision

llmStart
llmFirstToken
llmFinished

ttsStart
ttsFirstAudio
ttsFinished
```

最终计算：

```text
ASR latency
LLM latency
TTS latency
End-to-end latency
```

---

# 88. Android 电量

持续监听非常耗电。

优化原则：

```text
VAD 本地运行
```

而不是：

```text
一直上传 PCM 到服务器
```

只有检测到可能的人声：

```text
开始上传
```

例如：

```text
silence
 ↓
local VAD
 ↓
不要上传
```

检测到：

```text
speech
 ↓
开始 ASR stream
```

---

# 89. 音频上传策略

推荐：

```text
Pre-roll buffer
```

本地始终保留：

```text
300~500ms
```

最近音频。

当 VAD 判断开始说话：

```text
发送 pre-roll
+
后续音频
```

避免把孩子开头第一个字截掉。

---

# 90. Post-roll

孩子说完之后：

```text
继续采集 300~500ms
```

避免最后一个字被截断。

---

# 91. 推荐 Audio Pipeline

```text
Microphone
    │
    ▼
AudioRecord
    │
    ▼
PCM 16kHz
    │
    ├─────────────┐
    ▼             ▼
VAD          Pre-roll Buffer
    │
    ▼
Speech Start
    │
    ▼
ASR Stream
    │
    ▼
Partial Transcript
    │
    ▼
Turn Detector
    │
    ▼
Final Transcript
```

---

# 92. MVP 第一阶段必须实现

严格按这个顺序。

## Phase 1

```text
Android 项目
Compose UI
权限
AudioRecord
```

完成：

```text
能够采集麦克风 PCM
```

---

## Phase 2

```text
VAD
```

完成：

```text
能识别：
静音
/
说话
```

---

## Phase 3

```text
ASR Provider
```

完成：

```text
语音 → partial text → final text
```

---

## Phase 4

```text
TurnDetector
```

完成：

```text
孩子说完
/
孩子没说完
```

这是第一阶段最重要的测试。

---

## Phase 5

```text
LLM
```

完成：

```text
是否回复
/
回复内容
```

---

## Phase 6

```text
TTS
```

完成：

```text
文字 → 语音
```

---

## Phase 7

```text
Barge-in
```

完成：

```text
AI 说话
+
儿童打断
=
立即停止 AI
```

---

## Phase 8

```text
Foreground Service
```

完成：

```text
切换后台后
聊天状态保持
```

Android 当前对 microphone 前台服务有明确的权限和启动限制，所以这一步不能简单当作普通后台线程处理。

---

# 93. AI Coding Agent 实施顺序

不要一次让 Coding Agent 生成整个项目。

应该按照：

```text
Task 1
项目初始化

Task 2
AudioRecord

Task 3
VAD

Task 4
ASR

Task 5
TurnDetector

Task 6
LLM

Task 7
TTS

Task 8
ConversationEngine

Task 9
Barge-in

Task 10
ForegroundService

Task 11
Settings

Task 12
测试

Task 13
性能优化
```

每一步：

```text
实现
→ 编译
→ 测试
→ 修复
→ 再进入下一阶段
```

---

# 94. 给 AI Coding Agent 的总规则

Coding Agent 必须遵守：

```text
1. 不要一次重写整个项目。
2. 每次只完成一个明确阶段。
3. 修改代码前先检查现有项目结构。
4. 不要删除已有可用代码。
5. 不要把 API Key 写入 Android 客户端。
6. 所有网络服务都必须通过 Provider 抽象。
7. AudioRecord、VAD、ASR、TurnDetector、LLM、TTS 必须解耦。
8. UI 不允许直接操作底层音频。
9. 不允许 Activity 持有 AudioRecord 生命周期。
10. 所有长时间任务使用 Coroutine。
11. 所有状态通过 StateFlow 暴露。
12. 所有异常必须可恢复。
13. 所有核心模块必须有单元测试。
14. 不要为了“未来可能需要”加入大量依赖。
15. 不要第一版加入账号、支付、广告等无关功能。
```

---

# 95. 第一阶段 Coding Agent Prompt

第一条指令可以直接给 Coding Agent：

```text
你现在负责实现一个 Android 原生儿童 AI 自动语音聊天应用。

请严格按照 docs/ANDROID-TECHNICAL-SPEC.md 实现。

当前只完成 Phase 1，不要提前实现 ASR、LLM、TTS。

目标：

1. 创建 Kotlin Android 项目。
2. 使用 Jetpack Compose。
3. 使用 ViewModel + StateFlow。
4. 创建清晰的模块目录：
   audio/
   conversation/
   vad/
   asr/
   turn/
   ai/
   tts/
   service/
   data/
   ui/
5. 实现 RECORD_AUDIO 权限申请。
6. 实现 AudioRecord 音频采集。
7. 音频格式统一为：
   PCM 16-bit
   mono
   16kHz
8. AudioRecord 生命周期不能由 Activity 直接管理。
9. 创建 AudioRecorder 接口。
10. 使用 Coroutine/Flow 输出音频数据。
11. 创建基础 ConversationEngine 接口和状态模型。
12. UI 只显示当前状态。
13. 添加最基本的 Debug 信息。
14. 不添加真实 AI API。
15. 不添加 API Key。
16. 不引入不必要的第三方库。

完成后：

- 执行 Gradle build。
- 修复所有编译错误。
- 为 AudioRecorder 添加基本单元测试。
- 总结修改的文件。
- 不要实现下一阶段。
```

---

# 96. 第二阶段 Prompt

```text
继续按照 docs/ANDROID-TECHNICAL-SPEC.md。

当前只实现 Phase 2：VAD。

要求：

1. 保持现有 AudioRecorder 不变。
2. 创建 VadEngine 接口。
3. 实现本地 VAD Provider。
4. VAD 输入 AudioRecorder 的 PCM Flow。
5. 输出：
   speech
   confidence
6. 不把 VAD 和 ConversationEngine 写死耦合。
7. 能够在 Debug UI 显示：
   SPEECH
   SILENCE
   confidence
8. 不实现 ASR。
9. 不实现 LLM。
10. 不实现 TTS。

完成后执行：
- build
- unit tests
- basic instrumentation tests

只完成 Phase 2。
```

---

# 97. 第三阶段 Prompt

```text
继续按照 docs/ANDROID-TECHNICAL-SPEC.md。

实现 Phase 3：ASR Provider。

要求：

1. 创建 AsrEngine 接口。
2. 支持 partial transcript。
3. 支持 final transcript。
4. ASR Provider 与 ConversationEngine 解耦。
5. API Key 不能出现在 Android。
6. 通过 Backend/WebSocket 连接远程 ASR。
7. 定义明确的 WebSocket message protocol。
8. 支持断线和重连。
9. ASR 失败不能导致 App 崩溃。
10. Debug UI 显示 partial/final transcript。

不要实现 LLM 和 TTS。
```

---

# 98. 第四阶段 Prompt

```text
继续按照 docs/ANDROID-TECHNICAL-SPEC.md。

实现 Phase 4：TurnDetector。

这是整个项目的核心。

要求：

1. 创建 TurnDetector 接口。
2. 不允许只通过 silence timeout 判断 turn end。
3. 综合：
   - silence duration
   - partial transcript
   - final transcript
   - semantic completeness
   - confidence
4. 实现未完成句式检测。
5. 儿童默认等待时间使用 1800ms 左右。
6. 短于 700ms 的静音不要结束 turn。
7. 对明显未完成句子继续等待。
8. 对明显完整句子允许结束。
9. 不调用大型 LLM 进行普通 Turn Detection。
10. 创建完整单元测试。

必须测试：

“爸爸今天给我买了一个” => WAIT

“爸爸今天给我买了一个奥特曼” => END

“然后……” => WAIT

“我今天特别开心。” => END

“嗯……” => WAIT

咳嗽/笑声/噪音 => 不应触发 END。

完成后输出 TurnDetector 测试结果。
```

---

# 99. 第五阶段 Prompt

```text
继续按照 docs/ANDROID-TECHNICAL-SPEC.md。

实现 Phase 5：LLM Conversation Decision。

要求：

1. 创建 ResponseDecisionEngine。
2. LLM 必须输出结构化 JSON。
3. Action 只能是：
   silent
   backchannel
   question
   response
4. 不要每句话都回复。
5. 儿童讲故事时优先鼓励继续。
6. 回复必须简短自然。
7. 不允许把儿童对话变成长篇科普。
8. 创建 SafetyFilter。
9. LLM Provider 必须可以替换。
10. API Key 只能存在 Backend。
11. Android 不保存第三方 API Key。
12. 创建 mock LLM Provider 供测试。

不要实现 TTS。
```

---

# 100. 第六阶段 Prompt

```text
继续按照 docs/ANDROID-TECHNICAL-SPEC.md。

实现 Phase 6：TTS。

要求：

1. 创建 TtsEngine 接口。
2. 创建 RemoteTtsProvider。
3. 支持音频流式返回。
4. 支持立即 stop。
5. AudioPlayer 独立实现。
6. TTS 播放期间允许 VAD 检测儿童声音。
7. 不允许 TTS 播放完成前阻塞 ConversationEngine。
8. TTS 失败后必须能够恢复 Listening。
9. 提供 Android 本地 TTS fallback。
10. 不让 TTS 错误导致应用崩溃。
```

---

# 101. 第七阶段 Prompt

```text
继续按照 docs/ANDROID-TECHNICAL-SPEC.md。

现在实现完整 ConversationEngine。

完整流程：

LISTENING
→ CHILD_SPEAKING
→ POSSIBLE_END
→ WAITING_FOR_CONTINUATION
→ THINKING
→ RESPONSE
→ TTS
→ LISTENING

要求：

1. 所有状态通过 StateFlow 输出。
2. 所有事件通过统一 Event 模型处理。
3. 不允许 UI 直接控制底层音频。
4. 支持儿童连续说话。
5. 支持儿童停顿。
6. 支持噪声。
7. 支持 AI 不回复。
8. 支持 backchannel。
9. 支持 question。
10. 支持 full response。
11. 支持异常恢复。
12. 创建状态机单元测试。

重点测试：
连续讲话
中途停顿
噪音
AI 不回复
LLM timeout
TTS failure
network failure
```

---

# 102. 第八阶段 Prompt

```text
继续按照 docs/ANDROID-TECHNICAL-SPEC.md。

实现 Barge-in。

场景：

AI 正在说话时，儿童开始说话。

要求：

1. VAD 检测到儿童语音。
2. 立即停止 TTS。
3. 清空播放器剩余音频。
4. 立即进入 CHILD_SPEAKING。
5. 重新进入 ASR。
6. 不丢失儿童讲话开头。
7. 增加 300~500ms pre-roll。
8. 测试 AI 播放期间儿童插话。
9. 测量停止 TTS 延迟。
10. 目标小于 300ms。
```

---

# 103. 第九阶段 Prompt

```text
继续按照 docs/ANDROID-TECHNICAL-SPEC.md。

实现 ConversationForegroundService。

要求：

1. Android 14+ 正确声明 microphone foreground service。
2. 正确处理 RECORD_AUDIO。
3. 用户点击开始聊天后启动服务。
4. App 后台时保持聊天状态。
5. Notification 显示当前聊天状态。
6. 用户可以从 Notification 停止聊天。
7. 不允许后台偷偷启动麦克风。
8. 正确处理 Android 12+、14+ 的 foreground service 限制。
9. Service 生命周期不能造成 AudioRecord 泄漏。
10. Activity 销毁后 ConversationEngine 仍可以工作。
11. Service 停止后释放全部音频资源。
```

---

# 104. 第十阶段 Prompt

```text
现在进行完整测试和代码审查。

按照 docs/ANDROID-TECHNICAL-SPEC.md 检查整个项目。

重点检查：

1. AudioRecord 是否泄漏。
2. Coroutine 是否泄漏。
3. WebSocket 是否正确关闭。
4. TTS 是否正确停止。
5. Barge-in 是否正确。
6. VAD 是否误触发。
7. TurnDetector 是否抢话。
8. Activity 重建是否影响聊天。
9. Android 后台切换是否影响聊天。
10. 网络断开是否崩溃。
11. API Key 是否进入 APK。
12. 是否存在硬编码 Provider。
13. 是否存在 UI 直接控制底层音频。
14. 是否存在不必要依赖。
15. 是否存在明显的线程安全问题。

运行：

./gradlew test
./gradlew lint
./gradlew assembleDebug

修复发现的问题。

不要增加新的产品功能。
```

---

# 105. Definition of Done

第一版只有同时满足以下条件才算完成。

## 基础

```text
[ ] App 可以启动
[ ] 权限流程正常
[ ] 可以开始聊天
[ ] 可以结束聊天
```

## 音频

```text
[ ] AudioRecord 正常
[ ] VAD 正常
[ ] 无明显内存泄漏
[ ] 无明显爆音
```

## ASR

```text
[ ] partial transcript
[ ] final transcript
[ ] 网络异常恢复
```

## Turn

```text
[ ] 能等待儿童停顿
[ ] 不因咳嗽触发回复
[ ] 不因笑声触发回复
[ ] 不因短暂噪音触发回复
[ ] 未完成句子不会抢话
```

## LLM

```text
[ ] 可以 silent
[ ] 可以 backchannel
[ ] 可以 question
[ ] 可以 response
```

## TTS

```text
[ ] 正常播放
[ ] 可以停止
[ ] 可以打断
[ ] 播放结束后自动监听
```

## Barge-in

```text
[ ] 儿童可以打断 AI
[ ] TTS 快速停止
[ ] 不丢失儿童语音
```

## Android

```text
[ ] 前台服务正常
[ ] Android 12+
[ ] Android 14+
[ ] Android 15+
```

---

# 106. 第一版不要追求的东西

明确禁止 AI Coding Agent 自行扩展：

```text
不要：
账号系统
不要：
会员系统
不要：
支付
不要：
广告
不要：
社区
不要：
角色商城
不要：
复杂动画
不要：
多端同步
不要：
家长管理后台
不要：
复杂数据库
不要：
训练自己的大模型
```

第一阶段只验证：

> **儿童和 AI 能不能自然地连续说话。**

---

# 107. 项目最终架构

最终希望达到：

```text
                 Android App
                      │
              ┌───────▼────────┐
              │ Conversation UI │
              └───────┬────────┘
                      │
              ┌───────▼────────┐
              │ Conversation    │
              │ Engine          │
              └───────┬────────┘
                      │
       ┌──────────────┼──────────────┐
       │              │              │
       ▼              ▼              ▼
     Audio           Turn           AI
     Engine          Engine         Engine
       │              │              │
       ▼              ▼              ▼
      VAD            ASR           LLM
       │                             │
       │                         Safety
       │                             │
       └──────────────┬──────────────┘
                      │
                     TTS
                      │
                      ▼
                  AudioPlayer
```

Backend：

```text
                Android
                   │
                WebSocket
                   │
                   ▼
              API Gateway
                   │
       ┌───────────┼───────────┐
       ▼           ▼           ▼
      ASR         LLM         TTS
       │           │           │
       └───────────┼───────────┘
                   ▼
             Conversation
                Session
```

---

# 108. 最终产品体验

最终用户不应该感觉自己在操作：

```text
ASR
LLM
TTS
VAD
```

而应该感觉：

```text
打开 App

↓

AI：

“嗨～今天过得怎么样？”

↓

孩子：

“我今天去了学校……”

↓

孩子停顿

↓

AI 不抢话

↓

孩子：

“然后老师表扬我了。”

↓

AI：

“真的吗？为什么表扬你呀？”

↓

孩子继续说

↓

AI 继续听

↓

孩子突然：

“不是！”

↓

AI 立即停止说话

↓

AI：

“哦，那我听错啦，你告诉我。”

↓

继续聊天
```

这才是这个项目真正应该追求的产品效果。

---

# 109. 最核心的技术优先级

如果开发过程中遇到时间或资源限制，优先级严格按照：

```text
P0
Turn Detection
Barge-in
Audio Pipeline
VAD

P1
ASR
LLM Response Decision
TTS

P2
Foreground Service
Network Recovery
Safety Filter

P3
UI
Settings
History

P4
本地 ASR
本地 TTS
本地 LLM
```

**不要反过来。**

这个产品的竞争力不是“接了哪个大模型”，而是：

> **它比普通语音 AI 更懂儿童什么时候还没说完，以及什么时候真的需要 AI 开口。**

---

# 110. 开发完成后的验收场景

最终必须真人测试以下场景：

### 场景 A：正常聊天

```text
孩子说完整句
→ AI 正常回复
```

### 场景 B：儿童思考

```text
“我今天……”
停 2 秒
“去学校了。”
```

AI：

```text
不抢话
```

### 场景 C：环境噪音

```text
孩子说话
+
桌面碰撞
+
电视声
```

AI：

```text
不误回复
```

### 场景 D：孩子笑

```text
哈哈哈哈
```

AI：

```text
不立即生成长回复
```

### 场景 E：孩子讲故事

```text
“然后……”
停顿
“然后我们就……”
停顿
“跑到操场去了。”
```

AI：

```text
始终耐心等待
```

### 场景 F：AI 被打断

```text
AI：
“其实这个问题……”

孩子：
“不是！”
```

AI：

```text
立即停止
```

### 场景 G：孩子问问题

```text
“为什么天空是蓝色的？”
```

AI：

```text
正常回答
```

### 场景 H：孩子不需要 AI 回答

```text
孩子：
“然后我们就回家了。”
```

AI：

```text
可以保持安静
```

### 场景 I：网络断开

```text
聊天中
→ 网络断开
```

AI：

```text
不崩溃
→ 提示
→ 自动恢复
```

### 场景 J：切后台

```text
聊天
→ 锁屏/切后台
```

按照产品设计和 Android 当前前台服务规则处理，不能假定后台可以无限制启动或访问麦克风。

---

# 111. 结论

第一版真正应该做的不是：

> “做一个拥有语音功能的 AI。”

而是：

> **做一个 Conversation Engine，再给它接上 Android。**

核心：

```text
AudioRecord
     ↓
VAD
     ↓
Speech Classification
     ↓
ASR
     ↓
Turn Detector
     ↓
Response Decision
     ↓
LLM
     ↓
Safety
     ↓
TTS
     ↓
Barge-in
     ↓
重新监听
```

其中最值得投入时间的是：

```text
Turn Detector
+
Barge-in
+
低延迟 Audio Pipeline
```

模型供应商反而应该保持可替换。

这样以后无论你换：

```text
ASR A → ASR B
LLM A → LLM B
TTS A → TTS B
```

都不需要重写整个 App。

---

# 112. 推荐的第一条实际开发任务

不要让 Coding Agent 看到这份文档后直接“全部实现”。

第一条只给：

> **Phase 1：Android 项目初始化 + AudioRecord + Permission + ConversationState 基础框架。**

完成、编译、测试之后，再给 Phase 2。

这样 AI Coding Agent 出错时非常容易定位，而且不会出现“代码看起来全部完成，实际上 AudioRecord、状态机、WebSocket、TTS 全耦合在一个巨大文件里”的情况。