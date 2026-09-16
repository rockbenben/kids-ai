package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.ai.MockLlmProvider
import io.github.rockbenben.kidsai.ai.ResponseAction
import io.github.rockbenben.kidsai.testutil.EngineHarness
import io.github.rockbenben.kidsai.testutil.FakeTtsProvider
import io.github.rockbenben.kidsai.testutil.awaitUntil
import io.github.rockbenben.kidsai.tts.TtsProviderKind
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「降级必须看得见」（方案 §86）。
 *
 * 这一组测试守的是一件**排查体验**上的事，而不是功能：
 * 用户遇到「孩子说话，AI 不理」的时候，界面上有没有一句话告诉他为什么。
 *
 * 为什么值得单独一组测试：这套机制很容易在重构里被悄悄断掉 ——
 * 断了之后 App 不会报错、不会崩，只是**什么都不说**。
 * 而「什么都不说」正是这类问题最难查的形态：用户只能猜是 App 坏了。
 */
class DegradationVisibilityTest {

    private lateinit var harness: EngineHarness

    @After
    fun tearDown() {
        if (::harness.isInitialized) harness.close()
    }

    private fun harnessWith(degradations: List<String>) {
        harness = EngineHarness(degradationProvider = { degradations })
    }

    @Test
    fun `没有降级时 degradations 为空 —— 不该无中生有地吓唬用户`() = runBlocking {
        harnessWith(emptyList())
        harness.startAndAwaitListening()

        val debug = harness.engine.observeDebugState().value
        assertTrue(
            "一切正常时不该有降级项，实际：${debug.degradations}",
            debug.degradations.isEmpty(),
        )
    }

    @Test
    fun `启动时注入的降级项会出现在调试状态里`() = runBlocking {
        harnessWith(listOf("未配置服务器地址 —— 语音识别、AI 回复、云端语音全都不可用"))

        harness.startAndAwaitListening()

        val debug = harness.engine.observeDebugState().value
        assertEquals(1, debug.degradations.size)
        assertTrue(
            "降级文案必须能直接看到，实际：${debug.degradations}",
            debug.degradations.single().contains("服务器地址"),
        )
    }

    @Test
    fun `降级项是在引擎启动时才读的，不是构造时快照`() = runBlocking {
        // 用户的实际操作顺序是：先看到横幅 → 去设置里填地址 → 回来重开。
        // 所以每次启动都必须重新读一遍。
        // 如果在构造 ConversationEngineImpl 时就把它存成一个 val，
        // 用户填完地址回来，横幅会一直挂在那里 —— 而他明明已经修好了。
        val current = mutableListOf("未配置服务器地址")
        harness = EngineHarness(degradationProvider = { current.toList() })

        // 构造之后、启动之前改掉
        current.clear()

        harness.startAndAwaitListening()

        assertTrue(
            "启动时应当读到最新的降级列表，实际：${harness.engine.observeDebugState().value.degradations}",
            harness.engine.observeDebugState().value.degradations.isEmpty(),
        )
    }

    @Test
    fun `降级文案要说清「缺什么」和「怎么修」，不能只说「出错了」`() = runBlocking {
        // 这条是文案上的约束，但它决定了横幅有没有用：
        // 「服务不可用」这种话用户看完还是不知道要做什么。
        val message = "未配置服务器地址 —— 请到「设置」里填写自建 Backend 的地址"
        harnessWith(listOf(message))
        harness.startAndAwaitListening()

        val actual = harness.engine.observeDebugState().value.degradations.single()
        assertTrue("要说清缺什么：$actual", actual.contains("未配置"))
        assertTrue("要告诉用户去哪儿改：$actual", actual.contains("设置"))
    }

    @Test
    fun `降级不影响对话本身能跑起来`() = runBlocking {
        // 有降级项不等于不能工作。把两者混在一起会让用户以为「有横幅 = 坏了」。
        harnessWith(listOf("VAD 降级为能量型：Silero 模型加载失败"))
        harness.startAndAwaitListening()

        val debug = harness.engine.observeDebugState().value
        assertEquals(1, debug.degradations.size)
        assertTrue(
            "有降级项时引擎仍应正常监听，实际状态：${harness.state}",
            harness.state is ConversationState.Listening,
        )
    }

    // -----------------------------------------------------------------------
    // 后端自述的问题（运行期才知道）
    //
    // 这一组守的是一件很具体的事：**后端默认跑 mock ASR**，
    // 会从固定台词里取句子 —— 孩子说什么，屏幕上都会出现
    // 「爸爸今天给我买了一个奥特曼」。
    //
    // 用户看到的是「识别完全不对」，而原因在后端。不告诉他，
    // 他只会得出「这个 App 的语音识别是坏的」这个错误结论。
    // -----------------------------------------------------------------------

    @Test
    fun `后端自述的问题会出现在界面上，并标明来自后端`() = runBlocking {
        val issues = MutableStateFlow<List<String>>(emptyList())
        harness = EngineHarness(backendIssues = issues)
        harness.startAndAwaitListening()

        issues.value = listOf("后端 · ASR 降级为 mock（AI 会答非所问，因为它听到的是固定台词）")

        awaitUntil(2_000) {
            harness.engine.observeDebugState().value.degradations.isNotEmpty()
        }
        val degradations = harness.engine.observeDebugState().value.degradations
        assertTrue(
            "要说清是后端的问题（排查时第一件事就是判断在哪一侧）：$degradations",
            degradations.any { it.startsWith("后端 · ") },
        )
        assertTrue("要能看出是 mock：$degradations", degradations.any { it.contains("mock") })
    }

    @Test
    fun `后端问题与客户端问题会同时显示，不会互相覆盖`() = runBlocking {
        // 两个来源必须并存：排查时既要看到「后端在跑 mock」，
        // 也要看到「本机 VAD 降级了」。
        val issues = MutableStateFlow(listOf("后端 · ASR 降级为 mock"))
        harness = EngineHarness(
            degradationProvider = { listOf("VAD 降级为能量型：Silero 模型加载失败") },
            backendIssues = issues,
        )
        harness.startAndAwaitListening()

        awaitUntil(2_000) {
            harness.engine.observeDebugState().value.degradations.size >= 2
        }
        val degradations = harness.engine.observeDebugState().value.degradations
        assertTrue("客户端的问题要在：$degradations", degradations.any { it.contains("VAD") })
        assertTrue("后端的问题也要在：$degradations", degradations.any { it.contains("后端 · ") })
    }

    @Test
    fun `后端问题变好之后横幅会撤掉`() = runBlocking {
        // 用户照着提示把后端配好之后，横幅必须消失 ——
        // 一直挂着的话，他会以为「还没修好」而继续折腾。
        val issues = MutableStateFlow(listOf("后端 · ASR 降级为 mock"))
        harness = EngineHarness(backendIssues = issues)
        harness.startAndAwaitListening()

        awaitUntil(2_000) {
            harness.engine.observeDebugState().value.degradations.isNotEmpty()
        }

        issues.value = emptyList()

        awaitUntil(2_000) {
            harness.engine.observeDebugState().value.degradations.isEmpty()
        }
        assertTrue(
            "配好之后横幅应当撤掉，实际：${harness.engine.observeDebugState().value.degradations}",
            harness.engine.observeDebugState().value.degradations.isEmpty(),
        )
    }

    // -----------------------------------------------------------------------
    // 「AI 不说话」的两种原因必须分开
    // -----------------------------------------------------------------------

    @Test
    fun `AI 调用失败时会说出来，而不是安静地不回复`() = runBlocking {
        // 「AI 不说话」有两种完全不同的原因，而它们在界面上长得一模一样：
        //     Silent   我们**决定**保持沉默（孩子自言自语、不需要插话）—— 正常
        //     Failed   调用**失败**了（密钥不对 / 额度用完 / 网络）     —— 异常
        //
        // 原来两者合并成同一个分支、只写一行日志。于是**用户填错 API Key** 之后：
        // 孩子说话 → AI 永远不回复 → 而他唯一的线索是一个默认关闭的调试面板。
        // 而这是 BYO-key 的 App 里最可能发生的用户错误。
        val llm = MockLlmProvider()
        harness = EngineHarness(llmProvider = llm)
        harness.startAndAwaitListening()

        llm.enqueueFailure("HTTP 401 invalid api key", EngineError.AuthFailed)

        harness.speak("爸爸今天给我买了一个奥特曼。")
        harness.pushSilence()
        harness.awaitState(description = "一轮结束后回到 Listening") {
            it is ConversationState.Listening
        }

        val debug = harness.engine.observeDebugState().value
        assertTrue(
            "AI 调用失败必须说出来，实际：${debug.degradations}",
            debug.degradations.any { it.contains("AI 回复失败") },
        )
        assertTrue(
            "要说清是密钥问题 —— 否则用户不知道该改什么，实际：${debug.degradations}",
            debug.degradations.any { it.contains("API Key 不对") },
        )
        // ⚠️ 还要说清**去哪一节改**。
        //
        // 「设置」有十几节，只说「检查设置里的 API Key」等于没说 ——
        // 用户会一节一节翻，或者干脆放弃。这条与 `ttsFallbackIssue` 里
        // 那句「检查「设置 → 语音合成」里的 API Key 与模型名」是同一条规矩：
        // **降级提示必须给出路，不能只给归因。**
        assertTrue(
            "要指出具体是哪一节，实际：${debug.degradations}",
            debug.degradations.any { it.contains("设置 → AI 供应商") },
        )
    }

    @Test
    fun `一切正常时不会有「AI 回复失败」这条提示`() = runBlocking {
        // 反向验证：拦得太松的话，正常的「这一轮决定不回复」也会被报成失败，
        // 而那是方案 §27 明确要求的行为（孩子自言自语时保持沉默）。
        harness = EngineHarness()
        harness.startAndAwaitListening()

        harness.speak("我今天很开心。")
        harness.pushSilence()
        harness.awaitState(description = "一轮结束后回到 Listening") {
            it is ConversationState.Listening
        }

        val debug = harness.engine.observeDebugState().value
        assertTrue(
            "正常的一轮不该报「AI 回复失败」，实际：${debug.degradations}",
            debug.degradations.none { it.contains("AI 回复失败") },
        )
    }

    // -----------------------------------------------------------------------
    // 另外两处「行为正确但一声不响」的降级
    // -----------------------------------------------------------------------

    @Test
    fun `设备没有可用的语音合成时会说出来`() = runBlocking {
        // TTS 不可用时引擎的处理是「记下文本、跳过播放、继续走」（方案 §67）——
        // 行为是对的，但它一声不响：AI 的回复只出现在屏幕上，**一点声音都没有**。
        //
        // 这在 BYO-key 模式下很容易发生：那时 AI 的声音完全依赖设备本地 TTS，
        // 而部分定制 ROM 没装中文语音包。
        harness = EngineHarness(ttsProviders = emptyList())
        harness.startAndAwaitListening()

        val debug = harness.engine.observeDebugState().value
        assertTrue(
            "TTS 不可用必须说出来，否则用户不知道「AI 为什么只有字没有声」，实际：${debug.degradations}",
            debug.degradations.any { it.contains("语音合成不可用") },
        )
    }

    @Test
    fun `说了话却一直识别不出内容时会说出来`() = runBlocking {
        // 引擎在 `childText.isBlank()` 时注释写的是「疑似噪音」然后静默跳过。
        // 但「没有识别文本」也可能是「孩子说了话，只是没被识别出来」——
        // 后者正是「文字识别怎么也没成功」这个抱怨的来源，而它原来没有任何提示。
        //
        // 这里制造两轮「VAD 判定有人说话、但 ASR 一个字都没给」。
        //
        // ⚠️ 必须推**够长**的一段（1.5 秒）。短促的一声（`pushSpeech()` 默认
        // 240ms）会被声音分类判成 `NOISE` —— 而噪音**不该**算进这条告警的分母，
        // 否则安静房间里说话很轻的孩子会看到「已经识别到 N 次说话」这种
        // 归错因的提示。那件事有单独一条用例守着（见本文件末尾）。
        harness = EngineHarness()
        harness.startAndAwaitListening()

        repeat(2) {
            harness.pushSpeech(1_500)
            harness.awaitState(description = "VAD 判定进入 ChildSpeaking") {
                it is ConversationState.ChildSpeaking
            }
            // ⚠️ 必须排空：`pushSpeech` 改的是**标志**，而标志在**处理时**才读。
            // 1500ms 的帧还没处理完就被 `pushSilence` 的静音标志吃掉的话，
            // 这一段会被当成静音 —— 分类器拿到 0ms，判成 UNKNOWN 而不是「说话」。
            harness.awaitAudioDrained()
            harness.pushSilence()
            harness.awaitState(description = "一轮结束后回到 Listening") {
                it is ConversationState.Listening
            }
        }

        val debug = harness.engine.observeDebugState().value
        assertTrue(
            "连着两轮没识别出内容必须说出来，实际：${debug.degradations}",
            debug.degradations.any { it.contains("一次都没识别出内容") },
        )
    }

    @Test
    fun `新会话不会带着上一场的「没识别出内容」告警`() = runBlocking {
        // 这条守的是**计数清零与降级计算的先后顺序**。
        //
        // `currentDegradations()` 读的是 `_debug.value`，而在 `_debug.update {}`
        // 的 lambda 里读它拿到的是**更新前**的快照。两者写进同一个 lambda 的话，
        // 新会话的第一条降级会基于**上一场**的计数算出来 ——
        // 于是新会话一开场就挂着「已经识别到 2 次说话，但一次都没识别出内容」，
        // 而这一场根本还没开始说话。
        harness = EngineHarness()
        harness.startAndAwaitListening()

        repeat(2) {
            // 同上：要推够长的一段，短促的一声会被判成噪音、不进分母。
            harness.pushSpeech(1_500)
            harness.awaitState(description = "VAD 判定进入 ChildSpeaking") {
                it is ConversationState.ChildSpeaking
            }
            // ⚠️ 必须排空：`pushSpeech` 改的是**标志**，而标志在**处理时**才读。
            // 1500ms 的帧还没处理完就被 `pushSilence` 的静音标志吃掉的话，
            // 这一段会被当成静音 —— 分类器拿到 0ms，判成 UNKNOWN 而不是「说话」。
            harness.awaitAudioDrained()
            harness.pushSilence()
            harness.awaitState(description = "一轮结束后回到 Listening") {
                it is ConversationState.Listening
            }
        }
        assertTrue(
            "先确认上一场真的报了",
            harness.engine.observeDebugState().value.degradations
                .any { it.contains("一次都没识别出内容") },
        )

        harness.stop()
        harness.startAndAwaitListening()

        val debug = harness.engine.observeDebugState().value
        assertTrue(
            "新会话不该带着上一场的告警 —— 计数清零和降级计算要分成两次 update。" +
                "实际：${debug.degradations}",
            debug.degradations.none { it.contains("一次都没识别出内容") },
        )
    }

    // -----------------------------------------------------------------------
    // 云端语音悄悄降级成本机 —— 「行为正确但一声不响」的典型
    // -----------------------------------------------------------------------

    @Test
    fun `云端语音失败降级到本机时会说出来`() = runBlocking {
        // 用户填了语音合成的密钥（抄错一位）→ 直连那家 401 →
        // DefaultTtsEngine 切到本机系统 TTS。**降级本身是对的**（方案 §67），
        // 但在此之前它一声不响：孩子听到机械音，而用户以为自己用的是云端的声音。
        //
        // 这是 BYO-key 模式下最可能发生的用户错误，和 `llmIssue` 完全同源。
        val mockLlm = MockLlmProvider()
        mockLlm.enqueue(ResponseAction.RESPONSE, "公园好玩吗？")
        harness = EngineHarness(
            llmProvider = mockLlm,
            ttsProviders = listOf(
                FakeTtsProvider(
                    name = "direct:openai",
                    failWith = EngineException(EngineError.AuthFailed),
                ),
                FakeTtsProvider(name = "android-local", kind = TtsProviderKind.LOCAL),
            ),
        )
        harness.startAndAwaitListening()

        harness.speak("我们今天去公园玩了")
        harness.pushSilence()

        awaitUntil(message = "降级横幅应当出现") {
            harness.engine.observeDebugState().value.degradations
                .any { it.contains("云端语音用不了") }
        }

        val banner = harness.engine.observeDebugState().value.degradations
            .first { it.contains("云端语音用不了") }
        assertTrue(
            "要说清是哪一家失败了，否则用户不知道该去改哪里。实际：$banner",
            banner.contains("direct:openai"),
        )
        assertTrue(
            "要给出可执行的下一步。实际：$banner",
            banner.contains("设置"),
        )
    }

    @Test
    fun `云端正常时不该报降级`() = runBlocking {
        // 反向守卫：横幅一旦变成「每次对话都出现」，用户就学会忽略它了。
        val mockLlm = MockLlmProvider()
        mockLlm.enqueue(ResponseAction.RESPONSE, "公园好玩吗？")
        harness = EngineHarness(
            llmProvider = mockLlm,
            ttsProviders = listOf(FakeTtsProvider(name = "direct:openai")),
        )
        harness.startAndAwaitListening()

        harness.speak("我们今天去公园玩了")
        harness.pushSilence()
        harness.awaitState(description = "这一轮应当结束") {
            it is ConversationState.Listening
        }

        assertTrue(
            "云端一切正常时不该有降级横幅。实际：${harness.engine.observeDebugState().value.degradations}",
            harness.engine.observeDebugState().value.degradations
                .none { it.contains("云端语音用不了") },
        )
    }

    @Test
    fun `短促的响动不算「有人说话」—— 否则那条告警会归错因`() = runBlocking {
        // 场景：安静房间里，环境中有几声咳嗽/关门，而孩子真正说的话
        // 一次都没被识别出来。
        //
        // 如果告警的分母用 `turnCompletedCount`，那几声咳嗽也算「说话」——
        // 于是提示说「已经识别到 4 次说话」，而孩子其实一次都没说。
        // **归错因的提示比没有提示更糟**：它把人引去查错的方向。
        harness = EngineHarness()
        harness.startAndAwaitListening()

        repeat(4) {
            harness.pushSpeech()
            harness.awaitState(description = "VAD 判定进入 ChildSpeaking") {
                it is ConversationState.ChildSpeaking
            }
            // 排空之后再推静音：否则这一段会被静音的标志吃掉，
            // 分类器拿到 0ms 时长 → 判成 UNKNOWN 而不是 NOISE，断言就失去意义了。
            harness.awaitAudioDrained()
            harness.pushSilence()
            harness.awaitState(description = "一轮结束后回到 Listening") {
                it is ConversationState.Listening
            }
        }

        val debug = harness.engine.observeDebugState().value
        assertEquals(
            "短促响动（240ms）会被判成 NOISE，不该算进「有人说话」的轮数",
            0L,
            debug.turnsExpectingSpeech,
        )
        assertEquals("「结束了一轮」照常计数 —— 它是另一件事", 4L, debug.turnCompletedCount)
        assertTrue(
            "既然没有人在说话，就不该报「说了话却没识别出内容」。实际：${debug.degradations}",
            debug.degradations.none { it.contains("一次都没识别出内容") },
        )
    }
}
