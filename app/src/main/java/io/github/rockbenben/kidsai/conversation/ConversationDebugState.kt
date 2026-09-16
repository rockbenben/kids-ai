package io.github.rockbenben.kidsai.conversation

/**
 * 「这一轮没有走流式」的哨兵值。
 *
 * ⚠️ **不要用 0** —— 首句真的可能在同一个毫秒内到位，那时 0 是一个
 * **真实的测量值**。见 [ConversationDebugState.chatFirstSentenceMs] 的说明。
 */
internal const val NO_FIRST_SENTENCE = -1L

/**
 * 伪双工：一次插话的判定还没做（AI 还在出声，正在等识别结果）。
 *
 * ## 这三个值为什么在这里，而不是在引擎的私有 companion 里
 *
 * 它们进 [ConversationDebugState.bargeInDecision]，而**调试面板与测试
 * 都要按它们断言**。放在引擎的 `private companion object` 里谁也拿不到 ——
 * 结果是每一处各写一份字面量，改一处就静默对不上
 * （这个项目已经吃过好几次「同一个数字两份表述」的亏）。
 */
internal const val BARGE_IN_PENDING = "PENDING"

/** 伪双工：有实质内容 → 停下来接这一轮。 */
internal const val BARGE_IN_INTERRUPT = "INTERRUPT"

/**
 * 伪双工：填充词 / 噪音 → 让 AI 把这一句说完，这一小段不算一轮。
 *
 * ⚠️ 它是**正常结果**，不是故障 —— 见 [BargeInJudge] 的类注释。
 */
internal const val BARGE_IN_IGNORE = "IGNORE"

/**
 * 调试面板数据（方案 §86）。
 *
 * 关于隐私（方案 §56）：**日志里永远不写识别文本**，只写长度与耗时。
 * 但调试面板是「开发者在自己设备上主动打开」的界面（方案 §86 / §97 都要求显示
 * partial / final transcript），所以这里会带上文本——它只存在于内存与屏幕上，
 * 不会被写进日志、不会被上传。
 */
data class ConversationDebugState(

    val state: ConversationState = ConversationState.Idle,

    /** 麦克风输入电平 0~100。用于确认「到底有没有收到声音」。 */
    val inputLevelPercent: Int = 0,

    /** 被丢弃的音频块数量。持续 > 0 说明下游处理不过来。 */
    val droppedChunks: Long = 0,

    /** 采集格式描述，例如 `16000Hz/1ch/16bit`。 */
    val audioFormat: String = "",

    /**
     * 麦克风实际用上的**音源**（`VOICE_RECOGNITION` / `MIC` / `VOICE_COMMUNICATION`）。
     *
     * ## 为什么必须在界面上看得见
     *
     * 不同音源的平台处理完全不同：`VOICE_COMMUNICATION` 带 AEC + AGC + NS，
     * 另两个不带。而两类抱怨都要先知道「这台设备上到底用的是哪个音源」：
     * ```text
     * 「AI 说话时老被打断」   → 可能是 AEC 没生效，AI 自己的声音被收了进去
     * 「识别质量差一点」      → 可能是音源的降噪/增益处理不同
     * ```
     * 空串 = 还没开始采集。
     */
    val audioSource: String = "",

    /**
     * 平台**回声消除**是否真的挂上了。
     *
     * ⚠️ 这是「生效了没有」，不是「我们请求了没有」——
     * `AcousticEchoCanceler` 有三种静默失败的方式（设备不支持 / `create` 返回 null /
     * `enabled = true` 没生效），而它们的后果完全一样：
     * ```text
     * AI 自己的声音被麦克风收进去 → VAD 判成「孩子在说话」
     * → 超过 aiSpeakingMs 门槛就触发 barge-in → **AI 把自己打断**
     * ```
     * 症状与「孩子插话」一模一样，而 `metrics.interruptedTurns` 那个百分比
     * 会给出第一个线索：**接近 100% 就不是孩子在插话，是自我回声。**
     */
    val audioEchoCancelled: Boolean = false,

    /**
     * 设备**实际给出**的采样率；0 = 还没开始采集。
     *
     * 与 [audioFormat] 里那个「请求的 16kHz」分开显示：少数设备会忽略请求
     * 而给别的值，且不报错。实现会按实际采样率读、再重采样回来，
     * 所以功能仍然正常 —— 但「识别质量差一点」时这是唯一的线索。
     */
    val audioActualSampleRateHz: Int = 0,

    /** 音频块时长。 */
    val chunkMs: Int = 0,

    /** 已处理的事件数，方便确认状态机在推进。 */
    val eventsProcessed: Long = 0,

    /** 最近一次错误。 */
    val lastError: String? = null,

    // -----------------------------------------------------------------------
    // VAD（方案 §86 的 VAD 一栏）
    // -----------------------------------------------------------------------

    /** 当前实际使用的 VAD 实现：`silero` / `energy` / `noop`。 */
    val vadProvider: String = "",

    /** VAD 对**当前这一帧**的判断。 */
    val vadSpeech: Boolean = false,

    /** VAD 置信度 0~1（Silero 输出的是语音概率）。 */
    val vadConfidence: Float = 0f,

    /** 已经处理过的 VAD 帧数。 */
    val vadFrames: Long = 0,

    /** 滞回之后，当前是否处于一段人声之中。 */
    val vadSegmentActive: Boolean = false,

    /** 当前这段人声里已经连续静音了多久。 */
    val vadSilenceMs: Long = 0,

    // -----------------------------------------------------------------------
    // ASR（方案 §86 / §97 的 ASR 一栏）
    // -----------------------------------------------------------------------

    /** ASR 实现名，例如 `remote` / `disabled`。 */
    val asrProvider: String = "",

    /** 人可读的 ASR 状态：`Idle` / `Connecting` / `Ready` / `NotConfigured` / `Failed`。 */
    val asrState: String = "",

    /** 当前这一轮的 partial 文本（还会变）。 */
    val asrPartialText: String? = null,

    /** 当前这一轮最新的 final 文本。 */
    val asrFinalText: String? = null,

    /**
     * 最近一次识别结果的置信度。
     *
     * **null 表示这条路给不出置信度**（不是「置信度很低」）——
     * 直连云端的转写接口不返回它，本机识别的中间结果也没有。
     * 面板上显示成「-」而不是 0.000，免得一个编出来的数字被当成测量结果。
     */
    val asrConfidence: Float? = null,

    /** 已收到的识别结果条数。 */
    val asrResults: Long = 0,

    /** 已送往 ASR 的音频字节数。用来确认「音频到底有没有出去」。 */
    val asrAudioBytesSent: Long = 0,

    /** 最近一次识别结果的往返耗时（毫秒）。 */
    val asrLatencyMs: Long = 0,

    // -----------------------------------------------------------------------
    // Turn 判定（方案 §86 的 TURN 一栏）—— 项目最核心的判断
    // -----------------------------------------------------------------------

    /** 最近一次判定：`WAIT` / `POSSIBLE_END` / `END`。 */
    val turnDecision: String = "",

    /** 判定依据：`SHORT_SILENCE` / `SEMANTIC_INCOMPLETE` / `SEMANTIC_COMPLETE` … */
    val turnReason: String = "",

    /** 判定时的累计静音时长。 */
    val turnSilenceMs: Long = 0,

    /** 本次实际使用的等待上限（会随孩子的说话节奏自适应）。 */
    val turnEffectiveTimeoutMs: Long = 0,

    /** 孩子在句子中间最长的一次停顿，用于自适应等待。 */
    val turnLongestContinuationPauseMs: Long = 0,

    /** 语义完整性判断：是否完整。 */
    val turnSemanticComplete: Boolean = false,

    /** 语义完整性判断：置信度。低于阈值说明规则也拿不准。 */
    val turnSemanticConfidence: Float = 0f,

    /** 语义完整性判断的依据（自然语言，便于排查「AI 为什么抢话」）。 */
    val turnSemanticReason: String = "",

    /** 已经确认结束的轮数。 */
    val turnCompletedCount: Long = 0,

    /**
     * 实时语音模式下用的是哪一家（形如 `realtime:gpt-realtime-2.1`）。
     *
     * **批式模式下是空串。**
     *
     * 为什么值得单独一个字段而不是复用 `chatProvider`：实时模式下
     * **没有**「对话模型 / 识别模型 / 合成模型」这三个东西 ——
     * 只有一条全双工的连接。硬塞进 `chatProvider` 的话，调试面板上会显示
     * 「chat provider: realtime:xxx」而 `asr provider` 是空的，
     * 看起来像「识别没配好」，而其实识别也在那条连接里。
     */
    val realtimeProvider: String = "",

    /**
     * 已经结束的轮数里，**听起来像是有人在说话**的那些。
     *
     * ## 为什么不能直接用 [turnCompletedCount]
     *
     * 「已经识别到 N 次说话，但一次都没识别出内容」这条告警的用途是
     * 「孩子说了话却识别不出来」—— 它的分母必须是**真的有人说话**的轮数。
     * 用 [turnCompletedCount] 的话，一声咳嗽、一次关门都会算进去，
     * 于是安静房间里那个说话很轻的孩子会看到一条**归错因**的告警：
     * 提示说「已经识别到 3 次说话」，而他其实只说了 1 次。
     *
     * 判据用的是 `ClassificationResult.shouldTranscribe` —— 「这段声音值不值得
     * 当成人声处理」。噪声、咳嗽、音乐、电视不算。
     */
    val turnsExpectingSpeech: Long = 0,

    // -----------------------------------------------------------------------
    // Response Decision（方案 §86 的 LLM 一栏）
    // -----------------------------------------------------------------------

    /** LLM 实现名：`remote` / `mock`。 */
    val chatProvider: String = "",

    /**
     * 这一轮**送给模型的上下文摘要**（不含文本本身）：
     * `messages=4 textLength=12 summary=none`。
     *
     * 为什么值得单独一行：方案 §32 要求「不要无限发送聊天历史」，
     * 而这句话能不能成立，只有看得见 `messages=` 才知道 ——
     * 它一直是 0 的话，说明历史根本没接上，而那正是「AI 怎么不记得
     * 我们刚才聊的」的根因。
     *
     * `summary=none` 是**当前的正常值**：长期摘要还没实现（见
     * [io.github.rockbenben.kidsai.ai.ConversationContext] 里 §32 那一段）。
     * 把它显示出来是刻意的 —— 缺口在界面上看得见，比只写在注释里强。
     */
    val chatContext: String = "",

    /** 本轮决策：`SILENT` / `BACKCHANNEL` / `QUESTION` / `RESPONSE`。 */
    val chatAction: String = "",

    /** 本轮决定要说的话。`SILENT` 时为 null。 */
    val chatText: String? = null,

    /** 决策过程结果：`Decided(...)` / `Blocked(...)` / `Failed: ...`。 */
    val chatOutcome: String = "",

    /**
     * 这一轮 LLM 往返耗时（毫秒）。
     *
     * ## 为什么必须有它
     *
     * 「孩子说完 → AI 开口」这条链上有四段，之前**只有三段看得见**：
     * ```text
     * 静音等待     turnSilenceMs        （用户设的「等多久」）
     * 语音识别     asrLatencyMs
     * LLM 往返     ← 之前没有任何地方在量它
     * 语音首块     ttsFirstAudioMs
     * 合计         metrics.lastSpeechToResponseMs
     * ```
     * 真机反馈「感觉每次问你都要等」时，我只能靠推算说「大概是 LLM 那段」——
     * 而**猜一个瓶颈和量一个瓶颈是两件事**。用户拿诊断信息来的时候，
     * 这一行会直接指出该优化哪一段。
     */
    val chatLatencyMs: Long = 0,

    /**
     * 这一轮**第一句**回复多久到位（毫秒）。
     *
     * ⚠️ [NO_FIRST_SENTENCE]（-1）表示**这一轮没走流式** ——
     * **不要用 0 表示「没有」**：首句真的可能在同一个毫秒内到位
     * （本机假 provider、或者服务端一次吐两句），那时 0 是一个**真实的测量值**。
     * 拿 0 当哨兵的话，界面上会把它显示成「-」，也就是
     * 「流式没生效」—— 而它其实生效得不能再快了。
     * （同一形状的坑：分类器里「人声时长 0 表示不知道，不是很短」。）
     *
     * ## 为什么要和 [chatLatencyMs] 分开量
     *
     * 流式之后这两个数字回答的是**不同的问题**：
     * ```text
     * chatLatencyMs        整段写完花了多久     → 决定「这一轮总共多长」
     * chatFirstSentenceMs  第一句多久到位       → 决定「孩子多久听到声音」
     * ```
     * 孩子感知到的「它回我快不快」只看后者。只留前者的后果是：
     * 流式优化做了半天，界面上那个数字一点没变，于是没人知道它生效了没有 ——
     * 这正是「算出来了不等于送到界面了」的另一种形态。
     */
    val chatFirstSentenceMs: Long = NO_FIRST_SENTENCE,

    /** 已经做过的决策轮数。 */
    val chatTurns: Long = 0,

    /**
     * 本轮的声音分类结果（方案 §16）。
     *
     * ## 为什么必须显示出来
     *
     * 「AI 没理我」有两种完全不同的原因，而它们在界面上长得一模一样：
     * ```text
     * SILENT    它**决定**不说话（孩子自言自语，方案 §27）—— 正常
     * COUGH     这一段被判成咳嗽/噪音，压根没走到决策那一步   —— 也是正常
     * ```
     * 不看这一行的话，两种都只能猜。而且它正是**排查分类器判错**的唯一入口 ——
     * 分类器判错时孩子会「说了话但 AI 不理」，没有这一行就完全无从下手。
     *
     * 空字符串表示这一轮还没分类过（会话刚开始、或者上一轮是别的原因结束的）。
     */
    val speechClass: String = "",

    /** 分类的依据（一句话）。与 [speechClass] 一起看。 */
    val speechClassReason: String = "",

    // -----------------------------------------------------------------------
    // TTS（方案 §86 的 TTS 一栏）
    // -----------------------------------------------------------------------

    /** TTS 实现名：`remote+android-local` / `disabled`。 */
    val ttsProvider: String = "",

    /**
     * **这一轮实际说话的那一家**（如 `direct:openai · gpt-4o-mini-tts`）。
     *
     * 与 [ttsProvider] 的区别：那是**装配时**拼出来的候选清单，
     * 这是**这一轮真的用了谁**。两者会在降级时不一致 ——
     * 而那个不一致正是要看见的东西：
     * ```text
     * ttsProvider      remote+direct:openai+android-local   ← 装了三条路
     * ttsProviderUsed  android-local                        ← 实际用的是本机
     * ```
     * 只看得见前者的话，「我配了云端怎么还是机械音」永远查不出来。
     */
    val ttsProviderUsed: String = "",

    /** 人可读的 TTS 状态：`Idle` / `Synthesizing` / `Speaking` / `Unavailable` / `Failed: ...`。 */
    val ttsState: String = "",

    /**
     * 首块音频延迟（毫秒）。
     *
     * 方案 §57 的目标是 < 700ms。这是「孩子说完 → AI 开始发声」里最可控的一段，
     * 也是优化时第一个要看的数字。
     */
    val ttsFirstAudioMs: Long = 0,

    /** 已经播报过的轮数。 */
    val ttsTurns: Long = 0,

    /**
     * 音频子系统当前模式（方案 §37）：`LISTENING` / `CHILD_SPEAKING` /
     * `AI_SPEAKING` / `INTERRUPTED`。
     */
    val audioMode: String = "",

    /**
     * 会话质量指标（方案 §58 / §59 / §102）。
     *
     * 这三个数字比「ASR 准确率」更能说明产品好不好用：
     * 用户感知到的失败不是「字识别错了」，而是「我还没说完它就抢话了」。
     */
    val metrics: ConversationMetrics = ConversationMetrics(),

    // -----------------------------------------------------------------------
    // 伪双工（2026-09-18）
    //
    // 「AI 说话期间孩子开口了，该不该停下来」——判据是**孩子说了什么**，
    // 而不是「他说了多久」。这三个字段是那条判据唯一的观察窗口：
    // 没有它们的话，「为什么它又被打断了 / 为什么它不理我」
    // 在界面上完全看不出来，只能靠猜。
    // -----------------------------------------------------------------------

    /**
     * 最近一次插话的判定：
     * ```text
     * ""          还没发生过
     * PENDING     AI 还在说，正在等识别结果
     * INTERRUPT   有实质内容 → 停
     * IGNORE      填充词 / 噪音 → 让 AI 说完，这一小段不算一轮
     * ```
     *
     * ⚠️ `IGNORE` 是**正常结果**，不是错误 —— 见
     * [io.github.rockbenben.kidsai.conversation.BargeInJudge] 的类注释。
     */
    val bargeInDecision: String = "",

    /** 上面那个判定的依据（含被判定的文本）。 */
    val bargeInReason: String = "",

    /**
     * 被**忽略**掉的插话次数（判成填充词或噪音，AI 没有停）。
     *
     * 它和 `metrics.bargeInCount`（真的停了）是一对：两个数字一起看，
     * 才知道伪双工到底有没有在起作用。
     * ```text
     * ignored 一直是 0 → 判据没生效（或者孩子真的每次都在打断）
     * ignored 很多     → AI 被杂音/附和打断的次数被挡下来了
     * ```
     * ⚠️ 刻意**不放进 [ConversationMetrics]**：那个类是上报给后端的
     * 固定 schema（见 `MessageProtocol.metricsReport`），加字段要同时改
     * 后端的白名单与聚合，而这两个数是**排查用**的，不是会话质量指标。
     */
    val ignoredBargeInCount: Long = 0,

    // -----------------------------------------------------------------------
    // 当前生效的用户设置（方案 §71）
    //
    // 显示出来的意义：设置页改了之后，这里必须跟着变。
    // 否则「改了没用」这种问题只能靠猜。
    // -----------------------------------------------------------------------

    /** 孩子说完之后等多久。 */
    val settingsWaitMs: Long = 0,

    /** 语速。 */
    val settingsSpeechRate: Float = 0f,

    /** 年龄段。 */
    val settingsAgeGroup: String = "",

    /** 回复长度偏好。 */
    val settingsResponseLength: String = "",

    /** 是否保存对话历史。 */
    val settingsSaveHistory: Boolean = true,

    /**
     * 当前所有「降级项」—— 本该正常工作、实际退而求其次的地方。
     *
     * 为空表示全部按预期工作。**非空时必须让用户看到**：
     * 这些都是「还能跑但更差」的情况，不报出来就没人会发现。
     */
    val degradations: List<String> = emptyList(),
) {

    /** 给 Debug 面板直接用的一行摘要。 */
    val vadSummary: String
        get() = if (vadSpeech) "SPEECH" else "SILENCE"
}
