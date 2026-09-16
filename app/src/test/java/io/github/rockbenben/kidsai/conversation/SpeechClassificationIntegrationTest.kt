package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.ai.MockLlmProvider
import io.github.rockbenben.kidsai.ai.ResponseAction
import io.github.rockbenben.kidsai.classifier.ClassificationResult
import io.github.rockbenben.kidsai.classifier.SpeechClass
import io.github.rockbenben.kidsai.classifier.SpeechClassifier
import io.github.rockbenben.kidsai.testutil.EngineHarness
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 声音分类接进链路之后的行为（方案 §16 / §62）。
 *
 * ## 这一组要守的是什么
 *
 * 分类器本身判得准不准由 `RuleBasedSpeechClassifierTest` 守着。
 * 这里守的是**那根线**：分类结果真的会改变引擎的行为。
 *
 * 这一根线最容易断，而且断了不报错 —— 分类器算得再对，
 * 引擎不看它就等于没做。这个项目里「算出来了但没送到」已经出现过三次
 * （降级提示、窄流、密钥存储可用性）。
 *
 * ## 为什么用真分类器 + 受控假分类器**两种**都测
 *
 * ```text
 * 真分类器   验「咳咳」这种真实输入确实被拦住（端到端，含词表）
 * 假分类器   验「分类器说不该回复 → 引擎真的没调 LLM」这条链子
 * ```
 * 只用真分类器的话，这条链子就依赖词表内容 —— 词表随真机反馈调整时会红，
 * 而红的原因和「链子断了」长得一模一样。
 */
class SpeechClassificationIntegrationTest {

    private lateinit var harness: EngineHarness

    private val waitBudget = 6_000L

    @After
    fun tearDown() {
        if (::harness.isInitialized) harness.close()
    }

    private fun harnessWith(
        mockLlm: MockLlmProvider,
        classifier: SpeechClassifier? = null,
    ) {
        harness = if (classifier == null) {
            EngineHarness(llmProvider = mockLlm)
        } else {
            EngineHarness(llmProvider = mockLlm, speechClassifier = classifier)
        }
    }

    /** 说完一句、等这一轮走完。 */
    private suspend fun say(text: String) {
        harness.speak(text)
        harness.pushSilence()
        harness.awaitState(waitBudget, "「$text」之后这一轮应当结束并回到监听") {
            it is ConversationState.Listening
        }
    }

    private fun debug() = harness.engine.observeDebugState().value

    // -----------------------------------------------------------------------
    // 端到端：真分类器
    // -----------------------------------------------------------------------

    @Test
    fun `咳嗽被识别成文字时也不会调用 LLM`() = runBlocking {
        // 这是本轮修的那件事：ASR 把一声咳嗽转成「咳咳」，
        // 而在此之前引擎会拿着这两个字去调一次 LLM，
        // 孩子听到的是一句认真的「嗯，我在听呀，你想说什么？」。
        val mockLlm = MockLlmProvider()
        harnessWith(mockLlm)
        harness.startAndAwaitListening()

        say("咳咳")

        assertTrue(
            "咳嗽不该触发一次生成，实际调用了 ${mockLlm.requests.size} 次",
            mockLlm.requests.isEmpty(),
        )
        assertEquals(SpeechClass.COUGH.name, debug().speechClass)
    }

    @Test
    fun `笑声被识别成文字时也不会调用 LLM`() = runBlocking {
        // 方案 §62：输入笑声 → 预期 NOISE / BACKCHANNEL，**不能直接调用 LLM**。
        val mockLlm = MockLlmProvider()
        harnessWith(mockLlm)
        harness.startAndAwaitListening()

        say("哈哈哈哈")

        assertTrue(
            "笑声不该触发一次生成，实际调用了 ${mockLlm.requests.size} 次",
            mockLlm.requests.isEmpty(),
        )
        assertEquals(SpeechClass.LAUGHTER.name, debug().speechClass)
    }

    @Test
    fun `孩子正常说话照常调用 LLM`() = runBlocking {
        // 反向守卫：分类器拦得太多的话，AI 就永远不说话了。
        // 只测「咳嗽被拦住」的话，一个「永远返回 NOISE」的实现也能通过。
        val mockLlm = MockLlmProvider()
        mockLlm.enqueue(ResponseAction.RESPONSE, "公园好玩吗？")
        harnessWith(mockLlm)
        harness.startAndAwaitListening()

        say("我们今天去公园玩了")

        assertEquals("正常说话必须走完一次生成", 1, mockLlm.requests.size)
        assertEquals(SpeechClass.CHILD_SPEECH.name, debug().speechClass)
    }

    @Test
    fun `提到咳嗽的整句话照常调用 LLM`() = runBlocking {
        // 端到端版的负例：匹配的是整串相等，不是 contains。
        // 「我咳嗽了」是孩子在说话，不能被拦掉。
        val mockLlm = MockLlmProvider()
        mockLlm.enqueue(ResponseAction.RESPONSE, "那你要多喝水呀。")
        harnessWith(mockLlm)
        harness.startAndAwaitListening()

        say("我咳嗽了")

        assertEquals(1, mockLlm.requests.size)
        assertEquals(SpeechClass.CHILD_SPEECH.name, debug().speechClass)
    }

    // -----------------------------------------------------------------------
    // 那根线：受控假分类器
    // -----------------------------------------------------------------------

    @Test
    fun `分类器说不能回复时，引擎真的不调用 LLM`() = runBlocking {
        // 这条**不依赖词表** —— 它把「分类结果 → 引擎行为」这根线单独钉住。
        // 用一个总是说 NOISE 的假实现，喂进去一句完全正常的话。
        val mockLlm = MockLlmProvider()
        harnessWith(mockLlm, always(SpeechClass.NOISE, canTrigger = false))
        harness.startAndAwaitListening()

        say("我们今天去公园玩了")

        assertTrue(
            "分类器说不该回复，引擎就不该调 LLM，实际 ${mockLlm.requests.size} 次",
            mockLlm.requests.isEmpty(),
        )
        assertFalse("也不该出声", harness.ttsEngine.isSpeaking())
        assertEquals(SpeechClass.NOISE.name, debug().speechClass)
    }

    @Test
    fun `分类器说拿不准时，引擎照常调用 LLM —— 那个坑的反向守卫`() = runBlocking {
        // ClassificationResult 的注释里写着一个坑：拿不准时给 UNKNOWN，
        // 而如果判据是「只有 CHILD_SPEECH 放行」，接起来的结果就是
        // **孩子说话，AI 永远不回复**。
        //
        // 这条用一个「永远返回 UNKNOWN」的假实现来验那个决定真的生效了 ——
        // 换成白名单实现的话它会红。
        val mockLlm = MockLlmProvider()
        mockLlm.enqueue(ResponseAction.RESPONSE, "嗯，我在听。")
        harnessWith(mockLlm, always(SpeechClass.UNKNOWN, canTrigger = true))
        harness.startAndAwaitListening()

        say("我今天在幼儿园画了画")

        assertEquals(
            "拿不准时必须放行，否则孩子说话 AI 永远不回复",
            1,
            mockLlm.requests.size,
        )
    }

    @Test
    fun `分类结果会出现在调试状态里`() = runBlocking {
        // 「AI 没理我」有三种原因（SILENT / 被分类拦下 / 没走到决策），
        // 界面上长得一模一样。没有这一行就只能猜 ——
        // 而分类器判错时（孩子说了话却被当成噪音）它是唯一的入口。
        val mockLlm = MockLlmProvider()
        harnessWith(mockLlm)
        harness.startAndAwaitListening()

        say("咳咳")

        assertEquals(SpeechClass.COUGH.name, debug().speechClass)
        assertTrue(
            "依据也要能看到，否则只知道结果不知道原因，实际：${debug().speechClassReason}",
            debug().speechClassReason.isNotBlank(),
        )
    }

    /** 一个受控的分类器：不管输入是什么都给同一个结论。 */
    private fun always(speechClass: SpeechClass, canTrigger: Boolean) = object : SpeechClassifier {
        override suspend fun classify(
            transcript: String?,
            asrConfidence: Float?,
            speechDurationMs: Long,
        ): ClassificationResult {
            // 断言判据真的来自分类结果，而不是「有没有文本」这条老逻辑。
            check(canTrigger == ClassificationResult(speechClass, 1f, "x").canTriggerResponse) {
                "测试自己写错了：$speechClass 的 canTriggerResponse 不是 $canTrigger"
            }
            return ClassificationResult(speechClass = speechClass, confidence = 1f, reason = "测试用：一律判成 $speechClass")
        }
    }
}
