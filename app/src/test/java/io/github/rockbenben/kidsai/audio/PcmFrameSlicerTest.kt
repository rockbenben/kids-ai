package io.github.rockbenben.kidsai.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PCM 切帧器。
 *
 * 为什么这个必须测：
 * `AudioRecord` 出块是 20ms（640 字节），而 Silero VAD 一帧要 1024 字节，
 * 两者不对齐。如果这里算错，VAD 会拿到错位的数据，
 * 表现是「明明在说话，VAD 一直报静音」——非常难排查。
 */
class PcmFrameSlicerTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `不足一帧时不产出任何帧`() {
        val slicer = PcmFrameSlicer(frameBytes = 8)

        val frames = slicer.accept(bytes(1, 2, 3, 4))

        assertTrue(frames.isEmpty())
        assertEquals(4, slicer.bufferedBytes)
    }

    @Test
    fun `凑满一帧后产出，且内容顺序正确`() {
        val slicer = PcmFrameSlicer(frameBytes = 8)

        slicer.accept(bytes(1, 2, 3, 4))
        val frames = slicer.accept(bytes(5, 6, 7, 8))

        assertEquals(1, frames.size)
        assertArrayEquals(bytes(1, 2, 3, 4, 5, 6, 7, 8), frames[0])
        assertEquals(0, slicer.bufferedBytes)
    }

    @Test
    fun `一次送入多帧会全部产出并留下尾巴`() {
        val slicer = PcmFrameSlicer(frameBytes = 4)

        val frames = slicer.accept(ByteArray(10) { it.toByte() })

        assertEquals(2, frames.size)
        assertArrayEquals(byteArrayOf(0, 1, 2, 3), frames[0])
        assertArrayEquals(byteArrayOf(4, 5, 6, 7), frames[1])
        assertEquals(2, slicer.bufferedBytes)

        // 尾巴 + 2 字节应该凑成第三帧
        val more = slicer.accept(bytes(10, 11))
        assertEquals(1, more.size)
        assertArrayEquals(byteArrayOf(8, 9, 10, 11), more[0])
        assertEquals(0, slicer.bufferedBytes)
    }

    @Test
    fun `支持带偏移的输入`() {
        val slicer = PcmFrameSlicer(frameBytes = 4)

        val frames = slicer.accept(bytes(0, 0, 9, 8, 7, 6), offset = 2, length = 4)

        assertEquals(1, frames.size)
        assertArrayEquals(byteArrayOf(9, 8, 7, 6), frames[0])
    }

    @Test
    fun `空输入不产生帧也不改变状态`() {
        val slicer = PcmFrameSlicer(frameBytes = 4)
        slicer.accept(bytes(1, 2))

        val frames = slicer.accept(bytes(3, 4), offset = 0, length = 0)

        assertTrue(frames.isEmpty())
        assertEquals(2, slicer.bufferedBytes)
    }

    @Test
    fun `模拟 640 字节块切 1024 字节帧`() {
        // 这正是真实的链路：20ms 采集块（640 字节）→ 32ms VAD 帧（1024 字节）
        val slicer = PcmFrameSlicer(frameBytes = 1024)
        val chunk = ByteArray(640)

        // 640 → 不够一帧
        assertTrue("第一块不够一帧", slicer.accept(chunk).isEmpty())
        assertEquals(640, slicer.bufferedBytes)

        // 640 + 640 = 1280 → 产出 1 帧，剩 256
        val second = slicer.accept(chunk)
        assertEquals("第二块应凑出第一帧", 1, second.size)
        assertEquals(1024, second[0].size)
        assertEquals(256, slicer.bufferedBytes)

        // 256 + 640 = 896 → 还是不够
        assertTrue("第三块还不够", slicer.accept(chunk).isEmpty())
        assertEquals(896, slicer.bufferedBytes)

        // 896 + 640 = 1536 → 产出 1 帧，剩 512
        val fourth = slicer.accept(chunk)
        assertEquals("第四块应凑出第二帧", 1, fourth.size)
        assertEquals(512, slicer.bufferedBytes)

        // 累计：4 块共 2560 字节，产出 2 帧（2048），剩 512 —— 一字节不差
        assertEquals(4 * 640 - 2 * 1024, slicer.bufferedBytes)
    }

    @Test
    fun `reset 会清掉残留`() {
        val slicer = PcmFrameSlicer(frameBytes = 4)
        slicer.accept(bytes(1, 2, 3))

        slicer.reset()

        assertEquals(0, slicer.bufferedBytes)
        assertTrue(slicer.accept(bytes(4)).isEmpty())
    }

    @Test
    fun `非法的帧长与区间会被拒绝`() {
        assertThrows(IllegalArgumentException::class.java) { PcmFrameSlicer(0) }
        assertThrows(IllegalArgumentException::class.java) { PcmFrameSlicer(-4) }

        val slicer = PcmFrameSlicer(4)
        assertThrows(IllegalArgumentException::class.java) {
            slicer.accept(bytes(1, 2, 3), offset = 2, length = 3)
        }
    }
}
