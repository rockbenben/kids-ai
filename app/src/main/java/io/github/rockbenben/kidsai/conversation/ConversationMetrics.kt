package io.github.rockbenben.kidsai.conversation

/**
 * 会话质量指标（方案 §58 / §59 / §102）。
 *
 * 这三个数字比「ASR 准确率」更能说明这个产品到底好不好用 ——
 * 方案 §58 说得很直接：
 *
 * > `false_turn_end_rate` 这个指标比普通 ASR accuracy 更重要。
 *
 * 因为用户感知到的失败不是「字识别错了」，而是「我还没说完它就抢话了」。
 */
data class ConversationMetrics(

    /**
     * 最近一次打断的耗时：从 VAD 判定「孩子开口了」到 TTS 真正静音。
     *
     * 目标 < [bargeInBudgetMs]（方案 §63）。
     *
     * 注意口径：这里测的是**从检测到语音那一刻起**我们要花多久让 AI 闭嘴，
     * 也就是我们自己能控制的那一段。孩子「实际开口」到「VAD 确认」之间
     * 还有 minSpeechMs 的确认窗口（默认 100ms），那部分由 VAD 决定，
     * 不在这个数字里 —— 否则会把两件事混在一起，出了问题也不知道该改哪一层。
     */
    val lastBargeInLatencyMs: Long = 0,

    /** 打断总次数。 */
    val bargeInCount: Long = 0,

    /** 打断预算（方案 §63）。 */
    val bargeInBudgetMs: Long = ConversationConfig.DEFAULT_INTERRUPT_BUDGET_MS,

    /**
     * 最近一次 `speech_to_response_ms`（方案 §58）：
     * 孩子最后一个有效语音 → AI 第一个可听见的声音。
     *
     * 方案 §57 的最终目标是 < 2s，理想 ~1s。
     */
    val lastSpeechToResponseMs: Long = 0,

    /** 已经测量过响应延迟的轮数。 */
    val responseLatencySamples: Long = 0,

    /** AI 开口的轮数。 */
    val spokenTurns: Long = 0,

    /**
     * AI 开口之后又被孩子打断的轮数。
     *
     * 这是 [falseTurnEndRate] 的分子：如果 AI 一开口孩子就打断，
     * 大概率是这一轮**结束得太早**了（孩子其实还没说完）。
     */
    val interruptedTurns: Long = 0,
) {

    /**
     * 错误抢话率的代理指标（方案 §58 的 `false_turn_end_rate`）。
     *
     * 说明：真值需要知道「孩子本来还想说什么」，线上拿不到。
     * 所以这里用「AI 开口后被打断的比例」作为代理 ——
     * 它会把「孩子就是不同意 AI 说的话」也算进去，是个上界。
     * 但作为**趋势指标**足够有用：这个数字突然变大，一定是 turn 判定的阈值太激进了。
     */
    val falseTurnEndRate: Float
        get() = if (spokenTurns == 0L) 0f else interruptedTurns.toFloat() / spokenTurns.toFloat()

    /** 最近一次打断是否在预算内。没测过时不算「在预算内」。 */
    val bargeInWithinBudget: Boolean
        get() = bargeInCount > 0 && lastBargeInLatencyMs in 0..bargeInBudgetMs

}

/**
 * 指标采集器。
 *
 * 单独抽出来是为了能脱离引擎单测 —— 这些数字的计算口径一旦搞错，
 * 后面所有「优化」都会建立在错的基准上。
 *
 * **线程安全**（方案 §104 第 15 项）：写入来自两个不同的协程 ——
 * 打断延迟由音频管道记录，响应延迟与轮数由 TTS 收集器记录。
 * 字段是普通 `var`，不加同步就会丢更新（而且 `Long` 还可能读到撕裂值）。
 * 这里操作都很短，用 `@Synchronized` 串行化即可，不需要更重的手段。
 */
class ConversationMetricsRecorder(
    private val bargeInBudgetMs: Long = ConversationConfig.DEFAULT_INTERRUPT_BUDGET_MS,
) {

    private var lastBargeInLatencyMs: Long = 0
    private var bargeInCount: Long = 0
    private var lastSpeechToResponseMs: Long = 0
    private var responseLatencySamples: Long = 0
    private var spokenTurns: Long = 0
    private var interruptedTurns: Long = 0

    /**
     * 记录一次打断。
     *
     * **0ms 是有效结果，不是异常** —— 它说明我们在同一毫秒内就让 AI 静音了，
     * 这正是最理想的情况。只有负数（时钟异常）才需要丢弃。
     */
    @Synchronized
    fun recordBargeIn(latencyMs: Long) {
        if (latencyMs < 0) return
        lastBargeInLatencyMs = latencyMs
        bargeInCount++
    }

    /** 记录一次「孩子说完 → AI 开口」。 */
    @Synchronized
    fun recordSpeechToResponse(latencyMs: Long) {
        if (latencyMs < 0) return
        lastSpeechToResponseMs = latencyMs
        responseLatencySamples++
    }

    /** AI 开始说话了。 */
    @Synchronized
    fun recordSpokenTurn() {
        spokenTurns++
    }

    /** AI 开口之后被孩子打断了。 */
    @Synchronized
    fun recordInterruptedTurn() {
        interruptedTurns++
    }

    @Synchronized
    fun snapshot(): ConversationMetrics = ConversationMetrics(
        lastBargeInLatencyMs = lastBargeInLatencyMs,
        bargeInCount = bargeInCount,
        bargeInBudgetMs = bargeInBudgetMs,
        lastSpeechToResponseMs = lastSpeechToResponseMs,
        responseLatencySamples = responseLatencySamples,
        spokenTurns = spokenTurns,
        interruptedTurns = interruptedTurns,
    )

    @Synchronized
    fun reset() {
        lastBargeInLatencyMs = 0
        bargeInCount = 0
        lastSpeechToResponseMs = 0
        responseLatencySamples = 0
        spokenTurns = 0
        interruptedTurns = 0
    }
}
