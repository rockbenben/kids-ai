package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.tts.TtsState
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 两条「孩子说了话，却什么都没发生」的提示。
 *
 * ## 它们补的是同一个洞
 *
 * 引擎里有两处**行为正确但一声不响**的降级：
 *
 * ```text
 * childText.isBlank()            注释写「疑似噪音」→ 静默跳过
 *   → 但「没有识别文本」也可能是「孩子说了话只是没被识别出来」
 *
 * ttsEngine 不可用               记下文本、跳过播放 → 静默继续
 *   → 但孩子那边是「AI 一点声音都没有」
 * ```
 *
 * 两处的处理逻辑都对（不该崩、该继续听），但**用户需要知道发生了什么** ——
 * 否则他会得出「这个 App 的语音识别是坏的」或者「AI 不理我」这两个错误结论。
 */
class NoRecognitionAlarmTest {

    // -----------------------------------------------------------------------
    // 说了话但一个字都没识别出来
    // -----------------------------------------------------------------------

    @Test
    fun `偶尔一次没识别出来不报 —— 别让横幅变成背景噪音`() {
        // 说得太轻、环境吵，偶尔一次很正常。每次都报的话用户很快就学会忽略横幅，
        // 而横幅是这个项目里唯一的「说出原因」的渠道。
        assertNull(noRecognitionMessage(turnsCompleted = 0, asrResults = 0))
        assertNull(noRecognitionMessage(turnsCompleted = 1, asrResults = 0))
    }

    @Test
    fun `连着两轮都没识别出来就报`() {
        assertNotNull(
            "两轮都一个字都没出来，那就不是偶然了",
            noRecognitionMessage(turnsCompleted = 2, asrResults = 0),
        )
        assertNotNull(noRecognitionMessage(turnsCompleted = 5, asrResults = 0))
    }

    @Test
    fun `只要识别出过一次就不报 —— 说明链路是通的`() {
        // 识别出过内容就说明整条链路是通的，剩下的只是识别质量问题，
        // 那属于「模型准不准」，不该用这条提示去解释。
        assertNull(noRecognitionMessage(turnsCompleted = 10, asrResults = 1))
        assertNull(noRecognitionMessage(turnsCompleted = 2, asrResults = 7))
    }

    @Test
    fun `文案要给出可排查的方向，而不是只说「没识别出来」`() {
        val message = noRecognitionMessage(turnsCompleted = 3, asrResults = 0)!!

        assertTrue("要说清发生了几次，实际：$message", message.contains("3"))
        assertTrue(
            "要给出「离麦克风太远 / 环境太吵 / 模型不适合」这类可排查方向，实际：$message",
            message.contains("麦克风") && message.contains("模型"),
        )
        // ⚠️ **归因 ≠ 出路。**
        //
        // 真机反馈「本机的语音识别不断提示有错漏」说的就是这一条：它一直挂着、
        // 数字一直涨，而用户不知道该做什么。这个 App 恰好有一条现成的出路
        // （换云端供应商），提示里不写，用户就只能忍着。
        //
        // 这条断言是在那次反馈之后补的 —— 原来的用例只验了「有可排查方向」，
        // 而「可排查」和「可照做」是两件事。
        assertTrue(
            "要说清去哪个设置页改，实际：$message",
            message.contains("设置 → 语音识别"),
        )
    }

    // -----------------------------------------------------------------------
    // 语音合成不可用
    // -----------------------------------------------------------------------

    @Test
    fun `TTS 不可用时必须报 —— 否则 AI 只有字没有声`() {
        val message = ttsUnavailableMessage(TtsState.Unavailable)

        assertNotNull("TTS 不可用会让 AI 一点声音都没有，必须说出来", message)
        assertTrue("要说清后果，实际：$message", message!!.contains("没有声音"))
        assertTrue(
            "要给出出路（装中文语音包 / 换引擎），实际：$message",
            message.contains("语音包"),
        )
    }

    @Test
    fun `TTS 正常时不报`() {
        assertNull(ttsUnavailableMessage(TtsState.Idle))
        assertNull(ttsUnavailableMessage(TtsState.Synthesizing))
        assertNull(ttsUnavailableMessage(TtsState.Speaking))
    }
}
