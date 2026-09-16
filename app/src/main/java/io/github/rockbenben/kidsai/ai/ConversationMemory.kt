package io.github.rockbenben.kidsai.ai

import io.github.rockbenben.kidsai.data.conversation.ConversationHistoryRepository
import io.github.rockbenben.kidsai.util.Time

/**
 * 对话记忆：负责读写对话历史，并组装交给 LLM 的上下文（方案 §30 / §32）。
 *
 * 单独抽出来的理由：上下文策略（带多少轮、要不要摘要、什么时候清空）
 * 是**产品决策**，不应该散落在 ConversationEngine 里；
 * 而且它需要能被单独测试。
 *
 * ## ⚠️ §32 只做到了一半 —— 说清楚，免得读的人以为做完了
 *
 * 方案 §32 的硬性要求是「不要无限发送聊天历史」，采用「最近 10~20 轮 + 长期摘要」。
 *
 * ```text
 * 「最近 N 轮」   ✅ 已实现：history.recent(config.maxRecentMessages)
 * 「长期摘要」     ❌ **未实现**：sessionSummary 永远是 null
 * ```
 *
 * 防住「无限追加历史」的是前半句，所以**核心约束是满足的**；
 * 缺的是「跨会话记住孩子喜欢恐龙」这类长期记忆。
 *
 * 未实现的具体表现（三处脚手架凑在一起，读起来像已经做了）：
 * ```text
 * ConversationContext.sessionSummary  字段在
 * PromptBuilder.userPrompt            「之前聊过：」那段会渲染它
 * ConversationContext.summaryForDebug 调试面板会显示 summary=yes/none
 * ```
 * 唯独**没有任何地方生成摘要**。要做的话，缺的是：
 * 1. 什么时候生成（每 N 轮？会话结束时？）
 * 2. 谁来生成（复用 LLM？还是后端？—— 注意方案 §45 的红线，密钥不能进客户端）
 * 3. 存哪（现在没有存放它的地方，只有内存里的历史）
 */
class ConversationMemory(
    private val history: ConversationHistoryRepository,
    private val config: ChatConfig = ChatConfig(),
    private val clock: () -> Long = { Time.wallClockMs() },
) {

    /**
     * 是否把对话写进历史（方案 §71 的 saveHistory）。
     *
     * 关掉之后对话仍然能进行，只是不再累积上下文 ——
     * 这是家长能给出的最直接的隐私开关。
     */
    @Volatile
    var saveHistoryEnabled: Boolean = true

    /** 记下孩子说的话。 */
    suspend fun recordChildUtterance(text: String) {
        if (!saveHistoryEnabled) return
        if (text.isBlank()) return
        history.append(ChatMessage(role = Role.CHILD, text = text, timestamp = clock()))
    }

    /** 记下 AI 说的话。 */
    suspend fun recordAiResponse(text: String) {
        if (!saveHistoryEnabled) return
        if (text.isBlank()) return
        history.append(ChatMessage(role = Role.AI, text = text, timestamp = clock()))
    }

    /**
     * 组装这一轮的上下文。
     *
     * @param childProfile 儿童档案。**生产调用点不传** —— 它走的是
     *   `RemoteChatEngine.applySettings` 那条路（见那里的 `childProfile ?: context.childProfile`），
     *   所以这个参数目前只有测试在用。留着是因为它是那个兜底分支的另一半。
     * @param sessionSummary 长期摘要。**生产调用点不传，也没有任何地方生成它** ——
     *   见类注释里 §32 那一段。这个参数的存在不代表功能已经做好了。
     */
    suspend fun buildContext(
        sessionId: String?,
        currentText: String,
        childProfile: ChildProfile? = null,
        sessionSummary: String? = null,
    ): ConversationContext = ConversationContext(
        recentMessages = history.recent(config.maxRecentMessages),
        currentText = currentText,
        childProfile = childProfile,
        sessionSummary = sessionSummary,
        timestamp = clock(),
        sessionId = sessionId,
    )

    /** 家长「删除全部聊天记录」（方案 §55）。 */
    suspend fun clear() = history.clear()
}
