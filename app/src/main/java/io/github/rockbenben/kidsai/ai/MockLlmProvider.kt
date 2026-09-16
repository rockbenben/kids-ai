package io.github.rockbenben.kidsai.ai

import io.github.rockbenben.kidsai.ai.provider.SentenceSplitter
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.Logger
import java.util.concurrent.atomic.AtomicInteger

/**
 * 可编程的假 LLM（方案 §99 要求 12）。
 *
 * 用途：
 * - **单元测试**：让 [RemoteChatEngine] 的决策流程可以在没有后端、没有密钥、
 *   没有网络的情况下被完整验证；
 * - **离线演示**：想在真机上看看「决策 → 状态机」这条链路时，
 *   可以把它接进 AppContainer（默认**不**接，避免伪造出并不存在的 AI 能力）。
 *
 * 默认行为刻意做得「像模像样」：孩子说了话，先给一个短反馈。
 * 但它**不是** AI，只是脚本回放，所以类名里带 Mock。
 */
class MockLlmProvider(
    providerName: String = NAME,
    private val responses: MutableList<LlmResult> = mutableListOf(),
) : LlmProvider {

    override val name: String = providerName

    /** 收到过的请求，按顺序记录，方便断言 Prompt 内容。 */
    val requests: MutableList<LlmRequest> = mutableListOf()

    /** 队列用尽后返回的结果。 */
    var defaultResult: LlmResult = LlmResult.Success(
        LlmDecisionPayload(action = "backchannel", text = "嗯嗯。"),
    )

    /**
     * 是否模拟流式输出。
     *
     * 打开后会把回复**按句**分批交出去（而不是一次性给整段），
     * 用来验证「TTS 拿到第一句就开始合成」这条路径。
     *
     * ⚠️ 以前这里是**按字符**发的。接口约定改成「完整句子」之后，
     * 逐字发出去的含义就完全变了：上层会一个字一个字地调合成，
     * 而且每一句都会被读成独立的一句话。模拟必须和真机同形，
     * 所以现在用的是生产代码那条路上同一个切分器。
     */
    var streaming: Boolean = false

    /**
     * 流式模式下，句子之间的间隔。
     *
     * 集成测试里调大一点，才能观察到「第一句已经在合成了，而模型还在写第二句」——
     * 不隔开的话两句会在一瞬间交完，时间上分不出来，
     * 于是「提前」这件事等于没测到。
     */
    var streamingGapMs: Long = 0

    /**
     * 模拟响应耗时。
     *
     * 集成测试里把它调大一点，才能观察到 `Thinking` 这个中间状态 ——
     * StateFlow 会合并瞬时状态，秒回的假 LLM 会让 Thinking 直接消失。
     */
    var responseDelayMs: Long = 0

    private val callCount = AtomicInteger(0)

    override suspend fun decide(request: LlmRequest, onSentence: (String) -> Unit): LlmResult {
        requests += request
        callCount.incrementAndGet()

        if (responseDelayMs > 0) {
            kotlinx.coroutines.delay(responseDelayMs)
        }

        val result = synchronized(responses) {
            if (responses.isEmpty()) defaultResult else responses.removeAt(0)
        }

        if (result is LlmResult.Success) {
            emitSentences(result.payload.text, onSentence)
        }

        Logger.d(TAG) { "MockLlmProvider 第 ${callCount.get()} 次调用 → ${result::class.simpleName}" }
        return result
    }

    /**
     * 把回复按句交出去。
     *
     * 非流式模式下一次给整段（真机上直连那条路退回非流式时就是这样）；
     * 流式模式下切成句子，最后那半句（结尾没标点）也要交出去 ——
     * 漏掉它的话，测试里看到的是「AI 少说了最后一句」，
     * 而那正是最容易被当成「随机失败」忽略掉的一类 bug。
     */
    private suspend fun emitSentences(text: String, onSentence: (String) -> Unit) {
        if (text.isBlank()) return

        if (!streaming) {
            onSentence(text)
            return
        }

        val split = SentenceSplitter.split(text)
        val parts = buildList {
            addAll(split.sentences)
            text.substring(split.consumedChars)
                .trim()
                .takeIf { it.isNotEmpty() }
                ?.let { add(it) }
        }

        parts.forEachIndexed { index, part ->
            onSentence(part)
            if (index < parts.lastIndex && streamingGapMs > 0) {
                kotlinx.coroutines.delay(streamingGapMs)
            }
        }
    }

    /** 排入一个成功响应。 */
    fun enqueue(action: ResponseAction, text: String) {
        synchronized(responses) {
            responses += LlmResult.Success(
                LlmDecisionPayload(action = action.name.lowercase(), text = text),
            )
        }
    }

    /** 排入一个失败。 */
    fun enqueueFailure(message: String = "boom", error: EngineError = EngineError.LlmTimeout) {
        synchronized(responses) { responses += LlmResult.Failure(error, message) }
    }

    /** 排入「不可用」（未配置后端）。 */
    fun enqueueUnavailable() {
        synchronized(responses) { responses += LlmResult.Unavailable }
    }

    fun reset() {
        synchronized(responses) { responses.clear() }
        requests.clear()
        callCount.set(0)
    }

    companion object {
        const val NAME = "mock"

        private const val TAG = "MockLlm"
    }
}
