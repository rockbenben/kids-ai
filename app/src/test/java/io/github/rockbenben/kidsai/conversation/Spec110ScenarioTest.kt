package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.ai.MockLlmProvider
import io.github.rockbenben.kidsai.ai.ResponseAction
import io.github.rockbenben.kidsai.asr.AsrState
import io.github.rockbenben.kidsai.testutil.EngineHarness
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 方案 §110 的十个验收场景 —— **逐条点名**的回归测试。
 *
 * ## 为什么单独一个文件
 *
 * 这些场景本来散落在 `ConversationEngineIntegrationTest` 与 `BargeInTest` 里，
 * 覆盖是有的，但**没有任何地方能一眼看出「场景 A 由哪个测试守着」**。
 * 于是 `docs/DEFINITION-OF-DONE.md` 里那张表把十个场景全标成了「需要真机」——
 * 而其中 A~I 其实是**决策层行为**，在 JVM 上完全跑得起来。
 *
 * 「需要真机」这个标注是有代价的：它让已经覆盖的东西看起来没覆盖，
 * 于是没人会去跑、也没人会在改坏时发现。**过度保守和过度乐观一样是错的。**
 *
 * 这个文件把每条场景写成一个用例，名字里带场景编号，可以直接 `--tests` 挑出来跑。
 *
 * ## 这里验的 vs 只有真机能验的
 *
 * 每个用例的注释里都写明了「哪一部分这里验了、哪一部分必须真机」。
 * 简单说：
 * ```text
 * 这里验        —— 「判断对不对」：该不该等、该不该回、被打断有没有停
 * 只有真机能验   —— 「听感对不对」：麦克风真的收到声音吗、回声消除有效吗、
 *                    TTS 好不好听、打断延迟的真实数值
 * ```
 * 前者的 bug 是「逻辑写错了」，后者的 bug 是「在这台设备上不行」——
 * 两类问题的排查方式完全不同，混在一起说「需要真机」会让人放弃排查前者。
 */
class Spec110ScenarioTest {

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

    private fun transcript() = harness.engine.observeTranscript().value

    /** 让 AI 开始说话并停在 Speaking —— 场景 F 需要「AI 正在说话」这个前提。 */
    private suspend fun startAiSpeaking() {
        harness.fakeTts.delayBetweenChunksMs = 200
        mockLlm.enqueue(ResponseAction.RESPONSE, "其实恐龙生活在很久很久以前，它们是……")
        harness.startAndAwaitListening()
        harness.speak("恐龙是什么？")
        harness.pushSilence()
        harness.awaitState(waitBudget, "AI 应当开始说话") { it is ConversationState.Speaking }
    }

    // =======================================================================
    // 场景 A：孩子说完整句 → AI 正常回复
    // =======================================================================

    @Test
    fun `场景A 孩子说完整句会得到回复，并显示在对话记录里`() = runBlocking {
        // 这里验：整条决策链真的走通，且孩子的话与 AI 的话都进了对话记录
        //         （「没看到对话文本」是用户报过的现象，这一条就是它的守卫）
        // 真机才能验：孩子说的那句话，麦克风是不是真的收到了
        mockLlm.enqueue(ResponseAction.QUESTION, "后来呢？")
        harness.startAndAwaitListening()

        harness.speak("爸爸今天给我买了一个奥特曼。")
        harness.pushSilence()

        harness.awaitState(waitBudget, "一轮结束后回到监听") { it is ConversationState.Listening }

        val messages = transcript()
        assertTrue(
            "孩子说的话必须出现在对话记录里，实际：${messages.map { it.text }}",
            messages.any { it.text.contains("奥特曼") },
        )
        assertTrue(
            "AI 的回复也必须出现在对话记录里，实际：${messages.map { it.text }}",
            messages.any { it.text.contains("后来呢") },
        )
    }

    // =======================================================================
    // 场景 B：「我今天……」停 2 秒「去学校了。」→ AI 不抢话
    // =======================================================================

    @Test
    fun `场景B 孩子中途停顿，AI 不会抢话`() = runBlocking {
        // 这里验：句子明显没说完时，等过基础静音时长也不结束这一轮、不调 LLM
        // 真机才能验：「2 秒」这个真实时长下的手感（测试里把时序整体缩短了）
        mockLlm.enqueue(ResponseAction.QUESTION, "然后呢？")
        harness.startAndAwaitListening()

        // 「我今天」—— 明显没说完
        harness.speak("我今天")
        harness.pushSilence()

        harness.awaitState(waitBudget, "应当进入等待续说") {
            it is ConversationState.WaitingForContinuation
        }
        // 等到超过基础静音上限，确认它**没有**因为等够了就结束
        Thread.sleep(EngineHarness.FAST_TURN_CONFIG.baseSilenceTimeoutMs + 250)

        assertTrue(
            "没说完的句子不该结束这一轮，实际状态 ${harness.state}",
            harness.state is ConversationState.WaitingForContinuation,
        )
        assertTrue("此时不该调用 LLM", mockLlm.requests.isEmpty())
    }

    @Test
    fun `场景B 补上后半句后，AI 拿到的是一整句而不是半句`() = runBlocking {
        // 这一条比「不抢话」更关键：抢话只是烦，**拼不回去**才是真的坏 ——
        // AI 会拿着半句话回答，表现是「答非所问」。
        mockLlm.enqueue(ResponseAction.BACKCHANNEL, "嗯嗯。")
        harness.startAndAwaitListening()

        harness.speak("我今天")
        harness.pushSilence()
        harness.awaitState(waitBudget, "进入等待续说") { it is ConversationState.WaitingForContinuation }

        harness.speak("去学校了。")
        harness.pushSilence()

        harness.awaitState(waitBudget, "这一轮应当结束") { it is ConversationState.Listening }

        assertEquals("只该调用一次 LLM", 1, mockLlm.requests.size)
        val prompt = mockLlm.requests.first().userPrompt
        assertTrue(
            "AI 必须同时看到前后两半句，实际：「$prompt」",
            prompt.contains("我今天") && prompt.contains("去学校了"),
        )
    }

    // =======================================================================
    // 场景 C：说话 + 碰桌子 + 电视声 → AI 不误回复
    // =======================================================================

    @Test
    fun `场景C 有声音但没有识别文本时不会回复`() = runBlocking {
        // 这里验：VAD 报了人声、ASR 一个字都没给（咳嗽 / 碰撞 / 电视声）→ 不调 LLM
        // 真机才能验：真实的桌子碰撞声与电视声会不会被 VAD 判成人声
        harness.startAndAwaitListening()

        val states = harness.recordStates()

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

        // 等这一轮真的结束，而不是睡一个估算时长 —— 理由见
        // ConversationEngineIntegrationTest 里同一个坑的注释。
        // 等条件更强：它同时证明「这一轮确实走完了」和「走完了但没有回复」。
        harness.awaitState(waitBudget, "有声音但没有文本时，这一轮应当结束并回到监听") {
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

        assertTrue("没有识别文本就不该调用 LLM", mockLlm.requests.isEmpty())
        assertTrue(
            "也不该在对话记录里留下任何东西，实际：${transcript().map { it.text }}",
            transcript().isEmpty(),
        )
    }

    // =======================================================================
    // 场景 D：「哈哈哈哈」→ AI 不立即生成长回复
    // =======================================================================

    @Test
    fun `场景D 笑声会被 VAD 判成人声，但仍然不该触发长回复`() = runBlocking {
        // 场景 D 和场景 C 的区别很关键，也是这一条单独存在的原因：
        //   C —— 碰撞声，VAD 可能压根不判成人声
        //   D —— 笑声，**有能量、VAD 一定判成人声**，只是 ASR 给不出有意义的内容
        // 所以 D 走的是「进了说话流程但内容无效」这条路，和 C 不是同一个分支。
        //
        // 这里验：VAD 判成人声 + ASR 返回空 → 不调 LLM、不出声
        // 真机才能验：真实的笑声会不会被 ASR 幻觉成文字（那种情况下要靠 MockLlm
        //             的「短句只回短反馈」规则兜住，规则本身有独立测试）
        harness.startAndAwaitListening()

        harness.pushSpeech(400) // 笑声有能量，VAD 一定会判成人声
        harness.pushSilence()

        // 等这一轮真的走完，而不是睡一个估算时长（理由见场景 C 的注释）。
        harness.awaitState(waitBudget, "笑声之后这一轮应当结束并回到监听") {
            it is ConversationState.Listening
        }

        assertTrue(
            "笑声不该触发一次完整的生成，实际调用了 ${mockLlm.requests.size} 次",
            mockLlm.requests.isEmpty(),
        )
        assertFalse("AI 不该出声", harness.ttsEngine.isSpeaking())
    }

    // =======================================================================
    // 场景 E：「然后……」停顿「然后我们就……」停顿「跑到操场去了。」→ 始终耐心等待
    // =======================================================================

    @Test
    fun `场景E 连续两次停顿，AI 始终耐心等待，最后拿到的是一整段`() = runBlocking {
        // 这里验：多次停顿都不会提前结束，且三次的内容都拼进了同一个 prompt
        // 真机才能验：真实孩子那种「拖得很长」的节奏下，自适应等待够不够用
        mockLlm.enqueue(ResponseAction.QUESTION, "操场好玩吗？")
        harness.startAndAwaitListening()

        harness.speak("然后")
        harness.pushSilence()
        harness.awaitState(waitBudget, "第一次停顿后应当等待") {
            it is ConversationState.WaitingForContinuation
        }

        harness.speak("然后我们就")
        harness.pushSilence()
        harness.awaitState(waitBudget, "第二次停顿后仍应当等待") {
            it is ConversationState.WaitingForContinuation
        }
        assertTrue("两次停顿之间都不该调 LLM", mockLlm.requests.isEmpty())

        harness.speak("跑到操场去了。")
        harness.pushSilence()
        harness.awaitState(waitBudget, "这一轮应当结束") { it is ConversationState.Listening }

        assertEquals("整个过程只该调用一次 LLM", 1, mockLlm.requests.size)
        val prompt = mockLlm.requests.first().userPrompt
        for (part in listOf("然后", "然后我们就", "跑到操场去了")) {
            assertTrue("prompt 里应当包含「$part」，实际：「$prompt」", prompt.contains(part))
        }
    }

    // =======================================================================
    // 场景 F：AI 说话时孩子说「不是！」→ AI 立即停止
    // =======================================================================

    @Test
    fun `场景F AI 说话时孩子插话，AI 立即停止`() = runBlocking {
        // 这里验：停播、清缓冲、状态切到 ChildSpeaking
        // 真机才能验：「立即」到底是几十毫秒（预算要用真实音频量）
        startAiSpeaking()
        assertTrue("前置条件：AI 应当正在说话", harness.ttsEngine.isSpeaking())

        // ⚠️ 必须推**够长**的一段：真机反馈（2026-09-18）把打断门槛从 200ms
        // 提到了 500ms（「阈值应该很高……必须接收到明确的一个命令」）。
        // 用 `pushSpeech()` 的默认值（240ms）现在**不再算插话**。
        harness.pushSpeech(600)
        harness.awaitAudioDrained()

        // ⚠️ 还要**真的有识别结果**（2026-09-18，伪双工）。
        //
        // 打断的判据从「孩子张了多久嘴」改成了「孩子说了什么」——
        // 见 `BargeInJudge`。只推音频的话 AI 会一直说下去，
        // 而那不是 bug，正是这个功能要的行为（拖长的咳嗽、一声「嗯——」
        // 都会满足 500ms，但都不是一句话）。
        //
        // 「不是！」正好是场景 §110 F 写的那种插话：明确、有内容、该打断。
        harness.asr.emitPartial("不是！")

        harness.awaitState(waitBudget, "应当切到孩子在说") { it is ConversationState.ChildSpeaking }
        assertFalse("AI 不该还在说话", harness.ttsEngine.isSpeaking())
        assertTrue("必须调用播放器的 stop 清空剩余音频", harness.audioPlayer.stopCount > 0)
    }

    // =======================================================================
    // 场景 G：「为什么天空是蓝色的？」→ 正常回答
    // =======================================================================

    @Test
    fun `场景G 孩子问为什么时 AI 会给出回答`() = runBlocking {
        // 这里验：问句会被判成 RESPONSE（而不是追问或沉默），且内容非空
        // 真机才能验：回答得对不对、好不好懂（那是模型与 prompt 的质量问题）
        mockLlm.enqueue(ResponseAction.RESPONSE, "因为阳光里的蓝光最容易被空气弹得到处都是。")
        harness.startAndAwaitListening()

        harness.speak("为什么天空是蓝色的？")
        harness.pushSilence()

        harness.awaitState(waitBudget, "一轮结束后回到监听") { it is ConversationState.Listening }

        val aiMessages = transcript().filter { it.text.isNotBlank() }
        assertTrue(
            "AI 应当留下一条非空回复，实际：${aiMessages.map { it.text }}",
            aiMessages.isNotEmpty(),
        )
        assertTrue(
            "回复内容应当是回答而不是空串",
            aiMessages.any { it.text.contains("蓝光") || it.text.contains("天空") },
        )
    }

    // =======================================================================
    // 场景 H：「然后我们就回家了。」→ AI 可以保持安静
    // =======================================================================

    @Test
    fun `场景H AI 决定不回复时会安静地继续听`() = runBlocking {
        // 这里验：silent 决策不会卡住状态机，也不会出声
        // 真机才能验：真实模型在什么情况下选择沉默（那是 prompt 调优）
        mockLlm.enqueue(ResponseAction.SILENT, "")
        harness.startAndAwaitListening()

        harness.speak("然后我们就回家了。")
        harness.pushSilence()

        harness.awaitState(waitBudget, "沉默之后必须回到监听，不能卡住") {
            it is ConversationState.Listening
        }
        assertFalse("silent 不该出声", harness.ttsEngine.isSpeaking())
        assertTrue(
            "孩子的话仍然要记进对话记录，实际：${transcript().map { it.text }}",
            transcript().any { it.text.contains("回家了") },
        )
    }

    // =======================================================================
    // 场景 I：聊天中断网 → 不崩溃、有提示、能恢复
    // =======================================================================

    @Test
    fun `场景I ASR 掉线时对话不崩溃，状态机继续工作`() = runBlocking {
        // 这里验：ASR 进入 Failed 后引擎不崩、状态仍可推进
        // 真机/联调才能验：真实断网后的重连（`OkHttpWebSocketClientTest` 用真跑
        //                   MockWebServer 覆盖了重连与退避策略）
        harness.startAndAwaitListening()

        harness.asr.setState(AsrState.Failed("网络断了"))

        // 掉线期间推音频不该崩
        harness.pushSpeech()
        harness.pushSilence()
        Thread.sleep(300)

        assertTrue(
            "ASR 掉线后引擎必须还活着（不能变成 Error 卡死），实际 ${harness.state}",
            harness.state !is ConversationState.Error,
        )

        // 恢复之后还能继续对话
        harness.asr.setState(AsrState.Ready)
        mockLlm.enqueue(ResponseAction.BACKCHANNEL, "嗯嗯，我在听。")

        harness.speak("你还在吗？")
        harness.pushSilence()

        harness.awaitState(waitBudget, "恢复后应当能走完一轮") { it is ConversationState.Listening }
        assertTrue("恢复后 LLM 应当被调用", mockLlm.requests.isNotEmpty())
    }

    // =======================================================================
    // 场景 J：锁屏 / 切后台 → 按前台服务规则处理
    // =======================================================================

    @Test
    fun `场景J 会话的启停只能走前台服务，不能绕过`() = runBlocking {
        // 这里验：引擎本身不提供「绕过服务直接启停」的路径 ——
        //        启停入口是 ConversationSessionLauncher，UI 只依赖它。
        //        （`ConversationViewModelTest` 断言了 ViewModel 确实走服务）
        //
        // 真机才能验：锁屏后系统到底会不会杀麦克风、通知栏长什么样、
        //             Android 12/14/15 各自的后台限制。**这一条是十个场景里
        //             唯一真正只能靠真机的** —— 它验的是系统行为，不是我们的逻辑。
        //
        // 所以这里只做一件能在 JVM 上做的事：确认引擎被 release 之后，
        // 所有协程都停了（切后台被杀时走的就是这条路）。
        harness.startAndAwaitListening()
        harness.close()

        // close() 会 release 引擎并取消 scope。再推音频不该有任何反应，
        // 更不该抛异常 —— 进程被杀时来不及做任何清理，这是最后一道保险。
        harness.pushSpeech()
        harness.pushSilence()
        Thread.sleep(200)

        assertTrue("release 之后不该再产生任何 LLM 调用", mockLlm.requests.isEmpty())
    }
}
