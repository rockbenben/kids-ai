package io.github.rockbenben.kidsai.ai

import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * [ResponseDecisionEngine] 的默认实现（方案 §25 / §29 / §53 / §66）。
 *
 * 一次决策的完整流程：
 * ```text
 * 1. 检查孩子输入      → 只标记，不审查（方案 §53）
 * 2. 构造 Prompt       → PromptBuilder（方案 §28 / §32）
 * 3. 调用 LlmProvider  → 可替换，客户端不含任何密钥（方案 §45 / §99）
 * 4. 解析结构化输出     → DecisionParser（方案 §29）
 * 5. 长度裁剪          → 不允许长篇科普（方案 §99 要求 7）
 * 6. SafetyFilter      → 卡在 LLM 与 TTS 之间（方案 §53）
 * 7. 超时 / 失败降级    → 说一句短的，然后继续听（方案 §66）
 * ```
 *
 * 这个类刻意不关心「怎么说话」（那是 TTS 的事），
 * 它只回答「要不要说、说什么」。
 */
class RemoteChatEngine(
    private val provider: LlmProvider,
    private val safetyFilter: SafetyFilter = RuleBasedSafetyFilter(),
    private val config: ChatConfig = ChatConfig(),
    responseLength: io.github.rockbenben.kidsai.data.settings.ResponseLength =
        io.github.rockbenben.kidsai.data.settings.ResponseLength.SHORT,
) : ResponseDecisionEngine {

    @Volatile
    private var responseLength: io.github.rockbenben.kidsai.data.settings.ResponseLength = responseLength

    /** 孩子画像，来自设置里的年龄段（方案 §71）。 */
    @Volatile
    private var childProfile: ChildProfile? = null

    override fun configure(
        responseLength: io.github.rockbenben.kidsai.data.settings.ResponseLength,
        childProfile: ChildProfile?,
    ) {
        this.responseLength = responseLength
        this.childProfile = childProfile
    }

    override val name: String get() = provider.name

    private val _outcome = MutableStateFlow<ChatOutcome>(ChatOutcome.Idle)

    override val outcome: StateFlow<ChatOutcome> = _outcome.asStateFlow()

    private val turnCounter = AtomicLong(0)

    override suspend fun decide(
        context: ConversationContext,
        onSentence: (String) -> Unit,
    ): ResponseDecision {
        // 1. 孩子说的话只标记，不拦截。
        //    孩子说了敏感内容，需要的是被妥善回应，而不是被消音。
        safetyFilter.inspectInput(context.currentText)?.let { category ->
            Logger.w(TAG) {
                "孩子输入命中敏感类别「${category.label}」，仅记录不拦截"
            }
        }

        // 2. 构造 Prompt
        val request = LlmRequest(
            sessionId = context.sessionId.orEmpty(),
            systemPrompt = PromptBuilder.systemPrompt(childProfile ?: context.childProfile, responseLength),
            userPrompt = PromptBuilder.userPrompt(context),
            turnId = turnCounter.incrementAndGet(),
        )

        /** 边生成边交出去的句子。同时充当「已经说了多少字」的账本。 */
        val streamed = StringBuilder()

        /**
         * 把 provider 交出来的句子转交给上层（→ TTS）。
         *
         * ⚠️ 长度上限在这里卡，**不在引擎侧**：`maxResponseChars` 是
         * 对话策略（方案 §99 要求 7：不允许把儿童对话变成长篇科普），
         * 不是播放策略 —— 引擎不该知道「一句话最长多少字」。
         *
         * ⚠️ **第一句无论多长都放行。** 卡掉它的话孩子会听到一片沉默，
         * 而模型明明答了话 —— 这与 `shorten()` 里「至少给一句」是同一条取舍。
         */
        val sink: (String) -> Unit = { sentence ->
            val overLimit = streamed.isNotEmpty() &&
                streamed.length + sentence.length > config.maxResponseChars

            if (overLimit) {
                Logger.w(TAG) {
                    "回复已到 ${streamed.length} 字（上限 ${config.maxResponseChars}），后面的不再说出去"
                }
            } else {
                streamed.append(sentence)
                onSentence(sentence)
            }
        }

        // 3. 调用（带超时，方案 §66）
        val result = withTimeoutOrNull(config.timeoutMs) {
            provider.decide(request, sink)
        } ?: run {
            // ⚠️ 超时时**必须先看已经说出去没有**。
            //
            // 已经说出去了几句，再回一句兜底话术的话，孩子听到的是
            // 「恐龙生活在很久很久以前……嗯，我想听你继续说。」——
            // 前言不搭后语。这时正确的做法是就此收尾。
            val partial = streamed.toString()
            if (partial.isNotBlank()) {
                Logger.w(TAG) { "LLM 超时，但已经说出去 ${partial.length} 字，就此收尾" }
                _outcome.value = ChatOutcome.Failed(EngineError.LlmTimeout, "LLM 超时（已部分说出）")
                return ResponseDecision.FullResponse(partial)
            }

            Logger.w(TAG) { "LLM 超时（${config.timeoutMs}ms），使用兜底话术" }
            _outcome.value = ChatOutcome.Failed(EngineError.LlmTimeout, "LLM 超时")
            return ResponseDecision.Backchannel(config.timeoutFallbackText)
        }

        return when (result) {
            LlmResult.Unavailable -> {
                _outcome.value = ChatOutcome.Unavailable
                spokenOrSilent(streamed.toString())
            }

            is LlmResult.Failure -> {
                // 方案 §84：失败不能让会话崩，安静地不说话，继续听。
                //
                // ⚠️ 但**已经说出去的不能当没说过** —— 返回 Silent 的话，
                // 上层会以为这一轮没有音频，而孩子耳朵里还响着半句话，
                // 记进对话历史的也会是一段空白。
                Logger.w(TAG) { "LLM 调用失败：${result.message}" }
                _outcome.value = ChatOutcome.Failed(result.error, result.message)
                spokenOrSilent(streamed.toString())
            }

            is LlmResult.Success -> applySafetyAndShorten(result.payload)
        }
    }

    /** 已经说出去过就照实返回，否则沉默。 */
    private fun spokenOrSilent(alreadySpoken: String): ResponseDecision =
        if (alreadySpoken.isBlank()) {
            ResponseDecision.Silent
        } else {
            ResponseDecision.FullResponse(alreadySpoken)
        }

    // -----------------------------------------------------------------------
    // 内部实现
    // -----------------------------------------------------------------------

    private fun applySafetyAndShorten(payload: LlmDecisionPayload): ResponseDecision {
        val decision = payload.toDecision()
        val text = decision.text
        if (text.isNullOrBlank()) {
            _outcome.value = ChatOutcome.Decided(ResponseAction.SILENT)
            return ResponseDecision.Silent
        }

        // 5. 长度裁剪：不允许把儿童对话变成长篇科普（方案 §99 要求 7）
        val shortened = shorten(text)

        // 6. 安全检查（方案 §53）：必须卡在 LLM 与 TTS 之间
        return when (val verdict = safetyFilter.checkOutput(shortened)) {
            SafetyVerdict.Allow -> {
                _outcome.value = ChatOutcome.Decided(actionOf(decision))
                decision.withText(shortened)
            }

            is SafetyVerdict.Replace -> {
                Logger.w(TAG) { "AI 输出命中「${verdict.category.label}」，已替换为安全话术" }
                _outcome.value = ChatOutcome.Blocked(verdict.category)
                decision.withText(verdict.safeText)
            }

            is SafetyVerdict.Block -> {
                Logger.w(TAG) { "AI 输出命中「${verdict.category.label}」，已拦截" }
                _outcome.value = ChatOutcome.Blocked(verdict.category)
                ResponseDecision.Silent
            }
        }
    }

    /**
     * 裁剪过长的回复（方案 §99 要求 7：不允许把儿童对话变成长篇科普）。
     *
     * 断点优先级：
     * ```text
     * 1. 句末标点（。！？）—— 读起来最完整
     * 2. 逗号 / 顿号       —— 退而求其次，至少不是断在词中间
     * 3. 硬截 + 省略号     —— 让 TTS 的语调有个收尾
     * ```
     */
    internal fun shorten(text: String): String {
        val trimmed = text.trim()
        if (trimmed.length <= config.maxResponseChars) return trimmed

        val window = trimmed.take(config.maxResponseChars)

        window.indexOfLast { it in SENTENCE_ENDINGS }
            .takeIf { it > 0 }
            ?.let { return window.substring(0, it + 1) }

        window.indexOfLast { it in SOFT_BOUNDARIES }
            .takeIf { it > 0 }
            ?.let { return window.substring(0, it + 1) }

        return window.trimEnd() + "……"
    }

    private fun actionOf(decision: ResponseDecision): ResponseAction = when (decision) {
        ResponseDecision.Silent -> ResponseAction.SILENT
        is ResponseDecision.Backchannel -> ResponseAction.BACKCHANNEL
        is ResponseDecision.Question -> ResponseAction.QUESTION
        is ResponseDecision.FullResponse -> ResponseAction.RESPONSE
    }

    private fun ResponseDecision.withText(newText: String): ResponseDecision = when (this) {
        ResponseDecision.Silent -> ResponseDecision.Silent
        is ResponseDecision.Backchannel -> ResponseDecision.Backchannel(newText)
        is ResponseDecision.Question -> ResponseDecision.Question(newText)
        is ResponseDecision.FullResponse -> ResponseDecision.FullResponse(newText)
    }

    private companion object {
        const val TAG = "ChatEngine"

        val SENTENCE_ENDINGS = setOf('。', '！', '？', '!', '?', '～', '~', '\n')

        /** 退而求其次的断点。 */
        val SOFT_BOUNDARIES = setOf('，', '、', '；', ',', ';')
    }
}

/** 取出 [ResponseDecision] 携带的文本；[ResponseDecision.Silent] 返回 `null`。 */
val ResponseDecision.text: String?
    get() = when (this) {
        ResponseDecision.Silent -> null
        is ResponseDecision.Backchannel -> text
        is ResponseDecision.Question -> text
        is ResponseDecision.FullResponse -> text
    }
