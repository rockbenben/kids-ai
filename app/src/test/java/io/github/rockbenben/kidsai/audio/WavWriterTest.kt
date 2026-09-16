package io.github.rockbenben.kidsai.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WAV 封装的逐字段核对。
 *
 * 这一层写错的表现**不是报错，而是「结果不对」**：
 * ```text
 * 采样率写错 → 接口返回 200，但识别出一段毫不相干的文字
 * 声道数写错 → 声音变成快放/慢放，结果基本是乱码
 * 长度字段写错 → 有的服务 400，有的截断
 * ```
 * 所以这里把每个字段都钉住，而不是只测「能跑」。
 */
class WavWriterTest {

    private val format = AudioFormat.PCM_16K_MONO

    /** 造一段 16-bit 小端 PCM。 */
    private fun pcm(ms: Long, amplitude: Double, format: AudioFormat = AudioFormat.PCM_16K_MONO): ByteArray {
        val samples = (format.sampleRateHz.toLong() * ms / 1_000L).toInt()
        val out = ByteArray(samples * format.bytesPerFrame)
        for (i in 0 until samples) {
            val value = kotlin.math.sin(2 * Math.PI * 300 * i / format.sampleRateHz) * amplitude
            val sample = (value * 32767).toInt().toShort()
            out[i * 2] = (sample.toInt() and 0xFF).toByte()
            out[i * 2 + 1] = ((sample.toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun intAt(wav: ByteArray, offset: Int): Int =
        (wav[offset].toInt() and 0xFF) or
            ((wav[offset + 1].toInt() and 0xFF) shl 8) or
            ((wav[offset + 2].toInt() and 0xFF) shl 16) or
            ((wav[offset + 3].toInt() and 0xFF) shl 24)

    private fun shortAt(wav: ByteArray, offset: Int): Int =
        (wav[offset].toInt() and 0xFF) or ((wav[offset + 1].toInt() and 0xFF) shl 8)

    private fun asciiAt(wav: ByteArray, offset: Int, length: Int): String =
        String(wav, offset, length, Charsets.US_ASCII)

    // -----------------------------------------------------------------------
    // 头部字段
    // -----------------------------------------------------------------------

    @Test
    fun `头是合法的 44 字节 PCM 头`() {
        val raw = pcm(100, 0.5)
        val wav = WavWriter.wrap(raw, format)

        assertEquals(WavWriter.HEADER_BYTES + raw.size, wav.size)
        assertEquals("RIFF", asciiAt(wav, 0, 4))
        assertEquals("WAVE", asciiAt(wav, 8, 4))
        assertEquals("fmt ", asciiAt(wav, 12, 4))
        assertEquals("data", asciiAt(wav, 36, 4))
    }

    @Test
    fun `RIFF 块长度等于文件总长减 8 —— 写错有些解码器直接拒收`() {
        val raw = pcm(100, 0.5)
        val wav = WavWriter.wrap(raw, format)

        assertEquals(wav.size - 8, intAt(wav, 4))
    }

    @Test
    fun `格式字段与 AudioFormat 一致`() {
        val wav = WavWriter.wrap(pcm(100, 0.5), format)

        assertEquals("fmt 块长度固定 16", 16, intAt(wav, 16))
        assertEquals("格式码 1 = 无压缩 PCM", 1, shortAt(wav, 20))
        assertEquals("单声道", 1, shortAt(wav, 22))
        assertEquals("采样率", 16_000, intAt(wav, 24))
        assertEquals("byteRate = 采样率 × 块对齐", 16_000 * 2, intAt(wav, 28))
        assertEquals("块对齐 = 声道数 × 位深/8", 2, shortAt(wav, 32))
        assertEquals("位深", 16, shortAt(wav, 34))
        assertEquals("data 块长度 = 裸 PCM 长度", pcm(100, 0.5).size, intAt(wav, 40))
    }

    @Test
    fun `采样率跟着 AudioFormat 走 —— 写死 16k 会让 48k 录音变成慢放`() {
        // 这是真实会踩的坑：设备录 48kHz 时按 16kHz 写头，
        // 接口不报错，只是识别出一堆乱码。后端的 verify-asr 脚本抓过这个。
        val format48k = AudioFormat(sampleRateHz = 48_000)
        val wav = WavWriter.wrap(pcm(100, 0.5, format48k), format48k)

        assertEquals(48_000, intAt(wav, 24))
        assertEquals(48_000 * 2, intAt(wav, 28))
    }

    @Test
    fun `立体声的块对齐与 byteRate 也对`() {
        val stereo = AudioFormat(channelCount = 2)
        val raw = pcm(100, 0.5, stereo)
        val wav = WavWriter.wrap(raw, stereo)

        assertEquals(2, shortAt(wav, 22))
        assertEquals("2 声道 × 16bit/8 = 4", 4, shortAt(wav, 32))
        assertEquals(16_000 * 4, intAt(wav, 28))
    }

    @Test
    fun `空音频会拒绝 —— 空音频送去转写只会换来一句幻觉`() {
        val error = runCatching { WavWriter.wrap(ByteArray(0), format) }.exceptionOrNull()

        assertTrue("应当拒绝空音频，实际 $error", error is IllegalArgumentException)
    }

    // -----------------------------------------------------------------------
    // 与 WavReader 的字段定义必须一致
    // -----------------------------------------------------------------------

    @Test
    fun `写出来再读回去，格式与数据都对得上`() {
        // 一读一写如果字段定义漂了，就是「上传的文件自己都读不懂」。
        // 用真读一遍来钉住两边的一致性。
        val raw = pcm(200, 0.5)
        val wav = WavWriter.wrap(raw, format)

        val read = WavReader.read(wav)
        assertTrue("自己写的 WAV 必须能被自己读出来", read != null)

        assertEquals(format.sampleRateHz, read!!.sampleRateHz)
        assertEquals(format.channelCount, read.channels)
        assertEquals(format.encoding.bitDepth, read.bitsPerSample)
        assertTrue("读回来的数据必须与原始 PCM 逐字节一致", raw.contentEquals(read.pcm))
    }

    // -----------------------------------------------------------------------
    // 能量
    //
    // ⚠️ 「这段 PCM 有多久」的测试**搬去了 `AudioFormatTest`** ——
    // 那个换算原来在三个地方各写了一份（`AudioFormat` / `WavWriter` /
    // 转写的中途识别），而它们的结果完全一致，所以没有任何测试会红。
    // 现在只留 `AudioFormat.durationMsFor` 一处。
    // -----------------------------------------------------------------------

    @Test
    fun `静音没有能量，人声有`() {
        assertFalse("全零必须是静音", WavWriter.hasSpeechEnergy(ByteArray(3200)))
        assertFalse("极低的底噪也算静音", WavWriter.hasSpeechEnergy(pcm(200, 0.001)))
        assertTrue("正常人声要有能量", WavWriter.hasSpeechEnergy(pcm(200, 0.3)))
    }

    @Test
    fun `空输入不会被当成有声音`() {
        assertFalse(WavWriter.hasSpeechEnergy(ByteArray(0)))
        assertFalse(WavWriter.hasSpeechEnergy(ByteArray(1)))
    }

    @Test
    fun `负样本也能被正确读出能量`() {
        // 有符号 16-bit：负值的低字节是 0x00、高字节是 0xFF 这种。
        // 忘了做符号扩展的话，负半周会被当成一个很大的正数 —— 静音判定就废了。
        val samples = 1600
        val raw = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val sample = (-20000).toShort()
            raw[i * 2] = (sample.toInt() and 0xFF).toByte()
            raw[i * 2 + 1] = ((sample.toInt() shr 8) and 0xFF).toByte()
        }

        assertTrue("满幅负值当然有能量", WavWriter.hasSpeechEnergy(raw))
    }
}
