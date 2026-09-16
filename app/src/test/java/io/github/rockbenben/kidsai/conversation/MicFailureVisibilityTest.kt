package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.testutil.EngineHarness
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 麦克风**在会话中途意外中断**时必须说出来。
 *
 * ## 这一组守的是什么
 *
 * `AudioRecord.read()` 失败（来电、别的应用抢麦克风、音频服务重启）时，
 * 原来的处理只是**跳出读循环**：
 *
 * ```text
 * read() 抛异常 / 返回负值 → break → 电平清零
 *   → 之后再也不产出任何音频
 *   → VAD 一直报静音 → 状态机停在 Listening
 *   → 界面一切正常，孩子说什么都没反应
 * ```
 *
 * 也就是说：**麦克风死了，而整个 App 没有一处会知道**。
 * 用户看到的是「没反应」—— 和模型没装、没配密钥、后端连不上完全一样的现象，
 * 而这四种原因的排查方向完全不同。
 *
 * 真机上没法稳定复现「读失败」，所以这一组用假录音器制造它 ——
 * 而被测的正是**用户可见的那一半**：界面有没有说出发生了什么。
 */
class MicFailureVisibilityTest {

    private lateinit var harness: EngineHarness

    @After
    fun tearDown() {
        if (::harness.isInitialized) harness.close()
    }

    @Test
    fun `麦克风中途中断时会说出来，并且不再假装在听`() = runBlocking {
        harness = EngineHarness()
        harness.startAndAwaitListening()

        harness.audioRecorder.failWith("读取音频返回错误码 -3")

        // ① 状态机必须离开 Listening。
        //    麦克风没了还显示「我在听」是骗人：孩子说话不会有任何反应，
        //    而界面看起来一切正常。
        harness.awaitState(description = "麦克风中断后进入 Error") {
            it is ConversationState.Error
        }

        // ② 横幅要说清是什么坏了、以及怎么办。
        val debug = harness.engine.observeDebugState().value
        assertTrue(
            "横幅要说清是麦克风中断，实际：${debug.degradations}",
            debug.degradations.any { it.contains("麦克风中断了") },
        )
        assertTrue(
            "要带上具体原因，否则没法判断是来电还是设备问题，实际：${debug.degradations}",
            debug.degradations.any { it.contains("-3") },
        )
        assertTrue(
            "要给出可照做的出路，实际：${debug.degradations}",
            debug.degradations.any { it.contains("重新开始对话") },
        )
    }

    @Test
    fun `正常停止不会被当成麦克风故障`() = runBlocking {
        // 反向验证：拦得太松的话，每次结束对话都会报一次「麦克风坏了」。
        // 真机上尤其容易踩：`stop()` 之后阻塞中的 read 完全可能返回错误码。
        harness = EngineHarness()
        harness.startAndAwaitListening()

        harness.stop()
        Thread.sleep(150)

        val debug = harness.engine.observeDebugState().value
        assertTrue(
            "正常停止不该报麦克风故障，实际：${debug.degradations}",
            debug.degradations.none { it.contains("麦克风中断") },
        )
    }

    @Test
    fun `下一场会话不会带着上一场的麦克风故障`() = runBlocking {
        harness = EngineHarness()
        harness.startAndAwaitListening()

        harness.audioRecorder.failWith("读取音频返回错误码 -3")
        harness.awaitState(description = "先进入 Error") { it is ConversationState.Error }
        harness.stop()

        harness.startAndAwaitListening()

        val debug = harness.engine.observeDebugState().value
        assertTrue(
            "上一场的故障不该挂在新会话的横幅上 —— 那会让用户以为新会话也是坏的，" +
                "实际：${debug.degradations}",
            debug.degradations.none { it.contains("麦克风中断") },
        )
    }
}
