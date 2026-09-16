package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.ai.ChatOutcome
import io.github.rockbenben.kidsai.ai.ChatMessage
import io.github.rockbenben.kidsai.ai.Role
import io.github.rockbenben.kidsai.ai.ConversationMemory
import io.github.rockbenben.kidsai.ai.ResponseDecision
import io.github.rockbenben.kidsai.ai.ResponseDecisionEngine
import io.github.rockbenben.kidsai.ai.RuleBasedSafetyFilter
import io.github.rockbenben.kidsai.ai.SafetyFilter
import io.github.rockbenben.kidsai.ai.SafetyVerdict
import io.github.rockbenben.kidsai.data.settings.AppSettingsProvider
import io.github.rockbenben.kidsai.data.settings.DefaultAppSettingsProvider
import io.github.rockbenben.kidsai.ai.text
import io.github.rockbenben.kidsai.asr.AsrEngine
import io.github.rockbenben.kidsai.asr.AsrResult
import io.github.rockbenben.kidsai.classifier.RuleBasedSpeechClassifier
import io.github.rockbenben.kidsai.classifier.SpeechClassifier
import io.github.rockbenben.kidsai.asr.AsrState
import io.github.rockbenben.kidsai.audio.AudioBuffer
import io.github.rockbenben.kidsai.audio.AudioFocusManager
import io.github.rockbenben.kidsai.audio.AudioFormat
import io.github.rockbenben.kidsai.audio.AudioLevel
import io.github.rockbenben.kidsai.audio.AudioMode
import io.github.rockbenben.kidsai.audio.AudioPlayer
import io.github.rockbenben.kidsai.audio.AudioRecorder
import io.github.rockbenben.kidsai.audio.PcmFrameSlicer
import io.github.rockbenben.kidsai.turn.TurnConfig
import io.github.rockbenben.kidsai.turn.TurnDecision
import io.github.rockbenben.kidsai.turn.TurnDetector
import io.github.rockbenben.kidsai.turn.TurnEvaluation
import io.github.rockbenben.kidsai.tts.TtsEngine
import io.github.rockbenben.kidsai.tts.TtsPlaybackEvent
import io.github.rockbenben.kidsai.tts.TtsState
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import io.github.rockbenben.kidsai.util.Logger
import io.github.rockbenben.kidsai.util.toUserMessage
import io.github.rockbenben.kidsai.util.Time
import io.github.rockbenben.kidsai.vad.VadConfig
import io.github.rockbenben.kidsai.vad.VadEngine
import io.github.rockbenben.kidsai.vad.VadEvent
import io.github.rockbenben.kidsai.vad.VadResult
import io.github.rockbenben.kidsai.vad.VadSegmenter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [ConversationEngine] 的实现。
 *
 * 已完成阶段：
 * - Phase 1：`AudioRecord → PCM → 20ms chunk → Flow`，状态机 `Idle → Starting → Listening`；
 * - Phase 2：`chunk → 切帧(512) → VAD → 滞回分段 → SpeechStarted / PossibleSpeechEnd`；
 * - Phase 3：`说话时 → pre-roll + 音频帧 → ASR → partial / final transcript`；
 * - Phase 4：`静音期间 → TurnDetector → WAIT / POSSIBLE_END / END`；
 * - Phase 5：`turn 结束 → ResponseDecisionEngine → 要不要回复、回复什么`；
 * - Phase 6：`决策文本 → TtsEngine → 流式 PCM → AudioPlayer`，支持孩子随时插话。
 *
 * 完整链路：
 * ```text
 * Listening → ChildSpeaking → WaitingForContinuation → Thinking
 *           → PreparingResponse → Speaking → Listening
 * ```
 * 这条链路里有两个「反直觉但正确」的地方，都是本项目的核心：
 * 1. **静音 ≠ 一句话结束**（方案 §2.1）—— 只有 TurnDetector 说 END 才算完；
 * 2. **不是每句话都该回**（方案 §27）—— 决策为 SILENT 时直接回到监听。
 */
class ConversationEngineImpl(
    private val audioRecorder: AudioRecorder,
    private val audioPlayer: AudioPlayer,
    private val audioFocusManager: AudioFocusManager,
    private val vadEngine: VadEngine,
    private val asrEngine: AsrEngine,
    private val turnDetector: TurnDetector,
    private val chatEngine: ResponseDecisionEngine,
    private val ttsEngine: TtsEngine,
    private val memory: ConversationMemory,
    private val metricsReporter: SessionMetricsReporter = NoopSessionMetricsReporter,
    private val settingsProvider: AppSettingsProvider = DefaultAppSettingsProvider,
    /**
     * 装配阶段就已经知道的降级项（比如「没配后端」「Silero 退到能量型」）。
     *
     * 由 AppContainer 在装配时收集 —— 那些信息只在装配时拿得到，
     * 引擎自己推不出来。
     */
    private val degradationProvider: () -> List<String> = { emptyList() },

    /**
     * **运行期**才拿得到的降级项（后端自述的问题）。
     *
     * 和 [degradationProvider] 分开是因为它的来源不同：那些是装配时
     * 静态就知道的，而这些要等 WebSocket 连上、问过后端才知道。
     *
     * 最典型的一条是「后端正在用 mock 语音识别」—— 那时屏幕上的文字
     * 是**固定台词**，不是孩子说的话。客户端不去问后端，这个信息就永远
     * 传不过来，用户只能得出「这个 App 的语音识别是坏的」这个错误结论。
     */
    private val backendIssues: Flow<List<String>> = emptyFlow(),

    /** 装配时就知道有没有远端 TTS。 */
    private val providersIncludeRemoteTts: Boolean = true,

    /**
     * 声音分类（方案 §16）。
     *
     * 决定「这一段到底是不是在跟 AI 说话」—— 咳嗽、碰撞、电视声不该让 AI 开口。
     * 默认是规则版（方案 §16 明确说第一版不用模型）。
     *
     * 做成构造参数是为了测试能注入一个受控的实现：
     * 「分类器说不是说话 → 引擎真的没调 LLM」这条链子必须能被钉住，
     * 而靠规则版去构造一段真实咳嗽音频是做不到的。
     */
    private val speechClassifier: SpeechClassifier = RuleBasedSpeechClassifier(),

    /**
     * 内容安全过滤（方案 §53）。
     *
     * ## 为什么引擎也需要它
     *
     * 原本这道过滤只挂在 [ResponseDecisionEngine] 上 —— 那是「LLM 与 TTS 之间」
     * 这个位置。但流式把这条边界**挪进了回调里**：句子是一句一句直接进 TTS 的，
     * 等整段生成完再判，判出来的时候孩子已经听完了。
     *
     * 所以逐句这一层必须在**交出去的那一刻**做，也就是这里。
     *
     * 规则版是**无状态**的，所以默认值和 `RemoteChatEngine` 里那个实例
     * 重复也不影响结果；`AppContainer` 传的是同一个实例，只是少建一个对象。
     */
    private val safetyFilter: SafetyFilter = RuleBasedSafetyFilter(),

    private val config: ConversationConfig = ConversationConfig(),
    private val vadConfig: VadConfig = config.vad,
    private val turnConfig: TurnConfig = config.turn,
) : ConversationEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow<ConversationState>(ConversationState.Idle)

    private val _debug = MutableStateFlow(
        ConversationDebugState(
            audioFormat = describeFormat(audioRecorder.format),
            // ⚠️ 从**采集器**读，不是从配置读 —— 见 AudioRecorder.chunkDurationMs：
            // 配置里那个 20 只影响这一行显示，改了它并不会改真实的块长。
            chunkMs = audioRecorder.chunkDurationMs,
            vadProvider = vadEngine.name,
            asrProvider = asrEngine.name,
            chatProvider = chatEngine.name,
            ttsProvider = ttsEngine.name,
            ttsState = ttsEngine.state.value.label(),
            degradations = degradationProvider(),
        ),
    )

    /**
     * Pre-roll（方案 §89）：本地始终保留最近 [ConversationConfig.preRollMs] 的音频。
     * 判定「开始说话」时，这段会**先于**正式音频被送进 ASR，避免截掉第一个字。
     */
    private val preRollBuffer: AudioBuffer =
        AudioBuffer.forDuration(audioRecorder.format, config.preRollMs)

    /** 把 20ms 的采集块切成 VAD 需要的固定帧长（512 采样 / 32ms）。 */
    private val frameSlicer: PcmFrameSlicer = PcmFrameSlicer(vadConfig.frameBytes)

    /** 把帧级概率变成「一段人声开始 / 结束」的滞回判定。 */
    private val segmenter: VadSegmenter = VadSegmenter(vadConfig)

    /** 保证 start / stop 不会并发交叉执行。 */
    private val commandMutex = Mutex()

    /**
     * 保护 [turnDetector] 的访问（方案 §104 第 15 项）。
     *
     * TurnDetector 会被**三个协程**同时碰到：
     * ```text
     * 音频管道    → onSpeechStarted
     * ASR 收集器  → onPartialText / onFinalText
     * 等待心跳    → onSilence / reset / currentText
     * ```
     * 它内部是有状态的（文本、静音时长、自适应等待时长），不加锁就会像
     * `dispatch()` 那样丢失更新 —— 而且同样只在端到端跑的时候才暴露。
     *
     * 锁放在引擎这一层而不是 TurnDetector 内部：`onSilence` 是挂起函数，
     * 内部加锁要跨挂起点持锁；而这些调用本身都很短，串行化的代价可以忽略。
     */
    private val turnMutex = Mutex()

    private var pipelineJob: Job? = null
    private var levelJob: Job? = null

    /**
     * 回合等待的心跳任务（[startWaitingTicker] / [stopWaitingTicker]）。
     *
     * 它每 100ms 问一次 `TurnDetector`「这一轮说完了没有」，判定幂等所以可以放心轮询。
     *
     * ⚠️ 它的 KDoc 原来写的是「等待中的 **post-roll** 任务（方案 §90）」，
     * 而 post-roll **已经删掉了**（见 `ConversationConfig` 里那一段）。
     * 那段注释还孤零零地挂在一个无关字段上面 —— 改名/改用途时没跟着改，
     * 读的人会去找一个不存在的 post-roll 调度。
     */
    private var waitingJob: Job? = null
    private var asrResultsJob: Job? = null
    private var asrStateJob: Job? = null
    private var ttsEventsJob: Job? = null

    /**
     * 「连不上语音服务」的具体原因，null 表示连得上。
     *
     * 由 ASR 状态订阅维护，并并进 [currentDegradations]。
     * 存在的理由：连接失败原来是**完全静默**的（只写日志），
     * 用户看到的现象是「孩子说话，屏幕上一个字都不出现」，
     * 而真正的原因（后端没起来 / 明文连接被系统拦掉）他不可能猜得到。
     */
    @Volatile
    private var connectionIssue: String? = null

    /** 后端自述的问题，由 [backendIssues] 维护。 */
    @Volatile
    private var backendIssueList: List<String> = emptyList()

    private var backendIssuesJob: Job? = null

    /**
     * 麦克风**意外中断**的原因；正常时为 null。
     *
     * 存在的理由：`AudioRecord.read()` 在会话中途失败时，原来的处理只是跳出读循环 ——
     * 之后再也不产出音频，VAD 一直报静音，状态机停在 Listening，
     * 而**整个 App 没有一处会知道**。用户看到的就是「孩子说什么都没反应」。
     */
    @Volatile
    private var micFailure: String? = null

    private var micFailureJob: Job? = null

    /**
     * 上一轮 AI 调用失败的原因；正常时为 null。
     *
     * ## 为什么要单独一个字段
     *
     * 「AI 不说话」有两种完全不同的原因，而它们在界面上长得一样：
     * ```text
     * Silent    我们**决定**保持沉默（孩子自言自语、不需要插话）—— 正常
     * Failed    调用**失败**了（密钥不对 / 额度用完 / 网络）      —— 异常
     * ```
     * 原来两者合并成同一个分支，只写一行日志。于是**用户填错 API Key** 之后：
     * 孩子说话 → AI 永远不回复 → 而他唯一的线索是一个默认关闭的调试面板。
     * 而这是 BYO-key 的 App 里最可能发生的用户错误。
     */
    @Volatile
    private var llmIssue: String? = null

    /** 这一轮 LLM 往返耗时。见 [ConversationDebugState.chatLatencyMs] 的说明。 */
    @Volatile
    private var chatLatencyMs: Long = 0L

    /**
     * 这一轮第一句回复多久到位。
     *
     * ⚠️ `-1` 表示**这一轮没走流式**，不是 0 —— 见
     * [ConversationDebugState.chatFirstSentenceMs] 的说明。
     */
    @Volatile
    private var chatFirstSentenceMs: Long = NO_FIRST_SENTENCE

    /**
     * 「云端语音用不了，已经改用本机语音」的原因。null 表示没发生降级。
     *
     * ## 为什么必须有这个字段
     *
     * 在这之前，云端语音失败是**完全不可见**的：
     * ```text
     * 用户填了语音合成的密钥（抄错了一位）
     *   → 直连那家 401
     *   → DefaultTtsEngine 悄悄切到本机系统 TTS（方案 §67 的降级是对的）
     *   → 孩子听到机械音，用户以为自己在用云端的声音
     * ```
     * 这是这个项目最忌讳的那一类：**行为是对的，但一声不响**。
     * 和 [llmIssue] 完全同形，连触发条件都同源 —— 都是 BYO-key 下
     * 「用户抄错密钥」这个最可能发生的错误。
     *
     * 由 `TtsPlaybackEvent.Started.fallbackReason` 写入（见那个字段的说明：
     * 只记**失败**，不记「本来就不可用」，否则每个没配云端的人都会看到它）。
     */
    @Volatile
    private var ttsFallbackIssue: String? = null

    /**
     * 最近一次送出去的上下文摘要（[ConversationContext.summaryForDebug]）。
     *
     * 由 [decideResponse] 在组装上下文时写下，[ConversationDebugState.chatContext] 读它。
     *
     * 为什么不直接在 `_debug.update` 里算：上下文是在 [decideResponse] 里
     * 建好就交给 `chatEngine` 的，`update` 那里已经拿不到了。
     * 这和 [llmIssue] 是同一种形态 —— 「算出来的东西要经过一个字段才到得了界面」，
     * 而那一步漏掉的话，界面上就永远看不到（见 README 里那条陷阱）。
     */
    @Volatile
    private var contextSummaryForDebug: String = ""

    // -----------------------------------------------------------------------
    // 帧级遥测（**节流写入**，见 flushFrameTelemetry）
    //
    // 这几个字段存在的唯一理由是：音频路径上每 32ms 就要更新一次调试状态，
    // 而那个状态一变，整个对话页就会重组 —— 消费端跟不上就丢音频。
    // 所以这里先累加到本地计数器，再由 flushFrameTelemetry 按节流写出去。
    // -----------------------------------------------------------------------

    /** 本次会话处理过的 VAD 帧总数。面板上那个数字必须是**真实**的。 */
    private var vadFramesTotal: Long = 0L

    /** 本次会话送给 ASR 的音频字节总数（含 pre-roll）。理由同上。 */
    private var sentAudioBytesTotal: Long = 0L

    private var lastTelemetryFlushAtMs: Long = 0L
    private var lastTelemetrySpeech: Boolean = false
    private var lastTelemetrySegmentActive: Boolean = false

    /** 本轮 TTS 开始的时刻，用于统计首块音频延迟（方案 §57：目标 < 700ms）。 */
    @Volatile
    private var ttsSpeakStartedAtMs: Long = 0L

    /**
     * 最后一个**真正是人声**的帧的时刻。
     *
     * 两个地方要用它，而且必须是同一个值：
     * ```text
     * speech → response 指标（方案 §58）  孩子最后一个字 → AI 第一个可听见的声音
     * 回合等待的起点                      用户设的「孩子说完之后等多久」从这一刻算起
     * ```
     *
     * 为什么不用 [segmentEndedAtMs]：那是 VAD **确认**静音结束的时刻，
     * 已经包含了 `VadConfig.minSilenceMs` 那一整段滞回窗口 —— 用它当起点，
     * 用户设的等待时长会被凭空放大那么多，指标也会多出那么多。
     *
     * ⚠️ 这里原来写死了「700ms」，而 `minSilenceMs` 早就改成 400 了。
     * **数字一律不写在这里，去看 `VadConfig`。** 凡是手抄进注释的数字都会腐烂。
     *
     * ⚠️ **写这个字段的条件里必须有 `result.speech`。**
     * 原来只判断 `segmenter.isSpeaking` —— 而分段器在**尾部滞回静音**
     * 那一段期间 `isSpeaking` 仍然是 true，于是这个时刻会被一直推后到
     * 「滞回结束」，正好把上面那段注释想排除的那一段又加回来了。
     * 也就是说：**注释写对了，代码把它推翻了**（2026-09-18 发现）。
     *
     * 后果是两个数字同时失真，都是「看起来更好」的方向：
     * ```text
     * speech → response 少报约一个滞回窗口
     * 回合等待           多等约一个滞回窗口（真机反馈：「感觉每次问你都要等」）
     * ```
     */
    @Volatile
    private var lastSpeechFrameAtMs: Long = 0L

    /**
     * 「孩子真正停下来」的时刻 —— **回合等待从这一刻算起**。
     *
     * 由 `VadEvent.SpeechEnded` 设成 [lastSpeechFrameAtMs]（最后一个真正是人声的帧）。
     * 不用 [segmentEndedAtMs]，因为那已经晚了整整一个 `VadConfig.minSilenceMs` ——
     * 拿它当起点的话，用户在设置里填的「孩子说完之后等多久」会被凭空放大那么多，
     * 真机反馈正是「感觉每次问你都要等」。
     */
    @Volatile
    private var silenceStartedAtMs: Long = 0L

    /** 会话质量指标（方案 §58 / §59 / §102）。 */
    private val metrics = ConversationMetricsRecorder(config.interruptBudgetMs)

    /**
     * 本次会话的对话记录。**只在内存里**，会话结束清空。
     *
     * 上限 [MAX_TRANSCRIPT_MESSAGES]：一场长对话不该让内存无限涨，
     * 而且屏幕上也不可能展示几百条。
     */
    private val _transcript = MutableStateFlow<List<ChatMessage>>(emptyList())

    /** 本次会话开始的时刻，用于统计会话时长。 */
    @Volatile
    private var sessionStartedAtMs: Long = 0L

    /** 当前这一段语音的开始时刻，用于算 ASR 往返延迟。 */
    @Volatile
    private var utteranceStartMs: Long = 0L

    /**
     * 本轮 ASR 给出的最后一个置信度。
     *
     * `null` 有含义：**这家不返回置信度**（OpenAI 兼容的转写接口就是这样）。
     * 分类器靠它区分「明确很低」和「不知道」，所以这里不能填一个编出来的数。
     */
    @Volatile
    private var lastAsrConfidence: Float? = null

    /**
     * 本轮里**最长的那一段人声**有多久（VAD 的 `SpeechEnded` 给的）。
     *
     * 取最长而不是累加：一个 turn 可能跨好几段（孩子说一半、停一下、再接着说），
     * 而累加会被重复事件放大。这里只需要回答一个问题 ——
     * **「有没有持续说过话」**，还是只是「砰」了一下。
     */
    @Volatile
    private var longestSpeechSegmentMs: Long = 0L

    // -----------------------------------------------------------------------
    // 伪双工（2026-09-18）—— 见 [BargeInJudge]
    //
    // 原来的打断是一个**纯时长判据**：AI 说话期间，连续人声够 500ms
    // （`VadConfig.aiSpeakingMinSpeechMs`）就无条件 `ttsEngine.stop()`。
    //
    // 现在拆成两步：
    // ```text
    // VAD 说「孩子开口了」  →  开始听（beginUtterance + pre-roll），但**先别停**
    // ASR 给出文本          →  [BargeInJudge] 判：有内容就停，是填充词就让 AI 说完
    // ```
    // 中间那段「先别停」就是 [bargeInDeferred]。
    // -----------------------------------------------------------------------

    /**
     * 「AI 还在出声，而孩子已经开口了」——**判定还没做**。
     *
     * ## 它为什么必须是原子的
     *
     * 置位在**音频管道协程**里（`VadEvent.SpeechStarted`），
     * 清除在**两个地方**：ASR 收集器协程（拿到文本 → 内容判定）
     * 与同一条音频管道协程（`SpeechEnded` 兜底）。
     *
     * 这两条协程是**真的并发**的 —— ASR 的 final 完全可能和
     * `SpeechEnded` 几乎同时到。所以「读一下、再决定、再写」
     * 那种写法会**停两次**（`ttsEngine.stop()` 调两遍、指标记两次、
     * `recordInterruptedTurn()` 把 `false_turn_end_rate` 抬高）。
     * 判据是 `compareAndSet`：谁先把 true 改成 false，谁负责这一段的收尾。
     *
     * ⚠️ 这类 bug 的症状是「偶发多算一次打断」，单线程单测全绿。
     */
    private val bargeInDeferred = AtomicBoolean(false)

    /**
     * 这一次待定打断里，**孩子真正开口**的时刻。
     *
     * 用来算打断延迟 —— 口径见 [ConversationConfig.interruptBudgetMs]。
     */
    @Volatile
    private var bargeInChildStartedAtMs: Long = 0L

    /** 见 [BargeInJudge]。纯函数，没有状态。 */
    private val bargeInJudge = BargeInJudge()

    /**
     * 上一段「被忽略的插话」还需要在**下一次开口之前**再清一次文本。
     *
     * ## 为什么忽略那一刻清一次还不够
     *
     * 那一段的**最终识别结果可能还没回来** —— `endUtterance()` 刚调用过，
     * 云端要一次网络往返。而它回来时会照常走 `onFinalText`，
     * 把「嗯」写进 `TurnDetector` 的 `committedText`。
     *
     * 于是下一轮孩子说的第一句话变成「嗯恐龙有多大」——
     * 而界面上看不出来（每个字都识别对了），prompt 里也看不出来。
     * 只清一次的话，这个窗口**只在云端识别那条路上**存在，
     * 本机识别（同步返回）永远碰不到 —— 又是一个「测试全绿、真机偶尔出错」的形状。
     *
     * ## 为什么放在「下一次 SpeechStarted」
     *
     * 因为那是唯一能确定「这一段的识别结果已经不会再来了」的时刻：
     * `beginUtterance` 是在 `SpeechStarted` 里调的，所以**任何**识别结果
     * 都必然发生在某一次 `SpeechStarted` 之后。在这一次清，
     * 既能丢掉晚回来的那一份，又不会碰到新一段的任何东西。
     *
     * ⚠️ 只在音频管道那一条协程里读写（`processVadFrame`），所以不需要原子。
     */
    private var ignoredSegmentNeedsCleanup = false

    /**
     * 清掉待定打断。
     *
     * ⚠️ **刻意不放进 [resetTurnScopedState]**：那个函数在**每一轮结束时**
     * 被调用，而一轮结束的时刻（`onTurnEnded` 收尾）恰好落在
     * `PreparingResponse` —— 那时 TTS 可能已经在合成，孩子完全可能
     * 正在插话。把它塞进去的话，一次**正在进行的**待定打断会被
     * 那一轮自己的收尾悄悄清掉：AI 继续说、孩子的话一个字都不留，
     * 而两条路径（内容判定 / 时长兜底）都不会再触发。
     */
    private fun clearBargeInState() {
        bargeInDeferred.set(false)
        ignoredSegmentNeedsCleanup = false
    }

    /**
     * 清掉**跟着一个 turn 走**的那几个字段。
     *
     * 抽成一个函数是因为它们必须在同一批地方被清掉：会话开始、每一轮结束
     * （三条出口）、以及停止。散着写的话，将来加第四个字段时一定会漏掉某一处 ——
     * 而漏掉的后果是**上一轮的值泄漏到下一轮**：
     * 上一轮孩子说了三秒，这一轮一声咳嗽也会被当成「持续说过话」，
     * 于是咳嗽又触发了一次回复。这类 bug 不报错，只是行为偶尔不对。
     */
    private fun resetTurnScopedState() {
        utteranceStartMs = 0L
        lastAsrConfidence = null
        longestSpeechSegmentMs = 0L
    }

    /**
     * VAD 报告「这一段人声结束」的时刻。
     *
     * TurnDetector 需要的是**自最后一次说话以来的总静音时长**，
     * 而状态机里的 `WaitingForContinuation.elapsedMs` 是从进入该状态才开始计数的，
     * 已经丢掉了 VAD 滞回阶段累积的那一整段。所以这里单独记一个时间点。
     */
    @Volatile
    private var segmentEndedAtMs: Long = 0L

    override fun observeState(): StateFlow<ConversationState> = _state.asStateFlow()

    override fun observeDebugState(): StateFlow<ConversationDebugState> = _debug.asStateFlow()

    override fun observeTranscript(): StateFlow<List<ChatMessage>> = _transcript.asStateFlow()

    /**
     * 上一个命令（start / stop）。
     *
     * ## 为什么命令必须排队
     *
     * `start()` / `stop()` 都是**非挂起**的：它们只把活儿丢给协程就返回。
     * 而 [startInternal] 开头有一个守卫（只在 `Idle` / `Error` 时放行），
     * 于是**紧挨着的 `stop()` → `start()` 会把 start 丢掉**：
     *
     * ```text
     * stop()   排队协程 A（还没跑）
     * start()  排队协程 B —— 而 A、B 谁先拿到 commandMutex 由线程调度决定
     *   A 先跑：state 变成 Idle → B 放行 ✓
     *   B 先跑：state 还是 Listening → B 被守卫丢掉 ✗
     *           用户点了「开始」，而什么都没发生
     * ```
     *
     * 反过来的 `start()` → `stop()` 更糟：stop 先跑完、start 后跑起来 ——
     * **用户点了「结束」，麦克风却还在录**。对一个「绝不在后台偷偷开麦克风」
     * 的产品来说，这一条是不能接受的。
     *
     * 所以每个命令**等上一个做完**再开始，顺序严格等于调用顺序。
     * （这个竞态是写「新会话不带着上一场告警」那条测试时撞出来的：
     *  stop() 之后立刻 start()，而 start 被静默丢掉了。）
     */
    @Volatile
    private var commandJob: Job? = null

    override fun start() = enqueueCommand { startInternal() }

    override fun stop() = enqueueCommand { stopInternal() }

    private fun enqueueCommand(command: suspend () -> Unit) {
        val previous = commandJob
        commandJob = scope.launch {
            // 只等「顺序」，不管成败：上一个命令失败或被打断都不该卡住这一个。
            previous?.join()
            command()
        }
    }

    override fun interrupt() {
        // 打断是最苛刻的路径（方案 §63：< 300ms）。
        // 先**同步**静音，绝不等待协程调度；状态推进再异步做。
        //
        // 顺序与 stopInternal 保持一致：先 ttsEngine 再 audioPlayer。
        // TTS 内部也会调 audioPlayer.stop()，多调一次是幂等的；
        // 反过来写的话，TTS 那条路径就成了漏网的第二次调用。
        ttsEngine.stop()
        audioPlayer.stop()
        // AI 还在思考时，要连那次请求一起取消 —— 否则它照样会把答案算完，
        // 而 `UserInterrupted` 已经让状态离开 `Thinking`，答案会被丢掉：
        // token 花了，孩子什么也没听到。
        //
        // 正在说话时 `waitingJob` 已经是 null，这里是空操作。
        stopWaitingTicker()
        scope.launch { dispatch(ConversationEvent.UserInterrupted) }
    }

    override fun release() {
        scope.cancel()
        stopWaitingTicker()
        if (vadEngine is AutoCloseable) {
            try {
                vadEngine.close()
            } catch (t: Throwable) {
                Logger.w(TAG, t) { "关闭 VAD 失败" }
            }
        }
        try {
            ttsEngine.release()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "关闭 TTS 失败" }
        }
        audioRecorder.release()
        audioPlayer.release()
        audioFocusManager.abandonFocus()
        _state.value = ConversationState.Idle
        // 这一处不走 [dispatch]，所以档位要自己同步 —— 否则引擎释放之后
        // 门槛会停在严格档，下一次启动时孩子说短句它不理。
        segmenter.aiSpeaking = aiHoldsFloor(ConversationState.Idle)
        _debug.update { it.copy(inputLevelPercent = 0, droppedChunks = 0L) }
        Logger.i(TAG) { "engine released" }
    }

    /**
     * 所有事件统一入口。
     *
     * ASR / TurnDetector / ChatEngine / TtsEngine 都通过这里上报，
     * 状态迁移一律由 [ConversationReducer] 决定，避免出现「多处各自改状态」的混乱。
     */
    suspend fun dispatch(event: ConversationEvent) {
        // ⚠️ 这里必须用 `update {}` 而不是「读 → 算 → 写」。
        //
        // 事件来自多个协程：音频管道、ASR 收集器、TTS 收集器、等待心跳、命令方法。
        // 它们会真的并发。曾经这里写成：
        // ```kotlin
        // val previous = _state.value
        // val next = reduce(previous, event)
        // _state.value = next
        // ```
        // 于是出现丢失更新：A 读到 ChildSpeaking 算出 WaitingForContinuation，
        // 与此同时 B 也读到 ChildSpeaking 算出 ChildSpeaking(partialText=...)，
        // 后写的 B 会把 A 的迁移整个覆盖掉 —— **整个 turn 就这么丢了**。
        //
        // 症状非常隐蔽：偶发地卡在 ChildSpeaking、turn 再也不结束，
        // 而所有单元测试都是绿的（单线程下根本不会发生）。
        var transition: Pair<ConversationState, ConversationState>? = null

        _state.update { current ->
            val reduced = ConversationReducer.reduce(current, event)
            if (reduced != current) transition = current to reduced
            // ⚠️ VAD 的判定档位在**同一个原子块里**跟着状态一起变。
            //
            // `update` 的 lambda 在 CAS **之前**执行，所以档位先于新状态
            // 对外可见 —— 观察者（`awaitState`、音频管道）不可能看到
            // 「状态已经变了、门槛还没变」的中间态。
            // 见 [aiHoldsFloor] 的说明。
            segmenter.aiSpeaking = aiHoldsFloor(reduced)
            reduced
        }

        transition?.let { (from, to) ->
            Logger.i(TAG) {
                "state ${from::class.simpleName} -> ${to::class.simpleName} via ${event::class.simpleName}"
            }
        }

        // SilenceProgress 是 UI 用的心跳，每 100ms 一次，不应该污染「事件数」这个指标。
        val counted = event !is ConversationEvent.SilenceProgress

        _debug.update {
            val current = _state.value
            it.copy(
                state = current,
                eventsProcessed = if (counted) it.eventsProcessed + 1 else it.eventsProcessed,
                lastError = (current as? ConversationState.Error)?.message ?: it.lastError,
            )
        }
    }

    // -----------------------------------------------------------------------
    // 内部实现
    // -----------------------------------------------------------------------

    private suspend fun startInternal() {
        commandMutex.withLock {
            when (_state.value) {
                ConversationState.Idle, is ConversationState.Error -> Unit
                else -> {
                    Logger.d(TAG) { "start() ignored, current=${_state.value}" }
                    return
                }
            }

            dispatch(ConversationEvent.Start) // Idle / Error -> Starting

            // ⚠️ 顺序很重要：**先订阅音频流，再启动录音**。
            //
            // 反过来的话，AudioRecord 已经开始产数据而管道还没订阅，
            // 开头那几帧会被直接丢掉 —— 表现就是「孩子刚开口的第一个字没了」，
            // 而且只在启动瞬间发生，非常难复现。
            startPipeline()
            startBackendIssuesCollector()

            try {
                audioRecorder.start()
            } catch (t: Throwable) {
                // 方案 §84：麦克风打不开不能让 App 崩，降级成可恢复的 Error 状态。
                Logger.e(TAG, t) { "audioRecorder.start() failed" }
                dispatch(ConversationEvent.Error(t))
                return
            }

            preRollBuffer.clear()
            frameSlicer.reset()
            segmenter.reset()
            vadEngine.reset()
            turnMutex.withLock { turnDetector.reset() }
            resetTurnScopedState()
            // 见 [clearBargeInState]：它**不在** [resetTurnScopedState] 里，
            // 所以这里必须显式清一次 —— 上一场结束时可能正悬着一次待定打断。
            clearBargeInState()
            segmentEndedAtMs = 0L
            lastSpeechFrameAtMs = 0L
            silenceStartedAtMs = 0L

            // 麦克风那三个「设备相关」的事实，采集起来之后马上写一次。
            //
            // ⚠️ 必须**送到界面上**，不能只写日志。
            // 它们回答的是两类最难排查的抱怨：
            // ```text
            // 「AI 说话时老被打断」   → audioEchoCancelled=false 就是答案（自我回声）
            // 「识别质量差一点」      → audioSource / 实际采样率 是唯一的线索
            // ```
            // 而这台设备上的值**在开发机上永远看不到** —— 只能靠用户把诊断贴回来。
            // 只写 logcat 等于没有：用户不会去翻。
            //
            // 这一处是「算出来了不等于送到界面了」的又一个实例：
            // `actualSampleRateHz` 的 KDoc 一直写着「日志与调试面板都读它」，
            // 而调试面板从来没读过它。
            _debug.update {
                it.copy(
                    audioSource = audioRecorder.audioSourceName,
                    audioEchoCancelled = audioRecorder.echoCancellationActive,
                    audioActualSampleRateHz = audioRecorder.actualSampleRateHz,
                )
            }
            // 帧级遥测的本地计数器也要归零 —— 它们才是面板上那些数字的来源。
            vadFramesTotal = 0L
            sentAudioBytesTotal = 0L
            lastTelemetryFlushAtMs = 0L
            lastTelemetrySpeech = false
            lastTelemetrySegmentActive = false
            metrics.reset()
            sessionStartedAtMs = Time.monotonicMs()
            // 新会话，清空上一次的对话记录（方案 §55：不留着儿童说过的话）
            _transcript.value = emptyList()

            // ⚠️ 这里**不**在同一个 update 里算 degradations，理由见紧随其后的那次 update。
            _debug.update {
                it.copy(
                    asrProvider = asrEngine.name,
                    asrPartialText = null,
                    asrFinalText = null,
                    // ⚠️ **null，不是 0f。**
                    //
                    // `asrConfidence` 是 `Float?`，`null` 表示「这条路给不出置信度」
                    // （直连云端不返回、本机识别的中间结果也没有）—— 面板上显示成「-」。
                    // 写成 0f 的话，新会话一开场就显示 `0.000`：
                    // **一个编出来的数字被当成测量结果**，而这句话正是那个字段的 KDoc
                    // 明令禁止的。
                    //
                    // 这是本项目第四次踩「0 与 null 撞车」：0 是合法取值，
                    // 不能拿它兼职当「不知道」。
                    asrConfidence = null,
                    asrResults = 0L,
                    asrAudioBytesSent = 0L,
                    asrLatencyMs = 0L,
                    turnDecision = "",
                    turnReason = "",
                    turnSilenceMs = 0L,
                    turnEffectiveTimeoutMs = 0L,
                    turnSemanticComplete = false,
                    turnSemanticConfidence = 0f,
                    turnSemanticReason = "",
                    turnCompletedCount = 0L,
                    turnsExpectingSpeech = 0L,
                    chatProvider = chatEngine.name,
                    chatContext = "",
                    chatAction = "",
                    chatText = null,
                    chatOutcome = "",
                    chatTurns = 0L,
                    ttsProvider = ttsEngine.name,
                    ttsState = ttsEngine.state.value.label(),
                    ttsFirstAudioMs = 0L,
                    ttsTurns = 0L,
                    audioMode = AudioMode.LISTENING.name,
                    metrics = metrics.snapshot(),
                    // 伪双工那三个也要清 —— 理由和上面那一批一样：
                    // 上一场的「IGNORE / 忽略 7 次」挂在新会话的开头，
                    // 读的人会以为这一场也发生过。
                    bargeInDecision = "",
                    bargeInReason = "",
                    ignoredBargeInCount = 0L,
                )
            }

            // ⚠️ 分两步：**先把计数清零，再算降级列表。**
            //
            // `currentDegradations()` 读的是 `_debug.value`，而在 `_debug.update {}`
            // 的 lambda 里读它拿到的是**更新前**的快照。写在同一个 lambda 里的话，
            // 新会话的第一条降级会基于**上一场**的计数算出来 —— 比如上一场结束时是
            // 「5 轮没识别出内容」，新会话一开场就挂着那条告警，而它早就不成立了。
            refreshDegradations()

            applyUserSettings()
            // 丢块计数是「本次对话丢了多少」—— 不清零的话它会跨会话一直涨，
            // 涨到再也说明不了任何事。
            audioRecorder.resetDropCount()
            // 上一场会话的故障不该带到这一场。
            micFailure = null
            llmIssue = null
            ttsFallbackIssue = null
            chatLatencyMs = 0L
            chatFirstSentenceMs = NO_FIRST_SENTENCE
            contextSummaryForDebug = ""
            startMicFailureCollector()
            startAsrCollectors()
            startTtsCollector()
            // 让后端能用同一个 sessionId 串起 ASR / LLM / TTS（方案 §41）。
            ttsEngine.setSessionId(asrEngine.sessionId)
            audioFocusManager.requestFocus()

            // ASR 起不来也不能影响本地 VAD（方案 §84）。
            try {
                asrEngine.start()
            } catch (t: Throwable) {
                Logger.e(TAG, t) { "ASR 启动失败，本次会话将没有识别文本" }
            }

            dispatch(ConversationEvent.EngineReady) // Starting -> Listening
        }
    }

    private suspend fun stopInternal() {
        commandMutex.withLock {
            if (_state.value is ConversationState.Idle) return

            stopWaitingTicker()
            pipelineJob?.cancel()
            pipelineJob = null
            levelJob?.cancel()
            levelJob = null
            asrResultsJob?.cancel()
            asrResultsJob = null
            asrStateJob?.cancel()
            asrStateJob = null
            ttsEventsJob?.cancel()
            ttsEventsJob = null
            backendIssuesJob?.cancel()
            backendIssuesJob = null
            micFailureJob?.cancel()
            micFailureJob = null

            try {
                audioRecorder.stop()
            } catch (t: Throwable) {
                Logger.w(TAG, t) { "audioRecorder.stop() failed" }
            }
            // 先停 TTS 再停播放器：TTS 内部也会调 audioPlayer.stop()，顺序反了会漏一次。
            ttsEngine.stop()
            audioPlayer.stop()
            audioFocusManager.abandonFocus()

            // ⚠️ 必须在 asrEngine.stop() 之前上报 —— 它会关掉 WebSocket。
            // 顺序反了就永远发不出去，而且**不会有任何报错**，
            // 表现只是「后端的指标一直是空的」。
            reportSessionMetrics()

            try {
                asrEngine.endUtterance()
                asrEngine.stop()
            } catch (t: Throwable) {
                Logger.w(TAG, t) { "ASR 关闭失败" }
            }

            preRollBuffer.clear()
            frameSlicer.reset()
            segmenter.reset()
            vadEngine.reset()
            turnMutex.withLock { turnDetector.reset() }
            resetTurnScopedState()
            clearBargeInState()
            segmentEndedAtMs = 0L
            silenceStartedAtMs = 0L

            // 会话结束就清掉对话记录 —— 屏幕上不该继续留着孩子说过的话
            _transcript.value = emptyList()

            dispatch(ConversationEvent.Stop) // any -> Idle
            _debug.update {
                it.copy(
                    inputLevelPercent = 0,
                    vadSpeech = false,
                    vadConfidence = 0f,
                    vadSegmentActive = false,
                    vadSilenceMs = 0L,
                    turnDecision = "",
                    turnReason = "",
                    turnSilenceMs = 0L,
                    ttsState = ttsEngine.state.value.label(),
                    audioMode = AudioMode.LISTENING.name,
                )
            }
        }
    }

    /**
     * 订阅「后端自述的问题」。
     *
     * 单独一个订阅（而不是并进 [startPipeline]）是因为它的生命周期不同：
     * 管道会随会话反复启停，而这件事在整个进程里只需要订阅一次。
     */
    private fun startBackendIssuesCollector() {
        if (backendIssuesJob?.isActive == true) return
        backendIssuesJob = scope.launch {
            backendIssues.collect { issues ->
                backendIssueList = issues
                // 立刻刷新界面：用户可能正因为「识别出来的字完全不对」在困惑，
                // 而原因就在这几行里。
                refreshDegradations()
            }
        }
    }

    /**
     * 订阅「麦克风意外中断」。
     *
     * 和 [startBackendIssuesCollector] 一样，整个进程只需要订阅一次 ——
     * 而 [micFailure] 在每次会话开始时清空。
     */
    private fun startMicFailureCollector() {
        if (micFailureJob?.isActive == true) return
        micFailureJob = scope.launch {
            audioRecorder.failureReason.collect { reason ->
                if (reason == null) return@collect
                Logger.e(TAG) { "麦克风意外中断：$reason" }
                micFailure = reason
                refreshDegradations()

                // 让状态机**别再假装在听**。
                //
                // 麦克风已经没了，继续显示 Listening 是骗人：孩子说话不会有任何反应，
                // 而界面看起来一切正常。走既有的 Error 路径（和「麦克风打不开」同一条），
                // 用户会看到「麦克风暂时不可用」，横幅里还有具体原因和出路。
                dispatch(ConversationEvent.Error(EngineException(EngineError.AudioUnavailable)))
            }
        }
    }

    private fun startPipeline() {
        pipelineJob?.cancel()
        // UNDISPATCHED：让订阅**同步**完成再返回。
        //
        // 普通的 launch 是异步的，`startPipeline()` 返回时可能还没订阅上，
        // 于是紧接着 `audioRecorder.start()` 产出的头几帧会被丢掉 ——
        // 表现就是「孩子刚开口的第一个字没了」。
        // UNDISPATCHED 会一直在当前线程跑到第一个挂起点，而 SharedFlow 的订阅
        // 正好发生在挂起之前，所以返回时订阅一定已经建立。
        pipelineJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            audioRecorder.audioFlow().collect { chunk -> onAudioChunk(chunk) }
        }

        levelJob?.cancel()
        levelJob = scope.launch {
            combine(
                audioRecorder.inputLevel,
                audioRecorder.droppedChunks,
            ) { level, dropped -> level to dropped }
                .collect { (level, dropped) ->
                    val previousDropped = _debug.value.droppedChunks

                    _debug.update {
                        it.copy(
                            inputLevelPercent = AudioLevel.toPercent(level),
                            droppedChunks = dropped,
                        )
                    }

                    // ⚠️ 「丢块数变了」必须**立刻**刷新降级列表 —— 这是第 8 条那六步里的第 4 步。
                    //
                    // `currentDegradations()` 读的是 `_debug.value.droppedChunks`，而
                    // 「设备有点跟不上：已经丢掉 N 块音频」这条横幅**只有它**能产生。
                    // 不在这里刷的话，横幅要等到**下一个无关事件**（后端自述、麦克风故障、
                    // 一轮结束）才顺带被推上去 —— 而丢块恰恰发生在设备最吃力的那段时间，
                    // 那期间可能一句完整的对话都走不完。用户看到的是一句也没有。
                    //
                    // 实测：`audioDropMessage` 那个纯函数有测试，而**这条线没有** ——
                    // 于是它一直没被发现（纯函数测试全绿，横幅永远不出现）。
                    //
                    // ⚠️ 只在这个数**变了**的时候刷，不跟着 `inputLevel` 一起刷：
                    // `inputLevel` 每 20ms 变一次（50Hz），跟着它刷会让
                    // 降级列表每秒重建 50 次 —— 而那正是设备已经跟不上的时候。
                    if (dropped != previousDropped) refreshDegradations()
                }
        }
    }

    private fun startAsrCollectors() {
        asrResultsJob?.cancel()
        // 同样用 UNDISPATCHED：ASR 结果流也是 SharedFlow，
        // 订阅晚于第一份结果的话，孩子说的第一句会被直接丢掉。
        asrResultsJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            asrEngine.results().collect { result -> onAsrResult(result) }
        }

        asrStateJob?.cancel()
        asrStateJob = scope.launch {
            asrEngine.state.collect { asrState ->
                /**
                 * 连不上语音服务时，必须**在界面上**说出来。
                 *
                 * 原来这里只写日志（方案 §65），结果是：App 装上去、界面一切正常、
                 * 孩子说话屏幕上**一个字都不出现** —— 而用户完全不知道原因。
                 * 真实原因是「后端没起来」或者「正式版不允许 ws:// 明文连接」，
                 * 这些都不是用户能猜出来的。
                 *
                 * 只在调试面板里显示是不够的：用户不会去翻调试面板，
                 * 他只会认为 App 坏了。
                 */
                connectionIssue = (asrState as? AsrState.Failed)?.let {
                    // 前缀刻意**不**写「语音服务连不上」：现在走本机识别时也会报
                    // Failed（模型加载失败），而那跟网络没有任何关系。
                    // 说成「连不上」会把用户引去查网络 —— 方向完全错。
                    //
                    // 所以用 provider 自己写的消息，它最清楚坏在哪一步；
                    // 这里只负责补上「对用户意味着什么」。
                    "${it.message} —— 孩子说的话识别不出来，AI 也不会有回复。" +
                        // 同上：说清「去改哪里」。不同原因的具体动作不同，
                        // 所以这里只给一个入口，具体原因在 provider 自己那句话里。
                        "可以在「设置 → 语音识别」里换一条路试试"
                }
                _debug.update {
                    it.copy(
                        asrProvider = asrEngine.name,
                        asrState = asrState.label(),
                        degradations = currentDegradations(),
                    )
                }
                if (asrState is AsrState.Failed) {
                    // 方案 §65：识别失败不中断会话，孩子还能继续说话。
                    Logger.w(TAG) { "ASR 状态异常：${asrState.message}" }
                }
            }
        }
    }

    /**
     * 监听 TTS 的播放生命周期，驱动状态机与 VAD 灵敏度。
     *
     * ```text
     * Started  → Speaking，并把 VAD 阈值调高（方案 §36：防止 AI 被自己的声音触发）
     * Finished → Listening
     * Stopped  → 已经被 barge-in 逻辑接管，这里只恢复灵敏度
     * Failed   → Listening（方案 §67 / §100 要求 8：TTS 失败必须能恢复）
     * ```
     */
    /**
     * 「AI 是否占用着音频通道」——**只看状态机，没有第二个来源**。
     *
     * ## 为什么改成派生
     *
     * 这个标志原来有 6 处手工赋值（TTS 的 `Started` / `Finished` / `Stopped` /
     * `Failed`、两条说话路径、VAD 的 `SpeechStarted`）。它决定两件事：
     * ```text
     * VAD 判定孩子开口的门槛     占用中 → 500ms；空闲 → 100ms
     * 打断是否合理               占用中才谈得上「被打断」
     * ```
     * 手工维护的话，任何一条新出口忘了复位，表现就是**孩子说短句它不理**——
     * 而这类「标志与真实状态漂移」正是这个项目反复吃亏的地方
     * （`isRecording` 写的是「对象还在」而不是「读循环还活着」，同一个形状）。
     *
     * ⚠️ 注意 `Thinking` 与 `PreparingResponse` **也算占用中**：
     * 「AI 已经接手了这一轮，只是还没出声」。不算的话，合成阶段
     * （云端可能几百毫秒到两秒）里一个 100ms 的杂音就能把回复取消掉 ——
     * 真机反馈「还没说话呢，旁边一有杂音，你马上被打断」正是这个。
     *
     * ⚠️ 它由 [dispatch] 在**更新状态的同一个原子块里**赋值，见那里的说明。
     * 不要改成「订阅 `_state` 再赋值」：那样是异步的，
     * 观察者可能在新状态发布之后、档位更新之前看到状态 ——
     * 那个窗口里门槛还是常规档，同一个 bug 换个位置复发。
     * （这个坑是变异验证发现的：改成 `scope.launch { _state.collect { … } }`
     * 之后**没有任何用例变红**，因为窗口太小测不到。测不到的东西就不该留在代码里。）
     */
    private fun aiHoldsFloor(state: ConversationState): Boolean = when (state) {
        is ConversationState.Thinking,
        is ConversationState.PreparingResponse,
        is ConversationState.Speaking,
        -> true

        else -> false
    }

    private fun startTtsCollector() {
        ttsEventsJob?.cancel()
        // 同样用 UNDISPATCHED。丢掉 Started 的后果尤其严重：
        // 状态机会永远停在 PreparingResponse，对话直接卡死。
        ttsEventsJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ttsEngine.playbackEvents().collect { event ->
                when (event) {
                    is TtsPlaybackEvent.Started -> {
                        val latency = if (ttsSpeakStartedAtMs > 0) {
                            Time.monotonicMs() - ttsSpeakStartedAtMs
                        } else {
                            0L
                        }

                        // 方案 §58：孩子最后一个有效语音 → AI 第一个可听见的声音。
                        // 这才是用户真正感知到的「它回我得快不快」。
                        metrics.recordSpokenTurn()
                        if (lastSpeechFrameAtMs > 0) {
                            metrics.recordSpeechToResponse(
                                Time.monotonicMs() - lastSpeechFrameAtMs,
                            )
                        }

                        // 云端语音失败了、悄悄降级成本机机械音？
                        //
                        // 这是这个项目最忌讳的那一类：**行为是对的，但一声不响**。
                        // 用户填了密钥（抄错一位）→ 直连那家 401 → 引擎切到本机 TTS
                        // → 孩子听到机械音，而用户以为自己用的是云端的声音，
                        // 找不到任何线索。
                        ttsFallbackIssue = event.fallbackReason?.let { reason ->
                            "云端语音用不了（$reason），已经改用本机语音 —— 音色会机械一些。" +
                                "检查「设置 → 语音合成」里的 API Key 与模型名"
                        }

                        _debug.update {
                            it.copy(
                                ttsState = ttsEngine.state.value.label(),
                                ttsFirstAudioMs = latency,
                                ttsTurns = it.ttsTurns + 1,
                                ttsProviderUsed = event.providerName,
                                audioMode = AudioMode.AI_SPEAKING.name,
                                metrics = metrics.snapshot(),
                                // ⚠️ 必须一起刷新：上面刚改了 `ttsFallbackIssue`，
                                // 而它只在 `currentDegradations()` 里被读。
                                // 不刷的话那句话要等**别的事件**顺带推上去 ——
                                // 用户可能整场都看不到（这个疏漏踩过两次）。
                                degradations = currentDegradations(),
                            )
                        }
                        dispatch(ConversationEvent.AiSpeechStarted)
                    }

                    TtsPlaybackEvent.Finished -> {
                        _debug.update {
                            it.copy(
                                ttsState = ttsEngine.state.value.label(),
                                audioMode = AudioMode.LISTENING.name,
                            )
                        }
                        dispatch(ConversationEvent.AiResponseFinished)
                    }

                    TtsPlaybackEvent.Stopped -> {
                        _debug.update {
                            it.copy(
                                ttsState = ttsEngine.state.value.label(),
                                audioMode = AudioMode.INTERRUPTED.name,
                            )
                        }
                    }

                    is TtsPlaybackEvent.Failed -> {
                        Logger.w(TAG) { "TTS 失败：${event.message}" }
                        _debug.update {
                            it.copy(
                                ttsState = ttsEngine.state.value.label(),
                                audioMode = AudioMode.LISTENING.name,
                            )
                        }
                        // 方案 §100 要求 8：TTS 失败后必须能恢复 Listening。
                        dispatch(ConversationEvent.AiResponseFinished)
                    }
                }
            }
        }
    }

    private fun TtsState.label(): String = when (this) {
        TtsState.Idle -> "Idle"
        TtsState.Synthesizing -> "Synthesizing"
        TtsState.Speaking -> "Speaking"
        TtsState.Unavailable -> "Unavailable"
        is TtsState.Failed -> "Failed: $message"
    }

    /**
     * 音频链路的唯一入口。
     *
     * 顺序必须保持（方案 §11）：
     * ```text
     * AudioRecord → PCM → VAD → ASR
     * ```
     */
    private suspend fun onAudioChunk(chunk: ByteArray) {
        preRollBuffer.write(chunk)
        for (frame in frameSlicer.accept(chunk)) {
            processVadFrame(frame)
        }
    }

    private suspend fun processVadFrame(frame: ByteArray) {
        val result = try {
            vadEngine.process(frame)
        } catch (t: Throwable) {
            // 单帧 VAD 失败不该中断整场会话（方案 §84），按静音处理即可。
            Logger.w(TAG, t) { "VAD 处理单帧失败，按静音处理" }
            VadResult.Silence
        }

        val event = segmenter.accept(result, vadConfig.frameMs)

        vadFramesTotal++
        flushFrameTelemetry(result, segmentActive = segmenter.isSpeaking)

        // 记下最后一个**真正是人声**的帧的时刻 —— 见 [lastSpeechFrameAtMs] 的说明：
        // 条件里必须有 `result.speech`，只判断 `segmenter.isSpeaking` 会把
        // 尾部那 700ms 的滞回静音也算进来。
        if (segmenter.isSpeaking && result.speech) {
            lastSpeechFrameAtMs = Time.monotonicMs()
        }

        when (event) {
            is VadEvent.SpeechStarted -> {
                // Barge-in（方案 §34 / §35 / §102）：孩子在 AI 说话期间开口了。
                //
                // ⚠️ 「孩子开口」的时刻要**回推**，不是「收到事件那一刻」。
                // AI 说话时的确认窗口有 500ms（`VadConfig.aiSpeakingMinSpeechMs`，
                // 加它是为了不让咳嗽/关门把 AI 打断），所以从收到事件算起的话，
                // 指标会一直显示几毫秒，而用户感知到的是「窗口 + 停止耗时」——
                // 那又是一句假保证，和「永远为 0 的丢块计数」是同一类。
                val childStartedAt = Time.monotonicMs() - event.speechDurationMs

                // ── 伪双工（2026-09-18）：AI 在出声时**先不要停** ──────────────
                //
                // 原来这里是无条件 `ttsEngine.stop()` —— 一个**纯时长判据**：
                // 只要连续人声够长就掐断。真机反馈把它的问题说得很清楚：
                //
                // > 你必须得接收到明确的一个命令，或者说是一个话进来。
                // > 我不用说是你一听啊，只要有声响你就被打断，这个是不对的。
                //
                // 「够长」不等于「是一句话」：拖长的咳嗽、电视里的人声、
                // 孩子附和的「嗯——」都会满足 500ms。而**唯一能回答
                // 「他到底说了什么」的信号是 ASR 文本**，它在这一刻还没有。
                //
                // 所以这里只把「听」开起来（下面那几行本来就在做），
                // 判定权交给两个地方：
                // ```text
                // onAsrResult   → 拿到文本，按内容判（[BargeInJudge]）
                // SpeechEnded   → 兜底：说了一大段却一个字都没识别出来
                // ```
                val deferBargeIn = ttsEngine.isSpeaking()
                if (deferBargeIn) {
                    bargeInDeferred.set(true)
                    bargeInChildStartedAtMs = childStartedAt
                    _debug.update {
                        it.copy(
                            bargeInDecision = BARGE_IN_PENDING,
                            bargeInReason = "AI 正在出声，孩子开口了 ${event.speechDurationMs}ms —— " +
                                "等识别出内容再决定要不要停",
                        )
                    }
                }

                // 孩子又开口了：取消待发的 post-roll，这一段继续往下接
                stopWaitingTicker()
                utteranceStartMs = Time.monotonicMs()

                // ⚠️ 必须在 `onSpeechStarted()` **之前**清 ——
                // 见 [ignoredSegmentNeedsCleanup]：上一段被忽略的插话，
                // 它的最终识别结果可能刚刚才回来。
                if (ignoredSegmentNeedsCleanup) {
                    ignoredSegmentNeedsCleanup = false
                    turnMutex.withLock { turnDetector.reset() }
                }

                turnMutex.withLock { turnDetector.onSpeechStarted() }

                // 方案 §89 / §102 要求 6~7：pre-roll 必须先送出去，
                // 否则孩子打断时说的开头几个字会被吃掉。
                val preRoll = preRollBuffer.snapshot()
                asrEngine.beginUtterance(preRoll)
                countSentBytes(preRoll.size)

                // ⚠️ 待定期间**不推进状态机**。
                //
                // 推进到 `ChildSpeaking` 会让 [aiHoldsFloor] 变成 false，
                // 于是 VAD 切回常规灵敏度、状态机认为「孩子拿到话轮了」——
                // 而 AI 其实还在说。两边对不上，而且 `ChildSpeaking`
                // 没有任何超时兜底，AI 说完之后也没人把它推出去。
                //
                // 判定为「要停」时由 [interruptForBargeIn] 补发这个事件。
                if (!deferBargeIn) dispatch(ConversationEvent.SpeechStarted)
            }

            is VadEvent.SpeechEnded -> {
                // 立刻结束这一段，**不等 post-roll**。
                //
                // ## 原来的 post-roll（400ms）是纯延迟，零收益
                //
                // 它的注释写的是「再采集 300~500ms，避免最后一个字被截断」——
                // 但音频管道的分支是：
                // ```kotlin
                // VadEvent.None -> if (segmenter.isSpeaking) asrEngine.sendAudio(frame)
                // ```
                // 而 `SpeechEnded` 之后 `segmenter.isSpeaking` 已经是 false ——
                // **post-roll 期间采到的音频根本没有送进识别**。
                //
                // 最后一个字的尾音其实已经被 VAD 的滞回窗口收下了：
                // 判 `SpeechEnded` 需要 `minSilenceMs`（700ms）的连续静音，
                // 而这段时间 `speaking` 仍然是 true、帧照送。
                //
                // 代价则很实在：`endUtterance()` 是**云端识别那次网络往返的起点**，
                // 推后 400ms 就是净亏 400ms。本机识别看不出来（它是本地同步调用），
                // 所以这个亏只落在云端路径上 —— 正是真机反馈里
                // 「云端识别比本地还慢」的一部分。
                asrEngine.endUtterance()
                segmentEndedAtMs = Time.monotonicMs()

                // 回合等待从**孩子真正停下来**那一刻算起，不是从 VAD 确认静音算起。
                // 见 [lastSpeechFrameAtMs] 的说明：后者已经晚了 minSilenceMs（700ms）。
                silenceStartedAtMs = lastSpeechFrameAtMs
                    .takeIf { it > 0 }
                    ?: segmentEndedAtMs

                // 记下这一段有多久 —— 分类器靠它区分「持续说过话」和「砰了一下」。
                // 取最长而不是累加：一个 turn 可能跨好几段，累加会被重复事件放大。
                longestSpeechSegmentMs = maxOf(longestSpeechSegmentMs, event.speechDurationMs)

                // ── 伪双工：待定打断的**兜底**判定 ─────────────────────────────
                //
                // 走到这里而 [bargeInDeferred] 还是 true，说明**始终没有等到
                // 「有实质内容」的文本**（有的话内容判定早就把 AI 停掉了）。
                // 见 [finishDeferredBargeIn]。
                //
                // ⚠️ 必须在这两行之前返回：下面那两件事（`PossibleSpeechEnd`
                // 与回合等待）都属于「孩子拿到话轮了」那条路，
                // 而待定期间状态机还在 `Speaking` / `PreparingResponse` ——
                // 从那个状态收到 `PossibleSpeechEnd` 是空转，
                // 而回合等待会立刻发现「这一轮早结束了」。
                if (bargeInDeferred.get()) {
                    finishDeferredBargeIn(event.speechDurationMs)
                    return
                }

                // ⚠️ 这里只表示「音频层面的这一段人声结束了」。
                // 它**不是**「孩子说完了这一轮」（方案 §2.1）。
                // 所以只推进到「可能说完、正在等待」，绝不调用任何生成模型。
                // 真正的结束判定交给 TurnDetector（方案 §19），见 startWaitingTicker()。
                dispatch(ConversationEvent.PossibleSpeechEnd)
                startWaitingTicker()
            }

            VadEvent.None -> {
                // 语音段进行中：把这一帧继续送给 ASR。
                if (segmenter.isSpeaking) {
                    asrEngine.sendAudio(frame)
                    countSentBytes(frame.size)
                }
            }
        }
    }

    private suspend fun onAsrResult(result: AsrResult) {
        val latency = if (utteranceStartMs > 0) Time.monotonicMs() - utteranceStartMs else 0L

        // 先把文本喂给 TurnDetector，再做状态迁移：
        // 这样等待期间拿到的判定一定基于最新文本。
        if (result.isFinal) {
            turnMutex.withLock { turnDetector.onFinalText(result.text) }
        } else {
            turnMutex.withLock { turnDetector.onPartialText(result.text) }
        }

        /**
         * 派发给状态机的必须是**累积后**的整句，不是这一段的原文。
         *
         * 一个 turn 可能跨多个 VAD 分段（孩子说一半、停一下、再接着说），
         * 而 ASR 每段只返回**这一段**的文本。直接派发原文的话，
         * 孩子重新开口时屏幕上已经显示出来的字会被「重置」成新的一段 ——
         * 看起来就像识别丢了一大截。
         *
         * 用户报的「文字识别很多漏了」就是这个现象：每一段识别都是对的，
         * 但屏幕上只留得下最后一段。更严重的是 AI 也只拿到最后一段（答非所问）。
         *
         * 注意 `result.text` 可能是空的（噪音）。空文本会被 TurnDetector 忽略，
         * 于是这里拿到的是之前累积的内容 —— 正好，不该把已经显示的字擦掉。
         */
        val accumulatedText = turnMutex.withLock { turnDetector.currentText }

        // 分类器要用的旁证之一。`null` 有含义（这家不返回置信度），
        // 所以照原样存下来，不填一个编出来的数。
        lastAsrConfidence = result.confidence

        _debug.update {
            it.copy(
                // 调试面板的这两项刻意保留**原始** ASR 输出：
                // 它们回答的是「ASR 到底识别出了什么」，而累积文本回答的是
                // 「AI 看到了什么」。两个都要能看到，才能区分「识别错了」
                // 和「识别对了但没传下去」—— 后者正是上面这个 bug 的形态。
                asrPartialText = if (result.isFinal) it.asrPartialText else result.text,
                asrFinalText = if (result.isFinal) result.text else it.asrFinalText,
                asrConfidence = result.confidence,
                asrResults = it.asrResults + 1,
                asrLatencyMs = latency,
                turnLongestContinuationPauseMs = turnMutex.withLock { turnDetector.longestContinuationPauseMs },
            )
        }

        // ── 伪双工：内容判定 ────────────────────────────────────────────────
        //
        // AI 正在出声、而孩子插话的判定还悬着 —— 第一份**有内容**的识别结果
        // 就是「停下来」的判据。放在这里（而不是 `SpeechEnded`）是刻意的：
        // 文本一到就能停，不用等孩子把整句话说完。
        if (bargeInDeferred.get()) {
            resolveDeferredBargeIn(accumulatedText)
        }

        // final 只是「这一小段识别结束」，并不代表 turn 结束（方案 §18）。
        // 是否结束这一轮，由 TurnDetector 决定（方案 §19）。
        if (result.isFinal) {
            dispatch(ConversationEvent.FinalTranscript(accumulatedText))
        } else {
            dispatch(ConversationEvent.PartialTranscript(accumulatedText))
        }
    }

    /**
     * 待定打断的**内容判定**（伪双工）。
     *
     * 判据分两关，顺序不能反：
     * ```text
     * 1. [BargeInJudge]     填充词 / 附和词？   「嗯」「哦」—— 让 AI 把这一句说完
     * 2. [SpeechClassifier] 明确不是说话的声音？ 咳嗽 / 笑声 / 噪音 —— 也不该打断
     * ```
     * 两关都过了才算「孩子说了明确的一句话」，那时立刻停，
     * 并且**直接用已经识别出的文本**接着走 —— 不需要再等一次静音窗口
     * 和一次最终识别，这正是伪双工省下来的那一截。
     *
     * ## 第二关为什么必须有（这条以前是记在文档里的已知缺口）
     *
     * 打断的门槛（500ms 连续人声）能挡住**没有被识别成文字**的咳嗽。
     * 但 ASR 经常把一声咳嗽转成「咳咳」—— 那时它和一句话在文本上
     * 长得一模一样，而词表拦不住它（「咳咳」不是填充词）。
     * 于是「咳嗽一声，AI 就断了半句」这条老毛病在门槛提高之后**依然存在**，
     * 只是变得少见、更难复现。
     *
     * [SpeechClassifier] 正是为这件事存在的（方案 §16 / §62），
     * 它一直在 `onTurnEnded` 那条路上工作，而打断这条路没接 —— 现在接上了。
     *
     * ⚠️ 代价（刻意的）：孩子如果说一句**以拟声词开头**的话
     * （「咳嗽的时候要捂住嘴」），第一份 partial「咳」会被判成咳嗽、
     * 这一次不停 —— 但等他多说出两个字，文本就不再是拟声词，
     * 那时照样会停。**晚一点停**比**被咳嗽打断**轻。
     *
     * ⚠️ 文本为空时**什么都不做**，不是「忽略」。
     * 「没有文本」和「文本是填充词」需要完全不同的判据：前者只能看
     * 这段人声有多长（[finishDeferredBargeIn] 的兜底），而这里拿到的
     * 空文本很可能只是**这一份结果**是空的（噪音帧也会走这条路）——
     * 在这里下结论会把后面真正的文本挡掉。
     */
    private suspend fun resolveDeferredBargeIn(accumulatedText: String) {
        if (accumulatedText.isBlank()) return

        // 第一关：填充词 / 附和词。
        val verdict = bargeInJudge.judge(accumulatedText)
        if (verdict == BargeInVerdict.IGNORE) {
            publishBargeInVerdict(BargeInVerdict.IGNORE, bargeInJudge.explain(accumulatedText, verdict))
            return
        }

        // 第二关：声音分类（方案 §16 / §62）。
        //
        // `speechDurationMs` 传 0 是**对的**：有文本时分类器走的是
        // 文本规则，时长只在「没有文本」那一支里用 —— 而这一段还没结束
        // （`SpeechEnded` 才会给出时长），此刻拿不到真值。
        // 传一个编出来的数比传 0 更糟：0 在那边有明确含义（「不知道」）。
        val classification = speechClassifier.classify(
            transcript = accumulatedText,
            asrConfidence = lastAsrConfidence,
            speechDurationMs = 0L,
        )
        if (!classification.canTriggerResponse) {
            publishBargeInVerdict(
                BargeInVerdict.IGNORE,
                // ⚠️ 这里**不写被判定的文本** —— 见 [BargeInJudge.explain]：
                // 依据会进「复制诊断信息」，而那是要离开这台设备的。
                "声音分类是 ${classification.speechClass}（${classification.reason}）—— 不算插话",
            )
            return
        }

        val reason = bargeInJudge.explain(accumulatedText, verdict)
        publishBargeInVerdict(BargeInVerdict.INTERRUPT, reason)
        interruptForBargeIn(reason)
    }

    /** 把一次判定写进调试状态 —— 判错的唯一观察窗口。 */
    private fun publishBargeInVerdict(verdict: BargeInVerdict, reason: String) {
        Logger.i(TAG) { "伪双工：内容判定 = $verdict（$reason）" }
        _debug.update {
            it.copy(
                bargeInDecision = verdict.name,
                bargeInReason = reason,
            )
        }
    }

    /**
     * 真的停下来，并**补发** `SpeechStarted`。
     *
     * ## 为什么要补发那个事件
     *
     * `VadEvent.SpeechStarted` 那一支在待定期间刻意**没有**推进状态机
     * （AI 还在出声，这一轮仍然属于它）。所以到这里才补 ——
     * 顺序必须是「先停音频、再推状态机」，否则状态先变成 `ChildSpeaking`，
     * `aiHoldsFloor` 变 false，VAD 切回常规档，而 AI 还在说。
     *
     * ## 只有「AI 确实在出声」才算被打断
     *
     * 孩子这一段可能比 AI 那一句还长 —— 等他开口说完，AI 早就自己说完了。
     * 那时 [ttsEngine] 已经不在播放，**不该记成一次打断**：
     * `recordInterruptedTurn()` 会把 `false_turn_end_rate` 凭空抬高，
     * 而那个数字是判断「轮次判定是不是太激进」的唯一依据。
     * 这一轮还是要补上（孩子说的话不能丢），所以照样 dispatch。
     */
    private suspend fun interruptForBargeIn(reason: String) {
        // ⚠️ `compareAndSet` 而不是 `if (...) { set(false) }`：
        // ASR 收集器协程与音频管道协程会**真的并发**走到这里，
        // 读-改-写会让两个人都以为自己是第一个（停两次、指标记两次）。
        if (!bargeInDeferred.compareAndSet(true, false)) return

        val childStartedAt = bargeInChildStartedAtMs
        val interrupted = ttsEngine.isSpeaking()

        if (interrupted) {
            ttsEngine.stop()
            val latency = Time.monotonicMs() - childStartedAt
            metrics.recordBargeIn(latency)
            metrics.recordInterruptedTurn()
            Logger.i(TAG) {
                "伪双工：判定要停 —— $reason（孩子开口 → 停口 ${latency}ms，" +
                    "预算 ${config.interruptBudgetMs}ms）"
            }
        } else {
            Logger.i(TAG) { "伪双工：判定要停 —— $reason（AI 已经自己说完，这一轮照常接上）" }
        }

        _debug.update {
            it.copy(
                // audioMode 在这里**同步**更新，而不是等 TTS 的 Stopped 事件 ——
                // 调试状态必须如实反映「此刻」的音频链路，不能慢一拍。
                audioMode = if (interrupted) AudioMode.INTERRUPTED.name else it.audioMode,
                metrics = metrics.snapshot(),
                bargeInDecision = BARGE_IN_INTERRUPT,
                bargeInReason = reason,
            )
        }

        dispatch(ConversationEvent.SpeechStarted)
    }

    /**
     * 待定打断在「这一段人声结束」时的**兜底**判定。
     *
     * 到这里为止始终没有等到有内容的文本，所以剩下的可能只有三种：
     * ```text
     * 孩子只是附和了一声「嗯」/「哦」    → 忽略，AI 把这一句说完
     * 是噪音（咳嗽、关门、电视）         → 忽略
     * 说了一整句，却一个字都没识别出来  → **必须停** —— 见下面
     * ```
     *
     * 第三种是这条兜底存在的理由：识别服务挂掉时（本机模型没就绪、
     * 云端 401）永远不会有文本，只按「有没有文本」判断会让 AI
     * **变得完全无法被打断** —— 而「AI 说个不停、孩子说什么它都不理」
     * 比「多等一会儿」糟得多。判据见
     * [ConversationConfig.bargeInUnknownSpeechMs]。
     */
    private suspend fun finishDeferredBargeIn(speechDurationMs: Long) {
        val text = turnMutex.withLock { turnDetector.currentText }

        // ⚠️ 判据只用「这段人声有多长」这一个**已经确定**的量。
        //
        // `endUtterance()` 刚刚调用过，而最终识别结果还在路上
        // （云端要一次网络往返）—— 拿「此刻有没有文本」做判断，
        // 会把「还没回来」当成「没有」，于是每一次云端插话都被当成噪音忽略。
        val unrecognizedLongSpeech = text.isBlank() &&
            speechDurationMs >= config.bargeInUnknownSpeechMs

        if (unrecognizedLongSpeech) {
            interruptForBargeIn(
                "持续人声 ${speechDurationMs}ms 却一个字都没识别出来" +
                    "（阈值 ${config.bargeInUnknownSpeechMs}ms）—— 不能当成噪音",
            )
            return
        }

        // —— 忽略：AI 继续把这一句说完 ——
        bargeInDeferred.set(false)

        // ⚠️ 必须把这一段已经累积的文本丢掉。
        //
        // 留着的话它会留在 `TurnDetector` 的 `committedText` 里
        // （这一段走到过 ASR final），下一轮孩子的第一句话会变成
        // 「嗯恐龙有多大」—— 而界面上看不出来（每个字都识别对了）。
        //
        // ⚠️ 清一次不够：**最终识别结果可能还没回来**（云端要一次网络往返），
        // 它回来时会照常写进去。所以还要立一个标志，在下一次开口之前再清一次 ——
        // 见 [ignoredSegmentNeedsCleanup]。
        //
        // ⚠️ 也不能顺手调 [resetTurnScopedState]：那会把 `utteranceStartMs`
        // 一起清掉，而**这一段还在进行**的音频计时会被后面的日志读成 0。
        // 这里只丢文本。
        turnMutex.withLock { turnDetector.reset() }
        ignoredSegmentNeedsCleanup = true

        val reason = if (text.isBlank()) {
            "持续 ${speechDurationMs}ms 的响动，没有识别出内容 —— 按噪音忽略，AI 继续说"
        } else {
            // ⚠️ 只给长度，不给内容 —— 理由同 [BargeInJudge.explain]。
            "只有 ${text.length} 个字，不是一句话 —— 忽略，AI 继续说"
        }

        // ⚠️ 已经解释过一次就**不要覆盖**。
        //
        // 走到这里之前可能已经有一次内容判定（`resolveDeferredBargeIn`），
        // 它说的是**为什么** —— 「「咳咳」…但声音分类是 COUGH」。
        // 而这里这句兜底文案只会说「不是一句话」，把它盖掉之后
        // 调试面板上就只剩一句没有信息量的话，而那一行是排查的唯一入口。
        //
        // 只在**没有**解释过时才用兜底文案（也就是「一个字都没识别出来」那种）。
        val debugNow = _debug.value
        val effectiveReason = if (debugNow.bargeInDecision == BARGE_IN_IGNORE) {
            debugNow.bargeInReason
        } else {
            reason
        }
        Logger.i(TAG) { "伪双工：忽略这一次插话（$effectiveReason）" }

        _debug.update {
            it.copy(
                bargeInDecision = BARGE_IN_IGNORE,
                bargeInReason = effectiveReason,
                ignoredBargeInCount = it.ignoredBargeInCount + 1,
            )
        }
    }

    /**
     * 把用户设置应用到各子系统（方案 §70 / §71）。
     *
     * ⚠️ 这一条是**最后一公里**：设置页写好了、DataStore 存对了、
     * 单元测试也过了，但如果不在这里真的把值送进去，
     * 用户改了设置什么都不会发生 —— 而且不会有任何报错。
     */
    private fun applyUserSettings() {
        val settings = settingsProvider.current()

        turnDetector.configure(ConversationSettingsApplier.applyToTurnConfig(turnConfig, settings))
        ttsEngine.configure(ConversationSettingsApplier.applyToTtsConfig(config.tts, settings))
        chatEngine.configure(
            responseLength = settings.responseLength,
            childProfile = ConversationSettingsApplier.childProfile(settings),
        )
        memory.saveHistoryEnabled = settings.saveHistory

        _debug.update {
            it.copy(
                settingsWaitMs = settings.waitTimeoutMs,
                settingsSpeechRate = settings.speechRate,
                settingsAgeGroup = settings.childAgeGroup.name,
                settingsResponseLength = settings.responseLength.name,
                settingsSaveHistory = settings.saveHistory,
            )
        }

        Logger.i(TAG) {
            "已应用用户设置：等待 ${settings.waitTimeoutMs}ms，" +
                "语速 ${settings.speechRate}，" +
                "年龄段 ${settings.childAgeGroup.name}，" +
                "回复长度 ${settings.responseLength.name}，" +
                "保存历史 ${settings.saveHistory}"
        }
    }

    /**
     * 上报本次会话的质量指标（方案 §58）。
     *
     * 只在**真的有对话发生**时上报：空会话（点开又立刻退出）只会污染统计，
     * 把平均值拉得好看，反而看不出真实问题。
     */
    private fun reportSessionMetrics() {
        val startedAt = sessionStartedAtMs
        if (startedAt <= 0L) return

        val snapshot = metrics.snapshot()
        val debug = _debug.value

        if (debug.turnCompletedCount == 0L && snapshot.bargeInCount == 0L) {
            Logger.d(TAG) { "本次会话没有产生任何轮次，不上报指标" }
            return
        }

        metricsReporter.report(
            SessionMetricsReport(
                sessionId = asrEngine.sessionId,
                durationMs = Time.monotonicMs() - startedAt,
                turns = debug.turnCompletedCount,
                // ⚠️ 用本地计数器，不用 `debug.vadFrames`：帧级遥测是**节流**写入的
                // （见 flushFrameTelemetry），读快照会少算最后 ≤150ms 的帧。
                // 上报的数字要的是真值，不是「最近一次刷新的值」。
                vadFrames = vadFramesTotal,
                metrics = snapshot,
            ),
        )
    }

    /**
     * 追加一条对话记录。
     *
     * 与 [ConversationMemory] 分开维护是刻意的：
     * 记录**显示用**的对话和记录**上下文用**的历史是两件事 ——
     * 家长把 saveHistory 关掉之后，屏幕上也该看得到刚才说了什么。
     */
    private fun appendTranscript(role: Role, text: String) {
        if (text.isBlank()) return
        _transcript.update { current ->
            (current + ChatMessage(role = role, text = text, timestamp = Time.wallClockMs()))
                .takeLast(MAX_TRANSCRIPT_MESSAGES)
        }
    }

    /**
     * 当前生效的降级项。
     *
     * 除了装配期的固定项，还要算上**运行时**才知道的：
     * 比如用户把 TTS 设成「只用云端」但没配后端。
     */
    /**
     * 把降级项重新算一遍并写进调试状态。
     *
     * ## ⚠️ 为什么必须单独一个函数（而不是就地写 `_debug.update { ... }`）
     *
     * `currentDegradations()` 读的是 `_debug.value`。把它写在
     * `_debug.update { it.copy(某个计数 + 1, degradations = currentDegradations()) }`
     * 的 lambda 里，读到的是**更新前**的快照 —— 于是刚刚改的那个计数
     * 在这一轮看不见，提示要晚一轮才出现。
     *
     * 这个坑在这个项目里已经踩过**三次**：
     * ```text
     * ① noRecognitionMessage 慢一拍（要第 3 轮才报第 2 轮的阈值）
     * ② 新会话带着上一场的计数算出过期告警
     * ③ turnsExpectingSpeech —— 测试报「连着两轮没识别出内容必须说出来，实际：[]」
     * ```
     * 所以规矩是：**先 update 改状态，再调这个函数刷新降级项**，两次分开。
     *
     * 反过来说：如果某个降级信号的来源**不在 `_debug` 里**（例如
     * `ttsFallbackIssue` / `llmIssue` 这两个 `@Volatile` 字段），
     * 那么在同一个 `update` 里算它是**对的** —— 因为它们已经赋值了。
     * 判据是「我依赖的那个值，此刻是不是已经在 `_debug` 里生效了」。
     */
    private fun refreshDegradations() {
        _debug.update { it.copy(degradations = currentDegradations()) }
    }

    /**
     * 当前该让用户看到的全部降级项。
     *
     * ⚠️ **加新的降级项时，README 里那张「对话页的横幅：什么时候会出、说什么」
     * 的表也要一起改。**
     *
     * 这张表是**手写**的，而且很值得手写 —— 它是用户遇到问题时唯一能查的地方，
     * 也是「同一个现象背后有七八种原因」这件事的索引。但它会飘，所以：
     * 下面每一条都写了「这条提示补的是什么洞」，改的时候照着抄进 README 即可。
     *
     * 判据（加之前先问一句）：**这个降级如果发生，用户能不能从界面上知道原因？**
     * 不能的话就要加一条 —— 只写日志等于没有。
     */
    private fun currentDegradations(): List<String> = buildList {
        addAll(degradationProvider())
        // 运行期才知道的：连不上语音服务。
        // 排在配置类问题之后、TTS 问题之前 —— 它是「孩子说话没反应」的直接原因。
        connectionIssue?.let { add(it) }
        // 语音合成不可用：AI 说的话只有字，没有声。
        ttsUnavailableMessage(ttsEngine.state.value)?.let { add(it) }
        // 云端语音失败、悄悄降级成本机机械音 —— 「行为正确但一声不响」的典型。
        // 与上面那条不同：那条是「完全没声音」，这条是「有声音但不是你以为的那个」。
        ttsFallbackIssue?.let { add(it) }
        // 说了话但一个字都没识别出来 —— 这就是「文字识别没成功」那个抱怨的来源。
        //
        // ⚠️ 分母是 `turnsExpectingSpeech` 而不是 `turnCompletedCount`：
        // 后者把「一声咳嗽也算一轮」计进去，会让安静房间里说话很轻的孩子
        // 看到一条**归错因**的告警（说「已经识别到 3 次说话」，而他只说了 1 次）。
        noRecognitionMessage(
            turnsCompleted = _debug.value.turnsExpectingSpeech,
            asrResults = _debug.value.asrResults,
        )?.let { add(it) }
        // AI 调用失败：孩子说了话，AI 却没回 —— 必须说清是「失败」而不是「没轮到我说话」。
        llmIssue?.let { add(it) }
        // 麦克风意外中断：孩子说什么都不会有反应，必须说出来。
        micFailure?.let {
            add("麦克风中断了（$it）—— 可能被其他应用占用了（比如来电）。重新开始对话即可。")
        }
        // 音频在丢：设备跟不上，孩子说的话会漏字。
        //
        // 这一条以前**永远不会出现** —— 不是因为没丢音频，而是因为计数器本身是坏的
        // （流的溢出策略让 `tryEmit` 恒为 true）。见 AudioChunkBus 的实测数据。
        audioDropMessage(
            droppedChunks = _debug.value.droppedChunks,
            chunkMs = audioRecorder.chunkDurationMs,
        )?.let { add(it) }
        // 后端自述的问题（「ASR 降级为 mock」这类）。必须让用户看到：
        // 后端跑 mock 时屏幕上的文字是固定台词，不说清楚就只会被当成「识别坏了」。
        addAll(backendIssueList)
        val settings = settingsProvider.current()
        val ttsConfig = ConversationSettingsApplier.applyToTtsConfig(config.tts, settings)
        if (ttsConfig.mode == io.github.rockbenben.kidsai.tts.TtsEngineMode.REMOTE_ONLY &&
            !providersIncludeRemoteTts
        ) {
            add(
                "语音合成设置为「只用云端」，但当前没有可用的云端语音 —— AI 会不出声。" +
                    "去「设置 → 语音合成」配一个，或把模式改回「自动」（失败时用本机）",
            )
        }
    }

    private fun countSentBytes(bytes: Int) {
        if (bytes <= 0) return
        // 只累加，**不立刻写调试状态** —— 见 [flushFrameTelemetry] 的说明。
        // 说话时这个方法每帧都会被调一次，立刻写的话就是每 32ms 一次重组。
        sentAudioBytesTotal += bytes
    }

    /**
     * 把**帧级遥测**写进调试状态 —— **节流**，不是每帧都写。
     *
     * ## 为什么必须节流
     *
     * 这个状态每 32ms 就会变一次，而 `ConversationDebugState` 里带 `List`，
     * Compose 判它**不稳定** → 拿它当参数的界面**不可跳过** → 整个对话页每帧重组。
     *
     * 后果不是「费点电」：**音频消费端跟不上生产端**，而 `AudioChunkBus`
     * 的缓冲只有 8 块（160ms），一满就丢音频 —— 孩子说的话会漏字。
     * 真机反馈原话：「本地识别下有很多音频片段被丢失了」。
     *
     * ## 节流规则
     *
     * ```text
     * 状态跳变（speech / 段是否活跃）→ 立即写（面板上要看到跳变）
     * 连续值（帧数、静音时长、已送字节）→ 每 FRAME_TELEMETRY_FLUSH_MS 一次
     * ```
     *
     * ⚠️ `vadFrames` 写的是**真实累计帧数**（[vadFramesTotal]），
     * 不是「写了几次」。写成后者的话，面板上那个数字会变成节流后的次数 ——
     * 那是另一种撒谎，而且是**看起来更小**的那种。
     */
    private fun flushFrameTelemetry(result: VadResult, segmentActive: Boolean) {
        val now = Time.monotonicMs()
        val stateChanged = result.speech != lastTelemetrySpeech ||
            segmentActive != lastTelemetrySegmentActive
        if (!stateChanged && now - lastTelemetryFlushAtMs < FRAME_TELEMETRY_FLUSH_MS) return

        lastTelemetrySpeech = result.speech
        lastTelemetrySegmentActive = segmentActive
        lastTelemetryFlushAtMs = now

        _debug.update {
            it.copy(
                vadSpeech = result.speech,
                vadConfidence = result.confidence,
                vadFrames = vadFramesTotal,
                vadSegmentActive = segmentActive,
                vadSilenceMs = segmenter.currentSilenceMs,
                asrAudioBytesSent = sentAudioBytesTotal,
            )
        }
    }

    /**
     * 等待期间按固定周期向 TurnDetector 要一次判定（方案 §19 / §24）。
     *
     * 传入的是**自最后一次说话以来的真实静音时长**，
     * 而不是状态机里的 `elapsedMs` —— 后者丢掉了 VAD 滞回阶段累积的那 700ms，
     * 用它做判断会让实际等待时间比配置短一截。
     *
     * 判定是幂等的，所以可以放心地每 100ms 问一次。
     */
    private fun startWaitingTicker() {
        waitingJob?.cancel()
        waitingJob = scope.launch {
            while (isActive) {
                delay(WAITING_TICK_MS)

                if (_state.value !is ConversationState.WaitingForContinuation) break

                // ⚠️ 起点是「孩子真正停下来」的那一刻（[silenceStartedAtMs]），
                // 不是 VAD 确认静音的那一刻 —— 后者已经晚了 700ms。
                val silenceMs = (Time.monotonicMs() - silenceStartedAtMs).coerceAtLeast(0L)
                val evaluation = turnMutex.withLock { turnDetector.onSilence(silenceMs) }

                _debug.update {
                    it.copy(
                        turnDecision = evaluation.decision.name,
                        turnReason = evaluation.reason.name,
                        turnSilenceMs = silenceMs,
                        turnEffectiveTimeoutMs = evaluation.effectiveTimeoutMs,
                        turnLongestContinuationPauseMs = turnMutex.withLock { turnDetector.longestContinuationPauseMs },
                        turnSemanticComplete = evaluation.completion?.complete ?: false,
                        turnSemanticConfidence = evaluation.completion?.confidence ?: 0f,
                        turnSemanticReason = evaluation.completion?.reason.orEmpty(),
                    )
                }

                when (evaluation.decision) {
                    TurnDecision.END -> {
                        onTurnEnded(evaluation)
                        break
                    }

                    // 还在等，把进度推给 UI。
                    TurnDecision.WAIT,
                    TurnDecision.POSSIBLE_END,
                    -> dispatch(ConversationEvent.SilenceProgress(silenceMs))
                }
            }
        }
    }

    /**
     * TurnDetector 确认这一轮结束。
     *
     * 流程（方案 §25 / §27 / §53）：
     * ```text
     * 1. 记下孩子说的话
     * 2. SpeechClassifier 判断这一段到底是不是在跟 AI 说话（方案 §16）
     *    不是 → 直接回到监听
     * 3. ResponseDecisionEngine 决定「要不要回复、回复什么」
     * 4. SILENT   → 直接回到监听（不是每句话都该回）
     *    其他     → PreparingResponse，等 Phase 6 的 TTS 把它说出来
     * ```
     */
    private suspend fun onTurnEnded(evaluation: TurnEvaluation) {
        Logger.i(TAG) {
            "turn 结束 reason=${evaluation.reason} silence=${evaluation.silenceMs}ms " +
                "语义完整=${evaluation.completion?.complete} 依据=${evaluation.completion?.reason}"
        }

        // ⚠️ 分两步：先加计数，**再**刷新 degradations。
        //
        // 不能写在同一个 `update` 里 —— `currentDegradations()` 读 `_debug.value`
        // 拿到的是**更新前**的快照，于是 `noRecognitionMessage` 永远慢一拍
        // （要第 3 轮才报第 2 轮的阈值）。这个疏漏是测试抓到的。
        _debug.update { it.copy(turnCompletedCount = it.turnCompletedCount + 1) }
        refreshDegradations()

        dispatch(ConversationEvent.ConfirmSpeechEnd) // WaitingForContinuation -> Thinking

        val childText = turnMutex.withLock { turnDetector.currentText }

        // 方案 §16 / §62：先判断这一段到底是什么声音。
        //
        // 在这一步之前，只有「有没有识别文本」这一个信号 —— 于是
        //   · 孩子咳嗽一声，ASR 转出「咳咳」→ AI 认真地回一句「嗯，我在听呀」
        //   · 背景里有人在说话 → 转写成正常句子 → AI 照常回复
        // 分类器接在这里，就是为了在**决定要不要回复之前**把前一类拦掉。
        val classification = speechClassifier.classify(
            transcript = childText.takeIf { it.isNotBlank() },
            asrConfidence = lastAsrConfidence,
            speechDurationMs = longestSpeechSegmentMs,
        )
        _debug.update {
            it.copy(
                speechClass = classification.speechClass.name,
                speechClassReason = classification.reason,
                // 「有人说话」的轮数：噪声 / 咳嗽 / 音乐 / 电视不算。
                //
                // 这一条是「已经识别到 N 次说话，但一次都没识别出内容」那条告警的
                // 分母 —— 用 turnCompletedCount 的话，一声咳嗽也会算进去，
                // 于是安静房间里说话很轻的孩子会看到一条**归错因**的告警。
                turnsExpectingSpeech = it.turnsExpectingSpeech +
                    if (classification.shouldTranscribe) 1L else 0L,
            )
        }
        // ⚠️ 降级项**必须**在**另一次** update 里刷新。
        //
        // 写在上面那个 lambda 里的话，`currentDegradations()` 读到的
        // `_debug.value` 是**更新前**的快照 —— 于是这一轮刚加上的计数
        // 在这一轮看不见，告警要晚一轮才出现。
        //
        // 这个坑在这个项目里已经踩过**三次**（前两次见
        // `currentDegradations()` 的注释，第三次就是这里：
        // 测试报的是「连着两轮没识别出内容必须说出来，实际：[]」——
        // 空列表，因为那两轮的计数压根没参与计算）。
        refreshDegradations()
        Logger.i(TAG) {
            "声音分类=${classification.speechClass} 置信度=${classification.confidence} " +
                "依据=${classification.reason}"
        }

        // 两条不调用 LLM 的理由，合成一个出口：
        //   没有识别文本 —— 没有什么可回应的，硬调一次只会换来一句牛头不对马嘴的话
        //   分类器认出不是说话 —— 咳嗽、碰撞、音乐、电视（方案 §62）
        //
        // ⚠️ 顺序与判据都不能反过来：`canTriggerResponse` 是**黑名单**，
        // 拿不准（UNKNOWN）时是放行的。见 ClassificationResult 的类注释 ——
        // 把孩子的说话误判成噪音（AI 不理他）比多回一句糟得多。
        if (childText.isBlank() || !classification.canTriggerResponse) {
            Logger.i(TAG) {
                "本轮不进入 Response Decision：" +
                    if (childText.isBlank()) "没有识别到文本" else "声音分类为 ${classification.speechClass}"
            }
            dispatch(ConversationEvent.AiResponseFinished) // Thinking -> Listening
            turnMutex.withLock { turnDetector.reset() }
            resetTurnScopedState()
            return
        }

        memory.recordChildUtterance(childText)
        appendTranscript(Role.CHILD, childText)

        // ── 边生成边说 ─────────────────────────────────────────────────────
        //
        // 句子一到位就交给 TTS，而不是等模型把整段写完 —— 孩子感知到的首字延迟
        // 因此少掉一整个「等模型写完」的时间。这是「像跟豆包说话」这件事上
        // 最实在的一步。
        //
        // ⚠️ 句子是在 provider 的回调里出来的，而那个回调**可能来自别的协程**
        // （自建后端那条路的增量来自 WebSocket 的收集协程）。
        // 「推进状态机 + 切 VAD 灵敏度 + 调 TTS」这一串必须有序，
        // 所以过一个队列、由**一条专用协程**消费 —— 跨协程共享的可变状态
        // 就只剩队列本身（[Channel] 是线程安全的）。
        //
        // 直接在回调里做的话，就是这个项目反复吃亏的那种写法：
        // 非挂起的回调里并发改状态，单线程单测全绿，真机上偶发错乱。
        val sentenceQueue = Channel<String>(Channel.UNLIMITED)

        /** 真正交给 TTS 的句子。**本轮的唯一真相** —— 见下面 `replyText`。 */
        val spoken = mutableListOf<String>()

        val speechJob = scope.launch {
            for (sentence in sentenceQueue) {
                val verdict = safetyFilter.checkOutput(sentence)
                val toSay = when (verdict) {
                    SafetyVerdict.Allow -> sentence
                    is SafetyVerdict.Replace -> verdict.safeText
                    is SafetyVerdict.Block -> null
                }

                if (toSay == null) {
                    val category = (verdict as? SafetyVerdict.Block)?.category
                    Logger.w(TAG) { "流式内容命中安全类别「${category?.label}」，立即停下" }
                    ttsEngine.stop()
                    break
                }

                if (spoken.isEmpty()) {
                    // 只有在还处于「正在想」的时候才开口。
                    //
                    // 孩子在我们想的时候又说话了 → 状态机已经离开 Thinking，
                    // 这一轮不该再出声（否则就是「孩子都打断了，AI 还在说」）。
                    if (_state.value !is ConversationState.Thinking) {
                        Logger.i(TAG) { "状态已是 ${_state.value}，这一轮的剩余内容不再出声" }
                        break
                    }
                    beginStreamedSpeech(toSay)
                } else {
                    ttsEngine.append(toSay)
                }
                spoken += toSay

                if (verdict is SafetyVerdict.Replace) {
                    // 已经换成安全话术了，后面那半句不再成立
                    ttsEngine.stop()
                    break
                }
            }
        }

        val decision = try {
            decideResponse(childText) { sentenceQueue.trySend(it) }
        } finally {
            // 关掉队列，消费者把剩下的句子说完就会退出。
            sentenceQueue.close()
        }

        // 等消费者说完再往下走 —— 不等的话下面读 `spoken` 会读到一半，
        // `replyText` 就少几句（而那是要记进对话历史的）。
        speechJob.join()

        // ⚠️ 无论走哪条路都要收尾。漏了它这一轮就永远不结束：
        // 要等 TTS 的兜底超时才收，而中间那段时间 AI 一直「在说话」，
        // 孩子说什么它都听不见。
        ttsEngine.endSpeech()

        // 「决定沉默」与「调用失败」必须分开 —— 见 [llmIssue] 的说明。
        llmIssue = when (val outcome = chatEngine.outcome.value) {
            is ChatOutcome.Failed ->
                "AI 回复失败：${outcome.error.toUserMessage()} —— " +
                    // 小节名写全（「设置」有十几节，只说「设置」等于没说）
                    "检查「设置 → AI 供应商」里的 API Key、账户余额与网络"
            else -> null
        }

        _debug.update {
            it.copy(
                chatProvider = chatEngine.name,
                chatContext = contextSummaryForDebug,
                chatAction = decision.label(),
                chatText = decision.text,
                chatOutcome = chatEngine.outcome.value.label(),
                chatLatencyMs = chatLatencyMs,
                chatFirstSentenceMs = chatFirstSentenceMs,
                chatTurns = it.chatTurns + 1,
                // ⚠️ 必须一起刷新 degradations。
                //
                // 上面刚把 [llmIssue] 设上，而它只在 `currentDegradations()` 里被读 ——
                // 不在这里刷新的话，那句话要等到**别的事件**（比如 ASR 状态变化）
                // 才顺带被推上去。也就是说用户可能在整场对话里都看不到它，
                // 而这正是这条提示存在的意义。
                // （这个疏漏是测试抓到的：`AI 调用失败时会说出来` 一开始红着。）
                degradations = currentDegradations(),
            )
        }

        val spokenText = spoken.joinToString("")
        val alreadySpeaking = spokenText.isNotBlank()

        // ⚠️ 说话之前先确认「这一轮还是我的」。
        //
        // 孩子可能在 LLM 往返的那一到几秒里又开口了 —— 那时状态机已经离开
        // `Thinking`（见 `ConversationReducer` 的 `SpeechStarted` 分支），
        // 而手里这份答案回答的是**上一个问题**。说出来就是答非所问，
        // 而且会盖住孩子正在说的那句话。
        //
        // 流式那条路（`alreadySpeaking`）不需要这个判断：音频已经在放了，
        // 状态本来就已经推进到 `PreparingResponse` / `Speaking`。
        if (!alreadySpeaking && _state.value !is ConversationState.Thinking) {
            Logger.i(TAG) {
                "状态已是 ${_state.value}（孩子又说了一句），这一轮的答案不再说出去"
            }
            dispatch(ConversationEvent.AiResponseFinished)
            turnMutex.withLock { turnDetector.reset() }
            resetTurnScopedState()
            return
        }

        if (decision is ResponseDecision.Silent && !alreadySpeaking) {
            // 方案 §27：孩子自言自语、或者上下文没有继续交流的必要时，保持沉默。
            Logger.i(TAG) { "本轮决定不回复，继续监听" }
            dispatch(ConversationEvent.AiResponseFinished) // Thinking -> Listening
            turnMutex.withLock { turnDetector.reset() }
            resetTurnScopedState()
            return
        }

        // ⚠️ 流式那条路**已经在第一句的时候**发过 `AiResponseStarted` 了 ——
        // 而且必须在那时发：状态机要进 PreparingResponse、VAD 要切到严格档。
        // 这里再发一次会让状态机收到一个不该有的迁移。
        if (!alreadySpeaking) {
            dispatch(ConversationEvent.AiResponseStarted) // Thinking -> PreparingResponse
        }

        // ⚠️ 记进对话历史的必须是**孩子真正听到的那段**。
        //
        // 流式那条路上 `decision.text` 可能和说出去的不一样：逐句安全过滤
        // 可能把某一句换成了安全话术（见上面 `speechJob` 里的 Replace 分支）。
        // 用 `decision.text` 的话，下一轮模型会看到一句孩子根本没听过的话，
        // 然后接着它往下说。
        val replyText = spokenText.ifBlank { decision.text.orEmpty() }

        memory.recordAiResponse(replyText)
        appendTranscript(Role.AI, replyText)

        if (replyText.isBlank() || ttsEngine.state.value is TtsState.Unavailable) {
            // 方案 §67：TTS 不可用时「显示文本」。这里没有屏幕可显示，
            // 但文本已经记进对话历史并显示在调试面板上，状态机也必须继续往下走 ——
            // 否则会话会永远卡在 PreparingResponse。
            Logger.i(TAG) { "TTS 不可用，本轮只记录文本（长度 ${replyText.length}）" }
            dispatch(ConversationEvent.AiResponseFinished) // PreparingResponse -> Listening
        } else if (!alreadySpeaking) {
            // 方案 §100 要求 7：**不等待播放结束**。
            // 状态机会通过 playbackEvents 收到 Started / Finished / Stopped。
            //
            // ⚠️ **必须在这里**就把 VAD 切到「AI 说话」的严格档，而不是等
            // `TtsPlaybackEvent.Started`（第一块音频到达）才切。
            //
            // 两者之间隔着整个 `Synthesizing` 阶段 —— 云端语音要等首块音频回来，
            // 实测可能几百毫秒到两秒。那段窗口里：
            // ```text
            // segmenter.aiSpeaking == false  → VAD 用**普通**门槛（100ms + 0.5）
            // ttsEngine.isSpeaking() == true → Synthesizing 也算「在说话」
            // ```
            // 于是**一个 100ms 的杂音就能把还没出声的回复取消掉**。
            // 真机反馈正是这个：「还没说话呢，旁边一有杂音，你马上被打断」。
            //
            // 流式那条路（`alreadySpeaking`）走的是 [beginStreamedSpeech]，
            // 同一件事在那里、在第一句到位的那一刻做。
            //
            // ⚠️ 这个「严格档」现在由 [startFloorCollector] 从状态机派生，
            // 不在这里手工置位 —— 见它的说明。
            // 上面那句 `dispatch(AiResponseStarted)` 已经让状态进了
            // `PreparingResponse`，门槛随之切到严格档。
            ttsSpeakStartedAtMs = Time.monotonicMs()
            ttsEngine.speak(replyText)
            // 一次 speak 就是完整的一轮，没有后续句子了。
            ttsEngine.endSpeech()
        }

        turnMutex.withLock { turnDetector.reset() }
        resetTurnScopedState()
    }

    /**
     * 流式的**第一句**到位时调用。
     *
     * 与上面那条非流式路径做的事完全一样，只是时机提前到了「第一句生成出来」——
     * 那时模型可能还在写第二句。所以：
     * ```text
     * 状态机   Thinking -> PreparingResponse   （提前）
     * VAD      切到「AI 说话」的严格档          （提前，见上面的长注释）
     * TTS      开始合成第一句                   （提前）
     * ```
     */
    private suspend fun beginStreamedSpeech(text: String) {
        // 这一句 `dispatch` 同时做了两件事：状态进 `PreparingResponse`，
        // 以及（经 [startFloorCollector]）把 VAD 切到「AI 说话」的严格档。
        dispatch(ConversationEvent.AiResponseStarted) // Thinking -> PreparingResponse
        ttsSpeakStartedAtMs = Time.monotonicMs()
        ttsEngine.speak(text)
    }

    /**
     * 请求一次决策。
     *
     * 方案 §84：决策失败绝不能让会话崩 —— 失败就安静地不说话，继续听。
     */
    private suspend fun decideResponse(
        childText: String,
        onSentence: (String) -> Unit,
    ): ResponseDecision = try {
        val context = memory.buildContext(
            sessionId = asrEngine.sessionId,
            currentText = childText,
        )
        // 顺手记下「这一轮到底送了什么上下文」。见 [contextSummaryForDebug] 的说明 ——
        // 不在这里记，界面上就永远看不到 `messages=` 是多少。
        contextSummaryForDebug = context.summaryForDebug

        // ⚠️ 计时包住 `decide` 本身，**不含**上面建上下文那几行
        // （那是纯内存操作，量进去只会稀释这个数字）。
        val startedAt = Time.monotonicMs()
        chatFirstSentenceMs = NO_FIRST_SENTENCE

        // ⚠️ 「第一句到了没有」必须用**独立的标志**，不能拿 `chatFirstSentenceMs`
        // 自己判断（写成 `if (chatFirstSentenceMs <= 0L)`）。
        //
        // 第一句若在同一个毫秒内到达（本机假 provider、或者服务端一次吐两句），
        // 算出来就是 0 —— 而 0 又表示「还没到」，于是**第二句会把第一句的时间覆盖掉**。
        // 表现是「首句 = 整段」，也就是「流式好像没生效」，而它其实生效了。
        //
        // 同一形状的坑这个项目已经踩过：分类器里「人声时长 0 表示不知道，不是很短」。
        // 数字类型的「哨兵值」和真实取值撞上时，一律改用独立标志。
        val firstSentenceSeen = AtomicBoolean(false)

        val decision = chatEngine.decide(context) { sentence ->
            if (firstSentenceSeen.compareAndSet(false, true)) {
                chatFirstSentenceMs = Time.monotonicMs() - startedAt
            }
            onSentence(sentence)
        }
        chatLatencyMs = Time.monotonicMs() - startedAt
        Logger.i(TAG) {
            "LLM 往返 ${chatLatencyMs}ms（方案 §57 目标 < 1500ms）" +
                if (chatFirstSentenceMs >= 0L) "，第一句 ${chatFirstSentenceMs}ms" else "，非流式"
        }
        decision
    } catch (cancellation: CancellationException) {
        // ⚠️ 取消必须**原样抛出**，不能和别的异常一起吞掉。
        //
        // 吞掉它的话，上层会以为「决策正常返回了 Silent」—— 于是继续往下
        // 写调试状态、加 `chatTurns`、清 `llmIssue`。
        // 一次被取消的调用就变成了面板上一个**不存在的回合**：
        // ```text
        // turns decided 涨了 1，但 chatText 是空的、outcome 是 Silent
        // ```
        // 而这正是这个项目最忌讳的那类信号：看起来有数据，其实在撒谎。
        throw cancellation
    } catch (t: Throwable) {
        Logger.e(TAG, t) { "Response Decision 失败，本轮不回复" }
        contextSummaryForDebug = "context failed"
        chatLatencyMs = 0L
        chatFirstSentenceMs = NO_FIRST_SENTENCE
        ResponseDecision.Silent
    }

    private fun ResponseDecision.label(): String = when (this) {
        ResponseDecision.Silent -> "SILENT"
        is ResponseDecision.Backchannel -> "BACKCHANNEL"
        is ResponseDecision.Question -> "QUESTION"
        is ResponseDecision.FullResponse -> "RESPONSE"
    }

    private fun ChatOutcome.label(): String = when (this) {
        ChatOutcome.Idle -> "Idle"
        ChatOutcome.Unavailable -> "Unavailable"
        is ChatOutcome.Decided -> "Decided(${action.name})"
        is ChatOutcome.Blocked -> "Blocked(${category.label})"
        is ChatOutcome.Failed -> "Failed: $message"
    }

    private fun stopWaitingTicker() {
        waitingJob?.cancel()
        waitingJob = null
    }

    private fun AsrState.label(): String = when (this) {
        AsrState.Idle -> "Idle"
        AsrState.Connecting -> "Connecting"
        AsrState.Ready -> "Ready"
        AsrState.NotConfigured -> "NotConfigured"
        is AsrState.Failed -> "Failed: $message"
    }

    private fun describeFormat(format: AudioFormat): String =
        "${format.sampleRateHz}Hz/${format.channelCount}ch/${format.encoding.bitDepth}bit"

    private companion object {
        const val TAG = "ConversationEngine"

        /** 对话记录的上限。屏幕上不可能展示几百条，内存也不该无限涨。 */
        private const val MAX_TRANSCRIPT_MESSAGES = 60

        /** 等待心跳周期。 */
        const val WAITING_TICK_MS = 100L

        /**
         * 帧级遥测的写入节流间隔。
         *
         * 一个 VAD 帧是 32ms，也就是**每秒三十多次**更新调试状态。
         * 那个状态带 `List`、Compose 判它不稳定 → 拿它当参数的界面不可跳过 →
         * 整个对话页每帧重组 → 音频消费端跟不上 → 丢块（孩子说的话漏字）。
         *
         * 150ms（约 6.7Hz）是刻意的：面板上那些数字是给人看的，
         * 6.7Hz 已经完全够「看起来在动」；而**状态跳变仍然是立即写的**
         * （见 `flushFrameTelemetry`），所以「什么时候开始说话」这类关键
         * 迁移一点都不会慢。
         */
        private const val FRAME_TELEMETRY_FLUSH_MS = 150L

        // -------------------------------------------------------------------
        // 伪双工（2026-09-18）
        //
        // 那三个判定值（PENDING / INTERRUPT / IGNORE）**不在这里** ——
        // 它们在 `ConversationDebugState.kt` 里，因为调试面板与测试
        // 都要按它们断言/显示，而放在这个私有 companion 里谁也拿不到，
        // 结果是各写一份字面量，改一处就静默对不上。
        // -------------------------------------------------------------------
    }
}

/**
 * 丢多少块音频才值得打扰用户。
 *
 * 偶发的 1~2 块（GC、调度抖动）不值得报警，而连续丢 20 块已经足够丢掉好几个字了。
 *
 * ⚠️ 阈值是**块数**，不是毫秒 —— 换算出来的毫秒取决于采集器真实的块长
 * （见 [io.github.rockbenben.kidsai.audio.AudioRecorder.chunkDurationMs]）。
 * 这里原来写着「20 块 = 400ms」，那是按 20ms 一块算的；块长一改它就不对了。
 * **数字不抄在这里。**
 */
private const val DROPPED_CHUNKS_ALARM = 20L

/**
 * 音频丢块的提示；没到阈值返回 null。
 *
 * ## 为什么必须说出来
 *
 * 音频被丢掉时，**孩子说的话根本没有进到识别里** —— 表现是「识别得不对」或
 * 「漏字」，而用户会以为是模型不行。真相是设备跟不上，两条路的排查方向完全不同。
 *
 * 这个提示以前永远不会出现：计数器本身是坏的（见 `AudioChunkBus`）。
 * 一个永远显示 0 的健康指标比没有指标更糟 —— 它是一句假保证。
 *
 * 抽成纯函数是为了能被测试覆盖：文案里要有**数字**（可信）和**出路**（可照做）。
 *
 * @param chunkMs **采集器实际用的**块长。⚠️ 它必须来自
 *   [io.github.rockbenben.kidsai.audio.AudioRecorder.chunkDurationMs]，不能来自某个配置里的
 *   另一个 20 —— 否则用户看到的「约 M 毫秒」是假的（见那个属性的说明）。
 */
internal fun audioDropMessage(droppedChunks: Long, chunkMs: Int): String? {
    if (droppedChunks < DROPPED_CHUNKS_ALARM) return null
    val approxMs = droppedChunks * chunkMs
    return "设备有点跟不上：本次对话已经丢掉 $droppedChunks 块音频（约 ${approxMs}ms）—— " +
        "孩子说的话可能会漏字。关掉一些后台应用可能有用。"
}

/**
 * 「说了话但一个字都没识别出来」的提示；还没到阈值返回 null。
 *
 * ## 为什么值得单独说
 *
 * `childText.isBlank()` 那条分支的注释写的是「疑似噪音」，然后**静默跳过**。
 * 但「没有识别文本」有两种原因：
 * ```text
 * 真的是噪音（咳嗽、碰撞、电视声）   → 跳过是对的，用户不需要知道
 * 孩子说了话，只是没被识别出来       → 跳过是对的，但用户**需要**知道
 * ```
 * 后者正是「文字识别怎么也没成功」这个抱怨的来源，而它原来没有任何提示 ——
 * 用户只能猜是自己哪里配错了。
 *
 * 用「≥ [NO_RECOGNITION_ALARM_TURNS] 轮」而不是「1 轮」：偶尔一次没识别出来很正常
 * （说得太轻、环境吵），每次都报会让横幅变成背景噪音，用户很快就学会忽略它。
 *
 * @param turnsCompleted **真的有人说话**的轮数（`turnsExpectingSpeech`）。
 *   ⚠️ 不是 `turnCompletedCount` —— 后者把「一声咳嗽也算一轮」计进去，
 *   会让安静房间里说话很轻的孩子看到「已经识别到 3 次说话」而其实只说了一次。
 *   归错因的提示比没有提示更糟：它把人引去查错的方向。
 * @param asrResults 收到的识别结果条数
 */
internal fun noRecognitionMessage(turnsCompleted: Long, asrResults: Long): String? {
    if (turnsCompleted < NO_RECOGNITION_ALARM_TURNS || asrResults > 0) return null
    return "已经识别到 $turnsCompleted 次说话，但一次都没识别出内容 —— " +
        "可能是离麦克风太远、环境太吵，或者当前识别模型不适合孩子的语音。" +
        // ⚠️ 只说「可能是……」是不够的 —— 那是**归因**，不是**出路**。
        //
        // 真机反馈「本机的语音识别不断提示有错漏」说的就是这一条：它一直挂着、
        // 数字一直涨，而用户不知道该做什么。而这个 App 恰好有一条现成的出路
        // （换云端供应商），提示里不写，用户就只能忍着。
        // 同族：`ttsFallbackIssue` 里那句「检查「设置 → 语音合成」里的 API Key 与模型名」。
        "可以在「设置 → 语音识别」里换一家云端供应商（填自己的密钥），中文会准很多"
}

/** 连着一轮没识别出来还不报；见 [noRecognitionMessage]。 */
private const val NO_RECOGNITION_ALARM_TURNS = 2L

/**
 * 语音合成不可用的提示；可用时返回 null。
 *
 * ## 为什么必须说出来
 *
 * TTS 不可用时引擎的处理是：记下文本、跳过播放、让状态机继续走
 * （方案 §67 的「显示文本」）。**行为是对的，但它一声不响** ——
 * 于是孩子说完话、AI 的回复只出现在屏幕上，而**一点声音都没有**。
 *
 * 而这在 BYO-key 模式下很容易发生：那时 AI 的声音完全依赖设备本地的 TTS，
 * 而部分定制 ROM 没有装中文语音包。
 *
 * 原来只有「TTS 设为只用云端但没配后端」这一种情况会提示，这一种不会。
 */
internal fun ttsUnavailableMessage(state: io.github.rockbenben.kidsai.tts.TtsState): String? =
    if (state is io.github.rockbenben.kidsai.tts.TtsState.Unavailable) {
        "语音合成不可用 —— AI 说的话只会显示在屏幕上，没有声音。" +
            "检查系统是否装了中文语音包，或在「设置 → 语音合成」里换一种引擎"
    } else {
        null
    }
