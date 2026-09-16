package io.github.rockbenben.kidsai.conversation

/**
 * 一次会话的指标快照（方案 §58 / §59）。
 *
 * **全部是数字，没有任何文本或音频。**
 *
 * 这一条必须写在类型上而不是靠约定：指标上报是最容易顺手加字段的地方 ——
 * 有人为了排查问题往里塞一个 `lastUserText`，整条隐私红线就破了，
 * 而且不会有人发现（方案 §55 / §56）。
 */
data class SessionMetricsReport(

    /** 会话 ID，只用于把同一轮的日志串起来，不含用户信息。 */
    val sessionId: String?,

    /** 会话时长。 */
    val durationMs: Long,

    /** 这一场说了多少轮。 */
    val turns: Long,

    /** VAD 处理了多少帧 —— 用来判断音频管道有没有真的在工作。 */
    val vadFrames: Long,

    /** 三项质量指标。 */
    val metrics: ConversationMetrics,
)

/**
 * 会话指标上报（方案 §58）。
 *
 * 方案 §58 把 `false_turn_end_rate` 称为「比普通 ASR accuracy 更重要」的指标。
 * 但在 Phase 10 之前，这三个数字只在调试面板上显示 ——
 * 也就是说**线上根本测不出来**。这个接口补的就是这一段。
 *
 * 两条约束：
 * 1. **不阻塞、不抛异常**。上报失败绝不能影响对话（方案 §84）；
 * 2. **不含用户内容**。见 [SessionMetricsReport] 的说明。
 */
fun interface SessionMetricsReporter {

    fun report(report: SessionMetricsReport)
}

/** 没有后端时的实现：什么都不做。 */
object NoopSessionMetricsReporter : SessionMetricsReporter {
    override fun report(report: SessionMetricsReport) = Unit
}
