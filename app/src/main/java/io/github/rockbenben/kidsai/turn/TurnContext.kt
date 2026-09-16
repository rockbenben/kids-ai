package io.github.rockbenben.kidsai.turn

/**
 * ⚠️ **这个类没有被使用，也没有被构造过**（main 与测试里都没有）。
 *
 * ## 它为什么会在这里
 *
 * 早期设计打算把 TurnDetector 判断所需的全部信息打包成一个不可变上下文，
 * 传给一个**纯函数**式的判定入口。后来接口改成了有状态的
 * （`onSpeechStarted` / `onPartialText` / `onFinalText` / `onSilence`）——
 * 因为判定本来就要跨调用累积（文本累积、静音计时、自适应等待），
 * 每次调用重新组装一个上下文反而更容易出错。
 *
 * ## 留着的原因，以及为什么不该接上它
 *
 * 它逐条列出了**方案 §20 要求考虑的全部信号**（规范原文：「不要只看 silenceMs，
 * 至少考虑」这七项）。同一张表也放在 [TurnDetector] 的接口注释里，
 * 并且带上了「已实现 / 未实现」的状态 —— 看那里更准。
 *
 * **不要**为了「让它有消费者」而把它接进判定路径：那会把一个已经被取代的设计
 * 重新变成第二份真相，而这个项目最反复出现的问题恰恰就是「同一件事有两份表述」。
 *
 * 等 §20 里还没接上的那两项（ASR 置信度、连续 partial 计数）真正做完之后，
 * 这个文件就可以直接删掉了。
 */
data class TurnContext(

    /** 当前累积的文本（通常来自最后一个 partial）。 */
    val currentText: String = "",

    /** 最近一次 final 文本。 */
    val lastFinalText: String? = null,

    /** 已持续静音时长。 */
    val silenceMs: Long = 0,

    /** 本轮有效语音的总时长。 */
    val speechDurationMs: Long = 0,

    /** 最近一次 ASR 的置信度；**null 表示这条路给不出**（见 `AsrResult.confidence`）。 */
    val asrConfidence: Float? = null,

    /** 最近一段时间内 partial transcript 出现的次数。 */
    val recentPartialCount: Int = 0,

    /** 孩子在本次会话里的平均停顿长度，用于自适应（说话慢的孩子要等更久）。 */
    val averagePauseMs: Long = 0,

    /** 是否疑似噪声（咳嗽 / 笑声 / 碰撞 / 电视）。 */
    val noiseSuspected: Boolean = false,

    /** 文本是否明显不完整（以「一个」「然后」「因为」等结尾）。 */
    val obviouslyIncomplete: Boolean = false,

    /** 是否被判定为完整句子（有终止标点或结构完整）。 */
    val obviouslyComplete: Boolean = false,
)
