package io.github.rockbenben.kidsai.turn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Turn 时序配置（方案 §21）。
 *
 * 这里的默认值直接决定「AI 会不会抢话」，所以既测默认值本身，
 * 也测自适应等待的夹紧行为。
 */
class TurnConfigTest {

    private val config = TurnConfig()

    @Test
    fun `默认值符合方案 21 的儿童模式`() {
        assertEquals(500L, config.shortSilenceMs)
        assertEquals(800L, config.baseSilenceTimeoutMs)
        assertEquals(3_000L, config.maxContinuationWaitMs)
    }

    @Test
    fun `基础等待对齐实时语音助手的量级 —— 不再靠「等得久」防抢话`() {
        // ## 这条断言 2026-09-18 **反过来了**
        //
        // 它原来叫「儿童模式的等待时间明显比普通语音助手更耐心」，
        // 断言的是 `baseSilenceTimeoutMs >= 1500`（当时是 1800）。
        //
        // 而真机反馈把这个取舍推翻了：
        // > 不要总是等着，就等个 n 秒之后才弄……希望跟豆包对话一样快
        //
        // 1800 的代价是**每一轮**都慢 1.8 秒，换来的是「更少抢话」——
        // 而防抢话的职责本来就不该由定时器承担，应该由
        // `DefaultTurnDetector` 的语义判定（明显没说完就继续等）承担。
        //
        // 所以现在断言的是**相反**的方向：基础等待要落在实时语音助手的量级
        // （豆包一类约 500~1000ms），而不是「比它们更耐心」。
        assertTrue(
            "基础等待 ${config.baseSilenceTimeoutMs}ms 应当落在实时语音助手的量级（<=1000ms）",
            config.baseSilenceTimeoutMs <= 1_000L,
        )
        assertTrue(
            "但也不能短到「一停就抢话」：${config.baseSilenceTimeoutMs}ms",
            config.baseSilenceTimeoutMs >= 400L,
        )
    }

    @Test
    fun `没有历史停顿时使用基础等待时间`() {
        assertEquals(800L, config.effectiveSilenceTimeoutMs(0))
        assertEquals(800L, config.effectiveSilenceTimeoutMs(-1))
    }

    @Test
    fun `孩子在句子中间停顿过就相应延长等待`() {
        assertEquals(1_800L, config.effectiveSilenceTimeoutMs(1_000))
        assertEquals(1_300L, config.effectiveSilenceTimeoutMs(500))
    }

    @Test
    fun `自适应等待不会超过兜底上限`() {
        assertEquals(3_000L, config.effectiveSilenceTimeoutMs(5_000))
        assertEquals(3_000L, config.effectiveSilenceTimeoutMs(2_200))
    }

    @Test
    fun `自适应等待只延长不缩短`() {
        // 传入很小的停顿也不会让等待时间短于基础值
        assertTrue(
            "实际 ${config.effectiveSilenceTimeoutMs(1)}",
            config.effectiveSilenceTimeoutMs(1) >= config.baseSilenceTimeoutMs,
        )
        assertTrue(
            "负数停顿也要被兜住",
            config.effectiveSilenceTimeoutMs(-100) >= config.baseSilenceTimeoutMs,
        )
    }

    @Test
    fun `非法配置会被直接拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            TurnConfig(shortSilenceMs = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            // 基础等待不能小于短静音阈值，否则「可能结束」这个状态永远不会出现
            TurnConfig(shortSilenceMs = 1_000, baseSilenceTimeoutMs = 500)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TurnConfig(baseSilenceTimeoutMs = 3_000, maxContinuationWaitMs = 1_000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TurnConfig(incompleteConfidenceThreshold = 1.5f)
        }
    }

    @Test
    fun `可以用更短的时序构造，便于测试`() {
        // ⚠️ 「拿不准时额外等多久」也要一起缩小 —— 否则会撞上
        // `baseSilenceTimeoutMs + uncertainExtraWaitMs <= maxContinuationWaitMs`
        // 这条校验（那一支必须能在兜底上限之前到达，否则等于没生效）。
        val fast = TurnConfig(
            shortSilenceMs = 100,
            baseSilenceTimeoutMs = 200,
            maxContinuationWaitMs = 400,
            minAdaptiveWaitMs = 200,
            uncertainExtraWaitMs = 100,
            // 同理：「等最终识别结果」的上限也要一起缩小，
            // 否则会撞上 `waitingFinalAsrMaxMs <= maxContinuationWaitMs`。
            waitingFinalAsrMaxMs = 150,
        )

        assertEquals(200L, fast.effectiveSilenceTimeoutMs(0))
        assertEquals(400L, fast.effectiveSilenceTimeoutMs(500))
    }
}
