package io.github.rockbenben.kidsai.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pre-roll / post-roll 环形缓冲（方案 §89 / §90）。
 *
 * 这个缓冲错了会出现两种典型 bug：
 * - 孩子开头的第一个字被吃掉（pre-roll 没发出去 / 顺序错）；
 * - 长时间运行内存不断增长（没有覆盖旧数据）。
 */
class AudioBufferTest {

    @Test
    fun `未写满时按写入顺序返回`() {
        val buffer = AudioBuffer(10)
        buffer.write(byteArrayOf(1, 2, 3, 4))

        assertEquals(4, buffer.sizeBytes)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), buffer.snapshot())
    }

    @Test
    fun `写满后覆盖最旧的数据`() {
        val buffer = AudioBuffer(4)
        buffer.write(byteArrayOf(1, 2, 3, 4))
        buffer.write(byteArrayOf(5, 6))

        assertEquals(4, buffer.sizeBytes)
        assertArrayEquals(byteArrayOf(3, 4, 5, 6), buffer.snapshot())
    }

    @Test
    fun `单次写入超过容量时只保留最后一段`() {
        val buffer = AudioBuffer(4)
        buffer.write(byteArrayOf(1, 2, 3, 4, 5, 6, 7))

        assertEquals(4, buffer.sizeBytes)
        assertArrayEquals(byteArrayOf(4, 5, 6, 7), buffer.snapshot())
    }

    @Test
    fun `多次环绕后顺序依然正确`() {
        val buffer = AudioBuffer(5)
        buffer.write(byteArrayOf(1, 2, 3))
        buffer.write(byteArrayOf(4, 5, 6))
        buffer.write(byteArrayOf(7, 8))

        assertArrayEquals(byteArrayOf(4, 5, 6, 7, 8), buffer.snapshot())
    }

    @Test
    fun `snapshot 不改变缓冲内容`() {
        val buffer = AudioBuffer(4)
        buffer.write(byteArrayOf(1, 2, 3))

        buffer.snapshot()
        buffer.snapshot()

        assertEquals(3, buffer.sizeBytes)
    }

    @Test
    fun `drain 返回内容并清空`() {
        val buffer = AudioBuffer(4)
        buffer.write(byteArrayOf(1, 2, 3))

        assertArrayEquals(byteArrayOf(1, 2, 3), buffer.drain())
        assertEquals(0, buffer.sizeBytes)
        assertTrue(buffer.isEmpty)
        assertArrayEquals(ByteArray(0), buffer.snapshot())
    }

    @Test
    fun `支持带偏移的写入`() {
        val buffer = AudioBuffer(8)
        val source = byteArrayOf(0, 0, 7, 8, 9)
        buffer.write(source, offset = 2, length = 3)

        assertArrayEquals(byteArrayOf(7, 8, 9), buffer.snapshot())
    }

    @Test
    fun `越界写入必须抛异常`() {
        val buffer = AudioBuffer(8)
        assertThrows(IllegalArgumentException::class.java) {
            buffer.write(byteArrayOf(1, 2, 3), offset = 1, length = 5)
        }
    }

    @Test
    fun `容量必须为正数`() {
        assertThrows(IllegalArgumentException::class.java) { AudioBuffer(0) }
        assertThrows(IllegalArgumentException::class.java) { AudioBuffer(-1) }
    }

    @Test
    fun `按格式与时长构造的容量与预期一致`() {
        val buffer = AudioBuffer.forDuration(AudioFormat.PCM_16K_MONO, 400)

        // 400ms @ 16kHz/16bit/mono = 12800 字节
        assertEquals(12_800, buffer.capacity)
        assertTrue(buffer.isEmpty)
    }
}
