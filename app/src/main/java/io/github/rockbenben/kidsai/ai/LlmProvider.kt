package io.github.rockbenben.kidsai.ai

import io.github.rockbenben.kidsai.util.EngineError

/**
 * 一次 LLM 决策请求。
 */
data class LlmRequest(

    val sessionId: String,

    /** 系统 Prompt（方案 §28 的十条规则，由 [PromptBuilder] 构造）。 */
    val systemPrompt: String,

    /** 用户侧 Prompt（最近若干轮 + 摘要 + 当前这句）。 */
    val userPrompt: String,

    /** 本轮的序号，用于把流式片段和请求对上。 */
    val turnId: Long,
)

/**
 * LLM 返回结果。
 */
sealed interface LlmResult {

    data class Success(val payload: LlmDecisionPayload) : LlmResult

    /** 调用失败（网络、超时、后端报错）。**可恢复**，由上层决定怎么兜底。 */
    data class Failure(val error: EngineError, val message: String) : LlmResult

    /**
     * 没有可用的 LLM（未配置后端）。
     *
     * 这不是错误，而是一种正常状态：本地 VAD / TurnDetector 照常工作，
     * 只是 AI 不会开口。
     */
    data object Unavailable : LlmResult
}

/**
 * LLM 供应商抽象（方案 §99 要求 9 / 10 / 11）。
 *
 * 三条约定：
 * 1. **Provider 必须可以替换** —— 换模型、换厂商只改这一个实现。
 *    现在有两个实现：`RemoteLlmProvider`（走自建后端）与
 *    `DirectOpenAiLlmProvider`（客户端直连），由 `SwitchingLlmProvider` 二选一。
 * 2. **密钥不能被打进 APK 里发出去**（方案 §45）。APK 可以被反编译，
 *    谁拿到谁就能花你的钱 —— 所以任何密钥都不能出现在代码、资源或构建配置里。
 * 3. **密钥可以存在设备上**，但必须是「使用者自己填的」+「加密存储」。
 *    这是 §45 的边界：它禁的是**随包分发**，不是**运行时输入**。
 *    见 `data/settings/ApiKeyStore.kt`。
 *
 * 本接口刻意不暴露任何厂商概念（没有 model / apiKey / baseUrl 参数）——
 * 那些属于**装配层**（`AppContainer`）的职责，provider 只管「按给定配置发请求」。
 */
interface LlmProvider {

    /** 实现名，仅用于日志与调试面板，不得用于业务分支。 */
    val name: String

    /**
     * 请求一次「要不要回复、回复什么」的决策。
     *
     * @param onSentence **已经切好的完整句子**，按顺序、不重复、不重叠地交出去。
     *
     *   ## 为什么是「句子」而不是「文本增量」
     *
     *   消费端（TTS）要拿它去合成 —— 一个字符一个字符地喂，
     *   合成请求的数量等于字数，而且每一句都会被读成独立的一句话，
     *   听起来像机器人在念字。所以切句是**生产端**的责任：
     *   只有 provider 知道自己的流里哪些是「内容」、哪些是 JSON 外壳。
     *
     *   ⚠️ **实现必须真的切句。** 直接把原始增量转交出去的话，
     *   上层会逐字合成 —— 编译通过、类型正确、结果完全不对。
     *   已经有 `StreamingSentenceSplitter` 这个纯函数可用，别自己写第二套。
     *
     *   ⚠️ 回调可能来自**别的协程**（自建后端那条路是 WebSocket 的收集协程），
     *   所以实现里不要假定它和 `decide` 同一个线程；上层也必须按这个前提写。
     *
     *   @param onSentence 不支持流式（或者没配）时**不会触发**。
     *     调用方必须把「一次都没触发」当成正常情况处理 ——
     *     那时它得自己把整段文本交给 TTS。
     */
    suspend fun decide(
        request: LlmRequest,
        onSentence: (String) -> Unit = {},
    ): LlmResult
}
