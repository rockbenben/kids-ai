# 代码审查报告（方案 §104）

对照 `docs/ANDROID-TECHNICAL-SPEC.md` §104 列出的 15 项逐条检查。
审查范围是 `app/src/main` 全部代码 + 构建配置 + 产出的 APK。

结论先说：**发现并修复了 3 个真实缺陷**，其中一个是核心状态机的并发 bug，
单线程单元测试永远抓不到，只在端到端跑的时候以约 50% 的概率暴露。

---

## 一、逐条检查结果

| # | 检查项 | 结论 | 依据 / 处理 |
| --- | --- | --- | --- |
| 1 | AudioRecord 是否泄漏 | ✅ 无泄漏 | 获取点 1 处，释放点 5 处，覆盖初始化失败、正常停止、读线程异常、`release()` 四条路径 |
| 2 | Coroutine 是否泄漏 | ⚠️ 已修 | 3 处订阅竞态已改为同步建立；`release()` 取消全部 Job 与 scope |
| 3 | WebSocket 是否正确关闭 | ✅ 正确 | `close()` 会取消重连 Job 与 socket；`OkHttpClient` 是进程级单例，不应随会话销毁 |
| 4 | TTS 是否正确停止 | ⚠️ 已修 | 停止路径覆盖完整；`interrupt()` 与 `stopInternal()` 的调用顺序原先不一致，已统一 |
| 5 | Barge-in 是否正确 | ✅ 正确 | `BargeInTest` 11 个用例逐条对应 §102 的十项要求 |
| 6 | VAD 是否误触发 | ✅ 正确 | 滞回分段 + AI 播放期间自动降灵敏度；`只有噪音没有识别文本时不会回复` 覆盖 |
| 7 | TurnDetector 是否抢话 | ✅ 正确 | `TurnDetectorSpecTest` 9 个用例逐条对应 §98 的必测清单 |
| 8 | Activity 重建是否影响聊天 | ✅ 不影响 | 引擎在 `AppContainer`（应用级 scope）；`ViewModel.onCleared()` 不停止会话 |
| 9 | Android 后台切换是否影响聊天 | ✅ 不影响 | `ConversationForegroundService` + `microphone` 类型；各版本限制见 README |
| 10 | 网络断开是否崩溃 | ✅ 不崩 | ASR 有重连策略与退避；LLM/TTS 失败均降级；集成测试覆盖 network failure |
| 11 | **API Key 是否进入 APK** | ✅ 干净 | 源码零命中；APK `classes.dex` 字符串扫描命中数 **0** |
| 12 | 是否存在硬编码 Provider | ✅ 无 | 业务代码里没有任何具体实现类的类型判断；`AppContainer` 全部按接口接线 |
| 13 | 是否存在 UI 直接控制底层音频 | ✅ 无 | `ui/` 与 `MainActivity` 里没有 `AudioRecord` / `AudioTrack` / `AudioFormat` |
| 14 | 是否存在不必要依赖 | ✅ 无 | 21 个依赖全部有明确用途，无 DI 框架、无 Room、无图片加载库 |
| 15 | **是否存在明显的线程安全问题** | ❌ **发现 3 处** | 见下节 |

---

## 二、发现并修复的缺陷

### 缺陷 1（严重）：状态机 `dispatch()` 丢失更新

**现象**：集成测试约 50% 概率失败，每次挂的用例都不一样，报「等待条件超时」。

**根因**：`ConversationEngineImpl.dispatch()` 是「读 → 算 → 写」，完全没有同步。

```kotlin
val previous = _state.value          // A 读到 ChildSpeaking
val next = reduce(previous, event)   // A 算出 WaitingForContinuation
_state.value = next                  // 与此同时 B 也读到 ChildSpeaking，
                                     // 算出 ChildSpeaking(partialText=...)，
                                     // B 后写 → A 的迁移被整个覆盖
```

事件来自**多个协程**（音频管道 / ASR 收集器 / TTS 收集器 / 等待心跳 / 命令方法），
它们会真的并发。

**症状**：偶发卡在 `ChildSpeaking`，turn 再也不结束，孩子说什么都没反应。
**所有单线程单元测试都是绿的** —— 这是最危险的地方。

**修复**：改用 `MutableStateFlow.update {}`（compare-and-set 循环，原子）。
并加了 `连续多轮都能稳定完成` 的压力回归测试把并发窗口放大。

**验证**：修复前连续 8 轮中 4 轮失败；修复后连续 8 轮全绿。

---

### 缺陷 2（中）：`TurnDetector` 被三个协程并发访问

**根因**：`DefaultTurnDetector` 内部有可变状态（文本、静音时长、自适应等待时长），
但被三个协程同时触碰：

```text
音频管道    → onSpeechStarted
ASR 收集器  → onPartialText / onFinalText
等待心跳    → onSilence / reset / currentText
```

典型场景：孩子中途插话时，音频管道正在 `onSpeechStarted()`，
而等待心跳可能正处在 `onSilence()` 里 —— 与缺陷 1 是同一类丢失更新。

**修复**：在引擎层加 `turnMutex`，把 12 个访问点全部串行化。

锁放在引擎而不是 TurnDetector 内部，是因为 `onSilence` 是挂起函数，
内部加锁要跨挂起点持锁；而这些调用本身都很短，串行化代价可忽略。

---

### 缺陷 3（中）：`ConversationMetricsRecorder` 非线程安全

**根因**：写入来自两个协程 —— 打断延迟由音频管道记录，
响应延迟与轮数由 TTS 收集器记录。字段是普通 `var`，
不仅会丢更新，`Long` 还可能读到**撕裂值**（高 32 位与低 32 位来自不同次写入）。

**修复**：全部读写方法加 `@Synchronized`。
补了两个并发测试：并发写入不丢样本、并发读写不出现撕裂值。

---

### 缺陷 4（中）：三处订阅竞态

**根因**：`scope.launch` 是异步的，而音频/事件流都是 `replay = 0` 的 `SharedFlow`。
订阅晚于第一份数据，那份数据就被直接丢掉。

| 位置 | 丢掉的后果 |
| --- | --- |
| `startPipeline()` | 而且**顺序也错了**：原来先 `audioRecorder.start()` 再订阅，录音开头几帧没人接。生产上的表现就是「**孩子刚开口的第一个字没了**」 |
| `startAsrCollectors()` | 丢掉第一份识别结果 = 孩子说的第一句被吞掉 |
| `startTtsCollector()` | 丢掉 `Started` 的后果最严重：状态机会**永远停在 `PreparingResponse`**，对话直接卡死 |

**修复**：三处改用 `CoroutineStart.UNDISPATCHED` ——
它会一直在当前线程跑到第一个挂起点，而 `SharedFlow` 的订阅正好发生在挂起之前，
所以方法返回时订阅一定已经建立。同时把 `startPipeline()` 挪到 `audioRecorder.start()` 之前。

---

### 缺陷 5（轻）：打断路径的调用顺序不一致

`interrupt()` 里是 `audioPlayer.stop()` → `ttsEngine.stop()`，
而 `stopInternal()` 里是反过来的（并且注释说明了为什么）。
虽然多调一次 `audioPlayer.stop()` 是幂等的，但顺序不一致会让后来读代码的人困惑。
已统一为 `ttsEngine` 优先。

---

## 三、审查中用到的诊断手法

这次能定位到缺陷 1，靠的是**让失败的测试自己说明问题**。

原来的失败信息只有一句「等待条件超时」，完全看不出卡在哪一层。
改进后 `EngineHarness.awaitState()` 会报出：

```text
状态应当变成 ConversationState.Speaking 未满足：
当前 ChildSpeaking(partialText=恐龙是什么？)；
历史 [Idle, Starting, Listening, ChildSpeaking]；
TTS=Idle；LLM 调用=0 次；VAD 帧=19；播放写入=0 块；turn=/；
分段：active=false speech=false silence=0ms；ASR：utterance=1 end=1 结果=1
```

正是 `分段：active=false`（说明 SpeechEnded 确实触发了）
与 `历史` 里没有 `WaitingForContinuation`（说明迁移丢了）这组矛盾，
把范围直接收敛到了 `dispatch()`。

**结论**：端到端测试的价值取决于失败时能给出多少信息。
只报「超时」的集成测试，还不如没有 —— 它只会让人习惯性重跑。

---

## 四、未验证的部分（诚实说明）

以下项目**需要真机**，本环境无法验证，属于已知的验证缺口：

| 项目 | 说明 |
| --- | --- |
| 前台服务在 Android 12/14/15 上的实际行为 | 权限弹窗、通知样式、后台启动限制的真实表现 |
| `AudioRecord` 与 `AudioTrack` 的真实资源占用 | 只能靠代码审查确认释放路径完整 |
| AEC（回声消除）的实际效果 | 方案 §36 依赖 `AcousticEchoCanceler`，真实效果需在设备上测 |
| 系统 TTS 的实际音色与延迟 | 各机型差异大 |
| 打断延迟的**真实**数值 | 单测里测的是「我们自己能控制的那一段」，真机上的端到端数值需实测 |

另外，**自建 Backend 尚未实现**，因此远端 ASR / LLM / TTS 三条链路
只验证了客户端侧的协议与降级行为，没有做过真实联调。

---

## 五、结论

- 方案 §104 的 15 项中，14 项通过，1 项（线程安全）发现 3 个缺陷并已修复；
- 另外顺带修复了 2 个同源缺陷（订阅竞态、调用顺序）；
- 修复后：**367 个单元测试全绿**，连续 8 轮 `--rerun-tasks` 无抖动，
  `assembleDebug` / `assembleDebugAndroidTest` / `lintDebug` 全部通过；
- 缺陷 1 与缺陷 2 属于同一类问题：**「纯函数状态机」不代表调用它的地方没有并发问题**。
  `ConversationReducer` 本身无状态、可单测，但 `dispatch` 这个外壳必须保证原子。
  这一点值得写进项目的长期约定。
