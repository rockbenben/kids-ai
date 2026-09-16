package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.testutil.EngineHarness
import io.github.rockbenben.kidsai.testutil.awaitUntil
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 置信度那个字段的**语义**：`null` = 「这条路给不出」，不是「置信度很低」。
 *
 * ## 为什么值得单独一个文件
 *
 * 这是本项目**第四次**踩「0 与 null 撞车」（前三次：`chatFirstSentenceMs` 的 0、
 * 分类器的「人声时长 0 表示不知道」、`uncertainExtraWaitMs` 那一族）。
 * 0 是一个**合法的测量值**，不能拿它兼职当「不知道」——
 * 撞上之后没有任何报错，只是某个数字开始撒谎。
 *
 * 而这里尤其糟：调试面板上 `0.000` 和 `-（这条路给不出）` 长得完全不同，
 * 后者才是真的。`ConversationDebugState.asrConfidence` 的 KDoc 明写着
 * 「面板上显示成「-」而不是 0.000，免得一个编出来的数字被当成测量结果」——
 * 而引擎在**新会话开始时**写的正是 `0f`。
 */
class AsrConfidenceSemanticsTest {

    private lateinit var harness: EngineHarness

    @After
    fun tearDown() {
        if (::harness.isInitialized) harness.close()
    }

    @Test
    fun `新会话还没收到任何识别结果时，置信度是「给不出」而不是 0`() = runBlocking {
        harness = EngineHarness()
        harness.startAndAwaitListening()

        assertNull(
            "开场就写 0f 的话，面板上会出现一个 0.000 —— 一个编出来的数字被当成测量结果",
            harness.engine.observeDebugState().value.asrConfidence,
        )
    }

    @Test
    fun `识别结果给了真实置信度就如实显示`() = runBlocking {
        // 反面：上一条写成「永远是 null」也能过，而那样「置信度」这一栏就废了
        // —— 本机识别那条路是**真的**能给出置信度的（Vosk 逐词 conf 取平均）。
        harness = EngineHarness()
        harness.startAndAwaitListening()

        harness.speak("恐龙有多大？", isFinal = false, confidence = 0.42f)

        awaitUntil(3_000) {
            harness.engine.observeDebugState().value.asrConfidence != null
        }
        assertEquals(
            0.42f,
            harness.engine.observeDebugState().value.asrConfidence!!,
            0.0001f,
        )
    }

    @Test
    fun `这条路给不出置信度时，界面上的值必须还是 null`() = runBlocking {
        // 直连云端的转写接口不返回置信度、本机识别的中间结果也没有 ——
        // 那时引擎必须把 null **原样**传下去，不能顺手填一个 0。
        harness = EngineHarness()
        harness.startAndAwaitListening()

        harness.speak("恐龙有多大？", isFinal = false, confidence = null)
        harness.awaitAudioDrained()

        assertNull(
            "填 0 的话，面板上「置信度 0.000」会被读成「识别得很不自信」——" +
                "而真相是这家压根不返回这个字段",
            harness.engine.observeDebugState().value.asrConfidence,
        )
    }
}
