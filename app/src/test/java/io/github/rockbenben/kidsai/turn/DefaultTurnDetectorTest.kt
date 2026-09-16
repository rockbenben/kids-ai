package io.github.rockbenben.kidsai.turn

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TurnDetector 的时序 + 语义联合判定（方案 §21 / §24 / §98 / §102）。
 *
 * 时序全部用显式传入的 `durationMs`，不依赖真实时钟，
 * 所以这些用例是确定的、毫秒级的。
 */
class DefaultTurnDetectorTest {

    private val config = TurnConfig()


    /**
     * 喂一段**定稿**文本（`onFinalText`）。
     *
     * ## 为什么这些用例要走 final 而不是 partial
     *
     * 2026-09-18 加了一道闸：**最终识别结果没回来之前，这一轮不能结束**
     * （`TurnReason.WAITING_FINAL_ASR`）—— 否则云端识别那条路上，
     * AI 会拿着半截 partial 去回答。见 `DefaultTurnDetector.textIsFinal`。
     *
     * 所以「喂文本 → 断言判定结果」的用例必须走 final，
     * 否则它们测的其实是「等最终结果」那一支，而不是语义与时序。
     *
     * ⚠️ 专门测 partial 行为的那几条（`partial 只替换当前这一段` /
     * `一段里只有 partial 没有 final 时，内容也不会丢`）**继续用 onPartialText** ——
     * 它们测的就是 partial 本身。
     */
    private fun DefaultTurnDetector.say(text: String) = onFinalText(text)

    private fun detector(
        completionDetector: SemanticCompletionDetector = RuleBasedSemanticCompletionDetector(),
    ) = DefaultTurnDetector(config, completionDetector)

    /** 固定返回某个完整性判断的假实现，用来单独验证时序逻辑。 */
    private class FixedCompletion(
        private val complete: Boolean,
        private val confidence: Float,
    ) : SemanticCompletionDetector {
        override suspend fun isComplete(text: String) = CompletionResult(
            complete = complete,
            confidence = confidence,
            reason = "fixed(complete=$complete)",
        )
    }

    // -----------------------------------------------------------------------
    // 方案 §102：核心验收场景
    // -----------------------------------------------------------------------

    @Test
    fun `未说完的句子在停顿 2 秒时仍然不能结束这一轮`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.say("爸爸今天给我买了一个")

        // 低于「换气窗口」：什么都不做（边界从配置算，见上一条的说明）
        assertEquals(
            TurnDecision.WAIT,
            detector.onSilence(config.shortSilenceMs - 50).decision,
        )

        // 进入「可能结束」
        val possible = detector.onSilence((config.shortSilenceMs + config.baseSilenceTimeoutMs) / 2)
        assertEquals(TurnDecision.POSSIBLE_END, possible.decision)
        assertEquals(TurnReason.POSSIBLE_END_WAITING, possible.reason)

        // 关键断言：停顿 2 秒也不能回复
        val atTwoSeconds = detector.onSilence(2_000)
        assertEquals(
            "「爸爸今天给我买了一个」+ 停顿 2 秒，绝对不能判成结束（方案 §102）",
            TurnDecision.WAIT,
            atTwoSeconds.decision,
        )
        assertEquals(TurnReason.SEMANTIC_INCOMPLETE, atTwoSeconds.reason)
    }

    @Test
    fun `未说完的句子最终仍会被兜底结束，不会永远沉默`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.say("爸爸今天给我买了一个")

        val atMax = detector.onSilence(4_000)

        assertEquals(TurnDecision.END, atMax.decision)
        assertEquals(TurnReason.MAX_WAIT_EXCEEDED, atMax.reason)
    }

    @Test
    fun `语义完整的句子在基础等待时间后结束`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.onFinalText("爸爸今天给我买了一个奥特曼。")

        // ⚠️ 边界从配置算，不写死 —— 基础等待从 1800 改成 800 时，
        // 写死 900 的那一版就红了，而它红的理由是「数字变了」，
        // 不是「语义判定坏了」。
        val justBefore = detector.onSilence(config.baseSilenceTimeoutMs - 100)
        assertEquals(TurnDecision.POSSIBLE_END, justBefore.decision)

        val atTimeout = detector.onSilence(config.baseSilenceTimeoutMs)
        assertEquals(TurnDecision.END, atTimeout.decision)
        assertEquals(TurnReason.SEMANTIC_COMPLETE, atTimeout.reason)
    }

    // -----------------------------------------------------------------------
    // 时序边界
    // -----------------------------------------------------------------------

    @Test
    fun `短静音一律不做判断`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.onFinalText("爸爸今天给我买了一个奥特曼。")

        val result = detector.onSilence(config.shortSilenceMs - 1)

        assertEquals(TurnDecision.WAIT, result.decision)
        assertEquals(TurnReason.SHORT_SILENCE, result.reason)
    }

    @Test
    fun `静音刚好等于短静音阈值时开始进入可能结束`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.onFinalText("我在学校玩得很开心")

        val result = detector.onSilence(config.shortSilenceMs)

        assertEquals(TurnDecision.POSSIBLE_END, result.decision)
    }

    @Test
    fun `还没检测到人声时不做任何判断`() = runBlocking {
        val detector = detector()

        val result = detector.onSilence(5_000)

        assertEquals(TurnDecision.WAIT, result.decision)
        assertEquals(TurnReason.NO_SPEECH_YET, result.reason)
    }

    @Test
    fun `判定是幂等的，可以按固定周期反复轮询`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.onPartialText("爸爸今天给我买了一个")

        val first = detector.onSilence(1_500)
        val second = detector.onSilence(1_500)
        val third = detector.onSilence(1_500)

        assertEquals(first, second)
        assertEquals(second, third)
    }

    // -----------------------------------------------------------------------
    // 语义拿不准
    // -----------------------------------------------------------------------

    @Test
    fun `规则拿不准时先多等一点，而不是立刻接话`() = runBlocking {
        // ⚠️ 这条原来断言的是 **END**（「不让孩子干等」）—— 而真机反馈证明
        // 那个取舍是错的：孩子说「我今天在幼儿园」停下来想词（约 2 秒），
        // 规则拿不准 → 立刻 END → AI 在他刚要接着说的时候抢话。
        //
        // 本类的注释自己写着「抢一次话孩子就不想说了」，所以拿不准时要偏向等。
        // 但也不能一直等（本机识别不给标点，那会让每句话都慢两秒多），
        // 所以只多等 `uncertainExtraWaitMs`。
        val detector = detector(FixedCompletion(complete = false, confidence = 0.4f))
        detector.onSpeechStarted()
        detector.say("红色的")

        // 刚过基础等待时间：还不该结束
        val atBaseTimeout = detector.onSilence(config.baseSilenceTimeoutMs)
        assertEquals(
            "拿不准时不能一到基础等待时间就接话",
            TurnDecision.WAIT,
            atBaseTimeout.decision,
        )
        assertEquals(TurnReason.SEMANTIC_UNCERTAIN, atBaseTimeout.reason)

        // 多等够之后才结束 —— 否则孩子永远等不到 AI 开口
        val afterExtraWait = detector.onSilence(
            config.baseSilenceTimeoutMs + config.uncertainExtraWaitMs,
        )
        assertEquals(
            "多等之后必须结束，否则 AI 会一直沉默",
            TurnDecision.END,
            afterExtraWait.decision,
        )
        assertEquals(TurnReason.SEMANTIC_UNCERTAIN, afterExtraWait.reason)
    }

    @Test
    fun `规则有把握地认为未完成时才会继续等`() = runBlocking {
        val detector = detector(FixedCompletion(complete = false, confidence = 0.9f))
        detector.onSpeechStarted()
        detector.say("随便什么文本")

        val result = detector.onSilence(config.baseSilenceTimeoutMs)

        assertEquals(TurnDecision.WAIT, result.decision)
        assertEquals(TurnReason.SEMANTIC_INCOMPLETE, result.reason)
    }

    @Test
    fun `判定结果里带上语义细节，便于排查抢话问题`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.say("爸爸今天给我买了一个")

        val result = detector.onSilence(config.baseSilenceTimeoutMs)

        assertTrue("应带上语义判断结果", result.completion != null)
        assertTrue("应带上可读依据", result.completion!!.reason.isNotBlank())
        assertEquals(result.silenceMs, config.baseSilenceTimeoutMs)
        assertEquals(result.effectiveTimeoutMs, config.baseSilenceTimeoutMs)
    }

    // -----------------------------------------------------------------------
    // 孩子是否还在继续说
    // -----------------------------------------------------------------------

    @Test
    fun `孩子继续说话会把静音计时重置`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.onPartialText("爸爸今天给我买了一个")
        detector.onSilence(2_000)

        // 孩子又开口了
        detector.onSpeechStarted()
        detector.onPartialText("爸爸今天给我买了一个奥特曼")

        // 静音重新从 0 开始
        assertEquals(TurnDecision.WAIT, detector.onSilence(300).decision)
    }

    @Test
    fun `孩子继续说下去之后 turn 不会结束`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.onPartialText("我今天")
        detector.onSilence(2_000)

        detector.onSpeechStarted()
        detector.onFinalText("我今天在学校跟小明一起玩了")

        val result = detector.onSilence(900)

        assertEquals(TurnDecision.POSSIBLE_END, result.decision)
    }

    @Test
    fun `空文本的 partial 会被忽略`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.onPartialText("我在学校")
        detector.onPartialText("")

        assertEquals("我在学校", detector.currentText)
    }

    // -----------------------------------------------------------------------
    // 跨分段的文本累积
    //
    // 一个 turn 可能跨多个 VAD 分段（孩子说一半、停一下、再接着说），
    // 每段结束都会来一个 ASR final。它们**必须拼起来**。
    //
    // 这里曾经是**赋值**不是追加，于是前半句静默丢失 —— AI 拿着半句话回答，
    // 表现是「答非所问」，而两端日志都看不出问题（每一段识别都是对的）。
    // 单段语音时完全正常，所以只有「孩子中途停顿过」这一条路会踩到，
    // 而那恰恰是这个产品最核心的场景（方案 §2.1 / §102）。
    // -----------------------------------------------------------------------

    @Test
    fun `多段 final 会拼成一整句`() = runBlocking {
        val detector = detector()

        detector.onSpeechStarted()
        detector.onFinalText("我今天")
        // 孩子停顿后再接着说 —— 同一个 turn 的第二段
        detector.onSpeechStarted()
        detector.onFinalText("去学校了。")

        assertEquals(
            "两段都要保留，否则 AI 只看到半句话",
            "我今天去学校了。",
            detector.currentText,
        )
    }

    @Test
    fun `三段 final 也会按顺序拼接`() = runBlocking {
        val detector = detector()

        listOf("然后", "然后我们就", "跑到操场去了。").forEach { segment ->
            detector.onSpeechStarted()
            detector.onFinalText(segment)
        }

        assertEquals("然后然后我们就跑到操场去了。", detector.currentText)
    }

    @Test
    fun `partial 只替换当前这一段，不影响前面已定稿的`() = runBlocking {
        val detector = detector()

        detector.onSpeechStarted()
        detector.onFinalText("我今天")

        detector.onSpeechStarted()
        detector.onPartialText("去学")
        detector.onPartialText("去学校")

        // 第一段保持不动，第二段用更完整的 partial
        assertEquals("我今天去学校", detector.currentText)

        detector.onFinalText("去学校了。")

        assertEquals("我今天去学校了。", detector.currentText)
    }

    @Test
    fun `一段里只有 partial 没有 final 时，内容也不会丢`() = runBlocking {
        // ASR 有时只给了中间结果，那段音频就被判成噪音结束了。
        // 孩子毕竟说出来了，不能因为没等到 final 就当作没说。
        val detector = detector()

        detector.onSpeechStarted()
        detector.onPartialText("我想说")

        assertEquals("我想说", detector.currentText)
    }

    @Test
    fun `英文分段之间会补空格，中文不会`() = runBlocking {
        val english = detector()
        english.onSpeechStarted()
        english.onFinalText("I went")
        english.onSpeechStarted()
        english.onFinalText("to school")

        assertEquals("英文粘成一个词就认不出来了", "I went to school", english.currentText)

        val chinese = detector()
        chinese.onSpeechStarted()
        chinese.onFinalText("我今天")
        chinese.onSpeechStarted()
        chinese.onFinalText("去学校了。")

        assertEquals("中文中间加空格反而是错的", "我今天去学校了。", chinese.currentText)
    }

    @Test
    fun `reset 会把两段一起清空`() = runBlocking {
        val detector = detector()

        detector.onSpeechStarted()
        detector.onFinalText("我今天")
        detector.onSpeechStarted()
        detector.onPartialText("去学校")

        detector.reset()

        assertEquals("", detector.currentText)
    }

    @Test
    fun `累积后的整句会参与语义完整性判断，而不是只看最后一段`() = runBlocking {
        // 这一条是上面那个 bug 的**后果**：如果只拿最后一段去判断完整性，
        // 「去学校了。」会被判成完整，于是 turn 提前结束 ——
        // 抢话和答非所问是同一个根因的两个症状。
        val seen = mutableListOf<String>()

        val detector = detector(
            completionDetector = object : SemanticCompletionDetector {
                override suspend fun isComplete(text: String): CompletionResult {
                    seen += text
                    return CompletionResult(complete = false, confidence = 0.9f, reason = "always incomplete")
                }
            },
        )

        detector.onSpeechStarted()
        detector.onFinalText("我今天")
        detector.onSpeechStarted()
        detector.onFinalText("去学校了。")
        detector.onSilence(2_000)

        assertTrue(
            "语义判断必须看到拼起来的整句，实际看到过：$seen",
            seen.any { it == "我今天去学校了。" },
        )
    }

    // -----------------------------------------------------------------------
    // 自适应等待（方案 §20：不要只看 silenceMs）
    // -----------------------------------------------------------------------

    @Test
    fun `孩子在句子中间停顿过之后等待时间会延长`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.say("我今天")
        detector.onSilence(1_000)          // 句子中间停顿了 1 秒

        detector.onSpeechStarted()
        detector.say("我今天在学校跟小明一起玩")   // 然后又接着说

        assertEquals(1_000L, detector.longestContinuationPauseMs)

        // 有效等待 = 基础等待 + 那次停顿（从配置算，见上面几条的说明）
        val extended = config.baseSilenceTimeoutMs + 1_000L
        val atBaseTimeout = detector.onSilence(config.baseSilenceTimeoutMs)
        assertEquals(extended, atBaseTimeout.effectiveTimeoutMs)
        assertEquals(
            "延长后的等待时间内不应该结束",
            TurnDecision.POSSIBLE_END,
            atBaseTimeout.decision,
        )

        val atExtended = detector.onSilence(extended)
        assertEquals(TurnDecision.END, atExtended.decision)
    }

    @Test
    fun `很短的一次停顿不会影响等待时间`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.say("我今天")
        detector.onSilence(200)            // 低于短静音阈值

        detector.onSpeechStarted()
        detector.say("我今天在学校")

        assertEquals("短停顿不算说话节奏", 0L, detector.longestContinuationPauseMs)
    }

    @Test
    fun `重新开口时会记录刚才那段停顿（顺序回归保护）`() = runBlocking {
        // 曾经的 bug：onSpeechStarted 先把静音计时清零，
        // 导致「停顿 → 又接着说」这个节奏信息被丢掉，自适应等待永远不生效。
        val detector = detector()
        detector.onSpeechStarted()
        detector.say("我今天")
        detector.onSilence(1_100)

        detector.onSpeechStarted()

        assertEquals(
            "onSpeechStarted 必须先记录停顿再清空计时",
            1_100L,
            detector.longestContinuationPauseMs,
        )
    }

    @Test
    fun `自适应等待不会超过兜底上限`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.say("我")
        detector.onSilence(3_500)          // 一次很长的停顿

        detector.onSpeechStarted()
        detector.say("我今天在学校玩")

        val result = detector.onSilence(config.baseSilenceTimeoutMs)
        assertEquals(
            "有效等待应被夹在 maxContinuationWaitMs",
            config.maxContinuationWaitMs,
            result.effectiveTimeoutMs,
        )
    }

    // -----------------------------------------------------------------------
    // reset
    // -----------------------------------------------------------------------

    @Test
    fun `reset 会清空文本与静音状态`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.onPartialText("爸爸今天给我买了一个")
        detector.onSilence(2_000)

        detector.reset()

        assertEquals("", detector.currentText)
        // 清空之后必须重新经过 onSpeechStarted 才会做判断
        assertEquals(TurnReason.NO_SPEECH_YET, detector.onSilence(5_000).reason)
    }

    @Test
    fun `reset 保留孩子的说话节奏，因为它是跨轮属性`() = runBlocking {
        val detector = detector()
        detector.onSpeechStarted()
        detector.onPartialText("我")
        detector.onSilence(1_200)
        detector.onSpeechStarted()
        detector.onPartialText("我在学校")

        detector.reset()

        assertEquals(1_200L, detector.longestContinuationPauseMs)
    }
}
