package io.github.rockbenben.kidsai.vad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * 能量型 VAD（Silero 不可用时的降级实现）。
 *
 * 它是纯 Kotlin 的，所以这里的断言是完全确定的。
 */
class EnergyVadEngineTest {

    private val config = VadConfig()

    // -----------------------------------------------------------------------
    // 测试信号
    // -----------------------------------------------------------------------

    private fun pcm16(samples: IntArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { index, sample ->
            out[index * 2] = (sample and 0xFF).toByte()
            out[index * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** 数字静音：全 0。 */
    private fun silence(): ByteArray = ByteArray(config.frameBytes)

    /** 稳态底噪：确定性伪随机，幅度 [amplitude]。 */
    private fun noise(amplitude: Int, seed: Int = 12_345): ByteArray {
        var state = seed
        val samples = IntArray(config.frameSamples)
        for (i in samples.indices) {
            state = state * 1_103_515_245 + 12_345
            val raw = ((state ushr 16) and 0x7FFF) - 16_384
            samples[i] = (raw.toLong() * amplitude / 16_384L).toInt()
        }
        return pcm16(samples)
    }

    /** 200Hz 正弦，幅度 [amplitude]。 */
    private fun tone(amplitude: Int): ByteArray {
        val samples = IntArray(config.frameSamples) { index ->
            (amplitude * sin(2 * PI * 200.0 * index / config.sampleRateHz)).toInt()
        }
        return pcm16(samples)
    }

    private fun EnergyVadEngine.feed(vararg frames: ByteArray): List<VadResult> =
        frames.map { process(it) }

    // -----------------------------------------------------------------------
    // 测试
    // -----------------------------------------------------------------------

    @Test
    fun `实现名固定`() {
        assertEquals("energy", EnergyVadEngine(config).name)
    }

    @Test
    fun `数字静音永远判为静音`() {
        val engine = EnergyVadEngine(config)

        val results = engine.feed(*Array(10) { silence() })

        assertTrue(results.none { it.speech })
        assertTrue(results.all { it.confidence == 0f })
    }

    @Test
    fun `校准之后稳态底噪不会被判成人声`() {
        val engine = EnergyVadEngine(config)

        // 先用 20 帧环境底噪校准噪声底
        val calibration = engine.feed(*Array(20) { noise(amplitude = 100) })

        assertTrue("稳态底噪不应触发人声", calibration.none { it.speech })
    }

    @Test
    fun `校准之后明显更响的信号会被判成人声`() {
        val engine = EnergyVadEngine(config)
        engine.feed(*Array(20) { noise(amplitude = 100) })

        val result = engine.process(tone(amplitude = 3_000))

        assertTrue("信噪比很高，应判为人声", result.speech)
        assertTrue("置信度应大于 0", result.confidence > 0f)
    }

    @Test
    fun `静音与响度之间的切换可以被区分`() {
        val engine = EnergyVadEngine(config)
        engine.feed(*Array(20) { noise(amplitude = 100) })

        val loud = engine.process(tone(3_000))
        val quiet = engine.process(noise(100))

        assertTrue(loud.speech)
        assertFalse(quiet.speech)
    }

    @Test
    fun `噪声底会被估计出来`() {
        val engine = EnergyVadEngine(config)
        engine.feed(*Array(20) { noise(amplitude = 100) })

        // 底噪幅度 100 → RMS 约 0.0022 → 约 -53dB，允许较宽的区间
        assertTrue(
            "noiseFloorDb=${engine.noiseFloorDb} 应落在 -70..-35 之间",
            engine.noiseFloorDb in -70f..-35f,
        )
    }

    @Test
    fun `reset 之后需要重新校准`() {
        val engine = EnergyVadEngine(config)
        engine.feed(*Array(20) { noise(amplitude = 100) })

        engine.reset()

        // 复位后第一帧只作为噪声底，不应立刻判成人声
        val first = engine.process(tone(3_000))
        assertFalse("复位后第一帧只用于建立噪声底", first.speech)
    }

    @Test
    fun `置信度始终落在 0 到 1 之间`() {
        val engine = EnergyVadEngine(config)

        val results = engine.feed(
            *Array(5) { silence() },
            *Array(5) { noise(100) },
            tone(30_000),
            tone(1),
            *Array(5) { noise(200) },
        )

        assertTrue(results.all { it.confidence in 0f..1f })
    }

    @Test
    fun `处理非标准长度的输入也不会崩`() {
        val engine = EnergyVadEngine(config)

        // 长度不对时只按实际内容算能量，不抛异常
        val result = engine.process(ByteArray(10))

        assertFalse(result.speech)
    }
}
