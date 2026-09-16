package io.github.rockbenben.kidsai.turn

/**
 * TurnDetector 的判定结果（方案 §98）。
 *
 * 这是整个项目最重要的输出：它决定 AI 现在该不该开口。
 *
 * 只有三种，刻意不做更细的划分 —— 状态机只需要知道这三件事。
 */
enum class TurnDecision {

    /** 继续等。孩子明显还没说完，或者现在还不该做判断。 */
    WAIT,

    /**
     * 可能说完了，但还不到下结论的时候。
     *
     * 对应 UI 上的「我在等你继续说……」。注意它**不是**结束，
     * 只是从「孩子在说话」进入「不确定是否说完了」。
     */
    POSSIBLE_END,

    /** 确认这一轮结束，可以进入 Response Decision（Phase 5）。 */
    END,
}

/**
 * 判定依据。
 *
 * 单独留一个字段而不是塞进日志字符串：调试面板要显示它，
 * 而且排查「AI 又抢话了」的时候，第一个要看的就是这个。
 */
enum class TurnReason {

    /** 还没检测到人声，不做判断。 */
    NO_SPEECH_YET,

    /** 静音太短，孩子正常换气 / 想词（方案 §21）。 */
    SHORT_SILENCE,

    /**
     * 完全没有识别到文本。
     *
     * 可能是咳嗽 / 笑声 / 碰撞 / 电视声（方案 §16），也可能是 ASR 还没出结果。
     * 两种情况都**不该**结束 turn —— 没有文本就没有什么可回应的（方案 §98：
     * 「咳嗽/笑声/噪音 => 不应触发 END」），但也仍然受兜底上限约束。
     */
    NO_TEXT,

    /** 已经进入「可能结束」，但还没到结合语义判断的时刻。 */
    POSSIBLE_END_WAITING,

    /**
     * 还在等**最终**识别结果。
     *
     * `onPartialText` 给的是中途结果，`onFinalText` 才是定稿。
     * 云端识别时两者之间隔着一次网络往返（本机识别几乎是同时）。
     *
     * **在最终结果回来之前不能结束这一轮** —— 否则 AI 拿着半截 partial
     * 去回答（表现为「答非所问」），或者什么都没拿到（表现为「不理我」），
     * 而日志里每一段识别都是对的。
     */
    WAITING_FINAL_ASR,

    /** 语义明显未完成（「……然后」「……一个」）→ 继续等。 */
    SEMANTIC_INCOMPLETE,

    /** 语义明显完整（句末标点、句末语气词）→ 结束。 */
    SEMANTIC_COMPLETE,

    /**
     * 规则也拿不准，而且已经等够基础时长。
     *
     * Phase 4 的处理是按「说完了」走，让对话能继续；
     * Phase 5 会在这里插入一次轻量模型判断（方案 §23），把不确定区间收窄。
     */
    SEMANTIC_UNCERTAIN,

    /** 等太久了，按「说完了」处理，避免 AI 永远沉默（方案 §66）。 */
    MAX_WAIT_EXCEEDED,
}

/**
 * 一次判定的完整结果。
 */
data class TurnEvaluation(

    val decision: TurnDecision,

    val reason: TurnReason,

    /** 本次判定时的累计静音时长。 */
    val silenceMs: Long,

    /** 本次判定实际使用的等待上限（会随孩子的说话节奏自适应）。 */
    val effectiveTimeoutMs: Long,

    /** 语义完整性判断的细节，便于调试。 */
    val completion: CompletionResult? = null,
)
