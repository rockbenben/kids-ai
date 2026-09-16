package io.github.rockbenben.kidsai.turn

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 方案 §98「必须测试」清单的逐条对照。
 *
 * 单独建一个文件是为了可追溯：规范里写明的每一条验收场景，
 * 都能在这里一一对应找到，而不是散落在一堆用例里。
 *
 * ```text
 * “爸爸今天给我买了一个”      => WAIT
 * “爸爸今天给我买了一个奥特曼” => END
 * “然后……”                  => WAIT
 * “我今天特别开心。”          => END
 * “嗯……”                    => WAIT
 * 咳嗽/笑声/噪音             => 不应触发 END
 * ```
 */
class TurnDetectorSpecTest {

    private val detector = DefaultTurnDetector()

    /** 模拟「孩子说完这句话之后一直静音」，返回静音到 [silenceMs] 时的判定。 */
    private fun judgeAfterSilence(text: String?, silenceMs: Long): TurnEvaluation = runBlocking {
        detector.reset()
        detector.onSpeechStarted()
        if (text != null) detector.onFinalText(text)
        detector.onSilence(silenceMs)
    }

    // -----------------------------------------------------------------------
    // §98 清单
    // -----------------------------------------------------------------------

    @Test
    fun `爸爸今天给我买了一个 应判 WAIT`() {
        val result = judgeAfterSilence("爸爸今天给我买了一个", silenceMs = 2_000)

        assertEquals(TurnDecision.WAIT, result.decision)
        assertEquals(TurnReason.SEMANTIC_INCOMPLETE, result.reason)
    }

    @Test
    fun `爸爸今天给我买了一个奥特曼 应判 END`() {
        val result = judgeAfterSilence("爸爸今天给我买了一个奥特曼", silenceMs = 1_800)

        assertEquals(TurnDecision.END, result.decision)
    }

    @Test
    fun `然后省略号 应判 WAIT`() {
        val result = judgeAfterSilence("然后……", silenceMs = 2_000)

        assertEquals(TurnDecision.WAIT, result.decision)
    }

    @Test
    fun `我今天特别开心句号 应判 END`() {
        val result = judgeAfterSilence("我今天特别开心。", silenceMs = 1_800)

        assertEquals(TurnDecision.END, result.decision)
        assertEquals(TurnReason.SEMANTIC_COMPLETE, result.reason)
    }

    @Test
    fun `嗯省略号 应判 WAIT`() {
        val result = judgeAfterSilence("嗯……", silenceMs = 2_000)

        assertEquals(
            "「嗯……」是孩子在思考，不是在回答（方案 §98）",
            TurnDecision.WAIT,
            result.decision,
        )
    }

    @Test
    fun `噪音没有识别文本时不应触发 END`() {
        // 咳嗽 / 笑声 / 碰撞 / 电视声：VAD 可能报「有人声」，
        // 但 ASR 不会给出文本。这种情况不能结束 turn。
        val result = judgeAfterSilence(text = null, silenceMs = 2_000)

        assertEquals(TurnDecision.WAIT, result.decision)
        assertEquals(TurnReason.NO_TEXT, result.reason)
    }

    @Test
    fun `噪音也不会让会话永远卡在等待里`() {
        val result = judgeAfterSilence(text = null, silenceMs = 4_000)

        assertEquals(TurnDecision.END, result.decision)
        assertEquals(TurnReason.MAX_WAIT_EXCEEDED, result.reason)
    }

    // -----------------------------------------------------------------------
    // 对照：完整句与未完成句在同一个静音时长下必须给出不同结论
    // -----------------------------------------------------------------------

    @Test
    fun `同样停顿两秒，完整句与未完成句的结论必须不同`() {
        val incomplete = judgeAfterSilence("爸爸今天给我买了一个", silenceMs = 2_000)
        val complete = judgeAfterSilence("我今天特别开心。", silenceMs = 2_000)

        assertEquals(TurnDecision.WAIT, incomplete.decision)
        assertEquals(TurnDecision.END, complete.decision)
        assertNotEquals(incomplete.decision, complete.decision)
    }

    @Test
    fun `各种省略号写法都会被识别为未说完`() {
        listOf("然后……", "然后…", "然后...", "嗯……", "我我我……").forEach { text ->
            val result = judgeAfterSilence(text, silenceMs = 2_000)
            assertEquals("「$text」应判 WAIT", TurnDecision.WAIT, result.decision)
        }
    }
}
