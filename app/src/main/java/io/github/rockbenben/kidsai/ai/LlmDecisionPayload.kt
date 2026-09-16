package io.github.rockbenben.kidsai.ai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * LLM 的结构化输出（方案 §29）。
 *
 * 硬性要求：**不要**直接让模型返回自然语言。必须返回固定 JSON：
 * ```json
 * {
 *   "action": "question",
 *   "text": "后来呢？",
 *   "emotion": "curious",
 *   "should_continue_listening": true
 * }
 * ```
 * 这样客户端才能可靠地区分「不回复 / 短反馈 / 追问 / 完整回答」。
 */
@Serializable
data class LlmDecisionPayload(

    @SerialName("action")
    val action: String,

    @SerialName("text")
    val text: String = "",

    @SerialName("emotion")
    val emotion: String? = null,

    @SerialName("should_continue_listening")
    val shouldContinueListening: Boolean = true,
) {
    /** 转成领域模型。无法识别的 action 一律保守处理为「不回复」。 */
    fun toDecision(): ResponseDecision =
        ResponseAction.fromWire(action).toDecision(text.trim())
}
