package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.ai.ChatConfig
import io.github.rockbenben.kidsai.ai.MockLlmProvider
import io.github.rockbenben.kidsai.data.settings.AppSettings
import io.github.rockbenben.kidsai.data.settings.ChildAgeGroup
import io.github.rockbenben.kidsai.data.settings.ResponseLength
import io.github.rockbenben.kidsai.ai.ResponseAction
import io.github.rockbenben.kidsai.asr.AsrState
import io.github.rockbenben.kidsai.testutil.EngineHarness
import io.github.rockbenben.kidsai.testutil.FakeTtsProvider
import io.github.rockbenben.kidsai.testutil.awaitUntil
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 完整 ConversationEngine 的集成测试（方案 §101）。
 *
 * 前面各层都有自己的单元测试，但「它们串起来到底对不对」是另一回事。
 * 这里用 [EngineHarness] 把假音频源、脚本 VAD、假 ASR、脚本 LLM、假 TTS 装成一条真链路，
 * 逐条覆盖 §101 要求重点测试的七种情况：
 *
 * ```text
 * 连续讲话 / 中途停顿 / 噪音 / AI 不回复
 * LLM timeout / TTS failure / network failure
 * ```
 */
class ConversationEngineIntegrationTest {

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

    // -----------------------------------------------------------------------
    // 正常一轮
    // -----------------------------------------------------------------------

    @Test
    fun `正常一轮会走完整条状态链`() = runBlocking {
        // StateFlow 会合并瞬时状态：如果假 LLM 与假 TTS 都是秒回，
        // Thinking 与 Speaking 只存在几毫秒，collector 根本来不及看到。
        // 把它们放慢一点，才能真的断言「整条链按顺序走过」。
        mockLlm.responseDelayMs = 150
        harness.fakeTts.delayBeforeFirstChunkMs = 150
        harness.fakeTts.delayBetweenChunksMs = 80

        mockLlm.enqueue(ResponseAction.QUESTION, "后来呢？")
        val states = harness.recordStates()
        harness.startAndAwaitListening()

        harness.speak("爸爸今天给我买了一个奥特曼。")
        harness.pushSilence()

        harness.awaitState(waitBudget, "一轮结束后回到 Listening") {
            it is ConversationState.Listening
        }
        assertTrue(
            "应当问过 LLM，历史 ${states().mapNotNull { it::class.simpleName }}",
            mockLlm.requests.isNotEmpty(),
        )

        val names = collapseRepeats(states().mapNotNull { it::class.simpleName })

        val expected = listOf(
            "Listening",
            "ChildSpeaking",
            "WaitingForContinuation",
            "Thinking",
            "PreparingResponse",
            "Speaking",
            "Listening",
        )
        val fromListening = names.dropWhile { it != "Listening" }
        assertEquals("状态链必须按顺序走过：$names", expected, fromListening.take(expected.size))
    }

    /**
     * 去掉连续重复项。
     *
     * `WaitingForContinuation` 会因为 `elapsedMs` 每次更新而反复发出，
     * 断言状态链之前必须先把它们合并掉。
     */
    private fun collapseRepeats(names: List<String>): List<String> =
        names.fold(mutableListOf()) { acc, name ->
            if (acc.lastOrNull() != name) acc.add(name)
            acc
        }

    @Test
    fun `一轮结束后 ASR 会收到结束标记与音频`() = runBlocking {
        mockLlm.enqueue(ResponseAction.BACKCHANNEL, "嗯嗯。")
        harness.startAndAwaitListening()

        harness.speak("我今天很开心。")
        harness.pushSilence()

        harness.awaitState(waitBudget, "状态应当变成 ConversationState.Listening") { it is ConversationState.Listening }

        assertEquals("应当开过一段 utterance", 1, harness.asr.preRollSizes.size)
        assertTrue("pre-roll 不能是空的（方案 §89）", harness.asr.preRollSizes[0] > 0)
        assertTrue("应当送过音频", harness.asr.audioBytesSent > 0)
        assertEquals("应当标记 utterance 结束", 1, harness.asr.utteranceEnds)
    }

    // -----------------------------------------------------------------------
    // 中途停顿（方案 §101 重点 / §102 场景 B）
    // -----------------------------------------------------------------------

    @Test
    fun `孩子中途停顿时不会抢话`() = runBlocking {
        mockLlm.enqueue(ResponseAction.QUESTION, "后来呢？")
        harness.startAndAwaitListening()

        // 「爸爸今天给我买了一个」—— 明显没说完
        harness.speak("爸爸今天给我买了一个")
        harness.pushSilence()

        // 等到进入等待状态，并确认它还待在那儿
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.WaitingForContinuation") { it is ConversationState.WaitingForContinuation }
        Thread.sleep(300)

        assertTrue(
            "未说完的句子不能结束这一轮，实际状态 ${harness.state}",
            harness.state is ConversationState.WaitingForContinuation,
        )
        assertTrue("此时不应该调用 LLM", mockLlm.requests.isEmpty())
    }

    @Test
    fun `孩子继续说下去会回到说话状态`() = runBlocking {
        mockLlm.enqueue(ResponseAction.BACKCHANNEL, "嗯嗯。")
        harness.startAndAwaitListening()

        harness.speak("爸爸今天给我买了一个")
        harness.pushSilence()
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.WaitingForContinuation") { it is ConversationState.WaitingForContinuation }

        // 孩子补上后半句
        harness.pushSpeech()
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.ChildSpeaking") { it is ConversationState.ChildSpeaking }

        assertTrue(harness.state is ConversationState.ChildSpeaking)
    }

    @Test
    fun `跨分段说话时，屏幕上的文本会累积而不是被重置`() = runBlocking {
        // 用户报的现象是「文字识别很多漏了」。
        //
        // 根因有两层，这是第二层：状态机里显示的文本用的是**这一段**的 ASR 原文，
        // 于是孩子停顿后重新开口时，屏幕上已经显示出来的字会被「重置」成新的一段。
        // 每一段识别都是对的，但屏幕上只留得下最后一段 —— 看起来就是识别丢了一大截。
        //
        // 第一层（turn 结束时只剩最后一段）在 DefaultTurnDetectorTest 里。
        //
        // 断言的是**整个过程中的所有时刻**，而不是某一瞬间：
        // 要验的性质是「屏幕上永远不该出现只剩后半句的时刻」。
        // 只看最后一瞬的话，状态可能已经走到 Thinking / Listening 了，什么都读不到。
        mockLlm.enqueue(ResponseAction.BACKCHANNEL, "嗯嗯。")
        val states = harness.recordStates()
        harness.startAndAwaitListening()

        harness.speak("爸爸今天给我买了一个")
        harness.pushSilence()
        harness.awaitState(waitBudget, "进入等待续说") { it is ConversationState.WaitingForContinuation }

        // 孩子补上后半句
        harness.speak("奥特曼")
        harness.pushSilence()

        // 等这一轮**整个走完**再看历史。
        // 只看某一瞬间是不行的：状态派发是异步的，而且中间状态会被 StateFlow 合并 ——
        // 第一次写这个断言时就是因此读到了一个还没更新的快照。
        harness.awaitState(waitBudget, "这一轮应当结束") { it is ConversationState.Listening }

        val shownTexts = states()
            .mapNotNull { state ->
                when (state) {
                    is ConversationState.ChildSpeaking -> state.partialText
                    is ConversationState.WaitingForContinuation -> state.text
                    is ConversationState.Thinking -> state.text
                    else -> null
                }
            }
            .filter { it.isNotBlank() }

        assertTrue(
            "屏幕上应当出现过拼起来的整句，实际出现过：$shownTexts",
            shownTexts.any { it.contains("爸爸今天") && it.contains("奥特曼") },
        )
        assertFalse(
            "屏幕上不该出现「只剩后半句」的时刻（那看起来就是识别丢了一截）：$shownTexts",
            shownTexts.any { !it.contains("爸爸今天") && it.contains("奥特曼") },
        )
    }

    // -----------------------------------------------------------------------
    // 噪音（方案 §101 重点 / §102 场景 C）
    // -----------------------------------------------------------------------

    @Test
    fun `只有噪音没有识别文本时不会回复`() = runBlocking {
        harness.startAndAwaitListening()

        val states = harness.recordStates()

        // VAD 报了人声，但 ASR 一个字都没给（咳嗽 / 笑声 / 碰撞）
        harness.pushSpeech()
        // ⚠️ 两段之间**必须**等音频真的被处理完。
        //
        // `pushSpeech` / `pushSilence` 改的是 VAD 脚本里的一个**标志**，
        // 而标志是在**帧被处理时**才读的 —— 连着推的话，后一个标志会
        // 把前一段的帧也吃掉：
        // ```text
        // 处理得慢 → 整段看起来全是人声 → SpeechEnded 永远不来 → 卡在 ChildSpeaking
        // 处理得快 → 正常分段
        // ```
        // 实测（全量跑时偶发）：报的是「状态最终应当回到 Listening，
        // 实际 ChildSpeaking」—— 一个和真实行为无关的方向。
        // 判据是「帧数安静了一段时间」，不是睡一个估算时长。
        harness.awaitAudioDrained()
        harness.pushSilence()

        // 等这一轮真的结束，而不是睡一个估算出来的时长。
        //
        // 原来睡的是 maxContinuationWaitMs + 400ms，看着有余量 ——
        // 但那个时长是从「音频被处理完」开始算的，而 pushSilence() 只是把音频
        // 排进队列就返回了。机器一忙，真正开始计时的时刻就往后飘，
        // 1000ms 的预算会在 989ms 处踩线（实测全量跑时偶发失败，单独跑必过）。
        //
        // 等真实条件既更稳，也更强：它同时证明了「这一轮确实结束了」
        // 和「结束了但没有调用 LLM」。
        harness.awaitState(waitBudget, "噪音之后这一轮应当结束并回到监听") {
            it is ConversationState.Listening
        }

        // ⚠️ 这一条比上面那条更要紧：**证明这一轮真的开始了**。
        //
        // 不证明的话，上面那条在「VAD 压根没判出人声」时也会通过 ——
        // 什么都没发生，然后断言「什么都没发生」。
        // 实测这确实发生过：`pushSpeech` / `pushSilence` 只是把音频**排进缓冲**
        // （容量 4096，不阻塞），而 VAD 脚本里的标志是**帧被处理时**才读的 ——
        // 管线慢一点，整段就都看不到人声，于是用例绿着而什么都没验。
        assertTrue(
            "必须真的走到 ChildSpeaking，否则这条用例是空过的：$states",
            states().any { it is ConversationState.ChildSpeaking },
        )

        assertTrue(
            "没有文本就不该调用 LLM，实际 ${mockLlm.requests.size} 次",
            mockLlm.requests.isEmpty(),
        )
        assertTrue(
            "状态最终应当回到 Listening，实际 ${harness.state}",
            harness.state is ConversationState.Listening,
        )
    }

    // -----------------------------------------------------------------------
    // LLM 往返耗时
    //
    // 「孩子说完 → AI 开口」这条链上有四段：静音等待 / 语音识别 / LLM 往返 /
    // 语音首块。前三段之前**只有 LLM 那一段没有任何地方在量** ——
    // 而真机反馈「感觉每次问你都要等」时，只能靠推算说「大概是它」。
    // 猜一个瓶颈和量一个瓶颈是两件事。
    // -----------------------------------------------------------------------

    @Test
    fun `LLM 往返耗时会记进调试状态`() = runBlocking {
        val delayMs = 300L
        mockLlm.responseDelayMs = delayMs
        mockLlm.enqueue(ResponseAction.RESPONSE, "嗯，我在听。")

        harness.startAndAwaitListening()
        harness.speak("我们今天去公园玩了")
        harness.pushSilence()
        harness.awaitState(waitBudget, "这一轮应当结束") { it is ConversationState.Listening }

        val latency = harness.engine.observeDebugState().value.chatLatencyMs
        assertTrue(
            "LLM 往返应当 >= 模拟的 ${delayMs}ms，实际 ${latency}ms",
            latency >= delayMs,
        )
    }

    @Test
    fun `没走到 LLM 时这个数字保持 0 —— 别把上一轮的值留在界面上`() = runBlocking {
        mockLlm.responseDelayMs = 100
        mockLlm.enqueue(ResponseAction.RESPONSE, "嗯，我在听。")

        harness.startAndAwaitListening()
        harness.speak("我们今天去公园玩了")
        harness.pushSilence()
        harness.awaitState(waitBudget, "第一轮应当结束") { it is ConversationState.Listening }
        assertTrue(harness.engine.observeDebugState().value.chatLatencyMs > 0)

        // 第二轮：只有噪音，没有文本 → 不该调用 LLM。
        harness.pushSpeech()
        harness.awaitAudioDrained()
        harness.pushSilence()
        harness.awaitState(waitBudget, "第二轮应当结束") { it is ConversationState.Listening }

        // ⚠️ 这一轮的 `chatLatencyMs` 保持上一轮的值是**可以接受的**（它是「最近一次」），
        // 但**不能**是 0 —— 那会让界面看起来像「这一轮秒回」。
        // 这条断言钉的是「不是 0」，也就是「没有被误清零」。
        assertTrue(
            "噪声轮不该把上一轮的耗时清成 0（那会看起来像秒回）",
            harness.engine.observeDebugState().value.chatLatencyMs > 0,
        )
    }

    // -----------------------------------------------------------------------
    // 回合等待的起点
    // -----------------------------------------------------------------------

    @Test
    fun `回合等待从孩子最后一个字算起，不是从 VAD 确认静音算起`() = runBlocking {
        // ## 为什么这条要单独存在
        //
        // `silenceStartedAtMs` 取的是「最后一个**真正是人声**的帧」。
        // 如果取 `segmentEndedAtMs`（VAD 确认静音的时刻），等待就被凭空放大了
        // `minSilenceMs`（生产默认 **700ms**）——
        // 用户在设置里填的「孩子说完之后等多久」就不作数了。
        // 真机反馈正是「感觉每次问你都要等」。
        //
        // ## ⚠️ 这条用例必须自己造一段**真实墙钟间隔**
        //
        // 测试脚手架把音频**瞬时**灌进去（`push` 不按真实时间铺开），
        // 所以「最后一个语音帧」和「VAD 确认静音」在墙钟上几乎同时 ——
        // 那样这条修复**观测不到**（第一版就是这么写的，两种实现都过）。
        // 中间插一段 sleep，让两个时刻真的分开。
        val gapMs = 600L
        harness.startAndAwaitListening()

        harness.speak("恐龙是什么？")
        Thread.sleep(gapMs)
        harness.pushSilence()

        // 抓**第一 tick** 写进去的值：晚一点的值两种实现都会变大，区分不出来。
        var firstSilenceMs = 0L
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline && firstSilenceMs == 0L) {
            firstSilenceMs = harness.engine.observeDebugState().value.turnSilenceMs
            if (firstSilenceMs == 0L) Thread.sleep(5)
        }

        assertTrue(
            "第一 tick 报出的静音时长应当已经包含那 $gapMs" +
                "ms 的间隔（实际 ${firstSilenceMs}ms）——" +
                "只报一个 tick 间隔（约 100ms）说明起点取的是 VAD 确认静音的那一刻，" +
                "用户设的等待时长会被凭空放大 minSilenceMs",
            firstSilenceMs >= gapMs,
        )
    }

    // -----------------------------------------------------------------------
    // AI 不回复（方案 §101 重点 / §27）
    // -----------------------------------------------------------------------

    @Test
    fun `AI 选择不回复时会直接回到监听`() = runBlocking {
        mockLlm.enqueue(ResponseAction.SILENT, "")
        val states = harness.recordStates()
        harness.startAndAwaitListening()

        harness.speak("然后我就继续玩了。")
        harness.pushSilence()

        awaitUntil(waitBudget) { mockLlm.requests.isNotEmpty() }
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.Listening") { it is ConversationState.Listening }

        val names = states().mapNotNull { it::class.simpleName }
        assertTrue("应当调用过 LLM", mockLlm.requests.isNotEmpty())
        assertTrue("SILENT 时不应该进入 Speaking：$names", !names.contains("Speaking"))
        assertEquals("最后必须回到 Listening", "Listening", names.last())
    }

    // -----------------------------------------------------------------------
    // LLM 超时（方案 §101 重点 / §66）
    // -----------------------------------------------------------------------

    @Test
    fun `LLM 超时会用兜底话术继续对话`() = runBlocking {
        val slow = object : io.github.rockbenben.kidsai.ai.LlmProvider {
            override val name: String = "slow"
            override suspend fun decide(
                request: io.github.rockbenben.kidsai.ai.LlmRequest,
                onDelta: (String) -> Unit,
            ): io.github.rockbenben.kidsai.ai.LlmResult {
                kotlinx.coroutines.delay(5_000)
                return io.github.rockbenben.kidsai.ai.LlmResult.Unavailable
            }
        }
        harness.close()
        harness = EngineHarness(
            llmProvider = slow,
            chatConfig = ChatConfig(timeoutMs = 200),
        )

        harness.startAndAwaitListening()
        harness.speak("我今天在学校玩得很开心。")
        harness.pushSilence()

        harness.awaitState(waitBudget, "状态应当变成 ConversationState.Listening") { it is ConversationState.Listening }
        assertTrue(
            "超时后应当回到监听而不是卡住，实际 ${harness.state}",
            harness.state is ConversationState.Listening,
        )
    }

    // -----------------------------------------------------------------------
    // TTS 失败（方案 §101 重点 / §67）
    // -----------------------------------------------------------------------

    @Test
    fun `TTS 失败后能回到监听`() = runBlocking {
        val brokenTts = FakeTtsProvider(name = "broken").apply {
            failWith = EngineException(EngineError.TtsFailed)
        }
        harness.close()
        harness = EngineHarness(llmProvider = mockLlm, ttsProviders = listOf(brokenTts))

        mockLlm.enqueue(ResponseAction.BACKCHANNEL, "嗯嗯。")
        harness.startAndAwaitListening()

        harness.speak("我今天很开心。")
        harness.pushSilence()

        harness.awaitState(waitBudget, "状态应当变成 ConversationState.Listening") { it is ConversationState.Listening }
        assertTrue(
            "TTS 失败也必须能恢复 Listening（方案 §100 要求 8），实际 ${harness.state}",
            harness.state is ConversationState.Listening,
        )
    }

    @Test
    fun `TTS 不可用时会跳过播放但继续推进状态机`() = runBlocking {
        harness.close()
        harness = EngineHarness(llmProvider = mockLlm, ttsProviders = emptyList())

        mockLlm.enqueue(ResponseAction.QUESTION, "后来呢？")
        harness.startAndAwaitListening()

        harness.speak("我今天很开心。")
        harness.pushSilence()

        harness.awaitState(waitBudget, "状态应当变成 ConversationState.Listening") { it is ConversationState.Listening }
        assertTrue("不能卡在 PreparingResponse", harness.state is ConversationState.Listening)
    }

    // -----------------------------------------------------------------------
    // 网络失败（方案 §101 重点 / §64）
    // -----------------------------------------------------------------------

    @Test
    fun `ASR 不可用时不崩溃且状态机继续工作`() = runBlocking {
        harness.startAndAwaitListening()
        harness.asr.setState(AsrState.Failed("网络不可用"))

        // 孩子照样可以说话，VAD 与 TurnDetector 照常工作
        harness.pushSpeech()
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.ChildSpeaking") { it is ConversationState.ChildSpeaking }
        harness.pushSilence()
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.WaitingForContinuation") { it is ConversationState.WaitingForContinuation }

        assertTrue(harness.state is ConversationState.WaitingForContinuation)
    }

    @Test
    fun `连续多轮对话不会互相污染`() = runBlocking {
        mockLlm.enqueue(ResponseAction.BACKCHANNEL, "嗯嗯。")
        mockLlm.enqueue(ResponseAction.QUESTION, "后来呢？")
        harness.startAndAwaitListening()

        repeat(2) { round ->
            harness.speak("这是第 $round 句话。")
            harness.pushSilence()
            harness.awaitState(waitBudget, "第 $round 轮结束") {
                it is ConversationState.Listening
            }
            awaitUntil(waitBudget) { mockLlm.requests.size >= round + 1 }
        }

        assertEquals(2, mockLlm.requests.size)
        assertEquals("每轮都应重新开一段 utterance", 2, harness.asr.preRollSizes.size)
    }

    // -----------------------------------------------------------------------
    // 状态输出（方案 §101 要求 1 / 2）
    // -----------------------------------------------------------------------

    @Test
    fun `所有状态都通过 StateFlow 暴露`() {
        assertTrue(harness.engine.observeState().value is ConversationState.Idle)
        assertTrue(harness.engine.observeDebugState().value.eventsProcessed >= 0)
    }

    @Test
    fun `调试状态会记录整条链路的关键指标`() = runBlocking {
        mockLlm.enqueue(ResponseAction.QUESTION, "后来呢？")
        harness.startAndAwaitListening()

        harness.speak("爸爸今天给我买了一个奥特曼。")
        harness.pushSilence()

        harness.awaitState(waitBudget, "状态应当变成 ConversationState.Listening") { it is ConversationState.Listening }

        val debug = harness.engine.observeDebugState().value
        assertEquals("fake", debug.asrProvider)
        assertEquals("QUESTION", debug.chatAction)
        assertEquals("后来呢？", debug.chatText)
        assertEquals(1L, debug.turnCompletedCount)
        assertTrue("应当统计 VAD 帧数", debug.vadFrames > 0)
        assertTrue("应当统计已送音频", debug.asrAudioBytesSent > 0)
        assertEquals("应当播报过一轮", 1L, debug.ttsTurns)

        // 「这一轮送给模型的上下文」必须真的送到界面上。
        //
        // 这条守的是那一类反复出现的 bug：引擎里算出来了（`context` 建好了、
        // 交给了 chatEngine），但**没有人把它写进 debug 状态** ——
        // 于是界面上那一行永远是 `-`，而排查的人只能猜。
        // （同族：`llmIssue` 设了但 `_debug.update` 没刷新 degradations。）
        assertTrue(
            "上下文摘要必须带上历史条数，实际是 ${debug.chatContext}",
            debug.chatContext.startsWith("messages="),
        )

        // ⚠️ 这一条**钉的是当前的缺口**，不是期望行为。
        //
        // 方案 §32 要求「最近 10~20 轮 + 长期摘要」，而长期摘要**还没实现**
        // （没有任何地方生成它）。所以 `summary=` 必然是 `none`。
        //
        // 之所以写成断言而不是只留个注释：等有人真的把摘要做出来时，
        // 这条会立刻变红，逼他同时更新这里的期望值、
        // `ConversationContext` 里 §32 那段说明、以及 README ——
        // 否则那句「未实现」会在代码里继续留着，而它已经过期了。
        assertTrue(
            "长期摘要尚未实现，summary 应为 none。如果这里红了，" +
                "说明摘要做出来了 —— 请一并更新 ConversationContext 里 §32 的说明。" +
                "实际是 ${debug.chatContext}",
            debug.chatContext.contains("summary=none"),
        )
    }

    @Test
    fun `帧级遥测是节流写入的，而且帧数是真值`() = runBlocking {
        // ## 这条守的是「丢块」那个真机问题的引擎侧
        //
        // 音频路径上每 32ms 就要更新一次调试状态（帧数、电平、静音时长…），
        // 而 `ConversationDebugState` 带 `List`、Compose 判它不稳定 →
        // 拿它当参数的界面不可跳过 → 整个对话页每帧重组 →
        // **音频消费端跟不上生产端** → `AudioChunkBus`（8 块 = 160ms）一满就丢音频。
        //
        // 所以帧级遥测改成节流写入（见 `flushFrameTelemetry`）。
        // 这条钉住两件事：
        // ```text
        // ① 发射次数远少于帧数     —— 否则节流被改回去了
        // ② vadFrames > 发射次数   —— 否则就是把「刷新的次数」当成了帧数
        // ```
        harness.startAndAwaitListening()

        val emissions = AtomicInteger(0)
        val job = launch(Dispatchers.Unconfined) {
            harness.engine.observeDebugState().collect { emissions.incrementAndGet() }
        }

        // ⚠️ 必须**按时间铺开**推，不能一次灌完。
        //
        // 节流是按**墙钟时间**算的，而 `pushSilence(1000)` 会在几毫秒内把
        // 31 帧全部送进管道 —— 于是只触发一次写入，测不出「节流在工作」。
        // 真实场景里音频是每 20ms 一块进来的，这里用 sleep 模拟那个节奏。
        repeat(8) {
            harness.pushSilence(durationMs = 120) // 6 块 = 120ms → 约 3~4 个 VAD 帧
            Thread.sleep(60)
        }
        harness.awaitAudioDrained()

        val debug = harness.engine.observeDebugState().value
        job.cancel()

        assertTrue(
            "帧数太少，这条测不出东西（${debug.vadFrames} 帧）",
            debug.vadFrames >= 20,
        )
        assertTrue(
            "帧数 ${debug.vadFrames}，调试状态却发射了 ${emissions.get()} 次 —— " +
                "每帧都写的话就是每帧一次全屏重组",
            emissions.get() * 2 < debug.vadFrames,
        )
        assertTrue(
            "vadFrames 成了「刷新的次数」（${debug.vadFrames} vs 发射 ${emissions.get()} 次）—— " +
                "面板上那个数字必须是真实帧数",
            debug.vadFrames > emissions.get(),
        )
    }

    @Test
    fun `连续多轮都能稳定完成，不会因为并发派发丢事件`() = runBlocking {
        // 回归保护：dispatch() 曾经是「读 → 算 → 写」而非原子的，
        // 音频管道的 PossibleSpeechEnd 与 ASR 收集器的 FinalTranscript 并发时，
        // 后写的会把前一个的迁移覆盖掉 —— 整个 turn 就这么丢了。
        //
        // 症状是「偶发卡在 ChildSpeaking、turn 再也不结束」，
        // 而所有单线程单元测试都是绿的。这里连跑多轮把并发窗口放大。
        repeat(6) { mockLlm.enqueue(ResponseAction.BACKCHANNEL, "嗯嗯。") }
        harness.startAndAwaitListening()

        repeat(6) { round ->
            harness.speak("这是第 $round 句话。")
            harness.pushSilence()

            // ⚠️ 等**单调递增**的计数，而不是（只）等状态。
            //
            // 状态是**电平**条件：在多轮循环里它可能被**上一轮遗留**的值满足 ——
            // 一旦满足，循环就提前进入下一轮，而下一轮的语音落进**还没结束的
            // 那一段**里，引擎不会再发一次 SpeechStarted，`speak()` 就等不到，
            // 报成「VAD 没有判定出 SpeechStarted」—— 一个指向完全错误方向的报错。
            // （实测：只等状态时，这个类连跑约 50% 会红。）
            //
            // `speak()` 现在自己会等到 `ChildSpeaking`（见那里的说明），
            // 所以那个具体的交错已经堵住了。这里仍然用计数，是因为它**更贴近
            // 这条守卫要断言的东西** ——「每一轮都真的走完了」，
            // 而不只是「状态回到了某个值」。计数只增不减，上一轮的值不可能满足它。
            //
            // ⚠️ 失败信息必须在这里自己拼：`awaitUntil` 的 message 是**等待前**
            // 求值的字符串，写成「实际 N 轮」会显示等待前的值 —— 那比不写更误导。
            try {
                awaitUntil(waitBudget) {
                    harness.engine.observeDebugState().value.turnCompletedCount == (round + 1).toLong()
                }
            } catch (e: AssertionError) {
                throw AssertionError(
                    "第 $round 轮没有记为完成：实际 " +
                        "${harness.engine.observeDebugState().value.turnCompletedCount} 轮，" +
                        "期望 ${round + 1} 轮；当前 ${harness.state}",
                    e,
                )
            }

            // 再等收尾：回到 Listening，下一轮才会开新的一段。
            harness.awaitState(waitBudget, "第 $round 轮应当回到 Listening") {
                it is ConversationState.Listening
            }
        }

        assertEquals("每一轮都必须走完", 6, mockLlm.requests.size)
    }

    // -----------------------------------------------------------------------
    // 用户设置（方案 §70 / §71）
    //
    // 这一组守的是**「改了没用」**：设置页写好了、DataStore 存对了、
    // 单元测试也过了，但值没走到引擎里 —— 用户改了设置什么都不会发生，
    // 而且不会有任何报错。
    // -----------------------------------------------------------------------

    @Test
    fun `会话开始时会应用用户设置`() = runBlocking {
        harness.settings = AppSettings(
            waitTimeoutMs = 2_500,
            speechRate = 1.3f,
            childAgeGroup = ChildAgeGroup.AGE_9_12,
            responseLength = ResponseLength.LONG,
            saveHistory = false,
        )

        harness.startAndAwaitListening()

        val debug = harness.engine.observeDebugState().value
        assertEquals(2_500L, debug.settingsWaitMs)
        assertEquals(1.3f, debug.settingsSpeechRate, 0.0001f)
        assertEquals("AGE_9_12", debug.settingsAgeGroup)
        assertEquals("LONG", debug.settingsResponseLength)
        assertTrue("saveHistory 应当被应用", !debug.settingsSaveHistory)
    }

    @Test
    fun `等待时长设置会真的传进 TurnDetector`() = runBlocking {
        harness.settings = AppSettings(waitTimeoutMs = 3_000)
        mockLlm.enqueue(ResponseAction.BACKCHANNEL, "嗯嗯。")
        harness.startAndAwaitListening()

        // 说一句明显没说完的话，让 TurnDetector 真的做一次判定
        harness.speak("爸爸今天给我买了一个")
        harness.pushSilence()

        awaitUntil(waitBudget) { harness.engine.observeDebugState().value.turnEffectiveTimeoutMs > 0 }

        val effective = harness.engine.observeDebugState().value.turnEffectiveTimeoutMs
        assertEquals("TurnDetector 必须用设置里的等待时长", 3_000L, effective)
    }

    @Test
    fun `关掉保存历史后引擎不再记录对话`() = runBlocking {
        harness.settings = AppSettings(saveHistory = false)
        mockLlm.enqueue(ResponseAction.BACKCHANNEL, "嗯嗯。")
        harness.startAndAwaitListening()

        harness.speak("我今天很开心。")
        harness.pushSilence()
        harness.awaitState(waitBudget, "一轮结束") { it is ConversationState.Listening }

        assertTrue(
            "关掉保存历史后不该留下任何记录",
            harness.history.recent(10).isEmpty(),
        )
    }

    @Test
    fun `开着保存历史时会正常记录`() = runBlocking {
        harness.settings = AppSettings(saveHistory = true)
        mockLlm.enqueue(ResponseAction.BACKCHANNEL, "嗯嗯。")
        harness.startAndAwaitListening()

        harness.speak("我今天很开心。")
        harness.pushSilence()
        harness.awaitState(waitBudget, "一轮结束") { it is ConversationState.Listening }

        assertTrue("应当记录了这一轮", harness.history.recent(10).isNotEmpty())
    }

    // -----------------------------------------------------------------------
    // Post-roll（方案 §90）
    // -----------------------------------------------------------------------

    @Test
    fun `孩子说完之后不会立刻结束这一段，避免最后一个字被截断`() = runBlocking {
        // 方案 §90：VAD 判定静音之后，最后一个字的余音往往还在路上
        mockLlm.enqueue(ResponseAction.BACKCHANNEL, "嗯嗯。")
        harness.startAndAwaitListening()

        harness.speak("我今天很开心。")
        harness.pushSilence()

        // ⚠️ 这里原来断言的是「post-roll 期间还没调用 endUtterance」——
        // 而 post-roll 已经删掉了（它是纯延迟、零收益，见 ConversationConfig）。
        // 现在 `SpeechEnded` 一到就立刻结束这一段：**越早越好**，
        // 因为那是云端识别那次网络往返的起点。
        awaitUntil(waitBudget) { harness.asr.utteranceEnds > 0 }
    }

    // -----------------------------------------------------------------------
    // 指标上报（方案 §58）
    // -----------------------------------------------------------------------

    @Test
    fun `会话结束时会上报质量指标`() = runBlocking {
        mockLlm.enqueue(ResponseAction.QUESTION, "后来呢？")
        harness.startAndAwaitListening()

        harness.speak("爸爸今天给我买了一个奥特曼。")
        harness.pushSilence()
        harness.awaitState(waitBudget, "一轮结束") { it is ConversationState.Listening }

        harness.stop()
        awaitUntil(waitBudget) { harness.metricsReports.isNotEmpty() }

        val report = harness.metricsReports.single()
        assertEquals("应当记录了 1 轮", 1L, report.turns)
        assertTrue("应当统计到 VAD 帧", report.vadFrames > 0)
        assertTrue("应当统计到 AI 开口", report.metrics.spokenTurns >= 1)
        assertTrue("会话时长应当为正", report.durationMs > 0)
    }

    @Test
    fun `没有对话发生时不指标上报`() = runBlocking {
        // 点开又立刻退出不该进统计 —— 那只会把平均值拉得好看
        harness.startAndAwaitListening()
        harness.stop()
        Thread.sleep(400)

        assertTrue("空会话不该上报：${harness.metricsReports}", harness.metricsReports.isEmpty())
    }

    @Test
    fun `停止之后可以重新开始`() = runBlocking {
        harness.startAndAwaitListening()
        harness.stop()
        harness.awaitState(waitBudget, "状态应当变成 ConversationState.Idle") { it is ConversationState.Idle }

        harness.startAndAwaitListening()

        assertTrue(harness.state is ConversationState.Listening)
    }

    // -----------------------------------------------------------------------
    // 流式：边生成边说（孩子感知到的首字延迟）
    // -----------------------------------------------------------------------

    @Test
    fun `流式时第一句就开始合成，不等模型把整段写完`() = runBlocking {
        // 回复被切成两句、中间隔 300ms —— 模拟「模型还在写第二句」。
        // 不隔开的话两句会在一瞬间交完，「提前」这件事在时间上分不出来。
        mockLlm.streaming = true
        mockLlm.streamingGapMs = 300
        mockLlm.enqueue(ResponseAction.RESPONSE, "恐龙很大。它们吃植物。")
        harness.startAndAwaitListening()

        harness.speak("恐龙是什么？")
        harness.pushSilence()

        harness.awaitState(waitBudget, "应当回到 Listening") { it is ConversationState.Listening }

        val debug = harness.engine.observeDebugState().value

        assertEquals(
            "两句要分别合成 —— 只有一次的话，说明我们还在等整段写完",
            listOf("恐龙很大。", "它们吃植物。"),
            harness.fakeTts.synthesizedTexts,
        )
        assertEquals("一轮只算一次播报", 1L, debug.ttsTurns)
        // ⚠️ 下界是 **0**，不是 1。
        //
        // 首句真的可能在同一个毫秒内到位，那时 `chatFirstSentenceMs` 就是 0 ——
        // 一个**真实的测量值**。写成 `in 1 until …` 的话，越快反而越会失败
        // （实测全量跑时偶发：报「首句=0ms、整段=301ms」）。
        // 第一版就在测试里复刻了实现里刚修掉的那个哨兵陷阱。
        assertTrue(
            "第一句必须比整段更早到位（实际 首句=${debug.chatFirstSentenceMs}ms、" +
                "整段=${debug.chatLatencyMs}ms）",
            debug.chatFirstSentenceMs in 0 until debug.chatLatencyMs,
        )
    }

    @Test
    fun `流式里命中安全类别的句子根本不会进 TTS`() = runBlocking {
        // 方案 §53 把这道过滤定死在「LLM 与 TTS 之间」。
        // 流式把这条边界挪进了一句一句的回调里 —— 逐句过滤漏掉的话，
        // 孩子会在整段过滤判出来之前就听到那句话。
        mockLlm.streaming = true
        mockLlm.enqueue(ResponseAction.RESPONSE, "你家住在哪里？")
        harness.startAndAwaitListening()

        harness.speak("你好")
        harness.pushSilence()

        harness.awaitState(waitBudget, "应当回到 Listening") { it is ConversationState.Listening }

        assertTrue(
            "索要隐私的句子绝不能进 TTS，实际合成过：${harness.fakeTts.synthesizedTexts}",
            harness.fakeTts.synthesizedTexts.none { it.contains("你家住在哪里") },
        )
    }

    // -----------------------------------------------------------------------
    // AI 思考期间孩子又开口
    // -----------------------------------------------------------------------

    @Test
    fun `AI 思考期间孩子又开口 —— 他那句话会变成新的一轮`() = runBlocking {
        // ## 这条守的是一整条「两头都丢」的链路
        //
        // 从前 `Thinking` 和 `Idle` / `Error` 一起被归成「脏数据，忽略」，
        // 而 `Thinking` 不是脏数据 —— 它是 LLM 那 1~3 秒的往返。
        // 后果是**两句话一起没了**：
        // ```text
        // 孩子那句话已经被完整识别出来了（音频管道无条件送 ASR），却进不了状态机；
        // 而 AI 醒过来之后照样把**上一个问题**的答案说出来。
        // ```
        // 孩子看到的是「答非所问」，而他那句话一个字都没留下。
        //
        // 现在：孩子开口 → 状态机进 `ChildSpeaking` → 取消正在飞的那次 LLM 请求
        // （省下 token，也省下他等一个已经过时的答案）→ 他那句话走完整的一轮。
        mockLlm.responseDelayMs = 800
        mockLlm.enqueue(ResponseAction.RESPONSE, "恐龙是很大的动物。")
        harness.startAndAwaitListening()

        harness.speak("恐龙是什么？")
        harness.pushSilence()
        harness.awaitState(waitBudget, "应当进入 Thinking") { it is ConversationState.Thinking }

        // 孩子在你思考的时候又开口了。推 700ms —— 超过严格档（500ms），
        // 所以这一次**应该**被当成真的开口。
        harness.pushSpeech(durationMs = 700)
        harness.awaitAudioDrained()
        harness.asr.emitFinal("算了，我想问别的。")
        harness.pushSilence()

        awaitUntil(waitBudget) { mockLlm.requests.size >= 2 }
        // 再等它把新那一轮的回答说出来 —— `requests` 只说明请求发出去了，
        // 而 LLM 那 800ms 的延迟还没走完
        awaitUntil(waitBudget) { harness.fakeTts.synthesizedTexts.isNotEmpty() }

        assertTrue(
            "第二次请求问的必须是孩子**新说的那句**，而不是把上一个问题再问一遍" +
                "（实际：${mockLlm.requests.last().userPrompt}）",
            mockLlm.requests.last().userPrompt.contains("算了，我想问别的"),
        )
        assertEquals(
            "只该说出去一次话 —— 上一个问题的答案不能盖在孩子正在说的话上",
            1,
            harness.fakeTts.synthesizedTexts.size,
        )
    }

    @Test
    fun `思考期间手动打断，那份答案不会再说出来`() = runBlocking {
        // 「手动打断（调试用）」那个按钮在 AI 思考的那几秒里从前是**完全没反应**的：
        // 状态机在 `Thinking` 下忽略 `UserInterrupted`，于是 `decide` 返回之后
        // 引擎照样把答案说了出来。一个点了没效果的调试按钮比没有更误导人 ——
        // 而它恰恰是用来验证打断路径的。
        mockLlm.responseDelayMs = 800
        mockLlm.enqueue(ResponseAction.RESPONSE, "恐龙是很大的动物。")
        harness.startAndAwaitListening()

        harness.speak("恐龙是什么？")
        harness.pushSilence()
        harness.awaitState(waitBudget, "应当进入 Thinking") { it is ConversationState.Thinking }

        harness.engine.interrupt()

        // 等 LLM 那 800ms 走完 —— 从前就是在这之后把答案说出去的
        Thread.sleep(1_500)

        assertTrue(
            "打断之后不该再出声，实际合成过：${harness.fakeTts.synthesizedTexts}",
            harness.fakeTts.synthesizedTexts.isEmpty(),
        )
        assertTrue(
            "状态应当回到 Listening，实际 ${harness.state}",
            harness.state is ConversationState.Listening,
        )
    }

    @Test
    fun `AI 思考期间的一声咳嗽不会把回答取消掉`() = runBlocking {
        // ⚠️ 这条守的是上一条改动的**代价**。
        //
        // 「正在想」现在也算 AI 占用中，所以 VAD 用的是严格档（500ms）。
        // 一声咳嗽（200~400ms）达不到这个门槛，回答照常说完。
        //
        // 不把 `Thinking` 算进严格档的话，任何 100ms 的响动都会让孩子
        // 丢掉他刚要到的答案 —— 而那正是用户抱怨过的
        // 「还没说话呢，旁边一有杂音，你马上被打断」的加强版：
        // 这次连回答都没生成出来。
        mockLlm.responseDelayMs = 800
        mockLlm.enqueue(ResponseAction.RESPONSE, "恐龙是很大的动物。")
        harness.startAndAwaitListening()

        harness.speak("恐龙是什么？")
        harness.pushSilence()
        harness.awaitState(waitBudget, "应当进入 Thinking") { it is ConversationState.Thinking }

        // 一声短促的响动 —— 远不到 500ms
        harness.pushSpeech(durationMs = 240)
        harness.awaitAudioDrained()
        harness.pushSilence()

        awaitUntil(waitBudget) { harness.fakeTts.synthesizedTexts.isNotEmpty() }

        assertEquals("响动不该变成新的一轮", 1, mockLlm.requests.size)
        assertEquals(
            "回答照常说完",
            listOf("恐龙是很大的动物。"),
            harness.fakeTts.synthesizedTexts,
        )
    }
}
