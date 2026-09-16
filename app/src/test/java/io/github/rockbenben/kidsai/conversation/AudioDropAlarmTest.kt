package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.audio.AudioRecordRecorder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「设备跟不上、音频在丢」的报警文案。
 *
 * ## 为什么值得单独测
 *
 * 这条提示以前**永远不会出现** —— 不是因为没丢音频，而是因为计数器本身是坏的
 * （流的溢出策略让 `tryEmit` 恒为 true，见 `AudioChunkBus`）。
 * 调试面板上那个 `dropped chunks: 0` 于是成了一句**假保证**。
 *
 * 而它要解释的事情很具体：音频被丢掉时，**孩子说的话根本没进识别** ——
 * 表现是「识别得不对/漏字」，用户会以为是模型不行。
 * 两条路的排查方向完全不同，所以文案必须点破这一点。
 */
class AudioDropAlarmTest {

    /**
     * 测试用的块长 = **采集器的默认块长**，不是另写一个 20。
     *
     * 见 [AudioRecorder.chunkDurationMs]：这个数字曾经在三处各写一遍
     * （配置 / 引擎 / 采集器），而横幅读的是引擎那份 —— 于是块长一改，
     * 用户看到的「约 M 毫秒」就是假的。这里直接引用唯一那份。
     */
    private val chunkMs = AudioRecordRecorder.DEFAULT_CHUNK_MS

    @Test
    fun `丢得少时不打扰用户`() {
        // 偶发的 1~2 块是 GC 或调度抖动，属正常范围。
        // 每一块都报的话，横幅会一直挂着，用户很快就学会忽略它。
        assertNull(audioDropMessage(0, chunkMs))
        assertNull(audioDropMessage(1, chunkMs))
        assertNull(audioDropMessage(19, chunkMs))
    }

    @Test
    fun `丢到阈值就报出来`() {
        assertNotNull(audioDropMessage(20, chunkMs))
        assertNotNull(audioDropMessage(500, chunkMs))
    }

    @Test
    fun `文案里要有数字 —— 没有数字的报警等于噪音`() {
        val message = audioDropMessage(50, chunkMs)

        assertTrue("要说清丢了多少块，实际：$message", message!!.contains("50"))
        assertTrue(
            "要换算成毫秒，否则用户不知道 50 块是多少，实际：$message",
            message.contains("${50 * chunkMs}ms"),
        )
    }

    @Test
    fun `毫秒换算跟着采集器实际的块长走，不是跟着某个写死的 20`() {
        // ⚠️ 这条守的是那个「三份 20」的缺陷。
        //
        // 原来三处各写一遍：`ConversationConfig.audioChunkMs`（只被显示读）、
        // `ConversationEngineImpl.AUDIO_CHUNK_MS`（只被横幅读）、
        // `AudioRecordRecorder.DEFAULT_CHUNK_MS`（真正生效的那个）——
        // 谁都不从谁那儿推。构造一个块长 40ms 的采集器之后，
        // 界面上仍然写着「20ms/块」、横幅仍然按 20 算：
        // **用户看到的数字是假的**，而每一处都自洽、没有任何测试会红。
        val at40 = audioDropMessage(50, chunkMs = 40)!!

        assertTrue("块长 40ms 时 50 块应当是 2000ms，实际：$at40", at40.contains("2000ms"))
        assertFalse("不该再出现按 20 算出来的 1000ms，实际：$at40", at40.contains("1000ms"))
    }

    @Test
    fun `文案要指出后果，而不是只报一个指标`() {
        // 「丢了 50 块音频」本身对用户没有意义 —— 他不会因此知道该干什么。
        val message = audioDropMessage(50, chunkMs)!!

        assertTrue(
            "要说清后果是「漏字」，否则用户会以为是模型不行，实际：$message",
            message.contains("漏字"),
        )
        assertTrue(
            "要给出可照做的出路，实际：$message",
            message.contains("后台应用"),
        )
    }
}
