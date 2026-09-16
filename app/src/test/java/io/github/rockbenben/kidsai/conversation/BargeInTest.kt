package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.ai.ResponseAction
import io.github.rockbenben.kidsai.ai.MockLlmProvider
import io.github.rockbenben.kidsai.testutil.EngineHarness
import io.github.rockbenben.kidsai.testutil.awaitUntil
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Barge-in（方案 §34 / §35 / §102）。
 *
 * 场景：
 * ```text
 * AI：「其实恐龙生活在很久很久以前……」
 * 孩子：「不是！」
 * ```
 *
 * 方案 §102 的十项要求逐条对应在下面的用例里。
 * 体验上这是**非常关键**的一项 —— AI 不肯闭嘴，孩子就不会再跟它说话了。
 */
class BargeInTest {

    private lateinit var harness: EngineHarness
    private lateinit var mockLlm: MockLlmProvider

    @Before
    fun setUp() {
        mockLlm = MockLlmProvider()
        harness = EngineHarness(llmProvider = mockLlm)
    }

    @After
    fun tearDown() {
        harness.close()
    }

    private val waitBudget = 6_000L

    /** 见 [childInterrupts]：门槛是 500ms，推 600ms 留余量。 */
    private val CHILD_INTERRUPT_MS = 600L

    /**
     * 让 AI 开始说话，并停在 Speaking 状态。
     *
     * @param interChunkDelayMs 块与块之间的间隔。假 TTS 固定吐 3 块，
     *   所以「AI 会说多久」≈ 2 × 这个值。
     *
     *   ⚠️ 需要更长的时候**必须显式传**：默认 200ms 只让 AI 说约 400ms，
     *   而用例里几次 `awaitAudioDrained()` 加起来就可能超过它 ——
     *   那时断言「AI 还在说话」会因为**它已经说完了**而失败，
     *   看起来像功能坏了，其实是测试自己太慢。
     */
    /**
     * 推一段**够长**的人声 + **一句真实内容**，用来触发一次真正的打断。
     *
     * ## 为什么不能再用 `pushSpeech()` 的默认值（240ms）
     *
     * 真机反馈（2026-09-18，第二次）把打断门槛从 200ms 提到了
     * `VadConfig.aiSpeakingMinSpeechMs = 500` ——
     * 用户的原话是「你被打断的阈值应该是很高的才对……必须得接收到明确的一个命令」。
     *
     * 于是 240ms 不再算「孩子在插话」，那些用例会一起变红。
     * 红得对：它们**本来就该**按新门槛推。
     *
     * 取 600ms 而不是贴着 500：留一帧多的余量，免得帧切分稍有出入就掉到门槛以下，
     * 让用例变成随机失败源。
     *
     * ## ⚠️ 为什么必须再补一句 `emitPartial`
     *
     * 2026-09-18 的**伪双工**把打断从「够长就掐断」改成了「**听清内容**再决定」：
     * ```text
     * VAD 说孩子开口了  →  开始听，但先不停（待定）
     * ASR 给出文本      →  有内容才停
     * ```
     * 所以只推音频、不喂识别结果的话，AI **会一直说下去** ——
     * 那不是 bug，正是这个功能要的行为（见 `BargeInJudge`）。
     *
     * 于是这个辅助函数必须同时表达两件事：**孩子张了嘴**（音频）
     * 和**他说了话**（文本）。只做前一半的话，所有用例都会卡在
     * 「状态应当变成 ChildSpeaking 未满足」上，而原因看起来像打断坏了。
     *
     * @param text 孩子说了什么。默认「不是」—— 两个字的短句，正好落在
     *   「明确是内容、但不是填充词」那一档（填充词走 [childMumbles]）。
     */
    private suspend fun childInterrupts(text: String = "不是") {
        harness.pushSpeech(CHILD_INTERRUPT_MS)
        // 排空之后再让调用方继续：`pushSpeech` 改的是**标志**，标志在处理时才读，
        // 不排空的话紧接着的 pushSilence 会把这段人声吃掉。
        harness.awaitAudioDrained()
        harness.asr.emitPartial(text)
        harness.awaitState(waitBudget, "孩子说了「$text」，AI 应当停下来") {
            it is ConversationState.ChildSpeaking
        }
    }

    /**
     * 孩子只是**附和了一声**（伪双工要挡下来的那一类）。
     *
     * 与 [childInterrupts] 的唯一区别是文本：填充词不构成内容，
     * AI 应当把这一句说完，而这一小段**不算一轮**。
     */
    private suspend fun childMumbles(text: String = "嗯") {
        harness.pushSpeech(CHILD_INTERRUPT_MS)
        harness.awaitAudioDrained()
        harness.asr.emitPartial(text)
    }

    private suspend fun startAiSpeaking(interChunkDelayMs: Long = 200) {
        // 块之间加间隔，AI 就会说一会儿 —— 否则播放瞬间结束，根本来不及插话
        harness.fakeTts.delayBetweenChunksMs = interChunkDelayMs
        mockLlm.enqueue(ResponseAction.RESPONSE, "其实恐龙生活在很久很久以前，它们是……")

        harness.startAndAwaitListening()
        harness.speak("恐龙是什么？")
        harness.pushSilence()

        harness.awaitState(waitBudget, "状态应当变成 ConversationState.Speaking") { it is ConversationState.Speaking }
    }

    // -----------------------------------------------------------------------
    // §102 要求 1~5：检测 → 停播 → 清缓冲 → 进 CHILD_SPEAKING → 重开 ASR
    // -----------------------------------------------------------------------

    @Test
    fun `AI 说话期间孩子插话会立即停止播放`() = runBlocking {
        startAiSpeaking()

        childInterrupts()

        harness.awaitState(waitBudget, "状态应当变成 ConversationState.ChildSpeaking") { it is ConversationState.ChildSpeaking }
        assertFalse("AI 不应该还在说话", harness.ttsEngine.isSpeaking())
        assertTrue("必须调用播放器的 stop 清空剩余音频", harness.audioPlayer.stopCount > 0)
    }

    @Test
    fun `AI 说话期间一段短促响动不该把它打断`() = runBlocking {
        // ## 这条守的是真机上的一句反馈
        //
        // 「不是人声在发声，它依然直接就中断了 —— 可能有噪音或者其他声音」
        // （2026-09-18，本地识别）。
        //
        // 原因：判「开始说话」的门槛是 `minSpeechMs = 100ms`，
        // 而且**不论 AI 在不在说话都一样**。100ms 对「起一轮」够用，
        // 对「打断 AI」远远不够 —— 一次咳嗽通常就有 200~400ms。
        //
        // 现在 AI 说话时的门槛是 `VadConfig.aiSpeakingMinSpeechMs`（200ms），
        // 下面推的 160ms 正好落在两者之间：
        // ```text
        // 平时     160ms ≥ 100ms → 会判成「开始说话」
        // AI 说话  160ms <  200ms → 不判，AI 继续说完
        // ```
        // 让 AI 说得久一点（3 块 × 800ms ≈ 1.6s）：
        // 下面要推两段音频并各排空一次，默认的 200ms 撑不到那时候。
        startAiSpeaking(interChunkDelayMs = 800)

        // ⚠️ 先把 `startAiSpeaking()` 推的那批静音**排空**，再开始数。
        //
        // 不排空的话，后面的等待会被**残留的静音帧**满足 ——
        // 于是断言在我推的噪音还没被处理时就执行了，测试看起来通过、
        // 其实什么都没验。（实测：给门槛加一个「调回原值」的变异，它照样绿。）
        harness.awaitAudioDrained()

        // ⚠️ 断言 stop 的**增量**，不是绝对值：进入 Speaking 之前的那次
        // 回合切换本来就会 stop 一次（实测 stopCount 已经是 1）。
        // 写绝对值的话，这条会因为一个与本次无关的 stop 而红。
        val stopsBefore = harness.audioPlayer.stopCount
        harness.pushSpeech(durationMs = 160) // 8 块 = 160ms → 5 个 32ms 的 VAD 帧

        // ⚠️⚠️ 必须**先排空**再推静音。
        //
        // `pushSpeech` / `pushSilence` 改的是一个**标志**（`vad.speech`），
        // 而那个标志是在**处理时**才读的。连着推「人声 + 静音」的话，
        // 引擎很可能在两段都入队之后才开始处理 —— 那时标志已经是 false，
        // 于是**前面那 160ms 人声被当成静音处理**，什么都不会触发。
        // （实测：这条测试第一版就是这么写的，于是它「通过」了，
        //  但其实连一次 SpeechStarted 都没发生过 —— 一个什么都不验的测试。）
        harness.awaitAudioDrained()
        harness.pushSilence()
        harness.awaitAudioDrained()

        assertTrue(
            "短促响动不该把 AI 打断（当前状态 ${harness.state}）",
            harness.ttsEngine.isSpeaking(),
        )
        assertEquals("不该产生新的打断", stopsBefore, harness.audioPlayer.stopCount)
    }

    @Test
    fun `AI 还在合成、尚未出声时，短促响动不该把这次回复取消`() = runBlocking {
        // ## 这条守的是真机反馈里最刺耳的那一句
        //
        // > 还没说话呢，旁边一有杂音，你马上被打断。
        //
        // 根因：`segmenter.aiSpeaking` 原来只在**第一块音频到达**时
        // （`TtsPlaybackEvent.Started`）才置 true。而从 `speak()` 到第一块音频
        // 之间隔着整个 `Synthesizing` 阶段（云端语音可能几百毫秒到两秒）：
        // ```text
        // segmenter.aiSpeaking == false  → VAD 用**普通**门槛（100ms + 0.5）
        // ttsEngine.isSpeaking() == true → Synthesizing 也算「在说话」
        // ```
        // 于是 100ms 的杂音就能 `stop()` 掉一次**还没出声**的回复 ——
        // 用户看到的是「问了它，它没理我」。
        //
        // 修法：在调 `ttsEngine.speak()` 之前就把 `aiSpeaking` 置 true。
        harness.fakeTts.delayBeforeFirstChunkMs = 1_500
        mockLlm.enqueue(ResponseAction.RESPONSE, "其实恐龙生活在很久很久以前，它们是……")
        harness.startAndAwaitListening()
        harness.speak("恐龙是什么？")
        harness.pushSilence()

        // 等到「已经开始合成、但还没有声音」—— 这就是出问题的那段窗口。
        harness.awaitState(waitBudget, "应当进入 PreparingResponse（合成中）") {
            it is ConversationState.PreparingResponse
        }

        harness.awaitAudioDrained()
        val stopsBefore = harness.audioPlayer.stopCount

        // 160ms 的短促响动：平时（100ms）够判「开始说话」，
        // 但在 AI 要说话的窗口里不该算。
        harness.pushSpeech(durationMs = 160)
        harness.awaitAudioDrained()
        harness.pushSilence()
        harness.awaitAudioDrained()

        assertEquals(
            "还没出声时，杂音不该把这次回复取消（当前状态 ${harness.state}）",
            stopsBefore,
            harness.audioPlayer.stopCount,
        )
        assertEquals(
            "也不该记成一次打断",
            0L,
            harness.engine.observeDebugState().value.metrics.bargeInCount,
        )
    }

    @Test
    fun `打断后 AI 的剩余音频不会再被写入`() = runBlocking {
        startAiSpeaking()

        childInterrupts()
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.ChildSpeaking") { it is ConversationState.ChildSpeaking }
        val writtenAtStop = harness.audioPlayer.written.size

        Thread.sleep(500)

        assertEquals(
            "被打断后不能继续把 AI 的话写进播放器",
            writtenAtStop,
            harness.audioPlayer.written.size,
        )
    }

    @Test
    fun `打断后会重开 ASR 并带上 pre-roll`() = runBlocking {
        startAiSpeaking()
        val preRollBefore = harness.asr.preRollSizes.size

        childInterrupts()

        awaitUntil(waitBudget) { harness.asr.preRollSizes.size > preRollBefore }
        assertTrue(
            "打断这一段必须带 pre-roll，否则孩子开口的几个字会被吃掉（§102 要求 6~7）",
            harness.asr.preRollSizes.last() > 0,
        )
    }

    @Test
    fun `打断后孩子说的话能被正常识别`() = runBlocking {
        startAiSpeaking()

        childInterrupts()
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.ChildSpeaking") { it is ConversationState.ChildSpeaking }

        harness.asr.emitPartial("不是")
        awaitUntil(waitBudget) {
            (harness.state as? ConversationState.ChildSpeaking)?.partialText == "不是"
        }

        harness.asr.emitFinal("不是！")
        harness.pushSilence()
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.WaitingForContinuation") { it is ConversationState.WaitingForContinuation }

        assertTrue(harness.state is ConversationState.WaitingForContinuation)
    }

    // -----------------------------------------------------------------------
    // §102 要求 9~10：测量停止 TTS 的延迟。
    //
    // ⚠️ 预算已从 300ms 提到 `ConversationConfig.interruptBudgetMs`（700ms）——
    // 真机反馈把优先级从「停得快」改成了「不易被打断」，取舍写在那个字段的注释里。
    // 断言读的是**配置里的预算**，不是写死的数字。
    // -----------------------------------------------------------------------

    @Test
    fun `打断延迟会被记录且在预算内`() = runBlocking {
        startAiSpeaking()

        childInterrupts()
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.ChildSpeaking") { it is ConversationState.ChildSpeaking }

        val metrics = harness.engine.observeDebugState().value.metrics
        assertEquals(1L, metrics.bargeInCount)
        assertTrue(
            "打断延迟必须小于 ${metrics.bargeInBudgetMs}ms，实际 ${metrics.lastBargeInLatencyMs}ms",
            metrics.bargeInWithinBudget,
        )
    }

    @Test
    fun `打断会被计入抢话率`() = runBlocking {
        startAiSpeaking()

        childInterrupts()
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.ChildSpeaking") { it is ConversationState.ChildSpeaking }

        val metrics = harness.engine.observeDebugState().value.metrics
        assertEquals("AI 开口了 1 轮", 1L, metrics.spokenTurns)
        assertEquals("其中 1 轮被打断", 1L, metrics.interruptedTurns)
        assertEquals(1f, metrics.falseTurnEndRate, 0.0001f)
    }

    @Test
    fun `孩子说完到 AI 开口的耗时会超过首块音频延迟`() = runBlocking {
        startAiSpeaking()

        val metrics = harness.engine.observeDebugState().value.metrics
        assertEquals(1L, metrics.responseLatencySamples)
        assertTrue(
            "speech_to_response 应当是个正数，实际 ${metrics.lastSpeechToResponseMs}ms",
            metrics.lastSpeechToResponseMs > 0,
        )
    }

    // -----------------------------------------------------------------------
    // 伪双工（2026-09-18）：判据从「说了多久」改成「说了什么」
    //
    // 见 BargeInJudge。用户的诉求原话：
    // > 尽量提升 AI 回复的时候会被人类打扰的概率，只有那种……
    // > 对方说的比较明显情况下，你才应该被打扰，否则一般来说，先说完你的话。
    // -----------------------------------------------------------------------

    @Test
    fun `AI 说话期间孩子只附和一声，AI 会把这一句说完`() = runBlocking {
        // 拖长的「嗯——」会满足 500ms 的打断门槛（纯时长判据拦不住它），
        // 而它显然不是一句话。
        startAiSpeaking(interChunkDelayMs = 800)
        harness.awaitAudioDrained()
        val stopsBefore = harness.audioPlayer.stopCount

        childMumbles("嗯")
        harness.awaitAudioDrained()
        harness.pushSilence()
        harness.awaitAudioDrained()

        assertTrue(
            "一声「嗯」不该把 AI 打断（当前 ${harness.state}）",
            harness.ttsEngine.isSpeaking(),
        )
        assertTrue(
            "状态机也不该认为孩子拿到了话轮（当前 ${harness.state}）",
            harness.state is ConversationState.Speaking,
        )
        assertEquals("不该产生新的停止", stopsBefore, harness.audioPlayer.stopCount)

        val debug = harness.engine.observeDebugState().value
        assertEquals("不该记成一次打断", 0L, debug.metrics.bargeInCount)
        assertEquals("应当记成一次被忽略的插话", 1L, debug.ignoredBargeInCount)
        assertEquals(BARGE_IN_IGNORE, debug.bargeInDecision)
    }

    @Test
    fun `被忽略的附和声不会留在文本里，也不会变成一轮`() = runBlocking {
        // ⚠️ 这条守的是**看不见的**那一半：忽略之后如果不清 TurnDetector，
        // 那声「嗯」会留在 committedText 里，下一轮孩子说的第一句话
        // 就变成「嗯恐龙有多大」—— 而界面上看不出来（每个字都识别对了）。
        startAiSpeaking(interChunkDelayMs = 800)
        harness.awaitAudioDrained()

        childMumbles("嗯")
        harness.awaitAudioDrained()
        harness.asr.emitFinal("嗯")
        harness.awaitAudioDrained()
        harness.pushSilence()
        harness.awaitAudioDrained()

        assertEquals(
            "被忽略的那一段不该留在 TurnDetector 里",
            "",
            harness.turnDetector.currentText,
        )
        assertEquals("也不该多出一次 LLM 调用", 1, mockLlm.requests.size)
    }

    @Test
    fun `说了一大段却一个字都没识别出来时，AI 仍然会停下来`() = runBlocking {
        // ## 这条守的是伪双工的**兜底**
        //
        // 伪双工的判据是「等 ASR 文本」。识别服务挂掉时（本机模型没就绪、
        // 云端密钥 401）永远不会有文本 —— 只按「有没有文本」判断的话，
        // AI 会变得**完全无法被打断**，而那比「多等一会儿」糟得多。
        //
        // 所以留了一条**只用时长**的出路：人声持续 ≥
        // `ConversationConfig.bargeInUnknownSpeechMs`（1000ms）却什么都没识别出来，
        // 就不再当成噪音。
        startAiSpeaking(interChunkDelayMs = 1_500)
        harness.awaitAudioDrained()
        val stopsBefore = harness.audioPlayer.stopCount

        // ⚠️ 刻意**不**喂任何识别结果 —— 这正是这条用例要模拟的情况。
        // 1100ms → 34 个 32ms 的 VAD 帧 = 1088ms ≥ 1000ms。
        harness.pushSpeech(1_100)
        harness.awaitAudioDrained()
        harness.pushSilence()
        harness.awaitAudioDrained()

        assertFalse(
            "说了一大段却什么都没识别出来，不能当成噪音（当前 ${harness.state}）",
            harness.ttsEngine.isSpeaking(),
        )
        assertTrue(
            "状态机要接上这一轮（当前 ${harness.state}）",
            harness.state is ConversationState.ChildSpeaking,
        )
        assertTrue("应当真的停了一次", harness.audioPlayer.stopCount > stopsBefore)
    }

    @Test
    fun `孩子插话时只是一声咳嗽，AI 不该停下来`() = runBlocking {
        // ## 这条守的是「第二关」：声音分类
        //
        // 打断门槛（500ms 连续人声）能挡住**没有被识别成文字**的咳嗽。
        // 但 ASR 经常把一声咳嗽转成「咳咳」—— 那时它和一句话在文本上
        // 长得一模一样，而 `BargeInJudge` 的词表拦不住它
        // （「咳咳」不是填充词，它压根不是一个语气词）。
        //
        // `SpeechClassifier` 正是为这件事存在的（方案 §16 / §62），
        // 它一直在 `onTurnEnded` 那条路上工作，而**打断这条路以前没接** ——
        // 于是「咳嗽一声 AI 就断半句」在门槛提高之后依然存在，只是更难复现。
        startAiSpeaking(interChunkDelayMs = 800)
        harness.awaitAudioDrained()
        val stopsBefore = harness.audioPlayer.stopCount

        childMumbles("咳咳")
        harness.awaitAudioDrained()
        harness.pushSilence()
        harness.awaitAudioDrained()

        assertTrue(
            "一声咳嗽不该把 AI 打断（当前 ${harness.state}）",
            harness.ttsEngine.isSpeaking(),
        )
        assertEquals("不该产生新的停止", stopsBefore, harness.audioPlayer.stopCount)

        val debug = harness.engine.observeDebugState().value
        assertEquals("不该记成一次打断", 0L, debug.metrics.bargeInCount)
        assertEquals("应当记成一次被忽略的插话", 1L, debug.ignoredBargeInCount)
        assertTrue(
            "依据里要说明是分类器拦下的，实际：${debug.bargeInReason}",
            debug.bargeInReason.contains("COUGH"),
        )
    }

    @Test
    fun `被忽略那一段的最终识别结果晚回来，也不会污染下一轮`() = runBlocking {
        // ## 这条守的是「清一次不够」那个窗口
        //
        // 忽略那一刻清 `TurnDetector` 只能清掉**已经到手的**文本。
        // 而 `endUtterance()` 之后最终识别结果还要走一次网络往返（云端那条路），
        // 它回来时会照常写进去 —— 于是下一轮孩子的第一句话变成
        // 「嗯恐龙有多大」，而界面上看不出来（每个字都识别对了）。
        //
        // ⚠️ 这个窗口**只在云端识别那条路上存在**（本机识别是同步返回的），
        // 所以它是典型的「测试全绿、真机偶尔出错」。这里刻意把最终结果
        // **排在 SpeechEnded 之后**来复现它。
        startAiSpeaking(interChunkDelayMs = 800)
        harness.awaitAudioDrained()

        childMumbles("嗯")
        harness.awaitAudioDrained()
        harness.pushSilence()
        harness.awaitAudioDrained()

        // 最终结果**晚于 SpeechEnded** 才回来。
        harness.asr.emitFinal("嗯")
        harness.awaitAudioDrained()

        // 等 AI 把这一句说完，回到监听。
        harness.awaitState(waitBudget, "AI 应当说完并回到监听") {
            it is ConversationState.Listening
        }

        // 孩子真正说一句话 —— 这一轮的 prompt 是判据。
        harness.fakeTts.delayBetweenChunksMs = 0
        mockLlm.enqueue(ResponseAction.QUESTION, "霸王龙有多大呢？")
        harness.speak("恐龙有多大？")
        harness.pushSilence()
        awaitUntil(waitBudget) { mockLlm.requests.size >= 2 }

        val prompt = mockLlm.requests.last().userPrompt
        assertFalse(
            "被忽略的那声「嗯」不该出现在下一轮的 prompt 里，实际：$prompt",
            prompt.contains("嗯"),
        )
        assertTrue(
            "孩子真正说的话要原样送进去，实际：$prompt",
            prompt.contains("恐龙有多大"),
        )
    }

    @Test
    fun `AI 没在说话时，一声「嗯」仍然是一次正常的识别结果`() = runBlocking {
        // ⚠️ 伪双工的判据**只作用在 AI 出声期间**。
        //
        // AI 没在说话时，「嗯」很可能就是回答（「要不要听恐龙的故事？」→「嗯」），
        // 那时把它忽略掉才是错的 —— 而「它是不是回答」这件事规则版分不出来，
        // 所以那条线画在「AI 有没有在出声」上，而不是画在词表上。
        harness.startAndAwaitListening()

        harness.speak("嗯")

        assertTrue(
            "AI 没在说话时「嗯」应当照常成为一轮（当前 ${harness.state}）",
            harness.state is ConversationState.ChildSpeaking,
        )
        assertEquals(
            "也不该记成「被忽略的插话」",
            0L,
            harness.engine.observeDebugState().value.ignoredBargeInCount,
        )
    }

    // -----------------------------------------------------------------------
    // 不误报
    // -----------------------------------------------------------------------

    @Test
    fun `AI 没在说话时不会误记打断`() = runBlocking {
        harness.startAndAwaitListening()

        // 正常说话，此时 AI 并没有在播放
        harness.speak("恐龙是什么？")

        assertEquals(
            "没有 AI 播放就不该记打断",
            0L,
            harness.engine.observeDebugState().value.metrics.bargeInCount,
        )
    }

    @Test
    fun `UI 主动 interrupt 也会停止播放`() = runBlocking {
        startAiSpeaking()

        harness.engine.interrupt()

        harness.awaitState(waitBudget, "状态应当变成 ConversationState.Listening") { it is ConversationState.Listening }
        assertFalse(harness.ttsEngine.isSpeaking())
        assertTrue(harness.audioPlayer.stopCount > 0)
    }

    // -----------------------------------------------------------------------
    // 打断之后对话能继续
    // -----------------------------------------------------------------------

    @Test
    fun `打断之后还能完成新的一轮`() = runBlocking {
        startAiSpeaking()

        childInterrupts()
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.ChildSpeaking") { it is ConversationState.ChildSpeaking }
        harness.asr.emitFinal("不是，是霸王龙！")

        // 关掉 TTS 延迟，免得第二轮又要等
        harness.fakeTts.delayBetweenChunksMs = 0
        mockLlm.enqueue(ResponseAction.QUESTION, "霸王龙呀，它有多大呢？")

        harness.pushSilence()
        harness.awaitState(waitBudget, "打断后新的一轮也要能结束") {
            it is ConversationState.Listening
        }
        awaitUntil(waitBudget) { mockLlm.requests.size >= 2 }

        assertEquals("打断之后应当继续完成一整轮", 2, mockLlm.requests.size)
    }

    @Test
    fun `打断之后 VAD 恢复常规灵敏度，孩子继续说仍能被识别`() = runBlocking {
        startAiSpeaking()

        childInterrupts()
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.ChildSpeaking") { it is ConversationState.ChildSpeaking }

        assertEquals(
            "打断当下就应当切到 INTERRUPTED",
            io.github.rockbenben.kidsai.audio.AudioMode.INTERRUPTED.name,
            harness.engine.observeDebugState().value.audioMode,
        )

        // 关键：AI 播放期间 VAD 是被调低灵敏度的（§36）。
        // 打断之后必须恢复，否则孩子接着说会被整段漏掉。
        harness.pushSilence()
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.WaitingForContinuation") { it is ConversationState.WaitingForContinuation }

        assertTrue(harness.state is ConversationState.WaitingForContinuation)
    }
}
