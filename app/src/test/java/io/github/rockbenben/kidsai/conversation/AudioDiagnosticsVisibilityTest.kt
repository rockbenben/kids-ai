package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.testutil.EngineHarness
import io.github.rockbenben.kidsai.testutil.awaitUntil
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 麦克风那三个「设备相关」的事实必须**送到界面上**。
 *
 * ## 为什么这条线要单独测
 *
 * 它们的值在开发机上永远拿不到 —— 只能靠用户把诊断报告贴回来。
 * 而报告里有没有这几行，取决于引擎有没有把它们写进调试状态。
 *
 * 这个形状在这个项目里已经吃过亏：`AudioRecorder.actualSampleRateHz`
 * 的 KDoc 一直写着「日志与调试面板都读它」，而**调试面板从来没读过它** ——
 * 于是「设备给了 48kHz」这件事只存在于 logcat 里，而用户不会去翻。
 *
 * ⚠️ 而且两个方向都要测：只测「true 会传下去」的话，
 * 把它写成恒 `true` 也能过 —— 而那正好会让「AEC 没生效」这台设备
 * 显示成一切正常，也就是这个字段存在的唯一理由被抹掉。
 */
class AudioDiagnosticsVisibilityTest {

    private lateinit var harness: EngineHarness

    @After
    fun tearDown() {
        if (::harness.isInitialized) harness.close()
    }

    @Test
    fun `音源、回声消除、实际采样率都会送到调试状态上`() = runBlocking {
        harness = EngineHarness()
        harness.audioRecorder.audioSourceName = "VOICE_RECOGNITION"
        harness.audioRecorder.echoCancellationActive = true
        harness.audioRecorder.actualSampleRateHz = 48_000

        harness.startAndAwaitListening()

        val debug = harness.engine.observeDebugState().value
        assertEquals("VOICE_RECOGNITION", debug.audioSource)
        assertTrue("AEC 有没有真的挂上，只有这个字段能回答", debug.audioEchoCancelled)
        assertEquals(48_000, debug.audioActualSampleRateHz)
    }

    @Test
    fun `回声消除没挂上时如实报 false —— 那是「AI 自己打断自己」的唯一线索`() = runBlocking {
        harness = EngineHarness()
        harness.audioRecorder.audioSourceName = "MIC"
        harness.audioRecorder.echoCancellationActive = false
        harness.audioRecorder.actualSampleRateHz = 16_000

        harness.startAndAwaitListening()

        val debug = harness.engine.observeDebugState().value
        assertEquals("MIC", debug.audioSource)
        assertFalse(
            "写成恒 true 的话，这台设备会显示成一切正常 —— " +
                "而它正是「AI 被自己的声音打断」的那台",
            debug.audioEchoCancelled,
        )
        assertEquals(16_000, debug.audioActualSampleRateHz)
    }

    // -----------------------------------------------------------------------
    // 块长：界面上那个「Nms/块」与丢块换算必须跟着**采集器**走
    // -----------------------------------------------------------------------

    @Test
    fun `调试面板上的块长来自采集器，不是来自某个配置里的另一个 20`() = runBlocking {
        // ⚠️ 这条守的是那个「三份 20」的缺陷（见 `AudioRecorder.chunkDurationMs`）。
        //
        // 原来三处各写一遍：`ConversationConfig.audioChunkMs`（只被这一行显示读）、
        // `ConversationEngineImpl.AUDIO_CHUNK_MS`（只被丢块横幅读）、
        // `AudioRecordRecorder.DEFAULT_CHUNK_MS`（真正生效的那个）——
        // 谁都不从谁那儿推。把采集器的块长改成 40 之后，界面上仍然写着「20ms/块」，
        // **用户看到的数字是假的**，而每一处都自洽、没有任何测试会红。
        harness = EngineHarness(chunkDurationMs = 40)

        harness.startAndAwaitListening()

        assertEquals(
            "调试状态里的 chunkMs 必须来自采集器 —— 它是「丢了多少毫秒」的唯一依据",
            40,
            harness.engine.observeDebugState().value.chunkMs,
        )
    }

    @Test
    fun `丢块数一变，横幅就出现 —— 而不是等下一个无关事件`() = runBlocking {
        // ⚠️ 这条守的是「赋值之后**立即**刷新 degradations」那一步，
        // 而它正是实测漏掉的一步。
        //
        // `currentDegradations()` 读的是 `_debug.value.droppedChunks`，而
        // 「设备有点跟不上：已经丢掉 N 块音频」这条横幅只有它产生。
        // 计数器写进 `_debug` 却不刷降级列表的话，横幅要等到**下一个无关事件**
        // （后端自述、麦克风故障、一轮结束）才顺带被推上去 ——
        // 而丢块恰恰发生在设备最吃力的那段时间，那期间可能一句完整的对话
        // 都走不完，用户看到的是一句都没有。
        //
        // ⚠️ 它**只能**在这条线路上被抓到：`audioDropMessage` 那个纯函数
        // 一直有测试、一直全绿 —— 纯函数测试看不见「有没有人调它」。
        harness = EngineHarness()
        harness.audioRecorder.chunkDurationMs = 40
        harness.startAndAwaitListening()

        harness.audioRecorder.simulateDroppedChunks(50)

        awaitUntil(3_000) {
            harness.engine.observeDebugState().value.degradations.any { it.contains("丢") }
        }
        val banner = harness.engine.observeDebugState().value.degradations
            .first { it.contains("丢") }

        assertTrue("横幅要说清丢了多少块，实际：$banner", banner.contains("50"))
        assertTrue(
            "毫秒要按**采集器**的块长换算（40ms × 50 = 2000ms），实际：$banner",
            banner.contains("2000ms"),
        )
    }

    @Test
    fun `丢得少的时候不打扰用户`() = runBlocking {
        // 反面：上一条写成「一有变化就报」也能过 —— 那样每一块抖动都挂一条横幅，
        // 用户很快就学会忽略它（那正是降级机制最怕的结局）。
        harness = EngineHarness()
        harness.startAndAwaitListening()

        harness.audioRecorder.simulateDroppedChunks(3)
        harness.awaitAudioDrained()

        assertTrue(
            "3 块是 GC / 调度抖动，不该报出来，实际：${harness.engine.observeDebugState().value.degradations}",
            harness.engine.observeDebugState().value.degradations.none { it.contains("丢") },
        )
    }
}
