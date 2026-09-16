package io.github.rockbenben.kidsai.turn

/**
 * 语义完整性判断结果（方案 §23）。
 *
 * [confidence] 是这里最关键的字段：规则说「未完成」但只有 0.4 的置信度时，
 * 与其让孩子干等 4 秒，不如按「说完了」走（见 [TurnConfig.incompleteConfidenceThreshold]）。
 */
data class CompletionResult(
    val complete: Boolean,
    val confidence: Float,
    val reason: String,
)

/**
 * 语义完整性判断（方案 §23 / §24）。
 *
 * 策略分层，目的是省成本、省延迟：
 * ```text
 * 规则判断 → 明显未完成 → WAIT
 *          → 明显完整   → END
 *          → 不确定     → 调用轻量模型 / 后端小模型
 * ```
 *
 * **不要**一上来就用大模型做普通 turn detection（方案 §23 明确要求）。
 *
 * 接口说明：这里只传 `text`，不传整份对话上下文。
 * 原因是依赖应该从构造函数注入（Phase 5 的模型版实现可以自己持有历史仓库、
 * Prompt 构造器等），而不是每次调用都把一大包上下文塞进来。
 * 方案 §23 的签名只是示意。
 */
interface SemanticCompletionDetector {

    /**
     * 判断这段文本在语义上是不是一个完整的表达。
     *
     * 允许 suspend：Phase 5 的模型版实现需要发网络请求，
     * 而规则版实现是纯同步的。
     */
    suspend fun isComplete(text: String): CompletionResult
}
