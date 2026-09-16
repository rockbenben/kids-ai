package io.github.rockbenben.kidsai.ai

/**
 * AI 是否要开口、开口说什么（方案 §26）。
 *
 * 这是本项目区别于普通语音助手的关键设计：
 * turn 结束后**不直接**让 LLM 输出答案，而是先决定「要不要回复」。
 *
 * 例：孩子说「然后我就继续玩了。」——上下文里没有继续交流的必要，
 * 完全可以 [Silent]，然后继续监听（方案 §27）。
 */
sealed interface ResponseDecision {

    /** 不回复，继续监听。 */
    data object Silent : ResponseDecision

    /** 短反馈：「嗯嗯。」「哦～」「真的吗？」 */
    data class Backchannel(val text: String) : ResponseDecision

    /** 追问：「后来呢？」「你最喜欢哪个？」 */
    data class Question(val text: String) : ResponseDecision

    /** 真正需要解释、回答问题时才使用。 */
    data class FullResponse(val text: String) : ResponseDecision
}

/** 结构化输出里的 action 字段（方案 §29）。 */
enum class ResponseAction {
    SILENT,
    BACKCHANNEL,
    QUESTION,
    RESPONSE,
    ;

    companion object {
        /** 解析后端 / 模型返回的 action 字符串。无法识别时保守地当作 SILENT。 */
        fun fromWire(value: String?): ResponseAction =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) } ?: SILENT
    }
}

/** 把结构化输出转成领域模型。 */
fun ResponseAction.toDecision(text: String): ResponseDecision = when (this) {
    ResponseAction.SILENT -> ResponseDecision.Silent
    ResponseAction.BACKCHANNEL -> ResponseDecision.Backchannel(text)
    ResponseAction.QUESTION -> ResponseDecision.Question(text)
    ResponseAction.RESPONSE -> ResponseDecision.FullResponse(text)
}
