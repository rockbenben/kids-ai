package io.github.rockbenben.kidsai.ai

import io.github.rockbenben.kidsai.data.settings.ChildAgeGroup

/**
 * 儿童档案（方案 §52）。
 *
 * 只保存对「怎么说话」有影响的信息。
 * **不要**在这里收集真实姓名、学校、住址等敏感信息（方案 §54）。
 *
 * ## 为什么只有年龄分组
 *
 * 这里曾经还有 `nickname` 与 `interests`。删掉它们的原因很具体：
 * ```text
 * 没有任何地方给它们赋值     ConversationSettingsApplier.childProfile() 只填 ageGroup
 * 没有任何地方读它们         PromptBuilder.systemPrompt() 只读 ageGroup
 * ```
 * 也就是说，即使有人往设置里塞了一个昵称，它也不会出现在 Prompt 里 ——
 * 一个「声明了但两端都没接」的字段，最容易让人以为功能已经有了。
 *
 * 想要它们回来的话，三件事缺一不可：
 * 1. **设置页有地方填**（现在没有，所以它永远是 null）；
 * 2. `PromptBuilder.systemPrompt` 真的用它（否则填了也没用）；
 * 3. 想清楚 §54 那条线 —— 昵称算不算要收集的个人信息。
 *
 * 顺带一提：给 AI 一个称呼确实会让对话更自然（「小明，你继续说」），
 * 所以这不是「不该做」，而是「做的时候要一起做完」。
 */
data class ChildProfile(
    val ageGroup: ChildAgeGroup = ChildAgeGroup.AGE_6_8,
)

/**
 * 交给 LLM 的完整上下文（方案 §30 / §32）。
 *
 * 关键约束：**不要无限发送聊天历史**。
 * 采用「最近 10~20 轮 + 长期摘要」的策略：
 * ```text
 * Summary: 孩子喜欢恐龙和奥特曼。今天去了学校。老师表扬了孩子。
 * ```
 *
 * ## ⚠️ §32 只实现了后半句的一半 —— 长期摘要目前**没有生产者**
 *
 * ```text
 * recentMessages   ✅  由 ConversationMemory.buildContext 从历史里取最近 N 条
 * sessionSummary   ❌  **永远是 null**：没有任何地方生成摘要，
 *                      buildContext 的那个参数也从来没人传
 * ```
 *
 * 管线是通的（`PromptBuilder.userPrompt` 会渲染「之前聊过：」那一段），
 * 缺的是**产生摘要的那一步**。所以现在实际上是「只带最近 N 轮」——
 * 这一半是有效的，而它恰好也是 §32 更重要的那一半
 * （防的是「无限追加历史」）。
 *
 * 之所以把这段写在这里：`sessionSummary` 这个字段 + Prompt 里的渲染 +
 * `summaryForDebug` 三样脚手架凑在一起，**读起来像已经实现了**。
 * 不写清楚的话，将来有人排查「AI 怎么忘了之前聊的」会去查
 * 「摘要是不是算错了」，而真相是根本没算。
 */
data class ConversationContext(
    val recentMessages: List<ChatMessage>,
    val currentText: String,
    val childProfile: ChildProfile?,
    /** 长期摘要。**生产里目前恒为 null**，见类注释里 §32 那一段。 */
    val sessionSummary: String?,
    val timestamp: Long,

    /**
     * 会话 ID（方案 §41）。
     *
     * 方案 §30 的示意里没有这个字段，但把它放进上下文是最自然的做法：
     * 后端需要它来串联日志与限流，而它又不属于 Prompt 内容。
     */
    val sessionId: String? = null,
) {

    /**
     * 调试面板用的一行摘要。**不含文本本身** —— 调试面板可以被家长打开，
     * 而「孩子说了什么」不该因为开了调试就出现在屏幕上。
     *
     * `summary=` 那一段是刻意加上的：它让「长期摘要还没实现」这件事
     * **在界面上看得见**（永远是 `none`）。一个只在代码里存在的缺口，
     * 读代码的人会以为它是实现了的。
     */
    val summaryForDebug: String
        get() = buildString {
            append("messages=${recentMessages.size}")
            append(" textLength=${currentText.length}")
            append(" summary=").append(if (sessionSummary.isNullOrBlank()) "none" else "yes")
        }
}
