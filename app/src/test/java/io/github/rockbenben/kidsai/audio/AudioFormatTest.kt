package io.github.rockbenben.kidsai.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 音频格式计算（方案 §12）。
 *
 * 这些数字直接决定「一块音频有多少字节」，算错会导致 VAD / ASR 收到错位数据，
 * 所以必须有测试兜住。
 */
class AudioFormatTest {

    private val format = AudioFormat.PCM_16K_MONO

    @Test
    fun `16kHz mono 16bit 每帧占 2 字节`() {
        assertEquals(2, format.bytesPerSample)
        assertEquals(2, format.bytesPerFrame)
    }

    @Test
    fun `每秒字节数应为 32000`() {
        assertEquals(32_000, format.bytesPerSecond)
    }

    @Test
    fun `20ms 音频块应为 640 字节`() {
        assertEquals(640, format.bytesForDuration(20))
    }

    @Test
    fun `1000ms 音频块应为 32000 字节`() {
        assertEquals(32_000, format.bytesForDuration(1_000))
    }

    @Test
    fun `400ms pre-roll 应为 12800 字节`() {
        assertEquals(12_800, format.bytesForDuration(400))
    }

    @Test
    fun `字节数可以反算回时长`() {
        assertEquals(20L, format.durationMsFor(640))
        assertEquals(400L, format.durationMsFor(12_800))
    }

    @Test
    fun `时长按自己的采样率算，不是写死 16k`() {
        // 这条是从 `WavWriterTest` 搬过来的：那个换算原来在三个地方各写了一份
        // （`AudioFormat` / `WavWriter` / 转写的中途识别），而三份的结果在整帧
        // 输入上**完全一致** —— 所以没有任何测试会红，只会在将来某次改动里
        // 悄悄分叉。现在只留这里一份，这条用例守住「不写死 16k」。
        val format48k = AudioFormat(sampleRateHz = 48_000)

        assertEquals("48kHz 下 48000 帧（96000 字节）正好 1 秒", 1_000L, format48k.durationMsFor(96_000))
        assertEquals("16kHz 下同样 1 秒只要 32000 字节", 1_000L, format.durationMsFor(32_000))
    }

    @Test
    fun `帧数计算正确`() {
        assertEquals(320, format.frameCountFor(640))
        assertEquals(16_000, format.frameCountFor(32_000))
    }

    @Test
    fun `非整帧的字节数会被向下对齐`() {
        assertEquals(640, format.alignToFrame(641))
        assertEquals(640, format.alignToFrame(640))
        assertEquals(0, format.alignToFrame(1))
    }

    @Test
    fun `非法输入应当直接抛异常而不是静默算错`() {
        assertThrows(IllegalArgumentException::class.java) { format.bytesForDuration(-1) }
        assertThrows(IllegalArgumentException::class.java) { format.durationMsFor(-1) }
        assertThrows(IllegalArgumentException::class.java) { format.frameCountFor(-1) }
    }

    // -----------------------------------------------------------------------
    // 麦克风实际采样率与请求值对不上
    //
    // 原来这种情况只是**报一句**「识别会变成乱码，换一台设备试试」，然后继续往下喂
    // 错格式的音频 —— 一句用户没法照做的事，而问题其实在客户端。
    // 现在读循环会按实际采样率读、再重采样成声明的采样率。
    // -----------------------------------------------------------------------

    private val declared = AudioFormat.PCM_16K_MONO

    @Test
    fun `采样率一致时原样返回 —— 正常设备上零开销`() {
        val chunk = ByteArray(640)

        assertSame(
            "同一个实例才算零开销（拷贝一次就是每 20ms 一次多余的分配）",
            chunk,
            resampleToFormat(chunk, actualRateHz = 16_000, format = declared),
        )
    }

    @Test
    fun `还不知道实际采样率时也原样返回 —— 别在启动瞬间做无用功`() {
        val chunk = ByteArray(640)

        assertSame(chunk, resampleToFormat(chunk, actualRateHz = 0, format = declared))
    }

    @Test
    fun `48kHz 的设备会被重采样成 16kHz —— 否则下游全都错位`() {
        // 48kHz 下 20ms 是 1920 字节；重采样后应当变回 16kHz 下 20ms 的 640 字节。
        val deviceChunk = ByteArray(1_920)

        val normalized = resampleToFormat(deviceChunk, actualRateHz = 48_000, format = declared)

        assertEquals(
            "重采样后的长度必须等于声明的采样率下同样时长的字节数",
            640,
            normalized.size,
        )
    }

    @Test
    fun `读的时候要按实际采样率读够同样的时长`() {
        // 不按实际采样率读的话，一个 chunk 代表的时长会随设备而变 ——
        // 48kHz 下按 16kHz 的字节数读，一个 chunk 只有 6.7ms，
        // 下游「20ms 一块」的假设就全错了（丢块告警的时长估算也跟着错）。
        assertEquals(
            "48kHz 下要读 3 倍字节数，才是同样 20ms",
            1_920,
            deviceBytesForChunk(chunkBytes = 640, actualRateHz = 48_000, declaredRateHz = 16_000),
        )
        assertEquals(
            "一致时原样返回",
            640,
            deviceBytesForChunk(chunkBytes = 640, actualRateHz = 16_000, declaredRateHz = 16_000),
        )
    }

    @Test
    fun `读取字节数会对齐到采样帧边界`() {
        // 44100 / 16000 不是整数倍。不对齐的话会把半个采样点切开，
        // 而 PCM 是 2 字节一个采样点 —— 切开之后整段数据都是错的。
        val bytes = deviceBytesForChunk(
            chunkBytes = 640,
            actualRateHz = 44_100,
            declaredRateHz = 16_000,
        )

        assertEquals("必须能被 2 整除", 0, bytes % 2)
        assertTrue("必须至少是一个采样点", bytes >= 2)
    }
}
