package io.github.rockbenben.kidsai.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WAV 解析与声道降混。
 *
 * 用途是接住 Android 系统 TTS 的 `synthesizeToFile` 产物 ——
 * 它给的是 WAV 文件，而播放链路只认裸 PCM。
 */
class WavReaderTest {

    // -----------------------------------------------------------------------
    // 构造测试用 WAV
    // -----------------------------------------------------------------------

    private fun wav(
        pcm: ByteArray,
        sampleRate: Int = 16_000,
        channels: Int = 1,
        bitsPerSample: Int = 16,
    ): ByteArray {
        val header = ByteArray(44)
        header[0] = 'R'.code.toByte()
        header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte()
        header[3] = 'F'.code.toByte()
        writeIntLe(header, 4, 36 + pcm.size)
        header[8] = 'W'.code.toByte()
        header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte()
        header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte()
        header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte()
        header[15] = ' '.code.toByte()
        writeIntLe(header, 16, 16)
        writeShortLe(header, 20, 1)
        writeShortLe(header, 22, channels)
        writeIntLe(header, 24, sampleRate)
        writeIntLe(header, 28, sampleRate * channels * bitsPerSample / 8)
        writeShortLe(header, 32, channels * bitsPerSample / 8)
        writeShortLe(header, 34, bitsPerSample)
        header[36] = 'd'.code.toByte()
        header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte()
        header[39] = 'a'.code.toByte()
        writeIntLe(header, 40, pcm.size)
        return header + pcm
    }

    private fun writeIntLe(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value shr 8) and 0xFF).toByte()
        target[offset + 2] = ((value shr 16) and 0xFF).toByte()
        target[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun writeShortLe(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun pcm16(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { index, sample ->
            out[index * 2] = (sample and 0xFF).toByte()
            out[index * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        return out
    }

    // -----------------------------------------------------------------------
    // 解析
    // -----------------------------------------------------------------------

    @Test
    fun `可以解析标准的 16-bit 单声道 WAV`() {
        val data = pcm16(0, 1000, -1000, 32767)

        val result = WavReader.read(wav(data, sampleRate = 22_050))

        assertEquals(22_050, result!!.sampleRateHz)
        assertEquals(1, result.channels)
        assertEquals(16, result.bitsPerSample)
        assertArrayEquals(data, result.pcm)
        assertTrue(result.isPcm16Mono)
    }

    @Test
    fun `可以解析立体声 WAV`() {
        val data = pcm16(100, 200, 300, 400)

        val result = WavReader.read(wav(data, channels = 2))

        assertEquals(2, result!!.channels)
        assertFalse(result.isPcm16Mono)
    }

    @Test
    fun `不是 WAV 时返回 null`() {
        assertNull(WavReader.read(ByteArray(100)))
        assertNull(WavReader.read("这不是音频".toByteArray()))
    }

    @Test
    fun `太短的数据返回 null`() {
        assertNull(WavReader.read(ByteArray(10)))
        assertNull(WavReader.read(ByteArray(0)))
    }

    @Test
    fun `没有 data 块时返回 null`() {
        val headerOnly = wav(ByteArray(0))
        // 把 data 标记破坏掉
        headerOnly[36] = 'x'.code.toByte()

        assertNull(WavReader.read(headerOnly))
    }

    @Test
    fun `data 块声明的长度超过实际数据时按实际长度截断`() {
        val data = pcm16(1, 2, 3)
        val file = wav(data)
        // 故意把 data size 写大
        writeIntLe(file, 40, data.size + 1000)

        val result = WavReader.read(file)

        assertEquals(data.size, result!!.pcm.size)
    }

    @Test
    fun `空的 data 块也能解析`() {
        val result = WavReader.read(wav(ByteArray(0)))

        assertEquals(0, result!!.pcm.size)
    }

    // -----------------------------------------------------------------------
    // 降混
    // -----------------------------------------------------------------------

    @Test
    fun `立体声会被降为单声道并取平均`() {
        // 左右声道分别 (1000, 2000) 与 (3000, 4000)
        val stereo = pcm16(1000, 2000, 3000, 4000)

        val mono = WavReader.toMono16(stereo, channels = 2)

        assertEquals(4, mono.size)
        assertArrayEquals(pcm16(1500, 3500), mono)
    }

    @Test
    fun `已经是单声道时原样返回，不做多余拷贝`() {
        val data = pcm16(1, 2, 3)

        val mono = WavReader.toMono16(data, channels = 1)

        assertSame(data, mono)
    }

    @Test
    fun `降混不会溢出`() {
        // 两个声道都是最大正样本，平均后仍然是最大正样本，不能溢出成负数
        val stereo = pcm16(32767, 32767, -32768, -32768)

        val mono = WavReader.toMono16(stereo, channels = 2)

        assertArrayEquals(pcm16(32767, -32768), mono)
    }

    @Test
    fun `空数据降混返回空数组`() {
        assertEquals(0, WavReader.toMono16(ByteArray(0), channels = 2).size)
    }
}
