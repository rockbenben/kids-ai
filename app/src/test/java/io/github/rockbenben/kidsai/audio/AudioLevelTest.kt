package io.github.rockbenben.kidsai.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 16-bit 小端 PCM 电平计算。
 *
 * 这只是调试指标，但如果字节序读错了，Debug 面板会显示「一直没声音」，
 * 会把人误导到错误的方向，所以仍然要测。
 */
class AudioLevelTest {

    @Test
    fun `全零 PCM 的 RMS 与峰值都是 0`() {
        val silence = ByteArray(640)

        assertEquals(0f, AudioLevel.rms(silence), 0.0001f)
        assertEquals(0f, AudioLevel.peak(silence), 0.0001f)
    }

    @Test
    fun `最大正样本的 RMS 接近 1`() {
        val loud = ByteArray(4) { index -> if (index % 2 == 0) 0xFF.toByte() else 0x7F.toByte() }

        assertEquals(1f, AudioLevel.rms(loud), 0.0001f)
        assertEquals(1f, AudioLevel.peak(loud), 0.0001f)
    }

    @Test
    fun `最大负样本的峰值也接近 1`() {
        val loud = ByteArray(2) { index -> if (index == 0) 0x00.toByte() else 0x80.toByte() }

        assertEquals(1f, AudioLevel.peak(loud), 0.0001f)
    }

    @Test
    fun `峰值大于 RMS`() {
        // 一半静音、一半满幅
        val half = ByteArray(8) { index ->
            when {
                index < 4 -> 0
                index % 2 == 0 -> 0xFF.toByte()
                else -> 0x7F.toByte()
            }
        }

        val rms = AudioLevel.rms(half)
        val peak = AudioLevel.peak(half)

        assertTrue("rms=$rms peak=$peak", rms < peak)
        assertTrue(rms > 0f)
    }

    @Test
    fun `支持偏移与长度参数`() {
        val data = ByteArray(8) { 0 }
        // 只在第 4、5 字节放一个满幅正样本
        data[4] = 0xFF.toByte()
        data[5] = 0x7F.toByte()

        assertEquals(1f, AudioLevel.peak(data, offset = 4, length = 2), 0.0001f)
        assertEquals(0f, AudioLevel.peak(data, offset = 0, length = 4), 0.0001f)
    }

    @Test
    fun `奇数长度时忽略不完整的最后一个采样点`() {
        val data = byteArrayOf(0xFF.toByte(), 0x7F, 0x00)

        // 只有第一个采样点有效
        assertEquals(1f, AudioLevel.peak(data), 0.0001f)
    }

    @Test
    fun `百分比映射在边界上被夹紧`() {
        assertEquals(0, AudioLevel.toPercent(0f))
        assertEquals(50, AudioLevel.toPercent(0.5f))
        assertEquals(100, AudioLevel.toPercent(1f))
        assertEquals(100, AudioLevel.toPercent(2f))
        assertEquals(0, AudioLevel.toPercent(-1f))
    }
}
