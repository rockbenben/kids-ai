package io.github.rockbenben.kidsai.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 音频切块。
 *
 * pre-roll 是 400ms（12800 字节），一次性塞进一个二进制帧对后端不友好；
 * 而且切块必须**不丢字节、不重复字节**，否则识别结果会出现莫名其妙的重复字。
 */
class AsrConfigTest {

    private val config = AsrConfig(maxChunkBytes = 4)

    @Test
    fun `小于上限时原样返回同一份数据`() {
        val audio = ByteArray(4) { it.toByte() }

        val chunks = config.split(audio)

        assertEquals(1, chunks.size)
        assertSame("没必要复制", audio, chunks[0])
    }

    @Test
    fun `刚好等于上限时也是一块`() {
        assertEquals(1, AsrConfig(maxChunkBytes = 4).split(ByteArray(4)).size)
    }

    @Test
    fun `超过上限会被切成多块`() {
        val chunks = config.split(ByteArray(10))

        assertEquals(listOf(4, 4, 2), chunks.map { it.size })
    }

    @Test
    fun `切块后拼接起来与原始数据完全一致`() {
        val audio = ByteArray(37) { (it * 7).toByte() }

        val chunks = AsrConfig(maxChunkBytes = 8).split(audio)

        assertEquals(audio.toList(), chunks.flatMap { it.toList() })
    }

    @Test
    fun `空数组返回一块空数据`() {
        val chunks = config.split(ByteArray(0))

        assertEquals(1, chunks.size)
        assertTrue(chunks[0].isEmpty())
    }

    @Test
    fun `非法配置会被拒绝`() {
        assertThrows(IllegalArgumentException::class.java) { AsrConfig(maxChunkBytes = 0) }
        assertThrows(IllegalArgumentException::class.java) { AsrConfig(maxChunkBytes = -1) }
    }
}
