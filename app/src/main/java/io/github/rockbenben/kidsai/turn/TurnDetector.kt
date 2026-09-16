package io.github.rockbenben.kidsai.turn

/**
 * Turn 检测（方案 §19）——**本项目最核心的模块**。
 *
 * 它要回答的唯一问题：
 * > 孩子现在这一轮，说完了没有？
 *
 * 注意区分（方案 §2.1）：
 * - VAD 回答「有没有人声」；
 * - TurnDetector 回答「这一轮结束了没有」。
 * 两者绝不能混为一谈，否则就会出现「孩子停顿 1 秒，AI 抢话」。
 *
 * ## 方案 §20 要求的七个判断因素，以及各自的实际状态
 *
 * 规范的原话是「**不要只看 silenceMs**，至少考虑」这七项。
 * 把这张表放在**接口**上而不是某个数据类里，是因为它就是这一层该回答的问题：
 *
 * | # | 信号 | 状态 |
 * | --- | --- | --- |
 * | 1 | 静音时间 | ✅ `onSilence(durationMs)` |
 * | 2 | 当前文本长度 | ✅ `currentText` |
 * | 3 | 文本是否语义完整 | ✅ `SemanticCompletionDetector` |
 * | 4 | 是否存在未完成句式 | ✅ 同上（规则表） |
 * | 5 | **ASR 置信度** | ⚠️ 前提已具备，规则还没接 |
 * | 6 | 儿童历史说话节奏 | ✅ `longestContinuationPauseMs`（自适应等待） |
 * | 7 | 最近是否连续出现 partial | ⚠️ 间接：新的 partial 会重置静音计时 |
 *
 * ### 第 5 项：数据已经有了，规则还没接
 *
 * **原来的障碍是「置信度是假的」。** 三条 ASR 路里两条只能填一个编出来的
 * 固定值，而 `AsrResult.confidence` 是不可空的 `Float` —— 于是「未知」只能
 * 用 0f 表示，而 0f 又会被当成「置信度极低」。那种数据接进判断比不接更糟。
 *
 * 现在这一步做完了：
 * ```text
 * 本机识别   用 Vosk 最终结果里的逐词 conf 取平均（真实值）
 * 自建后端   服务端给什么就是什么
 * 直连云端   接口不返回 → null
 * 中间结果   Vosk 不给 → null
 * ```
 * `AsrResult.confidence` 改成可空，`null` 表示**未知**而不是「很低」。
 *
 * **仍然没接的是规则本身**：接上它意味着「置信度低就不算说完 / 不回复」，
 * 而那条线画在哪里要用真实音频调 —— 尤其是孩子的语音，
 * 它的置信度分布和成人不一样。靠猜一个阈值，比暂时不接更危险。
 *
 * 接的时候注意两件事：
 * 1. `null` 必须单独处理，不能落进「低置信度」那一支；
 * 2. 现在只有本机识别能给真实值，所以规则必须对「拿不到置信度」成立。
 */
interface TurnDetector {

    /** VAD 报告一段人声开始。 */
    fun onSpeechStarted()

    /** 收到 ASR 的中间结果。 */
    fun onPartialText(text: String)

    /** 收到 ASR 的最终结果。注意它**不代表**这一轮结束（方案 §18）。 */
    fun onFinalText(text: String)

    /**
     * 静音时长更新时调用，返回本轮的判定。
     *
     * 实现必须是**幂等**的：同一个 durationMs 反复调用应当得到相同结论，
     * 因为调用方（ConversationEngine）会按固定周期轮询。
     *
     * 允许 suspend：Phase 5 会在这里插入一次轻量模型的语义判断（方案 §23）。
     */
    suspend fun onSilence(durationMs: Long): TurnEvaluation

    /** 一轮结束后重置，准备下一轮。 */
    fun reset()

    /** 当前累积的文本，供调试面板使用。 */
    val currentText: String

    /** 孩子在句子中间最长的一次停顿。用于自适应等待时长。 */
    val longestContinuationPauseMs: Long

    /**
     * 应用用户设置（方案 §71 的 waitTimeout）。
     *
     * 默认什么都不做 —— 这样只读实现（比如测试里的假实现）不用改。
     * 真实实现必须在**会话开始前**被调用一次，否则用户改了设置不会生效，
     * 而且不会有任何报错。
     */
    fun configure(config: TurnConfig) = Unit
}
