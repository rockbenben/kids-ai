package io.github.rockbenben.kidsai.ai

/**
 * 对话决策配置（方案 §32 / §66）。
 */
data class ChatConfig(

    /**
     * LLM 超时上限（方案 §66）。
     *
     * 超时不是「失败」，而是「先给一句短反馈，然后继续听」——
     * 让孩子干等 8 秒以上，他早就跑开了。
     */
    val timeoutMs: Long = 8_000,

    /**
     * 上下文策略（方案 §32）：只带最近这么多条消息。
     *
     * **不要无限发送聊天历史** —— 既贵又慢，而且对儿童场景没有收益。
     */
    val maxRecentMessages: Int = 20,

    /** 超时时的兜底话术（方案 §66）。 */
    val timeoutFallbackText: String = "嗯，我想听你继续说。",

    /**
     * 回复长度上限（字符）。
     *
     * 方案 §99 要求 7：**不允许把儿童对话变成长篇科普**。
     * 这一层是硬约束 —— 即使模型不听话，也不会让孩子听到一段 500 字的百科。
     */
    val maxResponseChars: Int = 80,
) {

    init {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        require(maxRecentMessages > 0) { "maxRecentMessages must be positive" }
        require(maxResponseChars > 0) { "maxResponseChars must be positive" }
    }
}
