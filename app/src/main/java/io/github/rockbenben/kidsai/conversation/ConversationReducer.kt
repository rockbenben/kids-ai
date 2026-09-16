package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.util.EngineException
import io.github.rockbenben.kidsai.util.toUserMessage

/**
 * 状态迁移的**纯函数**实现（方案 §10）。
 *
 * 之所以把状态机单独抽出来，是因为它是整个项目最需要被反复验证的部分：
 * 抢话、漏听、打断失败这类问题，本质都是状态迁移错了。
 * 纯函数意味着可以用单元测试把每一条边都覆盖到，不需要真机、不需要麦克风。
 *
 * 完整状态图（方案 §10）：
 * ```text
 * IDLE → LISTENING → CHILD_SPEAKING → POSSIBLE_END
 *                                       ├─ incomplete → WAITING_FOR_CONTINUATION ─┐
 *                                       └─ complete   → THINKING → RESPONSE ──────┤
 *                                                                                 ▼
 *                                                                            LISTENING
 * ```
 */
object ConversationReducer {

    fun reduce(state: ConversationState, event: ConversationEvent): ConversationState =
        when (event) {

            // -----------------------------------------------------------------
            // 生命周期
            // -----------------------------------------------------------------

            ConversationEvent.Start -> when (state) {
                ConversationState.Idle, is ConversationState.Error -> ConversationState.Starting
                else -> state
            }

            ConversationEvent.EngineReady -> when (state) {
                ConversationState.Starting -> ConversationState.Listening
                else -> state
            }

            ConversationEvent.Stop ->
                if (state is ConversationState.Idle) state else ConversationState.Idle

            // -----------------------------------------------------------------
            // 孩子说话
            // -----------------------------------------------------------------

            ConversationEvent.SpeechStarted -> when (state) {
                ConversationState.Listening,
                ConversationState.Starting,
                is ConversationState.WaitingForContinuation,
                // AI 说话期间检测到孩子语音 = Barge-in（方案 §35）
                is ConversationState.Speaking,
                is ConversationState.PreparingResponse,
                // ⚠️ 「正在想」也要算 AI 占用中。
                //
                // 这里原本把 `Thinking` 和 `Idle` / `Error` 一起归成
                // 「脏数据，忽略」—— 而它不是脏数据：`Thinking` 是 LLM 那
                // 一到几秒的往返，孩子完全可能在这段时间里又说了一句。
                //
                // 忽略的后果是**两头都丢**：
                // ```text
                // 那句话已经被完整识别出来了（音频管道是无条件送 ASR 的），
                // 却进不了状态机 —— 既不成一轮，也不留痕迹；
                // 而 AI 醒过来之后照样把**上一个问题**的答案说出来。
                // ```
                // 孩子看到的是「答非所问」，而他那句话一个字都没留下。
                // （这个缺口是 2026-09-18 用一条集成用例钉出来的。）
                is ConversationState.Thinking,
                -> ConversationState.ChildSpeaking()

                is ConversationState.ChildSpeaking -> state
                // Idle / Error 时收到语音上报，那才是脏数据。
                else -> state
            }

            is ConversationEvent.PartialTranscript -> when (state) {
                is ConversationState.ChildSpeaking -> state.copy(partialText = event.text)
                // 等待过程中 ASR 又出结果，说明孩子继续说下去了。
                is ConversationState.WaitingForContinuation ->
                    ConversationState.ChildSpeaking(event.text)
                else -> state
            }

            is ConversationEvent.FinalTranscript -> when (state) {
                // final 只代表「这一小段识别结束」，不代表 turn 结束。
                is ConversationState.ChildSpeaking -> state.copy(partialText = event.text)
                is ConversationState.WaitingForContinuation -> state.copy(text = event.text)
                else -> state
            }

            // ⚠️ 这是一个**有意的空实现**，不是「忘了接」。
            //
            // 它由方案 §9 的事件清单登记，但**客户端不会发它** ——
            // 扫描器里那条「有人处理、有人测，但没有生产者」的判据会把它列出来，
            // 基线里有它的条目和理由（tools/unwired-baseline.txt）。
            //
            // 原因是方案 §16 的判断已经在上游做完了：引擎在 `onTurnEnded` 里
            // 用 `SpeechClassifier` 认出「这不是在跟 AI 说话」之后，
            // 直接 dispatch `AiResponseFinished` 回到监听 ——
            // 状态机里没有一个「噪音」态可进，发这个事件只会是空转。
            //
            // 为什么留着：它属于方案 §9 那张事件清单的**登记**。
            // 删掉的话，将来有人要给噪音加状态时会先去找「有没有这个类型」，
            // 找不到就自己造一个字符串 —— 于是协议定义分裂成两处。
            // 留着的成本是零。
            is ConversationEvent.NoiseDetected -> state

            // -----------------------------------------------------------------
            // Turn 判定
            // -----------------------------------------------------------------

            ConversationEvent.PossibleSpeechEnd -> when (state) {
                is ConversationState.ChildSpeaking -> ConversationState.WaitingForContinuation(
                    text = state.partialText.orEmpty(),
                    elapsedMs = 0L,
                )
                else -> state
            }

            is ConversationEvent.SilenceProgress -> when (state) {
                is ConversationState.WaitingForContinuation -> state.copy(elapsedMs = event.elapsedMs)
                else -> state
            }

            ConversationEvent.ConfirmSpeechEnd -> when (state) {
                is ConversationState.ChildSpeaking ->
                    ConversationState.Thinking(state.partialText.orEmpty())
                is ConversationState.WaitingForContinuation ->
                    ConversationState.Thinking(state.text)
                else -> state
            }

            // -----------------------------------------------------------------
            // AI 回复
            // -----------------------------------------------------------------

            ConversationEvent.AiResponseStarted -> when (state) {
                is ConversationState.Thinking -> ConversationState.PreparingResponse(state.text)
                else -> state
            }

            ConversationEvent.AiSpeechStarted -> when (state) {
                is ConversationState.PreparingResponse -> ConversationState.Speaking(state.text)
                is ConversationState.Thinking -> ConversationState.Speaking(state.text)
                else -> state
            }

            ConversationEvent.AiResponseFinished -> when (state) {
                // 决定不回复（SILENT）：从 Thinking 直接回到监听。
                is ConversationState.Thinking -> ConversationState.Listening
                is ConversationState.PreparingResponse -> ConversationState.Listening
                is ConversationState.Speaking -> ConversationState.Listening
                else -> state
            }

            ConversationEvent.UserInterrupted -> when (state) {
                // 方案 §34：停止 TTS → 清空剩余音频 → **立即切换 Listening**。
                //
                // 这里刻意不用 ChildSpeaking：UI 主动打断时孩子**不一定**在说话，
                // 而 ChildSpeaking 没有任何超时兜底 —— 孩子不开口就会永远卡在那里。
                //
                // VAD 驱动的 barge-in 走的是 SpeechStarted 事件（方案 §35），
                // 那条路径确实应该进 ChildSpeaking，不受这里影响。
                is ConversationState.Speaking,
                is ConversationState.PreparingResponse,
                // ⚠️ 「正在想」也要算进来。
                //
                // 漏掉它的话，在 AI 思考的那几秒里按「手动打断（调试用）」是
                // **完全没有反应**的 —— 而它恰恰是用来验证打断路径的调试入口，
                // 一个点了没效果的调试按钮比没有更误导人。
                is ConversationState.Thinking,
                -> ConversationState.Listening

                else -> state
            }

            // -----------------------------------------------------------------
            // 错误
            // -----------------------------------------------------------------

            is ConversationEvent.Error -> {
                // ⚠️ **刻意不回退到 `throwable.message`。**
                //
                // 这个字符串有两个去处，两个都不该看到原文：
                // ```text
                // 1. 会话界面上以红字显示（ConversationScreen）—— 给家长 / 孩子看的
                // 2. lastError → 「复制诊断信息」—— 那份报告是要**贴出去**的
                // ```
                // 而 `t.message` 可能是 OkHttp 的
                // 「Failed to connect to /192.168.1.5:8080」之类 ——
                // 既不是中文，还可能带上内网地址、URL 甚至请求体（方案 §55 / §56）。
                //
                // 非 [EngineException] 的异常本来就属于「不该发生」的那一类：
                // 抛出处已经 `Logger.e(TAG, t)` 记了原文，这里只留**类名**——
                // 类名不含任何内容，却是从用户手机上唯一能拿到的线索
                // （报告里没有它，就只能猜「是超时？是权限？还是框架抛的？」）。
                val message = when (val t = event.throwable) {
                    is EngineException -> t.error.toUserMessage()
                    else -> "出了一点小问题（${t::class.java.simpleName}）"
                }
                ConversationState.Error(message)
            }
        }
}
