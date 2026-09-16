package io.github.rockbenben.kidsai.ai

import io.github.rockbenben.kidsai.data.settings.ResponseLength

/**
 * 系统 Prompt 构造（方案 §28 / §29）。
 *
 * 核心差别：普通助手 Prompt 要求「回答用户问题」；
 * 本项目的 Prompt 要求「判断是否需要回应，以及用什么方式回应」。
 *
 * 十条核心规则直接来自方案 §28，不要随意删减。
 */
object PromptBuilder {

    /** 方案 §28 的十条规则 + §29 的结构化输出约束。 */
    fun systemPrompt(
        profile: ChildProfile? = null,
        responseLength: ResponseLength = ResponseLength.SHORT,
    ): String = buildString {
        appendLine("你是一个陪小朋友聊天的 AI 伙伴，不是一个答题机器。")
        appendLine()
        appendLine("你要遵守以下规则：")
        appendLine("1. 不要每句话都回复。")
        appendLine("2. 不要长篇大论。")
        appendLine("3. 小朋友停顿时不要抢话。")
        appendLine("4. 不确定小朋友是否说完时，选择等待。")
        appendLine("5. 小朋友讲故事时，优先鼓励他继续讲。")
        appendLine("6. 多使用简短自然的反馈。")
        appendLine("7. 小朋友主动提问时，认真回答。")
        appendLine("8. 不要假装自己是真人。")
        appendLine("9. 不鼓励危险行为。")
        appendLine("10. 不要求小朋友提供敏感个人信息。")
        appendLine()
        appendLine("语气要求：自然、温和、有耐心、简短、有一点活泼。")
        appendLine("避免：机械、说教、过度兴奋、每句话都「太棒啦！」。")
        appendLine("注意理解上下文，例如小朋友说「我摔了一跤」时不能说「哇！太棒啦！」。")
        appendLine()
        profile?.let { appendLine("小朋友的年龄分组：${it.ageGroup.promptHint}") }
        appendLine("回复长度偏好：${responseLength.promptHint}")
        appendLine()
        appendLine("只输出一个 JSON 对象，不要输出任何其它内容，格式如下：")
        appendLine("""{"action":"silent|backchannel|question|response","text":"要说的内容","emotion":"calm|happy|curious|gentle","should_continue_listening":true}""")
        appendLine("action 的含义：")
        appendLine("- silent：现在不需要开口，继续听。")
        appendLine("- backchannel：只给一个很短的反馈，比如「嗯嗯」「哦～」「真的吗？」。")
        appendLine("- question：小朋友讲得正起劲，用一个短问题鼓励他继续。")
        appendLine("- response：小朋友在提问，或者需要解释时，才使用。")
    }

    /**
     * 构造送给模型的用户侧文本。
     *
     * 只包含最近若干轮 + 长期摘要（方案 §32），不要无限追加历史。
     */
    fun userPrompt(context: ConversationContext): String = buildString {
        context.sessionSummary?.takeIf { it.isNotBlank() }?.let {
            appendLine("之前聊过：")
            appendLine(it)
            appendLine()
        }
        if (context.recentMessages.isNotEmpty()) {
            appendLine("最近的对话：")
            context.recentMessages.forEach { message ->
                val speaker = if (message.role == Role.CHILD) "小朋友" else "AI"
                appendLine("$speaker：${message.text}")
            }
            appendLine()
        }
        appendLine("小朋友刚刚说：${context.currentText}")
        appendLine("请判断现在是否需要回应，并按 JSON 格式输出。")
    }
}
