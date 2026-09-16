# Definition of Done 对照表（方案 §105）

方案 §105 给了一份「第一版只有同时满足以下条件才算完成」的清单。
这份文档把**每一条**映射到具体的验证方式 —— 有自动化证据的写测试名，
没有的如实标注，不糊弄。

<!-- BEGIN: dod-totals -->
总计 **1180 个 Android 单元测试 + 117 个后端测试**，全部通过。
其中 89 个是 **Compose 界面测试**（Robolectric，跑在 JVM 上，CI 可跑）。
<!-- END: dod-totals -->
后端另有 `npm run verify:asr`（真实 ASR 路径的端到端验证，不需要密钥）。

图例：
- ✅ **自动化覆盖** —— 有测试能跑出来，可回归
- 🟡 **部分覆盖** —— 逻辑层有测试，但端到端行为需要设备
- ⬜ **需要真机** —— 本环境无法验证，必须人工确认

---

## 基础

| 项 | 状态 | 证据 |
| --- | --- | --- |
| App 可以启动 | 🟡 | APK 在真实 Android 14 上**安装成功、权限可授予**（`tools/verify-on-emulator.sh`）。**进程启动验证不了**：模拟器在本环境渲染第一帧时 `Segmentation fault`（`-gpu` 的 swiftshader / off / guest 三种模式都试过），是沙箱图形栈的限制，不是 App 的问题。界面本身有 JVM 层的证据（见「界面」一节） |
| 权限流程正常 | 🟡 | `PermissionScreen` + `rememberMicrophonePermissionState`；`RECORD_AUDIO` 拒绝时服务拒绝启动（`ConversationForegroundService.hasRecordPermission`）；权限授予在真实 Android 14 上实测通过。**已经有权限时不再闪一下权限页**：`StartChatDestinationTest` 2 条（两个方向都测）+ `startChatDestination` |
| ⚠️ **已知缺口：启动失败是静默的**（有意没修，理由见右） | ⬜ | 四条失败路径都只是 `Logger` + `stopSelf()`/返回，用户侧看不到：① `ServiceConversationSessionLauncher.start()` 里 `startForegroundService` 抛（Android 12+ 后台限制）② 服务里没有 `RECORD_AUDIO` ③ `startForeground` 抛 ④ `engine.start()` 里麦克风打不开（这条**有**，走 `ConversationEvent.Error`）。①②③ 都是「不该发生」那一类，但一旦发生，用户会落在会话页上看到「准备开始」**永远不动** —— 比「点了没反应」更误导。<br>**为什么不现在修**：①②③ 要一个「服务 → 界面」的失败通道（`ConversationEngine` 上没有报告外部错误的 API），只做 `start()` 返回 `Boolean` 是**半个修** —— 服务内部那两条仍然静默，而「修了一半」比不修更糟（剩下的那处现在有「已修」的假象）。真机验证时如果观察到这一类，再一次性把四条都接上 |
| 可以开始聊天 | ✅ | `ConversationEngineIntegrationTest > 停止之后可以重新开始`、`ConversationViewModelTest > 开始聊天走前台服务而不是直接启动引擎` |
| 可以结束聊天 | ✅ | 同上；`ConversationForegroundService.onTaskRemoved` 划掉任务也停 |

## 音频

| 项 | 状态 | 证据 |
| --- | --- | --- |
| AudioRecord 正常 | 🟡 | 获取 1 处、释放 5 处，覆盖初始化失败 / 正常停止 / 读线程异常 / `release()` 四条路径（`AudioRecordRecorder`） |
| VAD 正常 | ✅ | `VadSegmenterTest` 12、`EnergyVadEngineTest` 9、`SileroVadModelTest` 10、`NoopVadEngineTest` 4 |
| 无明显内存泄漏 | 🟡 | `ConversationEngine.release()` 取消全部 Job 与 scope；`AudioTrackPlayer.release()` / `AudioRecordRecorder.release()` 幂等 |
| 无明显爆音 | ⬜ | 需要真实音频输出设备。Robolectric 给的是**假的图形/音频层**，它能验证「界面渲染成什么样」，验证不了「听起来怎么样」—— 听感只能在真机上确认。TTS 侧的淡入淡出在 `backend/test/providers.test.js > TTS：有淡入淡出` 覆盖 |

## ASR

| 项 | 状态 | 证据 |
| --- | --- | --- |
| partial transcript | ✅ | `RemoteAsrProviderTest`、`BargeInTest > 打断后孩子说的话能被正常识别`（⚠️ 这条原来记的是 `ConversationEngineIntegrationTest` —— 伪双工那一轮把它挪到了 `BargeInTest`，因为「打断之后还能正常识别」本来就属于那一组） |
| final transcript | ✅ | `RemoteAsrProviderTest`、`ConversationEngineIntegrationTest > 一轮结束后 ASR 会收到结束标记与音频` |
| 网络异常恢复 | ✅ | `OkHttpWebSocketClientTest > 服务端断开后会自动重连`（真跑 MockWebServer）、`ReconnectPolicyTest`、集成测试 `ASR 不可用时不崩溃且状态机继续工作` |
| **过期 socket 的回调不污染新连接** | ✅ | `OkHttpWebSocketClientTest > 重复 connect 时，旧连接的回调不会污染新连接` |
| 真实供应商接入（服务端） | ✅ | `backend/test/asr-openai.test.js` 17 个 + `npm run verify:asr`（起本地假转写接口，端到端跑通并解析上传的 WAV 头） |
| 静音不送转写 | ✅ | `asr-openai.test.js > 静音不送转写 —— 模型会对静音「编」出内容` |
| 采样率按客户端声明 | ✅ | `asr-openai.test.js > WAV 头用的是客户端声明的采样率`、`verify-asr.js > WAV 头里的采样率是客户端声明的 48000Hz` |
| 跨会话不串话 | ✅ | `asr-openai.test.js > partial 不会串到别的会话` |
| 异步识别的过期结果被丢弃 | ✅ | `asr-openai.test.js > 上一段话的中间结果回来晚了会被丢掉`、`session.test.js > 识别结果回来时孩子已经说了下一句` |
| **置信度的 `null` 语义：给不出 ≠ 很低** | ✅ | `AsrConfidenceSemanticsTest` 3 条（新会话开场是 `null` 不是 `0f` / 真实值如实显示 / 给不出时**原样**传 `null`）。⚠️ 2026-09-19 实测抓到：引擎在**新会话开始时**写的是 `asrConfidence = 0f`，于是面板上出现一个 `0.000` —— 而那个字段的 KDoc 明写着「显示成「-」而不是 0.000，免得一个编出来的数字被当成测量结果」。这是本项目**第四次**踩「0 与 null 撞车」。**变异验证过**：改回 `0f`、或写成 `result.confidence ?: 0f` → 分别变红 |

## Turn

| 项 | 状态 | 证据 |
| --- | --- | --- |
| 能等待儿童停顿 | ✅ | `TurnDetectorSpecTest`（§98 必测清单逐条）、`DefaultTurnDetectorTest` 26 个 |
| 不因咳嗽触发回复 | ✅ | `TurnDetectorSpecTest > 噪音没有识别文本时不应触发 END`、`ConversationEngineIntegrationTest > 只有噪音没有识别文本时不会回复` |
| 不因笑声触发回复 | ✅ | 同上（笑声与咳嗽走同一条路径：没有识别文本就不调用 LLM） |
| 不因短暂噪音触发回复 | ✅ | 同上 + `EnergyVadEngineTest` 的能量阈值校准 |
| **换气窗口与 VAD 滞回必须配套** | ✅ | `ConversationConfig` 的 init 校验（跨包约束要在装配期校验）。2026-09-18 之前是 300 对 700 —— 那一支**从来没生效过**，而它的单元测试照样绿 |
| **实时语音模式（全双工）能开起来** | ✅ | `RealtimeProtocolTest` 24 条 + `OkHttpRealtimeVoiceClientTest` 13 条 + `RealtimeConversationEngineTest` 20 条 + `RealtimeSectionTest` 13 条。设置页有开关、供应商、地址/模型/音色、密钥；`SwitchingConversationEngine` 按设置切换，**UI 一行没改** |
| 改了默认值之后，**生效的那一份**也变了 | ✅ | `SettingsRepositoryMappingTest > 空 store 读出来的必须等于 AppSettings 的默认值`。这条守的是一个真 bug：默认值写了两份（数据类 + 仓库的 `?:`），而生效的是仓库那份 —— 前面「等待 1800→800」的加速**一点没生效** |
| **对话要「像豆包一样快」**（用户明确要求） | ✅ | 回合等待 1800→800、post-roll 删掉、云端中途识别 1500→600。`TurnConfigTest > 基础等待对齐实时语音助手的量级`（那条断言 2026-09-18 **反过来了**，原来断言的是「比普通助手更耐心」）|
| **规范 §21 / §102 要求 6 的硬下限：< 700ms 的静音不结束 turn** | ✅ | `TurnTimingSpecTest` 3 条 —— **扫 `0..699` 每一个毫秒**（挑点的话把等待调小了不一定踩到），输入用**最容易被判成说完了**的那种（带句号的完整句）；另有一条反面断言「700ms 那一刻必须至少进入「可能结束」」（否则写成「永远不 END」也能过，而那样 TurnDetector 就彻底不工作了）；第三条把**刻意偏离的幅度**钉在 `baseSilenceTimeoutMs ∈ 700..1500`。**变异验证过**：调成 600 → 2 条变红。⚠️ 这条此前**没有任何东西守着**，而真机反馈一直往「更快」的方向推 |
| **回合不会在最终识别结果回来之前结束** | ✅ | `TurnReason.WAITING_FINAL_ASR` + `TurnConfig.waitingFinalAsrMaxMs`。不等的话云端那条路上 AI 会拿着半截 partial 回答 |
| 未完成句子不会抢话 | ✅ | `ConversationEngineIntegrationTest > 孩子中途停顿时不会抢话`、`RuleBasedSemanticCompletionDetectorTest` 18 个 |
| **回合等待从孩子最后一个字算起** | ✅ | `ConversationEngineIntegrationTest > 回合等待从孩子最后一个字算起，不是从 VAD 确认静音算起`。**变异验证过**：起点改回 `segmentEndedAtMs` → 这条变红 |
| 问句会被认成「问完了」—— 孩子问完就该给答案 | ✅ | `RuleBasedSemanticCompletionDetectorTest > 以疑问词结尾说明问完了`、`只在句首用的疑问词单独出现时算没说完`（「为什么」不能算问完，那是没说完）|

## LLM

| 项 | 状态 | 证据 |
| --- | --- | --- |
| 可以 silent | ✅ | `RemoteChatEngineTest`、`ConversationEngineIntegrationTest > AI 选择不回复时会直接回到监听` |
| 可以 backchannel | ✅ | `RemoteChatEngineTest > 短反馈会被解析成 Backchannel` |
| 可以 question | ✅ | `RemoteChatEngineTest > 追问会被解析成 Question` |
| 可以 response | ✅ | `RemoteChatEngineTest > 完整回答会被解析成 FullResponse` |
| **第一句不等整段写完就交出去**（流式，早启动 TTS 的地基） | ✅ | `RemoteChatEngineTest > 第一句是在 decide 返回之前交出去的`（用一个逐句吐、句间有间隔的假 provider —— `MockLlmProvider` 一次吐完，时间上分不出来）、`ConversationEngineIntegrationTest > 流式时第一句就开始合成，不等模型把整段写完` |
| **流式也要卡长度上限**（§99 要求 7） | ✅ | `RemoteChatEngineTest > 超过长度上限的句子不再交出去`。上限卡在**决策层**而不是引擎侧 —— 引擎不该知道「一句话最长多少字」 |
| **超时/失败时，已经说出去的部分不能当没说过** | ✅ | `RemoteChatEngineTest > 超时前已经说出去的句子不会被兜底话术盖过去`、`失败前已经说出去的句子不会被当成「没说话」`。回 `Silent` 的话孩子耳朵里响着那句话、对话历史里却是一片空白 |

## TTS

| 项 | 状态 | 证据 |
| --- | --- | --- |
| 正常播放 | ✅ | `DefaultTtsEngineTest > speak 会把音频写进播放器` |
| **一轮可以分多次交进来**（`speak` + 若干 `append` + `endSpeech`） | ✅ | `DefaultTtsEngineTest > 追加的句子会接着播，不会把第一句掐掉`（断言「追加**不**调 stop」与「两句共用一次 finish」）、`一轮里 Started 只发一次` |
| **一句失败不会把已经说出去的重来一遍** | ✅ | `DefaultTtsEngineTest > 某一句失败时，已经说出去的第一句不会重来一遍`。第一版按「整轮有没有出过声」记账 → 第二句起每句都被判成失败，这条用例把它抓出来了 |
| **「首块太慢 → 换一家」之后，引擎仍然知道自己正在说话** | ✅ | `DefaultTtsEngineTest > 首块太慢而换了一家时，仍然要发 Started —— 否则引擎不知道自己在说话` + `> 首块超时按「这一家」算，不是按这一句 —— 否则第二家会被直接判死`。**两个变异都被抓住**。⚠️ 2026-09-19 实测：那条路上**一个字节都还没送出去**就把「整轮出过声」置成了 true，于是换到下一家时 `Started` **永远不发** —— 而它负责三件事：① `dispatch(AiSpeechStarted)`（状态机进 `Speaking`，barge-in 与 §36 的 VAD 阈值都靠它）② `ttsFallbackIssue`（「已经改用本机语音」那条横幅）③ `ttsProviderUsed`。也就是说**孩子听得到声音，而引擎以为自己没在说话** —— 偏偏发生在「云端语音慢/挂了、要降级到本机」这条最需要那条横幅的路上。<br>⚠️ 修的时候两处必须**一起**改：只清标志位的话，超时仍按「这一句」算 → 第二家的第一块必然已过期 → 整句判失败 → **孩子一句都听不到**（比不换还糟）。 |
| **打断之后不能再冒出一句** | ✅ | `DefaultTtsEngineTest > stop 之后 append 会被丢掉`、`endSpeech 之后 append 会被丢掉` |
| **忘了 `endSpeech` 不会永远卡住** | ✅ | `DefaultTtsEngineTest > 没调 endSpeech 时不会永远卡住 —— 兜底超时会收尾`。漏那一步的表现是「AI 说完了却再也不理我」，排查方向指不到「少调了一个方法」 |
| 可以停止 | ✅ | `DefaultTtsEngineTest > stop 会立即停止播放并发出 Stopped 事件` |
| 可以打断 | ✅ | `BargeInTest` 19 个 |
| 播放结束后自动监听 | ✅ | `DefaultTtsEngineTest`、`ConversationEngineIntegrationTest > 正常一轮会走完整条状态链` |
| **自带密钥直连厂商**（用自己填的密钥走 `POST /v1/audio/speech`） | ✅ | `DirectOpenAiTtsProviderTest` 21 个 |
| **云端语音有两条路**（自建后端 / 客户端直连） | ✅ | `DefaultTtsEngineTest` 34 个（其中 5 个是本轮新增的）：自建后端优先 → 直连 → 本机；「只用云端」两条都放行 |
| **采样率对不上要重采样**（OpenAI 的 pcm 固定 24kHz，播放链路是 16kHz） | ✅ | `DirectOpenAiTtsProviderTest > 24kHz 的音频会被重采样成 16kHz —— 否则声音会变调`、`已经是 16kHz 的音频不做任何改动` |
| **音色只存裸名字**，模型前缀按当前模型补 | ✅ | `TtsProviderCatalogTest` 21 个（含「带模型前缀的那家，目录里的音色只存裸名字」）|
| 边收边发，不攒成一整段 | ✅ | `DirectOpenAiTtsProviderTest > 音频是边收边发的，不会攒成一整段` |
| 失败要抛出来（引擎据此降级），不是安静返回空流 | ✅ | `DirectOpenAiTtsProviderTest > HTTP 报错时抛出可恢复异常`、`响应成功但一个字节都没有时也算失败` |

## 声音分类（方案 §16 / §62）

真机反馈：「不是人声在发声，它依然直接就中断了」。
分类器接在**这一轮结束、决定要不要回复之前** —— 它解决的是
「孩子咳嗽一声，AI 认真地回一句『嗯，我在听呀』」。

| 项 | 状态 | 证据 |
| --- | --- | --- |
| 咳嗽不触发回复 | ✅ | `RuleBasedSpeechClassifierTest` 23 个 + `SpeechClassificationIntegrationTest > 咳嗽被识别成文字时也不会调用 LLM` |
| 笑声不触发回复 | ✅ | 同上。方案 §62 写死了：输入笑声 → `NOISE / BACKCHANNEL`，**不能直接调用 LLM** |
| 噪声（没有文本 + 短促）不触发回复 | ✅ | `RuleBasedSpeechClassifierTest`（时长阈值有边界用例，含「0 表示不知道、不是很短」）|
| **拿不准（`UNKNOWN`）放行** | ✅ | `SpeechClassifierRulesTest` + `SpeechClassificationIntegrationTest > 分类器说拿不准时，引擎照常调用 LLM`。白名单实现会让**孩子说话 AI 永远不回复** |
| 提到咳嗽的整句话**不能**被当成咳嗽 | ✅ | `RuleBasedSpeechClassifierTest > 提到咳嗽的整句话不能被当成咳嗽`（匹配归一化后的整串相等，不是 `contains`）|
| **分类结果真的改变了引擎行为**（那根线） | ✅ | `SpeechClassificationIntegrationTest` 7 个。**变异验证过**：去掉引擎里那个判断 → 3 条变红；判据改回白名单 → 4 条变红 |
| 分类结果在调试面板与诊断报告里可见 | ✅ | `SpeechClassificationIntegrationTest > 分类结果会出现在调试状态里`。「AI 没理我」的三种原因（SILENT / 被分类拦下 / 没走到决策）因此可分辨 |
| 规则版**分不出**大人和孩子、也认不出音乐与电视 | — | `ADULT_SPEECH` / `MUSIC` / `TV` 留在词汇表里给模型版用；`SpeechClass` 的注释写明了这一版真的会产生哪几个 |
| **打断那条路径没有接分类器** | — | 它要在孩子开口的**瞬间**做决定，而那时还没有 ASR 文本。目前靠 `aiSpeakingMinSpeechMs = 500` 缓解（见下面的 Barge-in 一节）|

## Barge-in

| 项 | 状态 | 证据 |
| --- | --- | --- |
| 儿童可以打断 AI | ✅ | `BargeInTest > AI 说话期间孩子插话会立即停止播放` |
| TTS 快速停止 | ✅ | `BargeInTest > 打断延迟会被记录且在预算内`（断言读配置里的预算，不写死数字）|
| **打断的判据是「孩子说了什么」，不是「说了多久」**（伪双工） | ✅ | `BargeInJudgeTest` 里 11 个 + `BargeInTest > AI 说话期间孩子只附和一声，AI 会把这一句说完`。从前是纯时长判据（连续人声够 500ms 就无条件 `stop()`），真机反馈「你必须得接收到明确的一个命令，或者说是一个话进来」。现在拆成两步：VAD 说孩子开口 → **先不停**，ASR 给出文本 → 按内容判。**变异验证过**：把 `BargeInJudge.judge` 改成恒返回 `INTERRUPT` → `AI 说话期间孩子只附和一声…` 变红；改成恒 `IGNORE` → 6 条变红（含原有的打断用例）|
| **「可能是回答」的词一律不忽略** | ✅ | `BargeInJudgeTest > 可能是回答的词一律不忽略`（逐个钉住「对 / 好 / 是 / 行 / 要 / 不 / 别 / 停」）。它们**同时是附和词和回答**：「要不要听恐龙的故事？」→「好」是回答。规则版分不出这两种语境，而分不出时按「判错的代价不对称」就该放行。⚠️ 这是这条判据里最容易被顺手加宽的地方，所以用一条用例把它钉住 |
| **被忽略的附和声不会污染下一轮** | ✅ | `BargeInTest > 被忽略的附和声不会留在文本里，也不会变成一轮`。忽略之后必须清 `TurnDetector` —— 不清的话那声「嗯」留在 `committedText` 里，下一轮孩子说的第一句话变成「嗯恐龙有多大」，而界面上看不出来（每个字都识别对了）|
| **识别服务挂掉时，AI 仍然能被打断**（兜底） | ✅ | `BargeInTest > 说了一大段却一个字都没识别出来时，AI 仍然会停下来`。伪双工的判据是「等 ASR 文本」，而识别挂掉时（本机模型没就绪、云端 401）永远不会有文本 —— 只按文本判断会让 AI **完全无法被打断**。兜底只用时长：≥ `ConversationConfig.bargeInUnknownSpeechMs`（1000ms）的人声却没识别出内容，就不再当成噪音 |
| **伪双工只作用在「AI 出声期间」** | ✅ | `BargeInTest > AI 没在说话时，一声「嗯」仍然是一次正常的识别结果`。AI 没在说话时「嗯」可能就是回答，那时忽略它才是错的 —— 所以那条线画在「AI 有没有在出声」上，而不是画在词表上 |
| **判据的档位关系有校验钉住** | ✅ | `ConversationConfigTest > 伪双工的兜底阈值必须大于打断门槛`。两个值住在两个包里（`vad` / `conversation`），调散之后的症状不是报错，而是**伪双工静默失效**（每段人声一开口就满足兜底，又回到「够长就掐断」，而所有测试还是绿的）|
| **AI 还没出声时，杂音不该取消这次回复** | ✅ | `BargeInTest > AI 还在合成、尚未出声时，短促响动不该把这次回复取消`。**变异验证过**：把 `aiSpeaking` 挪回「第一块音频到达时才置位」→ 这条变红 |
| **打断门槛足够高**（用户明确要求「阈值应该很高」） | ✅ | `VadSegmenterTest > AI 说话时，短促响动不再把 AI 打断`、`BargeInTest > AI 说话期间一段短促响动不该把它打断`（500ms 门槛，且帧数从配置算）|
| **「AI 占用中」不只是「正在出声」** | ✅ | 还包括 `Thinking` 与 `PreparingResponse` —— 合成阶段（云端可能几百毫秒到两秒）里门槛也必须是严格档。`BargeInTest > AI 还在合成、尚未出声时，短促响动不该把这次回复取消` |
| **`aiSpeaking` 只有一个来源：状态机** | ✅ | 由 `dispatch()` 在**更新状态的同一个原子块里**赋值（`aiHoldsFloor`）。原来有 6 处手工赋值 —— 任何一条新出口忘了复位，表现就是「孩子说短句它不理」。**变异验证过**：去掉那一行 → 3 条用例变红（含两条原有的 barge-in 用例）。⚠️ 第一版写成「订阅 `_state` 再赋值」，**变异验证抓不住**（窗口太小），所以改掉了 —— 测不到的东西不该留在代码里 |
| **AI 思考期间孩子又开口，他那句话会变成新的一轮** | ✅ | `ConversationEngineIntegrationTest > AI 思考期间孩子又开口 —— 他那句话会变成新的一轮`。从前 `Thinking` 被当成「脏数据」，后果是**两句话一起丢**：孩子那句识别出来了却进不了状态机，而 AI 照样说上一个问题的答案。**变异验证过**：把 `Thinking` 移出 `SpeechStarted` 分支 → 这条变红 |
| **思考期间的一声咳嗽不会把回答取消掉** | ✅ | `ConversationEngineIntegrationTest > AI 思考期间的一声咳嗽不会把回答取消掉`。守的是上一条的**代价**：门槛不提高到严格档的话，任何 100ms 的响动都会让孩子丢掉他刚要到的答案 |
| **取消不能被当成「正常返回了 Silent」** | ✅ | `decideResponse` 把 `CancellationException` 原样抛出。吞掉的话，一次被取消的调用会变成面板上一个**不存在的回合**（`turns decided` 涨了 1，而 `chatText` 是空的）|
| **思考阶段按「手动打断」也要真的停下** | ✅ | `ConversationReducerTest > 思考阶段被打断也要回到 Listening`、`ConversationEngineIntegrationTest > 思考期间手动打断，那份答案不会再说出来`。从前状态机在 `Thinking` 下忽略 `UserInterrupted`，于是那个调试按钮点了完全没反应。**变异验证过**：去掉 `Thinking` 分支 → 恰好这 2 条变红 |
| **麦克风的音源 / 回声消除 / 实际采样率要送到界面上** | ✅ | `AudioDiagnosticsVisibilityTest` **里** 2 个（**两个方向都测**：AEC 挂上 → true、没挂上 → false）、`AudioSourceNameTest` 2 个。**变异验证过**：去掉引擎里那段 `_debug.update` → 恰好这 2 条变红。起因是 `AudioRecorder.actualSampleRateHz` 的 KDoc 一直写着「日志与调试面板都读它」，而**调试面板从来没读过它** —— 于是「设备给了 48kHz」只存在于 logcat 里，而用户不会去翻 |
| **「什么都没配」时的文案必须说准**（说准「什么不可用、什么仍然可用」） | ✅ | `NothingConfiguredMessageTest` 4 条（含**反面断言**：不许再出现「语音识别和 AI 回复都不可用」）。**变异验证过**：把文案改回旧的那句 → 4 条里 3 条变红。它曾经**说反了** —— 原文说「语音识别…不可用」，而本机识别（默认那条路）不需要任何配置。行为侧由 `AsrRoutingTest > 默认选中的就是本机识别`、`选了本机时密钥无关紧要` 守着 |
| **麦克风意外中断后，重新开始必须真的重开** | ✅ | `AudioRecordRecorderFailureTest` 2 条（用 `ShadowAudioRecord.setSource` 注入一个「读就抛」的源来模拟被抢走）。原来是 `start()` 只看 `audioRecord != null` → 「停止 → 再开始」**直接返回、什么都没做**，而横幅写的正是「重新开始对话即可」；引擎还照样把状态推进到 `Listening`（界面显示「在听」而麦克风是死的）。⚠️ **同一改动的另一半没有测试**：故障时「立刻放掉 `AudioRecord`」在公开 API 上不可观测（`isRecording` 两种情况都是 false，shadow 也没暴露）—— 变异验证确认「去掉它这条用例照样绿」。那一半只能真机验，清单里有 **S** |
| **降级提示必须给出路，不能只给归因** | ✅ | `NoRecognitionAlarmTest > 文案要给出可排查的方向，而不是只说「没识别出来」`（断言里点名「设置 → 语音识别」）、`DegradationVisibilityTest > AI 调用失败时会说出来，而不是安静地不回复`（点名「设置 → AI 供应商」）。起因是真机反馈「本机的语音识别**不断提示**有错漏」—— 那条提示一直挂着、数字一直涨，却没说用户能做什么，而这个 App 恰好有一条现成的出路（换云端供应商） |
| **复制出去的诊断报告里不能有孩子说的话** | ✅ | `DiagnosticsPrivacyTest` 3 条（**用真实生产者填字段**，按 **4-gram** 逐片检查整份报告）+ `RuleBasedSpeechClassifierTest > 依据里不能带原文，只能给长度` + `BargeInJudgeTest > 依据里不能出现孩子说的话`。⚠️ 2026-09-19 **实测破过一次**：分类器的依据写着「文本是咳嗽拟声：「…」」，打断依据写着「「…」是填充/附和词」—— 孩子说的前 20 个字会跟着报告一起被复制出去。**变异验证过**：把原文嵌回这两处 → `DiagnosticsPrivacyTest` 变红。⚠️ 旧的 `DebugPanelTest` 那条只查**整句**原话，而理由里往往只截前 20 字 ⇒ **整句查法抓不到它**，所以判据必须是 4-gram |
| **报告仍然要给长度与判定**（反面） | ✅ | `DiagnosticsPrivacyTest > 报告仍然要说清长度与判定，否则排查就瞎了`。只测「报告里没有原文」的话，**把那些字段全删掉也能过** —— 那样等于什么都没报，而「什么都不报」和「报得干净」在断言上长得一样 |
| **没有生产者的事件会被门禁拦下** | ✅ | `tools/scan-unwired.py` 新增一类「有人处理、有人测，但 main 里没有任何地方发它」—— 它是最像活代码的一种（reducer 有分支、测试有用例，三关全过而分支永不执行）。实测抓到 `ConversationEvent.NoiseDetected`（方案 §9 登记、客户端有意不发，理由写在基线里）|
| 不丢失儿童语音 | ✅ | `BargeInTest > 打断后会重开 ASR 并带上 pre-roll`、`打断后孩子说的话能被正常识别` |

## Android

| 项 | 状态 | 证据 |
| --- | --- | --- |
| 前台服务正常 | 🟡 | `ConversationSessionLauncher` + `ConversationForegroundService`；`ConversationViewModelTest > 开始聊天走前台服务而不是直接启动引擎`。真机行为待验 |
| Android 12+ | 🟡 | 后台启动限制有 `try/catch` 兜底；`ContextCompat.startForegroundService` |
| Android 14+ | 🟡 | `foregroundServiceType="microphone"` + `FOREGROUND_SERVICE_MICROPHONE` + 启动前查 `RECORD_AUDIO`；**已在真实 Android 14 上验证 APK 可安装、权限可授予** |
| Android 15+ | ⬜ | `targetSdk = 37`（原来这里写着 36 —— 已过期）。**无设备可测**；而且它现在多了一个**发布阻断**：native 库 `libonnxruntime4j_jni.so` 不是 16 KB 对齐，见 [`RELEASE-READINESS.md`](RELEASE-READINESS.md) 的 ② |

## 配置与可排查性

这一组不是功能，而是**「出问题时用户能不能自己看出来」**。
它单独列出来是因为：这些地方一旦断掉，App 不会报错、不会崩，只是什么都不说 ——
而「什么都不说」正是最难查的形态。

| 项 | 状态 | 证据 |
| --- | --- | --- |
| 未配置后端时明确报「未配置」 | ✅ | `OkHttpWebSocketClientTest > 没有配置服务器地址时进入 NOT_CONFIGURED`、`RemoteAsrProviderTest > 未配置服务器地址会映射为 Failed，并给出可照做的提示` |
| 「未配置」不会退化成「正常空闲」 | ✅ | `RemoteAsrProviderTest > 未配置不会被当成 Idle` |
| **上游 / 第三方的报错原文不能到用户眼前，也不能进那份要贴出去的报告** | ✅ | 四个落点各一条守卫：`backend/test/llm-openai.test.js`（**打真的 provider + 替身 fetch**，返回一个带密钥回显的 401）、`RealtimeFailureTextTest` 4 条（穷举所有分支都不回显）、`RealtimeConversationEngineTest > 服务端报错会进入可恢复的错误状态，但不回显原文`、`ConversationReducerTest > 非 EngineException 的错误只留类名，不留异常原文`、`SwitchingConversationEngineTest`。**四个变异全部被抓住**。⚠️ 这个坑在**三层**各出现过一次：客户端直连 LLM（`DirectOpenAiLlmProvider` 早就写了注释「报错里可能带密钥回显」且只进日志 ✓）、**后端漏了**（`providers/llm.js` 把上游响应体的前 200 字符拼进 message，而它会**过线**到用户眼前）、客户端实时（把服务商原文直接当文案）。修法一律是**归类成中文 + 原文只进日志**。⚠️ 写这条守卫时踩了一下：**手搓一个守规矩的假 provider 是验不出来的** —— 那样测的是「session 拿到干净 error 会怎么做」，而缺陷在 provider 那一行 `throw` 上（实测：手搓替身时把 body 嵌回去**全绿**） |
| **服务端报错要能看出「是在说哪一层」** | ✅ | `MessageProtocolTest > 报错的 code 前缀决定它属于哪一层` / `> 认不出来的前缀算「不知道」，而不是猜一个`；`RemoteAsrProviderTest > 别的层的报错不能算成识别失败`；后端 `protocol.test.js > 每个 error code 的前缀都表示归属`（`ErrorCode` 是登记表，前缀是**协议的一部分**）。**变异验证过**：去掉 ASR 那层过滤、或让未知 code 猜一个归属 → 分别变红。⚠️ 2026-09-19 实测：三个 `Remote*Provider`（ASR / LLM / TTS）**共用同一条 WebSocket**，而 ASR 那个「照单全收」—— 后端发 `llm_unavailable`（用户把对话密钥填错了）会被显示成「孩子说的话识别不出来，可以在「设置 → 语音识别」里换一条路试试」，**归因和出路都指错方向**。现在按 `code` 前缀分流，**认不出来的一律不算自己的**（宁可不说，也不要猜 —— 一条指错方向的提示比没有提示更坏） |
| **丢音频要说出来，而且要在**丢的时候**就说** | ✅ | `AudioDropAlarmTest` 5 条（纯函数：阈值、数字、后果、出路、**毫秒换算跟着采集器的块长走**）+ `AudioDiagnosticsVisibilityTest > 丢块数一变，横幅就出现 —— 而不是等下一个无关事件`（**那条线**）+ 同类的反面「丢得少的时候不打扰用户」。⚠️ 2026-09-19 实测抓到一个真缺口：计数器**写进了** `_debug` 却没有刷新降级列表 —— 横幅要等到下一个无关事件（后端自述、麦克风故障、一轮结束）才顺带被推上去，而丢块恰恰发生在设备最吃力、可能一句完整对话都走不完的那段时间。**变异验证过**：去掉那行 `refreshDegradations()` → 变红 |
| **「20ms 一块」只有一份表述** | ✅ | `AudioDiagnosticsVisibilityTest > 调试面板上的块长来自采集器，不是来自某个配置里的另一个 20`。原来三处各写一遍（`ConversationConfig.audioChunkMs` 只被显示读、引擎的 `AUDIO_CHUNK_MS` 只被横幅读、`AudioRecordRecorder.DEFAULT_CHUNK_MS` 才真正生效），谁都不从谁那儿推 —— 块长一改，用户看到的「约 M 毫秒」就是假的。现在唯一来源是 `AudioRecorder.chunkDurationMs`（接口上的属性，**没有默认实现**）。**变异验证过**：把显示改回写死 20 → 变红 |
| 降级项会出现在调试状态里 | ✅ | `DegradationVisibilityTest` 16 个（含「说了话却没识别出内容」「TTS 不可用」「AI 调用失败」） |
| **「行为正确但一声不响」的降级都补上了提示** | ✅ | `NoRecognitionAlarmTest` 6 个 + `DegradationVisibilityTest`；判据是「这个降级发生时用户能不能从界面上知道原因」 |
| **降级清单在 README 里可查** | ✅ | README「对话页的横幅：什么时候会出、说什么」；`currentDegradations()` 里写了同步提醒 |
| 降级项在启动时才读，不是构造时快照 | ✅ | `DegradationVisibilityTest > 降级项是在引擎启动时才读的` |
| 降级文案说清「缺什么」和「怎么修」 | ✅ | `DegradationVisibilityTest > 降级文案要说清「缺什么」和「怎么修」` |
| 后端降级原因可见（启动日志 + `/health`） | ✅ | `backend/test/assembly.test.js` 17 个 |
| 构建期守卫：release 缺地址会警告 / 可强制失败 | ✅ | `app/build.gradle.kts` 的 `afterEvaluate` 守卫；实测 `-Pkidsai.requireServerUrl=true` 时 `BUILD FAILED` |
| 构建期守卫：release 缺签名会警告（unsigned 装不上） | ✅ | 同上；实测没配 keystore 时打出警告 |
| **native 库 16 KB 对齐**（上架硬性要求） | ✅ | 原为 onnxruntime 1.20.0，`libonnxruntime4j_jni.so` 的 ELF `p_align` 只有 **4096 B**；Google Play 自 2025-11-01 起要求 targetSdk ≥ 35 支持 16 KB 页 ⇒ 会被拒。**已升到 1.22.0** —— 逐版实测（下载 AAR 读 ELF 与二进制 manifest）后确认它是**唯一同时满足「16 KB 对齐」与「无 telemetry」**的版本，只大 0.6 MB。产物里六个 native 库现在全部 16384 B ✓。⚠️ 代价：1.22.0 的桌面原生库在 Windows 要新版 MSVC 运行时 ⇒ `SileroVadModelTest` 10 条在本机 skip（CI 上是硬要求，`nativeMustWorkOnCi` 守着）。详见 [`RELEASE-READINESS.md`](RELEASE-READINESS.md) |
| **包名不是占位符**（上架硬性要求） | ✅ | 原为 `com.example.kidsai`，已改成 **`io.github.rockbenben.kidsai`**。⚠️ **`com.example.*` 是 Google Play 明确拒绝的**（官方规则），而包名是 App 的**永久身份** —— 发布之后再改 = 换一个 App，老用户装不上更新、数据也带不过去，所以必须在第一次发布之前定。<br>`io.github.<用户名>` 是**官方认可**的倒写域名（GitHub Pages 就是 `<user>.github.io`），**全球唯一**、不需要自己买域名；末段保留 `kidsai` 与后端（`kids-ai-backend`）、通知渠道（`kids_ai_conversation`）、构建参数（`kidsai.serverUrl`）保持一致。<br>**改名牵动 262 个文件**（245 个 `.kt` 的 package 声明与 import、3 个源码目录、`tools/mutate.py` 的 8 条硬编码路径、验证脚本、`unwired-baseline.txt`、README 路径）。<br>⚠️ **最容易漏的是 `app/proguard-rules.pro`**：3 条 keep 规则写的是 `…kidsai.**`，不改的话 R8 会把 App 自己的类裁掉，而**只有 release 包在真机上才会暴露**（debug 包一切正常）。已用 `app/build/outputs/mapping/release/mapping.txt` 复核过 |
| **release 签名**（上架硬性要求） | ✅ | 已生成 `release.jks`（4096 位 RSA / 30 年）与 `keystore.properties`，两者都在 `.gitignore` 里（`git check-ignore` 验过）。AAB 与三个 APK 都已签名（`apksigner` / `jarsigner` 验证通过）。🔴 **`release.jks` 必须单独备份** —— 丢了就再也发不了更新 |
| **发版时模型缺失会直接失败** | ✅ | 原来缺模型只警告、不失败 ⇒ 可以构建并发布一个「本机识别永远不可用」的 APK，而本机识别是**默认路径**。已加 `-Pkidsai.requireDeviceModel=true`（与 `requireServerUrl` 同款）。**两个方向都自检过**：藏起模型 + 带开关 → `BUILD FAILED` ✓；模型在 + 带开关 → 成功 ✓ |
| ⚠️ **仓库不自足：端侧模型不在 git 里** | ⚠️ | `app/src/main/assets/vosk/vosk-model-small-cn-0.22.zip`（43.9 MB）被 `.gitignore` 挡住，`git ls-files` 里没有它。**这是有意的**（44MB 二进制不进 git），用 `./tools/fetch-vosk-model.sh` 取。⇒ `git clone` 出来的仓库**不是能发布的状态**；模型必须单独备份（项目历史上丢过一次，见 [`GIT-HISTORY-LOSS.md`](GIT-HISTORY-LOSS.md)） |
| **隐私政策**（儿童应用上架硬性要求） | ✅ | [`docs/PRIVACY.md`](PRIVACY.md)，内容全部从代码事实推导（不收集 / 默认离线 / 密钥本机加密 / 诊断信息不含用户内容）。⚠️ 发布前要填「联系我们」两处占位符，并发布到公开 URL |
| **ABI 拆分与 AAB 不冲突** | ✅ | 原来同时开会直接构建失败（`buildReleasePreBundle`：Multiple shrunk-resources files）。已改成按当前任务自动判断：`assembleRelease` 出三个拆分 APK、`bundleRelease` 出 AAB |
| 构建期守卫：release 注入 `ws://` 会警告（明文连不上） | ✅ | 同上；实测打出警告 |
| 连不上语音服务时界面上说得出原因 | ✅ | `ConversationEngineImpl` 的 `connectionIssue` 并进 `degradations`，对话页出横幅 |
| 后端自述的问题会传到界面上 | ✅ | `DegradationVisibilityTest` 里 3 个 + `ApiClientHealthTest` 7 个；后端侧契约见 `backend/test/health.test.js` 5 个 |
| 正式版拒绝明文地址、并说清两条出路 | ✅ | `ServerUrlValidationTest` 里 5 个（含 `isDebugBuild=false` 分支） |
| debug 变体放开了明文（局域网后端可连） | ✅ | `app/src/debug/AndroidManifest.xml`；实测合并后的 manifest 里 `usesCleartextTraffic="true"` |
| release 变体确实禁止明文 | ✅ | 实测合并后的 release manifest **没有** `usesCleartextTraffic`（= 系统默认 false） |

### 「后端自述」这一条值得单独说

后端默认跑的是 **mock ASR** —— 它从固定台词里取句子。孩子说什么，
屏幕上都会出现「爸爸今天给我买了一个奥特曼」。

用户在 App 里看到的是「识别完全不对」，而**真正的原因在后端**。
客户端不去问，这个信息就永远传不过来，用户只能得出
「这个 App 的语音识别是坏的」这个错误结论。

所以客户端在 WebSocket 连上时拉一次 `/health`，把后端的降级项
（以及 `asr == "mock"` 这个信号）并进对话页的横幅。

两侧的契约都有测试钉住：客户端解析见 `ApiClientHealthTest`，
字段名见 `backend/test/health.test.js`。**改字段名不会报错，
只会让客户端静默丢掉这些信息** —— 所以必须钉死。


### 明文流量这一条值得单独说

Android 从 API 28 起 `android:usesCleartextTraffic` **默认为 false**，
而自建后端的本地地址是 `ws://` —— 连接会被系统直接掐断。

```text
ws:// 被拦 → OkHttp onFailure → 只写日志、重试、最终 FAILED
          → 界面上一个字都不出现，也没有任何提示
```

**所有测试都是绿的**：`OkHttpWebSocketClientTest` 用 MockWebServer 跑在 localhost 上，
而 JVM 单元测试**不经过 Android 的网络策略**。
所以这条只有在真机上才暴露，而暴露出来的现象是「说什么都没反应」。

修法三处（缺一不可）：debug 放开明文 / release 禁止并配两道守卫 /
连接失败在界面上说出来。详见 `app/src/debug/AndroidManifest.xml` 的注释。


## 自带密钥（BYO-key，方式 ①）

客户端直连 AI 供应商的那条路。做完之后**不需要任何自建服务**。

| 项 | 状态 | 证据 |
| --- | --- | --- |
| 供应商目录（11 家 + 自建） | ✅ | `LlmProviderCatalogTest` 12 个 |
| 直连 LLM（OpenAI 兼容） | ✅ | `DirectOpenAiLlmProviderTest` 31 个（含 `response_format` 400 重试、不发 temperature） |
| 密钥加密存储，不进 DataStore | ✅ | `ApiKeyStoreTest` 9 个；`EncryptedApiKeyStore` 用 Keystore + AES256-GCM |
| 设置里不出现密钥字段（红线守卫） | ✅ | `AiProviderSelectionTest` / `AsrProviderSelectionTest` 各有一条断言 `AppSettings` 里没有 `apiKey`/`secret` 字段 |
| 配置校验（设置页与运行期共用一份） | ✅ | `AiProviderSelectionTest` 16 个 + `AsrProviderSelectionTest` 17 个 |
| 云端用 http 被拦下（密钥会明文上网） | ✅ | 同上；本地地址允许 http（Ollama / LM Studio 默认就是） |
| 两条路自动切换，改配置立刻生效 | ✅ | `SwitchingLlmProviderTest` 7 个 |
| **不发厂商会拒的参数**（`temperature` / `max_tokens`） | ✅ | `DirectOpenAiLlmProviderTest > 默认不发 temperature`、`不发 max_tokens —— OpenAI 的新模型会 400，推理模型还会被它截断`。原来发 `max_tokens: 200`，而目录里 OpenAI 的默认模型是 gpt-5 系 —— **选 OpenAI 必然失败** |
| 裸 PCM → WAV（逐字段核对） | ✅ | `WavWriterTest` 10 个（含「写出来再读回去」钉住与 `WavReader` 一致） |
| 直连语音识别（流式→批式 + 两道本地过滤） | ✅ | `DirectOpenAiAsrProviderTest` 21 个 |
| **只发厂商文档里写了的字段** | ✅ | `DirectOpenAiAsrProviderTest > 文档里没有 language 的那家就不发这个字段`、`AsrProviderCatalogTest > 只有文档里声明了 language 的那几家才发这个参数`。给没声明的接口发未声明字段，表现是**每次识别都失败**（与「麦克风坏了」长得一样）|
| 语音识别目录里的模型名是厂商**真的提供**的 | ✅ | `AsrProviderCatalogTest` 11 个（含「SiliconFlow 不列它根本不提供的模型」—— 原来列着它没有的 `whisper-large-v3`）|
| 直连语音合成（`/v1/audio/speech` + 重采样 + 流式） | ✅ | `DirectOpenAiTtsProviderTest` 21 个 |
| 语音合成供应商目录 | ✅ | `TtsProviderCatalogTest` 21 个（含「哪几家有语音合成」「为什么没有 Groq —— 它的模型只支持英语和阿拉伯语」）|
| 语音合成那一栏的密钥按**它自己那家**查 | ✅ | `SettingsViewModelTest` 5 个（其中 3 个是本轮新增的）。共用一个 `currentApiKey` 的话，语音那栏会显示「还没填」—— 而用户明明填过 |
| 语音合成状态行的分支矩阵 | ✅ | `TtsStatusResTest` 7 个 |
| 语音合成在设置页真的能选、能填、能换音色 | ✅ | `SettingsScreenTest` 53 个（含密钥栏三栏共用、写给它自己那一家）|
| 语音识别与对话共用密钥 | ✅ | `AsrProviderSelectionTest` 断言两边供应商 id 重合 |
| 语音合成也共用密钥（默认跟随对话供应商） | ✅ | `TtsProviderSelectionTest` 19 个（含「每个语音合成供应商的 id 都能在对话目录里找到 —— 否则『密钥共用』是假的」）|
| 设置界面真的能选、能填、能保存 | ✅ | `SettingsScreenTest`（含「密钥不回显」的断言） |
| **三栏各自都能填密钥**（对话 / 识别 / 合成） | ✅ | `SettingsScreenTest > 语音识别选了云端时，那一栏里有密钥输入框`、`语音合成那一栏里也有密钥输入框`。真机反馈：「语音识别和语音合成没有看到可以填 key 的地方」 |
| **密钥写给它自己那一家**，不是对话那一家 | ✅ | `SettingsScreenTest > 识别那一栏存的密钥写给它自己那一家`、`合成那一栏存的密钥也写给它自己那一家`。写错 id 的话用户会看到「保存成功」而那家永远用不了 |
| 本机识别不摆密钥输入框 | ✅ | `SettingsScreenTest > 语音识别选本机时不摆密钥输入框`（摆一个填不进去的框比不摆更糟）|
| 加密不可用时不退回明文 | ✅ | `EncryptedApiKeyStore` 退回「什么都不存」，见其注释 |
| **加密不可用这件事用户看得见** | ✅ | `KeyStorageStatusTest` 13 个（状态行分支矩阵）+ `SettingsScreenTest` 里 7 个界面用例；设置页红字说明原因与两条出路，保存按钮直接禁用 |
| **「存不下来」从存储传到设置页的那根线** | ✅ | `SettingsViewModelTest` 5 个。这一条单独存在是因为另外两组**都碰不到它**：把 `apiKeyStorageAvailable` 写成恒 `true`，13 + 7 个用例全部照过（已实测） |
| **云端语音悄悄降级成本机这件事看得见** | ✅ | `DegradationVisibilityTest` 16 个（其中 2 个是这一轮加的）+ `DefaultTtsEngineTest` 34 个（其中 5 个是这一轮加的）。`TtsPlaybackEvent.Started` 带上「谁在说」与「前面谁失败了」；**变异验证过**：去掉那次 `degradations` 刷新 → 1 条变红 |
| 调试面板显示**这一轮实际用的**是哪一家 | ✅ | `ConversationDebugState.ttsProviderUsed`。它与装配时的候选清单不同 —— 降级时两者不一致，而那个不一致就是「配了云端怎么还是机械音」的答案 |
| HTTP 状态码映射成**有排查方向**的错误类型 | ✅ | `DirectOpenAiTtsProviderTest` 21 个（其中 3 个是这一轮加的）：401/403 → `AuthFailed`、429 → `QuotaExceeded`、其余 → `TtsFailed`。不映射的话横幅只会说「合成失败」，而这三件的处理方式完全不同 |
| 降级原因里**不带密钥** | ✅ | `DefaultTtsEngineTest > 降级原因里不能带出密钥`。诊断报告是让用户**贴出来**的，而供应商返回的正文里可能回显密钥 |
| 上述「看得见」是**修出来的**，不是一开始就有的 | — | `EncryptedApiKeyStore.available` 的 KDoc 一开始就写着「设置页据此提示用户」，但那个属性**零消费者**：那台设备上用户看到的是「点了保存什么都没发生」，而状态行一直停在「还没填」 |

## 端侧语音识别（默认那条路）

装好即用，不需要填任何东西。**音频不出设备** —— 这是选它当默认的首要理由。

| 项 | 状态 | 证据 |
| --- | --- | --- |
| 模型打进 APK（zip 形式，省 22MB） | ✅ | `tools/fetch-vosk-model.sh`；`.gitignore` 排除 zip；CI 有缓存/获取步骤 |
| 解压到私有目录，**先临时再原子改名** | ✅ | `OnDeviceModelInstaller`；「目录存在」= 「解压完整」，没有中间态 |
| **解压完要去找模型在哪，不能假定它就在目标目录** | ✅ | `OnDeviceModelInstallTest` 6 个（用内存里的小 zip 真跑安装）；`OnDeviceModelAssetTest` 3 个（验真实 assets 那个包的结构） |
| 端侧失败必须是 `Failed` 而不是 `NotConfigured` | ✅ | `VoskAsrProviderTest`：只有 `Failed` 会触发对话页横幅 —— `NotConfigured` 等于「界面一声不响」 |
| 防 zip slip | ✅ | `OnDeviceModelInstallerTest` 里 8 个（含「指向目录本身的条目被拒掉」与「合法深层目录不被误拒」反向验证） |
| 解压可被取消，且不吞掉取消 | ✅ | `ensureActive()` 在阻塞循环里；`CancellationException` 原样抛出 |
| Vosk JSON 解析 | ✅ | `VoskResultParserTest` 15 个（纯函数） |
| 路由是纯函数，产品决策可测 | ✅ | `AsrRoutingTest` 11 个 |
| **选了本机就不偷偷换云端** | ✅ | `AsrRoutingTest` 专有一条：模型没就绪时是 `NONE`，不是 `CLOUD` |
| **路由按会话锁定，不在一句话中间改** | ✅ | `RoutingAsrProviderTest` 10 个，核心一条是「路由中途变了整句话仍发给原来那条」 |
| **降级提示说的是「本场为什么不行」，不是「现在会走哪条」** | ✅ | 同上：`activeRoute` 在会话期间不跟着路由漂 —— 否则模型装好那一刻提示会消失，而这一场仍然识别不出来 |
| 状态是稳定的一条流 | ✅ | 同上：换路由后**同一个订阅**能看到新状态（否则界面会显示旧那条，甚至弹出假的「连不上」） |
| 模型状态是三态（准备中/就绪/装不上） | ✅ | `SettingsScreenTest` 三条分别断言；`DeviceModelState` 有独立注释说明为什么不压成布尔 |
| 模型加载失败时不抛、状态说清楚 | ✅ | `VoskAsrProviderTest` 14 个 |
| **端侧 provider 的时序逻辑在 JVM 上可测** | ✅ | 原生调用收进 `VoskEngine` 这个窄接口，假实现驱动 —— 覆盖「最终结果必须被推出去」「中间结果不重复推」「复位」「一次 open 只准备一次」 |
| 装配容器能在 JVM 上构造 | ✅ | `AppContainerTest`（`init` 块曾因属性顺序抛 NPE，见下） |

### 两个「靠时序侥幸活着」的坑

**① `AppContainer` 的 `init` 块引用了声明在它后面的字段。**
Kotlin 按声明顺序初始化属性，于是那个协程读到一个还没赋值的字段：

```text
NullPointerException: Cannot invoke
  "OnDeviceModelInstaller.ensureInstalled(...)" because "<parameter1>" is null
```

真机上协程被调度得比属性初始化慢，**碰巧**看不到问题；到了 Robolectric
里线程调度一变就必现。修法不是加空判断，而是**把 `init` 挪到类的最后**
（现在只有一个 `init` 块，且在末尾）。

**② `VoskAsrProvider` 的音频路径曾经每 20ms 起一个协程，靠一把锁串起来。**
`launch` 的顺序不等于拿到锁的顺序，于是 `endUtterance` 可能排在最后几块
音频之前 —— 而 `finalResult()` 会冲掉解码器状态，之后喂进去的音频就丢了。
表现是**每句话的最后一个字经常没有，且时有时无**。

现在所有原生调用都在调用方线程上同步执行（音频管道是单一协程，
`audioFlow()` 顺序收集），顺序天然正确，锁也去掉了。
识别器改成在 `open()` 建一次、每句 `reset()` —— 建识别器要几百毫秒，
放在 `beginUtterance()` 里会堵住音频管道，**每句话开头的第一个字都会丢**。

### ⚠️ 仍未验证

**真机上的完整链路**。模拟器在本环境起不来（渲染第一帧 segfault，
swiftshader / off / guest 三种 GPU 模式都试过），所以：

```text
已验  —— 每一个组件的逻辑、协议、边界（用例数见本文开头的「总计」）
未验  —— 真机上「填了密钥 → 说话 → 出文字 → AI 回复 → 听到声音」整条链路
未验  —— 端侧识别本身：Vosk 原生库加载、识别准确率、VERY_LONG 的实际效果
```

也就是说：**没有任何一条真实密钥被用这个 App 跑通过，端侧识别也没在真机上出过字**。
首次真机测试时请留意对话页顶部的横幅 —— 它会把「缺什么、怎么修」写出来。

**对着这份清单做真机验收：[`REAL-DEVICE-CHECKLIST.md`](REAL-DEVICE-CHECKLIST.md)。**
方案 §110 列了十个场景但**没写怎么判断它过了**；那份清单补的是判据 ——
每个场景做什么 / 该看到什么 / 失败了看哪几个数，以及**哪些现象是已知缺口、
别当成 bug 报**（§32 长期摘要未实现、打断那条路径没有接分类器…）。

### 刻意偏离规范的地方（不是漏做，是选了别的做法）

**这类东西必须单独列出来** —— 否则读的人分不清「有意偏离」和「忘了实现」，
而两者要采取的行动完全相反。

| 规范怎么说 | 实际怎么做 | 为什么 |
| --- | --- | --- |
| §21：`< 700ms` 不处理 / `700~1500ms` POSSIBLE_END / `> 1500ms` **才**进一步判断（§98 要求 5 把它写成「儿童默认等待 1800ms 左右」） | 前两档 ✅；第三档**提前到 `baseSilenceTimeoutMs`** | 真机反馈「不要总是等着，就等个 n 秒之后才弄」。⚠️ **规范的硬下限（< 700ms 不要结束 turn）仍然守着** —— 被提前的只有「允许结束」那一档。`TurnTimingSpecTest` 扫了 `0..699` **每一个毫秒**，并要求 `baseSilenceTimeoutMs` 落在 `700..1500`；**变异验证过**：把它调成 600 → 2 条变红 |
| §98 要求 3：综合五项信号，其中一项是 **ASR 置信度** | 前四项 ✅，**置信度那条规则刻意没接** | ⚠️ 不是「漏做」，是**刻意推迟**：数据早就备好了（`AsrResult.confidence` 已改成可空，三条路各自给真实值或 `null`），但**规则本身**接上意味着「置信度低就不算说完」—— 而那条线画在哪里必须用**真实音频**调，尤其孩子的语音置信度分布和成人不一样。**靠猜一个阈值比暂时不接更危险。** 理由与「接的时候要注意什么」详见 `TurnDetector` 的 KDoc「第 5 项」 |
| §63：打断要在 **300ms** 内 | 门槛提到 **500ms**、预算 1200ms | 真机反馈驱动。300ms 只在「一检测到人声就停」时成立，而那正是「一直被打断」的原因。**这是对 §63 的刻意推翻**，取舍写在 `VadConfig.aiSpeakingMinSpeechMs` 的注释里 |
| §34 / §35 / §102 要求 2·4·10：AI 说话时检测到孩子语音 → **立即停止播放**、**立即进入 CHILD_SPEAKING**、目标 **< 300ms** | 改成**先听清内容再停**（伪双工，2026-09-18） | 「立即」的前提是「检测到语音 = 孩子在插话」，而那个前提不成立：拖长的咳嗽、电视里的人声、孩子附和的「嗯——」都会满足 500ms 门槛。现在 VAD 说孩子开口 → **先不停** → ASR 给出文本 → 按内容判（`BargeInJudge`）。代价是打断延迟从 ~520ms 变成 ~600~1000ms，**这是刻意的**：用户明确要「先说你的话」，只有明确的一句话才该打断。⚠️ 兜底仍在（说满 1000ms 却一个字都没识别出来 → 照样停），否则识别挂掉时 AI 会变得完全无法被打断 |
| §24：「不确定」时调用轻量模型 / 后端小模型 | **不调**，靠自适应多等一会儿 | 那一支是**最常见**的一支，而它落在关键路径上 —— 每轮多一次模型往返与「要像跟豆包说话一样快」直接冲突。见 `AppContainer` 里 `turnDetector` 那一段 |
| §62：输入笑声 → 预期 `NOISE / BACKCHANNEL` | 选 **`NOISE`**（完全没反应） | 规范写的是「或」，两种都合规。选 `NOISE` 是因为分类器分不出「孩子在跟我笑」还是「孩子在看电视笑」—— 而 §27 明确不鼓励 AI 抢话。要做 `BACKCHANNEL` 那一档的话，先得解决「对谁笑」 |
| §32：最近 10~20 轮 **+ 长期摘要** | 前半句 ✅，**长期摘要未做** | 前半句才是「不要无限发送历史」那条硬约束。长期摘要要引入**对话落盘**，那是隐私取舍，不是工程取舍 |

⚠️ 最后一条尤其要说清：`ConversationContext.sessionSummary` 字段在、
`PromptBuilder` 里「之前聊过：」那段会渲染它、调试面板会显示 `summary=yes/none` ——
**三处脚手架凑在一起，读起来像已经做了**，而**没有任何地方生成摘要**。

### ⚠️ §57 那张性能表怎么读 —— 读错了会得出「实现严重违规」的结论

规范 §57 列了五个数字，其中**两个不是端到端延迟**：

| §57 写的 | 怎么读 | 实际 |
| --- | --- | --- |
| `VAD latency < 100ms` | **单帧推理耗时** | 几毫秒。⚠️ 端到端的「开口 → VAD 判定」是 `VadConfig.minSpeechMs`（确认窗口），它本来就 ≥100ms —— 那是 §21 要求的确认，不是延迟超标 |
| `Turn detection < 300ms` | **判定本身的计算耗时** | 纯规则，远小于 1ms。⚠️ 从「孩子停下」到「回合结束」是 `baseSilenceTimeoutMs` —— **而规范 §21 自己要求「< 700ms 的静音不要结束 turn」**，两条只能这样读，否则互相矛盾 |
| `ASR partial < 500ms` | 端到端 | 由 ASR 供应商决定；调试面板的 `asr latency` 是唯一观测点 |
| `LLM response 尽量 < 1.5s` | 端到端 | 调试面板的 `llm latency` / `llm 首句`。⚠️ `ChatConfig.timeoutMs` 是**兜底**不是目标（差一个数量级） |
| `TTS first audio 尽量 < 700ms` | 端到端 | 调试面板的 `first audio`。⚠️ `TtsConfig.firstAudioTimeoutMs` 同样是**兜底**，超时不是失败而是「换一条路」（切本机）|

**这张表值得单独写下来**，是因为 2026-09-19 加的 `TurnTimingSpecTest` 把 §21 的
700ms 下限**变成了硬约束** —— 之后任何人再按 §57 的「300ms」去调回合等待，
都会被那条用例拦住。**拦住之后必须有个地方解释「为什么 300ms 不能按字面读」**，
否则下一个人只会觉得那个测试不讲道理。

出问题时在调试面板底部点**「复制诊断信息」**，把整段贴出来即可 ——
里面有版本号、各层 provider、丢块数、VAD 帧数、轮次判定与降级横幅原文
（**不含孩子说的原话**）。

`org.vosk.Model` / `Recognizer` 是 JNI 包装，构造它们会加载原生库，
在 JVM 上必然失败 —— 所以这一层的测试只能覆盖**模型加载不了时的降级路径**
（那恰恰是最容易写错的一段：一个没判空的 `recognizer` 就会在用户第一次
说话时抛 NPE，而那时他只会看到「这个 App 的语音识别是坏的」）。

## 界面（Compose UI 测试，跑在 JVM 上）

**这一节的存在理由是一类特定的 bug：控件声明了但没渲染。**

实测踩过：设置页声明了 `onServerUrlChange` / `onTtsEngineModeChange` 两个参数、
导入了 `OutlinedTextField` 与 `RadioButton`、四个字符串资源也都在 ——
**唯独没有渲染控件**。用户因此在 App 里根本找不到填后端地址的地方。

它能穿过所有既有防线：编译器不报未使用的函数参数、单元测试碰不到 Compose、
`UnusedResources` 当时只是 warning、人工评审看起来「全都实现了」。

所以界面测试**必须分两层断言**，缺一不可：

```text
1. 可见性 —— 文案/选项在不在
2. 可交互 —— 真的能往里打字、点了回调有没有反应
```

只用第 1 层是不够的：原来那版把「服务器地址」这个**标题**渲染出来了，
只断言文案的话测试照样通过。

| 项 | 状态 | 证据 |
| --- | --- | --- |
| 自建后端地址输入框真的存在且能输入保存 | ✅ | `SettingsScreenTest > 自建后端地址输入框真的存在，而且能输入并保存`。⚠️ 原来这里写的是「服务器地址」—— 界面文案已经改成「自建后端地址」（`settings_server_url` 的注释里写着为什么：后者会和「AI 供应商的接口地址」混起来） |
| 非法地址被拦、留空合法、可撤销 | ✅ | `SettingsScreenTest` 里 3 个 |
| TTS 引擎选项渲染出来且能选中（含无障碍选中态） | ✅ | `SettingsScreenTest > TTS 引擎的每个选项都会渲染出来，而且能选中`、`当前选中的 TTS 引擎会被标成已选中` |
| 新增控件没把原有设置项挤掉 | ✅ | `SettingsScreenTest > 儿童相关的设置项没有被新控件挤掉` |
| 降级横幅在界面上真的显示出来 | ✅ | `ConversationScreenTest > 未配置后端时会显示横幅，并且写明原因` |
| 降级横幅不依赖调试面板开关 | ✅ | `ConversationScreenTest > 降级横幅不依赖调试面板开关` |
| 对话记录会把孩子和 AI 说的话显示出来 | ✅ | `ConversationScreenTest > 孩子说的话会显示在记录里`、`AI 的回复也会显示在记录里` |

### 这组测试本身被验证过「能失败」

一个不会失败的测试等于没有测试。做过一次变异测试：把 `OutlinedTextField`
整块从设置页移除（**保留 import**，精确复现原始 bug 的形态），结果：

```text
SettingsScreenTest > 服务器地址输入框真的存在，而且能输入并保存 FAILED
SettingsScreenTest > 已经存过地址时输入框里显示的是它 FAILED
SettingsScreenTest > 地址少了 ws 前缀时给出可照做的提示，并且不让保存 FAILED
SettingsScreenTest > 留空是合法的选择 —— 不该被标成错误 FAILED
SettingsScreenTest > 改到一半可以撤销 FAILED

SettingsScreenTest > 服务器地址一栏会渲染出来            ← 仍然通过
```

最后一行正是「只断言文案不够」的证明：标题文字还在，所以只看文案的测试抓不到。



---

## 方案 §110 的十个场景

**这里刻意不再写「必须真人对着麦克风测」。** 那张表以前把十个场景全标成
「需要真机」，而其中 A~I 其实是**决策层行为** —— 在 JVM 集成测试里跑得起来。

「需要真机」这个标注是有代价的：它让**已经覆盖的东西看起来没覆盖**，
于是没人会去跑，也没人会在改坏时发现。**过度保守和过度乐观一样是错的。**

所以现在每个场景都点名一个测试（`Spec110ScenarioTest`，用例名带场景编号，
可以直接 `./gradlew :app:testDebugUnitTest --tests "*Spec110ScenarioTest*"` 跑），
并写明「哪一部分这里验了、哪一部分只有真机能验」：

| 场景 | 内容 | 测试 | 只有真机能验的部分 |
| --- | --- | --- | --- |
| A | 孩子说完整句 | ✅ `场景A 孩子说完整句会得到回复，并显示在对话记录里` | 麦克风是不是真的收到了 |
| B | 「我今天……」停 2 秒「去学校了。」 | ✅ `场景B 孩子中途停顿，AI 不会抢话` + `场景B 补上后半句后…` | 真实的「2 秒」手感 |
| C | 说话 + 碰桌子 + 电视声 | ✅ `场景C 有声音但没有识别文本时不会回复` | 真实碰撞声会不会被 VAD 判成人声 |
| D | 「哈哈哈哈」 | ✅ `场景D 笑声会被 VAD 判成人声，但仍然不该触发长回复` | ASR 会不会把笑声幻觉成文字 |
| E | 「然后……」停顿「然后我们就……」停顿「跑到操场去了。」 | ✅ `场景E 连续两次停顿…` | 真实孩子那种拖得很长的节奏 |
| F | AI 说话时孩子说一段话 | ✅ `场景F AI 说话时孩子插话，AI 立即停止` | 「立即」到底是几十毫秒（预算见 `interruptBudgetMs`） |
| G | 「为什么天空是蓝色的？」 | ✅ `场景G 孩子问为什么时 AI 会给出回答` | 回答得对不对、好不好懂 |
| H | 「然后我们就回家了。」 | ✅ `场景H AI 决定不回复时会安静地继续听` | 真实模型在什么情况下选择沉默 |
| I | 聊天中断网 | ✅ `场景I ASR 掉线时对话不崩溃…` + `OkHttpWebSocketClientTest`（真跑 MockWebServer） | 真实断网后的重连时序 |
| J | 锁屏 / 切后台 | 🟡 `场景J 会话的启停只能走前台服务`（只验了「不绕过服务」） | **真正只能靠真机的一条**：锁屏后系统会不会杀麦克风、通知栏长什么样、Android 12/14/15 各自的后台限制 |

### 这一节写下来立刻抓到一个真 bug

`场景B` 与 `场景E` 第一版**没通过** —— 而失败信息指向的是一处真实缺陷：

```text
AI 必须同时看到前后两半句，实际：「最近的对话：小朋友：去学校了。…」
```

`DefaultTurnDetector.onFinalText` 是**赋值**不是追加。一个 turn 跨多个 VAD 分段时
（孩子说一半、停一下、再接着说），前一段的识别结果被后一段覆盖掉，
turn 结束时只剩最后半句。

后果比「抢话」更严重：**AI 拿着半句话回答**，表现是「答非所问」，
而两端日志都看不出问题（每一段识别都是对的）。单段语音时完全正常，
所以只有「孩子中途停顿过」这条路会踩到 —— 而那恰恰是这个产品最核心的场景。

讽刺的是，同一个类的 `onSpeechStarted()` 注释里写着「刻意不清空 text：
一句话中间重新开口属于同一个 turn」—— **意图和实现是矛盾的**。

修复方式：拆成 `committedText`（本 turn 已定稿的段落）+ `currentSegmentText`
（当前段的 partial），`currentText` 返回两者拼接。英文分段之间补空格，中文不补。
单元测试见 `DefaultTurnDetectorTest` 的「跨分段的文本累积」一组。

### 真正必须真人测的部分

工具代替不了的是**听感与设备行为**，不是判断逻辑：

```text
麦克风真的收到声音吗        AudioRecord 在真机上的实际表现
回声消除有效吗              AEC 的效果（模拟器给不了）
TTS 好不好听                音色、语速、断句
打断延迟的真实数值           预算要用真实音频量（已从 300ms 提到 700ms，理由见该字段注释）
锁屏 / 切后台                Android 12/14/15 各自的后台限制
```

`tools/verify-on-device.sh` 会在跑完自动化部分后把这份清单打印出来。

### 要观察的三个数字

调试面板里能看到，后端 `GET /metrics` 能聚合：

```text
barge-in latency    目标见 ConversationConfig.interruptBudgetMs
                    （§63 写 300ms，被真机反馈推翻过两次；数字**不抄在这里**）
speech → response   目标 < 2000ms（方案 §57）
false turn end      越低越好
```

⚠️ 这一行原来写的是「目标 < 700ms」，而预算早就是 1200 了 ——
**同一个数字出现在两处时，手抄的那一处一定会死。** 修法是删掉数字、指过去。

⚠️ 后端的 `withinBudgetRate` **不假设预算**：预算由客户端上报里的
`bargeInBudgetMs` 给，没有就不判并记进 `budgetUnknown`
（它原来写死 `|| 300`，会把正常的打断记成超预算 —— 看板上一个**假告警**）。

### 听感上最该确认的一件事

> **孩子停顿的时候，AI 有没有忍住不抢话。**

这一条不成立，前面所有的工作都是白搭 —— 而这恰恰是方案 §109 说的、
这个产品唯一真正的竞争力。

## 文档里的数字不能靠人记

README 里那张「测试清单」曾经是手写的，于是它飘了：

```text
写着      合计 367 个用例
实际      697 个（后来 707 个）
还漏掉    25 个测试类
```

不是笔误，是这类清单的必然命运 —— 每加一个测试类都要记得回来改，
而没人会记得。**它比没有这张表更糟**：一张看起来权威的错表，
会让人对**其他**文档也失去信任。

现在的分工：

| 内容 | 来源 |
| --- | --- |
| 用例数 | `tools/test-inventory.py` 从 `app/build/test-results/` 读，不可能飘 |
| 合计 | 同上 |
| 覆盖说明 | 人工维护（新类自动取它自己 KDoc 的第一句） |
| 表格的行 | 从测试报告生成 —— **新类不可能再被漏掉** |

CI 里有一步 `python3 tools/test-inventory.py --check`：
加了测试却忘了重跑脚本，CI 直接失败。

同一类问题在这个项目里已经出现过多次（见 `docs/ANDROID-TECHNICAL-SPEC.md`
与 README 里「声明了但没接线」那一节）—— **凡是靠人记住的，都会过期。**
