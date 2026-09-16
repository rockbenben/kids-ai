package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 状态机测试（方案 §10 / §61 / §101）。
 *
 * 这是整个项目最值得反复跑的测试：
 * 抢话、漏听、打断失败这些问题，本质都是状态迁移错了。
 * 因为 reducer 是纯函数，这里不需要麦克风、不需要真机。
 */
class ConversationReducerTest {

    private fun reduce(
        state: ConversationState,
        event: ConversationEvent,
    ): ConversationState = ConversationReducer.reduce(state, event)

    // -----------------------------------------------------------------------
    // 生命周期
    // -----------------------------------------------------------------------

    @Test
    fun `Idle 收到 Start 进入 Starting`() {
        assertEquals(
            ConversationState.Starting,
            reduce(ConversationState.Idle, ConversationEvent.Start),
        )
    }

    @Test
    fun `Error 状态下允许重新 Start`() {
        assertEquals(
            ConversationState.Starting,
            reduce(ConversationState.Error("boom"), ConversationEvent.Start),
        )
    }

    @Test
    fun `已经在监听时重复 Start 不会重置状态`() {
        assertEquals(
            ConversationState.Listening,
            reduce(ConversationState.Listening, ConversationEvent.Start),
        )
    }

    @Test
    fun `音频链路就绪后进入 Listening`() {
        assertEquals(
            ConversationState.Listening,
            reduce(ConversationState.Starting, ConversationEvent.EngineReady),
        )
    }

    @Test
    fun `Stop 从任意状态回到 Idle`() {
        val states = listOf(
            ConversationState.Listening,
            ConversationState.ChildSpeaking("你好"),
            ConversationState.WaitingForContinuation("然后", 900),
            ConversationState.Thinking("然后"),
            ConversationState.Speaking("然后呢"),
            ConversationState.Error("boom"),
        )

        states.forEach { state ->
            assertEquals(
                "state=$state",
                ConversationState.Idle,
                reduce(state, ConversationEvent.Stop),
            )
        }
    }

    // -----------------------------------------------------------------------
    // 孩子说话
    // -----------------------------------------------------------------------

    @Test
    fun `监听中检测到人声进入 ChildSpeaking`() {
        assertEquals(
            ConversationState.ChildSpeaking(null),
            reduce(ConversationState.Listening, ConversationEvent.SpeechStarted),
        )
    }

    @Test
    fun `partial 文本会持续更新`() {
        val speaking = ConversationState.ChildSpeaking("我")
        val updated = reduce(speaking, ConversationEvent.PartialTranscript("我今天在"))

        assertEquals(ConversationState.ChildSpeaking("我今天在"), updated)
    }

    @Test
    fun `final 文本不会结束 turn`() {
        val speaking = ConversationState.ChildSpeaking("我今天在学校")
        val updated = reduce(speaking, ConversationEvent.FinalTranscript("我今天在学校"))

        // 仍然是 ChildSpeaking —— final 只是「这一小段识别结束」
        assertEquals(ConversationState.ChildSpeaking("我今天在学校"), updated)
    }

    @Test
    fun `等待期间又出现 partial 说明孩子继续说下去了`() {
        val waiting = ConversationState.WaitingForContinuation("爸爸今天给我买了一个", 900)
        val updated = reduce(waiting, ConversationEvent.PartialTranscript("爸爸今天给我买了一个奥特曼"))

        assertEquals(ConversationState.ChildSpeaking("爸爸今天给我买了一个奥特曼"), updated)
    }

    @Test
    fun `噪声不会改变任何状态`() {
        val speaking = ConversationState.ChildSpeaking("我在说话")

        assertEquals(
            speaking,
            reduce(speaking, ConversationEvent.NoiseDetected("cough")),
        )
        assertEquals(
            ConversationState.Listening,
            reduce(ConversationState.Listening, ConversationEvent.NoiseDetected("tv")),
        )
    }

    @Test
    fun `Idle 状态下收到语音上报会被忽略`() {
        assertEquals(
            ConversationState.Idle,
            reduce(ConversationState.Idle, ConversationEvent.SpeechStarted),
        )
    }

    // -----------------------------------------------------------------------
    // Turn 判定（方案 §61 的三个关键场景）
    // -----------------------------------------------------------------------

    @Test
    fun `场景一 未完成的句子进入等待而不是直接回复`() {
        val speaking = ConversationState.ChildSpeaking("爸爸今天给我买了一个")

        val waiting = reduce(speaking, ConversationEvent.PossibleSpeechEnd)

        assertTrue("应当进入等待", waiting is ConversationState.WaitingForContinuation)
        assertEquals(
            "爸爸今天给我买了一个",
            (waiting as ConversationState.WaitingForContinuation).text,
        )
    }

    @Test
    fun `场景二 语义完整时确认结束后才进入 Thinking`() {
        val waiting = ConversationState.WaitingForContinuation("爸爸今天给我买了一个奥特曼", 1_800)

        val thinking = reduce(waiting, ConversationEvent.ConfirmSpeechEnd)

        assertEquals(ConversationState.Thinking("爸爸今天给我买了一个奥特曼"), thinking)
    }

    @Test
    fun `场景三 以然后结尾的句子继续等待`() {
        val speaking = ConversationState.ChildSpeaking("然后")

        val waiting = reduce(speaking, ConversationEvent.PossibleSpeechEnd)

        // reducer 只负责「进入等待」；到底等多久由 TurnDetector 决定（Phase 4）
        assertTrue(waiting is ConversationState.WaitingForContinuation)
    }

    @Test
    fun `等待时长可以被更新`() {
        val waiting = ConversationState.WaitingForContinuation("然后", 0)
        val updated = reduce(waiting, ConversationEvent.SilenceProgress(1_100))

        assertEquals(ConversationState.WaitingForContinuation("然后", 1_100), updated)
    }

    @Test
    fun `没有文本时确认结束也不会崩`() {
        val thinking = reduce(ConversationState.ChildSpeaking(null), ConversationEvent.ConfirmSpeechEnd)

        assertEquals(ConversationState.Thinking(""), thinking)
    }

    // -----------------------------------------------------------------------
    // AI 回复
    // -----------------------------------------------------------------------

    @Test
    fun `完整回复链路 Thinking 到 Speaking 再回到 Listening`() {
        var state: ConversationState = ConversationState.Thinking("今天在学校怎么样")

        state = reduce(state, ConversationEvent.AiResponseStarted)
        assertEquals(ConversationState.PreparingResponse("今天在学校怎么样"), state)

        state = reduce(state, ConversationEvent.AiSpeechStarted)
        assertEquals(ConversationState.Speaking("今天在学校怎么样"), state)

        state = reduce(state, ConversationEvent.AiResponseFinished)
        assertEquals(ConversationState.Listening, state)
    }

    @Test
    fun `AI 决定不回复时从 Thinking 直接回到 Listening`() {
        val state = reduce(
            ConversationState.Thinking("然后我就继续玩了"),
            ConversationEvent.AiResponseFinished,
        )

        assertEquals(ConversationState.Listening, state)
    }

    // -----------------------------------------------------------------------
    // Barge-in（方案 §35 / §63）
    // -----------------------------------------------------------------------

    @Test
    fun `AI 说话期间孩子插话直接进入 ChildSpeaking`() {
        val state = reduce(ConversationState.Speaking("其实恐龙生活在很久很久以前"), ConversationEvent.SpeechStarted)

        assertEquals(ConversationState.ChildSpeaking(null), state)
    }

    @Test
    fun `打断事件让 Speaking 回到 Listening`() {
        // 方案 §34：停止 TTS → 清空剩余音频 → 立即切换 Listening。
        // 不能进 ChildSpeaking —— UI 主动打断时孩子不一定在说话，
        // 而 ChildSpeaking 没有超时兜底，会永远卡住。
        val state = reduce(ConversationState.Speaking("其实恐龙生活在"), ConversationEvent.UserInterrupted)

        assertEquals(ConversationState.Listening, state)
    }

    @Test
    fun `准备回复阶段被打断同样回到 Listening`() {
        val state = reduce(ConversationState.PreparingResponse("其实恐龙生活在"), ConversationEvent.UserInterrupted)

        assertEquals(ConversationState.Listening, state)
    }

    @Test
    fun `思考阶段被打断也要回到 Listening`() {
        // ⚠️ 漏掉 `Thinking` 的话，在 AI 思考的那几秒里按「手动打断（调试用）」
        // 是**完全没有反应**的 —— 而它恰恰是用来验证打断路径的调试入口。
        //
        // 这条不只是状态迁移好看：引擎侧「说话之前先确认这一轮还是我的」
        // 判的就是「状态还在不在 Thinking」。状态没被推出去 → 那份答案
        // 照样会被说出来 → 打断按钮等于不存在。
        val state = reduce(ConversationState.Thinking("恐龙是什么？"), ConversationEvent.UserInterrupted)

        assertEquals(ConversationState.Listening, state)
    }

    @Test
    fun `空闲时的打断事件被忽略`() {
        assertEquals(
            ConversationState.Listening,
            reduce(ConversationState.Listening, ConversationEvent.UserInterrupted),
        )
    }

    // -----------------------------------------------------------------------
    // 错误
    // -----------------------------------------------------------------------

    @Test
    fun `可恢复错误会带上给用户看的自然语言`() {
        val state = reduce(
            ConversationState.Listening,
            ConversationEvent.Error(EngineException(EngineError.AudioUnavailable)),
        )

        assertEquals(ConversationState.Error("麦克风暂时不可用"), state)
    }

    @Test
    fun `非 EngineException 的错误只留类名，不留异常原文`() {
        // ## ⚠️ 这条断言 2026-09-19 **反过来了**
        //
        // 它原来叫「未知错误退回到异常信息」，断言的是
        // `ConversationState.Error("something odd")` —— 也就是把
        // `throwable.message` 原样送给用户。
        //
        // 而那个字符串有两个去处，两个都不该看到原文：
        // ```text
        // 1. 会话界面上以红字显示（ConversationScreen）—— 给家长 / 孩子看的
        // 2. lastError → 「复制诊断信息」—— 那份报告是要**贴出去**的
        // ```
        // `t.message` 可能是 OkHttp 的「Failed to connect to /192.168.1.5:8080」
        // 之类：既不是中文，还可能带上内网地址、URL 甚至请求体（方案 §55 / §56）。
        //
        // 原文留给日志（抛出处 `Logger.e(TAG, t)` 已经记了）；
        // 这里只留**类名** —— 不含任何内容，却是从用户手机上唯一能拿到的线索。
        val state = reduce(
            ConversationState.Listening,
            ConversationEvent.Error(IllegalStateException("something odd")),
        )

        val message = (state as ConversationState.Error).message
        assertTrue("界面上不能出现异常原文，实际：$message", !message.contains("something odd"))
        assertTrue("要是中文，实际：$message", message.contains("出了一点小问题"))
        assertTrue(
            "要留下类名 —— 报告里没有它就只能猜「是超时？是权限？还是框架抛的？」，实际：$message",
            message.contains("IllegalStateException"),
        )
    }

    @Test
    fun `出错后可以重新开始`() {
        val error = reduce(
            ConversationState.Listening,
            ConversationEvent.Error(EngineException(EngineError.NetworkUnavailable)),
        )

        assertEquals(ConversationState.Starting, reduce(error, ConversationEvent.Start))
    }
}
