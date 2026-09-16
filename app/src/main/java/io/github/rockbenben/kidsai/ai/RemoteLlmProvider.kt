package io.github.rockbenben.kidsai.ai

import io.github.rockbenben.kidsai.ai.provider.StreamingSentenceSplitter
import io.github.rockbenben.kidsai.network.AiResponsePayload
import io.github.rockbenben.kidsai.network.NetworkState
import io.github.rockbenben.kidsai.network.ServerErrorOwner
import io.github.rockbenben.kidsai.network.ownerOf
import io.github.rockbenben.kidsai.network.WsCodec
import io.github.rockbenben.kidsai.network.WsEnvelope
import io.github.rockbenben.kidsai.network.WsFrame
import io.github.rockbenben.kidsai.network.WebSocketClient
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * 通过自建 Backend 的 WebSocket 通道请求 LLM（方案 §38 / §99 要求 10 / 11）。
 *
 * ```text
 * Android → 一条 WebSocket → Backend → LLM
 * ```
 *
 * 客户端**只知道 Backend 的地址**，不知道模型是谁、密钥是什么（方案 §45）。
 *
 * 协议时序：
 * ```text
 * 上行  turn.completed { seq = turnId, text = userPrompt, payload = { systemPrompt } }
 * 下行  ai.decision        { action, emotion }        ← 可选，先告诉客户端打算怎么回
 *       ai.response.delta  { text }                  ← 可选，流式片段
 *       ai.response.done   { action, text, ... }     ← 结束，带完整结果
 * ```
 *
 * 关联方式：下行消息的 `seq` 需要回传请求里的 `turnId`。
 * 如果后端没有回传（很多简单实现会忘），且当前只有一轮在等，就认为是它 ——
 * 这类容错能省掉一轮无谓的联调。
 */
class RemoteLlmProvider(
    private val client: WebSocketClient,
    private val scope: CoroutineScope,
) : LlmProvider {

    override val name: String = NAME

    private val pending = ConcurrentHashMap<Long, PendingTurn>()

    private val collectorMutex = Mutex()

    private var collectorJob: Job? = null

    override suspend fun decide(request: LlmRequest, onSentence: (String) -> Unit): LlmResult {
        if (client.state.value != NetworkState.CONNECTED) {
            // 未连接不是错误，而是一种正常状态（方案 §84）。
            Logger.d(TAG) { "WebSocket 未连接，本轮不做 LLM 决策" }
            return LlmResult.Unavailable
        }

        ensureCollector()

        val turn = PendingTurn(request.turnId, onSentence)
        pending[request.turnId] = turn

        return try {
            val sent = client.send(
                WsCodec.turnCompleted(
                    sessionId = request.sessionId,
                    turnId = request.turnId,
                    systemPrompt = request.systemPrompt,
                    userPrompt = request.userPrompt,
                ),
            )
            if (!sent) {
                LlmResult.Failure(EngineError.NetworkUnavailable, "无法发送请求")
            } else {
                turn.await()
            }
        } finally {
            pending.remove(request.turnId)
        }
    }

    // -----------------------------------------------------------------------
    // 内部实现
    // -----------------------------------------------------------------------

    private suspend fun ensureCollector() {
        collectorMutex.withLock {
            if (collectorJob?.isActive == true) return
            collectorJob = scope.launch {
                client.incoming().collect { frame ->
                    if (frame is WsFrame.Text) dispatch(frame.envelope)
                }
            }
        }
    }

    private fun dispatch(envelope: WsEnvelope) {
        val turn = resolveTurn(envelope) ?: return

        WsCodec.parseDelta(envelope)?.let { delta ->
            turn.onDelta(delta)
            return
        }
        WsCodec.parseAiDecision(envelope)?.let { payload ->
            turn.onDecision(payload)
            return
        }
        WsCodec.parseAiResponse(envelope)?.let { payload ->
            turn.onDone(payload)
            return
        }
        WsCodec.parseError(envelope)?.let { error ->
            // 同上（见 [ServerErrorOwner]）：三个 Remote*Provider 共用一条 WebSocket，
            // 只有属于对话模型的报错才该让这一轮失败。
            if (ownerOf(error.code) == ServerErrorOwner.Llm) {
                turn.onFailure(error.message)
            } else {
                Logger.d(TAG) { "这条报错不属于对话模型（${error.code}），留给对应的那一路" }
            }
        }
    }

    private fun resolveTurn(envelope: WsEnvelope): PendingTurn? {
        envelope.seq?.let { seq -> pending[seq]?.let { return it } }
        // 后端没回传 seq 时的兜底：只有一轮在等就认为是它。
        return if (pending.size == 1) pending.values.first() else null
    }

    /**
     * 一轮请求的等待状态。
     *
     * 把「流式片段」和「最终结果」分开：后端可能只发最终结果（简单实现），
     * 也可能边生成边发片段（体验更好），两种都要能用。
     */
    private class PendingTurn(
        val turnId: Long,
        private val sentenceSink: (String) -> Unit,
    ) {

        private val buffer = StringBuilder()

        private var earlyAction: String? = null
        private var earlyEmotion: String? = null

        /**
         * 见 [LlmProvider.decide] 的约定：交出去的必须是**完整句子**。
         *
         * ⚠️ 后端发来的是「回复文本的片段」，而片段之间没有对齐到句子边界 ——
         * 直接转交出去的话，上层会拿半句话去合成（「恐龙生活在很久很久以」），
         * 而且一句话会被切成好几次请求。
         */
        private val splitter = StreamingSentenceSplitter()

        private val completion = CompletableDeferred<LlmResult>()

        fun onDelta(text: String) {
            if (text.isEmpty()) return
            val accumulated = synchronized(buffer) {
                buffer.append(text)
                buffer.toString()
            }

            // ⚠️ 用 `accept`（纯文本）而不是 `acceptRawJson`：
            // 后端发的是**已经抠出来的回复文本**（见 backend/src/session.js
            // 的 `aiResponseDelta`），不是模型原始输出的 JSON 外壳。
            splitter.accept(accumulated).forEach(sentenceSink)
        }

        fun onDecision(payload: AiResponsePayload) {
            earlyAction = payload.action ?: earlyAction
            earlyEmotion = payload.emotion ?: earlyEmotion
        }

        fun onDone(payload: AiResponsePayload) {
            val accumulated = synchronized(buffer) { buffer.toString() }
            val text = payload.text?.takeIf { it.isNotBlank() } ?: accumulated
            val action = payload.action
                ?: earlyAction
                ?: if (text.isBlank()) SILENT_ACTION else RESPONSE_ACTION

            completion.complete(
                LlmResult.Success(
                    LlmDecisionPayload(
                        action = action,
                        text = text,
                        emotion = payload.emotion ?: earlyEmotion,
                        shouldContinueListening = payload.shouldContinueListening ?: true,
                    ),
                ),
            )
        }

        fun onFailure(message: String) {
            completion.complete(LlmResult.Failure(EngineError.Unknown(message), message))
        }

        suspend fun await(): LlmResult = completion.await()
    }

    companion object {
        const val NAME = "remote"

        private const val TAG = "RemoteLlm"

        private const val SILENT_ACTION = "silent"
        private const val RESPONSE_ACTION = "response"
    }
}
