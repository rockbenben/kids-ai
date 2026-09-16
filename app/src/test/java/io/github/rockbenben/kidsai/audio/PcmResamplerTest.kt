package io.github.rockbenben.kidsai.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 重采样（方案 §33：本地 TTS fallback 需要把 22.05kHz 转到 16kHz）。
 *
 * 不做这一步的后果是**声音变调**（快放），而且很难从日志上看出来。
 */
class PcmResamplerTest {

    private fun pcm16(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { index, sample ->
            out[index * 2] = (sample and 0xFF).toByte()
            out[index * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun sampleCount(pcm: ByteArray) = pcm.size / 2

    @Test
    fun `采样率相同时原样返回`() {
        val pcm = pcm16(1, 2, 3)

        assertSame(pcm, PcmResampler.resample(pcm, 16_000, 16_000))
    }

    @Test
    fun `降采样后长度按比例缩短`() {
        // 1 秒 22.05kHz → 1 秒 16kHz
        val pcm = pcm16(*IntArray(22_050) { 0 })

        val resampled = PcmResampler.resample(pcm, 22_050, 16_000)

        // 允许 1 个采样的取整误差
        assertTrue(
            "实际 ${sampleCount(resampled)} 个采样，期望约 16000",
            kotlin.math.abs(sampleCount(resampled) - 16_000) <= 1,
        )
    }

    @Test
    fun `升采样后长度按比例变长`() {
        val pcm = pcm16(*IntArray(8_000) { 0 })

        val resampled = PcmResampler.resample(pcm, 8_000, 16_000)

        assertEquals(16_000, sampleCount(resampled))
    }

    @Test
    fun `直流信号重采样后仍是同一个电平`() {
        val pcm = pcm16(*IntArray(1_000) { 1234 })

        val resampled = PcmResampler.resample(pcm, 22_050, 16_000)

        // 每个采样都应该接近 1234
        for (index in 0 until sampleCount(resampled)) {
            val value = (resampled[index * 2].toInt() and 0xFF) or
                (resampled[index * 2 + 1].toInt() shl 8)
            assertTrue("第 $index 个采样为 $value", kotlin.math.abs(value - 1234) <= 2)
        }
    }

    @Test
    fun `线性插值不会产生越界值`() {
        val pcm = pcm16(32_767, -32_768, 32_767, -32_768)

        val resampled = PcmResampler.resample(pcm, 22_050, 16_000)

        assertTrue(resampled.isNotEmpty())
        // 能跑完不抛异常即通过：所有写出的值都被夹在 short 范围内
        assertEquals(0, resampled.size % 2)
    }

    @Test
    fun `空输入返回空`() {
        assertEquals(0, PcmResampler.resample(ByteArray(0), 22_050, 16_000).size)
    }

    @Test
    fun `只有一个采样时原样返回`() {
        val pcm = pcm16(100)

        assertSame(pcm, PcmResampler.resample(pcm, 22_050, 16_000))
    }

    @Test
    fun `非法采样率时原样返回而不是崩溃`() {
        val pcm = pcm16(1, 2, 3)

        assertSame(pcm, PcmResampler.resample(pcm, 0, 16_000))
        assertSame(pcm, PcmResampler.resample(pcm, 16_000, 0))
        assertSame(pcm, PcmResampler.resample(pcm, -1, 16_000))
    }

    @Test
    fun `首尾采样会被保留`() {
        val pcm = pcm16(1000, 2000, 3000, 4000)

        val resampled = PcmResampler.resample(pcm, 8_000, 16_000)

        assertEquals(8, sampleCount(resampled))
        assertEquals(1000, readSample(resampled, 0))
        assertEquals(4000, readSample(resampled, sampleCount(resampled) - 1))
    }

    private fun readSample(pcm: ByteArray, index: Int): Int {
        val offset = index * 2
        val low = pcm[offset].toInt() and 0xFF
        val high = pcm[offset + 1].toInt()
        return ((high shl 8) or low).toShort().toInt()
    }
}
