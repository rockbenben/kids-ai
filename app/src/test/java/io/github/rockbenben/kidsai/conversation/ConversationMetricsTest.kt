package io.github.rockbenben.kidsai.conversation

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话质量指标（方案 §58 / §59 / §102）。
 *
 * 这些数字的计算口径一旦搞错，后面所有「优化」都会建立在错的基准上，
 * 所以口径本身也要被测试钉住。
 */
class ConversationMetricsTest {

    private val recorder = ConversationMetricsRecorder()

    // -----------------------------------------------------------------------
    // 打断延迟（方案 §63：目标 < 300ms）
    // -----------------------------------------------------------------------

    @Test
    fun `初始状态没有任何指标`() {
        val metrics = recorder.snapshot()

        assertEquals(0L, metrics.bargeInCount)
        assertEquals(0L, metrics.lastBargeInLatencyMs)
        assertEquals(0f, metrics.falseTurnEndRate, 0.0001f)
        assertFalse("没测过就不能说「在预算内」", metrics.bargeInWithinBudget)
    }

    @Test
    fun `记录打断延迟`() {
        recorder.recordBargeIn(42)

        val metrics = recorder.snapshot()
        assertEquals(1L, metrics.bargeInCount)
        assertEquals(42L, metrics.lastBargeInLatencyMs)
        assertTrue(metrics.bargeInWithinBudget)
    }

    @Test
    fun `超过预算的打断会被标记出来`() {
        // ⚠️ 预算**从常量取**，不要写死数字。
        // 这里原来写的是 `recordBargeIn(450)` + 「450ms 已经超出 300ms 预算」——
        // 而预算后来从 300 提到了 700（真机反馈把优先级从「停得快」
        // 改成「不易被打断」），于是这条用例红了，红的理由是「预算变了」
        // 而不是「标记坏了」。
        val budget = ConversationConfig.DEFAULT_INTERRUPT_BUDGET_MS
        val over = budget + 50
        recorder.recordBargeIn(over)

        val metrics = recorder.snapshot()
        assertFalse("$over ms 已经超出 $budget ms 预算", metrics.bargeInWithinBudget)
    }

    @Test
    fun `多次打断会保留最近一次并累加次数`() {
        recorder.recordBargeIn(80)
        recorder.recordBargeIn(120)
        recorder.recordBargeIn(35)

        val metrics = recorder.snapshot()
        assertEquals(3L, metrics.bargeInCount)
        assertEquals("应保留最近一次", 35L, metrics.lastBargeInLatencyMs)
    }

    @Test
    fun `负数延迟会被忽略，但 0 是有效结果`() {
        recorder.recordBargeIn(-5)
        assertEquals("时钟异常产生的负数样本没有意义", 0L, recorder.snapshot().bargeInCount)

        // 0ms 说明「同一毫秒内就停住了」，这是最理想的结果，必须记下来
        recorder.recordBargeIn(0)
        assertEquals(1L, recorder.snapshot().bargeInCount)
        assertTrue(recorder.snapshot().bargeInWithinBudget)
    }

    // -----------------------------------------------------------------------
    // speech_to_response（方案 §58）
    // -----------------------------------------------------------------------

    @Test
    fun `记录孩子说完到 AI 开口的耗时`() {
        recorder.recordSpeechToResponse(1_240)

        val metrics = recorder.snapshot()
        assertEquals(1_240L, metrics.lastSpeechToResponseMs)
        assertEquals(1L, metrics.responseLatencySamples)
    }

    @Test
    fun `speech_to_response 也会忽略负数`() {
        recorder.recordSpeechToResponse(-1)

        assertEquals(0L, recorder.snapshot().responseLatencySamples)
    }

    // -----------------------------------------------------------------------
    // false_turn_end_rate（方案 §58）
    // -----------------------------------------------------------------------

    @Test
    fun `没有开口时抢话率为 0`() {
        assertEquals(0f, recorder.snapshot().falseTurnEndRate, 0.0001f)
    }

    @Test
    fun `抢话率等于被打断轮数除以开口轮数`() {
        repeat(4) { recorder.recordSpokenTurn() }
        recorder.recordInterruptedTurn()

        val metrics = recorder.snapshot()
        assertEquals(4L, metrics.spokenTurns)
        assertEquals(1L, metrics.interruptedTurns)
        assertEquals(0.25f, metrics.falseTurnEndRate, 0.0001f)
    }

    @Test
    fun `每轮都被打断时抢话率是 1`() {
        repeat(3) {
            recorder.recordSpokenTurn()
            recorder.recordInterruptedTurn()
        }

        assertEquals(1f, recorder.snapshot().falseTurnEndRate, 0.0001f)
    }

    // -----------------------------------------------------------------------
    // 生命周期
    // -----------------------------------------------------------------------

    @Test
    fun `reset 会清空全部指标`() {
        recorder.recordBargeIn(50)
        recorder.recordSpeechToResponse(900)
        recorder.recordSpokenTurn()
        recorder.recordInterruptedTurn()

        recorder.reset()

        val metrics = recorder.snapshot()
        assertEquals(0L, metrics.bargeInCount)
        assertEquals(0L, metrics.responseLatencySamples)
        assertEquals(0L, metrics.spokenTurns)
        assertEquals(0f, metrics.falseTurnEndRate, 0.0001f)
    }

    @Test
    fun `预算可以自定义`() {
        val strict = ConversationMetricsRecorder(bargeInBudgetMs = 100)
        strict.recordBargeIn(150)

        assertEquals(100L, strict.snapshot().bargeInBudgetMs)
        assertFalse(strict.snapshot().bargeInWithinBudget)
    }

    // -----------------------------------------------------------------------
    // 线程安全（方案 §104 第 15 项）
    // -----------------------------------------------------------------------

    @Test
    fun `并发记录不会丢样本`() = runBlocking {
        // 真实场景里打断延迟由音频管道记录、响应延迟与轮数由 TTS 收集器记录，
        // 是两个协程在并发写。字段是普通 var，不加同步就会丢更新。
        val concurrent = ConversationMetricsRecorder()
        val threads = 8
        val perThread = 500

        val workers = List(threads) {
            Thread {
                repeat(perThread) {
                    concurrent.recordBargeIn(30)
                    concurrent.recordSpokenTurn()
                }
            }
        }
        workers.forEach { it.start() }
        workers.forEach { it.join() }

        val metrics = concurrent.snapshot()
        assertEquals(
            "并发写入的样本一个都不能丢",
            (threads * perThread).toLong(),
            metrics.bargeInCount,
        )
        assertEquals((threads * perThread).toLong(), metrics.spokenTurns)
    }

    @Test
    fun `并发读写不会读到撕裂值`() = runBlocking {
        val concurrent = ConversationMetricsRecorder()
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)

        val writer = Thread {
            while (!stop.get()) concurrent.recordSpeechToResponse(1_234)
        }
        val reader = Thread {
            repeat(2_000) {
                val value = concurrent.snapshot().lastSpeechToResponseMs
                // 要么还没写过（0），要么就是写进去的那个值，不可能是别的
                assertTrue("读到了撕裂值：$value", value == 0L || value == 1_234L)
            }
        }

        writer.start()
        reader.start()
        reader.join()
        stop.set(true)
        writer.join()
    }
}
