package io.github.rockbenben.kidsai.turn

/**
 * Turn 判定的时序配置（方案 §21）。
 *
 * 这里的每个数字都直接决定「AI 会不会抢话」。
 *
 * ## ⚠️ 「刻意更耐心」这个取舍 2026-09-18 被推翻了
 *
 * 这里原来写着：
 * > 儿童场景的默认值刻意比普通语音助手**更耐心**：
 * > 普通助手常用 700~800ms 静音判定，本项目默认 1800ms。
 *
 * 而真机反馈是：
 * > 不要总是等着，就等个 n 秒之后才弄……希望跟豆包对话一样快。
 *
 * 所以基础等待已经缩到**和普通语音助手同一个量级**，防抢话的职责随之从
 * 「等得久」转给了 [DefaultTurnDetector] 的语义判定与自适应等待。
 * **定时器不该承担语义判断的职责。**
 *
 * ⚠️ 同一段话在 `ConversationConfig` 里**早就改过了**，而**这里 ——
 * 默认值的真正主人 —— 一直没改**：读这个类的人会以为默认还是 1800ms。
 * 这是本项目反复吃亏的形状：**一条规矩只在它第一次出现的地方落实，等于没有这条规矩。**
 *
 * ## 时间轴（数字见下面各字段，**刻意不抄在这里**）
 *
 * ```text
 * 0 ── shortSilenceMs ── baseSilenceTimeoutMs ── maxContinuationWaitMs
 *   什么都不做          可能结束                 结合语义判断         兜底结束
 *   （换气 / 想词）     （进入等待）             WAIT 或 END         （避免永远沉默）
 * ```
 *
 * ⚠️ 这一段原来写死了「700ms / 1800ms / 4000ms」，而三个默认值后来都改过。
 * **凡是手抄进注释的数字都会腐烂** —— 要改就直接改字段，别在注释里再抄一遍。
 */
data class TurnConfig(

    /**
     * 短静音阈值（方案 §21）。
     * 低于它**完全不处理**——孩子正常换气、想词都会造成这种级别的停顿。
     */
    val shortSilenceMs: Long = 500,

    /**
     * 儿童模式的基础等待时间（方案 §21）。
     * 超过它才真正开始用语义完整性做判断。
     */
    val baseSilenceTimeoutMs: Long = 800,

    /**
     * 语义明显未完成时的兜底上限。
     * 等这么久还没等到后半句，就按「说完了」处理，避免 AI 永远沉默（方案 §66）。
     */
    val maxContinuationWaitMs: Long = 3_000,

    /**
     * 自适应等待的下限。等于 [baseSilenceTimeoutMs]，也就是「只延长、不缩短」。
     */
    val minAdaptiveWaitMs: Long = 800,

    /**
     * 规则判断「未完成」的置信度门槛。
     *
     * 低于它说明规则也拿不准。拿不准时**不会立刻结束这一轮** ——
     * 而是再等 [uncertainExtraWaitMs]（见那里的说明）。
     */
    val incompleteConfidenceThreshold: Float = 0.7f,


    /**
     * 为了等**最终**识别结果，最多额外等多久（从孩子最后一个字算起）。
     *
     * ## 为什么需要它
     *
     * 云端识别的中途结果（partial）和最终结果（final）之间隔着一次网络往返。
     * 而回合等待现在只有 [baseSilenceTimeoutMs]（800ms）——
     * 那次往返（约 300~800ms）加上 VAD 的滞回窗口（700ms）之后，
     * **最终结果很可能还没回来，回合就该结束了**。
     *
     * 不等的话，AI 会拿着半截 partial 去回答（答非所问），
     * 或者什么都没拿到（不理我）—— 而日志里每一段识别都是对的。
     *
     * ## 为什么是 1500 而不是「一直等」
     *
     * 上限之外还有两种情况必须兜住：
     * ```text
     * 识别服务挂了 / 超时   → 不能永远等，到点按「没文本」处理，
     *                        由「说了话却没识别出内容」那条告警告诉用户
     * 这家不发 final       → 同上（虽然目前三条路都发）
     * ```
     * 1500ms 覆盖了「滞回 700 + 一次正常的网络往返」，再慢就该当故障处理了。
     */
    val waitingFinalAsrMaxMs: Long = 1_500,

    /**
     * 规则拿不准时，**额外**再等多久。
     *
     * ## 为什么不是「拿不准就按说完了处理」
     *
     * 这里原来写的是「与其让孩子干等，不如按说完了处理」—— 而真机反馈证明
     * 那个取舍是错的：
     *
     * ```text
     * 孩子：「我今天在幼儿园……」（停下来想词，约 2 秒）
     * 系统：静音一到 [baseSilenceTimeoutMs] 就按「够长了，应该是完整句」→ END → AI 接话
     * 孩子：刚要接着说，被抢了
     * ```
     *
     * 而本类的注释自己写着「判错的代价是不对称的：多等一会儿孩子没感觉，
     * **抢一次话孩子就不想说了**」。**代码与它自己声明的原则相反。**
     *
     * ## 为什么是「额外等一点」而不是「一直等」
     *
     * 一直等到 [maxContinuationWaitMs] 的话，**每一句**没标点的完整句子
     * 都要多等两秒多 —— 本机识别（Vosk）不给标点，那等于全场景变慢。
     *
     * ## ⚠️ 它必须与自适应等待取**较大者**，不能相加
     *
     * 第一版是用 `timeoutMs + uncertainExtraWaitMs` 加的 —— 而 `timeoutMs` 里
     * 已经含了「孩子这一轮中途停顿过多久」。同一件事收两次费：
     * ```text
     * 孩子中途停过 1 秒 → 自适应（base + 1000）之后再 + 这笔
     * ```
     * 实测最坏情况要等 **3.7 秒**。真机反馈：「感觉每次问你都要等」。
     *
     * 现在 [DefaultTurnDetector] 取**较大者**，而且孩子这一轮中途停顿过时
     * 完全跳过这笔等待（自适应已经在补偿）。剩下要覆盖的只有
     * 「孩子一口气说完一句短话、规则拿不准」这一种 —— 默认值见下。
     *
     * ⚠️ 这个值直接决定「AI 慢多少」。调大之前先想清楚：
     * 它换来的是「更少抢话」，代价是**每一次**拿不准的回应都晚这么多。
     *
     * ⚠️ 这段 KDoc 原来写的是「400 而不是 900」并把 400 说了两遍，
     * 而字段的默认值**早就是 300 了** —— 文档与代码对不上，读的人会以为
     * 调大过。**数字不抄进注释**，要看就看下面这行。
     */
    val uncertainExtraWaitMs: Long = 300,
) {

    init {
        require(shortSilenceMs > 0) { "shortSilenceMs must be positive" }
        require(baseSilenceTimeoutMs >= shortSilenceMs) {
            "baseSilenceTimeoutMs ($baseSilenceTimeoutMs) must be >= shortSilenceMs ($shortSilenceMs)"
        }
        require(maxContinuationWaitMs >= baseSilenceTimeoutMs) {
            "maxContinuationWaitMs ($maxContinuationWaitMs) must be >= baseSilenceTimeoutMs ($baseSilenceTimeoutMs)"
        }
        require(incompleteConfidenceThreshold in 0f..1f) {
            "incompleteConfidenceThreshold must be within 0..1"
        }
        require(uncertainExtraWaitMs >= 0) { "uncertainExtraWaitMs must not be negative" }
        require(waitingFinalAsrMaxMs >= shortSilenceMs) {
            "waitingFinalAsrMaxMs ($waitingFinalAsrMaxMs) 不能小于 shortSilenceMs ($shortSilenceMs)"
        }
        require(waitingFinalAsrMaxMs <= maxContinuationWaitMs) {
            "waitingFinalAsrMaxMs ($waitingFinalAsrMaxMs) 不能大于兜底上限 " +
                "($maxContinuationWaitMs) —— 否则那一支永远不会先到达，等于没生效"
        }
        require(baseSilenceTimeoutMs + uncertainExtraWaitMs <= maxContinuationWaitMs) {
            "拿不准时的等待（$baseSilenceTimeoutMs + $uncertainExtraWaitMs）不能超过兜底上限 " +
                "（$maxContinuationWaitMs）—— 否则那一支永远不会先到达，等于没生效"
        }
    }

    /**
     * 结合孩子的说话节奏算出本次的等待时长（方案 §20：不要只看 silenceMs）。
     *
     * 如果孩子在句子中间停顿过 900ms 然后又接着说，说明「停顿 900ms」对他来说是正常的，
     * 那这次的等待时间就应该相应延长。
     */
    fun effectiveSilenceTimeoutMs(longestContinuationPauseMs: Long): Long {
        if (longestContinuationPauseMs <= 0) return baseSilenceTimeoutMs
        return (baseSilenceTimeoutMs + longestContinuationPauseMs)
            .coerceIn(minAdaptiveWaitMs, maxContinuationWaitMs)
    }

    companion object {
        /**
         * 基础等待时长的合法区间。
         *
         * 用户可以在设置里调「孩子说完之后等多久」（方案 §71），
         * 但不能让它小到抢话、也不能大到让孩子等得发愣。
         * 这两个值就是那道闸。
         */
        // ⚠️ 这里**刻意没有**「shortSilenceMs 必须大于 VAD 的 minSilenceMs」这条校验。
        //
        // 第一版加过，用的是把生产值硬编进来的常量 —— 而测试用的是**快时序**
        // （VAD 96ms / 回合 50ms），直接全线炸掉，报错还指向「配置非法」。
        // 正确的位置是 `ConversationConfig` 的 init：那里同时持有
        // 真实的 `VadConfig` 与 `TurnConfig`，两个包都不需要反向依赖。

        // ⚠️ 它必须 >= shortSilenceMs —— 否则用户把等待调到最小就会构造出
        // 非法配置（`baseSilenceTimeoutMs >= shortSilenceMs` 那条校验会炸），
        // 表现是「设置页一拖到底就崩」。
        // 2026-09-18 就把这两个调散过一次（400 对 500）。
        const val MIN_BASE_SILENCE_TIMEOUT_MS = 500L
        const val MAX_BASE_SILENCE_TIMEOUT_MS = 3_000L
    }
}
