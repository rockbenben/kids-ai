package io.github.rockbenben.kidsai.ai

import kotlinx.coroutines.flow.StateFlow

/**
 * 对话决策引擎（方案 §25）。
 *
 * 注意它**不直接生成一段自然语言回答**，而是产出 [ResponseDecision] ——
 * 因为「要不要说话」比「说什么」更重要。
 *
 * 名字说明：方案 §25 把接口命名为 `ResponseDecisionEngine`，
 * 而 §6 的目录清单把它列在 `ai/ChatEngine.kt`。这里保留文件名的同时
 * 采用 §25 的接口名，两边都能对上。
 */
interface ResponseDecisionEngine {

    /** 实现名，仅用于日志与调试面板，不得用于业务分支。 */
    val name: String

    /**
     * 决定这一轮要不要回复、回复什么。
     *
     * 实现必须保证：**任何失败都不能抛异常**（方案 §84），
     * 而是降级成一个可播放的 [ResponseDecision]（通常是 Silent）。
     *
     * @param onSentence **已经切好的完整句子**，边生成边交出去，
     *   让 TTS 能在模型还没写完时就开始合成第一句。
     *
     *   ⚠️ **它不是必须被触发的**：模型不支持流式、走的是自建后端、
     *   或者一句话都没生成出来时，一次都不会触发 ——
     *   那时调用方自己把 `decide` 返回的整段文本交给 TTS。
     *
     *   ⚠️ 一旦开始触发，返回的 [ResponseDecision] 必须与**已经交出去的内容一致**
     *   （见 [RemoteChatEngine] 里的处理）：返回一个和说过的话不同的文本，
     *   会让孩子听到的和记进对话历史的对不上。
     */
    suspend fun decide(
        context: ConversationContext,
        onSentence: (String) -> Unit,
    ): ResponseDecision

    /** 最近一次决策的过程信息，供调试面板使用。 */
    val outcome: StateFlow<ChatOutcome>

    /**
     * 应用用户设置（方案 §71 的 childAgeGroup / responseLength）。
     *
     * 默认什么都不做。真实实现应在会话开始前被调用。
     */
    fun configure(
        responseLength: io.github.rockbenben.kidsai.data.settings.ResponseLength,
        childProfile: ChildProfile?,
    ) = Unit
}

/**
 * 决策过程的结果，用于调试。
 *
 * 单独抽出来是因为「AI 为什么没说话」和「AI 为什么说错话」
 * 是两类完全不同的问题，需要不同的信息去排查。
 */
sealed interface ChatOutcome {

    data object Idle : ChatOutcome

    /** 没有可用的 LLM（未配置后端）。 */
    data object Unavailable : ChatOutcome

    /** 正常做出决策。 */
    data class Decided(val action: ResponseAction) : ChatOutcome

    /** 模型输出被安全过滤替换掉了（方案 §53）。 */
    data class Blocked(val category: SafetyCategory) : ChatOutcome

    /** 调用失败，已降级。 */
    /**
     * 这一轮**调用失败**了（不是「决定保持沉默」）。
     *
     * 两者必须分开：`Silent` 是正常的产品行为，而 `Failed` 是异常 ——
     * 而它们对用户来说长得一模一样（AI 不说话）。
     *
     * [error] 是结构化的类型（密钥不对 / 额度用完 / 网络 / 超时），
     * 上层据此给出**可照做**的说明；[message] 是给日志与调试面板的原文。
     */
    data class Failed(val error: io.github.rockbenben.kidsai.util.EngineError, val message: String) :
        ChatOutcome
}
